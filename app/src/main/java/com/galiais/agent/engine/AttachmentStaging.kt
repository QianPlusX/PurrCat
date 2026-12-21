package com.galiais.agent.engine

import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val ATTACHED_FILES_BLOCK_RE = Regex(
    """(?is)\s*<attached-files(?:\s[^>]*)?>.*?</attached-files>\s*""",
)
private val ATTACHED_FILES_TRUNCATED_TAIL_RE = Regex(
    """(?is)\s*<attached-files(?:\s[^>]*)?>[\s\S]*$""",
)
private val ATTACHED_FILE_TAG_RE = Regex("""<file\s+([^>]+?)/?>""")
private val ATTACHED_ATTR_RE = Regex("""([a-zA-Z0-9_-]+)="([^"]*)"""")

internal const val INLINE_TEXT_FILE_MAX_BYTES = 48 * 1024
internal const val INLINE_TEXT_TOTAL_MAX_BYTES = 128 * 1024
internal const val ATTACHMENTS_WORKSPACE_DIR = ".purrcat-attachments"

/** 从发送给 Agent 的提示词中剥离 `<attached-files>...</attached-files>` 包装块，保证聊天回显与编辑还原简洁干净。 */
fun stripAttachedFilesBlock(text: String): String {
    if (text.isEmpty() || !text.contains("<attached-files", ignoreCase = true)) return text
    val withoutClosed = ATTACHED_FILES_BLOCK_RE.replace(text, "\n\n")
    val withoutTail = if (withoutClosed.contains("<attached-files", ignoreCase = true)) {
        ATTACHED_FILES_TRUNCATED_TAIL_RE.replace(withoutClosed, "")
    } else {
        withoutClosed
    }
    return withoutTail.replace(Regex("""\n{3,}"""), "\n\n").trim()
}

/** 从历史消息原始提示词的 `<attached-files>` 中恢复文件卡片元数据（跨进程/远端历史重建兜底）。 */
internal fun extractAttachedFileDocuments(rawText: String): List<MessageDocument> {
    if (rawText.isEmpty() || !rawText.contains("<attached-files", ignoreCase = true)) return emptyList()
    val out = mutableListOf<MessageDocument>()
    for (blockMatch in ATTACHED_FILES_BLOCK_RE.findAll(rawText)) {
        val block = blockMatch.value
        for (tagMatch in ATTACHED_FILE_TAG_RE.findAll(block)) {
            val attrs = mutableMapOf<String, String>()
            for (attr in ATTACHED_ATTR_RE.findAll(tagMatch.groupValues[1])) {
                attrs[attr.groupValues[1]] = unescapeXmlAttr(attr.groupValues[2])
            }
            val name = attrs["name"]?.takeIf { it.isNotBlank() } ?: continue
            val mime = attrs["mime"]?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
            val size = attrs["size"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val path = attrs["path"]?.takeIf { it.isNotBlank() }
            out += MessageDocument(name = name, mimeType = mime, sizeBytes = size, stagedPath = path)
        }
    }
    return out
}

/** 将任意用户文件名净化为安全的单层 Linux 文件名（无路径穿越、无控制字符、保留扩展名）。 */
internal fun sanitizeAttachmentFileName(raw: String): String {
    val leaf = raw.replace('\\', '/').substringAfterLast('/').trim()
        .replace(Regex("""[\u0000-\u001F\u007F]"""), "")
        .replace(Regex("""[*?"<>|:`$;&#]"""), "_")
        .replace(Regex("""\s+"""), " ")
        .trim('.')
        .trim()
    if (leaf.isEmpty() || leaf == "." || leaf == "..") return "attachment.bin"
    if (leaf.length <= 96) return leaf
    val dot = leaf.lastIndexOf('.')
    return if (dot in 1 until leaf.length - 1 && leaf.length - dot <= 16) {
        val ext = leaf.substring(dot)
        leaf.substring(0, (96 - ext.length).coerceAtLeast(1)).trimEnd() + ext
    } else {
        leaf.take(96)
    }
}

/** 选择对所有沙盒模式（含 workspace-write / ACP embeddedContext）均直接可读的附件落盘目录。 */
internal fun resolveAttachmentStagingDirectory(cwd: String?, sessionId: String): String {
    val cleanCwd = cwd?.trim()?.trimEnd('/')
    if (!cleanCwd.isNullOrBlank() && cleanCwd.startsWith("/") && !cleanCwd.contains('\u0000') &&
        cleanCwd.split('/').none { it == ".." }
    ) {
        return "$cleanCwd/$ATTACHMENTS_WORKSPACE_DIR"
    }
    val safeSession = sessionId.replace(Regex("""[^a-zA-Z0-9._-]"""), "_").ifBlank { "default" }.take(48)
    return "/home/agent/.galiais/attachments/$safeSession"
}

internal fun decodePendingDocumentBytes(doc: PendingClaudeDocument): ByteArray =
    if (doc.isPdf || doc.isBinary) Base64.getMimeDecoder().decode(doc.data)
    else doc.data.toByteArray(Charsets.UTF_8)

internal fun isClaudeNativeDocument(doc: PendingClaudeDocument): Boolean = when {
    doc.isPdf -> doc.byteSize in 1..DraftAttachmentStore.MAX_PDF_NATIVE_BYTES
    doc.isText -> doc.byteSize in 1..DraftAttachmentStore.MAX_TEXT_RAW_BYTES
    else -> false
}

internal data class StagedAttachmentEntry(
    val document: PendingClaudeDocument,
    val stagedPath: String? = null,
    val relativePath: String? = null,
    val inlineText: String? = null,
    val sizeBytes: Int = document.byteSize,
)

/** 生成结构化 `<attached-files>` 提示词包装段；展示层通过 [stripAttachedFilesBlock] 自动隐藏，Agent 则可精准定位并读取文件。 */
internal fun buildAttachedFilesPromptBlock(
    userPrompt: String,
    entries: List<StagedAttachmentEntry>,
    includeAcpMentionHints: Boolean = false,
): String {
    if (entries.isEmpty()) return userPrompt
    val trimmed = userPrompt.trim()
    val block = buildString {
        appendLine("<attached-files>")
        if (trimmed.isEmpty()) {
            appendLine("请查看并分析以下用户附加的文件。")
        } else {
            appendLine("用户随本条消息附加了以下文件：")
        }
        entries.forEach { entry ->
            val attrs = buildString {
                append("name=\"").append(escapeXmlAttr(entry.document.name)).append('"')
                append(" mime=\"").append(escapeXmlAttr(entry.document.mimeType)).append('"')
                append(" size=\"").append(entry.sizeBytes).append('"')
                entry.stagedPath?.let { append(" path=\"").append(escapeXmlAttr(it)).append('"') }
                entry.relativePath?.let { append(" relativePath=\"").append(escapeXmlAttr(it)).append('"') }
            }
            if (entry.inlineText != null) {
                appendLine("<file $attrs>")
                appendLine(entry.inlineText)
                appendLine("</file>")
            } else {
                appendLine("<file $attrs />")
            }
        }
        val stagedPaths = entries.mapNotNull { it.stagedPath }
        if (stagedPaths.isNotEmpty()) {
            appendLine("上述文件已同步至工作区本地路径，可直接使用读取/Shell/Python 工具打开、解析或处理。")
        }
        if (includeAcpMentionHints) {
            val mentions = entries.mapNotNull { entry ->
                if (entry.document.isText && !entry.relativePath.isNullOrBlank() && entry.inlineText == null) {
                    "@${entry.relativePath}"
                } else null
            }
            if (mentions.isNotEmpty()) {
                appendLine(mentions.joinToString(" "))
            }
        }
        append("</attached-files>")
    }
    return if (trimmed.isEmpty()) block else "$trimmed\n\n$block"
}

internal data class PreparedAttachmentDelivery(
    val wirePrompt: String,
    val claudeNativeDocuments: List<PendingClaudeDocument>,
    val allDocuments: List<PendingClaudeDocument>,
    val stagedPaths: Map<Int, String>,
)

/**
 * 统一准备任意类型附件的跨引擎投递载荷：
 * - Claude Code：符合原生限制的 PDF（<=5MB）与文本/代码（<=512KB）走原生 Anthropic `document` 块；
 *   其余二进制/Office/压缩包/音视频或超大文件自动写入工作区 `.purrcat-attachments/` 并注入路径清单；
 * - Codex / Antigravity / Pi / OpenCode / OMP / 插件驱动：所有文件写入工作区 `.purrcat-attachments/`，
 *   小文本/代码同时内联（总预算 <=128KB）确保只读/远端会话也可直接读取，二进制/PDF/大文件零 Base64 污染。
 */
internal suspend fun prepareAttachmentsForDelivery(
    key: ConversationKey,
    userPrompt: String,
    documents: List<PendingClaudeDocument>,
    cwd: String?,
    isRemoteDesktop: Boolean,
    stageFileBytes: suspend (path: String, bytes: ByteArray) -> Unit,
): PreparedAttachmentDelivery {
    if (documents.isEmpty()) {
        return PreparedAttachmentDelivery(userPrompt, emptyList(), emptyList(), emptyMap())
    }
    val dir = resolveAttachmentStagingDirectory(cwd, key.id)
    val cleanCwd = cwd?.trim()?.trimEnd('/')?.takeIf { it.startsWith("/") }
    val batchPrefix = com.galiais.agent.newId().replace("-", "").take(8)
    val stagedPaths = linkedMapOf<Int, String>()
    val claudeNative = mutableListOf<PendingClaudeDocument>()
    val promptEntries = mutableListOf<StagedAttachmentEntry>()
    var inlineBudgetLeft = INLINE_TEXT_TOTAL_MAX_BYTES

    documents.forEachIndexed { idx, doc ->
        if (key.engine.isClaudeFamily && isClaudeNativeDocument(doc)) {
            claudeNative += doc
            return@forEachIndexed
        }
        val rawBytes = decodePendingDocumentBytes(doc)
        val safeName = sanitizeAttachmentFileName(doc.name)
        val targetPath = "$dir/$batchPrefix-${idx + 1}-$safeName"
        val relativePath = if (cleanCwd != null && targetPath.startsWith("$cleanCwd/")) {
            targetPath.removePrefix("$cleanCwd/")
        } else null

        var stagedPath: String? = null
        var stageFailure: String? = null
        if (!isRemoteDesktop) {
            try {
                stageFileBytes(targetPath, rawBytes)
                stagedPath = targetPath
                stagedPaths[idx] = targetPath
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (err: Exception) {
                stageFailure = err.message ?: err.javaClass.simpleName
            }
        }

        val inlineText = if (doc.isText && rawBytes.size <= INLINE_TEXT_FILE_MAX_BYTES && rawBytes.size <= inlineBudgetLeft) {
            inlineBudgetLeft -= rawBytes.size
            doc.data
        } else null

        if (stagedPath == null && inlineText == null) {
            val detail = when {
                isRemoteDesktop -> "远端桌面会话暂不支持直接上传二进制或超大文件「${doc.name}」，请发送文本/图片或在远端目录引用文件"
                stageFailure != null -> "无法将文件「${doc.name}」写入运行环境：$stageFailure"
                else -> "无法投递文件「${doc.name}」"
            }
            error(detail)
        }
        promptEntries += StagedAttachmentEntry(
            document = doc,
            stagedPath = stagedPath,
            relativePath = if (stagedPath != null) relativePath else null,
            inlineText = inlineText,
            sizeBytes = rawBytes.size,
        )
    }

    val wirePrompt = buildAttachedFilesPromptBlock(
        userPrompt = userPrompt,
        entries = promptEntries,
        includeAcpMentionHints = key.engine.isAntigravityFamily,
    )
    return PreparedAttachmentDelivery(
        wirePrompt = wirePrompt,
        claudeNativeDocuments = claudeNative,
        allDocuments = documents,
        stagedPaths = stagedPaths,
    )
}

/** 供 ConversationRepository 统一调用：支持全引擎同时发送文字 + 图片 + 多类型文件。 */
internal suspend fun ConversationRepository.deliverAttachmentsForTurn(
    key: ConversationKey,
    clientId: String,
    text: String,
    images: List<ImageAttachment>,
    documents: List<PendingClaudeDocument>,
    steerTurnId: String? = null,
    beforeDispatch: () -> Unit = {},
) {
    val st = state(key)
    val cwd = st?.summary?.cwd
    val intercepted = if (steerTurnId == null) extensions.interceptBeforePrompt(key, text, cwd.orEmpty()) else text
    beforeDispatch()
    if (documents.isEmpty()) {
        if (steerTurnId != null) adapter(key.engine).steer(key, steerTurnId, intercepted, images, clientId)
        else adapter(key.engine).sendPreInserted(key, clientId, intercepted, images)
        return
    }
    val ws = WorkspaceFiles(runtime, envSsh)
    val prepared = prepareAttachmentsForDelivery(
        key = key,
        userPrompt = intercepted,
        documents = documents,
        cwd = cwd,
        isRemoteDesktop = st?.desktop != null,
        stageFileBytes = { path, bytes -> ws.writeBytes(path, bytes, maxBytes = DraftAttachmentStore.MAX_BINARY_RAW_BYTES) },
    )
    beforeDispatch()
    withContext(Dispatchers.IO) {
        messageImages.saveDocuments(key, clientId, prepared.allDocuments, prepared.stagedPaths)
    }
    if (key.engine.isClaudeFamily) {
        if (prepared.claudeNativeDocuments.isNotEmpty()) {
            claudeFor(key.engine).sendDocuments(
                key = key,
                clientId = clientId,
                text = prepared.wirePrompt,
                documents = prepared.claudeNativeDocuments,
                attachments = images,
                persistDocuments = false,
            )
        } else {
            claudeFor(key.engine).sendPreInserted(key, clientId, prepared.wirePrompt, images)
        }
    } else if (steerTurnId != null) {
        adapter(key.engine).steer(key, steerTurnId, prepared.wirePrompt, images, clientId)
    } else {
        adapter(key.engine).sendPreInserted(key, clientId, prepared.wirePrompt, images)
    }
}

/** Codex 排队时若携带文件附件，先写入工作区再交由 Codex 服务端原生队列执行。 */
internal suspend fun ConversationRepository.preparePromptForCodexQueue(
    key: ConversationKey,
    text: String,
    documents: List<PendingClaudeDocument>,
): String {
    if (documents.isEmpty()) return text
    val st = state(key)
    val ws = WorkspaceFiles(runtime, envSsh)
    val prepared = prepareAttachmentsForDelivery(
        key = key,
        userPrompt = text,
        documents = documents,
        cwd = st?.summary?.cwd,
        isRemoteDesktop = st?.desktop != null,
        stageFileBytes = { path, bytes -> ws.writeBytes(path, bytes, maxBytes = DraftAttachmentStore.MAX_BINARY_RAW_BYTES) },
    )
    return prepared.wirePrompt
}

internal suspend fun ConversationRepository.readMessageDocumentPayload(
    key: ConversationKey,
    messageId: String,
    doc: MessageDocument,
): PendingClaudeDocument? = withContext(Dispatchers.IO) {
    messageImages.readDocumentPayload(key, messageId, doc)
}

internal suspend fun ConversationRepository.restoreMessageDocumentsSafe(
    key: ConversationKey,
    message: TimelineItem.UserMessage,
): List<PendingClaudeDocument> = withContext(Dispatchers.IO) {
    runCatching { messageImages.restoreDocuments(key, message) }.getOrDefault(emptyList())
}

internal fun ConversationRepository.newAttachmentClientId(key: ConversationKey, operationId: String = com.galiais.agent.newId()): String = when {
    key.engine.isCodexFamily -> "local-$operationId"
    key.engine.isClaudeFamily -> operationId
    else -> "user-$operationId"
}

private fun escapeXmlAttr(value: String): String = value
    .replace("&", "&amp;")
    .replace("\"", "&quot;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\n", " ")
    .replace("\r", " ")

private fun unescapeXmlAttr(value: String): String = value
    .replace("&gt;", ">")
    .replace("&lt;", "<")
    .replace("&quot;", "\"")
    .replace("&amp;", "&")
