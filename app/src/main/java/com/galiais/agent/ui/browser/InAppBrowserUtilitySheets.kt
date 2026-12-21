package com.galiais.agent.ui.browser

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.galiais.agent.engine.browser.BrowserBookmark
import com.galiais.agent.engine.browser.BrowserTab
import com.galiais.agent.engine.browser.InAppBrowserEngine
import com.galiais.agent.engine.browser.InAppBrowserPromptFormatter
import com.galiais.agent.engine.browser.InAppBrowserState
import com.galiais.agent.ui.CardGroupPos
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.CrispCard
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisAlertDialog
import com.galiais.agent.ui.GaliaisDropdownMenu
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.GaliaisMenuRow
import com.galiais.agent.ui.GaliaisSheetScaffold
import com.galiais.agent.ui.Hairline
import com.galiais.agent.ui.MenuDivider
import com.galiais.agent.ui.SectionHeader
import com.galiais.agent.ui.SolIcon
import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.StatusGlyph
import com.galiais.agent.ui.StatusVisual
import com.galiais.agent.ui.TagPill
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.UiTimeFormat
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolCheckbox
import com.galiais.agent.ui.ds.SolEmptyState
import com.galiais.agent.ui.ds.SolField
import com.galiais.agent.ui.ds.SolIconButton
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.ds.SolSearchField
import com.galiais.agent.ui.ds.SolSettingsToggle
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolSurface
import com.galiais.agent.ui.ds.SolSurfaceRole
import com.galiais.agent.ui.ds.SolTextInput
import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.ds.SolTone
import java.io.File
import java.net.URI
import java.util.Locale

internal fun browserGroupPos(index: Int, total: Int): CardGroupPos = when {
    total <= 1 -> CardGroupPos.SINGLE
    index == 0 -> CardGroupPos.FIRST
    index == total - 1 -> CardGroupPos.LAST
    else -> CardGroupPos.MIDDLE
}

internal fun formatCleanBrowserHost(rawUrl: String): String {
    val clean = rawUrl.trim()
    if (clean.isEmpty() || clean.equals("about:blank", ignoreCase = true)) return ""
    return runCatching {
        val uri = URI(clean)
        val host = uri.host?.removePrefix("www.").orEmpty()
        if (host.isEmpty()) clean
        else if (uri.port > 0 && uri.port != 80 && uri.port != 443) "$host:${uri.port}"
        else host
    }.getOrDefault(clean)
}

