package com.galiais.agent.engine

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.round

private fun formatClaudeResetTimestamp(obj: JSONObject, vararg keys: String): String? {
    for (k in keys) {
        if (!obj.has(k) || obj.isNull(k)) continue
        val raw = obj.opt(k)
        when (raw) {
            is Number -> {
                val n = raw.toLong()
                if (n > 0L) {
                    val ms = if (n < 100_000_000_000L) n * 1000L else n
                    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
                }
            }
            is String -> {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) continue
                val asNum = trimmed.toLongOrNull()
                if (asNum != null && asNum > 0L) {
                    val ms = if (asNum < 100_000_000_000L) asNum * 1000L else asNum
                    return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))
                }
                return trimmed.replace('T', ' ').substringBefore('.').removeSuffix("Z").take(16)
            }
        }
    }
    return null
}

internal fun parseClaudeRateLimitWindows(rl: JSONObject?): List<RateLimitSummary> {
    if (rl == null) return emptyList()
    val windows = mutableListOf<RateLimitSummary>()

    fun formatIsoReset(iso: String?): String? =
        iso?.takeIf { it.isNotBlank() }?.replace('T', ' ')?.substringBefore('.')?.removeSuffix("Z")?.take(16)

    fun parseOne(w: JSONObject?, label: String) {
        if (w == null || w.isNull("utilization")) return
        val util = w.optDouble("utilization", Double.NaN)
        if (util.isNaN() || util < 0.0) return
        val pct = round(util).toInt().coerceIn(0, 100)
        val precise = if (w.has("utilization_precise") && !w.isNull("utilization_precise")) {
            w.optDouble("utilization_precise", Double.NaN).takeIf { !it.isNaN() && it >= 0.0 }?.coerceIn(0.0, 100.0)
        } else null
        windows += RateLimitSummary(
            label = label,
            usedPercent = pct,
            resetsAt = formatIsoReset(w.str("resets_at")),
            usedPercentPrecise = precise,
        )
    }

    parseOne(rl.optJSONObject("five_hour"), "5 小时滚动配额")
    parseOne(rl.optJSONObject("seven_day"), "7 天总配额")
    parseOne(rl.optJSONObject("seven_day_sonnet"), "7 天 Sonnet 配额")
    parseOne(rl.optJSONObject("seven_day_opus"), "7 天 Opus 配额")
    parseOne(rl.optJSONObject("seven_day_oauth_apps"), "7 天 OAuth 应用配额")

    rl.optJSONArray("model_scoped")?.objects()?.forEach { mw ->
        val name = mw.str("display_name")?.takeIf { it.isNotBlank() } ?: return@forEach
        parseOne(mw, "7 天 $name 配额")
    }

    rl.optJSONObject("extra_usage")?.let { extra ->
        if (extra.optBoolean("is_enabled", false) && !extra.isNull("utilization")) {
            val util = extra.optDouble("utilization", Double.NaN)
            if (!util.isNaN() && util >= 0.0) {
                val used = extra.optDouble("used_credits", Double.NaN).takeIf { !it.isNaN() }
                val limit = extra.optDouble("monthly_limit", Double.NaN).takeIf { !it.isNaN() && it > 0.0 }
                val currency = extra.str("currency") ?: "USD"
                val suffix = if (used != null && limit != null) {
                    String.format(Locale.ROOT, " (%.2f/%.2f %s)", used, limit, currency)
                } else ""
                windows += RateLimitSummary(
                    label = "额外用量额度$suffix",
                    usedPercent = round(util).toInt().coerceIn(0, 100),
                    usedPercentPrecise = util.coerceIn(0.0, 100.0),
                )
            }
        }
    }

    return windows
}

internal fun extractClaudeCacheWrite1h(usage: JSONObject?): Long {
    if (usage == null) return 0L
    val nested = usage.optJSONObject("cache_creation")?.optLong("ephemeral_1h_input_tokens", 0L) ?: 0L
    if (nested > 0L) return nested
    return usage.optLong("cacheCreationEphemeral1hInputTokens", 0L).coerceAtLeast(0L)
}

/**
 * 合并同一 sessionId 的多份列表记录：不同项目目录可能返回同名会话，
 * 优先保留内容更完整、更新时间更晚的条目，避免跨工作区会话互相覆盖。
 */
