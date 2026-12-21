package com.galiais.agent.engine

import androidx.compose.runtime.Immutable

import org.json.JSONArray
import org.json.JSONObject

/** 单条托管环境变量（支持全局或按项目生效、Keystore 加密 Secret 与独立开关）。 */
@Immutable
data class EnvVarEntry(
    val id: String,
    val key: String,
    val value: String = "",
    val secret: Boolean = false,
    val enabled: Boolean = true,
    val scope: String = "global", // "global" | "project:/abs/path"
    val note: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("key", key)
        .put("value", if (secret) "" else value)
        .put("secret", secret)
        .put("enabled", enabled)
        .put("scope", scope)
        .put("note", note)

    companion object {
        fun fromJson(obj: JSONObject) = EnvVarEntry(
            id = obj.getString("id"),
            key = obj.getString("key"),
            value = obj.optString("value", ""),
            secret = obj.optBoolean("secret", false),
            enabled = obj.optBoolean("enabled", true),
            scope = obj.optString("scope", "global"),
            note = obj.optString("note", ""),
        )
    }
}

@Immutable
data class ShellAlias(val name: String, val command: String) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("command", command)
    companion object {
        fun fromJson(obj: JSONObject) = ShellAlias(obj.getString("name"), obj.optString("command", ""))
    }
}

@Immutable
data class GitIdentityConfig(
    val userName: String = "",
    val userEmail: String = "",
    val defaultBranch: String = "",
    val autoCrlf: String = "",
    val signingKey: String = "",
    val gpgFormat: String = "", // "" | "ssh" | "openpgp"
    val commitGpgSign: String = "", // "" | "true" | "false"
) {
    val isEmpty: Boolean
        get() = userName.isBlank() && userEmail.isBlank() && defaultBranch.isBlank() &&
            autoCrlf.isBlank() && signingKey.isBlank() && gpgFormat.isBlank() && commitGpgSign.isBlank()

    fun toJson(): JSONObject = JSONObject()
        .put("userName", userName)
        .put("userEmail", userEmail)
        .put("defaultBranch", defaultBranch)
        .put("autoCrlf", autoCrlf)
        .put("signingKey", signingKey)
        .put("gpgFormat", gpgFormat)
        .put("commitGpgSign", commitGpgSign)

    companion object {
        fun fromJson(obj: JSONObject?) = if (obj == null) GitIdentityConfig() else GitIdentityConfig(
            userName = obj.optString("userName", ""),
            userEmail = obj.optString("userEmail", ""),
            defaultBranch = obj.optString("defaultBranch", ""),
            autoCrlf = obj.optString("autoCrlf", ""),
            signingKey = obj.optString("signingKey", ""),
            gpgFormat = obj.optString("gpgFormat", ""),
            commitGpgSign = obj.optString("commitGpgSign", ""),
        )
    }
}

