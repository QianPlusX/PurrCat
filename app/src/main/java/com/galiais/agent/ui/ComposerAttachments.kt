package com.galiais.agent.ui

import android.content.ClipData
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.DraftAttachmentStore
import com.galiais.agent.engine.ImageAttachment
import com.galiais.agent.engine.PendingClaudeDocument
import com.galiais.agent.ui.ds.SolProgressArc
import com.galiais.agent.ui.ds.SolSkeleton
import com.galiais.agent.ui.ds.SolTextRole
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Base64

private val COMPOSER_TILE_SIZE = 76.dp
private val COMPOSER_TILE_RADIUS = 14.dp
private const val PASTED_TEXT_DIALOG_PREVIEW_LIMIT = 24_000

/**
 * Codex 26.1212 对标等高横滑附件条：
 * - 图片缩略图、导入中骨架占位、PDF/文档卡与超长粘贴文本卡统一采用等高圆角方块，单行横向滚动永不撑爆输入框；
 * - 触屏常显高对比移除按钮与标注入口；底部附紧凑汇总栏与「前后对比」快捷入口。
 */
@Composable
internal fun ComposerAttachmentStrip(
    images: List<ImageAttachment>,
    importingImageCount: Int,
    documents: List<PendingClaudeDocument>,
    importingFileCount: Int = 0,
    pastedTexts: List<PastedTextAttachment>,
    visionUnsupported: Boolean,
    onPreviewImageAt: (Int) -> Unit,
    onAnnotateImage: (ImageAttachment) -> Unit,
    onRemoveImage: (ImageAttachment) -> Unit,
    onCompareImages: () -> Unit,
    onPreviewDocument: (PendingClaudeDocument) -> Unit,
    onRemoveDocument: (PendingClaudeDocument) -> Unit,
    onPreviewPastedText: (PastedTextAttachment) -> Unit,
    onRemovePastedText: (PastedTextAttachment) -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasItems = images.isNotEmpty() || importingImageCount > 0 || documents.isNotEmpty() || importingFileCount > 0 || pastedTexts.isNotEmpty()
    if (!hasItems) return

    Column(
        modifier = modifier.fillMaxWidth().padding(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            images.forEachIndexed { idx, att ->
                key(att.id) {
                    ComposerImageTile(
                        attachment = att,
                        visionUnsupported = visionUnsupported && documents.isEmpty(),
                        onPreview = { onPreviewImageAt(idx) },
                        onAnnotate = { onAnnotateImage(att) },
                        onRemove = { onRemoveImage(att) },
                    )
                }
            }
            repeat(importingImageCount.coerceIn(0, 4)) { idx ->
                key("importing-img-$idx") {
                    ComposerImportingTile(label = "处理图片…")
                }
            }
            documents.forEachIndexed { idx, doc ->
                key("doc-$idx-${doc.name}-${doc.mimeType}-${doc.data.length}") {
                    ComposerDocumentTile(
                        document = doc,
                        onPreview = { onPreviewDocument(doc) },
                        onRemove = { onRemoveDocument(doc) },
                    )
                }
            }
            repeat(importingFileCount.coerceIn(0, 4)) { idx ->
                key("importing-file-$idx") {
                    ComposerImportingTile(label = "读取文件…")
                }
            }
            pastedTexts.forEach { pasted ->
                key(pasted.id) {
                    ComposerPastedTextTile(
                        attachment = pasted,
                        onPreview = { onPreviewPastedText(pasted) },
                        onRemove = { onRemovePastedText(pasted) },
                    )
                }
            }
        }

        val totalImageBytes = remember(images) { images.sumOf { it.bytes } }
        val totalDocBytes = remember(documents) { documents.sumOf { it.byteSize } }
        val metaParts = buildList {
            if (images.isNotEmpty()) {
                add("图片 ${images.size}/${DraftAttachmentStore.MAX_IMAGES} · ${formatAttachmentBytes(totalImageBytes)}")
            }
            if (documents.isNotEmpty()) {
                add("文件 ${documents.size}/${DraftAttachmentStore.MAX_FILES} · ${formatAttachmentBytes(totalDocBytes)}")
            }
            if (importingImageCount > 0) {
                add("正在处理 $importingImageCount 张图片")
            }
            if (importingFileCount > 0) {
                add("正在读取 $importingFileCount 个文件")
            }
            if (pastedTexts.isNotEmpty()) {
                val totalChars = pastedTexts.sumOf { it.charCount }
                add("粘贴文本 ${pastedTexts.size} 段 · ${formatCompactCharCount(totalChars)}")
            }
            if (visionUnsupported && documents.isNotEmpty() && images.isNotEmpty()) {
                add("当前模型不支持图片，本次发送文件并保留图片")
            }
        }
        if (metaParts.isNotEmpty() || images.size >= 2) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (metaParts.isNotEmpty()) {
                    Text(
                        text = metaParts.joinToString(" · "),
                        style = SolTextRole.Metadata.style(),
                        color = if (visionUnsupported && images.isNotEmpty() && documents.isEmpty()) G.warning else G.inkMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                if (images.size >= 2) {
                    TagPill(
                        text = "前后对比",
                        fg = G.accent,
                        bg = G.accentContainer,
                        onClick = onCompareImages,
                    )
                }
            }
        }
    }
}

