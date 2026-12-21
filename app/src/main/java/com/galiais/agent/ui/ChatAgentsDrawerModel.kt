package com.galiais.agent.ui

import androidx.compose.runtime.Immutable
import com.galiais.agent.engine.ActiveDelegationInfo
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationParentKind
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.SubagentInspectTarget
import com.galiais.agent.engine.SubagentMessageEntry
import com.galiais.agent.engine.TimelineItem
import org.json.JSONObject
import kotlin.math.abs

internal enum class NativeSubagentSource(val label: String) {
    CLAUDE("Claude 子代理"),
    CODEX("Codex 子代理"),
    ANTIGRAVITY("Antigravity 子代理"),
    OMP("OMP 子代理"),
    OPENCODE("OpenCode 子代理"),
    GENERIC("原生子代理"),
}

@Immutable
internal data class NativeSubagentEntry(
    val id: String,
    val title: String,
    val role: String?,
    val summary: String,
    val status: ItemStatus,
    val source: NativeSubagentSource,
    val toolName: String,
    val input: String,
    val result: String?,
    val agentHintId: String?,
    val inspectTarget: SubagentInspectTarget,
)

@Immutable
internal data class SessionAgentsDrawerSnapshot(
    val currentKey: ConversationKey,
    val rootKey: ConversationKey,
    val parentKey: ConversationKey?,
    val pendingDelegations: List<PendingRequest.Delegation>,
    val runningDelegations: List<ActiveDelegationInfo>,
    val runningOrphanChildren: List<ConversationState>,
    val runningNativeSubagents: List<NativeSubagentEntry>,
    val otherRunningDelegations: List<ActiveDelegationInfo>,
    val finishedChildren: List<ConversationState>,
    val finishedNativeSubagents: List<NativeSubagentEntry>,
) {
    val activeCurrentCount: Int
        get() = pendingDelegations.size + runningDelegations.size + runningOrphanChildren.size + runningNativeSubagents.size

    val totalActiveCount: Int
        get() = activeCurrentCount + otherRunningDelegations.size

    val awaitingApprovalCount: Int
        get() = pendingDelegations.size + runningDelegations.count { it.awaitingApproval }

    val historyCount: Int
        get() = finishedChildren.size + finishedNativeSubagents.size
}

private val AGENT_HINT_ID_RE = Regex(
    """(?:agentId|agent_id|subagentId|subagent_id|conversationId|conversation_id|agentThreadId|agent_thread_id|threadId|thread_id|sessionId|session_id|jobId|job_id)["']?\s*[:=]\s*["']?([A-Za-z0-9._-]{4,128})""",
    RegexOption.IGNORE_CASE,
)
private val SPAWNED_SUBAGENT_JOB_RE = Regex(
    """Spawned agent\s+`([^`]{1,128})`""",
    RegexOption.IGNORE_CASE,
)
private val BARE_UUID_OR_THREAD_ID_RE = Regex("""^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$|^[A-Za-z0-9_-]{12,64}$""", RegexOption.IGNORE_CASE)
private val SYNTHETIC_CALL_ID_RE = Regex("""^(?:call_|toolu_)""", RegexOption.IGNORE_CASE)
private val COLLAPSE_WS_RE = Regex("\\s+")

private val NON_EXEC_SUBAGENT_TOOLS = setOf(
    "define_subagent",
    "manage_subagents",
    "list_subagents",
    "kill_subagent",
    "delete_subagent",
    "remove_subagent",
)

private val GALIAIS_DELEGATE_TOOLS = setOf(
    "delegate_to_agent",
    "delegate_to_codex",
    "delegate_to_claude",
    "mcp_galiais_delegate_to_agent",
    "mcp_galiais_delegate_to_codex",
)

internal fun isInspectableSubagentToolCall(item: TimelineItem.ToolCall): Boolean {
    val clean = item.name.trim().removePrefix("Run ").trim()
    val lower = clean.lowercase()
    if (lower.isEmpty()) return false
    if (lower in GALIAIS_DELEGATE_TOOLS || lower.contains("delegate_to_")) return false
    if (lower in NON_EXEC_SUBAGENT_TOOLS) return false
    if (lower == "send_message") return extractSubagentHintId(item) != null
    return isNativeSubagentToolCall(item) || lower == "subagenthandback" || lower == "subagent_handback"
}

