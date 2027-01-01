package com.example.wearancs.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.BatteryStd
import androidx.compose.material.icons.rounded.BluetoothConnected
import androidx.compose.material.icons.rounded.BluetoothDisabled
import androidx.compose.material.icons.rounded.BluetoothSearching
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.NotificationsPaused
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.QrCode2
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Vibration
import androidx.compose.material.icons.rounded.Watch
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.AmbientMode
import androidx.wear.compose.foundation.LocalAmbientModeManager
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.pager.HorizontalPager
import androidx.wear.compose.foundation.pager.PagerDefaults
import androidx.wear.compose.foundation.pager.rememberPagerState
import androidx.wear.compose.material3.AnimatedPage
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.FilledIconButton
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.HorizontalPagerScaffold
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.LinearProgressIndicator
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.PagerScaffoldDefaults
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.ui.tooling.preview.WearPreviewDevices
import com.example.wearancs.data.AncsPreferencesSnapshot
import com.example.wearancs.data.AncsUiRuntimeState
import com.example.wearancs.data.BleConnectionStatus
import com.example.wearancs.parser.AmsMediaState
import com.example.wearancs.parser.AmsParser
import com.example.wearancs.server.HttpServerUiState
import com.example.wearancs.server.QrCodeGenerator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale

@Immutable
data class WearAncsUiState(
    val runtime: AncsUiRuntimeState = AncsUiRuntimeState(),
    val httpServer: HttpServerUiState = HttpServerUiState(),
    val relayPaused: Boolean = false,
    val antiLostEnabled: Boolean = true,
    val antiLostDelaySeconds: Int = AncsPreferencesSnapshot.DEFAULT_ANTI_LOST_DELAY_SECONDS,
    val liquidGlassEnabled: Boolean = true,
    val performanceStatus: AdaptivePerformanceStatus = AdaptivePerformanceStatus(),
    val ignoringBatteryOptimizations: Boolean = false,
    val hasPermissions: Boolean = false,
)

