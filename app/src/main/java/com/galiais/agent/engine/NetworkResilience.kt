package com.galiais.agent.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal const val MAX_AGENT_NETWORK_RETRIES = 10

/** 非网络类轮次失败后的自动重试：最多 5 次，每次间隔 5 秒。 */
internal const val MAX_AGENT_FAILURE_RETRIES = 5
internal const val AGENT_FAILURE_RETRY_DELAY_MS = 5_000L

internal val AGENT_NETWORK_RETRY_DELAYS_MS: LongArray = longArrayOf(
    2_000L, 4_000L, 7_000L, 10_000L, 15_000L,
    22_000L, 30_000L, 40_000L, 50_000L, 60_000L,
)

internal const val NETWORK_CONTINUATION_PROMPT =
    "上一轮请求因网络波动中断，请直接从中断处继续完成上一条用户请求，严禁重复已完成的推理、步骤或已输出的回复内容。"

internal const val FAILURE_CONTINUATION_PROMPT =
    "上一轮请求执行失败，请直接继续完成上一条用户请求，严禁重复已完成的推理、步骤或已输出的回复内容。"

internal const val PAUSE_RESUME_CONTINUATION_PROMPT =
    "任务已恢复，请直接从刚才暂停的位置继续执行并完成上一条用户请求，严禁重复已完成的推理、步骤或已输出的内容。"

private val WHITESPACE_COLLAPSE_RE = Regex("\\s+")

/** 判断某条用户消息是否属于断连自动续跑或暂停恢复下发的内部合成提示词（不应在聊天时间线中渲染为真实用户气泡）。 */
internal fun isSyntheticNetworkContinuationPrompt(text: String?): Boolean {
    val s = text?.trim().orEmpty()
    return s.startsWith("上一轮请求因网络波动中断，请直接从中断处继续完成上一条用户请求") ||
        s.startsWith("上一轮请求在流式传输或生成大工具调用时连接中断") ||
        s.startsWith("上一轮请求执行失败，请直接继续完成上一条用户请求") ||
        s.startsWith("任务已恢复，请直接从刚才暂停的位置继续执行并完成上一条用户请求")
}

private val SYNTHETIC_USER_INTERRUPT_RE = Regex(
    """^(?:\[Request interrupted(?:\s+by\s+user[^\]]*|:[^\]]*)\]|\[This turn ended before it finished\.?\]|\[(?:Agent|Tool) call (?:interrupted|did not complete|skipped|result not in this copy):[^\]]*\]|\[(?:Turn|Request|Response|Generation|Task|Execution)\s+(?:interrupted|aborted|cancelled|canceled)(?:\s+by\s+user)?\.?\]|\[(?:Interrupted|Aborted|Cancelled|Canceled)(?:\s+by\s+user)?\.?\]|The user doesn't want to take this action right now\.\s*STOP what you are doing and wait for the user to tell you how to proceed\.?)$""",
    RegexOption.IGNORE_CASE,
)

private val USER_INITIATED_INTERRUPT_MARKER_RE = Regex(
    """^\[(?:Request\s+)?(?:interrupted|aborted|cancelled|canceled)\s+by\s+user[^\]]*\]$""",
    RegexOption.IGNORE_CASE,
)

private val SYNTHETIC_ASSISTANT_INTERRUPT_OR_PLACEHOLDER_RE = Regex(
    """^(?:API\s+Error:\s*)?(?:Request\s+was\s+aborted|Request\s+(?:aborted|cancelled|canceled|interrupted)(?:\s+by\s+user)?|Operation\s+(?:aborted|cancelled|canceled)|Execution\s+(?:aborted|cancelled|canceled|interrupted)|Turn\s+(?:aborted|cancelled|canceled|interrupted)(?:\s+by\s+user)?|(?:Aborted|Cancelled|Canceled|Interrupted)\s+by\s+user|No\s+response\s+requested)\.?$""",
    RegexOption.IGNORE_CASE,
)

private val SYNTHETIC_WRAPPER_OPEN_TAG_RE = Regex(
    """^<(local-command-caveat|local-command-stdout|local-command-stderr|task-notification|system-reminder|system-note|turn_aborted|environment_context|in-app-browser-context|permissions instructions|collaboration_mode|skills_instructions|subagent_notification|user_shell_command|recommended_plugins_instructions|agent_message_board_notification|internal_model_context|hook_prompt|user_instructions|multi_agent_[a-z0-9_]+)(?:\s[^>]*)?>""",
    RegexOption.IGNORE_CASE,
)

/** 判断整条消息是否完全由一个或多个内部 Harness XML 包装块构成（不含真实用户文本）。 */
internal fun isOnlySyntheticHarnessWrapperBlocks(text: String?): Boolean {
    var rest = text?.trim().orEmpty()
    if (rest.isEmpty() || rest[0] != '<') return false
    var count = 0
    while (rest.isNotEmpty()) {
        val m = SYNTHETIC_WRAPPER_OPEN_TAG_RE.find(rest) ?: return false
        val tagName = m.groupValues[1]
        val closeTag = "</$tagName>"
        val closeIdx = rest.indexOf(closeTag, startIndex = m.range.last + 1, ignoreCase = true)
        if (closeIdx < 0) return false
        rest = rest.substring(closeIdx + closeTag.length).trimStart()
        count++
    }
    return count > 0
}

/** 识别 Claude Code / Codex / 通用 Agent 写入的「用户主动中断」合成标记（如 `[Request interrupted by user]`）。 */
internal fun isUserInitiatedInterruptMarkerText(text: String?): Boolean {
    val s = text?.trim().orEmpty()
    return s.isNotEmpty() && USER_INITIATED_INTERRUPT_MARKER_RE.matches(s)
}

/** 识别各 Agent 写入的合成中断/中止/空响应占位文本（全句锚定，不误伤正常对话）。 */
internal fun isSyntheticInterruptMarkerText(text: String?): Boolean {
    val s = text?.trim().orEmpty()
    if (s.isEmpty() || s.length > 480) return false
    return SYNTHETIC_USER_INTERRUPT_RE.matches(s) || SYNTHETIC_ASSISTANT_INTERRUPT_OR_PLACEHOLDER_RE.matches(s)
}

/**
 * 统一识别不应渲染为真实用户气泡的合成消息：
 * 1) 断连自动续跑 / 暂停恢复的内部提示词；
 * 2) Claude Code / 通用 Agent 在中断、工具跳过、会话异常终止时写入的合成 `user` 标记（如 `[Request interrupted by user]`）；
 * 3) Claude Code / Codex 写入的纯内部 XML 包装块（如 `<turn_aborted>`、`<local-command-stdout>`、`<system-reminder>` 等）。
 */
internal fun isSyntheticNonUserTimelineMessage(text: String?): Boolean {
    val s = text?.trim().orEmpty()
    if (s.isEmpty()) return false
    return isSyntheticNetworkContinuationPrompt(s) ||
        SYNTHETIC_USER_INTERRUPT_RE.matches(s) ||
        isOnlySyntheticHarnessWrapperBlocks(s)
}

private fun isCommittedTurnBoundaryItem(item: TimelineItem): Boolean =
    item is TimelineItem.CommandRun ||
        item is TimelineItem.FileEdit ||
        item is TimelineItem.ToolCall ||
        item is TimelineItem.Delegation ||
        item is TimelineItem.Plan ||
        item is TimelineItem.InteractionReceipt

/**
 * 当单步流式请求因断连/EOF 触发内部重试或外层重连时，回滚当前未提交步骤（即最后一个已落地工具/计划卡之后）
 * 产生的全部思考块与半截回复文本，保留前序已落地工具步骤的思考与输出，杜绝多次重试叠加成重复推理墙和重复回复。
 *
 * [uncommittedItemIds] 用于显式标出尚未真正提交/执行的流式条目（如 Claude 流式 `tool_use` 占位卡或
 * Codex 尚未收到 `item/completed` 的流式条目）：这些条目既不会充当已提交边界，也会随回滚一并移除。
 */
