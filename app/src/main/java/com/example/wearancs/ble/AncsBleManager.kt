package com.example.wearancs.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import com.example.wearancs.data.AncsRuntimeState
import com.example.wearancs.data.BleConnectionStatus
import com.example.wearancs.parser.AmsEntityUpdate
import com.example.wearancs.parser.AmsMediaState
import com.example.wearancs.parser.AmsParser
import com.example.wearancs.parser.AncsAppAttributes
import com.example.wearancs.parser.AncsNotificationDetails
import com.example.wearancs.parser.AncsNotificationEvent
import com.example.wearancs.parser.AncsParseResult
import com.example.wearancs.parser.AncsParser
import com.example.wearancs.parser.KnownIosApps
import com.example.wearancs.parser.NotificationDeduplicator
import com.example.wearancs.parser.NotificationMeta
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap

/**
 * Quản lý toàn bộ tầng BLE ANCS:
 * - Quảng bá BLE kèm ANCS Service Solicitation UUID để iPhone tìm thấy và kết nối vào đồng hồ.
 * - Giữ GATT Server mở (KHÔNG tạo dịch vụ ANCS giả trên Watch).
 * - GATT Client hỗ trợ `autoConnect` cho thiết bị đã ghép đôi + reconnect exponential backoff.
 * - Kích hoạt ghép đôi SMP bằng CCCD-first (Data Source trước, Notification Source sau, xác minh Control Point),
 *   kèm reset trạng thái sau khi `BOND_BONDED` và watchdog 4s.
 * - Mọi callback BLE (Binder thread) được chuyển về `mainHandler` để loại bỏ hoàn toàn race condition.
 * - Hàng đợi GATT tuần tự, gom gói Data Source có giới hạn kích thước, gọi GetNotificationAttributes
 *   (AppIdentifier/Title/Subtitle/Message) và GetAppAttributes (DisplayName), khử trùng lặp theo NotificationUID.
 * - Tương thích API 30 (Wear OS 3.0) đến API 37, không dùng API deprecated trên Android 14/15/16.
 */
