package com.galiais.agent.engine

import org.json.JSONObject

/**
 * 统一规范化三 Agent（Antigravity / Claude Code / Codex）升级后的权限模式与完全访问状态，
 * 避免底层 CLI 协议变化（如 Antigravity 1.6.0 ACP 不返回 `bypass` 模式、Claude Code 2.1.x 返回 `manual` 别名
 * 或静默降级、Codex 0.179.0 `thread/settings/update` 与服务端 `requirements` 钳制）导致前端与运行时状态脱节。
 */

/** 解析 Antigravity 会话的有效展示与运行权限模式：一旦启用 `bypassPermissions`，对外始终归一化为 `"bypass"`。 */
internal fun resolveAntigravityPermissionMode(
    kind: EngineKind,
    mode: String?,
    bypassPermissions: Boolean,
    fallback: String = "default",
): String {
    if (kind.isAntigravityFamily && (bypassPermissions || mode == "bypass")) return "bypass"
    return mode?.takeIf { it.isNotBlank() } ?: fallback
}

/** 从 Hub 会话对象统一提取 `(permissionMode, bypassPermissions)`，避免 Antigravity 完全访问态被底层 `default` 覆盖。 */
internal fun extractHubSessionPermissions(
    kind: EngineKind,
    session: JSONObject,
    fallbackMode: String = "default",
    fallbackBypass: Boolean = false,
): Pair<String, Boolean> {
    val launchBypass = session.optJSONObject("launchOpts")?.optBoolean("bypassPermissions") == true
    val bypass = session.optBoolean("bypassPermissions", launchBypass || fallbackBypass)
    val mode = resolveAntigravityPermissionMode(kind, session.str("mode"), bypass, fallbackMode)
    return mode to bypass
}

/** 处理 ACP `current_mode_update`：Antigravity 1.6.0 在 `--dangerously-skip-permissions` 下仍回报 `default`，不可冲掉完全访问态。 */
internal fun applyAcpCurrentModeUpdate(
    kind: EngineKind,
    state: ConversationState,
    incomingMode: String,
): ConversationState {
    if (kind.isAntigravityFamily && (state.bypassPermissions || state.permissionMode == "bypass") && incomingMode != "bypass") {
        return state
    }
    return state.copy(permissionMode = incomingMode)
}

/** 归一化 Claude Code 2.1.x 回报的权限模式（将新版 `manual` 别名映射回 `default` 并校验白名单）。 */
internal fun normalizeClaudeWirePermissionMode(raw: String?): String? {
    val clean = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val normalized = if (clean == "manual") "default" else clean
    return normalized.takeIf { it in CLAUDE_PERMISSION_MODES }
}

/** 判断 `session/setPermissionMode` RPC 错误是否由宿主侧旧连接已回收/重启导致（此时应回退为本地更新并在下次打开时生效）。 */
internal fun isClaudeSessionDisconnectedError(error: Throwable): Boolean {
    val msg = error.message.orEmpty()
    return msg.contains("not connected", ignoreCase = true) ||
        msg.contains("Unknown session", ignoreCase = true) ||
        msg.contains("session closed", ignoreCase = true)
}

/** 从 Codex `thread/start` / `thread/resume` / `thread/settings/updated` 的 `sandbox` 或 `sandboxPolicy` 解析标准沙箱模式。 */
internal fun parseCodexServerSandboxMode(sandboxObj: JSONObject?): String? = when (sandboxObj?.str("type")) {
    "dangerFullAccess" -> "danger-full-access"
    "workspaceWrite" -> "workspace-write"
    "readOnly" -> "read-only"
    else -> null
}

/** 从 Codex 服务端响应提取字符串审批策略（忽略新版 granular 对象等未知结构）。 */
internal fun parseCodexServerApprovalPolicy(raw: Any?): String? =
    (raw as? String)?.trim()?.takeIf { it in CODEX_APPROVAL_POLICIES }

/** 对比客户端请求的 Codex 审批策略与服务端实际生效值，若被企业策略或配置钳制则返回可读提示。 */
internal fun formatCodexPermissionClampNotice(
    requestedPolicy: String,
    actualPolicy: String?,
    requestedSandbox: String,
    actualSandbox: String?,
): String? {
    if (requestedPolicy == "never" && actualPolicy != null && actualPolicy != "never") {
        return "Codex 当前配置或受管策略限制了完全访问，实际审批策略仍为「$actualPolicy」"
    }
    if (requestedSandbox == "danger-full-access" && actualSandbox != null && actualSandbox != "danger-full-access") {
        return "Codex 当前配置或受管策略限制了完全访问沙箱，实际沙箱范围仍为「$actualSandbox」"
    }
    return null
}

internal data class CodexServerPermissionReconcile(
    val approvalPolicy: String,
    val sandboxMode: String,
    val clampNotice: String?,
)

/** 根据 Codex `thread/start` 或 `thread/resume` 响应核对实际生效的审批策略与沙箱范围。 */
internal fun reconcileCodexServerPermissions(
    requestedPolicy: String,
    requestedSandbox: String,
    serverResponse: JSONObject,
): CodexServerPermissionReconcile {
    val actualPolicy = parseCodexServerApprovalPolicy(serverResponse.opt("approvalPolicy"))
    val actualSandbox = parseCodexServerSandboxMode(serverResponse.optJSONObject("sandbox") ?: serverResponse.optJSONObject("sandboxPolicy"))
    val notice = formatCodexPermissionClampNotice(requestedPolicy, actualPolicy, requestedSandbox, actualSandbox)
    return CodexServerPermissionReconcile(
        approvalPolicy = if (notice != null && actualPolicy != null) actualPolicy else requestedPolicy,
        sandboxMode = if (notice != null && actualSandbox != null) actualSandbox else requestedSandbox,
        clampNotice = notice,
    )
}

/** 构造 Codex `thread/settings/update` 参数，使已附加线程（含持续目标 / 审校 / 终端命令）即时应用新审批策略与沙箱。 */
internal fun buildCodexApprovalSettingsParams(
    threadId: String,
    approvalPolicy: String,
    approvalsReviewer: String,
    sandboxPolicy: JSONObject? = null,
): JSONObject = jsonOf(
    "threadId" to threadId,
    "approvalPolicy" to approvalPolicy,
    "approvalsReviewer" to approvalsReviewer,
    "sandboxPolicy" to sandboxPolicy,
)

/** 检查 Claude 2.1.x `initialization.current_permission_mode` 是否在启动时将请求的完全访问静默降级。 */
internal fun detectClaudeInitPermissionDowngrade(init: JSONObject, previousMode: String?): Pair<String, String>? {
    val reported = normalizeClaudeWirePermissionMode(init.str("current_permission_mode")) ?: return null
    if (previousMode == "bypassPermissions" && reported != "bypassPermissions") {
        return reported to "Claude Code 当前配置或策略未允许完全访问，实际权限模式为 $reported"
    }
    return null
}
