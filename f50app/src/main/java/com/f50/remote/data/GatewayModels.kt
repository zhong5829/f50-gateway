package com.f50.remote.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/*
 * 模型与解析说明：
 * - 主要接口字段已与 f50-gateway 实际实现（gateway.py）核对；
 * - /api/bt 系列等依赖 unisoc-bluetooth 返回的接口保留
 *   "多候选键 + 有限深度兼容解析"，全部值均可空，未知字段忽略，
 *   界面同时展示原始 JSON 片段便于排查。
 */

// ====================== 数据模型 ======================

/** 短信条目：{id,from,to,time,body,read} */
data class SmsItem(
    val id: String,
    val from: String?,
    val to: String?,
    val time: String?,
    val body: String?,
    val read: Boolean,
) {
    /** 从正文粗提取 4~8 位数字验证码（仅作展示参考） */
    val code: String? by lazy {
        body?.let { Regex("(?<!\\d)\\d{4,8}(?!\\d)").find(it)?.value }
    }
}

data class SmsPage(val items: List<SmsItem>, val hasMore: Boolean)

/** 发送短信响应 {task_id} */
data class SendSmsResp(val taskId: String?)

/** 健康检查响应 GET /api/health（字段兼容解析） */
data class HealthInfo(val status: String?)

/** 发送任务状态 {state:"running|done|failed", result} */
data class TaskInfo(val state: String, val resultText: String?) {
    val failed: Boolean get() = state == "failed"
    val done: Boolean get() = state == "done"
}

/** 通话状态（/api/call/state 与 WS call_state 事件） */
data class CallStateInfo(val state: String?, val number: String?)

/** 通话记录条目（/api/call/log，字段兼容解析） */
data class CallLogItem(
    val id: String,
    val number: String,
    val time: String?,
    val kind: String?,
)

/** 黑名单条目 {number,note,level}，number 支持 * 后缀前缀通配 */
data class BlacklistItem(
    val number: String,
    val note: String?,
    val level: String?,
)

/** 取件码条目 {id,code,station,address,time,raw_sms_id} */
data class TakeCodeItem(
    val id: String,
    val idPrimitive: JsonPrimitive?, // 保留服务端原始类型，mark 回传时不改变数字/字符串
    val code: String,
    val station: String?,
    val address: String?,
    val time: String?,
    val rawSmsId: String?,
)

data class TakeCodesResp(val pending: List<TakeCodeItem>, val taken: List<TakeCodeItem>)

/** 蓝牙设备（/api/bt/devices，字段兼容解析） */
data class BtDevice(
    val address: String,
    val name: String?,
    val paired: Boolean?,
    val connected: Boolean?,
)

/** 蓝牙状态（/api/bt/status，字段兼容解析） */
data class BtStatusInfo(
    val enabled: Boolean?,
    val connected: String?,
    val raw: String?,
)

