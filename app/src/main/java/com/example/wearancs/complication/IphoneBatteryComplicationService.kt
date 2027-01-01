package com.example.wearancs.complication

import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import com.example.wearancs.data.AncsRuntimeState

/**
 * Complication cung cấp % pin iPhone trực tiếp từ [AncsRuntimeState.iphoneBatteryFlow].
 */
class IphoneBatteryComplicationService : SuspendingComplicationDataSourceService() {

    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        buildData(type, percent = 82)

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        val percent = AncsRuntimeState.iphoneBatteryFlow.value
        return buildData(request.complicationType, percent)
    }

    private fun buildData(type: ComplicationType, percent: Int?): ComplicationData? {
        val labelText = percent?.let { "$it%" } ?: "--"
        val description = percent?.let { "Pin iPhone $it%" } ?: "Chưa có dữ liệu pin iPhone"
        return when (type) {
            ComplicationType.RANGED_VALUE -> RangedValueComplicationData.Builder(
                value = (percent ?: 0).toFloat(),
                min = 0f,
                max = 100f,
                contentDescription = PlainComplicationText.Builder(description).build(),
            )
                .setText(PlainComplicationText.Builder(labelText).build())
                .setTitle(PlainComplicationText.Builder("iP").build())
                .build()

            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(
                text = PlainComplicationText.Builder(labelText).build(),
                contentDescription = PlainComplicationText.Builder(description).build(),
            )
                .setTitle(PlainComplicationText.Builder("iP").build())
                .build()

            else -> null
        }
    }
}
