package com.galiais.agent.engine.server

import com.galiais.agent.engine.PREVIOUS_NAMESPACE
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

val DEFAULT_BASIC_TOOLS = setOf(
    "fs_acl_info", "fs_list", "fs_stat", "fs_read_text", "fs_write_text", "fs_replace_text",
    "fs_search", "fs_mkdir", "fs_copy", "fs_move", "fs_delete", "fs_hash", "zip_list",
    "zip_read_text", "zip_verify", "apk_inspect", "device_info", "file_prepare_download",
    "file_prepare_upload", "file_query_transfer", "file_cancel_transfer",
)
val ALL_MCP_TOOLS = DEFAULT_BASIC_TOOLS + setOf(
    "fs_read_bytes", "fs_write_bytes", "zip_extract", "zip_create", "app_list", "mobile_status",
    "mobile_ui_tree", "mobile_screenshot", "mobile_tap", "mobile_type", "shell_exec",
)

enum class PathAccessMode(val id: String, val label: String) {
    READ_ONLY("ro", "只读"), READ_WRITE("rw", "读写"), DENY("deny", "禁止访问")
}
data class PathAclRule(val id: String, val path: String, val mode: PathAccessMode, val enabled: Boolean = true)
data class McpClientToken(
    val id: String, val name: String, val tokenHashSha256: String, val preview: String,
    val createdAtMs: Long, val lastUsedAtMs: Long = 0L,
)
enum class McpToolPreset(val id: String, val label: String) {
    ALL("all", "全部开启"), BASIC_ONLY("basic", "仅基础"), CUSTOM("custom", "自定义")
}
enum class McpAuditStatus { RUNNING, SUCCESS, ERROR }
data class McpAuditEntry(
    val id: String, val toolName: String, val clientName: String, val argsSummary: String,
    val status: McpAuditStatus, val startedAtMs: Long, val durationMs: Long = 0L, val resultSummary: String = "",
)
data class McpServerConfig(
    val port: Int = 18765, val bindLan: Boolean = false, val homeDir: String = "/home/agent/workspace",
    val authEnabled: Boolean = true, val keepAliveBall: Boolean = false,
    val toolPreset: McpToolPreset = McpToolPreset.BASIC_ONLY, val enabledTools: Set<String> = DEFAULT_BASIC_TOOLS,
    val rules: List<PathAclRule> = emptyList(), val defaultAllowOtherPaths: PathAccessMode = PathAccessMode.DENY,
)
data class AclDecision(val allowed: Boolean, val reason: String, val matchedRule: String)

