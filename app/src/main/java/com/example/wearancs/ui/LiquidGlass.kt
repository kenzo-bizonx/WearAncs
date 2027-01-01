package com.example.wearancs.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * Style bề mặt phẳng tối ưu tuyệt đối cho chip Wear OS cũ / tiến trình thấp:
 * - Nền OLED đen thuần + container tối tương phản cao (0% gradient shader pass).
 * - Zero allocation, zero specular line drawing pass, siêu nhẹ trên chip Wear OS 3.0+.
 */
object FlatUiDefaults {
    val CardShape: Shape = RoundedCornerShape(20.dp)
    val PillShape: Shape = RoundedCornerShape(50)

    val SurfaceColor = Color(0xFF161920)
    val BorderColor = Color(0xFF282D38)
    val BorderWidth = 1.dp
}

@Composable
fun Modifier.liquidGlassSurface(
    shape: Shape = FlatUiDefaults.CardShape,
): Modifier {
    return this
        .clip(shape)
        .background(FlatUiDefaults.SurfaceColor, shape)
        .border(width = FlatUiDefaults.BorderWidth, color = FlatUiDefaults.BorderColor, shape = shape)
}