@SuppressLint("MissingPermission")
class AncsBleManager(
    private val context: Context,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun onStatusChanged(status: BleConnectionStatus, detail: String, deviceName: String?)
        fun onWatchBluetoothStateChanged(enabled: Boolean)
        fun onDeviceBondedAddress(address: String)
        fun onAppDisplayNameResolved(appId: String, displayName: String)
        fun onNotificationReady(
            details: AncsNotificationDetails,
            appDisplayName: String,
            meta: NotificationMeta,
        )
        fun onNotificationRemoved(uid: Int)
        fun onIphoneBatteryChanged(percent: Int?)
        fun onMediaStateChanged(media: AmsMediaState)
        fun getLastDeviceAddress(): String?
        fun lookupCachedAppName(appId: String): String?
    }

    private data class PendingNotification(
        val details: AncsNotificationDetails,
        val meta: NotificationMeta,
    )

    private enum class RequestKind { NONE, NOTIF_ATTRS, APP_ATTRS }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bluetoothManager = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private val deduplicator = NotificationDeduplicator(maxEntries = 256)
    private val runtimeAppNameCache = ConcurrentHashMap<String, String>()
    private val notifMetaByUid = HashMap<Int, NotificationMeta>()
    private val heldByAppId = HashMap<String, MutableList<PendingNotification>>()
    private val pendingUids = ArrayDeque<ByteArray>()
    private val pendingAppIds = ArrayDeque<String>()
    private val requestedAppIds = HashSet<String>()

    private var started = false
    private var gattServer: BluetoothGattServer? = null
    private var gatt: BluetoothGatt? = null
    private var targetDevice: BluetoothDevice? = null
    private var isAdvertising = false
    private var advertisingStarting = false
    private var ancsSubscribed = false
    private var ancsSubscribing = false
    private var extrasSubscribed = false
    private var retrySubscribeCount = 0
    private var reconnectAttempt = 0
    private var isConnected = false
    private var mediaState = AmsMediaState()
    private var pendingTruncatedAttr: Pair<Int, Int>? = null
    private val pendingTruncatedQueue = ArrayDeque<Pair<Int, Int>>()

    // ---- Pin đồng hồ & Dữ liệu sức khỏe gửi lên iPhone via BLE GATT ----
    private var watchBatteryPercent = 100
    private var watchHeartRate = 72
    private var watchStepCount = 0

    private val watchBatteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_BATTERY_CHANGED) {
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) {
                    val percent = (level * 100 / scale).coerceIn(0, 100)
                    if (watchBatteryPercent != percent) {
                        watchBatteryPercent = percent
                        AncsRuntimeState.setWatchBatteryPercent(percent)
                        notifyGattWatchBattery(percent)
                    }
                }
            }
        }
    }

    private val sensorManager by lazy { context.getSystemService(SensorManager::class.java) }

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_HEART_RATE -> {
                    val bpm = event.values.firstOrNull()?.toInt()?.coerceAtLeast(0) ?: return
                    if (bpm > 0 && watchHeartRate != bpm) {
                        watchHeartRate = bpm
                        AncsRuntimeState.setWatchHeartRate(bpm)
                        notifyGattWatchHeartRate(bpm)
                    }
                }
                Sensor.TYPE_STEP_COUNTER -> {
                    val steps = event.values.firstOrNull()?.toInt()?.coerceAtLeast(0) ?: return
                    if (steps > 0 && watchStepCount != steps) {
                        watchStepCount = steps
                        AncsRuntimeState.setWatchStepCount(steps)
                        notifyGattWatchSteps(steps)
                    }
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    // ---- Hàng đợi thao tác GATT tuần tự (chạy trên mainHandler) ----
    private val ops = ArrayDeque<() -> Boolean>()
    private var busy = false

    private fun enqueue(op: () -> Boolean) {
        ops.addLast(op)
        if (!busy) nextOp()
    }

    private fun clearOps() {
        ops.clear()
        busy = false
    }

    private fun nextOp() {
        val op = if (ops.isNotEmpty()) ops.removeFirst() else null
        if (op == null) {
            busy = false
            return
        }
        busy = true
        mainHandler.post {
            val initiated = try {
                op()
            } catch (e: Exception) {
                log("Lỗi GATT op: ${e.message}")
                false
            }
            if (!initiated) {
                log("Không khởi tạo được GATT op")
                nextOp()
            }
        }
    }

    // ---- Trạng thái yêu cầu Control Point / Data Source ----
    private var requestKind = RequestKind.NONE
    private var currentAppIdReq: String? = null
    private val dataBuffer = ByteArrayOutputStream()

    private val dataTimeout = Runnable {
        log("Data Source timeout ($requestKind, ${dataBuffer.size()}B)")
        if (requestKind == RequestKind.APP_ATTRS) {
            currentAppIdReq?.let { flushHeldNotifications(it, KnownIosApps.formatFallback(it)) }
        }
        finishRequest()
    }

    private val subscribeWatchdog = Runnable {
        val g = gatt
        if (g != null && safeBondState(g.device) == BluetoothDevice.BOND_BONDED && !ancsSubscribed) {
            val svc = g.getService(AncsUuids.ANCS_SERVICE)
            if (svc != null && retrySubscribeCount < MAX_SUBSCRIBE_RETRIES) {
                retrySubscribeCount++
                log("Watchdog: thử đăng ký lại CCCD lần $retrySubscribeCount")
                ancsSubscribing = false
                clearOps()
                subscribeAncs(g, svc)
            }
        }
    }

    private val reconnectRunnable = Runnable {
        if (!started) return@Runnable
        val bt = adapter ?: return@Runnable
        if (!bt.isEnabled || isConnected) return@Runnable
        val dev = targetDevice ?: findSavedBondedIphone(bt)
        if (dev != null && safeBondState(dev) == BluetoothDevice.BOND_BONDED) {
            if (gatt == null) {
                log("Reconnect (autoConnect=true, backoff #$reconnectAttempt) tới ${safeName(dev) ?: dev.address}")
                targetDevice = dev
                connectClient(dev, autoConnect = true)
            }
        } else {
            startAdvertising(forceRestart = false)
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                        BluetoothAdapter.STATE_OFF,
                        BluetoothAdapter.STATE_TURNING_OFF,
                        -> {
                            callbacks.onWatchBluetoothStateChanged(false)
                            log("Bluetooth tắt -> tạm dừng ANCS/BAS/AMS")
                            stopBluetoothStack()
                            emitStatus(BleConnectionStatus.BLUETOOTH_OFF, "Bluetooth đang tắt, chờ bật lại")
                        }

                        BluetoothAdapter.STATE_ON -> {
                            callbacks.onWatchBluetoothStateChanged(true)
                            log("Bluetooth bật lại -> khởi động lại ANCS/BAS/AMS")
                            reconnectAttempt = 0
                            mainHandler.postDelayed({
                                if (started) startBluetoothStack()
                            }, 800L)
                        }
                    }
                }

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val dev = getParcelableDevice(intent) ?: return
                    val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                    val prevState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
                    log("Bond: ${dev.address} ($prevState -> $state)")
                    when (state) {
                        BluetoothDevice.BOND_BONDING -> {
                            emitStatus(
                                BleConnectionStatus.BONDING,
                                "Hãy bấm Ghép đôi trên iPhone và đồng hồ",
                                safeName(dev),
                            )
                        }

                        BluetoothDevice.BOND_BONDED -> {
                            emitStatus(
                                BleConnectionStatus.SUBSCRIBING,
                                "Đã ghép đôi, đang đăng ký ANCS...",
                                safeName(dev),
                            )
                            targetDevice = dev
                            retrySubscribeCount = 0
                            reconnectAttempt = 0
                            mainHandler.removeCallbacks(subscribeWatchdog)
                            ancsSubscribed = false
                            ancsSubscribing = false
                            clearOps()
                            mainHandler.postDelayed({
                                if (!started) return@postDelayed
                                val curGatt = gatt
                                if (curGatt != null) {
                                    val svc = curGatt.getService(AncsUuids.ANCS_SERVICE)
                                    if (svc != null) {
                                        subscribeAncs(curGatt, svc)
                                    } else {
                                        curGatt.discoverServices()
                                    }
                                } else {
                                    connectClient(dev, autoConnect = false)
                                }
                            }, 800L)
                        }

                        BluetoothDevice.BOND_NONE -> {
                            if (prevState == BluetoothDevice.BOND_BONDING) {
                                emitStatus(
                                    BleConnectionStatus.DISCONNECTED,
                                    "Ghép đôi thất bại. Quên thiết bị trên iPhone rồi thử lại.",
                                    safeName(dev),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fun start() {
        if (started) {
            ensureActive()
            return
        }
        started = true
        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        registerReceiverCompat(btReceiver, filter)

        val btEnabled = adapter?.isEnabled == true
        callbacks.onWatchBluetoothStateChanged(btEnabled)
        if (btEnabled) {
            startBluetoothStack()
        } else {
            emitStatus(BleConnectionStatus.BLUETOOTH_OFF, "Bluetooth đang tắt, sẽ tự kết nối khi bật")
        }
    }

    /**
     * Gửi lệnh điều khiển Media (Play/Pause/Next/Prev/Volume) qua chung phiên GATT của ANCS.
     */
    fun sendMediaCommand(commandId: Byte): Boolean {
        val g = gatt ?: return false
        if (!isConnected) return false
        val remoteCmd = g.getService(AncsUuids.AMS_SERVICE)
            ?.getCharacteristic(AncsUuids.AMS_REMOTE_COMMAND)
            ?: run {
                log("AMS Remote Command chưa sẵn sàng")
                return false
            }
        enqueue {
            val ok = writeCharacteristicCompat(
                g,
                remoteCmd,
                byteArrayOf(commandId),
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            )
            log("AMS cmd=${commandId.toInt() and 0xFF} -> $ok")
            ok
        }
        return true
    }

    fun ensureActive() {
        if (!started || adapter?.isEnabled != true) return
        if (gattServer == null) {
            startBluetoothStack()
            return
        }
        startAdvertising(forceRestart = false)
        val curGatt = gatt
        if (curGatt == null) {
            tryAttachConnectedIphone()
        } else if (isConnected && !ancsSubscribed && !ancsSubscribing) {
            val svc = curGatt.getService(AncsUuids.ANCS_SERVICE)
            if (svc != null) {
                log("Đăng ký lại ANCS...")
                clearOps()
                subscribeAncs(curGatt, svc)
            } else {
                curGatt.discoverServices()
            }
        }
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { context.unregisterReceiver(btReceiver) }
        stopBluetoothStack()
        mainHandler.removeCallbacksAndMessages(null)
        deduplicator.clear()
        emitStatus(BleConnectionStatus.STOPPED, "Đã dừng ANCS")
    }

    private fun startBluetoothStack() {
        val bm = bluetoothManager ?: return
        try {
            if (gattServer == null) {
                gattServer = bm.openGattServer(context, serverCallback)
                gattServer?.let { setupWatchGattServices(it) }
            }
        } catch (e: SecurityException) {
            emitStatus(BleConnectionStatus.DISCONNECTED, "Thiếu quyền Bluetooth: ${e.message}")
            return
        }
        registerWatchSensorsAndBattery()
        startAdvertising(forceRestart = false)
        tryAttachConnectedIphone()
    }

    private fun stopBluetoothStack() {
        unregisterWatchSensorsAndBattery()
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(subscribeWatchdog)
        mainHandler.removeCallbacks(dataTimeout)
        if (isAdvertising) {
            runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback) }
            isAdvertising = false
        }
        advertisingStarting = false
        isConnected = false
        ancsSubscribed = false
        ancsSubscribing = false
        extrasSubscribed = false
        clearOps()
        clearPendingQueues()
        callbacks.onIphoneBatteryChanged(null)
        resetMediaState()
        runCatching { gatt?.close() }
        gatt = null
        runCatching { gattServer?.close() }
        gattServer = null
    }

    private fun resetMediaState() {
        mediaState = AmsMediaState()
        pendingTruncatedAttr = null
        pendingTruncatedQueue.clear()
        callbacks.onMediaStateChanged(mediaState)
    }

    private fun clearPendingQueues() {
        pendingUids.clear()
        pendingAppIds.clear()
        requestedAppIds.clear()
        heldByAppId.clear()
        notifMetaByUid.clear()
        pendingTruncatedAttr = null
        pendingTruncatedQueue.clear()
        requestKind = RequestKind.NONE
        currentAppIdReq = null
        dataBuffer.reset()
    }

    private fun scheduleReconnect() {
        mainHandler.removeCallbacks(reconnectRunnable)
        if (!started || adapter?.isEnabled != true) return
        val delayMs = BACKOFF_STEPS_MS[reconnectAttempt.coerceAtMost(BACKOFF_STEPS_MS.lastIndex)]
        reconnectAttempt++
        log("Lên lịch kết nối lại sau ${delayMs / 1000}s")
        mainHandler.postDelayed(reconnectRunnable, delayMs)
    }

    private fun findSavedBondedIphone(bt: BluetoothAdapter): BluetoothDevice? {
        val lastAddr = callbacks.getLastDeviceAddress() ?: return null
        return runCatching {
            bt.bondedDevices.firstOrNull { it.address.equals(lastAddr, ignoreCase = true) }
        }.getOrNull()
    }

    private fun tryAttachConnectedIphone() {
        val bm = bluetoothManager ?: return
        val connected = runCatching {
            bm.getConnectedDevices(BluetoothProfile.GATT) +
                bm.getConnectedDevices(BluetoothProfile.GATT_SERVER)
        }.getOrDefault(emptyList())

        val dev = connected.firstOrNull { safeBondState(it) == BluetoothDevice.BOND_BONDED }
            ?: connected.firstOrNull()
            ?: adapter?.let { findSavedBondedIphone(it) }

        if (dev != null) {
            val isAlreadyConnected = connected.any { it.address == dev.address }
            val useAutoConnect = safeBondState(dev) == BluetoothDevice.BOND_BONDED && !isAlreadyConnected
            log("Gắn iPhone ${safeName(dev) ?: dev.address} (bond=${safeBondState(dev)}, autoConnect=$useAutoConnect)")
            targetDevice = dev
            connectClient(dev, autoConnect = useAutoConnect)
        } else {
            scheduleReconnect()
        }
    }

    // ---------------- Advertising ----------------
    private fun startAdvertising(forceRestart: Boolean) {
        val adv = adapter?.bluetoothLeAdvertiser
        if (adv == null) {
            emitStatus(BleConnectionStatus.WAITING, "Đồng hồ không hỗ trợ BLE Advertising")
            return
        }
        if (!forceRestart && (isAdvertising || advertisingStarting)) return

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    addServiceSolicitationUuid(ParcelUuid(AncsUuids.ANCS_SERVICE))
                } else {
                    log("API 30: bỏ qua Service Solicitation UUID (chỉ hỗ trợ từ API 31+)")
                }
            }
            .build()
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        if (isAdvertising) {
            runCatching { adv.stopAdvertising(advertiseCallback) }
            isAdvertising = false
        }
        advertisingStarting = true
        try {
            adv.startAdvertising(settings, data, scanResponse, advertiseCallback)
        } catch (e: SecurityException) {
            advertisingStarting = false
            emitStatus(BleConnectionStatus.DISCONNECTED, "Thiếu quyền quảng bá BLE: ${e.message}")
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            mainHandler.post {
                advertisingStarting = false
                isAdvertising = true
                if (!isConnected) {
                    val name = runCatching { adapter?.name }.getOrNull() ?: "Watch"
                    emitStatus(
                        BleConnectionStatus.WAITING,
                        "Mở Bluetooth iPhone bấm $name",
                    )
                }
            }
        }

        override fun onStartFailure(errorCode: Int) {
            mainHandler.post {
                advertisingStarting = false
                if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                    isAdvertising = true
                    return@post
                }
                isAdvertising = false
                log("Advertising lỗi: $errorCode")
                if (!isConnected) {
                    emitStatus(BleConnectionStatus.WAITING, "Advertising lỗi mã $errorCode")
                }
            }
        }
    }

    private fun setupWatchGattServices(server: BluetoothGattServer) {
        runCatching {
            val bSvc = BluetoothGattService(AncsUuids.BATTERY_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val bChar = BluetoothGattCharacteristic(
                AncsUuids.BATTERY_LEVEL,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ,
            )
            bChar.addDescriptor(
                BluetoothGattDescriptor(
                    AncsUuids.CCCD,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                ),
            )
            bSvc.addCharacteristic(bChar)
            server.addService(bSvc)
        }

        runCatching {
            val hrSvc = BluetoothGattService(AncsUuids.HEART_RATE_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val hrChar = BluetoothGattCharacteristic(
                AncsUuids.HEART_RATE_MEASUREMENT,
                BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                0,
            )
            hrChar.addDescriptor(
                BluetoothGattDescriptor(
                    AncsUuids.CCCD,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                ),
            )
            hrSvc.addCharacteristic(hrChar)
            server.addService(hrSvc)
        }

        runCatching {
            val fSvc = BluetoothGattService(AncsUuids.FITNESS_SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            val sChar = BluetoothGattCharacteristic(
                AncsUuids.STEP_COUNT_MEASUREMENT,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ,
            )
            sChar.addDescriptor(
                BluetoothGattDescriptor(
                    AncsUuids.CCCD,
                    BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
                ),
            )
            fSvc.addCharacteristic(sChar)
            server.addService(fSvc)
        }
    }

    private fun registerWatchSensorsAndBattery() {
        runCatching {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(watchBatteryReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                context.registerReceiver(watchBatteryReceiver, filter)
            }
        }
        val sm = sensorManager ?: return
        runCatching {
            sm.getDefaultSensor(Sensor.TYPE_HEART_RATE)?.let {
                sm.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_NORMAL)
            }
        }
        runCatching {
            sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)?.let {
                sm.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_NORMAL)
            }
        }
    }

    private fun unregisterWatchSensorsAndBattery() {
        runCatching { context.unregisterReceiver(watchBatteryReceiver) }
        runCatching { sensorManager?.unregisterListener(sensorListener) }
    }

    private fun notifyGattWatchBattery(percent: Int) {
        val server = gattServer ?: return
        val dev = targetDevice ?: return
        val svc = server.getService(AncsUuids.BATTERY_SERVICE) ?: return
        val char = svc.getCharacteristic(AncsUuids.BATTERY_LEVEL) ?: return
        char.value = byteArrayOf(percent.toByte())
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                server.notifyCharacteristicChanged(dev, char, false, byteArrayOf(percent.toByte()))
            } else {
                @Suppress("DEPRECATION")
                server.notifyCharacteristicChanged(dev, char, false)
            }
        }
    }

    private fun notifyGattWatchHeartRate(bpm: Int) {
        val server = gattServer ?: return
        val dev = targetDevice ?: return
        val svc = server.getService(AncsUuids.HEART_RATE_SERVICE) ?: return
        val char = svc.getCharacteristic(AncsUuids.HEART_RATE_MEASUREMENT) ?: return
        val data = byteArrayOf(0x00, bpm.toByte())
        char.value = data
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                server.notifyCharacteristicChanged(dev, char, false, data)
            } else {
                @Suppress("DEPRECATION")
                server.notifyCharacteristicChanged(dev, char, false)
            }
        }
    }

    private fun notifyGattWatchSteps(steps: Int) {
        val server = gattServer ?: return
        val dev = targetDevice ?: return
        val svc = server.getService(AncsUuids.FITNESS_SERVICE) ?: return
        val char = svc.getCharacteristic(AncsUuids.STEP_COUNT_MEASUREMENT) ?: return
        val data = byteArrayOf(
            (steps and 0xFF).toByte(),
            ((steps shr 8) and 0xFF).toByte(),
            ((steps shr 16) and 0xFF).toByte(),
            ((steps shr 24) and 0xFF).toByte(),
        )
        char.value = data
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                server.notifyCharacteristicChanged(dev, char, false, data)
            } else {
                @Suppress("DEPRECATION")
                server.notifyCharacteristicChanged(dev, char, false)
            }
        }
    }

    // ---------------- GATT Server ----------------
    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            mainHandler.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    log("iPhone kết nối GATT Server: ${device.address} (bond=${safeBondState(device)})")
                    targetDevice = device
                    mainHandler.postDelayed({
                        if (!started) return@postDelayed
                        if (gatt == null || gatt?.device?.address != device.address) {
                            connectClient(device, autoConnect = false)
                        }
                    }, 300L)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    log("iPhone ngắt GATT Server (status=$status)")
                }
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            mainHandler.post {
                val server = gattServer ?: return@post
                when (characteristic.uuid) {
                    AncsUuids.BATTERY_LEVEL -> {
                        val value = byteArrayOf(watchBatteryPercent.toByte())
                        server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                    }
                    AncsUuids.STEP_COUNT_MEASUREMENT -> {
                        val steps = watchStepCount
                        val value = byteArrayOf(
                            (steps and 0xFF).toByte(),
                            ((steps shr 8) and 0xFF).toByte(),
                            ((steps shr 16) and 0xFF).toByte(),
                            ((steps shr 24) and 0xFF).toByte(),
                        )
                        server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                    }
                    else -> {
                        server.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, 0, null)
                    }
                }
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            mainHandler.post {
                val server = gattServer ?: return@post
                if (descriptor.uuid == AncsUuids.CCCD) {
                    descriptor.value = value
                    if (responseNeeded) {
                        server.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                    }
                }
            }
        }
    }

    // ---------------- GATT Client ----------------
    private fun connectClient(device: BluetoothDevice, autoConnect: Boolean) {
        mainHandler.removeCallbacks(reconnectRunnable)
        emitStatus(
            BleConnectionStatus.CONNECTING,
            if (autoConnect) "Đang tự kết nối lại..." else "Đang kết nối ANCS...",
            safeName(device),
        )
        runCatching { gatt?.close() }
        gatt = null
        isConnected = false
        clearOps()
        ancsSubscribed = false
        ancsSubscribing = false
        retrySubscribeCount = 0
        try {
            // Overload 4 tham số bị đánh dấu deprecated từ API 37 (thay bằng BluetoothGattConnectionSettings),
            // nhưng bắt buộc để hỗ trợ Android 11/12/13/14/15/16 (minSdk = 30).
            @Suppress("DEPRECATION")
            gatt = device.connectGatt(context, autoConnect, clientCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            emitStatus(BleConnectionStatus.DISCONNECTED, "Thiếu quyền BLUETOOTH_CONNECT: ${e.message}")
        }
    }

    private fun createBondLe(device: BluetoothDevice): Boolean {
        return try {
            val method = device.javaClass.getMethod("createBond", Int::class.javaPrimitiveType)
            val ok = method.invoke(device, BluetoothDevice.TRANSPORT_LE) as? Boolean ?: false
            log("createBond(TRANSPORT_LE) = $ok")
            ok
        } catch (e: Exception) {
            log("createBond(LE) lỗi: ${e.message}, fallback createBond()")
            runCatching { device.createBond() }.getOrDefault(false)
        }
    }

    private fun subscribeAncs(g: BluetoothGatt, svc: BluetoothGattService) {
        if (ancsSubscribed || ancsSubscribing) {
            return
        }
        val dataChar = svc.getCharacteristic(AncsUuids.DATA_SOURCE)
        val notifChar = svc.getCharacteristic(AncsUuids.NOTIFICATION_SOURCE)
        val controlPoint = svc.getCharacteristic(AncsUuids.CONTROL_POINT)

        if (dataChar == null || notifChar == null || controlPoint == null) {
            log(
                "Thiếu đặc tính ANCS (data=${dataChar != null}, " +
                    "notif=${notifChar != null}, cp=${controlPoint != null})",
            )
            return
        }

        // Theo đặc tả Apple ANCS:
        // - Data Source & Notification Source có CCCD để bật notify.
        // - Control Point chỉ hỗ trợ WRITE (không có CCCD); đã xác minh tồn tại & quyền ghi tại đây.
        val cpWritable = (controlPoint.properties and
            (BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
        if (!cpWritable) {
            log("Cảnh báo: Control Point không có cờ WRITE")
        }

        ancsSubscribing = true
        emitStatus(
            BleConnectionStatus.SUBSCRIBING,
            "Đang đăng ký Data Source & Notification Source...",
            safeName(g.device),
        )
        mainHandler.removeCallbacks(subscribeWatchdog)
        mainHandler.postDelayed(subscribeWatchdog, SUBSCRIBE_WATCHDOG_MS)

        // Thứ tự chuẩn Apple ANCS: Data Source TRƯỚC, Notification Source SAU.
        // BAS & AMS được xếp hàng tiếp theo SAU khi ANCS hoàn tất để không xung đột ghép đôi SMP.
        enableNotify(g, dataChar)
        enableNotify(g, notifChar)
    }

    /**
     * Đăng ký Apple Battery Service (BAS) và Apple Media Service (AMS) ngay trên cùng 1 phiên GATT.
     */
    private fun subscribeBatteryAndMedia(g: BluetoothGatt) {
        if (extrasSubscribed) return
        extrasSubscribed = true

        // 1. Battery Service (BAS): đọc lần đầu + bật notify % pin iPhone
        val batteryChar = g.getService(AncsUuids.BATTERY_SERVICE)
            ?.getCharacteristic(AncsUuids.BATTERY_LEVEL)
        if (batteryChar != null) {
            enqueue {
                val ok = runCatching { g.readCharacteristic(batteryChar) }.getOrDefault(false)
                log("BAS đọc % pin -> $ok")
                ok
            }
            if ((batteryChar.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                enableNotify(g, batteryChar)
            }
        } else {
            log("Chưa thấy Battery Service (0x180F)")
        }

        // 2. Apple Media Service (AMS): bật notify Entity Update + đăng ký Player & Track
        val amsService = g.getService(AncsUuids.AMS_SERVICE)
        val entityUpdate = amsService?.getCharacteristic(AncsUuids.AMS_ENTITY_UPDATE)
        if (entityUpdate != null) {
            enableNotify(g, entityUpdate)
            enqueue {
                writeCharacteristicCompat(
                    g,
                    entityUpdate,
                    AmsParser.buildRegisterPlayerAttributesCommand(),
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                )
            }
            enqueue {
                writeCharacteristicCompat(
                    g,
                    entityUpdate,
                    AmsParser.buildRegisterTrackAttributesCommand(),
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
                )
            }
            mediaState = mediaState.copy(available = true)
            callbacks.onMediaStateChanged(mediaState)
            log("Đã xếp hàng đăng ký AMS")
        } else {
            log("Chưa thấy Apple Media Service (AMS)")
        }
    }

    private val clientCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            mainHandler.post {
                if (gatt != null && gatt !== g) {
                    runCatching { g.close() }
                    return@post
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    isConnected = true
                    reconnectAttempt = 0
                    mainHandler.removeCallbacks(reconnectRunnable)
                    log("GATT Client đã kết nối (status=$status)")
                    mainHandler.postDelayed({
                        if (gatt === g) runCatching { g.discoverServices() }
                    }, 600L)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    log("GATT Client ngắt kết nối (status=$status)")
                    isConnected = false
                    runCatching { g.close() }
                    if (gatt === g) gatt = null
                    clearOps()
                    ancsSubscribed = false
                    ancsSubscribing = false
                    extrasSubscribed = false
                    callbacks.onIphoneBatteryChanged(null)
                    resetMediaState()
                    mainHandler.removeCallbacks(subscribeWatchdog)
                    mainHandler.removeCallbacks(dataTimeout)
                    clearPendingQueues()
                    if (started && adapter?.isEnabled == true) {
                        startAdvertising(forceRestart = true)
                        scheduleReconnect()
                    }
                    emitStatus(
                        BleConnectionStatus.DISCONNECTED,
                        "Mất kết nối (status=$status), đang thử lại...",
                        safeName(g.device),
                    )
                }
            }
        }

        override fun onServiceChanged(g: BluetoothGatt) {
            mainHandler.post {
                if (gatt !== g) return@post
                log("iPhone thay đổi dịch vụ GATT -> khám phá lại")
                ancsSubscribed = false
                ancsSubscribing = false
                extrasSubscribed = false
                clearOps()
                mainHandler.postDelayed({
                    if (gatt === g) runCatching { g.discoverServices() }
                }, 300L)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            mainHandler.post {
                if (gatt !== g) return@post
                log("Services ($status): ${g.services.joinToString { it.uuid.toString().take(8) }}")
                val svc = g.getService(AncsUuids.ANCS_SERVICE)
                if (svc == null) {
                    if (safeBondState(g.device) != BluetoothDevice.BOND_BONDED) {
                        log("Chưa thấy ANCS & chưa bond -> gọi createBond(LE)")
                        createBondLe(g.device)
                        emitStatus(
                            BleConnectionStatus.BONDING,
                            "Kiểm tra popup Ghép đôi trên iPhone & đồng hồ",
                            safeName(g.device),
                        )
                    } else {
                        emitStatus(
                            BleConnectionStatus.DISCONNECTED,
                            "Bật 'Chia sẻ thông báo hệ thống' trên iPhone",
                            safeName(g.device),
                        )
                    }
                    return@post
                }
                if (safeBondState(g.device) == BluetoothDevice.BOND_BONDING) {
                    emitStatus(
                        BleConnectionStatus.BONDING,
                        "Đang ghép đôi... Kiểm tra popup trên hai thiết bị",
                        safeName(g.device),
                    )
                    return@post
                }
                subscribeAncs(g, svc)
            }
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            mainHandler.post {
                if (gatt !== g) return@post
                val shortUuid = descriptor.characteristic.uuid.toString().take(8)
                log("CCCD $shortUuid -> status=$status")
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    if (descriptor.characteristic.uuid == AncsUuids.NOTIFICATION_SOURCE) {
                        mainHandler.removeCallbacks(subscribeWatchdog)
                        ancsSubscribing = false
                        ancsSubscribed = true
                        retrySubscribeCount = 0
                        reconnectAttempt = 0
                        callbacks.onDeviceBondedAddress(g.device.address)
                        emitStatus(
                            BleConnectionStatus.CONNECTED,
                            "Sẵn sàng nhận thông báo iPhone",
                            safeName(g.device) ?: "iPhone",
                        )
                        // Mở rộng sang BAS & AMS sau khi ANCS CCCD đã được mã hóa & chấp thuận.
                        subscribeBatteryAndMedia(g)
                    }
                    nextOp()
                    return@post
                }

                mainHandler.removeCallbacks(subscribeWatchdog)
                ancsSubscribing = false
                ancsSubscribed = false
                clearOps()

                if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                    status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION ||
                    status == BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION
                ) {
                    when (safeBondState(g.device)) {
                        BluetoothDevice.BOND_NONE -> {
                            emitStatus(
                                BleConnectionStatus.BONDING,
                                "iOS yêu cầu xác thực, chờ popup...",
                                safeName(g.device),
                            )
                            mainHandler.postDelayed({
                                if (gatt === g && safeBondState(g.device) == BluetoothDevice.BOND_NONE) {
                                    createBondLe(g.device)
                                }
                            }, 1500L)
                        }

                        BluetoothDevice.BOND_BONDING -> {
                            emitStatus(
                                BleConnectionStatus.BONDING,
                                "Đang ghép đôi...",
                                safeName(g.device),
                            )
                        }

                        BluetoothDevice.BOND_BONDED -> {
                            if (retrySubscribeCount < 2) {
                                retrySubscribeCount++
                                log("Thử đăng ký ANCS lại lần $retrySubscribeCount sau 1.5s")
                                mainHandler.postDelayed({
                                    val svc = g.getService(AncsUuids.ANCS_SERVICE)
                                    if (gatt === g && svc != null) subscribeAncs(g, svc)
                                }, 1500L)
                            } else {
                                emitStatus(
                                    BleConnectionStatus.DISCONNECTED,
                                    "Lỗi mã hóa ($status). Quên Watch trên iPhone và ghép lại.",
                                    safeName(g.device),
                                )
                            }
                        }
                    }
                }
            }
        }

        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            mainHandler.post {
                if (gatt !== g) return@post
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    if (characteristic.uuid == AncsUuids.CONTROL_POINT) {
                        Log.w(TAG, "Control Point write failed status=$status")
                        log("Lỗi ghi Control Point status=$status")
                        if (requestKind == RequestKind.APP_ATTRS) {
                            currentAppIdReq?.let {
                                flushHeldNotifications(it, KnownIosApps.formatFallback(it))
                            }
                        }
                        finishRequest()
                    } else {
                        val shortUuid = characteristic.uuid.toString().take(8)
                        log("Lỗi ghi $shortUuid status=$status")
                        if (characteristic.uuid == AncsUuids.AMS_ENTITY_ATTRIBUTE) {
                            pendingTruncatedAttr = null
                            drainNextTruncatedAmsAttr()
                        }
                    }
                }
                nextOp()
            }
        }

        // API 33+ (Android 13/14/15/16/17)
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            val copy = value.copyOf()
            val uuid = characteristic.uuid
            mainHandler.post {
                if (gatt !== g) return@post
                handleCharacteristicRead(uuid, copy, status)
                nextOp()
            }
        }

        // API 30-32 (Wear OS 3.0 / Android 11-12)
        @Deprecated("Dùng overload 4 tham số trên API 33+")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            val copy = characteristic.value?.copyOf() ?: ByteArray(0)
            val uuid = characteristic.uuid
            mainHandler.post {
                if (gatt !== g) return@post
                handleCharacteristicRead(uuid, copy, status)
                nextOp()
            }
        }

        // API 33+ (Android 13/14/15/16/17)
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            val copy = value.copyOf()
            val uuid = characteristic.uuid
            mainHandler.post {
                if (gatt !== g) return@post
                dispatchCharacteristicChanged(g, uuid, copy)
            }
        }

        // API 30-32 (Wear OS 3.0 / Android 11-12)
        @Deprecated("Dùng overload 3 tham số trên API 33+")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
            val copy = characteristic.value?.copyOf() ?: return
            val uuid = characteristic.uuid
            mainHandler.post {
                if (gatt !== g) return@post
                dispatchCharacteristicChanged(g, uuid, copy)
            }
        }
    }

    private fun handleCharacteristicRead(uuid: java.util.UUID, data: ByteArray, status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS) {
            if (uuid == AncsUuids.AMS_ENTITY_ATTRIBUTE) {
                pendingTruncatedAttr = null
                drainNextTruncatedAmsAttr()
            }
            return
        }
        when (uuid) {
            AncsUuids.BATTERY_LEVEL -> {
                AmsParser.parseBatteryLevel(data)?.let { level ->
                    log("Pin iPhone: $level%")
                    callbacks.onIphoneBatteryChanged(level)
                }
            }

            AncsUuids.AMS_ENTITY_ATTRIBUTE -> {
                val target = pendingTruncatedAttr
                pendingTruncatedAttr = null
                if (target != null) {
                    val fullValue = String(data, Charsets.UTF_8)
                    val update = AmsEntityUpdate(
                        entityId = target.first,
                        attributeId = target.second,
                        flags = 0,
                        value = fullValue,
                    )
                    mediaState = AmsParser.applyEntityUpdate(mediaState, update)
                    callbacks.onMediaStateChanged(mediaState)
                }
                drainNextTruncatedAmsAttr()
            }
        }
    }

    private fun dispatchCharacteristicChanged(g: BluetoothGatt, uuid: java.util.UUID, data: ByteArray) {
        when (uuid) {
            AncsUuids.NOTIFICATION_SOURCE -> handleNotificationSource(g, data)
            AncsUuids.DATA_SOURCE -> handleDataSource(data)
            AncsUuids.BATTERY_LEVEL -> {
                AmsParser.parseBatteryLevel(data)?.let { level ->
                    callbacks.onIphoneBatteryChanged(level)
                }
            }

            AncsUuids.AMS_ENTITY_UPDATE -> {
                val update = AmsParser.parseEntityUpdate(data) ?: return
                mediaState = AmsParser.applyEntityUpdate(mediaState, update)
                callbacks.onMediaStateChanged(mediaState)
                if (update.isTruncated &&
                    (update.entityId == AmsParser.ENTITY_TRACK &&
                        (update.attributeId == AmsParser.TRACK_ATTR_TITLE ||
                            update.attributeId == AmsParser.TRACK_ATTR_ARTIST))
                ) {
                    val key = update.entityId to update.attributeId
                    if (pendingTruncatedAttr != key && !pendingTruncatedQueue.contains(key)) {
                        pendingTruncatedQueue.addLast(key)
                        drainNextTruncatedAmsAttr()
                    }
                }
            }
        }
    }

    private fun drainNextTruncatedAmsAttr() {
        if (pendingTruncatedAttr != null) return
        val g = gatt ?: return
        if (!isConnected) return
        val next = if (pendingTruncatedQueue.isNotEmpty()) pendingTruncatedQueue.removeFirst() else return
        val entityAttr = g.getService(AncsUuids.AMS_SERVICE)
            ?.getCharacteristic(AncsUuids.AMS_ENTITY_ATTRIBUTE)
            ?: return
        pendingTruncatedAttr = next
        enqueue {
            writeCharacteristicCompat(
                g,
                entityAttr,
                AmsParser.buildGetEntityAttributeCommand(next.first, next.second),
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            )
        }
        enqueue {
            runCatching { g.readCharacteristic(entityAttr) }.getOrDefault(false)
        }
    }

    private fun enableNotify(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        val shortUuid = characteristic.uuid.toString().take(8)
        enqueue {
            g.setCharacteristicNotification(characteristic, true)
            val descriptor = characteristic.getDescriptor(AncsUuids.CCCD)
            if (descriptor == null) {
                log("Thiếu CCCD cho $shortUuid")
                return@enqueue false
            }
            val ok = writeDescriptorCompat(
                g,
                descriptor,
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
            )
            log("Gửi CCCD $shortUuid -> $ok")
            ok
        }
    }

    // ---------------- Notification Source ----------------
    private fun handleNotificationSource(g: BluetoothGatt, payload: ByteArray) {
        val event = AncsParser.parseNotificationSource(payload) ?: return
        when (event.eventId) {
            AncsNotificationEvent.EVENT_ADDED,
            AncsNotificationEvent.EVENT_MODIFIED,
            -> {
                notifMetaByUid[event.uid] = NotificationMeta(
                    eventId = event.eventId,
                    eventFlags = event.eventFlags,
                    categoryId = event.categoryId,
                )
                pendingUids.addLast(event.uidBytes)
                sendNextRequest(g)
            }

            AncsNotificationEvent.EVENT_REMOVED -> {
                notifMetaByUid.remove(event.uid)
                deduplicator.markRemoved(event.uid)
                pendingUids.removeIf { AncsParser.readLeInt(it, 0) == event.uid }
                heldByAppId.values.forEach { list -> list.removeAll { it.details.uid == event.uid } }
                callbacks.onNotificationRemoved(event.uid)
            }
        }
    }

    private fun sendNextRequest(g: BluetoothGatt) {
        if (requestKind != RequestKind.NONE) return
        val cp = g.getService(AncsUuids.ANCS_SERVICE)?.getCharacteristic(AncsUuids.CONTROL_POINT)
            ?: return

        val nextAppId = if (pendingAppIds.isNotEmpty()) pendingAppIds.removeFirst() else null
        if (nextAppId != null) {
            requestKind = RequestKind.APP_ATTRS
            currentAppIdReq = nextAppId
            dataBuffer.reset()
            mainHandler.postDelayed(dataTimeout, APP_ATTR_TIMEOUT_MS)
            val cmd = AncsParser.buildGetAppAttributesCommand(nextAppId)
            writeControlPoint(g, cp, cmd)
            return
        }

        val uidBytes = if (pendingUids.isNotEmpty()) pendingUids.removeFirst() else return
        requestKind = RequestKind.NOTIF_ATTRS
        currentAppIdReq = null
        dataBuffer.reset()
        mainHandler.postDelayed(dataTimeout, NOTIF_ATTR_TIMEOUT_MS)
        val cmd = AncsParser.buildGetNotificationAttributesCommand(uidBytes)
        writeControlPoint(g, cp, cmd)
    }

    private fun writeControlPoint(
        g: BluetoothGatt,
        controlPoint: BluetoothGattCharacteristic,
        command: ByteArray,
    ) {
        enqueue {
            val ok = writeCharacteristicCompat(
                g,
                controlPoint,
                command,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            )
            if (!ok) {
                if (requestKind == RequestKind.APP_ATTRS) {
                    currentAppIdReq?.let {
                        flushHeldNotifications(it, KnownIosApps.formatFallback(it))
                    }
                }
                finishRequest()
            }
            ok
        }
    }

    private fun finishRequest() {
        mainHandler.removeCallbacks(dataTimeout)
        requestKind = RequestKind.NONE
        currentAppIdReq = null
        dataBuffer.reset()
        gatt?.let { if (isConnected && ancsSubscribed) sendNextRequest(it) }
    }

    // ---------------- Data Source ----------------
    private fun handleDataSource(chunk: ByteArray) {
        if (dataBuffer.size() + chunk.size > MAX_DATA_BUFFER_BYTES) {
            log("Data Source vượt giới hạn ${MAX_DATA_BUFFER_BYTES}B -> đặt lại")
            if (requestKind == RequestKind.APP_ATTRS) {
                currentAppIdReq?.let { flushHeldNotifications(it, KnownIosApps.formatFallback(it)) }
            }
            finishRequest()
            return
        }
        dataBuffer.write(chunk)
        val bytes = dataBuffer.toByteArray()
        if (bytes.isEmpty()) return

        when (bytes[0].toInt() and 0xFF) {
            AncsParser.CMD_GET_NOTIFICATION_ATTRIBUTES -> {
                when (val result = AncsParser.parseNotificationAttributes(bytes)) {
                    AncsParseResult.NeedMoreData -> Unit
                    is AncsParseResult.Invalid -> {
                        log("Gói NotifAttr lỗi: ${result.reason}")
                        finishRequest()
                    }
                    is AncsParseResult.Complete -> onParsedNotification(result.value)
                }
            }

            AncsParser.CMD_GET_APP_ATTRIBUTES -> {
                when (val result = AncsParser.parseAppAttributes(bytes)) {
                    AncsParseResult.NeedMoreData -> Unit
                    is AncsParseResult.Invalid -> {
                        log("Gói AppAttr lỗi: ${result.reason}")
                        finishRequest()
                    }
                    is AncsParseResult.Complete -> onParsedAppAttributes(result.value)
                }
            }

            else -> finishRequest()
        }
    }

    private fun onParsedNotification(details: AncsNotificationDetails) {
        val meta = notifMetaByUid.remove(details.uid)
            ?: NotificationMeta(
                eventId = AncsNotificationEvent.EVENT_ADDED,
                eventFlags = 0,
                categoryId = AncsNotificationEvent.CATEGORY_OTHER,
            )
        finishRequest()

        if (!deduplicator.shouldProcess(details, meta.eventId)) {
            AncsRuntimeState.incrementDuplicateDropped()
            log("Bỏ qua trùng UID=${details.uid}")
            return
        }

        val resolvedName = resolveCachedAppName(details.appId)
        if (resolvedName != null) {
            callbacks.onNotificationReady(details, resolvedName, meta)
        } else {
            heldByAppId.getOrPut(details.appId) { mutableListOf() }
                .add(PendingNotification(details, meta))
            if (requestedAppIds.add(details.appId)) {
                pendingAppIds.addLast(details.appId)
                gatt?.let { sendNextRequest(it) }
            }
        }
    }

    private fun onParsedAppAttributes(attrs: AncsAppAttributes) {
        val finalName = attrs.displayName.ifBlank { KnownIosApps.formatFallback(attrs.appId) }
        if (attrs.displayName.isNotBlank()) {
            runtimeAppNameCache[attrs.appId] = attrs.displayName
            callbacks.onAppDisplayNameResolved(attrs.appId, attrs.displayName)
            log("App: ${attrs.appId} -> ${attrs.displayName}")
        }
        flushHeldNotifications(attrs.appId, finalName)
        finishRequest()
    }

    private fun resolveCachedAppName(appId: String): String? {
        if (appId.isBlank()) return "iPhone"
        return runtimeAppNameCache[appId]
            ?: callbacks.lookupCachedAppName(appId)
            ?: KnownIosApps.lookup(appId)
    }

    private fun flushHeldNotifications(appId: String, resolvedName: String) {
        val list = heldByAppId.remove(appId) ?: return
        for (pending in list) {
            callbacks.onNotificationReady(pending.details, resolvedName, pending.meta)
        }
    }

    // ---------------- Compat helpers (API 30 -> 37) ----------------
    private fun registerReceiverCompat(receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
    }

    private fun getParcelableDevice(intent: Intent): BluetoothDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        }
    }

    private fun writeDescriptorCompat(
        g: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray,
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(descriptor)
        }
    }

    private fun writeCharacteristicCompat(
        g: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray,
        writeType: Int,
    ): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(characteristic, value, writeType) == BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.writeType = writeType
            @Suppress("DEPRECATION")
            characteristic.value = value
            @Suppress("DEPRECATION")
            g.writeCharacteristic(characteristic)
        }
    }

    private fun safeBondState(device: BluetoothDevice): Int =
        runCatching { device.bondState }.getOrDefault(BluetoothDevice.BOND_NONE)

    private fun safeName(device: BluetoothDevice): String? =
        runCatching { device.name }.getOrNull()

    private fun emitStatus(
        status: BleConnectionStatus,
        detail: String,
        deviceName: String? = targetDevice?.let { safeName(it) },
    ) {
        log("${status.label}: $detail")
        callbacks.onStatusChanged(status, detail, deviceName)
    }

    private fun log(msg: String) {
        Log.d(TAG, msg)
        AncsRuntimeState.addLog(msg)
    }

    companion object {
        private const val TAG = "AncsBridge"
        private const val MAX_SUBSCRIBE_RETRIES = 3
        private const val SUBSCRIBE_WATCHDOG_MS = 4000L
        private const val NOTIF_ATTR_TIMEOUT_MS = 5000L
        private const val APP_ATTR_TIMEOUT_MS = 3000L
        private const val MAX_DATA_BUFFER_BYTES = 4096
        private val BACKOFF_STEPS_MS = longArrayOf(3_000L, 6_000L, 12_000L, 24_000L, 48_000L, 60_000L)
    }
}
