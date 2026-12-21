package com.galiais.agent.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.*
import java.util.Locale

@Composable
internal fun BotBoardSheet(
    app: GaliaisApplication,
    data: BotSpace,
    room: BotRoom,
    action: BotAction,
    onDismiss: () -> Unit,
) {
    val manager = app.conversations.bots
    var filter by remember { mutableStateOf<BotBoardKind?>(null) }
    var hideResolved by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var currentHead by remember(room.cwd) { mutableStateOf<String?>(null) }
    LaunchedEffect(room.cwd) {
        currentHead = manager.gitHead(room.cwd)
    }
    val visible = remember(room.board, filter, hideResolved) {
        room.board.filter { item ->
            (filter == null || item.kind == filter) && (!hideResolved || !item.resolved)
        }
    }
    GaliaisSheet(onDismiss) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp).padding(top = 6.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("房间黑板", Modifier.weight(1f), style = SolTheme.typography.titleMedium, color = G.ink)
                CompactActionButton("新增条目", { adding = true }, primary = true, icon = GaliaisIcons.Add)
                SolIconButton(GaliaisIcons.Close, "关闭黑板", onDismiss, size = SolSize.Sm)
            }
            BotHint("未解决条目自动注入房间上下文，运行中可增改")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SolChip("全部", { filter = null }, selected = filter == null, role = Role.RadioButton)
                BotBoardKind.entries.forEach { kind ->
                    SolChip(kind.label, { filter = kind }, leadingIcon = kind.icon, selected = filter == kind, role = Role.RadioButton)
                }
                SolChip(if (hideResolved) "显示已解决" else "隐藏已解决", { hideResolved = !hideResolved },
                    selected = hideResolved, role = Role.Checkbox)
            }
            if (visible.isEmpty()) {
                BotWelcome("暂无黑板条目", "点击「新增条目」，或从 Bot 回复下方的建议一键采纳", GaliaisIcons.BookOpen)
            } else {
                visible.forEach { item ->
                    val stale = !item.resolved && !currentHead.isNullOrBlank() &&
                        !item.baseCommit.isNullOrBlank() && item.baseCommit != currentHead
                    BotBoardItemCard(
                        item = item,
                        stale = stale,
                        onToggle = { action { manager.toggleBoardResolved(data.env, room.id, item.id) } },
                        onDelete = { action { manager.deleteBoardItem(data.env, room.id, item.id) } },
                    )
                }
            }
        }
    }
    if (adding) {
        BotBoardAddDialog(
            onDismiss = { adding = false },
            onAdd = { kind, title, content ->
                manager.addBoardItem(data.env, room.id, BotBoardItem(
                    kind = kind, title = title, content = content, baseCommit = currentHead,
                ))
                adding = false
            },
        )
    }
}

@Composable
private fun BotBoardItemCard(
    item: BotBoardItem,
    stale: Boolean,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
) {
    CrispCard(verticalSpacing = 7.dp) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically) {
            SolBadge(item.kind.label, tone = item.kind.tone, leadingIcon = item.kind.icon)
            if (item.resolved) SolBadge("已解决")
            if (stale) SolBadge("代码已更新", tone = SolTone.Warning, leadingIcon = GaliaisIcons.AlertTriangle)
        }
        Text(item.title, style = SolTheme.typography.titleSmall, color = G.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(item.content, style = SolTheme.typography.bodyMedium, color = if (item.resolved) G.inkMuted else G.ink)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CompactActionButton(if (item.resolved) "重新打开" else "标记已解决", onToggle,
                icon = if (item.resolved) GaliaisIcons.Undo else GaliaisIcons.Check, ghost = true)
            Spacer(Modifier.weight(1f))
            SolIconButton(GaliaisIcons.Trash, "删除条目", onDelete, size = SolSize.Sm, tone = SolTone.Danger)
        }
    }
}

