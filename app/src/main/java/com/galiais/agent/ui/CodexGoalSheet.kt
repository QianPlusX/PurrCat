package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.CodexGoal
import com.galiais.agent.engine.CodexGoalState
import com.galiais.agent.engine.CodexGoalStatus
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationRepository
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.CODEX_PERSISTENT
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.reasoningEfforts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun codexGoalArgument(engine: EngineKind, input: String): String? {
    if (!engine.isCodexFamily) return null
    val trimmed = input.trim()
    val text = if (trimmed.startsWith('／')) "/" + trimmed.substring(1) else trimmed
    if (!text.startsWith("/goal", ignoreCase = true) || text.length > 5 && !text[5].isWhitespace()) return null
    return text.drop(5).trim()
}

internal enum class GoalAction { EDIT, PAUSE, RESUME, CLEAR, SET }

internal fun goalAction(argument: String): GoalAction = when (argument.lowercase()) {
    "", "edit" -> GoalAction.EDIT
    "pause" -> GoalAction.PAUSE
    "resume" -> GoalAction.RESUME
    "clear" -> GoalAction.CLEAR
    else -> GoalAction.SET
}

internal val CodexGoalStatus.label get() = when (this) {
    CodexGoalStatus.ACTIVE -> "持续推进中"
    CodexGoalStatus.PAUSED -> "已暂停"
    CodexGoalStatus.BLOCKED -> "遇到阻碍"
    CodexGoalStatus.USAGE_LIMITED -> "额度受限"
    CodexGoalStatus.BUDGET_LIMITED -> "预算已用尽"
    CodexGoalStatus.COMPLETE -> "已完成"
    CodexGoalStatus.UNKNOWN -> "状态未知"
}

internal val CodexGoalState.label: String
    get() = if (needsResume) "待恢复" else goal?.status?.label.orEmpty()

@Composable
private fun GoalProgress(goal: CodexGoal, state: CodexGoalState) {
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(state.label, style = SolTheme.typography.titleSmall, color = G.ink)
            val seconds = goal.timeUsedSeconds
            val elapsed = when {
                seconds >= 3600 -> "${seconds / 3600} 小时 ${seconds / 60 % 60} 分"
                seconds >= 60 -> "${seconds / 60} 分 ${seconds % 60} 秒"
                else -> "$seconds 秒"
            }
            val budget = goal.tokenBudget
            val usage = if (budget == null) "${goal.tokensUsed}" else "${goal.tokensUsed} / $budget"
            Text("$usage Token · $elapsed", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            if (budget != null) GaliaisProgressBar(
                modifier = Modifier.fillMaxWidth(), thin = false,
                progress = (goal.tokensUsed.toFloat() / budget).coerceIn(0f, 1f),
            )
            val hint = when (goal.status) {
                CodexGoalStatus.ACTIVE -> if (state.needsResume) "会话已断开，点击继续可恢复目标。" else "暂停续跑后，当前轮仍会完成。"
                CodexGoalStatus.BLOCKED -> "查看最近的回复，解决阻碍后继续。"
                CodexGoalStatus.USAGE_LIMITED -> "额度恢复后可继续。"
                CodexGoalStatus.BUDGET_LIMITED -> "提高预算或移除上限后可继续。"
                CodexGoalStatus.UNKNOWN -> "请刷新状态或检查 Codex 版本。"
                else -> null
            }
            if (hint != null) Text(hint, style = SolTheme.typography.bodySmall, color = G.inkMuted)
        }
    }
}

