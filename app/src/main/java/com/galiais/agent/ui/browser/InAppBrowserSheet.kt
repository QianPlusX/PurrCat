package com.galiais.agent.ui.browser

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ImageAttachment
import com.galiais.agent.engine.browser.BrowserBookmark
import com.galiais.agent.engine.browser.BrowserDesignChange
import com.galiais.agent.engine.browser.BrowserHistoryEntry
import com.galiais.agent.engine.browser.BrowserInteractionMode
import com.galiais.agent.engine.browser.BrowserTab
import com.galiais.agent.engine.browser.BrowserViewportPreset
import com.galiais.agent.engine.browser.InAppBrowserEngine
import com.galiais.agent.engine.browser.InAppBrowserPromptFormatter
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.CrispCard
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisAlertDialog
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.Hairline
import com.galiais.agent.ui.InWindowModalHost
import com.galiais.agent.ui.InWindowPopoverHost
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.SectionHeader
import com.galiais.agent.ui.SolIcon
import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.StatusProgressArc
import com.galiais.agent.ui.Surface
import com.galiais.agent.ui.SyncFullscreenDialogWindow
import com.galiais.agent.ui.TagPill
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.UiTimeFormat
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolCallout
import com.galiais.agent.ui.ds.SolEmptyState
import com.galiais.agent.ui.ds.SolFloatingNotice
import com.galiais.agent.ui.ds.SolIconButton
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.ds.SolSegmentItem
import com.galiais.agent.ui.ds.SolSegmentedControl
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolTextInput
import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.ui.ds.solFieldIdleFill
import com.galiais.agent.ui.galiaisCanvasBackground
import com.galiais.agent.ui.nextModalLayerOrder
import com.galiais.agent.ui.rememberGaliaisHaptics
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.UUID

/**
 * PurrCat 全功能内置浏览器界面（深度融合 Sol Design System 7 维外观与动效规范）：
 * - 继承全局 `galiaisCanvasBackground()`、主题圆角、卡片质感与悬浮/底栏导航形态，彻底消除生硬外框感；
 * - 单顶栏 PurrCat 胶囊地址栏 + 锚定式 `GaliaisDropdownMenu` + 无边画布 + 主题感知底栏 + 原生下拉抽屉。
 */
