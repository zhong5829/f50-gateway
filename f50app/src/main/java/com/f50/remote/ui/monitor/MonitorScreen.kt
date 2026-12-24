package com.f50.remote.ui.monitor

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.f50.remote.F50Application
import com.f50.remote.data.BtBrief
import com.f50.remote.data.HotspotInfo
import com.f50.remote.data.LockInfo
import com.f50.remote.data.MonitorData
import com.f50.remote.data.ServiceStatus
import com.f50.remote.data.TempsInfo
import com.f50.remote.data.TrafficBill
import com.f50.remote.data.formatBytes
import com.f50.remote.ui.ScreenScaffold
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// ---------------------------------------------------------------------------
// 状态
// ---------------------------------------------------------------------------

data class MonitorUiState(
    val loading: Boolean = false,
    val error: String? = null,
    val message: String = "",
    val data: MonitorData? = null,
)

class MonitorViewModel(app: android.app.Application) : AndroidViewModel(app) {

    private val container get() = getApplication<F50Application>().container

    private val _ui = MutableStateFlow(MonitorUiState())
    val ui: StateFlow<MonitorUiState> = _ui.asStateFlow()

    init {
        // 网速 3s 快轮询；其余 10s 全量轮询
        viewModelScope.launch {
            while (isActive) {
                refreshFast()
                delay(3_000)
            }
        }
        viewModelScope.launch {
            while (isActive) {
                refreshFull()
                delay(10_000)
            }
        }
    }

    private fun mergeFast(old: MonitorData?, new: MonitorData): MonitorData =
        old?.copy(topline = new.topline, rates = new.rates, wan = new.wan) ?: new

    fun refreshFast() {
        viewModelScope.launch {
            container.api.status().fold(
                onSuccess = { obj ->
                    val d = MonitorData.from(obj)
                    _ui.update { s ->
                        s.copy(data = mergeFast(s.data, d), error = null)
                    }
                },
                onFailure = { e ->
                    _ui.update { s -> if (s.data == null) s.copy(error = e.message ?: "连接失败") else s }
                },
            )
        }
    }

    fun refreshFull() {
        viewModelScope.launch {
            _ui.update { it.copy(loading = true) }
            container.api.status().fold(
                onSuccess = { obj ->
                    _ui.update { it.copy(loading = false, error = null, data = MonitorData.from(obj)) }
                },
                onFailure = { e ->
                    _ui.update { it.copy(loading = false, error = e.message ?: "加载失败") }
                },
            )
        }
    }

    fun refresh() = refreshFull()

    private fun setMessage(text: String) = _ui.update { it.copy(message = text) }

    fun clearMessage() = setMessage("")

    fun setNetmode(mode: String) {
        viewModelScope.launch {
            container.api.netmode(mode).fold(
                onSuccess = {
                    setMessage("网络模式切换已提交，设备应用中（约半分钟）")
                    refreshFull()
                },
                onFailure = { e -> setMessage("切换失败：${e.message}") },
            )
        }
    }

    /** 锁当前小区（PCI/频点来自最近一次信号采样） */
    fun lockCell() {
        val cell = _ui.value.data?.cell
        val pci = cell?.pci
        val earfcn = cell?.arfcn
        if (cell == null || pci == null || earfcn == null) {
            setMessage("暂无小区参数，稍后再试")
            return
        }
        val rat = if (cell.sigSrc == "nr") "nr" else "lte"
        viewModelScope.launch {
            container.api.lockCell(pci, earfcn, rat).fold(
                onSuccess = {
                    setMessage("锁小区已提交（$rat $earfcn/$pci），应用约需半分钟")
                    refreshFull()
                },
                onFailure = { e -> setMessage("锁小区失败：${e.message}") },
            )
        }
    }

    fun lockBands(nr: String, lte: String) {
        viewModelScope.launch {
            container.api.lockBands(nr, lte).fold(
                onSuccess = {
                    setMessage("锁频段已提交，应用约需半分钟")
                    refreshFull()
                },
                onFailure = { e -> setMessage("锁频段失败：${e.message}") },
            )
        }
    }