private fun parseToolCallJsonObject(raw: String?): JSONObject? {
    val trimmed = raw?.trim().orEmpty()
    if (!trimmed.startsWith("{")) return null
    return runCatching { JSONObject(trimmed) }.getOrNull()
}

private fun JSONObject.cleanStringValue(vararg keys: String): String? = keys.firstNotNullOfOrNull { k ->
    if (!has(k) || isNull(k)) null
    else optString(k).trim().takeIf { it.isNotEmpty() && it != "null" }
}

private fun String.isValidRemoteSubagentId(): Boolean {
    val s = trim()
    if (s.length < 4 || s.length > 128) return false
    if (SYNTHETIC_CALL_ID_RE.containsMatchIn(s)) return false
    return !s.any(Char::isWhitespace)
}

/**
 * 从任意引擎的 ToolCall 中提取真实的远端/原生子代理标识（绝不回退为合成的 `call_*`/`toolu_*`）。
 */
internal fun extractSubagentHintId(item: TimelineItem.ToolCall): String? {
    val resultObj = parseToolCallJsonObject(item.result)
    val inputObj = parseToolCallJsonObject(item.input)

    fun extractFromJson(obj: JSONObject?): String? {
        if (obj == null) return null
        val direct = obj.cleanStringValue(
            "conversationId", "conversation_id",
            "agentId", "agent_id",
            "subagentId", "subagent_id",
            "agentThreadId", "agent_thread_id",
            "threadId", "thread_id",
            "Recipient", "recipient",
        )?.takeIf(String::isValidRemoteSubagentId)
        if (direct != null) return direct
        for (arrKey in listOf("receiverThreadIds", "agentThreadIds", "threadIds")) {
            val arr = obj.optJSONArray(arrKey) ?: continue
            for (i in 0 until arr.length()) {
                val cand = arr.optString(i).trim()
                if (cand.isValidRemoteSubagentId()) return cand
            }
        }
        return null
    }

    extractFromJson(resultObj)?.let { return it }
    AGENT_HINT_ID_RE.find(item.result.orEmpty())?.groupValues?.getOrNull(1)
        ?.takeIf(String::isValidRemoteSubagentId)?.let { return it }
    extractFromJson(inputObj)?.let { return it }
    AGENT_HINT_ID_RE.find(item.input)?.groupValues?.getOrNull(1)
        ?.takeIf(String::isValidRemoteSubagentId)?.let { return it }

    // OMP task 工具在结果正文中返回 "Spawned agent `MarketReview` (job `MarketReview`)"。
    SPAWNED_SUBAGENT_JOB_RE.find(item.result.orEmpty())?.groupValues?.getOrNull(1)
        ?.trim()?.takeIf(String::isValidRemoteSubagentId)?.let { return it }

    // Codex subAgentActivity 将裸 UUID / 线程 ID 放在 result 中
    val trimmedResult = item.result?.trim().orEmpty()
    if (trimmedResult.isNotEmpty() && BARE_UUID_OR_THREAD_ID_RE.matches(trimmedResult) && trimmedResult.isValidRemoteSubagentId()) {
        return trimmedResult
    }
    return null
}

/**
 * 当子代理尚未落盘独立轨迹（或为通用/外部 Agent 工具调用）时，从 ToolCall 自身构造结构化兜底记录。
 */
