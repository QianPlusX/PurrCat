package com.galiais.agent.engine

import com.galiais.agent.BuildConfig.APP_NAME
import androidx.compose.runtime.Immutable

import com.galiais.agent.newId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/** 工单阶段模型（借鉴 dsh-superagent 003-execution.md：严格区分「需人介入」与「静默后台执行」）。 */
enum class TicketStage(val id: String, val label: String, val needsAttention: Boolean, val priority: Int) {
    AWAITING_ANSWER("awaiting_answer", "待审批 / 待回答", true, 0),
    AWAITING_REVIEW("awaiting_review", "待验收", true, 1),
    BLOCKED_FAILED("blocked_failed", "阻塞 / 失败", true, 2),
    WORKING("working", "后台执行中", false, 3),
    QUEUED("queued", "排队等待槽位", false, 4),
    MERGED("merged", "已合并", false, 5),
    DISCARDED("discarded", "已丢弃", false, 6);

    companion object {
        fun of(id: String?): TicketStage = entries.firstOrNull { it.id == id } ?: QUEUED
    }
}

/** 单个并行 Worker 工单（支持独立 Git Worktree 隔离、按角色路由模型、Diff 统计与一键合并/丢弃）。 */
@Immutable
data class WorkTicket(
    val id: String,
    val title: String,
    val task: String,
    val role: String = RoleRouteConfig.ROLE_WORKER,
    val engineId: String = "codex",
    val providerId: String? = null,
    val model: String? = null,
    val effort: String? = null,
    val repoCwd: String,
    val repoRoot: String = repoCwd,
    val worktreePath: String = repoCwd,
    val targetCwd: String = repoCwd,
    val branch: String? = null,
    val baseBranch: String? = null,
    val baseCommit: String? = null,
    val isolated: Boolean = false,
    val wantWorktree: Boolean = true,
    val cleanupPending: Boolean = false,
    val childConversation: ConversationKey? = null,
    val parentConversation: ConversationKey? = null,
    val stage: TicketStage = TicketStage.QUEUED,
    val summary: String = "",
    val error: String? = null,
    val diffText: String = "",
    val diffWarning: String? = null,
    val filesChanged: List<String> = emptyList(),
    val addedLines: Int = 0,
    val removedLines: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val autoReview: Boolean = false,
    val reviewStatus: String? = null,
    val reviewSummary: String? = null,
    val reviewerConversation: ConversationKey? = null,
    val reviewerRouteKey: String? = null,
    val dependsOnTicketIds: List<String> = emptyList(),
    val pendingFollowUp: String? = null,
    val revision: Long = 0,
    val previewId: String? = null,
    val verification: TicketVerification? = null,
    val deliveryPending: Boolean = false,
    val deliveredCommit: String? = null,
    val attemptId: String? = null,
    val cancelled: Boolean = false,
    val dependencyGate: DependencyGate = DependencyGate.DEFAULT,
    val ruleFile: String = "",
    val repair: RepairAuthorization? = null,
    internal val ownerEnv: String? = null,
) {
    val dependsOnTicketId get() = dependsOnTicketIds.firstOrNull()
    val active: Boolean get() = stage !in setOf(TicketStage.MERGED, TicketStage.DISCARDED)
    // Only the initial row inserted atomically with the finding is safe to resume.
    internal val unstartedRepair: Boolean get() = repair != null && id.startsWith("repair-") &&
        stage == TicketStage.QUEUED && revision == 1L && !cancelled && !deliveryPending &&
        attemptId == null && childConversation == null && wantWorktree && !isolated &&
        ruleFile == repair.file && ruleFile.isNotEmpty() && pendingFollowUp == null &&
        dependsOnTicketIds.isEmpty() && role == RoleRouteConfig.ROLE_WORKER && !autoReview

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("task", task)
        .put("role", role)
        .put("engineId", engineId)
        .put("providerId", providerId ?: JSONObject.NULL)
        .put("model", model ?: JSONObject.NULL)
        .put("effort", effort ?: JSONObject.NULL)
        .put("repoCwd", repoCwd)
        .put("repoRoot", repoRoot)
        .put("worktreePath", worktreePath)
        .put("targetCwd", targetCwd)
        .put("branch", branch ?: JSONObject.NULL)
        .put("baseBranch", baseBranch ?: JSONObject.NULL)
        .put("baseCommit", baseCommit ?: JSONObject.NULL)
        .put("isolated", isolated)
        .put("wantWorktree", wantWorktree)
        .put("cleanupPending", cleanupPending)
        .put("childEngine", childConversation?.engine?.id ?: JSONObject.NULL)
        .put("childId", childConversation?.id ?: JSONObject.NULL)
        .put("parentEngine", parentConversation?.engine?.id ?: JSONObject.NULL)
        .put("parentId", parentConversation?.id ?: JSONObject.NULL)
        .put("stage", stage.id)
        .put("summary", summary)
        .put("error", error ?: JSONObject.NULL)
        .put("diffWarning", diffWarning ?: JSONObject.NULL)
        .put("filesChanged", JSONArray(filesChanged))
        .put("addedLines", addedLines)
        .put("removedLines", removedLines)
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)
        .put("autoReview", autoReview)
        .put("reviewStatus", reviewStatus ?: JSONObject.NULL)
        .put("reviewSummary", reviewSummary ?: JSONObject.NULL)
        .put("reviewerEngine", reviewerConversation?.engine?.id ?: JSONObject.NULL)
        .put("reviewerId", reviewerConversation?.id ?: JSONObject.NULL)
        .put("reviewerRouteKey", reviewerRouteKey ?: JSONObject.NULL)
        .put("dependsOnTicketId", dependsOnTicketId ?: JSONObject.NULL)
        .put("dependsOnTicketIds", JSONArray(dependsOnTicketIds))
        .put("pendingFollowUp", pendingFollowUp ?: JSONObject.NULL)
        .put("revision", revision)
        .put("previewId", previewId ?: JSONObject.NULL)
        .put("verification", verification?.toJson() ?: JSONObject.NULL)
        .put("deliveryPending", deliveryPending)
        .put("attemptId", attemptId ?: JSONObject.NULL)
        .put("cancelled", cancelled)
        .put("dependencyGate", dependencyGate.name)
        .put("ruleFile", ruleFile)
        .put("repair", repair?.toJson() ?: JSONObject.NULL)
        .put("deliveredCommit", deliveredCommit ?: JSONObject.NULL)

    companion object {
        const val REVIEW_RUNNING = "running"
        const val REVIEW_APPROVED = "approved"
        const val REVIEW_CHANGES_REQUESTED = "changes_requested"
        const val REVIEW_COMMENT = "comment"
        const val REVIEW_FAILED = "failed"

        fun fromJson(obj: JSONObject): WorkTicket {
            val childEng = obj.str("childEngine")
            val childId = obj.str("childId")
            val parentEng = obj.str("parentEngine")
            val parentId = obj.str("parentId")
            val reviewerEng = obj.str("reviewerEngine")
            val reviewerId = obj.str("reviewerId")
            val rawStage = TicketStage.of(obj.str("stage"))
            // 重启恢复时曾处于执行中的工单标记为阻塞以便人工确认续跑
            val pending = obj.optBoolean("deliveryPending")
            val cancelled = obj.optBoolean("cancelled")
            val stopped = cancelled && !pending && rawStage !in setOf(TicketStage.MERGED, TicketStage.DISCARDED)
            val restoredStage = when {
                stopped -> TicketStage.BLOCKED_FAILED
                rawStage in setOf(TicketStage.WORKING, TicketStage.QUEUED, TicketStage.AWAITING_ANSWER) -> TicketStage.BLOCKED_FAILED
                else -> rawStage
            }
            val rawReviewStatus = obj.str("reviewStatus")
            val restoredReviewStatus = if (rawReviewStatus == REVIEW_RUNNING) REVIEW_FAILED else rawReviewStatus
            val ticket = WorkTicket(
                id = obj.getString("id"),
                title = obj.optString("title", "未命名工单"),
                task = obj.optString("task"),
                role = obj.optString("role", RoleRouteConfig.ROLE_WORKER),
                engineId = obj.optString("engineId", "codex"),
                providerId = obj.str("providerId"),
                model = obj.str("model"),
                effort = obj.str("effort"),
                repoCwd = obj.optString("repoCwd", DEFAULT_WORKSPACE),
                repoRoot = obj.optString("repoRoot", obj.optString("repoCwd", DEFAULT_WORKSPACE)),
                worktreePath = obj.optString("worktreePath", obj.optString("repoCwd", DEFAULT_WORKSPACE)),
                targetCwd = obj.optString("targetCwd", obj.optString("worktreePath", DEFAULT_WORKSPACE)),
                branch = obj.str("branch"),
                baseBranch = obj.str("baseBranch"),
                baseCommit = obj.str("baseCommit"),
                isolated = obj.optBoolean("isolated"),
                wantWorktree = obj.optBoolean("wantWorktree", true),
                cleanupPending = obj.optBoolean("cleanupPending"),
                childConversation = if (childEng != null && childId != null) ConversationKey(EngineKind.of(childEng), childId) else null,
                parentConversation = if (parentEng != null && parentId != null) ConversationKey(EngineKind.of(parentEng), parentId) else null,
                stage = restoredStage,
                summary = obj.optString("summary"),
                error = obj.str("error") ?: when {
                    stopped -> "已取消执行"
                    restoredStage != rawStage -> "运行环境已重启，可点击继续执行"
                    else -> null
                },
                diffWarning = obj.str("diffWarning"),
                filesChanged = obj.arr("filesChanged").strings(),
                addedLines = obj.optInt("addedLines"),
                removedLines = obj.optInt("removedLines"),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
                autoReview = obj.optBoolean("autoReview", false),
                reviewStatus = restoredReviewStatus,
                reviewSummary = obj.str("reviewSummary") ?: if (rawReviewStatus == REVIEW_RUNNING) "运行环境已重启，可重新发起审查" else null,
                reviewerConversation = if (reviewerEng != null && reviewerId != null) ConversationKey(EngineKind.of(reviewerEng), reviewerId) else null,
                reviewerRouteKey = obj.str("reviewerRouteKey"),
                dependsOnTicketIds = obj.arr("dependsOnTicketIds").strings().distinct()
                    .ifEmpty { listOfNotNull(obj.cleanStr("dependsOnTicketId")) },
                pendingFollowUp = obj.str("pendingFollowUp"),
                revision = obj.optLong("revision"),
                previewId = obj.str("previewId"),
                verification = obj.obj("verification")?.let { runCatching { TicketVerification.fromJson(it) }.getOrNull() }
                    ?.let { if (stopped) it.invalidate() else it },
                deliveryPending = pending,
                deliveredCommit = obj.str("deliveredCommit"),
                attemptId = obj.str("attemptId"),
                cancelled = cancelled,
                dependencyGate = obj.dependencyGate(),
                ruleFile = obj.optString("ruleFile"),
                repair = obj.obj("repair")?.let(RepairAuthorization::parse),
            )
            if (obj.str("stage") == TicketStage.QUEUED.id) {
                val queued = ticket.copy(stage = TicketStage.QUEUED, error = obj.str("error"))
                if (queued.unstartedRepair) return queued
            }
            return ticket
        }
    }
}

