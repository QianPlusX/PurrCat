package com.galiais.agent.engine

import androidx.compose.runtime.Immutable
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * 三大桌面端原生远连协议枚举（与 runtime/native-remote-bridges.mjs 一一对应）：
 * - Codex: WebSocket (`codex_ws`) / Local Daemon Socket (`codex_daemon`) / Hardened SSH (`codex_ssh`)
 * - Claude: Hardened SSH (`claude_ssh`) / Official Anthropic CCR (`claude_ccr`)
 * - Antigravity: Remote SSH 12B Bootstrap (`antigravity_ssh`) / Boq Mesh `remote-control` / DesktopHost ECDSA P-256
 */
enum class RemoteEndpointKind(val id: String, val engine: String, val label: String, val subtitle: String) {
    CODEX_WS("codex_ws", "codex", "Codex WebSocket", "填写电脑上 Codex app-server 的 ws 或 wss 地址"),
    CODEX_DAEMON("codex_daemon", "codex", "Codex 本机套接字", "连接当前 Linux 环境中的 Codex 守护进程"),
    CODEX_SSH("codex_ssh", "codex", "Codex SSH", "通过 SSH 在电脑上启动 Codex app-server"),
    CLAUDE_SSH("claude_ssh", "claude", "Claude SSH", "通过 SSH 在电脑上运行 Claude Code"),
    CLAUDE_CCR("claude_ccr", "claude", "Claude 云会话", "通过 Claude 账号或独立令牌连接远程会话"),
    ANTIGRAVITY_SSH("antigravity_ssh", "antigravity", "Antigravity SSH", "通过 SSH 连接电脑上的 Antigravity CLI"),
    ANTIGRAVITY_REMOTE_CONTROL("antigravity_remote_control", "antigravity", "Antigravity Remote Control", "使用官方远控页连接"),
    ANTIGRAVITY_DESKTOP_HOST("antigravity_desktop_host", "antigravity", "Antigravity DesktopHost", "仅保存电脑公钥。会话连接请使用 SSH");

    val executable get() = this != ANTIGRAVITY_REMOTE_CONTROL && this != ANTIGRAVITY_DESKTOP_HOST
    val ssh get() = id.endsWith("_ssh")

    companion object {
        fun of(id: String): RemoteEndpointKind? = entries.firstOrNull { it.id == id }
    }
}

