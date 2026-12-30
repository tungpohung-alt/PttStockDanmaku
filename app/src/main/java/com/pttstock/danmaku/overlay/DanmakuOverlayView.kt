package com.pttstock.danmaku.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import com.pttstock.danmaku.ptt.PttPush
import com.pttstock.danmaku.ptt.PushTag
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * High-performance transparent overlay view supporting 3 switchable display modes:
 * 1. [OverlayMode.SCROLL_DANMAKU]: Multi-lane non-overlapping horizontal scrolling (R->L or L->R)
 * 2. [OverlayMode.RIGHT_SIDEBAR]: YouTube TV-style translucent right-edge chat list with auto-fade
 * 3. [OverlayMode.BOTTOM_BAR]: YouTube Live-style compact bottom push bar with auto-fade
 *
 * Uses zero CPU when idle and adapts cleanly to Galaxy Z Fold 6 fold/unfold/rotation events.
 */
class DanmakuOverlayView(context: Context) : View(context) {

    private data class QueuedEntry(
        val push: PttPush,
        val displayText: String,
        val bitmap: Bitmap?
    )

    private data class ActiveScrollItem(
        val tagText: String,
        val bodyText: String,
        val tagColor: Int,
        val bodyColor: Int,
        val tagWidth: Float,
        val bodyWidth: Float,
        val bitmap: Bitmap?,
        val imageWidth: Float,
        val imageHeight: Float,
        val imageGap: Float,
        val totalWidth: Float,
        val lane: Int,
        val laneSpan: Int,
        var x: Float,
        val speedPxPerSec: Float,
        val direction: ScrollDirection
    )

    private data class ChatItem(
        val push: PttPush,
        val displayText: String,
        val bitmap: Bitmap?,
        val createdUptimeMs: Long,
        var cachedWidth: Float = -1f,
        var cachedTextSize: Float = -1f,
        var cachedShowAuthor: Boolean = true,
        var cachedMaxLines: Int = -1,
        var cachedLines: List<String> = emptyList(),
        var cachedTagText: String = "",
        var cachedTagWidth: Float = 0f,
        var cachedAuthorText: String = "",
        var cachedAuthorWidth: Float = 0f
    )

    private var config: DanmakuConfig = DanmakuConfig()

