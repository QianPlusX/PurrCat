package com.galiais.agent.ui

import com.galiais.agent.ui.ds.rememberSolClipboard

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.SolCopyAction
import kotlinx.coroutines.launch

private fun stamp(ms: Long) = if (ms == 0L) "暂无" else UiTimeFormat.formatMonthDayTime(ms)

@Composable
internal fun MaintenanceBoard(app: GaliaisApplication, cwd: String, openTicket: (String) -> Unit,
    openConversation: (ConversationKey) -> Unit) {
    val manager = app.conversations.maintenance
    val states by manager.plans.collectAsState()
    val running by manager.running.collectAsState()
    var draft by remember { mutableStateOf<MaintenancePlan?>(null) }
    var journal by remember { mutableStateOf(false) }
    var budget by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("持续维护", style = SolTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
        CompactActionButton("预算", onClick = { budget = true })
        CompactActionButton("执行记录", onClick = { journal = true })
        CompactActionButton("新建计划", primary = true, onClick = { draft = MaintenancePlan(target = cwd) })
    }
    if (states.isEmpty()) {
        CrispCard(padding = PaddingValues(14.dp), background = G.surfaceSubtle) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("定期巡检，异常时提醒", style = SolTheme.typography.titleSmall, color = G.ink)
                Text("可检查项目文件、文档链接、用量、插件和电脑连接。无需安装 Agent。关闭看板后仍会按条件执行。",
                    style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
        }
    }
    states.forEach { s ->
        key(s.plan.id) { PlanCard(app, s, s.plan.id in running, { draft = it }, openTicket) }
    }
    draft?.let { MaintenanceEditor(app, it, cwd) { draft = null } }
    if (budget) ProjectBudgetDialog(app, cwd) { budget = false }
    if (journal) ExecutionLog(app, openConversation) { journal = false }
}

@Composable
private fun PlanCard(app: GaliaisApplication, state: MaintenanceState, running: Boolean,
    edit: (MaintenancePlan) -> Unit, openTicket: (String) -> Unit) {
    val manager = app.conversations.maintenance
    val scope = rememberCoroutineScope()
    val p = state.plan
    var report by remember { mutableStateOf(false) }
    var links by remember(p.version) { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val tickets by app.superAgent.tickets.collectAsState()
    val ticket = tickets.firstOrNull { it.id == state.repairTicket }
    val wake = state.nextWake(System.currentTimeMillis())
    val due = when {
        wake == 0L -> "等待检查"
        wake >= p.expires -> "到期 ${stamp(p.expires)}"
        else -> "下次 ${stamp(wake)}"
    }
    CrispCard(padding = PaddingValues(13.dp), borderColor = if (state.failures > 0) G.warning.copy(alpha = .55f) else G.accent.copy(alpha = .25f)) {
        Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(p.title, style = SolTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
                TagPill(if (!state.enabled) "已暂停" else if (running) "正在检查" else p.intervalLabel,
                    fg = G.inkMuted, bg = G.surfaceSubtle)
            }
            if (p.kind == CheckKind.FILE || p.kind == CheckKind.LINKS)
                Text("${p.target} · ${p.branch}", style = SolTheme.typography.labelSmall, color = G.inkMuted)
            p.regression?.let {
                Text("回归测试 · ${it.file} · ${it.blob.take(12)}", style = SolTheme.typography.labelSmall, color = G.inkMuted)
            }
            if (p.noExpiry || p.options.window != null) {
                Text(listOfNotNull("有效期不限".takeIf { p.noExpiry }, p.options.window?.label).joinToString(" · "),
                    style = SolTheme.typography.labelSmall, color = G.inkMuted)
            }
            if (p.repairs > 0) Text(p.repairLabel, style = SolTheme.typography.labelSmall, color = G.inkMuted)
            if (state.enabled && state.githubRetryAt > 0L)
                Text("GitHub 将在 ${stamp(state.githubRetryAt)} 后随巡检重试",
                    style = SolTheme.typography.labelSmall, color = G.warning)
            Text(state.status, style = SolTheme.typography.bodySmall, color = if (state.failures > 0) G.warning else G.ink)
            if (state.enabled) Text("上次通过 ${stamp(state.lastPassed)} · $due",
                style = SolTheme.typography.labelSmall, color = G.inkMuted)
            if (ticket != null) {
                Text("修复工单 · ${ticket.stage.label}", style = SolTheme.typography.labelMedium, color = G.accent)
                if (ticket.stage == TicketStage.AWAITING_REVIEW)
                    CompactActionButton("验收修复", onClick = { openTicket(ticket.id) })
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                CompactActionButton("维护报告", onClick = { report = true })
                if (state.enabled) {
                    if (p.kind == CheckKind.LINKS && state.lastHead.isNotEmpty())
                        CompactActionButton("链接与反馈", onClick = { links = true })
                    CompactActionButton("立即检查", enabled = !running, onClick = { manager.runNow(p.id) })
                    CompactActionButton("暂停并撤权", onClick = { manager.pause(p.id) })
                } else {
                    CompactActionButton("编辑并启用", onClick = { edit(p) })
                    CompactActionButton("删除", danger = true, onClick = { deleting = true })
                }
            }
        }
    }
    if (report) MaintenanceReport(app, state) { report = false }
    if (links) key(state.revision) { MaintenanceLinksDialog(app, state) { links = false } }
    if (deleting) GaliaisConfirmDialog("删除计划和历史记录？", "已有工单和待核对的执行记录会保留。", "删除", danger = true,
        onConfirm = {
            deleting = false
            scope.launch { runCatching { manager.erase(p.id) }.onFailure { app.conversations.notify("删除失败，请核对计划状态") } }
        }, onDismiss = { deleting = false })
}