internal fun mergeClaudeSessionList(records: List<JSONObject>): List<JSONObject> {
    val byId = LinkedHashMap<String, JSONObject>()
    for (record in records) {
        val id = record.str("sessionId")?.takeIf { it.isNotBlank() } ?: continue
        val previous = byId[id] ?: run { byId[id] = record; continue }
        fun score(o: JSONObject): Int =
            (if (o.str("cwd") != null) 4 else 0) +
                (if (o.str("summary")?.isNotBlank() == true || o.str("customTitle")?.isNotBlank() == true) 2 else 0) +
                (if (o.str("firstPrompt")?.isNotBlank() == true) 1 else 0)
        val better = score(record) > score(previous) ||
            (score(record) == score(previous) && record.optLong("lastModified") > previous.optLong("lastModified"))
        if (better) byId[id] = record
    }
    return byId.values.toList()
}

/**
 * 本地斜杠命令输出帧（`system/local_command`，content 为
 * `<local-command-stdout>…</local-command-stdout>`）：/goal、/cost 等的唯一可见反馈，
 * 必须转成状态行。返回 (文本, 是否错误)。
 */
internal fun parseClaudeLocalCommandOutput(message: JSONObject): Pair<String, Boolean>? {
    val raw = message.str("content") ?: message.str("output") ?: message.str("stdout") ?: return null
    val stdout = Regex("""<local-command-stdout>([\s\S]*?)</local-command-stdout>""", RegexOption.IGNORE_CASE)
        .find(raw)?.groupValues?.get(1)
    val stderr = Regex("""<local-command-stderr>([\s\S]*?)</local-command-stderr>""", RegexOption.IGNORE_CASE)
        .find(raw)?.groupValues?.get(1)
    val body = (stdout ?: stderr)?.trim().orEmpty()
    if (body.isEmpty()) return null
    return body.take(3000) to (stderr != null && stdout == null)
}

/**
 * 已展开斜杠命令的 user 消息（`<command-name>/goal</command-name>` + 可选
 * `<command-args>…</command-args>`）：恢复为 `/命令 参数`，不显示 XML 标签。
 * 返回 null 表示不是命令包装。
 */
internal fun parseClaudeCommandMessageText(text: String): String? {
    if (!text.contains("<command-name>")) return null
    val name = Regex("""<command-name>([\s\S]*?)</command-name>""", RegexOption.IGNORE_CASE)
        .find(text)?.groupValues?.get(1)?.trim() ?: return null
    if (name.isEmpty()) return null
    val args = Regex("""<command-args>([\s\S]*?)</command-args>""", RegexOption.IGNORE_CASE)
        .find(text)?.groupValues?.get(1)?.trim().orEmpty()
    val cleanName = if (name.startsWith("/")) name else "/$name"
    return (cleanName + if (args.isEmpty()) "" else " $args").take(4096)
}

private val CLAUDE_ANSI_ESCAPE_RE = Regex("\\x1B(?:\\[[0-?]*[ -/]*[@-~]|\\][^\\x07\\x1B]*(?:\\x07|\\x1B\\\\)|[@-_])")
private val CLAUDE_TERMINAL_CONTROL_RE = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F]")

/** 权限请求展示文本去掉 ANSI 转义与终端控制字符（对齐 orca claude-permission-presentation），避免卡片里出现乱码。 */
internal fun sanitizeClaudePermissionText(value: String?): String? =
    value?.replace(CLAUDE_ANSI_ESCAPE_RE, "")?.replace(CLAUDE_TERMINAL_CONTROL_RE, "")?.trim()?.takeIf { it.isNotEmpty() }

/**
 * 阻断式 Stop hook 的反馈以 meta user 轮注入（`Stop hook feedback:\n<原因>`，exit-2 钩子再带
 * `[命令]: ` 前缀）。对齐 orca 转成状态行，不能静默丢弃让用户看不到为何继续。
 */
internal fun parseClaudeStopHookFeedback(text: String?): String? {
    val raw = text?.trim().orEmpty()
    if (!raw.startsWith("Stop hook feedback:")) return null
    val body = raw.removePrefix("Stop hook feedback:").trim()
        .replace(Regex("""(?m)^\[[^\]\n]+\]:\s*"""), "").trim()
    return body.take(2000).takeIf { it.isNotEmpty() }
}

/** Claude 后台任务完成通知帧：`origin.kind=="task-notification"`（对齐 Orca），绝不能显示成用户气泡。 */
internal fun isClaudeTaskNotificationFrame(message: JSONObject): Boolean =
    message.optJSONObject("origin")?.str("kind") == "task-notification"

