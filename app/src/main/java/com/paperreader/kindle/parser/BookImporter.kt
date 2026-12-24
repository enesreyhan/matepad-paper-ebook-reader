package com.paperreader.kindle.parser

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import com.paperreader.kindle.data.LibraryDatabase
import com.paperreader.kindle.model.Book
import com.paperreader.kindle.model.BookFormat
import java.io.File
import java.io.FileOutputStream

object BookImporter {

    fun importFromUri(context: Context, uri: Uri, db: LibraryDatabase): Book? {
        val fileName = queryFileName(context, uri) ?: return null
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val format = BookFormat.fromExtension(ext) ?: return null

        val booksDir = File(context.filesDir, "books").apply { mkdirs() }
        val destFile = uniqueDestFile(booksDir, fileName)

        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(destFile).use { output ->
                input.copyTo(output)
            }
        } ?: return null

        return importLocalFile(context, destFile, format, db)
    }

    fun scanDeviceFolders(context: Context, db: LibraryDatabase): Int {
        val folders = listOfNotNull(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            File(Environment.getExternalStorageDirectory(), "Books"),
            File(Environment.getExternalStorageDirectory(), "eBooks")
        )
        var added = 0
        for (folder in folders) {
            if (!folder.exists() || !folder.isDirectory) continue
            folder.walkTopDown().maxDepth(3).forEach { file ->
                if (!file.isFile) return@forEach
                val format = BookFormat.fromExtension(file.extension) ?: return@forEach
                if (db.getBookByPath(file.absolutePath) == null) {
                    if (importLocalFile(context, file, format, db) != null) {
                        added++
                    }
                }
            }
        }
        return added
    }

    fun importLocalFile(
        context: Context,
        file: File,
        format: BookFormat,
        db: LibraryDatabase
    ): Book? {
        val existing = db.getBookByPath(file.absolutePath)
        if (existing != null) return existing

        val coversDir = File(context.filesDir, "covers").apply { mkdirs() }
        val coverDest = File(coversDir, "${file.absolutePath.hashCode().toUInt()}.png")

        var title = file.nameWithoutExtension
        var author = "Bilinmeyen Yazar"
        var coverPath: String? = null
        var totalPages = 0

        when (format) {
            BookFormat.EPUB -> {
                val meta = EpubParser.parseMetadata(file)
                title = meta.title
                author = meta.author
                if (meta.coverEntryPath != null && EpubParser.extractCover(file, meta.coverEntryPath, coverDest)) {
                    coverPath = coverDest.absolutePath
                }
            }
            BookFormat.PDF -> {
                totalPages = renderPdfCover(file, coverDest)
                if (coverDest.exists()) {
                    coverPath = coverDest.absolutePath
                }
            }
            BookFormat.TXT -> {
                // Plain text uses typographic cover
            }
        }

        val book = Book(
            title = title,
            author = author,
            filePath = file.absolutePath,
            format = format,
            coverPath = coverPath,
            totalPages = totalPages,
            addedAt = System.currentTimeMillis()
        )
        val id = db.insertOrIgnoreBook(book)
        return if (id > 0) book.copy(id = id) else db.getBookByPath(file.absolutePath)
    }

    private fun renderPdfCover(pdfFile: File, destFile: File): Int {
        return try {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    val pageCount = renderer.pageCount
                    if (pageCount > 0) {
                        renderer.openPage(0).use { page ->
                            val targetW = 420
                            val targetH = (targetW * page.height.toFloat() / page.width.toFloat().coerceAtLeast(1f))
                                .toInt().coerceAtLeast(1)
                            val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                            Canvas(bmp).drawColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            FileOutputStream(destFile).use { out ->
                                bmp.compress(Bitmap.CompressFormat.PNG, 90, out)
                            }
                            bmp.recycle()
                        }
                    }
                    pageCount
                }
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun queryFileName(context: Context, uri: Uri): String? {
        if (uri.scheme == "content") {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) {
                    return cursor.getString(idx)
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun uniqueDestFile(dir: File, fileName: String): File {
        val safeName = com.paperreader.kindle.drive.DriveApiClient.sanitizeFileName(fileName, "imported_book.epub")
        var candidate = File(dir, safeName)
        if (!candidate.exists()) return candidate
        val base = safeName.substringBeforeLast('.')
        val ext = safeName.substringAfterLast('.', "")
        var i = 1
        while (candidate.exists()) {
            val name = if (ext.isEmpty()) "${base}_$i" else "${base}_$i.$ext"
            candidate = File(dir, name)
            i++
        }
        return candidate
    }
}
