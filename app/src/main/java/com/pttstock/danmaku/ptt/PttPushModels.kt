package com.pttstock.danmaku.ptt

enum class PushTag(val symbol: String) {
    PUSH("推"),
    BOO("噓"),
    ARROW("→");

    companion object {
        fun fromSymbol(s: String): PushTag = when (s) {
            "推" -> PUSH
            "噓" -> BOO
            else -> ARROW
        }
    }
}

enum class PttSourceMode {
    WEB_NO_LOGIN,
    WEBSOCKET_LOGIN
}

data class PttPush(
    val tag: PushTag,
    val author: String,
    val content: String,
    val timestamp: String,
    val lineNumber: Int? = null,
    val receivedAtMs: Long = System.currentTimeMillis()
)

data class ArticleTarget(
    val board: String,
    val keyword: String = "",
    val articleUrl: String = "",
    val articleTitle: String = ""
)

data class PttWebArticleSummary(
    val title: String,
    val url: String,
    val author: String,
    val date: String,
    val pushCount: String,
    val isPinned: Boolean = false
)

data class PollingMeta(
    val pollUrl: String,
    val longPollUrl: String,
    val offset: Long
)

data class ParsedWebArticle(
    val title: String,
    val pushes: List<PttPush>,
    val pollingMeta: PollingMeta? = null
)

enum class ConnectionState {
    IDLE,
    CONNECTING,
    LOGGING_IN,
    ENTERING_BOARD,
    OPENING_ARTICLE,
    MONITORING,
    RECONNECTING,
    ERROR
}

data class StatusSnapshot(
    val state: ConnectionState = ConnectionState.IDLE,
    val message: String = "尚未啟動",
    val board: String = "Baseball",
    val articleLabel: String = "",
    val totalPushesSeen: Int = 0,
    val lastUpdateEpochMs: Long = 0L,
    val screenPreview: String = ""
)
