package com.romit.doubtbubble.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.dynamicanimation.animation.DynamicAnimation
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.VaultRepository
import com.romit.doubtbubble.databinding.ActivityReviseBinding
import com.romit.doubtbubble.model.DoubtItem
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Active-recall flashcard review screen for any Vault Chapter or Subject.
 * Features: 3D tilt + specular sheen drag cards, tap/hold-to-reveal answer curtain,
 * confetti bursts on "Got It!", and re-queueing on "Still Stuck".
 */
class ReviseActivity : AppCompatActivity() {

    private lateinit var binding: ActivityReviseBinding
    private lateinit var repository: DoubtRepository
    private lateinit var vaultRepo: VaultRepository
    private lateinit var activePalette: AppThemeManager.Palette
    private var activeSubjectTint: AppThemeManager.SubjectTint? = null

    private val imageExecutor = Executors.newSingleThreadExecutor()
    private var currentBitmap: Bitmap? = null

    private val initialItems = mutableListOf<DoubtItem>()
    private val queue = ArrayDeque<DoubtItem>()
    private var masteredCount = 0
    private var totalUniqueCount = 0
    private var previousMasteredDisplay = 0
    private enum class DrawerMode {
        DOUBT_NOTE,
        SOLUTION
    }

    private var isAnswerRevealed = false
    private var isPeeking = false
    private var activeDrawerMode: DrawerMode? = null
    private var isDrawerEditing = false
    private var drawerOriginalText = ""
    private var drawerEditorController: RichTextEditorController? = null
    private var hasCelebratedComplete = false
    private val uiHandler = Handler(Looper.getMainLooper())
    private var peekRunnable: Runnable? = null
    private var downRawX = 0f
    private var downRawY = 0f
    private var downTimeMs = 0L
    private var touchSlop = 0

