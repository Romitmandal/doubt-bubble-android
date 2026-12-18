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
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.MediaRecorder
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
import android.view.inputmethod.EditorInfo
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
import com.romit.doubtbubble.data.GeminiTranscriber
import com.romit.doubtbubble.data.SessionPrefs
import com.romit.doubtbubble.databinding.OverlayBubbleBinding
import com.romit.doubtbubble.databinding.OverlayCardBinding
import com.romit.doubtbubble.databinding.OverlayCloseTargetBinding
import com.romit.doubtbubble.databinding.OverlayMicTargetBinding
import com.romit.doubtbubble.databinding.OverlaySessionDialBinding
import com.romit.doubtbubble.ui.MainActivity
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs
import kotlin.math.hypot

class OverlayService : Service() {

    private enum class ActiveVoiceEngine { NONE, GEMINI, LOCAL_MIC }

    private lateinit var windowManager: WindowManager
    private lateinit var repository: DoubtRepository
    private lateinit var sessionPrefs: SessionPrefs
    private lateinit var imm: InputMethodManager
    private lateinit var draftPrefs: SharedPreferences
    private val serviceHandler = Handler(Looper.getMainLooper())

    private lateinit var bubbleBinding: OverlayBubbleBinding
    private lateinit var closeTargetBinding: OverlayCloseTargetBinding
    private lateinit var micTargetBinding: OverlayMicTargetBinding
    private lateinit var cardBinding: OverlayCardBinding
    private lateinit var dialBinding: OverlaySessionDialBinding

    private lateinit var bubbleParams: WindowManager.LayoutParams
    private lateinit var closeTargetParams: WindowManager.LayoutParams
    private lateinit var micTargetParams: WindowManager.LayoutParams
    private lateinit var cardParams: WindowManager.LayoutParams
    private lateinit var dialParams: WindowManager.LayoutParams

    private var isBubbleAttached = false
    private var isCloseTargetAttached = false
    private var isMicTargetAttached = false
    private var isCardAttached = false
    private var isDialAttached = false
    private var startedWithMicFgs = false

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

    // Hold & Swipe-Up Red Mic Voice Capture State
    private var activeVoiceEngine = ActiveVoiceEngine.NONE
    private var isVoiceRecording = false
    private var mediaRecorder: MediaRecorder? = null
    private var pendingAudioFile: File? = null
    private var bubblePulseAnimator: ValueAnimator? = null

