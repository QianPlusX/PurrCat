package com.galiais.agent.engine

import org.json.JSONObject
import org.json.JSONTokener

internal const val PLUGIN_MANIFEST = "galiais-plugin.json"

private fun sourceObject(raw: String, description: String): JSONObject {
    val parser = JSONTokener(raw)
    val value = try { parser.nextValue() } catch (_: Exception) { null }
    require(value is JSONObject && parser.nextClean() == '\u0000') { "$description 需要有效的 JSON 对象" }
    return value
}

/** One immutable revision covers every file. The validated revision is the only one that can be applied. */
internal class PluginSourceDraft private constructor(
    val id: String,
    val generation: String,
    val base: Map<String, String>,
    val documents: Map<String, String>,
) {
    val changed = (base.keys + documents.keys).filter { base[it] != documents[it] }

    fun edit(path: String, text: String): PluginSourceDraft {
        if (path !in documents) pathError(path)?.let { throw IllegalArgumentException(it) }
        return PluginSourceDraft(id, generation, base, documents + (path to text))
    }

    fun pathError(path: String): String? = when {
        path.isBlank() || path != path.trim() || path.any { it.isISOControl() || it == '\\' } ||
            path.split('/').any { it in setOf("", ".", "..", ".git", "node_modules") } ||
            path.contains(':') || path == "__proto__" || path == "package-lock.json" ||
            path.equals(PLUGIN_MANIFEST, ignoreCase = true) -> "请填写插件内的相对文件路径"
        path in documents -> "文件已存在"
        documents.size >= 33 -> "插件最多包含 32 个源码文件"
        documents.keys.any { it.startsWith("$path/") || path.startsWith("$it/") } -> "文件与目录重名"
        else -> null
    }

    fun canRemove(path: String) = path in documents && path != PLUGIN_MANIFEST &&
        !(path == "package.json" && path in base)

    fun remove(path: String): PluginSourceDraft {
        require(canRemove(path)) { "无法移除此文件" }
        return PluginSourceDraft(id, generation, base, documents - path)
    }

    fun revert(path: String): PluginSourceDraft =
        base[path]?.let { edit(path, it) } ?: remove(path)

    fun changeLabel(path: String) = when {
        path !in documents -> "删除"
        path !in base -> "新增"
        else -> "修改"
    }

    /** Preserve edits across an unrelated reload or an automatic rollback. Never overwrite a concurrent edit. */
    fun mergeOnto(next: PluginSourceDraft): PluginSourceDraft {
        require(next.id == id) { "插件不匹配" }
        val conflicts = changed.filter { next.base[it] != base[it] && next.base[it] != documents[it] }
        require(conflicts.isEmpty()) { "以下文件也在其他位置改过，请先复制草稿再重新读取\n" + conflicts.joinToString("\n") }
        val merged = next.documents.toMutableMap()
        for (path in changed) {
            val text = documents[path]
            if (text == null) merged.remove(path) else merged[path] = text
        }
        require(merged.keys.none { name -> merged.keys.any { it.startsWith("$name/") } }) { "同步后文件与目录重名，请先调整草稿" }
        return PluginSourceDraft(id, next.generation, next.base, merged)
    }

    fun payload(): JSONObject {
        val manifest = sourceObject(documents.getValue(PLUGIN_MANIFEST), "插件清单")
        require(manifest.opt("id") == id && manifest.optString("kind") != "core") { "不能变更插件 ID 或覆盖核心插件" }
        val files = JSONObject()
        for ((path, content) in documents) {
            if (path == PLUGIN_MANIFEST) continue
            require('\\' !in path) { "请重命名含反斜杠的文件 $path" }
            require(content.toByteArray().size <= 256 * 1024) { "$path 超过 256 KB" }
            files.put(path, content)
        }
        val payload = jsonOf("pluginId" to id, "expectedGenerationId" to generation, "manifest" to manifest, "files" to files)
        require(payload.toString().toByteArray().size <= 7 * 1024 * 1024) { "插件包不能超过 7 MB" }
        return payload
    }

    fun previewTree(path: String): JSONObject {
        val text = documents.getValue(path)
        require(text.toByteArray().size <= 256 * 1024) { "$path 超过 256 KB" }
        val tree = sourceObject(text, "原生页面")
        require(tree.optJSONArray("nodes") != null || tree.optJSONArray("children") != null) { "缺少 nodes 或 children 数组" }
        return tree
    }

    companion object {
        fun read(id: String, generation: String, response: JSONObject): PluginSourceDraft {
            require(generation.isNotBlank() && response.optString("generationId") == generation) { "无法确认插件版本，请更新宿主并重新读取" }
            val manifest = response.getJSONObject("manifest")
            require(response.optString("pluginId") == id && manifest.opt("id") == id &&
                manifest.optString("kind") != "core") { "插件源码与当前插件不匹配" }
            val files = response.getJSONObject("files")
            val docs = linkedMapOf(PLUGIN_MANIFEST to manifest.toString(2))
            for (name in files.keys().asSequence().sorted()) {
                val content = files.get(name)
                require(content is String && !name.equals(PLUGIN_MANIFEST, true)) { "无法完整读取 $name" }
                docs[name] = content
            }
            return PluginSourceDraft(id, generation, docs, docs)
        }
    }
}

internal class CheckedPluginSource(val revision: PluginSourceDraft, response: JSONObject) {
    val errors = response.arr("errors").strings()
    val warnings = response.arr("warnings").strings()
    val scripts = response.arr("checkedFiles").strings()
    val info = response.optJSONObject("normalizedManifest")?.let(HostPluginInfo::fromJson)
    val ok = response.opt("ok") == true && errors.isEmpty() && info?.id == revision.id