/** /api/status 兼容解析快照（网关实际结构：signal/power/traffic 三个嵌套对象） */
data class StatusSnapshot(
    val rsrp: String?,
    val sinr: String?,
    val band: String?,
    val pci: String?,
    val rx: String?, // 已格式化（速率带 /s 后缀）
    val tx: String?, // 已格式化
    val temperature: String?,
    val battery: String?,
) {
    fun signalText(): String {
        val parts = buildList {
            rsrp?.let { add("RSRP ${fmtNumWithUnit(it, "dBm")}") }
            sinr?.let { add("SINR ${fmtNumWithUnit(it, "dB")}") }
            band?.let { add("频段 $it") }
        }
        return if (parts.isEmpty()) "信号：—" else parts.joinToString(" · ", prefix = "信号：")
    }

    fun trafficText(): String = "流量：↓ ${rx ?: "—"} / ↑ ${tx ?: "—"}"

    companion object {
        // 速率键优先（网关 mu300rates 返回 rx_rate/tx_rate，单位 bytes/s），其次累计字节数
        private val RX_RATE_KEYS = arrayOf("rx_rate", "rxSpeed", "download_rate")
        private val TX_RATE_KEYS = arrayOf("tx_rate", "txSpeed", "upload_rate")
        private val RX_KEYS = arrayOf("rx_bytes", "rx", "rxBytes", "download_bytes", "down_bytes")
        private val TX_KEYS = arrayOf("tx_bytes", "tx", "txBytes", "upload_bytes", "up_bytes")
        private val TEMP_KEYS = arrayOf("temperature", "temp", "cpu_temp", "soc_temp", "modem_temp")
        private val BATT_KEYS = arrayOf("battery_level", "battery_percent", "battery")
        private val BAND_KEYS = arrayOf("band", "earfcn")
        private val PCI_KEYS = arrayOf("pci")

        private fun trafficValue(rate: Double?, total: Double?, raw: String?): String? = when {
            rate != null -> "${formatBytes(rate.toLong())}/s"
            total != null -> formatBytes(total.toLong())
            else -> raw
        }

        fun from(root: JsonElement): StatusSnapshot {
            val obj = root as? JsonObject ?: JsonObject(emptyMap())
            val batteryRaw = deepStr(obj, BATT_KEYS)
            return StatusSnapshot(
                rsrp = deepStr(obj, arrayOf("rsrp")),
                sinr = deepStr(obj, arrayOf("sinr")),
                band = deepStr(obj, BAND_KEYS),
                pci = deepStr(obj, PCI_KEYS),
                rx = trafficValue(
                    deepNum(obj, RX_RATE_KEYS),
                    deepNum(obj, RX_KEYS),
                    deepStr(obj, RX_KEYS),
                ),
                tx = trafficValue(
                    deepNum(obj, TX_RATE_KEYS),
                    deepNum(obj, TX_KEYS),
                    deepStr(obj, TX_KEYS),
                ),
                temperature = deepNum(obj, TEMP_KEYS)?.let { fmtNumWithUnit(it.toString(), "℃") }
                    ?: deepStr(obj, TEMP_KEYS),
                battery = deepNum(obj, BATT_KEYS)?.let { "${it.toInt()} %" }
                    ?: batteryRaw?.let { if (it.toDoubleOrNull() != null) "$it%" else it },
            )
        }
    }
}

/** WS 事件 */
data class WsEvent(
    val type: String,
    val sms: SmsItem? = null,
    val code: String? = null,
    val takecode: TakeCodeItem? = null,
    val number: String? = null,
    val state: String? = null,
) {
    /** 事件里可用的验证码（顶层 code 优先，其次短信正文 / 取件码） */
    val bestCode: String?
        get() = code ?: sms?.code ?: takecode?.code
}

// ====================== 解析工具 ======================

object GatewayParsers {

    val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    /** /api/sms?offset&limit → {items:[...]}（也兼容裸数组） */
    fun parseSmsPage(root: JsonElement, limit: Int): SmsPage {
        val arr = rootArray(root, "items", "list", "data")
        val items = arr.mapNotNull { it as? JsonObject }.map(::parseSmsItem).distinctBy { it.id }
        return SmsPage(items = items, hasMore = items.size >= limit)
    }

    fun parseSmsItem(o: JsonObject): SmsItem = SmsItem(
        id = o.strOf("id") ?: "",
        from = o.strOf("from"),
        to = o.strOf("to"),
        time = formatEpochIfNumeric(o.strOf("time")),
        body = o.strOf("body"),
        read = o.boolOf("read") ?: false,
    )

    /** POST /api/sms → {ok, task:{id,status,...}}（兼容顶层 task_id 形式） */
    fun parseSendResp(root: JsonElement): SendSmsResp {
        val obj = root as? JsonObject ?: JsonObject(emptyMap())
        val task = obj.objOf("task") ?: obj
        return SendSmsResp(taskId = task.strOf("task_id", "taskId", "id"))
    }

    /** GET /api/sms/tasks/<id> → {ok, task:{id,status,ok,error,...}}（兼容 {state,result} 形式） */
    fun parseTaskInfo(root: JsonElement): TaskInfo {
        val obj = root as? JsonObject ?: JsonObject(emptyMap())
        val task = obj.objOf("task") ?: obj
        return TaskInfo(
            state = task.strOf("status", "state") ?: "",
            resultText = task.strOf("error") ?: elementToText(task["result"]),
        )
    }

    /** GET /api/call/state → {ok, state, calls:[{number,...}]}（number 兼容顶层/嵌套） */
    fun parseCallState(root: JsonElement): CallStateInfo {
        val obj = root as? JsonObject ?: JsonObject(emptyMap())
        val number = obj.strOf("number", "peer", "remote_number")
            ?: obj.arrOf("calls")?.firstNotNullOfOrNull { (it as? JsonObject)?.strOf("number") }
        return CallStateInfo(
            state = obj.strOf("state", "status"),
            number = number,
        )
    }

