package com.paperreader.kindle.drive

import com.paperreader.kindle.model.Highlight
import com.paperreader.kindle.model.VocabularyEntry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DriveFileItem(
    val id: String,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val modifiedTime: String
)

data class DriveFolder(
    val id: String,
    val name: String
)

object DriveApiClient {

    fun buildEbookQuery(searchText: String? = null): String {
        val base = "trashed = false and (" +
            "name contains '.epub' or name contains '.pdf' or name contains '.txt' " +
            "or mimeType = 'application/epub+zip' or mimeType = 'application/pdf'" +
            ")"
        val clean = searchText?.trim()?.replace("'", "\\'")
        return if (!clean.isNullOrBlank()) {
            "$base and name contains '$clean'"
        } else {
            base
        }
    }

    internal fun sanitizeFileName(raw: String, fallback: String): String {
        val base = raw.substringAfterLast('/')
            .substringAfterLast('\\')
            .replace("..", "")
            .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
            .trim()
        return base.ifEmpty { fallback }
    }

    fun listEbooks(accessToken: String, searchText: String? = null): List<DriveFileItem> {
        val q = URLEncoder.encode(buildEbookQuery(searchText), "UTF-8")
        val fields = URLEncoder.encode("files(id,name,mimeType,size,modifiedTime)", "UTF-8")
        val urlStr = "https://www.googleapis.com/drive/v3/files?q=$q&fields=$fields&pageSize=100&orderBy=modifiedTime%20desc"

        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Authorization", "Bearer $accessToken")
        }