@Composable
fun InAppBrowserSheet(
    app: GaliaisApplication,
    initialPort: Int? = null,
    initialUrl: String? = null,
    onInsertToComposer: ((text: String, images: List<ImageAttachment>) -> Unit)? = null,
    onSendToChat: ((text: String, images: List<ImageAttachment>) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val engine = app.inAppBrowser
    val state by engine.state.collectAsState()
    val listeningPorts by app.conversations.hub.listeningPorts.collectAsState()
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val haptics = rememberGaliaisHaptics()
    val reducedMotion = LocalReducedMotion.current

    var showOptionsMenu by remember { mutableStateOf(false) }
    var showTabSwitcher by remember { mutableStateOf(false) }
    var showBookmarks by remember { mutableStateOf(false) }
    var showHistory by remember { mutableStateOf(false) }
    var showDownloads by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showClearData by remember { mutableStateOf(false) }
    var showDevTools by remember { mutableStateOf(false) }
    var showAnnotationsReview by remember { mutableStateOf(false) }
    var showTabStrip by remember { mutableStateOf(false) }
    var editingUrl by remember { mutableStateOf(false) }
    val urlFocusRequester = remember { FocusRequester() }

    val isDarkTheme = G.dark
    val canvasArgb = G.canvas.toArgb()
    LaunchedEffect(isDarkTheme, canvasArgb) {
        engine.syncWebViewTheme(isDark = isDarkTheme, canvasArgb = canvasArgb)
    }

    LaunchedEffect(initialPort, initialUrl) {
        launch { runCatching { app.conversations.hub.refreshListeningPorts() } }
        when {
            initialPort != null -> engine.openWithPort(initialPort)
            !initialUrl.isNullOrBlank() -> engine.openWithUrl(initialUrl)
            state.tabs.isEmpty() -> engine.createTab("about:blank", select = true)
        }
    }

    val activeTab = state.activeTab
    var urlDraft by remember(activeTab?.id) {
        val initUrl = activeTab?.displayUrl.orEmpty()
        mutableStateOf(TextFieldValue(initUrl, TextRange(initUrl.length)))
    }
    LaunchedEffect(activeTab?.id) {
        editingUrl = false
    }
    LaunchedEffect(activeTab?.id, activeTab?.displayUrl, editingUrl) {
        if (!editingUrl) {
            val u = activeTab?.displayUrl.orEmpty()
            urlDraft = TextFieldValue(u, TextRange(u.length))
        }
    }
    LaunchedEffect(editingUrl) {
        if (editingUrl) runCatching { urlFocusRequester.requestFocus() }
    }
    var customWidthInput by remember(activeTab?.id, activeTab?.viewport?.preset, activeTab?.viewport?.customWidthPx) {
        mutableStateOf((activeTab?.viewport?.effectiveWidthPx ?: 390).toString())
    }
    var customHeightInput by remember(activeTab?.id, activeTab?.viewport?.preset, activeTab?.viewport?.customHeightPx) {
        mutableStateOf((activeTab?.viewport?.effectiveHeightPx ?: 844).toString())
    }

    LaunchedEffect(state.statusNotice) {
        if (state.statusNotice != null) {
            delay(2800)
            engine.consumeStatusNotice()
        }
    }

    DisposableEffect(Unit) {
        onDispose { engine.consumeStatusNotice() }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, activeTab?.id) {
        val observer = LifecycleEventObserver { _, event ->
            val id = activeTab?.id ?: return@LifecycleEventObserver
            when (event) {
                Lifecycle.Event.ON_PAUSE -> engine.onUiLifecyclePaused(id)
                Lifecycle.Event.ON_RESUME -> engine.onUiLifecycleResumed(id)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            activeTab?.id?.let { engine.detachWebViewFromHost(it) }
        }
    }

    val hasChatHost = onInsertToComposer != null || onSendToChat != null

    fun deliverAnnotations(tab: BrowserTab, extra: String, attachShot: Boolean, sendImmediately: Boolean) {
        scope.launch {
            val prompt = InAppBrowserPromptFormatter.formatAnnotationsPrompt(tab, extra)
            val imgs = if (attachShot) listOfNotNull(engine.captureScreenshot(tab.id)) else emptyList()
            engine.discardAllAnnotations(tab.id)
            engine.setInteractionMode(tab.id, BrowserInteractionMode.BROWSE)
            if (sendImmediately && onSendToChat != null) {
                onSendToChat(prompt, imgs)
                onDismiss()
            } else if (onInsertToComposer != null) {
                onInsertToComposer(prompt, imgs)
                onDismiss()
            } else {
                clipboard.setClipEntry(ClipData.newPlainText("browser-annotations", prompt).toClipEntry())
                engine.notifyStatus("已复制批注内容到剪贴板")
            }
        }
    }

    val dialogOrder = remember { nextModalLayerOrder() }
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        InWindowModalHost(layerOrder = dialogOrder) {
            InWindowPopoverHost(Modifier.fillMaxSize()) {
                SyncFullscreenDialogWindow(G.canvas)
                BackHandler {
                    when {
                        showOptionsMenu -> showOptionsMenu = false
                        editingUrl -> editingUrl = false
                        activeTab?.findState?.open == true -> engine.setFindOpen(activeTab.id, false)
                        state.editingDesignChange != null -> engine.startEditingDesignChange(null)
                        showDevTools -> showDevTools = false
                        activeTab != null && activeTab.interactionMode != BrowserInteractionMode.BROWSE ->
                            engine.setInteractionMode(activeTab.id, BrowserInteractionMode.BROWSE)
                        activeTab?.canGoBack == true -> engine.goBack(activeTab.id)
                        else -> onDismiss()
                    }
                }
                val expandEnter = if (reducedMotion) fadeIn(tween(0))
                else expandVertically(tween(SolMotionTokens.EXPAND_MS, easing = SolMotionTokens.EaseOut)) + fadeIn(tween(SolMotionTokens.MICRO_MS))
                val expandExit = if (reducedMotion) fadeOut(tween(0))
                else shrinkVertically(tween(SolMotionTokens.POPOVER_MS, easing = SolMotionTokens.EaseExit)) + fadeOut(tween(SolMotionTokens.PRESS_MS))

                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxSize()
                        .galiaisCanvasBackground()
                        .statusBarsPadding()
                        .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
                ) {
                    val drawerHeight = minOf(304.dp, (maxHeight * 0.44f).coerceAtLeast(184.dp))
                    val isNewTab = activeTab != null && activeTab.url == "about:blank" && activeTab.displayUrl.isBlank()
                    val isBookmarked = activeTab != null && state.bookmarks.any {
                        val curUrl = activeTab.displayUrl.ifBlank { activeTab.url }
                        curUrl.isNotBlank() && it.url == curUrl
                    }

                    Column(modifier = Modifier.fillMaxSize()) {
                        // 1. Seamless Single-Row Top Header (blends directly over PurrCat canvas)
                        BrowserTopHeader(
                            activeTab = activeTab,
                            isNewTab = isNewTab,
                            editingUrl = editingUrl,
                            urlDraft = urlDraft,
                            urlFocusRequester = urlFocusRequester,
                            onUrlDraftChange = { urlDraft = it },
                            onStartEdit = {
                                val u = activeTab?.displayUrl.orEmpty()
                                urlDraft = TextFieldValue(u, TextRange(0, u.length))
                                editingUrl = true
                            },
                            onCancelEdit = { editingUrl = false },
                            onSubmitUrl = {
                                editingUrl = false
                                activeTab?.let { engine.navigate(it.id, urlDraft.text) }
                            },
                            onReloadOrStop = {
                                activeTab?.let { tab ->
                                    if (tab.loading) engine.stopLoading(tab.id) else engine.reload(tab.id)
                                }
                            },
                            onDismiss = onDismiss,
                            moreButtonContent = {
                                if (activeTab != null) {
                                    Box {
                                        SolIconButton(
                                            icon = GaliaisIcons.MoreHoriz,
                                            contentDescription = "更多选项",
                                            size = SolSize.Md,
                                            onClick = { showOptionsMenu = true },
                                        )
                                        BrowserOptionsPopoverMenu(
                                            expanded = showOptionsMenu,
                                            state = state,
                                            tab = activeTab,
                                            isBookmarked = isBookmarked,
                                            hasChatHost = hasChatHost,
                                            onToggleBookmark = { engine.toggleBookmark(activeTab.id) },
                                            onDismiss = { showOptionsMenu = false },
                                            onZoomStep = { engine.stepZoom(activeTab.id, it) },
                                            onZoomReset = { engine.setZoomPercent(activeTab.id, 100) },
                                            onOpenFind = { engine.setFindOpen(activeTab.id, true) },
                                            onToggleDeviceToolbar = { engine.updateViewport(activeTab.id) { it.copy(showDeviceToolbar = !it.showDeviceToolbar) } },
                                            onCaptureScreenshot = {
                                                scope.launch {
                                                    val shot = engine.captureScreenshot(activeTab.id)
                                                    if (shot != null && onInsertToComposer != null) {
                                                        onInsertToComposer("", listOf(shot))
                                                        engine.notifyStatus("已将网页截图附加到对话输入框")
                                                        onDismiss()
                                                    } else if (shot != null) {
                                                        engine.notifyStatus("已截取网页画面（${shot.bytes / 1024}KB）")
                                                    } else {
                                                        engine.notifyStatus("截取页面画面失败")
                                                    }
                                                }
                                            },
                                            onMentionTab = {
                                                val mention = InAppBrowserPromptFormatter.formatTabMention(activeTab)
                                                if (onInsertToComposer != null) {
                                                    onInsertToComposer(mention, emptyList())
                                                    onDismiss()
                                                } else {
                                                    scope.launch { clipboard.setClipEntry(ClipData.newPlainText("tab-mention", mention).toClipEntry()) }
                                                    engine.notifyStatus("已复制标签页引用")
                                                }
                                            },
                                            onOpenBookmarks = { showBookmarks = true },
                                            onOpenHistory = { showHistory = true },
                                            onOpenDownloads = { showDownloads = true },
                                            onOpenSettings = { showSettings = true },
                                            onOpenExternal = {
                                                val url = activeTab.url.takeIf { it.startsWith("http://") || it.startsWith("https://") }
                                                    ?: activeTab.displayUrl
                                                if (url.startsWith("http://") || url.startsWith("https://")) {
                                                    runCatching {
                                                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                                    }.onFailure { engine.notifyStatus("无法拉起系统浏览器") }
                                                }
                                            },
                                            onHardReload = { engine.reload(activeTab.id, ignoreCache = true) },
                                        )
                                    }
                                }
                            },
                        )

                        // 2. Inline Quick Suggestions Strip when editing URL
                        AnimatedVisibility(visible = editingUrl && activeTab != null, enter = expandEnter, exit = expandExit) {
                            if (activeTab != null) {
                                val currentUrl = activeTab.displayUrl.ifBlank { activeTab.url }.takeIf {
                                    it.startsWith("http://") || it.startsWith("https://")
                                }
                                val q = urlDraft.text.trim().lowercase()
                                val matchedBookmarks = remember(state.bookmarks, q) {
                                    state.bookmarks
                                        .filter { q.isEmpty() || it.title.lowercase().contains(q) || it.url.lowercase().contains(q) }
                                        .take(4)
                                }
                                if (currentUrl != null || listeningPorts.isNotEmpty() || matchedBookmarks.isNotEmpty()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState())
                                            .padding(horizontal = 12.dp, vertical = 4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (currentUrl != null) {
                                            TagPill(
                                                text = "复制当前链接",
                                                fg = G.accent,
                                                bg = G.accentContainer,
                                                onClick = {
                                                    editingUrl = false
                                                    scope.launch {
                                                        clipboard.setClipEntry(ClipData.newPlainText("url", currentUrl).toClipEntry())
                                                        engine.notifyStatus("已复制当前网页链接")
                                                    }
                                                },
                                            )
                                        }
                                        listeningPorts.forEach { port ->
                                            TagPill(
                                                text = "localhost:$port",
                                                fg = G.success,
                                                bg = G.successTint,
                                                onClick = {
                                                    editingUrl = false
                                                    engine.openWithPort(port)
                                                },
                                            )
                                        }
                                        matchedBookmarks.forEach { bm ->
                                            TagPill(
                                                text = bm.title.take(16),
                                                fg = G.ink,
                                                bg = G.surfaceFilled,
                                                onClick = {
                                                    editingUrl = false
                                                    engine.navigate(activeTab.id, bm.url)
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // 3. Optional Compact Tab Strip (hidden by default so chrome never looks boxy)
                        AnimatedVisibility(visible = showTabStrip && state.tabs.isNotEmpty(), enter = expandEnter, exit = expandExit) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    state.tabs.forEach { t ->
                                        val selected = t.id == activeTab?.id
                                        Surface(
                                            shape = D.chipShape,
                                            color = if (selected) G.accentContainer else G.surfaceFilled,
                                            border = BorderStroke(
                                                D.hairline,
                                                if (selected) G.accent.copy(alpha = 0.5f) else G.border,
                                            ),
                                            modifier = Modifier.clickable {
                                                haptics.segmentTick()
                                                engine.selectTab(t.id)
                                            },
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(start = 10.dp, end = 3.dp, top = 2.dp, bottom = 2.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Text(
                                                    t.title.ifBlank { "新标签页" }.take(15),
                                                    style = SolTheme.typography.labelSmall,
                                                    color = if (selected) G.onAccentContainer else G.inkMuted,
                                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                if (t.pendingAnnotationCount > 0) {
                                                    TagPill("${t.pendingAnnotationCount}", fg = G.onAccent, bg = G.accent)
                                                }
                                                Box(
                                                    modifier = Modifier
                                                        .size(22.dp)
                                                        .clip(CircleShape)
                                                        .clickable { engine.closeTab(t.id) },
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    SolIcon(GaliaisIcons.Close, contentDescription = "关闭", tint = G.inkMuted, modifier = Modifier.size(12.dp))
                                                }
                                            }
                                        }
                                    }
                                }
                                SolIconButton(
                                    icon = GaliaisIcons.Add,
                                    contentDescription = "新建标签页",
                                    variant = SolButtonVariant.Tonal,
                                    size = SolSize.Sm,
                                    onClick = { engine.createTab("about:blank", select = true) },
                                )
                            }
                        }

                        // 4. Optional Bookmarks Bar
                        AnimatedVisibility(
                            visible = activeTab != null && state.preferences.showBookmarksBar && state.bookmarks.isNotEmpty(),
                            enter = expandEnter,
                            exit = expandExit,
                        ) {
                            if (activeTab != null) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState())
                                        .padding(horizontal = 12.dp, vertical = 4.dp),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    state.bookmarks.take(16).forEach { bm ->
                                        TagPill(
                                            text = bm.title.take(18),
                                            fg = G.ink,
                                            bg = G.surfaceFilled,
                                            onClick = { engine.navigate(activeTab.id, bm.url) },
                                        )
                                    }
                                }
                            }
                        }

                        // 5. Optional Find-in-Page Bar
                        AnimatedVisibility(visible = activeTab?.findState?.open == true, enter = expandEnter, exit = expandExit) {
                            if (activeTab != null) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SolTextInput(
                                        value = activeTab.findState.query,
                                        onValueChange = { engine.setFindQuery(activeTab.id, it) },
                                        placeholder = "在当前页面查找…",
                                        leadingIcon = GaliaisIcons.Search,
                                        clearable = true,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        "${activeTab.findState.activeOrdinal}/${activeTab.findState.totalMatches}",
                                        style = SolTextRole.CodeCaption.style(),
                                        color = G.inkMuted,
                                    )
                                    SolIconButton(GaliaisIcons.ArrowUp, "上一个", { engine.findNext(activeTab.id, false) }, size = SolSize.Sm)
                                    SolIconButton(GaliaisIcons.ArrowDown, "下一个", { engine.findNext(activeTab.id, true) }, size = SolSize.Sm)
                                    SolIconButton(GaliaisIcons.Close, "关闭查找", { engine.setFindOpen(activeTab.id, false) }, size = SolSize.Sm)
                                }
                            }
                        }

                        // 6. Optional Device Toolbar (Responsive Viewport Presets)
                        AnimatedVisibility(visible = activeTab?.viewport?.showDeviceToolbar == true, enter = expandEnter, exit = expandExit) {
                            if (activeTab != null) {
                                BrowserDeviceToolbar(
                                    tab = activeTab,
                                    customWidth = customWidthInput,
                                    customHeight = customHeightInput,
                                    onCustomWidth = { customWidthInput = it.filter(Char::isDigit).take(4) },
                                    onCustomHeight = { customHeightInput = it.filter(Char::isDigit).take(4) },
                                    onApplyCustom = {
                                        val w = customWidthInput.toIntOrNull()?.coerceIn(240, 3840)
                                        val h = customHeightInput.toIntOrNull()?.coerceIn(240, 3840)
                                        if (w != null && h != null) {
                                            engine.updateViewport(activeTab.id) {
                                                it.copy(preset = BrowserViewportPreset.CUSTOM, customWidthPx = w, customHeightPx = h)
                                            }
                                        }
                                    },
                                    onSelectPreset = { preset ->
                                        engine.updateViewport(activeTab.id) {
                                            it.copy(preset = preset, desktopUa = preset.desktopUaDefault)
                                        }
                                    },
                                    onRotate = {
                                        val w = activeTab.viewport.effectiveWidthPx ?: 390
                                        val h = activeTab.viewport.effectiveHeightPx ?: 844
                                        engine.updateViewport(activeTab.id) {
                                            it.copy(preset = BrowserViewportPreset.CUSTOM, customWidthPx = h, customHeightPx = w)
                                        }
                                    },
                                    onToggleDesktopUa = {
                                        engine.updateViewport(activeTab.id) { it.copy(desktopUa = !it.desktopUa) }
                                    },
                                    onClose = {
                                        engine.updateViewport(activeTab.id) { it.copy(showDeviceToolbar = false, preset = BrowserViewportPreset.ADAPTIVE) }
                                    },
                                )
                            }
                        }

                        // Whisper-thin progress / seam (invisible on New Tab so start page breathes naturally)
                        if (activeTab != null && !isNewTab) {
                            Box(Modifier.fillMaxWidth().height(2.dp), contentAlignment = Alignment.BottomCenter) {
                                Hairline()
                                if (activeTab.loading && activeTab.progress in 1..99) {
                                    SolLinearProgress(progress = activeTab.progress / 100f, modifier = Modifier.fillMaxWidth())
                                }
                            }
                        }

                        // 7. Full-Bleed WebView Stage (or PurrCat Native New Tab Home)
                        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                            if (activeTab == null) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    SolEmptyState(
                                        title = "暂无打开的标签页",
                                        description = "创建一个新标签页开始浏览网页或调试本地服务",
                                        icon = GaliaisIcons.Globe,
                                        action = {
                                            SolButton("新建标签页", leadingIcon = GaliaisIcons.Add, onClick = { engine.createTab("about:blank", true) })
                                        },
                                    )
                                }
                            } else if (isNewTab) {
                                BrowserNewTabHome(
                                    listeningPorts = listeningPorts,
                                    bookmarks = state.bookmarks,
                                    history = state.history,
                                    onFocusOmnibox = {
                                        urlDraft = TextFieldValue("")
                                        editingUrl = true
                                    },
                                    onRefreshPorts = { scope.launch { app.conversations.hub.refreshListeningPorts() } },
                                    onOpenPort = { port -> engine.openWithPort(port) },
                                    onOpenUrl = { u -> engine.navigate(activeTab.id, u) },
                                    onManageBookmarks = { showBookmarks = true },
                                    onViewHistory = { showHistory = true },
                                )
                            } else if (activeTab.rendererCrashed) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    SolEmptyState(
                                        title = "网页渲染进程已退出",
                                        description = "点击下方重新加载即可恢复当前页面",
                                        icon = GaliaisIcons.AlertTriangle,
                                        action = {
                                            SolButton("重新加载页面", leadingIcon = GaliaisIcons.Refresh, onClick = { engine.reload(activeTab.id) })
                                        },
                                    )
                                }
                            } else {
                                BrowserViewportWebView(
                                    engine = engine,
                                    tab = activeTab,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }

                            // Floating Top Stack: Agent Control Banner + Page Error + Native SolFloatingNotice Toast
                            Column(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                val ctrl = state.agentControl
                                AnimatedVisibility(
                                    visible = ctrl.active || ctrl.takeoverRequested || ctrl.userTakeoverLocked,
                                    enter = slideInVertically(tween(SolMotionTokens.POPOVER_MS, easing = SolMotionTokens.EaseOut)) { -it / 2 } + fadeIn(tween(SolMotionTokens.MICRO_MS)),
                                    exit = slideOutVertically(tween(SolMotionTokens.PRESS_MS, easing = SolMotionTokens.EaseExit)) { -it / 2 } + fadeOut(tween(SolMotionTokens.PRESS_MS)),
                                ) {
                                    SolCallout(
                                        title = when {
                                            ctrl.takeoverRequested -> "等待你完成页面操作"
                                            ctrl.userTakeoverLocked -> "已切换为人工控制"
                                            else -> "Agent 正在操作浏览器"
                                        },
                                        body = when {
                                            ctrl.takeoverRequested -> ctrl.takeoverMessage.ifBlank { "请手动完成验证或登录，完成后点击下方按钮继续" }
                                            ctrl.userTakeoverLocked -> "Agent 浏览器写操作已锁定"
                                            else -> ctrl.statusText.ifBlank { null }
                                        },
                                        tone = when {
                                            ctrl.takeoverRequested -> SolTone.Warning
                                            ctrl.userTakeoverLocked -> SolTone.Neutral
                                            else -> SolTone.Accent
                                        },
                                        icon = if (ctrl.takeoverRequested) GaliaisIcons.AlertTriangle else GaliaisIcons.Sparkles,
                                        actions = {
                                            when {
                                                ctrl.takeoverRequested ->
                                                    SolButton("我已完成", size = SolSize.Sm, onClick = { engine.clearTakeoverRequest() })
                                                ctrl.userTakeoverLocked ->
                                                    SolButton("恢复 Agent 控制", size = SolSize.Sm, onClick = { engine.clearTakeoverRequest() })
                                                else ->
                                                    CompactActionButton("接管控制", danger = true, onClick = { engine.takeOverFromAgent() })
                                            }
                                        },
                                    )
                                }

                                activeTab?.pageError?.let { errMsg ->
                                    SolCallout(
                                        title = "页面加载受阻",
                                        body = errMsg,
                                        tone = SolTone.Danger,
                                        actions = {
                                            CompactActionButton("重新加载", tonal = true, onClick = { engine.reload(activeTab.id) })
                                        },
                                    )
                                }

                                AnimatedVisibility(
                                    visible = state.statusNotice != null,
                                    enter = slideInVertically(tween(SolMotionTokens.POPOVER_MS, easing = SolMotionTokens.EaseOut)) { -it / 2 } + fadeIn(tween(SolMotionTokens.MICRO_MS)),
                                    exit = slideOutVertically(tween(SolMotionTokens.PRESS_MS, easing = SolMotionTokens.EaseExit)) { -it / 2 } + fadeOut(tween(SolMotionTokens.PRESS_MS)),
                                ) {
                                    state.statusNotice?.let { notice ->
                                        SolFloatingNotice(
                                            title = notice,
                                            tone = SolTone.Accent,
                                            onDismiss = { engine.consumeStatusNotice() },
                                        )
                                    }
                                }
                            }

                            // Floating Permission Prompt Banner at bottom of WebView stage
                            state.pendingPermissionPrompt?.let { perm ->
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                ) {
                                    SolCallout(
                                        title = "站点权限请求",
                                        body = "${perm.origin.ifBlank { "当前站点" }} 请求访问：${perm.resources.joinToString("、")}",
                                        tone = SolTone.Accent,
                                        icon = GaliaisIcons.ShieldCheck,
                                        actions = {
                                            CompactActionButton("拒绝", danger = true, onClick = { engine.respondPermissionPrompt(perm.id, false) })
                                            SolButton("允许", size = SolSize.Sm, onClick = { engine.respondPermissionPrompt(perm.id, true) })
                                        },
                                    )
                                }
                            }
                        }

                        // 8. Smooth Annotation & Design Mode Bar
                        AnimatedVisibility(
                            visible = activeTab != null && (activeTab.interactionMode != BrowserInteractionMode.BROWSE || activeTab.pendingAnnotationCount > 0),
                            enter = expandEnter,
                            exit = expandExit,
                        ) {
                            if (activeTab != null) {
                                Surface(
                                    shape = D.sheetShape,
                                    color = G.surface,
                                    border = BorderStroke(D.hairline, G.border),
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                                ) {
                                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        SolSegmentedControl(
                                            items = remember {
                                                listOf(
                                                    SolSegmentItem(BrowserInteractionMode.ANNOTATE_ELEMENT, "点选"),
                                                    SolSegmentItem(BrowserInteractionMode.ANNOTATE_REGION, "框选"),
                                                    SolSegmentItem(BrowserInteractionMode.DESIGN, "样式"),
                                                    SolSegmentItem(BrowserInteractionMode.PAUSED, "暂停"),
                                                )
                                            },
                                            selected = activeTab.interactionMode,
                                            onSelect = { engine.setInteractionMode(activeTab.id, it) },
                                        )
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            CompactActionButton("选区", tonal = true, onClick = { engine.captureTextSelectionAnnotation(activeTab.id) })
                                            CompactActionButton(
                                                if (state.preferences.showMarkers) "隐标" else "显标",
                                                ghost = true,
                                                onClick = { engine.updatePreferences { it.copy(showMarkers = !it.showMarkers) } },
                                            )
                                            if (activeTab.designChanges.isNotEmpty()) {
                                                CompactActionButton(
                                                    if (activeTab.originalViewEnabled) "看修改" else "看原样",
                                                    tonal = activeTab.originalViewEnabled,
                                                    onClick = { engine.setOriginalViewEnabled(activeTab.id, !activeTab.originalViewEnabled) },
                                                )
                                            }
                                            Spacer(Modifier.weight(1f))
                                            if (activeTab.pendingAnnotationCount > 0) {
                                                SolButton(
                                                    text = "发送 (${activeTab.pendingAnnotationCount})",
                                                    leadingIcon = GaliaisIcons.Send,
                                                    size = SolSize.Sm,
                                                    onClick = { showAnnotationsReview = true },
                                                )
                                            } else {
                                                CompactActionButton("退出", ghost = true, onClick = {
                                                    engine.setInteractionMode(activeTab.id, BrowserInteractionMode.BROWSE)
                                                })
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        // 9. Bottom Docked Design Editor / DevTools Drawer
                        val editingDesign = state.editingDesignChange
                        if (activeTab != null && editingDesign != null) {
                            BrowserDesignEditorDrawer(
                                engine = engine,
                                tab = activeTab,
                                design = editingDesign,
                                drawerHeight = drawerHeight,
                                onClose = { engine.startEditingDesignChange(null) },
                            )
                        } else if (activeTab != null && showDevTools) {
                            InAppBrowserDevToolsDrawer(
                                engine = engine,
                                tab = activeTab,
                                drawerHeight = drawerHeight,
                                onClose = { showDevTools = false },
                            )
                        }

                        // 10. Theme-Aware PurrCat Bottom Dock (auto-hides while typing URL so IME has full room)
                        AnimatedVisibility(
                            visible = activeTab != null && !editingUrl,
                            enter = expandEnter,
                            exit = expandExit,
                        ) {
                            if (activeTab != null) {
                                val errCount = remember(activeTab.consoleLogs) { activeTab.consoleLogs.count { it.level.equals("error", true) } }
                                BrowserBottomDock(
                                    tab = activeTab,
                                    tabCount = state.tabs.size,
                                    isNewTab = isNewTab,
                                    devToolsOpen = showDevTools,
                                    consoleErrorCount = errCount,
                                    onBack = { engine.goBack(activeTab.id) },
                                    onForward = { engine.goForward(activeTab.id) },
                                    onToggleAnnotate = {
                                        val annotating = activeTab.interactionMode != BrowserInteractionMode.BROWSE
                                        if (!annotating && activeTab.pendingAnnotationCount > 0) {
                                            showAnnotationsReview = true
                                        } else {
                                            val next = if (annotating) BrowserInteractionMode.BROWSE else BrowserInteractionMode.ANNOTATE_ELEMENT
                                            engine.setInteractionMode(activeTab.id, next)
                                        }
                                    },
                                    onOpenTabs = { showTabSwitcher = true },
                                    onQuickNewTab = {
                                        haptics.confirm()
                                        engine.createTab("about:blank", select = true)
                                    },
                                    onToggleDevTools = {
                                        val next = !showDevTools
                                        if (next) engine.startEditingDesignChange(null)
                                        showDevTools = next
                                    },
                                )
                            }
                        }
                    }
                }

                // ---- Native Swipe-Down Bottom Sheets & GaliaisAlertDialog ----
                val editingAnn = state.editingAnnotation
                if (activeTab != null && editingAnn != null) {
                    val ann = editingAnn
                    val isExisting = activeTab.annotations.any { it.id == ann.id }
                    BrowserCommentEditorDialog(
                        annotation = ann,
                        isExisting = isExisting,
                        onSave = { updated -> engine.saveAnnotation(activeTab.id, updated) },
                        onDelete = if (isExisting) ({ engine.deleteAnnotation(activeTab.id, ann.id) }) else null,
                        onSwitchToDesign = {
                            engine.startEditingAnnotation(null)
                            scope.launch {
                                try {
                                    val res = engine.execRuntime(activeTab.id, "inspect_element", JSONObject().put("selector", ann.selector))
                                    val elObj = res.optJSONObject("element")
                                    val csObj = elObj?.optJSONObject("computedStyles")
                                    val computed = buildMap {
                                        if (csObj != null) {
                                            val keys = csObj.keys()
                                            while (keys.hasNext()) {
                                                val k = keys.next()
                                                put(k, csObj.optString(k))
                                            }
                                        }
                                    }
                                    val existing = activeTab.designChanges.firstOrNull { it.selector == ann.selector && ann.selector.isNotEmpty() }
                                    val design = existing?.copy(computedStyles = computed, rect = ann.rect) ?: BrowserDesignChange(
                                        id = "dsn-${UUID.randomUUID().toString().take(8)}",
                                        tabId = activeTab.id,
                                        pageUrl = ann.pageUrl,
                                        tag = ann.tag.ifBlank { "div" },
                                        selector = ann.selector,
                                        elementPath = ann.elementPath,
                                        frameworkHint = ann.frameworkHint,
                                        rect = ann.rect,
                                        computedStyles = computed,
                                        originalText = elObj?.optString("immediateText"),
                                        editedText = elObj?.optString("immediateText"),
                                        canEditText = elObj?.optBoolean("canEditText", false) == true,
                                    )
                                    showDevTools = false
                                    engine.startEditingDesignChange(design)
                                } catch (cancel: kotlinx.coroutines.CancellationException) {
                                    throw cancel
                                } catch (e: Exception) {
                                    engine.notifyStatus("进入样式检查失败：${e.message ?: "未知错误"}")
                                }
                            }
                        },
                        onDismiss = { engine.startEditingAnnotation(null) },
                    )
                }

                if (activeTab != null && showAnnotationsReview) {
                    BrowserAnnotationsReviewDialog(
                        engine = engine,
                        tab = activeTab,
                        hasChatHost = hasChatHost,
                        onInsertToChat = { extra, shot -> deliverAnnotations(activeTab, extra, shot, sendImmediately = false) },
                        onSendNowToChat = { extra, shot -> deliverAnnotations(activeTab, extra, shot, sendImmediately = true) },
                        onDismiss = { showAnnotationsReview = false },
                    )
                }

                state.pendingJsDialog?.let { dlg ->
                    var promptText by remember(dlg.id) { mutableStateOf(dlg.defaultPrompt) }
                    GaliaisAlertDialog(
                        title = when (dlg.kind) {
                            "confirm" -> "网页确认"
                            "prompt" -> "网页输入请求"
                            else -> "网页提示"
                        },
                        onDismissRequest = { engine.respondJsDialog(dlg.id, false) },
                        confirmText = "确定",
                        dismissText = if (dlg.kind == "alert") null else "取消",
                        onConfirm = {
                            engine.respondJsDialog(dlg.id, true, if (dlg.kind == "prompt") promptText else null)
                        },
                    ) {
                        Text(dlg.message, style = SolTheme.typography.bodyMedium, color = G.ink)
                        if (dlg.kind == "prompt") {
                            SolTextInput(value = promptText, onValueChange = { promptText = it }, placeholder = "请输入内容")
                        }
                    }
                }

                if (showTabSwitcher) {
                    BrowserTabSwitcherSheet(engine = engine, state = state, listeningPorts = listeningPorts, onDismiss = { showTabSwitcher = false })
                }
                if (showBookmarks && activeTab != null) {
                    BrowserBookmarksSheet(engine = engine, state = state, onOpenUrl = { engine.navigate(activeTab.id, it) }, onDismiss = { showBookmarks = false })
                }
                if (showHistory && activeTab != null) {
                    BrowserHistorySheet(engine = engine, state = state, onOpenUrl = { engine.navigate(activeTab.id, it) }, onDismiss = { showHistory = false })
                }
                if (showDownloads) {
                    BrowserDownloadsSheet(engine = engine, state = state, onDismiss = { showDownloads = false })
                }
                if (showSettings) {
                    BrowserSettingsSheet(
                        state = state,
                        showTabStrip = showTabStrip,
                        onToggleFollowDarkTheme = { enabled ->
                            engine.updatePreferences { it.copy(followAppDarkTheme = enabled) }
                        },
                        onToggleTabStrip = { enabled -> showTabStrip = enabled },
                        onToggleBookmarksBar = { enabled ->
                            engine.updatePreferences { it.copy(showBookmarksBar = enabled) }
                        },
                        onToggleAlwaysDeviceToolbar = { enabled ->
                            engine.updatePreferences { it.copy(showDeviceToolbarInNewTabs = enabled) }
                        },
                        onToggleDefaultDesktopUa = { enabled ->
                            engine.updatePreferences { it.copy(defaultDesktopUa = enabled) }
                        },
                        onPrint = { activeTab?.let { engine.printCurrentPage(it.id, context) } },
                        onOpenClearData = { showClearData = true },
                        onDismiss = { showSettings = false },
                    )
                }
                if (showClearData) {
                    BrowserClearDataDialog(
                        onConfirm = { c, ck, st, h, d -> engine.clearBrowsingData(c, ck, st, h, d) },
                        onDismiss = { showClearData = false },
                    )
                }
            }
        }
    }
}

