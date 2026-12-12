package de.schaefer.marvindirect.shared

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class MarvinResponse(
    val displayText: String,
    val speechText: String,
    val durationMs: Long
)

object WebhookClient {

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    // Persistenter ConnectionPool haelt TLS-Verbindung zu n8n warm (spart ~300ms pro Anfrage)
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .readTimeout(65, TimeUnit.SECONDS)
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
        try {
            val payload = JSONObject().apply {
                put("anfrage", spokenText)
                put("source", sourceDevice)
                put("voice_mode", true)
            }

            val reqBuilder = Request.Builder()
                .url(url)
                .post(payload.toString().toRequestBody(JSON_MEDIA))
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

                val extracted = extractAnswerText(rawBody)
                val finalDisplay = if (extracted.isBlank()) "Erledigt." else extracted
                MarvinPrefs.saveLastExchange(context, spokenText, finalDisplay)

                Result.success(
                    MarvinResponse(
                        displayText = finalDisplay,
                        speechText = cleanForSpeech(finalDisplay),
                        durationMs = elapsedMs
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun extractAnswerText(raw: String): String {
        if (raw.isEmpty()) return ""
        try {
            if (raw.startsWith("[")) {
                val arr = JSONArray(raw)
                if (arr.length() > 0) {
                    val first = arr.get(0)
                    return when (first) {
                        is JSONObject -> extractFromJsonObject(first)
                        else -> first.toString()
                    }
                }
            } else if (raw.startsWith("{")) {
                return extractFromJsonObject(JSONObject(raw))
            }
        } catch (_: Exception) {
            // Fallback auf Rohtext
        }
        return raw
    }

    private fun extractFromJsonObject(obj: JSONObject): String {
        val preferredKeys = listOf(
            "antwort", "output", "response", "text", "message", "alice_antwort", "result", "data"
        )
        for (key in preferredKeys) {
            if (obj.has(key) && !obj.isNull(key)) {
                val v = obj.opt(key)
                if (v is JSONObject) return extractFromJsonObject(v)
                val str = v?.toString()?.trim() ?: ""
                if (str.isNotEmpty()) return str
            }
        }
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k, "").trim()
            if (v.isNotEmpty()) return v
        }
        return obj.toString()
    }

    fun cleanForSpeech(text: String): String {
        return text
            .replace(Regex("```[\s\S]*?```"), " Code-Block im Display. ")
            .replace(Regex("[*_`#~>]"), "")
            .replace(Regex("\[([^]]+)]\([^)]+\)"), "$1")
            .replace("KEINE_MELDUNG", "Erledigt.")
            .replace(Regex("\s+"), " ")
            .trim()
    }
}
