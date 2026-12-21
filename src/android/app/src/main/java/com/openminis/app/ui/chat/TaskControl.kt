package com.openminis.app.ui.chat

import com.openminis.app.data.repository.ChatRepository
import com.openminis.app.data.model.AgentContentPart
import com.openminis.app.tools.ToolExecutionResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.UUID

internal data class RecoveryOptions(val observe: Boolean, val retry: Boolean, val checkpoint: Boolean, val retryRateLimit: Boolean = false) {
    companion object {
        fun read(context: android.content.Context): RecoveryOptions {
            val p = context.getSharedPreferences("model_recovery_v1",0)
            // Absent setting: protect interactive OpenAI streams in every core. Never change
            // an explicit opt-out, or grant an implicit 429 replay along with a dial retry.
            return RecoveryOptions(p.getBoolean("observe",false), p.getBoolean("retry",true),
                p.getBoolean("checkpoint",false), p.getBoolean("retry",false))
        }
    }
}

internal data class InterruptedCall(
    val turn: String, val call: Int, val phase: String, val chars: Int = 0,
    val row: String = "", val tools: Map<String,String> = emptyMap(), val resultRow: String = "",
) {
    val unknownTool get() = tools.values.any { it == "running" || it == "unknown" } || phase == "tools"
    val text get() = when {
        unknownTool -> "上次工具操作结果待核实，请先检查实际结果，不会自动补做。"
        phase == "unsent" -> "连接未恢复，当前请求未发出。"
        phase == "stopped" -> "已停止，未自动恢复。"
        phase == "results" -> "已保留上一批工具结果，可手动继续。"
        phase == "auth" -> "认证或授权失败，请检查提供商设置。"
        phase == "rate" -> "服务正在限流，请稍后重试。"
        phase == "rejected" -> "服务拒绝当前参数，请检查输入和上下文。"
        phase == "security" -> "安全连接失败，请先核对证书与网络设置。"
        chars > 0 -> "输出中断，已保留本页正文。继续生成会发起新请求。"
        else -> "请求可能已送达，重发可能产生额外用量。"
    }
    fun json() = JSONObject().put("turn",turn).put("call",call).put("phase",phase).put("chars",chars)
        .put("row",row).put("tools",JSONObject(tools)).put("result",resultRow)
    companion object {
        fun decode(obj: JSONObject): InterruptedCall {
            val t = obj.getJSONObject("tools")
            return InterruptedCall(obj.getString("turn"),obj.getInt("call"),obj.getString("phase"),
                obj.getInt("chars"),obj.optString("row"),t.keys().asSequence().associateWith { t.getString(it) },obj.optString("result"))
        }
    }
}

/** One instance per live VM; no global goal. Store only operation IDs, phases, references
 * and the user-authored goal. Never persist a raw request, exception, tool input or event. */
