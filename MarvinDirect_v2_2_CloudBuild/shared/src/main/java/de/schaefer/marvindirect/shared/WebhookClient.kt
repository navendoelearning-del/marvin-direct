package de.schaefer.marvindirect.shared

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.TimeZone
import java.util.concurrent.TimeUnit

data class MarvinResponse(
    val displayText: String,
    val speechText: String,
    val audioBase64: String?,
    val audioMime: String?,
    val durationMs: Long
)

private data class ParsedPayload(
    val text: String,
    val explicitSpeech: String?,
    val audioBase64: String?,
    val audioMime: String?
)

object WebhookClient {

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(3, 3, TimeUnit.MINUTES))
            .retryOnConnectionFailure(true)
            .build()
    }

    suspend fun sendAnfrage(
        context: Context,
        spokenText: String,
        sourceDevice: String
    ): Result<MarvinResponse> = withContext(Dispatchers.IO) {
        val url = MarvinPrefs.getWebhookUrl(context)
        if (!MarvinPrefs.isWebhookConfigured(context)) {
            return@withContext Result.failure(
                IllegalStateException("Bitte zuerst deine vollständige n8n Webhook-URL in den Einstellungen hinterlegen.")
            )
        }

        val startNs = System.nanoTime()
        val tzId = try {
            TimeZone.getDefault().id
        } catch (_: Exception) {
            "Europe/Berlin"
        }

        val payload = JSONObject().apply {
            put("anfrage", spokenText)
            put("source", sourceDevice)
            put("voice_mode", true)
            put("want_tts_audio", MarvinPrefs.isTtsEnabled(context))
            put("voice_name", "Orus")
            put("voice_speed", MarvinPrefs.getVoiceSpeed(context).toDouble())
            put("timezone", tzId)
        }

        val bodyBytes = payload.toString().toRequestBody(JSON_MEDIA)

        var lastError: Exception? = null
        // Bis zu 2 Versuche bei kurzem Funkzellen-/5G-Wechsel (nur bei Verbindungsabbruch vor Serverantwort)
        for (attempt in 1..2) {
            try {
                val reqBuilder = Request.Builder()
                    .url(url)
                    .post(bodyBytes)
                    .header("Accept", "application/json, text/plain;q=0.9, */*;q=0.8")

                val headerName = MarvinPrefs.getAuthHeaderName(context)
                val headerVal = MarvinPrefs.getAuthHeaderValue(context)
                if (headerName.isNotEmpty() && headerVal.isNotEmpty()) {
                    reqBuilder.header(headerName, headerVal)
                }

                httpClient.newCall(reqBuilder.build()).execute().use { response ->
                    val rawBody = response.body?.string()?.trim() ?: ""
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

                    if (!response.isSuccessful) {
                        return@withContext Result.failure(
                            RuntimeException("n8n HTTP ${response.code}: ${rawBody.take(140)}")
                        )
                    }

                    val parsed = parseResponsePayload(rawBody)
                    val finalDisplay = if (parsed.text.isBlank()) "Erledigt." else parsed.text
                    val finalSpeech = if (!parsed.explicitSpeech.isNullOrBlank()) {
                        cleanForSpeech(parsed.explicitSpeech)
                    } else {
                        cleanForSpeech(finalDisplay)
                    }

                    MarvinPrefs.saveLastExchange(context, spokenText, finalDisplay)

                    return@withContext Result.success(
                        MarvinResponse(
                            displayText = finalDisplay,
                            speechText = finalSpeech,
                            audioBase64 = parsed.audioBase64?.takeIf { it.length > 64 },
                            audioMime = parsed.audioMime,
                            durationMs = elapsedMs
                        )
                    )
                }
            } catch (ioe: IOException) {
                lastError = ioe
                // Nur kurz wiederholen, wenn der Fehler sehr schnell (<2.5s) beim Verbindungsaufbau passierte,
                // damit kein langer n8n-Agentenlauf doppelt angestossen wird.
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                if (attempt == 1 && elapsedMs < 2500L) {
                    delay(350)
                    continue
                }
                break
            } catch (e: Exception) {
                return@withContext Result.failure(e)
            }
        }

        Result.failure(lastError ?: RuntimeException("Netzwerkfehler bei Anfrage an n8n."))
    }

    private fun parseResponsePayload(raw: String): ParsedPayload {
        if (raw.isEmpty()) return ParsedPayload("", null, null, null)
        try {
            if (raw.startsWith("[")) {
                val arr = JSONArray(raw)
                if (arr.length() > 0) {
                    val first = arr.get(0)
                    return when (first) {
                        is JSONObject -> parseJsonObject(first)
                        else -> ParsedPayload(first.toString(), null, null, null)
                    }
                }
            } else if (raw.startsWith("{")) {
                return parseJsonObject(JSONObject(raw))
            }
        } catch (_: Exception) {
            // Fallback auf Rohtext
        }
        return ParsedPayload(raw, null, null, null)
    }

    private fun parseJsonObject(obj: JSONObject): ParsedPayload {
        val audioKeys = listOf("audio_base64", "audioBase64", "tts_audio", "audio")
        var audioB64: String? = null
        for (ak in audioKeys) {
            if (obj.has(ak) && !obj.isNull(ak)) {
                val candidate = obj.optString(ak, "").trim()
                if (candidate.length > 64) {
                    audioB64 = candidate
                    break
                }
            }
        }

        val mime = obj.optString("audio_mime", obj.optString("mime_type", "")).trim().ifEmpty { null }
        val explicitSpeech = obj.optString("speech_text", obj.optString("speechText", "")).trim().ifEmpty { null }

        val preferredKeys = listOf(
            "antwort", "output", "display_text", "displayText", "response", "text", "message", "alice_antwort", "result", "data"
        )
        for (key in preferredKeys) {
            if (obj.has(key) && !obj.isNull(key)) {
                val v = obj.opt(key)
                if (v is JSONObject) {
                    val nested = parseJsonObject(v)
                    return ParsedPayload(
                        text = nested.text,
                        explicitSpeech = explicitSpeech ?: nested.explicitSpeech,
                        audioBase64 = audioB64 ?: nested.audioBase64,
                        audioMime = mime ?: nested.audioMime
                    )
                }
                val str = v?.toString()?.trim() ?: ""
                if (str.isNotEmpty()) {
                    return ParsedPayload(str, explicitSpeech, audioB64, mime)
                }
            }
        }

        val ignoreKeys = (audioKeys + listOf("audio_mime", "mime_type", "speech_text", "speechText")).toSet()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k in ignoreKeys) continue
            val v = obj.optString(k, "").trim()
            if (v.isNotEmpty()) {
                return ParsedPayload(v, explicitSpeech, audioB64, mime)
            }
        }
        return ParsedPayload("", explicitSpeech, audioB64, mime)
    }

    fun cleanForSpeech(text: String): String {
        return text
            .replace(Regex("""```[\s\S]*?```"""), " Details stehen auf dem Display. ")
            .replace(Regex("[*_`#~>]"), "")
            .replace(Regex("""\[([^]]+)]\([^)]+\)"""), "$1")
            .replace("KEINE_MELDUNG", "Erledigt.")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }
}
