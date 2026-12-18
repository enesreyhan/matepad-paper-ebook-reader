package com.paperreader.kindle.parser

import android.content.Context
import com.paperreader.kindle.model.NormalizedRect
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.StringWriter
import kotlin.math.abs

data class PdfWordBox(
    val text: String,
    val rect: NormalizedRect
)

object PdfTextExtractor {

    @Volatile
    private var initialized = false

    fun ensureInitialized(context: Context) {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    PDFBoxResourceLoader.init(context.applicationContext)
                    initialized = true
                }
            }
        }
    }

    /**
     * Extracts words and their normalized [0..1] bounding boxes for a 0-based pageIndex.
     * Caller should synchronize on document if sharing a PDDocument across threads.
     */
    fun extractPageWords(document: PDDocument, pageIndex: Int): List<PdfWordBox> {
        if (pageIndex !in 0 until document.numberOfPages) return emptyList()
        val words = mutableListOf<PdfWordBox>()

        val stripper = object : PDFTextStripper() {
            init {
                sortByPosition = true
                startPage = pageIndex + 1
                endPage = pageIndex + 1
            }

            override fun writeString(text: String?, textPositions: MutableList<TextPosition>?) {
                if (textPositions.isNullOrEmpty()) return

                val sb = StringBuilder()
                var minX = Float.MAX_VALUE
                var maxX = -Float.MAX_VALUE
                var minTopY = Float.MAX_VALUE
                var maxBottomY = -Float.MAX_VALUE
                var pageW = 1f
                var pageH = 1f
                var prevEndX = -1f
                var prevBaselineY = -1f

                fun flushWord() {
                    val w = sb.toString().trim()
                    if (w.isNotEmpty() && maxX > minX && pageW > 0f && pageH > 0f) {
                        val l = (minX / pageW).coerceIn(0f, 1f)
                        val r = (maxX / pageW).coerceIn(l, 1f)
                        val t = (minTopY / pageH).coerceIn(0f, 1f)
                        val b = (maxBottomY / pageH).coerceIn(t, 1f)
                        if (r > l && b > t) {
                            words.add(PdfWordBox(w, NormalizedRect(l, t, r, b)))
                        }
                    }
                    sb.setLength(0)
                    minX = Float.MAX_VALUE
                    maxX = -Float.MAX_VALUE
                    minTopY = Float.MAX_VALUE
                    maxBottomY = -Float.MAX_VALUE
                }

                for (tp in textPositions) {
                    val ch = tp.unicode ?: continue
                    if (ch.isBlank()) {
                        flushWord()
                        prevEndX = -1f
                        continue
                    }

                    val pw = tp.pageWidth.takeIf { it > 0f } ?: 1f
                    val ph = tp.pageHeight.takeIf { it > 0f } ?: 1f
                    pageW = pw
                    pageH = ph

                    val h = tp.heightDir.takeIf { it > 0f } ?: (tp.fontSizeInPt.coerceAtLeast(8f))
                    val w = tp.widthDirAdj.takeIf { it > 0f } ?: (h * 0.45f)
                    val x = tp.xDirAdj
                    val baseY = tp.yDirAdj

                    val spaceThresh = (tp.widthOfSpace.takeIf { it > 1f } ?: (h * 0.35f)) * 0.55f
                    val sameLine = prevBaselineY < 0f || abs(baseY - prevBaselineY) <= h * 0.65f
                    val gap = if (prevEndX >= 0f) x - prevEndX else 0f

                    if (sb.isNotEmpty() && (!sameLine || gap > spaceThresh || gap < -w * 1.5f)) {
                        flushWord()
                    }

                    sb.append(ch)
                    if (x < minX) minX = x
                    if (x + w > maxX) maxX = x + w
                    val glyphTop = baseY - h * 1.12f
                    val glyphBottom = baseY + h * 0.28f
                    if (glyphTop < minTopY) minTopY = glyphTop
                    if (glyphBottom > maxBottomY) maxBottomY = glyphBottom

                    prevEndX = x + w
                    prevBaselineY = baseY
                }
                flushWord()
            }
        }

        stripper.writeText(document, StringWriter())
        return words
    }

    fun extractPagePlainText(document: PDDocument, pageIndex: Int): String {
        if (pageIndex !in 0 until document.numberOfPages) return ""
        val stripper = PDFTextStripper().apply {
            sortByPosition = true
            startPage = pageIndex + 1
            endPage = pageIndex + 1
        }
        return stripper.getText(document).orEmpty()
    }

    /**
     * Merges consecutive word boxes on the same visual line into single continuous line rectangles
     * so highlights and underlines have zero gaps between words.
     */
    fun mergeWordsIntoLineRects(selectedWords: List<PdfWordBox>): List<NormalizedRect> {
        if (selectedWords.isEmpty()) return emptyList()
        val lines = mutableListOf<NormalizedRect>()
        var cur = selectedWords.first().rect

        for (i in 1 until selectedWords.size) {
            val next = selectedWords[i].rect
            val curH = (cur.bottom - cur.top).coerceAtLeast(0.005f)
            val curMidY = (cur.top + cur.bottom) * 0.5f
            val nextMidY = (next.top + next.bottom) * 0.5f

            val sameLine = abs(nextMidY - curMidY) <= curH * 0.65f && next.left >= cur.left - 0.03f
            if (sameLine) {
                cur = NormalizedRect(
                    left = minOf(cur.left, next.left),
                    top = minOf(cur.top, next.top),
                    right = maxOf(cur.right, next.right),
                    bottom = maxOf(cur.bottom, next.bottom)
                )
            } else {
                lines.add(cur)
                cur = next
            }
        }
        lines.add(cur)
        return lines
    }

    fun joinSelectedWords(selectedWords: List<PdfWordBox>): String {
        if (selectedWords.isEmpty()) return ""
        val sb = StringBuilder()
        for (i in selectedWords.indices) {
            if (i > 0) sb.append(' ')
            sb.append(selectedWords[i].text)
        }
        return sb.toString().replace(Regex("-\\s+"), "")
    }
}