@Composable
private fun BotBoardAddDialog(
    onDismiss: () -> Unit,
    onAdd: suspend (BotBoardKind, String, String) -> Unit,
) {
    var kind by remember { mutableStateOf(BotBoardKind.DECISION) }
    var title by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    BotForm("新增黑板条目", "保存", onDismiss, {
        onAdd(kind, title.trim(), content.trim())
    }) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            BotBoardKind.entries.forEach { k ->
                SolChip(k.label, { kind = k }, leadingIcon = k.icon, selected = kind == k, role = Role.RadioButton)
            }
        }
        GaliaisTextField(title, { title = it }, Modifier.fillMaxWidth().testTag("bot-board-title"),
            singleLine = true, label = { Text("标题") }, placeholder = { Text("如 禁止修改公开接口") })
        GaliaisTextField(content, { content = it }, Modifier.fillMaxWidth().testTag("bot-board-content"),
            minLines = 2, maxLines = 5, label = { Text("内容") }, placeholder = { Text("写清结论、约束或验证依据") })
    }
}

@Composable
internal fun BotSteerDialog(
    stepName: String,
    onDismiss: () -> Unit,
    onSubmit: suspend (String) -> Unit,
) {
    var guidance by remember { mutableStateOf("") }
    BotForm("引导 $stepName", "发送", onDismiss, {
        onSubmit(guidance.trim())
    }) {
        BotHint("立即向正在回复的成员补充指令或纠正方向，不中断本轮其他成员。")
        GaliaisTextField(guidance, { guidance = it }, Modifier.fillMaxWidth().testTag("bot-steer-input"),
            minLines = 2, maxLines = 5, label = { Text("引导内容") }, placeholder = { Text("如 只检查错误处理路径，不要改动数据库") })
    }
}

