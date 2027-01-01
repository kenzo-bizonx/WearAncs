package com.example.wearancs.data

import androidx.compose.runtime.Immutable

/**
 * Các tông màu nhấn theo phong cách kính lỏng (Liquid Glass) cho mặt đồng hồ.
 */
enum class WatchFaceAccent(
    val id: String,
    val label: String,
    val primaryArgb: Int,
    val secondaryArgb: Int,
) {
    ICE_BLUE("ice_blue", "Xanh băng", 0xFF8AB4F8.toInt(), 0xFF4FC3F7.toInt()),
    MINT_GLASS("mint", "Bạc hà", 0xFF9CD4B6.toInt(), 0xFF69F0AE.toInt()),
    SUNSET_AMBER("amber", "Hổ phách", 0xFFFFB77C.toInt(), 0xFFFF8A65.toInt()),
    AURORA_VIOLET("violet", "Tím cực quang", 0xFFD0BCFF.toInt(), 0xFFEA80FC.toInt()),
    PURE_SILVER("silver", "Bạc lỏng", 0xFFE6ECF5.toInt(), 0xFF9FB2CC.toInt());

    companion object {
        fun fromId(id: String?): WatchFaceAccent =
            entries.firstOrNull { it.id == id } ?: ICE_BLUE
    }
}

/**
 * Kiểu kim / hiển thị giờ trên mặt đồng hồ.
 */
enum class WatchFaceHandStyle(
    val id: String,
    val label: String,
) {
    SLIM_GLASS("slim", "Kim thanh"),
    BOLD_SPORT("bold", "Kim thể thao"),
    DIGITAL_GLASS("digital", "Số kính lỏng");

    companion object {
        fun fromId(id: String?): WatchFaceHandStyle =
            entries.firstOrNull { it.id == id } ?: SLIM_GLASS
    }
}

/**
 * Cấu hình bền vững cho [com.example.wearancs.watchface.LiquidGlassWatchFaceService].
 */
@Immutable
data class WatchFaceConfig(
    val accent: WatchFaceAccent = WatchFaceAccent.ICE_BLUE,
    val handStyle: WatchFaceHandStyle = WatchFaceHandStyle.SLIM_GLASS,
    val liquidGlassEnabled: Boolean = true,
    val backgroundPath: String? = null,
)
