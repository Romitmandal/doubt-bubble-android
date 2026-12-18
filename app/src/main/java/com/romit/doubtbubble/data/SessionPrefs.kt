package com.romit.doubtbubble.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class SessionPrefs private constructor(context: Context) {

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

    enum class VoiceMode(val key: String) {
        GEMINI_AUTO_FALLBACK("gemini_auto"),
        ALWAYS_LOCAL("always_local"),
        ALWAYS_GEMINI("always_gemini");

        companion object {
            fun fromKey(key: String?): VoiceMode =
                entries.firstOrNull { it.key == key } ?: GEMINI_AUTO_FALLBACK
        }
    }

    enum class GeminiCooldownDuration(val key: String, val millis: Long) {
        MANUAL_ONLY("manual", -1L),
        FIVE_HOURS("5h", 5L * 60L * 60L * 1000L),
        ONE_HOUR("1h", 1L * 60L * 60L * 1000L);

        companion object {
            fun fromKey(key: String?): GeminiCooldownDuration =
                entries.firstOrNull { it.key == key } ?: FIVE_HOURS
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

    // --- Session & App Settings ---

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

    var isSuppressedForCurrentRun: Boolean
        get() = prefs.getBoolean(KEY_SUPPRESSED, false)
        private set(value) {
            prefs.edit().putBoolean(KEY_SUPPRESSED, value).apply()
        }

    // --- Gemini & Voice Settings ---

    var geminiApiKey: String
        get() = prefs.getString(KEY_GEMINI_API_KEY, "").orEmpty().trim()
        set(value) {
            prefs.edit().putString(KEY_GEMINI_API_KEY, value.trim()).apply()
            notifyListeners()
        }

    var voiceMode: VoiceMode
        get() = VoiceMode.fromKey(prefs.getString(KEY_VOICE_MODE, VoiceMode.GEMINI_AUTO_FALLBACK.key))
        set(value) {
            prefs.edit().putString(KEY_VOICE_MODE, value.key).apply()
            notifyListeners()
        }

    var geminiCooldownDuration: GeminiCooldownDuration
        get() = GeminiCooldownDuration.fromKey(
            prefs.getString(KEY_GEMINI_COOLDOWN_DURATION, GeminiCooldownDuration.FIVE_HOURS.key)
        )
        set(value) {
            prefs.edit().putString(KEY_GEMINI_COOLDOWN_DURATION, value.key).apply()
            notifyListeners()
        }

    var isGeminiCooldownActive: Boolean
        get() = prefs.getBoolean(KEY_GEMINI_COOLDOWN_ACTIVE, false)
        private set(value) {
            prefs.edit().putBoolean(KEY_GEMINI_COOLDOWN_ACTIVE, value).apply()
        }

    var cooldownUntilMillis: Long
        get() = prefs.getLong(KEY_GEMINI_COOLDOWN_UNTIL, 0L)
        private set(value) {
            prefs.edit().putLong(KEY_GEMINI_COOLDOWN_UNTIL, value).apply()
        }

    var lastCooldownReason: String
        get() = prefs.getString(KEY_GEMINI_COOLDOWN_REASON, "").orEmpty()
        private set(value) {
            prefs.edit().putString(KEY_GEMINI_COOLDOWN_REASON, value).apply()
        }

    fun isCooldownCurrentlyActive(nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (!isGeminiCooldownActive) return false
        val duration = geminiCooldownDuration
        if (duration == GeminiCooldownDuration.MANUAL_ONLY) return true
        val until = cooldownUntilMillis
        if (until <= 0L || nowMillis >= until) {
            resetGeminiCooldown()
            return false
        }
        return true
    }

    fun activateGeminiCooldown(reason: String, nowMillis: Long = System.currentTimeMillis()) {
        val duration = geminiCooldownDuration
        val until = if (duration.millis > 0L) nowMillis + duration.millis else 0L
        prefs.edit()
            .putBoolean(KEY_GEMINI_COOLDOWN_ACTIVE, true)
            .putLong(KEY_GEMINI_COOLDOWN_UNTIL, until)
            .putString(KEY_GEMINI_COOLDOWN_REASON, reason)
            .apply()
        notifyListeners()
    }

    fun resetGeminiCooldown() {
        prefs.edit()
            .putBoolean(KEY_GEMINI_COOLDOWN_ACTIVE, false)
            .putLong(KEY_GEMINI_COOLDOWN_UNTIL, 0L)
            .remove(KEY_GEMINI_COOLDOWN_REASON)
            .apply()
        notifyListeners()
    }

    fun getVoiceEngineStatusSummary(nowMillis: Long = System.currentTimeMillis()): String {
        return when (voiceMode) {
            VoiceMode.ALWAYS_LOCAL -> "Active: Local Mic (Offline)"
            VoiceMode.ALWAYS_GEMINI -> {
                if (geminiApiKey.isBlank()) "Gemini API Key required"
                else "Active: Always Gemini AI"
            }
            VoiceMode.GEMINI_AUTO_FALLBACK -> {
                when {
                    geminiApiKey.isBlank() -> "Fallback: Local Mic (no Gemini key)"
                    isCooldownCurrentlyActive(nowMillis) -> {
                        val reason = lastCooldownReason.ifBlank { "limit hit" }
                        "Fallback: Local Mic ($reason)"
                    }
                    else -> "Active: Gemini AI"
                }
            }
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
            clearActiveSessionInternal(clearSuppression = true)
            notifyListeners()
            return null
        }
        return ActiveSession(id = id, startMillis = start, endMillis = end, label = label)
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
        prefs.edit()
            .putString(KEY_ACTIVE_ID, session.id)
            .putLong(KEY_ACTIVE_START, session.startMillis)
            .putLong(KEY_ACTIVE_END, session.endMillis)
            .putString(KEY_ACTIVE_LABEL, session.label)
            .putBoolean(KEY_SUPPRESSED, false)
            .apply()
        notifyListeners()
    }

    private fun clearActiveSessionInternal(clearSuppression: Boolean) {
        val editor = prefs.edit()
            .remove(KEY_ACTIVE_ID)
            .remove(KEY_ACTIVE_START)
            .remove(KEY_ACTIVE_END)
            .remove(KEY_ACTIVE_LABEL)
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
        private const val KEY_SUPPRESSED = "suppressed_for_current_run"

        private const val KEY_ASK_AUTO = "setting_ask_session_auto"
        private const val KEY_QUICK_DURATION = "setting_quick_duration"
        private const val KEY_ASK_CLEAR_AFTER_COPY = "setting_ask_clear_after_copy"
        private const val KEY_AUTO_DELETE_DAYS = "setting_auto_delete_days"

        private const val KEY_GEMINI_API_KEY = "setting_gemini_api_key"
        private const val KEY_VOICE_MODE = "setting_voice_mode"
        private const val KEY_GEMINI_COOLDOWN_DURATION = "setting_gemini_cooldown_duration"
        private const val KEY_GEMINI_COOLDOWN_ACTIVE = "gemini_cooldown_active"
        private const val KEY_GEMINI_COOLDOWN_UNTIL = "gemini_cooldown_until_millis"
        private const val KEY_GEMINI_COOLDOWN_REASON = "gemini_cooldown_reason"

        private val timeFormatter = DateTimeFormatter.ofPattern("hh:mm a", Locale.getDefault())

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
    }
}
