package com.romit.doubtbubble.ui

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.WindowInsetsControllerCompat
import com.google.android.material.card.MaterialCardView
import com.google.android.material.materialswitch.MaterialSwitch
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.data.SessionPrefs.AccentColor
import com.romit.doubtbubble.data.SessionPrefs.BaseTheme
import java.util.Locale

/**
 * Single source of truth for the two-step theme system:
 * 4 curated Base Themes (Midnight Slate, Obsidian, Warm Dark, Paper Light)
 * × 6 smart Accent Swatches (Indigo, Emerald, Amber, Rose, Cyan, Violet).
 */
object AppThemeManager {

    data class Palette(
        val baseTheme: BaseTheme,
        val accent: AccentColor,
        val isDark: Boolean,
        val surface: Int,
        val surfaceLow: Int,
        val card: Int,
        val surfaceHigh: Int,
        val stroke: Int,
        val divider: Int,
        val inputBg: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val textTertiary: Int,
        val primary: Int,
        val onPrimary: Int,
        val primaryContainer: Int,
        val onPrimaryContainer: Int,
        val danger: Int,
        val dangerContainer: Int,
        val success: Int,
        val successContainer: Int,
        val orBg: Int,
        val orText: Int,
        val doubtBg: Int,
        val doubtText: Int,
        val noteBg: Int,
        val noteText: Int,
        val vaultAccent: Int,
        val vaultContainer: Int,
        val sessionStripBg: Int,
        val dialOrange: Int,
        val chipBg: Int,
        val rippleSubtle: Int,
        val dragPill: Int,
        val cardElevationDp: Float
    )

    data class SubjectTint(
        val color: Int,
        val containerBg: Int,
        val onContainer: Int,
        val onSolid: Int
    )

    fun palette(context: Context): Palette {
        val prefs = SessionPrefs.getInstance(context)
        return resolvePalette(prefs.baseTheme, prefs.accentColor)
    }

