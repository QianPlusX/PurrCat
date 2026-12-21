package com.galiais.agent.engine

import android.util.Log
import com.galiais.agent.LinuxRuntime
import com.galiais.agent.engine.ssh.SftpEncoding
import com.galiais.agent.engine.ssh.SftpEditorDocument
import com.galiais.agent.engine.ssh.NativeSftpClient
import com.galiais.agent.engine.ssh.NativeSshEngine
import com.galiais.agent.engine.ssh.NativeTerminalManager
import com.galiais.agent.newId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Galiais 统一环境中心与完整 SSH 套件仓库：
 * - 管理全局/项目环境变量（含 Keystore 加密 Secret）、PATH、Shell 别名/启动片段与 Git 全局身份
 * - 管理 SSH 主机簿（自动无损同步 ~/.ssh/config）、多密钥生成/导入、后台隧道与 SFTP 传输
 */
class EnvSshRepository(
    private val runtime: RuntimeClient,
    private val settings: AppSettings,
    private val onNotify: (String) -> Unit,
    prepareNativeCli: suspend (ConversationKey) -> JSONObject,
    private val onReloadCodexMcp: suspend () -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val envSyncMutex = Mutex()
    private val sshSyncMutex = Mutex()
    private var syncedEnvironmentPayload: String? = null
    private val syncedClaudeSecrets = ConcurrentHashMap<String, String>()

    private val envConfigFlow = MutableStateFlow(EnvironmentHubConfig.fromJson(settings.envHubConfigJson()))
    val envConfig: StateFlow<EnvironmentHubConfig> = envConfigFlow.asStateFlow()

    private val sshHostsFlow = MutableStateFlow(loadHosts())
    val sshHosts: StateFlow<List<SshHostConfig>> = sshHostsFlow.asStateFlow()

    private val savedTunnelsFlow = MutableStateFlow(loadSavedTunnels())
    val savedTunnels: StateFlow<List<SshTunnelPreset>> = savedTunnelsFlow.asStateFlow()

    private val sshKeysFlow = MutableStateFlow<List<SshKeyInfo>>(emptyList())
    val sshKeys: StateFlow<List<SshKeyInfo>> = sshKeysFlow.asStateFlow()

    private val activeTunnelsFlow = MutableStateFlow<List<SshActiveTunnel>>(emptyList())
    val activeTunnels: StateFlow<List<SshActiveTunnel>> = activeTunnelsFlow.asStateFlow()
    private val containerTunnelsFlow = MutableStateFlow<List<SshActiveTunnel>>(emptyList())
    private val transferJobs = ConcurrentHashMap<String, Pair<Job, java.util.concurrent.atomic.AtomicBoolean>>()

    val nativeSsh = NativeSshEngine(runtime.app, settings) {
        if (runtime.hubAvailable) scope.launch { reportFailure("同步 SSH 主机密钥失败") { syncSshNow() } }
    }
    val nativeSftp = NativeSftpClient(nativeSsh)
    val nativeTerminals = NativeTerminalManager(
        app = runtime.app,
        runtime = runtime,
        sshEngine = nativeSsh,
        allHostsProvider = { sshHostsFlow.value },
        prepareLocalRuntime = { syncBeforeLaunch() },
        prepareNativeCli = prepareNativeCli,
        onNotify = onNotify,
    )

    private val hostTestsFlow = MutableStateFlow<Map<String, SshHostTestResult>>(emptyMap())
    val hostTests: StateFlow<Map<String, SshHostTestResult>> = hostTestsFlow.asStateFlow()

    private val syncingFlow = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = syncingFlow.asStateFlow()
    private val transfersFlow = MutableStateFlow<List<SftpTransfer>>(emptyList())
    val transfers = transfersFlow.asStateFlow()
    private val envSyncErrorFlow = MutableStateFlow<String?>(null)
    val envSyncError = envSyncErrorFlow.asStateFlow()

    private fun mergeActiveTunnels() {
        val nativeList = nativeSsh.activeNativeTunnels.value
        val nativeIds = nativeList.mapTo(HashSet()) { it.id }
        val containerOnly = containerTunnelsFlow.value.filterNot { it.id in nativeIds }
        activeTunnelsFlow.value = nativeList + containerOnly
    }

    init {
        scope.launch {
            nativeSsh.activeNativeTunnels.collect { mergeActiveTunnels() }
        }
        scope.launch {
            runCatching { refreshSshKeys() }
        }
        scope.launch {
            runtime.snapshot.collect { snap ->
                if (!snap.ready) {
                    syncedClaudeSecrets.clear()
                    return@collect
                }
                val channels = connectedClaudeChannels()
                if (channels.isNotEmpty()) {
                    val secrets = settings.exportBucketSecretsJson(ENV_SECRET_BUCKET)
                    val fp = secrets.toString()
                    if (channels.any { syncedClaudeSecrets[it.id] != fp }) {
                        syncClaudeSecretsIfNeeded(secrets)
                    }
                }
            }
        }
        scope.launch {
            runtime.hubEvents.collect { packet ->
                runCatching {
                    if (packet.optString("method") == "ssh/transferChanged") {
                        val value = packet.optJSONObject("params")?.optJSONObject("transfer") ?: return@runCatching
                        acceptTransfer(SftpTransfer.fromJson(value))
                    }
                    if (packet.optString("method") == "ssh/tunnelChanged") {
                        val params = packet.optJSONObject("params") ?: return@runCatching
                        containerTunnelsFlow.value = params.arr("tunnels").objects().mapNotNull {
                            runCatching { SshActiveTunnel.fromJson(it) }.getOrNull()
                        }
                        mergeActiveTunnels()
                        params.str("error")?.takeIf { it.isNotBlank() }?.let { err ->
                            onNotify("SSH 隧道已断开：${err.lineSequence().first().take(80)}")
                        }
                    }
                }
            }
        }
    }

    private fun loadHosts(): List<SshHostConfig> {
        val raw = settings.sshHostsJson() ?: return emptyList()
        return try {
            JSONArray(raw).objects().mapNotNull { runCatching { SshHostConfig.fromJson(it) }.getOrNull() }
        } catch (_: Exception) { emptyList() }
    }

    private fun loadSavedTunnels(): List<SshTunnelPreset> {
        val raw = settings.sshTunnelsJson() ?: return emptyList()
        return try {
            JSONArray(raw).objects().mapNotNull { runCatching { SshTunnelPreset.fromJson(it) }.getOrNull() }
        } catch (_: Exception) { emptyList() }
    }

    suspend fun syncAllOnReady(): Boolean {
        if (!runtime.hubAvailable) return false
        return listOf(
            reportFailure("同步环境中心失败") { syncEnvironmentNow() },
            reportFailure("同步 SSH 配置失败") { syncSshNow() },
            reportFailure("读取 SSH 密钥失败") { refreshSshKeys() },
            reportFailure("读取 SSH 隧道失败") { refreshActiveTunnels() },
            reportFailure("读取传输状态失败") { refreshTransfers() },
        ).all { it }
    }

    private suspend fun reportFailure(label: String, action: suspend () -> Unit): Boolean {
        return try { action(); true }
        catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) {
            Log.w("GALIAIS", label, e)
            onNotify("$label：${e.message ?: "请重试"}")
            false
        }
    }

    fun resetRuntimeState() {
        containerTunnelsFlow.value = emptyList()
        mergeActiveTunnels()
        syncedEnvironmentPayload = null
        syncedClaudeSecrets.clear()
        nativeTerminals.onLocalRuntimeDisconnected()
        transfersFlow.value = transfersFlow.value.map {
            if (it.active && !transferJobs.containsKey(it.id)) it.copy(phase = "failed", error = "运行环境已断开，请检查文件后重试") else it
        }
    }

    // ── 完整环境中心 ─────────────────────────────────────────────────────────

    private fun connectedClaudeChannels(): List<EngineKind> {
        val info = runtime.snapshot.value.engineInfo ?: return emptyList()
        val out = mutableListOf<EngineKind>()
        val keys = info.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val entry = info.optJSONObject(id) ?: continue
            if (entry.has("error")) continue
            val engine = EngineKind.of(id)
            if (engine.isClaudeFamily) out += engine
        }
        return out
    }

    fun clearSyncedClaudeSecrets(channelId: String) {
        syncedClaudeSecrets.remove(channelId)
    }

    fun syncClaudeSecretsForChannel(channelId: String) {
        syncedClaudeSecrets.remove(channelId)
        scope.launch {
            val secrets = settings.exportBucketSecretsJson(ENV_SECRET_BUCKET)
            syncClaudeSecretsIfNeeded(secrets, force = false)
        }
    }

    private suspend fun syncClaudeSecretsIfNeeded(secrets: JSONObject, force: Boolean = false) {
        val channels = connectedClaudeChannels()
        if (channels.isEmpty()) return
        val fingerprint = secrets.toString()
        for (channel in channels) {
            if (!force && syncedClaudeSecrets[channel.id] == fingerprint) continue
            runCatching {
                runtime.requestObject(channel, "env/syncSecrets", jsonOf("secrets" to secrets))
                syncedClaudeSecrets[channel.id] = fingerprint
            }.onFailure { err ->
                Log.w("GALIAIS", "同步 Claude (${channel.id}) 加密环境变量失败，将在下次启动时重试", err)
            }
        }
    }

    private fun commitEnv(transform: (EnvironmentHubConfig) -> EnvironmentHubConfig) {
        val next = transform(envConfigFlow.value)
        envConfigFlow.value = next
        settings.setEnvHubConfigJson(next.toJson().toString())
        if (runtime.snapshot.value.ready) {
            scope.launch { reportFailure("环境配置已保存，但同步失败") { syncEnvironmentNow() } }
        }
    }

    suspend fun syncEnvironmentNow(force: Boolean = false): JSONObject = envSyncMutex.withLock {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        syncingFlow.value = true
        try {
            val secrets = settings.exportBucketSecretsJson(ENV_SECRET_BUCKET)
            val payload = jsonOf(
                "config" to envConfigFlow.value.toJson(),
                "secrets" to secrets,
            )
            val fingerprint = payload.toString()
            if (!force && fingerprint == syncedEnvironmentPayload) {
                syncClaudeSecretsIfNeeded(secrets, force = false)
                return@withLock jsonOf("ok" to true)
            }
            val result = runtime.hubRequest("env/sync", payload, timeoutMs = 15_000)
            syncClaudeSecretsIfNeeded(secrets, force = force)
            runCatching { onReloadCodexMcp() }.onFailure { Log.w("GALIAIS", "Codex MCP 配置重载失败，环境同步不受影响", it) }
            syncedEnvironmentPayload = fingerprint
            envSyncErrorFlow.value = null
            result
        } catch (cancel: CancellationException) { throw cancel
        } catch (error: Exception) {
            envSyncErrorFlow.value = error.message ?: "同步失败，请重试"
            throw error
        } finally {
            syncingFlow.value = false
        }
    }

    suspend fun syncBeforeLaunch() {
        val config = envConfigFlow.value
        if (!runtime.hubAvailable) {
            check(config.vars.none { it.enabled } && config.extraPaths.isEmpty()) { "环境中心未就绪，无法应用当前环境变量" }
            return
        }
        syncEnvironmentNow()
    }

    suspend fun effectiveEnvironment(cwd: String?): JSONObject {
        syncBeforeLaunch()
        if (!runtime.hubAvailable) return JSONObject()
        return runtime.hubRequest("env/effective", jsonOf("cwd" to cwd), timeoutMs = 10_000).getJSONObject("env")
    }

    fun upsertEnvVar(entry: EnvVarEntry, secretPlain: String? = null, mirrorKey: String? = null) {
        validateEnvEntry(entry)
        require(envConfigFlow.value.vars.none { it.id != entry.id && it.key == entry.key && it.scope == entry.scope }) { "此范围内已存在同名变量，请编辑原条目" }
        val cleanMirror = mirrorKey?.trim()?.takeIf { it.isNotEmpty() && it != entry.key }
        if (cleanMirror != null) {
            validateEnvEntry(entry.copy(id = "", key = cleanMirror))
        }
        if (!entry.secret || secretPlain != null) settings.setExtensionSecret(ENV_SECRET_BUCKET, entry.id, secretPlain?.takeIf { entry.secret })
        val resolvedMirrorSecret = if (cleanMirror != null && entry.secret) {
            secretPlain ?: settings.extensionSecret(ENV_SECRET_BUCKET, entry.id)
        } else null
        commitEnv { cfg ->
            val cleaned = if (entry.secret) entry.copy(value = "") else entry
            val list = cfg.vars.filterNot { it.id == entry.id }.toMutableList()
            list += cleaned
            if (cleanMirror != null) {
                val existingIdx = list.indexOfFirst { it.key == cleanMirror && it.scope == entry.scope }
                val mirrorId = if (existingIdx >= 0) list[existingIdx].id else newId().take(10)
                if (!entry.secret || resolvedMirrorSecret != null) {
                    settings.setExtensionSecret(ENV_SECRET_BUCKET, mirrorId, resolvedMirrorSecret?.takeIf { entry.secret })
                }
                val mirrorEntry = EnvVarEntry(
                    id = mirrorId,
                    key = cleanMirror,
                    value = if (entry.secret) "" else entry.value,
                    secret = entry.secret,
                    enabled = entry.enabled,
                    scope = entry.scope,
                    note = if (existingIdx >= 0 && list[existingIdx].note.isNotBlank()) list[existingIdx].note else "与 ${entry.key} 联动同步",
                )
                if (existingIdx >= 0) list[existingIdx] = mirrorEntry else list += mirrorEntry
            }
            cfg.copy(vars = list)
        }
        onNotify(if (cleanMirror != null) "已保存并联动同步：${entry.key} · $cleanMirror" else "已保存环境变量：${entry.key}")
    }

    fun duplicateEnvVar(source: EnvVarEntry, targetScope: String) {
        require(targetScope == "global" || targetScope.startsWith("project:/")) { "请选择有效的目标范围" }
        require(envConfigFlow.value.vars.none { it.key == source.key && it.scope == targetScope }) { "目标范围已存在 ${source.key}" }
        val newEntryId = newId().take(10)
        val secretPlain = if (source.secret) settings.extensionSecret(ENV_SECRET_BUCKET, source.id) else null
        val cloned = source.copy(id = newEntryId, scope = targetScope, value = if (source.secret) "" else source.value)
        validateEnvEntry(cloned)
        if (source.secret && secretPlain != null) {
            settings.setExtensionSecret(ENV_SECRET_BUCKET, newEntryId, secretPlain)
        }
        commitEnv { cfg -> cfg.copy(vars = cfg.vars + cloned) }
        val label = if (targetScope == "global") "全局" else targetScope.removePrefix("project:").substringAfterLast('/')
        onNotify("已复制 ${source.key} 到「$label」")
    }

    fun batchSetEnabled(scopeFilter: String, enabled: Boolean): Int {
        var changed = 0
        commitEnv { cfg ->
            cfg.copy(
                vars = cfg.vars.map { item ->
                    val matches = when (scopeFilter) {
                        "all" -> true
                        "secret" -> item.secret
                        "disabled" -> !item.enabled
                        else -> item.scope == scopeFilter
                    }
                    if (matches && item.enabled != enabled) {
                        changed++
                        item.copy(enabled = enabled)
                    } else item
                },
            )
        }
        if (changed > 0) onNotify(if (enabled) "已启用 $changed 条环境变量" else "已停用 $changed 条环境变量")
        return changed
    }

    fun toggleEnvVar(id: String, enabled: Boolean) {
        commitEnv { cfg -> cfg.copy(vars = cfg.vars.map { if (it.id == id) it.copy(enabled = enabled) else it }) }
    }

    fun deleteEnvVar(id: String) {
        settings.setExtensionSecret(ENV_SECRET_BUCKET, id, null)
        commitEnv { cfg -> cfg.copy(vars = cfg.vars.filterNot { it.id == id }) }
        onNotify("已删除环境变量")
    }

    fun hasEnvSecret(id: String): Boolean = settings.hasExtensionSecret(ENV_SECRET_BUCKET, id)

    fun importDotEnv(rawText: String, scopeTag: String = "global", treatSensitiveAsSecret: Boolean = true): Int {
        val pairs = parseDotEnvLines(rawText)
        if (pairs.isEmpty()) return 0
        pairs.forEach { (key, value) -> validateEnvEntry(EnvVarEntry("", key, value, scope = scopeTag)) }
        require(pairs.none { (key, value) -> treatSensitiveAsSecret && isSensitiveEnvKey(key) && value.length > 8192 }) { "敏感值不能超过 8192 字符" }
        commitEnv { cfg ->
            val list = cfg.vars.toMutableList()
            for ((k, v) in pairs) {
                val existingIdx = list.indexOfFirst { it.key == k && it.scope == scopeTag }
                val isSecret = treatSensitiveAsSecret && isSensitiveEnvKey(k)
                val id = if (existingIdx >= 0) list[existingIdx].id else newId().take(10)
                val preservedNote = if (existingIdx >= 0) list[existingIdx].note else ""
                settings.setExtensionSecret(ENV_SECRET_BUCKET, id, v.takeIf { isSecret })
                val nextEntry = EnvVarEntry(id = id, key = k, value = if (isSecret) "" else v, secret = isSecret, enabled = true, scope = scopeTag, note = preservedNote)
                if (existingIdx >= 0) list[existingIdx] = nextEntry else list += nextEntry
            }
            cfg.copy(vars = list)
        }
        onNotify("已导入 ${pairs.size} 条环境变量")
        return pairs.size
    }

    suspend fun discoverLocalEnvironment(): LocalEnvDiscoveryResult {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        val res = runtime.hubRequest("env/discoverLocal", JSONObject(), timeoutMs = 10_000)
        return LocalEnvDiscoveryResult.fromJson(res)
    }

    suspend fun importLocalEnvFiles(
        paths: List<String>,
        scopeTag: String = "global",
        treatSensitiveAsSecret: Boolean = true,
    ): Int {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        val res = runtime.hubRequest("env/readLocalForImport", jsonOf("paths" to JSONArray(paths)), timeoutMs = 10_000)
        val items = res.arr("vars").objects()
        if (items.isEmpty()) return 0
        val parsed = items.map { obj ->
            Triple(
                obj.getString("key"),
                obj.optString("value", ""),
                obj.optString("sourceName", "本机配置"),
            )
        }
        parsed.forEach { (key, value, _) ->
            validateEnvEntry(EnvVarEntry("", key, value, scope = scopeTag))
            require(!(treatSensitiveAsSecret && isSensitiveEnvKey(key) && value.length > 8192)) { "敏感值不能超过 8192 字符：$key" }
        }
        commitEnv { cfg ->
            val list = cfg.vars.toMutableList()
            for ((k, v, src) in parsed) {
                val existingIdx = list.indexOfFirst { it.key == k && it.scope == scopeTag }
                val isSecret = treatSensitiveAsSecret && isSensitiveEnvKey(k)
                val id = if (existingIdx >= 0) list[existingIdx].id else newId().take(10)
                val note = if (existingIdx >= 0 && list[existingIdx].note.isNotBlank()) list[existingIdx].note else "导入自 $src"
                settings.setExtensionSecret(ENV_SECRET_BUCKET, id, v.takeIf { isSecret })
                val nextEntry = EnvVarEntry(id = id, key = k, value = if (isSecret) "" else v, secret = isSecret, enabled = true, scope = scopeTag, note = note)
                if (existingIdx >= 0) list[existingIdx] = nextEntry else list += nextEntry
            }
            cfg.copy(vars = list)
        }
        syncEnvironmentNow(force = true)
        onNotify("已加密导入 ${parsed.size} 条本机环境变量")
        return parsed.size
    }

    fun exportNonSecretDotEnv(scopeFilter: String? = null): String = buildString {
        envConfigFlow.value.vars
            .filter { scopeFilter == null || it.scope == scopeFilter }
            .forEach { v ->
                if (v.secret) appendLine("# ${v.key}=<encrypted-in-keystore>")
                else appendLine((if (v.enabled) "" else "# ") + v.key + "=" + encodeDotEnvValue(v.value))
            }
    }

    suspend fun updateShellAndGit(extraPaths: List<String>, aliases: List<ShellAlias>, shellSnippet: String, git: GitIdentityConfig) {
        require(extraPaths.all { it.isNotBlank() && it.none { c -> c in ":\r\n\u0000" } }) { "每行应为一个目录，不能包含冒号或控制字符" }
        require(aliases.all { Regex("^[A-Za-z0-9_.-]{1,40}$").matches(it.name) && it.command.isNotBlank() && it.command.none { c -> c in "\r\n\u0000" } }) { "别名应为 name=command，每行一条" }
        require(aliases.map { it.name }.distinct().size == aliases.size) { "别名重复" }
        require(shellSnippet.toByteArray(Charsets.UTF_8).size <= 8192 && '\u0000' !in shellSnippet) { "Shell 启动片段无效或超过 8 KB" }
        require(git.autoCrlf in setOf("", "true", "false", "input")) { "core.autocrlf 只能为 true、false 或 input" }
        require(git.gpgFormat in setOf("", "ssh", "openpgp")) { "gpg.format 只能为 ssh 或 openpgp" }
        require(git.commitGpgSign in setOf("", "true", "false")) { "commit.gpgsign 只能为 true 或 false" }
        require(git.signingKey.none { it in "\r\n\u0000" }) { "Git 签名密钥路径包含无效字符" }
        if (runtime.hubAvailable && shellSnippet.isNotBlank()) {
            runtime.hubRequest("env/validateShell", jsonOf("shellSnippet" to shellSnippet), timeoutMs = 10_000)
        }
        commitEnv { cfg ->
            cfg.copy(
                extraPaths = extraPaths.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
                aliases = aliases.filter { it.name.isNotBlank() && it.command.isNotBlank() },
                shellSnippet = shellSnippet,
                git = git,
            )
        }
        if (runtime.hubAvailable) {
            syncEnvironmentNow()
            onNotify("已保存并同步 Shell 与 Git 配置")
        } else {
            syncedEnvironmentPayload = null
            onNotify("已保存 Shell 与 Git 配置，启动运行环境后自动同步")
        }
    }

    suspend fun fetchRuntimeEnvSnapshotDetailed(cwd: String? = null): RuntimeEnvSnapshotResult {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        val res = runtime.hubRequest("env/snapshot", jsonOf("cwd" to cwd), timeoutMs = 10_000)
        return RuntimeEnvSnapshotResult.fromJson(res)
    }

    suspend fun fetchRuntimeEnvSnapshot(cwd: String? = null): List<RuntimeEnvEntry> =
        fetchRuntimeEnvSnapshotDetailed(cwd).entries

    suspend fun readProjectDotEnv(cwd: String): ProjectDotEnvSnapshot {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        val res = runtime.hubRequest("env/readDotEnv", jsonOf("cwd" to cwd), timeoutMs = 10_000)
        return ProjectDotEnvSnapshot(res.optBoolean("exists"), res.getString("content"), res.getString("revision"))
    }

    suspend fun writeProjectDotEnv(cwd: String, content: String, expectedRevision: String): String = scope.async {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        val res = runtime.hubRequest("env/writeDotEnv", jsonOf("cwd" to cwd, "content" to content, "expectedRevision" to expectedRevision), timeoutMs = 10_000)
        onNotify("已保存工作区 .env")
        res.getString("revision")
    }.await()

    // ── SSH 多密钥、主机簿、隧道与 SFTP ──────────────────────────────────────

    private fun persistHosts(list: List<SshHostConfig>) {
        sshHostsFlow.value = list
        settings.setSshHostsJson(JSONArray().apply { list.forEach { put(it.toJson()) } }.toString())
        if (runtime.snapshot.value.ready) {
            scope.launch { reportFailure("SSH 配置已保存，但同步失败") { syncSshNow() } }
        }
    }

    suspend fun syncSshNow(): JSONObject = sshSyncMutex.withLock {
        check(runtime.hubAvailable) { "请先启动本地运行环境" }
        val hostsArr = JSONArray().apply { sshHostsFlow.value.forEach { host ->
            put(host.toJson().put("nativeKeys", JSONArray(nativeSsh.pinnedKeys(host))))
        } }
        // 安全加固：绝不再向 Linux 容器磁盘落盘明文密码或私钥口令；原生 SSH/SFTP 直接从 Android Keystore 内存读取。
        val payload = jsonOf(
            "hosts" to hostsArr,
            "passwords" to JSONObject(),
            "keyPassphrases" to JSONObject(),
        )
        runtime.hubRequest("ssh/sync", payload, timeoutMs = 15_000)
    }

    fun upsertSshHost(host: SshHostConfig, passwordPlain: String? = null) {
        require(sshHostsFlow.value.none { it.id != host.id && it.alias.equals(host.alias, ignoreCase = true) }) { "SSH 别名已存在，请更换别名" }
        if (host.authType == "password" && !passwordPlain.isNullOrEmpty()) {
            settings.setExtensionSecret(SSH_SECRET_BUCKET, host.id, passwordPlain)
        } else if (host.authType != "password") {
            settings.setExtensionSecret(SSH_SECRET_BUCKET, host.id, null)
        }
        nativeSftp.closeHost(host.id)
        // 若主机别名发生修改，同步更新关联隧道预设的 alias，防止隧道失效
        val updatedTunnels = savedTunnelsFlow.value.map { t ->
            if (t.hostId == host.id && t.alias != host.alias) t.copy(alias = host.alias) else t
        }
        if (updatedTunnels != savedTunnelsFlow.value) {
            savedTunnelsFlow.value = updatedTunnels
            settings.setSshTunnelsJson(JSONArray().apply { updatedTunnels.forEach { put(it.toJson()) } }.toString())
        }
        persistHosts(sshHostsFlow.value.filterNot { it.id == host.id } + host)
        onNotify("已保存 SSH 主机 ${host.name} · ssh ${host.alias}")
    }

    fun deleteSshHost(id: String) {
        settings.setExtensionSecret(SSH_SECRET_BUCKET, id, null)
        nativeSftp.closeHost(id)
        hostTestsFlow.value = hostTestsFlow.value - id
        val orphanTunnels = savedTunnelsFlow.value.filter { it.hostId == id }
        val activeOrphans = activeTunnelsFlow.value.filter { it.hostId == id }
        if (orphanTunnels.isNotEmpty()) {
            val remaining = savedTunnelsFlow.value.filterNot { it.hostId == id }
            savedTunnelsFlow.value = remaining
            settings.setSshTunnelsJson(JSONArray().apply { remaining.forEach { put(it.toJson()) } }.toString())
        }
        if (activeOrphans.isNotEmpty()) {
            scope.launch {
                activeOrphans.forEach { t -> runCatching { stopTunnel(t.id) } }
            }
        }
        persistHosts(sshHostsFlow.value.filterNot { it.id == id })
        onNotify("已删除 SSH 主机")
    }

    fun hasSshPassword(hostId: String): Boolean = settings.hasExtensionSecret(SSH_SECRET_BUCKET, hostId)

    suspend fun testSshHost(host: SshHostConfig): SshHostTestResult {
        val parsed = nativeSsh.testHost(host, sshHostsFlow.value)
        hostTestsFlow.value = hostTestsFlow.value + (host.id to parsed)
        return parsed
    }

    suspend fun deployKeyToHost(host: SshHostConfig, keyName: String = "id_ed25519") {
        nativeSsh.deployPublicKey(host, sshHostsFlow.value, keyName)
        onNotify("已将公钥 $keyName 部署到 ${host.alias}，可切换到密钥登录")
    }

    suspend fun execSshCommand(host: SshHostConfig, command: String, remoteCwd: String = ""): SshExecResult =
        nativeSsh.execCommand(host, sshHostsFlow.value, command, remoteCwd, interactive = true, timeoutMs = 45_000)

    suspend fun refreshSshKeys(): List<SshKeyInfo> {
        val list = nativeSsh.listKeys()
        sshKeysFlow.value = list
        return list
    }

    suspend fun generateSshKey(name: String, type: String = "ed25519", comment: String = "galiais-mobile", passphrase: String = ""): SshKeyInfo? {
        val key = nativeSsh.generateKey(name, type, comment, passphrase)
        settings.setExtensionSecret(SSH_KEY_SECRET_BUCKET, name, passphrase)
        refreshSshKeys()
        onNotify("已生成密钥：$name")
        return key
    }

    suspend fun importSshKey(name: String, privateKey: String, publicKey: String = "", passphrase: String = ""): SshKeyInfo? {
        val key = nativeSsh.importKey(name, privateKey, publicKey, passphrase)
        settings.setExtensionSecret(SSH_KEY_SECRET_BUCKET, name, passphrase)
        refreshSshKeys()
        onNotify("已导入密钥：$name")
        return key
    }

    suspend fun deleteSshKey(name: String) {
        nativeSsh.deleteKey(name)
        if (runtime.hubAvailable) {
            runCatching { runtime.hubRequest("ssh/deleteKey", jsonOf("name" to name), timeoutMs = 8_000) }
        }
        settings.setExtensionSecret(SSH_KEY_SECRET_BUCKET, name, null)
        refreshSshKeys()
        onNotify("已删除密钥：$name")
    }

    fun hasSshKeyPassphrase(name: String) = settings.hasExtensionSecret(SSH_KEY_SECRET_BUCKET, name)

    suspend fun saveSshKeyPassphrase(name: String, passphrase: String) {
        if (passphrase.isNotEmpty()) nativeSsh.verifyKeyPassphrase(name, passphrase)
        settings.setExtensionSecret(SSH_KEY_SECRET_BUCKET, name, passphrase)
        onNotify(if (passphrase.isEmpty()) "已清除密钥口令" else "已验证并加密保存密钥口令")
    }

    suspend fun knownHosts(): List<SshKnownHost> = nativeSsh.listKnownHosts()

    suspend fun removeKnownHost(id: String) {
        nativeSsh.removeKnownHost(id)
        if (runtime.hubAvailable) syncSshNow()
    }

    // ── SSH 隧道（-L / -R 原生 JSch 无需本地 Linux，-D SOCKS5 使用容器 OpenSSH） ─────

    fun saveTunnelPreset(preset: SshTunnelPreset) {
        val next = savedTunnelsFlow.value.filterNot { it.id == preset.id } + preset
        savedTunnelsFlow.value = next
        settings.setSshTunnelsJson(JSONArray().apply { next.forEach { put(it.toJson()) } }.toString())
        onNotify("已保存隧道配置：${preset.name}")
    }

    fun deleteTunnelPreset(id: String) {
        scope.launch {
            reportFailure("删除隧道失败") {
                stopTunnel(id)
                val next = savedTunnelsFlow.value.filterNot { it.id == id }
                settings.setSshTunnelsJson(JSONArray().apply { next.forEach { put(it.toJson()) } }.toString())
                savedTunnelsFlow.value = next
            }
        }
    }

    suspend fun refreshActiveTunnels() {
        if (runtime.hubAvailable) {
            val res = runtime.hubRequest("ssh/listTunnels", JSONObject(), timeoutMs = 10_000)
            containerTunnelsFlow.value = res.arr("tunnels").objects().mapNotNull { runCatching { SshActiveTunnel.fromJson(it) }.getOrNull() }
        }
        mergeActiveTunnels()
    }

    suspend fun startTunnel(preset: SshTunnelPreset) {
        val host = sshHostsFlow.value.firstOrNull { it.id == preset.hostId } ?: error("未找到关联的 SSH 主机配置")
        if (preset.mode == "local" || preset.mode == "remote") {
            nativeSsh.startNativeTunnel(preset, host, sshHostsFlow.value)
            mergeActiveTunnels()
            onNotify("原生隧道已启动：${preset.name}")
            return
        }
        check(runtime.hubAvailable) { "SOCKS5 动态代理 -D 需要本地运行环境。-L 和 -R 端口转发可直接运行" }
        val sync = syncSshNow()
        val pins = nativeSsh.pinnedKeys(host)
        check(pins.isEmpty() || sync.optBoolean("nativeHostKeyChecking")) { "当前 SSH 运行环境不支持原生公钥校验" }
        val password = if (host.authType == "password") settings.extensionSecret(SSH_SECRET_BUCKET, host.id) else null
        val keyPassphrase = host.keyName.takeIf { it.isNotBlank() }?.let { settings.extensionSecret(SSH_KEY_SECRET_BUCKET, it) }
        val tunnelPayload = jsonOf(
            "id" to preset.id,
            "hostId" to preset.hostId,
            "alias" to preset.alias,
            "nativeKeys" to JSONArray(pins),
            "mode" to preset.mode,
            "localPort" to preset.localPort,
            "remoteHost" to preset.remoteHost,
            "remotePort" to preset.remotePort,
        ).apply {
            if (!password.isNullOrEmpty()) put("password", password)
            if (!keyPassphrase.isNullOrEmpty()) put("keyPassphrase", keyPassphrase)
        }
        runtime.hubRequest(
            "ssh/startTunnel",
            tunnelPayload,
            timeoutMs = 20_000,
        )
        refreshActiveTunnels()
        onNotify("隧道已启动：${preset.name}")
    }

    suspend fun stopTunnel(id: String) {
        nativeSsh.stopNativeTunnel(id)
        if (containerTunnelsFlow.value.any { it.id == id } && runtime.hubAvailable) {
            runtime.hubRequest("ssh/stopTunnel", jsonOf("id" to id), timeoutMs = 10_000)
            refreshActiveTunnels()
        } else {
            mergeActiveTunnels()
        }
    }

    // ── SFTP 远端文件浏览器（基于原生连接复用池，不依赖本地 Linux 运行时） ──────────

    private fun resolveLocalTransferFile(path: String): File {
        val clean = path.trim()
        require(clean.isNotEmpty() && !clean.contains('\u0000')) { "无效的本地传输路径" }
        val mode = settings.state.value.effectiveRuntimeMode.ifBlank { RUNTIME_MODE_ROOT }
        val root = LinuxRuntime(runtime.app, mode).root
        val rootCanon = root.canonicalFile
        if (clean == root.path || clean.startsWith(root.path + "/")) {
            return com.galiais.agent.engine.fs.LocalFsHelper.resolveGuestPath(root, clean.removePrefix(root.path))
        }
        if (clean.startsWith("/storage/") || clean.startsWith("/sdcard/")) {
            val sdcardCanon = android.os.Environment.getExternalStorageDirectory().canonicalFile
            val normalized = clean.replace(Regex("^/sdcard(?=/|$)"), sdcardCanon.path)
            val cand = File(normalized).canonicalFile
            require(cand.path == sdcardCanon.path || cand.path.startsWith(sdcardCanon.path + File.separator) || cand.path.startsWith("/storage/")) {
                "拒绝访问存储目录之外的路径：$path"
            }
            return cand
        }
        val filesCanon = runtime.app.filesDir.canonicalFile
        if (clean.startsWith(runtime.app.filesDir.absolutePath + "/") || clean.startsWith(filesCanon.path + "/")) {
            val cand = File(clean).canonicalFile
            require(cand.path == rootCanon.path || cand.path.startsWith(rootCanon.path + File.separator)) {
                "拒绝访问应用私有目录，仅限容器与共享存储：$path"
            }
            return cand
        }
        return com.galiais.agent.engine.fs.LocalFsHelper.resolveGuestPath(root, clean)
    }

    suspend fun sftpList(host: SshHostConfig, remotePath: String = "."): Pair<String, List<SshRemoteEntry>> =
        nativeSftp.list(host, sshHostsFlow.value, remotePath)

    private fun acceptTransfer(transfer: SftpTransfer) {
        transfersFlow.value = synchronized(transferJobs) {
            (transfersFlow.value.filterNot { it.id == transfer.id } + transfer).takeLast(20)
        }
    }

    suspend fun refreshTransfers() {
        if (!runtime.hubAvailable) return
        val result = runtime.hubRequest("ssh/transfers", JSONObject(), timeoutMs = 10_000)
        val remoteTransfers = result.arr("transfers").objects().map(SftpTransfer::fromJson)
        val nativeOnly = transfersFlow.value.filter { it.id.startsWith("nat-") }
        transfersFlow.value = (remoteTransfers + nativeOnly).takeLast(20)
    }

    suspend fun startTransfer(host: SshHostConfig, direction: String, localPath: String, remotePath: String) {
        val transferId = "nat-${newId().take(8)}"
        val name = if (direction == "upload") localPath.trimEnd('/').substringAfterLast('/') else remotePath.trimEnd('/').substringAfterLast('/')
        val initial = SftpTransfer(
            id = transferId,
            hostId = host.id,
            direction = direction,
            localPath = localPath,
            remotePath = remotePath,
            phase = "running",
            progressPercent = 0,
            progressLabel = name,
            error = null,
            resultPath = null,
        )
        acceptTransfer(initial)
        val cancelFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val job = scope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                if (direction == "upload") {
                    val srcFile = resolveLocalTransferFile(localPath)
                    require(srcFile.exists()) { "本地文件不存在：$localPath" }
                    if (srcFile.isDirectory) {
                        val (children, skipped) = planDirectoryUpload(srcFile) {
                            if (cancelFlag.get()) throw CancellationException("用户已取消")
                        }
                        val total = children.size.coerceAtLeast(1)
                        val baseRemote = "${remotePath.trimEnd('/')}/${srcFile.name}"
                        nativeSftp.mkdirs(host, sshHostsFlow.value, baseRemote)
                        children.forEachIndexed { idx, file ->
                            if (cancelFlag.get()) throw CancellationException("用户已取消")
                            val relDir = file.parentFile?.relativeTo(srcFile)?.path?.replace('\\', '/').orEmpty()
                            val targetDir = if (relDir.isEmpty()) baseRemote else "$baseRemote/$relDir"
                            if (file.isDirectory) {
                                nativeSftp.mkdirs(host, sshHostsFlow.value, "$targetDir/${file.name}")
                                return@forEachIndexed
                            }
                            nativeSftp.uploadFile(host, sshHostsFlow.value, file, targetDir, cancelled = cancelFlag) { pct ->
                                val overall = ((idx * 100 + pct) / total).coerceIn(0, 100)
                                acceptTransfer(initial.copy(progressPercent = overall, progressLabel = "${file.name} · ${idx + 1}/$total"))
                            }
                        }
                        if (skipped.isNotEmpty()) {
                            val detail = "部分完成，超过遍历预算。跳过路径包括：" + skipped.joinToString("、")
                            acceptTransfer(initial.copy(phase = "failed", error = detail, resultPath = baseRemote))
                            onNotify(detail)
                            return@launch
                        }
                        acceptTransfer(initial.copy(phase = "completed", progressPercent = 100, resultPath = baseRemote))
                    } else {
                        val dest = nativeSftp.uploadFile(host, sshHostsFlow.value, srcFile, remotePath, cancelled = cancelFlag) { pct ->
                            acceptTransfer(initial.copy(progressPercent = pct, progressLabel = srcFile.name))
                        }
                        acceptTransfer(initial.copy(phase = "completed", progressPercent = 100, resultPath = dest))
                    }
                    onNotify("上传完成：$name")
                } else {
                    val destDir = resolveLocalTransferFile(localPath).apply { mkdirs() }
                    val safeFileName = com.galiais.agent.engine.fs.ExternalStorageBridge.sanitizeFilename(name.ifBlank { "download.bin" })
                    val destFile = File(destDir, safeFileName)
                    val dirCanon = destDir.canonicalPath.trimEnd(File.separatorChar)
                    val dstCanon = destFile.canonicalPath
                    check(dstCanon.startsWith(dirCanon + File.separatorChar)) { "检测到非法下载文件名，已拦截：$name" }
                    nativeSftp.downloadFile(host, sshHostsFlow.value, remotePath, destFile, cancelled = cancelFlag) { pct ->
                        acceptTransfer(initial.copy(progressPercent = pct, progressLabel = safeFileName))
                    }
                    acceptTransfer(initial.copy(phase = "completed", progressPercent = 100, resultPath = destFile.absolutePath))
                    onNotify("已下载：$safeFileName")
                }
            } catch (_: CancellationException) {
                acceptTransfer(initial.copy(phase = "cancelled", error = "用户已取消"))
            } catch (e: Exception) {
                acceptTransfer(initial.copy(phase = "failed", error = e.message ?: "传输失败"))
            } finally {
                transferJobs.remove(transferId)
            }
        }
        transferJobs[transferId] = job to cancelFlag
        job.start()
    }

    suspend fun cancelTransfer(id: String) {
        val pair = transferJobs.remove(id)
        if (pair != null) {
            pair.second.set(true)
            pair.first.cancel()
            return
        }
        if (runtime.hubAvailable) {
            runtime.hubRequest("ssh/cancelTransfer", jsonOf("id" to id), timeoutMs = 10_000)
        }
    }

    suspend fun sftpRename(host: SshHostConfig, path: String, newName: String) {
        nativeSftp.rename(host, sshHostsFlow.value, path, newName)
    }

    suspend fun sftpChmod(host: SshHostConfig, path: String, mode: String) {
        nativeSftp.chmod(host, sshHostsFlow.value, path, mode)
    }

    suspend fun sftpReadText(host: SshHostConfig, path: String): SftpEditorDocument =
        nativeSftp.readText(host, sshHostsFlow.value, path)

    suspend fun sftpWriteText(host: SshHostConfig, path: String, content: String, revision: String, encoding: SftpEncoding): String =
        nativeSftp.writeText(host, sshHostsFlow.value, path, content, revision, encoding)

    suspend fun sftpMkdir(host: SshHostConfig, remotePath: String) {
        nativeSftp.mkdir(host, sshHostsFlow.value, remotePath)
        onNotify("已创建远端文件夹")
    }

    suspend fun sftpDelete(host: SshHostConfig, remotePath: String, directory: Boolean) {
        nativeSftp.deleteRecursive(host, sshHostsFlow.value, remotePath, directory)
        onNotify("已删除远端项目")
    }

    companion object {
        const val ENV_SECRET_BUCKET = "envhub"
        const val SSH_SECRET_BUCKET = "sshhost"
        const val SSH_KEY_SECRET_BUCKET = "sshkey"
    }
}

