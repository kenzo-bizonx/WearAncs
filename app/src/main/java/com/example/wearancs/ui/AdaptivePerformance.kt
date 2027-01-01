package com.example.wearancs.ui

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.view.Choreographer
import androidx.compose.runtime.Immutable
import com.example.wearancs.data.UiPerformanceMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Bậc chất lượng kính lỏng chuẩn Visual Style (Soft glass & Frosted glass)
 * tự động giảm tải trên chip yếu hoặc khi phát hiện rớt khung hình.
 */
enum class EffectiveGlassTier(val label: String) {
    FROSTED("Frosted"),
    SOFT("Soft"),
    OFF("Tắt"),
}

@Immutable
data class DevicePerformanceSnapshot(
    val isLowRamDevice: Boolean = false,
    val totalRamMb: Int = 1024,
    val cpuCores: Int = 4,
    val sdkInt: Int = Build.VERSION.SDK_INT,
    val powerSaveMode: Boolean = false,
    val thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val jankDetected: Boolean = false,
) {
    val thermalElevated: Boolean
        get() = thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE

    /**
     * Đánh giá bậc kính lỏng tối ưu cho thiết bị ở chế độ AUTO.
     */
    fun autoTier(): EffectiveGlassTier = when {
        powerSaveMode -> EffectiveGlassTier.OFF
        thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> EffectiveGlassTier.OFF
        thermalElevated || jankDetected -> EffectiveGlassTier.SOFT
        isLowRamDevice || totalRamMb < 1100 || cpuCores <= 2 || sdkInt < Build.VERSION_CODES.S ->
            EffectiveGlassTier.SOFT
        else -> EffectiveGlassTier.FROSTED
    }

    fun resolveStatus(
        liquidGlassEnabled: Boolean,
        mode: UiPerformanceMode,
    ): AdaptivePerformanceStatus {
        val ramGb = String.format(Locale.US, "%.1f", totalRamMb / 1024f)
        if (!liquidGlassEnabled) {
            return AdaptivePerformanceStatus(
                mode = mode,
                effectiveTier = EffectiveGlassTier.OFF,
                reason = "Đã tắt thủ công (tiết kiệm pin)",
            )
        }
        return when (mode) {
            UiPerformanceMode.FROSTED -> AdaptivePerformanceStatus(
                mode = mode,
                effectiveTier = if (thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                    EffectiveGlassTier.SOFT
                } else {
                    EffectiveGlassTier.FROSTED
                },
                reason = if (thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
                    "Quá nhiệt -> hạ tạm về Soft"
                } else {
                    "Thủ công: Frosted"
                },
            )

            UiPerformanceMode.SOFT -> AdaptivePerformanceStatus(
                mode = mode,
                effectiveTier = EffectiveGlassTier.SOFT,
                reason = "Thủ công: Soft (trong suốt nhẹ)",
            )

            UiPerformanceMode.OFF -> AdaptivePerformanceStatus(
                mode = mode,
                effectiveTier = EffectiveGlassTier.OFF,
                reason = "Thủ công: Tắt",
            )

            UiPerformanceMode.AUTO -> {
                val tier = autoTier()
                val detail = when {
                    powerSaveMode -> "Tiết kiệm pin"
                    thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> "Máy nóng"
                    thermalElevated -> "Nhiệt tăng nhẹ"
                    jankDetected -> "Phát hiện rớt khung hình -> Soft"
                    isLowRamDevice || totalRamMb < 1100 -> "RAM thấp ($ramGb GB)"
                    cpuCores <= 2 -> "$cpuCores nhân CPU"
                    else -> "$ramGb GB · $cpuCores nhân"
                }
                AdaptivePerformanceStatus(
                    mode = mode,
                    effectiveTier = tier,
                    reason = "Auto -> ${tier.label} ($detail)",
                )
            }
        }
    }
}

@Immutable
data class AdaptivePerformanceStatus(
    val mode: UiPerformanceMode = UiPerformanceMode.AUTO,
    val effectiveTier: EffectiveGlassTier = EffectiveGlassTier.FROSTED,
    val reason: String = "Auto -> Frosted",
)

