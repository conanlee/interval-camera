/*
 * TL（定時拍照）— https://github.com/conanlee/interval-camera
 *
 * 精神：手機鏡頭按固定間隔一直拍；切到別的 App、鎖屏也繼續拍。
 * App 只負責「拍 + 存進手機」，上傳交給使用者另外的自動上傳 App，所以不壓縮、不上傳。
 * 外觀要低調：名字 TL、透明底圖示（12 個刻度 + 中間小白點）、介面全部繁體中文、哪裡都不顯示拍了幾張。
 *
 * 原則：
 *  - App 已開著（待命或拍照中）時，點 App 圖示或「TL 開啟」小工具 → 整個 App 關掉；
 *    浮動視窗藏起來時只能用通知的「顯示」叫回（「顯示」放在「設定」左邊）。
 *  - 點 App 圖示 → 補齊權限（相機、通知、顯示在其他應用程式上層）→ 叫出浮動視窗 → 這個透明畫面馬上關掉。
 *  - 浮動視窗：四顆鏡頭鈕用圓圈符號（實心大／中／小 = 廣角／一般／長焦，空心 = 前鏡頭；
 *    按了就用那顆開始拍、變綠，再按一次停止）、預覽（小方塊）、隱藏（只收起視窗）。沒有關閉鈕。
 *    背景和圖示都很淡、按鈕緊密；可拖動，放開時靠近邊緣才吸附。設定鈕不放在浮動視窗，只在通知上。
 *  - 桌面小工具：一個小工具只有一顆鏡頭，放上桌面時選鏡頭、取名稱；外觀像 App 圖示（較小的半透明圓圈符號 + 名稱，圓外不加底色）。
 *    從小工具開始拍不顯示浮動視窗。
 *  - 另有「TL 開啟」小工具：透明底、只有 12 刻度，按了等於點 App 圖示（Pixel 會幫 App 圖示補底色，小工具不會）。
 *  - 開始拍照時浮動視窗自動隱藏（不管從哪裡開始；預覽開著時例外，不隱藏）；按通知的「顯示」叫回來。停止後繼續藏著，等按「顯示」。
 *  - App 開著（待命、拍照中、只剩通知都一樣）按音量鍵（大聲小聲都行）就整個 App 關掉；
 *    代價是 App 開著時音量鍵不能調音量。靠 MediaSession 遠端音量，要實測。
 *  - 背景拍照只能靠前台服務（foregroundServiceType=camera），且必須在 App 在前景時啟動，
 *    所以浮動視窗和小工具都經過這個透明畫面再啟動服務。通知常駐是系統規定。
 *  - 通知是自製的一行：狀態點（白待命、綠拍照中）+ 設定／顯示／停止／關閉。
 *    （新版 Pixel 通知左邊直接顯示 App 圖示，不能變色，所以狀態點放在這一行。）
 *  - 間隔下拉 0.5／1／2／5／10 秒；解析度只留六個 4:3，依間隔提示建議解析度。
 *  - 按「開始時間 + n×間隔」排程，不累積誤差；上一張沒存完就跳過這一拍。
 *  - 先拍到暫存檔，存好才搬到目的地，中途停止不會留空檔。
 *  - 檔名：開頭可自訂（預設 IMG）＋ _yyyyMMdd_HHmmssSSS.jpg，例：IMG_20261219_143005123.jpg。
 *  - 拍照中鎖住設定。
 * 完整需求與設計見 DESIGN.md。
 */
package com.conan.intervalcam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/** 透明的啟動畫面：補齊權限 → 叫出浮動視窗（或小工具指定的鏡頭直接開始拍）→ 自己關掉。 */
class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_WIDGET_LENS = "widget_lens"

        fun widgetIntent(ctx: android.content.Context, lens: Lens) =
            Intent(ctx, MainActivity::class.java)
                .putExtra(EXTRA_WIDGET_LENS, lens.name)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
    }

    private var askedOverlay = false
    private var waiting = false
    /** App 已經開著時點 App 圖示或「TL 開啟」→ 整個關掉（鏡頭小工具不算） */
    private var closeMode = false

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        closeMode = widgetLens == null && CaptureService.alive
    }

    private val widgetLens: Lens?
        get() = intent?.getStringExtra(EXTRA_WIDGET_LENS)?.let { runCatching { Lens.valueOf(it) }.getOrNull() }

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            waiting = false
            if (result[Manifest.permission.CAMERA] != true) {
                Toast.makeText(this, "TL 需要相機權限", Toast.LENGTH_LONG).show()
                finish()
            } else proceed()
        }

    override fun onResume() {
        super.onResume()
        proceed()
    }

    private fun proceed() {
        if (waiting || isFinishing) return
        if (closeMode) {
            CaptureService.close(this)
            finish(); return
        }
        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (Manifest.permission.CAMERA in missing) {
            waiting = true
            askPermissions.launch(missing.toTypedArray()); return
        }

        // 小工具：不需要浮動視窗，直接開始拍
        widgetLens?.let {
            CaptureService.startFromWidget(this, it)
            finish(); return
        }

        if (!Settings.canDrawOverlays(this)) {
            if (askedOverlay) {
                Toast.makeText(this, "沒有「顯示在其他應用程式上層」權限，無法顯示浮動視窗", Toast.LENGTH_LONG).show()
                finish(); return
            }
            askedOverlay = true
            Toast.makeText(this, "請允許 TL 顯示在其他應用程式上層", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }

        CaptureService.show(this)
        finish()
    }
}