internal data class TimelineTurnRange(
    val userIdx: Int,
    val startIdx: Int,
    val endExclusive: Int,
    val nextUserId: String?,
)

/**
 * 定位指定用户消息所属轮次在时间线中的闭开区间 `[startIdx, endExclusive)` 及紧随其后的下一条用户消息 ID。
 * 未指定或未找到 [targetUserMessageId] 时回退到最后一条用户消息所在轮次。
 */
internal fun resolveTurnSliceRange(
    items: List<TimelineItem>,
    targetUserMessageId: String? = null,
): TimelineTurnRange {
    val userIdx = if (!targetUserMessageId.isNullOrBlank()) {
        items.indexOfLast { it is TimelineItem.UserMessage && it.id == targetUserMessageId }
            .takeIf { it >= 0 }
            ?: items.indexOfLast { it is TimelineItem.UserMessage }
    } else {
        items.indexOfLast { it is TimelineItem.UserMessage }
    }
    val startIdx = if (userIdx >= 0) userIdx + 1 else 0
    var endExclusive = items.size
    var nextUserId: String? = null
    for (i in startIdx until items.size) {
        val candidate = items[i]
        if (candidate is TimelineItem.UserMessage) {
            endExclusive = i
            nextUserId = candidate.id
            break
        }
    }
    return TimelineTurnRange(userIdx = userIdx, startIdx = startIdx, endExclusive = endExclusive, nextUserId = nextUserId)
}

internal fun discardUncommittedTurnStepItems(
    items: List<TimelineItem>,
    discardThought: Boolean = true,
    discardMessage: Boolean = true,
    uncommittedItemIds: Set<String> = emptySet(),
    targetUserMessageId: String? = null,
): List<TimelineItem> {
    val range = resolveTurnSliceRange(items, targetUserMessageId)
    if (range.userIdx < 0 || range.startIdx >= range.endExclusive) return items
    var lastCommittedIdx = range.userIdx
    for (idx in range.startIdx until range.endExclusive) {
        val item = items[idx]
        if (isCommittedTurnBoundaryItem(item) && item.id !in uncommittedItemIds) {
            lastCommittedIdx = idx
        }
    }
    var changed = false
    val out = ArrayList<TimelineItem>(items.size)
    for (idx in items.indices) {
        val item = items[idx]
        if (idx < range.startIdx || idx >= range.endExclusive) {
            out += item
            continue
        }
        if (item.id in uncommittedItemIds) {
            changed = true
            continue
        }
        if (idx <= lastCommittedIdx) {
            out += item
            continue
        }
        val drop = when (item) {
            is TimelineItem.Reasoning -> discardThought
            is TimelineItem.AgentMessage -> discardMessage
            else -> false
        }
        if (drop) {
            changed = true
        } else {
            out += item
        }
    }
    return if (changed) out else items
}

/**
 * 对回合内已完结的推理块与助手回复执行幂等去重：
 * 1) 过滤文本完全相同的重复 Reasoning 块；
 * 2) 同一步骤（中间无已落地工具/计划卡）内，若截断前缀思考被更完整的重试思考包含（前缀长度 >= 24），保留完整版本并移除残缺前缀；
 * 3) 助手回复仅按消息 ID 合并重放，不裁剪不同消息中的重复文本。
 *
 * [allTurns]=false 时仅处理指定用户回合（默认最后一条用户回合，适合流式热路径）；[allTurns]=true 时逐轮清洗整页历史。
 */
internal fun deduplicateTurnReasoningAndReplies(
    items: List<TimelineItem>,
    allTurns: Boolean = false,
    targetUserMessageId: String? = null,
): List<TimelineItem> {
    if (items.size <= 1) return items
    if (!allTurns) {
        val range = resolveTurnSliceRange(items, targetUserMessageId)
        if (range.userIdx < 0 || range.startIdx >= range.endExclusive) return items
        val slice = items.subList(range.startIdx, range.endExclusive)
        val dedupedSlice = deduplicateTurnSlice(slice)
        if (dedupedSlice === slice) return items
        val out = ArrayList<TimelineItem>(items.size - slice.size + dedupedSlice.size)
        for (i in 0 until range.startIdx) out += items[i]
        out.addAll(dedupedSlice)
        for (i in range.endExclusive until items.size) out += items[i]
        return out
    }
    var changed = false
    val out = ArrayList<TimelineItem>(items.size)
    var segmentStart = 0
    for (i in items.indices) {
        if (items[i] is TimelineItem.UserMessage) {
            if (i > segmentStart) {
                val seg = items.subList(segmentStart, i)
                val deduped = deduplicateTurnSlice(seg)
                if (deduped !== seg) changed = true
                out.addAll(deduped)
            }
            out += items[i]
            segmentStart = i + 1
        }
    }
    if (segmentStart < items.size) {
        val seg = items.subList(segmentStart, items.size)
        val deduped = deduplicateTurnSlice(seg)
        if (deduped !== seg) changed = true
        out.addAll(deduped)
    }
    return if (changed) out else items
}

private fun deduplicateTurnSlice(slice: List<TimelineItem>): List<TimelineItem> {
    if (slice.size <= 1) return slice
    val seenReasoning = HashSet<String>()
    val stepReasoningEntries = ArrayList<Pair<Int, String>>()
    val agentMessageIndices = HashMap<String, Int>()
    var changed = false
    val out = ArrayList<TimelineItem?>(slice.size)
    for (item in slice) {
        when (item) {
            is TimelineItem.Reasoning -> {
                if (item.streaming) {
                    out += item
                } else {
                    val norm = item.summaryText.trim().replace(WHITESPACE_COLLAPSE_RE, " ")
                    if (norm.isEmpty()) {
                        out += item
                    } else if (norm in seenReasoning) {
                        changed = true
                    } else if (norm.length >= 24 && stepReasoningEntries.any { (_, priorNorm) -> priorNorm.startsWith(norm) }) {
                        // 当前块是同一步骤已有更完整思考的截断前缀，直接丢弃。
                        changed = true
                    } else {
                        // 若同一步骤此前残留了被本块完整覆盖的截断前缀，移除旧残缺前缀并保留更完整的重试版本。
                        val superseded = stepReasoningEntries.filter { (_, priorNorm) ->
                            priorNorm.length >= 24 && norm.startsWith(priorNorm)
                        }
                        if (superseded.isNotEmpty()) {
                            for ((priorIdx, _) in superseded) {
                                out[priorIdx] = null
                            }
                            stepReasoningEntries.removeAll(superseded.toSet())
                            changed = true
                        }
                        seenReasoning.add(norm)
                        stepReasoningEntries.add(out.size to norm)
                        out += item
                    }
                }
            }
            is TimelineItem.AgentMessage -> {
                val priorIndex = item.id.takeIf { it.isNotBlank() }?.let(agentMessageIndices::get)
                if (priorIndex == null) {
                    if (item.id.isNotBlank()) agentMessageIndices[item.id] = out.size
                    out += item
                } else {
                    val prior = out[priorIndex] as? TimelineItem.AgentMessage
                    if (prior?.streaming != false || !item.streaming) out[priorIndex] = item
                    changed = true
                }
            }
            else -> {
                if (isCommittedTurnBoundaryItem(item)) {
                    stepReasoningEntries.clear()
                }
                out += item
            }
        }
    }
    return if (changed) out.filterNotNull() else slice
}

private val NON_RETRYABLE_ERROR_RE = Regex(
    """\b(400|401|402|403|404|422)\b|invalid[_\s-]?api[_\s-]?key|unauthorized|forbidden|authentication\s*(error|failed)|token_revoked|api_key_auth_disabled|not\s+logged\s+in|permission[_\s-]?denied|insufficient[_\s-]?quota|credit\s*balance|billing|payment\s*required|context[_\s-]?length|maximum\s*context|prompt\s*is\s*too\s*long|invalid[_\s-]?request|model[_\s-]?not[_\s-]?found|not[_\s-]?found[_\s-]?error|user[_\s-]?(cancel|interrupt|abort)|aborted\s*by\s*user|turn\s*interrupted|session\s*interrupted|interrupted\s*by\s*user|cancelled\s*by\s*user|canceled\s*by\s*user""",
    RegexOption.IGNORE_CASE,
)