    fun resolvePalette(base: BaseTheme, accent: AccentColor): Palette {
        val primary = accentPrimary(accent, base.isDark)
        val onPrimary = contrastInkFor(primary)

        return when (base) {
            BaseTheme.MIDNIGHT_SLATE -> {
                val surface = c("#0F141E")
                val card = c("#1A2130")
                val container = ColorUtils.blendARGB(card, primary, 0.22f)
                val onContainer = ColorUtils.blendARGB(primary, Color.WHITE, 0.58f)
                Palette(
                    baseTheme = base,
                    accent = accent,
                    isDark = true,
                    surface = surface,
                    surfaceLow = c("#141A26"),
                    card = card,
                    surfaceHigh = c("#232C3F"),
                    stroke = c("#283347"),
                    divider = c("#232C3E"),
                    inputBg = c("#121823"),
                    textPrimary = c("#EEF2F8"),
                    textSecondary = c("#A6B3C6"),
                    textTertiary = c("#7F8EA4"),
                    primary = primary,
                    onPrimary = onPrimary,
                    primaryContainer = container,
                    onPrimaryContainer = onContainer,
                    danger = c("#F67F7F"),
                    dangerContainer = c("#33181D"),
                    success = c("#4ED694"),
                    successContainer = c("#112E22"),
                    orBg = c("#2E2114"),
                    orText = c("#F6B668"),
                    doubtBg = ColorUtils.blendARGB(card, c("#6B9EFF"), 0.20f),
                    doubtText = c("#93BEFF"),
                    noteBg = c("#112B2B"),
                    noteText = c("#6FD8CD"),
                    vaultAccent = c("#A99CFF"),
                    vaultContainer = c("#231E3A"),
                    sessionStripBg = c("#261D14"),
                    dialOrange = c("#F59B42"),
                    chipBg = c("#202839"),
                    rippleSubtle = c("#22EEF2F8"),
                    dragPill = c("#4A566B"),
                    cardElevationDp = 0f
                )
            }

            BaseTheme.OBSIDIAN -> {
                val surface = c("#000000")
                val card = c("#111318")
                val container = ColorUtils.blendARGB(card, primary, 0.24f)
                val onContainer = ColorUtils.blendARGB(primary, Color.WHITE, 0.60f)
                Palette(
                    baseTheme = base,
                    accent = accent,
                    isDark = true,
                    surface = surface,
                    surfaceLow = c("#0B0D11"),
                    card = card,
                    surfaceHigh = c("#1B1F27"),
                    stroke = c("#232833"),
                    divider = c("#1E222B"),
                    inputBg = c("#0A0C10"),
                    textPrimary = c("#F3F5F8"),
                    textSecondary = c("#A3ACB9"),
                    textTertiary = c("#7C8696"),
                    primary = primary,
                    onPrimary = onPrimary,
                    primaryContainer = container,
                    onPrimaryContainer = onContainer,
                    danger = c("#F88181"),
                    dangerContainer = c("#2E1418"),
                    success = c("#4ED694"),
                    successContainer = c("#0E291D"),
                    orBg = c("#291C10"),
                    orText = c("#F6B668"),
                    doubtBg = ColorUtils.blendARGB(card, c("#6B9EFF"), 0.22f),
                    doubtText = c("#93BEFF"),
                    noteBg = c("#0D2626"),
                    noteText = c("#6FD8CD"),
                    vaultAccent = c("#B0A3FF"),
                    vaultContainer = c("#1E1933"),
                    sessionStripBg = c("#211810"),
                    dialOrange = c("#F59B42"),
                    chipBg = c("#181C24"),
                    rippleSubtle = c("#24FFFFFF"),
                    dragPill = c("#444B57"),
                    cardElevationDp = 0f
                )
            }

            BaseTheme.WARM_DARK -> {
                val surface = c("#161311")
                val card = c("#221D19")
                val container = ColorUtils.blendARGB(card, primary, 0.22f)
                val onContainer = ColorUtils.blendARGB(primary, c("#FFF5EB"), 0.56f)
                Palette(
                    baseTheme = base,
                    accent = accent,
                    isDark = true,
                    surface = surface,
                    surfaceLow = c("#1C1815"),
                    card = card,
                    surfaceHigh = c("#2E2722"),
                    stroke = c("#352D27"),
                    divider = c("#2E2722"),
                    inputBg = c("#191512"),
                    textPrimary = c("#F3ECE4"),
                    textSecondary = c("#B8ABA0"),
                    textTertiary = c("#9A8D82"),
                    primary = primary,
                    onPrimary = onPrimary,
                    primaryContainer = container,
                    onPrimaryContainer = onContainer,
                    danger = c("#F48A82"),
                    dangerContainer = c("#371C19"),
                    success = c("#64D49B"),
                    successContainer = c("#162E22"),
                    orBg = c("#332316"),
                    orText = c("#F5BD73"),
                    doubtBg = ColorUtils.blendARGB(card, c("#7DAFFF"), 0.20f),
                    doubtText = c("#9EC4FF"),
                    noteBg = c("#152D2B"),
                    noteText = c("#79D4CB"),
                    vaultAccent = c("#B9A4F5"),
                    vaultContainer = c("#2B2336"),
                    sessionStripBg = c("#2B2118"),
                    dialOrange = c("#F2A04E"),
                    chipBg = c("#2A241F"),
                    rippleSubtle = c("#22F3ECE4"),
                    dragPill = c("#574D45"),
                    cardElevationDp = 0f
                )
            }

            BaseTheme.PAPER_LIGHT -> {
                val surface = c("#F6F5F1")
                val card = c("#FFFFFF")
                val container = ColorUtils.blendARGB(card, primary, 0.12f)
                val onContainer = ColorUtils.blendARGB(primary, c("#141310"), 0.28f)
                Palette(
                    baseTheme = base,
                    accent = accent,
                    isDark = false,
                    surface = surface,
                    surfaceLow = c("#ECEAE3"),
                    card = card,
                    surfaceHigh = c("#E3E0D7"),
                    stroke = c("#DDD9CE"),
                    divider = c("#E6E3DA"),
                    inputBg = c("#EFEDE7"),
                    textPrimary = c("#1C1B18"),
                    textSecondary = c("#555148"),
                    textTertiary = c("#625E55"),
                    primary = primary,
                    onPrimary = onPrimary,
                    primaryContainer = container,
                    onPrimaryContainer = onContainer,
                    danger = c("#C62828"),
                    dangerContainer = c("#FDECEC"),
                    success = c("#147A4B"),
                    successContainer = c("#E1F4EA"),
                    orBg = c("#FBF0DF"),
                    orText = c("#9C4507"),
                    doubtBg = ColorUtils.blendARGB(card, c("#2D6CDF"), 0.11f),
                    doubtText = c("#1A4CAE"),
                    noteBg = c("#E0F3F0"),
                    noteText = c("#0F635D"),
                    vaultAccent = c("#5B52D6"),
                    vaultContainer = c("#ECEBFC"),
                    sessionStripBg = c("#FBF2E4"),
                    dialOrange = c("#B55208"),
                    chipBg = c("#EAE7DF"),
                    rippleSubtle = c("#141C1B18"),
                    dragPill = c("#CBC6B9"),
                    cardElevationDp = 1f
                )
            }
        }
    }