    private val repoListener: () -> Unit = {
        refreshCurrentCardMetadata()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReviseBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = DoubtRepository.getInstance(this)
        vaultRepo = VaultRepository.getInstance(this)
        activePalette = AppThemeManager.palette(this)
        AppThemeManager.applyWindowChrome(this, activePalette)

        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Revise" }
        val chapterId = intent.getStringExtra(EXTRA_CHAPTER_ID)
        val subjectId = intent.getStringExtra(EXTRA_SUBJECT_ID)
        val unsolvedOnly = intent.getBooleanExtra(EXTRA_UNSOLVED_ONLY, false)
        val reviseAllVaulted = intent.getBooleanExtra(EXTRA_REVISE_ALL_VAULTED, false)

        val resolvedSubject = subjectId?.let { vaultRepo.getSubjectById(it) }
            ?: chapterId?.let { vaultRepo.getChapterById(it)?.subjectId }?.let { vaultRepo.getSubjectById(it) }
        activeSubjectTint = resolvedSubject?.let {
            AppThemeManager.resolveSubjectTint(it.name, it.colorHex, activePalette)
        }
        applyThemePalette()

        binding.tvReviseTitle.text = title
        binding.tvReviseSubtitle.text = if (unsolvedOnly || reviseAllVaulted) "Unsolved Active Recall" else "Active Recall"
        binding.tvReviseCounter.setTextColor(activeSubjectTint?.color ?: activePalette.primary)
        binding.tvReviseCounter.setTextSizeSp(13.5f)

        val rawLoaded = when {
            reviseAllVaulted -> repository.getAllUnsolvedVaultedDoubts()
            !chapterId.isNullOrBlank() -> {
                val subtreeIds = vaultRepo.getDescendantChapterIds(chapterId, includeSelf = true)
                    .ifEmpty { setOf(chapterId) }
                repository.getDoubtsForVaultChapterIds(subtreeIds, unsolvedOnly)
            }
            !subjectId.isNullOrBlank() -> repository.getDoubtsForVaultSubject(subjectId, unsolvedOnly)
            else -> emptyList()
        }

        // Parent folders (aggregating child subfolders) exclude "copy"-tagged items so duplicates
        // never mix into parent Active Recall. Leaf folders include all of their own items.
        val isParentQueue = when {
            reviseAllVaulted -> true
            !chapterId.isNullOrBlank() -> {
                val ch = vaultRepo.getChapterById(chapterId)
                ch != null && vaultRepo.getChildChapters(ch.subjectId, ch.id).isNotEmpty()
            }
            !subjectId.isNullOrBlank() -> {
                vaultRepo.getChildChapters(subjectId, parentChapterId = null).isNotEmpty()
            }
            else -> false
        }
        val skippedCopiedCount: Int
        val loaded = if (isParentQueue) {
            val filtered = rawLoaded.filterNot { it.isCopy }
            skippedCopiedCount = rawLoaded.size - filtered.size
            filtered
        } else {
            skippedCopiedCount = 0
            rawLoaded
        }

        touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        syncAnswerContentInteractivity()
        setupControls()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isDrawerEditing -> requestCancelDrawerEdit()
                    activeDrawerMode != null -> closeDrawer(animate = true)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        if (savedInstanceState != null) {
            val savedIds = savedInstanceState.getStringArrayList(STATE_REMAINING_IDS)
            if (savedIds != null) {
                val savedInitialIds = savedInstanceState.getStringArrayList(STATE_INITIAL_IDS)
                val restoredInitial = if (!savedInitialIds.isNullOrEmpty()) {
                    savedInitialIds.mapNotNull { id -> repository.getDoubtById(id) }
                } else {
                    loaded
                }
                initialItems.clear()
                initialItems.addAll(restoredInitial)
                if (initialItems.isEmpty()) {
                    finish()
                    return
                }
                val restoredQueue = savedIds.mapNotNull { id -> repository.getDoubtById(id) }
                queue.clear()
                queue.addAll(restoredQueue)
                masteredCount = savedInstanceState.getInt(STATE_MASTERED_COUNT, 0)
                totalUniqueCount = savedInstanceState.getInt(STATE_TOTAL_COUNT, initialItems.size)
                    .coerceAtLeast(restoredQueue.size)
                previousMasteredDisplay = masteredCount
                hasCelebratedComplete = savedInstanceState.getBoolean(STATE_CELEBRATED_COMPLETE, false)
                val restoredRevealed = savedInstanceState.getBoolean(STATE_ANSWER_REVEALED, false)
                binding.layoutReviseComplete.visibility = View.GONE
                binding.layoutReviseDeck.visibility = View.VISIBLE
                binding.layoutReviseActions.visibility = View.VISIBLE
                if (queue.isEmpty()) {
                    showCompletionSummary(allowConfetti = !hasCelebratedComplete)
                } else {
                    showCurrentCard(animateEntrance = false)
                    if (restoredRevealed) {
                        isAnswerRevealed = true
                        setCurtainVisible(visible = false, animate = false)
                    }
                }
                return
            }
        }

        if (loaded.isEmpty()) {
            val msg = when {
                skippedCopiedCount > 0 -> {
                    val word = if (skippedCopiedCount == 1) "item" else "items"
                    "Skipped $skippedCopiedCount copied $word — open folder directly to play"
                }
                unsolvedOnly -> "All questions are already solved!"
                else -> "No items to revise yet"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        if (skippedCopiedCount > 0) {
            val word = if (skippedCopiedCount == 1) "item" else "items"
            Toast.makeText(this, "Skipped $skippedCopiedCount copied $word", Toast.LENGTH_SHORT).show()
        }

        initialItems.addAll(loaded)
        totalUniqueCount = initialItems.size
        startDeck()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(STATE_INITIAL_IDS, ArrayList(initialItems.map { it.id }))
        outState.putStringArrayList(STATE_REMAINING_IDS, ArrayList(queue.map { it.id }))
        outState.putInt(STATE_MASTERED_COUNT, masteredCount)
        outState.putInt(STATE_TOTAL_COUNT, totalUniqueCount)
        outState.putBoolean(STATE_ANSWER_REVEALED, isAnswerRevealed)
        outState.putBoolean(STATE_CELEBRATED_COMPLETE, hasCelebratedComplete)
    }

    override fun onStart() {
        super.onStart()
        repository.addListener(repoListener)
    }

    override fun onStop() {
        super.onStop()
        repository.removeListener(repoListener)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        binding.btnReviseClose.setOnClickListener { finish() }
        binding.btnReviseDone.setOnClickListener { finish() }
        MotionTokens.attachPressFeedback(binding.btnReviseStuck, 0.96f, haptic = true)
        MotionTokens.attachPressFeedback(binding.btnReviseGotIt, 0.96f, haptic = true)
        MotionTokens.attachPressFeedback(binding.btnReviseAgain, 0.96f, haptic = true)
        MotionTokens.attachPressFeedback(binding.btnReviseDone, 0.96f, haptic = true)
        binding.btnReviseAgain.setOnClickListener {
            // Reload fresh items so notes/solved states stay current
            val refreshed = initialItems.mapNotNull { repository.getDoubtById(it.id) }
            if (refreshed.isNotEmpty()) {
                initialItems.clear()
                initialItems.addAll(refreshed)
                totalUniqueCount = initialItems.size
            }
            startDeck()
        }

        binding.reviseCard.onSwipeGotIt = { handleGotIt() }
        binding.reviseCard.onSwipeStuck = { handleStillStuck() }

        binding.btnReviseStuck.setOnClickListener {
            MotionTokens.popView(it, 0.93f)
            binding.reviseCard.launchOut(toRight = false)
        }
        binding.btnReviseGotIt.setOnClickListener {
            MotionTokens.popView(it, 0.93f)
            binding.reviseCard.launchOut(toRight = true)
        }

        // Delayed peek (~120ms) prevents horizontal card swipes starting on the reveal area from flashing the answer.
        // Attached to both the curtain and container so taps/holds anywhere over the hidden note reveal reliably.
        val revealTouchListener = View.OnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downTimeMs = event.eventTime
                    downRawX = event.rawX
                    downRawY = event.rawY
                    cancelPeekTimer()
                    if (!isAnswerRevealed) {
                        val task = Runnable {
                            peekRunnable = null
                            if (!isAnswerRevealed) {
                                isPeeking = true
                                setCurtainVisible(visible = false, animate = true)
                            }
                        }
                        peekRunnable = task
                        uiHandler.postDelayed(task, PEEK_HOLD_DELAY_MS)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = kotlin.math.abs(event.rawX - downRawX)
                    val dy = kotlin.math.abs(event.rawY - downRawY)
                    if (dx > touchSlop || dy > touchSlop) {
                        cancelPeekTimer()
                        if (isPeeking && !isAnswerRevealed) {
                            isPeeking = false
                            setCurtainVisible(visible = true, animate = true)
                        }
                    }
                    false
                }
                MotionEvent.ACTION_UP -> {
                    cancelPeekTimer()
                    val elapsed = event.eventTime - downTimeMs
                    val moved = kotlin.math.hypot(
                        (event.rawX - downRawX).toDouble(),
                        (event.rawY - downRawY).toDouble()
                    ) > touchSlop
                    if (isPeeking) {
                        isPeeking = false
                        if (elapsed < 260L && !moved) {
                            isAnswerRevealed = true
                            setCurtainVisible(visible = false, animate = true)
                        } else {
                            setCurtainVisible(visible = true, animate = true)
                        }
                    } else if (elapsed < 260L && !moved) {
                        isAnswerRevealed = !isAnswerRevealed
                        setCurtainVisible(visible = !isAnswerRevealed, animate = true)
                    }
                    v.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelPeekTimer()
                    if (isPeeking && !isAnswerRevealed) {
                        isPeeking = false
                        setCurtainVisible(visible = true, animate = true)
                    }
                    true
                }
                else -> false
            }
        }
        binding.layoutReviseRevealArea.setOnTouchListener(revealTouchListener)
        binding.layoutReviseCurtain.setOnTouchListener(revealTouchListener)

        binding.btnReviseHideNote.setOnClickListener {
            cancelPeekTimer()
            isPeeking = false
            isAnswerRevealed = false
            setCurtainVisible(visible = true, animate = true)
        }

        binding.btnReviseExpandNote.setOnClickListener {
            if (!isAnswerRevealed) return@setOnClickListener
            val current = queue.firstOrNull() ?: return@setOnClickListener
            openDrawer(DrawerMode.DOUBT_NOTE, startInEdit = current.content.isBlank())
        }

        binding.tvReviseAnswerContent.setOnClickListener {
            if (!isAnswerRevealed) {
                isAnswerRevealed = true
                setCurtainVisible(visible = false, animate = true)
            } else {
                val current = queue.firstOrNull() ?: return@setOnClickListener
                openDrawer(DrawerMode.DOUBT_NOTE, startInEdit = current.content.isBlank())
            }
        }

        binding.btnReviseSolutionPill.setOnClickListener {
            MotionTokens.popView(it, 0.96f)
            val current = queue.firstOrNull() ?: return@setOnClickListener
            openDrawer(DrawerMode.SOLUTION, startInEdit = current.solutionText.isBlank())
        }

        binding.btnReviseDrawerCollapse.setOnClickListener {
            if (isDrawerEditing) {
                requestCancelDrawerEdit()
            } else {
                closeDrawer(animate = true)
            }
        }

        binding.btnReviseDrawerHide.setOnClickListener {
            closeDrawer(animate = true)
            cancelPeekTimer()
            isPeeking = false
            isAnswerRevealed = false
            setCurtainVisible(visible = true, animate = true)
        }

        binding.btnReviseDrawerEdit.setOnClickListener {
            val mode = activeDrawerMode ?: return@setOnClickListener
            enterDrawerEditMode(mode)
        }

        binding.layoutReviseDrawerEmpty.setOnClickListener {
            val mode = activeDrawerMode ?: return@setOnClickListener
            enterDrawerEditMode(mode)
        }

        binding.btnReviseDrawerCancel.setOnClickListener {
            requestCancelDrawerEdit()
        }

        binding.btnReviseDrawerSave.setOnClickListener {
            saveDrawerEdit()
        }

        val editor = RichTextEditorController.attach(binding.etReviseDrawerInput, activePalette.isDark)
        editor.setActiveStyleListener {
            binding.symbolsStripRevise.refreshActiveStates()
        }
        drawerEditorController = editor
        binding.symbolsStripRevise.attachTarget(binding.etReviseDrawerInput)

        binding.cardReviseThumb.setOnClickListener { thumb ->
            val current = queue.firstOrNull() ?: return@setOnClickListener
            val loc = IntArray(2)
            thumb.getLocationOnScreen(loc)
            val rect = Rect(loc[0], loc[1], loc[0] + thumb.width, loc[1] + thumb.height)
            ImageViewerDialog.show(
                context = this,
                item = current,
                sourceRect = rect,
                onEditClick = { target ->
                    DoubtEditorDialogs.showEditDialog(
                        activity = this,
                        repository = repository,
                        dialogThumbExecutor = imageExecutor,
                        item = target,
                        focusDoubtNote = true
                    ) { shareItem(it) }
                },
                onImageRotated = { rotatedPath ->
                    refreshCurrentCardMetadata()
                    val active = queue.firstOrNull()
                    if (active?.imagePath == rotatedPath) {
                        binding.ivReviseThumb.tag = rotatedPath
                        loadCardImageAsync(rotatedPath)
                    }
                },
                onShareClick = { shareItem(it) }
            )
        }
    }

