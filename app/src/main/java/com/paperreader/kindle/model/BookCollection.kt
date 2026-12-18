package com.paperreader.kindle.model

data class BookCollection(
    val id: Long = 0L,
    val name: String,
    val createdAt: Long = System.currentTimeMillis()
)
