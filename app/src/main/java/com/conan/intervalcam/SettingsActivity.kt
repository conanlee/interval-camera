/* TL 设定画面：间隔、解析度、存放文件夹。总说明见 MainActivity.kt 顶端与 DESIGN.md。 */
package com.conan.intervalcam

import android.content.Intent
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.Uri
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
import androidx.documentfile.provider.DocumentFile

class SettingsActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var intervalLabel: TextView
    private lateinit var intervalBar: SeekBar
    private lateinit var resolutionSpinner: Spinner
    private lateinit var folderLabel: TextView
    private lateinit var folderButton: Button
    private lateinit var closeOverlayButton: Button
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        prefs = Prefs(this)

        intervalLabel = findViewById(R.id.intervalLabel)
        intervalBar = findViewById(R.id.intervalBar)
        resolutionSpinner = findViewById(R.id.resolutionSpinner)
        folderLabel = findViewById(R.id.folderLabel)
        folderButton = findViewById(R.id.folderButton)
        closeOverlayButton = findViewById(R.id.closeOverlayButton)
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

        closeOverlayButton.setOnClickListener {
            CaptureService.close(this)
            finish()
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

    // 每半秒刷新一次状态
    private val refresh = object : Runnable {
        override fun run() {
            val on = CaptureService.running
            intervalBar.isEnabled = !on
            resolutionSpinner.isEnabled = !on
            folderButton.isEnabled = !on
            statusLabel.text = buildString {
                if (on) append("拍照中 · 已拍 ${CaptureService.shotCount} 张（停止后才能改设定）")
                else if (CaptureService.shotCount > 0) append("上次共拍 ${CaptureService.shotCount} 张")
                CaptureService.lastError?.let { append("\n").append(it) }
            }
            ui.postDelayed(this, 500)
        }
    }

    override fun onResume() { super.onResume(); ui.post(refresh) }
    override fun onPause() { ui.removeCallbacks(refresh); super.onPause() }
}
