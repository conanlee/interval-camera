package com.conan.intervalcam

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import androidx.appcompat.app.AppCompatActivity

/** 把小工具放上桌面（或長按重新設定）時，讓使用者自己取名稱。 */
class WidgetConfigActivity : AppCompatActivity() {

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
        val edit = findViewById<EditText>(R.id.nameEdit)
        edit.setText(prefs.widgetName(id))
        edit.setSelection(edit.text.length)

        findViewById<Button>(R.id.okButton).setOnClickListener {
            prefs.setWidgetName(id, edit.text.toString().trim())
            WidgetProvider.update(this, AppWidgetManager.getInstance(this), id)
            setResult(RESULT_OK, result)
            finish()
        }
    }
}