/**
 * Bộ theo dõi nhẹ trạng thái phần cứng / tiết kiệm pin / nhiệt độ / frame-drop cho đồng hồ.
 * Khởi tạo cực nhẹ để mở app tức thì (< 30ms cold start), chỉ chạy listener khi Activity ở foreground.
 */
class AdaptivePerformanceMonitor(private val context: Context) {
    private val powerManager by lazy { context.getSystemService(PowerManager::class.java) }
    private val activityManager by lazy { context.getSystemService(ActivityManager::class.java) }

    private val _snapshot = MutableStateFlow(DevicePerformanceSnapshot())
    val snapshot: StateFlow<DevicePerformanceSnapshot> = _snapshot.asStateFlow()

    private var started = false
    private var lastFrameNanos = 0L
    private var windowStartNanos = 0L
    private var slowFrameCount = 0
    private var goodWindowCount = 0

    private val powerSaveReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.action == PowerManager.ACTION_POWER_SAVE_MODE_CHANGED) {
                updateDynamicFlags()
            }
        }
    }

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        _snapshot.value = _snapshot.value.copy(thermalStatus = status)
    }

    private val frameCallback: Choreographer.FrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!started) return
            if (lastFrameNanos != 0L) {
                val deltaMs = (frameTimeNanos - lastFrameNanos) / 1_000_000L
                if (deltaMs > SLOW_FRAME_MS) {
                    slowFrameCount++
                }
            }
            lastFrameNanos = frameTimeNanos
            if (windowStartNanos == 0L) {
                windowStartNanos = frameTimeNanos
            } else if ((frameTimeNanos - windowStartNanos) >= WINDOW_NANOS) {
                val isJanky = slowFrameCount >= SLOW_FRAME_THRESHOLD
                if (isJanky) {
                    goodWindowCount = 0
                    if (!_snapshot.value.jankDetected) {
                        _snapshot.value = _snapshot.value.copy(jankDetected = true)
                    }
                } else {
                    goodWindowCount++
                    if (goodWindowCount >= RECOVERY_WINDOWS && _snapshot.value.jankDetected) {
                        _snapshot.value = _snapshot.value.copy(jankDetected = false)
                    }
                }
                slowFrameCount = 0
                windowStartNanos = frameTimeNanos
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun start() {
        if (started) return
        started = true
        updateFullSnapshot()
        val filter = IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(powerSaveReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(powerSaveReceiver, filter)
        }
        runCatching { powerManager?.addThermalStatusListener(thermalListener) }
        lastFrameNanos = 0L
        windowStartNanos = 0L
        slowFrameCount = 0
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { context.unregisterReceiver(powerSaveReceiver) }
        runCatching { powerManager?.removeThermalStatusListener(thermalListener) }
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    fun refresh() {
        updateDynamicFlags()
    }

    private fun updateFullSnapshot() {
        val pm = powerManager
        val am = activityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalRamMb = (memInfo.totalMem / (1024L * 1024L)).toInt().coerceAtLeast(512)
        val isLowRam = am?.isLowRamDevice == true
        val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val powerSave = pm?.isPowerSaveMode == true
        val thermal = runCatching {
            pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)

        _snapshot.value = _snapshot.value.copy(
            isLowRamDevice = isLowRam,
            totalRamMb = totalRamMb,
            cpuCores = cpuCores,
            powerSaveMode = powerSave,
            thermalStatus = thermal,
        )
    }

    private fun updateDynamicFlags() {
        val pm = powerManager
        val powerSave = pm?.isPowerSaveMode == true
        val thermal = runCatching {
            pm?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        _snapshot.value = _snapshot.value.copy(
            powerSaveMode = powerSave,
            thermalStatus = thermal,
        )
    }

    companion object {
        private const val SLOW_FRAME_MS = 36L
        private const val SLOW_FRAME_THRESHOLD = 6
        private const val WINDOW_NANOS = 2_500_000_000L // 2.5s
        private const val RECOVERY_WINDOWS = 4
    }
}
