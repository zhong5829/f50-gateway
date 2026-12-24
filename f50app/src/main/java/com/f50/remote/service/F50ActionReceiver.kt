package com.f50.remote.service

import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import com.f50.remote.F50Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** 通知按钮动作：复制验证码 / 接听 / 挂断 */
class F50ActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_COPY_CODE -> {
                val code = intent.getStringExtra(EXTRA_CODE).orEmpty()
                if (code.isBlank()) return
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("验证码", code))
                Toast.makeText(context, "已复制验证码：$code", Toast.LENGTH_SHORT).show()
            }
            ACTION_CALL_ANSWER, ACTION_CALL_HANGUP -> {
                val answer = intent.action == ACTION_CALL_ANSWER
                val result = goAsync()
                val appContext = context.applicationContext
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val container = (appContext as F50Application).container
                        val response = if (answer) container.api.answer() else container.api.hangup()
                        response.fold(
                            onSuccess = {
                                Toast.makeText(
                                    appContext,
                                    if (answer) "已请求接听" else "已请求挂断",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            },
                            onFailure = { e ->
                                Toast.makeText(appContext, "操作失败：${e.message}", Toast.LENGTH_SHORT).show()
                            },
                        )
                    } finally {
                        result.finish()
                    }
                }
            }
        }
    }

    companion object {
        const val ACTION_COPY_CODE = "com.f50.remote.action.COPY_CODE"
        const val ACTION_CALL_ANSWER = "com.f50.remote.action.CALL_ANSWER"
        const val ACTION_CALL_HANGUP = "com.f50.remote.action.CALL_HANGUP"
        const val EXTRA_CODE = "extra_code"
    }
}