    private fun refreshCurrentCardMetadata() {
        val current = queue.firstOrNull() ?: return
        val fresh = repository.getDoubtById(current.id) ?: return
        if (fresh == current) return
        queue.removeFirst()
        queue.addFirst(fresh)
        val idx = initialItems.indexOfFirst { it.id == fresh.id }
        if (idx >= 0) initialItems[idx] = fresh
        bindCardMetadata(fresh)
    }

    private fun startDeck() {
        queue.clear()
        queue.addAll(initialItems)
        masteredCount = 0
        previousMasteredDisplay = 0
        hasCelebratedComplete = false
        binding.layoutReviseComplete.visibility = View.GONE
        binding.layoutReviseDeck.visibility = View.VISIBLE
        binding.layoutReviseActions.visibility = View.VISIBLE
        showCurrentCard(animateEntrance = false)
    }

    private fun showCurrentCard(animateEntrance: Boolean) {
        val current = queue.firstOrNull()
        if (current == null) {
            showCompletionSummary()
            return
        }

        closeDrawer(animate = false)
        isAnswerRevealed = false
        isPeeking = false
        setCurtainVisible(visible = true, animate = false)
        binding.reviseCard.resetPosition(animated = false)

        updateProgressUi()
        bindCardMetadata(current)

        val imgPath = current.imagePath?.takeIf { it.isNotBlank() }
        if (imgPath != null && File(imgPath).exists()) {
            binding.cardReviseThumb.visibility = View.VISIBLE
            binding.tvReviseNoImagePrompt.visibility = View.GONE
            binding.ivReviseThumb.tag = imgPath
            loadCardImageAsync(imgPath)
        } else {
            clearCurrentBitmap()
            binding.cardReviseThumb.visibility = View.GONE
            binding.tvReviseNoImagePrompt.visibility = View.VISIBLE
        }

        if (animateEntrance) {
            binding.reviseCard.animateEntrance()
        }
    }