@Composable
internal fun BotAutomationDialog(
    data: BotSpace,
    room: BotRoom,
    promptText: String,
    mode: BotMode,
    selected: List<String>,
    onDismiss: () -> Unit,
    onCreate: suspend (
        triggerKind: BotTriggerKind,
        minutes: Long,
        repeat: Boolean,
        dailyHour: Int,
        dailyMinute: Int,
        charging: Boolean,
        unmetered: Boolean,
        skipIfUnchanged: Boolean,
        maxDailyMicros: Long?,
    ) -> Unit,
) {
    var trigger by remember { mutableStateOf(BotTriggerKind.INTERVAL) }
    var minutes by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf(false) }
    var timeText by remember { mutableStateOf("09:00") }
    var showGuards by remember { mutableStateOf(false) }
    var charging by remember { mutableStateOf(false) }
    var unmetered by remember { mutableStateOf(false) }
    var skipUnchanged by remember { mutableStateOf(false) }
    var budgetUsd by remember { mutableStateOf("") }

    BotForm("定时任务", "创建", onDismiss, {
        val (h, m) = if (trigger == BotTriggerKind.DAILY_TIME) {
            val parts = timeText.trim().split(":", "：")
            require(parts.size == 2) { "请按 HH:MM 格式输入时间" }
            val hh = parts[0].toIntOrNull() ?: error("请输入有效小时")
            val mm = parts[1].toIntOrNull() ?: error("请输入有效分钟")
            require(hh in 0..23 && mm in 0..59) { "请输入有效时间" }
            hh to mm
        } else 9 to 0
        val mins = if (trigger == BotTriggerKind.INTERVAL) {
            minutes.trim().toLongOrNull() ?: error("请输入有效的分钟数")
        } else 60L
        val maxMicros = budgetUsd.trim().takeIf { it.isNotEmpty() }?.let { raw ->
            val v = raw.toDoubleOrNull()?.takeIf { it > 0.0 } ?: error("请输入有效的每日预算")
            (v * 1_000_000.0).toLong().coerceAtLeast(1L)
        }
        onCreate(trigger, mins, repeat, h, m, charging, unmetered, skipUnchanged, maxMicros)
    }) {
        BotHint(promptText.take(300))
        val names = runCatching { data.targets(room, promptText, selected).joinToString("、") { data.profile(it).name } }
        BotHint(names.getOrElse { it.message ?: "请核对成员" }, names.isFailure)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            BotTriggerKind.entries.forEach { k ->
                SolChip(k.label, { trigger = k }, selected = trigger == k, role = Role.RadioButton)
            }
        }
        BotHint(when (trigger) {
            BotTriggerKind.INTERVAL -> "支持应用后台系统定时唤醒，错过多次只补一次。可能产生模型费用。"
            BotTriggerKind.DAILY_TIME -> "每天在指定时间触发一次巡检。建议搭配「无新提交时跳过」避免空跑。"
            BotTriggerKind.GIT_COMMIT -> "监听该项目的 Git 新提交并自动触发审查，仅运行环境就绪时生效。"
        })
        when (trigger) {
            BotTriggerKind.INTERVAL -> {
                GaliaisTextField(minutes, { minutes = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("多少分钟后执行") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                SettingsToggleRow("按此间隔重复", "可在任务页暂停或删除。", repeat, { repeat = it })
            }
            BotTriggerKind.DAILY_TIME -> {
                GaliaisTextField(timeText, { timeText = it }, Modifier.fillMaxWidth().testTag("bot-daily-time"),
                    singleLine = true, label = { Text("每日时间") }, placeholder = { Text("09:00") })
            }
            BotTriggerKind.GIT_COMMIT -> {
                BotHint("监听仓库 · ${room.cwd}")
            }
        }
        CompactActionButton(
            if (showGuards) "收起条件与预算" else "高级条件与预算",
            { showGuards = !showGuards },
            icon = if (showGuards) GaliaisIcons.ChevronDown else GaliaisIcons.ChevronRight,
            ghost = true,
        )
        if (showGuards) {
            SettingsToggleRow("仅充电时执行", "未充电时暂缓系统定时触发。", charging, { charging = it })
            SettingsToggleRow("仅 Wi-Fi / 不计费网络", "移动网络下暂缓执行。", unmetered, { unmetered = it })
            SettingsToggleRow("无新提交时跳过", "Git HEAD 与上次一致时跳过，省去无效费用。", skipUnchanged, { skipUnchanged = it })
            GaliaisTextField(budgetUsd, { budgetUsd = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("每日预算上限 USD") }, placeholder = { Text("留空不限制，如 0.50") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
        }
    }
}

@Composable
internal fun BotWorktreeCard(
    app: GaliaisApplication,
    env: String,
    roundId: String,
    stepKey: String?,
    label: String,
    wt: BotWorktreeState,
    busy: Boolean,
    action: BotAction,
    modifier: Modifier = Modifier,
) {
    val manager = app.conversations.bots
    var showDiff by remember { mutableStateOf(false) }
    var verifying by remember { mutableStateOf(false) }
    var merging by remember { mutableStateOf(false) }
    var discarding by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    val verified = wt.verification?.let { it.matches(wt.previewId, it.squash, it.testFile) } == true

    CrispCard(modifier = modifier, verticalSpacing = 8.dp, background = G.surfaceElevated) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SolIcon(GaliaisIcons.GitBranch, null, Modifier.size(16.dp), G.accent)
            Text(label, Modifier.weight(1f), style = SolTheme.typography.titleSmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            when {
                wt.deliveredCommit != null -> SolBadge("已合并 ${wt.deliveredCommit.take(7)}", tone = SolTone.Success, leadingIcon = GaliaisIcons.Check)
                wt.discarded -> SolBadge("已丢弃", leadingIcon = GaliaisIcons.Trash)
                verified -> SolBadge("已验收", tone = SolTone.Success, leadingIcon = GaliaisIcons.ShieldCheck)
                else -> SolBadge("隔离工作树", tone = SolTone.Accent)
            }
        }
        BotCaption("${wt.branch} → ${wt.baseBranch} · ${wt.filesChanged.size} 文件 (+${wt.addedLines}/-${wt.removedLines})", lines = 2)
        wt.warning?.takeIf { it.isNotBlank() }?.let { BotHint(it, error = true) }
        wt.verification?.message?.takeIf { it.isNotBlank() && verified }?.let { BotCaption("验收 · $it", lines = 2) }
        if (wt.active) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (wt.diffText.isNotBlank()) {
                    CompactActionButton("查看 Diff", { showDiff = true }, icon = GaliaisIcons.FileDiff, ghost = true)
                }
                CompactActionButton("刷新变更", {
                    if (!working) {
                        working = true
                        action {
                            try { manager.refreshWorktree(env, roundId, stepKey) }
                            finally { working = false }
                        }
                    }
                }, icon = GaliaisIcons.Refresh, ghost = true, enabled = !working && !busy)
                CompactActionButton("验收", { verifying = true }, icon = GaliaisIcons.ShieldCheck,
                    primary = !verified, enabled = !working && !busy && !wt.previewId.isNullOrBlank())
                CompactActionButton("合并到分支", { merging = true }, icon = GaliaisIcons.Check,
                    primary = verified, enabled = !working && !busy && verified)
                CompactActionButton("丢弃", { discarding = true }, icon = GaliaisIcons.Trash,
                    danger = true, ghost = true, enabled = !working && !busy)
            }
        }
    }

    if (showDiff) {
        DiffOverviewSheet(turnDiff = wt.diffText, edits = emptyList(), cwd = wt.worktreePath, onDismiss = { showDiff = false })
    }
    if (verifying) {
        BotVerifyWorktreeDialog(
            title = "验收 $label",
            onDismiss = { verifying = false },
            onVerify = { squash, testFile ->
                val (_, msg) = manager.verifyWorktree(env, roundId, stepKey, squash = squash, testFile = testFile)
                verifying = false
                if (msg.isNotBlank()) app.conversations.notify(msg)
            },
        )
    }
    if (merging) {
        val squash = wt.verification?.squash ?: true
        GaliaisConfirmDialog(
            "合并隔离工作树",
            "将分支 ${wt.branch} 的变更合并至 ${wt.baseBranch}（${if (squash) "压缩提交" else "保留提交"}）。",
            "合并",
            onConfirm = {
                merging = false
                action {
                    val (_, msg) = manager.mergeWorktree(env, roundId, stepKey, squash = squash)
                    if (msg.isNotBlank()) app.conversations.notify(msg)
                }
            },
            onDismiss = { merging = false },
        )
    }
    if (discarding) {
        GaliaisConfirmDialog(
            "丢弃隔离工作树",
            "将删除工作树分支 ${wt.branch} 及其未合并改动，原仓库保持干净。",
            "丢弃",
            danger = true,
            onConfirm = {
                discarding = false
                action { manager.discardWorktree(env, roundId, stepKey) }
            },
            onDismiss = { discarding = false },
        )
    }
}

