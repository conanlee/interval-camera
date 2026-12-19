package com.conan.intervalcam

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.view.View
import android.widget.RemoteViews

/**
 * 桌面小工具：一個小工具只有一顆鏡頭（放上桌面時選），長得像 App 圖示——
 * 上面是那顆鏡頭的圓圈符號，下面是自己取的名稱。按了經過透明畫面開始拍，不顯示浮動視窗。
 */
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
            val prefs = Prefs(ctx)
            val lens = prefs.widgetLens(id)
            val name = prefs.widgetName(id)
            val rv = RemoteViews(ctx.packageName, R.layout.widget)
            rv.setImageViewResource(R.id.widgetIcon, lens.widgetIcon)
            rv.setTextViewText(R.id.widgetName, name)
            rv.setViewVisibility(R.id.widgetName, if (name.isEmpty()) View.GONE else View.VISIBLE)
            val pi = PendingIntent.getActivity(
                ctx, id, MainActivity.widgetIntent(ctx, lens),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            rv.setOnClickPendingIntent(R.id.widgetRoot, pi)
            mgr.updateAppWidget(id, rv)
        }
    }
}
