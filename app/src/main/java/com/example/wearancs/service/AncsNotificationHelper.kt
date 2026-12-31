package com.example.wearancs.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import com.example.wearancs.parser.AncsNotificationDetails
import com.example.wearancs.parser.AncsNotificationEvent
import com.example.wearancs.parser.NotificationMeta
import com.example.wearancs.ui.MainActivity

/**
 * Tạo notification channel và hiển thị thông báo nổi (heads-up) chuẩn Android 14/15/16,
 * không sử dụng API deprecated (không dùng SCREEN_BRIGHT_WAKE_LOCK hay icon cũ).
 */
class AncsNotificationHelper(private val context: Context) {
    private val nm = context.getSystemService(NotificationManager::class.java)

    fun ensureChannels() {
        nm.deleteNotificationChannel(OLD_CHANNEL_FORWARDED)
        nm.deleteNotificationChannel(CHANNEL_FORWARDED)

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_STATUS,
                "Trạng thái kết nối",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Thông báo nền gọn cho dịch vụ BLE ANCS"
                setShowBadge(false)
            },
        )

        val resId = context.resources.getIdentifier("iphone_notification", "raw", context.packageName)
        val soundUri = if (resId != 0) {
            android.net.Uri.parse("android.resource://${context.packageName}/$resId")
        } else {
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        }
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_FORWARDED,
                "Thông báo iPhone",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Hiển thị thông báo nổi từ iPhone qua BLE ANCS"
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 180L, 90L, 180L)
                enableLights(true)
                setShowBadge(true)
                setSound(soundUri, audioAttributes)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )
    }

    fun buildStatusNotification(text: String, paused: Boolean = false): Notification {
        val openIntent = createLaunchIntent()
        val title = if (paused) "ANCS Bridge · Đã tạm dừng" else "ANCS Bridge"
        return Notification.Builder(context, CHANNEL_STATUS)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(openIntent)
            .build()
    }

    fun updateStatus(text: String, paused: Boolean = false) {
        nm.notify(STATUS_NOTIFICATION_ID, buildStatusNotification(text, paused))
    }

    fun showForwardedNotification(
        details: AncsNotificationDetails,
        appName: String,
        meta: NotificationMeta,
    ) {
        val (category, smallIcon) = when (meta.categoryId) {
            AncsNotificationEvent.CATEGORY_INCOMING_CALL ->
                Notification.CATEGORY_CALL to android.R.drawable.sym_call_incoming
            AncsNotificationEvent.CATEGORY_MISSED_CALL ->
                Notification.CATEGORY_MISSED_CALL to android.R.drawable.stat_notify_missed_call
            AncsNotificationEvent.CATEGORY_SOCIAL ->
                Notification.CATEGORY_SOCIAL to android.R.drawable.stat_notify_chat
            AncsNotificationEvent.CATEGORY_SCHEDULE ->
                Notification.CATEGORY_EVENT to android.R.drawable.ic_menu_my_calendar
            AncsNotificationEvent.CATEGORY_EMAIL ->
                Notification.CATEGORY_EMAIL to android.R.drawable.sym_action_email
            else -> Notification.CATEGORY_MESSAGE to android.R.drawable.stat_notify_chat
        }

        val displayTitle = if (details.title.isNotBlank()) {
            "$appName · ${details.title}"
        } else {
            appName
        }
        val bodyText = if (details.subtitle.isNotBlank()) {
            if (details.message.isNotBlank()) "${details.subtitle}\n${details.message}"
            else details.subtitle
        } else {
            details.message
        }
        val compactText = if (details.subtitle.isNotBlank()) {
            if (details.message.isNotBlank()) "${details.subtitle} · ${details.message}"
            else details.subtitle
        } else {
            details.message
        }

        val notification = Notification.Builder(context, CHANNEL_FORWARDED)
            .setSmallIcon(smallIcon)
            .setContentTitle(displayTitle)
            .setContentText(compactText)
            .setSubText(appName)
            .setStyle(
                Notification.BigTextStyle()
                    .setBigContentTitle(displayTitle)
                    .setSummaryText(appName)
                    .bigText(bodyText),
            )
            .setCategory(category)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setOnlyAlertOnce(!meta.shouldAlert)
            .setContentIntent(createLaunchIntent())
            .build()

        nm.notify(details.uid, notification)
    }

    fun cancel(uid: Int) {
        nm.cancel(uid)
    }

    private fun createLaunchIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    companion object {
        const val STATUS_NOTIFICATION_ID = 1
        const val CHANNEL_STATUS = "status"
        const val CHANNEL_FORWARDED = "forwarded_v2"
        private const val OLD_CHANNEL_FORWARDED = "forwarded"
    }
}
