package de.schaefer.marvindirect

import android.Manifest
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.app.Activity
import android.content.Context
import android.content.Intent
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
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import de.schaefer.marvindirect.shared.MarvinPrefs
import de.schaefer.marvindirect.shared.WebhookClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import java.util.Locale

class PhoneMainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    companion object {
        const val EXTRA_FORCE_LISTEN = "extra_force_listen"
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
            ensurePermissionAndListen()
        }
    }

    private lateinit var statusLabel: TextView
    private lateinit var transcriptLabel: TextView
    private lateinit var answerLabel: TextView
    private lateinit var latencyBadge: TextView
    private lateinit var micOuterRing: FrameLayout
    private lateinit var micButtonBg: GradientDrawable
    private lateinit var settingsContainer: LinearLayout
    private lateinit var urlInput: EditText
    private lateinit var headerNameInput: EditText
    private lateinit var headerValInput: EditText
    private lateinit var ttsSwitch: Switch
    private lateinit var autoListenSwitch: Switch
    private lateinit var quickTextInput: EditText
    private lateinit var syncStatusText: TextView

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startVoiceCapture()
        } else {
            statusLabel.text = "Mikrofon-Berechtigung fehlt"
        }
    }

    private val fallbackSpeechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        setListeningUi(false)
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
            if (!spoken.isNullOrEmpty()) {
                dispatchToMarvin(spoken)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this, this)
        buildLayout()
        loadSavedState()

        val forceListen = intent?.getBooleanExtra(EXTRA_FORCE_LISTEN, false) == true
        if (MarvinPrefs.isWebhookConfigured(this) && (forceListen || MarvinPrefs.isAutoListen(this))) {
            window.decorView.postDelayed({ ensurePermissionAndListen() }, 220)
        } else if (!MarvinPrefs.isWebhookConfigured(this)) {
            settingsContainer.visibility = View.VISIBLE
            statusLabel.text = "Webhook unten eintragen & mit Watch synchronisieren"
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
            stopVoiceCapture()
        }
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_FORCE_LISTEN, false)) {
            ensurePermissionAndListen()
        }
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val res = tts?.setLanguage(Locale.GERMAN)
            tts?.setSpeechRate(1.06f)
            ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED

            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    mainHandler.post {
                        statusLabel.text = "Marvin spricht … (Tippen zum Unterbrechen)"
                    }
                }

                override fun onDone(utteranceId: String?) {
                    if (utteranceId == "marvin_reply") {
                        mainHandler.removeCallbacks(autoFollowUpRunnable)
                        mainHandler.postDelayed(autoFollowUpRunnable, 400)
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

    private fun roundedBg(colorHex: String, radiusDp: Int, strokeHex: String? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.parseColor(colorHex))
            if (strokeHex != null) {
                setStroke(dp(1), Color.parseColor(strokeHex))
            }
        }
    }

    private fun buildLayout() {
        val rootScroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#090D16"))
            isFillViewport = true
        }

        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(28))
        }

        // Top Bar
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleText = TextView(this).apply {
            text = "Marvin Direct"
            setTextColor(Color.WHITE)
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
        }

        statusLabel = TextView(this).apply {
            text = "Bereit für Spracheingabe"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 13.5f
        }

        titleCol.addView(titleText)
        titleCol.addView(statusLabel)

        val gearBtn = TextView(this).apply {
            text = "⚙ Setup / Watch"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#111827", 14, "#1E293B")
            setPadding(dp(14), dp(9), dp(14), dp(9))
            setOnClickListener {
                settingsContainer.visibility =
                    if (settingsContainer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }

        headerRow.addView(titleCol)
        headerRow.addView(gearBtn)
        mainCol.addView(headerRow)

        // Central Microphone Button
        val micWrapper = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(170)
            ).apply {
                topMargin = dp(18)
                bottomMargin = dp(12)
            }
        }

        micButtonBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#0284C7"))
            setStroke(dp(3), Color.parseColor("#38BDF8"))
        }

        micOuterRing = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(122), dp(122), Gravity.CENTER)
            background = micButtonBg
            elevation = dp(8).toFloat()
            setOnClickListener {
                mainHandler.removeCallbacks(autoFollowUpRunnable)
                val wasSpeaking = tts?.isSpeaking == true
                tts?.stop()

                if (isListening) {
                    stopVoiceCapture()
                    statusLabel.text = "Pausiert (Tippen zum Sprechen)"
                } else if (wasSpeaking) {
                    // 1-Tipp Barge-In: kurz warten bis Audio-Fokus frei ist, dann sofort zuhören
                    statusLabel.text = "Ich höre zu …"
                    mainHandler.postDelayed({ ensurePermissionAndListen() }, 180)
                } else {
                    ensurePermissionAndListen()
                }
            }
        }

        val micIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_mic)
            layoutParams = FrameLayout.LayoutParams(dp(54), dp(54), Gravity.CENTER)
        }

        micOuterRing.addView(micIcon)
        micWrapper.addView(micOuterRing)
        mainCol.addView(micWrapper)

        // Spoken Transcript Card
        val transcriptCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#111827", 16, "#1E293B")
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(14) }
        }

        val transcriptHeader = TextView(this).apply {
            text = "DEINE ANFRAGE"
            setTextColor(Color.parseColor("#64748B"))
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
        }

        transcriptLabel = TextView(this).apply {
            text = "Tippe auf das Mikrofon und sprich los …"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 15.5f
            setPadding(0, dp(6), 0, 0)
        }

        transcriptCard.addView(transcriptHeader)
        transcriptCard.addView(transcriptLabel)
        mainCol.addView(transcriptCard)

        // Marvin Response Card
        val answerCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#0F172A", 16, "#1E3A5F")
            setPadding(dp(16), dp(14), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }

        val answerHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val answerTitle = TextView(this).apply {
            text = "MARVIN"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        latencyBadge = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
        }

        answerHeaderRow.addView(answerTitle)
        answerHeaderRow.addView(latencyBadge)

        answerLabel = TextView(this).apply {
            text = "Noch keine Antwort abgerufen."
            setTextColor(Color.WHITE)
            textSize = 16.5f
            setLineSpacing(0f, 1.25f)
            setPadding(0, dp(8), 0, 0)
            setTextIsSelectable(true)
        }

        answerCard.addView(answerHeaderRow)
        answerCard.addView(answerLabel)
        mainCol.addView(answerCard)

        // Quick Text Row (silent mode)
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }

        quickTextInput = EditText(this).apply {
            hint = "Oder Befehl kurz eintippen …"
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 14.5f
            background = roundedBg("#111827", 14, "#1E293B")
            setPadding(dp(14), dp(11), dp(14), dp(11))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }

        val sendBtn = Button(this).apply {
            text = "Senden"
            isAllCaps = false
            setTextColor(Color.parseColor("#090D16"))
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#38BDF8", 14)
            setOnClickListener {
                val txt = quickTextInput.text?.toString()?.trim() ?: ""
                if (txt.isNotEmpty()) {
                    quickTextInput.setText("")
                    dispatchToMarvin(txt)
                }
            }
        }

        quickRow.addView(quickTextInput)
        quickRow.addView(sendBtn)
        mainCol.addView(quickRow)

        // Settings & Pixel Watch Sync Panel
        settingsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = roundedBg("#111827", 18, "#334155")
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val settingsTitle = TextView(this).apply {
            text = "n8n Webhook & Pixel Watch Sync"
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        }
        settingsContainer.addView(settingsTitle)

        val urlCaption = TextView(this).apply {
            text = "n8n Webhook-URL (POST mit Feld 'anfrage'):"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12.5f
            setPadding(0, dp(12), 0, dp(4))
        }
        settingsContainer.addView(urlCaption)

        urlInput = EditText(this).apply {
            hint = "https://42.app.n8n.cloud/webhook/..."
            setHintTextColor(Color.parseColor("#475569"))
            setTextColor(Color.WHITE)
            textSize = 13.5f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = roundedBg("#090D16", 12, "#1E293B")
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        settingsContainer.addView(urlInput)

        val authCaption = TextView(this).apply {
            text = "Optionaler Auth-Header (leer lassen, wenn Webhook offen ist):"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12f
            setPadding(0, dp(10), 0, dp(4))
        }
        settingsContainer.addView(authCaption)

        val authRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        headerNameInput = EditText(this).apply {
            hint = "Header (z.B. X-Api-Key)"
            setHintTextColor(Color.parseColor("#475569"))
            setTextColor(Color.WHITE)
            textSize = 12.5f
            background = roundedBg("#090D16", 10, "#1E293B")
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(6)
            }
        }

        headerValInput = EditText(this).apply {
            hint = "Token / Passwort"
            setHintTextColor(Color.parseColor("#475569"))
            setTextColor(Color.WHITE)
            textSize = 12.5f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            background = roundedBg("#090D16", 10, "#1E293B")
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        authRow.addView(headerNameInput)
        authRow.addView(headerValInput)
        settingsContainer.addView(authRow)

        ttsSwitch = Switch(this).apply {
            text = "Marvins Antwort laut vorlesen (TTS)"
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, dp(14), 0, dp(6))
        }
        settingsContainer.addView(ttsSwitch)

        autoListenSwitch = Switch(this).apply {
            text = "Dialog-Modus: Sofort & nach Antwort weiterhören"
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, dp(6), 0, dp(14))
        }
        settingsContainer.addView(autoListenSwitch)

        val saveSyncBtn = Button(this).apply {
            text = "Speichern & an Pixel Watch senden"
            isAllCaps = false
            setTextColor(Color.parseColor("#090D16"))
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#22C55E", 14)
            setOnClickListener { saveAndSyncToWatch() }
        }
        settingsContainer.addView(saveSyncBtn)

        syncStatusText = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12.5f
            setPadding(0, dp(10), 0, 0)
        }
        settingsContainer.addView(syncStatusText)

        mainCol.addView(settingsContainer)
        rootScroll.addView(mainCol)
        setContentView(rootScroll)
    }

    private fun loadSavedState() {
        urlInput.setText(MarvinPrefs.getWebhookUrl(this))
        headerNameInput.setText(MarvinPrefs.getAuthHeaderName(this))
        headerValInput.setText(MarvinPrefs.getAuthHeaderValue(this))
        ttsSwitch.isChecked = MarvinPrefs.isTtsEnabled(this)
        autoListenSwitch.isChecked = MarvinPrefs.isAutoListen(this)

        val lastQ = MarvinPrefs.getLastQuestion(this)
        val lastA = MarvinPrefs.getLastAnswer(this)
        if (lastQ.isNotEmpty()) transcriptLabel.text = lastQ
        if (lastA.isNotEmpty()) answerLabel.text = lastA
    }

    private fun saveAndSyncToWatch() {
        val url = urlInput.text?.toString()?.trim() ?: ""
        val hName = headerNameInput.text?.toString()?.trim() ?: ""
        val hVal = headerValInput.text?.toString()?.trim() ?: ""
        val ttsOn = ttsSwitch.isChecked
        val autoOn = autoListenSwitch.isChecked

        MarvinPrefs.setWebhookUrl(this, url)
        MarvinPrefs.setAuthHeader(this, hName, hVal)
        MarvinPrefs.setTtsEnabled(this, ttsOn)
        MarvinPrefs.setAutoListen(this, autoOn)

        syncStatusText.text = "Synchronisiere mit Pixel Watch …"

        uiScope.launch {
            try {
                val putReq = PutDataMapRequest.create(MarvinPrefs.DATA_LAYER_PATH).apply {
                    dataMap.putString("webhook_url", url)
                    dataMap.putString("auth_header_name", hName)
                    dataMap.putString("auth_header_value", hVal)
                    dataMap.putBoolean("tts_enabled", ttsOn)
                    dataMap.putBoolean("auto_listen", autoOn)
                    dataMap.putLong("updated_at", System.currentTimeMillis())
                }.asPutDataRequest().setUrgent()

                Wearable.getDataClient(this@PhoneMainActivity).putDataItem(putReq).await()

                val payloadJson = JSONObject().apply {
                    put("webhook_url", url)
                    put("auth_header_name", hName)
                    put("auth_header_value", hVal)
                    put("tts_enabled", ttsOn)
                    put("auto_listen", autoOn)
                }.toString().toByteArray(Charsets.UTF_8)

                val nodes = Wearable.getNodeClient(this@PhoneMainActivity).connectedNodes.await()
                for (node in nodes) {
                    Wearable.getMessageClient(this@PhoneMainActivity)
                        .sendMessage(node.id, MarvinPrefs.MSG_SYNC_PATH, payloadJson)
                        .await()
                }

                syncStatusText.text = if (nodes.isNotEmpty()) {
                    "✓ Gespeichert & sofort an ${nodes.joinToString { it.displayName }} übertragen!"
                } else {
                    "✓ Gespeichert (wird automatisch auf die Watch übertragen, sobald sie verbunden ist)."
                }
                statusLabel.text = "Bereit für Spracheingabe"
                Toast.makeText(this@PhoneMainActivity, "Konfiguration gespeichert", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                syncStatusText.text = "Lokal gespeichert (Watch-Sync Info: ${e.localizedMessage ?: "Play Services prüfen"})"
            }
        }
    }

    private fun ensurePermissionAndListen() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startVoiceCapture()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun startVoiceCapture() {
        mainHandler.removeCallbacks(autoFollowUpRunnable)
        tts?.stop()
        vibrateShort(25)

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            launchFallbackVoiceIntent()
            return
        }

        try {
            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        setListeningUi(true)
                        statusLabel.text = "Ich höre zu …"
                    }

                    override fun onBeginningOfSpeech() {
                        transcriptLabel.text = "…"
                    }

                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}

                    override fun onEndOfSpeech() {
                        setListeningUi(false)
                        statusLabel.text = "Verarbeite …"
                    }

                    override fun onError(error: Int) {
                        setListeningUi(false)
                        when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                                statusLabel.text = "Bereit (Tippen zum Sprechen)"
                            }
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> {
                                // Kurz warten und einmal automatisch neu versuchen
                                mainHandler.postDelayed({
                                    if (isActivityResumed && !isListening) startVoiceCapture()
                                }, 250)
                            }
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                                launchFallbackVoiceIntent()
                            }
                            else -> {
                                statusLabel.text = "Bereit (Tippen für Neustart)"
                            }
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        setListeningUi(false)
                        val text = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                        if (!text.isNullOrEmpty()) {
                            dispatchToMarvin(text)
                        } else {
                            statusLabel.text = "Bereit"
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val part = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                        if (!part.isNullOrEmpty()) {
                            transcriptLabel.text = part
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val recIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "de-DE")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            setListeningUi(true)
            speechRecognizer?.startListening(recIntent)
        } catch (_: Exception) {
            launchFallbackVoiceIntent()
        }
    }

    private fun launchFallbackVoiceIntent() {
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "de-DE")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Sprich mit Marvin …")
            }
            fallbackSpeechLauncher.launch(intent)
        } catch (e: Exception) {
            statusLabel.text = "Spracherkennung auf diesem Gerät nicht verfügbar"
        }
    }

    private fun stopVoiceCapture() {
        mainHandler.removeCallbacks(autoFollowUpRunnable)
        try {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
        } catch (_: Exception) {}
        setListeningUi(false)
    }

    private fun setListeningUi(active: Boolean) {
        isListening = active
        if (active) {
            micButtonBg.setColor(Color.parseColor("#16A34A"))
            micButtonBg.setStroke(dp(4), Color.parseColor("#4ADE80"))
            pulseAnimator?.cancel()
            pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
                micOuterRing,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.12f, 1f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.12f, 1f)
            ).apply {
                duration = 950
                repeatCount = ObjectAnimator.INFINITE
                start()
            }
        } else {
            pulseAnimator?.cancel()
            micOuterRing.scaleX = 1f
            micOuterRing.scaleY = 1f
            micButtonBg.setColor(Color.parseColor("#0284C7"))
            micButtonBg.setStroke(dp(3), Color.parseColor("#38BDF8"))
        }
    }

    private fun dispatchToMarvin(spokenText: String) {
        mainHandler.removeCallbacks(autoFollowUpRunnable)
        transcriptLabel.text = spokenText
        statusLabel.text = "Marvin arbeitet …"
        answerLabel.text = "…"
        latencyBadge.text = ""

        activeJob?.cancel()
        activeJob = uiScope.launch {
            val result = WebhookClient.sendAnfrage(
                context = this@PhoneMainActivity,
                spokenText = spokenText,
                sourceDevice = "pixel_phone"
            )
            result.onSuccess { res ->
                vibrateShort(35)
                statusLabel.text = "Antwort erhalten"
                answerLabel.text = res.displayText
                latencyBadge.text = String.format(Locale.GERMAN, "%.1f s", res.durationMs / 1000.0)

                if (MarvinPrefs.isTtsEnabled(this@PhoneMainActivity) && ttsReady && res.speechText.isNotBlank()) {
                    tts?.speak(res.speechText, TextToSpeech.QUEUE_FLUSH, null, "marvin_reply")
                } else if (MarvinPrefs.isAutoListen(this@PhoneMainActivity) && isActivityResumed) {
                    mainHandler.postDelayed(autoFollowUpRunnable, 500)
                }
            }.onFailure { err ->
                statusLabel.text = "Verbindungsfehler"
                answerLabel.text = err.localizedMessage ?: "Unbekannter Fehler beim Aufruf von n8n."
            }
        }
    }

    private fun vibrateShort(ms: Long) {
        try {
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Exception) {}
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        pulseAnimator?.cancel()
        speechRecognizer?.destroy()
        tts?.stop()
        tts?.shutdown()
        uiScope.cancel()
        super.onDestroy()
    }
}
