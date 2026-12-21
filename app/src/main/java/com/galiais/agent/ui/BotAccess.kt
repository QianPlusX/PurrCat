package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ds.*

internal val BotRoom.accessLabel: String
    get() = when (val choice = members.map(::approvalFor).distinct().singleOrNull()) {
        null -> "成员策略"
        BotApproval.DEFAULT -> effectivePolicy.label
        BotApproval.GUARDIAN -> "Guardian"
        BotApproval.ACCEPT_EDITS -> "自动编辑"
        else -> choice.label
    }

internal fun BotRoom.accessConfirm(original: BotRoom?): String =
    if (members.any { approvalFor(it) == BotApproval.FULL_ACCESS && original?.approvalFor(it) != BotApproval.FULL_ACCESS })
        "启用完全访问" else "保存"

@Composable
internal fun BotAccessDialog(
    app: GaliaisApplication, data: BotSpace, initial: BotRoom, dismiss: () -> Unit, saved: (BotRoom) -> Unit,
) {
    val original = remember(initial) { data.rooms.find { it.id == initial.id } }
    var draft by remember(initial) { mutableStateOf(initial) }
    val settings by app.settings.state.collectAsState()
    BotForm("执行策略", draft.accessConfirm(original), dismiss, {
        saved(app.saveBotRoom(data, draft, original))
    }) {
        BotCaption("${initial.title} · ${initial.cwd}", lines = 2)
        BotAccessChoices(data, settings, draft, original) { draft = it }
    }
}

internal suspend fun GaliaisApplication.saveBotRoom(data: BotSpace, room: BotRoom, original: BotRoom?): BotRoom {
    val config = settings.state.value
    for (id in room.members) {
        if (room.approvalFor(id) != BotApproval.AUTO || original?.approvalFor(id) == BotApproval.AUTO) continue
        val profile = data.profile(id)
        val route = profile.route
        val engine = EngineKind.of(route.engineId)
        if (!engine.isClaudeFamily) continue
        val provider = route.providerId ?: config.defaultProviderIdFor(engine)
        val model = route.model ?: config.defaultModelFor(engine).takeIf { config.defaultProviderIdFor(engine).isNullOrBlank() }
        require(provider.isNullOrBlank() &&
            conversations.claudeFor(engine).modelsForProvider(null).selectedModel(model)?.supportsAutoMode == true) {
            "${profile.name} 需要支持自动审校的 Claude 官方模型"
        }
    }
    conversations.bots.saveRoom(data.env, room, original)
    return checkNotNull(conversations.bots.state.value.space).room(room.id)
}

