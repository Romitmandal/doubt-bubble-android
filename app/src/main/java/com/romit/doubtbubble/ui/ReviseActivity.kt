package com.romit.doubtbubble.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.method.ScrollingMovementMethod
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.dynamicanimation.animation.DynamicAnimation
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

    private val imageExecutor = Executors.newSingleThreadExecutor()
    private var currentBitmap: Bitmap? = null

    private val initialItems = mutableListOf<DoubtItem>()
    private val queue = ArrayDeque<DoubtItem>()
    private var masteredCount = 0
    private var totalUniqueCount = 0
    private var previousMasteredDisplay = 0
    private var isAnswerRevealed = false
    private var isPeeking = false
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

        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "Revise" }
        val chapterId = intent.getStringExtra(EXTRA_CHAPTER_ID)
        val subjectId = intent.getStringExtra(EXTRA_SUBJECT_ID)
        val unsolvedOnly = intent.getBooleanExtra(EXTRA_UNSOLVED_ONLY, false)
        val reviseAllVaulted = intent.getBooleanExtra(EXTRA_REVISE_ALL_VAULTED, false)

        binding.tvReviseTitle.text = title
        binding.tvReviseSubtitle.text = if (unsolvedOnly || reviseAllVaulted) "Unsolved Active Recall" else "Active Recall"
        binding.tvReviseCounter.setTextColor(ContextCompat.getColor(this, R.color.primary))
        binding.tvReviseCounter.setTextSizeSp(13.5f)

        val loaded = when {
            reviseAllVaulted -> repository.getAllUnsolvedVaultedDoubts()
            !chapterId.isNullOrBlank() -> repository.getDoubtsForVaultChapter(chapterId)
                .let { list -> if (unsolvedOnly) list.filter { !it.isEffectivelySolved } else list }
            !subjectId.isNullOrBlank() -> repository.getDoubtsForVaultSubject(subjectId, unsolvedOnly)
            else -> emptyList()
        }

        touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        syncAnswerContentInteractivity()
        setupControls()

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
            Toast.makeText(
                this,
                if (unsolvedOnly) "All questions are already solved!" else "No items to revise yet",
                Toast.LENGTH_SHORT
            ).show()
            finish()
            return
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
        val subName = vaultRepo.getSubjectById(current.vaultSubjectId)?.name
        val chName = vaultRepo.getChapterById(current.vaultChapterId)?.name
        if (!subName.isNullOrBlank()) originParts.add(subName)
        if (!chName.isNullOrBlank()) originParts.add(chName)
        if (current.sessionLabel.isNotBlank()) originParts.add(current.sessionLabel)
        binding.tvReviseOrigin.text = originParts.joinToString(" • ").ifBlank { current.dateIso }

        when (current.category) {
            DoubtItem.CATEGORY_SKIPPED_OR -> {
                binding.tvReviseCategoryBadge.text = "OR"
                binding.tvReviseCategoryBadge.setBackgroundResource(R.drawable.bg_category_or)
                binding.tvReviseCategoryBadge.setTextColor(ContextCompat.getColor(this, R.color.category_or_text))
            }
            DoubtItem.CATEGORY_DOUBT -> {
                binding.tvReviseCategoryBadge.text = "DOUBT"
                binding.tvReviseCategoryBadge.setBackgroundResource(R.drawable.bg_category_doubt)
                binding.tvReviseCategoryBadge.setTextColor(ContextCompat.getColor(this, R.color.category_doubt_text))
            }
            else -> {
                binding.tvReviseCategoryBadge.text = getString(R.string.category_note)
                binding.tvReviseCategoryBadge.setBackgroundResource(R.drawable.bg_category_note)
                binding.tvReviseCategoryBadge.setTextColor(ContextCompat.getColor(this, R.color.category_note_text))
            }
        }

        if (current.tags.isNotEmpty()) {
            binding.tvReviseTags.visibility = View.VISIBLE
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
        binding.tvReviseAnswerContent.text = note.ifBlank { "(No attached note — try solving mentally and swipe Got It once done.)" }
    }

    private fun cancelPeekTimer() {
        peekRunnable?.let { uiHandler.removeCallbacks(it) }
        peekRunnable = null
    }

    private fun handleGotIt() {
        val current = queue.removeFirstOrNull() ?: return
        repository.setSolved(current.id, true)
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
        binding.btnReviseHideNote.visibility = if (interactive) View.VISIBLE else View.GONE
        binding.tvReviseAnswerContent.isEnabled = interactive
        binding.tvReviseAnswerContent.movementMethod = if (interactive) {
            ScrollingMovementMethod.getInstance()
        } else {
            null
        }
        if (!interactive) {
            binding.tvReviseAnswerContent.scrollTo(0, 0)
        }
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
                putExtra(Intent.EXTRA_TEXT, if (item.content.isNotBlank()) "$label\n${item.content}" else label)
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
