package com.romit.doubtbubble.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.romit.doubtbubble.model.VaultChapter
import com.romit.doubtbubble.model.VaultSubject
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class VaultRepository private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val storageFile = File(appContext.filesDir, STORAGE_FILE_NAME)
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = RepoLock.LOCK
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    private val subjects = mutableListOf<VaultSubject>()
    private val chapters = mutableListOf<VaultChapter>()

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

    internal fun storageFileRef(): File = storageFile

    internal fun baseDirRef(): File = appContext.filesDir

    init {
        loadFromDisk()
    }

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    var lastUsedSubjectId: String?
        get() = prefs.getString(KEY_LAST_SUBJECT_ID, null)?.takeIf { it.isNotBlank() }
        private set(value) {
            prefs.edit().putString(KEY_LAST_SUBJECT_ID, value).apply()
        }

    var lastUsedChapterId: String?
        get() = prefs.getString(KEY_LAST_CHAPTER_ID, null)?.takeIf { it.isNotBlank() }
        private set(value) {
            prefs.edit().putString(KEY_LAST_CHAPTER_ID, value).apply()
        }

    fun recordLastUsed(subjectId: String, chapterId: String?) {
        lastUsedSubjectId = subjectId
        lastUsedChapterId = chapterId?.takeIf { it.isNotBlank() }
    }

    fun getSubjects(): List<VaultSubject> {
        synchronized(lock) {
            return subjects.sortedWith(
                compareBy<VaultSubject> { it.sortOrder }.thenBy { it.createdAtMillis }
            )
        }
    }

    fun getChapters(subjectId: String): List<VaultChapter> {
        synchronized(lock) {
            return chapters
                .filter { it.subjectId == subjectId }
                .sortedWith(
                    compareBy<VaultChapter> { it.sortOrder }.thenBy { it.createdAtMillis }
                )
        }
    }

    /**
     * Returns direct child folders under a subject (when [parentChapterId] is null)
     * or under a parent folder (when [parentChapterId] is non-null).
     * Folders whose stored parentChapterId is missing, cross-subject, or cyclic are safely
     * treated as root children of their subject so no folder can ever be hidden or lost.
     */
    fun getChildChapters(subjectId: String, parentChapterId: String?): List<VaultChapter> {
        val targetParent = parentChapterId?.takeIf { it.isNotBlank() }
        synchronized(lock) {
            return chapters
                .filter { it.subjectId == subjectId && effectiveParentIdLocked(it) == targetParent }
                .sortedWith(
                    compareBy<VaultChapter> { it.sortOrder }.thenBy { it.createdAtMillis }
                )
        }
    }

    fun getEffectiveParentId(chapterId: String?): String? {
        if (chapterId.isNullOrBlank()) return null
        synchronized(lock) {
            val ch = chapters.firstOrNull { it.id == chapterId } ?: return null
            return effectiveParentIdLocked(ch)
        }
    }

    /**
     * Returns ordered ancestor chain from root chapter under the subject down to [chapterId] inclusive.
     * Cycle-safe via visited tracking for unlimited nesting depth.
     */
    fun getChapterAncestors(chapterId: String?): List<VaultChapter> {
        if (chapterId.isNullOrBlank()) return emptyList()
        synchronized(lock) {
            val byId = chapters.associateBy { it.id }
            val start = byId[chapterId] ?: return emptyList()
            val chain = mutableListOf<VaultChapter>()
            val visited = mutableSetOf<String>()
            var cur: VaultChapter? = start
            while (cur != null && visited.add(cur.id)) {
                chain.add(cur)
                val parentId = cur.parentChapterId?.takeIf { it.isNotBlank() } ?: break
                val parent = byId[parentId]
                if (parent == null || parent.subjectId != start.subjectId) break
                cur = parent
            }
            chain.reverse()
            return chain
        }
    }

    fun getBreadcrumbNames(subjectId: String?, chapterId: String?): List<String> {
        if (subjectId.isNullOrBlank()) return emptyList()
        synchronized(lock) {
            val subject = subjects.firstOrNull { it.id == subjectId } ?: return emptyList()
            val result = mutableListOf(subject.name)
            if (!chapterId.isNullOrBlank()) {
                val byId = chapters.associateBy { it.id }
                val start = byId[chapterId]
                if (start != null && start.subjectId == subject.id) {
                    val chain = mutableListOf<String>()
                    val visited = mutableSetOf<String>()
                    var cur: VaultChapter? = start
                    while (cur != null && visited.add(cur.id)) {
                        chain.add(cur.name)
                        val parentId = cur.parentChapterId?.takeIf { it.isNotBlank() } ?: break
                        val parent = byId[parentId]
                        if (parent == null || parent.subjectId != subject.id) break
                        cur = parent
                    }
                    chain.reverse()
                    result.addAll(chain)
                }
            }
            return result
        }
    }

    fun formatBreadcrumbPath(subjectId: String?, chapterId: String?): String {
        return getBreadcrumbNames(subjectId, chapterId).joinToString(" → ")
    }

    /**
     * Iterative cycle-safe descendant lookup supporting unlimited nesting depth.
     */
    fun getDescendantChapterIds(chapterId: String, includeSelf: Boolean = true): Set<String> {
        if (chapterId.isBlank()) return emptySet()
        synchronized(lock) {
            val root = chapters.firstOrNull { it.id == chapterId } ?: return emptySet()
            val childrenByParent = mutableMapOf<String, MutableList<VaultChapter>>()
            for (ch in chapters) {
                if (ch.subjectId != root.subjectId) continue
                val effParent = effectiveParentIdLocked(ch) ?: continue
                childrenByParent.getOrPut(effParent) { mutableListOf() }.add(ch)
            }
            val result = linkedSetOf<String>()
            val queue = ArrayDeque<String>()
            val visited = mutableSetOf<String>()
            visited.add(root.id)
            queue.addLast(root.id)
            if (includeSelf) result.add(root.id)
            while (queue.isNotEmpty()) {
                val curId = queue.removeFirst()
                val kids = childrenByParent[curId] ?: continue
                for (kid in kids) {
                    if (visited.add(kid.id)) {
                        result.add(kid.id)
                        queue.addLast(kid.id)
                    }
                }
            }
            return result
        }
    }

    fun getAllChapters(): List<VaultChapter> {
        synchronized(lock) {
            return chapters.toList()
        }
    }

    fun getSubjectById(id: String?): VaultSubject? {
        if (id.isNullOrBlank()) return null
        synchronized(lock) {
            return subjects.firstOrNull { it.id == id }
        }
    }

    fun getChapterById(id: String?): VaultChapter? {
        if (id.isNullOrBlank()) return null
        synchronized(lock) {
            return chapters.firstOrNull { it.id == id }
        }
    }

    fun findSubjectByName(name: String): VaultSubject? {
        val clean = sanitizeName(name)
        if (clean.isEmpty()) return null
        synchronized(lock) {
            return subjects.firstOrNull { it.name.equals(clean, ignoreCase = true) }
        }
    }

    fun findChapterByName(subjectId: String, name: String): VaultChapter? {
        return findChildChapterByName(subjectId, parentChapterId = null, name = name)
    }

    fun findChildChapterByName(
        subjectId: String,
        parentChapterId: String?,
        name: String
    ): VaultChapter? {
        val clean = sanitizeName(name)
        if (clean.isEmpty()) return null
        val targetParent = parentChapterId?.takeIf { it.isNotBlank() }
        synchronized(lock) {
            return chapters.firstOrNull {
                it.subjectId == subjectId &&
                    effectiveParentIdLocked(it) == targetParent &&
                    it.name.equals(clean, ignoreCase = true)
            }
        }
    }

    fun addSubject(name: String, colorHex: String = SUBJECT_COLORS.first()): VaultSubject {
        val cleanName = sanitizeName(name).ifBlank { "Subject" }
        val cleanColor = colorHex.takeIf { it.startsWith("#") && (it.length == 7 || it.length == 9) }
            ?: SUBJECT_COLORS.first()
        val created: VaultSubject
        synchronized(lock) {
            if (loadFailedOnExistingData) {
                throw IllegalStateException(lastLoadError ?: "Vault storage is read-only")
            }
            val nextOrder = (subjects.maxOfOrNull { it.sortOrder } ?: -1) + 1
            created = VaultSubject(
                id = UUID.randomUUID().toString(),
                name = cleanName,
                colorHex = cleanColor,
                sortOrder = nextOrder,
                createdAtMillis = System.currentTimeMillis()
            )
            val prevSize = subjects.size
            subjects.add(created)
            if (!saveToDiskLocked()) {
                subjects.subList(prevSize, subjects.size).clear()
                throw IllegalStateException(lastWriteError ?: "Could not save Vault subject")
            }
        }
        notifyListeners()
        return created
    }

    fun renameSubject(id: String, newName: String, newColorHex: String? = null): Boolean {
        val cleanName = sanitizeName(newName)
        if (cleanName.isEmpty()) return false
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) {
                lastWriteError = lastLoadError ?: "Vault storage is read-only"
                return false
            }
            val idx = subjects.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val cur = subjects[idx]
                val nextColor = newColorHex?.takeIf { it.startsWith("#") && (it.length == 7 || it.length == 9) }
                    ?: cur.colorHex
                val next = cur.copy(name = cleanName, colorHex = nextColor)
                if (next != cur) {
                    subjects[idx] = next
                    if (saveToDiskLocked()) {
                        changed = true
                    } else {
                        subjects[idx] = cur
                    }
                } else {
                    lastWriteError = null
                }
            }
        }
        if (changed) notifyListeners()
        return changed
    }

    /**
     * Deletes a subject and all its chapters. Returns removed chapter IDs so callers can
     * un-vault or delete associated DoubtItems cleanly.
     */
    fun deleteSubject(id: String): List<String> {
        val removedChapterIds = mutableListOf<String>()
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) return emptyList()
            val prevSubjects = subjects.toList()
            val prevChapters = chapters.toList()
            val subIter = subjects.iterator()
            while (subIter.hasNext()) {
                if (subIter.next().id == id) {
                    subIter.remove()
                    changed = true
                }
            }
            val chIter = chapters.iterator()
            while (chIter.hasNext()) {
                val ch = chIter.next()
                if (ch.subjectId == id) {
                    removedChapterIds.add(ch.id)
                    chIter.remove()
                    changed = true
                }
            }
            if (changed && !saveToDiskLocked()) {
                subjects.clear()
                subjects.addAll(prevSubjects)
                chapters.clear()
                chapters.addAll(prevChapters)
                return emptyList()
            }
        }
        if (lastUsedSubjectId == id) {
            lastUsedSubjectId = null
            lastUsedChapterId = null
        }
        if (changed) notifyListeners()
        return removedChapterIds
    }

    fun addChapter(
        subjectId: String,
        name: String,
        parentChapterId: String? = null
    ): VaultChapter {
        val cleanName = sanitizeName(name).ifBlank { "Folder" }
        val created: VaultChapter
        synchronized(lock) {
            if (loadFailedOnExistingData) {
                throw IllegalStateException(lastLoadError ?: "Vault storage is read-only")
            }
            val validParent = parentChapterId?.takeIf { it.isNotBlank() }?.let { pid ->
                chapters.firstOrNull { it.id == pid && it.subjectId == subjectId }?.id
            }
            val nextOrder = (chapters
                .filter { it.subjectId == subjectId && effectiveParentIdLocked(it) == validParent }
                .maxOfOrNull { it.sortOrder } ?: -1) + 1
            created = VaultChapter(
                id = UUID.randomUUID().toString(),
                subjectId = subjectId,
                name = cleanName,
                sortOrder = nextOrder,
                createdAtMillis = System.currentTimeMillis(),
                parentChapterId = validParent
            )
            val prevSize = chapters.size
            chapters.add(created)
            if (!saveToDiskLocked()) {
                chapters.subList(prevSize, chapters.size).clear()
                throw IllegalStateException(lastWriteError ?: "Could not save Vault folder")
            }
        }
        notifyListeners()
        return created
    }

    fun renameChapter(id: String, newName: String): Boolean {
        val cleanName = sanitizeName(newName)
        if (cleanName.isEmpty()) return false
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) {
                lastWriteError = lastLoadError ?: "Vault storage is read-only"
                return false
            }
            val idx = chapters.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val cur = chapters[idx]
                if (cur.name != cleanName) {
                    chapters[idx] = cur.copy(name = cleanName)
                    if (saveToDiskLocked()) {
                        changed = true
                    } else {
                        chapters[idx] = cur
                    }
                } else {
                    lastWriteError = null
                }
            }
        }
        if (changed) notifyListeners()
        return changed
    }

    sealed class ChapterUpdateResult {
        data class Success(val chapter: VaultChapter, val movedCrossSubjectIds: Set<String>) : ChapterUpdateResult()
        data object NotFound : ChapterUpdateResult()
        data object ParentNotFound : ChapterUpdateResult()
        data class InvalidRequest(val message: String) : ChapterUpdateResult()
    }

    /**
     * Atomically renames and/or moves a Vault folder (chapter).
     * Guards against self-parenting and cycles. When moved to a different subject,
     * returns all chapter IDs in the moved subtree so DoubtRepository can update their
     * vaultSubjectId under the shared RepoLock.
     */
    fun updateChapter(
        id: String,
        newName: String? = null,
        updateParent: Boolean = false,
        newParentId: String? = null
    ): ChapterUpdateResult {
        val movedSubtreeIds = linkedSetOf<String>()
        var updated: VaultChapter? = null
        var changed = false

        synchronized(lock) {
            if (loadFailedOnExistingData) {
                return ChapterUpdateResult.InvalidRequest(lastLoadError ?: "Vault storage is read-only")
            }
            val prevChapters = chapters.toList()
            val idx = chapters.indexOfFirst { it.id == id }
            if (idx < 0) return ChapterUpdateResult.NotFound
            val cur = chapters[idx]

            val finalName = if (newName != null) {
                val clean = sanitizeName(newName)
                if (clean.isEmpty()) {
                    return ChapterUpdateResult.InvalidRequest("Folder name cannot be empty")
                }
                clean
            } else {
                cur.name
            }

            var targetSubjectId = cur.subjectId
            var targetParentChapterId = cur.parentChapterId

            if (updateParent) {
                val cleanParent = newParentId?.takeIf { it.isNotBlank() }
                if (cleanParent == null) {
                    targetParentChapterId = null
                } else if (cleanParent == cur.id) {
                    return ChapterUpdateResult.InvalidRequest("Cannot move a folder into itself")
                } else {
                    val parentSubject = subjects.firstOrNull { it.id == cleanParent }
                    val parentChapter = chapters.firstOrNull { it.id == cleanParent }
                    when {
                        parentSubject != null -> {
                            targetSubjectId = parentSubject.id
                            targetParentChapterId = null
                        }
                        parentChapter != null -> {
                            val subtree = getDescendantChapterIds(cur.id, includeSelf = true)
                            if (cleanParent in subtree) {
                                return ChapterUpdateResult.InvalidRequest("Cannot move a folder into its own subfolder")
                            }
                            targetSubjectId = parentChapter.subjectId
                            targetParentChapterId = parentChapter.id
                        }
                        else -> return ChapterUpdateResult.ParentNotFound
                    }
                }
            }

            val crossSubject = targetSubjectId != cur.subjectId
            if (crossSubject) {
                movedSubtreeIds.addAll(getDescendantChapterIds(cur.id, includeSelf = true))
            }

            val nextOrder = if (updateParent &&
                (targetSubjectId != cur.subjectId || targetParentChapterId != cur.parentChapterId)
            ) {
                (chapters
                    .filter {
                        it.id != cur.id &&
                            it.subjectId == targetSubjectId &&
                            effectiveParentIdLocked(it) == targetParentChapterId
                    }
                    .maxOfOrNull { it.sortOrder } ?: -1) + 1
            } else {
                cur.sortOrder
            }

            val next = cur.copy(
                subjectId = targetSubjectId,
                name = finalName,
                parentChapterId = targetParentChapterId,
                sortOrder = nextOrder
            )

            if (next != cur) {
                chapters[idx] = next
                changed = true
            }
            if (crossSubject && movedSubtreeIds.isNotEmpty()) {
                for (i in chapters.indices) {
                    val ch = chapters[i]
                    if (ch.id != cur.id && ch.id in movedSubtreeIds && ch.subjectId != targetSubjectId) {
                        chapters[i] = ch.copy(subjectId = targetSubjectId)
                        changed = true
                    }
                }
            }
            if (changed && !saveToDiskLocked()) {
                chapters.clear()
                chapters.addAll(prevChapters)
                return ChapterUpdateResult.InvalidRequest(lastWriteError ?: "Could not save Vault folder")
            }
            updated = next
        }

        if (changed) notifyListeners()
        return ChapterUpdateResult.Success(updated!!, movedSubtreeIds)
    }

    /**
     * Deletes a folder and all nested subfolders beneath it.
     * Returns all removed folder IDs (including [id]) so callers can un-vault or delete items cleanly.
     */
    fun deleteFolderSubtree(id: String): List<String> {
        val removedIds: List<String>
        var changed = false
        synchronized(lock) {
            if (loadFailedOnExistingData) return emptyList()
            val prevChapters = chapters.toList()
            val root = chapters.firstOrNull { it.id == id } ?: return emptyList()
            val toRemove = mutableSetOf<String>()
            val queue = ArrayDeque<String>()
            toRemove.add(root.id)
            queue.addLast(root.id)
            while (queue.isNotEmpty()) {
                val curId = queue.removeFirst()
                for (ch in chapters) {
                    if (ch.subjectId == root.subjectId &&
                        ch.parentChapterId == curId &&
                        toRemove.add(ch.id)
                    ) {
                        queue.addLast(ch.id)
                    }
                }
            }
            val chIter = chapters.iterator()
            while (chIter.hasNext()) {
                if (chIter.next().id in toRemove) {
                    chIter.remove()
                    changed = true
                }
            }
            if (changed && !saveToDiskLocked()) {
                chapters.clear()
                chapters.addAll(prevChapters)
                return emptyList()
            }
            removedIds = toRemove.toList()
        }
        if (lastUsedChapterId != null && removedIds.contains(lastUsedChapterId)) {
            lastUsedChapterId = null
        }
        if (changed) notifyListeners()
        return removedIds
    }

    fun deleteChapter(id: String): Boolean {
        return deleteFolderSubtree(id).isNotEmpty()
    }

    fun exportAsJsonObject(): JSONObject {
        synchronized(lock) {
            return buildJsonObjectLocked()
        }
    }

    data class VaultImportResult(
        val importedSubjects: Int,
        val importedChapters: Int
    )

    fun validateImportJson(root: JSONObject?) {
        if (root == null) return
        if (root.has("subjects") && !root.isNull("subjects")) {
            val subArr = root.optJSONArray("subjects")
                ?: throw IllegalArgumentException("Invalid \"subjects\" array in backup vault section")
            for (i in 0 until subArr.length()) {
                subArr.optJSONObject(i)
                    ?: throw IllegalArgumentException("Invalid vault subject entry at index $i")
            }
        }
        if (root.has("chapters") && !root.isNull("chapters")) {
            val chArr = root.optJSONArray("chapters")
                ?: throw IllegalArgumentException("Invalid \"chapters\" array in backup vault section")
            for (i in 0 until chArr.length()) {
                chArr.optJSONObject(i)
                    ?: throw IllegalArgumentException("Invalid vault chapter entry at index $i")
            }
        }
    }

    internal data class StagedVaultImport(
        val nextSubjects: List<VaultSubject>,
        val nextChapters: List<VaultChapter>,
        val importedSubjects: Int,
        val importedChapters: Int,
        val changed: Boolean
    )

    internal fun stageImportLocked(
        root: JSONObject?,
        referencedFolders: List<Triple<String, String?, String>> = emptyList()
    ): StagedVaultImport = stageImportFromState(
        existingSubjects = subjects,
        existingChapters = chapters,
        root = root,
        referencedFolders = referencedFolders
    )

    internal fun serializeState(subs: List<VaultSubject>, chs: List<VaultChapter>): String {
        return Companion.buildJsonObject(subs, chs).toString()
    }

    internal fun applyStagedImportLocked(staged: StagedVaultImport) {
        if (!staged.changed) return
        subjects.clear()
        subjects.addAll(staged.nextSubjects)
        chapters.clear()
        chapters.addAll(staged.nextChapters)
        lastWriteError = null
    }

    internal fun notifyListenersExternal() {
        notifyListeners()
    }

    internal fun subjectsSnapshotLocked(): List<VaultSubject> = subjects.toList()

    internal fun chaptersSnapshotLocked(): List<VaultChapter> = chapters.toList()

    fun importFromJsonObject(root: JSONObject?): VaultImportResult {
        if (root == null) return VaultImportResult(0, 0)
        var addedSubjects = 0
        var addedChapters = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return VaultImportResult(0, 0)
            val staged = stageImportLocked(root)
            if (staged.changed) {
                val prevSubjects = subjects.toList()
                val prevChapters = chapters.toList()
                applyStagedImportLocked(staged)
                if (!saveToDiskLocked()) {
                    subjects.clear()
                    subjects.addAll(prevSubjects)
                    chapters.clear()
                    chapters.addAll(prevChapters)
                    return VaultImportResult(0, 0)
                }
                addedSubjects = staged.importedSubjects
                addedChapters = staged.importedChapters
            }
        }
        if (addedSubjects > 0 || addedChapters > 0) {
            notifyListeners()
        }
        return VaultImportResult(addedSubjects, addedChapters)
    }

    /**
     * Ensures a Vault subject (and optional folder) exist for the given IDs (used when importing
     * backups whose doubts reference Vault folder IDs missing from the vault section).
     * Returns (createdSubjects, createdChapters).
     */
    fun ensureFolderExistsForImport(
        subjectId: String,
        chapterId: String?,
        subjectNameHint: String
    ): Pair<Int, Int> {
        var addedSub = 0
        var addedCh = 0
        synchronized(lock) {
            if (loadFailedOnExistingData) return 0 to 0
            val staged = stageImportLocked(
                root = null,
                referencedFolders = listOf(Triple(subjectId, chapterId, subjectNameHint))
            )
            if (staged.changed) {
                val prevSubjects = subjects.toList()
                val prevChapters = chapters.toList()
                applyStagedImportLocked(staged)
                if (!saveToDiskLocked()) {
                    subjects.clear()
                    subjects.addAll(prevSubjects)
                    chapters.clear()
                    chapters.addAll(prevChapters)
                    return 0 to 0
                }
                addedSub = staged.importedSubjects
                addedCh = staged.importedChapters
            }
        }
        if (addedSub > 0 || addedCh > 0) {
            notifyListeners()
        }
        return addedSub to addedCh
    }

    private fun loadFromDisk() {
        synchronized(lock) {
            subjects.clear()
            chapters.clear()
            lastLoadError = null
            lastLoadWarning = null
            lastWriteError = null
            loadFailedOnExistingData = false
            val recovery = AtomicJsonStore.BackupTransaction.recoverIfNeeded(appContext.filesDir)
            if (recovery.uncertain) {
                lastLoadError = recovery.warning ?: "Incomplete backup recovery — Vault opened read-only"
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
                val parsed = parseVaultJson(raw, SUBJECT_COLORS.first())
                subjects.addAll(parsed.subjects)
                chapters.addAll(parsed.chapters)
                if (parsed.skippedEntries > 0) {
                    val bak = AtomicJsonStore.preserveCorruptBackup(storageFile)
                    val outcome = resolveSkippedEntriesOutcome(parsed.skippedEntries, bak)
                    if (outcome.readOnly) {
                        loadFailedOnExistingData = true
                        lastLoadError = outcome.loadError
                    }
                    lastLoadWarning = outcome.loadWarning
                    if (lastLoadWarning != null) {
                        Log.w(TAG, lastLoadWarning!!)
                    }
                }
                Unit
            } catch (e: Exception) {
                lastLoadError = e.message ?: "Could not read vault_folders.json"
                loadFailedOnExistingData = true
                Log.e(TAG, "Failed to load $STORAGE_FILE_NAME; preserving file on disk", e)
            }
        }
    }

    /**
     * Resolves a chapter's parentChapterId safely while guarding against missing parents,
     * cross-subject references, self-references, and cycles.
     */
    private fun effectiveParentIdLocked(chapter: VaultChapter): String? =
        effectiveParentIdIn(chapter, chapters)

    private fun buildJsonObjectLocked(): JSONObject = Companion.buildJsonObject(subjects, chapters)

    private fun saveToDiskLocked(): Boolean {
        if (loadFailedOnExistingData) {
            lastWriteError = lastLoadError ?: "Vault storage is read-only"
            Log.w(TAG, "Skipping write to $STORAGE_FILE_NAME to preserve unreadable existing file")
            return false
        }
        val payload = try {
            buildJsonObjectLocked().toString()
        } catch (e: Exception) {
            lastWriteError = e.message ?: "Failed to write $STORAGE_FILE_NAME"
            Log.e(TAG, "Failed to serialize $STORAGE_FILE_NAME", e)
            return false
        }
        val (ok, error) = persistPayloadIfWritable(
            storageFile = storageFile,
            readOnly = loadFailedOnExistingData,
            lastLoadError = lastLoadError,
            payload = payload
        )
        lastWriteError = error
        if (!ok) {
            Log.e(TAG, "Failed to save $STORAGE_FILE_NAME: $error")
        }
        return ok
    }

    private fun notifyListeners() {
        mainHandler.post {
            for (listener in listeners) {
                listener()
            }
        }
    }

    companion object {
        private const val TAG = "VaultRepository"
        private const val STORAGE_FILE_NAME = "vault_folders.json"
        private const val PREFS_NAME = "doubt_bubble_vault_prefs"
        private const val KEY_LAST_SUBJECT_ID = "last_vault_subject_id"
        private const val KEY_LAST_CHAPTER_ID = "last_vault_chapter_id"

        val QUICK_ADD_SUBJECTS = listOf("Maths", "Science", "SST", "English", "Hindi", "Security")
        val SUBJECT_COLORS = listOf(
            "#76A9FA", // Cobalt
            "#63D69A", // Emerald
            "#F59E42", // Amber
            "#7FD6CE", // Teal
            "#A78BFA", // Lavender
            "#F28383"  // Rose
        )

        @Volatile
        private var instance: VaultRepository? = null

        fun getInstance(context: Context): VaultRepository {
            return instance ?: synchronized(this) {
                instance ?: VaultRepository(context.applicationContext).also { instance = it }
            }
        }

        internal data class ParsedVaultState(
            val subjects: List<VaultSubject>,
            val chapters: List<VaultChapter>,
            val skippedEntries: Int
        )

        /**
         * Parses `vault_folders.json` content strictly with respect to container types:
         * if `"subjects"` or `"chapters"` is present and non-null but not a JSON array,
         * throws [IllegalArgumentException] so the repository fails closed and preserves the file.
         */
        internal fun parseVaultJson(
            raw: String,
            defaultColorHex: String = SUBJECT_COLORS.first()
        ): ParsedVaultState {
            val root = JSONObject(raw)
            var skippedEntries = 0
            val subArr = when {
                !root.has("subjects") || root.isNull("subjects") -> JSONArray()
                else -> root.optJSONArray("subjects")
                    ?: throw IllegalArgumentException("Malformed \"subjects\" field in vault_folders.json: expected array")
            }
            val parsedSubjects = mutableListOf<VaultSubject>()
            for (i in 0 until subArr.length()) {
                val obj = subArr.optJSONObject(i)
                if (obj == null) {
                    skippedEntries++
                    continue
                }
                val id = obj.optString("id").takeIf { it.isNotBlank() }
                val name = obj.optString("name").takeIf { it.isNotBlank() }
                if (id == null || name == null) {
                    skippedEntries++
                    continue
                }
                parsedSubjects.add(
                    VaultSubject(
                        id = id,
                        name = name,
                        colorHex = obj.optString("colorHex", defaultColorHex)
                            .takeIf { it.startsWith("#") && (it.length == 7 || it.length == 9) } ?: defaultColorHex,
                        sortOrder = obj.optInt("sortOrder", i),
                        createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis())
                    )
                )
            }
            val chArr = when {
                !root.has("chapters") || root.isNull("chapters") -> JSONArray()
                else -> root.optJSONArray("chapters")
                    ?: throw IllegalArgumentException("Malformed \"chapters\" field in vault_folders.json: expected array")
            }
            val parsedChapters = mutableListOf<VaultChapter>()
            for (i in 0 until chArr.length()) {
                val obj = chArr.optJSONObject(i)
                if (obj == null) {
                    skippedEntries++
                    continue
                }
                val id = obj.optString("id").takeIf { it.isNotBlank() }
                val subjectId = obj.optString("subjectId").takeIf { it.isNotBlank() }
                val name = obj.optString("name").takeIf { it.isNotBlank() }
                if (id == null || subjectId == null || name == null) {
                    skippedEntries++
                    continue
                }
                val parentChapterId = if (obj.has("parentChapterId") && !obj.isNull("parentChapterId")) {
                    obj.optString("parentChapterId").takeIf { it.isNotBlank() && it != id }
                } else {
                    null
                }
                parsedChapters.add(
                    VaultChapter(
                        id = id,
                        subjectId = subjectId,
                        name = name,
                        sortOrder = obj.optInt("sortOrder", i),
                        createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis()),
                        parentChapterId = parentChapterId
                    )
                )
            }
            return ParsedVaultState(
                subjects = parsedSubjects,
                chapters = parsedChapters,
                skippedEntries = skippedEntries
            )
        }

        internal data class CorruptBackupOutcome(
            val readOnly: Boolean,
            val loadError: String? = null,
            val loadWarning: String? = null
        )

        /**
         * Determines repository read-only/warning state when malformed Vault entries were skipped
         * during load. If preserving the original file failed, fails closed (`readOnly = true`)
         * so subsequent writes cannot overwrite the unbacked-up file.
         */
        internal fun resolveSkippedEntriesOutcome(
            skippedEntries: Int,
            backupFile: File?
        ): CorruptBackupOutcome {
            if (skippedEntries <= 0) {
                return CorruptBackupOutcome(readOnly = false)
            }
            val noun = if (skippedEntries == 1) "entry" else "entries"
            return if (backupFile == null) {
                CorruptBackupOutcome(
                    readOnly = true,
                    loadError = "Could not back up malformed $STORAGE_FILE_NAME; opened read-only to preserve original file",
                    loadWarning = "Skipped $skippedEntries malformed Vault $noun; backup failed — opened read-only to preserve original file"
                )
            } else {
                CorruptBackupOutcome(
                    readOnly = false,
                    loadError = null,
                    loadWarning = "Skipped $skippedEntries malformed Vault $noun (backup saved as ${backupFile.name})"
                )
            }
        }

        internal fun persistPayloadIfWritable(
            storageFile: File,
            readOnly: Boolean,
            lastLoadError: String?,
            payload: String
        ): Pair<Boolean, String?> {
            if (readOnly) {
                return false to (lastLoadError ?: "Vault storage is read-only")
            }
            return try {
                AtomicJsonStore.writeAtomically(storageFile, payload)
                true to null
            } catch (e: Exception) {
                false to (e.message ?: "Failed to write ${storageFile.name}")
            }
        }

        fun sanitizeName(raw: String): String {
            return raw.trim()
                .replace(Regex("\\s+"), " ")
                .take(40)
        }

        internal fun effectiveParentIdIn(chapter: VaultChapter, allChapters: List<VaultChapter>): String? {
            val rawParent = chapter.parentChapterId?.takeIf { it.isNotBlank() && it != chapter.id }
                ?: return null
            val byId = allChapters.associateBy { it.id }
            val parent = byId[rawParent] ?: return null
            if (parent.subjectId != chapter.subjectId) return null
            val visited = mutableSetOf(chapter.id)
            var cur: VaultChapter? = parent
            while (cur != null) {
                if (!visited.add(cur.id)) return null
                val nextId = cur.parentChapterId?.takeIf { it.isNotBlank() } ?: break
                val next = byId[nextId] ?: break
                if (next.subjectId != chapter.subjectId) break
                cur = next
            }
            return rawParent
        }

        internal fun buildJsonObject(
            subjectList: List<VaultSubject>,
            chapterList: List<VaultChapter>
        ): JSONObject {
            val subArr = JSONArray()
            for (s in subjectList) {
                subArr.put(
                    JSONObject().apply {
                        put("id", s.id)
                        put("name", s.name)
                        put("colorHex", s.colorHex)
                        put("sortOrder", s.sortOrder)
                        put("createdAtMillis", s.createdAtMillis)
                    }
                )
            }
            val chArr = JSONArray()
            for (c in chapterList) {
                chArr.put(
                    JSONObject().apply {
                        put("id", c.id)
                        put("subjectId", c.subjectId)
                        put("name", c.name)
                        put("sortOrder", c.sortOrder)
                        put("createdAtMillis", c.createdAtMillis)
                        if (!c.parentChapterId.isNullOrBlank()) {
                            put("parentChapterId", c.parentChapterId)
                        }
                    }
                )
            }
            return JSONObject().apply {
                put("subjects", subArr)
                put("chapters", chArr)
            }
        }

        internal fun stageImportFromState(
            existingSubjects: List<VaultSubject>,
            existingChapters: List<VaultChapter>,
            root: JSONObject?,
            referencedFolders: List<Triple<String, String?, String>> = emptyList()
        ): StagedVaultImport {
            val nextSubjects = existingSubjects.toMutableList()
            val nextChapters = existingChapters.toMutableList()
            var addedSubjects = 0
            var addedChapters = 0

            if (root != null) {
                val existingSubIds = nextSubjects.map { it.id }.toMutableSet()
                val existingChIds = nextChapters.map { it.id }.toMutableSet()

                val subArr = root.optJSONArray("subjects") ?: JSONArray()
                var nextSubOrder = (nextSubjects.maxOfOrNull { it.sortOrder } ?: -1) + 1
                for (i in 0 until subArr.length()) {
                    val obj = subArr.optJSONObject(i) ?: continue
                    val id = DoubtJsonCodec.optNonBlankString(obj, "id") ?: continue
                    val name = DoubtJsonCodec.optNonBlankString(obj, "name")
                        ?.let { sanitizeName(it) }
                        ?.takeIf { it.isNotBlank() }
                        ?: continue
                    if (!existingSubIds.add(id)) continue
                    val color = obj.optString("colorHex", SUBJECT_COLORS.first())
                        .takeIf { it.startsWith("#") && (it.length == 7 || it.length == 9) }
                        ?: SUBJECT_COLORS.first()
                    nextSubjects.add(
                        VaultSubject(
                            id = id,
                            name = name,
                            colorHex = color,
                            sortOrder = nextSubOrder++,
                            createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis())
                        )
                    )
                    addedSubjects++
                }

                val chArr = root.optJSONArray("chapters") ?: JSONArray()
                val maxOrderByParentKey = mutableMapOf<String, Int>()
                for (ch in nextChapters) {
                    val key = "${ch.subjectId}::${ch.parentChapterId.orEmpty()}"
                    val cur = maxOrderByParentKey[key] ?: -1
                    if (ch.sortOrder > cur) maxOrderByParentKey[key] = ch.sortOrder
                }
                val importedChapterIds = mutableListOf<String>()
                for (i in 0 until chArr.length()) {
                    val obj = chArr.optJSONObject(i) ?: continue
                    val id = DoubtJsonCodec.optNonBlankString(obj, "id") ?: continue
                    val subjectId = DoubtJsonCodec.optNonBlankString(obj, "subjectId") ?: continue
                    val name = DoubtJsonCodec.optNonBlankString(obj, "name")
                        ?.let { sanitizeName(it) }
                        ?.takeIf { it.isNotBlank() }
                        ?: continue
                    if (!existingChIds.add(id)) continue
                    if (!existingSubIds.contains(subjectId)) continue
                    val rawParent = if (obj.has("parentChapterId") && !obj.isNull("parentChapterId")) {
                        obj.optString("parentChapterId").takeIf { it.isNotBlank() && it != id }
                    } else {
                        null
                    }
                    val key = "$subjectId::${rawParent.orEmpty()}"
                    val nextOrder = (maxOrderByParentKey[key] ?: -1) + 1
                    maxOrderByParentKey[key] = nextOrder
                    nextChapters.add(
                        VaultChapter(
                            id = id,
                            subjectId = subjectId,
                            name = name,
                            sortOrder = nextOrder,
                            createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis()),
                            parentChapterId = rawParent
                        )
                    )
                    importedChapterIds.add(id)
                    addedChapters++
                }

                if (importedChapterIds.isNotEmpty()) {
                    val importedSet = importedChapterIds.toSet()
                    for (i in nextChapters.indices) {
                        val ch = nextChapters[i]
                        if (ch.id !in importedSet || ch.parentChapterId.isNullOrBlank()) continue
                        if (effectiveParentIdIn(ch, nextChapters) == null) {
                            nextChapters[i] = ch.copy(parentChapterId = null)
                        }
                    }
                }
            }

            for ((subjectId, chapterId, subjectNameHint) in referencedFolders) {
                if (subjectId.isBlank()) continue
                if (nextSubjects.none { it.id == subjectId }) {
                    val nextOrder = (nextSubjects.maxOfOrNull { it.sortOrder } ?: -1) + 1
                    val name = sanitizeName(subjectNameHint).ifBlank { "Restored Subject" }
                    nextSubjects.add(
                        VaultSubject(
                            id = subjectId,
                            name = name,
                            colorHex = SUBJECT_COLORS[nextOrder % SUBJECT_COLORS.size],
                            sortOrder = nextOrder,
                            createdAtMillis = System.currentTimeMillis()
                        )
                    )
                    addedSubjects++
                }
                val targetChapterId = chapterId?.takeIf { it.isNotBlank() }
                if (targetChapterId != null && nextChapters.none { it.id == targetChapterId }) {
                    val nextOrder = (nextChapters
                        .filter { it.subjectId == subjectId && effectiveParentIdIn(it, nextChapters) == null }
                        .maxOfOrNull { it.sortOrder } ?: -1) + 1
                    nextChapters.add(
                        VaultChapter(
                            id = targetChapterId,
                            subjectId = subjectId,
                            name = "Restored Folder",
                            sortOrder = nextOrder,
                            createdAtMillis = System.currentTimeMillis(),
                            parentChapterId = null
                        )
                    )
                    addedChapters++
                }
            }

            return StagedVaultImport(
                nextSubjects = nextSubjects,
                nextChapters = nextChapters,
                importedSubjects = addedSubjects,
                importedChapters = addedChapters,
                changed = addedSubjects > 0 || addedChapters > 0
            )
        }
    }
}
