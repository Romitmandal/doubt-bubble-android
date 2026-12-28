package com.romit.doubtbubble.ui

import android.app.Activity
import android.content.Context
import android.os.Build
import android.util.TypedValue
import android.view.LayoutInflater
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.databinding.DialogGestureGuideBinding

object SettingsDialog {

    fun showGestureGuideDialog(context: Context) {
        if (context is Activity && (context.isFinishing || context.isDestroyed)) return
        val guideBinding = DialogGestureGuideBinding.inflate(LayoutInflater.from(context))
        val palette = AppThemeManager.palette(context)
        val dm = context.resources.displayMetrics
        val density = dm.density
        fun pxToSp(px: Float): Float {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                TypedValue.deriveDimension(TypedValue.COMPLEX_UNIT_SP, px, dm)
            } else {
                @Suppress("DEPRECATION")
                val sd = dm.scaledDensity
                if (sd > 0f) px / sd else px
            }
        }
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
                    val sp = pxToSp(view.textSize)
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
