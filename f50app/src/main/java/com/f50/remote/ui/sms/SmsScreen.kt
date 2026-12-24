package com.f50.remote.ui.sms

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.f50.remote.F50Application
import com.f50.remote.data.GatewayParsers
import com.f50.remote.data.SmsItem
import com.f50.remote.ui.ScreenScaffold
import com.f50.remote.ui.copyToClipboard
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class SmsViewModel(app: android.app.Application) : AndroidViewModel(app) {

    private val container get() = getApplication<F50Application>().container
    private val pageSize = 20
    private var offset = 0
    private var endReached = false
    private var loading = false

    private val _items = MutableStateFlow<List<SmsItem>>(emptyList())
    val items: StateFlow<List<SmsItem>> = _items.asStateFlow()

    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        if (loading) return
        loading = true
        offset = 0
        viewModelScope.launch {
            container.api.smsList(0, pageSize).fold(
                onSuccess = { obj ->
                    val page = GatewayParsers.parseSmsPage(obj, pageSize)
                    offset = page.items.size
                    endReached = !page.hasMore
                    _items.value = page.items
                    _status.value = if (page.items.isEmpty()) "暂无短信" else ""
                },
                onFailure = { e -> _status.value = "加载失败：${e.message}" },
            )
            loading = false
        }
    }

    fun loadMore() {
        if (loading || endReached) return
        loading = true
        _status.value = "加载中…"
        viewModelScope.launch {
            container.api.smsList(offset, pageSize).fold(
                onSuccess = { obj ->
                    val page = GatewayParsers.parseSmsPage(obj, pageSize)
                    val known = _items.value.map { it.id }.toSet()
                    _items.value = _items.value + page.items
                        .filter { it.id !in known }
                        .distinctBy { it.id }
                    offset += pageSize
                    endReached = !page.hasMore || page.items.isEmpty()
                    _status.value = if (endReached) "没有更多了" else ""
                },
                onFailure = { e -> _status.value = "加载失败：${e.message}" },
            )
            loading = false
        }
    }

    fun delete(id: String, onDone: (String) -> Unit) {
        viewModelScope.launch {
            container.api.smsDelete(id).fold(
                onSuccess = {
                    _items.value = _items.value.filterNot { it.id == id }
                    onDone("已删除")
                },
                onFailure = { e -> onDone("删除失败：${e.message}") },
            )
        }
    }

    fun block(number: String, onDone: (String) -> Unit) {
        viewModelScope.launch {
            container.api.blacklistAdd(number, "", "call+sms").fold(
                onSuccess = { onDone("已加入黑名单：$number") },
                onFailure = { e -> onDone("拉黑失败：${e.message}") },
            )
        }
    }

    /** 回复短信：POST /api/sms → 轮询任务状态（最多 10 次，每秒 1 次） */
    fun reply(number: String, body: String, onDone: (String) -> Unit) {
        viewModelScope.launch {
            val sendResult = container.api.smsSend(number, body)
            val taskId = sendResult.getOrNull()?.let { GatewayParsers.parseSendResp(it).taskId }
            if (taskId == null) {
                onDone("发送失败：${sendResult.exceptionOrNull()?.message ?: "无任务号"}")
                return@launch
            }
            onDone("已提交发送，等待网关处理…")
            repeat(10) {
                delay(1000)
                val info = container.api.smsTask(taskId).getOrNull()
                    ?.let { GatewayParsers.parseTaskInfo(it) }
                when {
                    info == null -> {}
                    info.failed -> {
                        onDone("发送失败：${info.resultText ?: "网关返回 failed"}")
                        return@launch
                    }
                    info.done -> {
                        onDone("发送成功")
                        refresh()
                        return@launch
                    }
                }
            }
            onDone("发送结果未知，请稍后在列表中确认")
        }
    }
}

