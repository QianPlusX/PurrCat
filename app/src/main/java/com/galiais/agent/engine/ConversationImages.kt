package com.galiais.agent.engine

import com.galiais.agent.engine.browser.InAppBrowserPromptFormatter
import com.galiais.agent.newId
import org.json.JSONArray
import org.json.JSONObject

/** An image source from a message, independent of the agent's wire format. */
data class MessageImage(val source: String, val mimeType: String = "image/jpeg", val name: String = "图片")

data class MessageDocument(
    val name: String,
    val mimeType: String,
    val sha256: String? = null,
    val sizeBytes: Int = 0,
    val stagedPath: String? = null,
)

internal fun ImageAttachment.messageImage() = MessageImage("data:$mimeType;base64,$base64", mimeType, name)

internal fun messageImages(blocks: List<JSONObject>): List<MessageImage> = blocks.mapNotNull { block ->
    val source = block.optJSONObject("source")
    val mime = source?.str("media_type") ?: block.str("mimeType") ?: "image/jpeg"
    val uri = when (block.optString("type")) {
        "image", "input_image", "image_url" -> when {
            source?.optString("type") == "base64" -> source.str("data")?.let { "data:$mime;base64,$it" }
            source?.optString("type") == "url" -> source.str("url")
            else -> block.str("url") ?: block.optJSONObject("image_url")?.str("url")
                ?: block.str("image_url") ?: block.str("data")?.let { "data:$mime;base64,$it" }
        }
        "localImage" -> block.str("path")
        else -> block.str("base64")?.let { "data:$mime;base64,$it" } ?: block.str("path")
    }
    uri?.takeIf { it.isNotBlank() }?.let { MessageImage(it, mime, block.str("name") ?: "图片") }
}

internal fun codexUserMessage(item: JSONObject): TimelineItem.UserMessage {
    val blocks = item.arr("content").objects()
    val images = messageImages(blocks.filter { it.optString("type") in setOf("image", "localImage", "input_image", "image_url") })
    val rawText = blocks.mapNotNull { block ->
        when (block.optString("type")) {
            "text" -> block.optString("text")
            "mention", "skill" -> "@" + block.optString("name")
            "image", "localImage", "input_image", "image_url" -> null
            else -> "[${block.optString("type")}]"
        }
    }.joinToString("\n")
    val documents = extractAttachedFileDocuments(rawText)
    val text = InAppBrowserPromptFormatter.stripAmbientContext(rawText)
    return TimelineItem.UserMessage(
        item.str("clientId") ?: item.optString("id"),
        text,
        imageCount = blocks.count { it.optString("type") in setOf("image", "localImage", "input_image", "image_url") },
        images = images,
        documents = documents,
    )
}

/** 提取 Claude `user` 事件中的原始文本内容（含合成中断标记，供中断判定与过滤共用）。 */
internal fun extractClaudeUserRawText(message: JSONObject): String {
    val content = message.optJSONObject("message")?.opt("content") ?: return ""
    if (content is String) return content
    val blocks = (content as? JSONArray)?.objects() ?: return ""
    return blocks.filter { it.optString("type") == "text" }.joinToString("\n") { it.optString("text") }
}

/** Used by both Claude's live stream and its history reader, including image-only turns. */
internal fun claudeUserMessage(message: JSONObject): TimelineItem.UserMessage? {
    if (
        message.optBoolean("isSynthetic") ||
        message.optBoolean("is_meta") ||
        message.optBoolean("isMeta") ||
        message.optBoolean("isCompactSummary") ||
        message.optBoolean("isVisibleInTranscriptOnly") ||
        message.optBoolean("isSidechain") ||
        message.optBoolean("isVirtual") ||
        message.optBoolean("isCompletedLocalCommand") ||
        message.optBoolean("interruptedByShutdown") ||
        // 后台任务完成通知是 Claude 自发轮次的输入，不是用户消息。
        isClaudeTaskNotificationFrame(message)
    ) return null
    val content = message.optJSONObject("message")?.opt("content") ?: return null
    val id = message.str("uuid") ?: newId()
    if (content is String) {
        val stripped = InAppBrowserPromptFormatter.stripAmbientContext(content)
        return stripped.takeIf { it.isNotBlank() && !isSyntheticNonUserTimelineMessage(it) }
            ?.let { TimelineItem.UserMessage(id, it) }
    }
    val blocks = (content as? JSONArray)?.objects() ?: return null
    val images = blocks.filter { it.optString("type") == "image" }
    val rawJoinedText = blocks
        .filter { it.optString("type") == "text" }
        .joinToString("\n") { it.optString("text") }
    val visibleTexts = blocks
        .filter { it.optString("type") == "text" }
        .map { InAppBrowserPromptFormatter.stripAmbientContext(it.optString("text")) }
        .filter { it.isNotBlank() && !isSyntheticNonUserTimelineMessage(it) }
    val joinedText = visibleTexts.joinToString("\n")
    val cleanedText = joinedText.takeUnless { isSyntheticNonUserTimelineMessage(it) }.orEmpty()
    val nativeDocs = blocks.filter { it.optString("type") == "document" }.map {
        MessageDocument(it.str("title") ?: "文档", it.str("mimeType") ?: it.optJSONObject("source")?.str("media_type") ?: "application/octet-stream")
    }
    val stagedDocs = extractAttachedFileDocuments(rawJoinedText)
    val documents = buildList {
        addAll(nativeDocs)
        stagedDocs.forEach { staged ->
            if (none { it.name == staged.name && (staged.stagedPath == null || it.stagedPath == staged.stagedPath) }) add(staged)
        }
    }
    val text = cleanedText.ifBlank {
        if (documents.isNotEmpty()) documents.joinToString("\n") { it.name.ifBlank { "[文档]" } } else ""
    }
    if (text.isBlank() && images.isEmpty() && documents.isEmpty()) return null
    return TimelineItem.UserMessage(id, text, imageCount = images.size, images = messageImages(images), documents = documents)
}

internal fun hubUserMessage(message: JSONObject): TimelineItem.UserMessage {
    val rawText = message.optString("text")
    return TimelineItem.UserMessage(
        message.str("id") ?: newId(),
        InAppBrowserPromptFormatter.stripAmbientContext(rawText),
        imageCount = maxOf(message.optInt("imageCount"), message.arr("images").length()),
        images = messageImages(message.arr("images").objects()),
        documents = extractAttachedFileDocuments(rawText),
    )
}

/** Stream acknowledgements may omit attachments and timing metadata already held locally. */
internal fun TimelineItem.preserveUserImages(previous: TimelineItem?): TimelineItem {
    if (this !is TimelineItem.UserMessage || previous !is TimelineItem.UserMessage || id != previous.id) return this
    return copy(documents = previous.documents.ifEmpty { documents }, images = images.ifEmpty { previous.images }, imageCount = maxOf(imageCount, previous.imageCount, images.size),
        turnId = turnId ?: previous.turnId, durationMs = durationMs ?: previous.durationMs,
        executionPlan = previous.executionPlan ?: executionPlan)
}
