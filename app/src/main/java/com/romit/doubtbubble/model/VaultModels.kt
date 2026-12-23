package com.romit.doubtbubble.model

data class VaultSubject(
    val id: String,
    val name: String,
    val colorHex: String,
    val sortOrder: Int,
    val createdAtMillis: Long
)

data class VaultChapter(
    val id: String,
    val subjectId: String,
    val name: String,
    val sortOrder: Int,
    val createdAtMillis: Long,
    val parentChapterId: String? = null
)
