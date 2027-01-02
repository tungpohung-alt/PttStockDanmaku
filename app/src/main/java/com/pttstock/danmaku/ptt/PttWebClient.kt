package com.pttstock.danmaku.ptt

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Login-free PTT Web real-time streaming client (`https://www.ptt.cc/bbs/...`).
 *
 * Uses PTT's official web live-push protocol (the same `/v1/longpoll` + `/poll/...` endpoints
 * triggered by pressing `v` / enabling auto-update on `www.ptt.cc`):
 * - Bypasses PTT's multi-minute full-HTML server cache so new pushes arrive continuously.
 * - Sends `Cookie: over18=1` automatically so 18+ boards like `Gossiping` work out of the box.
 * - Falls back cleanly to full-page HTML polling only when an article lacks `#article-polling`.
 * - Every session is tagged with a session id and uses cancellable OkHttp calls.
 */
class PttWebClient(
    private val onPushReceived: (PttPush) -> Unit
) {
    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    // Dedicated read timeout for HTTP long-polling (capped at 16s for faster Cloudflare 520 recovery)
    private val longPollHttpClient = okHttpClient.newBuilder()
        .readTimeout(16, TimeUnit.SECONDS)
        .build()

    // Very short timeout used only to refresh latest longpoll size/sig without blocking /poll
    private val quickLongPollClient = okHttpClient.newBuilder()
        .readTimeout(3, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(StatusSnapshot())
    val status: StateFlow<StatusSnapshot> = _status.asStateFlow()

    private val running = AtomicBoolean(false)
    private val sessionCounter = AtomicLong(0L)

    @Volatile
    private var activeSession: Long = 0L

    @Volatile
    private var refreshIntervalMs: Long = 2000L

    @Volatile
    private var currentBoard: String = "Baseball"

    @Volatile
    private var currentArticleLabel: String = ""

    @Volatile
    private var totalPushesSeen: Int = 0

    @Volatile
    private var isLiveStreamActive: Boolean = false

    private var monitorJob: Job? = null

    fun isRunning(): Boolean = running.get()

    /** True when actively connected via PTT's `/v1/longpoll` + `/poll/...` live stream. */
    fun isLiveStreaming(): Boolean = isLiveStreamActive

    fun updateRefreshInterval(refreshIntervalSec: Float) {
        refreshIntervalMs = clampInterval(refreshIntervalSec)
    }

    /**
     * Fetches a board's article list (or search results / previous page) for the in-app picker.
     * Results are always newest-first (pinned posts first).
     */
    suspend fun fetchBoardArticles(
        board: String,
        keyword: String = "",
        pageUrl: String? = null
    ): Result<Pair<List<PttWebArticleSummary>, String?>> = withContext(Dispatchers.IO) {
        try {
            val safeBoard = PttWebHtmlParser.normalizeBoardName(board)
            if (safeBoard.isBlank()) {
                return@withContext Result.failure(IllegalArgumentException("請輸入有效的看板名稱"))
            }

            val url = when {
                !pageUrl.isNullOrBlank() && PttWebHtmlParser.isValidBoardListUrl(pageUrl) -> pageUrl
                keyword.isNotBlank() -> searchUrl(safeBoard, keyword)
                else -> indexUrl(safeBoard)
            }

            val html = fetchHtml(url)
            Result.success(PttWebHtmlParser.parseArticleList(html))
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    fun start(
        target: ArticleTarget,
        refreshIntervalSec: Float = 2.0f,
        showLatestOnStart: Boolean = true
    ) {
        stopInternal(resetStatus = false)

        val directParsed = if (target.articleUrl.isNotBlank()) {
            PttWebHtmlParser.parsePttArticleUrl(target.articleUrl)
        } else {
            null
        }

        val board = directParsed?.first
            ?: PttWebHtmlParser.normalizeBoardName(target.board).ifBlank { "Baseball" }
        val keyword = target.keyword.trim()
        val initialTitle = target.articleTitle.trim()

        val session = sessionCounter.incrementAndGet()
        activeSession = session
        currentBoard = board
        currentArticleLabel = initialTitle.ifBlank {
            if (keyword.isNotBlank()) "搜尋：$keyword" else "最新文章"
        }
        totalPushesSeen = 0
        isLiveStreamActive = false
        refreshIntervalMs = clampInterval(refreshIntervalSec)
        running.set(true)

        monitorJob = scope.launch {
            try {
                runMonitoringLoop(
                    session = session,
                    board = board,
                    keyword = keyword,
                    directUrl = directParsed?.second,
                    initialPreviewCount = if (showLatestOnStart) INITIAL_PREVIEW_COUNT else 0
                )
            } catch (_: CancellationException) {
                // Normal shutdown or superseded by a newer session
            }
        }
    }

    fun stop() {
        stopInternal(resetStatus = true)
    }

    fun destroy() {
        stopInternal(resetStatus = false)
        scope.cancel()
        okHttpClient.dispatcher.executorService.shutdown()
    }

    private fun stopInternal(resetStatus: Boolean) {
        running.set(false)
        isLiveStreamActive = false
        activeSession = sessionCounter.incrementAndGet()
        monitorJob?.cancel()
        monitorJob = null
        if (resetStatus) {
            writeStatus(ConnectionState.IDLE, "已停止", _status.value.lastUpdateEpochMs)
        }
    }

    private fun isSessionActive(session: Long): Boolean =
        running.get() && activeSession == session

    private suspend fun ensureSession(session: Long) {
        currentCoroutineContext().ensureActive()
        if (!isSessionActive(session)) throw CancellationException("Superseded PTT session")
    }

    private suspend fun runMonitoringLoop(
        session: Long,
        board: String,
        keyword: String,
        directUrl: String?,
        initialPreviewCount: Int
    ) {
        var articleUrl = directUrl
        if (articleUrl.isNullOrBlank()) {
            publish(session, ConnectionState.ENTERING_BOARD, "免登入載入 $board 板文章列表中…")
            val resolved = try {
                resolveLatestArticle(board, keyword)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                ensureSession(session)
                publish(session, ConnectionState.ERROR, "無法載入 $board 板：${t.message ?: "網路錯誤"}")
                running.set(false)
                return
            }
            ensureSession(session)
            if (resolved == null) {
                val msg = if (keyword.isNotBlank()) {
                    "在 $board 板找不到包含「$keyword」的文章，請調整關鍵字或手動選擇文章"
                } else {
                    "無法在 $board 板取得文章，請確認看板名稱"
                }
                publish(session, ConnectionState.ERROR, msg)
                running.set(false)
                return
            }
            articleUrl = resolved.url
            currentArticleLabel = resolved.title
        }

        // Bootstrap from article HTML
        publish(session, ConnectionState.OPENING_ARTICLE, "連接 PTT 實況串流中…")
        val initialArticle = try {
            PttWebHtmlParser.parseArticlePage(fetchHtml(articleUrl))
        } catch (ce: CancellationException) {
            throw ce
        } catch (httpErr: HttpStatusException) {
            ensureSession(session)
            publish(
                session,
                ConnectionState.ERROR,
                if (httpErr.code == 404) "文章不存在或已被刪除（HTTP 404）"
                else "讀取文章失敗（HTTP ${httpErr.code}）"
            )
            running.set(false)
            return
        } catch (t: Throwable) {
            ensureSession(session)
            publish(session, ConnectionState.ERROR, "讀取文章失敗：${t.message ?: "網路錯誤"}")
            running.set(false)
            return
        }

        ensureSession(session)
        if (initialArticle.title.isNotBlank()) {
            currentArticleLabel = initialArticle.title
        }

        val pollingMeta = initialArticle.pollingMeta
        if (pollingMeta != null) {
            runLiveStreamLoop(
                session = session,
                articleUrl = articleUrl,
                initialArticle = initialArticle,
                initialMeta = pollingMeta,
                initialPreviewCount = initialPreviewCount
            )
        } else {
            // Rare fallback for archived articles without `#article-polling`
            isLiveStreamActive = false
            runLegacyFullHtmlLoop(
                session = session,
                articleUrl = articleUrl,
                initialArticle = initialArticle,
                initialPreviewCount = initialPreviewCount
            )
        }
    }

    private suspend fun runLiveStreamLoop(
        session: Long,
        articleUrl: String,
        initialArticle: ParsedWebArticle,
        initialMeta: PollingMeta,
        initialPreviewCount: Int
    ) {
        val deduplicator = PttWebPushDeduplicator()
        var pollUrl = initialMeta.pollUrl
        var longPollUrl = initialMeta.longPollUrl
        var polledOffset = PttWebHtmlParser.extractPollOffset(pollUrl) ?: initialMeta.offset
        var latestKnownSize = polledOffset
        var latestKnownSig = ""
        var latestCacheKey = ""
        var lastModified: String? = null
        var etag: String? = null
        var totalArticlePushes = initialArticle.pushes.size

        // === Immediate FULL catch-up: drain all queued chunks until we hit the real live tip ===
        val baselinePushes = initialArticle.pushes.toMutableList()
        try {
            when (val lp = fetchLongPoll(longPollUrl, articleUrl, null, null, quickLongPollClient)) {
                is LongPollResult.Data -> {
                    lastModified = lp.lastModified ?: lastModified
                    etag = lp.etag ?: etag
                    latestKnownSize = lp.size
                    latestKnownSig = lp.sig
                    latestCacheKey = lp.cacheKey
                    var catchUpRound = 0
                    while (latestKnownSize > polledOffset && catchUpRound < 6) {
                        catchUpRound++
                        when (val pr = fetchPollDelta(pollUrl, latestKnownSize, latestKnownSig, articleUrl)) {
                            is PollDeltaResult.Success -> {
                                val nextOff = PttWebHtmlParser.extractPollOffset(pr.nextPollUrl)
                                pollUrl = pr.nextPollUrl
                                val advanced = nextOff != null && nextOff > polledOffset
                                if (advanced) {
                                    polledOffset = nextOff!!
                                }
                                val catchUp = PttWebHtmlParser.parsePushFragment(
                                    pr.contentHtml,
                                    startLineNumber = totalArticlePushes + 1
                                )
                                if (catchUp.isNotEmpty()) {
                                    baselinePushes.addAll(catchUp)
                                    totalArticlePushes = baselinePushes.size
                                }
                                if (!advanced) break
                                delay(150L)
                            }
                            is PollDeltaResult.Refollow -> {
                                PttWebHtmlParser.buildRefollowPollUrl(pollUrl, latestCacheKey, latestKnownSize, latestKnownSig)?.let {
                                    pollUrl = it
                                    polledOffset = latestKnownSize
                                }
                                break
                            }
                        }
                    }
                }
                is LongPollResult.Idle,
                is LongPollResult.ResetCursors -> Unit
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Proceed directly into the live loop where retries & recovery handle it
        }

        ensureSession(session)
        deduplicator.seedBaseline(baselinePushes)
        isLiveStreamActive = true

        // Emit only a small preview slice on startup so we never dump 150 stale pushes at once
        if (initialPreviewCount > 0 && baselinePushes.isNotEmpty()) {
            val preview = baselinePushes.takeLast(initialPreviewCount.coerceAtMost(baselinePushes.size))
            totalPushesSeen += preview.size
            for (push in preview) {
                if (!isSessionActive(session)) break
                onPushReceived(push)
            }
        }

        publish(
            session = session,
            state = ConnectionState.MONITORING,
            message = "網頁實況串流中（即時推文 · 共 $totalArticlePushes 則）",
            lastUpdateMs = System.currentTimeMillis()
        )

        var pendingFlushRetries = 0
        var refollowFailures = 0
        var consecutiveErrors = 0

        while (true) {
            ensureSession(session)
            try {
                // Case A: longpoll already reported newer bytes that /poll hasn't flushed yet
                if (latestKnownSize > polledOffset && latestKnownSig.isNotEmpty()) {
                    when (val pr = fetchPollDelta(pollUrl, latestKnownSize, latestKnownSig, articleUrl)) {
                        is PollDeltaResult.Success -> {
                            consecutiveErrors = 0
                            refollowFailures = 0
                            val nextOff = PttWebHtmlParser.extractPollOffset(pr.nextPollUrl)
                            pollUrl = pr.nextPollUrl

                            val rawChunk = PttWebHtmlParser.parsePushFragment(
                                pr.contentHtml,
                                startLineNumber = totalArticlePushes + 1
                            )
                            val fresh = deduplicator.filterIncremental(rawChunk)
                            val now = System.currentTimeMillis()

                            if (fresh.isNotEmpty()) {
                                totalArticlePushes += fresh.size
                                totalPushesSeen += fresh.size
                                for (push in fresh) {
                                    if (!isSessionActive(session)) break
                                    onPushReceived(push)
                                }
                            }

                            val offsetAdvanced = nextOff != null && nextOff > polledOffset
                            if (offsetAdvanced) {
                                polledOffset = nextOff!!
                                pendingFlushRetries = 0
                                publish(
                                    session = session,
                                    state = ConnectionState.MONITORING,
                                    message = "網頁實況串流中（即時推文 · 共 $totalArticlePushes 則）",
                                    lastUpdateMs = now
                                )
                            } else if (fresh.isNotEmpty()) {
                                pendingFlushRetries = 0
                                publish(
                                    session = session,
                                    state = ConnectionState.MONITORING,
                                    message = "網頁實況串流中（即時推文 · 共 $totalArticlePushes 則）",
                                    lastUpdateMs = now
                                )
                            } else {
                                // Backend announced growth via longpoll but /poll hasn't flushed yet.
                                // Keep polling /poll directly every 1.2s; refresh longpoll quickly every 4th check
                                // without If-Modified-Since so it returns latest size/sig immediately.
                                pendingFlushRetries++
                                if (pendingFlushRetries % 4 == 0) {
                                    when (val lp = fetchLongPoll(longPollUrl, articleUrl, null, null, quickLongPollClient)) {
                                        is LongPollResult.Data -> {
                                            lastModified = lp.lastModified ?: lastModified
                                            etag = lp.etag ?: etag
                                            if (lp.size >= latestKnownSize) {
                                                latestKnownSize = lp.size
                                                latestKnownSig = lp.sig
                                                latestCacheKey = lp.cacheKey
                                            }
                                        }
                                        is LongPollResult.ResetCursors -> {
                                            lastModified = null
                                            etag = null
                                        }
                                        is LongPollResult.Idle -> Unit
                                    }
                                }
                                if (pendingFlushRetries >= MAX_PENDING_FLUSH_RETRIES) {
                                    pendingFlushRetries = 0
                                }
                                delay(PENDING_POLL_RETRY_MS)
                                continue
                            }

                            // If still behind after an advance, fetch again promptly; else go right to longpoll
                            if (latestKnownSize > polledOffset) {
                                delay(1000L)
                            }
                        }

                        is PollDeltaResult.Refollow -> {
                            consecutiveErrors = 0
                            refollowFailures++
                            val rebuilt = PttWebHtmlParser.buildRefollowPollUrl(
                                currentPollUrl = pollUrl,
                                cacheKey = latestCacheKey,
                                size = latestKnownSize,
                                sig = latestKnownSig
                            )
                            if (rebuilt != null && refollowFailures <= 2) {
                                pollUrl = rebuilt
                                polledOffset = latestKnownSize
                            } else {
                                // Re-bootstrap tokens from article HTML
                                val refreshed = PttWebHtmlParser.parseArticlePage(fetchHtml(articleUrl))
                                refreshed.pollingMeta?.let { meta ->
                                    pollUrl = meta.pollUrl
                                    longPollUrl = meta.longPollUrl
                                    polledOffset = PttWebHtmlParser.extractPollOffset(meta.pollUrl) ?: meta.offset
                                    latestKnownSize = polledOffset
                                    latestKnownSig = ""
                                    lastModified = null
                                    etag = null
                                }
                                refollowFailures = 0
                            }
                            delay(1000L)
                        }
                    }
                    continue
                }

                // Case B: caught up — block on PTT's /v1/longpoll until the next push arrives
                when (val lp = fetchLongPoll(longPollUrl, articleUrl, lastModified, etag, longPollHttpClient)) {
                    is LongPollResult.Data -> {
                        consecutiveErrors = 0
                        lastModified = lp.lastModified ?: lastModified
                        etag = lp.etag ?: etag
                        latestCacheKey = lp.cacheKey
                        if (lp.size > latestKnownSize || lp.sig != latestKnownSig) {
                            latestKnownSize = lp.size
                            latestKnownSig = lp.sig
                        }
                        if (lp.size <= polledOffset) {
                            delay(1000L)
                        }
                        // If lp.size > polledOffset, loop immediately into Case A to call /poll!
                    }
                    is LongPollResult.ResetCursors -> {
                        // Drop stale nginx-push-stream-module conditional headers and retry cleanly
                        consecutiveErrors = 0
                        lastModified = null
                        etag = null
                        delay(500L)
                    }
                    is LongPollResult.Idle -> {
                        // Normal long-poll idle timeout / 304 / Cloudflare 520-524
                        consecutiveErrors = 0
                        publish(
                            session = session,
                            state = ConnectionState.MONITORING,
                            message = "網頁實況串流中（等待新推文 · 共 $totalArticlePushes 則）",
                            lastUpdateMs = System.currentTimeMillis()
                        )
                        delay(1000L)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (httpErr: HttpStatusException) {
                ensureSession(session)
                if (httpErr.code == 404) {
                    publish(session, ConnectionState.ERROR, "文章不存在或已被刪除（HTTP 404）")
                    running.set(false)
                    return
                }
                consecutiveErrors++
                val backoffMs = if (httpErr.code == 429 || httpErr.code == 503) {
                    maxOf(15_000L, backoffMillis(consecutiveErrors))
                } else {
                    backoffMillis(consecutiveErrors)
                }
                publish(
                    session,
                    ConnectionState.RECONNECTING,
                    "PTT 實況回應 HTTP ${httpErr.code}${if (httpErr.detail.isNotBlank()) " (${httpErr.detail.take(60)})" else ""}，${backoffMs / 1000} 秒後重試…"
                )
                delay(backoffMs)
                if (consecutiveErrors >= 3) {
                    try {
                        val refreshed = PttWebHtmlParser.parseArticlePage(fetchHtml(articleUrl))
                        refreshed.pollingMeta?.let { meta ->
                            pollUrl = meta.pollUrl
                            longPollUrl = meta.longPollUrl
                            polledOffset = PttWebHtmlParser.extractPollOffset(meta.pollUrl) ?: meta.offset
                            latestKnownSize = polledOffset
                            latestKnownSig = ""
                            lastModified = null
                            etag = null
                        }
                        consecutiveErrors = 0
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                    }
                }
            } catch (t: Throwable) {
                ensureSession(session)
                consecutiveErrors++
                val backoffMs = backoffMillis(consecutiveErrors)
                publish(
                    session,
                    ConnectionState.RECONNECTING,
                    "串流暫時中斷（${t.message ?: "網路錯誤"}），${backoffMs / 1000} 秒後重連…"
                )
                delay(backoffMs)
            }
        }
    }

    private suspend fun runLegacyFullHtmlLoop(
        session: Long,
        articleUrl: String,
        initialArticle: ParsedWebArticle,
        initialPreviewCount: Int
    ) {
        val deduplicator = PttWebPushDeduplicator()
        val initialNew = deduplicator.diffNewPushes(initialArticle.pushes, initialPreviewCount)
        if (initialNew.isNotEmpty()) {
            totalPushesSeen += initialNew.size
            for (push in initialNew) {
                if (!isSessionActive(session)) break
                onPushReceived(push)
            }
        }

        publish(
            session = session,
            state = ConnectionState.MONITORING,
            message = "一般網頁輪詢中（此文無實況端點 · 共 ${initialArticle.pushes.size} 則）",
            lastUpdateMs = System.currentTimeMillis()
        )

        var errorCount = 0
        while (true) {
            delay(maxOf(refreshIntervalMs, 5000L))
            ensureSession(session)
            try {
                val parsed = PttWebHtmlParser.parseArticlePage(fetchHtml(articleUrl))
                ensureSession(session)
                errorCount = 0
                val fresh = deduplicator.diffNewPushes(parsed.pushes, initialPreviewCount)
                if (fresh.isNotEmpty()) {
                    totalPushesSeen += fresh.size
                    for (push in fresh) {
                        if (!isSessionActive(session)) break
                        onPushReceived(push)
                    }
                }
                publish(
                    session = session,
                    state = ConnectionState.MONITORING,
                    message = "一般網頁輪詢中（共 ${parsed.pushes.size} 則）",
                    lastUpdateMs = System.currentTimeMillis()
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                ensureSession(session)
                errorCount++
                val backoffMs = backoffMillis(errorCount)
                publish(
                    session,
                    ConnectionState.RECONNECTING,
                    "讀取失敗（${t.message ?: "網路錯誤"}），${backoffMs / 1000} 秒後重試…"
                )
                delay(backoffMs)
            }
        }
    }

    /**
     * Picks the newest article matching [keyword]. Checks both pinned posts on `index.html`
     * (many LIVE / 閒聊 threads are pinned) and board search results, preferring the newest.
     */
    private suspend fun resolveLatestArticle(board: String, keyword: String): PttWebArticleSummary? {
        val (indexArticles, _) = PttWebHtmlParser.parseArticleList(fetchHtml(indexUrl(board)))

        if (keyword.isBlank()) {
            return indexArticles.firstOrNull { !it.isPinned } ?: indexArticles.firstOrNull()
        }

        val indexMatch = indexArticles
            .filter { it.title.contains(keyword, ignoreCase = true) }
            .maxByOrNull { PttWebHtmlParser.articleEpoch(it.url) }

        val searchMatch = try {
            PttWebHtmlParser.parseArticleList(fetchHtml(searchUrl(board, keyword)))
                .first
                .maxByOrNull { PttWebHtmlParser.articleEpoch(it.url) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }

        return listOfNotNull(searchMatch, indexMatch)
            .maxByOrNull { PttWebHtmlParser.articleEpoch(it.url) }
    }

    private sealed interface LongPollResult {
        data object Idle : LongPollResult
        data object ResetCursors : LongPollResult
        data class Data(
            val size: Long,
            val sig: String,
            val cacheKey: String,
            val lastModified: String?,
            val etag: String?
        ) : LongPollResult
    }

    private sealed interface PollDeltaResult {
        data class Success(val contentHtml: String, val nextPollUrl: String) : PollDeltaResult
        data object Refollow : PollDeltaResult
    }

    private suspend fun fetchLongPoll(
        longPollUrl: String,
        refererUrl: String,
        lastModified: String?,
        etag: String?,
        client: OkHttpClient
    ): LongPollResult {
        val reqBuilder = baseRequestBuilder(longPollUrl)
            .header("Referer", refererUrl)
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Accept", "application/json, text/javascript, */*; q=0.01")
        // PTT's nginx-push-stream-module can return HTTP 400 "Message ID invalid" when
        // If-None-Match carries a stale/0 message tag across nodes. Only send non-zero ETag.
        if (!lastModified.isNullOrBlank()) reqBuilder.header("If-Modified-Since", lastModified)
        if (!etag.isNullOrBlank() && etag.trim() != "0") reqBuilder.header("If-None-Match", etag)

        return try {
            val response = client.newCall(reqBuilder.build()).await()
            response.use { resp ->
                when (resp.code) {
                    304, 520, 524 -> LongPollResult.Idle
                    400 -> LongPollResult.ResetCursors
                    200 -> {
                        val body = resp.body?.string().orEmpty()
                        if (body.isBlank() || body.trimStart().startsWith("<")) {
                            return LongPollResult.Idle
                        }
                        val json = JSONObject(body)
                        val size = json.optLong("size", -1L)
                        val sig = json.optString("sig", "")
                        val cacheKey = json.optString("cacheKey", "")
                        if (size < 0L || sig.isBlank()) {
                            LongPollResult.Idle
                        } else {
                            LongPollResult.Data(
                                size = size,
                                sig = sig,
                                cacheKey = cacheKey,
                                lastModified = resp.header("Last-Modified"),
                                etag = resp.header("Etag") ?: resp.header("ETag")
                            )
                        }
                    }
                    else -> {
                        val errBody = resp.body?.string().orEmpty().take(120)
                        throw HttpStatusException(resp.code, "longpoll: $errBody")
                    }
                }
            }
        } catch (_: SocketTimeoutException) {
            LongPollResult.Idle
        }
    }

    private suspend fun fetchPollDelta(
        pollUrl: String,
        size: Long,
        sig: String,
        refererUrl: String
    ): PollDeltaResult {
        val encodedSig = URLEncoder.encode(sig, "UTF-8")
        val sep = if (pollUrl.contains('?')) "&" else "?"
        val url = "$pollUrl${sep}size=$size&size-sig=$encodedSig"
        val req = baseRequestBuilder(url)
            .header("Referer", refererUrl)
            .header("X-Requested-With", "XMLHttpRequest")
            .header("Accept", "application/json, text/javascript, */*; q=0.01")
            .build()

        val response = okHttpClient.newCall(req).await()
        response.use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string().orEmpty().take(120)
                throw HttpStatusException(resp.code, "poll: $errBody")
            }
            val body = resp.body?.string() ?: throw IOException("Empty /poll body")
            val json = JSONObject(body)
            return if (json.optBoolean("success", false)) {
                val contentHtml = json.optString("contentHtml", "")
                val nextPollRaw = json.optString("pollUrl", "")
                val nextPollUrl = if (nextPollRaw.isNotBlank()) {
                    PttWebHtmlParser.normalizePttUrl(nextPollRaw)
                } else {
                    pollUrl
                }
                PollDeltaResult.Success(contentHtml = contentHtml, nextPollUrl = nextPollUrl)
            } else {
                PollDeltaResult.Refollow
            }
        }
    }

    private fun indexUrl(board: String) = "${PttWebHtmlParser.PTT_WEB_ORIGIN}/bbs/$board/index.html"

    private fun searchUrl(board: String, keyword: String): String {
        val encoded = URLEncoder.encode(keyword.trim(), "UTF-8")
        return "${PttWebHtmlParser.PTT_WEB_ORIGIN}/bbs/$board/search?q=$encoded"
    }

    private suspend fun fetchHtml(url: String): String {
        val response = okHttpClient.newCall(buildHtmlRequest(url)).await()
        response.use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string().orEmpty().take(120)
                throw HttpStatusException(resp.code, "poll: $errBody")
            }
            return resp.body?.string() ?: throw IOException("Empty response body")
        }
    }

    private fun buildHtmlRequest(url: String): Request = baseRequestBuilder(url)
        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .header("Cache-Control", "no-cache")
        .header("Pragma", "no-cache")
        .build()

    private fun baseRequestBuilder(url: String): Request.Builder = Request.Builder()
        .url(url)
        .header("Cookie", "over18=1")
        .header(
            "User-Agent",
            "Mozilla/5.0 (Linux; Android 14; SM-F9560) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        )
        .header("Accept-Language", "zh-TW,zh;q=0.9,en;q=0.8")

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            try {
                cancel()
            } catch (_: Throwable) {
            }
        }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) {
                    cont.resume(response)
                } else {
                    response.close()
                }
            }
        })
    }

    private fun clampInterval(sec: Float): Long =
        (sec * 1000f).toLong().coerceIn(1500L, 30_000L)

    private fun backoffMillis(attempt: Int): Long =
        (3000L * (1L shl (attempt - 1).coerceIn(0, 3))).coerceAtMost(20_000L)

    private fun publish(
        session: Long,
        state: ConnectionState,
        message: String,
        lastUpdateMs: Long = _status.value.lastUpdateEpochMs
    ) {
        if (activeSession != session) return
        writeStatus(state, message, lastUpdateMs)
    }

    private fun writeStatus(state: ConnectionState, message: String, lastUpdateMs: Long) {
        _status.value = StatusSnapshot(
            state = state,
            message = message,
            board = currentBoard,
            articleLabel = currentArticleLabel,
            totalPushesSeen = totalPushesSeen,
            lastUpdateEpochMs = lastUpdateMs,
            screenPreview = ""
        )
    }

    private class HttpStatusException(val code: Int, val detail: String = "") : IOException("HTTP $code $detail")

    companion object {
        private const val INITIAL_PREVIEW_COUNT = 6
        private const val PENDING_POLL_RETRY_MS = 1200L
        private const val MAX_PENDING_FLUSH_RETRIES = 20
    }
}
