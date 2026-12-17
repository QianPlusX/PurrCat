package com.galiais.agent.engine

import org.json.JSONArray
import org.json.JSONObject

internal fun toolInputObject(value: Any?): JSONObject? = when (value) {
    is JSONObject -> value
    is String -> runCatching { JSONObject(value) }.getOrNull()
    else -> null
}

/** Tool results may contain structured errors, embedded resources or both output streams. */
internal fun toolValueText(value: Any?): String = when (value) {
    null, JSONObject.NULL -> ""
    is String -> value
    is JSONArray -> (0 until value.length()).map { toolValueText(value.opt(it)) }.filter { it.isNotBlank() }.joinToString("\n")
    is JSONObject -> when (value.optString("type").lowercase()) {
        "diff" -> ""
        "image", "inputimage", "image_url" -> "[图片]"
        "audio" -> "[音频]"
        "content" -> toolValueText(value.opt("content")?.takeUnless { it == JSONObject.NULL } ?: value.str("text"))
        "resource" -> toolValueText(value.obj("resource")?.let { it.str("text") ?: it.str("uri") })
        "text", "inputtext", "output_text" -> value.optString("text")
        else -> when {
            (value.has("stdout") || value.has("stderr") || value.has("combinedOutput") || value.has("combined_output")) &&
                value.keys().asSequence().all { it in setOf("stdout", "stderr", "combinedOutput", "combined_output", "exitCode", "exit_code") } -> listOfNotNull(
                (value.str("stdout") ?: value.str("combinedOutput") ?: value.str("combined_output"))?.takeIf { it.isNotBlank() },
                value.str("stderr")?.takeIf { it.isNotBlank() }?.let { "stderr:\n$it" },
            ).joinToString("\n")
            value.length() == 1 && listOf("text", "output", "content", "message").any(value::has) ->
                toolValueText(value.opt(value.keys().next()))
            else -> value.toString(2)
        }
    }
    else -> value.toString()
}

internal fun toolOutputText(raw: Any?, blocks: JSONArray? = null): String? {
    val parts = listOf(toolValueText(raw), toolValueText(blocks)).filter { it.isNotBlank() }
    return parts.filterIndexed { index, text ->
        parts.withIndex().none { (otherIndex, other) -> otherIndex != index && other.contains(text) && (other != text || otherIndex < index) }
    }.joinToString("\n").takeIf { it.isNotBlank() }
}

/** Status-only updates and repeated tool announcements must not erase collected details. */
internal fun TimelineItem.preserveToolDetails(previous: TimelineItem?, preserveStatus: Boolean = false): TimelineItem {
    fun inputOrPrevious(value: String, old: String) = value.takeUnless { it.isBlank() || it.trim() in setOf("{}", "null") } ?: old
    fun statusOrPrevious(value: ItemStatus, old: ItemStatus) = if (preserveStatus && old != ItemStatus.RUNNING) old else value
    return when {
        this is TimelineItem.ToolCall && previous is TimelineItem.ToolCall -> copy(
            name = name.takeUnless { it.isBlank() || it in setOf("工具调用", "工具结果") } ?: previous.name,
            input = inputOrPrevious(input, previous.input),
            result = result?.takeIf { it.isNotBlank() } ?: previous.result,
            kind = kind ?: previous.kind,
            status = statusOrPrevious(status, previous.status),
        )
        this is TimelineItem.CommandRun && previous is TimelineItem.CommandRun -> copy(
            command = command.takeUnless { it.isBlank() || it == "执行命令" } ?: previous.command,
            cwd = cwd ?: previous.cwd,
            output = output.ifBlank { previous.output },
            exitCode = exitCode ?: previous.exitCode,
            durationMs = durationMs ?: previous.durationMs,
            status = statusOrPrevious(status, previous.status),
        )
        this is TimelineItem.FileEdit && previous is TimelineItem.FileEdit -> copy(
            changes = changes.ifEmpty { previous.changes }, status = statusOrPrevious(status, previous.status),
            result = result?.takeIf { it.isNotBlank() } ?: previous.result,
        )
        else -> this
    }
}
