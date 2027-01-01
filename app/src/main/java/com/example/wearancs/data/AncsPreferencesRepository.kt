package com.example.wearancs.data

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale

private val Context.ancsDataStore: DataStore<Preferences> by preferencesDataStore(name = "wear_ancs_prefs")

/**
 * Một ứng dụng iOS đã từng gửi thông báo qua ANCS và trạng thái bật/tắt lọc.
 */
@Immutable
data class AppFilterEntry(
    val appId: String,
    val displayName: String,
    val enabled: Boolean = true,
    val lastSeenMs: Long = 0L,
)

/**
 * Chế độ hiệu ứng/hiệu năng giao diện do người dùng chọn.
 */
enum class UiPerformanceMode(val id: String, val label: String) {
    AUTO("auto", "Tự động"),
    HIGH("high", "Cao"),
    LOW("low", "Thấp");

    companion object {
        fun fromId(id: String?): UiPerformanceMode =
            entries.firstOrNull { it.id == id } ?: AUTO
    }
}

/**
 * Toàn bộ cấu hình bền vững lưu trong DataStore Preferences.
 */
@Immutable
data class AncsPreferencesSnapshot(
    val serviceEnabled: Boolean = true,
    val relayPaused: Boolean = false,
    val antiLostEnabled: Boolean = true,
    val antiLostDelaySeconds: Int = DEFAULT_ANTI_LOST_DELAY_SECONDS,
    val uiLiquidGlassEnabled: Boolean = true,
    val uiPerformanceMode: UiPerformanceMode = UiPerformanceMode.AUTO,
    val lastDeviceAddress: String? = null,
    val appFilters: List<AppFilterEntry> = emptyList(),
    val watchFaceConfig: WatchFaceConfig = WatchFaceConfig(),
) {
    companion object {
        const val DEFAULT_ANTI_LOST_DELAY_SECONDS = 15
        val ANTI_LOST_DELAY_OPTIONS = listOf(10, 15, 30, 60)
    }
}

/**
 * Repository lưu cấu hình dịch vụ, trạng thái tạm dừng relay, địa chỉ iPhone gần nhất
 * và danh sách AppIdentifier đã từng nhận (bật/tắt theo từng app) bằng DataStore Preferences.
 */
class AncsPreferencesRepository(private val context: Context) {

    private object Keys {
        val SERVICE_ENABLED = booleanPreferencesKey("service_enabled")
        val RELAY_PAUSED = booleanPreferencesKey("relay_paused")
        val ANTI_LOST_ENABLED = booleanPreferencesKey("anti_lost_enabled")
        val ANTI_LOST_DELAY_SECONDS = intPreferencesKey("anti_lost_delay_seconds")
        val UI_LIQUID_GLASS_ENABLED = booleanPreferencesKey("ui_liquid_glass_enabled")
        val UI_PERFORMANCE_MODE = stringPreferencesKey("ui_performance_mode")
        val LAST_DEVICE_ADDRESS = stringPreferencesKey("last_device_addr")
        val APP_FILTERS_JSON = stringPreferencesKey("app_filters_json")
        val WF_ACCENT_ID = stringPreferencesKey("wf_accent_id")
        val WF_HAND_STYLE = stringPreferencesKey("wf_hand_style")
        val WF_LIQUID_GLASS = booleanPreferencesKey("wf_liquid_glass")
        val WF_BG_PATH = stringPreferencesKey("wf_bg_path")
    }

    private var cachedRawFiltersJson: String? = null
    private var cachedDecodedFilters: List<AppFilterEntry> = emptyList()

    val snapshotFlow: Flow<AncsPreferencesSnapshot> = context.ancsDataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { prefs ->
            AncsPreferencesSnapshot(
                serviceEnabled = prefs[Keys.SERVICE_ENABLED] ?: true,
                relayPaused = prefs[Keys.RELAY_PAUSED] ?: false,
                antiLostEnabled = prefs[Keys.ANTI_LOST_ENABLED] ?: true,
                antiLostDelaySeconds = prefs[Keys.ANTI_LOST_DELAY_SECONDS]
                    ?: AncsPreferencesSnapshot.DEFAULT_ANTI_LOST_DELAY_SECONDS,
                uiLiquidGlassEnabled = prefs[Keys.UI_LIQUID_GLASS_ENABLED] ?: true,
                uiPerformanceMode = UiPerformanceMode.fromId(prefs[Keys.UI_PERFORMANCE_MODE]),
                lastDeviceAddress = prefs[Keys.LAST_DEVICE_ADDRESS],
                appFilters = decodeAppFiltersCached(prefs[Keys.APP_FILTERS_JSON]),
                watchFaceConfig = WatchFaceConfig(
                    accent = WatchFaceAccent.fromId(prefs[Keys.WF_ACCENT_ID]),
                    handStyle = WatchFaceHandStyle.fromId(prefs[Keys.WF_HAND_STYLE]),
                    liquidGlassEnabled = prefs[Keys.WF_LIQUID_GLASS] ?: true,
                    backgroundPath = prefs[Keys.WF_BG_PATH],
                ),
            )
        }
        .distinctUntilChanged()

