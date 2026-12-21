package com.galiais.agent.engine

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.newId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

const val DELEGATE_TO_CLAUDE = "delegate_to_claude"
const val DELEGATE_TO_AGENT = "delegate_to_agent"
const val GALIAIS_CTL_TOOL = "galiais_ctl"

// Restored threads can retain the dynamic tool schema from before the rename.
internal fun isHostControlTool(name: String) = name == GALIAIS_CTL_TOOL || name == "${PREVIOUS_NAMESPACE}_ctl"

internal fun hostControlRequest(arguments: JSONObject?, engine: String): JSONObject {
    val action = (arguments?.opt("action") as? String)?.trim()
    require(!action.isNullOrEmpty()) { "galiais_ctl 需要 action，如 mobileStatus。运行 galiais actions 查看全部动作。" }
    val params = arguments.opt("params")
    require(params == null || params is JSONObject) { "galiais_ctl 的 params 必须是对象" }
    return jsonOf("action" to action, "params" to (params ?: JSONObject()), "engine" to engine)
}

internal fun hostControlSucceeded(action: String, result: JSONObject): Boolean =
    result.optBoolean("ok", true) && (action != "mobileHost" || result.obj("data")?.optBoolean("ok", true) != false)

internal fun dynamicToolStatus(item: JSONObject, fallback: ItemStatus): ItemStatus = when {
    fallback == ItemStatus.DECLINED -> fallback
    item.isNull("success") -> fallback
    !item.optBoolean("success") -> ItemStatus.FAILED
    fallback == ItemStatus.FAILED -> fallback
    else -> ItemStatus.COMPLETED
}

/** Codex OAuth / 设备码登录进行中状态。 */
data class CodexLoginFlowState(
    val loginId: String,
    val type: String, // "chatgpt" | "chatgptDeviceCode"
    val authUrl: String? = null,
    val userCode: String? = null,
    val running: Boolean = true,
    val error: String? = null,
)

