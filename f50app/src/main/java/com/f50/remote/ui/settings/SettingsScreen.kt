package com.f50.remote.ui.settings

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.f50.remote.F50Application
import com.f50.remote.NavRoutes
import com.f50.remote.data.GatewayParsers
import com.f50.remote.ui.ScreenScaffold
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class SettingsViewModel(app: android.app.Application) : AndroidViewModel(app) {

    private val container get() = getApplication<F50Application>().container

    private val _address = MutableStateFlow("")
    val address: StateFlow<String> = _address.asStateFlow()

    private val _token = MutableStateFlow("")
    val token: StateFlow<String> = _token.asStateFlow()

    private val _testing = MutableStateFlow(false)
    val testing: StateFlow<Boolean> = _testing.asStateFlow()

    private val _testResult = MutableStateFlow<String?>(null)
    val testResult: StateFlow<String?> = _testResult.asStateFlow()

    private val _message = MutableStateFlow("")
    val message: StateFlow<String> = _message.asStateFlow()

    init {
        viewModelScope.launch {
            val config = container.settings.current()
            _address.value = config.address
            _token.value = config.token
        }
    }

    fun setAddress(value: String) {
        _address.value = value
    }

    fun setToken(value: String) {
        _token.value = value
    }

    fun save() {
        viewModelScope.launch {
            container.settings.save(_address.value, _token.value)
            _message.value = "已保存"
        }
    }

    /** 连接测试：先保存当前输入，再 GET /api/health */
    fun test() {
        viewModelScope.launch {
            _testing.value = true
            container.settings.save(_address.value, _token.value)
            container.api.health().fold(
                onSuccess = { obj ->
                    val status = GatewayParsers.parseHealth(obj).status
                    _testResult.value = "连接成功" + (status?.let { "：$it" } ?: "")
                },
                onFailure = { e -> _testResult.value = "连接失败：${e.message}" },
            )
            _testing.value = false
        }
    }

    fun clearMessage() {
        _message.value = ""
    }
}

@Composable
fun SettingsScreen(onOpen: (String) -> Unit) {
    val viewModel: SettingsViewModel = viewModel()
    val address by viewModel.address.collectAsState()
    val token by viewModel.token.collectAsState()
    val testing by viewModel.testing.collectAsState()
    val testResult by viewModel.testResult.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current
    var tokenVisible by remember { mutableStateOf(false) }

    LaunchedEffect(message) {
        if (message.isNotBlank()) {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            viewModel.clearMessage()
        }
    }

    ScreenScaffold(title = "设置") { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 网关连接
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("网关连接", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = address,
                        onValueChange = { viewModel.setAddress(it) },
                        label = { Text("网关地址（如 192.168.77.1:9470）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = token,
                        onValueChange = { viewModel.setToken(it) },
                        label = { Text("访问令牌") },
                        singleLine = true,
                        visualTransformation =
                            if (tokenVisible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { tokenVisible = !tokenVisible }) {
                                Icon(
                                    if (tokenVisible) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
                                    contentDescription = if (tokenVisible) "隐藏令牌" else "显示令牌",
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { viewModel.save() }) { Text("保存") }
                        OutlinedButton(onClick = { viewModel.test() }, enabled = !testing) {
                            Text(if (testing) "测试中…" else "测试连接")
                        }
                    }
                    testResult?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (it.startsWith("连接成功")) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                        )
                    }
                    Text(
                        "说明：地址支持 192.168.77.1、192.168.77.1:9470 或 http://… 形式，缺省端口 9470；令牌由 f50-gateway 提供。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // ColorOS 引导
            ColorOsCard()

            // 更多功能入口
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column {
                    Text(
                        "更多功能",
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.padding(16.dp),
                    )
                    HorizontalDivider()
                    SettingRow("黑名单管理") { onOpen(NavRoutes.BLACKLIST) }
                    HorizontalDivider()
                    SettingRow("蓝牙设备") { onOpen(NavRoutes.BLUETOOTH) }
                }
            }
        }
    }
}

@Composable
private fun ColorOsCard() {
    val context = LocalContext.current
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("OPPO / ColorOS 引导", style = MaterialTheme.typography.titleMedium)
            Text(
                "为保证常驻连接与通知可靠工作，建议完成以下设置：",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = { OppoIntents.openAutoStart(context) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("自启动管理（允许后台自启）") }
            OutlinedButton(
                onClick = { OppoIntents.openBattery(context) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("电池（允许后台运行 / 不优化）") }
            OutlinedButton(
                onClick = { OppoIntents.openLockScreen(context) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("锁屏显示通知") }
        }
    }
}

@Composable
private fun SettingRow(label: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, modifier = Modifier.weight(1f))
        Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** OPPO / ColorOS 设置页跳转（尽力而为，失败回退应用详情页） */
object OppoIntents {

    private fun tryStart(context: Context, components: List<ComponentName>, fallback: (Context) -> Unit) {
        for (component in components) {
            try {
                context.startActivity(
                    Intent().setComponent(component).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                return
            } catch (_: Exception) {
                // 组件不存在则尝试下一个
            }
        }
        fallback(context)
        Toast.makeText(context, "未找到对应设置页，已打开应用详情", Toast.LENGTH_SHORT).show()
    }

    private fun openAppDetails(context: Context) {
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }

    fun openAutoStart(context: Context) = tryStart(
        context,
        listOf(
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startup.StartupAppListActivity"),
        ),
        { openAppDetails(it) },
    )

    fun openBattery(context: Context) = tryStart(
        context,
        listOf(
            ComponentName("com.coloros.oppoguardelf", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"),
            ComponentName("com.coloros.powermanager", "com.coloros.powermanager.fuelgaue.PowerUsageModelActivity"),
        ),
        { ctx ->
            try {
                ctx.startActivity(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
                openAppDetails(ctx)
            }
        },
    )

    fun openLockScreen(context: Context) = tryStart(
        context,
        listOf(
            ComponentName("com.coloros.notificationmanager", "com.coloros.notificationmanager.LockScreenNotificationActivity"),
            ComponentName("com.oplus.notificationmanager", "com.oplus.notificationmanager.LockScreenNotificationActivity"),
        ),
        { openAppDetails(it) },
    )
}
