package com.romit.doubtbubble.ui

import android.content.Context
import android.view.LayoutInflater
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.databinding.DialogGestureGuideBinding
import com.romit.doubtbubble.databinding.DialogSettingsBinding
import java.util.Locale

object SettingsDialog {

    fun show(
        context: Context,
        sessionPrefs: SessionPrefs,
        getStorageStats: () -> DoubtRepository.StorageStats = { DoubtRepository.StorageStats(0, 0L, 0, 0L) },
        onCleanOrphans: () -> Int = { 0 },
        onExportRequested: () -> Unit,
        onBatteryCheckRequested: () -> Unit,
        onAutoDeleteChanged: (Int) -> Unit
    ) {
        val binding = DialogSettingsBinding.inflate(LayoutInflater.from(context))

        val bindStorageStats: (DoubtRepository.StorageStats) -> Unit = { stats ->
            val shotWord = if (stats.screenshotCount == 1) "screenshot" else "screenshots"
            val summary = buildString {
                append("Private storage: ${stats.screenshotCount} $shotWord • ${formatBytes(stats.totalBytes)}")
                if (stats.orphanFileCount > 0) {
                    val fileWord = if (stats.orphanFileCount == 1) "unused file" else "unused files"
                    append("\n${stats.orphanFileCount} $fileWord (${formatBytes(stats.orphanBytes)})")
                }
            }
            binding.tvSettingsStorageStats.text = summary
            val hasOrphans = stats.orphanFileCount > 0
            binding.btnSettingsCleanOrphans.isEnabled = hasOrphans
            binding.btnSettingsCleanOrphans.alpha = if (hasOrphans) 1f else 0.45f
            binding.btnSettingsCleanOrphans.text = if (hasOrphans) {
                "Clean Unused Files (${formatBytes(stats.orphanBytes)})"
            } else {
                "No Unused Files"
            }
        }
        bindStorageStats(getStorageStats())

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
        binding.btnSettingsCleanOrphans.setOnClickListener {
            val before = getStorageStats()
            val deleted = onCleanOrphans()
            val after = getStorageStats()
            bindStorageStats(after)
            if (deleted > 0) {
                val freedBytes = (before.orphanBytes - after.orphanBytes).coerceAtLeast(0L)
                val fileWord = if (deleted == 1) "file" else "files"
                Toast.makeText(
                    context,
                    "Cleaned $deleted unused $fileWord (${formatBytes(freedBytes)} freed)",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                Toast.makeText(context, "No unused files to clean", Toast.LENGTH_SHORT).show()
            }
        }

        val palette = AppThemeManager.palette(context)
        dialog.setOnShowListener { AppThemeManager.styleAlertDialog(dialog, palette) }
        dialog.show()
    }

    private fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            safe >= 1024L -> String.format(Locale.US, "%.0f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }

    fun showGestureGuideDialog(context: Context) {
        val guideBinding = DialogGestureGuideBinding.inflate(LayoutInflater.from(context))
        val palette = AppThemeManager.palette(context)
        val density = context.resources.displayMetrics.density
        val scaledDensity = context.resources.displayMetrics.scaledDensity
        fun themeGuideTree(view: android.view.View) {
            when (view) {
                is android.widget.LinearLayout -> {
                    if (view.background != null) {
                        view.background = AppThemeManager.roundedDrawable(palette.surfaceLow, 14f * density)
                    }
                    for (i in 0 until view.childCount) {
                        themeGuideTree(view.getChildAt(i))
                    }
                }
                is android.view.ViewGroup -> {
                    for (i in 0 until view.childCount) {
                        themeGuideTree(view.getChildAt(i))
                    }
                }
                is android.widget.TextView -> {
                    val sp = view.textSize / scaledDensity
                    if (view.typeface?.isBold == true && sp >= 12.5f) {
                        view.setTextColor(palette.textPrimary)
                    } else if (view.typeface?.isBold == true && sp < 12.5f) {
                        view.setTextColor(palette.primary)
                    } else {
                        view.setTextColor(palette.textSecondary)
                    }
                }
            }
        }
        themeGuideTree(guideBinding.root)
        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(context)
                .setTitle("Gesture & Shortcut Guide")
                .setView(guideBinding.root)
                .setPositiveButton("Got It", null),
            palette
        )
    }
}
