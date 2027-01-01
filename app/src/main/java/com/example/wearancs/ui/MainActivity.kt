package com.example.wearancs.ui

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.foundation.LocalAmbientModeManager
import androidx.wear.compose.foundation.rememberAmbientModeManager
import com.example.wearancs.data.AncsPreferencesRepository
import com.example.wearancs.data.AncsPreferencesSnapshot
import com.example.wearancs.data.AncsRuntimeState
import com.example.wearancs.server.WallpaperHttpServer
import com.example.wearancs.service.AncsForegroundService
import com.example.wearancs.watchface.WatchFaceConfigActivity
import kotlinx.coroutines.launch

/**
 * Activity chính dùng Wear OS Compose Material 3 (Tối ưu tối đa cho chip chip cũ / tiến trình thấp):
 * - Giao diện phẳng 100% OLED đen thuần, phản hồi tức thì, không khựng giật.
 * - Quản lý quyền BLE/thông báo runtime (API 30 -> 37) và xin bỏ tối ưu pin.
 * - Đồng bộ trạng thái Bluetooth đồng hồ, Anti-lost, Server upload QR và lệnh AMS qua ForegroundService.
 */
class MainActivity : ComponentActivity() {

    private lateinit var preferencesRepo: AncsPreferencesRepository
    private lateinit var wallpaperServer: WallpaperHttpServer
    private var ignoringBatteryOptimizations by mutableStateOf(false)
    private var hasRequiredPermissions by mutableStateOf(false)
    private var latestAntiLostDelay = AncsPreferencesSnapshot.DEFAULT_ANTI_LOST_DELAY_SECONDS

