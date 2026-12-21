package com.galiais.agent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.*
import java.util.Locale

internal val BotMode.symbol: ImageVector
    get() = when (this) {
        BotMode.PARALLEL -> GaliaisIcons.SplitHorizontal
        BotMode.RELAY -> GaliaisIcons.GitBranch
        BotMode.PANEL -> GaliaisIcons.Sparkles
        BotMode.DEBATE -> GaliaisIcons.SwapHoriz
        BotMode.ARENA -> GaliaisIcons.Layers
        BotMode.VOTE -> GaliaisIcons.CheckCircle
        BotMode.ADVERSARIAL -> GaliaisIcons.ShieldCheck
    }

internal val BotBoardKind.tone: SolTone
    get() = when (this) {
        BotBoardKind.DECISION -> SolTone.Success
        BotBoardKind.CONSTRAINT -> SolTone.Danger
        BotBoardKind.FACT -> SolTone.Accent
        BotBoardKind.TODO -> SolTone.Warning
        BotBoardKind.QUESTION -> SolTone.Neutral
    }

internal val BotBoardKind.icon: ImageVector
    get() = when (this) {
        BotBoardKind.DECISION -> GaliaisIcons.CheckCircle
        BotBoardKind.CONSTRAINT -> GaliaisIcons.ShieldCheck
        BotBoardKind.FACT -> GaliaisIcons.Info
        BotBoardKind.TODO -> GaliaisIcons.ListCheck
        BotBoardKind.QUESTION -> GaliaisIcons.Lightbulb
    }

internal fun formatBotCost(micros: Long?, estimated: Boolean = false): String? {
    val v = micros?.takeIf { it > 0L } ?: return null
    val prefix = if (estimated) "~" else ""
    return when {
        v < 1_000L -> "${prefix}<$0.001"
        v < 100_000L -> String.format(Locale.US, "%s$%.3f", prefix, v / 1_000_000.0)
        else -> String.format(Locale.US, "%s$%.2f", prefix, v / 1_000_000.0)
    }
}

internal fun formatBotDuration(ms: Long): String? {
    if (ms <= 0L) return null
    val sec = ms / 1000L
    return when {
        ms < 1000L -> "${ms}ms"
        sec < 60L -> String.format(Locale.US, "%.1fs", ms / 1000.0)
        else -> "${sec / 60}m ${sec % 60}s"
    }
}

internal fun formatBotRoutineBadge(task: BotRoutine): String = when {
    task.due == null -> "已暂停"
    task.triggerKind == BotTriggerKind.GIT_COMMIT -> "提交触发"
    task.triggerKind == BotTriggerKind.DAILY_TIME -> String.format(Locale.US, "每日 %02d:%02d", task.dailyHour, task.dailyMinute)
    task.repeat -> "每 ${task.minutes} 分钟"
    else -> "单次"
}

@Composable
internal fun BotApprovalBadge(room: BotRoom) {
    val full = BotApproval.FULL_ACCESS in room.memberApprovals.values
    SolBadge(room.accessLabel, tone = if (full) SolTone.Warning else SolTone.Accent,
        leadingIcon = if (full) GaliaisIcons.AlertTriangle else GaliaisIcons.ShieldCheck)
}

@Composable
internal fun BotPolicyBadge(policy: BotWorkspacePolicy) {
    when (policy) {
        BotWorkspacePolicy.ISOLATED_WORKTREE -> SolBadge("隔离工作树", tone = SolTone.Accent, leadingIcon = GaliaisIcons.GitBranch)
        BotWorkspacePolicy.DIRECT_WORKSPACE -> SolBadge("直接编辑", tone = SolTone.Warning, leadingIcon = GaliaisIcons.FilePen)
        BotWorkspacePolicy.READ_ONLY -> SolBadge("只读讨论", leadingIcon = GaliaisIcons.Eye)
    }
}

