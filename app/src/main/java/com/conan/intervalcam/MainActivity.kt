/*
 * 定时拍照 (IntervalCam) — https://github.com/conanlee/interval-camera
 *
 * 精神：按一个按钮，手机后镜头就按固定间隔一直拍；切到别的 App、锁屏也继续拍。
 * App 只负责「拍 + 存进手机」，上传交给用户另外的自动上传 App，所以这里不做压缩、不做上传。
 *
 * 原则：
 *  - 背景拍照只能靠前台服务（foregroundServiceType=camera），通知栏常驻通知是系统规定，拿不掉。
 *  - 间隔 1~10 秒由用户调；按「开始时间 + n×间隔」排程，不累积误差；上一张没存完就跳过这一拍。
 *  - 解析度从手机镜头实际支持的尺寸里选；默认最高。
 *  - 存放文件夹由用户用系统选择器挑（方便对准上传 App 监看的文件夹）；没选就存 Pictures/IntervalCam。
 *  - 拍照中锁住设置，避免改到一半。
 * 完整需求与设计见 DESIGN.md。
 */
package com.conan.intervalcam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var intervalLabel: TextView
    private lateinit var intervalBar: SeekBar
    private lateinit var resolutionSpinner: Spinner
    private lateinit var folderLabel: TextView
    private lateinit var folderButton: Button
    private lateinit var startStopButton: Button
    private lateinit var statusLabel: TextView

    /** 第一项 "" = 最高解析度，其余是 "宽x高" */
    private val resolutionValues = mutableListOf("")
    private val ui = Handler(Looper.getMainLooper())

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            prefs.folderUri = uri
            showFolder()
        }
    }

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.CAMERA] == true) CaptureService.start(this)
            else Toast.makeText(this, "需要相机权限才能拍照", Toast.LENGTH_LONG).show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)

        intervalLabel = findViewById(R.id.intervalLabel)
        intervalBar = findViewById(R.id.intervalBar)
        resolutionSpinner = findViewById(R.id.resolutionSpinner)
        folderLabel = findViewById(R.id.folderLabel)
        folderButton = findViewById(R.id.folderButton)
        startStopButton = findViewById(R.id.startStopButton)
        statusLabel = findViewById(R.id.statusLabel)

        // 间隔 1~10 秒（SeekBar 0~9）
        intervalBar.progress = prefs.intervalSec - 1
        intervalLabel.text = "间隔：${prefs.intervalSec} 秒"
        intervalBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                prefs.intervalSec = p + 1
                intervalLabel.text = "间隔：${p + 1} 秒"
            }
            override fun onStartTrackingTouch(s: SeekBar) {}
            override fun onStopTrackingTouch(s: SeekBar) {}
        })

        setupResolutions()

        showFolder()
        folderButton.setOnClickListener { pickFolder.launch(prefs.folderUri) }
        folderButton.setOnLongClickListener {
            prefs.folderUri = null
            showFolder()
            Toast.makeText(this, "已改回默认文件夹", Toast.LENGTH_SHORT).show()
            true
        }

        startStopButton.setOnClickListener {
            if (CaptureService.running) CaptureService.stop(this) else requestAndStart()
        }
    }

    private fun setupResolutions() {
        val labels = mutableListOf("最高解析度")
        try {
            val cm = getSystemService(CameraManager::class.java)
            val backId = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            }
            val sizes = backId?.let {
                cm.getCameraCharacteristics(it)
                    .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(ImageFormat.JPEG)
            }.orEmpty()
                .filter { it.width * it.height >= 640 * 480 }
                .sortedByDescending { it.width * it.height }
                .distinctBy { "${it.width}x${it.height}" }
            for (s in sizes) {
                resolutionValues += "${s.width}x${s.height}"
                labels += "%d × %d（%.1f MP）".format(s.width, s.height, s.width * s.height / 1_000_000.0)
            }
        } catch (_: Exception) { }

        resolutionSpinner.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        resolutionSpinner.setSelection(resolutionValues.indexOf(prefs.resolution).coerceAtLeast(0))
        resolutionSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                prefs.resolution = resolutionValues[pos]
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
    }

    private fun showFolder() {
        val uri: Uri? = prefs.folderUri
        folderLabel.text = if (uri == null) "默认：Pictures/IntervalCam"
        else DocumentFile.fromTreeUri(this, uri)?.name ?: uri.toString()
    }

    private fun requestAndStart() {
        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) CaptureService.start(this) else askPermissions.launch(missing.toTypedArray())
    }

    // 每半秒刷新一次状态
    private val refresh = object : Runnable {
        override fun run() {
            val on = CaptureService.running
            startStopButton.text = if (on) "停止" else "开始拍照"
            intervalBar.isEnabled = !on
            resolutionSpinner.isEnabled = !on
            folderButton.isEnabled = !on
            statusLabel.text = buildString {
                if (on) append("拍照中 · 已拍 ${CaptureService.shotCount} 张")
                else if (CaptureService.shotCount > 0) append("上次共拍 ${CaptureService.shotCount} 张")
                CaptureService.lastError?.let { append("\n").append(it) }
            }
            ui.postDelayed(this, 500)
        }
    }

    override fun onResume() { super.onResume(); ui.post(refresh) }
    override fun onPause() { ui.removeCallbacks(refresh); super.onPause() }
}