internal fun buildToolCallFallbackTranscript(item: TimelineItem.ToolCall): List<SubagentMessageEntry> {
    val obj = parseToolCallJsonObject(item.input)
    val entries = mutableListOf<SubagentMessageEntry>()
    val role = obj?.cleanStringValue("Role", "role", "subagent_type", "TypeName", "agent_type", "name", "agent")
    val desc = obj?.cleanStringValue("Description", "description", "title", "brief")
    val prompt = obj?.cleanStringValue("Prompt", "prompt", "Task", "task", "Message", "message")
    val model = obj?.cleanStringValue("model", "Model")
    val recipient = obj?.cleanStringValue("Recipient", "recipient")

    val metaLines = buildList {
        if (!role.isNullOrBlank()) add("角色 / 类型：$role")
        if (!desc.isNullOrBlank() && desc != role && desc != prompt) add("$desc")
        if (!model.isNullOrBlank()) add("模型：$model")
        if (!recipient.isNullOrBlank()) add("目标代理：$recipient")
    }
    if (metaLines.isNotEmpty()) {
        entries += SubagentMessageEntry("system", "调用参数", metaLines.joinToString("\n"))
    }
    val taskBody = prompt ?: desc ?: item.input.trim().takeIf { it.isNotEmpty() && !it.startsWith("{") }
    if (!taskBody.isNullOrBlank()) {
        entries += SubagentMessageEntry("user", "任务指令", taskBody.take(4000))
    } else if (metaLines.isEmpty() && item.input.isNotBlank()) {
        entries += SubagentMessageEntry("user", "调用输入", item.input.trim().take(4000))
    }

    val res = item.result?.trim().orEmpty()
    if (res.isNotEmpty()) {
        entries += SubagentMessageEntry(
            role = "assistant",
            title = if (item.status == ItemStatus.FAILED) "执行失败输出" else "子代理返回",
            body = res.take(4000),
        )
    } else if (item.status == ItemStatus.RUNNING) {
        entries += SubagentMessageEntry("system", "当前状态", "该子代理正在执行中，点击右上角刷新可拉取最新轨迹。")
    }
    return entries
}

private val SUBAGENT_LAUNCH_BOILERPLATE_RE = Regex(
    """^(?:Created the following subagent:|Subagent (?:started|launched|created)|The subagent will send you a message)[\s\S]*$""",
    RegexOption.IGNORE_CASE,
)
private val CODEX_STATUS_ONLY_RE = Regex("""^[0-9a-f]{6,12}\s*\[(?:running|pending|queued|in_progress|completed|failed|unknown)\]\s*$""", RegexOption.IGNORE_CASE)
private val DELEGATION_META_FOOTER_RE = Regex("""\n+---\n\[子代理元信息\][\s\S]*$""")
private val MD_PREVIEW_STRIP_RE = Regex("""(?m)^\s{0,3}(?:#{1,6}\s+|>\s+|[-*+]\s+)|```[\w-]*|\*\*|__|`""")

private fun formatRecallPreviewText(raw: String?, maxChars: Int = 220): String? {
    val cleaned = raw.orEmpty()
        .replace(DELEGATION_META_FOOTER_RE, "")
        .trim()
    if (cleaned.isEmpty()) return null
    if (BARE_UUID_OR_THREAD_ID_RE.matches(cleaned)) return null
    if (SUBAGENT_LAUNCH_BOILERPLATE_RE.matches(cleaned)) return null
    if (CODEX_STATUS_ONLY_RE.matches(cleaned)) return null
    if (cleaned.startsWith("{") && cleaned.endsWith("}")) {
        val obj = parseToolCallJsonObject(cleaned)
        val extracted = obj?.cleanStringValue("recallText", "message", "Message", "summary", "result", "output", "text", "response")
        if (extracted != null) return formatRecallPreviewText(extracted, maxChars)
        if (obj?.has("conversationId") == true || obj?.has("logAbsoluteUri") == true) return null
    }
    val lines = cleaned.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !CODEX_STATUS_ONLY_RE.matches(it) }
        .toList()
    if (lines.isEmpty()) return null
    val flattened = lines.joinToString(" ")
        .replace(MD_PREVIEW_STRIP_RE, "")
        .replace(COLLAPSE_WS_RE, " ")
        .trim()
    if (flattened.isEmpty()) return null
    return if (flattened.length > maxChars) flattened.take(maxChars - 1).trimEnd() + "…" else flattened
}

/** 提取原生子代理完成后召回给主代理的可读摘要文本（自动过滤启动回执与裸 UUID）。 */
internal fun extractSubagentRecallPreview(item: TimelineItem.ToolCall, maxChars: Int = 220): String? {
    if (!isInspectableSubagentToolCall(item)) return null
    return formatRecallPreviewText(item.result, maxChars)
}

/** 提取跨 Agent 委派完成后召回给主代理的可读摘要文本（自动剥离底层元信息页脚）。 */
internal fun extractDelegationRecallPreview(result: String?, maxChars: Int = 220): String? =
    formatRecallPreviewText(result, maxChars)

