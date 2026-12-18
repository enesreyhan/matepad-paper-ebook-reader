package com.paperreader.kindle.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import com.paperreader.kindle.model.Highlight
import com.paperreader.kindle.model.NormalizedRect
import com.paperreader.kindle.parser.PdfTextExtractor
import com.paperreader.kindle.parser.PdfWordBox
import kotlin.math.abs
import kotlin.math.hypot

class PdfTextSelectionOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private enum class TouchMode {
        NONE,
        PENDING_TAP_OR_LONG_PRESS,
        LONG_PRESS_SELECTING,
        DRAG_START_HANDLE,
        DRAG_END_HANDLE,
        SWIPING
    }

    var pageAspectRatio: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    /** True in Single-Page PDF mode (up/down swipe also turns pages); false in RecyclerView vertical scroll mode */
    var enableVerticalSwipePageTurn: Boolean = false

    var onSelectionChanged: ((selectedText: String, lineRects: List<NormalizedRect>) -> Unit)? = null
    var onHighlightClicked: ((highlightId: Long) -> Unit)? = null
    var onEmptyTap: ((screenRelativeX: Float) -> Unit)? = null
    var onPageSwipe: ((deltaPages: Int) -> Unit)? = null
    var onNoTextLayerDetected: (() -> Unit)? = null

    private var words: List<PdfWordBox> = emptyList()
    private var highlights: List<Highlight> = emptyList()

    private var anchorWordIdx = -1
    private var focusWordIdx = -1

    private var touchMode = TouchMode.NONE
    private var downX = 0f
    private var downY = 0f

    private val density = resources.displayMetrics.density
    private val touchSlopPx = 16f * density
    private val swipeMinPx = 40f * density
    private val handleHitRadiusPx = 28f * density
    private val handleRadiusPx = 6.5f * density

    private val pageBounds = RectF()
    private val drawRect = RectF()

    private val savedShadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(82, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val savedShadeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
    }

    private val savedUnderlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 2.8f * density
        strokeCap = Paint.Cap.SQUARE
    }

    private val activeSelectionFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val activeSelectionStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 1.6f * density
    }

    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }

    private val noteBadgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.FILL
    }

    private val noteBadgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 10f * density
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    private val longPressRunnable = Runnable {
        if (touchMode != TouchMode.PENDING_TAP_OR_LONG_PRESS) return@Runnable
        val rect = computePageRect()
        if (rect.width() <= 1f || rect.height() <= 1f) return@Runnable

        if (words.isEmpty()) {
            touchMode = TouchMode.NONE
            onNoTextLayerDetected?.invoke()
            return@Runnable
        }

        val normX = ((downX - rect.left) / rect.width()).coerceIn(0f, 1f)
        val normY = ((downY - rect.top) / rect.height()).coerceIn(0f, 1f)
        val hitIdx = findWordNear(normX, normY, maxDist = 0.07f)
        if (hitIdx >= 0) {
            parent?.requestDisallowInterceptTouchEvent(true)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            touchMode = TouchMode.LONG_PRESS_SELECTING
            anchorWordIdx = hitIdx
            focusWordIdx = hitIdx
            invalidate()
            emitSelection()
        }
    }

    fun setPageData(pageWords: List<PdfWordBox>, pageHighlights: List<Highlight>) {
        words = pageWords
        highlights = pageHighlights
        invalidate()
    }

    fun hasActiveSelection(): Boolean =
        anchorWordIdx in words.indices && focusWordIdx in words.indices

    fun clearSelection(notify: Boolean = true) {
        val had = anchorWordIdx >= 0 || focusWordIdx >= 0
        anchorWordIdx = -1
        focusWordIdx = -1
        if (had) {
            invalidate()
            if (notify) onSelectionChanged?.invoke("", emptyList())
        }
    }

    private fun computePageRect(): RectF {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f || pageAspectRatio <= 0f) {
            pageBounds.set(0f, 0f, vw, vh)
            return pageBounds
        }
        val viewRatio = vw / vh
        if (pageAspectRatio > viewRatio) {
            val drawnH = vw / pageAspectRatio
            val top = (vh - drawnH) / 2f
            pageBounds.set(0f, top, vw, top + drawnH)
        } else {
            val drawnW = vh * pageAspectRatio
            val left = (vw - drawnW) / 2f
            pageBounds.set(left, 0f, left + drawnW, vh)
        }
        return pageBounds
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pageRect = computePageRect()
        if (pageRect.width() <= 1f || pageRect.height() <= 1f) return

        // 1. Draw saved highlights & underlines
        for (hl in highlights) {
            val rects = hl.parseRects()
            if (rects.isEmpty()) continue
            val isUnderline = hl.style == Highlight.STYLE_UNDERLINE
            for (i in rects.indices) {
                toViewRect(pageRect, rects[i], drawRect)
                if (isUnderline) {
                    canvas.drawLine(
                        drawRect.left,
                        drawRect.bottom,
                        drawRect.right,
                        drawRect.bottom,
                        savedUnderlinePaint
                    )
                } else {
                    canvas.drawRect(drawRect, savedShadePaint)
                    canvas.drawLine(
                        drawRect.left,
                        drawRect.bottom,
                        drawRect.right,
                        drawRect.bottom,
                        savedShadeBorderPaint
                    )
                }
                if (i == rects.lastIndex && hl.note.isNotBlank()) {
                    val badgeSize = 14f * density
                    val bx = (drawRect.right + 2f * density).coerceAtMost(pageRect.right - badgeSize)
                    val by = (drawRect.top - 2f * density).coerceAtLeast(pageRect.top)
                    canvas.drawRect(bx, by, bx + badgeSize, by + badgeSize, noteBadgeBgPaint)
                    canvas.drawText(
                        "✎",
                        bx + badgeSize * 0.5f,
                        by + badgeSize * 0.78f,
                        noteBadgeTextPaint
                    )
                }
            }
        }

        // 2. Draw live selection & draggable start/end handles
        if (hasActiveSelection()) {
            val start = minOf(anchorWordIdx, focusWordIdx)
            val end = maxOf(anchorWordIdx, focusWordIdx)
            val selectedLineRects = PdfTextExtractor.mergeWordsIntoLineRects(words.subList(start, end + 1))
            if (selectedLineRects.isNotEmpty()) {
                for (nr in selectedLineRects) {
                    toViewRect(pageRect, nr, drawRect)
                    canvas.drawRect(drawRect, activeSelectionFillPaint)
                    canvas.drawLine(drawRect.left, drawRect.top, drawRect.right, drawRect.top, activeSelectionStrokePaint)
                    canvas.drawLine(drawRect.left, drawRect.bottom, drawRect.right, drawRect.bottom, activeSelectionStrokePaint)
                }

                // Start handle (top-left of first line)
                toViewRect(pageRect, selectedLineRects.first(), drawRect)
                canvas.drawLine(drawRect.left, drawRect.top - handleRadiusPx, drawRect.left, drawRect.bottom, activeSelectionStrokePaint)
                canvas.drawCircle(drawRect.left, drawRect.top - handleRadiusPx, handleRadiusPx, handlePaint)

                // End handle (bottom-right of last line)
                toViewRect(pageRect, selectedLineRects.last(), drawRect)
                canvas.drawLine(drawRect.right, drawRect.top, drawRect.right, drawRect.bottom + handleRadiusPx, activeSelectionStrokePaint)
                canvas.drawCircle(drawRect.right, drawRect.bottom + handleRadiusPx, handleRadiusPx, handlePaint)
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val pageRect = computePageRect()
        if (pageRect.width() <= 1f || pageRect.height() <= 1f) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                removeCallbacks(longPressRunnable)
                downX = event.x
                downY = event.y

                // Check if user grabbed start or end handle of an active selection
                val hitHandle = checkHandleHit(pageRect, event.x, event.y)
                if (hitHandle != TouchMode.NONE) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    touchMode = hitHandle
                    return true
                }

                touchMode = TouchMode.PENDING_TAP_OR_LONG_PRESS
                postDelayed(longPressRunnable, 360L)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - downX
                val dy = event.y - downY
                val normX = ((event.x - pageRect.left) / pageRect.width()).coerceIn(0f, 1f)
                val normY = ((event.y - pageRect.top) / pageRect.height()).coerceIn(0f, 1f)

                when (touchMode) {
                    TouchMode.PENDING_TAP_OR_LONG_PRESS -> {
                        if (hypot(dx, dy) > touchSlopPx) {
                            removeCallbacks(longPressRunnable)
                            touchMode = TouchMode.SWIPING
                        }
                    }
                    TouchMode.LONG_PRESS_SELECTING -> {
                        val nearest = findWordNear(normX, normY, maxDist = 0.25f)
                        if (nearest >= 0 && nearest != focusWordIdx) {
                            focusWordIdx = nearest
                            invalidate()
                            emitSelection()
                        }
                    }
                    TouchMode.DRAG_START_HANDLE -> {
                        val curEnd = maxOf(anchorWordIdx, focusWordIdx)
                        val nearest = findWordNear(normX, normY, maxDist = 0.25f)
                        if (nearest in 0..curEnd) {
                            anchorWordIdx = nearest
                            focusWordIdx = curEnd
                            invalidate()
                            emitSelection()
                        }
                    }
                    TouchMode.DRAG_END_HANDLE -> {
                        val curStart = minOf(anchorWordIdx, focusWordIdx)
                        val nearest = findWordNear(normX, normY, maxDist = 0.25f)
                        if (nearest >= curStart && nearest in words.indices) {
                            anchorWordIdx = curStart
                            focusWordIdx = nearest
                            invalidate()
                            emitSelection()
                        }
                    }
                    else -> Unit
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                val dx = event.x - downX
                val dy = event.y - downY
                val normX = ((event.x - pageRect.left) / pageRect.width()).coerceIn(0f, 1f)
                val normY = ((event.y - pageRect.top) / pageRect.height()).coerceIn(0f, 1f)

                when (touchMode) {
                    TouchMode.PENDING_TAP_OR_LONG_PRESS -> {
                        val tappedHl = findHighlightAt(normX, normY)
                        if (tappedHl != null) {
                            clearSelection()
                            onHighlightClicked?.invoke(tappedHl.id)
                        } else if (hasActiveSelection()) {
                            clearSelection()
                        } else {
                            onEmptyTap?.invoke(event.x)
                        }
                    }
                    TouchMode.SWIPING -> {
                        if (abs(dx) >= swipeMinPx && abs(dx) > abs(dy) * 1.3f) {
                            onPageSwipe?.invoke(if (dx < 0) 1 else -1)
                        } else if (enableVerticalSwipePageTurn && abs(dy) >= swipeMinPx && abs(dy) >= abs(dx)) {
                            onPageSwipe?.invoke(if (dy < 0) 1 else -1)
                        }
                    }
                    TouchMode.LONG_PRESS_SELECTING,
                    TouchMode.DRAG_START_HANDLE,
                    TouchMode.DRAG_END_HANDLE -> {
                        emitSelection()
                    }
                    TouchMode.NONE -> Unit
                }
                touchMode = TouchMode.NONE
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                touchMode = TouchMode.NONE
                return false
            }
        }
        return false
    }

    private fun checkHandleHit(pageRect: RectF, x: Float, y: Float): TouchMode {
        if (!hasActiveSelection()) return TouchMode.NONE
        val start = minOf(anchorWordIdx, focusWordIdx)
        val end = maxOf(anchorWordIdx, focusWordIdx)
        val rects = PdfTextExtractor.mergeWordsIntoLineRects(words.subList(start, end + 1))
        if (rects.isEmpty()) return TouchMode.NONE

        toViewRect(pageRect, rects.first(), drawRect)
        val startHx = drawRect.left
        val startHy = drawRect.top - handleRadiusPx
        if (hypot(x - startHx, y - startHy) <= handleHitRadiusPx) {
            return TouchMode.DRAG_START_HANDLE
        }

        toViewRect(pageRect, rects.last(), drawRect)
        val endHx = drawRect.right
        val endHy = drawRect.bottom + handleRadiusPx
        if (hypot(x - endHx, y - endHy) <= handleHitRadiusPx) {
            return TouchMode.DRAG_END_HANDLE
        }
        return TouchMode.NONE
    }

    private fun emitSelection() {
        if (!hasActiveSelection()) return
        val start = minOf(anchorWordIdx, focusWordIdx)
        val end = maxOf(anchorWordIdx, focusWordIdx)
        val slice = words.subList(start, end + 1)
        val text = PdfTextExtractor.joinSelectedWords(slice)
        val lineRects = PdfTextExtractor.mergeWordsIntoLineRects(slice)
        onSelectionChanged?.invoke(text, lineRects)
    }

    private fun findWordNear(nx: Float, ny: Float, maxDist: Float): Int {
        var bestIdx = -1
        var bestDist = maxDist
        for (i in words.indices) {
            val r = words[i].rect
            val dx = when {
                nx < r.left -> r.left - nx
                nx > r.right -> nx - r.right
                else -> 0f
            }
            val dy = when {
                ny < r.top -> (r.top - ny) * 1.4f
                ny > r.bottom -> (ny - r.bottom) * 1.4f
                else -> 0f
            }
            val d = hypot(dx, dy)
            if (d <= bestDist) {
                bestDist = d
                bestIdx = i
            }
        }
        return bestIdx
    }

    private fun findHighlightAt(nx: Float, ny: Float): Highlight? {
        val pad = 0.008f
        for (hl in highlights.asReversed()) {
            for (r in hl.parseRects()) {
                if (nx in (r.left - pad)..(r.right + pad) && ny in (r.top - pad)..(r.bottom + pad)) {
                    return hl
                }
            }
        }
        return null
    }

    private fun toViewRect(pageRect: RectF, nr: NormalizedRect, out: RectF) {
        out.set(
            pageRect.left + nr.left * pageRect.width(),
            pageRect.top + nr.top * pageRect.height(),
            pageRect.left + nr.right * pageRect.width(),
            pageRect.top + nr.bottom * pageRect.height()
        )
    }
}