    private fun bindCardMetadata(current: DoubtItem) {
        val label = current.questionLabel?.takeIf { it.isNotBlank() } ?: current.title
        binding.tvReviseQuestionTitle.text = label

        val originParts = mutableListOf<String>()
        val breadcrumb = vaultRepo.formatBreadcrumbPath(current.vaultSubjectId, current.vaultChapterId)
        if (breadcrumb.isNotBlank()) originParts.add(breadcrumb)
        if (current.sessionLabel.isNotBlank()) originParts.add(current.sessionLabel)
        binding.tvReviseOrigin.text = originParts.joinToString(" • ").ifBlank { current.dateIso }

        val p = activePalette
        when (current.category) {
            DoubtItem.CATEGORY_SKIPPED_OR -> {
                binding.tvReviseCategoryBadge.text = "OR"
                binding.tvReviseCategoryBadge.background = AppThemeManager.pillDrawable(p.orBg)
                binding.tvReviseCategoryBadge.setTextColor(p.orText)
            }
            DoubtItem.CATEGORY_DOUBT -> {
                binding.tvReviseCategoryBadge.text = "DOUBT"
                binding.tvReviseCategoryBadge.background = AppThemeManager.pillDrawable(p.doubtBg)
                binding.tvReviseCategoryBadge.setTextColor(p.doubtText)
            }
            else -> {
                binding.tvReviseCategoryBadge.text = getString(R.string.category_note)
                binding.tvReviseCategoryBadge.background = AppThemeManager.pillDrawable(p.noteBg)
                binding.tvReviseCategoryBadge.setTextColor(p.noteText)
            }
        }

        if (current.tags.isNotEmpty()) {
            binding.tvReviseTags.visibility = View.VISIBLE
            binding.tvReviseTags.background = AppThemeManager.pillDrawable(p.chipBg)
            binding.tvReviseTags.setTextColor(p.textSecondary)
            binding.tvReviseTags.text = current.tags.joinToString(" • ")
        } else {
            binding.tvReviseTags.visibility = View.GONE
        }

        val note = current.content.trim()
        binding.tvReviseNoteStatus.text = if (current.isEffectivelySolved) {
            "DOUBT NOTE • SOLVED"
        } else {
            "DOUBT NOTE"
        }
        binding.tvReviseAnswerContent.text = if (note.isBlank()) {
            "(No attached note — try solving mentally and swipe Got It once done.)"
        } else {
            SolutionTextFormatter.format(note, darkSurface = p.isDark)
        }

        val hasSolution = current.solutionText.isNotBlank()
        binding.btnReviseSolutionPill.background = AppThemeManager.pillDrawable(
            if (hasSolution) p.noteBg else p.surfaceLow
        )
        binding.tvReviseSolutionPillState.text = if (hasSolution) "Saved" else "Add"
        binding.tvReviseSolutionPillState.setTextColor(if (hasSolution) p.noteText else p.textTertiary)
        binding.ivReviseSolutionPillIcon.imageTintList = ColorStateList.valueOf(
            if (hasSolution) p.noteText else p.textSecondary
        )

        // If drawer is currently open in view mode, refresh its text live
        if (activeDrawerMode != null && !isDrawerEditing) {
            renderDrawerContent(activeDrawerMode!!, current)
        }
    }

