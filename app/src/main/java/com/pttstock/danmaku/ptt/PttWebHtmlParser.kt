package com.pttstock.danmaku.ptt

import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/**
 * Pure HTML parser and push deduplicator for PTT web pages (`https://www.ptt.cc/bbs/...`)
 * as well as incremental push fragments returned by PTT's live `/poll/...` endpoint.
 */
object PttWebHtmlParser {

    const val PTT_WEB_ORIGIN = "https://www.ptt.cc"

    private val BOARD_ALLOWED_REGEX = Regex("""[^A-Za-z0-9_.-]""")
    private val ARTICLE_URL_REGEX = Regex(
        """https?://(?:www\.)?ptt\.cc/bbs/([A-Za-z0-9_.-]+)/(M\.\d+\.A\.[A-Za-z0-9]+\.html)""",
        RegexOption.IGNORE_CASE
    )
    private val INDEX_OR_SEARCH_URL_REGEX = Regex(
        """^https://www\.ptt\.cc/bbs/[A-Za-z0-9_.-]+/(?:index\d*\.html|search\?[^\s]+)$""",
        RegexOption.IGNORE_CASE
    )
    private val ARTICLE_EPOCH_REGEX = Regex("""M\.(\d+)\.A\.""")
    private val TIMESTAMP_REGEX = Regex("""(\d{1,2}/\d{1,2}\s+\d{2}:\d{2}|\d{2}:\d{2})""")
    private val OG_TITLE_SUFFIX_REGEX = Regex("""\s*-\s*看板\s*[^-]+-\s*批踢踢實業坊\s*$""")
    private val POLL_OFFSET_REGEX = Regex("""[?&]offset=(\d+)""")

    fun normalizeBoardName(raw: String): String =
        raw.trim().replace(BOARD_ALLOWED_REGEX, "")

    /**
     * Parses a PTT article URL (e.g. from pasted text or Android Share intent).
     * Upgrades `http://` to `https://` and returns `(board, cleanHttpsUrl)`.
     */
    fun parsePttArticleUrl(rawText: String): Pair<String, String>? {
        val match = ARTICLE_URL_REGEX.find(rawText) ?: return null
        val board = match.groupValues[1]
        val fileName = match.groupValues[2]
        return board to "$PTT_WEB_ORIGIN/bbs/$board/$fileName"
    }

    /** Extracts the Unix epoch seconds encoded in a PTT article file name (`M.<epoch>.A.xxx.html`). */
    fun articleEpoch(url: String): Long =
        ARTICLE_EPOCH_REGEX.find(url)?.groupValues?.get(1)?.toLongOrNull() ?: 0L

    fun isValidBoardListUrl(url: String): Boolean =
        INDEX_OR_SEARCH_URL_REGEX.matches(url.trim())

    fun normalizePttUrl(rawHref: String): String {
        val href = rawHref.trim()
        return when {
            href.startsWith("https://") -> href
            href.startsWith("http://") -> "https://" + href.removePrefix("http://")
            href.startsWith("/") -> "$PTT_WEB_ORIGIN$href"
            else -> "$PTT_WEB_ORIGIN/$href"
        }
    }

    /** Extracts the `offset=<bytes>` query parameter from a PTT `/poll/...` URL. */
    fun extractPollOffset(pollUrl: String): Long? =
        POLL_OFFSET_REGEX.find(pollUrl)?.groupValues?.get(1)?.toLongOrNull()

    /**
     * Reconstructs the poll URL after `/poll` returns `success = false`, matching PTT's `bbs.js`
     * `refollow(data)` behavior.
     */
    fun buildRefollowPollUrl(
        currentPollUrl: String,
        cacheKey: String,
        size: Long,
        sig: String
    ): String? {
        if (cacheKey.isBlank() || sig.isBlank()) return null
        val qIdx = currentPollUrl.indexOf('?')
        if (qIdx < 0) return null
        val base = currentPollUrl.substring(0, qIdx)
        val encKey = java.net.URLEncoder.encode(cacheKey, "UTF-8")
        val encSig = java.net.URLEncoder.encode(sig, "UTF-8")
        return "$base?cacheKey=$encKey&offset=$size&offset-sig=$encSig"
    }

