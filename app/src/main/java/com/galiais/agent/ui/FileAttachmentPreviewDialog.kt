package com.galiais.agent.ui

import android.content.ClipData
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.MessageDocument
import com.galiais.agent.engine.PendingClaudeDocument
import com.galiais.agent.ui.ds.SolTextRole
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val FILE_TEXT_PREVIEW_LIMIT = 24_000

internal val LocalDocumentPreviewHandler = staticCompositionLocalOf<((String, MessageDocument) -> Unit)?> { null }

internal data class FileCategoryVisual(
    val icon: ImageVector,
    val fg: Color,
    val bg: Color,
)

@Composable
internal fun fileCategoryVisual(category: FileAttachmentCategory): FileCategoryVisual = when (category) {
    FileAttachmentCategory.PDF -> FileCategoryVisual(GaliaisIcons.FilePdf, G.danger, G.dangerTint)
    FileAttachmentCategory.CODE -> FileCategoryVisual(GaliaisIcons.FileCode, G.accent, G.accentContainer)
    FileAttachmentCategory.DOCUMENT -> FileCategoryVisual(GaliaisIcons.FileLines, G.accent, G.accentContainer)
    FileAttachmentCategory.SPREADSHEET -> FileCategoryVisual(GaliaisIcons.FileSpreadsheet, G.success, G.successTint)
    FileAttachmentCategory.ARCHIVE -> FileCategoryVisual(GaliaisIcons.FileZipper, G.warning, G.warningTint)
    FileAttachmentCategory.AUDIO -> FileCategoryVisual(GaliaisIcons.Music, G.accent, G.accentContainer)
    FileAttachmentCategory.VIDEO -> FileCategoryVisual(GaliaisIcons.Film, G.warning, G.warningTint)
    FileAttachmentCategory.DATA -> FileCategoryVisual(GaliaisIcons.Database, G.ink, G.surfaceSubtle)
    FileAttachmentCategory.GENERIC -> FileCategoryVisual(GaliaisIcons.File, G.inkMuted, G.surfaceSubtle)
}

/** 若历史消息正文仅为自动生成的旧版 `[文档：name]` 或纯文件名占位，渲染文件卡片时跳过重复文字。 */
internal fun shouldHideLegacyDocumentPlaceholder(
    cleanUserText: String,
    documents: List<MessageDocument>,
): Boolean {
    if (documents.isEmpty()) return false
    val trimmed = cleanUserText.trim()
    if (trimmed.isEmpty()) return true
    val first = documents.first().name.trim()
    if (first.isNotEmpty() && trimmed == "[文档：$first]") return true
    val joinedNames = documents.joinToString("\n") { it.name.trim() }.trim()
    return joinedNames.isNotEmpty() && trimmed == joinedNames
}

/** 用户消息气泡内的已附加文件卡片条（全引擎通用，支持点击预览/查看路径与长按消息菜单）。 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun MessageDocumentChips(
    messageId: String,
    documents: List<MessageDocument>,
    onLongClick: (() -> Unit)? = null,
) {
    if (documents.isEmpty()) return
    val openPreview = LocalDocumentPreviewHandler.current
    val chipBg = G.onUserBubble.copy(alpha = if (G.dark) 0.14f else 0.10f)
    val chipBorder = G.onUserBubble.copy(alpha = 0.22f)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        documents.forEach { doc ->
            val category = remember(doc.name, doc.mimeType) { classifyFileCategory(doc.name, doc.mimeType) }
            val badge = remember(doc.name, doc.mimeType) { fileBadgeLabel(doc.name, doc.mimeType) }
            val visual = fileCategoryVisual(category)
            val meta = remember(badge, doc.sizeBytes) {
                if (doc.sizeBytes > 0) "$badge · ${formatAttachmentBytes(doc.sizeBytes)}" else badge
            }
            Surface(
                modifier = Modifier
                    .widthIn(max = 264.dp)
                    .clip(D.shape(10.dp))
                    .semantics { contentDescription = "查看附件文件：${doc.name}" }
                    .combinedClickable(
                        role = Role.Button,
                        onClick = { openPreview?.invoke(messageId, doc) },
                        onLongClick = onLongClick,
                    ),
                shape = D.shape(10.dp),
                color = chipBg,
                border = BorderStroke(0.6.dp, chipBorder),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(D.shape(6.dp))
                            .background(visual.bg),
                        contentAlignment = Alignment.Center,
                    ) {
                        SolIcon(visual.icon, contentDescription = null, tint = visual.fg, modifier = Modifier.size(13.dp))
                    }
                    Column(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text(
                            text = doc.name,
                            style = SolTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = G.onUserBubble,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = meta,
                            style = SolTextRole.Metadata.style(),
                            color = G.onUserBubble.copy(alpha = 0.76f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/** 统一文件附件预览与详情弹窗：支持输入框待发文件与已发送消息文件。 */
