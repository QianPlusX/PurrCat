package com.galiais.agent.ui.browser

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.browser.BrowserAnnotation
import com.galiais.agent.engine.browser.BrowserAnnotationKind
import com.galiais.agent.engine.browser.BrowserDesignChange
import com.galiais.agent.engine.browser.BrowserTab
import com.galiais.agent.engine.browser.InAppBrowserEngine
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.CrispCard
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.GaliaisSheetScaffold
import com.galiais.agent.ui.Hairline
import com.galiais.agent.ui.SolIcon
import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Surface
import com.galiais.agent.ui.TagPill
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolField
import com.galiais.agent.ui.ds.SolIconButton
import com.galiais.agent.ui.ds.SolSegmentItem
import com.galiais.agent.ui.ds.SolSegmentedControl
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolSurface
import com.galiais.agent.ui.ds.SolSurfaceRole
import com.galiais.agent.ui.ds.SolSwitch
import com.galiais.agent.ui.ds.SolTextInput
import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.ui.rememberGaliaisHaptics

/**
 * 视觉批注编辑底部抽屉（原生 `GaliaisSheetScaffold`，与 PurrCat 全站抽屉动效、圆角与层级完全一致）：
 * 展示目标元素/区域/选区文本元数据、自动裁剪截图预览，支持一键切入样式微调（Design Editor）。
 */
