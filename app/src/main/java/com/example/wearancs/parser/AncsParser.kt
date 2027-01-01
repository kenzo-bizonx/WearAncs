package com.example.wearancs.parser

import java.io.ByteArrayOutputStream

/**
 * Bộ mã hóa / giải mã giao thức nhị phân Apple ANCS (Notification Source, Control Point, Data Source).
 * Hỗ trợ đầy đủ AppIdentifier, Title, Subtitle, Message với chuỗi UTF-8 (tiếng Việt + emoji).
 */
object AncsParser {
    const val CMD_GET_NOTIFICATION_ATTRIBUTES = 0x00
    const val CMD_GET_APP_ATTRIBUTES = 0x01

    const val ATTR_APP_IDENTIFIER = 0x00
    const val ATTR_TITLE = 0x01
    const val ATTR_SUBTITLE = 0x02
    const val ATTR_MESSAGE = 0x03

    const val APP_ATTR_DISPLAY_NAME = 0x00

    private const val MAX_TITLE_BYTES = 128
    private const val MAX_SUBTITLE_BYTES = 128
    private const val MAX_MESSAGE_BYTES = 512
    private const val MAX_ATTR_VALUE_BYTES = 1024

    /**
     * Giải mã gói Notification Source cố định 8 byte:
     * [EventID(1), EventFlags(1), CategoryID(1), CategoryCount(1), NotificationUID(4 LE)].
     */
    fun parseNotificationSource(data: ByteArray): AncsNotificationEvent? {
        if (data.size < 8) return null
        val uidBytes = data.copyOfRange(4, 8)
        return AncsNotificationEvent(
            eventId = data[0].toInt() and 0xFF,
            eventFlags = data[1].toInt() and 0xFF,
            categoryId = data[2].toInt() and 0xFF,
            categoryCount = data[3].toInt() and 0xFF,
            uidBytes = uidBytes,
            uid = readLeInt(uidBytes, 0),
        )
    }

    /**
     * Tạo lệnh GetNotificationAttributes (CommandID = 0) yêu cầu AppIdentifier, Title, Subtitle, Message.
     */
    fun buildGetNotificationAttributesCommand(uidBytes: ByteArray): ByteArray {
        require(uidBytes.size == 4) { "NotificationUID phải đúng 4 byte" }
        return ByteArrayOutputStream().apply {
            write(CMD_GET_NOTIFICATION_ATTRIBUTES)
            write(uidBytes)
            write(ATTR_APP_IDENTIFIER) // Không có tham số độ dài tối đa
            writeAttrWithMaxLen(this, ATTR_TITLE, MAX_TITLE_BYTES)
            writeAttrWithMaxLen(this, ATTR_SUBTITLE, MAX_SUBTITLE_BYTES)
            writeAttrWithMaxLen(this, ATTR_MESSAGE, MAX_MESSAGE_BYTES)
        }.toByteArray()
    }

    /**
     * Tạo lệnh GetAppAttributes (CommandID = 1) để lấy DisplayName của AppIdentifier.
     */
    fun buildGetAppAttributesCommand(appId: String): ByteArray {
        return ByteArrayOutputStream().apply {
            write(CMD_GET_APP_ATTRIBUTES)
            write(appId.toByteArray(Charsets.UTF_8))
            write(0x00) // AppIdentifier kết thúc bằng null
            write(APP_ATTR_DISPLAY_NAME)
        }.toByteArray()
    }

