package com.romit.doubtbubble.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.model.DoubtItem
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs

/**
 * Shared Quick-Tag MRU storage, invisible top-left 500ms hold trigger, and
 * cascading ladder-style floating tag overlay for ReviseActivity and ImageViewerDialog.
 *
 * - Hotzone: physical ~6cm x 6cm anchored top-left in BOTH portrait & landscape,
 *   safely capped at 50% of view width and 45% of view height.
 * - Zero visible icon, border, or hint text.
 * - MRU timestamps persisted in SharedPreferences (no DB schema changes).
 */
object QuickTagStore {

    private const val PREFS_NAME = "doubt_bubble_quick_tags"
    private const val KEY_SEEDED = "seeded_defaults_v1"
    private const val KEY_CUSTOM_TAGS = "saved_custom_tags_v1"
    private const val KEY_MRU_TIMESTAMPS = "tag_mru_timestamps_v1"

    val DEFAULT_CLEANUP_TAGS = listOf(
        "duplicate",
        "repeat-q",
        "player-blocked",
        "bad-crop",
        "blurry"
    )

    private val COLLAPSE_WS_REGEX = Regex("\\s+")

    data class DeletedTagSnapshot(
        val tag: String,
        val wasSavedCustom: Boolean,
        val mruTimestamp: Long?
    )

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun collapseTagInput(raw: String): String =
        raw.trim().trimStart('#').trim().replace(COLLAPSE_WS_REGEX, " ")

    fun normalizeInputTag(raw: String): String =
        DoubtItem.normalizeTag(collapseTagInput(raw))

    fun isReservedTag(tag: String): Boolean =
        normalizeInputTag(tag).equals(DoubtItem.TAG_COPY, ignoreCase = true)

    fun isBuiltInPreset(tag: String): Boolean {
        val clean = normalizeInputTag(tag)
        if (clean.isEmpty()) return false
        return DEFAULT_CLEANUP_TAGS.any { it.equals(clean, ignoreCase = true) } ||
            DoubtItem.PRESET_TAGS.any { it.equals(clean, ignoreCase = true) }
    }

    fun isCustomTag(tag: String): Boolean {
        val clean = normalizeInputTag(tag)
        return clean.isNotEmpty() && !isReservedTag(clean) && !isBuiltInPreset(clean)
    }

    private fun ensureSeeded(context: Context) {
        val sp = prefs(context)
        if (sp.getBoolean(KEY_SEEDED, false)) return
        val now = System.currentTimeMillis()
        val mru = JSONObject()
        // Seed descending so "duplicate" starts at #1 down to "blurry" at #5.
        DEFAULT_CLEANUP_TAGS.forEachIndexed { idx, tag ->
            mru.put(tag.lowercase(Locale.ROOT), now - (idx * 1000L))
        }
        sp.edit()
            .putBoolean(KEY_SEEDED, true)
            .putString(KEY_MRU_TIMESTAMPS, mru.toString())
            .apply()
    }

    private fun readMruMap(context: Context): MutableMap<String, Long> {
        ensureSeeded(context)
        val raw = prefs(context).getString(KEY_MRU_TIMESTAMPS, null).orEmpty()
        val map = mutableMapOf<String, Long>()
        if (raw.isNotBlank()) {
            try {
                val obj = JSONObject(raw)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    map[k.lowercase(Locale.ROOT)] = obj.optLong(k, 0L)
                }
            } catch (_: Exception) {
            }
        }
        return map
    }

    private fun readSavedCustomTags(context: Context): MutableList<String> {
        val raw = prefs(context).getString(KEY_CUSTOM_TAGS, null).orEmpty()
        val list = mutableListOf<String>()
        if (raw.isNotBlank()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val clean = DoubtItem.normalizeTag(arr.optString(i, ""))
                    if (clean.isNotEmpty() && !clean.equals(DoubtItem.TAG_COPY, ignoreCase = true)) {
                        list.add(clean)
                    }
                }
            } catch (_: Exception) {
            }
        }
        return list
    }

    private fun encodeTags(tags: List<String>): String {
        val arr = JSONArray()
        tags.forEach { arr.put(it) }
        return arr.toString()
    }

    private fun encodeMru(mru: Map<String, Long>): String {
        val obj = JSONObject()
        mru.forEach { (k, v) -> obj.put(k, v) }
        return obj.toString()
    }

    fun getOrderedTags(context: Context, repository: DoubtRepository): List<String> {
        val mru = readMruMap(context)
        val seen = linkedMapOf<String, String>()
        // 1. Default cleanup tags
        for (tag in DEFAULT_CLEANUP_TAGS) {
            val clean = DoubtItem.normalizeTag(tag)
            if (clean.isNotEmpty()) seen.putIfAbsent(clean.lowercase(Locale.ROOT), clean)
        }
        // 2. Custom tags saved via Quick-Tag Ladder
        for (tag in readSavedCustomTags(context)) {
            seen.putIfAbsent(tag.lowercase(Locale.ROOT), tag)
        }
        // 3. Existing presets + custom tags saved across doubts (exclude internal TAG_COPY flag)
        for (tag in repository.getAllAvailableTags()) {
            val clean = DoubtItem.normalizeTag(tag)
            if (clean.isNotEmpty() && !clean.equals(DoubtItem.TAG_COPY, ignoreCase = true)) {
                seen.putIfAbsent(clean.lowercase(Locale.ROOT), clean)
            }
        }
        return seen.values.sortedWith(
            compareByDescending<String> { mru[it.lowercase(Locale.ROOT)] ?: 0L }
                .thenBy { it.lowercase(Locale.ROOT) }
        )
    }

    fun recordTagUsed(context: Context, tag: String) {
        val clean = normalizeInputTag(tag)
        if (clean.isEmpty()) return
        val mru = readMruMap(context)
        mru[clean.lowercase(Locale.ROOT)] = System.currentTimeMillis()
        prefs(context).edit().putString(KEY_MRU_TIMESTAMPS, encodeMru(mru)).apply()
    }

    fun saveCustomTag(context: Context, rawTag: String): String? {
        val clean = normalizeInputTag(rawTag)
        if (clean.isEmpty() || clean.equals(DoubtItem.TAG_COPY, ignoreCase = true)) return null
        if (!isBuiltInPreset(clean)) {
            val list = readSavedCustomTags(context)
            if (list.none { it.equals(clean, ignoreCase = true) }) {
                list.add(clean)
                prefs(context).edit().putString(KEY_CUSTOM_TAGS, encodeTags(list)).apply()
            }
        }
        recordTagUsed(context, clean)
        return clean
    }

    /**
     * Renames a custom tag in saved custom tags and migrates its MRU timestamp
     * so it preserves its exact position in the ladder.
     */
    fun renameCustomTag(context: Context, oldTag: String, newTag: String): Boolean {
        val cleanOld = normalizeInputTag(oldTag)
        val cleanNew = normalizeInputTag(newTag)
        if (!isCustomTag(cleanOld) || !isCustomTag(cleanNew)) return false

        val list = readSavedCustomTags(context)
        var replacedAt = -1
        val nextList = mutableListOf<String>()
        for (entry in list) {
            if (entry.equals(cleanOld, ignoreCase = true)) {
                if (replacedAt < 0) {
                    replacedAt = nextList.size
                    nextList.add(cleanNew)
                }
            } else if (!entry.equals(cleanNew, ignoreCase = true)) {
                nextList.add(entry)
            }
        }
        if (replacedAt < 0) {
            nextList.add(cleanNew)
        }

        val mru = readMruMap(context)
        val oldKey = cleanOld.lowercase(Locale.ROOT)
        val newKey = cleanNew.lowercase(Locale.ROOT)
        val oldTs = mru.remove(oldKey)
        if (oldKey == newKey) {
            if (oldTs != null) mru[newKey] = oldTs
        } else {
            val existingNewTs = mru[newKey]
            when {
                oldTs != null && existingNewTs != null -> mru[newKey] = maxOf(oldTs, existingNewTs)
                oldTs != null -> mru[newKey] = oldTs
            }
        }

        prefs(context).edit()
            .putString(KEY_CUSTOM_TAGS, encodeTags(nextList))
            .putString(KEY_MRU_TIMESTAMPS, encodeMru(mru))
            .apply()
        return true
    }

    fun snapshotTagForUndo(context: Context, tag: String): DeletedTagSnapshot {
        val clean = normalizeInputTag(tag)
        val list = readSavedCustomTags(context)
        val wasSavedCustom = list.any { it.equals(clean, ignoreCase = true) }
        val mruTs = readMruMap(context)[clean.lowercase(Locale.ROOT)]
        return DeletedTagSnapshot(
            tag = clean,
            wasSavedCustom = wasSavedCustom,
            mruTimestamp = mruTs
        )
    }

    fun deleteCustomTag(context: Context, tag: String): Boolean {
        val clean = normalizeInputTag(tag)
        if (!isCustomTag(clean)) return false

        val list = readSavedCustomTags(context)
        list.removeAll { it.equals(clean, ignoreCase = true) }

        val mru = readMruMap(context)
        mru.remove(clean.lowercase(Locale.ROOT))

        prefs(context).edit()
            .putString(KEY_CUSTOM_TAGS, encodeTags(list))
            .putString(KEY_MRU_TIMESTAMPS, encodeMru(mru))
            .apply()
        return true
    }

    fun restoreCustomTag(context: Context, snapshot: DeletedTagSnapshot): Boolean {
        val clean = normalizeInputTag(snapshot.tag)
        if (!isCustomTag(clean)) return false

        val editor = prefs(context).edit()
        if (snapshot.wasSavedCustom) {
            val list = readSavedCustomTags(context)
            if (list.none { it.equals(clean, ignoreCase = true) }) {
                list.add(clean)
            }
            editor.putString(KEY_CUSTOM_TAGS, encodeTags(list))
        }
        if (snapshot.mruTimestamp != null) {
            val mru = readMruMap(context)
            mru[clean.lowercase(Locale.ROOT)] = snapshot.mruTimestamp
            editor.putString(KEY_MRU_TIMESTAMPS, encodeMru(mru))
        }
        editor.apply()
        return true
    }
}

