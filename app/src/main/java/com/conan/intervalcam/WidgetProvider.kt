package com.conan.intervalcam

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.widget.RemoteViews

/** 桌面小工具：自訂名稱 + 四顆鏡頭鈕。按了經過透明畫面啟動拍照，不顯示浮動視窗。 */
class WidgetProvider : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        for (id in ids) update(ctx, mgr, id)
    }

    override fun onDeleted(ctx: Context, ids: IntArray) {
        val prefs = Prefs(ctx)
        for (id in ids) prefs.removeWidget(id)
    }

    companion object {
        fun update(ctx: Context, mgr: AppWidgetManager, id: Int) {
            val rv = RemoteViews(ctx.packageName, R.layout.widget)
            rv.setTextViewText(R.id.widgetName, Prefs(ctx).widgetName(id))
            val buttons = mapOf(
                Lens.WIDE to R.id.wLensWide, Lens.MAIN to R.id.wLensMain,
                Lens.TELE to R.id.wLensTele, Lens.FRONT to R.id.wLensFront
            )
            for ((lens, viewId) in buttons) {
                val pi = PendingIntent.getActivity(
                    ctx, id * 10 + lens.ordinal, MainActivity.widgetIntent(ctx, lens),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                rv.setOnClickPendingIntent(viewId, pi)
            }
            mgr.updateAppWidget(id, rv)
        }
    }
}
