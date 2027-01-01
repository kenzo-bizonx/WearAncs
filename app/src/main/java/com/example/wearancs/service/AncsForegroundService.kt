package com.example.wearancs.service

import android.Manifest
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.example.wearancs.ble.AncsBleManager
import com.example.wearancs.complication.ComplicationUpdater
import com.example.wearancs.data.AncsPreferencesRepository
import com.example.wearancs.data.AncsPreferencesSnapshot
import com.example.wearancs.data.AncsRuntimeState
import com.example.wearancs.data.BleConnectionStatus
import com.example.wearancs.parser.AmsMediaState
import com.example.wearancs.parser.AmsParser
import com.example.wearancs.parser.AncsNotificationDetails
import com.example.wearancs.parser.NotificationMeta
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Foreground Service loại `connectedDevice` giữ chung 1 phiên GATT cho:
 * - Apple ANCS (thông báo) + Complication chưa đọc
 * - Apple Battery Service (BAS: % pin iPhone) + Complication pin
 * - Apple Media Service (AMS) đồng bộ ra [MediaSession] + `Notification.MediaStyle`
 *   để hiển thị điều khiển nhạc trên Lock Screen & Notification Shade.
 * - Anti-lost (rung nhẹ + thông báo khi mất kết nối quá ngưỡng cấu hình).
 */
class AncsForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var preferencesRepo: AncsPreferencesRepository
    private lateinit var notificationHelper: AncsNotificationHelper
    private lateinit var bleManager: AncsBleManager
    private var mediaSession: MediaSession? = null

    @Volatile
    private var latestPrefs = AncsPreferencesSnapshot()

    @Volatile
    private var lastStatusText: String = "Đang chờ iPhone..."

    @Volatile
    private var lastDeviceName: String? = null

    @Volatile
    private var lastBatteryPercent: Int? = null

    @Volatile
    private var lastMediaState: AmsMediaState = AmsMediaState()

    private var wasConnectedOnce = false
    private var antiLostScheduled = false

    private val antiLostRunnable = Runnable {
        antiLostScheduled = false
        val runtime = AncsRuntimeState.state.value
        if (!latestPrefs.antiLostEnabled || !runtime.serviceRunning || !runtime.watchBluetoothEnabled) {
            return@Runnable
        }
        if (runtime.connectionStatus == BleConnectionStatus.CONNECTED) {
            return@Runnable
        }
        AncsRuntimeState.setAntiLostAlertActive(true)
        AncsRuntimeState.addLog("Anti-lost: mất kết nối quá ${latestPrefs.antiLostDelaySeconds}s")
        notificationHelper.vibrateAntiLost()
        notificationHelper.showAntiLostNotification(lastDeviceName, latestPrefs.antiLostDelaySeconds)
    }

    override fun onCreate() {
        super.onCreate()
        preferencesRepo = AncsPreferencesRepository(applicationContext)
        notificationHelper = AncsNotificationHelper(this)
        notificationHelper.ensureChannels()

        if (!hasAllRuntimePermissions(this)) {
            Log.w(TAG, "Thiếu quyền BLE/thông báo, dừng AncsForegroundService an toàn")
            AncsRuntimeState.addLog("Thiếu quyền BLE/thông báo, đã dừng dịch vụ")
            stopSelf()
            return
        }

        try {
            startForeground(
                AncsNotificationHelper.STATUS_NOTIFICATION_ID,
                notificationHelper.buildStatusNotification(buildStatusNotificationText(), latestPrefs.relayPaused),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } catch (e: SecurityException) {
            Log.w(TAG, "startForeground bị từ chối quyền: ${e.message}")
            AncsRuntimeState.addLog("Không đủ quyền chạy nền: ${e.message}")
            stopSelf()
            return
        }

        initMediaSession()
        AncsRuntimeState.setServiceRunning(true)

        bleManager = AncsBleManager(
            context = applicationContext,
            callbacks = bleCallbacks,
        )

        observePreferences()
        serviceScope.launch {
            latestPrefs = preferencesRepo.getSnapshot()
            bleManager.start()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!hasAllRuntimePermissions(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_MEDIA_COMMAND) {
            val cmdId = intent.getByteExtra(EXTRA_MEDIA_COMMAND_ID, INVALID_CMD)
            if (cmdId != INVALID_CMD && ::bleManager.isInitialized) {
                bleManager.sendMediaCommand(cmdId)
            }
            return START_STICKY
        }
        if (::bleManager.isInitialized) {
            bleManager.ensureActive()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?) = null

    override fun onDestroy() {
        cancelAntiLostAlert()
        notificationHelper.cancelAntiLostNotification()
        clearMediaSession()
        mediaSession?.release()
        mediaSession = null
        notificationHelper.release()
        if (::bleManager.isInitialized) {
            bleManager.stop()
        }
        AncsRuntimeState.setServiceRunning(false)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun initMediaSession() {
        val session = MediaSession(this, MEDIA_SESSION_TAG).apply {
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() {
                        if (::bleManager.isInitialized) bleManager.sendMediaCommand(AmsParser.CMD_PLAY)
                    }

                    override fun onPause() {
                        if (::bleManager.isInitialized) bleManager.sendMediaCommand(AmsParser.CMD_PAUSE)
                    }

                    override fun onSkipToNext() {
                        if (::bleManager.isInitialized) bleManager.sendMediaCommand(AmsParser.CMD_NEXT_TRACK)
                    }

                    override fun onSkipToPrevious() {
                        if (::bleManager.isInitialized) bleManager.sendMediaCommand(AmsParser.CMD_PREVIOUS_TRACK)
                    }

                    override fun onStop() {
                        if (::bleManager.isInitialized) bleManager.sendMediaCommand(AmsParser.CMD_PAUSE)
                    }
                },
                mainHandler,
            )
            setSessionActivity(createLaunchPendingIntent())
            isActive = false
        }
        mediaSession = session
    }

    private fun createLaunchPendingIntent(): PendingIntent {
        val intent = Intent(this, com.example.wearancs.ui.MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /**
     * Đồng bộ metadata, trạng thái playing/paused, artwork và notification MediaStyle
     * để Lock Screen & Notification Shade trên Wear OS luôn hiện nút điều khiển đúng.
     */
    private fun syncMediaSession(media: AmsMediaState) {
        lastMediaState = media
        val session = mediaSession ?: return
        val connected = AncsRuntimeState.state.value.connectionStatus == BleConnectionStatus.CONNECTED
        val shouldShow = connected && (media.available || media.title.isNotBlank() || media.isPlaying)
        if (!shouldShow) {
            clearMediaSession()
            return
        }

        val title = media.title.ifBlank { "Nhạc trên ${lastDeviceName ?: "iPhone"}" }
        val artist = media.artist.ifBlank { lastDeviceName ?: "iPhone" }
        val artwork = notificationHelper.getFallbackArtwork()
        val metadata = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, artist)
            .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artwork)
            .putBitmap(MediaMetadata.METADATA_KEY_ART, artwork)
            .putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, artwork)
            .build()
        session.setMetadata(metadata)

        val playbackState = PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_STOP,
            )
            .setState(
                if (media.isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                if (media.isPlaying) 1f else 0f,
                SystemClock.elapsedRealtime(),
            )
            .build()
        session.setPlaybackState(playbackState)
        session.isActive = true

        notificationHelper.showMediaNotification(
            sessionToken = session.sessionToken,
            media = media,
            deviceName = lastDeviceName,
            prevIntent = createMediaActionPendingIntent(REQ_PREV, AmsParser.CMD_PREVIOUS_TRACK),
            playPauseIntent = createMediaActionPendingIntent(REQ_PLAY_PAUSE, AmsParser.CMD_TOGGLE_PLAY_PAUSE),
            nextIntent = createMediaActionPendingIntent(REQ_NEXT, AmsParser.CMD_NEXT_TRACK),
        )
    }

    private fun clearMediaSession() {
        val session = mediaSession
        if (session != null && session.isActive) {
            session.setPlaybackState(
                PlaybackState.Builder()
                    .setState(PlaybackState.STATE_STOPPED, 0L, 0f)
                    .build(),
            )
            session.isActive = false
        }
        notificationHelper.cancelMediaNotification()
    }

    private fun createMediaActionPendingIntent(requestCode: Int, commandId: Byte): PendingIntent {
        val intent = createMediaCommandIntent(this, commandId)
        return PendingIntent.getService(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun observePreferences() {
        serviceScope.launch {
            preferencesRepo.snapshotFlow.collect { snapshot ->
                val antiLostTurnedOff = latestPrefs.antiLostEnabled && !snapshot.antiLostEnabled
                latestPrefs = snapshot
                if (antiLostTurnedOff) {
                    cancelAntiLostAlert()
                }
            }
        }
        serviceScope.launch {
            preferencesRepo.snapshotFlow
                .map { it.relayPaused }
                .distinctUntilChanged()
                .collect { paused ->
                    notificationHelper.updateStatus(buildStatusNotificationText(), paused)
                }
        }
    }

    private fun buildStatusNotificationText(): String {
        val batterySuffix = lastBatteryPercent?.let { " · Pin $it%" }.orEmpty()
        return "$lastStatusText$batterySuffix"
    }

    private fun scheduleAntiLostIfNeeded() {
        if (!wasConnectedOnce || !latestPrefs.antiLostEnabled || antiLostScheduled) return
        val delayMs = latestPrefs.antiLostDelaySeconds.coerceAtLeast(5) * 1000L
        antiLostScheduled = true
        mainHandler.removeCallbacks(antiLostRunnable)
        mainHandler.postDelayed(antiLostRunnable, delayMs)
        AncsRuntimeState.addLog("Anti-lost: đếm ngược ${latestPrefs.antiLostDelaySeconds}s")
    }

    private fun cancelAntiLostAlert() {
        antiLostScheduled = false
        mainHandler.removeCallbacks(antiLostRunnable)
        AncsRuntimeState.setAntiLostAlertActive(false)
        notificationHelper.cancelAntiLostNotification()
    }

    private val bleCallbacks = object : AncsBleManager.Callbacks {
        override fun onStatusChanged(
            status: BleConnectionStatus,
            detail: String,
            deviceName: String?,
        ) {
            if (!deviceName.isNullOrBlank()) {
                lastDeviceName = deviceName
            }
            when (status) {
                BleConnectionStatus.CONNECTED -> {
                    wasConnectedOnce = true
                    cancelAntiLostAlert()
                }

                BleConnectionStatus.DISCONNECTED -> {
                    scheduleAntiLostIfNeeded()
                    clearMediaSession()
                }

                BleConnectionStatus.BLUETOOTH_OFF,
                BleConnectionStatus.STOPPED,
                -> {
                    cancelAntiLostAlert()
                    clearMediaSession()
                }

                else -> Unit
            }

            lastStatusText = if (!deviceName.isNullOrBlank() && status == BleConnectionStatus.CONNECTED) {
                "$deviceName · Sẵn sàng"
            } else {
                status.label
            }
            AncsRuntimeState.updateConnection(status, detail, deviceName)
            notificationHelper.updateStatus(buildStatusNotificationText(), latestPrefs.relayPaused)
            if (status == BleConnectionStatus.CONNECTED && lastMediaState.available) {
                syncMediaSession(lastMediaState)
            }
        }

        override fun onWatchBluetoothStateChanged(enabled: Boolean) {
            AncsRuntimeState.setWatchBluetoothEnabled(enabled)
            if (!enabled) {
                cancelAntiLostAlert()
                clearMediaSession()
            }
        }

        override fun onDeviceBondedAddress(address: String) {
            serviceScope.launch {
                preferencesRepo.setLastDeviceAddress(address)
            }
        }

        override fun onAppDisplayNameResolved(appId: String, displayName: String) {
            serviceScope.launch {
                preferencesRepo.recordDiscoveredApp(appId, displayName)
            }
        }

        override fun onNotificationReady(
            details: AncsNotificationDetails,
            appDisplayName: String,
            meta: NotificationMeta,
        ) {
            serviceScope.launch {
                preferencesRepo.recordDiscoveredApp(details.appId, appDisplayName)
            }

            if (latestPrefs.relayPaused) {
                AncsRuntimeState.incrementFiltered()
                AncsRuntimeState.addLog("Tạm dừng, bỏ qua [$appDisplayName]")
                return
            }

            val filterEntry = latestPrefs.appFilters.firstOrNull { it.appId == details.appId }
            val isAppEnabled = filterEntry?.enabled ?: true
            if (!isAppEnabled) {
                AncsRuntimeState.incrementFiltered()
                AncsRuntimeState.addLog("Đã lọc [$appDisplayName]")
                return
            }

            AncsRuntimeState.markNotificationDisplayed(details.uid)
            ComplicationUpdater.requestUnreadUpdate(applicationContext)
            AncsRuntimeState.addLog("Nhận [$appDisplayName]: ${details.title.ifBlank { details.message.take(24) }}")
            notificationHelper.showForwardedNotification(details, appDisplayName, meta)
        }

        override fun onNotificationRemoved(uid: Int) {
            AncsRuntimeState.markNotificationRemoved(uid)
            ComplicationUpdater.requestUnreadUpdate(applicationContext)
            notificationHelper.cancel(uid)
        }

        override fun onIphoneBatteryChanged(percent: Int?) {
            lastBatteryPercent = percent
            AncsRuntimeState.setIphoneBatteryPercent(percent)
            ComplicationUpdater.requestBatteryUpdate(applicationContext)
            notificationHelper.updateStatus(buildStatusNotificationText(), latestPrefs.relayPaused)
        }

        override fun onMediaStateChanged(media: AmsMediaState) {
            AncsRuntimeState.updateMediaState(media)
            syncMediaSession(media)
        }

        override fun getLastDeviceAddress(): String? = latestPrefs.lastDeviceAddress

        override fun lookupCachedAppName(appId: String): String? {
            return latestPrefs.appFilters
                .firstOrNull { it.appId == appId }
                ?.displayName
                ?.takeIf { it.isNotBlank() && it != appId }
        }
    }

    companion object {
        private const val TAG = "AncsBridge"
        private const val MEDIA_SESSION_TAG = "WearAncsMediaSession"
        private const val INVALID_CMD: Byte = -1
        private const val REQ_PREV = 201
        private const val REQ_PLAY_PAUSE = 202
        private const val REQ_NEXT = 203

        const val ACTION_MEDIA_COMMAND = "com.example.wearancs.action.MEDIA_COMMAND"
        const val EXTRA_MEDIA_COMMAND_ID = "extra_media_command_id"

        fun createMediaCommandIntent(context: Context, commandId: Byte): Intent {
            return Intent(context, AncsForegroundService::class.java).apply {
                action = ACTION_MEDIA_COMMAND
                putExtra(EXTRA_MEDIA_COMMAND_ID, commandId)
            }
        }

        /**
         * Danh sách quyền runtime cần xin tùy theo phiên bản Android (API 30 -> API 37).
         */
        fun requiredRuntimePermissions(): Array<String> = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }.toTypedArray()

        fun hasAllRuntimePermissions(context: Context): Boolean =
            requiredRuntimePermissions().all { perm ->
                context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
            }
    }
}
