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
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.DoubtRepository.DoubtFilter
import com.romit.doubtbubble.data.DoubtRepository.SessionGroup
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.data.VaultRepository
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

    private enum class MainTab {
        RECENT,
        VAULT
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

    private var currentTab: MainTab = MainTab.RECENT
    private var currentFilter: DoubtFilter = DoubtFilter.ALL
    private var currentVaultFilter: DoubtFilter = DoubtFilter.ALL
    private var searchQuery: String = ""
    private var isSearchExpanded = false

    private var selectedVaultSubjectId: String? = null
    private var selectedVaultChapterId: String? = null

    private var pendingStartAfterPermissions = false
    private var pendingProjectionOnly = false
    private var openedForProjectionOnly = false
    private var openedForVaultPicker = false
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
        }

        setupAdaptersAndLists()
        setupTopBarAndSearch()
        setupSegmentedSwitch()
        setupFilterChips()
        setupVaultChrome()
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
            onClearSession = { session -> confirmClearSession(session) },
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
            }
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
            onClearSession = {},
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
            vaultActionLabel = "Move"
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
            binding.fabVaultAdd.visibility = View.VISIBLE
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
                    VaultDialogs.showAddVaultNoteDialog(this, repository, subject, chapter)
                }
            }
        }
    }

    private fun navigateVaultUp(): Boolean {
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
                if (isSearchExpanded) {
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
        recentAdapter.shutdown()
        vaultItemsAdapter.shutdown()
        super.onDestroy()
    }

    private fun refreshAllViews() {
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
                binding.scrollVaultFilters.visibility = View.GONE
                binding.fabVaultAdd.text = "New Chapter"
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
                binding.scrollVaultFilters.visibility = View.VISIBLE
                binding.fabVaultAdd.text = "Add Note"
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
        val targets = mutableListOf<MoveTarget>()
        val seenKeys = mutableSetOf<String>()
        val active = sessionPrefs.getActiveSession()

        if (active != null && item.sessionId != active.id) {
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
        const val EXTRA_VAULT_ITEM_ID = "extra_vault_item_id"

        private const val STATE_TAB = "state_tab"
        private const val STATE_FILTER = "state_filter"
        private const val STATE_VAULT_FILTER = "state_vault_filter"
        private const val STATE_VAULT_SUBJECT_ID = "state_vault_subject_id"
        private const val STATE_VAULT_CHAPTER_ID = "state_vault_chapter_id"
        private const val STATE_SEARCH_QUERY = "state_search_query"
        private const val STATE_SEARCH_EXPANDED = "state_search_expanded"
    }
}