@Immutable
data class RemoteEndpointConfig(
    val id: String = "",
    val engine: String,
    val kind: RemoteEndpointKind,
    val name: String,
    val url: String = "",
    val socketPath: String = "",
    val sshHost: String = "",
    val sshUser: String = "",
    val sshPort: Int = 22,
    val sshIdentityFile: String = "",
    val remoteCwd: String = "",
    val remoteBinary: String = "",
    val sessionId: String = "",
    val socksPort: Int = 0,
    val localOnlyGuard: Boolean = true,
    val hasToken: Boolean = false,
    val bearerToken: String = "",
    val accountAuth: Boolean = false,
    val machineName: String = "",
    val webUrl: String = "",
    val environmentId: String = "",
    val desktopHostPubKey: String = "",
    val desktopHostFingerprint: String = "",
    val updatedAt: Long = 0L,
) {
    fun validated(): RemoteEndpointConfig {
        require(kind.engine == engine) { "连接方式与引擎不匹配" }
        return when (kind) {
            RemoteEndpointKind.CODEX_WS -> {
                val (clean, token) = RemoteQrParser.splitCodexAddress(url)
                require(token.isBlank() || bearerToken.isBlank() || bearerToken == token) { "地址与输入的令牌不一致" }
                copy(url = clean, bearerToken = token.ifBlank { bearerToken }, name = if (name == url) URI(clean).host else name)
            }
            RemoteEndpointKind.CLAUDE_CCR -> {
                require(sessionId.matches(Regex("(cse|session)_[A-Za-z0-9_-]+"))) { "请填写 cse_ 或 session_ 开头的会话 ID" }
                val uri = runCatching { URI(url.ifBlank { "https://api.anthropic.com" }) }.getOrNull()
                require(uri != null && uri.scheme.equals("https", true) && !uri.host.isNullOrBlank() &&
                    uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) { "请填写有效的 HTTPS 服务地址" }
                require(!accountAuth || (uri.host.equals("api.anthropic.com", true) && uri.port in setOf(-1, 443) &&
                    uri.path in setOf("", "/"))) { "自定义地址需要独立令牌" }
                copy(url = uri.toString().trimEnd('/'))
            }
            RemoteEndpointKind.CODEX_DAEMON -> {
                require(socketPath.isBlank() || socketPath.startsWith("/")) { "请填写套接字绝对路径，或留空使用默认路径" }
                this
            }
            RemoteEndpointKind.ANTIGRAVITY_DESKTOP_HOST -> {
                require(desktopHostPubKey.isNotBlank()) { "请填写公钥" }
                this
            }
            RemoteEndpointKind.ANTIGRAVITY_REMOTE_CONTROL -> this
            else -> {
                require(sshHost.isNotBlank() && !sshHost.startsWith("-") && sshHost.none { it.isWhitespace() || it == '@' }) { "请单独填写 SSH 主机和用户名" }
                require(sshUser.none { it.isWhitespace() || it == '@' }) { "SSH 用户名无效" }
                require(sshPort in 1..65535) { "SSH 端口应在 1 到 65535 之间" }
                this
            }
        }
    }

    fun toUpsertJson(setActive: Boolean = false): JSONObject = JSONObject().apply {
        if (id.isNotBlank()) {
            put("id", id)
            put("expectedUpdatedAt", updatedAt)
        }
        put("kind", kind.id)
        put("name", name)
        if (url.isNotBlank()) put("url", url)
        if (id.isNotBlank() || socketPath.isNotBlank()) put("socketPath", socketPath)
        if (sshHost.isNotBlank()) put("sshHost", sshHost)
        if (id.isNotBlank() || sshUser.isNotBlank()) put("sshUser", sshUser)
        put("sshPort", sshPort)
        if (id.isNotBlank() || sshIdentityFile.isNotBlank()) put("sshIdentityFile", sshIdentityFile)
        if (id.isNotBlank() || remoteCwd.isNotBlank()) put("remoteCwd", remoteCwd)
        if (id.isNotBlank() || remoteBinary.isNotBlank()) put("remoteBinary", remoteBinary)
        if (sessionId.isNotBlank()) put("sessionId", sessionId)
        if (socksPort > 0) put("socksPort", socksPort)
        put("localOnlyGuard", localOnlyGuard)
        if (bearerToken.isNotBlank()) put("bearerToken", bearerToken)
        put("accountAuth", accountAuth)
        if (machineName.isNotBlank()) put("machineName", machineName)
        if (webUrl.isNotBlank()) put("webUrl", webUrl)
        if (environmentId.isNotBlank()) put("environmentId", environmentId)
        if (desktopHostPubKey.isNotBlank()) put("desktopHostPubKey", desktopHostPubKey)
        if (setActive) put("setActive", true)
    }

    companion object {
        fun fromJson(obj: JSONObject): RemoteEndpointConfig? {
            val kind = RemoteEndpointKind.of(obj.optString("kind")) ?: return null
            return RemoteEndpointConfig(
                id = obj.optString("id"),
                engine = obj.optString("engine", kind.engine),
                kind = kind,
                name = obj.optString("name", obj.optString("id")),
                url = obj.optString("url"),
                socketPath = obj.optString("socketPath"),
                sshHost = obj.optString("sshHost"),
                sshUser = obj.optString("sshUser"),
                sshPort = obj.optInt("sshPort", 22),
                sshIdentityFile = obj.optString("sshIdentityFile"),
                remoteCwd = obj.optString("remoteCwd"),
                remoteBinary = obj.optString("remoteBinary"),
                sessionId = obj.optString("sessionId"),
                socksPort = obj.optInt("socksPort", 0),
                localOnlyGuard = obj.optBoolean("localOnlyGuard", true),
                hasToken = obj.optBoolean("hasToken", false),
                accountAuth = obj.optBoolean("accountAuth", false),
                machineName = obj.optString("machineName"),
                webUrl = obj.optString("webUrl"),
                environmentId = obj.optString("environmentId"),
                desktopHostFingerprint = obj.optString("desktopHostFingerprint"),
                updatedAt = obj.optLong("updatedAt", 0L),
            )
        }
    }
}

