package com.paperreader.kindle.parser

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.paperreader.kindle.data.LibraryDatabase
import com.paperreader.kindle.model.Highlight
import com.paperreader.kindle.model.PdfStroke
import java.io.File
import java.io.FileOutputStream

/**
 * Exports a PDF copy with both finger text highlights/underlines and M-Pencil vector strokes
 * baked onto the annotated pages.
 */
object PdfAnnotationExporter {

    fun exportAnnotatedPdf(
        sourcePdf: File,
        bookId: Long,
        db: LibraryDatabase,
        outputFile: File
    ): File {
        val allHighlightsByPage = db.getHighlights(bookId).groupBy { it.pageIndex }

        val penPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val underlineInkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.SQUARE
        }
        val highlighterInkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(72, 0, 0, 0)
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.SQUARE
            strokeJoin = Paint.Join.ROUND
        }
        val textShadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(80, 0, 0, 0)
            style = Paint.Style.FILL
        }
        val textUnderlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.SQUARE
        }

        val outDoc = PdfDocument()
        try {
            ParcelFileDescriptor.open(sourcePdf, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    val path = Path()
                    val drawRect = RectF()

                    for (pageIdx in 0 until renderer.pageCount) {
                        renderer.openPage(pageIdx).use { srcPage ->
                            val scale = 2
                            val bmpW = (srcPage.width * scale).coerceAtMost(2400)
                            val bmpH = ((bmpW.toFloat() / srcPage.width.coerceAtLeast(1)) * srcPage.height)
                                .toInt().coerceAtLeast(1)

                            val bmp = Bitmap.createBitmap(bmpW, bmpH, Bitmap.Config.ARGB_8888)
                            val bmpCanvas = Canvas(bmp)
                            bmpCanvas.drawColor(Color.WHITE)
                            srcPage.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

                            val scaleFactor = bmpW / 600f
                            penPaint.strokeWidth = 2.3f * scaleFactor
                            underlineInkPaint.strokeWidth = 2.8f * scaleFactor
                            highlighterInkPaint.strokeWidth = 15f * scaleFactor
                            textUnderlinePaint.strokeWidth = 2.6f * scaleFactor

                            // 1. Draw finger text highlights & underlines
                            for (hl in allHighlightsByPage[pageIdx].orEmpty()) {
                                val isUl = hl.style == Highlight.STYLE_UNDERLINE
                                for (nr in hl.parseRects()) {
                                    drawRect.set(
                                        nr.left * bmpW,
                                        nr.top * bmpH,
                                        nr.right * bmpW,
                                        nr.bottom * bmpH
                                    )
                                    if (isUl) {
                                        bmpCanvas.drawLine(
                                            drawRect.left,
                                            drawRect.bottom,
                                            drawRect.right,
                                            drawRect.bottom,
                                            textUnderlinePaint
                                        )
                                    } else {
                                        bmpCanvas.drawRect(drawRect, textShadePaint)
                                    }
                                }
                            }

                            // 2. Draw M-Pencil freehand strokes
                            val strokes = db.getPdfStrokes(bookId, pageIdx)
                            for (s in strokes) {
                                val pts = s.points
                                if (pts.isEmpty()) continue
                                val paint = when (s.tool) {
                                    PdfStroke.TOOL_HIGHLIGHTER -> highlighterInkPaint
                                    PdfStroke.TOOL_UNDERLINE -> underlineInkPaint
                                    else -> penPaint
                                }
                                if (pts.size == 1) {
                                    bmpCanvas.drawPoint(pts[0].x * bmpW, pts[0].y * bmpH, paint)
                                } else {
                                    path.reset()
                                    path.moveTo(pts[0].x * bmpW, pts[0].y * bmpH)
                                    if (s.tool == PdfStroke.TOOL_UNDERLINE) {
                                        val last = pts.last()
                                        path.lineTo(last.x * bmpW, last.y * bmpH)
                                    } else {
                                        for (i in 1 until pts.size) {
                                            path.lineTo(pts[i].x * bmpW, pts[i].y * bmpH)
                                        }
                                    }
                                    bmpCanvas.drawPath(path, paint)
                                }
                            }

                            val pageInfo = PdfDocument.PageInfo.Builder(srcPage.width, srcPage.height, pageIdx + 1).create()
                            val destPage = outDoc.startPage(pageInfo)
                            destPage.canvas.drawBitmap(
                                bmp,
                                Rect(0, 0, bmpW, bmpH),
                                Rect(0, 0, srcPage.width, srcPage.height),
                                null
                            )
                            outDoc.finishPage(destPage)
                            bmp.recycle()
                        }
                    }
                }
            }
            FileOutputStream(outputFile).use { fos ->
                outDoc.writeTo(fos)
            }
        } finally {
            outDoc.close()
        }
        return outputFile
    }
}
