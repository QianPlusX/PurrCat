package com.galiais.agent.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal val hostPluginBaseGrants = setOf("host.info", "log", "lifecycle")

/** Retain the exact reviewed payload. Fields such as grants in pasted JSON never reach the installer. */
internal class HostPluginReview private constructor(
    private val payload: String,
    val manifest: HostPluginInfo,
    val generation: String,
    val previousVersion: String?,
    val previousGrants: Set<String>,
    val enabled: Boolean,
    val safeMode: Boolean,
    val warnings: List<String>,
    val fileCount: Int,
    val fingerprint: String,
    val trusted: Boolean,
    val sourceId: String,
    private val reviewToken: String,
    val blockedReason: String,
    val downgrade: Boolean,
    val replacesLocal: Boolean,
    val connections: List<String>,
    val dependencies: List<String>,
) {
    val initialSelection = manifest.optionalCapabilities.filter {
        it in previousGrants && it !in manifest.unsupportedCapabilities && it !in hostPluginBaseGrants
    }.toSet()

    val needsTrust get() = fingerprint.isNotBlank() && !trusted
    fun subscription(): JSONObject {
        require(needsTrust) { "当前插件无需确认来源" }
        return jsonOf("catalog" to JSONObject(payload))
    }

    fun installation(selected: Set<String>): JSONObject {
        check(!needsTrust && blockedReason.isBlank()) { blockedReason.ifBlank { "请先确认插件来源" } }
        val allowed = (manifest.requiredCapabilities + manifest.optionalCapabilities.filter { it in selected })
            .distinct().filterNot { it in manifest.unsupportedCapabilities }
        return JSONObject(payload)
            .apply {
                put("reviewToken", reviewToken)
                if (downgrade) put("version", manifest.version)
            }.put("expectedGenerationId", generation)
            .put("grantedCapabilities", JSONArray(allowed))
    }

    companion object {
        fun parseBundle(raw: String): JSONObject {
            val json = JSONObject(raw.trim())
            require(!json.has("payload") || !json.has("signature")) { "签名必须放在插件包内" }
            val bundle = if (json.has("payload")) requireNotNull(json.optJSONObject("payload")) { "插件包格式错误" } else json
            val manifest = requireNotNull(bundle.optJSONObject("manifest")) { "缺少插件清单" }
            val files = if (bundle.has("files")) requireNotNull(bundle.optJSONObject("files")) { "插件文件格式错误" }
                else JSONObject()
            require(files.keys().asSequence().all { files.opt(it) is String }) { "仅支持文本插件文件" }
            val next = jsonOf("manifest" to manifest, "files" to files)
            if (bundle.has("signature")) {
                next.put("signature", requireNotNull(bundle.optJSONObject("signature")) { "插件签名格式错误" })
            }
            // Leave room for the RPC envelope, generation and grants below the hub's 8 MiB frame limit.
            require(next.toString().toByteArray().size <= 7 * 1024 * 1024) { "插件包不能超过 7 MB" }
            return next
        }

        fun fromPreview(bundle: JSONObject, response: JSONObject): HostPluginReview {
            val generation = response.getString("expectedGenerationId")
            val info = HostPluginInfo.fromJson(response.getJSONObject("manifest"))
                .copy(unsupportedCapabilities = response.arr("unsupportedCapabilities").strings())
            val local = bundle.optJSONObject("manifest")
            val sourceId = response.optString("sourceId")
            val fingerprint = response.optString("fingerprint")
            val token = response.optString("reviewToken")
            val trusted = response.opt("trusted") == true
            val signed = local == null || bundle.has("signature")
            val hash = Regex("[0-9a-f]{64}")
            val expectedVersion = local?.optString("version")?.trim()?.ifEmpty { "1.0.0" } ?: bundle.getString("version")
            require(generation.isNotBlank() && info.id.isNotBlank() &&
                info.id == (local?.getString("id")?.trim() ?: bundle.getString("pluginId")) &&
                info.version == expectedVersion && response.opt("signed") == signed && response.opt("trusted") is Boolean &&
                token.matches(hash) && trusted == sourceId.isNotBlank() && (!trusted || signed) &&
                (local != null || sourceId == bundle.getString("sourceId") && trusted) &&
                (if (signed) fingerprint.matches(hash) else fingerprint.isEmpty())
            ) { "插件预检结果不匹配" }
            if (signed && local != null) {
                val signature = bundle.getJSONObject("signature")
                val publicKey = java.util.Base64.getDecoder().decode(signature.getString("publicKey"))
                val actual = java.security.MessageDigest.getInstance("SHA-256").digest(publicKey)
                    .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
                require(signature.opt("algorithm") == "Ed25519" && actual == fingerprint) { "发布者公钥与预检结果不匹配" }
            }
            val normalized = response.getJSONObject("manifest")
            val connections = buildList {
                normalized.arr("bridgeTargets").strings().forEach { add("调用服务 · $it") }
                normalized.arr("bridgeClients").strings().forEach { add("允许调用 · $it") }
                normalized.arr("flows").objects().forEach { rule ->
                    val steps = rule.arr("steps").objects().joinToString(" → ") { it.getString("pluginId") + "/" + it.getString("name") }
                    add(rule.getString("when") + " → " + steps)
                }
            }
            val deps = response.arr("dependencies").objects().map { dep ->
                val state = dep.optString("installedVersion").ifBlank { "未安装" }
                dep.getString("id") + " " + dep.getString("range") + " · " + state
            }
            val previous = response.optJSONObject("previous")
            return HostPluginReview(
                bundle.toString(), info, generation, previous?.getString("version"),
                previous?.arr("configuredCapabilities")?.strings()?.toSet().orEmpty(),
                previous?.optBoolean("enabled", false) ?: true, response.optBoolean("safeMode"),
                response.arr("warnings").strings(), response.getInt("fileCount"),
                fingerprint, trusted, sourceId, token, response.optString("blockedReason"),
                response.optBoolean("downgrade"), response.optBoolean("replacesLocal"), connections, deps,
            )
        }
    }
}

