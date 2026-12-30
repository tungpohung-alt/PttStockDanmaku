package com.pttstock.danmaku.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.hardware.input.InputManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.pttstock.danmaku.MainActivity
import com.pttstock.danmaku.R
import com.pttstock.danmaku.ptt.ArticleTarget
import com.pttstock.danmaku.ptt.ConnectionState
import com.pttstock.danmaku.ptt.ImageUrlExtractor
import com.pttstock.danmaku.ptt.PttPush
import com.pttstock.danmaku.ptt.PttSourceMode
import com.pttstock.danmaku.ptt.PttWebClient
import com.pttstock.danmaku.ptt.PttWebSocketClient
import com.pttstock.danmaku.ptt.PushTag
import com.pttstock.danmaku.ptt.StatusSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Foreground Service managing:
 * 1. The full-screen touch-through transparent [DanmakuOverlayView] drawn above any app.
 * 2. Dual PTT backends:
 *    - [PttWebClient] (default, no login required, supports 18+ boards via `over18=1`)
 *    - [PttWebSocketClient] (optional, persistent `wss://ws.ptt.cc/bbs` with encrypted credentials)
 * 3. Notification quick controls ("停止彈幕" / "啟動彈幕" without disconnecting PTT, and "關閉").
 */
class DanmakuOverlayService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var windowManager: WindowManager? = null
    private var overlayView: DanmakuOverlayView? = null
    private var pttWebClient: PttWebClient? = null
    private var pttWsClient: PttWebSocketClient? = null
    private val imageLoader = DanmakuImageLoader()

    private var webStatusJob: Job? = null
    private var wsStatusJob: Job? = null
    private var configCollectorJob: Job? = null

    private var isForegroundActive = false
    private var isTestModeOnly = false

    private var activeSourceMode: PttSourceMode = PttSourceMode.WEB_NO_LOGIN
    private var lastUsername: String = ""
    private var lastPassword: String = ""
    private var lastTarget: ArticleTarget? = null

    // Burst pacing: spreads batches flushed by PTT /poll smoothly across the estimated
    // inter-batch interval so hot threads flow continuously instead of dumping & stalling.
    private val pacedQueue = ArrayDeque<PttPush>()
    private var pacerJob: Job? = null
    private var lastBatchArrivedAtMs: Long = 0L
    private var estimatedBatchIntervalMs: Long = 7000L

    // Notification throttling: status updates every poll, but the notification only refreshes
    // when something meaningful changes (or at most every few seconds).
    private var lastNotifiedKey: String? = null
    private var lastNotifyAtMs: Long = 0L
    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        pttWebClient = PttWebClient { push ->
            submitPush(push)
        }
        pttWsClient = PttWebSocketClient { push ->
            submitPush(push)
        }

        webStatusJob = serviceScope.launch {
            pttWebClient?.status?.collect { snapshot ->
                if (activeSourceMode == PttSourceMode.WEB_NO_LOGIN && !isTestModeOnly) {
                    DanmakuRepository.updateStatus(snapshot)
                    maybeUpdateNotification(snapshot)
                }
            }
        }

        wsStatusJob = serviceScope.launch {
            pttWsClient?.status?.collect { snapshot ->
                if (activeSourceMode == PttSourceMode.WEBSOCKET_LOGIN && !isTestModeOnly) {
                    DanmakuRepository.updateStatus(snapshot)
                    maybeUpdateNotification(snapshot)
                }
            }
        }

        configCollectorJob = serviceScope.launch {
            DanmakuRepository.config.collect { cfg ->
                overlayView?.updateConfig(cfg)
                pttWebClient?.updateRefreshInterval(cfg.refreshIntervalSec)
                pttWsClient?.updateRefreshInterval(cfg.refreshIntervalSec)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        overlayView?.let { view ->
            view.requestLayout()
            view.invalidate()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP_DANMAKU -> handleStopDanmaku()
            ACTION_RESUME_DANMAKU -> handleResumeDanmaku()
            ACTION_CLOSE_SERVICE -> handleCloseService()
            ACTION_TEST_DANMAKU -> handleTestDanmaku()
            else -> {
                if (!isForegroundActive) {
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun handleStart(intent: Intent) {
        if (!Settings.canDrawOverlays(this)) {
            DanmakuRepository.updateStatus(
                StatusSnapshot(
                    state = ConnectionState.ERROR,
                    message = "尚未授予「顯示在其他應用程式上層」權限"
                )
            )
            if (!isForegroundActive) stopSelf()
            return
        }

        val sourceModeName = intent.getStringExtra(EXTRA_SOURCE_MODE)
        val sourceMode = try {
            if (sourceModeName != null) enumValueOf<PttSourceMode>(sourceModeName)
            else PttSourceMode.WEB_NO_LOGIN
        } catch (_: IllegalArgumentException) {
            PttSourceMode.WEB_NO_LOGIN
        }

        val board = intent.getStringExtra(EXTRA_BOARD).orEmpty().ifBlank { "Baseball" }
        val keyword = intent.getStringExtra(EXTRA_KEYWORD).orEmpty()
        val articleUrl = intent.getStringExtra(EXTRA_ARTICLE_URL).orEmpty()
        val articleTitle = intent.getStringExtra(EXTRA_ARTICLE_TITLE).orEmpty()
        val target = ArticleTarget(
            board = board,
            keyword = keyword,
            articleUrl = articleUrl,
            articleTitle = articleTitle
        )

        val staged = DanmakuRepository.consumeCredentials()
        val username = staged?.first ?: lastUsername
        val password = staged?.second ?: lastPassword

        if (sourceMode == PttSourceMode.WEBSOCKET_LOGIN && (username.isBlank() || password.isBlank())) {
            DanmakuRepository.updateStatus(
                StatusSnapshot(
                    state = ConnectionState.ERROR,
                    message = "WebSocket 登入模式請先輸入 PTT 帳號與密碼"
                )
            )
            if (!isForegroundActive) stopSelf()
            return
        }

        val activeClientRunning = isActiveClientRunning(sourceMode)
        val sameRunningSession = activeClientRunning &&
            !isTestModeOnly &&
            sourceMode == activeSourceMode &&
            target == lastTarget &&
            (sourceMode == PttSourceMode.WEB_NO_LOGIN || (username == lastUsername && password == lastPassword))

        activeSourceMode = sourceMode
        lastTarget = target
        if (sourceMode == PttSourceMode.WEBSOCKET_LOGIN) {
            lastUsername = username
            lastPassword = password
        }
        isTestModeOnly = false

        if (sameRunningSession) {
            DanmakuRepository.setDanmakuActive(true)
            if (!isForegroundActive) {
                startForegroundCompat(buildNotification(DanmakuRepository.status.value))
                isForegroundActive = true
            }
            ensureOverlayAttached()
            updateNotification(DanmakuRepository.status.value)
        } else {
            startMonitoringSession(sourceMode, username, password, target, clearHistory = true)
        }
    }

    private fun startMonitoringSession(
        sourceMode: PttSourceMode,
        username: String,
        password: String,
        target: ArticleTarget,
        clearHistory: Boolean
    ) {
        // Always stop the inactive backend so only one client runs at a time
        if (sourceMode == PttSourceMode.WEB_NO_LOGIN) {
            pttWsClient?.stop()
        } else {
            pttWebClient?.stop()
        }

        activeSourceMode = sourceMode
        isTestModeOnly = false
        DanmakuRepository.setDanmakuActive(true)
        if (!isForegroundActive) {
            startForegroundCompat(buildNotification(DanmakuRepository.status.value))
            isForegroundActive = true
        }
        ensureOverlayAttached()
        if (clearHistory) {
            DanmakuRepository.clearHistory()
            pacedQueue.clear()
            lastBatchArrivedAtMs = 0L
            estimatedBatchIntervalMs = if (sourceMode == PttSourceMode.WEB_NO_LOGIN) 7000L else 2500L
            overlayView?.clearAll()
        }

        val cfg = DanmakuRepository.config.value
        if (sourceMode == PttSourceMode.WEB_NO_LOGIN) {
            pttWebClient?.start(
                target = target,
                refreshIntervalSec = cfg.refreshIntervalSec,
                showLatestOnStart = cfg.showLatestOnStart
            )
        } else {
            pttWsClient?.start(
                username = username,
                password = password,
                target = target,
                refreshIntervalSec = cfg.refreshIntervalSec,
                showLatestOnStart = cfg.showLatestOnStart
            )
        }
        updateNotification(DanmakuRepository.status.value)
    }

    private fun handleStopDanmaku() {
        // Keep PTT connection alive; only detach the overlay window
        DanmakuRepository.setDanmakuActive(false)
        detachOverlay()
        updateNotification(DanmakuRepository.status.value)
    }

    private fun handleResumeDanmaku() {
        if (!Settings.canDrawOverlays(this)) {
            val errSnapshot = StatusSnapshot(
                state = ConnectionState.ERROR,
                message = "尚未授予「顯示在其他應用程式上層」權限"
            )
            DanmakuRepository.updateStatus(errSnapshot)
            updateNotification(errSnapshot)
            return
        }

        if (isActiveClientRunning(activeSourceMode) && !isTestModeOnly) {
            DanmakuRepository.setDanmakuActive(true)
            ensureOverlayAttached()
            updateNotification(DanmakuRepository.status.value)
            return
        }

        val target = lastTarget
        if (!isTestModeOnly && target != null) {
            if (activeSourceMode == PttSourceMode.WEB_NO_LOGIN) {
                startMonitoringSession(activeSourceMode, "", "", target, clearHistory = false)
                return
            } else if (lastUsername.isNotBlank() && lastPassword.isNotBlank()) {
                startMonitoringSession(activeSourceMode, lastUsername, lastPassword, target, clearHistory = false)
                return
            }
        }
        handleTestDanmaku()
    }

    private fun handleTestDanmaku() {
        if (!Settings.canDrawOverlays(this)) {
            DanmakuRepository.updateStatus(
                StatusSnapshot(
                    state = ConnectionState.ERROR,
                    message = "請先開啟懸浮視窗權限再測試彈幕"
                )
            )
            return
        }

        if (!isActiveClientRunning(activeSourceMode)) {
            isTestModeOnly = true
        }

        val testSnapshot = StatusSnapshot(
            state = ConnectionState.IDLE,
            board = lastTarget?.board ?: "Baseball",
            articleLabel = "MLB LAD vs NYY 測試預覽",
            message = "測試彈幕模式（透明覆蓋預覽中）"
        )
        DanmakuRepository.setDanmakuActive(true)
        if (!isForegroundActive) {
            startForegroundCompat(buildNotification(testSnapshot))
            isForegroundActive = true
        } else {
            updateNotification(testSnapshot)
        }
        ensureOverlayAttached()

        val samples = listOf(
            PttPush(PushTag.PUSH, "ohtani17", "大谷翔平炸裂啦！！超大號全壘打！！", "10:15"),
            PttPush(PushTag.BOO, "yankees99", "完了 牛棚又在放火了 到底在投什麼", "10:15"),
            PttPush(PushTag.ARROW, "mlbviewer", "滿球數對決 這顆滑球掉得超漂亮！", "10:16"),
            PttPush(PushTag.PUSH, "dodgerswin", "現場氣氛超嗨 https://picsum.photos/id/1015/280/180.jpg", "10:16"),
            PttPush(PushTag.PUSH, "baseballfan", "雙殺守備！！宇宙道奇穩了嗎？", "10:17"),
            PttPush(PushTag.ARROW, "judge99", "九局下最後反攻 大家抓穩了～", "10:17")
        )
        samples.forEach { push ->
            submitPush(push)
        }
    }

    /** Thread-safe entry point: hops to the main thread and feeds the continuous burst pacer. */
    private fun submitPush(push: PttPush) {
        serviceScope.launch {
            val now = SystemClock.elapsedRealtime()
            if (lastBatchArrivedAtMs > 0L) {
                val gap = now - lastBatchArrivedAtMs
                if (gap > 1500L) {
                    val clampedGap = gap.coerceIn(3000L, 12_000L)
                    estimatedBatchIntervalMs = (estimatedBatchIntervalMs * 0.6 + clampedGap * 0.4).toLong()
                }
            }
            lastBatchArrivedAtMs = now

            if (pacedQueue.size >= MAX_PACED_BACKLOG) {
                pacedQueue.removeFirst() // drop stale pushes if we fall far behind
            }
            pacedQueue.addLast(push)
            ensurePacer()
        }
    }

    private fun ensurePacer() {
        if (pacerJob?.isActive == true) return
        pacerJob = serviceScope.launch {
            while (pacedQueue.isNotEmpty()) {
                dispatchPushToOverlay(pacedQueue.removeFirst())
                if (pacedQueue.isEmpty()) break
                val targetWindowMs = if (activeSourceMode == PttSourceMode.WEB_NO_LOGIN) {
                    estimatedBatchIntervalMs
                } else {
                    (DanmakuRepository.config.value.refreshIntervalSec * 1000f)
                        .toLong()
                        .coerceIn(1500L, 10_000L)
                }
                val perItemMs = (targetWindowMs / (pacedQueue.size + 1)).coerceIn(80L, 850L)
                delay(perItemMs)
            }
        }
    }

    private fun dispatchPushToOverlay(push: PttPush) {
        DanmakuRepository.recordPush(push)
        val view = overlayView ?: return

        val showImages = DanmakuRepository.config.value.showImages
        val extracted = if (showImages) ImageUrlExtractor.extract(push.content) else null
        if (extracted == null) {
            view.enqueuePush(push)
            return
        }

        serviceScope.launch {
            val bitmap = withTimeoutOrNull(4500L) {
                imageLoader.loadBitmap(extracted.imageUrl, extracted.fallbackUrl)
            }
            val currentView = overlayView ?: return@launch
            if (bitmap != null) {
                currentView.enqueuePush(
                    push = push,
                    displayText = extracted.displayText,
                    bitmap = bitmap
                )
            } else {
                currentView.enqueuePush(push)
            }
        }
    }

    private fun handleCloseService() {
        isForegroundActive = false
        lastUsername = ""
        lastPassword = ""
        DanmakuRepository.clearStagedCredentials()
        pacerJob?.cancel()
        pacerJob = null
        pacedQueue.clear()
        pttWebClient?.stop()
        pttWsClient?.stop()
        detachOverlay()
        DanmakuRepository.setDanmakuActive(false)
        DanmakuRepository.updateStatus(StatusSnapshot(ConnectionState.IDLE, "已停止"))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun isActiveClientRunning(mode: PttSourceMode): Boolean = when (mode) {
        PttSourceMode.WEB_NO_LOGIN -> pttWebClient?.isRunning() == true
        PttSourceMode.WEBSOCKET_LOGIN -> pttWsClient?.isRunning() == true
    }

    private fun ensureOverlayAttached() {
        if (overlayView != null) return

        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val view = DanmakuOverlayView(this).apply {
            updateConfig(DanmakuRepository.config.value)
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            // Android 12+ blocks touches that pass through an overlay of another app unless the
            // window opacity is <= the system's maximum obscuring opacity (0.8 by default).
            // Without this, the video app underneath could not be tapped (pause / seek).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val maxOpacity = getSystemService(InputManager::class.java)
                    ?.maximumObscuringOpacityForTouch
                    ?: 0.8f
                alpha = maxOpacity.coerceIn(0.1f, 0.8f)
            }
        }

        wm.addView(view, params)
        overlayView = view
    }

    private fun detachOverlay() {
        val view = overlayView ?: return
        try {
            windowManager?.removeView(view)
        } catch (_: Throwable) {
        }
        overlayView = null
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun maybeUpdateNotification(snapshot: StatusSnapshot) {
        if (!isForegroundActive) return
        val key = "${snapshot.state}|${snapshot.board}|${snapshot.articleLabel}|${DanmakuRepository.isDanmakuActive.value}"
        val now = SystemClock.elapsedRealtime()
        if (key == lastNotifiedKey && now - lastNotifyAtMs < NOTIFICATION_MIN_INTERVAL_MS) return
        lastNotifiedKey = key
        lastNotifyAtMs = now
        updateNotification(snapshot)
    }

    private fun updateNotification(snapshot: StatusSnapshot) {
        if (!isForegroundActive) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(snapshot))
    }

    private fun buildNotification(snapshot: StatusSnapshot): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val isDanmakuActive = DanmakuRepository.isDanmakuActive.value
        val leftActionIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DanmakuOverlayService::class.java).setAction(
                if (isDanmakuActive) ACTION_STOP_DANMAKU else ACTION_RESUME_DANMAKU
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val leftActionLabel = if (isDanmakuActive) "停止彈幕" else "啟動彈幕"

        val closeIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, DanmakuOverlayService::class.java).setAction(ACTION_CLOSE_SERVICE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = buildString {
            append("PTT 推文彈幕")
            if (snapshot.board.isNotBlank()) {
                append(" [")
                append(snapshot.board)
                append("]")
            }
            if (snapshot.articleLabel.isNotBlank()) {
                append(" · ")
                append(snapshot.articleLabel)
            }
        }

        val contentText = if (isDanmakuActive) {
            "${snapshot.message}（已收 ${snapshot.totalPushesSeen} 推）"
        } else if (isActiveClientRunning(activeSourceMode)) {
            "彈幕已暫停（PTT 監控保持中 · 已收 ${snapshot.totalPushesSeen} 推）"
        } else {
            "彈幕已停止，點「啟動彈幕」可再次開啟"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, leftActionLabel, leftActionIntent)
            .addAction(0, "關閉", closeIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_desc)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        handleCloseService()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        webStatusJob?.cancel()
        wsStatusJob?.cancel()
        configCollectorJob?.cancel()
        lastUsername = ""
        lastPassword = ""
        DanmakuRepository.clearStagedCredentials()
        pttWebClient?.destroy()
        pttWsClient?.destroy()
        detachOverlay()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "ptt_danmaku_overlay_channel"
        private const val NOTIFICATION_ID = 1001
        private const val MAX_PACED_BACKLOG = 150
        private const val NOTIFICATION_MIN_INTERVAL_MS = 5000L

        const val ACTION_START = "com.ptt.livedanmaku.action.START"
        const val ACTION_STOP_DANMAKU = "com.ptt.livedanmaku.action.STOP_DANMAKU"
        const val ACTION_RESUME_DANMAKU = "com.ptt.livedanmaku.action.RESUME_DANMAKU"
        const val ACTION_CLOSE_SERVICE = "com.ptt.livedanmaku.action.CLOSE_SERVICE"
        const val ACTION_TEST_DANMAKU = "com.ptt.livedanmaku.action.TEST_DANMAKU"

        const val EXTRA_SOURCE_MODE = "extra_source_mode"
        const val EXTRA_BOARD = "extra_board"
        const val EXTRA_KEYWORD = "extra_keyword"
        const val EXTRA_ARTICLE_URL = "extra_article_url"
        const val EXTRA_ARTICLE_TITLE = "extra_article_title"

        fun startMonitoring(
            context: Context,
            sourceMode: PttSourceMode,
            username: String,
            password: String,
            target: ArticleTarget
        ) {
            if (sourceMode == PttSourceMode.WEBSOCKET_LOGIN) {
                DanmakuRepository.stageCredentials(username, password)
            } else {
                DanmakuRepository.clearStagedCredentials()
            }
            val intent = Intent(context, DanmakuOverlayService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_SOURCE_MODE, sourceMode.name)
                putExtra(EXTRA_BOARD, target.board)
                putExtra(EXTRA_KEYWORD, target.keyword)
                putExtra(EXTRA_ARTICLE_URL, target.articleUrl)
                putExtra(EXTRA_ARTICLE_TITLE, target.articleTitle)
            }
            context.startForegroundService(intent)
        }

        fun sendTestDanmaku(context: Context) {
            val intent = Intent(context, DanmakuOverlayService::class.java).setAction(ACTION_TEST_DANMAKU)
            context.startForegroundService(intent)
        }

        fun stopDanmaku(context: Context) {
            val intent = Intent(context, DanmakuOverlayService::class.java).setAction(ACTION_STOP_DANMAKU)
            context.startService(intent)
        }
    }
}
