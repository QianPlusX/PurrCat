package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.UiComposable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ChatArtifact
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private fun parseOverlayAlignment(name: String): Alignment = when (name.trim()) {
    "topStart" -> Alignment.TopStart
    "topCenter" -> Alignment.TopCenter
    "topEnd" -> Alignment.TopEnd
    "centerStart" -> Alignment.CenterStart
    "center" -> Alignment.Center
    "centerEnd" -> Alignment.CenterEnd
    "bottomStart" -> Alignment.BottomStart
    "bottomCenter" -> Alignment.BottomCenter
    else -> Alignment.BottomEnd
}

/**
 * 方案 A：`global.overlay` 全局自由定位 / 可拖拽悬浮层。
 * 无插件挂载时直接 return（零节点、零触摸拦截）；挂载后可在任意页面任意位置渲染可拖动胶囊、FAB 或迷你 SDUI 浮窗。
 */
@Composable
@androidx.compose.ui.UiComposable
fun PluginGlobalOverlayLayer(
    app: GaliaisApplication,
    currentRoute: String,
    cwd: String?,
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val hostPlugins by app.extensions.hostPlugins.collectAsState()
    val overlaySlots = remember(hostPlugins, currentRoute) {
        app.extensions.activePluginUiSlots("global.overlay")
            .filter { it.matchesRoute(currentRoute) }
            .take(4)
    }
    var openingSurface by remember { mutableStateOf<Pair<String, String>?>(null) }
    var openingPanel by remember { mutableStateOf<Pair<String, ChatArtifact>?>(null) }

    if (runtime.ready && overlaySlots.isNotEmpty()) {
        val density = LocalDensity.current
        val bottomChrome = LocalBottomChromeInset.current
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = bottomChrome.coerceAtLeast(10.dp)),
        ) {
            val containerW = constraints.maxWidth.toFloat()
            val containerH = constraints.maxHeight.toFloat()
            val alignCounts = mutableMapOf<String, Int>()
            overlaySlots.forEach { slot ->
                val owner = hostPlugins.pluginSurfaceKey(runtime, slot.pluginId, "", cwd, slot.id)
                if (owner.unavailable != null) return@forEach
                val stackIdx = alignCounts[slot.alignment] ?: 0
                alignCounts[slot.alignment] = stackIdx + 1
                key(slot.pluginId, slot.id) {
                    val slotKey = "${slot.pluginId}:${slot.id}"
                    var dragX by remember(slotKey) { mutableFloatStateOf(app.hostOps.readOverlayFloat("x:$slotKey", 0f)) }
                    var dragY by remember(slotKey) { mutableFloatStateOf(app.hostOps.readOverlayFloat("y:$slotKey", 0f)) }
                    var itemSize by remember(slotKey) { mutableStateOf(IntSize.Zero) }
                    var collapsed by remember(slotKey) { mutableStateOf(app.hostOps.readOverlayBoolean("c:$slotKey", false)) }
                    fun persistOverlayState(x: Float = dragX, y: Float = dragY, c: Boolean = collapsed) {
                        app.hostOps.writeOverlayState(slotKey, x, y, c)
                    }
                var cardRefreshSeq by remember(owner) { mutableIntStateOf(0) }
                val isCardMode = slot.displayMode == "card" || (slot.displayMode.isBlank() && slot.hasRender)
                val cardPayload = if (isCardMode && slot.hasRender) {
                    rememberPluginCards(app, listOf(slot), cwd, cardRefreshSeq).firstOrNull()?.third
                } else null
                val dispatch = pluginActionHandler(
                    app, owner, remember(owner) { mutableStateMapOf() }, { cardRefreshSeq++ },
                    onOpenSurface = { pid, sid -> openingSurface = pid to sid },
                    onOpenPanel = { pid, panel -> openingPanel = pid to panel },
                )
                fun triggerOverlay() {
                    val action = slot.launchAction(fullScreen = slot.displayMode == "fab")
                    if (action != null) dispatch(action) else { collapsed = !collapsed; persistOverlayState(c = collapsed) }
                }

                val align = parseOverlayAlignment(slot.alignment)
                val staggerDp = if (stackIdx > 0) (if (slot.alignment.startsWith("top")) stackIdx * 56 else -stackIdx * 56) else 0
                val baseOffsetX = with(density) { slot.offsetX.dp.toPx() }
                val baseOffsetY = with(density) { (slot.offsetY + staggerDp).dp.toPx() }
                val itemW = itemSize.width.toFloat().coerceAtLeast(1f)
                val itemH = itemSize.height.toFloat().coerceAtLeast(1f)
                val availW = (containerW - itemW).coerceAtLeast(0f)
                val availH = (containerH - itemH).coerceAtLeast(0f)
                val minX = when (align) {
                    Alignment.TopStart, Alignment.CenterStart, Alignment.BottomStart -> 0f
                    Alignment.TopCenter, Alignment.Center, Alignment.BottomCenter -> -availW / 2f
                    else -> -availW
                }
                val maxX = minX + availW
                val minY = when (align) {
                    Alignment.TopStart, Alignment.TopCenter, Alignment.TopEnd -> 0f
                    Alignment.CenterStart, Alignment.Center, Alignment.CenterEnd -> -availH / 2f
                    else -> -availH
                }
                val maxY = minY + availH
                val clampedX = (baseOffsetX + dragX).coerceIn(minX, maxX)
                val clampedY = (baseOffsetY + dragY).coerceIn(minY, maxY)

                val dragMod = if (slot.draggable) {
                    Modifier.pointerInput(slotKey, minX, maxX, minY, maxY, isCardMode, collapsed) {
                        detectDragGestures(
                            onDragEnd = {
                                if (!isCardMode || collapsed) {
                                    val cur = (baseOffsetX + dragX).coerceIn(minX, maxX)
                                    val snap = if (cur - minX < maxX - cur) minX else maxX
                                    dragX = snap - baseOffsetX
                                }
                                persistOverlayState(dragX, dragY, collapsed)
                            },
                        ) { change, dragAmount ->
                            change.consume()
                            dragX = (baseOffsetX + dragX + dragAmount.x).coerceIn(minX, maxX) - baseOffsetX
                            dragY = (baseOffsetY + dragY + dragAmount.y).coerceIn(minY, maxY) - baseOffsetY
                        }
                    }
                } else Modifier

                val liveCard = cardPayload
                val expandedCard = isCardMode && liveCard != null && !collapsed
                Box(
                    modifier = Modifier
                        .align(align)
                        .offset { IntOffset(clampedX.roundToInt(), clampedY.roundToInt()) }
                        .onSizeChanged { itemSize = it }
                        .then(if (expandedCard) Modifier else dragMod),
                ) {
                    when {
                        expandedCard -> {
                            Surface(
                                modifier = Modifier.widthIn(min = 180.dp, max = 280.dp),
                                shape = D.shape(16.dp),
                                color = G.surfaceElevated.copy(alpha = 0.98f),
                                border = BorderStroke(0.9.dp, G.borderStrong),
                                shadowElevation = 0.dp,
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth().then(dragMod),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        SolIcon(GaliaisIcons.Sparkles, contentDescription = null, tint = G.accent, modifier = Modifier.size(13.dp))
                                        Text(
                                            liveCard.title.ifBlank { slot.label },
                                            style = SolTheme.typography.labelMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = G.ink,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        CompactActionButton(text = "收起", onClick = { collapsed = true; persistOverlayState(c = true) })
                                    }
                                    PluginSduiBannerCard(
                                        app = app,
                                        pluginId = slot.pluginId,
                                        slotId = slot.id,
                                        payload = liveCard.copy(title = ""),
                                        cwd = cwd,
                                        onOpenSurface = { pid, sid -> openingSurface = pid to sid },
                                        onOpenPanel = { pid, art -> openingPanel = pid to art },
                                        onRefresh = { cardRefreshSeq += 1 },
                                        embedded = true,
                                    )
                                }
                            }
                        }
                        slot.displayMode == "fab" -> {
                            Surface(
                                onClick = { triggerOverlay() },
                                modifier = Modifier.size(48.dp),
                                shape = D.fabShape,
                                color = G.accent,
                                contentColor = G.onAccent,
                                shadowElevation = 0.dp,
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    val txt = slot.badge.ifBlank { slot.label.take(2) }
                                    if (txt.isNotBlank()) {
                                        Text(txt, style = SolTextRole.Caption.style(), fontWeight = FontWeight.Bold, maxLines = 1)
                                    } else {
                                        SolIcon(GaliaisIcons.Sparkles, contentDescription = slot.label, modifier = Modifier.size(20.dp))
                                    }
                                }
                            }
                        }
                        else -> {
                            Surface(
                                onClick = { if (isCardMode && collapsed) { collapsed = false; persistOverlayState(c = false) } else triggerOverlay() },
                                shape = CircleShape,
                                color = G.surfaceElevated.copy(alpha = 0.98f),
                                border = BorderStroke(0.9.dp, G.accent.copy(alpha = 0.45f)),
                                shadowElevation = 0.dp,
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SolIcon(GaliaisIcons.Sparkles, contentDescription = null, tint = G.accent, modifier = Modifier.size(13.dp))
                                    Text(
                                        slot.badge.ifBlank { slot.label.ifBlank { "插件" } },
                                        style = SolTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = G.ink,
                                        maxLines = 1,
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

    PluginSlotOverlayHost(
        app = app,
        cwd = cwd,
        openingSurface = openingSurface,
        openingPanel = openingPanel,
        onOpenSurface = { openingSurface = it },
        onOpenPanel = { openingPanel = it },
    )
}

/** 方案 A 配套：无限层级全屏原生插件路由页（`plugin://<pluginId>/<surfaceId>`）。 */
@Composable
@UiComposable
fun PluginFullPageRouteScreen(
    app: GaliaisApplication,
    pluginId: String,
    surfaceId: String,
    cwd: String?,
    onBack: () -> Unit,
) {
    val state = rememberPluginSurface(app, pluginId, surfaceId, cwd)
    val payload = state.payload
    val error = state.error
    val loading = state.loading
    var openingSurface by remember(state.owner) { mutableStateOf<Pair<String, String>?>(null) }
    var openingPanel by remember(state.owner) { mutableStateOf<Pair<String, ChatArtifact>?>(null) }
    val dispatch = pluginActionHandler(
        app, state.owner, state.form, { state.reload++ },
        onOpenSurface = { pid, sid -> openingSurface = pid to sid },
        onOpenPanel = { pid, panel -> openingPanel = pid to panel },
    )

    Column(
        Modifier
            .fillMaxSize()
            .galiaisCanvasBackground()
            .statusBarsPadding()
            .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(52.dp).padding(start = 4.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = onBack) {
                SolIcon(GaliaisIcons.ArrowBack, contentDescription = "返回", tint = G.ink, modifier = Modifier.size(20.dp))
            }
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        payload?.title?.ifBlank { surfaceId } ?: surfaceId,
                        style = SolTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    TagPill("原生页面", fg = G.accent, bg = G.accentContainer)
                }
                payload?.subtitle?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            IconButton(onClick = { state.reload++ }, enabled = !loading && state.owner.unavailable == null) {
                SolIcon(GaliaisIcons.Refresh, contentDescription = "刷新", tint = if (loading) G.inkSubtle else G.inkMuted, modifier = Modifier.size(19.dp))
            }
        }
        HeaderProgressSlot(loading)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when {
                error != null && payload == null -> Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.dangerTint) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(error, style = SolTheme.typography.bodySmall, color = G.danger)
                        SecondaryPillButton("返回上一页", onClick = onBack)
                    }
                }
                payload != null -> {
                    if (error != null) {
                        Surface(Modifier.fillMaxWidth(), shape = D.shape(10.dp), color = G.dangerTint) {
                            Text(error, style = SolTheme.typography.bodySmall, color = G.danger, modifier = Modifier.padding(10.dp))
                        }
                    }
                    payload.nodes.forEachIndexed { idx, node ->
                        androidx.compose.runtime.key(sduiNodeKey(node, idx)) {
                            PluginSduiNode(node = node, formState = state.form, onAction = dispatch)
                        }
                    }
                }
                loading -> Text("正在加载插件页面…", style = SolTheme.typography.bodySmall, color = G.inkSubtle)
            }
            Spacer(Modifier.height(20.dp))
        }
    }

    PluginSlotOverlayHost(
        app = app,
        cwd = cwd,
        openingSurface = openingSurface,
        openingPanel = openingPanel,
        onOpenSurface = { openingSurface = it },
        onOpenPanel = { openingPanel = it },
    )
}

