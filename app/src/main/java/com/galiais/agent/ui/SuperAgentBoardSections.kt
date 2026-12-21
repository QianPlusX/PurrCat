package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolSpacing
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.DependencyGate
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.PlannedSubtask
import com.galiais.agent.engine.PlanningUiState
import com.galiais.agent.engine.RoleRouteConfig
import com.galiais.agent.engine.SettingsState
import com.galiais.agent.engine.TicketStage
import com.galiais.agent.engine.WorkTicket
import com.galiais.agent.engine.WorkspaceGitProbe
import com.galiais.agent.ui.ds.SolActionStrip
import com.galiais.agent.ui.ds.SolSingleLineText
import com.galiais.agent.engine.dispatchOrder
import com.galiais.agent.engine.waitsFor
import com.galiais.agent.engine.reviewStatusLabel
import com.galiais.agent.engine.roleDisplayName

internal data class DraftTicketSpec(
    val title: String = "",
    val task: String = "",
    val role: String = RoleRouteConfig.ROLE_WORKER,
)

@Composable
internal fun reviewStatusColors(status: String?) = when (status) {
    WorkTicket.REVIEW_APPROVED -> G.success to G.successTint
    WorkTicket.REVIEW_CHANGES_REQUESTED -> G.warning to G.warningTint
    WorkTicket.REVIEW_RUNNING -> G.accent to G.accentContainer
    WorkTicket.REVIEW_FAILED -> G.danger to G.dangerTint
    else -> G.inkMuted to G.surfaceSubtle
}

@Composable
internal fun WorkspaceDispatchControls(
    settings: SettingsState,
    targetCwd: String,
    onSelectCwd: (String) -> Unit,
    gitProbe: WorkspaceGitProbe?,
    probingGit: Boolean,
    isolateWorktree: Boolean,
    onToggleIsolate: (Boolean) -> Unit,
    autoReview: Boolean,
    onToggleAutoReview: (Boolean) -> Unit,
    onOpenGitWorkbench: () -> Unit,
) {
    val reviewerName = resolveSuperAgentEngineLabel(
        settings.roleRoutes[RoleRouteConfig.ROLE_REVIEWER]?.engineId ?: "codex",
        settings,
    )
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(D.space(SolSpacing.Md))) {
        if (settings.projects.size > 1) {
            SolActionStrip(wrap = true) {
                settings.projects.forEach { proj ->
                    SelectableChip(
                        text = projectDisplayName(proj),
                        selected = targetCwd == proj,
                        onClick = { onSelectCwd(proj) },
                    )
                }
            }
        }
        CrispCard(padding = PaddingValues(12.dp), background = G.surfaceSubtle, verticalSpacing = SolSpacing.Sm) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(projectDisplayName(targetCwd), style = SolTheme.typography.labelMedium, color = G.ink, fontWeight = FontWeight.SemiBold)
                    Text(targetCwd, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                val isolationDisabled = gitProbe?.isolationDefinitelyUnsupported == true
                when {
                    probingGit -> TagPill("检测 Git…", fg = G.inkMuted, bg = G.surface)
                    gitProbe == null -> Unit
                    gitProbe.probeStatus == WorkspaceGitProbe.STATUS_UNKNOWN -> TagPill("状态待复核", fg = G.warning, bg = G.warningTint)
                    isolationDisabled -> TagPill("非隔离模式", fg = G.inkMuted, bg = G.surface)
                    gitProbe.dirty -> TagPill("${gitProbe.branch.ifBlank { "Git" }} · ${gitProbe.dirtyCount} 处未提交", fg = G.warning, bg = G.warningTint)
                    else -> TagPill("${gitProbe.branch.ifBlank { "Git" }} · 可隔离并行", fg = G.success, bg = G.successTint)
                }
            }
            if (gitProbe != null && gitProbe.reason.isNotBlank()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        gitProbe.reason,
                        style = SolTheme.typography.bodySmall,
                        color = if (gitProbe.dirty || gitProbe.probeStatus == WorkspaceGitProbe.STATUS_UNKNOWN) G.warning else G.inkMuted,
                        modifier = Modifier.weight(1f),
                    )
                    if (gitProbe.isRepo && gitProbe.dirty) {
                        CompactActionButton(text = "Git 处理", tonal = true, onClick = onOpenGitWorkbench)
                    }
                }
            }
            Hairline()
            val isolationUnsupported = gitProbe?.isolationDefinitelyUnsupported == true
            SettingsToggleRow(
                title = "独立 Git Worktree 隔离",
                subtitle = when {
                    isolationUnsupported -> "当前目录不支持 Worktree 隔离，将在原目录执行"
                    gitProbe?.probeStatus == WorkspaceGitProbe.STATUS_UNKNOWN -> "已保留隔离设置，派发工单时自动校验 Git 仓库"
                    else -> "独立分支与目录运行，验收后再合并回主分支"
                },
                checked = isolateWorktree && !isolationUnsupported,
                enabled = !isolationUnsupported,
                onCheckedChange = onToggleIsolate,
            )
            Hairline()
            SettingsToggleRow(
                title = "完成后自动交叉审查",
                subtitle = "工匠完成后自动由 $reviewerName 审查 Diff 并给出结论",
                checked = autoReview,
                onCheckedChange = onToggleAutoReview,
            )
        }
    }
}

