package com.example.wearancs.watchface

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalScrollCaptureInProgress
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.RadioButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.ui.tooling.preview.WearPreviewDevices
import com.example.wearancs.data.AncsPreferencesRepository
import com.example.wearancs.data.AncsPreferencesSnapshot
import com.example.wearancs.data.WatchFaceAccent
import com.example.wearancs.data.WatchFaceConfig
import com.example.wearancs.data.WatchFaceHandStyle
import com.example.wearancs.server.WallpaperHttpServer
import com.example.wearancs.ui.WearAncsTheme
import kotlinx.coroutines.launch

/**
 * Activity cấu hình màu nhấn, kiểu kim, hiệu ứng kính lỏng và xóa ảnh nền ngay trên đồng hồ.
 */
class WatchFaceConfigActivity : ComponentActivity() {

    private lateinit var preferencesRepo: AncsPreferencesRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        preferencesRepo = AncsPreferencesRepository(applicationContext)

        setContent {
            val prefs by preferencesRepo.snapshotFlow.collectAsStateWithLifecycle(
                initialValue = AncsPreferencesSnapshot(),
            )
            WatchFaceConfigScreen(
                config = prefs.watchFaceConfig,
                onSelectAccent = { accent ->
                    lifecycleScope.launch { preferencesRepo.setWatchFaceAccent(accent) }
                },
                onSelectHandStyle = { style ->
                    lifecycleScope.launch { preferencesRepo.setWatchFaceHandStyle(style) }
                },
                onToggleLiquidGlass = { enabled ->
                    lifecycleScope.launch { preferencesRepo.setWatchFaceLiquidGlass(enabled) }
                },
                onResetBackground = {
                    lifecycleScope.launch {
                        WallpaperHttpServer.clearAllWallpapers(applicationContext)
                        preferencesRepo.setWatchFaceBackgroundPath(null)
                    }
                },
            )
        }
    }
}

@Composable
internal fun WatchFaceConfigScreen(
    config: WatchFaceConfig,
    onSelectAccent: (WatchFaceAccent) -> Unit,
    onSelectHandStyle: (WatchFaceHandStyle) -> Unit,
    onToggleLiquidGlass: (Boolean) -> Unit,
    onResetBackground: () -> Unit,
) {
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    WearAncsTheme {
        AppScaffold {
            ScreenScaffold(
                scrollState = listState,
                scrollIndicator = {
                    if (!LocalScrollCaptureInProgress.current) {
                        ScrollIndicator(state = listState)
                    }
                },
            ) { contentPadding ->
                TransformingLazyColumn(
                    state = listState,
                    contentPadding = contentPadding,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    item(key = "wf_header", contentType = "header") {
                        ListHeader(
                            modifier = Modifier
                                .fillMaxWidth()
                                .transformedHeight(this, transformationSpec)
                                .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                            transformation = SurfaceTransformation(transformationSpec),
                        ) {
                            Text("Mặt đồng hồ", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    item(key = "wf_glass", contentType = "switch") {
                        SwitchButton(
                            checked = config.liquidGlassEnabled,
                            onCheckedChange = onToggleLiquidGlass,
                            label = { Text("Kính lỏng", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            secondaryLabel = { Text("Phong cách iOS", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .transformedHeight(this, transformationSpec)
                                .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                            transformation = SurfaceTransformation(transformationSpec),
                        )
                    }

                    item(key = "hand_header", contentType = "header") {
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
                            Text("Kiểu kim", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    items(
                        items = WatchFaceHandStyle.entries,
                        key = { "hand_${it.id}" },
                        contentType = { "radio" },
                    ) { style ->
                        RadioButton(
                            selected = config.handStyle == style,
                            onSelect = { onSelectHandStyle(style) },
                            label = { Text(style.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .transformedHeight(this, transformationSpec)
                                .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                            transformation = SurfaceTransformation(transformationSpec),
                        )
                    }

                    item(key = "accent_header", contentType = "header") {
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
                            Text("Màu nhấn", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }

                    items(
                        items = WatchFaceAccent.entries,
                        key = { "accent_${it.id}" },
                        contentType = { "radio_color" },
                    ) { accent ->
                        RadioButton(
                            selected = config.accent == accent,
                            onSelect = { onSelectAccent(accent) },
                            icon = {
                                Box(
                                    modifier = Modifier
                                        .size(18.dp)
                                        .clip(CircleShape)
                                        .background(Color(accent.primaryArgb)),
                                )
                            },
                            label = { Text(accent.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .transformedHeight(this, transformationSpec)
                                .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                            transformation = SurfaceTransformation(transformationSpec),
                        )
                    }

                    if (!config.backgroundPath.isNullOrBlank()) {
                        item(key = "reset_bg", contentType = "button") {
                            Button(
                                onClick = onResetBackground,
                                colors = ButtonDefaults.filledTonalButtonColors(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .transformedHeight(this, transformationSpec)
                                    .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                                transformation = SurfaceTransformation(transformationSpec),
                            ) {
                                Text("Xóa ảnh nền", maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        }
    }
}

@WearPreviewDevices
@Composable
private fun WatchFaceConfigPreview() {
    WatchFaceConfigScreen(
        config = WatchFaceConfig(
            accent = WatchFaceAccent.ICE_BLUE,
            handStyle = WatchFaceHandStyle.SLIM_GLASS,
            liquidGlassEnabled = true,
            backgroundPath = "/mock/bg.jpg",
        ),
        onSelectAccent = {},
        onSelectHandStyle = {},
        onToggleLiquidGlass = {},
        onResetBackground = {},
    )
}
