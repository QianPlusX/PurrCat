package com.galiais.agent.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.BuildConfig
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.R
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.ThemePresetCatalog
import com.galiais.agent.ui.ds.SolActionStrip
import com.galiais.agent.ui.ds.SolChoiceGrid
import com.galiais.agent.ui.ds.SolLayoutSpec
import com.galiais.agent.ui.ds.SolSingleLineText
import com.galiais.agent.ui.ds.solVerticalScrollFade
import com.galiais.agent.ui.ds.SolProgressArc
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private val navBarOptions = listOf(
    "floating_glass" to "悬浮磨砂胶囊",
    "split_fab" to "分体胶囊+圆钮",
    "hardware_slots" to "机械分槽灯珠",
    "editorial_bar" to "纸感贴底",
    "tonal_bar" to "柔和底栏",
)

private val cardOptions = listOf(
    "glass_hairline" to "纯净细边",
    "hardware_tactile" to "硬朗线框",
    "elevated" to "高对比表面",
    "grouped_expressive" to "拼接分组",
    "outlined" to "极细描边",
    "filled" to "柔和填充",
)

private val textureOptions = listOf(
    "clean" to "纯净画布",
    "yarn" to "猫爪线迹",
    "dot_grid" to "工程点阵",
    "paper_grain" to "柔光微渐变",
    "mesh_glow" to "顶部环境光晕",
)

private val backdropArtOptions = listOf(
    "galiais_aurora" to "织光极夜",
    "kyoto_washi" to "京都和纸",
    "cyber_atelier" to "赛博工坊",
    "alpine_mist" to "雪岭晨雾",
)

private val buttonOptions = listOf(
    "pill" to "全圆胶囊",
    "squircle" to "超椭圆",
    "chamfer_tactile" to "机械切角",
    "tonal_soft" to "轻盈色块",
)

private val approvalOptions = listOf(
    "top_glow" to "顶部细线",
    "badge_ring" to "图标徽章细框",
    "accent_rail" to "左侧强调条",
    "soft_halo" to "柔和着色卡片",
    "hazard_header" to "分舱警戒顶栏",
    "tonal_banner" to "柔和容器",
)

private val listLayoutOptions = listOf(
    "cards" to "独立留白卡",
    "tree_guide" to "IDE 纵线树",
    "grouped" to "首尾圆角拼接",
)

private val typoOptions = listOf(
    "editorial" to "编辑精装",
    "serif_editorial" to "出版衬线",
    "mono_tech" to "极客等宽",
    "rounded" to "现代圆润",
)

private val inlineCodeStyleOptions = listOf(
    "tinted_pill" to "柔和胶囊",
    "soft_shadow" to "微浮雕",
    "outlined" to "轻描边",
    "plain_text" to "纯文字",
)

private val linkStyleOptions = listOf(
    "underline" to "下划线",
    "none" to "无下划线",
    "pill" to "淡底胶囊",
)

private val inlineCodeColorSwatches = listOf(
    0L to "自动",
    0xFFC96442L to "暖陶",
    0xFF4F46E5L to "靛蓝",
    0xFF0F8A68L to "碧青",
    0xFF0284C7L to "天青",
    0xFF7C3AEDL to "紫罗兰",
    0xFFBE185DL to "玫红",
    0xFFB45309L to "琥珀",
    0xFF475569L to "青灰",
)

private val linkColorSwatches = listOf(
    0L to "自动",
    0xFF2563EBL to "钴蓝",
    0xFF0F8A68L to "碧青",
    0xFF4F46E5L to "靛青",
    0xFF0284C7L to "天青",
    0xFFC96442L to "暖陶",
    0xFF7C3AEDL to "紫罗兰",
    0xFFDB2777L to "玫瑰",
    0xFFD97706L to "琥珀",
)

@Composable
fun ThemeSettingsScreen(app: GaliaisApplication, snackbar: SnackbarHostState, onBack: () -> Unit) {
    if (!BuildConfig.DESIGN_TOOLS) {
        ThemeSettingsContent(app, snackbar, onBack)
        return
    }
    var showComponents by rememberSaveable { mutableStateOf(false) }
    val pages = rememberSaveableStateHolder()
    val closeGallery = {
        pages.removeState(true)
        showComponents = false
    }
    LocalPageStack(showComponents, if (showComponents) false else null, closeGallery) { gallery ->
        pages.SaveableStateProvider(gallery) {
            if (gallery) {
                val settings by app.settings.state.collectAsState()
                SolComponentGallery(settings.theme, onBack = closeGallery, handleRootBack = false)
            } else {
                ThemeSettingsContent(
                    app, snackbar, onBack,
                    extraAction = { compact ->
                        CompactActionButton(text = "组件库", ghost = !compact, onClick = { showComponents = true })
                    },
                )
            }
        }
    }
}

