package com.example.wearancs.watchface

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.view.SurfaceHolder
import androidx.wear.watchface.ComplicationSlotsManager
import androidx.wear.watchface.DrawMode
import androidx.wear.watchface.Renderer
import androidx.wear.watchface.WatchState
import androidx.wear.watchface.style.CurrentUserStyleRepository
import com.example.wearancs.data.WatchFaceConfig
import com.example.wearancs.data.WatchFaceHandStyle
import java.io.File
import java.time.ZonedDateTime
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Renderer tối ưu pin & hiệu năng cho chip Wear OS cấu hình thấp:
 * - Cache toàn bộ lớp nền (ảnh nền downsample + vòng kính lỏng + vạch giờ) vào 1 Bitmap duy nhất,
 *   chỉ dựng lại khi cấu hình hoặc ảnh nền thay đổi.
 * - Không dùng BlurMaskFilter hay ShadowLayer khi vẽ từng frame.
 * - Ambient mode thuần đen OLED, nét mảnh tiết kiệm pin và chống lưu ảnh.
 */
class LiquidGlassWatchFaceRenderer(
    private val context: Context,
    surfaceHolder: SurfaceHolder,
    watchState: WatchState,
    private val complicationSlotsManager: ComplicationSlotsManager,
    currentUserStyleRepository: CurrentUserStyleRepository,
    initialConfig: WatchFaceConfig,
) : Renderer.CanvasRenderer2<LiquidGlassWatchFaceRenderer.SharedAssets>(
    surfaceHolder = surfaceHolder,
    currentUserStyleRepository = currentUserStyleRepository,
    watchState = watchState,
    canvasType = androidx.wear.watchface.CanvasType.HARDWARE,
    interactiveDrawModeUpdateDelayMillis = 1000L, // 1 FPS sắc nét & rất tiết kiệm pin
    clearWithBackgroundTintBeforeRenderingHighlightLayer = true,
) {
    class SharedAssets : Renderer.SharedAssets {
        override fun onDestroy() = Unit
    }

    @Volatile
    private var config: WatchFaceConfig = initialConfig

    private var cachedBgBitmap: Bitmap? = null
    private var cachedBgKey: String = ""

    // ---- Pre-allocated Paints (zero allocation per frame) ----
    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val handPrimaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val handAccentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val handSpecPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.argb(145, 255, 255, 255)
    }
    private val pivotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val digitalTimePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val digitalDatePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }
    private val ambientBgPaint = Paint().apply { color = Color.BLACK }
    private val capsulePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(38, 255, 255, 255)
    }
    private val capsuleBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
        color = Color.argb(95, 255, 255, 255)
    }
    private val compBoundsRect = RectF()

    override suspend fun createSharedAssets(): SharedAssets = SharedAssets()

    fun updateConfig(newConfig: WatchFaceConfig) {
        if (config == newConfig) return
        config = newConfig
        invalidate()
    }

    override fun render(
        canvas: Canvas,
        bounds: Rect,
        zonedDateTime: ZonedDateTime,
        sharedAssets: SharedAssets,
    ) {
        val cfg = config
        val isAmbient = renderParameters.drawMode == DrawMode.AMBIENT
        val cx = bounds.exactCenterX()
        val cy = bounds.exactCenterY()
        val radius = min(bounds.width(), bounds.height()) / 2f

        if (isAmbient) {
            canvas.drawRect(bounds, ambientBgPaint)
        } else {
            val bg = ensureBackgroundBitmap(bounds.width(), bounds.height(), cfg)
            canvas.drawBitmap(bg, bounds.left.toFloat(), bounds.top.toFloat(), bitmapPaint)
            drawComplicationCapsules(canvas, bounds, cfg)
        }

        // Vẽ 2 slot Complication (Pin iPhone & Số thông báo chưa đọc)
        for ((_, complication) in complicationSlotsManager.complicationSlots) {
            if (complication.enabled) {
                complication.render(canvas, zonedDateTime, renderParameters)
            }
        }

        // Vẽ kim hoặc số kính lỏng
        if (cfg.handStyle == WatchFaceHandStyle.DIGITAL_GLASS) {
            drawDigitalClock(canvas, cx, cy, radius, zonedDateTime, cfg, isAmbient)
        } else {
            drawAnalogHands(canvas, cx, cy, radius, zonedDateTime, cfg, isAmbient)
        }
    }

    override fun renderHighlightLayer(
        canvas: Canvas,
        bounds: Rect,
        zonedDateTime: ZonedDateTime,
        sharedAssets: SharedAssets,
    ) {
        canvas.drawColor(renderParameters.highlightLayer?.backgroundTint ?: Color.TRANSPARENT)
        for ((_, complication) in complicationSlotsManager.complicationSlots) {
            if (complication.enabled) {
                complication.renderHighlightLayer(canvas, zonedDateTime, renderParameters)
            }
        }
    }

    private fun drawComplicationCapsules(canvas: Canvas, bounds: Rect, cfg: WatchFaceConfig) {
        if (!cfg.liquidGlassEnabled) return
        val w = bounds.width().toFloat()
        val h = bounds.height().toFloat()
        val r = min(w, h) * 0.135f
        val leftCx = w * 0.255f
        val rightCx = w * 0.745f
        val cy = h * 0.50f

        compBoundsRect.set(leftCx - r, cy - r, leftCx + r, cy + r)
        canvas.drawOval(compBoundsRect, capsulePaint)
        canvas.drawOval(compBoundsRect, capsuleBorderPaint)

        compBoundsRect.set(rightCx - r, cy - r, rightCx + r, cy + r)
        canvas.drawOval(compBoundsRect, capsulePaint)
        canvas.drawOval(compBoundsRect, capsuleBorderPaint)
    }

    private fun drawAnalogHands(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        now: ZonedDateTime,
        cfg: WatchFaceConfig,
        isAmbient: Boolean,
    ) {
        val hour = now.hour % 12
        val minute = now.minute
        val second = now.second

        val hourAngle = Math.toRadians(((hour + minute / 60f) * 30f - 90f).toDouble())
        val minAngle = Math.toRadians(((minute + second / 60f) * 6f - 90f).toDouble())
        val isBold = cfg.handStyle == WatchFaceHandStyle.BOLD_SPORT

        val hourLen = radius * 0.46f
        val minLen = radius * 0.69f

        handPrimaryPaint.color = if (isAmbient) Color.argb(210, 255, 255, 255) else Color.WHITE
        handPrimaryPaint.strokeWidth = when {
            isAmbient -> 4f
            isBold -> 12f
            else -> 7f
        }
        val hx = cx + cos(hourAngle).toFloat() * hourLen
        val hy = cy + sin(hourAngle).toFloat() * hourLen
        canvas.drawLine(cx, cy, hx, hy, handPrimaryPaint)

        handAccentPaint.color = if (isAmbient) Color.argb(180, 255, 255, 255) else cfg.accent.primaryArgb
        handAccentPaint.strokeWidth = when {
            isAmbient -> 3f
            isBold -> 8f
            else -> 4.8f
        }
        val mx = cx + cos(minAngle).toFloat() * minLen
        val my = cy + sin(minAngle).toFloat() * minLen
        canvas.drawLine(cx, cy, mx, my, handAccentPaint)

        if (!isAmbient && cfg.liquidGlassEnabled) {
            handSpecPaint.strokeWidth = if (isBold) 2.2f else 1.5f
            canvas.drawLine(cx, cy, hx, hy, handSpecPaint)
            canvas.drawLine(cx, cy, mx, my, handSpecPaint)
        }

        if (!isAmbient) {
            val secAngle = Math.toRadians((second * 6f - 90f).toDouble())
            val secLen = radius * 0.78f
            handSpecPaint.color = cfg.accent.secondaryArgb
            handSpecPaint.strokeWidth = 2f
            canvas.drawLine(
                cx,
                cy,
                cx + cos(secAngle).toFloat() * secLen,
                cy + sin(secAngle).toFloat() * secLen,
                handSpecPaint,
            )
            handSpecPaint.color = Color.argb(145, 255, 255, 255)
        }

        pivotPaint.color = if (isAmbient) Color.BLACK else Color.WHITE
        canvas.drawCircle(cx, cy, if (isBold) 8f else 6f, pivotPaint)
        pivotPaint.color = if (isAmbient) Color.WHITE else cfg.accent.primaryArgb
        canvas.drawCircle(cx, cy, if (isBold) 4f else 3f, pivotPaint)
    }

    private fun drawDigitalClock(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radius: Float,
        now: ZonedDateTime,
        cfg: WatchFaceConfig,
        isAmbient: Boolean,
    ) {
        val text = String.format(Locale.US, "%02d:%02d", now.hour, now.minute)
        digitalTimePaint.textSize = radius * 0.42f
        digitalTimePaint.color = if (isAmbient) Color.argb(215, 255, 255, 255) else Color.WHITE
        digitalTimePaint.style = if (isAmbient) Paint.Style.STROKE else Paint.Style.FILL
        digitalTimePaint.strokeWidth = 2.5f
        canvas.drawText(text, cx, cy - radius * 0.14f, digitalTimePaint)

        val dateText = String.format(Locale.US, "%02d/%02d", now.dayOfMonth, now.monthValue)
        digitalDatePaint.textSize = radius * 0.14f
        digitalDatePaint.color = if (isAmbient) {
            Color.argb(150, 255, 255, 255)
        } else {
            cfg.accent.primaryArgb
        }
        canvas.drawText(dateText, cx, cy + radius * 0.44f, digitalDatePaint)
    }

    private fun ensureBackgroundBitmap(width: Int, height: Int, cfg: WatchFaceConfig): Bitmap {
        val key = "${width}x${height}_${cfg.accent.id}_${cfg.liquidGlassEnabled}_${cfg.backgroundPath.orEmpty()}"
        val existing = cachedBgBitmap
        if (existing != null && cachedBgKey == key && !existing.isRecycled) {
            return existing
        }

        val bmp = Bitmap.createBitmap(width.coerceAtLeast(1), height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) / 2f

        // 1. Lớp nền: ảnh upload (nếu có) hoặc gradient tối OLED
        val customBg = cfg.backgroundPath?.let { loadScaledWallpaper(it, width, height) }
        if (customBg != null) {
            c.drawBitmap(customBg, 0f, 0f, bitmapPaint)
            customBg.recycle()
            // Phủ scrim tối nhẹ để kim & complication luôn nổi rõ
            c.drawColor(Color.argb(115, 0, 0, 0))
        } else {
            val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    cx,
                    cy * 0.65f,
                    radius * 1.15f,
                    intArrayOf(
                        blendAlpha(cfg.accent.primaryArgb, 58),
                        Color.rgb(10, 14, 26),
                        Color.BLACK,
                    ),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), basePaint)
        }

        // 2. Lớp kính lỏng (fake-glass pre-baked, cực nhẹ cho GPU)
        if (cfg.liquidGlassEnabled) {
            val domePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    cx * 0.72f,
                    cy * 0.48f,
                    radius * 0.9f,
                    intArrayOf(Color.argb(54, 255, 255, 255), Color.TRANSPARENT),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            c.drawCircle(cx, cy, radius * 0.95f, domePaint)

            val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 3f
                shader = LinearGradient(
                    0f,
                    0f,
                    width.toFloat(),
                    height.toFloat(),
                    intArrayOf(
                        Color.argb(140, 255, 255, 255),
                        Color.argb(28, 255, 255, 255),
                        blendAlpha(cfg.accent.secondaryArgb, 130),
                    ),
                    floatArrayOf(0f, 0.5f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
            c.drawCircle(cx, cy, radius - 3f, rimPaint)
        }

        // 3. Vạch chia giờ tối giản
        val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeCap = Paint.Cap.ROUND
            color = Color.argb(165, 255, 255, 255)
        }
        val innerR = radius * 0.84f
        val outerR = radius * 0.92f
        for (i in 0 until 12) {
            val angle = Math.toRadians((i * 30f - 90f).toDouble())
            val isCardinal = i % 3 == 0
            tickPaint.strokeWidth = if (isCardinal) 4f else 2f
            tickPaint.color = if (isCardinal) cfg.accent.primaryArgb else Color.argb(120, 255, 255, 255)
            c.drawLine(
                cx + cos(angle).toFloat() * innerR,
                cy + sin(angle).toFloat() * innerR,
                cx + cos(angle).toFloat() * outerR,
                cy + sin(angle).toFloat() * outerR,
                tickPaint,
            )
        }

        cachedBgBitmap?.recycle()
        cachedBgBitmap = bmp
        cachedBgKey = key
        return bmp
    }

    private fun loadScaledWallpaper(path: String, reqWidth: Int, reqHeight: Int): Bitmap? {
        val file = File(path)
        if (!file.exists()) return null
        return runCatching {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, boundsOpts)
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

            var sampleSize = 1
            while (boundsOpts.outWidth / (sampleSize * 2) >= reqWidth &&
                boundsOpts.outHeight / (sampleSize * 2) >= reqHeight
            ) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565 // Tiết kiệm 50% RAM cho ảnh nền
            }
            val raw = BitmapFactory.decodeFile(path, decodeOpts) ?: return null
            val out = centerCrop(raw, reqWidth, reqHeight)
            if (out !== raw) raw.recycle()
            out
        }.getOrNull()
    }

    private fun centerCrop(source: Bitmap, targetW: Int, targetH: Int): Bitmap {
        val srcRatio = source.width.toFloat() / source.height.toFloat()
        val dstRatio = targetW.toFloat() / targetH.toFloat()
        val cropRect = if (srcRatio > dstRatio) {
            val newW = (source.height * dstRatio).toInt()
            val x = (source.width - newW) / 2
            Rect(x, 0, x + newW, source.height)
        } else {
            val newH = (source.width / dstRatio).toInt()
            val y = (source.height - newH) / 2
            Rect(0, y, source.width, y + newH)
        }
        val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565)
        Canvas(out).drawBitmap(source, cropRect, Rect(0, 0, targetW, targetH), bitmapPaint)
        return out
    }

    private fun blendAlpha(argb: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(argb), Color.green(argb), Color.blue(argb))

    override fun onDestroy() {
        cachedBgBitmap?.recycle()
        cachedBgBitmap = null
        super.onDestroy()
    }

    @Suppress("unused")
    fun getContext(): Context = context
}
