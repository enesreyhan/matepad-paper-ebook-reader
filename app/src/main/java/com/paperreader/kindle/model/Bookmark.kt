package com.paperreader.kindle.model

data class Bookmark(
    val id: Long = 0L,
    val bookId: Long,
    val chapterIndex: Int,
    val pageIndex: Int,
    val label: String,
    val createdAt: Long = System.currentTimeMillis()
)