@Composable
private fun ThemeSettingsContent(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    extraAction: (@Composable (Boolean) -> Unit)? = null,
) {
    val settings by app.settings.state.collectAsState()
    val t = settings.theme
    val customThemes = settings.customThemes
    val set: ((ThemeConfig) -> ThemeConfig) -> Unit = { app.settings.updateTheme(it) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var importingBackdrop by remember { mutableStateOf(false) }
    var pickingBackdrop by rememberSaveable { mutableStateOf(false) }
    val backdropPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        pickingBackdrop = false
        if (uri == null || importingBackdrop) return@rememberLauncherForActivityResult
        importingBackdrop = true
        scope.launch {
            try {
                val oldName = app.settings.state.value.theme.customBackdropPath
                val savedName = ThemeBackdropStore.importFromUri(context, uri)
                set { cur ->
                    cur.copy(
                        backdropArt = ThemeConfig.BACKDROP_CUSTOM,
                        customBackdropPath = savedName,
                        backdropOpacity = if (cur.backdropArt == "none") cur.backdropOpacity.coerceAtLeast(0.32f) else cur.backdropOpacity,
                    )
                }
                app.conversations.notify("已应用自定义背景")
                val current = app.settings.state.value
                val keep = current.customThemes.map { it.config.customBackdropPath }.toSet() +
                    setOf(oldName, current.theme.customBackdropPath, savedName)
                // An optional cleanup failure must not report a successfully applied image as failed.
                try {
                    ThemeBackdropStore.prune(context, keep)
                } catch (_: SecurityException) {
                    // A later successful import can retry cleanup.
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                app.conversations.notify(when (e) {
                    is BackdropWriteException -> "无法保存背景，请检查存储空间"
                    is SecurityException -> "无权读取图片，请重新选择"
                    is android.graphics.ImageDecoder.DecodeException, is IllegalArgumentException -> "图片损坏或格式不受支持"
                    else -> "无法读取图片，请重新选择"
                })
            } finally {
                importingBackdrop = false
            }
        }
    }
    fun launchBackdropPicker() {
        if (pickingBackdrop || importingBackdrop) return
        pickingBackdrop = true
        try {
            backdropPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        } catch (_: android.content.ActivityNotFoundException) {
            pickingBackdrop = false
            app.conversations.notify("找不到图片选择器")
        } catch (_: SecurityException) {
            pickingBackdrop = false
            app.conversations.notify("无法打开图片选择器")
        }
    }
    fun removeCustomBackdrop() {
        if (pickingBackdrop || importingBackdrop) return
        val oldPath = app.settings.state.value.theme.customBackdropPath
        set { cur ->
            cur.copy(
                backdropArt = if (cur.backdropArt == ThemeConfig.BACKDROP_CUSTOM) "none" else cur.backdropArt,
                customBackdropPath = "",
            )
        }
        if (oldPath.isNotBlank() && app.settings.state.value.customThemes.none { it.config.customBackdropPath == oldPath }) {
            scope.launch { ThemeBackdropStore.deleteCustom(context, oldPath) }
        }
        app.conversations.notify("已移除自定义背景")
    }
    val customBackground: @Composable () -> Unit = {
        CustomBackdropControls(
            theme = t, importing = importingBackdrop, enabled = !pickingBackdrop && !importingBackdrop,
            onChoose = ::launchBackdropPicker, onRemove = ::removeCustomBackdrop,
            onToggle = { use -> set { it.copy(backdropArt = if (use) ThemeConfig.BACKDROP_CUSTOM else "none") } },
            onOpacity = { opacity -> set { it.copy(backdropOpacity = opacity) } },
        )
    }
    var hexTarget by remember { mutableStateOf<String?>(null) }
    var savingCustom by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var category by rememberSaveable { mutableStateOf("全部") }
    var activeTab by rememberSaveable { mutableStateOf("presets") }
    var showPreview by rememberSaveable { mutableStateOf(false) }
    val compact = LocalConfiguration.current.screenWidthDp < 340 ||
        LocalDensity.current.fontScale >= SolLayoutSpec.LargeFontScale
    val systemDark = isSystemInDarkTheme()
    val matchedPreset = remember(t) { ThemePresetCatalog.matchPreset(t) }
    val categories = remember(customThemes.size) {
        if (customThemes.isNotEmpty()) ThemePresetCatalog.CATEGORIES + "我的收藏" else ThemePresetCatalog.CATEGORIES
    }
    val selectedCategory = category.takeIf { it in categories } ?: "全部"
    val filteredPresets = remember(selectedCategory) {
        if (selectedCategory == "我的收藏") emptyList()
        else ThemePresetCatalog.PRESETS.filter { selectedCategory == "全部" || it.category == selectedCategory }
    }

    SubPageScaffold(
        title = "主题与外观",
        onBack = onBack,
        snackbar = snackbar,
        scrollable = false,
        contentPadding = PaddingValues(0.dp),
        actions = {
            if (!compact) extraAction?.invoke(false)
            CompactActionButton(
                text = "预览",
                icon = GaliaisIcons.Eye,
                tonal = true,
                onClick = { showPreview = true },
            )
        },
    ) {
        val nextMode = when (t.mode) {
            "light" -> "dark"
            "dark" -> "system"
            else -> "light"
        }
        val modePillLabel = when (t.mode) {
            "light" -> "浅色"
            "dark" -> "深色"
            else -> if (G.dark) "自动·深" else "自动·浅"
        }
        SegmentedPillBar(
            options = listOf("presets" to "预设", "color" to "色彩", "style" to "外观", "typo" to "排版"),
            selected = activeTab,
            onSelect = { activeTab = it },
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
        )
        KeepAliveTabHost(
            activeTab = activeTab,
            tabOrder = listOf("presets", "color", "style", "typo"),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) { tab ->
            val tabScrollState = rememberScrollState()
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .solVerticalScrollFade(tabScrollState)
                    .verticalScroll(tabScrollState)
                    .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (D.yarnCat) {
                        Image(painterResource(R.drawable.sol_yarn_mark), null, Modifier.size(30.dp, 27.dp))
                    } else if (!compact) {
                        Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                            Box(Modifier.size(9.dp).clip(CircleShape).background(G.canvas).border(0.6.dp, G.borderStrong, CircleShape))
                            Box(Modifier.size(9.dp).clip(CircleShape).background(G.surface).border(0.6.dp, G.borderStrong, CircleShape))
                            Box(Modifier.size(9.dp).clip(CircleShape).background(G.accent))
                        }
                    }
                    SolSingleLineText(
                        text = matchedPreset?.name ?: customThemes.firstOrNull { it.config == t }?.name ?: "自定义主题",
                        style = SolTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = G.ink,
                        modifier = Modifier.weight(1f),
                    )
                    CompactActionButton(text = modePillLabel, onClick = { set { it.copy(mode = nextMode) } })
                    if (!compact) CompactActionButton(text = "收藏方案", tonal = true, onClick = { savingCustom = true })
                }
                if (compact) {
                    SolActionStrip(wrap = true) {
                        extraAction?.invoke(true)
                        CompactActionButton(text = "收藏方案", tonal = true, onClick = { savingCustom = true })
                    }
                }
                val heading = when (tab) {
                    "presets" -> "主题预设 · ${ThemePresetCatalog.PRESETS.size} 套"
                    "color" -> "色彩与基底"
                    "style" -> "外观定制"
                    else -> "文字"
                }
                SectionHeader(heading) {
                    CompactActionButton("混搭", icon = GaliaisIcons.Sparkles, ghost = true, onClick = {
                        set { ThemePresetCatalog.randomHarmoniousMix(it) }
                    })
                    CompactActionButton("重置", ghost = true, onClick = { confirmReset = true })
                }
                when (tab) {
                        "presets" -> {
                            GaliaisScrollableTabBar(
                                options = categories.map { it to it },
                                selected = selectedCategory,
                                onSelect = { category = it },
                            )
                            LazyRow(
                                modifier = Modifier.fillMaxWidth(),
                                state = rememberSaveable(selectedCategory, saver = LazyListState.Saver) { LazyListState() },
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (selectedCategory == "我的收藏" || selectedCategory == "全部") {
                                    items(customThemes, key = { "custom:${it.id}" }, contentType = { "custom-preset" }) { slot ->
                                        val previewColors = rememberPreviewColors(slot.config, systemDark)
                                        val matched = t == slot.config
                                        ThemePresetCard(
                                            title = slot.name,
                                            subtitle = "我的收藏",
                                            bg = previewColors.canvas,
                                            card = previewColors.surface,
                                            accent = previewColors.accent,
                                            selected = matched,
                                            modeTag = when (slot.config.mode) { "dark" -> "深"; "light" -> "浅"; else -> "自动" },
                                            presetConfig = slot.config,
                                            onClick = { if (!matched) set { slot.config } },
                                            onDelete = {
                                                app.settings.deleteCustomTheme(slot.id)
                                                app.conversations.notify("已删除「${slot.name}」")
                                            },
                                        )
                                    }
                                }
                                items(filteredPresets, key = { "preset:${it.id}" }, contentType = { "preset" }) { preset ->
                                    val matched = matchedPreset?.id == preset.id
                                    val previewColors = rememberPreviewColors(if (matched) t else preset.config, systemDark)
                                    ThemePresetCard(
                                        title = preset.name,
                                        subtitle = preset.subtitle,
                                        bg = previewColors.canvas,
                                        card = previewColors.surface,
                                        accent = previewColors.accent,
                                        selected = matched,
                                        modeTag = when (if (matched) t.mode else preset.config.mode) { "dark" -> "深"; "light" -> "浅"; else -> "自动" },
                                        presetConfig = preset.config,
                                        onClick = { if (!matched) set { preset.applyTo(it) } },
                                    )
                                }
                            }
                            CrispCard { customBackground() }
                            SectionLabel("明暗模式")
                            SegmentedPillBar(
                                options = listOf("system" to "跟随系统", "light" to "浅色", "dark" to "深色"),
                                selected = t.mode,
                                onSelect = { mode -> set { it.copy(mode = mode) } },
                            )
                        }
                        "color" -> {
                            GaliaisColorSection(t, set, onCustom = { hexTarget = "accent" })
                            SectionLabel("行内代码与链接配色")
                            InlineTextColorCard(
                                t = t,
                                set = set,
                                onCustomLink = { hexTarget = "link" },
                                onCustomInlineCode = { hexTarget = "inlineCode" },
                                onJumpToTypo = { activeTab = "typo" },
                            )
                        }
                        "style" -> {
                            CrispCard {
                                AxisChipBlock("底部导航", "5 种底栏形态", navBarOptions, D.navBarStyle) { v -> set { it.copy(navBarStyle = v) } }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                AxisChipBlock("卡片材质", "边框与表面层次", cardOptions, D.cardStyle) { v -> set { it.copy(cardStyle = v) } }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                SettingsToggleRow(
                                    title = "线团猫插画",
                                    subtitle = "更换应用内图标、Agent 徽章、插画和通知图标",
                                    checked = D.yarnCat,
                                    onCheckedChange = { enabled ->
                                        set { it.copy(illustrationStyle = if (enabled) ThemeConfig.YARN_CAT else "standard") }
                                    },
                                )
                                Hairline(Modifier.padding(vertical = 13.dp))
                                AxisChipBlock("画布纹理", "选择背景上的纹理", textureOptions, t.canvasTexture) { v -> set { it.copy(canvasTexture = v) } }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                BuiltinBackdropChoices(t.backdropArt, enabled = !importingBackdrop) { art ->
                                    set { it.copy(backdropArt = art) }
                                }
                                if (backdropArtOptions.any { it.first == t.backdropArt }) {
                                    Spacer(Modifier.height(10.dp))
                                    ScaleSlider("背景不透明度", t.backdropOpacity, 0.08f, 0.75f, steps = 12) { v -> set { it.copy(backdropOpacity = v) } }
                                }
                                Spacer(Modifier.height(12.dp))
                                customBackground()
                                Hairline(Modifier.padding(vertical = 13.dp))
                                AxisChipBlock("按钮形态", "轮廓与色块风格", buttonOptions, t.buttonStyle) { v -> set { it.copy(buttonStyle = v) } }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                AxisChipBlock("审批卡片", "确认卡片视觉样式", approvalOptions, t.approvalStyle) { v -> set { it.copy(approvalStyle = v) } }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                AxisChipBlock("会话列表", "卡片、树形或拼接", listLayoutOptions, t.listLayout) { v -> set { it.copy(listLayout = v) } }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                AxisChipBlock("字体风格", "标题、正文与标签字形", typoOptions, t.typographyStyle) { v -> set { it.copy(typographyStyle = v) } }
                            }
                            SectionLabel("圆角与密度")
                            CrispCard {
                                OptionBlock("圆角尺度", "卡片、输入框与标签圆角") {
                                    SegmentedPillBar(
                                        options = listOf(0.4f to "锐利", 0.75f to "精密", 1f to "标准", 1.3f to "圆润"),
                                        selected = listOf(0.4f, 0.75f, 1f, 1.3f).minBy { abs(it - t.corner) },
                                        onSelect = { v -> set { it.copy(corner = v) } },
                                    )
                                }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                OptionBlock("界面密度", "列表与卡片间距") {
                                    SegmentedPillBar(
                                        options = listOf("compact" to "紧凑", "standard" to "标准", "relaxed" to "宽松"),
                                        selected = t.density,
                                        onSelect = { v -> set { it.copy(density = v) } },
                                    )
                                }
                            }
                        }
                        else -> {
                            CrispCard {
                                ScaleSlider("界面字号", t.fontScale, 0.85f, 1.3f, steps = 8) { v -> set { it.copy(fontScale = v) } }
                                Hairline(Modifier.padding(vertical = 12.dp))
                                ScaleSlider("代码字号", t.codeFontScale, 0.8f, 1.4f, steps = 11) { v -> set { it.copy(codeFontScale = v) } }
                            }
                            SectionLabel("行内代码与链接")
                            CrispCard {
                                AxisChipBlock(
                                    title = "行内代码样式",
                                    subtitle = "圆角防粘连底纹，可切胶囊、微浮雕、描边或纯文字",
                                    options = inlineCodeStyleOptions,
                                    selected = t.inlineCodeStyle,
                                ) { v -> set { it.copy(inlineCodeStyle = v) } }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                InlineColorSwatchBlock(
                                    title = "行内代码着色",
                                    subtitle = "自动根据深浅主题校准对比度与配套淡底色",
                                    swatches = inlineCodeColorSwatches,
                                    selected = t.inlineCodeColor,
                                    autoPreviewColor = G.surfaceSubtle,
                                    onSelect = { c -> set { it.copy(inlineCodeColor = c) } },
                                    onCustom = { hexTarget = "inlineCode" },
                                )
                                Hairline(Modifier.padding(vertical = 13.dp))
                                InlineColorSwatchBlock(
                                    title = "链接颜色",
                                    subtitle = "作用于文件引用、网页链接与输入框预览",
                                    swatches = linkColorSwatches,
                                    selected = t.linkColor,
                                    autoPreviewColor = G.accent,
                                    onSelect = { c -> set { it.copy(linkColor = c) } },
                                    onCustom = { hexTarget = "link" },
                                )
                                Hairline(Modifier.padding(vertical = 13.dp))
                                OptionBlock("链接样式", "选择下划线、简洁无下划线或淡底胶囊") {
                                    SegmentedPillBar(
                                        options = linkStyleOptions,
                                        selected = t.linkStyle,
                                        onSelect = { v -> set { it.copy(linkStyle = v) } },
                                    )
                                }
                            }
                            SectionLabel("代码与会话")
                            CrispCard {
                                OptionBlock(
                                    "代码配色",
                                    if (G.dark) "适用于代码块、终端和文件预览，随深色模式切换" else "作用于代码块、终端输出与文件预览",
                                ) {
                                    LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        item(key = "auto", contentType = "code-theme") {
                                            CodeThemeCard(CodePalettes.resolve("auto", G.dark), "自动", t.codeTheme == "auto") { set { it.copy(codeTheme = "auto") } }
                                        }
                                        items(CodePalettes.all, key = { it.id }, contentType = { "code-theme" }) { p ->
                                            CodeThemeCard(p, p.label, t.codeTheme == p.id) { set { it.copy(codeTheme = p.id) } }
                                        }
                                    }
                                }
                                Hairline(Modifier.padding(vertical = 13.dp))
                                SettingsToggleRow(
                                    title = "显示代码行号",
                                    subtitle = "在代码块与文件预览左侧显示行号",
                                    checked = t.codeLineNumbers,
                                    onCheckedChange = { v -> set { it.copy(codeLineNumbers = v) } },
                                )
                                Hairline(Modifier.padding(vertical = 13.dp))
                                OptionBlock("用户消息样式", "自动模式使用中性色，强调色随主题变化") {
                                    SegmentedPillBar(
                                        options = listOf("auto" to "自动", "neutral" to "中性", "accent" to "强调色"),
                                        selected = t.bubbleStyle,
                                        onSelect = { v -> set { it.copy(bubbleStyle = v) } },
                                    )
                                }
                            }
                        }
                    }
            }
        }
    }

    if (showPreview) {
        ThemePreviewSheet(t, activeTab, onDismiss = { showPreview = false })
    }

    if (confirmReset) {
        GaliaisConfirmDialog(
            title = "恢复默认外观？",
            message = "恢复线团猫主题和默认排版，明暗跟随系统。保留已导入的背景图片和收藏。",
            confirmText = "恢复默认",
            danger = true,
            onConfirm = {
                confirmReset = false
                app.settings.resetTheme()
                category = "全部"
                app.conversations.notify("已恢复线团猫主题")
            },
            onDismiss = { confirmReset = false },
        )
    }

    if (savingCustom) {
        TextInputDialog(
            title = "保存为我的主题",
            initial = "我的混搭 #${customThemes.size + 1}",
            onDismiss = { savingCustom = false },
            onConfirm = { name ->
                val saved = app.settings.saveCustomTheme(name, t)
                savingCustom = false
                category = "我的收藏"
                app.conversations.notify("已保存「${saved.name}」到我的收藏")
            },
        )
    }

    hexTarget?.let { target ->
        val previewMode = when (target) {
            "link" -> HexColorPreviewMode.LINK
            "inlineCode" -> HexColorPreviewMode.INLINE_CODE
            else -> HexColorPreviewMode.ACCENT
        }
        val initial = when (target) {
            "link" -> t.linkColor.takeIf { it != 0L } ?: 0xFF2563EBL
            "inlineCode" -> t.inlineCodeColor.takeIf { it != 0L } ?: 0xFFC96442L
            else -> t.accent.takeIf { it != 0L } ?: 0xFF6E7BF2L
        }
        val dialogTitle = when (target) {
            "link" -> "自定义链接颜色"
            "inlineCode" -> "自定义行内代码颜色"
            else -> "自定义强调色"
        }
        HexColorDialog(
            title = dialogTitle,
            initial = initial,
            onDismiss = { hexTarget = null },
            themeConfig = t,
            previewMode = previewMode,
        ) { color ->
            when (target) {
                "link" -> set { it.copy(linkColor = color) }
                "inlineCode" -> set { it.copy(inlineCodeColor = color) }
                else -> set { it.copy(accent = color) }
            }
            hexTarget = null
        }
    }
}