internal fun HostPluginSnapshot.pluginOutcome(pluginId: String, operation: String): String {
    val plugin = plugins.singleOrNull { it.id == pluginId } ?: error("没有找到目标插件，请刷新列表")
    val status = when (plugin.status) {
        "active" -> "运行中"
        "disabled" -> "已停用"
        "safe_mode_skipped" -> "安全模式下暂停"
        "incompatible" -> "缺少必要权限或能力"
        "invalid" -> "清单无效"
        else -> "未能启动"
    }
    val detail = plugin.error?.takeIf { it.isNotBlank() } ?: status
    return if (plugin.status in setOf("active", "disabled", "safe_mode_skipped"))
        "$operation · ${plugin.name} · $status" else "${plugin.name} · $detail"
}

/** The host restarts its sequence on boot. Discard both in-flight and queued operations from the old connection. */
internal class HostPluginSession(private val environment: () -> String) {
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(HostPluginSnapshot())
    val state = mutable.asStateFlow()
    @Volatile private var connection = Any()

    @Synchronized fun disconnected() {
        connection = Any()
        mutable.value = HostPluginSnapshot()
    }

    suspend fun update(load: suspend () -> JSONObject): HostPluginSnapshot {
        val started = connection
        val env = environment()
        fun checkSession() = check(started === connection && env == environment()) { "插件环境已变化，请刷新列表" }
        return mutex.withLock {
            checkSession()
            val response = load()
            val next = HostPluginSnapshot.fromJson(response)
            check(next.generationId.isNotBlank() && response.optJSONArray("plugins") != null) { "插件列表不完整" }
            synchronized(this) {
                checkSession()
                mutable.value = next
            }
            next
        }
    }
}

internal enum class HostPluginFilter(val label: String) {
    ALL("全部"), ACTIVE("运行中"), PAUSED("已暂停"), ISSUES("异常");

    fun includes(plugin: HostPluginInfo) = when (this) {
        ALL -> true
        ACTIVE -> plugin.status == "active"
        PAUSED -> plugin.status == "disabled" || plugin.status == "safe_mode_skipped"
        ISSUES -> plugin.status in setOf("failed", "invalid", "incompatible")
    }
}

internal fun HostPluginInfo.matchesPluginQuery(query: String): Boolean =
    query.isBlank() || listOf(name, id, description, author).any { it.contains(query, ignoreCase = true) } ||
        commands.any { "/${it.name}".contains(query, ignoreCase = true) } ||
        (requiredCapabilities + optionalCapabilities).any { it.contains(query, ignoreCase = true) }
