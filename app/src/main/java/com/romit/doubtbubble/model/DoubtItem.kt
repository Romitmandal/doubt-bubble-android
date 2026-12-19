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
    val sessionEndMillis: Long? = null,
    val imagePath: String? = null,
    val category: String = CATEGORY_NOTE,
    val questionLabel: String? = null,
    val isSolved: Boolean = false,
    val vaultSubjectId: String? = null,
    val vaultChapterId: String? = null,
    val isVaulted: Boolean = false,
    val isDirectVaultNote: Boolean = false
) {
    val isEffectivelySolved: Boolean
        get() = isSolved || resolved

    companion object {
        const val CATEGORY_NOTE = "NOTE"
        const val CATEGORY_SKIPPED_OR = "SKIPPED_OR"
        const val CATEGORY_DOUBT = "DOUBT"
    }
}