@Composable
private fun BrowserTopHeader(
    activeTab: BrowserTab?,
    isNewTab: Boolean,
    editingUrl: Boolean,
    urlDraft: TextFieldValue,
    urlFocusRequester: FocusRequester,
    onUrlDraftChange: (TextFieldValue) -> Unit,
    onStartEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    onSubmitUrl: () -> Unit,
    onReloadOrStop: () -> Unit,
    onDismiss: () -> Unit,
    moreButtonContent: @Composable () -> Unit,
) {
    val g = G
    val d = D
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.MICRO_MS, LocalReducedMotion.current)
    val pillBg by animateColorAsState(
        targetValue = if (editingUrl) g.surface else g.solFieldIdleFill(),
        animationSpec = tween(dur),
        label = "browserOmniboxBg",
    )
    val pillBorder by animateColorAsState(
        targetValue = if (editingUrl) g.accent else g.border.copy(alpha = if (g.dark) 0.78f else 0.72f),
        animationSpec = tween(dur),
        label = "browserOmniboxBorder",
    )
    val pillShape = d.composerShape

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 52.dp)
            .padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SolIconButton(
            icon = GaliaisIcons.Close,
            contentDescription = "关闭浏览器",
            size = SolSize.Md,
            onClick = onDismiss,
        )
        if (activeTab == null) {
            Text(
                "内置浏览器",
                style = SolTheme.typography.titleMedium,
                color = g.ink,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            return
        }

        // PurrCat Composer-style Omnibox Capsule
        Row(
            modifier = Modifier
                .weight(1f)
                .defaultMinSize(minHeight = 38.dp)
                .clip(pillShape)
                .background(pillBg)
                .border(if (editingUrl) d.borderFocused else d.hairline, pillBorder, pillShape)
                .then(if (!editingUrl) Modifier.clickable(onClick = onStartEdit) else Modifier)
                .padding(start = 12.dp, end = if (editingUrl || isNewTab) 8.dp else 4.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (editingUrl) {
                SolIcon(GaliaisIcons.Search, contentDescription = null, tint = g.accent, modifier = Modifier.size(15.dp))
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (urlDraft.text.isEmpty()) {
                        Text(
                            "搜索、网址或 localhost:端口",
                            style = SolTextRole.Code.style(),
                            color = g.inkSubtle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = urlDraft,
                        onValueChange = onUrlDraftChange,
                        singleLine = true,
                        textStyle = SolTextRole.Code.style().copy(color = g.ink),
                        cursorBrush = SolidColor(g.accent),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                        keyboardActions = KeyboardActions(onGo = { onSubmitUrl() }),
                        modifier = Modifier.fillMaxWidth().focusRequester(urlFocusRequester),
                    )
                }
                if (urlDraft.text.isNotEmpty()) {
                    SolIconButton(
                        icon = GaliaisIcons.Close,
                        contentDescription = "清空地址",
                        size = SolSize.Xs,
                        onClick = { onUrlDraftChange(TextFieldValue("")) },
                    )
                }
            } else {
                val isHttps = activeTab.url.startsWith("https://")
                val cleanHost = remember(activeTab.displayUrl, activeTab.url) {
                    formatCleanBrowserHost(activeTab.displayUrl.ifBlank { activeTab.url })
                }
                when {
                    activeTab.loading -> StatusProgressArc(color = g.accent, size = 14.dp)
                    activeTab.vmPort != null -> SolIcon(GaliaisIcons.Server, contentDescription = null, tint = g.success, modifier = Modifier.size(14.dp))
                    isHttps -> SolIcon(GaliaisIcons.ShieldCheck, contentDescription = null, tint = g.accent, modifier = Modifier.size(14.dp))
                    else -> SolIcon(GaliaisIcons.Search, contentDescription = null, tint = g.inkSubtle, modifier = Modifier.size(14.dp))
                }
                if (isNewTab) {
                    Text(
                        "搜索、网址或 localhost:端口…",
                        style = SolTheme.typography.bodySmall,
                        color = g.inkSubtle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                } else {
                    val hostLabel = cleanHost.ifBlank { activeTab.title }
                    val titleHint = activeTab.title.trim()
                    val showTitleHint = titleHint.isNotEmpty() &&
                        !titleHint.equals(cleanHost, ignoreCase = true) &&
                        !titleHint.startsWith("http")
                    val addressSummary = androidx.compose.ui.text.buildAnnotatedString {
                        pushStyle(
                            androidx.compose.ui.text.SpanStyle(
                                color = g.ink,
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                        append(hostLabel)
                        pop()
                        if (showTitleHint) {
                            pushStyle(
                                androidx.compose.ui.text.SpanStyle(
                                    color = g.inkMuted,
                                    fontSize = SolTheme.typography.labelSmall.fontSize,
                                ),
                            )
                            append(" · ")
                            append(titleHint)
                            pop()
                        }
                    }
                    Text(
                        addressSummary,
                        style = SolTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (activeTab.zoomPercent != 100) {
                        Text(
                            "${activeTab.zoomPercent}%",
                            style = SolTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = g.accent,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                    SolIconButton(
                        icon = if (activeTab.loading) GaliaisIcons.Stop else GaliaisIcons.Refresh,
                        contentDescription = if (activeTab.loading) "停止加载" else "刷新页面",
                        size = SolSize.Xs,
                        onClick = onReloadOrStop,
                    )
                }
            }
        }

        if (editingUrl) {
            CompactActionButton("取消", ghost = true, onClick = onCancelEdit)
        } else {
            moreButtonContent()
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BrowserBottomDock(
    tab: BrowserTab,
    tabCount: Int,
    isNewTab: Boolean,
    devToolsOpen: Boolean,
    consoleErrorCount: Int,
    onBack: () -> Unit,
    onForward: () -> Unit,
    onToggleAnnotate: () -> Unit,
    onOpenTabs: () -> Unit,
    onQuickNewTab: () -> Unit,
    onToggleDevTools: () -> Unit,
) {
    val g = G
    val d = D
    val haptics = rememberGaliaisHaptics()
    val annotating = tab.interactionMode != BrowserInteractionMode.BROWSE
    val hasWebMcp = tab.webMcpTools.isNotEmpty()
    val isFloatingStyle = d.navBarStyle !in setOf("tonal_bar", "editorial_bar")

    val dockContent: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            SolIconButton(
                icon = GaliaisIcons.ArrowLeft,
                contentDescription = "后退",
                enabled = tab.canGoBack,
                size = SolSize.Md,
                onClick = onBack,
            )
            SolIconButton(
                icon = GaliaisIcons.ArrowRight,
                contentDescription = "前进",
                enabled = tab.canGoForward,
                size = SolSize.Md,
                onClick = onForward,
            )
            // Center Hero AI Pill: PurrCat × Codex Visual Annotation & Style Studio
            SolButton(
                text = if (tab.pendingAnnotationCount > 0) "批注 · ${tab.pendingAnnotationCount}" else if (annotating) "批注中" else "批注",
                leadingIcon = if (annotating || tab.pendingAnnotationCount > 0) GaliaisIcons.Sparkles else GaliaisIcons.Edit,
                variant = if (annotating || tab.pendingAnnotationCount > 0) SolButtonVariant.Solid else SolButtonVariant.Tonal,
                tone = SolTone.Accent,
                size = SolSize.Sm,
                shape = if (isFloatingStyle) d.floatingNavInnerShape else d.chipShape,
                onClick = onToggleAnnotate,
            )
            // Tactile Tab Counter (optical weight aligned with 18dp icons; tap = switcher, long-press = new tab)
            Box(
                modifier = Modifier
                    .defaultMinSize(minWidth = 38.dp, minHeight = 38.dp)
                    .clip(d.chipShape)
                    .combinedClickable(
                        onClick = { haptics.clockTick(); onOpenTabs() },
                        onLongClick = onQuickNewTab,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 20.dp, minHeight = 20.dp)
                        .clip(d.microShape)
                        .border(1.45.dp, g.inkMuted.copy(alpha = 0.88f), d.microShape)
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "$tabCount",
                        style = SolTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                        color = g.ink,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            // DevTools button with semantic console-error / WebMCP status dot
            Box(contentAlignment = Alignment.Center) {
                SolIconButton(
                    icon = GaliaisIcons.Terminal,
                    contentDescription = "开发者工具",
                    tone = if (devToolsOpen) SolTone.Accent else SolTone.Neutral,
                    variant = if (devToolsOpen) SolButtonVariant.Tonal else SolButtonVariant.Ghost,
                    size = SolSize.Md,
                    onClick = onToggleDevTools,
                )
                if (consoleErrorCount > 0 || hasWebMcp) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 7.dp, end = 7.dp)
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (consoleErrorCount > 0) g.danger else g.accent),
                    )
                }
            }
        }
    }

    when (d.navBarStyle) {
        "tonal_bar" -> {
            val topShape = RoundedCornerShape(
                topStart = d.radius(18.dp).coerceAtMost(22.dp),
                topEnd = d.radius(18.dp).coerceAtMost(22.dp),
            )
            Column(Modifier.fillMaxWidth()) {
                if (!isNewTab) Hairline()
                Surface(color = g.surfaceFilled, shape = topShape, modifier = Modifier.fillMaxWidth()) {
                    Box(Modifier.padding(vertical = 2.dp)) { dockContent() }
                }
            }
        }
        "hardware_slots" -> {
            Column(Modifier.fillMaxWidth()) {
                if (!isNewTab) Hairline()
                Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = g.surface,
                        border = BorderStroke(1.dp, g.borderStrong),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        dockContent()
                    }
                }
            }
        }
        "editorial_bar" -> {
            Column(Modifier.fillMaxWidth()) {
                Hairline()
                Surface(color = g.surface, modifier = Modifier.fillMaxWidth()) {
                    Box(Modifier.padding(vertical = 2.dp)) { dockContent() }
                }
            }
        }
        else -> {
            // floating_glass & split_fab（PurrCat 默认主题底栏形态：原生悬浮玻璃胶囊，与主导航完全同源）
            Column(Modifier.fillMaxWidth()) {
                if (!isNewTab) Hairline()
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = d.floatingNavShape,
                        color = g.surfaceElevated.copy(alpha = if (g.dark) 0.96f else 0.98f),
                        border = BorderStroke(d.borderWidth, g.borderStrong.copy(alpha = if (g.dark) 0.72f else 0.56f)),
                        shadowElevation = 0.dp,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        dockContent()
                    }
                }
            }
        }
    }
}

