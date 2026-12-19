/* TL 設定畫面：間隔（下拉）、解析度（六個 4:3，依間隔提示）、存放資料夾、檔名開頭，以及「隱藏」「關閉」。總說明見 MainActivity.kt 頂端與 DESIGN.md。 */
package com.conan.intervalcam

import android.content.Intent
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
    private lateinit var intervalSpinner: Spinner
    private lateinit var resolutionSpinner: Spinner
    private lateinit var resolutionHint: TextView
    private lateinit var folderLabel: TextView
    private lateinit var folderButton: Button
    private lateinit var prefixEdit: EditText
    private lateinit var prefixExample: TextView
    private lateinit var statusLabel: TextView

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

        intervalSpinner = findViewById(R.id.intervalSpinner)
        resolutionSpinner = findViewById(R.id.resolutionSpinner)
        resolutionHint = findViewById(R.id.resolutionHint)
        folderLabel = findViewById(R.id.folderLabel)
        folderButton = findViewById(R.id.folderButton)
        prefixEdit = findViewById(R.id.prefixEdit)
        prefixExample = findViewById(R.id.prefixExample)
        statusLabel = findViewById(R.id.statusLabel)

        // 間隔：下拉 0.5 / 1 / 2 / 5 / 10 秒
        val intervalLabels = Prefs.INTERVALS.map { if (it < 1000) "0.5 秒" else "${it / 1000} 秒" }
        intervalSpinner.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, intervalLabels)
        intervalSpinner.setSelection(Prefs.INTERVALS.indexOf(prefs.intervalMs).coerceAtLeast(0))
        intervalSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                prefs.intervalMs = Prefs.INTERVALS[pos]
                showResolutionHint()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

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

    /** 解析度：固定六個 4:3 選項 */
    private fun setupResolutions() {
        val labels = Prefs.RESOLUTIONS.map {
            val (w, h) = it.split("x").map(String::toInt)
            "%d × %d（%.1f MP）".format(w, h, w * h / 1_000_000.0)
        }
        resolutionSpinner.adapter =
            ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        resolutionSpinner.setSelection(Prefs.RESOLUTIONS.indexOf(prefs.resolution).coerceAtLeast(0))
        resolutionSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                prefs.resolution = Prefs.RESOLUTIONS[pos]
                showResolutionHint()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        showResolutionHint()
    }

    /** 間隔和解析度連動：依間隔建議解析度，太高就提醒可能漏拍 */
    private fun showResolutionHint() {
        val max = Prefs.suggestedMaxResolution(prefs.intervalMs)
        val maxLabel = max.replace("x", " × ")
        val tooHigh = Prefs.pixels(prefs.resolution) > Prefs.pixels(max)
        resolutionHint.text = when {
            tooHigh -> "⚠ 這個間隔建議用 $maxLabel 以下，目前的解析度可能來不及存，會漏拍"
            max == Prefs.RESOLUTIONS[0] -> "這個間隔每個解析度都可以"
            else -> "這個間隔建議用 $maxLabel 以下"
        }
        resolutionHint.setTextColor(if (tooHigh) 0xFFE57373.toInt() else 0xFF9E9E9E.toInt())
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
            intervalSpinner.isEnabled = !on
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
