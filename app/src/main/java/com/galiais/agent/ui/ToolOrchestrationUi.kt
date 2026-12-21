package com.galiais.agent.ui

import com.galiais.agent.engine.objects
import org.json.JSONObject

/** Script payload extracted from a codemode / eval / execute orchestration tool call. */
internal data class OrchestrationScript(
    val language: String,
    val code: String,
) {
    val summary: String
        get() {
            val lines = code.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
            val first = lines.firstOrNull { !it.startsWith("//") && !it.startsWith("#") } ?: lines.firstOrNull()
            return first?.take(96) ?: "工具编排脚本"
        }
}

private val ORCHESTRATION_TOOL_NAMES = setOf(
    "codemode",
    "code_mode",
    "code-mode",
    "eval",
    "execute",
    "orchestrate",
    "python",
)

private val SCRIPT_KEYS = listOf("code", "script", "program", "source")

private fun normalizedLanguage(raw: String, toolName: String): String = when (raw.trim().lowercase()) {
    "py", "python" -> "python"
    "js", "javascript", "node" -> "javascript"
    "ts", "typescript" -> "typescript"
    "sh", "bash", "shell" -> "bash"
    "rb", "ruby" -> "ruby"
    else -> if (toolName == "python") "python" else "javascript"
}

/**
 * Detect a scripted tool-orchestration call. Plain shell tools that happen to
 * be named `execute` carry a `command` instead of `code`, so they stay terminal
 * cards.
 */
internal fun orchestrationScript(rawName: String, input: String, kindHint: String? = null): OrchestrationScript? {
    val name = rawName.trim()
        .lowercase()
        .removePrefix("mcp__")
        .substringAfterLast('/')
        .substringAfterLast('.')
    val kind = kindHint?.trim()?.lowercase().orEmpty()
    val trimmed = input.trim()
    val obj = runCatching { JSONObject(trimmed) }.getOrNull()
    val cellsList = obj?.optJSONArray("cells")?.objects()?.filter { cell ->
        SCRIPT_KEYS.any { key -> cell.optString(key).isNotBlank() }
    }.orEmpty()
    val cellObj = cellsList.firstOrNull()
    val scriptObj = cellObj ?: obj
    val hasScriptField = scriptObj != null && SCRIPT_KEYS.any { key -> scriptObj.optString(key).isNotBlank() }
    val isOrchestration = name in ORCHESTRATION_TOOL_NAMES ||
        kind == "codemode" ||
        kind == "code" ||
        kind == "orchestration" ||
        name.endsWith("codemode") ||
        // OMP maps `eval` to ACP kind `execute`; OpenCode uses kind `other` for
        // `execute`. A script payload plus one of those kinds is orchestration,
        // while a shell call carries `command` and no script field.
        (hasScriptField && (kind == "execute" || kind == "other"))
    if (!isOrchestration) return null

    if (obj == null) {
        // Some ACP adapters pass the raw script as the tool input string.
        if (trimmed.startsWith("{") || trimmed.startsWith("[") || trimmed.isBlank()) return null
        return OrchestrationScript(if (name == "python") "python" else "javascript", input)
    }
    val source = scriptObj ?: return null
    val language = normalizedLanguage(source.optString("language").ifBlank { source.optString("lang") }, name)
    val code = if (cellsList.size > 1) {
        val commentPrefix = if (language == "python" || language == "bash" || language == "ruby") "#" else "//"
        cellsList.mapIndexedNotNull { idx, cell ->
            val body = SCRIPT_KEYS.firstNotNullOfOrNull { key -> cell.optString(key).takeIf { it.isNotBlank() } }
                ?: return@mapIndexedNotNull null
            val title = cell.optString("title").ifBlank { cell.optString("name") }.ifBlank { "Cell ${idx + 1}" }
            "$commentPrefix %% $title\n$body"
        }.joinToString("\n\n").takeIf { it.isNotBlank() } ?: return null
    } else {
        SCRIPT_KEYS.firstNotNullOfOrNull { key ->
            source.optString(key).takeIf { it.isNotBlank() }
        } ?: return null
    }
    if (obj.has("command")) return null
    return OrchestrationScript(language, code)
}

/** Child tool calls reported by an orchestration runtime, when the adapter exposes them. */
internal data class OrchestrationChildCall(
    val name: String,
    val status: String,
)

internal fun orchestrationChildCalls(output: String?): List<OrchestrationChildCall> {
    val text = output?.trim().orEmpty()
    if (!text.startsWith("{") && !text.startsWith("[")) return emptyList()
    val root = runCatching { JSONObject(text) }.getOrNull() ?: return emptyList()
    val arrays = listOf(
        root.optJSONObject("metadata")?.optJSONArray("toolCalls"),
        root.optJSONArray("toolCalls"),
        root.optJSONArray("calls"),
        root.optJSONObject("details")?.optJSONArray("calls"),
    )
    val items = arrays.firstOrNull { it != null && it.length() > 0 } ?: return emptyList()
    return buildList {
        for (index in 0 until minOf(items.length(), 24)) {
            val item = items.optJSONObject(index) ?: continue
            val name = item.optString("tool")
                .ifBlank { item.optString("name") }
                .ifBlank { item.optString("toolName") }
                .takeIf { it.isNotBlank() }
                ?: continue
            add(OrchestrationChildCall(name, item.optString("status", "completed")))
        }
    }
}
