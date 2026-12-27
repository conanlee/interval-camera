package com.conan.intervalcam

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/**
 * 「開啟 App」小工具：透明底、只有刻度圖案，按下去跟點 App 圖示一樣（叫出浮動視窗待命）。
 * 為什麼要有它：Pixel 桌面會幫 App 圖示補底色，小工具不會，所以想要透明的入口就用這個。
 */
class OpenWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        val pi = PendingIntent.getActivity(
            ctx, 9999,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        for (id in ids) {
            val rv = RemoteViews(ctx.packageName, R.layout.widget_open)
            rv.setOnClickPendingIntent(R.id.openRoot, pi)
            mgr.updateAppWidget(id, rv)
        }
    }
}
