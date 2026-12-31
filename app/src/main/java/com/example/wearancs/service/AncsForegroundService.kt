package com.example.wearancs.service

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import com.example.wearancs.ble.AncsBleManager
import com.example.wearancs.data.AncsPreferencesRepository
import com.example.wearancs.data.AncsPreferencesSnapshot
import com.example.wearancs.data.AncsRuntimeState
import com.example.wearancs.data.BleConnectionStatus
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
 * Foreground Service loại `connectedDevice` giữ kết nối GATT/ANCS chạy bền bỉ kể cả khi tắt màn hình.
 * Đồng bộ cấu hình lọc theo từng ứng dụng và trạng thái tạm dừng relay trực tiếp từ DataStore.
 */
class AncsForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var preferencesRepo: AncsPreferencesRepository
    private lateinit var notificationHelper: AncsNotificationHelper
    private lateinit var bleManager: AncsBleManager

    @Volatile
    private var latestPrefs = AncsPreferencesSnapshot()

    @Volatile
    private var lastStatusText: String = "Đang chờ iPhone..."

    override fun onCreate() {
        super.onCreate()
        preferencesRepo = AncsPreferencesRepository(applicationContext)
        notificationHelper = AncsNotificationHelper(this)
        notificationHelper.ensureChannels()

        startForeground(
            AncsNotificationHelper.STATUS_NOTIFICATION_ID,
            notificationHelper.buildStatusNotification(lastStatusText, latestPrefs.relayPaused),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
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
        if (::bleManager.isInitialized) {
            bleManager.ensureActive()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?) = null

    override fun onDestroy() {
        if (::bleManager.isInitialized) {
            bleManager.stop()
        }
        AncsRuntimeState.setServiceRunning(false)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun observePreferences() {
        serviceScope.launch {
            preferencesRepo.snapshotFlow.collect { snapshot ->
                latestPrefs = snapshot
            }
        }
        serviceScope.launch {
            preferencesRepo.snapshotFlow
                .map { it.relayPaused }
                .distinctUntilChanged()
                .collect { paused ->
                    notificationHelper.updateStatus(lastStatusText, paused)
                }
        }
    }

    private val bleCallbacks = object : AncsBleManager.Callbacks {
        override fun onStatusChanged(
            status: BleConnectionStatus,
            detail: String,
            deviceName: String?,
        ) {
            lastStatusText = if (!deviceName.isNullOrBlank() && status == BleConnectionStatus.CONNECTED) {
                "$deviceName · Sẵn sàng"
            } else {
                status.label
            }
            AncsRuntimeState.updateConnection(status, detail, deviceName)
            notificationHelper.updateStatus(lastStatusText, latestPrefs.relayPaused)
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
            // Tự động ghi nhận AppIdentifier vào DataStore để hiển thị Switch bật/tắt trên đồng hồ.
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

            AncsRuntimeState.incrementReceived()
            AncsRuntimeState.addLog("Nhận [$appDisplayName]: ${details.title.ifBlank { details.message.take(24) }}")
            notificationHelper.showForwardedNotification(details, appDisplayName, meta)
        }

        override fun onNotificationRemoved(uid: Int) {
            notificationHelper.cancel(uid)
        }

        override fun getLastDeviceAddress(): String? = latestPrefs.lastDeviceAddress

        override fun lookupCachedAppName(appId: String): String? {
            return latestPrefs.appFilters
                .firstOrNull { it.appId == appId }
                ?.displayName
                ?.takeIf { it.isNotBlank() && it != appId }
        }
    }
}
