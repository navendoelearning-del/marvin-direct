package de.schaefer.marvindirect.shared

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build

/**
 * Steuert das Audio-Routing im Fahrzeug (z.B. Mercedes MBUX / COMAND),
 * ohne beim Zuhören mit dem AudioFocus des Android SpeechRecognizers zu kollidieren.
 */
class CarAudioRouter(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var focusRequest: AudioFocusRequest? = null
    private var commRoutingActive = false
    private var usingVoiceCallChannel = false

    fun hasBluetoothHandsfreeConnected(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.availableCommunicationDevices.any {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                }
            } else {
                val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                outputs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Bereitet das Mikrofon-Routing vor.
     * WICHTIG: Fordert hier KEINEN eigenen AudioFocus an, damit Google SpeechRecognizer
     * seinen exklusiven Recording-AudioFocus ohne Konflikt bekommt!
     */
    fun prepareForListening(carMode: Int): Boolean {
        abandonPlaybackFocus()
        return applyCarRoutingIfConnected(carMode)
    }

    /**
     * Bereitet die Sprachausgabe vor (inkl. AudioFocus-Ducking fuer Radio/Musik).
     */
    fun prepareForSpeaking(carMode: Int): Boolean {
        val handsfree = applyCarRoutingIfConnected(carMode)
        requestTransientFocus(handsfree)
        return handsfree
    }

    /**
     * Gibt unmittelbar nach Ende der Sprachausgabe den Playback-AudioFocus frei,
     * laesst aber im Auto den Bluetooth-HFP-Kanal fuer die Rueckfrage offen.
     */
    fun abandonPlaybackFocus() {
        try {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            focusRequest = null
        } catch (_: Exception) {}
    }

    private fun applyCarRoutingIfConnected(carMode: Int): Boolean {
        val btConnected = hasBluetoothHandsfreeConnected()
        val wantHandsfree = (carMode == MarvinPrefs.CAR_MODE_AUTO_HFP && btConnected)
        val forcePhoneSpeaker = (carMode == MarvinPrefs.CAR_MODE_FORCE_SPEAKER && btConnected)

        usingVoiceCallChannel = wantHandsfree || forcePhoneSpeaker

        try {
            if (wantHandsfree) {
                if (!commRoutingActive || audioManager.mode != AudioManager.MODE_IN_COMMUNICATION) {
                    audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val btDevice = audioManager.availableCommunicationDevices.firstOrNull {
                            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
                        }
                        if (btDevice != null) {
                            audioManager.setCommunicationDevice(btDevice)
                        }
                    } else {
                        @Suppress("DEPRECATION")
                        audioManager.startBluetoothSco()
                        @Suppress("DEPRECATION")
                        audioManager.isBluetoothScoOn = true
                    }
                    commRoutingActive = true
                }
            } else if (forcePhoneSpeaker) {
                audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val speaker = audioManager.availableCommunicationDevices.firstOrNull {
                        it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                    }
                    if (speaker != null) {
                        audioManager.setCommunicationDevice(speaker)
                    }
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.stopBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = false
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = true
                }
                commRoutingActive = true
            } else {
                if (commRoutingActive) {
                    resetCommunicationMode()
                }
            }
        } catch (_: Exception) {
            usingVoiceCallChannel = false
        }

        return usingVoiceCallChannel
    }

    fun releaseSession() {
        abandonPlaybackFocus()
        resetCommunicationMode()
    }

    fun buildPlaybackAttributes(): AudioAttributes {
        return if (usingVoiceCallChannel) {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        } else {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        }
    }

    fun isUsingHandsfreeChannel(): Boolean = usingVoiceCallChannel

    private fun resetCommunicationMode() {
        if (!commRoutingActive) return
        commRoutingActive = false
        usingVoiceCallChannel = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
                @Suppress("DEPRECATION")
                audioManager.isSpeakerphoneOn = false
            }
            audioManager.mode = AudioManager.MODE_NORMAL
        } catch (_: Exception) {}
    }

    private fun requestTransientFocus(voiceComm: Boolean) {
        abandonPlaybackFocus()
        try {
            val attrs = if (voiceComm) {
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            } else {
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            }
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener { }
                .build()
            focusRequest = req
            audioManager.requestAudioFocus(req)
        } catch (_: Exception) {}
    }
}