    /**
     * Parses a PTT board index or search result page.
     * Returns `(articles, prevPageUrl)` where pinned items appear first (flagged `isPinned = true`),
     * followed by regular items sorted newest-first.
     */
    fun parseArticleList(html: String): Pair<List<PttWebArticleSummary>, String?> {
        val doc = Jsoup.parse(html, PTT_WEB_ORIGIN)
        val container = doc.selectFirst("div.r-list-container")

        val regular = mutableListOf<PttWebArticleSummary>()
        val pinned = mutableListOf<PttWebArticleSummary>()
        var seenSeparator = false

        val children: List<Element> = container?.children() ?: doc.select("div.r-ent")
        for (el in children) {
            if (el.hasClass("r-list-sep")) {
                seenSeparator = true
                continue
            }
            if (!el.hasClass("r-ent")) continue

            val link = el.selectFirst(".title > a") ?: continue
            val href = link.attr("href").trim()
            if (href.isEmpty()) continue
            val fullUrl = normalizePttUrl(href)
            val title = link.text().trim()
            if (title.isEmpty()) continue

            val pushCount = el.selectFirst(".nrec")?.text()?.trim().orEmpty()
            val author = el.selectFirst(".meta > .author")?.text()?.trim().orEmpty()
            val date = el.selectFirst(".meta > .date")?.text()?.trim().orEmpty()

            val summary = PttWebArticleSummary(
                title = title,
                url = fullUrl,
                author = author,
                date = date,
                pushCount = pushCount,
                isPinned = seenSeparator
            )
            if (seenSeparator) {
                pinned.add(summary)
            } else {
                regular.add(summary)
            }
        }

        val prevPageUrl = doc.select("a.btn.wide")
            .firstOrNull { it.text().contains("上頁") && !it.hasClass("disabled") }
            ?.attr("href")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { href ->
                val resolved = normalizePttUrl(href)
                if (isValidBoardListUrl(resolved)) resolved else null
            }

        // Index pages list oldest-first while search pages list newest-first, so sort by the
        // epoch embedded in the article file name to always return newest-first reliably.
        val ordered = pinned.reversed() + regular.sortedByDescending { articleEpoch(it.url) }
        return ordered to prevPageUrl
    }

    /**
     * Parses a PTT article HTML page and returns its title, pushes, and live polling metadata
     * (`#article-polling`) when available.
     */
    fun parseArticlePage(html: String): ParsedWebArticle {
        val doc = Jsoup.parse(html, PTT_WEB_ORIGIN)

        val ogTitle = doc.selectFirst("meta[property=og:title]")
            ?.attr("content")
            ?.trim()
            ?.replace(OG_TITLE_SUFFIX_REGEX, "")
            ?.trim()
            .orEmpty()

        val metaTitle = doc.select("div.article-metaline")
            .firstOrNull { it.selectFirst(".article-meta-tag")?.text()?.trim() == "標題" }
            ?.selectFirst(".article-meta-value")
            ?.text()
            ?.trim()
            .orEmpty()

        val title = metaTitle.ifBlank { ogTitle }
        val pushes = parsePushElements(doc.select("div.push"))

        val pollingDiv = doc.selectFirst("div#article-polling")
        val pollingMeta = pollingDiv?.let { div ->
            val pollAttr = div.attr("data-pollurl").trim()
            val longPollAttr = div.attr("data-longpollurl").trim()
            val offsetAttr = div.attr("data-offset").trim().toLongOrNull()
            if (pollAttr.isNotEmpty() && longPollAttr.isNotEmpty() && offsetAttr != null) {
                PollingMeta(
                    pollUrl = normalizePttUrl(pollAttr),
                    longPollUrl = normalizePttUrl(longPollAttr),
                    offset = offsetAttr
                )
            } else {
                null
            }
        }

        return ParsedWebArticle(title = title, pushes = pushes, pollingMeta = pollingMeta)
    }

