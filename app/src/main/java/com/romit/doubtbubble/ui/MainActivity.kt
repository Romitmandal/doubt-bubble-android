package com.romit.doubtbubble.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.DoubtRepository.DoubtFilter
import com.romit.doubtbubble.data.DoubtRepository.SessionGroup
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.databinding.ActivityMainBinding
import com.romit.doubtbubble.databinding.DialogEditDoubtBinding
import com.romit.doubtbubble.model.DoubtItem
import com.romit.doubtbubble.service.OverlayService
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: DoubtRepository
    private lateinit var sessionPrefs: SessionPrefs
    private lateinit var adapter: DoubtAdapter
    private val dialogThumbExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var currentFilter: DoubtFilter = DoubtFilter.ALL
    private var pendingStartAfterPermissions = false
    private var pendingProjectionOnly = false
    private var openedForProjectionOnly = false
    private var hasPromptedBatteryThisSession = false
    private var isUpdatingPrefixUi = false

    private val overlayPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(this)) {
            if (pendingStartAfterPermissions) {
                continueStartOverlayFlow()
            }
        } else {
            pendingStartAfterPermissions = false
            updateBubbleStatusUi()
            Toast.makeText(
                this,
                "Overlay permission is required for the floating bubble",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        if (pendingStartAfterPermissions) {
            continueStartOverlayFlowAfterNotifications()
        }
    }

    private val batteryOptimizationLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (pendingStartAfterPermissions) {
            requestMediaProjection(projectionOnly = false)
        }
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val wasProjectionOnly = pendingProjectionOnly
        val shouldReturnToPaper = openedForProjectionOnly
        pendingProjectionOnly = false
        openedForProjectionOnly = false

        if (wasProjectionOnly) {
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                sendProjectionToService(result.resultCode, result.data!!)
                if (shouldReturnToPaper) {
                    moveTaskToBack(true)
                }
            } else {
                Toast.makeText(this, "Screenshot permission declined", Toast.LENGTH_SHORT).show()
            }
            updateBubbleStatusUi()
            return@registerForActivityResult
        }

        pendingStartAfterPermissions = false
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            launchOverlayService(result.resultCode, result.data)
        } else {
            Toast.makeText(
                this,
                "Bubble started (notes only). Tap Enable Capture for screenshots.",
                Toast.LENGTH_SHORT
            ).show()
            launchOverlayService(null, null)
        }
    }

    private val repoListener: () -> Unit = {
        refreshDoubts()
    }

    private val sessionPrefsListener: () -> Unit = {
        updateActiveSessionUi()
    }

    private val serviceRunningListener: (Boolean) -> Unit = {
        updateBubbleStatusUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = DoubtRepository.getInstance(this)
        sessionPrefs = SessionPrefs.getInstance(this)

        val autoDeleteDays = sessionPrefs.autoDeleteMode.days
        if (autoDeleteDays > 0) {
            repository.purgeOldDoubts(autoDeleteDays)
        }

        adapter = DoubtAdapter(
            onCopySession = { session -> handleCopySession(session) },
            onShareAllSession = { session -> showShareSessionFilterDialog(session) },
            onClearSession = { session -> confirmClearSession(session) },
            onItemClick = { item -> showEditDialog(item) },
            onThumbnailClick = { item ->
                ImageViewerDialog.show(this, item) { shareDoubt(it) }
            },
            onShareClick = { item -> shareDoubt(item) },
            onSetSolved = { item, solved -> repository.setSolved(item.id, solved) },
            onMoveClick = { item -> showMoveToSessionDialog(item) },
            onDeleteClick = { item -> confirmDelete(item) },
            onDoubtNoteClick = { item -> showEditDialog(item, focusDoubtNote = true) }
        )

        binding.rvDoubts.layoutManager = LinearLayoutManager(this)
        binding.rvDoubts.adapter = adapter

        // Restore persisted session prefix (may be blank if user explicitly cleared it).
        val restoredPrefix = sessionPrefs.sessionNamePrefix
        syncPrefixInputUi(restoredPrefix)
        binding.etSessionPrefix.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val raw = s?.toString().orEmpty()
                binding.btnClearSessionPrefix.visibility = if (raw.isBlank()) View.GONE else View.VISIBLE
                if (!isUpdatingPrefixUi) {
                    sessionPrefs.sessionNamePrefix = raw
                }
            }
        })
        binding.btnClearSessionPrefix.setOnClickListener {
            sessionPrefs.clearSessionNamePrefix()
            syncPrefixInputUi("")
        }

        binding.chipGroupFilter.setOnCheckedStateChangeListener { _, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: R.id.chipFilterAll
            currentFilter = when (checkedId) {
                R.id.chipFilterSkipped -> DoubtFilter.SKIPPED_OR
                R.id.chipFilterDoubts -> DoubtFilter.DOUBTS
                R.id.chipFilterSolved -> DoubtFilter.SOLVED
                else -> DoubtFilter.ALL
            }
            refreshDoubts()
        }

        binding.btnExportAll.setOnClickListener {
            showExportDialog()
        }

        binding.btnSettings.setOnClickListener {
            SettingsDialog.show(
                context = this,
                sessionPrefs = sessionPrefs,
                onExportRequested = { showExportDialog() },
                onBatteryCheckRequested = { promptBatteryOptimization(forcePrompt = true) },
                onAutoDeleteChanged = { days ->
                    val removed = repository.purgeOldDoubts(days)
                    if (removed > 0) {
                        Toast.makeText(
                            this,
                            "Cleaned up $removed old doubt(s)",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            )
        }

        binding.btnNewSession.setOnClickListener {
            val active = sessionPrefs.getActiveSession()
            SessionDialDialog.show(
                context = this,
                initialStartMillis = active?.startMillis,
                initialEndMillis = active?.endMillis,
                initialLabel = active?.label.orEmpty()
            ) { startMs, endMs, label ->
                val created = sessionPrefs.saveOrUpdateActiveSession(startMs, endMs, label)
                if (created.label.isNotBlank()) {
                    sessionPrefs.sessionNamePrefix = created.label
                    syncPrefixInputUi(created.label)
                }
                updateActiveSessionUi()
                Toast.makeText(
                    this,
                    "Session locked: ${sessionPrefs.formatStripSummary(created)}",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        binding.btnMainResetSession.setOnClickListener {
            sessionPrefs.resetSession()
            updateActiveSessionUi()
            Toast.makeText(this, "Session reset", Toast.LENGTH_SHORT).show()
        }

        binding.btnEnableCapture.setOnClickListener {
            openedForProjectionOnly = false
            requestMediaProjection(projectionOnly = true)
        }

        binding.switchBubble.setOnClickListener {
            val shouldStart = binding.switchBubble.isChecked
            if (shouldStart) {
                startOverlayFlow()
            } else {
                pendingStartAfterPermissions = false
                stopService(Intent(this, OverlayService::class.java))
                updateBubbleStatusUi()
            }
        }

        handleProjectionRequestIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleProjectionRequestIntent(intent)
    }

    private fun handleProjectionRequestIntent(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_REQUEST_PROJECTION, false) == true) {
            intent.removeExtra(EXTRA_REQUEST_PROJECTION)
            if (OverlayService.isRunning) {
                openedForProjectionOnly = true
                requestMediaProjection(projectionOnly = true)
            } else {
                openedForProjectionOnly = false
                startOverlayFlow()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        repository.addListener(repoListener)
        sessionPrefs.addListener(sessionPrefsListener)
        OverlayService.addRunningListener(serviceRunningListener)
        refreshDoubts()
        updateBubbleStatusUi()
        updateActiveSessionUi()
    }

    override fun onStop() {
        super.onStop()
        repository.removeListener(repoListener)
        sessionPrefs.removeListener(sessionPrefsListener)
        OverlayService.removeRunningListener(serviceRunningListener)
    }

    override fun onResume() {
        super.onResume()
        refreshDoubts()
        updateBubbleStatusUi()
        updateActiveSessionUi()
    }

    override fun onDestroy() {
        dialogThumbExecutor.shutdownNow()
        adapter.shutdown()
        super.onDestroy()
    }

    private fun syncPrefixInputUi(value: String) {
        val current = binding.etSessionPrefix.text?.toString().orEmpty()
        if (current != value) {
            isUpdatingPrefixUi = true
            binding.etSessionPrefix.setText(value)
            binding.etSessionPrefix.setSelection(value.length)
            isUpdatingPrefixUi = false
        }
        binding.btnClearSessionPrefix.visibility = if (value.isBlank()) View.GONE else View.VISIBLE
    }

    private fun refreshDoubts() {
        val groups = repository.getDayGroups(currentFilter)
        adapter.submitGroups(groups)
        binding.layoutEmpty.visibility = if (groups.isEmpty()) View.VISIBLE else View.GONE
        if (groups.isEmpty()) {
            when (currentFilter) {
                DoubtFilter.ALL -> {
                    binding.tvEmptyTitle.text = getString(R.string.empty_title)
                    binding.tvEmptySubtitle.text = getString(R.string.empty_subtitle)
                }
                DoubtFilter.SKIPPED_OR -> {
                    binding.tvEmptyTitle.text = "No skipped (OR) questions"
                    binding.tvEmptySubtitle.text = "Double-tap the floating bubble to silently capture an OR question."
                }
                DoubtFilter.DOUBTS -> {
                    binding.tvEmptyTitle.text = "No doubts in this filter"
                    binding.tvEmptySubtitle.text = "Single-tap the bubble and pick Doubt or Note to log one."
                }
                DoubtFilter.SOLVED -> {
                    binding.tvEmptyTitle.text = "Nothing marked solved yet"
                    binding.tvEmptySubtitle.text = "Check off questions as you review them to track progress."
                }
            }
        }
        binding.btnExportAll.isEnabled = repository.getDayGroups(DoubtFilter.ALL).isNotEmpty()
    }

    private fun updateBubbleStatusUi() {
        val running = OverlayService.isRunning
        val hasProjection = OverlayService.hasActiveProjection
        binding.switchBubble.isChecked = running
        binding.tvBubbleStatus.text = when {
            running && hasProjection -> "Active • Private capture ready"
            running -> "Active • Capture off (notes only)"
            else -> getString(R.string.bubble_status_inactive)
        }
        val dotColorRes = when {
            running && hasProjection -> R.color.success
            running -> R.color.status_warn
            else -> R.color.status_inactive
        }
        binding.vBubbleStatusDot.backgroundTintList =
            ContextCompat.getColorStateList(this, dotColorRes)
        binding.btnEnableCapture.visibility = if (running && !hasProjection) View.VISIBLE else View.GONE
    }

    private fun updateActiveSessionUi() {
        val active = sessionPrefs.getActiveSession()
        if (active != null) {
            binding.tvMainActiveSession.text = sessionPrefs.formatStripSummary(active)
            binding.btnMainResetSession.visibility = View.VISIBLE
            binding.btnNewSession.text = "Edit Session"
        } else {
            binding.tvMainActiveSession.text = getString(R.string.no_time_set)
            binding.btnMainResetSession.visibility = View.GONE
            binding.btnNewSession.text = getString(R.string.new_session)
        }
    }

    private fun handleCopySession(session: SessionGroup) {
        val plainDoubts = repository.formatSessionForCopy(session)
        if (plainDoubts.isBlank()) {
            Toast.makeText(this, "No doubts in this section", Toast.LENGTH_SHORT).show()
            return
        }
        val count = session.doubts.size
        copyText(plainDoubts, "Copied $count ${if (count == 1) "item" else "items"}")

        if (sessionPrefs.askToClearAfterCopyAll) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Clear Copied Session?")
                .setMessage("Remove all $count item(s) from \"${session.title}\"?")
                .setPositiveButton("Clear") { _, _ ->
                    repository.deleteSessionDoubts(session.dateIso, session.sessionId)
                    Toast.makeText(this, "Session cleared", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Keep", null)
                .show()
        }
    }

    private fun confirmClearSession(session: SessionGroup) {
        val count = session.doubts.size
        MaterialAlertDialogBuilder(this)
            .setTitle("Clear Section?")
            .setMessage("Delete $count item(s) in \"${session.title}\"? Other sessions will not be affected.")
            .setPositiveButton("Clear") { _, _ ->
                repository.deleteSessionDoubts(session.dateIso, session.sessionId)
                Toast.makeText(this, "Cleared $count item(s)", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showShareSessionFilterDialog(session: SessionGroup) {
        val fullSession = repository.getDayGroups(DoubtFilter.ALL)
            .firstOrNull { it.dateIso == session.dateIso }
            ?.sessions
            ?.firstOrNull { it.sectionKey == session.sectionKey }
            ?: session
        val screenshots = fullSession.doubts.filter { !it.imagePath.isNullOrBlank() }
        if (screenshots.isEmpty()) {
            Toast.makeText(this, "No screenshot images in this section", Toast.LENGTH_SHORT).show()
            return
        }
        val skippedOr = screenshots.filter { it.category == DoubtItem.CATEGORY_SKIPPED_OR }
        val doubts = screenshots.filter { it.category == DoubtItem.CATEGORY_DOUBT }
        val unsolved = screenshots.filter { !it.isEffectivelySolved }

        val options = arrayOf(
            "All Screenshots (${screenshots.size})",
            "Only Skipped / OR (${skippedOr.size})",
            "Only Doubts (${doubts.size})",
            "Unsolved Only (${unsolved.size})"
        )

        MaterialAlertDialogBuilder(this)
            .setTitle("Share All • ${fullSession.title}")
            .setItems(options) { _, which ->
                val (selected, emptyLabel) = when (which) {
                    0 -> screenshots to "No screenshot images in this section"
                    1 -> skippedOr to "No Skipped / OR screenshots in this section"
                    2 -> doubts to "No Doubt screenshots in this section"
                    else -> unsolved to "No unsolved screenshots in this section"
                }
                if (selected.isEmpty()) {
                    Toast.makeText(this, emptyLabel, Toast.LENGTH_SHORT).show()
                    return@setItems
                }
                shareScreenshotItems(selected, fullSession.title)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun shareScreenshotItems(items: List<DoubtItem>, sessionTitle: String) {
        val validItems = mutableListOf<DoubtItem>()
        val uris = ArrayList<Uri>()

        for (item in items) {
            val path = item.imagePath?.takeIf { it.isNotBlank() } ?: continue
            val file = File(path)
            if (!file.exists() || !file.isFile) continue
            try {
                val uri = FileProvider.getUriForFile(
                    this,
                    "${packageName}.fileprovider",
                    file
                )
                validItems.add(item)
                uris.add(uri)
            } catch (_: Exception) {
                // Skip files that cannot be resolved through FileProvider
            }
        }

        if (uris.isEmpty()) {
            Toast.makeText(
                this,
                "No screenshot images available to share",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val caption = buildShareCaption(validItems)
        val intent = if (uris.size == 1) {
            val uri = uris[0]
            Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, caption)
                putExtra(Intent.EXTRA_SUBJECT, sessionTitle)
                clipData = ClipData.newUri(contentResolver, "DoubtBubble screenshot", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "image/jpeg"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                putExtra(Intent.EXTRA_TEXT, caption)
                putExtra(Intent.EXTRA_SUBJECT, sessionTitle)
                val clip = ClipData.newUri(contentResolver, "DoubtBubble screenshot", uris[0])
                for (i in 1 until uris.size) {
                    clip.addItem(ClipData.Item(uris[i]))
                }
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }

        try {
            startActivity(Intent.createChooser(intent, "Share screenshots"))
        } catch (_: Exception) {
            Toast.makeText(this, "Unable to share screenshots", Toast.LENGTH_SHORT).show()
        }
    }

    private fun buildShareCaption(items: List<DoubtItem>): String {
        val trailingTag = Regex("\\s*•\\s*(?:OR|DOUBT)\\s*$", RegexOption.IGNORE_CASE)
        return items.mapIndexed { index, item ->
            val rawLabel = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
            val label = rawLabel.replace(trailingTag, "").trim().ifBlank { rawLabel }
            val category = when (item.category) {
                DoubtItem.CATEGORY_SKIPPED_OR -> "OR"
                DoubtItem.CATEGORY_DOUBT -> "DOUBT"
                else -> "NOTE"
            }
            val note = item.content.trim()
            val base = "${index + 1}. $label ($category)"
            if (note.isNotBlank()) "$base — $note" else base
        }.joinToString("\n")
    }

    private data class MoveTarget(
        val displayLabel: String,
        val dateIso: String,
        val sessionId: String?,
        val sessionLabel: String,
        val startMillis: Long?,
        val endMillis: Long?
    )

    private fun showMoveToSessionDialog(item: DoubtItem) {
        val targets = mutableListOf<MoveTarget>()
        val seenKeys = mutableSetOf<String>()
        val active = sessionPrefs.getActiveSession()

        if (active != null && item.sessionId != active.id) {
            val activeDateIso = Instant.ofEpochMilli(active.startMillis)
                .atZone(ZoneId.systemDefault())
                .toLocalDate()
                .toString()
            val activeLabel = active.label.trim().ifBlank {
                sessionPrefs.resolveEffectivePrefix(active)
            }
            val key = "id:${active.id}|$activeDateIso"
            seenKeys.add(key)
            targets.add(
                MoveTarget(
                    displayLabel = "Active • ${sessionPrefs.formatStripSummary(active)}",
                    dateIso = activeDateIso,
                    sessionId = active.id,
                    sessionLabel = activeLabel,
                    startMillis = active.startMillis,
                    endMillis = active.endMillis
                )
            )
        }

        val groups = repository.getDayGroups(DoubtFilter.ALL)
        for (day in groups) {
            for (session in day.sessions) {
                val sid = session.sessionId?.takeIf { it.isNotBlank() } ?: continue
                if (active != null && sid == active.id) continue
                val key = "$sid|${session.dateIso}"
                if (!seenKeys.add(key)) continue
                if (sid == item.sessionId && session.dateIso == item.dateIso) continue

                val firstTimed = session.doubts.firstOrNull {
                    val start = it.sessionStartMillis
                    val end = it.sessionEndMillis
                    start != null && end != null && start > 0L && end > 0L
                }
                val storedLabel = session.doubts
                    .firstOrNull { it.sessionLabel.isNotBlank() }
                    ?.sessionLabel
                    .orEmpty()
                val displayLabel = "${session.title} • ${day.displayDate}"
                targets.add(
                    MoveTarget(
                        displayLabel = displayLabel,
                        dateIso = day.dateIso,
                        sessionId = sid,
                        sessionLabel = storedLabel,
                        startMillis = firstTimed?.sessionStartMillis,
                        endMillis = firstTimed?.sessionEndMillis
                    )
                )
            }
        }

        if (targets.isEmpty()) {
            Toast.makeText(this, "No other sessions to move into", Toast.LENGTH_SHORT).show()
            return
        }

        val labels = targets.map { it.displayLabel }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Move to Session")
            .setItems(labels) { _, which ->
                val target = targets[which]
                val moved = repository.moveDoubtToSession(
                    id = item.id,
                    targetSessionId = target.sessionId,
                    targetSessionLabel = target.sessionLabel,
                    targetStartMillis = target.startMillis,
                    targetEndMillis = target.endMillis,
                    targetDateIso = target.dateIso
                )
                if (moved) {
                    Toast.makeText(this, "Moved to ${target.displayLabel}", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Already in this session", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun startOverlayFlow() {
        pendingStartAfterPermissions = true
        if (!Settings.canDrawOverlays(this)) {
            binding.switchBubble.isChecked = false
            MaterialAlertDialogBuilder(this)
                .setTitle("Allow Display Over Other Apps")
                .setMessage("DoubtBubble needs overlay permission so the floating bubble can stay visible over sample papers and quiz apps.")
                .setPositiveButton("Open Settings") { _, _ ->
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    overlayPermissionLauncher.launch(intent)
                }
                .setNegativeButton("Cancel") { _, _ ->
                    pendingStartAfterPermissions = false
                    updateBubbleStatusUi()
                }
                .show()
            return
        }
        continueStartOverlayFlow()
    }

    private fun continueStartOverlayFlow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val hasNotif = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasNotif) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        continueStartOverlayFlowAfterNotifications()
    }

    private fun continueStartOverlayFlowAfterNotifications() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName) && !hasPromptedBatteryThisSession) {
            hasPromptedBatteryThisSession = true
            promptBatteryOptimization(forcePrompt = false)
            return
        }
        requestMediaProjection(projectionOnly = false)
    }

    private fun requestMediaProjection(projectionOnly: Boolean) {
        try {
            pendingProjectionOnly = projectionOnly
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent())
        } catch (_: Exception) {
            pendingProjectionOnly = false
            openedForProjectionOnly = false
            if (!projectionOnly) {
                pendingStartAfterPermissions = false
                launchOverlayService(null, null)
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun promptBatteryOptimization(forcePrompt: Boolean) {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (forcePrompt && pm.isIgnoringBatteryOptimizations(packageName)) {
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
                    if (pendingStartAfterPermissions) {
                        requestMediaProjection(projectionOnly = false)
                    }
                }
            }
            .setNegativeButton("Not Now") { _, _ ->
                if (pendingStartAfterPermissions) {
                    requestMediaProjection(projectionOnly = false)
                }
            }
            .show()
    }

    private fun launchOverlayService(projectionResultCode: Int?, projectionData: Intent?) {
        if (!Settings.canDrawOverlays(this)) {
            updateBubbleStatusUi()
            return
        }
        val intent = Intent(this, OverlayService::class.java).apply {
            if (projectionResultCode == Activity.RESULT_OK && projectionData != null) {
                action = OverlayService.ACTION_SET_PROJECTION
                putExtra(OverlayService.EXTRA_PROJECTION_RESULT_CODE, projectionResultCode)
                putExtra(OverlayService.EXTRA_PROJECTION_DATA, projectionData)
            }
        }
        ContextCompat.startForegroundService(this, intent)
        updateBubbleStatusUi()
    }

    private fun sendProjectionToService(resultCode: Int, data: Intent) {
        val intent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_SET_PROJECTION
            putExtra(OverlayService.EXTRA_PROJECTION_RESULT_CODE, resultCode)
            putExtra(OverlayService.EXTRA_PROJECTION_DATA, data)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun shareDoubt(item: DoubtItem) {
        val label = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
        val imgPath = item.imagePath?.takeIf { it.isNotBlank() }
        if (imgPath != null) {
            val file = File(imgPath)
            if (!file.exists()) {
                Toast.makeText(this, "Screenshot file not found", Toast.LENGTH_SHORT).show()
                return
            }
            try {
                val uri = FileProvider.getUriForFile(
                    this,
                    "${packageName}.fileprovider",
                    file
                )
                val shareText = if (item.content.isNotBlank()) "$label\n${item.content}" else label
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "image/jpeg"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TEXT, shareText)
                    clipData = ClipData.newRawUri(label, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "Share question"))
            } catch (_: Exception) {
                Toast.makeText(this, "Unable to share screenshot", Toast.LENGTH_SHORT).show()
            }
        } else {
            val prefix = if (item.subject.isNotBlank()) "[${item.subject}] " else ""
            val body = "$prefix$label\n${item.content}".trim()
            shareText(body, label)
        }
    }

    private fun showExportDialog() {
        val options = arrayOf(
            "Share All as Plain Text",
            "Share All as JSON Backup",
            "Copy All to Clipboard"
        )
        MaterialAlertDialogBuilder(this)
            .setTitle("Export / Backup Doubts")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> shareText(repository.exportAllAsText(), "DoubtBubble Doubts")
                    1 -> shareText(repository.exportAllAsJson(), "DoubtBubble JSON Backup")
                    2 -> copyText(repository.exportAllAsText(), "Copied all doubts to clipboard")
                }
            }
            .show()
    }

    private fun shareText(content: String, subject: String) {
        if (content.isBlank()) {
            Toast.makeText(this, "No doubts to export yet", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, content)
        }
        startActivity(Intent.createChooser(intent, subject))
    }

    private fun showEditDialog(item: DoubtItem, focusDoubtNote: Boolean = false) {
        val dialogBinding = DialogEditDoubtBinding.inflate(layoutInflater)
        val initialTitle = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
        dialogBinding.etEditTitle.setText(initialTitle)
        dialogBinding.etEditContent.setText(item.content)
        dialogBinding.switchEditResolved.isChecked = item.isEffectivelySolved

        var dialogDismissed = false
        var dialogBitmap: Bitmap? = null

        val screenshotPath = item.imagePath?.takeIf { it.isNotBlank() }
        if (screenshotPath != null) {
            dialogBinding.layoutEditScreenshotHeader.visibility = View.VISIBLE
            dialogBinding.tvEditScreenshotLabel.text = initialTitle
            dialogBinding.tilEditContent.hint = "Specific doubt note"
            dialogBinding.ivEditThumbnail.tag = screenshotPath
            dialogBinding.ivEditThumbnail.setImageDrawable(null)
            val thumbFile = File(screenshotPath)
            if (thumbFile.exists()) {
                loadDialogThumbnailAsync(
                    path = screenshotPath,
                    target = dialogBinding.ivEditThumbnail,
                    isDismissed = { dialogDismissed },
                    onAttached = { dialogBitmap = it }
                )
            }
            dialogBinding.etEditTitle.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    dialogBinding.tvEditScreenshotLabel.text =
                        s?.toString()?.trim().orEmpty().ifBlank { initialTitle }
                }
            })
        } else {
            dialogBinding.layoutEditScreenshotHeader.visibility = View.GONE
            dialogBinding.tilEditContent.hint = "Doubt details"
        }

        when (item.subject) {
            "Math" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditMath)
            "Science" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditScience)
            "SST" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditSst)
            "English" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditEnglish)
            "Other" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditOther)
            else -> dialogBinding.chipGroupEditSubject.clearCheck()
        }

        val dialogTitle = if (screenshotPath != null) {
            if (item.content.isBlank()) "Add Doubt" else "Edit Doubt"
        } else {
            "View / Edit"
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(dialogTitle)
            .setView(dialogBinding.root)
            .setPositiveButton("Save") { _, _ ->
                val newTitle = dialogBinding.etEditTitle.text?.toString()?.trim().orEmpty()
                    .ifEmpty { initialTitle }
                val newContent = dialogBinding.etEditContent.text?.toString()?.trim().orEmpty()
                val newSubject = when (dialogBinding.chipGroupEditSubject.checkedChipId) {
                    R.id.chipEditMath -> "Math"
                    R.id.chipEditScience -> "Science"
                    R.id.chipEditSst -> "SST"
                    R.id.chipEditEnglish -> "English"
                    R.id.chipEditOther -> "Other"
                    else -> ""
                }
                val solved = dialogBinding.switchEditResolved.isChecked
                repository.updateDoubt(
                    item.copy(
                        title = newTitle,
                        questionLabel = if (item.questionLabel != null || !item.imagePath.isNullOrBlank()) newTitle else null,
                        content = newContent,
                        subject = newSubject,
                        resolved = solved,
                        isSolved = solved
                    )
                )
            }
            .setNeutralButton("Share") { _, _ ->
                shareDoubt(item)
            }
            .setNegativeButton("Cancel", null)
            .create()

        dialog.setOnDismissListener {
            dialogDismissed = true
            dialogBinding.ivEditThumbnail.tag = null
            dialogBinding.ivEditThumbnail.setImageDrawable(null)
            val bm = dialogBitmap
            dialogBitmap = null
            if (bm != null && !bm.isRecycled) {
                bm.recycle()
            }
        }

        if (focusDoubtNote) {
            dialog.window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
            dialog.setOnShowListener {
                dialogBinding.etEditContent.requestFocus()
                dialogBinding.etEditContent.setSelection(dialogBinding.etEditContent.text?.length ?: 0)
                dialogBinding.etEditContent.post {
                    if (!dialogDismissed) {
                        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                        imm.showSoftInput(dialogBinding.etEditContent, InputMethodManager.SHOW_IMPLICIT)
                    }
                }
            }
        }

        dialog.show()
    }

    private fun confirmDelete(item: DoubtItem) {
        val displayTitle = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
        val msg = if (!item.imagePath.isNullOrBlank()) {
            "This item and its private screenshot will be permanently deleted."
        } else {
            "This doubt will be permanently removed from offline storage."
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete \"$displayTitle\"?")
            .setMessage(msg)
            .setPositiveButton("Delete") { _, _ ->
                repository.deleteDoubt(item.id)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun loadDialogThumbnailAsync(
        path: String,
        target: ImageView,
        isDismissed: () -> Boolean,
        onAttached: (Bitmap) -> Unit
    ) {
        if (dialogThumbExecutor.isShutdown) return
        try {
            dialogThumbExecutor.execute {
                val bitmap = decodeDialogThumbnail(path) ?: return@execute
                if (isFinishing || isDestroyed || isDismissed()) {
                    if (!bitmap.isRecycled) bitmap.recycle()
                    return@execute
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed || isDismissed() || target.tag != path) {
                        if (!bitmap.isRecycled) bitmap.recycle()
                    } else if (!bitmap.isRecycled) {
                        onAttached(bitmap)
                        target.setImageBitmap(bitmap)
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun decodeDialogThumbnail(path: String): Bitmap? {
        return try {
            val file = File(path)
            if (!file.exists()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (bounds.outWidth / sample > 320 || bounds.outHeight / sample > 320) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeFile(path, opts)
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun copyText(text: String, toastMessage: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("DoubtBubble", text))
        Toast.makeText(this, toastMessage, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val EXTRA_REQUEST_PROJECTION = "extra_request_projection"
    }
}
