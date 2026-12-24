package com.f50.remote.ui.blacklist

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.f50.remote.F50Application
import com.f50.remote.data.BlacklistItem
import com.f50.remote.data.GatewayParsers
import com.f50.remote.ui.ScreenScaffold
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class BlacklistViewModel(app: android.app.Application) : AndroidViewModel(app) {

    private val container get() = getApplication<F50Application>().container

    private val _items = MutableStateFlow<List<BlacklistItem>>(emptyList())
    val items: StateFlow<List<BlacklistItem>> = _items.asStateFlow()

    private val _message = MutableStateFlow("")
    val message: StateFlow<String> = _message.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            container.api.blacklist().fold(
                onSuccess = { obj ->
                    _items.value = GatewayParsers.parseBlacklist(obj)
                    _message.value = ""
                },
                onFailure = { e -> _message.value = "加载失败：${e.message}" },
            )
        }
    }

    fun add(number: String, note: String, level: String) {
        viewModelScope.launch {
            container.api.blacklistAdd(number, note, level).fold(
                onSuccess = {
                    _message.value = "已添加：$number"
                    refresh()
                },
                onFailure = { e -> _message.value = "添加失败：${e.message}" },
            )
        }
    }

    fun remove(item: BlacklistItem) {
        viewModelScope.launch {
            container.api.blacklistDelete(item.number).fold(
                onSuccess = {
                    _message.value = "已移除：${item.number}"
                    refresh()
                },
                onFailure = { e -> _message.value = "移除失败：${e.message}" },
            )
        }
    }

    fun clearMessage() {
        _message.value = ""
    }
}

@Composable
fun BlacklistScreen(onBack: () -> Unit) {
    val viewModel: BlacklistViewModel = viewModel()
    val items by viewModel.items.collectAsState()
    val message by viewModel.message.collectAsState()
    var showDialog by remember { mutableStateOf(false) }
    val context = LocalContext.current

    LaunchedEffect(message) {
        if (message.isNotBlank()) {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            viewModel.clearMessage()
        }
    }

    ScreenScaffold(
        title = "黑名单",
        showBack = true,
        onBack = onBack,
        floatingActionButton = {
            FloatingActionButton(onClick = { showDialog = true }) {
                Icon(Icons.Filled.Add, contentDescription = "添加黑名单")
            }
        },
    ) { padding ->
        if (items.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(padding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text("暂无黑名单", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "点击右下角添加；号码支持 * 后缀通配，如 106*",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(items, key = { it.number }) { item ->
                    BlacklistRow(
                        item = item,
                        onDelete = { viewModel.remove(item) },
                    )
                }
            }
        }
    }

    if (showDialog) {
        AddBlacklistDialog(
            onDismiss = { showDialog = false },
            onConfirm = { number, note, level ->
                showDialog = false
                viewModel.add(number, note, level)
            },
        )
    }
}

@Composable
private fun BlacklistRow(item: BlacklistItem, onDelete: () -> Unit) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(item.number, style = MaterialTheme.typography.titleSmall)
                val meta = listOfNotNull(item.note?.takeIf { it.isNotBlank() }, levelText(item.level))
                    .joinToString(" · ")
                if (meta.isNotBlank()) {
                    Text(
                        meta,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Filled.Delete, contentDescription = "移除")
            }
        }
    }
}

private fun levelText(level: String?): String = when (level) {
    "call+sms" -> "拦截电话+短信"
    "call" -> "仅拦截电话"
    "sms" -> "仅拦截短信"
    else -> level ?: ""
}

@Composable
private fun AddBlacklistDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, String, String) -> Unit,
) {
    var number by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    var level by remember { mutableStateOf("call+sms") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加黑名单") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = number,
                    onValueChange = { number = it },
                    label = { Text("号码（支持 * 后缀通配，如 106*）") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("备注") },
                    singleLine = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = level == "call+sms",
                        onClick = { level = "call+sms" },
                        label = { Text("电话+短信") },
                    )
                    FilterChip(
                        selected = level == "call",
                        onClick = { level = "call" },
                        label = { Text("仅电话") },
                    )
                    FilterChip(
                        selected = level == "sms",
                        onClick = { level = "sms" },
                        label = { Text("仅短信") },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = number.isNotBlank(),
                onClick = {
                    onConfirm(number, note, level)
                    onDismiss()
                },
            ) { Text("添加") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