@Composable
private fun ComposerImageTile(
    attachment: ImageAttachment,
    visionUnsupported: Boolean,
    onPreview: () -> Unit,
    onAnnotate: (() -> Unit)?,
    onRemove: () -> Unit,
) {
    val dataUrl = remember(attachment.base64, attachment.mimeType) { attachment.dataUrl }
    var thumbnail by remember(dataUrl) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(dataUrl) {
        thumbnail = withContext(Dispatchers.IO) {
            runCatching {
                decodePreviewBitmap(Base64.getMimeDecoder().decode(dataUrl.substringAfter(',')), 256)?.asImageBitmap()
            }.getOrNull()
        }
    }
    Surface(
        modifier = Modifier.size(COMPOSER_TILE_SIZE),
        shape = D.shape(COMPOSER_TILE_RADIUS),
        color = G.surfaceSubtle,
        border = BorderStroke(
            width = if (visionUnsupported) 1.25.dp else D.borderWidth,
            color = if (visionUnsupported) G.warning else G.border,
        ),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .semantics { contentDescription = "查看图片：${attachment.name}" }
                    .clickable(role = Role.Button, onClick = onPreview),
                contentAlignment = Alignment.Center,
            ) {
                val bitmap = thumbnail
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    SolSkeleton(modifier = Modifier.fillMaxSize(), shape = D.shape(COMPOSER_TILE_RADIUS))
                    SolIcon(GaliaisIcons.Image, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(20.dp))
                }
                // 底部细微暗幕 + 文件体积角标
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                listOf(Color.Transparent, Color.Black.copy(alpha = 0.68f)),
                            ),
                        )
                        .padding(start = if (onAnnotate != null) 28.dp else 6.dp, end = 6.dp, top = 8.dp, bottom = 4.dp),
                    contentAlignment = Alignment.BottomEnd,
                ) {
                    Text(
                        text = formatAttachmentBytes(attachment.bytes),
                        style = SolTextRole.Metadata.style(),
                        color = Color.White,
                        maxLines = 1,
                    )
                }
            }
            // 左下角快速标注入口
            if (onAnnotate != null) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(4.dp)
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.62f))
                        .semantics { contentDescription = "标注图片" }
                        .clickable(role = Role.Button, onClick = onAnnotate),
                    contentAlignment = Alignment.Center,
                ) {
                    SolIcon(GaliaisIcons.Edit, contentDescription = null, tint = Color.White, modifier = Modifier.size(11.dp))
                }
            }
            // 右上角触屏常显移除按钮
            ComposerTileRemoveBadge(
                contentDescription = "移除图片",
                onClick = onRemove,
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
            )
        }
    }
}

