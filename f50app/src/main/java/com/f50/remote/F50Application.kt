package com.f50.remote

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.f50.remote.data.GatewayApi
import com.f50.remote.data.GatewaySocket
import com.f50.remote.data.SettingsRepository

/** 通知渠道 ID 常量 */
object Channels {
    const val PERSISTENT = "persistent_connection" // 常驻连接（前台服务）
    const val SMS = "sms_messages" // 短信
    const val CALL = "call_events" // 来电
    const val REJECT = "call_rejected" // 拦截提醒
    const val TAKECODE = "takecode_updates" // 取件码
}

/** 手工依赖容器（体量小，不引入 Hilt/Koin） */
class AppContainer(context: android.content.Context) {
    val settings: SettingsRepository = SettingsRepository(context)
    val api: GatewayApi = GatewayApi(settings)
    val socket: GatewaySocket = GatewaySocket()
}

class F50Application : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        createNotificationChannels()
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(Channels.PERSISTENT, "常驻连接", NotificationManager.IMPORTANCE_LOW)
        )
        manager.createNotificationChannel(
            NotificationChannel(Channels.SMS, "短信", NotificationManager.IMPORTANCE_HIGH)
        )
        manager.createNotificationChannel(
            NotificationChannel(Channels.CALL, "来电", NotificationManager.IMPORTANCE_HIGH)
        )
        manager.createNotificationChannel(
            NotificationChannel(Channels.REJECT, "拦截提醒", NotificationManager.IMPORTANCE_DEFAULT)
        )
        manager.createNotificationChannel(
            NotificationChannel(Channels.TAKECODE, "取件码", NotificationManager.IMPORTANCE_HIGH)
        )
    }
}
