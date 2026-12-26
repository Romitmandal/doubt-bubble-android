package com.romit.doubtbubble.model

import java.util.Locale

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
    val trashedAt: Long? = null,
    val shortCode: String = "",
    val ocrText: String = "",
    val solutionText: String = "",
    val attachmentPaths: List<String> = emptyList()
) {
    val isEffectivelySolved: Boolean
        get() = isSolved || resolved

    val isCopy: Boolean
        get() = tags.any { it.equals(TAG_COPY, ignoreCase = true) }

    companion object {
        const val CATEGORY_NOTE = "NOTE"
        const val CATEGORY_SKIPPED_OR = "SKIPPED_OR"
        const val CATEGORY_DOUBT = "DOUBT"

        const val TAG_COPY = "copy"
        const val MAX_TAGS = 6
        const val MAX_TAG_LENGTH = 20
        const val MAX_OCR_LENGTH = 500
        val PRESET_TAGS = listOf("MCQ", "PYQ", "Hard", "Formula", "Silly Mistake", "Revise")

        private val TRAILING_TAG_REGEX = Regex("\\s*•\\s*(?:OR|DOUBT|NOTE)\\s*$", RegexOption.IGNORE_CASE)
        private val LEADING_BRACKET_PREFIX_REGEX = Regex("^\\s*(\\[[^\\]]+\\]\\s*)+")
        private val CAPTURE_LABEL_REGEX = Regex("^#\\d+\\b|\\s*•\\s*(?:OR|DOUBT)\\s*$", RegexOption.IGNORE_CASE)
        private val SHORT_CODE_REGEX = Regex("^DB-(\\d+)$", RegexOption.IGNORE_CASE)
        private val WHITESPACE_REGEX = Regex("\\s+")
        private val HORIZONTAL_WS_REGEX = Regex("[\\t ]+")
        private val MULTI_NEWLINE_REGEX = Regex("\\n{2,}")

        fun formatShortCode(number: Int): String =
            "DB-${number.coerceAtLeast(1).toString().padStart(2, '0')}"

        fun parseShortCodeNumber(code: String?): Int? {
            if (code.isNullOrBlank()) return null
            return SHORT_CODE_REGEX.find(code.trim())?.groupValues?.getOrNull(1)?.toIntOrNull()
                ?.takeIf { it > 0 }
        }

        fun cleanOcrText(raw: String): String {
            if (raw.isBlank()) return ""
            val normalizedLines = raw
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .lines()
                .map { it.replace(HORIZONTAL_WS_REGEX, " ").trim() }
                .filter { it.isNotEmpty() }
            if (normalizedLines.isEmpty()) return ""
            val joined = normalizedLines.joinToString("\n").replace(MULTI_NEWLINE_REGEX, "\n").trim()
            if (joined.length <= MAX_OCR_LENGTH) return joined
            val slice = joined.substring(0, MAX_OCR_LENGTH)
            val lastNewline = slice.lastIndexOf('\n')
            val lastSpace = slice.lastIndexOf(' ')
            val cutAt = when {
                lastNewline >= MAX_OCR_LENGTH - 80 -> lastNewline
                lastSpace >= MAX_OCR_LENGTH - 40 -> lastSpace
                else -> MAX_OCR_LENGTH
            }
            return slice.substring(0, cutAt).trimEnd()
        }

        fun hasCategorySuffix(label: String): Boolean =
            TRAILING_TAG_REGEX.containsMatchIn(label)

        fun isCaptureLikeLabel(label: String): Boolean =
            CAPTURE_LABEL_REGEX.containsMatchIn(label.trim())

        fun normalizeQuestionTitle(title: String): String {
            return title
                .replace(LEADING_BRACKET_PREFIX_REGEX, "")
                .trim()
                .lowercase(Locale.ROOT)
                .replace(WHITESPACE_REGEX, " ")
        }

        fun normalizeTag(raw: String): String {
            return raw.trim()
                .replace(WHITESPACE_REGEX, " ")
                .take(MAX_TAG_LENGTH)
        }

        fun normalizeTags(raw: Collection<String>): List<String> {
            if (raw.isEmpty()) return emptyList()
            val seen = mutableSetOf<String>()
            val result = mutableListOf<String>()
            var normalCount = 0
            for (entry in raw) {
                val clean = normalizeTag(entry)
                if (clean.isEmpty()) continue
                val key = clean.lowercase()
                if (!seen.add(key)) continue
                if (key == TAG_COPY) {
                    result.add(clean)
                } else if (normalCount < MAX_TAGS) {
                    result.add(clean)
                    normalCount++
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
