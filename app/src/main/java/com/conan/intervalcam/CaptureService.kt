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
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.MediaStore
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import android.util.Size
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast
import androidx.camera.core.Camera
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
import androidx.media.VolumeProviderCompat
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * 前台服務，同時負責：
 *  1. 浮動視窗（四顆鏡頭鈕、預覽、隱藏、關閉；可拖動，靠近邊緣才吸附）
 *  2. CameraX 定時拍照（只在拍照或預覽時才開鏡頭）
 *  3. 拍照中按音量鍵停止（用 MediaSession 的遠端音量把音量鍵接過來，要實測）
 * foregroundServiceType="camera" 是安卓允許 App 在背景／鎖屏繼續用鏡頭的正規方式，通知常駐拿不掉。
 * 服務一定由前景畫面（MainActivity）啟動，之後隨時都能用鏡頭。
 */
class CaptureService : LifecycleService() {

    companion object {
        private const val ACTION_SHOW = "show"
        private const val ACTION_START = "start"
        private const val ACTION_STOP_CAPTURE = "stop_capture"
        private const val ACTION_CLOSE = "close"
        private const val EXTRA_LENS = "lens"
        private const val CHANNEL = "tl"
        private const val NOTIF_ID = 1
        private const val TAG = "TL"

        // 給設定畫面讀的狀態（同一個行程，用靜態變數）
        @Volatile var running = false; private set
        @Volatile var lastError: String? = null; private set

        /** 叫出浮動視窗。只能從前景畫面呼叫。 */
        fun show(ctx: Context) = ContextCompat.startForegroundService(
            ctx, Intent(ctx, CaptureService::class.java).setAction(ACTION_SHOW))

        /** 小工具：直接用某顆鏡頭開始拍，不顯示浮動視窗。只能從前景畫面呼叫。 */
        fun startFromWidget(ctx: Context, lens: Lens) = ContextCompat.startForegroundService(
            ctx, Intent(ctx, CaptureService::class.java).setAction(ACTION_START).putExtra(EXTRA_LENS, lens.name))

        fun close(ctx: Context) {
            ctx.startService(Intent(ctx, CaptureService::class.java).setAction(ACTION_CLOSE))
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val timeFormat = SimpleDateFormat("yyyyMMdd_HHmmssSSS", Locale.US)

    private var inForeground = false
    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var preview: Preview? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var session: MediaSessionCompat? = null

    /** 現在（或預覽要用）的鏡頭 */
    private var lens = Lens.MAIN

    private var intervalMs = 3000L
    private var startTime = 0L
    private var tick = 0L
    @Volatile private var busy = false

    // 浮動視窗
    private lateinit var wm: WindowManager
    private var overlay: View? = null
    private var overlayVisible = false
    private lateinit var params: WindowManager.LayoutParams
    private lateinit var previewView: PreviewView
    private val lensButtons = mutableMapOf<Lens, TextView>()

    override fun onCreate() {
        super.onCreate()
        lens = Prefs(this).lastLens
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
    }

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
            ACTION_START -> {
                val l = intent.getStringExtra(EXTRA_LENS)
                    ?.let { runCatching { Lens.valueOf(it) }.getOrNull() } ?: Lens.MAIN
                startCapture(l)
            }
            ACTION_STOP_CAPTURE -> stopCapture()
            ACTION_CLOSE -> stopSelf()
            else -> if (!running && !overlayVisible) stopSelf()
        }
        return START_NOT_STICKY
    }

    // ---------- 浮動視窗 ----------

    @SuppressLint("InflateParams")
    private fun showOverlay() {
        if (overlay == null) {
            val v = LayoutInflater.from(this).inflate(R.layout.overlay, null)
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

            val ids = mapOf(
                Lens.WIDE to R.id.lensWide, Lens.MAIN to R.id.lensMain,
                Lens.TELE to R.id.lensTele, Lens.FRONT to R.id.lensFront
            )
            for ((l, id) in ids) {
                val b = v.findViewById<TextView>(id)
                lensButtons[l] = b
                val available = Lenses.resolve(this, l) != null
                if (!available) b.alpha = 0.3f
                b.setOnTouchListener(DragOrTap {
                    if (!available) toast("這支手機不讓 App 使用${l.displayName}鏡頭")
                    else if (running && lens == l) stopCapture()
                    else startCapture(l)
                })
            }
            v.findViewById<View>(R.id.btnPreview).setOnTouchListener(DragOrTap { togglePreview() })
            v.findViewById<View>(R.id.btnHide).setOnTouchListener(DragOrTap { hideOverlay() })
            v.findViewById<View>(R.id.btnClose).setOnTouchListener(DragOrTap { stopSelf() })
            overlay = v
        }
        if (!overlayVisible) {
            wm.addView(overlay, params)
            overlayVisible = true
        }
        refreshUi()
    }

