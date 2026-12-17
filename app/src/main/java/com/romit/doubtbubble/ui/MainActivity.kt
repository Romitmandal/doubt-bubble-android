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
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.databinding.ActivityMainBinding
import com.romit.doubtbubble.databinding.DialogEditDoubtBinding
import com.romit.doubtbubble.model.DoubtItem
import com.romit.doubtbubble.service.OverlayService

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: DoubtRepository
    private lateinit var adapter: DoubtAdapter

    private var pendingStartAfterPermissions = false
    private var hasPromptedBatteryThisSession = false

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

    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            val permanentlyDenied = !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            if (permanentlyDenied) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Microphone Permission Disabled")
                    .setMessage("Voice dictation is disabled because Microphone permission was permanently denied. You can enable it in App Settings.")
                    .setPositiveButton("Open App Settings") { _, _ ->
                        val intent = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(intent)
                        if (pendingStartAfterPermissions) {
                            continueStartOverlayFlowAfterAudio()
                        }
                    }
                    .setNegativeButton("Continue Without Mic") { _, _ ->
                        if (pendingStartAfterPermissions) {
                            continueStartOverlayFlowAfterAudio()
                        }
                    }
                    .show()
                return@registerForActivityResult
            } else {
                Toast.makeText(
                    this,
                    "Mic permission denied — voice dictation won't work until enabled",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        if (pendingStartAfterPermissions) {
            continueStartOverlayFlowAfterAudio()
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
            pendingStartAfterPermissions = false
            launchOverlayService()
        }
    }

    private val repoListener: () -> Unit = {
        refreshDoubts()
    }

    private val serviceRunningListener: (Boolean) -> Unit = {
        updateBubbleStatusUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = DoubtRepository.getInstance(this)
        adapter = DoubtAdapter(
            onCopyDay = { group -> copyText(repository.formatDayForCopy(group), "Copied Day ${group.dayNumber} doubts") },
            onItemClick = { item -> showEditDialog(item) },
            onToggleResolved = { item -> repository.toggleResolved(item.id) },
            onDeleteClick = { item -> confirmDelete(item) }
        )

        binding.rvDoubts.layoutManager = LinearLayoutManager(this)
        binding.rvDoubts.adapter = adapter

        binding.btnExportAll.setOnClickListener {
            showExportDialog()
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
    }

    override fun onStart() {
        super.onStart()
        repository.addListener(repoListener)
        OverlayService.addRunningListener(serviceRunningListener)
        refreshDoubts()
        updateBubbleStatusUi()
    }

    override fun onStop() {
        super.onStop()
        repository.removeListener(repoListener)
        OverlayService.removeRunningListener(serviceRunningListener)
    }

    override fun onResume() {
        super.onResume()
        refreshDoubts()
        updateBubbleStatusUi()
    }

    private fun refreshDoubts() {
        val groups = repository.getDayGroups()
        adapter.submitGroups(groups)
        binding.layoutEmpty.visibility = if (groups.isEmpty()) View.VISIBLE else View.GONE
        binding.btnExportAll.isEnabled = groups.isNotEmpty()
    }

    private fun updateBubbleStatusUi() {
        val running = OverlayService.isRunning
        binding.switchBubble.isChecked = running
        binding.tvBubbleStatus.text = if (running) {
            getString(R.string.bubble_status_active)
        } else {
            getString(R.string.bubble_status_inactive)
        }
    }

    private fun startOverlayFlow() {
        pendingStartAfterPermissions = true
        if (!Settings.canDrawOverlays(this)) {
            binding.switchBubble.isChecked = false
            MaterialAlertDialogBuilder(this)
                .setTitle("Allow Display Over Other Apps")
                .setMessage("DoubtBubble needs overlay permission so the floating bubble can stay visible over quiz websites and apps.")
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
        val hasAudio = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasAudio) {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        continueStartOverlayFlowAfterAudio()
    }

    private fun continueStartOverlayFlowAfterAudio() {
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

    @SuppressLint("BatteryLife")
    private fun continueStartOverlayFlowAfterNotifications() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName) && !hasPromptedBatteryThisSession) {
            hasPromptedBatteryThisSession = true
            MaterialAlertDialogBuilder(this)
                .setTitle("Keep Floating Bubble Alive")
                .setMessage("To prevent your phone (especially Vivo/OEM battery savers) from killing the floating bubble mid-quiz, allow unrestricted background battery usage.")
                .setPositiveButton("Allow") { _, _ ->
                    try {
                        val intent = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName")
                        )
                        batteryOptimizationLauncher.launch(intent)
                    } catch (_: Exception) {
                        pendingStartAfterPermissions = false
                        launchOverlayService()
                    }
                }
                .setNegativeButton("Not Now") { _, _ ->
                    pendingStartAfterPermissions = false
                    launchOverlayService()
                }
                .show()
            return
        }
        pendingStartAfterPermissions = false
        launchOverlayService()
    }

    private fun launchOverlayService() {
        if (!Settings.canDrawOverlays(this)) {
            updateBubbleStatusUi()
            return
        }
        val intent = Intent(this, OverlayService::class.java)
        ContextCompat.startForegroundService(this, intent)
        updateBubbleStatusUi()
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

    private fun showEditDialog(item: DoubtItem) {
        val dialogBinding = DialogEditDoubtBinding.inflate(layoutInflater)
        dialogBinding.etEditTitle.setText(item.title)
        dialogBinding.etEditContent.setText(item.content)
        dialogBinding.switchEditResolved.isChecked = item.resolved

        when (item.subject) {
            "Math" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditMath)
            "Science" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditScience)
            "SST" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditSst)
            "English" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditEnglish)
            "Other" -> dialogBinding.chipGroupEditSubject.check(R.id.chipEditOther)
            else -> dialogBinding.chipGroupEditSubject.clearCheck()
        }

        MaterialAlertDialogBuilder(this)
            .setTitle("View / Edit Doubt")
            .setView(dialogBinding.root)
            .setPositiveButton("Save") { _, _ ->
                val newTitle = dialogBinding.etEditTitle.text?.toString()?.trim().orEmpty()
                val newContent = dialogBinding.etEditContent.text?.toString()?.trim().orEmpty()
                val newSubject = when (dialogBinding.chipGroupEditSubject.checkedChipId) {
                    R.id.chipEditMath -> "Math"
                    R.id.chipEditScience -> "Science"
                    R.id.chipEditSst -> "SST"
                    R.id.chipEditEnglish -> "English"
                    R.id.chipEditOther -> "Other"
                    else -> ""
                }
                repository.updateDoubt(
                    item.copy(
                        title = newTitle.ifEmpty { item.title },
                        content = newContent,
                        subject = newSubject,
                        resolved = dialogBinding.switchEditResolved.isChecked
                    )
                )
            }
            .setNeutralButton("Copy") { _, _ ->
                val prefix = if (item.subject.isNotBlank()) "[${item.subject}] " else ""
                copyText("$prefix${item.title}\n${item.content}".trim(), "Copied doubt")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun confirmDelete(item: DoubtItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete \"${item.title}\"?")
            .setMessage("This doubt will be permanently removed from offline storage.")
            .setPositiveButton("Delete") { _, _ ->
                repository.deleteDoubt(item.id)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun copyText(text: String, toastMessage: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("DoubtBubble", text))
        Toast.makeText(this, toastMessage, Toast.LENGTH_SHORT).show()
    }
}