/** 官方 Codex app-server v2 协议适配器。 */
class CodexEngine(
    private val repo: ConversationRepository,
    override val kind: EngineKind = EngineKind.CODEX,
) : EngineAdapter {
    private val runtime get() = repo.runtime
    private val settings get() = repo.settings.state.value
    /** 当前 app-server 进程中已 resume/start 的线程；运行环境重启后清空。 */
    private val attached = mutableSetOf<String>()
    private val queueReadLock = Mutex()
    private val queuedAttachmentsCache = java.util.concurrent.ConcurrentHashMap<String, List<ImageAttachment>>()
    private val pendingQueuedAttachments = java.util.concurrent.ConcurrentHashMap<String, MutableList<Pair<String, List<ImageAttachment>>>>()
    private val newEmptyThreads = mutableSetOf<String>()
    private val titleJobs = mutableMapOf<String, Job>()
    private val emptyThreadNames = mutableMapOf<String, String>()
    private val closingForTerminal = mutableMapOf<String, CompletableDeferred<Unit>>()
    /** v1 兼容审批（execCommandApproval/applyPatchApproval）需要不同的响应格式。 */
    private val legacyRequests = mutableSetOf<String>()
    private val pendingSubmits = mutableMapOf<ConversationKey, PendingSubmit>()
    private val turnWaiters = mutableMapOf<String, CompletableDeferred<String>>()
    private val submittedModes = mutableMapOf<String, CodexTurnMode>()
    private val billedTotalUsage = mutableMapOf<String, TokenUsage>()
    private val stepStartedAt = mutableMapOf<String, Long>()
    private val stepFirstTokenAt = mutableMapOf<String, Long>()
    private val stepLastTokenAt = mutableMapOf<String, Long>()
    /** 正在 attach/load 的线程集合：屏蔽冷启动历史重放的 tokenUsage 幽灵入账。 */
    private val hydratingThreads = mutableSetOf<String>()
    /** 最近结束回合时间：允许 turn/completed 后 4 秒内到达的尾包 tokenUsage 正常入账，防止竞态漏记。 */
    private val recentlyEndedTurns = mutableMapOf<String, Long>()
    /** 记录每个线程（含子代理线程）真实使用的自定义服务商 ID，杜绝走本地网关的线程被重复记成 official_codex。 */
    private val threadProviderIds = mutableMapOf<String, String>()
    /** 按线程串行化网关路由与模型选项变更，避免 setProvider 与 setServiceTier/setEffort 并发覆盖。 */
    private val threadRouteLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private val networkRetryCounts = java.util.concurrent.ConcurrentHashMap<String, Int>()
    /** 重试预算耗尽后挂起的线程（threadId -> 最后一次错误），前台/网络恢复时重新调度。 */
    private val parkedNetworkRetries = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val networkRetryJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val userInterruptedThreads = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val lastTurnIds = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** 追踪已收到 item/started 或流式增量、但尚未收到 item/completed 落盘确认的推理/回复/计划条目 ID（对齐 Codex 原生流缓冲语义）。 */
    private val inFlightStreamItemIds = mutableMapOf<String, MutableSet<String>>()
    /** turn/completed 已到达但尾部在途流式项未清：待最后一项清空后收敛 running=false。 */
    private val pendingTurnEnd = mutableSetOf<String>()
    /** 追踪已乐观插入时间线、等待 Codex 服务端 `item/started(userMessage)` 实际注入回显的引导消息 ID（按提交顺序）。 */
    private val pendingSteerUserIds = mutableMapOf<String, LinkedHashSet<String>>()
    private data class CachedCodexModelCatalog(
        val fetchedAtMs: Long,
        val accountVersion: Int,
        val models: List<ModelOption>,
    )
    @Volatile private var cachedOpenAiCatalog: CachedCodexModelCatalog? = null
    private val selfRevertTracker = SelfRevertSuppressionTracker()
    private val accountVersionFlow = MutableStateFlow(0)
    /** 账户事件计数；设置页据此重新读取账户。 */
    val accountVersion: StateFlow<Int> = accountVersionFlow.asStateFlow()
    private val loginFlowMutable = MutableStateFlow<CodexLoginFlowState?>(null)
    val loginFlow: StateFlow<CodexLoginFlowState?> = loginFlowMutable.asStateFlow()

    private fun key(threadId: String) = ConversationKey(kind, threadId)
    private suspend fun call(method: String, params: JSONObject? = null, target: DesktopTarget? = null): JSONObject {
        if (params != null && params.has("threadId")) {
            // 链接/引用里的线程 id 可能夹带反引号与正文；发出前规整，避免 CLI 因非法 id 拒绝整次请求。
            params.put("threadId", normalizeCodexThreadId(params.optString("threadId")) ?: error("线程标识无效，请重新打开会话"))
        }
        val threadId = params?.str("threadId")
        val desktop = target ?: threadId?.let { repo.state(key(it))?.desktop }
        if (kind == EngineKind.CODEX && params != null && (threadId != null || method == "thread/start" || method == "thread/list")) {
            val actual = runtime.snapshot.value.engineInfo?.optJSONObject("codex")?.optJSONObject("galiaisDesktop")
            val selected = repo.desktops.state.value.activeEndpointFor("codex")
            if (desktop != null) {
                check(desktop.matches(selected) && desktop.id == actual?.str("id") && desktop.updatedAt == actual.optLong("updatedAt")) {
                    "请在桌面连接中重新连接 ${desktop.name}"
                }
            } else {
                check(selected == null && actual == null) { "Codex 已连接电脑，请打开桌面会话或切回本机" }
            }
            params.put("galiaisDesktop", desktop?.let { jsonOf("id" to it.id, "updatedAt" to it.updatedAt) } ?: JSONObject.NULL)
        }
        if (desktop == null && (method == "thread/start" || method == "thread/resume" || method == "thread/fork")) {
            settings.codexSearchRoute?.let { params?.put("useSearchMcp", it == "mcp") }
        }
        return runtime.requestObject(kind, method, params)
    }

    private fun summary(
        thread: JSONObject,
        parent: ConversationKey? = null,
        parentKind: ConversationParentKind? = null,
    ): ConversationSummary {
        val preview = com.galiais.agent.engine.browser.InAppBrowserPromptFormatter.stripAmbientContext(thread.optString("preview"))
        val nickname = thread.str("agentNickname")?.takeIf { it.isNotBlank() }
        val role = thread.str("agentRole")?.takeIf { it.isNotBlank() }
        val rawTitle = displayThreadTitle(thread.str("name"), preview)
        val title = if (rawTitle == "新会话" && (nickname != null || role != null)) {
            listOfNotNull(nickname, role).joinToString(" · ")
        } else rawTitle
        val nativeSubagentParent = thread.str("parentThreadId")?.let(::key)
        val resolvedParent = nativeSubagentParent ?: parent
        val resolvedParentKind = when {
            resolvedParent == null -> null
            nativeSubagentParent != null -> ConversationParentKind.SUBAGENT
            else -> parentKind
        }
        // forkedFromId 只记录来源。parentThreadId 才表示需要保留的原生子代理关系。
        val displayTitle = if (resolvedParent == null && thread.str("forkedFromId") != null)
            defaultForkTitle(title, title.length) ?: "新会话" else title
        return ConversationSummary(key(thread.getString("id")), displayTitle, preview, thread.str("cwd"),
            normalizeTime(thread.optLong("updatedAt", thread.optLong("createdAt"))),
            running = thread.obj("status")?.optString("type") == "active",
            parent = resolvedParent,
            parentKind = resolvedParentKind)
    }

    private val gatewayWire = "galiais"
    private val registeredWires = mutableSetOf<String>()
    private var registeredGatewayEndpoint: Pair<Int, String>? = null
    private val missingRoute = "@unbound"
    private val wirePattern = Regex("galiais_[a-zA-Z0-9_-]{1,64}")

    private fun isGatewayWire(wire: String?) = wire == gatewayWire || wire == PREVIOUS_NAMESPACE || (wire != null && wirePattern.matches(wire))

    private data class Route(
        val providerId: String,
        val model: String,
        val scope: String,
        val serviceTier: String? = null,
        val effort: String? = null,
    ) {
        fun url(port: Int) = "http://127.0.0.1:$port/openai-responses/$providerId/sid/$scope"
    }

    private suspend fun routeFor(key: ConversationKey, parentId: String? = null): Route? {
        val data = runtime.gatewayRequest("providers/codexRoute", jsonOf("threadId" to key.id, "parentId" to parentId))
        val id = data.str("providerId") ?: return null
        return Route(id, data.getString("model"), data.getString("scope"), data.str("serviceTier"), data.str("effort"))
    }

    private val nativeCodexServiceTiers = setOf("auto", "default", "flex", "priority", "fast", "ultrafast")

    private fun nativeRpcEffort(effort: String?, isCustomProvider: Boolean): String? =
        if (!isCustomProvider) effort else effort?.takeIf { it in REASONING_EFFORT_VALUES || it == CODEX_PERSISTENT }

    private fun nativeRpcServiceTier(tier: String?, isCustomProvider: Boolean): String? =
        tier?.takeIf { it in nativeCodexServiceTiers }

    private fun sandboxFor(key: ConversationKey, current: ConversationState): String =
        current.codexSandboxMode ?: repo.settings.conversationOptions(key)?.codexSandboxMode ?: "danger-full-access"

    private fun sandboxPolicyFor(key: ConversationKey): JSONObject = when (sandboxFor(key, checkNotNull(repo.state(key)))) {
        "read-only" -> jsonOf("type" to "readOnly")
        "workspace-write" -> jsonOf("type" to "workspaceWrite")
        "danger-full-access" -> jsonOf("type" to "dangerFullAccess")
        else -> error("无法识别 Codex 沙箱范围")
    }

    private suspend fun <T> withThreadRouteLock(threadId: String, block: suspend () -> T): T =
        threadRouteLocks.computeIfAbsent(threadId) { Mutex() }.withLock { block() }

    private suspend fun bind(key: ConversationKey, route: Route) {
        runtime.gatewayRequest("providers/setCodexRoute", jsonOf("threadId" to key.id,
            "scope" to route.scope, "providerId" to route.providerId, "model" to route.model,
            "serviceTier" to (route.serviceTier ?: JSONObject.NULL),
            "effort" to (route.effort ?: JSONObject.NULL)))
        threadProviderIds[key.id] = route.providerId
    }

    internal suspend fun patchGatewayRouteOptions(
        key: ConversationKey,
        expectedProviderId: String,
        serviceTier: String?,
        effort: String?,
    ) {
        val res = runtime.gatewayRequest(
            "providers/setCodexRoute",
            jsonOf(
                "threadId" to key.id,
                "patchOptionsOnly" to true,
                "expectedProviderId" to expectedProviderId,
                "serviceTier" to (serviceTier ?: JSONObject.NULL),
                "effort" to (effort ?: JSONObject.NULL),
            ),
        )
        if (res.optBoolean("stale", false)) {
            throw IllegalStateException("会话服务商已切换，请重试")
        }
    }

    private suspend fun bindNewThread(key: ConversationKey, route: Route, empty: Boolean) {
        try {
            bind(key, route)
        } catch (failure: Exception) {
            try {
                if (empty) call("thread/unsubscribe", jsonOf("threadId" to key.id)) else archive(key)
                repo.remove(key)
            } catch (cleanup: Exception) { failure.addSuppressed(cleanup) }
            throw failure
        }
    }

    private fun forgetRoute(key: ConversationKey) {
        repo.launchOperation("清理会话服务商配置失败") {
            runtime.gatewayRequest("providers/removeCodexRoute", jsonOf("threadId" to key.id))
        }
    }

    private fun providerEdit(wire: String): JSONObject {
        val (port, token) = runtime.gatewayEndpoint ?: error("本地协议网关未就绪")
        val legacy = CustomProvider.fromCodexProviderId(wire)
        val url = if (legacy == null) "http://127.0.0.1:$port/codex" else "http://127.0.0.1:$port/openai-responses/$legacy"
        return jsonOf("keyPath" to "model_providers.$wire", "mergeStrategy" to "replace",
            "value" to jsonOf("name" to (legacy?.let { settings.provider(it)?.name } ?: APP_NAME),
                "base_url" to url, "wire_api" to "responses", "supports_websockets" to false,
                "requires_openai_auth" to false,
                "stream_idle_timeout_ms" to 600_000,
                "stream_max_retries" to 10,
                "request_max_retries" to 10,
                "http_headers" to jsonOf("X-Galiais-Token" to token)))
    }

    // 原生线程永久引用创建时的 provider 名称，删除上游只移除网关凭据。
    suspend fun syncProviders(providers: List<CustomProvider>) {
        val endpoint = runtime.gatewayEndpoint
        if (endpoint != registeredGatewayEndpoint) registeredWires.clear()
        val wires = registeredWires + providers.map { it.codexProviderId } + gatewayWire
        call("config/batchWrite", jsonOf("edits" to JSONArray(wires.map(::providerEdit)), "reloadUserConfig" to true))
        registeredWires.addAll(wires)
        registeredGatewayEndpoint = endpoint
    }

    private suspend fun ensureWire(wire: String) {
        repo.syncProvidersNow()
        val endpoint = runtime.gatewayEndpoint
        if (endpoint != registeredGatewayEndpoint) registeredWires.clear()
        if (wire !in registeredWires) {
            call("config/batchWrite", jsonOf("edits" to JSONArray().put(providerEdit(wire)), "reloadUserConfig" to true))
            registeredWires += wire
            registeredGatewayEndpoint = endpoint
        }
    }

    private fun JSONObject.useRoute(wire: String, route: Route) {
        val port = runtime.gatewayEndpoint?.first ?: error("本地协议网关未就绪")
        put("model_providers.$wire.base_url", route.url(port))
    }

    // modelProviders 传空数组 = 全部服务商；省略时 Codex 只返回默认服务商的会话，会隐藏自定义服务商（galiais_*）创建的会话。
    override suspend fun list(): List<ConversationSummary> = listThreads(archived = false)

    private suspend fun listThreads(archived: Boolean): List<ConversationSummary> {
        val target = repo.desktops.state.value.activeEndpointFor(kind.id)?.sessionTarget()
        val result = linkedMapOf<ConversationKey, ConversationSummary>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = call("thread/list", jsonOf("limit" to 100, "sortKey" to "updated_at", "archived" to archived,
                "modelProviders" to JSONArray(), "cursor" to cursor), target)
            page.arr("data").objects().forEach { thread ->
                val item = summary(thread).copy(archived = archived)
                result[item.key] = item
            }
            cursor = page.str("nextCursor")?.takeIf { it.isNotBlank() }
            check(cursor == null || cursors.add(cursor)) { "会话列表返回重复分页标识，已停止加载" }
        } while (cursor != null)
        return result.values.toList()
    }

    /** 发现当前 Codex 线程派生出的全部子代理线程（显式传入 subAgent* sourceKinds，避免被默认交互会话过滤隐藏）。 */
    suspend fun listSubagents(parentKey: ConversationKey, referencedIds: Set<String> = emptySet()): List<SubagentDescriptor> {
        val byId = linkedMapOf<String, SubagentDescriptor>()
        val sourceKinds = JSONArray(listOf("subAgent", "subAgentReview", "subAgentCompact", "subAgentThreadSpawn", "subAgentOther"))
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        var pages = 0
        do {
            val page = try {
                call(
                    "thread/list",
                    jsonOf(
                        "limit" to 100,
                        "sortKey" to "updated_at",
                        "archived" to false,
                        "modelProviders" to JSONArray(),
                        "sourceKinds" to sourceKinds,
                        "cursor" to cursor,
                    ),
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                break
            }
            for (thread in page.arr("data").objects()) {
                val tid = thread.str("id")?.trim()?.takeIf(String::isNotBlank) ?: continue
                val parentTid = thread.str("parentThreadId")?.trim()
                if (parentTid != parentKey.id && tid !in referencedIds) continue
                val preview = com.galiais.agent.engine.browser.InAppBrowserPromptFormatter.stripAmbientContext(thread.optString("preview")).trim()
                val nickname = thread.str("agentNickname")?.trim()?.takeIf(String::isNotBlank)
                val role = thread.str("agentRole")?.trim()?.takeIf(String::isNotBlank)
                val rawTitle = displayThreadTitle(thread.str("name"), preview)
                val title = when {
                    rawTitle != "新会话" && rawTitle.isNotBlank() -> rawTitle
                    nickname != null || role != null -> listOfNotNull(nickname, role).joinToString(" · ")
                    preview.isNotBlank() -> preview.lineSequence().firstOrNull(String::isNotBlank)?.trim()?.take(80) ?: tid.take(12)
                    else -> tid.take(12)
                }
                byId[tid] = SubagentDescriptor(
                    id = tid,
                    title = title,
                    role = role ?: nickname,
                    agentType = nickname ?: thread.str("source")?.takeIf(String::isNotBlank),
                    status = thread.obj("status")?.str("type"),
                    preview = preview.take(240).ifBlank { null },
                    promptPreview = preview.take(320).ifBlank { null },
                    remoteId = tid,
                    updatedAt = normalizeTime(thread.optLong("updatedAt", thread.optLong("createdAt"))),
                )
            }
            cursor = page.str("nextCursor")?.takeIf { it.isNotBlank() }
            pages++
        } while (cursor != null && pages < 5 && cursors.add(cursor))

        // 补充仅通过时间线引用但未出现在未归档列表中的子代理线程
        for (refId in referencedIds) {
            if (refId in byId || refId.length < 6) continue
            val thread = try {
                readThread(key(refId))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                null
            } ?: continue
            val preview = com.galiais.agent.engine.browser.InAppBrowserPromptFormatter.stripAmbientContext(thread.optString("preview")).trim()
            val nickname = thread.str("agentNickname")?.trim()?.takeIf(String::isNotBlank)
            val role = thread.str("agentRole")?.trim()?.takeIf(String::isNotBlank)
            val rawTitle = displayThreadTitle(thread.str("name"), preview)
            val title = if (rawTitle != "新会话" && rawTitle.isNotBlank()) rawTitle
            else listOfNotNull(nickname, role).joinToString(" · ").ifBlank { refId.take(12) }
            byId[refId] = SubagentDescriptor(
                id = refId,
                title = title,
                role = role ?: nickname,
                agentType = nickname,
                status = thread.obj("status")?.str("type"),
                preview = preview.take(240).ifBlank { null },
                promptPreview = preview.take(320).ifBlank { null },
                remoteId = refId,
                updatedAt = normalizeTime(thread.optLong("updatedAt", thread.optLong("createdAt"))),
            )
        }

        // 合并内存中已知的子代理摘要
        for (sum in repo.summaries.value) {
            if (sum.parent == parentKey && sum.parentKind == ConversationParentKind.SUBAGENT && sum.key.id !in byId) {
                byId[sum.key.id] = SubagentDescriptor(
                    id = sum.key.id,
                    title = sum.title.ifBlank { sum.key.id.take(12) },
                    status = if (sum.running) "active" else null,
                    preview = sum.preview.take(240).ifBlank { null },
                    promptPreview = sum.preview.take(320).ifBlank { null },
                    remoteId = sum.key.id,
                    updatedAt = sum.updatedAt,
                )
            }
        }
        return byId.values.sortedByDescending { it.updatedAt }
    }

    /** 只读拉取指定 Codex 子代理线程的完整轨迹（不触发 attach/切换当前活跃线程）。 */
    suspend fun subagentMessages(threadId: String): List<SubagentMessageEntry> {
        val cleanId = threadId.trim()
        if (cleanId.isBlank()) return emptyList()
        val childKey = key(cleanId)
        val timelineItems = try {
            readHistoryPage(childKey, null).items
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            repo.state(childKey)?.items.orEmpty()
        }
        var seenUser = false
        return timelineItems.mapNotNull { item ->
            when (item) {
                is TimelineItem.UserMessage -> {
                    val title = if (!seenUser) { seenUser = true; "任务指令" } else "指令输入"
                    item.text.trim().takeIf(String::isNotBlank)?.let { SubagentMessageEntry("user", title, it.take(4000)) }
                }
                is TimelineItem.Reasoning -> {
                    val body = item.summaryText.ifBlank { item.text }.trim()
                    body.takeIf(String::isNotBlank)?.let { SubagentMessageEntry("thought", "推理摘要", it.take(3000)) }
                }
                is TimelineItem.AgentMessage -> {
                    item.text.trim().takeIf(String::isNotBlank)?.let { SubagentMessageEntry("assistant", "子代理回复", it.take(4000)) }
                }
                is TimelineItem.CommandRun -> {
                    val body = buildString {
                        append("$ ").append(item.command)
                        if (item.output.isNotBlank()) append("\n\n").append(item.output.takeLast(2400))
                    }.trim()
                    SubagentMessageEntry("tool", "命令：${item.command.lineSequence().firstOrNull().orEmpty().take(72)}", body)
                }
                is TimelineItem.FileEdit -> {
                    val body = item.changes.joinToString("\n") { c -> "${c.kind} ${c.path}" }.trim()
                    body.takeIf(String::isNotBlank)?.let { SubagentMessageEntry("tool", "文件修改", it.take(2400)) }
                }
                is TimelineItem.ToolCall -> {
                    val body = buildString {
                        if (item.input.isNotBlank()) append(item.input.take(1400))
                        if (!item.result.isNullOrBlank()) {
                            if (isNotEmpty()) append("\n\n")
                            append(item.result.take(2200))
                        }
                    }.trim()
                    body.takeIf(String::isNotBlank)?.let { SubagentMessageEntry("tool", "工具：${item.name}", it) }
                }
                is TimelineItem.Delegation -> {
                    val body = buildString {
                        append(item.task.take(1200))
                        if (!item.result.isNullOrBlank()) append("\n\n").append(item.result.take(2000))
                    }.trim()
                    body.takeIf(String::isNotBlank)?.let { SubagentMessageEntry("tool", "委派：${item.target.label}", it) }
                }
                is TimelineItem.Notice -> {
                    item.text.trim().takeIf(String::isNotBlank)?.let { SubagentMessageEntry("system", "状态通知", it.take(1200)) }
                }
                else -> null
            }
        }
    }

    private fun effectivePolicy(key: ConversationKey): String =
        repo.state(key)?.approvalPolicy ?: settings.approvalPolicy

    private fun effectiveReviewer(key: ConversationKey): String =
        repo.state(key)?.approvalsReviewer ?: settings.approvalsReviewer

    private fun effectiveSummary(key: ConversationKey): String =
        resolveCodexWireReasoningSummary(repo.state(key)?.reasoningSummary ?: settings.reasoningSummary)

    private fun normalizeDir(path: String): String = path.trim().trimEnd('/').ifEmpty { "/" }

    private suspend fun attach(key: ConversationKey, metadata: JSONObject? = null, submission: PendingSubmit? = null): JSONObject? {
        if (key.id in attached) return null
        val saved = repo.settings.conversationOptions(key)
        val current = repo.state(key)
        val thread = metadata ?: readThread(key)
        submission?.checkPreparing()
        val wireProvider = thread.str("modelProvider")
        val binding = if (isGatewayWire(wireProvider)) routeFor(key, thread.str("parentThreadId")) else null
        val id = binding?.providerId ?: CustomProvider.fromCodexProviderId(wireProvider)
        if (wireProvider != null && isGatewayWire(wireProvider)) {
            require(settings.provider(id)?.enabled == true) { "此会话的服务商不可用，请选择其他服务商" }
            ensureWire(wireProvider)
        }
        submission?.checkPreparing()
        val cwd = thread.str("cwd") ?: current?.summary?.cwd
        val environment = if (current?.desktop == null) repo.envSsh.effectiveEnvironment(cwd) else JSONObject()
        submission?.checkPreparing()
        val resumeSandbox = current?.codexSandboxMode ?: saved?.codexSandboxMode ?: "danger-full-access"
        val isCustom = binding != null
        if (current?.effort == CODEX_PERSISTENT) {
            models(key).selectedModel(binding?.model ?: current.model).checkCodexEffort(current.effort)
        }
        val params = jsonOf(
            "threadId" to key.id,
            "modelProvider" to wireProvider,
            "excludeTurns" to true,
            "sandbox" to resumeSandbox,
            "approvalPolicy" to effectivePolicy(key),
            "approvalsReviewer" to effectiveReviewer(key),
            "model" to (binding?.model ?: current?.model),
            "config" to jsonOf("model_reasoning_effort" to nativeRpcEffort(current?.effort, isCustom),
                "model_reasoning_summary" to effectiveSummary(key), "web_search" to current?.webSearch)
                .apply {
                    if (binding != null && wireProvider != null) useRoute(wireProvider, binding)
                    if (environment.length() > 0) put("shell_environment_policy.set", environment)
                    if (current?.providerId != null) {
                        inferModelContextWindow(current.model)?.let { win ->
                            put("model_context_window", win)
                            put("model_auto_compact_token_limit", (win * 85L) / 100L)
                        }
                    }
                },
        )
        val extraRoots = current?.additionalDirectories.orEmpty().map(::normalizeDir).distinct()
        if (extraRoots.isNotEmpty()) {
            params.put("runtimeWorkspaceRoots", JSONArray(extraRoots))
        }
        if (saved != null) params.put("serviceTier", nativeRpcServiceTier(current?.serviceTier, isCustom) ?: JSONObject.NULL)
        hydratingThreads += key.id
        val resumed = try {
            call("thread/resume", params)
        } finally {
            hydratingThreads -= key.id
        }
        attached += key.id
        val providerId = id
        if (providerId != null) threadProviderIds[key.id] = providerId else threadProviderIds.remove(key.id)
        val serverPerms = reconcileCodexServerPermissions(effectivePolicy(key), resumeSandbox, resumed)
        repo.update(key) { state ->
            // 保护已持久化的父子关系与选项，防止 attach 在任何竞态下回写空字段抹掉 parent/effort/approvalPolicy。
            val base = if (saved != null) {
                val savedParent = saved.parent?.takeUnless { it == state.summary.key }
                val mergedParent = state.summary.parent ?: savedParent
                val mergedParentKind = if (mergedParent == null) null else state.summary.parentKind ?: saved.parentKind
                state.copy(
                    summary = state.summary.copy(parent = mergedParent, parentKind = mergedParentKind),
                    effort = state.effort ?: saved.effort,
                    approvalPolicy = state.approvalPolicy ?: saved.approvalPolicy,
                    approvalsReviewer = state.approvalsReviewer ?: saved.approvalsReviewer,
                    reasoningSummary = state.reasoningSummary ?: saved.reasoningSummary,
                    serviceTier = state.serviceTier ?: saved.serviceTier,
                    webSearch = state.webSearch ?: saved.webSearch,
                )
            } else state
            base.copy(providerId = providerId, codexSandboxMode = serverPerms.sandboxMode,
                approvalPolicy = if (serverPerms.clampNotice != null) serverPerms.approvalPolicy else base.approvalPolicy,
                codexGoal = base.codexGoal.copy(detached = false),
                model = if (base.model == current?.model) binding?.model ?: resumed.str("model") ?: base.model else base.model,
                effort = if (saved == null && base.effort == null) binding?.effort ?: resumed.str("reasoningEffort") else base.effort,
                serviceTier = if (saved == null) binding?.serviceTier ?: resumed.str("serviceTier") else base.serviceTier,
                collaborationMode = base.collaborationMode ?: resumed.obj("collaborationMode")?.str("mode"))
        }
        serverPerms.clampNotice?.let(repo::notify)
        repo.persistOptions(key)
        if (providerId != null) {
            val latest = repo.state(key)
            withThreadRouteLock(key.id) {
                try {
                    patchGatewayRouteOptions(key, providerId, latest?.serviceTier, latest?.effort)
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: Exception) {}
            }
        }
        return resumed.getJSONObject("thread")
    }

    private suspend fun readThread(key: ConversationKey): JSONObject =
        call("thread/read", jsonOf("threadId" to key.id, "includeTurns" to false)).getJSONObject("thread")

    internal suspend fun nativeCliOptions(key: ConversationKey): JSONObject {
        val thread = readThread(key)
        check(key.id !in newEmptyThreads || thread.str("path") != null) { "请先发送一条消息，待 Codex 保存会话后再打开原生 CLI" }
        val wire = thread.getString("modelProvider")
        val binding = if (isGatewayWire(wire)) routeFor(key, thread.str("parentThreadId")) else null
        if (isGatewayWire(wire)) {
            val id = binding?.providerId ?: CustomProvider.fromCodexProviderId(wire)
            require(settings.provider(id)?.enabled == true) { "请先选择可用的服务商" }
            ensureWire(wire)
        }
        val current = repo.state(key)
        check(current?.running != true && thread.obj("status")?.str("type") != "active") { "请先结束当前任务，再进入原生 CLI" }
        val effort = nativeRpcEffort(current?.effort, binding != null)
        if (effort == CODEX_PERSISTENT) models(key).selectedModel(binding?.model ?: current?.model).checkCodexEffort(effort)
        titleJobs.remove(key.id)?.cancel()
        val closed = CompletableDeferred<Unit>()
        closingForTerminal[key.id] = closed
        try {
            val result = call("thread/unsubscribe", jsonOf("threadId" to key.id))
            attached -= key.id
            if (result.getString("status") != "notLoaded") {
                check(kotlinx.coroutines.withTimeoutOrNull(70_000) { closed.await(); true } == true) {
                    "Codex 会话仍被占用，请退出其他窗口后重试"
                }
            }
        } finally {
            closingForTerminal.remove(key.id, closed)
        }
        return jsonOf("cwd" to thread.str("cwd"), "wire" to wire,
            "baseUrl" to binding?.url(runtime.gatewayEndpoint?.first ?: error("本地协议网关未就绪")),
            "model" to (binding?.model ?: current?.model), "effort" to effort, "approvalPolicy" to effectivePolicy(key))
    }

    override suspend fun load(key: ConversationKey) {
        val before = repo.state(key)
        val (thread, page) = coroutineScope {
            val metadata = async { readThread(key) }
            val history = async { readHistoryPage(key, null) }
            metadata.await() to history.await()
        }
        val wire = thread.str("modelProvider")
        val binding = if (isGatewayWire(wire)) routeFor(key, thread.str("parentThreadId")) else null
        val providerId = binding?.providerId ?: CustomProvider.fromCodexProviderId(wire)
            ?: missingRoute.takeIf { wire == gatewayWire || wire == PREVIOUS_NAMESPACE }
        if (providerId != null) threadProviderIds[key.id] = providerId else threadProviderIds.remove(key.id)
        repo.update(key, restoringHistory = true) { state ->
            val turnChanged = state.activeTurnId != before?.activeTurnId || state.running != (before?.running == true)
            val loadedSummary = summary(thread, state.summary.parent, state.summary.parentKind)
            // 本地非占位标题（首条预览、用户重命名）不被线程标题覆盖。
            state.copy(summary = loadedSummary.copy(title = mergeListedTitle(state.summary.title, loadedSummary.title)),
                items = state.mergeHistoryItems(before, page.items), loaded = true,
                historyCursor = mergeHistoryCursor(state.items, state.historyCursor, page.items, page.nextCursor),
                running = if (turnChanged) state.running else page.activeTurnId != null,
                activeTurnId = if (turnChanged) state.activeTurnId else page.activeTurnId,
                turnDurations = page.durations + state.turnDurations, providerId = providerId,
                model = binding?.model ?: state.model)
        }
        if (key.id !in newEmptyThreads) {
            repo.scope.launch {
                runCatching {
                    val cur = repo.state(key)
                    val restored = repo.hub.querySessionTelemetry("codex", key.id, cur?.model, providerId)
                    if (restored != null) {
                        repo.update(key) { st ->
                            if (st.tokenUsage == null) st.copy(tokenUsage = restored) else st
                        }
                    }
                }
            }
        }
        if (repo.state(key)?.running == true && (providerId == null || settings.provider(providerId)?.enabled == true)) {
            attach(key, thread)
        }
        if (key.id !in newEmptyThreads) repo.launchOperation("读取消息队列失败") { listQueue(key) }
        // 重开/重启后恢复服务端保留的目标锚点（目标状态随会话存在）；已获知时不重复拉取。
        if (repo.state(key)?.activeGoal.isNullOrBlank()) {
            repo.launchOperation("读取会话目标失败") {
                runCatching { getGoal(key) }
            }
        }
    }

    override suspend fun loadEarlier(key: ConversationKey, cursor: String) = readHistoryPage(key, cursor)

    private suspend fun readHistoryPage(key: ConversationKey, cursor: String?): ConversationHistoryPage {
        val params = jsonOf("threadId" to key.id, "cursor" to cursor, "sortDirection" to "desc",
            "limit" to if (cursor == null) INITIAL_HISTORY_TURNS else HISTORY_PAGE_TURNS)
        val result = try {
            call("thread/turns/list", params.put("itemsView", "notLoaded"))
        } catch (error: EngineException) {
            if (error.code != -32601 || cursor != null) throw error
            val thread = call("thread/read", jsonOf("threadId" to key.id, "includeTurns" to true)).getJSONObject("thread")
            return mapHistoryTurns(key, thread.arr("turns").objects(), null)
        }
        val turns = result.getJSONArray("data").objects().asReversed()
        try {
            for (batch in turns.chunked(4)) coroutineScope {
                batch.map { turn -> async { loadTurnItems(key, turn) } }.forEach { it.await() }
            }
        } catch (error: EngineException) {
            if (error.code != -32601) throw error
            val full = call("thread/turns/list", params.put("itemsView", "full"))
            return mapHistoryTurns(key, full.getJSONArray("data").objects().asReversed(), full.str("nextCursor"))
        }
        return mapHistoryTurns(key, turns, result.str("nextCursor"))
    }

    private suspend fun loadTurnItems(key: ConversationKey, turn: JSONObject) {
        val turnId = turn.getString("id")
        val items = JSONArray()
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        val deferredIds = mutableListOf<String>()
        do {
            val listParams = jsonOf("threadId" to key.id, "turnId" to turnId,
                "sortDirection" to "asc", "limit" to 16, "cursor" to cursor)
            val result = call("thread/items/list", listParams)
            for (entry in result.getJSONArray("data").objects()) {
                val item = entry.optJSONObject("item") ?: entry
                if (item !== entry) {
                    check(entry.str("turnId") == turnId) { "会话历史返回了其他轮次的消息" }
                    for (field in listOf("startedAtMs", "completedAtMs")) {
                        if (!entry.isNull(field)) item.put(field, entry.get(field))
                    }
                    if (entry.optBoolean("outputDeferred", false)) {
                        item.str("id")?.takeIf { it.isNotBlank() }?.let(deferredIds::add)
                    }
                }
                items.put(item)
            }
            cursor = result.str("nextCursor")
            check(cursor == null || seen.add(cursor)) { "轮次消息分页标识重复" }
        } while (cursor != null)
        if (deferredIds.isNotEmpty()) {
            try {
                val byId = mutableMapOf<String, JSONObject>()
                for (chunk in deferredIds.chunked(100)) {
                    val hydrated = call("thread/items/read", jsonOf("threadId" to key.id, "turnId" to turnId, "itemIds" to JSONArray(chunk)))
                    (hydrated.optJSONArray("data") ?: hydrated.optJSONArray("items"))?.objects()?.forEach { row ->
                        val id = (row.optJSONObject("item") ?: row).optString("id")
                        if (id.isNotBlank()) byId[id] = row
                    }
                }
                if (byId.isNotEmpty()) {
                    for (i in 0 until items.length()) {
                        val existing = items.optJSONObject(i) ?: continue
                        val fullEntry = byId[existing.optString("id")] ?: continue
                        val fullItem = fullEntry.optJSONObject("item") ?: fullEntry
                        for (field in listOf("startedAtMs", "completedAtMs")) {
                            if (!existing.isNull(field) && fullItem.isNull(field)) fullItem.put(field, existing.get(field))
                        }
                        items.put(i, fullItem)
                    }
                }
            } catch (c: kotlinx.coroutines.CancellationException) { throw c } catch (_: Exception) {}
        }
        turn.put("items", items)
        if (items.objects().any { it.str("type") == "webSearch" && it.isNull("results") }) {
            val pages = mutableSetOf<String>()
            var page = turn.obj("metadata")
            try {
                do {
                    val data = page ?: call("thread/metadata/list", jsonOf(
                        "threadId" to key.id, "turnId" to turnId, "cursor" to pages.lastOrNull(), "limit" to 100))
                    mergeCodexSearchMetadata(turn, data)
                    page = null
                    val next = data.str("nextCursor")?.takeIf { it.isNotBlank() } ?: break
                } while (pages.add(next) && pages.size < 10)
            } catch (_: EngineException) {
                // Earlier app-servers do not expose saved search metadata.
            }
        }
    }

    private suspend fun mapHistoryTurns(key: ConversationKey, turns: List<JSONObject>, nextCursor: String?): ConversationHistoryPage =
        withContext(Dispatchers.Default) {
            val list = ArrayList<TimelineItem>()
            val durs = LinkedHashMap<String, Long>()
            var runningTurn: String? = null
            for (turn in turns) {
                val tid = turn.str("id")
                val durMs = if (turn.has("durationMs") && !turn.isNull("durationMs")) turn.optLong("durationMs", -1L).takeIf { it >= 0L } else null
                if (tid != null && durMs != null) durs[tid] = durMs
                if (durMs != null) turn.str("clientTurnId")?.let { durs[it] = durMs }
                var attachedDur = false
                val turnItems = turn.arr("items").objects()
                turnItems.forEachIndexed { index, raw ->
                    val liveOutput = codexHistoryItemIsStreaming(turn.optString("status"), raw, index == turnItems.lastIndex)
                    val mapped = mapItem(key, raw, live = liveOutput)?.let { repo.restoreHistoryMessage(key, it) } ?: return@forEachIndexed
                    if (mapped is TimelineItem.UserMessage && tid != null) {
                        val withDur = if (!attachedDur && durMs != null) {
                            attachedDur = true
                            durs[mapped.id] = durMs
                            mapped.copy(turnId = tid, durationMs = durMs)
                        } else mapped.copy(turnId = tid)
                        list += withDur
                    } else list += mapped
                }
                turn.obj("error")?.let { list += TimelineItem.Notice("error-${turn.optString("id")}", formatCodexTurnError(it, it.optString("message")), error = true) }
                if (turn.optString("status") == "inProgress") runningTurn = tid
            }
            ConversationHistoryPage(
                normalizeSoftErrorTimelineItems(deduplicateTurnReasoningAndReplies(list, allTurns = true), allTurns = true),
                nextCursor,
                durs,
                runningTurn,
            )
        }
    override suspend fun create(cwd: String, options: CreateOptions): ConversationKey {
        val desktop = options.desktop
        val normCwd = desktop?.cwd ?: normalizeDir(cwd)
        val selectedProviderId = when (options.providerId) {
            null -> settings.codexProviderId
            "" -> null
            else -> options.providerId
        }
        val provider = selectedProviderId?.let { settings.provider(it)?.takeIf { p -> p.enabled } ?: error("所选服务商不可用") }
        if (provider != null) ensureWire(gatewayWire)
        val resolvedModel = if (provider != null) {
            options.model?.takeIf { it.isNotBlank() }
                ?: (if (!options.inheritConfiguration && settings.codexProviderId == provider.id) settings.codexModel else null)
                ?: provider.models.firstOrNull()
                ?: error("请先为服务商「${provider.name}」添加或填写模型")
        } else {
            options.model?.takeIf { it.isNotBlank() } ?: (if (!options.inheritConfiguration && settings.codexProviderId == null) settings.codexModel else null)
        }
        val capability = (if (provider != null) {
            modelsForProvider(provider.id, allowFallback = true)
        } else {
            modelsForProvider(null)
        }).selectedModel(resolvedModel)
        val allowedEfforts = capability?.reasoningEfforts().orEmpty()
        val requestedEffort = if (options.inheritConfiguration) options.effort else options.effort ?: settings.codexEffort
        if (requestedEffort == CODEX_PERSISTENT && (options.effort != null || options.model == null || options.model == settings.codexModel)) {
            capability.checkCodexEffort(requestedEffort)
        }
        val effort = requestedEffort?.takeIf { allowedEfforts.isEmpty() && provider == null && it in REASONING_EFFORT_VALUES || it in allowedEfforts }
        require(options.effort == null || effort == options.effort) { "当前模型不支持所选推理强度" }
        val approvalPolicy = (if (options.permissionMode == "read-only") "untrusted" else options.permissionMode)?.takeIf { it in CODEX_APPROVAL_POLICIES } ?: settings.approvalPolicy
        val approvalsReviewer = options.approvalsReviewer?.takeIf { it in CODEX_APPROVAL_REVIEWERS } ?: settings.approvalsReviewer
        val reasoningSummary = if (options.inheritConfiguration) options.reasoningSummary
            else options.reasoningSummary?.takeIf { it in REASONING_SUMMARIES } ?: settings.reasoningSummary
        val allowedTiers = capability?.serviceTiers.orEmpty()
        val requestedTier = if (options.inheritConfiguration) options.serviceTier else options.serviceTier ?: settings.codexServiceTier
        val tier = requestedTier?.takeIf { value -> allowedTiers.any { it.id == value } }
        require(options.serviceTier == null || tier == options.serviceTier) { "当前模型不支持所选速度档位" }
        val binding = provider?.let { Route(it.id, requireNotNull(resolvedModel), newId(), serviceTier = tier, effort = effort) }
        val collaborationMode = if (options.inheritConfiguration) options.collaborationMode else options.collaborationMode ?: settings.codexCollaborationMode
        val webSearch = if (options.inheritConfiguration) options.webSearch else options.webSearch ?: settings.codexWebSearch
        val sandboxMode = options.sandboxMode ?: "danger-full-access"
        require(sandboxMode in CODEX_SANDBOX_MODES) { "无法识别 Codex 沙箱范围" }
        val environment = if (desktop == null) repo.envSsh.effectiveEnvironment(normCwd) else JSONObject()
        val params = jsonOf(
            "cwd" to normCwd,
            "approvalPolicy" to approvalPolicy,
            "approvalsReviewer" to approvalsReviewer,
            "sandbox" to sandboxMode,
            "modelProvider" to (if (binding != null) gatewayWire else "openai"),
            "model" to resolvedModel,
            "config" to jsonOf("model_reasoning_effort" to nativeRpcEffort(effort, binding != null),
                "model_reasoning_summary" to resolveCodexWireReasoningSummary(reasoningSummary), "web_search" to webSearch)
                .apply {
                    if (binding != null) useRoute(gatewayWire, binding)
                    if (environment.length() > 0) put("shell_environment_policy.set", environment)
                    if (provider != null) {
                        (capability?.contextWindow ?: inferModelContextWindow(resolvedModel))?.let { win ->
                            put("model_context_window", win)
                            put("model_auto_compact_token_limit", (win * 85L) / 100L)
                        }
                    }
                },
        ).put("serviceTier", nativeRpcServiceTier(tier, binding != null) ?: JSONObject.NULL)
        if (desktop == null) params.put("dynamicTools", buildDynamicTools(options.allowDelegation))
        else {
            if (normCwd.isBlank()) params.remove("cwd")
            params.remove("modelProvider")
        }
        val started = call("thread/start", params, desktop)
        val thread = started.getJSONObject("thread")
        val key = key(thread.getString("id"))
        if (binding != null) bindNewThread(key, binding, empty = true)
        attached += key.id
        newEmptyThreads += key.id
        if (provider != null) threadProviderIds[key.id] = provider.id else threadProviderIds.remove(key.id)
        val serverPerms = reconcileCodexServerPermissions(approvalPolicy, sandboxMode, started)
        repo.update(key) { state ->
            state.copy(summary = summary(thread, options.parent ?: state.summary.parent, options.parentKind ?: state.summary.parentKind).copy(title = state.summary.title.takeUnless { it == "新会话" } ?: "新会话"),
                loaded = true, desktop = desktop, providerId = provider?.id, model = binding?.model ?: started.str("model") ?: resolvedModel,
                effort = effort, codexSandboxMode = serverPerms.sandboxMode, approvalPolicy = serverPerms.approvalPolicy,
                approvalsReviewer = approvalsReviewer, reasoningSummary = reasoningSummary, serviceTier = tier,
                collaborationMode = collaborationMode, webSearch = webSearch)
        }
        serverPerms.clampNotice?.let(repo::notify)
        return key
    }

    private fun delegationOptionProperties() = jsonOf(
        "description" to jsonOf("type" to "string", "description" to "选填 3 至 12 字的任务标题，用于时间线和子会话"),
        "model" to jsonOf("type" to "string", "description" to "子代理模型 ID。留空时继承父会话或使用目标 Agent 的默认模型"),
        "effort" to jsonOf("type" to "string", "description" to "子代理推理强度按模型能力选择。persistent 仅适用于支持该档位的 Codex 模型。省略或传 inherit 时继承配置"),
        "service_tier" to jsonOf("type" to "string", "description" to "Codex 子代理速度档位，支持 priority、ultrafast、flex 和自定义档位。省略或传 inherit 时继承配置"),
        "resume_session_id" to jsonOf("type" to "string", "description" to "可选：传入此前由本会话派生的子代理 session_id，以复用完整上下文继续追问"),
    )

    private fun delegateTool() = jsonOf(
        "type" to "function", "name" to DELEGATE_TO_CLAUDE,
        "description" to "将独立子任务交给 Claude Code 在同一工作区完成并返回结果。支持并行、指定模型和推理强度、继续已有子任务，未设总时限。简单问题请直接处理。",
        "inputSchema" to jsonOf(
            "type" to "object",
            "additionalProperties" to false,
            "required" to JSONArray().put("task"),
            "properties" to delegationOptionProperties().put(
                "task",
                jsonOf("type" to "string", "description" to "完整、可独立执行的任务描述，包括目标、约束和验收方式"),
            ),
        ),
    )

    private fun delegateToAgentTool() = jsonOf(
        "type" to "function", "name" to DELEGATE_TO_AGENT,
        "description" to "将独立子任务交给子代理在当前工作区完成。支持并行，未设总时限。省略 agent_id 或传 \"inherit\" 时按配置使用默认子代理或继承父会话的 Agent、模型和推理强度。可指定 codex、claude、antigravity 和 model/effort，或传 resume_session_id 继续已有会话。",
        "inputSchema" to jsonOf(
            "type" to "object",
            "additionalProperties" to false,
            "required" to JSONArray().put("task"),
            "properties" to delegationOptionProperties()
                .put("agent_id", jsonOf("type" to "string", "description" to "目标 Agent 可选 codex、claude 或 antigravity。留空或传 inherit 时默认继承父会话"))
                .put("task", jsonOf("type" to "string", "description" to "完整、可独立执行的任务描述，包括目标、约束和验收方式")),
        ),
    )

    private fun galiaisCtlTool() = jsonOf(
        "type" to "function", "name" to GALIAIS_CTL_TOOL,
        "description" to "$APP_NAME 宿主控制接口支持 sessionList/sessionRead 读取会话，也可使用 galiais://session/<engine>/<sessionId> 链接。可通过 selfBuild 构建 APK，list/read/validate/apply/reload/test/rollback 管理插件，mobileStatus 查看 hostShell，mobileHost 在 Android 执行系统命令，params 示例为 {\"operation\":\"shell\",\"command\":\"id\"}。Root 驱动可直接执行 Root 命令，Shizuku 使用授权 UID，Linux 权限独立。mobileScreenshot/mobileUiTree/mobileTap 控制手机，pcHosts/pcScreenshot/pcShell 控制电脑，toolchains/deps/compile 管理构建环境，fileRead/fileEdit 编辑文件。截图保存在 imagePath 指向的文件中。",
        "inputSchema" to jsonOf(
            "type" to "object",
            "additionalProperties" to false,
            "required" to JSONArray().put("action"),
            "properties" to jsonOf(
                "action" to jsonOf("type" to "string", "description" to "控制动作名，如 hostHealth、sessionList、sessionRead、list、selfBuild、mobileStatus、mobileHost、mobileScreenshot、pcHosts、toolchains、deps、compile"),
                "params" to jsonOf("type" to "object", "description" to "目标动作的参数对象，可省略"),
            ),
        ),
    )

    private fun buildDynamicTools(allowDelegation: Boolean): JSONArray = JSONArray().apply {
        put(galiaisCtlTool())
        if (allowDelegation) {
            put(delegateTool())
            put(delegateToAgentTool())
        }
    }

    private fun cancelNetworkRetry(threadId: String, clearCount: Boolean = true) {
        networkRetryJobs.remove(threadId)?.cancel()
        parkedNetworkRetries.remove(threadId)
        if (clearCount) networkRetryCounts.remove(threadId)
    }

    private suspend fun prepareNetworkContinuation(key: ConversationKey): JSONObject {
        attach(key)
        val current = repo.state(key)
        val turnMode = CodexTurnMode(current?.collaborationMode, settings.codexCollaborationMode)
        val capability = models(key).selectedModel(current?.model)
        val model = current?.model ?: capability?.id ?: error("无法确定模型")
        val effort = current?.effort ?: capability?.defaultEffort
        capability.checkCodexEffort(effort)
        val isCustom = current?.providerId != null
        val rpcEffort = nativeRpcEffort(effort, isCustom)
        val params = jsonOf(
            "threadId" to key.id,
            "model" to model,
            "effort" to rpcEffort,
            "summary" to effectiveSummary(key),
            "approvalPolicy" to effectivePolicy(key),
            "approvalsReviewer" to effectiveReviewer(key),
            "sandboxPolicy" to sandboxPolicyFor(key),
            "input" to userInput(NETWORK_CONTINUATION_PROMPT),
        ).put("serviceTier", nativeRpcServiceTier(current?.serviceTier, isCustom) ?: JSONObject.NULL)
        params.put("collaborationMode", turnMode.toJson(model, rpcEffort))
        submittedModes[key.id] = turnMode
        return params
    }

    private fun scheduleNetworkRetry(key: ConversationKey, errorMsg: String, attemptIndex: Int, setupFailures: Int = 0) {
        val nextAttempt = maxOf(attemptIndex, setupFailures) + 1
        val delayMs = computeAgentRetryDelayMs(nextAttempt - 1)
        val waitForNetwork = needsNetworkRecoveryWait(errorMsg)
        val reason = formatAgentNetworkReason(errorMsg)
        val statusText = if (waitForNetwork) {
            "${reason}，等待网络恢复后自动重连 Codex · 第 $nextAttempt/$MAX_AGENT_NETWORK_RETRIES 次"
        } else {
            "${reason}，${(delayMs / 1000L).coerceAtLeast(1L)} 秒后重连 Codex · 第 $nextAttempt/$MAX_AGENT_NETWORK_RETRIES 次"
        }
        repo.findItem(key, "")
        val uncommittedIds = inFlightStreamItemIds.remove(key.id)?.toSet().orEmpty()
        repo.update(key) { state ->
            val rolledBack = discardUncommittedTurnStepItems(
                state.items,
                discardThought = true,
                discardMessage = true,
                uncommittedItemIds = uncommittedIds,
            )
            state.copy(
                running = true,
                activeTurnId = null,
                focusText = statusText,
                items = rolledBack.map {
                    when (it) {
                        is TimelineItem.AgentMessage -> it.copy(streaming = false)
                        is TimelineItem.Reasoning -> it.copy(streaming = false)
                        else -> it
                    }
                },
            )
        }
        networkRetryJobs.remove(key.id)?.cancel()
        val job = repo.scope.launch {
            var dispatched = false
            try {
                val recovered = NetworkRecoveryGate.awaitRecovery(
                    context = runtime.app,
                    minDelayMs = delayMs,
                    isCancelled = { userInterruptedThreads.contains(key.id) || !runtime.snapshot.value.ready },
                )
                if (!recovered || userInterruptedThreads.contains(key.id)) {
                    if (!userInterruptedThreads.contains(key.id)) {
                        val failMsg = "${reason}，等待网络恢复超时，请检查网络后重试"
                        if (shouldParkNetworkRetry(false, runtime.snapshot.value.ready, errorMsg)) {
                            parkedNetworkRetries[key.id] = errorMsg
                        }
                        repo.upsertItem(key, TimelineItem.Notice("net-retry-fail-${newId()}", failMsg, error = true))
                        repo.update(key) { it.copy(running = false, activeTurnId = null, turnStartedAt = null, focusText = null) }
                        turnWaiters.remove(key.id)?.completeExceptionally(IllegalStateException(failMsg))
                    }
                    return@launch
                }
                repo.update(key) { it.copy(focusText = "正在重连 Codex · 第 $nextAttempt/$MAX_AGENT_NETWORK_RETRIES 次") }
                val params = prepareNetworkContinuation(key)
                check(NetworkRecoveryGate.awaitRecovery(
                    context = runtime.app,
                    minDelayMs = 0L,
                    isCancelled = { userInterruptedThreads.contains(key.id) || !runtime.snapshot.value.ready },
                )) { "等待网络恢复超时或运行环境已停止" }
                dispatched = true
                networkRetryCounts[key.id] = nextAttempt
                call("turn/start", params)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (e: Exception) {
                if (userInterruptedThreads.contains(key.id)) return@launch
                val msg = e.message ?: errorMsg
                val sentAttempts = if (dispatched) nextAttempt else attemptIndex
                val failedSetups = if (dispatched) 0 else setupFailures + 1
                if (isRetryableAgentNetworkError(msg) && sentAttempts < MAX_AGENT_NETWORK_RETRIES && failedSetups < MAX_AGENT_NETWORK_RETRIES) {
                    scheduleNetworkRetry(key, msg, sentAttempts, failedSetups)
                } else {
                    networkRetryCounts.remove(key.id)
                    val finalMsg = "${formatAgentNetworkReason(msg)}，已自动重试 $sentAttempts 次仍失败：$msg"
                    if (shouldParkNetworkRetry(userInterruptedThreads.contains(key.id), runtime.snapshot.value.ready, msg)) {
                        parkedNetworkRetries[key.id] = msg
                    }
                    repo.upsertItem(key, TimelineItem.Notice("net-retry-fail-${newId()}", finalMsg, error = true))
                    repo.update(key) { it.copy(running = false, activeTurnId = null, turnStartedAt = null, focusText = null) }
                    turnWaiters.remove(key.id)?.completeExceptionally(IllegalStateException(finalMsg))
                }
            }
        }
        networkRetryJobs[key.id] = job
        job.invokeOnCompletion { networkRetryJobs.remove(key.id, job) }
    }

    internal fun isAttached(key: ConversationKey): Boolean = key.id in attached

    /** 前台恢复或网络恢复时重新调度已耗尽预算的网络重试（对齐 Orca #5049 的 notifyForeground 复活）。 */
    internal fun reviveParkedNetworkRetries(): Int {
        if (parkedNetworkRetries.isEmpty() || !runtime.snapshot.value.ready) return 0
        var revived = 0
        for ((threadId, detail) in parkedNetworkRetries.entries.toList()) {
            val key = key(threadId)
            if (repo.state(key)?.running == true || userInterruptedThreads.contains(threadId)) {
                parkedNetworkRetries.remove(threadId)
                continue
            }
            if (!shouldParkNetworkRetry(false, runtime.snapshot.value.ready, detail)) continue
            if (parkedNetworkRetries.remove(threadId, detail)) {
                networkRetryCounts[threadId] = 0
                scheduleNetworkRetry(key, detail, 0)
                revived++
            }
        }
        return revived
    }

    override suspend fun send(key: ConversationKey, text: String, attachments: List<ImageAttachment>) =
        sendInternal(key, preInsertedClientId = null, text = text, attachments = attachments)

    override suspend fun sendPreInserted(
        key: ConversationKey,
        clientMessageId: String,
        text: String,
        attachments: List<ImageAttachment>,
    ) = sendInternal(key, preInsertedClientId = clientMessageId, text = text, attachments = attachments)

    private suspend fun sendInternal(
        key: ConversationKey,
        preInsertedClientId: String?,
        text: String,
        attachments: List<ImageAttachment>,
    ) = pendingSubmits.withSubmission(key) { submission ->
        repo.withEngineOperation(kind.id) {
            submission.checkPreparing()
            userInterruptedThreads.remove(key.id)
            cancelNetworkRetry(key.id)
            val initial = repo.state(key)
            val previousSummary = initial?.summary
            val clientId = preInsertedClientId ?: ("local-" + newId())
            val alreadyInserted = preInsertedClientId != null && initial?.items?.any { it.id == preInsertedClientId } == true
            val firstTurn = key.id in newEmptyThreads
            val preview = com.galiais.agent.engine.browser.InAppBrowserPromptFormatter.stripAmbientContext(text).lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(80)
                ?: if (attachments.isNotEmpty()) "[图片]" else ""
            val needsAttach = key.id !in attached
            val isSynthetic = isSyntheticNetworkContinuationPrompt(text)
            if (!alreadyInserted && !isSynthetic) {
                val outgoing = repo.retainSentImages(key, clientId, text, attachments)
                repo.update(key) { state ->
                    val nextSummary = if (firstTurn && preview.isNotBlank()) state.summary.copy(
                        title = emptyThreadNames[key.id] ?: preview, preview = preview, updatedAt = System.currentTimeMillis(),
                    ) else state.summary.copy(updatedAt = System.currentTimeMillis())
                    val existingIdx = state.items.indexOfLast { it.id == outgoing.id }
                    val nextItems = if (existingIdx >= 0) {
                        state.items.toMutableList().also { it[existingIdx] = outgoing }
                    } else state.items + outgoing
                    state.copy(
                        items = nextItems,
                        summary = nextSummary,
                        running = true,
                        paused = false,
                        pausedAtMs = null,
                        turnStartedAt = System.currentTimeMillis(),
                        focusText = if (needsAttach) "正在连接 Codex…" else null,
                    )
                }
            } else if (initial?.running != true || isSynthetic) {
                repo.update(key) { state ->
                    state.copy(
                        running = true,
                        paused = false,
                        pausedAtMs = null,
                        turnStartedAt = state.turnStartedAt ?: System.currentTimeMillis(),
                        focusText = if (needsAttach) "正在连接 Codex…" else if (isSynthetic) "正在恢复任务…" else state.focusText,
                    )
                }
            }
            try {
                submission.checkPreparing()
                attach(key, submission = submission)
                submission.checkPreparing()
                val current = repo.state(key)
                val turnMode = CodexTurnMode(current?.collaborationMode, settings.codexCollaborationMode)
                val capability = models(key).selectedModel(current?.model)
                val model = current?.model ?: capability?.id ?: error("无法确定模型，请先选择模型")
                val effort = current?.effort ?: capability?.defaultEffort
                capability.checkCodexEffort(effort)
                require(current?.serviceTier == null || capability == null || capability.serviceTiers.any { it.id == current.serviceTier }) { "当前模型不支持所选服务档位，请恢复默认档位" }
                val isCustom = current?.providerId != null
                val rpcEffort = nativeRpcEffort(effort, isCustom)
                val params = jsonOf(
                    "threadId" to key.id,
                    "clientUserMessageId" to clientId,
                    "model" to model,
                    "effort" to rpcEffort,
                    "summary" to effectiveSummary(key),
                    "approvalPolicy" to effectivePolicy(key),
                    "approvalsReviewer" to effectiveReviewer(key),
                    "sandboxPolicy" to sandboxPolicyFor(key),
                    "input" to userInput(text, attachments),
                ).put("serviceTier", nativeRpcServiceTier(current?.serviceTier, isCustom) ?: JSONObject.NULL)
                params.put("collaborationMode", turnMode.toJson(model, rpcEffort))
                submittedModes[key.id] = turnMode
                if (needsAttach) {
                    repo.update(key) { st -> if (st.focusText == "正在连接 Codex…") st.copy(focusText = null) else st }
                }
                submission.dispatch()
                val started = call("turn/start", params)
                newEmptyThreads -= key.id
                val turn = started.optJSONObject("turn")
                val turnId = turn?.str("id")
                submission.acceptedTurnId = turnId
                val named = emptyThreadNames.remove(key.id) != null
                if (firstTurn && !named && turnId != null && text.isNotBlank()) requestTitle(key, turnId, text)
                if (turnId != null) {
                    repo.mutateItem(key, clientId, { null }) { if (it is TimelineItem.UserMessage) it.copy(turnId = turnId) else it }
                }
            } catch (unknown: SubmitResultUnknown) {
                repo.reconcileSubmission(key, clientId)
                throw unknown
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                submittedModes.remove(key.id)
                repo.update(key) { st ->
                    val summary = if (firstTurn && previousSummary != null && st.summary.preview == preview)
                        st.summary.copy(title = if (st.summary.title == preview) previousSummary.title else st.summary.title, preview = previousSummary.preview)
                    else st.summary
                    st.copy(
                        summary = summary,
                        running = false,
                        turnStartedAt = null,
                        focusText = if (st.focusText == "正在连接 Codex…") null else st.focusText,
                        items = st.items.filterNot { it.id == clientId },
                    )
                }
                throw cancel
            } catch (error: Exception) {
                submittedModes.remove(key.id)
                repo.update(key) { st ->
                    val summary = if (firstTurn && previousSummary != null && st.summary.preview == preview)
                        st.summary.copy(title = if (st.summary.title == preview) previousSummary.title else st.summary.title, preview = previousSummary.preview)
                    else st.summary
                    st.copy(
                        summary = summary,
                        running = false,
                        turnStartedAt = null,
                        focusText = if (st.focusText == "正在连接 Codex…") null else st.focusText,
                        items = st.items.filterNot { it.id == clientId },
                    )
                }
                repo.upsertItem(key, TimelineItem.Notice("send-error-$clientId", "消息未发送：${error.message}", error = true))
                throw error
            }
        }
    }

    private fun userInput(text: String, attachments: List<ImageAttachment> = emptyList()): JSONArray {
        val inputs = JSONArray()
        if (text.isNotBlank()) inputs.put(jsonOf("type" to "text", "text" to text, "text_elements" to JSONArray()))
        for (att in attachments) inputs.put(jsonOf("type" to "image", "url" to "data:${att.mimeType};base64,${att.base64}"))
        return inputs
    }

    override suspend fun steer(
        key: ConversationKey,
        expectedTurnId: String?,
        text: String,
        attachments: List<ImageAttachment>,
        clientId: String,
    ) {
        val turnId = expectedTurnId?.takeIf { it.isNotBlank() }
            ?: repo.state(key)?.activeTurnId
            ?: error("当前轮次尚未就绪，请重试")
        attach(key)
        check(repo.state(key)?.activeTurnId == turnId) { "原轮次已结束" }
        pendingSteerUserIds.getOrPut(key.id) { LinkedHashSet() }.add(clientId)
        repo.upsertItem(key, repo.retainSentImages(key, clientId, text, attachments).copy(turnId = turnId))
        try {
            call("turn/steer", jsonOf(
                "threadId" to key.id,
                "expectedTurnId" to turnId,
                "clientUserMessageId" to clientId,
                "input" to userInput(text, attachments),
            ))
        } catch (unknown: SubmitResultUnknown) {
            repo.reconcileSubmission(key, clientId)
            throw unknown
        } catch (error: Exception) {
            pendingSteerUserIds[key.id]?.remove(clientId)
            repo.update(key) { st -> st.copy(items = st.items.filterNot { it.id == clientId }) }
            throw error
        }
    }

    /** 将持久化对话历史回退到指定轮次之前（不撤销本地磁盘改动）。 */
    suspend fun revertBeforeTurn(key: ConversationKey, beforeTurnId: String): ConversationSummary {
        attach(key)
        selfRevertTracker.mark(key.id)
        val result = try {
            call("thread/revert", jsonOf("threadId" to key.id, "beforeTurnId" to beforeTurnId))
        } catch (error: Throwable) {
            selfRevertTracker.clearOnFailure(key.id)
            throw error
        }
        return summary(result.getJSONObject("thread"), repo.state(key)?.summary?.parent, repo.state(key)?.summary?.parentKind)
    }

    suspend fun archive(key: ConversationKey) {
        userInterruptedThreads += key.id
        cancelNetworkRetry(key.id)
        titleJobs.remove(key.id)?.cancel()
        call("thread/archive", jsonOf("threadId" to key.id))
        attached -= key.id
    }

    suspend fun unarchive(key: ConversationKey) {
        call("thread/unarchive", jsonOf("threadId" to key.id))
    }

    suspend fun listArchived(): List<ConversationSummary> = listThreads(archived = true)

    /** 委派用：发送任务并等待这一轮结束，返回最后一条助手回答。 */
    override suspend fun runTask(key: ConversationKey, text: String): String = runTask(key, text, emptyList())

    override suspend fun runTask(key: ConversationKey, text: String, attachments: List<ImageAttachment>): String {
        check(key.id !in turnWaiters) { "该会话已有任务正在等待完成" }
        val waiter = CompletableDeferred<String>()
        turnWaiters[key.id] = waiter
        try { send(key, text, attachments); return waiter.await() } finally { turnWaiters.remove(key.id, waiter) }
    }

    override fun cancelPreparation(key: ConversationKey) { pendingSubmits[key]?.requestCancel() }

    override suspend fun interrupt(key: ConversationKey) {
        val submission = pendingSubmits[key]
        if (submission?.cancelBeforeDispatch() == true) return
        userInterruptedThreads += key.id
        val hadPendingRetry = networkRetryJobs.remove(key.id)?.let { it.cancel(); true } == true
        parkedNetworkRetries.remove(key.id)
        networkRetryCounts.remove(key.id)
        var turnId = submission?.acceptedTurnId ?: repo.state(key)?.activeTurnId
        if (turnId == null) {
            // UI 重启/后台重连后可能尚未加载时间线，主动探测进行中的 turnId 再发起中断
            turnId = try {
                call("thread/turns/list", jsonOf("threadId" to key.id, "sortDirection" to "desc",
                    "itemsView" to "notLoaded", "limit" to 1)).getJSONArray("data").optJSONObject(0)
                    ?.takeIf { it.optString("status") == "inProgress" }?.str("id")
            } catch (error: EngineException) {
                if (error.code != -32601) throw error
                readHistoryPage(key, null).activeTurnId
            }
        }
        if (turnId == null) {
            if (hadPendingRetry) {
                repo.upsertItem(key, TimelineItem.Notice("interrupted-" + newId(), "已中断"))
                repo.update(key) { it.copy(running = false, activeTurnId = null, turnStartedAt = null, focusText = null) }
                turnWaiters.remove(key.id)?.completeExceptionally(IllegalStateException("已中断"))
            }
            pauseActiveGoalOnStop(key)
            return
        }
        pauseActiveGoalOnStop(key)
        call("turn/interrupt", jsonOf("threadId" to key.id, "turnId" to turnId))
    }

    /** 对齐 Orca：用户停止活跃 goal 时先暂停目标，否则 CLI 会在 interrupt 后自行续跑。 */
    private suspend fun pauseActiveGoalOnStop(key: ConversationKey) {
        if (repo.state(key)?.activeGoal.isNullOrBlank()) return
        runCatching {
            call("thread/goal/set", jsonOf("threadId" to key.id, "status" to "paused", "origin" to "user"))
        }
    }

    private fun isLegacyTitleInstruction(title: String) = title == "生成简短具体的会话标题" ||
        title == "生成简短、具体的会话标题" ||
        title == "根据用户的第一条消息，用用户的语言写一个简短、具体的会话标题。只输出单行标题。"

    private fun displayThreadTitle(name: String?, preview: String): String {
        val firstLine = preview.lineSequence().firstOrNull { it.isNotBlank() }?.trim()?.take(80)
        return name?.takeIf { it.isNotBlank() && !isLegacyTitleInstruction(it.trim()) } ?: firstLine ?: "未命名会话"
    }

    private fun requestTitle(key: ConversationKey, turnId: String, firstMessage: String) {
        val job = repo.scope.launch {
            try {
                // 首轮仍在运行，采样时显式传入原始消息，避免把命名指令本身当成主题。
                val prompt = "概括下方用户消息的主题，沿用消息的语言。仅返回 JSON 对象，title 字段为单行标题。\n" +
                    jsonOf("userMessage" to firstMessage.trim().take(4096)).toString()
                val result = call("thread/sample", jsonOf("threadId" to key.id, "expectedTurnId" to turnId,
                    "allowInProgressTurn" to true, "disableMcp" to true, "interruptOnCancel" to true,
                    "prompt" to prompt))
                if (result.str("sourceTurnId") != turnId) return@launch
                val output = result.str("text") ?: return@launch
                val name = try { JSONObject(output).opt("title") as? String }
                    catch (_: org.json.JSONException) { null }
                val title = name?.trim()?.takeIf { it.length in 1..100 && it.lines().size == 1 && !isLegacyTitleInstruction(it) }
                    ?: return@launch
                if (readThread(key).str("name").isNullOrBlank())
                    call("thread/name/set", jsonOf("threadId" to key.id, "name" to title))
            } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (e: Exception) { android.util.Log.w("GALIAIS", "Codex 会话标题生成失败", e) }
        }
        titleJobs[key.id] = job
        job.invokeOnCompletion { titleJobs.remove(key.id, job) }
    }

    internal fun assignTaskTitle(key: ConversationKey, title: String) {
        if (key.id !in newEmptyThreads) return
        // The first submit can run before the name RPC returns. Never sample a title for a named task.
        emptyThreadNames[key.id] = title
        repo.launchOperation("保存任务标题失败") { setThreadName(key, title) }
    }

    private suspend fun setThreadName(key: ConversationKey, title: String) {
        call("thread/name/set", jsonOf("threadId" to key.id, "name" to title))
    }

    override suspend fun rename(key: ConversationKey, title: String) {
        titleJobs.remove(key.id)?.cancel()
        // 新线程首次记录未落盘时 name/set 会以 rollout empty 拒绝，做短退避重试。
        setCodexThreadNameWithRolloutRetry({ call("thread/name/set", it) }, key.id, title)
        if (key.id in newEmptyThreads) emptyThreadNames[key.id] = title
    }

    override suspend fun delete(key: ConversationKey) {
        userInterruptedThreads += key.id
        cancelNetworkRetry(key.id)
        titleJobs.remove(key.id)?.cancel()
        try {
            call("thread/delete", jsonOf("threadId" to key.id))
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            // 新建未发消息或已被远端清理的空线程容错放行，不阻塞本地列表删除
            val ignorable = msg.contains("not found", ignoreCase = true) ||
                msg.contains("no rollout", ignoreCase = true) ||
                msg.contains("ENOENT", ignoreCase = true)
            if (!ignorable) throw e
            forgetRoute(key)
        }
        attached -= key.id
    }

    override suspend fun compact(key: ConversationKey): Unit = repo.withEngineOperation(kind.id) {
        attach(key)
        repo.update(key) { it.copy(running = true, turnStartedAt = System.currentTimeMillis()) }
        try {
            call("thread/compact/start", jsonOf("threadId" to key.id))
        } catch (error: Exception) {
            repo.update(key) { it.copy(running = false, turnStartedAt = null) }
            throw error
        }
    }

    internal suspend fun forkTurnForMessage(key: ConversationKey, target: String): String {
        val local = repo.state(key)?.items?.firstOrNull { it is TimelineItem.UserMessage && it.id == target }
        (local as? TimelineItem.UserMessage)?.turnId?.takeIf { target.isNotBlank() && it.isNotBlank() }?.let { return it }
        return requireForkTarget(target) { cursor ->
            val page = readHistoryPage(key, cursor)
            var turnId: String? = null
            val match = page.items.firstOrNull { item ->
                if (item is TimelineItem.UserMessage) turnId = item.turnId
                item.id == target
            }
            turnId?.takeIf { match != null && it.isNotBlank() } to page.nextCursor
        }
    }

    override suspend fun fork(key: ConversationKey): ConversationKey = fork(key, null)

    suspend fun fork(key: ConversationKey, lastTurnId: String?): ConversationKey {
        // thread/fork 可以直接读取已保存的历史，恢复原线程会改变其状态并要求它能重新连接。
        val cached = repo.state(key)
        val metadata = if (key.id in attached && cached != null) null else readThread(key)
        val current = cached ?: ConversationState(summary(checkNotNull(metadata))).let { state ->
            repo.settings.conversationOptions(key)?.applyTo(state) ?: state
        }
        val wire = metadata?.str("modelProvider")
        val sourceRoute = if (isGatewayWire(wire)) routeFor(key, metadata?.str("parentThreadId")) else null
        val sourceProvider = when {
            isGatewayWire(wire) -> sourceRoute?.providerId ?: CustomProvider.fromCodexProviderId(wire)
                ?: error("此会话的服务商不可用，请选择其他服务商")
            wire == null -> current.providerId
            else -> null
        }
        val provider = sourceProvider?.let { settings.provider(it)?.takeIf { p -> p.enabled } ?: error("所选服务商不可用") }
        val effort = current.effort ?: sourceRoute?.effort
        if (effort == CODEX_PERSISTENT) models(key).selectedModel(current.model ?: sourceRoute?.model).checkCodexEffort(effort)
        val serviceTier = current.serviceTier ?: sourceRoute?.serviceTier
        val sandbox = sandboxFor(key, current)
        val binding = provider?.let {
            Route(
                providerId = it.id,
                model = sourceRoute?.model ?: current.model ?: it.models.firstOrNull() ?: error("请先选择模型"),
                scope = newId(),
                serviceTier = serviceTier,
                effort = effort,
            )
        }
        if (binding != null) ensureWire(gatewayWire)
        val environment = if (current.desktop == null) repo.envSsh.effectiveEnvironment(metadata?.str("cwd") ?: current.summary.cwd) else JSONObject()
        val params = jsonOf(
            "threadId" to key.id,
            "excludeTurns" to true,
            "attachToSource" to false,
            "modelProvider" to (if (binding != null) gatewayWire else wire ?: "openai"),
            "model" to (binding?.model ?: current.model),
            "sandbox" to sandbox,
            "approvalPolicy" to (current.approvalPolicy ?: settings.approvalPolicy), "approvalsReviewer" to (current.approvalsReviewer ?: settings.approvalsReviewer),
            "config" to jsonOf("model_reasoning_effort" to nativeRpcEffort(effort, binding != null),
                "model_reasoning_summary" to resolveCodexWireReasoningSummary(current.reasoningSummary ?: settings.reasoningSummary), "web_search" to current.webSearch)
                .apply {
                    if (binding != null) useRoute(gatewayWire, binding)
                    if (environment.length() > 0) put("shell_environment_policy.set", environment)
                    if (binding != null) {
                        inferModelContextWindow(binding.model)?.let { win ->
                            put("model_context_window", win)
                            put("model_auto_compact_token_limit", (win * 85L) / 100L)
                        }
                    }
                },
        ).put("serviceTier", nativeRpcServiceTier(serviceTier, binding != null) ?: JSONObject.NULL)
        if (lastTurnId != null) {
            require(lastTurnId.isNotBlank()) { "历史节点未找到或已过期，请刷新后重试" }
            params.put("lastTurnId", lastTurnId)
        }
        val extraRoots = current.additionalDirectories.map(::normalizeDir).distinct()
        if (extraRoots.isNotEmpty()) params.put("runtimeWorkspaceRoots", JSONArray(extraRoots))
        val forked = call("thread/fork", params)
        val thread = forked.getJSONObject("thread")
        val newKey = key.newCopyKey(thread.cleanStr("id"))
        if (binding != null) bindNewThread(newKey, binding, empty = false)
        attached += newKey.id
        val newTitle = defaultForkTitle(current.summary.title, 100)
        if (newTitle != null && newTitle != thread.str("name")) {
            try { call("thread/name/set", jsonOf("threadId" to newKey.id, "name" to newTitle), current.desktop) }
            catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
            catch (error: Exception) { repo.notify("新会话已创建，标题保存失败") }
        }
        val providerId = binding?.providerId
        val baseSummary = summary(thread)
        repo.update(newKey) { state ->
            state.copy(
                summary = if (newTitle != null) baseSummary.copy(title = newTitle) else baseSummary,
                loaded = false,
                providerId = providerId,
                desktop = current.desktop,
                model = binding?.model ?: forked.str("model") ?: current.model,
                effort = effort,
                codexSandboxMode = sandbox,
                approvalPolicy = current.approvalPolicy,
                approvalsReviewer = current.approvalsReviewer,
                reasoningSummary = current.reasoningSummary,
                serviceTier = serviceTier,
                collaborationMode = current.collaborationMode,
                webSearch = current.webSearch,
                additionalDirectories = extraRoots,
            )
        }
        repo.persistOptions(newKey)
        repo.settings.setConversationLinuxEnvId(newKey, repo.settings.conversationLinuxEnvId(key))
        return newKey
    }

    override suspend fun startReview(key: ConversationKey, instructions: String?) = repo.withEngineOperation(kind.id) {
        userInterruptedThreads.remove(key.id)
        cancelNetworkRetry(key.id)
        attach(key)
        val trimmed = instructions?.trim().orEmpty()
        val target = when {
            trimmed.isEmpty() -> jsonOf("type" to "uncommittedChanges")
            trimmed.startsWith("base:", ignoreCase = true) || trimmed.startsWith("branch:", ignoreCase = true) -> {
                val branch = trimmed.substringAfter(':').trim()
                if (branch.isNotEmpty()) jsonOf("type" to "baseBranch", "branch" to branch) else jsonOf("type" to "uncommittedChanges")
            }
            trimmed.startsWith("commit:", ignoreCase = true) -> {
                val sha = trimmed.substringAfter(':').trim()
                if (sha.isNotEmpty()) jsonOf("type" to "commit", "sha" to sha) else jsonOf("type" to "uncommittedChanges")
            }
            else -> jsonOf("type" to "custom", "instructions" to trimmed)
        }
        call("review/start", jsonOf("threadId" to key.id, "target" to target, "delivery" to "inline"))
        repo.update(key) { it.copy(running = true) }
    }

    /** 应用附加目录（`runtimeWorkspaceRoots`）：立即记录并在下次 attach/resume 生效；若已附加则触发安全重挂以立即下发。 */
    suspend fun addWorkspaceRoot(key: ConversationKey, dir: String) {
        val clean = normalizeDir(dir)
        val prev = repo.state(key)?.additionalDirectories.orEmpty()
        if (clean in prev) return
        val next = (prev + clean).distinct()
        repo.update(key) { it.copy(additionalDirectories = next) }
        if (key.id in attached && repo.state(key)?.running != true) {
            runCatching {
                call("thread/unsubscribe", jsonOf("threadId" to key.id))
                attached -= key.id
                attach(key)
            }
        }
    }

    suspend fun mcpServers(): List<McpServerSummary> = buildList {
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = call("mcpServerStatus/list", jsonOf("limit" to 50, "cursor" to cursor))
            addAll(page.getJSONArray("data").objects().map(::mcpSummary))
            cursor = page.str("nextCursor")?.takeIf { it.isNotBlank() }
            check(cursor == null || cursors.add(cursor)) { "MCP 分页游标重复" }
        } while (cursor != null)
    }

    private fun mcpSummary(server: JSONObject): McpServerSummary {
        val tools = server.optJSONObject("tools")?.length() ?: 0
        val status = when (val raw = server.opt("runtimeStatus")) {
            is JSONObject -> raw.str("type")
            is String -> raw
            else -> null
        } ?: server.str("authStatus") ?: "已配置"
        return McpServerSummary(server.getString("name"), status, tools, server.str("httpOrigin"),
            error = server.cleanStr("toolsError"), enabled = status != "disabled")
    }

    internal suspend fun reloadTools(cwd: String?, expected: Set<String>): String {
        reloadMcpServers()
        return verifyTools(cwd, expected)
    }

    internal suspend fun verifyTools(cwd: String?, expected: Set<String>): String {
        val skills = skills(cwd, forceReload = true, verify = true)
        val summary = verifiedMcpSummary(mcpServers(), expected)
        return "$summary、${skills.count { it.enabled }} 项技能"
    }

    suspend fun reloadMcpServers() {
        call("config/mcpServer/reload", null)
    }

    suspend fun skills(cwd: String? = null, forceReload: Boolean = false, verify: Boolean = false): List<SkillSummary> {
        val params = jsonOf()
        if (!cwd.isNullOrBlank()) params.put("cwds", JSONArray().put(cwd))
        if (forceReload) params.put("forceReload", true)
        val result = call("skills/list", params)
        val entries = result.arr("data").objects()
        if (verify) check(entries.isNotEmpty() && entries.all {
            it.optJSONArray("skills") != null && it.arr("errors").length() == 0
        }) { "技能列表读取失败，请检查技能文件" }
        return entries.flatMap { entry ->
            entry.arr("skills").objects().map { s ->
                val iface = s.obj("interface")
                SkillSummary(
                    name = iface?.str("displayName")?.takeIf { it.isNotBlank() } ?: s.optString("name"),
                    description = iface?.str("shortDescription")?.takeIf { it.isNotBlank() }
                        ?: s.str("shortDescription")
                        ?: s.optString("description"),
                    path = s.str("path"),
                    enabled = s.optBoolean("enabled", true),
                    scope = s.optString("scope"),
                    pluginId = s.str("pluginId"),
                )
            }
        }
    }

    suspend fun setSkillEnabled(skill: SkillSummary, enabled: Boolean) {
        val params = jsonOf("enabled" to enabled)
        if (!skill.path.isNullOrBlank()) params.put("path", skill.path) else params.put("name", skill.name)
        call("skills/config/write", params)
    }

    suspend fun experimentalFeatures(): List<ExperimentalFeatureItem> {
        val result = mutableListOf<ExperimentalFeatureItem>()
        val cursors = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = call("experimentalFeature/list", jsonOf("limit" to 100, "cursor" to cursor))
            result += parseCodexExperimentalFeatures(page.arr("data"))
            cursor = page.str("nextCursor")?.takeIf { it.isNotBlank() }
            check(cursor == null || cursors.add(cursor)) { "功能列表返回重复分页标识，已停止加载" }
        } while (cursor != null)
        return result.distinctBy { it.name }
    }

    suspend fun setExperimentalFeature(name: String, enabled: Boolean) {
        require(isToggleableCodexFeatureName(name)) { "该功能在当前设备不可切换或已移除" }
        call("experimentalFeature/enablement/set", jsonOf("enablement" to jsonOf(name to enabled)))
    }

    suspend fun rateLimits(): List<RateLimitSummary> {
        val res = call("account/rateLimits/read", null)
        return parseCodexRateLimits(res, ::normalizeTime)
    }

    /** 统一 `/usage` 实时配额与用量报告（合并 `account/rateLimits/read` + `account/usage/read` + `account/read`）。 */
    suspend fun usageReport(key: ConversationKey? = null): EngineUsageReport {
        val acct = runCatching { call("account/read", jsonOf("refreshToken" to false)) }.getOrNull()
        val rlRes = runCatching { call("account/rateLimits/read", null) }.getOrNull()
        val usageRes = runCatching {
            val params = if (key != null) jsonOf("threadId" to key.id) else jsonOf()
            call("account/usage/read", params)
        }.getOrNull()
        val windows = parseCodexRateLimits(rlRes, ::normalizeTime)
        val ordinaryAllowed = if (rlRes != null && rlRes.has("ordinaryUsageAllowed") && !rlRes.isNull("ordinaryUsageAllowed")) {
            rlRes.optBoolean("ordinaryUsageAllowed")
        } else null
        val sessionTok = key?.let { repo.state(it)?.tokenUsage?.sessionTotalTokens ?: repo.state(it)?.tokenUsage?.totalTokens }
        val parsedUsage = parseCodexUsageSummary(usageRes, rlRes)
        val acctObj = acct?.optJSONObject("account")
        val email = acctObj?.cleanStr("email") ?: acct?.cleanStr("email")
        val wsName = acctObj?.cleanStr("workspaceName")
        val accountLabel = listOfNotNull(email, wsName).joinToString(" · ").takeIf { it.isNotBlank() }
        val plan = formatCodexPlanType(acctObj?.cleanStr("planType") ?: acct?.cleanStr("planType") ?: acctObj?.cleanStr("type") ?: acct?.cleanStr("authMode"))
        return EngineUsageReport(
            engine = kind,
            planLabel = plan,
            accountLabel = accountLabel,
            rateLimitsAvailable = windows.isNotEmpty(),
            ordinaryUsageAllowed = ordinaryAllowed,
            windows = windows,
            sessionCostUsd = parsedUsage.sessionCostUsd,
            sessionTokens = sessionTok ?: parsedUsage.threadTotalTokens,
            modelBreakdown = parsedUsage.breakdown,
            note = if (windows.isEmpty()) "当前使用 API Key 或自定义服务商，无官方订阅窗口配额。" else null,
            rateLimitResetCreditCount = parsedUsage.resetCreditCount,
            spendControlReached = parsedUsage.spendControlReached,
            creditsSummary = parsedUsage.creditsSummary,
        )
    }

    /** 消耗一次官方配额重置积分（`account/rateLimitResetCredit/consume`）。 */
    suspend fun consumeRateLimitResetCredit() {
        call("account/rateLimitResetCredit/consume", jsonOf("idempotencyKey" to newId()))
        accountVersionFlow.value += 1
    }

    /** `/doctor` 官方守护进程健康体检（`server/diagnostics`）。 */
    suspend fun diagnosticsReport(): EngineDiagnosticsReport {
        val res = runCatching { call("server/diagnostics", jsonOf()) }
        if (res.isFailure) {
            return EngineDiagnosticsReport(
                engine = kind,
                ok = false,
                summary = "无法读取 ${kind.label} 诊断信息：${res.exceptionOrNull()?.message}",
            )
        }
        val obj = res.getOrThrow()
        val metrics = parseCodexDiagnosticsMetrics(obj)
        return EngineDiagnosticsReport(
            engine = kind,
            ok = true,
            version = runtime.snapshot.value.engineInfo?.optJSONObject("codex")?.str("userAgent"),
            summary = "Codex 服务正常 · ${metrics.size} 项指标",
            metrics = metrics,
            rawOutput = obj.toString(2),
        )
    }

    /** 拉取官方协作模式（`collaborationMode/list`）。 */
    suspend fun collaborationModes(): List<CollaborationModeItem> =
        runCatching {
            call("collaborationMode/list", jsonOf()).arr("data").objects().mapNotNull { item ->
                val modeId = item.str("mode") ?: item.str("id") ?: item.str("name") ?: return@mapNotNull null
                val presetEffort = item.str("reasoning_effort") ?: item.str("reasoningEffort")
                val presetModel = item.str("model")
                val extra = listOfNotNull(presetModel, presetEffort?.let { "effort=$it" }).joinToString(" · ")
                CollaborationModeItem(
                    id = modeId,
                    name = item.str("name") ?: item.str("displayName") ?: modeId,
                    description = item.str("description")?.takeIf { it.isNotBlank() } ?: extra,
                )
            }
        }.getOrDefault(emptyList())

    /** 原生消息队列（`thread/queue/...`）。 */
    suspend fun listQueue(key: ConversationKey) = queueReadLock.withLock {
        val items = linkedMapOf<String, QueuedSubmission>()
        val seen = mutableSetOf<String>()
        var cursor: String? = null
        do {
            val page = call("thread/queue/list", jsonOf("threadId" to key.id, "cursor" to cursor))
            for (item in page.getJSONArray("data").objects()) {
                val id = item.getString("id")
                val input = item.getJSONArray("input").objects()
                val textParts = mutableListOf<String>()
                var imageCount = 0
                var hasUnsupportedPart = false
                var hasTextElements = false
                for (part in input) {
                    val partType = part.optString("type")
                    when (partType) {
                        "text" -> {
                            part.str("text")?.let(textParts::add)
                            if (part.arr("text_elements").length() > 0) hasTextElements = true
                        }
                        "image", "localImage" -> imageCount++
                        else -> {
                            hasUnsupportedPart = true
                            textParts.add(part.str("text") ?: part.str("name") ?: "[$partType]")
                        }
                    }
                }
                val textJoined = textParts.joinToString("\n")
                var cachedAttachments = queuedAttachmentsCache["${key.id}:$id"].orEmpty()
                if (cachedAttachments.isEmpty() && imageCount > 0) {
                    val pendingList = pendingQueuedAttachments[key.id]
                    if (pendingList != null) {
                        synchronized(pendingList) {
                            val matchIdx = pendingList.indexOfFirst { (pendingText, pendingAtts) ->
                                pendingAtts.size == imageCount && pendingText == textJoined.trim()
                            }
                            if (matchIdx >= 0) {
                                cachedAttachments = pendingList.removeAt(matchIdx).second
                                queuedAttachmentsCache["${key.id}:$id"] = cachedAttachments
                            }
                        }
                    }
                }
                val editable = !hasUnsupportedPart && !hasTextElements && (imageCount == 0 || cachedAttachments.size == imageCount)
                items[id] = QueuedSubmission(
                    id = id,
                    text = textJoined,
                    editable = editable,
                    attachments = cachedAttachments,
                    imageCount = imageCount,
                )
            }
            cursor = page.str("nextCursor")
            check(cursor == null || seen.add(cursor)) { "队列分页标识重复" }
        } while (cursor != null)
        val prefix = "${key.id}:"
        val liveKeys = items.keys.mapTo(HashSet()) { "$prefix$it" }
        queuedAttachmentsCache.keys.removeIf { it.startsWith(prefix) && it !in liveKeys }
        if (repo.state(key) != null) repo.update(key) { it.copy(queuedSubmissions = items.values.toList()) }
    }

    suspend fun enqueueMessage(key: ConversationKey, text: String, attachments: List<ImageAttachment> = emptyList()) {
        attach(key)
        val result = call(
            "thread/queue/add",
            jsonOf("threadId" to key.id, "clientUserMessageId" to newId(), "input" to userInput(text, attachments)),
        )
        if (attachments.isNotEmpty()) {
            val submissionId = result.str("id")
                ?: result.str("queuedSubmissionId")
                ?: result.obj("queuedSubmission")?.str("id")
                ?: result.obj("submission")?.str("id")
            if (!submissionId.isNullOrBlank()) {
                queuedAttachmentsCache["${key.id}:$submissionId"] = attachments
            } else {
                val list = pendingQueuedAttachments.computeIfAbsent(key.id) { mutableListOf() }
                synchronized(list) {
                    list.add(text.trim() to attachments)
                    while (list.size > 16) list.removeAt(0)
                }
            }
        }
    }

    suspend fun updateQueuedMessage(key: ConversationKey, submissionId: String, newText: String) {
        attach(key)
        val cached = queuedAttachmentsCache["${key.id}:$submissionId"].orEmpty()
        call(
            "thread/queue/update",
            jsonOf("threadId" to key.id, "queuedSubmissionId" to submissionId, "input" to userInput(newText.trim(), cached)),
        )
    }

    suspend fun reorderQueuedMessages(key: ConversationKey, orderedIds: List<String>) {
        attach(key)
        call("thread/queue/reorder", jsonOf("threadId" to key.id, "queuedSubmissionIds" to JSONArray(orderedIds)))
    }

    suspend fun deleteQueuedMessage(key: ConversationKey, submissionId: String) {
        val result = call("thread/queue/delete", jsonOf("threadId" to key.id, "queuedSubmissionId" to submissionId))
        check(result.getBoolean("deleted")) { "该消息已离开队列" }
        queuedAttachmentsCache.remove("${key.id}:$submissionId")
    }

    suspend fun startQueuedNow(key: ConversationKey, submissionId: String) {
        attach(key)
        call("thread/queue/start", jsonOf("threadId" to key.id, "queuedSubmissionId" to submissionId))
        queuedAttachmentsCache.remove("${key.id}:$submissionId")
    }

    /** 审批通过 Plan 后通知 Codex app-server 切换执行准备状态（`thread/prepareApprovedPlan`），返回服务端建议的首轮提示词。 */
    suspend fun prepareApprovedPlan(key: ConversationKey, planText: String? = null, attachmentPath: String? = null): String? {
        val markdown = planText?.trim().orEmpty()
        if (markdown.isEmpty()) return null
        attach(key)
        val params = jsonOf("threadId" to key.id, "markdown" to markdown)
        if (!attachmentPath.isNullOrBlank()) params.put("attachmentPath", attachmentPath)
        return runCatching {
            call("thread/prepareApprovedPlan", params).str("prompt")?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /** 单次放行被 Guardian 自动审校拦截的操作（`thread/approveGuardianDeniedAction`）。 */
    suspend fun approveGuardianDeniedAction(key: ConversationKey, reviewId: String) {
        attach(key)
        val storedEvent = repo.state(key)?.guardianDenied
            ?.takeIf { it.reviewId == reviewId }
            ?.eventJson
            ?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (storedEvent != null) {
            call("thread/approveGuardianDeniedAction", jsonOf("threadId" to key.id, "event" to storedEvent))
        } else {
            call("thread/approveGuardianDeniedAction", jsonOf("threadId" to key.id, "event" to jsonOf("id" to reviewId)))
        }
        repo.update(key) { st ->
            if (st.guardianDenied?.reviewId == reviewId) st.copy(guardianDenied = null) else st
        }
    }

    /** 线程后台终端列表与治理（`thread/backgroundTerminals/...`）。 */
    suspend fun listBackgroundTerminals(key: ConversationKey): List<BackgroundTaskEntry> =
        parseCodexBackgroundTerminals(call("thread/backgroundTerminals/list", jsonOf("threadId" to key.id)))

    suspend fun terminateBackgroundTerminal(key: ConversationKey, processId: String) {
        call("thread/backgroundTerminals/terminate", jsonOf("threadId" to key.id, "processId" to processId))
    }

    suspend fun cleanBackgroundTerminals(key: ConversationKey) {
        call("thread/backgroundTerminals/clean", jsonOf("threadId" to key.id))
    }

    private var goalEpoch = 0L

    private fun updateGoal(key: ConversationKey, block: (CodexGoalState) -> CodexGoalState) {
        val current = repo.state(key)?.codexGoal ?: return
        val next = block(current)
        if (current == next) return
        val stopped = current.goal?.status == CodexGoalStatus.ACTIVE && next.goal?.status != CodexGoalStatus.ACTIVE
        val cancelRetry = stopped && networkRetryJobs.containsKey(key.id)
        if (cancelRetry) cancelNetworkRetry(key.id)
        repo.update(key) {
            if (cancelRetry && it.activeTurnId == null) {
                it.copy(codexGoal = next, running = false, focusText = null, turnStartedAt = null)
            } else it.copy(codexGoal = next)
        }
    }

    /** 会话目标（`thread/goal/...`）。 */
    suspend fun getGoal(key: ConversationKey): String? {
        val g = parseCodexGoalText(call("thread/goal/get", jsonOf("threadId" to key.id)))
        repo.update(key) { it.copy(activeGoal = g) }
        return g
    }

    /** Reading history must not attach a thread or restart a paused goal. */
    suspend fun refreshGoal(key: ConversationKey) {
        val before = repo.state(key)?.codexGoal ?: return
        if (before.saving) return
        val epoch = goalEpoch
        try {
            val result = call("thread/goal/get", jsonOf("threadId" to key.id))
            if (epoch != goalEpoch) return
            val goal = parseCodexGoal(result, key.id)
            check(goal != null || result.has("goal") && result.isNull("goal")) { "目标数据无效" }
            updateGoal(key) { if (it.saving) it else it.updated(goal, before.revision) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            if (epoch != goalEpoch) return
            val reason = if (error is EngineException && error.code == -32601) "当前 Codex 不支持持续模式"
                else error.message?.take(160) ?: "无法读取目标"
            updateGoal(key) { if (it.revision != before.revision || it.saving) it else it.copy(readError = reason) }
        }
    }

    /** Codex starts and schedules turns itself. Never send an extra turn/start for a goal. */
    suspend fun setGoal(
        key: ConversationKey, status: CodexGoalStatus, objective: String? = null, tokenBudget: Long? = null,
    ) {
        val params = codexGoalParams(key.id, status, objective, tokenBudget)
        writeGoal(key, status, params)
    }

    suspend fun clearGoal(key: ConversationKey) {
        writeGoal(key, null, jsonOf("threadId" to key.id, "origin" to "user"))
    }

    private suspend fun prepareGoalTurns(
        key: ConversationKey, state: ConversationState = checkNotNull(repo.state(key)) { "会话已关闭" },
    ) {
        val model = state.model
        val custom = state.providerId != null
        if (custom) check(settings.provider(state.providerId)?.enabled == true) { "请先选择可用的服务商" }
        val effort = nativeRpcEffort(state.effort, custom)
        if (effort == CODEX_PERSISTENT) models(key).selectedModel(model).checkCodexEffort(effort)
        val mode = CodexTurnMode(state.collaborationMode, settings.codexCollaborationMode)
        // Leave the thread's sandbox and workspace roots intact, including read-only profiles.
        val params = jsonOf(
            "threadId" to key.id, "model" to model, "effort" to effort, "summary" to effectiveSummary(key),
            "approvalPolicy" to effectivePolicy(key), "approvalsReviewer" to effectiveReviewer(key),
            "collaborationMode" to model?.let { mode.toJson(it, effort) },
        ).put("serviceTier", nativeRpcServiceTier(state.serviceTier, custom) ?: JSONObject.NULL)
        call("thread/settings/update", params)
        submittedModes[key.id] = mode
    }

    private suspend fun writeGoal(key: ConversationKey, status: CodexGoalStatus?, params: JSONObject) {
        val epoch = goalEpoch
        val before = checkNotNull(repo.state(key)?.codexGoal) { "会话已关闭" }
        check(!before.saving) { "正在更新目标" }
        check(!repo.delegation.owns(key)) { "请先结束委派" }
        updateGoal(key) { it.copy(saving = true) }
        try {
            repo.withEngineOperation(kind.id) {
                check(epoch == goalEpoch && repo.state(key)?.codexGoal?.saving == true) { "会话已关闭" }
                var expectedStatus = before.goal?.status
                if (status == CodexGoalStatus.ACTIVE) {
                    check(!repo.isConversationBusy(key)) { "请等当前操作完成" }
                    if (before.needsResume) {
                        // Resuming an unloaded thread with an active goal immediately schedules a turn.
                        // Keep it paused until the selected model and approval policy are acknowledged.
                        val pending = checkNotNull(repo.state(key)?.codexGoal)
                        check(pending.needsResume && pending.goal == before.goal) { "目标已变更，请重新确认" }
                        val held = call("thread/goal/set", codexGoalParams(key.id, CodexGoalStatus.PAUSED))
                        check(epoch == goalEpoch) { "运行环境已切换" }
                        val paused = checkNotNull(parseCodexGoal(held, key.id)) { "无法确认目标状态" }
                        updateGoal(key) { it.updated(paused, pending.revision) }
                        expectedStatus = CodexGoalStatus.PAUSED
                        check(repo.state(key)?.codexGoal?.goal?.status == expectedStatus) { "目标未暂停，请刷新确认" }
                    }
                    attach(key)
                    check(epoch == goalEpoch && !repo.isConversationBusy(key)) { "会话状态已变更" }
                    prepareGoalTurns(key)
                    check(epoch == goalEpoch && !repo.isConversationBusy(key)) { "会话状态已变更" }
                }
                val current = checkNotNull(repo.state(key)?.codexGoal) { "会话已关闭" }
                check(current.saving && current.goal?.createdAt == before.goal?.createdAt &&
                    current.goal?.objective == before.goal?.objective && current.goal?.tokenBudget == before.goal?.tokenBudget &&
                    (status != CodexGoalStatus.ACTIVE || current.goal?.status == expectedStatus)) {
                    "目标已变更，请重新确认"
                }
                val next = if (status == null) {
                    val result = call("thread/goal/clear", params)
                    check(result.opt("cleared") == true) { "无法确认目标已清除，请刷新重试" }
                    null
                } else {
                    val result = call("thread/goal/set", params)
                    checkNotNull(parseCodexGoal(result, key.id)) { "无法确认目标状态" }
                }
                check(epoch == goalEpoch) { "运行环境已切换" }
                updateGoal(key) { it.updated(next, current.revision) }
                val actual = repo.state(key)?.codexGoal?.goal
                if (status == null) check(actual == null) { "目标已变更，请重新确认" }
                if (status == CodexGoalStatus.PAUSED) check(actual?.status == status) { "目标未暂停，请刷新确认" }
                if (status == CodexGoalStatus.ACTIVE && actual?.status == CodexGoalStatus.ACTIVE) {
                    userInterruptedThreads.remove(key.id)
                    if (repo.state(key)?.paused == true) repo.clearPaused(key)
                }
            }
        } finally {
            if (epoch == goalEpoch) updateGoal(key) { it.copy(saving = false) }
        }
    }

    /** 长期记忆状态与管理（`memory/...` + `thread/memory/...`）。 */
    suspend fun memoryStatus(key: ConversationKey? = null): MemoryStatusSummary {
        val status = runCatching { call("memory/status", jsonOf()) }.getOrNull()
        val threadMem = key?.let { runCatching { call("thread/memory/read", jsonOf("threadId" to it.id)) }.getOrNull() }
        return MemoryStatusSummary(
            ready = status?.optBoolean("v2Ready", false) == true,
            consolidatedThreads = status?.optInt("v2ConsolidatedThreads", 0) ?: 0,
            mode = threadMem?.str("mode"),
            content = threadMem?.str("summary") ?: threadMem?.str("memory") ?: threadMem?.str("content") ?: "",
        )
    }

    suspend fun setMemoryMode(key: ConversationKey, mode: String) {
        call("thread/memoryMode/set", jsonOf("threadId" to key.id, "mode" to mode))
    }

    suspend fun resetMemory() {
        call("memory/reset", null)
    }

    /** 全历史消息搜索（`thread/search`）。 */
    suspend fun searchThreads(query: String, limit: Int = 30): List<ConversationSummary> {
        val res = call("thread/search", jsonOf("searchTerm" to query.trim(), "limit" to limit))
        val rows = res.optJSONArray("data")?.objects() ?: res.optJSONArray("threads")?.objects() ?: emptyList()
        return rows.mapNotNull { row ->
            val th = row.optJSONObject("thread") ?: row
            val id = th.str("id") ?: th.str("threadId") ?: return@mapNotNull null
            ConversationSummary(
                key = key(id),
                title = displayThreadTitle(th.str("name"), th.optString("preview")),
                preview = row.str("snippet") ?: th.optString("preview"),
                cwd = th.str("cwd"),
                updatedAt = normalizeTime(th.optLong("updatedAt", System.currentTimeMillis())),
            )
        }
    }

    /** 请求下一条提示词预测（`thread/prediction/request`；结果通过 `thread/prediction/updated` 异步推送）。 */
    suspend fun requestPrediction(key: ConversationKey): String? = runCatching {
        val sourceTurnId = lastTurnIds[key.id]
            ?: repo.state(key)?.activeTurnId
            ?: repo.state(key)?.items?.asReversed()?.firstNotNullOfOrNull { (it as? TimelineItem.UserMessage)?.turnId }
            ?: return@runCatching null
        val res = call("thread/prediction/request", jsonOf("threadId" to key.id, "sourceTurnId" to sourceTurnId))
        val text = parseCodexPredictionText(res)
        if (!text.isNullOrBlank()) repo.update(key) { it.copy(nextPromptPrediction = text) }
        text
    }.getOrNull()

    /** 多账号会话列表、新增与切换（`accountSession/...`）。 */
    suspend fun accountSessionsSnapshot(refreshWorkspaceMetadata: Boolean = false): CodexAccountSessionsSnapshot = runCatching {
        val params = if (refreshWorkspaceMetadata) jsonOf("refreshWorkspaceMetadata" to true) else jsonOf()
        parseCodexAccountSessionState(call("accountSession/list", params))
    }.getOrDefault(CodexAccountSessionsSnapshot())

    suspend fun accountSessions(): List<CodexAccountSessionItem> = accountSessionsSnapshot().sessions

    private fun trackAccountBrowserLogin(res: JSONObject): String? {
        val authUrl = res.cleanStr("authUrl") ?: res.cleanStr("auth_url") ?: return null
        val loginId = res.cleanStr("loginId") ?: res.cleanStr("login_id") ?: ""
        loginFlowMutable.value = CodexLoginFlowState(loginId = loginId, type = "chatgpt", authUrl = authUrl, running = true)
        return authUrl
    }

    suspend fun addAccountSession(switchToAddedAccount: Boolean = true): String? {
        val res = call("accountSession/add", jsonOf("switchToAddedAccount" to switchToAddedAccount))
        return trackAccountBrowserLogin(res) ?: run { accountVersionFlow.value += 1; null }
    }

    suspend fun switchAccountSession(sessionId: String, accountId: String? = null, allowBrowserLogin: Boolean = true): String? {
        val resolvedAccountId = accountId?.takeIf { it.isNotBlank() }
            ?: accountSessions().firstOrNull { it.id == sessionId && !it.accountId.isNullOrBlank() }?.accountId
            ?: runCatching { call("account/read", jsonOf("refreshToken" to false)).cleanStr("userId") }.getOrNull()
            ?: sessionId
        val res = call("accountSession/switch", jsonOf("sessionId" to sessionId, "accountId" to resolvedAccountId, "allowBrowserLogin" to allowBrowserLogin))
        return trackAccountBrowserLogin(res) ?: run {
            accountVersionFlow.value += 1
            repo.launchOperation("同步账号池失败") { repo.hub.reconcileAccountPool("codex") }
            null
        }
    }

    /** 原生 Hooks 与插件列表（`hooks/list`、`plugin/...`）。 */
    suspend fun listHooks(): List<CodexHookSummary> = runCatching {
        parseCodexHooks(call("hooks/list", jsonOf()))
    }.getOrDefault(emptyList())

    suspend fun listNativePlugins(cwd: String? = null, forceRefetch: Boolean = false): List<CodexPluginSummary> = runCatching {
        val installedRes = runCatching { call("plugin/installed", jsonOf()) }.getOrNull()
        // Codex 0.177+ 默认无过滤会拉取数万条全局远程插件（>180 MB），仅拉取本地与精选市场以防单帧超限断连
        val params = jsonOf("marketplaceKinds" to JSONArray().put("local"))
        if (!cwd.isNullOrBlank()) params.put("cwds", JSONArray().put(cwd))
        if (forceRefetch) params.put("forceRefetch", true)
        val listRes = try {
            call("plugin/list", params)
        } catch (err: com.galiais.agent.CliRpcException) {
            if (err.code == -32602) {
                val fallback = jsonOf()
                if (!cwd.isNullOrBlank()) fallback.put("cwds", JSONArray().put(cwd))
                if (forceRefetch) fallback.put("forceRefetch", true)
                call("plugin/list", fallback)
            } else throw err
        }
        parseCodexPlugins(listRes, installedRes)
    }.getOrDefault(emptyList())

    suspend fun setNativePluginEnabled(pluginId: String, enabled: Boolean) {
        call(
            "config/value/write",
            jsonOf(
                "keyPath" to "plugins.$pluginId.enabled",
                "value" to enabled,
                "mergeStrategy" to "replace",
            ),
        )
    }

    suspend fun readNativePluginDetail(plugin: CodexPluginSummary): CodexPluginDetail? = runCatching {
        val params = jsonOf("pluginName" to plugin.pluginName.ifBlank { plugin.name })
        if (!plugin.marketplacePath.isNullOrBlank()) params.put("marketplacePath", plugin.marketplacePath)
        else if (!plugin.remoteMarketplaceName.isNullOrBlank()) params.put("remoteMarketplaceName", plugin.remoteMarketplaceName)
        else if (plugin.marketplaceName.isNotBlank()) params.put("remoteMarketplaceName", plugin.marketplaceName)
        parseCodexPluginDetail(call("plugin/read", params))
    }.getOrNull()

    suspend fun installNativePlugin(plugin: CodexPluginSummary) {
        val params = jsonOf("pluginName" to plugin.pluginName.ifBlank { plugin.name })
        if (!plugin.marketplacePath.isNullOrBlank()) {
            params.put("marketplacePath", plugin.marketplacePath)
        } else if (!plugin.remoteMarketplaceName.isNullOrBlank()) {
            params.put("remoteMarketplaceName", plugin.remoteMarketplaceName)
        }
        call("plugin/install", params)
    }

    suspend fun installNativePlugin(pluginId: String) {
        val found = listNativePlugins().firstOrNull { it.id == pluginId || it.pluginName == pluginId }
        if (found != null) {
            installNativePlugin(found)
        } else {
            call("plugin/install", jsonOf("pluginName" to pluginId))
        }
    }

    suspend fun uninstallNativePlugin(pluginId: String) {
        call("plugin/uninstall", jsonOf("pluginId" to pluginId))
    }

    /** 拉取 Codex 已接入应用 / 连接器（`app/list`）。 */
    suspend fun listApps(threadId: String? = null, forceRefetch: Boolean = false): List<CodexAppSummary> = runCatching {
        val params = jsonOf("limit" to 100)
        if (!threadId.isNullOrBlank()) params.put("threadId", threadId)
        if (forceRefetch) params.put("forceRefetch", true)
        parseCodexApps(call("app/list", params))
    }.getOrDefault(emptyList())

    /** 添加自定义插件市场（`marketplace/add`）。 */
    suspend fun addMarketplace(source: String, refName: String? = null): String {
        val params = jsonOf("source" to source.trim())
        if (!refName.isNullOrBlank()) params.put("refName", refName.trim())
        val res = call("marketplace/add", params)
        return res.str("marketplaceName") ?: source.trim()
    }

    suspend fun upgradeMarketplace(marketplaceName: String): String {
        val res = call("marketplace/upgrade", jsonOf("marketplaceName" to marketplaceName.trim()))
        return res.str("marketplaceName") ?: marketplaceName.trim()
    }

    suspend fun removeMarketplace(marketplaceName: String) {
        call("marketplace/remove", jsonOf("marketplaceName" to marketplaceName.trim()))
    }

    /** 原生快捷 Shell 执行（`thread/shellCommand`，对应输入框 `!cmd`）。 */
    suspend fun runShellCommand(key: ConversationKey, command: String, timeoutMs: Long? = 120_000L) {
        attach(key)
        val params = jsonOf("threadId" to key.id, "command" to command)
        if (timeoutMs != null && timeoutMs > 0) params.put("timeoutMs", timeoutMs)
        call("thread/shellCommand", params)
    }

    override suspend fun models(key: ConversationKey?): List<ModelOption> {
        val pid = if (key == null) settings.codexProviderId else repo.state(key)?.providerId
        return modelsForProvider(pid, allowFallback = pid != null)
    }

    suspend fun modelsForProvider(providerId: String?, allowFallback: Boolean = false): List<ModelOption> {
        val provider = providerId?.let { settings.provider(it)?.takeIf { p -> p.enabled } ?: return emptyList() }
        val customEfforts = settings.customReasoningEfforts
        val customTiers = settings.customServiceTiers
        if (provider != null && provider.isRoutingGroup) {
            return provider.configuredModels(extraCustomEfforts = customEfforts, extraCustomTiers = customTiers)
        }
        val nowMs = System.currentTimeMillis()
        val acctVer = accountVersionFlow.value
        val cachedCatalog = cachedOpenAiCatalog
            ?.takeIf { it.accountVersion == acctVer && nowMs - it.fetchedAtMs < 60_000L && it.models.isNotEmpty() }
            ?.models
        val baseCatalog = if (cachedCatalog != null) {
            cachedCatalog
        } else {
            val result = linkedMapOf<String, ModelOption>()
            val cursors = mutableSetOf<String>()
            var cursor: String? = null
            try {
                do {
                    // Codex 0.175+ 的 model/list 仅检查进程启动时缓存的 model_providers（config/batchWrite 热重载不会刷新它），
                    // 且所有自定义服务商均复用 Codex 内置模型元数据目录；统一传 "openai" 避免新增服务商后不重启即报 modelProviderNotConfigured。
                    val page = call("model/list", jsonOf("modelProvider" to "openai",
                        "limit" to 100, "cursor" to cursor, "includeHidden" to false))
                    page.arr("data").objects().filterNot { it.optBoolean("hidden") }.forEach {
                        val id = it.str("model") ?: it.getString("id")
                        val reportedEfforts = it.arr("supportedReasoningEfforts").objects().mapNotNull { option -> option.str("reasoningEffort") }
                        val reportedTiers = it.arr("serviceTiers").objects().map { tier ->
                            ServiceTierOption(tier.getString("id"), tier.getString("name"), tier.str("description") ?: "")
                        }
                        result[id] = ModelOption(id, it.str("displayName") ?: id, it.optString("description"),
                            it.optBoolean("isDefault"),
                            efforts = reportedEfforts,
                            defaultEffort = it.str("defaultReasoningEffort"),
                            serviceTiers = mergeServiceTiers(reportedTiers, emptyList(), includeBuiltinDefaults = true),
                            defaultServiceTier = it.str("defaultServiceTier"))
                    }
                    cursor = page.str("nextCursor")?.takeIf { it.isNotBlank() }
                    check(cursor == null || cursors.add(cursor)) { "模型列表返回重复分页标识，已停止加载" }
                } while (cursor != null)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (e: Exception) {
                if (provider != null && allowFallback) {
                    return provider.configuredModels(extraCustomEfforts = customEfforts, extraCustomTiers = customTiers)
                }
                throw e
            }
            result.values.toList().also { list ->
                if (list.isNotEmpty()) cachedOpenAiCatalog = CachedCodexModelCatalog(nowMs, acctVer, list)
            }
        }
        if (provider != null) {
            return provider.configuredModels(baseCatalog, extraCustomEfforts = customEfforts, extraCustomTiers = customTiers)
        }
        return baseCatalog
    }

    override suspend fun setProvider(key: ConversationKey, providerId: String?, model: String?): ConversationKey {
        val current = repo.state(key) ?: error("会话不存在")
        check(!current.running && !current.reverting) { "请先结束当前任务再切换服务商" }
        val target = providerId?.let { settings.provider(it)?.takeIf { p -> p.enabled } ?: error("所选服务商不可用") }
        // 新建的空线程可能还没有 rollout；只有本进程确认创建且加载完成的空线程可以重新创建。
        val knownEmpty = key.id in newEmptyThreads && current.loaded && current.items.isEmpty() &&
            current.historyCursor == null && current.summary.preview.isBlank()
        titleJobs.remove(key.id)?.cancel()
        val metadata = if (knownEmpty) null else readThread(key)
        check(metadata?.obj("status")?.str("type") != "active") { "请先结束当前任务再切换服务商" }
        val sourceWire = metadata?.str("modelProvider") ?: if (current.providerId != null) gatewayWire else "openai"
        if (target == null && sourceWire == "openai") {
            if (!model.isNullOrBlank() && model != current.model) setModel(key, model)
            return key
        }
        val nextModel = model?.takeIf(String::isNotBlank)
            ?: current.model.takeIf { target != null && current.providerId == target.id }
            ?: target?.models?.firstOrNull()
        require(target == null || nextModel != null) { "请填写目标服务商的模型 ID" }
        val binding = target?.let { Route(it.id, requireNotNull(nextModel), key.id) }
        val window = inferModelContextWindow(nextModel)
        if (isGatewayWire(sourceWire) && binding != null) {
            withThreadRouteLock(key.id) {
                ensureWire(sourceWire)
                bind(key, binding)
                repo.update(key) { it.copy(providerId = binding.providerId, model = binding.model, effort = null,
                    serviceTier = null, tokenUsage = it.tokenUsage?.copy(contextWindow = window)) }
            }
            return key
        }
        // Codex 恢复线程时会校验原生服务商标识，只有跨越这条边界才需要分支。
        if (isGatewayWire(sourceWire)) ensureWire(sourceWire)
        val targetWire = if (target == null) "openai" else gatewayWire
        val newRoute = binding?.copy(scope = newId())
        if (newRoute != null) ensureWire(targetWire)
        val cwd = metadata?.str("cwd") ?: current.summary.cwd ?: settings.defaultCwd
        val environment = repo.envSsh.effectiveEnvironment(cwd)
        val config = jsonOf("model_reasoning_summary" to effectiveSummary(key), "web_search" to current.webSearch)
        if (newRoute != null) config.useRoute(targetWire, newRoute)
        if (environment.length() > 0) config.put("shell_environment_policy.set", environment)
        if (target != null && window != null) {
            config.put("model_context_window", window)
            config.put("model_auto_compact_token_limit", window * 85L / 100L)
        }
        val sandbox = sandboxFor(key, current)
        val params = jsonOf("cwd" to cwd, "modelProvider" to targetWire, "model" to nextModel,
            "sandbox" to sandbox, "approvalPolicy" to effectivePolicy(key),
            "approvalsReviewer" to effectiveReviewer(key), "config" to config).put("serviceTier", JSONObject.NULL)
        if (knownEmpty) {
            params.put("dynamicTools", buildDynamicTools(settings.delegationEnabled && current.summary.parent == null))
        }
        val result = if (knownEmpty) call("thread/start", params) else {
            // fork 按源线程的持久记录读取历史，不要求旧服务商仍可恢复或鉴权。
            call("thread/fork", params.put("threadId", key.id).put("excludeTurns", true))
        }
        val thread = result.getJSONObject("thread")
        val next = key(thread.getString("id"))
        val actualWire = result.str("modelProvider") ?: thread.str("modelProvider")
        check(actualWire == targetWire) { "Codex 未应用所选服务商，原会话已保留" }
        if (newRoute != null) bindNewThread(next, newRoute, empty = knownEmpty)
        val title = (metadata?.str("name") ?: emptyThreadNames[key.id])?.takeIf { it.isNotBlank() && !isLegacyTitleInstruction(it.trim()) }
        attached += next.id
        if (knownEmpty) newEmptyThreads += next.id
        repo.update(next) {
            current.copy(summary = summary(thread, current.summary.parent, current.summary.parentKind).copy(title = title ?: current.summary.title, cwd = cwd),
                loaded = knownEmpty, codexSandboxMode = sandbox, historyCursor = null, historyError = null,
                loadingEarlier = false, providerId = providerId, model = newRoute?.model ?: result.str("model") ?: nextModel,
                effort = null, serviceTier = null, tokenUsage = current.tokenUsage?.copy(contextWindow = window))
        }
        repo.persistOptions(next)
        repo.replaceGroupMember(key, next)
        // 新线程已可继续时才处理来源；归档失败仍保留两条原生记录。
        if (title != null) try {
            rename(next, title)
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (e: Exception) { android.util.Log.w("GALIAIS", "未能同步会话名称", e) }
        try {
            if (knownEmpty) {
                call("thread/unsubscribe", jsonOf("threadId" to key.id))
                if (isGatewayWire(sourceWire)) forgetRoute(key)
            } else archive(key)
            repo.remove(key)
            attached -= key.id
            newEmptyThreads -= key.id
        } catch (cancel: kotlinx.coroutines.CancellationException) { throw cancel }
        catch (e: Exception) { repo.notify("已切换服务商，原会话仍保留在列表中") }
        return next
    }

    /** 同步审批策略到已附加线程（供持续目标/审校/命令生效），运行中同时更新当前轮审校者。 */
    suspend fun syncApprovalSettings(key: ConversationKey, policy: String, reviewer: String, prevPolicy: String?, prevReviewer: String?) {
        if (key.id in attached) try { call("thread/settings/update", buildCodexApprovalSettingsParams(key.id, policy, reviewer, sandboxPolicyFor(key))) } catch (c: CancellationException) { throw c } catch (_: Exception) {}
        if (repo.state(key)?.running == true) {
            if (reviewer != prevReviewer) updateActiveTurnSettings(key, approvalsReviewer = reviewer)
            else if (policy != prevPolicy) repo.notify("已切换审批策略，下一轮生效")
        }
    }

    /** 运行中实时更新当前 Turn 的模型/推理强度/服务档位/审校者（Codex 0.174.0 `turn/settings/update`）。 */
    suspend fun updateActiveTurnSettings(
        key: ConversationKey, model: String? = null, effort: String? = null,
        summary: String? = null, serviceTier: String? = null, approvalsReviewer: String? = null,
    ) {
        val st = repo.state(key) ?: return
        val turnId = st.activeTurnId ?: return
        if (!st.running) return
        val params = jsonOf("threadId" to key.id, "turnId" to turnId)
        if (model != null) params.put("model", model); if (effort != null) params.put("effort", effort)
        if (summary != null) params.put("summary", resolveCodexWireReasoningSummary(summary))
        if (serviceTier != null) params.put("serviceTier", serviceTier); if (approvalsReviewer != null) params.put("approvalsReviewer", approvalsReviewer)
        try {
            val result = call("turn/settings/update", params)
            if (result.str("status") == "targetUnavailable" && repo.state(key)?.activeTurnId == turnId) repo.notify("当前轮不再接受设置，下一轮生效")
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { if (repo.state(key)?.activeTurnId == turnId) repo.notify("当前轮未应用新设置，下一轮生效") }
    }

    override suspend fun setModel(key: ConversationKey, model: String?) {
        val selected = model ?: models(key).firstOrNull { it.isDefault }?.id ?: error("未取得默认模型，请选择具体模型")
        val before = checkNotNull(repo.state(key)) { "会话已关闭" }
        val switchingPreset = before.effort == CODEX_PERSISTENT
        val live = before.running || before.codexGoal.goal?.status == CodexGoalStatus.ACTIVE && !before.codexGoal.detached
        val capability = if (live) models(key).selectedModel(selected) else null
        if (live) require(capability != null && (!switchingPreset || capability.defaultEffort != null)) {
            "当前模型缺少切换设置，请等任务暂停后再切换"
        }
        val defaultEffort = capability?.defaultEffort
        withThreadRouteLock(key.id) {
            val current = checkNotNull(repo.state(key)) { "会话已关闭" }
            current.providerId?.let { id ->
                require(settings.provider(id)?.enabled == true) { "请先选择可用的服务商" }
                bind(key, Route(id, selected, key.id))
            }
            if (current.codexGoal.goal?.status == CodexGoalStatus.ACTIVE && !current.codexGoal.detached) {
                try {
                    prepareGoalTurns(key, current.copy(model = selected, effort = defaultEffort, serviceTier = null))
                } catch (failure: Exception) {
                    if (current.providerId != null && current.model != null) {
                        bind(key, Route(current.providerId, current.model, key.id, current.serviceTier, current.effort))
                    }
                    throw failure
                }
            }
            repo.update(key) { st ->
                val nextWin = inferModelContextWindow(selected)
                st.copy(
                    model = selected,
                    effort = null,
                    serviceTier = null,
                    tokenUsage = st.tokenUsage?.let { u -> if (nextWin != null) u.copy(contextWindow = nextWin) else u },
                )
            }
        }
        if (repo.state(key)?.running == true) updateActiveTurnSettings(key, model = selected, effort = defaultEffort)
    }

    override suspend fun setEffort(key: ConversationKey, effort: String?) {
        val current = repo.state(key)
        val capability = models(key).selectedModel(current?.model)
        val allowed = capability?.reasoningEfforts().orEmpty()
        require(effort == null || (allowed.isEmpty() && current?.providerId == null && effort in REASONING_EFFORT_VALUES) || effort in allowed) {
            "当前模型不支持所选推理强度"
        }
        val isCustom = current?.providerId != null
        val effective = effort ?: capability?.defaultEffort
        withThreadRouteLock(key.id) {
            val latest = checkNotNull(repo.state(key)) { "会话已关闭" }
            check(latest.model == current?.model && latest.providerId == current?.providerId) { "模型已变更，请重新选择" }
            val pid = latest.providerId
            if (pid != null) patchGatewayRouteOptions(key, pid, latest.serviceTier, effort)
            // turn/settings/update only affects the current turn. Native goal continuations use thread settings.
            if (latest.codexGoal.goal?.status == CodexGoalStatus.ACTIVE && !latest.codexGoal.detached) {
                try {
                    prepareGoalTurns(key, latest.copy(effort = effective))
                } catch (failure: Exception) {
                    if (pid != null) patchGatewayRouteOptions(key, pid, latest.serviceTier, latest.effort)
                    throw failure
                }
            }
            repo.update(key) { it.copy(effort = effort) }
        }
        val running = repo.state(key)?.running == true
        if (running) {
            val rpcEffort = nativeRpcEffort(effective, isCustom)
            if (effective == null) {
                repo.notify("已恢复默认推理强度，下一轮生效")
            } else if (rpcEffort != null) {
                updateActiveTurnSettings(key, effort = rpcEffort)
            } else {
                repo.notify("已切换自定义推理强度，将在下一轮生效")
            }
        }
    }

    suspend fun setServiceTier(key: ConversationKey, tier: String?) {
        require(tier == null || isValidModelOptionToken(tier)) { "速度档位名称无效" }
        val current = repo.state(key)
        val capability = models(key).selectedModel(current?.model)
        val allowed = capability?.serviceTiers.orEmpty()
        require(tier == null || capability == null || allowed.any { it.id == tier }) {
            "当前模型不支持所选速度档位"
        }
        val previous = current?.serviceTier
        val isCustom = current?.providerId != null
        withThreadRouteLock(key.id) {
            val latest = repo.state(key) ?: return@withThreadRouteLock
            val pid = latest.providerId
            repo.update(key) { it.copy(serviceTier = tier) }
            if (pid != null) {
                try {
                    patchGatewayRouteOptions(key, pid, tier, latest.effort)
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    repo.update(key) { it.copy(serviceTier = previous) }
                    throw cancel
                } catch (e: Exception) {
                    repo.update(key) { it.copy(serviceTier = previous) }
                    throw e
                }
            }
        }
        repo.persistOptions(key)
        val running = repo.state(key)?.running == true
        if (running) {
            val rpcTier = nativeRpcServiceTier(tier, isCustom)
            if (tier == null) {
                repo.notify("已恢复默认速度档位，下一轮生效")
            } else if (rpcTier != null) {
                updateActiveTurnSettings(key, serviceTier = rpcTier)
            } else {
                repo.notify("已切换自定义速度档位，将在下一轮生效")
            }
        }
    }

    fun notifyAccountChanged() {
        cachedOpenAiCatalog = null
        accountVersionFlow.value++
    }

    suspend fun reconcileOfficialSessionModelsAfterAccountSwitch() {
        cachedOpenAiCatalog = null
        val fresh = runCatching { modelsForProvider(null) }.getOrDefault(emptyList())
        if (fresh.isEmpty()) return
        repo.conversations.value.forEach { (key, state) ->
            if (key.engine != kind || state.providerId != null || state.running) return@forEach
            val updated = reconcileOfficialConversationModelAfterAccountSwitch(
                state = state,
                newModels = fresh,
                forceAdoptDefault = true,
            ) ?: return@forEach
            repo.update(key) { st -> if (st.providerId != null || st.running) st else updated }
            repo.persistOptions(key)
            repo.invalidateSnapshot(key)
        }
    }

    suspend fun account(): JSONObject = call("account/read", jsonOf("refreshToken" to false))
    suspend fun loginWithApiKey(apiKey: String) {
        require(apiKey.isNotBlank() && !apiKey.contains('\n')) { "API Key 格式无效" }
        call("account/login/start", jsonOf("type" to "apiKey", "apiKey" to apiKey.trim()))
        loginFlowMutable.value = null
        accountVersionFlow.value++
        runCatching { repo.hub.reconcileAccountPool("codex") }
    }
    /** 启动官方 ChatGPT 浏览器 OAuth 登录（返回 authUrl + loginId）。 */
    suspend fun startChatGptOAuthLogin(): CodexLoginFlowState {
        val res = call("account/login/start", jsonOf("type" to "chatgpt"))
        val state = CodexLoginFlowState(
            loginId = res.str("loginId") ?: "",
            type = "chatgpt",
            authUrl = res.str("authUrl") ?: res.str("url"),
            running = true,
        )
        loginFlowMutable.value = state
        return state
    }
    /** 启动官方 ChatGPT 设备码登录（推荐手机端，不依赖 localhost 回调）。 */
    suspend fun startDeviceCodeLogin(): CodexLoginFlowState {
        val res = call("account/login/start", jsonOf("type" to "chatgptDeviceCode"))
        val state = CodexLoginFlowState(
            loginId = res.str("loginId") ?: "",
            type = "chatgptDeviceCode",
            authUrl = res.str("verificationUrl") ?: res.str("verificationUri") ?: res.str("authUrl") ?: "https://auth.openai.com/codex/device",
            userCode = res.str("userCode") ?: res.str("user_code") ?: res.str("deviceCode"),
            running = true,
        )
        loginFlowMutable.value = state
        return state
    }
    suspend fun cancelLogin() {
        val current = loginFlowMutable.value
        if (current != null && current.loginId.isNotBlank()) {
            runCatching { call("account/login/cancel", jsonOf("loginId" to current.loginId)) }
        }
        loginFlowMutable.value = null
    }
    fun dismissLoginError() {
        if (loginFlowMutable.value?.running != true) {
            loginFlowMutable.value = null
        }
    }
    suspend fun startMcpOAuthLogin(serverName: String): String? {
        val res = call("mcpServer/oauth/login", jsonOf("name" to serverName))
        return res.str("authorizationUrl") ?: res.str("authUrl") ?: res.str("url")
    }
    suspend fun logout() {
        call("account/logout")
        loginFlowMutable.value = null
        accountVersionFlow.value++
        runCatching { repo.hub.reconcileAccountPool("codex") }
    }

    private fun status(value: String?) = when (value) {
        "completed" -> ItemStatus.COMPLETED; "failed", "interrupted" -> ItemStatus.FAILED; "declined" -> ItemStatus.DECLINED
        else -> ItemStatus.RUNNING
    }

    private fun summarizeCommandActions(arr: JSONArray?): String? {
        if (arr == null || arr.length() == 0) return null
        val labels = arr.objects().mapNotNull { a ->
            when (a.optString("type")) {
                "read" -> "读取 " + (a.str("name") ?: a.str("path")?.substringAfterLast('/') ?: "文件")
                "listFiles" -> "列出目录" + (a.str("path")?.let { " ${it.substringAfterLast('/')}" } ?: "")
                "search" -> "搜索" + (a.str("query")?.let { " \"$it\"" } ?: "")
                else -> null
            }
        }.distinct()
        return labels.take(2).joinToString(" · ").takeIf { it.isNotBlank() }
    }

    private fun mapItem(key: ConversationKey, item: JSONObject, live: Boolean): TimelineItem? {
        val id = item.optString("id")
        return when (item.optString("type")) {
            "userMessage" -> codexUserMessage(item).takeUnless {
                it.images.isEmpty() && it.imageCount == 0 && it.documents.isEmpty() && isSyntheticNonUserTimelineMessage(it.text)
            }
            "agentMessage" -> codexAgentMessage(item, live).let { message ->
                if (!live && message.questions.isEmpty() && isSyntheticInterruptMarkerText(message.text)) null
                else if (message.questions.isEmpty()) message
                else message.copy(questionAnswers = repo.settings.asyncQuestionAnswers(key, id))
            }
            "reasoning" -> {
                val parts = item.arr("summary").strings().withIndex().associate { it.index to it.value }
                val contentText = item.optJSONArray("content")?.let { arr ->
                    buildList {
                        for (i in 0 until arr.length()) {
                            val el = arr.opt(i)
                            val txt = when (el) {
                                is String -> el.takeIf { it.isNotBlank() }
                                is JSONObject -> (el.str("text") ?: el.str("content"))?.takeIf { it.isNotBlank() }
                                else -> null
                            }
                            if (txt != null) add(txt)
                        }
                    }.joinToString("\n\n")
                }.orEmpty()
                val rawText = item.str("text")?.takeIf { it.isNotBlank() } ?: contentText
                TimelineItem.Reasoning(id, rawText, streaming = live,
                    summaryParts = parts.takeIf { it.values.any(String::isNotBlank) },
                    startedAtMs = item.optLong("startedAtMs", 0L).takeIf { it > 0L },
                    completedAtMs = item.optLong("completedAtMs", 0L).takeIf { it > 0L })
            }
            "plan" -> {
                val txt = item.optString("text")
                TimelineItem.Plan(
                    id = id,
                    text = txt,
                    title = extractPlanTitle(txt),
                    streaming = live,
                    status = if (live) ItemStatus.RUNNING else ItemStatus.COMPLETED,
                )
            }
            "commandExecution" -> TimelineItem.CommandRun(
                id = id,
                command = item.optString("command"),
                cwd = item.str("cwd"),
                output = item.str("aggregatedOutput") ?: "",
                exitCode = if (item.isNull("exitCode") || !item.has("exitCode")) null else item.optInt("exitCode"),
                status = status(item.str("status")),
                actionSummary = summarizeCommandActions(item.optJSONArray("commandActions")),
                durationMs = if (item.has("durationMs") && !item.isNull("durationMs")) item.optLong("durationMs", -1L).takeIf { it >= 0L } else null,
            )
            "fileChange" -> TimelineItem.FileEdit(id, item.arr("changes").objects().map {
                FileDiff(it.optString("path"), it.obj("kind")?.optString("type") ?: "update", it.optString("diff"))
            }, status(item.str("status")))
            "mcpToolCall" -> TimelineItem.ToolCall(id, item.optString("server") + "." + item.optString("tool"), item.opt("arguments").pretty(),
                toolOutputText(item.opt("result")) ?: toolOutputText(item.opt("error")),
                status(item.str("status")))
            "dynamicToolCall" -> if (item.optString("tool") in setOf(DELEGATE_TO_CLAUDE, DELEGATE_TO_AGENT)) {
                val args = item.obj("arguments")
                val resultText = item.optJSONArray("contentItems")?.objects()?.joinToString("\n") { it.optString("text") }
                val reportedAgent = resultText?.let { Regex("agent=([a-z0-9_-]+) · session_id=").find(it)?.groupValues?.get(1) }
                val targetId = reportedAgent ?: args?.str("agent_id")?.trim()?.lowercase()
                    ?.takeIf { it.isNotBlank() && it != "inherit" && it != "self" }
                    ?: if (item.optString("tool") == DELEGATE_TO_CLAUDE) "claude" else "codex"
                if (live) null else TimelineItem.Delegation(
                    id = id,
                    target = EngineKind.of(targetId),
                    task = args?.str("task") ?: item.opt("arguments").pretty(1000),
                    child = null,
                    result = item.optJSONArray("contentItems")?.objects()?.joinToString("\n") { it.optString("text") },
                    status = dynamicToolStatus(item, status(item.str("status"))),
                    description = args?.str("description"),
                    model = args?.str("model"),
                    effort = args?.str("effort"),
                    resumed = !args?.str("resume_session_id").isNullOrBlank(),
                )
            } else TimelineItem.ToolCall(id, item.optString("tool"),
                item.opt("arguments").pretty(), toolOutputText(item.optJSONArray("contentItems")), dynamicToolStatus(item, status(item.str("status"))))
            "webSearch" -> {
                val action = item.obj("action")
                val actionType = action?.str("type")
                val inputDesc = when (actionType) {
                    "openPage" -> action.str("url") ?: item.optString("query")
                    "findInPage" -> listOfNotNull(action.str("pattern"), action.str("url")).joinToString(" · ")
                    else -> action?.str("query") ?: item.optString("query")
                }
                val title = when (actionType) {
                    "openPage" -> "打开网页"
                    "findInPage" -> "页内查找"
                    else -> "网页搜索"
                }
                TimelineItem.ToolCall(id, title, inputDesc, toolOutputText(item.opt("results")), if (live) ItemStatus.RUNNING else ItemStatus.COMPLETED)
            }
            "collabAgentToolCall" -> {
                val toolLabel = item.optString("tool").ifBlank { "collab" }
                val prompt = item.str("prompt").orEmpty()
                val receivers = item.optJSONArray("receiverThreadIds")?.strings().orEmpty()
                val statesObj = item.obj("agentsStates")
                val stateThreadIds = statesObj?.keys()?.asSequence()?.toList().orEmpty()
                val allThreadIds = (receivers + stateThreadIds).map(String::trim).filter(String::isNotBlank).distinct()
                val modelInfo = listOfNotNull(item.str("model"), item.str("reasoningEffort")?.let { "effort=$it" }).joinToString(" · ")
                val inputObj = jsonOf(
                    "prompt" to prompt.ifBlank { null },
                    "model" to modelInfo.ifBlank { null },
                    "receiverThreadIds" to allThreadIds.takeIf { it.isNotEmpty() }?.let(::JSONArray),
                )
                val stateSummary = statesObj?.keys()?.asSequence()?.mapNotNull { tid ->
                    val st = statesObj.optJSONObject(tid) ?: return@mapNotNull null
                    val s = st.str("status") ?: "unknown"
                    val m = st.str("message")?.takeIf { it.isNotBlank() }?.let { "：$it" }.orEmpty()
                    "${tid.take(8)} [$s]$m"
                }?.joinToString("\n")?.takeIf { it.isNotBlank() }
                TimelineItem.ToolCall(
                    id = id,
                    name = "子代理 $toolLabel",
                    input = if (prompt.isNotBlank() && allThreadIds.isEmpty() && modelInfo.isBlank()) prompt else inputObj.toString(),
                    result = stateSummary,
                    status = status(item.str("status")),
                )
            }
            "subAgentActivity" -> {
                val actKind = item.str("kind") ?: "activity"
                val agentPath = item.str("agentPath") ?: item.str("agentThreadId")?.take(8) ?: "子代理"
                val meta = listOfNotNull(item.str("model"), item.str("reasoningEffort")).joinToString(" · ")
                val st = when (actKind) {
                    "completed" -> ItemStatus.COMPLETED
                    "interrupted", "failed" -> ItemStatus.FAILED
                    else -> if (live) ItemStatus.RUNNING else ItemStatus.COMPLETED
                }
                val label = when (actKind) {
                    "started" -> "子代理启动"
                    "interacted" -> "子代理交互"
                    "interrupted" -> "子代理中断"
                    "completed" -> "子代理完成"
                    else -> "子代理活动"
                }
                TimelineItem.ToolCall(id, label, listOfNotNull(agentPath, meta.ifBlank { null }).joinToString(" · "), item.str("agentThreadId"), st)
            }
            "sleep" -> {
                val ms = item.optLong("durationMs", 0L)
                val sec = if (ms >= 1000L) "${ms / 1000}s" else "${ms}ms"
                TimelineItem.ToolCall(id, "等待", sec, null, if (live) ItemStatus.RUNNING else ItemStatus.COMPLETED)
            }
            "hookPrompt" -> {
                val frags = item.optJSONArray("fragments")?.objects()
                    ?.mapNotNull { it.str("text")?.takeIf(String::isNotBlank) }
                    ?.joinToString("\n")
                    .orEmpty()
                if (frags.isBlank()) null else TimelineItem.Notice(id, "Hook 补充内容 · ${frags.take(180)}")
            }
            "functionCallOutput" -> {
                val fnName = listOfNotNull(item.str("namespace"), item.str("name")).joinToString(".").ifBlank { "function" }
                TimelineItem.ToolCall(id, fnName, "", toolOutputText(item.opt("output")), ItemStatus.COMPLETED)
            }
            "imageView" -> TimelineItem.ToolCall(
                id, "view_image", jsonOf("path" to item.optString("path")).toString(), null,
                if (live) ItemStatus.RUNNING else ItemStatus.COMPLETED,
            )
            "imageGeneration" -> {
                val prompt = item.str("revisedPrompt") ?: item.str("prompt") ?: "图像生成"
                val failure = item.str("failure")
                val savedPath = item.str("savedPath") ?: item.str("path") ?: item.str("outputPath")
                val fileId = item.str("fileId")
                val rawResult = item.str("result")?.takeUnless { it.length > 256 && !it.contains(' ') }
                val summaryOut = failure?.let { "生成失败：$it" }
                    ?: savedPath
                    ?: fileId?.let { "已生成图像 · $it" }
                    ?: rawResult
                    ?: if (item.has("result")) "图像已生成" else null
                TimelineItem.ToolCall(id, "图像生成", prompt, summaryOut, if (failure != null) ItemStatus.FAILED else status(item.str("status")))
            }
            "contextCompaction" -> TimelineItem.Notice(id, "上下文已压缩")
            "enteredReviewMode" -> TimelineItem.Notice(id, "进入代码审查：" + item.optString("review"))
            "exitedReviewMode" -> {
                val reviewText = item.str("review")?.takeIf { it.isNotBlank() }
                TimelineItem.Notice(id, if (reviewText != null) "代码审查完成：${reviewText.take(240)}" else "代码审查结束")
            }
            else -> null
        }
    }

    private fun appendText(key: ConversationKey, id: String, delta: String, deltaKind: String, create: () -> TimelineItem) {
        repo.appendStreamingDelta(key, id, delta, deltaKind, create = create)
    }

    private fun finishTextItems(key: ConversationKey, exceptId: String? = null, endedAt: Long = System.currentTimeMillis()) {
        repo.finishStreamingItems(key, endedAt) { item ->
            item.id != exceptId && (item is TimelineItem.AgentMessage || item is TimelineItem.Reasoning)
        }
    }

    private fun appendReasoningSummary(key: ConversationKey, params: JSONObject) {
        val id = params.getString("itemId")
        val rawIndex = params.get("summaryIndex")
        require(rawIndex is Number && rawIndex.toDouble().isFinite() && rawIndex.toDouble() == rawIndex.toLong().toDouble() && rawIndex.toLong() in 0..Int.MAX_VALUE.toLong()) { "推理摘要分段编号无效" }
        val index = rawIndex.toInt()
        val delta = if (params.has("delta")) params.getString("delta") else ""
        if (delta.isEmpty()) {
            repo.mutateItem(key, id, { TimelineItem.Reasoning(id, "", true, null, System.currentTimeMillis()) }) { item ->
                if (item !is TimelineItem.Reasoning) item
                else {
                    val parts = item.summaryParts
                    if (parts == null) item
                    else item.copy(summaryParts = parts + (index to parts[index].orEmpty()))
                }
            }
        } else {
            repo.appendStreamingDelta(key, id, delta, "reasoning_part", summaryIndex = index) {
                TimelineItem.Reasoning(id, "", true, null, System.currentTimeMillis())
            }
        }
    }

    override fun onEvent(event: EngineEvent) {
        if (event.isRequest) { onRequest(event); return }
        val params = event.params
        val threadKey = params.str("threadId")?.let(::key)
        when (event.method) {
            "thread/started" -> params.obj("thread")?.let { thread ->
                val tid = thread.getString("id")
                val key = key(tid)
                val parentKey = thread.str("parentThreadId")?.let(::key)
                val wire = thread.str("modelProvider")
                val startedProvider = if (wire == null || isGatewayWire(wire)) {
                    threadProviderIds[tid] ?: repo.state(key)?.providerId
                        ?: parentKey?.let { threadProviderIds[it.id] ?: repo.state(it)?.providerId }
                        ?: CustomProvider.fromCodexProviderId(wire)
                } else null
                if (startedProvider != null) threadProviderIds[tid] = startedProvider else threadProviderIds.remove(tid)
                repo.update(key) {
                    it.copy(
                        summary = summary(thread, it.summary.parent, it.summary.parentKind).let { s -> if (it.summary.title != "新会话" && thread.str("name") == null) s.copy(title = it.summary.title) else s },
                        providerId = startedProvider,
                    )
                }
                if (parentKey != null && isGatewayWire(wire)) {
                    repo.launchOperation("保存子会话服务商失败") { routeFor(key, parentKey.id) }
                }
            }
            "thread/status/changed" -> threadKey?.let { key ->
                val type = params.obj("status")?.str("type") ?: return@let
                val active = type == "active"
                if (type == "notLoaded") attached -= key.id
                repo.update(key) { it.copy(
                    running = active, activeTurnId = if (active) it.activeTurnId else null,
                    codexGoal = it.codexGoal.copy(detached = type == "notLoaded"),
                ) }
            }
            "thread/name/updated" -> threadKey?.let { key -> params.str("threadName")?.let { name ->
                repo.update(key) { it.copy(summary = it.summary.copy(title = ConversationTitlePolicy.mergeTitle(displayThreadTitle(name, it.summary.preview), it.summary.title, it.summary.title))) }
            } }
            "thread/settings/updated" -> threadKey?.let { key ->
                val updated = params.obj("threadSettings") ?: return@let
                val sent = submittedModes[key.id] ?: return@let
                // 服务端可能在下一轮选项已修改后回报旧值，只同步仍与发送时一致的工作模式。
                val mode = updated.obj("collaborationMode")?.str("mode")?.takeIf { it.isNotBlank() && it.length <= 64 }
                    ?: return@let
                val syncSelection = sent.matchesSelection(repo.state(key)?.collaborationMode, settings.codexCollaborationMode)
                submittedModes[key.id] = sent.copy(mode = mode, selectedMode = if (syncSelection) mode else sent.selectedMode)
                if (syncSelection) {
                    repo.update(key) { it.copy(collaborationMode = mode) }
                    repo.persistOptions(key)
                }
            }
            "thread/closed" -> threadKey?.let { key ->
                emptyThreadNames.remove(key.id)
                titleJobs.remove(key.id)?.cancel()
                attached -= key.id
                newEmptyThreads -= key.id
                inFlightStreamItemIds.remove(key.id)
                pendingSteerUserIds.remove(key.id)
                updateGoal(key) { it.copy(detached = true) }
                closingForTerminal[key.id]?.complete(Unit)
            }
            "thread/deleted" -> threadKey?.let { key ->
                emptyThreadNames.remove(key.id)
                titleJobs.remove(key.id)?.cancel()
                attached -= key.id
                newEmptyThreads -= key.id
                inFlightStreamItemIds.remove(key.id)
                pendingSteerUserIds.remove(key.id)
                repo.settings.removeConversationOptions(key)
                submittedModes.remove(key.id)
                billedTotalUsage.remove(key.id)
                recentlyEndedTurns.remove(key.id)
                threadProviderIds.remove(key.id)
                forgetRoute(key)
                stepStartedAt.remove(key.id); stepFirstTokenAt.remove(key.id); stepLastTokenAt.remove(key.id)
                repo.remove(key)
            }
            "thread/archived" -> threadKey?.let { key ->
                userInterruptedThreads += key.id
                cancelNetworkRetry(key.id)
                emptyThreadNames.remove(key.id)
                titleJobs.remove(key.id)?.cancel()
                attached -= key.id
                newEmptyThreads -= key.id
                inFlightStreamItemIds.remove(key.id)
                repo.remove(key)
            }
            "thread/unarchived" -> repo.refresh()
            "thread/reverted", "thread/rolledBack" -> threadKey?.let { key ->
                inFlightStreamItemIds.remove(key.id)
                val suppressed = selfRevertTracker.consumeIfSelfReverted(key.id)
                if (!suppressed && repo.state(key)?.reverting != true) {
                    repo.launchOperation("读取回退后的会话失败") { load(key) }
                }
            }
            "turn/started" -> threadKey?.let { key ->
                newEmptyThreads -= key.id
                pendingTurnEnd.remove(key.id)
                inFlightStreamItemIds.remove(key.id)
                val now = System.currentTimeMillis()
                stepStartedAt[key.id] = now
                stepFirstTokenAt.remove(key.id)
                stepLastTokenAt.remove(key.id)
                val startedTurnId = params.obj("turn")?.str("id")
                if (!startedTurnId.isNullOrBlank()) lastTurnIds[key.id] = startedTurnId
                repo.update(key) { it.copy(running = true, activeTurnId = startedTurnId, turnStartedAt = now,
                    turnDiff = null, guardianDenied = null, focusText = null, codexGoal = it.codexGoal.copy(detached = false)) }
            }
            "turn/diff/updated" -> threadKey?.let { key -> repo.update(key) { it.copy(turnDiff = params.str("diff")?.takeIf { d -> d.isNotBlank() }) } }
            "turn/plan/updated" -> threadKey?.let { key ->
                clearTransientNetworkFocusIfPresent(repo, key)
                val steps = parsePlanSteps(params.arr("plan"))
                repo.update(key) { it.copy(plan = steps, planExplanation = if (steps.isEmpty()) null else params.str("explanation") ?: it.planExplanation) }
            }
            "thread/tokenUsage/updated" -> threadKey?.let { key ->
                val usage = params.obj("tokenUsage") ?: return
                // Codex 下发 `last`（最近一次模型请求的真实上下文窗口占用）与 `total`（整条会话累计账单总和）。
                // 上下文环必须使用 `last`，否则多轮工具调用累计很快超过窗口却不会触发自动压缩；计费增量继续使用单调递增的 `total`。
                val last = usage.obj("last")
                val total = usage.obj("total")
                val ctx = last ?: total ?: return
                val billing = total ?: ctx
                val reportedWindow = if (usage.isNull("modelContextWindow") || !usage.has("modelContextWindow")) null
                    else usage.optLong("modelContextWindow").takeIf { it > 0L }
                val window = reportedWindow ?: repo.state(key)?.tokenUsage?.contextWindow ?: inferModelContextWindow(repo.state(key)?.model)
                val ctxIn = ctx.optLong("inputTokens")
                val ctxOut = ctx.optLong("outputTokens")
                val ctxCache = ctx.optLong("cachedInputTokens")
                val ctxCacheWrite = ctx.optLong("cacheWriteInputTokens")
                val ctxReason = ctx.optLong("reasoningOutputTokens")
                val ctxTotal = ctx.optLong("totalTokens").takeIf { it > 0L } ?: (ctxIn + ctxOut)
                val sessionTotal = billing.optLong("totalTokens").takeIf { it > 0L }
                    ?: (billing.optLong("inputTokens") + billing.optLong("outputTokens")).takeIf { it > 0L }
                val snapshot = TokenUsage(
                    totalTokens = ctxTotal,
                    inputTokens = ctxIn,
                    cachedInputTokens = ctxCache,
                    cacheWriteTokens = ctxCacheWrite,
                    outputTokens = ctxOut,
                    reasoningTokens = ctxReason,
                    contextWindow = window,
                    sessionTotalTokens = sessionTotal,
                )
                val billSnapshot = TokenUsage(
                    totalTokens = sessionTotal ?: 0L,
                    inputTokens = billing.optLong("inputTokens"),
                    cachedInputTokens = billing.optLong("cachedInputTokens"),
                    cacheWriteTokens = billing.optLong("cacheWriteInputTokens"),
                    outputTokens = billing.optLong("outputTokens"),
                    reasoningTokens = billing.optLong("reasoningOutputTokens"),
                    contextWindow = window,
                )
                val prevBilled = billedTotalUsage[key.id]
                val curState = repo.state(key)
                val wasRunning = curState?.running == true
                val withinGrace = recentlyEndedTurns[key.id]?.let { System.currentTimeMillis() - it <= 4_000L } == true
                val resolvedProviderId = curState?.providerId
                    ?: threadProviderIds[key.id]
                    ?: curState?.summary?.parent?.let { repo.state(it)?.providerId ?: threadProviderIds[it.id] }
                // 若线程尚未完成加载且全局 Codex 默认服务商指向自定义网关，则绝不误判为官方直连，杜绝与网关重复记账
                val routedViaGateway = resolvedProviderId != null || (curState?.loaded != true && settings.codexProviderId != null)
                repo.update(key) { it.copy(tokenUsage = snapshot) }
                // 活跃运行或回合刚结束 4 秒宽限期内且累计 total 严格递增时按增量入账；冷启动 attach/load 期间只更新基线不重复入账
                if (!routedViaGateway && key.id !in hydratingThreads && (wasRunning || withinGrace)) {
                    val deltaIn: Long
                    val deltaOut: Long
                    val deltaCache: Long
                    val deltaCacheWrite: Long
                    val deltaReason: Long
                    if (prevBilled == null && last != null) {
                        // 应用冷启动后恢复历史线程若未提前收到基线事件，直接采用本步 last 避免把整条历史会话累计值重复入账
                        deltaIn = ctxIn.coerceAtLeast(0L)
                        deltaOut = ctxOut.coerceAtLeast(0L)
                        deltaCache = ctxCache.coerceIn(0L, deltaIn)
                        deltaCacheWrite = ctxCacheWrite.coerceIn(0L, (deltaIn - deltaCache).coerceAtLeast(0L))
                        deltaReason = ctxReason.coerceAtLeast(0L)
                    } else {
                        val base = prevBilled ?: TokenUsage(0, 0, 0, 0, 0)
                        deltaIn = (billSnapshot.inputTokens - base.inputTokens).coerceAtLeast(0L)
                        deltaOut = (billSnapshot.outputTokens - base.outputTokens).coerceAtLeast(0L)
                        deltaCache = (billSnapshot.cachedInputTokens - base.cachedInputTokens).coerceIn(0L, deltaIn)
                        deltaCacheWrite = (billSnapshot.cacheWriteTokens - base.cacheWriteTokens).coerceIn(0L, (deltaIn - deltaCache).coerceAtLeast(0L))
                        deltaReason = (billSnapshot.reasoningTokens - base.reasoningTokens).coerceAtLeast(0L)
                    }
                    billedTotalUsage[key.id] = billSnapshot
                    if (deltaIn > 0L || deltaOut > 0L) {
                        val now = System.currentTimeMillis()
                        val stepStart = stepStartedAt[key.id] ?: curState?.turnStartedAt ?: now
                        val stepDurMs = (now - stepStart).coerceAtLeast(1L)
                        val firstAt = stepFirstTokenAt.remove(key.id)
                        val lastAt = stepLastTokenAt.remove(key.id)
                        val ttftMs = if (firstAt != null && firstAt >= stepStart) (firstAt - stepStart).coerceAtMost(stepDurMs) else 0L
                        val genMs = if (firstAt != null && lastAt != null && lastAt > firstAt) (lastAt - firstAt).coerceAtMost(stepDurMs) else 0L
                        stepStartedAt[key.id] = now
                        repo.hub.recordDirectUsage(
                            agent = kind.id,
                            model = curState?.model ?: settings.codexModel ?: "codex",
                            inputTokens = deltaIn,
                            outputTokens = deltaOut,
                            cacheReadTokens = deltaCache,
                            cacheWriteTokens = deltaCacheWrite,
                            reasoningTokens = deltaReason,
                            durationMs = stepDurMs,
                            ttftMs = ttftMs,
                            genMs = genMs,
                            streamed = firstAt != null,
                            exact = true,
                            contextUsed = snapshot.totalTokens,
                            contextWindow = snapshot.contextWindow,
                            providerName = "OpenAI 官方",
                            sessionId = key.id,
                            dedupeKey = if (billSnapshot.totalTokens > 0L) "codex:${key.id}:tot:${billSnapshot.totalTokens}" else null,
                        )
                    }
                } else {
                    billedTotalUsage[key.id] = billSnapshot
                }
            }
            "thread/compacted" -> threadKey?.let { key ->
                repo.upsertItem(key, TimelineItem.Notice("compacted-" + newId(), "上下文已完成压缩"))
                repo.update(key) { if (it.activeTurnId == null) it.copy(running = false, turnStartedAt = null) else it }
            }
            "item/fileChange/patchUpdated" -> threadKey?.let { key ->
                val id = params.optString("itemId")
                val changes = params.arr("changes").objects().map { FileDiff(it.optString("path"), it.obj("kind")?.optString("type") ?: "update", it.optString("diff")) }
                repo.mutateItem(key, id, { TimelineItem.FileEdit(id, changes, ItemStatus.RUNNING) }) {
                    if (it is TimelineItem.FileEdit) it.copy(changes = changes) else it
                }
            }
            "turn/completed" -> threadKey?.let { key ->
                val turn = params.obj("turn") ?: JSONObject()
                val turnId = turn.str("id") ?: params.str("turnId")
                val activeId = repo.state(key)?.activeTurnId
                if (!activeId.isNullOrBlank() && !turnId.isNullOrBlank() && activeId != turnId) return@let
                pendingSteerUserIds.remove(key.id)
                finishTextItems(key)
                recentlyEndedTurns[key.id] = System.currentTimeMillis()
                if (!turnId.isNullOrBlank()) lastTurnIds[key.id] = turnId
                val error = turn.obj("error")
                val errorMsg = error?.optString("message").orEmpty()
                val curState = repo.state(key)
                val resolvedProviderId = curState?.providerId ?: threadProviderIds[key.id]
                val currentRetryCount = networkRetryCounts[key.id] ?: 0
                val shouldAutoRetry = error != null && (event.data as? com.galiais.agent.DeliveredEvent)?.replayed != true &&
                    curState?.paused != true && !userInterruptedThreads.contains(key.id) &&
                    isRetryableAgentNetworkError(errorMsg) &&
                    currentRetryCount < MAX_AGENT_NETWORK_RETRIES
                if (shouldAutoRetry) {
                    val transientErrorId = "error-${turn.optString("id")}"
                    repo.update(key) { st ->
                        val cleaned = stripCurrentTurnSoftErrorAgentMessages(st.items.filterNot { it.id == transientErrorId }, errorMsg)
                        st.copy(items = cleaned)
                    }
                    scheduleNetworkRetry(key, errorMsg, currentRetryCount)
                    return
                }
                networkRetryCounts.remove(key.id)
                if (error == null) parkedNetworkRetries.remove(key.id)
                userInterruptedThreads.remove(key.id)
                inFlightStreamItemIds.remove(key.id)
                if (error != null) {
                    val formattedBase = formatCodexTurnError(error, errorMsg)
                    val noticeText = if (currentRetryCount > 0) {
                        "${formatAgentNetworkReason(errorMsg)}，已自动重试 $currentRetryCount 次仍失败：$formattedBase"
                    } else formattedBase
                    repo.update(key) { st ->
                        val cleaned = stripCurrentTurnSoftErrorAgentMessages(st.items, formattedBase)
                        if (cleaned === st.items) st else st.copy(items = cleaned)
                    }
                    repo.upsertItem(key, TimelineItem.Notice("error-${turn.optString("id")}", noticeText, error = true))
                    if (resolvedProviderId == null) {
                        val elapsed = curState?.turnStartedAt?.let { (System.currentTimeMillis() - it).coerceAtLeast(1L) } ?: 1L
                        repo.hub.recordDirectUsage(
                            agent = kind.id,
                            model = curState?.model ?: settings.codexModel ?: "codex",
                            inputTokens = 0L,
                            outputTokens = 0L,
                            durationMs = elapsed,
                            status = 500,
                            error = errorMsg.take(240),
                            providerName = "OpenAI 官方",
                            sessionId = key.id,
                        )
                    }
                } else if (turn.optString("status") == "interrupted") {
                    repo.update(key) { st ->
                        val cleaned = stripCurrentTurnInterruptAgentMessages(st.items)
                        if (cleaned === st.items) st else st.copy(items = cleaned)
                    }
                    if (!hasCurrentTurnNotice(repo.state(key)?.items.orEmpty(), "已中断", error = false)) {
                        repo.upsertItem(key, TimelineItem.Notice("interrupted-${turn.optString("id")}", "已中断"))
                    }
                    if (resolvedProviderId == null) {
                        val elapsed = curState?.turnStartedAt?.let { (System.currentTimeMillis() - it).coerceAtLeast(1L) } ?: 1L
                        repo.hub.recordDirectUsage(
                            agent = kind.id,
                            model = curState?.model ?: settings.codexModel ?: "codex",
                            inputTokens = 0L,
                            outputTokens = 0L,
                            durationMs = elapsed,
                            status = 499,
                            error = "用户中断",
                            providerName = "OpenAI 官方",
                            sessionId = key.id,
                        )
                    }
                }
                repo.update(key) { state ->
                    val durMs = (if (turn.has("durationMs") && !turn.isNull("durationMs")) turn.optLong("durationMs", -1L).takeIf { it >= 0L } else null)
                        ?: state.turnStartedAt?.let { (System.currentTimeMillis() - it).coerceAtLeast(0L) }
                    val lastUser = state.items.lastOrNull { it is TimelineItem.UserMessage } as? TimelineItem.UserMessage
                    val nextDurations = if (durMs != null) buildMap {
                        putAll(state.turnDurations)
                        if (turnId != null) put(turnId, durMs)
                        if (lastUser != null) put(lastUser.id, durMs)
                    } else state.turnDurations
                    val lastUserIdx = state.items.indexOfLast { it is TimelineItem.UserMessage }
                    val turnEndedWithError = error != null || turn.optString("status") in setOf("interrupted", "failed")
                    val settledItems = state.items.mapIndexedNotNull { idx, it ->
                        when {
                            it is TimelineItem.AgentMessage -> it.copy(streaming = false)
                            it is TimelineItem.Reasoning -> {
                                if (idx > lastUserIdx && it.summaryText.isBlank() && it.text.isBlank()) null else it.copy(streaming = false)
                            }
                            it is TimelineItem.Plan -> it.copy(
                                streaming = false,
                                title = extractPlanTitle(it.text, it.filePath),
                                status = if (it.requestFeedback) ItemStatus.RUNNING else ItemStatus.COMPLETED,
                            )
                            it is TimelineItem.ToolCall && it.status == ItemStatus.RUNNING -> it.copy(
                                status = if (turnEndedWithError) ItemStatus.FAILED else ItemStatus.COMPLETED,
                            )
                            it is TimelineItem.UserMessage && lastUser != null && it.id == lastUser.id && durMs != null -> it.copy(durationMs = durMs)
                            else -> it
                        }
                    }
                    // 尾部 delta 可能晚于 turn/completed 到达：在途流式项未清前不置 running=false，
                    // 否则正文继续更新而顶栏已显示「已结束」。最后一项 finish 清空 inFlight 后再收敛。
                    val inFlight = inFlightStreamItemIds[key.id].isNullOrEmpty()
                    if (!inFlight) pendingTurnEnd.add(key.id)
                    state.copy(
                        running = state.running && !inFlight,
                        activeTurnId = if (inFlight) null else state.activeTurnId,
                        turnStartedAt = if (inFlight) null else state.turnStartedAt,
                        focusText = if (inFlight) null else state.focusText,
                        turnDurations = nextDurations,
                        items = normalizeSoftErrorTimelineItems(deduplicateTurnReasoningAndReplies(settledItems)),
                    )
                }
                turnWaiters.remove(key.id)?.let { waiter ->
                    if (error != null || turn.optString("status") != "completed") waiter.completeExceptionally(IllegalStateException(error?.optString("message") ?: "Codex 任务未完成"))
                    else waiter.complete(latestTaskReply(repo.state(key)?.items.orEmpty()))
                }
            }
            "item/autoApprovalReview/started" -> threadKey?.let { key ->
                val focus = formatCodexAutoApprovalStartedFocus(params)
                repo.update(key) { it.copy(focusText = focus) }
            }
            "item/autoApprovalReview/completed" -> threadKey?.let { key ->
                val review = params.obj("review") ?: return
                val st = review.optString("status")
                if (st in setOf("denied", "timedOut", "aborted")) {
                    val reviewId = params.str("reviewId") ?: review.str("id") ?: newId()
                    val riskLevel = review.str("riskLevel")
                    val risk = riskLevel?.let { " · 风险 $it" } ?: ""
                    val rationaleRaw = review.str("rationale")?.take(160)
                    val rationale = rationaleRaw?.let { "：$it" } ?: ""
                    repo.upsertItem(key, TimelineItem.Notice("guardian-$reviewId", "Guardian 自动审校拦截$risk$rationale", error = true))
                    if (st == "denied") {
                        val actionSummary = summarizeCodexGuardianAction(params.obj("action"), review)
                        val eventJson = buildCodexGuardianAssessmentEvent(params).toString()
                        repo.update(key) { cur ->
                            cur.copy(guardianDenied = GuardianDeniedAction(reviewId, actionSummary, riskLevel, rationaleRaw, eventJson))
                        }
                    }
                }
            }
            "thread/queue/changed" -> threadKey?.let { key ->
                if (repo.state(key) != null) {
                    repo.launchOperation("刷新消息队列失败") { listQueue(key) }
                }
            }
            "thread/goal/updated" -> threadKey?.let { key ->
                val goal = parseCodexGoal(params, key.id) ?: return@let
                updateGoal(key) { it.updated(goal) }
            }
            "thread/goal/cleared" -> threadKey?.let { key -> updateGoal(key) { it.updated(null) } }
            "thread/prediction/updated" -> threadKey?.let { key ->
                val pred = parseCodexPredictionText(params)
                repo.update(key) { it.copy(nextPromptPrediction = pred?.takeIf { s -> s.isNotBlank() }) }
            }
            "guardianWarning" -> threadKey?.let { key ->
                val msg = params.str("message") ?: params.str("reason") ?: return
                repo.upsertItem(key, TimelineItem.Notice("guardian-warn-" + newId(), "Guardian 警告 · $msg", error = true))
            }
            "autoApprovalReview/strictReviewRequired" -> threadKey?.let { key ->
                repo.update(key) { it.copy(focusText = "严格安全审校中…") }
            }
            "item/commandExecution/terminalInteraction" -> threadKey?.let { key ->
                val itemId = params.str("itemId") ?: return
                val stdin = params.str("stdin")?.takeIf { it.isNotEmpty() } ?: return
                repo.mutateItem(key, itemId, { TimelineItem.CommandRun(itemId, "", null, "[stdin] $stdin", null, ItemStatus.RUNNING) }) { item ->
                    if (item is TimelineItem.CommandRun) {
                        val sep = if (item.output.isEmpty() || item.output.endsWith("\n")) "" else "\n"
                        item.copy(output = (item.output + "$sep[stdin] $stdin").takeLast(120_000))
                    } else item
                }
            }
            "model/safetyBuffering/updated" -> threadKey?.let { key ->
                val show = params.optBoolean("showBufferingUi", false)
                val faster = params.str("fasterModel")?.takeIf { it.isNotBlank() }
                val banner = if (show) {
                    "安全缓冲降速中" + (faster?.let { "，可切换 $it 加速" } ?: "")
                } else null
                repo.update(key) { it.copy(safetyBufferingMessage = banner) }
            }
            "skills/changed" -> {
                accountVersionFlow.value += 1
            }
            "mcpServer/startupStatus/updated" -> {
                val srv = params.str("name") ?: "MCP"
                val st = params.str("status")?.lowercase().orEmpty()
                val err = params.str("error") ?: params.str("failureReason")
                if (srv != "codex_apps" && st in setOf("failed", "error") && !err.isNullOrBlank()) {
                    threadKey?.let { key ->
                        repo.upsertItem(key, TimelineItem.Notice("mcp-startup-$srv", "MCP「$srv」启动失败：${err.take(160)}", error = true))
                    } ?: repo.notify("MCP「$srv」启动失败：${err.take(120)}")
                }
            }
            "hook/completed" -> threadKey?.let { key ->
                parseCodexHookCompleted(params)?.let { (runId, text, isErr) ->
                    val noticeId = if (!runId.isNullOrBlank()) "hook-$runId" else "codex-hook-${newId()}"
                    repo.upsertItem(key, TimelineItem.Notice(noticeId, text, error = isErr))
                }
            }
            "item/mcpToolCall/progress", "mcpToolCall/progress" -> threadKey?.let { key ->
                val msg = params.str("message") ?: params.str("status") ?: return
                repo.update(key) { it.copy(focusText = "MCP：${msg.take(90)}") }
            }
            "modelProvider/authRecoveryStarted", "modelProvider/authRecoveryCompleted",
            "account/authRecovery/started", "account/authRecovery/completed", "account/authRecovery/failed" -> {
                formatCodexAuthRecoveryNotice(event.method, params)?.let { (text, isErr) ->
                    if (threadKey != null) {
                        repo.upsertItem(threadKey, TimelineItem.Notice("codex-auth-rec", text, error = isErr))
                    } else {
                        repo.notify(text)
                    }
                    if (event.method == "modelProvider/authRecoveryCompleted" || event.method == "account/authRecovery/completed") {
                        accountVersionFlow.value += 1
                    }
                }
            }
            "account/rateLimits/updated" -> {
                accountVersionFlow.value += 1
            }
            "configWarning", "deprecationNotice" -> {
                val msg = params.str("message") ?: params.str("summary") ?: return
                val details = params.str("details")?.takeIf { it.isNotBlank() }
                val full = if (details != null) "$msg · ${details.take(100)}" else msg
                repo.notify("Codex · $full")
            }
            "item/started", "item/completed" -> threadKey?.let { key ->
                clearTransientNetworkFocusIfPresent(repo, key)
                val item = params.obj("item") ?: return
                if (event.method == "item/started") finishTextItems(key, item.getString("id"),
                    item.optLong("startedAtMs", 0L).takeIf { it > 0L } ?: System.currentTimeMillis())
                val mapped = mapItem(key, item, live = event.method == "item/started") ?: return
                // 完成事件可能不含流式期间累积的命令输出；UserMessage 则需保留所属 turnId 以支持 thread/revert。
                val previous = repo.findItem(key, mapped.id)
                val merged = when {
                    mapped is TimelineItem.AgentMessage -> mapped.copy(
                        // 终态快照 text 为空时保留流式累积正文，避免正文被清空。
                        text = if ((!item.has("text") || mapped.text.isEmpty()) && previous is TimelineItem.AgentMessage && previous.text.isNotEmpty()) previous.text else mapped.text,
                        streaming = mapped.streaming && (previous as? TimelineItem.AgentMessage)?.streaming != false,
                        questions = if (!item.has("questions") && previous is TimelineItem.AgentMessage) previous.questions else mapped.questions,
                        delivery = mapped.delivery ?: (previous as? TimelineItem.AgentMessage)?.delivery,
                        questionAnswers = mapped.questionAnswers ?: (previous as? TimelineItem.AgentMessage)?.questionAnswers,
                        pendingQuestionReply = (previous as? TimelineItem.AgentMessage)?.pendingQuestionReply,
                    )
                    mapped is TimelineItem.Reasoning -> {
                        val prior = previous as? TimelineItem.Reasoning
                        val resolvedParts = mapped.summaryParts?.takeIf { parts -> parts.values.any { it.isNotBlank() } }
                            ?: prior?.summaryParts?.takeIf { parts -> parts.values.any { it.isNotBlank() } }
                        val resolvedText = mapped.text.ifBlank { prior?.text.orEmpty() }
                        mapped.copy(
                            text = resolvedText,
                            summaryParts = resolvedParts,
                            startedAtMs = mapped.startedAtMs ?: prior?.startedAtMs
                                ?: System.currentTimeMillis().takeIf { event.method == "item/started" },
                            completedAtMs = mapped.completedAtMs ?: prior?.completedAtMs
                                ?: System.currentTimeMillis().takeIf { event.method == "item/completed" },
                            streaming = event.method == "item/started" && prior?.completedAtMs == null,
                        )
                    }
                    mapped is TimelineItem.Plan -> {
                        val prior = previous as? TimelineItem.Plan
                        val text = if (mapped.text.length < (prior?.text?.length ?: 0)) prior!!.text else mapped.text
                        val isLive = event.method == "item/started"
                        val inPlanCollab = (submittedModes[key.id]?.mode
                            ?: effectiveCodexCollaborationMode(repo.state(key)?.collaborationMode, settings.codexCollaborationMode)) == "plan"
                        mapped.copy(
                            text = text,
                            title = extractPlanTitle(text, mapped.filePath ?: prior?.filePath),
                            streaming = isLive,
                            status = if (isLive || inPlanCollab) ItemStatus.RUNNING else ItemStatus.COMPLETED,
                            requestFeedback = !isLive && inPlanCollab,
                            artifactType = "implementation_plan",
                        )
                    }
                    mapped is TimelineItem.ToolCall -> mapped.preserveToolDetails(previous)
                    mapped is TimelineItem.CommandRun && previous is TimelineItem.CommandRun && mapped.output.length < previous.output.length ->
                        mapped.copy(output = previous.output)
                    mapped is TimelineItem.UserMessage -> {
                        val tid = params.str("turnId") ?: (previous as? TimelineItem.UserMessage)?.turnId ?: repo.state(key)?.activeTurnId
                        if (tid != null) mapped.copy(turnId = tid) else mapped
                    }
                    else -> mapped
                }
                if (event.method == "item/started") {
                    if (merged is TimelineItem.Reasoning || merged is TimelineItem.AgentMessage || merged is TimelineItem.Plan) {
                        inFlightStreamItemIds.getOrPut(key.id) { mutableSetOf() }.add(merged.id)
                    }
                } else {
                    inFlightStreamItemIds[key.id]?.remove(merged.id)
                }
                if (merged is TimelineItem.UserMessage) {
                    val pending = pendingSteerUserIds[key.id]
                    val matchedPendingId = if (!pending.isNullOrEmpty()) {
                        when {
                            merged.id in pending -> merged.id
                            else -> repo.state(key)?.items
                                ?.filterIsInstance<TimelineItem.UserMessage>()
                                ?.firstOrNull { candidate ->
                                    candidate.id in pending &&
                                        candidate.text.trim() == merged.text.trim() &&
                                        candidate.imageCount == merged.imageCount
                                }?.id
                        }
                    } else null
                    if (matchedPendingId != null && pending != null) {
                        pending.remove(matchedPendingId)
                        val remaining = pending.toSet()
                        if (pending.isEmpty()) pendingSteerUserIds.remove(key.id)
                        repo.relocatePendingUserMessageToTail(
                            key = key,
                            matchIds = setOf(matchedPendingId, merged.id),
                            confirmed = merged,
                            otherPendingIds = remaining,
                        )
                    } else {
                        repo.upsertItem(key, merged)
                    }
                } else {
                    repo.upsertItem(key, merged)
                }
                if (event.method == "item/completed" && (merged is TimelineItem.Reasoning || merged is TimelineItem.AgentMessage)) {
                    repo.update(key) { st ->
                        val deduped = deduplicateTurnReasoningAndReplies(st.items)
                        if (deduped === st.items) st else st.copy(items = deduped)
                    }
                }
                // 工具执行/文件修改结束后重置下一步 LLM 计时起点，排除本地命令执行耗时对 LLM 延迟与吞吐的干扰
                if (event.method == "item/completed" && item.optString("type") in setOf("commandExecution", "fileChange", "mcpToolCall", "dynamicToolCall", "webSearch")) {
                    stepStartedAt[key.id] = System.currentTimeMillis()
                    stepFirstTokenAt.remove(key.id)
                    stepLastTokenAt.remove(key.id)
                }
            }
            "item/agentMessage/delta" -> threadKey?.let { key ->
                val chunk = params.optString("delta")
                if (chunk.isNotEmpty()) {
                    clearTransientNetworkFocusIfPresent(repo, key)
                    val now = System.currentTimeMillis()
                    stepFirstTokenAt.putIfAbsent(key.id, now)
                    stepLastTokenAt[key.id] = now
                }
                val id = params.optString("itemId")
                if (id.isNotBlank()) inFlightStreamItemIds.getOrPut(key.id) { mutableSetOf() }.add(id)
                appendText(key, id, chunk, "agent") { TimelineItem.AgentMessage(id, "", true) }
            }
            "item/reasoning/summaryTextDelta", "item/reasoning/summaryPartAdded" -> threadKey?.let { key ->
                clearTransientNetworkFocusIfPresent(repo, key)
                if (event.method == "item/reasoning/summaryTextDelta" && params.optString("delta").isNotEmpty()) {
                    val now = System.currentTimeMillis()
                    stepFirstTokenAt.putIfAbsent(key.id, now)
                    stepLastTokenAt[key.id] = now
                }
                val id = params.optString("itemId")
                if (id.isNotBlank()) inFlightStreamItemIds.getOrPut(key.id) { mutableSetOf() }.add(id)
                appendReasoningSummary(key, params)
            }
            "item/reasoning/textDelta", "item/reasoning/delta" -> threadKey?.let { key ->
                val chunk = params.optString("delta").ifEmpty { params.optString("text") }
                if (chunk.isNotEmpty()) {
                    clearTransientNetworkFocusIfPresent(repo, key)
                    val now = System.currentTimeMillis()
                    stepFirstTokenAt.putIfAbsent(key.id, now)
                    stepLastTokenAt[key.id] = now
                    val id = params.optString("itemId")
                    if (id.isNotBlank()) inFlightStreamItemIds.getOrPut(key.id) { mutableSetOf() }.add(id)
                    appendText(key, id, chunk, "reasoning") { TimelineItem.Reasoning(id, "", true, startedAtMs = now) }
                }
            }
            "item/plan/delta" -> threadKey?.let { key ->
                clearTransientNetworkFocusIfPresent(repo, key)
                val id = params.optString("itemId")
                if (id.isNotBlank()) inFlightStreamItemIds.getOrPut(key.id) { mutableSetOf() }.add(id)
                appendText(key, id, params.optString("delta"), "plan") {
                    TimelineItem.Plan(id, "", streaming = true, status = ItemStatus.RUNNING)
                }
            }
            "item/commandExecution/outputDelta" -> threadKey?.let { key ->
                clearTransientNetworkFocusIfPresent(repo, key)
                val id = params.optString("itemId")
                appendText(key, id, params.optString("delta"), "command_output") { TimelineItem.CommandRun(id, "", null, "", null, ItemStatus.RUNNING) }
            }
            "error" -> {
                val errObj = params.obj("error")
                val rawMessage = errObj?.optString("message") ?: "Codex 出错"
                val message = if (errObj != null) formatCodexTurnError(errObj, rawMessage) else rawMessage
                if (params.optBoolean("willRetry")) {
                    threadKey?.let { key ->
                        repo.findItem(key, "")
                        val uncommittedIds = inFlightStreamItemIds.remove(key.id)?.toSet().orEmpty()
                        stepStartedAt[key.id] = System.currentTimeMillis()
                        stepFirstTokenAt.remove(key.id)
                        stepLastTokenAt.remove(key.id)
                        val focus = formatCodexStreamRetryFocus(rawMessage)
                        repo.update(key) { st ->
                            st.copy(
                                focusText = focus,
                                items = discardUncommittedTurnStepItems(
                                    st.items,
                                    discardThought = true,
                                    discardMessage = true,
                                    uncommittedItemIds = uncommittedIds,
                                ),
                            )
                        }
                    }
                } else {
                    // 与 turn/completed 的错误使用同一条目 id，避免重复显示，同时剥离当前轮次重复的错误助手文本气泡。
                    threadKey?.let { key ->
                        repo.update(key) { st ->
                            val cleaned = stripCurrentTurnSoftErrorAgentMessages(st.items, message)
                            if (cleaned === st.items) st else st.copy(items = cleaned)
                        }
                        val resolvedTurnId = params.str("turnId") ?: repo.state(key)?.activeTurnId ?: newId()
                        val errObj = params.obj("error")
                        val notice = if (isCodexAuthenticationFailure(
                                errObj?.opt("codexErrorInfo")?.toString()?.takeIf { it.isNotBlank() && it != "null" },
                                errObj, message,
                            )
                        ) "Codex 登录凭据已失效，请重新登录：$message" else message
                        if (!hasCurrentTurnNotice(repo.state(key)?.items.orEmpty(), notice, error = true)) {
                            repo.upsertItem(key, TimelineItem.Notice("error-$resolvedTurnId", notice, error = true))
                        }
                    } ?: repo.notify(message)
                }
            }
            "serverRequest/resolved" -> params.opt("requestId")?.let { repo.removeRequest(kind, it) }
            "warning" -> {
                val message = params.str("message") ?: params.str("summary") ?: return
                threadKey?.let { repo.upsertItem(it, TimelineItem.Notice("warning-" + newId(), message)) } ?: repo.notify("Codex：$message")
            }
            "model/rerouted" -> threadKey?.let { key ->
                val toModel = params.str("toModel") ?: params.str("model") ?: return
                val fromModel = params.str("fromModel")
                val reason = params.str("reason")?.takeIf { it.isNotBlank() }
                val desc = buildString {
                    if (!fromModel.isNullOrBlank() && fromModel != toModel) append("模型已从 $fromModel 切换至 $toModel")
                    else append("模型已切换至 $toModel")
                    if (reason != null) append(" · $reason")
                }
                repo.update(key) { it.copy(model = toModel) }
                repo.upsertItem(key, TimelineItem.Notice("rerouted-" + newId(), desc))
            }
            "hook/started" -> threadKey?.let { key ->
                val (hookId, label) = parseCodexHookStarted(params)
                repo.upsertItem(key, TimelineItem.Notice("hook-${hookId ?: newId()}", "执行钩子：$label"))
            }
            "account/updated" -> {
                accountVersionFlow.value++
                repo.launchOperation("同步账号池失败") { repo.hub.reconcileAccountPool("codex") }
            }
            "account/login/completed" -> {
                val ok = params.optBoolean("success", params.isNull("error") || !params.has("error"))
                val err = params.cleanStr("error") ?: params.obj("error")?.cleanStr("message")
                if (ok && err.isNullOrBlank()) {
                    loginFlowMutable.value = null
                    repo.notify("Codex 账号登录成功")
                    repo.launchOperation("保存 Codex 凭据到账号池失败") { repo.hub.reconcileAccountPool("codex") }
                } else {
                    loginFlowMutable.value = loginFlowMutable.value?.copy(running = false, error = err ?: "登录未完成")
                    repo.notify("Codex 登录失败：${err ?: "请重试"}")
                }
                accountVersionFlow.value++
            }
            "mcpServer/oauthLogin/completed" -> {
                val srv = params.str("name") ?: "MCP"
                val err = params.str("error")
                repo.notify(if (err.isNullOrBlank()) "MCP $srv OAuth 授权成功" else "MCP $srv OAuth 失败：$err")
            }
        }
    }

    private fun onRequest(event: EngineEvent) {
        val id = event.data.get("id")
        val params = event.params
        val conversation = (params.str("threadId") ?: params.str("conversationId"))?.let(::key)
        val request: PendingRequest? = when (event.method) {
            "item/commandExecution/requestApproval" -> {
                val item = conversation?.let { repo.findItem(it, params.optString("itemId")) } as? TimelineItem.CommandRun
                val actions = summarizeCommandActions(params.optJSONArray("commandActions")) ?: item?.actionSummary
                val execPolicy = params.optJSONArray("proposedExecpolicyAmendment")?.strings().orEmpty()
                val netCtx = params.obj("networkApprovalContext")
                val netAmend = params.optJSONArray("proposedNetworkPolicyAmendments")?.objects().orEmpty()
                val allowAmend = netAmend.firstOrNull { it.str("action") != "deny" }
                val denyAmend = netAmend.firstOrNull { it.str("action") == "deny" }
                val netHost = netCtx?.str("host") ?: allowAmend?.str("host") ?: netAmend.firstOrNull()?.str("host")
                val netProto = netCtx?.str("protocol")
                val approvalKind = params.str("kind")
                val availableDecs = params.optJSONArray("availableDecisions")
                val allowSessionGrant = when {
                    approvalKind == "humanCommand" -> false
                    availableDecs == null -> true
                    else -> (0 until availableDecs.length()).any { i ->
                        val v = availableDecs.opt(i)
                        v == "acceptForSession" || (v is JSONObject && v.optString("type") == "acceptForSession")
                    }
                }
                PendingRequest.CommandApproval(
                    engine = kind,
                    requestId = id,
                    conversation = conversation,
                    command = params.str("command") ?: item?.command ?: "未提供命令",
                    cwd = params.str("cwd") ?: item?.cwd,
                    reason = params.str("reason"),
                    actionSummary = actions,
                    proposedExecPolicy = execPolicy,
                    networkHost = netHost,
                    networkProtocol = netProto,
                    allowNetworkAmendment = allowAmend != null && !netHost.isNullOrBlank(),
                    allowSessionGrant = allowSessionGrant,
                    approvalKind = approvalKind,
                    networkDenyHost = denyAmend?.str("host"),
                )
            }
            "item/fileChange/requestApproval" -> {
                val item = conversation?.let { repo.findItem(it, params.optString("itemId")) } as? TimelineItem.FileEdit
                PendingRequest.FileApproval(
                    engine = kind,
                    requestId = id,
                    conversation = conversation,
                    reason = params.str("reason"),
                    changes = item?.changes ?: emptyList(),
                    grantRoot = params.str("grantRoot"),
                )
            }
            "item/permissions/requestApproval" -> PendingRequest.PermissionGrant(
                engine = kind,
                requestId = id,
                conversation = conversation,
                reason = params.str("reason"),
                permissions = params.obj("permissions") ?: JSONObject(),
                supportsStrictAutoReview = true,
            )
            "item/tool/requestUserInput" -> PendingRequest.UserInput(
                engine = kind,
                requestId = id,
                conversation = conversation,
                questions = params.arr("questions").objects().mapIndexed { idx, q ->
                    val opts = q.optJSONArray("options")?.objects().orEmpty()
                    Question(
                        id = q.optString("id").ifBlank { "q_$idx" },
                        header = q.optString("header"),
                        text = q.optString("question"),
                        options = opts.map { it.optString("label") },
                        allowOther = q.optBoolean("isOther", true),
                        secret = q.optBoolean("isSecret"),
                        optionDescriptions = opts.map { it.optString("description") },
                        multiSelect = q.optBoolean("multiSelect", q.optBoolean("isMultiSelect", false)),
                        optionPreviews = opts.map { it.optString("markdown").ifBlank { it.optString("preview") } },
                    )
                },
                protocol = "codex",
            )
            "mcpServer/elicitation/request" -> {
                // Codex MCP 工具调用审批：_meta.codex_approval_kind=mcp_tool_call 且无表单字段时走审批卡。
                val meta = params.optJSONObject("_meta")
                val schema = params.optJSONObject("requestedSchema")
                val props = schema?.optJSONObject("properties")
                val formMode = params.str("mode") == null || params.str("mode") == "form"
                val isMcpApproval = meta?.str("codex_approval_kind") == "mcp_tool_call" && formMode &&
                    (schema == null || (schema.str("type") == "object" && (props == null || props.length() == 0)))
                if (isMcpApproval) {
                    val persist = meta?.opt("persist")
                    val sessionPersist = when (persist) {
                        is String -> persist == "session"
                        is JSONArray -> (0 until persist.length()).any { persist.optString(it) == "session" }
                        else -> false
                    }
                    val title = params.str("title") ?: "MCP 工具调用审批"
                    val message = params.str("message") ?: params.str("description") ?: title
                    val actions = buildList {
                        add(PermissionOption("accept", "允许本次", "allow"))
                        if (sessionPersist) add(PermissionOption("acceptForSession", "本会话始终允许", "allow_session"))
                        add(PermissionOption("cancel", "拒绝", "deny"))
                    }
                    PendingRequest.ToolApproval(
                        engine = kind,
                        requestId = id,
                        conversation = conversation,
                        toolName = params.str("serverName")?.let { "$it·$title" } ?: title,
                        input = JSONObject(),
                        reason = message,
                        changes = emptyList(),
                        permissionOptions = actions,
                        mcpServerName = params.str("serverName"),
                    )
                } else {
                    PendingRequest.Elicitation(
                        engine = kind,
                        requestId = id,
                        conversation = conversation,
                        message = listOfNotNull(params.str("title"), params.str("message") ?: params.str("description")).joinToString("\n"),
                        raw = params,
                        schemaFields = parseElicitationSchema(params),
                        url = params.str("url"),
                        serverName = params.str("serverName"),
                        mode = params.str("mode") ?: if (params.str("url") != null) "url" else "form",
                    )
                }
            }
            "item/tool/call" -> {
                val arguments = params.obj("arguments")
                val toolName = params.optString("tool")
                if (toolName == DELEGATE_TO_CLAUDE && arguments?.str("task") != null) {
                    repo.delegation.requested(
                        from = kind,
                        requestId = id,
                        parent = conversation,
                        target = EngineKind.CLAUDE,
                        task = arguments.getString("task"),
                        cwd = null,
                        description = arguments.str("description"),
                        model = arguments.str("model"),
                        effort = arguments.str("effort"),
                        serviceTier = arguments.str("service_tier") ?: arguments.str("serviceTier"),
                        resumeSessionId = arguments.str("resume_session_id"),
                        readOnly = arguments.optBoolean("read_only", arguments.optBoolean("readOnly", false)),
                    )
                } else if (toolName == DELEGATE_TO_AGENT && arguments?.str("task") != null) {
                    val rawTarget = arguments.str("agent_id")?.trim()?.lowercase()
                        ?.takeIf { it.isNotEmpty() && it != "inherit" && it != "self" }
                    repo.delegation.requested(
                        from = kind,
                        requestId = id,
                        parent = conversation,
                        target = rawTarget?.let(EngineKind::of),
                        task = arguments.getString("task"),
                        cwd = null,
                        description = arguments.str("description"),
                        model = arguments.str("model"),
                        effort = arguments.str("effort"),
                        serviceTier = arguments.str("service_tier") ?: arguments.str("serviceTier"),
                        resumeSessionId = arguments.str("resume_session_id"),
                        readOnly = arguments.optBoolean("read_only", arguments.optBoolean("readOnly", false)),
                    )
                } else if (isHostControlTool(toolName)) {
                    repo.scope.launch {
                        try {
                            val request = hostControlRequest(arguments, kind.id)
                            val res = runtime.hubRequest(
                                "hostControl/call",
                                request,
                                timeoutMs = 920_000,
                            )
                            val payload = res.opt("data") ?: res
                            val text = when (payload) {
                                is JSONObject -> payload.toString(2)
                                is JSONArray -> payload.toString(2)
                                else -> payload.toString()
                            }
                            respondToolCall(id, text, hostControlSucceeded(request.getString("action"), res))
                        } catch (error: Exception) {
                            respondToolCall(id, JSONObject().put("ok", false).put("error", error.message ?: "宿主控制调用失败").toString(2), false)
                        }
                    }
                } else respondToolCall(id, "$APP_NAME 未提供工具「$toolName」。宿主操作请用 $GALIAIS_CTL_TOOL，运行 galiais actions 查看动作。", false)
                null
            }
            "execCommandApproval" -> {
                legacyRequests += id.toString()
                PendingRequest.CommandApproval(kind, id, conversation, params.arr("command").strings().joinToString(" "), params.str("cwd"), params.str("reason"))
            }
            "applyPatchApproval" -> {
                legacyRequests += id.toString()
                val files = params.obj("fileChanges") ?: JSONObject()
                PendingRequest.FileApproval(kind, id, conversation, params.str("reason"), files.keys().asSequence().map { path ->
                    val change = files.getJSONObject(path)
                    val type = change.optString("type")
                    FileDiff(path, type, change.str("unified_diff") ?: unifiedDiff(path, if (type == "delete") change.optString("content") else "", if (type == "add") change.optString("content") else ""))
                }.toList(), grantRoot = params.str("grantRoot"))
            }
            else -> { runtime.reject(kind, id, -32601, "$APP_NAME 不支持此请求：${event.method}"); null }
        }
        request?.let(repo::addRequest)
    }

    override fun resolve(request: PendingRequest, decision: Decision) {
        val id = request.requestId
        val legacy = legacyRequests.remove(id.toString())
        val allowAny = decision is Decision.Allow || decision is Decision.AllowStrictAutoReview || decision is Decision.AllowForSession || decision is Decision.AllowWithRule
        val result: Any = when (request) {
            is PendingRequest.CommandApproval -> if (legacy) {
                val legacyDec: Any = when (decision) {
                    is Decision.AllowForSession -> "approved_for_session"
                    is Decision.Allow, is Decision.AllowWithRule -> "approved"
                    is Decision.Deny -> if (decision.interrupt) "abort" else jsonOf("denied" to jsonOf("rejection" to decision.reason))
                    else -> "abort"
                }
                jsonOf("decision" to legacyDec)
            } else {
                val v2Dec: Any = when (decision) {
                    is Decision.Allow -> "accept"
                    is Decision.AllowForSession -> "acceptForSession"
                    is Decision.AllowWithRule -> when {
                        !decision.execPolicy.isNullOrEmpty() -> jsonOf(
                            "acceptWithExecpolicyAmendment" to jsonOf("execpolicy_amendment" to JSONArray(decision.execPolicy)),
                        )
                        !decision.networkHost.isNullOrBlank() -> jsonOf(
                            "applyNetworkPolicyAmendment" to jsonOf(
                                "network_policy_amendment" to jsonOf("host" to decision.networkHost, "action" to decision.networkAction),
                            ),
                        )
                        else -> "acceptForSession"
                    }
                    is Decision.Deny -> if (decision.interrupt) "cancel" else "decline"
                    else -> "decline"
                }
                jsonOf("decision" to v2Dec)
            }
            is PendingRequest.FileApproval -> if (legacy) {
                val legacyDec: Any = when (decision) {
                    is Decision.AllowForSession -> "approved_for_session"
                    is Decision.Allow, is Decision.AllowWithRule -> "approved"
                    is Decision.Deny -> if (decision.interrupt) "abort" else jsonOf("denied" to jsonOf("rejection" to decision.reason))
                    else -> "abort"
                }
                jsonOf("decision" to legacyDec)
            } else {
                val v2Dec = when (decision) {
                    is Decision.Allow -> "accept"
                    is Decision.AllowForSession, is Decision.AllowWithRule -> "acceptForSession"
                    is Decision.Deny -> if (decision.interrupt) "cancel" else "decline"
                    else -> "decline"
                }
                jsonOf("decision" to v2Dec)
            }
            is PendingRequest.PermissionGrant -> {
                val granted = JSONObject()
                if (allowAny) for (name in listOf("network", "fileSystem")) request.permissions.optJSONObject(name)?.let { granted.put(name, it) }
                val scope = if (decision is Decision.AllowForSession || decision is Decision.AllowWithRule) "session" else "turn"
                jsonOf("permissions" to granted, "scope" to scope).apply {
                    if (decision is Decision.AllowStrictAutoReview) put("strictAutoReview", true)
                }
            }
            is PendingRequest.UserInput -> {
                val answers = JSONObject()
                (decision as? Decision.Answers)?.values?.forEach { (question, values) -> answers.put(question, jsonOf("answers" to JSONArray(values))) }
                jsonOf("answers" to answers)
            }
            is PendingRequest.Elicitation -> when (decision) {
                is Decision.FormSubmit -> jsonOf("action" to "accept", "content" to decision.content, "_meta" to JSONObject.NULL)
                is Decision.Allow, is Decision.AllowForSession, is Decision.AllowWithRule ->
                    jsonOf("action" to "accept", "content" to if (request.schemaFields.isNotEmpty()) JSONObject() else JSONObject.NULL, "_meta" to JSONObject.NULL)
                is Decision.Deny -> jsonOf("action" to if (decision.interrupt) "cancel" else "decline", "content" to JSONObject.NULL, "_meta" to JSONObject.NULL)
                else -> jsonOf("action" to "decline", "content" to JSONObject.NULL, "_meta" to JSONObject.NULL)
            }
            is PendingRequest.ToolApproval -> when (decision) {
                // Codex MCP 工具审批回复格式（对齐 Codex TUI）：accept 时 content:null，会话持久授权带 _meta.persist=session。
                is Decision.Allow, is Decision.AllowForSession -> {
                    val optionId = (decision as? Decision.AllowForSession)?.let { _ -> "acceptForSession" }
                    if (optionId != null) jsonOf("action" to "accept", "content" to JSONObject.NULL, "_meta" to jsonOf("persist" to "session"))
                    else jsonOf("action" to "accept", "content" to JSONObject.NULL, "_meta" to JSONObject.NULL)
                }
                is Decision.Deny -> jsonOf("action" to "cancel", "content" to JSONObject.NULL, "_meta" to jsonOf("codex_approval_cancellation_reason" to "user"))
                else -> jsonOf("action" to "cancel", "content" to JSONObject.NULL, "_meta" to jsonOf("codex_approval_cancellation_reason" to "user"))
            }
            else -> error("Codex 不处理此类请求")
        }
        runtime.respond(kind, id, result)
    }

    fun respondToolCall(id: Any, text: String, success: Boolean) = runtime.respond(kind, id, jsonOf(
        "contentItems" to JSONArray().put(jsonOf("type" to "inputText", "text" to text)), "success" to success))

    // Codex allocates the rollout path before the file exists. Saving the existing
    // title persists an empty thread without submitting a turn or changing its ID.
    internal suspend fun persistEmptyThreads() {
        for (id in newEmptyThreads.toList()) {
            if (id !in attached) continue
            val current = repo.state(key(id)) ?: continue
            val title = emptyThreadNames[id] ?: current.summary.title.ifBlank { "新会话" }
            call("thread/name/set", jsonOf("threadId" to id, "name" to title))
        }
    }

    override fun reset() = resetConnection(restarting = false)

    internal fun resetConnection(restarting: Boolean) {
        goalEpoch++
        pendingSubmits.values.forEach { it.requestCancel() }
        titleJobs.values.toList().forEach { it.cancel() }
        networkRetryJobs.values.toList().forEach { it.cancel() }
        networkRetryJobs.clear()
        networkRetryCounts.clear()
        userInterruptedThreads.clear()
        lastTurnIds.clear()
        inFlightStreamItemIds.clear()
        pendingSteerUserIds.clear()
        if (!restarting) {
            emptyThreadNames.clear()
            newEmptyThreads.clear()
        }
        repo.conversations.value.keys.filter { it.engine == kind }.forEach { key ->
            finishTextItems(key)
            updateGoal(key) { if (restarting) it.copy(detached = true, saving = false) else CodexGoalState() }
        }
        attached.clear(); legacyRequests.clear(); submittedModes.clear(); billedTotalUsage.clear()
        hydratingThreads.clear(); recentlyEndedTurns.clear(); threadProviderIds.clear()
        registeredWires.clear()
        registeredGatewayEndpoint = null
        stepStartedAt.clear(); stepFirstTokenAt.clear(); stepLastTokenAt.clear()
        loginFlowMutable.value = null
        val waiters = turnWaiters.values.toList()
        turnWaiters.clear()
        waiters.forEach { it.completeExceptionally(IllegalStateException("运行环境已停止")) }
        closingForTerminal.values.forEach { it.completeExceptionally(IllegalStateException("运行环境已停止")) }
        cachedOpenAiCatalog = null
        selfRevertTracker.clear()
        closingForTerminal.clear()
    }
}

/** 抑制由本客户端主动发起的 `thread/revert` 所触发的异步 `thread/reverted` 回流通知，避免回退/重发后触发全量冗余 `load()` 竞态。 */
internal class SelfRevertSuppressionTracker(private val windowMs: Long = 8_000L) {
    private data class Entry(val count: Int, val markedAtMs: Long)
    private val entries = java.util.concurrent.ConcurrentHashMap<String, Entry>()

    fun mark(threadId: String, nowMs: Long = System.currentTimeMillis()) {
        entries.compute(threadId) { _, prev ->
            val active = if (prev != null && nowMs - prev.markedAtMs <= windowMs) prev.count else 0
            Entry(active + 1, nowMs)
        }
    }

    fun clearOnFailure(threadId: String, nowMs: Long = System.currentTimeMillis()) {
        entries.compute(threadId) { _, prev ->
            if (prev == null || nowMs - prev.markedAtMs > windowMs || prev.count <= 1) null
            else prev.copy(count = prev.count - 1)
        }
    }

    fun consumeIfSelfReverted(threadId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        var matched = false
        entries.compute(threadId) { _, prev ->
            if (prev == null || nowMs - prev.markedAtMs > windowMs || prev.count <= 0) {
                null
            } else {
                matched = true
                if (prev.count <= 1) null else prev.copy(count = prev.count - 1)
            }
        }
        return matched
    }

    fun clear() = entries.clear()
}

private val CODEX_RECONNECT_PROGRESS_RE = Regex("""Reconnecting\.\.\.\s*(\d+)\s*/\s*(\d+)""", RegexOption.IGNORE_CASE)

/** 将 Codex `error(willRetry=true)` 通知格式化为清晰的状态栏重试文案（保留原生重试计数与网络原因）。 */
internal fun formatCodexStreamRetryFocus(message: String?): String {
    val raw = message?.trim().orEmpty()
    val match = CODEX_RECONNECT_PROGRESS_RE.find(raw)
    val reason = when {
        raw.contains("Falling back from WebSockets to HTTPS", ignoreCase = true) -> "WebSocket 已自动降级为 HTTPS"
        raw.contains("waiting for network", ignoreCase = true) -> "等待网络恢复"
        else -> formatAgentNetworkReason(raw)
    }
    return if (match != null) {
        "${reason}，Codex 正在重试 · 第 ${match.groupValues[1]}/${match.groupValues[2]} 次"
    } else {
        "${reason}，Codex 正在自动重试…"
    }
}

internal fun mergeCodexSearchMetadata(turn: JSONObject, page: JSONObject) {
    val items = turn.arr("items").objects().filter { it.str("type") == "webSearch" }.associateBy { it.str("id") }
    for (entry in page.arr("data").objects()) {
        if (entry.str("turnId") != turn.str("id")) continue
        val item = items[entry.str("sourceItemId") ?: continue] ?: continue
        val record = entry.obj("record")?.takeIf { it.str("type") == "webSearch" } ?: continue
        if (item.str("query").isNullOrBlank()) {
            val query = record.str("query") ?: record.str("viewedUrl") ?: record.arr("queries").strings().joinToString(" · ")
            if (query.isNotBlank()) item.put("query", query)
        }
        val links = record.arr("links").objects().mapNotNull { link ->
            val url = link.str("url")?.takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: return@mapNotNull null
            listOfNotNull(link.str("title"), url).joinToString(" · ")
        }
        if (links.isNotEmpty() && item.isNull("results")) item.put("results", links.joinToString("\n"))
    }
}

/** 默认请求官方摘要。是否返回摘要由服务端和模型决定。 */
internal fun resolveCodexWireReasoningSummary(selected: String?): String = when (selected?.trim()?.lowercase()) {
    "none" -> "none"
    "concise" -> "concise"
    "detailed" -> "detailed"
    else -> "detailed"
}