@Composable
private fun BotVerifyWorktreeDialog(
    title: String,
    onDismiss: () -> Unit,
    onVerify: suspend (Boolean, String) -> Unit,
) {
    var squash by remember { mutableStateOf(true) }
    var testFile by remember { mutableStateOf("") }
    BotForm(title, "开始验收", onDismiss, { onVerify(squash, testFile.trim()) }) {
        BotHint("验收会检查变更可合并性；填写测试脚本路径时将在信任项目中自动执行。")
        SettingsToggleRow("合并时压缩为单次提交", "关闭则保留工作树原有提交历史。", squash, { squash = it })
        GaliaisTextField(testFile, { testFile = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("验收脚本路径（可选）") }, placeholder = { Text("留空执行默认人工/变更校验") })
    }
}

@Composable
internal fun BotArenaComparisonCard(
    app: GaliaisApplication,
    data: BotSpace,
    task: BotRound,
    busy: Boolean,
    action: BotAction,
    modifier: Modifier = Modifier,
) {
    val candidates = remember(task.steps) { task.steps.filter { it.worktree != null } }
    if (candidates.isEmpty()) return
    CrispCard(modifier = modifier, verticalSpacing = 10.dp, background = G.surfaceElevated) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SolIcon(GaliaisIcons.Layers, null, Modifier.size(18.dp), G.accent)
            Text("方案竞技对比", Modifier.weight(1f), style = SolTheme.typography.titleSmall, color = G.ink)
            SolBadge("${candidates.size} 个隔离分支", tone = SolTone.Accent)
        }
        BotHint("各成员在独立工作树实现，对比 Diff 与测试后择优合并")
        candidates.forEach { step ->
            val wt = step.worktree ?: return@forEach
            val trace = step.trace
            val meta = buildList {
                formatBotDuration(trace?.durationMs ?: 0L)?.let(::add)
                formatBotCost(trace?.costMicros, trace?.estimated == true)?.let(::add)
            }.joinToString(" · ")
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                BotPortrait(data.profile(step.bot).avatar, 28.dp)
                Text(step.name, Modifier.weight(1f), style = SolTheme.typography.titleSmall, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (meta.isNotEmpty()) BotCaption(meta)
            }
            BotWorktreeCard(
                app = app,
                env = data.env,
                roundId = task.id,
                stepKey = step.stepKey,
                label = "${step.name} 的工作树",
                wt = wt,
                busy = busy,
                action = action,
            )
        }
    }
}