    private val policyChanged = if (ok && PLUGIN_MANIFEST in revision.changed) {
        val before = JSONObject(revision.base.getValue(PLUGIN_MANIFEST))
        val after = JSONObject(revision.documents.getValue(PLUGIN_MANIFEST))
        listOf("bridgeTargets", "bridgeClients", "flows", "dependencies", "allowedDomains", "workspaceScopes").any {
            before.opt(it)?.toString() != after.opt(it)?.toString()
        }
    } else false

    fun requiresImport(installed: HostPluginInfo): Boolean = info != null &&
        (policyChanged || info.executionTier != installed.executionTier || info.requiredCapabilities != installed.requiredCapabilities ||
            info.optionalCapabilities != installed.optionalCapabilities)

    fun application(current: PluginSourceDraft, generation: String): JSONObject {
        check(ok && current === revision && current.generation == generation && current.changed.isNotEmpty()) {
            "源码或运行环境已变化，请重新校验"
        }
        return current.payload().put("note", "工作台更新前自动快照")
    }
}

internal fun JSONObject.workbenchLogs(key: String = "recentLogs") = arr(key).objects().map {
    HostPluginLog(it.optLong("ts"), it.optString("level", "info"), it.optString("message"))
}

internal class PluginApplyReport(response: JSONObject) {
    val ok = response.opt("ok") == true && !response.optBoolean("rolledBack") && response.cleanStr("rollbackError") == null
    val snapshotId = response.cleanStr("snapshotId")
    val logs = response.workbenchLogs("logs")
    val message = when {
        response.cleanStr("rollbackError") != null -> "更新失败，恢复失败\n" +
            listOfNotNull(response.cleanStr("error"), response.cleanStr("rollbackError")).joinToString("\n")
        response.optBoolean("rolledBack") -> "更新失败，已恢复原版\n" + response.cleanStr("error").orEmpty()
        !ok -> response.cleanStr("error") ?: "更新失败，未确认恢复状态"
        else -> when (response.optJSONObject("plugin")?.optString("status")) {
            "active" -> "已应用并启动"
            "disabled" -> "已应用，插件仍停用"
            "safe_mode_skipped" -> "已应用，安全模式下暂停"
            else -> "已应用，请核对运行状态"
        }
    }
}

internal enum class PluginTestKind(val label: String, val wire: String) {
    SURFACE("原生页", "surface"),
    SLOT("槽位", "slot"),
    COMMAND("命令", "command"),
    PANEL("面板", "panel"),
    HOOK("钩子", "hook"),
    RPC("RPC", "rpc");

    fun targets(plugin: HostPluginInfo): List<String> = when (this) {
        SURFACE -> plugin.surfaces.map { it.id }
        SLOT -> plugin.uiSlots.filter { it.hasRender }.map { it.id }
        COMMAND -> plugin.commands.map { it.name }
        PANEL -> plugin.panels.map { it.id }
        HOOK -> if ("hooks.prompt" in plugin.grantedCapabilities) listOf("beforePrompt", "afterResponse") else emptyList()
        RPC -> emptyList()
    }

    fun request(plugin: HostPluginInfo, generation: String, cwd: String?, name: String, args: String): JSONObject {
        require(generation.isNotBlank() && plugin.enabled && plugin.status == "active") { "插件未运行" }
        val target = name.trim()
        val payload = jsonOf("pluginId" to plugin.id, "cwd" to cwd, "expectedGenerationId" to generation)
        if (this == RPC) {
            require("rpc" in plugin.grantedCapabilities && target.matches(Regex("^[a-zA-Z0-9._-]{1,64}$"))) { "RPC 方法或权限无效" }
        } else require(target in targets(plugin)) { "请选择可测试的目标" }
        if (this == SURFACE) payload.put("surfaceId", target) else payload.put("kind", wire).put("target", target)
        if (this == COMMAND) payload.put("args", args)
        if (this == SURFACE || this == SLOT || this == RPC) payload.put("params", sourceObject(args.ifBlank { "{}" }, "参数"))
        if (this == HOOK) {
            val trimmed = args.trim()
            val hookParams = if (trimmed.startsWith("{")) sourceObject(trimmed, "参数") else jsonOf("text" to trimmed)
            payload.put("params", hookParams)
        }
        return payload
    }
}

internal class PluginMetrics(id: String, generation: String, response: JSONObject) {
    init {
        require(id == response.getString("pluginId") && generation.isNotBlank() && generation == response.getString("generationId")) {
            "监控数据已过期"
        }
    }

    val calls = response.getLong("calls")
    val errors = response.getLong("errors")
    val activationMs = response.optDouble("activationMs", Double.NaN).takeIf {
        it.isFinite() && (it > 0 || response.arr("recent").length() > 0)
    }
    val averageMs = if (calls > 0) response.getDouble("totalMs") / calls else null
    val lastMs = if (calls > 0) response.getDouble("lastMs") else null
    val maxMs = if (calls > 0) response.getDouble("maxMs") else null
    val logs = response.workbenchLogs().asReversed()
    val endpoints = response.arr("endpoints").strings().distinct()
    val rpcMethods = response.arr("rpcMethods").strings().filter { it.isNotBlank() }.distinct()
    val recent = response.arr("recent").objects().map {
        Call(it.getString("operation"), it.getDouble("ms"), it.getBoolean("ok"), it.getLong("at"))
    }.sortedByDescending { it.at }

    data class Call(val operation: String, val ms: Double, val ok: Boolean, val at: Long)
}
