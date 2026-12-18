package de.schaefer.marvindirect

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.MonochromaticImageComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceService
import androidx.wear.watchface.complications.datasource.ComplicationRequest

class MarvinComplicationService : ComplicationDataSourceService() {

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        return createComplication(type, null)
    }

    override fun onComplicationRequest(
        request: ComplicationRequest,
        listener: ComplicationRequestListener
    ) {
        val tapIntent = Intent(this, WatchMainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(WatchMainActivity.EXTRA_FROM_COMPLICATION, true)
        }
        val tapPendingIntent = PendingIntent.getActivity(
            this,
            2001,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        listener.onComplicationData(createComplication(request.complicationType, tapPendingIntent))
    }

    private fun createComplication(
        type: ComplicationType,
        tapAction: PendingIntent?
    ): ComplicationData? {
        val label = PlainComplicationText.Builder("Marvin").build()
        val contentDesc = PlainComplicationText.Builder("Marvin Sprachbefehl starten").build()
        val monoIcon = MonochromaticImage.Builder(
            Icon.createWithResource(this, R.drawable.ic_marvin_glyph)
        ).build()

        return when (type) {
            ComplicationType.SHORT_TEXT -> {
                ShortTextComplicationData.Builder(label, contentDesc)
                    .setMonochromaticImage(monoIcon)
                    .setTapAction(tapAction)
                    .build()
            }
            ComplicationType.MONOCHROMATIC_IMAGE -> {
                MonochromaticImageComplicationData.Builder(monoIcon, contentDesc)
                    .setTapAction(tapAction)
                    .build()
            }
            else -> null
        }
    }
}