@Immutable
data class RemoteControlDaemonState(
    val engine: String,
    val running: Boolean = false,
    val status: String = "stopped",
    val bridgeUrl: String = "",
    val sessionId: String = "",
) {
    companion object {
        fun fromJson(engine: String, obj: JSONObject?): RemoteControlDaemonState = RemoteControlDaemonState(
            engine = engine,
            running = obj?.optBoolean("running", false) == true,
            status = obj?.cleanStr("status") ?: "stopped",
            bridgeUrl = obj?.cleanStr("bridgeUrl").orEmpty(),
            sessionId = obj?.cleanStr("sessionId").orEmpty(),
        )
    }
}

@Immutable
data class HistorySearchHit(
    val engine: String,
    val sessionId: String,
    val title: String,
    val cwd: String,
    val updatedAt: Long,
    val matchCount: Int,
    val snippet: String,
    val remoteSessionId: String? = null,
    val localMatched: Boolean = true,
)

@Immutable
data class HistorySearchResponse(
    val hits: List<HistorySearchHit> = emptyList(),
    val truncated: Boolean = false,
    val scannedFiles: Int = 0,
    val totalFiles: Int = 0,
)

@Immutable
data class GuardianActionReview(
    val verdict: String,
    val riskLevel: String,
    val score: Int,
    val rationale: String,
    val requiresDwellMs: Long,
)

@Immutable
data class DiscoveredDesktopItem(
    val id: String,
    val engine: String,
    val kind: String,
    val title: String,
    val machineName: String = "",
    val status: String = "",
    val isRemoteControl: Boolean = true,
    val connectable: Boolean = false,
    val repo: String = "",
    val wsUrl: String = "",
    val webUrl: String = "",
    val updatedAtMs: Long = 0L,
) {
    companion object {
        fun fromJson(obj: JSONObject): DiscoveredDesktopItem = DiscoveredDesktopItem(
            id = obj.cleanStr("id").orEmpty(),
            engine = obj.cleanStr("engine").orEmpty(),
            kind = obj.cleanStr("kind").orEmpty(),
            title = obj.cleanStr("title") ?: obj.cleanStr("id").orEmpty(),
            machineName = obj.cleanStr("machineName").orEmpty(),
            status = obj.cleanStr("status").orEmpty(),
            isRemoteControl = obj.optBoolean("isRemoteControl", true),
            connectable = obj.optBoolean("connectable", false),
            repo = obj.cleanStr("repo").orEmpty(),
            wsUrl = obj.cleanStr("wsUrl").orEmpty(),
            webUrl = obj.cleanStr("webUrl").orEmpty(),
            updatedAtMs = obj.optLong("updatedAtMs", 0L),
        )
    }
}

@Immutable
data class EngineDiscoveryState(
    val engine: String,
    val loggedIn: Boolean = false,
    val hasApiKeyOnly: Boolean = false,
    val email: String = "",
    val plan: String = "",
    val expired: Boolean = false,
    val ok: Boolean = true,
    val error: String = "",
    val setupCommand: String = "",
    val setupHint: String = "",
    val items: List<DiscoveredDesktopItem> = emptyList(),
) {
    companion object {
        fun fromJson(engine: String, obj: JSONObject?): EngineDiscoveryState {
            if (obj == null) return EngineDiscoveryState(engine = engine)
            val arr = obj.optJSONArray("items") ?: JSONArray()
            val list = buildList {
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let(DiscoveredDesktopItem::fromJson)?.let(::add)
                }
            }
            return EngineDiscoveryState(
                engine = obj.cleanStr("engine") ?: engine,
                loggedIn = obj.optBoolean("loggedIn", false),
                hasApiKeyOnly = obj.optBoolean("hasApiKeyOnly", false),
                email = obj.cleanStr("email").orEmpty(),
                plan = obj.cleanStr("plan").orEmpty(),
                expired = obj.optBoolean("expired", false),
                ok = obj.optBoolean("ok", true),
                error = obj.cleanStr("error").orEmpty(),
                setupCommand = obj.cleanStr("setupCommand").orEmpty(),
                setupHint = obj.cleanStr("setupHint").orEmpty(),
                items = list,
            )
        }
    }
}

