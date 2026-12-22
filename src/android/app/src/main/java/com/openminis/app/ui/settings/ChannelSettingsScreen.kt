package com.openminis.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.openminis.app.channels.ChannelConfig
import com.openminis.app.channels.ChannelGatewayConfig
import com.openminis.app.channels.ChannelRuntime

@Composable
fun ChannelSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val saved = remember { ChannelConfig.load(context) }
    var baseUrl by remember { mutableStateOf(saved.baseUrl) }
    var token by remember { mutableStateOf(saved.token) }
    var enabled by remember { mutableStateOf(saved.enabled) }
    var status by remember { mutableStateOf(if (saved.ready) "已启用，等待连接" else "未启用") }

    fun applySettings() {
        val normalized = ChannelGatewayConfig.normalizeBaseUrl(baseUrl)
        if (normalized == null) {
            status = "网关地址必须是 http:// 或 https:// 地址，且不能带查询参数"
            return
        }
        if (enabled && token.trim().isEmpty()) {
            status = "启用前请填写设备令牌"
            return
        }
        val next = saved.copy(baseUrl = normalized, token = token.trim(), enabled = enabled)
        ChannelConfig.save(context, next)
        ChannelRuntime.sync(context)
        status = if (next.ready) "已保存，正在连接消息网关" else "已保存，消息渠道未启用"
    }

    SettingsScaffold(title = "消息渠道", onBack = onBack) {
        SettingsSection(
            header = "2Agent 消息网关",
            footer = "飞书、QQ、企业微信和 Telegram 的机器人凭据保存在服务器上；手机只保存设备令牌。个人微信没有官方机器人接口，请使用企业微信或公众号方案。",
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("网关地址") },
                    placeholder = { Text("https://你的网关域名") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("设备令牌") },
                    singleLine = true,
                )
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("启用消息渠道", Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                if (baseUrl.trim().startsWith("http://")) {
                    Text(
                        "当前使用 HTTP，设备令牌和消息会明文传输；正式使用请配置 HTTPS。",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Button(onClick = { applySettings() }, modifier = Modifier.fillMaxWidth()) {
                    Text("保存并连接")
                }
                Text(status, style = MaterialTheme.typography.bodySmall)
            }
        }
        SettingsSection(
            header = "支持的官方通道",
            footer = "Telegram Bot API · 飞书机器人 · QQ 官方机器人 · 企业微信自建应用。当前消息为文本，图片和文件会在后续版本支持。",
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Telegram：BotFather 创建 Bot，填写 Bot Token")
                Text("飞书：开放平台创建应用机器人，配置事件回调")
                Text("QQ：开放平台创建官方机器人，启用群聊/私聊事件")
                Text("企业微信：自建应用，配置接收消息回调")
            }
        }
    }
}
