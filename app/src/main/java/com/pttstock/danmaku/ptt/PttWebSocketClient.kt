package com.pttstock.danmaku.ptt

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Direct WebSocket client for PTT official server (`wss://ws.ptt.cc/bbs`) — true ~1s real-time.
 *
 * Dual-charset login architecture (verified live against `wss://ws.ptt.cc/bbs`):
 * - PTT's username field accepts max 12 chars. Appending `,` to request UTF-8 only works for
 *   usernames <= 11 chars; 12-char usernames truncate the comma and stay in Big5.
 * - Even when UTF-8 is negotiated, PTT switches back to Big5 for certain login error messages
 *   (e.g. `密碼不對或無此帳號`).
 * - We feed incoming bytes into BOTH a UTF-8 screen and a Big5 screen throughout the entire
 *   login phase, detect the active session charset automatically, and encode `/keyword` searches
 *   using that detected charset.
 */
class PttWebSocketClient(
    private val onPushReceived: (PttPush) -> Unit
) {
    companion object {
        private fun logD(msg: String) {
            try { Log.d(TAG, msg) } catch (_: Throwable) { println("[$TAG] $msg") }
        }

        private fun logW(msg: String) {
            try { Log.w(TAG, msg) } catch (_: Throwable) { println("[$TAG] WARN: $msg") }
        }

        private const val TAG = "PttWebSocketClient"
        private const val PTT_WS_URL = "wss://ws.ptt.cc/bbs"
        private const val PTT_ORIGIN = "https://term.ptt.cc"

        private val BIG5_CHARSET: Charset = Charset.forName("Big5")
        private val CONTROL_CHAR_REGEX = Regex("""[\u0000-\u001F\u007F]""")
        private val BOARD_ALLOWED_REGEX = Regex("""[^A-Za-z0-9_.-]""")

        internal fun sanitizeTerminalInput(raw: String): String =
            raw.replace(CONTROL_CHAR_REGEX, "").trim()

        internal fun sanitizeBoardName(raw: String): String =
            raw.replace(BOARD_ALLOWED_REGEX, "").ifBlank { "Baseball" }

        /**
         * Formats username input for PTT login:
         * - `<= 11` chars: appends `,` to request UTF-8 mode.
         * - `>= 12` chars: sends verbatim (Big5) so PTT doesn't truncate the trailing comma.
         */
        internal fun formatUsernameForLogin(username: String): String {
            val clean = sanitizeTerminalInput(username).trimEnd(',')
            return if (clean.length <= 11) "$clean," else clean
        }

        /**
         * Checks ONLY the bottom 2 terminal rows for PTT's search-not-found status message so normal
         * article titles containing "沒有" never trigger a false abort.
         */
        internal fun isSearchNotFoundBanner(screenLines: List<String>): Boolean {
            val tail = screenLines.takeLast(2).joinToString(" ")
            return tail.contains("找不到") ||
                tail.contains("沒有符合") ||
                tail.contains("無符合") ||
                tail.contains("未找到")
        }

        /** Selects whichever screen text has fewer Unicode replacement characters (`\uFFFD`). */
        internal fun pickCleanerScreen(utf8Text: String, big5Text: String): String {
            val uBad = utf8Text.count { it == '\uFFFD' }
            val bBad = big5Text.count { it == '\uFFFD' }
            return if (bBad < uBad) big5Text else utf8Text
        }

        internal fun encodeForSession(text: String, useUtf8: Boolean): ByteArray =
            text.toByteArray(if (useUtf8) Charsets.UTF_8 else BIG5_CHARSET)

        internal fun detectFatalLoginError(combinedText: String): String? = when {
            combinedText.contains("密碼不對") ||
                combinedText.contains("無此帳號") ||
                combinedText.contains("錯誤的代號") ->
                "PTT 帳號或密碼錯誤，請檢查帳號大小寫與密碼"
            combinedText.contains("登入太頻繁") ->
                "PTT 提示登入太頻繁，請稍候 1 分鐘再試"
            combinedText.contains("重複登入過多") || combinedText.contains("連線數過多") ->
                "同時登入數已達上限，請開啟下方「重複登入時剔除其他連線」或關閉其他 PTT 連線"
            combinedText.contains("兩階段驗證") ||
                combinedText.contains("Authenticator") ||
                combinedText.contains("13 碼") ||
                combinedText.contains("驗證碼") ||
                (combinedText.contains("聯絡信箱") && combinedText.contains("驗證")) ->
                "此帳號需要完成 PTT 聯絡信箱或兩階段驗證，請先用 term.ptt.cc 登入處理"
            else -> null
        }

        internal fun isLoginPasswordPrompt(text: String): Boolean =
            text.contains("請輸入您的密碼") || text.contains("密碼:")
    }

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val utf8Screen = Vt100Screen().apply { setUtf8Mode(true) }
    private val big5Screen = Vt100Screen().apply { setUtf8Mode(false) }
    private val pushParser = PttPushParser()

    private val _status = MutableStateFlow(StatusSnapshot())
    val status: StateFlow<StatusSnapshot> = _status.asStateFlow()

    private val _pushes = MutableSharedFlow<PttPush>(extraBufferCapacity = 128)
    val pushes: SharedFlow<PttPush> = _pushes.asSharedFlow()

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var username: String = ""
    @Volatile private var password: String = ""
    @Volatile private var target: ArticleTarget = ArticleTarget("Baseball", "LIVE")
    @Volatile private var refreshIntervalMs: Long = 1000L
    @Volatile private var initialPreviewCount: Int = 5
    @Volatile private var kickDuplicateLogin: Boolean = false

    private val running = AtomicBoolean(false)
    private val fatalError = AtomicBoolean(false)

    // Session step flags
    @Volatile private var sentUsername = false
    @Volatile private var sentPassword = false
    @Volatile private var detectedUtf8 = false
    @Volatile private var charsetLocked = false
    @Volatile private var reachedMainMenu = false
    @Volatile private var sentBoardJump = false
    @Volatile private var sentBoardName = false
    @Volatile private var sentArticleOpen = false
    @Volatile private var enteredArticle = false
    @Volatile private var articleTitle = ""
    @Volatile private var totalPushesSeen = 0
    @Volatile private var reconnectAttempt = 0
    @Volatile private var lastStageLabel = ""
    @Volatile private var lastStageChangeMs = 0L

    private val lastActionAtMs = AtomicLong(0L)
    private val lastFrameAtMs = AtomicLong(0L)

    private var monitorJob: Job? = null
    private var reconnectJob: Job? = null

    fun start(
        username: String,
        password: String,
        target: ArticleTarget,
        refreshIntervalSec: Float = 1.5f,
        showLatestOnStart: Boolean = true,
        kickDuplicateLogin: Boolean = false
    ) {
        stopInternal(resetStatus = false)

        this.username = sanitizeTerminalInput(username).trimEnd(',')
        this.password = password.replace(CONTROL_CHAR_REGEX, "")
        this.target = ArticleTarget(
            board = sanitizeBoardName(target.board),
            keyword = sanitizeTerminalInput(target.keyword)
        )
        this.refreshIntervalMs = clampRefreshMs(refreshIntervalSec)
        this.initialPreviewCount = if (showLatestOnStart) 5 else 0
        this.kickDuplicateLogin = kickDuplicateLogin
        this.totalPushesSeen = 0
        this.articleTitle = ""
        this.reconnectAttempt = 0

        running.set(true)
        fatalError.set(false)
        pushParser.reset()

        connectOnce()
    }

    fun updateRefreshInterval(refreshIntervalSec: Float) {
        refreshIntervalMs = clampRefreshMs(refreshIntervalSec)
    }

    fun isRunning(): Boolean = running.get()

    fun stop() {
        stopInternal(resetStatus = true)
    }

    fun destroy() {
        stopInternal(resetStatus = false)
        scope.cancel()
        okHttpClient.dispatcher.executorService.shutdown()
    }

    private fun clampRefreshMs(sec: Float): Long =
        (sec * 1000f).toLong().coerceIn(800L, 15_000L)

    private fun stopInternal(resetStatus: Boolean) {
        running.set(false)
        monitorJob?.cancel()
        monitorJob = null
        reconnectJob?.cancel()
        reconnectJob = null

        val ws = webSocket
        webSocket = null
        if (ws != null) {
            try {
                ws.close(1000, "User stopped")
            } catch (_: Throwable) {
            }
        }

        if (resetStatus) {
            username = ""
            password = ""
            updateStatus(ConnectionState.IDLE, "已停止")
        }
    }

    private fun connectOnce() {
        if (!running.get()) return

        resetSessionFlags()
        utf8Screen.reset()
        utf8Screen.setUtf8Mode(true)
        big5Screen.reset()
        big5Screen.setUtf8Mode(false)

        updateStage(
            state = if (reconnectAttempt == 0) ConnectionState.CONNECTING else ConnectionState.RECONNECTING,
            message = if (reconnectAttempt == 0) "連線至 wss://ws.ptt.cc/bbs…" else "斷線重連中（第 $reconnectAttempt 次）…",
            stageKey = "connecting"
        )

        val request = Request.Builder()
            .url(PTT_WS_URL)
            .header("Origin", PTT_ORIGIN)
            .header("User-Agent", "Mozilla/5.0 (Android) PttLiveDanmaku/1.2")
            .build()

        webSocket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                logD("WebSocket opened")
                reconnectAttempt = 0
                lastFrameAtMs.set(System.currentTimeMillis())
                updateStage(ConnectionState.LOGGING_IN, "已連線，等待 PTT 登入畫面…", "wait_login")
                startStateMachineLoop()
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                val raw = bytes.toByteArray()
                lastFrameAtMs.set(System.currentTimeMillis())
                // Always feed both screens during login so Big5 switchbacks & 12-char usernames never garble
                if (!reachedMainMenu || detectedUtf8) {
                    utf8Screen.feedBytes(raw)
                }
                if (!reachedMainMenu || !detectedUtf8) {
                    big5Screen.feedBytes(raw)
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                lastFrameAtMs.set(System.currentTimeMillis())
                if (!reachedMainMenu || detectedUtf8) {
                    utf8Screen.feedText(text)
                }
                if (!reachedMainMenu || !detectedUtf8) {
                    big5Screen.feedText(text)
                }
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                logD("WebSocket closed: $code $reason")
                if (running.get() && !fatalError.get()) {
                    scheduleReconnect("PTT 連線中斷（$code）")
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                logW("WebSocket failure: ${t.message}")
                if (running.get() && !fatalError.get()) {
                    scheduleReconnect("連線失敗：${t.message ?: "網路錯誤"}")
                }
            }
        })
    }

    private fun resetSessionFlags() {
        sentUsername = false
        sentPassword = false
        detectedUtf8 = false
        charsetLocked = false
        reachedMainMenu = false
        sentBoardJump = false
        sentBoardName = false
        sentArticleOpen = false
        enteredArticle = false
        lastStageLabel = ""
        lastStageChangeMs = System.currentTimeMillis()
        lastActionAtMs.set(0L)
    }

    private fun activeScreen(): Vt100Screen =
        if (detectedUtf8) utf8Screen else big5Screen

    private fun startStateMachineLoop() {
        monitorJob?.cancel()
        monitorJob = scope.launch {
            var lastRefreshMs = 0L
            var waitingAfterRefresh = false

            while (isActive && running.get() && !fatalError.get()) {
                val now = System.currentTimeMillis()
                val text = combinedScreenText()

                if (!enteredArticle) {
                    stepNavigation(text, now)
                    delay(180L)
                    continue
                }

                // === MONITORING STATE ===
                val curScreen = activeScreen()
                val curText = curScreen.getScreenText()
                if (isBoardListScreen(curText) && !isArticleViewerScreen(curText)) {
                    logW("Detected board list while monitoring; re-opening article")
                    enteredArticle = false
                    sentArticleOpen = false
                    delay(200L)
                    continue
                }

                if (waitingAfterRefresh) {
                    val lines = curScreen.getLines()
                    val statusLine = lines.lastOrNull().orEmpty()
                    val frameSettled = (now - lastFrameAtMs.get()) >= 120L
                    val atBottom = statusLine.contains("100%") || statusLine.contains("目前顯示")
                    val waitedLongEnough = (now - lastRefreshMs) >= 950L

                    if ((atBottom && frameSettled) || waitedLongEnough) {
                        if (articleTitle.isEmpty()) {
                            PttPushParser.extractArticleTitle(lines)?.let { articleTitle = it }
                        }
                        val newPushes = pushParser.extractNewPushes(lines, initialPreviewCount)
                        if (newPushes.isNotEmpty()) {
                            totalPushesSeen += newPushes.size
                            for (push in newPushes) {
                                _pushes.tryEmit(push)
                                onPushReceived(push)
                            }
                        }
                        updateStatus(
                            state = ConnectionState.MONITORING,
                            message = "WebSocket 1秒即時監控中（每 ${"%.1f".format(refreshIntervalMs / 1000f)} 秒刷新）",
                            lastUpdateMs = now
                        )
                        waitingAfterRefresh = false
                        lastRefreshMs = now
                    }
                    delay(80L)
                    continue
                }

                // Fast `q` -> `r` -> `$` live refresh cycle
                if (now - lastRefreshMs >= refreshIntervalMs) {
                    sendKeys("q")
                    delay(90L)
                    sendKeys("r")
                    delay(110L)
                    sendKeys("$")
                    lastRefreshMs = System.currentTimeMillis()
                    waitingAfterRefresh = true
                }

                delay(80L)
            }
        }
    }

    private suspend fun stepNavigation(text: String, now: Long) {
        // 1. Detect fatal auth / verification / session errors across BOTH charsets
        detectFatalLoginError(text)?.let { errMsg ->
            fatalError.set(true)
            running.set(false)
            updateStatus(ConnectionState.ERROR, errMsg)
            webSocket?.close(1000, "Auth/login error")
            return
        }

        // Auto-detect actual charset right after username submission
        if (sentUsername && !charsetLocked) {
            val uText = utf8Screen.getScreenText()
            val bText = big5Screen.getScreenText()
            when {
                isLoginPasswordPrompt(uText) -> {
                    detectedUtf8 = true
                    charsetLocked = true
                }
                isLoginPasswordPrompt(bText) -> {
                    detectedUtf8 = false
                    charsetLocked = true
                }
            }
        }

        // Watchdog: if stuck in the same login/nav stage for > 8s, show the real terminal line!
        if (now - lastStageChangeMs > 8000L && lastStageLabel.isNotEmpty()) {
            val preview = bestPreviewText()
            val lastNonBlank = preview.lines().lastOrNull { it.isNotBlank() }?.take(48).orEmpty()
            val state = when {
                sentBoardName -> ConnectionState.OPENING_ARTICLE
                sentBoardJump -> ConnectionState.ENTERING_BOARD
                else -> ConnectionState.LOGGING_IN
            }
            val hint = if (lastNonBlank.isNotEmpty()) {
                "等待 PTT 回應（目前畫面：$lastNonBlank）"
            } else {
                "等待 PTT 回應逾時，請展開下方終端機預覽確認"
            }
            updateStatus(state, hint)
        }

        // Slight throttle so PTT renders each screen transition cleanly
        if (now - lastActionAtMs.get() < 280L) return

        // 2. Username prompt (<=11 chars adds `,` for UTF-8; 12-char stays Big5)
        if (!sentUsername && (text.contains("請輸入代號") || text.contains("guest"))) {
            sentUsername = true
            lastActionAtMs.set(now)
            val loginUser = formatUsernameForLogin(username)
            val modeNote = if (loginUser.endsWith(",")) "UTF-8" else "Big5"
            updateStage(ConnectionState.LOGGING_IN, "送出帳號（$modeNote 模式）…", "sent_user")
            sendKeys("$loginUser\r")
            return
        }

        // 3. Password prompt
        if (sentUsername && !sentPassword && isLoginPasswordPrompt(text)) {
            sentPassword = true
            lastActionAtMs.set(now)
            updateStage(ConnectionState.LOGGING_IN, "驗證密碼中…", "sent_pass")
            sendKeys("$password\r")
            return
        }

        // 4. Post-login interactive prompts
        if (sentPassword && !reachedMainMenu) {
            if (text.contains("刪除其他重複登入") || text.contains("您想刪除其他重複登入")) {
                lastActionAtMs.set(now)
                val answer = if (kickDuplicateLogin) "y" else "n"
                val desc = if (kickDuplicateLogin) "剔除其他連線" else "保留其他連線"
                updateStage(ConnectionState.LOGGING_IN, "處理重複登入提示（$desc）…", "dup_login")
                sendKeys("$answer\r")
                return
            }
            if (text.contains("錯誤嘗試的記錄")) {
                lastActionAtMs.set(now)
                updateStage(ConnectionState.LOGGING_IN, "跳過錯誤嘗試記錄提示…", "wrong_log")
                sendKeys("n\r")
                return
            }
            if (text.contains("尚未完成")) {
                lastActionAtMs.set(now)
                updateStage(ConnectionState.LOGGING_IN, "跳過未完成文章草稿提示…", "draft")
                sendKeys("q\r")
                return
            }
            if (text.contains("請按任意鍵") ||
                text.contains("按任意鍵") ||
                text.contains("按任何鍵") ||
                text.contains("請按空白鍵") ||
                text.contains("Press any key", ignoreCase = true)
            ) {
                lastActionAtMs.set(now)
                updateStage(ConnectionState.LOGGING_IN, "進入 PTT 主畫面中…", "any_key")
                sendKeys("\r")
                return
            }
        }

        // Confirm 18+ board entry or board splash notices (e.g. Gossiping / Baseball)
        if (sentBoardName && !enteredArticle && (
                text.contains("已滿十八歲") ||
                    text.contains("未滿十八歲") ||
                    text.contains("成人內容") ||
                    text.contains("請按任意鍵") ||
                    text.contains("按任何鍵") ||
                    text.contains("請按空白鍵")
                )
        ) {
            lastActionAtMs.set(now)
            val key = if (text.contains("[y/N]", ignoreCase = true) || text.contains("按 y", ignoreCase = true)) {
                "y\r"
            } else {
                "\r"
            }
            sendKeys(key)
            return
        }

        // 5. Article viewer opened -> jump to end and start monitoring!
        if (sentArticleOpen && isArticleViewerScreen(text)) {
            lastActionAtMs.set(now)
            val lines = activeScreen().getLines()
            PttPushParser.extractArticleTitle(lines)?.let { articleTitle = it }
            sendKeys("$")
            delay(280L)
            val bottomLines = activeScreen().getLines()
            val initialPushes = pushParser.extractNewPushes(bottomLines, initialPreviewCount)
            if (initialPushes.isNotEmpty()) {
                totalPushesSeen += initialPushes.size
                for (push in initialPushes) {
                    _pushes.tryEmit(push)
                    onPushReceived(push)
                }
            }
            enteredArticle = true
            updateStage(
                state = ConnectionState.MONITORING,
                message = "已進入文章，開始 1 秒即時監控推文！",
                stageKey = "monitoring",
                lastUpdateMs = System.currentTimeMillis()
            )
            return
        }

        // 6. Inside target board -> open latest matching article (or newest post if keyword blank)
        if (sentBoardName && isBoardListScreen(text) && !sentArticleOpen) {
            sentArticleOpen = true
            lastActionAtMs.set(now)
            val t = target
            if (t.keyword.isBlank()) {
                updateStage(ConnectionState.OPENING_ARTICLE, "開啟 ${t.board} 板最新文章中…", "open_latest")
                sendKeys("$")
                delay(200L)
                sendKeys("\r")
                return
            }

            updateStage(ConnectionState.OPENING_ARTICLE, "搜尋「${t.keyword}」最新文章中…", "search_article")
            sendEncodedText("/${t.keyword}\r")
            delay(550L)
            val afterLines = activeScreen().getLines()
            if (isSearchNotFoundBanner(afterLines)) {
                fatalError.set(true)
                running.set(false)
                updateStatus(ConnectionState.ERROR, "在 ${t.board} 板找不到包含「${t.keyword}」的文章")
                webSocket?.close(1000, "Keyword not found")
                return
            }
            sendKeys("$")
            delay(200L)
            sendKeys("\r")
            return
        }

        // 7. Board name prompt after pressing `s`
        if (sentBoardJump && !sentBoardName && text.contains("請輸入看板名稱")) {
            sentBoardName = true
            lastActionAtMs.set(now)
            updateStage(ConnectionState.ENTERING_BOARD, "進入 ${target.board} 板…", "sent_board")
            sendKeys("${target.board}\r")
            return
        }

        // 8. Main menu reached -> lock charset and press `s` to jump to board
        if (sentPassword && !sentBoardJump && isMainMenuScreen(text)) {
            if (!reachedMainMenu) {
                reachedMainMenu = true
                // Re-confirm charset using whichever screen cleanly rendered main menu
                val uMenu = isMainMenuScreen(utf8Screen.getScreenText())
                val bMenu = isMainMenuScreen(big5Screen.getScreenText())
                if (uMenu && !bMenu) detectedUtf8 = true
                else if (bMenu && !uMenu) detectedUtf8 = false
            }
            sentBoardJump = true
            lastActionAtMs.set(now)
            updateStage(ConnectionState.ENTERING_BOARD, "登入成功，切換至 ${target.board} 板…", "board_jump")
            sendKeys("s")
            return
        }
    }

    private fun combinedScreenText(): String =
        if (!reachedMainMenu) {
            utf8Screen.getScreenText() + "\n" + big5Screen.getScreenText()
        } else {
            activeScreen().getScreenText()
        }

    private fun bestPreviewText(): String =
        if (!reachedMainMenu) {
            pickCleanerScreen(utf8Screen.getScreenText(), big5Screen.getScreenText())
        } else {
            activeScreen().getScreenText()
        }

    private fun isMainMenuScreen(text: String): Boolean =
        text.contains("主功能表") ||
            text.contains("(F)avorite") ||
            text.contains("(C)lass") ||
            text.contains("我的最愛")

    private fun isBoardListScreen(text: String): Boolean =
        (text.contains("看板《") || text.contains("文章選讀")) &&
            !text.contains("瀏覽 第")

    private fun isArticleViewerScreen(text: String): Boolean =
        text.contains("瀏覽 第") ||
            text.contains("目前顯示:") ||
            text.contains("目前顯示：") ||
            (text.contains("(y)回應") && text.contains("推文"))

    private fun sendKeys(asciiKeys: String) {
        sendRawBytes(asciiKeys.toByteArray(Charsets.US_ASCII))
    }

    private fun sendEncodedText(text: String) {
        sendRawBytes(encodeForSession(text, detectedUtf8))
    }

    private fun sendRawBytes(bytes: ByteArray) {
        val ws = webSocket ?: return
        try {
            ws.send(bytes.toByteString())
        } catch (t: Throwable) {
            logW("Failed to send bytes: ${t.message}")
        }
    }

    private fun scheduleReconnect(reason: String) {
        if (!running.get() || fatalError.get()) return
        monitorJob?.cancel()
        reconnectJob?.cancel()

        reconnectAttempt++
        val backoffMs = (2000L * (1L shl (reconnectAttempt - 1).coerceAtMost(4))).coerceAtMost(30_000L)
        updateStage(
            state = ConnectionState.RECONNECTING,
            message = "$reason，${backoffMs / 1000} 秒後自動重連…",
            stageKey = "reconnect_$reconnectAttempt"
        )

        reconnectJob = scope.launch {
            delay(backoffMs)
            if (isActive && running.get() && !fatalError.get()) {
                connectOnce()
            }
        }
    }

    private fun updateStage(
        state: ConnectionState,
        message: String,
        stageKey: String,
        lastUpdateMs: Long = _status.value.lastUpdateEpochMs
    ) {
        if (stageKey != lastStageLabel) {
            lastStageLabel = stageKey
            lastStageChangeMs = System.currentTimeMillis()
        }
        updateStatus(state, message, lastUpdateMs)
    }

    private fun updateStatus(
        state: ConnectionState,
        message: String,
        lastUpdateMs: Long = _status.value.lastUpdateEpochMs
    ) {
        val label = when {
            articleTitle.isNotBlank() -> articleTitle
            target.keyword.isNotBlank() -> "搜尋：${target.keyword}"
            else -> "最新文章"
        }
        _status.value = StatusSnapshot(
            state = state,
            message = message,
            board = target.board,
            articleLabel = label,
            totalPushesSeen = totalPushesSeen,
            lastUpdateEpochMs = lastUpdateMs,
            screenPreview = bestPreviewText()
        )
    }
}