    /**
     * Parses an incremental `contentHtml` fragment returned by PTT's `/poll/...` endpoint.
     */
    fun parsePushFragment(contentHtml: String, startLineNumber: Int = 1): List<PttPush> {
        if (contentHtml.isBlank()) return emptyList()
        val doc = Jsoup.parseBodyFragment(contentHtml, PTT_WEB_ORIGIN)
        return parsePushElements(doc.select("div.push"), startLineNumber)
    }

    private fun parsePushElements(pushEls: List<Element>, startLineNumber: Int = 1): List<PttPush> {
        val pushes = mutableListOf<PttPush>()
        pushEls.forEachIndexed { idx, el ->
            val tagRaw = el.selectFirst(".push-tag")?.text()?.trim().orEmpty()
            if (tagRaw.isEmpty()) return@forEachIndexed

            val author = el.selectFirst(".push-userid")?.text()?.trim().orEmpty()
            val rawContent = el.selectFirst(".push-content")?.text().orEmpty()
            val content = rawContent
                .replace(Regex("""^\s*:\s?"""), "")
                .trim()

            val rawIpDateTime = el.selectFirst(".push-ipdatetime")?.text()?.trim().orEmpty()
            val timestamp = TIMESTAMP_REGEX.find(rawIpDateTime)?.groupValues?.get(1) ?: rawIpDateTime

            pushes.add(
                PttPush(
                    tag = PushTag.fromSymbol(tagRaw),
                    author = author,
                    content = content,
                    timestamp = timestamp,
                    lineNumber = startLineNumber + idx
                )
            )
        }
        return pushes
    }
}

/**
 * Deduplicates PTT pushes across both:
 * 1. Repeated full-page HTML snapshots (`diffNewPushes`).
 * 2. Incremental `/poll/...` chunks that may slightly overlap the previous baseline (`filterIncremental`).
 */
class PttWebPushDeduplicator {

    private data class PushKey(
        val tag: PushTag,
        val author: String,
        val content: String,
        val timestamp: String
    )

    private var initialized = false
    private var lastKeys: List<PushKey> = emptyList()
    private val seenWindow = ArrayDeque<PushKey>()
    private val seenCounts = HashMap<PushKey, Int>()

    fun reset() {
        initialized = false
        lastKeys = emptyList()
        seenWindow.clear()
        seenCounts.clear()
    }

    /** Seeds the rolling deduplication window with an initial baseline (e.g. HTML + catch-up). */
    fun seedBaseline(pushes: List<PttPush>) {
        reset()
        initialized = true
        val keys = pushes.map { it.toKey() }
        lastKeys = keys.takeLast(SEEN_WINDOW_CAPACITY)
        for (k in lastKeys) {
            recordSeen(k)
        }
    }

