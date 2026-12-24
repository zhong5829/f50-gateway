package com.f50.remote.ui.takecode

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.f50.remote.F50Application
import com.f50.remote.data.GatewayParsers
import com.f50.remote.data.TakeCodeItem
import com.f50.remote.ui.ScreenScaffold
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

class TakeCodeViewModel(app: android.app.Application) : AndroidViewModel(app) {

    private val container get() = getApplication<F50Application>().container

    private val _pending = MutableStateFlow<List<TakeCodeItem>>(emptyList())
    val pending: StateFlow<List<TakeCodeItem>> = _pending.asStateFlow()

    private val _taken = MutableStateFlow<List<TakeCodeItem>>(emptyList())
    val taken: StateFlow<List<TakeCodeItem>> = _taken.asStateFlow()

    private val _selected = MutableStateFlow<Set<String>>(emptySet())
    val selected: StateFlow<Set<String>> = _selected.asStateFlow()

    private val _message = MutableStateFlow("")
    val message: StateFlow<String> = _message.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            container.api.takecodes().fold(
                onSuccess = { obj ->
                    val resp = GatewayParsers.parseTakeCodes(obj)
                    _pending.value = resp.pending
                    _taken.value = resp.taken
                    _selected.value = emptySet()
                    _message.value = ""
                },
                onFailure = { e -> _message.value = "加载失败：${e.message}" },
            )
        }
    }

    fun toggle(id: String) {
        _selected.update { if (id in it) it - id else it + id }
    }

    fun markSelected() {
        mark(_selected.value.toList())
    }

    /** 批量标记已取；ids 按服务端返回的原始类型回传 */
    fun mark(ids: List<String>) {
        if (ids.isEmpty()) return
        val primitives = ids.map { id ->
            (_pending.value + _taken.value).firstOrNull { it.id == id }?.idPrimitive ?: JsonPrimitive(id)
        }
        viewModelScope.launch {
            container.api.takecodeMark(primitives).fold(
                onSuccess = {
                    _message.value = "已标记 ${ids.size} 条为已取"
                    refresh()
                },
                onFailure = { e -> _message.value = "标记失败：${e.message}" },
            )
        }
    }

    fun takeOne(item: TakeCodeItem) {
        viewModelScope.launch {
            container.api.takecodeTaken(item.id).fold(
                onSuccess = {
                    _message.value = "已取：${item.code}"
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
fun TakeCodeScreen() {
    val viewModel: TakeCodeViewModel = viewModel()
    val pending by viewModel.pending.collectAsState()
    val taken by viewModel.taken.collectAsState()
    val selected by viewModel.selected.collectAsState()
    val message by viewModel.message.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    val context = LocalContext.current

    LaunchedEffect(message) {
        if (message.isNotBlank()) {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            viewModel.clearMessage()
        }
    }

    ScreenScaffold(
        title = "取件码",
        actions = {
            TextButton(onClick = { viewModel.refresh() }) { Text("刷新") }
        },
    ) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            TabRow(selectedTabIndex = tab) {
                Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("待取 (${pending.size})") })
                Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("已取 (${taken.size})") })
            }
            val list = if (tab == 0) pending else taken
            Box(modifier = Modifier.weight(1f)) {
                if (list.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(
                            if (tab == 0) "暂无待取取件码" else "暂无已取记录",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(list, key = { it.id }) { item ->
                            TakeCodeRow(
                                item = item,
                                showCheck = tab == 0,
                                checked = tab == 0 && item.id in selected,
                                onToggle = { viewModel.toggle(item.id) },
                                onTake = { viewModel.takeOne(item) },
                            )
                        }
                    }
                }
            }
            if (tab == 0 && selected.isNotEmpty()) {
                Button(
                    onClick = { viewModel.markSelected() },
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                ) {
                    Text("批量标记已取（${selected.size}）")
                }
            }
        }
    }
}

@Composable
private fun TakeCodeRow(
    item: TakeCodeItem,
    showCheck: Boolean,
    checked: Boolean,
    onToggle: () -> Unit,
    onTake: () -> Unit,
) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showCheck) {
                Checkbox(checked = checked, onCheckedChange = { onToggle() })
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(item.code.ifBlank { "—" }, style = MaterialTheme.typography.titleLarge)
                val meta = listOfNotNull(item.station, item.address, item.time)
                    .filter { it.isNotBlank() }
                    .joinToString(" · ")
                if (meta.isNotBlank()) {
                    Text(
                        meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (showCheck) {
                TextButton(onClick = onTake) { Text("已取") }
            }
        }
    }
}
