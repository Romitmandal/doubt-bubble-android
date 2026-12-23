package com.romit.doubtbubble.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.McpBridgePrefs
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.data.VaultRepository
import com.romit.doubtbubble.databinding.ActivitySettingsBinding
import com.romit.doubtbubble.service.McpBridgeService
import com.romit.doubtbubble.service.McpHttpServer
import com.romit.doubtbubble.service.OcrHelper
import java.io.InputStreamReader
import java.time.LocalDate
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class SettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySettingsBinding
    private lateinit var sessionPrefs: SessionPrefs
    private lateinit var repository: DoubtRepository
    private lateinit var vaultRepo: VaultRepository
    private val backupExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var suppressMcpSwitchCallback = false
    private var pendingStartMcpAfterNotif = false

    private val mcpBridgeRunningListener: (Boolean) -> Unit = { running ->
        if (!isFinishing && !isDestroyed) {
            updateMcpBridgeUi(running)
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
        ActivityResultContracts.CreateDocument("application/json")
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
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        sessionPrefs = SessionPrefs.getInstance(this)
        repository = DoubtRepository.getInstance(this)
        vaultRepo = VaultRepository.getInstance(this)

        binding.btnSettingsBack.setOnClickListener { finish() }

        bindThemeSection()
        bindSessionSection()
        bindBehaviourSection()
        bindStorageSection()
        bindMcpBridgeSection()
        bindDeviceAndHelpSection()
    }

    override fun onStart() {
        super.onStart()
        McpBridgeService.addRunningListener(mcpBridgeRunningListener)
    }

    override fun onStop() {
        McpBridgeService.removeRunningListener(mcpBridgeRunningListener)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        updateStorageStatsUi()
        updateOcrStatsUi()
        updateTrashSummaryUi()
        updateMcpBridgeUi(McpBridgeService.isRunning)
        updateBatteryStatusUi()
    }

    override fun onDestroy() {
        super.onDestroy()
        backupExecutor.shutdownNow()
    }

    private fun bindThemeSection() {
        val updateSelection = { mode: SessionPrefs.ThemeMode ->
            applySegmentSelection(
                binding.optThemeSystem to (mode == SessionPrefs.ThemeMode.SYSTEM),
                binding.optThemeLight to (mode == SessionPrefs.ThemeMode.LIGHT),
                binding.optThemeDark to (mode == SessionPrefs.ThemeMode.DARK)
            )
            binding.tvThemeSummary.text = when (mode) {
                SessionPrefs.ThemeMode.SYSTEM -> "Follows your device theme"
                SessionPrefs.ThemeMode.LIGHT -> "Always use crisp Light mode"
                SessionPrefs.ThemeMode.DARK -> "Always use quiet Dark mode"
            }
        }
        updateSelection(sessionPrefs.themeMode)

        val pickTheme = { mode: SessionPrefs.ThemeMode ->
            if (sessionPrefs.themeMode != mode) {
                updateSelection(mode)
                sessionPrefs.themeMode = mode
            }
        }
        binding.optThemeSystem.setOnClickListener { pickTheme(SessionPrefs.ThemeMode.SYSTEM) }
        binding.optThemeLight.setOnClickListener { pickTheme(SessionPrefs.ThemeMode.LIGHT) }
        binding.optThemeDark.setOnClickListener { pickTheme(SessionPrefs.ThemeMode.DARK) }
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
                val removed = repository.purgeOldDoubts(mode.days)
                if (removed > 0) {
                    Toast.makeText(
                        this,
                        "Cleaned up $removed old doubt(s) (Vault kept safe)",
                        Toast.LENGTH_SHORT
                    ).show()
                    updateStorageStatsUi()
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
            DoubtShareHelper.showExportDialog(
                context = this,
                repository = repository,
                vaultRepo = vaultRepo,
                onSaveBackupFile = {
                    val suggestedName = "doubtbubble-backup-${LocalDate.now()}.json"
                    try {
                        createBackupLauncher.launch(suggestedName)
                    } catch (_: Exception) {
                        Toast.makeText(this, "No document saver available on this device", Toast.LENGTH_SHORT).show()
                    }
                },
                onRestoreBackupFile = {
                    try {
                        importBackupLauncher.launch(arrayOf("application/json", "text/*"))
                    } catch (_: Exception) {
                        Toast.makeText(this, "No file picker available on this device", Toast.LENGTH_SHORT).show()
                    }
                }
            )
        }

        binding.btnSettingsCleanOrphans.setOnClickListener {
            val before = repository.getStorageStats()
            val deleted = repository.cleanOrphanCaptureFiles()
            val after = repository.getStorageStats()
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
        val missingCount = repository.getItemsMissingOcr().size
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
        val btnTextColor = ContextCompat.getColor(
            this,
            if (hasMissing) R.color.on_primary_container else R.color.text_secondary
        )
        val btnBgColor = ContextCompat.getColorStateList(
            this,
            if (hasMissing) R.color.primary_container else R.color.surface_container_high
        )
        binding.btnSettingsScanOcr.setTextColor(btnTextColor)
        binding.btnSettingsScanOcr.backgroundTintList = btnBgColor
    }

    private fun bindMcpBridgeSection() {
        updateMcpBridgeUi(McpBridgeService.isRunning)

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
            clipboard.setPrimaryClip(ClipData.newPlainText("DoubtBubble MCP Token", token))
            Toast.makeText(this, "MCP token copied to clipboard", Toast.LENGTH_SHORT).show()
        }

        binding.btnMcpRegenerateToken.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Regenerate MCP Token?")
                .setMessage("Any connected client using the previous token will get 401 Unauthorized until updated.")
                .setPositiveButton("Regenerate") { _, _ ->
                    val newToken = McpBridgePrefs.regenerateToken(this)
                    binding.tvMcpTokenPreview.text = McpBridgePrefs.maskToken(newToken)
                    Toast.makeText(this, "New MCP token generated", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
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
            ContextCompat.startForegroundService(this, McpBridgeService.startIntent(this))
            binding.tvMcpBridgeStatus.text = "Starting on ${McpHttpServer.DEFAULT_HOST}:${McpHttpServer.DEFAULT_PORT}…"
        } catch (e: Exception) {
            updateMcpBridgeUi(false)
            Toast.makeText(
                this,
                "Could not start MCP Bridge: ${e.message ?: "unknown error"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun stopMcpBridgeService() {
        try {
            startService(McpBridgeService.stopIntent(this))
        } catch (_: Exception) {
            stopService(McpBridgeService.stopIntent(this))
        }
        updateMcpBridgeUi(false)
    }

    private fun updateMcpBridgeUi(running: Boolean) {
        suppressMcpSwitchCallback = true
        binding.switchMcpBridge.isChecked = running
        suppressMcpSwitchCallback = false

        val token = McpBridgePrefs.getOrCreateToken(this)
        binding.tvMcpTokenPreview.text = McpBridgePrefs.maskToken(token)

        if (running) {
            binding.tvMcpBridgeStatus.text = "Running on ${McpHttpServer.DEFAULT_HOST}:${McpHttpServer.DEFAULT_PORT}"
            binding.tvMcpStatusPill.text = "Running"
            binding.tvMcpStatusPill.setBackgroundResource(R.drawable.bg_status_pill_ok)
            binding.tvMcpStatusPill.setTextColor(ContextCompat.getColor(this, R.color.success))
            binding.bgMcpIcon.backgroundTintList = ContextCompat.getColorStateList(this, R.color.settings_bg_green)
            binding.ivMcpIcon.imageTintList = ContextCompat.getColorStateList(this, R.color.settings_tint_green)
        } else {
            binding.tvMcpBridgeStatus.text = "Stopped"
            binding.tvMcpStatusPill.text = "Stopped"
            binding.tvMcpStatusPill.setBackgroundResource(R.drawable.bg_status_pill_neutral)
            binding.tvMcpStatusPill.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            binding.bgMcpIcon.backgroundTintList = ContextCompat.getColorStateList(this, R.color.settings_bg_teal)
            binding.ivMcpIcon.imageTintList = ContextCompat.getColorStateList(this, R.color.settings_tint_teal)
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

    private fun updateStorageStatsUi(stats: DoubtRepository.StorageStats = repository.getStorageStats()) {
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
        binding.btnSettingsCleanOrphans.isEnabled = hasOrphans
        binding.btnSettingsCleanOrphans.alpha = if (hasOrphans) 1f else 0.45f
        binding.btnSettingsCleanOrphans.text = if (hasOrphans) {
            "Clean"
        } else {
            "Tidy"
        }
        val btnTextColor = ContextCompat.getColor(
            this,
            if (hasOrphans) R.color.danger else R.color.text_secondary
        )
        val btnBgColor = ContextCompat.getColorStateList(
            this,
            if (hasOrphans) R.color.danger_container else R.color.surface_container_high
        )
        binding.btnSettingsCleanOrphans.setTextColor(btnTextColor)
        binding.btnSettingsCleanOrphans.backgroundTintList = btnBgColor
    }

    private fun updateBatteryStatusUi() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val unrestricted = pm.isIgnoringBatteryOptimizations(packageName)
        if (unrestricted) {
            binding.tvBatteryStatusPill.text = "Unrestricted"
            binding.tvBatteryStatusPill.setBackgroundResource(R.drawable.bg_status_pill_ok)
            binding.tvBatteryStatusPill.setTextColor(ContextCompat.getColor(this, R.color.success))
            binding.bgBatteryIcon.backgroundTintList = ContextCompat.getColorStateList(this, R.color.settings_bg_green)
            binding.ivBatteryIcon.imageTintList = ContextCompat.getColorStateList(this, R.color.settings_tint_green)
        } else {
            binding.tvBatteryStatusPill.text = "Optimize off"
            binding.tvBatteryStatusPill.setBackgroundResource(R.drawable.bg_status_pill_warn)
            binding.tvBatteryStatusPill.setTextColor(ContextCompat.getColor(this, R.color.category_or_text))
            binding.bgBatteryIcon.backgroundTintList = ContextCompat.getColorStateList(this, R.color.settings_bg_amber)
            binding.ivBatteryIcon.imageTintList = ContextCompat.getColorStateList(this, R.color.settings_tint_amber)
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
            .setNegativeButton("Not Now", null)
            .show()
    }

    private fun applySegmentSelection(vararg options: Pair<TextView, Boolean>) {
        val activeTextColor = ContextCompat.getColor(this, R.color.text_primary)
        val inactiveTextColor = ContextCompat.getColor(this, R.color.text_secondary)
        for ((view, selected) in options) {
            if (selected) {
                view.setBackgroundResource(R.drawable.bg_segmented_thumb)
                view.setTextColor(activeTextColor)
                view.elevation = 1.5f * resources.displayMetrics.density
            } else {
                view.background = null
                view.setTextColor(inactiveTextColor)
                view.elevation = 0f
            }
        }
    }

    private fun saveBackupToUri(uri: Uri) {
        if (backupExecutor.isShutdown) return
        Toast.makeText(this, "Saving backup…", Toast.LENGTH_SHORT).show()
        try {
            backupExecutor.execute {
                val ok = try {
                    val json = repository.exportBackupV2Json(vaultRepo)
                    contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: throw IllegalStateException("Could not open output stream")
                    true
                } catch (_: Exception) {
                    false
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this,
                            if (ok) "Backup saved (.json)" else "Failed to save backup file",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun importBackupFromUri(uri: Uri) {
        if (backupExecutor.isShutdown) return
        Toast.makeText(this, "Importing backup…", Toast.LENGTH_SHORT).show()
        try {
            backupExecutor.execute {
                val outcome = try {
                    val declaredSize = try {
                        contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                    } catch (_: Exception) {
                        -1L
                    }
                    if (declaredSize > MAX_BACKUP_BYTES) {
                        throw IllegalArgumentException("Backup file is too large (max 10 MB)")
                    }
                    val raw = contentResolver.openInputStream(uri)?.use { input ->
                        val reader = InputStreamReader(input, Charsets.UTF_8)
                        val sb = StringBuilder()
                        val buf = CharArray(8192)
                        var total = 0
                        while (true) {
                            val read = reader.read(buf)
                            if (read < 0) break
                            total += read
                            if (total > MAX_BACKUP_BYTES) {
                                throw IllegalArgumentException("Backup file is too large (max 10 MB)")
                            }
                            sb.append(buf, 0, read)
                        }
                        sb.toString()
                    } ?: throw IllegalArgumentException("Could not read selected file")
                    repository.importBackupJson(raw, vaultRepo)
                } catch (e: Exception) {
                    e.message ?: "Invalid backup file"
                }

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (outcome is DoubtRepository.BackupImportResult) {
                        val summary = "Restored ${outcome.importedDoubts} item(s)" +
                            if (outcome.importedSubjects > 0 || outcome.importedChapters > 0) {
                                ", ${outcome.importedSubjects} subject(s), ${outcome.importedChapters} chapter(s)"
                            } else {
                                ""
                            } +
                            if (outcome.skippedDuplicates > 0) {
                                " (${outcome.skippedDuplicates} duplicate(s) skipped)"
                            } else {
                                ""
                            }
                        Toast.makeText(this, summary, Toast.LENGTH_LONG).show()
                        updateStorageStatsUi()
                    } else {
                        Toast.makeText(this, "Restore failed: $outcome", Toast.LENGTH_LONG).show()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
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

    private fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            safe >= 1024L -> String.format(Locale.US, "%.0f KB", safe / 1024.0)
            else -> "$safe B"
        }
    }

    companion object {
        private const val MAX_BACKUP_BYTES = 10L * 1024L * 1024L

        fun createIntent(context: Context): Intent = Intent(context, SettingsActivity::class.java)
    }
}
