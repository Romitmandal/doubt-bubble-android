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
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.DoubtRepository.DoubtFilter
import com.romit.doubtbubble.data.DoubtRepository.SessionGroup
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.data.VaultRepository
import com.romit.doubtbubble.databinding.ActivityMainBinding
import com.romit.doubtbubble.databinding.DialogBulkTagBinding
import com.romit.doubtbubble.databinding.DialogEditDoubtBinding
import com.romit.doubtbubble.databinding.DialogRenameSessionBinding
import com.romit.doubtbubble.model.DoubtItem
import com.romit.doubtbubble.service.OverlayService
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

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
            val chapterId: String,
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
    private lateinit var vaultItemsSwipeHelper: ItemTouchHelper
    private val dialogThumbExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val imageImportExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var currentTab: MainTab = MainTab.RECENT
    private var currentFilter: DoubtFilter = DoubtFilter.ALL
    private var currentVaultFilter: DoubtFilter = DoubtFilter.ALL
    private var searchQuery: String = ""
    private var isSearchExpanded = false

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

    private val pickMediaLauncher = registerForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        val target = pendingImageTarget
        pendingImageTarget = null
        if (uri != null && target != null) {
            importImageFromUri(uri, target)
        }
    }

    private val legacyPickImageLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val target = pendingImageTarget
        pendingImageTarget = null
        val uri = if (result.resultCode == Activity.RESULT_OK) result.data?.data else null
        if (uri != null && target != null) {
            importImageFromUri(uri, target)
        }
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

        val autoDeleteDays = sessionPrefs.autoDeleteMode.days
        if (autoDeleteDays > 0) {
            repository.purgeOldDoubts(autoDeleteDays)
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
            isSelectionMode = savedInstanceState.getBoolean(STATE_SELECTION_MODE, false)
            selectionScopeSessionKey = savedInstanceState.getString(STATE_SELECTION_SCOPE_KEY)
            savedInstanceState.getStringArrayList(STATE_SELECTED_IDS)?.let {
                selectedIds.clear()
                selectedIds.addAll(it)
            }
            pendingImageTarget = restorePendingImageTarget(savedInstanceState)
        }

        setupAdaptersAndLists()
        setupTopBarAndSearch()
        setupSegmentedSwitch()
        setupFilterChips()
        setupVaultChrome()
        setupSelectionBar()
        setupBubbleAndSessionControls()
        setupBackHandler()
        applyRestoredUiState()

        handleIncomingIntent(intent)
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
        outState.putBoolean(STATE_SELECTION_MODE, isSelectionMode)
        outState.putString(STATE_SELECTION_SCOPE_KEY, selectionScopeSessionKey)
        outState.putStringArrayList(STATE_SELECTED_IDS, ArrayList(selectedIds))
        savePendingImageTarget(outState)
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
                val subId = state.getString(STATE_PENDING_IMG_VSUB) ?: return null
                val chId = state.getString(STATE_PENDING_IMG_VCH) ?: return null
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
        binding.chipGroupFilter.check(recentChipId)

        val vaultChipId = when (currentVaultFilter) {
            DoubtFilter.SKIPPED_OR -> R.id.chipVaultSkipped
            DoubtFilter.DOUBTS -> R.id.chipVaultDoubts
            DoubtFilter.SOLVED -> R.id.chipVaultSolved
            DoubtFilter.ALL -> R.id.chipVaultAll
        }
        binding.chipGroupVaultFilter.check(vaultChipId)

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

        val primaryText = ContextCompat.getColor(this, R.color.on_primary_container)
        val secondaryText = ContextCompat.getColor(this, R.color.text_secondary)
        if (currentTab == MainTab.VAULT) {
            binding.tabRecent.setTextColor(secondaryText)
            binding.tabVault.setTextColor(primaryText)
            binding.layoutRecentContainer.visibility = View.GONE
            binding.layoutVaultContainer.visibility = View.VISIBLE
            binding.fabVaultAdd.visibility = View.VISIBLE
        } else {
            binding.tabRecent.setTextColor(primaryText)
            binding.tabVault.setTextColor(secondaryText)
            binding.layoutRecentContainer.visibility = View.VISIBLE
            binding.layoutVaultContainer.visibility = View.GONE
            binding.fabVaultAdd.visibility = View.GONE
        }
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
            onCopySession = { session -> handleCopySession(session) },
            onShareAllSession = { session -> showShareSessionFilterDialog(session) },
            onSessionMoreClick = { anchor, session -> showSessionMoreMenu(anchor, session) },
            onItemClick = { item -> showEditDialog(item) },
            onThumbnailClick = { item ->
                ImageViewerDialog.show(this, item) { shareDoubt(it) }
            },
            onShareClick = { item -> shareDoubt(item) },
            onSetSolved = { item, solved -> repository.setSolved(item.id, solved) },
            onMoveClick = { item -> showMoveToSessionDialog(item) },
            onDeleteClick = { item -> confirmDelete(item) },
            onDoubtNoteClick = { item -> showEditDialog(item, focusDoubtNote = true) },
            onSaveToVaultClick = { item ->
                VaultDialogs.showSaveToVaultPicker(this, vaultRepo, repository, item)
            },
            onRemoveFromVaultClick = { item ->
                repository.removeFromVault(item.id)
                Toast.makeText(this, "Removed from Vault (kept in Recent)", Toast.LENGTH_SHORT).show()
            },
            onChangeMetaClick = { item ->
                val label = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
                showBulkTagDialog(listOf(item), label)
            },
            onItemLongClick = { item ->
                enterSelectionMode(initialIds = setOf(item.id), scopeSessionKey = null)
            },
            onToggleSelect = { item ->
                toggleItemSelection(item.id)
            },
            showVaultBadge = true,
            resolveVaultSubjectName = { subjectId -> vaultRepo.getSubjectById(subjectId)?.name },
            isVaultOrphaned = { item ->
                item.isVaulted && (
                    vaultRepo.getSubjectById(item.vaultSubjectId) == null ||
                        vaultRepo.getChapterById(item.vaultChapterId) == null
                    )
            }
        )

        binding.rvDoubts.layoutManager = LinearLayoutManager(this)
        binding.rvDoubts.adapter = recentAdapter
        binding.rvDoubts.edgeEffectFactory = BounceEdgeEffectFactory()

        val recentSwipeCallback = DoubtSwipeCallback(
            context = this,
            getRowAt = { pos ->
                if (pos in 0 until recentAdapter.itemCount) recentAdapter.currentList[pos] else null
            },
            onToggleSolved = { item ->
                repository.setSolved(item.id, !item.isEffectivelySolved)
            },
            onSaveToVault = { item ->
                VaultDialogs.showSaveToVaultPicker(this, vaultRepo, repository, item)
            },
            isSwipeEnabled = { !isSelectionMode }
        )
        ItemTouchHelper(recentSwipeCallback).attachToRecyclerView(binding.rvDoubts)

        vaultFolderAdapter = VaultAdapter(
            onSubjectClick = { subject ->
                selectedVaultSubjectId = subject.id
                selectedVaultChapterId = null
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
                selectedVaultChapterId = chapter.id
                currentVaultFilter = DoubtFilter.ALL
                binding.chipGroupVaultFilter.check(R.id.chipVaultAll)
                refreshVaultView()
            },
            onChapterRename = { chapter ->
                VaultDialogs.showCreateOrRenameChapterDialog(
                    this,
                    vaultRepo,
                    chapter.subjectId,
                    existing = chapter
                ) {
                    refreshVaultView()
                }
            },
            onChapterDelete = { chapter ->
                VaultDialogs.showDeleteChapterDialog(this, vaultRepo, repository, chapter) {
                    if (selectedVaultChapterId == chapter.id) {
                        selectedVaultChapterId = null
                    }
                    refreshAllViews()
                }
            }
        )

        vaultItemsAdapter = DoubtAdapter(
            onCopySession = {},
            onShareAllSession = {},
            onItemClick = { item -> showEditDialog(item) },
            onThumbnailClick = { item ->
                ImageViewerDialog.show(this, item) { shareDoubt(it) }
            },
            onShareClick = { item -> shareDoubt(item) },
            onSetSolved = { item, solved -> repository.setSolved(item.id, solved) },
            onMoveClick = { item -> showMoveToSessionDialog(item) },
            onDeleteClick = { item -> confirmDelete(item) },
            onDoubtNoteClick = { item -> showEditDialog(item, focusDoubtNote = true) },
            onSaveToVaultClick = { item ->
                VaultDialogs.showSaveToVaultPicker(this, vaultRepo, repository, item)
            },
            onRemoveFromVaultClick = { item ->
                repository.removeFromVault(item.id)
                Toast.makeText(this, "Removed from Vault (kept in Recent)", Toast.LENGTH_SHORT).show()
            },
            onChangeMetaClick = { item ->
                val label = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
                showBulkTagDialog(listOf(item), label)
            },
            onItemLongClick = { item ->
                enterSelectionMode(initialIds = setOf(item.id), scopeSessionKey = null)
            },
            onToggleSelect = { item ->
                toggleItemSelection(item.id)
            },
            showVaultBadge = false,
            resolveVaultSubjectName = { subjectId -> vaultRepo.getSubjectById(subjectId)?.name },
            isVaultOrphaned = { item ->
                item.isVaulted && (
                    vaultRepo.getSubjectById(item.vaultSubjectId) == null ||
                        vaultRepo.getChapterById(item.vaultChapterId) == null
                    )
            }
        )

        val vaultSwipeCallback = DoubtSwipeCallback(
            context = this,
            getRowAt = { pos ->
                if (binding.rvVault.adapter === vaultItemsAdapter && pos in 0 until vaultItemsAdapter.itemCount) {
                    vaultItemsAdapter.currentList[pos]
                } else {
                    null
                }
            },
            onToggleSolved = { item ->
                repository.setSolved(item.id, !item.isEffectivelySolved)
            },
            onSaveToVault = { item ->
                VaultDialogs.showSaveToVaultPicker(this, vaultRepo, repository, item)
            },
            vaultActionLabel = "Move",
            isSwipeEnabled = { !isSelectionMode }
        )
        vaultItemsSwipeHelper = ItemTouchHelper(vaultSwipeCallback)
        vaultItemsSwipeHelper.attachToRecyclerView(binding.rvVault)

        binding.rvVault.layoutManager = LinearLayoutManager(this)
        binding.rvVault.adapter = vaultFolderAdapter
        binding.rvVault.edgeEffectFactory = BounceEdgeEffectFactory()
    }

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
                            "Cleaned up $removed old doubt(s) (Vaulted items kept safe)",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            )
        }
    }

    private fun expandSearchBar() {
        if (isSearchExpanded) return
        isSearchExpanded = true
        val searchView = binding.layoutSearchExpanded
        val defaultBar = binding.layoutTopBarDefault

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
        searchView.scaleX = 0.25f
        searchView.alpha = 0f
        MotionTokens.springFade(defaultBar, 0f) {
            if (isSearchExpanded) defaultBar.visibility = View.INVISIBLE
        }
        MotionTokens.springFade(searchView, 1f)
        MotionTokens.springTo(
            view = searchView,
            property = DynamicAnimation.SCALE_X,
            finalValue = 1f,
            stiffness = MotionTokens.SPATIAL_STIFFNESS,
            dampingRatio = MotionTokens.SPATIAL_DAMPING
        )
        focusSearchInput()
    }

    private fun collapseSearchBar() {
        if (!isSearchExpanded) return
        isSearchExpanded = false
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

        defaultBar.visibility = View.VISIBLE
        if (MotionTokens.isReducedMotion(this)) {
            defaultBar.alpha = 1f
            searchView.visibility = View.GONE
            return
        }

        MotionTokens.springFade(defaultBar, 1f)
        MotionTokens.springFade(searchView, 0f) {
            if (!isSearchExpanded) searchView.visibility = View.GONE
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
        if (isSelectionMode) {
            exitSelectionMode(animate = false)
        }
        currentTab = tab
        positionSegmentIndicator(animate = true)

        val primaryText = ContextCompat.getColor(this, R.color.on_primary_container)
        val secondaryText = ContextCompat.getColor(this, R.color.text_secondary)
        if (tab == MainTab.RECENT) {
            binding.tabRecent.setTextColor(primaryText)
            binding.tabVault.setTextColor(secondaryText)
            binding.layoutRecentContainer.visibility = View.VISIBLE
            binding.layoutVaultContainer.visibility = View.GONE
            binding.fabVaultAdd.visibility = View.GONE
            MotionTokens.popView(binding.tabRecent, 0.94f)
        } else {
            binding.tabRecent.setTextColor(secondaryText)
            binding.tabVault.setTextColor(primaryText)
            binding.layoutRecentContainer.visibility = View.GONE
            binding.layoutVaultContainer.visibility = View.VISIBLE
            binding.fabVaultAdd.visibility = if (isSelectionMode) View.GONE else View.VISIBLE
            MotionTokens.popView(binding.tabVault, 0.94f)
            MotionTokens.popView(binding.fabVaultAdd, 0.85f)
            refreshVaultView()
        }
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
            refreshVaultView()
        }
    }

    private fun setupVaultChrome() {
        binding.btnVaultBack.setOnClickListener {
            navigateVaultUp()
        }

        binding.btnVaultShareChapter.setOnClickListener {
            val chapter = vaultRepo.getChapterById(selectedVaultChapterId) ?: return@setOnClickListener
            val subject = vaultRepo.getSubjectById(selectedVaultSubjectId)
            val title = if (subject != null) "${subject.name} • ${chapter.name}" else chapter.name
            val allItems = repository.getDoubtsForVaultChapter(chapter.id, DoubtFilter.ALL)
            showShareCategoryDialog(allItems, title)
        }

        binding.btnVaultCopyChapter.setOnClickListener {
            val chapter = vaultRepo.getChapterById(selectedVaultChapterId) ?: return@setOnClickListener
            val items = repository.getDoubtsForVaultChapter(chapter.id, currentVaultFilter)
                .sortedBy { it.createdAtMillis }
            if (items.isEmpty()) {
                Toast.makeText(this, "No items to copy in this chapter", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val text = items.mapIndexed { idx, item ->
                val label = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
                val note = item.content.trim()
                if (note.isNotBlank()) "${idx + 1}. $label\n$note" else "${idx + 1}. $label"
            }.joinToString("\n\n")
            copyText(text, "Copied ${items.size} item(s)")
        }

        binding.btnVaultMore.setOnClickListener { anchor ->
            val chapter = vaultRepo.getChapterById(selectedVaultChapterId) ?: return@setOnClickListener
            val subject = vaultRepo.getSubjectById(selectedVaultSubjectId) ?: return@setOnClickListener
            val popup = PopupMenu(anchor.context, anchor)
            popup.menu.add(0, 1, 0, "Add Note")
            popup.menu.add(0, 2, 1, "Add Image / Screenshot")
            popup.menu.add(0, 3, 2, "Select Items")
            popup.setOnMenuItemClickListener { menuItem ->
                when (menuItem.itemId) {
                    1 -> VaultDialogs.showAddVaultNoteDialog(this, repository, subject, chapter)
                    2 -> launchImagePickerForVaultChapter(subject.id, chapter.id, subject.name)
                    3 -> enterSelectionMode(initialIds = emptySet(), scopeSessionKey = null)
                }
                true
            }
            popup.show()
        }

        binding.fabVaultAdd.setOnClickListener {
            MotionTokens.popView(binding.fabVaultAdd, 0.9f)
            val subject = vaultRepo.getSubjectById(selectedVaultSubjectId)
            val chapter = vaultRepo.getChapterById(selectedVaultChapterId)
            when {
                subject == null -> {
                    VaultDialogs.showCreateOrRenameSubjectDialog(this, vaultRepo) {
                        refreshVaultView()
                    }
                }
                chapter == null -> {
                    VaultDialogs.showCreateOrRenameChapterDialog(this, vaultRepo, subject.id) {
                        refreshVaultView()
                    }
                }
                else -> {
                    val options = arrayOf("Add Note", "Add Image / Screenshot")
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Add to ${chapter.name}")
                        .setItems(options) { _, which ->
                            if (which == 0) {
                                VaultDialogs.showAddVaultNoteDialog(this, repository, subject, chapter)
                            } else {
                                launchImagePickerForVaultChapter(subject.id, chapter.id, subject.name)
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
        }
    }

    private fun navigateVaultUp(): Boolean {
        if (isSelectionMode) {
            exitSelectionMode(animate = false)
        }
        return when {
            selectedVaultChapterId != null -> {
                selectedVaultChapterId = null
                refreshVaultView()
                true
            }
            selectedVaultSubjectId != null -> {
                selectedVaultSubjectId = null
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
            VaultDialogs.showSaveToVaultPickerForItems(
                context = this,
                vaultRepo = vaultRepo,
                doubtRepo = repository,
                items = items,
                pickerTitle = "${items.size} selected items",
                onFiled = { _, _ -> exitSelectionMode(animate = true) }
            )
        }
        binding.btnBulkTag.setOnClickListener {
            val items = getSelectedItems()
            if (items.isEmpty()) return@setOnClickListener
            showBulkTagDialog(items, "${items.size} selected item(s)") {
                exitSelectionMode(animate = true)
            }
        }
        binding.btnBulkSolved.setOnClickListener {
            val items = getSelectedItems()
            if (items.isEmpty()) return@setOnClickListener
            val markSolved = !items.all { it.isEffectivelySolved }
            val updated = repository.bulkSetSolved(items.map { it.id }.toSet(), markSolved)
            val label = if (markSolved) "solved" else "unsolved"
            Toast.makeText(this, "Marked $updated item(s) as $label", Toast.LENGTH_SHORT).show()
            exitSelectionMode(animate = true)
        }
        binding.btnBulkShare.setOnClickListener {
            val items = getSelectedItems().sortedBy { it.createdAtMillis }
            if (items.isEmpty()) return@setOnClickListener
            shareMixedItems(items, "DoubtBubble (${items.size} items)")
        }
        binding.btnBulkDelete.setOnClickListener {
            val items = getSelectedItems()
            if (items.isEmpty()) return@setOnClickListener
            val imageCount = items.count { !it.imagePath.isNullOrBlank() }
            val msg = if (imageCount > 0) {
                "Delete ${items.size} selected item(s), including $imageCount private screenshot(s)? This cannot be undone."
            } else {
                "Delete ${items.size} selected item(s) permanently from offline storage?"
            }
            MaterialAlertDialogBuilder(this)
                .setTitle("Delete ${items.size} item(s)?")
                .setMessage(msg)
                .setPositiveButton("Delete") { _, _ ->
                    val deleted = repository.bulkDeleteDoubts(items.map { it.id }.toSet())
                    Toast.makeText(this, "Deleted $deleted item(s)", Toast.LENGTH_SHORT).show()
                    exitSelectionMode(animate = true)
                }
                .setNegativeButton("Cancel", null)
                .show()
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
                updateBubbleStatusUi()
            }
        }
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isSelectionMode) {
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
    }

    override fun onStop() {
        super.onStop()
        repository.removeListener(repoListener)
        vaultRepo.removeListener(vaultListener)
        sessionPrefs.removeListener(sessionPrefsListener)
        OverlayService.removeRunningListener(serviceRunningListener)
    }

    override fun onResume() {
        super.onResume()
        refreshAllViews()
        updateBubbleStatusUi()
        updateActiveSessionUi()
    }

    override fun onDestroy() {
        dialogThumbExecutor.shutdownNow()
        imageImportExecutor.shutdownNow()
        recentAdapter.shutdown()
        vaultItemsAdapter.shutdown()
        super.onDestroy()
    }

    private fun refreshAllViews() {
        if (isSelectionMode) {
            val validIds = repository.getAllDoubts().map { it.id }.toSet()
            selectedIds.retainAll(validIds)
            syncSelectionToAdapters()
            updateSelectionBarUi(animate = false)
        }
        refreshDoubts()
        if (currentTab == MainTab.VAULT) {
            refreshVaultView()
        }
    }

    private fun matchesSearch(item: DoubtItem, rawQuery: String): Boolean {
        if (rawQuery.isBlank()) return true
        val q = rawQuery.lowercase()
        val vaultSubName = vaultRepo.getSubjectById(item.vaultSubjectId)?.name.orEmpty()
        val vaultChName = vaultRepo.getChapterById(item.vaultChapterId)?.name.orEmpty()
        return item.title.lowercase().contains(q) ||
            item.questionLabel.orEmpty().lowercase().contains(q) ||
            item.content.lowercase().contains(q) ||
            item.subject.lowercase().contains(q) ||
            item.sessionLabel.lowercase().contains(q) ||
            item.tags.any { it.lowercase().contains(q) } ||
            vaultSubName.lowercase().contains(q) ||
            vaultChName.lowercase().contains(q)
    }

    private fun refreshDoubts() {
        val query = searchQuery
        val groups = repository.getDayGroups(
            filter = currentFilter,
            extraPredicate = if (query.isNotBlank()) { item -> matchesSearch(item, query) } else null
        )
        recentAdapter.submitGroups(groups)
        binding.layoutEmpty.visibility = if (groups.isEmpty()) View.VISIBLE else View.GONE
        if (groups.isEmpty()) {
            when {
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
        val exportEnabled = repository.getDayGroups(DoubtFilter.ALL).isNotEmpty()
        binding.btnExportAll.isEnabled = exportEnabled
        binding.btnExportAll.alpha = if (exportEnabled) 1f else 0.38f
    }

    private fun refreshVaultView() {
        val query = searchQuery.lowercase()
        val subject = vaultRepo.getSubjectById(selectedVaultSubjectId)
        val chapter = vaultRepo.getChapterById(selectedVaultChapterId)

        if (subject == null) {
            selectedVaultSubjectId = null
            selectedVaultChapterId = null
        } else if (chapter == null) {
            selectedVaultChapterId = null
        }

        when {
            subject == null -> {
                // Level 1: Subjects List
                binding.layoutVaultHeader.visibility = View.GONE
                binding.scrollVaultFilters.visibility = View.GONE
                binding.fabVaultAdd.text = "New Subject"
                if (currentTab == MainTab.VAULT && !isSelectionMode) {
                    binding.fabVaultAdd.visibility = View.VISIBLE
                }
                if (binding.rvVault.adapter !== vaultFolderAdapter) {
                    binding.rvVault.adapter = vaultFolderAdapter
                }
                val allSubjects = vaultRepo.getSubjects()
                val allDoubts = if (query.isNotBlank()) repository.getAllDoubts() else emptyList()
                val rows = allSubjects.mapNotNull { s ->
                    val chapters = vaultRepo.getChapters(s.id)
                    val (solved, total) = repository.getSubjectStats(s.id)
                    if (query.isNotBlank()) {
                        val nameHit = s.name.lowercase().contains(query)
                        val chHit = chapters.any { it.name.lowercase().contains(query) }
                        val itemHit = allDoubts.any {
                            it.isVaulted && it.vaultSubjectId == s.id && matchesSearch(it, searchQuery)
                        }
                        if (!nameHit && !chHit && !itemHit) return@mapNotNull null
                    }
                    VaultAdapter.VaultRow.SubjectRow(
                        subject = s,
                        chapterCount = chapters.size,
                        solvedCount = solved,
                        totalCount = total
                    )
                }
                vaultFolderAdapter.submitList(rows)
                binding.layoutVaultEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                binding.tvVaultEmptyTitle.text = if (query.isNotBlank()) {
                    "No Vault matches for \"$searchQuery\""
                } else {
                    getString(R.string.vault_empty_subjects_title)
                }
                binding.tvVaultEmptySubtitle.text = if (query.isNotBlank()) {
                    "Try another keyword or clear search."
                } else {
                    getString(R.string.vault_empty_subjects_subtitle)
                }
            }
            chapter == null -> {
                // Level 2: Chapters inside Subject
                binding.layoutVaultHeader.visibility = View.VISIBLE
                binding.tvVaultHeaderTitle.text = subject.name
                val (subSolved, subTotal) = repository.getSubjectStats(subject.id)
                binding.tvVaultHeaderSubtitle.visibility = View.VISIBLE
                binding.tvVaultHeaderSubtitle.text = "$subSolved/$subTotal solved"
                binding.btnVaultShareChapter.visibility = View.GONE
                binding.btnVaultCopyChapter.visibility = View.GONE
                binding.btnVaultMore.visibility = View.GONE
                binding.scrollVaultFilters.visibility = View.GONE
                binding.fabVaultAdd.text = "New Chapter"
                if (currentTab == MainTab.VAULT && !isSelectionMode) {
                    binding.fabVaultAdd.visibility = View.VISIBLE
                }
                if (binding.rvVault.adapter !== vaultFolderAdapter) {
                    binding.rvVault.adapter = vaultFolderAdapter
                }

                val chapters = vaultRepo.getChapters(subject.id)
                val rows = chapters.mapNotNull { ch ->
                    val chItems = repository.getDoubtsForVaultChapter(ch.id, DoubtFilter.ALL)
                    if (query.isNotBlank()) {
                        val nameHit = ch.name.lowercase().contains(query)
                        val itemHit = chItems.any { matchesSearch(it, searchQuery) }
                        if (!nameHit && !itemHit) return@mapNotNull null
                    }
                    VaultAdapter.VaultRow.ChapterRow(
                        chapter = ch,
                        accentColorHex = subject.colorHex,
                        solvedCount = chItems.count { it.isEffectivelySolved },
                        totalCount = chItems.size,
                        orCount = chItems.count { it.category == DoubtItem.CATEGORY_SKIPPED_OR },
                        doubtCount = chItems.count { it.category == DoubtItem.CATEGORY_DOUBT }
                    )
                }
                vaultFolderAdapter.submitList(rows)
                binding.layoutVaultEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
                binding.tvVaultEmptyTitle.text = if (query.isNotBlank()) {
                    "No chapters matching \"$searchQuery\""
                } else {
                    getString(R.string.vault_empty_chapters_title)
                }
                binding.tvVaultEmptySubtitle.text = if (query.isNotBlank()) {
                    "Try another keyword or clear search."
                } else {
                    getString(R.string.vault_empty_chapters_subtitle)
                }
            }
            else -> {
                // Level 3: Items inside Chapter
                binding.layoutVaultHeader.visibility = View.VISIBLE
                binding.tvVaultHeaderTitle.text = chapter.name
                binding.tvVaultHeaderSubtitle.visibility = View.VISIBLE
                binding.tvVaultHeaderSubtitle.text = subject.name
                binding.btnVaultShareChapter.visibility = View.VISIBLE
                binding.btnVaultCopyChapter.visibility = View.VISIBLE
                binding.btnVaultMore.visibility = View.VISIBLE
                binding.scrollVaultFilters.visibility = View.VISIBLE
                binding.fabVaultAdd.text = "Add"
                binding.fabVaultAdd.visibility = if (currentTab == MainTab.VAULT && !isSelectionMode) {
                    View.VISIBLE
                } else {
                    View.GONE
                }
                if (binding.rvVault.adapter !== vaultItemsAdapter) {
                    binding.rvVault.adapter = vaultItemsAdapter
                }

                val items = repository.getDoubtsForVaultChapter(
                    chapterId = chapter.id,
                    filter = currentVaultFilter,
                    extraPredicate = if (searchQuery.isNotBlank()) { item -> matchesSearch(item, searchQuery) } else null
                )
                vaultItemsAdapter.submitFlatItems(items)
                binding.layoutVaultEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
                binding.tvVaultEmptyTitle.text = if (searchQuery.isNotBlank()) {
                    "No matches for \"$searchQuery\""
                } else {
                    getString(R.string.vault_empty_items_title)
                }
                binding.tvVaultEmptySubtitle.text = if (searchQuery.isNotBlank()) {
                    "Clear search or switch filter chips."
                } else {
                    getString(R.string.vault_empty_items_subtitle)
                }
            }
        }
    }

    private fun updateBubbleStatusUi() {
        val running = OverlayService.isRunning
        val hasProjection = OverlayService.hasActiveProjection
        binding.switchBubble.isChecked = running
        binding.tvBubbleStatus.text = when {
            running && hasProjection -> "Active • Capture ready"
            running -> "Active • Notes only"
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
        } else {
            binding.tvMainActiveSession.text = getString(R.string.no_time_set)
            binding.btnMainResetSession.visibility = View.GONE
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
        popup.menu.add(0, SESS_MENU_TAG_ALL, 5, "Tag / Category All")
        popup.menu.add(
            0,
            SESS_MENU_SOLVED_ALL,
            6,
            if (allSolved) "Mark All Unsolved" else "Mark All Solved"
        )
        popup.menu.add(0, SESS_MENU_SELECT, 7, "Select Items")
        popup.menu.add(0, SESS_MENU_CLEAR, 8, "Clear Session")
        popup.setOnMenuItemClickListener { menuItem ->
            when (menuItem.itemId) {
                SESS_MENU_RENAME -> showRenameSessionDialog(session)
                SESS_MENU_ADD_NOTE -> showAddNoteToSessionDialog(session)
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
                        VaultDialogs.showSaveToVaultPickerForItems(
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
                        showBulkTagDialog(fullItems, session.title)
                    }
                }
                SESS_MENU_SOLVED_ALL -> {
                    if (fullItems.isNotEmpty()) {
                        val nextSolved = !allSolved
                        val updated = repository.bulkSetSolved(fullItems.map { it.id }.toSet(), nextSolved)
                        val label = if (nextSolved) "solved" else "unsolved"
                        Toast.makeText(this, "Marked $updated item(s) as $label", Toast.LENGTH_SHORT).show()
                    }
                }
                SESS_MENU_SELECT -> {
                    enterSelectionMode(initialIds = emptySet(), scopeSessionKey = session.sectionKey)
                }
                SESS_MENU_CLEAR -> confirmClearSession(session)
            }
            true
        }
        popup.show()
    }

    private fun showRenameSessionDialog(session: SessionGroup) {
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
            .setPositiveButton("Save") { _, _ ->
                val newName = dialogBinding.etRenameSession.text?.toString().orEmpty()
                val clean = SessionPrefs.sanitizeRenameLabel(newName)
                if (clean.isEmpty()) {
                    Toast.makeText(this, "Enter a session name", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val updated = repository.renameSession(session.dateIso, session.sessionId, clean)
                if (updated > 0) {
                    Toast.makeText(this, "Renamed to \"$clean\"", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .create()

        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
        dialog.setOnShowListener {
            dialogBinding.etRenameSession.requestFocus()
            dialogBinding.etRenameSession.post {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(dialogBinding.etRenameSession, InputMethodManager.SHOW_IMPLICIT)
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

    private fun launchImagePickerForVaultChapter(
        subjectId: String,
        chapterId: String,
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
                    addCategory(Intent.CATEGORY_OPENABLE)
                }
                legacyPickImageLauncher.launch(Intent.createChooser(intent, "Pick image"))
            } catch (_: Exception) {
                pendingImageTarget = null
                Toast.makeText(this, "No image picker available on this device", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun importImageFromUri(uri: Uri, target: PendingImageTarget) {
        if (imageImportExecutor.isShutdown) return
        Toast.makeText(this, "Importing image…", Toast.LENGTH_SHORT).show()
        try {
            imageImportExecutor.execute {
                val savedPath = copyAndCompressImage(uri)
                if (savedPath == null) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(this, "Could not import selected image", Toast.LENGTH_SHORT).show()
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
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val dest = if (target is PendingImageTarget.VaultTarget) "Vault chapter" else "session"
                        Toast.makeText(this, "Added image to $dest", Toast.LENGTH_SHORT).show()
                        showEditDialog(added.item, focusDoubtNote = false)
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun copyAndCompressImage(uri: Uri): String? {
        val destDir = repository.capturesDir()
        val finalFile = File(destDir, "import_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(8)}.jpg")
        val tmpFile = File(destDir, "${finalFile.name}.tmp")
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            } ?: return null
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > MAX_IMPORT_DIM_PX) {
                sample *= 2
            }

            var bitmap: Bitmap? = null
            for (attempt in 0..2) {
                try {
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = sample
                        inPreferredConfig = if (attempt == 0) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
                    }
                    bitmap = contentResolver.openInputStream(uri)?.use { stream ->
                        BitmapFactory.decodeStream(stream, null, opts)
                    }
                    if (bitmap != null) break
                } catch (_: OutOfMemoryError) {
                    sample *= 2
                }
            }
            val decoded = bitmap ?: return null
            try {
                FileOutputStream(tmpFile).use { out ->
                    if (!decoded.compress(Bitmap.CompressFormat.JPEG, IMPORT_JPEG_QUALITY, out)) {
                        return null
                    }
                }
            } finally {
                if (!decoded.isRecycled) decoded.recycle()
            }
            if (!tmpFile.renameTo(finalFile)) {
                tmpFile.copyTo(finalFile, overwrite = true)
                tmpFile.delete()
            }
            finalFile.absolutePath
        } catch (_: Exception) {
            if (tmpFile.exists()) tmpFile.delete()
            null
        }
    }

    private fun enterSelectionMode(initialIds: Set<String>, scopeSessionKey: String?) {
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
        }
        syncSelectionToAdapters()
        updateSelectionBarUi(animate = false)
    }

    private fun selectAllInScope() {
        val idsInScope: List<String> = when {
            currentTab == MainTab.VAULT && selectedVaultChapterId != null -> {
                val chId = selectedVaultChapterId ?: return
                repository.getDoubtsForVaultChapter(
                    chapterId = chId,
                    filter = currentVaultFilter,
                    extraPredicate = if (searchQuery.isNotBlank()) { item -> matchesSearch(item, searchQuery) } else null
                ).map { it.id }
            }
            selectionScopeSessionKey != null -> {
                val groups = repository.getDayGroups(
                    filter = currentFilter,
                    extraPredicate = if (searchQuery.isNotBlank()) { item -> matchesSearch(item, searchQuery) } else null
                )
                groups.flatMap { it.sessions }
                    .firstOrNull { it.sectionKey == selectionScopeSessionKey }
                    ?.doubts
                    ?.map { it.id }
                    .orEmpty()
            }
            else -> {
                repository.getDayGroups(
                    filter = currentFilter,
                    extraPredicate = if (searchQuery.isNotBlank()) { item -> matchesSearch(item, searchQuery) } else null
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
        binding.tvSelectionCount.text = if (count == 1) "1 selected" else "$count selected"
        val hasItems = count > 0
        binding.btnBulkMove.isEnabled = hasItems
        binding.btnBulkVault.isEnabled = hasItems
        binding.btnBulkTag.isEnabled = hasItems
        binding.btnBulkSolved.isEnabled = hasItems
        binding.btnBulkShare.isEnabled = hasItems
        binding.btnBulkDelete.isEnabled = hasItems
        val alpha = if (hasItems) 1f else 0.4f
        binding.btnBulkMove.alpha = alpha
        binding.btnBulkVault.alpha = alpha
        binding.btnBulkTag.alpha = alpha
        binding.btnBulkSolved.alpha = alpha
        binding.btnBulkShare.alpha = alpha
        binding.btnBulkDelete.alpha = alpha

        if (currentTab == MainTab.VAULT) {
            binding.fabVaultAdd.visibility = if (isSelectionMode) View.GONE else View.VISIBLE
        } else {
            binding.fabVaultAdd.visibility = View.GONE
        }

        if (isSelectionMode) {
            val wasGone = bar.visibility != View.VISIBLE
            bar.visibility = View.VISIBLE
            if (animate && wasGone && !MotionTokens.isReducedMotion(this)) {
                bar.translationY = resources.displayMetrics.density * 96f
                bar.alpha = 0f
                MotionTokens.springTo(bar, DynamicAnimation.TRANSLATION_Y, 0f)
                MotionTokens.springFade(bar, 1f)
            } else {
                bar.translationY = 0f
                bar.alpha = 1f
            }
        } else {
            if (animate && bar.visibility == View.VISIBLE && !MotionTokens.isReducedMotion(this)) {
                MotionTokens.springFade(bar, 0f)
                MotionTokens.springTo(
                    bar,
                    DynamicAnimation.TRANSLATION_Y,
                    resources.displayMetrics.density * 96f,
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
        }
    }

    private fun shareMixedItems(items: List<DoubtItem>, subjectTitle: String) {
        val imageItems = items.filter { item ->
            val path = item.imagePath?.takeIf { it.isNotBlank() }
            path != null && File(path).exists()
        }
        if (imageItems.isEmpty()) {
            val body = items.mapIndexed { idx, item ->
                val label = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
                val note = item.content.trim()
                val tagSuffix = if (item.tags.isNotEmpty()) " [${item.tags.joinToString(", ")}]" else ""
                if (note.isNotBlank()) "${idx + 1}. $label$tagSuffix\n$note" else "${idx + 1}. $label$tagSuffix"
            }.joinToString("\n\n")
            shareText(body, subjectTitle)
            return
        }

        val uris = ArrayList<Uri>()
        for (item in imageItems) {
            val path = item.imagePath ?: continue
            val file = File(path)
            if (!file.exists() || !file.isFile) continue
            try {
                uris.add(FileProvider.getUriForFile(this, "${packageName}.fileprovider", file))
            } catch (_: Exception) {
            }
        }
        if (uris.isEmpty()) {
            Toast.makeText(this, "No shareable images found", Toast.LENGTH_SHORT).show()
            return
        }
        val caption = buildShareCaption(items)
        val intent = if (uris.size == 1) {
            val uri = uris[0]
            Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_TEXT, caption)
                putExtra(Intent.EXTRA_SUBJECT, subjectTitle)
                clipData = ClipData.newUri(contentResolver, "DoubtBubble screenshot", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "image/jpeg"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                putExtra(Intent.EXTRA_TEXT, caption)
                putExtra(Intent.EXTRA_SUBJECT, subjectTitle)
                val clip = ClipData.newUri(contentResolver, "DoubtBubble screenshot", uris[0])
                for (i in 1 until uris.size) {
                    clip.addItem(ClipData.Item(uris[i]))
                }
                clipData = clip
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        try {
            startActivity(Intent.createChooser(intent, "Share selected items"))
        } catch (_: Exception) {
            Toast.makeText(this, "Unable to share selected items", Toast.LENGTH_SHORT).show()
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
            val vaultedCount = repository.countVaultedInSession(session.dateIso, session.sessionId)
            val nonVaulted = (count - vaultedCount).coerceAtLeast(0)
            if (vaultedCount > 0 && nonVaulted == 0) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Clear Copied Session?")
                    .setMessage("All $count item(s) in \"${session.title}\" are saved in your Vault. Delete them permanently or keep them?")
                    .setPositiveButton("Delete All ($count)") { _, _ ->
                        repository.deleteSessionDoubts(session.dateIso, session.sessionId, skipVaulted = false)
                        Toast.makeText(this, "Session cleared", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Keep", null)
                    .show()
            } else if (vaultedCount > 0) {
                MaterialAlertDialogBuilder(this)
                    .setTitle("Clear Copied Session?")
                    .setMessage("$vaultedCount item(s) are saved in your Vault. Clear only non-vaulted items ($nonVaulted) or delete everything?")
                    .setPositiveButton("Keep Vaulted ($nonVaulted)") { _, _ ->
                        repository.deleteSessionDoubts(session.dateIso, session.sessionId, skipVaulted = true)
                        Toast.makeText(this, "Cleared $nonVaulted item(s) • Vaulted kept safe", Toast.LENGTH_SHORT).show()
                    }
                    .setNeutralButton("Delete All ($count)") { _, _ ->
                        repository.deleteSessionDoubts(session.dateIso, session.sessionId, skipVaulted = false)
                        Toast.makeText(this, "Session cleared", Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton("Keep", null)
                    .show()
            } else {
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
    }

    private fun confirmClearSession(session: SessionGroup) {
        val count = session.doubts.size
        val vaultedCount = repository.countVaultedInSession(session.dateIso, session.sessionId)
        val nonVaulted = (count - vaultedCount).coerceAtLeast(0)
        if (vaultedCount > 0 && nonVaulted == 0) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Clear Section?")
                .setMessage("All $count item(s) in \"${session.title}\" are saved in your Vault. Delete them permanently?")
                .setPositiveButton("Delete All ($count)") { _, _ ->
                    repository.deleteSessionDoubts(
                        session.dateIso,
                        session.sessionId,
                        skipVaulted = false
                    )
                    Toast.makeText(this, "Cleared $count item(s)", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else if (vaultedCount > 0) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Clear Section?")
                .setMessage("$vaultedCount of $count item(s) are saved in your Vault. Keep vaulted items safe?")
                .setPositiveButton("Keep Vaulted ($nonVaulted)") { _, _ ->
                    val removed = repository.deleteSessionDoubts(
                        session.dateIso,
                        session.sessionId,
                        skipVaulted = true
                    )
                    Toast.makeText(this, "Cleared $removed item(s) • $vaultedCount kept in Vault", Toast.LENGTH_SHORT).show()
                }
                .setNeutralButton("Delete All ($count)") { _, _ ->
                    repository.deleteSessionDoubts(
                        session.dateIso,
                        session.sessionId,
                        skipVaulted = false
                    )
                    Toast.makeText(this, "Cleared $count item(s)", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        } else {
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
    }

    private fun showShareSessionFilterDialog(session: SessionGroup) {
        val fullSession = repository.getDayGroups(DoubtFilter.ALL)
            .firstOrNull { it.dateIso == session.dateIso }
            ?.sessions
            ?.firstOrNull { it.sectionKey == session.sectionKey }
            ?: session
        showShareCategoryDialog(fullSession.doubts, fullSession.title)
    }

    private fun showShareCategoryDialog(allItems: List<DoubtItem>, title: String) {
        val screenshots = allItems.filter { !it.imagePath.isNullOrBlank() }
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
            .setTitle("Share All • $title")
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
                shareScreenshotItems(selected, title)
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
        showMoveItemsDialog(
            items = listOf(item),
            sourceSessionKey = null,
            sourceDateIso = item.dateIso,
            sourceSessionId = item.sessionId
        )
    }

    private fun showMoveItemsDialog(
        items: List<DoubtItem>,
        sourceSessionKey: String?,
        sourceDateIso: String?,
        sourceSessionId: String?,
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
            Toast.makeText(this, "No other sessions to move into", Toast.LENGTH_SHORT).show()
            return
        }

        val title = if (items.size == 1) "Move to Session" else "Move ${items.size} items to Session"
        val labels = targets.map { it.displayLabel }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setItems(labels) { _, which ->
                val target = targets[which]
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
                    val msg = if (movedCount == 1) {
                        "Moved to ${target.displayLabel}"
                    } else {
                        "Moved $movedCount items to ${target.displayLabel}"
                    }
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                    onMoved?.invoke()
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

    private fun showAddNoteToSessionDialog(session: SessionGroup) {
        val dialogBinding = DialogEditDoubtBinding.inflate(layoutInflater)
        dialogBinding.layoutEditScreenshotHeader.visibility = View.GONE
        dialogBinding.tilEditContent.hint = "Doubt details"
        dialogBinding.chipGroupEditCategory.check(R.id.chipEditCatNote)
        val activeTags = mutableListOf<String>()
        wireSectionAndQNumberBar(dialogBinding)
        wireTagEditor(
            chipGroupActive = dialogBinding.chipGroupEditActiveTags,
            chipGroupPresets = dialogBinding.chipGroupEditPresetTags,
            etNewTag = dialogBinding.etEditNewTag,
            btnAddTag = dialogBinding.btnAddEditTag,
            activeTags = activeTags
        )

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Add Note • ${session.title}")
            .setView(dialogBinding.root)
            .setPositiveButton("Add") { _, _ ->
                val title = dialogBinding.etEditTitle.text?.toString()?.trim().orEmpty()
                val content = dialogBinding.etEditContent.text?.toString()?.trim().orEmpty()
                if (title.isEmpty() && content.isEmpty()) {
                    Toast.makeText(this, "Enter a title or note first", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val pendingTag = dialogBinding.etEditNewTag.text?.toString().orEmpty()
                if (pendingTag.isNotBlank()) {
                    addNormalizedTag(activeTags, pendingTag)
                }
                val category = when (dialogBinding.chipGroupEditCategory.checkedChipId) {
                    R.id.chipEditCatOr -> DoubtItem.CATEGORY_SKIPPED_OR
                    R.id.chipEditCatDoubt -> DoubtItem.CATEGORY_DOUBT
                    else -> DoubtItem.CATEGORY_NOTE
                }
                val subject = when (dialogBinding.chipGroupEditSubject.checkedChipId) {
                    R.id.chipEditMath -> "Math"
                    R.id.chipEditScience -> "Science"
                    R.id.chipEditSst -> "SST"
                    R.id.chipEditEnglish -> "English"
                    R.id.chipEditOther -> "Other"
                    else -> ""
                }
                repository.addItemToSpecificSession(
                    rawTitle = title,
                    content = content,
                    subject = subject,
                    category = category,
                    tags = activeTags,
                    imagePath = null,
                    targetDateIso = session.dateIso,
                    targetSessionId = session.sessionId,
                    targetSessionLabel = session.rawLabel,
                    targetStartMillis = session.startMillis,
                    targetEndMillis = session.endMillis,
                    isSolved = dialogBinding.switchEditResolved.isChecked
                )
                Toast.makeText(this, "Added note to ${session.title}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .create()

        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )
        dialog.setOnShowListener {
            dialogBinding.etEditContent.requestFocus()
            dialogBinding.etEditContent.post {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(dialogBinding.etEditContent, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        dialog.show()
    }

    private fun showBulkTagDialog(
        items: List<DoubtItem>,
        titleLabel: String,
        onApplied: (() -> Unit)? = null
    ) {
        if (items.isEmpty()) return
        val singleItem = items.singleOrNull()
        val dialogBinding = DialogBulkTagBinding.inflate(layoutInflater)
        dialogBinding.tvBulkTagSubtitle.text = if (singleItem != null) {
            "Update category, subject, or tags for \"$titleLabel\""
        } else {
            "Applying to ${items.size} items in \"$titleLabel\""
        }

        if (singleItem != null) {
            val catId = when (singleItem.category) {
                DoubtItem.CATEGORY_SKIPPED_OR -> R.id.chipBulkCatOr
                DoubtItem.CATEGORY_DOUBT -> R.id.chipBulkCatDoubt
                else -> R.id.chipBulkCatNote
            }
            dialogBinding.chipGroupBulkCategory.check(catId)
            dialogBinding.chipBulkCatKeep.visibility = View.GONE

            val subId = when (singleItem.subject) {
                "Math" -> R.id.chipBulkSubMath
                "Science" -> R.id.chipBulkSubScience
                "SST" -> R.id.chipBulkSubSst
                "English" -> R.id.chipBulkSubEnglish
                "Other" -> R.id.chipBulkSubOther
                else -> R.id.chipBulkSubClear
            }
            dialogBinding.chipGroupBulkSubject.check(subId)
            dialogBinding.chipBulkSubKeep.visibility = View.GONE
        }

        val tagsToAdd = mutableListOf<String>()
        wireTagEditor(
            chipGroupActive = dialogBinding.chipGroupBulkAddTags,
            chipGroupPresets = dialogBinding.chipGroupBulkPresetTags,
            etNewTag = dialogBinding.etBulkNewTag,
            btnAddTag = dialogBinding.btnBulkAddTag,
            activeTags = tagsToAdd
        )

        val existingTags = items.flatMap { it.tags }
            .distinctBy { it.lowercase() }
            .sortedBy { it.lowercase() }
        val tagsToRemove = mutableSetOf<String>()
        if (existingTags.isNotEmpty()) {
            dialogBinding.layoutBulkRemoveTags.visibility = View.VISIBLE
            for (tag in existingTags) {
                val chip = Chip(this).apply {
                    text = tag
                    isCheckable = true
                    setChipBackgroundColorResource(R.color.chip_filter_bg)
                    setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.chip_filter_text))
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) tagsToRemove.add(tag) else tagsToRemove.remove(tag)
                    }
                }
                dialogBinding.chipGroupBulkRemoveTags.addView(chip)
            }
        }

        MaterialAlertDialogBuilder(this)
            .setTitle(if (singleItem != null) "Category & Tags" else "Tag / Category All")
            .setView(dialogBinding.root)
            .setPositiveButton("Apply") { _, _ ->
                val pendingTag = dialogBinding.etBulkNewTag.text?.toString().orEmpty()
                if (pendingTag.isNotBlank()) {
                    addNormalizedTag(tagsToAdd, pendingTag)
                }
                val newCategory = when (dialogBinding.chipGroupBulkCategory.checkedChipId) {
                    R.id.chipBulkCatOr -> DoubtItem.CATEGORY_SKIPPED_OR
                    R.id.chipBulkCatDoubt -> DoubtItem.CATEGORY_DOUBT
                    R.id.chipBulkCatNote -> DoubtItem.CATEGORY_NOTE
                    else -> null
                }
                val newSubject = when (dialogBinding.chipGroupBulkSubject.checkedChipId) {
                    R.id.chipBulkSubMath -> "Math"
                    R.id.chipBulkSubScience -> "Science"
                    R.id.chipBulkSubSst -> "SST"
                    R.id.chipBulkSubEnglish -> "English"
                    R.id.chipBulkSubOther -> "Other"
                    R.id.chipBulkSubClear -> ""
                    else -> null
                }
                val updated = repository.bulkUpdateMeta(
                    ids = items.map { it.id }.toSet(),
                    category = newCategory,
                    subject = newSubject,
                    addTags = tagsToAdd,
                    removeTags = tagsToRemove.toList()
                )
                Toast.makeText(
                    this,
                    if (updated > 0) "Updated $updated item(s)" else "No changes made",
                    Toast.LENGTH_SHORT
                ).show()
                onApplied?.invoke()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showEditDialog(item: DoubtItem, focusDoubtNote: Boolean = false) {
        val dialogBinding = DialogEditDoubtBinding.inflate(layoutInflater)
        val initialTitle = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
        dialogBinding.etEditTitle.setText(initialTitle)
        dialogBinding.etEditContent.setText(item.content)
        dialogBinding.switchEditResolved.isChecked = item.isEffectivelySolved

        val initialCatChip = when (item.category) {
            DoubtItem.CATEGORY_SKIPPED_OR -> R.id.chipEditCatOr
            DoubtItem.CATEGORY_DOUBT -> R.id.chipEditCatDoubt
            else -> R.id.chipEditCatNote
        }
        dialogBinding.chipGroupEditCategory.check(initialCatChip)

        // Sync trailing "• OR" / "• DOUBT" suffix live when category chip changes
        dialogBinding.chipGroupEditCategory.setOnCheckedStateChangeListener { _, checkedIds ->
            val cat = when (checkedIds.firstOrNull()) {
                R.id.chipEditCatOr -> DoubtItem.CATEGORY_SKIPPED_OR
                R.id.chipEditCatDoubt -> DoubtItem.CATEGORY_DOUBT
                else -> DoubtItem.CATEGORY_NOTE
            }
            val current = dialogBinding.etEditTitle.text?.toString().orEmpty()
            val synced = DoubtItem.syncCategorySuffix(current, cat)
            if (synced != current) {
                dialogBinding.etEditTitle.setText(synced)
                dialogBinding.etEditTitle.setSelection(synced.length)
            }
        }

        wireSectionAndQNumberBar(dialogBinding)

        val activeTags = item.tags.toMutableList()
        wireTagEditor(
            chipGroupActive = dialogBinding.chipGroupEditActiveTags,
            chipGroupPresets = dialogBinding.chipGroupEditPresetTags,
            etNewTag = dialogBinding.etEditNewTag,
            btnAddTag = dialogBinding.btnAddEditTag,
            activeTags = activeTags
        )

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
                val newCategory = when (dialogBinding.chipGroupEditCategory.checkedChipId) {
                    R.id.chipEditCatOr -> DoubtItem.CATEGORY_SKIPPED_OR
                    R.id.chipEditCatDoubt -> DoubtItem.CATEGORY_DOUBT
                    else -> DoubtItem.CATEGORY_NOTE
                }
                val rawTitle = dialogBinding.etEditTitle.text?.toString()?.trim().orEmpty()
                    .ifEmpty { initialTitle }
                val newTitle = DoubtItem.syncCategorySuffix(rawTitle, newCategory)
                val newContent = dialogBinding.etEditContent.text?.toString()?.trim().orEmpty()
                val newSubject = when (dialogBinding.chipGroupEditSubject.checkedChipId) {
                    R.id.chipEditMath -> "Math"
                    R.id.chipEditScience -> "Science"
                    R.id.chipEditSst -> "SST"
                    R.id.chipEditEnglish -> "English"
                    R.id.chipEditOther -> "Other"
                    else -> ""
                }
                val pendingTag = dialogBinding.etEditNewTag.text?.toString().orEmpty()
                if (pendingTag.isNotBlank()) {
                    addNormalizedTag(activeTags, pendingTag)
                }
                val solved = dialogBinding.switchEditResolved.isChecked
                repository.updateDoubt(
                    item.copy(
                        title = newTitle,
                        questionLabel = if (item.questionLabel != null || !item.imagePath.isNullOrBlank()) newTitle else null,
                        content = newContent,
                        subject = newSubject,
                        category = newCategory,
                        tags = DoubtItem.normalizeTags(activeTags),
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

    private fun wireSectionAndQNumberBar(dialogBinding: DialogEditDoubtBinding) {
        val secRegex = Regex("\\bSec\\s+[A-D]\\b", RegexOption.IGNORE_CASE)
        val qRegex = Regex("(?:\\bQ\\s*\\d+\\b|#\\d+)", RegexOption.IGNORE_CASE)
        val trailingCatRegex = Regex("(\\s*•\\s*(?:OR|DOUBT|NOTE)\\s*)$", RegexOption.IGNORE_CASE)

        val applySection: (String) -> Unit = { secLabel ->
            val current = dialogBinding.etEditTitle.text?.toString().orEmpty().trim()
            val next = if (secRegex.containsMatchIn(current)) {
                current.replaceFirst(secRegex, secLabel)
            } else {
                val trailingMatch = trailingCatRegex.find(current)
                if (trailingMatch != null) {
                    val head = current.removeSuffix(trailingMatch.value).trim()
                    if (head.isEmpty()) "$secLabel${trailingMatch.value}" else "$head • $secLabel${trailingMatch.value}"
                } else if (current.isEmpty()) {
                    secLabel
                } else {
                    "$secLabel • $current"
                }
            }
            dialogBinding.etEditTitle.setText(next)
            dialogBinding.etEditTitle.setSelection(next.length)
        }

        dialogBinding.chipEditSecA.setOnClickListener { applySection("Sec A") }
        dialogBinding.chipEditSecB.setOnClickListener { applySection("Sec B") }
        dialogBinding.chipEditSecC.setOnClickListener { applySection("Sec C") }
        dialogBinding.chipEditSecD.setOnClickListener { applySection("Sec D") }

        val applyQNumber: () -> Unit = {
            val digits = dialogBinding.etEditQNumber.text?.toString()?.trim().orEmpty()
            if (digits.isNotEmpty()) {
                val qToken = "Q$digits"
                val current = dialogBinding.etEditTitle.text?.toString().orEmpty().trim()
                val next = if (qRegex.containsMatchIn(current)) {
                    current.replaceFirst(qRegex, qToken)
                } else {
                    val trailingMatch = trailingCatRegex.find(current)
                    if (trailingMatch != null) {
                        val head = current.removeSuffix(trailingMatch.value).trim()
                        if (head.isEmpty()) "$qToken${trailingMatch.value}" else "$head • $qToken${trailingMatch.value}"
                    } else if (current.isEmpty()) {
                        qToken
                    } else {
                        "$current • $qToken"
                    }
                }
                dialogBinding.etEditTitle.setText(next)
                dialogBinding.etEditTitle.setSelection(next.length)
                dialogBinding.etEditQNumber.setText("")
            }
        }
        dialogBinding.btnApplyEditQNumber.setOnClickListener { applyQNumber() }
        dialogBinding.etEditQNumber.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                applyQNumber()
                true
            } else {
                false
            }
        }
    }

    private fun wireTagEditor(
        chipGroupActive: com.google.android.material.chip.ChipGroup,
        chipGroupPresets: com.google.android.material.chip.ChipGroup,
        etNewTag: com.google.android.material.textfield.TextInputEditText,
        btnAddTag: View,
        activeTags: MutableList<String>
    ) {
        lateinit var renderActive: () -> Unit
        renderActive = {
            chipGroupActive.removeAllViews()
            for (tag in activeTags) {
                val chip = Chip(this).apply {
                    text = tag
                    isCloseIconVisible = true
                    setChipBackgroundColorResource(R.color.primary_container)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.on_primary_container))
                    closeIconTint = ContextCompat.getColorStateList(this@MainActivity, R.color.on_primary_container)
                    setOnCloseIconClickListener {
                        activeTags.removeAll { it.equals(tag, ignoreCase = true) }
                        renderActive()
                    }
                }
                chipGroupActive.addView(chip)
            }
        }

        val submitNewTag: () -> Unit = {
            val raw = etNewTag.text?.toString().orEmpty()
            if (raw.isNotBlank()) {
                val added = addNormalizedTag(activeTags, raw)
                if (added) {
                    etNewTag.setText("")
                    renderActive()
                } else if (activeTags.size >= DoubtItem.MAX_TAGS) {
                    Toast.makeText(this, "Up to ${DoubtItem.MAX_TAGS} tags per item", Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnAddTag.setOnClickListener { submitNewTag() }
        etNewTag.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitNewTag()
                true
            } else {
                false
            }
        }

        chipGroupPresets.removeAllViews()
        for (preset in DoubtItem.PRESET_TAGS) {
            val chip = Chip(this).apply {
                text = preset
                isCheckable = false
                setChipBackgroundColorResource(R.color.chip_bg)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                setOnClickListener {
                    val exists = activeTags.any { it.equals(preset, ignoreCase = true) }
                    if (exists) {
                        activeTags.removeAll { it.equals(preset, ignoreCase = true) }
                    } else if (!addNormalizedTag(activeTags, preset)) {
                        Toast.makeText(
                            this@MainActivity,
                            "Up to ${DoubtItem.MAX_TAGS} tags per item",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    renderActive()
                    MotionTokens.popView(this, 0.92f)
                }
            }
            chipGroupPresets.addView(chip)
        }
        renderActive()
    }

    private fun addNormalizedTag(target: MutableList<String>, raw: String): Boolean {
        val clean = DoubtItem.normalizeTag(raw)
        if (clean.isEmpty()) return false
        if (target.any { it.equals(clean, ignoreCase = true) }) return false
        if (target.size >= DoubtItem.MAX_TAGS) return false
        target.add(clean)
        return true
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

        private const val MAX_IMPORT_DIM_PX = 2048
        private const val IMPORT_JPEG_QUALITY = 80

        private const val STATE_TAB = "state_tab"
        private const val STATE_FILTER = "state_filter"
        private const val STATE_VAULT_FILTER = "state_vault_filter"
        private const val STATE_VAULT_SUBJECT_ID = "state_vault_subject_id"
        private const val STATE_VAULT_CHAPTER_ID = "state_vault_chapter_id"
        private const val STATE_SEARCH_QUERY = "state_search_query"
        private const val STATE_SEARCH_EXPANDED = "state_search_expanded"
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
    }
}
