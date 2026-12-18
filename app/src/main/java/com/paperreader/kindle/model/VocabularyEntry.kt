package com.paperreader.kindle.model

data class VocabularyEntry(
    val id: Long = 0L,
    val word: String,
    val definition: String,
    val translation: String = "",
    val bookTitle: String = "",
    val contextSentence: String = "",
    val mastered: Boolean = false,
    val createdAt: Long = System.currentTimeMillis()
)