@Composable
internal fun SuperAgentPlanTabContent(
    settings: SettingsState,
    runtimeReady: Boolean,
    targetCwd: String,
    goalDraft: String,
    onGoalChange: (String) -> Unit,
    planning: PlanningUiState,
    editableTasks: List<PlannedSubtask>,
    onUpdateTask: (Int, PlannedSubtask) -> Unit,
    onStartPlan: () -> Unit,
    onCancelPlan: () -> Unit,
    onClearPlan: () -> Unit,
    onSelectPlanCwd: (String) -> Unit,
    onOpenConversation: (ConversationKey) -> Unit,
    onDispatchPlanned: () -> Unit,
) {
    val orchName = resolveSuperAgentEngineLabel(
        settings.roleRoutes[RoleRouteConfig.ROLE_ORCHESTRATOR]?.engineId ?: "codex",
        settings,
    )
    CrispCard(padding = PaddingValues(13.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("自动拆分任务", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                TagPill("总控 · $orchName", fg = G.accent, bg = G.accentContainer)
            }
            Text(
                "输入目标，由总控只读分析并拆解为子工单，确认后派发",
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
            if (goalDraft.isBlank() && planning.plan == null && !planning.running) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "并行开发模块" to "分析当前项目结构，将核心功能与测试拆分为 2~3 个互不冲突的并行子任务完成并验证。",
                        "重构与审查" to "排查当前仓库的主要技术债与边界缺陷，拆分为独立修复工单并补充单元测试。",
                        "文档与用例补齐" to "梳理主要模块接口，并行补齐缺失的单元测试与关键说明文档。",
                    ).forEach { (label, prompt) ->
                        SelectableChip(text = label, selected = false, onClick = { onGoalChange(prompt) })
                    }
                }
            }
            GaliaisTextField(
                value = goalDraft,
                onValueChange = onGoalChange,
                label = { Text("描述要完成的完整目标") },
                placeholder = { Text("如实现用户登录与令牌刷新，补充接口单测与错误处理") },
                minLines = 3,
                maxLines = 6,
                enabled = !planning.running,
                shape = D.fieldShape,
                colors = galiaisTextFieldColors(),
                modifier = Modifier.fillMaxWidth(),
            )
            if (planning.running) {
                GaliaisProgressBar(thin = false, progress = null)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PulsingDot(G.accent, size = 6.dp)
                    Text(
                        "正在由 $orchName 只读分析项目并拆解子工单…",
                        style = SolTheme.typography.bodySmall,
                        color = G.accent,
                        modifier = Modifier.weight(1f),
                    )
                    CompactActionButton(text = "取消", danger = true, onClick = onCancelPlan)
                }
            } else {
                PrimaryPillButton(
                    text = if (planning.plan != null) "重新拆解方案" else "由总控拆解子任务",
                    enabled = runtimeReady && targetCwd.isNotBlank() && goalDraft.isNotBlank(),
                    onClick = onStartPlan,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            planning.error?.let { err ->
                Text(err, style = SolTheme.typography.bodySmall, color = G.danger)
            }
        }
    }

    val plan = planning.plan
    if (plan != null && editableTasks.isNotEmpty()) {
        val normTarget = targetCwd.trim().trimEnd('/').ifEmpty { "/" }
        val normPlanCwd = plan.repoCwd.trim().trimEnd('/').ifEmpty { "/" }
        val cwdMismatch = normTarget != normPlanCwd
        val dependencyError = runCatching { editableTasks.dispatchOrder() }.exceptionOrNull()?.message
        CrispCard(
            padding = PaddingValues(13.dp),
            borderColor = if (cwdMismatch || dependencyError != null) G.warning.copy(alpha = 0.55f) else G.accent.copy(alpha = 0.35f),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    SolSingleLineText(
                        text = "规划方案 · ${editableTasks.count { it.enabled }}/${editableTasks.size} 项已选",
                        style = SolTheme.typography.titleSmall,
                        color = G.ink,
                        fontWeight = FontWeight.SemiBold,
                        tabularNumbers = true,
                    )
                    SolActionStrip(spacing = 6.dp) {
                        plan.plannerConversation?.let { conv ->
                            CompactActionButton(text = "规划会话", onClick = { onOpenConversation(conv) })
                        }
                        CompactActionButton(text = "清空", ghost = true, onClick = onClearPlan)
                    }
                }
                if (plan.summary.isNotBlank()) {
                    Text(plan.summary, style = SolTheme.typography.bodySmall, color = G.inkMuted)
                }
                if (cwdMismatch) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "该方案基于目录 ${projectDisplayName(plan.repoCwd)} 生成，与当前选择目录不一致",
                            style = SolTheme.typography.bodySmall,
                            color = G.warning,
                            modifier = Modifier.weight(1f),
                        )
                        CompactActionButton(text = "切回规划目录", tonal = true, onClick = { onSelectPlanCwd(plan.repoCwd) })
                    }
                }
                if (dependencyError != null) {
                    Text(
                        dependencyError,
                        style = SolTheme.typography.bodySmall,
                        color = G.warning,
                    )
                }
            }
        }

        editableTasks.forEachIndexed { idx, subtask ->
            CrispCard(padding = PaddingValues(12.dp), background = if (subtask.enabled) G.surface else G.surfaceSubtle) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("子任务 #${idx + 1}", style = SolTheme.typography.labelMedium, color = G.inkMuted, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.weight(1f))
                        SelectableChip(
                            text = if (subtask.enabled) "已纳入" else "已跳过",
                            selected = subtask.enabled,
                            onClick = { onUpdateTask(idx, subtask.copy(enabled = !subtask.enabled)) },
                        )
                    }
                    if (subtask.dependsOnIndices.isNotEmpty()) {
                        Text("依赖 " + subtask.dependsOnIndices.joinToString("、") { "#${it + 1}" },
                            style = SolTheme.typography.labelSmall, color = G.accent)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            DependencyGate.entries.forEach { gate ->
                                SelectableChip(text = gate.label, selected = gate == subtask.dependencyGate,
                                    onClick = { onUpdateTask(idx, subtask.copy(dependencyGate = gate)) })
                            }
                        }
                    }
                    if (subtask.enabled) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(
                                RoleRouteConfig.ROLE_WORKER to "实现工匠",
                                RoleRouteConfig.ROLE_REVIEWER to "代码审查",
                            ).forEach { (roleId, label) ->
                                val engId = settings.roleRoutes[roleId]?.engineId ?: "codex"
                                SelectableChip(
                                    text = "$label · ${resolveSuperAgentEngineLabel(engId, settings)}",
                                    selected = subtask.role == roleId,
                                    onClick = { onUpdateTask(idx, subtask.copy(role = roleId)) },
                                )
                            }
                        }
                        GaliaisTextField(
                            value = subtask.title,
                            onValueChange = { onUpdateTask(idx, subtask.copy(title = it)) },
                            label = { Text("标题") },
                            singleLine = true,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        GaliaisTextField(
                            value = subtask.task,
                            onValueChange = { onUpdateTask(idx, subtask.copy(task = it)) },
                            label = { Text("任务详情") },
                            minLines = 2,
                            maxLines = 4,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    } else {
                        Text(subtask.title, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }

        val selectedCount = editableTasks.count { it.enabled && it.task.isNotBlank() }
        PrimaryPillButton(
            text = "确认派发 $selectedCount 个子工单",
            enabled = runtimeReady && selectedCount > 0 && !cwdMismatch && dependencyError == null,
            onClick = onDispatchPlanned,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
internal fun SuperAgentTicketCard(
    ticket: WorkTicket,
    allTickets: List<WorkTicket>,
    settings: SettingsState,
    childState: ConversationState?,
    busy: Boolean,
    runtimeReady: Boolean,
    onOpenConversation: (ConversationKey) -> Unit,
    onInspectDiff: () -> Unit,
    onTriggerReview: () -> Unit,
    onRequestRevise: (initialFeedback: String) -> Unit,
    onRequestMerge: () -> Unit,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onDiscard: () -> Unit,
    onRemove: () -> Unit,
) {
    val (fg, bg) = when (ticket.stage) {
        TicketStage.AWAITING_ANSWER -> G.warning to G.warningTint
        TicketStage.AWAITING_REVIEW -> G.success to G.successTint
        TicketStage.BLOCKED_FAILED -> G.danger to G.dangerTint
        TicketStage.WORKING -> G.accent to G.accentContainer
        TicketStage.MERGED -> G.success to G.successTint
        else -> G.inkMuted to G.surfaceSubtle
    }
    val waiting = remember(ticket, allTickets) {
        allTickets.filter { it.id in ticket.dependsOnTicketIds && ticket.waitsFor(it) }
    }
    val reviewBusy = ticket.reviewStatus == WorkTicket.REVIEW_RUNNING
    var expandReview by remember(ticket.id, ticket.reviewStatus) { mutableStateOf(ticket.reviewStatus == WorkTicket.REVIEW_CHANGES_REQUESTED) }

    CrispCard(padding = PaddingValues(13.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val stageLabel = when {
                    ticket.deliveryPending -> "待核对"
                    ticket.cancelled && ticket.active -> "已停止"
                    !ticket.isolated && ticket.stage == TicketStage.MERGED -> "已完成"
                    ticket.stage == TicketStage.QUEUED && waiting.isNotEmpty() -> "等待前置工单"
                    else -> ticket.stage.label
                }
                TagPill(stageLabel, fg = fg, bg = bg)
                TagPill(
                    "${roleDisplayName(ticket.role)} · ${resolveSuperAgentEngineLabel(ticket.engineId, settings)}",
                    fg = G.inkMuted,
                    bg = G.surfaceSubtle,
                )
                if (ticket.isolated && ticket.branch != null) {
                    Text(
                        ticket.branch.removePrefix("galiais/"),
                        style = SolTextRole.CodeCaption.style(),
                        color = G.inkSubtle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = androidx.compose.ui.text.style.TextAlign.End,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
            }
            Text(ticket.title, style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)

            if (ticket.stage == TicketStage.QUEUED && waiting.isNotEmpty()) {
                Text(
                    when (ticket.dependencyGate) {
                        DependencyGate.VERIFIED -> "等待实测通过"
                        DependencyGate.DELIVERED -> "等待交付"
                        DependencyGate.FAILURE -> "等待失败结果"
                        else -> "等待完成"
                    } + " · " + waiting.joinToString("、") { it.title },
                    style = SolTheme.typography.labelSmall,
                    color = G.accent,
                )
            }
            if (ticket.stage == TicketStage.WORKING) {
                val live = childState?.focusText?.takeIf { it.isNotBlank() } ?: "正在执行工单任务…"
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    PulsingDot(G.accent, size = 6.dp)
                    Text(live, style = SolTheme.typography.bodySmall, color = G.accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (ticket.summary.isNotBlank()) {
                Text(ticket.summary, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 3, overflow = TextOverflow.Ellipsis)
            }
            if (!ticket.error.isNullOrBlank()) {
                Text(ticket.error, style = SolTheme.typography.bodySmall, color = G.danger)
            }
            ticket.diffWarning?.let { Text(it, style = SolTheme.typography.bodySmall, color = G.warning) }
            if (ticket.filesChanged.isNotEmpty() || ticket.addedLines > 0 || ticket.removedLines > 0) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("已改 ${ticket.filesChanged.size} 文件", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                    Text("+${ticket.addedLines}", style = SolTextRole.Code.style(), fontWeight = FontWeight.SemiBold, color = G.success)
                    Text("-${ticket.removedLines}", style = SolTextRole.Code.style(), fontWeight = FontWeight.SemiBold, color = G.danger)
                }
            }

            TicketEvidence(ticket)

            // 交叉代码审查结论卡
            if (!ticket.reviewStatus.isNullOrBlank()) {
                val (rFg, rBg) = reviewStatusColors(ticket.reviewStatus)
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = D.shape(10.dp),
                    color = rBg.copy(alpha = if (G.dark) 0.45f else 0.72f),
                    border = BorderStroke(D.borderWidth, rFg.copy(alpha = 0.3f)),
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (reviewBusy) PulsingDot(rFg, size = 6.dp)
                            Text(
                                if (ticket.reviewerConversation?.engine?.id == ticket.engineId) {
                                    "同引擎复核 · " + reviewStatusLabel(ticket.reviewStatus)
                                } else reviewStatusLabel(ticket.reviewStatus),
                                style = SolTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = rFg,
                                modifier = Modifier.weight(1f),
                            )
                            ticket.reviewerConversation?.let { rConv ->
                                CompactActionButton(text = "审查会话", onClick = { onOpenConversation(rConv) })
                            }
                            if (!ticket.reviewSummary.isNullOrBlank() && ticket.reviewSummary.length > 100) {
                                CompactActionButton(
                                    text = if (expandReview) "收起" else "展开",
                                    ghost = true,
                                    onClick = { expandReview = !expandReview },
                                )
                            }
                        }
                        if (!ticket.reviewSummary.isNullOrBlank()) {
                            Text(
                                ticket.reviewSummary,
                                style = SolTheme.typography.bodySmall,
                                color = G.ink,
                                maxLines = if (expandReview) 20 else 3,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ticket.childConversation?.let { child ->
                    CompactActionButton(text = "打开会话", onClick = { onOpenConversation(child) })
                }
                if (ticket.stage == TicketStage.AWAITING_REVIEW || ticket.diffText.isNotBlank()) {
                    CompactActionButton(text = "查看变更", enabled = !busy && !ticket.deliveryPending, tonal = true, onClick = onInspectDiff)
                }
                if (ticket.deliveryPending) {
                    CompactActionButton(text = "核对合并结果", enabled = !busy && runtimeReady, onClick = onRequestMerge)
                } else if (ticket.stage == TicketStage.AWAITING_REVIEW) {
                    CompactActionButton(
                        text = if (reviewBusy) "审查中…" else if (ticket.reviewStatus != null) "重新审查" else "交叉审查",
                        enabled = !busy && !reviewBusy && runtimeReady,
                        onClick = onTriggerReview,
                    )
                    val suggestFix = ticket.reviewStatus == WorkTicket.REVIEW_CHANGES_REQUESTED && !ticket.reviewSummary.isNullOrBlank()
                    TagPill(
                        text = if (suggestFix) "按意见返工" else "要求返工",
                        fg = if (suggestFix) G.warning else G.accent,
                        bg = if (suggestFix) G.warningTint else G.accentContainer,
                        onClick = if (!busy && !reviewBusy && runtimeReady) ({
                            onRequestRevise(if (suggestFix) ticket.reviewSummary.orEmpty() else "")
                        }) else null,
                    )
                    TagPill(
                        text = if (busy || reviewBusy) "处理中…" else if (ticket.isolated) "验收与合并" else "标记完成",
                        fg = G.success,
                        bg = G.successTint,
                        onClick = if (!busy && !reviewBusy && runtimeReady) onRequestMerge else null,
                    )
                }
                if (ticket.stage in setOf(TicketStage.WORKING, TicketStage.QUEUED, TicketStage.AWAITING_ANSWER)) {
                    TagPill(if (busy) "处理中…" else "中断", fg = G.danger, bg = G.dangerTint, onClick = if (!busy) onCancel else null)
                }
                if (ticket.stage == TicketStage.BLOCKED_FAILED) {
                    TagPill("重试", fg = G.accent, bg = G.accentContainer, onClick = if (!busy && runtimeReady) onRetry else null)
                    CompactActionButton(
                        text = "追加指令",
                        enabled = !busy && runtimeReady,
                        onClick = { onRequestRevise("") },
                    )
                }
                if (ticket.active && !ticket.deliveryPending) {
                    TagPill("丢弃", fg = G.danger, bg = G.dangerTint, onClick = if (!busy && runtimeReady) onDiscard else null)
                } else if (!ticket.active) {
                    TagPill(
                        if (ticket.cleanupPending) "清理并移除" else "清除记录",
                        fg = G.inkMuted,
                        bg = G.surfaceSubtle,
                        onClick = if (!busy && runtimeReady) onRemove else null,
                    )
                }
            }
        }
    }
}