/** 非 meta/synthetic 的任务通知会开启 Claude 自发轮次（模型正在自行回答）。 */
internal fun isClaudeTaskNotificationTurnStart(message: JSONObject): Boolean =
    message.optString("type") == "user" && isClaudeTaskNotificationFrame(message) &&
        !message.optBoolean("isMeta") && !message.optBoolean("isSynthetic") && !message.optBoolean("isCompactSummary")

/**
 * Claude auto 模式无法检查部分调用时，result 标记 `is_error` 但保留完整回复，并在
 * `permission_denials[].auto_mode_unchecked` 说明原因（对齐 Orca）：不能当整轮失败报错。
 */
internal fun hasUncheckedClaudeActions(message: JSONObject): Boolean {
    if (message.optString("subtype") != "success" || !message.optBoolean("is_error")) return false
    val denials = message.optJSONArray("permission_denials") ?: return false
    return (0 until denials.length()).any { i ->
        !denials.optJSONObject(i)?.str("auto_mode_unchecked").isNullOrBlank()
    }
}

/** assistant content 里的模型回退块 `{type:"fallback", from:{model}, to:{model}}`（对齐 Orca）：静默换模型必须可见。 */
internal fun parseClaudeModelFallbackBlock(block: JSONObject): Pair<String, String>? {
    if (block.optString("type") != "fallback") return null
    val from = block.optJSONObject("from")?.str("model")?.trim().orEmpty()
    val to = block.optJSONObject("to")?.str("model")?.trim().orEmpty()
    if (from.isEmpty() || to.isEmpty() || from == to) return null
    return from.take(128) to to.take(128)
}

/** 压缩边界提示：live 流用 snake_case，保存的 transcript 用 camelCase，两种都读。 */
internal data class ClaudeCompactionBoundary(val label: String, val postTokens: Long)

internal fun parseClaudeCompactionBoundary(message: JSONObject): ClaudeCompactionBoundary {
    val meta = message.optJSONObject("compact_metadata") ?: message.optJSONObject("compactMetadata")
    val triggerLabel = if (meta?.optString("trigger") == "auto") "上下文已自动压缩" else "上下文已压缩"
    val pre = meta?.optLong("pre_tokens", meta.optLong("preTokens", 0L)) ?: 0L
    val post = meta?.optLong("post_tokens", meta.optLong("postTokens", 0L)) ?: 0L
    fun fmtK(n: Long) = if (n >= 1000L) "%.1fk".format(n / 1000.0) else n.toString()
    val label = when {
        pre > 0L && post > 0L -> "$triggerLabel · ${fmtK(pre)} → ${fmtK(post)} tokens"
        pre > 0L -> "$triggerLabel · 压缩前 ${fmtK(pre)} tokens"
        else -> triggerLabel
    }
    return ClaudeCompactionBoundary(label, post)
}

/** Claude result 的提前结束原因：用户停止也表现为 error result，不能当失败报错（对齐 Orca）。 */
internal fun isClaudeAbortedTerminalReason(reason: String?): Boolean =
    reason?.trim()?.lowercase() in setOf("aborted_streaming", "aborted_tools")

private fun claudeSyntheticGoalText(message: JSONObject, text: String? = null): String? {
    val body = message.optJSONObject("message") ?: return null
    if (body.str("model") != "<synthetic>") return null
    val bodyText = text ?: body.arr("content").objects()
        .filter { it.optString("type") == "text" }
        .joinToString("") { it.optString("text") }
    return bodyText.trim().takeIf { it.isNotEmpty() }
}

/**
 * Claude `/goal` 的合成回复（`model="<synthetic>"`）转成状态行，避免显示成助手气泡。
 * [text] 为空时从消息 content 拼接。
 */
internal fun claudeSyntheticGoalNotice(message: JSONObject, text: String? = null): String? {
    val clean = claudeSyntheticGoalText(message, text) ?: return null
    return when {
        clean.startsWith("Goal set: ") -> "已设置目标：" + clean.removePrefix("Goal set: ").trim()
        clean.startsWith("Goal cleared") -> "目标已清除"
        clean.startsWith("No goal set") -> "当前没有目标"
        clean.startsWith("Goal active: ") -> "目标进行中：" + clean.removePrefix("Goal active: ").trim()
        clean.startsWith("Goal paused") -> "目标已暂停"
        clean.startsWith("Goal complete: ") -> "目标已完成：" + clean.removePrefix("Goal complete: ").trim()
        else -> null
    }
}

