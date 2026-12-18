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
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import de.schaefer.marvindirect.shared.AiVoicePlayer
import de.schaefer.marvindirect.shared.CarAudioRouter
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
import kotlin.math.roundToInt

class PhoneMainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_FORCE_LISTEN = "extra_force_listen"
    }

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var activeJob: Job? = null

    private var speechRecognizer: SpeechRecognizer? = null
    private lateinit var voicePlayer: AiVoicePlayer
    private lateinit var carAudioRouter: CarAudioRouter

    private var isListening = false
    private var isThinking = false
    private var isSpeaking = false
    private var lastPartialTranscript = ""
    private var pulseAnimator: ObjectAnimator? = null

    private lateinit var statusLabel: TextView
    private lateinit var carRouteChip: TextView
    private lateinit var transcriptLabel: TextView
    private lateinit var answerLabel: TextView
    private lateinit var latencyBadge: TextView
    private lateinit var voiceBadge: TextView
    private lateinit var heroRing: FrameLayout
    private lateinit var heroGlowBg: GradientDrawable
    private lateinit var logoView: ImageView
    private lateinit var settingsContainer: LinearLayout
    private lateinit var urlInput: EditText
    private lateinit var headerNameInput: EditText
    private lateinit var headerValInput: EditText
    private lateinit var ttsSwitch: Switch
    private lateinit var autoListenSwitch: Switch
    private lateinit var speedLabel: TextView
    private lateinit var speedSeekBar: SeekBar
    private lateinit var quickTextInput: EditText
    private lateinit var syncStatusText: TextView

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micGranted) {
            startVoiceCapture()
        } else {
            statusLabel.text = "Mikrofon-Berechtigung fehlt"
        }
    }

    private val fallbackSpeechLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        setHeroVisualState(listening = false, thinking = false, speaking = false)
        if (result.resultCode == Activity.RESULT_OK) {
            val spoken = result.data
                ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
                ?.firstOrNull()
                ?.trim()
            if (!spoken.isNullOrEmpty()) {
                dispatchToMarvin(spoken)
            } else {
                carAudioRouter.releaseSession()
            }
        } else {
            carAudioRouter.releaseSession()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        carAudioRouter = CarAudioRouter(this)
        voicePlayer = AiVoicePlayer(this) { speakingNow ->
            isSpeaking = speakingNow
            setHeroVisualState(listening = isListening, thinking = isThinking, speaking = speakingNow)
            if (speakingNow) {
                statusLabel.text = "Marvin spricht … (Tippen zum Unterbrechen)"
            } else if (!isListening && !isThinking) {
                statusLabel.text = "Bereit für Spracheingabe"
            }
        }

        buildLayout()
        loadSavedState()
        updateCarRouteChip()

        val forceListen = intent?.getBooleanExtra(EXTRA_FORCE_LISTEN, false) == true
        if (MarvinPrefs.isWebhookConfigured(this) && (forceListen || MarvinPrefs.isAutoListen(this))) {
            window.decorView.postDelayed({ ensurePermissionAndListen() }, 200)
        } else if (!MarvinPrefs.isWebhookConfigured(this)) {
            settingsContainer.visibility = View.VISIBLE
            statusLabel.text = "Webhook unten eintragen & mit Watch synchronisieren"
        }
    }

    override fun onResume() {
        super.onResume()
        updateCarRouteChip()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_FORCE_LISTEN, false)) {
            ensurePermissionAndListen()
        }
    }

    private fun setKeepScreenAwake(awake: Boolean) {
        if (awake) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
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
            setBackgroundColor(Color.parseColor("#070B14"))
            isFillViewport = true
        }

        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(28))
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
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
        }

        statusLabel = TextView(this).apply {
            text = "Bereit für Spracheingabe"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 13f
        }

        titleCol.addView(titleText)
        titleCol.addView(statusLabel)

        val gearBtn = TextView(this).apply {
            text = "⚙ Setup"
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

        // Car / Audio Route Toggle Pill (Mercedes Bluetooth Handsfree vs Phone Speaker)
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }

        carRouteChip = TextView(this).apply {
            text = "🚗 Auto-HFP bereit"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#0F172A", 12, "#1E3A5F")
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                val next = if (MarvinPrefs.getCarAudioMode(this@PhoneMainActivity) == MarvinPrefs.CAR_MODE_AUTO_HFP) {
                    MarvinPrefs.CAR_MODE_FORCE_SPEAKER
                } else {
                    MarvinPrefs.CAR_MODE_AUTO_HFP
                }
                MarvinPrefs.setCarAudioMode(this@PhoneMainActivity, next)
                updateCarRouteChip()
                val msg = if (next == MarvinPrefs.CAR_MODE_AUTO_HFP) {
                    "Auto-Freisprechen (HFP/SCO) aktiv – nutzt im Mercedes Autolautsprecher & Dachmikrofon."
                } else {
                    "Handy-Lautsprecher erzwungen – umgeht Auto-Bluetooth."
                }
                Toast.makeText(this@PhoneMainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }
        chipRow.addView(carRouteChip)
        mainCol.addView(chipRow)

        // Central Marvin "8" Hero Core Button
        val heroWrapper = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(196)
            ).apply {
                topMargin = dp(12)
                bottomMargin = dp(10)
            }
        }

        heroGlowBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#0D1829"))
            setStroke(dp(3), Color.parseColor("#1E3A5F"))
        }

        heroRing = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(168), dp(168), Gravity.CENTER)
            background = heroGlowBg
            elevation = dp(10).toFloat()
            setOnClickListener {
                onHeroCoreTapped()
            }
        }

        logoView = ImageView(this).apply {
            setImageResource(R.drawable.marvin_logo)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(dp(136), dp(136), Gravity.CENTER)
        }

        heroRing.addView(logoView)
        heroWrapper.addView(heroRing)
        mainCol.addView(heroWrapper)

        // Spoken Transcript Card
        val transcriptCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#111827", 16, "#1E293B")
            setPadding(dp(16), dp(13), dp(16), dp(13))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val transcriptHeader = TextView(this).apply {
            text = "DEINE ANFRAGE"
            setTextColor(Color.parseColor("#64748B"))
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
        }

        transcriptLabel = TextView(this).apply {
            text = "Tippe auf das Marvin-Logo und sprich los …"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 15.5f
            setPadding(0, dp(5), 0, 0)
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

        voiceBadge = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11f
            setPadding(0, 0, dp(8), 0)
        }

        latencyBadge = TextView(this).apply {
            text = ""
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11.5f
        }

        answerHeaderRow.addView(answerTitle)
        answerHeaderRow.addView(voiceBadge)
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

        // Quick Text Row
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
            setTextColor(Color.parseColor("#070B14"))
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#38BDF8", 14)
            setOnClickListener {
                val txt = quickTextInput.text?.toString()?.trim() ?: ""
                if (txt.isNotEmpty()) {
                    quickTextInput.setText("")
                    voicePlayer.stop()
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
            text = "Stimme, Auto & Pixel Watch Sync"
            setTextColor(Color.WHITE)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        }
        settingsContainer.addView(settingsTitle)

        val urlCaption = TextView(this).apply {
            text = "n8n Webhook-URL:"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12.5f
            setPadding(0, dp(12), 0, dp(4))
        }
        settingsContainer.addView(urlCaption)

        urlInput = EditText(this).apply {
            hint = "https://marvin742.app.n8n.cloud/webhook/..."
            setHintTextColor(Color.parseColor("#475569"))
            setTextColor(Color.WHITE)
            textSize = 13.5f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = roundedBg("#070B14", 12, "#1E293B")
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        settingsContainer.addView(urlInput)

        val authCaption = TextView(this).apply {
            text = "Optionaler Auth-Header:"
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
            background = roundedBg("#070B14", 10, "#1E293B")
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
            background = roundedBg("#070B14", 10, "#1E293B")
            setPadding(dp(10), dp(9), dp(10), dp(9))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        authRow.addView(headerNameInput)
        authRow.addView(headerValInput)
        settingsContainer.addView(authRow)

        // Voice Speed Slider (0.95x .. 1.50x, default 1.22x)
        speedLabel = TextView(this).apply {
            text = "Sprechtempo (Orus KI-Stimme): 1,22x"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            setPadding(0, dp(14), 0, dp(4))
        }
        settingsContainer.addView(speedLabel)

        speedSeekBar = SeekBar(this).apply {
            max = 55 // maps 0..55 -> 0.95x .. 1.50x (step 0.01)
            progress = 27 // 0.95 + 0.27 = 1.22x
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val spd = 0.95f + (progress / 100f)
                    speedLabel.text = String.format(Locale.GERMAN, "Sprechtempo (Orus KI-Stimme): %.2fx", spd)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        settingsContainer.addView(speedSeekBar)

        ttsSwitch = Switch(this).apply {
            text = "Marvins Antwort laut vorlesen (KI-Stimme)"
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, dp(12), 0, dp(6))
        }
        settingsContainer.addView(ttsSwitch)

        autoListenSwitch = Switch(this).apply {
            text = "Sofort zuhören beim Öffnen (Phone & Watch)"
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, dp(6), 0, dp(14))
        }
        settingsContainer.addView(autoListenSwitch)

        val saveSyncBtn = Button(this).apply {
            text = "Speichern & an Pixel Watch senden"
            isAllCaps = false
            setTextColor(Color.parseColor("#070B14"))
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

    private fun onHeroCoreTapped() {
        // Barge-In: Wenn Marvin gerade spricht, sofort stoppen und direkt Mikrofon scharf schalten!
        if (voicePlayer.isSpeaking()) {
            voicePlayer.stop()
            vibrateShort(25)
            ensurePermissionAndListen()
            return
        }
        if (isListening) {
            stopVoiceCapture()
        } else {
            ensurePermissionAndListen()
        }
    }

    private fun updateCarRouteChip() {
        val btHandsfree = carAudioRouter.hasBluetoothHandsfreeConnected()
        val mode = MarvinPrefs.getCarAudioMode(this)
        if (mode == MarvinPrefs.CAR_MODE_FORCE_SPEAKER) {
            carRouteChip.text = "📱 Ton: Handy-Lautsprecher (Auto-BT umgangen)"
            carRouteChip.setTextColor(Color.parseColor("#FBBF24"))
        } else if (btHandsfree) {
            carRouteChip.text = "🚗 Auto-Freisprechen (HFP) verbunden"
            carRouteChip.setTextColor(Color.parseColor("#4ADE80"))
        } else {
            carRouteChip.text = "🚗 Auto-HFP Automatik aktiv"
            carRouteChip.setTextColor(Color.parseColor("#94A3B8"))
        }
    }

    private fun loadSavedState() {
        urlInput.setText(MarvinPrefs.getWebhookUrl(this))
        headerNameInput.setText(MarvinPrefs.getAuthHeaderName(this))
        headerValInput.setText(MarvinPrefs.getAuthHeaderValue(this))
        ttsSwitch.isChecked = MarvinPrefs.isTtsEnabled(this)
        autoListenSwitch.isChecked = MarvinPrefs.isAutoListen(this)

        val speed = MarvinPrefs.getVoiceSpeed(this)
        val prog = ((speed - 0.95f) * 100f).roundToInt().coerceIn(0, 55)
        speedSeekBar.progress = prog
        speedLabel.text = String.format(Locale.GERMAN, "Sprechtempo (Orus KI-Stimme): %.2fx", speed)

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
        val speed = (0.95f + (speedSeekBar.progress / 100f)).coerceIn(0.95f, 1.50f)

        MarvinPrefs.setWebhookUrl(this, url)
        MarvinPrefs.setAuthHeader(this, hName, hVal)
        MarvinPrefs.setTtsEnabled(this, ttsOn)
        MarvinPrefs.setAutoListen(this, autoOn)
        MarvinPrefs.setVoiceSpeed(this, speed)

        syncStatusText.text = "Synchronisiere mit Pixel Watch …"

        uiScope.launch {
            try {
                val putReq = PutDataMapRequest.create(MarvinPrefs.DATA_LAYER_PATH).apply {
                    dataMap.putString("webhook_url", url)
                    dataMap.putString("auth_header_name", hName)
                    dataMap.putString("auth_header_value", hVal)
                    dataMap.putBoolean("tts_enabled", ttsOn)
                    dataMap.putBoolean("auto_listen", autoOn)
                    dataMap.putFloat("voice_speed", speed)
                    dataMap.putLong("updated_at", System.currentTimeMillis())
                }.asPutDataRequest().setUrgent()

                Wearable.getDataClient(this@PhoneMainActivity).putDataItem(putReq).await()

                val payloadJson = JSONObject().apply {
                    put("webhook_url", url)
                    put("auth_header_name", hName)
                    put("auth_header_value", hVal)
                    put("tts_enabled", ttsOn)
                    put("auto_listen", autoOn)
                    put("voice_speed", speed.toDouble())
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
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }

        if (needed.isEmpty()) {
            startVoiceCapture()
        } else {
            permissionsLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startVoiceCapture() {
        voicePlayer.stop()
        vibrateShort(25)
        setKeepScreenAwake(true)
        lastPartialTranscript = ""

        val usingHandsfree = carAudioRouter.activateSession(MarvinPrefs.getCarAudioMode(this))
        updateCarRouteChip()

        // Falls ein Auto-SCO-Kanal frisch aufgebaut wird, 220ms Vorlauf geben, damit das Dachmikrofon bereit ist
        val scoDelay = if (usingHandsfree && MarvinPrefs.getCarAudioMode(this) == MarvinPrefs.CAR_MODE_AUTO_HFP) 220L else 0L
        mainHandler.postDelayed({
            beginSpeechRecognizerInternal()
        }, scoDelay)
    }

    private fun beginSpeechRecognizerInternal() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            launchFallbackVoiceIntent()
            return
        }

        try {
            speechRecognizer?.destroy()
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        setHeroVisualState(listening = true, thinking = false, speaking = false)
                        statusLabel.text = "Ich höre zu …"
                    }

                    override fun onBeginningOfSpeech() {
                        transcriptLabel.text = "…"
                    }

                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}

                    override fun onEndOfSpeech() {
                        setHeroVisualState(listening = false, thinking = true, speaking = false)
                        statusLabel.text = "Verarbeite …"
                    }

                    override fun onError(error: Int) {
                        setHeroVisualState(listening = false, thinking = false, speaking = false)
                        // Falls schon ein sauberes Partial-Transkript erkannt wurde und Android nur beim Abschluss zickt: direkt absenden!
                        if (lastPartialTranscript.length > 3 &&
                            (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                        ) {
                            val recovered = lastPartialTranscript
                            lastPartialTranscript = ""
                            dispatchToMarvin(recovered)
                            return
                        }

                        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                            error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                            error == SpeechRecognizer.ERROR_CLIENT
                        ) {
                            launchFallbackVoiceIntent()
                        } else {
                            carAudioRouter.releaseSession()
                            setKeepScreenAwake(false)
                            statusLabel.text = "Keine Sprache erkannt (Tippen für Neustart)"
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        setHeroVisualState(listening = false, thinking = false, speaking = false)
                        val text = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                            .orEmpty()
                            .ifEmpty { lastPartialTranscript.trim() }

                        lastPartialTranscript = ""
                        if (text.isNotEmpty()) {
                            dispatchToMarvin(text)
                        } else {
                            carAudioRouter.releaseSession()
                            setKeepScreenAwake(false)
                            statusLabel.text = "Bereit"
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val part = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()
                            ?.trim()
                        if (!part.isNullOrEmpty()) {
                            lastPartialTranscript = part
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
                // Schnelleres Reagieren nach Sprechpause (~950ms statt Standard ~1.8s)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 950L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
            }
            setHeroVisualState(listening = true, thinking = false, speaking = false)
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
        } catch (_: Exception) {
            carAudioRouter.releaseSession()
            setKeepScreenAwake(false)
            statusLabel.text = "Spracherkennung auf diesem Gerät nicht verfügbar"
        }
    }

    private fun stopVoiceCapture() {
        try {
            speechRecognizer?.stopListening()
        } catch (_: Exception) {}
        setHeroVisualState(listening = false, thinking = false, speaking = false)
    }

    private fun setHeroVisualState(listening: Boolean, thinking: Boolean, speaking: Boolean) {
        isListening = listening
        isThinking = thinking
        pulseAnimator?.cancel()

        when {
            listening -> {
                heroGlowBg.setColor(Color.parseColor("#0A2E24"))
                heroGlowBg.setStroke(dp(4), Color.parseColor("#22D3EE"))
                pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
                    heroRing,
                    PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.09f, 1f),
                    PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.09f, 1f)
                ).apply {
                    duration = 820
                    repeatCount = ObjectAnimator.INFINITE
                    start()
                }
            }
            thinking -> {
                heroGlowBg.setColor(Color.parseColor("#172554"))
                heroGlowBg.setStroke(dp(3), Color.parseColor("#38BDF8"))
                pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
                    heroRing,
                    PropertyValuesHolder.ofFloat(View.ALPHA, 1f, 0.72f, 1f)
                ).apply {
                    duration = 700
                    repeatCount = ObjectAnimator.INFINITE
                    start()
                }
            }
            speaking -> {
                heroRing.alpha = 1f
                heroGlowBg.setColor(Color.parseColor("#0C2D48"))
                heroGlowBg.setStroke(dp(4), Color.parseColor("#38BDF8"))
                pulseAnimator = ObjectAnimator.ofPropertyValuesHolder(
                    heroRing,
                    PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.05f, 1f),
                    PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.05f, 1f)
                ).apply {
                    duration = 620
                    repeatCount = ObjectAnimator.INFINITE
                    start()
                }
            }
            else -> {
                heroRing.scaleX = 1f
                heroRing.scaleY = 1f
                heroRing.alpha = 1f
                heroGlowBg.setColor(Color.parseColor("#0D1829"))
                heroGlowBg.setStroke(dp(3), Color.parseColor("#1E3A5F"))
            }
        }
    }

    private fun dispatchToMarvin(spokenText: String) {
        transcriptLabel.text = spokenText
        statusLabel.text = "Marvin arbeitet …"
        answerLabel.text = "…"
        latencyBadge.text = ""
        voiceBadge.text = ""
        setKeepScreenAwake(true)
        setHeroVisualState(listening = false, thinking = true, speaking = false)

        activeJob?.cancel()
        activeJob = uiScope.launch {
            val result = WebhookClient.sendAnfrage(
                context = this@PhoneMainActivity,
                spokenText = spokenText,
                sourceDevice = "pixel_phone"
            )
            result.onSuccess { res ->
                vibrateShort(35)
                setHeroVisualState(listening = false, thinking = false, speaking = false)
                statusLabel.text = "Antwort erhalten"
                answerLabel.text = res.displayText
                latencyBadge.text = String.format(Locale.GERMAN, "%.1f s", res.durationMs / 1000.0)
                voiceBadge.text = if (!res.audioBase64.isNullOrBlank()) "KI-Voice" else "On-Device"

                if (MarvinPrefs.isTtsEnabled(this@PhoneMainActivity)) {
                    val handsfree = carAudioRouter.activateSession(MarvinPrefs.getCarAudioMode(this@PhoneMainActivity))
                    // 180ms Bluetooth-Warmup im Auto verhindert, dass MBUX die erste Silbe verschluckt
                    val warmup = if (handsfree && MarvinPrefs.getCarAudioMode(this@PhoneMainActivity) == MarvinPrefs.CAR_MODE_AUTO_HFP) 180L else 0L
                    voicePlayer.speak(
                        speechText = res.speechText,
                        audioBase64 = res.audioBase64,
                        audioMime = res.audioMime,
                        speed = MarvinPrefs.getVoiceSpeed(this@PhoneMainActivity),
                        audioAttributes = carAudioRouter.buildPlaybackAttributes(),
                        bluetoothWarmupDelayMs = warmup
                    ) {
                        carAudioRouter.releaseSession()
                        setKeepScreenAwake(false)
                    }
                } else {
                    carAudioRouter.releaseSession()
                    setKeepScreenAwake(false)
                }
            }.onFailure { err ->
                setHeroVisualState(listening = false, thinking = false, speaking = false)
                carAudioRouter.releaseSession()
                setKeepScreenAwake(false)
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
        voicePlayer.shutdown()
        carAudioRouter.releaseSession()
        uiScope.cancel()
        super.onDestroy()
    }
}
