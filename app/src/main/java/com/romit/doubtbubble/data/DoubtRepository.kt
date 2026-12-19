package com.romit.doubtbubble.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.romit.doubtbubble.model.DoubtItem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class DoubtRepository private constructor(context: Context) {

    enum class DoubtFilter {
        ALL,
        SKIPPED_OR,
        DOUBTS,
        SOLVED
    }

    data class SessionGroup(
        val sectionKey: String,
        val dateIso: String,
        val isGeneral: Boolean,
        val sessionId: String?,
        val title: String,
        val sortTimestamp: Long,
        val doubts: List<DoubtItem>
    )

    data class DayGroup(
        val dayNumber: Int,
        val dateIso: String,
        val displayDate: String,
        val totalDoubtCount: Int,
        val resolvedCount: Int,
        val sessions: List<SessionGroup>
    )

    data class AddResult(
        val item: DoubtItem,
        val wasAutoNamed: Boolean,
        val dayDoubtNumber: Int
    )

    private val appContext = context.applicationContext
    private val storageFile = File(appContext.filesDir, "doubts.json")
    private val capturesDir = File(appContext.filesDir, CAPTURES_DIR_NAME)
    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val doubts = mutableListOf<DoubtItem>()

    init {
        loadFromDisk()
    }

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    fun peekNextDoubtNumberForToday(): Int {
        val today = LocalDate.now().toString()
        synchronized(lock) {
            return computeNextNumberForDateLocked(today)
        }
    }

    fun peekNextCaptureNumberForToday(): Int {
        val today = LocalDate.now().toString()
        synchronized(lock) {
            return computeNextCaptureNumberForDateLocked(today)
        }
    }

    fun getDayGroups(filter: DoubtFilter = DoubtFilter.ALL): List<DayGroup> {
        synchronized(lock) {
            val filtered = when (filter) {
                DoubtFilter.ALL -> doubts
                DoubtFilter.SKIPPED_OR -> doubts.filter { it.category == DoubtItem.CATEGORY_SKIPPED_OR }
                DoubtFilter.DOUBTS -> doubts.filter {
                    it.category == DoubtItem.CATEGORY_DOUBT || it.category == DoubtItem.CATEGORY_NOTE
                }
                DoubtFilter.SOLVED -> doubts.filter { it.isEffectivelySolved }
            }
            if (filtered.isEmpty()) return emptyList()

            val allDatesAsc = doubts.map { it.dateIso }.distinct().sorted()
            val dateToDayNum = allDatesAsc.withIndex().associate { (idx, date) -> date to (idx + 1) }

            val byDate = filtered.groupBy { it.dateIso }
            val filteredDatesAsc = byDate.keys.sorted()

            return filteredDatesAsc.reversed().map { dateIso ->
                val dayItems = byDate[dateIso].orEmpty().sortedBy { it.createdAtMillis }
                val bySession = dayItems.groupBy { it.sessionId?.takeIf { sid -> sid.isNotBlank() } }

                val sessions = bySession.entries.map { (sid, items) ->
                    val firstTimed = items.firstOrNull {
                        it.sessionStartMillis != null && it.sessionEndMillis != null
                    }
                    val title = if (sid == null || firstTimed == null) {
                        "General / No Time Set"
                    } else {
                        val range = SessionPrefs.formatTimeRange(
                            firstTimed.sessionStartMillis!!,
                            firstTimed.sessionEndMillis!!
                        )
                        val label = items.firstOrNull { it.sessionLabel.isNotBlank() }?.sessionLabel.orEmpty()
                        if (label.isNotBlank()) "$range • $label" else range
                    }
                    val sectionKey = if (sid == null) "$dateIso::GENERAL" else "$dateIso::$sid"
                    val sortTs = firstTimed?.sessionStartMillis
                        ?: items.maxOfOrNull { it.createdAtMillis }
                        ?: 0L

                    SessionGroup(
                        sectionKey = sectionKey,
                        dateIso = dateIso,
                        isGeneral = (sid == null || firstTimed == null),
                        sessionId = sid,
                        title = title,
                        sortTimestamp = sortTs,
                        doubts = items.sortedBy { it.createdAtMillis }
                    )
                }.sortedWith(
                    compareBy<SessionGroup> { it.isGeneral }
                        .thenByDescending { it.sortTimestamp }
                )

                DayGroup(
                    dayNumber = dateToDayNum[dateIso] ?: 1,
                    dateIso = dateIso,
                    displayDate = formatDisplayDate(dateIso),
                    totalDoubtCount = dayItems.size,
                    resolvedCount = dayItems.count { it.isEffectivelySolved },
                    sessions = sessions
                )
            }
        }
    }

    fun addDoubt(
        rawTitle: String,
        content: String,
        subject: String = "",
        session: SessionPrefs.ActiveSession? = null,
        category: String = DoubtItem.CATEGORY_NOTE
    ): AddResult {
        val today = LocalDate.now().toString()
        val trimmedTitle = rawTitle.trim()
        val trimmedContent = content.trim()
        val result: AddResult

        synchronized(lock) {
            val nextNum = computeNextNumberForDateLocked(today)
            val wasAutoNamed = trimmedTitle.isEmpty()
            val finalTitle = if (wasAutoNamed) "Doubt $nextNum" else trimmedTitle
            val item = DoubtItem(
                id = UUID.randomUUID().toString(),
                title = finalTitle,
                content = trimmedContent,
                subject = subject.trim(),
                dateIso = today,
                createdAtMillis = System.currentTimeMillis(),
                resolved = false,
                sessionId = session?.id,
                sessionLabel = session?.label.orEmpty(),
                sessionStartMillis = session?.startMillis,
                sessionEndMillis = session?.endMillis,
                imagePath = null,
                category = category,
                questionLabel = null,
                isSolved = false
            )
            doubts.add(item)
            saveToDiskLocked()
            result = AddResult(item = item, wasAutoNamed = wasAutoNamed, dayDoubtNumber = nextNum)
        }

        notifyListeners()
        return result
    }

    fun addScreenshotDoubt(
        imagePath: String,
        category: String,
        session: SessionPrefs.ActiveSession? = null,
        sessionNamePrefix: String = ""
    ): AddResult {
        val today = LocalDate.now().toString()
        val tagShort = if (category == DoubtItem.CATEGORY_SKIPPED_OR) "OR" else "DOUBT"
        val cleanPrefix = sessionNamePrefix.trim().ifBlank { session?.label.orEmpty().trim() }
        val result: AddResult

        synchronized(lock) {
            val nextNum = computeNextCaptureNumberForDateLocked(today)
            val padded = nextNum.toString().padStart(2, '0')
            val label = if (cleanPrefix.isNotBlank()) {
                "$cleanPrefix • #$padded • $tagShort"
            } else {
                "#$padded • $tagShort"
            }
            val item = DoubtItem(
                id = UUID.randomUUID().toString(),
                title = label,
                content = "",
                subject = "",
                dateIso = today,
                createdAtMillis = System.currentTimeMillis(),
                resolved = false,
                sessionId = session?.id,
                sessionLabel = cleanPrefix.ifBlank { session?.label.orEmpty() },
                sessionStartMillis = session?.startMillis,
                sessionEndMillis = session?.endMillis,
                imagePath = imagePath,
                category = category,
                questionLabel = label,
                isSolved = false
            )
            doubts.add(item)
            saveToDiskLocked()
            result = AddResult(item = item, wasAutoNamed = true, dayDoubtNumber = nextNum)
        }

        notifyListeners()
        return result
    }

    fun updateQuestionLabel(id: String, newLabel: String) {
        val clean = newLabel.trim()
        if (clean.isEmpty()) return
        synchronized(lock) {
            val idx = doubts.indexOfFirst { it.id == id }
            if (idx >= 0) {
                doubts[idx] = doubts[idx].copy(
                    title = clean,
                    questionLabel = clean
                )
                saveToDiskLocked()
            }
        }
        notifyListeners()
    }

    fun updateDoubt(updated: DoubtItem) {
        synchronized(lock) {
            val idx = doubts.indexOfFirst { it.id == updated.id }
            if (idx >= 0) {
                doubts[idx] = updated
                saveToDiskLocked()
            }
        }
        notifyListeners()
    }

    fun setSolved(id: String, solved: Boolean) {
        var changed = false
        synchronized(lock) {
            val idx = doubts.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val cur = doubts[idx]
                if (cur.resolved != solved || cur.isSolved != solved) {
                    doubts[idx] = cur.copy(resolved = solved, isSolved = solved)
                    saveToDiskLocked()
                    changed = true
                }
            }
        }
        if (changed) {
            notifyListeners()
        }
    }

    fun toggleResolved(id: String) {
        synchronized(lock) {
            val idx = doubts.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val cur = doubts[idx]
                val next = !cur.isEffectivelySolved
                doubts[idx] = cur.copy(resolved = next, isSolved = next)
                saveToDiskLocked()
            }
        }
        notifyListeners()
    }

    fun deleteDoubt(id: String) {
        val pathsToDelete = mutableListOf<String>()
        var changed = false
        synchronized(lock) {
            val iterator = doubts.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item.id == id) {
                    item.imagePath?.let { pathsToDelete.add(it) }
                    iterator.remove()
                    changed = true
                }
            }
            if (changed) {
                saveToDiskLocked()
            }
        }
        if (pathsToDelete.isNotEmpty()) {
            deleteCaptureFiles(pathsToDelete)
        }
        if (changed) {
            notifyListeners()
        }
    }

    fun deleteSessionDoubts(dateIso: String, sessionId: String?): Int {
        var count = 0
        val pathsToDelete = mutableListOf<String>()
        synchronized(lock) {
            val iterator = doubts.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                val itemSid = item.sessionId?.takeIf { it.isNotBlank() }
                if (item.dateIso == dateIso && itemSid == sessionId) {
                    item.imagePath?.let { pathsToDelete.add(it) }
                    iterator.remove()
                    count++
                }
            }
            if (count > 0) {
                saveToDiskLocked()
            }
        }
        if (pathsToDelete.isNotEmpty()) {
            deleteCaptureFiles(pathsToDelete)
        }
        if (count > 0) {
            notifyListeners()
        }
        return count
    }

    fun purgeOldDoubts(olderThanDays: Int): Int {
        if (olderThanDays <= 0) return 0
        val cutoffDate = LocalDate.now().minusDays(olderThanDays.toLong())
        var count = 0
        val pathsToDelete = mutableListOf<String>()
        synchronized(lock) {
            val iterator = doubts.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                val isExpired = try {
                    LocalDate.parse(item.dateIso).isBefore(cutoffDate)
                } catch (_: Exception) {
                    false
                }
                if (isExpired) {
                    item.imagePath?.let { pathsToDelete.add(it) }
                    iterator.remove()
                    count++
                }
            }
            if (count > 0) {
                saveToDiskLocked()
            }
        }
        if (pathsToDelete.isNotEmpty()) {
            deleteCaptureFiles(pathsToDelete)
        }
        if (count > 0) {
            notifyListeners()
        }
        return count
    }

    /**
     * Copies only the saved doubts inside a session cleanly as plain text (no extra headers).
     */
    fun formatSessionForCopy(session: SessionGroup): String {
        return formatDoubtListPlain(session.doubts)
    }

    fun exportAllAsText(): String {
        val groups = getDayGroups(DoubtFilter.ALL)
        if (groups.isEmpty()) return ""
        return groups.joinToString("\n\n====================\n\n") { day ->
            val allDayDoubts = day.sessions.flatMap { it.doubts }
            "Day ${day.dayNumber} (${day.displayDate})\n\n${formatDoubtListPlain(allDayDoubts)}"
        }
    }

    fun exportAllAsJson(): String {
        synchronized(lock) {
            return buildJsonArrayLocked().toString(2)
        }
    }

    private fun deleteCaptureFiles(paths: List<String>) {
        val dirCanonical = try {
            capturesDir.canonicalPath
        } catch (_: Exception) {
            capturesDir.absolutePath
        }
        for (path in paths) {
            try {
                val file = File(path)
                val fileCanonical = file.canonicalPath
                if (fileCanonical.startsWith(dirCanonical) && file.exists()) {
                    file.delete()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun formatDoubtListPlain(items: List<DoubtItem>): String {
        val sb = StringBuilder()
        items.forEachIndexed { index, item ->
            sb.append("${index + 1}. ")
            if (item.subject.isNotBlank()) {
                sb.append("[${item.subject}] ")
            }
            sb.append(item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title)
            if (item.isEffectivelySolved) {
                sb.append(" (Solved)")
            }
            sb.append("\n")
            if (item.content.isNotBlank()) {
                sb.append(item.content.trim())
                sb.append("\n")
            }
            if (index < items.lastIndex) {
                sb.append("\n")
            }
        }
        return sb.toString().trimEnd()
    }

    private fun computeNextNumberForDateLocked(dateIso: String): Int {
        val dayItems = doubts.filter { it.dateIso == dateIso }
        val regex = Regex("^Doubt\\s+(\\d+)$", RegexOption.IGNORE_CASE)
        val maxExplicit = dayItems.mapNotNull { item ->
            regex.find(item.title.trim())?.groupValues?.getOrNull(1)?.toIntOrNull()
        }.maxOrNull() ?: 0
        return maxOf(dayItems.size, maxExplicit) + 1
    }

    private fun computeNextCaptureNumberForDateLocked(dateIso: String): Int {
        val dayCaptures = doubts.filter {
            it.dateIso == dateIso && !it.imagePath.isNullOrBlank()
        }
        val regex = Regex("#(\\d+)")
        val maxExplicit = dayCaptures.mapNotNull { item ->
            val src = item.questionLabel ?: item.title
            regex.find(src)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }.maxOrNull() ?: 0
        return maxOf(dayCaptures.size, maxExplicit) + 1
    }

    private fun loadFromDisk() {
        synchronized(lock) {
            doubts.clear()
            if (!storageFile.exists()) return
            try {
                val raw = storageFile.readText()
                if (raw.isBlank()) return
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val sessionId = if (obj.has("sessionId") && !obj.isNull("sessionId")) {
                        obj.optString("sessionId").takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                    val sessionStart = if (obj.has("sessionStartMillis") && !obj.isNull("sessionStartMillis")) {
                        obj.optLong("sessionStartMillis").takeIf { it > 0L }
                    } else {
                        null
                    }
                    val sessionEnd = if (obj.has("sessionEndMillis") && !obj.isNull("sessionEndMillis")) {
                        obj.optLong("sessionEndMillis").takeIf { it > 0L }
                    } else {
                        null
                    }
                    val imagePath = if (obj.has("imagePath") && !obj.isNull("imagePath")) {
                        obj.optString("imagePath").takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                    val questionLabel = if (obj.has("questionLabel") && !obj.isNull("questionLabel")) {
                        obj.optString("questionLabel").takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                    val category = obj.optString("category", DoubtItem.CATEGORY_NOTE)
                        .takeIf { it.isNotBlank() } ?: DoubtItem.CATEGORY_NOTE
                    val legacyResolved = obj.optBoolean("resolved", false)
                    val isSolved = if (obj.has("isSolved")) {
                        obj.optBoolean("isSolved", legacyResolved)
                    } else {
                        legacyResolved
                    }
                    val syncedSolved = isSolved || legacyResolved

                    doubts.add(
                        DoubtItem(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            title = obj.optString("title", "Doubt"),
                            content = obj.optString("content", ""),
                            subject = obj.optString("subject", ""),
                            dateIso = obj.optString("dateIso", LocalDate.now().toString()),
                            createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis()),
                            resolved = syncedSolved,
                            sessionId = sessionId,
                            sessionLabel = obj.optString("sessionLabel", ""),
                            sessionStartMillis = sessionStart,
                            sessionEndMillis = sessionEnd,
                            imagePath = imagePath,
                            category = category,
                            questionLabel = questionLabel,
                            isSolved = syncedSolved
                        )
                    )
                }
            } catch (_: Exception) {
                // Keep empty list if storage is corrupted
            }
        }
    }

    private fun buildJsonArrayLocked(): JSONArray {
        val arr = JSONArray()
        for (item in doubts) {
            val obj = JSONObject().apply {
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
                if (item.imagePath != null) put("imagePath", item.imagePath)
                put("category", item.category)
                if (item.questionLabel != null) put("questionLabel", item.questionLabel)
                put("isSolved", item.isEffectivelySolved)
            }
            arr.put(obj)
        }
        return arr
    }

    private fun saveToDiskLocked() {
        val arr = buildJsonArrayLocked()
        val parent = storageFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmpFile = File(parent, "doubts.json.tmp")
        tmpFile.writeText(arr.toString())
        if (!tmpFile.renameTo(storageFile)) {
            storageFile.writeText(arr.toString())
            tmpFile.delete()
        }
    }

    private fun notifyListeners() {
        mainHandler.post {
            for (listener in listeners) {
                listener()
            }
        }
    }

    private fun formatDisplayDate(dateIso: String): String {
        return try {
            val date = LocalDate.parse(dateIso)
            date.format(DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.getDefault()))
        } catch (_: Exception) {
            dateIso
        }
    }

    companion object {
        const val CAPTURES_DIR_NAME = "doubt_captures"

        @Volatile
        private var instance: DoubtRepository? = null

        fun getInstance(context: Context): DoubtRepository {
            return instance ?: synchronized(this) {
                instance ?: DoubtRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
