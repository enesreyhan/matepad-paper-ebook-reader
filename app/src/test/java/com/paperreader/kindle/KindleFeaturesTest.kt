package com.paperreader.kindle

import com.paperreader.kindle.drive.DriveApiClient
import com.paperreader.kindle.model.Highlight
import com.paperreader.kindle.model.InkPoint
import com.paperreader.kindle.model.NormalizedRect
import com.paperreader.kindle.model.PdfStroke
import com.paperreader.kindle.model.VocabularyEntry
import com.paperreader.kindle.parser.DictionaryClient
import com.paperreader.kindle.parser.PdfTextExtractor
import com.paperreader.kindle.parser.PdfWordBox
import com.paperreader.kindle.ui.BookAdapter
import com.paperreader.kindle.ui.ReaderActivity
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KindleFeaturesTest {

    @Test
    fun serializesAndParsesPdfStylusStrokes() {
        val stroke = PdfStroke(
            bookId = 7L,
            pageIndex = 3,
            tool = PdfStroke.TOOL_HIGHLIGHTER,
            strokeWidth = 16f,
            points = listOf(InkPoint(0.25f, 0.5f), InkPoint(0.75f, 0.5f))
        )
        val json = stroke.toPointsJson()
        val parsed = PdfStroke.parsePointsJson(json)
        assertEquals(2, parsed.size)
        assertEquals(0.25f, parsed[0].x, 0.0001f)
        assertEquals(0.75f, parsed[1].x, 0.0001f)

        val ulStroke = PdfStroke(
            bookId = 7L,
            pageIndex = 3,
            tool = PdfStroke.TOOL_UNDERLINE,
            strokeWidth = 2.6f,
            points = listOf(InkPoint(0.1f, 0.4f), InkPoint(0.9f, 0.4f))
        )
        assertEquals("underline", ulStroke.tool)
        assertEquals(2, PdfStroke.parsePointsJson(ulStroke.toPointsJson()).size)
    }

    @Test
    fun formatsKindleMyClippingsTxtWithSeparators() {
        val highlights = listOf(
            Highlight(
                id = 1L,
                bookId = 2L,
                chapterIndex = 1,
                pageIndex = 14,
                chapterTitle = "İkinci Bölüm",
                selectedText = "Dünyada hiçbir şey kalıcı değildir.",
                note = "Tekrar oku"
            )
        )
        val txt = DriveApiClient.formatMyClippingsTxt("Saatleri Ayarlama Enstitüsü", "Ahmet Hamdi Tanpınar", highlights)
        assertTrue(txt.contains("Saatleri Ayarlama Enstitüsü (Ahmet Hamdi Tanpınar)"))
        assertTrue(txt.contains("Dünyada hiçbir şey kalıcı değildir."))
        assertTrue(txt.contains("Tekrar oku"))
        assertTrue(txt.contains("=========="))
    }

    @Test
    fun parsesTdkAndEnglishDictionaryResponses() {
        val tdkSample = """[{"anlamlarListe":[{"anlam":"Bir kimsenin veya bir şeyin başka bir kimse ya da şeyle karıştırılmasını önleyen nitelik."}]}]"""
        val tdkOut = DictionaryClient.parseTdkJson(tdkSample)
        assertTrue(tdkOut.contains("1. Bir kimsenin"))

        val enSample = """[{"phonetic":"/bʊk/","meanings":[{"partOfSpeech":"noun","definitions":[{"definition":"A written or printed work consisting of pages."}]}]}]"""
        val enOut = DictionaryClient.parseEnglishDictJson(enSample)
        assertTrue(enOut.contains("/bʊk/"))
        assertTrue(enOut.contains("(noun)"))
    }

    @Test
    fun normalizesEnglishAndTurkishWordsWithProperLocale() {
        assertEquals("important", DictionaryClient.normalizeForEnglish("Important."))
        assertEquals("idea", DictionaryClient.normalizeForEnglish("\"IDEA\""))
        assertEquals("ışık", DictionaryClient.normalizeForTurkish("IŞIK!"))
    }

    @Test
    fun stripsConflictingViewportMetaWhilePreservingCharset() {
        val html = """<html><head><meta charset="utf-8"/><meta name="viewport" content="width=980, initial-scale=1.0" /></head><body><p>Hi</p></body></html>"""
        val stripped = ReaderActivity.stripExistingViewportMeta(html)
        assertTrue(stripped.contains("""<meta charset="utf-8"/>"""))
        assertTrue(!stripped.contains("width=980"))
    }

    @Test
    fun preservesBackslashesInInjectedReaderScript() {
        val html = "<html><head><title>Kitap</title></head><body><p>Merhaba Dünya</p></body></html>"
        val script = """<script>var words = txt.split(/\s+/); var price = "${'$'}100";</script>"""
        val out = ReaderActivity.insertStyleBlockLiterally(html, script)
        assertTrue("Backslash in /\\s+/ must not be stripped", out.contains("""/\s+/"""))
        assertTrue("Dollar sign must not crash or be eaten", out.contains("${'$'}100"))
    }

    @Test
    fun formatsKavramlarAsMarkdown() {
        val list = listOf(
            VocabularyEntry(
                id = 1L,
                word = "Melankoli",
                definition = "Kara sevda, hüzün",
                translation = "Melancholy",
                bookTitle = "Kürk Mantolu Madonna",
                contextSentence = "İçinde derin bir melankoli vardı.",
                mastered = false
            )
        )
        val md = DriveApiClient.formatVocabularyMarkdown(list)
        assertTrue(md.contains("# Kavramlar"))
        assertTrue(md.contains("## Melankoli *(Öğrenilecek)*"))
        assertTrue(md.contains("**Çeviri:** Melancholy"))
        assertTrue(md.contains("Kaynak: Kürk Mantolu Madonna"))
    }

    @Test
    fun extractsWordsAndMergesLineRectsFromPdfPage() {
        PDDocument().use { doc ->
            val page = PDPage()
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 14f)
                cs.newLineAtOffset(72f, 700f)
                cs.showText("Hello Kindle Reader")
                cs.endText()
            }

            val words = PdfTextExtractor.extractPageWords(doc, 0)
            assertEquals(listOf("Hello", "Kindle", "Reader"), words.map { it.text })
            assertEquals("Hello Kindle Reader", PdfTextExtractor.joinSelectedWords(words))

            val mergedLines = PdfTextExtractor.mergeWordsIntoLineRects(words)
            assertEquals(1, mergedLines.size)
            val line = mergedLines.first()
            assertTrue(line.left in 0.05f..0.25f)
            assertTrue(line.right > line.left)
            assertTrue(line.top in 0.05f..0.25f)
            assertTrue(line.bottom > line.top)

            val encoded = Highlight.encodeRectsJson(mergedLines)
            val decoded = Highlight.parseRectsJson(encoded)
            assertEquals(1, decoded.size)
            assertEquals(line.left, decoded[0].left, 0.0001f)
            assertEquals(line.right, decoded[0].right, 0.0001f)
        }
    }

    @Test
    fun mergesMultiLinePdfSelectionIntoTwoLineRects() {
        val w1 = PdfWordBox("Satir", NormalizedRect(0.1f, 0.20f, 0.25f, 0.23f))
        val w2 = PdfWordBox("Bir", NormalizedRect(0.27f, 0.20f, 0.38f, 0.23f))
        val w3 = PdfWordBox("Ikinci", NormalizedRect(0.1f, 0.26f, 0.28f, 0.29f))
        val merged = PdfTextExtractor.mergeWordsIntoLineRects(listOf(w1, w2, w3))
        assertEquals(2, merged.size)
        assertEquals(0.1f, merged[0].left, 0.0001f)
        assertEquals(0.38f, merged[0].right, 0.0001f)
    }

    @Test
    fun calculatesCoverInSampleSize() {
        assertEquals(4, BookAdapter.calculateInSampleSize(1600, 2400, 360, 560))
        assertEquals(8, BookAdapter.calculateInSampleSize(2880, 4480, 360, 560))
        assertEquals(1, BookAdapter.calculateInSampleSize(200, 300, 360, 560))
        assertEquals(1, BookAdapter.calculateInSampleSize(0, 0, 360, 560))
    }

    @Test
    fun capsTallPdfRenderDimensionsWithinMemoryBudget() {
        val (normW, normH) = ReaderActivity.computePdfRenderSize(600, 800, 1200)
        assertEquals(1200, normW)
        assertEquals(1600, normH)

        val (wideW, wideH) = ReaderActivity.computePdfRenderSize(1000, 500, 1800)
        assertEquals(1600, wideW)
        assertEquals(800, wideH)

        val (tallW, tallH) = ReaderActivity.computePdfRenderSize(600, 6000, 1200)
        assertTrue("Tall page height must be capped at 2400, got $tallH", tallH <= 2400)
        assertTrue("Tall page pixels must stay within budget, got ${tallW * tallH}", tallW * tallH <= 1600 * 2400)
        assertTrue(tallW >= 1 && tallH >= 1)
    }

    @Test
    fun selectsMostVisiblePageByOverlapArea() {
        // Page 10 has 5% (50px) visible at top, Page 11 has 95% (950px) visible
        val pages = listOf(
            Triple(10, -950, 50),
            Triple(11, 50, 1000)
        )
        assertEquals(11, ReaderActivity.selectMostVisiblePage(pages, 0, 1000))

        // Exact tie breaks by distance to viewport center, then smallest index
        val tie = listOf(
            Triple(4, 0, 500),
            Triple(5, 500, 1000)
        )
        assertEquals(4, ReaderActivity.selectMostVisiblePage(tie, 0, 1000))

        assertEquals(-1, ReaderActivity.selectMostVisiblePage(emptyList(), 0, 1000))
    }

    @Test
    fun detectsLikelyTurkishAndEnglishText() {
        assertEquals("tr", DictionaryClient.detectLikelyLanguage("Bugün çok güzel bir kitap okudum."))
        assertEquals("tr", DictionaryClient.detectLikelyLanguage("IŞIK"))
        assertEquals("tr", DictionaryClient.detectLikelyLanguage("ve bir bu kitap"))
        assertEquals("en", DictionaryClient.detectLikelyLanguage("This is the book that we read."))
        assertEquals("unknown", DictionaryClient.detectLikelyLanguage("xyz"))
    }
}