    private fun openDrawer(mode: DrawerMode, startInEdit: Boolean) {
        val current = queue.firstOrNull() ?: return
        activeDrawerMode = mode
        isDrawerEditing = false
        binding.reviseCard.swipeEnabled = true

        val isSolution = mode == DrawerMode.SOLUTION
        val accentColor = if (isSolution) activePalette.noteText else (activeSubjectTint?.color ?: activePalette.primary)
        binding.ivReviseDrawerIcon.setImageResource(
            if (isSolution) R.drawable.ic_bulb else R.drawable.ic_note_text
        )
        binding.ivReviseDrawerIcon.imageTintList = ColorStateList.valueOf(accentColor)
        binding.tvReviseDrawerTitle.text = if (isSolution) "SOLUTION / TRICK" else "DOUBT NOTE"
        binding.tvReviseDrawerTitle.setTextColor(accentColor)
        binding.btnReviseDrawerEdit.setTextColor(accentColor)
        binding.btnReviseDrawerEdit.iconTint = ColorStateList.valueOf(accentColor)
        binding.btnReviseDrawerHide.visibility = if (isSolution) View.GONE else View.VISIBLE

        renderDrawerContent(mode, current)

        val drawer = binding.layoutReviseDrawer
        drawer.visibility = View.VISIBLE
        if (MotionTokens.isReducedMotion(this)) {
            MotionTokens.cancelAllSprings(drawer)
            drawer.alpha = 1f
            drawer.translationY = 0f
            drawer.scaleY = 1f
        } else {
            val density = resources.displayMetrics.density
            drawer.alpha = 0f
            drawer.translationY = 48f * density
            drawer.scaleY = 0.94f
            MotionTokens.springFade(drawer, 1f)
            MotionTokens.springTo(
                drawer,
                DynamicAnimation.TRANSLATION_Y,
                0f,
                MotionTokens.SPATIAL_STIFFNESS,
                MotionTokens.SPATIAL_DAMPING
            )
            MotionTokens.springTo(
                drawer,
                DynamicAnimation.SCALE_Y,
                1f,
                MotionTokens.SPATIAL_STIFFNESS,
                0.68f
            )
        }

        if (startInEdit) {
            enterDrawerEditMode(mode)
        }
    }

    private fun renderDrawerContent(mode: DrawerMode, item: DoubtItem) {
        val text = if (mode == DrawerMode.SOLUTION) item.solutionText.trim() else item.content.trim()
        binding.layoutReviseDrawerEdit.visibility = View.GONE
        binding.svReviseDrawerView.visibility = View.VISIBLE
        binding.btnReviseDrawerEdit.visibility = View.VISIBLE
        if (text.isBlank()) {
            binding.tvReviseDrawerBody.visibility = View.GONE
            binding.layoutReviseDrawerEmpty.visibility = View.VISIBLE
            binding.tvReviseDrawerEmptyTitle.text = if (mode == DrawerMode.SOLUTION) {
                "Add a trick, formula, or solution..."
            } else {
                "No doubt note yet — tap to add one"
            }
        } else {
            binding.layoutReviseDrawerEmpty.visibility = View.GONE
            binding.tvReviseDrawerBody.visibility = View.VISIBLE
            binding.tvReviseDrawerBody.text = SolutionTextFormatter.format(
                text,
                darkSurface = SolutionTextFormatter.isDarkSurface(this)
            )
        }
    }

    private fun enterDrawerEditMode(mode: DrawerMode) {
        val current = queue.firstOrNull() ?: return
        isDrawerEditing = true
        binding.reviseCard.swipeEnabled = false
        val isSolution = mode == DrawerMode.SOLUTION
        val initial = if (isSolution) current.solutionText else current.content

        binding.svReviseDrawerView.visibility = View.GONE
        binding.btnReviseDrawerEdit.visibility = View.GONE
        binding.btnReviseDrawerHide.visibility = View.GONE
        binding.layoutReviseDrawerEdit.visibility = View.VISIBLE

        val accentColor = if (isSolution) activePalette.noteText else (activeSubjectTint?.color ?: activePalette.primary)
        binding.btnReviseDrawerSave.backgroundTintList = ColorStateList.valueOf(accentColor)
        binding.btnReviseDrawerSave.setTextColor(AppThemeManager.contrastInkFor(accentColor))
        binding.etReviseDrawerInput.hint = if (isSolution) {
            "Write a formula, trick, shortcut, or solution..."
        } else {
            "Write your doubt note..."
        }
        val editor = drawerEditorController
        if (editor != null) {
            editor.loadMarkup(initial)
            drawerOriginalText = editor.exportMarkup()
        } else {
            drawerOriginalText = initial
            binding.etReviseDrawerInput.setText(initial)
            binding.etReviseDrawerInput.setSelection(initial.length)
        }
        binding.etReviseDrawerInput.requestFocus()
        binding.etReviseDrawerInput.post {
            try {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(binding.etReviseDrawerInput, InputMethodManager.SHOW_IMPLICIT)
            } catch (_: Exception) {
            }
        }
    }

