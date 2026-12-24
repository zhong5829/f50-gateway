package com.f50.remote.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.f50.remote.Channels
import com.f50.remote.F50Application
import com.f50.remote.MainActivity
import com.f50.remote.R
import com.f50.remote.data.GatewayConfig
import com.f50.remote.data.WsEvent
import com.f50.remote.data.displayLine
import com.f50.remote.widget.F50WidgetAlarmReceiver
import com.f50.remote.widget.F50WidgetUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 常驻前台服务：维持与网关的 WebSocket 长连接，并把事件转为系统通知 / Widget 刷新。
 * 事件处理：
 * - sms_new       → “短信”高优先级通知（BigTextStyle），带验证码时可一键复制
 * - call_incoming → “来电”高优先级通知，fullScreenIntent + 接听/挂断动作
 * - call_rejected → “拦截提醒”中优先级通知
 * - takecode_update → “取件码”通知 + Widget 刷新
 */
class F50ForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val container get() = (application as F50Application).container
    private val notifier by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID_PERSISTENT, buildPersistentNotification(null))

        // 配置变化 → 重连 WS；同时刷新常驻通知文案
        scope.launch {
            container.settings.configFlow.collect { config ->
                if (config.valid) container.socket.ensureStarted(config) else container.socket.stop()
                notifier.notify(NOTIF_ID_PERSISTENT, buildPersistentNotification(config))
            }
        }

        // WS 事件 → 通知 / Widget 刷新
        scope.launch {
            container.socket.events.collect { event -> handleEvent(event) }
        }

        // Widget 30 分钟兜底刷新
        F50WidgetAlarmReceiver.schedule(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        container.socket.stop()
        scope.cancel()
        super.onDestroy()
    }

    private fun handleEvent(event: WsEvent) {
        when (event.type) {
            "sms_new" -> {
                notifySms(event)
                F50WidgetUpdater.refresh(this)
            }
            "call_incoming" -> notifyIncoming(event)
            "call_state" -> Unit // 通话界面自行轮询 /api/call/state
            "call_rejected" -> notifyRejected(event)
            "takecode_update" -> {
                notifyTakecode(event)
                F50WidgetUpdater.refresh(this)
            }
        }
    }

    private fun buildPersistentNotification(config: GatewayConfig?): Notification {
        val text = when {
            config == null -> "正在启动…"
            !config.valid -> "未配置网关地址，点击进入设置"
            else -> "保持与网关的连接（${config.httpUrl.removePrefix("http://")}）"
        }
        return NotificationCompat.Builder(this, Channels.PERSISTENT)
            .setSmallIcon(R.drawable.ic_notif_link)
            .setContentTitle("F50 设备网关")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(mainIntent(NavRoute.MONITOR, 10))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun notifySms(event: WsEvent) {
        val sms = event.sms
        val body = sms?.body?.takeIf { it.isNotBlank() } ?: "收到新短信"
        val title = sms?.from?.takeIf { it.isNotBlank() } ?: "新短信"
        val notifId = NOTIF_ID_SMS_BASE + (sms?.id?.hashCode()?.mod(10000) ?: body.hashCode().mod(10000))
        val builder = NotificationCompat.Builder(this, Channels.SMS)
            .setSmallIcon(R.drawable.ic_notif_sms)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(mainIntent(NavRoute.SMS, 11))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        val code = event.bestCode
        if (!code.isNullOrBlank()) {
            builder.addAction(
                0, "复制验证码 $code",
                actionIntent(F50ActionReceiver.ACTION_COPY_CODE, 20) {
                    putExtra(F50ActionReceiver.EXTRA_CODE, code)
                },
            )
        }
        notifier.notify(notifId, builder.build())
    }

    private fun notifyIncoming(event: WsEvent) {
        val number = event.number?.takeIf { it.isNotBlank() } ?: "未知号码"
        val builder = NotificationCompat.Builder(this, Channels.CALL)
            .setSmallIcon(R.drawable.ic_notif_call)
            .setContentTitle("来电")
            .setContentText(number)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(mainIntent(NavRoute.CALL, 12))
            .setAutoCancel(true)
            .setFullScreenIntent(mainIntent(NavRoute.CALL, 12), true)
        builder.addAction(0, "接听", actionIntent(F50ActionReceiver.ACTION_CALL_ANSWER, 21) {})
        builder.addAction(0, "挂断", actionIntent(F50ActionReceiver.ACTION_CALL_HANGUP, 22) {})
        notifier.notify(NOTIF_ID_CALL, builder.build())
    }

    private fun notifyRejected(event: WsEvent) {
        val number = event.number?.takeIf { it.isNotBlank() } ?: "未知号码"
        val builder = NotificationCompat.Builder(this, Channels.REJECT)
            .setSmallIcon(R.drawable.ic_notif_block)
            .setContentTitle("来电已拦截")
            .setContentText(number)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
        notifier.notify(NOTIF_ID_REJECT, builder.build())
    }

    private fun notifyTakecode(event: WsEvent) {
        val detail = event.takecode?.displayLine()
        val text = if (detail.isNullOrBlank()) "有取件码更新，点击查看" else "新取件码：$detail"
        val builder = NotificationCompat.Builder(this, Channels.TAKECODE)
            .setSmallIcon(R.drawable.ic_notif_code)
            .setContentTitle("取件码更新")
            .setContentText(text)
            .setContentIntent(mainIntent(NavRoute.TAKECODE, 13))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        notifier.notify(NOTIF_ID_TAKECODE, builder.build())
    }

    /** 跳转到 App 指定页面 */
    private fun mainIntent(route: String, requestCode: Int): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .putExtra(MainActivity.EXTRA_NAV_ROUTE, route)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** 通知按钮的广播 PendingIntent */
    private fun actionIntent(action: String, requestCode: Int, configure: Intent.() -> Unit): PendingIntent {
        val intent = Intent(this, F50ActionReceiver::class.java).setAction(action).apply(configure)
        return PendingIntent.getBroadcast(
            this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private object NavRoute {
        const val MONITOR = "monitor"
        const val SMS = "sms"
        const val TAKECODE = "takecode"
        const val CALL = "call"
    }

    private companion object {
        const val NOTIF_ID_PERSISTENT = 1
        const val NOTIF_ID_CALL = 1001
        const val NOTIF_ID_REJECT = 1002
        const val NOTIF_ID_TAKECODE = 1003
        const val NOTIF_ID_SMS_BASE = 20000
    }
}
