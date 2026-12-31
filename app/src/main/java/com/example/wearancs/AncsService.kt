package com.example.wearancs

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.*
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.PowerManager
import android.util.Log
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Watch (Wear OS) = BLE peripheral (để iPhone kết nối vào) + GATT client tới ANCS của iPhone.
 */
@SuppressLint("MissingPermission")
class AncsService : Service() {

    companion object {
        private const val TAG = "AncsBridge"
        val ANCS: UUID = UUID.fromString("7905F431-B5CE-4E99-A40F-4B1E122D00D0")
        val NOTIF_SOURCE: UUID = UUID.fromString("9FBF120D-6301-42D9-8C58-25E699A21DBD")
        val CONTROL_POINT: UUID = UUID.fromString("69D1D8F3-45E1-49A8-9821-9BBDFDAAD9D9")
        val DATA_SOURCE: UUID = UUID.fromString("22EAC6E9-24D6-4BB5-BE44-B36ACE7C7BFB")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        const val PREFS = "ancs_prefs"
        const val KEY_ENABLED = "enabled"
        private const val KEY_LAST_ADDR = "last_device_addr"
        private const val PREFS_APP_NAMES = "ancs_app_names"

        const val CH_STATUS = "status"
        const val CH_FWD = "forwarded_v2"
        private const val OLD_CH_FWD = "forwarded"

        private const val FLAG_SILENT = 0x01
        private const val FLAG_PRE_EXISTING = 0x04

        val logLines = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var onLog: (() -> Unit)? = null
        fun addLog(msg: String) {
            val t = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            logLines.add("$t $msg")
            while (logLines.size > 40) logLines.removeAt(0)
            onLog?.invoke()
        }

        private val APP_NAMES = mapOf(
            "com.apple.MobileSMS" to "Tin nhắn",
            "com.apple.mobilephone" to "Điện thoại",
            "com.apple.mobilemail" to "Mail",
            "com.apple.facetime" to "FaceTime",
            "com.apple.reminders" to "Lời nhắc",
            "com.apple.mobilecal" to "Lịch",
            "com.apple.mobiletimer" to "Đồng hồ",
            "vn.com.vng.zingalo" to "Zalo",
            "com.zing.zalo" to "Zalo",
            "com.facebook.Messenger" to "Messenger",
            "com.facebook.Facebook" to "Facebook",
            "com.burbn.instagram" to "Instagram",
            "com.atebits.Tweetie2" to "X",
            "com.zhiliaoapp.musically" to "TikTok",
            "com.ss.iphone.ugc.Ame" to "TikTok",
            "ph.telegra.Telegraph" to "Telegram",
            "net.whatsapp.WhatsApp" to "WhatsApp",
            "com.google.Gmail" to "Gmail",
            "com.google.ios.youtube" to "YouTube",
            "com.beeasy.shopee.vn" to "Shopee",
            "com.vnpay.mb" to "MB Bank",
            "com.techcombank.bb.ios" to "Techcombank",
            "com.VCB.VCBMobileBanking" to "Vietcombank",
            "com.mservice.com.vn.MoMoTransfer" to "MoMo",
        )
    }

    private data class NotifMeta(
        val event: Int,
        val flags: Int,
        val category: Int,
    )

    private data class PendingNotification(
        val uid: Int,
        val appId: String,
        val title: String,
        val message: String,
        val meta: NotifMeta,
    )

    private enum class RequestKind { NONE, NOTIF_ATTRS, APP_ATTRS }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var nm: NotificationManager
    private lateinit var pm: PowerManager
    private lateinit var prefs: SharedPreferences
    private lateinit var appNamePrefs: SharedPreferences
    private val appNameCache = ConcurrentHashMap<String, String>()

    private var adapter: BluetoothAdapter? = null
    private var gattServer: BluetoothGattServer? = null
    private var gatt: BluetoothGatt? = null
    private var target: BluetoothDevice? = null
    private var isAdvertising = false
    private var advertisingStarting = false
    private var ancsSubscribed = false
    private var ancsSubscribing = false
    private var retrySubscribeCount = 0