internal class TaskControl(
    private val repo: ChatRepository, private val session: () -> String,
    private val live: (Long) -> Boolean,
) {
    private val gate = Mutex()
    private val goalState = MutableStateFlow<GoalState?>(null)
    val goal = goalState.asStateFlow()
    private val issue = MutableStateFlow<InterruptedCall?>(null)
    val interrupted = issue.asStateFlow()
    val status = MutableStateFlow<String?>(null)
    val saved = MutableStateFlow(true)
    private var loaded = false
    @Volatile private var current: InterruptedCall? = null
    private val storedSlots = linkedMapOf<String,AgentContentPart.ToolResult>()
    fun ownsPartial() = storing && current?.let { it.row.isNotEmpty() && (it.phase == "model" || it.phase == "tools") } == true
    @Volatile private var owner: Long? = null
    @Volatile private var goalOwner: Long? = null
    @Volatile private var storing = false
    @Volatile var holdQueue = false
        private set
    private var initialProgress = ""
    private var initialEvidence = ""
    private val seen = mutableSetOf<String>()
    private var uncertain = false
    @Volatile private var interruptedByNetwork = false
    private var serial = 0
    private var turnId = ""
    private fun valid(gen: Long) = owner == gen && live(gen)
    private fun checkLive(gen: Long) { if (!valid(gen)) throw CancellationException("Obsolete task") }
    fun active(gen: Long) = valid(gen) && goalOwner == gen && goalState.value?.status == "active"
    fun shouldWrap(gen:Long):Boolean {
        val s = goalState.value ?: return false
        return valid(gen) && (s.status != "active" || s.progress != initialProgress || s.evidence != initialEvidence)
    }
    // Only a report may authorize the final text-only summary. pause() and
    // stop() clear goalOwner, whereas an accepted done/blocked report retains it.
    fun canSummarize(gen: Long) = valid(gen) && goalOwner == gen && shouldWrap(gen) && saved.value
    fun goalTool() = goalOwner?.let { active(it) } == true
    fun hasCheckpoint(gen: Long) = valid(gen) && storing
    fun requiresReview() = issue.value?.unknownTool == true
    private fun real(sid:String) = sid.isNotBlank() && !sid.startsWith("__new__")

    suspend fun load() = gate.withLock {
        val sid = session()
        if (loaded || !real(sid)) return@withLock
        try {
            val raw = repo.loadRecovery(sid)
            if (raw != null) {
                val json = JSONObject(raw)
                goalState.value = json.optJSONObject("goal")?.let { GoalMode.decode(it.toString()) }
                current = json.optJSONObject("checkpoint")?.let { InterruptedCall.decode(it) }
                issue.value = current
                if (current != null) holdQueue = true
            }
            loaded = true
        } catch (e: CancellationException) { throw e } catch (_: Exception) {
            saved.value = false
            holdQueue = true
            issue.value = InterruptedCall("",0,"tools")
        }
    }
    private suspend fun write(): Boolean {
        val sid = session()
        if (!real(sid)) return true
        return try {
            val json = JSONObject()
            goalState.value?.let { json.put("goal",JSONObject(GoalMode.encode(it))) }
            current?.let { json.put("checkpoint",it.json()) }
            if (json.length() > 0) repo.saveRecovery(sid,json.toString()) else repo.clearRecovery(sid)
            saved.value = true; true
        } catch (e: CancellationException) { throw e } catch (_: Exception) {
            saved.value = false
            pauseNow("进度写入失败，请核实后手动继续。")
            false
        }
    }
    private fun pauseNow(reason: String) {
        val before = goalState.value ?: return
        goalState.compareAndSet(before,GoalMode.pause(before,reason))
    }
    fun pause(reason:String) { goalOwner = null; pauseNow(reason) }
    suspend fun flush() = gate.withLock { write() }
    suspend fun configure(value:GoalState?): Boolean = gate.withLock {
        if (owner != null || requiresReview()) return@withLock false
        loaded = true
        goalState.value = value
        write()
    }
    fun stop() {
        holdQueue = true; status.value = null
        pause("已停止，需手动恢复目标。")
        owner = null
    }
    fun releaseQueue() { if (!requiresReview()) holdQueue = false }
    suspend fun reset() = gate.withLock {
        goalState.value = null; current = null; issue.value = null; loaded = true
        write()
    }
    suspend fun acknowledge():Boolean = gate.withLock {
        if (owner != null) return@withLock false
        val prev = current
        current = null
        if (!write()) { current = prev; return@withLock false }
        issue.value = null; loaded = true; true
    }

    suspend fun begin(gen:Long, interactive:Boolean, checkpoint:Boolean) = gate.withLock {
        if (!live(gen)) throw CancellationException("Stopped")
        check(!requiresReview()) { "有未确认的工具操作，请先核实。" }
        owner = gen; storing = checkpoint; interruptedByNetwork = false; uncertain = false
        issue.value = null; status.value = null
        goalOwner = gen.takeIf { interactive && goalState.value?.status == "active" }
        initialProgress = goalState.value?.progress.orEmpty()
        initialEvidence = goalState.value?.evidence.orEmpty()
        seen.clear()
        if (initialEvidence.isNotBlank()) seen.add(initialEvidence.trim())
        serial = 0; turnId = UUID.randomUUID().toString()
        if (current != null || goalOwner != null) {
            current = null
            if (!write()) {
                owner = null; goalOwner = null; storing = false
                error("无法保存任务状态，本次未请求。")
            }
        }
    }

    suspend fun startCall(gen:Long) = gate.withLock {
        checkLive(gen)
        val old = current
        current = InterruptedCall(turnId,++serial,"model", resultRow = old?.resultRow.orEmpty())
        if (storing) check(write()) { "无法保存检查点，请检查存储空间。" }
    }

    fun network(gen: Long, text: String?) {
        if (!valid(gen)) return
        // A transient drop is not an immediate reason to stop a goal: the
        // transport and the bounded auto-retry ladder reconnect on their own.
        // Pausing here made task/goal mode fail on the very first dropped
        // stream while plain chat kept retrying. The flag only blocks
        // automatic continuation when a turn ends while still disconnected; a
        // final failure pauses the goal through failed().
        interruptedByNetwork = !text.isNullOrBlank()
        status.value = text
    }
    suspend fun report(gen:Long, args:JSONObject, title:String):ToolExecutionResult = gate.withLock {
        val before = goalState.value
        if (before == null || !active(gen)) return@withLock ToolExecutionResult("当前没有可更新的目标。",false,toolTitle=title)
        var next = try { GoalMode.update(before,args) } catch(e:IllegalArgumentException) {
            return@withLock ToolExecutionResult(e.message ?: "报告格式无效",false,toolTitle=title)
        }
        if (next.status == "active" && !seen.add(next.evidence.trim())) next = GoalMode.pause(before,"证据重复，已暂停。")
        if (!active(gen) || !goalState.compareAndSet(before,next)) return@withLock ToolExecutionResult("目标已暂停，忽略过期报告。",false,toolTitle=title)
        val ok = write()
        ToolExecutionResult(when {
            !ok -> "进展存储失败，请停止推进。"
            next.status == "active" -> "已记录本轮进展。请直接总结当前结果，不再调用工具；是否续跑由宿主决定。"
            else -> next.reason + " 请直接向用户说明，不要继续调用工具。"
        },ok,toolTitle=title)
    }
    suspend fun reserve(gen: Long, permitted: Boolean): GoalState? = gate.withLock {
        if (!active(gen)) return@withLock null
        val before = goalState.value ?: return@withLock null
        val next = if (permitted && !interruptedByNetwork && !holdQueue && saved.value) {
            GoalMode.afterReply(before,before.progress != initialProgress && before.evidence != initialEvidence)
        } else GoalMode.pause(before,"有新消息、后台工作或未完成事项，请手动继续。")
        if (!goalState.compareAndSet(before,next)) return@withLock null
        if (!write() || !active(gen)) return@withLock null
        initialProgress = next.progress; initialEvidence = next.evidence
        next
    }
    suspend fun finish(gen:Long, clean:Boolean) = gate.withLock {
        if (owner != gen) return@withLock
        if (goalOwner == gen) pauseNow(if(clean) "本轮已结束。" else "运行中止，需手动恢复。")
        val previous = current
        if (clean && issue.value == null && current?.unknownTool != true) current = null
        else if (issue.value == null && current != null) {
            issue.value = current; holdQueue = true
        }
        if (storing || goalOwner != null || goalState.value != null) {
            if (!storing) current = null
            val wasSaved = saved.value
            if (!write() && previous != null) issue.value = previous
            if (issue.value != null && (!storing || !wasSaved)) saved.value = false
        }
        storedSlots.clear()
        owner = null; goalOwner = null; storing = false; status.value = null
    }
    suspend fun stopPersist() = gate.withLock {
        if (owner != null) return@withLock
        val old = current
        storedSlots.clear()
        if (storing && old != null && (old.unknownTool || old.chars > 0)) {
            issue.value = old
        } else if (issue.value == null) current = null
        if (storing || goalState.value != null) write()
        storing = false
    }
    suspend fun failed(gen:Long, phase:String, text:String):InterruptedCall = gate.withLock {
        checkLive(gen)
        pause("连接或输出中断，请确认后继续。")
        val base = current ?: InterruptedCall(turnId,serial,phase)
        var next = base.copy(phase=phase,chars=text.length)
        var textOk = true
        // A mid-stream failure is the last opportunity to save this already-visible text.
        // No periodic checkpoint or early tool writes for users who left those off.
        if (!storing && text.isNotBlank() && real(session()) && phase == "partial") storing = true
        if (storing && text.isNotBlank()) try {
            val row = repo.saveRecoveryText(session(),base.row.ifBlank { null },text)
            next = next.copy(row=row)
        } catch (e:CancellationException) {throw e} catch (_: Exception) { textOk = false }
        current = next; issue.value = next; holdQueue = true
        if (storing) write()
        if (!textOk || !storing) saved.value = false
        next
    }

    suspend fun prepareTools(gen:Long, ids:List<String>, row:String?) = gate.withLock {
        checkLive(gen)
        if (!storing) return@withLock
        check(!row.isNullOrBlank() && ids.size in 1..64 && ids.distinct().size == ids.size && ids.all { it.length in 1..256 }) { "工具批次无法安全记录，已暂停。" }
        storedSlots.clear()
        current = InterruptedCall(turnId,serial,"tools",row=row,tools=ids.associateWith { "pending" })
        check(write()) { "操作前记录失败，未启动工具。" }
    }
    suspend fun claim(gen:Long, id:String) = gate.withLock {
        checkLive(gen)
        if (!storing) return@withLock
        val c = checkNotNull(current)
        check(!uncertain) { "有操作结果未核实，不能继续执行。" }
        check(c.tools[id] == "pending") { "工具已认领或未登记，不再执行。" }
        current = c.copy(tools=c.tools+(id to "running"))
        check(write()) { "认领状态未保存，已停止。" }
        checkLive(gen)
    }
    suspend fun uncertain(gen:Long, id:String) = gate.withLock {
        checkLive(gen)
        val c = checkNotNull(current)
        uncertain = true
        current = c.copy(tools=c.tools+(id to "unknown"))
        pause("工具执行结果不明，已停止推进。")
        write()
    }
    suspend fun commitSlot(gen:Long, id:String, slots:Array<List<AgentContentPart>?>, elapsed:Map<String,Long>) = gate.withLock {
        checkLive(gen)
        if (!storing) return@withLock
        val c = checkNotNull(current)
        val part = slots.filterNotNull().flatten().filterIsInstance<AgentContentPart.ToolResult>().singleOrNull { it.id == id } ?: error("工具回执不完整，需核实。")
        check(c.tools[id] in setOf("pending","running","unknown"))
        storedSlots[id] = part
        val results = c.tools.keys.mapNotNull { storedSlots[it] }
        val json = ChatPartsJson.toolResultPartsJson(results,elapsed)
        check(json.length < 450_000) { "结果较大，请人工检查原操作，勿重复执行。" }
        val row = c.resultRow.ifEmpty { repo.appendMessage(session(),"user",json).id }
        if (c.resultRow.isNotBlank()) repo.updateMessageParts(row,json)
        current = c.copy(resultRow=row,tools=c.tools+(id to when { c.tools[id] == "unknown" -> "unknown"; part.isError -> "error"; else -> "done" }))
        check(write()) { "工具结果引用未保存，请先核实操作。" }
    }
    suspend fun completeTools(gen:Long,parts:List<AgentContentPart>,elapsed:Map<String,Long>):String = gate.withLock {
        checkLive(gen)
        val c = checkNotNull(current)
        val results = parts.filterIsInstance<AgentContentPart.ToolResult>()
        check(c.resultRow.isNotBlank() && c.tools.size == results.size && c.tools.values.all { it == "done" || it == "error" }) { "存在未完成操作，需先核实。" }
        repo.updateMessageParts(c.resultRow,ChatPartsJson.toolResultPartsJson(results,elapsed))
        storedSlots.clear()
        current = c.copy(phase="results")
        check(write()) { "操作完成状态未保存，请先核实结果。" }
        c.resultRow
    }
    suspend fun storedPartial(gen:Long,text:String):String? = gate.withLock {
        checkLive(gen)
        if (!storing || text.isBlank()) return@withLock null
        val c = current ?: return@withLock null
        val id = repo.saveRecoveryText(session(), c.row.ifBlank { null },text)
        current = c.copy(chars=text.length,row=id)
        check(write()) { "检查点写入失败。" }
        id
    }
    suspend fun replySaved(gen:Long) = gate.withLock {
        checkLive(gen)
        current = null
        if (storing) check(write()) { "本轮记录未完成，请先核对历史。" }
    }
}
