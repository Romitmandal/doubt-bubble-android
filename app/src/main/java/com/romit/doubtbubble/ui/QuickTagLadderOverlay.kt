package com.romit.doubtbubble.ui

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.model.DoubtItem
import org.json.JSONArray
import org.json.JSONObject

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

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun ensureSeeded(context: Context) {
        val sp = prefs(context)
        if (sp.getBoolean(KEY_SEEDED, false)) return
        val now = System.currentTimeMillis()
        val mru = JSONObject()
        // Seed descending so "duplicate" starts at #1 down to "blurry" at #5.
        DEFAULT_CLEANUP_TAGS.forEachIndexed { idx, tag ->
            mru.put(tag.lowercase(), now - (idx * 1000L))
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
                    map[k.lowercase()] = obj.optLong(k, 0L)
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

    fun getOrderedTags(context: Context, repository: DoubtRepository): List<String> {
        val mru = readMruMap(context)
        val seen = linkedMapOf<String, String>()
        // 1. Default cleanup tags
        for (tag in DEFAULT_CLEANUP_TAGS) {
            val clean = DoubtItem.normalizeTag(tag)
            if (clean.isNotEmpty()) seen.putIfAbsent(clean.lowercase(), clean)
        }
        // 2. Custom tags saved via Quick-Tag Ladder
        for (tag in readSavedCustomTags(context)) {
            seen.putIfAbsent(tag.lowercase(), tag)
        }
        // 3. Existing presets + custom tags saved across doubts (exclude internal TAG_COPY flag)
        for (tag in repository.getAllAvailableTags()) {
            val clean = DoubtItem.normalizeTag(tag)
            if (clean.isNotEmpty() && !clean.equals(DoubtItem.TAG_COPY, ignoreCase = true)) {
                seen.putIfAbsent(clean.lowercase(), clean)
            }
        }
        return seen.values.sortedWith(
            compareByDescending<String> { mru[it.lowercase()] ?: 0L }
                .thenBy { it.lowercase() }
        )
    }

    fun recordTagUsed(context: Context, tag: String) {
        val clean = DoubtItem.normalizeTag(tag)
        if (clean.isEmpty()) return
        val mru = readMruMap(context)
        mru[clean.lowercase()] = System.currentTimeMillis()
        val obj = JSONObject()
        mru.forEach { (k, v) -> obj.put(k, v) }
        prefs(context).edit().putString(KEY_MRU_TIMESTAMPS, obj.toString()).apply()
    }

    fun saveCustomTag(context: Context, rawTag: String): String? {
        val clean = DoubtItem.normalizeTag(rawTag.trim().removePrefix("#"))
        if (clean.isEmpty() || clean.equals(DoubtItem.TAG_COPY, ignoreCase = true)) return null
        val list = readSavedCustomTags(context)
        if (list.none { it.equals(clean, ignoreCase = true) }) {
            list.add(clean)
            val arr = JSONArray()
            list.forEach { arr.put(it) }
            prefs(context).edit().putString(KEY_CUSTOM_TAGS, arr.toString()).apply()
        }
        recordTagUsed(context, clean)
        return clean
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
                    val dx = kotlin.math.abs(ev.rawX - startRawX)
                    val dy = kotlin.math.abs(ev.rawY - startRawY)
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
 */
class QuickTagLadderOverlay(
    private val context: Context,
    private val rootContainer: FrameLayout,
    private val repository: DoubtRepository,
    private val getCurrentItem: () -> DoubtItem?,
    private val onItemUpdated: (DoubtItem) -> Unit,
    private val onDismissed: (() -> Unit)? = null
) {
    private var backdropView: FrameLayout? = null
    private var customTagDialog: androidx.appcompat.app.AlertDialog? = null
    private var isExpanded = false
    private var isDismissing = false

    val isShowing: Boolean
        get() = backdropView != null && !isDismissing

    fun show() {
        val current = getCurrentItem() ?: return
        dismiss(animate = false, notifyDismissed = false)

        val density = context.resources.displayMetrics.density
        val palette = AppThemeManager.palette(context)
        val accent = AppThemeManager.accentPrimary(palette.accent, isDark = true)
        val orderedTags = QuickTagStore.getOrderedTags(context, repository)
        val freshItem = repository.getDoubtById(current.id) ?: current
        val appliedKeys = freshItem.tags.map { it.lowercase() }.toSet()

        val insets = ViewCompat.getRootWindowInsets(rootContainer)
            ?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        val topMargin = (insets?.top ?: 0) + (10f * density).toInt()
        val startMargin = (insets?.left ?: 0) + (10f * density).toInt()
        val bottomInset = (insets?.bottom ?: 0) + (14f * density).toInt()
        val rootW = rootContainer.width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val maxMenuWidth = (188f * density).toInt().coerceAtMost((rootW * 0.58f).toInt())
        val minMenuWidth = (148f * density).toInt().coerceAtMost(maxMenuWidth)

        val backdrop = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#45000000"))
            isClickable = true
            isFocusable = true
            alpha = 0f
            setOnClickListener { dismiss(animate = true) }
        }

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

        val maxScrollH = ((rootContainer.height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels) - topMargin - bottomInset - (56f * density).toInt())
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

        val animatedViews = mutableListOf<View>()
        topTags.forEach { tag ->
            val row = buildTagRow(tag, appliedKeys.contains(tag.lowercase()), accent, density, maxLabelWidth) {
                toggleTagOnCurrent(tag)
            }
            rowsContainer.addView(row)
            animatedViews.add(row)
        }

        if (extraTags.isNotEmpty()) {
            val extraContainer = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val extraRows = mutableListOf<View>()
            extraTags.forEach { tag ->
                val row = buildTagRow(tag, appliedKeys.contains(tag.lowercase()), accent, density, maxLabelWidth) {
                    toggleTagOnCurrent(tag)
                }
                extraContainer.addView(row)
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
            rowsContainer.addView(moreRow)
            rowsContainer.addView(extraContainer)
            animatedViews.add(moreRow)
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
        rootContainer.addView(backdrop)
        backdropView = backdrop
        isExpanded = false
        isDismissing = false

        backdrop.animate().alpha(1f).setDuration(180L).start()
        animateLadder(animatedViews, density, startDelayOffsetMs = 0L)
    }

    fun dismiss(animate: Boolean = true, notifyDismissed: Boolean = true) {
        if (!animate) {
            try {
                customTagDialog?.dismiss()
            } catch (_: Exception) {
            }
            customTagDialog = null
        }
        val view = backdropView ?: return
        if (isDismissing && animate) return
        if (!animate || MotionTokens.isReducedMotion(context)) {
            backdropView = null
            isDismissing = false
            isExpanded = false
            view.animate().cancel()
            rootContainer.removeView(view)
            if (notifyDismissed) onDismissed?.invoke()
            return
        }
        isDismissing = true
        view.animate().cancel()
        view.animate()
            .alpha(0f)
            .translationY(-10f * context.resources.displayMetrics.density)
            .setDuration(160L)
            .withEndAction {
                if (backdropView === view) {
                    backdropView = null
                }
                isDismissing = false
                isExpanded = false
                rootContainer.removeView(view)
                if (notifyDismissed) onDismissed?.invoke()
            }
            .start()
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

    private fun buildTagRow(
        tag: String,
        isApplied: Boolean,
        accent: Int,
        density: Float,
        maxLabelWidth: Int,
        onClick: () -> Unit
    ): LinearLayout {
        val bgColor = if (isApplied) {
            ColorUtils.blendARGB(Color.parseColor("#181D27"), accent, 0.28f)
        } else {
            Color.parseColor("#E6161B24")
        }
        val strokeColor = if (isApplied) accent else Color.parseColor("#2AFFFFFF")
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = (4f * density).toInt()
            }
            minimumHeight = (35f * density).toInt()
            val padH = (11f * density).toInt()
            val padV = (6f * density).toInt()
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 10f * density
                setColor(bgColor)
                setStroke((1f * density).toInt().coerceAtLeast(1), strokeColor)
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
    }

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
        val hostAlive = context !is Activity || (!context.isFinishing && !context.isDestroyed)
        if (!hostAlive) return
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
            val clean = DoubtItem.normalizeTag(input.text?.toString().orEmpty().trim().removePrefix("#"))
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
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
    }

    companion object {
        private const val TOP_MRU_COUNT = 5
        private const val ROW_STAGGER_MS = 40L
    }
}