@Composable
internal fun BrowserSiteBadge(
    label: String,
    isVmPort: Boolean = false,
    highlighted: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val bg = when {
        isVmPort -> G.successTint
        highlighted -> G.accentContainer
        else -> G.surfaceSubtle
    }
    val fg = when {
        isVmPort -> G.success
        highlighted -> G.accent
        else -> G.inkMuted
    }
    val initial = label.trim().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString()
    Box(
        modifier = modifier
            .size(34.dp)
            .clip(D.controlShape)
            .background(bg)
            .border(D.hairline, fg.copy(alpha = 0.22f), D.controlShape),
        contentAlignment = Alignment.Center,
    ) {
        if (isVmPort || initial == null) {
            SolIcon(
                if (isVmPort) GaliaisIcons.Server else GaliaisIcons.Globe,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(16.dp),
            )
        } else {
            Text(
                initial,
                style = SolTheme.typography.labelLarge,
                color = fg,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

/**
 * 精炼锚定式浏览器更多菜单（原生消费 `GaliaisDropdownMenu` + 同心圆角 `D.popupShape`）：
 * 顶部 4 宫格高频快捷操作 + 行内缩放步进 + 精选页面/媒体库入口 + 独立设置抽屉，
 * 全屏零裁切、零孤立高亮框、零图标重复。
 */
@Composable
internal fun BrowserOptionsPopoverMenu(
    expanded: Boolean,
    state: InAppBrowserState,
    tab: BrowserTab,
    isBookmarked: Boolean,
    hasChatHost: Boolean,
    onToggleBookmark: () -> Unit,
    onDismiss: () -> Unit,
    onZoomStep: (Int) -> Unit,
    onZoomReset: () -> Unit,
    onOpenFind: () -> Unit,
    onToggleDeviceToolbar: () -> Unit,
    onCaptureScreenshot: () -> Unit,
    onMentionTab: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenDownloads: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenExternal: () -> Unit,
    onHardReload: () -> Unit,
) {
    GaliaisDropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        alignEnd = true,
        minWidth = 238.dp,
        maxWidth = 264.dp,
    ) {
        // 顶部 4 格高频快捷磁贴（等宽平分、清晰图标+短文案）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BrowserPopoverQuickTile(
                label = if (isBookmarked) "已收藏" else "收藏",
                icon = if (isBookmarked) GaliaisIcons.CheckCircle else GaliaisIcons.Bookmark,
                highlighted = isBookmarked,
                modifier = Modifier.weight(1f),
                onClick = { onToggleBookmark(); onDismiss() },
            )
            BrowserPopoverQuickTile(
                label = "查找",
                icon = GaliaisIcons.Search,
                modifier = Modifier.weight(1f),
                onClick = { onDismiss(); onOpenFind() },
            )
            BrowserPopoverQuickTile(
                label = "截图",
                icon = GaliaisIcons.Image,
                modifier = Modifier.weight(1f),
                onClick = { onDismiss(); onCaptureScreenshot() },
            )
            BrowserPopoverQuickTile(
                label = "强刷",
                icon = GaliaisIcons.Refresh,
                modifier = Modifier.weight(1f),
                onClick = { onDismiss(); onHardReload() },
            )
        }
        // 紧凑缩放步进行（满宽对齐，左侧标题 + 右侧步进胶囊）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SolIcon(
                GaliaisIcons.FontSize,
                contentDescription = null,
                tint = G.inkMuted,
                modifier = Modifier.size(15.dp),
            )
            Text(
                "页面缩放",
                style = SolTextRole.Body.style(),
                color = G.ink,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                softWrap = false,
            )
            Row(
                modifier = Modifier
                    .clip(D.controlShape)
                    .background(G.surfaceSubtle)
                    .border(D.hairline, G.border, D.controlShape)
                    .padding(horizontal = 2.dp, vertical = 1.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                CompactActionButton("−", ghost = true, onClick = { onZoomStep(-10) })
                CompactActionButton(
                    "${tab.zoomPercent}%",
                    ghost = tab.zoomPercent == 100,
                    tonal = tab.zoomPercent != 100,
                    onClick = onZoomReset,
                )
                CompactActionButton("+", ghost = true, onClick = { onZoomStep(10) })
            }
        }
        MenuDivider()
        if (hasChatHost) {
            GaliaisMenuRow("引用标签页到对话", icon = GaliaisIcons.AtSign, onClick = { onDismiss(); onMentionTab() })
        }
        GaliaisMenuRow(
            title = "响应式设备栏",
            icon = GaliaisIcons.Smartphone,
            trailing = if (tab.viewport.showDeviceToolbar) ({
                TagPill("已开", fg = G.onAccentContainer, bg = G.accentContainer)
            }) else null,
            onClick = { onDismiss(); onToggleDeviceToolbar() },
        )
        GaliaisMenuRow("在系统浏览器中打开", icon = GaliaisIcons.ExternalLink, onClick = { onDismiss(); onOpenExternal() })
        MenuDivider()
        GaliaisMenuRow(
            title = "书签管理",
            icon = GaliaisIcons.Bookmark,
            trailing = if (state.bookmarks.isNotEmpty()) ({
                Text("${state.bookmarks.size}", style = SolTheme.typography.labelSmall, color = G.inkMuted)
            }) else null,
            onClick = { onDismiss(); onOpenBookmarks() },
        )
        GaliaisMenuRow(
            title = "浏览历史",
            icon = GaliaisIcons.History,
            trailing = if (state.history.isNotEmpty()) ({
                Text("${state.history.size}", style = SolTheme.typography.labelSmall, color = G.inkMuted)
            }) else null,
            onClick = { onDismiss(); onOpenHistory() },
        )
        GaliaisMenuRow(
            title = "下载管理",
            icon = GaliaisIcons.Download,
            trailing = if (state.downloads.isNotEmpty()) ({
                Text("${state.downloads.size}", style = SolTheme.typography.labelSmall, color = G.inkMuted)
            }) else null,
            onClick = { onDismiss(); onOpenDownloads() },
        )
        MenuDivider()
        GaliaisMenuRow(
            title = "浏览器设置与数据…",
            icon = GaliaisIcons.Gear,
            onClick = { onDismiss(); onOpenSettings() },
        )
    }
}

