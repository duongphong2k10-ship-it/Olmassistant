package com.olm.assistant

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray

class MainActivity : AppCompatActivity() {

    private var toggleButton: Button? = null
    private var statusText: TextView? = null
    private var captureButton: Button? = null
    private var settingsButton: Button? = null
    private var historyButton: Button? = null
    private var themeButton: Button? = null

    private var serviceRunning = false

    private val projectionRequestCode = 1001
    private val notifRequestCode = 2002

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val prefs = getSharedPreferences("olm_prefs", MODE_PRIVATE)
        val savedTheme = prefs.getInt("theme", -1)
        if (savedTheme != -1) {
            AppCompatDelegate.setDefaultNightMode(savedTheme)
        }

        toggleButton = findViewById(R.id.btnToggle)
        statusText = findViewById(R.id.tvStatus)
        captureButton = findViewById(R.id.btnCaptureManual)
        settingsButton = findViewById(R.id.btnSettings)
        historyButton = findViewById(R.id.btnHistory)
        themeButton = findViewById(R.id.btnTheme)

        toggleButton?.setOnClickListener { toggleAssistant() }
        captureButton?.setOnClickListener { manualCapture() }
        settingsButton?.setOnClickListener { openSettingsDialog() }
        historyButton?.setOnClickListener { showHistoryDialog() }
        themeButton?.setOnClickListener { toggleTheme() }

        updateStatus()
    }

    private fun hasNotificationPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun requestNotificationPermissionIfNeeded(): Boolean {
        if (hasNotificationPermission()) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                notifRequestCode
            )
        }
        return false
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == notifRequestCode) {
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                // Người dùng đã cấp quyền thông báo, tiếp tục bật
                toggleAssistant()
            } else {
                Toast.makeText(
                    this,
                    "Cần quyền thông báo để chạy nền. Hãy cấp trong Cài đặt ứng dụng.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun toggleAssistant() {
        if (serviceRunning) {
            val stopIntent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_STOP
            }
            startService(stopIntent)
            serviceRunning = false
            updateStatus()
            return
        }

        // Bắt buộc phải có quyền thông báo trước khi bật
        if (!requestNotificationPermissionIfNeeded()) {
            return
        }

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mpm.createScreenCaptureIntent(), projectionRequestCode)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == projectionRequestCode && resultCode == Activity.RESULT_OK && data != null) {
            val intent = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA, data)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
                serviceRunning = true
                updateStatus()
                Toast.makeText(this, "Đã bật. Kéo thanh thông báo để xem đáp án.", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Lỗi khởi động dịch vụ: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun manualCapture() {
        if (!serviceRunning) {
            Toast.makeText(this, "Hãy bật nhận diện AI trước", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_CAPTURE_NOW
        }
        startService(intent)
        Toast.makeText(this, "Đang chụp và giải...", Toast.LENGTH_SHORT).show()
    }

    private fun updateStatus() {
        statusText?.text = if (serviceRunning) {
            getString(R.string.status_on)
        } else {
            getString(R.string.status_off)
        }
        toggleButton?.text = if (serviceRunning) "Tắt AI" else getString(R.string.toggle_ai)
    }

    private fun openSettingsDialog() {
        val prefs = getSharedPreferences("olm_prefs", MODE_PRIVATE)
        val view = layoutInflater.inflate(R.layout.dialog_settings, null)
        val group = view.findViewById<RadioGroup>(R.id.providerGroup)
        val rbGemini = view.findViewById<RadioButton>(R.id.rbGemini)
        val rbOpenAi = view.findViewById<RadioButton>(R.id.rbOpenAi)
        val rbOpenRouter = view.findViewById<RadioButton>(R.id.rbOpenRouter)
        val editKey = view.findViewById<EditText>(R.id.etApiKey)

        when (prefs.getString("provider", "gemini")) {
            "openai" -> rbOpenAi.isChecked = true
            "openrouter" -> rbOpenRouter.isChecked = true
            else -> rbGemini.isChecked = true
        }
        editKey.setText(prefs.getString("api_key", ""))

        AlertDialog.Builder(this)
            .setTitle(R.string.settings)
            .setView(view)
            .setPositiveButton("Lưu") { _, _ ->
                val provider = when (group.checkedRadioButtonId) {
                    R.id.rbOpenAi -> "openai"
                    R.id.rbOpenRouter -> "openrouter"
                    else -> "gemini"
                }
                prefs.edit()
                    .putString("provider", provider)
                    .putString("api_key", editKey.text.toString().trim())
                    .apply()
                Toast.makeText(this, "Đã lưu", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Hủy", null)
            .show()
    }

    private fun showHistoryDialog() {
        val prefs = getSharedPreferences("olm_history", MODE_PRIVATE)
        val raw = prefs.getString("items", "[]") ?: "[]"
        val arr = JSONArray(raw)
        if (arr.length() == 0) {
            Toast.makeText(this, "Chưa có lịch sử", Toast.LENGTH_SHORT).show()
            return
        }
        val sb = StringBuilder()
        for (i in arr.length() - 1 downTo 0) {
            val o = arr.getJSONObject(i)
            sb.append("Hỏi: ").append(o.optString("q")).append("\n")
            sb.append("Đáp: ").append(o.optString("a")).append("\n\n")
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.history)
            .setMessage(sb.toString())
            .setPositiveButton("Đóng", null)
            .setNeutralButton("Xóa hết") { _, _ ->
                prefs.edit().putString("items", "[]").apply()
                Toast.makeText(this, "Đã xóa", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun toggleTheme() {
        val prefs = getSharedPreferences("olm_prefs", MODE_PRIVATE)
        val current = prefs.getInt("theme", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        val next = if (current == AppCompatDelegate.MODE_NIGHT_YES) {
            AppCompatDelegate.MODE_NIGHT_NO
        } else {
            AppCompatDelegate.MODE_NIGHT_YES
        }
        AppCompatDelegate.setDefaultNightMode(next)
        prefs.edit().putInt("theme", next).apply()
        recreate()
    }
}