@Immutable
data class WorkspaceGitProbe(
    val probeStatus: String = STATUS_UNKNOWN,
    val isRepo: Boolean = false,
    val hasHead: Boolean = false,
    val canIsolate: Boolean = false,
    val dirty: Boolean = false,
    val dirtyCount: Int = 0,
    val dirtyUnknown: Boolean = false,
    val branch: String = "",
    val repoRoot: String = "",
    val reason: String = "",
) {
    val isolationDefinitelyUnsupported: Boolean
        get() = probeStatus == STATUS_NOT_REPO || (probeStatus == STATUS_OK && !canIsolate)

    companion object {
        const val STATUS_OK = "ok"
        const val STATUS_NOT_REPO = "not_repo"
        const val STATUS_UNKNOWN = "unknown"
    }
}

@Immutable
data class PlannedSubtask(
    val id: String = newId().take(8),
    val title: String,
    val task: String,
    val role: String = RoleRouteConfig.ROLE_WORKER,
    val dependsOnIndices: List<Int> = emptyList(),
    val dependencyGate: DependencyGate = DependencyGate.DEFAULT,
    val enabled: Boolean = true,
) {
    val dependsOnIndex get() = dependsOnIndices.firstOrNull()
}

@Immutable
data class OrchestrationPlan(
    val goal: String,
    val repoCwd: String,
    val summary: String,
    val tasks: List<PlannedSubtask>,
    val plannerEngineId: String,
    val plannerConversation: ConversationKey? = null,
    val createdAt: Long = System.currentTimeMillis(),
)

@Immutable
data class PlanningUiState(
    val running: Boolean = false,
    val goal: String = "",
    val plan: OrchestrationPlan? = null,
    val error: String? = null,
)

internal fun parseOrchestrationPlan(rawReply: String, fallbackGoal: String): Pair<String, List<PlannedSubtask>> {
    val text = rawReply.trim()
    val candidates = buildList {
        Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE).findAll(text).forEach { add(it.groupValues[1].trim()) }
        val firstObj = text.indexOf('{')
        val lastObj = text.lastIndexOf('}')
        if (firstObj >= 0 && lastObj > firstObj) add(text.substring(firstObj, lastObj + 1))
        val firstArr = text.indexOf('[')
        val lastArr = text.lastIndexOf(']')
        if (firstArr >= 0 && lastArr > firstArr) add(text.substring(firstArr, lastArr + 1))
    }
    for (candidate in candidates) {
        val parsed = runCatching {
            var summary = ""
            val arr: JSONArray? = if (candidate.startsWith("[")) {
                JSONArray(candidate)
            } else {
                val obj = JSONObject(candidate)
                summary = obj.cleanStr("summary") ?: obj.cleanStr("overview") ?: ""
                obj.optJSONArray("tasks") ?: obj.optJSONArray("tickets") ?: obj.optJSONArray("subtasks")
            }
            if (arr == null || arr.length() == 0) return@runCatching null
            val out = mutableListOf<PlannedSubtask>()
            if (arr.length() > 6) throw InvalidPlan("规划超过六项任务，请缩小范围")
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: throw InvalidPlan("子任务格式无效，请重新规划")
                val task = item.cleanStr("task") ?: item.cleanStr("description") ?: item.cleanStr("prompt") ?: throw InvalidPlan("子任务缺少说明，请重新规划")
                val title = item.cleanStr("title") ?: item.cleanStr("name") ?: task.lineSequence().first().take(32)
                val rawRole = item.cleanStr("role")?.lowercase()
                val role = when (rawRole) {
                    RoleRouteConfig.ROLE_REVIEWER, "review" -> RoleRouteConfig.ROLE_REVIEWER
                    RoleRouteConfig.ROLE_ORCHESTRATOR, "plan", "planner" -> RoleRouteConfig.ROLE_ORCHESTRATOR
                    else -> RoleRouteConfig.ROLE_WORKER
                }
                out += PlannedSubtask(title = title.take(48), task = task, role = role, dependsOnIndices = item.planDependencies(), dependencyGate = item.dependencyGate())
            }
            out.dispatchOrder()
            if (out.isEmpty()) null else (summary.ifBlank { "已拆解为 ${out.size} 个子任务" } to out)
        }.onFailure { if (it is InvalidPlan) throw it }.getOrNull()
        if (parsed != null) return parsed
    }

    // 回退解析编号清单（例如 1. **标题**：说明）
    val bulletTasks = Regex("^\\s*(?:\\d+[.)、]|[-*])\\s+(.+)$", RegexOption.MULTILINE)
        .findAll(text)
        .map { it.groupValues[1].trim() }
        .filter { it.length >= 6 }
        .take(6)
        .map { line ->
            val cleaned = line.replace("**", "").trim()
            val sep = listOf("：", ":", " - ", " — ").firstNotNullOfOrNull { s ->
                val idx = cleaned.indexOf(s)
                if (idx in 2..36) idx to s.length else null
            }
            if (sep != null) {
                val t = cleaned.substring(0, sep.first).trim()
                val body = cleaned.substring(sep.first + sep.second).trim()
                PlannedSubtask(title = t.take(48), task = body.ifBlank { cleaned })
            } else {
                PlannedSubtask(title = cleaned.take(32), task = cleaned)
            }
        }
        .toList()
    if (bulletTasks.size >= 2) {
        return "已根据规划内容整理为 ${bulletTasks.size} 个子任务" to bulletTasks
    }

    val cleanGoal = fallbackGoal.trim()
    val fallbackTitle = cleanGoal.lineSequence().firstOrNull { it.isNotBlank() }?.take(36) ?: "实现任务"
    return "未能识别多任务结构，已保留为单工单执行" to listOf(
        PlannedSubtask(title = fallbackTitle, task = cleanGoal.ifBlank { text.take(400) }),
    )
}