@Composable
private fun MaintenanceReport(app: GaliaisApplication, s: MaintenanceState, dismiss: () -> Unit) {
    val p = s.plan
    var history by remember { mutableStateOf<List<RunRecord>>(emptyList()) }
    LaunchedEffect(s.revision) {
        history = runCatching { app.conversations.maintenance.history(p.id) }.getOrDefault(emptyList())
    }
    val report = remember(s, history) {
        buildString {
            appendLine("${p.title} · 第 ${p.version} 版 · ${p.zone}")
            appendLine(p.policySummary())
            p.regression?.let { appendLine("回归测试 · ${it.file} · ${it.blob}") }
            appendLine("上次通过 ${stamp(s.lastPassed)}")
            if (s.missedSince != 0L) appendLine("漏检开始 ${stamp(s.missedSince)}")
            if (s.lastMissedMs >= 60_000) appendLine("上轮延迟 ${s.lastMissedMs / 60_000} 分钟")
            if (s.lastHead.isNotEmpty()) appendLine("最近提交 ${s.lastHead.take(12)}")
            s.findings.forEach {
                appendLine("${if (it.active) "待处理" else "已解除"} · ${it.code} · ${it.count} 次 · 复发 ${it.recurrences} 次")
            }
            for (r in history) {
                appendLine()
                appendLine("${stamp(r.at)} · ${r.source} · 第 ${r.version} 版")
                appendLine("${r.message} ${r.head.take(9)}".trim())
            }
        }.trim()
    }
    GaliaisAlertDialog(title = "维护报告", onDismissRequest = dismiss, confirmText = "关闭", dismissText = null,
        onConfirm = dismiss) {
        val clipboard = rememberSolClipboard()
        SolCopyAction("复制报告", targetKey = report) {
            clipboard.write("维护报告", report)
        }
        Text(report, style = SolTheme.typography.bodySmall, color = G.ink)
    }
}

@Composable
private fun ExecutionLog(app: GaliaisApplication, open: (ConversationKey) -> Unit, dismiss: () -> Unit) {
    val manager = app.conversations.maintenance
    var records by remember { mutableStateOf<List<OperationRecord>>(emptyList()) }
    var ack by remember { mutableStateOf<OperationRecord?>(null) }
    val scope = rememberCoroutineScope()
    var feedback by remember { mutableStateOf("") }
    suspend fun refresh() { runCatching { manager.journal() }.onSuccess { records = it }.onFailure { feedback = "读取记录失败" } }
    LaunchedEffect(Unit) { refresh() }
    GaliaisAlertDialog(title = "执行记录", onDismissRequest = dismiss, confirmText = "关闭", dismissText = null,
        onConfirm = dismiss) {
        if (records.isEmpty()) Text("暂无模型执行记录", style = SolTheme.typography.bodyMedium, color = G.inkMuted)
        if (feedback.isNotEmpty()) Text(feedback, color = G.warning)
        CompactActionButton("刷新", onClick = { scope.launch { refresh() } })
        records.forEach { r ->
            val label = when (r.status) {
                "done" -> "已完成"
                "sent" -> "执行中"
                "notSent" -> "未发送"
                "acknowledged" -> "已人工核对"
                else -> "结果待核对"
            }
            val price = r.costMicros?.let { (if (r.estimated) "估算 " else "") + "${it / 1e6} 美元" } ?: "费用待核算"
            Hairline()
            Text("${stamp(r.started)} · ${r.role} · ${r.engine}", style = SolTheme.typography.labelMedium, color = G.ink)
            Text("$label · $price", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (r.session.isNotEmpty()) CompactActionButton("查看会话", onClick = { open(ConversationKey(EngineKind.of(r.engine), r.session)) })
                if (r.status == "unknown") CompactActionButton("人工核对", onClick = { ack = r })
            }
        }
    }
    ack?.let { record ->
        GaliaisConfirmDialog("确认执行已停止？", "请先核对会话和实际结果。确认后解除资源占用，不会重发操作。", "已核对",
            onConfirm = {
                ack = null
                scope.launch {
                    runCatching { manager.acknowledge(record) }.onFailure { feedback = it.message.orEmpty() }
                    refresh()
                }
            }, onDismiss = { ack = null })
    }
}