@Composable
private fun BrowserViewportWebView(
    engine: InAppBrowserEngine,
    tab: BrowserTab,
    modifier: Modifier = Modifier,
) {
    val emulatedW = tab.viewport.effectiveWidthPx
    val emulatedH = tab.viewport.effectiveHeightPx
    val isEmulated = emulatedW != null && emulatedH != null
    BoxWithConstraints(
        modifier = modifier.background(if (isEmulated) G.surfaceSubtle else Color.Transparent),
        contentAlignment = Alignment.Center,
    ) {
        val boxModifier = if (isEmulated) {
            val targetW = emulatedW.dp
            val targetH = emulatedH.dp
            val scale = minOf(1f, (maxWidth / targetW), (maxHeight / targetH)).coerceAtLeast(0.05f)
            Modifier
                .width(targetW * scale)
                .height(targetH * scale)
                .clip(D.cardShape)
                .border(D.hairline, G.borderStrong.copy(alpha = 0.55f), D.cardShape)
        } else {
            Modifier.fillMaxSize()
        }
        key(tab.id) {
            AndroidView(
                modifier = boxModifier,
                factory = { ctx ->
                    engine.attachWebViewToHost(tab.id, ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                    }
                },
                onRelease = {
                    engine.detachWebViewFromHost(tab.id)
                },
            )
        }
        if (isEmulated) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 8.dp),
            ) {
                TagPill(
                    text = "${emulatedW}×${emulatedH} · ${if (tab.viewport.desktopUa) "桌面 UA" else "移动 UA"}",
                    fg = G.inkMuted,
                    bg = G.surfaceElevated.copy(alpha = 0.92f),
                )
            }
        }
    }
}

