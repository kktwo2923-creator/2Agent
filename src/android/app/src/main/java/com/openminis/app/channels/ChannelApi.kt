package com.openminis.app.channels

import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

data class ChannelInboxMessage(
    val id: String,
    val platform: String,
    val chatId: String,
    val senderId: String,
    val senderName: String,
    val text: String,
)

/** Text-only HTTP bridge to the trusted gateway. No platform bot secrets live on the phone. */
internal class ChannelApi(private val config: ChannelGatewayConfig) {
    private val json = "application/json; charset=utf-8".toMediaType()
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(36, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .build()

    fun poll(waitSeconds: Int = 25): List<ChannelInboxMessage> {
        val device = URLEncoder.encode(config.deviceId, "UTF-8")
        val url = "${config.baseUrl.trimEnd('/')}/inbox?device=$device&wait=${waitSeconds.coerceIn(0, 25)}"
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.token}")
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("gateway inbox HTTP ${response.code}")
            val array = JSONObject(body).optJSONArray("messages") ?: return emptyList()
            return buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    val text = item.optString("text")
                    if (id.isBlank() || text.isBlank()) continue
                    add(ChannelInboxMessage(
                        id = id,
                        platform = item.optString("platform"),
                        chatId = item.optString("chatId"),
                        senderId = item.optString("senderId"),
                        senderName = item.optString("senderName"),
                        text = text,
                    ))
                }
            }
        }
    }

    /** The gateway accepts the reply durably, then delivers it to the platform asynchronously. */
    fun reply(messageId: String, text: String, error: String? = null) {
        val payload = JSONObject().put("messageId", messageId)
        if (error == null) payload.put("text", text) else payload.put("error", error)
        val request = Request.Builder()
            .url("${config.baseUrl.trimEnd('/')}/reply")
            .header("Authorization", "Bearer ${config.token}")
            .post(payload.toString().toRequestBody(json))
            .build()
        client.newCall(request).execute().use { response ->
            if (response.code !in 200..299) throw IOException("gateway reply HTTP ${response.code}")
        }
    }
}
