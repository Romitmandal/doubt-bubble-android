package com.romit.doubtbubble.ui

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.databinding.DialogSettingsBinding

object SettingsDialog {

    fun show(
        context: Context,
        sessionPrefs: SessionPrefs,
        onExportRequested: () -> Unit,
        onBatteryCheckRequested: () -> Unit,
        onAutoDeleteChanged: (Int) -> Unit
    ) {
        val binding = DialogSettingsBinding.inflate(LayoutInflater.from(context))

        val keyRows = listOf(
            binding.rowKey1,
            binding.rowKey2,
            binding.rowKey3,
            binding.rowKey4,
            binding.rowKey5
        )
        val keyEdits = listOf(
            binding.etGeminiKey1,
            binding.etGeminiKey2,
            binding.etGeminiKey3,
            binding.etGeminiKey4,
            binding.etGeminiKey5
        )
        val clearBtns = listOf(
            binding.btnClearKey1,
            binding.btnClearKey2,
            binding.btnClearKey3,
            binding.btnClearKey4,
            binding.btnClearKey5
        )

        fun refreshVoiceStatus() {
            binding.tvVoiceEngineStatus.text = sessionPrefs.getVoiceEngineStatusSummary()
        }

        fun refreshAddKeyVisibility() {
            val allVisible = keyRows.all { it.visibility == View.VISIBLE }
            binding.btnAddApiKey.visibility = if (allVisible) View.GONE else View.VISIBLE
        }

        // Load saved keys; show Key 1 & Key 2 by default plus any non-blank slots 3..5
        var highestNonBlank = 1
        for (slot in 2 until SessionPrefs.MAX_GEMINI_KEYS) {
            if (sessionPrefs.getGeminiApiKey(slot).isNotBlank()) {
                highestNonBlank = slot
            }
        }
        for (slot in 0 until SessionPrefs.MAX_GEMINI_KEYS) {
            keyRows[slot].visibility = if (slot <= highestNonBlank) View.VISIBLE else View.GONE
            keyEdits[slot].setText(sessionPrefs.getGeminiApiKey(slot))
        }
        refreshAddKeyVisibility()
        refreshVoiceStatus()

        for (slot in 0 until SessionPrefs.MAX_GEMINI_KEYS) {
            keyEdits[slot].addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    sessionPrefs.setGeminiApiKey(slot, s?.toString().orEmpty())
                    refreshVoiceStatus()
                }
            })

            clearBtns[slot].setOnClickListener {
                keyEdits[slot].setText("")
                sessionPrefs.setGeminiApiKey(slot, "")
                if (slot >= 2) {
                    keyRows[slot].visibility = View.GONE
                    refreshAddKeyVisibility()
                }
                refreshVoiceStatus()
            }
        }

        binding.btnAddApiKey.setOnClickListener {
            val nextHidden = keyRows.indexOfFirst { it.visibility != View.VISIBLE }
            if (nextHidden >= 0) {
                keyRows[nextHidden].visibility = View.VISIBLE
                keyEdits[nextHidden].requestFocus()
            }
            refreshAddKeyVisibility()
        }

        when (sessionPrefs.voiceMode) {
            SessionPrefs.VoiceMode.GEMINI_AUTO_FALLBACK -> binding.rgVoiceMode.check(R.id.rbVoiceGeminiAuto)
            SessionPrefs.VoiceMode.ALWAYS_LOCAL -> binding.rgVoiceMode.check(R.id.rbVoiceLocal)
            SessionPrefs.VoiceMode.ALWAYS_GEMINI -> binding.rgVoiceMode.check(R.id.rbVoiceGeminiOnly)
        }
        when (sessionPrefs.geminiCooldownDuration) {
            SessionPrefs.GeminiCooldownDuration.MANUAL_ONLY -> binding.rgGeminiCooldown.check(R.id.rbCooldownManual)
            SessionPrefs.GeminiCooldownDuration.FIVE_HOURS -> binding.rgGeminiCooldown.check(R.id.rbCooldown5h)
            SessionPrefs.GeminiCooldownDuration.ONE_HOUR -> binding.rgGeminiCooldown.check(R.id.rbCooldown1h)
        }

        binding.rgVoiceMode.setOnCheckedChangeListener { _, checkedId ->
            sessionPrefs.voiceMode = when (checkedId) {
                R.id.rbVoiceLocal -> SessionPrefs.VoiceMode.ALWAYS_LOCAL
                R.id.rbVoiceGeminiOnly -> SessionPrefs.VoiceMode.ALWAYS_GEMINI
                else -> SessionPrefs.VoiceMode.GEMINI_AUTO_FALLBACK
            }
            refreshVoiceStatus()
        }

        binding.rgGeminiCooldown.setOnCheckedChangeListener { _, checkedId ->
            sessionPrefs.geminiCooldownDuration = when (checkedId) {
                R.id.rbCooldownManual -> SessionPrefs.GeminiCooldownDuration.MANUAL_ONLY
                R.id.rbCooldown1h -> SessionPrefs.GeminiCooldownDuration.ONE_HOUR
                else -> SessionPrefs.GeminiCooldownDuration.FIVE_HOURS
            }
            refreshVoiceStatus()
        }

        binding.btnResetGeminiNow.setOnClickListener {
            sessionPrefs.resetAllGeminiCooldowns()
            refreshVoiceStatus()
            Toast.makeText(context, "All Gemini key cooldowns reset ✓", Toast.LENGTH_SHORT).show()
        }

        // Session & cleanup controls
        binding.switchAutoSessionPrompt.isChecked = sessionPrefs.askForSessionAutomatically
        when (sessionPrefs.defaultQuickDuration) {
            SessionPrefs.QuickDuration.THIRTY_MIN -> binding.rgQuickDuration.check(R.id.rbDuration30m)
            SessionPrefs.QuickDuration.ONE_HOUR -> binding.rgQuickDuration.check(R.id.rbDuration1h)
            SessionPrefs.QuickDuration.ASK_EVERY_TIME -> binding.rgQuickDuration.check(R.id.rbDurationAsk)
        }

        binding.switchAskClearAfterCopy.isChecked = sessionPrefs.askToClearAfterCopyAll
        when (sessionPrefs.autoDeleteMode) {
            SessionPrefs.AutoDeleteMode.OFF -> binding.rgAutoDelete.check(R.id.rbDeleteOff)
            SessionPrefs.AutoDeleteMode.DAYS_3 -> binding.rgAutoDelete.check(R.id.rbDelete3d)
            SessionPrefs.AutoDeleteMode.DAYS_7 -> binding.rgAutoDelete.check(R.id.rbDelete7d)
        }

        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Settings")
            .setView(binding.root)
            .setPositiveButton("Done") { _, _ ->
                for (slot in 0 until SessionPrefs.MAX_GEMINI_KEYS) {
                    sessionPrefs.setGeminiApiKey(slot, keyEdits[slot].text?.toString().orEmpty())
                }
                sessionPrefs.askForSessionAutomatically = binding.switchAutoSessionPrompt.isChecked
                sessionPrefs.defaultQuickDuration = when (binding.rgQuickDuration.checkedRadioButtonId) {
                    R.id.rbDuration30m -> SessionPrefs.QuickDuration.THIRTY_MIN
                    R.id.rbDuration1h -> SessionPrefs.QuickDuration.ONE_HOUR
                    else -> SessionPrefs.QuickDuration.ASK_EVERY_TIME
                }
                sessionPrefs.askToClearAfterCopyAll = binding.switchAskClearAfterCopy.isChecked

                val newDeleteMode = when (binding.rgAutoDelete.checkedRadioButtonId) {
                    R.id.rbDelete3d -> SessionPrefs.AutoDeleteMode.DAYS_3
                    R.id.rbDelete7d -> SessionPrefs.AutoDeleteMode.DAYS_7
                    else -> SessionPrefs.AutoDeleteMode.OFF
                }
                sessionPrefs.autoDeleteMode = newDeleteMode
                if (newDeleteMode.days > 0) {
                    onAutoDeleteChanged(newDeleteMode.days)
                }
            }
            .setNegativeButton("Cancel", null)
            .create()

        binding.btnSettingsExport.setOnClickListener {
            dialog.dismiss()
            onExportRequested()
        }
        binding.btnSettingsBattery.setOnClickListener {
            dialog.dismiss()
            onBatteryCheckRequested()
        }

        dialog.show()
    }
}
