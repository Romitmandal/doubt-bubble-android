package com.romit.doubtbubble.model

data class DoubtItem(
    val id: String,
    val title: String,
    val content: String,
    val subject: String = "",
    val dateIso: String,
    val createdAtMillis: Long,
    val resolved: Boolean = false,
    val sessionId: String? = null,
    val sessionLabel: String = "",
    val sessionStartMillis: Long? = null,
    val sessionEndMillis: Long? = null
)