@Composable
private fun BrowserDeviceToolbar(
    tab: BrowserTab,
    customWidth: String,
    customHeight: String,
    onCustomWidth: (String) -> Unit,
    onCustomHeight: (String) -> Unit,
    onApplyCustom: () -> Unit,
    onSelectPreset: (BrowserViewportPreset) -> Unit,
    onRotate: () -> Unit,
    onToggleDesktopUa: () -> Unit,
    onClose: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SolSegmentedControl(
            items = remember {
                listOf(
                    SolSegmentItem(BrowserViewportPreset.ADAPTIVE, "自适应"),
                    SolSegmentItem(BrowserViewportPreset.MOBILE, "手机"),
                    SolSegmentItem(BrowserViewportPreset.TABLET, "平板"),
                    SolSegmentItem(BrowserViewportPreset.DESKTOP, "桌面"),
                    SolSegmentItem(BrowserViewportPreset.UHD_4K, "4K"),
                )
            },
            selected = tab.viewport.preset,
            onSelect = onSelectPreset,
            scrollable = true,
        )
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            SolTextInput(value = customWidth, onValueChange = onCustomWidth, placeholder = "宽", monospace = true, modifier = Modifier.width(74.dp))
            Text("×", color = G.inkMuted)
            SolTextInput(value = customHeight, onValueChange = onCustomHeight, placeholder = "高", monospace = true, modifier = Modifier.width(74.dp))
            CompactActionButton("应用", tonal = true, onClick = onApplyCustom)
            CompactActionButton("旋转", icon = GaliaisIcons.SwapHoriz, onClick = onRotate)
            TagPill(
                text = if (tab.viewport.desktopUa) "桌面 UA" else "移动 UA",
                fg = if (tab.viewport.desktopUa) G.codex else G.inkMuted,
                bg = if (tab.viewport.desktopUa) G.codexTint else G.surfaceFilled,
                onClick = onToggleDesktopUa,
            )
            SolIconButton(GaliaisIcons.Close, "关闭设备栏", onClose, size = SolSize.Sm)
        }
    }
}