private val CODEX_STATUS_LINE_RE = Regex("""^([0-9a-f]{6,12})\s*\[(\w+)]""", RegexOption.IGNORE_CASE)
private val CODEX_ACTIVITY_TOOL_NAMES = setOf("子代理启动", "子代理交互", "子代理中断", "子代理完成", "子代理活动")
private val CODEX_GENERIC_SUBAGENT_TITLES = setOf(
    "子代理", "启动", "交互", "中断", "完成", "活动",
    "spawn_agent", "spawnagent", "send_input", "sendinput", "wait", "close_agent", "closeagent", "collab",
)

private fun isCodexSubagentActivityName(cleanName: String): Boolean = cleanName in CODEX_ACTIVITY_TOOL_NAMES

private fun isCodexSubagentControlTool(cleanName: String): Boolean {
    val tail = cleanName.removePrefix("子代理").trim().lowercase()
    return tail in setOf("wait", "send_input", "sendinput", "close_agent", "closeagent")
}

private fun codexActivityAgentPath(item: TimelineItem.ToolCall): String? {
    val cleanName = item.name.trim().removePrefix("Run ").trim()
    if (!isCodexSubagentActivityName(cleanName)) return null
    val raw = item.input.substringBefore(" · ").trim()
    return raw.takeIf { it.isNotEmpty() && it != "子代理" }
}

private fun codexReadablePathTitle(agentPath: String): String =
    agentPath.trimEnd('/').substringAfterLast('/').ifBlank { agentPath }

private fun extractAllSubagentThreadIds(item: TimelineItem.ToolCall): List<String> {
    val ids = linkedSetOf<String>()
    extractSubagentHintId(item)?.let(ids::add)
    val inputObj = parseToolCallJsonObject(item.input)
    for (arrKey in listOf("receiverThreadIds", "agentThreadIds", "threadIds")) {
        val arr = inputObj?.optJSONArray(arrKey) ?: continue
        for (i in 0 until arr.length()) {
            val cand = arr.optString(i).trim()
            if (cand.isValidRemoteSubagentId()) ids.add(cand)
        }
    }
    return ids.toList()
}

private fun parseCodexAgentStateMap(result: String?): Map<String, ItemStatus> {
    if (result.isNullOrBlank()) return emptyMap()
    val out = linkedMapOf<String, ItemStatus>()
    for (line in result.lineSequence()) {
        val m = CODEX_STATUS_LINE_RE.find(line.trim()) ?: continue
        val prefix = m.groupValues[1].lowercase()
        val status = when (m.groupValues[2].lowercase()) {
            "completed", "shutdown", "closed", "done", "not_found" -> ItemStatus.COMPLETED
            "errored", "failed", "interrupted", "cancelled", "canceled" -> ItemStatus.FAILED
            "running", "pending", "pendinginit", "pending_init", "queued", "in_progress" -> ItemStatus.RUNNING
            else -> continue
        }
        out[prefix] = status
    }
    return out
}

internal fun extractSubagentInspectTarget(item: TimelineItem.ToolCall): SubagentInspectTarget {
    val cleanName = item.name.trim().removePrefix("Run ").trim()
    val obj = parseToolCallJsonObject(item.input)
    val role = obj?.cleanStringValue("Role", "role", "subagent_type", "TypeName", "type", "name", "agent")
    val desc = obj?.cleanStringValue("Description", "description", "title", "brief")
    val prompt = obj?.cleanStringValue("Prompt", "prompt", "Task", "task", "Message", "message")
        ?: item.input.trim().takeIf { it.isNotEmpty() && !it.startsWith("{") && it != "null" }
    val activityPath = codexActivityAgentPath(item)
    val title = desc ?: role ?: activityPath?.let(::codexReadablePathTitle)
        ?: cleanName.removePrefix("子代理").trim().ifBlank { cleanName }
    return SubagentInspectTarget(
        hintId = extractSubagentHintId(item),
        toolCallId = item.id.trim().takeIf(String::isNotBlank),
        title = title.take(96),
        role = role?.take(80),
        prompt = prompt?.take(2000),
        fallbackEntries = buildToolCallFallbackTranscript(item),
    )
}

