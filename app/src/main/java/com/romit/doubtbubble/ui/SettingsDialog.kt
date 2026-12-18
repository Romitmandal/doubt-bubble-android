package com.romit.doubtbubble.ui

import android.content.Context
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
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

        // Voice & Gemini AI controls
        binding.etGeminiApiKey.setText(sessionPrefs.geminiApiKey)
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

        fun refreshVoiceStatus() {
            binding.tvVoiceEngineStatus.text = sessionPrefs.getVoiceEngineStatusSummary()
        }
        refreshVoiceStatus()

        binding.etGeminiApiKey.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                sessionPrefs.geminiApiKey = s?.toString().orEmpty()
                refreshVoiceStatus()
            }
        })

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
            sessionPrefs.resetGeminiCooldown()
            refreshVoiceStatus()
            Toast.makeText(context, "Gemini cooldown reset ✓", Toast.LENGTH_SHORT).show()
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
                sessionPrefs.geminiApiKey = binding.etGeminiApiKey.text?.toString().orEmpty()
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