@Immutable
data class DesktopDiscoverySnapshot(
    val refreshedAt: Long = 0L,
    val claude: EngineDiscoveryState = EngineDiscoveryState("claude"),
    val codex: EngineDiscoveryState = EngineDiscoveryState("codex"),
    val antigravity: EngineDiscoveryState = EngineDiscoveryState("antigravity"),
    val loading: Boolean = false,
    val error: String = "",
) {
    fun forEngine(engine: String): EngineDiscoveryState = when (engine) {
        "claude" -> claude
        "codex" -> codex
        else -> antigravity
    }
}

@Immutable
data class RemoteConnectionsState(
    val endpoints: List<RemoteEndpointConfig> = emptyList(),
    val activeByEngine: Map<String, String> = emptyMap(),
    val verified: Boolean = true,
    val tampered: Boolean = false,
    val claudeRemoteControl: RemoteControlDaemonState = RemoteControlDaemonState("claude"),
    val antigravityRemoteControl: RemoteControlDaemonState = RemoteControlDaemonState("antigravity"),
    val discovery: DesktopDiscoverySnapshot = DesktopDiscoverySnapshot(),
    val loading: Boolean = false,
    val loadError: String = "",
    val probes: Map<String, DesktopProbe> = emptyMap(),
) {
    fun activeEndpointFor(engine: String): RemoteEndpointConfig? {
        if (!verified || tampered || loadError.isNotBlank()) return null
        val activeId = activeByEngine[engine]?.takeIf { it.isNotBlank() } ?: return null
        return endpoints.firstOrNull { it.id == activeId && it.engine == engine && it.kind.engine == engine && it.kind.executable }
    }

    val sessionTargets: List<RemoteEndpointConfig>
        get() = listOf("codex", "claude", "antigravity").mapNotNull(::activeEndpointFor)
}

/** 仅保留目标标识和展示信息。连接凭据由运行时单独保管。 */
@Immutable
data class DesktopTarget(val id: String, val updatedAt: Long, val name: String, val cwd: String) {
    fun matches(endpoint: RemoteEndpointConfig?) = endpoint?.id == id && endpoint.updatedAt == updatedAt

    fun toJson() = jsonOf("id" to id, "updatedAt" to updatedAt, "name" to name, "cwd" to cwd)

    companion object {
        fun fromJson(data: JSONObject) = DesktopTarget(data.getString("id"), data.getLong("updatedAt"),
            data.getString("name"), data.getString("cwd")).also { require(it.id.isNotBlank()) }
    }
}

internal fun RemoteEndpointConfig.sessionTarget(directory: String = remoteCwd): DesktopTarget {
    require(id.isNotBlank() && kind.engine == engine && kind.executable) { "请选择可用的桌面连接" }
    val path = if (kind == RemoteEndpointKind.CLAUDE_CCR) "" else directory.trim()
    require(path.none { it.isISOControl() } && (path.isEmpty() || path.startsWith('/') ||
        (engine == "codex" && Regex("""[a-zA-Z]:[/\\].*""").matches(path)))) { "请填写电脑上的绝对路径" }
    require(kind != RemoteEndpointKind.ANTIGRAVITY_SSH || path.isNotBlank()) { "请填写电脑上的项目目录" }
    return DesktopTarget(id, updatedAt, name.ifBlank { kind.label }, path)
}

class DesktopSavedException(message: String, cause: Throwable) : IllegalStateException(message, cause)

@Immutable
data class DesktopProbe(val ok: Boolean, val detail: String, val checkedAt: Long = System.currentTimeMillis())