@Composable
fun SmsScreen() {
    val viewModel: SmsViewModel = viewModel()
    val items by viewModel.items.collectAsState()
    val status by viewModel.status.collectAsState()
    var selected by remember { mutableStateOf<SmsItem?>(null) }
    var replyFor by remember { mutableStateOf<SmsItem?>(null) }
    val context = LocalContext.current

    ScreenScaffold(
        title = "短信",
        actions = {
            IconButton(onClick = { viewModel.refresh() }) {
                Icon(Icons.Filled.Refresh, contentDescription = "刷新")
            }
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            if (items.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        status.ifBlank { "下拉刷新前请先点击右上角刷新" },
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                val listState = rememberLazyListState()
                val nearEnd by remember {
                    derivedStateOf {
                        val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                        last >= items.size - 4
                    }
                }
                LaunchedEffect(nearEnd) {
                    if (nearEnd && items.isNotEmpty()) viewModel.loadMore()
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(items, key = { it.id }) { sms ->
                        SmsRow(sms, onClick = { selected = sms })
                    }
                    item {
                        Text(
                            status,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(8.dp),
                        )
                    }
                }
            }
        }
    }

    selected?.let { sms ->
        SmsDetailDialog(
            sms = sms,
            onDismiss = { selected = null },
            onCopyCode = { code -> copyToClipboard(context, code) },
            onReply = {
                selected = null
                replyFor = sms
            },
            onDelete = {
                selected = null
                viewModel.delete(sms.id) { message ->
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            },
            onBlock = {
                selected = null
                val number = sms.from.orEmpty()
                if (number.isBlank()) {
                    Toast.makeText(context, "缺少号码，无法拉黑", Toast.LENGTH_SHORT).show()
                } else {
                    viewModel.block(number) { message ->
                        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                    }
                }
            },
        )
    }

    replyFor?.let { sms ->
        ReplyDialog(
            initialNumber = sms.from.orEmpty(),
            onDismiss = { replyFor = null },
            onSend = { number, body ->
                replyFor = null
                viewModel.reply(number, body) { message ->
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
            },
        )
    }
}

@Composable
private fun SmsRow(sms: SmsItem, onClick: () -> Unit) {
    ElevatedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    sms.from?.takeIf { it.isNotBlank() } ?: "未知号码",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                sms.time?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text(
                sms.body.orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!sms.read) {
                    Text(
                        "未读",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Text("", modifier = Modifier.weight(1f))
                }
                sms.code?.let {
                    Text(
                        "验证码：$it",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }
}

@Composable
private fun SmsDetailDialog(
    sms: SmsItem,
    onDismiss: () -> Unit,
    onCopyCode: (String) -> Unit,
    onReply: () -> Unit,
    onDelete: () -> Unit,
    onBlock: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(sms.from?.takeIf { it.isNotBlank() } ?: "短信详情") },
        text = {
            Column(
                modifier = Modifier
                    .verticalScroll(rememberScrollState())
                    .heightIn(max = 320.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(sms.body.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                sms.time?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                sms.code?.let {
                    Text(
                        "识别到验证码：$it",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    TextButton(onClick = onReply) { Text("回复") }
                    TextButton(onClick = onDelete) { Text("删除") }
                    TextButton(onClick = onBlock) { Text("拉黑") }
                }
            }
        },
        confirmButton = {
            Row {
                sms.code?.let { code ->
                    TextButton(onClick = { onCopyCode(code) }) { Text("复制验证码") }
                }
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        },
    )
}

@Composable
private fun ReplyDialog(
    initialNumber: String,
    onDismiss: () -> Unit,
    onSend: (String, String) -> Unit,
) {
    var number by remember { mutableStateOf(initialNumber) }
    var body by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("回复短信") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = number,
                    onValueChange = { number = it },
                    label = { Text("号码") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    label = { Text("内容") },
                    minLines = 3,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = number.isNotBlank() && body.isNotBlank(),
                onClick = {
                    onSend(number, body)
                    onDismiss()
                },
            ) { Text("发送") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
