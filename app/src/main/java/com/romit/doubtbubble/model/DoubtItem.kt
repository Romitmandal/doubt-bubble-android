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
    val isDirectVaultNote: Boolean = false,
    val tags: List<String> = emptyList(),
    val trashed: Boolean = false,
    val trashedAt: Long? = null
) {
    val isEffectivelySolved: Boolean
        get() = isSolved || resolved

    companion object {
        const val CATEGORY_NOTE = "NOTE"
        const val CATEGORY_SKIPPED_OR = "SKIPPED_OR"
        const val CATEGORY_DOUBT = "DOUBT"

        const val MAX_TAGS = 6
        const val MAX_TAG_LENGTH = 20
        val PRESET_TAGS = listOf("MCQ", "PYQ", "Hard", "Formula", "Silly Mistake", "Revise")

        private val TRAILING_TAG_REGEX = Regex("\\s*•\\s*(?:OR|DOUBT|NOTE)\\s*$", RegexOption.IGNORE_CASE)
        private val CAPTURE_LABEL_REGEX = Regex("^#\\d+\\b|\\s*•\\s*(?:OR|DOUBT)\\s*$", RegexOption.IGNORE_CASE)
        private val WHITESPACE_REGEX = Regex("\\s+")

        fun hasCategorySuffix(label: String): Boolean =
            TRAILING_TAG_REGEX.containsMatchIn(label)

        fun isCaptureLikeLabel(label: String): Boolean =
            CAPTURE_LABEL_REGEX.containsMatchIn(label.trim())

        fun normalizeTag(raw: String): String {
            return raw.trim()
                .replace(WHITESPACE_REGEX, " ")
                .take(MAX_TAG_LENGTH)
        }

        fun normalizeTags(raw: Collection<String>): List<String> {
            if (raw.isEmpty()) return emptyList()
            val seen = mutableSetOf<String>()
            val result = mutableListOf<String>()
            for (entry in raw) {
                val clean = normalizeTag(entry)
                if (clean.isEmpty()) continue
                val key = clean.lowercase()
                if (seen.add(key)) {
                    result.add(clean)
                    if (result.size >= MAX_TAGS) break
                }
            }
            return result
        }

        /**
         * Keeps a trailing "• OR" / "• DOUBT" suffix synchronized when category changes.
         * When [forceAppendForCapture] is true (e.g., screenshot/questionLabel items or labels
         * that previously carried a suffix), switching OR -> NOTE -> DOUBT cleanly re-attaches
         * the suffix instead of irreversibly stripping it.
         */
        fun syncCategorySuffix(
            label: String,
            category: String,
            forceAppendForCapture: Boolean = false
        ): String {
            val hadSuffix = TRAILING_TAG_REGEX.containsMatchIn(label)
            if (!hadSuffix && !forceAppendForCapture) return label
            val base = label.replace(TRAILING_TAG_REGEX, "").trim()
            if (base.isEmpty()) return label
            return when (category) {
                CATEGORY_SKIPPED_OR -> "$base • OR"
                CATEGORY_DOUBT -> "$base • DOUBT"
                else -> base
            }
        }
    }
}