    /**
     * Giải mã phản hồi GetNotificationAttributes từ buffer gom nhiều gói Data Source.
     * Chỉ chuyển đổi sang String UTF-8 sau khi đã nhận trọn vẹn đúng số byte của thuộc tính
     * nhằm tránh cắt đứt ký tự tiếng Việt / emoji nhiều byte.
     */
    fun parseNotificationAttributes(buffer: ByteArray): AncsParseResult<AncsNotificationDetails> {
        if (buffer.size < 5) return AncsParseResult.NeedMoreData
        val cmdId = buffer[0].toInt() and 0xFF
        if (cmdId != CMD_GET_NOTIFICATION_ATTRIBUTES) {
            return AncsParseResult.Invalid("Unexpected commandId=$cmdId")
        }

        val uid = readLeInt(buffer, 1)
        var pos = 5
        val attrs = HashMap<Int, String>(4)

        while (pos < buffer.size) {
            if (pos + 3 > buffer.size) return AncsParseResult.NeedMoreData
            val attrId = buffer[pos].toInt() and 0xFF
            val attrLen = (buffer[pos + 1].toInt() and 0xFF) or
                ((buffer[pos + 2].toInt() and 0xFF) shl 8)
            if (attrLen > MAX_ATTR_VALUE_BYTES) {
                return AncsParseResult.Invalid("attrLen=$attrLen vượt giới hạn $MAX_ATTR_VALUE_BYTES")
            }
            val valueStart = pos + 3
            val valueEnd = valueStart + attrLen
            if (valueEnd > buffer.size) return AncsParseResult.NeedMoreData

            attrs[attrId] = String(buffer, valueStart, attrLen, Charsets.UTF_8)
            pos = valueEnd

            if (attrs.containsKey(ATTR_APP_IDENTIFIER) &&
                attrs.containsKey(ATTR_TITLE) &&
                attrs.containsKey(ATTR_SUBTITLE) &&
                attrs.containsKey(ATTR_MESSAGE)
            ) {
                return AncsParseResult.Complete(
                    AncsNotificationDetails(
                        uid = uid,
                        appId = attrs[ATTR_APP_IDENTIFIER].orEmpty().trim(),
                        title = attrs[ATTR_TITLE].orEmpty().trim(),
                        subtitle = attrs[ATTR_SUBTITLE].orEmpty().trim(),
                        message = attrs[ATTR_MESSAGE].orEmpty(),
                    ),
                )
            }
        }

        return AncsParseResult.NeedMoreData
    }

    /**
     * Giải mã phản hồi GetAppAttributes:
     * CommandID(1=0x01) + AppIdentifier(null-terminated UTF-8) + AttrID(1) + Len(2 LE) + Value(Len UTF-8).
     */
    fun parseAppAttributes(buffer: ByteArray): AncsParseResult<AncsAppAttributes> {
        if (buffer.size < 2) return AncsParseResult.NeedMoreData
        val cmdId = buffer[0].toInt() and 0xFF
        if (cmdId != CMD_GET_APP_ATTRIBUTES) {
            return AncsParseResult.Invalid("Unexpected commandId=$cmdId")
        }

        var nullIdx = -1
        for (i in 1 until buffer.size) {
            if (buffer[i].toInt() == 0) {
                nullIdx = i
                break
            }
        }
        if (nullIdx == -1) return AncsParseResult.NeedMoreData

        val appId = String(buffer, 1, nullIdx - 1, Charsets.UTF_8)
        val pos = nullIdx + 1
        if (pos + 3 > buffer.size) return AncsParseResult.NeedMoreData

        val attrId = buffer[pos].toInt() and 0xFF
        val attrLen = (buffer[pos + 1].toInt() and 0xFF) or
            ((buffer[pos + 2].toInt() and 0xFF) shl 8)
        if (attrLen > MAX_ATTR_VALUE_BYTES) {
            return AncsParseResult.Invalid("appAttrLen=$attrLen vượt giới hạn $MAX_ATTR_VALUE_BYTES")
        }
        val valueStart = pos + 3
        val valueEnd = valueStart + attrLen
        if (valueEnd > buffer.size) return AncsParseResult.NeedMoreData

        val displayName = if (attrId == APP_ATTR_DISPLAY_NAME) {
            String(buffer, valueStart, attrLen, Charsets.UTF_8).trim()
        } else {
            ""
        }
        return AncsParseResult.Complete(AncsAppAttributes(appId = appId, displayName = displayName))
    }

    private fun writeAttrWithMaxLen(out: ByteArrayOutputStream, attrId: Int, maxLen: Int) {
        out.write(attrId)
        out.write(maxLen and 0xFF)
        out.write((maxLen ushr 8) and 0xFF)
    }

    fun readLeInt(bytes: ByteArray, offset: Int): Int {
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }
}
