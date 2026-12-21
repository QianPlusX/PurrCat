package com.galiais.agent.engine

import com.galiais.agent.newId
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal val ConversationRepository.orchestrationEnv: String
    get() {
        val st = settings.state.value
        val mode = runtime.snapshot.value.takeIf { it.ready }?.mode ?: st.effectiveRuntimeMode
        return "$mode/${st.defaultLinuxEnv().id}"
    }

internal class ExecutionJournal(private val repo: ConversationRepository) {
    private val store get() = repo.agentStore

    suspend fun resources(cwd: String, project: String = cwd) = repo.runtime.hubRequest("maintenance/resources",
        jsonOf("cwd" to cwd, "projectCwd" to project), 15_000)

    suspend fun execute(
        key: ConversationKey, role: String, cwd: String, grant: RepairAuthorization? = null,
        id: String = newId(), project: String = cwd, guard: () -> Unit, action: suspend () -> String,
    ): String {
        val env = repo.orchestrationEnv
        val since = System.currentTimeMillis()
        guard()
        val paths = resources(cwd, project)
        guard()
        val scope = if (role == "规划" || role == "审查" || role == BOT_DISCUSSION_ROLE) "read-$id" else paths.getString("scope")
        store.reserve(env, id, role, key, scope, grant, since, paths.getString("project"))
        var status = "notSent"
        try {
            currentCoroutineContext().ensureActive()
            check(repo.runtime.snapshot.value.ready && repo.orchestrationEnv == env) { "运行环境已变化" }
            guard()
            status = "unknown"
            return action().also { status = "done" }
        } finally {
            val until = System.currentTimeMillis()
            withContext(NonCancellable) {
                val usage = when {
                    status == "notSent" -> UsageSettlement(0, 0, false)
                    repo.orchestrationEnv != env || !repo.runtime.snapshot.value.ready -> null
                    else -> runCatching { withTimeoutOrNull(4_000) { usage(key.id, since, until) } }.getOrNull()
                }
                store.settle(env, id, status, usage)
            }
        }
    }

    internal suspend fun usage(session: String, since: Long, until: Long): UsageSettlement {
        val raw = repo.runtime.hubRequest("maintenance/usage",
            jsonOf("sessionId" to session, "since" to since, "until" to until), 4_000)
        val n = raw.getInt("requests")
        return UsageSettlement(raw.getLong("micros").takeIf { n > 0 && raw.getInt("unknown") == 0 },
            n, raw.getBoolean("estimated"))
    }

    suspend fun acknowledge(record: OperationRecord) {
        val env = repo.orchestrationEnv
        check(record.status == "unknown") { "执行状态已变化" }
        val child = ConversationKey(EngineKind.of(record.engine), record.session)
        check(repo.state(child)?.running != true) { "会话仍在运行" }
        val amount = runCatching { usage(record.session, record.started, System.currentTimeMillis()) }.getOrNull()
        check(repo.orchestrationEnv == env && repo.state(child)?.running != true) { "请重新核对会话" }
        store.settle(env, record.id, "acknowledged", amount)
    }
}
