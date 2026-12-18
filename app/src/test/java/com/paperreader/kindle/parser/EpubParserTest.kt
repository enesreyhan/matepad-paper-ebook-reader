package com.paperreader.kindle.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class EpubParserTest {

    @Test
    fun parsesMetadataAndChaptersFromMinimalEpub() {
        val tempFile = File.createTempFile("test_book", ".epub")
        tempFile.deleteOnExit()

        ZipOutputStream(FileOutputStream(tempFile)).use { zip ->
            zip.putNextEntry(ZipEntry("META-INF/container.xml"))
            zip.write(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                  <rootfiles>
                    <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                  </rootfiles>
                </container>
                """.trimIndent().toByteArray()
            )
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("OEBPS/content.opf"))
            zip.write(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                    <dc:title>Kürk Mantolu Madonna</dc:title>
                    <dc:creator>Sabahattin Ali</dc:creator>
                  </metadata>
                  <manifest>
                    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                    <item id="ch1" href="ch1.html" media-type="application/xhtml+xml"/>
                  </manifest>
                  <spine toc="ncx">
                    <itemref idref="ch1"/>
                  </spine>
                </package>
                """.trimIndent().toByteArray()
            )
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("OEBPS/toc.ncx"))
            zip.write(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                  <navMap>
                    <navPoint id="n1" playOrder="1">
                      <navLabel><text>Birinci Bölüm</text></navLabel>
                      <content src="ch1.html"/>
                    </navPoint>
                  </navMap>
                </ncx>
                """.trimIndent().toByteArray()
            )
            zip.closeEntry()

            zip.putNextEntry(ZipEntry("OEBPS/ch1.html"))
            zip.write("<html><body><p>Merhaba Dünya</p></body></html>".toByteArray())
            zip.closeEntry()
        }

        val meta = EpubParser.parseMetadata(tempFile)
        assertEquals("Kürk Mantolu Madonna", meta.title)
        assertEquals("Sabahattin Ali", meta.author)
        assertEquals(1, meta.chapters.size)
        assertEquals("Birinci Bölüm", meta.chapters[0].title)
        assertEquals("OEBPS/ch1.html", meta.chapters[0].href)

        val extractDir = File(tempFile.parentFile, "extract_${System.nanoTime()}")
        assertTrue(EpubParser.extractEpubToDir(tempFile, extractDir))
        assertTrue(File(extractDir, "OEBPS/ch1.html").exists())
        extractDir.deleteRecursively()
    }
}