    private val activeScrollItems = mutableListOf<ActiveScrollItem>()
    private val pendingQueue = ArrayDeque<QueuedEntry>()
    private val chatItems = mutableListOf<ChatItem>()

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }

    private val cardBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val imagePaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private val imageBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dpToPx(1.5f)
    }

    private val imageDestRect = RectF()
    private val cardRect = RectF()
    private val imageClipPath = Path()

    private var lastFrameUptimeMs: Long = 0L
    private var animating: Boolean = false
    private val wakeFadeRunnable = Runnable {
        if (chatItems.isNotEmpty() && config.overlayMode != OverlayMode.SCROLL_DANMAKU) {
            lastFrameUptimeMs = SystemClock.uptimeMillis()
            invalidate()
        }
    }

    init {
        setBackgroundColor(Color.TRANSPARENT)
        applyPaintMetrics()
    }

    fun updateConfig(newConfig: DanmakuConfig) {
        post {
            val prevMode = config.overlayMode
            val prevDir = config.scrollDirection
            config = newConfig
            applyPaintMetrics()

            if (prevMode != newConfig.overlayMode) {
                removeCallbacks(wakeFadeRunnable)
                activeScrollItems.clear()
                pendingQueue.clear()
                if (newConfig.overlayMode == OverlayMode.SCROLL_DANMAKU) {
                    chatItems.clear()
                }
                animating = false
                lastFrameUptimeMs = 0L
            } else if (prevDir != newConfig.scrollDirection) {
                activeScrollItems.clear()
            }

            if (newConfig.overlayMode != OverlayMode.SCROLL_DANMAKU && chatItems.isNotEmpty()) {
                invalidate()
            } else if (newConfig.overlayMode == OverlayMode.SCROLL_DANMAKU &&
                (activeScrollItems.isNotEmpty() || pendingQueue.isNotEmpty())
            ) {
                ensureAnimating()
            } else {
                invalidate()
            }
        }
    }

    fun enqueuePush(
        push: PttPush,
        displayText: String = push.content,
        bitmap: Bitmap? = null
    ) {
        post {
            val now = SystemClock.uptimeMillis()
            if (config.overlayMode == OverlayMode.SCROLL_DANMAKU) {
                if (pendingQueue.size >= MAX_PENDING_QUEUE) {
                    pendingQueue.removeFirst()
                }
                pendingQueue.addLast(QueuedEntry(push, displayText, bitmap))
                ensureAnimating()
            } else {
                chatItems.add(
                    ChatItem(
                        push = push,
                        displayText = displayText,
                        bitmap = bitmap,
                        createdUptimeMs = now
                    )
                )
                while (chatItems.size > MAX_CHAT_HISTORY) {
                    chatItems.removeAt(0)
                }
                removeCallbacks(wakeFadeRunnable)
                invalidate()
            }
        }
    }

    fun clearAll() {
        post {
            removeCallbacks(wakeFadeRunnable)
            activeScrollItems.clear()
            pendingQueue.clear()
            chatItems.clear()
            animating = false
            lastFrameUptimeMs = 0L
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Force re-wrapping of chat lines after Fold 6 fold/unfold or rotation
        for (item in chatItems) {
            item.cachedWidth = -1f
        }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(wakeFadeRunnable)
        super.onDetachedFromWindow()
    }

    private fun applyPaintMetrics() {
        val textSizePx = spToPx(config.textSizeSp)
        fillPaint.textSize = textSizePx
        strokePaint.textSize = textSizePx
        strokePaint.strokeWidth = (textSizePx * 0.14f).coerceIn(2.5f, 7f)
    }

    private fun ensureAnimating() {
        if (!animating) {
            animating = true
            lastFrameUptimeMs = SystemClock.uptimeMillis()
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val viewW = width.toFloat()
        val viewH = height.toFloat()
        if (viewW <= 0f || viewH <= 0f) return

        when (config.overlayMode) {
            OverlayMode.SCROLL_DANMAKU -> drawScrollDanmaku(canvas, viewW, viewH)
            OverlayMode.RIGHT_SIDEBAR -> drawRightSidebar(canvas, viewW, viewH)
            OverlayMode.BOTTOM_BAR -> drawBottomBar(canvas, viewW, viewH)
        }
    }

    // =========================================================================
    // Mode 1: Scrolling Danmaku (Bilibili / Bahamut style, R->L or L->R)
    // =========================================================================
    private fun drawScrollDanmaku(canvas: Canvas, viewW: Float, viewH: Float) {
        val now = SystemClock.uptimeMillis()
        val dtSec = if (lastFrameUptimeMs == 0L) {
            0.016f
        } else {
            ((now - lastFrameUptimeMs) / 1000f).coerceIn(0f, 0.1f)
        }
        lastFrameUptimeMs = now

        val topOffsetPx = dpToPx(config.topOffsetDp)
        val usableHeight = (viewH - topOffsetPx).coerceAtLeast(100f) * config.areaFraction.coerceIn(0.15f, 1.0f)
        val fontMetrics = fillPaint.fontMetrics
        val textHeight = fontMetrics.descent - fontMetrics.ascent
        val laneHeight = textHeight * 1.42f
        val laneCount = max(1, (usableHeight / laneHeight).toInt())

        // 1. Advance existing items and remove off-screen ones
        val iter = activeScrollItems.iterator()
        while (iter.hasNext()) {
            val item = iter.next()
            if (item.direction == ScrollDirection.RIGHT_TO_LEFT) {
                item.x -= item.speedPxPerSec * dtSec
                if (item.x + item.totalWidth < -24f) {
                    iter.remove()
                }
            } else {
                item.x += item.speedPxPerSec * dtSec
                if (item.x > viewW + 24f) {
                    iter.remove()
                }
            }
        }

        // 2. Dispatch queued items into available non-overlapping lanes
        dispatchScrollItems(viewW, usableHeight, laneHeight, laneCount)

        // 3. Draw active items with crisp dark outline + colored fill (+ rounded inline image)
        val alphaInt = (config.opacity.coerceIn(0.2f, 1.0f) * 255).toInt()
        strokePaint.color = Color.argb((alphaInt * 0.88f).toInt(), 8, 12, 20)
        imagePaint.alpha = alphaInt
        imageBorderPaint.color = Color.argb((alphaInt * 0.85f).toInt(), 15, 23, 42)
        val cornerRadius = dpToPx(8f)

        for (item in activeScrollItems) {
            val clampedLane = item.lane.coerceAtMost(max(0, laneCount - item.laneSpan))
            val slotTopY = topOffsetPx + clampedLane * laneHeight

            val baselineY = if (item.bitmap != null) {
                val blockHeight = max(item.imageHeight, textHeight)
                slotTopY + (blockHeight - textHeight) / 2f - fontMetrics.ascent
            } else {
                slotTopY - fontMetrics.ascent
            }

            canvas.drawText(item.tagText, item.x, baselineY, strokePaint)
            fillPaint.color = withAlpha(item.tagColor, alphaInt)
            canvas.drawText(item.tagText, item.x, baselineY, fillPaint)

            val bodyX = item.x + item.tagWidth
            if (item.bodyText.isNotEmpty()) {
                canvas.drawText(item.bodyText, bodyX, baselineY, strokePaint)
                fillPaint.color = withAlpha(item.bodyColor, alphaInt)
                canvas.drawText(item.bodyText, bodyX, baselineY, fillPaint)
            }

            val bmp = item.bitmap
            if (bmp != null && !bmp.isRecycled && item.imageWidth > 0f && item.imageHeight > 0f) {
                val imgLeft = bodyX + item.bodyWidth + item.imageGap
                val imgTop = slotTopY + dpToPx(2f)
                drawRoundedBitmap(canvas, bmp, imgLeft, imgTop, item.imageWidth, item.imageHeight, cornerRadius)
            }
        }

        if (activeScrollItems.isNotEmpty() || pendingQueue.isNotEmpty()) {
            postInvalidateOnAnimation()
        } else {
            animating = false
            lastFrameUptimeMs = 0L
        }
    }

    private fun dispatchScrollItems(
        viewW: Float,
        usableHeight: Float,
        laneHeight: Float,
        laneCount: Int
    ) {
        if (pendingQueue.isEmpty()) return

        val minGapPx = dpToPx(24f)
        val durationSec = config.scrollDurationSec.coerceIn(3f, 16f)
        val direction = config.scrollDirection

        var dispatched = 0
        while (pendingQueue.isNotEmpty() && dispatched < laneCount) {
            val entry = pendingQueue.first()
            val nextPush = entry.push
            val tagText = "${nextPush.tag.symbol} "
            val bodyText = formatBodyText(nextPush, entry.displayText)

            val tagWidth = fillPaint.measureText(tagText)
            val bodyWidth = if (bodyText.isNotEmpty()) fillPaint.measureText(bodyText) else 0f

            var imgW = 0f
            var imgH = 0f
            var imgGap = 0f
            var laneSpan = 1

            val bmp = entry.bitmap
            if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                val maxImgH = min(laneHeight * 3.0f, usableHeight * 0.85f)
                    .coerceAtLeast(min(laneHeight * 1.6f, usableHeight))
                val maxImgW = maxImgH * 1.85f
                val aspect = bmp.width.toFloat() / bmp.height.toFloat()

                var targetH = maxImgH
                var targetW = targetH * aspect
                if (targetW > maxImgW) {
                    targetW = maxImgW
                    targetH = targetW / aspect
                }

                imgW = targetW
                imgH = targetH
                imgGap = dpToPx(8f)
                laneSpan = ceil(((imgH + dpToPx(6f)) / laneHeight).toDouble())
                    .toInt()
                    .coerceIn(1, laneCount)
            }

            val totalWidth = tagWidth + bodyWidth + imgGap + imgW
            val speed = (viewW + totalWidth) / durationSec

            val chosenLane = findBestLane(viewW, laneCount, laneSpan, speed, minGapPx, direction)
            if (chosenLane < 0) break

            pendingQueue.removeFirst()
            val (tagColor, bodyColor) = colorsForTag(nextPush.tag)
            val startX = if (direction == ScrollDirection.RIGHT_TO_LEFT) {
                viewW + 12f
            } else {
                -totalWidth - 12f
            }
            activeScrollItems.add(
                ActiveScrollItem(
                    tagText = tagText,
                    bodyText = bodyText,
                    tagColor = tagColor,
                    bodyColor = bodyColor,
                    tagWidth = tagWidth,
                    bodyWidth = bodyWidth,
                    bitmap = bmp,
                    imageWidth = imgW,
                    imageHeight = imgH,
                    imageGap = imgGap,
                    totalWidth = totalWidth,
                    lane = chosenLane,
                    laneSpan = laneSpan,
                    x = startX,
                    speedPxPerSec = speed,
                    direction = direction
                )
            )
            dispatched++
        }
    }

    private fun findBestLane(
        viewW: Float,
        laneCount: Int,
        laneSpan: Int,
        newSpeed: Float,
        minGapPx: Float,
        direction: ScrollDirection
    ): Int {
        val maxStartLane = (laneCount - laneSpan).coerceAtLeast(0)
        for (startLane in 0..maxStartLane) {
            val endLaneExclusive = startLane + laneSpan
            var blocked = false

            for (item in activeScrollItems) {
                val itemEndExclusive = item.lane + item.laneSpan
                if (!(item.lane < endLaneExclusive && itemEndExclusive > startLane)) continue

                if (direction == ScrollDirection.RIGHT_TO_LEFT) {
                    val rightEdge = item.x + item.totalWidth
                    if (rightEdge > viewW - minGapPx) {
                        blocked = true
                        break
                    }
                    val timeForPrevToExit = rightEdge / item.speedPxPerSec
                    val timeForNewToReachLeft = viewW / newSpeed
                    if (timeForNewToReachLeft < timeForPrevToExit) {
                        blocked = true
                        break
                    }
                } else {
                    if (item.x < minGapPx) {
                        blocked = true
                        break
                    }
                    val timeForPrevToExit = (viewW - item.x) / item.speedPxPerSec
                    val timeForNewToReachRight = viewW / newSpeed
                    if (timeForNewToReachRight < timeForPrevToExit) {
                        blocked = true
                        break
                    }
                }
            }

            if (!blocked) return startLane
        }
        return -1
    }

    // =========================================================================
    // Mode 2: Right Sidebar (YouTube TV style)
    // =========================================================================
    private fun drawRightSidebar(canvas: Canvas, viewW: Float, viewH: Float) {
        val now = SystemClock.uptimeMillis()
        val needsTick = pruneExpiredChatItems(now)
        if (chatItems.isEmpty()) return

        val topLimit = dpToPx(config.topOffsetDp).coerceAtMost(viewH * 0.6f)
        val bottomLimit = (viewH - dpToPx(config.bottomOffsetDp)).coerceAtLeast(topLimit + dpToPx(48f))
        val panelWidth = (viewW * config.sidebarWidthFraction.coerceIn(0.20f, 0.55f))
            .coerceAtLeast(dpToPx(150f))
        val rightEdge = viewW - dpToPx(8f)
        val leftEdge = (rightEdge - panelWidth).coerceAtLeast(dpToPx(8f))
        val padH = dpToPx(10f)
        val padV = dpToPx(6f)
        val gap = dpToPx(6f)
        val cornerRadius = dpToPx(10f)
        val innerMaxW = (rightEdge - leftEdge - padH * 2f).coerceAtLeast(60f)

        val fontMetrics = fillPaint.fontMetrics
        val lineHeight = (fontMetrics.descent - fontMetrics.ascent) * 1.18f
        val maxItems = config.maxVisibleMessages.coerceIn(2, 15)

        var cursorBottom = bottomLimit
        var drawn = 0

        for (i in chatItems.lastIndex downTo 0) {
            if (drawn >= maxItems) break
            val item = chatItems[i]
            val fadeFactor = computeFadeFactor(now, item.createdUptimeMs)
            if (fadeFactor <= 0f) continue

            ensureChatLayout(item, innerMaxW, maxLines = 4)

            var imgW = 0f
            var imgH = 0f
            val bmp = item.bitmap
            if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                val maxImgW = innerMaxW
                val maxImgH = dpToPx(110f)
                val aspect = bmp.width.toFloat() / bmp.height.toFloat()
                imgW = maxImgW
                imgH = imgW / aspect
                if (imgH > maxImgH) {
                    imgH = maxImgH
                    imgW = imgH * aspect
                }
            }

            val textBlockH = max(1, item.cachedLines.size) * lineHeight
            val imgExtraH = if (imgH > 0f) imgH + dpToPx(6f) else 0f
            val cardH = padV * 2f + textBlockH + imgExtraH
            val cardTop = cursorBottom - cardH
            if (cardTop < topLimit && drawn > 0) break

            drawChatCard(
                canvas = canvas,
                item = item,
                left = leftEdge,
                top = cardTop,
                right = rightEdge,
                bottom = cursorBottom,
                padH = padH,
                padV = padV,
                lineHeight = lineHeight,
                fontMetrics = fontMetrics,
                cornerRadius = cornerRadius,
                fadeFactor = fadeFactor,
                bmp = bmp,
                imgW = imgW,
                imgH = imgH,
                imageBelowText = true
            )

            cursorBottom = cardTop - gap
            drawn++
        }

        scheduleNextFadeTickIfNeeded(now, needsTick)
    }

    // =========================================================================
    // Mode 3: Bottom Bar (YouTube Live bottom style, great for Fold 6 letterbox)
    // =========================================================================
    private fun drawBottomBar(canvas: Canvas, viewW: Float, viewH: Float) {
        val now = SystemClock.uptimeMillis()
        val needsTick = pruneExpiredChatItems(now)
        if (chatItems.isEmpty()) return

        val bottomLimit = (viewH - dpToPx(config.bottomOffsetDp)).coerceAtLeast(dpToPx(60f))
        val maxAreaHeight = (viewH * config.bottomAreaFraction.coerceIn(0.10f, 0.45f)).coerceAtLeast(dpToPx(72f))
        val topLimit = (bottomLimit - maxAreaHeight).coerceAtLeast(dpToPx(8f))

        val leftEdge = dpToPx(12f)
        val rightEdge = (viewW - dpToPx(12f)).coerceAtLeast(leftEdge + 120f)
        val maxCardW = rightEdge - leftEdge
        val padH = dpToPx(12f)
        val padV = dpToPx(5f)
        val gap = dpToPx(5f)
        val cornerRadius = dpToPx(10f)

        val fontMetrics = fillPaint.fontMetrics
        val lineHeight = (fontMetrics.descent - fontMetrics.ascent) * 1.16f
        val maxItems = config.bottomMaxMessages.coerceIn(1, 6)

        var cursorBottom = bottomLimit
        var drawn = 0

        for (i in chatItems.lastIndex downTo 0) {
            if (drawn >= maxItems) break
            val item = chatItems[i]
            val fadeFactor = computeFadeFactor(now, item.createdUptimeMs)
            if (fadeFactor <= 0f) continue

            val bmp = item.bitmap
            var imgW = 0f
            var imgH = 0f
            var imgGap = 0f
            if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
                imgH = (lineHeight * 1.8f).coerceAtMost(dpToPx(54f))
                val aspect = bmp.width.toFloat() / bmp.height.toFloat()
                imgW = (imgH * aspect).coerceAtMost(dpToPx(96f))
                imgGap = dpToPx(8f)
            }

            val innerMaxW = (maxCardW - padH * 2f - imgW - imgGap).coerceAtLeast(60f)
            ensureChatLayout(item, innerMaxW, maxLines = 2)

            val textBlockH = max(1, item.cachedLines.size) * lineHeight
            val contentH = max(textBlockH, imgH)
            val cardH = padV * 2f + contentH
            val cardTop = cursorBottom - cardH
            if (cardTop < topLimit && drawn > 0) break

            drawChatCard(
                canvas = canvas,
                item = item,
                left = leftEdge,
                top = cardTop,
                right = rightEdge,
                bottom = cursorBottom,
                padH = padH,
                padV = padV,
                lineHeight = lineHeight,
                fontMetrics = fontMetrics,
                cornerRadius = cornerRadius,
                fadeFactor = fadeFactor,
                bmp = bmp,
                imgW = imgW,
                imgH = imgH,
                imageBelowText = false
            )

            cursorBottom = cardTop - gap
            drawn++
        }

        scheduleNextFadeTickIfNeeded(now, needsTick)
    }

    private fun drawChatCard(
        canvas: Canvas,
        item: ChatItem,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        padH: Float,
        padV: Float,
        lineHeight: Float,
        fontMetrics: Paint.FontMetrics,
        cornerRadius: Float,
        fadeFactor: Float,
        bmp: Bitmap?,
        imgW: Float,
        imgH: Float,
        imageBelowText: Boolean
    ) {
        val textAlpha = (config.opacity.coerceIn(0.2f, 1.0f) * fadeFactor * 255f).toInt().coerceIn(0, 255)
        val bgAlpha = (config.backgroundAlpha.coerceIn(0f, 0.85f) * fadeFactor * 255f).toInt().coerceIn(0, 255)

        if (bgAlpha > 0) {
            cardRect.set(left, top, right, bottom)
            cardBgPaint.color = Color.argb(bgAlpha, 10, 14, 24)
            canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, cardBgPaint)
        }

        val (tagColor, bodyColor) = colorsForTag(item.push.tag)
        val authorColor = Color.rgb(125, 211, 252)
        strokePaint.color = Color.argb((textAlpha * 0.72f).toInt(), 6, 10, 18)
        imagePaint.alpha = textAlpha
        imageBorderPaint.color = Color.argb((textAlpha * 0.8f).toInt(), 15, 23, 42)

        val textStartX = left + padH
        val totalTextH = max(1, item.cachedLines.size) * lineHeight
        val textStartTop = if (!imageBelowText && imgH > totalTextH) {
            top + padV + (imgH - totalTextH) / 2f
        } else {
            top + padV
        }

        item.cachedLines.forEachIndexed { lineIdx, lineText ->
            val baselineY = textStartTop + lineIdx * lineHeight - fontMetrics.ascent
            if (lineIdx == 0) {
                var x = textStartX
                // Draw tag
                drawOutlinedText(canvas, item.cachedTagText, x, baselineY, withAlpha(tagColor, textAlpha))
                x += item.cachedTagWidth
                // Draw author if enabled
                if (item.cachedAuthorText.isNotEmpty()) {
                    drawOutlinedText(canvas, item.cachedAuthorText, x, baselineY, withAlpha(authorColor, textAlpha))
                    x += item.cachedAuthorWidth
                }
                if (lineText.isNotEmpty()) {
                    drawOutlinedText(canvas, lineText, x, baselineY, withAlpha(bodyColor, textAlpha))
                }
            } else {
                drawOutlinedText(canvas, lineText, textStartX, baselineY, withAlpha(bodyColor, textAlpha))
            }
        }

        if (bmp != null && !bmp.isRecycled && imgW > 0f && imgH > 0f) {
            val imgLeft = if (imageBelowText) {
                textStartX
            } else {
                right - padH - imgW
            }
            val imgTop = if (imageBelowText) {
                textStartTop + totalTextH + dpToPx(6f)
            } else {
                top + padV + (max(totalTextH, imgH) - imgH) / 2f
            }
            drawRoundedBitmap(canvas, bmp, imgLeft, imgTop, imgW, imgH, dpToPx(6f))
        }
    }

    private fun drawOutlinedText(canvas: Canvas, text: String, x: Float, baselineY: Float, color: Int) {
        if (config.backgroundAlpha < 0.35f) {
            canvas.drawText(text, x, baselineY, strokePaint)
        }
        fillPaint.color = color
        canvas.drawText(text, x, baselineY, fillPaint)
    }

    private fun drawRoundedBitmap(
        canvas: Canvas,
        bmp: Bitmap,
        left: Float,
        top: Float,
        width: Float,
        height: Float,
        cornerRadius: Float
    ) {
        imageDestRect.set(left, top, left + width, top + height)
        imageClipPath.reset()
        imageClipPath.addRoundRect(imageDestRect, cornerRadius, cornerRadius, Path.Direction.CW)

        canvas.save()
        canvas.clipPath(imageClipPath)
        canvas.drawBitmap(bmp, null, imageDestRect, imagePaint)
        canvas.restore()
        canvas.drawRoundRect(imageDestRect, cornerRadius, cornerRadius, imageBorderPaint)
    }

    private fun ensureChatLayout(item: ChatItem, maxWidth: Float, maxLines: Int) {
        if (item.cachedWidth == maxWidth &&
            item.cachedTextSize == config.textSizeSp &&
            item.cachedShowAuthor == config.showAuthor &&
            item.cachedMaxLines == maxLines
        ) {
            return
        }

        val tagText = "${item.push.tag.symbol} "
        val tagWidth = fillPaint.measureText(tagText)
        val authorText = if (config.showAuthor && item.push.author.isNotBlank()) {
            "${item.push.author}: "
        } else {
            ""
        }
        val authorWidth = if (authorText.isNotEmpty()) fillPaint.measureText(authorText) else 0f

        val firstLineAvail = (maxWidth - tagWidth - authorWidth).coerceAtLeast(36f)
        val text = item.displayText.ifBlank { "" }
        val lines = mutableListOf<String>()

        if (text.isEmpty()) {
            lines.add("")
        } else {
            var offset = 0
            while (offset < text.length && lines.size < maxLines) {
                val avail = if (lines.isEmpty()) firstLineAvail else maxWidth
                val count = fillPaint.breakText(text, offset, text.length, true, avail, null).coerceAtLeast(1)
                val end = (offset + count).coerceAtMost(text.length)
                val isLastAllowed = lines.size == maxLines - 1 && end < text.length
                val slice = if (isLastAllowed && count > 1) {
                    text.substring(offset, end - 1) + "…"
                } else {
                    text.substring(offset, end)
                }
                lines.add(slice)
                offset = end
            }
        }

        item.cachedWidth = maxWidth
        item.cachedTextSize = config.textSizeSp
        item.cachedShowAuthor = config.showAuthor
        item.cachedMaxLines = maxLines
        item.cachedTagText = tagText
        item.cachedTagWidth = tagWidth
        item.cachedAuthorText = authorText
        item.cachedAuthorWidth = authorWidth
        item.cachedLines = lines
    }

    /**
     * Removes expired chat items. Returns true while any item is fading in or fading out,
     * meaning the view must keep rendering frames; otherwise it can sleep until the next fade.
     */
    private fun pruneExpiredChatItems(nowUptimeMs: Long): Boolean {
        val lifetimeMs = (config.messageLifetimeSec.coerceIn(3f, 60f) * 1000f).toLong()
        val iter = chatItems.iterator()
        var needsAnimation = false
        while (iter.hasNext()) {
            val item = iter.next()
            val ageMs = nowUptimeMs - item.createdUptimeMs
            if (ageMs >= lifetimeMs) {
                iter.remove()
            } else if (lifetimeMs - ageMs <= FADE_OUT_DURATION_MS + 100L || ageMs < FADE_IN_DURATION_MS + 50L) {
                needsAnimation = true
            }
        }
        return needsAnimation
    }

    private fun computeFadeFactor(nowUptimeMs: Long, createdUptimeMs: Long): Float {
        val lifetimeMs = (config.messageLifetimeSec.coerceIn(3f, 60f) * 1000f).toLong()
        val ageMs = (nowUptimeMs - createdUptimeMs).coerceAtLeast(0L)
        if (ageMs >= lifetimeMs) return 0f
        val fadeIn = (ageMs.toFloat() / FADE_IN_DURATION_MS).coerceIn(0f, 1f)
        val remainingMs = lifetimeMs - ageMs
        val fadeOut = if (remainingMs < FADE_OUT_DURATION_MS) {
            (remainingMs.toFloat() / FADE_OUT_DURATION_MS).coerceIn(0f, 1f)
        } else {
            1f
        }
        return minOf(fadeIn, fadeOut)
    }

    private fun scheduleNextFadeTickIfNeeded(nowUptimeMs: Long, anyCurrentlyFading: Boolean) {
        removeCallbacks(wakeFadeRunnable)
        if (chatItems.isEmpty()) return

        if (anyCurrentlyFading) {
            postInvalidateOnAnimation()
            return
        }

        val lifetimeMs = (config.messageLifetimeSec.coerceIn(3f, 60f) * 1000f).toLong()
        val oldestAgeMs = nowUptimeMs - chatItems.first().createdUptimeMs
        val delayUntilFadeMs = (lifetimeMs - oldestAgeMs - FADE_OUT_DURATION_MS).coerceAtLeast(16L)
        postDelayed(wakeFadeRunnable, delayUntilFadeMs)
    }

    private fun formatBodyText(push: PttPush, displayText: String): String = buildString {
        if (config.showAuthor && push.author.isNotBlank()) {
            append(push.author)
            append(":")
            if (displayText.isNotBlank()) {
                append(" ")
                append(displayText)
            }
        } else {
            append(displayText)
        }
    }

    private fun colorsForTag(tag: PushTag): Pair<Int, Int> = when (tag) {
        PushTag.PUSH -> Color.rgb(74, 222, 128) to Color.rgb(255, 255, 255)
        PushTag.BOO -> Color.rgb(255, 82, 82) to Color.rgb(255, 224, 228)
        PushTag.ARROW -> Color.rgb(250, 204, 21) to Color.rgb(241, 245, 249)
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))

    private fun spToPx(sp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)

    private fun dpToPx(dp: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, resources.displayMetrics)

    companion object {
        private const val MAX_PENDING_QUEUE = 60
        private const val MAX_CHAT_HISTORY = 30
        private const val FADE_OUT_DURATION_MS = 1200L
        private const val FADE_IN_DURATION_MS = 220L
    }
}
