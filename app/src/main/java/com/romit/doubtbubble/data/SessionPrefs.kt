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

    data class KeyEntry(
        val slotIndex: Int,
        val keyNumber: Int,
        val apiKey: String
    )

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

    init {
        migrateLegacySingleKeyIfNeeded()
    }

    private fun migrateLegacySingleKeyIfNeeded() {
        val slot0Key = keyPrefName(0)
        if (!prefs.contains(slot0Key) && prefs.contains(LEGACY_KEY_GEMINI_API_KEY)) {
            val legacyVal = prefs.getString(LEGACY_KEY_GEMINI_API_KEY, "").orEmpty().trim()
            val editor = prefs.edit()
            if (legacyVal.isNotEmpty()) {
                editor.putString(slot0Key, legacyVal)
            }
            editor.remove(LEGACY_KEY_GEMINI_API_KEY)
            editor.apply()
        }
    }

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

    // --- Multi-Key Gemini & Voice Settings (Up to 5 Keys) ---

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

    fun getGeminiApiKey(slot: Int): String {
        if (slot !in 0 until MAX_GEMINI_KEYS) return ""
        return prefs.getString(keyPrefName(slot), "").orEmpty().trim()
    }

    fun setGeminiApiKey(slot: Int, rawKey: String) {
        if (slot !in 0 until MAX_GEMINI_KEYS) return
        val newKey = rawKey.trim()
        val oldKey = getGeminiApiKey(slot)
        if (newKey == oldKey) return

        val editor = prefs.edit().putString(keyPrefName(slot), newKey)
        // Automatically clear that slot's cooldown when edited or added
        editor.putBoolean(cooldownActiveKey(slot), false)
        editor.putLong(cooldownUntilKey(slot), 0L)
        editor.remove(cooldownReasonKey(slot))
        editor.apply()
        notifyListeners()
    }

    fun getConfiguredKeys(): List<KeyEntry> {
        val list = mutableListOf<KeyEntry>()
        for (slot in 0 until MAX_GEMINI_KEYS) {
            val k = getGeminiApiKey(slot)
            if (k.isNotBlank()) {
                list.add(KeyEntry(slotIndex = slot, keyNumber = slot + 1, apiKey = k))
            }
        }
        return list
    }

    fun getAvailableKeys(nowMillis: Long = System.currentTimeMillis()): List<KeyEntry> {
        return getConfiguredKeys().filter { !isKeyInCooldown(it.slotIndex, nowMillis) }
    }

    fun isKeyInCooldown(slot: Int, nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (slot !in 0 until MAX_GEMINI_KEYS) return false
        if (!prefs.getBoolean(cooldownActiveKey(slot), false)) return false
        val duration = geminiCooldownDuration
        if (duration == GeminiCooldownDuration.MANUAL_ONLY) return true

        val until = prefs.getLong(cooldownUntilKey(slot), 0L)
        if (until <= 0L || nowMillis >= until) {
            clearKeyCooldownInternal(slot)
            return false
        }
        return true
    }

    fun activateKeyCooldown(slot: Int, reason: String, nowMillis: Long = System.currentTimeMillis()) {
        if (slot !in 0 until MAX_GEMINI_KEYS) return
        val duration = geminiCooldownDuration
        val until = if (duration.millis > 0L) nowMillis + duration.millis else 0L
        prefs.edit()
            .putBoolean(cooldownActiveKey(slot), true)
            .putLong(cooldownUntilKey(slot), until)
            .putString(cooldownReasonKey(slot), reason)
            .apply()
        notifyListeners()
    }

    fun resetAllGeminiCooldowns() {
        val editor = prefs.edit()
        for (slot in 0 until MAX_GEMINI_KEYS) {
            editor.putBoolean(cooldownActiveKey(slot), false)
            editor.putLong(cooldownUntilKey(slot), 0L)
            editor.remove(cooldownReasonKey(slot))
        }
        editor.apply()
        notifyListeners()
    }

    fun getVoiceEngineStatusSummary(nowMillis: Long = System.currentTimeMillis()): String {
        val configured = getConfiguredKeys()
        val available = configured.filter { !isKeyInCooldown(it.slotIndex, nowMillis) }

        return when (voiceMode) {
            VoiceMode.ALWAYS_LOCAL -> "Active: Local Mic (Offline)"
            VoiceMode.ALWAYS_GEMINI -> {
                when {
                    configured.isEmpty() -> "No keys configured (0/$MAX_GEMINI_KEYS)"
                    available.isEmpty() -> "All ${configured.size}/$MAX_GEMINI_KEYS keys in cooldown"
                    else -> buildActiveKeyLine(configured, available, nowMillis)
                }
            }
            VoiceMode.GEMINI_AUTO_FALLBACK -> {
                when {
                    configured.isEmpty() -> "Fallback: Local Mic (no keys configured)"
                    available.isEmpty() -> "Fallback: Local Mic (all configured keys hit limit)"
                    else -> buildActiveKeyLine(configured, available, nowMillis)
                }
            }
        }
    }

    private fun buildActiveKeyLine(
        configured: List<KeyEntry>,
        available: List<KeyEntry>,
        nowMillis: Long
    ): String {
        val active = available.first()
        val skippedCooled = configured.filter {
            it.slotIndex < active.slotIndex && isKeyInCooldown(it.slotIndex, nowMillis)
        }
        return if (skippedCooled.isNotEmpty()) {
            val names = skippedCooled.joinToString(", ") { "Key ${it.keyNumber}" }
            "Active: Key ${active.keyNumber} ($names in cooldown)"
        } else {
            "Active: Key ${active.keyNumber} (${configured.size}/$MAX_GEMINI_KEYS configured)"
        }
    }

    private fun clearKeyCooldownInternal(slot: Int) {
        prefs.edit()
            .putBoolean(cooldownActiveKey(slot), false)
            .putLong(cooldownUntilKey(slot), 0L)
            .remove(cooldownReasonKey(slot))
            .apply()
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

    private fun keyPrefName(slot: Int) = "setting_gemini_api_key_$slot"
    private fun cooldownActiveKey(slot: Int) = "gemini_key_cooldown_active_$slot"
    private fun cooldownUntilKey(slot: Int) = "gemini_key_cooldown_until_$slot"
    private fun cooldownReasonKey(slot: Int) = "gemini_key_cooldown_reason_$slot"

    companion object {
        const val MAX_GEMINI_KEYS = 5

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

        private const val LEGACY_KEY_GEMINI_API_KEY = "setting_gemini_api_key"
        private const val KEY_VOICE_MODE = "setting_voice_mode"
        private const val KEY_GEMINI_COOLDOWN_DURATION = "setting_gemini_cooldown_duration"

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