@Composable
private fun BrowserPopoverQuickTile(
    label: String,
    icon: ImageVector,
    highlighted: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val bg = if (highlighted) G.accentContainer.copy(alpha = if (G.dark) 0.56f else 0.78f) else G.surfaceSubtle
    val fg = if (highlighted) G.onAccentContainer else G.ink
    val iconTint = if (highlighted) G.accent else G.inkMuted
    val borderColor = if (highlighted) G.accent.copy(alpha = 0.36f) else G.border.copy(alpha = 0.65f)
    Column(
        modifier = modifier
            .clip(D.menuRowShape)
            .background(bg)
            .border(D.hairline, borderColor, D.menuRowShape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = 8.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SolIcon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(16.dp))
        Text(
            label,
            style = SolTheme.typography.labelSmall,
            color = fg,
            fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 原生 PurrCat 风格浏览器偏好设置与数据抽屉（`GaliaisSheetScaffold` + `SolSettingsToggle` + 分组 `CrispCard`）。 */
@Composable
internal fun BrowserSettingsSheet(
    state: InAppBrowserState,
    showTabStrip: Boolean,
    onToggleFollowDarkTheme: (Boolean) -> Unit,
    onToggleTabStrip: (Boolean) -> Unit,
    onToggleBookmarksBar: (Boolean) -> Unit,
    onToggleAlwaysDeviceToolbar: (Boolean) -> Unit,
    onToggleDefaultDesktopUa: (Boolean) -> Unit,
    onPrint: () -> Unit,
    onOpenClearData: () -> Unit,
    onDismiss: () -> Unit,
) {
    val prefs = state.preferences
    GaliaisSheetScaffold(
        title = "浏览器设置",
        subtitle = "外观偏好与页面数据管理",
        onDismiss = onDismiss,
    ) {
        SectionHeader("外观与浏览体验")
        CrispCard(padding = PaddingValues(horizontal = 12.dp, vertical = 6.dp), verticalSpacing = 2.dp) {
            SolSettingsToggle(
                title = "跟随应用深色网页",
                subtitle = "深色主题下启用网页深色模式与自动暗化，减弱白屏对比",
                checked = prefs.followAppDarkTheme,
                onCheckedChange = onToggleFollowDarkTheme,
                icon = GaliaisIcons.Moon,
            )
            Hairline()
            SolSettingsToggle(
                title = "显示顶部标签条",
                subtitle = "在地址栏下方常驻横向多标签切换条",
                checked = showTabStrip,
                onCheckedChange = onToggleTabStrip,
                icon = GaliaisIcons.Layers,
            )
            Hairline()
            SolSettingsToggle(
                title = "显示书签快捷栏",
                subtitle = "在页面顶部展开常用书签胶囊条",
                checked = prefs.showBookmarksBar,
                onCheckedChange = onToggleBookmarksBar,
                icon = GaliaisIcons.LayoutGrid,
            )
            Hairline()
            SolSettingsToggle(
                title = "新标签默认设备栏",
                subtitle = "新建标签页时自动开启响应式视口预设工具栏",
                checked = prefs.showDeviceToolbarInNewTabs,
                onCheckedChange = onToggleAlwaysDeviceToolbar,
                icon = GaliaisIcons.Monitor,
            )
            Hairline()
            SolSettingsToggle(
                title = "默认桌面版站点",
                subtitle = "新建标签页默认以桌面端 User-Agent 请求网页",
                checked = prefs.defaultDesktopUa,
                onCheckedChange = onToggleDefaultDesktopUa,
                icon = GaliaisIcons.Globe,
            )
        }
        SectionHeader("页面与隐私数据")
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            CrispCard(
                groupPosition = CardGroupPos.FIRST,
                padding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                onClick = { onDismiss(); onPrint() },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SolIcon(GaliaisIcons.FileLines, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(17.dp))
                    Text("打印当前页面", style = SolTheme.typography.bodyMedium, color = G.ink, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                    SolIcon(GaliaisIcons.ChevronRight, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(15.dp))
                }
            }
            CrispCard(
                groupPosition = CardGroupPos.LAST,
                padding = PaddingValues(horizontal = 12.dp, vertical = 12.dp),
                onClick = { onDismiss(); onOpenClearData() },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SolIcon(GaliaisIcons.Eraser, contentDescription = null, tint = G.danger, modifier = Modifier.size(17.dp))
                    Text("清理浏览数据…", style = SolTheme.typography.bodyMedium, color = G.danger, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                    SolIcon(GaliaisIcons.ChevronRight, contentDescription = null, tint = G.danger.copy(alpha = 0.65f), modifier = Modifier.size(15.dp))
                }
            }
        }
    }
}

/** 原生可下拉关闭的多标签页底部抽屉（`GaliaisSheetScaffold` + 分组 `CrispCard`）。 */
@Composable
internal fun BrowserTabSwitcherSheet(
    engine: InAppBrowserEngine,
    state: InAppBrowserState,
    listeningPorts: List<Int>,
    onDismiss: () -> Unit,
) {
    GaliaisSheetScaffold(
        title = "标签页",
        subtitle = "共 ${state.tabs.size} 个打开的页面",
        scrollable = false,
        onDismiss = onDismiss,
        headerAction = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (state.closedTabs.isNotEmpty()) {
                    CompactActionButton("恢复", icon = GaliaisIcons.Undo, onClick = {
                        engine.reopenClosedTab()
                        onDismiss()
                    })
                }
                SolButton(
                    text = "新建",
                    leadingIcon = GaliaisIcons.Add,
                    size = SolSize.Sm,
                    onClick = {
                        engine.createTab("about:blank", select = true)
                        onDismiss()
                    },
                )
            }
        },
        footer = if (state.tabs.size > 1 && state.activeTabId != null) ({
            CompactActionButton("关闭其他标签", danger = true, onClick = { engine.closeOtherTabs(state.activeTabId) })
            Spacer(Modifier.weight(1f))
            CompactActionButton("完成", tonal = true, onClick = onDismiss)
        }) else null,
    ) {
        if (listeningPorts.isNotEmpty()) {
            SectionHeader("本地开发端口")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listeningPorts.forEach { port ->
                    CompactActionButton(
                        text = "localhost:$port",
                        icon = GaliaisIcons.Server,
                        tonal = true,
                        onClick = {
                            engine.openWithPort(port)
                            onDismiss()
                        },
                    )
                }
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            itemsIndexed(state.tabs, key = { _, t -> t.id }) { idx, tab ->
                val active = tab.id == state.activeTabId
                val host = formatCleanBrowserHost(tab.displayUrl.ifBlank { tab.url })
                CrispCard(
                    groupPosition = browserGroupPos(idx, state.tabs.size),
                    background = if (active) G.accentContainer.copy(alpha = if (G.dark) 0.42f else 0.55f) else Color.Unspecified,
                    borderColor = if (active) G.accent.copy(alpha = 0.55f) else Color.Unspecified,
                    padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    onClick = {
                        engine.selectTab(tab.id)
                        onDismiss()
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        BrowserSiteBadge(
                            label = host.ifBlank { tab.title },
                            isVmPort = tab.vmPort != null,
                            highlighted = active,
                        )
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    tab.title.ifBlank { "新标签页" },
                                    style = SolTheme.typography.labelLarge,
                                    color = G.ink,
                                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                if (tab.suspended) TagPill("休眠", fg = G.inkMuted, bg = G.surfaceSubtle)
                                if (tab.pendingAnnotationCount > 0) {
                                    TagPill("${tab.pendingAnnotationCount} 批注", fg = G.onAccent, bg = G.accent)
                                }
                            }
                            Text(
                                host.ifBlank { "新标签页" },
                                style = SolTextRole.CodeCaption.style(),
                                color = if (tab.vmPort != null) G.success else G.inkMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        SolIconButton(
                            icon = GaliaisIcons.Copy,
                            contentDescription = "复制标签页",
                            size = SolSize.Sm,
                            onClick = { engine.cloneTab(tab.id) },
                        )
                        SolIconButton(
                            icon = GaliaisIcons.Close,
                            contentDescription = "关闭标签页",
                            size = SolSize.Sm,
                            onClick = { engine.closeTab(tab.id) },
                        )
                    }
                }
            }
        }
    }
}