internal fun isNativeSubagentToolCall(item: TimelineItem.ToolCall): Boolean {
    val clean = item.name.trim().removePrefix("Run ").trim()
    val lower = clean.lowercase()
    if (lower.isEmpty()) return false
    if (lower in GALIAIS_DELEGATE_TOOLS || lower.contains("delegate_to_")) return false
    if (lower in NON_EXEC_SUBAGENT_TOOLS) return false
    if (lower == "swarm") {
        val action = parseToolCallJsonObject(item.input)?.optString("action")?.trim()?.lowercase().orEmpty()
        return action.isEmpty() || action == "add"
    }
    return lower == "agent" ||
        lower == "task" ||
        lower == "invoke_subagent" ||
        lower == "spawn_agent" ||
        lower == "run_workflow" ||
        lower.contains("subagent") ||
        lower.contains("collab") ||
        clean.startsWith("子代理")
}

internal fun extractNativeSubagent(item: TimelineItem.ToolCall): NativeSubagentEntry? =
    extractNativeSubagent(item, null)

internal fun extractNativeSubagent(item: TimelineItem.ToolCall, engine: EngineKind?): NativeSubagentEntry? {
    if (!isNativeSubagentToolCall(item)) return null
    val cleanName = item.name.trim().removePrefix("Run ").trim()
    val lower = cleanName.lowercase()
    val target = extractSubagentInspectTarget(item)
    val title = target.title?.takeIf(String::isNotBlank) ?: cleanName.removePrefix("子代理").trim().ifBlank { cleanName }
    val summary = (target.prompt ?: title).replace(COLLAPSE_WS_RE, " ").trim().take(220)
    val source = when {
        engine?.isOmpFamily == true -> NativeSubagentSource.OMP
        engine?.isOpenCodeFamily == true -> NativeSubagentSource.OPENCODE
        lower == "agent" || lower == "task" -> NativeSubagentSource.CLAUDE
        lower == "invoke_subagent" || lower == "swarm" -> NativeSubagentSource.ANTIGRAVITY
        lower == "spawn_agent" || lower.contains("collab") || cleanName.startsWith("子代理") -> NativeSubagentSource.CODEX
        else -> NativeSubagentSource.GENERIC
    }

    return NativeSubagentEntry(
        id = item.id,
        title = title.take(96),
        role = target.role?.takeIf { it != title }?.take(48),
        summary = summary,
        status = item.status,
        source = source,
        toolName = cleanName,
        input = item.input,
        result = item.result,
        agentHintId = target.hintId,
        inspectTarget = target,
    )
}

/**
 * 聚合同一会话内的原生子代理时间线事件：
 * - 按真实远端线程 ID（或 Codex 活动路径）去重，彻底避免 `subAgentActivity` 交互事件不断叠加成几十条“运行中”；
 * - 按时间顺序合并启动、交互、wait 状态回执与完成/中断事件；
 * - 父会话已空闲且无活跃子会话时，不将历史未闭环的 ToolCall 继续算作“运行中”。
 */