    /** GET /api/health（字段兼容解析） */
    fun parseHealth(root: JsonElement): HealthInfo {
        val obj = root as? JsonObject ?: JsonObject(emptyMap())
        return HealthInfo(status = obj.strOf("status", "state"))
    }

    /** GET /api/call/log（字段兼容解析） */
    fun parseCallLog(root: JsonElement): List<CallLogItem> {
        val arr = rootArray(root, "items", "list", "data", "logs")
        return arr.mapNotNull { it as? JsonObject }.map { o ->
            CallLogItem(
                id = o.strOf("id") ?: "",
                number = o.strOf("number", "phone", "address", "from") ?: "",
                time = formatEpochIfNumeric(o.strOf("time", "date", "timestamp")),
                kind = o.strOf("type", "kind", "direction"),
            )
        }
    }

    /** GET /api/blacklist → {ok, entries:[...]}（兼容 items/list/data 键名） */
    fun parseBlacklist(root: JsonElement): List<BlacklistItem> {
        val arr = rootArray(root, "entries", "items", "list", "data")
        return arr.mapNotNull { it as? JsonObject }.map { o ->
            BlacklistItem(
                number = o.strOf("number") ?: "",
                note = o.strOf("note", "remark"),
                level = o.strOf("level"),
            )
        }
    }

    /** GET /api/takecodes → {pending:[...],taken:[...]} */
    fun parseTakeCodes(root: JsonElement): TakeCodesResp {
        val obj = root as? JsonObject ?: JsonObject(emptyMap())
        return TakeCodesResp(
            pending = takeCodeList(obj, "pending"),
            taken = takeCodeList(obj, "taken"),
        )
    }

    private fun takeCodeList(obj: JsonObject, key: String): List<TakeCodeItem> {
        val arr = obj.arrOf(key) ?: JsonArray(emptyList())
        return arr.mapNotNull { it as? JsonObject }.map(::parseTakeCodeItem)
    }

    fun parseTakeCodeItem(o: JsonObject): TakeCodeItem = TakeCodeItem(
        id = o.strOf("id") ?: "",
        idPrimitive = o["id"] as? JsonPrimitive,
        code = o.strOf("code") ?: "",
        station = o.strOf("station"),
        address = o.strOf("address"),
        time = formatEpochIfNumeric(o.strOf("time")),
        rawSmsId = o.strOf("raw_sms_id"),
    )

    /** GET /api/bt/status（字段兼容解析；网关 status 可能返回 "powered"/"off" 文本） */
    fun parseBtStatus(root: JsonElement): BtStatusInfo {
        val obj = root as? JsonObject ?: JsonObject(emptyMap())
        val statusText = obj.strOf("status")
        val enabled = obj.boolOf("enabled", "power", "on")
            ?: statusText?.let {
                when {
                    it.contains("powered", ignoreCase = true) || it.equals("on", true) -> true
                    it.contains("off", ignoreCase = true) -> false
                    else -> null
                }
            }
        val connected = obj.strOf("connected_address", "connected_device")
            ?: (obj["connected"] as? JsonObject)?.strOf("name", "address")
            ?: obj.arrOf("devices")?.firstNotNullOfOrNull { entry ->
                (entry as? JsonObject)
                    ?.takeIf { it.boolOf("connected") == true }
                    ?.strOf("name", "address")
            }
        return BtStatusInfo(
            enabled = enabled,
            connected = connected,
            raw = obj.toString().take(300),
        )
    }

    /** GET /api/bt/devices（字段兼容解析） */
    fun parseBtDevices(root: JsonElement): List<BtDevice> {
        val arr = rootArray(root, "devices", "items", "list", "data")
        return arr.mapNotNull { it as? JsonObject }.map { o ->
            BtDevice(
                address = o.strOf("address", "mac") ?: "",
                name = o.strOf("name", "alias"),
                paired = o.boolOf("paired", "bonded"),
                connected = o.boolOf("connected", "is_connected"),
            )
        }
    }

