package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PointMode
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.BuildConfig
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ThemeConfig
import java.util.Locale

@Composable
internal fun ThemePreviewSheet(config: ThemeConfig, activeTab: String, onDismiss: () -> Unit) {
    if (!BuildConfig.DESIGN_TOOLS || config.illustrationStyle != ThemeConfig.YARN_CAT) {
        ThemePreviewFrame(config, onDismiss) { ThemePreview(activeTab) }
        return
    }
    var catalog by rememberSaveable { mutableStateOf(false) }
    ThemePreviewFrame(
        config,
        onDismiss,
        headerAction = {
            SecondaryPillButton(
                if (catalog) "返回界面" else "图标图鉴",
                onClick = { catalog = !catalog },
            )
        },
    ) {
        KeepAliveTabHost(activeTab = catalog, tabOrder = listOf(false, true)) { showCatalog ->
            if (showCatalog) YarnCatalog() else ThemePreview(activeTab)
        }
    }
}

/** Preview choices stay inside the sheet. Its parent has already applied the user's font scale. */
@Composable
private fun ThemePreviewFrame(
    config: ThemeConfig,
    onDismiss: () -> Unit,
    headerAction: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val dark = G.dark
    val density = LocalDensity.current
    var sampleDark by rememberSaveable { mutableStateOf(dark) }
    GaliaisSheetScaffold(title = "主题预览", onDismiss = onDismiss, headerAction = headerAction) {
        SegmentedPillBar(
            options = listOf(false to "浅色", true to "深色"),
            selected = sampleDark,
            onSelect = { sampleDark = it },
        )
        val sample = remember(config) { config.copy(fontScale = 1f) }
        CompositionLocalProvider(LocalDensity provides density, LocalFlatCardContext provides false) {
            GaliaisTheme(sample, dark = sampleDark, reducedMotion = LocalReducedMotion.current) {
                CompositionLocalProvider(LocalContentColor provides G.ink) {
                    content()
                    if (D.yarnCat) YarnShortcutButton()
                }
            }
        }
    }
}

