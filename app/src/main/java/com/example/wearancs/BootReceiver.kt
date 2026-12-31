package com.example.wearancs

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }

        val prefs = context.getSharedPreferences(AncsService.PREFS, Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean(AncsService.KEY_ENABLED, true)
        if (!enabled) {
            Log.d("AncsBridge", "BootReceiver: service đang ở trạng thái tắt, bỏ qua tự khởi động")
            return
        }

        val requiredPerms = arrayOf(
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.POST_NOTIFICATIONS,
        )
        val hasAllPerms = requiredPerms.all {
            context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }
        if (!hasAllPerms) {
            Log.w("AncsBridge", "BootReceiver: thiếu quyền Bluetooth/Thông báo, bỏ qua tự khởi động")
            return
        }

        try {
            Log.d("AncsBridge", "BootReceiver ($action): tự khởi động AncsService")
            context.startForegroundService(Intent(context, AncsService::class.java))
        } catch (e: Exception) {
            Log.w("AncsBridge", "BootReceiver: không thể startForegroundService: ${e.message}")
        }
    }
}