@Composable
internal fun BotCaption(text: String, modifier: Modifier = Modifier, lines: Int = 1) {
    Text(text, modifier, style = SolTheme.typography.bodySmall, color = G.inkMuted,
        maxLines = lines, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun BotPortraits(data: BotSpace, members: List<String>, size: Dp = 30.dp) {
    Row(horizontalArrangement = Arrangement.spacedBy(-(size * .20f)), verticalAlignment = Alignment.CenterVertically) {
        members.take(3).forEach { id ->
            Box(Modifier.background(G.surface, CircleShape).padding(1.dp)) {
                BotPortrait(data.profile(id).avatar, size)
            }
        }
    }
}

@Composable
internal fun BotRouteLabel(engine: String, model: String?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        AgentAppIcon(EngineKind.of(engine), 16.dp, Modifier.clearAndSetSemantics { })
        BotCaption("${EngineKind.of(engine).label} · ${model ?: "默认模型"}")
    }
}

@Composable
internal fun BotRoundStatus(task: BotRound, pending: Set<ConversationKey>) {
    when {
        task.steps.any { it.phase.active && it.key in pending } ->
            SolBadge("待处理", tone = SolTone.Warning, leadingIcon = GaliaisIcons.Bell)
        task.active -> SolBadge(if (task.steps.all { it.phase == BotPhase.QUEUED }) "排队中" else "进行中",
            tone = SolTone.Accent, leadingIcon = GaliaisIcons.Activity)
        task.completed -> SolBadge("已完成", tone = SolTone.Success, leadingIcon = GaliaisIcons.Check)
        task.steps.any { it.phase == BotPhase.INTERRUPTED } -> SolBadge("需核对", tone = SolTone.Warning)
        task.steps.any { it.phase == BotPhase.FAILED } -> SolBadge("未完成", tone = SolTone.Danger)
        else -> SolBadge("已停止", leadingIcon = GaliaisIcons.Stop)
    }
}

@Composable
internal fun BotRoundProgress(task: BotRound) {
    val count = remember(task) { task.steps.count { it.phase == BotPhase.DONE } }
    val skipped = remember(task) { task.steps.count { it.phase == BotPhase.SKIPPED } }
    val settled = count + skipped
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SolIcon(task.mode.symbol, null, Modifier.size(16.dp), G.accent)
        BotCaption(if (task.steps.size == 1) task.steps.first().name else task.mode.label, Modifier.weight(1f, fill = false))
        SolLinearProgress(settled.toFloat() / task.steps.size.coerceAtLeast(1), Modifier.weight(1f).height(4.dp),
            trackColor = G.surfaceFilled, color = if (task.completed) G.success else G.accent)
        val suffix = if (skipped > 0) " · $skipped 跳过" else ""
        BotCaption("$count/${task.steps.size} 已完成$suffix")
    }
}

@Composable
internal fun BotTraceSummaryBar(trace: BotStepTrace) {
    if (!trace.hasActivity) return
    var expanded by remember(trace) { mutableStateOf(false) }
    val hasDetails = trace.editedPaths.isNotEmpty() || trace.commandHighlights.isNotEmpty()
    val parts = remember(trace) {
        buildList {
            if (trace.filesRead > 0) add("读 ${trace.filesRead}")
            if (trace.filesEdited > 0) {
                val delta = if (trace.addedLines > 0 || trace.removedLines > 0) " +${trace.addedLines}/-${trace.removedLines}" else ""
                add("改 ${trace.filesEdited}$delta")
            }
            if (trace.commandsRun > 0) add("命令 ${trace.commandsRun}")
            formatBotDuration(trace.durationMs)?.let(::add)
            formatBotCost(trace.costMicros, trace.estimated)?.let(::add)
        }
    }
    if (parts.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth().then(if (hasDetails) Modifier.clickable { expanded = !expanded } else Modifier),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            SolIcon(GaliaisIcons.Activity, null, Modifier.size(13.dp), G.inkMuted)
            BotCaption(parts.joinToString(" · "), Modifier.weight(1f), lines = 2)
            if (hasDetails) {
                SolIcon(if (expanded) GaliaisIcons.ChevronDown else GaliaisIcons.ChevronRight, null, Modifier.size(12.dp), G.inkMuted)
            }
        }
        if (expanded && hasDetails) {
            Column(Modifier.padding(start = 18.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                trace.editedPaths.forEach { path -> BotCaption("修改 · $path", lines = 1) }
                trace.commandHighlights.forEach { cmd -> BotCaption("命令 · $cmd", lines = 1) }
            }
        }
    }
}

@Composable
internal fun BotWelcome(title: String, detail: String, icon: ImageVector, actions: @Composable () -> Unit = {}) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(56.dp).background(G.accentContainer, CircleShape), contentAlignment = Alignment.Center) {
            SolIcon(icon, null, Modifier.size(28.dp), G.onAccentContainer)
        }
        Text(title, style = SolTheme.typography.titleMedium, color = G.ink)
        Text(detail, style = SolTheme.typography.bodySmall, color = G.inkMuted,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        actions()
    }
}
