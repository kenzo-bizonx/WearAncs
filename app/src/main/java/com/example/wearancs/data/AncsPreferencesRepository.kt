package com.example.wearancs.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

private val Context.ancsDataStore: DataStore<Preferences> by preferencesDataStore(name = "wear_ancs_prefs")

/**
 * Một ứng dụng iOS đã từng gửi thông báo qua ANCS và trạng thái bật/tắt lọc.
 */
data class AppFilterEntry(
    val appId: String,
    val displayName: String,
    val enabled: Boolean = true,
    val lastSeenMs: Long = 0L,
)

/**
 * Toàn bộ cấu hình bền vững lưu trong DataStore Preferences.
 */
data class AncsPreferencesSnapshot(
    val serviceEnabled: Boolean = true,
    val relayPaused: Boolean = false,
    val lastDeviceAddress: String? = null,
    val appFilters: List<AppFilterEntry> = emptyList(),
)

/**
 * Repository lưu cấu hình dịch vụ, trạng thái tạm dừng relay, địa chỉ iPhone gần nhất
 * và danh sách AppIdentifier đã từng nhận (bật/tắt theo từng app) bằng DataStore Preferences.
 */
class AncsPreferencesRepository(private val context: Context) {

    private object Keys {
        val SERVICE_ENABLED = booleanPreferencesKey("service_enabled")
        val RELAY_PAUSED = booleanPreferencesKey("relay_paused")
        val LAST_DEVICE_ADDRESS = stringPreferencesKey("last_device_addr")
        val APP_FILTERS_JSON = stringPreferencesKey("app_filters_json")
    }

    val snapshotFlow: Flow<AncsPreferencesSnapshot> = context.ancsDataStore.data
        .catch { e ->
            if (e is IOException) emit(emptyPreferences()) else throw e
        }
        .map { prefs ->
            AncsPreferencesSnapshot(
                serviceEnabled = prefs[Keys.SERVICE_ENABLED] ?: true,
                relayPaused = prefs[Keys.RELAY_PAUSED] ?: false,
                lastDeviceAddress = prefs[Keys.LAST_DEVICE_ADDRESS],
                appFilters = decodeAppFilters(prefs[Keys.APP_FILTERS_JSON]),
            )
        }

    suspend fun getSnapshot(): AncsPreferencesSnapshot = snapshotFlow.first()

    suspend fun setServiceEnabled(enabled: Boolean) {
        context.ancsDataStore.edit { it[Keys.SERVICE_ENABLED] = enabled }
    }

    suspend fun setRelayPaused(paused: Boolean) {
        context.ancsDataStore.edit { it[Keys.RELAY_PAUSED] = paused }
    }

    suspend fun setLastDeviceAddress(address: String) {
        context.ancsDataStore.edit { it[Keys.LAST_DEVICE_ADDRESS] = address }
    }

    /**
     * Tự động lưu hoặc cập nhật AppIdentifier vừa nhận được (mặc định enabled = true cho app mới).
     */
    suspend fun recordDiscoveredApp(
        appId: String,
        displayName: String,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (appId.isBlank()) return
        context.ancsDataStore.edit { prefs ->
            val current = decodeAppFilters(prefs[Keys.APP_FILTERS_JSON]).toMutableList()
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
            val current = decodeAppFilters(prefs[Keys.APP_FILTERS_JSON]).toMutableList()
            val idx = current.indexOfFirst { it.appId == appId }
            if (idx >= 0) {
                current[idx] = current[idx].copy(enabled = enabled)
                prefs[Keys.APP_FILTERS_JSON] = encodeAppFilters(current)
            }
        }
    }

    private fun decodeAppFilters(raw: String?): List<AppFilterEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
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
            }.sortedWith(
                compareByDescending<AppFilterEntry> { it.enabled }
                    .thenBy { it.displayName.lowercase() },
            )
        }.getOrDefault(emptyList())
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
}
