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

    data class DayGroup(
        val dayNumber: Int,
        val dateIso: String,
        val displayDate: String,
        val doubts: List<DoubtItem>
    )

    data class AddResult(
        val item: DoubtItem,
        val wasAutoNamed: Boolean,
        val dayDoubtNumber: Int
    )

    private val storageFile = File(context.applicationContext.filesDir, "doubts.json")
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

    fun getDayGroups(): List<DayGroup> {
        synchronized(lock) {
            if (doubts.isEmpty()) return emptyList()
            val byDate = doubts.groupBy { it.dateIso }
            val sortedDatesAsc = byDate.keys.sorted()
            val dateToDayNum = sortedDatesAsc.withIndex().associate { (idx, date) -> date to (idx + 1) }

            return sortedDatesAsc.reversed().map { dateIso ->
                val dayItems = byDate[dateIso].orEmpty().sortedBy { it.createdAtMillis }
                DayGroup(
                    dayNumber = dateToDayNum[dateIso] ?: 1,
                    dateIso = dateIso,
                    displayDate = formatDisplayDate(dateIso),
                    doubts = dayItems
                )
            }
        }
    }

    fun addDoubt(rawTitle: String, content: String, subject: String): AddResult {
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
                resolved = false
            )
            doubts.add(item)
            saveToDiskLocked()
            result = AddResult(item = item, wasAutoNamed = wasAutoNamed, dayDoubtNumber = nextNum)
        }

        notifyListeners()
        return result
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

    fun toggleResolved(id: String) {
        synchronized(lock) {
            val idx = doubts.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val cur = doubts[idx]
                doubts[idx] = cur.copy(resolved = !cur.resolved)
                saveToDiskLocked()
            }
        }
        notifyListeners()
    }

    fun deleteDoubt(id: String) {
        synchronized(lock) {
            val removed = doubts.removeAll { it.id == id }
            if (removed) {
                saveToDiskLocked()
            }
        }
        notifyListeners()
    }

    fun formatDayForCopy(group: DayGroup): String {
        val sb = StringBuilder()
        sb.append("Day ${group.dayNumber} (${group.displayDate}) - ${group.doubts.size} ")
        sb.append(if (group.doubts.size == 1) "Doubt" else "Doubts")
        sb.append("\n\n")
        group.doubts.forEachIndexed { index, item ->
            sb.append("${index + 1}. ")
            if (item.subject.isNotBlank()) {
                sb.append("[${item.subject}] ")
            }
            sb.append(item.title)
            if (item.resolved) {
                sb.append(" (Resolved)")
            }
            sb.append("\n")
            if (item.content.isNotBlank()) {
                sb.append(item.content.trim())
                sb.append("\n")
            }
            if (index < group.doubts.lastIndex) {
                sb.append("\n")
            }
        }
        return sb.toString().trimEnd()
    }

    fun exportAllAsText(): String {
        val groups = getDayGroups()
        if (groups.isEmpty()) return ""
        return groups.joinToString("\n\n====================\n\n") { formatDayForCopy(it) }
    }

    fun exportAllAsJson(): String {
        synchronized(lock) {
            return buildJsonArrayLocked().toString(2)
        }
    }

    private fun computeNextNumberForDateLocked(dateIso: String): Int {
        val dayItems = doubts.filter { it.dateIso == dateIso }
        val regex = Regex("^Doubt\\s+(\\d+)$", RegexOption.IGNORE_CASE)
        val maxExplicit = dayItems.mapNotNull { item ->
            regex.find(item.title.trim())?.groupValues?.getOrNull(1)?.toIntOrNull()
        }.maxOrNull() ?: 0
        return maxOf(dayItems.size, maxExplicit) + 1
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
                    doubts.add(
                        DoubtItem(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            title = obj.optString("title", "Doubt"),
                            content = obj.optString("content", ""),
                            subject = obj.optString("subject", ""),
                            dateIso = obj.optString("dateIso", LocalDate.now().toString()),
                            createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis()),
                            resolved = obj.optBoolean("resolved", false)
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
                put("resolved", item.resolved)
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
        @Volatile
        private var instance: DoubtRepository? = null

        fun getInstance(context: Context): DoubtRepository {
            return instance ?: synchronized(this) {
                instance ?: DoubtRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