@Composable
private fun ComposerImportingTile(label: String) {
    Surface(
        modifier = Modifier.size(COMPOSER_TILE_SIZE),
        shape = D.shape(COMPOSER_TILE_RADIUS),
        color = G.surfaceSubtle,
        border = BorderStroke(D.borderWidth, G.border),
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            SolSkeleton(modifier = Modifier.fillMaxSize(), shape = D.shape(COMPOSER_TILE_RADIUS))
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                SolProgressArc(color = G.accent, size = 18.dp, strokeWidth = 2.dp)
                Text(
                    text = label,
                    style = SolTextRole.Metadata.style(),
                    color = G.inkMuted,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun ComposerDocumentTile(
    document: PendingClaudeDocument,
    onPreview: () -> Unit,
    onRemove: () -> Unit,
) {
    val bytes = remember(document) { document.byteSize }
    val category = remember(document.name, document.mimeType) { classifyFileCategory(document.name, document.mimeType) }
    val badge = remember(document.name, document.mimeType) { fileBadgeLabel(document.name, document.mimeType) }
    val visual = fileCategoryVisual(category)
    Surface(
        modifier = Modifier.size(COMPOSER_TILE_SIZE),
        shape = D.shape(COMPOSER_TILE_RADIUS),
        color = G.surface,
        border = BorderStroke(D.borderWidth, G.border),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .semantics { contentDescription = "查看文件：${document.name}" }
                    .clickable(role = Role.Button, onClick = onPreview),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().weight(1f).background(visual.bg).padding(horizontal = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    SolIcon(visual.icon, contentDescription = null, tint = visual.fg, modifier = Modifier.size(16.dp))
                    Text(
                        text = "$badge · ${formatAttachmentBytes(bytes)}",
                        style = SolTextRole.Metadata.style(),
                        fontWeight = FontWeight.SemiBold,
                        color = visual.fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    modifier = Modifier.fillMaxWidth().background(G.surface).padding(horizontal = 6.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = document.name,
                        style = SolTextRole.Metadata.style(),
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            ComposerTileRemoveBadge(
                contentDescription = "移除文件",
                onClick = onRemove,
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
            )
        }
    }
}

@Composable
private fun ComposerPastedTextTile(
    attachment: PastedTextAttachment,
    onPreview: () -> Unit,
    onRemove: () -> Unit,
) {
    Surface(
        modifier = Modifier.size(COMPOSER_TILE_SIZE),
        shape = D.shape(COMPOSER_TILE_RADIUS),
        color = G.surface,
        border = BorderStroke(D.borderWidth, G.border),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .semantics { contentDescription = "查看粘贴文本：${attachment.name}" }
                    .clickable(role = Role.Button, onClick = onPreview),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .background(G.surfaceSubtle)
                        .padding(start = 6.dp, end = 22.dp, top = 6.dp, bottom = 4.dp),
                ) {
                    Text(
                        text = attachment.previewExcerpt.ifBlank { "(空白文本)" },
                        style = SolTextRole.CodeCaption.style(),
                        color = G.inkMuted,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().background(G.surface).padding(horizontal = 5.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    SolIcon(GaliaisIcons.ClipboardPaste, contentDescription = null, tint = G.accent, modifier = Modifier.size(10.dp))
                    Text(
                        text = formatCompactCharCount(attachment.charCount),
                        style = SolTextRole.Metadata.style(),
                        fontWeight = FontWeight.Medium,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            ComposerTileRemoveBadge(
                contentDescription = "移除粘贴文本",
                onClick = onRemove,
                modifier = Modifier.align(Alignment.TopEnd).padding(4.dp),
            )
        }
    }
}

@Composable
private fun ComposerTileRemoveBadge(
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(21.dp)
            .clip(CircleShape)
            .background(Color.Black.copy(alpha = 0.68f))
            .semantics { this.contentDescription = contentDescription }
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        SolIcon(GaliaisIcons.Close, contentDescription = null, tint = Color.White, modifier = Modifier.size(11.dp))
    }
}

/** 附件误删保护撤销条（4.5 秒后自动收起）。 */
@Composable
internal fun AttachmentUndoBar(
    undo: RemovedAttachmentUndo?,
    onUndo: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    LaunchedEffect(undo) {
        if (undo != null) {
            delay(4_500L)
            onDismiss()
        }
    }
    AnimatedVisibility(
        visible = undo != null,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
        modifier = modifier,
    ) {
        undo?.let { item ->
            Surface(
                modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                shape = D.shape(10.dp),
                color = G.surfaceSubtle,
                border = BorderStroke(D.hairline, G.border),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SolIcon(GaliaisIcons.Undo, contentDescription = null, tint = G.accent, modifier = Modifier.size(13.dp))
                    Text(
                        text = "已移除「${item.label}」",
                        style = SolTheme.typography.labelSmall,
                        color = G.inkMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TagPill(
                        text = "撤销",
                        fg = G.accent,
                        bg = G.accentContainer,
                        onClick = onUndo,
                    )
                    Box(
                        modifier = Modifier
                            .size(24.dp)
                            .clip(CircleShape)
                            .semantics { contentDescription = "关闭撤销提示" }
                            .clickable(role = Role.Button, onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        SolIcon(GaliaisIcons.Close, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(12.dp))
                    }
                }
            }
        }
    }
}

/** 超长粘贴文本附件预览弹窗：支持全文预览、复制、放回输入框（Keep paste）与移除。 */
@Composable
internal fun PastedTextPreviewDialog(
    attachment: PastedTextAttachment,
    onKeepInComposer: () -> Unit,
    onRemove: () -> Unit,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var copied by remember(attachment.id) { mutableStateOf(false) }
    val truncated = attachment.text.length > PASTED_TEXT_DIALOG_PREVIEW_LIMIT
    val displayText = remember(attachment.id, attachment.text) {
        if (truncated) attachment.text.take(PASTED_TEXT_DIALOG_PREVIEW_LIMIT) else attachment.text
    }

    GaliaisAlertDialog(
        onDismissRequest = onDismiss,
        title = attachment.name,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "${attachment.charCount} 字 · ${attachment.lineCount} 行 · 发送时将自动附带",
                        style = SolTheme.typography.labelSmall,
                        color = G.inkMuted,
                        modifier = Modifier.weight(1f),
                    )
                    TagPill(
                        text = if (copied) "已复制" else "复制",
                        fg = if (copied) G.success else G.ink,
                        bg = if (copied) G.successTint else G.surfaceSubtle,
                        onClick = {
                            scope.launch {
                                clipboard.setClipEntry(ClipData.newPlainText(attachment.name, attachment.text).toClipEntry())
                                copied = true
                            }
                        },
                    )
                }
                Surface(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 320.dp),
                    shape = D.shape(10.dp),
                    color = G.surfaceSubtle,
                    border = BorderStroke(D.borderWidth, G.border),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = displayText,
                            style = SolTextRole.CodeCaption.style(),
                            color = G.ink,
                        )
                        if (truncated) {
                            Text(
                                text = "… 预览仅展示前 $PASTED_TEXT_DIALOG_PREVIEW_LIMIT 字，发送时将完整附带全部 ${attachment.charCount} 字",
                                style = SolTheme.typography.labelSmall,
                                color = G.inkMuted,
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompactActionButton(
                        text = "放回输入框",
                        tonal = true,
                        onClick = onKeepInComposer,
                    )
                    CompactActionButton(
                        text = "移除附件",
                        onClick = onRemove,
                    )
                }
            }
        },
        confirmButton = {
            CompactActionButton(text = "关闭", primary = true, onClick = onDismiss)
        },
    )
}
