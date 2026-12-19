/*
 * TL（定时拍照）— https://github.com/conanlee/interval-camera
 *
 * 精神：手机后镜头按固定间隔一直拍；切到别的 App、锁屏也继续拍。
 * App 只负责「拍 + 存进手机」，上传交给用户另外的自动上传 App，所以不做压缩、不做上传。
 * 外观要低调：名字 TL、深灰底小白点图示；操作全在可拖动的浮动视窗上。
 *
 * 原则：
 *  - 点 App 图示 → 要权限（相机、通知、显示在其他应用上层）→ 叫出浮动视窗 → 这个透明画面马上关掉。
 *  - 浮动视窗三个图示按钮：开始/停止、预览（旁边展开小画面，再按收起）、设定（间隔、解析度、文件夹）。
 *  - 背景拍照只能靠前台服务（foregroundServiceType=camera）；服务必须在 App 在前景时启动，
 *    所以从这个画面启动，之后浮动视窗开着的期间服务一直在，通知栏常驻通知是系统规定，拿不掉。
 *  - 间隔 1~10 秒；按「开始时间 + n×间隔」排程，不累积误差；上一张没存完就跳过这一拍。
 *  - 文件名 IMG_yyyyMMdd_HHmmssSSS.jpg（例：IMG_20261219_143005123.jpg）。
 *  - 拍照中锁住设定。
 * 完整需求与设计见 DESIGN.md。
 */
package com.conan.intervalcam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/** 透明的启动画面：补齐权限 → 叫出浮动视窗 → 自己关掉。 */
class MainActivity : AppCompatActivity() {

    private var askedOverlay = false
    private var waiting = false

    private val askPermissions =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            waiting = false
            if (result[Manifest.permission.CAMERA] != true) {
                Toast.makeText(this, "TL 需要相机权限", Toast.LENGTH_LONG).show()
                finish()
            } else proceed()
        }

    override fun onResume() {
        super.onResume()
        proceed()
    }

    private fun proceed() {
        if (waiting || isFinishing) return
        val needed = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (Manifest.permission.CAMERA in missing) {
            waiting = true
            askPermissions.launch(missing.toTypedArray()); return
        }

        if (!Settings.canDrawOverlays(this)) {
            if (askedOverlay) {
                Toast.makeText(this, "没有「显示在其他应用上层」权限，无法显示浮动视窗", Toast.LENGTH_LONG).show()
                finish(); return
            }
            askedOverlay = true
            Toast.makeText(this, "请允许 TL 显示在其他应用上层", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
            return
        }

        CaptureService.show(this)
        finish()
    }
}
