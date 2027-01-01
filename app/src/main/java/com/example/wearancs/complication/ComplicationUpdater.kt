package com.example.wearancs.complication

import android.content.ComponentName
import android.content.Context
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester

/**
 * Yêu cầu hệ thống Wear OS cập nhật lại Complication ngay khi % pin iPhone hoặc số thông báo thay đổi.
 */
object ComplicationUpdater {
    fun requestBatteryUpdate(context: Context) {
        runCatching {
            ComplicationDataSourceUpdateRequester.create(
                context = context,
                complicationDataSourceComponent = ComponentName(
                    context,
                    IphoneBatteryComplicationService::class.java,
                ),
            ).requestUpdateAll()
        }
    }

    fun requestUnreadUpdate(context: Context) {
        runCatching {
            ComplicationDataSourceUpdateRequester.create(
                context = context,
                complicationDataSourceComponent = ComponentName(
                    context,
                    UnreadCountComplicationService::class.java,
                ),
            ).requestUpdateAll()
        }
    }
}
