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
 * Complication cung cấp số thông báo iPhone chưa đọc từ [AncsRuntimeState.unreadCountFlow].
 */
class UnreadCountComplicationService : SuspendingComplicationDataSourceService() {

    override fun getPreviewData(type: ComplicationType): ComplicationData? =
        buildData(type, unread = 5)

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        val unread = AncsRuntimeState.unreadCountFlow.value
        return buildData(request.complicationType, unread)
    }

    private fun buildData(type: ComplicationType, unread: Int): ComplicationData? {
        val label = if (unread > 99) "99+" else unread.toString()
        val description = "$unread thông báo iPhone chưa đọc"
        return when (type) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(
                text = PlainComplicationText.Builder(label).build(),
                contentDescription = PlainComplicationText.Builder(description).build(),
            )
                .setTitle(PlainComplicationText.Builder("TB").build())
                .build()

            ComplicationType.RANGED_VALUE -> RangedValueComplicationData.Builder(
                value = unread.coerceAtMost(20).toFloat(),
                min = 0f,
                max = 20f,
                contentDescription = PlainComplicationText.Builder(description).build(),
            )
                .setText(PlainComplicationText.Builder(label).build())
                .setTitle(PlainComplicationText.Builder("TB").build())
                .build()

            else -> null
        }
    }
}
