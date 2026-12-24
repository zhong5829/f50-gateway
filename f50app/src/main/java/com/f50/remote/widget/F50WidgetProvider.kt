package com.f50.remote.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 2x2 桌面小部件：信号 + 流量 + 最近 3 条待取取件码 + 两个快捷按钮（拨号盘 / 取件码）。
 * 刷新方式：WS 推送（前台服务触发）+ AlarmManager 30 分钟兜底 + 系统例行更新。
 */
class F50WidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        val result = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching { F50WidgetUpdater.updateNow(appContext) }
            } finally {
                result.finish()
            }
        }
    }
}