internal fun planDirectoryUpload(
    root: File,
    maxDepth: Int = 64,
    maxEntries: Int = 50_000,
    checkCancelled: () -> Unit = {},
): Pair<List<File>, List<String>> {
    val entries = mutableListOf<File>()
    val skipped = mutableListOf<String>()
    val visitedInodes = HashSet<Pair<Long, Long>>()
    val visitedPaths = HashSet<String>()
    var scanned = 0
    fun skip(file: File) {
        if (skipped.size < 5) skipped += file.relativeTo(root).path
    }
    fun walk(dir: File, depth: Int) {
        val (link, inode) = com.galiais.agent.engine.fs.LocalFsHelper.lstatIdentity(dir)
        if (link || (inode != null && !visitedInodes.add(inode))) return
        if (inode == null && !visitedPaths.add(dir.canonicalPath)) return
        java.nio.file.Files.newDirectoryStream(dir.toPath()).use { stream ->
            for (path in stream) {
                checkCancelled()
                val file = path.toFile()
                if (scanned >= maxEntries) {
                    skip(file)
                    break
                }
                scanned++
                if (java.nio.file.Files.isSymbolicLink(path)) continue
                if (file.isDirectory) {
                    if (depth >= maxDepth) skip(file) else {
                        entries += file
                        walk(file, depth + 1)
                    }
                } else if (file.isFile) entries += file
            }
        }
    }
    walk(root, 0)
    return entries to skipped
}
