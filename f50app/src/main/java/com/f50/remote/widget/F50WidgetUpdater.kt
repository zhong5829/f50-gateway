package com.f50.remote.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.f50.remote.F50Application
import com.f50.remote.MainActivity
import com.f50.remote.NavRoutes
import com.f50.remote.R
import com.f50.remote.data.GatewayParsers
import com.f50.remote.data.StatusSnapshot
import com.f50.remote.data.TakeCodesResp
import com.f50.remote.data.displayLine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Widget 数据拉取与渲染（全部实例统一更新） */
object F50WidgetUpdater {

    /** 从任意线程触发一次异步刷新（WS 推送时由前台服务调用） */
    fun refresh(context: Context) {
        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { updateNow(appContext) }
        }
    }

    /** 同步刷新全部 Widget 实例（需在 IO 线程调用） */
    suspend fun updateNow(context: Context) {
        val container = (context as? F50Application)?.container ?: return
        val manager = AppWidgetManager.getInstance(context) ?: return
        val views = RemoteViews(context.packageName, R.layout.widget_f50_layout)

        val config = container.settings.current()
        if (!config.valid) {
            renderUnconfigured(views)
        } else {
            var snapshot: StatusSnapshot? = null
            var takecodes: TakeCodesResp? = null
            var failed = false
            container.api.status().fold(
                onSuccess = { snapshot = StatusSnapshot.from(it) },
                onFailure = { failed = true },
            )
            container.api.takecodes().fold(
                onSuccess = { takecodes = GatewayParsers.parseTakeCodes(it) },
                onFailure = { failed = true },
            )
            renderData(views, snapshot, takecodes, failed)
        }
        bindButtons(context, views)
        manager.updateAppWidget(ComponentName(context, F50WidgetProvider::class.java), views)
    }

    private fun renderUnconfigured(views: RemoteViews) {
        views.setTextViewText(R.id.widget_signal, "未配置网关")
        views.setTextViewText(R.id.widget_traffic, "")
        views.setTextViewText(R.id.widget_code_1, "点击进入 App 配置地址与令牌")
        views.setTextViewText(R.id.widget_code_2, "")
        views.setTextViewText(R.id.widget_code_3, "")
    }

    private fun renderData(
        views: RemoteViews,
        snapshot: StatusSnapshot?,
        takecodes: TakeCodesResp?,
        failed: Boolean,
    ) {
        val snap = snapshot
        views.setTextViewText(
            R.id.widget_signal,
            when {
                snap != null -> snap.signalText()
                failed -> "网关连接失败"
                else -> "信号：—"
            },
        )
        views.setTextViewText(
            R.id.widget_traffic,
            snap?.trafficText() ?: if (failed) "" else "流量：—",
        )
        val pending = takecodes?.pending.orEmpty()
        if (pending.isEmpty()) {
            views.setTextViewText(R.id.widget_code_1, "待取：暂无")
            views.setTextViewText(R.id.widget_code_2, "")
            views.setTextViewText(R.id.widget_code_3, "")
        } else {
            for (i in 0..2) {
                val viewId = when (i) {
                    0 -> R.id.widget_code_1
                    1 -> R.id.widget_code_2
                    else -> R.id.widget_code_3
                }
                val line = pending.getOrNull(i)?.let { "待取：${it.displayLine()}" } ?: ""
                views.setTextViewText(viewId, line)
            }
        }
    }

    private fun navPending(context: Context, route: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_NAV_ROUTE, route)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return PendingIntent.getActivity(
            context, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun bindButtons(context: Context, views: RemoteViews) {
        views.setOnClickPendingIntent(R.id.widget_root, navPending(context, NavRoutes.MONITOR, 1))
        views.setOnClickPendingIntent(R.id.widget_btn_call, navPending(context, NavRoutes.CALL, 2))
        views.setOnClickPendingIntent(R.id.widget_btn_takecode, navPending(context, NavRoutes.TAKECODE, 3))
    }
}
