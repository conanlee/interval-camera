package com.conan.intervalcam

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.LifecycleService
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * 前台服务，同时负责：
 *  1. 浮动视窗（开始/停止、预览、设定三个图示按钮，可拖动）
 *  2. CameraX 定时拍照（只在拍照或预览时才开镜头）
 * foregroundServiceType="camera" 是安卓允许 App 在背景/锁屏继续用镜头的正规方式，通知栏常驻通知拿不掉。
 * 服务由前景的 MainActivity 启动，浮动视窗开着的期间一直在，所以随时按开始都能用镜头。
 */
class CaptureService : LifecycleService() {

    companion object {
        private const val ACTION_SHOW = "show"
        private const val ACTION_STOP_CAPTURE = "stop_capture"
        private const val ACTION_CLOSE = "close"
        private const val CHANNEL = "tl"
        private const val NOTIF_ID = 1
        private const val TAG = "TL"

        // 给设定画面读的状态（同一个进程，用静态变量）
        @Volatile var running = false; private set
        @Volatile var shotCount = 0; private set
        @Volatile var lastError: String? = null; private set

        /** 只能从前景画面呼叫（MainActivity） */
        fun show(ctx: Context) = ContextCompat.startForegroundService(
            ctx, Intent(ctx, CaptureService::class.java).setAction(ACTION_SHOW))

        fun close(ctx: Context) {
            ctx.startService(Intent(ctx, CaptureService::class.java).setAction(ACTION_CLOSE))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val nameFormat = SimpleDateFormat("yyyyMMdd_HHmmssSSS", Locale.US)

    private var inForeground = false
    private var provider: ProcessCameraProvider? = null
    private var imageCapture: ImageCapture? = null
    private var preview: Preview? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var intervalMs = 3000L
    private var startTime = 0L
    private var tick = 0L
    @Volatile private var busy = false

    // 浮动视窗
    private lateinit var wm: WindowManager
    private var overlay: View? = null
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var btnStartStop: ImageView
    private lateinit var countText: TextView
    private lateinit var previewView: PreviewView

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (!inForeground) {
            createChannel()
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            )
            inForeground = true
        }
        when (intent?.action) {
            ACTION_SHOW -> showOverlay()
            ACTION_STOP_CAPTURE -> stopCapture()
            ACTION_CLOSE -> stopSelf()
            else -> if (overlay == null) stopSelf()
        }
        return START_NOT_STICKY
    }

    // ---------- 浮动视窗 ----------

    @SuppressLint("InflateParams")
    private fun showOverlay() {
        if (overlay != null) return
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val v = LayoutInflater.from(this).inflate(R.layout.overlay, null)
        btnStartStop = v.findViewById(R.id.btnStartStop)
        countText = v.findViewById(R.id.count)
        previewView = v.findViewById(R.id.preview)
        previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE

        val prefs = Prefs(this)
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.overlayX
            y = prefs.overlayY
        }

        btnStartStop.setOnTouchListener(DragOrTap { if (running) stopCapture() else startCapture() })
        v.findViewById<View>(R.id.btnPreview).setOnTouchListener(DragOrTap { togglePreview() })
        v.findViewById<View>(R.id.btnSettings).setOnTouchListener(DragOrTap {
            startActivity(
                Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        })

        wm.addView(v, params)
        overlay = v
        refreshUi()
    }

