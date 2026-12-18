package com.paperreader.kindle.parser

import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URLDecoder
import java.util.zip.ZipFile

data class EpubChapter(
    val index: Int,
    val title: String,
    val href: String
)

data class EpubMetadata(
    val title: String,
    val author: String,
    val coverEntryPath: String?,
    val opfDir: String,
    val chapters: List<EpubChapter>
)

object EpubParser {

    fun parseMetadata(epubFile: File): EpubMetadata {
        ZipFile(epubFile).use { zip ->
            val opfPath = findOpfPath(zip) ?: return fallbackMetadata(epubFile)
            val opfDir = opfPath.substringBeforeLast('/', "")
            val opfEntry = zip.getEntry(opfPath) ?: return fallbackMetadata(epubFile)

            var title = epubFile.nameWithoutExtension
            var author = "Bilinmeyen Yazar"
            var coverMetaId: String? = null
            var coverHrefFromProp: String? = null
            var ncxId: String? = null
            var navHref: String? = null

            val manifest = mutableMapOf<String, String>() // id -> resolved href
            val spineIds = mutableListOf<String>()

            zip.getInputStream(opfEntry).use { stream ->
                val parser = newParser(stream)
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        val tag = parser.name.substringAfterLast(':')
                        when (tag) {
                            "title" -> {
                                val text = safeNextText(parser).trim()
                                if (text.isNotEmpty()) title = text
                            }
                            "creator" -> {
                                val text = safeNextText(parser).trim()
                                if (text.isNotEmpty()) author = text
                            }
                            "meta" -> {
                                if (parser.getAttributeValue(null, "name") == "cover") {
                                    coverMetaId = parser.getAttributeValue(null, "content")
                                }
                            }
                            "item" -> {
                                val id = parser.getAttributeValue(null, "id")
                                val href = parser.getAttributeValue(null, "href")
                                val props = parser.getAttributeValue(null, "properties") ?: ""
                                if (id != null && href != null) {
                                    val resolved = resolvePath(opfDir, decodeHref(href))
                                    manifest[id] = resolved
                                    if (props.split(" ").contains("cover-image")) {
                                        coverHrefFromProp = resolved
                                    }
                                    if (props.split(" ").contains("nav")) {
                                        navHref = resolved
                                    }
                                }
                            }
                            "spine" -> {
                                ncxId = parser.getAttributeValue(null, "toc")
                            }
                            "itemref" -> {
                                val idref = parser.getAttributeValue(null, "idref")
                                if (idref != null) spineIds.add(idref)
                            }
                        }
                    }
                    event = parser.next()
                }
            }

            val coverEntryPath = coverHrefFromProp ?: coverMetaId?.let { manifest[it] }
            val tocTitles = mutableMapOf<String, String>()

            val ncxPath = ncxId?.let { manifest[it] }
            if (ncxPath != null) {
                parseNcxTitles(zip, ncxPath, tocTitles)
            } else if (navHref != null) {
                parseNavTitles(zip, navHref, tocTitles)
            }

            val chapters = spineIds.mapIndexedNotNull { idx, idref ->
                val href = manifest[idref] ?: return@mapIndexedNotNull null
                val chapterTitle = tocTitles[href]
                    ?: tocTitles.entries.firstOrNull { it.key.substringBefore('#') == href }?.value
                    ?: "Bölüm ${idx + 1}"
                EpubChapter(index = idx, title = chapterTitle, href = href)
            }