@Composable
private fun CustomBackdropControls(
    theme: ThemeConfig,
    importing: Boolean,
    enabled: Boolean,
    onChoose: () -> Unit,
    onRemove: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onOpacity: (Float) -> Unit,
) {
    val saved = theme.customBackdropPath.isNotBlank()
    val active = theme.backdropArt == ThemeConfig.BACKDROP_CUSTOM
    val preview = rememberBackdropState(ThemeConfig.BACKDROP_CUSTOM, theme.customBackdropPath, thumbnail = true)
    val thumb = preview.image
    val missing = saved && !preview.loading && thumb == null
    val compact = LocalConfiguration.current.screenWidthDp < 360 || LocalDensity.current.fontScale >= SolLayoutSpec.LargeFontScale
    val shape = D.fieldShape
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                Modifier.size(52.dp).clip(shape).background(G.surfaceSubtle)
                    .border(if (active) 1.5.dp else D.hairline, if (active) G.accent else G.border, shape),
                contentAlignment = Alignment.Center,
            ) {
                if (thumb != null) {
                    Image(thumb, "自定义背景预览", Modifier.matchParentSize(), alignment = Alignment.TopCenter, contentScale = ContentScale.Crop)
                } else {
                    SolIcon(GaliaisIcons.Image, null, Modifier.size(22.dp), tint = G.accent)
                }
                if (importing) {
                    Box(Modifier.matchParentSize().background(G.surface.copy(alpha = 0.82f)), contentAlignment = Alignment.Center) {
                        SolProgressArc(color = G.accent, size = 22.dp, decorative = true)
                    }
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("自定义背景图片", style = SolTheme.typography.titleSmall, color = G.ink, fontWeight = FontWeight.SemiBold)
                Text(
                    when {
                        importing -> "正在导入图片"
                        preview.loading -> "正在读取图片"
                        missing -> "图片不可用，请重新选择"
                        active -> "已启用"
                        saved -> "已保存，未启用"
                        else -> "从相册选择图片"
                    },
                    style = SolTheme.typography.bodySmall, color = if (missing && !importing) G.danger else G.inkMuted,
                )
            }
            if (saved) {
                GaliaisSwitch(
                    checked = active, onCheckedChange = onToggle, enabled = enabled && (active || thumb != null),
                    modifier = Modifier.semantics { contentDescription = "启用自定义背景" },
                )
            } else if (!compact) {
                CompactActionButton("选择图片", onClick = onChoose, icon = GaliaisIcons.Add, tonal = true, enabled = enabled)
            }
        }
        if (saved || compact) {
            SolActionStrip(wrap = true, spacing = 4.dp) {
                CompactActionButton(
                    text = if (saved) "更换图片" else "选择图片",
                    icon = if (saved) GaliaisIcons.SwapHoriz else GaliaisIcons.Add,
                    onClick = onChoose, enabled = enabled, tonal = true,
                )
                if (saved) {
                    CompactActionButton(
                        "移除图片", onClick = onRemove, icon = GaliaisIcons.Trash,
                        enabled = enabled, ghost = true, danger = true,
                    )
                }
            }
        }
        if (active && !missing) ScaleSlider("背景不透明度", theme.backdropOpacity, 0.08f, 0.75f, steps = 12, onChange = onOpacity)
    }
}

