package com.f50.remote.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/** 开机自启：拉起常驻前台服务，恢复 WS 连接与通知 */
class F50BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            ContextCompat.startForegroundService(
                context, Intent(context, F50ForegroundService::class.java)
            )
        }
    }
}
