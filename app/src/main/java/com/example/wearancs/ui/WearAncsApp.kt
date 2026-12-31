package com.example.wearancs.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BluetoothConnected
import androidx.compose.material.icons.rounded.BluetoothDisabled
import androidx.compose.material.icons.rounded.BluetoothSearching
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsPaused
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.text.style.TextOverflow
import androidx.wear.compose.foundation.AmbientMode
import androidx.wear.compose.foundation.LocalAmbientModeManager
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.ui.tooling.preview.WearPreviewDevices
import com.example.wearancs.data.AncsUiRuntimeState
import com.example.wearancs.data.AppFilterEntry
import com.example.wearancs.data.BleConnectionStatus

data class WearAncsUiState(
    val runtime: AncsUiRuntimeState = AncsUiRuntimeState(),
    val relayPaused: Boolean = false,
    val appFilters: List<AppFilterEntry> = emptyList(),
    val ignoringBatteryOptimizations: Boolean = false,
    val hasPermissions: Boolean = false,
)

@Composable
fun WearAncsApp(
    uiState: WearAncsUiState,
    onStartOrReconnect: () -> Unit,
    onStopService: () -> Unit,
    onToggleRelayPaused: (Boolean) -> Unit,
    onToggleAppEnabled: (String, Boolean) -> Unit,
    onRequestBatteryOptimization: () -> Unit,
) {
    val ambientMode = LocalAmbientModeManager.current?.currentAmbientMode
    val isAmbient = ambientMode is AmbientMode.Ambient

    WearAncsTheme {
        AppScaffold {
            if (isAmbient) {
                AmbientStatusScreen(uiState = uiState)
            } else {
                MainControlScreen(
                    uiState = uiState,
                    onStartOrReconnect = onStartOrReconnect,
                    onStopService = onStopService,
                    onToggleRelayPaused = onToggleRelayPaused,
                    onToggleAppEnabled = onToggleAppEnabled,
                    onRequestBatteryOptimization = onRequestBatteryOptimization,
                )
            }
        }
    }
}

