package com.conan.intervalcam

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import androidx.appcompat.app.AppCompatActivity

/** 把小工具放上桌面（或長按重新設定）時：選一顆鏡頭、取名稱。 */
class WidgetConfigActivity : AppCompatActivity() {

    private val radioIds = mapOf(
        Lens.WIDE to R.id.rWide, Lens.MAIN to R.id.rMain,
        Lens.TELE to R.id.rTele, Lens.FRONT to R.id.rFront
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID
        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        setResult(RESULT_CANCELED, result)
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) { finish(); return }

        setContentView(R.layout.activity_widget_config)
        setTitle("TL 小工具")
        val prefs = Prefs(this)
        val group = findViewById<RadioGroup>(R.id.lensGroup)
        group.check(radioIds.getValue(prefs.widgetLens(id)))
        val edit = findViewById<EditText>(R.id.nameEdit)
        edit.setText(prefs.widgetName(id))
        edit.setSelection(edit.text.length)

        findViewById<Button>(R.id.okButton).setOnClickListener {
            val lens = radioIds.entries.firstOrNull { it.value == group.checkedRadioButtonId }?.key ?: Lens.MAIN
            prefs.setWidget(id, lens, edit.text.toString().trim())
            WidgetProvider.update(this, AppWidgetManager.getInstance(this), id)
            setResult(RESULT_OK, result)
            finish()
        }
    }
}
