package com.romit.doubtbubble.ui

import android.content.Context
import android.view.LayoutInflater
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.databinding.DialogGestureGuideBinding

object SettingsDialog {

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