internal suspend fun switchDesktopRoute(
    engine: String,
    previous: String,
    next: String,
    write: suspend (target: String, expected: String) -> Unit,
    reload: suspend () -> JSONObject,
) {
    if (previous == next) return
    write(next, previous)
    if (engine != "codex") return
    var busy = false
    try {
        val result = reload()
        busy = result.optBoolean("busy")
        check(!busy) { "Codex 正在处理任务或等待确认，请稍后再切换" }
        check(result.optJSONObject("info") != null) { "未确认 Codex 已重启" }
    } catch (failure: Exception) {
        try {
            write(previous, next)
            if (!busy) check(reload().optJSONObject("info") != null) { "未确认原连接已恢复" }
        } catch (recovery: Exception) {
            failure.addSuppressed(recovery)
            throw IllegalStateException("切换失败，无法确认原连接已恢复。请刷新并检查 Codex 状态", failure)
        }
        if (failure is CancellationException) throw failure
        throw IllegalStateException(if (busy) failure.message else "切换失败，已恢复原连接。${failure.message}", failure)
    }
}

/**
 * 统一远端原生连接与跨引擎历史检索引擎仓库：
 * 管理 Codex / Claude / Antigravity 三家各自的原生远连端点、remote-control 守护进程、
 * 跨三引擎 FTS5/JSONL 全文检索、Antigravity 数据库离线压缩及运行时 AI Guardian 审校。
 */
