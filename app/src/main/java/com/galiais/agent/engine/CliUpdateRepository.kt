package com.galiais.agent.engine

import androidx.compose.runtime.Immutable

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONObject

@Immutable
data class CliUpdateState(
    val id: String,
    val currentVersion: String,
    val installedVersion: String,
    val latestVersion: String?,
    val phase: String,
    val updateAvailable: Boolean,
    val pendingRestart: Boolean,
    val bundled: Boolean,
    val downloadedBytes: Long,
    val totalBytes: Long?,
    val checkedAt: Long?,
    val error: String?,
    val canRestore: Boolean,
    val speedBytesPerSec: Long = 0L,
    val cachedBytes: Long = 0L,
    val detail: String? = null,
) {
    val missing: Boolean get() = installedVersion.isBlank()
    val working: Boolean get() = phase == "checking" || installing
    val installing: Boolean get() = when (phase) {
        "downloading", "extracting", "verifying", "publishing", "cancelling" -> true
        else -> false
    }
    val label: String get() = when (phase) {
        "checking" -> "正在检查更新"
        "downloading" -> "正在下载"
        "extracting" -> "正在解包"
        "verifying" -> "正在校验"
        "publishing" -> "正在安装"
        "cancelling" -> "正在取消"
        "cancelled" -> "已取消更新"
        "failed" -> "更新失败"
        else -> ""
    }
    companion object {
        fun fromJson(value: JSONObject): CliUpdateState {
            val id = value.getString("id")
            require(id in setOf("codex", "claude", "antigravity")) { "更新返回了未知 CLI" }
            return CliUpdateState(
                id, value.optString("currentVersion"), value.optString("installedVersion"),
                value.str("latestVersion"), value.optString("phase", "idle"),
                value.optBoolean("updateAvailable"), value.optBoolean("pendingRestart"), value.optBoolean("bundled", true),
                value.optLong("downloadedBytes"), value.optLong("totalBytes").takeUnless { value.isNull("totalBytes") },
                value.optLong("checkedAt").takeUnless { value.isNull("checkedAt") }, value.str("error"),
                value.optBoolean("canRestore"),
                value.optLong("speedBytesPerSec", 0L).coerceAtLeast(0L),
                value.optLong("cachedBytes", 0L).coerceAtLeast(0L),
                value.str("detail"),
            )
        }
    }
}

class CliUpdateRepository(private val repo: ConversationRepository) {
    private val runtime get() = repo.runtime
    private val statesFlow = MutableStateFlow<Map<String, CliUpdateState>>(emptyMap())
    val states = statesFlow.asStateFlow()
    private val restartingFlow = MutableStateFlow(false)
    val restarting = restartingFlow.asStateFlow()
    private val queue = AgentReloadQueue(
        repo.scope,
        busy = { id -> repo.agentBusy(id) || statesFlow.value[AgentCatalog.baseEngineOf(id)]?.installing == true },
        withLock = { id, action -> repo.withEngineOperation(id, action) },
        execute = ::performReload,
        notify = repo::notify,
    )
    internal val reloads = queue.statuses
    private val notices = AgentReloadNotices()
    private var connectionEpoch = 0L
    private val revisions = MutableStateFlow<Map<Pair<String, String?>, AgentRevisionState>>(emptyMap())
    internal val changes = revisions.asStateFlow()

