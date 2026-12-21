package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.DependencyGate
import com.galiais.agent.engine.FileDiff
import com.galiais.agent.engine.TicketStage
import com.galiais.agent.engine.WorkTicket
import com.galiais.agent.engine.splitMultiFileDiff
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun TicketDeliveryHost(app: GaliaisApplication, ticketId: String, onDismiss: () -> Unit) {
    val tickets by app.superAgent.tickets.collectAsState()
    val busy by app.superAgent.busyTickets.collectAsState()
    val runtime by app.runtime.snapshot.collectAsState()
    val settings by app.settings.state.collectAsState()
    val scope = rememberCoroutineScope()
    val ticket = tickets.firstOrNull { it.id == ticketId && it.stage == TicketStage.AWAITING_REVIEW }
    var loading by remember(ticketId) { mutableStateOf(true) }
    var showDiff by remember(ticketId) { mutableStateOf(false) }
    var askTrust by remember(ticketId) { mutableStateOf(false) }
    LaunchedEffect(ticketId, ticket != null, runtime.ready) {
        if (ticket == null) {
            onDismiss()
        } else if (runtime.ready) {
            loading = true
            try { app.superAgent.refreshTicketDiff(ticketId) } finally { loading = false }
        }
    }
    if (ticket == null) return
    TicketDeliveryDialog(
        ticket = ticket, busy = ticketId in busy || loading, ready = runtime.ready,
        testsRequiredDownstream = tickets.any {
            it.active && !it.cancelled && it.dependencyGate == DependencyGate.VERIFIED && ticket.id in it.dependsOnTicketIds
        },
        onDismiss = onDismiss,
        onShowDiff = { showDiff = true },
        onCheck = { preview, squash, file ->
            if (file.isNotBlank() && !settings.claudeAlwaysTrust && ticket.repoCwd !in settings.trustedProjects) {
                askTrust = true
            } else {
                scope.launch { app.superAgent.verifyTicket(ticketId, preview, squash, file) }
            }
        },
        onRefresh = {
            scope.launch {
                loading = true
                try { app.superAgent.refreshTicketDiff(ticketId) } finally { loading = false }
            }
        },
        onInspect = { scope.launch { app.superAgent.inspectTicket(ticketId) } },
        onDeliver = { squash, id ->
            scope.launch { app.superAgent.mergeTicket(ticketId, squash, id) }
        },
    )
    if (showDiff) {
        val parsed by rememberBackgroundValue(emptyList<FileDiff>(), ticket.diffText) { splitMultiFileDiff(ticket.diffText) }
        DiffOverviewSheet(turnDiff = if (parsed.isEmpty()) ticket.diffText else null,
            edits = parsed, cwd = ticket.worktreePath, onDismiss = { showDiff = false })
    }
    if (askTrust) {
        GaliaisConfirmDialog(
            title = "信任此项目？",
            message = "测试会执行项目代码，可能访问网络。信任后，Claude 也可加载项目配置和钩子。\n\n" + ticket.repoCwd,
            confirmText = "信任项目",
            onConfirm = { app.settings.trust(ticket.repoCwd); askTrust = false },
            onDismiss = { askTrust = false },
        )
    }
}

@Composable
internal fun TicketEvidence(ticket: WorkTicket) {
    val report = ticket.verification ?: return
    val delivered = ticket.deliveredCommit != null
    val valid = report.ruleFile == ticket.ruleFile && report.regression == ticket.repair?.regression &&
        report.matches(ticket.previewId, report.squash, report.testFile,
        if (delivered) report.checkedAt else System.currentTimeMillis())
    val status = when {
        ticket.deliveryPending -> "合并结果待核对"
        delivered && !valid -> "已交付，验收记录不完整"
        delivered && report.manual -> "已人工验收"
        !delivered && !valid && report.verificationId == null && !report.hasEvidence -> "测试未通过"
        !delivered && !valid -> "上次记录已失效"
        report.manual -> "待人工验收 · 未运行测试"
        report.ruleFile.isNotBlank() -> "维护检查通过"
        else -> "所选测试通过"
    }
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(status, style = SolTheme.typography.labelMedium,
            color = if (valid && (delivered || !report.manual)) G.success else G.warning)
        if (!report.manual) {
            Text(listOfNotNull(report.toolchain, report.ruleFile.ifEmpty { report.testFile }).joinToString(" · "),
                style = SolTheme.typography.labelSmall, color = G.inkMuted)
            Text("通过 ${report.passed}/${report.tests} · 失败 ${report.failed} · 跳过 ${report.skipped}" +
                (report.exitCode?.let { " · 退出码 $it" } ?: ""),
                style = SolTheme.typography.labelSmall, color = G.inkMuted)
        }
        Text("目标 ${report.targetHead.take(9)} · 集成 ${report.integrationTree.take(9)}",
            style = SolTheme.typography.labelSmall, color = G.inkMuted)
        ticket.deliveredCommit?.let {
            Text("已交付 ${it.take(12)}", style = SolTheme.typography.labelSmall, color = G.success)
        }
    }
}

