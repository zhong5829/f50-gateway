package com.f50.remote.ui.bluetooth

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.f50.remote.F50Application
import com.f50.remote.data.BtDevice
import com.f50.remote.data.GatewayParsers
import com.f50.remote.ui.ScreenScaffold
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class BluetoothViewModel(app: android.app.Application) : AndroidViewModel(app) {

    private val container get() = getApplication<F50Application>().container

    private val _status = MutableStateFlow<com.f50.remote.data.BtStatusInfo?>(null)
    val status: StateFlow<com.f50.remote.data.BtStatusInfo?> = _status.asStateFlow()

    private val _devices = MutableStateFlow<List<BtDevice>>(emptyList())
    val devices: StateFlow<List<BtDevice>> = _devices.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private val _message = MutableStateFlow("")
    val message: StateFlow<String> = _message.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            container.api.btStatus().fold(
                onSuccess = { obj -> _status.value = GatewayParsers.parseBtStatus(obj) },
                onFailure = { e -> _message.value = "状态获取失败：${e.message}" },
            )
            container.api.btDevices().fold(
                onSuccess = { obj -> _devices.value = GatewayParsers.parseBtDevices(obj) },
                onFailure = { e -> _message.value = "设备列表获取失败：${e.message}" },
            )
            _scanning.value = false
        }
    }

    /** 触发网关扫描，稍候自动刷新列表 */
    fun scan() {
        viewModelScope.launch {
            _scanning.value = true
            container.api.btScan().fold(
                onSuccess = { _message.value = "扫描已触发，稍后自动刷新列表…" },
                onFailure = {
                    _message.value = "扫描失败：${it.message}"
                    _scanning.value = false
                },
            )
            delay(3000)
            refresh()
        }
    }

    /** kind: pair / connect / disconnect / forget */
    fun action(kind: String, device: BtDevice) {
        viewModelScope.launch {
            val result = when (kind) {
                "pair" -> container.api.btPair(device.address)
                "connect" -> container.api.btConnect(device.address)
                "disconnect" -> container.api.btDisconnect(device.address)
                "forget" -> container.api.btForget(device.address)
                else -> Result.failure(IllegalArgumentException("未知操作：$kind"))
            }
            result.fold(
                onSuccess = {
                    _message.value = "操作成功：$kind ${device.address}"
                    refresh()
                },
                onFailure = { e -> _message.value = "操作失败：${e.message}" },
            )
        }
    }

    fun clearMessage() {
        _message.value = ""
    }
}

@Composable
fun BluetoothScreen(onBack: () -> Unit) {
    val viewModel: BluetoothViewModel = viewModel()
    val status by viewModel.status.collectAsState()
    val devices by viewModel.devices.collectAsState()
    val scanning by viewModel.scanning.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current

    LaunchedEffect(message) {
        if (message.isNotBlank()) {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            viewModel.clearMessage()
        }
    }

    ScreenScaffold(
        title = "蓝牙",
        showBack = true,
        onBack = onBack,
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
            // 状态卡
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("蓝牙状态", style = MaterialTheme.typography.titleMedium)
                    val statusInfo = status
                    if (statusInfo == null) {
                        Text("未知", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        Text(
                            "开关：" + when {
                                statusInfo.enabled == true -> "已开启"
                                statusInfo.enabled == false -> "已关闭"
                                else -> "未知"
                            },
                        )
                        Text("已连接：" + (statusInfo.connected ?: "无"))
                        statusInfo.raw?.let {
                            Text(
                                "原始数据：$it",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 3,
                            )
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { viewModel.scan() }, enabled = !scanning) {
                    Text(if (scanning) "扫描中…" else "扫描设备")
                }
                OutlinedButton(onClick = { viewModel.refresh() }) { Text("刷新列表") }
            }

            if (devices.isEmpty()) {
                Text("暂无设备（可点击扫描）", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                devices.forEach { device ->
                    DeviceRow(device, onAction = { kind -> viewModel.action(kind, device) })
                }
            }
        }
    }
}

@Composable
private fun DeviceRow(device: BtDevice, onAction: (String) -> Unit) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(
                    device.name?.takeIf { it.isNotBlank() } ?: "未知设备",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                if (device.paired == true) {
                    Text(
                        "已配对",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                if (device.connected == true) {
                    Text(
                        "已连接",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Text(
                device.address,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (device.paired != true) {
                    OutlinedButton(onClick = { onAction("pair") }) { Text("配对") }
                }
                if (device.connected == true) {
                    OutlinedButton(onClick = { onAction("disconnect") }) { Text("断开") }
                } else if (device.paired == true) {
                    Button(onClick = { onAction("connect") }) { Text("连接") }
                }
                OutlinedButton(onClick = { onAction("forget") }) { Text("移除") }
            }
        }
    }
}
