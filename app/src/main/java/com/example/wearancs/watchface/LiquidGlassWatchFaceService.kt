package com.example.wearancs.watchface

import android.content.ComponentName
import android.graphics.Color
import android.graphics.RectF
import android.view.SurfaceHolder
import androidx.wear.watchface.CanvasComplicationFactory
import androidx.wear.watchface.ComplicationSlot
import androidx.wear.watchface.ComplicationSlotsManager
import androidx.wear.watchface.WatchFace
import androidx.wear.watchface.WatchFaceService
import androidx.wear.watchface.WatchFaceType
import androidx.wear.watchface.WatchState
import androidx.wear.watchface.complications.ComplicationSlotBounds
import androidx.wear.watchface.complications.DefaultComplicationDataSourcePolicy
import androidx.wear.watchface.complications.SystemDataSources
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.rendering.CanvasComplicationDrawable
import androidx.wear.watchface.complications.rendering.ComplicationDrawable
import androidx.wear.watchface.style.CurrentUserStyleRepository
import com.example.wearancs.complication.IphoneBatteryComplicationService
import com.example.wearancs.complication.UnreadCountComplicationService
import com.example.wearancs.data.AncsPreferencesRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * WatchFaceService hiện đại kiểu Liquid Glass với 2 slot Complication mặc định:
 * - Slot trái (9h): % Pin iPhone ([IphoneBatteryComplicationService])
 * - Slot phải (3h): Số thông báo chưa đọc ([UnreadCountComplicationService])
 */
class LiquidGlassWatchFaceService : WatchFaceService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun createComplicationSlotsManager(
        currentUserStyleRepository: CurrentUserStyleRepository,
    ): ComplicationSlotsManager {
        val complicationDrawable = ComplicationDrawable(this).apply {
            activeStyle.apply {
                textColor = Color.WHITE
                titleColor = Color.argb(200, 220, 230, 250)
                rangedValuePrimaryColor = Color.parseColor("#8AB4F8")
                rangedValueSecondaryColor = Color.argb(60, 255, 255, 255)
                borderColor = Color.TRANSPARENT
                backgroundColor = Color.TRANSPARENT
            }
            ambientStyle.apply {
                textColor = Color.argb(200, 255, 255, 255)
                titleColor = Color.argb(140, 255, 255, 255)
                rangedValuePrimaryColor = Color.argb(180, 255, 255, 255)
                borderColor = Color.TRANSPARENT
                backgroundColor = Color.TRANSPARENT
            }
        }

        val factory = CanvasComplicationFactory { watchState, listener ->
            CanvasComplicationDrawable(complicationDrawable, watchState, listener)
        }

        val batterySlot = ComplicationSlot.createRoundRectComplicationSlotBuilder(
            id = SLOT_IPHONE_BATTERY,
            canvasComplicationFactory = factory,
            supportedTypes = listOf(ComplicationType.RANGED_VALUE, ComplicationType.SHORT_TEXT),
            defaultDataSourcePolicy = DefaultComplicationDataSourcePolicy(
                primaryDataSource = ComponentName(this, IphoneBatteryComplicationService::class.java),
                primaryDataSourceDefaultType = ComplicationType.RANGED_VALUE,
                systemDataSourceFallback = SystemDataSources.DATA_SOURCE_WATCH_BATTERY,
                systemDataSourceFallbackDefaultType = ComplicationType.RANGED_VALUE,
            ),
            bounds = ComplicationSlotBounds(
                RectF(0.125f, 0.37f, 0.385f, 0.63f),
            ),
        ).build()

        val unreadSlot = ComplicationSlot.createRoundRectComplicationSlotBuilder(
            id = SLOT_UNREAD_COUNT,
            canvasComplicationFactory = factory,
            supportedTypes = listOf(ComplicationType.SHORT_TEXT, ComplicationType.RANGED_VALUE),
            defaultDataSourcePolicy = DefaultComplicationDataSourcePolicy(
                primaryDataSource = ComponentName(this, UnreadCountComplicationService::class.java),
                primaryDataSourceDefaultType = ComplicationType.SHORT_TEXT,
                systemDataSourceFallback = SystemDataSources.NO_DATA_SOURCE,
                systemDataSourceFallbackDefaultType = ComplicationType.SHORT_TEXT,
            ),
            bounds = ComplicationSlotBounds(
                RectF(0.615f, 0.37f, 0.875f, 0.63f),
            ),
        ).build()

        return ComplicationSlotsManager(
            listOf(batterySlot, unreadSlot),
            currentUserStyleRepository,
        )
    }

    override suspend fun createWatchFace(
        surfaceHolder: SurfaceHolder,
        watchState: WatchState,
        complicationSlotsManager: ComplicationSlotsManager,
        currentUserStyleRepository: CurrentUserStyleRepository,
    ): WatchFace {
        val repo = AncsPreferencesRepository(applicationContext)
        val initialConfig = repo.getSnapshot().watchFaceConfig

        val renderer = LiquidGlassWatchFaceRenderer(
            context = applicationContext,
            surfaceHolder = surfaceHolder,
            watchState = watchState,
            complicationSlotsManager = complicationSlotsManager,
            currentUserStyleRepository = currentUserStyleRepository,
            initialConfig = initialConfig,
        )

        serviceScope.launch {
            repo.snapshotFlow
                .map { it.watchFaceConfig }
                .distinctUntilChanged()
                .collect { cfg ->
                    renderer.updateConfig(cfg)
                }
        }

        return WatchFace(
            watchFaceType = WatchFaceType.ANALOG,
            renderer = renderer,
        )
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    companion object {
        const val SLOT_IPHONE_BATTERY = 100
        const val SLOT_UNREAD_COUNT = 101
    }
}
