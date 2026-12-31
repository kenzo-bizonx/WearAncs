package com.example.wearancs.parser

/**
 * Khử trùng lặp thông báo theo NotificationUID có giới hạn bộ nhớ (LRU tối đa [maxEntries] mục).
 * - Bỏ qua sự kiện Added lặp lại cho cùng UID và cùng nội dung.
 * - Cho phép Modified đi qua nếu nội dung (title/subtitle/message/appId) thực sự thay đổi.
 * - Xóa khỏi bộ nhớ khi nhận sự kiện Removed để UID tái sử dụng vẫn hoạt động đúng.
 */
class NotificationDeduplicator(
    private val maxEntries: Int = 256,
) {
    private data class SeenEntry(
        val eventId: Int,
        val fingerprint: Int,
        val timestampMs: Long,
    )

    private val seen = object : LinkedHashMap<Int, SeenEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, SeenEntry>?): Boolean {
            return size > maxEntries
        }
    }

    @Synchronized
    fun shouldProcess(
        details: AncsNotificationDetails,
        eventId: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val fingerprint = details.contentFingerprint()
        val previous = seen[details.uid]
        if (previous != null && previous.fingerprint == fingerprint) {
            return false
        }
        seen[details.uid] = SeenEntry(eventId = eventId, fingerprint = fingerprint, timestampMs = nowMs)
        return true
    }

    @Synchronized
    fun markRemoved(uid: Int) {
        seen.remove(uid)
    }

    @Synchronized
    fun clear() {
        seen.clear()
    }
}