/** 代理/网关用网页（登录页、错误页）代替 API 响应：属于链路问题，不能当成模型输出或登录失效。 */
private val AGENT_HTML_REPLY_RE = Regex(
    """<!doctype\s+html|^\s*<html\b|a web page, not an API reply|unexpected token\s*'?<""",
    RegexOption.IGNORE_CASE,
)

private val AGENT_AUTH_FAILURE_RE = Regex(
    """token_revoked|api_key_auth_disabled|not\s+logged\s+in|invalid[_\s-]?api[_\s-]?key|unauthorized|authentication\s*(error|failed)|\b401\b|\b403\b""",
    RegexOption.IGNORE_CASE,
)

private val RETRYABLE_NETWORK_ERROR_RE = Regex(
    """unexpected\s*eof|\beof\b|econnreset|econnrefused|econnaborted|etimedout|epipe|ehostunreach|enetunreach|enetdown|enonet|enotfound|eai_again|eperm|und_err_socket|und_err_connect_timeout|und_err_headers_timeout|und_err_body_timeout|und_err_closed|hpe_invalid_eof_state|err_stream_premature_close|premature\s*close|socket\s*hang\s*up|connection\s*(reset|closed|refused|aborted|dropped|lost|terminated|timed?\s*out)|stream\s*(disconnected|closed|reset|error|interrupted|reading\s*error|ended\s*unexpectedly|idle\s*timeout)|reconnecting|failed\s*to\s*reconnect|disconnected\s*before|http2:|goaway|rst_stream|protocol_error|enhance_your_calm|tls\s*handshake|ssl\s*(error|handshake|eof|unexpected)|fetch\s*failed|error\s*sending\s*request|network\s*(error|timeout|unreachable|changed|disconnected|is\s*unreachable)|no\s*route\s*to\s*host|broken\s*pipe|timed?\s*out|timeout|overloaded|\b(408|429|500|502|503|504|520|521|522|523|524|529)\b|bad\s*gateway|service\s*unavailable|gateway\s*timeout|rate\s*limit|too\s*many\s*requests|网络|连接已断开|连接被重置|连接超时|流式连接|超时|代理|断网""",
    RegexOption.IGNORE_CASE,
)

private val NETWORK_WAIT_REQUIRED_RE = Regex(
    """\b(eperm|econnaborted|enetunreach|ehostunreach|enetdown|enonet|enotfound|eai_again)\b|operation\s*not\s*permitted|network\s*is\s*unreachable|no\s*route\s*to\s*host|no\s*internet|offline|temporary\s*failure\s*in\s*name\s*resolution|getaddrinfo|dns\s*(lookup|resolution|error|failed)|域名解析|网络不可达|无网络|网络被系统限制""",
    RegexOption.IGNORE_CASE,
)

private val TRANSIENT_NETWORK_FOCUS_RE = Regex(
    """网络波动|网络已恢复|等待连接恢复|正在重新连接|模型配置未加载|秒后重试|代理或\s*TLS|准备重试|正在重试|自动重试|自动重连|正在重连|秒后重连|连接已重建，正在继续生成|等待网络|等待锁屏解除|切换至\s*HTTP/1\.1|重建连接|后台网络受限|HTTP/2\s*流|流式连接|连接超时|连接被|域名解析|网络不可达|上游服务|上游网关|服务端限流""",
    RegexOption.IGNORE_CASE,
)

private val SOFT_WARNING_PREFIX_RE = Regex("""^⚠\uFE0F?[ \t]*""")
private val SOFT_WARNING_START_RE = Regex("""^⚠\uFE0F?(?:[ \t]|$|[A-Z0-9_])""", RegexOption.IGNORE_CASE)
private val MARKDOWN_HEADING_RE = Regex("""^#{1,6}\s""", RegexOption.MULTILINE)
private val GRPC_STATUS_PREFIX_RE = Regex(
    """^(?:FAILED_PRECONDITION|PERMISSION_DENIED|NOT_FOUND|INVALID_ARGUMENT|RESOURCE_EXHAUSTED|UNAUTHENTICATED|INTERNAL|UNAVAILABLE|DEADLINE_EXCEEDED|ABORTED|UNIMPLEMENTED|OUT_OF_RANGE|ALREADY_EXISTS|DATA_LOSS|UNKNOWN|CANCELLED)(?:\s*\(\s*code\s*\d+\s*\))?(?:\s*[:：]|\s|$)""",
    RegexOption.IGNORE_CASE,
)
private val GRPC_STATUS_WITH_CODE_RE = Regex(
    """^(?:FAILED_PRECONDITION|PERMISSION_DENIED|NOT_FOUND|INVALID_ARGUMENT|RESOURCE_EXHAUSTED|UNAUTHENTICATED|INTERNAL|UNAVAILABLE|DEADLINE_EXCEEDED|ABORTED|UNIMPLEMENTED)\s*\(\s*code\s*[45]\d{2}\s*\)\s*[:：]""",
    RegexOption.IGNORE_CASE,
)
private val API_ERROR_STATUS_PREFIX_RE = Regex(
    """^API\s+Error:\s*(?:[45]\d{2}\b|Request\s+was\s+aborted|Connection\b|Stream\b|Network\b|Timeout\b|Timed\s+out\b|Overloaded\b|Rate\s*limit\b|Terminated\b|Internal\b|Invalid\b|Unauthorized\b|Forbidden\b|Authentication\b|Permission\b|Quota\b|Billing\b|Execution\b|Unknown\b|Unexpected\b|Cannot\b|Could\s+not\b|Failed\b|Unable\b|Tool\b|Model\b|Prompt\b|Context\b|\{)""",
    RegexOption.IGNORE_CASE,
)
private val EDE_DIAGNOSTIC_PREFIX_RE = Regex("""^\[ede_diagnostic\](?:\s|$)""", RegexOption.IGNORE_CASE)
private val ENGINE_ERROR_NOTICE_PREFIX_RE = Regex(
    """^(?:(?:Claude\s*Code|Codex|Antigravity|Pi)\s*(?:本轮失败|执行失败|出错|失败)\s*[:：]\s*|.*已自动重试\s*\d+\s*次(?:（[^）]+）)?仍失败\s*[:：]\s*|进程非零退出(?:（\d+）\s*[:：]|\s*·\s*\d+\s*·)\s*|消息未发送\s*[:：]\s*)""",
    RegexOption.IGNORE_CASE,
)
private val SHORT_ERROR_SIGNAL_RE = Regex(
    """^(?:(?:API\s+Error|Error|HTTP\s*[45]\d{2}|FAILED_PRECONDITION|PERMISSION_DENIED|NOT_FOUND|INVALID_ARGUMENT|RESOURCE_EXHAUSTED|UNAUTHENTICATED|INTERNAL|UNAVAILABLE|DEADLINE_EXCEEDED|ABORTED)\b|\[ede_diagnostic\](?:\s|$))|\b(?:400|401|402|403|404|408|422|429|500|502|503|504|529|unauthorized|forbidden|overloaded|timeout|timed\s*out|aborted|cancelled|canceled|rate\s*limit|invalid\s+api\s+key|credit\s+balance|prompt\s+is\s+too\s+long|context\s+length)\b|失败|错误|超时|中断|限流|无权限|未授权""",
    RegexOption.IGNORE_CASE,
)
private val SOFT_UNPREFIXED_NETWORK_RE = Regex(
    """(?:^there\s+was\s+a\s+network\s+issue\s+connecting\s+to\s+the\s+server)|^(?:(?:error|rpc\s+error|internal\s+error)\s*[:：]\s*)?(?:failed\s+to\s+construct\s+executor\b[\s\S]*unknown\s+model\s+key|unknown\s+model\s+key\s+MODEL_[A-Z0-9_]+|failed\s+to\s+get\s+model\s+(?:config|infos)|failed\s+to\s+get\s+load\s+code\s+assist\s+response)|^(?:network\s+(?:error|issue)|connection\s+(?:reset|aborted|refused|closed|lost|error)|stream\s+(?:reading\s+error|disconnected|closed)|unexpected\s+eof|service\s+unavailable|bad\s+gateway|gateway\s+timeout)\b""",
    RegexOption.IGNORE_CASE,
)
private val SOFT_WARNING_ERROR_BODY_RE = Regex(
    """^(?:(?:api|http|rpc|grpc|transport|internal|server|network|request|stream|model|auth(?:entication)?|permission|quota|rate\s*limit|billing|execution|executor|agent|provider|upstream|gateway|proxy|client|system|runtime|unknown)\s+)*error\b|^(?:http|status|code)\s*[45]\d{2}\b|^(?:failed\s+to\b|unable\s+to\b|could\s+not\b|cannot\b|invalid\b|unauthorized\b|forbidden\b|unauthenticated\b|permission\s+denied\b|access\s+denied\b|rate\s*limit|too\s+many\s+requests|quota\b|insufficient\b|overloaded\b|service\s+unavailable|bad\s+gateway|gateway\s+timeout|request\s+(?:failed|timed?\s*out|rejected|cancelled|canceled|blocked|denied|exceeded)|model\s+(?:not\s+found|is\s+not|unavailable|overloaded|capacity|error)|user\s+location|your\s+(?:location|region|account|quota|limit|plan|api\s*key)|you\s+have\s+(?:reached|exceeded)|context\s+(?:length|window|limit)|token\s+limit|prompt\s+(?:is\s+too\s+long|too\s+long)|there\s+was\s+(?:a|an)\s+|an\s+error\s+occurred|something\s+went\s+wrong|high\s+traffic|temporarily\s+unavailable|unexpected\s+eof|connection\s+|stream\s+|network\s+|timed?\s*out\b|timeout\b|safety\s+filter|content\s+blocked|policy\s+violation)""",
    RegexOption.IGNORE_CASE,
)
private val SOFT_WARNING_ERROR_DETAIL_RE = Regex(
    """\((?:code|status|http)\s*[45]\d{2}\)|not\s+supported\s+for\s+(?:the\s+)?api|not\s+eligible\s+for\s+this\s+service|requested\s+entity\s+was\s+not\s+found|invalid\s+api\s+key|api\s+key\s+(?:is\s+)?(?:invalid|expired|missing|revoked)|quota\s+exceeded|rate\s+limit\s+exceeded|model\s+not\s+found|unknown\s+model\s+key|please\s+try\s+again|try\s+again\s+later""",
    RegexOption.IGNORE_CASE,
)
private val SOFT_WARNING_BARE_ZH_ERROR_RE = Regex("""失败|错误|异常|超时|不可用|受限|不支持|配额|额度|限流|无权限|未授权|已过期|被拒绝""")

