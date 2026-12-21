package com.galiais.agent.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject

internal enum class ReloadAction(val label: String) { Restart("重启"), Tools("重载 MCP 与技能") }

internal data class ReloadRequest(
    val id: String,
    val action: ReloadAction = ReloadAction.Restart,
    val key: ConversationKey? = null,
    val cwd: String? = null,
) {
    init { require(key == null || key.engine.id == id) }
}

internal class ReloadVerificationFailure(detail: String) : IllegalStateException(detail)

internal enum class ReloadPhase { Waiting, Running, Done, Failed }

internal data class ReloadStatus(val request: ReloadRequest, val phase: ReloadPhase, val message: String) {
    val pending get() = phase == ReloadPhase.Waiting || phase == ReloadPhase.Running
}

internal fun ConversationState.blocksAgentReload(): Boolean = running || activeTurnId != null || reverting ||
    queuedSubmissions.isNotEmpty() || backgroundTasks.any { it.status == "running" } || codexGoal.saving ||
    (codexGoal.goal?.status == CodexGoalStatus.ACTIVE && !codexGoal.detached)

/** 主线程持有队列。取得与发送共用的实例锁后再次检查，后台仍忙时退回等待。 */
internal class AgentReloadQueue(
    private val scope: CoroutineScope,
    private val busy: (String) -> Boolean,
    private val withLock: suspend (String, suspend () -> Unit) -> Unit,
    private val execute: suspend (ReloadRequest) -> String?,
    private val notify: (String) -> Unit,
    private val retryDelayMs: Long = 1_000,
) {
    private val jobs = mutableMapOf<String, Job>()
    private val state = MutableStateFlow<Map<String, ReloadStatus>>(emptyMap())
    val statuses = state.asStateFlow()

    fun pendingJob(id: String): Job? = jobs[id]

    fun schedule(request: ReloadRequest) {
        val id = request.id
        val prior = state.value[id]
        if (prior?.pending == true) {
            if (prior.phase != ReloadPhase.Waiting || prior.request.action != ReloadAction.Tools ||
                request.action != ReloadAction.Restart) return
            cancel(id)
        }
        val label = request.action.label
        fun publish(phase: ReloadPhase, message: String) {
            state.update { it + (id to ReloadStatus(request, phase, message)) }
        }
        val waiting = "空闲后$label"
        publish(ReloadPhase.Waiting, waiting)
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (busy(id)) notify(waiting)
                while (true) {
                    while (busy(id)) delay(retryDelayMs)
                    var result: String? = null
                    withLock(id) {
                        currentCoroutineContext().ensureActive()
                        if (!busy(id)) {
                            publish(ReloadPhase.Running, "正在$label")
                            result = execute(request)
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    val message = result
                    if (message != null) {
                        publish(ReloadPhase.Done, message)
                        notify(message)
                        break
                    }
                    publish(ReloadPhase.Waiting, waiting)
                    delay(retryDelayMs)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val detail = error.message?.take(180) ?: "请重试"
                val message = if (error is ReloadVerificationFailure) detail else "${label}失败 · $detail"
                publish(ReloadPhase.Failed, message)
                notify(message)
            } finally {
                if (jobs[id] === currentCoroutineContext()[Job]) {
                    jobs.remove(id)
                    if (state.value[id]?.pending == true) state.update { it - id }
                }
            }
        }
        jobs[id] = task
        task.start()
    }

    fun cancel(id: String) {
        if (state.value[id]?.phase == ReloadPhase.Running) return
        jobs.remove(id)?.cancel()
        state.update { it - id }
    }

    fun clear() {
        val old = jobs.values.toList()
        jobs.clear()
        old.forEach { it.cancel() }
        state.value = emptyMap()
    }
}

internal data class RevisionScope(
    val startup: String,
    val tools: String,
    val newerConfig: Boolean,
    val newerSkills: Boolean,
)

internal data class AgentRevision(
    val configuration: String,
    val skills: String,
    val mcp: String,
    val newerConfig: Boolean = false,
    val newerSkills: Boolean = false,
    val configuredServers: Set<String> = emptySet(),
    val generation: String? = null,
    val global: RevisionScope? = null,
    val project: RevisionScope? = null,
) {
    fun sameFiles(other: AgentRevision) = configuration == other.configuration && mcp == other.mcp && skills == other.skills

    companion object {
        fun fromJson(value: JSONObject): AgentRevision {
            fun scope(name: String) = value.obj(name)?.let {
                RevisionScope(it.getString("startup"), it.getString("tools"), it.optBoolean("newerConfig"), it.optBoolean("newerSkills"))
            }
            return AgentRevision(
                value.getString("startup"), value.getString("skills"), value.getString("mcp"),
                value.optBoolean("newerConfig"), value.optBoolean("newerSkills"), value.arr("servers").strings().toSet(),
                value.cleanStr("generation"), scope("global"), scope("project"),
            )
        }
    }
}

internal data class ReloadHint(val configuration: Boolean, val tools: Boolean) {
    val changed get() = configuration || tools
}

internal data class AgentRevisionState(val revision: AgentRevision, val hint: ReloadHint) {
    fun observed(next: AgentRevision) = AgentRevisionState(next, ReloadHint(
        hint.configuration || revision.configuration != next.configuration,
        hint.tools || revision.mcp != next.mcp || revision.skills != next.skills,
    ))

    fun applied(action: ReloadAction) = copy(hint = ReloadHint(action == ReloadAction.Tools && hint.configuration, false))

    companion object {
        fun initial(revision: AgentRevision) = AgentRevisionState(revision, ReloadHint(revision.newerConfig, revision.newerSkills))
    }
}

/** 仅保留用户处理过的摘要。连接恢复后按进程代次核对，全局配置与项目配置分开处理。 */
internal class AgentReloadNotices {
    private data class Response(
        val generation: String,
        val ignoredStartup: String? = null,
        val ignoredTools: String? = null,
        val loadedTools: String? = null,
    )
    private val responses = linkedMapOf<Pair<String, String?>, Response>()

    fun forget(id: String) {
        responses.keys.removeAll { it.first == id }
    }

    private fun AgentRevision.scopes(key: Pair<String, String?>, visit: (Pair<String, String?>, RevisionScope, Response) -> Unit) {
        val process = generation ?: return
        fun visitScope(target: Pair<String, String?>, scope: RevisionScope) {
            val previous = responses[target]?.takeIf { it.generation == process }
            visit(target, scope, previous ?: Response(process))
        }
        global?.let { visitScope(key.first to null, it) }
        if (!key.second.isNullOrBlank()) project?.let { visitScope(key, it) }
    }

    fun observe(key: Pair<String, String?>, value: AgentRevision, previous: AgentRevisionState?): AgentRevisionState {
        if (value.generation == null || value.global == null) {
            return previous?.observed(value) ?: AgentRevisionState.initial(value)
        }
        var configuration = false
        var tools = false
        value.scopes(key) { target, scope, response ->
            if (scope.newerConfig && response.ignoredStartup != scope.startup) configuration = true
            val pending = response.loadedTools?.let { it != scope.tools } ?: scope.newerSkills
            if (pending && response.ignoredTools != scope.tools) tools = true
            // A later edit may restore a previously dismissed value.
            if (response.ignoredStartup != null && response.ignoredStartup != scope.startup ||
                response.ignoredTools != null && response.ignoredTools != scope.tools) {
                remember(target, response.copy(
                    ignoredStartup = response.ignoredStartup?.takeIf { it == scope.startup },
                    ignoredTools = response.ignoredTools?.takeIf { it == scope.tools },
                ))
            }
        }
        return AgentRevisionState(value, ReloadHint(configuration, tools))
    }

    private fun remember(key: Pair<String, String?>, response: Response) {
        responses.remove(key)
        if (responses.size >= 128) responses.remove(responses.keys.first())
        responses[key] = response
    }

    fun dismiss(key: Pair<String, String?>, value: AgentRevision) {
        value.scopes(key) { target, scope, response ->
            remember(target, response.copy(ignoredStartup = scope.startup, ignoredTools = scope.tools))
        }
    }

    fun toolsApplied(key: Pair<String, String?>, value: AgentRevision) {
        value.scopes(key) { target, scope, response ->
            remember(target, response.copy(ignoredTools = null, loadedTools = scope.tools))
        }
    }
}

internal fun verifiedMcpSummary(servers: List<McpServerSummary>, expected: Set<String>): String {
    val missing = expected - servers.map { it.name }.toSet()
    check(missing.isEmpty()) { "未发现 MCP 服务 ${missing.take(3).joinToString("、")}，请核对配置后重启" }
    val errors = setOf("failed", "error", "disconnected", "needsauth", "needs-auth", "unauthorized",
        "authenticationrequired", "notloggedin", "cancelled", "starting", "notstarted", "pending")
    val failed = servers.filter { if (!it.enabled) it.name in expected else
        !it.error.isNullOrBlank() || it.status.lowercase() in errors }
    check(failed.isEmpty()) { "MCP 服务不可用 · ${failed.take(3).joinToString("、") { it.name }}" }
    return "已读取 ${servers.size} 个 MCP 服务、${servers.sumOf { it.toolCount }} 个工具"
}
