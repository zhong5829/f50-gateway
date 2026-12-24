package com.f50.remote.ui.monitor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.f50.remote.F50Application
import com.f50.remote.data.StatusSnapshot
import com.f50.remote.data.fmtNumWithUnit
import com.f50.remote.ui.ScreenScaffold
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class MonitorUiState(
    val loading: Boolean = false,
    val error: String? = null,
    val rsrp: String? = null,
    val sinr: String? = null,
    val band: String? = null,
    val pci: String? = null,
    val rx: String? = null,
    val tx: String? = null,
    val temperature: String? = null,
    val battery: String? = null,
    val raw: String? = null,
)

class MonitorViewModel(app: android.app.Application) : AndroidViewModel(app) {

    private val container get() = getApplication<F50Application>().container

    private val _ui = MutableStateFlow(MonitorUiState())
    val ui: StateFlow<MonitorUiState> = _ui.asStateFlow()

    fun refresh() {
        viewModelScope.launch {
            _ui.update { it.copy(loading = true) }
            container.api.status().fold(
                onSuccess = { obj ->
                    val snapshot = StatusSnapshot.from(obj)
                    _ui.update {
                        it.copy(
                            loading = false,
                            error = null,
                            rsrp = snapshot.rsrp?.let { raw -> fmtNumWithUnit(raw, "dBm") },
                            sinr = snapshot.sinr?.let { raw -> fmtNumWithUnit(raw, "dB") },
                            band = snapshot.band,
                            pci = snapshot.pci,
                            rx = snapshot.rx,
                            tx = snapshot.tx,
                            temperature = snapshot.temperature,
                            battery = snapshot.battery,
                            raw = obj.toString().take(400),
                        )
                    }
                },
                onFailure = { e ->
                    _ui.update { it.copy(loading = false, error = e.message ?: "加载失败") }
                },
            )
        }
    }
}

@Composable
fun MonitorScreen() {
    val viewModel: MonitorViewModel = viewModel()
    val state by viewModel.ui.collectAsState()

    // 30 秒自动刷新
    LaunchedEffect(Unit) {
        while (true) {
            viewModel.refresh()
            delay(30_000)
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

            // 信号卡
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("信号", style = MaterialTheme.typography.titleMedium)
                    InfoRow("RSRP", state.rsrp)
                    InfoRow("SINR", state.sinr)
                    InfoRow("频段", state.band)
                    InfoRow("PCI", state.pci)
                }
            }

            // 流量卡
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text("流量", style = MaterialTheme.typography.titleMedium)
                    InfoRow("下行", state.rx)
                    InfoRow("上行", state.tx)
                }
            }

            // 温度 / 电池
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ElevatedCard(modifier = Modifier.weight(1f)) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("温度", style = MaterialTheme.typography.titleMedium)
                        Text(
                            state.temperature ?: "—",
                            style = MaterialTheme.typography.titleLarge,
                        )
                    }
                }
                ElevatedCard(modifier = Modifier.weight(1f)) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("电池", style = MaterialTheme.typography.titleMedium)
                        Text(
                            state.battery ?: "—",
                            style = MaterialTheme.typography.titleLarge,
                        )
                    }
                }
            }

            state.raw?.let {
                Text(
                    "原始数据：$it",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 6,
                )
            }
            Text(
                "每 30 秒自动刷新",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun InfoRow(label: String, value: String?) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(88.dp),
        )
        Text(value ?: "—", style = MaterialTheme.typography.bodyMedium)
    }
}