    /**
     * Filters an incremental chunk of pushes from `/poll/...` so overlapping boundaries never
     * re-emit already seen pushes, while genuinely new repeated pushes still pass through.
     */
    fun filterIncremental(chunk: List<PttPush>): List<PttPush> {
        if (chunk.isEmpty()) return emptyList()

        // First check if a prefix of `chunk` overlaps a suffix of `lastKeys` (exact boundary match)
        val chunkKeys = chunk.map { it.toKey() }
        val maxOverlap = minOf(OVERLAP_MAX_LEN, lastKeys.size, chunkKeys.size)
        var overlapLen = 0
        for (len in maxOverlap downTo 1) {
            if (lastKeys.takeLast(len) == chunkKeys.take(len)) {
                overlapLen = len
                break
            }
        }

        val fresh = if (overlapLen > 0) {
            chunk.subList(overlapLen, chunk.size)
        } else {
            // Also guard against a single push re-appearing inside the immediate tail window
            // (e.g. when backend flushed a partial duplicate without clean prefix alignment)
            val tailCounts = HashMap<PushKey, Int>()
            for (k in lastKeys.takeLast(RECENT_TAIL_GUARD_LEN)) {
                tailCounts[k] = (tailCounts[k] ?: 0) + 1
            }
            val result = mutableListOf<PttPush>()
            for (i in chunk.indices) {
                val k = chunkKeys[i]
                val remaining = tailCounts[k] ?: 0
                if (remaining > 0 && result.isEmpty()) {
                    // Skip leading overlapping pushes already present at the tail
                    tailCounts[k] = remaining - 1
                } else {
                    result.add(chunk[i])
                }
            }
            result
        }

        for (push in fresh) {
            val k = push.toKey()
            recordSeen(k)
        }
        if (fresh.isNotEmpty()) {
            lastKeys = (lastKeys + fresh.map { it.toKey() }).takeLast(SEEN_WINDOW_CAPACITY)
        }
        return fresh
    }

    fun diffNewPushes(
        allPushes: List<PttPush>,
        initialPreviewCount: Int
    ): List<PttPush> {
        val newKeys = allPushes.map { it.toKey() }

        if (!initialized) {
            initialized = true
            lastKeys = newKeys
            return if (initialPreviewCount > 0 && allPushes.isNotEmpty()) {
                allPushes.takeLast(initialPreviewCount.coerceAtMost(allPushes.size))
            } else {
                emptyList()
            }
        }

        if (allPushes.isEmpty()) {
            return emptyList()
        }

        if (lastKeys.isEmpty()) {
            lastKeys = newKeys
            return allPushes
        }

        if (newKeys.size == lastKeys.size &&
            newKeys.takeLast(ANCHOR_MAX_LEN) == lastKeys.takeLast(ANCHOR_MAX_LEN)
        ) {
            return emptyList()
        }

        val anchorLen = minOf(ANCHOR_MAX_LEN, lastKeys.size)
        for (len in anchorLen downTo 1) {
            val anchor = lastKeys.takeLast(len)
            val matchEndExclusive = findLastSublistEnd(newKeys, anchor)
            if (matchEndExclusive != -1) {
                lastKeys = newKeys
                return if (matchEndExclusive < allPushes.size) {
                    allPushes.subList(matchEndExclusive, allPushes.size).toList()
                } else {
                    emptyList()
                }
            }
        }

        val fallbackNew = if (allPushes.size > lastKeys.size) {
            allPushes.subList(lastKeys.size, allPushes.size).toList()
        } else {
            emptyList()
        }
        lastKeys = newKeys
        return fallbackNew
    }

    private fun recordSeen(key: PushKey) {
        seenWindow.addLast(key)
        seenCounts[key] = (seenCounts[key] ?: 0) + 1
        while (seenWindow.size > SEEN_WINDOW_CAPACITY) {
            val removed = seenWindow.removeFirst()
            val c = (seenCounts[removed] ?: 1) - 1
            if (c <= 0) seenCounts.remove(removed) else seenCounts[removed] = c
        }
    }

    private fun findLastSublistEnd(haystack: List<PushKey>, needle: List<PushKey>): Int {
        val nSize = needle.size
        if (nSize == 0 || nSize > haystack.size) return -1
        for (start in (haystack.size - nSize) downTo 0) {
            var matched = true
            for (i in 0 until nSize) {
                if (haystack[start + i] != needle[i]) {
                    matched = false
                    break
                }
            }
            if (matched) return start + nSize
        }
        return -1
    }

    private fun PttPush.toKey() = PushKey(
        tag = tag,
        author = author,
        content = content,
        timestamp = timestamp
    )

    companion object {
        private const val ANCHOR_MAX_LEN = 5
        private const val OVERLAP_MAX_LEN = 20
        private const val RECENT_TAIL_GUARD_LEN = 12
        private const val SEEN_WINDOW_CAPACITY = 200
    }
}
