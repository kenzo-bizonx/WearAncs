package com.example.wearancs.data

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

data class AncsUiRuntimeState(
    val serviceRunning: Boolean = false,
    val connectionStatus: BleConnectionStatus = BleConnectionStatus.STOPPED,
    val statusDetail: String = "Bấm Bật để khởi chạy dịch vụ",
    val deviceName: String? = null,
    val receivedCount: Int = 0,
    val droppedDuplicateCount: Int = 0,
    val filteredCount: Int = 0,
    val logs: List<String> = emptyList(),
)

/**
 * Kho trạng thái in-memory (StateFlow) dùng chung giữa Foreground Service và Wear OS Compose UI.
 */
object AncsRuntimeState {
    private const val MAX_LOG_LINES = 30
    private val _state = MutableStateFlow(AncsUiRuntimeState())
    val state: StateFlow<AncsUiRuntimeState> = _state.asStateFlow()

    fun setServiceRunning(running: Boolean) {
        _state.update { current ->
            if (running) {
                current.copy(serviceRunning = true)
            } else {
                current.copy(
                    serviceRunning = false,
                    connectionStatus = BleConnectionStatus.STOPPED,
                    statusDetail = "Dịch vụ đã dừng",
                )
            }
        }
    }

    fun updateConnection(
        status: BleConnectionStatus,
        detail: String,
        deviceName: String? = _state.value.deviceName,
    ) {
        _state.update {
            it.copy(
                connectionStatus = status,
                statusDetail = detail,
                deviceName = deviceName,
            )
        }
    }

    fun incrementReceived() {
        _state.update { it.copy(receivedCount = it.receivedCount + 1) }
    }

    fun incrementDuplicateDropped() {
        _state.update { it.copy(droppedDuplicateCount = it.droppedDuplicateCount + 1) }
    }

    fun incrementFiltered() {
        _state.update { it.copy(filteredCount = it.filteredCount + 1) }
    }

    fun addLog(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val line = "$time $message"
        _state.update { current ->
            val updated = (current.logs + line).takeLast(MAX_LOG_LINES)
            current.copy(logs = updated)
        }
    }
}
