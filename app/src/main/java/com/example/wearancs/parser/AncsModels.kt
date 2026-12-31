package com.example.wearancs.parser

/**
 * Sự kiện thô từ đặc tính Notification Source (8 bytes) của Apple ANCS.
 */
data class AncsNotificationEvent(
    val eventId: Int,
    val eventFlags: Int,
    val categoryId: Int,
    val categoryCount: Int,
    val uidBytes: ByteArray,
    val uid: Int,
) {
    val isSilent: Boolean get() = (eventFlags and FLAG_SILENT) != 0
    val isImportant: Boolean get() = (eventFlags and FLAG_IMPORTANT) != 0
    val isPreExisting: Boolean get() = (eventFlags and FLAG_PRE_EXISTING) != 0
    val shouldAlert: Boolean get() = !isSilent && !isPreExisting

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AncsNotificationEvent) return false
        return eventId == other.eventId &&
            eventFlags == other.eventFlags &&
            categoryId == other.categoryId &&
            categoryCount == other.categoryCount &&
            uid == other.uid &&
            uidBytes.contentEquals(other.uidBytes)
    }

    override fun hashCode(): Int {
        var result = eventId
        result = 31 * result + eventFlags
        result = 31 * result + categoryId
        result = 31 * result + categoryCount
        result = 31 * result + uid
        result = 31 * result + uidBytes.contentHashCode()
        return result
    }

    companion object {
        const val EVENT_ADDED = 0
        const val EVENT_MODIFIED = 1
        const val EVENT_REMOVED = 2

        const val FLAG_SILENT = 0x01
        const val FLAG_IMPORTANT = 0x02
        const val FLAG_PRE_EXISTING = 0x04
        const val FLAG_POSITIVE_ACTION = 0x08
        const val FLAG_NEGATIVE_ACTION = 0x10

        const val CATEGORY_OTHER = 0
        const val CATEGORY_INCOMING_CALL = 1
        const val CATEGORY_MISSED_CALL = 2
        const val CATEGORY_VOICEMAIL = 3
        const val CATEGORY_SOCIAL = 4
        const val CATEGORY_SCHEDULE = 5
        const val CATEGORY_EMAIL = 6
        const val CATEGORY_NEWS = 7
        const val CATEGORY_HEALTH_AND_FITNESS = 8
        const val CATEGORY_BUSINESS_AND_FINANCE = 9
        const val CATEGORY_LOCATION = 10
        const val CATEGORY_ENTERTAINMENT = 11
    }
}

/**
 * Thông tin chi tiết sau khi giải mã phản hồi GetNotificationAttributes (CommandID = 0).
 */
data class AncsNotificationDetails(
    val uid: Int,
    val appId: String,
    val title: String,
    val subtitle: String,
    val message: String,
) {
    /**
     * Dấu vân tay nội dung để khử trùng lặp thông báo cùng NotificationUID nhưng không đổi nội dung.
     */
    fun contentFingerprint(): Int {
        var h = appId.hashCode()
        h = 31 * h + title.hashCode()
        h = 31 * h + subtitle.hashCode()
        h = 31 * h + message.hashCode()
        return h
    }
}

/**
 * Phản hồi từ lệnh GetAppAttributes (CommandID = 1).
 */
data class AncsAppAttributes(
    val appId: String,
    val displayName: String,
)

/**
 * Kết quả thử giải mã buffer Data Source (hỗ trợ gom nhiều BLE packet).
 */
sealed interface AncsParseResult<out T> {
    data object NeedMoreData : AncsParseResult<Nothing>
    data class Complete<T>(val value: T) : AncsParseResult<T>
    data class Invalid(val reason: String) : AncsParseResult<Nothing>
}

/**
 * Siêu dữ liệu thông báo lưu tạm trong khi chờ Data Source trả về.
 */
data class NotificationMeta(
    val eventId: Int,
    val eventFlags: Int,
    val categoryId: Int,
) {
    val isSilent: Boolean get() = (eventFlags and AncsNotificationEvent.FLAG_SILENT) != 0
    val isPreExisting: Boolean get() = (eventFlags and AncsNotificationEvent.FLAG_PRE_EXISTING) != 0
    val shouldAlert: Boolean get() = !isSilent && !isPreExisting
}

/**
 * Bản đồ tên ứng dụng iOS phổ biến để hiển thị tức thì trước khi truy vấn GetAppAttributes.
 */
object KnownIosApps {
    private val APP_NAMES = mapOf(
        "com.apple.MobileSMS" to "Tin nhắn",
        "com.apple.mobilephone" to "Điện thoại",
        "com.apple.mobilemail" to "Mail",
        "com.apple.facetime" to "FaceTime",
        "com.apple.reminders" to "Lời nhắc",
        "com.apple.mobilecal" to "Lịch",
        "com.apple.mobiletimer" to "Đồng hồ",
        "vn.com.vng.zingalo" to "Zalo",
        "com.zing.zalo" to "Zalo",
        "com.facebook.Messenger" to "Messenger",
        "com.facebook.Facebook" to "Facebook",
        "com.burbn.instagram" to "Instagram",
        "com.atebits.Tweetie2" to "X",
        "com.zhiliaoapp.musically" to "TikTok",
        "com.ss.iphone.ugc.Ame" to "TikTok",
        "ph.telegra.Telegraph" to "Telegram",
        "net.whatsapp.WhatsApp" to "WhatsApp",
        "com.google.Gmail" to "Gmail",
        "com.google.ios.youtube" to "YouTube",
        "com.beeasy.shopee.vn" to "Shopee",
        "com.vnpay.mb" to "MB Bank",
        "com.techcombank.bb.ios" to "Techcombank",
        "com.VCB.VCBMobileBanking" to "Vietcombank",
        "com.mservice.com.vn.MoMoTransfer" to "MoMo",
    )

    fun lookup(appId: String): String? = APP_NAMES[appId]

    fun formatFallback(appId: String): String {
        val raw = appId.substringAfterLast('.').ifBlank { "iPhone" }
        return raw.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
    }
}
