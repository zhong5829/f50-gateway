package com.f50.remote.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * f50-gateway REST 客户端（http://<设备IP>:9470，Authorization: Bearer <token>）。
 * 所有方法返回 Result，网络/解析异常统一收敛为失败，不抛出。
 */
class GatewayApi(private val settings: SettingsRepository) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    /** 通用请求：2xx 返回 JsonObject，否则失败并附错误信息 */
    private suspend fun request(path: String, method: String = "GET", jsonBody: String? = null): Result<JsonObject> =
        withContext(Dispatchers.IO) {
            runCatching {
                val config = settings.current()
                if (!config.valid) error("尚未配置网关地址或访问令牌")
                val builder = Request.Builder().url(config.httpUrl + path)
                when (method) {
                    "GET" -> builder.get()
                    "DELETE" ->
                        if (jsonBody != null) builder.delete(jsonBody.toRequestBody(JSON_MEDIA))
                        else builder.delete()
                    else -> builder.method(method, (jsonBody ?: "{}").toRequestBody(JSON_MEDIA))
                }
                val call = builder.header("Authorization", "Bearer ${config.token}").build()
                client.newCall(call).execute().use { response ->
                    val text = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        error("HTTP ${response.code}${if (text.isNotBlank()) "：${text.take(200)}" else ""}")
                    }
                    val obj = GatewayParsers.json.parseToJsonElement(text) as? JsonObject
                        ?: error("响应不是 JSON 对象：${text.take(120)}")
                    // 网关约定：2xx 也可能带 ok:false（如 AT 失败），统一转为失败
                    if (obj.boolOf("ok") == false) {
                        val detail = obj.strOf("detail")
                        error(
                            "网关返回错误：${obj.strOf("error") ?: "unknown"}" +
                                if (detail.isNullOrBlank()) "" else "（$detail）"
                        )
                    }
                    obj
                }
            }
        }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun obj(vararg pairs: Pair<String, String>): String =
        buildJsonObject { pairs.forEach { (key, value) -> put(key, value) } }.toString()

    // ===== 健康与状态 =====
    suspend fun health(): Result<JsonObject> = request("/api/health")

    suspend fun status(): Result<JsonObject> = request("/api/status")

    // ===== 短信 =====
    suspend fun smsList(offset: Int, limit: Int): Result<JsonObject> =
        request("/api/sms?offset=$offset&limit=$limit")

    suspend fun smsSend(number: String, body: String): Result<JsonObject> =
        request("/api/sms", "POST", obj("number" to number, "body" to body))

    suspend fun smsTask(taskId: String): Result<JsonObject> =
        request("/api/sms/tasks/${enc(taskId)}")

    suspend fun smsDelete(id: String): Result<JsonObject> =
        request("/api/sms/${enc(id)}", "DELETE")

    // ===== 通话 =====
    suspend fun callState(): Result<JsonObject> = request("/api/call/state")

    suspend fun dial(number: String): Result<JsonObject> =
        request("/api/call/dial", "POST", obj("number" to number))

    suspend fun answer(): Result<JsonObject> = request("/api/call/answer", "POST")

    suspend fun hangup(): Result<JsonObject> = request("/api/call/hangup", "POST")

    suspend fun dtmf(key: String): Result<JsonObject> =
        request("/api/call/dtmf", "POST", obj("key" to key))

    suspend fun callLog(): Result<JsonObject> = request("/api/call/log")

    // ===== 黑名单 =====
    suspend fun blacklist(): Result<JsonObject> = request("/api/blacklist")

    suspend fun blacklistAdd(number: String, note: String, level: String): Result<JsonObject> =
        request(
            "/api/blacklist", "POST",
            buildJsonObject {
                put("number", number)
                put("note", note)
                put("level", level)
            }.toString(),
        )

    /** DELETE /api/blacklist：契约未定义参数位置，同时携带 query 与 body 以兼容两种网关实现 */
    suspend fun blacklistDelete(number: String): Result<JsonObject> =
        request("/api/blacklist?number=${enc(number)}", "DELETE", obj("number" to number))

    // ===== 取件码 =====
    suspend fun takecodes(): Result<JsonObject> = request("/api/takecodes")

    suspend fun takecodeTaken(id: String): Result<JsonObject> =
        request("/api/takecodes/${enc(id)}/taken", "POST")

    /** ids 使用服务端返回的原始类型（数字/字符串）回传 */
    suspend fun takecodeMark(ids: List<JsonPrimitive>): Result<JsonObject> =
        request("/api/takecodes/mark", "POST", buildJsonObject { put("ids", JsonArray(ids)) }.toString())

    // ===== 蓝牙（unisoc-bluetooth 网关） =====
    suspend fun btStatus(): Result<JsonObject> = request("/api/bt/status")

    suspend fun btDevices(): Result<JsonObject> = request("/api/bt/devices")

    suspend fun btScan(): Result<JsonObject> = request("/api/bt/scan", "POST")

    suspend fun btPair(address: String): Result<JsonObject> =
        request("/api/bt/pair", "POST", obj("address" to address))

    suspend fun btConnect(address: String): Result<JsonObject> =
        request("/api/bt/connect", "POST", obj("address" to address))

    suspend fun btDisconnect(address: String): Result<JsonObject> =
        request("/api/bt/disconnect", "POST", obj("address" to address))

    suspend fun btForget(address: String): Result<JsonObject> =
        request("/api/bt/forget", "POST", obj("address" to address))

    private companion object {
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
