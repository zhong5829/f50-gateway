package com.f50.remote

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.ConfirmationNumber
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.core.content.ContextCompat
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.f50.remote.service.F50ForegroundService
import com.f50.remote.ui.blacklist.BlacklistScreen
import com.f50.remote.ui.bluetooth.BluetoothScreen
import com.f50.remote.ui.call.CallScreen
import com.f50.remote.ui.monitor.MonitorScreen
import com.f50.remote.ui.settings.SettingsScreen
import com.f50.remote.ui.sms.SmsScreen
import com.f50.remote.ui.takecode.TakeCodeScreen
import com.f50.remote.ui.theme.F50Theme

/** 导航路由常量 */
object NavRoutes {
    const val MONITOR = "monitor"
    const val SMS = "sms"
    const val TAKECODE = "takecode"
    const val CALL = "call"
    const val SETTINGS = "settings"
    const val BLACKLIST = "blacklist"
    const val BLUETOOTH = "bluetooth"

    /** 底部标签页包含的路由（黑名单/蓝牙为二级页，不在底栏显示） */
    val tabRoutes = listOf(MONITOR, SMS, TAKECODE, CALL, SETTINGS)
}

class MainActivity : ComponentActivity() {

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** 通知点击 / Widget 快捷按钮带来的目标路由 */
    private val pendingRoute = mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        // 拉起常驻前台服务（WS 长连接 / 通知 / Widget 刷新）
        ContextCompat.startForegroundService(this, Intent(this, F50ForegroundService::class.java))
        pendingRoute.value = intent.getStringExtra(EXTRA_NAV_ROUTE).orEmpty()
        setContent {
            F50Theme {
                AppRoot(pendingRoute)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        pendingRoute.value = intent.getStringExtra(EXTRA_NAV_ROUTE).orEmpty()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    companion object {
        const val EXTRA_NAV_ROUTE = "nav_route"
    }
}

private data class TabDef(val route: String, val label: String, val icon: ImageVector)

private val mainTabs = listOf(
    TabDef(NavRoutes.MONITOR, "监控", Icons.Filled.Speed),
    TabDef(NavRoutes.SMS, "短信", Icons.Filled.Sms),
    TabDef(NavRoutes.TAKECODE, "取件码", Icons.Filled.ConfirmationNumber),
    TabDef(NavRoutes.CALL, "通话", Icons.Filled.Call),
    TabDef(NavRoutes.SETTINGS, "设置", Icons.Filled.Settings),
)

@Composable
private fun AppRoot(pendingRoute: MutableState<String>) {
    val navController = rememberNavController()
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: NavRoutes.MONITOR

    // 处理通知 / Widget 传来的跳转路由
    LaunchedEffect(pendingRoute.value) {
        val route = pendingRoute.value
        if (route.isNotBlank()) {
            pendingRoute.value = ""
            navController.navigate(route) { launchSingleTop = true }
        }
    }

    fun navigateTab(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.startDestinationId) { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    Scaffold(
        bottomBar = {
            if (currentRoute in NavRoutes.tabRoutes) {
                NavigationBar {
                    mainTabs.forEach { tab ->
                        NavigationBarItem(
                            selected = currentRoute == tab.route,
                            onClick = { navigateTab(tab.route) },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = { Text(tab.label) },
                        )
                    }
                }
            }
        },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = NavRoutes.MONITOR,
            modifier = Modifier.padding(padding),
        ) {
            composable(NavRoutes.MONITOR) {
                MonitorScreen(onOpenBluetooth = {
                    navController.navigate(NavRoutes.BLUETOOTH) { launchSingleTop = true }
                })
            }
            composable(NavRoutes.SMS) { SmsScreen() }
            composable(NavRoutes.TAKECODE) { TakeCodeScreen() }
            composable(NavRoutes.CALL) { CallScreen() }
            composable(NavRoutes.SETTINGS) {
                SettingsScreen(onOpen = { route ->
                    navController.navigate(route) { launchSingleTop = true }
                })
            }
            composable(NavRoutes.BLACKLIST) {
                BlacklistScreen(onBack = { navController.popBackStack() })
            }
            composable(NavRoutes.BLUETOOTH) {
                BluetoothScreen(onBack = { navController.popBackStack() })
            }
        }
    }
}