    private fun hideOverlay() {
        if (!overlayVisible) return
        if (preview != null) togglePreview()
        overlay?.let { runCatching { wm.removeView(it) } }
        overlayVisible = false
        refreshUi()
    }

    /** 按住拖動就移動視窗，輕點就當按鈕。放開時靠近邊緣才吸過去。 */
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
                    v.alpha = v.alpha * 0.5f
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                    if (dragging) {
                        params.x = startX + dx.toInt()
                        params.y = startY + dy.toInt()
                        updateLayout()
                    }
                }
                MotionEvent.ACTION_UP -> {
                    v.alpha = v.alpha * 2f
                    if (dragging) {
                        snapToEdge()
                        Prefs(this@CaptureService).saveOverlayPos(params.x, params.y)
                    } else onTap()
                }
                MotionEvent.ACTION_CANCEL -> v.alpha = v.alpha * 2f
            }
            return true
        }
    }

    private fun updateLayout() {
        if (overlayVisible) overlay?.let { runCatching { wm.updateViewLayout(it, params) } }
    }

    private fun snapToEdge() {
        val v = overlay ?: return
        val (sw, sh) = screenSize()
        val threshold = (48 * resources.displayMetrics.density).toInt()
        if (params.x < threshold) params.x = 0
        else if (sw - (params.x + v.width) < threshold) params.x = sw - v.width
        if (params.y < threshold) params.y = 0
        else if (sh - (params.y + v.height) < threshold) params.y = sh - v.height
        updateLayout()
    }

    private fun screenSize(): Pair<Int, Int> =
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val dm = resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }

    private fun refreshUi() {
        if (overlay != null) {
            for ((l, b) in lensButtons) {
                val active = running && l == lens
                b.text = if (active) "■" else l.label
                b.setTextColor(if (active) Color.parseColor("#4CAF50") else Color.WHITE)
            }
        }
        if (inForeground) {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
        }
    }

    // ---------- 鏡頭 ----------

    /** 只綁定現在需要的用例（拍照、預覽）；都不需要就關鏡頭。 */
    private fun rebindCamera(then: (() -> Unit)? = null) {
        val p = provider
        if (p == null) {
            val future = ProcessCameraProvider.getInstance(this)
            future.addListener({
                try {
                    provider = future.get()
                    rebindCamera(then)
                } catch (e: Exception) {
                    fail("鏡頭開啟失敗：${e.message}")
                }
            }, ContextCompat.getMainExecutor(this))
            return
        }
        try {
            p.unbindAll()
            camera = null
            val cases = listOfNotNull<UseCase>(imageCapture, preview)
            if (cases.isNotEmpty()) {
                val target = Lenses.resolve(this, lens)
                    ?: return fail("這支手機不讓 App 使用${lens.displayName}鏡頭")
                val cam = p.bindToLifecycle(this, Lenses.selectorFor(target.cameraId), *cases.toTypedArray())
                if (target.zoom != 1f) cam.cameraControl.setZoomRatio(target.zoom)
                camera = cam
            }
            then?.invoke()
        } catch (e: Exception) {
            fail("鏡頭開啟失敗：${e.message}")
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

    private fun startCapture(newLens: Lens) {
        if (running) {
            if (newLens == lens) return
            stopCapture(rebind = false)
        }
        lens = newLens
        val prefs = Prefs(this)
        prefs.lastLens = newLens
        intervalMs = prefs.intervalSec * 1000L
        imageCapture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .setResolutionSelector(resolutionSelector(prefs.resolution))
            .build()
        running = true
        lastError = null
        busy = false

        // 鎖屏後 CPU 也要醒著，定時器才會準
        wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TL::capture")
            .apply { acquire() }
        startVolumeWatch()

        refreshUi()
        rebindCamera {
            if (running) {
                startTime = SystemClock.uptimeMillis()
                tick = 0
                handler.removeCallbacks(tickRunnable)
                handler.post(tickRunnable)
            }
        }
    }

    private fun stopCapture(rebind: Boolean = true) {
        if (!running) return
        running = false
        handler.removeCallbacks(tickRunnable)
        imageCapture = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        stopVolumeWatch()
        if (rebind) rebindCamera()
        refreshUi()
        // 用小工具開始、沒有浮動視窗的話，停了就整個關掉
        if (rebind && !overlayVisible) stopSelf()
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

    /** 按「開始時間 + n × 間隔」排程，不會越拍越慢；上一張還沒存完就跳過這一拍。 */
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
        val name = Prefs(this).prefix + "_" + timeFormat.format(Date())
        val (options, stream) = try {
            prepareOutput(name)
        } catch (e: Exception) {
            fail("存檔失敗：${e.message}"); return
        } ?: return

        busy = true
        capture.takePicture(options, ioExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                runCatching { stream?.close() }
                busy = false
            }

            override fun onError(e: ImageCaptureException) {
                runCatching { stream?.close() }
                busy = false
                Log.w(TAG, "capture failed", e)
                lastError = "拍照失敗：${e.message}"
            }
        })
    }

    /** 有選資料夾就寫進那個資料夾（SAF），沒選就存到 Pictures/IntervalCam。 */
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
        if (dir == null || !dir.canWrite()) { fail("無法寫入存放資料夾，請重新選擇"); return null }
        val file = dir.createFile("image/jpeg", name)
        if (file == null) { fail("無法在資料夾建立檔案，請重新選擇資料夾"); return null }
        val stream = contentResolver.openOutputStream(file.uri)
        if (stream == null) { fail("無法寫入資料夾"); return null }
        return ImageCapture.OutputFileOptions.Builder(stream).build() to stream
    }

    // ---------- 音量鍵停止 ----------

    /** 拍照期間假裝成遠端播放，系統就會把音量鍵交給這裡；大聲或小聲都算停止。 */
    private fun startVolumeWatch() {
        stopVolumeWatch()
        try {
            val s = MediaSessionCompat(this, "TL")
            s.setPlaybackToRemote(object : VolumeProviderCompat(VOLUME_CONTROL_RELATIVE, 100, 50) {
                override fun onAdjustVolume(direction: Int) {
                    if (direction != 0) handler.post { stopByVolumeKey() }
                }
            })
            s.setPlaybackState(
                PlaybackStateCompat.Builder()
                    .setState(PlaybackStateCompat.STATE_PLAYING, 0, 1f)
                    .build()
            )
            s.isActive = true
            session = s
        } catch (e: Exception) {
            Log.w(TAG, "volume watch failed", e)
        }
    }

    private fun stopVolumeWatch() {
        session?.let { runCatching { it.isActive = false; it.release() } }
        session = null
    }

    private fun stopByVolumeKey() {
        if (!running) return
        vibrate()
        stopCapture()
    }

    private fun vibrate() {
        runCatching {
            @Suppress("DEPRECATION")
            (getSystemService(VIBRATOR_SERVICE) as Vibrator)
                .vibrate(VibrationEffect.createOneShot(150, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    // ---------- 其他 ----------

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    /** 出錯：停止拍照，跳提示。 */
    private fun fail(msg: String) {
        Log.w(TAG, msg)
        lastError = msg
        handler.post {
            toast(msg)
            stopCapture()
        }
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        stopVolumeWatch()
        runCatching { provider?.unbindAll() }
        imageCapture = null
        preview = null
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        if (overlayVisible) overlay?.let { runCatching { wm.removeView(it) } }
        overlay = null
        overlayVisible = false
        ioExecutor.shutdown()
        super.onDestroy()
    }

    // ---------- 通知：不放標題文字，用點的顏色表示狀態（白 = 待命、綠 = 拍照中） ----------

    private fun createChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "TL", NotificationManager.IMPORTANCE_MIN)
        )
    }

    private fun dot(color: Int): Bitmap {
        val size = 96
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = color
        c.drawCircle(size / 2f, size / 2f, size * 0.22f, p)
        p.style = Paint.Style.STROKE
        p.strokeWidth = 2f
        p.color = Color.parseColor("#80808080")
        c.drawCircle(size / 2f, size / 2f, size * 0.22f, p)
        return bmp
    }

    private fun servicePI(code: Int, action: String) = PendingIntent.getService(
        this, code, Intent(this, CaptureService::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun buildNotification(): Notification {
        val settingsPI = PendingIntent.getActivity(
            this, 0,
            Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_dot)
            .setLargeIcon(dot(if (running) Color.parseColor("#4CAF50") else Color.WHITE))
            .setShowWhen(false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(settingsPI)
            .addAction(0, "設定", settingsPI)
        if (!overlayVisible) b.addAction(0, "顯示", servicePI(3, ACTION_SHOW))
        if (running) b.addAction(0, "停止", servicePI(1, ACTION_STOP_CAPTURE))
        b.addAction(0, "關閉", servicePI(2, ACTION_CLOSE))
        return b.build()
    }
}
