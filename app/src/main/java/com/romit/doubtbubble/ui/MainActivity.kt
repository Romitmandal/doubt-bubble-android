package com.romit.doubtbubble.ui

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewAnimationUtils
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.FloatPropertyCompat
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.exifinterface.media.ExifInterface
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import android.graphics.Typeface
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.BackupArchiveManager
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.DoubtRepository.DoubtFilter
import com.romit.doubtbubble.data.DoubtRepository.SessionGroup
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.data.VaultRepository
import com.romit.doubtbubble.databinding.ActivityMainBinding
import com.romit.doubtbubble.databinding.DialogRenameSessionBinding
import com.romit.doubtbubble.model.DoubtItem
import com.romit.doubtbubble.model.RichTextMarkup
import com.romit.doubtbubble.model.VaultChapter
import com.romit.doubtbubble.model.VaultSubject
import com.romit.doubtbubble.service.OcrHelper
import com.romit.doubtbubble.service.OverlayService
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import kotlin.math.hypot

class MainActivity : AppCompatActivity() {

    private enum class MainTab {
        RECENT,
        VAULT
    }

    private sealed class PendingImageTarget {
        data class SessionTarget(
            val dateIso: String,
            val sessionId: String?,
            val sessionLabel: String,
            val startMillis: Long?,
            val endMillis: Long?
        ) : PendingImageTarget()

        data class VaultTarget(
            val subjectId: String,
            val chapterId: String?,
            val subjectName: String
        ) : PendingImageTarget()
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var repository: DoubtRepository
    private lateinit var vaultRepo: VaultRepository
    private lateinit var sessionPrefs: SessionPrefs
    private lateinit var recentAdapter: DoubtAdapter
    private lateinit var vaultFolderAdapter: VaultAdapter
    private lateinit var vaultItemsAdapter: DoubtAdapter
    private lateinit var vaultConcatAdapter: ConcatAdapter
    private lateinit var vaultItemsSwipeHelper: ItemTouchHelper
    private val dialogThumbExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val imageImportExecutor: ExecutorService = com.romit.doubtbubble.data.AppExecutors.imageImportExecutor
    private val backupExecutor: ExecutorService = com.romit.doubtbubble.data.AppExecutors.backupExecutor
    private val uiHandler = Handler(Looper.getMainLooper())
    private val speedDialTasks = mutableListOf<Runnable>()
    private var paceTickRunnable: Runnable? = null
    private var pacePulseAnimator: ObjectAnimator? = null
    private var undoDismissRunnable: Runnable? = null
    private var undoTimerAnimator: ObjectAnimator? = null
    private var undoGeneration: Int = 0
    private var searchRevealAnimator: Animator? = null
    private var pendingUndoAction: (() -> Unit)? = null
    private lateinit var activePalette: AppThemeManager.Palette
    private var appliedThemeSignature: String = ""
    private var lastBubbleRunningState: Boolean? = null
    private var bubbleCollapseAnim: SpringAnimation? = null
    private var bubbleExpandedTargetHeight: Int = 0
    private var isFabTuckedAway: Boolean = false
    private var activeVaultSubjectTintColor: Int? = null
    private var pendingRecentFilterCascade: Boolean = false
    private var pendingVaultFilterCascade: Boolean = false
    private var isPeekActive: Boolean = false
    private var peekItem: DoubtItem? = null
    private var peekSectionKey: String? = null
    private var peekBitmap: Bitmap? = null
    private var isFingerOverPeekSelect: Boolean = false
    private val peekSelectRect = Rect()

    private var currentTab: MainTab = MainTab.RECENT
    private var currentFilter: DoubtFilter = DoubtFilter.ALL
    private var currentVaultFilter: DoubtFilter = DoubtFilter.ALL
    private var selectedTagFilter: String? = null
    private var selectedVaultTagFilter: String? = null
    private var searchQuery: String = ""
    private var isSearchExpanded = false
    private var isSpeedDialOpen = false
    private var speedDialWasFabExtended = true
    private var dismissedUnfiledCount = 0
    private var lastSelectionCountDisplay = 0
    private var lastExamMinutesDisplay = -1
    private var hasRunInitialRecentCascade = false
    private var lastVaultCascadeLevel: String? = null

    private var selectedVaultSubjectId: String? = null
    private var selectedVaultChapterId: String? = null

    private var isSelectionMode = false
    private val selectedIds = linkedSetOf<String>()
    private var selectionScopeSessionKey: String? = null
    private var pendingImageTarget: PendingImageTarget? = null

    private var pendingStartAfterPermissions = false
    private var pendingProjectionOnly = false
    private var openedForProjectionOnly = false
    private var openedForVaultPicker = false
    private var hasPromptedBatteryThisSession = false
    private var hasShownLoadWarningToast = false
    private var activeViewerSnapshotProvider: (() -> ImageViewerDialog.ViewerSnapshot)? = null

    private val pickMediaLauncher = registerForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia()
    ) { uris ->
        val target = pendingImageTarget
        pendingImageTarget = null
        val uniqueUris = uris.distinctBy { it.toString() }
        if (uniqueUris.isNotEmpty() && target != null) {
            handlePickedImageUris(uniqueUris, target)
        }
    }

