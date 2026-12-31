package com.example.wearancs

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    private val perms = arrayOf(
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.BLUETOOTH_ADVERTISE,
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.POST_NOTIFICATIONS,
    )
    private lateinit var logView: TextView
    private lateinit var scroll: ScrollView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(76, 76, 76, 76) // Lề lớn hơn để tránh tuyệt đối việc bị viền tròn cắt khuyết
        }

        logView = TextView(this).apply {
            textSize = 13f
            text = "Chưa có log. Bấm BẬT."
        }
        scroll = ScrollView(this).apply { addView(logView) }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            setMargins(10, 10, 10, 10)
        })

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 0)
        }

        val btnStart = Button(this).apply {
            text = "BẬT"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setOnClickListener { startBridge() }
        }
        val btnStop = Button(this).apply {
            text = "TẮT"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setOnClickListener {
                getSharedPreferences(AncsService.PREFS, MODE_PRIVATE)
                    .edit()
                    .putBoolean(AncsService.KEY_ENABLED, false)
                    .apply()
                stopService(Intent(this@MainActivity, AncsService::class.java))
                AncsService.addLog("Đã tắt (không tự chạy khi khởi động lại)")
            }
        }

        val btnParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(10, 0, 10, 0)
        }
        btnRow.addView(btnStart, btnParams)
        btnRow.addView(btnStop, btnParams)

        root.addView(btnRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        AncsService.onLog = { runOnUiThread { refresh() } }
        refresh()
    }

    override fun onPause() {
        AncsService.onLog = null
        super.onPause()
    }

    private fun refresh() {
        if (AncsService.logLines.isEmpty()) return
        logView.text = AncsService.logLines.joinToString("\n")
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun requestIgnoreBatteryOptimizationIfNeeded() {
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName"),
                    ),
                )
            }
        }
    }

    private fun startBridge() {
        if (perms.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            getSharedPreferences(AncsService.PREFS, MODE_PRIVATE)
                .edit()
                .putBoolean(AncsService.KEY_ENABLED, true)
                .apply()
            AncsService.addLog("Đang bật...")
            startForegroundService(Intent(this, AncsService::class.java))
            requestIgnoreBatteryOptimizationIfNeeded()
        } else {
            AncsService.addLog("Chưa đủ quyền, đang xin...")
            requestPermissions(perms, 1)
        }
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        super.onRequestPermissionsResult(code, p, r)
        if (r.isNotEmpty() && r.all { it == PackageManager.PERMISSION_GRANTED }) startBridge()
        else AncsService.addLog("Bị từ chối quyền Bluetooth/Thông báo")
    }
}