@Composable
internal fun FileAttachmentPreviewDialog(
    name: String,
    mimeType: String,
    sizeBytes: Int,
    textContent: String? = null,
    stagedPath: String? = null,
    deliveryHint: String? = null,
    onRemove: (() -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copiedLabel by remember(name, textContent, stagedPath) { mutableStateOf<String?>(null) }
    LaunchedEffect(copiedLabel) {
        if (copiedLabel != null) {
            delay(1400)
            copiedLabel = null
        }
    }
    val category = remember(name, mimeType) { classifyFileCategory(name, mimeType) }
    val badge = remember(name, mimeType) { fileBadgeLabel(name, mimeType) }
    val visual = fileCategoryVisual(category)
    val truncatedText = remember(textContent) {
        if (textContent == null) null
        else if (textContent.length > FILE_TEXT_PREVIEW_LIMIT) {
            textContent.take(FILE_TEXT_PREVIEW_LIMIT) + "\n\n…（预览已截断，完整内容将一并发送）"
        } else textContent
    }
    val lineCount = remember(textContent) { textContent?.count { it == '\n' }?.plus(1) ?: 0 }

    GaliaisAlertDialog(
        onDismissRequest = onDismiss,
        title = name,
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (onRemove != null) {
                    CompactActionButton(text = "移除", onClick = onRemove)
                }
                if (textContent != null) {
                    CompactActionButton(
                        text = if (copiedLabel == "内容已复制") "已复制" else "复制内容",
                        tonal = true,
                        onClick = {
                            scope.launch {
                                clipboard.setClipEntry(ClipData.newPlainText(name, textContent).toClipEntry())
                                copiedLabel = "内容已复制"
                            }
                        },
                    )
                } else if (!stagedPath.isNullOrBlank()) {
                    CompactActionButton(
                        text = if (copiedLabel == "路径已复制") "已复制" else "复制路径",
                        tonal = true,
                        onClick = {
                            scope.launch {
                                clipboard.setClipEntry(ClipData.newPlainText("path", stagedPath).toClipEntry())
                                copiedLabel = "路径已复制"
                            }
                        },
                    )
                }
                CompactActionButton(text = "关闭", primary = true, onClick = onDismiss)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(D.shape(8.dp))
                            .background(visual.bg),
                        contentAlignment = Alignment.Center,
                    ) {
                        SolIcon(visual.icon, contentDescription = null, tint = visual.fg, modifier = Modifier.size(16.dp))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = buildList {
                                add(badge)
                                if (sizeBytes > 0) add(formatAttachmentBytes(sizeBytes))
                                if (lineCount > 0) add("$lineCount 行")
                            }.joinToString(" · "),
                            style = SolTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = G.ink,
                        )
                        Text(
                            text = mimeType.ifBlank { "application/octet-stream" },
                            style = SolTextRole.CodeCaption.style(),
                            color = G.inkMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                if (!deliveryHint.isNullOrBlank()) {
                    Surface(
                        shape = D.shape(8.dp),
                        color = G.surfaceSubtle,
                        border = BorderStroke(D.borderWidth, G.border),
                    ) {
                        Text(
                            text = deliveryHint,
                            style = SolTheme.typography.bodySmall,
                            color = G.inkMuted,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                        )
                    }
                }

                if (!stagedPath.isNullOrBlank()) {
                    Surface(
                        shape = D.shape(8.dp),
                        color = G.surfaceSubtle,
                        border = BorderStroke(D.borderWidth, G.border),
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text("工作区路径", style = SolTextRole.Metadata.style(), color = G.inkMuted)
                            Text(
                                text = stagedPath,
                                style = SolTextRole.CodeCaption.style(),
                                color = G.ink,
                            )
                        }
                    }
                }

                if (truncatedText != null) {
                    Surface(
                        shape = D.shape(10.dp),
                        color = G.surfaceSubtle,
                        border = BorderStroke(D.borderWidth, G.border),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 100.dp, max = 320.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(10.dp),
                        ) {
                            Text(
                                text = truncatedText,
                                style = SolTextRole.CodeCaption.style(),
                                color = G.ink,
                            )
                        }
                    }
                } else {
                    Spacer(Modifier.size(2.dp))
                }
            }
        },
    )
}

internal fun describePendingFileDeliveryHint(
    doc: PendingClaudeDocument,
    isClaudeEngine: Boolean,
): String = when {
    isClaudeEngine && doc.isPdf && doc.byteSize <= com.galiais.agent.engine.DraftAttachmentStore.MAX_PDF_NATIVE_BYTES ->
        "将作为 Claude 原生 PDF 文档块发送"
    isClaudeEngine && doc.isText ->
        "将作为 Claude 原生文本文档块发送"
    doc.isText ->
        "发送时将同步至工作区，并附带文本内容供当前 Agent 读取"
    else ->
        "发送时将自动同步至当前工作区 .purrcat-attachments/ 目录，供 Agent 使用工具直接读取与解析"
}
