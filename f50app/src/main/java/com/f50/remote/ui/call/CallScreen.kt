package com.f50.remote.ui.call

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.f50.remote.F50Application
import com.f50.remote.data.CallLogItem
import com.f50.remote.data.CallStateInfo
import com.f50.remote.data.GatewayParsers
import com.f50.remote.ui.ScreenScaffold
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class CallViewModel(app: android.app.Application) : AndroidViewModel(app) {

    private val container get() = getApplication<F50Application>().container

    private val _state = MutableStateFlow(CallStateInfo(null, null))
    val state: StateFlow<CallStateInfo> = _state.asStateFlow()

    private val _log = MutableStateFlow<List<CallLogItem>>(emptyList())
    val log: StateFlow<List<CallLogItem>> = _log.asStateFlow()

    private val _dialing = MutableStateFlow("")
    val dialing: StateFlow<String> = _dialing.asStateFlow()

    private val _message = MutableStateFlow("")
    val message: StateFlow<String> = _message.asStateFlow()

    init {
        observeEvents()
        refreshState()
        refreshLog()
    }

    /** 监听 WS 事件（服务在后台维持连接） */
    private fun observeEvents() {
        viewModelScope.launch {
            container.socket.events.collect { event ->
                when (event.type) {
                    "call_state" -> _state.update { it.copy(state = event.state) }
                    "call_incoming" -> {
                        _state.value = CallStateInfo(state = "incoming", number = event.number)
                        refreshLog()
                    }
                    "call_rejected" -> refreshLog()
                }
            }
        }
    }

    fun refreshState() {
        viewModelScope.launch {
            container.api.callState().fold(
                onSuccess = { obj -> _state.value = GatewayParsers.parseCallState(obj) },
                onFailure = { e -> _message.value = "获取通话状态失败：${e.message}" },
            )
        }
    }

    fun refreshLog() {
        viewModelScope.launch {
            container.api.callLog().fold(
                onSuccess = { obj -> _log.value = GatewayParsers.parseCallLog(obj) },
                onFailure = { e -> _message.value = "获取通话记录失败：${e.message}" },
            )
        }
    }

    fun typeDigit(digit: String) {
        _dialing.update { if (digit == "⌫") it.dropLast(1) else it + digit }
    }

    fun clearDialing() {
        _dialing.value = ""
    }

    fun dial(number: String = _dialing.value) {
        if (number.isBlank()) return
        viewModelScope.launch {
            container.api.dial(number).fold(
                onSuccess = {
                    _message.value = "正在呼叫 $number"
                    refreshState()
                },
                onFailure = { e -> _message.value = "呼叫失败：${e.message}" },
            )
        }
    }

    fun answer() {
        viewModelScope.launch {
            container.api.answer().fold(
                onSuccess = { refreshState() },
                onFailure = { e -> _message.value = "接听失败：${e.message}" },
            )
        }
    }

    fun hangup() {
        viewModelScope.launch {
            container.api.hangup().fold(
                onSuccess = { refreshState() },
                onFailure = { e -> _message.value = "挂断失败：${e.message}" },
            )
        }
    }

    fun sendDtmf(key: String) {
        viewModelScope.launch {
            container.api.dtmf(key).fold(
                onSuccess = { _message.value = "已发送 DTMF：$key" },
                onFailure = { e -> _message.value = "DTMF 发送失败：${e.message}" },
            )
        }
    }

    fun clearMessage() {
        _message.value = ""
    }
}

@Composable
fun CallScreen() {
    val viewModel: CallViewModel = viewModel()
    val state by viewModel.state.collectAsState()
    val log by viewModel.log.collectAsState()
    val dialing by viewModel.dialing.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current

    LaunchedEffect(message) {
        if (message.isNotBlank()) {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            viewModel.clearMessage()
        }
    }

    ScreenScaffold(
        title = "通话",
        actions = {
            IconButton(onClick = { viewModel.refreshState(); viewModel.refreshLog() }) {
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
            CallStatusCard(
                state = state,
                onAnswer = { viewModel.answer() },
                onHangup = { viewModel.hangup() },
                onDtmf = { viewModel.sendDtmf(it) },
            )
            DialPadCard(
                dialing = dialing,
                onDigit = { viewModel.typeDigit(it) },
                onClear = { viewModel.clearDialing() },
                onDial = { viewModel.dial() },
            )

            Text("通话记录", style = MaterialTheme.typography.titleMedium)
            if (log.isEmpty()) {
                Text("暂无记录", color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                log.forEach { item ->
                    CallLogRow(item, onCallback = { viewModel.dial(item.number) })
                }
            }
        }
    }
}

@Composable
private fun CallStatusCard(
    state: CallStateInfo,
    onAnswer: () -> Unit,
    onHangup: () -> Unit,
    onDtmf: (String) -> Unit,
) {
    var showDtmf by remember { mutableStateOf(false) }
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("通话状态", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                Text(
                    stateText(state.state),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            state.number?.let { Text("号码：$it") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAnswer, enabled = state.state != null) { Text("接听") }
                Button(onClick = onHangup, enabled = state.state != null) { Text("挂断") }
            }
            TextButton(onClick = { showDtmf = !showDtmf }) {
                Text(if (showDtmf) "收起 DTMF 键盘" else "展开 DTMF 键盘")
            }
            if (showDtmf) {
                DtmfPad(onDtmf)
            }
        }
    }
}

@Composable
private fun DtmfPad(onDtmf: (String) -> Unit) {
    val rows = listOf(
        listOf("1", "2", "3"),
        listOf("4", "5", "6"),
        listOf("7", "8", "9"),
        listOf("*", "0", "#"),
    )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                row.forEach { key ->
                    OutlinedButton(onClick = { onDtmf(key) }, modifier = Modifier.size(56.dp)) {
                        Text(key, style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun DialPadCard(
    dialing: String,
    onDigit: (String) -> Unit,
    onClear: () -> Unit,
    onDial: () -> Unit,
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("拨号盘", style = MaterialTheme.typography.titleMedium)
            Text(
                dialing.ifBlank { "输入号码" },
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.fillMaxWidth(),
            )
            val rows = listOf(
                listOf("1", "2", "3"),
                listOf("4", "5", "6"),
                listOf("7", "8", "9"),
                listOf("*", "0", "#"),
            )
            rows.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                ) {
                    row.forEach { key ->
                        OutlinedButton(onClick = { onDigit(key) }, modifier = Modifier.size(56.dp)) {
                            Text(key, style = MaterialTheme.typography.titleLarge)
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onClear, modifier = Modifier.weight(1f)) { Text("清空") }
                Button(onClick = onDial, modifier = Modifier.weight(2f)) { Text("呼叫") }
            }
            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}

@Composable
private fun CallLogRow(item: CallLogItem, onCallback: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                item.number.ifBlank { "未知号码" },
                style = MaterialTheme.typography.titleSmall,
            )
            val meta = listOfNotNull(item.time, item.kind).filter { it.isNotBlank() }.joinToString(" · ")
            if (meta.isNotBlank()) {
                Text(
                    meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        OutlinedButton(onClick = onCallback) { Text("回拨") }
    }
}

private fun stateText(state: String?): String = when (state) {
    null -> "未知"
    "incoming", "ringing" -> "响铃中"
    "outgoing", "alerting" -> "呼出中"
    "dialing" -> "拨号中"
    "active", "offhook" -> "通话中"
    "held" -> "保持中"
    "idle", "" -> "空闲"
    else -> state
}
