package com.example.wearancs.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.example.wearancs.data.AncsPreferencesRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Tự động khởi chạy lại [AncsForegroundService] sau khi đồng hồ khởi động lại hoặc cập nhật app.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        if (!AncsForegroundService.hasAllRuntimePermissions(context)) {
            Log.w(TAG, "BootReceiver: thiếu quyền BLE/thông báo, bỏ qua tự khởi động")
            return
        }

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val snapshot = AncsPreferencesRepository(appContext).getSnapshot()
                if (!snapshot.serviceEnabled) {
                    Log.d(TAG, "BootReceiver: dịch vụ đang tắt, bỏ qua tự khởi động")
                    return@launch
                }
                Log.d(TAG, "BootReceiver ($action): khởi động AncsForegroundService")
                appContext.startForegroundService(Intent(appContext, AncsForegroundService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "BootReceiver: không thể startForegroundService: ${e.message}")
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val TAG = "AncsBridge"
    }
}