    private val legacyPickImageLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val target = pendingImageTarget
        pendingImageTarget = null
        if (result.resultCode != Activity.RESULT_OK || target == null) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        val collected = linkedMapOf<String, Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uri -> collected.putIfAbsent(uri.toString(), uri) }
            }
        }
        data.data?.let { uri -> collected.putIfAbsent(uri.toString(), uri) }
        if (collected.isNotEmpty()) {
            handlePickedImageUris(collected.values.toList(), target)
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
                if (OverlayService.isRunning) {
                    val declineIntent = Intent(this, OverlayService::class.java).apply {
                        action = OverlayService.ACTION_PROJECTION_DECLINED
                    }
                    try {
                        startService(declineIntent)
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not notify OverlayService of declined projection", e)
                    }
                }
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
        refreshAllViews()
    }

    private val vaultListener: () -> Unit = {
        refreshAllViews()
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
        vaultRepo = VaultRepository.getInstance(this)
        sessionPrefs = SessionPrefs.getInstance(this)
        activePalette = AppThemeManager.palette(this)
        appliedThemeSignature = sessionPrefs.themeSignature
        AppThemeManager.applyWindowChrome(this, activePalette)

        val autoDeleteDays = sessionPrefs.autoDeleteMode.days
        val trashAutoDeleteDays = sessionPrefs.trashAutoDeleteMode.days
        if (autoDeleteDays > 0 || trashAutoDeleteDays > 0) {
            runCatching {
                com.romit.doubtbubble.data.AppExecutors.ioExecutor.execute {
                    if (autoDeleteDays > 0) {
                        repository.purgeOldDoubts(autoDeleteDays)
                    }
                    if (trashAutoDeleteDays > 0) {
                        repository.purgeExpiredTrashed(trashAutoDeleteDays)
                    }
                }
            }
        }

        if (savedInstanceState != null) {
            currentTab = runCatching {
                MainTab.valueOf(savedInstanceState.getString(STATE_TAB, MainTab.RECENT.name))
            }.getOrDefault(MainTab.RECENT)
            currentFilter = runCatching {
                DoubtFilter.valueOf(savedInstanceState.getString(STATE_FILTER, DoubtFilter.ALL.name))
            }.getOrDefault(DoubtFilter.ALL)
            currentVaultFilter = runCatching {
                DoubtFilter.valueOf(savedInstanceState.getString(STATE_VAULT_FILTER, DoubtFilter.ALL.name))
            }.getOrDefault(DoubtFilter.ALL)
            selectedVaultSubjectId = savedInstanceState.getString(STATE_VAULT_SUBJECT_ID)
            selectedVaultChapterId = savedInstanceState.getString(STATE_VAULT_CHAPTER_ID)
            searchQuery = savedInstanceState.getString(STATE_SEARCH_QUERY, "").orEmpty()
            isSearchExpanded = savedInstanceState.getBoolean(STATE_SEARCH_EXPANDED, false)
            dismissedUnfiledCount = savedInstanceState.getInt(STATE_DISMISSED_UNFILED_COUNT, 0)
            selectedTagFilter = savedInstanceState.getString(STATE_RECENT_TAG_FILTER)?.takeIf { it.isNotBlank() }
            selectedVaultTagFilter = savedInstanceState.getString(STATE_VAULT_TAG_FILTER)?.takeIf { it.isNotBlank() }
            isSelectionMode = savedInstanceState.getBoolean(STATE_SELECTION_MODE, false)
            selectionScopeSessionKey = savedInstanceState.getString(STATE_SELECTION_SCOPE_KEY)
            savedInstanceState.getStringArrayList(STATE_SELECTED_IDS)?.let {
                selectedIds.clear()
                selectedIds.addAll(it)
            }
            pendingImageTarget = restorePendingImageTarget(savedInstanceState)
            pendingStartAfterPermissions = savedInstanceState.getBoolean(STATE_PENDING_START_AFTER_PERMS, false)
            pendingProjectionOnly = savedInstanceState.getBoolean(STATE_PENDING_PROJECTION_ONLY, false)
            openedForProjectionOnly = savedInstanceState.getBoolean(STATE_OPENED_FOR_PROJECTION_ONLY, false)
            openedForVaultPicker = savedInstanceState.getBoolean(STATE_OPENED_FOR_VAULT_PICKER, false)
        }

        binding.tvSelectionCount.setTextColor(activePalette.textPrimary)
        binding.tvSelectionCount.setTextSizeSp(14f)
        binding.tvSelectionCount.setValue("0 selected", 0, 0, animate = false)
        binding.tvSessionTimeLeft.setTextColor(activePalette.primary)
        binding.tvSessionTimeLeft.setTextSizeSp(11.5f)

        setupAdaptersAndLists()
        setupTopBarAndSearch()
        setupSegmentedSwitch()
        setupFilterChips()
        setupSmartOrganizeStrip()
        setupVaultChrome()
        setupSelectionBar()
        setupUndoBar()
        setupBubbleAndSessionControls()
        setupBackHandler()
        setupMonoBottomDock()
        applyThemePaletteToScreen()
        applyRestoredUiState()

        handleIncomingIntent(intent)

        savedInstanceState?.let { state ->
            val currentId = state.getString(STATE_VIEWER_CURRENT_ID)?.takeIf { it.isNotBlank() }
            val savedIds = state.getStringArrayList(STATE_VIEWER_ITEM_IDS)
            if (currentId != null && !savedIds.isNullOrEmpty()) {
                val restoredRot = state.getInt(STATE_VIEWER_ROTATION_DEG, 0)
                val restoredControls = state.getBoolean(STATE_VIEWER_CONTROLS_VISIBLE, true)
                binding.root.post {
                    if (isFinishing || isDestroyed) return@post
                    val items = savedIds.mapNotNull { id -> repository.getDoubtById(id)?.takeUnless { it.trashed } }
                    if (items.isNotEmpty()) {
                        val idx = items.indexOfFirst { it.id == currentId }.coerceAtLeast(0)
                        openImageViewer(
                            items = items,
                            startIndex = idx,
                            sourceRect = null,
                            skipEntranceAnimation = true,
                            initialRotationDeg = restoredRot,
                            initialControlsVisible = restoredControls
                        )
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_TAB, currentTab.name)
        outState.putString(STATE_FILTER, currentFilter.name)
        outState.putString(STATE_VAULT_FILTER, currentVaultFilter.name)
        outState.putString(STATE_VAULT_SUBJECT_ID, selectedVaultSubjectId)
        outState.putString(STATE_VAULT_CHAPTER_ID, selectedVaultChapterId)
        outState.putString(STATE_SEARCH_QUERY, searchQuery)
        outState.putBoolean(STATE_SEARCH_EXPANDED, isSearchExpanded)
        outState.putInt(STATE_DISMISSED_UNFILED_COUNT, dismissedUnfiledCount)
        outState.putString(STATE_RECENT_TAG_FILTER, selectedTagFilter)
        outState.putString(STATE_VAULT_TAG_FILTER, selectedVaultTagFilter)
        outState.putBoolean(STATE_SELECTION_MODE, isSelectionMode)
        outState.putString(STATE_SELECTION_SCOPE_KEY, selectionScopeSessionKey)
        outState.putStringArrayList(STATE_SELECTED_IDS, ArrayList(selectedIds))
        outState.putBoolean(STATE_PENDING_START_AFTER_PERMS, pendingStartAfterPermissions)
        outState.putBoolean(STATE_PENDING_PROJECTION_ONLY, pendingProjectionOnly)
        outState.putBoolean(STATE_OPENED_FOR_PROJECTION_ONLY, openedForProjectionOnly)
        outState.putBoolean(STATE_OPENED_FOR_VAULT_PICKER, openedForVaultPicker)
        savePendingImageTarget(outState)
        activeViewerSnapshotProvider?.invoke()?.let { snap ->
            outState.putStringArrayList(STATE_VIEWER_ITEM_IDS, ArrayList(snap.itemIds))
            outState.putString(STATE_VIEWER_CURRENT_ID, snap.currentItemId)
            outState.putInt(STATE_VIEWER_ROTATION_DEG, snap.rotationDeg)
            outState.putBoolean(STATE_VIEWER_CONTROLS_VISIBLE, snap.controlsVisible)
        }
    }

    private fun savePendingImageTarget(outState: Bundle) {
        when (val target = pendingImageTarget) {
            is PendingImageTarget.SessionTarget -> {
                outState.putString(STATE_PENDING_IMG_TYPE, "session")
                outState.putString(STATE_PENDING_IMG_DATE, target.dateIso)
                outState.putString(STATE_PENDING_IMG_SID, target.sessionId)
                outState.putString(STATE_PENDING_IMG_LABEL, target.sessionLabel)
                outState.putLong(STATE_PENDING_IMG_START, target.startMillis ?: 0L)
                outState.putLong(STATE_PENDING_IMG_END, target.endMillis ?: 0L)
            }
            is PendingImageTarget.VaultTarget -> {
                outState.putString(STATE_PENDING_IMG_TYPE, "vault")
                outState.putString(STATE_PENDING_IMG_VSUB, target.subjectId)
                outState.putString(STATE_PENDING_IMG_VCH, target.chapterId)
                outState.putString(STATE_PENDING_IMG_VNAME, target.subjectName)
            }
            null -> outState.remove(STATE_PENDING_IMG_TYPE)
        }
    }

    private fun restorePendingImageTarget(state: Bundle): PendingImageTarget? {
        return when (state.getString(STATE_PENDING_IMG_TYPE)) {
            "session" -> PendingImageTarget.SessionTarget(
                dateIso = state.getString(STATE_PENDING_IMG_DATE).orEmpty(),
                sessionId = state.getString(STATE_PENDING_IMG_SID),
                sessionLabel = state.getString(STATE_PENDING_IMG_LABEL).orEmpty(),
                startMillis = state.getLong(STATE_PENDING_IMG_START, 0L).takeIf { it > 0L },
                endMillis = state.getLong(STATE_PENDING_IMG_END, 0L).takeIf { it > 0L }
            )
            "vault" -> {
                val subId = state.getString(STATE_PENDING_IMG_VSUB)?.takeIf { it.isNotBlank() } ?: return null
                val chId = state.getString(STATE_PENDING_IMG_VCH)?.takeIf { it.isNotBlank() }
                PendingImageTarget.VaultTarget(
                    subjectId = subId,
                    chapterId = chId,
                    subjectName = state.getString(STATE_PENDING_IMG_VNAME).orEmpty()
                )
            }
            else -> null
        }
    }

    private fun applyRestoredUiState() {
        val recentChipId = when (currentFilter) {
            DoubtFilter.SKIPPED_OR -> R.id.chipFilterSkipped
            DoubtFilter.DOUBTS -> R.id.chipFilterDoubts
            DoubtFilter.SOLVED -> R.id.chipFilterSolved
            DoubtFilter.ALL -> R.id.chipFilterAll
        }
        val vaultChipId = when (currentVaultFilter) {
            DoubtFilter.SKIPPED_OR -> R.id.chipVaultSkipped
            DoubtFilter.DOUBTS -> R.id.chipVaultDoubts
            DoubtFilter.SOLVED -> R.id.chipVaultSolved
            DoubtFilter.ALL -> R.id.chipVaultAll
        }
        binding.chipGroupFilter.check(recentChipId)
        binding.chipGroupVaultFilter.check(vaultChipId)
        pendingRecentFilterCascade = false
        pendingVaultFilterCascade = false

        if (searchQuery.isNotEmpty() || isSearchExpanded) {
            isSearchExpanded = true
            binding.layoutTopBarDefault.visibility = View.INVISIBLE
            binding.layoutTopBarDefault.alpha = 0f
            binding.layoutSearchExpanded.visibility = View.VISIBLE
            binding.layoutSearchExpanded.alpha = 1f
            binding.layoutSearchExpanded.scaleX = 1f
            if (binding.etSearch.text?.toString() != searchQuery) {
                binding.etSearch.setText(searchQuery)
                binding.etSearch.setSelection(searchQuery.length)
            }
        }

        val primaryText = activePalette.primary
        val secondaryText = activePalette.textSecondary
        if (currentTab == MainTab.VAULT) {
            binding.tabRecent.setTextColor(secondaryText)
            binding.tabVault.setTextColor(primaryText)
            binding.layoutRecentHeaderSection.visibility = View.GONE
            binding.layoutVaultHeaderSection.visibility = View.VISIBLE
            binding.layoutRecentContainer.visibility = View.GONE
            binding.layoutVaultContainer.visibility = View.VISIBLE
            binding.fabVaultAdd.visibility = if (isSelectionMode) View.GONE else View.VISIBLE
        } else {
            binding.tabRecent.setTextColor(primaryText)
            binding.tabVault.setTextColor(secondaryText)
            binding.layoutRecentHeaderSection.visibility = View.VISIBLE
            binding.layoutVaultHeaderSection.visibility = View.GONE
            binding.layoutRecentContainer.visibility = View.VISIBLE
            binding.layoutVaultContainer.visibility = View.GONE
            binding.fabVaultAdd.text = "Add"
            binding.fabVaultAdd.visibility = if (isSelectionMode) View.GONE else View.VISIBLE
        }
        syncHeaderScrollState()
        positionSegmentIndicator(animate = false)
        if (isSelectionMode) {
            syncSelectionToAdapters()
            updateSelectionBarUi(animate = false)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent?) {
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

        val vaultItemId = intent?.getStringExtra(EXTRA_VAULT_ITEM_ID)
        if (!vaultItemId.isNullOrBlank()) {
            intent.removeExtra(EXTRA_VAULT_ITEM_ID)
            val item = repository.getDoubtById(vaultItemId)
            if (item != null) {
                openedForVaultPicker = true
                binding.root.post {
                    if (!isFinishing && !isDestroyed) {
                        VaultDialogs.showSaveToVaultPicker(
                            context = this,
                            vaultRepo = vaultRepo,
                            doubtRepo = repository,
                            item = item,
                            onDismissed = {
                                if (openedForVaultPicker) {
                                    openedForVaultPicker = false
                                    moveTaskToBack(true)
                                }
                            }
                        )
                    } else {
                        openedForVaultPicker = false
                    }
                }
            }
        }
    }

    private fun setupAdaptersAndLists() {
        recentAdapter = DoubtAdapter(
            onCopySession = { session -> DoubtShareHelper.handleCopySession(this, repository, sessionPrefs, session) },
            onShareAllSession = { session -> DoubtShareHelper.showShareSessionFilterDialog(this, repository, session) },
            onSessionMoreClick = { anchor, session -> showSessionMoreMenu(anchor, session) },
            onItemClick = { item ->
                DoubtEditorDialogs.showEditDialog(this, repository, dialogThumbExecutor, item) {
                    DoubtShareHelper.shareDoubt(this, it)
                }
            },
            onThumbnailClick = { item, sourceView ->
                val loc = IntArray(2)
                sourceView.getLocationOnScreen(loc)
                val rect = Rect(loc[0], loc[1], loc[0] + sourceView.width, loc[1] + sourceView.height)
                val ordered = recentAdapter.getDisplayedItems()
                val startIdx = ordered.indexOfFirst { it.id == item.id }.coerceAtLeast(0)
                openImageViewer(
                    items = ordered.ifEmpty { listOf(item) },
                    startIndex = startIdx,
                    sourceRect = rect
                )
            },
            onShareClick = { item -> DoubtShareHelper.shareDoubt(this, item) },
            onSetSolved = { item, solved, anchorView ->
                val fresh = repository.findDoubtByIdOrShortCode(item.id) ?: item
                val prev = fresh.isEffectivelySolved
                if (!repository.setSolved(fresh.id, solved)) {
                    Toast.makeText(
                        this,
                        repository.lastWriteError ?: "Could not update solved state",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    refreshAllViews()
                    if (solved) {
                        binding.confettiOverlay.burstFromView(anchorView, count = 20)
                    }
                    showSolvedUndoPill(
                        if (solved) "Marked solved" else "Marked unsolved"
                    ) {
                        repository.restoreSolvedStates(mapOf(fresh.id to prev))
                        refreshAllViews()
                    }
                }
            },
            onMoveClick = { item -> showMoveToSessionDialog(item) },
            onDeleteClick = { item ->
                if (repository.softDeleteDoubt(item.id) != null) {
                    showUndoPill("Moved to Trash") {
                        if (repository.restoreDoubt(item.id) == null) {
                            Toast.makeText(
                                this,
                                repository.lastWriteError ?: "Could not undo delete",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                } else {
                    Toast.makeText(this, repository.lastWriteError ?: "Could not delete item", Toast.LENGTH_LONG).show()
                }
            },
            onDoubtNoteClick = { item ->
                DoubtEditorDialogs.showEditDialog(this, repository, dialogThumbExecutor, item, focusDoubtNote = true) {
                    DoubtShareHelper.shareDoubt(this, it)
                }
            },
            onSaveToVaultClick = { item ->
                openSaveToVaultWithUndo(listOf(item))
            },
            onCopyToFolderClick = { item ->
                VaultDialogs.showCopyToFolderPickerForItems(this, vaultRepo, repository, listOf(item))
            },
            onRemoveFromVaultClick = { item ->
                val snap = DoubtRepository.VaultSnapshot(
                    vaultSubjectId = item.vaultSubjectId,
                    vaultChapterId = item.vaultChapterId,
                    isVaulted = item.isVaulted,
                    isDirectVaultNote = item.isDirectVaultNote
                )
                if (repository.removeFromVault(item.id)) {
                    showUndoPill("Removed from Vault (kept in Recent)") {
                        repository.restoreVaultStates(mapOf(item.id to snap))
                    }
                } else {
                    Toast.makeText(this, repository.lastWriteError ?: "Could not update Vault state", Toast.LENGTH_LONG).show()
                }
            },
            onChangeMetaClick = { item ->
                val label = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
                DoubtEditorDialogs.showBulkTagDialog(this, repository, listOf(item), label, ::showUndoPill)
            },
            onItemLongClick = { item, sectionKey, _ ->
                if (isSelectionMode) {
                    toggleItemSelection(item.id)
                } else {
                    enterSelectionMode(initialIds = setOf(item.id), scopeSessionKey = sectionKey)
                }
            },
            onThumbnailLongClick = { item, sectionKey, _ ->
                if (isSelectionMode) {
                    toggleItemSelection(item.id)
                } else {
                    showPeekPreview(item, sectionKey)
                }
            },
            onToggleSelect = { item ->
                toggleItemSelection(item.id)
            },
            showVaultBadge = true,
            resolveVaultSubjectName = { subjectId -> vaultRepo.getSubjectById(subjectId)?.name },
            isVaultOrphaned = { item ->
                item.isVaulted && (
                    vaultRepo.getSubjectById(item.vaultSubjectId) == null ||
                        (!item.vaultChapterId.isNullOrBlank() && vaultRepo.getChapterById(item.vaultChapterId) == null)
                    )
            }
        )

        binding.rvDoubts.layoutManager = if (isLandscape()) {
            GridLayoutManager(this, 2).apply {
                spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(position: Int): Int {
                        val row = recentAdapter.currentList.getOrNull(position)
                        return if (row is DoubtAdapter.Row.DoubtRow) 1 else 2
                    }
                }
            }
        } else {
            LinearLayoutManager(this)
        }
        binding.rvDoubts.adapter = recentAdapter
        (binding.rvDoubts.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.rvDoubts.edgeEffectFactory = BounceEdgeEffectFactory()
        attachFabScrollBehavior(binding.rvDoubts)
        setupJumpRail(
            rail = binding.railRecentJump,
            bubble = binding.tvRecentJumpBubble,
            recyclerView = binding.rvDoubts
        ) {
            buildJumpTargets(recentAdapter.currentList, positionOffset = 0)
        }

        val recentSwipeCallback = DoubtSwipeCallback(
            context = this,
            getRowAt = { pos ->
                if (pos in 0 until recentAdapter.itemCount) recentAdapter.currentList[pos] else null
            },
            onToggleSolved = { item, targetSolved ->
                val fresh = repository.findDoubtByIdOrShortCode(item.id) ?: item
                val prev = fresh.isEffectivelySolved
                if (prev == targetSolved) {
                    refreshAllViews()
                } else {
                    val pos = recentAdapter.currentList.indexOfFirst {
                        it is DoubtAdapter.Row.DoubtRow && it.doubt.id == fresh.id
                    }
                    if (!repository.setSolved(fresh.id, targetSolved)) {
                        if (pos >= 0) recentAdapter.notifyItemChanged(pos)
                        Toast.makeText(
                            this,
                            repository.lastWriteError ?: "Could not update solved state",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        refreshAllViews()
                        if (targetSolved) {
                            burstConfettiAtAdapterItem(binding.rvDoubts, pos)
                        }
                        showSolvedUndoPill(if (targetSolved) "Marked solved" else "Marked unsolved") {
                            repository.restoreSolvedStates(mapOf(fresh.id to prev))
                            refreshAllViews()
                        }
                    }
                }
            },
            onSaveToVault = { item ->
                openSaveToVaultWithUndo(listOf(item))
            },
            isSwipeEnabled = { !isSelectionMode }
        )
        binding.rvDoubts.addOnItemTouchListener(recentSwipeCallback.gestureGateListener)
        ItemTouchHelper(recentSwipeCallback).attachToRecyclerView(binding.rvDoubts)
        binding.rvDoubts.setRecyclerListener { holder ->
            recentSwipeCallback.flushPendingForView(holder.itemView)
        }

        vaultFolderAdapter = VaultAdapter(
            onSubjectClick = { subject ->
                collapseSpeedDial(animate = false)
                selectedVaultSubjectId = subject.id
                selectedVaultChapterId = null
                currentVaultFilter = DoubtFilter.ALL
                selectedVaultTagFilter = null
                binding.chipGroupVaultFilter.check(R.id.chipVaultAll)
                if (currentTab == MainTab.VAULT && !isSelectionMode) resetFabVisibility(extend = true)
                binding.appBarMain.setExpanded(true, true)
                refreshVaultView()
            },
            onSubjectRename = { subject ->
                VaultDialogs.showCreateOrRenameSubjectDialog(this, vaultRepo, existing = subject) {
                    refreshVaultView()
                }
            },
            onSubjectDelete = { subject ->
                VaultDialogs.showDeleteSubjectDialog(this, vaultRepo, repository, subject) {
                    if (selectedVaultSubjectId == subject.id) {
                        selectedVaultSubjectId = null
                        selectedVaultChapterId = null
                    }
                    refreshAllViews()
                }
            },
            onChapterClick = { chapter ->
                collapseSpeedDial(animate = false)
                selectedVaultSubjectId = chapter.subjectId
                selectedVaultChapterId = chapter.id
                currentVaultFilter = DoubtFilter.ALL
                selectedVaultTagFilter = null
                binding.chipGroupVaultFilter.check(R.id.chipVaultAll)
                if (currentTab == MainTab.VAULT && !isSelectionMode) resetFabVisibility(extend = true)
                binding.appBarMain.setExpanded(true, true)
                refreshVaultView()
            },
            onChapterRename = { chapter ->
                VaultDialogs.showCreateOrRenameChapterDialog(
                    this,
                    vaultRepo,
                    chapter.subjectId,
                    parentChapterId = chapter.parentChapterId,
                    existing = chapter
                ) {
                    refreshVaultView()
                }
            },
            onChapterDelete = { chapter ->
                val subtreeIds = vaultRepo.getDescendantChapterIds(chapter.id, includeSelf = true)
                val parentAfterDelete = vaultRepo.getEffectiveParentId(chapter.id)
                VaultDialogs.showDeleteChapterDialog(this, vaultRepo, repository, chapter) {
                    if (selectedVaultChapterId != null && selectedVaultChapterId in subtreeIds) {
                        selectedVaultChapterId = parentAfterDelete
                    }
                    refreshAllViews()
                }
            },
            onSubjectRevise = { subject ->
                startActivity(
                    ReviseActivity.createIntent(
                        context = this,
                        title = subject.name,
                        subjectId = subject.id,
                        unsolvedOnly = true
                    )
                )
            },
            onChapterRevise = { chapter ->
                val breadcrumb = vaultRepo.formatBreadcrumbPath(chapter.subjectId, chapter.id)
                    .ifBlank { chapter.name }
                startActivity(
                    ReviseActivity.createIntent(
                        context = this,
                        title = breadcrumb,
                        chapterId = chapter.id,
                        unsolvedOnly = true
                    )
                )
            },
            onRingCompleted100 = { ringView ->
                binding.confettiOverlay.burstFromView(ringView, count = 24)
            }
        )

        vaultItemsAdapter = DoubtAdapter(
            onCopySession = {},
            onShareAllSession = {},
            onItemClick = { item ->
                DoubtEditorDialogs.showEditDialog(this, repository, dialogThumbExecutor, item) {
                    DoubtShareHelper.shareDoubt(this, it)
                }
            },
            onThumbnailClick = { item, sourceView ->
                val loc = IntArray(2)
                sourceView.getLocationOnScreen(loc)
                val rect = Rect(loc[0], loc[1], loc[0] + sourceView.width, loc[1] + sourceView.height)
                val ordered = vaultItemsAdapter.getDisplayedItems()
                val startIdx = ordered.indexOfFirst { it.id == item.id }.coerceAtLeast(0)
                openImageViewer(
                    items = ordered.ifEmpty { listOf(item) },
                    startIndex = startIdx,
                    sourceRect = rect
                )
            },
            onShareClick = { item -> DoubtShareHelper.shareDoubt(this, item) },
            onSetSolved = { item, solved, anchorView ->
                val fresh = repository.findDoubtByIdOrShortCode(item.id) ?: item
                val prev = fresh.isEffectivelySolved
                if (!repository.setSolved(fresh.id, solved)) {
                    Toast.makeText(
                        this,
                        repository.lastWriteError ?: "Could not update solved state",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    refreshAllViews()
                    if (solved) {
                        binding.confettiOverlay.burstFromView(anchorView, count = 20)
                    }
                    showSolvedUndoPill(if (solved) "Marked solved" else "Marked unsolved") {
                        repository.restoreSolvedStates(mapOf(fresh.id to prev))
                        refreshAllViews()
                    }
                }
            },
            onMoveClick = { item -> showMoveToSessionDialog(item) },
            onDeleteClick = { item ->
                if (repository.softDeleteDoubt(item.id) != null) {
                    showUndoPill("Moved to Trash") {
                        if (repository.restoreDoubt(item.id) == null) {
                            Toast.makeText(
                                this,
                                repository.lastWriteError ?: "Could not undo delete",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                } else {
                    Toast.makeText(this, repository.lastWriteError ?: "Could not delete item", Toast.LENGTH_LONG).show()
                }
            },
            onDoubtNoteClick = { item ->
                DoubtEditorDialogs.showEditDialog(this, repository, dialogThumbExecutor, item, focusDoubtNote = true) {
                    DoubtShareHelper.shareDoubt(this, it)
                }
            },
            onSaveToVaultClick = { item ->
                openSaveToVaultWithUndo(listOf(item))
            },
            onCopyToFolderClick = { item ->
                VaultDialogs.showCopyToFolderPickerForItems(this, vaultRepo, repository, listOf(item))
            },
            onRemoveFromVaultClick = { item ->
                val snap = DoubtRepository.VaultSnapshot(
                    vaultSubjectId = item.vaultSubjectId,
                    vaultChapterId = item.vaultChapterId,
                    isVaulted = item.isVaulted,
                    isDirectVaultNote = item.isDirectVaultNote
                )
                if (repository.removeFromVault(item.id)) {
                    showUndoPill("Removed from Vault (kept in Recent)") {
                        repository.restoreVaultStates(mapOf(item.id to snap))
                    }
                } else {
                    Toast.makeText(this, repository.lastWriteError ?: "Could not update Vault state", Toast.LENGTH_LONG).show()
                }
            },
            onChangeMetaClick = { item ->
                val label = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
                DoubtEditorDialogs.showBulkTagDialog(this, repository, listOf(item), label, ::showUndoPill)
            },
            onItemLongClick = { item, _, _ ->
                if (isSelectionMode) {
                    toggleItemSelection(item.id)
                } else {
                    enterSelectionMode(initialIds = setOf(item.id), scopeSessionKey = null)
                }
            },
            onThumbnailLongClick = { item, _, _ ->
                if (isSelectionMode) {
                    toggleItemSelection(item.id)
                } else {
                    showPeekPreview(item, sectionKey = null)
                }
            },
            onToggleSelect = { item ->
                toggleItemSelection(item.id)
            },
            showVaultBadge = false,
            resolveVaultSubjectName = { subjectId -> vaultRepo.getSubjectById(subjectId)?.name },
            isVaultOrphaned = { item ->
                item.isVaulted && (
                    vaultRepo.getSubjectById(item.vaultSubjectId) == null ||
                        (!item.vaultChapterId.isNullOrBlank() && vaultRepo.getChapterById(item.vaultChapterId) == null)
                    )
            }
        )

        vaultConcatAdapter = ConcatAdapter(vaultFolderAdapter, vaultItemsAdapter)

        val vaultSwipeCallback = DoubtSwipeCallback(
            context = this,
            getRowAt = { pos ->
                if (pos in 0 until vaultItemsAdapter.itemCount) {
                    vaultItemsAdapter.currentList[pos]
                } else {
                    null
                }
            },
            onToggleSolved = { item, targetSolved ->
                val fresh = repository.findDoubtByIdOrShortCode(item.id) ?: item
                val prev = fresh.isEffectivelySolved
                if (prev == targetSolved) {
                    refreshAllViews()
                } else {
                    val localIdx = vaultItemsAdapter.currentList.indexOfFirst {
                        it is DoubtAdapter.Row.DoubtRow && it.doubt.id == fresh.id
                    }
                    if (!repository.setSolved(fresh.id, targetSolved)) {
                        if (localIdx >= 0) vaultItemsAdapter.notifyItemChanged(localIdx)
                        Toast.makeText(
                            this,
                            repository.lastWriteError ?: "Could not update solved state",
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        refreshAllViews()
                        if (targetSolved && localIdx >= 0) {
                            val globalPos = if (binding.rvVault.adapter === vaultConcatAdapter) {
                                vaultFolderAdapter.itemCount + localIdx
                            } else {
                                localIdx
                            }
                            burstConfettiAtAdapterItem(binding.rvVault, globalPos)
                        }
                        showSolvedUndoPill(if (targetSolved) "Marked solved" else "Marked unsolved") {
                            repository.restoreSolvedStates(mapOf(fresh.id to prev))
                            refreshAllViews()
                        }
                    }
                }
            },
            onSaveToVault = { item ->
                openSaveToVaultWithUndo(listOf(item))
            },
            vaultActionLabel = "Move",
            isSwipeEnabled = { !isSelectionMode },
            canSwipeHolder = { vh -> vh.bindingAdapter === vaultItemsAdapter }
        )
        binding.rvVault.addOnItemTouchListener(vaultSwipeCallback.gestureGateListener)
        vaultItemsSwipeHelper = ItemTouchHelper(vaultSwipeCallback)
        vaultItemsSwipeHelper.attachToRecyclerView(binding.rvVault)
        binding.rvVault.setRecyclerListener { holder ->
            vaultSwipeCallback.flushPendingForView(holder.itemView)
        }

        binding.rvVault.layoutManager = if (isLandscape()) {
            GridLayoutManager(this, 2).apply {
                spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                    override fun getSpanSize(position: Int): Int {
                        return if (binding.rvVault.adapter === vaultConcatAdapter) {
                            val folderCount = vaultFolderAdapter.itemCount
                            if (position < folderCount) {
                                2
                            } else {
                                val row = vaultItemsAdapter.currentList.getOrNull(position - folderCount)
                                if (row is DoubtAdapter.Row.DoubtRow) 1 else 2
                            }
                        } else {
                            2
                        }
                    }
                }
            }
        } else {
            LinearLayoutManager(this)
        }
        binding.rvVault.adapter = vaultFolderAdapter
        (binding.rvVault.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        binding.rvVault.edgeEffectFactory = BounceEdgeEffectFactory()
        attachFabScrollBehavior(binding.rvVault)
        setupJumpRail(
            rail = binding.railVaultJump,
            bubble = binding.tvVaultJumpBubble,
            recyclerView = binding.rvVault
        ) {
            buildVaultJumpTargets()
        }
    }

    private fun isLandscape(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun setupTopBarAndSearch() {
        binding.btnSearchToggle.setOnClickListener {
            expandSearchBar()
        }

        binding.btnSearchClear.setOnClickListener {
            val currentText = binding.etSearch.text?.toString().orEmpty()
            if (currentText.isNotEmpty()) {
                binding.etSearch.setText("")
            } else {
                collapseSearchBar()
            }
        }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim().orEmpty()
                refreshAllViews()
            }
        })
        binding.etSearch.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(v.windowToken, 0)
                v.clearFocus()
                true
            } else {
                false
            }
        }

        binding.btnExportAll.setOnClickListener {
            openExportBackupDialog()
        }

        binding.btnSettings.setOnClickListener {
            startActivity(SettingsActivity.createIntent(this))
        }
    }

    private fun expandSearchBar() {
        if (isSearchExpanded) return
        collapseSpeedDial(animate = false)
        isSearchExpanded = true
        updateMonoBottomDockVisuals()
        syncHeaderScrollState()
        binding.appBarMain.setExpanded(true, true)
        val searchView = binding.layoutSearchExpanded
        val defaultBar = binding.layoutTopBarDefault

        MotionTokens.cancelViewSprings(searchView, DynamicAnimation.SCALE_X, DynamicAnimation.ALPHA)
        MotionTokens.cancelViewSprings(defaultBar, DynamicAnimation.ALPHA)
        searchView.visibility = View.VISIBLE
        if (MotionTokens.isReducedMotion(this)) {
            defaultBar.visibility = View.INVISIBLE
            searchView.alpha = 1f
            searchView.scaleX = 1f
            focusSearchInput()
            return
        }

        searchView.pivotX = (searchView.parent as? View)?.width?.toFloat()?.takeIf { it > 0f }
            ?: resources.displayMetrics.widthPixels.toFloat()
        searchView.alpha = 0f
        searchView.scaleX = 1f
        MotionTokens.springFade(defaultBar, 0f) {
            if (isSearchExpanded) defaultBar.visibility = View.INVISIBLE
        }
        // Wait for layout pass so width/height are non-zero on first expand and reveal radiates from Search icon.
        searchView.post {
            if (!isSearchExpanded || !searchView.isAttachedToWindow) return@post
            val w = searchView.width
            val h = searchView.height
            if (w <= 0 || h <= 0) {
                MotionTokens.springFade(searchView, 1f)
                return@post
            }
            val endRadius = hypot(w.toDouble(), h.toDouble()).toFloat()
            val revealCx = (w - (24f * resources.displayMetrics.density)).toInt().coerceIn(0, w)
            val revealCy = h / 2
            searchView.alpha = 1f
            try {
                searchRevealAnimator?.cancel()
                searchRevealAnimator = ViewAnimationUtils.createCircularReveal(searchView, revealCx, revealCy, 0f, endRadius).apply {
                    duration = 280L
                    addListener(object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            if (searchRevealAnimator === animation) {
                                searchRevealAnimator = null
                            }
                        }
                    })
                    start()
                }
            } catch (_: Exception) {
                searchRevealAnimator = null
                MotionTokens.springFade(searchView, 1f)
            }
        }
        focusSearchInput()
    }

    private fun collapseSearchBar() {
        if (!isSearchExpanded) return
        isSearchExpanded = false
        updateMonoBottomDockVisuals()
        syncHeaderScrollState()
        searchRevealAnimator?.cancel()
        searchRevealAnimator = null
        val searchView = binding.layoutSearchExpanded
        val defaultBar = binding.layoutTopBarDefault

        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.etSearch.windowToken, 0)
        binding.etSearch.clearFocus()
        if (binding.etSearch.text?.isNotEmpty() == true) {
            binding.etSearch.setText("")
        }
        searchQuery = ""
        refreshAllViews()

        MotionTokens.cancelViewSprings(searchView, DynamicAnimation.SCALE_X, DynamicAnimation.ALPHA)
        MotionTokens.cancelViewSprings(defaultBar, DynamicAnimation.ALPHA)
        defaultBar.visibility = View.VISIBLE
        if (MotionTokens.isReducedMotion(this)) {
            defaultBar.alpha = 1f
            searchView.scaleX = 1f
            searchView.visibility = View.GONE
            return
        }

        MotionTokens.springFade(defaultBar, 1f)
        MotionTokens.springFade(searchView, 0f) {
            if (!isSearchExpanded) {
                searchView.scaleX = 1f
                searchView.visibility = View.GONE
            }
        }
        MotionTokens.springTo(
            view = searchView,
            property = DynamicAnimation.SCALE_X,
            finalValue = 0.35f,
            stiffness = MotionTokens.SNAPPY_STIFFNESS,
            dampingRatio = MotionTokens.SNAPPY_DAMPING
        )
    }

    private fun focusSearchInput() {
        binding.etSearch.requestFocus()
        binding.etSearch.post {
            if (isSearchExpanded) {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(binding.etSearch, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun setupSegmentedSwitch() {
        binding.layoutSegmentedSwitch.post {
            positionSegmentIndicator(animate = false)
        }
        binding.layoutSegmentedSwitch.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            positionSegmentIndicator(animate = false)
        }

        binding.tabRecent.setOnClickListener {
            switchTab(MainTab.RECENT)
        }
        binding.tabVault.setOnClickListener {
            switchTab(MainTab.VAULT)
        }
    }

    private fun switchTab(tab: MainTab) {
        if (currentTab == tab) return
        collapseSpeedDial(animate = false)
        if (isSelectionMode) {
            exitSelectionMode(animate = false)
        }
        currentTab = tab
        positionSegmentIndicator(animate = true)

        val activeTabText = if (activePalette.isMono) activePalette.onPrimary else activePalette.primary
        val secondaryText = activePalette.textSecondary
        if (tab == MainTab.RECENT) {
            binding.tabRecent.setTextColor(activeTabText)
            binding.tabVault.setTextColor(secondaryText)
            MotionTokens.cancelAllSprings(binding.layoutVaultContainer)
            MotionTokens.cancelAllSprings(binding.layoutRecentContainer)
            MotionTokens.cancelStaggerCascade(binding.rvVault)
            binding.layoutVaultHeaderSection.visibility = View.GONE
            binding.layoutRecentHeaderSection.visibility = View.VISIBLE
            binding.layoutVaultContainer.visibility = View.GONE
            binding.layoutRecentContainer.visibility = View.VISIBLE
            binding.layoutRecentContainer.alpha = 1f
            binding.appBarMain.setExpanded(true, true)
            syncHeaderScrollState()
            binding.fabVaultAdd.text = "Add"
            if (!isSelectionMode) resetFabVisibility(extend = true)
            MotionTokens.popView(binding.tabRecent, 0.94f)
            MotionTokens.popView(binding.fabVaultAdd, 0.88f)
            runSafeTabFade(binding.layoutRecentContainer)
            MotionTokens.runStaggerCascade(binding.rvDoubts)
            binding.railRecentJump.refreshAvailability(!isSelectionMode)
        } else {
            binding.tabRecent.setTextColor(secondaryText)
            binding.tabVault.setTextColor(activeTabText)
            MotionTokens.cancelAllSprings(binding.layoutRecentContainer)
            MotionTokens.cancelAllSprings(binding.layoutVaultContainer)
            MotionTokens.cancelStaggerCascade(binding.rvDoubts)
            binding.layoutRecentHeaderSection.visibility = View.GONE
            binding.layoutVaultHeaderSection.visibility = View.VISIBLE
            binding.layoutRecentContainer.visibility = View.GONE
            binding.layoutVaultContainer.visibility = View.VISIBLE
            binding.layoutVaultContainer.alpha = 1f
            binding.appBarMain.setExpanded(true, true)
            syncHeaderScrollState()
            if (!isSelectionMode) resetFabVisibility(extend = true)
            MotionTokens.popView(binding.tabVault, 0.94f)
            MotionTokens.popView(binding.fabVaultAdd, 0.88f)
            refreshVaultView()
            runSafeTabFade(binding.layoutVaultContainer)
            MotionTokens.runStaggerCascade(binding.rvVault)
            binding.railVaultJump.refreshAvailability(!isSelectionMode)
        }
        updateMonoBottomDockVisuals()
        repositionUndoPill()
    }

    private fun attachFabScrollBehavior(recyclerView: androidx.recyclerview.widget.RecyclerView) {
        recyclerView.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                if (isSelectionMode || isSpeedDialOpen) return
                val fab = binding.fabVaultAdd
                if (dy > 8 && fab.isExtended) {
                    fab.shrink()
                }
                if (dy > 14 && !isFabTuckedAway) {
                    isFabTuckedAway = true
                    val hideOffset = (fab.height.takeIf { it > 0 } ?: (64f * resources.displayMetrics.density).toInt()) +
                        32f * resources.displayMetrics.density
                    if (MotionTokens.isReducedMotion(this@MainActivity)) {
                        fab.translationY = hideOffset
                        fab.alpha = 0f
                    } else {
                        MotionTokens.springTo(fab, DynamicAnimation.TRANSLATION_Y, hideOffset, MotionTokens.SNAPPY_STIFFNESS, 0.85f)
                        MotionTokens.springFade(fab, 0f)
                    }
                } else if (dy < -6 || !rv.canScrollVertically(-1)) {
                    if (isFabTuckedAway) {
                        isFabTuckedAway = false
                        if (MotionTokens.isReducedMotion(this@MainActivity)) {
                            fab.translationY = 0f
                            fab.alpha = 1f
                        } else {
                            MotionTokens.springTo(fab, DynamicAnimation.TRANSLATION_Y, 0f, MotionTokens.SPATIAL_STIFFNESS, MotionTokens.SPATIAL_DAMPING)
                            MotionTokens.springFade(fab, 1f)
                        }
                    }
                    if ((dy < -10 || !rv.canScrollVertically(-1)) && !fab.isExtended) {
                        fab.extend()
                    }
                }
            }
        })
    }

    private fun resetFabVisibility(extend: Boolean) {
        val fab = binding.fabVaultAdd
        isFabTuckedAway = false
        MotionTokens.cancelViewSprings(fab, DynamicAnimation.TRANSLATION_Y, DynamicAnimation.ALPHA)
        fab.visibility = View.VISIBLE
        fab.translationY = 0f
        fab.alpha = 1f
        if (extend) fab.extend()
    }

    private fun runSafeTabFade(target: View) {
        if (MotionTokens.isReducedMotion(this) || !target.isAttachedToWindow) {
            target.alpha = 1f
            return
        }
        MotionTokens.cancelViewSprings(target, DynamicAnimation.ALPHA)
        target.alpha = 0.55f
        MotionTokens.springFade(target, 1f)
    }

    private fun positionSegmentIndicator(animate: Boolean) {
        val track = binding.layoutSegmentedSwitch
        val indicator = binding.vSegmentIndicator
        val innerWidth = track.width - track.paddingStart - track.paddingEnd
        if (innerWidth <= 0) return
        val half = innerWidth / 2
        val lp = indicator.layoutParams
        if (lp.width != half) {
            lp.width = half
            indicator.layoutParams = lp
        }
        val targetX = if (currentTab == MainTab.RECENT) 0f else half.toFloat()
        if (animate) {
            MotionTokens.springTo(
                view = indicator,
                property = DynamicAnimation.TRANSLATION_X,
                finalValue = targetX,
                stiffness = MotionTokens.SPATIAL_STIFFNESS,
                dampingRatio = MotionTokens.SPATIAL_DAMPING
            )
        } else {
            indicator.translationX = targetX
        }
    }

    private fun setupFilterChips() {
        binding.chipGroupFilter.setOnCheckedStateChangeListener { group, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: R.id.chipFilterAll
            group.findViewById<View>(checkedId)?.let { MotionTokens.popView(it, 0.91f) }
            currentFilter = when (checkedId) {
                R.id.chipFilterSkipped -> DoubtFilter.SKIPPED_OR
                R.id.chipFilterDoubts -> DoubtFilter.DOUBTS
                R.id.chipFilterSolved -> DoubtFilter.SOLVED
                else -> DoubtFilter.ALL
            }
            pendingRecentFilterCascade = true
            refreshDoubts()
        }

        binding.chipGroupVaultFilter.setOnCheckedStateChangeListener { group, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: R.id.chipVaultAll
            group.findViewById<View>(checkedId)?.let { MotionTokens.popView(it, 0.91f) }
            currentVaultFilter = when (checkedId) {
                R.id.chipVaultSkipped -> DoubtFilter.SKIPPED_OR
                R.id.chipVaultDoubts -> DoubtFilter.DOUBTS
                R.id.chipVaultSolved -> DoubtFilter.SOLVED
                else -> DoubtFilter.ALL
            }
            pendingVaultFilterCascade = true
            refreshVaultView()
        }

        binding.btnRecentTagFilter.setOnClickListener {
            showTagFilterChooser(forVault = false)
        }
        val clearRecentTag = View.OnClickListener {
            selectedTagFilter = null
            refreshDoubts()
        }
        binding.chipRecentActiveTag.setOnClickListener(clearRecentTag)
        binding.chipRecentActiveTag.setOnCloseIconClickListener(clearRecentTag)

        binding.btnVaultTagFilter.setOnClickListener {
            showTagFilterChooser(forVault = true)
        }
        val clearVaultTag = View.OnClickListener {
            selectedVaultTagFilter = null
            refreshVaultView()
        }
        binding.chipVaultActiveTag.setOnClickListener(clearVaultTag)
        binding.chipVaultActiveTag.setOnCloseIconClickListener(clearVaultTag)
    }

    private fun showTagFilterChooser(forVault: Boolean) {
        val availableTags = repository.getAllAvailableTags()
        val options = arrayOf("All Tags") + availableTags.toTypedArray()
        val activeTag = if (forVault) selectedVaultTagFilter else selectedTagFilter
        val checkedIndex = if (activeTag == null) {
            0
        } else {
            val idx = availableTags.indexOfFirst { it.equals(activeTag, ignoreCase = true) }
            if (idx >= 0) idx + 1 else 0
        }
        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle("Filter by Tag")
                .setSingleChoiceItems(options, checkedIndex) { dialog, which ->
                    val chosen = if (which == 0) null else availableTags.getOrNull(which - 1)
                    if (forVault) {
                        selectedVaultTagFilter = chosen
                        refreshVaultView()
                    } else {
                        selectedTagFilter = chosen
                        refreshDoubts()
                    }
                    dialog.dismiss()
                }
                .setNegativeButton("Cancel", null),
            activePalette
        )
    }

    private fun updateTagFilterUi(
        button: android.widget.ImageButton,
        activeContainer: View,
        activeChip: com.google.android.material.chip.Chip,
        activeTag: String?,
        accentOverride: Int? = null
    ) {
        val accent = accentOverride ?: activePalette.primary
        val container = if (accentOverride != null) {
            ColorUtils.blendARGB(activePalette.card, accentOverride, if (activePalette.isDark) 0.24f else 0.14f)
        } else {
            activePalette.primaryContainer
        }
        val onContainer = if (accentOverride != null) {
            if (activePalette.isDark) ColorUtils.blendARGB(accentOverride, Color.WHITE, 0.45f)
            else ColorUtils.blendARGB(accentOverride, Color.parseColor("#141310"), 0.22f)
        } else {
            activePalette.onPrimaryContainer
        }
        if (!activeTag.isNullOrBlank()) {
            button.imageTintList = ColorStateList.valueOf(onContainer)
            button.background = AppThemeManager.pillDrawable(container)
            activeContainer.visibility = View.VISIBLE
            activeChip.text = "Tag: $activeTag"
            activeChip.chipBackgroundColor = ColorStateList.valueOf(container)
            activeChip.chipStrokeColor = ColorStateList.valueOf(accent)
            activeChip.setTextColor(onContainer)
            activeChip.closeIconTint = ColorStateList.valueOf(onContainer)
        } else {
            button.imageTintList = ColorStateList.valueOf(activePalette.textSecondary)
            val typedValue = android.util.TypedValue()
            if (theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, typedValue, true)) {
                button.setBackgroundResource(typedValue.resourceId)
            } else {
                button.background = null
            }
            activeContainer.visibility = View.GONE
        }
    }

    private fun matchesTagFilter(item: DoubtItem, activeTag: String?): Boolean {
        if (activeTag.isNullOrBlank()) return true
        return item.tags.any { it.equals(activeTag, ignoreCase = true) }
    }

    private fun openExportBackupDialog() {
        DoubtShareHelper.showExportDialog(
            context = this,
            repository = repository,
            vaultRepo = vaultRepo,
            onSaveBackupFile = {
                val suggestedName = "doubtbubble-backup-${LocalDate.now()}.zip"
                try {
                    createBackupLauncher.launch(suggestedName)
                } catch (_: Exception) {
                    Toast.makeText(this, "No document saver available on this device", Toast.LENGTH_SHORT).show()
                }
            },
            onRestoreBackupFile = {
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

    private fun saveBackupToUri(uri: Uri) {
        if (backupExecutor.isShutdown) return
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
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    outcome.onSuccess { res ->
                        DoubtShareHelper.presentBackupImportResult(this, res)
                        refreshAllViews()
                    }.onFailure { err ->
                        val reason = err.message?.takeIf { it.isNotBlank() } ?: "Invalid backup file"
                        Toast.makeText(this, "Import failed: $reason", Toast.LENGTH_LONG).show()
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun setupSmartOrganizeStrip() {
        binding.btnSmartStripDismiss.setOnClickListener {
            val currentUnfiled = repository.getDayGroups(DoubtFilter.ALL)
                .flatMap { it.sessions }
                .filter { it.isQuickFallback || it.isGeneral }
                .sumOf { it.doubts.size }
            dismissedUnfiledCount = currentUnfiled
            MotionTokens.springFade(binding.layoutSmartStrip, 0f) {
                if (dismissedUnfiledCount >= currentUnfiled) {
                    binding.layoutSmartStrip.visibility = View.GONE
                }
            }
        }
        binding.layoutSmartStrip.setOnClickListener {
            val unfiledSessions = repository.getDayGroups(DoubtFilter.ALL)
                .flatMap { it.sessions }
                .filter { it.isQuickFallback || it.isGeneral }
            val primary = unfiledSessions.firstOrNull() ?: return@setOnClickListener
            val allUnfiled = unfiledSessions.flatMap { it.doubts }
            val options = arrayOf(
                "Rename \"${primary.title}\"",
                "Move All (${allUnfiled.size}) to Session",
                "Save All (${allUnfiled.size}) to Vault"
            )
            AppThemeManager.showStyledDialog(
                MaterialAlertDialogBuilder(this)
                    .setTitle("Organize ${allUnfiled.size} unfiled capture(s)")
                    .setItems(options) { _, which ->
                        when (which) {
                            0 -> showRenameSessionDialog(primary)
                            1 -> showMoveItemsDialog(
                                items = allUnfiled,
                                sourceSessionKey = null,
                                sourceDateIso = primary.dateIso,
                                sourceSessionId = primary.sessionId,
                                excludedSessionKeys = unfiledSessions.map { it.sectionKey }.toSet()
                            )
                            2 -> openSaveToVaultWithUndo(
                                items = allUnfiled,
                                pickerTitle = "Unfiled captures"
                            )
                        }
                    }
                    .setNegativeButton("Cancel", null),
                activePalette
            )
        }
    }

    private fun setHeaderScrollEnabled(enabled: Boolean) {
        val lp = binding.layoutCollapsibleHeader.layoutParams as? AppBarLayout.LayoutParams ?: return
        val desired = if (enabled) {
            AppBarLayout.LayoutParams.SCROLL_FLAG_SCROLL or
                AppBarLayout.LayoutParams.SCROLL_FLAG_ENTER_ALWAYS or
                AppBarLayout.LayoutParams.SCROLL_FLAG_SNAP
        } else {
            0
        }
        if (lp.scrollFlags != desired) {
            lp.scrollFlags = desired
            binding.layoutCollapsibleHeader.layoutParams = lp
        }
        if (!enabled) {
            binding.appBarMain.setExpanded(true, true)
        }
    }

    private fun syncHeaderScrollState() {
        val isActiveListEmpty = if (currentTab == MainTab.RECENT) {
            binding.layoutEmpty.visibility == View.VISIBLE
        } else {
            binding.layoutVaultEmpty.visibility == View.VISIBLE
        }
        setHeaderScrollEnabled(!isSearchExpanded && !isActiveListEmpty)
    }

    private fun setupUndoBar() {
        binding.btnUndoAction.setOnClickListener {
            val action = pendingUndoAction
            pendingUndoAction = null
            dismissUndoPillImmediately()
            action?.invoke()
        }
    }

    private fun repositionUndoPill() {
        val bar = binding.layoutUndoBar
        if (bar.visibility != View.VISIBLE) return
        val density = resources.displayMetrics.density
        val bottomMarginPx = when {
            isSelectionMode -> (binding.layoutSelectionBar.height.takeIf { it > 0 } ?: (110 * density).toInt()) + (18 * density).toInt()
            else -> (84 * density).toInt()
        }
        val lp = bar.layoutParams as? android.widget.FrameLayout.LayoutParams
        if (lp != null && lp.bottomMargin != bottomMarginPx) {
            lp.bottomMargin = bottomMarginPx
            bar.layoutParams = lp
        }
    }

    private fun showSolvedUndoPill(message: String, onUndo: () -> Unit) {
        showUndoPillInternal(message, SOLVED_UNDO_DURATION_MS, onUndo)
    }

    private fun showUndoPill(message: String, onUndo: () -> Unit) {
        showUndoPillInternal(message, UNDO_DURATION_MS, onUndo)
    }

    private fun showUndoPillInternal(message: String, durationMs: Long, onUndo: () -> Unit) {
        undoGeneration++
        val myGen = undoGeneration
        undoDismissRunnable?.let { uiHandler.removeCallbacks(it) }
        undoTimerAnimator?.cancel()
        val bar = binding.layoutUndoBar
        bar.animate().cancel()
        MotionTokens.cancelViewSprings(bar, DynamicAnimation.TRANSLATION_Y, DynamicAnimation.ALPHA)
        pendingUndoAction = onUndo

        binding.tvUndoMessage.text = message

        val density = resources.displayMetrics.density
        bar.visibility = View.VISIBLE
        bar.isClickable = false
        bar.isFocusable = false
        repositionUndoPill()
        if (!MotionTokens.isReducedMotion(this)) {
            bar.translationY = 36f * density
            bar.alpha = 0f
            bar.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(180L)
                .start()
        } else {
            bar.translationY = 0f
            bar.alpha = 1f
        }

        // Shrinking timer bar across durationMs
        binding.vUndoTimerFill.pivotX = 0f
        binding.vUndoTimerFill.scaleX = 1f
        if (!MotionTokens.isReducedMotion(this)) {
            undoTimerAnimator = ObjectAnimator.ofFloat(binding.vUndoTimerFill, View.SCALE_X, 1f, 0f).apply {
                duration = durationMs
                interpolator = LinearInterpolator()
                start()
            }
        }

        val dismissTask = Runnable {
            if (undoGeneration == myGen) {
                pendingUndoAction = null
                hideUndoPill(animate = true)
            }
        }
        undoDismissRunnable = dismissTask
        uiHandler.postDelayed(dismissTask, durationMs)
    }

    private fun dismissUndoPillImmediately() {
        undoGeneration++
        undoDismissRunnable?.let { uiHandler.removeCallbacks(it) }
        undoDismissRunnable = null
        undoTimerAnimator?.cancel()
        undoTimerAnimator = null
        pendingUndoAction = null
        val bar = binding.layoutUndoBar
        bar.animate().cancel()
        MotionTokens.cancelViewSprings(bar, DynamicAnimation.TRANSLATION_Y, DynamicAnimation.ALPHA)
        bar.alpha = 0f
        bar.translationY = 0f
        bar.visibility = View.GONE
    }

    private fun hideUndoPill(animate: Boolean) {
        undoGeneration++
        val myGen = undoGeneration
        undoDismissRunnable?.let { uiHandler.removeCallbacks(it) }
        undoDismissRunnable = null
        undoTimerAnimator?.cancel()
        undoTimerAnimator = null
        val bar = binding.layoutUndoBar
        bar.animate().cancel()
        MotionTokens.cancelViewSprings(bar, DynamicAnimation.TRANSLATION_Y, DynamicAnimation.ALPHA)
        if (bar.visibility != View.VISIBLE) return
        if (!animate || MotionTokens.isReducedMotion(this)) {
            bar.alpha = 0f
            bar.translationY = 0f
            bar.visibility = View.GONE
            return
        }
        bar.animate()
            .alpha(0f)
            .translationY(28f * resources.displayMetrics.density)
            .setDuration(200L)
            .withEndAction {
                if (undoGeneration == myGen) {
                    bar.translationY = 0f
                    bar.visibility = View.GONE
                }
            }
            .start()
    }

    private fun burstConfettiAtAdapterItem(rv: androidx.recyclerview.widget.RecyclerView, position: Int) {
        if (position < 0) return
        val vh = rv.findViewHolderForAdapterPosition(position) ?: return
        val anchor = vh.itemView.findViewById<View>(R.id.cbSolved) ?: vh.itemView
        binding.confettiOverlay.burstFromView(anchor, count = 20)
    }

    private fun setupVaultChrome() {
        binding.btnVaultBack.setOnClickListener {
            navigateVaultUp()
        }

        binding.btnVaultOverviewRevise.setOnClickListener {
            startActivity(
                ReviseActivity.createIntent(
                    context = this,
                    title = "All Unsolved Vault",
                    unsolvedOnly = true,
                    reviseAllVaulted = true
                )
            )
        }

        binding.btnVaultRevise.setOnClickListener {
            val subject = vaultRepo.getSubjectById(selectedVaultSubjectId) ?: return@setOnClickListener
            val chapter = vaultRepo.getChapterById(selectedVaultChapterId)
            val title = vaultRepo.formatBreadcrumbPath(subject.id, chapter?.id).ifBlank { subject.name }
            startActivity(
                if (chapter != null) {
                    ReviseActivity.createIntent(
                        context = this,
                        title = title,
                        chapterId = chapter.id,
                        unsolvedOnly = false
                    )
                } else {
                    ReviseActivity.createIntent(
                        context = this,
                        title = title,
                        subjectId = subject.id,
                        unsolvedOnly = false
                    )
                }
            )
        }

        binding.btnVaultMore.setOnClickListener { anchor ->
            val subject = vaultRepo.getSubjectById(selectedVaultSubjectId) ?: return@setOnClickListener
            val chapter = vaultRepo.getChapterById(selectedVaultChapterId)
            val folderBreadcrumb = vaultRepo.formatBreadcrumbPath(subject.id, chapter?.id).ifBlank { subject.name }
            val popup = PopupMenu(anchor.context, anchor)
            popup.menu.add(0, 1, 0, "Share All")
            popup.menu.add(0, 2, 1, "Copy All")
            popup.menu.add(0, 7, 2, "New Folder")
            popup.menu.add(0, 3, 3, "Add Note")
            popup.menu.add(0, 4, 4, "Import Images")
            popup.menu.add(0, 5, 5, "Select Items")
            popup.menu.add(0, 6, 6, "Sort: ${sessionPrefs.chapterSortOrder.label}")
            popup.setOnMenuItemClickListener { menuItem ->
                when (menuItem.itemId) {
                    1 -> {
                        val allItems = if (chapter != null) {
                            val subtreeIds = vaultRepo.getDescendantChapterIds(chapter.id, includeSelf = true)
                                .ifEmpty { setOf(chapter.id) }
                            repository.getDoubtsForVaultChapterIds(subtreeIds, unsolvedOnly = false)
                        } else {
                            repository.getDoubtsForVaultSubject(subject.id, unsolvedOnly = false)
                        }
                        DoubtShareHelper.showShareCategoryDialog(this, allItems, folderBreadcrumb)
                    }
                    2 -> {
                        val extraPred = buildVaultChapterExtraPredicate(selectedVaultTagFilter)
                        val items = if (chapter != null) {
                            val subtreeIds = vaultRepo.getDescendantChapterIds(chapter.id, includeSelf = true)
                                .ifEmpty { setOf(chapter.id) }
                            repository.getDoubtsForVaultChapterIds(
                                chapterIds = subtreeIds,
                                unsolvedOnly = false,
                                filter = currentVaultFilter,
                                extraPredicate = extraPred,
                                sortOrder = sessionPrefs.chapterSortOrder
                            )
                        } else {
                            repository.getDoubtsForVaultSubject(
                                subjectId = subject.id,
                                unsolvedOnly = false,
                                filter = currentVaultFilter,
                                extraPredicate = extraPred,
                                sortOrder = sessionPrefs.chapterSortOrder
                            )
                        }
                        if (items.isEmpty()) {
                            Toast.makeText(this, "No items to copy in this folder", Toast.LENGTH_SHORT).show()
                        } else {
                            val text = items.mapIndexed { idx, item ->
                                val label = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
                                val note = RichTextMarkup.stripFormatting(item.content).trim()
                                if (note.isNotBlank()) "${idx + 1}. $label\n$note" else "${idx + 1}. $label"
                            }.joinToString("\n\n")
                            DoubtShareHelper.copyText(this, text, "Copied ${items.size} item(s)")
                        }
                    }
                    7 -> VaultDialogs.showCreateOrRenameChapterDialog(
                        context = this,
                        vaultRepo = vaultRepo,
                        subjectId = subject.id,
                        parentChapterId = chapter?.id
                    ) {
                        refreshVaultView()
                    }
                    3 -> VaultDialogs.showAddVaultNoteDialog(
                        context = this,
                        doubtRepo = repository,
                        subject = subject,
                        chapter = chapter,
                        breadcrumbPath = folderBreadcrumb
                    )
                    4 -> launchImagePickerForVaultFolder(subject.id, chapter?.id, subject.name)
                    5 -> enterSelectionMode(initialIds = emptySet(), scopeSessionKey = null)
                    6 -> showChapterSortDialog()
                }
                true
            }
            popup.show()
        }

        setupVaultSpeedDial()

        binding.fabVaultAdd.setOnClickListener {
            if (currentTab == MainTab.RECENT) {
                MotionTokens.popView(binding.fabVaultAdd, 0.9f)
                val targetSession = buildRecentAddTargetSession()
                val options = arrayOf("Add Note", "Add Image / Screenshot")
                AppThemeManager.showStyledDialog(
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Add to ${targetSession.title}")
                        .setItems(options) { _, which ->
                            if (which == 0) {
                                DoubtEditorDialogs.showAddNoteToSessionDialog(this, repository, targetSession)
                            } else {
                                launchImagePickerForSession(targetSession)
                            }
                        }
                        .setNegativeButton("Cancel", null),
                    activePalette
                )
                return@setOnClickListener
            }
            val subject = vaultRepo.getSubjectById(selectedVaultSubjectId)
            if (subject == null) {
                MotionTokens.popView(binding.fabVaultAdd, 0.9f)
                VaultDialogs.showCreateOrRenameSubjectDialog(this, vaultRepo) {
                    refreshVaultView()
                }
            } else {
                toggleSpeedDial()
            }
        }
    }

    private fun setupVaultSpeedDial() {
        val optionViews = listOf(
            binding.btnSpeedDialNewFolder,
            binding.btnSpeedDialAddNote,
            binding.btnSpeedDialImportImages
        )
        optionViews.forEach { MotionTokens.attachPressFeedback(it, 0.95f) }

        binding.vSpeedDialScrim.setOnClickListener {
            collapseSpeedDial(animate = true)
        }
        binding.btnSpeedDialNewFolder.setOnClickListener {
            val subject = vaultRepo.getSubjectById(selectedVaultSubjectId)
            val chapter = vaultRepo.getChapterById(selectedVaultChapterId)
            collapseSpeedDial(animate = true)
            if (subject != null) {
                VaultDialogs.showCreateOrRenameChapterDialog(
                    context = this,
                    vaultRepo = vaultRepo,
                    subjectId = subject.id,
                    parentChapterId = chapter?.id
                ) {
                    refreshVaultView()
                }
            }
        }
        binding.btnSpeedDialAddNote.setOnClickListener {
            val subject = vaultRepo.getSubjectById(selectedVaultSubjectId)
            val chapter = vaultRepo.getChapterById(selectedVaultChapterId)
            val breadcrumb = vaultRepo.formatBreadcrumbPath(subject?.id, chapter?.id)
            collapseSpeedDial(animate = true)
            if (subject != null) {
                VaultDialogs.showAddVaultNoteDialog(
                    context = this,
                    doubtRepo = repository,
                    subject = subject,
                    chapter = chapter,
                    breadcrumbPath = breadcrumb
                )
            }
        }
        binding.btnSpeedDialImportImages.setOnClickListener {
            val subject = vaultRepo.getSubjectById(selectedVaultSubjectId)
            val chapter = vaultRepo.getChapterById(selectedVaultChapterId)
            collapseSpeedDial(animate = true)
            if (subject != null) {
                launchImagePickerForVaultFolder(subject.id, chapter?.id, subject.name)
            }
        }
    }

    private fun clearSpeedDialTasks() {
        for (task in speedDialTasks) {
            uiHandler.removeCallbacks(task)
        }
        speedDialTasks.clear()
    }

    private fun toggleSpeedDial() {
        if (isSpeedDialOpen) {
            collapseSpeedDial(animate = true)
        } else {
            expandSpeedDial()
        }
    }

    private fun expandSpeedDial() {
        if (isSpeedDialOpen) return
        clearSpeedDialTasks()
        hideUndoPill(animate = false)
        isSpeedDialOpen = true
        resetFabVisibility(extend = false)
        speedDialWasFabExtended = binding.fabVaultAdd.isExtended
        binding.fabVaultAdd.shrink()
        binding.fabVaultAdd.contentDescription = "Close add menu"

        val scrim = binding.vSpeedDialScrim
        val menu = binding.layoutVaultSpeedDial
        // Bottom-to-top stagger order: Import Images (bottom) -> Add Note (mid) -> New Folder (top)
        val rowsBottomToTop = listOf(
            binding.btnSpeedDialImportImages,
            binding.btnSpeedDialAddNote,
            binding.btnSpeedDialNewFolder
        )
        val density = resources.displayMetrics.density
        val startOffsetY = 26f * density

        MotionTokens.cancelAllSprings(scrim)
        rowsBottomToTop.forEach { MotionTokens.cancelAllSprings(it) }

        scrim.visibility = View.VISIBLE
        menu.visibility = View.VISIBLE

        if (MotionTokens.isReducedMotion(this)) {
            binding.fabVaultAdd.rotation = 45f
            scrim.alpha = 1f
            rowsBottomToTop.forEach { row ->
                row.alpha = 1f
                row.translationY = 0f
                row.scaleX = 1f
                row.scaleY = 1f
            }
            return
        }

        MotionTokens.springRotate(binding.fabVaultAdd, 45f)
        MotionTokens.springFade(scrim, 1f)

        rowsBottomToTop.forEachIndexed { idx, row ->
            row.alpha = 0f
            row.translationY = startOffsetY
            row.scaleX = 0.78f
            row.scaleY = 0.78f
            val delayMs = idx * 45L
            val task = Runnable {
                if (!isSpeedDialOpen || !row.isAttachedToWindow) return@Runnable
                MotionTokens.springFade(row, 1f)
                MotionTokens.springTo(
                    view = row,
                    property = DynamicAnimation.TRANSLATION_Y,
                    finalValue = 0f,
                    stiffness = MotionTokens.SPATIAL_STIFFNESS,
                    dampingRatio = 0.60f
                )
                MotionTokens.springTo(
                    view = row,
                    property = DynamicAnimation.SCALE_X,
                    finalValue = 1f,
                    stiffness = MotionTokens.SNAPPY_STIFFNESS,
                    dampingRatio = 0.60f
                )
                MotionTokens.springTo(
                    view = row,
                    property = DynamicAnimation.SCALE_Y,
                    finalValue = 1f,
                    stiffness = MotionTokens.SNAPPY_STIFFNESS,
                    dampingRatio = 0.60f
                )
            }
            speedDialTasks.add(task)
            if (delayMs == 0L) task.run() else uiHandler.postDelayed(task, delayMs)
        }
    }

    private fun collapseSpeedDial(animate: Boolean) {
        if (!isSpeedDialOpen && binding.layoutVaultSpeedDial.visibility != View.VISIBLE &&
            binding.vSpeedDialScrim.visibility != View.VISIBLE
        ) {
            return
        }
        clearSpeedDialTasks()
        isSpeedDialOpen = false
        binding.fabVaultAdd.contentDescription = "Add"

        val scrim = binding.vSpeedDialScrim
        val menu = binding.layoutVaultSpeedDial
        val rowsTopToBottom = listOf(
            binding.btnSpeedDialNewFolder,
            binding.btnSpeedDialAddNote,
            binding.btnSpeedDialImportImages
        )
        val density = resources.displayMetrics.density
        val exitOffsetY = 18f * density

        MotionTokens.cancelAllSprings(scrim)
        rowsTopToBottom.forEach { MotionTokens.cancelAllSprings(it) }

        if (!animate || MotionTokens.isReducedMotion(this)) {
            binding.fabVaultAdd.rotation = 0f
            if (speedDialWasFabExtended && !isSelectionMode) {
                binding.fabVaultAdd.extend()
            }
            scrim.alpha = 0f
            scrim.visibility = View.GONE
            menu.visibility = View.GONE
            rowsTopToBottom.forEach { row ->
                row.alpha = 1f
                row.translationY = 0f
                row.scaleX = 1f
                row.scaleY = 1f
            }
            return
        }

        MotionTokens.springRotate(binding.fabVaultAdd, 0f)
        if (speedDialWasFabExtended && !isSelectionMode) {
            binding.fabVaultAdd.extend()
        }

        MotionTokens.springFade(scrim, 0f) {
            if (!isSpeedDialOpen) scrim.visibility = View.GONE
        }
        rowsTopToBottom.forEachIndexed { idx, row ->
            MotionTokens.springTo(
                view = row,
                property = DynamicAnimation.TRANSLATION_Y,
                finalValue = exitOffsetY,
                stiffness = MotionTokens.SNAPPY_STIFFNESS,
                dampingRatio = MotionTokens.EFFECTS_DAMPING
            )
            MotionTokens.springTo(
                view = row,
                property = DynamicAnimation.SCALE_X,
                finalValue = 0.85f,
                stiffness = MotionTokens.SNAPPY_STIFFNESS,
                dampingRatio = MotionTokens.EFFECTS_DAMPING
            )
            MotionTokens.springTo(
                view = row,
                property = DynamicAnimation.SCALE_Y,
                finalValue = 0.85f,
                stiffness = MotionTokens.SNAPPY_STIFFNESS,
                dampingRatio = MotionTokens.EFFECTS_DAMPING
            )
            MotionTokens.springFade(row, 0f) {
                if (!isSpeedDialOpen && idx == rowsTopToBottom.lastIndex) {
                    menu.visibility = View.GONE
                }
            }
        }
    }

    private fun showChapterSortDialog() {
        val modes = DoubtRepository.ChapterSortOrder.entries
        val labels = modes.map { it.label }.toTypedArray()
        val currentIdx = modes.indexOf(sessionPrefs.chapterSortOrder).coerceAtLeast(0)
        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle("Sort Chapter Items")
                .setSingleChoiceItems(labels, currentIdx) { dialog, which ->
                    sessionPrefs.chapterSortOrder = modes[which]
                    refreshVaultView()
                    dialog.dismiss()
                }
                .setNegativeButton("Cancel", null),
            activePalette
        )
    }

    private fun navigateVaultUp(): Boolean {
        collapseSpeedDial(animate = false)
        if (isSelectionMode) {
            exitSelectionMode(animate = false)
        }
        return when {
            selectedVaultChapterId != null -> {
                selectedVaultChapterId = vaultRepo.getEffectiveParentId(selectedVaultChapterId)
                currentVaultFilter = DoubtFilter.ALL
                selectedVaultTagFilter = null
                binding.chipGroupVaultFilter.check(R.id.chipVaultAll)
                if (currentTab == MainTab.VAULT && !isSelectionMode) resetFabVisibility(extend = true)
                binding.appBarMain.setExpanded(true, true)
                refreshVaultView()
                true
            }
            selectedVaultSubjectId != null -> {
                selectedVaultSubjectId = null
                currentVaultFilter = DoubtFilter.ALL
                selectedVaultTagFilter = null
                binding.chipGroupVaultFilter.check(R.id.chipVaultAll)
                if (currentTab == MainTab.VAULT && !isSelectionMode) resetFabVisibility(extend = true)
                binding.appBarMain.setExpanded(true, true)
                refreshVaultView()
                true
            }
            else -> false
        }
    }

    private fun setupSelectionBar() {
        binding.btnSelectionCancel.setOnClickListener {
            exitSelectionMode(animate = true)
        }
        binding.btnSelectionAll.setOnClickListener {
            selectAllInScope()
        }
        binding.btnBulkMove.setOnClickListener {
            val items = getSelectedItems()
            if (items.isEmpty()) return@setOnClickListener
            showMoveItemsDialog(items, sourceSessionKey = null, sourceDateIso = null, sourceSessionId = null) {
                exitSelectionMode(animate = true)
            }
        }
        binding.btnBulkVault.setOnClickListener {
            val items = getSelectedItems()
            if (items.isEmpty()) return@setOnClickListener
            openSaveToVaultWithUndo(
                items = items,
                pickerTitle = "${items.size} selected items",
                onFiled = { _, _ -> exitSelectionMode(animate = true) }
            )
        }
        binding.btnBulkCopy.setOnClickListener {
            val items = getSelectedItems()
            if (items.isEmpty()) return@setOnClickListener
            VaultDialogs.showCopyToFolderPickerForItems(
                context = this,
                vaultRepo = vaultRepo,
                doubtRepo = repository,
                items = items,
                pickerTitle = "${items.size} selected items",
                onCopied = { _, _, _ -> exitSelectionMode(animate = true) }
            )
        }
        binding.btnBulkUnvault.setOnClickListener {
            val items = getSelectedItems()
            if (items.isEmpty()) return@setOnClickListener
            val snapshots = items.associate { item ->
                item.id to DoubtRepository.VaultSnapshot(
                    vaultSubjectId = item.vaultSubjectId,
                    vaultChapterId = item.vaultChapterId,
                    isVaulted = item.isVaulted,
                    isDirectVaultNote = item.isDirectVaultNote
                )
            }
            val removed = repository.bulkRemoveFromVault(items.map { it.id }.toSet())
            exitSelectionMode(animate = true)
            if (removed > 0) {
                showUndoPill("Removed $removed from Vault") {
                    repository.restoreVaultStates(snapshots)
                }
            }
        }
        binding.btnBulkTag.setOnClickListener {
            val items = getSelectedItems()
            if (items.isEmpty()) return@setOnClickListener
            DoubtEditorDialogs.showBulkTagDialog(this, repository, items, "${items.size} selected item(s)", ::showUndoPill) {
                exitSelectionMode(animate = true)
            }
        }
        binding.btnBulkSolved.setOnClickListener {
            val items = getSelectedItems()
            if (items.isEmpty()) return@setOnClickListener
            val prevStates = items.associate { it.id to it.isEffectivelySolved }
            val markSolved = !items.all { it.isEffectivelySolved }
            val updated = repository.bulkSetSolved(items.map { it.id }.toSet(), markSolved)
            val label = if (markSolved) "solved" else "unsolved"
            if (markSolved) {
                binding.confettiOverlay.burstFromView(it, count = 22)
            }
            exitSelectionMode(animate = true)
            refreshAllViews()
            if (updated > 0) {
                showSolvedUndoPill("Marked $updated item(s) as $label") {
                    repository.restoreSolvedStates(prevStates)
                    refreshAllViews()
                }
            }
        }
        binding.btnBulkShare.setOnClickListener {
            val items = getSelectedItems().sortedBy { it.createdAtMillis }
            if (items.isEmpty()) return@setOnClickListener
            DoubtShareHelper.shareMixedItems(this, items, "DoubtBubble (${items.size} items)")
        }
        binding.btnBulkDelete.setOnClickListener {
            val items = getSelectedItems()
            if (items.isEmpty()) return@setOnClickListener
            val msg = "Move ${items.size} selected item(s) to Trash? You can undo right away or restore later from Settings → Trash Bin."
            val dialog = MaterialAlertDialogBuilder(this)
                .setTitle("Move ${items.size} item(s) to Trash?")
                .setMessage(msg)
                .setPositiveButton("Move to Trash") { _, _ ->
                    val trashedIds = repository.bulkSoftDeleteDoubts(items.map { it.id }.toSet())
                    exitSelectionMode(animate = true)
                    if (trashedIds.isNotEmpty()) {
                        showUndoPill("Moved ${trashedIds.size} item(s) to Trash") {
                            if (repository.bulkRestoreDoubts(trashedIds) == 0) {
                                Toast.makeText(
                                    this,
                                    repository.lastWriteError ?: "Could not undo delete",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    } else {
                        Toast.makeText(this, repository.lastWriteError ?: "Could not delete selected items", Toast.LENGTH_LONG).show()
                    }
                }
                .setNegativeButton("Cancel", null)
                .create()
            dialog.setOnShowListener { AppThemeManager.styleAlertDialog(dialog, activePalette) }
            dialog.show()
        }
    }

    private fun setupBubbleAndSessionControls() {
        binding.layoutActiveSessionChip.setOnClickListener {
            MotionTokens.popView(it, 0.96f)
            val active = sessionPrefs.getActiveSession()
            SessionDialDialog.show(
                context = this,
                initialStartMillis = active?.startMillis,
                initialEndMillis = active?.endMillis,
                initialLabel = active?.label.orEmpty()
            ) { startMs, endMs, label ->
                val created = sessionPrefs.saveOrUpdateActiveSession(startMs, endMs, label)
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
                updateBubbleStatusUi(forceRunning = false)
            }
        }
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isSpeedDialOpen) {
                    collapseSpeedDial(animate = true)
                } else if (isSelectionMode) {
                    exitSelectionMode(animate = true)
                } else if (isSearchExpanded) {
                    collapseSearchBar()
                } else if (currentTab == MainTab.VAULT && navigateVaultUp()) {
                    // Navigated up inside Vault hierarchy
                } else if (currentTab == MainTab.VAULT) {
                    switchTab(MainTab.RECENT)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        repository.addListener(repoListener)
        vaultRepo.addListener(vaultListener)
        sessionPrefs.addListener(sessionPrefsListener)
        OverlayService.addRunningListener(serviceRunningListener)
        refreshAllViews()
        updateBubbleStatusUi()
        updateActiveSessionUi()
        startExamPaceTicker()
    }

    override fun onStop() {
        super.onStop()
        stopExamPaceTicker()
        pacePulseAnimator?.cancel()
        pacePulseAnimator = null
        repository.removeListener(repoListener)
        vaultRepo.removeListener(vaultListener)
        sessionPrefs.removeListener(sessionPrefsListener)
        OverlayService.removeRunningListener(serviceRunningListener)
    }

    override fun onResume() {
        super.onResume()
        if (sessionPrefs.themeSignature != appliedThemeSignature) {
            recreate()
            return
        }
        refreshAllViews()
        recentAdapter.refreshStaleThumbnails()
        vaultItemsAdapter.refreshStaleThumbnails()
        updateBubbleStatusUi()
        updateActiveSessionUi()
    }

    override fun onDestroy() {
        clearSpeedDialTasks()
        stopExamPaceTicker()
        bubbleCollapseAnim?.cancel()
        bubbleCollapseAnim = null
        clearPeekBitmap()
        uiHandler.removeCallbacksAndMessages(null)
        undoTimerAnimator?.cancel()
        searchRevealAnimator?.cancel()
        searchRevealAnimator = null
        pacePulseAnimator?.cancel()
        dialogThumbExecutor.shutdownNow()
        recentAdapter.shutdown()
        vaultItemsAdapter.shutdown()
        super.onDestroy()
    }

    private fun startExamPaceTicker() {
        stopExamPaceTicker()
        val task = object : Runnable {
            override fun run() {
                updateActiveSessionUi()
                uiHandler.postDelayed(this, EXAM_PACE_TICK_MS)
            }
        }
        paceTickRunnable = task
        uiHandler.postDelayed(task, EXAM_PACE_TICK_MS)
    }

    private fun stopExamPaceTicker() {
        paceTickRunnable?.let { uiHandler.removeCallbacks(it) }
        paceTickRunnable = null
    }

    private fun refreshAllViews() {
        if (isSelectionMode) {
            val validIds = repository.getAllDoubts().map { it.id }.toSet()
            selectedIds.retainAll(validIds)
            syncSelectionToAdapters()
            updateSelectionBarUi(animate = false)
        }
        recentAdapter.setActiveSessionId(sessionPrefs.getActiveSession()?.id)
        refreshDoubts()
        refreshMonoQuickStrip()
        if (currentTab == MainTab.VAULT) {
            refreshVaultView()
        }
    }

    private fun matchesSearch(item: DoubtItem, rawQuery: String): Boolean {
        if (rawQuery.isBlank()) return true
        val q = rawQuery.lowercase()
        val vaultBreadcrumb = vaultRepo.formatBreadcrumbPath(item.vaultSubjectId, item.vaultChapterId)
        val cleanContent = RichTextMarkup.stripFormatting(item.content)
        val cleanSolution = RichTextMarkup.stripFormatting(item.solutionText)
        return item.shortCode.lowercase().contains(q) ||
            item.title.lowercase().contains(q) ||
            item.questionLabel.orEmpty().lowercase().contains(q) ||
            cleanContent.lowercase().contains(q) ||
            cleanSolution.lowercase().contains(q) ||
            item.ocrText.lowercase().contains(q) ||
            item.subject.lowercase().contains(q) ||
            item.sessionLabel.lowercase().contains(q) ||
            item.tags.any { it.lowercase().contains(q) } ||
            vaultBreadcrumb.lowercase().contains(q)
    }

    private fun refreshDoubts() {
        val query = searchQuery
        val tagFilter = selectedTagFilter
        updateTagFilterUi(
            button = binding.btnRecentTagFilter,
            activeContainer = binding.layoutRecentActiveTag,
            activeChip = binding.chipRecentActiveTag,
            activeTag = tagFilter
        )
        val extraPred: ((DoubtItem) -> Boolean)? = if (query.isNotBlank() || !tagFilter.isNullOrBlank()) {
            { item -> matchesSearch(item, query) && matchesTagFilter(item, tagFilter) }
        } else {
            null
        }
        val allDayGroups = repository.getDayGroups(DoubtFilter.ALL)
        val allRecentItems = allDayGroups
            .flatMap { day -> day.sessions.flatMap { it.doubts } }
            .let { list -> if (extraPred != null) list.filter(extraPred) else list }

        val allCount = allRecentItems.size
        val orCount = allRecentItems.count { it.category == DoubtItem.CATEGORY_SKIPPED_OR }
        val doubtCount = allRecentItems.count {
            it.category == DoubtItem.CATEGORY_DOUBT || it.category == DoubtItem.CATEGORY_NOTE
        }
        val solvedCount = allRecentItems.count { it.isEffectivelySolved }

        binding.chipFilterAll.text = if (allCount > 0) "All $allCount" else getString(R.string.filter_all)
        binding.chipFilterSkipped.text = if (orCount > 0) "OR $orCount" else getString(R.string.filter_skipped_or)
        binding.chipFilterDoubts.text = if (doubtCount > 0) "Doubts $doubtCount" else getString(R.string.filter_doubts)
        binding.chipFilterSolved.text = if (solvedCount > 0) "Solved $solvedCount" else getString(R.string.filter_solved)

        // Smart Organize Strip for unfiled Quick Captures / General items (reappears if new unfiled captures arrive)
        val unfiledCount = allDayGroups
            .flatMap { it.sessions }
            .filter { it.isQuickFallback || it.isGeneral }
            .sumOf { it.doubts.size }
        if (unfiledCount < dismissedUnfiledCount) {
            dismissedUnfiledCount = unfiledCount
        }
        if (unfiledCount > 0 && unfiledCount > dismissedUnfiledCount && query.isBlank() && tagFilter.isNullOrBlank()) {
            MotionTokens.cancelViewSprings(binding.layoutSmartStrip, DynamicAnimation.ALPHA)
            binding.layoutSmartStrip.alpha = 1f
            binding.layoutSmartStrip.visibility = View.VISIBLE
            binding.tvSmartStripText.text = if (unfiledCount == 1) {
                "1 unfiled capture • Organize"
            } else {
                "$unfiledCount unfiled captures • Organize"
            }
        } else {
            binding.layoutSmartStrip.visibility = View.GONE
        }

        val groups = repository.getDayGroups(
            filter = currentFilter,
            extraPredicate = extraPred
        )
        val shouldCascade = (!hasRunInitialRecentCascade || pendingRecentFilterCascade) &&
            groups.isNotEmpty() && currentTab == MainTab.RECENT
        pendingRecentFilterCascade = false
        recentAdapter.submitGroups(groups) {
            binding.railRecentJump.refreshAvailability(!isSelectionMode)
            if (currentTab == MainTab.RECENT && !isSelectionMode && isFabTuckedAway &&
                (groups.isEmpty() || !binding.rvDoubts.canScrollVertically(-1))
            ) {
                resetFabVisibility(extend = true)
            }
            if (shouldCascade) {
                hasRunInitialRecentCascade = true
                MotionTokens.runStaggerCascade(binding.rvDoubts)
            }
        }
        if (!hasShownLoadWarningToast) {
            val warning = repository.lastLoadWarning ?: vaultRepo.lastLoadWarning
            if (!warning.isNullOrBlank()) {
                hasShownLoadWarningToast = true
                Toast.makeText(this, warning, Toast.LENGTH_LONG).show()
            }
        }
        binding.layoutEmpty.visibility = if (groups.isEmpty()) View.VISIBLE else View.GONE
        if (currentTab == MainTab.RECENT) syncHeaderScrollState()
        if (groups.isEmpty()) {
            val loadError = repository.lastLoadError
            when {
                loadError != null -> {
                    binding.tvEmptyTitle.text = "Could not load doubts data"
                    binding.tvEmptySubtitle.text = "Your existing doubts.json was kept safe on disk. Editing and deletion are paused to prevent data loss. Restore a JSON backup in Settings."
                }
                !tagFilter.isNullOrBlank() -> {
                    binding.tvEmptyTitle.text = "No items tagged \"$tagFilter\""
                    binding.tvEmptySubtitle.text = "Tap the active tag chip above to clear the filter."
                }
                query.isNotBlank() -> {
                    binding.tvEmptyTitle.text = "No matches for \"$query\""
                    binding.tvEmptySubtitle.text = "Try searching another doubt note, title, subject, or chapter."
                }
                currentFilter == DoubtFilter.ALL -> {
                    binding.tvEmptyTitle.text = getString(R.string.empty_title)
                    binding.tvEmptySubtitle.text = getString(R.string.empty_subtitle)
                }
                currentFilter == DoubtFilter.SKIPPED_OR -> {
                    binding.tvEmptyTitle.text = "No skipped (OR) questions"
                    binding.tvEmptySubtitle.text = "Double-tap the floating bubble to silently capture an OR question."
                }
                currentFilter == DoubtFilter.DOUBTS -> {
                    binding.tvEmptyTitle.text = "No doubts in this filter"
                    binding.tvEmptySubtitle.text = "Single-tap the bubble or hold for the arc wheel to capture one."
                }
                else -> {
                    binding.tvEmptyTitle.text = "Nothing marked solved yet"
                    binding.tvEmptySubtitle.text = "Swipe right on any card to mark it solved."
                }
            }
        }
        // Always keep Export/Backup accessible so users can restore a JSON backup even on an empty install.
        binding.btnExportAll.isEnabled = true
        binding.btnExportAll.alpha = 1f
        if (currentTab == MainTab.RECENT && !isSelectionMode) {
            binding.fabVaultAdd.text = "Add"
            if (groups.isEmpty()) {
                resetFabVisibility(extend = true)
            } else {
                binding.fabVaultAdd.visibility = View.VISIBLE
            }
        }
    }

    private fun buildVaultChapterExtraPredicate(tagFilter: String?): ((DoubtItem) -> Boolean)? {
        return if (searchQuery.isNotBlank() || !tagFilter.isNullOrBlank()) {
            { item -> matchesSearch(item, searchQuery) && matchesTagFilter(item, tagFilter) }
        } else {
            null
        }
    }

    private fun buildRecentAddTargetSession(): SessionGroup {
        val group = sessionPrefs.resolveCaptureGroup()
        val start = group.startMillis
        val targetDateIso = if (!group.isQuickFallback && start != null && start > 0L) {
            runCatching {
                Instant.ofEpochMilli(start)
                    .atZone(ZoneId.systemDefault())
                    .toLocalDate()
                    .toString()
            }.getOrElse { LocalDate.now().toString() }
        } else {
            LocalDate.now().toString()
        }
        val displayTitle = if (group.isQuickFallback) {
            "Quick Captures"
        } else {
            group.sessionLabel.ifBlank { "Active Session" }
        }
        return SessionGroup(
            sectionKey = group.sessionId ?: "quick:$targetDateIso",
            dateIso = targetDateIso,
            isGeneral = false,
            sessionId = group.sessionId,
            title = displayTitle,
            sortTimestamp = System.currentTimeMillis(),
            doubts = emptyList(),
            isQuickFallback = group.isQuickFallback,
            rawLabel = group.sessionLabel,
            startMillis = group.startMillis,
            endMillis = group.endMillis
        )
    }

    private fun refreshVaultView() {
        val query = searchQuery.lowercase()
        val subject = vaultRepo.getSubjectById(selectedVaultSubjectId)
        val rawChapter = vaultRepo.getChapterById(selectedVaultChapterId)
        val chapter = if (subject != null && rawChapter != null && rawChapter.subjectId == subject.id) {
            rawChapter
        } else {
            null
        }

        if (subject == null) {
            selectedVaultSubjectId = null
            selectedVaultChapterId = null
        } else if (chapter == null) {
            selectedVaultChapterId = null
        }

        if (subject == null) {
            // Level 0: Subjects Home
            applyVaultSubjectTint(null)
            collapseSpeedDial(animate = false)
            binding.layoutVaultHeader.visibility = View.GONE
            binding.scrollVaultBreadcrumb.visibility = View.GONE
            binding.layoutVaultFiltersRow.visibility = View.GONE
            binding.scrollVaultTagChips.visibility = View.GONE
            binding.layoutVaultActiveTag.visibility = View.GONE
            binding.fabVaultAdd.text = "New Subject"
            if (currentTab == MainTab.VAULT && !isSelectionMode) {
                resetFabVisibility(extend = true)
            }
            if (binding.rvVault.adapter !== vaultFolderAdapter) {
                binding.rvVault.adapter = vaultFolderAdapter
            }
            val (totalVaulted, solvedVaulted, unsolvedVaulted) = repository.getVaultOverviewStats()
            if (totalVaulted > 0 && query.isBlank()) {
                binding.layoutVaultOverview.visibility = View.VISIBLE
                binding.tvVaultOverviewStats.text = "$totalVaulted vaulted • $solvedVaulted solved • $unsolvedVaulted left"
                binding.btnVaultOverviewRevise.visibility = if (unsolvedVaulted > 0) View.VISIBLE else View.GONE
            } else {
                binding.layoutVaultOverview.visibility = View.GONE
            }
            val allSubjects = vaultRepo.getSubjects()
            val allDoubts = if (query.isNotBlank()) repository.getAllDoubts() else emptyList()
            val rows = allSubjects.mapNotNull { s ->
                val folders = vaultRepo.getChapters(s.id)
                val (solved, total) = repository.getSubjectStats(s.id)
                if (query.isNotBlank()) {
                    val nameHit = s.name.lowercase().contains(query)
                    val chHit = folders.any { it.name.lowercase().contains(query) }
                    val itemHit = allDoubts.any {
                        it.isVaulted && it.vaultSubjectId == s.id && matchesSearch(it, searchQuery)
                    }
                    if (!nameHit && !chHit && !itemHit) return@mapNotNull null
                }
                VaultAdapter.VaultRow.SubjectRow(
                    subject = s,
                    chapterCount = folders.size,
                    solvedCount = solved,
                    totalCount = total
                )
            }
            val shouldCascade = (lastVaultCascadeLevel != "subjects" || pendingVaultFilterCascade) &&
                rows.isNotEmpty() && currentTab == MainTab.VAULT
            pendingVaultFilterCascade = false
            vaultFolderAdapter.submitList(rows) {
                binding.railVaultJump.refreshAvailability(!isSelectionMode)
                if (shouldCascade) {
                    lastVaultCascadeLevel = "subjects"
                    MotionTokens.runStaggerCascade(binding.rvVault)
                }
            }
            binding.rvVault.visibility = if (rows.isEmpty()) View.GONE else View.VISIBLE
            binding.rvVault.alpha = 1f
            binding.layoutVaultEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            if (currentTab == MainTab.VAULT) syncHeaderScrollState()
            val loadError = vaultRepo.lastLoadError
            binding.tvVaultEmptyTitle.text = when {
                loadError != null && rows.isEmpty() -> "Could not load Vault data"
                query.isNotBlank() -> "No Vault matches for \"$searchQuery\""
                else -> getString(R.string.vault_empty_subjects_title)
            }
            binding.tvVaultEmptySubtitle.text = when {
                loadError != null && rows.isEmpty() -> "Your existing Vault file was kept safe on disk. Restart the app or restore from a JSON backup in Settings."
                query.isNotBlank() -> "Try another keyword or clear search."
                else -> getString(R.string.vault_empty_subjects_subtitle)
            }
            return
        }

        // Level 1+: Any Vault folder (Subject root OR arbitrarily nested subfolder)
        // Shows BOTH direct child folders AND direct items seamlessly via ConcatAdapter.
        val currentFolderId = chapter?.id
        val currentTitle = chapter?.name ?: subject.name
        val childFolders = vaultRepo.getChildChapters(subject.id, currentFolderId)
        val (folderSolved, folderTotal) = if (chapter != null) {
            val subtreeIds = vaultRepo.getDescendantChapterIds(chapter.id, includeSelf = true)
            repository.getFolderSubtreeStats(subtreeIds)
        } else {
            repository.getSubjectStats(subject.id)
        }

        val subjectTint = AppThemeManager.resolveSubjectTint(subject.name, subject.colorHex, activePalette)
        applyVaultSubjectTint(subjectTint)

        binding.layoutVaultHeader.visibility = View.VISIBLE
        binding.tvVaultHeaderTitle.text = currentTitle
        binding.tvVaultHeaderSubtitle.visibility = View.VISIBLE
        val subMeta = buildString {
            append("$folderSolved/$folderTotal solved")
            if (childFolders.isNotEmpty()) {
                append(" • ${childFolders.size} ${if (childFolders.size == 1) "folder" else "folders"}")
            }
        }
        binding.tvVaultHeaderSubtitle.text = subMeta
        renderVaultBreadcrumbs(subject, chapter, subjectTint.color)

        binding.btnVaultRevise.visibility = View.VISIBLE
        binding.btnVaultMore.visibility = View.VISIBLE
        binding.btnVaultRevise.alpha = if (folderTotal > 0) 1f else 0.4f
        binding.btnVaultRevise.isEnabled = folderTotal > 0
        binding.layoutVaultOverview.visibility = View.GONE
        binding.layoutVaultFiltersRow.visibility = View.VISIBLE

        val vaultTag = selectedVaultTagFilter
        updateTagFilterUi(
            button = binding.btnVaultTagFilter,
            activeContainer = binding.layoutVaultActiveTag,
            activeChip = binding.chipVaultActiveTag,
            activeTag = vaultTag,
            accentOverride = subjectTint.color
        )
        if (!isSpeedDialOpen) {
            binding.fabVaultAdd.text = "Add"
        }
        binding.fabVaultAdd.visibility = if (currentTab == MainTab.VAULT && !isSelectionMode) {
            View.VISIBLE
        } else {
            View.GONE
        }
        if (binding.rvVault.adapter !== vaultConcatAdapter) {
            binding.rvVault.adapter = vaultConcatAdapter
        }

        val extraVaultPred = buildVaultChapterExtraPredicate(vaultTag)
        val unfilteredDirectItems = repository.getDoubtsForVaultFolder(
            subjectId = subject.id,
            chapterId = currentFolderId,
            filter = DoubtFilter.ALL,
            sortOrder = sessionPrefs.chapterSortOrder
        )
        val allDirectItemsMatching = repository.getDoubtsForVaultFolder(
            subjectId = subject.id,
            chapterId = currentFolderId,
            filter = DoubtFilter.ALL,
            extraPredicate = extraVaultPred,
            sortOrder = sessionPrefs.chapterSortOrder
        )
        val chAll = allDirectItemsMatching.size
        val chOr = allDirectItemsMatching.count { it.category == DoubtItem.CATEGORY_SKIPPED_OR }
        val chDoubt = allDirectItemsMatching.count {
            it.category == DoubtItem.CATEGORY_DOUBT || it.category == DoubtItem.CATEGORY_NOTE
        }
        val chSolved = allDirectItemsMatching.count { it.isEffectivelySolved }
        binding.chipVaultAll.text = if (chAll > 0) "All $chAll" else getString(R.string.filter_all)
        binding.chipVaultSkipped.text = if (chOr > 0) "OR $chOr" else getString(R.string.filter_skipped_or)
        binding.chipVaultDoubts.text = if (chDoubt > 0) "Doubts $chDoubt" else getString(R.string.filter_doubts)
        binding.chipVaultSolved.text = if (chSolved > 0) "Solved $chSolved" else getString(R.string.filter_solved)

        renderVaultInlineTagChips(unfilteredDirectItems, vaultTag, subjectTint)

        val directItems = repository.getDoubtsForVaultFolder(
            subjectId = subject.id,
            chapterId = currentFolderId,
            filter = currentVaultFilter,
            extraPredicate = extraVaultPred,
            sortOrder = sessionPrefs.chapterSortOrder
        )

        val hasActiveItemFilter = currentVaultFilter != DoubtFilter.ALL || !vaultTag.isNullOrBlank() || query.isNotBlank()
        val folderRows = childFolders.mapNotNull { ch ->
            val subtreeIds = vaultRepo.getDescendantChapterIds(ch.id, includeSelf = true)
            val counts = repository.getFolderSubtreeCounts(subtreeIds)
            val directSubfolders = vaultRepo.getChildChapters(subject.id, ch.id).size
            if (hasActiveItemFilter) {
                val nameHit = query.isNotBlank() && ch.name.lowercase().contains(query)
                val matchingDescendant = repository.getDoubtsForVaultChapterIds(subtreeIds, unsolvedOnly = false)
                    .any { item ->
                        val catOk = when (currentVaultFilter) {
                            DoubtFilter.ALL -> true
                            DoubtFilter.SKIPPED_OR -> item.category == DoubtItem.CATEGORY_SKIPPED_OR
                            DoubtFilter.DOUBTS -> item.category == DoubtItem.CATEGORY_DOUBT || item.category == DoubtItem.CATEGORY_NOTE
                            DoubtFilter.SOLVED -> item.isEffectivelySolved
                        }
                        val extraOk = extraVaultPred == null || extraVaultPred(item)
                        catOk && extraOk
                    }
                if (!nameHit && !matchingDescendant) return@mapNotNull null
            }
            VaultAdapter.VaultRow.ChapterRow(
                chapter = ch,
                accentColorHex = subject.colorHex,
                subfolderCount = directSubfolders,
                solvedCount = counts.solvedCount,
                totalCount = counts.totalCount,
                orCount = counts.orCount,
                doubtCount = counts.doubtCount
            )
        }

        val levelKey = "folder:${subject.id}:${currentFolderId.orEmpty()}"
        val hasContent = folderRows.isNotEmpty() || directItems.isNotEmpty()
        val shouldCascade = (lastVaultCascadeLevel != levelKey || pendingVaultFilterCascade) &&
            hasContent && currentTab == MainTab.VAULT
        pendingVaultFilterCascade = false
        var committedFolder = false
        var committedItems = false
        val maybeCascade = {
            if (committedFolder && committedItems) {
                binding.railVaultJump.refreshAvailability(!isSelectionMode)
                if (currentTab == MainTab.VAULT && !isSelectionMode && isFabTuckedAway &&
                    (!hasContent || !binding.rvVault.canScrollVertically(-1))
                ) {
                    resetFabVisibility(extend = true)
                }
                if (shouldCascade) {
                    lastVaultCascadeLevel = levelKey
                    MotionTokens.runStaggerCascade(binding.rvVault)
                }
            }
        }
        vaultFolderAdapter.submitList(folderRows) {
            committedFolder = true
            maybeCascade()
        }
        vaultItemsAdapter.submitFlatItems(directItems) {
            committedItems = true
            maybeCascade()
        }

        binding.rvVault.visibility = if (!hasContent) View.GONE else View.VISIBLE
        binding.rvVault.alpha = 1f
        binding.layoutVaultEmpty.visibility = if (!hasContent) View.VISIBLE else View.GONE
        if (currentTab == MainTab.VAULT) syncHeaderScrollState()
        if (!hasContent && currentTab == MainTab.VAULT && !isSelectionMode) {
            resetFabVisibility(extend = true)
        }
        binding.tvVaultEmptyTitle.text = when {
            !vaultTag.isNullOrBlank() -> "No items tagged \"$vaultTag\""
            searchQuery.isNotBlank() -> "No matches for \"$searchQuery\""
            childFolders.isEmpty() && folderTotal == 0 -> getString(R.string.vault_empty_items_title)
            else -> "No matching items here"
        }
        binding.tvVaultEmptySubtitle.text = when {
            !vaultTag.isNullOrBlank() -> "Tap the active tag chip above to clear the filter."
            searchQuery.isNotBlank() -> "Clear search or switch filter chips."
            else -> getString(R.string.vault_empty_items_subtitle)
        }
    }

    private fun renderVaultBreadcrumbs(
        subject: VaultSubject,
        chapter: VaultChapter?,
        accentOverride: Int? = null
    ) {
        val container = binding.layoutVaultBreadcrumb
        container.removeAllViews()
        binding.scrollVaultBreadcrumb.visibility = View.VISIBLE
        val density = resources.displayMetrics.density
        val secondaryColor = activePalette.textSecondary
        val tertiaryColor = activePalette.textTertiary
        val primaryColor = accentOverride ?: activePalette.primary
        val textPrimary = activePalette.textPrimary

        val addSeparator = {
            container.addView(
                TextView(this).apply {
                    text = " › "
                    textSize = 11.5f
                    setTextColor(tertiaryColor)
                }
            )
        }

        val addCrumb = { label: String, isCurrent: Boolean, onClick: (() -> Unit)? ->
            val tv = TextView(this).apply {
                text = label
                textSize = 11.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                maxWidth = (140 * density).toInt()
                setPadding((4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt(), (4 * density).toInt())
                if (isCurrent) {
                    setTextColor(textPrimary)
                    setTypeface(null, android.graphics.Typeface.BOLD)
                } else {
                    setTextColor(if (onClick != null) primaryColor else secondaryColor)
                    if (onClick != null) {
                        val tvAttr = android.util.TypedValue()
                        if (theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tvAttr, true)) {
                            setBackgroundResource(tvAttr.resourceId)
                        }
                        isClickable = true
                        isFocusable = true
                        setOnClickListener { onClick() }
                    }
                }
            }
            container.addView(tv)
        }

        addCrumb("Vault", false) {
            collapseSpeedDial(animate = false)
            selectedVaultSubjectId = null
            selectedVaultChapterId = null
            currentVaultFilter = DoubtFilter.ALL
            selectedVaultTagFilter = null
            binding.chipGroupVaultFilter.check(R.id.chipVaultAll)
            if (currentTab == MainTab.VAULT && !isSelectionMode) resetFabVisibility(extend = true)
            refreshVaultView()
        }
        addSeparator()
        val ancestors = vaultRepo.getChapterAncestors(chapter?.id)
        addCrumb(subject.name, ancestors.isEmpty()) {
            collapseSpeedDial(animate = false)
            selectedVaultChapterId = null
            currentVaultFilter = DoubtFilter.ALL
            selectedVaultTagFilter = null
            binding.chipGroupVaultFilter.check(R.id.chipVaultAll)
            if (currentTab == MainTab.VAULT && !isSelectionMode) resetFabVisibility(extend = true)
            refreshVaultView()
        }
        ancestors.forEachIndexed { idx, anc ->
            addSeparator()
            val isCurrent = idx == ancestors.lastIndex
            if (isCurrent) {
                addCrumb(anc.name, true, null)
            } else {
                addCrumb(anc.name, false) {
                    collapseSpeedDial(animate = false)
                    selectedVaultChapterId = anc.id
                    currentVaultFilter = DoubtFilter.ALL
                    selectedVaultTagFilter = null
                    binding.chipGroupVaultFilter.check(R.id.chipVaultAll)
                    if (currentTab == MainTab.VAULT && !isSelectionMode) resetFabVisibility(extend = true)
                    refreshVaultView()
                }
            }
        }
        binding.scrollVaultBreadcrumb.post {
            binding.scrollVaultBreadcrumb.fullScroll(View.FOCUS_RIGHT)
        }
    }

    private fun renderVaultInlineTagChips(
        folderItems: List<DoubtItem>,
        activeTag: String?,
        subjectTint: AppThemeManager.SubjectTint? = null
    ) {
        val countsByKey = linkedMapOf<String, Pair<String, Int>>()
        for (item in folderItems) {
            for (tag in item.tags) {
                val clean = DoubtItem.normalizeTag(tag)
                if (clean.isEmpty()) continue
                val key = clean.lowercase()
                val existing = countsByKey[key]
                countsByKey[key] = if (existing == null) {
                    clean to 1
                } else {
                    existing.first to (existing.second + 1)
                }
            }
        }
        val group = binding.chipGroupVaultTags
        group.removeAllViews()
        if (countsByKey.isEmpty()) {
            binding.scrollVaultTagChips.visibility = View.GONE
            return
        }
        binding.scrollVaultTagChips.visibility = View.VISIBLE
        val sortedTags = countsByKey.values.sortedWith(
            compareByDescending<Pair<String, Int>> { it.second }.thenBy { it.first.lowercase() }
        )
        val checkedBg = if (subjectTint != null) {
            ColorUtils.blendARGB(activePalette.card, subjectTint.color, if (activePalette.isDark) 0.28f else 0.16f)
        } else {
            activePalette.primaryContainer
        }
        val checkedText = subjectTint?.onContainer ?: activePalette.onPrimaryContainer
        val tagBgList = AppThemeManager.chipBgStateList(checkedBg, activePalette.chipBg)
        val tagTextList = AppThemeManager.chipTextStateList(checkedText, activePalette.textSecondary)
        for ((tagName, count) in sortedTags) {
            val isSelected = !activeTag.isNullOrBlank() && activeTag.equals(tagName, ignoreCase = true)
            val chip = Chip(this).apply {
                text = "$tagName $count"
                textSize = 11.5f
                isCheckable = true
                isChecked = isSelected
                chipBackgroundColor = tagBgList
                chipStrokeWidth = 0f
                setTextColor(tagTextList)
                checkedIconTint = ColorStateList.valueOf(checkedText)
                setOnClickListener {
                    MotionTokens.popView(this, 0.91f)
                    selectedVaultTagFilter = if (isSelected) null else tagName
                    pendingVaultFilterCascade = true
                    refreshVaultView()
                }
            }
            group.addView(chip)
        }
    }

    private fun updateBubbleStatusUi(forceRunning: Boolean? = null) {
        val running = forceRunning ?: OverlayService.isRunning
        val hasProjection = OverlayService.hasActiveProjection
        binding.switchBubble.isChecked = running
        binding.tvBubbleStatus.text = when {
            running && hasProjection -> "Active • Capture ready"
            running -> "Active • Notes only"
            else -> getString(R.string.bubble_status_inactive)
        }
        val dotColor = when {
            running && hasProjection -> activePalette.success
            running -> activePalette.dialOrange
            else -> activePalette.textTertiary
        }
        binding.vBubbleStatusDot.backgroundTintList = ColorStateList.valueOf(dotColor)
        binding.btnEnableCapture.visibility = if (running && !hasProjection) View.VISIBLE else View.GONE

        val previous = lastBubbleRunningState
        lastBubbleRunningState = running
        binding.tvBubbleStatus.visibility = if (running) View.VISIBLE else View.GONE
        animateBubbleExpandable(expand = running, immediate = previous == null || previous == running)
    }

    private fun animateBubbleExpandable(expand: Boolean, immediate: Boolean) {
        val area = binding.layoutBubbleExpandableArea
        bubbleCollapseAnim?.cancel()
        bubbleCollapseAnim = null
        val lp = area.layoutParams ?: return
        if (immediate || MotionTokens.isReducedMotion(this)) {
            area.visibility = if (expand) View.VISIBLE else View.GONE
            area.alpha = if (expand) 1f else 0f
            lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
            area.layoutParams = lp
            return
        }

        val widthSpec = View.MeasureSpec.makeMeasureSpec(
            (binding.cardBubbleControl.width).takeIf { it > 0 } ?: (resources.displayMetrics.widthPixels - (32f * resources.displayMetrics.density).toInt()),
            View.MeasureSpec.EXACTLY
        )
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        area.measure(widthSpec, heightSpec)
        val measuredH = area.measuredHeight.coerceAtLeast(1)
        if (expand) bubbleExpandedTargetHeight = measuredH

        val startH = if (area.visibility == View.VISIBLE) area.height.takeIf { it > 0 } ?: (if (expand) 0 else measuredH) else 0
        val endH = if (expand) measuredH else 0
        lp.height = startH
        area.layoutParams = lp
        if (expand) {
            area.visibility = View.VISIBLE
            area.alpha = 0f
            MotionTokens.springFade(area, 1f)
        } else {
            MotionTokens.springFade(area, 0f)
        }

        val heightProp = object : FloatPropertyCompat<View>("bubbleAreaHeight") {
            override fun getValue(view: View): Float = view.layoutParams.height.coerceAtLeast(0).toFloat()
            override fun setValue(view: View, value: Float) {
                val p = view.layoutParams ?: return
                p.height = value.toInt().coerceAtLeast(0)
                view.layoutParams = p
            }
        }
        bubbleCollapseAnim = MotionTokens.createFloatAnimation(
            target = area,
            property = heightProp,
            finalValue = endH.toFloat(),
            stiffness = if (expand) MotionTokens.SPATIAL_STIFFNESS else MotionTokens.SNAPPY_STIFFNESS,
            dampingRatio = if (expand) 0.72f else MotionTokens.SNAPPY_DAMPING
        ).apply {
            addEndListener { _, canceled, _, _ ->
                if (!canceled && lastBubbleRunningState == expand) {
                    val finalLp = area.layoutParams
                    if (finalLp != null) {
                        finalLp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                        area.layoutParams = finalLp
                    }
                    if (!expand) {
                        area.visibility = View.GONE
                    } else {
                        area.alpha = 1f
                    }
                }
            }
            start()
        }
    }

    private fun updateActiveSessionUi() {
        val active = sessionPrefs.getActiveSession()
        if (active != null) {
            binding.tvMainActiveSession.text = sessionPrefs.formatStripSummary(active)
            binding.btnMainResetSession.visibility = View.VISIBLE
            binding.vExamPaceTrack.visibility = View.VISIBLE
            binding.tvSessionTimeLeft.visibility = View.VISIBLE

            val now = System.currentTimeMillis()
            val totalMs = (active.endMillis - active.startMillis).coerceAtLeast(1L)
            val elapsedMs = (now - active.startMillis).coerceIn(0L, totalMs)
            val remainingMs = (active.endMillis - now).coerceAtLeast(0L)
            val fraction = (elapsedMs.toFloat() / totalMs.toFloat()).coerceIn(0f, 1f)
            val remainingMins = ((remainingMs + 59_999L) / 60_000L).toInt()
            val remainingLabel = when {
                remainingMins >= 60 -> "${remainingMins / 60}h ${remainingMins % 60}m"
                remainingMins > 0 -> "${remainingMins}m left"
                else -> "Ending"
            }

            val paceColor = when {
                fraction >= 0.90f || remainingMins <= 15 -> activePalette.danger
                fraction >= 0.75f -> activePalette.dialOrange
                else -> activePalette.primary
            }
            binding.vExamPaceFill.setBackgroundColor(paceColor)
            binding.tvSessionTimeLeft.setTextColor(paceColor)
            binding.tvSessionTimeLeft.setValue(
                newText = remainingLabel,
                numericHint = remainingMins,
                previousNumericHint = if (lastExamMinutesDisplay >= 0) lastExamMinutesDisplay else null,
                animate = true
            )
            lastExamMinutesDisplay = remainingMins

            binding.vExamPaceTrack.post {
                if (sessionPrefs.getActiveSession() == null) return@post
                val trackW = binding.vExamPaceTrack.width
                if (trackW > 0) {
                    val lp = binding.vExamPaceFill.layoutParams
                    lp.width = (trackW * fraction).toInt().coerceAtLeast((4f * resources.displayMetrics.density).toInt())
                    binding.vExamPaceFill.layoutParams = lp
                }
            }

            val isUrgent = fraction >= 0.90f || remainingMins <= 15
            if (isUrgent && !MotionTokens.isReducedMotion(this)) {
                if (pacePulseAnimator?.isRunning != true) {
                    pacePulseAnimator = ObjectAnimator.ofFloat(binding.vExamPaceFill, View.ALPHA, 1f, 0.42f, 1f).apply {
                        duration = 1400L
                        repeatCount = ObjectAnimator.INFINITE
                        start()
                    }
                }
            } else {
                pacePulseAnimator?.cancel()
                pacePulseAnimator = null
                binding.vExamPaceFill.alpha = 1f
            }
        } else {
            pacePulseAnimator?.cancel()
            pacePulseAnimator = null
            binding.vExamPaceFill.alpha = 1f
            binding.tvMainActiveSession.text = getString(R.string.no_time_set)
            binding.btnMainResetSession.visibility = View.GONE
            binding.vExamPaceTrack.visibility = View.GONE
            binding.tvSessionTimeLeft.visibility = View.GONE
            lastExamMinutesDisplay = -1
        }
    }

    private fun showSessionMoreMenu(anchor: View, session: SessionGroup) {
        val fullItems = repository.getDoubtsBySession(session.dateIso, session.sessionId)
            .ifEmpty { session.doubts }
        val allSolved = fullItems.isNotEmpty() && fullItems.all { it.isEffectivelySolved }

        val popup = PopupMenu(anchor.context, anchor, Gravity.END)
        popup.menu.add(0, SESS_MENU_RENAME, 0, "Rename Session")
        popup.menu.add(0, SESS_MENU_ADD_NOTE, 1, "Add Note")
        popup.menu.add(0, SESS_MENU_ADD_IMAGE, 2, "Add Image / Screenshot")
        popup.menu.add(0, SESS_MENU_MOVE_ALL, 3, "Move All to Session")
        popup.menu.add(0, SESS_MENU_VAULT_ALL, 4, "Save All to Vault")
        popup.menu.add(0, SESS_MENU_COPY_ALL, 5, "Copy Session to Folder…")
        popup.menu.add(0, SESS_MENU_TAG_ALL, 6, "Tag / Category All")
        popup.menu.add(
            0,
            SESS_MENU_SOLVED_ALL,
            7,
            if (allSolved) "Mark All Unsolved" else "Mark All Solved"
        )
        popup.menu.add(0, SESS_MENU_SELECT, 8, "Select Items")
        popup.menu.add(0, SESS_MENU_CLEAR, 9, "Clear Session")
        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                SESS_MENU_RENAME -> showRenameSessionDialog(session)
                SESS_MENU_ADD_NOTE -> DoubtEditorDialogs.showAddNoteToSessionDialog(this, repository, session)
                SESS_MENU_ADD_IMAGE -> launchImagePickerForSession(session)
                SESS_MENU_MOVE_ALL -> {
                    if (fullItems.isEmpty()) {
                        Toast.makeText(this, "No items in this session", Toast.LENGTH_SHORT).show()
                    } else {
                        showMoveItemsDialog(
                            items = fullItems,
                            sourceSessionKey = session.sectionKey,
                            sourceDateIso = session.dateIso,
                            sourceSessionId = session.sessionId
                        )
                    }
                }
                SESS_MENU_VAULT_ALL -> {
                    if (fullItems.isEmpty()) {
                        Toast.makeText(this, "No items in this session", Toast.LENGTH_SHORT).show()
                    } else {
                        openSaveToVaultWithUndo(
                            items = fullItems,
                            pickerTitle = session.title
                        )
                    }
                }
                SESS_MENU_COPY_ALL -> {
                    if (fullItems.isEmpty()) {
                        Toast.makeText(this, "No items in this session", Toast.LENGTH_SHORT).show()
                    } else {
                        VaultDialogs.showCopyToFolderPickerForItems(
                            context = this,
                            vaultRepo = vaultRepo,
                            doubtRepo = repository,
                            items = fullItems,
                            pickerTitle = session.title
                        )
                    }
                }
                SESS_MENU_TAG_ALL -> {
                    if (fullItems.isEmpty()) {
                        Toast.makeText(this, "No items in this session", Toast.LENGTH_SHORT).show()
                    } else {
                        DoubtEditorDialogs.showBulkTagDialog(this, repository, fullItems, session.title, ::showUndoPill)
                    }
                }
                SESS_MENU_SOLVED_ALL -> {
                    if (fullItems.isNotEmpty()) {
                        val nextSolved = !allSolved
                        val updated = repository.bulkSetSolved(fullItems.map { it.id }.toSet(), nextSolved)
                        if (updated == 0 && (repository.isReadOnly || repository.lastWriteError != null)) {
                            Toast.makeText(
                                this,
                                repository.lastWriteError ?: repository.lastLoadError ?: "Could not update solved state",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            val label = if (nextSolved) "solved" else "unsolved"
                            Toast.makeText(this, "Marked $updated item(s) as $label", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                SESS_MENU_SELECT -> {
                    enterSelectionMode(initialIds = emptySet(), scopeSessionKey = session.sectionKey)
                }
                SESS_MENU_CLEAR -> DoubtShareHelper.confirmClearSession(this, repository, session)
            }
            true
        }
        popup.show()
    }

    private fun showRenameSessionDialog(session: SessionGroup) {
        if (isFinishing || isDestroyed) return
        val dialogBinding = DialogRenameSessionBinding.inflate(layoutInflater)
        val initialLabel = when {
            session.isGeneral -> ""
            session.rawLabel.isNotBlank() -> session.rawLabel
            else -> ""
        }
        dialogBinding.etRenameSession.setText(initialLabel)
        dialogBinding.etRenameSession.setSelection(initialLabel.length)

        val startMs = session.startMillis
        val endMs = session.endMillis
        if (!session.isGeneral && !session.isQuickFallback && !session.isCustom &&
            startMs != null && endMs != null && startMs > 0L && endMs > 0L
        ) {
            dialogBinding.tvRenameSessionWindow.visibility = View.VISIBLE
            dialogBinding.tvRenameSessionWindow.text =
                "Time window preserved: ${SessionPrefs.formatTimeRange(startMs, endMs)}"
        } else if (session.isGeneral) {
            dialogBinding.tvRenameSessionWindow.visibility = View.VISIBLE
            dialogBinding.tvRenameSessionWindow.text =
                "Promotes these items to a named section (won't revert to General)."
        } else {
            dialogBinding.tvRenameSessionWindow.visibility = View.GONE
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Rename Session")
            .setView(dialogBinding.root)
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .create()

        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
        dialog.setOnShowListener {
            AppThemeManager.styleAlertDialog(dialog, activePalette)
            dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val newName = dialogBinding.etRenameSession.text?.toString().orEmpty()
                val clean = SessionPrefs.sanitizeRenameLabel(newName)
                if (clean.isEmpty()) {
                    dialogBinding.tilRenameSession.error = "Enter a session name"
                    Toast.makeText(this, "Enter a session name", Toast.LENGTH_SHORT).show()
                    dialogBinding.etRenameSession.requestFocus()
                    return@setOnClickListener
                }
                dialogBinding.tilRenameSession.error = null
                val updated = repository.renameSession(session.dateIso, session.sessionId, clean)
                if (updated > 0) {
                    Toast.makeText(this, "Renamed to \"$clean\"", Toast.LENGTH_SHORT).show()
                }
                dialog.dismiss()
            }
            dialogBinding.etRenameSession.requestFocus()
            dialogBinding.etRenameSession.post {
                if (!isFinishing && !isDestroyed && dialog.isShowing) {
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.showSoftInput(dialogBinding.etRenameSession, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
        dialog.show()
    }

    private fun launchImagePickerForSession(session: SessionGroup) {
        pendingImageTarget = PendingImageTarget.SessionTarget(
            dateIso = session.dateIso,
            sessionId = session.sessionId,
            sessionLabel = session.rawLabel,
            startMillis = session.startMillis,
            endMillis = session.endMillis
        )
        launchImagePicker()
    }

    private fun launchImagePickerForVaultFolder(
        subjectId: String,
        chapterId: String?,
        subjectName: String
    ) {
        pendingImageTarget = PendingImageTarget.VaultTarget(
            subjectId = subjectId,
            chapterId = chapterId,
            subjectName = subjectName
        )
        launchImagePicker()
    }

    private fun launchImagePicker() {
        try {
            pickMediaLauncher.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        } catch (_: Exception) {
            try {
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    type = "image/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    addCategory(Intent.CATEGORY_OPENABLE)
                }
                legacyPickImageLauncher.launch(Intent.createChooser(intent, "Pick image(s)"))
            } catch (_: Exception) {
                pendingImageTarget = null
                Toast.makeText(this, "No image picker available on this device", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handlePickedImageUris(uris: List<Uri>, target: PendingImageTarget) {
        if (uris.isEmpty()) return
        if (uris.size == 1) {
            importSingleImageFromUri(uris.first(), target)
            return
        }
        // Multiple images: show tags + destination confirmation only (no doubt text / note field).
        val initialVaultSub = if (target is PendingImageTarget.VaultTarget) {
            vaultRepo.getSubjectById(target.subjectId)
        } else {
            null
        }
        val initialVaultCh = if (target is PendingImageTarget.VaultTarget) {
            vaultRepo.getChapterById(target.chapterId)
        } else {
            null
        }
        val destLabel = when (target) {
            is PendingImageTarget.VaultTarget ->
                vaultRepo.formatBreadcrumbPath(target.subjectId, target.chapterId)
                    .ifBlank { target.subjectName }
            is PendingImageTarget.SessionTarget ->
                target.sessionLabel.ifBlank { "Quick Captures" }
        }
        VaultDialogs.showMultiImageImportDialog(
            context = this,
            vaultRepo = vaultRepo,
            doubtRepo = repository,
            imageCount = uris.size,
            initialDestinationLabel = destLabel,
            allowChangeVaultFolder = target is PendingImageTarget.VaultTarget && initialVaultSub != null,
            initialVaultSubject = initialVaultSub,
            initialVaultChapter = initialVaultCh
        ) { selectedTags, chosenSub, chosenCh ->
            val finalTarget = if (target is PendingImageTarget.VaultTarget && chosenSub != null) {
                PendingImageTarget.VaultTarget(
                    subjectId = chosenSub.id,
                    chapterId = chosenCh?.id,
                    subjectName = chosenSub.name
                )
            } else {
                target
            }
            importMultipleImagesFromUris(uris, finalTarget, selectedTags)
        }
    }

    private fun importSingleImageFromUri(uri: Uri, target: PendingImageTarget) {
        if (imageImportExecutor.isShutdown) return
        Toast.makeText(this, "Importing image…", Toast.LENGTH_SHORT).show()
        try {
            imageImportExecutor.execute {
                var importError: String? = null
                val savedPath = copyAndCompressImage(uri) { reason -> importError = reason }
                if (savedPath == null) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            val msg = if (!importError.isNullOrBlank()) {
                                "Could not import selected image (${importError!!.take(80)})"
                            } else {
                                "Could not import selected image"
                            }
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                    return@execute
                }
                val added = when (target) {
                    is PendingImageTarget.SessionTarget -> repository.addItemToSpecificSession(
                        rawTitle = "",
                        content = "",
                        subject = "",
                        category = DoubtItem.CATEGORY_DOUBT,
                        tags = emptyList(),
                        imagePath = savedPath,
                        targetDateIso = target.dateIso,
                        targetSessionId = target.sessionId,
                        targetSessionLabel = target.sessionLabel,
                        targetStartMillis = target.startMillis,
                        targetEndMillis = target.endMillis
                    )
                    is PendingImageTarget.VaultTarget -> repository.addVaultImage(
                        rawTitle = "",
                        content = "",
                        imagePath = savedPath,
                        subjectId = target.subjectId,
                        chapterId = target.chapterId,
                        subjectName = target.subjectName,
                        category = DoubtItem.CATEGORY_DOUBT,
                        tags = emptyList()
                    )
                }
                if (!added.persisted) {
                    runCatching { File(savedPath).delete() }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(
                                this,
                                repository.lastWriteError ?: "Could not save imported image — storage read-only",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                    return@execute
                }
                OcrHelper.scanItemAsync(this, added.item.id, savedPath)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val dest = if (target is PendingImageTarget.VaultTarget) {
                            vaultRepo.formatBreadcrumbPath(target.subjectId, target.chapterId)
                                .ifBlank { "Vault folder" }
                        } else {
                            "session"
                        }
                        Toast.makeText(this, "Added image to $dest", Toast.LENGTH_SHORT).show()
                        DoubtEditorDialogs.showEditDialog(this, repository, dialogThumbExecutor, added.item, focusDoubtNote = false) {
                            DoubtShareHelper.shareDoubt(this, it)
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun importMultipleImagesFromUris(
        uris: List<Uri>,
        target: PendingImageTarget,
        tags: List<String>
    ) {
        if (imageImportExecutor.isShutdown || uris.isEmpty()) return
        Toast.makeText(this, "Importing ${uris.size} images…", Toast.LENGTH_SHORT).show()
        try {
            imageImportExecutor.execute {
                val destDir = repository.capturesDir()
                val savedPaths = mutableListOf<String>()
                var failedCount = 0
                val failureReasons = linkedSetOf<String>()

                uris.forEachIndexed { idx, uri ->
                    var errorReason: String? = null
                    val tempFile = copyAndCompressImageToTemp(uri, destDir) { reason ->
                        errorReason = reason
                    }
                    if (tempFile == null) {
                        val reason = errorReason ?: "Could not decode image"
                        Log.w(TAG, "Batch import failed for [$idx] $uri: $reason")
                        failureReasons.add(reason)
                        failedCount++
                        return@forEachIndexed
                    }
                    val size = tempFile.length()
                    if (size <= 0L) {
                        tempFile.delete()
                        val reason = "Encoded image was empty"
                        Log.w(TAG, "Batch import failed for [$idx] $uri: $reason")
                        failureReasons.add(reason)
                        failedCount++
                        return@forEachIndexed
                    }
                    val finalFile = File(
                        destDir,
                        "import_${System.currentTimeMillis()}_${idx}_${UUID.randomUUID().toString().take(8)}.jpg"
                    )
                    val renamed = tempFile.renameTo(finalFile) || run {
                        try {
                            tempFile.copyTo(finalFile, overwrite = true)
                            tempFile.delete()
                            true
                        } catch (e: Exception) {
                            runCatching { if (finalFile.exists()) finalFile.delete() }
                            tempFile.delete()
                            val reason = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                            Log.w(TAG, "Batch import save failed for [$idx] $uri: $reason", e)
                            failureReasons.add(reason)
                            false
                        }
                    }
                    if (!renamed || !finalFile.exists() || finalFile.length() <= 0L) {
                        if (renamed) {
                            val reason = "Saved file missing or empty"
                            Log.w(TAG, "Batch import failed for [$idx] $uri: $reason")
                            failureReasons.add(reason)
                        }
                        failedCount++
                        return@forEachIndexed
                    }
                    savedPaths.add(finalFile.absolutePath)
                }

                var persistedBatchCount = 0
                if (savedPaths.isNotEmpty()) {
                    val addedResults = when (target) {
                        is PendingImageTarget.SessionTarget -> repository.addSessionImagesBatch(
                            imagePaths = savedPaths,
                            category = DoubtItem.CATEGORY_DOUBT,
                            tags = tags,
                            targetDateIso = target.dateIso,
                            targetSessionId = target.sessionId,
                            targetSessionLabel = target.sessionLabel,
                            targetStartMillis = target.startMillis,
                            targetEndMillis = target.endMillis
                        )
                        is PendingImageTarget.VaultTarget -> repository.addVaultImagesBatch(
                            imagePaths = savedPaths,
                            subjectId = target.subjectId,
                            chapterId = target.chapterId,
                            subjectName = target.subjectName,
                            category = DoubtItem.CATEGORY_DOUBT,
                            tags = tags
                        )
                    }
                    persistedBatchCount = addedResults.size
                    if (addedResults.isEmpty()) {
                        for (path in savedPaths) {
                            runCatching { File(path).delete() }
                        }
                    } else {
                        OcrHelper.scanItemsAsync(
                            this,
                            addedResults.mapNotNull { res -> res.item.imagePath?.let { res.item.id to it } }
                        )
                    }
                }

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val destName = when (target) {
                        is PendingImageTarget.VaultTarget -> {
                            vaultRepo.getChapterById(target.chapterId)?.name
                                ?: vaultRepo.getSubjectById(target.subjectId)?.name
                                ?: "folder"
                        }
                        is PendingImageTarget.SessionTarget ->
                            target.sessionLabel.ifBlank { "session" }
                    }
                    val summary = buildString {
                        if (savedPaths.isNotEmpty() && persistedBatchCount == 0) {
                            append(repository.lastWriteError ?: "Could not save imported images — storage read-only")
                        } else if (persistedBatchCount > 0) {
                            val word = if (persistedBatchCount == 1) "image" else "images"
                            append("Imported $persistedBatchCount $word to $destName")
                            if (tags.isNotEmpty()) {
                                append(" • ${tags.joinToString(", ")}")
                            }
                        } else {
                            append("No new images imported")
                        }
                        if (failedCount > 0) {
                            append(" • $failedCount failed")
                            val firstReason = failureReasons.firstOrNull()?.take(80)
                            if (!firstReason.isNullOrBlank()) {
                                append(" ($firstReason)")
                            }
                        }
                    }
                    Toast.makeText(this, summary, Toast.LENGTH_LONG).show()
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun copyAndCompressImage(
        uri: Uri,
        onError: ((String) -> Unit)? = null
    ): String? {
        val destDir = repository.capturesDir()
        val tmpFile = copyAndCompressImageToTemp(uri, destDir, onError) ?: return null
        val finalFile = File(
            destDir,
            "import_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.jpg"
        )
        return try {
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }
            if (finalFile.exists() && finalFile.length() > 0L) {
                finalFile.absolutePath
            } else {
                onError?.invoke("Saved file missing or empty")
                null
            }
        } catch (e: Exception) {
            if (tmpFile.exists()) tmpFile.delete()
            onError?.invoke(e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName)
            null
        }
    }

    private fun copyAndCompressImageToTemp(
        uri: Uri,
        destDir: File,
        onError: ((String) -> Unit)? = null
    ): File? {
        val tmpFile = File(destDir, "tmp_import_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.jpg.tmp")
        var rawRef: Bitmap? = null
        var preparedRef: Bitmap? = null
        return try {
            val decoded = decodeGalleryBitmapWithImageDecoder(uri)
                ?: decodeGalleryBitmapWithFactory(uri)
                ?: run {
                    onError?.invoke("Could not decode image")
                    return null
                }
            rawRef = decoded
            if (decoded.width <= 0 || decoded.height <= 0) {
                onError?.invoke("Invalid image dimensions")
                return null
            }

            val ready = prepareBitmapForJpeg(decoded)
            rawRef = null // ownership transferred or recycled inside prepareBitmapForJpeg
            preparedRef = ready
            FileOutputStream(tmpFile).use { out ->
                if (!ready.compress(Bitmap.CompressFormat.JPEG, IMPORT_JPEG_QUALITY, out)) {
                    onError?.invoke("JPEG encode failed")
                    tmpFile.delete()
                    return null
                }
                out.flush()
            }
            val checkBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tmpFile.absolutePath, checkBounds)
            if (!tmpFile.exists() || tmpFile.length() <= 0L || checkBounds.outWidth <= 0 || checkBounds.outHeight <= 0) {
                onError?.invoke("Encoded image invalid or empty")
                tmpFile.delete()
                return null
            }
            tmpFile
        } catch (t: Throwable) {
            val reason = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            onError?.invoke(reason)
            Log.w(TAG, "Failed to import gallery image: $uri ($reason)", t)
            if (tmpFile.exists()) tmpFile.delete()
            null
        } finally {
            preparedRef?.let { if (!it.isRecycled) it.recycle() }
            rawRef?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun decodeGalleryBitmapWithImageDecoder(uri: Uri): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try {
            val source = ImageDecoder.createSource(contentResolver, uri)
            val decoded = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                val srcW = info.size.width
                val srcH = info.size.height
                val maxSide = maxOf(srcW, srcH)
                if (maxSide > MAX_IMPORT_DIM_PX && srcW > 0 && srcH > 0) {
                    val scale = MAX_IMPORT_DIM_PX.toFloat() / maxSide.toFloat()
                    val dstW = (srcW * scale).toInt().coerceAtLeast(1)
                    val dstH = (srcH * scale).toInt().coerceAtLeast(1)
                    decoder.setTargetSize(dstW, dstH)
                }
            }
            if (isAllZeroTransparent(decoded)) {
                Log.w(TAG, "ImageDecoder returned empty transparent bitmap, falling back to BitmapFactory for $uri")
                if (!decoded.isRecycled) decoded.recycle()
                null
            } else {
                decoded
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ImageDecoder failed, falling back to BitmapFactory for $uri", t)
            null
        }
    }

    private fun decodeGalleryBitmapWithFactory(uri: Uri): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
        } ?: return null
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > MAX_IMPORT_DIM_PX) {
            sample *= 2
        }

        val exifOrientation = try {
            contentResolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        var bitmap: Bitmap? = null
        for (attempt in 0..2) {
            try {
                val opts = BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                bitmap = contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, opts)
                }
                if (bitmap != null) break
            } catch (_: OutOfMemoryError) {
                sample *= 2
            }
        }
        val rawDecoded = bitmap ?: return null
        return applyExifOrientation(rawDecoded, exifOrientation)
    }

    private fun isAllZeroTransparent(bitmap: Bitmap): Boolean {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return true
        val w = bitmap.width
        val h = bitmap.height
        val sampleRows = minOf(16, h)
        val rowPixels = IntArray(w)
        for (i in 0 until sampleRows) {
            val y = if (sampleRows == 1) 0 else ((h - 1) * i) / (sampleRows - 1)
            bitmap.getPixels(rowPixels, 0, w, 0, y, w, 1)
            for (px in rowPixels) {
                if (px != 0) return false
            }
        }
        return true
    }

    /**
     * Ensures the bitmap is a software ARGB_8888 bitmap with any alpha flattened onto white
     * so JPEG encoding never turns transparent PNGs or wide-gamut/hardware bitmaps black.
     */
    private fun prepareBitmapForJpeg(source: Bitmap): Bitmap {
        val isHardware = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            source.config == Bitmap.Config.HARDWARE
        val software = if (!isHardware && source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            val copied = source.copy(Bitmap.Config.ARGB_8888, false)
            if (copied != null) {
                if (copied !== source && !source.isRecycled) source.recycle()
                copied
            } else {
                val canvasCopy = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
                Canvas(canvasCopy).drawBitmap(source, 0f, 0f, null)
                if (!source.isRecycled) source.recycle()
                canvasCopy
            }
        }
        if (!software.hasAlpha()) return software
        val opaque = Bitmap.createBitmap(software.width, software.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(opaque)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(software, 0f, 0f, null)
        if (!software.isRecycled) software.recycle()
        return opaque
    }

    private fun applyExifOrientation(source: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return source
        }
        return try {
            val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
            if (rotated !== source && !source.isRecycled) {
                source.recycle()
            }
            rotated
        } catch (_: OutOfMemoryError) {
            source
        } catch (_: Exception) {
            source
        }
    }

    private fun enterSelectionMode(initialIds: Set<String>, scopeSessionKey: String?) {
        collapseSpeedDial(animate = false)
        isSelectionMode = true
        selectionScopeSessionKey = scopeSessionKey
        selectedIds.clear()
        selectedIds.addAll(initialIds)
        syncSelectionToAdapters()
        updateSelectionBarUi(animate = true)
    }

    private fun exitSelectionMode(animate: Boolean) {
        if (!isSelectionMode && selectedIds.isEmpty()) return
        isSelectionMode = false
        selectionScopeSessionKey = null
        selectedIds.clear()
        syncSelectionToAdapters()
        updateSelectionBarUi(animate = animate)
    }

    private fun toggleItemSelection(id: String) {
        if (!selectedIds.add(id)) {
            selectedIds.remove(id)
        } else if (selectionScopeSessionKey != null && currentTab == MainTab.RECENT) {
            // Automatically widen scope from single-session to global when an item from another session is picked.
            val itemSectionKey = recentAdapter.currentList
                .filterIsInstance<DoubtAdapter.Row.DoubtRow>()
                .firstOrNull { it.doubt.id == id }
                ?.sectionKey
            if (itemSectionKey != null && itemSectionKey != selectionScopeSessionKey) {
                selectionScopeSessionKey = null
            }
        }
        syncSelectionToAdapters()
        updateSelectionBarUi(animate = false)
    }

    private fun selectAllInScope() {
        val idsInScope: List<String> = when {
            currentTab == MainTab.VAULT && selectedVaultSubjectId != null -> {
                val subId = selectedVaultSubjectId ?: return
                val extraPred: ((DoubtItem) -> Boolean)? =
                    if (searchQuery.isNotBlank() || !selectedVaultTagFilter.isNullOrBlank()) {
                        { item -> matchesSearch(item, searchQuery) && matchesTagFilter(item, selectedVaultTagFilter) }
                    } else null
                repository.getDoubtsForVaultFolder(
                    subjectId = subId,
                    chapterId = selectedVaultChapterId,
                    filter = currentVaultFilter,
                    extraPredicate = extraPred,
                    sortOrder = sessionPrefs.chapterSortOrder
                ).map { it.id }
            }
            selectionScopeSessionKey != null -> {
                val extraPred: ((DoubtItem) -> Boolean)? =
                    if (searchQuery.isNotBlank() || !selectedTagFilter.isNullOrBlank()) {
                        { item -> matchesSearch(item, searchQuery) && matchesTagFilter(item, selectedTagFilter) }
                    } else null
                val groups = repository.getDayGroups(
                    filter = currentFilter,
                    extraPredicate = extraPred
                )
                groups.flatMap { it.sessions }
                    .firstOrNull { it.sectionKey == selectionScopeSessionKey }
                    ?.doubts
                    ?.map { it.id }
                    .orEmpty()
            }
            else -> {
                val extraPred: ((DoubtItem) -> Boolean)? =
                    if (searchQuery.isNotBlank() || !selectedTagFilter.isNullOrBlank()) {
                        { item -> matchesSearch(item, searchQuery) && matchesTagFilter(item, selectedTagFilter) }
                    } else null
                repository.getDayGroups(
                    filter = currentFilter,
                    extraPredicate = extraPred
                ).flatMap { day -> day.sessions.flatMap { s -> s.doubts.map { it.id } } }
            }
        }
        if (idsInScope.isEmpty()) return
        if (idsInScope.all { selectedIds.contains(it) }) {
            selectedIds.removeAll(idsInScope.toSet())
        } else {
            selectedIds.addAll(idsInScope)
        }
        syncSelectionToAdapters()
        updateSelectionBarUi(animate = false)
    }

    private fun getSelectedItems(): List<DoubtItem> {
        if (selectedIds.isEmpty()) return emptyList()
        return repository.getAllDoubts().filter { selectedIds.contains(it.id) }
    }

    private fun syncSelectionToAdapters() {
        recentAdapter.setSelectionState(isSelectionMode, selectedIds)
        vaultItemsAdapter.setSelectionState(isSelectionMode, selectedIds)
    }

    private fun updateSelectionBarUi(animate: Boolean) {
        val bar = binding.layoutSelectionBar
        val count = selectedIds.size
        val countText = if (count == 1) "1 selected" else "$count selected"
        binding.tvSelectionCount.setValue(
            newText = countText,
            numericHint = count,
            previousNumericHint = lastSelectionCountDisplay,
            animate = animate || lastSelectionCountDisplay != count
        )
        lastSelectionCountDisplay = count

        val inVaultFolder = currentTab == MainTab.VAULT && selectedVaultSubjectId != null
        binding.btnBulkUnvault.visibility = if (inVaultFolder) View.VISIBLE else View.GONE

        val scopedLabel = when {
            inVaultFolder -> "All in Folder"
            selectionScopeSessionKey != null -> "All in Session"
            else -> "Select All"
        }
        binding.btnSelectionAll.text = scopedLabel

        val hasItems = count > 0
        binding.btnBulkMove.isEnabled = hasItems
        binding.btnBulkVault.isEnabled = hasItems
        binding.btnBulkUnvault.isEnabled = hasItems
        binding.btnBulkTag.isEnabled = hasItems
        binding.btnBulkSolved.isEnabled = hasItems
        binding.btnBulkShare.isEnabled = hasItems
        binding.btnBulkDelete.isEnabled = hasItems
        val alpha = if (hasItems) 1f else 0.4f
        binding.btnBulkMove.alpha = alpha
        binding.btnBulkVault.alpha = alpha
        binding.btnBulkUnvault.alpha = alpha
        binding.btnBulkTag.alpha = alpha
        binding.btnBulkSolved.alpha = alpha
        binding.btnBulkShare.alpha = alpha
        binding.btnBulkDelete.alpha = alpha

        binding.fabVaultAdd.visibility = if (isSelectionMode) View.GONE else View.VISIBLE
        binding.layoutMonoBottomDock.visibility = if (isSelectionMode) View.GONE else View.VISIBLE
        if (!isSelectionMode) {
            resetFabVisibility(extend = false)
        }
        binding.railRecentJump.refreshAvailability(!isSelectionMode)
        binding.railVaultJump.refreshAvailability(!isSelectionMode)

        val density = resources.displayMetrics.density
        if (isSelectionMode) {
            val wasGone = bar.visibility != View.VISIBLE
            bar.visibility = View.VISIBLE
            bar.post {
                if (!isSelectionMode) return@post
                val extraBottom = (bar.height.takeIf { it > 0 } ?: (110 * density).toInt()) + (20 * density).toInt()
                binding.rvDoubts.setPadding(
                    binding.rvDoubts.paddingLeft,
                    binding.rvDoubts.paddingTop,
                    binding.rvDoubts.paddingRight,
                    extraBottom
                )
                binding.rvVault.setPadding(
                    binding.rvVault.paddingLeft,
                    binding.rvVault.paddingTop,
                    binding.rvVault.paddingRight,
                    extraBottom
                )
                repositionUndoPill()
            }
            if (animate && wasGone && !MotionTokens.isReducedMotion(this)) {
                bar.translationY = density * 96f
                bar.alpha = 0f
                MotionTokens.springTo(bar, DynamicAnimation.TRANSLATION_Y, 0f)
                MotionTokens.springFade(bar, 1f)
            } else {
                bar.translationY = 0f
                bar.alpha = 1f
            }
            repositionUndoPill()
        } else {
            binding.rvDoubts.setPadding(
                binding.rvDoubts.paddingLeft,
                binding.rvDoubts.paddingTop,
                binding.rvDoubts.paddingRight,
                (116f * density).toInt()
            )
            binding.rvVault.setPadding(
                binding.rvVault.paddingLeft,
                binding.rvVault.paddingTop,
                binding.rvVault.paddingRight,
                (116f * density).toInt()
            )
            if (animate && bar.visibility == View.VISIBLE && !MotionTokens.isReducedMotion(this)) {
                MotionTokens.springFade(bar, 0f)
                MotionTokens.springTo(
                    bar,
                    DynamicAnimation.TRANSLATION_Y,
                    density * 96f,
                    MotionTokens.SNAPPY_STIFFNESS,
                    MotionTokens.SNAPPY_DAMPING
                ) {
                    if (!isSelectionMode) bar.visibility = View.GONE
                }
            } else {
                bar.visibility = View.GONE
                bar.translationY = 0f
                bar.alpha = 1f
            }
            repositionUndoPill()
        }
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
        showMoveItemsDialog(
            items = listOf(item),
            sourceSessionKey = null,
            sourceDateIso = repository.getEffectiveDateIso(item),
            sourceSessionId = item.sessionId
        )
    }

    private fun showMoveItemsDialog(
        items: List<DoubtItem>,
        sourceSessionKey: String?,
        sourceDateIso: String?,
        sourceSessionId: String?,
        excludedSessionKeys: Set<String> = emptySet(),
        onMoved: (() -> Unit)? = null
    ) {
        if (items.isEmpty()) return
        val targets = mutableListOf<MoveTarget>()
        val seenKeys = mutableSetOf<String>()
        val active = sessionPrefs.getActiveSession()

        if (active != null && (sourceSessionId == null || sourceSessionId != active.id)) {
            val activeDateIso = Instant.ofEpochMilli(active.startMillis)
                .atZone(ZoneId.systemDefault())
                .toLocalDate()
                .toString()
            val activeLabel = active.label.trim()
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
                if (sourceSessionKey != null && session.sectionKey == sourceSessionKey) continue
                if (excludedSessionKeys.contains(session.sectionKey)) continue
                val sid = session.sessionId?.takeIf { it.isNotBlank() } ?: continue
                if (active != null && sid == active.id) continue
                val key = "$sid|${session.dateIso}"
                if (!seenKeys.add(key)) continue
                if (sourceSessionId != null && sid == sourceSessionId && session.dateIso == sourceDateIso) continue

                val displayLabel = "${session.title} • ${day.displayDate}"
                targets.add(
                    MoveTarget(
                        displayLabel = displayLabel,
                        dateIso = day.dateIso,
                        sessionId = sid,
                        sessionLabel = session.rawLabel,
                        startMillis = session.startMillis,
                        endMillis = session.endMillis
                    )
                )
            }
        }

        if (targets.isEmpty()) {
            if (items.any { !it.isVaulted }) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("No Other Sessions Yet")
                    .setMessage("There are no other sessions to move these items into. Would you like to save them to your Subject Vault instead?")
                    .setPositiveButton("Save All to Vault") { _, _ ->
                        openSaveToVaultWithUndo(
                            items = items,
                            pickerTitle = if (items.size == 1) "Move item" else "${items.size} items",
                            onFiled = { _, _ -> onMoved?.invoke() }
                        )
                    }
                    .setNegativeButton("Cancel", null)
                    .create().also { d ->
                        d.setOnShowListener { AppThemeManager.styleAlertDialog(d, activePalette) }
                        d.show()
                    }
            } else {
                Toast.makeText(this, "No other sessions to move into", Toast.LENGTH_SHORT).show()
            }
            return
        }

        val title = if (items.size == 1) "Move to Session" else "Move ${items.size} items to Session"
        val labels = targets.map { it.displayLabel }.toTypedArray()
        val moveDialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setItems(labels) { _, which ->
                val target = targets[which]
                val snapshots = if (sourceSessionKey != null) {
                    repository.getDoubtsBySession(sourceDateIso.orEmpty(), sourceSessionId)
                } else {
                    items
                }.map { d ->
                    DoubtRepository.SessionSnapshot(
                        id = d.id,
                        dateIso = repository.getEffectiveDateIso(d),
                        sessionId = d.sessionId,
                        sessionLabel = d.sessionLabel,
                        sessionStartMillis = d.sessionStartMillis,
                        sessionEndMillis = d.sessionEndMillis,
                        isDirectVaultNote = d.isDirectVaultNote
                    )
                }
                val movedCount = if (sourceSessionKey != null) {
                    repository.moveSessionToSession(
                        sourceDateIso = sourceDateIso.orEmpty(),
                        sourceSessionId = sourceSessionId,
                        targetSessionId = target.sessionId,
                        targetSessionLabel = target.sessionLabel,
                        targetStartMillis = target.startMillis,
                        targetEndMillis = target.endMillis,
                        targetDateIso = target.dateIso
                    )
                } else {
                    repository.moveItemsToSession(
                        ids = items.map { it.id }.toSet(),
                        targetSessionId = target.sessionId,
                        targetSessionLabel = target.sessionLabel,
                        targetStartMillis = target.startMillis,
                        targetEndMillis = target.endMillis,
                        targetDateIso = target.dateIso
                    )
                }
                if (movedCount > 0) {
                    val hasDirectVault = items.any { it.isDirectVaultNote }
                    val msg = buildString {
                        if (movedCount == 1) {
                            append("Moved to ${target.displayLabel}")
                        } else {
                            append("Moved $movedCount items to ${target.displayLabel}")
                        }
                        if (hasDirectVault) {
                            append(" • Visible in Recent")
                        }
                    }
                    showUndoPill(msg) {
                        repository.restoreSessionSnapshots(snapshots)
                    }
                    onMoved?.invoke()
                } else {
                    Toast.makeText(this, "Already in this session", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .create()
        moveDialog.setOnShowListener { AppThemeManager.styleAlertDialog(moveDialog, activePalette) }
        moveDialog.show()
    }

    private fun applyThemePaletteToScreen() {
        val p = activePalette
        val density = resources.displayMetrics.density
        val hairlinePx = (1f * density).toInt().coerceAtLeast(1)

        binding.layoutMainRoot.setBackgroundColor(p.surface)
        binding.appBarMain.setBackgroundColor(p.surface)
        binding.tvAppTitle.setTextColor(p.textPrimary)

        val circlePillBg = {
            AppThemeManager.pillDrawable(
                fillColor = p.card,
                strokeColor = p.divider,
                strokeWidthPx = if (p.isMono) hairlinePx else 0
            )
        }
        binding.btnSearchToggle.background = circlePillBg()
        binding.btnSearchToggle.imageTintList = ColorStateList.valueOf(p.textPrimary)
        binding.btnExportAll.background = circlePillBg()
        binding.btnExportAll.imageTintList = ColorStateList.valueOf(p.textPrimary)
        binding.btnSettings.background = circlePillBg()
        binding.btnSettings.imageTintList = ColorStateList.valueOf(p.textPrimary)
        binding.btnTopQuickAdd.background = AppThemeManager.pillDrawable(p.primary)
        binding.btnTopQuickAdd.imageTintList = ColorStateList.valueOf(p.onPrimary)

        binding.layoutSearchExpanded.background = AppThemeManager.pillDrawable(
            fillColor = p.inputBg,
            strokeColor = if (p.isMono) p.divider else Color.TRANSPARENT,
            strokeWidthPx = if (p.isMono) hairlinePx else 0
        )
        binding.ivSearchBarIcon.imageTintList = ColorStateList.valueOf(p.primary)
        binding.etSearch.setTextColor(p.textPrimary)
        binding.etSearch.setHintTextColor(p.textTertiary)
        binding.btnSearchClear.imageTintList = ColorStateList.valueOf(p.textSecondary)

        AppThemeManager.applyCardChrome(binding.cardBubbleControl, p, radiusDp = 24f)
        binding.tvBubbleTitleCompact.setTextColor(p.textPrimary)
        binding.tvBubbleStatus.setTextColor(p.textTertiary)
        binding.vBubbleDivider.setBackgroundColor(p.divider)
        AppThemeManager.applySwitchTint(binding.switchBubble, p)
        binding.ivMainTimerIcon.imageTintList = ColorStateList.valueOf(p.dialOrange)
        binding.tvMainActiveSession.setTextColor(p.textPrimary)
        binding.btnMainResetSession.imageTintList = ColorStateList.valueOf(p.danger)
        binding.btnEnableCapture.backgroundTintList = ColorStateList.valueOf(p.primaryContainer)
        binding.btnEnableCapture.setTextColor(p.onPrimaryContainer)
        binding.btnEnableCapture.iconTint = ColorStateList.valueOf(p.onPrimaryContainer)
        binding.vExamPaceTrack.background = AppThemeManager.pillDrawable(p.surfaceLow)

        binding.layoutSegmentedSwitch.background = AppThemeManager.pillDrawable(
            if (p.isMono) p.surfaceHigh else p.surfaceLow
        )
        binding.vSegmentIndicator.background = AppThemeManager.pillDrawable(
            if (p.isMono) p.primary else p.card
        )
        binding.vSegmentIndicator.elevation = if (p.isDark || p.isMono) 0f else 1.5f * density
        val activeTabText = if (p.isMono) p.onPrimary else p.primary
        binding.tabRecent.setTextColor(if (currentTab == MainTab.RECENT) activeTabText else p.textSecondary)
        binding.tabVault.setTextColor(if (currentTab == MainTab.VAULT) activeTabText else p.textSecondary)

        val defaultChipBg = AppThemeManager.chipBgStateList(p.primaryContainer, p.chipBg)
        val defaultChipText = AppThemeManager.chipTextStateList(p.onPrimaryContainer, p.textSecondary)
        listOf(
            binding.chipFilterAll,
            binding.chipFilterSkipped,
            binding.chipFilterDoubts,
            binding.chipFilterSolved,
            binding.chipVaultAll,
            binding.chipVaultSkipped,
            binding.chipVaultDoubts,
            binding.chipVaultSolved
        ).forEach { chip ->
            chip.chipBackgroundColor = defaultChipBg
            chip.setTextColor(defaultChipText)
            chip.checkedIconTint = ColorStateList.valueOf(p.onPrimaryContainer)
            chip.chipStrokeWidth = 0f
        }

        binding.layoutSmartStrip.background = AppThemeManager.roundedDrawable(
            fillColor = p.sessionStripBg,
            radiusPx = 18f * density,
            strokeColor = if (p.isMono) p.divider else Color.TRANSPARENT,
            strokeWidthPx = if (p.isMono) hairlinePx else 0
        )
        binding.tvSmartStripText.setTextColor(p.textPrimary)
        binding.btnSmartStripDismiss.imageTintList = ColorStateList.valueOf(p.textSecondary)

        binding.layoutVaultOverview.background = AppThemeManager.roundedDrawable(
            fillColor = p.card,
            radiusPx = 18f * density,
            strokeColor = if (p.isMono) p.divider else Color.TRANSPARENT,
            strokeWidthPx = if (p.isMono) hairlinePx else 0
        )
        binding.tvVaultOverviewStats.setTextColor(p.textPrimary)
        binding.btnVaultOverviewRevise.setTextColor(if (p.isMono) p.primary else p.success)
        binding.btnVaultOverviewRevise.iconTint = ColorStateList.valueOf(if (p.isMono) p.goldAccent else p.success)

        binding.layoutSelectionBar.background = AppThemeManager.roundedDrawable(
            fillColor = p.card,
            radiusPx = 24f * density,
            strokeColor = if (p.isMono) p.divider else Color.TRANSPARENT,
            strokeWidthPx = if (p.isMono) hairlinePx else 0
        )
        binding.tvSelectionCount.setTextColor(p.textPrimary)
        binding.btnSelectionAll.setTextColor(p.primary)
        binding.btnSelectionCancel.imageTintList = ColorStateList.valueOf(p.textSecondary)
        binding.btnBulkMove.setTextColor(p.textPrimary)
        binding.btnBulkMove.iconTint = ColorStateList.valueOf(p.textPrimary)
        binding.btnBulkVault.setTextColor(p.vaultAccent)
        binding.btnBulkVault.iconTint = ColorStateList.valueOf(p.vaultAccent)
        binding.btnBulkCopy.setTextColor(p.textPrimary)
        binding.btnBulkCopy.iconTint = ColorStateList.valueOf(p.textPrimary)
        binding.btnBulkUnvault.setTextColor(p.orText)
        binding.btnBulkUnvault.iconTint = ColorStateList.valueOf(p.orText)
        binding.btnBulkTag.setTextColor(p.textPrimary)
        binding.btnBulkTag.iconTint = ColorStateList.valueOf(p.textPrimary)
        binding.btnBulkSolved.setTextColor(if (p.isMono) p.goldText else p.success)
        binding.btnBulkSolved.iconTint = ColorStateList.valueOf(if (p.isMono) p.goldAccent else p.success)
        binding.btnBulkShare.setTextColor(p.primary)
        binding.btnBulkShare.iconTint = ColorStateList.valueOf(p.primary)
        binding.btnBulkDelete.setTextColor(p.danger)
        binding.btnBulkDelete.iconTint = ColorStateList.valueOf(p.danger)

        val undoBg = if (p.isDark) p.surfaceHigh else Color.parseColor("#0E0E0E")
        val undoAccent = if (p.isMono) p.goldAccent else if (p.isDark) p.primary else ColorUtils.blendARGB(p.primary, Color.WHITE, 0.45f)
        binding.layoutUndoBar.background = AppThemeManager.roundedDrawable(undoBg, 20f * density)
        binding.tvUndoMessage.setTextColor(Color.parseColor("#F4F4F0"))
        binding.btnUndoAction.setTextColor(undoAccent)
        binding.vUndoTimerFill.setBackgroundColor(undoAccent)

        binding.fabVaultAdd.backgroundTintList = ColorStateList.valueOf(p.primary)
        binding.fabVaultAdd.setTextColor(p.onPrimary)
        binding.fabVaultAdd.iconTint = ColorStateList.valueOf(p.onPrimary)

        listOf(
            binding.btnSpeedDialNewFolder,
            binding.btnSpeedDialAddNote,
            binding.btnSpeedDialImportImages
        ).forEach { row ->
            (row.getChildAt(0) as? TextView)?.apply {
                background = AppThemeManager.pillDrawable(p.card, p.divider, if (p.isMono) hairlinePx else 0)
                setTextColor(p.textPrimary)
            }
        }
        (binding.btnSpeedDialNewFolder.getChildAt(1) as? View)?.backgroundTintList = ColorStateList.valueOf(p.vaultContainer)
        ((binding.btnSpeedDialNewFolder.getChildAt(1) as? ViewGroup)?.getChildAt(0) as? android.widget.ImageView)?.imageTintList =
            ColorStateList.valueOf(p.vaultAccent)
        (binding.btnSpeedDialAddNote.getChildAt(1) as? View)?.backgroundTintList = ColorStateList.valueOf(p.noteBg)
        ((binding.btnSpeedDialAddNote.getChildAt(1) as? ViewGroup)?.getChildAt(0) as? android.widget.ImageView)?.imageTintList =
            ColorStateList.valueOf(p.noteText)
        (binding.btnSpeedDialImportImages.getChildAt(1) as? View)?.backgroundTintList = ColorStateList.valueOf(p.primaryContainer)
        ((binding.btnSpeedDialImportImages.getChildAt(1) as? ViewGroup)?.getChildAt(0) as? android.widget.ImageView)?.imageTintList =
            ColorStateList.valueOf(p.onPrimaryContainer)

        binding.bgRecentEmptyIcon.background = AppThemeManager.pillDrawable(p.primaryContainer)
        binding.ivRecentEmptyIcon.imageTintList = ColorStateList.valueOf(p.onPrimaryContainer)
        binding.tvEmptyTitle.setTextColor(p.textPrimary)
        binding.tvEmptySubtitle.setTextColor(p.textSecondary)

        binding.bgVaultEmptyIcon.background = AppThemeManager.pillDrawable(p.vaultContainer)
        binding.ivVaultEmptyIcon.imageTintList = ColorStateList.valueOf(p.vaultAccent)
        binding.tvVaultEmptyTitle.setTextColor(p.textPrimary)
        binding.tvVaultEmptySubtitle.setTextColor(p.textSecondary)

        binding.railRecentJump.applyColors(p.textTertiary, p.primary)
        binding.tvRecentJumpBubble.background = AppThemeManager.pillDrawable(p.primary)
        binding.tvRecentJumpBubble.setTextColor(p.onPrimary)
        binding.railVaultJump.applyColors(p.textTertiary, p.primary)
        binding.tvVaultJumpBubble.background = AppThemeManager.pillDrawable(p.primary)
        binding.tvVaultJumpBubble.setTextColor(p.onPrimary)

        AppThemeManager.applyCardChrome(binding.cardPeekPreview, p, radiusDp = 24f)
        binding.cardPeekPreview.cardElevation = 14f * density
        binding.tvPeekTitle.setTextColor(p.textPrimary)
        binding.tvPeekMeta.setTextColor(p.textTertiary)
        binding.cardPeekImage.setCardBackgroundColor(p.inputBg)
        binding.tvPeekDoubtLabel.setTextColor(p.primary)
        binding.tvPeekDoubtText.setTextColor(p.textPrimary)
        binding.tvPeekSolutionLabel.setTextColor(if (p.isMono) p.goldText else p.success)
        binding.tvPeekSolutionText.setTextColor(p.textSecondary)
        binding.tvPeekSelectTarget.background = AppThemeManager.pillDrawable(Color.argb(215, 14, 14, 14))
        binding.tvPeekSelectTarget.setTextColor(Color.parseColor("#F4F4F0"))

        updateMonoBottomDockVisuals()

        listOf(
            binding.fabVaultAdd,
            binding.btnTopQuickAdd,
            binding.btnVaultRevise,
            binding.btnVaultOverviewRevise,
            binding.btnEnableCapture,
            binding.layoutActiveSessionChip,
            binding.btnDockHome,
            binding.btnDockVault,
            binding.btnDockOverview,
            binding.btnDockRevise,
            binding.btnDockSearch
        ).forEach { MotionTokens.attachPressFeedback(it, pressedScale = 0.94f, haptic = true) }
    }

    private fun applyVaultSubjectTint(tint: AppThemeManager.SubjectTint?) {
        val p = activePalette
        val density = resources.displayMetrics.density
        activeVaultSubjectTintColor = tint?.color
        vaultItemsAdapter.setSubjectTintOverride(tint?.color)

        val chipCheckedBg = if (tint != null) {
            ColorUtils.blendARGB(p.card, tint.color, if (p.isDark) 0.28f else 0.16f)
        } else {
            p.primaryContainer
        }
        val chipCheckedText = tint?.onContainer ?: p.onPrimaryContainer
        val chipBgList = AppThemeManager.chipBgStateList(chipCheckedBg, p.chipBg)
        val chipTextList = AppThemeManager.chipTextStateList(chipCheckedText, p.textSecondary)
        listOf(
            binding.chipVaultAll,
            binding.chipVaultSkipped,
            binding.chipVaultDoubts,
            binding.chipVaultSolved
        ).forEach { chip ->
            chip.chipBackgroundColor = chipBgList
            chip.setTextColor(chipTextList)
            chip.checkedIconTint = ColorStateList.valueOf(chipCheckedText)
        }

        if (tint != null) {
            binding.layoutVaultHeader.background = AppThemeManager.roundedDrawable(tint.containerBg, 16f * density)
            binding.tvVaultHeaderTitle.setTextColor(p.textPrimary)
            binding.tvVaultHeaderSubtitle.setTextColor(tint.onContainer)
            binding.btnVaultBack.imageTintList = ColorStateList.valueOf(tint.onContainer)
            binding.btnVaultMore.imageTintList = ColorStateList.valueOf(tint.onContainer)
            binding.btnVaultRevise.background = AppThemeManager.pillDrawable(tint.color)
            binding.btnVaultRevise.imageTintList = ColorStateList.valueOf(tint.onSolid)
            binding.railVaultJump.applyColors(p.textTertiary, tint.color)
            binding.tvVaultJumpBubble.background = AppThemeManager.pillDrawable(tint.color)
            binding.tvVaultJumpBubble.setTextColor(tint.onSolid)
        } else {
            binding.layoutVaultHeader.background = null
            binding.railVaultJump.applyColors(p.textTertiary, p.primary)
            binding.tvVaultJumpBubble.background = AppThemeManager.pillDrawable(p.primary)
            binding.tvVaultJumpBubble.setTextColor(p.onPrimary)
        }
    }

    private fun openSaveToVaultWithUndo(
        items: List<DoubtItem>,
        pickerTitle: String? = null,
        onFiled: ((VaultSubject, VaultChapter?) -> Unit)? = null
    ) {
        if (items.isEmpty()) return
        val snapshots = items.associate { item ->
            item.id to DoubtRepository.VaultSnapshot(
                vaultSubjectId = item.vaultSubjectId,
                vaultChapterId = item.vaultChapterId,
                isVaulted = item.isVaulted,
                isDirectVaultNote = item.isDirectVaultNote
            )
        }
        VaultDialogs.showSaveToVaultPickerForItems(
            context = this,
            vaultRepo = vaultRepo,
            doubtRepo = repository,
            items = items,
            pickerTitle = pickerTitle,
            onFiled = { subject, chapter ->
                refreshAllViews()
                val path = vaultRepo.formatBreadcrumbPath(subject.id, chapter?.id).ifBlank { subject.name }
                val msg = if (items.size == 1) "Saved to $path" else "Saved ${items.size} items to $path"
                showUndoPill(msg) {
                    repository.restoreVaultStates(snapshots)
                    refreshAllViews()
                }
                onFiled?.invoke(subject, chapter)
            }
        )
    }

    private fun setupJumpRail(
        rail: GhostJumpRailView,
        bubble: TextView,
        recyclerView: androidx.recyclerview.widget.RecyclerView,
        provider: () -> List<GhostJumpRailView.TargetItem>
    ) {
        rail.onBubbleUpdate = { visible, centerYInRail, label ->
            if (visible) {
                bubble.text = label
                if (bubble.visibility != View.VISIBLE) {
                    bubble.visibility = View.VISIBLE
                    bubble.alpha = 0f
                    bubble.scaleX = 0.85f
                    bubble.scaleY = 0.85f
                }
                val bubbleH = bubble.height.takeIf { it > 0 } ?: (28f * resources.displayMetrics.density).toInt()
                val railTop = rail.top.toFloat()
                val parentH = ((rail.parent as? View)?.height ?: 0).toFloat()
                val maxY = (parentH - bubbleH - 12f * resources.displayMetrics.density).coerceAtLeast(0f)
                bubble.translationY = (railTop + centerYInRail - bubbleH / 2f).coerceIn(4f, maxY)
                if (!MotionTokens.isReducedMotion(this)) {
                    MotionTokens.springFade(bubble, 1f)
                    MotionTokens.springTo(bubble, DynamicAnimation.SCALE_X, 1f, MotionTokens.SNAPPY_STIFFNESS, MotionTokens.SNAPPY_DAMPING)
                    MotionTokens.springTo(bubble, DynamicAnimation.SCALE_Y, 1f, MotionTokens.SNAPPY_STIFFNESS, MotionTokens.SNAPPY_DAMPING)
                } else {
                    bubble.alpha = 1f
                    bubble.scaleX = 1f
                    bubble.scaleY = 1f
                }
            } else {
                if (MotionTokens.isReducedMotion(this)) {
                    bubble.visibility = View.GONE
                } else {
                    MotionTokens.springFade(bubble, 0f) {
                        if (bubble.alpha <= 0.05f) bubble.visibility = View.GONE
                    }
                    MotionTokens.springTo(bubble, DynamicAnimation.SCALE_X, 0.86f, MotionTokens.SNAPPY_STIFFNESS, MotionTokens.SNAPPY_DAMPING)
                    MotionTokens.springTo(bubble, DynamicAnimation.SCALE_Y, 0.86f, MotionTokens.SNAPPY_STIFFNESS, MotionTokens.SNAPPY_DAMPING)
                }
            }
        }
        rail.attach(recyclerView, provider)
    }

    private fun buildJumpTargets(
        rows: List<DoubtAdapter.Row>,
        positionOffset: Int
    ): List<GhostJumpRailView.TargetItem> {
        val hashRegex = Regex("#\\d+")
        var idx = 0
        val out = mutableListOf<GhostJumpRailView.TargetItem>()
        rows.forEachIndexed { localPos, row ->
            if (row is DoubtAdapter.Row.DoubtRow) {
                idx++
                val item = row.doubt
                val rawLabel = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
                val hashMatch = hashRegex.find(rawLabel)?.value
                val badge = when {
                    !hashMatch.isNullOrBlank() -> hashMatch
                    item.shortCode.isNotBlank() -> item.shortCode
                    else -> String.format(java.util.Locale.US, "#%02d", idx)
                }
                out.add(GhostJumpRailView.TargetItem(positionOffset + localPos, badge))
            }
        }
        return out
    }

    private fun buildVaultJumpTargets(): List<GhostJumpRailView.TargetItem> {
        val folderOffset = if (binding.rvVault.adapter === vaultConcatAdapter) vaultFolderAdapter.itemCount else 0
        val itemTargets = buildJumpTargets(vaultItemsAdapter.currentList, positionOffset = folderOffset)
        if (itemTargets.size >= GhostJumpRailView.MIN_ITEMS_FOR_RAIL) return itemTargets
        val folderRows = vaultFolderAdapter.currentList
        if (folderRows.size >= GhostJumpRailView.MIN_ITEMS_FOR_RAIL) {
            return folderRows.mapIndexed { pos, row ->
                val name = when (row) {
                    is VaultAdapter.VaultRow.SubjectRow -> row.subject.name
                    is VaultAdapter.VaultRow.ChapterRow -> row.chapter.name
                }
                GhostJumpRailView.TargetItem(pos, name.take(10))
            }
        }
        return itemTargets
    }

    private fun showPeekPreview(item: DoubtItem, sectionKey: String?) {
        if (isPeekActive || isFinishing || isDestroyed) return
        collapseSpeedDial(animate = false)
        isPeekActive = true
        peekItem = item
        peekSectionKey = sectionKey
        isFingerOverPeekSelect = false

        val displayTitle = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
        binding.tvPeekTitle.text = displayTitle
        val metaParts = mutableListOf<String>()
        if (item.shortCode.isNotBlank()) metaParts.add(item.shortCode)
        metaParts.add(
            when (item.category) {
                DoubtItem.CATEGORY_SKIPPED_OR -> "OR"
                DoubtItem.CATEGORY_DOUBT -> "DOUBT"
                else -> "NOTE"
            }
        )
        if (item.subject.isNotBlank()) metaParts.add(item.subject)
        if (item.isEffectivelySolved) metaParts.add("Solved")
        binding.tvPeekMeta.text = metaParts.joinToString(" • ")

        val doubtBody = item.content.trim()
        if (doubtBody.isNotEmpty()) {
            binding.tvPeekDoubtLabel.visibility = View.VISIBLE
            binding.tvPeekDoubtText.visibility = View.VISIBLE
            binding.tvPeekDoubtText.text = SolutionTextFormatter.format(doubtBody, darkSurface = activePalette.isDark)
        } else {
            binding.tvPeekDoubtLabel.visibility = View.GONE
            binding.tvPeekDoubtText.visibility = View.GONE
        }

        val solBody = item.solutionText.trim()
        if (solBody.isNotEmpty()) {
            binding.tvPeekSolutionLabel.visibility = View.VISIBLE
            binding.tvPeekSolutionText.visibility = View.VISIBLE
            binding.tvPeekSolutionText.text = SolutionTextFormatter.format(solBody, darkSurface = activePalette.isDark)
        } else {
            binding.tvPeekSolutionLabel.visibility = View.GONE
            binding.tvPeekSolutionText.visibility = View.GONE
        }

        clearPeekBitmap()
        val imgPath = item.imagePath?.takeIf { it.isNotBlank() }
        if (imgPath != null && File(imgPath).exists()) {
            binding.cardPeekImage.visibility = View.VISIBLE
            binding.ivPeekImage.tag = imgPath
            binding.ivPeekImage.setImageDrawable(null)
            if (!dialogThumbExecutor.isShutdown) {
                try {
                    dialogThumbExecutor.execute {
                        val bm = decodePeekBitmap(imgPath) ?: return@execute
                        runOnUiThread {
                            if (isFinishing || isDestroyed || !isPeekActive || binding.ivPeekImage.tag != imgPath) {
                                if (!bm.isRecycled) bm.recycle()
                            } else {
                                clearPeekBitmap()
                                peekBitmap = bm
                                binding.ivPeekImage.setImageBitmap(bm)
                            }
                        }
                    }
                } catch (_: RejectedExecutionException) {
                }
            }
        } else {
            binding.cardPeekImage.visibility = View.GONE
        }

        updatePeekSelectPillVisual(highlighted = false)

        binding.layoutPeekOverlay.visibility = View.VISIBLE
        binding.layoutPeekOverlay.performHapticFeedback(
            HapticFeedbackConstants.CLOCK_TICK,
            HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
        )
        if (MotionTokens.isReducedMotion(this)) {
            binding.layoutPeekOverlay.alpha = 1f
            binding.cardPeekPreview.scaleX = 1f
            binding.cardPeekPreview.scaleY = 1f
        } else {
            binding.layoutPeekOverlay.alpha = 0f
            binding.cardPeekPreview.scaleX = 0.88f
            binding.cardPeekPreview.scaleY = 0.88f
            MotionTokens.springFade(binding.layoutPeekOverlay, 1f)
            MotionTokens.springTo(binding.cardPeekPreview, DynamicAnimation.SCALE_X, 1f, MotionTokens.SPATIAL_STIFFNESS, 0.72f)
            MotionTokens.springTo(binding.cardPeekPreview, DynamicAnimation.SCALE_Y, 1f, MotionTokens.SPATIAL_STIFFNESS, 0.72f)
        }
    }

    private fun updatePeekSelectPillVisual(highlighted: Boolean) {
        if (highlighted) {
            val accent = activeVaultSubjectTintColor ?: activePalette.primary
            binding.tvPeekSelectTarget.text = "Release to Select"
            binding.tvPeekSelectTarget.background = AppThemeManager.pillDrawable(accent)
            binding.tvPeekSelectTarget.setTextColor(AppThemeManager.contrastInkFor(accent))
        } else {
            binding.tvPeekSelectTarget.text = "Release to close  •  Drag down to Select"
            binding.tvPeekSelectTarget.background = AppThemeManager.pillDrawable(Color.argb(185, 26, 33, 48))
            binding.tvPeekSelectTarget.setTextColor(Color.parseColor("#E2E8F0"))
        }
    }

    private fun dismissPeekPreview(enterSelect: Boolean) {
        if (!isPeekActive) return
        val target = peekItem
        val section = peekSectionKey
        isPeekActive = false
        peekItem = null
        peekSectionKey = null
        isFingerOverPeekSelect = false

        val overlay = binding.layoutPeekOverlay
        if (MotionTokens.isReducedMotion(this)) {
            overlay.visibility = View.GONE
            overlay.alpha = 0f
            clearPeekBitmap()
        } else {
            MotionTokens.springFade(overlay, 0f) {
                if (!isPeekActive) {
                    overlay.visibility = View.GONE
                    clearPeekBitmap()
                }
            }
            MotionTokens.springTo(binding.cardPeekPreview, DynamicAnimation.SCALE_X, 0.90f, MotionTokens.SNAPPY_STIFFNESS, MotionTokens.SNAPPY_DAMPING)
            MotionTokens.springTo(binding.cardPeekPreview, DynamicAnimation.SCALE_Y, 0.90f, MotionTokens.SNAPPY_STIFFNESS, MotionTokens.SNAPPY_DAMPING)
        }

        if (enterSelect && target != null) {
            enterSelectionMode(initialIds = setOf(target.id), scopeSessionKey = section)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && binding.layoutUndoBar.visibility == View.VISIBLE) {
            val btnRect = Rect()
            val onUndoButton = binding.btnUndoAction.isShown &&
                binding.btnUndoAction.getGlobalVisibleRect(btnRect) &&
                btnRect.contains(ev.rawX.toInt(), ev.rawY.toInt())
            if (!onUndoButton) {
                dismissUndoPillImmediately()
            }
        }
        if (isPeekActive) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    binding.tvPeekSelectTarget.getGlobalVisibleRect(peekSelectRect)
                    val pad = (22f * resources.displayMetrics.density).toInt()
                    peekSelectRect.inset(-pad, -pad)
                    val over = peekSelectRect.contains(ev.rawX.toInt(), ev.rawY.toInt())
                    if (over != isFingerOverPeekSelect) {
                        isFingerOverPeekSelect = over
                        updatePeekSelectPillVisual(highlighted = over)
                        binding.tvPeekSelectTarget.performHapticFeedback(
                            HapticFeedbackConstants.CLOCK_TICK,
                            HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
                        )
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val shouldSelect = ev.actionMasked == MotionEvent.ACTION_UP && isFingerOverPeekSelect
                    dismissPeekPreview(enterSelect = shouldSelect)
                    val cancelEv = MotionEvent.obtain(ev)
                    cancelEv.action = MotionEvent.ACTION_CANCEL
                    super.dispatchTouchEvent(cancelEv)
                    cancelEv.recycle()
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun decodePeekBitmap(path: String): Bitmap? =
        ImageDecodeHelper.decodeSampledBitmap(
            file = File(path),
            maxWidthPx = 960,
            maxHeightPx = 960,
            preferredConfig = Bitmap.Config.RGB_565
        )

    private fun clearPeekBitmap() {
        binding.ivPeekImage.tag = null
        binding.ivPeekImage.setImageDrawable(null)
        val old = peekBitmap
        peekBitmap = null
        if (old != null && !old.isRecycled) {
            old.recycle()
        }
    }

    private fun startOverlayFlow() {
        pendingStartAfterPermissions = true
        if (!Settings.canDrawOverlays(this)) {
            binding.switchBubble.isChecked = false
            AppThemeManager.showStyledDialog(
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
                    .setOnCancelListener {
                        pendingStartAfterPermissions = false
                        updateBubbleStatusUi()
                    },
                activePalette
            )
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
                .setOnCancelListener {
                    if (pendingStartAfterPermissions) {
                        pendingStartAfterPermissions = false
                        updateBubbleStatusUi()
                    }
                },
            activePalette
        )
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
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to start OverlayService", e)
            Toast.makeText(this, "Could not start floating bubble — try again", Toast.LENGTH_SHORT).show()
        }
        updateBubbleStatusUi()
    }

    private fun sendProjectionToService(resultCode: Int, data: Intent) {
        val intent = Intent(this, OverlayService::class.java).apply {
            action = OverlayService.ACTION_SET_PROJECTION
            putExtra(OverlayService.EXTRA_PROJECTION_RESULT_CODE, resultCode)
            putExtra(OverlayService.EXTRA_PROJECTION_DATA, data)
        }
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send projection to OverlayService", e)
            Toast.makeText(this, "Could not enable screen capture — try again", Toast.LENGTH_SHORT).show()
            updateBubbleStatusUi()
        }
    }

    private fun openImageViewer(
        items: List<DoubtItem>,
        startIndex: Int,
        sourceRect: Rect?,
        skipEntranceAnimation: Boolean = false,
        initialRotationDeg: Int = 0,
        initialControlsVisible: Boolean = true
    ) {
        if (isFinishing || isDestroyed) return
        ImageViewerDialog.show(
            context = this,
            items = items,
            startIndex = startIndex,
            sourceRect = sourceRect,
            skipEntranceAnimation = skipEntranceAnimation,
            initialRotationDeg = initialRotationDeg,
            initialControlsVisible = initialControlsVisible,
            onSnapshotProviderReady = { provider ->
                activeViewerSnapshotProvider = provider
            },
            onUserDismiss = {
                activeViewerSnapshotProvider = null
            },
            onEditClick = { target ->
                DoubtEditorDialogs.showEditDialog(this, repository, dialogThumbExecutor, target) {
                    DoubtShareHelper.shareDoubt(this, it)
                }
            },
            onImageRotated = { rotatedPath ->
                recentAdapter.evictThumbnail(rotatedPath)
                vaultItemsAdapter.evictThumbnail(rotatedPath)
            },
            onShareClick = { DoubtShareHelper.shareDoubt(this, it) }
        )
    }

    // --- Minimal Monochrome Navigation Dock, Quick-Strip & Overview / Tags Sheet ---

    private fun setupMonoBottomDock() {
        binding.btnTopQuickAdd.setOnClickListener {
            binding.fabVaultAdd.performClick()
        }
        binding.btnDockHome.setOnClickListener {
            MotionTokens.popView(it, 0.9f)
            if (currentTab != MainTab.RECENT) {
                switchTab(MainTab.RECENT)
            } else {
                binding.rvDoubts.smoothScrollToPosition(0)
            }
        }
        binding.btnDockVault.setOnClickListener {
            MotionTokens.popView(it, 0.9f)
            if (currentTab != MainTab.VAULT) {
                switchTab(MainTab.VAULT)
            } else if (selectedVaultSubjectId != null) {
                selectedVaultSubjectId = null
                selectedVaultChapterId = null
                refreshVaultView()
            } else {
                binding.rvVault.smoothScrollToPosition(0)
            }
        }
        binding.btnDockOverview.setOnClickListener {
            MotionTokens.popView(it, 0.9f)
            showMonoOverviewSheet()
        }
        binding.btnDockRevise.setOnClickListener {
            MotionTokens.popView(it, 0.9f)
            val subId = selectedVaultSubjectId
            val chId = selectedVaultChapterId
            if (currentTab == MainTab.VAULT && !chId.isNullOrBlank()) {
                val ch = vaultRepo.getChapterById(chId)
                startActivity(
                    ReviseActivity.createIntent(
                        context = this,
                        title = ch?.name ?: "Folder",
                        chapterId = chId,
                        unsolvedOnly = true
                    )
                )
            } else if (currentTab == MainTab.VAULT && !subId.isNullOrBlank()) {
                val sub = vaultRepo.getSubjectById(subId)
                startActivity(
                    ReviseActivity.createIntent(
                        context = this,
                        title = sub?.name ?: "Subject",
                        subjectId = subId,
                        unsolvedOnly = true
                    )
                )
            } else {
                val unsolvedVaulted = repository.getAllUnsolvedVaultedDoubts()
                if (unsolvedVaulted.isEmpty()) {
                    Toast.makeText(this, "No unsolved vaulted items to revise yet", Toast.LENGTH_SHORT).show()
                } else {
                    startActivity(
                        ReviseActivity.createIntent(
                            context = this,
                            title = "Vault Revision",
                            reviseAllVaulted = true,
                            unsolvedOnly = true
                        )
                    )
                }
            }
        }
        binding.btnDockSearch.setOnClickListener {
            MotionTokens.popView(it, 0.9f)
            expandSearchBar()
        }
        updateMonoBottomDockVisuals()
    }

    private fun updateMonoBottomDockVisuals() {
        val p = activePalette
        val density = resources.displayMetrics.density
        val hairlinePx = (1f * density).toInt().coerceAtLeast(1)

        fun styleDockBtn(btn: android.widget.ImageButton, active: Boolean) {
            btn.background = AppThemeManager.pillDrawable(
                fillColor = if (active) p.primary else p.card,
                strokeColor = if (active) Color.TRANSPARENT else p.divider,
                strokeWidthPx = if (active || !p.isMono) 0 else hairlinePx
            )
            btn.imageTintList = ColorStateList.valueOf(if (active) p.onPrimary else p.textPrimary)
            btn.elevation = if (active) 4f * density else 1f * density
        }

        styleDockBtn(binding.btnDockHome, currentTab == MainTab.RECENT)
        styleDockBtn(binding.btnDockVault, currentTab == MainTab.VAULT)
        styleDockBtn(binding.btnDockOverview, false)
        styleDockBtn(binding.btnDockRevise, false)
        styleDockBtn(binding.btnDockSearch, isSearchExpanded)
    }

    private fun refreshMonoQuickStrip() {
        val strip = binding.layoutMonoQuickStrip
        val scroll = binding.scrollMonoQuickStrip
        val p = activePalette
        val density = resources.displayMetrics.density
        val hairlinePx = (1f * density).toInt().coerceAtLeast(1)

        val recentPhotos = repository.getAllDoubts()
            .filter { !it.imagePath.isNullOrBlank() && java.io.File(it.imagePath).exists() }
            .sortedByDescending { it.createdAtMillis }
            .take(5)
        val subjects = vaultRepo.getSubjects()

        if (recentPhotos.isEmpty() && subjects.isEmpty()) {
            scroll.visibility = View.GONE
            return
        }
        scroll.visibility = View.VISIBLE
        strip.removeAllViews()

        // 1. Recent capture thumbnail squares
        recentPhotos.forEachIndexed { idx, item ->
            val path = item.imagePath ?: return@forEachIndexed
            val size = (36f * density).toInt()
            val frame = android.widget.FrameLayout(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = (6f * density).toInt()
                }
                background = AppThemeManager.roundedDrawable(p.card, 11f * density, p.divider, hairlinePx)
                clipToOutline = true
                isClickable = true
                isFocusable = true
                contentDescription = item.title
                setOnClickListener {
                    openImageViewer(
                        items = recentPhotos,
                        startIndex = idx,
                        sourceRect = null
                    )
                }
            }
            val iv = android.widget.ImageView(this).apply {
                layoutParams = android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
            }
            frame.addView(iv)
            strip.addView(frame)
            dialogThumbExecutor.execute {
                val bmp = ImageDecodeHelper.decodeSampledBitmap(
                    file = java.io.File(path),
                    maxWidthPx = 128,
                    maxHeightPx = 128,
                    preferredConfig = Bitmap.Config.RGB_565
                )
                if (bmp != null) {
                    uiHandler.post {
                        if (!isFinishing && !isDestroyed && !bmp.isRecycled) {
                            iv.setImageBitmap(bmp)
                        }
                    }
                }
            }
        }

        if (recentPhotos.isNotEmpty() && subjects.isNotEmpty()) {
            strip.addView(
                View(this).apply {
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        hairlinePx,
                        (20f * density).toInt()
                    ).apply {
                        marginStart = (4f * density).toInt()
                        marginEnd = (10f * density).toInt()
                    }
                    setBackgroundColor(p.divider)
                }
            )
        }

        // 2. Quick Vault subject pills
        subjects.take(8).forEach { subject ->
            val isSelected = currentTab == MainTab.VAULT && selectedVaultSubjectId == subject.id
            val pill = TextView(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    (34f * density).toInt()
                ).apply {
                    marginEnd = (6f * density).toInt()
                }
                gravity = Gravity.CENTER
                setPadding((14f * density).toInt(), 0, (14f * density).toInt(), 0)
                text = subject.name
                textSize = 12f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                background = AppThemeManager.pillDrawable(
                    fillColor = if (isSelected) p.primary else p.card,
                    strokeColor = if (isSelected) Color.TRANSPARENT else p.divider,
                    strokeWidthPx = if (isSelected) 0 else hairlinePx
                )
                setTextColor(if (isSelected) p.onPrimary else p.textPrimary)
                setOnClickListener {
                    selectedVaultSubjectId = subject.id
                    selectedVaultChapterId = null
                    if (currentTab != MainTab.VAULT) {
                        switchTab(MainTab.VAULT)
                    } else {
                        refreshVaultView()
                        refreshMonoQuickStrip()
                    }
                }
            }
            strip.addView(pill)
        }
    }

    private fun showMonoOverviewSheet() {
        if (isFinishing || isDestroyed) return
        val p = activePalette
        val density = resources.displayMetrics.density
        val hairlinePx = (1f * density).toInt().coerceAtLeast(1)
        val dialog = BottomSheetDialog(this)

        val allDoubts = repository.getAllDoubts()
        val totalCount = allDoubts.size
        val solvedCount = allDoubts.count { it.isEffectivelySolved }
        val pendingCount = (totalCount - solvedCount).coerceAtLeast(0)
        val vaultedCount = allDoubts.count { it.isVaulted }
        val solvedFraction = if (totalCount > 0) solvedCount.toFloat() / totalCount.toFloat() else 0f

        val tagCounts = linkedMapOf<String, Int>()
        for (item in allDoubts) {
            for (tag in item.tags) {
                val key = tag.lowercase(java.util.Locale.ROOT)
                val existing = tagCounts.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }
                if (existing != null) {
                    tagCounts[existing.key] = existing.value + 1
                } else {
                    tagCounts[tag] = 1
                }
            }
        }
        val orderedTags = (QuickTagStore.getOrderedTags(this, repository) + tagCounts.keys)
            .distinctBy { it.lowercase(java.util.Locale.ROOT) }
            .filter { it.isNotBlank() && !it.equals(DoubtItem.TAG_COPY, ignoreCase = true) }

        val root = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val padH = (20f * density).toInt()
            val padTop = (14f * density).toInt()
            val padBottom = (22f * density).toInt()
            setPadding(padH, padTop, padH, padBottom)
        }

        // Drag handle
        root.addView(
            View(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    (36f * density).toInt(),
                    (4f * density).toInt()
                ).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = (16f * density).toInt()
                }
                background = AppThemeManager.pillDrawable(p.dragPill)
            }
        )

        // Header
        val header = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (14f * density).toInt() }
        }
        header.addView(
            TextView(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                text = "Overview & Tags"
                textSize = 20f
                letterSpacing = -0.025f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(p.textPrimary)
            }
        )
        header.addView(
            android.widget.ImageButton(this).apply {
                val sz = (36f * density).toInt()
                layoutParams = android.widget.LinearLayout.LayoutParams(sz, sz)
                background = AppThemeManager.pillDrawable(p.surfaceHigh)
                setImageResource(R.drawable.ic_close)
                imageTintList = ColorStateList.valueOf(p.textPrimary)
                val pad = (9f * density).toInt()
                setPadding(pad, pad, pad, pad)
                contentDescription = "Close overview"
                setOnClickListener { dialog.dismiss() }
            }
        )
        root.addView(header)

        // Horizontal Tag Scrubber Strip (tap to filter; 0.5s long-press to Rename / Delete custom tags)
        root.addView(
            TextView(this).apply {
                text = "TAGS  •  HOLD CUSTOM TAG TO MANAGE"
                textSize = 10.5f
                letterSpacing = 0.06f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(p.textTertiary)
                setPadding(0, 0, 0, (8f * density).toInt())
            }
        )

        val tagScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (18f * density).toInt() }
        }
        val tagRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val activeFilterTag = if (currentTab == MainTab.VAULT) selectedVaultTagFilter else selectedTagFilter
        val clearChip = TextView(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                (38f * density).toInt()
            ).apply { marginEnd = (8f * density).toInt() }
            gravity = Gravity.CENTER
            setPadding((14f * density).toInt(), 0, (14f * density).toInt(), 0)
            text = "All"
            textSize = 12.5f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            val isAll = activeFilterTag.isNullOrBlank()
            background = AppThemeManager.pillDrawable(
                fillColor = if (isAll) p.primary else p.surfaceHigh
            )
            setTextColor(if (isAll) p.onPrimary else p.textPrimary)
            setOnClickListener {
                if (currentTab == MainTab.VAULT) selectedVaultTagFilter = null else selectedTagFilter = null
                refreshAllViews()
                dialog.dismiss()
            }
        }
        tagRow.addView(clearChip)

        orderedTags.forEach { tag ->
            val count = tagCounts.entries.firstOrNull { it.key.equals(tag, ignoreCase = true) }?.value ?: 0
            val isSelected = !activeFilterTag.isNullOrBlank() && activeFilterTag.equals(tag, ignoreCase = true)
            val isCustom = QuickTagStore.isCustomTag(tag)
            val chip = TextView(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    (38f * density).toInt()
                ).apply { marginEnd = (8f * density).toInt() }
                gravity = Gravity.CENTER
                setPadding((14f * density).toInt(), 0, (14f * density).toInt(), 0)
                text = if (count > 0) "#$tag  $count" else "#$tag"
                textSize = 12.5f
                fontFeatureSettings = "tnum"
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                background = AppThemeManager.pillDrawable(
                    fillColor = if (isSelected) p.primary else p.surfaceHigh,
                    strokeColor = if (isSelected) Color.TRANSPARENT else p.divider,
                    strokeWidthPx = if (isSelected) 0 else hairlinePx
                )
                setTextColor(if (isSelected) p.onPrimary else p.textPrimary)
                setOnClickListener {
                    if (currentTab == MainTab.VAULT) {
                        selectedVaultTagFilter = tag
                    } else {
                        selectedTagFilter = tag
                    }
                    refreshAllViews()
                    dialog.dismiss()
                }
                if (isCustom) {
                    setOnLongClickListener { v ->
                        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        showOverviewCustomTagMenu(tag) {
                            dialog.dismiss()
                            showMonoOverviewSheet()
                        }
                        true
                    }
                }
            }
            tagRow.addView(chip)
        }
        tagScroll.addView(tagRow)
        root.addView(tagScroll)

        // Subject Breakdown List (compact monochrome rows)
        val subjects = vaultRepo.getSubjects()
        if (subjects.isNotEmpty()) {
            root.addView(
                TextView(this).apply {
                    text = "VAULT BREAKDOWN"
                    textSize = 10.5f
                    letterSpacing = 0.06f
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    setTextColor(p.textTertiary)
                    setPadding(0, 0, 0, (8f * density).toInt())
                }
            )
            subjects.take(4).forEach { subject ->
                val subItems = allDoubts.filter { it.vaultSubjectId == subject.id }
                val subSolved = subItems.count { it.isEffectivelySolved }
                val subTotal = subItems.size
                val subPending = (subTotal - subSolved).coerceAtLeast(0)
                val row = android.widget.LinearLayout(this).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        (48f * density).toInt()
                    ).apply { bottomMargin = (6f * density).toInt() }
                    setPadding((14f * density).toInt(), 0, (14f * density).toInt(), 0)
                    background = AppThemeManager.roundedDrawable(p.surfaceHigh, 16f * density)
                    setOnClickListener {
                        dialog.dismiss()
                        selectedVaultSubjectId = subject.id
                        selectedVaultChapterId = null
                        if (currentTab != MainTab.VAULT) switchTab(MainTab.VAULT) else refreshVaultView()
                    }
                }
                row.addView(
                    TextView(this).apply {
                        layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        text = subject.name
                        textSize = 14f
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        setTextColor(p.textPrimary)
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                )
                row.addView(
                    TextView(this).apply {
                        text = "$subSolved/$subTotal"
                        textSize = 12f
                        fontFeatureSettings = "tnum"
                        setTextColor(p.textTertiary)
                        setPadding(0, 0, (12f * density).toInt(), 0)
                    }
                )
                row.addView(
                    TextView(this).apply {
                        text = String.format(java.util.Locale.US, "%02d", subPending)
                        textSize = 20f
                        fontFeatureSettings = "tnum"
                        letterSpacing = -0.04f
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        setTextColor(p.textPrimary)
                    }
                )
                root.addView(row)
            }
        }

        // Signature Floating Jet-Black Summary Card (3rd Reference Screen Adaptation)
        val summaryCard = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (14f * density).toInt() }
            val pad = (20f * density).toInt()
            setPadding(pad, pad, pad, pad)
            background = AppThemeManager.roundedDrawable(p.focalSurface, 26f * density)
        }

        val statsRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        fun addMetric(label: String, value: Int, highlightGold: Boolean = false) {
            val col = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(
                TextView(this).apply {
                    text = String.format(java.util.Locale.US, "%02d", value)
                    textSize = 30f
                    includeFontPadding = false
                    fontFeatureSettings = "tnum"
                    letterSpacing = -0.04f
                    typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    setTextColor(if (highlightGold) p.goldAccent else p.focalOnSurface)
                }
            )
            col.addView(
                TextView(this).apply {
                    text = label
                    textSize = 10.5f
                    letterSpacing = 0.04f
                    setTextColor(p.focalMuted)
                    setPadding(0, (3f * density).toInt(), 0, 0)
                }
            )
            statsRow.addView(col)
        }

        addMetric("PENDING", pendingCount)
        addMetric("SOLVED", solvedCount, highlightGold = solvedCount > 0)
        addMetric("VAULTED", vaultedCount)
        addMetric("TOTAL", totalCount)
        summaryCard.addView(statsRow)

        // Thin monochrome progress track with gold mastery fill
        val track = android.widget.FrameLayout(this).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (5f * density).toInt()
            ).apply {
                topMargin = (16f * density).toInt()
                bottomMargin = (14f * density).toInt()
            }
            background = AppThemeManager.pillDrawable(p.focalDivider)
        }
        val fill = View(this).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
            background = AppThemeManager.pillDrawable(p.goldAccent)
        }
        track.addView(fill)
        track.post {
            val w = (track.width * solvedFraction).toInt().coerceAtLeast(if (solvedCount > 0) (8f * density).toInt() else 0)
            fill.layoutParams = android.widget.FrameLayout.LayoutParams(w, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        summaryCard.addView(track)

        val ctaRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ctaRow.addView(
            TextView(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                text = if (totalCount == 0) "Capture a doubt to begin" else "${(solvedFraction * 100).toInt()}% mastered"
                textSize = 12.5f
                fontFeatureSettings = "tnum"
                setTextColor(p.focalMuted)
            }
        )
        ctaRow.addView(
            TextView(this).apply {
                val hPad = (18f * density).toInt()
                val vPad = (10f * density).toInt()
                setPadding(hPad, vPad, hPad, vPad)
                text = "Revise"
                textSize = 13f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                background = AppThemeManager.pillDrawable(p.focalOnSurface)
                setTextColor(p.focalSurface)
                setOnClickListener {
                    dialog.dismiss()
                    binding.btnDockRevise.performClick()
                }
            }
        )
        summaryCard.addView(ctaRow)
        root.addView(summaryCard)

        dialog.setContentView(root)
        dialog.setOnShowListener { AppThemeManager.styleBottomSheet(dialog, p) }
        dialog.show()
    }

    private fun showOverviewCustomTagMenu(tag: String, onChanged: () -> Unit) {
        val options = arrayOf("Rename \"#$tag\"", "Delete \"#$tag\"")
        AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(this)
                .setTitle("Manage Tag")
                .setItems(options) { _, which ->
                    if (which == 0) {
                        val input = android.widget.EditText(this).apply {
                            setText(tag)
                            setSelection(tag.length)
                            hint = "New tag name"
                            setSingleLine(true)
                        }
                        AppThemeManager.showStyledDialog(
                            MaterialAlertDialogBuilder(this)
                                .setTitle("Rename Tag")
                                .setView(input)
                                .setPositiveButton("Rename") { _, _ ->
                                    val next = QuickTagStore.normalizeInputTag(input.text?.toString().orEmpty())
                                    if (next.isNotBlank() && next != tag) {
                                        QuickTagStore.renameCustomTag(this, tag, next)
                                        repository.renameTagAcrossAllDoubts(tag, next)
                                        if (selectedTagFilter.equals(tag, ignoreCase = true)) selectedTagFilter = next
                                        if (selectedVaultTagFilter.equals(tag, ignoreCase = true)) selectedVaultTagFilter = next
                                        refreshAllViews()
                                        onChanged()
                                    }
                                }
                                .setNegativeButton("Cancel", null),
                            activePalette
                        )
                    } else {
                        AppThemeManager.showStyledDialog(
                            MaterialAlertDialogBuilder(this)
                                .setTitle("Delete \"#$tag\"?")
                                .setMessage("Removes this custom tag from your quick list and all doubts.")
                                .setPositiveButton("Delete") { _, _ ->
                                    QuickTagStore.deleteCustomTag(this, tag)
                                    repository.deleteTagAcrossAllDoubts(tag)
                                    if (selectedTagFilter.equals(tag, ignoreCase = true)) selectedTagFilter = null
                                    if (selectedVaultTagFilter.equals(tag, ignoreCase = true)) selectedVaultTagFilter = null
                                    refreshAllViews()
                                    onChanged()
                                }
                                .setNegativeButton("Cancel", null),
                            activePalette
                        )
                    }
                }
                .setNegativeButton("Cancel", null),
            activePalette
        )
    }

    companion object {
        private const val TAG = "MainActivity"
        const val EXTRA_REQUEST_PROJECTION = "extra_request_projection"
        const val EXTRA_VAULT_ITEM_ID = "extra_vault_item_id"

        private const val SESS_MENU_RENAME = 1
        private const val SESS_MENU_ADD_NOTE = 2
        private const val SESS_MENU_ADD_IMAGE = 3
        private const val SESS_MENU_MOVE_ALL = 4
        private const val SESS_MENU_VAULT_ALL = 5
        private const val SESS_MENU_TAG_ALL = 6
        private const val SESS_MENU_SOLVED_ALL = 7
        private const val SESS_MENU_SELECT = 8
        private const val SESS_MENU_CLEAR = 9
        private const val SESS_MENU_COPY_ALL = 10

        private const val MAX_IMPORT_DIM_PX = 2048
        private const val IMPORT_JPEG_QUALITY = 80
        private const val MAX_BACKUP_ARCHIVE_BYTES = BackupArchiveManager.MAX_COMPRESSED_ARCHIVE_BYTES
        private const val UNDO_DURATION_MS = 4000L
        private const val SOLVED_UNDO_DURATION_MS = 1800L
        private const val EXAM_PACE_TICK_MS = 15_000L

        private const val STATE_TAB = "state_tab"
        private const val STATE_FILTER = "state_filter"
        private const val STATE_VAULT_FILTER = "state_vault_filter"
        private const val STATE_RECENT_TAG_FILTER = "state_recent_tag_filter"
        private const val STATE_VAULT_TAG_FILTER = "state_vault_tag_filter"
        private const val STATE_VAULT_SUBJECT_ID = "state_vault_subject_id"
        private const val STATE_VAULT_CHAPTER_ID = "state_vault_chapter_id"
        private const val STATE_SEARCH_QUERY = "state_search_query"
        private const val STATE_SEARCH_EXPANDED = "state_search_expanded"
        private const val STATE_DISMISSED_UNFILED_COUNT = "state_dismissed_unfiled_count"
        private const val STATE_SELECTION_MODE = "state_selection_mode"
        private const val STATE_SELECTION_SCOPE_KEY = "state_selection_scope_key"
        private const val STATE_SELECTED_IDS = "state_selected_ids"
        private const val STATE_PENDING_IMG_TYPE = "state_pending_img_type"
        private const val STATE_PENDING_IMG_DATE = "state_pending_img_date"
        private const val STATE_PENDING_IMG_SID = "state_pending_img_sid"
        private const val STATE_PENDING_IMG_LABEL = "state_pending_img_label"
        private const val STATE_PENDING_IMG_START = "state_pending_img_start"
        private const val STATE_PENDING_IMG_END = "state_pending_img_end"
        private const val STATE_PENDING_IMG_VSUB = "state_pending_img_vsub"
        private const val STATE_PENDING_IMG_VCH = "state_pending_img_vch"
        private const val STATE_PENDING_IMG_VNAME = "state_pending_img_vname"
        private const val STATE_PENDING_START_AFTER_PERMS = "state_pending_start_after_perms"
        private const val STATE_PENDING_PROJECTION_ONLY = "state_pending_projection_only"
        private const val STATE_OPENED_FOR_PROJECTION_ONLY = "state_opened_for_projection_only"
        private const val STATE_OPENED_FOR_VAULT_PICKER = "state_opened_for_vault_picker"
        private const val STATE_VIEWER_ITEM_IDS = "state_viewer_item_ids"
        private const val STATE_VIEWER_CURRENT_ID = "state_viewer_current_id"
        private const val STATE_VIEWER_ROTATION_DEG = "state_viewer_rotation_deg"
        private const val STATE_VIEWER_CONTROLS_VISIBLE = "state_viewer_controls_visible"
    }
}
