/* TL 設定畫面：間隔、解析度、存放資料夾、檔名開頭，以及「隱藏」「關閉」。總說明見 MainActivity.kt 頂端與 DESIGN.md。 */
package com.conan.intervalcam

import android.content.Intent
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.documentfile.provider.DocumentFile

class SettingsActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var intervalLabel: TextView
    private lateinit var intervalBar: SeekBar
    private lateinit var resolutionSpinner: Spinner
    private lateinit var folderLabel: TextView
    private lateinit var folderButton: Button
    private lateinit var prefixEdit: EditText
    private lateinit var prefixExample: TextView
    private lateinit var statusLabel: TextView

    /** 第一項 "" = 最高解析度，其餘是 "寬x高" */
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

        // 內容讓開狀態列、導覽列、瀏海，避免最上面的選項被蓋住
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        intervalLabel = findViewById(R.id.intervalLabel)
        intervalBar = findViewById(R.id.intervalBar)
        resolutionSpinner = findViewById(R.id.resolutionSpinner)
        folderLabel = findViewById(R.id.folderLabel)
        folderButton = findViewById(R.id.folderButton)
        prefixEdit = findViewById(R.id.prefixEdit)
        prefixExample = findViewById(R.id.prefixExample)
        statusLabel = findViewById(R.id.statusLabel)

        // 間隔 1~10 秒（SeekBar 0~9）
        intervalBar.progress = prefs.intervalSec - 1
        intervalLabel.text = "間隔：${prefs.intervalSec} 秒"
        intervalBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                prefs.intervalSec = p + 1
                intervalLabel.text = "間隔：${p + 1} 秒"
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
            Toast.makeText(this, "已改回預設資料夾", Toast.LENGTH_SHORT).show()
            true
        }

        // 檔名開頭，後面的時間固定
        prefixEdit.setText(prefs.prefix)
        showPrefixExample()
        prefixEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                prefs.prefix = s?.toString() ?: ""
                showPrefixExample()
            }
        })

        findViewById<Button>(R.id.hideButton).setOnClickListener { finish() }
        findViewById<Button>(R.id.closeButton).setOnClickListener {
            CaptureService.close(this)
            finish()
        }
    }

    private fun showPrefixExample() {
        prefixExample.text = "例：${prefs.prefix}_20261219_143005123.jpg"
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
        val uri = prefs.folderUri
        folderLabel.text = if (uri == null) "預設：Pictures/IntervalCam（長按「選擇資料夾」可改回預設）"
        else DocumentFile.fromTreeUri(this, uri)?.name ?: uri.toString()
    }

    // 每半秒更新：拍照中鎖住設定
    private val refresh = object : Runnable {
        override fun run() {
            val on = CaptureService.running
            intervalBar.isEnabled = !on
            resolutionSpinner.isEnabled = !on
            folderButton.isEnabled = !on
            prefixEdit.isEnabled = !on
            statusLabel.text = buildString {
                if (on) append("拍照中，停止後才能改設定")
                CaptureService.lastError?.let { if (isNotEmpty()) append("\n"); append(it) }
            }
            ui.postDelayed(this, 500)
        }
    }

    override fun onResume() { super.onResume(); ui.post(refresh) }
    override fun onPause() { ui.removeCallbacks(refresh); super.onPause() }
}
