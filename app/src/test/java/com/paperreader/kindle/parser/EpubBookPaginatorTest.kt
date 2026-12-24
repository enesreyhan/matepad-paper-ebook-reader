package com.paperreader.kindle.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EpubBookPaginatorTest {

    @Test
    fun measuresHtmlChapterExcludingStylesScriptsAndCountingImages() {
        val html = """
            <html><head><style>body { color: black; }</style></head>
            <body>
              <script>console.log("ignore me");</script>
              <h1>Bölüm Bir</h1>
              <p>Kurşun kalem pratiktir.</p>
              <img src="fig1.png" alt="fig"/>
              <svg viewBox="0 0 10 10"></svg>
            </body></html>
        """.trimIndent()

        val metric = EpubBookPaginator.measureHtmlChapter(html)
        assertEquals(2, metric.imageCount)
        assertTrue(metric.textChars > 0)
        assertEquals(5, metric.wordCount)
        assertTrue(metric.previewSnippet.contains("Kurşun kalem"))
        assertTrue(!metric.previewSnippet.contains("console.log"))
        assertTrue(!metric.previewSnippet.contains("color: black"))
    }

    @Test
    fun mapsGlobalAndChapterPagesRoundTripAcrossBook() {
        val metrics = listOf(
            ChapterMetric(textChars = 300, wordCount = 50, imageCount = 0),
            ChapterMetric(textChars = 5400, wordCount = 900, imageCount = 0),
            ChapterMetric(textChars = 2700, wordCount = 450, imageCount = 1)
        )
        val paginator = EpubBookPaginator(metrics, initialFontSizeSp = 20, initialLineHeight = 1.6f, initialMarginPx = 28)
        val total = paginator.totalBookPages()
        assertTrue(total > 5)

        assertEquals(0, paginator.chapterStartBookPage(0))
        assertEquals(paginator.chapterPageCount(0), paginator.chapterStartBookPage(1))
        assertEquals(
            paginator.chapterPageCount(0) + paginator.chapterPageCount(1),
            paginator.chapterStartBookPage(2)
        )

        for (g in 0 until total) {
            val (chap, page) = paginator.fromGlobalPageIndex(g)
            assertEquals("Round-trip failed for global page $g", g, paginator.toGlobalPageIndex(chap, page))
        }
    }

    @Test
    fun calibratesFromMultiPageChapterWithoutBeingSkewedByShortCover() {
        val metrics = listOf(
            ChapterMetric(textChars = 120, wordCount = 20, imageCount = 0), // Cover
            ChapterMetric(textChars = 5000, wordCount = 800, imageCount = 0),
            ChapterMetric(textChars = 5000, wordCount = 800, imageCount = 0)
        )
        val paginator = EpubBookPaginator(metrics, initialFontSizeSp = 20, initialLineHeight = 1.6f, initialMarginPx = 28)
        val initialCh2Estimate = paginator.chapterPageCount(2)

        // Short 1-page cover must not shrink/skew density estimate
        paginator.recordMeasuredChapter(chapterIndex = 0, actualPages = 1, actualWords = 20)
        assertEquals(initialCh2Estimate, paginator.chapterPageCount(2))

        // Multi-page chapter (5000 chars over 10 pages -> 5000/9.5 ≈ 526 chars/page)
        paginator.recordMeasuredChapter(chapterIndex = 1, actualPages = 10, actualWords = 820)
        assertEquals(10, paginator.chapterPageCount(1))
        assertEquals(10, paginator.chapterPageCount(2))

        // Remaining words use measured word count for chapter 1 (820) plus chapter 2 words (800)
        assertEquals(800, paginator.remainingWordsInBook(chapterIndex = 1, pageInChapter = 9))
        assertEquals(1210, paginator.remainingWordsInBook(chapterIndex = 1, pageInChapter = 4))
    }

    @Test
    fun increasesEstimatedPagesWhenFontSizeGrowsAfterReset() {
        val metrics = listOf(
            ChapterMetric(textChars = 10000, wordCount = 1600, imageCount = 0)
        )
        val paginator = EpubBookPaginator(metrics, initialFontSizeSp = 18, initialLineHeight = 1.5f, initialMarginPx = 20)
        val smallFontPages = paginator.totalBookPages()

        paginator.resetMeasurements(fontSizeSp = 30, lineHeight = 1.8f, marginPx = 40)
        val largeFontPages = paginator.totalBookPages()

        assertTrue("Expected larger font ($largeFontPages) > smaller font ($smallFontPages)", largeFontPages > smallFontPages)
    }

    @Test
    fun computesWeightedProgressPercentSoShortCoverDoesNotJump() {
        val metrics = listOf(
            ChapterMetric(textChars = 100, wordCount = 15, imageCount = 0),
            ChapterMetric(textChars = 12000, wordCount = 2000, imageCount = 0)
        )
        val paginator = EpubBookPaginator(metrics, initialFontSizeSp = 20, initialLineHeight = 1.6f, initialMarginPx = 28)
        val coverPct = paginator.progressPercent(chapterIndex = 0, pageInChapter = 0)
        assertTrue("Short cover should be well below 50%, got $coverPct", coverPct < 15f)
        val lastPage = paginator.chapterPageCount(1) - 1
        assertEquals(100f, paginator.progressPercent(chapterIndex = 1, pageInChapter = lastPage), 0.01f)
    }
}
