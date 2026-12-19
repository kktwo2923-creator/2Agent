package com.openminis.app.ui.chat

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Only claim the next provider-generated id once. All actual tool arguments,
 * validation and permissions stay in the host. No logs of protocol bodies. */
internal class CoreWire(private val process: Process, private val label: String,
                        private val deadline: Long = 30000L) : Closeable {
    private val closed = AtomicBoolean()
    private val events = Channel<JSONObject>(1)
    private val sends = Channel<String>(1)
    private val failure = "$label 核心中断，未自动重发。请检查运行环境或切回 Minis。"
    init {
        thread(name="core-stderr",isDaemon=true) {
            runCatching { process.errorStream.use { val b=ByteArray(4096); while(it.read(b) != -1) Unit } }
        }
        thread(name="core-stdin",isDaemon=true) {
            try {
                process.outputStream.bufferedWriter(Charsets.UTF_8).use { w ->
                    runBlocking { for(line in sends) { w.write(line); w.newLine(); w.flush() } }
                }
            } catch (_: Exception) { events.close(IOException(failure)) }
        }
        thread(name="core-stdout",isDaemon=true) {
            try {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                    val s = StringBuilder()
                    val buf = CharArray(8192)
                    while (true) {
                        val n = r.read(buf)
                        if (n < 0) break
                        for (i in 0 until n) {
                            val c = buf[i]
                            if (c == '\n') {
                                val event = JSONObject(s.toString()); s.setLength(0)
                                runBlocking { events.send(event) }
                            } else {
                                check(s.length < 16384)
                                s.append(c)
                            }
                        }
                    }
                }
            } catch (_: Exception) { /* Never surface child output or provider data. */ }
            finally { events.close(IOException(failure)) }
        }
    }
    suspend fun send(frame: JSONObject) {
        val body = withContext(Dispatchers.Default) { frame.toString() }
        check(body.length <= 16777216) { "$label 消息过大，未执行新工具。" }
        withTimeoutOrNull(deadline) { sends.send(body); true } ?: throw IOException(failure)
    }
    suspend fun expect(kind: String, id: String? = null) {
        val event = withTimeoutOrNull(deadline) { events.receive() } ?: throw IOException(failure)
        if(event.optString("type") != kind || (id != null && event.optString("id") != id)) {
            throw IOException("$label 核心协议异常（等待 $kind），已停止，未重放。")
        }
    }
    override fun close() {
        if (!closed.compareAndSet(false,true)) return
        sends.cancel(); events.cancel()
        runCatching { process.destroyForcibly() }
    }
}