@Composable
internal fun TicketDeliveryDialog(
    ticket: WorkTicket,
    testsRequiredDownstream: Boolean,
    busy: Boolean,
    ready: Boolean,
    onDismiss: () -> Unit,
    onShowDiff: () -> Unit,
    onCheck: (String, Boolean, String) -> Unit,
    onRefresh: () -> Unit,
    onInspect: () -> Unit,
    onDeliver: (Boolean, String?) -> Unit,
) {
    val report = ticket.verification
    var squash by remember(ticket.id) { mutableStateOf(report?.squash ?: true) }
    var file by remember(ticket.id) { mutableStateOf(report?.testFile.orEmpty()) }
    var now by remember(report) { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(report) {
        if (report?.verificationId != null) {
            delay((report.expiresAt - System.currentTimeMillis()).coerceAtLeast(0))
            now = System.currentTimeMillis()
        }
    }
    val approved = report?.ruleFile == ticket.ruleFile && report.regression == ticket.repair?.regression &&
        report.matches(ticket.previewId, squash, file.trim(), now) == true
    val canAct = ready && !busy && ticket.reviewStatus != WorkTicket.REVIEW_RUNNING
    val pending = ticket.deliveryPending
    val label = when {
        !ready -> "运行环境未就绪"
        busy && pending -> "正在核对合并…"
        busy && file.isNotBlank() -> "正在核对测试…"
        busy -> "正在核对变更…"
        pending -> "核对合并结果"
        !ticket.isolated -> "确认完成"
        ticket.previewId == null -> "刷新变更"
        approved && report.manual -> "人工验收并合并"
        approved -> "确认合并"
        ticket.repair?.regression != null -> "重新运行测试"
        ticket.ruleFile.isNotEmpty() -> "重新检查文件"
        file.isBlank() -> "生成集成版本"
        else -> "运行所选测试"
    }
    GaliaisAlertDialog(
        title = if (ticket.isolated) "验收工单" else "确认工单完成",
        onDismissRequest = onDismiss, confirmText = label, confirmEnabled = canAct, dismissText = "关闭",
        onConfirm = {
            when {
                pending -> onInspect()
                !ticket.isolated -> onDeliver(true, null)
                ticket.previewId == null -> onRefresh()
                approved -> onDeliver(squash, report.verificationId)
                else -> onCheck(ticket.previewId, squash, file.trim())
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
            Text(ticket.title, style = SolTheme.typography.titleSmall, color = G.ink)
            if (ticket.isolated) {
                Text("${ticket.repoRoot} · ${ticket.baseBranch}", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
            if (!pending && ticket.diffText.isNotBlank()) {
                CompactActionButton(text = "查看变更 · ${ticket.filesChanged.size} 个文件", onClick = onShowDiff)
            }
            ticket.diffWarning?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.warning) }
            if (ticket.reviewStatus == WorkTicket.REVIEW_CHANGES_REQUESTED) {
                Text("审查建议返工，请先核对意见", style = SolTheme.typography.bodySmall, color = G.warning)
            }
            if (ticket.isolated && !pending) {
                if (ticket.ruleFile.isNotEmpty()) {
                    Text("必检文件 · ${ticket.ruleFile}", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    ticket.repair?.regression?.let {
                        Text("固定测试 · ${it.file} · ${it.tests} 项 · ${it.blob.take(12)}",
                            style = SolTheme.typography.bodySmall, color = G.inkMuted)
                    }
                } else {
                    SegmentedPillBar(options = listOf(true to "压缩单提交", false to "保留提交历史"),
                        selected = squash, onSelect = { if (!busy) squash = it }, compact = true)
                    GaliaisTextField(
                        value = file, onValueChange = { if (!busy) file = it.take(512) },
                        label = { Text("Node 测试文件，可留空") },
                        singleLine = true, shape = D.fieldShape, colors = galiaisTextFieldColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val blocked = file.isBlank() && testsRequiredDownstream
                    val hint = when {
                        blocked -> "下游工单要求实测通过，人工验收后仍会等待。"
                        file.isBlank() -> "留空仅生成集成版本，需人工确认修改。"
                        else -> "填写目标分支中的相对路径。测试会执行项目代码，可能联网。限时 60 秒。"
                    }
                    Text(hint, style = SolTheme.typography.bodySmall, color = if (blocked) G.warning else G.inkMuted)
                }
            }
            TicketEvidence(ticket)
            ticket.error?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.danger) }
            if (ticket.isolated && !pending && ticket.previewId != null && !busy) {
                CompactActionButton(text = "刷新变更", enabled = ready, onClick = onRefresh)
            }
        }
    }
}