internal enum class ClaudeGoalChangeKind { ACTIVE, PAUSED, CLEARED, COMPLETE }

internal data class ClaudeGoalChange(val kind: ClaudeGoalChangeKind, val objective: String? = null)

private val CLAUDE_GOAL_ACTIVE_TURNS_SUFFIX = Regex("""\s+\((?:not yet evaluated|\d+ turns?)\)$""")

/**
 * Claude CLI 的 `/goal` 只通过合成回复回显目标状态（对齐 Orca claude-thread-goal）：
 * `Goal set: X`、`Goal active: X (n turns)`、`Goal cleared…`/`No goal set`、`Goal paused`、`Goal complete: X`。
 * 返回 null 表示不是目标回显。
 */
internal fun parseClaudeGoalChange(message: JSONObject, text: String? = null): ClaudeGoalChange? {
    val clean = claudeSyntheticGoalText(message, text) ?: return null
    return when {
        clean.startsWith("Goal set: ") -> {
            val objective = clean.removePrefix("Goal set: ").trim()
            objective.takeIf { it.isNotEmpty() }?.let { ClaudeGoalChange(ClaudeGoalChangeKind.ACTIVE, it) }
        }
        clean.startsWith("Goal active: ") -> {
            val objective = clean.removePrefix("Goal active: ")
                .replace(CLAUDE_GOAL_ACTIVE_TURNS_SUFFIX, "").trim()
            objective.takeIf { it.isNotEmpty() }?.let { ClaudeGoalChange(ClaudeGoalChangeKind.ACTIVE, it) }
        }
        clean.startsWith("Goal complete: ") -> {
            val objective = clean.removePrefix("Goal complete: ").trim()
            ClaudeGoalChange(ClaudeGoalChangeKind.COMPLETE, objective.takeIf { it.isNotEmpty() })
        }
        clean.startsWith("Goal cleared") || clean.startsWith("No goal set") ->
            ClaudeGoalChange(ClaudeGoalChangeKind.CLEARED)
        clean.startsWith("Goal paused") -> {
            val objective = clean.removePrefix("Goal paused").trimStart(':', '：', ' ').trim()
            ClaudeGoalChange(ClaudeGoalChangeKind.PAUSED, objective.takeIf { it.isNotEmpty() })
        }
        else -> null
    }
}

/**
 * 目标检查的 Stop hook 反馈：`Stop hook feedback:\n[<目标>]: <原因>`（超长目标按 Orca 截断为 500 字符并带 `… [+N chars]`）。
 * 只有标签与当前目标一致、且不是多命令复合反馈时才算目标检查。
 */
internal fun parseClaudeGoalCheck(text: String?, activeGoal: String?): String? {
    val goal = activeGoal?.trim().orEmpty()
    val raw = text?.replace("\r\n", "\n")?.trim().orEmpty()
    if (goal.isEmpty() || !raw.startsWith("Stop hook feedback:")) return null
    val shortened = goal.take(500)
    val labels = buildList {
        add(goal)
        if (shortened.length < goal.length) add("$shortened… [+${goal.length - shortened.length} chars]")
    }
    for (label in labels) {
        val prefix = "Stop hook feedback:\n[$label]: "
        if (!raw.startsWith(prefix)) continue
        val reason = raw.removePrefix(prefix).trim()
        if (reason.isEmpty() || Regex("""\n\[[^\n]+\]: """).containsMatchIn(reason)) return null
        return reason.take(2000)
    }
    return null
}

/**
 * Claude hook 拦截/停止提示词的信息帧转成状态行（对齐 Orca）：结构化 `prompt_submit_outcome`
 * 优先，旧版 CLI 则从句子前缀识别。返回 null 表示不是 hook 结果，按普通 warning 显示。
 */
