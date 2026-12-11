package com.example.gametranslator

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

class TranslatorOverlayService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_UPDATE_CONFIG = "ACTION_UPDATE_CONFIG"
        const val EXTRA_RESULT_CODE = "EXTRA_RESULT_CODE"
        const val EXTRA_DATA = "EXTRA_DATA"
        const val EXTRA_CONFIG = "EXTRA_CONFIG"

        private const val CHANNEL_ID = "game_translator_channel"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        var isRunning: Boolean = false
    }

    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var overlayTextView: TextView? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var toggleButton: TextView? = null

    private var textRecognizer: TextRecognizer? = null
    private var translator: Translator? = null

    private var captureWidth: Int = 720
    private var captureHeight: Int = 1280

    private var scanZone: String = "bottom"
    private var scanIntervalMs: Long = 800L
    private var fontSizeSp: Float = 16f
    private var bgOpacity: Float = 0.70f

    private var isPaused: Boolean = false
    private var isModelReady: Boolean = false
    private var lastSourceText: String = ""
    private val isProcessing = AtomicBoolean(false)

    private val scanRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            if (!isPaused && isModelReady && isProcessing.compareAndSet(false, true)) {
                captureAndTranslate()
            }
            mainHandler.postDelayed(this, scanIntervalMs)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        captureThread = HandlerThread("ScreenCaptureThread").apply { start() }
        captureHandler = Handler(captureThread!!.looper)
        initMlKit()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_UPDATE_CONFIG -> {
                intent.getStringExtra(EXTRA_CONFIG)?.let { applyConfig(it) }
            }
            ACTION_START -> {
                intent.getStringExtra(EXTRA_CONFIG)?.let { applyConfig(it) }
                startForegroundNotification()
                isRunning = true

                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_DATA)
                }

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                setupOverlays()
                startScreenCapture(resultCode, resultData)

                mainHandler.removeCallbacks(scanRunnable)
                mainHandler.postDelayed(scanRunnable, 600L)
            }
        }
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!isRunning || virtualDisplay == null) return
        mainHandler.postDelayed({ updateCaptureSurfaceSize() }, 300L)
    }

    private fun initMlKit() {
        textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.THAI)
            .build()
        translator = Translation.getClient(options)

        val conditions = DownloadConditions.Builder().build()
        translator?.downloadModelIfNeeded(conditions)
            ?.addOnSuccessListener {
                isModelReady = true
                showOverlayText("พร้อมแปลภาษาแล้ว")
                mainHandler.postDelayed({
                    if (lastSourceText.isEmpty()) hideOverlayText()
                }, 2000L)
            }
            ?.addOnFailureListener {
                isModelReady = false
                showOverlayText("โหลดไฟล์ภาษาไทยไม่สำเร็จ กรุณาเชื่อมต่อเน็ตครั้งแรก")
            }
    }

    private fun startForegroundNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "แปลภาษาทับหน้าจอเกม",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Game Translator กำลังทำงาน")
            .setContentText("กำลังแปลภาษาอังกฤษเป็นไทยอัตโนมัติ")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun applyConfig(configJson: String) {
        try {
            val json = JSONObject(configJson)
            scanZone = json.optString("zone", scanZone)
            scanIntervalMs = json.optLong("intervalMs", scanIntervalMs).coerceIn(400L, 3000L)
            fontSizeSp = json.optDouble("fontSize", fontSizeSp.toDouble()).toFloat().coerceIn(12f, 28f)
            bgOpacity = json.optDouble("bgOpacity", bgOpacity.toDouble()).toFloat().coerceIn(0f, 1f)
            updateOverlayStyle()
        } catch (_: Exception) {
        }
    }

    private fun setupOverlays() {
        if (overlayTextView == null) {
            val tv = TextView(this).apply {
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), dp(8))
                text = if (isModelReady) "พร้อมแปลภาษาแล้ว" else "กำลังโหลดชุดภาษาไทย (ครั้งแรกเท่านั้น)..."
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = if (scanZone == "top") {
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                } else {
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL
                }
                y = dp(44)
            }

            overlayTextView = tv
            overlayParams = params
            windowManager.addView(tv, params)
            updateOverlayStyle()
        }

        if (toggleButton == null) {
            val btn = TextView(this).apply {
                text = "แปล: เปิด"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = GradientDrawable().apply {
                    setColor(Color.argb(190, 15, 23, 42))
                    cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), Color.parseColor("#38BDF8"))
                }
                setOnClickListener {
                    isPaused = !isPaused
                    text = if (isPaused) "แปล: พัก" else "แปล: เปิด"
                    if (isPaused) {
                        hideOverlayText()
                    }
                }
                setOnLongClickListener {
                    stopSelf()
                    true
                }
            }

            val btnParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.END
                x = dp(10)
                y = dp(42)
            }

            toggleButton = btn
            windowManager.addView(btn, btnParams)
        }
    }

    private fun updateOverlayStyle() {
        val tv = overlayTextView ?: return
        mainHandler.post {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, fontSizeSp)
            tv.maxWidth = (resources.displayMetrics.widthPixels * 0.90f).toInt()

            val alpha = (bgOpacity * 255).toInt().coerceIn(0, 255)
            tv.background = GradientDrawable().apply {
                setColor(Color.argb(alpha, 0, 0, 0))
                cornerRadius = dp(12).toFloat()
            }

            overlayParams?.let { params ->
                params.gravity = if (scanZone == "top") {
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                } else {
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL
                }
                try {
                    windowManager.updateViewLayout(tv, params)
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun computeCaptureDimensions(): Pair<Int, Int> {
        val (rawW, rawH) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }

        val maxSide = maxOf(rawW, rawH).coerceAtLeast(1)
        val scale = minOf(1f, 960f / maxSide)
        val w = (((rawW * scale).toInt() / 2) * 2).coerceAtLeast(2)
        val h = (((rawH * scale).toInt() / 2) * 2).coerceAtLeast(2)
        return w to h
    }

    private fun startScreenCapture(resultCode: Int, data: Intent) {
        releaseCaptureResources()

        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjection = mpManager.getMediaProjection(resultCode, data)

        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post { stopSelf() }
            }
        }, mainHandler)

        val (w, h) = computeCaptureDimensions()
        captureWidth = w
        captureHeight = h

        imageReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)

        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "GameTranslatorDisplay",
            captureWidth,
            captureHeight,
            resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            captureHandler
        )
    }

    private fun updateCaptureSurfaceSize() {
        val (w, h) = computeCaptureDimensions()
        if (w == captureWidth && h == captureHeight) return

        try {
            captureWidth = w
            captureHeight = h
            val oldReader = imageReader
            val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            imageReader = newReader
            virtualDisplay?.resize(w, h, resources.displayMetrics.densityDpi)
            virtualDisplay?.surface = newReader.surface
            oldReader?.close()
        } catch (_: Exception) {
        }
    }

    private fun captureAndTranslate() {
        val reader = imageReader
        if (reader == null) {
            isProcessing.set(false)
            return
        }

        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        }

        if (image == null) {
            isProcessing.set(false)
            return
        }

        val croppedBitmap: Bitmap? = try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val rowPadding = rowStride - pixelStride * captureWidth
            val fullWidth = captureWidth + rowPadding / pixelStride

            val fullBitmap = Bitmap.createBitmap(fullWidth, captureHeight, Bitmap.Config.ARGB_8888)
            fullBitmap.copyPixelsFromBuffer(buffer)

            val cropY: Int
            val cropH: Int
            when (scanZone) {
                "top" -> {
                    cropY = 0
                    cropH = (captureHeight * 0.50f).toInt().coerceAtLeast(1)
                }
                "bottom" -> {
                    cropY = (captureHeight * 0.50f).toInt()
                    cropH = (captureHeight - cropY).coerceAtLeast(1)
                }
                else -> {
                    cropY = 0
                    cropH = captureHeight
                }
            }

            val safeWidth = captureWidth.coerceAtMost(fullBitmap.width)
            val safeHeight = cropH.coerceAtMost(fullBitmap.height - cropY)
            val result = Bitmap.createBitmap(fullBitmap, 0, cropY, safeWidth, safeHeight)
            fullBitmap.recycle()
            result
        } catch (_: Exception) {
            null
        } finally {
            image.close()
        }

        if (croppedBitmap == null) {
            isProcessing.set(false)
            return
        }

        val recognizer = textRecognizer
        if (recognizer == null) {
            croppedBitmap.recycle()
            isProcessing.set(false)
            return
        }

        val inputImage = InputImage.fromBitmap(croppedBitmap, 0)
        recognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                val lines = visionText.textBlocks
                    .map { it.text.replace("\n", " ").trim() }
                    .filter { Regex("[A-Za-z]{2,}").containsMatchIn(it) }

                val combined = lines.joinToString("\n").trim()
                if (combined.isEmpty()) {
                    if (lastSourceText.isNotEmpty()) {
                        lastSourceText = ""
                        hideOverlayText()
                    }
                    croppedBitmap.recycle()
                    isProcessing.set(false)
                    return@addOnSuccessListener
                }

                if (combined == lastSourceText) {
                    croppedBitmap.recycle()
                    isProcessing.set(false)
                    return@addOnSuccessListener
                }

                lastSourceText = combined
                translator?.translate(combined)
                    ?.addOnSuccessListener { translated ->
                        if (!isPaused) {
                            showOverlayText(translated.trim())
                        }
                    }
                    ?.addOnCompleteListener {
                        croppedBitmap.recycle()
                        isProcessing.set(false)
                    }
                    ?: run {
                        croppedBitmap.recycle()
                        isProcessing.set(false)
                    }
            }
            .addOnFailureListener {
                croppedBitmap.recycle()
                isProcessing.set(false)
            }
    }

    private fun showOverlayText(text: String) {
        mainHandler.post {
            overlayTextView?.apply {
                this.text = text
                visibility = View.VISIBLE
            }
        }
    }

    private fun hideOverlayText() {
        mainHandler.post {
            overlayTextView?.visibility = View.GONE
        }
    }

    private fun releaseCaptureResources() {
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null

        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null

        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    override fun onDestroy() {
        isRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        releaseCaptureResources()

        overlayTextView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        overlayTextView = null

        toggleButton?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        toggleButton = null

        try { textRecognizer?.close() } catch (_: Exception) {}
        try { translator?.close() } catch (_: Exception) {}
        captureThread?.quitSafely()
        super.onDestroy()
    }
}