/** 完整开发环境配置：环境变量、加密 Secret、自定义 PATH、Shell 别名/启动片段与 Git 全局身份。 */
@Immutable
data class EnvironmentHubConfig(
    val vars: List<EnvVarEntry> = emptyList(),
    val extraPaths: List<String> = emptyList(),
    val aliases: List<ShellAlias> = emptyList(),
    val shellSnippet: String = "",
    val git: GitIdentityConfig = GitIdentityConfig(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("vars", JSONArray().apply { vars.forEach { put(it.toJson()) } })
        .put("extraPaths", JSONArray(extraPaths))
        .put("aliases", JSONArray().apply { aliases.forEach { put(it.toJson()) } })
        .put("shellSnippet", shellSnippet)
        .put("git", git.toJson())

    companion object {
        fun fromJson(raw: String?): EnvironmentHubConfig {
            if (raw.isNullOrBlank()) return EnvironmentHubConfig()
            return try {
                val obj = JSONObject(raw)
                EnvironmentHubConfig(
                    vars = obj.arr("vars").objects().mapNotNull { runCatching { EnvVarEntry.fromJson(it) }.getOrNull() },
                    extraPaths = obj.arr("extraPaths").strings(),
                    aliases = obj.arr("aliases").objects().mapNotNull { runCatching { ShellAlias.fromJson(it) }.getOrNull() },
                    shellSnippet = obj.optString("shellSnippet", ""),
                    git = GitIdentityConfig.fromJson(obj.optJSONObject("git")),
                )
            } catch (_: Exception) {
                EnvironmentHubConfig()
            }
        }
    }
}

@Immutable
data class RuntimeEnvEntry(
    val key: String,
    val value: String,
    val masked: Boolean,
    val source: String = "system", // "global" | "project" | "local_file" | "toolchain" | "system"
    val sourceDetail: String = "",
    val overridden: Boolean = false,
    val overriddenFrom: String = "",
) {
    companion object {
        fun fromJson(obj: JSONObject) = RuntimeEnvEntry(
            key = obj.getString("key"),
            value = obj.optString("value", ""),
            masked = obj.optBoolean("masked", false),
            source = obj.optString("source", "system").ifBlank { "system" },
            sourceDetail = obj.optString("sourceDetail", ""),
            overridden = obj.optBoolean("overridden", false),
            overriddenFrom = obj.optString("overriddenFrom", ""),
        )
    }
}

@Immutable
data class RuntimePathEntry(
    val dir: String,
    val exists: Boolean,
    val source: String = "system", // "user" | "toolchain" | "system"
) {
    companion object {
        fun fromJson(obj: JSONObject) = RuntimePathEntry(
            dir = obj.optString("dir", ""),
            exists = obj.optBoolean("exists", false),
            source = obj.optString("source", "system").ifBlank { "system" },
        )
    }
}

@Immutable
data class RuntimeEnvSummary(
    val total: Int = 0,
    val global: Int = 0,
    val project: Int = 0,
    val localFile: Int = 0,
    val toolchain: Int = 0,
    val system: Int = 0,
    val secretCount: Int = 0,
    val overriddenCount: Int = 0,
) {
    companion object {
        fun fromJson(obj: JSONObject?) = if (obj == null) RuntimeEnvSummary() else RuntimeEnvSummary(
            total = obj.optInt("total", 0),
            global = obj.optInt("global", 0),
            project = obj.optInt("project", 0),
            localFile = obj.optInt("localFile", 0),
            toolchain = obj.optInt("toolchain", 0),
            system = obj.optInt("system", 0),
            secretCount = obj.optInt("secretCount", 0),
            overriddenCount = obj.optInt("overriddenCount", 0),
        )
    }
}

@Immutable
data class RuntimeEnvSnapshotResult(
    val entries: List<RuntimeEnvEntry> = emptyList(),
    val pathEntries: List<RuntimePathEntry> = emptyList(),
    val summary: RuntimeEnvSummary = RuntimeEnvSummary(),
) {
    companion object {
        fun fromJson(obj: JSONObject): RuntimeEnvSnapshotResult {
            val entries = obj.arr("entries").objects().mapNotNull { runCatching { RuntimeEnvEntry.fromJson(it) }.getOrNull() }
            val pathEntries = obj.arr("pathEntries").objects().mapNotNull { runCatching { RuntimePathEntry.fromJson(it) }.getOrNull() }
            val summary = if (obj.has("summary")) RuntimeEnvSummary.fromJson(obj.optJSONObject("summary"))
            else RuntimeEnvSummary(total = entries.size, secretCount = entries.count { it.masked })
            return RuntimeEnvSnapshotResult(entries = entries, pathEntries = pathEntries, summary = summary)
        }
    }
}

@Immutable
data class LocalEnvVarDiscovery(
    val key: String,
    val secret: Boolean,
    val preview: String,
    val alreadyManaged: Boolean,
) {
    companion object {
        fun fromJson(obj: JSONObject) = LocalEnvVarDiscovery(
            key = obj.getString("key"),
            secret = obj.optBoolean("secret", false),
            preview = obj.optString("preview", ""),
            alreadyManaged = obj.optBoolean("alreadyManaged", false),
        )
    }
}

@Immutable
data class LocalEnvFileDiscovery(
    val name: String,
    val path: String,
    val trusted: Boolean,
    val reason: String = "",
    val skippedCount: Int = 0,
    val vars: List<LocalEnvVarDiscovery> = emptyList(),
) {
    companion object {
        fun fromJson(obj: JSONObject) = LocalEnvFileDiscovery(
            name = obj.optString("name", ""),
            path = obj.optString("path", ""),
            trusted = obj.optBoolean("trusted", false),
            reason = obj.optString("reason", ""),
            skippedCount = obj.optInt("skippedCount", 0),
            vars = obj.arr("vars").objects().mapNotNull { runCatching { LocalEnvVarDiscovery.fromJson(it) }.getOrNull() },
        )
    }
}

@Immutable
data class LocalEnvDiscoveryResult(
    val files: List<LocalEnvFileDiscovery> = emptyList(),
    val git: GitIdentityConfig = GitIdentityConfig(),
) {
    companion object {
        fun fromJson(obj: JSONObject) = LocalEnvDiscoveryResult(
            files = obj.arr("files").objects().mapNotNull { runCatching { LocalEnvFileDiscovery.fromJson(it) }.getOrNull() },
            git = GitIdentityConfig.fromJson(obj.optJSONObject("git")),
        )
    }
}

@Immutable
data class DotEnvImportPreview(
    val total: Int = 0,
    val added: Int = 0,
    val updated: Int = 0,
    val secretCount: Int = 0,
    val error: String? = null,
)

data class ProjectDotEnvSnapshot(val exists: Boolean, val content: String, val revision: String)

val PROTECTED_ENV_KEYS: Set<String> = setOf(
    "HOME", "USER", "LOGNAME", "SHELL", "PWD", "SHLVL",
    "LD_PRELOAD", "LD_LIBRARY_PATH", "DYLD_INSERT_LIBRARIES",
    "GALIAIS_DELEGATE_SOCKET", "GALIAIS_DELEGATE_TOKEN", "GALIAIS_DELEGATE_DISABLED",
    "GALIAIS_PLUGIN_CTL_SOCKET", "GALIAIS_PLUGIN_CTL_TOKEN",
)

private val SENSITIVE_ENV_KEY_RE = Regex(
    "(?:^|_)(?:TOKEN|SECRET|PASSWORD|PASSWD|PASS|API_KEY|APIKEY|ACCESS_KEY|PRIVATE_KEY|SIGNING_KEY|SESSION_KEY|AUTH_KEY|CLIENT_KEY|ENCRYPTION_KEY|MASTER_KEY|CREDENTIAL|CREDENTIALS|AUTH|COOKIE|BEARER|PAT|DSN)(?:$|_)|(?:TOKEN|SECRET|PASSWORD|PASSWD|API_KEY|PRIVATE_KEY|SIGNING_KEY|CREDENTIAL|DATABASE_URL|REDIS_URL|MONGO_URI|MONGODB_URI)",
    RegexOption.IGNORE_CASE,
)

private val SYSTEM_KNOWN_ENV_KEYS: Set<String> = setOf(
    "HOME", "PATH", "USER", "LOGNAME", "SHELL", "PWD", "TMPDIR", "LANG", "LC_ALL", "TERM",
    "XDG_CONFIG_HOME", "XDG_DATA_HOME", "XDG_CACHE_HOME", "HTTP_PROXY", "HTTPS_PROXY", "NO_PROXY",
    "http_proxy", "https_proxy", "no_proxy",
)

fun isSensitiveEnvKey(key: String): Boolean = SENSITIVE_ENV_KEY_RE.containsMatchIn(key.trim())

fun envVarMirrorPartner(key: String): String? = when (key.trim()) {
    "GITHUB_TOKEN" -> "GH_TOKEN"
    "GH_TOKEN" -> "GITHUB_TOKEN"
    else -> null
}

fun findEnvVarReferences(value: String, secret: Boolean = false): List<String> {
    if (value.isEmpty() || '$' !in value) return emptyList()
    val pattern = if (secret) {
        Regex("""(\\)?\$\{([A-Za-z_][A-Za-z0-9_]*)\}""")
    } else {
        Regex("""(\\)?\$(?:\{([A-Za-z_][A-Za-z0-9_]*)\}|([A-Za-z_][A-Za-z0-9_]*))""")
    }
    val refs = linkedSetOf<String>()
    for (match in pattern.findAll(value)) {
        if (match.groupValues[1].isNotEmpty()) continue
        val ref = match.groupValues[2].ifEmpty { if (!secret) match.groupValues[3] else "" }
        if (ref.isNotEmpty()) refs += ref
    }
    return refs.toList()
}

fun detectEnvReferenceIssues(
    vars: List<EnvVarEntry>,
    editingId: String?,
    editingKey: String,
    editingValue: String,
    editingScope: String,
    editingSecret: Boolean = false,
): List<String> {
    val cleanKey = editingKey.trim()
    val refs = findEnvVarReferences(editingValue, secret = editingSecret)
    if (refs.isEmpty()) return emptyList()
    val issues = mutableListOf<String>()
    val visible = linkedMapOf<String, EnvVarEntry>()
    val projectPrefix = editingScope.takeIf { it.startsWith("project:") }?.removePrefix("project:")?.trimEnd('/')
    vars.filter { it.enabled && it.id != editingId && it.scope == "global" }.forEach { visible[it.key] = it }
    if (projectPrefix != null) {
        vars.filter { it.enabled && it.id != editingId && it.scope.startsWith("project:") }
            .sortedBy { it.scope.length }
            .forEach { v ->
                val target = v.scope.removePrefix("project:").trimEnd('/')
                if (projectPrefix == target || projectPrefix.startsWith("$target/")) visible[v.key] = v
            }
    }
    val graph = mutableMapOf<String, List<String>>()
    visible.forEach { (k, v) ->
        if (!v.secret) graph[k] = findEnvVarReferences(v.value, secret = false)
    }
    if (cleanKey.isNotEmpty()) graph[cleanKey] = refs

    if (cleanKey.isNotEmpty() && cleanKey in refs) {
        issues += "变量引用了自身（\${$cleanKey}），展开时将保留原样"
    } else if (cleanKey.isNotEmpty()) {
        val path = mutableListOf(cleanKey)
        val visited = hashSetOf<String>()
        fun findCycle(node: String): List<String>? {
            for (next in graph[node].orEmpty()) {
                if (next == cleanKey) return path + cleanKey
                if (next in path || !visited.add(next)) continue
                path += next
                findCycle(next)?.let { return it }
                path.removeAt(path.lastIndex)
            }
            return null
        }
        findCycle(cleanKey)?.let { cycle ->
            issues += "检测到循环引用：${cycle.joinToString(" → ")}"
        }
    }
    val missing = refs.filter { it != cleanKey && it !in visible && it !in SYSTEM_KNOWN_ENV_KEYS }
    if (missing.isNotEmpty()) {
        issues += "引用了未托管变量：${missing.joinToString("、") { "\${$it}" }}（系统未定义时保留原样）"
    }
    return issues
}

fun previewDotEnvImport(
    raw: String,
    existing: List<EnvVarEntry>,
    scopeTag: String,
    autoSecret: Boolean,
): DotEnvImportPreview {
    if (raw.isBlank()) return DotEnvImportPreview()
    return try {
        val pairs = parseDotEnvLines(raw)
        pairs.forEach { (k, v) ->
            validateEnvEntry(EnvVarEntry("", k, v, scope = scopeTag))
            if (autoSecret && isSensitiveEnvKey(k) && v.length > 8192) {
                throw IllegalArgumentException("敏感值不能超过 8192 字符：$k")
            }
        }
        val existingKeys = existing.filter { it.scope == scopeTag }.mapTo(hashSetOf()) { it.key }
        val updated = pairs.count { (k, _) -> k in existingKeys }
        val secretCount = if (autoSecret) pairs.count { (k, _) -> isSensitiveEnvKey(k) } else 0
        DotEnvImportPreview(
            total = pairs.size,
            added = pairs.size - updated,
            updated = updated,
            secretCount = secretCount,
        )
    } catch (e: Exception) {
        DotEnvImportPreview(error = e.message ?: "格式无效")
    }
}

fun parseDotEnvLines(raw: String): List<Pair<String, String>> {
    require(raw.toByteArray(Charsets.UTF_8).size <= 1024 * 1024 && '\u0000' !in raw) { ".env 内容无效或超过 1 MB" }
    val text = raw.removePrefix("\uFEFF").replace("\r\n", "\n")
    val result = linkedMapOf<String, String>()
    var offset = 0
    var line = 1
    fun skipSpaces() { while (offset < text.length && text[offset] in " \t") offset++ }
    fun skipLine() { while (offset < text.length && text[offset] != '\n') offset++ }
    while (offset < text.length) {
        skipSpaces()
        if (offset == text.length) break
        if (text[offset] == '#') skipLine()
        if (offset == text.length) break
        if (text[offset] == '\n') { offset++; line++; continue }
        val startLine = line
        if (text.startsWith("export", offset) && text.getOrNull(offset + 6) in listOf(' ', '\t')) {
            offset += 6
            skipSpaces()
        }
        val start = offset
        while (offset < text.length && text[offset] !in "= \t\n") offset++
        val key = text.substring(start, offset)
        skipSpaces()
        require(Regex("^[A-Za-z_][A-Za-z0-9_]{0,127}$").matches(key) && text.getOrNull(offset) == '=') { "第 $startLine 行：应为 KEY=VALUE" }
        offset++
        skipSpaces()
        val value = StringBuilder()
        val quote = text.getOrNull(offset)
        if (quote == '\'' || quote == '"') {
            offset++
            var closed = false
            while (offset < text.length) {
                val char = text[offset++]
                if (char == quote) { closed = true; break }
                if (char == '\\' && quote == '"' && offset < text.length) {
                    val escaped = text[offset++]
                    when (escaped) {
                        'n' -> value.append('\n')
                        'r' -> value.append('\r')
                        't' -> value.append('\t')
                        '\\', '"', '$' -> value.append(escaped)
                        else -> value.append('\\').append(escaped)
                    }
                    if (escaped == '\n') line++
                } else {
                    value.append(char)
                    if (char == '\n') line++
                }
            }
            require(closed) { "第 $startLine 行：引号未闭合" }
            skipSpaces()
            require(offset == text.length || text[offset] == '#' || text[offset] == '\n') { "第 $line 行：引号后只能包含注释" }
            if (text.getOrNull(offset) == '#') skipLine()
        } else {
            while (offset < text.length && text[offset] != '\n') {
                // 仅当 `#` 前接空白（如 `FOO=bar # note` 或 `EMPTY= # note`）时视作行尾注释，保留 `COLOR=#ff0000` 与 `#anchor`。
                if (text[offset] == '#' && offset > 0 && text[offset - 1] in " \t") break
                value.append(text[offset++])
            }
            if (text.getOrNull(offset) == '#') skipLine()
        }
        result[key] = if (quote == '\'' || quote == '"') value.toString() else value.toString().trimEnd()
    }
    return result.toList()
}

fun encodeDotEnvValue(value: String): String = "\"" + value
    .replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
    .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t") + "\""

fun validateEnvEntry(entry: EnvVarEntry) {
    require(Regex("^[A-Za-z_][A-Za-z0-9_]{0,127}$").matches(entry.key)) { "环境变量名无效" }
    require(entry.key !in PROTECTED_ENV_KEYS) { "${entry.key} 由运行环境管理，不能覆盖" }
    require(entry.scope == "global" || entry.scope.startsWith("project:/")) { "请选择有效的生效范围" }
    require('\u0000' !in entry.value && entry.scope.none { it in "\r\n\u0000" }) { "环境变量包含无效字符" }
}

// ── SSH 套件模型 ──────────────────────────────────────────────────────────────

@Immutable
data class SshKeyInfo(
    val name: String,
    val path: String,
    val publicKey: String,
    val fingerprint: String,
    val keyType: String,
    val bits: Int,
    val isDefault: Boolean,
) {
    companion object {
        fun fromJson(obj: JSONObject) = SshKeyInfo(
            name = obj.getString("name"),
            path = obj.optString("path", ""),
            publicKey = obj.optString("publicKey", ""),
            fingerprint = obj.optString("fingerprint", ""),
            keyType = obj.optString("keyType", "SSH"),
            bits = obj.optInt("bits", 0),
            isDefault = obj.optBoolean("isDefault", false),
        )
    }
}

@Immutable
data class SshKnownHost(val id: String, val hosts: String, val keyType: String, val fingerprint: String, val marker: String)

data class SftpTransfer(
    val id: String, val hostId: String, val direction: String, val localPath: String, val remotePath: String,
    val phase: String, val progressPercent: Int?, val progressLabel: String, val error: String?, val resultPath: String?,
) {
    val active get() = phase in setOf("running", "publishing", "cancelling")
    companion object {
        fun fromJson(value: JSONObject) = SftpTransfer(
            value.getString("id"), value.getString("hostId"), value.getString("direction"),
            value.optString("localPath"), value.optString("remotePath"), value.getString("phase"),
            value.optInt("progressPercent").takeUnless { value.isNull("progressPercent") },
            value.optString("progressLabel"), value.str("error"), value.str("resultPath"),
        )
    }
}

@androidx.compose.runtime.Immutable
data class SshHostConfig(
    val id: String,
    val alias: String,
    val name: String,
    val host: String,
    val port: Int = 22,
    val user: String = "root",
    val authType: String = "key", // "key" | "password"
    val keyName: String = "id_ed25519",
    val proxyJump: String = "",
    val forwardAgent: Boolean = false,
    val keepAliveSec: Int = 30,
    val defaultPath: String = "",
    val startupCommand: String = "",
    val group: String = "",
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("alias", alias)
        .put("name", name)
        .put("host", host)
        .put("port", port)
        .put("user", user)
        .put("authType", authType)
        .put("keyName", keyName)
        .put("proxyJump", proxyJump)
        .put("forwardAgent", forwardAgent)
        .put("keepAliveSec", keepAliveSec)
        .put("defaultPath", defaultPath)
        .put("startupCommand", startupCommand)
        .put("group", group)

    companion object {
        fun fromJson(obj: JSONObject) = SshHostConfig(
            id = obj.getString("id"),
            alias = obj.getString("alias"),
            name = obj.optString("name", obj.getString("alias")),
            host = obj.getString("host"),
            port = obj.optInt("port", 22),
            user = obj.optString("user", "root"),
            authType = obj.optString("authType", "key"),
            keyName = obj.optString("keyName", "id_ed25519"),
            proxyJump = obj.optString("proxyJump", ""),
            forwardAgent = obj.optBoolean("forwardAgent", false),
            keepAliveSec = obj.optInt("keepAliveSec", 30),
            defaultPath = obj.optString("defaultPath", ""),
            startupCommand = obj.optString("startupCommand", ""),
            group = obj.optString("group", ""),
        )
    }
}

@Immutable
data class SshHostTestResult(
    val ok: Boolean,
    val latencyMs: Int = 0,
    val remoteInfo: String = "",
    val error: String = "",
)

@Immutable
data class SshTunnelPreset(
    val id: String,
    val name: String,
    val hostId: String,
    val alias: String,
    val mode: String = "local", // "local" (-L) | "remote" (-R) | "dynamic" (-D)
    val localPort: Int = 8080,
    val remoteHost: String = "127.0.0.1",
    val remotePort: Int = 8080,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("hostId", hostId)
        .put("alias", alias)
        .put("mode", mode)
        .put("localPort", localPort)
        .put("remoteHost", remoteHost)
        .put("remotePort", remotePort)

    fun summary(): String = when (mode) {
        "remote" -> "-R $remotePort → $remoteHost:$localPort"
        "dynamic" -> "-D SOCKS5 127.0.0.1:$localPort"
        else -> "-L 127.0.0.1:$localPort → $remoteHost:$remotePort"
    }

    companion object {
        fun fromJson(obj: JSONObject) = SshTunnelPreset(
            id = obj.getString("id"),
            name = obj.optString("name", "隧道"),
            hostId = obj.getString("hostId"),
            alias = obj.optString("alias", ""),
            mode = obj.optString("mode", "local"),
            localPort = obj.optInt("localPort", 8080),
            remoteHost = obj.optString("remoteHost", "127.0.0.1"),
            remotePort = obj.optInt("remotePort", 8080),
        )
    }
}

@Immutable
data class SshActiveTunnel(
    val id: String,
    val hostId: String,
    val alias: String,
    val mode: String,
    val localPort: Int,
    val remoteHost: String,
    val remotePort: Int,
    val status: String,
    val startedAt: Long,
    val error: String? = null,
) {
    companion object {
        fun fromJson(obj: JSONObject) = SshActiveTunnel(
            id = obj.getString("id"),
            hostId = obj.optString("hostId", ""),
            alias = obj.optString("alias", ""),
            mode = obj.optString("mode", "local"),
            localPort = obj.optInt("localPort", 0),
            remoteHost = obj.optString("remoteHost", "127.0.0.1"),
            remotePort = obj.optInt("remotePort", 0),
            status = obj.optString("status", "running"),
            startedAt = obj.optLong("startedAt", System.currentTimeMillis()),
            error = obj.str("error"),
        )
    }
}

@Immutable
data class SshRemoteEntry(
    val name: String,
    val path: String,
    val directory: Boolean,
    val size: Long,
    val permissions: String,
    val modified: String,
) {
    companion object {
        fun fromJson(obj: JSONObject) = SshRemoteEntry(
            name = obj.getString("name"),
            path = obj.getString("path"),
            directory = obj.optBoolean("directory", false),
            size = obj.optLong("size", 0L),
            permissions = obj.optString("permissions", ""),
            modified = obj.optString("modified", ""),
        )
    }
}

@Immutable
data class SshExecResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val durationMs: Int,
)
