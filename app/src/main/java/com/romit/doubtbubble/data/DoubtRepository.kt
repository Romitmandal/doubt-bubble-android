package com.romit.doubtbubble.data

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.romit.doubtbubble.model.DoubtItem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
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

    enum class ChapterSortOrder(val key: String, val label: String) {
        NEWEST("newest", "Newest first"),
        OLDEST("oldest", "Oldest first"),
        UNSOLVED_FIRST("unsolved", "Unsolved first");

        companion object {
            fun fromKey(key: String?): ChapterSortOrder =
                entries.firstOrNull { it.key == key } ?: NEWEST
        }
    }

    data class BackupImportResult(
        val importedDoubts: Int,
        val importedSubjects: Int,
        val importedChapters: Int,
        val skippedDuplicates: Int,
        val missingImagesCount: Int = 0
    )

    data class StorageStats(
        val screenshotCount: Int,
        val totalBytes: Long,
        val orphanFileCount: Int,
        val orphanBytes: Long
    )

    data class SessionGroup(
        val sectionKey: String,
        val dateIso: String,
        val isGeneral: Boolean,
        val sessionId: String?,
        val title: String,
        val sortTimestamp: Long,
        val doubts: List<DoubtItem>,
        val isQuickFallback: Boolean = false,
        val isCustom: Boolean = false,
        val rawLabel: String = "",
        val startMillis: Long? = null,
        val endMillis: Long? = null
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
        val dayDoubtNumber: Int,
        val persisted: Boolean = true
    )

    data class MetaUpdateResult(
        val updatedCount: Int,
        val cappedCount: Int
    )

    data class VaultSnapshot(
        val vaultSubjectId: String?,
        val vaultChapterId: String?,
        val isVaulted: Boolean,
        val isDirectVaultNote: Boolean
    )

    data class SessionSnapshot(
        val id: String,
        val dateIso: String,
        val sessionId: String?,
        val sessionLabel: String,
        val sessionStartMillis: Long?,
        val sessionEndMillis: Long?,
        val isDirectVaultNote: Boolean
    )

    private val appContext = context.applicationContext
    private val storageFile = File(appContext.filesDir, "doubts.json")
    private val capturesDir = File(appContext.filesDir, CAPTURES_DIR_NAME)
    private val refPrefs = appContext.getSharedPreferences(REF_PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = RepoLock.LOCK
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val doubts = mutableListOf<DoubtItem>()

    @Volatile
    var lastLoadError: String? = null
        private set

    @Volatile
    var lastLoadWarning: String? = null
        private set

    @Volatile
    var lastWriteError: String? = null
        private set

    @Volatile
    private var loadFailedOnExistingData = false

    val isReadOnly: Boolean
        get() = loadFailedOnExistingData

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
        val group = SessionPrefs.getInstance(appContext).resolveCaptureGroup()
        return peekNextDoubtNumberForSession(group.sessionId)
    }

    fun peekNextCaptureNumberForToday(): Int {
        val group = SessionPrefs.getInstance(appContext).resolveCaptureGroup()
        return peekNextCaptureNumberForSession(group.sessionId)
    }

    fun peekNextDoubtNumberForSession(sessionId: String?, dateIso: String = LocalDate.now().toString()): Int {
        val cleanSid = sessionId?.takeIf { it.isNotBlank() }
        synchronized(lock) {
            return computeNextNumberForSessionLocked(dateIso, cleanSid)
        }
    }

    fun peekNextCaptureNumberForSession(sessionId: String?, dateIso: String = LocalDate.now().toString()): Int {
        val cleanSid = sessionId?.takeIf { it.isNotBlank() }
        synchronized(lock) {
            return computeNextCaptureNumberForSessionLocked(dateIso, cleanSid)
        }
    }

    fun capturesDir(): File {
        if (!capturesDir.exists()) {
            capturesDir.mkdirs()
        }
        return capturesDir
    }

    fun getDayGroups(
        filter: DoubtFilter = DoubtFilter.ALL,
        extraPredicate: ((DoubtItem) -> Boolean)? = null
    ): List<DayGroup> {
        synchronized(lock) {
            val activeDoubts = doubts.filterNot { it.trashed }
            val baseFiltered = when (filter) {
                DoubtFilter.ALL -> activeDoubts
                DoubtFilter.SKIPPED_OR -> activeDoubts.filter { it.category == DoubtItem.CATEGORY_SKIPPED_OR }
                DoubtFilter.DOUBTS -> activeDoubts.filter {
                    it.category == DoubtItem.CATEGORY_DOUBT || it.category == DoubtItem.CATEGORY_NOTE
                }
                DoubtFilter.SOLVED -> activeDoubts.filter { it.isEffectivelySolved }
            }
            val filtered = (if (extraPredicate != null) {
                baseFiltered.filter(extraPredicate)
            } else {
                baseFiltered
            }).filterNot { it.isDirectVaultNote && it.isVaulted }
            if (filtered.isEmpty()) return emptyList()

            val visibleDoubts = activeDoubts.filterNot { it.isDirectVaultNote && it.isVaulted }
            val allDatesAsc = visibleDoubts.map { effectiveDateIso(it) }.distinct().sorted()
            val dateToDayNum = allDatesAsc.withIndex().associate { (idx, date) -> date to (idx + 1) }

            val byDate = filtered.groupBy { effectiveDateIso(it) }
            val filteredDatesAsc = byDate.keys.sorted()

            return filteredDatesAsc.reversed().map { dateIso ->
                val dayItems = byDate[dateIso].orEmpty().sortedBy { it.createdAtMillis }
                // Legacy items with a sessionId but no timed window stay in General per migration contract.
                // Quick Captures and renamed Custom sections keep their own synthetic IDs with no timed window.
                val bySession = dayItems.groupBy { item ->
                    val sid = item.sessionId?.takeIf { it.isNotBlank() }
                    if (sid == null || isSyntheticSectionId(sid)) {
                        sid
                    } else {
                        val start = item.sessionStartMillis
                        val end = item.sessionEndMillis
                        if (start != null && end != null && start > 0L && end > 0L) sid else null
                    }
                }

                val sessions = bySession.entries.map { (sid, items) ->
                    val firstTimed = items.firstOrNull {
                        val start = it.sessionStartMillis
                        val end = it.sessionEndMillis
                        start != null && end != null && start > 0L && end > 0L
                    }
                    val isQuick = sid != null && sid.startsWith(SessionPrefs.QUICK_SECTION_ID_PREFIX)
                    val isCustom = sid != null && sid.startsWith(SessionPrefs.CUSTOM_SECTION_ID_PREFIX)
                    val isGeneral = sid == null || (!isQuick && !isCustom && firstTimed == null)
                    val label = items.firstOrNull { it.sessionLabel.isNotBlank() }?.sessionLabel.orEmpty()
                    val title = when {
                        isGeneral -> "General / No Time Set"
                        isQuick -> label.ifBlank { "Quick Captures" }
                        isCustom -> label.ifBlank { "Custom Section" }
                        firstTimed != null -> {
                            val range = SessionPrefs.formatTimeRange(
                                firstTimed.sessionStartMillis ?: 0L,
                                firstTimed.sessionEndMillis ?: 0L
                            )
                            if (label.isNotBlank()) "$range • $label" else range
                        }
                        label.isNotBlank() -> label
                        else -> "Session"
                    }
                    val sectionKey = if (isGeneral) "$dateIso::GENERAL" else "$dateIso::$sid"
                    val sortTs = if (isGeneral || isQuick || isCustom || firstTimed == null) {
                        items.maxOfOrNull { it.createdAtMillis } ?: 0L
                    } else {
                        firstTimed.sessionStartMillis ?: 0L
                    }

                    SessionGroup(
                        sectionKey = sectionKey,
                        dateIso = dateIso,
                        isGeneral = isGeneral,
                        sessionId = if (isGeneral) null else sid,
                        title = title,
                        sortTimestamp = sortTs,
                        doubts = items.sortedBy { it.createdAtMillis },
                        isQuickFallback = isQuick,
                        isCustom = isCustom,
                        rawLabel = if (isGeneral) "" else label,
                        startMillis = if (isQuick || isCustom || isGeneral) null else firstTimed?.sessionStartMillis,
                        endMillis = if (isQuick || isCustom || isGeneral) null else firstTimed?.sessionEndMillis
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
        category: String = DoubtItem.CATEGORY_NOTE,
        captureGroup: SessionPrefs.CaptureGroup? = null
    ): AddResult {
        val today = LocalDate.now().toString()
        val trimmedTitle = rawTitle.trim()
        val trimmedContent = content.trim()
        val result: AddResult
        val resolvedGroup = captureGroup ?: if (session != null) {
            SessionPrefs.CaptureGroup(
                sessionId = session.id,
                sessionLabel = session.label.trim(),
                startMillis = session.startMillis,
                endMillis = session.endMillis,
                isQuickFallback = false,
                itemPrefix = session.label.trim()
            )
        } else {
            SessionPrefs.getInstance(appContext).resolveCaptureGroup()
        }

        val resolvedSid = resolvedGroup.sessionId?.takeIf { it.isNotBlank() }
        synchronized(lock) {
            val nextNum = computeNextNumberForSessionLocked(today, resolvedSid)
            val wasAutoNamed = trimmedTitle.isEmpty()
            val finalTitle = if (wasAutoNamed) "Doubt $nextNum" else trimmedTitle
            val (nextCodeCounter, shortCode) = peekShortCodeCandidateLocked()
            val item = DoubtItem(
                id = UUID.randomUUID().toString(),
                title = finalTitle,
                content = trimmedContent,
                subject = subject.trim(),
                dateIso = today,
                createdAtMillis = System.currentTimeMillis(),
                resolved = false,
                sessionId = resolvedSid,
                sessionLabel = resolvedGroup.sessionLabel.trim(),
                sessionStartMillis = resolvedGroup.startMillis?.takeIf { it > 0L },
                sessionEndMillis = resolvedGroup.endMillis?.takeIf { it > 0L },
                imagePath = null,
                category = category,
                questionLabel = null,
                isSolved = false,
                shortCode = shortCode
            )
            if (loadFailedOnExistingData) {
                lastWriteError = lastLoadError ?: "Storage is read-only"
                return AddResult(item = item, wasAutoNamed = wasAutoNamed, dayDoubtNumber = nextNum, persisted = false)
            }
            val prevSize = doubts.size
            doubts.add(item)
            if (!saveToDiskLocked()) {
                doubts.subList(prevSize, doubts.size).clear()
                return AddResult(item = item, wasAutoNamed = wasAutoNamed, dayDoubtNumber = nextNum, persisted = false)
            }
            commitShortCodeCounterLocked(nextCodeCounter)
            result = AddResult(item = item, wasAutoNamed = wasAutoNamed, dayDoubtNumber = nextNum, persisted = true)
        }
        SessionPrefs.getInstance(appContext).recordActiveSessionDoubtNumber(resolvedSid, result.dayDoubtNumber)

        notifyListeners()
        return result
    }

    fun addScreenshotDoubt(
        imagePath: String,
        category: String,
        session: SessionPrefs.ActiveSession? = null,
        sessionNamePrefix: String = "",
        captureGroup: SessionPrefs.CaptureGroup? = null
    ): AddResult {
        val today = LocalDate.now().toString()
        val tagShort = if (category == DoubtItem.CATEGORY_SKIPPED_OR) "OR" else "DOUBT"
        val cleanPrefix = if (captureGroup != null) {
            sessionNamePrefix.trim()
        } else {
            session?.label?.trim().orEmpty().ifBlank { sessionNamePrefix.trim() }
        }
        val result: AddResult
        val resolvedGroup = captureGroup ?: if (session != null) {
            val activeLabel = session.label.trim()
            SessionPrefs.CaptureGroup(
                sessionId = session.id,
                sessionLabel = activeLabel.ifBlank { cleanPrefix },
                startMillis = session.startMillis,
                endMillis = session.endMillis,
                isQuickFallback = false,
                itemPrefix = cleanPrefix
            )
        } else {
            SessionPrefs.getInstance(appContext).resolveCaptureGroup()
        }

        val resolvedSid = resolvedGroup.sessionId?.takeIf { it.isNotBlank() }
        synchronized(lock) {
            val nextNum = computeNextCaptureNumberForSessionLocked(today, resolvedSid)
            val padded = nextNum.toString().padStart(2, '0')
            val label = if (cleanPrefix.isNotBlank()) {
                "$cleanPrefix • #$padded • $tagShort"
            } else {
                "#$padded • $tagShort"
            }
            val (nextCodeCounter, shortCode) = peekShortCodeCandidateLocked()
            val item = DoubtItem(
                id = UUID.randomUUID().toString(),
                title = label,
                content = "",
                subject = "",
                dateIso = today,
                createdAtMillis = System.currentTimeMillis(),
                resolved = false,
                sessionId = resolvedSid,
                sessionLabel = resolvedGroup.sessionLabel.trim(),
                sessionStartMillis = resolvedGroup.startMillis?.takeIf { it > 0L },
                sessionEndMillis = resolvedGroup.endMillis?.takeIf { it > 0L },
                imagePath = imagePath,
                category = category,
                questionLabel = label,
                isSolved = false,
                shortCode = shortCode
            )
            if (loadFailedOnExistingData) {
                lastWriteError = lastLoadError ?: "Storage is read-only"
                return AddResult(item = item, wasAutoNamed = true, dayDoubtNumber = nextNum, persisted = false)
            }
            val prevSize = doubts.size
            doubts.add(item)
            if (!saveToDiskLocked()) {
                doubts.subList(prevSize, doubts.size).clear()
                return AddResult(item = item, wasAutoNamed = true, dayDoubtNumber = nextNum, persisted = false)
            }
            commitShortCodeCounterLocked(nextCodeCounter)
            result = AddResult(item = item, wasAutoNamed = true, dayDoubtNumber = nextNum, persisted = true)
        }
        SessionPrefs.getInstance(appContext).recordActiveSessionDoubtNumber(resolvedSid, result.dayDoubtNumber)

        notifyListeners()
        return result
    }

    fun updateScreenshotDoubtNote(id: String, note: String): Boolean {
        var changed = false
        val trimmed = note.trim()
        synchronized(lock) {
            if (loadFailedOnExistingData) return false
            val idx = doubts.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val current = doubts[idx]
                if (current.content != trimmed) {
                    doubts[idx] = current.copy(content = trimmed)
                    if (saveToDiskLocked()) changed = true else doubts[idx] = current
                }
            }
        }
        if (changed) {
            notifyListeners()
        }
        return changed
    }

    fun updateSolutionText(id: String, solutionText: String): Boolean {
        var changed = false
        val trimmed = solutionText.trim()
        synchronized(lock) {
            if (loadFailedOnExistingData) return false
            val idx = doubts.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val current = doubts[idx]
                if (current.solutionText != trimmed) {
                    doubts[idx] = current.copy(solutionText = trimmed)
                    if (saveToDiskLocked()) changed = true else doubts[idx] = current
                }
            }
        }
        if (changed) {
            notifyListeners()
        }
        return changed
    }

    fun moveDoubtToSession(
        id: String,
        targetSessionId: String?,
        targetSessionLabel: String,
        targetStartMillis: Long?,
        targetEndMillis: Long?,
        targetDateIso: String? = null
    ): Boolean {
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) return false
            val idx = doubts.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val current = doubts[idx]
                val next = current.copy(
                    dateIso = targetDateIso?.takeIf { it.isNotBlank() } ?: current.dateIso,
                    sessionId = targetSessionId?.takeIf { it.isNotBlank() },
                    sessionLabel = targetSessionLabel.trim(),
                    sessionStartMillis = targetStartMillis?.takeIf { it > 0L },
                    sessionEndMillis = targetEndMillis?.takeIf { it > 0L }
                )
                if (next != current) {
                    doubts[idx] = next
                    if (saveToDiskLocked()) changed = true else doubts[idx] = current
                }
            }
        }
        if (changed) {
            notifyListeners()
        }
        return changed
    }

    fun updateQuestionLabel(id: String, newLabel: String): Boolean {
        val clean = newLabel.trim()
        if (clean.isEmpty()) return false
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) return false
            val idx = doubts.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val prev = doubts[idx]
                doubts[idx] = prev.copy(
                    title = clean,
                    questionLabel = clean
                )
                if (saveToDiskLocked()) changed = true else doubts[idx] = prev
            }
        }
        if (changed) notifyListeners()
        return changed
    }

    fun updateDoubt(updated: DoubtItem): Boolean {
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) return false
            val idx = doubts.indexOfFirst { it.id == updated.id }
            if (idx >= 0) {
                val prev = doubts[idx]
                doubts[idx] = updated
                if (saveToDiskLocked()) changed = true else doubts[idx] = prev
            }
        }
        if (changed) notifyListeners()
        return changed
    }

    fun setSolved(id: String, solved: Boolean): Boolean {
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) return false
            val idx = doubts.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val cur = doubts[idx]
                if (cur.resolved != solved || cur.isSolved != solved) {
                    doubts[idx] = cur.copy(resolved = solved, isSolved = solved)
                    if (saveToDiskLocked()) changed = true else doubts[idx] = cur
                }
            }
        }
        if (changed) {
            notifyListeners()
        }
        return changed
    }

    fun toggleResolved(id: String): Boolean {
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) return false
            val idx = doubts.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val cur = doubts[idx]
                val next = !cur.isEffectivelySolved
                doubts[idx] = cur.copy(resolved = next, isSolved = next)
                if (saveToDiskLocked()) changed = true else doubts[idx] = cur
            }
        }
        if (changed) notifyListeners()
        return changed
    }

    fun deleteDoubt(id: String): Boolean {
        val pathsToDelete = mutableListOf<String>()
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) return false
            val prevSnapshot = doubts.toList()
            val iterator = doubts.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item.id == id) {
                    item.imagePath?.let { pathsToDelete.add(it) }
                    iterator.remove()
                    changed = true
                }
            }
            if (!changed) return false
            if (!saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return false
            }
            if (pathsToDelete.isNotEmpty()) {
                deleteCaptureFilesLocked(pathsToDelete)
            }
        }
        notifyListeners()
        return true
    }

    fun getTrashedDoubts(): List<DoubtItem> {
        synchronized(lock) {
            return doubts
                .filter { it.trashed }
                .sortedByDescending { it.trashedAt ?: it.createdAtMillis }
        }
    }

    fun getTrashedCount(): Int {
        synchronized(lock) {
            return doubts.count { it.trashed }
        }
    }

    fun restoreAllTrashed(): Int {
        var count = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            for (i in doubts.indices) {
                val cur = doubts[i]
                if (cur.trashed || cur.trashedAt != null) {
                    doubts[i] = cur.copy(trashed = false, trashedAt = null)
                    count++
                }
            }
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    fun emptyTrash(): Int {
        var count = 0
        val pathsToCheck = mutableListOf<String>()
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            val iterator = doubts.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item.trashed) {
                    item.imagePath?.let { pathsToCheck.add(it) }
                    iterator.remove()
                    count++
                }
            }
            if (count > 0) {
                if (!saveToDiskLocked()) {
                    doubts.clear()
                    doubts.addAll(prevSnapshot)
                    return 0
                }
                if (pathsToCheck.isNotEmpty()) deleteCaptureFilesLocked(pathsToCheck)
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    fun purgeExpiredTrashed(olderThanDays: Int, nowMillis: Long = System.currentTimeMillis()): Int {
        if (olderThanDays <= 0) return 0
        val retentionMillis = olderThanDays.toLong() * 86_400_000L
        val cutoffMillis = nowMillis - retentionMillis
        var count = 0
        val pathsToCheck = mutableListOf<String>()
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            val iterator = doubts.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (!item.trashed) continue
                val trashedTs = item.trashedAt ?: continue
                if (trashedTs <= cutoffMillis) {
                    item.imagePath?.let { pathsToCheck.add(it) }
                    iterator.remove()
                    count++
                }
            }
            if (count > 0) {
                if (!saveToDiskLocked()) {
                    doubts.clear()
                    doubts.addAll(prevSnapshot)
                    return 0
                }
                if (pathsToCheck.isNotEmpty()) deleteCaptureFilesLocked(pathsToCheck)
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    data class CopyItemsResult(
        val copiedCount: Int,
        val missingIds: List<String>,
        val copiedItems: List<DoubtItem>
    )

    /**
     * Copies one or more items (resolved by internal ID or case-insensitive shortCode) into a target
     * Vault folder (or Recent when [targetSubjectId] is null). Creates new DoubtItem records with new
     * UUIDs and new shortCodes while sharing the exact same imagePath reference (zero extra disk usage).
     */
    fun copyItemsToFolder(
        refs: List<String>,
        targetSubjectId: String?,
        targetChapterId: String?,
        targetSubjectName: String = ""
    ): CopyItemsResult {
        if (refs.isEmpty()) return CopyItemsResult(0, emptyList(), emptyList())
        val uniqueRefs = refs.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val cleanSub = targetSubjectId?.takeIf { it.isNotBlank() }
        val cleanCh = if (cleanSub != null) targetChapterId?.takeIf { it.isNotBlank() } else null
        val isVaultTarget = cleanSub != null
        val cleanSubjectName = targetSubjectName.trim()
        val today = LocalDate.now().toString()
        val baseTime = System.currentTimeMillis()
        val foundRefs = mutableSetOf<String>()
        val copiedSourceIndices = mutableSetOf<Int>()
        val copiedItems = mutableListOf<DoubtItem>()

        synchronized(lock) {
            if (loadFailedOnExistingData) {
                return CopyItemsResult(0, emptyList(), emptyList())
            }
            val prevSize = doubts.size
            var nextCodeCounter = peekNextShortCodeNumberLocked()
            for ((idxOffset, ref) in uniqueRefs.withIndex()) {
                val srcIdx = resolveItemIndexLocked(ref)
                if (srcIdx < 0) continue
                foundRefs.add(ref)
                if (!copiedSourceIndices.add(srcIdx)) continue
                val src = doubts[srcIdx]
                val copyTags = if (src.tags.any { it.equals(DoubtItem.TAG_COPY, ignoreCase = true) }) {
                    src.tags
                } else {
                    src.tags + DoubtItem.TAG_COPY
                }
                val copy = src.copy(
                    id = UUID.randomUUID().toString(),
                    shortCode = DoubtItem.formatShortCode(nextCodeCounter++),
                    dateIso = today,
                    createdAtMillis = baseTime + idxOffset,
                    subject = if (isVaultTarget && cleanSubjectName.isNotEmpty()) {
                        cleanSubjectName
                    } else {
                        src.subject
                    },
                    sessionId = if (isVaultTarget) null else src.sessionId,
                    sessionLabel = if (isVaultTarget) "" else src.sessionLabel,
                    sessionStartMillis = if (isVaultTarget) null else src.sessionStartMillis,
                    sessionEndMillis = if (isVaultTarget) null else src.sessionEndMillis,
                    vaultSubjectId = cleanSub,
                    vaultChapterId = cleanCh,
                    isVaulted = isVaultTarget,
                    isDirectVaultNote = isVaultTarget,
                    tags = copyTags,
                    trashed = false,
                    trashedAt = null
                )
                doubts.add(copy)
                copiedItems.add(copy)
            }
            if (copiedItems.isNotEmpty()) {
                if (!saveToDiskLocked()) {
                    doubts.subList(prevSize, doubts.size).clear()
                    return CopyItemsResult(0, emptyList(), emptyList())
                }
                commitShortCodeCounterLocked(nextCodeCounter)
            }
        }
        if (copiedItems.isNotEmpty()) notifyListeners()
        val missing = uniqueRefs.filterNot { it in foundRefs }
        return CopyItemsResult(
            copiedCount = copiedItems.size,
            missingIds = missing,
            copiedItems = copiedItems
        )
    }

    fun getAllDoubts(includeTrashed: Boolean = false): List<DoubtItem> {
        synchronized(lock) {
            return if (includeTrashed) doubts.toList() else doubts.filterNot { it.trashed }
        }
    }

    fun getDoubtById(id: String?): DoubtItem? {
        if (id.isNullOrBlank()) return null
        synchronized(lock) {
            return doubts.firstOrNull { it.id == id }
        }
    }

    fun findDoubtByIdOrShortCode(ref: String?): DoubtItem? {
        if (ref.isNullOrBlank()) return null
        synchronized(lock) {
            val idx = resolveItemIndexLocked(ref)
            return if (idx >= 0) doubts[idx] else null
        }
    }

    fun getItemsMissingOcr(): List<DoubtItem> {
        synchronized(lock) {
            return doubts
                .filter { !it.trashed && !it.imagePath.isNullOrBlank() && it.ocrText.isBlank() }
                .sortedByDescending { it.createdAtMillis }
        }
    }

    fun updateOcrText(id: String, rawOcrText: String): Boolean {
        val cleaned = DoubtItem.cleanOcrText(rawOcrText)
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) return false
            val idx = doubts.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val cur = doubts[idx]
                if (cur.ocrText != cleaned) {
                    doubts[idx] = cur.copy(ocrText = cleaned)
                    if (saveToDiskLocked()) changed = true else doubts[idx] = cur
                }
            }
        }
        if (changed) notifyListeners()
        return changed
    }

    private fun resolveItemIndexLocked(ref: String?): Int {
        val clean = ref?.trim()?.takeIf { it.isNotEmpty() } ?: return -1
        val exactIdx = doubts.indexOfFirst { it.id == clean }
        if (exactIdx >= 0) return exactIdx
        return doubts.indexOfFirst {
            it.shortCode.isNotBlank() && it.shortCode.equals(clean, ignoreCase = true)
        }
    }

    private fun peekNextShortCodeNumberLocked(): Int {
        val stored = refPrefs.getInt(KEY_NEXT_SHORT_CODE, 1).coerceAtLeast(1)
        val maxExisting = doubts.mapNotNull { DoubtItem.parseShortCodeNumber(it.shortCode) }.maxOrNull() ?: 0
        return maxOf(stored, maxExisting + 1)
    }

    private fun peekShortCodeCandidateLocked(): Pair<Int, String> {
        val nextNum = peekNextShortCodeNumberLocked()
        return (nextNum + 1) to DoubtItem.formatShortCode(nextNum)
    }

    private fun commitShortCodeCounterLocked(nextCounter: Int) {
        val stored = refPrefs.getInt(KEY_NEXT_SHORT_CODE, 1)
        if (nextCounter > stored) {
            refPrefs.edit().putInt(KEY_NEXT_SHORT_CODE, nextCounter).commit()
        }
    }

    private fun allocateShortCodeLocked(): String {
        val (nextCounter, code) = peekShortCodeCandidateLocked()
        commitShortCodeCounterLocked(nextCounter)
        return code
    }

    fun softDeleteDoubt(id: String): DoubtItem? {
        var result: DoubtItem? = null
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) return null
            val idx = resolveItemIndexLocked(id)
            if (idx >= 0) {
                val cur = doubts[idx]
                if (!cur.trashed) {
                    val next = cur.copy(
                        trashed = true,
                        trashedAt = System.currentTimeMillis()
                    )
                    doubts[idx] = next
                    if (saveToDiskLocked()) {
                        result = next
                        changed = true
                    } else {
                        doubts[idx] = cur
                        return null
                    }
                } else {
                    result = cur
                }
            }
        }
        if (changed) notifyListeners()
        return result
    }

    fun restoreDoubt(id: String): DoubtItem? {
        var result: DoubtItem? = null
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) return null
            val idx = resolveItemIndexLocked(id)
            if (idx >= 0) {
                val cur = doubts[idx]
                if (cur.trashed || cur.trashedAt != null) {
                    val next = cur.copy(
                        trashed = false,
                        trashedAt = null
                    )
                    doubts[idx] = next
                    if (saveToDiskLocked()) {
                        result = next
                        changed = true
                    } else {
                        doubts[idx] = cur
                        return null
                    }
                } else {
                    result = cur
                }
            }
        }
        if (changed) notifyListeners()
        return result
    }

    fun addApiDoubt(
        rawTitle: String,
        content: String,
        subject: String = "",
        category: String = DoubtItem.CATEGORY_NOTE,
        tags: List<String> = emptyList(),
        solved: Boolean = false,
        sessionLabel: String = "",
        vaultSubjectId: String? = null,
        vaultChapterId: String? = null,
        solutionText: String = ""
    ): DoubtItem {
        val today = LocalDate.now().toString()
        val trimmedTitle = rawTitle.trim()
        val trimmedContent = content.trim()
        val trimmedSolution = solutionText.trim()
        val cleanTags = DoubtItem.normalizeTags(tags)
        val cleanVaultSubject = vaultSubjectId?.takeIf { it.isNotBlank() }
        val cleanVaultChapter = if (cleanVaultSubject != null) {
            vaultChapterId?.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val isVaulted = cleanVaultSubject != null
        val created: DoubtItem

        synchronized(lock) {
            if (loadFailedOnExistingData) {
                throw IllegalStateException(lastLoadError ?: "Storage is read-only")
            }
            val nextNum = if (isVaulted) {
                computeNextNumberForDateLocked(today)
            } else {
                computeNextNumberForSessionLocked(today, null)
            }
            val finalTitle = trimmedTitle.ifEmpty { "Doubt $nextNum" }
            val cleanSessionLabel = sessionLabel.trim()
            val syntheticSessionId = if (!isVaulted && cleanSessionLabel.isNotEmpty()) {
                "${SessionPrefs.CUSTOM_SECTION_ID_PREFIX}${UUID.randomUUID()}"
            } else {
                null
            }
            val (nextCodeCounter, shortCode) = peekShortCodeCandidateLocked()
            created = DoubtItem(
                id = UUID.randomUUID().toString(),
                title = finalTitle,
                content = trimmedContent,
                subject = subject.trim(),
                dateIso = today,
                createdAtMillis = System.currentTimeMillis(),
                resolved = solved,
                sessionId = syntheticSessionId,
                sessionLabel = if (isVaulted) "" else cleanSessionLabel,
                sessionStartMillis = null,
                sessionEndMillis = null,
                imagePath = null,
                category = category,
                questionLabel = null,
                isSolved = solved,
                vaultSubjectId = cleanVaultSubject,
                vaultChapterId = cleanVaultChapter,
                isVaulted = isVaulted,
                isDirectVaultNote = isVaulted,
                tags = cleanTags,
                trashed = false,
                trashedAt = null,
                shortCode = shortCode,
                solutionText = trimmedSolution
            )
            val prevSize = doubts.size
            doubts.add(created)
            if (!saveToDiskLocked()) {
                doubts.subList(prevSize, doubts.size).clear()
                throw IllegalStateException(lastWriteError ?: "Could not save doubt")
            }
            commitShortCodeCounterLocked(nextCodeCounter)
        }
        notifyListeners()
        return created
    }

    fun patchDoubt(
        id: String,
        title: String? = null,
        content: String? = null,
        tags: List<String>? = null,
        solved: Boolean? = null,
        category: String? = null,
        subject: String? = null,
        updateFolder: Boolean = false,
        targetVaultSubjectId: String? = null,
        targetVaultChapterId: String? = null,
        solutionText: String? = null
    ): DoubtItem? {
        var result: DoubtItem? = null
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) return null
            val idx = resolveItemIndexLocked(id)
            if (idx < 0) return null
            val cur = doubts[idx]

            val nextCategory = category ?: cur.category
            val nextTitle = if (title != null) {
                title.trim().ifEmpty { cur.title }
            } else if (category != null) {
                val isCaptureLike = !cur.imagePath.isNullOrBlank() ||
                    !cur.questionLabel.isNullOrBlank() ||
                    DoubtItem.isCaptureLikeLabel(cur.title)
                DoubtItem.syncCategorySuffix(cur.title, nextCategory, forceAppendForCapture = isCaptureLike)
            } else {
                cur.title
            }
            val nextQLabel = if (category != null && cur.questionLabel != null) {
                DoubtItem.syncCategorySuffix(cur.questionLabel, nextCategory, forceAppendForCapture = true)
            } else {
                cur.questionLabel
            }
            val nextContent = content?.trim() ?: cur.content
            val nextSolutionText = solutionText?.trim() ?: cur.solutionText
            val nextTags = if (tags != null) DoubtItem.normalizeTags(tags) else cur.tags
            val nextSolved = solved ?: cur.isEffectivelySolved
            val nextSubject = subject?.trim() ?: cur.subject

            val nextVaultSubjectId: String?
            val nextVaultChapterId: String?
            val nextIsVaulted: Boolean
            val nextIsDirectVault: Boolean
            if (updateFolder) {
                val cleanSub = targetVaultSubjectId?.takeIf { it.isNotBlank() }
                if (cleanSub == null) {
                    nextVaultSubjectId = null
                    nextVaultChapterId = null
                    nextIsVaulted = false
                    nextIsDirectVault = false
                } else {
                    nextVaultSubjectId = cleanSub
                    nextVaultChapterId = targetVaultChapterId?.takeIf { it.isNotBlank() }
                    nextIsVaulted = true
                    nextIsDirectVault = cur.isDirectVaultNote
                }
            } else {
                nextVaultSubjectId = cur.vaultSubjectId
                nextVaultChapterId = cur.vaultChapterId
                nextIsVaulted = cur.isVaulted
                nextIsDirectVault = cur.isDirectVaultNote
            }

            val next = cur.copy(
                title = nextTitle,
                questionLabel = nextQLabel,
                content = nextContent,
                solutionText = nextSolutionText,
                tags = nextTags,
                resolved = nextSolved,
                isSolved = nextSolved,
                category = nextCategory,
                subject = nextSubject,
                vaultSubjectId = nextVaultSubjectId,
                vaultChapterId = nextVaultChapterId,
                isVaulted = nextIsVaulted,
                isDirectVaultNote = nextIsDirectVault
            )
            if (next != cur) {
                doubts[idx] = next
                if (saveToDiskLocked()) {
                    changed = true
                } else {
                    doubts[idx] = cur
                    return null
                }
            }
            result = next
        }
        if (changed) notifyListeners()
        return result
    }

    data class MoveItemsResult(
        val movedCount: Int,
        val missingIds: List<String>
    )

    fun moveItemsToFolder(
        ids: List<String>,
        targetSubjectId: String?,
        targetChapterId: String?
    ): MoveItemsResult {
        if (ids.isEmpty()) return MoveItemsResult(0, emptyList())
        val uniqueRefs = ids.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        val cleanSub = targetSubjectId?.takeIf { it.isNotBlank() }
        val cleanCh = if (cleanSub != null) targetChapterId?.takeIf { it.isNotBlank() } else null
        var moved = 0
        val foundRefs = mutableSetOf<String>()
        val movedIndices = mutableSetOf<Int>()

        synchronized(lock) {
            if (loadFailedOnExistingData) return MoveItemsResult(0, emptyList())
            val prevSnapshot = doubts.toList()
            for (ref in uniqueRefs) {
                val idx = resolveItemIndexLocked(ref)
                if (idx < 0) continue
                foundRefs.add(ref)
                if (!movedIndices.add(idx)) continue
                val cur = doubts[idx]
                val next = if (cleanSub == null) {
                    cur.copy(
                        vaultSubjectId = null,
                        vaultChapterId = null,
                        isVaulted = false,
                        isDirectVaultNote = false
                    )
                } else {
                    cur.copy(
                        vaultSubjectId = cleanSub,
                        vaultChapterId = cleanCh,
                        isVaulted = true
                    )
                }
                if (next != cur) {
                    doubts[idx] = next
                    moved++
                }
            }
            if (moved > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return MoveItemsResult(0, emptyList())
            }
        }
        if (moved > 0) notifyListeners()
        val missing = uniqueRefs.filterNot { it in foundRefs }
        return MoveItemsResult(movedCount = moved, missingIds = missing)
    }

    fun reassignSubjectForChapters(chapterIds: Set<String>, newSubjectId: String): Int {
        if (chapterIds.isEmpty() || newSubjectId.isBlank()) return 0
        var count = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            for (i in doubts.indices) {
                val cur = doubts[i]
                if (cur.isVaulted && cur.vaultChapterId != null && cur.vaultChapterId in chapterIds &&
                    cur.vaultSubjectId != newSubjectId
                ) {
                    doubts[i] = cur.copy(vaultSubjectId = newSubjectId)
                    count++
                }
            }
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    fun getDoubtsForVaultChapter(
        chapterId: String,
        filter: DoubtFilter = DoubtFilter.ALL,
        extraPredicate: ((DoubtItem) -> Boolean)? = null,
        sortOrder: ChapterSortOrder = ChapterSortOrder.NEWEST
    ): List<DoubtItem> {
        synchronized(lock) {
            val inChapter = doubts.filter { !it.trashed && it.isVaulted && it.vaultChapterId == chapterId }
            return filterAndSortVaultDoubts(inChapter, filter, extraPredicate, sortOrder)
        }
    }

    /**
     * Returns direct items placed inside a Vault subject root (when [chapterId] is null)
     * or directly inside a specific Vault folder (when [chapterId] is non-null).
     */
    fun getDoubtsForVaultFolder(
        subjectId: String,
        chapterId: String?,
        filter: DoubtFilter = DoubtFilter.ALL,
        extraPredicate: ((DoubtItem) -> Boolean)? = null,
        sortOrder: ChapterSortOrder = ChapterSortOrder.NEWEST
    ): List<DoubtItem> {
        val targetChapter = chapterId?.takeIf { it.isNotBlank() }
        synchronized(lock) {
            val inFolder = doubts.filter {
                !it.trashed &&
                    it.isVaulted &&
                    it.vaultSubjectId == subjectId &&
                    (if (targetChapter == null) it.vaultChapterId.isNullOrBlank() else it.vaultChapterId == targetChapter)
            }
            return filterAndSortVaultDoubts(inFolder, filter, extraPredicate, sortOrder)
        }
    }

    fun getDoubtsForVaultChapterIds(
        chapterIds: Set<String>,
        unsolvedOnly: Boolean = false,
        filter: DoubtFilter = DoubtFilter.ALL,
        extraPredicate: ((DoubtItem) -> Boolean)? = null,
        sortOrder: ChapterSortOrder = ChapterSortOrder.OLDEST
    ): List<DoubtItem> {
        if (chapterIds.isEmpty()) return emptyList()
        synchronized(lock) {
            val inSubtree = doubts.filter {
                !it.trashed &&
                    it.isVaulted &&
                    it.vaultChapterId != null &&
                    it.vaultChapterId in chapterIds
            }
            val canonical = if (chapterIds.size > 1) {
                deduplicateAggregatedItems(inSubtree)
            } else {
                inSubtree
            }
            val source = if (unsolvedOnly) canonical.filterNot { it.isEffectivelySolved } else canonical
            return filterAndSortVaultDoubts(source, filter, extraPredicate, sortOrder)
        }
    }

    private fun filterAndSortVaultDoubts(
        source: List<DoubtItem>,
        filter: DoubtFilter,
        extraPredicate: ((DoubtItem) -> Boolean)?,
        sortOrder: ChapterSortOrder
    ): List<DoubtItem> {
        val filtered = when (filter) {
            DoubtFilter.ALL -> source
            DoubtFilter.SKIPPED_OR -> source.filter { it.category == DoubtItem.CATEGORY_SKIPPED_OR }
            DoubtFilter.DOUBTS -> source.filter {
                it.category == DoubtItem.CATEGORY_DOUBT || it.category == DoubtItem.CATEGORY_NOTE
            }
            DoubtFilter.SOLVED -> source.filter { it.isEffectivelySolved }
        }
        val finalItems = if (extraPredicate != null) filtered.filter(extraPredicate) else filtered
        return when (sortOrder) {
            ChapterSortOrder.NEWEST -> finalItems.sortedByDescending { it.createdAtMillis }
            ChapterSortOrder.OLDEST -> finalItems.sortedBy { it.createdAtMillis }
            ChapterSortOrder.UNSOLVED_FIRST -> finalItems.sortedWith(
                compareBy<DoubtItem> { it.isEffectivelySolved }
                    .thenByDescending { it.createdAtMillis }
            )
        }
    }

    fun getVaultOverviewStats(): Triple<Int, Int, Int> {
        synchronized(lock) {
            val vaulted = doubts.filter { !it.trashed && it.isVaulted }
            val unique = deduplicateAggregatedItems(vaulted)
            val total = unique.size
            val solved = unique.count { it.isEffectivelySolved }
            return Triple(total, solved, (total - solved).coerceAtLeast(0))
        }
    }

    fun getAllUnsolvedVaultedDoubts(): List<DoubtItem> {
        synchronized(lock) {
            val vaulted = doubts.filter { !it.trashed && it.isVaulted }
            return deduplicateAggregatedItems(vaulted)
                .filterNot { it.isEffectivelySolved }
                .sortedBy { it.createdAtMillis }
        }
    }

    fun getAllAvailableTags(): List<String> {
        synchronized(lock) {
            val seen = mutableSetOf<String>()
            val result = mutableListOf<String>()
            for (preset in DoubtItem.PRESET_TAGS) {
                val key = preset.lowercase()
                if (seen.add(key)) result.add(preset)
            }
            val customTags = mutableListOf<String>()
            for (item in doubts) {
                if (item.trashed) continue
                for (tag in item.tags) {
                    val clean = DoubtItem.normalizeTag(tag)
                    if (clean.isNotEmpty() && seen.add(clean.lowercase())) {
                        customTags.add(clean)
                    }
                }
            }
            customTags.sortBy { it.lowercase() }
            result.addAll(customTags)
            return result
        }
    }

    fun getDoubtsForVaultSubject(
        subjectId: String,
        unsolvedOnly: Boolean = false,
        filter: DoubtFilter = DoubtFilter.ALL,
        extraPredicate: ((DoubtItem) -> Boolean)? = null,
        sortOrder: ChapterSortOrder = ChapterSortOrder.OLDEST
    ): List<DoubtItem> {
        synchronized(lock) {
            val inSubject = doubts.filter {
                !it.trashed &&
                    it.isVaulted &&
                    it.vaultSubjectId == subjectId
            }
            val unique = deduplicateAggregatedItems(inSubject)
            val source = if (unsolvedOnly) unique.filterNot { it.isEffectivelySolved } else unique
            return filterAndSortVaultDoubts(source, filter, extraPredicate, sortOrder)
        }
    }

    fun getChapterStats(chapterId: String): Pair<Int, Int> {
        return getFolderSubtreeStats(setOf(chapterId))
    }

    /**
     * Returns (solved, total) across all given folder IDs (used for nested folder rollup stats).
     * Deduplicates across subfolders when aggregating more than one folder ID.
     */
    fun getFolderSubtreeStats(chapterIds: Set<String>): Pair<Int, Int> {
        if (chapterIds.isEmpty()) return 0 to 0
        synchronized(lock) {
            val inSubtree = doubts.filter {
                !it.trashed && it.isVaulted && it.vaultChapterId != null && it.vaultChapterId in chapterIds
            }
            val counted = if (chapterIds.size > 1) deduplicateAggregatedItems(inSubtree) else inSubtree
            val total = counted.size
            val solved = counted.count { it.isEffectivelySolved }
            return solved to total
        }
    }

    data class FolderSubtreeCounts(
        val solvedCount: Int,
        val totalCount: Int,
        val orCount: Int,
        val doubtCount: Int
    )

    fun getFolderSubtreeCounts(chapterIds: Set<String>): FolderSubtreeCounts {
        if (chapterIds.isEmpty()) return FolderSubtreeCounts(0, 0, 0, 0)
        synchronized(lock) {
            val inSubtree = doubts.filter {
                !it.trashed && it.isVaulted && it.vaultChapterId != null && it.vaultChapterId in chapterIds
            }
            val counted = if (chapterIds.size > 1) deduplicateAggregatedItems(inSubtree) else inSubtree
            var total = 0
            var solved = 0
            var orCount = 0
            var doubtCount = 0
            for (item in counted) {
                total++
                if (item.isEffectivelySolved) solved++
                when (item.category) {
                    DoubtItem.CATEGORY_SKIPPED_OR -> orCount++
                    DoubtItem.CATEGORY_DOUBT -> doubtCount++
                }
            }
            return FolderSubtreeCounts(solved, total, orCount, doubtCount)
        }
    }

    fun getSubjectStats(subjectId: String): Pair<Int, Int> {
        synchronized(lock) {
            val inSubject = doubts.filter {
                !it.trashed && it.isVaulted && it.vaultSubjectId == subjectId
            }
            val unique = deduplicateAggregatedItems(inSubject)
            return unique.count { it.isEffectivelySolved } to unique.size
        }
    }

    fun assignToVault(id: String, subjectId: String, chapterId: String?): Boolean {
        val cleanChapter = chapterId?.takeIf { it.isNotBlank() }
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) return false
            val idx = doubts.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val cur = doubts[idx]
                val next = cur.copy(
                    vaultSubjectId = subjectId,
                    vaultChapterId = cleanChapter,
                    isVaulted = true
                )
                if (next != cur) {
                    doubts[idx] = next
                    if (saveToDiskLocked()) changed = true else doubts[idx] = cur
                }
            }
        }
        if (changed) notifyListeners()
        return changed
    }

    fun removeFromVault(id: String): Boolean {
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) return false
            val idx = doubts.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val cur = doubts[idx]
                if (cur.isVaulted || cur.vaultSubjectId != null || cur.vaultChapterId != null || cur.isDirectVaultNote) {
                    doubts[idx] = cur.copy(
                        vaultSubjectId = null,
                        vaultChapterId = null,
                        isVaulted = false,
                        isDirectVaultNote = false
                    )
                    if (saveToDiskLocked()) changed = true else doubts[idx] = cur
                }
            }
        }
        if (changed) notifyListeners()
        return changed
    }

    fun unvaultBySubject(subjectId: String): Int {
        var count = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            for (i in doubts.indices) {
                val cur = doubts[i]
                if (cur.vaultSubjectId == subjectId) {
                    doubts[i] = cur.copy(
                        vaultSubjectId = null,
                        vaultChapterId = null,
                        isVaulted = false,
                        isDirectVaultNote = false
                    )
                    count++
                }
            }
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    fun unvaultByChapter(chapterId: String): Int = unvaultByChapters(setOf(chapterId))

    fun unvaultByChapters(chapterIds: Set<String>): Int {
        if (chapterIds.isEmpty()) return 0
        var count = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            for (i in doubts.indices) {
                val cur = doubts[i]
                if (cur.vaultChapterId != null && cur.vaultChapterId in chapterIds) {
                    doubts[i] = cur.copy(
                        vaultSubjectId = null,
                        vaultChapterId = null,
                        isVaulted = false,
                        isDirectVaultNote = false
                    )
                    count++
                }
            }
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    fun countTrashedBySubject(subjectId: String): Int {
        synchronized(lock) {
            return doubts.count { it.trashed && it.vaultSubjectId == subjectId }
        }
    }

    fun countTrashedByChapters(chapterIds: Set<String>): Int {
        if (chapterIds.isEmpty()) return 0
        synchronized(lock) {
            return doubts.count { it.trashed && it.vaultChapterId != null && it.vaultChapterId in chapterIds }
        }
    }

    /**
     * Permanently deletes active (non-trashed) items in [subjectId].
     * Trashed items referencing [subjectId] are unvaulted and safely kept in Trash.
     */
    fun deleteItemsBySubject(subjectId: String): Int {
        var deletedCount = 0
        var mutated = false
        val pathsToDelete = mutableListOf<String>()
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            var i = 0
            while (i < doubts.size) {
                val item = doubts[i]
                if (item.vaultSubjectId == subjectId) {
                    if (item.trashed) {
                        doubts[i] = item.copy(
                            vaultSubjectId = null,
                            vaultChapterId = null,
                            isVaulted = false,
                            isDirectVaultNote = false
                        )
                        mutated = true
                        i++
                    } else {
                        item.imagePath?.let { pathsToDelete.add(it) }
                        doubts.removeAt(i)
                        deletedCount++
                        mutated = true
                    }
                } else {
                    i++
                }
            }
            if (mutated) {
                if (!saveToDiskLocked()) {
                    doubts.clear()
                    doubts.addAll(prevSnapshot)
                    return 0
                }
                if (pathsToDelete.isNotEmpty()) deleteCaptureFilesLocked(pathsToDelete)
            }
        }
        if (mutated) notifyListeners()
        return deletedCount
    }

    fun deleteItemsByChapter(chapterId: String): Int = deleteItemsByChapters(setOf(chapterId))

    /**
     * Permanently deletes active (non-trashed) items in [chapterIds].
     * Trashed items referencing [chapterIds] are unvaulted and safely kept in Trash.
     */
    fun deleteItemsByChapters(chapterIds: Set<String>): Int {
        if (chapterIds.isEmpty()) return 0
        var deletedCount = 0
        var mutated = false
        val pathsToDelete = mutableListOf<String>()
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            var i = 0
            while (i < doubts.size) {
                val item = doubts[i]
                if (item.vaultChapterId != null && item.vaultChapterId in chapterIds) {
                    if (item.trashed) {
                        doubts[i] = item.copy(
                            vaultSubjectId = null,
                            vaultChapterId = null,
                            isVaulted = false,
                            isDirectVaultNote = false
                        )
                        mutated = true
                        i++
                    } else {
                        item.imagePath?.let { pathsToDelete.add(it) }
                        doubts.removeAt(i)
                        deletedCount++
                        mutated = true
                    }
                } else {
                    i++
                }
            }
            if (mutated) {
                if (!saveToDiskLocked()) {
                    doubts.clear()
                    doubts.addAll(prevSnapshot)
                    return 0
                }
                if (pathsToDelete.isNotEmpty()) deleteCaptureFilesLocked(pathsToDelete)
            }
        }
        if (mutated) notifyListeners()
        return deletedCount
    }

    fun addVaultNote(
        rawTitle: String,
        content: String,
        subjectId: String,
        chapterId: String?,
        subjectName: String = ""
    ): AddResult {
        val today = LocalDate.now().toString()
        val trimmedTitle = rawTitle.trim()
        val trimmedContent = content.trim()
        val cleanChapter = chapterId?.takeIf { it.isNotBlank() }
        val result: AddResult
        synchronized(lock) {
            val nextNum = computeNextNumberForDateLocked(today)
            val wasAutoNamed = trimmedTitle.isEmpty()
            val finalTitle = if (wasAutoNamed) "Doubt $nextNum" else trimmedTitle
            val (nextCodeCounter, shortCode) = peekShortCodeCandidateLocked()
            val item = DoubtItem(
                id = UUID.randomUUID().toString(),
                title = finalTitle,
                content = trimmedContent,
                subject = subjectName.trim(),
                dateIso = today,
                createdAtMillis = System.currentTimeMillis(),
                resolved = false,
                // Direct Vault notes live exclusively inside their Vault folder until un-vaulted.
                sessionId = null,
                sessionLabel = "",
                sessionStartMillis = null,
                sessionEndMillis = null,
                imagePath = null,
                category = DoubtItem.CATEGORY_NOTE,
                questionLabel = null,
                isSolved = false,
                vaultSubjectId = subjectId,
                vaultChapterId = cleanChapter,
                isVaulted = true,
                isDirectVaultNote = true,
                shortCode = shortCode
            )
            if (loadFailedOnExistingData) {
                lastWriteError = lastLoadError ?: "Storage is read-only"
                return AddResult(item = item, wasAutoNamed = wasAutoNamed, dayDoubtNumber = nextNum, persisted = false)
            }
            val prevSize = doubts.size
            doubts.add(item)
            if (!saveToDiskLocked()) {
                doubts.subList(prevSize, doubts.size).clear()
                return AddResult(item = item, wasAutoNamed = wasAutoNamed, dayDoubtNumber = nextNum, persisted = false)
            }
            commitShortCodeCounterLocked(nextCodeCounter)
            result = AddResult(item = item, wasAutoNamed = wasAutoNamed, dayDoubtNumber = nextNum, persisted = true)
        }
        notifyListeners()
        return result
    }

    fun addItemToSpecificSession(
        rawTitle: String,
        content: String,
        subject: String,
        category: String,
        tags: List<String>,
        imagePath: String?,
        targetDateIso: String,
        targetSessionId: String?,
        targetSessionLabel: String,
        targetStartMillis: Long?,
        targetEndMillis: Long?,
        isSolved: Boolean = false,
        questionLabel: String? = null,
        solutionText: String = ""
    ): AddResult {
        val cleanDateIso = targetDateIso.takeIf { it.isNotBlank() } ?: LocalDate.now().toString()
        val trimmedTitle = rawTitle.trim()
        val trimmedContent = content.trim()
        val trimmedSolution = solutionText.trim()
        val cleanTags = DoubtItem.normalizeTags(tags)
        val isQuickOrCustom = isSyntheticSectionId(targetSessionId)
        val cleanStart = if (isQuickOrCustom) null else targetStartMillis?.takeIf { it > 0L }
        val cleanEnd = if (isQuickOrCustom) null else targetEndMillis?.takeIf { it > 0L }
        val cleanSid = targetSessionId?.takeIf { it.isNotBlank() }
        val cleanImage = imagePath?.takeIf { it.isNotBlank() }
        val result: AddResult

        synchronized(lock) {
            val nextNum = if (cleanImage != null) {
                computeNextCaptureNumberForSessionLocked(cleanDateIso, cleanSid)
            } else {
                computeNextNumberForSessionLocked(cleanDateIso, cleanSid)
            }
            val wasAutoNamed = trimmedTitle.isEmpty()
            val finalTitle = if (wasAutoNamed) {
                if (cleanImage != null) {
                    val padded = nextNum.toString().padStart(2, '0')
                    when (category) {
                        DoubtItem.CATEGORY_SKIPPED_OR -> "#$padded • OR"
                        DoubtItem.CATEGORY_DOUBT -> "#$padded • DOUBT"
                        else -> "#$padded"
                    }
                } else {
                    "Doubt $nextNum"
                }
            } else {
                trimmedTitle
            }
            val finalQuestionLabel = questionLabel?.takeIf { it.isNotBlank() }
                ?: if (cleanImage != null) finalTitle else null
            val (nextCodeCounter, shortCode) = peekShortCodeCandidateLocked()
            val item = DoubtItem(
                id = UUID.randomUUID().toString(),
                title = finalTitle,
                content = trimmedContent,
                subject = subject.trim(),
                dateIso = cleanDateIso,
                createdAtMillis = System.currentTimeMillis(),
                resolved = isSolved,
                sessionId = cleanSid,
                sessionLabel = targetSessionLabel.trim(),
                sessionStartMillis = cleanStart,
                sessionEndMillis = cleanEnd,
                imagePath = cleanImage,
                category = category,
                questionLabel = finalQuestionLabel,
                isSolved = isSolved,
                tags = cleanTags,
                shortCode = shortCode,
                solutionText = trimmedSolution
            )
            if (loadFailedOnExistingData) {
                lastWriteError = lastLoadError ?: "Storage is read-only"
                return AddResult(item = item, wasAutoNamed = wasAutoNamed, dayDoubtNumber = nextNum, persisted = false)
            }
            val prevSize = doubts.size
            doubts.add(item)
            if (!saveToDiskLocked()) {
                doubts.subList(prevSize, doubts.size).clear()
                return AddResult(item = item, wasAutoNamed = wasAutoNamed, dayDoubtNumber = nextNum, persisted = false)
            }
            commitShortCodeCounterLocked(nextCodeCounter)
            result = AddResult(item = item, wasAutoNamed = wasAutoNamed, dayDoubtNumber = nextNum, persisted = true)
        }

        notifyListeners()
        return result
    }

    fun addVaultImage(
        rawTitle: String,
        content: String,
        imagePath: String,
        subjectId: String,
        chapterId: String?,
        subjectName: String = "",
        category: String = DoubtItem.CATEGORY_DOUBT,
        tags: List<String> = emptyList()
    ): AddResult {
        val cleanChapter = chapterId?.takeIf { it.isNotBlank() }
        val result = addVaultImagesBatchInternal(
            imagePaths = listOf(imagePath),
            subjectId = subjectId,
            chapterId = cleanChapter,
            subjectName = subjectName,
            category = category,
            tags = tags,
            rawTitle = rawTitle,
            content = content
        ).firstOrNull()
        if (result != null) {
            notifyListeners()
            return result
        }
        val fallbackItem = DoubtItem(
            id = UUID.randomUUID().toString(),
            title = rawTitle.trim().ifEmpty { "Doubt" },
            content = content.trim(),
            subject = subjectName.trim(),
            dateIso = LocalDate.now().toString(),
            createdAtMillis = System.currentTimeMillis(),
            imagePath = imagePath,
            category = category,
            vaultSubjectId = subjectId,
            vaultChapterId = cleanChapter,
            isVaulted = true,
            isDirectVaultNote = true,
            tags = DoubtItem.normalizeTags(tags)
        )
        return AddResult(item = fallbackItem, wasAutoNamed = rawTitle.isBlank(), dayDoubtNumber = 0, persisted = false)
    }

    fun addVaultImagesBatch(
        imagePaths: List<String>,
        subjectId: String,
        chapterId: String?,
        subjectName: String = "",
        category: String = DoubtItem.CATEGORY_DOUBT,
        tags: List<String> = emptyList()
    ): List<AddResult> {
        if (imagePaths.isEmpty()) return emptyList()
        val results = addVaultImagesBatchInternal(
            imagePaths = imagePaths,
            subjectId = subjectId,
            chapterId = chapterId?.takeIf { it.isNotBlank() },
            subjectName = subjectName,
            category = category,
            tags = tags,
            rawTitle = "",
            content = ""
        )
        if (results.isNotEmpty()) notifyListeners()
        return results
    }

    private fun addVaultImagesBatchInternal(
        imagePaths: List<String>,
        subjectId: String,
        chapterId: String?,
        subjectName: String,
        category: String,
        tags: List<String>,
        rawTitle: String,
        content: String
    ): List<AddResult> {
        val today = LocalDate.now().toString()
        val trimmedTitle = rawTitle.trim()
        val trimmedContent = content.trim()
        val cleanTags = DoubtItem.normalizeTags(tags)
        val results = mutableListOf<AddResult>()
        val baseTime = System.currentTimeMillis()
        synchronized(lock) {
            if (loadFailedOnExistingData) {
                lastWriteError = lastLoadError ?: "Storage is read-only"
                return emptyList()
            }
            val prevSize = doubts.size
            var nextCodeCounter = peekNextShortCodeNumberLocked()
            imagePaths.forEachIndexed { idx, imagePath ->
                val nextNum = computeNextCaptureNumberForDateLocked(today)
                val wasAutoNamed = trimmedTitle.isEmpty()
                val finalTitle = if (wasAutoNamed) {
                    val padded = nextNum.toString().padStart(2, '0')
                    when (category) {
                        DoubtItem.CATEGORY_SKIPPED_OR -> "#$padded • OR"
                        DoubtItem.CATEGORY_DOUBT -> "#$padded • DOUBT"
                        else -> "#$padded"
                    }
                } else {
                    trimmedTitle
                }
                val item = DoubtItem(
                    id = UUID.randomUUID().toString(),
                    title = finalTitle,
                    content = trimmedContent,
                    subject = subjectName.trim(),
                    dateIso = today,
                    createdAtMillis = baseTime + idx,
                    resolved = false,
                    sessionId = null,
                    sessionLabel = "",
                    sessionStartMillis = null,
                    sessionEndMillis = null,
                    imagePath = imagePath,
                    category = category,
                    questionLabel = finalTitle,
                    isSolved = false,
                    vaultSubjectId = subjectId,
                    vaultChapterId = chapterId,
                    isVaulted = true,
                    isDirectVaultNote = true,
                    tags = cleanTags,
                    shortCode = DoubtItem.formatShortCode(nextCodeCounter++)
                )
                doubts.add(item)
                results.add(AddResult(item = item, wasAutoNamed = wasAutoNamed, dayDoubtNumber = nextNum, persisted = true))
            }
            if (results.isNotEmpty()) {
                if (!saveToDiskLocked()) {
                    doubts.subList(prevSize, doubts.size).clear()
                    return emptyList()
                }
                commitShortCodeCounterLocked(nextCodeCounter)
            }
        }
        return results
    }

    fun addSessionImagesBatch(
        imagePaths: List<String>,
        category: String = DoubtItem.CATEGORY_DOUBT,
        tags: List<String> = emptyList(),
        targetDateIso: String,
        targetSessionId: String?,
        targetSessionLabel: String,
        targetStartMillis: Long?,
        targetEndMillis: Long?
    ): List<AddResult> {
        if (imagePaths.isEmpty()) return emptyList()
        val cleanDateIso = targetDateIso.takeIf { it.isNotBlank() } ?: LocalDate.now().toString()
        val cleanTags = DoubtItem.normalizeTags(tags)
        val isQuickOrCustom = isSyntheticSectionId(targetSessionId)
        val cleanStart = if (isQuickOrCustom) null else targetStartMillis?.takeIf { it > 0L }
        val cleanEnd = if (isQuickOrCustom) null else targetEndMillis?.takeIf { it > 0L }
        val cleanSid = targetSessionId?.takeIf { it.isNotBlank() }
        val results = mutableListOf<AddResult>()
        val baseTime = System.currentTimeMillis()
        synchronized(lock) {
            if (loadFailedOnExistingData) {
                lastWriteError = lastLoadError ?: "Storage is read-only"
                return emptyList()
            }
            val prevSize = doubts.size
            var nextCodeCounter = peekNextShortCodeNumberLocked()
            imagePaths.forEachIndexed { idx, imagePath ->
                val nextNum = computeNextCaptureNumberForSessionLocked(cleanDateIso, cleanSid)
                val padded = nextNum.toString().padStart(2, '0')
                val finalTitle = when (category) {
                    DoubtItem.CATEGORY_SKIPPED_OR -> "#$padded • OR"
                    DoubtItem.CATEGORY_DOUBT -> "#$padded • DOUBT"
                    else -> "#$padded"
                }
                val item = DoubtItem(
                    id = UUID.randomUUID().toString(),
                    title = finalTitle,
                    content = "",
                    subject = "",
                    dateIso = cleanDateIso,
                    createdAtMillis = baseTime + idx,
                    resolved = false,
                    sessionId = cleanSid,
                    sessionLabel = targetSessionLabel.trim(),
                    sessionStartMillis = cleanStart,
                    sessionEndMillis = cleanEnd,
                    imagePath = imagePath,
                    category = category,
                    questionLabel = finalTitle,
                    isSolved = false,
                    tags = cleanTags,
                    shortCode = DoubtItem.formatShortCode(nextCodeCounter++)
                )
                doubts.add(item)
                results.add(AddResult(item = item, wasAutoNamed = true, dayDoubtNumber = nextNum, persisted = true))
            }
            if (results.isNotEmpty()) {
                if (!saveToDiskLocked()) {
                    doubts.subList(prevSize, doubts.size).clear()
                    return emptyList()
                }
                commitShortCodeCounterLocked(nextCodeCounter)
            }
        }
        if (results.isNotEmpty()) notifyListeners()
        return results
    }

    fun getDoubtsBySession(dateIso: String, sessionId: String?): List<DoubtItem> {
        synchronized(lock) {
            return doubts
                .filter {
                    !it.trashed &&
                        !(it.isDirectVaultNote && it.isVaulted) &&
                        effectiveDateIso(it) == dateIso &&
                        matchesSessionLocked(it, sessionId)
                }
                .sortedBy { it.createdAtMillis }
        }
    }

    fun renameSession(dateIso: String, sessionId: String?, newLabel: String): Int {
        val cleanLabel = SessionPrefs.sanitizeRenameLabel(newLabel)
        if (cleanLabel.isEmpty()) return 0
        var count = 0
        val shouldPromoteToCustom = sessionId == null ||
            sessionId.startsWith(SessionPrefs.QUICK_SECTION_ID_PREFIX)
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            val promotedCustomId = if (shouldPromoteToCustom) {
                "${SessionPrefs.CUSTOM_SECTION_ID_PREFIX}${UUID.randomUUID()}"
            } else {
                null
            }
            for (i in doubts.indices) {
                val cur = doubts[i]
                if (cur.trashed) continue
                if (cur.isDirectVaultNote && cur.isVaulted) continue
                if (effectiveDateIso(cur) != dateIso || !matchesSessionLocked(cur, sessionId)) continue
                val next = if (promotedCustomId != null) {
                    cur.copy(
                        sessionId = promotedCustomId,
                        sessionLabel = cleanLabel,
                        sessionStartMillis = null,
                        sessionEndMillis = null
                    )
                } else {
                    cur.copy(sessionLabel = cleanLabel)
                }
                if (next != cur) {
                    doubts[i] = next
                    count++
                }
            }
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (sessionId != null && !shouldPromoteToCustom) {
            SessionPrefs.getInstance(appContext).updateActiveSessionLabelIfMatching(sessionId, cleanLabel)
        }
        if (count > 0) {
            notifyListeners()
        }
        return count
    }

    fun moveItemsToSession(
        ids: Set<String>,
        targetSessionId: String?,
        targetSessionLabel: String,
        targetStartMillis: Long?,
        targetEndMillis: Long?,
        targetDateIso: String?
    ): Int {
        if (ids.isEmpty()) return 0
        var count = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            count = moveItemsToSessionLocked(
                ids = ids,
                targetSessionId = targetSessionId,
                targetSessionLabel = targetSessionLabel,
                targetStartMillis = targetStartMillis,
                targetEndMillis = targetEndMillis,
                targetDateIso = targetDateIso
            )
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (count > 0) {
            notifyListeners()
        }
        return count
    }

    fun moveSessionToSession(
        sourceDateIso: String,
        sourceSessionId: String?,
        targetSessionId: String?,
        targetSessionLabel: String,
        targetStartMillis: Long?,
        targetEndMillis: Long?,
        targetDateIso: String?
    ): Int {
        if (sourceSessionId == targetSessionId &&
            (targetDateIso == null || targetDateIso == sourceDateIso)
        ) {
            return 0
        }
        var count = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            val ids = doubts
                .filter {
                    !it.trashed &&
                        !(it.isDirectVaultNote && it.isVaulted) &&
                        effectiveDateIso(it) == sourceDateIso &&
                        matchesSessionLocked(it, sourceSessionId)
                }
                .map { it.id }
                .toSet()
            if (ids.isEmpty()) return 0
            count = moveItemsToSessionLocked(
                ids = ids,
                targetSessionId = targetSessionId,
                targetSessionLabel = targetSessionLabel,
                targetStartMillis = targetStartMillis,
                targetEndMillis = targetEndMillis,
                targetDateIso = targetDateIso
            )
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (count > 0) {
            notifyListeners()
        }
        return count
    }

    private fun moveItemsToSessionLocked(
        ids: Set<String>,
        targetSessionId: String?,
        targetSessionLabel: String,
        targetStartMillis: Long?,
        targetEndMillis: Long?,
        targetDateIso: String?
    ): Int {
        var count = 0
        val cleanSid = targetSessionId?.takeIf { it.isNotBlank() }
        val isSynthetic = isSyntheticSectionId(cleanSid)
        val cleanStart = if (isSynthetic) null else targetStartMillis?.takeIf { it > 0L }
        val cleanEnd = if (isSynthetic) null else targetEndMillis?.takeIf { it > 0L }
        val cleanLabel = targetSessionLabel.trim()
        val cleanDate = targetDateIso?.takeIf { it.isNotBlank() }
        for (i in doubts.indices) {
            val cur = doubts[i]
            if (!ids.contains(cur.id)) continue
            val next = cur.copy(
                dateIso = cleanDate ?: cur.dateIso,
                sessionId = cleanSid,
                sessionLabel = cleanLabel,
                sessionStartMillis = cleanStart,
                sessionEndMillis = cleanEnd,
                isDirectVaultNote = false
            )
            if (next != cur) {
                doubts[i] = next
                count++
            }
        }
        return count
    }

    fun bulkAssignToVault(ids: Set<String>, subjectId: String, chapterId: String?): Int {
        if (ids.isEmpty()) return 0
        val cleanChapter = chapterId?.takeIf { it.isNotBlank() }
        var count = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            for (i in doubts.indices) {
                val cur = doubts[i]
                if (!ids.contains(cur.id)) continue
                val next = cur.copy(
                    vaultSubjectId = subjectId,
                    vaultChapterId = cleanChapter,
                    isVaulted = true
                )
                if (next != cur) {
                    doubts[i] = next
                    count++
                }
            }
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    fun bulkRemoveFromVault(ids: Set<String>): Int {
        if (ids.isEmpty()) return 0
        var count = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            for (i in doubts.indices) {
                val cur = doubts[i]
                if (!ids.contains(cur.id)) continue
                if (cur.isVaulted || cur.vaultSubjectId != null || cur.vaultChapterId != null || cur.isDirectVaultNote) {
                    doubts[i] = cur.copy(
                        vaultSubjectId = null,
                        vaultChapterId = null,
                        isVaulted = false,
                        isDirectVaultNote = false
                    )
                    count++
                }
            }
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    fun bulkUpdateMeta(
        ids: Set<String>,
        category: String? = null,
        subject: String? = null,
        addTags: List<String> = emptyList(),
        removeTags: List<String> = emptyList()
    ): Int = bulkUpdateMetaWithStats(ids, category, subject, addTags, removeTags).updatedCount

    fun bulkUpdateMetaWithStats(
        ids: Set<String>,
        category: String? = null,
        subject: String? = null,
        addTags: List<String> = emptyList(),
        removeTags: List<String> = emptyList()
    ): MetaUpdateResult {
        if (ids.isEmpty()) return MetaUpdateResult(0, 0)
        val cleanAdd = DoubtItem.normalizeTags(addTags)
        val removeKeys = removeTags.map { DoubtItem.normalizeTag(it).lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
        var count = 0
        var cappedCount = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return MetaUpdateResult(0, 0)
            val prevSnapshot = doubts.toList()
            for (i in doubts.indices) {
                val cur = doubts[i]
                if (!ids.contains(cur.id)) continue
                val isCaptureLike = !cur.imagePath.isNullOrBlank() ||
                    !cur.questionLabel.isNullOrBlank() ||
                    DoubtItem.isCaptureLikeLabel(cur.title)
                val nextCat = category ?: cur.category
                val nextTitle = if (category != null) {
                    DoubtItem.syncCategorySuffix(cur.title, nextCat, forceAppendForCapture = isCaptureLike)
                } else {
                    cur.title
                }
                val nextQLabel = if (category != null && cur.questionLabel != null) {
                    DoubtItem.syncCategorySuffix(cur.questionLabel, nextCat, forceAppendForCapture = true)
                } else {
                    cur.questionLabel
                }
                val nextSubject = if (subject != null) subject.trim() else cur.subject
                val filteredTags = if (removeKeys.isEmpty()) {
                    cur.tags
                } else {
                    cur.tags.filterNot { removeKeys.contains(it.lowercase()) }
                }
                val mergedRaw = if (cleanAdd.isEmpty()) {
                    filteredTags
                } else {
                    val existingKeys = filteredTags.map { it.lowercase() }.toSet()
                    val newUnique = cleanAdd.filterNot { existingKeys.contains(it.lowercase()) }
                    if (filteredTags.size + newUnique.size > DoubtItem.MAX_TAGS) {
                        cappedCount++
                    }
                    filteredTags + newUnique
                }
                val nextTags = DoubtItem.normalizeTags(mergedRaw)
                val next = cur.copy(
                    category = nextCat,
                    title = nextTitle,
                    questionLabel = nextQLabel,
                    subject = nextSubject,
                    tags = nextTags
                )
                if (next != cur) {
                    doubts[i] = next
                    count++
                }
            }
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return MetaUpdateResult(0, 0)
            }
        }
        if (count > 0) notifyListeners()
        return MetaUpdateResult(updatedCount = count, cappedCount = cappedCount)
    }

    fun restoreSolvedStates(states: Map<String, Boolean>): Int {
        if (states.isEmpty()) return 0
        var count = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            for (i in doubts.indices) {
                val cur = doubts[i]
                val prev = states[cur.id] ?: continue
                if (cur.resolved != prev || cur.isSolved != prev) {
                    doubts[i] = cur.copy(resolved = prev, isSolved = prev)
                    count++
                }
            }
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    fun restoreVaultStates(states: Map<String, VaultSnapshot>): Int {
        if (states.isEmpty()) return 0
        var count = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            for (i in doubts.indices) {
                val cur = doubts[i]
                val snap = states[cur.id] ?: continue
                val next = cur.copy(
                    vaultSubjectId = snap.vaultSubjectId,
                    vaultChapterId = snap.vaultChapterId,
                    isVaulted = snap.isVaulted,
                    isDirectVaultNote = snap.isDirectVaultNote
                )
                if (next != cur) {
                    doubts[i] = next
                    count++
                }
            }
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    fun restoreSessionSnapshots(snapshots: List<SessionSnapshot>): Int {
        if (snapshots.isEmpty()) return 0
        val byId = snapshots.associateBy { it.id }
        var count = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            for (i in doubts.indices) {
                val cur = doubts[i]
                val snap = byId[cur.id] ?: continue
                val next = cur.copy(
                    dateIso = snap.dateIso,
                    sessionId = snap.sessionId,
                    sessionLabel = snap.sessionLabel,
                    sessionStartMillis = snap.sessionStartMillis,
                    sessionEndMillis = snap.sessionEndMillis,
                    isDirectVaultNote = snap.isDirectVaultNote
                )
                if (next != cur) {
                    doubts[i] = next
                    count++
                }
            }
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    fun restoreItemSnapshots(snapshots: List<DoubtItem>): Int {
        if (snapshots.isEmpty()) return 0
        val byId = snapshots.associateBy { it.id }
        var count = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            for (i in doubts.indices) {
                val cur = doubts[i]
                val snap = byId[cur.id] ?: continue
                val next = cur.copy(
                    title = snap.title,
                    questionLabel = snap.questionLabel,
                    subject = snap.subject,
                    category = snap.category,
                    tags = snap.tags
                )
                if (next != cur) {
                    doubts[i] = next
                    count++
                }
            }
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    fun bulkSetSolved(ids: Set<String>, solved: Boolean): Int {
        if (ids.isEmpty()) return 0
        var count = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            for (i in doubts.indices) {
                val cur = doubts[i]
                if (!ids.contains(cur.id)) continue
                if (cur.resolved != solved || cur.isSolved != solved) {
                    doubts[i] = cur.copy(resolved = solved, isSolved = solved)
                    count++
                }
            }
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    fun bulkSoftDeleteDoubts(ids: Set<String>): List<String> {
        if (ids.isEmpty()) return emptyList()
        val trashedIds = mutableListOf<String>()
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (loadFailedOnExistingData) return emptyList()
            val prevSnapshot = doubts.toList()
            for (i in doubts.indices) {
                val cur = doubts[i]
                if (!ids.contains(cur.id) || cur.trashed) continue
                doubts[i] = cur.copy(trashed = true, trashedAt = now)
                trashedIds.add(cur.id)
            }
            if (trashedIds.isNotEmpty() && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return emptyList()
            }
        }
        if (trashedIds.isNotEmpty()) notifyListeners()
        return trashedIds
    }

    fun bulkRestoreDoubts(ids: Collection<String>): Int {
        if (ids.isEmpty()) return 0
        val idSet = ids.toSet()
        var count = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            for (i in doubts.indices) {
                val cur = doubts[i]
                if (!idSet.contains(cur.id)) continue
                if (cur.trashed || cur.trashedAt != null) {
                    doubts[i] = cur.copy(trashed = false, trashedAt = null)
                    count++
                }
            }
            if (count > 0 && !saveToDiskLocked()) {
                doubts.clear()
                doubts.addAll(prevSnapshot)
                return 0
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    fun bulkDeleteDoubts(ids: Set<String>): Int {
        if (ids.isEmpty()) return 0
        var count = 0
        val pathsToDelete = mutableListOf<String>()
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            val iterator = doubts.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (ids.contains(item.id)) {
                    item.imagePath?.let { pathsToDelete.add(it) }
                    iterator.remove()
                    count++
                }
            }
            if (count > 0) {
                if (!saveToDiskLocked()) {
                    doubts.clear()
                    doubts.addAll(prevSnapshot)
                    return 0
                }
                if (pathsToDelete.isNotEmpty()) {
                    deleteCaptureFilesLocked(pathsToDelete)
                }
            }
        }
        if (count > 0) notifyListeners()
        return count
    }

    fun countVaultedInSession(dateIso: String, sessionId: String?): Int {
        synchronized(lock) {
            var count = 0
            for (item in doubts) {
                if (item.trashed) continue
                if (item.isDirectVaultNote && item.isVaulted) continue
                if (effectiveDateIso(item) == dateIso && matchesSessionLocked(item, sessionId) && item.isVaulted) {
                    count++
                }
            }
            return count
        }
    }

    fun deleteSessionDoubts(dateIso: String, sessionId: String?, skipVaulted: Boolean = false): Int {
        var count = 0
        val pathsToDelete = mutableListOf<String>()
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            val iterator = doubts.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item.trashed) continue
                if (item.isDirectVaultNote && item.isVaulted) continue
                if (effectiveDateIso(item) == dateIso && matchesSessionLocked(item, sessionId)) {
                    if (skipVaulted && item.isVaulted) {
                        continue
                    }
                    item.imagePath?.let { pathsToDelete.add(it) }
                    iterator.remove()
                    count++
                }
            }
            if (count > 0) {
                if (!saveToDiskLocked()) {
                    doubts.clear()
                    doubts.addAll(prevSnapshot)
                    return 0
                }
                if (pathsToDelete.isNotEmpty()) {
                    deleteCaptureFilesLocked(pathsToDelete)
                }
            }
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
            if (loadFailedOnExistingData) return 0
            val prevSnapshot = doubts.toList()
            val iterator = doubts.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                // Vaulted and already-trashed items are immune to auto-delete/expiry purging
                // (trashed items obey trashAutoDeleteMode instead).
                if (item.isVaulted || item.trashed) continue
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
                if (!saveToDiskLocked()) {
                    doubts.clear()
                    doubts.addAll(prevSnapshot)
                    return 0
                }
                if (pathsToDelete.isNotEmpty()) {
                    deleteCaptureFilesLocked(pathsToDelete)
                }
            }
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

    fun exportBackupV2Json(vaultRepo: VaultRepository): String {
        val doubtsArr = synchronized(lock) { buildJsonArrayLocked() }
        val vaultObj = vaultRepo.exportAsJsonObject()
        return JSONObject().apply {
            put("backupVersion", 2)
            put("exportedAtMillis", System.currentTimeMillis())
            put("doubts", doubtsArr)
            put("vault", vaultObj)
        }.toString(2)
    }

    fun importBackupJson(rawJson: String, vaultRepo: VaultRepository): BackupImportResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) throw IllegalArgumentException("Backup file is empty")

        val doubtsArr: JSONArray
        val vaultObj: JSONObject?
        if (trimmed.startsWith("{")) {
            val root = JSONObject(trimmed)
            doubtsArr = root.optJSONArray("doubts")
                ?: throw IllegalArgumentException("Missing \"doubts\" array in backup JSON")
            vaultObj = if (root.has("vault") && !root.isNull("vault")) {
                root.optJSONObject("vault")
                    ?: throw IllegalArgumentException("Invalid \"vault\" section in backup JSON")
            } else {
                null
            }
        } else if (trimmed.startsWith("[")) {
            doubtsArr = JSONArray(trimmed)
            vaultObj = null
        } else {
            throw IllegalArgumentException("Unsupported JSON format")
        }

        // Stage and validate Vault data and every doubt record BEFORE mutating any repository.
        vaultRepo.validateImportJson(vaultObj)
        val parsedItems = ArrayList<DoubtItem>(doubtsArr.length())
        var missingImagesCount = 0
        for (i in 0 until doubtsArr.length()) {
            val obj = doubtsArr.optJSONObject(i)
                ?: throw IllegalArgumentException("Invalid doubt entry at index $i")
            val hadRawImage = obj.has("imagePath") && !obj.isNull("imagePath") &&
                obj.optString("imagePath").isNotBlank()
            val parsed = parseDoubtJson(obj, validateLocalImageExists = true)
            if (hadRawImage && parsed.imagePath == null) {
                missingImagesCount++
            }
            parsedItems.add(parsed)
        }

        var importedSubs = 0
        var importedChs = 0
        var importedDoubts = 0
        var skippedDuplicates = 0
        var vaultChanged = false

        synchronized(lock) {
            if (loadFailedOnExistingData) {
                throw IllegalStateException(
                    lastLoadError ?: "Cannot restore backup while doubts.json failed to load"
                )
            }
            if (vaultRepo.isReadOnly) {
                throw IllegalStateException(
                    vaultRepo.lastLoadError ?: "Cannot restore backup while vault_folders.json failed to load"
                )
            }

            val existingIds = doubts.map { it.id }.toMutableSet()
            val existingCodes = doubts
                .mapNotNull { it.shortCode.trim().takeIf(String::isNotEmpty)?.lowercase(Locale.ROOT) }
                .toMutableSet()

            var nextShortCodeCandidate = refPrefs.getInt(KEY_NEXT_SHORT_CODE, 1).coerceAtLeast(1)
            val maxExistingCode = doubts.mapNotNull { DoubtItem.parseShortCodeNumber(it.shortCode) }.maxOrNull() ?: 0
            if (maxExistingCode >= nextShortCodeCandidate) {
                nextShortCodeCandidate = maxExistingCode + 1
            }
            val initialShortCodeCounter = refPrefs.getInt(KEY_NEXT_SHORT_CODE, 1)

            val stagedNewItems = mutableListOf<DoubtItem>()
            for (item in parsedItems) {
                if (!existingIds.add(item.id)) {
                    skippedDuplicates++
                    continue
                }
                val candidateCode = item.shortCode.trim()
                val finalItem = if (candidateCode.isBlank() ||
                    !existingCodes.add(candidateCode.lowercase(Locale.ROOT))
                ) {
                    var fresh: String
                    do {
                        fresh = DoubtItem.formatShortCode(nextShortCodeCandidate++)
                    } while (!existingCodes.add(fresh.lowercase(Locale.ROOT)))
                    item.copy(shortCode = fresh)
                } else {
                    val parsedNum = DoubtItem.parseShortCodeNumber(candidateCode)
                    if (parsedNum != null && parsedNum >= nextShortCodeCandidate) {
                        nextShortCodeCandidate = parsedNum + 1
                    }
                    item
                }
                stagedNewItems.add(finalItem)
            }

            val referencedFolders = stagedNewItems
                .filter { it.isVaulted && !it.vaultSubjectId.isNullOrBlank() }
                .map { Triple(it.vaultSubjectId!!, it.vaultChapterId, it.subject) }

            val stagedVault = vaultRepo.stageImportLocked(vaultObj, referencedFolders)
            val chapterSubjectById = stagedVault.nextChapters.associate { it.id to it.subjectId }
            val normalizedNewItems = stagedNewItems.map { item ->
                if (item.isVaulted && !item.vaultChapterId.isNullOrBlank()) {
                    val actualSubjectId = chapterSubjectById[item.vaultChapterId]
                    if (actualSubjectId != null && actualSubjectId != item.vaultSubjectId) {
                        item.copy(vaultSubjectId = actualSubjectId)
                    } else {
                        item
                    }
                } else {
                    item
                }
            }

            val stagedAllDoubts = ArrayList<DoubtItem>(doubts.size + normalizedNewItems.size).apply {
                addAll(doubts)
                addAll(normalizedNewItems)
            }

            if (stagedVault.changed || normalizedNewItems.isNotEmpty()) {
                val vaultPayload = vaultRepo.serializeState(stagedVault.nextSubjects, stagedVault.nextChapters)
                val doubtsPayload = buildJsonArrayFrom(stagedAllDoubts).toString()

                AtomicJsonStore.BackupTransaction.commitTwoFiles(
                    baseDir = appContext.filesDir,
                    vaultFile = vaultRepo.storageFileRef(),
                    vaultPayload = vaultPayload,
                    doubtsFile = storageFile,
                    doubtsPayload = doubtsPayload
                )

                vaultRepo.applyStagedImportLocked(stagedVault)
                vaultChanged = stagedVault.changed
                importedSubs = stagedVault.importedSubjects
                importedChs = stagedVault.importedChapters

                if (normalizedNewItems.isNotEmpty()) {
                    doubts.addAll(normalizedNewItems)
                    importedDoubts = normalizedNewItems.size
                    if (nextShortCodeCandidate != initialShortCodeCounter) {
                        refPrefs.edit().putInt(KEY_NEXT_SHORT_CODE, nextShortCodeCandidate).commit()
                    }
                }
                lastWriteError = null
            }
        }
        if (vaultChanged) {
            vaultRepo.notifyListenersExternal()
        }
        if (importedDoubts > 0) {
            notifyListeners()
        }
        return BackupImportResult(
            importedDoubts = importedDoubts,
            importedSubjects = importedSubs,
            importedChapters = importedChs,
            skippedDuplicates = skippedDuplicates,
            missingImagesCount = missingImagesCount
        )
    }

    private fun isSyntheticSectionId(sid: String?): Boolean {
        if (sid.isNullOrBlank()) return false
        return sid.startsWith(SessionPrefs.QUICK_SECTION_ID_PREFIX) ||
            sid.startsWith(SessionPrefs.CUSTOM_SECTION_ID_PREFIX)
    }

    private fun isGeneralItem(item: DoubtItem): Boolean {
        val itemSid = item.sessionId?.takeIf { it.isNotBlank() } ?: return true
        if (isSyntheticSectionId(itemSid)) return false
        val start = item.sessionStartMillis
        val end = item.sessionEndMillis
        val hasTimedWindow = start != null && end != null && start > 0L && end > 0L
        return !hasTimedWindow
    }

    private fun matchesSessionLocked(item: DoubtItem, sessionId: String?): Boolean {
        val itemSid = item.sessionId?.takeIf { it.isNotBlank() }
        val itemIsGeneral = isGeneralItem(item)
        return if (sessionId == null) {
            itemIsGeneral
        } else {
            !itemIsGeneral && itemSid == sessionId
        }
    }

    fun getEffectiveDateIso(item: DoubtItem): String = effectiveDateIso(item)

    private fun effectiveDateIso(item: DoubtItem): String {
        val sid = item.sessionId?.takeIf { it.isNotBlank() }
        val start = item.sessionStartMillis
        val end = item.sessionEndMillis
        if (
            sid != null &&
            !isSyntheticSectionId(sid) &&
            start != null && end != null && start > 0L && end > 0L
        ) {
            return try {
                Instant.ofEpochMilli(start)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                    .toString()
            } catch (_: Exception) {
                item.dateIso
            }
        }
        return item.dateIso
    }

    private fun capturesDirCanonicalPrefix(): String {
        val dirCanonical = try {
            capturesDir.canonicalPath
        } catch (_: Exception) {
            capturesDir.absolutePath
        }
        return if (dirCanonical.endsWith(File.separator)) {
            dirCanonical
        } else {
            dirCanonical + File.separator
        }
    }

    private fun isInsideCapturesDir(file: File, dirPrefix: String = capturesDirCanonicalPrefix()): Boolean {
        return try {
            file.canonicalPath.startsWith(dirPrefix)
        } catch (_: Exception) {
            false
        }
    }

    fun getStorageStats(): StorageStats {
        val referencedCanonicalPaths = synchronized(lock) {
            doubts.mapNotNull { it.imagePath?.takeIf(String::isNotBlank) }
                .mapNotNull { path ->
                    runCatching { File(path).canonicalPath }.getOrNull()
                }
                .toSet()
        }
        if (!capturesDir.exists()) {
            return StorageStats(0, 0L, 0, 0L)
        }
        val dirPrefix = capturesDirCanonicalPrefix()
        var screenshotCount = 0
        var totalBytes = 0L
        var orphanCount = 0
        var orphanBytes = 0L
        val files = capturesDir.listFiles() ?: return StorageStats(0, 0L, 0, 0L)
        for (file in files) {
            if (!file.isFile || !isInsideCapturesDir(file, dirPrefix)) continue
            val size = file.length().coerceAtLeast(0L)
            val canonical = runCatching { file.canonicalPath }.getOrNull() ?: continue
            totalBytes += size
            if (canonical in referencedCanonicalPaths) {
                screenshotCount++
            } else {
                orphanCount++
                orphanBytes += size
            }
        }
        return StorageStats(
            screenshotCount = screenshotCount,
            totalBytes = totalBytes,
            orphanFileCount = orphanCount,
            orphanBytes = orphanBytes
        )
    }

    /**
     * Copy-on-write helper for screenshot edits (rotate/crop).
     * Returns the item's existing imagePath when only 1 item (active or trashed) references the file;
     * if 2+ items share it, copies to a new unique file inside capturesDir, updates only [itemId],
     * persists the change, and returns the new path.
     */
    fun getWritableImagePath(itemId: String): String? {
        var changed = false
        val resultPath: String? = synchronized(lock) {
            if (loadFailedOnExistingData) return null
            val idx = doubts.indexOfFirst { it.id == itemId }
            if (idx < 0) return null
            val target = doubts[idx]
            val currentPath = target.imagePath?.takeIf { it.isNotBlank() } ?: return null
            val srcFile = File(currentPath)
            if (!srcFile.exists()) return null
            val targetCanonical = runCatching { srcFile.canonicalPath }.getOrNull() ?: return null
            val refCount = doubts.count { item ->
                val p = item.imagePath?.takeIf(String::isNotBlank) ?: return@count false
                val c = runCatching { File(p).canonicalPath }.getOrNull() ?: return@count false
                c == targetCanonical
            }
            if (refCount <= 1) {
                return currentPath
            }
            val dir = capturesDir()
            val ext = srcFile.extension.takeIf { it.isNotBlank() } ?: "jpg"
            val newFile = File(
                dir,
                "edit_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.$ext"
            )
            val tmpFile = File(dir, "${newFile.name}.tmp")
            try {
                srcFile.copyTo(tmpFile, overwrite = true)
                if (!tmpFile.renameTo(newFile)) {
                    tmpFile.copyTo(newFile, overwrite = true)
                    tmpFile.delete()
                }
                if (!newFile.exists() || newFile.length() <= 0L) {
                    runCatching { tmpFile.delete() }
                    runCatching { newFile.delete() }
                    return null
                }
                doubts[idx] = target.copy(imagePath = newFile.absolutePath)
                if (!saveToDiskLocked()) {
                    doubts[idx] = target
                    runCatching { newFile.delete() }
                    return null
                }
                changed = true
                newFile.absolutePath
            } catch (e: Exception) {
                Log.e(TAG, "Failed to copy shared screenshot for CoW edit: $currentPath", e)
                runCatching { tmpFile.delete() }
                runCatching { newFile.delete() }
                null
            }
        }
        if (changed) {
            notifyListeners()
        }
        return resultPath
    }

    fun cleanOrphanCaptureFiles(): Int {
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0
            if (!capturesDir.exists()) return 0
            val dirPrefix = capturesDirCanonicalPrefix()
            val referencedCanonicalPaths = doubts
                .mapNotNull { it.imagePath?.takeIf(String::isNotBlank) }
                .mapNotNull { path ->
                    runCatching { File(path).canonicalPath }.getOrNull()
                }
                .toSet()
            val files = capturesDir.listFiles() ?: return 0
            var deletedCount = 0
            for (file in files) {
                if (!file.isFile || !isInsideCapturesDir(file, dirPrefix)) continue
                val canonical = runCatching { file.canonicalPath }.getOrNull() ?: continue
                if (canonical !in referencedCanonicalPaths && file.delete()) {
                    deletedCount++
                }
            }
            return deletedCount
        }
    }

    private fun deleteCaptureFilesLocked(paths: List<String>) {
        if (paths.isEmpty()) return
        val dirPrefix = capturesDirCanonicalPrefix()
        val referencedCanonicalPaths = doubts
            .mapNotNull { it.imagePath?.takeIf(String::isNotBlank) }
            .mapNotNull { path -> runCatching { File(path).canonicalPath }.getOrNull() }
            .toSet()
        val deletedCanonical = mutableSetOf<String>()
        for (path in paths) {
            try {
                val file = File(path)
                val canonical = runCatching { file.canonicalPath }.getOrNull() ?: continue
                if (canonical in referencedCanonicalPaths) continue
                if (!deletedCanonical.add(canonical)) continue
                if (isInsideCapturesDir(file, dirPrefix) && file.exists()) {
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

    private fun computeNextNumberForSessionLocked(dateIso: String, sessionId: String?): Int {
        val cleanSid = sessionId?.takeIf { it.isNotBlank() }
        val sessionItems = doubts.filter {
            !it.trashed &&
                !(it.isDirectVaultNote && it.isVaulted) &&
                matchesSessionLocked(it, cleanSid) &&
                (cleanSid != null || effectiveDateIso(it) == dateIso)
        }
        val regex = Regex("^Doubt\\s+(\\d+)$", RegexOption.IGNORE_CASE)
        val maxExplicit = sessionItems.mapNotNull { item ->
            regex.find(item.title.trim())?.groupValues?.getOrNull(1)?.toIntOrNull()
        }.maxOrNull() ?: 0
        return maxOf(sessionItems.size, maxExplicit) + 1
    }

    private fun computeNextCaptureNumberForSessionLocked(dateIso: String, sessionId: String?): Int {
        val cleanSid = sessionId?.takeIf { it.isNotBlank() }
        val sessionCaptures = doubts.filter {
            !it.trashed &&
                !(it.isDirectVaultNote && it.isVaulted) &&
                !it.imagePath.isNullOrBlank() &&
                matchesSessionLocked(it, cleanSid) &&
                (cleanSid != null || effectiveDateIso(it) == dateIso)
        }
        val regex = Regex("#(\\d+)")
        val maxExplicit = sessionCaptures.mapNotNull { item ->
            val src = item.questionLabel ?: item.title
            regex.find(src)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }.maxOrNull() ?: 0
        return maxOf(sessionCaptures.size, maxExplicit) + 1
    }

    private fun computeNextNumberForDateLocked(dateIso: String): Int {
        val dayItems = doubts.filter { !it.trashed && it.dateIso == dateIso }
        val regex = Regex("^Doubt\\s+(\\d+)$", RegexOption.IGNORE_CASE)
        val maxExplicit = dayItems.mapNotNull { item ->
            regex.find(item.title.trim())?.groupValues?.getOrNull(1)?.toIntOrNull()
        }.maxOrNull() ?: 0
        return maxOf(dayItems.size, maxExplicit) + 1
    }

    private fun computeNextCaptureNumberForDateLocked(dateIso: String): Int {
        val dayCaptures = doubts.filter {
            !it.trashed && it.dateIso == dateIso && !it.imagePath.isNullOrBlank()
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
            lastLoadError = null
            lastLoadWarning = null
            lastWriteError = null
            loadFailedOnExistingData = false
            val recovery = AtomicJsonStore.BackupTransaction.recoverIfNeeded(appContext.filesDir)
            if (recovery.uncertain) {
                lastLoadError = recovery.warning ?: "Incomplete backup recovery — storage opened read-only"
                lastLoadWarning = lastLoadError
                loadFailedOnExistingData = true
                Log.e(TAG, lastLoadError!!)
                return
            }
            if (!recovery.warning.isNullOrBlank()) {
                lastLoadWarning = recovery.warning
                Log.w(TAG, recovery.warning)
            }
            if (!storageFile.exists()) return
            try {
                val raw = storageFile.readText()
                if (raw.isBlank()) return
                val arr = JSONArray(raw)
                var skippedEntries = 0
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i)
                    if (obj == null) {
                        skippedEntries++
                        continue
                    }
                    doubts.add(parseDoubtJson(obj, validateLocalImageExists = false))
                }
                val bak = if (skippedEntries > 0) {
                    AtomicJsonStore.preserveCorruptBackup(storageFile)
                } else {
                    null
                }
                if (skippedEntries > 0) {
                    if (bak == null) {
                        lastLoadError = "Could not back up malformed doubts.json; opened read-only to preserve original file"
                        lastLoadWarning = "Skipped $skippedEntries malformed doubt entr${if (skippedEntries == 1) "y" else "ies"}; backup failed — opened read-only to preserve original file"
                        loadFailedOnExistingData = true
                        Log.w(TAG, lastLoadWarning!!)
                    } else {
                        lastLoadWarning = "Skipped $skippedEntries malformed doubt entr${if (skippedEntries == 1) "y" else "ies"} (backup saved as ${bak.name})"
                        Log.w(TAG, lastLoadWarning!!)
                    }
                }
                if (shouldRunAutoBackfill(skippedEntries, bak)) {
                    backfillMissingShortCodesLocked()
                }
                Unit
            } catch (e: Exception) {
                lastLoadError = e.message ?: "Could not read doubts.json"
                loadFailedOnExistingData = true
                Log.e(TAG, "Failed to load doubts.json; preserving existing file on disk", e)
            }
        }
    }

    private fun backfillMissingShortCodesLocked() {
        if (doubts.isEmpty()) return
        val maxExisting = doubts.mapNotNull { DoubtItem.parseShortCodeNumber(it.shortCode) }.maxOrNull() ?: 0
        val storedCounter = refPrefs.getInt(KEY_NEXT_SHORT_CODE, 1).coerceAtLeast(1)
        var nextNum = maxOf(storedCounter, maxExisting + 1)

        val seenCodes = mutableSetOf<String>()
        val orderedIndices = doubts.indices.sortedBy { doubts[it].createdAtMillis }
        val prevSnapshot = doubts.toList()
        var changed = false

        for (idx in orderedIndices) {
            val item = doubts[idx]
            val existingCode = item.shortCode.trim()
            val key = existingCode.lowercase(Locale.ROOT)
            if (existingCode.isNotEmpty() && seenCodes.add(key)) {
                continue
            }
            val assigned = DoubtItem.formatShortCode(nextNum++)
            seenCodes.add(assigned.lowercase(Locale.ROOT))
            doubts[idx] = item.copy(shortCode = assigned)
            changed = true
        }

        if (changed) {
            if (saveToDiskLocked()) {
                commitShortCodeCounterLocked(nextNum)
            } else {
                doubts.clear()
                doubts.addAll(prevSnapshot)
            }
        } else if (nextNum != storedCounter) {
            commitShortCodeCounterLocked(nextNum)
        }
    }

    private fun parseDoubtJson(obj: JSONObject, validateLocalImageExists: Boolean): DoubtItem {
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
        val rawImagePath = if (obj.has("imagePath") && !obj.isNull("imagePath")) {
            obj.optString("imagePath").takeIf { it.isNotBlank() }
        } else {
            null
        }
        val imagePath = if (validateLocalImageExists && rawImagePath != null) {
            val file = File(rawImagePath)
            if (file.exists() && isInsideCapturesDir(file)) rawImagePath else null
        } else {
            rawImagePath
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
        val vaultSubjectId = if (obj.has("vaultSubjectId") && !obj.isNull("vaultSubjectId")) {
            obj.optString("vaultSubjectId").takeIf { it.isNotBlank() }
        } else {
            null
        }
        val vaultChapterId = if (obj.has("vaultChapterId") && !obj.isNull("vaultChapterId")) {
            obj.optString("vaultChapterId").takeIf { it.isNotBlank() }
        } else {
            null
        }
        val isVaulted = obj.optBoolean("isVaulted", false) &&
            !vaultSubjectId.isNullOrBlank()
        val isDirectVaultNote = isVaulted && obj.optBoolean("isDirectVaultNote", false)
        val tagsArr = obj.optJSONArray("tags")
        val loadedTags = if (tagsArr != null) {
            val rawList = mutableListOf<String>()
            for (t in 0 until tagsArr.length()) {
                val tag = tagsArr.optString(t)
                if (tag.isNotBlank()) rawList.add(tag)
            }
            DoubtItem.normalizeTags(rawList)
        } else {
            emptyList()
        }

        val trashed = obj.optBoolean("trashed", false)
        val trashedAt = if (trashed && obj.has("trashedAt") && !obj.isNull("trashedAt")) {
            obj.optLong("trashedAt").takeIf { it > 0L }
        } else {
            null
        }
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
            id = obj.optString("id").takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString(),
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
            solutionText = solutionText
        )
    }

    private fun buildJsonArrayLocked(): JSONArray = buildJsonArrayFrom(doubts)

    private fun buildJsonArrayFrom(items: List<DoubtItem>): JSONArray {
        val arr = JSONArray()
        for (item in items) {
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
            }
            arr.put(obj)
        }
        return arr
    }

    private fun saveToDiskLocked(): Boolean {
        if (loadFailedOnExistingData) {
            lastWriteError = lastLoadError ?: "Storage is read-only"
            Log.w(TAG, "Skipping write to doubts.json to preserve unreadable existing file")
            return false
        }
        return try {
            val payload = buildJsonArrayLocked().toString()
            AtomicJsonStore.writeAtomically(storageFile, payload)
            lastWriteError = null
            true
        } catch (e: Exception) {
            lastWriteError = e.message ?: "Failed to write doubts.json"
            Log.e(TAG, "Failed to save doubts.json", e)
            false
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
        private const val TAG = "DoubtRepository"
        const val CAPTURES_DIR_NAME = "doubt_captures"
        private const val REF_PREFS_NAME = "doubt_bubble_ref_prefs"
        private const val KEY_NEXT_SHORT_CODE = "next_short_code_number"

        @Volatile
        private var instance: DoubtRepository? = null

        /**
         * Unified deduplication helper for aggregated Vault views (subjects, parent folder trees,
         * overview counts, and Play/Revise queues). Never deletes or alters stored user data.
         *
         * Rules (scoped per `vaultSubjectId` among non-trashed items):
         * 1. Existing `imagePath` deduplication: keeps a single canonical item when multiple items
         *    in the same subject share the same non-blank `imagePath` (preferring non-copy,
         *    DOUBT/SKIPPED_OR over NOTE, earliest `createdAtMillis`).
         * 2. Text-only copied NOTE deduplication: excludes a `NOTE` with `isCopy == true` and no image
         *    when another non-trashed item in the same `vaultSubjectId` has `type == DOUBT` (or a
         *    non-blank `imagePath`) with the same `DoubtItem.normalizeQuestionTitle(title)`.
         *    Unrelated non-copy notes sharing a title are always preserved.
         */
        fun deduplicateAggregatedItems(items: List<DoubtItem>): List<DoubtItem> {
            val active = items.filterNot { it.trashed }
            if (active.size <= 1) return active

            val canonicalTitleKeys = mutableSetOf<Pair<String, String>>()
            val bestByImagePath = mutableMapOf<Pair<String, String>, DoubtItem>()

            for (item in active) {
                val subjectKey = item.vaultSubjectId?.trim().orEmpty()
                val hasImage = !item.imagePath.isNullOrBlank()
                if (item.category == DoubtItem.CATEGORY_DOUBT || hasImage) {
                    val normTitle = DoubtItem.normalizeQuestionTitle(item.title)
                    if (normTitle.isNotEmpty()) {
                        canonicalTitleKeys.add(subjectKey to normTitle)
                    }
                }
                if (hasImage) {
                    val imgKey = subjectKey to item.imagePath!!.trim()
                    val existing = bestByImagePath[imgKey]
                    if (existing == null || isBetterCanonical(item, existing)) {
                        bestByImagePath[imgKey] = item
                    }
                }
            }

            val canonicalIdsByImage = bestByImagePath.values.mapTo(mutableSetOf()) { it.id }

            return active.filter { item ->
                val subjectKey = item.vaultSubjectId?.trim().orEmpty()
                val hasImage = !item.imagePath.isNullOrBlank()
                if (hasImage && item.id !in canonicalIdsByImage) {
                    return@filter false
                }
                if (item.category == DoubtItem.CATEGORY_NOTE && !hasImage && item.isCopy) {
                    val normTitle = DoubtItem.normalizeQuestionTitle(item.title)
                    if (normTitle.isNotEmpty() && (subjectKey to normTitle) in canonicalTitleKeys) {
                        return@filter false
                    }
                }
                true
            }
        }

        private fun isBetterCanonical(candidate: DoubtItem, current: DoubtItem): Boolean {
            if (candidate.isCopy != current.isCopy) return !candidate.isCopy
            val candHasImage = !candidate.imagePath.isNullOrBlank()
            val curHasImage = !current.imagePath.isNullOrBlank()
            if (candHasImage != curHasImage) return candHasImage
            val candRank = categoryPriority(candidate.category)
            val curRank = categoryPriority(current.category)
            if (candRank != curRank) return candRank > curRank
            return candidate.createdAtMillis < current.createdAtMillis
        }

        private fun categoryPriority(category: String): Int = when (category) {
            DoubtItem.CATEGORY_DOUBT -> 2
            DoubtItem.CATEGORY_SKIPPED_OR -> 1
            else -> 0
        }

        internal fun shouldRunAutoBackfill(skippedEntries: Int, backupFile: File?): Boolean =
            skippedEntries == 0 || backupFile != null

        fun getInstance(context: Context): DoubtRepository {
            return instance ?: synchronized(this) {
                instance ?: DoubtRepository(context.applicationContext).also { instance = it }
            }
        }
    }
}