@Composable
private fun ThemePreview(activeTab: String) {
    var previewTab by remember { mutableIntStateOf(0) }
    var switchChecked by remember { mutableStateOf(true) }
    var approvalDecision by remember { mutableIntStateOf(0) } // 0=待确认, 1=已批准, 2=已拒绝
    val frameShape = D.shape(20.dp)
    val guideColor = G.borderStrong.copy(alpha = 0.72f)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(frameShape)
            .galiaisCanvasBackground()
            .border(1.dp, G.borderStrong, frameShape),
    ) {
        if (D.yarnCat) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                YarnWordmark(Modifier.weight(1f))
                YarnKitten(Modifier.size(100.dp, 55.dp), playful = true)
            }
        }
        KeepAliveTabHost(
            activeTab = activeTab == "typo",
            tabOrder = listOf(false, true),
            modifier = Modifier.fillMaxWidth(),
        ) { typoMode ->
            if (typoMode) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(D.space(8.dp)),
                ) {
                    CrispCard(padding = PaddingValues(D.space(10.dp))) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            EngineLabel(EngineKind.CODEX)
                            Text(
                                "正文与代码",
                                style = SolTheme.typography.titleSmall,
                                color = G.ink,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            TagPill(D.code.label, fg = G.inkMuted, bg = G.surfaceSubtle)
                        }
                        Spacer(Modifier.height(6.dp))
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                            Surface(
                                shape = D.shape(15.dp),
                                color = G.userBubble,
                                border = if (G.userBubbleBorder == Color.Transparent) null else BorderStroke(0.75.dp, G.userBubbleBorder),
                            ) {
                                Text(
                                    "展示一段 Kotlin 代码",
                                    style = SolTheme.typography.bodyMedium,
                                    color = G.onUserBubble,
                                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(7.dp))
                        CompositionLocalProvider(LocalFileLinkHandler provides { _, _ -> }) {
                            Markdown(
                                text = "在 [Theme.kt](file:///preview/Theme.kt) 中，`dark` 决定当前配色。",
                                compact = true,
                                sourceItemId = "theme-preview-typo-inline",
                            )
                        }
                        Spacer(Modifier.height(7.dp))
                        CodeBlock(
                            code = "fun palette(dark: Boolean) =\n    if (dark) \"深色\" else \"浅色\"",
                            language = "kotlin",
                        )
                    }
                }
            } else {
                Column(Modifier.fillMaxWidth()) {
                    val isTree = D.listLayout == "tree_guide"
                    val isGrouped = D.listLayout == "grouped"
                    val cardGap = if (isGrouped) 2.5.dp else D.space(7.dp)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(cardGap),
                    ) {
                        val cardWrapMod = if (isTree) {
                            Modifier
                                .fillMaxWidth()
                                .drawBehind {
                                    val x = 4.dp.toPx()
                                    drawLine(
                                        color = guideColor,
                                        start = Offset(x, 4.dp.toPx()),
                                        end = Offset(x, size.height - 4.dp.toPx()),
                                        strokeWidth = 1.5.dp.toPx(),
                                    )
                                }
                                .padding(start = 12.dp)
                        } else Modifier.fillMaxWidth()

                        Box(cardWrapMod) {
                            CrispCard(
                                padding = PaddingValues(D.space(10.dp)),
                                groupPosition = if (isGrouped) CardGroupPos.FIRST else CardGroupPos.SINGLE,
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    EngineLabel(EngineKind.CODEX)
                                    Text(
                                        "项目测试",
                                        style = SolTheme.typography.titleSmall,
                                        color = G.ink,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val statusFg = when (approvalDecision) {
                                        1 -> G.success
                                        2 -> G.danger
                                        else -> G.accent
                                    }
                                    val statusBg = when (approvalDecision) {
                                        1 -> G.successTint
                                        2 -> G.dangerTint
                                        else -> G.accentContainer
                                    }
                                    val statusText = when (approvalDecision) {
                                        1 -> "已批准"
                                        2 -> "已拒绝"
                                        else -> "待确认"
                                    }
                                    TagPill(
                                        text = statusText,
                                        fg = statusFg,
                                        bg = statusBg,
                                        onClick = if (approvalDecision != 0) ({ approvalDecision = 0 }) else null,
                                    )
                                }
                                Spacer(Modifier.height(6.dp))
                                if (activeTab == "color") {
                                    CompositionLocalProvider(LocalFileLinkHandler provides { _, _ -> }) {
                                        Markdown(
                                            text = "运行 `testDebugUnitTest` 检查 [主题设置](file:///preview/ThemeSettingsScreen.kt)。",
                                            compact = true,
                                            sourceItemId = "theme-preview-color-inline",
                                        )
                                    }
                                    Spacer(Modifier.height(6.dp))
                                }
                                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                                    Surface(
                                        shape = D.shape(15.dp),
                                        color = G.userBubble,
                                        border = if (G.userBubbleBorder == Color.Transparent) null else BorderStroke(0.75.dp, G.userBubbleBorder),
                                    ) {
                                        Text(
                                            "运行单元测试",
                                            style = SolTheme.typography.bodySmall,
                                            color = G.onUserBubble,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        )
                                    }
                                }
                            }
                        }

                        if (isGrouped) {
                            CrispCard(
                                padding = PaddingValues(horizontal = D.space(10.dp), vertical = D.space(7.dp)),
                                groupPosition = CardGroupPos.LAST,
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    EngineLabel(EngineKind.CLAUDE)
                                    Text(
                                        "检查测试结果",
                                        style = SolTheme.typography.bodySmall,
                                        color = G.inkMuted,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text("刚刚", style = SolTheme.typography.labelSmall, color = G.inkSubtle)
                                }
                            }
                        }

                        ApprovalCardContainer(
                            badgeText = "审批示例",
                            compactMode = true,
                            headerTrailing = { EngineLabel(EngineKind.CLAUDE) },
                        ) {
                            Text(
                                "./gradlew :app:testDebugUnitTest",
                                style = SolTextRole.Code.style(),
                                color = G.ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                FlowRow(
                                    modifier = Modifier.weight(1f),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    PrimaryPillButton(
                                        text = if (approvalDecision == 1) "已批准" else "批准",
                                        onClick = { approvalDecision = if (approvalDecision == 1) 0 else 1 },
                                    )
                                    SecondaryPillButton(
                                        text = if (approvalDecision == 2) "已拒绝" else "拒绝",
                                        onClick = { approvalDecision = if (approvalDecision == 2) 0 else 2 },
                                        danger = true,
                                    )
                                }
                                GaliaisSwitch(checked = switchChecked, onCheckedChange = { switchChecked = it })
                            }
                        }
                    }
                    GaliaisBottomBar(
                        selectedIndex = previewTab,
                        onSelect = { previewTab = it },
                        previewOnly = true,
                    )
                }
            }
        }
    }
}

