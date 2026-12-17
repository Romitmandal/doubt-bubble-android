package com.romit.doubtbubble.service

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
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
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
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
    private var isKeyboardShown = false

    private var speechRecognizer: SpeechRecognizer? = null
    private var isMicActive = false
    private var committedDoubtText = ""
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
                showCard()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        stopVoiceDictation()
        speechRecognizer?.destroy()
        speechRecognizer = null
        mainHandler.removeCallbacksAndMessages(null)

        removeViewSafe(bubbleBinding.root, isBubbleAttached).also { isBubbleAttached = false }
        removeViewSafe(closeTargetBinding.root, isCloseTargetAttached).also { isCloseTargetAttached = false }
        removeViewSafe(cardBinding.root, isCardAttached).also { isCardAttached = false }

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

        val initialWidth = minOf((screenW * 0.88f).toInt(), dp(400))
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

        bubbleBinding.root.setOnTouchListener { _, event ->
            val metrics = resources.displayMetrics
            val screenW = metrics.widthPixels
            val screenH = metrics.heightPixels

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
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
                        val targetCenterX = screenW / 2f
                        val targetCenterY = screenH - dp(66).toFloat()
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

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    hideCloseTarget()
                    if (!dragging) {
                        showCard()
                    } else if (overCloseTarget && event.actionMasked == MotionEvent.ACTION_UP) {
                        stopSelf()
                    }
                    true
                }

                else -> false
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupCardControls() {
        // Drag card by its header bar
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0
        var startY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var dragging = false

        cardBinding.layoutCardHeader.setOnTouchListener { _, event ->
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
                        cardParams.x = (startX + dx).coerceIn(0, (screenW - cardParams.width).coerceAtLeast(0))
                        cardParams.y = (startY + dy).coerceIn(0, (screenH - dp(120)).coerceAtLeast(0))
                        windowManager.updateViewLayout(cardBinding.root, cardParams)
                    }
                    true
                }

                else -> false
            }
        }

        // Keep committedDoubtText in sync with manual edits
        cardBinding.etDoubt.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!isUpdatingFromSpeech) {
                    committedDoubtText = s?.toString().orEmpty()
                }
            }
        })

        // One-tap focus on Title or Doubt box opens the soft keyboard for manual typing/editing
        val openKeyboardOnTap: (EditText) -> Unit = { target ->
            if (!isKeyboardShown) {
                setKeyboardMode(showKeyboard = true, targetEditText = target)
            }
        }
        cardBinding.etTitle.setOnClickListener { openKeyboardOnTap(cardBinding.etTitle) }
        cardBinding.etDoubt.setOnClickListener { openKeyboardOnTap(cardBinding.etDoubt) }

        // Dedicated Side Buttons: Mic & Keyboard Show/Hide
        cardBinding.btnMic.setOnClickListener { toggleVoiceDictation() }
        cardBinding.btnKeyboard.setOnClickListener {
            if (isKeyboardShown) {
                setKeyboardMode(showKeyboard = false)
            } else {
                setKeyboardMode(showKeyboard = true, targetEditText = cardBinding.etDoubt)
            }
        }

        // Expand / Shrink size toggle
        cardBinding.btnExpandToggle.setOnClickListener {
            isCardExpanded = !isCardExpanded
            applyCardSize()
        }

        // Minimize ("–") collapses to bubble while keeping draft
        cardBinding.btnMinimize.setOnClickListener {
            collapseToBubble(clearDraft = false)
        }

        // Cancel collapses to bubble without saving and clears draft
        cardBinding.btnCancel.setOnClickListener {
            collapseToBubble(clearDraft = true)
        }

        // Clear resets fields in-place
        cardBinding.btnClear.setOnClickListener {
            clearCardFields()
        }

        // Save stores offline, shows "Saved as Doubt #N" toast, and collapses to bubble
        cardBinding.btnSave.setOnClickListener {
            saveCurrentDoubt()
        }
    }

    private fun showBubble() {
        if (isCardAttached) {
            removeViewSafe(cardBinding.root, true)
            isCardAttached = false
        }
        if (!isBubbleAttached) {
            windowManager.addView(bubbleBinding.root, bubbleParams)
            isBubbleAttached = true
        }
    }

    private fun showCard() {
        if (isBubbleAttached) {
            removeViewSafe(bubbleBinding.root, true)
            isBubbleAttached = false
        }
        hideCloseTarget()

        // Refresh dynamic hint showing next sequential Doubt #N for today
        val nextNum = repository.peekNextDoubtNumberForToday()
        cardBinding.etTitle.hint = "Title (optional, auto Doubt $nextNum)"

        // Default to keyboard hidden so MCQ behind stays visible & mic is ready
        applyKeyboardFlags(showKeyboard = false)
        applyCardSizeParamsOnly()

        if (!isCardAttached) {
            windowManager.addView(cardBinding.root, cardParams)
            isCardAttached = true
        } else {
            windowManager.updateViewLayout(cardBinding.root, cardParams)
        }
    }

    private fun collapseToBubble(clearDraft: Boolean) {
        stopVoiceDictation()
        setKeyboardMode(showKeyboard = false)
        if (clearDraft) {
            clearCardFields()
        }
        showBubble()
    }

    private fun showCloseTarget() {
        updateCloseTargetHighlight(false)
        if (!isCloseTargetAttached) {
            windowManager.addView(closeTargetBinding.root, closeTargetParams)
            isCloseTargetAttached = true
        }
    }

    private fun hideCloseTarget() {
        if (isCloseTargetAttached) {
            removeViewSafe(closeTargetBinding.root, true)
            isCloseTargetAttached = false
        }
    }

    private fun updateCloseTargetHighlight(active: Boolean) {
        closeTargetBinding.ivCloseTarget.setBackgroundResource(
            if (active) R.drawable.bg_close_target_active else R.drawable.bg_close_target
        )
        val scale = if (active) 1.18f else 1.0f
        closeTargetBinding.ivCloseTarget.scaleX = scale
        closeTargetBinding.ivCloseTarget.scaleY = scale
    }

    private fun applyCardSizeParamsOnly() {
        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels
        val screenH = metrics.heightPixels
        val bodyParams = cardBinding.layoutBodyRow.layoutParams as LinearLayout.LayoutParams

        if (isCardExpanded) {
            cardParams.width = minOf((screenW * 0.94f).toInt(), dp(480))
            cardParams.height = (screenH * 0.62f).toInt()
            bodyParams.height = 0
            bodyParams.weight = 1f
            cardBinding.btnExpandToggle.setImageResource(R.drawable.ic_shrink)
        } else {
            cardParams.width = minOf((screenW * 0.88f).toInt(), dp(400))
            cardParams.height = WindowManager.LayoutParams.WRAP_CONTENT
            bodyParams.height = dp(112)
            bodyParams.weight = 0f
            cardBinding.btnExpandToggle.setImageResource(R.drawable.ic_expand)
        }

        cardBinding.layoutBodyRow.layoutParams = bodyParams
        cardParams.x = cardParams.x.coerceIn(0, (screenW - cardParams.width).coerceAtLeast(0))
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

    private fun setKeyboardMode(showKeyboard: Boolean, targetEditText: EditText? = null) {
        if (!showKeyboard) {
            cardBinding.etTitle.clearFocus()
            cardBinding.etDoubt.clearFocus()
            if (isCardAttached) {
                imm.hideSoftInputFromWindow(cardBinding.root.windowToken, 0)
            }
        }

        applyKeyboardFlags(showKeyboard)

        if (isCardAttached) {
            windowManager.updateViewLayout(cardBinding.root, cardParams)
        }

        if (showKeyboard && targetEditText != null && isCardAttached) {
            mainHandler.postDelayed({
                if (isCardAttached && isKeyboardShown) {
                    targetEditText.requestFocus()
                    targetEditText.setSelection(targetEditText.text?.length ?: 0)
                    imm.showSoftInput(targetEditText, InputMethodManager.SHOW_IMPLICIT)
                }
            }, 60L)
        }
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

        // Hide soft keyboard so the MCQ question behind stays visible while dictating
        if (isKeyboardShown) {
            setKeyboardMode(showKeyboard = false)
        }

        committedDoubtText = cardBinding.etDoubt.text?.toString().orEmpty()
        isMicActive = true
        updateMicUi(active = true)
        startListeningCycle()
    }

    private fun stopVoiceDictation() {
        isMicActive = false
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
        }
    }

    private fun ensureSpeechRecognizer(): SpeechRecognizer {
        val existing = speechRecognizer
        if (existing != null) return existing

        return SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) = Unit
                override fun onBeginningOfSpeech() = Unit
                override fun onRmsChanged(rmsdB: Float) = Unit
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
                        val combined = joinSpeechText(committedDoubtText, partial)
                        setDoubtTextFromSpeech(combined)
                    }
                }

                override fun onResults(results: Bundle?) {
                    val spoken = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                    if (spoken.isNotBlank()) {
                        committedDoubtText = joinSpeechText(committedDoubtText, spoken)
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
                        SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                            setDoubtTextFromSpeech(committedDoubtText)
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
                            // Reset recognizer cleanly on transient client/audio errors and retry once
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

    private fun clearCardFields() {
        committedDoubtText = ""
        isUpdatingFromSpeech = true
        cardBinding.etTitle.setText("")
        cardBinding.etDoubt.setText("")
        isUpdatingFromSpeech = false
        cardBinding.chipGroupSubject.clearCheck()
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

    private fun removeViewSafe(view: View, attached: Boolean) {
        if (attached) {
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {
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
