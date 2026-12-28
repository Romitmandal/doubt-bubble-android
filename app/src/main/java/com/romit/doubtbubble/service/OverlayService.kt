package com.romit.doubtbubble.service

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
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
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.romit.doubtbubble.R
import com.romit.doubtbubble.data.DoubtRepository
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.databinding.OverlayActionPillBinding
import com.romit.doubtbubble.databinding.OverlayBubbleBinding
import com.romit.doubtbubble.databinding.OverlayCaptureBarBinding
import com.romit.doubtbubble.databinding.OverlayCardBinding
import com.romit.doubtbubble.databinding.OverlayCloseTargetBinding
import com.romit.doubtbubble.databinding.OverlaySessionDialBinding
import com.romit.doubtbubble.model.DoubtItem
import com.romit.doubtbubble.ui.MainActivity
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.hypot

class OverlayService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var repository: DoubtRepository
    private lateinit var sessionPrefs: SessionPrefs
    private lateinit var imm: InputMethodManager
    private lateinit var draftPrefs: SharedPreferences
    private lateinit var screenCaptureHelper: ScreenCaptureHelper

    private lateinit var bubbleBinding: OverlayBubbleBinding
    private lateinit var actionPillBinding: OverlayActionPillBinding
    private lateinit var captureBarBinding: OverlayCaptureBarBinding
    private lateinit var closeTargetBinding: OverlayCloseTargetBinding
    private lateinit var cardBinding: OverlayCardBinding
    private lateinit var dialBinding: OverlaySessionDialBinding
    private lateinit var radialArcMenuView: RadialArcMenuView

    private lateinit var bubbleParams: WindowManager.LayoutParams
    private lateinit var actionPillParams: WindowManager.LayoutParams
    private lateinit var captureBarParams: WindowManager.LayoutParams
    private lateinit var closeTargetParams: WindowManager.LayoutParams
    private lateinit var cardParams: WindowManager.LayoutParams
    private lateinit var dialParams: WindowManager.LayoutParams
    private lateinit var radialArcMenuParams: WindowManager.LayoutParams

    private var isBubbleAttached = false
    private var isActionPillAttached = false
    private var isCaptureBarAttached = false
    private var isCloseTargetAttached = false
    private var isCardAttached = false
    private var isDialAttached = false
    private var isArcMenuAttached = false
    private var isArcMenuActive = false
    private var pendingVaultAfterProjection = false
    private var isServiceDestroyed = false
    private var isSavingDoubt = false
    private var isBubbleDockedRight = true

    private var isExpanded = false
    private var isMiniBarMode = true
    private var userDraggedMiniBar = false
    private var isKeyboardShown = false
    private var wasImeVisible = false
    private var preKeyboardCardY: Int? = null
    private var lastKnownImeTopCardY: Int? = null
    private var pendingFocusTarget: EditText? = null
    private var focusListener: ViewTreeObserver.OnWindowFocusChangeListener? = null
    private var snapAnimator: ValueAnimator? = null

    private var pendingDialReturnToMiniBar = true
    private var currentDialLabel = ""

    private val uiHandler = Handler(Looper.getMainLooper())
    private var pendingSingleTapRunnable: Runnable? = null
    private var pendingArcHoldRunnable: Runnable? = null
    private val actionPillAutoDismissRunnable = Runnable { hideActionPill() }
    private val captureBarAutoDismissRunnable = Runnable {
        if (captureBarBinding.layoutDoubtNoteInput.visibility == View.VISIBLE ||
            captureBarBinding.layoutQNumberInput.visibility == View.VISIBLE
        ) {
            return@Runnable
        }
        dismissCaptureBar()
    }

    private var lastCapturedItemId: String? = null
    private var lastCaptureNumber: Int = 0
    private var lastCaptureCategory: String = DoubtItem.CATEGORY_SKIPPED_OR
    private var lastCapturePrefix: String = ""
    private var lastCaptureSection: String = ""
    private var lastCaptureQNum: String = ""
    private var lastAppliedThemeSignature: String = ""

    private val sessionPrefsThemeListener: () -> Unit = {
        if (!isServiceDestroyed) {
            val currentSig = sessionPrefs.themeSignature
            if (currentSig != lastAppliedThemeSignature) {
                lastAppliedThemeSignature = currentSig
                applyCardThemeColors()
            }
            if (::cardBinding.isInitialized && isCardAttached) {
                renderSessionStrip()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        isServiceDestroyed = false
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "Overlay permission missing; stopping OverlayService safely")
            isRunning = false
            hasActiveProjection = false
            notifyRunningChanged(false)
            stopSelf()
            return
        }
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        repository = DoubtRepository.getInstance(this)
        sessionPrefs = SessionPrefs.getInstance(this)
        imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        draftPrefs = getSharedPreferences(DRAFT_PREFS, Context.MODE_PRIVATE)

        screenCaptureHelper = ScreenCaptureHelper(this) {
            hasActiveProjection = false
            if (isServiceDestroyed) return@ScreenCaptureHelper
            startForegroundCompat(includeMediaProjection = false)
            notifyRunningChanged(isRunning)
            Toast.makeText(
                this,
                "Screen capture stopped — tap Enable Capture in DoubtBubble",
                Toast.LENGTH_SHORT
            ).show()
        }

        if (!startForegroundCompat(includeMediaProjection = false)) {
            Log.w(TAG, "Unable to enter foreground; stopping OverlayService safely")
            isRunning = false
            hasActiveProjection = false
            notifyRunningChanged(false)
            stopSelf()
            return
        }
        lastAppliedThemeSignature = sessionPrefs.themeSignature
        sessionPrefs.addListener(sessionPrefsThemeListener)
        initOverlayViews()
        if (!showBubble()) {
            stopSelf()
            return
        }

        isRunning = true
        hasActiveProjection = false
        notifyRunningChanged(true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!Settings.canDrawOverlays(this) || !::bubbleBinding.isInitialized || !::screenCaptureHelper.isInitialized) {
            Log.w(TAG, "Overlay permission revoked or service uninitialized; stopping OverlayService safely")
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_OPEN_CARD -> {
                if (!isCardAttached && !isDialAttached) {
                    showCard()
                }
            }
            ACTION_PROJECTION_DECLINED -> {
                pendingVaultAfterProjection = false
            }
            ACTION_SET_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_PROJECTION_RESULT_CODE, Activity.RESULT_CANCELED)
                val projData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
                }
                if (resultCode == Activity.RESULT_OK && projData != null) {
                    val fgsReady = startForegroundCompat(includeMediaProjection = true)
                    val ok = if (fgsReady) {
                        screenCaptureHelper.setProjection(resultCode, projData)
                    } else {
                        false
                    }
                    hasActiveProjection = ok
                    notifyRunningChanged(isRunning)
                    if (ok) {
                        val captureForVault = pendingVaultAfterProjection
                        pendingVaultAfterProjection = false
                        Toast.makeText(
                            this,
                            if (captureForVault) "Capture ready — capturing to Vault…" else "Private screenshot capture ready",
                            Toast.LENGTH_SHORT
                        ).show()
                        if (captureForVault) {
                            uiHandler.postDelayed({
                                if (!isServiceDestroyed && isRunning && screenCaptureHelper.isReady) {
                                    triggerScreenshotCapture(DoubtItem.CATEGORY_DOUBT, openVaultPickerAfter = true)
                                }
                            }, 650L)
                        }
                    } else {
                        pendingVaultAfterProjection = false
                        startForegroundCompat(includeMediaProjection = false)
                        Toast.makeText(
                            this,
                            "Could not start screen capture — try again",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                } else {
                    pendingVaultAfterProjection = false
                }
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (isServiceDestroyed || !::screenCaptureHelper.isInitialized || !::bubbleBinding.isInitialized) return
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels
        val screenH = metrics.heightPixels
        lastKnownImeTopCardY = null

        hideActionPill()
        dismissRadialArcMenu()
        screenCaptureHelper.updateDisplaySize()
        applyCardThemeColors()

        if (isBubbleAttached) {
            snapAnimator?.cancel()
            val bw = bubbleBinding.root.width.takeIf { it > 0 } ?: dp(52)
            val bh = bubbleBinding.root.height.takeIf { it > 0 } ?: dp(52)
            val margin = dp(8)
            bubbleParams.x = if (isBubbleDockedRight) {
                (screenW - bw - margin).coerceAtLeast(margin)
            } else {
                margin.coerceIn(0, (screenW - bw).coerceAtLeast(0))
            }
            bubbleParams.y = bubbleParams.y.coerceIn(0, (screenH - bh).coerceAtLeast(0))
            updateViewLayoutSafe(bubbleBinding.root, bubbleParams)
        }
        if (isCardAttached) {
            val minVisibleH = if (isMiniBarMode) dp(56) else dp(120)
            cardParams.y = cardParams.y.coerceIn(0, (screenH - minVisibleH).coerceAtLeast(0))
            applyCardSize()
        }
        if (isCaptureBarAttached) {
            applyCaptureBarWidth()
            updateViewLayoutSafe(captureBarBinding.root, captureBarParams)
        }
    }

    override fun onDestroy() {
        isServiceDestroyed = true
        super.onDestroy()
        if (::sessionPrefs.isInitialized) {
            sessionPrefs.removeListener(sessionPrefsThemeListener)
        }
        snapAnimator?.cancel()
        cancelPendingArcHold()
        if (::cardBinding.isInitialized) {
            clearPendingFocusListener()
        }
        uiHandler.removeCallbacksAndMessages(null)
        if (::screenCaptureHelper.isInitialized) {
            screenCaptureHelper.shutdown()
        }
        if (::radialArcMenuView.isInitialized) {
            radialArcMenuView.cancelAnimations()
            removeViewImmediateSafe(radialArcMenuView, isArcMenuAttached).also { isArcMenuAttached = false }
        }

        if (::bubbleBinding.isInitialized) {
            removeViewImmediateSafe(bubbleBinding.root, isBubbleAttached).also { isBubbleAttached = false }
        }
        if (::actionPillBinding.isInitialized) {
            removeViewImmediateSafe(actionPillBinding.root, isActionPillAttached).also { isActionPillAttached = false }
        }
        if (::captureBarBinding.isInitialized) {
            removeViewImmediateSafe(captureBarBinding.root, isCaptureBarAttached).also { isCaptureBarAttached = false }
        }
        if (::closeTargetBinding.isInitialized) {
            removeViewImmediateSafe(closeTargetBinding.root, isCloseTargetAttached).also { isCloseTargetAttached = false }
        }
        if (::cardBinding.isInitialized) {
            removeViewImmediateSafe(cardBinding.root, isCardAttached).also { isCardAttached = false }
        }
        if (::dialBinding.isInitialized) {
            removeViewImmediateSafe(dialBinding.root, isDialAttached).also { isDialAttached = false }
        }

        hasActiveProjection = false
        isRunning = false
        notifyRunningChanged(false)
    }

    private fun startForegroundCompat(includeMediaProjection: Boolean): Boolean {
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

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            var fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            if (includeMediaProjection) {
                fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            try {
                startForeground(NOTIFICATION_ID, notification, fgsType)
                true
            } catch (e: SecurityException) {
                Log.w(TAG, "Primary startForeground failed (type=$fgsType), falling back to SPECIAL_USE", e)
                if (includeMediaProjection) {
                    try {
                        startForeground(
                            NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                        )
                    } catch (fallbackErr: SecurityException) {
                        Log.w(TAG, "Fallback SPECIAL_USE startForeground failed", fallbackErr)
                    }
                }
                false
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
            true
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun initOverlayViews() {
        val themedContext = ContextThemeWrapper(sessionPrefs.createThemedContext(this), R.style.Theme_DoubtBubble)
        val inflater = LayoutInflater.from(themedContext)

        bubbleBinding = OverlayBubbleBinding.inflate(inflater)
        actionPillBinding = OverlayActionPillBinding.inflate(inflater)
        captureBarBinding = OverlayCaptureBarBinding.inflate(inflater)
        closeTargetBinding = OverlayCloseTargetBinding.inflate(inflater)
        cardBinding = OverlayCardBinding.inflate(inflater)
        dialBinding = OverlaySessionDialBinding.inflate(inflater)
        radialArcMenuView = RadialArcMenuView(this).apply {
            visibility = View.GONE
        }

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
            x = screenW - dp(60)
            y = screenH / 3
        }

        actionPillParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(12)
            y = screenH / 3
        }

        captureBarParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(48)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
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

        closeTargetBinding.root.visibility = View.GONE
        isCloseTargetAttached = addViewSafe(closeTargetBinding.root, closeTargetParams)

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

        dialParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }

        radialArcMenuParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        setupBubbleTouch()
        setupActionPillControls()
        setupCaptureBarControls()
        setupCardControls()
        setupCardImeAndBackSync()
        setupDialControls()
        applyCardThemeColors()
        restoreDraft()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupBubbleTouch() {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        val bubbleLoc = IntArray(2)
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
                    cancelPendingArcHold()
                    startX = bubbleParams.x
                    startY = bubbleParams.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    dragging = false
                    overCloseTarget = false
                    isArcMenuActive = false

                    val holdRunnable = Runnable {
                        pendingArcHoldRunnable = null
                        if (!dragging && isBubbleAttached && !isCardAttached && !isDialAttached) {
                            cancelPendingSingleTap()
                            hideActionPill()
                            dismissCaptureBar()
                            bubbleBinding.root.getLocationOnScreen(bubbleLoc)
                            val liveScreenW = resources.displayMetrics.widthPixels
                            val bw = bubbleBinding.root.width.takeIf { it > 0 } ?: dp(52)
                            val bh = bubbleBinding.root.height.takeIf { it > 0 } ?: dp(52)
                            val centerX = bubbleLoc[0] + bw / 2f
                            val centerY = bubbleLoc[1] + bh / 2f
                            val fanRight = centerX < liveScreenW / 2f
                            isArcMenuActive = true
                            val haptic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                HapticFeedbackConstants.LONG_PRESS
                            } else {
                                HapticFeedbackConstants.VIRTUAL_KEY
                            }
                            bubbleBinding.root.performHapticFeedback(haptic)
                            showRadialArcMenu(centerX, centerY, fanRight)
                        }
                    }
                    pendingArcHoldRunnable = holdRunnable
                    uiHandler.postDelayed(holdRunnable, ARC_HOLD_TIMEOUT_MS)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (isArcMenuActive) {
                        radialArcMenuView.updatePointer(event.rawX, event.rawY)
                        return@setOnTouchListener true
                    }
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                        cancelPendingArcHold()
                        cancelPendingSingleTap()
                        hideActionPill()
                        showCloseTarget()
                    }
                    if (dragging) {
                        val bw = bubbleBinding.root.width.takeIf { it > 0 } ?: dp(52)
                        val bh = bubbleBinding.root.height.takeIf { it > 0 } ?: dp(52)
                        bubbleParams.x = (startX + dx).coerceIn(0, (screenW - bw).coerceAtLeast(0))
                        bubbleParams.y = (startY + dy).coerceIn(0, (screenH - bh).coerceAtLeast(0))
                        if (isBubbleAttached) {
                            updateViewLayoutSafe(bubbleBinding.root, bubbleParams)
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
                    cancelPendingArcHold()
                    if (isArcMenuActive) {
                        val selected = radialArcMenuView.finishDrag()
                        dismissRadialArcMenu()
                        when (selected) {
                            RadialArcMenuView.ArcAction.SKIPPED_OR ->
                                triggerScreenshotCapture(DoubtItem.CATEGORY_SKIPPED_OR)
                            RadialArcMenuView.ArcAction.DOUBT ->
                                triggerScreenshotCapture(DoubtItem.CATEGORY_DOUBT)
                            RadialArcMenuView.ArcAction.NOTE ->
                                showCard()
                            RadialArcMenuView.ArcAction.VAULT ->
                                triggerScreenshotCapture(DoubtItem.CATEGORY_DOUBT, openVaultPickerAfter = true)
                            null -> Unit
                        }
                        return@setOnTouchListener true
                    }

                    hideCloseTarget()
                    if (!dragging) {
                        val pending = pendingSingleTapRunnable
                        if (pending != null) {
                            // Double-tap detected: instant silent SKIPPED_OR screenshot
                            cancelPendingSingleTap()
                            hideActionPill()
                            triggerScreenshotCapture(DoubtItem.CATEGORY_SKIPPED_OR)
                        } else {
                            val runnable = Runnable {
                                pendingSingleTapRunnable = null
                                if (isActionPillAttached) {
                                    hideActionPill()
                                } else {
                                    showActionPill()
                                }
                            }
                            pendingSingleTapRunnable = runnable
                            uiHandler.postDelayed(runnable, DOUBLE_TAP_TIMEOUT_MS)
                        }
                    } else if (overCloseTarget) {
                        stopSelf()
                    } else {
                        snapBubbleToEdge()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    cancelPendingArcHold()
                    if (isArcMenuActive) {
                        dismissRadialArcMenu()
                    }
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

    private fun cancelPendingSingleTap() {
        pendingSingleTapRunnable?.let { uiHandler.removeCallbacks(it) }
        pendingSingleTapRunnable = null
    }

    private fun cancelPendingArcHold() {
        pendingArcHoldRunnable?.let { uiHandler.removeCallbacks(it) }
        pendingArcHoldRunnable = null
    }

    private fun showRadialArcMenu(centerX: Float, centerY: Float, fanRight: Boolean) {
        if (!isArcMenuAttached) {
            try {
                windowManager.addView(radialArcMenuView, radialArcMenuParams)
                isArcMenuAttached = true
            } catch (_: Exception) {
                isArcMenuActive = false
                return
            }
        }
        radialArcMenuView.visibility = View.VISIBLE
        if (radialArcMenuView.isLaidOut) {
            radialArcMenuView.showAt(centerX, centerY, fanRight, preservePointer = false)
        } else {
            radialArcMenuView.post {
                if (isArcMenuActive && isArcMenuAttached) {
                    radialArcMenuView.showAt(centerX, centerY, fanRight, preservePointer = true)
                }
            }
        }
    }

    private fun dismissRadialArcMenu() {
        isArcMenuActive = false
        if (::radialArcMenuView.isInitialized) {
            radialArcMenuView.collapseImmediately()
            if (isArcMenuAttached) {
                isArcMenuAttached = false
                removeViewImmediateSafe(radialArcMenuView, true)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupActionPillControls() {
        actionPillBinding.root.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                hideActionPill()
            }
            false
        }
        actionPillBinding.btnPillSkipOr.setOnClickListener {
            hideActionPill()
            triggerScreenshotCapture(DoubtItem.CATEGORY_SKIPPED_OR)
        }
        actionPillBinding.btnPillDoubt.setOnClickListener {
            hideActionPill()
            triggerScreenshotCapture(DoubtItem.CATEGORY_DOUBT)
        }
        actionPillBinding.btnPillNote.setOnClickListener {
            hideActionPill()
            showCard()
        }
        actionPillBinding.btnPillVault.setOnClickListener {
            hideActionPill()
            triggerScreenshotCapture(DoubtItem.CATEGORY_DOUBT, openVaultPickerAfter = true)
        }
    }

    private fun showActionPill() {
        if (!isBubbleAttached || isCardAttached || isDialAttached) return
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels
        val screenH = metrics.heightPixels
        val bubbleW = bubbleBinding.root.width.takeIf { it > 0 } ?: dp(52)
        val bubbleH = bubbleBinding.root.height.takeIf { it > 0 } ?: dp(52)

        actionPillBinding.root.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val pillW = actionPillBinding.root.measuredWidth.coerceAtLeast(dp(180))
        val pillH = actionPillBinding.root.measuredHeight.coerceAtLeast(dp(48))
        val gap = dp(8)

        val fitsBesideBubble = pillW + bubbleW + dp(24) <= screenW
        val targetX: Int
        val targetY: Int
        if (fitsBesideBubble) {
            val onRightHalf = bubbleParams.x + bubbleW / 2 > screenW / 2
            targetX = if (onRightHalf) {
                bubbleParams.x - pillW - gap
            } else {
                bubbleParams.x + bubbleW + gap
            }
            targetY = bubbleParams.y + (bubbleH - pillH) / 2
        } else {
            // Narrow screen: place centered above (or below near top edge) so pill never overlaps bubble.
            targetX = bubbleParams.x + (bubbleW - pillW) / 2
            val aboveY = bubbleParams.y - pillH - gap
            targetY = if (aboveY >= dp(36)) {
                aboveY
            } else {
                bubbleParams.y + bubbleH + gap
            }
        }

        actionPillParams.x = targetX.coerceIn(dp(8), (screenW - pillW - dp(8)).coerceAtLeast(dp(8)))
        actionPillParams.y = targetY.coerceIn(dp(24), (screenH - pillH - dp(24)).coerceAtLeast(dp(24)))

        if (!isActionPillAttached) {
            if (!addViewSafe(actionPillBinding.root, actionPillParams)) {
                return
            }
            isActionPillAttached = true
        } else {
            updateViewLayoutSafe(actionPillBinding.root, actionPillParams)
        }

        uiHandler.removeCallbacks(actionPillAutoDismissRunnable)
        uiHandler.postDelayed(actionPillAutoDismissRunnable, ACTION_PILL_AUTO_DISMISS_MS)
    }

    private fun hideActionPill() {
        uiHandler.removeCallbacks(actionPillAutoDismissRunnable)
        if (isActionPillAttached) {
            isActionPillAttached = false
            removeViewImmediateSafe(actionPillBinding.root, true)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupCaptureBarControls() {
        val isEditorOpen = {
            captureBarBinding.layoutDoubtNoteInput.visibility == View.VISIBLE ||
                captureBarBinding.layoutQNumberInput.visibility == View.VISIBLE
        }
        val extendChipBarTimer: () -> Unit = {
            if (isCaptureBarAttached &&
                captureBarBinding.scrollCaptureChips.visibility == View.VISIBLE &&
                !isEditorOpen()
            ) {
                uiHandler.removeCallbacks(captureBarAutoDismissRunnable)
                uiHandler.postDelayed(captureBarAutoDismissRunnable, CAPTURE_BAR_INTERACTION_DISMISS_MS)
            }
        }

        captureBarBinding.scrollCaptureChips.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN,
                MotionEvent.ACTION_MOVE,
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> extendChipBarTimer()
            }
            false
        }
        captureBarBinding.scrollCaptureChips.setOnScrollChangeListener { _, scrollX, _, oldScrollX, _ ->
            if (scrollX != oldScrollX) {
                extendChipBarTimer()
            }
        }

        val applySection: (String) -> Unit = { sec ->
            val id = lastCapturedItemId
            if (id != null) {
                val prevSection = lastCaptureSection
                lastCaptureSection = sec
                val newLabel = buildCurrentCaptureLabel()
                if (!repository.updateQuestionLabel(id, newLabel)) {
                    lastCaptureSection = prevSection
                    Toast.makeText(
                        this,
                        repository.lastWriteError ?: "Could not update label",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    captureBarBinding.tvCaptureSaved.text = "Tagged $sec"
                    if (!isEditorOpen()) {
                        uiHandler.removeCallbacks(captureBarAutoDismissRunnable)
                        uiHandler.postDelayed(captureBarAutoDismissRunnable, TAGGED_CONFIRM_DISMISS_MS)
                    }
                }
            }
        }

        captureBarBinding.chipSecA.setOnClickListener { applySection("Sec A") }
        captureBarBinding.chipSecB.setOnClickListener { applySection("Sec B") }
        captureBarBinding.chipSecC.setOnClickListener { applySection("Sec C") }
        captureBarBinding.chipSecD.setOnClickListener { applySection("Sec D") }

        captureBarBinding.chipAddQ.setOnClickListener {
            uiHandler.removeCallbacks(captureBarAutoDismissRunnable)
            captureBarBinding.etQuickDoubtNote.clearFocus()
            captureBarBinding.scrollCaptureChips.visibility = View.GONE
            captureBarBinding.layoutDoubtNoteInput.visibility = View.GONE
            captureBarBinding.layoutQNumberInput.visibility = View.VISIBLE
            captureBarBinding.etQuickQNumber.setText("")
            // Place near top so no soft keyboard overlaps the input bar
            captureBarParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            captureBarParams.y = dp(96)
            setCaptureBarFocusable(true)
            captureBarBinding.etQuickQNumber.requestFocus()
            captureBarBinding.etQuickQNumber.post {
                if (isCaptureBarAttached) {
                    imm.showSoftInput(captureBarBinding.etQuickQNumber, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }

        captureBarBinding.chipAddDoubt.setOnClickListener {
            uiHandler.removeCallbacks(captureBarAutoDismissRunnable)
            captureBarBinding.etQuickQNumber.clearFocus()
            captureBarBinding.scrollCaptureChips.visibility = View.GONE
            captureBarBinding.layoutQNumberInput.visibility = View.GONE
            captureBarBinding.layoutDoubtNoteInput.visibility = View.VISIBLE
            captureBarBinding.etQuickDoubtNote.setText("")
            // Place near top so no soft keyboard overlaps the inline note input
            captureBarParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            captureBarParams.y = dp(96)
            setCaptureBarFocusable(true)
            captureBarBinding.etQuickDoubtNote.requestFocus()
            captureBarBinding.etQuickDoubtNote.post {
                if (isCaptureBarAttached) {
                    imm.showSoftInput(captureBarBinding.etQuickDoubtNote, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }

        val submitQNumber: () -> Unit = submitQ@{
            if (!isCaptureBarAttached) return@submitQ
            val digits = captureBarBinding.etQuickQNumber.text?.toString()?.trim().orEmpty()
            val id = lastCapturedItemId
            if (id != null && digits.isNotEmpty()) {
                val prevQNum = lastCaptureQNum
                lastCaptureQNum = if (digits.startsWith("Q", ignoreCase = true)) {
                    digits.uppercase()
                } else {
                    "Q$digits"
                }
                val newLabel = buildCurrentCaptureLabel()
                if (!repository.updateQuestionLabel(id, newLabel)) {
                    lastCaptureQNum = prevQNum
                    Toast.makeText(
                        this,
                        repository.lastWriteError ?: "Could not update label",
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    Toast.makeText(this, "Label updated: $newLabel", Toast.LENGTH_SHORT).show()
                    dismissCaptureBar()
                }
            } else {
                dismissCaptureBar()
            }
        }

        captureBarBinding.btnQuickQDone.setOnClickListener { submitQNumber() }
        captureBarBinding.btnQuickQCancel.setOnClickListener { dismissCaptureBar() }
        captureBarBinding.etQuickQNumber.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitQNumber()
                true
            } else {
                false
            }
        }
        captureBarBinding.etQuickQNumber.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                dismissCaptureBar()
                true
            } else {
                false
            }
        }

        val submitDoubtNote: () -> Unit = submitNote@{
            if (!isCaptureBarAttached) return@submitNote
            val note = captureBarBinding.etQuickDoubtNote.text?.toString()?.trim().orEmpty()
            val id = lastCapturedItemId
            if (id != null && note.isNotEmpty()) {
                if (!repository.updateScreenshotDoubtNote(id, note)) {
                    Toast.makeText(
                        this,
                        repository.lastWriteError ?: "Could not attach doubt note",
                        Toast.LENGTH_LONG
                    ).show()
                    return@submitNote
                }
                Toast.makeText(this, "Doubt note attached", Toast.LENGTH_SHORT).show()
            }
            dismissCaptureBar()
        }

        captureBarBinding.btnQuickDoubtDone.setOnClickListener { submitDoubtNote() }
        captureBarBinding.btnQuickDoubtCancel.setOnClickListener { dismissCaptureBar() }
        captureBarBinding.etQuickDoubtNote.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitDoubtNote()
                true
            } else {
                false
            }
        }
        captureBarBinding.etQuickDoubtNote.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                dismissCaptureBar()
                true
            } else {
                false
            }
        }
    }

    private fun buildCurrentCaptureLabel(): String {
        val catShort = if (lastCaptureCategory == DoubtItem.CATEGORY_SKIPPED_OR) "OR" else "DOUBT"
        val padded = lastCaptureNumber.toString().padStart(2, '0')
        val parts = mutableListOf<String>()
        if (lastCapturePrefix.isNotBlank()) parts.add(lastCapturePrefix)
        parts.add("#$padded")
        val secQ = listOf(lastCaptureSection, lastCaptureQNum).filter { it.isNotBlank() }.joinToString(" ")
        if (secQ.isNotBlank()) parts.add(secQ)
        parts.add(catShort)
        return parts.joinToString(" • ")
    }

    private fun setCaptureBarFocusable(focusable: Boolean) {
        captureBarParams.flags = if (focusable) {
            captureBarParams.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            captureBarParams.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        if (isCaptureBarAttached) {
            updateViewLayoutSafe(captureBarBinding.root, captureBarParams)
        }
    }

    private fun applyCaptureBarWidth() {
        val screenW = resources.displayMetrics.widthPixels
        val maxBarWidth = (screenW - dp(24)).coerceAtLeast(dp(240))
        // Root layout uses 12dp horizontal padding on each side (24dp total).
        val maxScrollWidth = (maxBarWidth - dp(24)).coerceAtLeast(dp(200))
        captureBarBinding.layoutCaptureChips.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val chipsWidth = captureBarBinding.layoutCaptureChips.measuredWidth
        val targetWidth = if (chipsWidth > 0) minOf(chipsWidth, maxScrollWidth) else maxScrollWidth
        val lp = captureBarBinding.scrollCaptureChips.layoutParams
        if (lp.width != targetWidth) {
            lp.width = targetWidth
            captureBarBinding.scrollCaptureChips.layoutParams = lp
        }
    }

    private fun showCaptureBar(item: DoubtItem, captureNumber: Int, category: String, prefix: String) {
        lastCapturedItemId = item.id
        lastCaptureNumber = captureNumber
        lastCaptureCategory = category
        lastCapturePrefix = prefix
        lastCaptureSection = ""
        lastCaptureQNum = ""

        val catShort = if (category == DoubtItem.CATEGORY_SKIPPED_OR) "OR" else "DOUBT"
        val padded = captureNumber.toString().padStart(2, '0')
        captureBarBinding.root.visibility = View.VISIBLE
        captureBarBinding.tvCaptureSaved.text = "Saved #$padded • $catShort"
        captureBarBinding.scrollCaptureChips.visibility = View.VISIBLE
        captureBarBinding.scrollCaptureChips.scrollTo(0, 0)
        applyCaptureBarWidth()
        captureBarBinding.etQuickQNumber.clearFocus()
        captureBarBinding.etQuickDoubtNote.clearFocus()
        captureBarBinding.layoutQNumberInput.visibility = View.GONE
        captureBarBinding.layoutDoubtNoteInput.visibility = View.GONE
        captureBarParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        captureBarParams.y = dp(48)
        setCaptureBarFocusable(false)

        if (!isCaptureBarAttached) {
            if (!addViewSafe(captureBarBinding.root, captureBarParams)) {
                return
            }
            isCaptureBarAttached = true
        } else {
            updateViewLayoutSafe(captureBarBinding.root, captureBarParams)
        }

        uiHandler.removeCallbacks(captureBarAutoDismissRunnable)
        uiHandler.postDelayed(captureBarAutoDismissRunnable, CAPTURE_BAR_AUTO_DISMISS_MS)
    }

    private fun dismissCaptureBar() {
        uiHandler.removeCallbacks(captureBarAutoDismissRunnable)
        captureBarBinding.etQuickQNumber.clearFocus()
        captureBarBinding.etQuickDoubtNote.clearFocus()
        captureBarBinding.scrollCaptureChips.visibility = View.VISIBLE
        captureBarBinding.layoutQNumberInput.visibility = View.GONE
        captureBarBinding.layoutDoubtNoteInput.visibility = View.GONE
        captureBarParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        captureBarParams.y = dp(48)
        if (isCaptureBarAttached) {
            try {
                imm.hideSoftInputFromWindow(captureBarBinding.root.windowToken, 0)
            } catch (_: Exception) {
            }
            setCaptureBarFocusable(false)
            isCaptureBarAttached = false
            removeViewImmediateSafe(captureBarBinding.root, true)
        }
    }

    private fun triggerScreenshotCapture(category: String, openVaultPickerAfter: Boolean = false) {
        if (!screenCaptureHelper.isReady) {
            pendingVaultAfterProjection = openVaultPickerAfter
            Toast.makeText(
                this,
                if (openVaultPickerAfter) {
                    "Grant screenshot permission to capture into Vault"
                } else {
                    "Grant screenshot permission to capture silently"
                },
                Toast.LENGTH_SHORT
            ).show()
            launchProjectionPermissionActivity()
            return
        }

        hideActionPill()
        dismissCaptureBar()
        dismissRadialArcMenu()

        // Snapshot one strict group before capture: active session always wins,
        // otherwise an hourly Quick Captures bucket is used.
        val captureGroup = sessionPrefs.resolveCaptureGroup()
        val prefix = captureGroup.itemPrefix
        val seqNum = repository.peekNextCaptureNumberForSession(captureGroup.sessionId)

        screenCaptureHelper.captureScreenshot(
            categoryTag = category,
            filePrefix = prefix,
            sequenceNumber = seqNum,
            onBeforeCapture = {
                bubbleBinding.root.visibility = View.INVISIBLE
                if (isActionPillAttached) actionPillBinding.root.visibility = View.INVISIBLE
                if (isCaptureBarAttached) captureBarBinding.root.visibility = View.INVISIBLE
                if (isArcMenuAttached) radialArcMenuView.visibility = View.INVISIBLE
            },
            onAfterHideComplete = {
                if (!isServiceDestroyed && isBubbleAttached) {
                    bubbleBinding.root.visibility = View.VISIBLE
                }
            },
            onResult = { result ->
                if (isServiceDestroyed) return@captureScreenshot
                when (result) {
                    is ScreenCaptureHelper.CaptureResult.Success -> {
                        val hapticConstant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            HapticFeedbackConstants.CONFIRM
                        } else {
                            HapticFeedbackConstants.VIRTUAL_KEY
                        }
                        if (isBubbleAttached) {
                            bubbleBinding.root.performHapticFeedback(hapticConstant)
                        }

                        val addResult = repository.addScreenshotDoubt(
                            imagePath = result.filePath,
                            category = category,
                            sessionNamePrefix = prefix,
                            captureGroup = captureGroup
                        )
                        if (!addResult.persisted) {
                            Toast.makeText(
                                this,
                                "Could not save screenshot metadata — storage read-only or full. Image kept safe.",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            OcrHelper.scanItemAsync(this, addResult.item.id, result.filePath)
                            if (openVaultPickerAfter) {
                                launchVaultPickerActivity(addResult.item.id)
                            } else {
                                showCaptureBar(
                                    item = addResult.item,
                                    captureNumber = addResult.dayDoubtNumber,
                                    category = category,
                                    prefix = prefix
                                )
                            }
                        }
                    }
                    is ScreenCaptureHelper.CaptureResult.Error -> {
                        val failHaptic = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            HapticFeedbackConstants.REJECT
                        } else {
                            HapticFeedbackConstants.LONG_PRESS
                        }
                        if (isBubbleAttached) {
                            bubbleBinding.root.performHapticFeedback(failHaptic)
                        }
                        Toast.makeText(this, result.message, Toast.LENGTH_LONG).show()
                        if (result.needsPermission) {
                            pendingVaultAfterProjection = openVaultPickerAfter
                            hasActiveProjection = false
                            notifyRunningChanged(isRunning)
                            launchProjectionPermissionActivity()
                        }
                    }
                }
            }
        )
    }

    private fun launchProjectionPermissionActivity() {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.EXTRA_REQUEST_PROJECTION, true)
            }
            startActivity(intent)
        } catch (_: Exception) {
        }
    }

    private fun launchVaultPickerActivity(itemId: String) {
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(MainActivity.EXTRA_VAULT_ITEM_ID, itemId)
            }
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Screenshot saved — open DoubtBubble to file in Vault", Toast.LENGTH_SHORT).show()
        }
    }

    private fun snapBubbleToEdge() {
        if (!isBubbleAttached) return
        val screenW = resources.displayMetrics.widthPixels
        val bubbleW = bubbleBinding.root.width.takeIf { it > 0 } ?: dp(52)
        val margin = dp(8)
        val targetX = if (bubbleParams.x + bubbleW / 2 < screenW / 2) {
            isBubbleDockedRight = false
            margin
        } else {
            isBubbleDockedRight = true
            (screenW - bubbleW - margin).coerceAtLeast(margin)
        }
        snapAnimator?.cancel()
        snapAnimator = ValueAnimator.ofInt(bubbleParams.x, targetX).apply {
            duration = 200L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (isBubbleAttached) {
                    bubbleParams.x = anim.animatedValue as Int
                    updateViewLayoutSafe(bubbleBinding.root, bubbleParams)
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
                        updateViewLayoutSafe(cardBinding.root, cardParams)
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

        val draftWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                saveDraft()
            }
        }
        cardBinding.etTitle.addTextChangedListener(draftWatcher)
        cardBinding.etDoubt.addTextChangedListener(draftWatcher)

        cardBinding.etTitle.setOnClickListener {
            if (!isKeyboardShown) {
                setKeyboardMode(showKeyboard = true, targetEditText = cardBinding.etTitle)
            }
        }
        cardBinding.etDoubt.setOnClickListener {
            if (!isKeyboardShown) {
                setKeyboardMode(showKeyboard = true, targetEditText = cardBinding.etDoubt)
            }
        }

        // Quick session prompt actions (non-nagging 1-time prompt)
        cardBinding.btnQuick30m.setOnClickListener {
            val session = sessionPrefs.startQuickSession(30)
            cardBinding.layoutQuickPrompt.visibility = View.GONE
            renderSessionStrip()
            Toast.makeText(
                this,
                "⏱ Session: ${sessionPrefs.formatStripSummary(session)}",
                Toast.LENGTH_SHORT
            ).show()
        }
        cardBinding.btnQuick1h.setOnClickListener {
            val session = sessionPrefs.startQuickSession(60)
            cardBinding.layoutQuickPrompt.visibility = View.GONE
            renderSessionStrip()
            Toast.makeText(
                this,
                "⏱ Session: ${sessionPrefs.formatStripSummary(session)}",
                Toast.LENGTH_SHORT
            ).show()
        }
        cardBinding.btnQuickDial.setOnClickListener {
            cardBinding.layoutQuickPrompt.visibility = View.GONE
            openSessionDialOverlay(returnToMiniBarAfterDial = isMiniBarMode)
        }
        cardBinding.btnQuickSkip.setOnClickListener {
            sessionPrefs.suppressForCurrentRun()
            cardBinding.layoutQuickPrompt.visibility = View.GONE
            renderSessionStrip()
        }

        // Mini-Bar action buttons
        cardBinding.btnMiniSave.setOnClickListener { saveCurrentDoubt() }
        cardBinding.btnMiniExpand.setOnClickListener { switchToExpandedCard() }
        cardBinding.btnMiniClose.setOnClickListener { collapseToBubble(clearDraft = true) }

        // Expanded Card header & session strip controls
        cardBinding.btnMiniBar.setOnClickListener { switchToMiniBar() }
        cardBinding.btnMinimize.setOnClickListener { collapseToBubble(clearDraft = false) }

        cardBinding.btnSessionEdit.setOnClickListener {
            openSessionDialOverlay(returnToMiniBarAfterDial = false)
        }
        cardBinding.btnSessionReset.setOnClickListener {
            sessionPrefs.resetSession()
            renderSessionStrip()
            cardBinding.layoutQuickPrompt.visibility = View.VISIBLE
            cardBinding.root.post { repositionCardForImeIfNeeded() }
        }

        cardBinding.btnCancel.setOnClickListener { collapseToBubble(clearDraft = true) }
        cardBinding.btnClear.setOnClickListener { clearCardFields() }
        cardBinding.btnSave.setOnClickListener { saveCurrentDoubt() }
    }

    private fun setupDialControls() {
        val labelBackOrDone: () -> Unit = {
            currentDialLabel = SessionPrefs.sanitizeLabel(dialBinding.etDialLabel.text?.toString().orEmpty())
            renderDialLabelPill(editing = false)
        }

        dialBinding.layoutLabelPill.setOnClickListener {
            if (dialBinding.etDialLabel.visibility != View.VISIBLE) {
                renderDialLabelPill(editing = true)
            }
        }
        dialBinding.btnDialLabelDone.setOnClickListener { labelBackOrDone() }
        dialBinding.etDialLabel.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                labelBackOrDone()
                true
            } else {
                false
            }
        }
        dialBinding.etDialLabel.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                labelBackOrDone()
                true
            } else {
                false
            }
        }

        dialBinding.sessionDialView.onSessionConfirmed = { startMs, endMs ->
            if (dialBinding.etDialLabel.visibility == View.VISIBLE) {
                currentDialLabel = SessionPrefs.sanitizeLabel(dialBinding.etDialLabel.text?.toString().orEmpty())
            }
            val session = sessionPrefs.saveOrUpdateActiveSession(startMs, endMs, currentDialLabel)
            Toast.makeText(
                this,
                "⏱ Session locked: ${sessionPrefs.formatStripSummary(session)}",
                Toast.LENGTH_SHORT
            ).show()
            dismissDialOverlay(reopenCard = true)
        }

        dialBinding.sessionDialView.onCancelRequested = {
            dismissDialOverlay(reopenCard = true)
        }

        dialBinding.dialRoot.setOnClickListener {
            dismissDialOverlay(reopenCard = true)
        }

        dialBinding.dialRoot.isFocusableInTouchMode = true
        dialBinding.dialRoot.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                dismissDialOverlay(reopenCard = true)
                true
            } else {
                false
            }
        }
    }

    private fun renderDialLabelPill(editing: Boolean) {
        if (editing) {
            dialBinding.tvDialLabelPill.visibility = View.GONE
            dialBinding.etDialLabel.visibility = View.VISIBLE
            dialBinding.btnDialLabelDone.visibility = View.VISIBLE
            dialBinding.etDialLabel.setText(currentDialLabel)
            dialBinding.etDialLabel.setSelection(currentDialLabel.length)
            dialBinding.etDialLabel.requestFocus()
            dialBinding.etDialLabel.post {
                if (isDialAttached) {
                    imm.showSoftInput(dialBinding.etDialLabel, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        } else {
            try {
                imm.hideSoftInputFromWindow(dialBinding.etDialLabel.windowToken, 0)
            } catch (_: Exception) {
            }
            dialBinding.etDialLabel.clearFocus()
            dialBinding.etDialLabel.visibility = View.GONE
            dialBinding.btnDialLabelDone.visibility = View.GONE
            dialBinding.tvDialLabelPill.visibility = View.VISIBLE
            dialBinding.tvDialLabelPill.text = if (currentDialLabel.isNotBlank()) {
                currentDialLabel
            } else {
                "+ Label"
            }
            if (isDialAttached) {
                dialBinding.dialRoot.requestFocus()
            }
        }
    }

    private fun openSessionDialOverlay(returnToMiniBarAfterDial: Boolean) {
        pendingDialReturnToMiniBar = returnToMiniBarAfterDial
        clearPendingFocusListener()
        hideActionPill()
        dismissCaptureBar()

        if (isCardAttached) {
            try {
                imm.hideSoftInputFromWindow(cardBinding.root.windowToken, 0)
            } catch (_: Exception) {
            }
            isCardAttached = false
            removeViewImmediateSafe(cardBinding.root, true)
        }

        val active = sessionPrefs.getActiveSession()
        currentDialLabel = active?.label.orEmpty()
        dialBinding.sessionDialView.setInitialSession(active?.startMillis, active?.endMillis)
        renderDialLabelPill(editing = false)

        if (!isDialAttached) {
            if (!addViewSafe(dialBinding.root, dialParams)) {
                return
            }
            isDialAttached = true
            dialBinding.dialRoot.requestFocus()
        }
    }

    private fun dismissDialOverlay(reopenCard: Boolean) {
        try {
            imm.hideSoftInputFromWindow(dialBinding.etDialLabel.windowToken, 0)
        } catch (_: Exception) {
        }
        dialBinding.etDialLabel.clearFocus()
        if (isDialAttached) {
            isDialAttached = false
            removeViewImmediateSafe(dialBinding.root, true)
        }
        if (reopenCard) {
            if (pendingDialReturnToMiniBar) {
                showCard()
            } else {
                showExpandedCardDirect()
            }
        }
    }

    private fun switchToExpandedCard() {
        isMiniBarMode = false
        isExpanded = true
        userDraggedMiniBar = false
        renderSessionStrip()
        val screenW = resources.displayMetrics.widthPixels
        cardParams.x = (screenW - fullCardWidth(screenW)) / 2
        applyCardSize()
        cardBinding.root.post {
            repositionCardForImeIfNeeded()
        }
    }

    private fun switchToMiniBar() {
        isMiniBarMode = true
        isExpanded = false
        userDraggedMiniBar = false
        prepareMiniBarEntryPosition()
        if (!isKeyboardShown) {
            setKeyboardMode(showKeyboard = true, targetEditText = cardBinding.etDoubt)
        } else {
            applyCardSize()
            if (isCardAttached && !cardBinding.etDoubt.hasFocus()) {
                focusAndShowIme(cardBinding.etDoubt)
            }
            cardBinding.root.post {
                repositionCardForImeIfNeeded()
            }
        }
    }

    private fun updateCardTitleHint() {
        val group = sessionPrefs.resolveCaptureGroup()
        val nextNum = repository.peekNextDoubtNumberForSession(group.sessionId)
        cardBinding.etTitle.hint = "Title (optional, auto Doubt $nextNum)"
    }

    private fun renderSessionStrip() {
        val active = sessionPrefs.getActiveSession()
        cardBinding.tvSessionStripText.text = sessionPrefs.formatStripSummary(active)
        if (active != null) {
            cardBinding.btnSessionReset.visibility = View.VISIBLE
            cardBinding.btnSessionEdit.text = "Edit"
        } else {
            cardBinding.btnSessionReset.visibility = View.GONE
            cardBinding.btnSessionEdit.text = "+ Set Time"
        }
        updateCardTitleHint()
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
                    updateViewLayoutSafe(cardBinding.root, cardParams)
                }
            }
        } else {
            val maxAllowedY = (imeTop - cardH - dp(8)).coerceAtLeast(dp(8))
            if (cardParams.y > maxAllowedY) {
                if (preKeyboardCardY == null) {
                    preKeyboardCardY = cardParams.y
                }
                cardParams.y = maxAllowedY
                updateViewLayoutSafe(cardBinding.root, cardParams)
            }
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
            (screenH - dp(80)).coerceAtLeast(dp(8))
        }
    }

    private fun showBubble(): Boolean {
        if (!Settings.canDrawOverlays(this)) {
            Log.w(TAG, "Cannot show floating bubble without overlay permission")
            return false
        }
        hideActionPill()
        if (isCardAttached) {
            isCardAttached = false
            removeViewImmediateSafe(cardBinding.root, true)
        }
        if (isDialAttached) {
            isDialAttached = false
            removeViewImmediateSafe(dialBinding.root, true)
        }
        hideCloseTarget()

        bubbleBinding.root.visibility = View.VISIBLE
        if (!isBubbleAttached) {
            val metrics = resources.displayMetrics
            bubbleParams.x = bubbleParams.x.coerceIn(0, (metrics.widthPixels - dp(52)).coerceAtLeast(0))
            bubbleParams.y = bubbleParams.y.coerceIn(0, (metrics.heightPixels - dp(68)).coerceAtLeast(0))
            if (!addViewSafe(bubbleBinding.root, bubbleParams)) {
                return false
            }
            isBubbleAttached = true
        }
        return true
    }

    private fun showCard() {
        isSavingDoubt = false
        clearPendingFocusListener()
        cancelPendingSingleTap()
        cancelPendingArcHold()
        hideActionPill()
        dismissCaptureBar()
        dismissRadialArcMenu()
        if (isBubbleAttached) {
            isBubbleAttached = false
            removeViewImmediateSafe(bubbleBinding.root, true)
        }
        hideCloseTarget()

        // Handle non-nagging session prompt logic first so title hint reflects the active session
        when (sessionPrefs.resolvePromptOnFloatingOpen()) {
            SessionPrefs.OpenPromptBehavior.AUTO_30M -> {
                val s = sessionPrefs.startQuickSession(30)
                cardBinding.layoutQuickPrompt.visibility = View.GONE
                Toast.makeText(this, "⏱ Session: ${sessionPrefs.formatStripSummary(s)}", Toast.LENGTH_SHORT).show()
            }
            SessionPrefs.OpenPromptBehavior.AUTO_1H -> {
                val s = sessionPrefs.startQuickSession(60)
                cardBinding.layoutQuickPrompt.visibility = View.GONE
                Toast.makeText(this, "⏱ Session: ${sessionPrefs.formatStripSummary(s)}", Toast.LENGTH_SHORT).show()
            }
            SessionPrefs.OpenPromptBehavior.SHOW_PROMPT -> {
                cardBinding.layoutQuickPrompt.visibility = View.VISIBLE
            }
            SessionPrefs.OpenPromptBehavior.NONE -> {
                cardBinding.layoutQuickPrompt.visibility = View.GONE
            }
        }
        renderSessionStrip()

        // Always open in slim Mini-Bar mode above keyboard with etDoubt focused
        isMiniBarMode = true
        isExpanded = false
        userDraggedMiniBar = false
        wasImeVisible = false
        lastKnownImeTopCardY = null
        preKeyboardCardY = dp(36)

        prepareMiniBarEntryPosition()
        applyKeyboardFlags(showKeyboard = true)
        applyCardSizeParamsOnly()

        if (!isCardAttached) {
            if (!addViewSafe(cardBinding.root, cardParams)) {
                showBubble()
                return
            }
            isCardAttached = true
        } else {
            updateViewLayoutSafe(cardBinding.root, cardParams)
        }

        requestFocusAndShowImeWhenReady(cardBinding.etDoubt)
    }

    private fun showExpandedCardDirect() {
        isSavingDoubt = false
        clearPendingFocusListener()
        cardBinding.layoutQuickPrompt.visibility = View.GONE
        renderSessionStrip()

        isMiniBarMode = false
        isExpanded = true
        userDraggedMiniBar = false
        wasImeVisible = false
        lastKnownImeTopCardY = null

        val screenW = resources.displayMetrics.widthPixels
        cardParams.x = (screenW - fullCardWidth(screenW)) / 2
        cardParams.y = dp(36)
        applyKeyboardFlags(showKeyboard = true)
        applyCardSizeParamsOnly()

        if (!isCardAttached) {
            if (!addViewSafe(cardBinding.root, cardParams)) {
                showBubble()
                return
            }
            isCardAttached = true
        } else {
            updateViewLayoutSafe(cardBinding.root, cardParams)
        }

        requestFocusAndShowImeWhenReady(cardBinding.etDoubt)
    }

    private fun collapseToBubble(clearDraft: Boolean) {
        isSavingDoubt = false
        clearPendingFocusListener()
        wasImeVisible = false
        lastKnownImeTopCardY = null
        preKeyboardCardY = null
        isMiniBarMode = true
        isExpanded = false
        userDraggedMiniBar = false
        cardBinding.layoutQuickPrompt.visibility = View.GONE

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
        return minOf((screenW * 0.90f).toInt(), dp(420))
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
            cardBinding.layoutSessionStrip.visibility = View.GONE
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
            cardBinding.layoutSessionStrip.visibility = View.VISIBLE
            cardBinding.layoutFullActions.visibility = View.VISIBLE

            cardBinding.layoutMiniDragHandle.visibility = View.GONE
            cardBinding.layoutMiniActions.visibility = View.GONE

            cardBinding.layoutBodyRow.gravity = Gravity.TOP
            bodyParams.topMargin = dp(8)
            bodyParams.height = dp(116)
            bodyParams.weight = 0f

            doubtParams.height = LinearLayout.LayoutParams.MATCH_PARENT
            cardBinding.etDoubt.layoutParams = doubtParams
            cardBinding.etDoubt.minHeight = dp(104)
            cardBinding.etDoubt.maxLines = Int.MAX_VALUE
            cardBinding.etDoubt.gravity = Gravity.TOP or Gravity.START
            cardBinding.etDoubt.setPadding(dp(10), dp(10), dp(10), dp(10))
            cardBinding.etDoubt.hint = getString(R.string.hint_doubt)

            cardParams.width = fullCardWidth(screenW)
            cardParams.height = WindowManager.LayoutParams.WRAP_CONTENT
            cardParams.x = cardParams.x.coerceIn(0, (screenW - cardParams.width).coerceAtLeast(0))
        }

        cardBinding.layoutBodyRow.layoutParams = bodyParams
    }

    private fun applyCardSize() {
        applyCardSizeParamsOnly()
        if (isCardAttached) {
            updateViewLayoutSafe(cardBinding.root, cardParams)
        }
    }

    private fun applyKeyboardFlags(showKeyboard: Boolean) {
        isKeyboardShown = showKeyboard
        if (showKeyboard) {
            cardParams.flags = cardParams.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            cardBinding.etTitle.showSoftInputOnFocus = true
            cardBinding.etDoubt.showSoftInputOnFocus = true
        } else {
            cardParams.flags = cardParams.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            cardBinding.etTitle.showSoftInputOnFocus = false
            cardBinding.etDoubt.showSoftInputOnFocus = false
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
            updateViewLayoutSafe(cardBinding.root, cardParams)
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

    private fun saveDraft() {
        draftPrefs.edit()
            .putString(KEY_DRAFT_TITLE, cardBinding.etTitle.text?.toString().orEmpty())
            .putString(KEY_DRAFT_CONTENT, cardBinding.etDoubt.text?.toString().orEmpty())
            .apply()
    }

    private fun restoreDraft() {
        val title = draftPrefs.getString(KEY_DRAFT_TITLE, "").orEmpty()
        val content = draftPrefs.getString(KEY_DRAFT_CONTENT, "").orEmpty()
        if (title.isNotEmpty()) cardBinding.etTitle.setText(title)
        if (content.isNotEmpty()) cardBinding.etDoubt.setText(content)
    }

    private fun applyCardThemeColors() {
        if (!::cardBinding.isInitialized) return
        val p = com.romit.doubtbubble.ui.AppThemeManager.palette(this)
        val density = resources.displayMetrics.density
        val textPrimary = p.textPrimary
        val textSecondary = p.textSecondary
        val primary = p.primary
        val onPrimary = p.onPrimary
        val primaryContainer = android.content.res.ColorStateList.valueOf(p.primaryContainer)
        val onPrimaryContainer = p.onPrimaryContainer
        val secondaryTint = android.content.res.ColorStateList.valueOf(textSecondary)
        val primaryTint = android.content.res.ColorStateList.valueOf(primary)
        val onPrimaryContainerTint = android.content.res.ColorStateList.valueOf(onPrimaryContainer)
        val danger = p.danger
        val categoryOrBg = android.content.res.ColorStateList.valueOf(p.orBg)
        val categoryOrText = p.orText
        val surfaceHigh = android.content.res.ColorStateList.valueOf(p.surfaceHigh)

        cardBinding.cardRoot.background = com.romit.doubtbubble.ui.AppThemeManager.roundedDrawable(p.card, 16f * density)
        cardBinding.vCardDragPill.background = com.romit.doubtbubble.ui.AppThemeManager.pillDrawable(p.dragPill)
        cardBinding.vMiniDragPill.background = com.romit.doubtbubble.ui.AppThemeManager.pillDrawable(p.dragPill)
        cardBinding.tvCardHeader.setTextColor(textPrimary)
        cardBinding.btnMiniBar.imageTintList = secondaryTint
        cardBinding.btnMinimize.imageTintList = secondaryTint

        cardBinding.etTitle.background = com.romit.doubtbubble.ui.AppThemeManager.roundedDrawable(p.inputBg, 12f * density)
        cardBinding.etTitle.setTextColor(textPrimary)
        cardBinding.etTitle.setHintTextColor(p.textTertiary)

        cardBinding.etDoubt.background = com.romit.doubtbubble.ui.AppThemeManager.roundedDrawable(p.inputBg, 12f * density)
        cardBinding.etDoubt.setTextColor(textPrimary)
        cardBinding.etDoubt.setHintTextColor(p.textTertiary)

        cardBinding.btnMiniSave.backgroundTintList = primaryTint
        cardBinding.btnMiniSave.setTextColor(onPrimary)
        cardBinding.btnMiniExpand.background = com.romit.doubtbubble.ui.AppThemeManager.pillDrawable(p.primaryContainer)
        cardBinding.btnMiniExpand.imageTintList = onPrimaryContainerTint
        cardBinding.btnMiniClose.imageTintList = secondaryTint

        cardBinding.btnQuick30m.backgroundTintList = primaryContainer
        cardBinding.btnQuick30m.setTextColor(onPrimaryContainer)
        cardBinding.btnQuick1h.backgroundTintList = primaryContainer
        cardBinding.btnQuick1h.setTextColor(onPrimaryContainer)
        cardBinding.btnQuickDial.backgroundTintList = categoryOrBg
        cardBinding.btnQuickDial.setTextColor(categoryOrText)
        cardBinding.btnQuickSkip.setTextColor(textSecondary)

        cardBinding.layoutSessionStrip.background = com.romit.doubtbubble.ui.AppThemeManager.roundedDrawable(p.sessionStripBg, 12f * density)
        cardBinding.ivSessionStripIcon.imageTintList = android.content.res.ColorStateList.valueOf(p.dialOrange)
        cardBinding.tvSessionStripText.setTextColor(textPrimary)
        cardBinding.btnSessionReset.setTextColor(danger)
        cardBinding.btnSessionEdit.setTextColor(primary)

        cardBinding.btnCancel.setTextColor(textSecondary)
        cardBinding.btnClear.backgroundTintList = surfaceHigh
        cardBinding.btnClear.setTextColor(textPrimary)
        cardBinding.btnSave.backgroundTintList = primaryTint
        cardBinding.btnSave.setTextColor(onPrimary)
    }

    private fun clearCardFields() {
        cardBinding.etTitle.setText("")
        cardBinding.etDoubt.setText("")
        draftPrefs.edit().clear().apply()
    }

    private fun saveCurrentDoubt() {
        if (isSavingDoubt) return
        val title = cardBinding.etTitle.text?.toString().orEmpty()
        val content = cardBinding.etDoubt.text?.toString().orEmpty()
        if (title.isBlank() && content.isBlank()) {
            Toast.makeText(this, "Enter a doubt first", Toast.LENGTH_SHORT).show()
            return
        }

        isSavingDoubt = true
        val captureGroup = sessionPrefs.resolveCaptureGroup()
        val result = repository.addDoubt(
            rawTitle = title,
            content = content,
            subject = "",
            category = DoubtItem.CATEGORY_NOTE,
            captureGroup = captureGroup
        )
        if (!result.persisted) {
            isSavingDoubt = false
            val reason = repository.lastWriteError?.takeIf { it.isNotBlank() }
                ?: "storage is read-only or unavailable"
            Toast.makeText(
                this,
                "Could not save ($reason). Draft kept safe.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val toastText = if (result.wasAutoNamed) {
            "Saved as Doubt #${result.dayDoubtNumber}"
        } else {
            "Saved as \"${result.item.title}\""
        }
        Toast.makeText(this, toastText, Toast.LENGTH_SHORT).show()

        collapseToBubble(clearDraft = true)
    }

    private fun addViewSafe(view: View, params: WindowManager.LayoutParams): Boolean {
        if (!Settings.canDrawOverlays(this)) return false
        return try {
            windowManager.addView(view, params)
            true
        } catch (e: WindowManager.BadTokenException) {
            Log.w(TAG, "addView failed (BadTokenException)", e)
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "addView failed (SecurityException)", e)
            false
        } catch (e: IllegalStateException) {
            Log.w(TAG, "addView failed (IllegalStateException)", e)
            false
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "addView failed (IllegalArgumentException)", e)
            false
        }
    }

    private fun updateViewLayoutSafe(view: View, params: WindowManager.LayoutParams) {
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
    }

    private fun removeViewImmediateSafe(view: View, attached: Boolean) {
        if (attached || view.isAttachedToWindow) {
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
        private const val TAG = "OverlayService"
        private const val CHANNEL_ID = "doubt_bubble_overlay_channel"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "com.romit.doubtbubble.action.STOP"
        private const val ACTION_OPEN_CARD = "com.romit.doubtbubble.action.OPEN_CARD"
        const val ACTION_SET_PROJECTION = "com.romit.doubtbubble.action.SET_PROJECTION"
        const val ACTION_PROJECTION_DECLINED = "com.romit.doubtbubble.action.PROJECTION_DECLINED"
        const val EXTRA_PROJECTION_RESULT_CODE = "extra_projection_result_code"
        const val EXTRA_PROJECTION_DATA = "extra_projection_data"

        private const val DRAFT_PREFS = "doubt_bubble_draft"
        private const val KEY_DRAFT_TITLE = "draft_title"
        private const val KEY_DRAFT_CONTENT = "draft_content"

        private const val DOUBLE_TAP_TIMEOUT_MS = 260L
        private const val ARC_HOLD_TIMEOUT_MS = 240L
        private const val ACTION_PILL_AUTO_DISMISS_MS = 4500L
        private const val CAPTURE_BAR_AUTO_DISMISS_MS = 2500L
        private const val CAPTURE_BAR_INTERACTION_DISMISS_MS = 3500L
        private const val TAGGED_CONFIRM_DISMISS_MS = 2200L

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var hasActiveProjection: Boolean = false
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