    private var speechRecognizer: SpeechRecognizer? = null
    private var localCommittedText = ""
    private var localLatestPartial = ""
    private var localSilentTimeouts = 0
    private val restartLocalSpeechRunnable = Runnable {
        if (isVoiceRecording && activeVoiceEngine == ActiveVoiceEngine.LOCAL_MIC) {
            startLocalSpeechCycle()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        repository = DoubtRepository.getInstance(this)
        sessionPrefs = SessionPrefs.getInstance(this)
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
                if (!isCardAttached && !isDialAttached && !isVoiceRecording) {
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
            bubbleParams.x = bubbleParams.x.coerceIn(0, (screenW - dp(52)).coerceAtLeast(0))
            bubbleParams.y = bubbleParams.y.coerceIn(0, (screenH - dp(68)).coerceAtLeast(0))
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
        bubblePulseAnimator?.cancel()
        clearPendingFocusListener()
        cancelVoiceCaptureWithoutSaving()
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
        }
        speechRecognizer = null
        serviceHandler.removeCallbacksAndMessages(null)

        removeViewImmediateSafe(bubbleBinding.root, isBubbleAttached).also { isBubbleAttached = false }
        removeViewImmediateSafe(closeTargetBinding.root, isCloseTargetAttached).also { isCloseTargetAttached = false }
        removeViewImmediateSafe(micTargetBinding.root, isMicTargetAttached).also { isMicTargetAttached = false }
        removeViewImmediateSafe(cardBinding.root, isCardAttached).also { isCardAttached = false }
        removeViewImmediateSafe(dialBinding.root, isDialAttached).also { isDialAttached = false }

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
        startedWithMicFgs = hasAudio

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
        micTargetBinding = OverlayMicTargetBinding.inflate(inflater)
        cardBinding = OverlayCardBinding.inflate(inflater)
        dialBinding = OverlaySessionDialBinding.inflate(inflater)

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
        windowManager.addView(closeTargetBinding.root, closeTargetParams)
        isCloseTargetAttached = true

        micTargetParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = bubbleParams.x
            y = (bubbleParams.y - dp(82)).coerceAtLeast(dp(16))
        }

        micTargetBinding.root.visibility = View.GONE
        windowManager.addView(micTargetBinding.root, micTargetParams)
        isMicTargetAttached = true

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

        setupBubbleTouch()
        setupCardControls()
        setupCardImeAndBackSync()
        setupDialControls()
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
        var isMicGestureArmed = false
        var overMicTarget = false
        val targetLoc = IntArray(2)

        val longPressRunnable = Runnable {
            if (!dragging && !isVoiceRecording && isBubbleAttached) {
                isMicGestureArmed = true
                overMicTarget = false
                bubbleBinding.root.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                showMicTargetAboveBubble()
            }
        }

        bubbleBinding.root.setOnTouchListener { _, event ->
            val metrics = resources.displayMetrics
            val screenW = metrics.widthPixels
            val screenH = metrics.heightPixels

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    snapAnimator?.cancel()
                    serviceHandler.removeCallbacks(longPressRunnable)
                    startX = bubbleParams.x
                    startY = bubbleParams.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    dragging = false
                    overCloseTarget = false
                    isMicGestureArmed = false
                    overMicTarget = false
                    if (!isVoiceRecording) {
                        serviceHandler.postDelayed(longPressRunnable, HOLD_FOR_MIC_MS)
                    }
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        serviceHandler.removeCallbacks(longPressRunnable)
                        dragging = true
                        if (!isMicGestureArmed) {
                            showCloseTarget()
                        }
                    }
                    if (dragging && isBubbleAttached) {
                        bubbleParams.x = (startX + dx).coerceIn(0, (screenW - dp(50)).coerceAtLeast(0))
                        bubbleParams.y = (startY + dy).coerceIn(0, (screenH - dp(68)).coerceAtLeast(0))
                        windowManager.updateViewLayout(bubbleBinding.root, bubbleParams)

                        if (isMicGestureArmed) {
                            if (dy > dp(48)) {
                                isMicGestureArmed = false
                                overMicTarget = false
                                hideMicTarget()
                                showCloseTarget()
                            } else {
                                micTargetBinding.ivMicTarget.getLocationOnScreen(targetLoc)
                                val tW = micTargetBinding.ivMicTarget.width.takeIf { it > 0 } ?: dp(50)
                                val tH = micTargetBinding.ivMicTarget.height.takeIf { it > 0 } ?: dp(50)
                                val centerX = targetLoc[0] + tW / 2f
                                val centerY = targetLoc[1] + tH / 2f
                                val dist = hypot(
                                    (event.rawX - centerX).toDouble(),
                                    (event.rawY - centerY).toDouble()
                                )
                                val isOver = dist <= dp(58) || (dy <= -dp(48) && abs(dx) <= dp(76))
                                if (isOver != overMicTarget) {
                                    overMicTarget = isOver
                                    updateMicTargetHighlight(isOver)
                                    if (isOver) {
                                        bubbleBinding.root.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                    }
                                }
                            }
                        } else {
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
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    serviceHandler.removeCallbacks(longPressRunnable)
                    hideCloseTarget()
                    hideMicTarget()
                    when {
                        isMicGestureArmed && overMicTarget -> {
                            snapBubbleToEdge()
                            startRedBubbleVoiceCapture()
                        }
                        isMicGestureArmed -> {
                            snapBubbleToEdge()
                        }
                        !dragging -> {
                            if (isVoiceRecording) {
                                stopRedBubbleVoiceCaptureAndSave()
                            } else {
                                showCard()
                            }
                        }
                        overCloseTarget -> {
                            cancelVoiceCaptureWithoutSaving()
                            stopSelf()
                        }
                        else -> {
                            snapBubbleToEdge()
                        }
                    }
                    isMicGestureArmed = false
                    overMicTarget = false
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    serviceHandler.removeCallbacks(longPressRunnable)
                    hideCloseTarget()
                    hideMicTarget()
                    isMicGestureArmed = false
                    overMicTarget = false
                    if (dragging) {
                        snapBubbleToEdge()
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun showMicTargetAboveBubble() {
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels
        micTargetParams.x = (bubbleParams.x - dp(5)).coerceIn(dp(8), (screenW - dp(66)).coerceAtLeast(dp(8)))
        micTargetParams.y = (bubbleParams.y - dp(82)).coerceAtLeast(dp(16))
        if (isMicTargetAttached) {
            windowManager.updateViewLayout(micTargetBinding.root, micTargetParams)
        }
        updateMicTargetHighlight(false)
        micTargetBinding.root.visibility = View.VISIBLE
    }

    private fun hideMicTarget() {
        micTargetBinding.root.visibility = View.GONE
    }

    private fun updateMicTargetHighlight(active: Boolean) {
        micTargetBinding.ivMicTarget.setBackgroundResource(
            if (active) R.drawable.bg_mic_target_active else R.drawable.bg_mic_target
        )
        val scale = if (active) 1.22f else 1.0f
        micTargetBinding.ivMicTarget.scaleX = scale
        micTargetBinding.ivMicTarget.scaleY = scale
    }

    // --- Hold & Swipe-Up Voice Capture (Multi-Key Gemini Rotation + Local Mic Auto-Fallback) ---

    private fun startRedBubbleVoiceCapture() {
        if (isVoiceRecording) return

        val hasAudio = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasAudio) {
            Toast.makeText(
                this,
                "Grant Microphone permission in DoubtBubble app",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        if (!startedWithMicFgs) {
            startForegroundCompat()
        }

        when (sessionPrefs.voiceMode) {
            SessionPrefs.VoiceMode.ALWAYS_LOCAL -> {
                startLocalSpeechRecording()
            }
            SessionPrefs.VoiceMode.GEMINI_AUTO_FALLBACK -> {
                val configured = sessionPrefs.getConfiguredKeys()
                val available = sessionPrefs.getAvailableKeys()
                when {
                    configured.isEmpty() -> {
                        Toast.makeText(
                            this,
                            "No Gemini key saved → Using Local Mic",
                            Toast.LENGTH_SHORT
                        ).show()
                        startLocalSpeechRecording()
                    }
                    available.isEmpty() -> {
                        // All configured keys are in cooldown — silently use Local Mic
                        startLocalSpeechRecording()
                    }
                    else -> {
                        startGeminiAudioRecording()
                    }
                }
            }
            SessionPrefs.VoiceMode.ALWAYS_GEMINI -> {
                val configured = sessionPrefs.getConfiguredKeys()
                val available = sessionPrefs.getAvailableKeys()
                when {
                    configured.isEmpty() -> {
                        Toast.makeText(
                            this,
                            "Add Gemini API Key in Settings first",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    available.isEmpty() -> {
                        Toast.makeText(
                            this,
                            "All Gemini keys are in cooldown — tap Reset All Keys Now in Settings",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    else -> {
                        startGeminiAudioRecording()
                    }
                }
            }
        }
    }

    private fun startGeminiAudioRecording() {
        val file = File(cacheDir, "doubt_audio.m4a")
        try {
            if (file.exists()) file.delete()
        } catch (_: Exception) {
        }

        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        try {
            recorder.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioSamplingRate(16000)
                setAudioEncodingBitRate(32000)
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
            mediaRecorder = recorder
            pendingAudioFile = file
            activeVoiceEngine = ActiveVoiceEngine.GEMINI
            isVoiceRecording = true
            setBubbleRecordingVisual(true)
        } catch (e: Exception) {
            try {
                recorder.release()
            } catch (_: Exception) {
            }
            try {
                if (file.exists()) file.delete()
            } catch (_: Exception) {
            }
            mediaRecorder = null
            pendingAudioFile = null
            activeVoiceEngine = ActiveVoiceEngine.NONE
            isVoiceRecording = false
            setBubbleRecordingVisual(false)
            Toast.makeText(
                this,
                "Could not start mic: ${e.message ?: "error"}",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun startLocalSpeechRecording() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            Toast.makeText(
                this,
                "Speech recognition is not available on this device",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        localCommittedText = ""
        localLatestPartial = ""
        localSilentTimeouts = 0
        activeVoiceEngine = ActiveVoiceEngine.LOCAL_MIC
        isVoiceRecording = true
        setBubbleRecordingVisual(true)
        startLocalSpeechCycle()
    }

    private fun ensureSpeechRecognizer(): SpeechRecognizer {
        val existing = speechRecognizer
        if (existing != null) return existing

        return SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() {
                    localSilentTimeouts = 0
                }
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() = Unit
                override fun onEvent(eventType: Int, params: Bundle?) = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    if (!isVoiceRecording || activeVoiceEngine != ActiveVoiceEngine.LOCAL_MIC) return
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                    if (partial.isNotBlank()) {
                        localSilentTimeouts = 0
                        localLatestPartial = partial
                    }
                }

                override fun onResults(results: Bundle?) {
                    if (!isVoiceRecording || activeVoiceEngine != ActiveVoiceEngine.LOCAL_MIC) return
                    val spoken = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                    val toCommit = spoken.ifBlank { localLatestPartial }
                    localLatestPartial = ""
                    if (toCommit.isNotBlank()) {
                        localSilentTimeouts = 0
                        localCommittedText = joinSpeechText(localCommittedText, toCommit)
                    }
                    serviceHandler.removeCallbacks(restartLocalSpeechRunnable)
                    serviceHandler.postDelayed(restartLocalSpeechRunnable, 150L)
                }

                override fun onError(error: Int) {
                    if (!isVoiceRecording || activeVoiceEngine != ActiveVoiceEngine.LOCAL_MIC) return
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH,
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                            if (localLatestPartial.isNotBlank()) {
                                localCommittedText = joinSpeechText(localCommittedText, localLatestPartial)
                                localLatestPartial = ""
                                localSilentTimeouts = 0
                            } else {
                                localSilentTimeouts++
                            }

                            if (localSilentTimeouts >= MAX_LOCAL_SILENT_TIMEOUTS) {
                                stopRedBubbleVoiceCaptureAndSave()
                            } else {
                                serviceHandler.removeCallbacks(restartLocalSpeechRunnable)
                                serviceHandler.postDelayed(restartLocalSpeechRunnable, 250L)
                            }
                        }
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                            serviceHandler.removeCallbacks(restartLocalSpeechRunnable)
                            serviceHandler.postDelayed(restartLocalSpeechRunnable, 250L)
                        }
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                            cancelVoiceCaptureWithoutSaving()
                            Toast.makeText(
                                this@OverlayService,
                                "Microphone permission required",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        else -> {
                            try {
                                speechRecognizer?.destroy()
                            } catch (_: Exception) {
                            }
                            speechRecognizer = null
                            serviceHandler.removeCallbacks(restartLocalSpeechRunnable)
                            serviceHandler.postDelayed(restartLocalSpeechRunnable, 400L)
                        }
                    }
                }
            })
            speechRecognizer = this
        }
    }

    private fun startLocalSpeechCycle() {
        if (!isVoiceRecording || activeVoiceEngine != ActiveVoiceEngine.LOCAL_MIC) return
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
            cancelVoiceCaptureWithoutSaving()
        }
    }

    private fun stopRedBubbleVoiceCaptureAndSave() {
        if (!isVoiceRecording) return
        val engine = activeVoiceEngine
        isVoiceRecording = false
        activeVoiceEngine = ActiveVoiceEngine.NONE
        setBubbleRecordingVisual(false)

        when (engine) {
            ActiveVoiceEngine.GEMINI -> stopAndTranscribeGeminiAudio()
            ActiveVoiceEngine.LOCAL_MIC -> stopAndSaveLocalSpeech()
            ActiveVoiceEngine.NONE -> Unit
        }
    }

    private fun stopAndTranscribeGeminiAudio() {
        var stoppedOk = false
        try {
            mediaRecorder?.stop()
            stoppedOk = true
        } catch (_: RuntimeException) {
            stoppedOk = false
        } finally {
            try {
                mediaRecorder?.reset()
            } catch (_: Exception) {
            }
            try {
                mediaRecorder?.release()
            } catch (_: Exception) {
            }
            mediaRecorder = null
        }

        val audioFile = pendingAudioFile
        pendingAudioFile = null

        if (!stoppedOk || audioFile == null || !audioFile.exists() || audioFile.length() < 512L) {
            try {
                audioFile?.delete()
            } catch (_: Exception) {
            }
            Toast.makeText(this, "Recording too short", Toast.LENGTH_SHORT).show()
            return
        }

        val availableKeys = sessionPrefs.getAvailableKeys()
        val modeAtStop = sessionPrefs.voiceMode
        if (availableKeys.isEmpty()) {
            try {
                audioFile.delete()
            } catch (_: Exception) {
            }
            val msg = if (modeAtStop == SessionPrefs.VoiceMode.GEMINI_AUTO_FALLBACK) {
                "All Gemini keys hit limit → Switched to Local Mic"
            } else {
                "No available Gemini keys"
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            return
        }

        Toast.makeText(this, "Saving doubt...", Toast.LENGTH_SHORT).show()
        val activeSession = sessionPrefs.getActiveSession()

        GeminiTranscriber.transcribeWithRotation(
            audioFile = audioFile,
            keys = availableKeys,
            onKeyCooldown = { slotIndex, reason ->
                sessionPrefs.activateKeyCooldown(slotIndex, reason)
            },
            onKeySwitched = { fromNum, toNum ->
                Toast.makeText(
                    this,
                    "Key $fromNum limit hit → Using Key $toNum",
                    Toast.LENGTH_SHORT
                ).show()
            },
            onComplete = { result ->
                when (result) {
                    is GeminiTranscriber.RotationResult.Success -> {
                        repository.addDoubt(
                            rawTitle = "",
                            content = result.text,
                            subject = "",
                            session = activeSession
                        )
                        Toast.makeText(this, "Doubt saved ✓", Toast.LENGTH_SHORT).show()
                    }
                    is GeminiTranscriber.RotationResult.AllKeysExhausted -> {
                        if (modeAtStop == SessionPrefs.VoiceMode.GEMINI_AUTO_FALLBACK) {
                            Toast.makeText(
                                this,
                                "All Gemini keys hit limit → Switched to Local Mic",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            Toast.makeText(this, result.message, Toast.LENGTH_SHORT).show()
                        }
                    }
                    is GeminiTranscriber.RotationResult.NetworkFailure -> {
                        if (modeAtStop == SessionPrefs.VoiceMode.GEMINI_AUTO_FALLBACK) {
                            Toast.makeText(
                                this,
                                "All Gemini keys hit limit → Switched to Local Mic",
                                Toast.LENGTH_SHORT
                            ).show()
                        } else {
                            Toast.makeText(this, result.message, Toast.LENGTH_SHORT).show()
                        }
                    }
                    is GeminiTranscriber.RotationResult.OtherError -> {
                        Toast.makeText(this, result.message, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
    }

    private fun stopAndSaveLocalSpeech() {
        serviceHandler.removeCallbacks(restartLocalSpeechRunnable)
        val captured = joinSpeechText(localCommittedText, localLatestPartial).trim()
        localCommittedText = ""
        localLatestPartial = ""
        localSilentTimeouts = 0
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {
        }

        if (captured.isNotBlank()) {
            val activeSession = sessionPrefs.getActiveSession()
            repository.addDoubt(
                rawTitle = "",
                content = captured,
                subject = "",
                session = activeSession
            )
            Toast.makeText(this, "Doubt saved ✓", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "No speech detected", Toast.LENGTH_SHORT).show()
        }
    }

    private fun cancelVoiceCaptureWithoutSaving() {
        isVoiceRecording = false
        activeVoiceEngine = ActiveVoiceEngine.NONE
        serviceHandler.removeCallbacks(restartLocalSpeechRunnable)

        try {
            mediaRecorder?.stop()
        } catch (_: Exception) {
        }
        try {
            mediaRecorder?.reset()
        } catch (_: Exception) {
        }
        try {
            mediaRecorder?.release()
        } catch (_: Exception) {
        }
        mediaRecorder = null

        try {
            pendingAudioFile?.delete()
        } catch (_: Exception) {
        }
        pendingAudioFile = null

        localCommittedText = ""
        localLatestPartial = ""
        localSilentTimeouts = 0
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {
        }

        if (::bubbleBinding.isInitialized) {
            setBubbleRecordingVisual(false)
        }
    }

    private fun setBubbleRecordingVisual(recording: Boolean) {
        bubblePulseAnimator?.cancel()
        bubblePulseAnimator = null

        if (recording) {
            bubbleBinding.ivBubble.setBackgroundResource(R.drawable.bg_bubble_recording)
            bubbleBinding.ivBubble.setImageResource(R.drawable.ic_mic)
            bubbleBinding.ivBubble.setColorFilter(Color.WHITE)
            bubblePulseAnimator = ValueAnimator.ofFloat(1.0f, 1.15f).apply {
                duration = 650L
                repeatMode = ValueAnimator.REVERSE
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { anim ->
                    val s = anim.animatedValue as Float
                    bubbleBinding.ivBubble.scaleX = s
                    bubbleBinding.ivBubble.scaleY = s
                }
                start()
            }
        } else {
            bubbleBinding.ivBubble.scaleX = 1f
            bubbleBinding.ivBubble.scaleY = 1f
            bubbleBinding.ivBubble.setBackgroundResource(R.drawable.bg_bubble)
            bubbleBinding.ivBubble.setImageResource(R.drawable.ic_bubble)
            bubbleBinding.ivBubble.setColorFilter(Color.parseColor("#F8FAFC"))
        }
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

    private fun snapBubbleToEdge() {
        if (!isBubbleAttached) return
        val screenW = resources.displayMetrics.widthPixels
        val bubbleW = bubbleBinding.root.width.takeIf { it > 0 } ?: dp(52)
        val margin = dp(8)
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
        }
    }

    private fun openSessionDialOverlay(returnToMiniBarAfterDial: Boolean) {
        pendingDialReturnToMiniBar = returnToMiniBarAfterDial
        clearPendingFocusListener()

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
            windowManager.addView(dialBinding.root, dialParams)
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

    private fun showBubble() {
        if (isCardAttached) {
            isCardAttached = false
            removeViewImmediateSafe(cardBinding.root, true)
        }
        if (isDialAttached) {
            isDialAttached = false
            removeViewImmediateSafe(dialBinding.root, true)
        }
        hideCloseTarget()
        hideMicTarget()

        if (!isBubbleAttached) {
            val metrics = resources.displayMetrics
            bubbleParams.x = bubbleParams.x.coerceIn(0, (metrics.widthPixels - dp(52)).coerceAtLeast(0))
            bubbleParams.y = bubbleParams.y.coerceIn(0, (metrics.heightPixels - dp(68)).coerceAtLeast(0))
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
        hideMicTarget()

        val nextNum = repository.peekNextDoubtNumberForToday()
        cardBinding.etTitle.hint = "Title (optional, auto Doubt $nextNum)"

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
            windowManager.addView(cardBinding.root, cardParams)
            isCardAttached = true
        } else {
            windowManager.updateViewLayout(cardBinding.root, cardParams)
        }

        requestFocusAndShowImeWhenReady(cardBinding.etDoubt)
    }

    private fun showExpandedCardDirect() {
        clearPendingFocusListener()
        val nextNum = repository.peekNextDoubtNumberForToday()
        cardBinding.etTitle.hint = "Title (optional, auto Doubt $nextNum)"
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
            windowManager.addView(cardBinding.root, cardParams)
            isCardAttached = true
        } else {
            windowManager.updateViewLayout(cardBinding.root, cardParams)
        }

        requestFocusAndShowImeWhenReady(cardBinding.etDoubt)
    }

    private fun collapseToBubble(clearDraft: Boolean) {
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
            windowManager.updateViewLayout(cardBinding.root, cardParams)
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

    private fun clearCardFields() {
        cardBinding.etTitle.setText("")
        cardBinding.etDoubt.setText("")
        draftPrefs.edit().clear().apply()
    }

    private fun saveCurrentDoubt() {
        val title = cardBinding.etTitle.text?.toString().orEmpty()
        val content = cardBinding.etDoubt.text?.toString().orEmpty()
        if (title.isBlank() && content.isBlank()) {
            Toast.makeText(this, "Enter or dictate a doubt first", Toast.LENGTH_SHORT).show()
            return
        }

        val activeSession = sessionPrefs.getActiveSession()
        val result = repository.addDoubt(
            rawTitle = title,
            content = content,
            subject = "",
            session = activeSession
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
        private const val CHANNEL_ID = "doubt_bubble_overlay_channel"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "com.romit.doubtbubble.action.STOP"
        private const val ACTION_OPEN_CARD = "com.romit.doubtbubble.action.OPEN_CARD"
        private const val DRAFT_PREFS = "doubt_bubble_draft"
        private const val KEY_DRAFT_TITLE = "draft_title"
        private const val KEY_DRAFT_CONTENT = "draft_content"
        private const val HOLD_FOR_MIC_MS = 375L
        private const val MAX_LOCAL_SILENT_TIMEOUTS = 6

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