@Composable
private fun AmbientStatusScreen(uiState: WearAncsUiState) {
    ScreenScaffold { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "ANCS Bridge",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = if (uiState.relayPaused) "Tạm dừng" else uiState.runtime.connectionStatus.label,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "Đã nhận: ${uiState.runtime.receivedCount}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MainControlScreen(
    uiState: WearAncsUiState,
    onStartOrReconnect: () -> Unit,
    onStopService: () -> Unit,
    onToggleRelayPaused: (Boolean) -> Unit,
    onToggleAppEnabled: (String, Boolean) -> Unit,
    onRequestBatteryOptimization: () -> Unit,
) {
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    ScreenScaffold(
        scrollState = listState,
        scrollIndicator = {
            if (!LocalScrollCaptureInProgress.current) {
                ScrollIndicator(
                    state = listState,
                    modifier = Modifier.align(Alignment.CenterEnd),
                )
            }
        },
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding,
            modifier = Modifier.fillMaxSize(),
        ) {
            item(key = "header") {
                ListHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(
                        text = "ANCS Bridge",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            item(key = "status_card") {
                val statusIcon = when (uiState.runtime.connectionStatus) {
                    BleConnectionStatus.CONNECTED -> Icons.Rounded.BluetoothConnected
                    BleConnectionStatus.BLUETOOTH_OFF,
                    BleConnectionStatus.STOPPED,
                    BleConnectionStatus.DISCONNECTED,
                    -> Icons.Rounded.BluetoothDisabled
                    else -> Icons.Rounded.BluetoothSearching
                }
                val subtitle = buildString {
                    uiState.runtime.deviceName?.takeIf { it.isNotBlank() }?.let {
                        append(it)
                        append(" · ")
                    }
                    append("Nhận ${uiState.runtime.receivedCount}")
                    if (uiState.runtime.filteredCount > 0) {
                        append(" · Lọc ${uiState.runtime.filteredCount}")
                    }
                }
                TitleCard(
                    onClick = onStartOrReconnect,
                    title = {
                        Text(
                            text = uiState.runtime.connectionStatus.label,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    subtitle = {
                        Text(
                            text = subtitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(CardDefaults.minimumVerticalListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Icon(
                        imageVector = statusIcon,
                        contentDescription = uiState.runtime.connectionStatus.label,
                    )
                    Text(
                        text = uiState.runtime.statusDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            item(key = "relay_pause") {
                SwitchButton(
                    checked = !uiState.relayPaused,
                    onCheckedChange = { enabled -> onToggleRelayPaused(!enabled) },
                    label = {
                        Text(
                            text = if (uiState.relayPaused) "Đang tạm dừng" else "Chuyển tiếp",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (uiState.relayPaused) "Chạm để tiếp tục" else "Nhận từ iPhone",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    icon = {
                        Icon(
                            imageVector = if (uiState.relayPaused) {
                                Icons.Rounded.NotificationsPaused
                            } else {
                                Icons.Rounded.NotificationsActive
                            },
                            contentDescription = "Chuyển tiếp thông báo",
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                )
            }

            item(key = "service_toggle") {
                if (uiState.runtime.serviceRunning) {
                    Button(
                        onClick = onStopService,
                        colors = ButtonDefaults.filledTonalButtonColors(),
                        icon = {
                            Icon(
                                imageVector = Icons.Rounded.Stop,
                                contentDescription = "Dừng dịch vụ",
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec),
                    ) {
                        Text(
                            text = "Tắt dịch vụ nền",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Button(
                        onClick = onStartOrReconnect,
                        icon = {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = "Bật dịch vụ",
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec),
                    ) {
                        Text(
                            text = if (uiState.hasPermissions) "Bật dịch vụ nền" else "Cấp quyền & Bật",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            if (!uiState.ignoringBatteryOptimizations) {
                item(key = "battery_opt") {
                    Button(
                        onClick = onRequestBatteryOptimization,
                        colors = ButtonDefaults.filledTonalButtonColors(),
                        icon = {
                            Icon(
                                imageVector = Icons.Rounded.BatteryChargingFull,
                                contentDescription = "Tối ưu pin",
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec),
                    ) {
                        Text(
                            text = "Bỏ tối ưu pin",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            item(key = "apps_header") {
                ListHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(
                            ListHeaderDefaults.minimumTopListContentPadding,
                            ListHeaderDefaults.minimumBottomListContentPadding,
                        ),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(
                        text = "Ứng dụng (${uiState.appFilters.size})",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (uiState.appFilters.isEmpty()) {
                item(key = "apps_empty") {
                    Card(
                        onClick = onStartOrReconnect,
                        enabled = false,
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(CardDefaults.minimumVerticalListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec),
                    ) {
                        Text(
                            text = "Chưa nhận ứng dụng nào. Khi iPhone có thông báo mới, app sẽ tự lưu ở đây.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                items(
                    items = uiState.appFilters,
                    key = { "app_${it.appId}" },
                ) { entry ->
                    SwitchButton(
                        checked = entry.enabled,
                        onCheckedChange = { checked -> onToggleAppEnabled(entry.appId, checked) },
                        label = {
                            Text(
                                text = entry.displayName,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        secondaryLabel = {
                            Text(
                                text = entry.appId,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec),
                    )
                }
            }

            item(key = "log_header") {
                ListHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(
                            ListHeaderDefaults.minimumTopListContentPadding,
                            ListHeaderDefaults.minimumBottomListContentPadding,
                        ),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(
                        text = "Nhật ký BLE",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            item(key = "log_card") {
                val recentLogs = uiState.runtime.logs
                    .takeLast(8)
                    .joinToString("\n")
                    .ifBlank { "Chưa có sự kiện BLE" }
                Card(
                    onClick = {},
                    enabled = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(CardDefaults.minimumVerticalListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(
                        text = recentLogs,
                        style = MaterialTheme.typography.bodyExtraSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@WearPreviewDevices
@Composable
private fun WearAncsAppPreview() {
    WearAncsApp(
        uiState = WearAncsUiState(
            runtime = AncsUiRuntimeState(
                serviceRunning = true,
                connectionStatus = BleConnectionStatus.CONNECTED,
                statusDetail = "Sẵn sàng nhận thông báo iPhone",
                deviceName = "Bizonx",
                receivedCount = 12,
                filteredCount = 2,
                logs = listOf(
                    "10:21:03 GATT Client đã kết nối",
                    "10:21:04 CCCD 22eac6e9 -> status=0",
                    "10:21:04 CCCD 9fbf120d -> status=0",
                    "10:21:15 Nhận [Zalo]: Tin nhắn mới",
                ),
            ),
            relayPaused = false,
            ignoringBatteryOptimizations = true,
            hasPermissions = true,
            appFilters = listOf(
                AppFilterEntry("vn.com.vng.zingalo", "Zalo", enabled = true),
                AppFilterEntry("com.facebook.Messenger", "Messenger", enabled = true),
                AppFilterEntry("com.meitu.mtxx", "Meitu", enabled = false),
            ),
        ),
        onStartOrReconnect = {},
        onStopService = {},
        onToggleRelayPaused = {},
        onToggleAppEnabled = { _, _ -> },
        onRequestBatteryOptimization = {},
    )
}