internal fun formatClaudeHookOutcomeNotice(text: String, outcomeKind: String? = null, reason: String? = null): String? {
    val clean = text.trim()
    if (clean.isEmpty()) return null
    val structured = when (outcomeKind) {
        "blocked_by_hook", "dropped_by_hook", "not_passed_on" -> "提示词被 hook 拦截"
        "stopped_by_hook" -> "提示词被 hook 停止"
        else -> null
    }
    if (structured != null) {
        val detail = reason?.trim().orEmpty()
        return structured + if (detail.isEmpty()) "" else "：$detail"
    }
    val sentences = listOf(
        Regex("""^\S+\s+operation\s+blocked\s+by\s+hook:?\s*""", RegexOption.IGNORE_CASE) to "提示词被 hook 拦截",
        Regex("""^operation\s+stopped\s+by\s+hook:?\s*""", RegexOption.IGNORE_CASE) to "提示词被 hook 停止",
    )
    // 旧版会在句子后附原始提示词副本，判断原因时截掉。
    val sentencePart = clean.split(Regex("""\n+Original prompt:"""), limit = 2).first()
    for ((pattern, label) in sentences) {
        val match = pattern.find(sentencePart) ?: continue
        val detail = sentencePart.replaceRange(match.range, "").trim()
        return label + if (detail.isEmpty()) "" else "：$detail"
    }
    return null
}

/**
 * Claude CLI 对 401/403 会盲目重试（`system/api_retry`），永远清不掉；对齐 Orca：
 * 403 立即停止；401 在第三次尝试后停止。自定义服务商或外部认证
 * （`apiKeySource=ANTHROPIC_API_KEY|apiKeyHelper`）的 401 不中断，让瞬态网关错误自行恢复。
 */
internal fun isClaudeExternalAuth(providerId: String?, apiKeySource: String?): Boolean =
    providerId != null || apiKeySource in setOf("ANTHROPIC_API_KEY", "apiKeyHelper")

internal fun claudeAuthRetryStatus(message: JSONObject, externalAuth: Boolean): Int? {
    if (message.optString("type") != "system" || message.optString("subtype") != "api_retry") return null
    if (!message.str("parent_tool_use_id").isNullOrBlank()) return null
    val status = if (message.has("error_status") && !message.isNull("error_status")) message.optInt("error_status", 0) else 0
    if (status == 403) return 403
    if (externalAuth) return null
    val attempt = message.optInt("attempt", 0)
    return if (status == 401 && attempt >= 3) 401 else null
}

/** Claude CLI 报告“要恢复的原生会话记录已不存在”：只能改用新会话继续，而不是让会话永久打不开。 */
internal fun isClaudeMissingConversation(message: String?): Boolean {
    val text = message.orEmpty()
    if (text.isEmpty()) return false
    return Regex("No conversation found with session ID", RegexOption.IGNORE_CASE).containsMatchIn(text) ||
        Regex("resume_target_not_found", RegexOption.IGNORE_CASE).containsMatchIn(text)
}

internal fun formatClaudeStartupFailure(
    reason: String,
    detail: String,
    invalidConfigFile: JSONObject? = null,
): String {
    val cleanDetail = detail.trim().take(240)
    return when (reason) {
        "org_signin_ended" ->
            "Claude Code 组织登录已失效，请直接登录目标组织或个人账号。请勿先退出登录，以免清除本地凭据和 MCP 授权。" +
                if (cleanDetail.isNotBlank()) "\n$cleanDetail" else ""
        "consumer_terms_review_in_terminal" ->
            "请在终端运行 `claude` 并确认新版 Anthropic 使用条款。"
        "consumer_terms_accept_on_web" ->
            "账号需在 claude.ai 网页端确认新版使用条款后再继续。" +
                if (cleanDetail.isNotBlank()) "\n$cleanDetail" else ""
        "resume_target_not_found" ->
            "找不到 Claude Code 会话，请检查目录权限或新建会话。"
        "session_held_by_background" ->
            "该会话正被后台任务占用，请等待后台任务结束或停止它后再继续。"
        "worktree_resume_refused" ->
            "Git 工作树校验未通过，无法恢复此会话；请确认工作树状态或改用新会话。"
        "worktree_unverified" ->
            "Git 工作树存在未验证改动，恢复被拒绝；请先检查并提交或回滚改动。"
        "bypass_root" ->
            "Root 环境下不允许完全跳过权限，请改用 default/acceptEdits 权限模式。"
        "proxy_invalid" ->
            "代理配置无效，请在设置 → 网络中修正代理地址与端口。"
        "managed_settings_invalid", "managed_settings_not_delivered" ->
            "托管策略设置无法应用，请联系管理员或检查 .claude/managed-settings.json。"
        "remote_settings_required_unavailable" ->
            "该组织要求托管远程设置，但当前无法访问；请检查网络后重试。"
        "sideload_flags_disabled" ->
            "组织策略限制外部插件和 MCP，请停用自定义插件或 MCP 后重试。"
        "config_file_invalid" -> {
            val filePath = invalidConfigFile?.str("file_path") ?: invalidConfigFile?.str("path")
            val backupPath = invalidConfigFile?.str("backup_path")
            buildString {
                append("Claude Code 配置文件 JSON 格式损坏，需先修复后再启动")
                if (!filePath.isNullOrBlank()) append("：$filePath")
                if (!backupPath.isNullOrBlank()) append(" · 备份路径 $backupPath")
            }
        }
        "cli_version_too_old" ->
            "当前 Claude Code CLI 版本过低，已被组织策略拒绝，请在设置 → 运行环境中更新版本。"
        "org_pin_api_key_conflict", "provider_not_allowed", "org_pin_mismatch", "org_verify_failed" ->
            "Claude Code 认证方式与组织托管策略冲突 · $reason · $cleanDetail"
        "gateway_signin_required", "gateway_access_denied" ->
            "网关认证失败，请重新登录 · $reason · $cleanDetail"
        "cwd_unavailable", "temp_dir_unusable" ->
            "工作目录或临时目录不可用，请检查权限 · $reason · $cleanDetail"
        else -> "Claude Code 启动失败 · $reason · $cleanDetail"
    }
}


