package com.paperreader.kindle.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.paperreader.kindle.model.InkPoint
import com.paperreader.kindle.model.PdfStroke
import kotlin.math.hypot

/**
 * Optional M-Pencil freehand annotation layer for PDF pages.
 *
 * Crucial UX guarantee:
 * - When [stylusModeEnabled] is false (default), all saved strokes remain visible on the page,
 *   while [onTouchEvent] returns false immediately so 100% of touches pass through.
 * - Even when [stylusModeEnabled] is true, finger touches (TOOL_TYPE_FINGER) ALWAYS return false
 *   and pass straight through to [PdfTextSelectionOverlayView] and RecyclerView scrolling/tapping!
 *   Only hardware stylus events (TOOL_TYPE_STYLUS / TOOL_TYPE_ERASER) draw or erase ink.
 */
class PdfInkOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class ActiveTool {
        PEN,
        UNDERLINE,
        HIGHLIGHTER,
        ERASER
    }

    var pageAspectRatio: Float = 0f
        set(value) {
            field = value
            invalidate()
        }

    var stylusModeEnabled: Boolean = false
        set(value) {
            field = value
            if (!value) {
                livePoints.clear()
                isDrawingStroke = false
            }
            invalidate()
        }

    var activeTool: ActiveTool = ActiveTool.PEN

    var onStrokesChanged: ((List<PdfStroke>) -> Unit)? = null

    private var bookId: Long = 0L
    private var pageIndex: Int = 0
    private val strokes = mutableListOf<PdfStroke>()
    private val livePoints = mutableListOf<InkPoint>()
    private var isDrawingStroke = false
    private var liveIsEraser = false

    private val density = resources.displayMetrics.density
    private val pageBounds = RectF()
    private val strokePath = Path()

    private val penPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2.3f * density
    }

    private val underlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
        strokeJoin = Paint.Join.MITER
        strokeWidth = 2.8f * density
    }

    private val highlighterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(72, 0, 0, 0)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.SQUARE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 15f * density
    }

    fun bindPageStrokes(targetBookId: Long, targetPageIndex: Int, existingStrokes: List<PdfStroke>) {
        bookId = targetBookId
        pageIndex = targetPageIndex
        strokes.clear()
        strokes.addAll(existingStrokes)
        livePoints.clear()
        isDrawingStroke = false
        invalidate()
    }

    fun getStrokes(): List<PdfStroke> = strokes.toList()

    fun undoLastStroke(): Boolean {
        if (strokes.isEmpty()) return false
        strokes.removeAt(strokes.lastIndex)
        invalidate()
        onStrokesChanged?.invoke(strokes.toList())
        return true
    }

    fun clearPageStrokes(): Boolean {
        if (strokes.isEmpty()) return false
        strokes.clear()
        invalidate()
        onStrokesChanged?.invoke(emptyList())
        return true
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
        val rect = computePageRect()
        if (rect.width() <= 1f || rect.height() <= 1f) return

        for (s in strokes) {
            drawStrokePoints(canvas, rect, s.points, s.tool)
        }

        if (isDrawingStroke && !liveIsEraser && livePoints.isNotEmpty()) {
            val liveToolName = when (activeTool) {
                ActiveTool.UNDERLINE -> PdfStroke.TOOL_UNDERLINE
                ActiveTool.HIGHLIGHTER -> PdfStroke.TOOL_HIGHLIGHTER
                else -> PdfStroke.TOOL_PEN
            }
            val ptsToDraw = if (activeTool == ActiveTool.UNDERLINE && livePoints.size >= 2) {
                val first = livePoints.first()
                val last = livePoints.last()
                listOf(first, InkPoint(last.x, first.y))
            } else {
                livePoints
            }
            drawStrokePoints(canvas, rect, ptsToDraw, liveToolName)
        }
    }

    private fun drawStrokePoints(
        canvas: Canvas,
        pageRect: RectF,
        pts: List<InkPoint>,
        tool: String
    ) {
        if (pts.isEmpty()) return
        val paint = when (tool) {
            PdfStroke.TOOL_HIGHLIGHTER -> highlighterPaint
            PdfStroke.TOOL_UNDERLINE -> underlinePaint
            else -> penPaint
        }

        if (pts.size == 1) {
            val px = pageRect.left + pts[0].x * pageRect.width()
            val py = pageRect.top + pts[0].y * pageRect.height()
            canvas.drawPoint(px, py, paint)
            return
        }

        strokePath.reset()
        val x0 = pageRect.left + pts[0].x * pageRect.width()
        val y0 = pageRect.top + pts[0].y * pageRect.height()
        strokePath.moveTo(x0, y0)

        if (tool == PdfStroke.TOOL_UNDERLINE) {
            val last = pts.last()
            val xEnd = pageRect.left + last.x * pageRect.width()
            val yEnd = pageRect.top + last.y * pageRect.height()
            strokePath.lineTo(xEnd, yEnd)
        } else {
            for (i in 1 until pts.size) {
                val px = pageRect.left + pts[i].x * pageRect.width()
                val py = pageRect.top + pts[i].y * pageRect.height()
                strokePath.lineTo(px, py)
            }
        }
        canvas.drawPath(strokePath, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!stylusModeEnabled) return false

        val toolType = event.getToolType(0)
        val isStylus = toolType == MotionEvent.TOOL_TYPE_STYLUS ||
            toolType == MotionEvent.TOOL_TYPE_ERASER

        // Finger touches ALWAYS pass straight through to text selection & page scrolling!
        if (!isStylus) {
            return false
        }

        val rect = computePageRect()
        if (rect.width() <= 1f || rect.height() <= 1f) return false

        val nx = ((event.x - rect.left) / rect.width()).coerceIn(0f, 1f)
        val ny = ((event.y - rect.top) / rect.height()).coerceIn(0f, 1f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.x !in rect.left..rect.right || event.y !in rect.top..rect.bottom) {
                    return false
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                isDrawingStroke = true
                liveIsEraser = (activeTool == ActiveTool.ERASER || toolType == MotionEvent.TOOL_TYPE_ERASER)
                livePoints.clear()
                if (liveIsEraser) {
                    eraseNear(nx, ny)
                } else {
                    livePoints.add(InkPoint(nx, ny))
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDrawingStroke) return false
                if (liveIsEraser) {
                    eraseNear(nx, ny)
                } else {
                    val historySize = event.historySize
                    for (h in 0 until historySize) {
                        val hnx = ((event.getHistoricalX(h) - rect.left) / rect.width()).coerceIn(0f, 1f)
                        val hny = ((event.getHistoricalY(h) - rect.top) / rect.height()).coerceIn(0f, 1f)
                        appendFilteredPoint(hnx, hny)
                    }
                    appendFilteredPoint(nx, ny)
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!isDrawingStroke) return false
                isDrawingStroke = false
                if (!liveIsEraser) {
                    appendFilteredPoint(nx, ny)
                    commitLiveStroke()
                }
                livePoints.clear()
                invalidate()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                isDrawingStroke = false
                livePoints.clear()
                invalidate()
                return false
            }
        }
        return false
    }

    private fun appendFilteredPoint(nx: Float, ny: Float) {
        val last = livePoints.lastOrNull()
        if (last == null || hypot(nx - last.x, ny - last.y) >= 0.0018f) {
            livePoints.add(InkPoint(nx, ny))
        }
    }

    private fun commitLiveStroke() {
        if (livePoints.isEmpty()) return
        val toolStr: String
        val widthDp: Float
        val finalPts: List<InkPoint>

        when (activeTool) {
            ActiveTool.UNDERLINE -> {
                toolStr = PdfStroke.TOOL_UNDERLINE
                widthDp = 2.8f
                val first = livePoints.first()
                val last = livePoints.last()
                finalPts = listOf(first, InkPoint(last.x, first.y))
            }
            ActiveTool.HIGHLIGHTER -> {
                toolStr = PdfStroke.TOOL_HIGHLIGHTER
                widthDp = 15f
                finalPts = livePoints.toList()
            }
            else -> {
                toolStr = PdfStroke.TOOL_PEN
                widthDp = 2.3f
                finalPts = livePoints.toList()
            }
        }

        strokes.add(
            PdfStroke(
                bookId = bookId,
                pageIndex = pageIndex,
                tool = toolStr,
                strokeWidth = widthDp,
                points = finalPts
            )
        )
        onStrokesChanged?.invoke(strokes.toList())
    }

    private fun eraseNear(nx: Float, ny: Float) {
        val radius = 0.025f
        val removed = strokes.removeAll { stroke ->
            stroke.points.any { pt -> hypot(pt.x - nx, pt.y - ny) <= radius }
        }
        if (removed) {
            invalidate()
            onStrokesChanged?.invoke(strokes.toList())
        }
    }
}
