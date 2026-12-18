package com.paperreader.kindle.model

enum class BookFormat(val label: String) {
    EPUB("EPUB"),
    PDF("PDF"),
    TXT("TXT");

    companion object {
        fun fromExtension(ext: String): BookFormat? = when (ext.lowercase().trimStart('.')) {
            "epub" -> EPUB
            "pdf" -> PDF
            "txt" -> TXT
            else -> null
        }
    }
}

data class Book(
    val id: Long = 0L,
    val title: String,
    val author: String,
    val filePath: String,
    val format: BookFormat,
    val coverPath: String? = null,
    val currentChapter: Int = 0,
    val currentPage: Int = 0,
    val totalPages: Int = 0,
    val progress: Float = 0f,
    val lastReadAt: Long = 0L,
    val addedAt: Long = System.currentTimeMillis(),
    val isFinished: Boolean = false
)
