package com.galiais.agent.engine

/** Engines whose native permission model runs directly without a separate plan/sandbox mode. */
internal val EngineKind.isNativePermissionBotEngine: Boolean
    get() = isPiFamily

/** Workspace selection and native tool approval are independent. DEFAULT keeps legacy rooms unchanged. */
internal enum class BotApproval(val label: String) {
    DEFAULT("默认询问"),
    READ_ONLY("只读审查"),
    ON_REQUEST("按需审批"),
    ACCEPT_EDITS("自动允许编辑"),
    AUTO("自动审校"),
    GUARDIAN("Guardian 审校"),
    DONT_ASK("仅自动放行"),
    FULL_ACCESS("完全访问");

    fun labelFor(engine: EngineKind, workspace: BotWorkspacePolicy): String = when {
        this != DEFAULT -> label
        engine.isPiFamily -> "Pi 原生权限"
        engine.isCodexFamily -> "严格审批"
        workspace == BotWorkspacePolicy.READ_ONLY -> "计划模式"
        else -> label
    }
}

internal fun EngineKind.supportsBotWorkspace(workspace: BotWorkspacePolicy): Boolean = when (workspace) {
    BotWorkspacePolicy.READ_ONLY -> true
    BotWorkspacePolicy.ISOLATED_WORKTREE -> isCodexFamily || isClaudeFamily || isOpenCodeFamily || isOmpFamily
    BotWorkspacePolicy.DIRECT_WORKSPACE -> isCodexFamily || isClaudeFamily || isAntigravityFamily || isOpenCodeFamily || isOmpFamily
}

internal fun EngineKind.botApprovals(workspace: BotWorkspacePolicy): List<BotApproval> = buildList {
    if (!supportsBotWorkspace(workspace)) return@buildList
    add(BotApproval.DEFAULT)
    val edit = workspace != BotWorkspacePolicy.READ_ONLY
    if (edit) add(BotApproval.READ_ONLY)
    if (isCodexFamily) add(BotApproval.ON_REQUEST)
    if (edit && (isClaudeFamily || isAntigravityFamily)) add(BotApproval.ACCEPT_EDITS)
    if (isCodexFamily || edit && isClaudeFamily) add(BotApproval.AUTO)
    if (isCodexFamily) add(BotApproval.GUARDIAN)
    if (isCodexFamily || edit && isClaudeFamily) add(BotApproval.DONT_ASK)
    if (edit) add(BotApproval.FULL_ACCESS)
}

internal fun BotRoom.approvalFor(bot: String) = memberApprovals[bot] ?: BotApproval.DEFAULT

internal fun BotRoom.withApproval(ids: List<String>, approval: BotApproval): BotRoom {
    require(members.containsAll(ids))
    return copy(memberApprovals = if (approval == BotApproval.DEFAULT) memberApprovals - ids.toSet()
        else memberApprovals + ids.associateWith { approval })
}

internal fun BotRoom.withWorkspace(workspace: BotWorkspacePolicy): BotRoom {
    if (workspace == effectivePolicy) return this
    return copy(
        allowEdits = workspace != BotWorkspacePolicy.READ_ONLY,
        workspacePolicy = workspace,
        memberApprovals = emptyMap(),
        mode = when (workspace) {
            BotWorkspacePolicy.READ_ONLY -> if (mode == BotMode.ARENA) BotMode.PARALLEL else mode
            BotWorkspacePolicy.ISOLATED_WORKTREE -> if (mode == BotMode.ARENA) mode else BotMode.RELAY
            BotWorkspacePolicy.DIRECT_WORKSPACE -> BotMode.RELAY
        },
    )
}

internal fun BotSpace.privateChat(bot: String, cwd: String): BotRoom? {
    val matches = rooms.filter { !it.archived && it.cwd == cwd && it.members == listOf(bot) }
    if (matches.size < 2) return matches.firstOrNull()
    val ids = matches.associateBy { it.id }
    return rounds.asReversed().firstNotNullOfOrNull { ids[it.room] } ?: matches.first()
}

