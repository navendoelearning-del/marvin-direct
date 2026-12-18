package de.schaefer.marvindirect

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import de.schaefer.marvindirect.shared.AiVoicePlayer
import de.schaefer.marvindirect.shared.MarvinPrefs
import de.schaefer.marvindirect.shared.WebhookClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

class WatchMainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FROM_COMPLICATION = "extra_from_complication"
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeJob: Job? = null

    private var speechRecognizer: SpeechRecognizer? = null
    private lateinit var voicePlayer: AiVoicePlayer
    private var isListening = false
    private var isThinking = false
    private var isActivityResumed = false
    private var isFollowUpTurn = false
    private var followUpRetryCount = 0
    private var listenStartedAtElapsed = 0L
    private var userManuallyPaused = false
    private var lastPartial = ""
    private var pulseAnimator: ObjectAnimator? = null

    private lateinit var rootScroll: ScrollView
    private lateinit var statusText: TextView
    private lateinit var mainText: TextView
    private lateinit var heroCircle: FrameLayout
    private lateinit var heroBg: GradientDrawable
    private lateinit var settingsPanel: LinearLayout
    private lateinit var watchUrlInput: EditText
    private lateinit var watchTtsSwitch: Switch
    private lateinit var watchAutoSwitch: Switch
    private lateinit var watchDialogSwitch: Switch
    private lateinit var watchSystemDialogSwitch: Switch

    private val watchAudioAttrs: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    private val configReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshSettingsFields()
            statusText.text = "Bereit (Sync ✓)"
        }
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            beginVoiceInput(isFollowUp = false)
        } else {
            statusText.text = "Mikrofon freigeben!"
        }
    }

    private val systemSpeechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        setHeroVisual(listening = false, thinking = false, speaking = false)
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
            if (!spoken.isNullOrEmpty()) {
                sendToMarvin(spoken)
            } else {
                statusText.text = "Tippen zum Sprechen"
            }
        } else {
            statusText.text = "Tippen zum Sprechen"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        voicePlayer = AiVoicePlayer(this) { speakingNow ->
            setHeroVisual(listening = isListening, thinking = isThinking, speaking = speakingNow)
        }

        buildRoundWatchUi()
        refreshSettingsFields()

        val filter = IntentFilter(WatchConfigListenerService.ACTION_CONFIG_UPDATED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(configReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(configReceiver, filter)
        }

        val fromComplication = intent?.getBooleanExtra(EXTRA_FROM_COMPLICATION, false) == true
        if (MarvinPrefs.isWebhookConfigured(this) && (fromComplication || MarvinPrefs.isAutoListen(this))) {
            window.decorView.postDelayed({ checkMicAndStart() }, 180)
        } else if (!MarvinPrefs.isWebhookConfigured(this)) {
            statusText.text = "Auf Phone synchronisieren"
            mainText.text = "Öffne Marvin Direct auf deinem Pixel Phone und tippe auf 'Speichern & an Pixel Watch senden'."
        }
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
    }

    override fun onPause() {
        isActivityResumed = false
        mainHandler.removeCallbacksAndMessages(null)
        if (isListening) {
            stopInlineListening()
        }
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_FROM_COMPLICATION, false) || MarvinPrefs.isAutoListen(this)) {
            if (MarvinPrefs.isWebhookConfigured(this)) {
                checkMicAndStart()
            }
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    private fun buildRoundWatchUi() {
        val screenWidth = resources.displayMetrics.widthPixels
        val safeSidePad = (screenWidth * 0.13f).toInt()
        val safeTopBottomPad = (screenWidth * 0.15f).toInt()

        rootScroll = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            isFillViewport = true
            isFocusable = true
            isFocusableInTouchMode = true
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(safeSidePad, safeTopBottomPad, safeSidePad, safeTopBottomPad + dp(14))
        }

        statusText = TextView(this).apply {
            text = "Marvin bereit"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        col.addView(statusText)

        heroBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#0D1829"))
            setStroke(dp(2), Color.parseColor("#1E3A5F"))
        }

        heroCircle = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(82), dp(82)).apply {
                topMargin = dp(6)
                bottomMargin = dp(6)
            }
            background = heroBg
            setOnClickListener {
                mainHandler.removeCallbacksAndMessages(null)
                if (voicePlayer.isSpeaking()) {
                    userManuallyPaused = false
                    voicePlayer.stop()
                    hapticTick(20)
                    mainHandler.postDelayed({ checkMicAndStart(isFollowUp = false) }, 260L)
                } else if (isListening) {
                    userManuallyPaused = true
                    stopInlineListening()
                    statusText.text = "Pausiert"
                } else {
                    userManuallyPaused = false
                    checkMicAndStart(isFollowUp = false)
                }
            }
        }

        val logoIcon = ImageView(this).apply {
            setImageResource(R.drawable.marvin_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(66), dp(66), Gravity.CENTER)
        }
        heroCircle.addView(logoIcon)
        col.addView(heroCircle)

        mainText = TextView(this).apply {
            val prev = MarvinPrefs.getLastAnswer(this@WatchMainActivity)
            text = if (prev.isNotEmpty()) prev else "Tippe auf Marvin"
            setTextColor(Color.WHITE)
            textSize = 14.5f
            gravity = Gravity.CENTER_HORIZONTAL
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(4), 0, dp(10))
            setOnClickListener {
                mainHandler.removeCallbacksAndMessages(null)
                voicePlayer.stop()
            }
        }
        col.addView(mainText)

        val settingsToggle = TextView(this).apply {
            text = "⚙ Optionen"
            setTextColor(Color.parseColor("#64748B"))
            textSize = 11.5f
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                settingsPanel.visibility =
                    if (settingsPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        col.addView(settingsToggle)

        settingsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, dp(8))
        }

        watchTtsSwitch = Switch(this).apply {
            text = "KI-Stimme"
            setTextColor(Color.WHITE)
            textSize = 12f
            setOnCheckedChangeListener { _, checked ->
                MarvinPrefs.setTtsEnabled(this@WatchMainActivity, checked)
                if (!checked) voicePlayer.stop()
            }
        }
        settingsPanel.addView(watchTtsSwitch)

        watchAutoSwitch = Switch(this).apply {
            text = "Auto-Mikro"
            setTextColor(Color.WHITE)
            textSize = 12f
            setOnCheckedChangeListener { _, checked ->
                MarvinPrefs.setAutoListen(this@WatchMainActivity, checked)
            }
        }
        settingsPanel.addView(watchAutoSwitch)

        watchDialogSwitch = Switch(this).apply {
            text = "Dialog-Modus"
            setTextColor(Color.WHITE)
            textSize = 12f
            setOnCheckedChangeListener { _, checked ->
                MarvinPrefs.setContinuousDialog(this@WatchMainActivity, checked)
            }
        }
        settingsPanel.addView(watchDialogSwitch)

        watchSystemDialogSwitch = Switch(this).apply {
            text = "Wear-Sprachfeld"
            setTextColor(Color.WHITE)
            textSize = 12f
            setOnCheckedChangeListener { _, checked ->
                MarvinPrefs.setUseSystemVoiceDialog(this@WatchMainActivity, checked)
            }
        }
        settingsPanel.addView(watchSystemDialogSwitch)

        watchUrlInput = EditText(this).apply {
            hint = "Webhook-URL"
            setHintTextColor(Color.parseColor("#475569"))
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        settingsPanel.addView(watchUrlInput)

        val saveWatchUrlBtn = Button(this).apply {
            text = "URL sichern"
            isAllCaps = false
            textSize = 11.5f
            setOnClickListener {
                MarvinPrefs.setWebhookUrl(this@WatchMainActivity, watchUrlInput.text?.toString() ?: "")
                settingsPanel.visibility = View.GONE
                statusText.text = "Gespeichert ✓"
            }
        }
        settingsPanel.addView(saveWatchUrlBtn)

        col.addView(settingsPanel)
        rootScroll.addView(col)
        setContentView(rootScroll)
        rootScroll.requestFocus()
    }

    private fun refreshSettingsFields() {
        watchTtsSwitch.isChecked = MarvinPrefs.isTtsEnabled(this)
        watchAutoSwitch.isChecked = MarvinPrefs.isAutoListen(this)
        watchDialogSwitch.isChecked = MarvinPrefs.isContinuousDialog(this)
        watchSystemDialogSwitch.isChecked = MarvinPrefs.useSystemVoiceDialog(this)
        watchUrlInput.setText(MarvinPrefs.getWebhookUrl(this))
    }

    private fun checkMicAndStart(isFollowUp: Boolean = false) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            beginVoiceInput(isFollowUp = isFollowUp)
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun beginVoiceInput(isFollowUp: Boolean) {
        if (!isActivityResumed && isFollowUp) return
        mainHandler.removeCallbacksAndMessages(null)
        userManuallyPaused = false
        if (!isFollowUp) {
            voicePlayer.stop()
            hapticTick(25)
        }
        isFollowUpTurn = isFollowUp
        followUpRetryCount = 0
        lastPartial = ""

        val delayMs = if (isFollowUp) 480L else 0L
        if (isFollowUp) {
            statusText.text = "Rückfrage …"
        }
        mainHandler.postDelayed({
            if (isActivityResumed && !userManuallyPaused) {
                startWatchRecognizerInternal(forceRecreate = false)
            }
        }, delayMs)
    }

    private fun getOrCreateWatchRecognizer(forceRecreate: Boolean): SpeechRecognizer {
        if (forceRecreate) {
            try {
                speechRecognizer?.destroy()
            } catch (_: Exception) {}
            speechRecognizer = null
        }
        val existing = speechRecognizer
        if (existing != null) return existing

        val created = SpeechRecognizer.createSpeechRecognizer(this)
        created.setRecognitionListener(
            object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    listenStartedAtElapsed = SystemClock.elapsedRealtime()
                    setHeroVisual(listening = true, thinking = false, speaking = false)
                    statusText.text = if (isFollowUpTurn) "Höre weiter zu …" else "Sprich jetzt …"
                }

                override fun onBeginningOfSpeech() {
                    if (lastPartial.isEmpty()) {
                        mainText.text = "…"
                    }
                }

                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    setHeroVisual(listening = false, thinking = true, speaking = false)
                    statusText.text = "Sende …"
                }

                override fun onError(error: Int) {
                    if (userManuallyPaused) return
                    val elapsedMs = SystemClock.elapsedRealtime() - listenStartedAtElapsed
                    val wasFollowUp = isFollowUpTurn
                    setHeroVisual(listening = false, thinking = false, speaking = false)

                    if (lastPartial.length > 3 &&
                        (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    ) {
                        val recovered = lastPartial
                        lastPartial = ""
                        sendToMarvin(recovered)
                        return
                    }

                    if ((wasFollowUp || elapsedMs < 1500L) &&
                        elapsedMs < 2400L &&
                        followUpRetryCount < 2 &&
                        error != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                    ) {
                        followUpRetryCount++
                        val fresh = (error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
                        mainHandler.postDelayed({
                            if (isActivityResumed && !userManuallyPaused) {
                                startWatchRecognizerInternal(forceRecreate = fresh)
                            }
                        }, 450L)
                        return
                    }

                    if (!wasFollowUp && followUpRetryCount == 0 && (
                            error == SpeechRecognizer.ERROR_CLIENT ||
                                error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                            )
                    ) {
                        openWearSpeechOverlay()
                    } else {
                        isFollowUpTurn = false
                        statusText.text = if (wasFollowUp) "Dialog beendet" else "Tippen zum Sprechen"
                    }
                }

                override fun onResults(results: Bundle?) {
                    setHeroVisual(listening = false, thinking = false, speaking = false)
                    val spoken = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                        .orEmpty()
                        .ifEmpty { lastPartial.trim() }
                    lastPartial = ""
                    if (spoken.isNotEmpty()) {
                        val cleaned = spoken.lowercase(Locale.GERMAN)
                            .filter { it.isLetterOrDigit() || it.isWhitespace() }
                            .trim()
                        if (cleaned in setOf("stopp", "stop", "ende", "fertig", "danke das wars", "tschüss")) {
                            isFollowUpTurn = false
                            statusText.text = "Dialog beendet ✓"
                        } else {
                            sendToMarvin(spoken)
                        }
                    } else {
                        val elapsedMs = SystemClock.elapsedRealtime() - listenStartedAtElapsed
                        if (isFollowUpTurn && elapsedMs < 2200L && followUpRetryCount < 2) {
                            followUpRetryCount++
                            mainHandler.postDelayed({
                                if (isActivityResumed && !userManuallyPaused) {
                                    startWatchRecognizerInternal(forceRecreate = false)
                                }
                            }, 400L)
                        } else {
                            isFollowUpTurn = false
                            statusText.text = "Tippen zum Sprechen"
                        }
                    }
                }

                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                    if (!partial.isNullOrEmpty()) {
                        lastPartial = partial
                        mainText.text = partial
                    }
                }

                override fun onEvent(eventType: Int, params: Bundle?) {}
            }
        )
        speechRecognizer = created
        return created
    }

    private fun startWatchRecognizerInternal(forceRecreate: Boolean) {
        if (MarvinPrefs.useSystemVoiceDialog(this) || !SpeechRecognizer.isRecognitionAvailable(this)) {
            if (!isFollowUpTurn) openWearSpeechOverlay()
            return
        }

        try {
            val recognizer = getOrCreateWatchRecognizer(forceRecreate)
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "de-DE")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            listenStartedAtElapsed = SystemClock.elapsedRealtime()
            setHeroVisual(listening = true, thinking = false, speaking = false)
            recognizer.startListening(intent)
        } catch (_: Exception) {
            if (!isFollowUpTurn) openWearSpeechOverlay()
        }
    }

    private fun openWearSpeechOverlay() {
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "de-DE")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Marvin …")
            }
            setHeroVisual(listening = true, thinking = false, speaking = false)
            systemSpeechLauncher.launch(intent)
        } catch (_: Exception) {
            setHeroVisual(listening = false, thinking = false, speaking = false)
            statusText.text = "Sprachdienst fehlt"
        }
    }

    private fun stopInlineListening() {
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {}
        setHeroVisual(listening = false, thinking = false, speaking = false)
    }

    private fun setHeroVisual(listening: Boolean, thinking: Boolean, speaking: Boolean) {
        isListening = listening
        isThinking = thinking
        pulseAnimator?.cancel()

        when {
            listening -> {
                heroCircle.alpha = 1f
                heroBg.setColor(Color.parseColor("#0A2E24"))
                heroBg.setStroke(dp(3), Color.parseColor("#22D3EE"))
                pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
                    heroCircle,
                    PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.12f, 1f),
                    PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.12f, 1f)
                ).apply {
                    duration = 820
                    repeatCount = ObjectAnimator.INFINITE
                    start()
                }
            }
            thinking -> {
                heroCircle.scaleX = 1f
                heroCircle.scaleY = 1f
                heroBg.setColor(Color.parseColor("#172554"))
                heroBg.setStroke(dp(2), Color.parseColor("#38BDF8"))
                pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
                    heroCircle,
                    PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.7f, 1f)
                ).apply {
                    duration = 680
                    repeatCount = ObjectAnimator.INFINITE
                    start()
                }
            }
            speaking -> {
                heroCircle.alpha = 1f
                heroBg.setColor(Color.parseColor("#0C2D48"))
                heroBg.setStroke(dp(3), Color.parseColor("#38BDF8"))
                pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
                    heroCircle,
                    PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.06f, 1f),
                    PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.06f, 1f)
                ).apply {
                    duration = 620
                    repeatCount = ObjectAnimator.INFINITE
                    start()
                }
            }
            else -> {
                heroCircle.scaleX = 1f
                heroCircle.scaleY = 1f
                heroCircle.alpha = 1f
                heroBg.setColor(Color.parseColor("#0D1829"))
                heroBg.setStroke(dp(2), Color.parseColor("#1E3A5F"))
            }
        }
    }

    private fun sendToMarvin(spokenText: String) {
        hapticTick(20)
        statusText.text = "Marvin denkt …"
        mainText.text = "„$spokenText“"
        rootScroll.smoothScrollTo(0, 0)
        setHeroVisual(listening = false, thinking = true, speaking = false)

        activeJob?.cancel()
        activeJob = uiScope.launch {
            val result = WebhookClient.sendAnfrage(
                context = this@WatchMainActivity,
                spokenText = spokenText,
                sourceDevice = "pixel_watch"
            )
            result.onSuccess { res ->
                hapticTick(45)
                setHeroVisual(listening = false, thinking = false, speaking = false)
                statusText.text = String.format(Locale.GERMAN, "Marvin (%.1f s)", res.durationMs / 1000.0)
                mainText.text = res.displayText
                rootScroll.requestFocus()

                val wantFollowUp = MarvinPrefs.isContinuousDialog(this@WatchMainActivity)

                if (MarvinPrefs.isTtsEnabled(this@WatchMainActivity)) {
                    voicePlayer.speak(
                        speechText = res.speechText,
                        audioBase64 = res.audioBase64,
                        audioMime = res.audioMime,
                        speed = MarvinPrefs.getVoiceSpeed(this@WatchMainActivity),
                        audioAttributes = watchAudioAttrs
                    ) {
                        if (wantFollowUp && isActivityResumed && !userManuallyPaused) {
                            checkMicAndStart(isFollowUp = true)
                        }
                    }
                } else if (wantFollowUp && isActivityResumed && !userManuallyPaused) {
                    checkMicAndStart(isFollowUp = true)
                }
            }.onFailure { err ->
                setHeroVisual(listening = false, thinking = false, speaking = false)
                statusText.text = "Fehler"
                mainText.text = err.localizedMessage ?: "Verbindung zu n8n fehlgeschlagen."
            }
        }
    }

    private fun hapticTick(ms: Long) {
        try {
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        try {
            unregisterReceiver(configReceiver)
        } catch (_: Exception) {}
        pulseAnimator?.cancel()
        try {
            speechRecognizer?.destroy()
            speechRecognizer = null
        } catch (_: Exception) {}
        voicePlayer.shutdown()
        uiScope.cancel()
        super.onDestroy()
    }
}
