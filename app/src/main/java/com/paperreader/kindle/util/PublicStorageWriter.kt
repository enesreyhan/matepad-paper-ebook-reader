package com.paperreader.kindle.util

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream

object PublicStorageWriter {

    fun sanitizeExportFileName(raw: String, fallback: String = "Kitap"): String {
        val cleaned = raw
            .replace("..", "")
            .replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F\\u007F]"), "")
            .trim()
            .trim('.')
            .trim()
            .take(70)
            .trim()
            .trimEnd('.')
            .trim()
        return cleaned.ifEmpty { fallback }
    }

    fun readTextFromDocuments(
        context: Context,
        fileName: String,
        subFolder: String? = null
    ): String {
        val cleanSub = subFolder?.trim()?.trim('/')?.replace("..", "")?.takeIf { it.isNotEmpty() }
        val relPath = if (cleanSub == null) {
            Environment.DIRECTORY_DOCUMENTS
        } else {
            "${Environment.DIRECTORY_DOCUMENTS}/$cleanSub"
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val existingUri = findExistingDocumentUri(context, fileName, relPath) ?: return ""
            try {
                context.contentResolver.openInputStream(existingUri)?.bufferedReader(Charsets.UTF_8)?.use {
                    it.readText()
                }.orEmpty()
            } catch (_: Exception) {
                ""
            }
        } else {
            val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            val dir = if (cleanSub == null) docs else File(docs, cleanSub)
            val target = File(dir, fileName)
            if (target.exists() && target.isFile) {
                try {
                    target.readText(Charsets.UTF_8)
                } catch (_: Exception) {
                    ""
                }
            } else {
                ""
            }
        }
    }

    fun writeTextToDocuments(
        context: Context,
        fileName: String,
        content: String,
        append: Boolean = false,
        mimeType: String = if (fileName.endsWith(".md", ignoreCase = true)) "text/markdown" else "text/plain",
        subFolder: String? = null
    ): String {
        val cleanSub = subFolder?.trim()?.trim('/')?.replace("..", "")?.takeIf { it.isNotEmpty() }
        val relPath = if (cleanSub == null) {
            Environment.DIRECTORY_DOCUMENTS
        } else {
            "${Environment.DIRECTORY_DOCUMENTS}/$cleanSub"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val collection = MediaStore.Files.getContentUri("external")
            val existingUri = findExistingDocumentUri(context, fileName, relPath)

            val finalContent = if (append && existingUri != null) {
                val old = try {
                    resolver.openInputStream(existingUri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                } catch (_: Exception) {
                    ""
                }
                old + content
            } else {
                content
            }

            if (existingUri != null) {
                resolver.openOutputStream(existingUri, "wt")?.use { out ->
                    out.write(finalContent.toByteArray(Charsets.UTF_8))
                } ?: throw IllegalStateException("Dosya güncellenemedi: $fileName")
                return "$relPath/$fileName"
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            }
            val uri = resolver.insert(collection, values)
                ?: throw IllegalStateException("Documents klasöründe dosya oluşturulamadı")
            resolver.openOutputStream(uri)?.use { out ->
                out.write(finalContent.toByteArray(Charsets.UTF_8))
            } ?: throw IllegalStateException("Dosyaya yazılamadı")
            return "$relPath/$fileName"
        } else {
            val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            val dir = if (cleanSub == null) docs else File(docs, cleanSub)
            dir.mkdirs()
            val out = File(dir, fileName)
            if (append && out.exists()) {
                out.appendText(content, Charsets.UTF_8)
            } else {
                out.writeText(content, Charsets.UTF_8)
            }
            return out.absolutePath
        }
    }

    fun copyFileToDocuments(
        context: Context,
        sourceFile: File,
        destFileName: String,
        mimeType: String
    ): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val collection = MediaStore.Files.getContentUri("external")
            findExistingDocumentUri(context, destFileName)?.let {
                try {
                    resolver.delete(it, null, null)
                } catch (_: Exception) {
                }
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, destFileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS)
            }
            val uri = resolver.insert(collection, values)
                ?: throw IllegalStateException("Documents klasöründe PDF oluşturulamadı")
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
            } ?: throw IllegalStateException("PDF yazılamadı")
            return "Documents/$destFileName"
        } else {
            val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            docs.mkdirs()
            val out = File(docs, destFileName)
            sourceFile.copyTo(out, overwrite = true)
            return out.absolutePath
        }
    }

    fun savePngToPictures(context: Context, bitmap: Bitmap, fileName: String): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/EKitapOkuyucu")
            }
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Görüntü oluşturulamadı")
            resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
            } ?: throw IllegalStateException("Görüntü kaydedilemedi")
            return "Pictures/EKitapOkuyucu/$fileName"
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "EKitapOkuyucu"
            ).apply { mkdirs() }
            val out = File(dir, fileName)
            FileOutputStream(out).use { bitmap.compress(Bitmap.CompressFormat.PNG, 95, it) }
            return out.absolutePath
        }
    }

    private fun findExistingDocumentUri(
        context: Context,
        fileName: String,
        relPath: String = Environment.DIRECTORY_DOCUMENTS
    ): android.net.Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val collection = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND (${MediaStore.MediaColumns.RELATIVE_PATH} = ? OR ${MediaStore.MediaColumns.RELATIVE_PATH} = ?)"
        val args = arrayOf(fileName, "$relPath/", relPath)
        context.contentResolver.query(collection, projection, selection, args, null)?.use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                return ContentUris.withAppendedId(collection, id)
            }
        }
        return null
    }
}
