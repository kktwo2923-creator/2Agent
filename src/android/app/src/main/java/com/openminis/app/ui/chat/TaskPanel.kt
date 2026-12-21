package com.openminis.app.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Flag
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private fun label(s:GoalState) = when(s.status) {
    "done" -> "模型报告已达成"
    "paused" -> "目标已暂停"
    else -> "目标进行中"
}

/** The strip above the composer is only for a currently running goal.
 * Paused/done goals stay saved in GoalSheet (open from chat menu) but do not
 * leave a permanent bar after the turn/goal has ended. */
internal fun activeTaskGoal(goal: GoalState?): GoalState? = goal?.takeIf { it.status == "active" }

/** The menu row says what the goal is doing without opening the sheet first. */
internal fun goalMenuLabel(goal: GoalState?): String = when (goal?.status) {
    "active" -> "目标模式 · 进行中 ${goal.used}/${goal.limit}"
    "paused" -> "目标模式 · 已暂停"
    "done" -> "目标模式 · 已达成"
    else -> "目标模式"
}

@Composable internal fun TaskStrip(vm: ChatViewModel, open: () -> Unit) {
    val state by vm.taskControl.goal.collectAsState()
    val pending by vm.taskControl.interrupted.collectAsState()
    val working by vm.isStreaming.collectAsState()
    val status by vm.taskControl.status.collectAsState()
    val saved by vm.taskControl.saved.collectAsState()
    val goal = activeTaskGoal(state)
    val issue = pending
    if (vm.isHelper || goal == null && issue == null && status == null && saved) return
    Surface(Modifier.fillMaxWidth().padding(bottom=6.dp),shape=RoundedCornerShape(18.dp), color=MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(horizontal=12.dp,vertical=6.dp)) {
            if (goal != null) Row(Modifier.fillMaxWidth().clickable(onClick=open).heightIn(min=46.dp), verticalAlignment=Alignment.CenterVertically) {
                Icon(Icons.Outlined.Flag,null,Modifier.size(19.dp),tint=ChatFinish.accent())
                Spacer(Modifier.width(9.dp))
                Column(Modifier.weight(1f)) {
                    Text("${label(goal)} · 额外 ${goal.used}/${goal.limit} 轮",style=MaterialTheme.typography.labelMedium,color=ChatFinish.accent())
                    Text(goal.target,maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
                    if (goal.progress.isNotBlank()) Text(
                        goal.progress,
                        maxLines=1,
                        overflow=TextOverflow.Ellipsis,
                        style=MaterialTheme.typography.bodySmall,
                        color=MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(onClick={ vm.pauseChatGoal() }) { Text("暂停") }
            }
            if (status != null || issue != null) Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Text(status ?: issue?.text.orEmpty(),Modifier.weight(1f),style=MaterialTheme.typography.bodySmall)
                if (working) TextButton(onClick={ vm.cancelStream(keepBackground=true) }) { Text("停止") }
                else if (issue != null) TextButton(onClick={vm.recoveryDialog.value=true}) { Text(if (issue?.unknownTool==true) "核实" else "恢复") }
            }
            if (!saved) Text("当前进度未确认落盘，请保留本页。",color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable internal fun GoalSheet(vm: ChatViewModel, dismiss: () -> Unit) {
    val state by vm.taskControl.goal.collectAsState()
    val pending by vm.taskControl.interrupted.collectAsState()
    val streaming by vm.isStreaming.collectAsState()
    val compact by vm.isCompacting.collectAsState()
    val ready by vm.sessionLoadedState.collectAsState()
    val goal = state
    val hasDraft = vm.inputText.collectAsState().value.isNotBlank() || vm.attachments.collectAsState().value.isNotEmpty()
    val busy = streaming || compact || !ready
    var target by remember(vm,goal?.target) { mutableStateOf(goal?.target.orEmpty()) }
    var criteria by remember(vm,goal?.criteria) { mutableStateOf(goal?.criteria.orEmpty()) }
    var limit by remember(vm,goal?.limit) { mutableIntStateOf(goal?.limit ?: 2) }
    var remove by remember { mutableStateOf(false) }
    val same = target.trim()==goal?.target && criteria.trim()==goal?.criteria
    val exhausted = goal != null && same && goal.used >= limit && goal.used > 0
    val canStart = !busy && target.isNotBlank() && pending == null && !exhausted && !(same && goal?.status=="done")
    fun save(now:Boolean) {
        val next = if (same) goal!!.copy(limit=limit,status="active",reason="") else GoalMode.create(target,criteria,limit)
        vm.setChatGoal(next,now); dismiss()
    }
    AlertDialog(onDismissRequest=dismiss,icon={Icon(Icons.Outlined.Flag,null,tint=ChatFinish.accent())},title={Text("目标模式")}, text={
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(10.dp)) {
            if (goal != null) {
                Surface(shape=RoundedCornerShape(12.dp), color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement=Arrangement.spacedBy(4.dp)) {
                        Text("${label(goal)} · 已续跑 ${goal.used}/${goal.limit}",color=ChatFinish.accent(),style=MaterialTheme.typography.labelMedium)
                        Text(goal.target,style=MaterialTheme.typography.bodyMedium)
                        if (goal.criteria.isNotBlank()) Text("验收条件：${goal.criteria}",style=MaterialTheme.typography.bodySmall)
                        if (goal.plan.isNotBlank()) {
                            Text("计划",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(goal.plan,style=MaterialTheme.typography.bodySmall)
                        }
                        if (goal.progress.isNotBlank()) Text("进展：${goal.progress}",style=MaterialTheme.typography.bodySmall)
                        if (goal.evidence.isNotBlank()) Text("依据：${goal.evidence}",style=MaterialTheme.typography.bodySmall)
                        if (goal.reason.isNotBlank()) Text(goal.reason,style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
            OutlinedTextField(target,{target=it.take(1000)},enabled=!busy,label={Text("要达成什么？")},minLines=2,maxLines=6)
            OutlinedTextField(criteria,{criteria=it.take(600)},enabled=!busy,label={Text("验收条件（选填）")},maxLines=4)
            Text("最多额外续跑 $limit 轮" + if (limit == 0) "（仅跟踪）" else "")
            Slider(value=limit.toFloat(),onValueChange={limit=(it+.5f).toInt().coerceIn(0,10)},enabled=!busy,valueRange=0f..10f,steps=9)
            Text("目标模式会由助手自动规划步骤、持续推进并汇报进展；断网时仅对确认未发出的请求有限重连。已送达或状态不明、重连失败、达到上限、无新证据、等待确认或停止时暂停，重启后需手动恢复。每次续跑可能产生多次模型与工具用量。",style=MaterialTheme.typography.bodySmall)
            if (goal != null && !same) Text("修改目标或验收条件会新建目标，旧进展和额度将重置。")
            if (pending!=null) Text("请先处理待恢复的请求。",color=MaterialTheme.colorScheme.error)
            if (exhausted) Text("次数已用尽。请提高上限，或结束本目标。",color=MaterialTheme.colorScheme.error)
            if (hasDraft) Text("已保留草稿，启用后请自行发送。")
            if (canStart && !hasDraft) TextButton(onClick={ save(false) }) { Text("仅启用，下次发送时生效") }
            if (goal != null && !busy) TextButton(onClick={ if(remove){vm.setChatGoal(null);dismiss()} else remove=true }) {
                Text(if (remove) "确认清除目标与进展" else "清除目标",color=MaterialTheme.colorScheme.error)
            }
        }
    }, confirmButton={
        if (busy && goal?.status=="active") TextButton(onClick={vm.pauseChatGoal();dismiss()}) { Text("暂停任务") }
        else Button(enabled=canStart,onClick={ save(!hasDraft) }) { Text(if (hasDraft) "启用" else if(same) "恢复并发送" else "开始并发送") }
    }, dismissButton={ TextButton(onClick=dismiss) { Text("关闭") } })
}

@Composable internal fun TaskRecoveryDialog(vm:ChatViewModel) {
    val issue by vm.taskControl.interrupted.collectAsState()
    val show by vm.recoveryDialog.collectAsState()
    val saving by vm.taskControl.saved.collectAsState()
    val running by vm.isStreaming.collectAsState()
    val item = issue ?: return
    if (!show || running) return
    var regen by remember(item) { mutableStateOf(false) }
    val close = { vm.recoveryDialog.value = false }
    AlertDialog(onDismissRequest=close,title={Text(if (item.unknownTool) "核实工具结果" else if (regen) "确认重新生成？" else "恢复任务")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text(item.text)
            if (item.unknownTool) {
                Text("有 ${item.tools.size} 项操作记录。请先检查实际状态。确认只解除待核实标记，不会自动发起请求或执行操作。")
            } else {
                Text(if (regen) "保留原文，发起新请求从头撰写答案，可能产生额外用量。请先核实可能重复的操作。" else
                    "继续生成会带上已有对话并发起新的请求，不是断点续传，可能产生额外用量。目标保持暂停。")
                if (saving) Text("已保存当前检查点。",style=MaterialTheme.typography.bodySmall)
                if (!regen && item.chars>0) TextButton(onClick={regen=true}) { Text("重新生成…") }
                if (!regen) TextButton(onClick={vm.confirmRecovery(false,true)}) { Text("保留消息，不继续") }
            }
        }
    },confirmButton={TextButton(onClick={vm.confirmRecovery(regen,item.unknownTool)}) {
        Text(when {item.unknownTool -> "我已核实";regen->"确认重新生成";item.phase=="unsent"->"重试";else->"继续生成"})
    }},dismissButton={TextButton(onClick=close){Text("取消")}})
}