class RemoteConnectionRepository(
    private val runtime: RuntimeClient,
    private val beforeCodexSwitch: suspend () -> Unit,
    private val onRestarted: (String) -> Unit,
    private val onNotify: (String) -> Unit,
) {
    private val stateFlow = MutableStateFlow(RemoteConnectionsState())
    val state: StateFlow<RemoteConnectionsState> = stateFlow.asStateFlow()

    private val routes = Mutex()
    private val refreshes = Mutex()
    private val discoveries = Mutex()

    suspend fun refresh() = refreshes.withLock {
        if (!runtime.snapshot.value.ready) return@withLock
        stateFlow.update { it.copy(loading = true) }
        try {
            val res = runtime.hubRequest("remote/list", JSONObject(), timeoutMs = 10_000)
            val eps = res.arr("endpoints").objects().mapNotNull(RemoteEndpointConfig::fromJson)
            val active = res.optJSONObject("activeByEngine")
            val routes = eps.filter { active?.optString(it.engine) == it.id && it.kind.executable }.associate { it.engine to it.id }
            stateFlow.update { before ->
                before.copy(
                    endpoints = eps, activeByEngine = routes,
                    verified = res.optBoolean("verified", true), tampered = res.optBoolean("tampered"),
                    loadError = "",
                    probes = before.probes.filterKeys { id -> eps.any { it.id == id && it in before.endpoints } },
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            stateFlow.update { it.copy(loadError = e.message ?: "读取桌面连接失败") }
        } finally {
            stateFlow.update { it.copy(loading = false) }
        }
    }

    fun acceptControlStatus(engine: String, data: JSONObject): RemoteControlDaemonState {
        val daemon = RemoteControlDaemonState.fromJson(engine, data)
        stateFlow.update { if (engine == "claude") it.copy(claudeRemoteControl = daemon) else it.copy(antigravityRemoteControl = daemon) }
        return daemon
    }

    suspend fun refreshControls() {
        if (!runtime.snapshot.value.ready) return
        suspend fun status(engine: String): RemoteControlDaemonState? = try {
            withTimeoutOrNull(5_000) {
                val data = if (engine == "claude") runtime.requestObject(EngineKind.CLAUDE, "remote/controlStatus", JSONObject())
                    else runtime.hubRequest("remote/controlStatus", jsonOf("engine" to engine))
                RemoteControlDaemonState.fromJson(engine, data)
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        val initial = stateFlow.value
        status("antigravity")?.let { agy ->
            stateFlow.update { if (it.antigravityRemoteControl == initial.antigravityRemoteControl) it.copy(antigravityRemoteControl = agy) else it }
        }
        status("claude")?.let { claude ->
            stateFlow.update { if (it.claudeRemoteControl == initial.claudeRemoteControl) it.copy(claudeRemoteControl = claude) else it }
        }
    }

    suspend fun discoverDesktops() {
        if (!runtime.snapshot.value.ready || !discoveries.tryLock()) return
        stateFlow.update { it.copy(discovery = it.discovery.copy(loading = true, error = "")) }
        try {
            val res = runtime.hubRequest("remote/discover", JSONObject(), timeoutMs = 20_000)
            val engines = res.getJSONObject("engines")
            val snapshot = DesktopDiscoverySnapshot(
                refreshedAt = res.optLong("refreshedAt", System.currentTimeMillis()),
                claude = EngineDiscoveryState.fromJson("claude", engines.optJSONObject("claude")),
                codex = EngineDiscoveryState.fromJson("codex", engines.optJSONObject("codex")),
                antigravity = EngineDiscoveryState.fromJson("antigravity", engines.optJSONObject("antigravity")),
            )
            stateFlow.update { it.copy(discovery = snapshot) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            stateFlow.update { it.copy(discovery = it.discovery.copy(error = e.message ?: "未能刷新桌面列表")) }
        } finally {
            stateFlow.update { it.copy(discovery = it.discovery.copy(loading = false)) }
            discoveries.unlock()
        }
    }

    private suspend fun restart(engine: String, stopOnly: Boolean = false): JSONObject {
        val result = runtime.reloadSingleEngine(engine, stopOnly)
        val info = result.optJSONObject("info") ?: return result
        onRestarted(engine)
        val generation = info.str("galiaisGeneration")
        if (!generation.isNullOrBlank()) {
            check(withTimeoutOrNull(3_000) {
                runtime.snapshot.first { it.engineInfo?.optJSONObject(engine)?.str("galiaisGeneration") == generation }
            } != null) { "未确认桌面连接，请刷新后重试" }
        }
        return result
    }

    internal suspend fun <T> withDesktop(engine: String, target: DesktopTarget, block: suspend () -> T): T = routes.withLock {
        check(runtime.snapshot.value.ready) { "请先启动运行环境" }
        refresh()
        check(target.matches(stateFlow.value.activeEndpointFor(engine))) { "桌面连接已变更，请重新选择" }
        if (engine == "codex" || engine == "claude") {
            val info = runtime.snapshot.value.engineInfo?.optJSONObject(engine)
            val desktop = info?.optJSONObject("galiaisDesktop")
            val stale = engine == "codex" && (desktop?.str("id") != target.id || desktop.optLong("updatedAt") != target.updatedAt)
            if (info == null || info.has("error") || stale) {
                val result = restart(engine)
                check(result.has("info")) { "引擎正在处理任务，请稍后重试" }
            }
        }
        block()
    }

    private suspend fun <T> changeRoute(block: suspend () -> T): T = routes.withLock {
        check(runtime.snapshot.value.ready) { "请先启动运行环境" }
        check(!stateFlow.value.tampered && stateFlow.value.loadError.isBlank()) { "请刷新并确认桌面配置" }
        withContext(NonCancellable) {
            try { block() } finally { refresh() }
        }
    }

    suspend fun upsert(endpoint: RemoteEndpointConfig, setActive: Boolean = false, clearToken: Boolean = false): RemoteEndpointConfig = changeRoute {
        val cfg = endpoint.validated()
        require(!setActive || cfg.kind.executable) { "这项配对信息只能保存" }
        val request = cfg.toUpsertJson().put("verifyBeforeSave", setActive).put("clearToken", clearToken)
        val res = runtime.hubRequest("remote/upsert", request, timeoutMs = 30_000)
        val saved = checkNotNull(res.optJSONObject("endpoint")?.let(RemoteEndpointConfig::fromJson)) { "未收到保存结果" }
        if (setActive) {
            try {
                if (res.optJSONObject("probe")?.optBoolean("ok") != true) probe(saved)
                switch(saved.engine, saved)
            } catch (e: Exception) {
                throw DesktopSavedException("连接已保存，切换失败。${e.message}", e)
            }
        }
        saved
    }

    suspend fun remove(id: String) = changeRoute {
        val ep = checkNotNull(stateFlow.value.endpoints.find { it.id == id }) { "未找到桌面连接" }
        if (stateFlow.value.activeByEngine[ep.engine] == id) switch(ep.engine, null)
        runtime.hubRequest("remote/remove", jsonOf("id" to id, "requireInactive" to true, "expectedUpdatedAt" to ep.updatedAt))
        Unit
    }

    suspend fun setActive(engine: String, endpointId: String?) = changeRoute {
        val endpoint = endpointId?.takeIf { it.isNotBlank() }?.let { id ->
            checkNotNull(stateFlow.value.endpoints.find { it.id == id && it.engine == engine }) { "未找到桌面连接" }
        }
        if (endpoint != null) probe(endpoint)
        switch(engine, endpoint)
    }

    private suspend fun switch(engine: String, endpoint: RemoteEndpointConfig?) {
        val previous = stateFlow.value.activeEndpointFor(engine)
        if (engine == "codex" && previous?.id != endpoint?.id) beforeCodexSwitch()
        switchDesktopRoute(engine, previous?.id.orEmpty(), endpoint?.id.orEmpty(), write = { target, expected ->
            val params = jsonOf("engine" to engine, "endpointId" to target, "expectedActiveId" to expected)
            listOfNotNull(endpoint, previous).find { it.id == target }?.let { params.put("expectedUpdatedAt", it.updatedAt) }
            runtime.hubRequest("remote/setActive", params, timeoutMs = 10_000)
        }, reload = {
            // 回滚也读取实际写入结果，手机未安装 CLI 时允许断开最后一个桌面连接。
            val active = runtime.hubRequest("remote/list", JSONObject()).optJSONObject("activeByEngine")?.optString("codex")
            val stopOnly = active.isNullOrBlank() && runtime.hubRequest("cli/status", JSONObject())
                .arr("updates").objects().any { it.str("id") == "codex" && it.str("installedVersion").isNullOrBlank() }
            restart("codex", stopOnly)
        })
    }

    /** 一键连接同账号发现的桌面会话或端点。 */
    suspend fun connectDiscovered(item: DiscoveredDesktopItem): RemoteEndpointConfig? {
        require(item.connectable && item.id.isNotBlank()) { "此桌面暂不可直连" }
        val saved = stateFlow.value.endpoints.find { it.engine == item.engine && when (item.engine) {
            "claude" -> it.sessionId == item.id && it.accountAuth
            "codex" -> it.environmentId == item.id
            else -> false
        } }
        if (saved != null) {
            val sameAddress = item.engine == "claude" || (item.wsUrl.isNotBlank() &&
                RemoteQrParser.splitCodexAddress(item.wsUrl).let { (url, token) -> url == saved.url && token.isEmpty() })
            if (stateFlow.value.activeByEngine[item.engine] == saved.id) {
                testEndpoint(saved.id)
                return saved
            }
            if (sameAddress) {
                setActive(item.engine, saved.id)
                return saved
            }
        }
        val cfg = when {
            item.engine == "claude" && item.kind == "claude_ccr" -> RemoteEndpointConfig(
                id = saved?.id.orEmpty(), updatedAt = saved?.updatedAt ?: 0,
                engine = "claude",
                kind = RemoteEndpointKind.CLAUDE_CCR,
                name = item.title.ifBlank { "Claude 桌面 · ${item.id.takeLast(6)}" },
                url = "https://api.anthropic.com",
                sessionId = item.id,
                accountAuth = true,
                machineName = item.machineName,
                webUrl = item.webUrl,
                localOnlyGuard = true,
            )
            item.engine == "codex" && item.wsUrl.isNotBlank() -> RemoteEndpointConfig(
                id = saved?.id.orEmpty(), updatedAt = saved?.updatedAt ?: 0,
                engine = "codex",
                kind = RemoteEndpointKind.CODEX_WS,
                name = item.title.ifBlank { "Codex 桌面" },
                url = item.wsUrl,
                machineName = item.machineName,
                environmentId = item.id,
                webUrl = item.webUrl,
                localOnlyGuard = true,
            )
            else -> throw IllegalStateException("该云端实例暂不支持 App 内直连，请使用浏览器打开或通过 WebSocket / SSH 连接")
        }
        return upsert(cfg, setActive = true)
    }

    suspend fun testEndpoint(id: String): String = routes.withLock {
        probe(checkNotNull(stateFlow.value.endpoints.find { it.id == id }) { "未找到桌面连接" })
    }

    private suspend fun probe(endpoint: RemoteEndpointConfig): String {
        val result = try {
            val res = runtime.hubRequest("remote/test", jsonOf("id" to endpoint.id), timeoutMs = 25_000)
            check(res.optBoolean("ok")) { "未能验证桌面连接" }
            DesktopProbe(true, res.optString("detail").ifBlank { res.optString("version").ifBlank { "连接测试通过" } })
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            DesktopProbe(false, e.message ?: "连接测试失败")
        }
        stateFlow.update { if (endpoint !in it.endpoints) it else it.copy(probes = it.probes + (endpoint.id to result)) }
        check(result.ok) { result.detail }
        return result.detail
    }

    suspend fun startRemoteControl(engine: String, cwd: String): RemoteControlDaemonState {
        val res = if (engine == "claude") {
            runtime.requestObject(EngineKind.CLAUDE, "remote/controlStart", jsonOf("cwd" to cwd))
        } else {
            runtime.hubRequest("remote/controlStart", jsonOf("engine" to engine, "cwd" to cwd))
        }
        return acceptControlStatus(engine, res)
    }

    suspend fun stopRemoteControl(engine: String): RemoteControlDaemonState {
        val res = if (engine == "claude") {
            runtime.requestObject(EngineKind.CLAUDE, "remote/controlStop", JSONObject())
        } else {
            runtime.hubRequest("remote/controlStop", jsonOf("engine" to engine))
        }
        return acceptControlStatus(engine, res)
    }

    suspend fun searchHistory(query: String, engines: List<String> = listOf("antigravity", "claude", "codex"), limit: Int = 30): List<HistorySearchHit> =
        searchHistoryDetailed(query, engines, limit).hits

    suspend fun searchHistoryDetailed(query: String, engines: List<String> = listOf("antigravity", "claude", "codex"), limit: Int = 30): HistorySearchResponse {
        if (query.isBlank()) return HistorySearchResponse()
        val res = runtime.hubRequest("history/search", jsonOf("query" to query, "engines" to JSONArray(engines), "limit" to limit))
        val arr = res.optJSONArray("results")
        val hits = if (arr == null) emptyList() else buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val eng = o.cleanStr("engine") ?: continue
                val sid = o.cleanStr("sessionId") ?: continue
                add(
                    HistorySearchHit(
                        engine = eng,
                        sessionId = sid,
                        title = o.cleanStr("title") ?: sid,
                        cwd = o.cleanStr("cwd").orEmpty(),
                        updatedAt = o.optLong("updatedAt", 0L),
                        matchCount = o.optInt("matchCount", 1).coerceAtLeast(1),
                        snippet = o.cleanStr("snippet").orEmpty(),
                        remoteSessionId = o.cleanStr("remoteSessionId"),
                        localMatched = o.optBoolean("localMatched", true),
                    ),
                )
            }
        }
        return HistorySearchResponse(
            hits = hits,
            truncated = res.optBoolean("truncated", false),
            scannedFiles = res.optInt("scannedFiles", 0),
            totalFiles = res.optInt("totalFiles", 0),
        )
    }

    suspend fun compactAntigravityDb(dryRun: Boolean = false): String {
        val res = runtime.hubRequest("agy/compactDb", jsonOf("dryRun" to dryRun), timeoutMs = 60_000)
        return res.optString("output").ifBlank { if (dryRun) "预览完成" else "压缩完成" }
    }

    suspend fun reviewToolAction(action: String, params: JSONObject = JSONObject()): GuardianActionReview {
        val res = runtime.hubRequest("guardian/reviewAction", jsonOf("action" to action, "params" to params))
        return GuardianActionReview(
            verdict = res.optString("verdict", "allow"),
            riskLevel = res.optString("riskLevel", "low"),
            score = res.optInt("score", 95),
            rationale = res.optString("rationale"),
            requiresDwellMs = res.optLong("requiresDwellMs", 0L),
        )
    }
}
