package com.example.wearancs.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.media.session.MediaSession
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.example.wearancs.parser.AmsMediaState
import com.example.wearancs.parser.AncsNotificationDetails
import com.example.wearancs.parser.AncsNotificationEvent
import com.example.wearancs.parser.NotificationMeta
import com.example.wearancs.ui.MainActivity

/**
 * Tạo notification channel và hiển thị thông báo chuẩn Android 11 -> 16:
 * - Status notification gọn cho ForegroundService.
 * - Forwarded ANCS notifications (kênh Alert & Silent).
 * - Anti-lost notification & rung nhẹ 2 nhịp.
 * - MediaStyle notification gắn MediaSession (VISIBILITY_PUBLIC để hiện trên Lock Screen & Notification Shade).
 */
class AncsNotificationHelper(private val context: Context) {
    private val nm = context.getSystemService(NotificationManager::class.java)
    private var cachedArtwork: Bitmap? = null

    fun ensureChannels() {
        nm.deleteNotificationChannel(OLD_CHANNEL_FORWARDED)

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_STATUS,
                "Trạng thái kết nối",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Thông báo nền gọn cho dịch vụ BLE ANCS"
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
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

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_FORWARDED_SILENT,
                "Thông báo iPhone (Im lặng)",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Thông báo có cờ im lặng hoặc đã tồn tại trước khi kết nối lại"
                setShowBadge(false)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ANTI_LOST,
                "Cảnh báo mất kết nối",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Rung nhẹ khi ngắt kết nối với iPhone quá thời gian cấu hình"
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 120L, 80L, 120L)
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )

        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_MEDIA,
                "Điều khiển nhạc iPhone",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Hiển thị trình điều khiển nhạc AMS trên màn hình khóa & thanh thông báo"
                setShowBadge(false)
                enableVibration(false)
                setSound(null, null)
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
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setContentIntent(openIntent)
            .build()
    }

    fun updateStatus(text: String, paused: Boolean = false) {
        nm.notify(STATUS_NOTIFICATION_ID, buildStatusNotification(text, paused))
    }

    /**
     * Ảnh bìa fallback dạng kính lỏng tối giản (tạo 1 lần, cache dùng lại cho cả MediaSession & Shade).
     */
    fun getFallbackArtwork(): Bitmap {
        val existing = cachedArtwork
        if (existing != null && !existing.isRecycled) return existing
        val size = 192
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                size * 0.35f,
                size * 0.3f,
                size * 0.85f,
                intArrayOf(Color.rgb(92, 157, 245), Color.rgb(20, 32, 62), Color.BLACK),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, size.toFloat(), size.toFloat(), bgPaint)

        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.argb(120, 255, 255, 255)
        }
        c.drawCircle(size / 2f, size / 2f, size * 0.34f, ringPaint)

        val notePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        // Biểu tượng nốt nhạc đơn giản sắc nét
        c.drawCircle(size * 0.42f, size * 0.60f, 14f, notePaint)
        c.drawCircle(size * 0.60f, size * 0.55f, 14f, notePaint)
        notePaint.strokeWidth = 7f
        notePaint.style = Paint.Style.STROKE
        c.drawLine(size * 0.48f, size * 0.60f, size * 0.48f, size * 0.33f, notePaint)
        c.drawLine(size * 0.66f, size * 0.55f, size * 0.66f, size * 0.29f, notePaint)
        c.drawLine(size * 0.46f, size * 0.33f, size * 0.68f, size * 0.29f, notePaint)

        cachedArtwork = bmp
        return bmp
    }

    /**
     * Hiển thị notification MediaStyle gắn MediaSession để xuất hiện trên Lock Screen & Notification Shade.
     */
    fun showMediaNotification(
        sessionToken: MediaSession.Token,
        media: AmsMediaState,
        deviceName: String?,
        prevIntent: PendingIntent,
        playPauseIntent: PendingIntent,
        nextIntent: PendingIntent,
    ) {
        val title = media.title.ifBlank { "Nhạc trên ${deviceName ?: "iPhone"}" }
        val artist = media.artist.ifBlank { deviceName ?: "iPhone" }
        val playPauseIcon = if (media.isPlaying) {
            android.R.drawable.ic_media_pause
        } else {
            android.R.drawable.ic_media_play
        }
        val playPauseLabel = if (media.isPlaying) "Tạm dừng" else "Phát"

        val prevAction = Notification.Action.Builder(
            Icon.createWithResource(context, android.R.drawable.ic_media_previous),
            "Trước",
            prevIntent,
        ).build()
        val playPauseAction = Notification.Action.Builder(
            Icon.createWithResource(context, playPauseIcon),
            playPauseLabel,
            playPauseIntent,
        ).build()
        val nextAction = Notification.Action.Builder(
            Icon.createWithResource(context, android.R.drawable.ic_media_next),
            "Tiếp",
            nextIntent,
        ).build()

        val style = Notification.MediaStyle()
            .setMediaSession(sessionToken)
            .setShowActionsInCompactView(0, 1, 2)

        val notification = Notification.Builder(context, CHANNEL_MEDIA)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setLargeIcon(getFallbackArtwork())
            .setContentTitle(title)
            .setContentText(artist)
            .setSubText(deviceName ?: "iPhone")
            .setStyle(style)
            .addAction(prevAction)
            .addAction(playPauseAction)
            .addAction(nextAction)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(createLaunchIntent())
            .build()

        nm.notify(MEDIA_NOTIFICATION_ID, notification)
    }

    fun cancelMediaNotification() {
        nm.cancel(MEDIA_NOTIFICATION_ID)
    }

    fun showForwardedNotification(
        details: AncsNotificationDetails,
        appName: String,
        meta: NotificationMeta,
    ) {
        val (category, smallIcon) = when (meta.categoryId) {
            AncsNotificationEvent.CATEGORY_INCOMING_CALL ->
                Notification.CATEGORY_CALL to android.R.drawable.sym_call_incoming
            AncsNotificationEvent.CATEGORY_MISSED_CALL -> {
                val missedCategory = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Notification.CATEGORY_MISSED_CALL
                } else {
                    Notification.CATEGORY_CALL
                }
                missedCategory to android.R.drawable.stat_notify_missed_call
            }
            AncsNotificationEvent.CATEGORY_SOCIAL ->
                Notification.CATEGORY_SOCIAL to android.R.drawable.stat_notify_chat
            AncsNotificationEvent.CATEGORY_SCHEDULE ->
                Notification.CATEGORY_EVENT to android.R.drawable.ic_menu_my_calendar
            AncsNotificationEvent.CATEGORY_EMAIL ->
                Notification.CATEGORY_EMAIL to android.R.drawable.sym_action_email
            else -> Notification.CATEGORY_MESSAGE to android.R.drawable.stat_notify_chat
        }

        val displayTitle = if (details.title.isNotBlank()) "$appName · ${details.title}" else appName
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

        val targetChannel = if (meta.shouldAlert) CHANNEL_FORWARDED else CHANNEL_FORWARDED_SILENT
        val notification = Notification.Builder(context, targetChannel)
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

    fun showAntiLostNotification(deviceName: String?, delaySeconds: Int) {
        val label = deviceName?.takeIf { it.isNotBlank() } ?: "iPhone"
        val notification = Notification.Builder(context, CHANNEL_ANTI_LOST)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Mất kết nối $label")
            .setContentText("Đã ngắt hơn ${delaySeconds}s. Kiểm tra khoảng cách hoặc Bluetooth.")
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(createLaunchIntent())
            .build()
        nm.notify(ANTI_LOST_NOTIFICATION_ID, notification)
    }

    fun cancelAntiLostNotification() {
        nm.cancel(ANTI_LOST_NOTIFICATION_ID)
    }

    /**
     * Rung nhẹ 2 nhịp khi kích hoạt Anti-lost (tương thích API 30 -> 37).
     */
    fun vibrateAntiLost() {
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        val effect = VibrationEffect.createWaveform(longArrayOf(0L, 120L, 90L, 120L), -1)
        runCatching { vibrator?.vibrate(effect) }
    }

    fun cancel(uid: Int) {
        nm.cancel(uid)
    }

    fun release() {
        cachedArtwork?.recycle()
        cachedArtwork = null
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
        const val ANTI_LOST_NOTIFICATION_ID = 2
        const val MEDIA_NOTIFICATION_ID = 3
        const val CHANNEL_STATUS = "status"
        const val CHANNEL_FORWARDED = "forwarded_v2"
        const val CHANNEL_FORWARDED_SILENT = "forwarded_silent_v1"
        const val CHANNEL_ANTI_LOST = "anti_lost_v1"
        const val CHANNEL_MEDIA = "media_controls_v1"
        private const val OLD_CHANNEL_FORWARDED = "forwarded"
    }
}
