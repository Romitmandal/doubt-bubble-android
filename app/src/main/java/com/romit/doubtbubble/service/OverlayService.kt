package com.romit.doubtbubble.service

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.Editable
import android.text.TextWatcher
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.databinding.OverlayBubbleBinding
import com.romit.doubtbubble.databinding.OverlayCardBinding
import com.romit.doubtbubble.databinding.OverlayCloseTargetBinding
import com.romit.doubtbubble.ui.MainActivity
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.hypot

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var repository: DoubtRepository
    private lateinit var imm: InputMethodManager
    private lateinit var draftPrefs: SharedPreferences
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var bubbleBinding: OverlayBubbleBinding
    private lateinit var closeTargetBinding: OverlayCloseTargetBinding
    private lateinit var cardBinding: OverlayCardBinding

    private lateinit var bubbleParams: WindowManager.LayoutParams
    private lateinit var closeTargetParams: WindowManager.LayoutParams
    private lateinit var cardParams: WindowManager.LayoutParams

    private var isBubbleAttached = false
    private var isCloseTargetAttached = false
    private var isCardAttached = false

    private var isCardExpanded = false
    private var isMiniBarMode = true
    private var preferFullCardWithKeyboard = false
    private var userDraggedMiniBar = false
    private var isKeyboardShown = false
    private var wasImeVisible = false
    private var preKeyboardCardY: Int? = null
    private var lastKnownImeTopCardY: Int? = null
    private var pendingFocusTarget: EditText? = null
    private var focusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null
    private var snapAnimator: ValueAnimator? = null

    private var speechRecognizer: SpeechRecognizer? = null
    private var isMicActive = false
    private var committedDoubtText = ""
    private var latestPartialText = ""
    private var consecutiveSilentTimeouts = 0
    private var isUpdatingFromSpeech = false
    private val restartListeningRunnable = Runnable {
        if (isMicActive && isCardAttached) {
            startListeningCycle()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        repository = DoubtRepository.getInstance(this)
        imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        draftPrefs = getSharedPreferences(DRAFT_PREFS, Context.MODE_PRIVATE)

        startForegroundCompat()
        initOverlayViews()
        showBubble()

        isRunning = true
        notifyRunningChanged(true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_OPEN_CARD -> {
                if (!isCardAttached) {
                    showCard()
                }
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels
        val screenH = metrics.heightPixels
        lastKnownImeTopCardY = null

        if (isBubbleAttached) {
            snapAnimator?.cancel()
            bubbleParams.x = bubbleParams.x.coerceIn(0, (screenW - dp(60)).coerceAtLeast(0))
            bubbleParams.y = bubbleParams.y.coerceIn(0, (screenH - dp(80)).coerceAtLeast(0))
            windowManager.updateViewLayout(bubbleBinding.root, bubbleParams)
        }
        if (isCardAttached) {
            cardParams.y = cardParams.y.coerceIn(0, (screenH - dp(80)).coerceAtLeast(0))
            applyCardSize()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        snapAnimator?.cancel()
        clearPendingFocusListener()
        stopVoiceDictation()
        speechRecognizer?.destroy()
        speechRecognizer = null
        mainHandler.removeCallbacksAndMessages(null)

        removeViewImmediateSafe(bubbleBinding.root, isBubbleAttached).also { isBubbleAttached = false }
        removeViewImmediateSafe(closeTargetBinding.root, isCloseTargetAttached).also { isCloseTargetAttached = false }
        removeViewImmediateSafe(cardBinding.root, isCardAttached).also { isCardAttached = false }

        isRunning = false
        notifyRunningChanged(false)
    }

    private fun startForegroundCompat() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setShowBadge(false)
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openCardIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OverlayService::class.java).apply { action = ACTION_OPEN_CARD },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, OverlayService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bubble)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openAppIntent)
            .addAction(R.drawable.ic_bubble, getString(R.string.action_new_doubt), openCardIntent)
            .addAction(R.drawable.ic_close, getString(R.string.action_stop), stopIntent)
            .build()

        val hasAudio = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgsType = if (hasAudio) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            startForeground(NOTIFICATION_ID, notification, fgsType)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasAudio) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun initOverlayViews() {
        val themedContext = ContextThemeWrapper(this, R.style.Theme_DoubtBubble)
        val inflater = LayoutInflater.from(themedContext)

        bubbleBinding = OverlayBubbleBinding.inflate(inflater)
        closeTargetBinding = OverlayCloseTargetBinding.inflate(inflater)
        cardBinding = OverlayCardBinding.inflate(inflater)

        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels
        val screenH = metrics.heightPixels

        bubbleParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - dp(72)
            y = screenH / 3
        }

        closeTargetParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(32)
        }

        // Pre-attach close target as GONE to avoid frame drops when dragging starts
        closeTargetBinding.root.visibility = View.GONE
        windowManager.addView(closeTargetBinding.root, closeTargetParams)
        isCloseTargetAttached = true

        val initialWidth = fullCardWidth(screenW)
        cardParams = WindowManager.LayoutParams(
            initialWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screenW - initialWidth) / 2
            y = dp(36)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }

        setupBubbleTouch()
        setupCardControls()
        setupCardImeAndBackSync()
        restoreDraft()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupBubbleTouch() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0
        var startY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var dragging = false
        var overCloseTarget = false
        val targetLoc = IntArray(2)

        bubbleBinding.root.setOnTouchListener { _, event ->
            val metrics = resources.displayMetrics
            val screenW = metrics.widthPixels
            val screenH = metrics.heightPixels

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    startX = bubbleParams.x
                    startY = bubbleParams.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    dragging = false
                    overCloseTarget = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                        showCloseTarget()
                    }
                    if (dragging) {
                        bubbleParams.x = (startX + dx).coerceIn(0, (screenW - dp(60)).coerceAtLeast(0))
                        bubbleParams.y = (startY + dy).coerceIn(0, (screenH - dp(80)).coerceAtLeast(0))
                        if (isBubbleAttached) {
                            windowManager.updateViewLayout(bubbleBinding.root, bubbleParams)
                        }
                        closeTargetBinding.ivCloseTarget.getLocationOnScreen(targetLoc)
                        val targetW = closeTargetBinding.ivCloseTarget.width.takeIf { it > 0 } ?: dp(60)
                        val targetH = closeTargetBinding.ivCloseTarget.height.takeIf { it > 0 } ?: dp(60)
                        val targetCenterX = targetLoc[0] + targetW / 2f
                        val targetCenterY = targetLoc[1] + targetH / 2f
                        val dist = hypot(
                            (event.rawX - targetCenterX).toDouble(),
                            (event.rawY - targetCenterY).toDouble()
                        )
                        val isOver = dist <= dp(68)
                        if (isOver != overCloseTarget) {
                            overCloseTarget = isOver
                            updateCloseTargetHighlight(isOver)
                            if (isOver) {
                                bubbleBinding.root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            }
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    hideCloseTarget()
                    if (!dragging) {
                        showCard()
                    } else if (overCloseTarget) {
                        stopSelf()
                    } else {
                        snapBubbleToEdge()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    hideCloseTarget()
                    if (dragging) {
                        snapBubbleToEdge()
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun snapBubbleToEdge() {
        if (!isBubbleAttached) return
        val screenW = resources.displayMetrics.widthPixels
        val bubbleW = bubbleBinding.root.width.takeIf { it > 0 } ?: dp(64)
        val margin = dp(10)
        val targetX = if (bubbleParams.x + bubbleW / 2 < screenW / 2) {
            margin
        } else {
            (screenW - bubbleW - margin).coerceAtLeast(margin)
        }
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofInt(bubbleParams.x, targetX).apply {
            duration = 200L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (isBubbleAttached) {
                    bubbleParams.x = anim.animatedValue as Int
                    windowManager.updateViewLayout(bubbleBinding.root, bubbleParams)
                }
            }
            start()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachCardDragListener(dragHandle: View) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0
        var startY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var dragging = false

        dragHandle.setOnTouchListener { _, event ->
            val metrics = resources.displayMetrics
            val screenW = metrics.widthPixels
            val screenH = metrics.heightPixels

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = cardParams.x
                    startY = cardParams.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    dragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging && isCardAttached) {
                        val minVisibleH = if (isMiniBarMode) dp(56) else dp(120)
                        cardParams.x = (startX + dx).coerceIn(0, (screenW - cardParams.width).coerceAtLeast(0))
                        cardParams.y = (startY + dy).coerceIn(0, (screenH - minVisibleH).coerceAtLeast(0))
                        preKeyboardCardY = null
                        if (isMiniBarMode) {
                            userDraggedMiniBar = true
                        }
                        windowManager.updateViewLayout(cardBinding.root, cardParams)
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun setupCardControls() {
        attachCardDragListener(cardBinding.layoutCardHeader)
        attachCardDragListener(cardBinding.layoutMiniDragHandle)

        cardBinding.etTitle.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!isUpdatingFromSpeech) {
                    saveDraft()
                }
            }
        })

        cardBinding.etDoubt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!isUpdatingFromSpeech) {
                    committedDoubtText = s?.toString().orEmpty()
                    latestPartialText = ""
                    saveDraft()
                }
            }
        })

        cardBinding.chipGroupSubject.setOnCheckedStateChangeListener { _, _ ->
            saveDraft()
        }

        cardBinding.etTitle.setOnClickListener {
            if (!isKeyboardShown) {
                preferFullCardWithKeyboard = true
                isMiniBarMode = false
                setKeyboardMode(showKeyboard = true, targetEditText = cardBinding.etTitle)
            }
        }
        cardBinding.etDoubt.setOnClickListener {
            if (!isKeyboardShown) {
                openKeyboardForDoubt()
            }
        }

        cardBinding.btnMic.setOnClickListener { toggleVoiceDictation() }
        cardBinding.btnKeyboard.setOnClickListener {
            if (isKeyboardShown) {
                setKeyboardMode(showKeyboard = false)
            } else {
                openKeyboardForDoubt()
            }
        }

        cardBinding.btnMiniBar.setOnClickListener {
            isCardExpanded = false
            preferFullCardWithKeyboard = false
            userDraggedMiniBar = false
            enterMiniBarMode(ensureKeyboardOpen = true)
        }

        cardBinding.btnMiniExpand.setOnClickListener {
            preferFullCardWithKeyboard = true
            isMiniBarMode = false
            isCardExpanded = false
            userDraggedMiniBar = false
            val screenW = resources.displayMetrics.widthPixels
            cardParams.x = (screenW - fullCardWidth(screenW)) / 2
            applyCardSize()
            cardBinding.root.post {
                repositionCardForImeIfNeeded()
            }
        }

        cardBinding.btnMiniSave.setOnClickListener { saveCurrentDoubt() }
        cardBinding.btnMiniClose.setOnClickListener { collapseToBubble(clearDraft = true) }

        cardBinding.btnExpandToggle.setOnClickListener {
            isMiniBarMode = false
            isCardExpanded = !isCardExpanded
            applyCardSize()
            cardBinding.root.post {
                repositionCardForImeIfNeeded()
            }
        }

        cardBinding.btnMinimize.setOnClickListener {
            collapseToBubble(clearDraft = false)
        }

        cardBinding.btnCancel.setOnClickListener {
            collapseToBubble(clearDraft = true)
        }

        cardBinding.btnClear.setOnClickListener {
            clearCardFields()
        }

        cardBinding.btnSave.setOnClickListener {
            saveCurrentDoubt()
        }
    }

    private fun openKeyboardForDoubt() {
        if (!isMiniBarMode && !isCardExpanded && !preferFullCardWithKeyboard) {
            enterMiniBarMode(ensureKeyboardOpen = true)
        } else {
            setKeyboardMode(showKeyboard = true, targetEditText = cardBinding.etDoubt)
        }
    }

    private fun prepareMiniBarEntryPosition() {
        val screenH = resources.displayMetrics.heightPixels
        if (!isMiniBarMode && preKeyboardCardY == null) {
            preKeyboardCardY = cardParams.y
        }
        val imeTop = lastKnownImeTopCardY
        cardParams.y = if (imeTop != null) {
            (imeTop - dp(56) - dp(6)).coerceAtLeast(dp(8))
        } else {
            // Place near the bottom initially so IME overlap reports exact imeBottom insets
            (screenH - dp(80)).coerceAtLeast(dp(8))
        }
    }

    private fun enterMiniBarMode(ensureKeyboardOpen: Boolean) {
        if (isMicActive) {
            stopVoiceDictation()
        }
        prepareMiniBarEntryPosition()
        isMiniBarMode = true
        if (ensureKeyboardOpen && !isKeyboardShown) {
            setKeyboardMode(showKeyboard = true, targetEditText = cardBinding.etDoubt)
        } else {
            applyCardSize()
            if (isKeyboardShown && isCardAttached && !cardBinding.etDoubt.hasFocus()) {
                focusAndShowIme(cardBinding.etDoubt)
            }
            cardBinding.root.post {
                repositionCardForImeIfNeeded()
            }
        }
    }

    private fun setupCardImeAndBackSync() {
        val backKeyListener = View.OnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && isKeyboardShown) {
                setKeyboardMode(showKeyboard = false)
                true
            } else {
                false
            }
        }
        cardBinding.root.setOnKeyListener(backKeyListener)
        cardBinding.etTitle.setOnKeyListener(backKeyListener)
        cardBinding.etDoubt.setOnKeyListener(backKeyListener)

        cardBinding.root.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            val newH = bottom - top
            val oldH = oldBottom - oldTop
            if (newH > 0 && newH != oldH && isCardAttached) {
                cardBinding.root.post {
                    repositionCardForImeIfNeeded()
                }
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(cardBinding.root) { _, insets ->
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom

            if (imeVisible && isKeyboardShown && isCardAttached) {
                if (imeBottom > 0) {
                    val cardH = cardBinding.root.height.takeIf { it > 0 }
                        ?: if (isMiniBarMode) dp(56) else dp(300)
                    val imeTop = cardParams.y + cardH - imeBottom
                    lastKnownImeTopCardY = imeTop
                    repositionCardForImeIfNeeded()
                }
            } else if (wasImeVisible && !imeVisible && isKeyboardShown) {
                // User dismissed keyboard via IME down-arrow or Back
                lastKnownImeTopCardY = null
                setKeyboardMode(showKeyboard = false)
            }
            wasImeVisible = imeVisible
            insets
        }
    }

    private fun repositionCardForImeIfNeeded() {
        if (!isCardAttached || !isKeyboardShown) return
        val imeTop = lastKnownImeTopCardY ?: return
        val cardH = cardBinding.root.height.takeIf { it > 0 }
            ?: if (isMiniBarMode) dp(56) else dp(300)

        if (isMiniBarMode) {
            if (!userDraggedMiniBar) {
                val targetY = (imeTop - cardH - dp(6)).coerceAtLeast(dp(8))
                if (abs(cardParams.y - targetY) > dp(2)) {
                    cardParams.y = targetY
                    windowManager.updateViewLayout(cardBinding.root, cardParams)
                }
            }
        } else {
            val maxAllowedY = (imeTop - cardH - dp(8)).coerceAtLeast(dp(8))
            if (cardParams.y > maxAllowedY) {
                if (preKeyboardCardY == null) {
                    preKeyboardCardY = cardParams.y
                }
                cardParams.y = maxAllowedY
                windowManager.updateViewLayout(cardBinding.root, cardParams)
            }
        }
    }

    private fun showBubble() {
        if (isCardAttached) {
            isCardAttached = false
            removeViewImmediateSafe(cardBinding.root, true)
        }
        if (!isBubbleAttached) {
            val metrics = resources.displayMetrics
            bubbleParams.x = bubbleParams.x.coerceIn(0, (metrics.widthPixels - dp(60)).coerceAtLeast(0))
            bubbleParams.y = bubbleParams.y.coerceIn(0, (metrics.heightPixels - dp(80)).coerceAtLeast(0))
            windowManager.addView(bubbleBinding.root, bubbleParams)
            isBubbleAttached = true
        }
    }

    private fun showCard() {
        clearPendingFocusListener()
        if (isBubbleAttached) {
            isBubbleAttached = false
            removeViewImmediateSafe(bubbleBinding.root, true)
        }
        hideCloseTarget()

        val nextNum = repository.peekNextDoubtNumberForToday()
        cardBinding.etTitle.hint = "Title (optional, auto Doubt $nextNum)"

        // Default to slim Mini-Bar above the soft keyboard with etDoubt focused
        isCardExpanded = false
        isMiniBarMode = true
        preferFullCardWithKeyboard = false
        userDraggedMiniBar = false
        wasImeVisible = false
        lastKnownImeTopCardY = null
        preKeyboardCardY = dp(36)

        prepareMiniBarEntryPosition()
        applyKeyboardFlags(showKeyboard = true)
        applyCardSizeParamsOnly()

        if (!isCardAttached) {
            windowManager.addView(cardBinding.root, cardParams)
            isCardAttached = true
        } else {
            windowManager.updateViewLayout(cardBinding.root, cardParams)
        }

        requestFocusAndShowImeWhenReady(cardBinding.etDoubt)
    }

    private fun collapseToBubble(clearDraft: Boolean) {
        clearPendingFocusListener()
        stopVoiceDictation()
        wasImeVisible = false
        lastKnownImeTopCardY = null
        preKeyboardCardY = null
        isMiniBarMode = true
        isCardExpanded = false
        preferFullCardWithKeyboard = false
        userDraggedMiniBar = false

        cardBinding.etTitle.clearFocus()
        cardBinding.etDoubt.clearFocus()
        if (isCardAttached) {
            try {
                imm.hideSoftInputFromWindow(cardBinding.root.windowToken, 0)
            } catch (_: Exception) {
            }
        }
        applyKeyboardFlags(showKeyboard = false)

        if (clearDraft) {
            clearCardFields()
        }
        showBubble()
    }

    private fun showCloseTarget() {
        updateCloseTargetHighlight(false)
        closeTargetBinding.root.visibility = View.VISIBLE
    }

    private fun hideCloseTarget() {
        closeTargetBinding.root.visibility = View.GONE
    }

    private fun updateCloseTargetHighlight(active: Boolean) {
        closeTargetBinding.ivCloseTarget.setBackgroundResource(
            if (active) R.drawable.bg_close_target_active else R.drawable.bg_close_target
        )
        val scale = if (active) 1.18f else 1.0f
        closeTargetBinding.ivCloseTarget.scaleX = scale
        closeTargetBinding.ivCloseTarget.scaleY = scale
    }

    private fun fullCardWidth(screenW: Int): Int {
        return if (isCardExpanded) {
            minOf((screenW * 0.94f).toInt(), dp(480))
        } else {
            minOf((screenW * 0.88f).toInt(), dp(400))
        }
    }

    private fun applyCardSizeParamsOnly() {
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels
        val bodyParams = cardBinding.layoutBodyRow.layoutParams as LinearLayout.LayoutParams
        val doubtParams = cardBinding.etDoubt.layoutParams as LinearLayout.LayoutParams

        if (isMiniBarMode) {
            cardBinding.cardRoot.setPadding(dp(6), dp(6), dp(6), dp(6))
            cardBinding.layoutCardHeader.visibility = View.GONE
            cardBinding.etTitle.visibility = View.GONE
            cardBinding.layoutSideRail.visibility = View.GONE
            cardBinding.scrollChips.visibility = View.GONE
            cardBinding.layoutFullActions.visibility = View.GONE

            cardBinding.layoutMiniDragHandle.visibility = View.VISIBLE
            cardBinding.layoutMiniActions.visibility = View.VISIBLE

            cardBinding.layoutBodyRow.gravity = Gravity.CENTER_VERTICAL
            bodyParams.topMargin = 0
            bodyParams.height = LinearLayout.LayoutParams.WRAP_CONTENT
            bodyParams.weight = 0f

            doubtParams.height = LinearLayout.LayoutParams.WRAP_CONTENT
            cardBinding.etDoubt.layoutParams = doubtParams
            cardBinding.etDoubt.minHeight = dp(38)
            cardBinding.etDoubt.maxLines = 2
            cardBinding.etDoubt.gravity = Gravity.CENTER_VERTICAL or Gravity.START
            cardBinding.etDoubt.setPadding(dp(8), dp(6), dp(8), dp(6))
            cardBinding.etDoubt.hint = getString(R.string.hint_doubt_mini)
            cardBinding.etDoubt.isVerticalScrollBarEnabled = true

            cardParams.width = minOf(screenW - dp(12), dp(540))
            cardParams.height = WindowManager.LayoutParams.WRAP_CONTENT
            if (!userDraggedMiniBar) {
                cardParams.x = (screenW - cardParams.width) / 2
            } else {
                cardParams.x = cardParams.x.coerceIn(0, (screenW - cardParams.width).coerceAtLeast(0))
            }
        } else {
            cardBinding.cardRoot.setPadding(dp(12), dp(12), dp(12), dp(12))
            cardBinding.layoutCardHeader.visibility = View.VISIBLE
            cardBinding.etTitle.visibility = View.VISIBLE
            cardBinding.layoutSideRail.visibility = View.VISIBLE
            cardBinding.scrollChips.visibility = View.VISIBLE
            cardBinding.layoutFullActions.visibility = View.VISIBLE

            cardBinding.layoutMiniDragHandle.visibility = View.GONE
            cardBinding.layoutMiniActions.visibility = View.GONE

            cardBinding.layoutBodyRow.gravity = Gravity.TOP
            bodyParams.topMargin = dp(8)

            doubtParams.height = LinearLayout.LayoutParams.MATCH_PARENT
            cardBinding.etDoubt.layoutParams = doubtParams
            cardBinding.etDoubt.minHeight = dp(96)
            cardBinding.etDoubt.maxLines = Int.MAX_VALUE
            cardBinding.etDoubt.gravity = Gravity.TOP or Gravity.START
            cardBinding.etDoubt.setPadding(dp(10), dp(10), dp(10), dp(10))
            cardBinding.etDoubt.hint = getString(R.string.hint_doubt)

            if (isCardExpanded) {
                cardParams.width = fullCardWidth(screenW)
                cardParams.height = (metrics.heightPixels * 0.62f).toInt()
                bodyParams.height = 0
                bodyParams.weight = 1f
                cardBinding.btnExpandToggle.setImageResource(R.drawable.ic_shrink)
            } else {
                cardParams.width = fullCardWidth(screenW)
                cardParams.height = WindowManager.LayoutParams.WRAP_CONTENT
                bodyParams.height = dp(112)
                bodyParams.weight = 0f
                cardBinding.btnExpandToggle.setImageResource(R.drawable.ic_expand)
            }
            cardParams.x = cardParams.x.coerceIn(0, (screenW - cardParams.width).coerceAtLeast(0))
        }

        cardBinding.layoutBodyRow.layoutParams = bodyParams
    }

    private fun applyCardSize() {
        applyCardSizeParamsOnly()
        if (isCardAttached) {
            windowManager.updateViewLayout(cardBinding.root, cardParams)
        }
    }

    private fun applyKeyboardFlags(showKeyboard: Boolean) {
        isKeyboardShown = showKeyboard
        if (showKeyboard) {
            cardParams.flags = cardParams.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            cardBinding.etTitle.showSoftInputOnFocus = true
            cardBinding.etDoubt.showSoftInputOnFocus = true
            cardBinding.btnKeyboard.setImageResource(R.drawable.ic_keyboard_hide)
            cardBinding.btnKeyboard.setBackgroundResource(R.drawable.bg_rail_btn_active)
            cardBinding.btnKeyboard.setColorFilter(ContextCompat.getColor(this, android.R.color.white))
        } else {
            cardParams.flags = cardParams.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            cardBinding.etTitle.showSoftInputOnFocus = false
            cardBinding.etDoubt.showSoftInputOnFocus = false
            cardBinding.btnKeyboard.setImageResource(R.drawable.ic_keyboard)
            cardBinding.btnKeyboard.setBackgroundResource(R.drawable.bg_rail_btn)
            cardBinding.btnKeyboard.setColorFilter(ContextCompat.getColor(this, R.color.on_primary_container))
        }
    }

    private fun clearPendingFocusListener() {
        val listener = focusListener
        if (listener != null) {
            cardBinding.root.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
            focusListener = null
        }
        pendingFocusTarget = null
    }

    private fun setKeyboardMode(showKeyboard: Boolean, targetEditText: EditText? = null) {
        clearPendingFocusListener()
        if (!showKeyboard) {
            wasImeVisible = false
            preferFullCardWithKeyboard = false
            cardBinding.etTitle.clearFocus()
            cardBinding.etDoubt.clearFocus()
            if (isCardAttached) {
                try {
                    imm.hideSoftInputFromWindow(cardBinding.root.windowToken, 0)
                } catch (_: Exception) {
                }
            }
            if (isMiniBarMode) {
                if (!userDraggedMiniBar) {
                    val screenH = resources.displayMetrics.heightPixels
                    val barH = cardBinding.root.height.takeIf { it > 0 } ?: dp(56)
                    cardParams.y = (screenH - barH - dp(20)).coerceAtLeast(dp(8))
                }
            } else {
                preKeyboardCardY?.let { savedY ->
                    val maxY = (resources.displayMetrics.heightPixels - dp(120)).coerceAtLeast(0)
                    cardParams.y = savedY.coerceIn(0, maxY)
                    preKeyboardCardY = null
                }
            }
        }

        applyKeyboardFlags(showKeyboard)
        applyCardSizeParamsOnly()

        if (isCardAttached) {
            windowManager.updateViewLayout(cardBinding.root, cardParams)
        }

        if (showKeyboard && targetEditText != null && isCardAttached) {
            requestFocusAndShowImeWhenReady(targetEditText)
        }
    }

    private fun requestFocusAndShowImeWhenReady(targetEditText: EditText) {
        clearPendingFocusListener()
        targetEditText.requestFocus()
        if (cardBinding.root.hasWindowFocus()) {
            focusAndShowIme(targetEditText)
        } else {
            pendingFocusTarget = targetEditText
            val listener = object : ViewTreeObserver.OnWindowFocusChangeListener {
                override fun onWindowFocusChanged(hasFocus: Boolean) {
                    if (hasFocus) {
                        cardBinding.root.viewTreeObserver.removeOnWindowFocusChangeListener(this)
                        focusListener = null
                        val target = pendingFocusTarget
                        pendingFocusTarget = null
                        if (target != null && isCardAttached && isKeyboardShown) {
                            target.post {
                                if (isCardAttached && isKeyboardShown) {
                                    focusAndShowIme(target)
                                }
                            }
                        }
                    }
                }
            }
            focusListener = listener
            cardBinding.root.viewTreeObserver.addOnWindowFocusChangeListener(listener)
        }
    }

    private fun focusAndShowIme(target: EditText) {
        target.requestFocus()
        target.setSelection(target.text?.length ?: 0)
        imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun toggleVoiceDictation() {
        if (isMicActive) {
            stopVoiceDictation()
            return
        }

        val hasAudio = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasAudio) {
            Toast.makeText(
                this,
                "Grant Microphone permission in DoubtBubble app to use voice input",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(
                this,
                "Speech recognition is not available on this device",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        if (isKeyboardShown) {
            setKeyboardMode(showKeyboard = false)
        }

        committedDoubtText = cardBinding.etDoubt.text?.toString().orEmpty()
        latestPartialText = ""
        consecutiveSilentTimeouts = 0
        isMicActive = true
        updateMicUi(active = true)
        startListeningCycle()
    }

    private fun stopVoiceDictation() {
        isMicActive = false
        latestPartialText = ""
        consecutiveSilentTimeouts = 0
        mainHandler.removeCallbacks(restartListeningRunnable)
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {
        }
        updateMicUi(active = false)
    }

    private fun updateMicUi(active: Boolean) {
        if (active) {
            cardBinding.tvMicStatus.visibility = View.VISIBLE
            cardBinding.tvCardHeader.text = "Listening…"
            cardBinding.btnMic.setImageResource(R.drawable.ic_mic_off)
            cardBinding.btnMic.setBackgroundResource(R.drawable.bg_rail_btn_active)
            cardBinding.btnMic.setColorFilter(ContextCompat.getColor(this, android.R.color.white))
        } else {
            cardBinding.tvMicStatus.visibility = View.GONE
            cardBinding.tvCardHeader.text = "New Doubt"
            cardBinding.btnMic.setImageResource(R.drawable.ic_mic)
            cardBinding.btnMic.setBackgroundResource(R.drawable.bg_rail_btn)
            cardBinding.btnMic.setColorFilter(ContextCompat.getColor(this, R.color.on_primary_container))
            cardBinding.btnMic.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
        }
    }

    private fun ensureSpeechRecognizer(): SpeechRecognizer {
        val existing = speechRecognizer
        if (existing != null) return existing

        return SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() {
                    consecutiveSilentTimeouts = 0
                }
                override fun onRmsChanged(rmsdB: Float) {
                    if (!isMicActive) return
                    val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                    val scale = 1.0f + norm * 0.16f
                    cardBinding.btnMic.animate().scaleX(scale).scaleY(scale).setDuration(80L).start()
                }
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!isMicActive) return
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                    if (partial.isNotBlank()) {
                        consecutiveSilentTimeouts = 0
                        latestPartialText = partial
                        val combined = joinSpeechText(committedDoubtText, partial)
                        setDoubtTextFromSpeech(combined)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val spoken = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                    val toCommit = spoken.ifBlank { latestPartialText }
                    latestPartialText = ""
                    if (toCommit.isNotBlank()) {
                        consecutiveSilentTimeouts = 0
                        committedDoubtText = joinSpeechText(committedDoubtText, toCommit)
                        saveDraft()
                    }
                    setDoubtTextFromSpeech(committedDoubtText)

                    if (isMicActive) {
                        mainHandler.removeCallbacks(restartListeningRunnable)
                        mainHandler.postDelayed(restartListeningRunnable, 150L)
                    }
                }

                override fun onError(error: Int) {
                    if (!isMicActive) return
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                            if (latestPartialText.isNotBlank()) {
                                committedDoubtText = joinSpeechText(committedDoubtText, latestPartialText)
                                latestPartialText = ""
                                consecutiveSilentTimeouts = 0
                                saveDraft()
                            } else {
                                consecutiveSilentTimeouts++
                            }
                            setDoubtTextFromSpeech(committedDoubtText)

                            if (consecutiveSilentTimeouts >= MAX_SILENT_TIMEOUTS) {
                                stopVoiceDictation()
                                Toast.makeText(
                                    this@OverlayService,
                                    "Mic paused (no speech) — tap Mic to resume",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                mainHandler.removeCallbacks(restartListeningRunnable)
                                mainHandler.postDelayed(restartListeningRunnable, 250L)
                            }
                        }
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                            mainHandler.removeCallbacks(restartListeningRunnable)
                            mainHandler.postDelayed(restartListeningRunnable, 250L)
                        }
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                            stopVoiceDictation()
                            Toast.makeText(
                                this@OverlayService,
                                "Microphone permission required for voice dictation",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        else -> {
                            try {
                                speechRecognizer?.destroy()
                            } catch (_: Exception) {
                            }
                            speechRecognizer = null
                            mainHandler.removeCallbacks(restartListeningRunnable)
                            mainHandler.postDelayed(restartListeningRunnable, 400L)
                        }
                    }
                }
            })
            speechRecognizer = this
        }
    }

    private fun startListeningCycle() {
        if (!isMicActive) return
        try {
            val recognizer = ensureSpeechRecognizer()
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
            }
            recognizer.startListening(intent)
        } catch (_: Exception) {
            stopVoiceDictation()
        }
    }

    private fun setDoubtTextFromSpeech(text: String) {
        isUpdatingFromSpeech = true
        cardBinding.etDoubt.setText(text)
        cardBinding.etDoubt.setSelection(text.length)
        isUpdatingFromSpeech = false
    }

    private fun joinSpeechText(base: String, addition: String): String {
        val cleanAdd = addition.trim()
        if (cleanAdd.isEmpty()) return base
        if (base.isBlank()) return cleanAdd
        return if (base.endsWith(" ") || base.endsWith("\n")) {
            "$base$cleanAdd"
        } else {
            "$base $cleanAdd"
        }
    }

    private fun saveDraft() {
        draftPrefs.edit()
            .putString(KEY_DRAFT_TITLE, cardBinding.etTitle.text?.toString().orEmpty())
            .putString(KEY_DRAFT_CONTENT, committedDoubtText)
            .putInt(KEY_DRAFT_SUBJECT_ID, cardBinding.chipGroupSubject.checkedChipId)
            .apply()
    }

    private fun restoreDraft() {
        val title = draftPrefs.getString(KEY_DRAFT_TITLE, "").orEmpty()
        val content = draftPrefs.getString(KEY_DRAFT_CONTENT, "").orEmpty()
        val subjectId = draftPrefs.getInt(KEY_DRAFT_SUBJECT_ID, View.NO_ID)

        isUpdatingFromSpeech = true
        if (title.isNotEmpty()) cardBinding.etTitle.setText(title)
        if (content.isNotEmpty()) {
            committedDoubtText = content
            cardBinding.etDoubt.setText(content)
        }
        isUpdatingFromSpeech = false

        if (subjectId != View.NO_ID) {
            cardBinding.chipGroupSubject.check(subjectId)
        }
    }

    private fun clearCardFields() {
        committedDoubtText = ""
        latestPartialText = ""
        isUpdatingFromSpeech = true
        cardBinding.etTitle.setText("")
        cardBinding.etDoubt.setText("")
        isUpdatingFromSpeech = false
        cardBinding.chipGroupSubject.clearCheck()
        draftPrefs.edit().clear().apply()
    }

    private fun saveCurrentDoubt() {
        val title = cardBinding.etTitle.text?.toString().orEmpty()
        val content = cardBinding.etDoubt.text?.toString().orEmpty()
        if (title.isBlank() && content.isBlank()) {
            Toast.makeText(this, "Enter or dictate a doubt first", Toast.LENGTH_SHORT).show()
            return
        }

        val subject = when (cardBinding.chipGroupSubject.checkedChipId) {
            R.id.chipMath -> "Math"
            R.id.chipScience -> "Science"
            R.id.chipSst -> "SST"
            R.id.chipEnglish -> "English"
            R.id.chipOther -> "Other"
            else -> ""
        }

        val result = repository.addDoubt(
            rawTitle = title,
            content = content,
            subject = subject
        )

        val toastText = if (result.wasAutoNamed) {
            "Saved as Doubt #${result.dayDoubtNumber}"
        } else {
            "Saved as \"${result.item.title}\""
        }
        Toast.makeText(this, toastText, Toast.LENGTH_SHORT).show()

        collapseToBubble(clearDraft = true)
    }

    private fun removeViewImmediateSafe(view: View, attached: Boolean) {
        if (attached) {
            try {
                windowManager.removeViewImmediate(view)
            } catch (_: Exception) {
                try {
                    windowManager.removeView(view)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    companion object {
        private const val CHANNEL_ID = "doubt_bubble_overlay_channel"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "com.romit.doubtbubble.action.STOP"
        private const val ACTION_OPEN_CARD = "com.romit.doubtbubble.action.OPEN_CARD"
        private const val DRAFT_PREFS = "doubt_bubble_draft"
        private const val KEY_DRAFT_TITLE = "draft_title"
        private const val KEY_DRAFT_CONTENT = "draft_content"
        private const val KEY_DRAFT_SUBJECT_ID = "draft_subject_id"
        private const val MAX_SILENT_TIMEOUTS = 3

        @Volatile
        var isRunning: Boolean = false
            private set

        private val mainHandler = Handler(Looper.getMainLooper())
        private val runningListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

        fun addRunningListener(listener: (Boolean) -> Unit) {
            runningListeners.addIfAbsent(listener)
        }

        fun removeRunningListener(listener: (Boolean) -> Unit) {
            runningListeners.remove(listener)
        }

        private fun notifyRunningChanged(running: Boolean) {
            mainHandler.post {
                for (listener in runningListeners) {
                    listener(running)
                }
            }
        }
    }
}
