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
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Login-free PTT Web polling client (`https://www.ptt.cc/bbs/...`).
 *
 * - Sends `Cookie: over18=1` automatically so 18+ boards like `Gossiping` work out of the box.
 * - Every monitoring session is tagged with a session id, so a late network response from a
 *   previous session can never leak old pushes or overwrite the status of the new session.
 * - Network calls are truly cancellable (OkHttp `Call.cancel()` on coroutine cancellation).
 * - Adaptive polling: slows down gently while an article is quiet, snaps back on new pushes.
 */
class PttWebClient(
    private val onPushReceived: (PttPush) -> Unit
) {
    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(StatusSnapshot())
    val status: StateFlow<StatusSnapshot> = _status.asStateFlow()

    private val running = AtomicBoolean(false)
    private val sessionCounter = AtomicLong(0L)

    @Volatile
    private var activeSession: Long = 0L

    @Volatile
    private var refreshIntervalMs: Long = 3000L

    @Volatile
    private var currentBoard: String = "Baseball"

    @Volatile
    private var currentArticleLabel: String = ""

    @Volatile
    private var totalPushesSeen: Int = 0

    private var monitorJob: Job? = null

    fun isRunning(): Boolean = running.get()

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
        refreshIntervalSec: Float = 3.0f,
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
        // Invalidate any in-flight session so late responses are discarded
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
        val deduplicator = PttWebPushDeduplicator()
        var articleUrl = directUrl
        var errorCount = 0
        var idleStreak = 0

        while (true) {
            ensureSession(session)
            try {
                // Step 1: Resolve article URL if user didn't pick a specific one
                if (articleUrl.isNullOrBlank()) {
                    publish(session, ConnectionState.ENTERING_BOARD, "免登入載入 $board 板文章列表中…")
                    val resolved = resolveLatestArticle(board, keyword)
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
                    deduplicator.reset()
                }

                // Step 2: Poll the full article page (ptt.cc supports neither Range nor ETag;
                // OkHttp transparently requests gzip, which shrinks the page ~5x).
                val html = fetchHtml(articleUrl)
                ensureSession(session)
                val now = System.currentTimeMillis()
                errorCount = 0

                val parsed = PttWebHtmlParser.parseArticlePage(html)
                if (parsed.title.isNotBlank()) {
                    currentArticleLabel = parsed.title
                }
                val newPushes = deduplicator.diffNewPushes(parsed.pushes, initialPreviewCount)
                if (newPushes.isNotEmpty()) {
                    idleStreak = 0
                    totalPushesSeen += newPushes.size
                    for (push in newPushes) {
                        if (!isSessionActive(session)) break
                        onPushReceived(push)
                    }
                } else {
                    idleStreak++
                }

                val nextDelay = adaptiveDelayMs(idleStreak)
                publish(
                    session = session,
                    state = ConnectionState.MONITORING,
                    message = "免登入監控中（共 ${parsed.pushes.size} 則 · 每 ${"%.1f".format(nextDelay / 1000f)} 秒刷新）",
                    lastUpdateMs = now
                )

                delay(nextDelay)
            } catch (ce: CancellationException) {
                throw ce
            } catch (httpErr: HttpStatusException) {
                ensureSession(session)
                if (httpErr.code == 404) {
                    publish(session, ConnectionState.ERROR, "文章不存在或已被刪除（HTTP 404）")
                    running.set(false)
                    return
                }
                errorCount++
                val backoffMs = if (httpErr.code == 429 || httpErr.code == 503) {
                    maxOf(15_000L, backoffMillis(errorCount))
                } else {
                    backoffMillis(errorCount)
                }
                publish(
                    session,
                    ConnectionState.RECONNECTING,
                    "PTT 網頁回應 HTTP ${httpErr.code}，${backoffMs / 1000} 秒後重試…"
                )
                delay(backoffMs)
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

    private fun indexUrl(board: String) = "${PttWebHtmlParser.PTT_WEB_ORIGIN}/bbs/$board/index.html"

    private fun searchUrl(board: String, keyword: String): String {
        val encoded = URLEncoder.encode(keyword.trim(), "UTF-8")
        return "${PttWebHtmlParser.PTT_WEB_ORIGIN}/bbs/$board/search?q=$encoded"
    }

    private suspend fun fetchHtml(url: String): String {
        val response = okHttpClient.newCall(buildRequest(url)).await()
        response.use { resp ->
            if (!resp.isSuccessful) {
                throw HttpStatusException(resp.code)
            }
            return resp.body?.string() ?: throw IOException("Empty response body")
        }
    }

    private fun buildRequest(url: String): Request = Request.Builder()
        .url(url)
        .header("Cookie", "over18=1")
        .header(
            "User-Agent",
            "Mozilla/5.0 (Linux; Android 14; SM-F9560) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
        )
        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .header("Accept-Language", "zh-TW,zh;q=0.9,en;q=0.8")
        // ptt.cc replies with `Cache-Control: max-age=900, public`; force fresh content
        .header("Cache-Control", "no-cache")
        .header("Pragma", "no-cache")
        .build()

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

    private fun adaptiveDelayMs(idleStreak: Int): Long {
        val factor = 1f + idleStreak.coerceIn(0, 6) * 0.25f // up to 2.5x while quiet
        return (refreshIntervalMs * factor).toLong().coerceAtMost(MAX_ADAPTIVE_DELAY_MS)
    }

    private fun clampInterval(sec: Float): Long =
        (sec * 1000f).toLong().coerceIn(2000L, 30_000L)

    private fun backoffMillis(attempt: Int): Long =
        (3000L * (1L shl (attempt - 1).coerceIn(0, 3))).coerceAtMost(20_000L)

    /** Publishes status only if [session] is still the current session. */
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

    private class HttpStatusException(val code: Int) : IOException("HTTP $code")

    companion object {
        private const val INITIAL_PREVIEW_COUNT = 8
        private const val MAX_ADAPTIVE_DELAY_MS = 15_000L
    }
}