    private fun requestCancelDrawerEdit() {
        val currentText = drawerEditorController?.exportMarkup()
            ?: binding.etReviseDrawerInput.text?.toString().orEmpty()
        if (currentText != drawerOriginalText) {
            val label = if (activeDrawerMode == DrawerMode.SOLUTION) "solution" else "doubt note"
            val p = activePalette
            MaterialAlertDialogBuilder(this)
                .setTitle("Discard changes?")
                .setMessage("Your unsaved edits to this $label will be lost.")
                .setPositiveButton("Discard") { _, _ -> exitDrawerEditMode() }
                .setNegativeButton("Keep Editing", null)
                .create().also { d ->
                    d.setOnShowListener { AppThemeManager.styleAlertDialog(d, p) }
                    d.show()
                }
        } else {
            exitDrawerEditMode()
        }
    }

    private fun exitDrawerEditMode() {
        hideDrawerKeyboard()
        isDrawerEditing = false
        binding.reviseCard.swipeEnabled = true
        val mode = activeDrawerMode ?: return
        val current = queue.firstOrNull() ?: return
        binding.btnReviseDrawerHide.visibility = if (mode == DrawerMode.SOLUTION) View.GONE else View.VISIBLE
        renderDrawerContent(mode, current)
    }

    private fun saveDrawerEdit() {
        val mode = activeDrawerMode ?: return
        val current = queue.firstOrNull() ?: return
        val trimmed = (drawerEditorController?.exportMarkup()
            ?: binding.etReviseDrawerInput.text?.toString().orEmpty()).trim()
        val updated = when (mode) {
            DrawerMode.DOUBT_NOTE -> {
                if (!repository.updateScreenshotDoubtNote(current.id, trimmed) && repository.lastWriteError != null) {
                    Toast.makeText(this, repository.lastWriteError ?: "Could not save doubt note", Toast.LENGTH_LONG).show()
                    return
                }
                Toast.makeText(this, "Doubt note saved", Toast.LENGTH_SHORT).show()
                current.copy(content = trimmed)
            }
            DrawerMode.SOLUTION -> {
                if (!repository.updateSolutionText(current.id, trimmed) && repository.lastWriteError != null) {
                    Toast.makeText(this, repository.lastWriteError ?: "Could not save solution", Toast.LENGTH_LONG).show()
                    return
                }
                Toast.makeText(this, "Solution saved", Toast.LENGTH_SHORT).show()
                current.copy(solutionText = trimmed)
            }
        }
        queue.removeFirst()
        queue.addFirst(updated)
        val idx = initialItems.indexOfFirst { it.id == updated.id }
        if (idx >= 0) initialItems[idx] = updated
        hideDrawerKeyboard()
        isDrawerEditing = false
        binding.reviseCard.swipeEnabled = true
        binding.btnReviseDrawerHide.visibility = if (mode == DrawerMode.SOLUTION) View.GONE else View.VISIBLE
        bindCardMetadata(updated)
        renderDrawerContent(mode, updated)
    }

    private fun closeDrawer(animate: Boolean) {
        hideDrawerKeyboard()
        activeDrawerMode = null
        isDrawerEditing = false
        binding.reviseCard.swipeEnabled = true
        val drawer = binding.layoutReviseDrawer
        if (!animate || MotionTokens.isReducedMotion(this)) {
            MotionTokens.cancelAllSprings(drawer)
            drawer.visibility = View.GONE
            drawer.alpha = 1f
            drawer.translationY = 0f
            drawer.scaleY = 1f
            return
        }
        val density = resources.displayMetrics.density
        MotionTokens.springFade(drawer, 0f) {
            if (activeDrawerMode == null) {
                drawer.visibility = View.GONE
            }
        }
        MotionTokens.springTo(drawer, DynamicAnimation.TRANSLATION_Y, 36f * density, MotionTokens.SNAPPY_STIFFNESS, 0.88f)
        MotionTokens.springTo(drawer, DynamicAnimation.SCALE_Y, 0.95f, MotionTokens.SNAPPY_STIFFNESS, 0.88f)
    }