internal fun obj(vararg fields: Pair<String, Any?>) = JSONObject().apply {
    fields.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) }
}
internal fun JSONArray.strings() = (0 until length()).map { getString(it) }
private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
internal val serverRandom = SecureRandom()
internal fun secret(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(serverRandom::nextBytes))
internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
internal fun digest(value: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
internal fun File.inside(root: File) = toPath().startsWith(root.toPath())
internal fun atomicFile(target: File, write: (File) -> Unit) {
    val parent = requireNotNull(target.absoluteFile.parentFile)
    val temp = Files.createTempFile(parent.toPath(), ".galiais-stage-", ".tmp").toFile()
    try {
        write(temp)
        Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        temp.delete()
    }
}

private fun checkedPath(raw: String): File {
    require(raw.isNotBlank() && '\u0000' !in raw && File(raw).isAbsolute) { "Invalid absolute path" }
    return File(raw).canonicalFile
}

private fun PathAclRule.json() = obj("id" to id, "path" to path, "mode" to mode.id, "enabled" to enabled)
private fun McpClientToken.json() = obj(
    "id" to id, "name" to name, "hash" to tokenHashSha256, "preview" to preview,
    "created" to createdAtMs, "used" to lastUsedAtMs,
)
private fun McpServerConfig.json() = obj(
    "port" to port, "lan" to bindLan, "home" to homeDir, "auth" to authEnabled, "ball" to keepAliveBall,
    "preset" to toolPreset.id, "tools" to JSONArray(enabledTools), "rules" to JSONArray(rules.map { it.json() }),
    "default" to defaultAllowOtherPaths.id,
)
private fun mode(id: String) = PathAccessMode.entries.first { it.id == id }
private fun JSONObject.parseConfig() = McpServerConfig(
    getInt("port"), getBoolean("lan"), getString("home"), getBoolean("auth"), getBoolean("ball"),
    McpToolPreset.entries.first { it.id == getString("preset") }, getJSONArray("tools").strings().toSet(),
    getJSONArray("rules").objects().map {
        PathAclRule(it.getString("id"), it.getString("path"), mode(it.getString("mode")), it.getBoolean("enabled"))
    }, mode(getString("default")),
)
private fun McpServerConfig.validated(): McpServerConfig {
    require(port in 0..65535 && enabledTools.all { it in ALL_MCP_TOOLS })
    require(rules.distinctBy { it.id }.size == rules.size)
    return copy(homeDir = checkedPath(homeDir).path, rules = rules.map { it.copy(path = checkedPath(it.path).path) },
        enabledTools = enabledTools.toSet())
}

internal fun isProtected(file: File): Boolean {
    val p = file.path
    if (file.toPath().any { it.toString().startsWith(".galiais-stage-") || it.toString().startsWith(".$PREVIOUS_NAMESPACE-stage-") }) return true
    if (listOf("/proc", "/sys", "/dev", "/data/misc/keystore").any { file.inside(File(it)) }) return true
    if (Regex("""^/data/(?:data|user(?:_de)?/\d+)/com\.galiais\.agent(?:\.acceptance)?/(?:shared_prefs|databases|no_backup|files/(?:mcp-tokens\.json|archive-passwords\.json|remote-mounts\.json|mobile-server|vm-runtime))(?:/|$)""").containsMatchIn(p)) return true
    if (Regex("""^/data/(?:data|user(?:_de)?/\d+)/com\.galiais\.agent(?:\.acceptance)?/files/(?:linux|linux-proot)(?:/(?!home/agent/(?!\.)[^/]+)|$)""").containsMatchIn(p)) return true
    return Regex("""^/data/(?:data|user(?:_de)?/\d+)/com\.galiais\.agent(?:\.acceptance)?/files/lx(?:/(?![a-z0-9_-]+/home/agent/(?!\.)[^/]+)|$)""").containsMatchIn(p)
}

class McpAclStore(private val storageFile: File) {
    private val configs = MutableStateFlow(McpServerConfig())
    val configFlow = configs.asStateFlow()
    val config: McpServerConfig get() = configs.value
    private val clients = MutableStateFlow<List<McpClientToken>>(emptyList())
    val tokens = clients.asStateFlow()
    private val log = MutableStateFlow<List<McpAuditEntry>>(emptyList())
    val auditLog = log.asStateFlow()
    @Volatile var configCorrupted = false
        private set

    init {
        if (Files.exists(storageFile.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            try {
                val json = JSONObject(storageFile.readText())
                val cfg = json.getJSONObject("config").parseConfig().validated()
                val saved = json.getJSONArray("tokens").objects().map {
                    McpClientToken(it.getString("id"), it.getString("name"), it.getString("hash"),
                        it.getString("preview"), it.getLong("created"), it.getLong("used"))
                }
                require(saved.size <= 32 && saved.all { it.tokenHashSha256.matches(Regex("[0-9a-f]{64}")) })
                configCorrupted = json.getBoolean("corrupted")
                clients.value = saved
                configs.value = cfg
            } catch (_: Exception) {
                configCorrupted = true
            }
        }
    }

    private fun persist(cfg: McpServerConfig, list: List<McpClientToken>, corrupted: Boolean) {
        storageFile.absoluteFile.parentFile?.mkdirs()
        val data = obj("config" to cfg.json(), "tokens" to JSONArray(list.map { it.json() }), "corrupted" to corrupted)
        atomicFile(storageFile) { f -> f.outputStream().use { it.write(data.toString().toByteArray()); it.fd.sync() } }
        configCorrupted = corrupted
        clients.value = list
        configs.value = cfg
    }

    @Synchronized fun saveConfig(config: McpServerConfig) = persist(config.validated(), clients.value, false)
    @Synchronized fun addRule(rule: PathAclRule) = saveConfig(config.copy(rules = config.rules + rule))
    @Synchronized fun removeRule(id: String) = saveConfig(config.copy(rules = config.rules.filterNot { it.id == id }))
    @Synchronized fun moveRule(fromIdx: Int, toIdx: Int) {
        val reordered = config.rules.toMutableList()
        reordered.add(toIdx, reordered.removeAt(fromIdx))
        saveConfig(config.copy(rules = reordered))
    }
    @Synchronized fun updateRuleMode(id: String, mode: PathAccessMode) = saveConfig(config.copy(
        rules = config.rules.map { if (it.id == id) it.copy(mode = mode) else it },
    ))

    internal fun protected(file: File) = file == storageFile.canonicalFile || isProtected(file)
    @Synchronized fun evaluatePath(rawPath: String, requireWrite: Boolean): AclDecision {
        val file = try { checkedPath(rawPath) } catch (_: Exception) {
            return AclDecision(false, "Invalid path", "invalid")
        }
        if (protected(file)) return AclDecision(false, "Protected path", "protected")
        val homeFile = runCatching { checkedPath(config.homeDir) }.getOrElse { File(config.homeDir) }
        if (file.inside(homeFile)) {
            if (!configCorrupted) {
                val subRule = config.rules.firstOrNull { it.enabled && File(it.path).inside(homeFile) && file.inside(File(it.path)) }
                if (subRule != null) {
                    val allowed = subRule.mode == PathAccessMode.READ_WRITE || (!requireWrite && subRule.mode == PathAccessMode.READ_ONLY)
                    return AclDecision(allowed, subRule.mode.label, subRule.id)
                }
            }
            return AclDecision(true, "Home", "home")
        }
        if (configCorrupted) return AclDecision(false, "Corrupt configuration", "corrupted")
        val rule = config.rules.firstOrNull { it.enabled && file.inside(File(it.path)) }
        val access = rule?.mode ?: config.defaultAllowOtherPaths
        return AclDecision(access == PathAccessMode.READ_WRITE || (!requireWrite && access == PathAccessMode.READ_ONLY),
            access.label, rule?.id ?: "default")
    }

    fun enabledTools(): Set<String> = when (config.toolPreset) {
        McpToolPreset.ALL -> ALL_MCP_TOOLS
        McpToolPreset.BASIC_ONLY -> DEFAULT_BASIC_TOOLS
        McpToolPreset.CUSTOM -> config.enabledTools.intersect(ALL_MCP_TOOLS)
    }

    @Synchronized fun createToken(name: String): Pair<McpClientToken, String> {
        require(name.isNotBlank() && name.length <= 128 && clients.value.size < 32)
        val raw = secret()
        val token = McpClientToken(UUID.randomUUID().toString(), name, digest(raw).hex(),
            "…${raw.takeLast(4)}", System.currentTimeMillis())
        persist(config, clients.value + token, configCorrupted)
        return token to raw
    }
    @Synchronized fun revokeToken(id: String) = persist(config, clients.value.filterNot { it.id == id }, configCorrupted)
    @Synchronized fun authenticateBearer(header: String?): McpClientToken? {
        if (header == null || !header.startsWith("Bearer ", true)) return null
        val hash = digest(header.substring(7)).hex().toByteArray()
        val client = clients.value.firstOrNull { MessageDigest.isEqual(hash, it.tokenHashSha256.toByteArray()) } ?: return null
        val now = System.currentTimeMillis()
        val used = client.copy(lastUsedAtMs = now)
        val list = clients.value.map { if (it.id == used.id) used else it }
        // The first use is durable. Coalesce subsequent disk writes while keeping live status current.
        if (client.lastUsedAtMs / 60_000 != now / 60_000) persist(config, list, configCorrupted) else clients.value = list
        return used
    }
    @Synchronized fun recordStart(toolName: String, clientName: String, argsSummary: String): String {
        val id = UUID.randomUUID().toString()
        val entry = McpAuditEntry(id, toolName.take(100), clientName, argsSummary.take(256),
            McpAuditStatus.RUNNING, System.currentTimeMillis())
        log.value = (listOf(entry) + log.value).take(200)
        return id
    }
    @Synchronized fun recordFinish(id: String, status: McpAuditStatus, resultSummary: String) {
        log.value = log.value.map {
            if (it.id == id) it.copy(status = status, durationMs = (System.currentTimeMillis() - it.startedAtMs).coerceAtLeast(0),
                resultSummary = resultSummary.take(256)) else it
        }
    }
    @Synchronized fun clearFinishedLogs() { log.value = log.value.filter { it.status == McpAuditStatus.RUNNING } }
}