internal fun BotStep.options(workspace: BotWorkspacePolicy): CreateOptions {
    val engine = EngineKind.of(route.engineId)
    if (route.pluginBinding != null) {
        require(workspace == BotWorkspacePolicy.READ_ONLY && approval == BotApproval.DEFAULT &&
            route.providerId.isNullOrEmpty() && route.effort == null && AgentCatalog.find(engine.id) == null &&
            !AgentCatalog.isClonedProfile(engine.id)) { "插件 Bot 仅支持本地只读讨论" }
        return CreateOptions(providerId = "", model = route.model, permissionMode = "plan",
            sandboxMode = "read-only", collaborationMode = "plan", allowDelegation = false,
            inheritConfiguration = true, botSession = true, botBinding = route.pluginBinding)
    }
    val legacyAgyAuto = engine.isAntigravityFamily && workspace != BotWorkspacePolicy.READ_ONLY && approval == BotApproval.AUTO
    require(legacyAgyAuto || approval in engine.botApprovals(workspace)) { "此成员不支持当前执行策略" }
    val edit = workspace != BotWorkspacePolicy.READ_ONLY && approval != BotApproval.READ_ONLY
    val mode = when (approval) {
        BotApproval.DEFAULT, BotApproval.READ_ONLY -> when {
            engine.isCodexFamily -> "untrusted"
            engine.isNativePermissionBotEngine -> "default"
            edit -> if (engine.isOpenCodeFamily) "build" else "default"
            else -> "plan"
        }
        BotApproval.ON_REQUEST, BotApproval.GUARDIAN -> "on-request"
        BotApproval.ACCEPT_EDITS -> if (engine.isClaudeFamily) "acceptEdits" else "accept-edits"
        BotApproval.AUTO -> when {
            engine.isCodexFamily -> "on-request"
            engine.isAntigravityFamily -> "accept-edits"
            else -> "auto"
        }
        BotApproval.DONT_ASK -> if (engine.isCodexFamily) "never" else "dontAsk"
        BotApproval.FULL_ACCESS -> when {
            engine.isCodexFamily -> "never"
            engine.isClaudeFamily -> "bypassPermissions"
            engine.isOpenCodeFamily -> "build"
            engine.isOmpFamily -> "default"
            else -> "bypass"
        }
    }
    return CreateOptions(
        providerId = route.providerId, model = route.model, effort = route.effort,
        permissionMode = mode,
        bypassPermissions = approval == BotApproval.FULL_ACCESS && (engine.isOpenCodeFamily || engine.isOmpFamily),
        approvalsReviewer = when {
            approval == BotApproval.GUARDIAN -> "guardian_subagent"
            approval == BotApproval.AUTO && engine.isCodexFamily -> "auto_review"
            else -> "user"
        },
        sandboxMode = when {
            !edit -> "read-only"
            approval == BotApproval.FULL_ACCESS -> "danger-full-access"
            else -> "workspace-write"
        },
        collaborationMode = if (edit) "default" else "plan",
        allowDelegation = false,
        botSession = true,
    )
}

/** A thread can also be opened and reconfigured in the regular chat screen. */
internal fun SuperAgentHost.matchesBotPolicy(key: ConversationKey, options: CreateOptions): Boolean {
    val actual = state(key)?.takeIf { it.loaded } ?: return false
    return when {
        options.botBinding != null -> botDriverBinding(key.engine.id) == options.botBinding &&
            actual.providerId.isNullOrEmpty() && actual.permissionMode == "plan" && options.permissionMode == "plan" &&
            options.sandboxMode == "read-only" && !options.allowDelegation
        key.engine.isCodexFamily -> actual.approvalPolicy == options.permissionMode &&
            actual.approvalsReviewer == options.approvalsReviewer && actual.collaborationMode == options.collaborationMode &&
            actual.codexSandboxMode == options.sandboxMode
        key.engine.isOpenCodeFamily || key.engine.isOmpFamily ->
            actual.permissionMode == options.permissionMode && actual.bypassPermissions == options.bypassPermissions
        key.engine.isClaudeFamily -> actual.permissionMode == options.permissionMode
        key.engine.isAntigravityFamily ->
            actual.permissionMode == options.permissionMode ||
                (options.permissionMode == "bypass" && actual.bypassPermissions) ||
                (options.permissionMode == "auto" && actual.permissionMode == "accept-edits")
        else -> key.engine.isNativePermissionBotEngine
    }
}
