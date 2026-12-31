package com.example.wearancs.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.foundation.LocalAmbientModeManager
import androidx.wear.compose.foundation.rememberAmbientModeManager
import com.example.wearancs.data.AncsPreferencesRepository
import com.example.wearancs.data.AncsRuntimeState
import com.example.wearancs.service.AncsForegroundService
import kotlinx.coroutines.launch

/**
 * Activity chính dùng Wear OS Compose Material 3:
 * - Cung cấp LocalAmbientModeManager duy nhất ở gốc Composition.
 * - Quản lý quyền BLE/thông báo runtime và luồng xin bỏ tối ưu pin.
 * - Kết nối trực tiếp với DataStore Repository và Foreground Service.
 */
class MainActivity : ComponentActivity() {

    private lateinit var preferencesRepo: AncsPreferencesRepository
    private var ignoringBatteryOptimizations by mutableStateOf(false)
    private var hasRequiredPermissions by mutableStateOf(false)

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val granted = REQUIRED_PERMISSIONS.all { perm ->
            results[perm] == true || checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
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
        refreshSystemFlags()

        setContent {
            val ambientModeManager = rememberAmbientModeManager()
            val runtimeState by AncsRuntimeState.state.collectAsStateWithLifecycle()
            val prefsState by preferencesRepo.snapshotFlow.collectAsStateWithLifecycle(
                initialValue = com.example.wearancs.data.AncsPreferencesSnapshot(),
            )

            CompositionLocalProvider(LocalAmbientModeManager provides ambientModeManager) {
                WearAncsApp(
                    uiState = WearAncsUiState(
                        runtime = runtimeState,
                        relayPaused = prefsState.relayPaused,
                        appFilters = prefsState.appFilters,
                        ignoringBatteryOptimizations = ignoringBatteryOptimizations,
                        hasPermissions = hasRequiredPermissions,
                    ),
                    onStartOrReconnect = { ensurePermissionsAndStart() },
                    onStopService = { stopBridgeService() },
                    onToggleRelayPaused = { paused ->
                        lifecycleScope.launch {
                            preferencesRepo.setRelayPaused(paused)
                            AncsRuntimeState.addLog(
                                if (paused) "Đã tạm dừng chuyển tiếp" else "Đã tiếp tục chuyển tiếp",
                            )
                        }
                    },
                    onToggleAppEnabled = { appId, enabled ->
                        lifecycleScope.launch {
                            preferencesRepo.setAppEnabled(appId, enabled)
                        }
                    },
                    onRequestBatteryOptimization = { requestIgnoreBatteryOptimization() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshSystemFlags()
    }

    private fun refreshSystemFlags() {
        val pm = getSystemService(PowerManager::class.java)
        ignoringBatteryOptimizations = pm.isIgnoringBatteryOptimizations(packageName)
        hasRequiredPermissions = REQUIRED_PERMISSIONS.all {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun ensurePermissionsAndStart() {
        refreshSystemFlags()
        if (hasRequiredPermissions) {
            startBridgeService()
        } else {
            AncsRuntimeState.addLog("Đang xin quyền Bluetooth & Thông báo...")
            permissionsLauncher.launch(REQUIRED_PERMISSIONS)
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

    companion object {
        private val REQUIRED_PERMISSIONS = arrayOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.POST_NOTIFICATIONS,
        )
    }
}
