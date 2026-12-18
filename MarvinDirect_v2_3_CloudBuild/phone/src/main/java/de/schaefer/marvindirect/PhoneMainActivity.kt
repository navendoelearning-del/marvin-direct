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
    private var isActivityResumed = false
    private var isFollowUpTurn = false
    private var followUpRetryCount = 0
    private var listenStartedAtElapsed = 0L
    private var speechDetectedInTurn = false
    private var userManuallyPaused = false
    private var lastPartialTranscript = ""
    private var pulseAnimator: ObjectAnimator? = null

    private lateinit var statusLabel: TextView
    private lateinit var carRouteChip: TextView
    private lateinit var dialogModeChip: TextView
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
    private lateinit var continuousDialogSwitch: Switch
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
            startVoiceCapture(isFollowUp = false)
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
                dispatchToMarvin(spoken, startedViaVoice = true)
            } else {
                endDialogSession()
            }
        } else {
            endDialogSession()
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
            }
        }

        buildLayout()
        loadSavedState()
        updateTopChips()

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
        updateTopChips()
    }

    override fun onPause() {
        isActivityResumed = false
        mainHandler.removeCallbacksAndMessages(null)
        if (isListening) {
            stopVoiceCapture()
            carAudioRouter.releaseSession()
        }
        super.onPause()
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

        // Status Chips Row: Car HFP + Dialog-Modus
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
        }

        carRouteChip = TextView(this).apply {
            text = "🚗 Auto-HFP"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#0F172A", 12, "#1E3A5F")
            setPadding(dp(11), dp(6), dp(11), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { rightMargin = dp(8) }
            setOnClickListener {
                val next = if (MarvinPrefs.getCarAudioMode(this@PhoneMainActivity) == MarvinPrefs.CAR_MODE_AUTO_HFP) {
                    MarvinPrefs.CAR_MODE_FORCE_SPEAKER
                } else {
                    MarvinPrefs.CAR_MODE_AUTO_HFP
                }
                MarvinPrefs.setCarAudioMode(this@PhoneMainActivity, next)
                updateTopChips()
                val msg = if (next == MarvinPrefs.CAR_MODE_AUTO_HFP) {
                    "Auto-Freisprechen (HFP/SCO) aktiv."
                } else {
                    "Handy-Lautsprecher erzwungen."
                }
                Toast.makeText(this@PhoneMainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }

        dialogModeChip = TextView(this).apply {
            text = "🔁 Dialog aktiv"
            setTextColor(Color.parseColor("#38BDF8"))
            textSize = 11.5f
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg("#0F172A", 12, "#1E3A5F")
            setPadding(dp(11), dp(6), dp(11), dp(6))
            setOnClickListener {
                val next = !MarvinPrefs.isContinuousDialog(this@PhoneMainActivity)
                MarvinPrefs.setContinuousDialog(this@PhoneMainActivity, next)
                continuousDialogSwitch.isChecked = next
                updateTopChips()
                val msg = if (next) {
                    "Dialog-Modus AN: Marvin hört nach jeder Antwort automatisch weiter zu."
                } else {
                    "Dialog-Modus AUS: Einzelfrage (erst nach Tippen wieder zuhören)."
                }
                Toast.makeText(this@PhoneMainActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }

        chipRow.addView(carRouteChip)
        chipRow.addView(dialogModeChip)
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
                    mainHandler.removeCallbacksAndMessages(null)
                    voicePlayer.stop()
                    stopVoiceCapture()
                    dispatchToMarvin(txt, startedViaVoice = false)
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

        speedLabel = TextView(this).apply {
            text = "Sprechtempo (Orus KI-Stimme): 1,22x"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 13f
            setPadding(0, dp(14), 0, dp(4))
        }
        settingsContainer.addView(speedLabel)

        speedSeekBar = SeekBar(this).apply {
            max = 55
            progress = 27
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
            setPadding(0, dp(6), 0, dp(6))
        }
        settingsContainer.addView(autoListenSwitch)

        continuousDialogSwitch = Switch(this).apply {
            text = "Dialog-Modus: Nach Antwort automatisch weiter zuhören"
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, dp(6), 0, dp(14))
            setOnCheckedChangeListener { _, checked ->
                MarvinPrefs.setContinuousDialog(this@PhoneMainActivity, checked)
                updateTopChips()
            }
        }
        settingsContainer.addView(continuousDialogSwitch)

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
        mainHandler.removeCallbacksAndMessages(null)
        if (voicePlayer.isSpeaking()) {
            userManuallyPaused = false
            voicePlayer.stop()
            carAudioRouter.abandonPlaybackFocus()
            vibrateShort(25)
            // Kurzer Cooldown nach Barge-In, damit AudioFlinger den Stream sauber schliesst
            mainHandler.postDelayed({ ensurePermissionAndListen(isFollowUp = false) }, 260L)
            return
        }
        if (isListening) {
            userManuallyPaused = true
            stopVoiceCapture()
            endDialogSession()
            statusLabel.text = "Dialog pausiert (Tippen zum Sprechen)"
        } else {
            userManuallyPaused = false
            ensurePermissionAndListen(isFollowUp = false)
        }
    }

    private fun updateTopChips() {
        val btHandsfree = carAudioRouter.hasBluetoothHandsfreeConnected()
        val mode = MarvinPrefs.getCarAudioMode(this)
        if (mode == MarvinPrefs.CAR_MODE_FORCE_SPEAKER) {
            carRouteChip.text = "📱 Handy-Ton"
            carRouteChip.setTextColor(Color.parseColor("#FBBF24"))
        } else if (btHandsfree) {
            carRouteChip.text = "🚗 Auto-HFP aktiv"
            carRouteChip.setTextColor(Color.parseColor("#4ADE80"))
        } else {
            carRouteChip.text = "🚗 Auto-HFP"
            carRouteChip.setTextColor(Color.parseColor("#94A3B8"))
        }

        val cont = MarvinPrefs.isContinuousDialog(this)
        if (cont) {
            dialogModeChip.text = "🔁 Dialog aktiv"
            dialogModeChip.setTextColor(Color.parseColor("#38BDF8"))
        } else {
            dialogModeChip.text = "1× Einzelfrage"
            dialogModeChip.setTextColor(Color.parseColor("#94A3B8"))
        }
    }

    private fun loadSavedState() {
        urlInput.setText(MarvinPrefs.getWebhookUrl(this))
        headerNameInput.setText(MarvinPrefs.getAuthHeaderName(this))
        headerValInput.setText(MarvinPrefs.getAuthHeaderValue(this))
        ttsSwitch.isChecked = MarvinPrefs.isTtsEnabled(this)
        autoListenSwitch.isChecked = MarvinPrefs.isAutoListen(this)
        continuousDialogSwitch.isChecked = MarvinPrefs.isContinuousDialog(this)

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
        val contOn = continuousDialogSwitch.isChecked
        val speed = (0.95f + (speedSeekBar.progress / 100f)).coerceIn(0.95f, 1.50f)

        MarvinPrefs.setWebhookUrl(this, url)
        MarvinPrefs.setAuthHeader(this, hName, hVal)
        MarvinPrefs.setTtsEnabled(this, ttsOn)
        MarvinPrefs.setAutoListen(this, autoOn)
        MarvinPrefs.setContinuousDialog(this, contOn)
        MarvinPrefs.setVoiceSpeed(this, speed)
        updateTopChips()

        syncStatusText.text = "Synchronisiere mit Pixel Watch …"

        uiScope.launch {
            try {
                val putReq = PutDataMapRequest.create(MarvinPrefs.DATA_LAYER_PATH).apply {
                    dataMap.putString("webhook_url", url)
                    dataMap.putString("auth_header_name", hName)
                    dataMap.putString("auth_header_value", hVal)
                    dataMap.putBoolean("tts_enabled", ttsOn)
                    dataMap.putBoolean("auto_listen", autoOn)
                    dataMap.putBoolean("continuous_dialog", contOn)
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
                    put("continuous_dialog", contOn)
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

    private fun ensurePermissionAndListen(isFollowUp: Boolean = false) {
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
            startVoiceCapture(isFollowUp = isFollowUp)
        } else {
            permissionsLauncher.launch(needed.toTypedArray())
        }
    }

    private fun startVoiceCapture(isFollowUp: Boolean) {
        if (!isActivityResumed && isFollowUp) {
            endDialogSession()
            return
        }
        mainHandler.removeCallbacksAndMessages(null)
        userManuallyPaused = false
        if (!isFollowUp) {
            voicePlayer.stop()
            vibrateShort(25)
        }
        setKeepScreenAwake(true)
        isFollowUpTurn = isFollowUp
        followUpRetryCount = 0
        lastPartialTranscript = ""

        val wasAlreadyHandsfree = carAudioRouter.isUsingHandsfreeChannel()
        // Gibt etwaigen Playback-AudioFocus sofort frei, damit SpeechRecognizer exklusiven Mikrofon-Fokus bekommt!
        val usingHandsfree = carAudioRouter.prepareForListening(MarvinPrefs.getCarAudioMode(this))
        updateTopChips()

        // WICHTIG: Nach Sprachausgabe 480ms warten, bis AudioFlinger & Lautsprecher-Nachhall komplett abgeklungen sind.
        // Vorher (160ms) hat das Mikrofon den letzten Nachhall gehoert oder der Audio-Stream war noch belegt ("zipp -> zipp weg")!
        val delayMs = when {
            isFollowUp -> 480L
            usingHandsfree && !wasAlreadyHandsfree && MarvinPrefs.getCarAudioMode(this) == MarvinPrefs.CAR_MODE_AUTO_HFP -> 240L
            else -> 0L
        }
        if (isFollowUp) {
            statusLabel.text = "Bereit für Rückfrage …"
        }
        mainHandler.postDelayed({
            if (isActivityResumed && !userManuallyPaused) {
                beginSpeechRecognizerInternal(forceRecreate = false)
            }
        }, delayMs)
    }

    private fun getOrCreateRecognizer(forceRecreate: Boolean): SpeechRecognizer {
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
                    setHeroVisualState(listening = true, thinking = false, speaking = false)
                    statusLabel.text = if (isFollowUpTurn) {
                        "Ich höre weiter zu … (Tippen für Pause)"
                    } else {
                        "Ich höre zu …"
                    }
                }

                override fun onBeginningOfSpeech() {
                    speechDetectedInTurn = true
                    if (lastPartialTranscript.isEmpty()) {
                        transcriptLabel.text = "…"
                    }
                }

                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}

                override fun onEndOfSpeech() {
                    setHeroVisualState(listening = false, thinking = true, speaking = false)
                    statusLabel.text = "Verarbeite …"
                }

                override fun onError(error: Int) {
                    if (userManuallyPaused) return

                    val elapsedListenMs = SystemClock.elapsedRealtime() - listenStartedAtElapsed
                    val wasFollowUp = isFollowUpTurn
                    setHeroVisualState(listening = false, thinking = false, speaking = false)

                    // 1) Falls schon ein Teilsatz erkannt wurde, direkt absenden
                    if (lastPartialTranscript.length > 3 &&
                        (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)
                    ) {
                        val recovered = lastPartialTranscript
                        lastPartialTranscript = ""
                        dispatchToMarvin(recovered, startedViaVoice = true)
                        return
                    }

                    // 2) Schutz gegen sofortiges "Zipp -> Zipp weg" (< 2.4s nach Mikrofon-Start):
                    // Passiert unter Android, wenn der Audio-Stream vom Vorlesen noch Millisekunden blockiert war
                    // (ERROR_RECOGNIZER_BUSY, ERROR_CLIENT, ERROR_AUDIO oder vorschnelles ERROR_NO_MATCH).
                    if ((wasFollowUp || elapsedListenMs < 1500L) &&
                        elapsedListenMs < 2400L &&
                        followUpRetryCount < 2 &&
                        error != SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                    ) {
                        followUpRetryCount++
                        val needFreshInstance = (error == SpeechRecognizer.ERROR_CLIENT || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY)
                        statusLabel.text = "Mikrofon wird geöffnet …"
                        mainHandler.postDelayed({
                            if (isActivityResumed && !userManuallyPaused) {
                                beginSpeechRecognizerInternal(forceRecreate = needFreshInstance)
                            }
                        }, 450L)
                        return
                    }

                    // 3) Beim manuellen Erststart ggf. auf System-Dialog ausweichen
                    if (!wasFollowUp && followUpRetryCount == 0 && (
                            error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
                                error == SpeechRecognizer.ERROR_CLIENT
                            )
                    ) {
                        launchFallbackVoiceIntent()
                        return
                    }

                    // 4) Regulaeres Ende nach echter Stille des Nutzers
                    endDialogSession()
                    statusLabel.text = if (wasFollowUp) {
                        "Dialog beendet – Tippen für neue Anfrage"
                    } else {
                        "Keine Sprache erkannt (Tippen für Neustart)"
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
                        if (isStopPhrase(text)) {
                            transcriptLabel.text = text
                            endDialogSession()
                            statusLabel.text = "Dialog beendet ✓"
                        } else {
                            dispatchToMarvin(text, startedViaVoice = true)
                        }
                    } else {
                        // Leeres onResults nach extrem kurzer Zeit -> 1x sanft nachfassen
                        val elapsedListenMs = SystemClock.elapsedRealtime() - listenStartedAtElapsed
                        if (isFollowUpTurn && elapsedListenMs < 2200L && followUpRetryCount < 2) {
                            followUpRetryCount++
                            mainHandler.postDelayed({
                                if (isActivityResumed && !userManuallyPaused) {
                                    beginSpeechRecognizerInternal(forceRecreate = false)
                                }
                            }, 400L)
                        } else {
                            endDialogSession()
                            statusLabel.text = "Bereit"
                        }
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
            }
        )
        speechRecognizer = created
        return created
    }

    private fun beginSpeechRecognizerInternal(forceRecreate: Boolean) {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            if (!isFollowUpTurn) launchFallbackVoiceIntent() else endDialogSession()
            return
        }

        try {
            // WICHTIG: Bestehenden SpeechRecognizer wiederverwenden statt destroy()+create() im selben Tick!
            val recognizer = getOrCreateRecognizer(forceRecreate)

            // Keine kuenstlich verkuerzten 850ms-Silence-Extras setzen -> verhindert das sofortige Abbrechen auf Pixel!
            val recIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "de-DE")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            }
            listenStartedAtElapsed = SystemClock.elapsedRealtime()
            speechDetectedInTurn = false
            setHeroVisualState(listening = true, thinking = false, speaking = false)
            recognizer.startListening(recIntent)
        } catch (_: Exception) {
            if (!isFollowUpTurn) launchFallbackVoiceIntent() else endDialogSession()
        }
    }

    private fun isStopPhrase(spoken: String): Boolean {
        val cleaned = spoken.lowercase(Locale.GERMAN)
            .filter { it.isLetterOrDigit() || it.isWhitespace() }
            .trim()
        val stopPhrases = setOf(
            "stopp", "stop", "ende", "fertig", "abbrechen", "pause",
            "danke das wars", "das wars", "danke tschüss", "tschüss", "ciao", "bis später"
        )
        return cleaned in stopPhrases
    }

    private fun endDialogSession() {
        isFollowUpTurn = false
        followUpRetryCount = 0
        carAudioRouter.releaseSession()
        setKeepScreenAwake(false)
        setHeroVisualState(listening = false, thinking = false, speaking = false)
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
            endDialogSession()
            statusLabel.text = "Spracherkennung auf diesem Gerät nicht verfügbar"
        }
    }

    private fun stopVoiceCapture() {
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {}
        setHeroVisualState(listening = false, thinking = false, speaking = false)
    }

    private fun setHeroVisualState(listening: Boolean, thinking: Boolean, speaking: Boolean) {
        isListening = listening
        isThinking = thinking
        pulseAnimator?.cancel()

        when {
            listening -> {
                heroRing.alpha = 1f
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
                heroRing.scaleX = 1f
                heroRing.scaleY = 1f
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

    private fun dispatchToMarvin(spokenText: String, startedViaVoice: Boolean) {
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

                val wantFollowUp = startedViaVoice && MarvinPrefs.isContinuousDialog(this@PhoneMainActivity)

                if (MarvinPrefs.isTtsEnabled(this@PhoneMainActivity)) {
                    val wasHandsfree = carAudioRouter.isUsingHandsfreeChannel()
                    val handsfree = carAudioRouter.prepareForSpeaking(MarvinPrefs.getCarAudioMode(this@PhoneMainActivity))
                    val warmup = if (handsfree && !wasHandsfree && MarvinPrefs.getCarAudioMode(this@PhoneMainActivity) == MarvinPrefs.CAR_MODE_AUTO_HFP) 180L else 0L
                    voicePlayer.speak(
                        speechText = res.speechText,
                        audioBase64 = res.audioBase64,
                        audioMime = res.audioMime,
                        speed = MarvinPrefs.getVoiceSpeed(this@PhoneMainActivity),
                        audioAttributes = carAudioRouter.buildPlaybackAttributes(),
                        bluetoothWarmupDelayMs = warmup
                    ) {
                        // Sofort Playback-AudioFocus freigeben, damit SpeechRecognizer freie Bahn hat!
                        carAudioRouter.abandonPlaybackFocus()
                        if (wantFollowUp && isActivityResumed && !userManuallyPaused) {
                            ensurePermissionAndListen(isFollowUp = true)
                        } else {
                            endDialogSession()
                            statusLabel.text = "Bereit für Spracheingabe"
                        }
                    }
                } else {
                    if (wantFollowUp && isActivityResumed && !userManuallyPaused) {
                        ensurePermissionAndListen(isFollowUp = true)
                    } else {
                        endDialogSession()
                    }
                }
            }.onFailure { err ->
                endDialogSession()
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
        try {
            speechRecognizer?.destroy()
            speechRecognizer = null
        } catch (_: Exception) {}
        voicePlayer.shutdown()
        carAudioRouter.releaseSession()
        uiScope.cancel()
        super.onDestroy()
    }
}