@Composable
fun WearAncsApp(
    uiState: WearAncsUiState,
    onStartOrReconnect: () -> Unit,
    onStopService: () -> Unit,
    onToggleRelayPaused: (Boolean) -> Unit,
    onToggleAntiLost: (Boolean) -> Unit,
    onCycleAntiLostDelay: () -> Unit,
    onToggleLiquidGlass: (Boolean) -> Unit,
    onCyclePerformanceMode: () -> Unit,
    onMediaCommand: (Byte) -> Unit,
    onToggleHttpServer: () -> Unit,
    onOpenWatchFaceConfig: () -> Unit,
    onRequestBatteryOptimization: () -> Unit,
    initialPage: Int = 0,
) {
    val ambientMode = LocalAmbientModeManager.current?.currentAmbientMode
    val isAmbient = ambientMode is AmbientMode.Ambient
    val glassStyle = LocalLiquidGlassStyle.current

    WearAncsTheme {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (isAmbient) {
                        Modifier.background(Color.Black)
                    } else {
                        Modifier.background(glassStyle.backgroundBrush)
                    },
                ),
        ) {
            AppScaffold {
                if (isAmbient) {
                    AmbientStatusScreen(uiState = uiState)
                } else {
                    val pagerState = rememberPagerState(
                        initialPage = initialPage,
                        pageCount = { 3 },
                    )
                    HorizontalPagerScaffold(pagerState = pagerState) {
                        HorizontalPager(
                            state = pagerState,
                            flingBehavior = PagerDefaults.snapFlingBehavior(
                                state = pagerState,
                                maxFlingPages = 1,
                                snapPositionalThreshold = PagerScaffoldDefaults.HighSnapPositionalThreshold,
                                snapAnimationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                            ),
                            rotaryScrollableBehavior = null,
                        ) { page ->
                            AnimatedPage(pageIndex = page, pagerState = pagerState) {
                                when (page) {
                                    0 -> MainControlScreen(
                                        uiState = uiState,
                                        onStartOrReconnect = onStartOrReconnect,
                                        onStopService = onStopService,
                                        onToggleRelayPaused = onToggleRelayPaused,
                                        onToggleAntiLost = onToggleAntiLost,
                                        onCycleAntiLostDelay = onCycleAntiLostDelay,
                                        onToggleLiquidGlass = onToggleLiquidGlass,
                                        onCyclePerformanceMode = onCyclePerformanceMode,
                                        onOpenWatchFaceConfig = onOpenWatchFaceConfig,
                                        onRequestBatteryOptimization = onRequestBatteryOptimization,
                                    )

                                    1 -> MediaControlScreen(
                                        uiState = uiState,
                                        onMediaCommand = onMediaCommand,
                                    )

                                    else -> WallpaperServerScreen(
                                        serverState = uiState.httpServer,
                                        onToggleServer = onToggleHttpServer,
                                        onOpenWatchFaceConfig = onOpenWatchFaceConfig,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun bleStatusVisual(status: BleConnectionStatus, antiLostActive: Boolean): Pair<ImageVector, Color> {
    val scheme = MaterialTheme.colorScheme
    return remember(status, antiLostActive, scheme) {
        when {
            antiLostActive -> Icons.Rounded.BluetoothDisabled to scheme.error
            status == BleConnectionStatus.CONNECTED -> Icons.Rounded.BluetoothConnected to scheme.secondary
            status == BleConnectionStatus.BLUETOOTH_OFF ||
                status == BleConnectionStatus.STOPPED ||
                status == BleConnectionStatus.DISCONNECTED -> Icons.Rounded.BluetoothDisabled to scheme.error
            else -> Icons.Rounded.BluetoothSearching to scheme.tertiary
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
            val batteryPart = uiState.runtime.iphoneBatteryPercent?.let { " · Pin $it%" }.orEmpty()
            Text(
                text = "Chưa đọc: ${uiState.runtime.unreadCount}$batteryPart",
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
    onToggleAntiLost: (Boolean) -> Unit,
    onCycleAntiLostDelay: () -> Unit,
    onToggleLiquidGlass: (Boolean) -> Unit,
    onCyclePerformanceMode: () -> Unit,
    onOpenWatchFaceConfig: () -> Unit,
    onRequestBatteryOptimization: () -> Unit,
) {
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    val recentLogs = remember(uiState.runtime.logs) {
        uiState.runtime.logs
            .takeLast(8)
            .joinToString("\n")
            .ifBlank { "Chưa có sự kiện BLE" }
    }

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
            item(key = "header", contentType = "header") {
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

            item(key = "status_card", contentType = "status_card") {
                val (statusIcon, statusTint) = bleStatusVisual(
                    status = uiState.runtime.connectionStatus,
                    antiLostActive = uiState.runtime.antiLostAlertActive,
                )
                val subtitle = remember(
                    uiState.runtime.deviceName,
                    uiState.runtime.receivedCount,
                    uiState.runtime.filteredCount,
                    uiState.runtime.droppedDuplicateCount,
                ) {
                    buildString {
                        uiState.runtime.deviceName?.takeIf { it.isNotBlank() }?.let {
                            append(it)
                            append(" · ")
                        }
                        append("Nhận ${uiState.runtime.receivedCount}")
                        if (uiState.runtime.filteredCount > 0) {
                            append(" · Lọc ${uiState.runtime.filteredCount}")
                        }
                        if (uiState.runtime.droppedDuplicateCount > 0) {
                            append(" · Trùng ${uiState.runtime.droppedDuplicateCount}")
                        }
                    }
                }
                TitleCard(
                    onClick = onStartOrReconnect,
                    title = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = statusIcon,
                                contentDescription = uiState.runtime.connectionStatus.label,
                                tint = statusTint,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = uiState.runtime.connectionStatus.label,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    },
                    subtitle = {
                        Text(
                            text = subtitle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    colors = CardDefaults.cardColors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(CardDefaults.minimumVerticalListContentPadding)
                        .liquidGlassSurface(),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(
                        text = "${uiState.runtime.statusDetail} · Bấm kết nối/thử lại",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    uiState.runtime.iphoneBatteryPercent?.let { battery ->
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.BatteryStd,
                                contentDescription = "Pin iPhone",
                                tint = if (battery <= 20) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.secondary
                                },
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "Pin iPhone: $battery%",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }
            }

            item(key = "health_battery_card", contentType = "card") {
                val watchBatt = uiState.runtime.watchBatteryPercent
                val hr = uiState.runtime.watchHeartRate
                val steps = uiState.runtime.watchStepCount
                Card(
                    onClick = {},
                    enabled = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(CardDefaults.minimumVerticalListContentPadding)
                        .liquidGlassSurface(),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Column {
                        Text(
                            text = "Báo pin đồng hồ & Sức khỏe (BLE)",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Pin đồng hồ: ${watchBatt?.let { "$it%" } ?: "Sẵn sàng"} (BLE BAS 0x180F)",
                            style = MaterialTheme.typography.bodyExtraSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (hr != null || steps > 0) {
                            Text(
                                text = "Sức khỏe: ${hr?.let { "$it BPM" } ?: "--"} · $steps bước",
                                style = MaterialTheme.typography.bodyExtraSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            item(key = "relay_pause", contentType = "switch") {
                SwitchButton(
                    checked = !uiState.relayPaused,
                    onCheckedChange = { enabled -> onToggleRelayPaused(!enabled) },
                    label = {
                        Text(
                            text = if (uiState.relayPaused) "Tạm dừng" else "Chuyển tiếp",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    secondaryLabel = {
                        Text(
                            text = if (uiState.relayPaused) "Chạm tiếp tục" else "Tất cả app iPhone",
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

            item(key = "anti_lost_toggle", contentType = "switch") {
                SwitchButton(
                    checked = uiState.antiLostEnabled,
                    onCheckedChange = onToggleAntiLost,
                    label = { Text("Anti-lost", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    secondaryLabel = {
                        Text(
                            text = if (uiState.antiLostEnabled) {
                                "Rung sau ${uiState.antiLostDelaySeconds}s"
                            } else {
                                "Đã tắt"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    icon = {
                        Icon(
                            imageVector = Icons.Rounded.Vibration,
                            contentDescription = "Chống mất kết nối",
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                )
            }

            if (uiState.antiLostEnabled) {
                item(key = "anti_lost_delay", contentType = "button") {
                    Button(
                        onClick = onCycleAntiLostDelay,
                        colors = ButtonDefaults.filledTonalButtonColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec),
                    ) {
                        Text(
                            text = "Độ trễ: ${uiState.antiLostDelaySeconds} giây",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            item(key = "glass_header", contentType = "header") {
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
                    Text("Giao diện & Hiệu ứng", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }

            item(key = "liquid_glass_toggle", contentType = "switch") {
                SwitchButton(
                    checked = uiState.liquidGlassEnabled,
                    onCheckedChange = onToggleLiquidGlass,
                    label = { Text("Kính lỏng", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    secondaryLabel = {
                        Text(
                            text = if (uiState.liquidGlassEnabled) {
                                "Mức: ${uiState.performanceStatus.effectiveTier.label}"
                            } else {
                                "Tắt · Tối ưu pin"
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    icon = {
                        Icon(Icons.Rounded.AutoAwesome, contentDescription = "Hiệu ứng kính lỏng")
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                )
            }

            if (uiState.liquidGlassEnabled) {
                item(key = "perf_mode_cycle", contentType = "button") {
                    Button(
                        onClick = onCyclePerformanceMode,
                        colors = ButtonDefaults.filledTonalButtonColors(),
                        icon = {
                            Icon(Icons.Rounded.Speed, contentDescription = "Mức hiệu ứng")
                        },
                        secondaryLabel = {
                            Text(
                                text = uiState.performanceStatus.reason,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec),
                    ) {
                        Text(
                            text = "Hiệu ứng: ${uiState.performanceStatus.mode.label}",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            item(key = "watchface_config", contentType = "button") {
                Button(
                    onClick = onOpenWatchFaceConfig,
                    colors = ButtonDefaults.filledTonalButtonColors(),
                    icon = {
                        Icon(
                            imageVector = Icons.Rounded.Watch,
                            contentDescription = "Mặt đồng hồ",
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(
                        text = "Cấu hình mặt",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            item(key = "service_toggle", contentType = "button") {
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
                        Text("Tắt dịch vụ nền", maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                item(key = "battery_opt", contentType = "button") {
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
                        Text("Bỏ tối ưu pin", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }

            item(key = "log_header", contentType = "header") {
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
                    Text("Nhật ký BLE", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }

            item(key = "log_card", contentType = "log_card") {
                Card(
                    onClick = {},
                    enabled = false,
                    colors = CardDefaults.cardColors(containerColor = Color.Transparent),
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(CardDefaults.minimumVerticalListContentPadding)
                        .liquidGlassSurface(),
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

@Composable
private fun MediaControlScreen(
    uiState: WearAncsUiState,
    onMediaCommand: (Byte) -> Unit,
) {
    val media = uiState.runtime.mediaState
    val connected = uiState.runtime.connectionStatus == BleConnectionStatus.CONNECTED
    val (statusIcon, statusTint) = bleStatusVisual(
        status = uiState.runtime.connectionStatus,
        antiLostActive = uiState.runtime.antiLostAlertActive,
    )
    val haptics = LocalHapticFeedback.current

    val targetVolume = (media.volume ?: 0.5f).coerceIn(0f, 1f)
    val animatedVolume by animateFloatAsState(
        targetValue = targetVolume,
        animationSpec = tween(durationMillis = 180),
        label = "VolumeSmoothAnimation",
    )

    ScreenScaffold { contentPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(contentPadding)
                .padding(horizontal = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .liquidGlassSurface(LiquidGlassDefaults.PillShape)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Icon(
                    imageVector = statusIcon,
                    contentDescription = uiState.runtime.connectionStatus.label,
                    tint = statusTint,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = uiState.runtime.iphoneBatteryPercent?.let { "Pin $it%" } ?: "Media",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            Spacer(modifier = Modifier.height(6.dp))

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier
                    .fillMaxWidth()
                    .liquidGlassSurface()
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Text(
                    text = media.title.ifBlank { if (connected) "Chưa phát nhạc" else "Chưa kết nối" },
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = media.artist.ifBlank { if (connected) "Mở nhạc trên iPhone" else "Vuốt trái để kết nối" },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilledTonalIconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onMediaCommand(AmsParser.CMD_PREVIOUS_TRACK)
                    },
                    enabled = connected,
                ) {
                    Icon(Icons.Rounded.SkipPrevious, contentDescription = "Bài trước")
                }

                FilledIconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onMediaCommand(AmsParser.CMD_TOGGLE_PLAY_PAUSE)
                    },
                    enabled = connected,
                ) {
                    Icon(
                        imageVector = if (media.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = if (media.isPlaying) "Tạm dừng" else "Phát",
                    )
                }

                FilledTonalIconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        onMediaCommand(AmsParser.CMD_NEXT_TRACK)
                    },
                    enabled = connected,
                ) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = "Bài tiếp")
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth(0.92f),
            ) {
                FilledTonalIconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onMediaCommand(AmsParser.CMD_VOLUME_DOWN)
                    },
                    enabled = connected,
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.VolumeDown,
                        contentDescription = "Giảm âm lượng",
                        modifier = Modifier.size(18.dp),
                    )
                }

                Box(
                    modifier = Modifier.weight(1f),
                    contentAlignment = Alignment.Center,
                ) {
                    LinearProgressIndicator(
                        progress = { animatedVolume },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(14.dp)
                            .clip(RoundedCornerShape(8.dp)),
                    )
                    Text(
                        text = "${(animatedVolume * 100).toInt()}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimary,
                        maxLines = 1,
                    )
                }

                FilledTonalIconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onMediaCommand(AmsParser.CMD_VOLUME_UP)
                    },
                    enabled = connected,
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Rounded.VolumeUp,
                        contentDescription = "Tăng âm lượng",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun WallpaperServerScreen(
    serverState: HttpServerUiState,
    onToggleServer: () -> Unit,
    onOpenWatchFaceConfig: () -> Unit,
) {
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()
    var qrBitmap by remember { mutableStateOf<ImageBitmap?>(null) }

    LaunchedEffect(serverState.url) {
        val url = serverState.url
        if (url != null) {
            qrBitmap = withContext(Dispatchers.Default) {
                QrCodeGenerator.generate(url, sizePx = 220)?.asImageBitmap()
            }
        } else {
            qrBitmap = null
        }
    }

    ScreenScaffold(
        scrollState = listState,
        scrollIndicator = {
            if (!LocalScrollCaptureInProgress.current) {
                ScrollIndicator(state = listState, modifier = Modifier.align(Alignment.CenterEnd))
            }
        },
    ) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding,
            modifier = Modifier.fillMaxSize(),
        ) {
            item(key = "srv_header", contentType = "header") {
                ListHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text("Ảnh nền Wi-Fi", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }

            val currentQr = qrBitmap
            if (serverState.running && currentQr != null && serverState.url != null) {
                item(key = "srv_qr", contentType = "qr") {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .liquidGlassSurface()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(82.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color.White)
                                .padding(3.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(
                                bitmap = currentQr,
                                contentDescription = "Mã QR tải ảnh nền",
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = serverState.url,
                            style = MaterialTheme.typography.bodyExtraSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        val min = serverState.secondsRemaining / 60
                        val sec = serverState.secondsRemaining % 60
                        Text(
                            text = String.format(Locale.US, "Tự tắt: %02d:%02d", min, sec),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    }
                }
            } else {
                item(key = "srv_info", contentType = "info") {
                    Card(
                        onClick = onToggleServer,
                        colors = CardDefaults.cardColors(containerColor = Color.Transparent),
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(CardDefaults.minimumVerticalListContentPadding)
                            .liquidGlassSurface(),
                        transformation = SurfaceTransformation(transformationSpec),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Rounded.QrCode2,
                                contentDescription = "QR",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = serverState.statusMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            item(key = "srv_toggle", contentType = "button") {
                Button(
                    onClick = onToggleServer,
                    colors = if (serverState.running) {
                        ButtonDefaults.filledTonalButtonColors()
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                    icon = {
                        Icon(
                            imageVector = if (serverState.running) Icons.Rounded.Stop else Icons.Rounded.Wifi,
                            contentDescription = "Bật tắt HTTP server",
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text(
                        text = if (serverState.running) "Tắt Server" else "Bật Server Upload",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            item(key = "srv_wf_cfg", contentType = "button") {
                Button(
                    onClick = onOpenWatchFaceConfig,
                    colors = ButtonDefaults.filledTonalButtonColors(),
                    icon = {
                        Icon(Icons.Rounded.Watch, contentDescription = "Cấu hình mặt")
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                ) {
                    Text("Màu & kiểu kim", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

private fun previewUiState(
    serverRunning: Boolean = false,
    liquidGlassEnabled: Boolean = true,
) = WearAncsUiState(
    runtime = AncsUiRuntimeState(
        serviceRunning = true,
        watchBluetoothEnabled = true,
        connectionStatus = BleConnectionStatus.CONNECTED,
        statusDetail = "Sẵn sàng nhận thông báo iPhone",
        deviceName = "Bizonx",
        iphoneBatteryPercent = 82,
        unreadCount = 4,
        mediaState = AmsMediaState(
            available = true,
            title = "Chúng Ta Của Tương Lai",
            artist = "Sơn Tùng M-TP",
            isPlaying = true,
            volume = 0.65f,
        ),
        receivedCount = 12,
        filteredCount = 2,
        logs = listOf(
            "10:21:03 GATT Client đã kết nối",
            "10:21:04 Pin iPhone: 82%",
            "10:21:04 Đã xếp hàng đăng ký AMS",
            "10:21:15 Nhận [Zalo]: Tin nhắn mới",
        ),
    ),
    httpServer = if (serverRunning) {
        HttpServerUiState(
            running = true,
            url = "http://192.168.1.42:8080/",
            secondsRemaining = 165,
            statusMessage = "Quét QR bằng Camera iPhone",
        )
    } else {
        HttpServerUiState()
    },
    relayPaused = false,
    antiLostEnabled = true,
    antiLostDelaySeconds = 15,
    liquidGlassEnabled = liquidGlassEnabled,
    performanceStatus = AdaptivePerformanceStatus(
        effectiveTier = if (liquidGlassEnabled) EffectiveGlassTier.FROSTED else EffectiveGlassTier.OFF,
        reason = if (liquidGlassEnabled) "Auto -> Frosted (2.0 GB · 4 nhân)" else "Đã tắt thủ công (tiết kiệm pin)",
    ),
    ignoringBatteryOptimizations = true,
    hasPermissions = true,
)

@WearPreviewDevices
@Composable
private fun WearAncsMainPreview() {
    CompositionLocalProvider(LocalLiquidGlassStyle provides LiquidGlassDefaults.FrostedStyle) {
        WearAncsApp(
            uiState = previewUiState(liquidGlassEnabled = true),
            onStartOrReconnect = {},
            onStopService = {},
            onToggleRelayPaused = {},
            onToggleAntiLost = {},
            onCycleAntiLostDelay = {},
            onToggleLiquidGlass = {},
            onCyclePerformanceMode = {},
            onMediaCommand = {},
            onToggleHttpServer = {},
            onOpenWatchFaceConfig = {},
            onRequestBatteryOptimization = {},
            initialPage = 0,
        )
    }
}

@WearPreviewDevices
@Composable
private fun WearAncsMediaPreview() {
    CompositionLocalProvider(LocalLiquidGlassStyle provides LiquidGlassDefaults.FrostedStyle) {
        WearAncsApp(
            uiState = previewUiState(),
            onStartOrReconnect = {},
            onStopService = {},
            onToggleRelayPaused = {},
            onToggleAntiLost = {},
            onCycleAntiLostDelay = {},
            onToggleLiquidGlass = {},
            onCyclePerformanceMode = {},
            onMediaCommand = {},
            onToggleHttpServer = {},
            onOpenWatchFaceConfig = {},
            onRequestBatteryOptimization = {},
            initialPage = 1,
        )
    }
}

@WearPreviewDevices
@Composable
private fun WearAncsServerPreview() {
    CompositionLocalProvider(LocalLiquidGlassStyle provides LiquidGlassDefaults.FrostedStyle) {
        WearAncsApp(
            uiState = previewUiState(serverRunning = true),
            onStartOrReconnect = {},
            onStopService = {},
            onToggleRelayPaused = {},
            onToggleAntiLost = {},
            onCycleAntiLostDelay = {},
            onToggleLiquidGlass = {},
            onCyclePerformanceMode = {},
            onMediaCommand = {},
            onToggleHttpServer = {},
            onOpenWatchFaceConfig = {},
            onRequestBatteryOptimization = {},
            initialPage = 2,
        )
    }
}
