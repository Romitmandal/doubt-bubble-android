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
    private var loadFailedOnExistingData = false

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
            val nextOrder = (subjects.maxOfOrNull { it.sortOrder } ?: -1) + 1
            created = VaultSubject(
                id = UUID.randomUUID().toString(),
                name = cleanName,
                colorHex = cleanColor,
                sortOrder = nextOrder,
                createdAtMillis = System.currentTimeMillis()
            )
            subjects.add(created)
            saveToDiskLocked()
        }
        notifyListeners()
        return created
    }

    fun renameSubject(id: String, newName: String, newColorHex: String? = null): Boolean {
        val cleanName = sanitizeName(newName)
        if (cleanName.isEmpty()) return false
        var changed = false
        synchronized(lock) {
            val idx = subjects.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val cur = subjects[idx]
                val nextColor = newColorHex?.takeIf { it.startsWith("#") } ?: cur.colorHex
                val next = cur.copy(name = cleanName, colorHex = nextColor)
                if (next != cur) {
                    subjects[idx] = next
                    saveToDiskLocked()
                    changed = true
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
            if (changed) {
                saveToDiskLocked()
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
            chapters.add(created)
            saveToDiskLocked()
        }
        notifyListeners()
        return created
    }

    fun renameChapter(id: String, newName: String): Boolean {
        val cleanName = sanitizeName(newName)
        if (cleanName.isEmpty()) return false
        var changed = false
        synchronized(lock) {
            val idx = chapters.indexOfFirst { it.id == id }
            if (idx >= 0) {
                val cur = chapters[idx]
                if (cur.name != cleanName) {
                    chapters[idx] = cur.copy(name = cleanName)
                    saveToDiskLocked()
                    changed = true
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
            if (changed) {
                saveToDiskLocked()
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
            if (changed) {
                saveToDiskLocked()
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

    fun importFromJsonObject(root: JSONObject?): VaultImportResult {
        if (root == null) return VaultImportResult(0, 0)
        var addedSubjects = 0
        var addedChapters = 0
        synchronized(lock) {
            val existingSubIds = subjects.map { it.id }.toMutableSet()
            val existingChIds = chapters.map { it.id }.toMutableSet()

            val subArr = root.optJSONArray("subjects") ?: JSONArray()
            var nextSubOrder = (subjects.maxOfOrNull { it.sortOrder } ?: -1) + 1
            for (i in 0 until subArr.length()) {
                val obj = subArr.optJSONObject(i) ?: continue
                val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                val name = sanitizeName(obj.optString("name")).takeIf { it.isNotBlank() } ?: continue
                if (!existingSubIds.add(id)) continue
                val color = obj.optString("colorHex", SUBJECT_COLORS.first())
                    .takeIf { it.startsWith("#") && (it.length == 7 || it.length == 9) }
                    ?: SUBJECT_COLORS.first()
                subjects.add(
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
            for (ch in chapters) {
                val key = "${ch.subjectId}::${ch.parentChapterId.orEmpty()}"
                val cur = maxOrderByParentKey[key] ?: -1
                if (ch.sortOrder > cur) maxOrderByParentKey[key] = ch.sortOrder
            }
            val importedChapterIds = mutableListOf<String>()
            for (i in 0 until chArr.length()) {
                val obj = chArr.optJSONObject(i) ?: continue
                val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                val subjectId = obj.optString("subjectId").takeIf { it.isNotBlank() } ?: continue
                val name = sanitizeName(obj.optString("name")).takeIf { it.isNotBlank() } ?: continue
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
                chapters.add(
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

            // Repair any missing, cross-subject, or cyclic parentChapterId pointers on imported folders.
            if (importedChapterIds.isNotEmpty()) {
                val importedSet = importedChapterIds.toSet()
                for (i in chapters.indices) {
                    val ch = chapters[i]
                    if (ch.id !in importedSet || ch.parentChapterId.isNullOrBlank()) continue
                    if (effectiveParentIdLocked(ch) == null) {
                        chapters[i] = ch.copy(parentChapterId = null)
                    }
                }
            }

            if (addedSubjects > 0 || addedChapters > 0) {
                saveToDiskLocked()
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
            if (subjects.none { it.id == subjectId }) {
                val nextOrder = (subjects.maxOfOrNull { it.sortOrder } ?: -1) + 1
                val name = sanitizeName(subjectNameHint).ifBlank { "Restored Subject" }
                subjects.add(
                    VaultSubject(
                        id = subjectId,
                        name = name,
                        colorHex = SUBJECT_COLORS[nextOrder % SUBJECT_COLORS.size],
                        sortOrder = nextOrder,
                        createdAtMillis = System.currentTimeMillis()
                    )
                )
                addedSub = 1
            }
            val targetChapterId = chapterId?.takeIf { it.isNotBlank() }
            if (targetChapterId != null && chapters.none { it.id == targetChapterId }) {
                val nextOrder = (chapters
                    .filter { it.subjectId == subjectId && effectiveParentIdLocked(it) == null }
                    .maxOfOrNull { it.sortOrder } ?: -1) + 1
                chapters.add(
                    VaultChapter(
                        id = targetChapterId,
                        subjectId = subjectId,
                        name = "Restored Folder",
                        sortOrder = nextOrder,
                        createdAtMillis = System.currentTimeMillis(),
                        parentChapterId = null
                    )
                )
                addedCh = 1
            }
            if (addedSub > 0 || addedCh > 0) {
                saveToDiskLocked()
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
            loadFailedOnExistingData = false
            if (!storageFile.exists()) return
            try {
                val raw = storageFile.readText()
                if (raw.isBlank()) return
                val root = JSONObject(raw)
                val subArr = root.optJSONArray("subjects") ?: JSONArray()
                for (i in 0 until subArr.length()) {
                    val obj = subArr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val name = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
                    subjects.add(
                        VaultSubject(
                            id = id,
                            name = name,
                            colorHex = obj.optString("colorHex", SUBJECT_COLORS.first())
                                .takeIf { it.startsWith("#") } ?: SUBJECT_COLORS.first(),
                            sortOrder = obj.optInt("sortOrder", i),
                            createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis())
                        )
                    )
                }
                val chArr = root.optJSONArray("chapters") ?: JSONArray()
                for (i in 0 until chArr.length()) {
                    val obj = chArr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                    val subjectId = obj.optString("subjectId").takeIf { it.isNotBlank() } ?: continue
                    val name = obj.optString("name").takeIf { it.isNotBlank() } ?: continue
                    val parentChapterId = if (obj.has("parentChapterId") && !obj.isNull("parentChapterId")) {
                        obj.optString("parentChapterId").takeIf { it.isNotBlank() && it != id }
                    } else {
                        null
                    }
                    chapters.add(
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
    private fun effectiveParentIdLocked(chapter: VaultChapter): String? {
        val rawParent = chapter.parentChapterId?.takeIf { it.isNotBlank() && it != chapter.id }
            ?: return null
        val byId = chapters.associateBy { it.id }
        val parent = byId[rawParent] ?: return null
        if (parent.subjectId != chapter.subjectId) return null
        // Detect cycles starting from parent back toward chapter.id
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

    private fun buildJsonObjectLocked(): JSONObject {
        val subArr = JSONArray()
        for (s in subjects) {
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
        for (c in chapters) {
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

    private fun saveToDiskLocked() {
        if (loadFailedOnExistingData) {
            Log.w(TAG, "Skipping write to $STORAGE_FILE_NAME to preserve unreadable existing file")
            return
        }
        val root = buildJsonObjectLocked()
        val parent = storageFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmpFile = File(parent, "$STORAGE_FILE_NAME.tmp")
        val payload = root.toString()
        tmpFile.writeText(payload)
        if (!tmpFile.renameTo(storageFile)) {
            storageFile.writeText(payload)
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

        fun sanitizeName(raw: String): String {
            return raw.trim()
                .replace(Regex("\\s+"), " ")
                .take(40)
        }
    }
}
