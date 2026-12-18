package com.conan.intervalcam

import android.content.Context
import android.net.Uri

/** 设置都存在 SharedPreferences：间隔秒数、解析度、存放文件夹。 */
class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** 拍照间隔，1~10 秒 */
    var intervalSec: Int
        get() = sp.getInt("interval", 3).coerceIn(1, 10)
        set(v) = sp.edit().putInt("interval", v.coerceIn(1, 10)).apply()

    /** "宽x高"，空字符串 = 最高解析度 */
    var resolution: String
        get() = sp.getString("resolution", "") ?: ""
        set(v) = sp.edit().putString("resolution", v).apply()

    /** 用户用系统文件夹选择器选的文件夹；null = 默认 Pictures/IntervalCam */
    var folderUri: Uri?
        get() = sp.getString("folder", null)?.let(Uri::parse)
        set(v) = sp.edit().putString("folder", v?.toString()).apply()
}