    // ---- hàng đợi thao tác GATT non-blocking ----
    private val ops = ArrayDeque<() -> Boolean>()
    private var busy = false

    @Synchronized private fun enqueue(op: () -> Boolean) {
        ops.addLast(op)
        if (!busy) nextOp()
    }

    @Synchronized private fun clearOps() {
        ops.clear()
        busy = false
    }

    @Synchronized private fun nextOp() {
        val op = if (ops.isNotEmpty()) ops.removeFirst() else null
        if (op == null) { busy = false; return }
        busy = true
        handler.post {
            val success = try { op() } catch (e: Exception) {
                addLog("Lỗi GATT op: ${e.message}")
                false
            }
            if (!success) {
                addLog("Thao tác GATT không thể khởi tạo!")
                nextOp()
            }
        }
    }

    // ---- hàng đợi yêu cầu chi tiết thông báo & tên app ----
    private val pendingUids = ArrayDeque<ByteArray>()
    private val pendingAppIds = ArrayDeque<String>()
    private val requestedAppIds = HashSet<String>()
    private val notifMetaByUid = ConcurrentHashMap<Int, NotifMeta>()
    private val heldByAppId = HashMap<String, MutableList<PendingNotification>>()

    private var requestKind = RequestKind.NONE
    private var currentAppIdReq: String? = null
    private val buf = ByteArrayOutputStream()
    private val timeout = Runnable {
        Log.w(TAG, "Data Source timeout ($requestKind, buf=${buf.size()}B)")
        addLog("Data Source timeout ($requestKind)")
        if (requestKind == RequestKind.APP_ATTRS) {
            currentAppIdReq?.let { flushHeldNotifications(it, formatFallbackAppName(it)) }
        }
        finishRequest()
    }

    private val subscribeWatchdog = Runnable {
        val g = gatt
        if ((g != null && g.device.bondState == BluetoothDevice.BOND_BONDED) && !ancsSubscribed) {
            val svc = g.getService(ANCS)
            if (svc != null && retrySubscribeCount < 3) {
                retrySubscribeCount++
                addLog("Watchdog: thử đăng ký lại CCCD lần $retrySubscribeCount...")
                ancsSubscribing = false
                clearOps()
                subscribeAncs(g, svc)
            }
        }
    }

    private val reconnectRunnable = object : Runnable {
        override fun run() {
            val bt = adapter
            if (bt != null && bt.isEnabled && gatt == null) {
                val dev = target ?: findSavedBondedIphone(bt)
                if (dev != null && dev.bondState == BluetoothDevice.BOND_BONDED) {
                    addLog("Tự động thử kết nối lại với ${dev.name ?: dev.address}...")
                    target = dev
                    connectClient(dev)
                }
            }
            handler.postDelayed(this, 10000)
        }
    }

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(NotificationManager::class.java)
        pm = getSystemService(PowerManager::class.java)
        prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        appNamePrefs = getSharedPreferences(PREFS_APP_NAMES, Context.MODE_PRIVATE)
        appNamePrefs.all.forEach { (k, v) -> if (v is String && v.isNotBlank()) appNameCache[k] = v }

        createNotificationChannels()