    fun resetLock() {
        viewModelScope.launch {
            container.api.lockReset().fold(
                onSuccess = {
                    setMessage("已提交恢复自动，应用约需半分钟")
                    refreshFull()
                },
                onFailure = { e -> setMessage("恢复自动失败：${e.message}") },
            )
        }
    }

    fun setHotspot(enabled: Boolean) {
        viewModelScope.launch {
            container.api.hotspotSet(enabled).fold(
                onSuccess = {
                    setMessage(if (enabled) "热点开启中…" else "热点关闭中…")
                    refreshFull()
                },
                onFailure = { e -> setMessage("热点操作失败：${e.message}") },
            )
        }
    }

    fun saveHotspotConfig(ssid: String?, password: String?, band: String?, channel: String?) {
        viewModelScope.launch {
            container.api.hotspotConfig(ssid, password, band, channel).fold(
                onSuccess = {
                    setMessage("热点配置已保存，Wi-Fi 正在重新加载")
                    refreshFull()
                },
                onFailure = { e -> setMessage("保存失败：${e.message}") },
            )
        }
    }

    /** op ∈ led_on|led_off|wifi_restart|modem_reset|reboot|net_restart */
    fun control(op: String) {
        val okMsg = when (op) {
            "led_on" -> "灯光已点亮"
            "led_off" -> "灯光已熄灭"
            "wifi_restart" -> "Wi-Fi 已重新开启"
            "modem_reset" -> "基带重启已提交，信号约半分钟恢复"
            "reboot" -> "重启指令已提交，设备将离线约 1 分钟"
            "net_restart" -> "网络服务重启完成"
            else -> "操作已提交"
        }
        viewModelScope.launch {
            container.api.control(op).fold(
                onSuccess = {
                    setMessage(okMsg)
                    refreshFull()
                },
                onFailure = { e -> setMessage("操作失败：${e.message}") },
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 格式化工具
// ---------------------------------------------------------------------------

private fun fmtRate(v: Double?): String = when {
    v == null -> "—"
    v >= 1L shl 30 -> "%.2f GB/s".format(v / 1073741824.0)
    v >= 1L shl 20 -> "%.2f MB/s".format(v / 1048576.0)
    v >= 1L shl 10 -> "%.1f KB/s".format(v / 1024.0)
    else -> "%.0f B/s".format(v)
}

private fun fmtBytes(v: Double?): String =
    v?.let { formatBytes(it.toLong()) } ?: "—"

private fun fmtTemp(v: Double?): String =
    v?.let { "%.1f ℃".format(it) } ?: "—"

private fun fmtVolt(v: Double?): String =
    v?.let { "%.2f V".format(it) } ?: "—"

private fun fmtUptime(sec: Double?): String {
    if (sec == null || sec < 0) return "—"
    val s = sec.toLong()
    val d = s / 86400
    val h = (s % 86400) / 3600
    val m = (s % 3600) / 60
    return when {
        d > 0 -> "${d}天${h}时${m}分"
        h > 0 -> "${h}时${m}分"
        else -> "${m}分"
    }
}

/** RSRP → 信号条格数（0..4） */
private fun signalLevel(rsrp: Double?): Int = when {
    rsrp == null -> 0
    rsrp >= -85.0 -> 4
    rsrp >= -95.0 -> 3
    rsrp >= -105.0 -> 2
    rsrp > -115.0 -> 1
    else -> 0
}

/** RSRP → 整体评级 */
private fun ratingOf(rsrp: Double?): Triple<String, Color, Color>? = when {
    rsrp == null -> null
    rsrp >= -90.0 -> Triple("优", Color(0xFF4CAF50), Color(0x334CAF50))
    rsrp >= -105.0 -> Triple("良好", Color(0xFFFFC107), Color(0x33FFC107))
    else -> Triple("差", Color(0xFFF44336), Color(0x33F44336))
}

/** 账单周期剩余天数 */
private fun daysLeft(cycleEnd: String?): Int? = try {
    val end = LocalDate.parse(cycleEnd ?: return null)
    ChronoUnit.DAYS.between(LocalDate.now(), end).toInt().coerceAtLeast(0)
} catch (_: Exception) {
    null
}

/** 上月用量（月份字符串 YYYY-MM 与字节总数） */
private fun prevMonthUsage(bill: TrafficBill?): Pair<String, Double>? {
    val months = bill?.months ?: return null
    val now = LocalDate.now()
    val cur = "%04d-%02d".format(now.year, now.monthValue)
    val prev = months.filter { (it.date ?: "") < cur }.maxByOrNull { it.date ?: "" }
    return prev?.let { (it.date ?: "—") to ((it.rx ?: 0.0) + (it.tx ?: 0.0)) }
}

private fun parseBands(text: String?): List<String> =
    text?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

// ---------------------------------------------------------------------------
// 界面
// ---------------------------------------------------------------------------

/** 二次确认动作（危险操作） */
private data class ConfirmAction(val title: String, val text: String, val op: String)

@Composable
fun MonitorScreen(onOpenBluetooth: () -> Unit = {}) {
    val viewModel: MonitorViewModel = viewModel()
    val state by viewModel.ui.collectAsState()
    val context = LocalContext.current

    var confirm by remember { mutableStateOf<ConfirmAction?>(null) }
    var showBandDialog by remember { mutableStateOf(false) }
    var showHotspotDialog by remember { mutableStateOf(false) }

    LaunchedEffect(state.message) {
        if (state.message.isNotBlank()) {
            Toast.makeText(context, state.message, Toast.LENGTH_SHORT).show()
            viewModel.clearMessage()
        }
    }

    ScreenScaffold(
        title = "监控",
        actions = {
            IconButton(onClick = { viewModel.refresh() }) {
                Icon(Icons.Filled.Refresh, contentDescription = "刷新")
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }

            val data = state.data
            if (data == null) {
                Text(
                    if (state.loading) "加载中…" else "暂无数据",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                TopStatusBar(data, onRefresh = { viewModel.refresh() })
                SpeedCard(data)
                SignalCard(data)
                NetmodeCard(
                    data = data,
                    onSetNetmode = viewModel::setNetmode,
                    onLockBands = { showBandDialog = true },
                    onLockCell = viewModel::lockCell,
                    onResetLock = viewModel::resetLock,
                )
                HotspotCard(
                    data = data,
                    onSetHotspot = viewModel::setHotspot,
                    onConfig = { showHotspotDialog = true },
                )
                BluetoothCard(data, onOpenBluetooth)
                ControlCard(onControl = { op ->
                    when (op) {
                        "reboot" -> confirm = ConfirmAction(
                            "重启 F50", "确定要重启整台设备吗？期间短信/通话/网络将中断约 1 分钟。", op,
                        )
                        "modem_reset" -> confirm = ConfirmAction(
                            "重启基带", "确定要重启基带吗？蜂窝信号将中断约半分钟。", op,
                        )
                        else -> viewModel.control(op)
                    }
                })
                TrafficCard(data)
                TempsCard(data)
                SystemCard(data, onRestartNet = {
                    confirm = ConfirmAction(
                        "一键重启网络服务", "确定要重启设备网络服务吗？热点与有线连接会短暂中断。", "net_restart",
                    )
                })
            }

            Text(
                "网速每 3 秒刷新 · 其余每 10 秒刷新",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    confirm?.let { action ->
        ConfirmDialog(
            title = action.title,
            text = action.text,
            onDismiss = { confirm = null },
            onConfirm = {
                confirm = null
                viewModel.control(action.op)
            },
        )
    }

    if (showBandDialog) {
        BandLockDialog(
            lock = state.data?.lock,
            onDismiss = { showBandDialog = false },
            onConfirm = { nr, lte ->
                showBandDialog = false
                viewModel.lockBands(nr, lte)
            },
        )
    }

    if (showHotspotDialog) {
        HotspotConfigDialog(
            hotspot = state.data?.hotspot,
            onDismiss = { showHotspotDialog = false },
            onConfirm = { ssid, password, band, channel ->
                showHotspotDialog = false
                viewModel.saveHotspotConfig(ssid, password, band, channel)
            },
        )
    }
}

// ---------------------------------------------------------------------------
// 卡片 1：顶部状态条
// ---------------------------------------------------------------------------

@Composable
private fun TopStatusBar(data: MonitorData, onRefresh: () -> Unit) {
    val top = data.topline
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                SignalBars(level = signalLevel(top?.rsrp))
                Spacer(Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        top?.rat ?: "—",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        top?.operator ?: "运营商未知",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Filled.Refresh, contentDescription = "刷新")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("QCI ${top?.qci ?: "—"}", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "信号 ${top?.rsrp?.let { "%.1f dBm".format(it) } ?: "—"}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "最高温 ${fmtTemp(top?.hottest)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun SignalBars(level: Int) {
    Row(
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        val active = MaterialTheme.colorScheme.primary
        val idle = MaterialTheme.colorScheme.outlineVariant
        for (i in 1..4) {
            Box(
                Modifier
                    .width(5.dp)
                    .height((4 + i * 4).dp)
                    .background(if (i <= level) active else idle, RoundedCornerShape(1.dp)),
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 卡片 2：实时网速
// ---------------------------------------------------------------------------

@Composable
private fun SpeedCard(data: MonitorData) {
    val rates = data.rates
    val wan = data.wan
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("↓ 下行", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(fmtRate(rates?.rxRate), style = MaterialTheme.typography.headlineSmall)
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text("↑ 上行", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(fmtRate(rates?.txRate), style = MaterialTheme.typography.headlineSmall)
                }
            }
            Text(
                "接口 ${rates?.iface ?: "—"} · WAN ${wan?.ip ?: "—"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ---------------------------------------------------------------------------
// 卡片 3：信号与频段
// ---------------------------------------------------------------------------

@Composable
private fun SignalCard(data: MonitorData) {
    val cell = data.cell
    val rating = ratingOf(cell?.rsrp)
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("信号与频段", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f))
                rating?.let { (label, color, bg) ->
                    Text(
                        label,
                        color = color,
                        fontSize = 14.sp,
                        modifier = Modifier
                            .background(bg, RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MiniStat("频段", cell?.band?.let { "n$it" } ?: "—", Modifier.weight(1f))
                MiniStat("RSRP", cell?.rsrp?.let { "%.1f dBm".format(it) } ?: "—", Modifier.weight(1f))
                MiniStat("RSRQ", cell?.rsrq?.let { "%.1f dB".format(it) } ?: "—", Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MiniStat("SINR", cell?.sinr?.let { "%.1f dB".format(it) } ?: "—", Modifier.weight(1f))
                MiniStat("PCI", cell?.pci?.toString() ?: "—", Modifier.weight(1f))
                MiniStat("频点", cell?.arfcn?.toString() ?: "—", Modifier.weight(1f))
            }
            InfoRow("QCI", cell?.qci?.toString() ?: "—")
            val netType = buildString {
                cell?.ambrDl?.let { append("↓${it}M") }
                cell?.ambrUl?.let { if (isNotEmpty()) append(" / ") }
                cell?.ambrUl?.let { append("↑${it}M") }
            }
            InfoRow("网络类型", netType.ifEmpty { "—（AMBR 未知）" })
        }
    }
}

@Composable
private fun MiniStat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .background(
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                RoundedCornerShape(8.dp),
            )
            .padding(8.dp),
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleSmall)
    }
}

// ---------------------------------------------------------------------------
// 卡片 4：网络类型切换 + 锁网
// ---------------------------------------------------------------------------

@Composable
private fun NetmodeCard(
    data: MonitorData,
    onSetNetmode: (String) -> Unit,
    onLockBands: () -> Unit,
    onLockCell: () -> Unit,
    onResetLock: () -> Unit,
) {
    val current = data.netmode
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("网络类型", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NetmodeButton("自动", "auto", current, Modifier.weight(1f), onSetNetmode)
                NetmodeButton("仅5G SA", "sa_only", current, Modifier.weight(1f), onSetNetmode)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NetmodeButton("5G NSA", "nsa", current, Modifier.weight(1f), onSetNetmode)
                NetmodeButton("仅4G", "lte_only", current, Modifier.weight(1f), onSetNetmode)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onLockBands, modifier = Modifier.weight(1f)) { Text("锁频段") }
                OutlinedButton(onClick = onLockCell, modifier = Modifier.weight(1f)) { Text("锁小区") }
                OutlinedButton(onClick = onResetLock, modifier = Modifier.weight(1f)) { Text("恢复自动") }
            }
        }
    }
}

@Composable
private fun NetmodeButton(
    label: String,
    mode: String,
    current: String?,
    modifier: Modifier = Modifier,
    onClick: (String) -> Unit,
) {
    if (current == mode) {
        Button(onClick = { onClick(mode) }, modifier = modifier) { Text(label) }
    } else {
        OutlinedButton(onClick = { onClick(mode) }, modifier = modifier) { Text(label) }
    }
}

// ---------------------------------------------------------------------------
// 卡片 5：Wi-Fi 热点
// ---------------------------------------------------------------------------

@Composable
private fun HotspotCard(
    data: MonitorData,
    onSetHotspot: (Boolean) -> Unit,
    onConfig: () -> Unit,
) {
    val hs: HotspotInfo? = data.hotspot
    val enabled = hs?.up == true || hs?.enabled == true
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Wi-Fi 热点", style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f))
                Text(
                    if (enabled) "已开启" else "已关闭",
                    color = if (enabled) Color(0xFF4CAF50) else MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { onSetHotspot(true) }, enabled = !enabled,
                    modifier = Modifier.weight(1f)) { Text("开启热点") }
                OutlinedButton(onClick = { onSetHotspot(false) }, enabled = enabled,
                    modifier = Modifier.weight(1f)) { Text("关闭热点") }
                OutlinedButton(onClick = onConfig, modifier = Modifier.weight(1f)) { Text("热点配置") }
            }
            InfoRow("名称", hs?.ssid ?: "—")
            InfoRow("频段", hotspotBandText(hs))
            InfoRow("已连接", "${hs?.clients ?: 0} 台")
        }
    }
}

private fun hotspotBandText(hs: HotspotInfo?): String {
    if (hs == null) return "—"
    val band = when (hs.band) {
        "5g" -> "5G"
        "2g" -> "2.4G"
        else -> hs.band ?: "—"
    }
    val channel = hs.channel?.let { " 信道$it" } ?: ""
    return band + channel
}

// ---------------------------------------------------------------------------
// 卡片 6：蓝牙耳机
// ---------------------------------------------------------------------------

@Composable
private fun BluetoothCard(data: MonitorData, onOpenBluetooth: () -> Unit) {
    val bt: BtBrief? = data.bt
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("蓝牙耳机", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (bt?.power == true) "蓝牙：开" else "蓝牙：关",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "当前耳机：${bt?.connectedHeadset ?: "未连接"}",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
            }
            OutlinedButton(onClick = onOpenBluetooth, modifier = Modifier.fillMaxWidth()) {
                Text("管理蓝牙耳机")
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 卡片 7：设备控制
// ---------------------------------------------------------------------------

@Composable
private fun ControlCard(onControl: (String) -> Unit) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("设备控制", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onControl("led_on") }, modifier = Modifier.weight(1f)) {
                    Text("灯光开")
                }
                OutlinedButton(onClick = { onControl("led_off") }, modifier = Modifier.weight(1f)) {
                    Text("灯光关")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onControl("wifi_restart") }, modifier = Modifier.weight(1f)) {
                    Text("Wi-Fi 重关")
                }
                OutlinedButton(onClick = { onControl("modem_reset") }, modifier = Modifier.weight(1f)) {
                    Text("重启基带")
                }
            }
            Button(
                onClick = { onControl("reboot") },
                modifier = Modifier.fillMaxWidth(),
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                    containerColor = Color(0xFFB3261E),
                ),
            ) {
                Text("重启 F50")
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 卡片 8：流量统计
// ---------------------------------------------------------------------------

@Composable
private fun TrafficCard(data: MonitorData) {
    val bill: TrafficBill? = data.trafficBill
    val limit = bill?.monthlyLimit?.takeIf { it > 0 }
    val monthUsed = bill?.monthUsed
    val remaining = bill?.remaining
        ?: (limit?.let { l -> monthUsed?.let { (l - it).coerceAtLeast(0.0) } })
    val left = daysLeft(bill?.cycleEnd)
    val prev = prevMonthUsage(bill)
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("流量统计", style = MaterialTheme.typography.titleMedium)
            InfoRow("运营商", data.topline?.operator ?: "—")
            InfoRow(
                "套餐周期",
                listOfNotNull(
                    bill?.planName?.takeIf { it.isNotBlank() },
                    left?.let { "剩余 $it 天" },
                ).joinToString(" · ").ifEmpty { "—" },
            )
            InfoRow(
                "本月已用",
                listOfNotNull(
                    fmtBytes(monthUsed),
                    remaining?.let { "剩 ${fmtBytes(it)}" },
                ).joinToString(" / "),
            )
            if (prev != null) {
                Column {
                    Text(
                        "上月 ${prev.first}：${fmtBytes(prev.second)}" +
                            (limit?.let { " / ${fmtBytes(it)}" } ?: ""),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (limit != null) {
                        LinearProgressIndicator(
                            progress = { (prev.second / limit).toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
            if (limit != null && monthUsed != null) {
                Column {
                    Text(
                        "本月 ${fmtBytes(monthUsed)} / ${fmtBytes(limit)}" +
                            if (bill?.overLimit == true) "（已超限）" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (bill?.overLimit == true) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    LinearProgressIndicator(
                        progress = { (monthUsed / limit).toFloat().coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else if (bill?.available == false) {
                Text("流量数据不可用", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 卡片 9：设备温度
// ---------------------------------------------------------------------------

@Composable
private fun TempsCard(data: MonitorData) {
    val temps: TempsInfo? = data.temps
    val battery = data.battery
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("设备温度", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MiniStat("最高温", fmtTemp(temps?.hottest), Modifier.weight(1f))
                MiniStat("SoC", fmtTemp(temps?.soc), Modifier.weight(1f))
                MiniStat("CPU", fmtTemp(temps?.cpu), Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MiniStat("基带", fmtTemp(temps?.modem), Modifier.weight(1f))
                MiniStat("主板", fmtTemp(temps?.board), Modifier.weight(1f))
                MiniStat(
                    "电量",
                    battery?.capacity?.let { "$it %" } ?: "—",
                    Modifier.weight(1f),
                )
            }
            InfoRow("电压", fmtVolt(battery?.volt))
            InfoRow("电池温度", "—（设备未上报）")
        }
    }
}

// ---------------------------------------------------------------------------
// 卡片 10：系统与服务
// ---------------------------------------------------------------------------

@Composable
private fun SystemCard(data: MonitorData, onRestartNet: () -> Unit) {
    val sys = data.sys
    val memUsed = sys?.memUsed
    val memTotal = sys?.memTotal
    val services: List<ServiceStatus> = data.services
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("系统与服务", style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                MiniStat(
                    "CPU",
                    sys?.cpuPercent?.let { "%.1f %%".format(it) } ?: "—",
                    Modifier.weight(1f),
                )
                MiniStat(
                    "内存",
                    if (memUsed != null && memTotal != null)
                        "%.0f M / %.0f M".format(memUsed / 1024.0, memTotal / 1024.0)
                    else "—",
                    Modifier.weight(1f),
                )
                MiniStat("运行时长", fmtUptime(sys?.uptime), Modifier.weight(1f))
            }
            if (services.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    services.forEach { svc ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier
                                    .width(8.dp)
                                    .height(8.dp)
                                    .background(
                                        if (svc.running) Color(0xFF4CAF50) else Color(0xFFF44336),
                                        RoundedCornerShape(4.dp),
                                    ),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(svc.name, style = MaterialTheme.typography.bodySmall)
                            Text(
                                if (svc.running) "运行中" else "已停止",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            OutlinedButton(onClick = onRestartNet, modifier = Modifier.fillMaxWidth()) {
                Text("一键重启网络服务")
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 通用小组件
// ---------------------------------------------------------------------------

@Composable
private fun InfoRow(label: String, value: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(88.dp),
        )
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun ConfirmDialog(
    title: String,
    text: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

// ---------------------------------------------------------------------------
// 锁频段对话框
// ---------------------------------------------------------------------------

@Composable
private fun BandLockDialog(
    lock: LockInfo?,
    onDismiss: () -> Unit,
    onConfirm: (nr: String, lte: String) -> Unit,
) {
    val nrCaps = parseBands(lock?.nrCaps)
    val lteCaps = parseBands(lock?.lteCaps)
    var nrSelected by remember(lock) { mutableStateOf(parseBands(lock?.nrLocked).toSet()) }
    var lteSelected by remember(lock) { mutableStateOf(parseBands(lock?.lteLocked).toSet()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("锁频段") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text("NR 频段", style = MaterialTheme.typography.titleSmall)
                if (nrCaps.isEmpty()) {
                    Text("无可用频段", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                nrCaps.chunked(4).forEach { row ->
                    Row {
                        row.forEach { band ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = band in nrSelected,
                                    onCheckedChange = { checked ->
                                        nrSelected = if (checked) nrSelected + band else nrSelected - band
                                    },
                                )
                                Text(band, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text("LTE 频段", style = MaterialTheme.typography.titleSmall)
                if (lteCaps.isEmpty()) {
                    Text("无可用频段", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                lteCaps.chunked(4).forEach { row ->
                    Row {
                        row.forEach { band ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = band in lteSelected,
                                    onCheckedChange = { checked ->
                                        lteSelected = if (checked) lteSelected + band else lteSelected - band
                                    },
                                )
                                Text(band, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "取消勾选并确认 = 该制式频段保持现状；全部恢复请用「恢复自动」。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onConfirm(nrSelected.sortedBy { it.toInt() }.joinToString(","),
                    lteSelected.sortedBy { it.toInt() }.joinToString(","))
            }) { Text("应用") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

// ---------------------------------------------------------------------------
// 热点配置对话框
// ---------------------------------------------------------------------------

@Composable
private fun HotspotConfigDialog(
    hotspot: HotspotInfo?,
    onDismiss: () -> Unit,
    onConfirm: (ssid: String?, password: String?, band: String?, channel: String?) -> Unit,
) {
    var ssid by remember { mutableStateOf(hotspot?.ssid ?: "") }
    var password by remember { mutableStateOf("") }
    var band by remember { mutableStateOf(hotspot?.band ?: "5g") }
    var channel by remember { mutableStateOf(hotspot?.channel ?: "") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("热点配置") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = ssid,
                    onValueChange = { ssid = it },
                    label = { Text("热点名称 (SSID)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("密码（留空不修改）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("频段", style = MaterialTheme.typography.bodyMedium)
                    if (band == "2g") {
                        Button(onClick = { band = "2g" }) { Text("2.4G") }
                    } else {
                        OutlinedButton(onClick = { band = "2g" }) { Text("2.4G") }
                    }
                    if (band == "5g") {
                        Button(onClick = { band = "5g" }) { Text("5G") }
                    } else {
                        OutlinedButton(onClick = { band = "5g" }) { Text("5G") }
                    }
                }
                OutlinedTextField(
                    value = channel,
                    onValueChange = { channel = it },
                    label = { Text("信道（如 36 / 149，留空自动）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onConfirm(
                    ssid.trim().takeIf { it.isNotBlank() },
                    password.takeIf { it.isNotBlank() },
                    band,
                    channel.trim().takeIf { it.isNotBlank() },
                )
            }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