/** 圆形色板；[color] 为 null 时显示「自定义」加号。 */
@Composable
fun ColorSwatch(color: Color?, selected: Boolean, label: String, onClick: () -> Unit, size: Dp = 40.dp) {
    val ringColor by animateColorAsState(
        targetValue = if (selected) G.accent else G.border,
        animationSpec = tween(if (LocalReducedMotion.current) 0 else 150),
        label = "swatchRing",
    )
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.widthIn(min = 52.dp)
            .clip(D.shape(10.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 2.dp),
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .border(if (selected) 2.dp else 1.dp, ringColor, CircleShape)
                .padding(if (selected) 3.dp else 0.dp)
                .clip(CircleShape)
                .background(color ?: G.surfaceSubtle),
            contentAlignment = Alignment.Center,
        ) {
            when {
                color == null -> SolIcon(GaliaisIcons.Add, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(17.dp))
                selected -> SolIcon(
                    GaliaisIcons.Check,
                    contentDescription = null,
                    tint = readableOn(color),
                    modifier = Modifier.size(14.dp),
                )
            }
        }
        Text(
            label,
            style = SolTheme.typography.labelSmall,
            color = if (selected) G.ink else G.inkMuted,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
internal fun CompactColorChoice(color: Color, label: String, selected: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val haptics = rememberGaliaisHaptics()
    Box(
        Modifier.size(38.dp).clip(CircleShape)
            .semantics { contentDescription = label }
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton) {
                haptics.segmentTick()
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(28.dp)
                .border(if (selected) 2.dp else D.hairline, if (selected) G.ink else G.border, CircleShape)
                .padding(if (selected) 3.5.dp else 1.dp).background(color, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) SolIcon(GaliaisIcons.Check, null, Modifier.size(14.dp), tint = readableOn(color))
        }
    }
}

/** 色块选项卡（纸张色调 / 深色基调）。 */
@Composable
fun ToneOptionCard(label: String, canvas: Color, surface: Color, border: Color, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = D.shape(12.dp)
    val frameBorder by animateColorAsState(
        targetValue = if (selected) G.accent else G.border,
        animationSpec = tween(if (LocalReducedMotion.current) 0 else 140),
        label = "toneBorder",
    )
    val inkHint = if (ColorEngine.relativeLuminance(surface) > 0.36) Color(0xFF18181B) else Color(0xFFF3F4F8)
    Column(
        modifier = modifier
            .clip(shape)
            .background(if (selected) G.accentContainer.copy(alpha = if (G.dark) 0.24f else 0.38f) else G.surface)
            .border(if (selected) 1.75.dp else 1.dp, frameBorder, shape)
            .semantics { this.selected = selected }
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val innerShape = D.shape(8.dp)
        Box(
            Modifier
                .fillMaxWidth()
                .height(46.dp)
                .clip(innerShape)
                .background(canvas)
                .border(0.6.dp, border.copy(alpha = 0.75f), innerShape)
                .padding(7.dp),
        ) {
            Column(
                Modifier
                    .fillMaxWidth(0.76f)
                    .clip(RoundedCornerShape(5.dp))
                    .background(surface)
                    .border(0.75.dp, border, RoundedCornerShape(5.dp))
                    .padding(horizontal = 5.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Box(Modifier.fillMaxWidth(0.62f).height(3.dp).clip(CircleShape).background(inkHint.copy(alpha = 0.52f)))
                Box(Modifier.fillMaxWidth(0.9f).height(2.5.dp).clip(CircleShape).background(inkHint.copy(alpha = 0.24f)))
            }
            if (selected) {
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .size(14.dp)
                        .background(G.accent, CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    SolIcon(GaliaisIcons.Check, contentDescription = null, tint = G.onAccent, modifier = Modifier.size(9.dp))
                }
            }
        }
        Text(
            label,
            style = SolTheme.typography.labelMedium,
            color = if (selected) G.ink else G.inkMuted,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 代码配色卡：以该配色真实渲染一小段示意代码。 */
@Composable
fun CodeThemeCard(palette: CodePalette, label: String, selected: Boolean, onClick: () -> Unit) {
    val shape = D.shape(12.dp)
    Column(
        modifier = Modifier
            .width(118.dp)
            .clip(shape)
            .background(palette.bg)
            .border(if (selected) 2.dp else 1.dp, if (selected) G.accent else palette.border, shape)
            .semantics { this.selected = selected }
            .clickable(role = Role.RadioButton, onClick = onClick),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(Modifier.width(22.dp).height(5.dp).clip(CircleShape).background(palette.keyword))
                Box(Modifier.width(34.dp).height(5.dp).clip(CircleShape).background(palette.function))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(Modifier.width(12.dp).height(5.dp))
                Box(Modifier.width(46.dp).height(5.dp).clip(CircleShape).background(palette.string))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(Modifier.width(18.dp).height(5.dp).clip(CircleShape).background(palette.number))
                Box(Modifier.width(30.dp).height(5.dp).clip(CircleShape).background(palette.comment))
            }
        }
        Row(
            Modifier.fillMaxWidth().background(palette.header).padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, style = SolTextRole.Caption.style(), color = palette.ink, fontWeight = FontWeight.Medium, maxLines = 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (selected) SolIcon(GaliaisIcons.Check, contentDescription = null, tint = palette.ink, modifier = Modifier.size(11.dp))
        }
    }
}

/** 一键主题预设小卡片：微缩还原纹理、卡片几何、底栏轮廓、强调色与明暗角标（自定义槽位支持右上角删除）。 */
@Composable
fun ThemePresetCard(
    title: String,
    subtitle: String,
    bg: Color,
    card: Color,
    accent: Color,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    modeTag: String? = null,
    presetConfig: ThemeConfig? = null,
    onDelete: (() -> Unit)? = null,
) {
    val shape = D.shape(14.dp)
    val cardBorder by animateColorAsState(
        targetValue = if (selected) G.accent else G.border,
        animationSpec = tween(if (LocalReducedMotion.current) 0 else 140),
        label = "presetBorder",
    )
    val bgLight = ColorEngine.relativeLuminance(bg) > 0.36
    val fgOnBg = if (bgLight) Color(0xFF18181B) else Color(0xFFF3F4F8)
    val isHardware = presetConfig?.cardStyle == "hardware_tactile"
    val yarnCat = presetConfig?.illustrationStyle == ThemeConfig.YARN_CAT
    val texture = presetConfig?.canvasTexture ?: "clean"
    val backdropArt = presetConfig?.backdropArt ?: "none"
    val backdropThumb = rememberThemeBackdropImage(
        backdropArt = backdropArt,
        customBackdropPath = presetConfig?.customBackdropPath.orEmpty(),
        thumbnail = true,
    )
    val navStyle = presetConfig?.navBarStyle ?: "floating_glass"
    val miniCardRadius = if (isHardware) 2.5.dp else if ((presetConfig?.corner ?: 1f) >= 1.15f) 6.dp else 4.dp
    Box(modifier = modifier.width(138.dp)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(if (selected) G.accentContainer.copy(alpha = if (G.dark) 0.32f else 0.45f) else G.surface)
                .border(if (selected) 2.dp else 1.dp, cardBorder, shape)
                .semantics { this.selected = selected }
                .clickable(role = Role.RadioButton, onClick = onClick)
                .padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            val previewShape = D.shape(9.dp)
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .clip(previewShape)
                    .background(bg)
                    .drawBehind {
                        if (backdropThumb != null) {
                            val (dstOff, dstSz) = computeCenterCropBounds(backdropThumb.width, backdropThumb.height, size.width, size.height)
                            drawImage(backdropThumb, dstOffset = dstOff, dstSize = dstSz, alpha = 0.86f)
                            drawRect(bg.copy(alpha = 0.22f))
                        }
                        when (texture) {
                            "dot_grid" -> {
                                val step = 7.dp.toPx()
                                val pts = ArrayList<Offset>()
                                var y = step * 0.5f
                                while (y < size.height) {
                                    var x = step * 0.5f
                                    while (x < size.width) {
                                        pts.add(Offset(x, y))
                                        x += step
                                    }
                                    y += step
                                }
                                drawPoints(
                                    points = pts,
                                    pointMode = PointMode.Points,
                                    color = fgOnBg.copy(alpha = 0.16f),
                                    strokeWidth = 1.2.dp.toPx(),
                                    cap = StrokeCap.Round,
                                )
                            }
                            "mesh_glow" -> {
                                drawRect(
                                    brush = Brush.radialGradient(
                                        colors = listOf(accent.copy(alpha = 0.34f), Color.Transparent),
                                        center = Offset(size.width * 0.5f, 0f),
                                        radius = size.width * 0.72f,
                                    ),
                                )
                            }
                            "paper_grain" -> {
                                drawRect(
                                    brush = Brush.linearGradient(
                                        colors = listOf(accent.copy(alpha = 0.10f), Color.Transparent, fgOnBg.copy(alpha = 0.05f)),
                                        start = Offset.Zero,
                                        end = Offset(size.width, size.height),
                                    ),
                                )
                            }
                        }
                    }
                    .border(0.6.dp, fgOnBg.copy(alpha = 0.14f), previewShape)
                    .padding(6.dp),
            ) {
                if (yarnCat) {
                    YarnKitten(Modifier.matchParentSize())
                    if (modeTag != null) {
                        Text(
                            modeTag,
                            style = SolTextRole.Metadata.style(),
                            color = fgOnBg,
                            modifier = Modifier.align(Alignment.BottomStart),
                        )
                    }
                } else {
                    // Miniature card silhouette
                    Column(
                        Modifier
                            .fillMaxWidth(0.72f)
                            .clip(RoundedCornerShape(miniCardRadius))
                            .background(card)
                            .border(
                                width = if (isHardware) 0.9.dp else 0.55.dp,
                                color = if (isHardware) fgOnBg.copy(alpha = 0.42f) else accent.copy(alpha = 0.32f),
                                shape = RoundedCornerShape(miniCardRadius),
                            )
                            .padding(horizontal = 5.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(2.5.dp),
                    ) {
                        Box(Modifier.fillMaxWidth(0.55f).height(2.8.dp).clip(CircleShape).background(accent))
                        Box(Modifier.fillMaxWidth(0.88f).height(2.dp).clip(CircleShape).background(fgOnBg.copy(alpha = 0.28f)))
                    }
                    // Accent pill / dot indicator
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .size(10.dp)
                            .clip(if (isHardware) RoundedCornerShape(2.5.dp) else CircleShape)
                            .background(accent),
                    )
                    // Mode tag
                    if (modeTag != null) {
                        Text(
                            modeTag,
                            style = SolTextRole.Metadata.style(),
                            fontWeight = FontWeight.SemiBold,
                            color = fgOnBg.copy(alpha = 0.78f),
                            modifier = Modifier.align(Alignment.BottomStart),
                        )
                    }
                    // Miniature bottom nav dock silhouette
                    val dockMod = Modifier.align(Alignment.BottomEnd)
                    when (navStyle) {
                        "hardware_slots" -> Row(dockMod, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            Box(Modifier.width(12.dp).height(5.dp).background(accent, RoundedCornerShape(1.5.dp)))
                            Box(Modifier.width(10.dp).height(5.dp).background(card, RoundedCornerShape(1.5.dp)).border(0.5.dp, fgOnBg.copy(alpha = 0.28f), RoundedCornerShape(1.5.dp)))
                            Box(Modifier.width(10.dp).height(5.dp).background(card, RoundedCornerShape(1.5.dp)).border(0.5.dp, fgOnBg.copy(alpha = 0.28f), RoundedCornerShape(1.5.dp)))
                        }
                        "split_fab" -> Row(dockMod, horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.width(26.dp).height(6.dp).clip(CircleShape).background(card).border(0.5.dp, fgOnBg.copy(alpha = 0.2f), CircleShape))
                            Box(Modifier.size(7.dp).clip(CircleShape).background(accent))
                        }
                        else -> Box(
                            dockMod
                                .width(34.dp)
                                .height(6.dp)
                                .clip(if (navStyle == "editorial_bar") RoundedCornerShape(2.dp) else CircleShape)
                                .background(card)
                                .border(0.5.dp, fgOnBg.copy(alpha = 0.2f), if (navStyle == "editorial_bar") RoundedCornerShape(2.dp) else CircleShape)
                                .padding(horizontal = 3.dp, vertical = 1.5.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Box(Modifier.width(11.dp).height(3.dp).clip(CircleShape).background(accent))
                        }
                    }
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(title, style = SolTheme.typography.labelLarge, color = G.ink, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (onDelete != null) {
            Box(
                Modifier.align(Alignment.TopEnd).size(34.dp).clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onDelete),
                contentAlignment = Alignment.Center,
            ) {
                SolIcon(
                    GaliaisIcons.Close, "删除收藏主题 $title",
                    Modifier.size(22.dp).background(G.surface, CircleShape)
                        .border(D.hairline, G.borderStrong, CircleShape).padding(4.5.dp),
                    tint = G.ink,
                )
            }
        } else if (selected) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(5.dp)
                    .size(18.dp)
                    .clip(CircleShape)
                    .background(G.accent),
                contentAlignment = Alignment.Center,
            ) {
                SolIcon(GaliaisIcons.Check, contentDescription = null, tint = G.onAccent, modifier = Modifier.size(11.dp))
            }
        }
    }
}

fun Long.toHex(): String = "#%06X".format(this and 0xFFFFFF)

fun parseHexColor(text: String): Long? {
    val t = text.trim().removePrefix("#")
    if (!Regex("^[0-9a-fA-F]{6}$").matches(t)) return null
    return 0xFF000000 or t.toLong(16)
}

private val quickHexPicks = listOf(
    0xFF6E7BF2L,
    0xFF0F8A68L,
    0xFFC96442L,
    0xFF0EA5E9L,
    0xFF8B5CF6L,
    0xFFFF4F1FL,
)

enum class HexColorPreviewMode { ACCENT, LINK, INLINE_CODE }

@Composable
fun HexColorDialog(
    title: String,
    initial: Long,
    onDismiss: () -> Unit,
    themeConfig: ThemeConfig? = null,
    previewMode: HexColorPreviewMode = HexColorPreviewMode.ACCENT,
    onConfirm: (Long) -> Unit,
) {
    var value by remember { mutableStateOf(initial.toHex()) }
    val parsed = parseHexColor(value)
    val dark = G.dark
    val previewColors = remember(parsed, themeConfig, previewMode, dark) {
        if (parsed == null) null
        else {
            val base = themeConfig ?: ThemeConfig.DEFAULT
            when (previewMode) {
                HexColorPreviewMode.LINK -> galiaisColors(base.copy(linkColor = parsed), dark)
                HexColorPreviewMode.INLINE_CODE -> galiaisColors(base.copy(inlineCodeColor = parsed), dark)
                HexColorPreviewMode.ACCENT -> galiaisColors(base.copy(accent = parsed), dark)
            }
        }
    }
    GaliaisAlertDialog(
        title = title,
        onDismissRequest = onDismiss,
        confirmText = "应用",
        confirmEnabled = parsed != null,
        onConfirm = { parsed?.let(onConfirm) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(D.shape(12.dp))
                        .background(parsed?.let { Color(it.toInt()) } ?: G.surfaceSubtle)
                        .border(1.dp, G.borderStrong, D.shape(12.dp)),
                )
                GaliaisTextField(
                    value = value,
                    onValueChange = { value = it.take(7) },
                    label = { Text("HEX，如 #0F8A68") },
                    singleLine = true,
                    isError = parsed == null,
                    shape = D.fieldShape,
                    colors = galiaisTextFieldColors(),
                    textStyle = SolTheme.typography.bodyMedium.copy(fontFamily = Mono),
                    modifier = Modifier.weight(1f),
                )
            }
            FlowRow(Modifier.fillMaxWidth().selectableGroup()) {
                quickHexPicks.forEach { hex ->
                    CompactColorChoice(Color(hex.toInt()), hex.toHex(), parsed == hex) { value = hex.toHex() }
                }
            }
            if (parsed != null && previewColors != null) {
                val rawColor = Color(parsed.toInt())
                val surfaceRef = if (dark) previewColors.surface else previewColors.canvas
                val boxShape = D.shape(12.dp)
                when (previewMode) {
                    HexColorPreviewMode.LINK -> {
                        val effectiveLink = previewColors.link
                        val ratio = ColorEngine.contrastRatio(effectiveLink, surfaceRef)
                        val grade = if (ratio >= 7.0) "AAA" else "AA"
                        val calibrated = effectiveLink != rawColor
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(boxShape)
                                .background(previewColors.canvas)
                                .border(0.75.dp, previewColors.border, boxShape)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    "ThemeSettingsScreen.kt",
                                    style = SolTheme.typography.bodyMedium,
                                    color = effectiveLink,
                                    fontWeight = FontWeight.Medium,
                                    textDecoration = if ((themeConfig?.linkStyle ?: "underline") == "underline") {
                                        androidx.compose.ui.text.style.TextDecoration.Underline
                                    } else {
                                        androidx.compose.ui.text.style.TextDecoration.None
                                    },
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    String.format(Locale.US, "%.1f:1 · %s", ratio, grade),
                                    style = SolTheme.typography.labelSmall,
                                    fontFamily = Mono,
                                    color = previewColors.inkMuted,
                                )
                            }
                            if (calibrated) {
                                Text(
                                    "已按 OKLCH 自动校准亮度以保证链接清晰可读",
                                    style = SolTheme.typography.labelSmall,
                                    color = previewColors.inkMuted,
                                )
                            }
                        }
                    }
                    HexColorPreviewMode.INLINE_CODE -> {
                        val effectiveFg = previewColors.inlineCodeFg
                        val effectiveBg = previewColors.inlineCodeBg
                        val effectiveBorder = previewColors.inlineCodeBorder
                        val ratio = ColorEngine.contrastRatio(effectiveFg, effectiveBg)
                        val grade = if (ratio >= 7.0) "AAA" else "AA"
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(boxShape)
                                .background(previewColors.canvas)
                                .border(0.75.dp, previewColors.border, boxShape)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(5.dp))
                                        .background(if ((themeConfig?.inlineCodeStyle ?: "tinted_pill") == "plain_text") Color.Transparent else effectiveBg)
                                        .let { m ->
                                            if ((themeConfig?.inlineCodeStyle ?: "tinted_pill") == "plain_text") m
                                            else m.border(0.75.dp, effectiveBorder, RoundedCornerShape(5.dp))
                                        }
                                        .padding(horizontal = 7.dp, vertical = 2.dp),
                                ) {
                                    Text(
                                        "galiais self-build",
                                        style = SolTextRole.CodeBody.style(),
                                        color = effectiveFg,
                                    )
                                }
                                Spacer(Modifier.weight(1f))
                                Text(
                                    String.format(Locale.US, "%.1f:1 · %s", ratio, grade),
                                    style = SolTheme.typography.labelSmall,
                                    fontFamily = Mono,
                                    color = previewColors.inkMuted,
                                )
                            }
                            if (effectiveFg != rawColor) {
                                Text(
                                    "已按 OKLCH 自动校准对比度并生成配套淡底色",
                                    style = SolTheme.typography.labelSmall,
                                    color = previewColors.inkMuted,
                                )
                            }
                        }
                    }
                    else -> {
                        val effectiveAccent = previewColors.accent
                        val onEffective = previewColors.onAccent
                        val surfaceRatio = ColorEngine.contrastRatio(effectiveAccent, surfaceRef)
                        val buttonRatio = ColorEngine.contrastRatio(onEffective, effectiveAccent)
                        val grade = when {
                            surfaceRatio >= 7.0 && buttonRatio >= 7.0 -> "AAA"
                            surfaceRatio >= 4.5 && buttonRatio >= 4.5 -> "AA"
                            else -> "AA+"
                        }
                        val calibrated = effectiveAccent != rawColor
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(boxShape)
                                .background(previewColors.canvas)
                                .border(0.75.dp, previewColors.border, boxShape)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Box(
                                    Modifier
                                        .clip(D.buttonShape)
                                        .background(effectiveAccent)
                                        .padding(horizontal = 10.dp, vertical = 5.dp),
                                ) {
                                    Text("主按钮", style = SolTheme.typography.labelMedium, color = onEffective, fontWeight = FontWeight.SemiBold)
                                }
                                Box(
                                    Modifier
                                        .clip(D.chipShape)
                                        .background(previewColors.accentContainer)
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    Text("容器", style = SolTheme.typography.labelSmall, color = previewColors.onAccentContainer, fontWeight = FontWeight.Medium)
                                }
                                Spacer(Modifier.weight(1f))
                                Text(
                                    String.format(Locale.US, "%.1f:1 · %s", surfaceRatio, grade),
                                    style = SolTheme.typography.labelSmall,
                                    fontFamily = Mono,
                                    color = previewColors.inkMuted,
                                )
                            }
                            if (calibrated) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(Modifier.size(10.dp).clip(CircleShape).background(rawColor).border(0.5.dp, previewColors.borderStrong, CircleShape))
                                    Text("→", style = SolTheme.typography.labelSmall, color = previewColors.inkSubtle)
                                    Box(Modifier.size(10.dp).clip(CircleShape).background(effectiveAccent).border(0.5.dp, previewColors.borderStrong, CircleShape))
                                    Text(
                                        "已按 OKLCH 自动校准亮度以提高对比度",
                                        style = SolTheme.typography.labelSmall,
                                        color = previewColors.inkMuted,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