/**
 * Tracks a continuous single-finger 500ms hold strictly inside the invisible
 * top-left ~6cm x 6cm hotzone (capped at 50% width / 45% height).
 */
class QuickTagHoldDetector(
    private val rootView: View,
    private val canTrigger: () -> Boolean,
    private val onTrigger: () -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(rootView.context).scaledTouchSlop

    private var isTracking = false
    private var startRawX = 0f
    private var startRawY = 0f
    private var holdFiredThisGesture = false
    private var holdRunnable: Runnable? = null

    fun onTouchEvent(ev: MotionEvent) {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancelTimer()
                holdFiredThisGesture = false
                if (canTrigger() && isPointInTopLeftHotzone(rootView, ev.rawX, ev.rawY)) {
                    isTracking = true
                    startRawX = ev.rawX
                    startRawY = ev.rawY
                    val task = Runnable {
                        holdRunnable = null
                        if (isTracking && canTrigger()) {
                            isTracking = false
                            holdFiredThisGesture = true
                            rootView.performHapticFeedback(
                                HapticFeedbackConstants.LONG_PRESS,
                                HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
                            )
                            onTrigger()
                        }
                    }
                    holdRunnable = task
                    handler.postDelayed(task, HOLD_DURATION_MS)
                } else {
                    isTracking = false
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                cancelTimer()
                isTracking = false
            }
            MotionEvent.ACTION_MOVE -> {
                if (isTracking) {
                    val dx = abs(ev.rawX - startRawX)
                    val dy = abs(ev.rawY - startRawY)
                    if (dx > touchSlop || dy > touchSlop || ev.pointerCount > 1) {
                        cancelTimer()
                        isTracking = false
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                cancelTimer()
                isTracking = false
            }
        }
    }

    fun consumeFiredThisGesture(): Boolean {
        val fired = holdFiredThisGesture
        holdFiredThisGesture = false
        return fired
    }

    fun wasFiredThisGesture(): Boolean = holdFiredThisGesture

    fun cancel() {
        cancelTimer()
        isTracking = false
        holdFiredThisGesture = false
    }

    private fun cancelTimer() {
        holdRunnable?.let { handler.removeCallbacks(it) }
        holdRunnable = null
    }

    companion object {
        const val HOLD_DURATION_MS = 500L

        fun isPointInTopLeftHotzone(rootView: View, rawX: Float, rawY: Float): Boolean {
            if (!rootView.isShown || rootView.width <= 0 || rootView.height <= 0) return false
            val loc = IntArray(2)
            rootView.getLocationOnScreen(loc)
            val localX = rawX - loc[0]
            val localY = rawY - loc[1]
            if (localX < 0f || localY < 0f) return false

            val insets = if (rootView.fitsSystemWindows) {
                null
            } else {
                ViewCompat.getRootWindowInsets(rootView)
                    ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            }
            val insetLeft = insets?.left ?: 0
            val insetTop = insets?.top ?: 0

            val dm = rootView.resources.displayMetrics
            val sixtyMmPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_MM, 60f, dm)
            val maxW = rootView.width * 0.50f
            val maxH = rootView.height * 0.45f
            val rightBound = (insetLeft + minOf(sixtyMmPx, maxW)).coerceAtMost(maxW)
            val bottomBound = (insetTop + minOf(sixtyMmPx, maxH)).coerceAtMost(maxH)
            return localX <= rightBound && localY <= bottomBound
        }
    }
}

/**
 * Floating dark ladder-style cascading Quick-Tag overlay anchored at the top-left corner
 * in BOTH portrait and landscape orientations.
 *
 * Supports 500ms long-press on any custom tag pill to open a theme-aware floating
 * Rename / Delete popover card with atomic repository propagation and Undo support.
 */