private val AGY_QUOTA_NOTICE_LEAD_RE = Regex(
    """^⚠️? (?:(?:Individual|Third-party|Weekly) quota reached|(?:5-hour|Weekly) (?:third-party )?(?:(?:usage|quota) )?limit reached|(?:Third-party (?:usage|quota)|Usage|Quota) limit reached|You have exhausted your (?:quota|capacity) on this model|Your organization's prepaid balance is insufficient)\b""",
)
private val AGY_QUOTA_WORDS_RE = Regex(
    """(?:individual|third-party|weekly) quota reached|exhausted your (?:quota|capacity) on this model|RESOURCE_EXHAUSTED|exceeded your current quota|quota exceeded for|(?:(?:5-hour|weekly) (?:third-party )?|(?:usage|quota) )limit reached|prepaid balance is insufficient""",
    RegexOption.IGNORE_CASE,
)
private val AGY_RETRY_NOTICE_RE = Regex("""^️?\s*⚠️? Model produced invalid output\.\s*$""")
private val AGY_MEDIA_BUDGET_RE = Regex("""^(?:️?\s*)?⚠️? ?agent executor error: [^\n]*?\bmediaresolve: request inline media budget exceeded\b""")
private val AGY_EXECUTOR_API_ERROR_RE = Regex(
    """^(?:⚠️? )?(agent executor error: [^\n]*?Error (\d{3}), Message: ([^\n]*?)), Status: ([A-Z_]+)(?:, Details: ([^\n]*))?$""",
)
private val AGY_MISSING_PLAN_MODEL_RE = Regex("""^(?:⚠️? )?failed to construct executor: plan model not specified(?:; you must specify a valid model)?$""")
private val AGY_PLACEHOLDER_MODEL_KEY_RE = Regex("""\bunknown model key MODEL_PLACEHOLDER_[A-Za-z0-9_]+\b""")
private val AGY_KEY_REASON_RE = Regex("""\breason:API_KEY_[A-Z_]+|"reason"\s*:\s*"API_KEY_[A-Z_]+"""")
private val AGY_VERIFICATION_REASON_RE = Regex("""\breason:VALIDATION_REQUIRED\b|"reason"\s*:\s*"VALIDATION_REQUIRED"""")
private val AGY_HTTP_403_RE = Regex("""\(403\)|\b(?:Error|code|status|HTTP) 403\b|"code"\s*:\s*403\b""", RegexOption.IGNORE_CASE)
private val AGY_PERMISSION_DENIED_RE = Regex("""\bPERMISSION_DENIED\b""")
private val AGY_PREDICTION_PERMISSION_RE = Regex("""(?<![A-Za-z0-9._-])aiplatform\.endpoints\.predict(?![A-Za-z0-9._-])""")
private val AGY_TURN_FAILURE_LEAD_RE = Regex(
    """^(?:⚠️?\s*)?(?:Agent execution error: failed to create Gemini client:|API key not valid\.|Agent connection was lost and could not be re-established:|request failed \(code 4\d{2}\)|request failed with status 4\d{2}|request failed with empty body \(code 4\d{2}\))""",
)

/** Antigravity 配额耗尽通知（账号/模型额度用尽），不可重试，直接提示用户。 */
internal fun isAgyQuotaNotice(text: String?): Boolean {
    val s = text?.trim().orEmpty()
    if (s.isEmpty() || s.length > 2048 || s.contains('\n')) return false
    return AGY_QUOTA_NOTICE_LEAD_RE.containsMatchIn(s)
}

/** Antigravity 1.5+ 空回复重试提示，可重试。 */
internal fun isAgyRetryNotice(text: String?): Boolean {
    val s = text?.trim().orEmpty()
    if (s.isEmpty() || s.length > 200) return false
    return AGY_RETRY_NOTICE_RE.containsMatchIn(s)
}

internal fun isAgyMediaBudgetError(text: String?): Boolean {
    val s = text?.trim().orEmpty()
    if (s.isEmpty() || s.length > 16384) return false
    return AGY_MEDIA_BUDGET_RE.containsMatchIn(s)
}

internal fun isAgyCorruptedThoughtSignature(text: String?): Boolean {
    val s = text.orEmpty()
    return s.contains("Corrupted thought signature") && Regex("""\b(?:INVALID_ARGUMENT|code 400|Error 400)\b""").containsMatchIn(s)
}

internal fun isAgyVerificationError(text: String?): Boolean {
    val s = text.orEmpty()
    if (s.isEmpty() || s.length > 16384) return false
    return AGY_PERMISSION_DENIED_RE.containsMatchIn(s) && AGY_VERIFICATION_REASON_RE.containsMatchIn(s)
}

internal fun isAgyPredictionPermissionDenied(text: String?): Boolean {
    val s = text.orEmpty()
    if (s.isEmpty() || s.length > 16384) return false
    return AGY_PREDICTION_PERMISSION_RE.containsMatchIn(s) && AGY_HTTP_403_RE.containsMatchIn(s) &&
        AGY_PERMISSION_DENIED_RE.containsMatchIn(s) &&
        !AGY_VERIFICATION_REASON_RE.containsMatchIn(s) && !AGY_KEY_REASON_RE.containsMatchIn(s)
}

/** Antigravity 原生会话已损坏/丢失（重建失败、缺计划模型、占位模型键、思考签名损坏、媒体预算超限），需新建会话续聊。 */
internal fun isAgySessionLostNotice(text: String?): Boolean {
    val s = text?.trim().orEmpty()
    if (s.isEmpty()) return false
    if (AGY_MEDIA_BUDGET_RE.containsMatchIn(s)) return true
    if (AGY_MISSING_PLAN_MODEL_RE.containsMatchIn(s)) return true
    if (AGY_PLACEHOLDER_MODEL_KEY_RE.containsMatchIn(s)) return true
    if (s.contains("Failed to rebuild agent: ")) return true
    if (isAgyCorruptedThoughtSignature(s)) return true
    return false
}

/** 把 Antigravity 原始错误改写为用户可读提示；非已知格式返回 null。 */
internal fun formatAgyErrorNotice(text: String?): String? {
    val raw = text?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val notice = raw.replace(Regex("""^⚠️? ?"""), "")
    if (isAgyVerificationError(notice)) return "需要完成 Google 账号验证（Verification Required），请先在浏览器中验证该账号后重试。"
    if (isAgyMediaBudgetError(raw)) {
        val m = Regex("""\bexceeds limit (\d{1,15})$""").find(raw)
        val bytes = m?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val mibValue = Math.round(bytes / 1048576.0 * 10) / 10.0
        val mib = if (bytes >= 1048576L && mibValue == Math.floor(mibValue)) "${mibValue.toLong()} MiB" else if (bytes >= 1048576L) "$mibValue MiB" else ""
        val limitText = if (mib.isNotEmpty()) "$mib 上限" else "单次请求上限"
        return "本会话中的图片或视频超过 Antigravity ${limitText}。请新建会话继续（需保留此前上下文时手动粘贴摘要）。"
    }
    if (AGY_PLACEHOLDER_MODEL_KEY_RE.containsMatchIn(notice) || AGY_MISSING_PLAN_MODEL_RE.containsMatchIn(raw)) {
        return "Antigravity 丢失了模型列表，请重新发送消息以重启并继续此会话。"
    }
    if (isAgyCorruptedThoughtSignature(notice)) {
        return "Antigravity 会话上下文已损坏（Corrupted thought signature），已尝试重建会话，请重新发送。"
    }
    if (notice.contains("Failed to rebuild agent: ")) {
        return "Antigravity 会话已失效（Failed to rebuild agent），已尝试新建会话继续。"
    }
    if (isAgyPredictionPermissionDenied(notice)) {
        return "Google 拒绝了 Antigravity 的预测权限（403 aiplatform.endpoints.predict），请检查账号权限或项目配置。"
    }
    if (isAgyQuotaNotice(raw)) return "Antigravity 配额已用尽：$notice"
    val m = AGY_EXECUTOR_API_ERROR_RE.matchEntire(notice)
    if (m != null) {
        val lead = m.groupValues[1]
        val code = m.groupValues[2]
        val message = m.groupValues[3].trim()
        val status = m.groupValues[4]
        val details = m.groups[5]?.value
        if (status == "PERMISSION_DENIED" && details != null && AGY_VERIFICATION_REASON_RE.containsMatchIn(details)) {
            return "需要完成 Google 账号验证（Verification Required），请先在浏览器中验证该账号后重试。"
        }
        if (details != null && AGY_KEY_REASON_RE.containsMatchIn(details)) {
            return "Google 拒绝了 API Key：${message.ifEmpty { status }}"
        }
        if (message.isEmpty()) return "Google 返回错误 $code（$status）。"
        val suffix = if (details != null) "\nStatus: $status\nDetails: $details" else "\nStatus: $status"
        return "$lead\n$message$suffix"
    }
    return null
}

/** 去除 Antigravity / ACP 错误消息前导的 `⚠` 符号，避免与红色错误卡片自带的告警图标重复。 */
internal fun stripSoftErrorPrefix(text: String): String =
    text.trim().replace(SOFT_WARNING_PREFIX_RE, "").trim()

/** 识别 Antigravity / ACP / CLI 等驱动以普通助手消息形式发出的软错误文本（含 400/403/404 gRPC/API 错误与瞬态网络错误）。 */
internal fun isSoftAgentErrorMessage(text: String?): Boolean {
    val clean = text?.trim().orEmpty()
    if (clean.isEmpty() || clean.length > 4000) return false
    if (isAgyQuotaNotice(clean) || isAgyMediaBudgetError(clean) || isAgySessionLostNotice(clean) || isAgyRetryNotice(clean)) return true
    if (isAgyVerificationError(clean) || isAgyPredictionPermissionDenied(clean)) return true
    if (clean.length <= 16384 && AGY_TURN_FAILURE_LEAD_RE.containsMatchIn(clean)) return true
    // 代理/网关返回网页代替 API 响应：不能当助手正文展示。
    if (clean.length <= 16384 && AGENT_HTML_REPLY_RE.containsMatchIn(clean)) return true
    if (SOFT_WARNING_START_RE.containsMatchIn(clean)) {
        val isBareWarning = clean.startsWith("⚠") && !clean.startsWith("⚠\uFE0F")
        val body = stripSoftErrorPrefix(clean)
        if (body.isEmpty()) return false
        if (GRPC_STATUS_PREFIX_RE.containsMatchIn(body)) return true
        if (MARKDOWN_HEADING_RE.containsMatchIn(body) || body.contains("```")) return false
        if (SOFT_WARNING_ERROR_BODY_RE.containsMatchIn(body) || SOFT_WARNING_ERROR_DETAIL_RE.containsMatchIn(body)) return true
        if (isBareWarning && !body.contains('\n') && body.length <= 300 && SOFT_WARNING_BARE_ZH_ERROR_RE.containsMatchIn(body)) return true
        return false
    }
    if (MARKDOWN_HEADING_RE.containsMatchIn(clean) || clean.contains("```")) return false
    if (GRPC_STATUS_WITH_CODE_RE.containsMatchIn(clean)) return true
    if (clean.length <= 2000 && (API_ERROR_STATUS_PREFIX_RE.containsMatchIn(clean) || EDE_DIAGNOSTIC_PREFIX_RE.containsMatchIn(clean))) return true
    if (clean.length <= 420 && SOFT_UNPREFIXED_NETWORK_RE.containsMatchIn(clean)) return true
    return false
}

private fun normalizeErrorCompareText(raw: String?): String =
    stripSoftErrorPrefix(raw.orEmpty())
        .replace(WHITESPACE_COLLAPSE_RE, " ")
        .trim()

private fun unwrapEngineErrorNoticeCore(normalizedNotice: String): String {
    var cur = normalizedNotice
    repeat(2) {
        val next = cur.replace(ENGINE_ERROR_NOTICE_PREFIX_RE, "").trim()
        if (next == cur || next.isEmpty()) return cur
        cur = next
    }
    return cur
}

/** 判断某条助手普通文本气泡是否与同轮次报错 Notice 内容重复（如 SDK / 上游网关既发错误文本又发失败事件）。 */
internal fun isDuplicateErrorAgentText(agentText: String?, errorDetail: String?): Boolean {
    val rawTrim = agentText?.trim().orEmpty()
    if (rawTrim.isEmpty() || rawTrim.length > 4000) return false
    if (MARKDOWN_HEADING_RE.containsMatchIn(rawTrim) || rawTrim.contains("```")) return false
    val cleanAgent = normalizeErrorCompareText(rawTrim)
    val cleanNotice = normalizeErrorCompareText(errorDetail)
    if (cleanAgent.isEmpty() || cleanNotice.isEmpty()) return false
    val coreNotice = unwrapEngineErrorNoticeCore(cleanNotice)
    if (cleanAgent.equals(cleanNotice, ignoreCase = true) || cleanAgent.equals(coreNotice, ignoreCase = true)) {
        return true
    }
    if (cleanNotice.contains(cleanAgent, ignoreCase = true) || coreNotice.contains(cleanAgent, ignoreCase = true)) {
        if (cleanAgent.length >= 12 || SHORT_ERROR_SIGNAL_RE.containsMatchIn(cleanAgent)) return true
    }
    if (coreNotice.length >= 12 &&
        cleanAgent.contains(coreNotice, ignoreCase = true) &&
        cleanAgent.length <= coreNotice.length + 160
    ) {
        return true
    }
    return false
}

/** 若助手正文末尾拼接了未包裹在代码块中的 `\n⚠ <错误>`，拆分为 `(正文, 错误文本)`。 */
internal fun splitTrailingSoftAgentError(text: String): Pair<String, String>? {
    if (!text.contains('⚠')) return null
    val trimmed = text.trim()
    if (trimmed.isEmpty() || isSoftAgentErrorMessage(trimmed)) return null
    val lines = text.split('\n')
    var inFence = false
    var candidateStart = -1
    for (i in lines.indices) {
        val lineTrim = lines[i].trim()
        if (lineTrim.startsWith("```")) {
            inFence = !inFence
            candidateStart = -1
            continue
        }
        if (!inFence && SOFT_WARNING_START_RE.containsMatchIn(lineTrim)) {
            candidateStart = i
        }
    }
    if (candidateStart <= 0) return null
    val body = lines.subList(0, candidateStart).joinToString("\n").trimEnd()
    val tail = lines.subList(candidateStart, lines.size).joinToString("\n").trim()
    if (body.isBlank() || !isSoftAgentErrorMessage(tail)) return null
    return body to stripSoftErrorPrefix(tail).ifBlank { tail }
}

/** 将一条静态 `AgentMessage` 规范化为正常回复或错误 `Notice`（含末尾拼接错误拆分为两条；过滤纯合成中断/空响应占位文本）。 */
internal fun normalizeSoftErrorAgentMessage(
    id: String,
    text: String,
    phase: String? = null,
    delivery: String? = null,
    aborted: Boolean = false,
    questions: List<Question> = emptyList(),
): List<TimelineItem> {
    if (questions.isNotEmpty()) {
        return listOf(TimelineItem.AgentMessage(id, text, streaming = false, phase = phase, questions = questions, aborted = aborted, delivery = delivery))
    }
    if (isSyntheticInterruptMarkerText(text)) {
        return emptyList()
    }
    if (isSoftAgentErrorMessage(text)) {
        return listOf(TimelineItem.Notice(id, stripSoftErrorPrefix(text).ifBlank { text.trim() }, error = true))
    }
    splitTrailingSoftAgentError(text)?.let { (body, err) ->
        return listOf(
            TimelineItem.AgentMessage(id, body, streaming = false, phase = phase, aborted = aborted, delivery = delivery),
            TimelineItem.Notice("$id-err", err, error = true),
        )
    }
    return listOf(TimelineItem.AgentMessage(id, text, streaming = false, phase = phase, aborted = aborted, delivery = delivery))
}

private val MID_TURN_TRACE_NOTICE_PREFIXES = listOf(
    "task-",
    "denied-",
    "claude-hook-",
    "compact-",
    "claude-rl-",
    "mcp-galiais-",
    "claude-plugin-errs-",
    "writes-lost-",
    "guardian-",
    "mcp-startup-",
    "codex-hook-",
    "hook-",
)

/**
 * 判断一条 Notice 是否属于轮次执行过程中的局部事件（后台任务完成/失败、单次工具权限/Hook 拦截、压缩与限流告警等）：
 * 这类通知应留在执行轨迹原始时间位并以紧凑折叠行展示，绝不提到轮次最底部拼成红墙，也不应把整轮误判为失败。
 */
fun isMidTurnTraceNotice(notice: TimelineItem.Notice): Boolean {
    if (!notice.error) return true
    val id = notice.id
    if (MID_TURN_TRACE_NOTICE_PREFIXES.any { id.startsWith(it) }) return true
    val trimmed = stripSoftErrorPrefix(notice.text).trimStart()
    return trimmed.startsWith("后台任务")
}

/**
 * 扫描最后一个回合或全部回合：
 * 1) 移除纯合成中断/空响应占位 `AgentMessage`；
 * 2) 将已定稿的软错误 `AgentMessage` 升级为错误 `Notice` 并去重告警前缀；
 * 3) 对同回合内已有错误 `Notice` 的情形，剥离与之内容重复的普通 `AgentMessage`（杜绝「除提示外还有一条文本」）；
 * 4) 对同回合内完全重复的 `Notice`（含重复的「已中断」/错误提示）幂等去重。
 */
internal fun normalizeSoftErrorTimelineItems(
    items: List<TimelineItem>,
    allTurns: Boolean = false,
): List<TimelineItem> {
    if (items.isEmpty()) return items
    val startIdx = if (allTurns) 0 else (items.indexOfLast { it is TimelineItem.UserMessage } + 1)
    if (startIdx >= items.size) return items
    var changed = false
    val pass1 = ArrayList<TimelineItem>(items.size)
    val seenTurnNoticeKeys = HashSet<Pair<Boolean, String>>()
    for (idx in items.indices) {
        val item = items[idx]
        if (item is TimelineItem.UserMessage) {
            seenTurnNoticeKeys.clear()
            pass1 += item
            continue
        }
        if (idx < startIdx) {
            if (item is TimelineItem.Notice) {
                val keyText = if (item.error) stripSoftErrorPrefix(item.text) else item.text.trim()
                seenTurnNoticeKeys.add(item.error to keyText)
            }
            pass1 += item
            continue
        }
        when {
            item is TimelineItem.AgentMessage && !item.streaming && item.questions.isEmpty() -> {
                if (isSyntheticInterruptMarkerText(item.text)) {
                    changed = true
                } else if (isSoftAgentErrorMessage(item.text)) {
                    changed = true
                    val errText = stripSoftErrorPrefix(item.text).ifBlank { item.text.trim() }
                    if (seenTurnNoticeKeys.add(true to errText)) {
                        pass1 += TimelineItem.Notice(item.id, errText, error = true)
                    }
                } else {
                    val split = splitTrailingSoftAgentError(item.text)
                    if (split != null) {
                        changed = true
                        pass1 += item.copy(text = split.first)
                        if (seenTurnNoticeKeys.add(true to split.second)) {
                            pass1 += TimelineItem.Notice("${item.id}-err", split.second, error = true)
                        }
                    } else {
                        pass1 += item
                    }
                }
            }
            item is TimelineItem.Notice -> {
                val clean = if (item.error) stripSoftErrorPrefix(item.text).ifBlank { item.text } else item.text.trim()
                val normalizedItem = if (item.error && clean != item.text) {
                    changed = true
                    item.copy(text = clean)
                } else item
                if (seenTurnNoticeKeys.add(item.error to clean)) {
                    pass1 += normalizedItem
                } else {
                    changed = true
                }
            }
            else -> pass1 += item
        }
    }
    // 二次扫描：若同回合内存在错误 Notice，剔除该回合中与错误提示重复的非流式普通助手文本气泡。
    val pass2Start = if (allTurns) 0 else (pass1.indexOfLast { it is TimelineItem.UserMessage } + 1)
    if (pass2Start < pass1.size) {
        val out = ArrayList<TimelineItem>(pass1.size)
        var cursor = 0
        while (cursor < pass1.size) {
            val userItem = pass1[cursor] as? TimelineItem.UserMessage
            if (userItem != null) {
                out += userItem
                cursor++
            }
            val segStart = cursor
            while (cursor < pass1.size && pass1[cursor] !is TimelineItem.UserMessage) cursor++
            if (cursor <= pass2Start) {
                for (i in segStart until cursor) out += pass1[i]
                continue
            }
            val turnErrorTexts = ArrayList<String>()
            for (i in segStart until cursor) {
                val it = pass1[i]
                if (it is TimelineItem.Notice && it.error && !isMidTurnTraceNotice(it)) {
                    turnErrorTexts += it.text
                }
            }
            if (turnErrorTexts.isEmpty()) {
                for (i in segStart until cursor) out += pass1[i]
            } else {
                for (i in segStart until cursor) {
                    val it = pass1[i]
                    val dup = it is TimelineItem.AgentMessage && !it.streaming && it.questions.isEmpty() &&
                        turnErrorTexts.any { errText -> isDuplicateErrorAgentText(it.text, errText) }
                    if (dup) changed = true else out += it
                }
            }
        }
        return if (changed) out else items
    }
    return if (changed) pass1 else items
}

/** 轮次失败时移除目标回合中残留的软错误、合成中断占位或与报错重复的普通助手气泡，杜绝除错误提示外再多出一条文本。 */
internal fun stripCurrentTurnSoftErrorAgentMessages(
    items: List<TimelineItem>,
    errorDetail: String,
    targetUserMessageId: String? = null,
): List<TimelineItem> {
    if (items.isEmpty()) return items
    val range = resolveTurnSliceRange(items, targetUserMessageId)
    if (range.startIdx >= range.endExclusive) return items
    var changed = false
    val out = ArrayList<TimelineItem>(items.size)
    for (idx in items.indices) {
        val item = items[idx]
        if (idx < range.startIdx || idx >= range.endExclusive || item !is TimelineItem.AgentMessage) {
            out += item
            continue
        }
        val isDupOrSoftErr = isSyntheticInterruptMarkerText(item.text) ||
            isSoftAgentErrorMessage(item.text) ||
            isDuplicateErrorAgentText(item.text, errorDetail)
        if (isDupOrSoftErr) {
            changed = true
            continue
        }
        val split = splitTrailingSoftAgentError(item.text)
        if (split != null) {
            changed = true
            out += item.copy(text = split.first)
        } else {
            out += item
        }
    }
    return if (changed) out else items
}

/** 轮次被用户中断时移除目标回合中残留的合成中断/空响应/软错误助手气泡，保留正常已生成的中途正文。 */
internal fun stripCurrentTurnInterruptAgentMessages(
    items: List<TimelineItem>,
    targetUserMessageId: String? = null,
): List<TimelineItem> {
    if (items.isEmpty()) return items
    val range = resolveTurnSliceRange(items, targetUserMessageId)
    if (range.startIdx >= range.endExclusive) return items
    var changed = false
    val out = ArrayList<TimelineItem>(items.size)
    for (idx in items.indices) {
        val item = items[idx]
        if (idx < range.startIdx || idx >= range.endExclusive || item !is TimelineItem.AgentMessage) {
            out += item
            continue
        }
        if (isSyntheticInterruptMarkerText(item.text) || isSoftAgentErrorMessage(item.text)) {
            changed = true
            continue
        }
        val split = splitTrailingSoftAgentError(item.text)
        if (split != null) {
            changed = true
            out += item.copy(text = split.first)
        } else {
            out += item
        }
    }
    return if (changed) out else items
}

/** 判断当前轮次（最后一条用户消息之后）是否已存在同类型同文案的 Notice，防止多通道重复插入两条相同提示。 */
internal fun hasCurrentTurnNotice(
    items: List<TimelineItem>,
    text: String,
    error: Boolean,
): Boolean {
    val cleanTarget = if (error) normalizeErrorCompareText(text) else text.trim()
    if (cleanTarget.isEmpty()) return false
    val lastUserIdx = items.indexOfLast { it is TimelineItem.UserMessage }
    for (idx in (lastUserIdx + 1) until items.size) {
        val item = items[idx]
        if (item is TimelineItem.Notice && item.error == error) {
            val existing = if (error) normalizeErrorCompareText(item.text) else item.text.trim()
            if (existing.equals(cleanTarget, ignoreCase = true)) return true
        }
    }
    return false
}

/** 判断 [text] 是否属于瞬态网络波动/重连提示（恢复正常输出后必须立即清除，不得残留到后续步骤）。 */
internal fun isTransientNetworkStatusFocus(text: String?): Boolean {
    val s = text?.trim().orEmpty()
    return s.isNotEmpty() && TRANSIENT_NETWORK_FOCUS_RE.containsMatchIn(s)
}

/** 当会话重新收到模型输出、思考、工具调用或步骤更新时，立即清除此前残留的网络波动/重试状态文字。 */
internal fun clearTransientNetworkFocusIfPresent(repo: ConversationRepository, key: ConversationKey) {
    val current = repo.state(key)?.focusText ?: return
    if (isTransientNetworkStatusFocus(current)) {
        repo.update(key) { st ->
            if (isTransientNetworkStatusFocus(st.focusText)) st.copy(focusText = null) else st
        }
    }
}

internal fun isRetryableAgentNetworkError(message: String?): Boolean {
    val text = message?.trim().orEmpty()
    if (text.isEmpty()) return false
    // Antigravity 专属分类优先：配额/会话损坏/会话丢失/验证/预测权限均已由上层专门处理，不当作普通网络波动重试。
    if (isAgyRetryNotice(text) || isAgyModelCatalogErrorText(text)) return true
    if (isAgyQuotaNotice(text) || AGY_QUOTA_WORDS_RE.containsMatchIn(text)) return false
    if (isAgySessionLostNotice(text) || isAgyMediaBudgetError(text) || isAgyVerificationError(text) || isAgyPredictionPermissionDenied(text)) return false
    // 网页代替 API 响应：链路/代理问题可重试；但网页本身是登录失效页时按认证失败处理。
    if (AGENT_HTML_REPLY_RE.containsMatchIn(text)) return !AGENT_AUTH_FAILURE_RE.containsMatchIn(text)
    // 明确属于鉴权/计费/上下文超限/参数错误/用户主动取消的错误绝不自动重试。
    if (NON_RETRYABLE_ERROR_RE.containsMatchIn(text)) return false
    return RETRYABLE_NETWORK_ERROR_RE.containsMatchIn(text)
}

internal fun isAgyModelCatalogErrorText(text: String?): Boolean {
    val s = text?.trim().orEmpty()
    if (s.isEmpty()) return false
    return Regex("""failed\s+to\s+construct\s+executor[\s\S]*unknown\s+model\s+key|unknown\s+model\s+key\s+MODEL_[A-Z0-9_]+|failed\s+to\s+get\s+model\s+(?:config|infos)|failed\s+to\s+get\s+load\s+code\s+assist\s+response|ACP_MODEL_CATALOG_UNAVAILABLE|模型目录初始化失败|模型配置未加载""", RegexOption.IGNORE_CASE).containsMatchIn(s)
}

internal fun needsNetworkRecoveryWait(message: String?): Boolean {
    val text = message?.trim().orEmpty()
    if (text.isEmpty()) return false
    return NETWORK_WAIT_REQUIRED_RE.containsMatchIn(text)
}

internal fun computeAgentRetryDelayMs(attemptIndex: Int): Long =
    AGENT_NETWORK_RETRY_DELAYS_MS[attemptIndex.coerceIn(0, AGENT_NETWORK_RETRY_DELAYS_MS.lastIndex)]

/** 运行环境失败自动恢复的退避：2s 起每次翻倍，上限 60 秒。 */
internal fun runtimeRecoveryBackoffMs(attempt: Int): Long =
    (2_000L shl (attempt.coerceIn(1, 6) - 1)).coerceAtMost(60_000L)

/**
 * 运行环境是否仍应自愈（Agent Hub / 引擎闪断后自动重连）：
 * 前台/系统保活、常驻待命，或用户目标状态仍为 running。
 * 手动停止会写 stopped/standby，因此无需单独的手动标记。
 */
internal fun runtimeSelfHealWanted(keepRuntimeOnExit: Boolean, residentStandby: Boolean, targetState: String?): Boolean =
    keepRuntimeOnExit || residentStandby || targetState == "running"

internal fun formatAgentNetworkReason(raw: String?): String {
    val s = raw?.trim().orEmpty()
    val lower = s.lowercase()
    return when {
        AGENT_HTML_REPLY_RE.containsMatchIn(s) && AGENT_AUTH_FAILURE_RE.containsMatchIn(s) ->
            "登录凭据已失效，请重新登录"
        AGENT_HTML_REPLY_RE.containsMatchIn(s) ->
            "代理或网关返回了网页而不是 API 响应，请检查代理设置"
        Regex("""token_revoked|api_key_auth_disabled|not\s+logged\s+in""", RegexOption.IGNORE_CASE).containsMatchIn(s) ->
            "登录凭据已失效，请重新登录"
        lower.contains("eperm") || lower.contains("operation not permitted") ->
            "网络访问受限，请检查省电设置和网络连接"
        lower.contains("enetunreach") || lower.contains("ehostunreach") || lower.contains("network is unreachable") || lower.contains("no route to host") ->
            "当前网络不可达"
        lower.contains("enotfound") || lower.contains("eai_again") || lower.contains("getaddrinfo") || lower.contains("name resolution") ->
            "域名解析失败"
        lower.contains("http2") || lower.contains("goaway") || lower.contains("rst_stream") ->
            "HTTP/2 流式连接中断"
        lower.contains("unexpected eof") || lower.contains("premature close") || lower.contains("und_err_socket") || lower.contains("stream disconnected") || lower.contains("stream closed") ->
            "流式连接意外断开"
        lower.contains("econnreset") || lower.contains("connection reset") || lower.contains("socket hang up") || lower.contains("broken pipe") ->
            "网络连接被对端重置"
        lower.contains("econnrefused") || lower.contains("connection refused") ->
            "连接被拒绝，请检查代理或目标服务"
        lower.contains("tls") || lower.contains("ssl") ->
            "TLS 握手或加密连接异常"
        lower.contains("429") || lower.contains("rate limit") || lower.contains("too many requests") ->
            "上游服务触发限流"
        lower.contains("529") || lower.contains("overloaded") ->
            "上游模型服务暂时过载"
        lower.contains("502") || lower.contains("503") || lower.contains("504") || lower.contains("bad gateway") || lower.contains("service unavailable") || lower.contains("gateway timeout") ->
            "上游网关暂时不可用"
        lower.contains("timeout") || lower.contains("timed out") || lower.contains("etimedout") ->
            "网络请求超时"
        else -> "网络连接波动"
    }
}

/**
 * 确定性错误（鉴权、参数、配额、上下文超限等）：重试只会重复失败，不能进入“本轮失败”自动重试。
 */
internal fun isDeterministicAgentFailure(detail: String?): Boolean {
    val text = detail?.trim().orEmpty()
    if (text.isEmpty()) return false
    if (isAgyQuotaNotice(text) || isAgyMediaBudgetError(text) || isAgyVerificationError(text) || isAgyPredictionPermissionDenied(text)) return true
    return NON_RETRYABLE_ERROR_RE.containsMatchIn(text)
}

/**
 * 重试预算耗尽后是否应挂起等待前台/网络恢复（对齐 Orca #5049 的 parked reconnect）。
 * 用户主动中断、运行环境不可用、或错误本身不可重试时不应复活，避免无限重试循环。
 */
internal fun shouldParkNetworkRetry(
    userInterrupted: Boolean,
    runtimeReady: Boolean,
    errorDetail: String,
): Boolean = !userInterrupted && runtimeReady && isRetryableAgentNetworkError(errorDetail)

/** 系统网络回调观测值；`reachable` 已按 connected 归一。 */
internal data class NetworkObservation(
    val connected: Boolean,
    val reachable: Boolean,
    val type: String?,
    val ipv4: String? = null,
)

internal enum class NetworkRevival { Baseline, Changed, Duplicate }

internal const val UNKNOWN_IPV4 = "0.0.0.0"
internal const val UNKNOWN_IP_NUDGE_INTERVAL_MS = 60_000L

/**
 * 对齐 Orca connectivity-revival-triggers：Android 默认网络回调会用相同元组重复上报
 * （onCapabilitiesChanged 每约 5 秒一次），原地重复不得触发半开探活与配置重同步。
 * 仅在连通性恢复、类型/可达性变化或活跃 IPv4 变化时返回 [NetworkRevival.Changed]；
 * 无 IPv4（如 IPv6-only 蜂窝）时按 60 秒节流。
 */
internal class NetworkRevivalDetector(
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private var previous: NetworkObservation? = null
    private var lastIp: String? = null
    private var lastUnknownIpNudgeAt: Long? = null

    fun note(state: NetworkObservation): NetworkRevival {
        val next = state.copy(reachable = state.connected && state.reachable)
        val prev = previous
        previous = next
        if (!next.connected) {
            lastIp = null
            lastUnknownIpNudgeAt = null
            return NetworkRevival.Duplicate
        }
        if (prev == null) {
            lastUnknownIpNudgeAt = nowMs()
            syncIp(next.ipv4, nudgeOnChange = false)
            return NetworkRevival.Baseline
        }
        if (!prev.connected || (next.reachable && !prev.reachable) || next.type != prev.type) {
            lastIp = null
            lastUnknownIpNudgeAt = nowMs()
            syncIp(next.ipv4, nudgeOnChange = false)
            return NetworkRevival.Changed
        }
        return if (syncIp(next.ipv4, nudgeOnChange = true)) NetworkRevival.Changed else NetworkRevival.Duplicate
    }

    private fun syncIp(ip: String?, nudgeOnChange: Boolean): Boolean {
        if (ip.isNullOrEmpty()) return false
        if (ip == UNKNOWN_IPV4) {
            lastIp = UNKNOWN_IPV4
            val now = nowMs()
            val last = lastUnknownIpNudgeAt
            if (nudgeOnChange && (last == null || now < last || now - last >= UNKNOWN_IP_NUDGE_INTERVAL_MS)) {
                lastUnknownIpNudgeAt = now
                return true
            }
            return false
        }
        lastUnknownIpNudgeAt = null
        val changed = lastIp != null && ip != lastIp
        lastIp = ip
        return nudgeOnChange && changed
    }
}

/**
 * 统一跨引擎网络恢复门控：系统网络回调、代理变化或前台恢复时调用 [notifyRecovered]，
 * 立即唤醒正在等待断网恢复的 Codex / Claude Code 等原生引擎重试协程。
 */
object NetworkRecoveryGate {
    private val recoveryFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 16)

    fun notifyRecovered() {
        recoveryFlow.tryEmit(Unit)
    }

    fun hasUsableNetwork(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return false
            // 不强制要求 NET_CAPABILITY_VALIDATED，避免国内网络或代理/VPN 下误判为离线。
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrDefault(true)
    }

    /**
     * 等待网络恢复或退避延时结束。
     * @return true 表示可以继续重试；false 表示用户已取消或等待超时。
     */
    suspend fun awaitRecovery(
        context: Context? = null,
        minDelayMs: Long = 2_500L,
        maxWaitMs: Long = 10 * 60_000L,
        pollIntervalMs: Long = 3_000L,
        settleDelayMs: Long = 600L,
        isCancelled: () -> Boolean = { false },
        hasNetwork: () -> Boolean = { context == null || hasUsableNetwork(context) },
        clockMs: () -> Long = System::currentTimeMillis,
    ): Boolean {
        if (isCancelled()) return false
        val deadline = clockMs() + maxWaitMs.coerceAtLeast(minDelayMs)
        val initiallyOnline = hasNetwork()
        // 网络表面可用但刚发生 socket 异常：执行退避等待，若期间收到系统网络恢复事件则提前唤醒。
        if (initiallyOnline && minDelayMs > 0L) {
            val wokeEarly = withTimeoutOrNull(minDelayMs) {
                recoveryFlow.first()
                true
            } == true
            if (isCancelled()) return false
            if (wokeEarly && settleDelayMs > 0L) delay(settleDelayMs)
        }
        if (initiallyOnline && !isCancelled() && hasNetwork()) return true
        while (!isCancelled()) {
            val remaining = deadline - clockMs()
            if (remaining <= 0L) return false
            if (!hasNetwork()) {
                withTimeoutOrNull(minOf(pollIntervalMs, remaining)) { recoveryFlow.first() }
                continue
            }
            if (settleDelayMs > remaining) return false
            if (settleDelayMs > 0L) delay(settleDelayMs)
            if (!isCancelled() && hasNetwork()) return true
        }
        return false
    }
}
