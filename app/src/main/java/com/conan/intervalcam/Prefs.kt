package com.conan.intervalcam

import android.content.Context
import android.net.Uri

/** 設定都存在 SharedPreferences。 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** 拍照間隔，1~10 秒 */
    var intervalSec: Int
        get() = sp.getInt("interval", 3).coerceIn(1, 10)
        set(v) = sp.edit().putInt("interval", v.coerceIn(1, 10)).apply()

    /** "寬x高"，空字串 = 最高解析度 */
    var resolution: String
        get() = sp.getString("resolution", "") ?: ""
        set(v) = sp.edit().putString("resolution", v).apply()

    /** 用系統資料夾選擇器選的資料夾；null = 預設 Pictures/IntervalCam */
    var folderUri: Uri?
        get() = sp.getString("folder", null)?.let(Uri::parse)
        set(v) = sp.edit().putString("folder", v?.toString()).apply()

    /** 檔名開頭（預設 IMG），後面固定接 _yyyyMMdd_HHmmssSSS */
    var prefix: String
        get() = sanitizePrefix(sp.getString("prefix", "IMG") ?: "IMG")
        set(v) = sp.edit().putString("prefix", v).apply()

    /** 上次用的鏡頭（預覽在沒拍照時顯示這顆） */
    var lastLens: Lens
        get() = runCatching { Lens.valueOf(sp.getString("lastLens", "MAIN")!!) }.getOrDefault(Lens.MAIN)
        set(v) = sp.edit().putString("lastLens", v.name).apply()

    /** 浮動視窗位置（拖動後記住） */
    val overlayX: Int get() = sp.getInt("ox", 0)
    val overlayY: Int get() = sp.getInt("oy", 300)
    fun saveOverlayPos(x: Int, y: Int) = sp.edit().putInt("ox", x).putInt("oy", y).apply()

    /** 每個桌面小工具自己的名稱 */
    fun widgetName(id: Int): String = sp.getString("widget_$id", "TL") ?: "TL"
    fun setWidgetName(id: Int, name: String) = sp.edit().putString("widget_$id", name).apply()
    fun removeWidget(id: Int) = sp.edit().remove("widget_$id").apply()

    companion object {
        /** 檔名不能有 / \ : * ? " < > | 之類的字元；空的就用 IMG */
        fun sanitizePrefix(s: String): String {
            val clean = s.trim().replace(Regex("""[\\/:*?"<>|\s]"""), "")
            return clean.ifEmpty { "IMG" }
        }
    }
}