    fun accentPrimary(accent: AccentColor, isDark: Boolean): Int = when (accent) {
        AccentColor.INDIGO -> if (isDark) c("#6B9EFF") else c("#2560CC")
        AccentColor.EMERALD -> if (isDark) c("#4ED694") else c("#127B52")
        AccentColor.AMBER -> if (isDark) c("#F5B041") else c("#9F5305")
        AccentColor.ROSE -> if (isDark) c("#F47C98") else c("#BE185D")
        AccentColor.CYAN -> if (isDark) c("#4FD1E5") else c("#0E7490")
        AccentColor.VIOLET -> if (isDark) c("#A98BFF") else c("#6D28D9")
    }

    fun contrastInkFor(background: Int): Int {
        val darkInk = c("#111318")
        val darkContrast = ColorUtils.calculateContrast(darkInk, background)
        val whiteContrast = ColorUtils.calculateContrast(Color.WHITE, background)
        return if (darkContrast >= whiteContrast) darkInk else Color.WHITE
    }

    /**
     * Resolves a harmonious subject tint tuned for readability on the active [Palette].
     */
    fun resolveSubjectTint(
        subjectName: String?,
        rawColorHex: String?,
        palette: Palette
    ): SubjectTint {
        val lower = subjectName.orEmpty().lowercase(Locale.ROOT)
        val fallbackHex = when {
            lower.contains("math") -> "#3B82F6"
            lower.contains("phys") -> "#06B6D4"
            lower.contains("chem") -> "#10B981"
            lower.contains("bio") -> "#F59E0B"
            lower.contains("sst") || lower.contains("hist") || lower.contains("geo") -> "#D97706"
            lower.contains("eng") -> "#8B5CF6"
            lower.contains("hindi") -> "#EC4899"
            else -> null
        }
        val baseColor = runCatching {
            rawColorHex?.takeIf { it.isNotBlank() }?.let { Color.parseColor(it) }
        }.getOrNull() ?: fallbackHex?.let { Color.parseColor(it) } ?: palette.primary

        val fgColor = if (palette.isDark) {
            if (ColorUtils.calculateLuminance(baseColor) < 0.25) {
                ColorUtils.blendARGB(baseColor, Color.WHITE, 0.30f)
            } else {
                baseColor
            }
        } else {
            // Deepen bright pastels slightly on warm paper light for WCAG legibility
            if (ColorUtils.calculateLuminance(baseColor) > 0.40) {
                ColorUtils.blendARGB(baseColor, c("#141310"), 0.34f)
            } else {
                baseColor
            }
        }
        val containerAlpha = if (palette.isDark) 0.19f else 0.12f
        val containerBg = ColorUtils.blendARGB(palette.card, fgColor, containerAlpha)
        val onContainer = if (palette.isDark) {
            ColorUtils.blendARGB(fgColor, Color.WHITE, 0.45f)
        } else {
            ColorUtils.blendARGB(fgColor, c("#141310"), 0.22f)
        }
        return SubjectTint(
            color = fgColor,
            containerBg = containerBg,
            onContainer = onContainer,
            onSolid = contrastInkFor(fgColor)
        )
    }

    /**
     * Applies base theme surface chrome and status/navigation bar colors to an Activity window.
     * Call inside `onCreate()` after `setContentView()`.
     */
    fun applyWindowChrome(activity: Activity, palette: Palette) {
        val window = activity.window ?: return
        window.statusBarColor = palette.surface
        window.navigationBarColor = palette.surface
        window.setBackgroundDrawable(ColorDrawable(palette.surface))
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = !palette.isDark
        controller.isAppearanceLightNavigationBars = !palette.isDark
    }

