package com.example.wearancs.data

import androidx.compose.runtime.Immutable
import com.example.wearancs.parser.AmsMediaState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class BleConnectionStatus(val label: String) {
    STOPPED("Đã tắt"),
    BLUETOOTH_OFF("Bluetooth tắt"),
    WAITING("Đang chờ iPhone"),
    CONNECTING("Đang kết nối"),
    BONDING("Đang ghép đôi"),
    SUBSCRIBING("Đang đăng ký ANCS"),
    CONNECTED("Đã kết nối"),
    DISCONNECTED("Mất kết nối"),
}

@Immutable
data class AncsUiRuntimeState(
    val serviceRunning: Boolean = false,
    val watchBluetoothEnabled: Boolean = true,
    val connectionStatus: BleConnectionStatus = BleConnectionStatus.STOPPED,
    val statusDetail: String = "Bấm Bật để khởi chạy dịch vụ",
    val deviceName: String? = null,
    val iphoneBatteryPercent: Int? = null,
    val watchBatteryPercent: Int? = null,
    val watchHeartRate: Int? = null,
    val watchStepCount: Int = 0,
    val unreadCount: Int = 0,
    val mediaState: AmsMediaState = AmsMediaState(),
    val antiLostAlertActive: Boolean = false,
    val receivedCount: Int = 0,
    val droppedDuplicateCount: Int = 0,
    val filteredCount: Int = 0,
    val logs: List<String> = emptyList(),
)

/**
 * Kho trạng thái in-memory (StateFlow) dùng chung giữa Foreground Service,
 * Wear OS Compose UI, Watch Face và Complication.
 * Đã tối ưu triệt tiêu Recomposition bằng việc bỏ qua cập nhật khi giá trị không đổi.
 */
object AncsRuntimeState {
    private const val MAX_LOG_LINES = 30
    private val _state = MutableStateFlow(AncsUiRuntimeState())
    val state: StateFlow<AncsUiRuntimeState> = _state.asStateFlow()

    /** % pin iPhone (0..100 hoặc null) cho Complication. */
    private val _iphoneBatteryFlow = MutableStateFlow<Int?>(null)
    val iphoneBatteryFlow: StateFlow<Int?> = _iphoneBatteryFlow.asStateFlow()

    /** Số thông báo chưa đọc đang hoạt động trên đồng hồ (từ ANCS) cho Complication. */
    private val _unreadCountFlow = MutableStateFlow(0)
    val unreadCountFlow: StateFlow<Int> = _unreadCountFlow.asStateFlow()

    private val activeNotificationUids = HashSet<Int>()

    fun setServiceRunning(running: Boolean) {
        if (_state.value.serviceRunning == running && (running || _state.value.connectionStatus == BleConnectionStatus.STOPPED)) {
            return
        }
        _state.update { current ->
            if (running) {
                current.copy(serviceRunning = true)
            } else {
                _iphoneBatteryFlow.value = null
                current.copy(
                    serviceRunning = false,
                    connectionStatus = BleConnectionStatus.STOPPED,
                    statusDetail = "Dịch vụ đã dừng",
                    iphoneBatteryPercent = null,
                    mediaState = AmsMediaState(),
                    antiLostAlertActive = false,
                )
            }
        }
    }

    fun setWatchBluetoothEnabled(enabled: Boolean) {
        if (_state.value.watchBluetoothEnabled == enabled) return
        _state.update { it.copy(watchBluetoothEnabled = enabled) }
    }

    fun updateConnection(
        status: BleConnectionStatus,
        detail: String,
        deviceName: String? = _state.value.deviceName,
    ) {
        val current = _state.value
        if (current.connectionStatus == status && current.statusDetail == detail && current.deviceName == deviceName) {
            return
        }
        _state.update {
            val clearAlert = status == BleConnectionStatus.CONNECTED ||
                status == BleConnectionStatus.STOPPED ||
                status == BleConnectionStatus.BLUETOOTH_OFF
            it.copy(
                connectionStatus = status,
                statusDetail = detail,
                deviceName = deviceName,
                antiLostAlertActive = if (clearAlert) false else it.antiLostAlertActive,
            )
        }
    }

    fun setIphoneBatteryPercent(percent: Int?) {
        if (_iphoneBatteryFlow.value == percent && _state.value.iphoneBatteryPercent == percent) return
        _iphoneBatteryFlow.value = percent
        _state.update { it.copy(iphoneBatteryPercent = percent) }
    }

    fun setWatchBatteryPercent(percent: Int?) {
        if (_state.value.watchBatteryPercent == percent) return
        _state.update { it.copy(watchBatteryPercent = percent) }
    }

    fun setWatchHeartRate(bpm: Int?) {
        if (_state.value.watchHeartRate == bpm) return
        _state.update { it.copy(watchHeartRate = bpm) }
    }

    fun setWatchStepCount(steps: Int) {
        if (_state.value.watchStepCount == steps) return
        _state.update { it.copy(watchStepCount = steps) }
    }

    fun updateMediaState(media: AmsMediaState) {
        if (_state.value.mediaState == media) return
        _state.update { it.copy(mediaState = media) }
    }

    fun setAntiLostAlertActive(active: Boolean) {
        if (_state.value.antiLostAlertActive == active) return
        _state.update { it.copy(antiLostAlertActive = active) }
    }

    @Synchronized
    fun markNotificationDisplayed(uid: Int) {
        activeNotificationUids.add(uid)
        val count = activeNotificationUids.size
        _unreadCountFlow.value = count
        _state.update { it.copy(unreadCount = count, receivedCount = it.receivedCount + 1) }
    }

    @Synchronized
    fun markNotificationRemoved(uid: Int) {
        if (activeNotificationUids.remove(uid)) {
            val count = activeNotificationUids.size
            _unreadCountFlow.value = count
            _state.update { it.copy(unreadCount = count) }
        }
    }

    fun incrementDuplicateDropped() {
        _state.update { it.copy(droppedDuplicateCount = it.droppedDuplicateCount + 1) }
    }

    fun incrementFiltered() {
        _state.update { it.copy(filteredCount = it.filteredCount + 1) }
    }

    private val logTimeFormatter = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm:ss", Locale.US)
    }

    fun addLog(message: String) {
        val time = logTimeFormatter.get()?.format(Date()) ?: ""
        val line = "$time $message"
        _state.update { current ->
            val updated = (current.logs + line).takeLast(MAX_LOG_LINES)
            current.copy(logs = updated)
        }
    }
}
