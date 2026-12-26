package com.romit.doubtbubble.data

import com.romit.doubtbubble.model.DoubtItem
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.UUID

/**
 * Pure-Kotlin JSON codec for [DoubtItem] records shared across disk persistence,
 * legacy JSON v2 backups, and portable ZIP v3 archives (zero Android framework dependencies).
 */
internal object DoubtJsonCodec {

    fun parseItem(
        obj: JSONObject,
        imagePathOverride: String? = null,
        useImageOverride: Boolean = false,
        attachmentPathsOverride: List<String>? = null
    ): DoubtItem {
        val sessionId = optNonBlankString(obj, "sessionId")
        val sessionStart = optPositiveLong(obj, "sessionStartMillis")
        val sessionEnd = optPositiveLong(obj, "sessionEndMillis")
        val rawImagePath = optNonBlankString(obj, "imagePath")
        val finalImagePath = if (useImageOverride) imagePathOverride else rawImagePath
        val questionLabel = optNonBlankString(obj, "questionLabel")
        val category = obj.optString("category", DoubtItem.CATEGORY_NOTE)
            .takeIf { it.isNotBlank() } ?: DoubtItem.CATEGORY_NOTE
        val legacyResolved = obj.optBoolean("resolved", false)
        val isSolved = if (obj.has("isSolved")) {
            obj.optBoolean("isSolved", legacyResolved)
        } else {
            legacyResolved
        }
        val syncedSolved = isSolved || legacyResolved
        val vaultSubjectId = optNonBlankString(obj, "vaultSubjectId")
        val vaultChapterId = optNonBlankString(obj, "vaultChapterId")
        val isVaulted = obj.optBoolean("isVaulted", false) && !vaultSubjectId.isNullOrBlank()
        val isDirectVaultNote = isVaulted && obj.optBoolean("isDirectVaultNote", false)

        val loadedTags = readStringList(obj, "tags").let { DoubtItem.normalizeTags(it) }
        val parsedAttachments = attachmentPathsOverride ?: readAttachmentPathList(obj)

        val trashed = obj.optBoolean("trashed", false)
        val trashedAt = if (trashed) optPositiveLong(obj, "trashedAt") else null
        val shortCode = if (obj.has("shortCode") && !obj.isNull("shortCode")) {
            obj.optString("shortCode", "").trim()
        } else {
            ""
        }
        val ocrText = if (obj.has("ocrText") && !obj.isNull("ocrText")) {
            DoubtItem.cleanOcrText(obj.optString("ocrText", ""))
        } else {
            ""
        }
        val solutionText = if (obj.has("solutionText") && !obj.isNull("solutionText")) {
            obj.optString("solutionText", "").trim()
        } else {
            ""
        }

        return DoubtItem(
            id = optNonBlankString(obj, "id") ?: UUID.randomUUID().toString(),
            title = if (obj.has("title") && !obj.isNull("title")) obj.optString("title", "Doubt") else "Doubt",
            content = if (obj.has("content") && !obj.isNull("content")) obj.optString("content", "") else "",
            subject = if (obj.has("subject") && !obj.isNull("subject")) obj.optString("subject", "") else "",
            dateIso = optNonBlankString(obj, "dateIso") ?: LocalDate.now().toString(),
            createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis()),
            resolved = syncedSolved,
            sessionId = sessionId,
            sessionLabel = if (obj.has("sessionLabel") && !obj.isNull("sessionLabel")) obj.optString("sessionLabel", "") else "",
            sessionStartMillis = sessionStart,
            sessionEndMillis = sessionEnd,
            imagePath = finalImagePath,
            category = category,
            questionLabel = questionLabel,
            isSolved = syncedSolved,
            vaultSubjectId = if (isVaulted) vaultSubjectId else null,
            vaultChapterId = if (isVaulted) vaultChapterId else null,
            isVaulted = isVaulted,
            isDirectVaultNote = isDirectVaultNote,
            tags = loadedTags,
            trashed = trashed,
            trashedAt = trashedAt,
            shortCode = shortCode,
            ocrText = ocrText,
            solutionText = solutionText,
            attachmentPaths = parsedAttachments
        )
    }

    fun toJsonObject(
        item: DoubtItem,
        imagePathOverride: String? = item.imagePath,
        attachmentPathsOverride: List<String> = item.attachmentPaths
    ): JSONObject {
        return JSONObject().apply {
            put("id", item.id)
            put("title", item.title)
            put("content", item.content)
            put("subject", item.subject)
            put("dateIso", item.dateIso)
            put("createdAtMillis", item.createdAtMillis)
            put("resolved", item.isEffectivelySolved)
            if (item.sessionId != null) put("sessionId", item.sessionId)
            if (item.sessionLabel.isNotBlank()) put("sessionLabel", item.sessionLabel)
            if (item.sessionStartMillis != null) put("sessionStartMillis", item.sessionStartMillis)
            if (item.sessionEndMillis != null) put("sessionEndMillis", item.sessionEndMillis)
            if (!imagePathOverride.isNullOrBlank()) put("imagePath", imagePathOverride)
            put("category", item.category)
            if (item.questionLabel != null) put("questionLabel", item.questionLabel)
            put("isSolved", item.isEffectivelySolved)
            if (item.isVaulted && !item.vaultSubjectId.isNullOrBlank()) {
                put("vaultSubjectId", item.vaultSubjectId)
                if (!item.vaultChapterId.isNullOrBlank()) {
                    put("vaultChapterId", item.vaultChapterId)
                }
                put("isVaulted", true)
                put("isDirectVaultNote", item.isDirectVaultNote)
            } else {
                put("isVaulted", false)
                put("isDirectVaultNote", false)
            }
            if (item.tags.isNotEmpty()) {
                val tagsArr = JSONArray()
                for (tag in DoubtItem.normalizeTags(item.tags)) {
                    tagsArr.put(tag)
                }
                put("tags", tagsArr)
            }
            put("trashed", item.trashed)
            if (item.trashed && item.trashedAt != null && item.trashedAt > 0L) {
                put("trashedAt", item.trashedAt)
            }
            if (item.shortCode.isNotBlank()) put("shortCode", item.shortCode)
            if (item.ocrText.isNotBlank()) put("ocrText", item.ocrText)
            if (item.solutionText.isNotBlank()) put("solutionText", item.solutionText)
            val cleanAttachments = attachmentPathsOverride.map { it.trim() }.filter { it.isNotEmpty() }
            if (cleanAttachments.isNotEmpty()) {
                val attArr = JSONArray()
                for (path in cleanAttachments) {
                    attArr.put(path)
                }
                put("attachmentPaths", attArr)
            }
        }
    }

    fun toJsonArray(items: List<DoubtItem>): JSONArray {
        val arr = JSONArray()
        for (item in items) {
            arr.put(toJsonObject(item))
        }
        return arr
    }

    fun readAttachmentPathList(obj: JSONObject): List<String> {
        val out = mutableListOf<String>()
        val directArr = obj.optJSONArray("attachmentPaths")
        if (directArr != null) {
            for (i in 0 until directArr.length()) {
                val entry = if (!directArr.isNull(i)) directArr.optString(i, "").trim() else ""
                if (entry.isNotEmpty()) out.add(entry)
            }
        }
        // Also support backup objects using an optional "attachments" array of strings or objects.
        val altArr = obj.optJSONArray("attachments")
        if (altArr != null) {
            for (i in 0 until altArr.length()) {
                if (altArr.isNull(i)) continue
                val asObj = altArr.optJSONObject(i)
                val entry = if (asObj != null) {
                    optNonBlankString(asObj, "entryPath")
                        ?: optNonBlankString(asObj, "path")
                        ?: optNonBlankString(asObj, "attachmentPath")
                        ?: ""
                } else {
                    altArr.optString(i, "").trim()
                }
                if (entry.isNotEmpty()) out.add(entry)
            }
        }
        return out.distinct()
    }

    fun optNonBlankString(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.optString(key, "").takeIf { it.isNotBlank() }
    }

    private fun optPositiveLong(obj: JSONObject, key: String): Long? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.optLong(key, 0L).takeIf { it > 0L }
    }

    private fun readStringList(obj: JSONObject, key: String): List<String> {
        val arr = obj.optJSONArray(key) ?: return emptyList()
        val result = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            if (arr.isNull(i)) continue
            val value = arr.optString(i, "")
            if (value.isNotBlank()) result.add(value)
        }
        return result
    }
}