@Composable
internal fun BrowserCommentEditorDialog(
    annotation: BrowserAnnotation,
    isExisting: Boolean,
    onSave: (BrowserAnnotation) -> Unit,
    onDelete: (() -> Unit)?,
    onSwitchToDesign: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    var comment by remember(annotation.id) { mutableStateOf(annotation.comment) }
    val previewBmp by produceState<ImageBitmap?>(initialValue = null, key1 = annotation.screenshotBase64) {
        value = annotation.screenshotBase64?.let { b64 ->
            withContext(Dispatchers.Default) {
                runCatching {
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }.getOrNull()
            }
        }
    }
    val elementTitle = annotation.tag.takeIf { it.isNotBlank() }?.let { "<$it>" } ?: annotation.kind.label

    GaliaisSheetScaffold(
        title = "批注 #${annotation.number} · $elementTitle",
        subtitle = annotation.kind.label + annotation.frameworkHint.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty(),
        onDismiss = onDismiss,
        headerAction = if (onSwitchToDesign != null && annotation.kind == BrowserAnnotationKind.ELEMENT && annotation.selector.isNotBlank()) ({
            CompactActionButton("样式微调", icon = GaliaisIcons.Palette, tonal = true, onClick = onSwitchToDesign)
        }) else null,
        footer = {
            if (isExisting && onDelete != null) {
                CompactActionButton("删除", danger = true, icon = GaliaisIcons.Trash, onClick = onDelete)
            }
            Spacer(Modifier.weight(1f))
            CompactActionButton("取消", onClick = onDismiss)
            SolButton(
                text = "保存批注",
                size = SolSize.Sm,
                enabled = comment.isNotBlank(),
                onClick = { onSave(annotation.copy(comment = comment.trim())) },
            )
        },
    ) {
        if (annotation.selector.isNotBlank() || annotation.rect.width > 0 || annotation.role.isNotBlank()) {
            SolSurface(
                role = SolSurfaceRole.Subtle,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
                verticalSpacing = 4.dp,
            ) {
                if (annotation.selector.isNotBlank()) {
                    Text(
                        annotation.selector,
                        style = SolTextRole.Code.style(),
                        color = G.ink,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val meta = buildList {
                    if (annotation.rect.width > 0 || annotation.rect.height > 0) add("${annotation.rect.width}×${annotation.rect.height}px")
                    if (annotation.role.isNotBlank()) add("role=${annotation.role}")
                    if (annotation.name.isNotBlank()) add("“${annotation.name.take(36)}”")
                }.joinToString(" · ")
                if (meta.isNotBlank()) {
                    Text(meta, style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (annotation.selectedText.isNotBlank()) {
            SolSurface(
                role = SolSurfaceRole.Subtle,
                containerColor = G.accentContainer.copy(alpha = if (G.dark) 0.35f else 0.45f),
                contentPadding = PaddingValues(10.dp),
            ) {
                Text(
                    "“${annotation.selectedText.take(260)}”",
                    style = SolTheme.typography.bodySmall,
                    color = G.ink,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        previewBmp?.let { bmp ->
            Image(
                bitmap = bmp,
                contentDescription = "批注区域预览",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 156.dp)
                    .clip(D.cardShape)
                    .border(D.hairline, G.border, D.cardShape),
            )
        }
        SolField(label = "批注说明", helperText = "保存后将连同精确元素定位一并发送给 Agent") {
            SolTextInput(
                value = comment,
                onValueChange = { comment = it },
                placeholder = "描述希望修改的视觉细节或交互问题…",
                singleLine = false,
                maxLines = 5,
            )
        }
    }
}

private val COLOR_SWATCHES = listOf(
    "#0f172a", "#ffffff", "#2563eb", "#7c3aed", "#059669",
    "#d97706", "#dc2626", "#f1f5f9", "#e2e8f0", "transparent",
)

/**
 * 实时视觉样式编辑器抽屉（与 PurrCat `D.sheetShape` + `SolSegmentedControl` 一体化设计）：
 * 柔和圆角顶盖贴合在网页下方，实时更新上方网页的 CSS 样式与文本，支持「看原样」对比与单项重置。
 */
@Composable
internal fun BrowserDesignEditorDrawer(
    engine: InAppBrowserEngine,
    tab: BrowserTab,
    design: BrowserDesignChange,
    onClose: () -> Unit,
    drawerHeight: Dp = 296.dp,
    modifier: Modifier = Modifier,
) {
    var activeTab by remember { mutableIntStateOf(0) } // 0=文本, 1=外观, 2=布局, 3=间距
    var lockPadH by remember { mutableStateOf(true) }
    var lockPadV by remember { mutableStateOf(true) }
    var lockMarH by remember { mutableStateOf(true) }
    var lockMarV by remember { mutableStateOf(true) }
    var draftStyles by remember(design.id) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var draftText by remember(design.id) { mutableStateOf(design.editedText ?: design.originalText.orEmpty()) }
    var draftNote by remember(design.id) { mutableStateOf(design.note) }

    fun currentStyle(prop: String): String =
        draftStyles[prop] ?: design.styles[prop] ?: design.computedStyles[prop].orEmpty()

    fun updateStyle(prop: String, rawValue: String) {
        draftStyles = draftStyles + (prop to rawValue)
        val trimmed = rawValue.trim()
        val nextMap = design.styles.toMutableMap()
        if (trimmed.isEmpty()) nextMap.remove(prop) else nextMap[prop] = trimmed
        engine.upsertDesignChange(tab.id, design.copy(styles = nextMap))
    }

    fun updatePairedSpacing(base: String, side: String, rawValue: String, lockH: Boolean, lockV: Boolean) {
        val nextDraft = draftStyles.toMutableMap()
        val nextMap = design.styles.toMutableMap()
        val trimmed = rawValue.trim()
        val sides = when {
            (side == "left" || side == "right") && lockH -> listOf("left", "right")
            (side == "top" || side == "bottom") && lockV -> listOf("top", "bottom")
            else -> listOf(side)
        }
        sides.forEach { s ->
            val key = "$base-$s"
            nextDraft[key] = rawValue
            if (trimmed.isEmpty()) nextMap.remove(key) else nextMap[key] = trimmed
        }
        draftStyles = nextDraft
        engine.upsertDesignChange(tab.id, design.copy(styles = nextMap))
    }

    Surface(
        modifier = modifier.fillMaxWidth().height(drawerHeight),
        shape = D.sheetShape,
        color = G.surface,
        border = BorderStroke(D.hairline, G.border),
    ) {
        Column(Modifier.fillMaxWidth()) {
            // Subtle sheet handle pill
            Box(
                modifier = Modifier.fillMaxWidth().padding(top = 7.dp, bottom = 3.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .width(30.dp)
                        .height(3.5.dp)
                        .clip(CircleShape)
                        .background(G.borderStrong.copy(alpha = 0.48f)),
                )
            }
            // Header
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                TagPill("<${design.tag}>", fg = G.codex, bg = G.codexTint)
                Text(
                    design.selector,
                    style = SolTextRole.CodeCaption.style(),
                    color = G.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                CompactActionButton(
                    if (tab.originalViewEnabled) "看修改" else "看原样",
                    tonal = tab.originalViewEnabled,
                    onClick = { engine.setOriginalViewEnabled(tab.id, !tab.originalViewEnabled) },
                )
                if (design.adjustmentCount > 0) {
                    CompactActionButton(
                        "重置",
                        ghost = true,
                        onClick = {
                            draftStyles = emptyMap()
                            draftText = design.originalText.orEmpty()
                            engine.upsertDesignChange(tab.id, design.copy(styles = emptyMap(), editedText = design.originalText))
                        },
                    )
                }
                SolIconButton(
                    icon = GaliaisIcons.Trash,
                    contentDescription = "移除修改",
                    tone = SolTone.Danger,
                    size = SolSize.Sm,
                    onClick = { engine.deleteDesignChange(tab.id, design.id) },
                )
                SolIconButton(
                    icon = GaliaisIcons.Check,
                    contentDescription = "完成微调",
                    tone = SolTone.Accent,
                    variant = SolButtonVariant.Tonal,
                    size = SolSize.Sm,
                    onClick = onClose,
                )
            }
            // Sol Segmented Category Bar
            Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)) {
                SolSegmentedControl(
                    items = remember(design.adjustmentCount) {
                        listOf(
                            SolSegmentItem(0, "文本"),
                            SolSegmentItem(1, "外观"),
                            SolSegmentItem(2, "布局"),
                            SolSegmentItem(3, "间距"),
                        )
                    },
                    selected = activeTab,
                    onSelect = { activeTab = it },
                )
            }
            Hairline(Modifier.padding(top = 2.dp))

            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (activeTab) {
                    0 -> {
                        if (design.canEditText) {
                            SolField("元素文本") {
                                SolTextInput(
                                    value = draftText,
                                    onValueChange = { txt ->
                                        draftText = txt
                                        engine.upsertDesignChange(tab.id, design.copy(editedText = txt))
                                    },
                                    placeholder = "修改元素内文案",
                                )
                            }
                        }
                        ColorSwatchRow("文字颜色", currentStyle("color")) { updateStyle("color", it) }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CompactCssField("字号", currentStyle("font-size"), Modifier.weight(1f)) { updateStyle("font-size", it) }
                            CompactCssField("行高", currentStyle("line-height"), Modifier.weight(1f)) { updateStyle("line-height", it) }
                            CompactCssField("字距", currentStyle("letter-spacing"), Modifier.weight(1f)) { updateStyle("letter-spacing", it) }
                        }
                        ChipOptionRow(
                            title = "字重",
                            options = listOf("400" to "常规", "500" to "中等", "600" to "半粗", "700" to "加粗"),
                            selected = currentStyle("font-weight"),
                            onSelect = { updateStyle("font-weight", it) },
                        )
                        ChipOptionRow(
                            title = "对齐",
                            options = listOf("left" to "左", "center" to "中", "right" to "右", "justify" to "两端"),
                            selected = currentStyle("text-align"),
                            onSelect = { updateStyle("text-align", it) },
                        )
                    }
                    1 -> {
                        ColorSwatchRow("背景颜色", currentStyle("background-color")) { updateStyle("background-color", it) }
                        ColorSwatchRow("边框颜色", currentStyle("border-color")) { updateStyle("border-color", it) }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CompactCssField("边框宽", currentStyle("border-width"), Modifier.weight(1f)) { updateStyle("border-width", it) }
                            CompactCssField("圆角", currentStyle("border-radius"), Modifier.weight(1f)) { updateStyle("border-radius", it) }
                            CompactCssField("透明度", currentStyle("opacity"), Modifier.weight(1f)) { updateStyle("opacity", it) }
                        }
                    }
                    2 -> {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CompactCssField("宽度", currentStyle("width"), Modifier.weight(1f)) { updateStyle("width", it) }
                            CompactCssField("高度", currentStyle("height"), Modifier.weight(1f)) { updateStyle("height", it) }
                            CompactCssField("间距 Gap", currentStyle("gap"), Modifier.weight(1f)) { updateStyle("gap", it) }
                        }
                        ChipOptionRow(
                            title = "排列方向",
                            options = listOf("row" to "水平", "row-reverse" to "水平反转", "column" to "垂直", "column-reverse" to "垂直反转"),
                            selected = currentStyle("flex-direction"),
                            onSelect = {
                                val next = design.styles.toMutableMap()
                                val nextDraft = draftStyles.toMutableMap()
                                if (currentStyle("display") !in listOf("flex", "inline-flex")) {
                                    next["display"] = "flex"
                                    nextDraft["display"] = "flex"
                                }
                                next["flex-direction"] = it
                                nextDraft["flex-direction"] = it
                                draftStyles = nextDraft
                                engine.upsertDesignChange(tab.id, design.copy(styles = next))
                            },
                        )
                        ChipOptionRow(
                            title = "主轴分布",
                            options = listOf("flex-start" to "起点", "center" to "居中", "flex-end" to "终点", "space-between" to "两端", "space-around" to "环绕", "space-evenly" to "均分"),
                            selected = currentStyle("justify-content"),
                            onSelect = { updateStyle("justify-content", it) },
                        )
                        ChipOptionRow(
                            title = "交叉对齐",
                            options = listOf("flex-start" to "顶部", "center" to "居中", "flex-end" to "底部", "stretch" to "拉伸", "baseline" to "基线"),
                            selected = currentStyle("align-items"),
                            onSelect = { updateStyle("align-items", it) },
                        )
                    }
                    else -> {
                        SpacingEditorGroup(
                            title = "内边距 Padding",
                            lockH = lockPadH,
                            lockV = lockPadV,
                            onToggleH = { lockPadH = !lockPadH },
                            onToggleV = { lockPadV = !lockPadV },
                            top = currentStyle("padding-top"),
                            right = currentStyle("padding-right"),
                            bottom = currentStyle("padding-bottom"),
                            left = currentStyle("padding-left"),
                            onChange = { side, v -> updatePairedSpacing("padding", side, v, lockPadH, lockPadV) },
                        )
                        SpacingEditorGroup(
                            title = "外边距 Margin",
                            lockH = lockMarH,
                            lockV = lockMarV,
                            onToggleH = { lockMarH = !lockMarH },
                            onToggleV = { lockMarV = !lockMarV },
                            top = currentStyle("margin-top"),
                            right = currentStyle("margin-right"),
                            bottom = currentStyle("margin-bottom"),
                            left = currentStyle("margin-left"),
                            onChange = { side, v -> updatePairedSpacing("margin", side, v, lockMarH, lockMarV) },
                        )
                        SolField("修改备注（可选）") {
                            SolTextInput(
                                value = draftNote,
                                onValueChange = {
                                    draftNote = it
                                    engine.upsertDesignChange(tab.id, design.copy(note = it))
                                },
                                placeholder = "说明本次视觉调整的设计意图…",
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactCssField(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    onChange: (String) -> Unit,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        SolTextInput(
            value = value,
            onValueChange = onChange,
            placeholder = "auto",
            monospace = true,
        )
    }
}

@Composable
private fun ColorSwatchRow(
    title: String,
    value: String,
    onChange: (String) -> Unit,
) {
    val haptics = rememberGaliaisHaptics()
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = SolTheme.typography.labelSmall, color = G.inkMuted)
            SolTextInput(
                value = value,
                onValueChange = onChange,
                placeholder = "#hex / rgb()",
                monospace = true,
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            COLOR_SWATCHES.forEach { hex ->
                val isSelected = value.equals(hex, ignoreCase = true)
                val color = if (hex == "transparent") G.surfaceSubtle else runCatching {
                    Color(android.graphics.Color.parseColor(hex))
                }.getOrDefault(Color.Gray)
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .background(color)
                        .border(
                            if (isSelected) 2.dp else 1.dp,
                            if (isSelected) G.accent else G.borderStrong.copy(alpha = 0.65f),
                            CircleShape,
                        )
                        .clickable {
                            haptics.clockTick()
                            onChange(hex)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (hex == "transparent") {
                        Text("∅", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                    } else if (isSelected) {
                        val isLight = hex in setOf("#ffffff", "#f1f5f9", "#e2e8f0")
                        SolIcon(
                            GaliaisIcons.Check,
                            contentDescription = null,
                            tint = if (isLight) Color(0xFF0F172A) else Color.White,
                            modifier = Modifier.size(13.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChipOptionRow(
    title: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Text(title, style = SolTheme.typography.labelSmall, color = G.inkMuted)
        SolSegmentedControl(
            items = options.map { (v, l) -> SolSegmentItem(v, l) },
            selected = options.firstOrNull { it.first.equals(selected, ignoreCase = true) }?.first ?: "",
            onSelect = onSelect,
            scrollable = options.size > 4,
        )
    }
}

@Composable
private fun SpacingEditorGroup(
    title: String,
    lockH: Boolean,
    lockV: Boolean,
    onToggleH: () -> Unit,
    onToggleV: () -> Unit,
    top: String,
    right: String,
    bottom: String,
    left: String,
    onChange: (String, String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
            Text(title, style = SolTheme.typography.labelSmall, color = G.inkMuted)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TagPill(if (lockH) "左右锁定" else "左右独立", fg = if (lockH) G.accent else G.inkMuted, bg = if (lockH) G.accentContainer else G.surfaceSubtle, onClick = onToggleH)
                TagPill(if (lockV) "上下锁定" else "上下独立", fg = if (lockV) G.accent else G.inkMuted, bg = if (lockV) G.accentContainer else G.surfaceSubtle, onClick = onToggleV)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CompactCssField("上", top, Modifier.weight(1f)) { onChange("top", it) }
            CompactCssField("右", right, Modifier.weight(1f)) { onChange("right", it) }
            CompactCssField("下", bottom, Modifier.weight(1f)) { onChange("bottom", it) }
            CompactCssField("左", left, Modifier.weight(1f)) { onChange("left", it) }
        }
    }
}

/**
 * 待发送批注与样式修改总览底部抽屉（原生 `GaliaisSheetScaffold` + 分组 `CrispCard` + `SolSwitch`）。
 */
@Composable
internal fun BrowserAnnotationsReviewDialog(
    engine: InAppBrowserEngine,
    tab: BrowserTab,
    hasChatHost: Boolean,
    onInsertToChat: (extraInstruction: String, attachScreenshot: Boolean) -> Unit,
    onSendNowToChat: (extraInstruction: String, attachScreenshot: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var extraInstruction by remember { mutableStateOf("") }
    var attachScreenshot by remember { mutableStateOf(true) }
    val activeDesigns = remember(tab.designChanges) { tab.designChanges.filter { it.adjustmentCount > 0 || it.note.isNotBlank() } }
    val totalItems = tab.annotations.size + activeDesigns.size

    GaliaisSheetScaffold(
        title = "待发送批注",
        subtitle = "共 ${tab.pendingAnnotationCount} 项视觉批注与样式微调",
        scrollable = false,
        onDismiss = onDismiss,
        headerAction = {
            CompactActionButton("全部清空", danger = true, onClick = { engine.discardAllAnnotations(tab.id); onDismiss() })
        },
        footer = {
            if (hasChatHost) {
                CompactActionButton("填入输入框", tonal = true, onClick = {
                    onDismiss()
                    onInsertToChat(extraInstruction, attachScreenshot)
                })
                Spacer(Modifier.weight(1f))
                SolButton(
                    text = "发送给 Agent",
                    leadingIcon = GaliaisIcons.Send,
                    size = SolSize.Sm,
                    onClick = {
                        onDismiss()
                        onSendNowToChat(extraInstruction, attachScreenshot)
                    },
                )
            } else {
                Spacer(Modifier.weight(1f))
                SolButton(
                    text = "复制批注",
                    leadingIcon = GaliaisIcons.Copy,
                    size = SolSize.Sm,
                    onClick = {
                        onDismiss()
                        onInsertToChat(extraInstruction, false)
                    },
                )
            }
        },
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 280.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            itemsIndexed(tab.annotations, key = { _, ann -> ann.id }) { idx, ann ->
                CrispCard(
                    groupPosition = browserGroupPos(idx, totalItems),
                    padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    onClick = {
                        onDismiss()
                        engine.startEditingAnnotation(ann)
                    },
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TagPill("#${ann.number}", fg = G.onAccent, bg = G.accent)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(ann.comment, style = SolTheme.typography.bodySmall, color = G.ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(ann.selector.ifBlank { ann.kind.label }, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        SolIconButton(
                            icon = GaliaisIcons.Close,
                            contentDescription = "删除批注",
                            size = SolSize.Sm,
                            onClick = { engine.deleteAnnotation(tab.id, ann.id) },
                        )
                    }
                }
            }
            itemsIndexed(activeDesigns, key = { _, dc -> dc.id }) { idx, dc ->
                val absIdx = tab.annotations.size + idx
                CrispCard(
                    groupPosition = browserGroupPos(absIdx, totalItems),
                    padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    onClick = {
                        onDismiss()
                        engine.startEditingDesignChange(dc)
                    },
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TagPill("样式", fg = G.codex, bg = G.codexTint)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("<${dc.tag}> · ${dc.adjustmentCount} 项修改", style = SolTheme.typography.labelLarge, color = G.ink)
                            Text(
                                dc.effectiveStyleDiffs().entries.joinToString("; ") { "${it.key}: ${it.value.second}" }.ifBlank { dc.note },
                                style = SolTextRole.CodeCaption.style(),
                                color = G.inkMuted,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        SolIconButton(
                            icon = GaliaisIcons.Close,
                            contentDescription = "删除样式修改",
                            size = SolSize.Sm,
                            onClick = { engine.deleteDesignChange(tab.id, dc.id) },
                        )
                    }
                }
            }
        }
        SolTextInput(
            value = extraInstruction,
            onValueChange = { extraInstruction = it },
            placeholder = "补充给 Agent 的整体要求（可选）…",
        )
        if (hasChatHost) {
            SolSurface(
                role = SolSurfaceRole.Subtle,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("附带当前页面截图", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium)
                        Text("帮助 Agent 更直观理解页面上下文", style = SolTheme.typography.labelSmall, color = G.inkMuted)
                    }
                    SolSwitch(checked = attachScreenshot, onCheckedChange = { attachScreenshot = it })
                }
            }
        }
    }
}