@Composable
private fun BrowserNewTabHome(
    listeningPorts: List<Int>,
    bookmarks: List<BrowserBookmark>,
    history: List<BrowserHistoryEntry>,
    onFocusOmnibox: () -> Unit,
    onRefreshPorts: () -> Unit,
    onOpenPort: (Int) -> Unit,
    onOpenUrl: (String) -> Unit,
    onManageBookmarks: () -> Unit,
    onViewHistory: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        // PurrCat Editorial Start Header
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    "内置浏览器",
                    style = SolTheme.typography.headlineSmall,
                    color = G.ink,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "网页浏览 · 本地 Linux 端口隧道 · 视觉批注与样式微调",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
            }
            // Quick Search / URL CTA Pill matching PurrCat Composer
            Surface(
                shape = D.composerShape,
                color = G.surface,
                border = BorderStroke(D.borderWidth, G.border),
                modifier = Modifier.fillMaxWidth().clickable(onClick = onFocusOmnibox),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    SolIcon(GaliaisIcons.Search, contentDescription = null, tint = G.accent, modifier = Modifier.size(18.dp))
                    Text(
                        "搜索网页、输入网址或 localhost:5173…",
                        style = SolTheme.typography.bodyMedium,
                        color = G.inkSubtle,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Local Linux VM Dev Servers
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SectionHeader(
                title = "本地开发服务",
                trailing = {
                    CompactActionButton("扫描", icon = GaliaisIcons.Refresh, ghost = true, onClick = onRefreshPorts)
                },
            )
            CrispCard(padding = PaddingValues(14.dp), verticalSpacing = 10.dp) {
                if (listeningPorts.isEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        BrowserSiteBadge(label = "VM", isVmPort = true)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("暂未检测到监听端口", style = SolTheme.typography.labelLarge, color = G.ink)
                            Text(
                                "在终端启动 Vite / Next / FastAPI 等服务后点击扫描，或直接输入 localhost:3000",
                                style = SolTheme.typography.bodySmall,
                                color = G.inkMuted,
                            )
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listeningPorts.forEach { port ->
                            SolButton(
                                text = "localhost:$port",
                                leadingIcon = GaliaisIcons.Server,
                                variant = SolButtonVariant.Tonal,
                                tone = SolTone.Success,
                                size = SolSize.Sm,
                                onClick = { onOpenPort(port) },
                            )
                        }
                    }
                }
            }
        }

        // Grouped Bookmarks
        if (bookmarks.isNotEmpty()) {
            val topBookmarks = remember(bookmarks) { bookmarks.take(6) }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionHeader(
                    title = "常用书签",
                    trailing = { CompactActionButton("管理", ghost = true, onClick = onManageBookmarks) },
                )
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    topBookmarks.forEachIndexed { idx, bm ->
                        val host = formatCleanBrowserHost(bm.url)
                        CrispCard(
                            groupPosition = browserGroupPos(idx, topBookmarks.size),
                            padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            onClick = { onOpenUrl(bm.url) },
                        ) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                BrowserSiteBadge(label = host.ifBlank { bm.title }, isVmPort = host.startsWith("localhost:"))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(bm.title, style = SolTheme.typography.labelLarge, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(host.ifBlank { bm.url }, style = SolTheme.typography.labelSmall, color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                SolIcon(GaliaisIcons.ChevronRight, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                }
            }
        }

        // Grouped Recent History
        if (history.isNotEmpty()) {
            val topHistory = remember(history) { history.take(6) }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SectionHeader(
                    title = "最近访问",
                    trailing = { CompactActionButton("全部", ghost = true, onClick = onViewHistory) },
                )
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    topHistory.forEachIndexed { idx, h ->
                        val host = formatCleanBrowserHost(h.url)
                        CrispCard(
                            groupPosition = browserGroupPos(idx, topHistory.size),
                            padding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            onClick = { onOpenUrl(h.url) },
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
                                SolIcon(GaliaisIcons.ChevronRight, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(6.dp))
    }
}
