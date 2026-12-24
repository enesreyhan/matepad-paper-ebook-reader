package com.paperreader.kindle.parser

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream

data class CustomFontItem(
    val name: String,
    val file: File
)

object CustomFontManager {

    fun listAvailableFonts(context: Context): List<CustomFontItem> {
        val dirs = listOfNotNull(
            File(context.filesDir, "fonts").apply { mkdirs() },
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "fonts"),
            File(Environment.getExternalStorageDirectory(), "fonts")
        )
        val seen = mutableSetOf<String>()
        val result = mutableListOf<CustomFontItem>()
        for (dir in dirs) {
            if (!dir.exists() || !dir.isDirectory) continue
            dir.listFiles()?.forEach { f ->
                val ext = f.extension.lowercase()
                if (f.isFile && (ext == "ttf" || ext == "otf")) {
                    val cleanName = f.nameWithoutExtension
                    if (seen.add(cleanName.lowercase())) {
                        result.add(CustomFontItem(cleanName, f))
                    }
                }
            }
        }
        return result.sortedBy { it.name.lowercase() }
    }

    fun importFontFromUri(context: Context, uri: Uri): CustomFontItem? {
        var fileName = "CustomFont.ttf"
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) {
                fileName = c.getString(idx)
            }
        }
        val safeName = com.paperreader.kindle.drive.DriveApiClient.sanitizeFileName(fileName, "CustomFont.ttf")
        val ext = safeName.substringAfterLast('.', "").lowercase()
        if (ext != "ttf" && ext != "otf") return null

        val fontsDir = File(context.filesDir, "fonts").apply { mkdirs() }
        val dest = File(fontsDir, safeName)
        if (!dest.canonicalPath.startsWith(fontsDir.canonicalPath + File.separator)) return null
        context.contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { output -> input.copyTo(output) }
        } ?: return null

        return CustomFontItem(dest.nameWithoutExtension, dest)
    }
}