/** 解析 Claude Code 原生 `rate_limit_event` 实时推送事件（对齐 SDK 0.3.336 SDKRateLimitEvent）。 */
internal fun formatClaudeRateLimitEventNotice(message: JSONObject): Pair<String, Boolean>? {
    val info = message.optJSONObject("rate_limit_info") ?: message
    val status = info.str("status")?.lowercase().orEmpty()
    val overageStatus = info.str("overageStatus")?.lowercase() ?: info.str("overage_status")?.lowercase().orEmpty()
    val errorCode = info.str("errorCode")?.lowercase() ?: info.str("error_code")?.lowercase().orEmpty()
    val effectiveStatus = when {
        status in setOf("rejected", "blocked", "allowed_warning", "warning") -> status
        errorCode == "credits_required" -> "rejected"
        overageStatus in setOf("rejected", "blocked", "allowed_warning", "warning") -> overageStatus
        else -> status
    }
    if (effectiveStatus.isBlank() || effectiveStatus == "allowed") return null
    val isOverageOnly = status == "allowed" && overageStatus.isNotBlank() && overageStatus != "allowed"
    val limitType = info.str("rateLimitType") ?: info.str("rate_limit_type") ?: if (isOverageOnly) "overage" else ""
    val typeLabel = when (limitType) {
        "five_hour" -> "5 小时窗口"
        "seven_day" -> "7 天总窗口"
        "seven_day_sonnet" -> "7 天 Sonnet 窗口"
        "seven_day_opus" -> "7 天 Opus 窗口"
        "seven_day_overage_included" -> "7 天含额外用量窗口"
        "overage" -> "额外用量额度"
        else -> limitType.ifBlank { "订阅配额" }
    }
    val scopeSuffix = when (info.str("limitScope")?.lowercase() ?: info.str("limit_scope")?.lowercase()) {
        "group_pool" -> "·团队共享配额池"
        "channel" -> "·通道限额"
        else -> ""
    }
    val pct = info.optDouble("utilization", Double.NaN).takeIf { !it.isNaN() && it >= 0.0 }
        ?.let { " · 已用 ${round(it * if (it <= 1.0) 100.0 else 1.0).toInt().coerceIn(0, 100)}%" } ?: ""
    val reset = formatClaudeResetTimestamp(info, "resetsAt", "resets_at", "overageResetsAt", "overage_resets_at")
        ?.let { "，重置于 $it" } ?: ""
    val disabledReason = (info.str("overageDisabledReason") ?: info.str("overage_disabled_reason"))
        ?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: ""
    val creditsHint = if (errorCode == "credits_required") "，需要补充点数" else ""
    val detail = "$typeLabel$scopeSuffix$pct$reset$disabledReason$creditsHint"
    return when (effectiveStatus) {
        "rejected", "blocked" -> "Claude 配额已触顶 · $detail" to true
        "allowed_warning", "warning" -> "Claude 配额接近上限 · $detail" to false
        else -> "Claude 配额状态 · $effectiveStatus · $detail" to false
    }
}