@Composable
private fun BuiltinBackdropChoices(selected: String, enabled: Boolean, onSelect: (String) -> Unit) {
    val columns = if (LocalConfiguration.current.screenWidthDp < 340 || LocalDensity.current.fontScale >= SolLayoutSpec.LargeFontScale) 2 else 4
    val haptics = rememberGaliaisHaptics()
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("背景图片", style = SolTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
            SelectableChip("无背景图", selected == "none", enabled = enabled, role = Role.RadioButton, onClick = { onSelect("none") })
        }
        backdropArtOptions.chunked(columns).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { (id, label) ->
                    val thumb = rememberThemeBackdropImage(id, thumbnail = true)
                    val active = selected == id
                    val shape = D.shape(10.dp)
                    Column(
                        Modifier.weight(1f).clip(shape)
                            .background(if (active) G.accentContainer else G.surfaceSubtle)
                            .border(if (active) 1.5.dp else D.hairline, if (active) G.accent else G.border, shape)
                            .selectable(selected = active, enabled = enabled, role = Role.RadioButton) {
                                haptics.segmentTick()
                                onSelect(id)
                            }.padding(3.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(Modifier.fillMaxWidth().height(42.dp).clip(D.shape(8.dp))) {
                            if (thumb != null) Image(thumb, null, Modifier.matchParentSize(), alignment = Alignment.TopCenter, contentScale = ContentScale.Crop)
                            if (active) {
                                SolIcon(
                                    GaliaisIcons.Check, null,
                                    Modifier.align(Alignment.TopEnd).padding(3.dp).background(G.accent, CircleShape).padding(2.dp).size(12.dp),
                                    tint = G.onAccent,
                                )
                            }
                        }
                        Text(
                            label, style = SolTheme.typography.labelSmall, fontWeight = FontWeight.Medium,
                            color = if (active) G.onAccentContainer else G.ink, modifier = Modifier.padding(vertical = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AxisChipBlock(
    title: String,
    subtitle: String,
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    OptionBlock(title = title, subtitle = subtitle) {
        SolChoiceGrid(options, isSelected = { it == selected }, onSelect = onSelect)
    }
}

@Composable
private fun GaliaisColorSection(t: ThemeConfig, set: ((ThemeConfig) -> ThemeConfig) -> Unit, onCustom: () -> Unit) {
    CrispCard {
        OptionBlock("强调色", "主按钮、选中态与焦点边框") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ThemePresetCatalog.ACCENT_SWATCHES.forEach { (color, label) ->
                    ColorSwatch(
                        if (color == 0L) (if (G.dark) Color(0xFFF3F4F8) else Color(0xFF151514)) else Color(color.toInt()),
                        selected = t.accent == color,
                        label = label,
                        onClick = { set { it.copy(accent = color) } },
                    )
                }
                val custom = ThemePresetCatalog.ACCENT_SWATCHES.none { it.first == t.accent }
                ColorSwatch(
                    if (custom) Color(t.accent.toInt()) else null,
                    selected = custom,
                    label = if (custom) t.accent.toHex() else "自定义",
                    onClick = onCustom,
                )
            }
        }
        Hairline(Modifier.padding(vertical = 14.dp))
        OptionBlock(
            title = "浅色纸基",
            subtitle = "浅色模式背景与卡片底色",
            trailing = {
                if (!G.dark) {
                    TagPill("当前生效", fg = G.accent, bg = G.accentContainer)
                } else {
                    CompactActionButton(text = "切至浅色", onClick = { set { it.copy(mode = "light") } })
                }
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToneOptionCard("暖宣纸", Color(0xFFF8F6F1), Color.White, Color(0xFFE3DFD6), t.paper == "warm", { set { it.copy(paper = "warm") } }, Modifier.weight(1f))
                    ToneOptionCard("羊皮纸", Color(0xFFFAF9F5), Color.White, Color(0xFFE5DED1), t.paper == "parchment", { set { it.copy(paper = "parchment") } }, Modifier.weight(1f))
                    ToneOptionCard("极简白", Color(0xFFF7F8FA), Color.White, Color(0xFFE5E5E5), t.paper == "neutral", { set { it.copy(paper = "neutral") } }, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToneOptionCard("冷雾蓝", Color(0xFFF2F6FC), Color.White, Color(0xFFD8E2F0), t.paper == "cool", { set { it.copy(paper = "cool") } }, Modifier.weight(1f))
                    ToneOptionCard("硬件灰沙", Color(0xFFEAE8E0), Color(0xFFF7F6F0), Color(0xFFC5C2B6), t.paper == "sand", { set { it.copy(paper = "sand") } }, Modifier.weight(1f))
                    ToneOptionCard("浅薰衣草", Color(0xFFF4EFFA), Color.White, Color(0xFFDAD0EA), t.paper == "lavender", { set { it.copy(paper = "lavender") } }, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToneOptionCard("薄荷霜", Color(0xFFF2F8F5), Color.White, Color(0xFFD0E4DC), t.paper == "mint", { set { it.copy(paper = "mint") } }, Modifier.weight(1f))
                    ToneOptionCard("奶白纸", Color(0xFFF9F8F6), Color.White, Color(0xFFE7E0D9), t.paper == "milk", { set { it.copy(paper = "milk") } }, Modifier.weight(1f))
                    Spacer(Modifier.weight(1f))
                }
            }
        }
        Hairline(Modifier.padding(vertical = 14.dp))
        OptionBlock(
            title = "深色基底",
            subtitle = "深色模式背景底色，纯黑适合 OLED",
            trailing = {
                if (G.dark) {
                    TagPill("当前生效", fg = G.accent, bg = G.accentContainer)
                } else {
                    CompactActionButton(text = "切至深色", onClick = { set { it.copy(mode = "dark") } })
                }
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToneOptionCard("石墨灰", Color(0xFF212121), Color(0xFF303030), Color(0xFF3E3E3E), t.darkTone == "graphite", { set { it.copy(darkTone = "graphite") } }, Modifier.weight(1f))
                    ToneOptionCard("暖炭黑", Color(0xFF1B1A19), Color(0xFF242321), Color(0xFF353431), t.darkTone == "charcoal", { set { it.copy(darkTone = "charcoal") } }, Modifier.weight(1f))
                    ToneOptionCard("曜石黑", Color(0xFF0B0C10), Color(0xFF14161D), Color(0xFF292D3B), t.darkTone == "obsidian", { set { it.copy(darkTone = "obsidian") } }, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToneOptionCard("柔炭灰", Color(0xFF181A20), Color(0xFF22252E), Color(0xFF393E4D), t.darkTone == "dim", { set { it.copy(darkTone = "dim") } }, Modifier.weight(1f))
                    ToneOptionCard("纯黑", Color.Black, Color(0xFF0B0B0E), Color(0xFF24242D), t.darkTone == "amoled", { set { it.copy(darkTone = "amoled") } }, Modifier.weight(1f))
                    ToneOptionCard("深海蓝", Color(0xFF0B1120), Color(0xFF131C31), Color(0xFF273759), t.darkTone == "midnight", { set { it.copy(darkTone = "midnight") } }, Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ToneOptionCard("墨绿松", Color(0xFF0B120F), Color(0xFF121C18), Color(0xFF263A33), t.darkTone == "forest", { set { it.copy(darkTone = "forest") } }, Modifier.weight(1f))
                    ToneOptionCard("暖咖炭", Color(0xFF141210), Color(0xFF1E1B18), Color(0xFF3B342E), t.darkTone == "espresso", { set { it.copy(darkTone = "espresso") } }, Modifier.weight(1f))
                    ToneOptionCard("可可夜", Color(0xFF211E1D), Color(0xFF2D2927), Color(0xFF49403B), t.darkTone == "cocoa", { set { it.copy(darkTone = "cocoa") } }, Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun InlineColorSwatchBlock(
    title: String,
    subtitle: String,
    swatches: List<Pair<Long, String>>,
    selected: Long,
    autoPreviewColor: Color,
    trailing: (@Composable () -> Unit)? = null,
    onSelect: (Long) -> Unit,
    onCustom: () -> Unit,
) {
    OptionBlock(title = title, subtitle = subtitle, trailing = trailing) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            swatches.forEach { (color, label) ->
                ColorSwatch(
                    color = if (color == 0L) autoPreviewColor else Color(color.toInt()),
                    selected = selected == color,
                    label = label,
                    onClick = { onSelect(color) },
                )
            }
            val custom = swatches.none { it.first == selected }
            ColorSwatch(
                color = if (custom) Color(selected.toInt()) else null,
                selected = custom,
                label = if (custom) selected.toHex() else "自定义",
                onClick = onCustom,
            )
        }
    }
}

@Composable
private fun InlineTextColorCard(
    t: ThemeConfig,
    set: ((ThemeConfig) -> ThemeConfig) -> Unit,
    onCustomLink: () -> Unit,
    onCustomInlineCode: () -> Unit,
    onJumpToTypo: () -> Unit,
) {
    CrispCard {
        InlineColorSwatchBlock(
            title = "链接颜色",
            subtitle = "自定义文件链接与网页链接颜色",
            swatches = linkColorSwatches,
            selected = t.linkColor,
            autoPreviewColor = G.accent,
            trailing = {
                CompactActionButton(text = "样式设置", onClick = onJumpToTypo)
            },
            onSelect = { c -> set { it.copy(linkColor = c) } },
            onCustom = onCustomLink,
        )
        Hairline(Modifier.padding(vertical = 14.dp))
        InlineColorSwatchBlock(
            title = "行内代码着色",
            subtitle = "自定义行内代码文字与胶囊底色色调",
            swatches = inlineCodeColorSwatches,
            selected = t.inlineCodeColor,
            autoPreviewColor = G.surfaceSubtle,
            onSelect = { c -> set { it.copy(inlineCodeColor = c) } },
            onCustom = onCustomInlineCode,
        )
    }
}

@Composable
private fun OptionBlock(
    title: String,
    subtitle: String? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = SolTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
            trailing?.invoke()
        }
        subtitle?.let {
            Spacer(Modifier.height(2.dp))
            Text(it, style = SolTheme.typography.bodySmall, color = G.inkMuted)
        }
        Spacer(Modifier.height(10.dp))
        content()
    }
}

@Composable
private fun ScaleSlider(title: String, value: Float, min: Float, max: Float, steps: Int, onChange: (Float) -> Unit) {
    val stepSize = (max - min) / (steps + 1)
    fun snap(v: Float) = ((((v - min) / stepSize).roundToInt() * stepSize + min) * 100f).roundToInt() / 100f
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = SolTheme.typography.titleSmall, color = G.ink, modifier = Modifier.weight(1f))
            TagPill("${(value * 100).roundToInt()}%", fg = G.ink, bg = G.surfaceSubtle)
        }
        GaliaisSlider(
            value = value,
            onValueChange = { v -> snap(v).let { if (it != value) onChange(it) } },
            valueRange = min..max,
            steps = steps,
        )
        Row {
            Text("${(min * 100).roundToInt()}%", style = SolTheme.typography.labelSmall, color = G.inkSubtle, modifier = Modifier.weight(1f))
            Text("${(max * 100).roundToInt()}%", style = SolTheme.typography.labelSmall, color = G.inkSubtle)
        }
    }
}

/** 设置页中「主题与外观」入口卡片使用的当前主题摘要。 */
fun themeSummary(t: ThemeConfig): String {
    val mode = when (t.mode) { "light" -> "浅色"; "dark" -> "深色"; else -> "跟随系统" }
    ThemePresetCatalog.matchPreset(t)?.let { return "${it.name} · $mode" }
    val nav = navBarOptions.firstOrNull { it.first == t.navBarStyle }?.second
    val card = cardOptions.firstOrNull { it.first == t.cardStyle }?.second
    return listOfNotNull("自定义混搭", mode, nav, card).take(3).joinToString(" · ")
}