@Composable
internal fun CodexGoalSheet(
    repo: ConversationRepository,
    key: ConversationKey,
    state: CodexGoalState,
    argument: String,
    model: ModelOption?,
    effort: String?,
    onSubmitted: () -> Unit,
    onDismiss: () -> Unit,
) {
    val engine = repo.codexFor(key.engine)
    val scope = rememberCoroutineScope()
    val goal = state.goal
    val action = goalAction(argument)
    val efforts = model?.reasoningEfforts().orEmpty()
    val staleEffort = effort == CODEX_PERSISTENT && CODEX_PERSISTENT !in efforts
    // Untouched fields follow the server. Progress updates must never erase a local edit.
    var editedText by remember(key, argument) { mutableStateOf(argument.takeIf { action == GoalAction.SET }) }
    var editedBudget by remember(key) { mutableStateOf<String?>(null) }
    var confirming by remember(key, goal?.createdAt, goal?.objective) { mutableStateOf(false) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var refreshing by remember(key) { mutableStateOf(false) }
    var applying by remember(key) { mutableStateOf(false) }
    var handled by remember(key, argument) { mutableStateOf(false) }
    val text = editedText ?: goal?.objective.orEmpty()
    val budgetInput = editedBudget ?: goal?.tokenBudget?.toString().orEmpty()
    val budget = budgetInput.toLongOrNull()
    val invalid = budgetInput.isNotEmpty() &&
        (budget == null || budget <= 0L || budgetInput.any { it !in '0'..'9' })
    val exhausted = budget != null && budget <= (goal?.tokensUsed ?: 0L)
    val changed = goal == null || text.trim() != goal.objective || budget != goal.tokenBudget
    val active = goal?.status == CodexGoalStatus.ACTIVE && !state.needsResume
    val enabled = !state.saving && !refreshing && !applying
    val ready = state.revision > 0 && state.readError == null
    val latestSubmitted by rememberUpdatedState(onSubmitted)
    fun apply(change: suspend () -> Unit) {
        if (applying) return
        applying = true
        error = null
        repo.launchOperation("更新持续模式失败") {
            try {
                change()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                error = failure.message?.take(180) ?: "更新失败，请重试"
            } finally {
                applying = false
            }
        }
    }
    fun start(updateObjective: Boolean) = apply {
        engine.setGoal(key, CodexGoalStatus.ACTIVE, text.takeIf { updateObjective }, budget)
        val actual = repo.state(key)?.codexGoal?.goal
        check(actual?.objective == text.trim()) { "目标已变更，请刷新确认" }
        if (actual.status == CodexGoalStatus.ACTIVE || actual.status == CodexGoalStatus.COMPLETE) {
            latestSubmitted()
        } else error = actual.status.label
    }
    // Consume a control command once, only after reading this thread's goal.
    LaunchedEffect(key, argument, ready, enabled) {
        if (handled || !ready || !enabled) return@LaunchedEffect
        handled = true
        when {
            action == GoalAction.SET || action == GoalAction.EDIT -> Unit
            goal == null -> error = "当前没有任务目标"
            action == GoalAction.CLEAR -> confirming = true
            action == GoalAction.PAUSE && goal.status == CodexGoalStatus.PAUSED -> latestSubmitted()
            action == GoalAction.PAUSE && goal.status != CodexGoalStatus.ACTIVE -> error = "目标未在运行"
            action == GoalAction.PAUSE -> apply {
                engine.setGoal(key, CodexGoalStatus.PAUSED)
                latestSubmitted()
            }
            active -> latestSubmitted()
            exhausted -> error = "请提高预算或移除上限后继续"
            else -> start(false)
        }
    }
    GaliaisSheetScaffold(
        title = "持续模式",
        onDismiss = { if (!state.saving && !applying) onDismiss() },
        subtitle = if (goal == null) "Codex 会自动接续多轮任务，直至目标完成、暂停或受限。" else null,
        headerAction = {
            CompactActionButton(
                "刷新", icon = GaliaisIcons.Refresh, ghost = true, enabled = enabled,
                onClick = {
                    refreshing = true
                    error = null
                    scope.launch {
                        try { engine.refreshGoal(key) } finally { refreshing = false }
                    }
                },
            )
        },
    ) {
        if (state.saving || refreshing || !ready && state.readError == null) GaliaisProgressBar()
        state.readError?.let { Text("读取失败：$it", color = G.warning, style = SolTheme.typography.bodySmall) }
        if (goal != null) GoalProgress(goal, state)
        SectionLabel("任务目标")
        GaliaisTextField(
            value = text, onValueChange = { editedText = it; error = null },
            modifier = Modifier.fillMaxWidth().testTag("codex-goal-objective"),
            placeholder = { Text("描述任务和完成条件") }, minLines = 2, maxLines = 5, enabled = enabled,
        )
        SectionLabel("Token 总预算")
        GaliaisTextField(
            value = budgetInput, onValueChange = { editedBudget = it.trim(); error = null },
            modifier = Modifier.fillMaxWidth().testTag("codex-goal-budget"),
            placeholder = { Text("留空不限") }, enabled = enabled, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            isError = invalid || exhausted,
        )
        val hint = when {
            invalid -> "请输入有效的正整数"
            exhausted -> "预算须高于已用的 ${goal?.tokensUsed ?: 0} Token"
            goal?.tokenBudget != null && budget == null -> "保存后将移除预算上限"
            else -> "按轮结算，最后一轮可能超出预算。"
        }
        Text(hint, color = if (invalid || exhausted) G.warning else G.inkMuted, style = SolTheme.typography.bodySmall)
        if (CODEX_PERSISTENT in efforts || staleEffort) {
            AgentOptionChips(
                title = "会话推理强度", icon = GaliaisIcons.Lightbulb,
                options = listOf(null to "默认") + efforts.map { it to effortLabel(it) },
                selected = effort, enabled = enabled, compact = true,
                onSelect = { next -> if (next != effort) apply { repo.changeEffort(key, next) } },
            )
            Text(
                if (staleEffort) "未获取到持续推理支持，请刷新模型或切换档位"
                else "持续推理使用 Codex Persistent。所有档位均可按目标续跑。",
                style = SolTheme.typography.bodySmall, color = if (staleEffort) G.warning else G.inkMuted,
            )
        }
        error?.let { Text(it, color = G.warning, style = SolTheme.typography.bodySmall) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val label = when {
                goal == null -> "开始"
                active -> "保存修改"
                goal.status == CodexGoalStatus.COMPLETE -> "重新启动"
                changed -> "保存并继续"
                else -> "继续"
            }
            if (!active || changed) PrimaryPillButton(
                label, icon = GaliaisIcons.Play,
                enabled = enabled && ready && text.isNotBlank() && !invalid && !exhausted && !staleEffort,
                onClick = { start(changed) },
            )
            if (goal?.status == CodexGoalStatus.ACTIVE) SecondaryPillButton(
                "暂停续跑", enabled = enabled, icon = GaliaisIcons.Pause,
                onClick = { apply { engine.setGoal(key, CodexGoalStatus.PAUSED) } },
            )
            if (goal != null) SecondaryPillButton(
                "清除目标", enabled = enabled, danger = true, onClick = { confirming = true },
            )
        }
    }
    if (confirming) GaliaisConfirmDialog(
        title = "清除目标？", message = "将停止自动续跑并移除目标和用量记录，保留聊天内容。当前轮仍会完成。",
        confirmText = "清除目标", danger = true, confirmEnabled = enabled,
        onDismiss = { confirming = false },
        onConfirm = {
            confirming = false
            apply {
                engine.clearGoal(key)
                editedText = null
                editedBudget = null
                if (action == GoalAction.CLEAR) latestSubmitted()
            }
        },
    )
}