@Composable
internal fun BotAccessChoices(
    data: BotSpace, settings: SettingsState, room: BotRoom, original: BotRoom?, change: (BotRoom) -> Unit,
) {
    val members = room.members.map { data.profile(it) }
    fun engine(p: BotProfile) = EngineKind.of(p.route.engineId)
    val workspace = room.effectivePolicy
    val spaces = BotWorkspacePolicy.entries.filter { policy -> members.all { engine(it).supportsBotWorkspace(policy) } }
    val editable = BotWorkspacePolicy.DIRECT_WORKSPACE in spaces
    var selected by remember(room.members) { mutableStateOf<String?>(null) }
    val targets = members.filter { selected == null || it.id == selected }
    val spacing = Arrangement.spacedBy(6.dp)
    SectionLabel("工作区权限")
    FlowRow(horizontalArrangement = spacing, verticalArrangement = spacing) {
        for (policy in spaces) {
            SolChip(policy.label, { change(room.withWorkspace(policy)) },
                Modifier.testTag("bot-workspace-${policy.name}"), selected = workspace == policy, role = Role.RadioButton)
        }
    }
    if (members.isEmpty()) {
        BotHint("选择成员后可设置工具审批")
        return
    }
    if (!editable) BotHint("Pi 沿用自身的工具权限，只读讨论无法限制其文件访问。", true)
    else BotHint(when (workspace) {
        BotWorkspacePolicy.READ_ONLY -> "Codex 使用只读沙箱，Claude 和 Antigravity 使用计划模式。"
        BotWorkspacePolicy.ISOLATED_WORKTREE -> "在独立 Git 工作树中编辑，审阅后再合并。"
        BotWorkspacePolicy.DIRECT_WORKSPACE -> "直接修改当前项目，多位成员依次执行。"
    })
    if (members.size > 1) {
        SectionLabel("适用成员")
        FlowRow(horizontalArrangement = spacing, verticalArrangement = spacing) {
            SolChip("全体", { selected = null }, selected = selected == null, role = Role.RadioButton)
            for (p in members) {
                val label = room.approvalFor(p.id).labelFor(engine(p), workspace)
                SolChip("${p.name} · $label", { selected = p.id }, Modifier.testTag("bot-policy-member-${p.id}"),
                    selected = selected == p.id, role = Role.RadioButton)
            }
        }
    }
    val ids = targets.map { it.id }
    val current = ids.map(room::approvalFor).distinct().singleOrNull()
    val policies = BotApproval.entries.filter { choice ->
        targets.all { p ->
            val agent = engine(p)
            choice in agent.botApprovals(workspace) && (choice != BotApproval.AUTO || !agent.isClaudeFamily ||
                (p.route.providerId ?: settings.defaultProviderIdFor(agent)).isNullOrBlank())
        }
    }
    val shortcut = editable && !room.canEdit && selected == null
    val engineLabel = targets.map { resolveSuperAgentEngineLabel(it.route.engineId, settings) }.distinct().joinToString("、")
    SectionLabel("工具审批 · $engineLabel")
    FlowRow(horizontalArrangement = spacing, verticalArrangement = spacing) {
        for (choice in policies) {
            val label = targets.map { choice.labelFor(engine(it), workspace) }.distinct().singleOrNull() ?: "各自默认"
            SolChip(label, { change(room.withApproval(ids, choice)) }, Modifier.testTag("bot-approval-${choice.name}"),
                leadingIcon = if (choice == BotApproval.FULL_ACCESS) GaliaisIcons.AlertTriangle else null,
                selected = current == choice, role = Role.RadioButton)
        }
        if (shortcut) SolChip("完全访问", {
            change(room.withWorkspace(BotWorkspacePolicy.DIRECT_WORKSPACE).withApproval(ids, BotApproval.FULL_ACCESS))
        }, Modifier.testTag("bot-approval-FULL_ACCESS"), leadingIcon = GaliaisIcons.AlertTriangle)
    }
    val hint = when {
        current !in policies && current != null -> "当前成员不支持原策略，请重新选择。"
        current == null -> "各成员使用不同策略。选择全体策略会覆盖个人设置。"
        current == BotApproval.READ_ONLY -> "仅分析和审查，使用只读沙箱或计划模式。"
        current == BotApproval.ON_REQUEST -> "Agent 需要额外权限时才询问。"
        current == BotApproval.ACCEPT_EDITS -> "自动允许文件编辑，其他工具仍可能询问。"
        current == BotApproval.AUTO -> "由引擎审校工具请求。高风险操作仍可能需要确认。"
        current == BotApproval.GUARDIAN -> "由独立的 Guardian 子代理审校工具请求。"
        current == BotApproval.DONT_ASK -> "仅执行已授权操作，其余自动拒绝。"
        shortcut -> "选择完全访问会切换到直接编辑，发送后自动执行。"
        !room.canEdit && editable && selected != null -> "切换到直接编辑后，可单独授予此成员完全访问。"
        current == BotApproval.DEFAULT && room.canEdit -> "沿用各引擎默认审批，运行命令时可能需要确认。"
        else -> null
    }
    if (hint != null) BotHint(hint)
    if (BotApproval.FULL_ACCESS in room.memberApprovals.values) {
        val names = members.filter { room.approvalFor(it.id) == BotApproval.FULL_ACCESS }.joinToString("、") { it.name }
        BotHint("$names 将跳过工具审批，可能读写工作区外的文件。手机和电脑授权仍需单独确认。", true)
    }
    if (original != null && (workspace != original.effectivePolicy || room.memberApprovals != original.memberApprovals) &&
        data.routines.any { it.room == room.id && it.enabled }) {
        BotHint("保存后将暂停本房间的定时任务和提交触发任务。", true)
    }
}
