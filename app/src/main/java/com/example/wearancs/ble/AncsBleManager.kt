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
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.util.Log
import com.example.wearancs.data.AncsRuntimeState
import com.example.wearancs.data.BleConnectionStatus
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
 * - Hàng đợi GATT tuần tự, gom gói Data Source, gọi GetNotificationAttributes (AppIdentifier/Title/Subtitle/Message)
 *   và GetAppAttributes (DisplayName), khử trùng lặp theo NotificationUID.
 */
@SuppressLint("MissingPermission")
class AncsBleManager(
    private val context: Context,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun onStatusChanged(status: BleConnectionStatus, detail: String, deviceName: String?)
        fun onDeviceBondedAddress(address: String)
        fun onAppDisplayNameResolved(appId: String, displayName: String)
        fun onNotificationReady(
            details: AncsNotificationDetails,
            appDisplayName: String,
            meta: NotificationMeta,
        )
        fun onNotificationRemoved(uid: Int)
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
    private val notifMetaByUid = ConcurrentHashMap<Int, NotificationMeta>()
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
    private var retrySubscribeCount = 0
    private var reconnectAttempt = 0
    private var isConnected = false

    // ---- Hàng đợi thao tác GATT tuần tự (non-blocking) ----
    private val ops = ArrayDeque<() -> Boolean>()
    private var busy = false

    @Synchronized
    private fun enqueue(op: () -> Boolean) {
        ops.addLast(op)
        if (!busy) nextOp()
    }

    @Synchronized
    private fun clearOps() {
        ops.clear()
        busy = false
    }

    @Synchronized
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
        if (g != null && g.device.bondState == BluetoothDevice.BOND_BONDED && !ancsSubscribed) {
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
        if (dev != null && dev.bondState == BluetoothDevice.BOND_BONDED) {
            if (gatt == null) {
                log("Reconnect (autoConnect=true, backoff #${reconnectAttempt}) tới ${dev.name ?: dev.address}")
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
                            log("Bluetooth tắt -> tạm dừng ANCS")
                            stopBluetoothStack()
                            emitStatus(BleConnectionStatus.BLUETOOTH_OFF, "Bluetooth đang tắt, chờ bật lại")
                        }

                        BluetoothAdapter.STATE_ON -> {
                            log("Bluetooth bật lại -> khởi động lại ANCS")
                            reconnectAttempt = 0
                            mainHandler.postDelayed({
                                if (started) startBluetoothStack()
                            }, 800L)
                        }
                    }
                }

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val dev = intent.getParcelableExtra(
                        BluetoothDevice.EXTRA_DEVICE,
                        BluetoothDevice::class.java,
                    ) ?: return
                    val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                    val prevState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
                    log("Bond: ${dev.address} ($prevState -> $state)")
                    when (state) {
                        BluetoothDevice.BOND_BONDING -> {
                            emitStatus(
                                BleConnectionStatus.BONDING,
                                "Hãy bấm Ghép đôi trên iPhone và đồng hồ",
                                dev.name,
                            )
                        }

                        BluetoothDevice.BOND_BONDED -> {
                            emitStatus(
                                BleConnectionStatus.SUBSCRIBING,
                                "Đã ghép đôi, đang đăng ký ANCS...",
                                dev.name,
                            )
                            targetDevice = dev
                            retrySubscribeCount = 0
                            reconnectAttempt = 0
                            mainHandler.removeCallbacks(subscribeWatchdog)
                            ancsSubscribed = false
                            ancsSubscribing = false
                            clearOps()
                            mainHandler.postDelayed({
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
                                    dev.name,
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
        context.registerReceiver(btReceiver, filter, Context.RECEIVER_EXPORTED)

        if (adapter?.isEnabled == true) {
            startBluetoothStack()
        } else {
            emitStatus(BleConnectionStatus.BLUETOOTH_OFF, "Bluetooth đang tắt, sẽ tự kết nối khi bật")
        }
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
        if (gattServer == null) {
            // Chỉ mở GATT Server để lắng nghe iPhone kết nối vào; không thêm dịch vụ ANCS giả.
            gattServer = bm.openGattServer(context, serverCallback)
        }
        startAdvertising(forceRestart = false)
        tryAttachConnectedIphone()
    }

    private fun stopBluetoothStack() {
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
        clearOps()
        pendingUids.clear()
        pendingAppIds.clear()
        heldByAppId.clear()
        notifMetaByUid.clear()
        requestKind = RequestKind.NONE
        currentAppIdReq = null
        dataBuffer.reset()
        runCatching { gatt?.close() }
        gatt = null
        runCatching { gattServer?.close() }
        gattServer = null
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
        return bt.bondedDevices.firstOrNull { it.address.equals(lastAddr, ignoreCase = true) }
    }

    private fun tryAttachConnectedIphone() {
        val bm = bluetoothManager ?: return
        val connected = bm.getConnectedDevices(BluetoothProfile.GATT) +
            bm.getConnectedDevices(BluetoothProfile.GATT_SERVER)
        val dev = connected.firstOrNull { it.bondState == BluetoothDevice.BOND_BONDED }
            ?: connected.firstOrNull()
            ?: adapter?.let { findSavedBondedIphone(it) }

        if (dev != null) {
            val isAlreadyConnected = connected.any { it.address == dev.address }
            val useAutoConnect = dev.bondState == BluetoothDevice.BOND_BONDED && !isAlreadyConnected
            log("Gắn iPhone ${dev.name ?: dev.address} (bond=${dev.bondState}, autoConnect=$useAutoConnect)")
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
            .addServiceSolicitationUuid(ParcelUuid(AncsUuids.ANCS_SERVICE))
            .build()
        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        if (isAdvertising) {
            runCatching { adv.stopAdvertising(advertiseCallback) }
            isAdvertising = false
        }
        advertisingStarting = true
        adv.startAdvertising(settings, data, scanResponse, advertiseCallback)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            advertisingStarting = false
            isAdvertising = true
            if (!isConnected) {
                val name = adapter?.name ?: "Watch"
                emitStatus(
                    BleConnectionStatus.WAITING,
                    "Mở Bluetooth iPhone bấm $name",
                )
            }
        }

        override fun onStartFailure(errorCode: Int) {
            advertisingStarting = false
            if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                isAdvertising = true
                return
            }
            isAdvertising = false
            log("Advertising lỗi: $errorCode")
            if (!isConnected) {
                emitStatus(BleConnectionStatus.WAITING, "Advertising lỗi mã $errorCode")
            }
        }
    }

    // ---------------- GATT Server ----------------
    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("iPhone kết nối GATT Server: ${device.address} (bond=${device.bondState})")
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

    // ---------------- GATT Client ----------------
    private fun connectClient(device: BluetoothDevice, autoConnect: Boolean) {
        mainHandler.removeCallbacks(reconnectRunnable)
        emitStatus(
            BleConnectionStatus.CONNECTING,
            if (autoConnect) "Đang tự kết nối lại..." else "Đang kết nối ANCS...",
            device.name,
        )
        runCatching { gatt?.close() }
        gatt = null
        isConnected = false
        clearOps()
        ancsSubscribed = false
        ancsSubscribing = false
        retrySubscribeCount = 0
        // Overload 4 tham số bị đánh dấu deprecated từ API 37 (thay bằng BluetoothGattConnectionSettings),
        // nhưng bắt buộc để hỗ trợ Android 13/14/15/16 (minSdk = 33).
        @Suppress("DEPRECATION")
        gatt = device.connectGatt(context, autoConnect, clientCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun createBondLe(device: BluetoothDevice): Boolean {
        return try {
            val method = device.javaClass.getMethod("createBond", Int::class.javaPrimitiveType)
            val ok = method.invoke(device, BluetoothDevice.TRANSPORT_LE) as? Boolean ?: false
            log("createBond(TRANSPORT_LE) = $ok")
            ok
        } catch (e: Exception) {
            log("createBond(LE) lỗi: ${e.message}, fallback createBond()")
            device.createBond()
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

        // Lưu ý theo đặc tả Apple ANCS:
        // - Data Source & Notification Source có CCCD để bật notify.
        // - Control Point chỉ hỗ trợ WRITE (không có CCCD); đã xác minh tồn tại & quyền ghi ở đây.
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
            g.device.name,
        )
        mainHandler.removeCallbacks(subscribeWatchdog)
        mainHandler.postDelayed(subscribeWatchdog, SUBSCRIBE_WATCHDOG_MS)

        // Thứ tự chuẩn Apple ANCS: Data Source TRƯỚC, Notification Source SAU.
        enableNotify(g, dataChar)
        enableNotify(g, notifChar)
    }

    private val clientCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                isConnected = true
                reconnectAttempt = 0
                mainHandler.removeCallbacks(reconnectRunnable)
                log("GATT Client đã kết nối (status=$status)")
                mainHandler.postDelayed({
                    if (gatt == g) g.discoverServices()
                }, 600L)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("GATT Client ngắt kết nối (status=$status)")
                isConnected = false
                g.close()
                if (gatt == g) gatt = null
                clearOps()
                ancsSubscribed = false
                ancsSubscribing = false
                mainHandler.removeCallbacks(subscribeWatchdog)
                mainHandler.post {
                    finishRequest()
                    pendingUids.clear()
                    pendingAppIds.clear()
                    heldByAppId.clear()
                    notifMetaByUid.clear()
                    if (started && adapter?.isEnabled == true) {
                        startAdvertising(forceRestart = true)
                        scheduleReconnect()
                    }
                }
                emitStatus(
                    BleConnectionStatus.DISCONNECTED,
                    "Mất kết nối (status=$status), đang thử lại...",
                    g.device.name,
                )
            }
        }

        override fun onServiceChanged(g: BluetoothGatt) {
            log("iPhone thay đổi dịch vụ GATT -> khám phá lại")
            ancsSubscribed = false
            ancsSubscribing = false
            mainHandler.postDelayed({
                if (gatt == g) g.discoverServices()
            }, 300L)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            log("Services ($status): ${g.services.joinToString { it.uuid.toString().take(8) }}")
            val svc = g.getService(AncsUuids.ANCS_SERVICE)
            if (svc == null) {
                if (g.device.bondState != BluetoothDevice.BOND_BONDED) {
                    log("Chưa thấy ANCS & chưa bond -> gọi createBond(LE)")
                    createBondLe(g.device)
                    emitStatus(
                        BleConnectionStatus.BONDING,
                        "Kiểm tra popup Ghép đôi trên iPhone & đồng hồ",
                        g.device.name,
                    )
                } else {
                    emitStatus(
                        BleConnectionStatus.DISCONNECTED,
                        "Bật 'Chia sẻ thông báo hệ thống' trên iPhone",
                        g.device.name,
                    )
                }
                return
            }
            if (g.device.bondState == BluetoothDevice.BOND_BONDING) {
                emitStatus(
                    BleConnectionStatus.BONDING,
                    "Đang ghép đôi... Kiểm tra popup trên hai thiết bị",
                    g.device.name,
                )
                return
            }
            subscribeAncs(g, svc)
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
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
                        g.device.name ?: "iPhone",
                    )
                }
                nextOp()
                return
            }

            mainHandler.removeCallbacks(subscribeWatchdog)
            ancsSubscribing = false
            ancsSubscribed = false
            clearOps()

            if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION ||
                status == BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION
            ) {
                when (g.device.bondState) {
                    BluetoothDevice.BOND_NONE -> {
                        emitStatus(
                            BleConnectionStatus.BONDING,
                            "iOS yêu cầu xác thực, chờ popup...",
                            g.device.name,
                        )
                        mainHandler.postDelayed({
                            if (gatt == g && g.device.bondState == BluetoothDevice.BOND_NONE) {
                                createBondLe(g.device)
                            }
                        }, 1500L)
                    }

                    BluetoothDevice.BOND_BONDING -> {
                        emitStatus(
                            BleConnectionStatus.BONDING,
                            "Đang ghép đôi...",
                            g.device.name,
                        )
                    }

                    BluetoothDevice.BOND_BONDED -> {
                        if (retrySubscribeCount < 2) {
                            retrySubscribeCount++
                            log("Thử đăng ký ANCS lại lần $retrySubscribeCount sau 1.5s")
                            mainHandler.postDelayed({
                                val svc = g.getService(AncsUuids.ANCS_SERVICE)
                                if (gatt == g && svc != null) subscribeAncs(g, svc)
                            }, 1500L)
                        } else {
                            emitStatus(
                                BleConnectionStatus.DISCONNECTED,
                                "Lỗi mã hóa ($status). Quên Watch trên iPhone và ghép lại.",
                                g.device.name,
                            )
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
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "Control Point write failed status=$status")
                log("Lỗi ghi Control Point status=$status")
                if (requestKind == RequestKind.APP_ATTRS) {
                    currentAppIdReq?.let {
                        flushHeldNotifications(it, KnownIosApps.formatFallback(it))
                    }
                }
                finishRequest()
            }
            nextOp()
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            val copy = value.copyOf()
            when (characteristic.uuid) {
                AncsUuids.NOTIFICATION_SOURCE -> mainHandler.post { handleNotificationSource(g, copy) }
                AncsUuids.DATA_SOURCE -> mainHandler.post { handleDataSource(copy) }
            }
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
            val ok = g.writeDescriptor(
                descriptor,
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
            ) == BluetoothStatusCodes.SUCCESS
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
            val ok = g.writeCharacteristic(
                controlPoint,
                command,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            ) == BluetoothStatusCodes.SUCCESS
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
                    is AncsParseResult.Complete -> {
                        onParsedNotification(result.value)
                    }
                }
            }

            AncsParser.CMD_GET_APP_ATTRIBUTES -> {
                when (val result = AncsParser.parseAppAttributes(bytes)) {
                    AncsParseResult.NeedMoreData -> Unit
                    is AncsParseResult.Invalid -> {
                        log("Gói AppAttr lỗi: ${result.reason}")
                        finishRequest()
                    }
                    is AncsParseResult.Complete -> {
                        onParsedAppAttributes(result.value)
                    }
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

    private fun emitStatus(
        status: BleConnectionStatus,
        detail: String,
        deviceName: String? = targetDevice?.name,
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
        private val BACKOFF_STEPS_MS = longArrayOf(3_000L, 6_000L, 12_000L, 24_000L, 48_000L, 60_000L)
    }
}
