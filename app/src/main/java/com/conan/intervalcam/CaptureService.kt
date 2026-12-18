package com.conan.intervalcam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.widget.Toast
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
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
 * 前台服务：绑定 CameraX 的 ImageCapture（不需要预览画面），按固定间隔拍照。
 * 前台服务 + foregroundServiceType="camera" 是安卓允许 App 在背景/锁屏继续使用镜头的唯一正规方式，
 * 代价是通知栏必须一直有通知。
 */
class CaptureService : LifecycleService() {

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        private const val CHANNEL = "capture"
        private const val NOTIF_ID = 1
        private const val TAG = "IntervalCam"

        // 给画面读的状态（同一个进程，简单用静态变量）
        @Volatile var running = false; private set
        @Volatile var shotCount = 0; private set
        @Volatile var lastError: String? = null; private set

        fun start(ctx: Context) = ContextCompat.startForegroundService(
            ctx, Intent(ctx, CaptureService::class.java).setAction(ACTION_START))

        fun stop(ctx: Context) = ctx.startService(
            Intent(ctx, CaptureService::class.java).setAction(ACTION_STOP))
    }

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var imageCapture: ImageCapture? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var intervalMs = 3000L
    private var startTime = 0L
    private var tick = 0L
    @Volatile private var busy = false
    private val nameFormat = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_START -> if (!running) begin()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        createChannel()
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification("准备镜头…"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        )
        running = true
        shotCount = 0
        lastError = null

        // 锁屏后 CPU 也要醒着，定时器才会准
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IntervalCam::capture")
            .apply { acquire() }

        val prefs = Prefs(this)
        intervalMs = prefs.intervalSec * 1000L

        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setResolutionSelector(resolutionSelector(prefs.resolution))
                    .build()
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, capture)
                imageCapture = capture
                startTime = SystemClock.uptimeMillis()
                tick = 0
                handler.post(tickRunnable)
            } catch (e: Exception) {
                fail("镜头开启失败：${e.message}")
            }
        }, ContextCompat.getMainExecutor(this))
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
                handler.post { updateNotification("已拍 $shotCount 张 · 每 ${intervalMs / 1000} 秒") }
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

    private fun fail(msg: String) {
        Log.w(TAG, msg)
        lastError = msg
        handler.post {
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        runCatching { ProcessCameraProvider.getInstance(this).get().unbindAll() }
        imageCapture = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        ioExecutor.shutdown()
        super.onDestroy()
    }

    // ---------- 通知 ----------

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "定时拍照", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildNotification(text: String): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("定时拍照中")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp)
            .addAction(0, "停止", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        if (!running) return
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }
}
