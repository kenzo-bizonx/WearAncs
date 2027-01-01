package com.example.wearancs.parser

import androidx.compose.runtime.Immutable

/**
 * Trạng thái phát nhạc hiện tại nhận từ Apple Media Service (AMS).
 */
@Immutable
data class AmsMediaState(
    val available: Boolean = false,
    val title: String = "",
    val artist: String = "",
    val isPlaying: Boolean = false,
    val volume: Float? = null,
)

/**
 * Kết quả giải mã 1 gói notify từ đặc tính AMS Entity Update.
 */
data class AmsEntityUpdate(
    val entityId: Int,
    val attributeId: Int,
    val flags: Int,
    val value: String,
) {
    val isTruncated: Boolean get() = (flags and AmsParser.ENTITY_UPDATE_FLAG_TRUNCATED) != 0
}

/**
 * Bộ mã hóa / giải mã giao thức nhị phân Apple Media Service (AMS).
 * Hỗ trợ UTF-8 (tên bài/nghệ sĩ tiếng Việt & emoji).
 */
object AmsParser {
    // Remote Command IDs (1 byte)
    const val CMD_PLAY: Byte = 0x00
    const val CMD_PAUSE: Byte = 0x01
    const val CMD_TOGGLE_PLAY_PAUSE: Byte = 0x02
    const val CMD_NEXT_TRACK: Byte = 0x03
    const val CMD_PREVIOUS_TRACK: Byte = 0x04
    const val CMD_VOLUME_UP: Byte = 0x05
    const val CMD_VOLUME_DOWN: Byte = 0x06

    // Entity IDs
    const val ENTITY_PLAYER = 0x00
    const val ENTITY_QUEUE = 0x01
    const val ENTITY_TRACK = 0x02

    // Player Attribute IDs
    const val PLAYER_ATTR_NAME = 0x00
    const val PLAYER_ATTR_PLAYBACK_INFO = 0x01
    const val PLAYER_ATTR_VOLUME = 0x02

    // Track Attribute IDs
    const val TRACK_ATTR_ARTIST = 0x00
    const val TRACK_ATTR_ALBUM = 0x01
    const val TRACK_ATTR_TITLE = 0x02
    const val TRACK_ATTR_DURATION = 0x03

    // EntityUpdate Flags
    const val ENTITY_UPDATE_FLAG_TRUNCATED = 0x01

    /**
     * Lệnh đăng ký theo dõi Player (PlaybackInfo, Volume).
     */
    fun buildRegisterPlayerAttributesCommand(): ByteArray = byteArrayOf(
        ENTITY_PLAYER.toByte(),
        PLAYER_ATTR_PLAYBACK_INFO.toByte(),
        PLAYER_ATTR_VOLUME.toByte(),
    )

    /**
     * Lệnh đăng ký theo dõi Track (Artist, Title).
     */
    fun buildRegisterTrackAttributesCommand(): ByteArray = byteArrayOf(
        ENTITY_TRACK.toByte(),
        TRACK_ATTR_ARTIST.toByte(),
        TRACK_ATTR_TITLE.toByte(),
    )

    /**
     * Lệnh yêu cầu đọc đầy đủ 1 thuộc tính bị cắt ngắn qua Entity Attribute.
     */
    fun buildGetEntityAttributeCommand(entityId: Int, attributeId: Int): ByteArray = byteArrayOf(
        entityId.toByte(),
        attributeId.toByte(),
    )

    /**
     * Giải mã gói notify Entity Update: [EntityID(1), AttributeID(1), Flags(1), Value(UTF-8...)].
     */
    fun parseEntityUpdate(data: ByteArray): AmsEntityUpdate? {
        if (data.size < 3) return null
        val entityId = data[0].toInt() and 0xFF
        val attrId = data[1].toInt() and 0xFF
        val flags = data[2].toInt() and 0xFF
        val value = if (data.size > 3) {
            String(data, 3, data.size - 3, Charsets.UTF_8)
        } else {
            ""
        }
        return AmsEntityUpdate(
            entityId = entityId,
            attributeId = attrId,
            flags = flags,
            value = value,
        )
    }

    /**
     * Áp dụng 1 cập nhật Entity Update vào trạng thái [AmsMediaState] hiện tại.
     */
    fun applyEntityUpdate(current: AmsMediaState, update: AmsEntityUpdate): AmsMediaState {
        return when (update.entityId) {
            ENTITY_PLAYER -> when (update.attributeId) {
                PLAYER_ATTR_PLAYBACK_INFO -> {
                    // Format: "PlaybackState,PlaybackRate,ElapsedTime" (State: 1 = Playing)
                    val stateCode = update.value.substringBefore(',').trim().toIntOrNull()
                    current.copy(
                        available = true,
                        isPlaying = stateCode == 1,
                    )
                }

                PLAYER_ATTR_VOLUME -> {
                    val vol = update.value.trim().toFloatOrNull()?.coerceIn(0f, 1f)
                    current.copy(
                        available = true,
                        volume = vol ?: current.volume,
                    )
                }

                else -> current
            }

            ENTITY_TRACK -> when (update.attributeId) {
                TRACK_ATTR_TITLE -> current.copy(
                    available = true,
                    title = update.value.trim(),
                )

                TRACK_ATTR_ARTIST -> current.copy(
                    available = true,
                    artist = update.value.trim(),
                )

                else -> current
            }

            else -> current
        }
    }

    /**
     * Giải mã giá trị % pin từ standard Battery Level characteristic (1 byte unsigned 0..100).
     */
    fun parseBatteryLevel(data: ByteArray): Int? {
        if (data.isEmpty()) return null
        return (data[0].toInt() and 0xFF).coerceIn(0, 100)
    }
}
