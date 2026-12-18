package de.schaefer.marvindirect.shared

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/**
 * Hybrider Voice-Player fuer Marvin Direct v2:
 * 1) Primaer: Spielt echte KI-Stimme (z.B. Gemini TTS "Orus" WAV/PCM oder MP3 aus n8n `audio_base64`)
 *    mit konfigurierbarem Tempo (Standard 1.22x, Pitch stabil auf 1.0x) ab.
 *    Erkennt sogar rohes 24kHz-16bit-PCM automatisch und verpackt es on-the-fly in WAV!
 * 2) Fallback: Falls n8n kein `audio_base64` mitschickt oder Funkloch besteht, waehlt der Player
 *    automatisch eine maennliche deutsche On-Device-Stimme mit erhoehtem Tempo und leicht tieferem Pitch (0.94f).
 */
class AiVoicePlayer(
    context: Context,
    private val onSpeakingStateChanged: (Boolean) -> Unit
) : TextToSpeech.OnInitListener {

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    private var mediaPlayer: MediaPlayer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var activeCompletionCallback: (() -> Unit)? = null

    init {
        tts = TextToSpeech(appContext, this)
    }

    override fun onInit(status: Int) {
        if (status == TextToSpeech.SUCCESS) {
            val engine = tts ?: return
            val res = engine.setLanguage(Locale.GERMAN)
            ttsReady = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
            if (ttsReady) {
                selectMaleGermanVoiceIfAvailable(engine)
                engine.setPitch(0.94f)
                engine.setSpeechRate(MarvinPrefs.getVoiceSpeed(appContext))
                engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        mainHandler.post { onSpeakingStateChanged(true) }
                    }

                    override fun onDone(utteranceId: String?) {
                        mainHandler.post {
                            onSpeakingStateChanged(false)
                            val cb = activeCompletionCallback
                            activeCompletionCallback = null
                            cb?.invoke()
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        mainHandler.post {
                            onSpeakingStateChanged(false)
                            val cb = activeCompletionCallback
                            activeCompletionCallback = null
                            cb?.invoke()
                        }
                    }
                })
            }
        }
    }

    private fun selectMaleGermanVoiceIfAvailable(engine: TextToSpeech) {
        try {
            val deVoices = engine.voices?.filter {
                it.locale.language.equals("de", ignoreCase = true) && !it.isNetworkConnectionRequired
            }.orEmpty()
            val allDeVoices = if (deVoices.isNotEmpty()) deVoices else engine.voices?.filter {
                it.locale.language.equals("de", ignoreCase = true)
            }.orEmpty()

            // Google TTS benennt maennliche de-DE Stimmen typischerweise mit "-deb-", "-ded-", "male", "m0"
            val maleHints = listOf("male", "-deb", "-ded", "de-de-x-deb", "de-de-x-ded", "orus", "mann")
            val preferred = allDeVoices.firstOrNull { v ->
                val n = v.name.lowercase(Locale.ROOT)
                maleHints.any { n.contains(it) }
            }
            if (preferred != null) {
                engine.voice = preferred
            }
        } catch (_: Exception) {}
    }

    fun isSpeaking(): Boolean {
        val mpSpeaking = try {
            mediaPlayer?.isPlaying == true
        } catch (_: Exception) {
            false
        }
        val ttsSpeaking = try {
            tts?.isSpeaking == true
        } catch (_: Exception) {
            false
        }
        return mpSpeaking || ttsSpeaking
    }

    fun speak(
        speechText: String,
        audioBase64: String?,
        audioMime: String?,
        speed: Float,
        audioAttributes: AudioAttributes,
        bluetoothWarmupDelayMs: Long = 0L,
        onFinished: () -> Unit
    ) {
        stop()
        activeCompletionCallback = onFinished

        val runnable = Runnable {
            if (!audioBase64.isNullOrBlank()) {
                val ok = playCloudAudio(audioBase64, audioMime, speed, audioAttributes, speechText)
                if (ok) return@Runnable
            }
            speakLocalFallback(speechText, speed, audioAttributes)
        }

        if (bluetoothWarmupDelayMs > 0L) {
            mainHandler.postDelayed(runnable, bluetoothWarmupDelayMs)
        } else {
            runnable.run()
        }
    }

    private fun playCloudAudio(
        base64Raw: String,
        mime: String?,
        speed: Float,
        audioAttributes: AudioAttributes,
        fallbackText: String
    ): Boolean {
        return try {
            val cleanB64 = base64Raw.substringAfter("base64,", base64Raw).trim()
            val rawBytes = Base64.decode(cleanB64, Base64.DEFAULT)
            if (rawBytes.size < 48) return false

            val (finalBytes, ext) = normalizeAudioBytes(rawBytes, mime)
            val tempFile = File(appContext.cacheDir, "marvin_reply.$ext")
            FileOutputStream(tempFile).use { it.write(finalBytes) }

            val mp = MediaPlayer()
            mediaPlayer = mp
            mp.setAudioAttributes(audioAttributes)
            mp.setDataSource(tempFile.absolutePath)
            mp.setOnCompletionListener {
                releaseMediaPlayer()
                onSpeakingStateChanged(false)
                val cb = activeCompletionCallback
                activeCompletionCallback = null
                cb?.invoke()
            }
            mp.setOnErrorListener { _, _, _ ->
                releaseMediaPlayer()
                speakLocalFallback(fallbackText, speed, audioAttributes)
                true
            }
            mp.prepare()
            try {
                mp.playbackParams = PlaybackParams().setSpeed(speed.coerceIn(0.85f, 1.65f)).setPitch(1.0f)
            } catch (_: Exception) {
                mp.start()
            }
            if (!mp.isPlaying) {
                mp.start()
            }
            onSpeakingStateChanged(true)
            true
        } catch (_: Exception) {
            releaseMediaPlayer()
            false
        }
    }

    /**
     * Erkennt MP3, WAV/RIFF, OGG oder rohes 24kHz-16bit-Mono-PCM (direkt aus Gemini TTS inlineData)
     * und baut bei rohem PCM automatisch einen gueltigen 44-Byte-WAV-Header davor.
     */
    private fun normalizeAudioBytes(bytes: ByteArray, mime: String?): Pair<ByteArray, String> {
        val isRiff = bytes.size > 12 &&
            bytes[0] == 'R'.code.toByte() &&
            bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() &&
            bytes[3] == 'F'.code.toByte()
        if (isRiff) return Pair(bytes, "wav")

        val isId3 = bytes.size > 4 &&
            bytes[0] == 'I'.code.toByte() &&
            bytes[1] == 'D'.code.toByte() &&
            bytes[2] == '3'.code.toByte()
        val isMpegSync = bytes.size > 4 &&
            (bytes[0].toInt() and 0xFF) == 0xFF &&
            ((bytes[1].toInt() and 0xE0) == 0xE0)
        if (isId3 || isMpegSync || mime?.contains("mp3", ignoreCase = true) == true || mime?.contains("mpeg", ignoreCase = true) == true) {
            return Pair(bytes, "mp3")
        }

        val isOgg = bytes.size > 4 &&
            bytes[0] == 'O'.code.toByte() &&
            bytes[1] == 'g'.code.toByte() &&
            bytes[2] == 'g'.code.toByte() &&
            bytes[3] == 'S'.code.toByte()
        if (isOgg) return Pair(bytes, "ogg")

        // Fallback: Rohes 16-bit Mono PCM aus Gemini TTS (Standard 24000 Hz) -> WAV-Header voranstellen
        val sampleRate = extractSampleRateFromMime(mime) ?: 24000
        return Pair(wrapPcmAsWav(bytes, sampleRate), "wav")
    }

    private fun extractSampleRateFromMime(mime: String?): Int? {
        if (mime.isNullOrBlank()) return null
        val match = Regex("""rate=(\d{4,6})""").find(mime) ?: return null
        return match.groupValues.getOrNull(1)?.toIntOrNull()
    }

    private fun wrapPcmAsWav(pcm: ByteArray, sampleRate: Int): ByteArray {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        val byteRate = sampleRate * 2
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + pcm.size)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1) // PCM
        header.putShort(1) // Mono
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(2) // BlockAlign
        header.putShort(16) // 16-bit
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(pcm.size)

        val out = ByteArray(44 + pcm.size)
        System.arraycopy(header.array(), 0, out, 0, 44)
        System.arraycopy(pcm, 0, out, 44, pcm.size)
        return out
    }

    private fun speakLocalFallback(text: String, speed: Float, audioAttributes: AudioAttributes) {
        val engine = tts
        if (!ttsReady || engine == null || text.isBlank()) {
            onSpeakingStateChanged(false)
            val cb = activeCompletionCallback
            activeCompletionCallback = null
            cb?.invoke()
            return
        }
        try {
            engine.setAudioAttributes(audioAttributes)
            engine.setPitch(0.94f)
            engine.setSpeechRate(speed.coerceIn(0.95f, 1.55f))
            val params = Bundle()
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, params, "marvin_utt_${System.currentTimeMillis()}")
        } catch (_: Exception) {
            onSpeakingStateChanged(false)
            val cb = activeCompletionCallback
            activeCompletionCallback = null
            cb?.invoke()
        }
    }

    fun stop() {
        mainHandler.removeCallbacksAndMessages(null)
        activeCompletionCallback = null
        releaseMediaPlayer()
        try {
            tts?.stop()
        } catch (_: Exception) {}
        onSpeakingStateChanged(false)
    }

    fun shutdown() {
        stop()
        try {
            tts?.shutdown()
            tts = null
        } catch (_: Exception) {}
    }

    private fun releaseMediaPlayer() {
        try {
            mediaPlayer?.stop()
        } catch (_: Exception) {}
        try {
            mediaPlayer?.release()
        } catch (_: Exception) {}
        mediaPlayer = null
    }
}