            return EpubMetadata(
                title = title,
                author = author,
                coverEntryPath = coverEntryPath,
                opfDir = opfDir,
                chapters = chapters
            )
        }
    }

    fun extractCover(epubFile: File, coverEntryPath: String, destFile: File): Boolean {
        return try {
            ZipFile(epubFile).use { zip ->
                val entry = zip.getEntry(coverEntryPath) ?: return false
                destFile.parentFile?.mkdirs()
                zip.getInputStream(entry).use { input ->
                    FileOutputStream(destFile).use { output ->
                        input.copyTo(output)
                    }
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun extractEpubToDir(epubFile: File, targetDir: File): Boolean {
        val marker = File(targetDir, ".extracted_ok")
        if (marker.exists()) return true
        return try {
            targetDir.mkdirs()
            val canonicalTarget = targetDir.canonicalPath
            ZipFile(epubFile).use { zip ->
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entry.isDirectory) continue
                    val outFile = File(targetDir, entry.name)
                    if (!outFile.canonicalPath.startsWith(canonicalTarget + File.separator)) {
                        continue // Zip-slip guard
                    }
                    outFile.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(outFile).use { output ->
                            input.copyTo(output)
                        }
                    }
                }
            }
            marker.createNewFile()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun findOpfPath(zip: ZipFile): String? {
        val container = zip.getEntry("META-INF/container.xml") ?: return null
        zip.getInputStream(container).use { stream ->
            val parser = newParser(stream)
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name.substringAfterLast(':') == "rootfile") {
                    val path = parser.getAttributeValue(null, "full-path")
                    if (!path.isNullOrBlank()) return path
                }
                event = parser.next()
            }
        }
        return null
    }

    private fun parseNcxTitles(zip: ZipFile, ncxPath: String, out: MutableMap<String, String>) {
        val entry = zip.getEntry(ncxPath) ?: return
        val ncxDir = ncxPath.substringBeforeLast('/', "")
        zip.getInputStream(entry).use { stream ->
            val parser = newParser(stream)
            var currentLabel: String? = null
            var inNavLabel = false
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> {
                        val tag = parser.name.substringAfterLast(':')
                        when (tag) {
                            "navLabel" -> inNavLabel = true
                            "text" -> if (inNavLabel) {
                                currentLabel = safeNextText(parser).trim()
                            }
                            "content" -> {
                                val src = parser.getAttributeValue(null, "src")
                                val label = currentLabel
                                if (!src.isNullOrBlank() && !label.isNullOrBlank()) {
                                    val resolved = resolvePath(ncxDir, decodeHref(src.substringBefore('#')))
                                    out.putIfAbsent(resolved, label)
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name.substringAfterLast(':') == "navLabel") {
                            inNavLabel = false
                        }
                    }
                }
                event = parser.next()
            }
        }
    }

    private fun parseNavTitles(zip: ZipFile, navPath: String, out: MutableMap<String, String>) {
        val entry = zip.getEntry(navPath) ?: return
        val navDir = navPath.substringBeforeLast('/', "")
        zip.getInputStream(entry).use { stream ->
            val parser = newParser(stream)
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name.substringAfterLast(':') == "a") {
                    val href = parser.getAttributeValue(null, "href")
                    val text = safeNextText(parser).trim()
                    if (!href.isNullOrBlank() && text.isNotBlank()) {
                        val resolved = resolvePath(navDir, decodeHref(href.substringBefore('#')))
                        out.putIfAbsent(resolved, text)
                    }
                }
                event = parser.next()
            }
        }
    }

    private fun newParser(stream: InputStream): XmlPullParser {
        val factory = XmlPullParserFactory.newInstance()
        factory.isNamespaceAware = false
        return factory.newPullParser().apply {
            setInput(stream, "UTF-8")
        }
    }

    private fun safeNextText(parser: XmlPullParser): String {
        return try {
            parser.nextText() ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun decodeHref(href: String): String {
        return try {
            URLDecoder.decode(href, "UTF-8")
        } catch (_: Exception) {
            href
        }
    }

    private fun resolvePath(baseDir: String, relative: String): String {
        val combined = if (baseDir.isEmpty()) relative else "$baseDir/$relative"
        val parts = mutableListOf<String>()
        for (segment in combined.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.lastIndex)
                else -> parts.add(segment)
            }
        }
        return parts.joinToString("/")
    }

    private fun fallbackMetadata(file: File) = EpubMetadata(
        title = file.nameWithoutExtension,
        author = "Bilinmeyen Yazar",
        coverEntryPath = null,
        opfDir = "",
        chapters = emptyList()
    )
}
