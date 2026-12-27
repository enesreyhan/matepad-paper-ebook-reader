package com.paperreader.kindle.drive

import com.paperreader.kindle.model.Highlight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveApiClientTest {

    @Test
    fun extractsFileIdFromVariousGoogleDriveLinks() {
        assertEquals(
            "1AbCdEfGhIjKlMnOpQrStUvWxYz012345",
            DriveApiClient.extractFileIdFromLink("https://drive.google.com/file/d/1AbCdEfGhIjKlMnOpQrStUvWxYz012345/view?usp=sharing")
        )
        assertEquals(
            "1AbCdEfGhIjKlMnOpQrStUvWxYz012345",
            DriveApiClient.extractFileIdFromLink("https://drive.google.com/open?id=1AbCdEfGhIjKlMnOpQrStUvWxYz012345")
        )
        assertEquals(
            "1AbCdEfGhIjKlMnOpQrStUvWxYz012345",
            DriveApiClient.extractFileIdFromLink("1AbCdEfGhIjKlMnOpQrStUvWxYz012345")
        )
        assertNull(DriveApiClient.extractFileIdFromLink("https://example.com/book.epub"))
    }

    @Test
    fun buildsEbookQueryWithOptionalSearch() {
        val qAll = DriveApiClient.buildEbookQuery(null)
        assertTrue(qAll.contains(".epub"))
        assertTrue(qAll.contains(".pdf"))

        val qFiltered = DriveApiClient.buildEbookQuery("Sabahattin")
        assertTrue(qFiltered.contains("name contains 'Sabahattin'"))
    }

    @Test
    fun formatsHighlightsAsKindleMarkdown() {
        val list = listOf(
            Highlight(
                id = 1L,
                bookId = 1L,
                chapterIndex = 0,
                pageIndex = 4,
                chapterTitle = "Birinci Bölüm",
                selectedText = "İnsan her şeye alışıyor.",
                note = "Önemli alıntı"
            )
        )
        val md = DriveApiClient.formatHighlightsMarkdown("Kürk Mantolu Madonna", "Sabahattin Ali", list)
        assertTrue(md.contains("# Kürk Mantolu Madonna"))
        assertTrue(md.contains("## Birinci Bölüm"))
        assertTrue(md.contains("> İnsan her şeye alışıyor."))
        assertTrue(md.contains("**Not:** Önemli alıntı"))
    }

    @Test
    fun sanitizesFileNamesAgainstPathTraversal() {
        assertEquals("passwd", DriveApiClient.sanitizeFileName("../../etc/passwd", "book.epub"))
        assertEquals("my book.epub", DriveApiClient.sanitizeFileName("dir/my book.epub", "book.epub"))
        assertEquals("evil.pdf", DriveApiClient.sanitizeFileName("..\\..\\evil.pdf", "book.epub"))
        assertEquals("book.epub", DriveApiClient.sanitizeFileName("   ", "book.epub"))
        assertEquals("book.epub", DriveApiClient.sanitizeFileName("../..", "book.epub"))
    }

    @Test
    fun mergesMyClippingsWithoutDuplicateBlocks() {
        val blockA = "Kitap (Yazar)\r\n- Sizin Vurgunuz · Sayfa 1\r\n\r\nBirinci alıntı"
        val blockB = "Kitap (Yazar)\r\n- Sizin Vurgunuz · Sayfa 2\r\n\r\nİkinci alıntı"
        val existing = "$blockA\r\n==========\r\n"
        val incoming = "$blockA\r\n==========\r\n$blockB\r\n==========\r\n"

        val merged = DriveApiClient.mergeMyClippingsTxt(existing, incoming)
        assertEquals(1, merged.split("Birinci alıntı").size - 1)
        assertEquals(1, merged.split("İkinci alıntı").size - 1)
        assertTrue(merged.indexOf("Birinci alıntı") < merged.indexOf("İkinci alıntı"))
    }

    @Test
    fun sanitizesObsidianExportFileNamePreservingTurkishLetters() {
        assertEquals(
            "Kürk Mantolu Madonna - İnceleme",
            com.paperreader.kindle.util.PublicStorageWriter.sanitizeExportFileName("Kürk Mantolu Madonna: - İnceleme?/\\*")
        )
        assertEquals(
            "Kitap",
            com.paperreader.kindle.util.PublicStorageWriter.sanitizeExportFileName("../../::??")
        )
        val longName = "ĞÜŞİÖÇ".repeat(20)
        val sanitized = com.paperreader.kindle.util.PublicStorageWriter.sanitizeExportFileName(longName)
        assertTrue(sanitized.length <= 70)
        assertTrue(sanitized.startsWith("ĞÜŞİÖÇ"))
    }
}