/** 解释 Claude Code Prompt Cache 断链原因（覆盖 16 项原生缓存失效诊断）。 */
internal fun formatClaudeCacheBreakReason(reason: String?): String? {
    val clean = reason?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    return when (clean) {
        "thinking_display_changed" -> "思考展示模式变更导致缓存失效"
        "tools_changed" -> "工具列表或 MCP 工具变更导致缓存失效"
        "system_prompt_changed" -> "系统提示词变更导致缓存失效"
        "model_changed" -> "模型切换导致缓存失效"
        "effort_changed" -> "推理强度变更导致缓存失效"
        "ttl_expired", "cache_expired" -> "Prompt Cache TTL 过期"
        "compact", "compaction" -> "上下文压缩重置前缀缓存"
        "mcp_servers_changed" -> "MCP 服务器配置变化导致缓存失效"
        "betas_changed" -> "Beta 特性头变化导致缓存失效"
        "fast_mode_changed" -> "Fast Mode 切换导致缓存失效"
        else -> "缓存重建 · $clean"
    }
}

/** 格式化 Claude Code `system/status` (`compact_result`/`compact_error`) 与兼容格式的压缩结果提示。 */
internal fun formatClaudeCompactResultNotice(message: JSONObject): Pair<String, Boolean>? {
    val status = (message.str("compact_result") ?: message.str("status"))?.lowercase().orEmpty()
    val err = message.str("compact_error") ?: message.str("error") ?: message.str("reason") ?: ""
    return when {
        status == "failed" || status == "error" || message.optBoolean("is_error", false) ->
            ("上下文自动压缩失败" + if (err.isNotBlank()) "：${err.take(160)}" else "") to true
        status == "success" || status == "succeeded" || status == "completed" -> {
            val before = message.optLong("pre_tokens", message.optLong("before_tokens", 0L))
            val after = message.optLong("post_tokens", message.optLong("after_tokens", 0L))
            val detail = if (before > 0L && after > 0L) " · ${before / 1000}k → ${after / 1000}k tokens" else ""
            "上下文已完成压缩$detail" to false
        }
        else -> null
    }
}

/** 格式化 Claude Code `system/model_refusal_no_fallback` 拒绝提示（对齐 SDK 0.3.336 字段）。 */
internal fun formatClaudeRefusalNoFallbackNotice(message: JSONObject): String {
    val category = message.str("api_refusal_category")?.takeIf { it.isNotBlank() }
    val explanation = message.str("api_refusal_explanation")?.takeIf { it.isNotBlank() }
        ?: message.str("content")?.takeIf { it.isNotBlank() }
        ?: message.str("reason")?.takeIf { it.isNotBlank() }
    val model = message.str("original_model")?.takeIf { it.isNotBlank() }
    return buildString {
        append("模型触发安全策略拒绝且无可用回退模型")
        if (model != null) append(" · $model")
        if (category != null) append(" · $category")

        if (explanation != null) append("：${explanation.take(180)}")
        append("。可长按上一条消息编辑后重新发送。")
    }
}

/** 格式化 Claude Code SDK `TerminalReason` 枚举（覆盖 0.3.346 全部 20 项官方终止原因）。 */
internal fun formatClaudeTerminalReason(reason: String?): String? {
    val clean = reason?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: return null
    return when (clean) {
        "completed", "background_requested" -> null
        "five_hour_line_reached" -> "已触达 5 小时滚动配额上限"
        "rapid_refill_breaker" -> "触发短时高频消费熔断保护"
        "budget_exhausted" -> "会话预算额度已耗尽"
        "blocking_limit" -> "触发订阅或组织阻塞限额"
        "max_turns" -> "已达到最大执行轮次上限"
        "prompt_too_long" -> "提示词或上下文长度超出模型上限"
        "image_error" -> "附带图片格式或大小无法处理"
        "hook_stopped" -> "生命周期 Hook 已中止本轮执行"
        "stop_hook_prevented" -> "Stop Hook 阻止了本轮继续"
        "aborted_tools" -> "工具调用已被中止"
        "aborted_streaming" -> "流式输出已中断"
        "tool_deferred" -> "工具调用已延迟处理"
        "tool_deferred_unavailable" -> "请求的延迟工具当前不可用"
        "malformed_tool_use_exhausted" -> "模型连续生成无效工具调用，已停止重试"
        "structured_output_retry_exhausted" -> "结构化输出校验多次失败，已停止重试"
        "turn_setup_failed" -> "轮次初始化失败"
        "api_error" -> "Anthropic API 请求异常"
        "model_error" -> "模型响应异常"
        else -> "终止原因：$clean"
    }
}

