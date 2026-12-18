package de.schaefer.marvindirect.shared

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build

/**
 * Steuert das Audio-Routing im Fahrzeug (z.B. Mercedes MBUX / COMAND):
 * - Wenn Bluetooth-Freisprechen (SCO/HFP) gekoppelt ist und der Modus auf CAR_MODE_AUTO_HFP steht,
 *   wird gezielt der Kommunikationskanal (MODE_IN_COMMUNICATION + SCO-Device) aktiviert.
 *   Dadurch blendet das Bordsystem Radio/Navi kurz ab und nutzt Dachhimmel-Mikrofon + Autolautsprecher,
 *   selbst wenn das Fahrzeug nicht auf der Quelle "Bluetooth-Media" steht.
 * - Im Modus CAR_MODE_FORCE_SPEAKER wird der Ton stattdessen direkt auf dem Handy-Lautsprecher ausgegeben.
 */
class CarAudioRouter(context: Context) {

    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var focusRequest: AudioFocusRequest? = null
    private var sessionActive = false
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
     * Aktiviert AudioFocus + passendes Routing.
     * Gibt true zurueck, wenn aktiv ueber den Freisprech-/Kommunikationskanal (USAGE_VOICE_COMMUNICATION) geroutet wird.
     */
    fun activateSession(carMode: Int): Boolean {
        val btConnected = hasBluetoothHandsfreeConnected()
        val wantHandsfree = (carMode == MarvinPrefs.CAR_MODE_AUTO_HFP && btConnected)
        val forcePhoneSpeaker = (carMode == MarvinPrefs.CAR_MODE_FORCE_SPEAKER && btConnected)

        usingVoiceCallChannel = wantHandsfree || forcePhoneSpeaker
        requestTransientFocus(usingVoiceCallChannel)

        try {
            if (wantHandsfree) {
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
                sessionActive = true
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
                sessionActive = true
            } else {
                // Normalbetrieb ohne Auto-Bluetooth: sauber auf Medien-/Assistentenkanal bleiben
                if (sessionActive) {
                    resetCommunicationMode()
                }
            }
        } catch (_: Exception) {
            usingVoiceCallChannel = false
        }

        return usingVoiceCallChannel
    }

    fun releaseSession() {
        resetCommunicationMode()
        abandonFocus()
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
        if (!sessionActive) return
        sessionActive = false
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

    private fun abandonFocus() {
        try {
            focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            focusRequest = null
        } catch (_: Exception) {}
    }
}