class QuickTagLadderOverlay(
    private val context: Context,
    private val rootContainer: FrameLayout,
    private val repository: DoubtRepository,
    private val getCurrentItem: () -> DoubtItem?,
    private val onItemUpdated: (DoubtItem) -> Unit,
    private val onDismissed: (() -> Unit)? = null
) {
    private data class PendingUndo(
        val snapshot: QuickTagStore.DeletedTagSnapshot,
        val affectedIds: Set<String>
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var backdropView: FrameLayout? = null
    private var activePopoverLayer: FrameLayout? = null
    private var activeAnchorPill: View? = null
    private var activeMenuColumn: LinearLayout? = null
    private var activeScrollView: ScrollView? = null
    private var activeNoticePill: View? = null
    private var activeUndoPill: View? = null

    private var customTagDialog: androidx.appcompat.app.AlertDialog? = null
    private var renameTagDialog: androidx.appcompat.app.AlertDialog? = null
    private var deleteTagDialog: androidx.appcompat.app.AlertDialog? = null

    private var pendingHoldRunnable: Runnable? = null
    private var pendingHoldCueRunnable: Runnable? = null
    private var pendingNoticeDismissRunnable: Runnable? = null
    private var pendingUndoDismissRunnable: Runnable? = null
    private var pendingUndo: PendingUndo? = null
    private val tagRowViews = mutableListOf<View>()

    private var isExpanded = false
    private var isDismissing = false

    val isShowing: Boolean
        get() = backdropView != null && !isDismissing

    private fun isHostAlive(): Boolean =
        context !is Activity || (!context.isFinishing && !context.isDestroyed)

    private fun safeSystemInsets() =
        if (rootContainer.fitsSystemWindows) {
            null
        } else {
            ViewCompat.getRootWindowInsets(rootContainer)
                ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        }

    fun handleBackPress(): Boolean {
        if (activePopoverLayer != null) {
            dismissActionPopover(animate = true)
            return true
        }
        if (isShowing) {
            dismiss(animate = true)
            return true
        }
        return false
    }

    fun show() {
        if (!isHostAlive()) return
        if (getCurrentItem() == null) return
        dismiss(animate = false, notifyDismissed = false)
        renderLadder(preserveExpanded = false, animateEntrance = true)
    }

    private fun renderLadder(
        preserveExpanded: Boolean,
        animateEntrance: Boolean,
        restoreScrollY: Int = 0
    ) {
        val current = getCurrentItem() ?: return
        val density = context.resources.displayMetrics.density
        val palette = AppThemeManager.palette(context)
        val accent = AppThemeManager.accentPrimary(palette.accent, isDark = true)
        val orderedTags = QuickTagStore.getOrderedTags(context, repository)
        val freshItem = repository.getDoubtById(current.id) ?: current
        val appliedKeys = freshItem.tags.map { it.lowercase(Locale.ROOT) }.toSet()

        val insets = safeSystemInsets()
        val topMargin = (insets?.top ?: 0) + (10f * density).toInt()
        val startMargin = (insets?.left ?: 0) + (10f * density).toInt()
        val bottomInset = (insets?.bottom ?: 0) + (14f * density).toInt()
        val rootW = rootContainer.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val rootH = rootContainer.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        val maxMenuWidth = (188f * density).toInt().coerceAtMost((rootW * 0.58f).toInt())
        val minMenuWidth = (148f * density).toInt().coerceAtMost(maxMenuWidth)

        val backdrop = backdropView ?: FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#45000000"))
            isClickable = true
            isFocusable = true
            alpha = 0f
            setOnClickListener {
                if (activePopoverLayer != null) {
                    dismissActionPopover(animate = true)
                } else {
                    dismiss(animate = true)
                }
            }
            addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    if (backdropView === v) {
                        cancelAllTimers()
                        dismissDialogsSafely()
                        backdropView = null
                        activePopoverLayer = null
                        activeAnchorPill = null
                        activeMenuColumn = null
                        activeScrollView = null
                        activeNoticePill = null
                        activeUndoPill = null
                        pendingUndo = null
                        tagRowViews.forEach { MotionTokens.cancelAllSprings(it) }
                        tagRowViews.clear()
                        isDismissing = false
                        isExpanded = false
                    }
                }
            })
        }

        // Preserve any visible Undo pill across in-place refreshes.
        val existingUndo = activeUndoPill
        val existingNotice = activeNoticePill
        backdrop.removeAllViews()
        activePopoverLayer = null
        activeAnchorPill = null
        tagRowViews.clear()

        val menuColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = minMenuWidth
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply {
                this.topMargin = topMargin
                marginStart = startMargin
                bottomMargin = bottomInset
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { /* absorb clicks inside menu */ }
        }

        val rowsContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val maxScrollH = (rootH - topMargin - bottomInset - (56f * density).toInt())
            .coerceAtLeast((140f * density).toInt())
        val scrollView = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxScrollH, MeasureSpec.AT_MOST))
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isVerticalScrollBarEnabled = false
            addView(rowsContainer)
        }

        val maxLabelWidth = (maxMenuWidth - (36f * density).toInt()).coerceAtLeast((96f * density).toInt())
        val topTags = orderedTags.take(TOP_MRU_COUNT)
        val extraTags = orderedTags.drop(TOP_MRU_COUNT)
        val keepExpanded = preserveExpanded && isExpanded && extraTags.isNotEmpty()
        isExpanded = keepExpanded

        val animatedViews = mutableListOf<View>()
        topTags.forEach { tag ->
            val row = buildTagRow(
                tag = tag,
                isApplied = appliedKeys.contains(tag.lowercase(Locale.ROOT)),
                isCustom = QuickTagStore.isCustomTag(tag),
                accent = accent,
                density = density,
                maxLabelWidth = maxLabelWidth,
                onClick = { toggleTagOnCurrent(tag) },
                onLongPress = { anchor -> handleTagLongPress(anchor, tag) }
            )
            rowsContainer.addView(row)
            tagRowViews.add(row)
            animatedViews.add(row)
        }

        if (extraTags.isNotEmpty()) {
            val extraContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = if (keepExpanded) View.VISIBLE else View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val extraRows = mutableListOf<View>()
            extraTags.forEach { tag ->
                val row = buildTagRow(
                    tag = tag,
                    isApplied = appliedKeys.contains(tag.lowercase(Locale.ROOT)),
                    isCustom = QuickTagStore.isCustomTag(tag),
                    accent = accent,
                    density = density,
                    maxLabelWidth = maxLabelWidth,
                    onClick = { toggleTagOnCurrent(tag) },
                    onLongPress = { anchor -> handleTagLongPress(anchor, tag) }
                )
                extraContainer.addView(row)
                tagRowViews.add(row)
                extraRows.add(row)
            }

            lateinit var moreRow: LinearLayout
            moreRow = buildActionRow(
                label = "More (${extraTags.size})",
                iconRes = R.drawable.ic_chevron_down,
                accentColor = Color.parseColor("#CBD5E1"),
                density = density,
                maxLabelWidth = maxLabelWidth
            ) {
                if (!isExpanded) {
                    isExpanded = true
                    moreRow.visibility = View.GONE
                    extraContainer.visibility = View.VISIBLE
                    animateLadder(extraRows, density, startDelayOffsetMs = 0L)
                }
            }
            if (keepExpanded) moreRow.visibility = View.GONE
            rowsContainer.addView(moreRow)
            rowsContainer.addView(extraContainer)
            if (!keepExpanded) animatedViews.add(moreRow)
        }

        val addCustomRow = buildActionRow(
            label = "+ Add custom tag",
            iconRes = null,
            accentColor = accent,
            density = density,
            maxLabelWidth = maxLabelWidth,
            isBottomAction = true
        ) {
            showAddCustomTagDialog()
        }
        menuColumn.addView(scrollView)
        menuColumn.addView(addCustomRow)
        animatedViews.add(addCustomRow)

        backdrop.addView(menuColumn)
        existingNotice?.let { backdrop.addView(it) }
        existingUndo?.let { backdrop.addView(it) }

        activeMenuColumn = menuColumn
        activeScrollView = scrollView
        isDismissing = false

        if (backdrop.parent == null) {
            rootContainer.addView(backdrop)
            backdropView = backdrop
        }

        if (animateEntrance) {
            backdrop.animate().cancel()
            if (MotionTokens.isReducedMotion(context)) {
                backdrop.alpha = 1f
            } else {
                backdrop.animate().alpha(1f).setDuration(180L).start()
            }
            animateLadder(animatedViews, density, startDelayOffsetMs = 0L)
        } else {
            backdrop.alpha = 1f
            if (restoreScrollY > 0) {
                scrollView.post {
                    if (activeScrollView === scrollView) {
                        scrollView.scrollTo(0, restoreScrollY)
                    }
                }
            }
        }
    }

    fun dismiss(animate: Boolean = true, notifyDismissed: Boolean = true) {
        cancelAllTimers()
        dismissDialogsSafely()
        val view = backdropView ?: return
        if (isDismissing && animate) return
        if (!animate || MotionTokens.isReducedMotion(context)) {
            backdropView = null
            activePopoverLayer = null
            activeAnchorPill = null
            activeMenuColumn = null
            activeScrollView = null
            activeNoticePill = null
            activeUndoPill = null
            pendingUndo = null
            tagRowViews.forEach { MotionTokens.cancelAllSprings(it) }
            tagRowViews.clear()
            isDismissing = false
            isExpanded = false
            view.animate().cancel()
            rootContainer.removeView(view)
            if (notifyDismissed) onDismissed?.invoke()
            return
        }
        isDismissing = true
        tagRowViews.forEach { MotionTokens.cancelAllSprings(it) }
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .translationY(-10f * context.resources.displayMetrics.density)
            .setDuration(160L)
            .withEndAction {
                if (backdropView === view) {
                    backdropView = null
                    activePopoverLayer = null
                    activeAnchorPill = null
                    activeMenuColumn = null
                    activeScrollView = null
                    activeNoticePill = null
                    activeUndoPill = null
                    pendingUndo = null
                    tagRowViews.forEach { MotionTokens.cancelAllSprings(it) }
                    tagRowViews.clear()
                    isDismissing = false
                    isExpanded = false
                    rootContainer.removeView(view)
                    if (notifyDismissed) onDismissed?.invoke()
                }
            }
            .start()
    }

    private fun cancelAllTimers() {
        cancelPendingTagHold()
        cancelNoticeDismiss()
        cancelUndoDismiss()
    }

    private fun cancelPendingTagHold() {
        pendingHoldRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHoldRunnable = null
        pendingHoldCueRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHoldCueRunnable = null
    }

    private fun cancelNoticeDismiss() {
        pendingNoticeDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingNoticeDismissRunnable = null
    }

    private fun cancelUndoDismiss() {
        pendingUndoDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingUndoDismissRunnable = null
    }

    private fun dismissDialogsSafely() {
        try {
            customTagDialog?.dismiss()
        } catch (_: Exception) {
        }
        customTagDialog = null
        try {
            renameTagDialog?.dismiss()
        } catch (_: Exception) {
        }
        renameTagDialog = null
        try {
            deleteTagDialog?.dismiss()
        } catch (_: Exception) {
        }
        deleteTagDialog = null
    }

    private fun animateLadder(rows: List<View>, density: Float, startDelayOffsetMs: Long) {
        val reduced = MotionTokens.isReducedMotion(context)
        val interp = DecelerateInterpolator()
        rows.forEachIndexed { idx, row ->
            row.animate().cancel()
            if (reduced) {
                row.alpha = 1f
                row.translationY = 0f
            } else {
                row.alpha = 0f
                row.translationY = -14f * density
                row.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(200L)
                    .setStartDelay(startDelayOffsetMs + idx * ROW_STAGGER_MS)
                    .setInterpolator(interp)
                    .start()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildTagRow(
        tag: String,
        isApplied: Boolean,
        isCustom: Boolean,
        accent: Int,
        density: Float,
        maxLabelWidth: Int,
        onClick: () -> Unit,
        onLongPress: (View) -> Unit
    ): FrameLayout {
        val baseBg = if (isApplied) {
            ColorUtils.blendARGB(Color.parseColor("#181D27"), accent, 0.28f)
        } else {
            Color.parseColor("#E6161B24")
        }
        val baseStroke = if (isApplied) accent else Color.parseColor("#2AFFFFFF")
        val strokeWidthPx = (1f * density).toInt().coerceAtLeast(1)

        val pillDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 10f * density
            setColor(baseBg)
            setStroke(strokeWidthPx, baseStroke)
        }

        val holdProgressBar = View(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (2.5f * density).toInt().coerceAtLeast(2),
                Gravity.BOTTOM
            ).apply {
                val inset = (6f * density).toInt()
                marginStart = inset
                marginEnd = inset
                bottomMargin = (1f * density).toInt()
            }
            background = AppThemeManager.pillDrawable(accent)
            pivotX = 0f
            scaleX = 0f
            alpha = 0f
        }

        val contentRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            minimumHeight = (35f * density).toInt()
            val padH = (11f * density).toInt()
            val padV = (6f * density).toInt()
            setPadding(padH, padV, padH, padV)

            addView(
                TextView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                    maxWidth = maxLabelWidth
                    text = "#$tag"
                    textSize = 12.5f
                    setTypeface(typeface, if (isApplied) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(if (isApplied) Color.WHITE else Color.parseColor("#E2E8F0"))
                    maxLines = 1
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }
            )
            if (isApplied) {
                addView(
                    ImageView(context).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            (14f * density).toInt(),
                            (14f * density).toInt()
                        ).apply { marginStart = (6f * density).toInt() }
                        setImageResource(R.drawable.ic_check)
                        imageTintList = ColorStateList.valueOf(accent)
                    }
                )
            }
        }

        val pillFrame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (4f * density).toInt()
            }
            background = pillDrawable
            isClickable = true
            isFocusable = true
            contentDescription = if (isCustom) {
                "Tag $tag. Double tap to toggle, hold to rename or delete."
            } else {
                "Built-in tag $tag. Double tap to toggle."
            }
            setOnClickListener {
                if (isShowing && activePopoverLayer == null) onClick()
            }
            if (isCustom) {
                ViewCompat.addAccessibilityAction(this, "Manage tag") { view, _ ->
                    if (isShowing && activePopoverLayer == null) {
                        onLongPress(view)
                        true
                    } else {
                        false
                    }
                }
            }
            addView(contentRow)
            if (isCustom) addView(holdProgressBar)
        }

        fun resetHoldVisual(animated: Boolean) {
            holdProgressBar.animate().cancel()
            if (animated && !MotionTokens.isReducedMotion(context)) {
                holdProgressBar.animate().alpha(0f).setDuration(90L).withEndAction {
                    holdProgressBar.scaleX = 0f
                }.start()
            } else {
                holdProgressBar.alpha = 0f
                holdProgressBar.scaleX = 0f
            }
            pillDrawable.setStroke(strokeWidthPx, baseStroke)
            MotionTokens.springTo(
                pillFrame,
                DynamicAnimation.SCALE_X,
                1f,
                MotionTokens.SNAPPY_STIFFNESS,
                MotionTokens.SNAPPY_DAMPING
            )
            MotionTokens.springTo(
                pillFrame,
                DynamicAnimation.SCALE_Y,
                1f,
                MotionTokens.SNAPPY_STIFFNESS,
                MotionTokens.SNAPPY_DAMPING
            )
        }

        var downRawX = 0f
        var downRawY = 0f
        var longPressFired = false
        var gestureCancelled = false
        var rowHoldTask: Runnable? = null
        var rowCueTask: Runnable? = null

        fun cancelRowTimers() {
            rowHoldTask?.let {
                mainHandler.removeCallbacks(it)
                if (pendingHoldRunnable === it) pendingHoldRunnable = null
            }
            rowHoldTask = null
            rowCueTask?.let {
                mainHandler.removeCallbacks(it)
                if (pendingHoldCueRunnable === it) pendingHoldCueRunnable = null
            }
            rowCueTask = null
        }

        pillFrame.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (!isShowing || activePopoverLayer != null) return@setOnTouchListener false
                    cancelPendingTagHold()
                    cancelRowTimers()
                    longPressFired = false
                    gestureCancelled = false
                    downRawX = ev.rawX
                    downRawY = ev.rawY

                    if (!MotionTokens.isReducedMotion(context)) {
                        MotionTokens.springTo(
                            v,
                            DynamicAnimation.SCALE_X,
                            0.955f,
                            MotionTokens.SNAPPY_STIFFNESS,
                            MotionTokens.SNAPPY_DAMPING
                        )
                        MotionTokens.springTo(
                            v,
                            DynamicAnimation.SCALE_Y,
                            0.955f,
                            MotionTokens.SNAPPY_STIFFNESS,
                            MotionTokens.SNAPPY_DAMPING
                        )
                    }

                    if (isCustom) {
                        val cueTask = object : Runnable {
                            override fun run() {
                                rowCueTask = null
                                if (pendingHoldCueRunnable === this) pendingHoldCueRunnable = null
                                if (gestureCancelled || longPressFired || !isShowing || !v.isAttachedToWindow) {
                                    return
                                }
                                pillDrawable.setStroke(
                                    strokeWidthPx,
                                    ColorUtils.blendARGB(baseStroke, accent, 0.72f)
                                )
                                if (!MotionTokens.isReducedMotion(context)) {
                                    holdProgressBar.animate().cancel()
                                    holdProgressBar.scaleX = 0f
                                    holdProgressBar.alpha = 0.9f
                                    holdProgressBar.animate()
                                        .scaleX(1f)
                                        .setDuration(TAG_HOLD_DURATION_MS - HOLD_VISUAL_DELAY_MS)
                                        .setInterpolator(DecelerateInterpolator())
                                        .start()
                                } else {
                                    holdProgressBar.alpha = 0.85f
                                    holdProgressBar.scaleX = 1f
                                }
                            }
                        }
                        rowCueTask = cueTask
                        pendingHoldCueRunnable = cueTask
                        mainHandler.postDelayed(cueTask, HOLD_VISUAL_DELAY_MS)
                    }

                    val holdTask = object : Runnable {
                        override fun run() {
                            rowHoldTask = null
                            if (pendingHoldRunnable === this) pendingHoldRunnable = null
                            if (gestureCancelled || !isShowing || activePopoverLayer != null || !v.isAttachedToWindow) {
                                resetHoldVisual(animated = false)
                                return
                            }
                            longPressFired = true
                            resetHoldVisual(animated = true)
                            if (isCustom) {
                                v.performHapticFeedback(
                                    HapticFeedbackConstants.LONG_PRESS,
                                    HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
                                )
                            } else {
                                val rejectConst = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    HapticFeedbackConstants.REJECT
                                } else {
                                    HapticFeedbackConstants.CLOCK_TICK
                                }
                                v.performHapticFeedback(
                                    rejectConst,
                                    HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
                                )
                            }
                            onLongPress(v)
                        }
                    }
                    rowHoldTask = holdTask
                    pendingHoldRunnable = holdTask
                    mainHandler.postDelayed(holdTask, TAG_HOLD_DURATION_MS)
                    true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    cancelRowTimers()
                    gestureCancelled = true
                    resetHoldVisual(animated = true)
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!longPressFired && !gestureCancelled) {
                        val dx = abs(ev.rawX - downRawX)
                        val dy = abs(ev.rawY - downRawY)
                        if (dx > touchSlop || dy > touchSlop) {
                            cancelRowTimers()
                            gestureCancelled = true
                            resetHoldVisual(animated = true)
                            return@setOnTouchListener false
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    cancelRowTimers()
                    val wasLong = longPressFired
                    val wasCancelled = gestureCancelled
                    longPressFired = false
                    gestureCancelled = false
                    resetHoldVisual(animated = true)
                    if (!wasLong && !wasCancelled && isShowing && activePopoverLayer == null) {
                        val inBounds = ev.x >= -touchSlop &&
                            ev.x <= v.width + touchSlop &&
                            ev.y >= -touchSlop &&
                            ev.y <= v.height + touchSlop
                        if (inBounds) {
                            v.performClick()
                        }
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelRowTimers()
                    longPressFired = false
                    gestureCancelled = false
                    resetHoldVisual(animated = true)
                    false
                }
                else -> false
            }
        }

        return pillFrame
    }

    private fun handleTagLongPress(anchorPill: View, tag: String) {
        if (!isShowing || !isHostAlive()) return
        if (QuickTagStore.isReservedTag(tag)) {
            showInlineNotice("\"${DoubtItem.TAG_COPY}\" is a reserved system tag")
            return
        }
        if (QuickTagStore.isBuiltInPreset(tag)) {
            showInlineNotice("Built-in tag — only custom tags can be edited")
            return
        }
        showTagActionPopover(anchorPill, tag)
    }

    private fun showTagActionPopover(anchorPill: View, tag: String) {
        val backdrop = backdropView ?: return
        dismissActionPopover(animate = false)

        val palette = AppThemeManager.palette(context)
        val density = context.resources.displayMetrics.density
        val activeCount = repository.countDoubtsWithTag(tag, includeTrashed = false)
        val totalCount = repository.countDoubtsWithTag(tag, includeTrashed = true)
        val trashedCount = (totalCount - activeCount).coerceAtLeast(0)
        val usageText = formatUsageSummary(activeCount, trashedCount)

        // Subtle focus spotlight: dim sibling pills so the selected tag stands out.
        activeAnchorPill = anchorPill
        tagRowViews.forEach { row ->
            if (row !== anchorPill) {
                if (MotionTokens.isReducedMotion(context)) {
                    row.alpha = 0.50f
                } else {
                    row.animate().cancel()
                    row.animate().alpha(0.50f).setDuration(140L).start()
                }
            } else {
                row.alpha = 1f
            }
        }

        val popoverLayer = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#2A000000"))
            isClickable = true
            isFocusable = true
            alpha = 0f
            setOnClickListener { dismissActionPopover(animate = true) }
        }

        val insets = safeSystemInsets()
        val safePad = (12f * density).toInt()
        val safeLeft = (insets?.left ?: 0) + safePad
        val safeTop = (insets?.top ?: 0) + safePad
        val safeRight = (insets?.right ?: 0) + safePad
        val safeBottom = (insets?.bottom ?: 0) + safePad
        val backdropW = backdrop.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val backdropH = backdrop.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        val availableW = (backdropW - safeLeft - safeRight).coerceAtLeast((180f * density).toInt())
        val cardWidth = (228f * density).toInt().coerceAtMost(availableW)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padH = (12f * density).toInt()
            val padV = (10f * density).toInt()
            setPadding(padH, padV, padH, padV)
            background = AppThemeManager.roundedDrawable(
                fillColor = palette.card,
                radiusPx = 18f * density,
                strokeColor = palette.stroke,
                strokeWidthPx = (1f * density).toInt().coerceAtLeast(1)
            )
            elevation = if (palette.isDark) 12f * density else 14f * density
            isClickable = true
            isFocusable = true
            setOnClickListener { /* absorb clicks inside popover */ }
        }

        // Header: icon tile + tag name + usage count
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (8f * density).toInt()
            }
            val padStart = (4f * density).toInt()
            val padEnd = (4f * density).toInt()
            val padTop = (2f * density).toInt()
            setPaddingRelative(padStart, padTop, padEnd, (2f * density).toInt())
        }

        val tagIconTile = FrameLayout(context).apply {
            val size = (28f * density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = (10f * density).toInt()
            }
            background = AppThemeManager.roundedDrawable(palette.primaryContainer, 9f * density)
            addView(
                ImageView(context).apply {
                    val iconSize = (15f * density).toInt()
                    layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
                    setImageResource(R.drawable.ic_tag)
                    imageTintList = ColorStateList.valueOf(palette.onPrimaryContainer)
                }
            )
        }

        val headerTextCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(
                TextView(context).apply {
                    text = "#$tag"
                    textSize = 14f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(palette.textPrimary)
                    maxLines = 1
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }
            )
            addView(
                TextView(context).apply {
                    text = usageText
                    textSize = 11.5f
                    setTextColor(palette.textSecondary)
                    maxLines = 1
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }
            )
        }
        headerRow.addView(tagIconTile)
        headerRow.addView(headerTextCol)
        card.addView(headerRow)

        // Subtle divider
        card.addView(
            View(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    (1f * density).toInt().coerceAtLeast(1)
                ).apply {
                    bottomMargin = (6f * density).toInt()
                }
                setBackgroundColor(palette.divider)
            }
        )

        // Rename action (>=48dp touch target)
        val renameRow = buildPopoverOptionRow(
            label = "Rename tag",
            iconRes = R.drawable.ic_edit,
            iconTileBg = palette.primaryContainer,
            iconTint = palette.onPrimaryContainer,
            textColor = palette.textPrimary,
            rippleColor = palette.rippleSubtle,
            density = density
        ) {
            dismissActionPopover(animate = false)
            showRenameTagDialog(tag)
        }
        card.addView(renameRow)

        // Delete action (>=48dp touch target)
        val deleteRow = buildPopoverOptionRow(
            label = "Delete tag",
            iconRes = R.drawable.ic_delete,
            iconTileBg = palette.dangerContainer,
            iconTint = palette.danger,
            textColor = palette.danger,
            rippleColor = ColorUtils.setAlphaComponent(palette.danger, 0x26),
            density = density,
            isLast = true
        ) {
            dismissActionPopover(animate = false)
            showDeleteTagConfirmDialog(tag)
        }
        card.addView(deleteRow)

        // Measure to compute crisp anchored coordinates without clipping.
        card.measure(
            View.MeasureSpec.makeMeasureSpec(cardWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val cardH = card.measuredHeight.coerceAtLeast((156f * density).toInt())

        val anchorLoc = IntArray(2)
        val backdropLoc = IntArray(2)
        anchorPill.getLocationInWindow(anchorLoc)
        backdrop.getLocationInWindow(backdropLoc)
        val anchorLeft = anchorLoc[0] - backdropLoc[0]
        val anchorTop = anchorLoc[1] - backdropLoc[1]
        val anchorRight = anchorLeft + anchorPill.width
        val anchorBottom = anchorTop + anchorPill.height
        val gap = (10f * density).toInt()

        val roomRight = (backdropW - safeRight) - (anchorRight + gap)
        val roomBelow = (backdropH - safeBottom) - (anchorBottom + gap)

        val placeToRight = roomRight >= cardWidth
        val targetLeft: Int
        val targetTop: Int
        val pivotXRatio: Float
        val pivotYRatio: Float

        if (placeToRight) {
            targetLeft = (anchorRight + gap).coerceIn(safeLeft, (backdropW - safeRight - cardWidth).coerceAtLeast(safeLeft))
            targetTop = anchorTop.coerceIn(safeTop, (backdropH - safeBottom - cardH).coerceAtLeast(safeTop))
            pivotXRatio = 0f
            pivotYRatio = ((anchorTop + anchorPill.height / 2f - targetTop) / cardH.toFloat()).coerceIn(0.1f, 0.9f)
        } else if (roomBelow >= cardH) {
            targetLeft = anchorLeft.coerceIn(safeLeft, (backdropW - safeRight - cardWidth).coerceAtLeast(safeLeft))
            targetTop = (anchorBottom + gap).coerceIn(safeTop, (backdropH - safeBottom - cardH).coerceAtLeast(safeTop))
            pivotXRatio = 0.15f
            pivotYRatio = 0f
        } else {
            targetLeft = anchorLeft.coerceIn(safeLeft, (backdropW - safeRight - cardWidth).coerceAtLeast(safeLeft))
            targetTop = (anchorTop - gap - cardH).coerceIn(safeTop, (backdropH - safeBottom - cardH).coerceAtLeast(safeTop))
            pivotXRatio = 0.15f
            pivotYRatio = 1f
        }

        card.layoutParams = FrameLayout.LayoutParams(
            cardWidth,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.LEFT
        ).apply {
            leftMargin = targetLeft
            topMargin = targetTop
        }
        popoverLayer.addView(card)
        backdrop.addView(popoverLayer)
        activePopoverLayer = popoverLayer

        if (MotionTokens.isReducedMotion(context)) {
            popoverLayer.alpha = 1f
            card.alpha = 1f
            card.scaleX = 1f
            card.scaleY = 1f
            card.translationY = 0f
        } else {
            card.pivotX = cardWidth * pivotXRatio
            card.pivotY = cardH * pivotYRatio
            card.scaleX = 0.88f
            card.scaleY = 0.88f
            card.translationY = -4f * density
            card.alpha = 0f
            popoverLayer.animate().alpha(1f).setDuration(140L).start()
            card.animate().alpha(1f).setDuration(120L).start()
            MotionTokens.springTo(
                card,
                DynamicAnimation.SCALE_X,
                1f,
                MotionTokens.SNAPPY_STIFFNESS,
                MotionTokens.SNAPPY_DAMPING
            )
            MotionTokens.springTo(
                card,
                DynamicAnimation.SCALE_Y,
                1f,
                MotionTokens.SNAPPY_STIFFNESS,
                MotionTokens.SNAPPY_DAMPING
            )
            MotionTokens.springTo(
                card,
                DynamicAnimation.TRANSLATION_Y,
                0f,
                MotionTokens.SNAPPY_STIFFNESS,
                MotionTokens.SNAPPY_DAMPING
            )
        }
    }

    private fun buildPopoverOptionRow(
        label: String,
        iconRes: Int,
        iconTileBg: Int,
        iconTint: Int,
        textColor: Int,
        rippleColor: Int,
        density: Float,
        isLast: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (48f * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (!isLast) bottomMargin = (2f * density).toInt()
            }
            val padH = (6f * density).toInt()
            setPadding(padH, 0, padH, 0)
            background = selectableRoundedDrawable(Color.TRANSPARENT, rippleColor, 12f * density)
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }

            addView(
                FrameLayout(context).apply {
                    val size = (32f * density).toInt()
                    layoutParams = LinearLayout.LayoutParams(size, size).apply {
                        marginEnd = (12f * density).toInt()
                    }
                    background = AppThemeManager.roundedDrawable(iconTileBg, 10f * density)
                    addView(
                        ImageView(context).apply {
                            val iconSize = (17f * density).toInt()
                            layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
                            setImageResource(iconRes)
                            imageTintList = ColorStateList.valueOf(iconTint)
                        }
                    )
                }
            )
            addView(
                TextView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    text = label
                    textSize = 14f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(textColor)
                    maxLines = 1
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }
            )
        }
    }

    private fun dismissActionPopover(animate: Boolean) {
        val layer = activePopoverLayer ?: return
        activePopoverLayer = null
        activeAnchorPill = null

        tagRowViews.forEach { row ->
            if (MotionTokens.isReducedMotion(context) || !animate) {
                row.animate().cancel()
                row.alpha = 1f
            } else {
                row.animate().cancel()
                row.animate().alpha(1f).setDuration(140L).start()
            }
        }

        val backdrop = backdropView ?: return
        if (!animate || MotionTokens.isReducedMotion(context)) {
            layer.animate().cancel()
            backdrop.removeView(layer)
        } else {
            layer.animate().cancel()
            layer.animate()
                .alpha(0f)
                .setDuration(120L)
                .withEndAction {
                    backdrop.removeView(layer)
                }
                .start()
        }
    }

    private fun showInlineNotice(message: String) {
        val backdrop = backdropView ?: return
        cancelNoticeDismiss()
        activeNoticePill?.let { backdrop.removeView(it) }

        val palette = AppThemeManager.palette(context)
        val density = context.resources.displayMetrics.density
        val insets = safeSystemInsets()
        val undoOffset = if (activeUndoPill != null) (58f * density).toInt() else 0
        val bottomMargin = (insets?.bottom ?: 0) + (20f * density).toInt() + undoOffset
        val sideMargin = (insets?.left ?: 0).coerceAtLeast(insets?.right ?: 0) + (18f * density).toInt()

        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                this.bottomMargin = bottomMargin
                marginStart = sideMargin
                marginEnd = sideMargin
            }
            val padH = (14f * density).toInt()
            val padV = (10f * density).toInt()
            setPadding(padH, padV, padH, padV)
            background = AppThemeManager.pillDrawable(
                fillColor = palette.card,
                strokeColor = palette.stroke,
                strokeWidthPx = (1f * density).toInt().coerceAtLeast(1)
            )
            elevation = 8f * density
            alpha = 0f

            addView(
                ImageView(context).apply {
                    val iconSize = (15f * density).toInt()
                    layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                        marginEnd = (8f * density).toInt()
                    }
                    setImageResource(R.drawable.ic_tag)
                    imageTintList = ColorStateList.valueOf(palette.textSecondary)
                }
            )
            addView(
                TextView(context).apply {
                    text = message
                    textSize = 12.5f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(palette.textPrimary)
                    maxLines = 2
                }
            )
        }

        backdrop.addView(pill)
        activeNoticePill = pill
        if (MotionTokens.isReducedMotion(context)) {
            pill.alpha = 1f
        } else {
            pill.translationY = 10f * density
            pill.animate().alpha(1f).translationY(0f).setDuration(170L).start()
        }

        val hideTask = Runnable {
            pendingNoticeDismissRunnable = null
            if (activeNoticePill === pill && backdropView === backdrop) {
                if (MotionTokens.isReducedMotion(context)) {
                    backdrop.removeView(pill)
                    activeNoticePill = null
                } else {
                    pill.animate().alpha(0f).translationY(6f * density).setDuration(150L).withEndAction {
                        backdrop.removeView(pill)
                        if (activeNoticePill === pill) activeNoticePill = null
                    }.start()
                }
            }
        }
        pendingNoticeDismissRunnable = hideTask
        mainHandler.postDelayed(hideTask, NOTICE_DURATION_MS)
    }

    private fun showUndoDeletePill(undoState: PendingUndo) {
        val backdrop = backdropView ?: return
        cancelUndoDismiss()
        cancelNoticeDismiss()
        activeNoticePill?.let { backdrop.removeView(it) }
        activeNoticePill = null
        activeUndoPill?.let { backdrop.removeView(it) }
        pendingUndo = undoState

        val palette = AppThemeManager.palette(context)
        val density = context.resources.displayMetrics.density
        val insets = safeSystemInsets()
        val bottomMargin = (insets?.bottom ?: 0) + (20f * density).toInt()
        val sideMargin = (insets?.left ?: 0).coerceAtLeast(insets?.right ?: 0) + (16f * density).toInt()

        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                this.bottomMargin = bottomMargin
                marginStart = sideMargin
                marginEnd = sideMargin
            }
            val padStart = (14f * density).toInt()
            val padEnd = (6f * density).toInt()
            val padV = (4f * density).toInt()
            setPaddingRelative(padStart, padV, padEnd, padV)
            minimumHeight = (48f * density).toInt()
            background = AppThemeManager.pillDrawable(
                fillColor = palette.card,
                strokeColor = palette.stroke,
                strokeWidthPx = (1f * density).toInt().coerceAtLeast(1)
            )
            elevation = 10f * density
            alpha = 0f

            addView(
                TextView(context).apply {
                    text = "Deleted #${undoState.snapshot.tag}"
                    textSize = 13f
                    setTextColor(palette.textPrimary)
                    maxLines = 1
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f
                    ).apply {
                        marginEnd = (10f * density).toInt()
                    }
                }
            )
            addView(
                TextView(context).apply {
                    text = "UNDO"
                    textSize = 13f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(palette.primary)
                    gravity = Gravity.CENTER
                    minimumHeight = (40f * density).toInt()
                    val bPadH = (12f * density).toInt()
                    setPadding(bPadH, 0, bPadH, 0)
                    background = selectableRoundedDrawable(
                        Color.TRANSPARENT,
                        ColorUtils.setAlphaComponent(palette.primary, 0x24),
                        9999f
                    )
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        performUndoDelete()
                    }
                }
            )
        }

        backdrop.addView(pill)
        activeUndoPill = pill
        if (MotionTokens.isReducedMotion(context)) {
            pill.alpha = 1f
        } else {
            pill.translationY = 12f * density
            pill.animate().alpha(1f).translationY(0f).setDuration(180L).start()
        }

        val hideTask = Runnable {
            pendingUndoDismissRunnable = null
            if (activeUndoPill === pill && backdropView === backdrop) {
                pendingUndo = null
                if (MotionTokens.isReducedMotion(context)) {
                    backdrop.removeView(pill)
                    activeUndoPill = null
                } else {
                    pill.animate().alpha(0f).translationY(8f * density).setDuration(160L).withEndAction {
                        backdrop.removeView(pill)
                        if (activeUndoPill === pill) activeUndoPill = null
                    }.start()
                }
            }
        }
        pendingUndoDismissRunnable = hideTask
        mainHandler.postDelayed(hideTask, UNDO_DURATION_MS)
    }

    private fun performUndoDelete() {
        val state = pendingUndo ?: return
        pendingUndo = null
        cancelUndoDismiss()
        val backdrop = backdropView
        activeUndoPill?.let { pill -> backdrop?.removeView(pill) }
        activeUndoPill = null

        val repoRes = repository.restoreTagAcrossDoubts(state.snapshot.tag, state.affectedIds)
        if (!repoRes.success) {
            Toast.makeText(context, repoRes.error ?: "Could not restore tag", Toast.LENGTH_SHORT).show()
            return
        }
        QuickTagStore.restoreCustomTag(context, state.snapshot)

        val current = getCurrentItem()
        if (current != null && repoRes.affectedIds.contains(current.id)) {
            repository.getDoubtById(current.id)?.let(onItemUpdated)
        }

        if (isShowing) {
            val prevScroll = activeScrollView?.scrollY ?: 0
            renderLadder(preserveExpanded = true, animateEntrance = false, restoreScrollY = prevScroll)
            showInlineNotice("Restored #${state.snapshot.tag}")
        } else {
            Toast.makeText(context, "Restored #${state.snapshot.tag}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showRenameTagDialog(oldTag: String) {
        if (!isHostAlive()) return
        dismissDialogsSafely()

        val palette = AppThemeManager.palette(context)
        val density = context.resources.displayMetrics.density
        val activeCount = repository.countDoubtsWithTag(oldTag, includeTrashed = false)
        val totalCount = repository.countDoubtsWithTag(oldTag, includeTrashed = true)
        val trashedCount = (totalCount - activeCount).coerceAtLeast(0)
        val existingTags = QuickTagStore.getOrderedTags(context, repository)
        val oldKey = oldTag.lowercase(Locale.ROOT)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20f * density).toInt()
            setPadding(pad, pad, pad, (14f * density).toInt())
            background = AppThemeManager.roundedDrawable(
                fillColor = palette.card,
                radiusPx = 22f * density,
                strokeColor = palette.stroke,
                strokeWidthPx = (1f * density).toInt().coerceAtLeast(1)
            )
        }

        // Header row
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (14f * density).toInt()
            }
            addView(
                FrameLayout(context).apply {
                    val size = (38f * density).toInt()
                    layoutParams = LinearLayout.LayoutParams(size, size).apply {
                        marginEnd = (12f * density).toInt()
                    }
                    background = AppThemeManager.roundedDrawable(palette.primaryContainer, 12f * density)
                    addView(
                        ImageView(context).apply {
                            val iconSize = (19f * density).toInt()
                            layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
                            setImageResource(R.drawable.ic_edit)
                            imageTintList = ColorStateList.valueOf(palette.onPrimaryContainer)
                        }
                    )
                }
            )
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(
                        TextView(context).apply {
                            text = "Rename tag"
                            textSize = 17f
                            setTypeface(typeface, Typeface.BOLD)
                            setTextColor(palette.textPrimary)
                        }
                    )
                    addView(
                        TextView(context).apply {
                            text = "Current: #$oldTag"
                            textSize = 12.5f
                            setTextColor(palette.textSecondary)
                            maxLines = 1
                            isSingleLine = true
                            ellipsize = TextUtils.TruncateAt.END
                        }
                    )
                }
            )
        }
        card.addView(headerRow)

        val inputBorderStrokePx = (1.5f * density).toInt().coerceAtLeast(1)
        val inputBoxDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 14f * density
            setColor(palette.inputBg)
            setStroke(inputBorderStrokePx, palette.primary)
        }

        val input = EditText(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setText(oldTag)
            setSelection(0, oldTag.length)
            hint = "tag-name"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE
            // Allow typing slightly past MAX_TAG_LENGTH so inline validation explains the cap
            // instead of silently dropping characters on paste.
            filters = arrayOf(InputFilter.LengthFilter(80))
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textTertiary)
            textSize = 15f
            isSingleLine = true
            background = null
            minimumHeight = (48f * density).toInt()
            setPadding((4f * density).toInt(), (10f * density).toInt(), (10f * density).toInt(), (10f * density).toInt())
        }

        val inputRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            background = inputBoxDrawable
            setPaddingRelative((14f * density).toInt(), 0, (4f * density).toInt(), 0)
            addView(
                TextView(context).apply {
                    text = "#"
                    textSize = 16f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(palette.primary)
                }
            )
            addView(input)
        }
        card.addView(inputRow)

        val errorText = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8f * density).toInt()
            }
            textSize = 12f
            setTextColor(palette.danger)
            visibility = View.INVISIBLE
        }
        val counterText = TextView(context).apply {
            textSize = 11.5f
            setTextColor(palette.textTertiary)
            text = "${oldTag.length}/${DoubtItem.MAX_TAG_LENGTH}"
        }
        val metaRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (6f * density).toInt()
                setPaddingRelative((4f * density).toInt(), 0, (4f * density).toInt(), 0)
            }
            addView(errorText)
            addView(counterText)
        }
        card.addView(metaRow)

        if (totalCount > 0) {
            card.addView(
                TextView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = (6f * density).toInt()
                    }
                    text = "Updates ${formatUsageSummary(activeCount, trashedCount, prefix = "")}."
                    textSize = 12f
                    setTextColor(palette.textSecondary)
                }
            )
        }

        // Action buttons (>=48dp touch targets)
        val saveInk = AppThemeManager.contrastInkFor(palette.primary)
        val cancelBtn = TextView(context).apply {
            text = "Cancel"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.textSecondary)
            gravity = Gravity.CENTER
            minimumHeight = (48f * density).toInt()
            val padH = (18f * density).toInt()
            setPadding(padH, 0, padH, 0)
            background = selectableRoundedDrawable(Color.TRANSPARENT, palette.rippleSubtle, 9999f)
            isClickable = true
            isFocusable = true
        }
        val saveBtn = TextView(context).apply {
            text = "Save"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(saveInk)
            gravity = Gravity.CENTER
            minimumHeight = (48f * density).toInt()
            val padH = (22f * density).toInt()
            setPadding(padH, 0, padH, 0)
            background = selectableRoundedDrawable(
                palette.primary,
                ColorUtils.setAlphaComponent(saveInk, 0x26),
                9999f
            )
            isClickable = true
            isFocusable = true
        }
        val buttonsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (14f * density).toInt()
            }
            addView(cancelBtn)
            addView(
                saveBtn.apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginStart = (8f * density).toInt()
                    }
                }
            )
        }
        card.addView(buttonsRow)

        val scrollWrap = ScrollView(context).apply {
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            isFillViewport = false
            addView(
                card,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
        val dialog = MaterialAlertDialogBuilder(context)
            .setView(scrollWrap)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        @Suppress("DEPRECATION")
        dialog.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )

        var isSubmitting = false

        fun validate(raw: String): String? {
            val collapsed = QuickTagStore.collapseTagInput(raw)
            counterText.text = "${collapsed.length}/${DoubtItem.MAX_TAG_LENGTH}"
            val overLimit = collapsed.length > DoubtItem.MAX_TAG_LENGTH
            counterText.setTextColor(if (overLimit) palette.danger else palette.textTertiary)

            val err = when {
                collapsed.isEmpty() -> "Enter a tag name"
                overLimit -> "Max ${DoubtItem.MAX_TAG_LENGTH} characters"
                collapsed.equals(DoubtItem.TAG_COPY, ignoreCase = true) ->
                    "\"${DoubtItem.TAG_COPY}\" is a reserved system tag"
                collapsed.lowercase(Locale.ROOT) != oldKey && QuickTagStore.isBuiltInPreset(collapsed) ->
                    "\"#$collapsed\" is a built-in tag"
                collapsed.lowercase(Locale.ROOT) != oldKey && (
                    existingTags.any { it.equals(collapsed, ignoreCase = true) } ||
                        repository.countDoubtsWithTag(collapsed, includeTrashed = true) > 0
                    ) -> "\"#$collapsed\" already exists"
                else -> null
            }

            if (err != null) {
                errorText.text = err
                errorText.visibility = View.VISIBLE
                inputBoxDrawable.setStroke(inputBorderStrokePx, palette.danger)
                saveBtn.isEnabled = false
                saveBtn.alpha = 0.42f
            } else {
                errorText.visibility = View.INVISIBLE
                inputBoxDrawable.setStroke(
                    inputBorderStrokePx,
                    if (input.hasFocus()) palette.primary else palette.stroke
                )
                saveBtn.isEnabled = true
                saveBtn.alpha = 1f
            }
            return err
        }

        fun submitRename() {
            if (isSubmitting || !isHostAlive()) return
            val raw = input.text?.toString().orEmpty()
            val err = validate(raw)
            if (err != null) return

            val cleanNew = QuickTagStore.normalizeInputTag(raw)
            if (cleanNew == oldTag) {
                dialog.dismiss()
                return
            }

            isSubmitting = true
            val repoRes = repository.renameTagAcrossAllDoubts(oldTag, cleanNew)
            if (!repoRes.success) {
                isSubmitting = false
                errorText.text = repoRes.error ?: "Could not rename tag"
                errorText.visibility = View.VISIBLE
                inputBoxDrawable.setStroke(inputBorderStrokePx, palette.danger)
                return
            }
            QuickTagStore.renameCustomTag(context, oldTag, cleanNew)

            val current = getCurrentItem()
            if (current != null && repoRes.affectedIds.contains(current.id)) {
                repository.getDoubtById(current.id)?.let(onItemUpdated)
            }

            dialog.dismiss()
            if (isShowing) {
                val prevScroll = activeScrollView?.scrollY ?: 0
                renderLadder(preserveExpanded = true, animateEntrance = false, restoreScrollY = prevScroll)
                showInlineNotice("Renamed to #$cleanNew")
            } else {
                Toast.makeText(context, "Renamed to #$cleanNew", Toast.LENGTH_SHORT).show()
            }
        }

        input.setOnFocusChangeListener { _, hasFocus ->
            if (errorText.visibility != View.VISIBLE) {
                inputBoxDrawable.setStroke(inputBorderStrokePx, if (hasFocus) palette.primary else palette.stroke)
            }
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                validate(s?.toString().orEmpty())
            }
        })
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitRename()
                true
            } else {
                false
            }
        }
        cancelBtn.setOnClickListener { dialog.dismiss() }
        saveBtn.setOnClickListener { submitRename() }

        renameTagDialog = dialog
        dialog.setOnDismissListener {
            if (renameTagDialog === dialog) renameTagDialog = null
        }
        dialog.show()
        animateDialogCardEntrance(card)
        validate(oldTag)

        input.requestFocus()
        input.post {
            if (isHostAlive() && dialog.isShowing) {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun showDeleteTagConfirmDialog(tag: String) {
        if (!isHostAlive()) return
        dismissDialogsSafely()

        val palette = AppThemeManager.palette(context)
        val density = context.resources.displayMetrics.density
        val activeCount = repository.countDoubtsWithTag(tag, includeTrashed = false)
        val totalCount = repository.countDoubtsWithTag(tag, includeTrashed = true)
        val trashedCount = (totalCount - activeCount).coerceAtLeast(0)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20f * density).toInt()
            setPadding(pad, pad, pad, (14f * density).toInt())
            background = AppThemeManager.roundedDrawable(
                fillColor = palette.card,
                radiusPx = 22f * density,
                strokeColor = palette.stroke,
                strokeWidthPx = (1f * density).toInt().coerceAtLeast(1)
            )
        }

        // Header row
        card.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = (12f * density).toInt()
                }
                addView(
                    FrameLayout(context).apply {
                        val size = (38f * density).toInt()
                        layoutParams = LinearLayout.LayoutParams(size, size).apply {
                            marginEnd = (12f * density).toInt()
                        }
                        background = AppThemeManager.roundedDrawable(palette.dangerContainer, 12f * density)
                        addView(
                            ImageView(context).apply {
                                val iconSize = (19f * density).toInt()
                                layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
                                setImageResource(R.drawable.ic_delete)
                                imageTintList = ColorStateList.valueOf(palette.danger)
                            }
                        )
                    }
                )
                addView(
                    TextView(context).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        text = "Delete #$tag?"
                        textSize = 17f
                        setTypeface(typeface, Typeface.BOLD)
                        setTextColor(palette.textPrimary)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                    }
                )
            }
        )

        val bodyText = when {
            activeCount == 0 && trashedCount == 0 ->
                "Removes #$tag from Quick Tags. No doubts currently use this tag."
            activeCount > 0 && trashedCount == 0 ->
                "Removes #$tag from $activeCount ${pluralize(activeCount, "doubt")} and from Quick Tags."
            activeCount == 0 ->
                "Removes #$tag from $trashedCount trashed ${pluralize(trashedCount, "doubt")} and from Quick Tags."
            else ->
                "Removes #$tag from $activeCount ${pluralize(activeCount, "doubt")} ($trashedCount in Trash) and from Quick Tags."
        }
        card.addView(
            TextView(context).apply {
                text = bodyText
                textSize = 13.5f
                setLineSpacing(0f, 1.25f)
                setTextColor(palette.textSecondary)
            }
        )
        card.addView(
            TextView(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (6f * density).toInt()
                }
                text = "You can undo right after deleting."
                textSize = 12f
                setTextColor(palette.textTertiary)
            }
        )

        val deleteInk = AppThemeManager.contrastInkFor(palette.danger)
        val cancelBtn = TextView(context).apply {
            text = "Cancel"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.textSecondary)
            gravity = Gravity.CENTER
            minimumHeight = (48f * density).toInt()
            val padH = (18f * density).toInt()
            setPadding(padH, 0, padH, 0)
            background = selectableRoundedDrawable(Color.TRANSPARENT, palette.rippleSubtle, 9999f)
            isClickable = true
            isFocusable = true
        }
        val deleteBtn = TextView(context).apply {
            text = "Delete"
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(deleteInk)
            gravity = Gravity.CENTER
            minimumHeight = (48f * density).toInt()
            val padH = (22f * density).toInt()
            setPadding(padH, 0, padH, 0)
            background = selectableRoundedDrawable(
                palette.danger,
                ColorUtils.setAlphaComponent(deleteInk, 0x26),
                9999f
            )
            isClickable = true
            isFocusable = true
        }
        card.addView(
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = (16f * density).toInt()
                }
                addView(cancelBtn)
                addView(
                    deleteBtn.apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply {
                            marginStart = (8f * density).toInt()
                        }
                    }
                )
            }
        )

        val dialog = MaterialAlertDialogBuilder(context)
            .setView(card)
            .create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        var isSubmitting = false
        cancelBtn.setOnClickListener { dialog.dismiss() }
        deleteBtn.setOnClickListener {
            if (isSubmitting || !isHostAlive()) return@setOnClickListener
            isSubmitting = true
            val snapshot = QuickTagStore.snapshotTagForUndo(context, tag)
            val repoRes = repository.deleteTagAcrossAllDoubts(tag)
            if (!repoRes.success) {
                isSubmitting = false
                Toast.makeText(context, repoRes.error ?: "Could not delete tag", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            QuickTagStore.deleteCustomTag(context, tag)

            val current = getCurrentItem()
            if (current != null && repoRes.affectedIds.contains(current.id)) {
                repository.getDoubtById(current.id)?.let(onItemUpdated)
            }

            dialog.dismiss()
            if (isShowing) {
                val prevScroll = activeScrollView?.scrollY ?: 0
                renderLadder(preserveExpanded = true, animateEntrance = false, restoreScrollY = prevScroll)
                showUndoDeletePill(PendingUndo(snapshot = snapshot, affectedIds = repoRes.affectedIds))
            } else {
                Toast.makeText(context, "Deleted #$tag", Toast.LENGTH_SHORT).show()
            }
        }

        deleteTagDialog = dialog
        dialog.setOnDismissListener {
            if (deleteTagDialog === dialog) deleteTagDialog = null
        }
        dialog.show()
        animateDialogCardEntrance(card)
    }

    private fun animateDialogCardEntrance(card: View) {
        if (MotionTokens.isReducedMotion(context)) return
        card.scaleX = 0.92f
        card.scaleY = 0.92f
        card.alpha = 0f
        card.animate().alpha(1f).setDuration(140L).start()
        MotionTokens.springTo(
            card,
            DynamicAnimation.SCALE_X,
            1f,
            MotionTokens.SNAPPY_STIFFNESS,
            MotionTokens.SNAPPY_DAMPING
        )
        MotionTokens.springTo(
            card,
            DynamicAnimation.SCALE_Y,
            1f,
            MotionTokens.SNAPPY_STIFFNESS,
            MotionTokens.SNAPPY_DAMPING
        )
    }

    private fun selectableRoundedDrawable(
        fillColor: Int,
        rippleColor: Int,
        radiusPx: Float
    ): RippleDrawable {
        val content = if (fillColor == Color.TRANSPARENT) {
            null
        } else {
            AppThemeManager.roundedDrawable(fillColor, radiusPx)
        }
        val mask = AppThemeManager.roundedDrawable(Color.WHITE, radiusPx)
        return RippleDrawable(ColorStateList.valueOf(rippleColor), content, mask)
    }

    private fun formatUsageSummary(
        activeCount: Int,
        trashedCount: Int,
        prefix: String = "Used on "
    ): String {
        val total = activeCount + trashedCount
        return when {
            total == 0 -> "Not used on any doubts"
            trashedCount == 0 -> "${prefix}$activeCount ${pluralize(activeCount, "doubt")}"
            activeCount == 0 -> "${prefix}$trashedCount trashed ${pluralize(trashedCount, "doubt")}"
            else -> "${prefix}$activeCount ${pluralize(activeCount, "doubt")} • $trashedCount in Trash"
        }
    }

    private fun pluralize(count: Int, singular: String): String =
        if (count == 1) singular else "${singular}s"

    private fun buildActionRow(
        label: String,
        iconRes: Int?,
        accentColor: Int,
        density: Float,
        maxLabelWidth: Int,
        isBottomAction: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                if (isBottomAction) {
                    topMargin = (1f * density).toInt()
                } else {
                    bottomMargin = (4f * density).toInt()
                }
            }
            minimumHeight = (34f * density).toInt()
            val padH = (11f * density).toInt()
            val padV = (5f * density).toInt()
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 10f * density
                setColor(
                    if (isBottomAction) Color.parseColor("#F0111827") else Color.parseColor("#CC161B24")
                )
                setStroke(
                    (1f * density).toInt().coerceAtLeast(1),
                    if (isBottomAction) accentColor else Color.parseColor("#2AFFFFFF")
                )
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }

            addView(
                TextView(context).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                    maxWidth = maxLabelWidth
                    text = label
                    textSize = 12f
                    setTypeface(typeface, Typeface.BOLD)
                    setTextColor(accentColor)
                    maxLines = 1
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }
            )
            if (iconRes != null) {
                addView(
                    ImageView(context).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            (14f * density).toInt(),
                            (14f * density).toInt()
                        ).apply { marginStart = (6f * density).toInt() }
                        setImageResource(iconRes)
                        imageTintList = ColorStateList.valueOf(accentColor)
                    }
                )
            }
        }
    }

    private fun toggleTagOnCurrent(rawTag: String, forceAdd: Boolean = false) {
        val current = getCurrentItem() ?: return
        val fresh = repository.getDoubtById(current.id) ?: current
        val cleanTag = DoubtItem.normalizeTag(rawTag)
        if (cleanTag.isEmpty()) return

        val existingIndex = fresh.tags.indexOfFirst { it.equals(cleanTag, ignoreCase = true) }
        val nextTags = fresh.tags.toMutableList()
        val added: Boolean
        if (existingIndex >= 0 && !forceAdd) {
            nextTags.removeAt(existingIndex)
            added = false
        } else if (existingIndex >= 0 && forceAdd) {
            QuickTagStore.recordTagUsed(context, cleanTag)
            Toast.makeText(context, "Tagged: #$cleanTag", Toast.LENGTH_SHORT).show()
            dismiss(animate = true)
            return
        } else {
            val nonCopyCount = nextTags.count { !it.equals(DoubtItem.TAG_COPY, ignoreCase = true) }
            if (!cleanTag.equals(DoubtItem.TAG_COPY, ignoreCase = true) && nonCopyCount >= DoubtItem.MAX_TAGS) {
                Toast.makeText(
                    context,
                    "Max ${DoubtItem.MAX_TAGS} tags per item — remove one first",
                    Toast.LENGTH_SHORT
                ).show()
                return
            }
            nextTags.add(cleanTag)
            added = true
        }

        val updated = repository.patchDoubt(id = fresh.id, tags = nextTags)
        if (updated == null) {
            Toast.makeText(
                context,
                repository.lastWriteError ?: "Could not update tags",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        if (added) {
            QuickTagStore.recordTagUsed(context, cleanTag)
        }
        onItemUpdated(updated)
        Toast.makeText(
            context,
            if (added) "Tagged: #$cleanTag" else "Removed tag: #$cleanTag",
            Toast.LENGTH_SHORT
        ).show()
        dismiss(animate = true)
    }

    private fun showAddCustomTagDialog() {
        if (!isHostAlive()) return
        dismissDialogsSafely()
        val palette = AppThemeManager.palette(context)
        val density = context.resources.displayMetrics.density
        val input = EditText(context).apply {
            hint = "e.g. silly-error, diagram-cut"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            filters = arrayOf(InputFilter.LengthFilter(DoubtItem.MAX_TAG_LENGTH))
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textTertiary)
            setSingleLine(true)
            background = AppThemeManager.roundedDrawable(palette.inputBg, 12f * density)
            val pad = (12f * density).toInt()
            setPadding(pad, pad, pad, pad)
        }
        val wrap = FrameLayout(context).apply {
            val padH = (20f * density).toInt()
            val padTop = (12f * density).toInt()
            setPadding(padH, padTop, padH, 0)
            addView(input)
        }

        val dialog = AppThemeManager.showStyledDialog(
            MaterialAlertDialogBuilder(context)
                .setTitle("Add custom tag")
                .setView(wrap)
                .setPositiveButton("Add & Tag", null)
                .setNegativeButton("Cancel", null),
            palette
        )
        customTagDialog = dialog
        dialog.setOnDismissListener {
            if (customTagDialog === dialog) customTagDialog = null
        }
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val clean = QuickTagStore.normalizeInputTag(input.text?.toString().orEmpty())
            if (clean.isEmpty()) {
                Toast.makeText(context, "Enter a tag name", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (clean.equals(DoubtItem.TAG_COPY, ignoreCase = true)) {
                Toast.makeText(context, "\"copy\" is a reserved system tag", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val current = getCurrentItem()
            val fresh = current?.let { repository.getDoubtById(it.id) ?: it }
            if (fresh != null) {
                val alreadyExists = fresh.tags.any { it.equals(clean, ignoreCase = true) }
                val nonCopyCount = fresh.tags.count { !it.equals(DoubtItem.TAG_COPY, ignoreCase = true) }
                if (!alreadyExists && nonCopyCount >= DoubtItem.MAX_TAGS) {
                    Toast.makeText(
                        context,
                        "Max ${DoubtItem.MAX_TAGS} tags per item — remove one first",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setOnClickListener
                }
            }
            val saved = QuickTagStore.saveCustomTag(context, clean)
            if (saved != null) {
                dialog.dismiss()
                toggleTagOnCurrent(saved, forceAdd = true)
            } else {
                Toast.makeText(context, "Enter a tag name", Toast.LENGTH_SHORT).show()
            }
        }
        input.requestFocus()
        input.post {
            if (isHostAlive() && dialog.isShowing) {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    companion object {
        private const val TOP_MRU_COUNT = 5
        private const val ROW_STAGGER_MS = 40L
        private const val TAG_HOLD_DURATION_MS = 500L
        private const val HOLD_VISUAL_DELAY_MS = 90L
        private const val NOTICE_DURATION_MS = 2300L
        private const val UNDO_DURATION_MS = 4500L
    }
}
