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
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
import de.schaefer.marvindirect.shared.MarvinPrefs
import de.schaefer.marvindirect.shared.WebhookClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale

class WatchMainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    companion object {
        const val EXTRA_FROM_COMPLICATION = "extra_from_complication"
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeJob: Job? = null

    private var speechRecognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var isListening = false
    private var isActivityResumed = false
    private var pulseAnimator: ObjectAnimator? = null

    private val autoFollowUpRunnable = Runnable {
        if (isActivityResumed && !isListening && MarvinPrefs.isAutoListen(this)) {
            checkMicAndStart()
        }
    }

    private lateinit var rootScroll: ScrollView
    private lateinit var statusText: TextView
    private lateinit var mainText: TextView
    private lateinit var micCircle: FrameLayout
    private lateinit var micBg: GradientDrawable
    private lateinit var settingsPanel: LinearLayout
    private lateinit var watchUrlInput: EditText
    private lateinit var watchTtsSwitch: Switch
    private lateinit var watchAutoSwitch: Switch
    private lateinit var watchSystemDialogSwitch: Switch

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
            beginVoiceInput()
        } else {
            statusText.text = "Mikrofon freigeben!"
        }
    }

    private val systemSpeechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        setListeningVisual(false)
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
        tts = TextToSpeech(this, this)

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

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale.GERMAN)
            tts?.setSpeechRate(1.08f)
            ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED

            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post {
                        statusText.text = "Marvin spricht …"
                    }
                }

                override fun onDone(utteranceId: String?) {
                    if (utteranceId == "watch_reply") {
                        mainHandler.removeCallbacks(autoFollowUpRunnable)
                        mainHandler.postDelayed(autoFollowUpRunnable, 450)
                    }
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {}
            })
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
        val safeTopBottomPad = (screenWidth * 0.16f).toInt()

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

        // Zentraler Mikrofon-Button
        micBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#0284C7"))
            setStroke(dp(3), Color.parseColor("#38BDF8"))
        }

        micCircle = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(68), dp(68)).apply {
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
            background = micBg
            setOnClickListener {
                mainHandler.removeCallbacks(autoFollowUpRunnable)
                val wasSpeaking = tts?.isSpeaking == true
                tts?.stop()

                if (isListening) {
                    stopInlineListening()
                    statusText.text = "Pausiert"
                } else if (wasSpeaking) {
                    // 1-Tipp Barge-In: kurz warten bis Audio-Kanal frei ist, dann sofort zuhoeren
                    statusText.text = "Sprich jetzt …"
                    mainHandler.postDelayed({ checkMicAndStart() }, 180)
                } else {
                    checkMicAndStart()
                }
            }
        }

        val micIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_mic)
            layoutParams = FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER)
        }
        micCircle.addView(micIcon)
        col.addView(micCircle)

        // Haupttext (Live-Transkript & Marvins Antwort, scrollbar ueber Krone)
        mainText = TextView(this).apply {
            val prev = MarvinPrefs.getLastAnswer(this@WatchMainActivity)
            text = if (prev.isNotEmpty()) prev else "Tippe aufs Mikrofon"
            setTextColor(Color.WHITE)
            textSize = 14.5f
            gravity = Gravity.CENTER_HORIZONTAL
            setLineSpacing(0f, 1.2f)
            setPadding(0, dp(4), 0, dp(10))
            setOnClickListener {
                // Kurzer Tipp auf den Text stoppt das Vorlesen ruhig ohne Auto-Neustart
                mainHandler.removeCallbacks(autoFollowUpRunnable)
                tts?.stop()
                statusText.text = "Marvin bereit"
            }
        }
        col.addView(mainText)

        // Kleiner dezenter Settings-Toggle ganz unten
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

        // Kompaktes Watch-Optionsmenue
        settingsPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, dp(8))
        }

        watchTtsSwitch = Switch(this).apply {
            text = "Vorlesen"
            setTextColor(Color.WHITE)
            textSize = 12f
            setOnCheckedChangeListener { _, checked ->
                MarvinPrefs.setTtsEnabled(this@WatchMainActivity, checked)
                if (!checked) tts?.stop()
            }
        }
        settingsPanel.addView(watchTtsSwitch)

        watchAutoSwitch = Switch(this).apply {
            text = "Dialog-Mikro"
            setTextColor(Color.WHITE)
            textSize = 12f
            setOnCheckedChangeListener { _, checked ->
                MarvinPrefs.setAutoListen(this@WatchMainActivity, checked)
            }
        }
        settingsPanel.addView(watchAutoSwitch)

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
        watchSystemDialogSwitch.isChecked = MarvinPrefs.useSystemVoiceDialog(this)
        watchUrlInput.setText(MarvinPrefs.getWebhookUrl(this))
    }

    private fun checkMicAndStart() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            beginVoiceInput()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun beginVoiceInput() {
        mainHandler.removeCallbacks(autoFollowUpRunnable)
        tts?.stop()
        hapticTick(25)

        if (MarvinPrefs.useSystemVoiceDialog(this) || !SpeechRecognizer.isRecognitionAvailable(this)) {
            openWearSpeechOverlay()
            return
        }

        try {
            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        setListeningVisual(true)
                        statusText.text = "Sprich jetzt …"
                    }

                    override fun onBeginningOfSpeech() {
                        mainText.text = "…"
                    }

                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}

                    override fun onEndOfSpeech() {
                        setListeningVisual(false)
                        statusText.text = "Sende an Marvin …"
                    }

                    override fun onError(error: Int) {
                        setListeningVisual(false)
                        when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                                statusText.text = "Marvin bereit"
                            }
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                                mainHandler.postDelayed({
                                    if (isActivityResumed && !isListening) beginVoiceInput()
                                }, 250)
                            }
                            SpeechRecognizer.ERROR_CLIENT,
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                                openWearSpeechOverlay()
                            }
                            else -> {
                                statusText.text = "Erneut tippen"
                            }
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        setListeningVisual(false)
                        val spoken = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                        if (!spoken.isNullOrEmpty()) {
                            sendToMarvin(spoken)
                        } else {
                            statusText.text = "Marvin bereit"
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                        if (!partial.isNullOrEmpty()) {
                            mainText.text = partial
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "de-DE")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            setListeningVisual(true)
            speechRecognizer?.startListening(intent)
        } catch (_: Exception) {
            openWearSpeechOverlay()
        }
    }

    private fun openWearSpeechOverlay() {
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "de-DE")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Marvin …")
            }
            setListeningVisual(true)
            systemSpeechLauncher.launch(intent)
        } catch (_: Exception) {
            setListeningVisual(false)
            statusText.text = "Sprachdienst fehlt"
        }
    }

    private fun stopInlineListening() {
        mainHandler.removeCallbacks(autoFollowUpRunnable)
        try {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
        } catch (_: Exception) {}
        setListeningVisual(false)
    }

    private fun setListeningVisual(listening: Boolean) {
        isListening = listening
        if (listening) {
            micBg.setColor(Color.parseColor("#16A34A"))
            micBg.setStroke(dp(3), Color.parseColor("#4ADE80"))
            pulseAnimator?.cancel()
            pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
                micCircle,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.14f, 1f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.14f, 1f)
            ).apply {
                duration = 900
                repeatCount = ObjectAnimator.INFINITE
                start()
            }
        } else {
            pulseAnimator?.cancel()
            micCircle.scaleX = 1f
            micCircle.scaleY = 1f
            micBg.setColor(Color.parseColor("#0284C7"))
            micBg.setStroke(dp(3), Color.parseColor("#38BDF8"))
        }
    }

    private fun sendToMarvin(spokenText: String) {
        mainHandler.removeCallbacks(autoFollowUpRunnable)
        hapticTick(20)
        statusText.text = "Marvin denkt …"
        mainText.text = "„$spokenText“"
        rootScroll.smoothScrollTo(0, 0)

        activeJob?.cancel()
        activeJob = uiScope.launch {
            val result = WebhookClient.sendAnfrage(
                context = this@WatchMainActivity,
                spokenText = spokenText,
                sourceDevice = "pixel_watch"
            )
            result.onSuccess { res ->
                hapticTick(45)
                statusText.text = String.format(Locale.GERMAN, "Marvin (%.1f s)", res.durationMs / 1000.0)
                mainText.text = res.displayText
                rootScroll.requestFocus()

                if (MarvinPrefs.isTtsEnabled(this@WatchMainActivity) && ttsReady && res.speechText.isNotBlank()) {
                    tts?.speak(res.speechText, TextToSpeech.QUEUE_FLUSH, null, "watch_reply")
                } else if (MarvinPrefs.isAutoListen(this@WatchMainActivity) && isActivityResumed) {
                    mainHandler.postDelayed(autoFollowUpRunnable, 500)
                }
            }.onFailure { err ->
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
        speechRecognizer?.destroy()
        tts?.stop()
        tts?.shutdown()
        uiScope.cancel()
        super.onDestroy()
    }
}
