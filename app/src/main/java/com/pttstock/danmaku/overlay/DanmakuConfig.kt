package com.pttstock.danmaku.overlay

import com.pttstock.danmaku.ptt.PttSourceMode

enum class OverlayMode {
    SCROLL_DANMAKU,
    RIGHT_SIDEBAR,
    BOTTOM_BAR
}

enum class ScrollDirection {
    RIGHT_TO_LEFT,
    LEFT_TO_RIGHT
}

data class DanmakuConfig(
    val sourceMode: PttSourceMode = PttSourceMode.WEB_NO_LOGIN,
    val overlayMode: OverlayMode = OverlayMode.SCROLL_DANMAKU,
    val scrollDirection: ScrollDirection = ScrollDirection.RIGHT_TO_LEFT,
    val textSizeSp: Float = 17f,
    val scrollDurationSec: Float = 8.0f,
    val messageLifetimeSec: Float = 12.0f,
    val opacity: Float = 0.92f,
    val backgroundAlpha: Float = 0.50f,
    val areaFraction: Float = 0.40f,
    val sidebarWidthFraction: Float = 0.34f,
    val topOffsetDp: Float = 32f,
    val bottomOffsetDp: Float = 16f,
    val maxVisibleMessages: Int = 8,
    val bottomAreaFraction: Float = 0.25f,
    val bottomMaxMessages: Int = 3,
    val showAuthor: Boolean = true,
    val showImages: Boolean = true,
    val refreshIntervalSec: Float = 2.0f,
    val showLatestOnStart: Boolean = true,
    val kickDuplicateLogin: Boolean = false
)
