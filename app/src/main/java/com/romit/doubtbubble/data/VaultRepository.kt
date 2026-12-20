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
    private val lock = Any()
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

    fun recordLastUsed(subjectId: String, chapterId: String) {
        lastUsedSubjectId = subjectId
        lastUsedChapterId = chapterId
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
        val clean = sanitizeName(name)
        if (clean.isEmpty()) return null
        synchronized(lock) {
            return chapters.firstOrNull {
                it.subjectId == subjectId && it.name.equals(clean, ignoreCase = true)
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

    fun addChapter(subjectId: String, name: String): VaultChapter {
        val cleanName = sanitizeName(name).ifBlank { "Chapter" }
        val created: VaultChapter
        synchronized(lock) {
            val nextOrder = (chapters.filter { it.subjectId == subjectId }.maxOfOrNull { it.sortOrder } ?: -1) + 1
            created = VaultChapter(
                id = UUID.randomUUID().toString(),
                subjectId = subjectId,
                name = cleanName,
                sortOrder = nextOrder,
                createdAtMillis = System.currentTimeMillis()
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

    fun deleteChapter(id: String): Boolean {
        var changed = false
        synchronized(lock) {
            val chIter = chapters.iterator()
            while (chIter.hasNext()) {
                if (chIter.next().id == id) {
                    chIter.remove()
                    changed = true
                }
            }
            if (changed) {
                saveToDiskLocked()
            }
        }
        if (lastUsedChapterId == id) {
            lastUsedChapterId = null
        }
        if (changed) notifyListeners()
        return changed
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
            val maxOrderBySub = mutableMapOf<String, Int>()
            for (ch in chapters) {
                val cur = maxOrderBySub[ch.subjectId] ?: -1
                if (ch.sortOrder > cur) maxOrderBySub[ch.subjectId] = ch.sortOrder
            }
            for (i in 0 until chArr.length()) {
                val obj = chArr.optJSONObject(i) ?: continue
                val id = obj.optString("id").takeIf { it.isNotBlank() } ?: continue
                val subjectId = obj.optString("subjectId").takeIf { it.isNotBlank() } ?: continue
                val name = sanitizeName(obj.optString("name")).takeIf { it.isNotBlank() } ?: continue
                if (!existingChIds.add(id)) continue
                if (!existingSubIds.contains(subjectId)) continue
                val nextOrder = (maxOrderBySub[subjectId] ?: -1) + 1
                maxOrderBySub[subjectId] = nextOrder
                chapters.add(
                    VaultChapter(
                        id = id,
                        subjectId = subjectId,
                        name = name,
                        sortOrder = nextOrder,
                        createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis())
                    )
                )
                addedChapters++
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
     * Ensures a Vault subject and chapter exist for the given IDs (used when importing backups
     * whose doubts reference Vault folder IDs missing from the vault section).
     * Returns (createdSubjects, createdChapters).
     */
    fun ensureFolderExistsForImport(
        subjectId: String,
        chapterId: String,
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
            if (chapters.none { it.id == chapterId }) {
                val nextOrder = (chapters.filter { it.subjectId == subjectId }.maxOfOrNull { it.sortOrder } ?: -1) + 1
                chapters.add(
                    VaultChapter(
                        id = chapterId,
                        subjectId = subjectId,
                        name = "Restored Chapter",
                        sortOrder = nextOrder,
                        createdAtMillis = System.currentTimeMillis()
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
                    chapters.add(
                        VaultChapter(
                            id = id,
                            subjectId = subjectId,
                            name = name,
                            sortOrder = obj.optInt("sortOrder", i),
                            createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis())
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
