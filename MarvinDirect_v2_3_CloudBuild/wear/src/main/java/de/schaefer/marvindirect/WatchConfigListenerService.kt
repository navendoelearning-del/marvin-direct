package de.schaefer.marvindirect

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.widget.Toast
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import de.schaefer.marvindirect.shared.MarvinPrefs
import org.json.JSONObject

class WatchConfigListenerService : WearableListenerService() {

    companion object {
        const val ACTION_CONFIG_UPDATED = "de.schaefer.marvindirect.CONFIG_UPDATED"
    }

    override fun onDataChanged(dataEvents: DataEventBuffer) {
        for (event in dataEvents) {
            if (event.type == DataEvent.TYPE_CHANGED &&
                event.dataItem.uri.path == MarvinPrefs.DATA_LAYER_PATH
            ) {
                val map = DataMapItem.fromDataItem(event.dataItem).dataMap
                applyConfig(
                    url = map.getString("webhook_url", ""),
                    hName = map.getString("auth_header_name", ""),
                    hVal = map.getString("auth_header_value", ""),
                    tts = map.getBoolean("tts_enabled", true),
                    autoListen = map.getBoolean("auto_listen", true),
                    continuousDialog = map.getBoolean("continuous_dialog", true),
                    voiceSpeed = map.getFloat("voice_speed", MarvinPrefs.DEFAULT_VOICE_SPEED)
                )
            }
        }
    }

    override fun onMessageReceived(messageEvent: MessageEvent) {
        if (messageEvent.path == MarvinPrefs.MSG_SYNC_PATH) {
            try {
                val obj = JSONObject(String(messageEvent.data, Charsets.UTF_8))
                applyConfig(
                    url = obj.optString("webhook_url", ""),
                    hName = obj.optString("auth_header_name", ""),
                    hVal = obj.optString("auth_header_value", ""),
                    tts = obj.optBoolean("tts_enabled", true),
                    autoListen = obj.optBoolean("auto_listen", true),
                    continuousDialog = obj.optBoolean("continuous_dialog", true),
                    voiceSpeed = obj.optDouble("voice_speed", MarvinPrefs.DEFAULT_VOICE_SPEED.toDouble()).toFloat()
                )
            } catch (_: Exception) {}
        }
    }

    private fun applyConfig(
        url: String,
        hName: String,
        hVal: String,
        tts: Boolean,
        autoListen: Boolean,
        continuousDialog: Boolean,
        voiceSpeed: Float
    ) {
        if (url.isNotBlank()) {
            MarvinPrefs.setWebhookUrl(this, url)
        }
        MarvinPrefs.setAuthHeader(this, hName, hVal)
        MarvinPrefs.setTtsEnabled(this, tts)
        MarvinPrefs.setAutoListen(this, autoListen)
        MarvinPrefs.setContinuousDialog(this, continuousDialog)
        MarvinPrefs.setVoiceSpeed(this, voiceSpeed)

        sendBroadcast(Intent(ACTION_CONFIG_UPDATED).setPackage(packageName))

        try {
            val vib = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib?.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
            }
        } catch (_: Exception) {}

        Handler(Looper.getMainLooper()).post {
            Toast.makeText(applicationContext, "Marvin v2.2 Sync ✓", Toast.LENGTH_SHORT).show()
        }
    }
}