internal fun aggregateNativeSubagents(
    items: List<TimelineItem>,
    sessionRunning: Boolean,
    liveChildIds: Set<String> = emptySet(),
    engine: EngineKind? = null,
): List<NativeSubagentEntry> {
    data class Acc(
        var entry: NativeSubagentEntry,
        var status: ItemStatus,
        var hasExplicitTerminal: Boolean,
        var agentPath: String?,
        var activityCount: Int,
    )

    val groups = linkedMapOf<String, Acc>()
    val pathToKey = hashMapOf<String, String>()
    val lastUserIdx = items.indexOfLast { it is TimelineItem.UserMessage }

    fun isGenericTitle(title: String): Boolean = title.trim().lowercase() in CODEX_GENERIC_SUBAGENT_TITLES

    fun resolveStatusForTool(
        item: TimelineItem.ToolCall,
        cleanName: String,
        rawEntry: NativeSubagentEntry,
        inCurrentTurn: Boolean,
    ): Pair<ItemStatus, Boolean> {
        val tail = cleanName.removePrefix("子代理").trim().lowercase()
        val liveForTurn = (sessionRunning && inCurrentTurn) ||
            (rawEntry.agentHintId != null && rawEntry.agentHintId in liveChildIds)
        return when {
            cleanName == "子代理完成" -> ItemStatus.COMPLETED to true
            cleanName == "子代理中断" -> ItemStatus.FAILED to true
            tail in setOf("close_agent", "closeagent") && item.status != ItemStatus.RUNNING ->
                (if (item.status == ItemStatus.FAILED) ItemStatus.FAILED else ItemStatus.COMPLETED) to true
            isCodexSubagentActivityName(cleanName) -> {
                // Codex subAgentActivity（启动/交互/活动）本身表示子代理活跃脉冲，仅在当前活跃轮次且未收到终态前视为运行中
                (if (liveForTurn) ItemStatus.RUNNING else ItemStatus.COMPLETED) to false
            }
            item.status == ItemStatus.COMPLETED -> {
                val parsed = parseCodexAgentStateMap(item.result)
                val hintPrefix = rawEntry.agentHintId?.take(8)?.lowercase()
                val explicit = hintPrefix?.let { parsed[it] } ?: parsed.values.singleOrNull()
                when {
                    explicit == ItemStatus.RUNNING && !liveForTurn -> ItemStatus.COMPLETED to true
                    explicit != null -> explicit to (explicit != ItemStatus.RUNNING)
                    else -> ItemStatus.COMPLETED to true
                }
            }
            item.status == ItemStatus.FAILED || item.status == ItemStatus.DECLINED -> item.status to true
            else -> (if (liveForTurn) ItemStatus.RUNNING else ItemStatus.COMPLETED) to !liveForTurn
        }
    }

    fun applyStateUpdatesFromCollab(item: TimelineItem.ToolCall, cleanName: String, inCurrentTurn: Boolean): Boolean {
        val tail = cleanName.removePrefix("子代理").trim().lowercase()
        val stateMap = parseCodexAgentStateMap(item.result)
        val threadIds = extractAllSubagentThreadIds(item)
        var appliedToExisting = false
        for (tid in threadIds) {
            val key = "${NativeSubagentSource.CODEX.name}:id:$tid"
            val existing = groups[key] ?: continue
            appliedToExisting = true
            val liveForTid = (sessionRunning && inCurrentTurn) || tid in liveChildIds
            val stateStatus = stateMap[tid.take(8).lowercase()]?.let { st ->
                if (st == ItemStatus.RUNNING && !liveForTid) ItemStatus.COMPLETED else st
            }
            when {
                tail in setOf("close_agent", "closeagent") && item.status != ItemStatus.RUNNING -> {
                    existing.status = if (item.status == ItemStatus.FAILED) ItemStatus.FAILED else ItemStatus.COMPLETED
                    existing.hasExplicitTerminal = true
                }
                stateStatus != null -> {
                    existing.status = stateStatus
                    existing.hasExplicitTerminal = stateStatus != ItemStatus.RUNNING
                }
                item.status == ItemStatus.FAILED -> {
                    existing.status = ItemStatus.FAILED
                    existing.hasExplicitTerminal = true
                }
            }
            if (!item.result.isNullOrBlank()) {
                existing.entry = existing.entry.copy(result = item.result)
            }
        }
        if (!appliedToExisting && stateMap.isNotEmpty()) {
            for ((prefix, st) in stateMap) {
                val match = groups.values.firstOrNull {
                    it.entry.source == NativeSubagentSource.CODEX &&
                        it.entry.agentHintId?.lowercase()?.startsWith(prefix) == true
                } ?: continue
                appliedToExisting = true
                val liveForTid = (sessionRunning && inCurrentTurn) ||
                    (match.entry.agentHintId != null && match.entry.agentHintId in liveChildIds)
                val resolved = if (st == ItemStatus.RUNNING && !liveForTid) ItemStatus.COMPLETED else st
                match.status = resolved
                match.hasExplicitTerminal = resolved != ItemStatus.RUNNING
            }
        }
        return appliedToExisting
    }

    items.forEachIndexed { idx, raw ->
        val item = raw as? TimelineItem.ToolCall ?: return@forEachIndexed
        val entry = extractNativeSubagent(item, engine) ?: return@forEachIndexed
        val cleanName = item.name.trim().removePrefix("Run ").trim()
        val activityPath = codexActivityAgentPath(item)
        val inCurrentTurn = lastUserIdx < 0 || idx > lastUserIdx

        // Codex wait / sendInput / closeAgent 若已命中现有子代理分组，直接更新其状态而不派生重复卡片
        if (entry.source == NativeSubagentSource.CODEX && isCodexSubagentControlTool(cleanName)) {
            if (applyStateUpdatesFromCollab(item, cleanName, inCurrentTurn)) return@forEachIndexed
        }

        val groupKey = when {
            entry.agentHintId != null -> {
                val idKey = "${entry.source.name}:id:${entry.agentHintId}"
                // 若先前曾出现同路径但无 threadId 的活动记录，将其并入真实 threadId 分组
                if (activityPath != null) {
                    val prevPathKey = pathToKey[activityPath]
                    if (prevPathKey != null && prevPathKey != idKey && groups.containsKey(prevPathKey)) {
                        val moved = groups.remove(prevPathKey)!!
                        val cur = groups[idKey]
                        if (cur == null) groups[idKey] = moved
                        else cur.activityCount += moved.activityCount
                    }
                    pathToKey[activityPath] = idKey
                }
                idKey
            }
            activityPath != null -> pathToKey[activityPath] ?: "${NativeSubagentSource.CODEX.name}:path:$activityPath".also {
                pathToKey[activityPath] = it
            }
            else -> "item:${entry.id}"
        }

        val (eventStatus, isTerminal) = resolveStatusForTool(item, cleanName, entry, inCurrentTurn)
        val existing = groups[groupKey]
        if (existing == null) {
            groups[groupKey] = Acc(
                entry = entry,
                status = eventStatus,
                hasExplicitTerminal = isTerminal,
                agentPath = activityPath,
                activityCount = if (isCodexSubagentActivityName(cleanName)) 1 else 0,
            )
        } else {
            val nextActivityCount = existing.activityCount + if (isCodexSubagentActivityName(cleanName)) 1 else 0
            val preferredTitle = when {
                !isGenericTitle(existing.entry.title) -> existing.entry.title
                !isGenericTitle(entry.title) -> entry.title
                else -> existing.entry.title
            }
            val preferredRole = existing.entry.role ?: entry.role
            val preferredSummary = when {
                isCodexSubagentActivityName(existing.entry.toolName) && !isCodexSubagentActivityName(cleanName) && entry.summary.isNotBlank() -> entry.summary
                existing.entry.summary.isNotBlank() -> existing.entry.summary
                else -> entry.summary
            }
            val mergedHintId = existing.entry.agentHintId ?: entry.agentHintId
            val mergedTarget = existing.entry.inspectTarget.copy(
                hintId = mergedHintId,
                title = preferredTitle,
                role = preferredRole ?: existing.entry.inspectTarget.role,
                prompt = existing.entry.inspectTarget.prompt ?: entry.inspectTarget.prompt,
                fallbackEntries = (existing.entry.inspectTarget.fallbackEntries + entry.inspectTarget.fallbackEntries).takeLast(12),
            )
            existing.entry = existing.entry.copy(
                title = preferredTitle,
                role = preferredRole,
                summary = preferredSummary,
                result = entry.result ?: existing.entry.result,
                agentHintId = mergedHintId,
                inspectTarget = mergedTarget,
            )
            existing.activityCount = nextActivityCount
            if (activityPath != null && existing.agentPath == null) existing.agentPath = activityPath
            if (isTerminal) {
                existing.status = eventStatus
                existing.hasExplicitTerminal = true
            } else if (!existing.hasExplicitTerminal) {
                existing.status = eventStatus
            } else if (eventStatus == ItemStatus.RUNNING && isCodexSubagentActivityName(cleanName) && sessionRunning && inCurrentTurn) {
                // 同一子代理在当前轮次被再次唤醒交互时重新进入运行中
                existing.status = ItemStatus.RUNNING
                existing.hasExplicitTerminal = false
            }
        }
    }

    return groups.values.map { acc ->
        val stillLiveChild = acc.entry.agentHintId != null && acc.entry.agentHintId in liveChildIds
        val finalStatus = if (acc.status == ItemStatus.RUNNING && !sessionRunning && !stillLiveChild) {
            ItemStatus.COMPLETED
        } else {
            acc.status
        }
        val finalSummary = if (acc.activityCount > 1 && acc.entry.source == NativeSubagentSource.CODEX) {
            val base = acc.entry.summary
            if (base.contains("次活动")) base else "$base · ${acc.activityCount} 次活动"
        } else {
            acc.entry.summary
        }
        acc.entry.copy(status = finalStatus, summary = finalSummary)
    }
}