internal fun parseReviewVerdict(rawReply: String): Pair<String, String> {
    val text = rawReply.trim()
    if (text.isEmpty()) return WorkTicket.REVIEW_COMMENT to "审查已完成，未返回详细意见。"
    val approveExact = setOf("APPROVE", "APPROVED", "PASS", "PASSED", "LGTM")
    val changesExact = setOf("CHANGES_REQUESTED", "REQUEST_CHANGES", "REJECT", "REJECTED", "DISAPPROVED", "NOT_APPROVED", "FAIL", "FAILED")
    val jsonCandidate = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        .find(text)?.groupValues?.getOrNull(1)?.trim()
        ?: text.takeIf { it.startsWith("{") && it.endsWith("}") }
    if (jsonCandidate != null) {
        val parsed = runCatching {
            val obj = JSONObject(jsonCandidate)
            val v = obj.cleanStr("verdict")?.trim()?.uppercase()?.replace(Regex("[\\s-]+"), "_") ?: ""
            val s = obj.cleanStr("summary") ?: obj.cleanStr("comments") ?: ""
            if (v.isBlank()) null else {
                val status = when {
                    v in approveExact -> WorkTicket.REVIEW_APPROVED
                    v in changesExact -> WorkTicket.REVIEW_CHANGES_REQUESTED
                    else -> WorkTicket.REVIEW_COMMENT
                }
                status to s.ifBlank { text.take(1200) }
            }
        }.getOrNull()
        if (parsed != null) return parsed
    }

    val firstLine = text.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
    val upperHead = firstLine.uppercase()
    val lineChangesRe = Regex("^\\s*VERDICT\\s*[:：]\\s*(?:CHANGES_REQUESTED|REQUEST_CHANGES|REJECT|REJECTED|DISAPPROVED|NOT[_\\s]+APPROVED|FAIL|FAILED)\\b", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    val lineApproveRe = Regex("^\\s*VERDICT\\s*[:：]\\s*(?:APPROVE|APPROVED|PASS|PASSED)\\b", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    val lineCommentRe = Regex("^\\s*VERDICT\\s*[:：]\\s*COMMENT\\b", setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE))
    val status = when {
        Regex("^\\s*(?:VERDICT\\s*[:：]\\s*)?(?:CHANGES_REQUESTED|REQUEST_CHANGES|REJECT|REJECTED|DISAPPROVED|NOT[_\\s]+APPROVED|FAIL|FAILED)\\b").containsMatchIn(upperHead) ||
            Regex("\\b(?:NOT\\s+APPROVED|DISAPPROVED)\\b").containsMatchIn(upperHead) ||
            firstLine.contains("不通过") || firstLine.contains("未通过") ||
            firstLine.contains("建议返工") || firstLine.contains("需要修改") || firstLine.contains("存在阻塞") ->
            WorkTicket.REVIEW_CHANGES_REQUESTED
        Regex("^\\s*(?:VERDICT\\s*[:：]\\s*)?(?:APPROVE|APPROVED|PASS|PASSED)\\b").containsMatchIn(upperHead) ||
            firstLine.contains("审查通过") || firstLine.contains("结论：通过") ->
            WorkTicket.REVIEW_APPROVED
        Regex("^\\s*(?:VERDICT\\s*[:：]\\s*)?COMMENT\\b").containsMatchIn(upperHead) ->
            WorkTicket.REVIEW_COMMENT
        lineChangesRe.containsMatchIn(text) -> WorkTicket.REVIEW_CHANGES_REQUESTED
        lineApproveRe.containsMatchIn(text) -> WorkTicket.REVIEW_APPROVED
        lineCommentRe.containsMatchIn(text) -> WorkTicket.REVIEW_COMMENT
        else -> WorkTicket.REVIEW_COMMENT
    }
    val cleanedBody = text.replaceFirst(Regex("^\\s*VERDICT\\s*[:：]\\s*[A-Z_\\s]+\\n?", RegexOption.IGNORE_CASE), "").trim()
    return status to cleanedBody.ifBlank { firstLine }.take(1400)
}

fun roleDisplayName(role: String): String = when (role) {
    RoleRouteConfig.ROLE_ORCHESTRATOR -> "总控规划"
    RoleRouteConfig.ROLE_REVIEWER -> "代码审查"
    else -> "实现工匠"
}

fun reviewStatusLabel(status: String?): String = when (status) {
    WorkTicket.REVIEW_RUNNING -> "代码审查中"
    WorkTicket.REVIEW_APPROVED -> "审查通过"
    WorkTicket.REVIEW_CHANGES_REQUESTED -> "建议返工"
    WorkTicket.REVIEW_COMMENT -> "审查备注"
    WorkTicket.REVIEW_FAILED -> "审查失败"
    else -> ""
}

/**
 * Mobile Super-Agent 多工单并行编排器：
 * - 按角色路由引擎/模型（总控规划 / 实现工匠 / 代码审查）
 * - 支持多工单在独立 Git Worktree 中并行执行（并发上限由设置控制，默认 2 槽）
 * - 实时感知子会话审批/提问状态，自动置顶到首页「需要你处理」注意力收件箱
 * - 验收闭环：Diff 预览 → 一键压缩合并到主分支并清理 Worktree，或直接丢弃
 */
class SuperAgentCoordinator internal constructor(
    private val host: SuperAgentHost,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val registry: ExecutionRegistry = ExecutionRegistry(),
) {
    constructor(repo: ConversationRepository, runtime: RuntimeClient, settings: AppSettings) :
        this(RepositorySuperAgentHost(repo, runtime, settings), repo.scope, repo.executionRegistry)

    private val worktreePreparation = Mutex()
    private val ticketsFlow = MutableStateFlow<List<WorkTicket>>(emptyList())
    val tickets: StateFlow<List<WorkTicket>> = ticketsFlow.asStateFlow()

    private val runningJobs = mutableMapOf<String, Job>()
    private val reviewJobs = mutableMapOf<String, Job>()
    private val pendingReviews = linkedSetOf<String>()
    private val limit get() = host.settingsState.value.maxParallelWorkers
    private val freeSlots get() = registry.available(limit)
    private var planningJob: Job? = null
    private var planningConversation: ConversationKey? = null
    private val pendingPrompts = mutableMapOf<String, String>()
    private val stopRequested = mutableSetOf<String>()
    private val deletedTicketIds = mutableSetOf<String>()
    private val ticketPersistence = Mutex()
    private val persistedRevisions = mutableMapOf<String, Long>()
    private val admittedRepairs = mutableSetOf<String>()
    private var schedulingPaused = true
    private var environment = host.environment
    private var generation = 0L
    private val importWarningsFlow = MutableStateFlow(0)
    val importWarnings = importWarningsFlow.asStateFlow()
    private val activeOperations = mutableMapOf<String, Any>()
    private val busyTicketsFlow = MutableStateFlow<Set<String>>(emptySet())
    val busyTickets: StateFlow<Set<String>> = busyTicketsFlow.asStateFlow()
    private val planningFlow = MutableStateFlow(PlanningUiState())
    val planning: StateFlow<PlanningUiState> = planningFlow.asStateFlow()

    init {
        // 实时监听待处理审批/提问：若某个工单的子会话正在等用户审批，立即将其阶段切换为 AWAITING_ANSWER
        scope.launch {
            host.requests.collect { reqs ->
                val waitingKeys = reqs.mapNotNull { it.conversation }.toSet()
                val current = ticketsFlow.value
                var changed = false
                val updated = current.map { t ->
                    val child = t.childConversation
                    when {
                        child != null && child in waitingKeys && t.stage == TicketStage.WORKING -> {
                            changed = true; t.copy(stage = TicketStage.AWAITING_ANSWER, updatedAt = System.currentTimeMillis())
                        }
                        child != null && child !in waitingKeys && t.stage == TicketStage.AWAITING_ANSWER -> {
                            changed = true; t.copy(stage = TicketStage.WORKING, updatedAt = System.currentTimeMillis())
                        }
                        else -> t
                    }
                }
                if (changed) updated.filterIndexed { index, ticket -> ticket != current[index] }.forEach { upsert(it) }
            }
        }
        scope.launch {
            host.snapshot.collect { if (it.ready) drainQueue() }
        }
        scope.launch { host.settingsState.collect { drainQueue() } }
        scope.launch { registry.released.collect { drainQueue() } }
    }

    suspend fun loadPersisted() {
        if (environment != host.environment) {
            resetActiveJobs()
            environment = host.environment
            ticketsFlow.value = emptyList()
            persistedRevisions.clear()
            deletedTicketIds.clear()
            planningFlow.value = PlanningUiState()
            activeOperations.clear()
            busyTicketsFlow.value = emptySet()
        }
        val epoch = generation
        try {
            if (!host.hubAvailable) return
            val res = host.hubRequest("tickets/list", JSONObject(), timeoutMs = 10_000)
            if (generation != epoch || environment != host.environment) return
            importWarningsFlow.value = res.optInt("invalid")
            val list = res.arr("tickets").objects().mapNotNull { runCatching { WorkTicket.fromJson(it) }.getOrNull() }
            val knownIds = ticketsFlow.value.map { it.id }.toSet()
            val imported = list.filterNot { it.id in knownIds || it.id in deletedTicketIds }.map { it.copy(ownerEnv = environment) }
            imported.forEach { persistedRevisions[it.id] = it.revision }
            ticketsFlow.value = imported + ticketsFlow.value
            ticketsFlow.value.filter { it.deliveryPending && it.id !in busyTicketsFlow.value }.forEach { inspectTicket(it.id) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            host.warn("读取持久化工单失败", e)
        } finally {
            if (epoch == generation && environment == host.environment) {
                schedulingPaused = false
                drainQueue()
            }
        }
    }

    fun resetActiveJobs() {
        generation++
        schedulingPaused = true
        admittedRepairs.clear()
        pendingPrompts.clear()
        pendingReviews.clear()
        runningJobs.values.toList().forEach { it.cancel() }
        reviewJobs.values.toList().forEach { it.cancel() }
        reviewJobs.clear()
        planningJob?.cancel()
        planningJob = null
        planningConversation = null
        if (planningFlow.value.running) {
            planningFlow.value = planningFlow.value.copy(running = false, error = "运行环境已停止，请就绪后重试")
        }
        ticketsFlow.value.filter { it.stage == TicketStage.QUEUED && !it.unstartedRepair }.forEach {
            upsert(it.copy(stage = TicketStage.BLOCKED_FAILED, error = "运行环境已停止，请就绪后重试", updatedAt = System.currentTimeMillis()))
        }
        ticketsFlow.value.filter { it.reviewStatus == WorkTicket.REVIEW_RUNNING }.forEach {
            upsert(it.copy(reviewStatus = WorkTicket.REVIEW_FAILED, reviewSummary = "运行环境已停止，可重新发起审查", updatedAt = System.currentTimeMillis()))
        }
    }

    private fun readOnlyCreateOptions(
        engine: EngineKind,
        route: RoleRouteConfig,
        parent: ConversationKey? = null,
    ): CreateOptions = when {
        engine.isCodexFamily -> CreateOptions(
            providerId = route.providerId,
            model = route.model,
            permissionMode = "untrusted",
            collaborationMode = "plan",
            sandboxMode = "read-only",
            parent = parent,
            allowDelegation = false,
        )
        engine.isPiFamily -> CreateOptions(
            providerId = route.providerId,
            model = route.model,
            permissionMode = "default",
            parent = parent,
            allowDelegation = false,
        )
        else -> CreateOptions(
            providerId = route.providerId,
            model = route.model,
            permissionMode = "plan",
            parent = parent,
            allowDelegation = false,
        )
    }

    /** 探测工作目录的 Git 状态，提前告知编排面板是否支持 Worktree 隔离及主工作区是否干净。 */
    suspend fun probeWorkspace(repoCwd: String): WorkspaceGitProbe {
        if (!host.snapshot.value.ready || !host.hubAvailable) {
            return WorkspaceGitProbe(probeStatus = WorkspaceGitProbe.STATUS_UNKNOWN, reason = "运行环境未就绪")
        }
        return try {
            val res = host.hubRequest("worktree/probe", jsonOf("repoCwd" to repoCwd), timeoutMs = 10_000)
            val isRepo = res.optBoolean("isRepo")
            val status = res.cleanStr("status") ?: if (isRepo) WorkspaceGitProbe.STATUS_OK else WorkspaceGitProbe.STATUS_NOT_REPO
            WorkspaceGitProbe(
                probeStatus = status,
                isRepo = isRepo,
                hasHead = res.optBoolean("hasHead"),
                canIsolate = res.optBoolean("canIsolate"),
                dirty = res.optBoolean("dirty"),
                dirtyCount = res.optInt("dirtyCount"),
                dirtyUnknown = res.optBoolean("dirtyUnknown"),
                branch = res.cleanStr("branch") ?: "",
                repoRoot = res.cleanStr("repoRoot") ?: "",
                reason = res.cleanStr("reason") ?: "",
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            WorkspaceGitProbe(
                probeStatus = WorkspaceGitProbe.STATUS_UNKNOWN,
                reason = e.message ?: "目录检测失败，派发时将重新校验",
            )
        }
    }

    /** 由「总控规划」角色 Agent 分析目标并自动拆解为可并行/串行执行的子工单草稿。 */
    fun planGoal(goal: String, repoCwd: String) {
        val cleanGoal = goal.trim()
        if (cleanGoal.isEmpty()) {
            planningFlow.value = planningFlow.value.copy(error = "请先输入编排目标")
            return
        }
        if (!host.snapshot.value.ready) {
            planningFlow.value = planningFlow.value.copy(error = "请先启动运行环境，再开始总控规划")
            return
        }
        val st = host.settingsState.value
        val route = st.roleRoutes[RoleRouteConfig.ROLE_ORCHESTRATOR]
            ?: st.roleRoutes[RoleRouteConfig.ROLE_WORKER]
            ?: RoleRouteConfig(engineId = "codex")
        val engine = EngineKind.of(route.engineId)
        if (!host.isInstalled(route.engineId) || (freeSlots < 1 && planningJob == null)) {
            planningFlow.value = planningFlow.value.copy(error = if (!host.isInstalled(route.engineId))
                "规划 Agent 不可用，请先安装或更换角色" else "执行槽位已满，请稍后规划")
            return
        }
        if (engine.isClaudeFamily && repoCwd !in st.trustedProjects) {
            planningFlow.value = planningFlow.value.copy(error = "请先确认信任此项目，再使用 Claude 总控规划")
            return
        }
        if (planningJob != null || !registry.acquire("planner", limit)) return
        planningFlow.value = PlanningUiState(running = true, goal = cleanGoal)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val conv = host.create(
                    engine = engine,
                    cwd = repoCwd,
                    options = readOnlyCreateOptions(engine, route),
                )
                planningConversation = conv
                host.title(conv, "[总控规划] ${cleanGoal.take(28)}")
                route.effort?.let { eff -> runCatching { host.setEffort(conv, eff) } }
                val reply = host.execute(conv, buildOrchestratorPlanPrompt(cleanGoal, repoCwd), "规划", repoCwd) {
                    check(!schedulingPaused && environment == host.environment && planningConversation == conv) { "规划已停止" }
                }
                val (summary, tasks) = parseOrchestrationPlan(reply, cleanGoal)
                planningFlow.value = PlanningUiState(
                    running = false,
                    goal = cleanGoal,
                    plan = OrchestrationPlan(
                        goal = cleanGoal,
                        repoCwd = repoCwd,
                        summary = summary,
                        tasks = tasks,
                        plannerEngineId = route.engineId,
                        plannerConversation = conv,
                    ),
                )
                host.notify("总控已拆解 ${tasks.size} 个子任务，请确认派发")
            } catch (cancel: CancellationException) {
                if (planningJob === coroutineContext[Job] && planningFlow.value.running) {
                    planningFlow.value = planningFlow.value.copy(running = false, error = "已取消总控规划")
                }
                throw cancel
            } catch (e: Exception) {
                val msg = e.message ?: "总控规划失败"
                if (planningJob === coroutineContext[Job]) {
                    planningFlow.value = planningFlow.value.copy(running = false, error = msg)
                }
                host.notify("总控规划失败：$msg")
            } finally {
                if (planningJob === coroutineContext[Job]) {
                    planningJob = null
                    planningConversation = null
                    drainQueue()
                }
            }
        }
        planningJob = job
        job.invokeOnCompletion { registry.release("planner") }
        job.start()
    }

    fun cancelPlanning() {
        val conv = planningConversation
        val job = planningJob
        planningJob = null
        planningConversation = null
        if (conv != null) {
            scope.launch { runCatching { host.interrupt(conv) } }
        }
        job?.cancel()
        drainQueue()
        if (planningFlow.value.running) {
            planningFlow.value = planningFlow.value.copy(running = false, error = "已取消总控规划")
        }
    }

    fun clearPlan() {
        if (!planningFlow.value.running) {
            planningFlow.value = PlanningUiState()
        }
    }

    /** 将总控拆解的子任务按依赖关系批量派发为独立工单。 */
    fun dispatchPlannedBatch(
        repoCwd: String,
        tasks: List<PlannedSubtask>,
        isolatedWorktree: Boolean = true,
        autoReview: Boolean = false,
        parentConversation: ConversationKey? = null,
    ): List<WorkTicket> {
        planningFlow.value.plan?.let { activePlan ->
            val normPlan = activePlan.repoCwd.trim().trimEnd('/').ifEmpty { "/" }
            val normTarget = repoCwd.trim().trimEnd('/').ifEmpty { "/" }
            require(normPlan == normTarget) {
                "当前工作目录与总控规划目录不一致，请切回规划目录或重新规划"
            }
        }
        val dispatchOrder = tasks.dispatchOrder()
        val activeIdxMap = mutableMapOf<Int, String>()
        val created = mutableMapOf<Int, WorkTicket>()
        for (index in dispatchOrder) {
            val subtask = tasks[index]
            val dependencyIds = subtask.dependsOnIndices.map { activeIdxMap.getValue(it) }
            val ticket = dispatchTicket(
                title = subtask.title,
                task = subtask.task,
                repoCwd = repoCwd,
                role = subtask.role,
                isolatedWorktree = isolatedWorktree,
                parentConversation = parentConversation,
                autoReview = autoReview,
                dependsOnTicketIds = dependencyIds,
                dependencyGate = subtask.dependencyGate,
            )
            activeIdxMap[index] = ticket.id
            created[index] = ticket
        }
        if (created.isNotEmpty()) clearPlan()
        return created.toSortedMap().values.toList()
    }

    internal fun buildOrchestratorPlanPrompt(goal: String, repoCwd: String): String = buildString {
        appendLine("你是 $APP_NAME Super-Agent 的「总控规划」架构师，当前工作目录：`$repoCwd`。")
        appendLine("请只读分析项目结构，将用户目标拆解为 1~5 个边界清晰、尽量可并行执行且无文件冲突的子工单。切勿直接修改代码文件。")
        appendLine("严格规划纪律：")
        appendLine("1. 原样复述目标（Verbatim Goal Restatement）：在 summary 与子任务说明中必须原样保留用户目标的核心约束与验收条件，不得擅自删减、软化或扩写需求。")
        appendLine("2. 单条件直做自检（Single-Condition DIY Test）：若目标属于单一高内聚改动（单文件或紧密耦合的单一模块，可在单次提交内闭环验证），请仅输出 1 个子工单，切勿为并行而人为拆分。")
        appendLine("3. 并行子任务文件归属互斥（Non-Overlapping Ownership）：任意两个可并行执行（无传递 dependsOn 关系）的子工单，必须在 task 中显式列出各自独占修改的文件/产物清单且严格互不重叠；共享接口、清单或集成接线必须下沉到显式依赖前置任务的下游子工单中。")
        appendLine("请只输出一个 JSON 代码块，结构严格如下：")
        appendLine("```json")
        appendLine("""{"summary":"原样保留核心目标的一句话总体方案","tasks":[{"title":"简短标题","task":"明确独占文件/产物范围、改动目标与验证方式","role":"worker","dependsOn":[]}]}""")
        appendLine("```")
        appendLine("role 可选 worker 或 reviewer。dependsOn 是前置任务索引数组，从 0 开始。无依赖时填空数组。支持多个前置任务，禁止循环依赖。")
        appendLine("dependencyGate 默认 DEFAULT。需等待所有前置交付用 DELIVERED，通过实测用 VERIFIED，所有前置结束且有失败用 FAILURE，任意结果均可用 FINISHED。")
        appendLine()
        appendLine("用户目标（原样）：")
        append(goal)
    }

    /** 派发单个工单（自动按角色路由模型、进入队列并在有空槽时启动独立 Worktree 执行）。 */
    fun dispatchTicket(
        title: String,
        task: String,
        repoCwd: String,
        role: String = RoleRouteConfig.ROLE_WORKER,
        engineOverride: EngineKind? = null,
        isolatedWorktree: Boolean = true,
        parentConversation: ConversationKey? = null,
        autoReview: Boolean = false,
        dependsOnTicketId: String? = null,
        dependsOnTicketIds: List<String> = listOfNotNull(dependsOnTicketId),
        dependencyGate: DependencyGate = DependencyGate.DEFAULT,
        repair: RepairAuthorization? = null,
    ): WorkTicket {
        require(task.isNotBlank()) { "请输入工单任务" }
        require(repoCwd.isNotBlank()) { "请选择工单目录" }
        require(dependsOnTicketIds.none { it.isBlank() }) { "前置工单编号无效" }
        require(dependencyGate == DependencyGate.DEFAULT || dependsOnTicketIds.isNotEmpty()) { "执行条件缺少前置工单" }
        val st = host.settingsState.value
        val route = st.roleRoutes[role] ?: RoleRouteConfig(engineId = "codex")
        val engineId = engineOverride?.id ?: route.engineId
        val shortId = newId().replace("-", "").take(16)
        val cleanTitle = title.trim().ifBlank { task.lineSequence().firstOrNull { it.isNotBlank() }?.take(36) ?: "工单 #$shortId" }
        val ticket = WorkTicket(
            id = shortId,
            title = cleanTitle,
            task = task.trim(),
            role = role,
            engineId = engineId,
            providerId = if (engineOverride != null && engineOverride.id != route.engineId) null else route.providerId,
            model = if (engineOverride != null && engineOverride.id != route.engineId) null else route.model,
            effort = if (engineOverride != null && engineOverride.id != route.engineId) null else route.effort,
            repoCwd = repoCwd,
            wantWorktree = isolatedWorktree,
            parentConversation = parentConversation,
            stage = TicketStage.QUEUED,
            autoReview = autoReview,
            dependencyGate = dependencyGate,
            ruleFile = repair?.file.orEmpty(),
            repair = repair,
            ownerEnv = environment,
            dependsOnTicketIds = dependsOnTicketIds.distinct(),
        )
        upsert(ticket)
        host.notify("已创建工单：${ticket.title}")
        drainQueue()
        return ticket
    }

    /** 一次批量派发多个并行工单（各自在独立 Git Worktree 中运行，受最大并发槽位约束）。 */
    fun dispatchBatch(
        repoCwd: String,
        specs: List<Triple<String, String, String>>,
        isolatedWorktree: Boolean = true,
        autoReview: Boolean = false,
    ): List<WorkTicket> {
        val created = specs.filter { it.second.isNotBlank() }.map { (title, task, role) ->
            dispatchTicket(
                title = title,
                task = task,
                repoCwd = repoCwd,
                role = role,
                isolatedWorktree = isolatedWorktree,
                autoReview = autoReview,
            )
        }
        return created
    }

    private var draining = false
    private var drainAgain = false

    // A synchronous save or slot release may wake the scheduler inside its own pass.
    /** Admit a committed queue row only once, after maintenance has restored the plan. */
    internal fun admitRepair(ticket: WorkTicket): Boolean {
        if (!ticket.unstartedRepair || ticket.ownerEnv != environment || environment != host.environment ||
            ticket.id in deletedTicketIds || ticket.id in admittedRepairs || schedulingPaused) return false
        val existing = ticketsFlow.value.firstOrNull { it.id == ticket.id }
        if (existing != null && (existing != ticket || persistedRevisions[ticket.id] != ticket.revision)) return false
        if (existing == null) {
            persistedRevisions[ticket.id] = ticket.revision
            ticketsFlow.value = listOf(ticket) + ticketsFlow.value
        }
        try {
            host.checkGrant(ticket)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (err: Exception) {
            upsert(ticket.copy(stage = TicketStage.BLOCKED_FAILED, updatedAt = System.currentTimeMillis(),
                error = err.message ?: "维护授权已失效，请重新巡检"))
            return false
        }
        admittedRepairs += ticket.id
        drainQueue()
        return true
    }

    private fun drainQueue() {
        if (draining) {
            drainAgain = true
            return
        }
        draining = true
        try {
            do {
                drainAgain = false
                drainPass()
            } while (drainAgain)
        } finally {
            draining = false
        }
    }

    private fun drainPass() {
        if (schedulingPaused || !host.snapshot.value.ready || environment != host.environment) return
        val byId = ticketsFlow.value.associateBy { it.id }
        for (ticket in byId.values.filter { it.stage == TicketStage.QUEUED }) {
            if (ticket.dependencyGate != DependencyGate.DEFAULT && ticket.dependsOnTicketIds.isEmpty()) {
                upsert(ticket.copy(stage = TicketStage.BLOCKED_FAILED, cancelled = true, error = "缺少前置工单，请重新规划"))
                continue
            }
            val problem = ticket.dependsOnTicketIds.firstOrNull { byId[it] == null || byId[it]?.stage == TicketStage.DISCARDED }
            if (problem != null) {
                upsert(ticket.copy(stage = TicketStage.BLOCKED_FAILED, cancelled = true, error = "前置工单缺失或已丢弃 · $problem", updatedAt = System.currentTimeMillis()))
            }
        }
        while (pendingReviews.isNotEmpty() && freeSlots > 0) {
            val next = pendingReviews.first()
            pendingReviews.remove(next)
            launchReviewJob(next)
        }
        val queued = ticketsFlow.value.filter { it.stage == TicketStage.QUEUED }.sortedBy { it.createdAt }
        for (ticket in queued) {
            if (ticket.unstartedRepair && ticket.id !in admittedRepairs) continue
            if (ticket.id in runningJobs || ticket.id in busyTicketsFlow.value || ticket.id in stopRequested) continue
            if (ticket.dependsOnTicketIds.any { id ->
                    val parent = byId[id]
                    parent == null || id in busyTicketsFlow.value || parent.deliveryPending ||
                        parent.revision != persistedRevisions[id]
                }) continue
            if (ticket.cancelled || ticket.skipBranch(byId)) {
                upsert(ticket.copy(stage = TicketStage.BLOCKED_FAILED, cancelled = true, error = "分支条件未满足，已跳过"))
                continue
            }
            if (freeSlots < 1 || ticket.dependsOnTicketIds.any { ticket.waitsFor(byId.getValue(it)) }) continue
            if (runningJobs.keys.any { id -> byId[id]?.let { ticket.sharesWriteDirectory(it) } == true }) continue
            launchWorker(ticket, pendingPrompts.remove(ticket.id) ?: ticket.pendingFollowUp)
        }
    }

    private fun launchWorker(initial: WorkTicket, followUp: String? = null) {
        if (initial.id in runningJobs || ticketsFlow.value.firstOrNull { it.id == initial.id }?.stage != TicketStage.QUEUED) return
        val owner = "ticket:${initial.id}"
        if (!registry.acquire(owner, limit, initial.repoCwd.takeUnless { initial.wantWorktree })) return
        admittedRepairs.remove(initial.id)
        val epoch = generation
        val job = scope.launch(start = CoroutineStart.LAZY) {
            var shouldAutoReview = false
            try {
                var current = initial.copy(attemptId = newId(), stage = TicketStage.WORKING, error = null, updatedAt = System.currentTimeMillis())
                check(upsert(current).await()) { "工单保存失败，已停止执行" }

                checkWorkerMayRun(current.id)
                host.checkSource(current)
                check(host.isInstalled(current.engineId)) { "工单 Agent 不可用，请先安装或更换角色" }
                val engine = EngineKind.of(current.engineId)
                if (engine.isClaudeFamily) {
                    check(current.repoCwd in host.settingsState.value.trustedProjects) { "请先确认信任此项目，再执行 Claude 工单" }
                }

                if (current.wantWorktree && !current.isolated) {
                    check(current.childConversation == null) { "该旧工单未隔离，请检查原目录后重新派发" }
                    check(host.hubAvailable) { "Agent 服务未就绪，无法创建隔离工单" }
                    worktreePreparation.withLock {
                        checkWorkerMayRun(current.id)
                        withContext(NonCancellable) {
                            val wt = host.hubRequest("worktree/prepare", jsonOf("repoCwd" to current.repoCwd, "ticketId" to current.id), timeoutMs = 100_000)
                            if (epoch != generation && initial.ownerEnv != environment) throw CancellationException("环境已切换")
                            check(wt.optBoolean("isolated")) { wt.str("warning") ?: "未能创建隔离目录，工单已停止" }
                            fun requiredPath(name: String): String = checkNotNull(wt.str(name)?.takeIf { it.isNotBlank() }) { "隔离结果缺少 $name，工单已停止" }
                            current = current.copy(
                                isolated = true,
                                repoRoot = requiredPath("repoRoot"),
                                worktreePath = requiredPath("worktreePath"),
                                targetCwd = requiredPath("targetCwd"),
                                branch = requiredPath("branch"),
                                baseBranch = requiredPath("baseBranch"),
                                baseCommit = requiredPath("baseCommit"),
                                updatedAt = System.currentTimeMillis(),
                            )
                            check(upsert(current).await()) { "工单保存失败，已停止执行" }
                        }
                    }
                }
                checkWorkerMayRun(current.id)

                host.checkGrant(current)
                check(host.isInstalled(current.engineId)) { "工单 Agent 已不可用" }
                // 2. 创建或复用 Worker 独立会话
                if (engine.isClaudeFamily) {
                    check(current.repoCwd in host.settingsState.value.trustedProjects) { "此项目的信任已撤销，工单已停止" }
                    if (current.isolated) host.trust(current.targetCwd)
                }
                val childKey = current.childConversation ?: run {
                    val created = host.create(
                        engine = engine,
                        cwd = current.targetCwd,
                        options = CreateOptions(
                            permissionMode = if (current.repair == null) null else when {
                                engine.isCodexFamily -> "untrusted"
                                engine.isOpenCodeFamily -> "build"
                                else -> "default"
                            },
                            approvalsReviewer = "user".takeIf { current.repair != null && engine.isCodexFamily },
                            sandboxMode = "workspace-write".takeIf { current.repair != null && engine.isCodexFamily },
                            providerId = current.providerId,
                            model = current.model,
                            parent = current.parentConversation,
                            allowDelegation = false,
                        ),
                    )
                    host.title(created, "[${roleDisplayName(current.role)}] ${current.title}")
                    current = current.copy(childConversation = created, updatedAt = System.currentTimeMillis())
                    check(upsert(current).await()) { "工单保存失败，已停止执行" }
                    created
                }
                current.effort?.let { eff -> host.setEffort(childKey, eff) }
                checkWorkerMayRun(current.id)

                // 3. 发送工单指令并等待本轮执行完成
                val prompt = followUp ?: current.pendingFollowUp ?: buildWorkerPrompt(current)
                host.checkSource(current)
                suspend fun executeWorker() = host.execute(childKey, prompt, "工单", current.targetCwd, current) {
                    checkWorkerMayRun(current.id)
                    host.checkGrant(current)
                    if (engine.isClaudeFamily) check(current.repoCwd in host.settingsState.value.trustedProjects) { "项目信任已撤销" }
                }
                val grant = current.repair
                val reply = if (grant == null) executeWorker() else {
                    val result = grant.withinDeadline { executeWorker() }
                    if (result == null) {
                        runCatching { host.interrupt(childKey) }
                        error("修复已超时，请核对执行结果")
                    }
                    result
                }
                checkWorkerMayRun(current.id)

                // 4. 采集 Worktree 增量 Diff 与增删统计，转入「待验收」
                val diffInfo = captureDiff(current)
                checkWorkerMayRun(current.id)
                val summary = reply.trim().lineSequence().firstOrNull { it.isNotBlank() }?.take(160)
                    ?: if (diffInfo.files.isNotEmpty()) "已完成，修改了 ${diffInfo.files.size} 个文件" else "已完成，请查看工单详情"
                current = current.copy(
                    stage = TicketStage.AWAITING_REVIEW,
                    summary = summary,
                    error = null,
                    pendingFollowUp = null,
                    previewId = diffInfo.previewId,
                    diffText = diffInfo.diff,
                    diffWarning = diffInfo.warning,
                    filesChanged = diffInfo.files,
                    addedLines = diffInfo.added,
                    removedLines = diffInfo.removed,
                    updatedAt = System.currentTimeMillis(),
                )
                check(upsert(current).await()) { "工单保存失败，已停止执行" }
                host.notify("工单待验收：${current.title}")
                shouldAutoReview = current.autoReview && current.role != RoleRouteConfig.ROLE_REVIEWER
            } catch (cancel: CancellationException) {
                val cur = ticketsFlow.value.firstOrNull { it.id == initial.id }
                if (cur != null && cur.stage in setOf(TicketStage.WORKING, TicketStage.AWAITING_ANSWER)) {
                    upsert(cur.copy(stage = TicketStage.BLOCKED_FAILED, error = "已取消执行", updatedAt = System.currentTimeMillis()))
                }
                throw cancel
            } catch (e: Exception) {
                val cur = ticketsFlow.value.firstOrNull { it.id == initial.id } ?: initial
                upsert(cur.copy(stage = TicketStage.BLOCKED_FAILED, error = e.message ?: "工单执行失败", updatedAt = System.currentTimeMillis()))
                host.notify("工单阻塞：${cur.title}")
            } finally {
                if (runningJobs[initial.id] === coroutineContext[Job]) {
                    runningJobs.remove(initial.id)
                    stopRequested.remove(initial.id)
                }
                if (shouldAutoReview && epoch == generation) pendingReviews += initial.id
                drainQueue()
            }
        }
        runningJobs[initial.id] = job
        job.invokeOnCompletion { registry.release(owner) }
        job.start()
    }

    internal suspend fun awaitWorker(ticketId: String) { runningJobs[ticketId]?.join() }

    private fun checkWorkerMayRun(ticketId: String) {
        if (ticketId in stopRequested || ticketsFlow.value.none { it.id == ticketId && !it.cancelled } || schedulingPaused || !host.snapshot.value.ready || environment != host.environment) throw CancellationException("工单已停止")
    }

    private fun buildWorkerPrompt(ticket: WorkTicket): String = buildString {
        appendLine("你正在作为 $APP_NAME「${roleDisplayName(ticket.role)}」执行独立工单：${ticket.title}")
        if (ticket.isolated && ticket.branch != null) {
            appendLine("你运行在隔离的 Git Worktree 分支 `${ticket.branch}` 中，可放心完成修改与验证，但不要自行切换主分支或推送远程。")
        }
        for (id in ticket.dependsOnTicketIds) {
            val dep = ticketsFlow.value.firstOrNull { it.id == id } ?: continue
            appendLine("前置工单「${dep.title}」已完成，阶段为${dep.stage.label}。")
            if (dep.summary.isNotBlank()) appendLine("前置工单摘要：${dep.summary}")
            if (dep.filesChanged.isNotEmpty()) appendLine("前置涉及文件：${dep.filesChanged.take(12).joinToString("、")}")
        }
        appendLine("完成任务并验证，简述改动、验证结果和未解决的问题。")
        appendLine()
        append(ticket.task)
    }

    @Immutable
    private data class DiffSnapshot(val diff: String, val files: List<String>, val added: Int, val removed: Int, val warning: String?, val previewId: String? = null)

    private suspend fun captureDiff(ticket: WorkTicket): DiffSnapshot {
        return try {
            check(host.hubAvailable) { "运行环境未连接" }
            val res = host.hubRequest(if (ticket.isolated) "worktree/diff" else "workspace/diff", worktreeParams(ticket), timeoutMs = 100_000)
            DiffSnapshot(
                diff = res.optString("diff"),
                files = res.arr("files").strings(),
                added = res.optInt("added"),
                removed = res.optInt("removed"),
                warning = res.str("warning"),
                previewId = res.str("previewId"),
            )
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            DiffSnapshot(ticket.diffText, ticket.filesChanged, ticket.addedLines, ticket.removedLines,
                "变更读取失败：${error.message ?: error.javaClass.simpleName}。请在工作区核对后再合并。")
        }
    }

    suspend fun refreshTicketDiff(ticketId: String): WorkTicket? {
        val cur = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return null
        if (cur.deliveryPending || !cur.active || ticketId in busyTicketsFlow.value) return cur
        val epoch = generation
        val diffInfo = captureDiff(cur)
        if (epoch != generation || environment != host.environment) return null
        val latest = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return null
        if (ticketId in busyTicketsFlow.value || latest.revision != cur.revision) return latest
        val changed = cur.isolated && (diffInfo.previewId == null || diffInfo.previewId != cur.previewId)
        val next = latest.copy(
            previewId = diffInfo.previewId,
            verification = if (changed) latest.verification?.invalidate() else latest.verification,
            reviewStatus = if (changed) null else latest.reviewStatus,
            reviewSummary = if (changed) null else latest.reviewSummary,
            diffText = diffInfo.diff,
            diffWarning = diffInfo.warning,
            filesChanged = diffInfo.files,
            addedLines = diffInfo.added,
            removedLines = diffInfo.removed,
            updatedAt = System.currentTimeMillis(),
        )
        upsert(next)
        return next
    }

    private suspend fun ticketOperation(
        ticketId: String,
        label: String,
        action: suspend (WorkTicket) -> Pair<Boolean, String>,
    ): Pair<Boolean, String> = scope.async {
        val epoch = generation
        val cur = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return@async false to "工单不存在"
        if (environment != host.environment) return@async false to "运行环境已切换"
        if (ticketId in busyTicketsFlow.value) return@async false to "工单正在处理，请稍后重试"
        val handle = Any()
        activeOperations[ticketId] = handle
        busyTicketsFlow.value += ticketId
        try {
            action(cur).also { checkOwner(cur, epoch) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            if (epoch != generation || environment != host.environment) return@async false to "运行环境已变化"
            val message = "${label}失败：${e.message ?: "未知错误"}"
            ticketsFlow.value.firstOrNull { it.id == ticketId }?.let {
                upsert(it.copy(error = message, updatedAt = System.currentTimeMillis()))
            }
            host.notify(message)
            false to message
        } finally {
            if (activeOperations[ticketId] === handle) {
                activeOperations.remove(ticketId)
                busyTicketsFlow.value -= ticketId
                drainQueue()
            }
        }
    }.await()

    private fun checkOwner(ticket: WorkTicket, epoch: Long) {
        check(epoch == generation && ticket.ownerEnv == environment && environment == host.environment) {
            "运行环境已变化"
        }
    }

    private fun checkReviewReady(cur: WorkTicket) {
        check(!cur.cancelled && cur.id !in stopRequested) { "工单已取消" }
        check(cur.stage == TicketStage.AWAITING_REVIEW) { "工单尚未完成" }
        check(cur.reviewStatus != WorkTicket.REVIEW_RUNNING && cur.id !in reviewJobs) { "请先等待审查结束" }
        check(cur.id !in runningJobs && cur.childConversation?.let { host.state(it)?.running } != true) { "工单会话仍在执行，请先停止" }
        check(!cur.deliveryPending) { "请先核对上次合并结果" }
    }

    private fun worktreeParams(ticket: WorkTicket) = jsonOf(
        "repoRoot" to ticket.repoRoot, "worktreePath" to ticket.worktreePath, "cwd" to ticket.targetCwd,
        "branch" to ticket.branch, "baseBranch" to ticket.baseBranch, "baseCommit" to ticket.baseCommit,
        "requiredHead" to ticket.repair?.head,
        "regression" to ticket.repair?.regression?.toJson(),
        "previewId" to ticket.previewId, "commitMessage" to "$APP_NAME ${ticket.id} · ${ticket.title}",
    )

    suspend fun verifyTicket(
        ticketId: String, previewId: String, squash: Boolean = true, testFile: String = "",
    ): Pair<Boolean, String> = ticketOperation(ticketId, "验收") { cur ->
        checkReviewReady(cur)
        check(cur.isolated && previewId.isNotBlank() && cur.previewId == previewId) { "请先刷新变更" }
        check(host.snapshot.value.ready && host.hubAvailable) { "运行环境未就绪" }
        val epoch = generation
        fun checkVerificationActive() {
            check(epoch == generation && environment == host.environment &&
                ticketsFlow.value.any { it.id == ticketId && it.stage == TicketStage.AWAITING_REVIEW && !it.cancelled }) {
                "验收已取消或运行环境已变化"
            }
        }
        val file = testFile.trim()
        if (file.isNotEmpty()) check(cur.repoCwd in host.settingsState.value.trustedProjects) { "请先确认信任此项目" }
        val checking = cur.copy(verification = cur.verification?.invalidate(), error = null)
        if (cur.repair != null) {
            check(cur.ruleFile == cur.repair.file && cur.baseCommit == cur.repair.head && squash) { "维护授权与验收范围不一致" }
            host.checkDelivery(cur)
        }
        check(cur.ruleFile.isEmpty() || file.isEmpty()) { "维护工单必须执行原检查规则" }
        check(upsert(checking).await()) { "无法保存验收状态" }
        checkVerificationActive()
        val result = host.hubRequest("worktree/verify", worktreeParams(cur)
            .put("testFile", file).put("ruleFile", cur.ruleFile).put("squash", squash), timeoutMs = 210_000)
        checkVerificationActive()
        val report = TicketVerification.fromJson(result)
        if (cur.repair != null) {
            check(report.targetHead == cur.repair.head) { "维护目标提交已变化，请重新巡检" }
            host.checkDelivery(cur)
        }
        check(report.previewId == previewId && report.squash == squash && report.testFile == file &&
            report.ruleFile == cur.ruleFile && report.regression == cur.repair?.regression) { "验收内容不匹配，请刷新变更" }
        check(file.isEmpty() || cur.repoCwd in host.settingsState.value.trustedProjects) { "项目信任已撤销" }
        val ok = result.optBoolean("ok") && report.matches(previewId, squash, file)
        val message = if (ok || !result.optBoolean("ok")) report.message else "缺少有效测试报告，请重新验收"
        check(upsert(checking.copy(verification = if (ok) report else report.invalidate(),
            error = message.takeUnless { ok }, updatedAt = System.currentTimeMillis())).await()) { "无法保存验收报告" }
        checkVerificationActive()
        ok to message
    }

    private fun deliveryParams(cur: WorkTicket): JSONObject {
        val report = checkNotNull(cur.verification) { "请先验收工单" }
        return worktreeParams(cur).put("testFile", report.testFile).put("ruleFile", report.ruleFile)
            .put("squash", report.squash).put("verificationId", report.verificationId)
    }

    suspend fun mergeTicket(ticketId: String, squash: Boolean = true, verificationId: String? = null): Pair<Boolean, String> =
        ticketOperation(ticketId, "合并") { cur ->
            checkReviewReady(cur)
            if (!cur.isolated) {
                check(cur.repair == null && cur.ruleFile.isEmpty()) { "维护工单必须隔离验收" }
                check(!cur.wantWorktree) { "该工单未完成隔离，不能标记为合并成功" }
                if (!upsert(cur.copy(stage = TicketStage.MERGED, error = null, updatedAt = System.currentTimeMillis())).await()) {
                    upsert(cur.copy(error = "无法保存归档结果"))
                    return@ticketOperation false to "无法保存归档结果"
                }
                host.notify("工单已完成 · ${cur.title}")
                return@ticketOperation true to "已确认当前目录的修改并归档"
            }
            check(host.snapshot.value.ready && host.hubAvailable) { "运行环境未就绪" }
            val report = checkNotNull(cur.verification) { "请先验收工单" }
            check((cur.repair == null || report.targetHead == cur.repair.head && report.ruleFile == cur.repair.file) &&
                report.regression == cur.repair?.regression &&
                report.ruleFile == cur.ruleFile && report.matches(cur.previewId, squash, report.testFile) && verificationId == report.verificationId) {
                "验收记录已失效，请重新验收"
            }
            check(report.manual || cur.repoCwd in host.settingsState.value.trustedProjects) { "项目信任已撤销" }
            host.checkDelivery(cur)
            val epoch = generation
            val pending = cur.copy(deliveryPending = true, error = null, updatedAt = System.currentTimeMillis())
            // Persist the exact operation before making a request with side effects.
            if (!upsert(pending).await()) {
                upsert(cur.copy(error = "未能保存合并请求，已停止"))
                return@ticketOperation false to "未能保存合并请求，已停止"
            }
            if (epoch != generation || ticketsFlow.value.none { it.id == ticketId && !it.cancelled && it.deliveryPending } ||
                runCatching { host.checkDelivery(cur) }.isFailure || cur.ownerEnv != environment || environment != host.environment || !host.snapshot.value.ready ||
                !report.manual && cur.repoCwd !in host.settingsState.value.trustedProjects) {
                val reason = "工单已取消或授权已变化"
                upsert(cur.copy(verification = report.invalidate(), error = reason)).await()
                return@ticketOperation false to reason
            }
            val result = try {
                host.hubRequest("worktree/merge", deliveryParams(cur), timeoutMs = 240_000)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Even if the merge succeeded the response may have been lost.
                if (epoch != generation) return@ticketOperation false to "运行环境已变化，请核对合并结果"
                return@ticketOperation inspectPending(pending)
            }
            if (epoch != generation) return@ticketOperation false to "运行环境已变化，请核对合并结果"
            applyDelivery(pending, result)
        }

    suspend fun inspectTicket(ticketId: String): Pair<Boolean, String> = ticketOperation(ticketId, "核对合并") {
        check(it.deliveryPending) { "没有待核对的合并" }
        inspectPending(it)
    }

    private suspend fun inspectPending(cur: WorkTicket): Pair<Boolean, String> {
        val epoch = generation
        val response = host.hubRequest("worktree/inspect", deliveryParams(cur), timeoutMs = 30_000)
        if (epoch != generation) return false to "运行环境已变化，请重新核对"
        return applyDelivery(cur, response)
    }

    private suspend fun applyDelivery(cur: WorkTicket, result: JSONObject): Pair<Boolean, String> {
        val delivered = result.str("deliveredCommit")?.takeIf { it.isNotBlank() }
        val ok = result.optBoolean("ok") && delivered != null
        val unknown = !ok && result.str("state") !in setOf("ready", "stale")
        val message = when {
            unknown -> "合并结果待核对，已保留工单和隔离目录"
            ok -> result.optString("message", "合并成功")
            else -> result.optString("message", "合并失败，请重新验收")
        }
        if (ok) {
            if (cur.targetCwd != cur.repoCwd) host.untrust(cur.targetCwd)
            val cleanupPending = result.optBoolean("cleanupPending")
            val saved = upsert(cur.copy(stage = TicketStage.MERGED, cleanupPending = cleanupPending, deliveredCommit = delivered,
                deliveryPending = false, error = message.takeIf { cleanupPending }, updatedAt = System.currentTimeMillis())).await()
            if (!saved) {
                val warning = "已收到交付回执，保存失败，请核对合并结果"
                upsert(cur.copy(deliveryPending = true, error = warning))
                host.notify(warning)
                return false to warning
            }
        } else {
            upsert(cur.copy(error = message, deliveryPending = unknown,
                verification = if (unknown) cur.verification else cur.verification?.invalidate(),
                updatedAt = System.currentTimeMillis()))
        }
        host.notify(message)
        return ok to message
    }

    private suspend fun discardWorktree(ticket: WorkTicket) {
        if (!ticket.isolated) return
        check(host.snapshot.value.ready && host.hubAvailable) { "请先启动运行环境，再清理隔离目录" }
        val res = host.hubRequest(
            "worktree/discard",
            jsonOf("repoRoot" to ticket.repoRoot, "worktreePath" to ticket.worktreePath, "branch" to ticket.branch),
            timeoutMs = 120_000,
        )
        check(res.optBoolean("ok")) { res.str("message") ?: "隔离目录清理失败，已保留工单记录" }
    }

    suspend fun discardTicket(ticketId: String): Pair<Boolean, String> = ticketOperation(ticketId, "丢弃") {
        check(it.active && !it.deliveryPending) { "请先核对合并结果" }
        val epoch = generation
        stopBranch(ticketId)
        checkOwner(it, epoch)
        val cur = ticketsFlow.value.first { it.id == ticketId }
        discardWorktree(cur)
        checkOwner(cur, epoch)
        if (cur.isolated && cur.targetCwd != cur.repoCwd) host.untrust(cur.targetCwd)
        check(upsert(cur.copy(stage = TicketStage.DISCARDED, cleanupPending = false, error = null, updatedAt = System.currentTimeMillis())).await()) { "无法保存清理结果" }
        host.notify("已丢弃工单：${cur.title}")
        true to "已丢弃工单"
    }

    fun retryTicket(ticketId: String, followUp: String? = null) {
        val cur = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return
        if (cur.id in runningJobs || cur.id in stopRequested || cur.id in busyTicketsFlow.value ||
            cur.deliveryPending || cur.stage != TicketStage.BLOCKED_FAILED) return
        if (cur.childConversation?.let { host.state(it)?.running } == true) {
            host.notify("工单会话仍在执行，请先停止后重试")
            return
        }
        if (!host.snapshot.value.ready) {
            host.notify("请先启动运行环境，再重试工单")
            return
        }
        val nextFollowUp = followUp ?: cur.pendingFollowUp
        if (nextFollowUp != null) pendingPrompts[ticketId] = nextFollowUp else pendingPrompts.remove(ticketId)
        upsert(cur.copy(stage = TicketStage.QUEUED, cancelled = false, error = null, previewId = null, verification = cur.verification?.invalidate(), pendingFollowUp = nextFollowUp, updatedAt = System.currentTimeMillis()), retry = true)
        drainQueue()
    }

    /** 在待验收或失败工单的原 Worktree 与原会话中追加修改指令，形成「审查 → 返工 → 验收」闭环。 */
    fun reviseTicket(ticketId: String, feedback: String): Pair<Boolean, String> {
        val clean = feedback.trim()
        if (clean.isEmpty()) return false to "请输入返工要求"
        val cur = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return false to "工单不存在"
        if (cur.deliveryPending || cur.stage !in setOf(TicketStage.AWAITING_REVIEW, TicketStage.BLOCKED_FAILED)) {
            return false to "当前工单状态不支持发起返工"
        }
        if (cur.id in runningJobs || cur.id in stopRequested || cur.id in busyTicketsFlow.value || cur.reviewStatus == WorkTicket.REVIEW_RUNNING) {
            return false to "工单正在处理中，请稍后重试"
        }
        if (cur.childConversation?.let { host.state(it)?.running } == true) {
            return false to "工单会话仍在执行，请先停止"
        }
        if (!host.snapshot.value.ready) {
            return false to "请先启动运行环境，再发起返工"
        }
        val prompt = buildString {
            appendLine("请基于你在当前工单中的既有改动继续修改并重新验证，不要回退无关改动。")
            appendLine("本次返工要求：")
            appendLine(clean)
            appendLine()
            append("完成后请简要总结本次修复了什么以及验证结果。")
        }
        pendingPrompts[ticketId] = prompt
        upsert(
            cur.copy(
                stage = TicketStage.QUEUED,
                cancelled = false,
                error = null,
                previewId = null,
                verification = cur.verification?.invalidate(),
                reviewStatus = null,
                reviewSummary = null,
                pendingFollowUp = prompt,
                updatedAt = System.currentTimeMillis(),
            ),
            retry = true,
        )
        host.notify("已安排工单返工：${cur.title}")
        drainQueue()
        return true to "已重新派发工单返工"
    }

    /** 启动「代码审查」角色 Agent 对待验收工单的真实 Diff 执行交叉审查。 */
    fun launchReviewJob(ticketId: String): Job? {
        val cur = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return null
        if (cur.cancelled || cur.deliveryPending || cur.stage != TicketStage.AWAITING_REVIEW || ticketId in reviewJobs || ticketId in busyTicketsFlow.value) return null
        if (!host.snapshot.value.ready || !registry.acquire("review:$ticketId", limit)) return null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            runReviewInternal(ticketId)
        }
        reviewJobs[ticketId] = job
        job.invokeOnCompletion { registry.release("review:$ticketId") }
        job.start()
        return job
    }

    suspend fun reviewTicket(ticketId: String): Pair<Boolean, String> {
        val cur = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return false to "工单不存在"
        if (cur.cancelled || cur.stage != TicketStage.AWAITING_REVIEW) return false to "仅待验收工单可发起代码审查"
        if (cur.deliveryPending || ticketId in busyTicketsFlow.value || ticketId in reviewJobs || cur.reviewStatus == WorkTicket.REVIEW_RUNNING) return false to "正在审查中，请稍候"
        if (!host.snapshot.value.ready) return false to "请先启动运行环境，再发起代码审查"
        if (!registry.acquire("review:$ticketId", limit)) {
            host.notify("执行槽位已满，请稍后审查")
            return false to "执行槽位已满"
        }
        val result = scope.async(start = CoroutineStart.LAZY) {
            runReviewInternal(ticketId)
        }
        reviewJobs[ticketId] = result
        result.invokeOnCompletion { registry.release("review:$ticketId") }
        result.start()
        return result.await()
    }

    private suspend fun runReviewInternal(ticketId: String): Pair<Boolean, String> {
        val initial = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return false to "工单不存在"
        try {
            val st = host.settingsState.value
            val route = st.roleRoutes[RoleRouteConfig.ROLE_REVIEWER] ?: RoleRouteConfig(engineId = "codex")
            val engine = EngineKind.of(route.engineId)
            check(host.isInstalled(route.engineId)) { "审查 Agent 不可用，请先安装或更换角色" }
            val desiredRouteKey = "${route.engineId}|${route.providerId.orEmpty()}|${route.model.orEmpty()}"
            if (engine.isClaudeFamily) {
                check(initial.repoCwd in st.trustedProjects) { "请先确认信任此项目，再使用 Claude 代码审查" }
                if (initial.isolated) host.trust(initial.targetCwd)
            }
            var ticket = initial
            if (ticket.diffText.isBlank() || ticket.isolated) {
                ticket = refreshTicketDiff(ticketId) ?: ticket
            }
            check(upsert(ticket.copy(reviewStatus = WorkTicket.REVIEW_RUNNING, reviewSummary = "正在由 ${engine.label} 执行代码审查…", updatedAt = System.currentTimeMillis())).await()) { "无法保存审查状态" }
            val reusableReviewer = ticket.reviewerConversation?.takeIf { existing ->
                existing.engine.id == route.engineId &&
                    (ticket.reviewerRouteKey == null || ticket.reviewerRouteKey == desiredRouteKey)
            }
            val reviewerKey = reusableReviewer ?: run {
                val created = host.create(
                    engine = engine,
                    cwd = ticket.targetCwd,
                    options = readOnlyCreateOptions(engine, route, ticket.parentConversation),
                )
                host.title(created, "[代码审查] ${ticket.title}")
                ticketsFlow.value.firstOrNull { it.id == ticketId }?.let {
                    check(upsert(it.copy(reviewerConversation = created, reviewerRouteKey = desiredRouteKey, updatedAt = System.currentTimeMillis())).await()) { "无法保存审查会话" }
                }
                created
            }
            route.effort?.let { eff -> runCatching { host.setEffort(reviewerKey, eff) } }
            checkWorkerMayRun(ticketId)
            val reply = host.execute(reviewerKey, buildReviewerPrompt(ticket), "审查", ticket.targetCwd) {
                checkWorkerMayRun(ticketId)
            }
            val (verdict, summary) = parseReviewVerdict(reply)
            val latest = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return true to summary
            if (latest.stage == TicketStage.AWAITING_REVIEW && latest.previewId == ticket.previewId) {
                upsert(
                    latest.copy(
                        reviewStatus = verdict,
                        reviewSummary = summary,
                        reviewerConversation = reviewerKey,
                        reviewerRouteKey = desiredRouteKey,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                val notice = when (verdict) {
                    WorkTicket.REVIEW_APPROVED -> "审查通过：${latest.title}"
                    WorkTicket.REVIEW_CHANGES_REQUESTED -> "审查建议返工：${latest.title}"
                    else -> "审查完成：${latest.title}"
                }
                host.notify(notice)
            }
            return true to summary
        } catch (cancel: CancellationException) {
            ticketsFlow.value.firstOrNull { it.id == ticketId }?.let { cur ->
                if (cur.reviewStatus == WorkTicket.REVIEW_RUNNING) {
                    upsert(cur.copy(reviewStatus = WorkTicket.REVIEW_FAILED, reviewSummary = "已取消代码审查", updatedAt = System.currentTimeMillis()))
                }
            }
            throw cancel
        } catch (e: Exception) {
            val msg = e.message ?: "代码审查失败"
            ticketsFlow.value.firstOrNull { it.id == ticketId }?.let { cur ->
                upsert(cur.copy(reviewStatus = WorkTicket.REVIEW_FAILED, reviewSummary = msg, updatedAt = System.currentTimeMillis()))
            }
            host.notify("代码审查失败：$msg")
            return false to msg
        } finally {
            if (reviewJobs[ticketId] === kotlin.coroutines.coroutineContext[Job]) {
                reviewJobs.remove(ticketId)
                drainQueue()
            }
        }
    }

    private fun buildReviewerPrompt(ticket: WorkTicket): String = buildString {
        appendLine("你是 $APP_NAME Super-Agent 的「代码审查」工程师，请对以下工单改动进行严格但务实的交叉审查，切勿修改工作区文件。")
        appendLine("工单标题：${ticket.title}")
        appendLine("原始任务：${ticket.task}")
        if (ticket.summary.isNotBlank()) appendLine("实现摘要：${ticket.summary}")
        if (ticket.filesChanged.isNotEmpty()) {
            appendLine("改动文件 +${ticket.addedLines} / -${ticket.removedLines} · ${ticket.filesChanged.joinToString("、")}")
        }
        ticket.diffWarning?.takeIf { it.isNotBlank() }?.let { appendLine("变更采集提示：$it") }
        val diff = ticket.diffText.trim()
        if (diff.isNotEmpty()) {
            appendLine()
            appendLine("Git Diff：")
            appendLine("```diff")
            appendLine(diff.take(24_000))
            if (diff.length > 24_000) appendLine("差异已截断，共 ${diff.length} 个字符。需要时可在当前目录以只读方式查看文件")
            appendLine("```")
        } else {
            appendLine("当前未采集到 Diff 文本，请在工作目录 `${ticket.targetCwd}` 中只读检查改动并核对是否完成任务目标。")
        }
        appendLine()
        appendLine("请按以下格式输出审查结论：")
        appendLine("第一行固定输出：VERDICT: APPROVE 或 VERDICT: CHANGES_REQUESTED 或 VERDICT: COMMENT")
        appendLine("分条简述结论、缺陷、遗漏的边界情况和修改建议。")
    }

    /** 保留尚有隔离目录待核对的工单。 */
    suspend fun clearFinishedTickets(): Pair<Int, Int> {
        val finished = ticketsFlow.value.filter { !it.active && !it.cleanupPending }
        var removed = 0
        var failed = 0
        for (ticket in finished) {
            val (ok, _) = removeTicket(ticket.id)
            if (ok) removed++ else failed++
        }
        if (removed > 0) host.notify("已清理 $removed 条已完结工单")
        return removed to failed
    }

    private suspend fun stopBranch(ticketId: String) {
        val branch = linkedSetOf(ticketId)
        do {
            val previous = branch.size
            ticketsFlow.value.filter { it.dependsOnTicketIds.any(branch::contains) }
                .forEach { branch += it.id }
        } while (branch.size != previous)
        // Fence the entire branch before the first suspension. A slot can free up during interrupt.
        stopRequested += branch
        pendingReviews.removeAll(branch)
        val active = ticketsFlow.value.filter { it.id in branch && it.active }
        val saves = active.map { upsert(it.stopped()) }
        try {
            val failures = active.asReversed().mapNotNull { runCatching { stopWorker(it.id) }.exceptionOrNull() }
            failures.firstOrNull()?.let { throw it }
            check(saves.map { it.await() }.all { it }) { "取消状态未能保存，请核对工单" }
            check(ticketsFlow.value.none { it.id in branch && it.deliveryPending }) { "仍有合并结果待核对" }
        } finally {
            stopRequested.removeAll(branch)
        }
    }

    private suspend fun stopWorker(ticketId: String) {
        pendingPrompts.remove(ticketId)
        pendingReviews.remove(ticketId)
        stopRequested += ticketId
        reviewJobs.remove(ticketId)?.let { rJob ->
            ticketsFlow.value.firstOrNull { it.id == ticketId }?.reviewerConversation?.let { rKey ->
                runCatching { host.interrupt(rKey) }
            }
            rJob.cancel()
        }
        try {
            val stopped = withTimeoutOrNull(110_000) {
                val job = runningJobs[ticketId]
                val waitStart = System.currentTimeMillis()
                // 若子会话已运行则先中断并等待确认；若仍处于前置准备阶段或子会话未在运行则短等后直接取消协程，避免卡死 110 秒。
                while (job?.isActive == true) {
                    val child = ticketsFlow.value.firstOrNull { it.id == ticketId }?.childConversation
                    if (child != null && host.state(child)?.running == true) {
                        interruptAndWait(child)
                        job.cancelAndJoin()
                    } else if (System.currentTimeMillis() - waitStart >= 1_500) {
                        job.cancelAndJoin()
                    } else {
                        delay(100)
                    }
                }
                val cur = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: return@withTimeoutOrNull true
                cur.childConversation?.let { child ->
                    val state = host.state(child)
                    // 重启后未打开或已删除的子会话不会处于运行态，允许直接继续丢弃/清除，避免变成不可删除的僵尸工单
                    if (state != null && state.loaded && state.running) {
                        interruptAndWait(child)
                    } else if (state?.running == true) {
                        runCatching { host.interrupt(child) }
                    }
                }
                if (cur.stage in setOf(TicketStage.WORKING, TicketStage.QUEUED, TicketStage.AWAITING_ANSWER)) {
                    upsert(cur.copy(stage = TicketStage.BLOCKED_FAILED, error = "已由用户中断", updatedAt = System.currentTimeMillis()))
                }
                true
            }
            check(stopped == true) { "尚未确认工单停止，已保留目录，请检查会话后重试" }
        } finally {
            if (ticketId !in runningJobs) stopRequested.remove(ticketId)
        }
    }

    private suspend fun interruptAndWait(child: ConversationKey) {
        check(host.snapshot.value.ready) { "运行环境已断开，无法确认工单停止" }
        host.interrupt(child)
        val stopped = withTimeoutOrNull(15_000) {
            host.conversations.first { states -> states[child]?.let { it.loaded && !it.running } == true }
        }
        check(stopped != null && host.snapshot.value.ready) { "尚未收到工单停止结果，已保留目录" }
    }

    suspend fun cancelTicket(ticketId: String): Pair<Boolean, String> = ticketOperation(ticketId, "中断") {
        stopBranch(ticketId)
        true to "已停止工单和下游任务"
    }

    suspend fun removeTicket(ticketId: String): Pair<Boolean, String> = ticketOperation(ticketId, "清除记录") { cur ->
        check(host.snapshot.value.ready && host.hubAvailable) { "请先启动运行环境，再清除工单记录" }
        check(!cur.deliveryPending) { "请先核对合并结果" }
        val epoch = generation
        val dependents = ticketsFlow.value.filter { it.active && ticketId in it.dependsOnTicketIds }
        // Only a committed, satisfied edge may be retired. A successful parent alone
        // never establishes FAILURE, and manual approval never establishes VERIFIED.
        check(dependents.isEmpty() || cur.stage == TicketStage.MERGED && cur.revision == persistedRevisions[ticketId] &&
            dependents.none { it.waitsFor(cur) || it.dependencyGate != DependencyGate.DEFAULT ||
                it.id in busyTicketsFlow.value || it.deliveryPending }) {
            "仍有下游工单依赖此记录，请先处理下游工单"
        }
        if (cur.active || cur.cleanupPending) {
            stopWorker(ticketId)
            checkOwner(cur, epoch)
            val latest = ticketsFlow.value.firstOrNull { it.id == ticketId } ?: cur
            discardWorktree(latest)
            checkOwner(cur, epoch)
            if (latest.isolated && latest.targetCwd != latest.repoCwd) host.untrust(latest.targetCwd)
        }
        // 先保存依赖解除结果，再移除前置工单。
        for (child in dependents) {
            checkOwner(cur, epoch)
            val latest = ticketsFlow.value.firstOrNull { it.id == child.id && it.active } ?: continue
            check(latest.revision == child.revision && latest.id !in busyTicketsFlow.value && !latest.waitsFor(cur)) {
                "下游工单已变化，请重新清理"
            }
            val remaining = latest.dependsOnTicketIds - ticketId
            check(upsert(latest.copy(dependsOnTicketIds = remaining, updatedAt = System.currentTimeMillis()))
                .await()) { "无法保存下游依赖，已保留前置工单" }
        }
        ticketPersistence.withLock {
            checkOwner(cur, epoch)
            val revision = persistedRevisions[ticketId] ?: 0L
            val removed = host.hubRequest("tickets/delete", jsonOf("env" to environment, "ticketId" to ticketId, "revision" to revision), timeoutMs = 10_000)
            checkOwner(cur, epoch)
            check(removed.optBoolean("ok")) { "工单删除未确认" }
            persistedRevisions.remove(ticketId)
            deletedTicketIds += ticketId
        }
        ticketsFlow.value = ticketsFlow.value.filterNot { it.id == ticketId }
        true to "已清除工单记录"
    }

    // In-flight delivery must keep the original receipt key until inspection resolves it.
    private fun WorkTicket.stopped() = copy(
        cancelled = true,
        stage = if (deliveryPending) stage else TicketStage.BLOCKED_FAILED,
        verification = if (deliveryPending) verification else verification?.invalidate(),
        error = if (deliveryPending) "合并结果待核对" else "已取消执行",
        updatedAt = System.currentTimeMillis(),
    )

    private fun upsert(ticket: WorkTicket, retry: Boolean = false): Deferred<Boolean> {
        admittedRepairs.remove(ticket.id)
        if (ticket.id in deletedTicketIds || ticket.ownerEnv?.let { it != environment } == true) return CompletableDeferred(false)
        val previous = ticketsFlow.value.firstOrNull { it.id == ticket.id }
        // A late prepare can still supply worktree ownership, but cannot revive a stopped task.
        val guarded = if (previous?.cancelled == true && !ticket.cancelled && ticket.active && !retry) ticket.stopped() else ticket
        // A running worker holds an older snapshot. Never reattach parents retired during its turn.
        val next = guarded.copy(
            revision = (previous?.revision ?: 0) + 1,
            dependsOnTicketIds = if (previous != null && ticket.revision < previous.revision)
                previous.dependsOnTicketIds else ticket.dependsOnTicketIds,
        )
        ticketsFlow.value = (ticketsFlow.value.filterNot { it.id == next.id } + next)
            .sortedWith(compareBy<WorkTicket> { it.stage.priority }.thenByDescending { it.updatedAt })
        val env = environment
        return scope.async(start = CoroutineStart.UNDISPATCHED) {
            try {
                val saved = ticketPersistence.withLock {
                    if (env != environment || next.id in deletedTicketIds) return@withLock false
                    val expected = persistedRevisions[next.id] ?: 0
                    val response = host.hubRequest("tickets/save",
                        jsonOf("env" to env, "ticket" to next.toJson(), "expectedRevision" to expected), timeoutMs = 10_000)
                    check(response.optBoolean("ok") && response.optLong("revision", next.revision) == next.revision) {
                        "工单保存未确认"
                    }
                    if (env != environment) return@withLock false
                    persistedRevisions[next.id] = next.revision
                    true
                }
                if (saved && next.stage in setOf(TicketStage.BLOCKED_FAILED, TicketStage.AWAITING_REVIEW,
                        TicketStage.MERGED, TicketStage.DISCARDED) &&
                    ticketsFlow.value.any { it.stage == TicketStage.QUEUED && next.id in it.dependsOnTicketIds }) {
                    drainQueue()
                }
                saved
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                host.warn("保存工单状态失败", e)
                host.notify("工单状态保存失败 · ${e.message ?: "请检查运行环境"}")
                false
            }
        }
    }
}