/** 格式化 Claude Code `SDKPermissionDenial[]`（含 0.3.346 `auto_mode_unchecked` 诊断）。 */
internal fun formatClaudePermissionDenials(denials: JSONArray?): String? {
    if (denials == null || denials.length() == 0) return null
    val parts = mutableListOf<String>()
    for (d in denials.objects()) {
        val tool = d.str("tool_name")?.takeIf { it.isNotBlank() } ?: continue
        val unchecked = when (d.str("auto_mode_unchecked")) {
            "no_check_in_session" -> "自动审批未在本会话启用"
            "no_verdict" -> "自动审批未得出明确判定"
            "nobody_to_ask" -> "无交互确认通道"
            else -> null
        }
        parts += if (unchecked != null) "$tool（$unchecked）" else tool
        if (parts.size >= 3) break
    }
    if (parts.isEmpty()) return null
    val more = if (denials.length() > parts.size) " 等 ${denials.length()} 项" else ""
    return "权限被拒绝：${parts.joinToString("、")}$more"
}

/** 检查 Claude Code `result.permission_denials` 是否包含 `auto_mode_unchecked` 拒绝项。 */
internal fun hasClaudeAutoModeUncheckedDenial(message: JSONObject): Boolean =
    message.optJSONArray("permission_denials")?.objects()?.any { !it.str("auto_mode_unchecked").isNullOrBlank() } == true

/** 格式化 Claude Code `SDKTaskNotificationMessage.task_type` 标签前缀。 */
internal fun formatClaudeTaskTypePrefix(taskType: String?): String = when (taskType?.trim()?.lowercase(Locale.ROOT)) {
    "local_bash" -> "后台命令"
    "local_agent" -> "后台子代理"
    "remote_agent" -> "远程子代理"
    "in_process_teammate" -> "协作队友"
    "local_workflow" -> "后台工作流"
    "monitor_mcp" -> "MCP 监听任务"
    "dream" -> "记忆整理任务"
    else -> "后台任务"
}

/** 统一格式化 Claude Code `result` 终态提示（覆盖启动失败、网络重试失败、`terminal_reason` 与 `permission_denials`）。 */
internal fun formatClaudeResultNotice(
    message: JSONObject,
    failed: Boolean,
    detail: String,
    startupFailure: String?,
    retryCount: Int,
    formatNetworkReason: (String) -> String,
): Pair<String, Boolean>? {
    val cleanTerm = message.str("terminal_reason")?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
    val termHint = formatClaudeTerminalReason(cleanTerm)
    val denialHint = formatClaudePermissionDenials(message.optJSONArray("permission_denials"))
    val hasUncheckedDenials = hasClaudeAutoModeUncheckedDenial(message)
    if (failed) {
        val base = when {
            startupFailure != null -> formatClaudeStartupFailure(startupFailure, detail, message.optJSONObject("invalid_config_file"))
            retryCount > 0 -> "${formatNetworkReason(detail)}，已自动重试 $retryCount 次仍失败：$detail"
            detail.isBlank() && denialHint != null -> if (termHint != null) "Claude Code $termHint · $denialHint" else "Claude Code 自动审批拦截 · $denialHint"
            termHint != null && detail.isNotBlank() && !detail.contains(termHint) -> "Claude Code 本轮失败（$termHint）：$detail"
            termHint != null -> "Claude Code 本轮失败：$termHint"
            else -> "Claude Code 本轮失败：$detail"
        }
        val full = if (denialHint != null && !base.contains(denialHint)) "$base\n$denialHint" else base
        return full to true
    }
    val effectiveDenial = denialHint?.takeIf { termHint != null || hasUncheckedDenials }
    val nonErrParts = listOfNotNull(termHint, effectiveDenial)
    if (nonErrParts.isEmpty()) return null
    val isWarnErr = cleanTerm in setOf(
        "five_hour_line_reached", "rapid_refill_breaker", "budget_exhausted", "blocking_limit",
        "tool_deferred_unavailable", "prompt_too_long", "image_error", "turn_setup_failed",
        "api_error", "model_error", "malformed_tool_use_exhausted", "structured_output_retry_exhausted", "max_turns",
    )
    return ("Claude Code 本轮已结束 · " + nonErrParts.joinToString("；")) to isWarnErr
}
