package com.romit.doubtbubble.model

data class DoubtItem(
    val id: String,
    val title: String,
    val content: String,
    val subject: String,
    val dateIso: String,
    val createdAtMillis: Long,
    val resolved: Boolean = false
)