    fun roundedDrawable(
        fillColor: Int,
        radiusPx: Float,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthPx: Int = 0
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(fillColor)
        if (strokeWidthPx > 0) {
            setStroke(strokeWidthPx, strokeColor)
        }
    }

    fun pillDrawable(
        fillColor: Int,
        strokeColor: Int = Color.TRANSPARENT,
        strokeWidthPx: Int = 0
    ): GradientDrawable = roundedDrawable(fillColor, 9999f, strokeColor, strokeWidthPx)

    fun chipBgStateList(
        checkedColor: Int,
        uncheckedColor: Int
    ): ColorStateList = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
        intArrayOf(checkedColor, uncheckedColor)
    )

    fun chipTextStateList(
        checkedColor: Int,
        uncheckedColor: Int
    ): ColorStateList = ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
        intArrayOf(checkedColor, uncheckedColor)
    )

    fun applySwitchTint(switchView: MaterialSwitch, palette: Palette) {
        val trackStates = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(palette.primary, palette.surfaceHigh)
        )
        val thumbStates = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(palette.onPrimary, palette.textSecondary)
        )
        val outlineStates = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT)
        )
        switchView.trackTintList = trackStates
        switchView.thumbTintList = thumbStates
        switchView.trackDecorationTintList = outlineStates
    }

    fun applyCardChrome(
        card: MaterialCardView,
        palette: Palette,
        strokeWidthPx: Int = 0,
        strokeColor: Int = Color.TRANSPARENT,
        radiusDp: Float = 16f
    ) {
        val density = card.resources.displayMetrics.density
        card.setCardBackgroundColor(palette.card)
        card.radius = radiusDp * density
        card.strokeWidth = strokeWidthPx
        card.strokeColor = strokeColor
        card.cardElevation = palette.cardElevationDp * density
        card.rippleColor = ColorStateList.valueOf(palette.rippleSubtle)
    }

    fun applySegmentSelection(
        palette: Palette,
        density: Float,
        vararg options: Pair<TextView, Boolean>
    ) {
        for ((view, selected) in options) {
            if (selected) {
                view.background = pillDrawable(palette.card)
                view.setTextColor(palette.textPrimary)
                view.elevation = if (palette.isDark) 0f else 1.5f * density
            } else {
                view.background = null
                view.setTextColor(palette.textSecondary)
                view.elevation = 0f
            }
        }
    }

    fun applyIconTile(tile: View, icon: ImageView, bgColor: Int, iconTint: Int, radiusDp: Float = 10f) {
        val density = tile.resources.displayMetrics.density
        tile.background = roundedDrawable(bgColor, radiusDp * density)
        tile.backgroundTintList = null
        icon.imageTintList = ColorStateList.valueOf(iconTint)
    }

    /**
     * Tints a settings/overline label to match the active accent.
     */
    fun applyOverline(tv: TextView, palette: Palette) {
        tv.setTextColor(palette.primary)
    }

    /**
     * Styles a MaterialAlertDialog after creation so its surface and action buttons match
     * all 4 base themes (including Obsidian & Warm Dark) and the active accent swatch.
     */
    fun styleAlertDialog(dialog: androidx.appcompat.app.AlertDialog, palette: Palette) {
        val density = dialog.context.resources.displayMetrics.density
        dialog.window?.setBackgroundDrawable(roundedDrawable(palette.card, 22f * density))
        dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.setTextColor(palette.textPrimary)
        dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(palette.textSecondary)
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.setTextColor(palette.primary)
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(palette.textSecondary)
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.setTextColor(palette.textSecondary)
    }

    /**
     * Creates, styles, and shows a MaterialAlertDialog matching all 4 base themes and the active accent.
     */
    fun showStyledDialog(
        builder: com.google.android.material.dialog.MaterialAlertDialogBuilder,
        palette: Palette
    ): androidx.appcompat.app.AlertDialog {
        return builder.create().also { dialog ->
            dialog.setOnShowListener { styleAlertDialog(dialog, palette) }
            dialog.show()
        }
    }

    /**
     * Styles a BottomSheetDialog container to match the active base theme surface.
     */
    fun styleBottomSheet(dialog: com.google.android.material.bottomsheet.BottomSheetDialog, palette: Palette) {
        val sheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        val density = sheet.resources.displayMetrics.density
        sheet.background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            val r = 22f * density
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setColor(palette.card)
        }
    }

    private fun c(hex: String): Int = Color.parseColor(hex)
}