        val notification = statusNotification("Đang chờ iPhone...")
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)

        adapter = getSystemService(BluetoothManager::class.java).adapter
        addLog("Service khởi động")

        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        registerReceiver(btReceiver, filter, RECEIVER_EXPORTED)

        handler.post(reconnectRunnable)
        if (adapter?.isEnabled == true) {
            startBluetoothStack()
        } else {
            updateStatus("Bluetooth đang tắt, sẽ tự kết nối khi bật lại")
        }
    }

    private fun createNotificationChannels() {
        nm.deleteNotificationChannel(OLD_CH_FWD)
        nm.createNotificationChannel(
            NotificationChannel(CH_STATUS, "Trạng thái", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            },
        )
        val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val fwdChannel = NotificationChannel(CH_FWD, "Thông báo iPhone", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Hiển thị thông báo nổi từ iPhone"
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 200, 100, 200)
            enableLights(true)
            setShowBadge(true)
            setSound(soundUri, audioAttrs)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(fwdChannel)
    }

    private fun startBluetoothStack() {
        if (gattServer == null) {
            // Giữ GATT server mở để nhận sự kiện khi iPhone kết nối vào Watch.
            // Không thêm dịch vụ ANCS vào GATT server của Watch (iPhone mới là ANCS Provider,
            // Watch là Consumer chỉ quảng bá Service Solicitation UUID của ANCS).
            gattServer = getSystemService(BluetoothManager::class.java).openGattServer(this, serverCb)
        }
        startAdvertising()
        tryAttachConnectedIphone()
    }

    private fun stopBluetoothStackForBtOff() {
        isAdvertising = false
        advertisingStarting = false
        ancsSubscribed = false
        ancsSubscribing = false
        handler.removeCallbacks(subscribeWatchdog)
        clearOps()
        pendingUids.clear()
        pendingAppIds.clear()
        requestKind = RequestKind.NONE
        runCatching { gatt?.close() }
        gatt = null
        runCatching { gattServer?.close() }
        gattServer = null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (adapter?.isEnabled == true) {
            if (gattServer == null) {
                startBluetoothStack()
            } else {
                startAdvertising()
                val curGatt = gatt
                if (curGatt == null) {
                    tryAttachConnectedIphone()
                } else if (!ancsSubscribed && !ancsSubscribing) {
                    val svc = curGatt.getService(ANCS)
                    if (svc != null) {
                        addLog("Thử đăng ký lại ANCS...")
                        clearOps()
                        subscribeAncs(curGatt, svc)
                    } else {
                        addLog("Khám phá lại dịch vụ ANCS...")
                        curGatt.discoverServices()
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?) = null

    private fun findSavedBondedIphone(bt: BluetoothAdapter): BluetoothDevice? {
        val lastAddr = prefs.getString(KEY_LAST_ADDR, null) ?: return null
        return bt.bondedDevices.firstOrNull { it.address.equals(lastAddr, ignoreCase = true) }
    }

    private fun tryAttachConnectedIphone() {
        val bm = getSystemService(BluetoothManager::class.java)
        val connected = bm.getConnectedDevices(BluetoothProfile.GATT) +
            bm.getConnectedDevices(BluetoothProfile.GATT_SERVER)
        val dev = connected.firstOrNull { it.bondState == BluetoothDevice.BOND_BONDED }
            ?: connected.firstOrNull()
            ?: adapter?.let { findSavedBondedIphone(it) }
        if (dev != null) {
            addLog("Gắn tới iPhone: ${dev.name ?: dev.address} (bond=${dev.bondState})")
            target = dev
            connectClient(dev)
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(btReceiver) }
        if (isAdvertising) {
            runCatching { adapter?.bluetoothLeAdvertiser?.stopAdvertising(advCb) }
            isAdvertising = false
        }
        advertisingStarting = false
        handler.removeCallbacks(reconnectRunnable)
        handler.removeCallbacks(subscribeWatchdog)
        runCatching { gatt?.close() }
        gatt = null
        runCatching { gattServer?.close() }
        gattServer = null
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---------------- Advertising ----------------
    private fun startAdvertising(forceRestart: Boolean = false) {
        val adv = adapter?.bluetoothLeAdvertiser
        if (adv == null) {
            updateStatus("Watch không hỗ trợ BLE advertising")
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
            .addServiceSolicitationUuid(ParcelUuid(ANCS))
            .build()
        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        if (isAdvertising) {
            runCatching { adv.stopAdvertising(advCb) }
            isAdvertising = false
        }
        advertisingStarting = true
        adv.startAdvertising(settings, data, scanResp, advCb)
    }

    private val advCb = object : AdvertiseCallback() {
        override fun onStartSuccess(s: AdvertiseSettings) {
            advertisingStarting = false
            isAdvertising = true
            val name = adapter?.name ?: "Watch"
            updateStatus("Đang quảng bá BLE. Mở Bluetooth iPhone bấm $name!")
        }

        override fun onStartFailure(errorCode: Int) {
            advertisingStarting = false
            if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                isAdvertising = true
                return
            }
            isAdvertising = false
            updateStatus("Advertising lỗi: $errorCode")
        }
    }

    // ---------------- GATT server (khi iPhone kết nối vào Watch) ----------------
    private val serverCb = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                addLog("iPhone kết nối vào watch: ${device.address}, bond=${device.bondState}")
                target = device
                handler.postDelayed({
                    if (gatt == null || gatt?.device?.address != device.address) {
                        connectClient(device)
                    } else {
                        addLog("GATT Client đang kết nối sẵn với iPhone")
                    }
                }, 300)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                addLog("iPhone đã ngắt kết nối với GATT server (status=$status)")
            }
        }
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                    if (state == BluetoothAdapter.STATE_OFF || state == BluetoothAdapter.STATE_TURNING_OFF) {
                        addLog("Bluetooth tắt -> tạm dừng ANCS")
                        stopBluetoothStackForBtOff()
                        updateStatus("Bluetooth đang tắt, chờ bật lại...")
                    } else if (state == BluetoothAdapter.STATE_ON) {
                        addLog("Bluetooth bật lại -> khởi động lại ANCS")
                        handler.postDelayed({ startBluetoothStack() }, 800)
                    }
                }

                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val dev = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                        ?: return
                    val state = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                    val prevState = i.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, -1)
                    addLog("Bond changed: ${dev.address}, $prevState -> $state")
                    when (state) {
                        BluetoothDevice.BOND_BONDING -> {
                            updateStatus("Đang ghép đôi... Hãy bấm Ghép đôi trên iPhone và Watch!")
                        }

                        BluetoothDevice.BOND_BONDED -> {
                            updateStatus("Đã ghép đôi! Đang đăng ký nhận thông báo ANCS...")
                            target = dev
                            retrySubscribeCount = 0
                            handler.removeCallbacks(subscribeWatchdog)
                            ancsSubscribed = false
                            ancsSubscribing = false
                            clearOps()
                            handler.postDelayed({
                                val curGatt = gatt
                                if (curGatt != null) {
                                    val svc = curGatt.getService(ANCS)
                                    if (svc != null) {
                                        subscribeAncs(curGatt, svc)
                                    } else {
                                        curGatt.discoverServices()
                                    }
                                } else {
                                    connectClient(dev)
                                }
                            }, 800)
                        }

                        BluetoothDevice.BOND_NONE -> {
                            if (prevState == BluetoothDevice.BOND_BONDING) {
                                updateStatus("Ghép đôi thất bại/bị hủy. Hãy Forget thiết bị trên iPhone rồi thử lại.")
                            }
                        }
                    }
                }
            }
        }
    }

    // ---------------- GATT client tới ANCS iPhone ----------------
    private fun connectClient(device: BluetoothDevice) {
        updateStatus("Đang kết nối ANCS tới iPhone...")
        gatt?.close()
        gatt = null
        clearOps()
        ancsSubscribed = false
        ancsSubscribing = false
        retrySubscribeCount = 0
        gatt = device.connectGatt(this, false, clientCb, BluetoothDevice.TRANSPORT_LE)
    }

    private fun createBondLe(device: BluetoothDevice): Boolean {
        return try {
            val m = device.javaClass.getMethod("createBond", Int::class.javaPrimitiveType)
            val ok = m.invoke(device, BluetoothDevice.TRANSPORT_LE) as? Boolean ?: false
            addLog("createBond(TRANSPORT_LE) = $ok")
            ok
        } catch (e: Exception) {
            addLog("createBond(LE) lỗi: ${e.message}, dùng createBond()")
            val ok = device.createBond()
            addLog("createBond() = $ok")
            ok
        }
    }

    private fun subscribeAncs(g: BluetoothGatt, svc: BluetoothGattService) {
        if (ancsSubscribed || ancsSubscribing) {
            addLog("ANCS đã/đang được đăng ký, bỏ qua gọi trùng")
            return
        }
        val dataChar = svc.getCharacteristic(DATA_SOURCE)
        val notifChar = svc.getCharacteristic(NOTIF_SOURCE)
        if (dataChar == null || notifChar == null) {
            addLog("Thiếu đặc tính ANCS (data=${dataChar != null}, notif=${notifChar != null})")
            return
        }
        ancsSubscribing = true
        updateStatus("Tìm thấy ANCS! Đang đăng ký nhận thông báo...")
        handler.removeCallbacks(subscribeWatchdog)
        handler.postDelayed(subscribeWatchdog, 4000)
        // Theo đặc tả Apple ANCS: đăng ký Data Source TRƯỚC, Notification Source SAU.
        enableNotify(g, dataChar)
        enableNotify(g, notifChar)
    }

    private val clientCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                addLog("Đã kết nối GATT Client (status=$status). Đang khám phá dịch vụ...")
                handler.postDelayed({ g.discoverServices() }, 600)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                addLog("Ngắt kết nối GATT Client, status=$status")
                g.close()
                if (gatt == g) gatt = null
                clearOps()
                ancsSubscribed = false
                ancsSubscribing = false
                handler.post {
                    finishRequest()
                    pendingUids.clear()
                    pendingAppIds.clear()
                    startAdvertising(forceRestart = true)
                }
                updateStatus("Mất kết nối ANCS, đang chờ iPhone...")
            }
        }

        override fun onServiceChanged(g: BluetoothGatt) {
            addLog("iPhone thay đổi dịch vụ GATT -> khám phá lại...")
            ancsSubscribed = false
            ancsSubscribing = false
            handler.postDelayed({ g.discoverServices() }, 300)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            addLog("Services discovered status=$status: " + g.services.joinToString { it.uuid.toString().take(8) })
            val svc = g.getService(ANCS)
            if (svc == null) {
                if (g.device.bondState != BluetoothDevice.BOND_BONDED) {
                    addLog("Chưa thấy ANCS và chưa ghép đôi -> gọi createBond(LE)...")
                    createBondLe(g.device)
                    updateStatus("Kiểm tra popup Ghép đôi trên iPhone & Watch!")
                } else {
                    updateStatus("iPhone chưa bật 'Chia sẻ thông báo'. Vào Bluetooth iPhone -> (i) -> Bật 'Chia sẻ thông báo hệ thống'.")
                }
                return
            }
            if (g.device.bondState == BluetoothDevice.BOND_BONDING) {
                updateStatus("Đang ghép đôi... Kiểm tra popup trên iPhone & Watch!")
                return
            }
            subscribeAncs(g, svc)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            val shortUuid = d.characteristic.uuid.toString().take(8)
            addLog("Bật notify $shortUuid status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                if (d.characteristic.uuid == NOTIF_SOURCE) {
                    handler.removeCallbacks(subscribeWatchdog)
                    ancsSubscribing = false
                    ancsSubscribed = true
                    retrySubscribeCount = 0
                    prefs.edit().putString(KEY_LAST_ADDR, g.device.address).apply()
                    updateStatus("Đã kết nối ANCS! Sẵn sàng nhận thông báo iPhone")
                }
                nextOp()
                return
            }

            handler.removeCallbacks(subscribeWatchdog)
            ancsSubscribing = false
            ancsSubscribed = false
            clearOps()
            addLog("Lỗi bật notify $shortUuid status=$status (bond=${g.device.bondState})")

            if (status == BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION ||
                status == BluetoothGatt.GATT_INSUFFICIENT_ENCRYPTION ||
                status == BluetoothGatt.GATT_INSUFFICIENT_AUTHORIZATION
            ) {
                if (g.device.bondState == BluetoothDevice.BOND_NONE) {
                    updateStatus("iOS yêu cầu xác thực (status=$status). Chờ popup ghép đôi...")
                    handler.postDelayed({
                        if (gatt == g && g.device.bondState == BluetoothDevice.BOND_NONE) {
                            addLog("Android chưa tự ghép đôi -> gọi createBond(LE)...")
                            createBondLe(g.device)
                            updateStatus("Kiểm tra popup Ghép đôi trên iPhone & Watch!")
                        }
                    }, 1500)
                } else if (g.device.bondState == BluetoothDevice.BOND_BONDING) {
                    updateStatus("Đang ghép đôi... Kiểm tra popup trên iPhone & Watch!")
                } else if (g.device.bondState == BluetoothDevice.BOND_BONDED && retrySubscribeCount < 2) {
                    retrySubscribeCount++
                    addLog("Thử đăng ký ANCS lại lần $retrySubscribeCount sau 1.5s...")
                    handler.postDelayed({
                        val svc = g.getService(ANCS)
                        if (gatt == g && svc != null) subscribeAncs(g, svc)
                    }, 1500)
                } else if (g.device.bondState == BluetoothDevice.BOND_BONDED) {
                    updateStatus("Lỗi mã hóa (status=$status). Hãy Forget Watch trên iPhone, bật lại 'Chia sẻ thông báo' và ghép đôi lại.")
                }
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "Control point write status=$status")
                addLog("Write Control point lỗi status=$status")
                if (requestKind == RequestKind.APP_ATTRS) {
                    currentAppIdReq?.let { flushHeldNotifications(it, formatFallbackAppName(it)) }
                }
                finishRequest()
            }
            nextOp()
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            c: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            val v = value.copyOf()
            when (c.uuid) {
                NOTIF_SOURCE -> handler.post { onNotificationSource(g, v) }
                DATA_SOURCE -> handler.post { onDataSource(v) }
            }
        }
    }

    private fun enableNotify(g: BluetoothGatt, ch: BluetoothGattCharacteristic?) {
        if (ch == null) return
        val shortUuid = ch.uuid.toString().take(8)
        enqueue {
            g.setCharacteristicNotification(ch, true)
            val d = ch.getDescriptor(CCCD)
            if (d == null) {
                addLog("Không tìm thấy CCCD cho $shortUuid")
                return@enqueue false
            }
            val writeRes = g.writeDescriptor(
                d,
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE,
            ) == BluetoothStatusCodes.SUCCESS
            addLog("Gửi CCCD $shortUuid -> $writeRes")
            writeRes
        }
    }

    // ---------------- Notification Source ----------------
    // 8 bytes: EventID (1), EventFlags (1), CategoryID (1), CategoryCount (1), NotificationUID (4)
    private fun onNotificationSource(g: BluetoothGatt, v: ByteArray) {
        if (v.size < 8) return
        val event = v[0].toInt() and 0xFF
        val flags = v[1].toInt() and 0xFF
        val category = v[2].toInt() and 0xFF
        val uidBytes = v.copyOfRange(4, 8)
        val uid = leInt(uidBytes)
        addLog("ANCS Event: evt=$event, cat=$category, flags=$flags, uid=$uid")
        when (event) {
            0, 1 -> { // Added (0), Modified (1)
                notifMetaByUid[uid] = NotifMeta(event, flags, category)
                pendingUids.addLast(uidBytes)
                sendNextRequest(g)
            }

            2 -> { // Removed (2)
                notifMetaByUid.remove(uid)
                nm.cancel(uid)
            }
        }
    }

    private fun sendNextRequest(g: BluetoothGatt) {
        if (requestKind != RequestKind.NONE) return
        val cp = g.getService(ANCS)?.getCharacteristic(CONTROL_POINT) ?: return

        // Ưu tiên lấy tên app hiển thị qua ANCS GetAppAttributes nếu đang giữ thông báo
        val nextAppId = if (pendingAppIds.isNotEmpty()) pendingAppIds.removeFirst() else null
        if (nextAppId != null) {
            requestKind = RequestKind.APP_ATTRS
            currentAppIdReq = nextAppId
            buf.reset()
            handler.postDelayed(timeout, 3000)

            val baos = ByteArrayOutputStream()
            baos.write(0x01) // CommandID = 1 (GetAppAttributes)
            baos.write(nextAppId.toByteArray(Charsets.UTF_8))
            baos.write(0x00) // NULL-terminated AppIdentifier
            baos.write(0x00) // AppAttributeID = 0 (DisplayName)
            writeControlPoint(g, cp, baos.toByteArray())
            return
        }

        val uidBytes = if (pendingUids.isNotEmpty()) pendingUids.removeFirst() else return
        requestKind = RequestKind.NOTIF_ATTRS
        currentAppIdReq = null
        buf.reset()
        handler.postDelayed(timeout, 5000)

        // ANCS GetNotificationAttributes command format
        val baos = ByteArrayOutputStream()
        baos.write(0x00) // CommandID = 0 (GetNotificationAttributes)
        baos.write(uidBytes) // 4 bytes NotificationUID
        baos.write(0x00) // Attr 0: AppIdentifier (no max length parameter)
        baos.write(0x01); baos.write(100); baos.write(0) // Attr 1: Title (max len 100)
        baos.write(0x03); baos.write(0); baos.write(1)   // Attr 3: Message (max len 256)
        writeControlPoint(g, cp, baos.toByteArray())
    }

    private fun writeControlPoint(g: BluetoothGatt, cp: BluetoothGattCharacteristic, cmd: ByteArray) {
        enqueue {
            val res = g.writeCharacteristic(
                cp,
                cmd,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            ) == BluetoothStatusCodes.SUCCESS
            if (!res) {
                if (requestKind == RequestKind.APP_ATTRS) {
                    currentAppIdReq?.let { flushHeldNotifications(it, formatFallbackAppName(it)) }
                }
                finishRequest()
            }
            res
        }
    }

    private fun finishRequest() {
        handler.removeCallbacks(timeout)
        requestKind = RequestKind.NONE
        currentAppIdReq = null
        buf.reset()
        gatt?.let { sendNextRequest(it) }
    }

    // ---------------- Data Source ----------------
    private fun onDataSource(chunk: ByteArray) {
        buf.write(chunk)
        val b = buf.toByteArray()
        if (b.isEmpty()) return

        when (b[0].toInt() and 0xFF) {
            0 -> parseNotifAttributes(b)
            1 -> parseAppAttributes(b)
            else -> {
                buf.reset()
                finishRequest()
            }
        }
    }

    private fun parseNotifAttributes(b: ByteArray) {
        if (b.size < 5) return // Chưa đủ header
        val uid = leInt(b.copyOfRange(1, 5))
        var pos = 5
        val attrs = HashMap<Int, String>()
        var parseFailed = false

        while (pos < b.size) {
            if (pos + 3 > b.size) { parseFailed = true; break }
            val attrId = b[pos].toInt() and 0xFF
            val attrLen = (b[pos + 1].toInt() and 0xFF) or ((b[pos + 2].toInt() and 0xFF) shl 8)
            if (pos + 3 + attrLen > b.size) { parseFailed = true; break }

            attrs[attrId] = String(b, pos + 3, attrLen, Charsets.UTF_8)
            pos += 3 + attrLen
        }

        if (!parseFailed && attrs.containsKey(0) && attrs.containsKey(1) && attrs.containsKey(3)) {
            val appId = attrs[0] ?: ""
            val title = attrs[1] ?: ""
            val message = attrs[3] ?: ""
            val meta = notifMetaByUid.remove(uid) ?: NotifMeta(event = 0, flags = 0, category = 0)
            finishRequest()

            val cachedName = lookupAppName(appId)
            if (cachedName != null) {
                addLog("Nhận [$cachedName]: $title | $message")
                showNotification(uid, appId, cachedName, title, message, meta)
            } else {
                val pending = PendingNotification(uid, appId, title, message, meta)
                heldByAppId.getOrPut(appId) { mutableListOf() }.add(pending)
                if (requestedAppIds.add(appId)) {
                    pendingAppIds.addLast(appId)
                    gatt?.let { sendNextRequest(it) }
                }
            }
        }
    }

    private fun parseAppAttributes(b: ByteArray) {
        // Format: CommandID(1=0x01) + AppIdentifier(null-terminated) + [AttrID(1) + Len(2 LE) + Value(Len)]*
        var nullIdx = -1
        for (i in 1 until b.size) {
            if (b[i].toInt() == 0) {
                nullIdx = i
                break
            }
        }
        if (nullIdx == -1) return // Chưa nhận hết AppIdentifier

        val appId = String(b, 1, nullIdx - 1, Charsets.UTF_8)
        var pos = nullIdx + 1
        if (pos + 3 > b.size) return

        val attrId = b[pos].toInt() and 0xFF
        val attrLen = (b[pos + 1].toInt() and 0xFF) or ((b[pos + 2].toInt() and 0xFF) shl 8)
        if (pos + 3 + attrLen > b.size) return

        val displayName = if (attrId == 0) {
            String(b, pos + 3, attrLen, Charsets.UTF_8).trim()
        } else {
            ""
        }
        val finalName = displayName.ifEmpty { formatFallbackAppName(appId) }
        if (displayName.isNotEmpty()) {
            appNameCache[appId] = displayName
            appNamePrefs.edit().putString(appId, displayName).apply()
            addLog("Tên app: $appId -> $displayName")
        }
        flushHeldNotifications(appId, finalName)
        finishRequest()
    }

    private fun lookupAppName(appId: String): String? {
        if (appId.isBlank()) return "iPhone"
        return appNameCache[appId] ?: APP_NAMES[appId]
    }

    private fun formatFallbackAppName(appId: String): String {
        val raw = appId.substringAfterLast('.').ifEmpty { "iPhone" }
        return raw.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    }

    private fun flushHeldNotifications(appId: String, resolvedName: String) {
        val list = heldByAppId.remove(appId) ?: return
        for (p in list) {
            addLog("Nhận [$resolvedName]: ${p.title} | ${p.message}")
            showNotification(p.uid, p.appId, resolvedName, p.title, p.message, p.meta)
        }
    }

    private fun showNotification(
        uid: Int,
        appId: String,
        appName: String,
        title: String,
        message: String,
        meta: NotifMeta,
    ) {
        val isSilent = (meta.flags and FLAG_SILENT) != 0
        val isPreExisting = (meta.flags and FLAG_PRE_EXISTING) != 0
        val shouldFloat = !isSilent && !isPreExisting

        val (category, smallIcon) = when (meta.category) {
            1 -> Notification.CATEGORY_CALL to android.R.drawable.stat_sys_phone_call
            2 -> Notification.CATEGORY_MISSED_CALL to android.R.drawable.stat_notify_missed_call
            4 -> Notification.CATEGORY_SOCIAL to android.R.drawable.stat_notify_chat
            5 -> Notification.CATEGORY_EVENT to android.R.drawable.ic_menu_my_calendar
            6 -> Notification.CATEGORY_EMAIL to android.R.drawable.sym_action_email
            else -> Notification.CATEGORY_MESSAGE to android.R.drawable.stat_notify_chat
        }

        val displayTitle = if (title.isNotBlank()) "$appName · $title" else appName
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val n = Notification.Builder(this, CH_FWD)
            .setSmallIcon(smallIcon)
            .setContentTitle(displayTitle)
            .setContentText(message)
            .setSubText(appName)
            .setTicker("$appName: ${title.ifEmpty { message }}")
            .setStyle(
                Notification.BigTextStyle()
                    .setBigContentTitle(displayTitle)
                    .setSummaryText(appName)
                    .bigText(message),
            )
            .setCategory(category)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setOnlyAlertOnce(!shouldFloat)
            .setContentIntent(openIntent)
            .build()

        nm.notify(uid, n)
        if (shouldFloat) wakeScreenBriefly()
    }

    @Suppress("DEPRECATION")
    private fun wakeScreenBriefly() {
        runCatching {
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "wearancs:notif_wake",
            )
            wl.acquire(3000L)
        }
    }

    // ---------------- Tiện ích ----------------
    private fun leInt(b: ByteArray) =
        (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8) or
            ((b[2].toInt() and 0xFF) shl 16) or ((b[3].toInt() and 0xFF) shl 24)

    private fun statusNotification(text: String) =
        Notification.Builder(this, CH_STATUS)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("ANCS Bridge")
            .setContentText(text)
            .setOngoing(true)
            .build()

    private fun updateStatus(text: String) {
        Log.d(TAG, text)
        addLog(text)
        nm.notify(1, statusNotification(text))
    }
}
