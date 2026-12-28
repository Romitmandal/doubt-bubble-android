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
        val cardElevationDp: Float,
        val focalSurface: Int = primary,
        val focalOnSurface: Int = onPrimary,
        val focalMuted: Int = ColorUtils.setAlphaComponent(onPrimary, 178),
        val focalDivider: Int = ColorUtils.setAlphaComponent(onPrimary, 46),
        val goldAccent: Int = c("#E5B94C"),
        val goldText: Int = if (isDark) c("#E5B94C") else c("#7D5C0A"),
        val goldContainer: Int = if (isDark) c("#2E2613") else c("#F5EDD6"),
        val isMono: Boolean = accent == AccentColor.MONO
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
        val isMono = accent == AccentColor.MONO
        val primary = accentPrimary(accent, base.isDark)
        val onPrimary = contrastInkFor(primary)
        val goldAccent = c("#E5B94C")

        return when (base) {
            BaseTheme.MIDNIGHT_SLATE -> {
                val surface = if (isMono) c("#111214") else c("#0F141E")
                val card = if (isMono) c("#1A1B1E") else c("#1A2130")
                val container = if (isMono) c("#2A2B2E") else ColorUtils.blendARGB(card, primary, 0.22f)
                val onContainer = if (isMono) c("#F4F4F0") else ColorUtils.blendARGB(primary, Color.WHITE, 0.58f)
                Palette(
                    baseTheme = base,
                    accent = accent,
                    isDark = true,
                    surface = surface,
                    surfaceLow = if (isMono) c("#161719") else c("#141A26"),
                    card = card,
                    surfaceHigh = if (isMono) c("#242528") else c("#232C3F"),
                    stroke = if (isMono) c("#2D2E32") else c("#283347"),
                    divider = if (isMono) c("#26272B") else c("#232C3E"),
                    inputBg = if (isMono) c("#151618") else c("#121823"),
                    textPrimary = if (isMono) c("#F4F4F0") else c("#EEF2F8"),
                    textSecondary = if (isMono) c("#AEAEA6") else c("#A6B3C6"),
                    textTertiary = if (isMono) c("#808078") else c("#7F8EA4"),
                    primary = primary,
                    onPrimary = onPrimary,
                    primaryContainer = container,
                    onPrimaryContainer = onContainer,
                    danger = c("#F27C74"),
                    dangerContainer = c("#33181D"),
                    success = if (isMono) goldAccent else c("#4ED694"),
                    successContainer = if (isMono) c("#2E2613") else c("#112E22"),
                    orBg = if (isMono) c("#242528") else c("#2E2114"),
                    orText = if (isMono) c("#F4F4F0") else c("#F6B668"),
                    doubtBg = if (isMono) c("#242528") else ColorUtils.blendARGB(card, c("#6B9EFF"), 0.20f),
                    doubtText = if (isMono) c("#F4F4F0") else c("#93BEFF"),
                    noteBg = if (isMono) c("#1F2022") else c("#112B2B"),
                    noteText = if (isMono) c("#DFDFD8") else c("#6FD8CD"),
                    vaultAccent = if (isMono) c("#F4F4F0") else c("#A99CFF"),
                    vaultContainer = if (isMono) c("#242528") else c("#231E3A"),
                    sessionStripBg = if (isMono) c("#1F2022") else c("#261D14"),
                    dialOrange = if (isMono) goldAccent else c("#F59B42"),
                    chipBg = if (isMono) c("#212225") else c("#202839"),
                    rippleSubtle = c("#22F4F4F0"),
                    dragPill = if (isMono) c("#4A4A45") else c("#4A566B"),
                    cardElevationDp = 0f,
                    focalSurface = c("#F4F4F0"),
                    focalOnSurface = c("#0E0E0E"),
                    focalMuted = c("#575752"),
                    focalDivider = c("#DFDFD8"),
                    goldAccent = goldAccent,
                    goldText = goldAccent,
                    goldContainer = c("#2E2613"),
                    isMono = isMono
                )
            }

            BaseTheme.OBSIDIAN -> {
                val surface = c("#000000")
                val card = c("#141413")
                val container = if (isMono) c("#262624") else ColorUtils.blendARGB(card, primary, 0.24f)
                val onContainer = if (isMono) c("#F4F4F0") else ColorUtils.blendARGB(primary, Color.WHITE, 0.60f)
                Palette(
                    baseTheme = base,
                    accent = accent,
                    isDark = true,
                    surface = surface,
                    surfaceLow = c("#0D0D0C"),
                    card = card,
                    surfaceHigh = c("#20201E"),
                    stroke = c("#292926"),
                    divider = c("#222220"),
                    inputBg = c("#0D0D0C"),
                    textPrimary = c("#F4F4F0"),
                    textSecondary = c("#AEAEA6"),
                    textTertiary = c("#808078"),
                    primary = primary,
                    onPrimary = onPrimary,
                    primaryContainer = container,
                    onPrimaryContainer = onContainer,
                    danger = c("#F27C74"),
                    dangerContainer = c("#2E1418"),
                    success = if (isMono) goldAccent else c("#4ED694"),
                    successContainer = if (isMono) c("#2E2613") else c("#0E291D"),
                    orBg = if (isMono) c("#20201E") else c("#291C10"),
                    orText = if (isMono) c("#F4F4F0") else c("#F6B668"),
                    doubtBg = if (isMono) c("#20201E") else ColorUtils.blendARGB(card, c("#6B9EFF"), 0.22f),
                    doubtText = if (isMono) c("#F4F4F0") else c("#93BEFF"),
                    noteBg = if (isMono) c("#1B1B19") else c("#0D2626"),
                    noteText = if (isMono) c("#DFDFD8") else c("#6FD8CD"),
                    vaultAccent = if (isMono) c("#F4F4F0") else c("#B0A3FF"),
                    vaultContainer = if (isMono) c("#20201E") else c("#1E1933"),
                    sessionStripBg = if (isMono) c("#1B1B19") else c("#211810"),
                    dialOrange = if (isMono) goldAccent else c("#F59B42"),
                    chipBg = c("#1D1D1B"),
                    rippleSubtle = c("#24FFFFFF"),
                    dragPill = c("#4A4A45"),
                    cardElevationDp = 0f,
                    focalSurface = c("#F4F4F0"),
                    focalOnSurface = c("#0E0E0E"),
                    focalMuted = c("#575752"),
                    focalDivider = c("#DFDFD8"),
                    goldAccent = goldAccent,
                    goldText = goldAccent,
                    goldContainer = c("#2E2613"),
                    isMono = isMono
                )
            }

            BaseTheme.WARM_DARK -> {
                val surface = c("#141311")
                val card = c("#1F1D1A")
                val container = if (isMono) c("#2E2B27") else ColorUtils.blendARGB(card, primary, 0.22f)
                val onContainer = if (isMono) c("#F4F4F0") else ColorUtils.blendARGB(primary, c("#FFF5EB"), 0.56f)
                Palette(
                    baseTheme = base,
                    accent = accent,
                    isDark = true,
                    surface = surface,
                    surfaceLow = c("#1A1816"),
                    card = card,
                    surfaceHigh = c("#2A2723"),
                    stroke = c("#35312C"),
                    divider = c("#2C2925"),
                    inputBg = c("#191715"),
                    textPrimary = c("#F4F2EC"),
                    textSecondary = c("#B5AEA3"),
                    textTertiary = c("#8E867B"),
                    primary = primary,
                    onPrimary = onPrimary,
                    primaryContainer = container,
                    onPrimaryContainer = onContainer,
                    danger = c("#F48A82"),
                    dangerContainer = c("#371C19"),
                    success = if (isMono) goldAccent else c("#64D49B"),
                    successContainer = if (isMono) c("#2E2613") else c("#162E22"),
                    orBg = if (isMono) c("#2A2723") else c("#332316"),
                    orText = if (isMono) c("#F4F2EC") else c("#F5BD73"),
                    doubtBg = if (isMono) c("#2A2723") else ColorUtils.blendARGB(card, c("#7DAFFF"), 0.20f),
                    doubtText = if (isMono) c("#F4F2EC") else c("#9EC4FF"),
                    noteBg = if (isMono) c("#24211E") else c("#152D2B"),
                    noteText = if (isMono) c("#E0DDD6") else c("#79D4CB"),
                    vaultAccent = if (isMono) c("#F4F2EC") else c("#B9A4F5"),
                    vaultContainer = if (isMono) c("#2A2723") else c("#2B2336"),
                    sessionStripBg = if (isMono) c("#24211E") else c("#2B2118"),
                    dialOrange = if (isMono) goldAccent else c("#F2A04E"),
                    chipBg = c("#26231F"),
                    rippleSubtle = c("#22F4F2EC"),
                    dragPill = c("#57524A"),
                    cardElevationDp = 0f,
                    focalSurface = c("#F4F4F0"),
                    focalOnSurface = c("#0E0E0E"),
                    focalMuted = c("#575752"),
                    focalDivider = c("#DFDFD8"),
                    goldAccent = goldAccent,
                    goldText = goldAccent,
                    goldContainer = c("#2E2613"),
                    isMono = isMono
                )
            }

            BaseTheme.PAPER_LIGHT -> {
                val surface = c("#F4F4F0")
                val card = c("#FFFFFF")
                val container = if (isMono) c("#0E0E0E") else ColorUtils.blendARGB(card, primary, 0.12f)
                val onContainer = if (isMono) Color.WHITE else ColorUtils.blendARGB(primary, c("#111111"), 0.28f)
                Palette(
                    baseTheme = base,
                    accent = accent,
                    isDark = false,
                    surface = surface,
                    surfaceLow = c("#ECECE8"),
                    card = card,
                    surfaceHigh = c("#E7E7E2"),
                    stroke = c("#DFDFD8"),
                    divider = c("#E2E2DC"),
                    inputBg = c("#ECECE8"),
                    textPrimary = c("#0E0E0E"),
                    textSecondary = c("#575752"),
                    textTertiary = c("#787872"),
                    primary = primary,
                    onPrimary = onPrimary,
                    primaryContainer = container,
                    onPrimaryContainer = onContainer,
                    danger = c("#B42318"),
                    dangerContainer = c("#F8E7E6"),
                    success = if (isMono) c("#0E0E0E") else c("#147A4B"),
                    successContainer = if (isMono) c("#F5EDD6") else c("#E1F4EA"),
                    orBg = if (isMono) c("#E7E7E2") else c("#FBF0DF"),
                    orText = if (isMono) c("#111111") else c("#9C4507"),
                    doubtBg = if (isMono) c("#E7E7E2") else ColorUtils.blendARGB(card, c("#2D6CDF"), 0.11f),
                    doubtText = if (isMono) c("#111111") else c("#1A4CAE"),
                    noteBg = if (isMono) c("#EFEFEA") else c("#E0F3F0"),
                    noteText = if (isMono) c("#2B2B28") else c("#0F635D"),
                    vaultAccent = if (isMono) c("#0E0E0E") else c("#5B52D6"),
                    vaultContainer = if (isMono) c("#E7E7E2") else c("#ECEBFC"),
                    sessionStripBg = if (isMono) c("#ECECE8") else c("#FBF2E4"),
                    dialOrange = if (isMono) goldAccent else c("#B55208"),
                    chipBg = c("#E7E7E2"),
                    rippleSubtle = c("#140E0E0E"),
                    dragPill = c("#C7C7C0"),
                    cardElevationDp = 0f,
                    focalSurface = c("#0E0E0E"),
                    focalOnSurface = Color.WHITE,
                    focalMuted = c("#A6A69E"),
                    focalDivider = c("#2B2B28"),
                    goldAccent = goldAccent,
                    goldText = c("#7D5C0A"),
                    goldContainer = c("#F5EDD6"),
                    isMono = isMono
                )
            }
        }
    }

    fun accentPrimary(accent: AccentColor, isDark: Boolean): Int = when (accent) {
        AccentColor.MONO -> if (isDark) c("#F4F4F0") else c("#0E0E0E")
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
        radiusDp: Float = 22f
    ) {
        val density = card.resources.displayMetrics.density
        card.setCardBackgroundColor(palette.card)
        card.radius = radiusDp * density
        if (strokeWidthPx > 0) {
            card.strokeWidth = strokeWidthPx
            card.strokeColor = strokeColor
        } else if (palette.isMono) {
            card.strokeWidth = (1f * density).toInt().coerceAtLeast(1)
            card.strokeColor = palette.divider
        } else {
            card.strokeWidth = 0
            card.strokeColor = Color.TRANSPARENT
        }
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
                if (palette.isMono) {
                    view.background = pillDrawable(palette.primary)
                    view.setTextColor(palette.onPrimary)
                    view.elevation = 0f
                } else {
                    view.background = pillDrawable(palette.card)
                    view.setTextColor(palette.textPrimary)
                    view.elevation = if (palette.isDark) 0f else 1.5f * density
                }
            } else {
                view.background = null
                view.setTextColor(palette.textSecondary)
                view.elevation = 0f
            }
        }
    }

    fun applyIconTile(tile: View, icon: ImageView, bgColor: Int, iconTint: Int, radiusDp: Float = 12f) {
        val density = tile.resources.displayMetrics.density
        tile.background = roundedDrawable(bgColor, radiusDp * density)
        tile.backgroundTintList = null
        icon.imageTintList = ColorStateList.valueOf(iconTint)
    }

    /**
     * Tints a settings/overline label to match the active accent.
     */
    fun applyOverline(tv: TextView, palette: Palette) {
        tv.setTextColor(if (palette.isMono) palette.textTertiary else palette.primary)
    }

    /**
     * Styles a MaterialAlertDialog after creation so its surface and action buttons match
     * all 4 base themes (including Obsidian & Warm Dark) and the active accent swatch.
     */
    fun styleAlertDialog(dialog: androidx.appcompat.app.AlertDialog, palette: Palette) {
        val density = dialog.context.resources.displayMetrics.density
        dialog.window?.setBackgroundDrawable(
            roundedDrawable(
                fillColor = palette.card,
                radiusPx = 26f * density,
                strokeColor = if (palette.isMono) palette.divider else Color.TRANSPARENT,
                strokeWidthPx = if (palette.isMono) (1f * density).toInt().coerceAtLeast(1) else 0
            )
        )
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
            val r = 28f * density
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            setColor(palette.card)
            if (palette.isMono) {
                setStroke((1f * density).toInt().coerceAtLeast(1), palette.divider)
            }
        }
    }

    private fun c(hex: String): Int = Color.parseColor(hex)
}
