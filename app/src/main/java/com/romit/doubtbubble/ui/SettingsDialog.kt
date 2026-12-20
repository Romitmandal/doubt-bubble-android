package com.romit.doubtbubble.ui

import android.content.Context
import android.view.LayoutInflater
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.databinding.DialogGestureGuideBinding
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
        binding.btnSettingsGestureGuide.setOnClickListener {
            dialog.dismiss()
            showGestureGuideDialog(context)
        }

        dialog.show()
    }

    fun showGestureGuideDialog(context: Context) {
        val guideBinding = DialogGestureGuideBinding.inflate(LayoutInflater.from(context))
        MaterialAlertDialogBuilder(context)
            .setTitle("Gesture & Shortcut Guide")
            .setView(guideBinding.root)
            .setPositiveButton("Got It", null)
            .show()
    }
}