    /** 按住拖动就移动视窗，轻点就当按钮。 */
    private inner class DragOrTap(private val onTap: () -> Unit) : View.OnTouchListener {
        private val slop = ViewConfiguration.get(this@CaptureService).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = params.x; startY = params.y
                    dragging = false
                    v.alpha = 0.5f
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        overlay?.let { wm.updateViewLayout(it, params) }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    v.alpha = 1f
                    if (dragging) Prefs(this@CaptureService).saveOverlayPos(params.x, params.y)
                    else onTap()
                }
                MotionEvent.ACTION_CANCEL -> v.alpha = 1f
            }
            return true
        }
    }

    private fun refreshUi() {
        overlay ?: return
        btnStartStop.setImageResource(if (running) R.drawable.ic_stop else R.drawable.ic_play)
        countText.visibility = if (running) View.VISIBLE else View.GONE
        countText.text = shotCount.toString()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    // ---------- 镜头 ----------

    /** 只绑定现在需要的用例（拍照、预览）；都不需要就关镜头。 */
    private fun rebindCamera(then: (() -> Unit)? = null) {
        val p = provider
        if (p == null) {
            val future = ProcessCameraProvider.getInstance(this)
            future.addListener({
                try {
                    provider = future.get()
                    rebindCamera(then)
                } catch (e: Exception) {
                    fail("镜头开启失败：${e.message}")
                }
            }, ContextCompat.getMainExecutor(this))
            return
        }
        try {
            p.unbindAll()
            val cases = listOfNotNull<UseCase>(imageCapture, preview)
            if (cases.isNotEmpty()) {
                p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, *cases.toTypedArray())
            }
            then?.invoke()
        } catch (e: Exception) {
            fail("镜头开启失败：${e.message}")
        }
    }

    private fun togglePreview() {
        if (preview == null) {
            val pv = Preview.Builder().build()
            pv.setSurfaceProvider(previewView.surfaceProvider)
            preview = pv
            previewView.visibility = View.VISIBLE
        } else {
            preview = null
            previewView.visibility = View.GONE
        }
        rebindCamera()
    }

    private fun startCapture() {
        if (running) return
        val prefs = Prefs(this)
        intervalMs = prefs.intervalSec * 1000L
        imageCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setResolutionSelector(resolutionSelector(prefs.resolution))
            .build()
        running = true
        shotCount = 0
        lastError = null
        busy = false

        // 锁屏后 CPU 也要醒着，定时器才会准
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TL::capture")
            .apply { acquire() }

        refreshUi()
        rebindCamera {
            if (running) {
                startTime = SystemClock.uptimeMillis()
                tick = 0
                handler.post(tickRunnable)
            }
        }
    }

    private fun stopCapture() {
        if (!running) return
        running = false
        handler.removeCallbacks(tickRunnable)
        imageCapture = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        rebindCamera()
        refreshUi()
    }

    private fun resolutionSelector(res: String): ResolutionSelector {
        val parts = res.split("x").mapNotNull { it.toIntOrNull() }
        if (parts.size != 2) {
            return ResolutionSelector.Builder()
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                .build()
        }
        val size = Size(parts[0], parts[1])
        val ratio = size.width.toFloat() / size.height
        val aspect = if (abs(ratio - 16f / 9f) < abs(ratio - 4f / 3f))
            AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        else AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY
        return ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspect)
            .setResolutionStrategy(
                ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            )
            .build()
    }

    /** 按「开始时间 + n × 间隔」排程，不会越拍越慢；上一张还没存完就跳过这一拍。 */
    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            if (!busy) takeOne()
            tick++
            handler.postAtTime(this, startTime + tick * intervalMs)
        }
    }

    private fun takeOne() {
        val capture = imageCapture ?: return
        val name = "IMG_" + nameFormat.format(Date())
        val (options, stream) = try {
            prepareOutput(name)
        } catch (e: Exception) {
            fail("存档失败：${e.message}"); return
        } ?: return

        busy = true
        capture.takePicture(options, ioExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                runCatching { stream?.close() }
                busy = false
                shotCount++
                handler.post { refreshUi() }
            }

            override fun onError(e: ImageCaptureException) {
                runCatching { stream?.close() }
                busy = false
                Log.w(TAG, "capture failed", e)
                lastError = "拍照失败：${e.message}"
            }
        })
    }

    /** 有选文件夹就写进那个文件夹（SAF），没选就存到 Pictures/IntervalCam。 */
    private fun prepareOutput(name: String): Pair<ImageCapture.OutputFileOptions, OutputStream?>? {
        val folder = Prefs(this).folderUri
        if (folder == null) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.jpg")
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/IntervalCam")
            }
            val opts = ImageCapture.OutputFileOptions.Builder(
                contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
            ).build()
            return opts to null
        }
        val dir = DocumentFile.fromTreeUri(this, folder)
        if (dir == null || !dir.canWrite()) { fail("无法写入存放文件夹，请重新选择"); return null }
        val file = dir.createFile("image/jpeg", name)
        if (file == null) { fail("无法在文件夹建立文件，请重新选择文件夹"); return null }
        val stream = contentResolver.openOutputStream(file.uri)
        if (stream == null) { fail("无法写入文件夹"); return null }
        return ImageCapture.OutputFileOptions.Builder(stream).build() to stream
    }

    /** 出错：停止拍照（浮动视窗保留），跳提示。 */
    private fun fail(msg: String) {
        Log.w(TAG, msg)
        lastError = msg
        handler.post {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            stopCapture()
        }
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        runCatching { provider?.unbindAll() }
        imageCapture = null
        preview = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        overlay?.let { runCatching { wm.removeView(it) } }
        overlay = null
        ioExecutor.shutdown()
        super.onDestroy()
    }

    // ---------- 通知 ----------

    private fun createChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "TL", NotificationManager.IMPORTANCE_MIN)
        )
    }

    private fun buildNotification(): Notification {
        val openSettings = PendingIntent.getActivity(
            this, 0,
            Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_dot)
            .setContentTitle("TL")
            .setContentText(if (running) "已拍 $shotCount 张" else "待命")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(openSettings)
        if (running) {
            b.addAction(0, "停止", PendingIntent.getService(
                this, 1, Intent(this, CaptureService::class.java).setAction(ACTION_STOP_CAPTURE),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        }
        b.addAction(0, "关闭", PendingIntent.getService(
            this, 2, Intent(this, CaptureService::class.java).setAction(ACTION_CLOSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        return b.build()
    }
}
