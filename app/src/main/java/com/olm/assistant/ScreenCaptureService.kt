package com.olm.assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class ScreenCaptureService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var overlayView: View? = null
    private var overlayText: TextView? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val http = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private var lastHash: Int = 0
    private var monitoring: Boolean = false
    private var pollRunnable: Runnable? = null

    companion object {
        const val CHANNEL_ID = "olm_assistant_channel"
        const val ACTION_START = "com.olm.assistant.START"
        const val ACTION_STOP = "com.olm.assistant.STOP"
        const val ACTION_CAPTURE_NOW = "com.olm.assistant.CAPTURE_NOW"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                createNotificationChannel()
                startForeground(1001, buildNotification())
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                if (code != 0 && data != null) {
                    startProjection(code, data)
                    showOverlay()
                    startMonitoring()
                }
            }
            ACTION_CAPTURE_NOW -> captureOnce()
            ACTION_STOP -> stopSelf()
        }
        return START_STICKY
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "OLM Assistant",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("OLM AI Assistant")
            .setContentText("Đang theo dõi màn hình...")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpm.getMediaProjection(resultCode, data)

        val metrics = DisplayMetrics()
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels
        val height = metrics.heightPixels
        val density = metrics.densityDpi

        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "OLM_Capture",
            width, height, density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface, null, null
        )
    }

    private fun startMonitoring() {
        monitoring = true
        pollRunnable = object : Runnable {
            override fun run() {
                if (!monitoring) return
                captureOnce()
                mainHandler.postDelayed(this, 4000L)
            }
        }
        mainHandler.postDelayed(pollRunnable!!, 3000L)
    }

    private fun captureOnce() {
        val reader = imageReader ?: return
        val image = reader.acquireLatestImage() ?: return
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * image.width
            val bmpWidth = image.width + rowPadding / pixelStride
            val bmp = Bitmap.createBitmap(bmpWidth, image.height, Bitmap.Config.ARGB_8888)
            bmp.copyPixelsFromBuffer(buffer)
            val cropped = Bitmap.createBitmap(bmp, 0, 0, image.width, image.height)

            val hash = cropped.hashCode()
            if (hash == lastHash && monitoring) return
            lastHash = hash

            val input = InputImage.fromBitmap(cropped, 0)
            recognizer.process(input)
                .addOnSuccessListener { visionText ->
                    val text = visionText.text
                    if (text.isNotBlank()) {
                        askAi(text)
                    }
                }
        } finally {
            image.close()
        }
    }

    private fun askAi(questionText: String) {
        val prefs = getSharedPreferences("olm_prefs", MODE_PRIVATE)
        val provider = prefs.getString("provider", "gemini") ?: "gemini"
        val apiKey = prefs.getString("api_key", "") ?: ""
        if (apiKey.isBlank()) {
            updateOverlay("Chưa nhập API key. Vào Cài đặt API để nhập.")
            return
        }

        scope.launch {
            try {
                val prompt = "Giải câu hỏi sau, nếu trắc nghiệm hãy nêu đáp án đúng và giải thích ngắn gọn:\n\n$questionText"
                val answer = when (provider) {
                    "gemini" -> callGemini(apiKey, prompt)
                    "openai" -> callOpenAi("https://api.openai.com/v1/chat/completions", apiKey, prompt)
                    "openrouter" -> callOpenAi("https://openrouter.ai/api/v1/chat/completions", apiKey, prompt)
                    else -> callGemini(apiKey, prompt)
                }
                updateOverlay(answer)
                saveHistory(questionText, answer)
            } catch (e: Exception) {
                updateOverlay("Lỗi gọi AI: ${e.message}")
            }
        }
    }

    private fun callGemini(apiKey: String, prompt: String): String {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent"
        val body = JSONObject().apply {
            put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))
            ))
        }.toString()

        val req = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(req).execute().use { resp ->
            val str = resp.body?.string() ?: ""
            val json = JSONObject(str)
            val candidates = json.optJSONArray("candidates") ?: return "Không có phản hồi"
            val content = candidates.getJSONObject(0).getJSONObject("content")
            val parts = content.getJSONArray("parts")
            return parts.getJSONObject(0).getString("text")
        }
    }

    private fun callOpenAi(url: String, apiKey: String, prompt: String): String {
        val body = JSONObject().apply {
            put("model", "gpt-4o-mini")
            put("messages", JSONArray().put(
                JSONObject().put("role", "user").put("content", prompt)
            ))
        }.toString()

        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $apiKey")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()

        http.newCall(req).execute().use { resp ->
            val str = resp.body?.string() ?: ""
            val json = JSONObject(str)
            val choices = json.optJSONArray("choices") ?: return "Không có phản hồi"
            val msg = choices.getJSONObject(0).getJSONObject("message")
            return msg.getString("content")
        }
    }

    private fun saveHistory(question: String, answer: String) {
        val prefs = getSharedPreferences("olm_history", MODE_PRIVATE)
        val arr = JSONArray(prefs.getString("items", "[]") ?: "[]")
        arr.put(JSONObject().apply {
            put("q", question)
            put("a", answer)
            put("t", System.currentTimeMillis())
        })
        prefs.edit().putString("items", arr.toString()).apply()
    }

    private fun updateOverlay(text: String) {
        mainHandler.post {
            overlayText?.text = text
            if (overlayView != null && overlayView?.visibility != View.VISIBLE) {
                overlayView?.visibility = View.VISIBLE
            }
        }
    }

    private fun showOverlay() {
        if (overlayView != null) return
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.overlay_assistant, null)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 60
            y = 200
        }

        val title = view.findViewById<TextView>(R.id.overlayTitle)
        val content = view.findViewById<TextView>(R.id.overlayContent)
        val close = view.findViewById<Button>(R.id.btnClose)
        val minBtn = view.findViewById<Button>(R.id.btnMinimize)

        overlayText = content
        title.text = "OLM Assistant"
        content.text = "Đang chờ nội dung màn hình..."

        close.setOnClickListener {
            wm.removeView(view)
            overlayView = null
            overlayText = null
        }

        minBtn.setOnClickListener {
            if (content.visibility == View.VISIBLE) content.visibility = View.GONE
            else content.visibility = View.VISIBLE
        }

        var initialX = 0
        var initialY = 0
        var touchX = 0
        var touchY = 0
        title.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchX = event.rawX.toInt()
                    touchY = event.rawY.toInt()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    params.x = initialX + (event.rawX.toInt() - touchX)
                    params.y = initialY + (event.rawY.toInt() - touchY)
                    wm.updateViewLayout(view, params)
                    true
                }
                else -> false
            }
        }

        try {
            wm.addView(view, params)
            overlayView = view
        } catch (e: Exception) {
            // Thiếu quyền SYSTEM_ALERT_WINDOW
        }
    }

    override fun onDestroy() {
        monitoring = false
        pollRunnable?.let { mainHandler.removeCallbacks(it) }
        overlayView?.let {
            try {
                (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeView(it)
            } catch (_: Exception) {}
        }
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        super.onDestroy()
    }
}