    private fun hideDrawerKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(binding.etReviseDrawerInput.windowToken, 0)
        } catch (_: Exception) {
        }
    }

    private fun applyThemePalette() {
        val p = activePalette
        val accent = activeSubjectTint?.color ?: p.primary
        val onAccent = activeSubjectTint?.onSolid ?: p.onPrimary
        val density = resources.displayMetrics.density

        binding.layoutReviseRoot.setBackgroundColor(p.surface)
        binding.btnReviseClose.imageTintList = ColorStateList.valueOf(p.textPrimary)
        binding.tvReviseTitle.setTextColor(p.textPrimary)
        binding.tvReviseSubtitle.setTextColor(p.textTertiary)
        binding.layoutReviseProgressTrack.background = AppThemeManager.pillDrawable(p.surfaceLow)
        binding.vReviseProgressFill.background = AppThemeManager.pillDrawable(accent)

        binding.reviseCard.background = AppThemeManager.roundedDrawable(p.card, 16f * density)
        binding.reviseCard.elevation = p.cardElevationDp * density
        binding.tvReviseQuestionTitle.setTextColor(p.textPrimary)
        binding.tvReviseOrigin.setTextColor(p.textTertiary)
        binding.cardReviseThumb.setCardBackgroundColor(p.inputBg)
        binding.tvReviseNoImagePrompt.setTextColor(p.textSecondary)
        binding.layoutReviseNoteBox.background = AppThemeManager.roundedDrawable(p.surfaceLow, 12f * density)
        binding.tvReviseNoteStatus.setTextColor(accent)
        binding.btnReviseExpandNote.setTextColor(accent)
        binding.btnReviseExpandNote.iconTint = ColorStateList.valueOf(accent)
        binding.btnReviseHideNote.setTextColor(p.textSecondary)
        binding.tvReviseAnswerContent.setTextColor(p.textPrimary)
        binding.tvReviseSolutionPillLabel.setTextColor(p.textPrimary)

        binding.layoutReviseDrawer.background = AppThemeManager.roundedDrawable(p.card, 16f * density)
        binding.vReviseDrawerDivider.setBackgroundColor(p.divider)
        binding.tvReviseDrawerBody.setTextColor(p.textPrimary)
        binding.layoutReviseDrawerEmpty.background = AppThemeManager.roundedDrawable(p.surfaceLow, 14f * density)
        binding.tvReviseDrawerEmptyTitle.setTextColor(p.textPrimary)
        binding.etReviseDrawerInput.background = AppThemeManager.roundedDrawable(p.inputBg, 12f * density)
        binding.etReviseDrawerInput.setTextColor(p.textPrimary)
        binding.etReviseDrawerInput.setHintTextColor(p.textTertiary)
        binding.btnReviseDrawerCancel.setTextColor(p.textSecondary)
        binding.btnReviseDrawerHide.setTextColor(p.textSecondary)
        binding.btnReviseDrawerCollapse.imageTintList = ColorStateList.valueOf(p.textSecondary)

        binding.btnReviseStuck.backgroundTintList = ColorStateList.valueOf(p.orBg)
        binding.btnReviseStuck.setTextColor(p.orText)
        binding.btnReviseGotIt.backgroundTintList = ColorStateList.valueOf(p.success)
        val onSuccess = AppThemeManager.contrastInkFor(p.success)
        binding.btnReviseGotIt.setTextColor(onSuccess)
        binding.btnReviseGotIt.iconTint = ColorStateList.valueOf(onSuccess)

        binding.bgReviseCompleteBadge.background = AppThemeManager.pillDrawable(p.successContainer)
        binding.ivReviseCompleteIcon.imageTintList = ColorStateList.valueOf(p.success)
        binding.tvReviseSummaryTitle.setTextColor(p.textPrimary)
        binding.tvReviseSummarySubtitle.setTextColor(p.textSecondary)
        binding.btnReviseAgain.setTextColor(accent)
        binding.btnReviseAgain.strokeColor = ColorStateList.valueOf(p.stroke)
        binding.btnReviseDone.backgroundTintList = ColorStateList.valueOf(accent)
        binding.btnReviseDone.setTextColor(onAccent)
    }

    private fun cancelPeekTimer() {
        peekRunnable?.let { uiHandler.removeCallbacks(it) }
        peekRunnable = null
    }

    private fun handleGotIt() {
        val current = queue.firstOrNull() ?: return
        if (!repository.setSolved(current.id, true)) {
            Toast.makeText(
                this,
                repository.lastWriteError ?: "Could not mark item solved",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        queue.removeFirstOrNull()
        masteredCount = (masteredCount + 1).coerceAtMost(totalUniqueCount)
        binding.confettiRevise.burstFromView(binding.layoutReviseDeck, count = 22)
        if (queue.isNotEmpty()) {
            showCurrentCard(animateEntrance = true)
        } else {
            showCompletionSummary()
        }
    }

    private fun handleStillStuck() {
        val current = queue.removeFirstOrNull() ?: return
        val insertAt = minOf(2, queue.size)
        val refreshed = queue.toMutableList()
        refreshed.add(insertAt, current)
        queue.clear()
        queue.addAll(refreshed)
        Toast.makeText(this, "Re-queued for another round", Toast.LENGTH_SHORT).show()
        showCurrentCard(animateEntrance = true)
    }

    private fun showCompletionSummary(allowConfetti: Boolean = true) {
        updateProgressUi()
        binding.layoutReviseDeck.visibility = View.GONE
        binding.layoutReviseActions.visibility = View.GONE
        binding.layoutReviseComplete.visibility = View.VISIBLE
        binding.tvReviseSummaryTitle.text = "$masteredCount/$totalUniqueCount Mastered"
        if (allowConfetti && !hasCelebratedComplete) {
            hasCelebratedComplete = true
            binding.confettiRevise.burstFromView(binding.tvReviseSummaryTitle, count = 26)
            MotionTokens.popView(binding.layoutReviseComplete, 0.9f)
        } else {
            hasCelebratedComplete = true
        }
    }

    private fun updateProgressUi() {
        val displayCount = "$masteredCount / $totalUniqueCount"
        binding.tvReviseCounter.setValue(
            newText = displayCount,
            numericHint = masteredCount,
            previousNumericHint = previousMasteredDisplay,
            animate = true
        )
        previousMasteredDisplay = masteredCount

        val parent = binding.vReviseProgressFill.parent as? View ?: return
        parent.post {
            val fullW = parent.width
            if (fullW <= 0) return@post
            val frac = if (totalUniqueCount > 0) masteredCount.toFloat() / totalUniqueCount.toFloat() else 0f
            val targetW = (fullW * frac.coerceIn(0f, 1f)).toInt()
            val lp = binding.vReviseProgressFill.layoutParams
            lp.width = targetW
            binding.vReviseProgressFill.layoutParams = lp
        }
    }

    private fun syncAnswerContentInteractivity() {
        val interactive = isAnswerRevealed
        binding.btnReviseExpandNote.visibility = if (interactive) View.VISIBLE else View.GONE
        binding.btnReviseHideNote.visibility = if (interactive) View.VISIBLE else View.GONE
        binding.tvReviseAnswerContent.isEnabled = true
    }

    private fun setCurtainVisible(visible: Boolean, animate: Boolean) {
        val curtain = binding.layoutReviseCurtain
        syncAnswerContentInteractivity()
        if (!animate || MotionTokens.isReducedMotion(this)) {
            MotionTokens.cancelViewSprings(curtain, DynamicAnimation.ALPHA, DynamicAnimation.SCALE_Y)
            curtain.visibility = if (visible) View.VISIBLE else View.INVISIBLE
            curtain.alpha = if (visible) 1f else 0f
            curtain.scaleY = 1f
            return
        }
        if (visible) {
            curtain.visibility = View.VISIBLE
            MotionTokens.springFade(curtain, 1f)
            MotionTokens.springTo(curtain, DynamicAnimation.SCALE_Y, 1f)
        } else {
            MotionTokens.springFade(curtain, 0f) {
                if (!isAnswerRevealed && !isPeeking) return@springFade
                curtain.visibility = View.INVISIBLE
            }
            MotionTokens.springTo(curtain, DynamicAnimation.SCALE_Y, 0.94f)
        }
    }

    private fun loadCardImageAsync(path: String) {
        binding.ivReviseThumb.setImageDrawable(null)
        if (imageExecutor.isShutdown) return
        try {
            imageExecutor.execute {
                val decoded = decodeSampled(path) ?: return@execute
                if (isFinishing || isDestroyed) {
                    if (!decoded.isRecycled) decoded.recycle()
                    return@execute
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed || binding.ivReviseThumb.tag != path) {
                        if (!decoded.isRecycled) decoded.recycle()
                    } else {
                        clearCurrentBitmap()
                        currentBitmap = decoded
                        binding.ivReviseThumb.setImageBitmap(decoded)
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun decodeSampled(path: String): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth / sample, bounds.outHeight / sample) > 1280) {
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

    private fun clearCurrentBitmap() {
        binding.ivReviseThumb.tag = null
        binding.ivReviseThumb.setImageDrawable(null)
        val old = currentBitmap
        currentBitmap = null
        if (old != null && !old.isRecycled) {
            old.recycle()
        }
    }

    private fun shareItem(item: DoubtItem) {
        val label = item.questionLabel?.takeIf { it.isNotBlank() } ?: item.title
        val imgPath = item.imagePath?.takeIf { it.isNotBlank() } ?: return
        val file = File(imgPath)
        if (!file.exists()) return
        try {
            val uri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, uri)
                val cleanNote = SolutionTextFormatter.stripFormatting(item.content).trim()
                putExtra(Intent.EXTRA_TEXT, if (cleanNote.isNotBlank()) "$label\n$cleanNote" else label)
                clipData = ClipData.newRawUri(label, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Share question"))
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        cancelPeekTimer()
        uiHandler.removeCallbacksAndMessages(null)
        MotionTokens.cancelAllSprings(binding.layoutReviseDrawer)
        drawerEditorController?.detach()
        drawerEditorController = null
        imageExecutor.shutdownNow()
        clearCurrentBitmap()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TITLE = "extra_revise_title"
        const val EXTRA_SUBJECT_ID = "extra_revise_subject_id"
        const val EXTRA_CHAPTER_ID = "extra_revise_chapter_id"
        const val EXTRA_UNSOLVED_ONLY = "extra_revise_unsolved_only"
        const val EXTRA_REVISE_ALL_VAULTED = "extra_revise_all_vaulted"

        private const val PEEK_HOLD_DELAY_MS = 120L
        private const val STATE_INITIAL_IDS = "state_revise_initial_ids"
        private const val STATE_REMAINING_IDS = "state_revise_remaining_ids"
        private const val STATE_MASTERED_COUNT = "state_revise_mastered_count"
        private const val STATE_TOTAL_COUNT = "state_revise_total_count"
        private const val STATE_ANSWER_REVEALED = "state_revise_answer_revealed"
        private const val STATE_CELEBRATED_COMPLETE = "state_revise_celebrated_complete"

        fun createIntent(
            context: Context,
            title: String,
            subjectId: String? = null,
            chapterId: String? = null,
            unsolvedOnly: Boolean = false,
            reviseAllVaulted: Boolean = false
        ): Intent = Intent(context, ReviseActivity::class.java).apply {
            putExtra(EXTRA_TITLE, title)
            if (!subjectId.isNullOrBlank()) putExtra(EXTRA_SUBJECT_ID, subjectId)
            if (!chapterId.isNullOrBlank()) putExtra(EXTRA_CHAPTER_ID, chapterId)
            putExtra(EXTRA_UNSOLVED_ONLY, unsolvedOnly)
            putExtra(EXTRA_REVISE_ALL_VAULTED, reviseAllVaulted)
        }
    }
}
