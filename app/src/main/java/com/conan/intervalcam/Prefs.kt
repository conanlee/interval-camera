package com.conan.intervalcam

import android.content.Context
import android.net.Uri

/** 設定都存在 SharedPreferences。 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** 拍照間隔（毫秒），只能是 INTERVALS 其中一個 */
    var intervalMs: Long
        get() = sp.getLong("intervalMs", 2000L).let { v -> if (v in INTERVALS) v else 2000L }
        set(v) = sp.edit().putLong("intervalMs", v).apply()

    /** "寬x高"，只能是 RESOLUTIONS 其中一個；預設最高 */
    var resolution: String
        get() = sp.getString("resolution4x3", null)?.takeIf { it in RESOLUTIONS } ?: RESOLUTIONS[0]
        set(v) = sp.edit().putString("resolution4x3", v).apply()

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

    /** 每個桌面小工具：一顆鏡頭 + 自己的名稱 */
    fun widgetName(id: Int): String = sp.getString("widget_$id", "") ?: ""
    fun widgetLens(id: Int): Lens =
        runCatching { Lens.valueOf(sp.getString("widgetLens_$id", "MAIN")!!) }.getOrDefault(Lens.MAIN)
    fun setWidget(id: Int, lens: Lens, name: String) =
        sp.edit().putString("widget_$id", name).putString("widgetLens_$id", lens.name).apply()
    fun removeWidget(id: Int) = sp.edit().remove("widget_$id").remove("widgetLens_$id").apply()

    companion object {
        /** 間隔選項：0.5、1、2、5、10 秒（一般拍照方式，0.5 秒是下限） */
        val INTERVALS = listOf(500L, 1000L, 2000L, 5000L, 10000L)

        /** 解析度選項：只留 4:3，六個；手機沒有的那檔用最接近的 */
        val RESOLUTIONS = listOf("4080x3072", "3264x2448", "2560x1920", "2048x1536", "1600x1200", "1280x960")

        /** 這個間隔建議的最高解析度（Pixel 8 Pro 估計，實際看手機） */
        fun suggestedMaxResolution(intervalMs: Long): String =
            if (intervalMs <= 500L) "1600x1200" else RESOLUTIONS[0]

        fun pixels(res: String): Int = res.split("x").let { it[0].toInt() * it[1].toInt() }

        /** 檔名不能有 / \ : * ? " < > | 之類的字元；空的就用 IMG */
        fun sanitizePrefix(s: String): String {
            val clean = s.trim().replace(Regex("""[\\/:*?"<>|\s]"""), "")
            return clean.ifEmpty { "IMG" }
        }
    }
}