/** 原生可下拉关闭的书签管理底部抽屉（`GaliaisSheetScaffold` + `SolSearchField` + 分组 `CrispCard`）。 */
@Composable
internal fun BrowserBookmarksSheet(
    engine: InAppBrowserEngine,
    state: InAppBrowserState,
    onOpenUrl: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<BrowserBookmark?>(null) }
    var addTitle by remember { mutableStateOf("") }
    var addUrl by remember { mutableStateOf("") }
    var addFolder by remember { mutableStateOf("默认书签") }
    var adding by remember { mutableStateOf(false) }
    var urlError by remember { mutableStateOf<String?>(null) }

    val filtered = remember(state.bookmarks, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) state.bookmarks
        else state.bookmarks.filter { it.title.lowercase().contains(q) || it.url.lowercase().contains(q) || it.folder.lowercase().contains(q) }
    }

    GaliaisSheetScaffold(
        title = "书签",
        subtitle = if (state.bookmarks.isEmpty()) "收藏常用文档与本地服务" else "共 ${state.bookmarks.size} 条书签",
        scrollable = false,
        onDismiss = onDismiss,
        headerAction = {
            CompactActionButton(
                text = if (adding || editing != null) "收起" else "新增",
                icon = if (adding || editing != null) GaliaisIcons.Close else GaliaisIcons.Add,
                tonal = !(adding || editing != null),
                onClick = {
                    if (adding || editing != null) {
                        adding = false; editing = null; urlError = null; addTitle = ""; addUrl = ""
                    } else {
                        adding = true; editing = null; urlError = null; addTitle = ""; addUrl = ""; addFolder = "默认书签"
                    }
                },
            )
        },
    ) {
        AnimatedVisibility(
            visible = adding || editing != null,
            enter = expandVertically(tween(SolMotionTokens.EXPAND_MS, easing = SolMotionTokens.EaseOut)) + fadeIn(tween(SolMotionTokens.MICRO_MS)),
            exit = shrinkVertically(tween(SolMotionTokens.POPOVER_MS, easing = SolMotionTokens.EaseExit)) + fadeOut(tween(SolMotionTokens.PRESS_MS)),
        ) {
            val curEdit = editing
            SolSurface(
                role = SolSurfaceRole.Subtle,
                contentPadding = PaddingValues(12.dp),
                verticalSpacing = 8.dp,
            ) {
                SolField("标题") {
                    SolTextInput(value = addTitle, onValueChange = { addTitle = it }, placeholder = "例如：本地预览服务")
                }
                SolField("网址", required = true, errorText = urlError) {
                    SolTextInput(
                        value = addUrl,
                        onValueChange = { addUrl = it; urlError = null },
                        placeholder = "https://example.com 或 http://localhost:5173",
                        isError = urlError != null,
                        monospace = true,
                    )
                }
                SolField("文件夹") {
                    SolTextInput(value = addFolder, onValueChange = { addFolder = it }, placeholder = "默认书签")
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    CompactActionButton("取消", onClick = {
                        adding = false; editing = null; urlError = null; addTitle = ""; addUrl = ""
                    })
                    SolButton(
                        text = "保存书签",
                        size = SolSize.Sm,
                        enabled = addUrl.isNotBlank(),
                        onClick = {
                            val norm = InAppBrowserPromptFormatter.normalizeInput(addUrl, allowSearchFallback = false)
                            if (norm.error != null || !InAppBrowserPromptFormatter.isHttpOrHttps(norm.displayUrl)) {
                                urlError = norm.error ?: "请输入有效的 http/https 网址"
                                return@SolButton
                            }
                            val ok = if (curEdit != null) {
                                engine.updateBookmark(curEdit.id, addTitle, norm.displayUrl, addFolder)
                            } else {
                                engine.addBookmark(addTitle, norm.displayUrl, addFolder) != null
                            }
                            if (ok) {
                                adding = false; editing = null; urlError = null; addTitle = ""; addUrl = ""
                            }
                        },
                    )
                }
            }
        }
        SolSearchField(value = query, onValueChange = { query = it }, placeholder = "搜索书签标题、网址或文件夹")
        if (filtered.isEmpty()) {
            SolEmptyState(
                title = if (query.isBlank()) "还没有书签" else "未找到匹配书签",
                description = if (query.isBlank()) "点击右上角「新增」或在浏览网页时通过菜单一键收藏" else "尝试换个关键词搜索",
                icon = GaliaisIcons.Bookmark,
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 380.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                itemsIndexed(filtered, key = { _, bm -> bm.id }) { idx, bm ->
                    val host = formatCleanBrowserHost(bm.url)
                    CrispCard(
                        groupPosition = browserGroupPos(idx, filtered.size),
                        padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        onClick = { onOpenUrl(bm.url); onDismiss() },
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            BrowserSiteBadge(label = host.ifBlank { bm.title }, isVmPort = host.startsWith("localhost:"))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(bm.title, style = SolTheme.typography.labelLarge, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text("${bm.folder} · ${host.ifBlank { bm.url }}", style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            SolIconButton(
                                icon = GaliaisIcons.Edit,
                                contentDescription = "编辑书签",
                                size = SolSize.Sm,
                                onClick = {
                                    editing = bm; adding = false; urlError = null
                                    addTitle = bm.title; addUrl = bm.url; addFolder = bm.folder
                                },
                            )
                            SolIconButton(
                                icon = GaliaisIcons.Trash,
                                contentDescription = "删除书签",
                                tone = SolTone.Danger,
                                size = SolSize.Sm,
                                onClick = { engine.removeBookmark(bm.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 原生可下拉关闭的浏览历史底部抽屉。 */
@Composable
internal fun BrowserHistorySheet(
    engine: InAppBrowserEngine,
    state: InAppBrowserState,
    onOpenUrl: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(state.history, query) {
        val q = query.trim().lowercase()
        if (q.isEmpty()) state.history
        else state.history.filter { it.title.lowercase().contains(q) || it.url.lowercase().contains(q) }
    }
    GaliaisSheetScaffold(
        title = "浏览历史",
        subtitle = if (state.history.isEmpty()) "最近访问的网页将保留在这里" else "共 ${state.history.size} 条记录",
        scrollable = false,
        onDismiss = onDismiss,
        headerAction = if (state.history.isNotEmpty()) ({
            CompactActionButton("清空", danger = true, onClick = { engine.clearHistory() })
        }) else null,
    ) {
        SolSearchField(value = query, onValueChange = { query = it }, placeholder = "搜索历史记录")
        if (filtered.isEmpty()) {
            SolEmptyState(
                title = if (query.isBlank()) "暂无浏览记录" else "未找到匹配记录",
                icon = GaliaisIcons.History,
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                itemsIndexed(filtered, key = { _, h -> h.id }) { idx, h ->
                    val host = formatCleanBrowserHost(h.url)
                    CrispCard(
                        groupPosition = browserGroupPos(idx, filtered.size),
                        padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                        onClick = { onOpenUrl(h.url); onDismiss() },
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            BrowserSiteBadge(label = host.ifBlank { h.title }, isVmPort = host.startsWith("localhost:"))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(h.title, style = SolTheme.typography.labelLarge, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${UiTimeFormat.formatMonthDayTime(h.visitedAt)} · ${host.ifBlank { h.url }}",
                                    style = SolTheme.typography.labelSmall,
                                    color = G.inkMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            SolIconButton(
                                icon = GaliaisIcons.Close,
                                contentDescription = "移除记录",
                                size = SolSize.Sm,
                                onClick = { engine.removeHistoryEntry(h.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 原生可下拉关闭的下载管理底部抽屉。 */
@Composable
internal fun BrowserDownloadsSheet(
    engine: InAppBrowserEngine,
    state: InAppBrowserState,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    GaliaisSheetScaffold(
        title = "下载管理",
        subtitle = if (state.downloads.isEmpty()) "受管沙箱下载（自动防跨源重定向）" else "共 ${state.downloads.size} 项任务",
        scrollable = false,
        onDismiss = onDismiss,
        headerAction = if (state.downloads.isNotEmpty()) ({
            CompactActionButton("清空已完成", onClick = { engine.clearDownloads() })
        }) else null,
    ) {
        if (state.downloads.isEmpty()) {
            SolEmptyState(
                title = "暂无下载文件",
                description = "从内置浏览器下载的文件将安全保存在独立沙箱目录中",
                icon = GaliaisIcons.Download,
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxWidth().heightIn(max = 400.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                itemsIndexed(state.downloads, key = { _, dl -> dl.id }) { idx, dl ->
                    CrispCard(
                        groupPosition = browserGroupPos(idx, state.downloads.size),
                        padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                StatusGlyph(
                                    visual = when (dl.status) {
                                        "downloading" -> StatusVisual.RUNNING
                                        "completed" -> StatusVisual.SUCCESS
                                        else -> StatusVisual.DANGER
                                    },
                                    color = when (dl.status) {
                                        "downloading" -> G.accent
                                        "completed" -> G.success
                                        else -> G.danger
                                    },
                                    size = 18.dp,
                                )
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(dl.filename, style = SolTheme.typography.labelLarge, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    val statusLabel = when (dl.status) {
                                        "downloading" -> if (dl.bytesTotal > 0) "${formatBytesCompact(dl.bytesDownloaded)} / ${formatBytesCompact(dl.bytesTotal)}" else "下载中 · ${formatBytesCompact(dl.bytesDownloaded)}"
                                        "completed" -> "已完成 · ${formatBytesCompact(dl.bytesDownloaded)}"
                                        else -> "失败：${dl.error.ifBlank { "未知错误" }}"
                                    }
                                    Text(statusLabel, style = SolTheme.typography.labelSmall, color = if (dl.status == "failed") G.danger else G.inkMuted)
                                }
                                if (dl.status == "completed" && dl.localPath.isNotBlank()) {
                                    CompactActionButton("打开", tonal = true, onClick = {
                                        runCatching {
                                            val file = File(dl.localPath)
                                            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                            val intent = Intent(Intent.ACTION_VIEW).apply {
                                                setDataAndType(uri, dl.mimeType.ifBlank { "*/*" })
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                            val chooser = Intent.createChooser(intent, "打开文件").apply {
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                            context.startActivity(chooser)
                                        }.onFailure { err ->
                                            engine.notifyStatus("打开下载文件失败：${err.message ?: "未找到可用应用"}")
                                        }
                                    })
                                }
                                if (dl.status != "downloading") {
                                    SolIconButton(
                                        icon = GaliaisIcons.Trash,
                                        contentDescription = "删除记录",
                                        size = SolSize.Sm,
                                        onClick = { engine.removeDownload(dl.id) },
                                    )
                                }
                            }
                            if (dl.status == "downloading" && dl.bytesTotal > 0L) {
                                SolLinearProgress(
                                    progress = (dl.bytesDownloaded.toFloat() / dl.bytesTotal.toFloat()).coerceIn(0f, 1f),
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 原生 `GaliaisAlertDialog` + `SolCheckbox` 清理数据确认弹窗。 */
@Composable
internal fun BrowserClearDataDialog(
    onConfirm: (cache: Boolean, cookies: Boolean, storage: Boolean, history: Boolean, downloads: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    var cache by remember { mutableStateOf(true) }
    var cookies by remember { mutableStateOf(false) }
    var storage by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    var downloads by remember { mutableStateOf(false) }

    GaliaisAlertDialog(
        title = "清理浏览数据",
        onDismissRequest = onDismiss,
        confirmText = "立即清理",
        confirmEnabled = cache || cookies || storage || history || downloads,
        danger = true,
        onConfirm = {
            onConfirm(cache, cookies, storage, history, downloads)
            onDismiss()
        },
    ) {
        SolCheckbox(checked = cache, onCheckedChange = { cache = it }, label = "缓存的图片与文件", description = "释放页面资源缓存，保留登录态")
        SolCheckbox(checked = cookies, onCheckedChange = { cookies = it }, label = "Cookie 与登录会话", description = "退出已登录的网站会话")
        SolCheckbox(checked = storage, onCheckedChange = { storage = it }, label = "站点本地存储", description = "清除 localStorage 与 IndexedDB")
        SolCheckbox(checked = history, onCheckedChange = { history = it }, label = "浏览历史记录")
        SolCheckbox(checked = downloads, onCheckedChange = { downloads = it }, label = "下载记录与已下载文件")
    }
}

private fun formatBytesCompact(bytes: Long): String = when {
    bytes < 1024L -> "${bytes}B"
    bytes < 1024L * 1024L -> "${bytes / 1024L}KB"
    else -> String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0))
}
