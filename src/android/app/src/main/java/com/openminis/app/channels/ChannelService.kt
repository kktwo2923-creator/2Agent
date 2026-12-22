package com.openminis.app.channels

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.openminis.app.MainActivity
import com.openminis.app.MinisApp
import com.openminis.app.debug.HeadlessChatRunner
import com.openminis.app.logging.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Long-polling client for the trusted message gateway. Platform bots live on
 * the server; this service only exchanges normalized messages and final replies.
 * It deliberately uses the same headless chat runner as scheduled tasks so
 * inbound channel messages are real 2Agent conversations, visible in the chat
 * list and able to use the configured model group and tools.
 */
class ChannelService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null
    private var active: ChannelGatewayConfig? = null
    private val processed = linkedSetOf<String>()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val prefs = getSharedPreferences("channel_gateway_processed_v1", Context.MODE_PRIVATE)
        processed.addAll(prefs.getStringSet("ids", emptySet()).orEmpty())
        startForegroundCompat(buildNotification("正在连接消息网关"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val config = ChannelConfig.load(this)
        if (!config.ready) {
            stopSelf()
            return START_NOT_STICKY
        }
        active = config
        loop?.cancel()
        loop = scope.launch { pollLoop(config) }
        return START_STICKY
    }

    override fun onDestroy() {
        loop?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private suspend fun pollLoop(config: ChannelGatewayConfig) {
        val api = ChannelApi(config)
        var backoff = 2_000L
        while (scope.isActive && ChannelConfig.load(this).ready) {
            try {
                val messages = api.poll(25)
                backoff = 2_000L
                for (message in messages) {
                    if (!scope.isActive) break
                    if (processed.contains(message.id)) {
                        // A prior reply was accepted, but the gateway did not carry
                        // out the acknowledgement. Do not run the prompt twice.
                        runCatching { api.reply(message.id, "这条消息已经处理过。", "duplicate") }
                        continue
                    }
                    handleMessage(api, message)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.warning(TAG, "poll failed: ${e.javaClass.simpleName}")
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(30_000L)
            }
        }
    }

    private suspend fun handleMessage(api: ChannelApi, message: ChannelInboxMessage) {
        try {
            val sessionId = sessionFor(message)
            val result = HeadlessChatRunner.prompt(
                context = this,
                sessionId = sessionId,
                text = message.text,
                attachments = emptyList(),
                thinkingLevel = null,
                wait = true,
                timeoutMs = 15 * 60_000L,
            )
            val text = result.responseText?.trim().orEmpty()
            val error = when (result.status) {
                "Completed" -> if (text.isEmpty()) "2Agent 没有返回可显示的内容。" else null
                "Timeout" -> "这次处理超过 15 分钟，已停止等待。"
                "Rejected" -> "2Agent 当前无法处理这条消息，请稍后再试。"
                else -> "2Agent 处理失败，请稍后再试。"
            }
            api.reply(message.id, text, error)
            rememberProcessed(message.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.warning(TAG, "message handling failed: ${e.javaClass.simpleName}")
            runCatching { api.reply(message.id, "", "2Agent 正在忙或暂时无法处理，请稍后再试。") }
            rememberProcessed(message.id)
        }
    }

    private suspend fun sessionFor(message: ChannelInboxMessage): String {
        val app = applicationContext as MinisApp
        val map = getSharedPreferences("channel_gateway_sessions_v1", Context.MODE_PRIVATE)
        val key = "${message.platform}:${message.chatId}"
        val existing = map.getString(key, null)
        if (!existing.isNullOrBlank() && app.chatRepository.getSession(existing) != null) return existing
        val created = HeadlessChatRunner.ensureSession(app)
        app.chatRepository.dao.updateSource(created, "channel")
        val defaultGroup = app.providerRepository.defaultPrimaryGroupId
        if (defaultGroup != null) {
            runCatching { HeadlessChatRunner.applyModelOverride(app, created, null, defaultGroup) }
        }
        map.edit().putString(key, created).apply()
        return created
    }

    private fun rememberProcessed(id: String) {
        processed.add(id)
        while (processed.size > 300) processed.remove(processed.first())
        getSharedPreferences("channel_gateway_processed_v1", Context.MODE_PRIVATE)
            .edit().putStringSet("ids", HashSet(processed)).apply()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, "消息渠道", NotificationManager.IMPORTANCE_LOW).apply {
            description = "从 QQ、微信、飞书、Telegram 接收消息并交给 2Agent 处理"
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 4, Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("2Agent 消息渠道")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "Channels"
        private const val CHANNEL_ID = "channel_gateway"
        private const val NOTIFICATION_ID = 8701
    }
}