    init {
        repo.scope.launch {
            runtime.hubEvents.collect { packet ->
                if (packet.optString("method") == "cli/status") {
                    try { accept(packet.getJSONObject("params")) }
                    catch (error: Exception) { repo.notify("读取 CLI 更新状态失败：" + (error.message ?: "响应无效")) }
                }
            }
        }
    }
    private fun engineLabel(id: String): String = when (id) {
        "codex" -> "Codex"
        "claude" -> "Claude Code"
        "antigravity" -> "Antigravity"
        else -> id
    }
    internal fun engineDisconnected(id: String) {
        statesFlow.update { states ->
            val current = states[id] ?: return@update states
            states + (id to current.copy(currentVersion = "", pendingRestart = !current.missing, error = "引擎未连接，请重新加载"))
        }
        statesFlow.value[id]?.let(repo.hub::applyCliStatus)
    }
    private fun accept(value: JSONObject) {
        val raw = CliUpdateState.fromJson(value)
        val disconnected = raw.id in setOf("codex", "claude") && raw.currentVersion.isNotBlank() &&
            runtime.snapshot.value.ready && runtime.snapshot.value.engineInfo?.has(raw.id) == false
        val next = if (disconnected) raw.copy(currentVersion = "", pendingRestart = true) else raw
        statesFlow.update { it + (next.id to next) }
        if (runtime.isServiceReady) repo.hub.applyCliStatus(next)
    }
    suspend fun refresh() {
        if (!runtime.hubAvailable) return
        val response = runtime.hubRequest("cli/status", JSONObject(), timeoutMs = 15_000)
        response.arr("updates").objects().forEach(::accept)
    }
    fun check(agentId: String? = null) = repo.launchOperation("检查 CLI 更新失败") {
        check(runtime.hubAvailable) { "请先启动运行环境" }
        repo.envSsh.syncBeforeLaunch()
        val response = runtime.hubRequest("cli/check", jsonOf("agentId" to agentId), timeoutMs = 100_000)
        response.arr("updates").objects().forEach(::accept)
    }
    fun install(id: String, version: String) = repo.scope.launch {
        try {
            repo.hub.syncNetworkConfig()
            val response = runtime.hubRequest("cli/install", jsonOf("agentId" to id, "version" to version), timeoutMs = com.galiais.agent.CliRpcConnection.NO_TIMEOUT_MS)
            val updated = CliUpdateState.fromJson(response.getJSONObject("update"))
            statesFlow.update { it + (updated.id to updated) }
            if (!updated.pendingRestart) {
                repo.hub.applyCliStatus(updated)
                if (id == "antigravity") repo.hub.refreshStatuses(id)
                repo.notify("${engineLabel(id)} ${updated.installedVersion} 已生效")
            } else if (id in setOf("codex", "claude")) {
                applyInstallation(id)
            } else {
                repo.notify("已安装 ${updated.installedVersion}，重启后生效")
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            if (statesFlow.value[id]?.phase !in setOf("cancelled", "cancelling")) repo.notify("CLI 更新失败：" + (error.message ?: "请重试"))
        }
    }
    fun cancel(id: String) = repo.launchOperation("取消更新失败") {
        runtime.hubRequest("cli/cancel", jsonOf("agentId" to id), timeoutMs = 10_000)
    }
    fun restore(id: String) = repo.launchOperation("恢复内置版本失败") {
        val response = runtime.hubRequest("cli/restore", jsonOf("agentId" to id), timeoutMs = 15_000)
        val updated = CliUpdateState.fromJson(response.getJSONObject("update"))
        statesFlow.update { it + (updated.id to updated) }
        if (!updated.pendingRestart) {
            repo.notify("已热切回内置版本 ${engineLabel(id)} ${updated.installedVersion}，无需重启")
        } else if (id in setOf("codex", "claude")) {
            applyInstallation(id)
        } else {
            repo.notify("已切换到内置版本 ${updated.installedVersion}，重启后生效")
        }
    }

    private suspend fun applyInstallation(id: String) {
        val waitForResult = !repo.agentBusy(id)
        if (reloads.value[id]?.phase == ReloadPhase.Running) queue.pendingJob(id)?.join()
        if (states.value[id]?.pendingRestart == true) {
            schedule(ReloadRequest(id))
            if (waitForResult) queue.pendingJob(id)?.join()
        }
    }

    fun reloadEngine(id: String, cwd: String? = null) = repo.scope.launch {
        schedule(ReloadRequest(id, cwd = cwd))
        queue.pendingJob(id)?.join()
    }

    internal fun schedule(request: ReloadRequest) {
        val id = request.id
        val base = AgentCatalog.baseEngineOf(id)
        when {
            !runtime.isServiceReady -> repo.notify("请先启动运行环境")
            AgentCatalog.find(id) == null -> repo.notify("Agent 不存在")
            request.action == ReloadAction.Tools && id == base && states.value[base]?.pendingRestart == true ->
                repo.notify("请先重启 Agent 以应用更新")
            else -> queue.schedule(request)
        }
    }

    internal fun cancelReload(id: String) = queue.cancel(id)

    internal fun forgetProfile(id: String) {
        check(reloads.value[id]?.phase != ReloadPhase.Running) { "分身正在重载，请稍后再删除" }
        queue.cancel(id)
        notices.forget(id)
        revisions.update { old -> old.filterKeys { it.first != id } }
    }

    private suspend fun revision(id: String, cwd: String?): AgentRevision {
        val value = runtime.hubRequest("agentConfig/revision", jsonOf("agentId" to id, "cwd" to cwd), timeoutMs = 10_000)
        return AgentRevision.fromJson(value)
    }

    internal suspend fun observeConfiguration(id: String, cwd: String?) {
        if (!runtime.isServiceReady || !runtime.hubAvailable || reloads.value[id]?.pending == true) return
        val key = id to cwd
        val epoch = connectionEpoch
        val previous = revisions.value[key]
        val value = try { revision(id, cwd) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { return }
        if (epoch == connectionEpoch && runtime.isServiceReady && reloads.value[id]?.pending != true && revisions.value[key] === previous &&
            AgentCatalog.find(id) != null) {
            rememberRevision(key, notices.observe(key, value, previous))
        }
    }

    private fun rememberRevision(key: Pair<String, String?>, value: AgentRevisionState, refreshInstance: Boolean = false) {
        revisions.update { old ->
            val retained = if (refreshInstance) old.filterKeys { it.first != key.first } else old - key
            (if (retained.size >= 64) retained - retained.keys.first() else retained) + (key to value)
        }
    }

    internal fun dismissHint(id: String, cwd: String?) {
        val key = id to cwd
        val previous = revisions.value[key] ?: return
        notices.dismiss(key, previous.revision)
        rememberRevision(key, previous.copy(hint = ReloadHint(false, false)), refreshInstance = previous.revision.global != null)
    }

    private suspend fun performReload(request: ReloadRequest): String? {
        val id = request.id
        check(runtime.isServiceReady) { "运行环境已停止" }
        val kind = checkNotNull(AgentCatalog.find(id)) { "分身已删除" }.engineKind
        val target = id to request.cwd
        val before = try { revision(id, request.cwd) }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { null }
        if (repo.agentBusy(id) || states.value[kind.baseEngineId]?.installing == true) return null
        val message = when {
            kind.isPiFamily || kind.isAntigravityFamily || kind.isOmpFamily || kind.isOpenCodeFamily -> {
                val response = runtime.hubRequest("agentConfig/reload", jsonOf("agentId" to id))
                if (response.optBoolean("busy")) {
                    repo.notify("${engineLabel(id)} 后台仍有活跃任务，暂无法重载")
                    return null
                }
                check(response.optBoolean("ok")) { "无法确认进程已释放" }
                "已释放旧进程，下次发送时启动"
            }
            request.action == ReloadAction.Tools -> {
                val expected = before?.configuredServers.orEmpty()
                if (kind.isCodexFamily) {
                    repo.codexFor(kind).reloadTools(request.cwd, expected)
                } else {
                    val key = checkNotNull(request.key) { "请在 Claude 会话中重载" }
                    check(repo.state(key) != null) { "原会话已关闭" }
                    repo.claudeFor(kind).reloadTools(key, expected)
                }
            }
            else -> restartNative(kind) ?: return null
        }
        if (before == null) throw ReloadVerificationFailure("$message · 未能读取配置，请核对后重试")
        val after = try {
            if (request.action == ReloadAction.Restart && request.key != null) {
                if (kind.isCodexFamily) repo.codexFor(kind).verifyTools(request.cwd, before.configuredServers)
                if (kind.isClaudeFamily) repo.claudeFor(kind).verifyTools(request.key, before.configuredServers)
            }
            revision(id, request.cwd)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            throw ReloadVerificationFailure("$message · 核对失败，${error.message ?: "请重试"}")
        }
        val restart = request.action == ReloadAction.Restart
        if (!restart && before.generation != after.generation) {
            rememberRevision(target, notices.observe(target, after, null), refreshInstance = true)
            throw ReloadVerificationFailure("重载期间 Agent 已重启，请重新核对")
        }
        val observed = notices.observe(target, before, revisions.value[target])
        if (!before.sameFiles(after)) {
            rememberRevision(target, observed.observed(after))
            throw ReloadVerificationFailure("$message · 配置再次变化，请重试")
        }
        if (restart) notices.forget(id) else notices.toolsApplied(target, after)
        rememberRevision(target, observed.applied(request.action).copy(revision = after),
            refreshInstance = restart || after.global != null)
        return "${kind.label} · $message"
    }

    private suspend fun restartNative(kind: EngineKind): String? {
        val id = kind.id
        val base = id == "codex" || id == "claude"
        val adapter = repo.adapter(kind)
        if (adapter is CodexEngine) adapter.persistEmptyThreads()
        if (repo.agentBusy(id)) return null
        val response = try { runtime.reloadSingleEngine(id) }
        catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            if (base && runtime.snapshot.value.engineInfo?.has(id) != true) engineDisconnected(id)
            throw error
        }
        if (response.optBoolean("busy")) {
            repo.notify("${engineLabel(id)} 后台仍有活跃任务，暂无法重载")
            return null
        }
        check(response.optString("channel") == id && response.optJSONObject("info") != null) { "未收到目标 Agent 的启动确认" }
        when (adapter) {
            is CodexEngine -> adapter.resetConnection(restarting = true)
            is ClaudeEngine -> adapter.resetConnection(restarting = true)
            else -> error("Agent 类型不匹配")
        }
        if (base && states.value[id]?.pendingRestart == true) {
            val applied = runtime.hubRequest("cli/markApplied", jsonOf("agentId" to id), timeoutMs = 15_000)
            val update = CliUpdateState.fromJson(applied.getJSONObject("update"))
            check(update.id == id && !update.pendingRestart) { "未确认版本切换" }
            statesFlow.update { it + (id to update) }
            repo.hub.applyCliStatus(update)
            if (kind.isCodexFamily) repo.syncProviderConfigurations(only = repo.codex)
            repo.refreshNativeList(adapter)
            return "已切换到 ${update.currentVersion}"
        }
        return "已重启并重新连接"
    }

    fun restart() = repo.launchOperation("重启运行环境失败") {
        check(!restartingFlow.value) { "正在重启运行环境" }
        check(statesFlow.value.values.none { it.installing }) { "请等待更新完成" }
        restartingFlow.value = true
        try {
            val wasReady = runtime.snapshot.value.ready
            runtime.restart()
            if (wasReady) {
                withTimeout(15_000) { runtime.snapshot.first { !it.ready } }
            }
            val settled = withTimeout(120_000) { runtime.snapshot.first { it.ready || it.state == "error" } }
            check(settled.ready) { settled.message.ifBlank { "重启运行环境未就绪，请在运行环境页重试" } }
        } finally { restartingFlow.value = false }
    }
    fun disconnected() {
        connectionEpoch++
        queue.clear()
        revisions.value = emptyMap()
        statesFlow.value = emptyMap()
    }
}
