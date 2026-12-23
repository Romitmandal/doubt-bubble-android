package com.romit.doubtbubble.data

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import androidx.appcompat.app.AppCompatDelegate
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class SessionPrefs private constructor(context: Context) {

    enum class ThemeMode(val key: String, val nightMode: Int) {
        SYSTEM("system", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
        LIGHT("light", AppCompatDelegate.MODE_NIGHT_NO),
        DARK("dark", AppCompatDelegate.MODE_NIGHT_YES);

        companion object {
            fun fromKey(key: String?): ThemeMode =
                entries.firstOrNull { it.key == key } ?: SYSTEM
        }
    }

    enum class QuickDuration(val key: String) {
        ASK_EVERY_TIME("ask"),
        THIRTY_MIN("30m"),
        ONE_HOUR("1h");

        companion object {
            fun fromKey(key: String?): QuickDuration =
                entries.firstOrNull { it.key == key } ?: ASK_EVERY_TIME
        }
    }

    enum class AutoDeleteMode(val days: Int) {
        OFF(0),
        DAYS_3(3),
        DAYS_7(7);

        companion object {
            fun fromDays(days: Int): AutoDeleteMode =
                entries.firstOrNull { it.days == days } ?: OFF
        }
    }

    enum class TrashAutoDeleteMode(val days: Int) {
        OFF(0),
        DAYS_7(7),
        DAYS_30(30);

        companion object {
            fun fromDays(days: Int): TrashAutoDeleteMode =
                entries.firstOrNull { it.days == days } ?: DAYS_30
        }
    }

    enum class OpenPromptBehavior {
        NONE,
        AUTO_30M,
        AUTO_1H,
        SHOW_PROMPT
    }

    data class ActiveSession(
        val id: String,
        val startMillis: Long,
        val endMillis: Long,
        val label: String
    )

    data class CaptureGroup(
        val sessionId: String?,
        val sessionLabel: String,
        val startMillis: Long?,
        val endMillis: Long?,
        val isQuickFallback: Boolean = false,
        val itemPrefix: String = ""
    )

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    // --- Settings ---

    var themeMode: ThemeMode
        get() = ThemeMode.fromKey(prefs.getString(KEY_THEME_MODE, ThemeMode.SYSTEM.key))
        set(value) {
            prefs.edit().putString(KEY_THEME_MODE, value.key).apply()
            applyNightMode(value)
            notifyListeners()
        }

    fun applyNightMode(mode: ThemeMode = themeMode) {
        if (AppCompatDelegate.getDefaultNightMode() != mode.nightMode) {
            AppCompatDelegate.setDefaultNightMode(mode.nightMode)
        }
    }

    /**
     * Wraps a non-Activity Context (such as OverlayService) so it always resolves
     * day/night color resources using the user's chosen [themeMode].
     */
    fun createThemedContext(base: Context): Context {
        val mode = themeMode
        val baseConfig = base.resources.configuration
        val desiredNight = when (mode) {
            ThemeMode.LIGHT -> Configuration.UI_MODE_NIGHT_NO
            ThemeMode.DARK -> Configuration.UI_MODE_NIGHT_YES
            ThemeMode.SYSTEM -> baseConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK
        }
        val config = Configuration(baseConfig).apply {
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or desiredNight
        }
        return base.createConfigurationContext(config)
    }

    var askForSessionAutomatically: Boolean
        get() = prefs.getBoolean(KEY_ASK_AUTO, true)
        set(value) {
            prefs.edit().putBoolean(KEY_ASK_AUTO, value).apply()
            notifyListeners()
        }

    var defaultQuickDuration: QuickDuration
        get() = QuickDuration.fromKey(prefs.getString(KEY_QUICK_DURATION, QuickDuration.ASK_EVERY_TIME.key))
        set(value) {
            prefs.edit().putString(KEY_QUICK_DURATION, value.key).apply()
            notifyListeners()
        }

    var askToClearAfterCopyAll: Boolean
        get() = prefs.getBoolean(KEY_ASK_CLEAR_AFTER_COPY, false)
        set(value) {
            prefs.edit().putBoolean(KEY_ASK_CLEAR_AFTER_COPY, value).apply()
            notifyListeners()
        }

    var autoDeleteMode: AutoDeleteMode
        get() = AutoDeleteMode.fromDays(prefs.getInt(KEY_AUTO_DELETE_DAYS, 0))
        set(value) {
            prefs.edit().putInt(KEY_AUTO_DELETE_DAYS, value.days).apply()
            notifyListeners()
        }

    var trashAutoDeleteMode: TrashAutoDeleteMode
        get() = TrashAutoDeleteMode.fromDays(prefs.getInt(KEY_TRASH_AUTO_DELETE_DAYS, TrashAutoDeleteMode.DAYS_30.days))
        set(value) {
            prefs.edit().putInt(KEY_TRASH_AUTO_DELETE_DAYS, value.days).apply()
            notifyListeners()
        }

    var chapterSortOrder: DoubtRepository.ChapterSortOrder
        get() = DoubtRepository.ChapterSortOrder.fromKey(
            prefs.getString(KEY_CHAPTER_SORT_ORDER, DoubtRepository.ChapterSortOrder.NEWEST.key)
        )
        set(value) {
            prefs.edit().putString(KEY_CHAPTER_SORT_ORDER, value.key).apply()
            notifyListeners()
        }

    var isSuppressedForCurrentRun: Boolean
        get() = prefs.getBoolean(KEY_SUPPRESSED, false)
        private set(value) {
            prefs.edit().putBoolean(KEY_SUPPRESSED, value).apply()
        }

    val activeSessionDoubtCount: Int
        get() = prefs.getInt(KEY_ACTIVE_SESSION_DOUBT_COUNT, 0)

    fun resetActiveSessionDoubtCount() {
        prefs.edit().putInt(KEY_ACTIVE_SESSION_DOUBT_COUNT, 0).apply()
    }

    fun recordActiveSessionDoubtNumber(sessionId: String?, number: Int) {
        val cleanSid = sessionId?.takeIf { it.isNotBlank() } ?: return
        val activeId = prefs.getString(KEY_ACTIVE_ID, null) ?: return
        if (activeId == cleanSid) {
            prefs.edit().putInt(KEY_ACTIVE_SESSION_DOUBT_COUNT, number.coerceAtLeast(0)).apply()
        }
    }

    // --- Session State ---

    fun getActiveSession(nowMillis: Long = System.currentTimeMillis()): ActiveSession? {
        val id = prefs.getString(KEY_ACTIVE_ID, null) ?: return null
        val start = prefs.getLong(KEY_ACTIVE_START, 0L)
        val end = prefs.getLong(KEY_ACTIVE_END, 0L)
        val label = prefs.getString(KEY_ACTIVE_LABEL, "").orEmpty()

        if (id.isBlank() || start <= 0L || end <= 0L) {
            clearActiveSessionInternal(clearSuppression = false)
            return null
        }
        if (nowMillis > end) {
            // Session expired — clear lock & suppression so next capture can prompt once
            clearActiveSessionInternal(clearSuppression = true)
            notifyListeners()
            return null
        }
        return ActiveSession(id = id, startMillis = start, endMillis = end, label = label)
    }

    fun resolveEffectivePrefix(activeSession: ActiveSession? = getActiveSession()): String {
        return activeSession?.label?.trim().orEmpty()
    }

    /**
     * Resolves the exact grouping bucket for a new capture.
     * - An active session always wins (strict binding to its id + window + label).
     * - With no active session, captures go strictly into an hourly Quick Captures bucket
     *   (manual stray prefix text is no longer used).
     */
    fun resolveCaptureGroup(nowMillis: Long = System.currentTimeMillis()): CaptureGroup {
        val active = getActiveSession(nowMillis)
        if (active != null) {
            val activeLabel = active.label.trim()
            return CaptureGroup(
                sessionId = active.id,
                sessionLabel = activeLabel,
                startMillis = active.startMillis,
                endMillis = active.endMillis,
                isQuickFallback = false,
                itemPrefix = activeLabel
            )
        }

        val zone = ZoneId.systemDefault()
        val zonedNow = Instant.ofEpochMilli(nowMillis).atZone(zone)
        val dateLabel = zonedNow.toLocalDate().format(quickDateFormatter)
        val dateIso = zonedNow.toLocalDate().toString()

        val hourStart = zonedNow.withMinute(0).withSecond(0).withNano(0)
        val hourEnd = hourStart.plusHours(1)
        val windowLabel = "${hourStart.format(quickTimeFormatter)} – ${hourEnd.format(quickTimeFormatter)}"
        return CaptureGroup(
            sessionId = "$QUICK_SECTION_ID_PREFIX$dateIso:hour:${hourStart.hour}",
            sessionLabel = "Quick Captures • $dateLabel • $windowLabel",
            startMillis = null,
            endMillis = null,
            isQuickFallback = true,
            itemPrefix = ""
        )
    }

    fun startSession(startMillis: Long, endMillis: Long, label: String): ActiveSession {
        val cleanLabel = sanitizeLabel(label)
        val session = ActiveSession(
            id = UUID.randomUUID().toString(),
            startMillis = startMillis,
            endMillis = maxOf(endMillis, startMillis + 60_000L),
            label = cleanLabel
        )
        saveSession(session)
        return session
    }

    fun saveOrUpdateActiveSession(startMillis: Long, endMillis: Long, label: String): ActiveSession {
        val existing = getActiveSession()
        val cleanLabel = sanitizeLabel(label)
        val session = if (existing != null) {
            ActiveSession(
                id = existing.id,
                startMillis = startMillis,
                endMillis = maxOf(endMillis, startMillis + 60_000L),
                label = cleanLabel
            )
        } else {
            ActiveSession(
                id = UUID.randomUUID().toString(),
                startMillis = startMillis,
                endMillis = maxOf(endMillis, startMillis + 60_000L),
                label = cleanLabel
            )
        }
        saveSession(session)
        return session
    }

    fun startQuickSession(durationMinutes: Int): ActiveSession {
        val now = System.currentTimeMillis()
        val end = now + durationMinutes * 60_000L
        return startSession(now, end, "")
    }

    fun suppressForCurrentRun() {
        prefs.edit()
            .remove(KEY_ACTIVE_ID)
            .remove(KEY_ACTIVE_START)
            .remove(KEY_ACTIVE_END)
            .remove(KEY_ACTIVE_LABEL)
            .putBoolean(KEY_SUPPRESSED, true)
            .apply()
        notifyListeners()
    }

    fun resetSession() {
        clearActiveSessionInternal(clearSuppression = true)
        notifyListeners()
    }

    fun updateActiveSessionLabelIfMatching(sessionId: String, newLabel: String): Boolean {
        val active = getActiveSession() ?: return false
        if (active.id != sessionId) return false
        val cleanLabel = sanitizeRenameLabel(newLabel)
        if (active.label == cleanLabel) return false
        prefs.edit().putString(KEY_ACTIVE_LABEL, cleanLabel).apply()
        notifyListeners()
        return true
    }

    fun resolvePromptOnFloatingOpen(nowMillis: Long = System.currentTimeMillis()): OpenPromptBehavior {
        if (getActiveSession(nowMillis) != null) return OpenPromptBehavior.NONE
        if (isSuppressedForCurrentRun) return OpenPromptBehavior.NONE
        if (!askForSessionAutomatically) return OpenPromptBehavior.NONE
        return when (defaultQuickDuration) {
            QuickDuration.THIRTY_MIN -> OpenPromptBehavior.AUTO_30M
            QuickDuration.ONE_HOUR -> OpenPromptBehavior.AUTO_1H
            QuickDuration.ASK_EVERY_TIME -> OpenPromptBehavior.SHOW_PROMPT
        }
    }

    fun formatStripSummary(session: ActiveSession?): String {
        if (session == null) return "No Time Set"
        val range = formatTimeRange(session.startMillis, session.endMillis)
        return if (session.label.isNotBlank()) "$range • ${session.label}" else range
    }

    private fun saveSession(session: ActiveSession) {
        val previousId = prefs.getString(KEY_ACTIVE_ID, null)
        val editor = prefs.edit()
            .putString(KEY_ACTIVE_ID, session.id)
            .putLong(KEY_ACTIVE_START, session.startMillis)
            .putLong(KEY_ACTIVE_END, session.endMillis)
            .putString(KEY_ACTIVE_LABEL, session.label)
            .putBoolean(KEY_SUPPRESSED, false)
        // Strictly reset per-session counter whenever a new session ID starts
        if (previousId != session.id) {
            editor.putInt(KEY_ACTIVE_SESSION_DOUBT_COUNT, 0)
        }
        editor.apply()
        notifyListeners()
    }

    private fun clearActiveSessionInternal(clearSuppression: Boolean) {
        val editor = prefs.edit()
            .remove(KEY_ACTIVE_ID)
            .remove(KEY_ACTIVE_START)
            .remove(KEY_ACTIVE_END)
            .remove(KEY_ACTIVE_LABEL)
            .putInt(KEY_ACTIVE_SESSION_DOUBT_COUNT, 0)
        if (clearSuppression) {
            editor.putBoolean(KEY_SUPPRESSED, false)
        }
        editor.apply()
    }

    private fun notifyListeners() {
        mainHandler.post {
            for (listener in listeners) {
                listener()
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "doubt_bubble_session_prefs"
        private const val KEY_ACTIVE_ID = "active_session_id"
        private const val KEY_ACTIVE_START = "active_session_start"
        private const val KEY_ACTIVE_END = "active_session_end"
        private const val KEY_ACTIVE_LABEL = "active_session_label"
        private const val KEY_ACTIVE_SESSION_DOUBT_COUNT = "active_session_doubt_count"
        private const val KEY_SUPPRESSED = "suppressed_for_current_run"
        const val QUICK_SECTION_ID_PREFIX = "quick:"
        const val CUSTOM_SECTION_ID_PREFIX = "custom:"

        private const val KEY_THEME_MODE = "setting_theme_mode"
        private const val KEY_ASK_AUTO = "setting_ask_session_auto"
        private const val KEY_QUICK_DURATION = "setting_quick_duration"
        private const val KEY_ASK_CLEAR_AFTER_COPY = "setting_ask_clear_after_copy"
        private const val KEY_AUTO_DELETE_DAYS = "setting_auto_delete_days"
        private const val KEY_TRASH_AUTO_DELETE_DAYS = "setting_trash_auto_delete_days"
        private const val KEY_CHAPTER_SORT_ORDER = "setting_chapter_sort_order"

        private val timeFormatter = DateTimeFormatter.ofPattern("hh:mm a", Locale.getDefault())
        private val quickDateFormatter = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.getDefault())
        private val quickTimeFormatter = DateTimeFormatter.ofPattern("hh:mm a", Locale.getDefault())

        @Volatile
        private var instance: SessionPrefs? = null

        fun getInstance(context: Context): SessionPrefs {
            return instance ?: synchronized(this) {
                instance ?: SessionPrefs(context.applicationContext).also { instance = it }
            }
        }

        fun formatTimeRange(startMillis: Long, endMillis: Long): String {
            val zone = ZoneId.systemDefault()
            val startStr = Instant.ofEpochMilli(startMillis).atZone(zone).toLocalTime().format(timeFormatter)
            val endStr = Instant.ofEpochMilli(endMillis).atZone(zone).toLocalTime().format(timeFormatter)
            return "$startStr – $endStr"
        }

        fun sanitizeLabel(raw: String): String {
            return raw.trim()
                .replace(Regex("\\s+"), " ")
                .take(20)
        }

        fun sanitizeRenameLabel(raw: String): String {
            return raw.trim()
                .replace(Regex("\\s+"), " ")
                .take(36)
        }
    }
}