    suspend fun getSnapshot(): AncsPreferencesSnapshot = snapshotFlow.first()

    suspend fun setServiceEnabled(enabled: Boolean) {
        context.ancsDataStore.edit { it[Keys.SERVICE_ENABLED] = enabled }
    }

    suspend fun setRelayPaused(paused: Boolean) {
        context.ancsDataStore.edit { it[Keys.RELAY_PAUSED] = paused }
    }

    suspend fun setAntiLostEnabled(enabled: Boolean) {
        context.ancsDataStore.edit { it[Keys.ANTI_LOST_ENABLED] = enabled }
    }

    suspend fun setAntiLostDelaySeconds(seconds: Int) {
        context.ancsDataStore.edit { it[Keys.ANTI_LOST_DELAY_SECONDS] = seconds }
    }

    suspend fun setUiLiquidGlassEnabled(enabled: Boolean) {
        context.ancsDataStore.edit { it[Keys.UI_LIQUID_GLASS_ENABLED] = enabled }
    }

    suspend fun setUiPerformanceMode(mode: UiPerformanceMode) {
        context.ancsDataStore.edit { it[Keys.UI_PERFORMANCE_MODE] = mode.id }
    }

    suspend fun setLastDeviceAddress(address: String) {
        context.ancsDataStore.edit { it[Keys.LAST_DEVICE_ADDRESS] = address }
    }

    suspend fun setWatchFaceAccent(accent: WatchFaceAccent) {
        context.ancsDataStore.edit { it[Keys.WF_ACCENT_ID] = accent.id }
    }

    suspend fun setWatchFaceHandStyle(style: WatchFaceHandStyle) {
        context.ancsDataStore.edit { it[Keys.WF_HAND_STYLE] = style.id }
    }

    suspend fun setWatchFaceLiquidGlass(enabled: Boolean) {
        context.ancsDataStore.edit { it[Keys.WF_LIQUID_GLASS] = enabled }
    }

    suspend fun setWatchFaceBackgroundPath(path: String?) {
        context.ancsDataStore.edit { prefs ->
            if (path.isNullOrBlank()) {
                prefs.remove(Keys.WF_BG_PATH)
            } else {
                prefs[Keys.WF_BG_PATH] = path
            }
        }
    }

    suspend fun recordDiscoveredApp(
        appId: String,
        displayName: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (appId.isBlank()) return
        context.ancsDataStore.edit { prefs ->
            val current = decodeAppFiltersCached(prefs[Keys.APP_FILTERS_JSON]).toMutableList()
            val idx = current.indexOfFirst { it.appId == appId }
            if (idx >= 0) {
                val existing = current[idx]
                val updatedName = if (displayName.isNotBlank()) displayName else existing.displayName
                current[idx] = existing.copy(displayName = updatedName, lastSeenMs = nowMs)
            } else {
                current.add(
                    AppFilterEntry(
                        appId = appId,
                        displayName = displayName.ifBlank { appId },
                        enabled = true,
                        lastSeenMs = nowMs,
                    ),
                )
            }
            prefs[Keys.APP_FILTERS_JSON] = encodeAppFilters(current)
        }
    }

    suspend fun setAppEnabled(appId: String, enabled: Boolean) {
        context.ancsDataStore.edit { prefs ->
            val current = decodeAppFiltersCached(prefs[Keys.APP_FILTERS_JSON]).toMutableList()
            val idx = current.indexOfFirst { it.appId == appId }
            if (idx >= 0) {
                current[idx] = current[idx].copy(enabled = enabled)
                prefs[Keys.APP_FILTERS_JSON] = encodeAppFilters(current)
            }
        }
    }

    @Synchronized
    private fun decodeAppFiltersCached(raw: String?): List<AppFilterEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        if (raw == cachedRawFiltersJson) return cachedDecodedFilters
        val decoded = runCatching {
            val arr = JSONArray(raw)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val appId = obj.optString("appId")
                    if (appId.isBlank()) continue
                    add(
                        AppFilterEntry(
                            appId = appId,
                            displayName = obj.optString("displayName", appId),
                            enabled = obj.optBoolean("enabled", true),
                            lastSeenMs = obj.optLong("lastSeenMs", 0L),
                        ),
                    )
                }
            }.sortedWith(APP_FILTER_COMPARATOR)
        }.getOrDefault(emptyList())

        cachedRawFiltersJson = raw
        cachedDecodedFilters = decoded
        return decoded
    }

    private fun encodeAppFilters(list: List<AppFilterEntry>): String {
        val arr = JSONArray()
        for (entry in list) {
            arr.put(
                JSONObject().apply {
                    put("appId", entry.appId)
                    put("displayName", entry.displayName)
                    put("enabled", entry.enabled)
                    put("lastSeenMs", entry.lastSeenMs)
                },
            )
        }
        return arr.toString()
    }

    companion object {
        private val APP_FILTER_COMPARATOR = compareByDescending<AppFilterEntry> { it.enabled }
            .thenBy { it.displayName.lowercase(Locale.US) }
    }
}