/**
 * 方案 B：整页可接管容器（`home.replace` / `ssh.replace` / `files.replace` / `settings.replace` / `chat.replace`）。
 * 无插件接管时直接透传 `originalContent()` 零开销；有插件接管时自带顶部安全条，随时 1 键切换原版/插件版，永不锁死界面。
 */
@Composable
@androidx.compose.ui.UiComposable
fun PluginPageTakeoverHost(
    app: GaliaisApplication,
    replaceSlotName: String,
    cwd: String?,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    originalContent: @Composable () -> Unit,
) {
    val runtime by app.runtime.snapshot.collectAsState()
    val hostPlugins by app.extensions.hostPlugins.collectAsState()
    val activeSlots = remember(hostPlugins, replaceSlotName) {
        app.extensions.activePluginUiSlots(replaceSlotName)
    }
    if (!runtime.ready || activeSlots.isEmpty()) {
        originalContent()
        return
    }
    var selectedSlotKey by remember(replaceSlotName) {
        mutableStateOf(app.hostOps.readOverlayString("takeover_pick:$replaceSlotName"))
    }
    val activeSlot = remember(activeSlots, selectedSlotKey) {
        activeSlots.firstOrNull { "${it.pluginId}:${it.id}" == selectedSlotKey } ?: activeSlots.first()
    }
    var bypassTakeover by remember(replaceSlotName) {
        mutableStateOf(app.hostOps.readOverlayBoolean("takeover_bypass:$replaceSlotName", false))
    }
    val bottomChrome = maxOf(LocalBottomChromeInset.current, LocalFloatingNavBottomInset.current)

    if (bypassTakeover) {
        Box(Modifier.fillMaxSize()) {
            originalContent()
            Surface(
                onClick = {
                    bypassTakeover = false
                    app.hostOps.writeOverlayBoolean("takeover_bypass:$replaceSlotName", false)
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .navigationBarsPadding()
                    .padding(end = 14.dp, bottom = bottomChrome + 10.dp),
                shape = CircleShape,
                color = G.accentContainer,
                border = BorderStroke(D.borderWidth, G.accent.copy(alpha = 0.5f)),
                shadowElevation = 0.dp,
            ) {
                Text(
                    "切回插件页",
                    style = SolTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = G.accent,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
        return
    }

    Column(
        modifier
            .fillMaxSize()
            .let { if (onBack != null) it.galiaisCanvasBackground().windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)) else it },
    ) {
        GaliaisTopBar(
            title = activeSlot.label.ifBlank { activeSlot.pluginId },
            subtitle = if (activeSlots.size > 1) "由插件接管本页 · ${activeSlots.indexOf(activeSlot) + 1}/${activeSlots.size}" else "由插件接管本页",
            onBack = onBack,
            applyStatusBarPadding = onBack != null,
            actions = {
                if (activeSlots.size > 1) {
                    CompactActionButton(text = "切换插件", tonal = true, onClick = {
                        val nextIdx = (activeSlots.indexOf(activeSlot) + 1) % activeSlots.size
                        val nextKey = "${activeSlots[nextIdx].pluginId}:${activeSlots[nextIdx].id}"
                        selectedSlotKey = nextKey
                        app.hostOps.writeOverlayString("takeover_pick:$replaceSlotName", nextKey)
                    })
                }
                CompactActionButton(text = "切回原版", onClick = {
                    bypassTakeover = true
                    app.hostOps.writeOverlayBoolean("takeover_bypass:$replaceSlotName", true)
                })
            },
        )
        PluginFullTabScreen(
            app = app,
            slot = activeSlot,
            cwd = cwd,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            showTopBar = false,
        )
    }
}
