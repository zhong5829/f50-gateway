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

    // ===== 监控 / 设备控制 =====

    /** POST /api/netmode：mode ∈ auto|sa_only|nsa|lte_only */
    suspend fun netmode(mode: String): Result<JsonObject> =
        request("/api/netmode", "POST", obj("mode" to mode))

    /** POST /api/lock：锁小区（rat ∈ nr|lte） */
    suspend fun lockCell(pci: Int, earfcn: Int, rat: String): Result<JsonObject> =
        request(
            "/api/lock", "POST",
            buildJsonObject {
                put("pci", pci)
                put("earfcn", earfcn)
                put("rat", rat)
            }.toString(),
        )

    /** POST /api/lock/bands：锁频段（逗号分隔，如 "1,78"；传空串表示该制式不锁） */
    suspend fun lockBands(nr: String, lte: String): Result<JsonObject> =
        request(
            "/api/lock/bands", "POST",
            buildJsonObject {
                put("nr", nr)
                put("lte", lte)
            }.toString(),
        )

    /** POST /api/lock/reset：全部锁恢复自动 */
    suspend fun lockReset(): Result<JsonObject> = request("/api/lock/reset", "POST")

    /** GET /api/hotspot：热点配置（不含密码）+ 运行时状态 */
    suspend fun hotspot(): Result<JsonObject> = request("/api/hotspot")

    /** POST /api/hotspot：{"enabled":bool} 开关热点 */
    suspend fun hotspotSet(enabled: Boolean): Result<JsonObject> =
        request("/api/hotspot", "POST", buildJsonObject { put("enabled", enabled) }.toString())

    /** POST /api/hotspot/config：改 SSID/密码/频段/信道（uci wireless + reload） */
    suspend fun hotspotConfig(
        ssid: String?,
        password: String?,
        band: String?,
        channel: String?,
    ): Result<JsonObject> =
        request(
            "/api/hotspot/config", "POST",
            buildJsonObject {
                if (!ssid.isNullOrBlank()) put("ssid", ssid.trim())
                if (!password.isNullOrBlank()) put("password", password)
                if (!band.isNullOrBlank()) put("band", band)
                if (!channel.isNullOrBlank()) put("channel", channel.trim())
            }.toString(),
        )

    /** POST /api/control：op ∈ led_on|led_off|wifi_restart|modem_reset|reboot|net_restart */
    suspend fun control(op: String): Result<JsonObject> =
        request("/api/control", "POST", obj("op" to op))

    /** GET /api/traffic_bill：流量账单 */
    suspend fun trafficBill(): Result<JsonObject> = request("/api/traffic_bill")

    private companion object {
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    }
}
