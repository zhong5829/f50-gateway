package com.f50.remote.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * 网关 WebSocket 长连接（/ws?token=<token>）。
 * 断线后指数退避重连：1s 起步、翻倍、60s 封顶；会话成功建立过则重置退避。
 * 事件通过 [events]（SharedFlow）广播给前台服务与界面。
 */
class GatewaySocket {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val client = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .build()

    private val _events = MutableSharedFlow<WsEvent>(extraBufferCapacity = 32)
    val events: SharedFlow<WsEvent> = _events.asSharedFlow()

    private var webSocket: WebSocket? = null

    @Volatile
    private var running = false

    @Volatile
    private var currentKey: String? = null

    @Volatile
    private var generation = 0

    /** 按配置启动/重载连接（配置未变化时忽略；地址或令牌变更时自动重连） */
    fun ensureStarted(config: GatewayConfig) {
        val key = config.httpUrl + "|" + config.token
        if (running && key == currentKey) return
        stop()
        generation += 1
        currentKey = key
        running = true
        val gen = generation
        scope.launch { reconnectLoop(config, gen) }
    }

    fun stop() {
        running = false
        currentKey = null
        try {
            webSocket?.close(1000, "客户端停止")
        } catch (_: Exception) {
        }
        webSocket = null
    }

    private suspend fun reconnectLoop(config: GatewayConfig, gen: Int) {
        var backoffMs = 1000L
        while (running && gen == generation && coroutineContext.isActive) {
            val wasConnected = runSession(config)
            if (!running || gen != generation) break
            if (wasConnected) backoffMs = 1000L // 建立过连接则重置退避
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
        }
    }

    /** 建立一次会话并挂起直到连接关闭；返回是否成功建立过连接 */
    private suspend fun runSession(config: GatewayConfig): Boolean =
        suspendCancellableCoroutine { continuation ->
            val request = Request.Builder().url(config.wsUrl).build()
            var opened = false
            val ws = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened = true
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val event = GatewayParsers.parseWsEvent(text) ?: return
                    _events.tryEmit(event)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (continuation.isActive) continuation.resume(false, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (continuation.isActive) continuation.resume(opened, null)
                }
            })
            webSocket = ws
            continuation.invokeOnCancellation { runCatching { ws.close(1000, null) } }
        }
}