    private val bluetoothReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                refreshWatchBluetoothState()
            }
        }
    }

    private val enableBluetoothLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        refreshWatchBluetoothState()
    }

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val required = AncsForegroundService.requiredRuntimePermissions()
        val granted = required.all { perm ->
            (results[perm] == true) || (checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED)
        }
        hasRequiredPermissions = granted
        if (granted) {
            startBridgeService()
        } else {
            AncsRuntimeState.addLog("Thiếu quyền BLE hoặc Thông báo")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preferencesRepo = AncsPreferencesRepository(applicationContext)
        wallpaperServer = WallpaperHttpServer(applicationContext) { savedPath ->
            preferencesRepo.setWatchFaceBackgroundPath(savedPath)
            AncsRuntimeState.addLog(
                if (savedPath != null) "Đã cập nhật ảnh nền mặt đồng hồ" else "Đã đặt lại nền mặc định",
            )
        }

        setContent {
            val ambientModeManager = rememberAmbientModeManager()
            val runtimeState by AncsRuntimeState.state.collectAsStateWithLifecycle()
            val serverState by wallpaperServer.state.collectAsStateWithLifecycle()
            val prefsState by preferencesRepo.snapshotFlow.collectAsStateWithLifecycle(
                initialValue = AncsPreferencesSnapshot(),
            )
            latestAntiLostDelay = prefsState.antiLostDelaySeconds

            val uiState = remember(
                runtimeState,
                serverState,
                prefsState.relayPaused,
                prefsState.antiLostEnabled,
                prefsState.antiLostDelaySeconds,
                prefsState.appFilters,
                ignoringBatteryOptimizations,
                hasRequiredPermissions,
            ) {
                WearAncsUiState(
                    runtime = runtimeState,
                    httpServer = serverState,
                    relayPaused = prefsState.relayPaused,
                    antiLostEnabled = prefsState.antiLostEnabled,
                    antiLostDelaySeconds = prefsState.antiLostDelaySeconds,
                    appFilters = prefsState.appFilters,
                    ignoringBatteryOptimizations = ignoringBatteryOptimizations,
                    hasPermissions = hasRequiredPermissions,
                )
            }

            val onStartOrReconnect = remember { { ensurePermissionsAndStart() } }
            val onStopService = remember { { stopBridgeService() } }
            val onToggleWatchBluetooth = remember { { handleToggleWatchBluetooth() } }
            val onToggleRelayPaused = remember {
                { paused: Boolean ->
                    lifecycleScope.launch {
                        preferencesRepo.setRelayPaused(paused)
                        AncsRuntimeState.addLog(
                            if (paused) "Đã tạm dừng chuyển tiếp" else "Đã tiếp tục chuyển tiếp",
                        )
                    }
                    Unit
                }
            }
            val onToggleAntiLost = remember {
                { enabled: Boolean ->
                    lifecycleScope.launch {
                        preferencesRepo.setAntiLostEnabled(enabled)
                        AncsRuntimeState.addLog(
                            if (enabled) "Đã bật chống mất kết nối" else "Đã tắt chống mất kết nối",
                        )
                    }
                    Unit
                }
            }
            val onCycleAntiLostDelay = remember { { cycleAntiLostDelay() } }
            val onToggleAppEnabled = remember {
                { appId: String, enabled: Boolean ->
                    lifecycleScope.launch {
                        preferencesRepo.setAppEnabled(appId, enabled)
                    }
                    Unit
                }
            }
            val onMediaCommand = remember { { commandId: Byte -> sendMediaCommand(commandId) } }
            val onToggleHttpServer = remember { { toggleWallpaperServer() } }
            val onOpenWatchFaceConfig = remember { { openWatchFaceConfig() } }
            val onRequestBatteryOptimization = remember { { requestIgnoreBatteryOptimization() } }

            CompositionLocalProvider(
                LocalAmbientModeManager provides ambientModeManager,
            ) {
                WearAncsApp(
                    uiState = uiState,
                    onStartOrReconnect = onStartOrReconnect,
                    onStopService = onStopService,
                    onToggleWatchBluetooth = onToggleWatchBluetooth,
                    onToggleRelayPaused = onToggleRelayPaused,
                    onToggleAntiLost = onToggleAntiLost,
                    onCycleAntiLostDelay = onCycleAntiLostDelay,
                    onToggleAppEnabled = onToggleAppEnabled,
                    onMediaCommand = onMediaCommand,
                    onToggleHttpServer = onToggleHttpServer,
                    onOpenWatchFaceConfig = onOpenWatchFaceConfig,
                    onRequestBatteryOptimization = onRequestBatteryOptimization,
                )
            }
        }
        refreshSystemFlags()
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(bluetoothReceiver, filter, RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(bluetoothReceiver, filter)
        }
        refreshWatchBluetoothState()
    }

    override fun onStop() {
        runCatching { unregisterReceiver(bluetoothReceiver) }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        refreshSystemFlags()
    }

    override fun onDestroy() {
        if (::wallpaperServer.isInitialized) {
            wallpaperServer.release()
        }
        super.onDestroy()
    }

    private fun toggleWallpaperServer() {
        if (wallpaperServer.state.value.running) {
            wallpaperServer.stop()
        } else {
            wallpaperServer.start()
        }
    }

    private fun openWatchFaceConfig() {
        runCatching {
            startActivity(Intent(this, WatchFaceConfigActivity::class.java))
        }.onFailure { e ->
            AncsRuntimeState.addLog("Không mở được cấu hình mặt đồng hồ: ${e.message}")
        }
    }

    private fun refreshSystemFlags() {
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            val pm = getSystemService(PowerManager::class.java)
            val ignoring = pm?.isIgnoringBatteryOptimizations(packageName) == true
            val granted = AncsForegroundService.hasAllRuntimePermissions(this@MainActivity)
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            val btEnabled = adapter?.isEnabled == true

            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
                ignoringBatteryOptimizations = ignoring
                hasRequiredPermissions = granted
                AncsRuntimeState.setWatchBluetoothEnabled(btEnabled)
            }
        }
    }

    private fun refreshWatchBluetoothState() {
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.Default) {
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            val enabled = adapter?.isEnabled == true
            AncsRuntimeState.setWatchBluetoothEnabled(enabled)
        }
    }

    /**
     * Bật/tắt Bluetooth đồng hồ không dùng API deprecated trên Android 13/14/15/16:
     * - Khi BT đang TẮT: mở dialog hệ thống ACTION_REQUEST_ENABLE.
     * - Khi BT đang BẬT: mở Settings Bluetooth để người dùng tắt (Android 13+ chặn app tự tắt BT).
     */
    private fun handleToggleWatchBluetooth() {
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        val enabled = adapter?.isEnabled == true
        if (!enabled) {
            runCatching {
                enableBluetoothLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            }.onFailure {
                openBluetoothSettings()
            }
        } else {
            openBluetoothSettings()
        }
    }

    private fun openBluetoothSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }.onFailure { e ->
            AncsRuntimeState.addLog("Không mở được cài đặt BT: ${e.message}")
        }
    }

    private fun sendMediaCommand(commandId: Byte) {
        if (!AncsRuntimeState.state.value.serviceRunning) {
            AncsRuntimeState.addLog("Hãy bật dịch vụ nền trước")
            return
        }
        runCatching {
            startService(AncsForegroundService.createMediaCommandIntent(this, commandId))
        }.onFailure { e ->
            AncsRuntimeState.addLog("Lỗi gửi lệnh AMS: ${e.message}")
        }
    }

    private fun cycleAntiLostDelay() {
        val options = AncsPreferencesSnapshot.ANTI_LOST_DELAY_OPTIONS
        val nextIdx = (options.indexOf(latestAntiLostDelay) + 1) % options.size
        val nextSeconds = options[nextIdx]
        lifecycleScope.launch {
            preferencesRepo.setAntiLostDelaySeconds(nextSeconds)
            AncsRuntimeState.addLog("Anti-lost: báo sau ${nextSeconds}s")
        }
    }

    private fun ensurePermissionsAndStart() {
        refreshSystemFlags()
        val required = AncsForegroundService.requiredRuntimePermissions()
        if (hasRequiredPermissions || required.isEmpty()) {
            startBridgeService()
        } else {
            AncsRuntimeState.addLog("Đang xin quyền Bluetooth & Thông báo...")
            permissionsLauncher.launch(required)
        }
    }

    private fun startBridgeService() {
        lifecycleScope.launch {
            preferencesRepo.setServiceEnabled(true)
        }
        AncsRuntimeState.addLog("Khởi chạy AncsForegroundService...")
        startForegroundService(Intent(this, AncsForegroundService::class.java))
        if (!ignoringBatteryOptimizations) {
            requestIgnoreBatteryOptimization()
        }
    }

    private fun stopBridgeService() {
        lifecycleScope.launch {
            preferencesRepo.setServiceEnabled(false)
        }
        stopService(Intent(this, AncsForegroundService::class.java))
        AncsRuntimeState.addLog("Đã tắt dịch vụ (không tự chạy khi reboot)")
    }

    private fun requestIgnoreBatteryOptimization() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            ignoringBatteryOptimizations = true
            return
        }
        runCatching {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName"),
            )
            startActivity(intent)
        }.onFailure { e ->
            AncsRuntimeState.addLog("Không mở được cài đặt pin: ${e.message}")
        }
    }
}
