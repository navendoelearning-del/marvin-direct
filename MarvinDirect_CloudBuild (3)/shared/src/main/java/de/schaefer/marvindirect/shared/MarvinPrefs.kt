package de.schaefer.marvindirect.shared

import android.content.Context

object MarvinPrefs {
    private const val PREF_NAME = "marvin_direct_prefs"

    const val DATA_LAYER_PATH = "/marvin/config"
    const val MSG_SYNC_PATH = "/marvin/sync_now"

    private const val KEY_WEBHOOK_URL = "webhook_url"
    private const val KEY_AUTH_HEADER_NAME = "auth_header_name"
    private const val KEY_AUTH_HEADER_VALUE = "auth_header_value"
    private const val KEY_TTS_ENABLED = "tts_enabled"
    private const val KEY_AUTO_LISTEN = "auto_listen"
    private const val KEY_USE_SYSTEM_DIALOG = "use_system_dialog"
    private const val KEY_LAST_QUESTION = "last_question"
    private const val KEY_LAST_ANSWER = "last_answer"

    const val DEFAULT_WEBHOOK_BASE = "https://42.app.n8n.cloud/webhook/"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getWebhookUrl(context: Context): String =
        prefs(context).getString(KEY_WEBHOOK_URL, DEFAULT_WEBHOOK_BASE)?.trim() ?: DEFAULT_WEBHOOK_BASE

    fun setWebhookUrl(context: Context, url: String) {
        prefs(context).edit().putString(KEY_WEBHOOK_URL, url.trim()).apply()
    }

    fun isWebhookConfigured(context: Context): Boolean {
        val url = getWebhookUrl(context)
        return url.startsWith("http") && url != DEFAULT_WEBHOOK_BASE && url.length > DEFAULT_WEBHOOK_BASE.length + 2
    }

    fun getAuthHeaderName(context: Context): String =
        prefs(context).getString(KEY_AUTH_HEADER_NAME, "")?.trim() ?: ""

    fun getAuthHeaderValue(context: Context): String =
        prefs(context).getString(KEY_AUTH_HEADER_VALUE, "")?.trim() ?: ""

    fun setAuthHeader(context: Context, name: String, value: String) {
        prefs(context).edit()
            .putString(KEY_AUTH_HEADER_NAME, name.trim())
            .putString(KEY_AUTH_HEADER_VALUE, value.trim())
            .apply()
    }

    fun isTtsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_TTS_ENABLED, true)

    fun setTtsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_TTS_ENABLED, enabled).apply()
    }

    fun isAutoListen(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_LISTEN, true)

    fun setAutoListen(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_LISTEN, enabled).apply()
    }

    fun useSystemVoiceDialog(context: Context): Boolean =
        prefs(context).getBoolean(KEY_USE_SYSTEM_DIALOG, false)

    fun setUseSystemVoiceDialog(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_USE_SYSTEM_DIALOG, enabled).apply()
    }

    fun saveLastExchange(context: Context, question: String, answer: String) {
        prefs(context).edit()
            .putString(KEY_LAST_QUESTION, question)
            .putString(KEY_LAST_ANSWER, answer)
            .apply()
    }

    fun getLastQuestion(context: Context): String =
        prefs(context).getString(KEY_LAST_QUESTION, "") ?: ""

    fun getLastAnswer(context: Context): String =
        prefs(context).getString(KEY_LAST_ANSWER, "") ?: ""
}
