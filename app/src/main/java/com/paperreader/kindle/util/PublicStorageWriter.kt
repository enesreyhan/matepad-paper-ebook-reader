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

    fun writeTextToDocuments(
        context: Context,
        fileName: String,
        content: String,
        append: Boolean = false
    ): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val collection = MediaStore.Files.getContentUri("external")
            val existingUri = findExistingDocumentUri(context, fileName)

            val finalContent = if (append && existingUri != null) {
                val old = try {
                    resolver.openInputStream(existingUri)?.bufferedReader()?.use { it.readText() }.orEmpty()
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
                } ?: throw IllegalStateException(LocaleHelper.t(context, "Dosya güncellenemedi: $fileName", "Could not update file: $fileName", "无法更新文件：$fileName"))
                return "Documents/$fileName"
            }

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS)
            }
            val uri = resolver.insert(collection, values)
                ?: throw IllegalStateException(LocaleHelper.t(context, "Documents klasöründe dosya oluşturulamadı", "Could not create file in Documents folder", "无法在 Documents 文件夹中创建文件"))
            resolver.openOutputStream(uri)?.use { out ->
                out.write(finalContent.toByteArray(Charsets.UTF_8))
            } ?: throw IllegalStateException(LocaleHelper.t(context, "Dosyaya yazılamadı", "Could not write to file", "无法写入文件"))
            return "Documents/$fileName"
        } else {
            val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            docs.mkdirs()
            val out = File(docs, fileName)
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
                ?: throw IllegalStateException(LocaleHelper.t(context, "Documents klasöründe PDF oluşturulamadı", "Could not create PDF in Documents folder", "无法在 Documents 文件夹中创建 PDF"))
            resolver.openOutputStream(uri)?.use { out ->
                sourceFile.inputStream().use { input -> input.copyTo(out) }
            } ?: throw IllegalStateException(LocaleHelper.t(context, "PDF yazılamadı", "Could not write PDF", "无法写入 PDF"))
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
                ?: throw IllegalStateException(LocaleHelper.t(context, "Görüntü oluşturulamadı", "Could not create image", "无法创建图片"))
            resolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 95, out)
            } ?: throw IllegalStateException(LocaleHelper.t(context, "Görüntü kaydedilemedi", "Could not save image", "无法保存图片"))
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

    private fun findExistingDocumentUri(context: Context, fileName: String): android.net.Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val collection = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val args = arrayOf(fileName, "${Environment.DIRECTORY_DOCUMENTS}%")
        context.contentResolver.query(collection, projection, selection, args, null)?.use { c ->
            if (c.moveToFirst()) {
                val id = c.getLong(0)
                return ContentUris.withAppendedId(collection, id)
            }
        }
        return null
    }
}