        val text = try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("Drive API hatası ($code): $body")
            }
            body
        } finally {
            conn.disconnect()
        }

        val root = JSONObject(text)
        val arr = root.optJSONArray("files") ?: return emptyList()
        val result = mutableListOf<DriveFileItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            result.add(
                DriveFileItem(
                    id = obj.getString("id"),
                    name = obj.getString("name"),
                    mimeType = obj.optString("mimeType", ""),
                    sizeBytes = obj.optString("size", "0").toLongOrNull() ?: 0L,
                    modifiedTime = obj.optString("modifiedTime", "")
                )
            )
        }
        return result
    }

    fun downloadFile(
        accessToken: String,
        fileId: String,
        destFile: File,
        onProgress: (Int) -> Unit = {}
    ) {
        val urlStr = "https://www.googleapis.com/drive/v3/files/$fileId?alt=media"
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("Authorization", "Bearer $accessToken")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw IllegalStateException("İndirme hatası ($code): $err")
            }

            val total = conn.contentLengthLong
            destFile.parentFile?.mkdirs()
            conn.inputStream.use { input ->
                FileOutputStream(destFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    var downloaded = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        if (total > 0) {
                            onProgress(((downloaded * 100) / total).toInt().coerceIn(0, 100))
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    fun extractFileIdFromLink(input: String): String? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null
        val patterns = listOf(
            Regex("/file/d/([a-zA-Z0-9_-]+)"),
            Regex("[?&]id=([a-zA-Z0-9_-]+)"),
            Regex("^([a-zA-Z0-9_-]{20,})$")
        )
        for (p in patterns) {
            val match = p.find(trimmed)
            if (match != null) return match.groupValues[1]
        }
        return null
    }

    fun downloadPublicLink(
        linkOrId: String,
        booksDir: File,
        fallbackName: String = "drive_book.epub"
    ): File {
        val fileId = extractFileIdFromLink(linkOrId)
            ?: throw IllegalArgumentException("Geçerli bir Google Drive dosya linki veya ID girin.")
        val urlStr = "https://drive.google.com/uc?export=download&id=$fileId"
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 60_000
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Dosya indirilemedi (HTTP $code). Dosyanın paylaşıma açık olduğundan emin olun.")
            }
            val contentType = conn.contentType.orEmpty().lowercase()
            if (contentType.contains("text/html")) {
                throw IllegalStateException("Dosya herkese açık değil veya onay sayfası döndü. Google hesabınızla giriş yapıp indirebilirsiniz.")
            }

            val disposition = conn.getHeaderField("Content-Disposition").orEmpty()
            val parsedName = Regex("filename\\*?=(?:UTF-8'')?\"?([^\";]+)\"?")
                .find(disposition)?.groupValues?.getOrNull(1)
                ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
                ?: fallbackName
            val safeName = sanitizeFileName(parsedName, fallbackName)

            booksDir.mkdirs()
            val canonicalDir = booksDir.canonicalPath + File.separator
            var dest = File(booksDir, safeName)
            var i = 1
            while (dest.exists()) {
                val base = safeName.substringBeforeLast('.')
                val ext = safeName.substringAfterLast('.', "")
                dest = File(booksDir, if (ext.isEmpty()) "${base}_$i" else "${base}_$i.$ext")
                i++
            }
            if (!dest.canonicalPath.startsWith(canonicalDir)) {
                throw IllegalArgumentException("Geçersiz dosya adı.")
            }

            conn.inputStream.use { input ->
                FileOutputStream(dest).use { output ->
                    input.copyTo(output)
                }
            }
            dest
        } finally {
            conn.disconnect()
        }
    }

    fun listFolders(accessToken: String, parentId: String = "root"): List<DriveFolder> {
        val q = URLEncoder.encode(
            "trashed = false and mimeType = 'application/vnd.google-apps.folder' and '$parentId' in parents",
            "UTF-8"
        )
        val fields = URLEncoder.encode("files(id,name)", "UTF-8")
        val urlStr = "https://www.googleapis.com/drive/v3/files?q=$q&fields=$fields&pageSize=100&orderBy=name"
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Authorization", "Bearer $accessToken")
        }
        val text = try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("Klasörler listelenemedi ($code): $body")
            }
            body
        } finally {
            conn.disconnect()
        }
        val arr = JSONObject(text).optJSONArray("files") ?: return emptyList()
        val list = mutableListOf<DriveFolder>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            list.add(DriveFolder(id = obj.getString("id"), name = obj.getString("name")))
        }
        return list
    }

    fun createFolder(accessToken: String, name: String, parentId: String = "root"): DriveFolder {
        val payload = JSONObject().apply {
            put("name", name.trim())
            put("mimeType", "application/vnd.google-apps.folder")
            put("parents", JSONArray().put(parentId))
        }.toString()

        val conn = (URL("https://www.googleapis.com/drive/v3/files").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        val text = try {
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("Klasör oluşturulamadı ($code): $body")
            }
            body
        } finally {
            conn.disconnect()
        }
        val obj = JSONObject(text)
        return DriveFolder(id = obj.getString("id"), name = obj.getString("name"))
    }

    fun uploadMarkdownFile(
        accessToken: String,
        folderId: String,
        fileName: String,
        content: String
    ): String {
        val boundary = "PaperReaderBoundary_${System.currentTimeMillis()}"
        val metadata = JSONObject().apply {
            put("name", fileName)
            put("mimeType", "text/markdown")
            put("parents", JSONArray().put(folderId))
        }.toString()

        val body = buildString {
            append("--").append(boundary).append("\r\n")
            append("Content-Type: application/json; charset=UTF-8\r\n\r\n")
            append(metadata).append("\r\n")
            append("--").append(boundary).append("\r\n")
            append("Content-Type: text/markdown; charset=UTF-8\r\n\r\n")
            append(content).append("\r\n")
            append("--").append(boundary).append("--\r\n")
        }

        val conn = (URL("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart")
            .openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
        }
        return try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("Yükleme hatası ($code): $text")
            }
            JSONObject(text).optString("id", "")
        } finally {
            conn.disconnect()
        }
    }

    fun uploadBinaryFile(
        accessToken: String,
        folderId: String,
        fileName: String,
        mimeType: String,
        sourceFile: File
    ): String {
        val boundary = "PaperReaderBin_${System.currentTimeMillis()}"
        val metadata = JSONObject().apply {
            put("name", fileName)
            put("mimeType", mimeType)
            put("parents", JSONArray().put(folderId))
        }.toString()

        val conn = (URL("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart")
            .openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 90_000
            setChunkedStreamingMode(64 * 1024)
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Content-Type", "multipart/related; boundary=$boundary")
        }

        return try {
            conn.outputStream.use { out ->
                val header = "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n" +
                    "--$boundary\r\nContent-Type: $mimeType\r\n\r\n"
                out.write(header.toByteArray(Charsets.UTF_8))
                sourceFile.inputStream().use { it.copyTo(out) }
                out.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
            }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("Dosya yükleme hatası ($code): $text")
            }
            JSONObject(text).optString("id", "")
        } finally {
            conn.disconnect()
        }
    }

    fun formatMyClippingsTxt(
        bookTitle: String,
        author: String,
        highlights: List<Highlight>
    ): String {
        val df = SimpleDateFormat("EEEE, d MMMM yyyy HH:mm:ss", Locale.getDefault())
        return buildString {
            for (hl in highlights) {
                append("$bookTitle ($author)\r\n")
                append("- Sizin Vurgunuz · ${hl.chapterTitle.ifBlank { "Bölüm ${hl.chapterIndex + 1}" }} · Sayfa ${hl.pageIndex + 1} | Eklendi: ${df.format(Date(hl.createdAt))}\r\n\r\n")
                append(hl.selectedText).append("\r\n")
                append("==========\r\n")
                if (hl.note.isNotBlank()) {
                    append("$bookTitle ($author)\r\n")
                    append("- Sizin Notunuz · Sayfa ${hl.pageIndex + 1} | Eklendi: ${df.format(Date(hl.createdAt))}\r\n\r\n")
                    append(hl.note).append("\r\n")
                    append("==========\r\n")
                }
            }
        }
    }

    fun mergeMyClippingsTxt(existing: String, incoming: String): String {
        val seen = linkedSetOf<String>()
        val ordered = mutableListOf<String>()
        fun addBlocks(raw: String) {
            for (part in raw.split("==========")) {
                val trimmed = part.trim()
                if (trimmed.isNotEmpty() && seen.add(trimmed)) {
                    ordered.add(trimmed)
                }
            }
        }
        addBlocks(existing)
        addBlocks(incoming)
        return buildString {
            for (block in ordered) {
                append(block).append("\r\n==========\r\n")
            }
        }
    }

    const val SYNC_FILE_NAME = "ekitap_okuyucu_sync_backup.json"

    fun findLatestSyncBackupId(accessToken: String): String? {
        val q = URLEncoder.encode("trashed = false and name = '$SYNC_FILE_NAME'", "UTF-8")
        val urlStr = "https://www.googleapis.com/drive/v3/files?q=$q&fields=files(id,name)&orderBy=modifiedTime%20desc&pageSize=1"
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Authorization", "Bearer $accessToken")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code == 401 || code == 403) {
                throw IllegalStateException("Google Drive oturum veya yetki hatası ($code). Lütfen tekrar giriş yapın.")
            }
            if (code !in 200..299) {
                throw IllegalStateException("Google Drive sunucu hatası ($code): ${text.take(180)}")
            }
            val arr = JSONObject(text).optJSONArray("files") ?: return null
            if (arr.length() > 0) arr.getJSONObject(0).getString("id") else null
        } finally {
            conn.disconnect()
        }
    }

    fun downloadTextContent(accessToken: String, fileId: String): String {
        val urlStr = "https://www.googleapis.com/drive/v3/files/$fileId?alt=media"
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $accessToken")
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("Yedek okunamadı ($code): $text")
            }
            text
        } finally {
            conn.disconnect()
        }
    }

    fun formatHighlightsMarkdown(
        bookTitle: String,
        author: String,
        highlights: List<Highlight>
    ): String {
        val df = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
        return buildString {
            append("# ").append(bookTitle).append("\n")
            append("**Yazar:** ").append(author).append("  \n")
            append("**Dışa Aktarım:** ").append(df.format(Date())).append("  \n")
            append("**Toplam İşaret:** ").append(highlights.size).append("\n\n")
            append("---\n\n")

            var lastChapter = ""
            for (hl in highlights) {
                val chap = hl.chapterTitle.ifBlank { "Bölüm ${hl.chapterIndex + 1}" }
                if (chap != lastChapter) {
                    append("## ").append(chap).append("\n\n")
                    lastChapter = chap
                }
                append("> ").append(hl.selectedText.replace("\n", "\n> ")).append("\n\n")
                if (hl.note.isNotBlank()) {
                    append("**Not:** ").append(hl.note).append("\n\n")
                }
                append("*Sayfa ${hl.pageIndex + 1} · ${df.format(Date(hl.createdAt))}*\n\n")
            }
        }
    }

    fun formatVocabularyMarkdown(entries: List<VocabularyEntry>): String {
        val df = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
        return buildString {
            append("# Kavramlar\n")
            append("**Dışa Aktarım:** ").append(df.format(Date())).append("  \n")
            append("**Toplam Kavram:** ").append(entries.size).append("\n\n")
            append("---\n\n")

            for (entry in entries) {
                val status = if (entry.mastered) "Öğrenildi" else "Öğrenilecek"
                append("## ").append(entry.word).append(" *(").append(status).append(")*\n\n")
                if (entry.translation.isNotBlank()) {
                    append("**Çeviri:** ").append(entry.translation).append("\n\n")
                }
                if (entry.definition.isNotBlank()) {
                    append("**Açıklama / Sözlük:**\n").append(entry.definition).append("\n\n")
                }
                if (entry.contextSentence.isNotBlank() && entry.contextSentence != entry.word) {
                    append("> ").append(entry.contextSentence.replace("\n", "\n> ")).append("\n\n")
                }
                val metaParts = mutableListOf<String>()
                if (entry.bookTitle.isNotBlank()) metaParts.add("Kaynak: ${entry.bookTitle}")
                metaParts.add(df.format(Date(entry.createdAt)))
                append("*").append(metaParts.joinToString(" · ")).append("*\n\n")
            }
        }
    }
}