    /** WS 事件解析，失败返回 null */
    fun parseWsEvent(text: String): WsEvent? = try {
        val obj = json.parseToJsonElement(text) as? JsonObject ?: return null
        val type = obj.strOf("type") ?: return null
        WsEvent(
            type = type,
            sms = obj.objOf("sms")?.let(::parseSmsItem),
            code = obj.strOf("code"),
            takecode = obj.objOf("takecode")?.let(::parseTakeCodeItem),
            number = obj.strOf("number"),
            state = obj.strOf("state"),
        )
    } catch (_: Exception) {
        null
    }

    /** 根元素兼容：裸数组 / {items|list|data:[...]} */
    private fun rootArray(root: JsonElement, vararg keys: String): JsonArray = when (root) {
        is JsonArray -> root
        is JsonObject -> root.arrOf(*keys) ?: JsonArray(emptyList())
        else -> JsonArray(emptyList())
    }
}

// ====================== 顶层小工具 ======================

/** 取第一个存在的字符串型字段（兼容数字型：返回其文本内容） */
internal fun JsonObject.strOf(vararg keys: String): String? =
    keys.firstNotNullOfOrNull { key ->
        val p = this[key] as? JsonPrimitive
        if (p is JsonNull) null else p?.content
    }

/** 取第一个存在的布尔字段（兼容 1/0、"true"/"false"） */
internal fun JsonObject.boolOf(vararg keys: String): Boolean? =
    keys.firstNotNullOfOrNull { key ->
        when ((this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        }
    }

internal fun JsonObject.objOf(vararg keys: String): JsonObject? =
    keys.firstNotNullOfOrNull { this[it] as? JsonObject }

internal fun JsonObject.arrOf(vararg keys: String): JsonArray? =
    keys.firstNotNullOfOrNull { this[it] as? JsonArray }

internal fun elementToText(element: JsonElement?): String? = when (element) {
    null, is JsonNull -> null
    is JsonPrimitive -> element.content
    else -> element.toString()
}

/** 在本层与最多 depth 层嵌套对象/数组内按候选键找字符串 */
internal fun deepStr(o: JsonObject, keys: Array<String>, depth: Int = 3): String? {
    o.strOf(*keys)?.let { return it }
    if (depth <= 0) return null
    for (value in o.values) {
        when (value) {
            is JsonObject -> deepStr(value, keys, depth - 1)?.let { return it }
            is JsonArray -> for (item in value) {
                if (item is JsonObject) deepStr(item, keys, depth - 1)?.let { return it }
            }
            else -> {}
        }
    }
    return null
}

/** 在本层与最多 depth 层嵌套内按候选键找数字 */
internal fun deepNum(o: JsonObject, keys: Array<String>, depth: Int = 3): Double? {
    keys.firstNotNullOfOrNull { key ->
        (o[key] as? JsonPrimitive)?.content?.toDoubleOrNull()
    }?.let { return it }
    if (depth <= 0) return null
    for (value in o.values) {
        when (value) {
            is JsonObject -> deepNum(value, keys, depth - 1)?.let { return it }
            is JsonArray -> for (item in value) {
                if (item is JsonObject) deepNum(item, keys, depth - 1)?.let { return it }
            }
            else -> {}
        }
    }
    return null
}

/** 毫秒/秒级时间戳转显示文本；非数字原样返回 */
internal fun formatEpochIfNumeric(raw: String?): String? {
    if (raw == null) return null
    val n = raw.toDoubleOrNull() ?: return raw
    val millis = when {
        n >= 1e12 -> n.toLong()
        n >= 1e9 -> (n * 1000).toLong()
        else -> return raw
    }
    return SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(millis))
}

/** 字节数转易读文本 */
internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.2f GB".format(bytes / 1073741824.0)
    bytes >= 1L shl 20 -> "%.2f MB".format(bytes / 1048576.0)
    bytes >= 1L shl 10 -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

/** 数值加单位；带单位或非数字的原始文本原样返回 */
internal fun fmtNumWithUnit(raw: String, unit: String): String {
    val value = raw.toDoubleOrNull() ?: return raw
    return if (value == value.toLong().toDouble()) "${value.toLong()} $unit" else "%.1f $unit".format(value)
}

/** 取件码条目的单行展示文本（Widget / 通知用） */
internal fun TakeCodeItem.displayLine(): String {
    val extras = listOfNotNull(
        station?.takeIf { it.isNotBlank() },
        address?.takeIf { it.isNotBlank() },
    ).joinToString(" · ")
    val codeText = code.ifBlank { "—" }
    return if (extras.isBlank()) codeText else "$codeText  $extras"
}