internal fun countRunningNativeSubagents(
    items: List<TimelineItem>,
    sessionRunning: Boolean,
    liveChildIds: Set<String> = emptySet(),
    engine: EngineKind? = null,
): Int = aggregateNativeSubagents(items, sessionRunning, liveChildIds, engine).count { it.status == ItemStatus.RUNNING }

internal fun buildSessionAgentsDrawerSnapshot(
    currentKey: ConversationKey,
    allConversations: Map<ConversationKey, ConversationState>,
    activeDelegations: List<ActiveDelegationInfo>,
    pendingRequests: List<PendingRequest>,
): SessionAgentsDrawerSnapshot {
    val currentState = allConversations[currentKey]
    val parentKey = currentState?.summary?.parent
    val rootKey = parentKey ?: currentKey
    val rootState = allConversations[rootKey]

    val pendingDelegations = pendingRequests
        .filterIsInstance<PendingRequest.Delegation>()
        .filter { it.conversation == rootKey || it.conversation == currentKey }

    val runningDelegations = activeDelegations
        .filter { it.parent == rootKey }
        .sortedWith(compareByDescending<ActiveDelegationInfo> { it.awaitingApproval }.thenByDescending { it.startedAtMs })

    val otherRunningDelegations = activeDelegations
        .filter { it.parent != rootKey }
        .sortedWith(compareByDescending<ActiveDelegationInfo> { it.awaitingApproval }.thenByDescending { it.startedAtMs })

    val trackedChildren = runningDelegations.mapNotNull { it.child }.toSet()
    val untrackChildren = allConversations.values
        .filter {
            it.summary.parent == rootKey &&
                it.summary.parentKind != ConversationParentKind.FORK &&
                it.summary.key !in trackedChildren
        }

    val runningOrphanChildren = untrackChildren
        .filter { it.running }
        .sortedByDescending { it.summary.updatedAt }

    val finishedChildren = untrackChildren
        .filterNot { it.running }
        .sortedByDescending { it.summary.updatedAt }

    val rawItems = buildList {
        rootState?.items?.let(::addAll)
        if (currentKey != rootKey) {
            val seen = mapTo(HashSet()) { it.id }
            currentState?.items?.forEach { if (seen.add(it.id)) add(it) }
        }
    }
    val sessionRunning = rootState?.running == true || currentState?.running == true
    val liveChildIds = buildSet {
        runningDelegations.mapNotNullTo(this) { it.child?.id }
        runningOrphanChildren.mapTo(this) { it.summary.key.id }
    }
    val nativeSubagents = aggregateNativeSubagents(rawItems, sessionRunning, liveChildIds, currentKey.engine)

    val runningNative = nativeSubagents.filter { it.status == ItemStatus.RUNNING }.asReversed()
    val finishedNative = nativeSubagents.filterNot { it.status == ItemStatus.RUNNING }.asReversed()

    return SessionAgentsDrawerSnapshot(
        currentKey = currentKey,
        rootKey = rootKey,
        parentKey = parentKey,
        pendingDelegations = pendingDelegations,
        runningDelegations = runningDelegations,
        runningOrphanChildren = runningOrphanChildren,
        runningNativeSubagents = runningNative,
        otherRunningDelegations = otherRunningDelegations,
        finishedChildren = finishedChildren,
        finishedNativeSubagents = finishedNative,
    )
}

/** 判别水平拖拽意图：避免垂直滚动列表与轻微斜滑误触右侧边栏。 */
internal fun isHorizontalDrawerDrag(dx: Float, dy: Float, touchSlopPx: Float): Boolean =
    abs(dx) > touchSlopPx && abs(dx) > abs(dy) * 1.35f

/** 松手后决定右侧边栏吸附展开或收起：支持快速轻扫（fling）与拖动距离阈值。 */
internal fun shouldOpenDrawerOnRelease(openFraction: Float, velocityPxPerSec: Float): Boolean = when {
    velocityPxPerSec <= -420f -> true
    velocityPxPerSec >= 420f -> false
    else -> openFraction >= 0.28f
}
