package com.f50.remote.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.f50DataStore by preferencesDataStore(name = "f50_settings")

/** 网关连接配置（地址 + 访问令牌），仅保存在本机 DataStore，不写进任何仓库文件 */
data class GatewayConfig(
    val address: String,
    val token: String,
) {
    val valid: Boolean get() = address.isNotBlank() && token.isNotBlank()

    /** 归一化为 http://host:port 形式（缺省端口 9470，兼容带/不带协议前缀的输入） */
    val httpUrl: String
        get() {
            var s = address.trim().trimEnd('/')
            for (prefix in listOf("https://", "http://", "ws://", "wss://")) {
                if (s.startsWith(prefix, ignoreCase = true)) s = s.substring(prefix.length)
            }
            s = s.substringBefore('/') // 去掉误输入的路径部分
            if (!s.contains(':')) s = "$s:9470"
            return "http://$s"
        }

    /** WebSocket 地址：ws://host:port/ws?token=... */
    val wsUrl: String
        get() {
            val base = httpUrl.removePrefix("http://")
            val tokenEncoded = java.net.URLEncoder.encode(token, "UTF-8")
            return "ws://$base/ws?token=$tokenEncoded"
        }
}

/** 网关地址与令牌的本地存储 */
class SettingsRepository(private val context: Context) {

    private object Keys {
        val ADDRESS = stringPreferencesKey("gateway_address")
        val TOKEN = stringPreferencesKey("gateway_token")
    }

    /** 实时配置流 */
    val configFlow: Flow<GatewayConfig> = context.f50DataStore.data.map {
        GatewayConfig(address = it[Keys.ADDRESS].orEmpty(), token = it[Keys.TOKEN].orEmpty())
    }

    /** 读取当前配置（一次性） */
    suspend fun current(): GatewayConfig = configFlow.first()

    suspend fun save(address: String, token: String) {
        context.f50DataStore.edit {
            it[Keys.ADDRESS] = address.trim()
            it[Keys.TOKEN] = token.trim()
        }
    }
}
