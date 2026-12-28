package com.romit.doubtbubble.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.Settings
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.children
import com.google.android.material.card.MaterialCardView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.AppExecutors
import com.romit.doubtbubble.data.BackupArchiveManager
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.McpBridgePrefs
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.data.VaultRepository
import com.romit.doubtbubble.databinding.ActivitySettingsBinding
import com.romit.doubtbubble.service.McpBridgeService
import com.romit.doubtbubble.service.McpHttpServer
import com.romit.doubtbubble.service.OcrHelper
import java.time.LocalDate
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var sessionPrefs: SessionPrefs
    private lateinit var repository: DoubtRepository
    private lateinit var vaultRepo: VaultRepository
    private val backupExecutor: ExecutorService = AppExecutors.backupExecutor
    private var suppressMcpSwitchCallback = false
    private var pendingStartMcpAfterNotif = false
    private var isCleaningOrphans = false
    private var isBackupInFlight = false
    private lateinit var activePalette: AppThemeManager.Palette

    private val mcpBridgeStateListener: (McpBridgeService.State, String?) -> Unit = { state, error ->
        if (!isFinishing && !isDestroyed) {
            updateMcpBridgeUi(state, error)
        }
    }

    private val mcpNotificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (pendingStartMcpAfterNotif) {
            pendingStartMcpAfterNotif = false
            if (!granted) {
                Toast.makeText(
                    this,
                    "Notification permission denied — starting MCP Bridge anyway",
                    Toast.LENGTH_SHORT
                ).show()
            }
            startMcpBridgeService()
        }
    }

    private val createBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri != null) saveBackupToUri(uri)
    }

    private val importBackupLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) importBackupFromUri(uri)
    }

    private val batteryOptimizationLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        updateBatteryStatusUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingStartMcpAfterNotif = savedInstanceState?.getBoolean(KEY_PENDING_START_MCP, false) ?: false
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        sessionPrefs = SessionPrefs.getInstance(this)
        repository = DoubtRepository.getInstance(this)
        vaultRepo = VaultRepository.getInstance(this)
        activePalette = AppThemeManager.palette(this)
        AppThemeManager.applyWindowChrome(this, activePalette)

        binding.btnSettingsBack.setOnClickListener { finish() }

        applyThemePaletteToScreen()
        bindThemeSection()
        bindSessionSection()
        bindBehaviourSection()
        bindStorageSection()
        bindMcpBridgeSection()
        bindDeviceAndHelpSection()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_PENDING_START_MCP, pendingStartMcpAfterNotif)
    }

    override fun onStart() {
        super.onStart()
        McpBridgeService.addStateListener(mcpBridgeStateListener)
    }

    override fun onStop() {
        McpBridgeService.removeStateListener(mcpBridgeStateListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        updateStorageStatsUi()
        updateOcrStatsUi()
        updateTrashSummaryUi()
        updateMcpBridgeUi(McpBridgeService.currentState, McpBridgeService.lastError)
        updateBatteryStatusUi()
    }

    override fun onDestroy() {
        super.onDestroy()
    }

    private fun applyThemePaletteToScreen() {
        val p = activePalette
        binding.layoutSettingsRoot.setBackgroundColor(p.surface)
        binding.tvSettingsTopTitle.setTextColor(p.textPrimary)
        binding.btnSettingsBack.imageTintList = ColorStateList.valueOf(p.textPrimary)

        listOf(
            binding.tvOverlineAppearance,
            binding.tvOverlineSession,
            binding.tvOverlineBehaviour,
            binding.tvOverlineStorage,
            binding.tvOverlineMcp,
            binding.tvOverlineDevice
        ).forEach { AppThemeManager.applyOverline(it, p) }

        listOf(
            binding.cardSettingsAppearance,
            binding.cardSettingsSession,
            binding.cardSettingsBehaviour,
            binding.cardSettingsStorage,
            binding.cardSettingsMcp,
            binding.cardSettingsDevice
        ).forEach { AppThemeManager.applyCardChrome(it, p) }

        binding.tvAppearanceTitle.setTextColor(p.textPrimary)
        binding.tvThemeSummary.setTextColor(p.textSecondary)
        binding.tvBaseThemeLabel.setTextColor(p.textSecondary)
        binding.tvAccentLabel.setTextColor(p.textSecondary)
        binding.tvAccentSelectedName.setTextColor(p.primary)
        binding.vAppearanceDivider.setBackgroundColor(p.divider)
        AppThemeManager.applyIconTile(binding.bgAppearanceIcon, binding.ivAppearanceIcon, p.primaryContainer, p.onPrimaryContainer)

        AppThemeManager.applySwitchTint(binding.switchAutoSessionPrompt, p)
        AppThemeManager.applySwitchTint(binding.switchAskClearAfterCopy, p)
        AppThemeManager.applySwitchTint(binding.switchMcpBridge, p)

        // Update segmented tracks, dividers, and text colors across all cards
        val density = resources.displayMetrics.density
        listOf(
            binding.optDurationAsk,
            binding.optDeleteOff,
        ).forEach { option ->
            (option.parent as? LinearLayout)?.background = AppThemeManager.pillDrawable(p.surfaceLow)
        }
        binding.btnMcpCopyToken.backgroundTintList = ColorStateList.valueOf(p.primaryContainer)
        binding.btnMcpCopyToken.setTextColor(p.onPrimaryContainer)
        binding.btnMcpCopyToken.iconTint = ColorStateList.valueOf(p.onPrimaryContainer)
        binding.btnMcpRegenerateToken.setTextColor(p.textPrimary)
        binding.btnMcpRegenerateToken.iconTint = ColorStateList.valueOf(p.textSecondary)
        binding.btnMcpRegenerateToken.strokeColor = ColorStateList.valueOf(p.stroke)

        // Gently sync primary/secondary/tertiary text, icon tiles, and hairline dividers inside grouped settings cards
        val tileColorsByDrawableTag = mapOf(
            "amber" to ((if (p.isMono) p.goldContainer else p.orBg) to (if (p.isMono) p.goldText else p.orText)),
            "violet" to (p.vaultContainer to p.vaultAccent),
            "teal" to (p.noteBg to p.noteText),
            "blue" to ((if (p.isMono) p.surfaceHigh else p.primaryContainer) to p.primary),
            "danger" to (p.dangerContainer to p.danger),
            "neutral" to (p.surfaceHigh to p.textSecondary)
        )
        fun syncGroupText(view: View) {
            when (view) {
                is FrameLayout -> {
                    val tagKey = view.tag as? String
                    val icon = (view.getChildAt(0) as? android.widget.ImageView)
                    if (view !== binding.bgAppearanceIcon &&
                        view !== binding.bgMcpIcon &&
                        view !== binding.bgBatteryIcon &&
                        tagKey != null && icon != null
                    ) {
                        val (bg, fg) = tileColorsByDrawableTag[tagKey] ?: (p.surfaceHigh to p.textSecondary)
                        AppThemeManager.applyIconTile(view, icon, bg, fg)
                    } else {
                        view.children.forEach { syncGroupText(it) }
                    }
                }
                is LinearLayout -> {
                    view.children.forEach { syncGroupText(it) }
                }
                is TextView -> {
                    if (view === binding.tvAccentSelectedName || view === binding.tvMcpStatusPill ||
                        view === binding.tvBatteryStatusPill || view === binding.btnSettingsCleanOrphans ||
                        view === binding.btnSettingsScanOcr || view === binding.btnMcpCopyToken ||
                        view === binding.btnMcpRegenerateToken ||
                        view === binding.tvThemeMidnightTitle || view === binding.tvThemeMidnightSub ||
                        view === binding.tvThemeObsidianTitle || view === binding.tvThemeObsidianSub ||
                        view === binding.tvThemeWarmDarkTitle || view === binding.tvThemeWarmDarkSub ||
                        view === binding.tvThemePaperLightTitle || view === binding.tvThemePaperLightSub
                    ) return
                    val sizeSp = pxToSp(view.textSize)
                    if (view.typeface?.isBold == true && sizeSp >= 13f) {
                        view.setTextColor(p.textPrimary)
                    } else if (view.typeface?.isBold != true && sizeSp <= 11.75f) {
                        view.setTextColor(p.textTertiary)
                    } else if (view.typeface?.isBold != true && sizeSp <= 13f) {
                        view.setTextColor(p.textSecondary)
                    }
                }
                else -> {
                    if (view.javaClass == View::class.java && view !== binding.vAppearanceDivider &&
                        view.layoutParams?.height == (1f * density).toInt().coerceAtLeast(1)
                    ) {
                        view.setBackgroundColor(p.divider)
                    }
                }
            }
        }
        listOf(
            binding.cardSettingsSession,
            binding.cardSettingsBehaviour,
            binding.cardSettingsStorage,
            binding.cardSettingsMcp,
            binding.cardSettingsDevice
        ).forEach { card ->
            card.children.forEach { syncGroupText(it) }
        }

        // Keep tactile press feedback on action pills
        listOf(
            binding.btnSettingsScanOcr,
            binding.btnSettingsCleanOrphans,
            binding.btnMcpCopyToken,
            binding.btnMcpRegenerateToken
        ).forEach { MotionTokens.attachPressFeedback(it, pressedScale = 0.96f, haptic = true) }
    }

    private fun bindThemeSection() {
        val density = resources.displayMetrics.density
        val currentBase = sessionPrefs.baseTheme
        val currentAccent = sessionPrefs.accentColor
        binding.tvThemeSummary.text = "${currentBase.displayName} • ${currentAccent.displayName}"
        binding.tvAccentSelectedName.text = currentAccent.displayName

        data class BaseCardEntry(
            val theme: SessionPrefs.BaseTheme,
            val card: MaterialCardView,
            val swatch: View,
            val title: TextView,
            val sub: TextView
        )

        val entries = listOf(
            BaseCardEntry(
                SessionPrefs.BaseTheme.MIDNIGHT_SLATE,
                binding.cardThemeMidnight,
                binding.swatchPreviewMidnight,
                binding.tvThemeMidnightTitle,
                binding.tvThemeMidnightSub
            ),
            BaseCardEntry(
                SessionPrefs.BaseTheme.OBSIDIAN,
                binding.cardThemeObsidian,
                binding.swatchPreviewObsidian,
                binding.tvThemeObsidianTitle,
                binding.tvThemeObsidianSub
            ),
            BaseCardEntry(
                SessionPrefs.BaseTheme.WARM_DARK,
                binding.cardThemeWarmDark,
                binding.swatchPreviewWarmDark,
                binding.tvThemeWarmDarkTitle,
                binding.tvThemeWarmDarkSub
            ),
            BaseCardEntry(
                SessionPrefs.BaseTheme.PAPER_LIGHT,
                binding.cardThemePaperLight,
                binding.swatchPreviewPaperLight,
                binding.tvThemePaperLightTitle,
                binding.tvThemePaperLightSub
            )
        )

        val switchThemeWithRecreate = {
            recreate()
            @Suppress("DEPRECATION")
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
        }

        for (entry in entries) {
            val preview = AppThemeManager.resolvePalette(entry.theme, currentAccent)
            val isSelected = entry.theme == currentBase
            entry.card.setCardBackgroundColor(preview.surface)
            entry.card.strokeWidth = if (isSelected) (2f * density).toInt() else (1f * density).toInt()
            entry.card.strokeColor = if (isSelected) activePalette.primary else activePalette.divider
            entry.swatch.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(preview.card)
                setStroke((2f * density).toInt(), preview.primary)
            }
            entry.title.setTextColor(preview.textPrimary)
            entry.sub.setTextColor(preview.textSecondary)
            MotionTokens.attachPressFeedback(entry.card, pressedScale = 0.96f, haptic = true)
            entry.card.setOnClickListener {
                if (sessionPrefs.baseTheme != entry.theme) {
                    val nightModeChanged = sessionPrefs.baseTheme.isDark != entry.theme.isDark
                    sessionPrefs.baseTheme = entry.theme
                    // Dark <-> Light flips AppCompatDelegate night mode which already recreates the Activity.
                    if (!nightModeChanged) {
                        switchThemeWithRecreate()
                    }
                }
            }
        }

        // Step 2: 6 Smart Accent Swatches
        val row = binding.rowAccentSwatches
        row.removeAllViews()
        for (accent in SessionPrefs.AccentColor.entries) {
            val isSelected = accent == currentAccent
            val swatchColor = AppThemeManager.accentPrimary(accent, activePalette.isDark)
            val ringWrapper = FrameLayout(this).apply {
                val lp = LinearLayout.LayoutParams(0, (48f * density).toInt(), 1f)
                layoutParams = lp
                isClickable = true
                isFocusable = true
                contentDescription = "${accent.displayName} accent"
            }
            val dot = View(this).apply {
                val size = (28f * density).toInt()
                layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(swatchColor)
                    if (isSelected) {
                        setStroke((3f * density).toInt(), activePalette.textPrimary)
                    }
                }
                scaleX = if (isSelected) 1.12f else 1f
                scaleY = if (isSelected) 1.12f else 1f
            }
            ringWrapper.addView(dot)
            ringWrapper.setOnClickListener { v ->
                v.performHapticFeedback(
                    HapticFeedbackConstants.CLOCK_TICK,
                    HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
                )
                if (sessionPrefs.accentColor != accent) {
                    sessionPrefs.accentColor = accent
                    switchThemeWithRecreate()
                }
            }
            row.addView(ringWrapper)
        }
    }

    private fun bindSessionSection() {
        binding.switchAutoSessionPrompt.isChecked = sessionPrefs.askForSessionAutomatically
        binding.switchAutoSessionPrompt.setOnCheckedChangeListener { _, checked ->
            sessionPrefs.askForSessionAutomatically = checked
        }
        binding.rowAutoSessionPrompt.setOnClickListener {
            binding.switchAutoSessionPrompt.toggle()
        }

        val updateDuration = { mode: SessionPrefs.QuickDuration ->
            applySegmentSelection(
                binding.optDurationAsk to (mode == SessionPrefs.QuickDuration.ASK_EVERY_TIME),
                binding.optDuration30m to (mode == SessionPrefs.QuickDuration.THIRTY_MIN),
                binding.optDuration1h to (mode == SessionPrefs.QuickDuration.ONE_HOUR)
            )
        }
        updateDuration(sessionPrefs.defaultQuickDuration)

        binding.optDurationAsk.setOnClickListener {
            sessionPrefs.defaultQuickDuration = SessionPrefs.QuickDuration.ASK_EVERY_TIME
            updateDuration(SessionPrefs.QuickDuration.ASK_EVERY_TIME)
            MotionTokens.popView(it, 0.94f)
        }
        binding.optDuration30m.setOnClickListener {
            sessionPrefs.defaultQuickDuration = SessionPrefs.QuickDuration.THIRTY_MIN
            updateDuration(SessionPrefs.QuickDuration.THIRTY_MIN)
            MotionTokens.popView(it, 0.94f)
        }
        binding.optDuration1h.setOnClickListener {
            sessionPrefs.defaultQuickDuration = SessionPrefs.QuickDuration.ONE_HOUR
            updateDuration(SessionPrefs.QuickDuration.ONE_HOUR)
            MotionTokens.popView(it, 0.94f)
        }
    }

    private fun bindBehaviourSection() {
        binding.switchAskClearAfterCopy.isChecked = sessionPrefs.askToClearAfterCopyAll
        binding.switchAskClearAfterCopy.setOnCheckedChangeListener { _, checked ->
            sessionPrefs.askToClearAfterCopyAll = checked
        }
        binding.rowAskClearAfterCopy.setOnClickListener {
            binding.switchAskClearAfterCopy.toggle()
        }

        val updateAutoDelete = { mode: SessionPrefs.AutoDeleteMode ->
            applySegmentSelection(
                binding.optDeleteOff to (mode == SessionPrefs.AutoDeleteMode.OFF),
                binding.optDelete3d to (mode == SessionPrefs.AutoDeleteMode.DAYS_3),
                binding.optDelete7d to (mode == SessionPrefs.AutoDeleteMode.DAYS_7)
            )
        }
        updateAutoDelete(sessionPrefs.autoDeleteMode)

        val selectAutoDelete = { mode: SessionPrefs.AutoDeleteMode ->
            val previous = sessionPrefs.autoDeleteMode
            sessionPrefs.autoDeleteMode = mode
            updateAutoDelete(mode)
            if (mode.days > 0 && previous != mode) {
                runCatching {
                    AppExecutors.ioExecutor.execute {
                        val removed = repository.purgeOldDoubts(mode.days)
                        if (removed > 0) {
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                Toast.makeText(
                                    this,
                                    "Cleaned up $removed old doubt(s) (Vault kept safe)",
                                    Toast.LENGTH_SHORT
                                ).show()
                                updateStorageStatsUi()
                            }
                        }
                    }
                }
            }
        }
        binding.optDeleteOff.setOnClickListener {
            selectAutoDelete(SessionPrefs.AutoDeleteMode.OFF)
            MotionTokens.popView(it, 0.94f)
        }
        binding.optDelete3d.setOnClickListener {
            selectAutoDelete(SessionPrefs.AutoDeleteMode.DAYS_3)
            MotionTokens.popView(it, 0.94f)
        }
        binding.optDelete7d.setOnClickListener {
            selectAutoDelete(SessionPrefs.AutoDeleteMode.DAYS_7)
            MotionTokens.popView(it, 0.94f)
        }
    }

    private fun bindStorageSection() {
        updateStorageStatsUi()
        updateOcrStatsUi()
        updateTrashSummaryUi()

        binding.rowSettingsTrashBin.setOnClickListener {
            startActivity(TrashActivity.createIntent(this))
        }

        binding.btnSettingsScanOcr.setOnClickListener {
            val missing = repository.getItemsMissingOcr().size
            if (missing == 0) {
                Toast.makeText(this, "All screenshots already scanned", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (OcrHelper.isBackfillActive()) {
                Toast.makeText(this, "OCR scan already running…", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            binding.btnSettingsScanOcr.isEnabled = false
            binding.btnSettingsScanOcr.alpha = 0.65f
            binding.btnSettingsScanOcr.text = "Scanning"
            binding.tvSettingsOcrStats.text = "Scanning 0/$missing…"

            val started = OcrHelper.scanMissingOcrAsync(
                context = this,
                onProgress = { done, total ->
                    if (!isFinishing && !isDestroyed) {
                        binding.tvSettingsOcrStats.text = "Scanning $done/$total…"
                    }
                },
                onComplete = { summary ->
                    if (!isFinishing && !isDestroyed) {
                        updateOcrStatsUi()
                        val msg = buildString {
                            append("Scanned ${summary.scannedCount} screenshot")
                            if (summary.scannedCount != 1) append("s")
                            append(" • text found in ${summary.extractedCount}")
                            if (summary.failedCount > 0) append(" (${summary.failedCount} failed)")
                        }
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    }
                }
            )
            if (!started) {
                updateOcrStatsUi()
            }
        }

        binding.rowSettingsExport.setOnClickListener {
            if (isBackupInFlight) {
                Toast.makeText(this, "Backup operation already in progress…", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            DoubtShareHelper.showExportDialog(
                context = this,
                repository = repository,
                vaultRepo = vaultRepo,
                onSaveBackupFile = {
                    if (isBackupInFlight) return@showExportDialog
                    val suggestedName = "doubtbubble-backup-${LocalDate.now()}.zip"
                    try {
                        createBackupLauncher.launch(suggestedName)
                    } catch (_: Exception) {
                        Toast.makeText(this, "No document saver available on this device", Toast.LENGTH_SHORT).show()
                    }
                },
                onRestoreBackupFile = {
                    if (isBackupInFlight) return@showExportDialog
                    try {
                        importBackupLauncher.launch(
                            arrayOf(
                                "application/zip",
                                "application/x-zip-compressed",
                                "application/json",
                                "text/*",
                                "application/octet-stream"
                            )
                        )
                    } catch (_: Exception) {
                        Toast.makeText(this, "No file picker available on this device", Toast.LENGTH_SHORT).show()
                    }
                }
            )
        }

        binding.btnSettingsCleanOrphans.setOnClickListener {
            if (backupExecutor.isShutdown || isCleaningOrphans) return@setOnClickListener
            isCleaningOrphans = true
            binding.btnSettingsCleanOrphans.isEnabled = false
            binding.btnSettingsCleanOrphans.alpha = 0.65f
            try {
                backupExecutor.execute {
                    val before = repository.getStorageStats()
                    val deleted = repository.cleanOrphanCaptureFiles()
                    val after = repository.getStorageStats()
                    runOnUiThread {
                        isCleaningOrphans = false
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        updateStorageStatsUi(after)
                        if (deleted > 0) {
                            val freedBytes = (before.orphanBytes - after.orphanBytes).coerceAtLeast(0L)
                            val fileWord = if (deleted == 1) "file" else "files"
                            Toast.makeText(
                                this,
                                "Cleaned $deleted unused $fileWord (${formatBytes(freedBytes)} freed)",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            Toast.makeText(this, "Storage is already tidy", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } catch (_: Exception) {
                isCleaningOrphans = false
                binding.btnSettingsCleanOrphans.isEnabled = true
                binding.btnSettingsCleanOrphans.alpha = 1f
            }
        }
    }

    private fun updateTrashSummaryUi() {
        val count = repository.getTrashedCount()
        binding.tvSettingsTrashSummary.text = when (count) {
            0 -> "Trash is empty"
            1 -> "1 item in Trash"
            else -> "$count items in Trash"
        }
    }

    private fun updateOcrStatsUi() {
        if (OcrHelper.isBackfillActive()) {
            binding.btnSettingsScanOcr.isEnabled = false
            binding.btnSettingsScanOcr.alpha = 0.65f
            binding.btnSettingsScanOcr.text = "Scanning"
            return
        }
        runCatching {
            AppExecutors.ioExecutor.execute {
                val missingCount = repository.getItemsMissingOcr().size
                runOnUiThread {
                    if (isFinishing || isDestroyed || OcrHelper.isBackfillActive()) return@runOnUiThread
                    val hasMissing = missingCount > 0
                    val shotWord = if (missingCount == 1) "screenshot" else "screenshots"
                    binding.tvSettingsOcrStats.text = if (hasMissing) {
                        "$missingCount $shotWord pending offline OCR"
                    } else {
                        "All screenshots scanned • searchable via AI"
                    }
                    binding.btnSettingsScanOcr.isEnabled = hasMissing
                    binding.btnSettingsScanOcr.alpha = if (hasMissing) 1f else 0.45f
                    binding.btnSettingsScanOcr.text = if (hasMissing) "Scan" else "Done"
                    val p = activePalette
                    val btnTextColor = if (hasMissing) p.onPrimaryContainer else p.textSecondary
                    val btnBgColor = ColorStateList.valueOf(if (hasMissing) p.primaryContainer else p.surfaceHigh)
                    binding.btnSettingsScanOcr.setTextColor(btnTextColor)
                    binding.btnSettingsScanOcr.backgroundTintList = btnBgColor
                }
            }
        }
    }

    private fun bindMcpBridgeSection() {
        updateMcpBridgeUi(McpBridgeService.currentState, McpBridgeService.lastError)

        binding.switchMcpBridge.setOnCheckedChangeListener { _, checked ->
            if (suppressMcpSwitchCallback) return@setOnCheckedChangeListener
            if (checked) {
                requestStartMcpBridge()
            } else {
                stopMcpBridgeService()
            }
        }
        binding.rowMcpBridgeToggle.setOnClickListener {
            binding.switchMcpBridge.toggle()
        }

        binding.btnMcpCopyToken.setOnClickListener {
            val token = McpBridgePrefs.getOrCreateToken(this)
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("DoubtBubble MCP Token", token)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                clip.description.extras = PersistableBundle().apply {
                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            clipboard.setPrimaryClip(clip)
            Toast.makeText(this, "MCP token copied to clipboard", Toast.LENGTH_SHORT).show()
        }

        binding.btnMcpRegenerateToken.setOnClickListener {
            if (isFinishing || isDestroyed) return@setOnClickListener
            AppThemeManager.showStyledDialog(
                MaterialAlertDialogBuilder(this)
                    .setTitle("Regenerate MCP Token?")
                    .setMessage("Any connected client using the previous token will get 401 Unauthorized until updated.")
                    .setPositiveButton("Regenerate") { _, _ ->
                        val newToken = McpBridgePrefs.regenerateToken(this)
                        if (!isFinishing && !isDestroyed) {
                            binding.tvMcpTokenPreview.text = McpBridgePrefs.maskToken(newToken)
                            Toast.makeText(this, "New MCP token generated", Toast.LENGTH_SHORT).show()
                        }
                    }
                    .setNegativeButton("Cancel", null),
                activePalette
            )
        }
    }

    private fun requestStartMcpBridge() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                pendingStartMcpAfterNotif = true
                mcpNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        startMcpBridgeService()
    }

    private fun startMcpBridgeService() {
        try {
            updateMcpBridgeUi(McpBridgeService.State.STARTING, null)
            ContextCompat.startForegroundService(this, McpBridgeService.startIntent(this))
        } catch (e: Exception) {
            val err = e.message ?: "unknown error"
            updateMcpBridgeUi(McpBridgeService.State.ERROR, err)
            Toast.makeText(
                this,
                "Could not start MCP Bridge: $err",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun stopMcpBridgeService() {
        if (!McpBridgeService.isRunning && McpBridgeService.currentState == McpBridgeService.State.ERROR) {
            McpBridgeService.clearErrorIfStopped()
            updateMcpBridgeUi(McpBridgeService.State.STOPPED, null)
            return
        }
        try {
            startService(McpBridgeService.stopIntent(this))
        } catch (_: Exception) {
            runCatching { stopService(McpBridgeService.stopIntent(this)) }
        }
        if (!McpBridgeService.isRunning) {
            updateMcpBridgeUi(McpBridgeService.currentState, McpBridgeService.lastError)
        }
    }

    private fun updateMcpBridgeUi(state: McpBridgeService.State, error: String?) {
        val isActive = state == McpBridgeService.State.RUNNING || state == McpBridgeService.State.STARTING
        suppressMcpSwitchCallback = true
        binding.switchMcpBridge.isChecked = isActive
        suppressMcpSwitchCallback = false

        val token = McpBridgePrefs.getOrCreateToken(this)
        binding.tvMcpTokenPreview.text = McpBridgePrefs.maskToken(token)

        val p = activePalette
        when (state) {
            McpBridgeService.State.RUNNING -> {
                binding.tvMcpBridgeStatus.text = "Running on ${McpHttpServer.DEFAULT_HOST}:${McpHttpServer.DEFAULT_PORT}"
                binding.tvMcpStatusPill.text = "Running"
                binding.tvMcpStatusPill.background = AppThemeManager.pillDrawable(p.successContainer)
                binding.tvMcpStatusPill.setTextColor(p.success)
                AppThemeManager.applyIconTile(binding.bgMcpIcon, binding.ivMcpIcon, p.successContainer, p.success)
            }
            McpBridgeService.State.STARTING -> {
                binding.tvMcpBridgeStatus.text = "Starting on ${McpHttpServer.DEFAULT_HOST}:${McpHttpServer.DEFAULT_PORT}…"
                binding.tvMcpStatusPill.text = "Starting"
                binding.tvMcpStatusPill.background = AppThemeManager.pillDrawable(p.orBg)
                binding.tvMcpStatusPill.setTextColor(p.orText)
                AppThemeManager.applyIconTile(binding.bgMcpIcon, binding.ivMcpIcon, p.orBg, p.orText)
            }
            McpBridgeService.State.ERROR -> {
                binding.tvMcpBridgeStatus.text = error?.takeIf { it.isNotBlank() }
                    ?: "Failed to bind ${McpHttpServer.DEFAULT_HOST}:${McpHttpServer.DEFAULT_PORT}"
                binding.tvMcpStatusPill.text = "Error"
                binding.tvMcpStatusPill.background = AppThemeManager.pillDrawable(p.dangerContainer)
                binding.tvMcpStatusPill.setTextColor(p.danger)
                AppThemeManager.applyIconTile(binding.bgMcpIcon, binding.ivMcpIcon, p.dangerContainer, p.danger)
            }
            McpBridgeService.State.STOPPED -> {
                binding.tvMcpBridgeStatus.text = "Stopped"
                binding.tvMcpStatusPill.text = "Stopped"
                binding.tvMcpStatusPill.background = AppThemeManager.pillDrawable(p.surfaceHigh)
                binding.tvMcpStatusPill.setTextColor(p.textSecondary)
                AppThemeManager.applyIconTile(binding.bgMcpIcon, binding.ivMcpIcon, p.noteBg, p.noteText)
            }
        }
    }

    private fun bindDeviceAndHelpSection() {
        updateBatteryStatusUi()
        binding.rowSettingsBattery.setOnClickListener {
            promptBatteryOptimization()
        }
        binding.rowSettingsGestureGuide.setOnClickListener {
            SettingsDialog.showGestureGuideDialog(this)
        }
        binding.tvAppVersionInfo.text = resolveVersionLabel()
    }

    private fun updateStorageStatsUi(stats: DoubtRepository.StorageStats? = null) {
        if (stats == null) {
            runCatching {
                AppExecutors.ioExecutor.execute {
                    val fetched = repository.getStorageStats()
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            updateStorageStatsUi(fetched)
                        }
                    }
                }
            }
            return
        }
        val shotWord = if (stats.screenshotCount == 1) "screenshot" else "screenshots"
        val summary = buildString {
            append("${stats.screenshotCount} $shotWord • ${formatBytes(stats.totalBytes)}")
            if (stats.orphanFileCount > 0) {
                val fileWord = if (stats.orphanFileCount == 1) "unused file" else "unused files"
                append("\n${stats.orphanFileCount} $fileWord (${formatBytes(stats.orphanBytes)})")
            }
        }
        binding.tvSettingsStorageStats.text = summary
        val hasOrphans = stats.orphanFileCount > 0
        binding.btnSettingsCleanOrphans.isEnabled = hasOrphans && !isCleaningOrphans
        binding.btnSettingsCleanOrphans.alpha = when {
            isCleaningOrphans -> 0.65f
            hasOrphans -> 1f
            else -> 0.45f
        }
        binding.btnSettingsCleanOrphans.text = if (hasOrphans) {
            "Clean"
        } else {
            "Tidy"
        }
        val p = activePalette
        val btnTextColor = if (hasOrphans) p.danger else p.textSecondary
        val btnBgColor = ColorStateList.valueOf(if (hasOrphans) p.dangerContainer else p.surfaceHigh)
        binding.btnSettingsCleanOrphans.setTextColor(btnTextColor)
        binding.btnSettingsCleanOrphans.backgroundTintList = btnBgColor
    }

    private fun updateBatteryStatusUi() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val unrestricted = pm.isIgnoringBatteryOptimizations(packageName)
        val p = activePalette
        if (unrestricted) {
            binding.tvBatteryStatusPill.text = "Unrestricted"
            binding.tvBatteryStatusPill.background = AppThemeManager.pillDrawable(p.successContainer)
            binding.tvBatteryStatusPill.setTextColor(p.success)
            AppThemeManager.applyIconTile(binding.bgBatteryIcon, binding.ivBatteryIcon, p.successContainer, p.success)
        } else {
            binding.tvBatteryStatusPill.text = "Optimize off"
            binding.tvBatteryStatusPill.background = AppThemeManager.pillDrawable(p.orBg)
            binding.tvBatteryStatusPill.setTextColor(p.orText)
            AppThemeManager.applyIconTile(binding.bgBatteryIcon, binding.ivBatteryIcon, p.orBg, p.orText)
        }
    }

    @SuppressLint("BatteryLife")
    private fun promptBatteryOptimization() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            Toast.makeText(
                this,
                "Battery optimization is already unrestricted for DoubtBubble",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle("Keep Floating Bubble Alive")
                .setMessage("To prevent your phone (especially Vivo/OEM battery savers) from killing the floating bubble mid-paper, allow unrestricted background battery usage.")
                .setPositiveButton("Allow") { _, _ ->
                    try {
                        val intent = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                        batteryOptimizationLauncher.launch(intent)
                    } catch (_: Exception) {
                        Toast.makeText(this, "Could not open battery settings on this device", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("Not Now", null),
            activePalette
        )
    }

    private fun applySegmentSelection(vararg options: Pair<TextView, Boolean>) {
        AppThemeManager.applySegmentSelection(activePalette, resources.displayMetrics.density, *options)
    }

    private fun saveBackupToUri(uri: Uri) {
        if (backupExecutor.isShutdown) return
        if (isBackupInFlight) {
            Toast.makeText(this, "Backup operation already in progress…", Toast.LENGTH_SHORT).show()
            return
        }
        isBackupInFlight = true
        Toast.makeText(this, "Saving backup archive…", Toast.LENGTH_SHORT).show()
        try {
            backupExecutor.execute {
                val outcome = try {
                    val exportResult = contentResolver.openOutputStream(uri)?.use { out ->
                        repository.exportBackupArchiveToStream(out, vaultRepo)
                    } ?: throw IllegalStateException("Could not open output stream")
                    Result.success(exportResult)
                } catch (e: Exception) {
                    Result.failure(e)
                }
                runOnUiThread {
                    isBackupInFlight = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    outcome.onSuccess { res ->
                        DoubtShareHelper.presentBackupExportResult(this, res)
                    }.onFailure { err ->
                        Toast.makeText(
                            this,
                            "Failed to save backup archive: ${err.message ?: "I/O error"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            isBackupInFlight = false
            Toast.makeText(this, "Backup executor busy — please try again", Toast.LENGTH_SHORT).show()
        }
    }

    private fun importBackupFromUri(uri: Uri) {
        if (backupExecutor.isShutdown) return
        if (isBackupInFlight) {
            Toast.makeText(this, "Backup operation already in progress…", Toast.LENGTH_SHORT).show()
            return
        }
        isBackupInFlight = true
        Toast.makeText(this, "Importing backup…", Toast.LENGTH_SHORT).show()
        try {
            backupExecutor.execute {
                val outcome = try {
                    val declaredSize = try {
                        contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                    } catch (_: Exception) {
                        -1L
                    }
                    if (declaredSize > MAX_BACKUP_ARCHIVE_BYTES) {
                        throw IllegalArgumentException(
                            "Backup file is too large (max ${MAX_BACKUP_ARCHIVE_BYTES / (1024 * 1024)} MB)"
                        )
                    }
                    val result = contentResolver.openInputStream(uri)?.use { input ->
                        repository.importBackupArchive(
                            inputStream = input,
                            vaultRepo = vaultRepo,
                            maxCompressedBytes = MAX_BACKUP_ARCHIVE_BYTES
                        )
                    } ?: throw IllegalArgumentException("Could not read selected file")
                    Result.success(result)
                } catch (e: Exception) {
                    Result.failure(e)
                }

                runOnUiThread {
                    isBackupInFlight = false
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    outcome.onSuccess { res ->
                        DoubtShareHelper.presentBackupImportResult(this, res)
                        updateStorageStatsUi()
                    }.onFailure { err ->
                        Toast.makeText(
                            this,
                            "Restore failed: ${err.message ?: "Invalid backup file"}",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            isBackupInFlight = false
            Toast.makeText(this, "Backup executor busy — please try again", Toast.LENGTH_SHORT).show()
        }
    }

    private fun resolveVersionLabel(): String {
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                info.versionCode.toLong()
            }
            "Version ${info.versionName} (Build $code) • 100% Offline"
        } catch (_: Exception) {
            "100% Offline local storage • No account needed"
        }
    }

    private fun pxToSp(px: Float): Float {
        val dm = resources.displayMetrics
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            TypedValue.deriveDimension(TypedValue.COMPLEX_UNIT_SP, px, dm)
        } else {
            @Suppress("DEPRECATION")
            val sd = dm.scaledDensity
            if (sd > 0f) px / sd else px
        }
    }

    private fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            safe >= 1024L -> String.format(Locale.US, "%.0f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }

    companion object {
        private const val MAX_BACKUP_ARCHIVE_BYTES = BackupArchiveManager.MAX_COMPRESSED_ARCHIVE_BYTES
        private const val KEY_PENDING_START_MCP = "pending_start_mcp_after_notif"

        fun createIntent(context: Context): Intent = Intent(context, SettingsActivity::class.java)
    }
}
