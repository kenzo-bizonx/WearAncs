package com.example.wearancs.ui

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Cấu hình bề mặt kính lỏng chuẩn Visual Style (Soft glass & Frosted glass).
 */
@Immutable
data class LiquidGlassStyle(
    val tier: EffectiveGlassTier,
    val backgroundBrush: Brush,
    val surfaceBrush: Brush,
    val borderBrush: Brush,
    val borderWidth: Dp,
    val drawSpecularHighlight: Boolean,
)

object LiquidGlassDefaults {
    val CardShape: Shape = RoundedCornerShape(22.dp)
    val PillShape: Shape = RoundedCornerShape(50)

    private val FrostedBackground = Brush.radialGradient(
        colors = listOf(Color(0xFF1E325A), Color(0xFF090E1A), Color(0xFF000000)),
    )
    private val SoftBackground = Brush.radialGradient(
        colors = listOf(Color(0xFF162440), Color(0xFF070B14), Color(0xFF000000)),
    )
    private val SolidBlackBackground = SolidColor(Color.Black)

    // Frosted glass: Kính mờ có chiều sâu, tương phản cao, sáng rõ mép trên/trái
    private val FrostedSurface = Brush.linearGradient(
        colors = listOf(Color(0x4DFFFFFF), Color(0x2B89B4F8), Color(0x1FFFFFFF)),
    )
    private val FrostedBorder = Brush.linearGradient(
        colors = listOf(Color(0xFFFFFFFF), Color(0x70FFFFFF), Color(0x2589B4F8)),
    )

    // Soft glass: Viên kính trong suốt nhẹ, gradient chéo êm dịu, viền mỏng mờ đều
    private val SoftSurface = Brush.linearGradient(
        colors = listOf(Color(0x35FFFFFF), Color(0x1889B4F8), Color(0x14FFFFFF)),
    )
    private val SoftBorder = SolidColor(Color(0x60FFFFFF))

    private val OffSurface = SolidColor(Color(0xFF161920))
    private val OffBorder = SolidColor(Color(0xFF282D38))

    val FrostedStyle = LiquidGlassStyle(
        tier = EffectiveGlassTier.FROSTED,
        backgroundBrush = FrostedBackground,
        surfaceBrush = FrostedSurface,
        borderBrush = FrostedBorder,
        borderWidth = 1.5.dp,
        drawSpecularHighlight = true,
    )

    val SoftStyle = LiquidGlassStyle(
        tier = EffectiveGlassTier.SOFT,
        backgroundBrush = SoftBackground,
        surfaceBrush = SoftSurface,
        borderBrush = SoftBorder,
        borderWidth = 1.dp,
        drawSpecularHighlight = true,
    )

    val OffStyle = LiquidGlassStyle(
        tier = EffectiveGlassTier.OFF,
        backgroundBrush = SolidBlackBackground,
        surfaceBrush = OffSurface,
        borderBrush = OffBorder,
        borderWidth = 0.5.dp,
        drawSpecularHighlight = false,
    )

    fun styleFor(tier: EffectiveGlassTier): LiquidGlassStyle = when (tier) {
        EffectiveGlassTier.FROSTED -> FrostedStyle
        EffectiveGlassTier.SOFT -> SoftStyle
        EffectiveGlassTier.OFF -> OffStyle
    }

    internal val SpecularColor = Color(0x99FFFFFF)
}

val LocalLiquidGlassStyle = compositionLocalOf { LiquidGlassDefaults.FrostedStyle }

/**
 * Modifier bề mặt kính lỏng chuẩn Soft & Frosted Glass.
 * Tối ưu 60 FPS mượt mà với drawWithCache và 0 allocation.
 */
@Composable
fun Modifier.liquidGlassSurface(
    shape: Shape = LiquidGlassDefaults.CardShape,
    style: LiquidGlassStyle = LocalLiquidGlassStyle.current,
): Modifier {
    return this.then(
        remember(shape, style) {
            Modifier
                .clip(shape)
                .drawWithCache {
                    val outline = shape.createOutline(size, layoutDirection, this)
                    val strokeWidthPx = style.borderWidth.toPx()
                    val stroke = Stroke(width = strokeWidthPx)
                    val specularInset = size.width * 0.12f
                    val specularColor = LiquidGlassDefaults.SpecularColor

                    onDrawWithContent {
                        drawOutlineInternal(outline, style.surfaceBrush, Fill)
                        drawContent()
                        drawOutlineInternal(outline, style.borderBrush, stroke)
                        if (style.drawSpecularHighlight) {
                            drawLine(
                                color = specularColor,
                                start = Offset(specularInset, 1.5f),
                                end = Offset(size.width - specularInset, 1.5f),
                                strokeWidth = 1.8f,
                            )
                        }
                    }
                }
        },
    )
}

private fun DrawScope.drawOutlineInternal(
    outline: Outline,
    brush: Brush,
    style: androidx.compose.ui.graphics.drawscope.DrawStyle,
) {
    when (outline) {
        is Outline.Rectangle -> drawRect(
            brush = brush,
            topLeft = outline.rect.topLeft,
            size = outline.rect.size,
            style = style,
        )

        is Outline.Rounded -> {
            val rrr = outline.roundRect
            drawRoundRect(
                brush = brush,
                topLeft = Offset(rrr.left, rrr.top),
                size = Size(rrr.width, rrr.height),
                cornerRadius = CornerRadius(rrr.topRightCornerRadius.x, rrr.topRightCornerRadius.y),
                style = style,
            )
        }

        is Outline.Generic -> drawPath(
            path = outline.path,
            brush = brush,
            style = style,
        )
    }
}
