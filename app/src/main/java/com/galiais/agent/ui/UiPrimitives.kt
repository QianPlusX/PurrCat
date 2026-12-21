package com.galiais.agent.ui

import androidx.compose.animation.animateContentSize
import com.galiais.agent.ui.ds.SolButtonLayout
import com.galiais.agent.ui.ds.solDismissOnEscape
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import com.galiais.agent.ui.ds.SolLabeledButton
import com.galiais.agent.ui.ds.SolActionFeedback
import android.graphics.drawable.ColorDrawable
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.UiComposable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.zIndex
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolControlSpec
import com.galiais.agent.ui.ds.SolIconButton
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.ui.ds.rememberSolToneColors
import com.galiais.agent.ui.ds.solVerticalScrollFade
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

private val modalLayerOrderSeq = AtomicLong(0L)

internal fun nextModalLayerOrder(): Long = modalLayerOrderSeq.incrementAndGet()

internal sealed interface ActiveModalChildWindow {
    val windowView: Any
    val order: Long

    class Hosted(
        val host: InWindowModalHostState,
        override val order: Long,
    ) : ActiveModalChildWindow {
        override val windowView: Any get() = host.windowView
    }

    class Unhosted(
        override val windowView: Any,
        override val order: Long,
    ) : ActiveModalChildWindow
}

/** 同步全屏 Dialog 独立窗口底色并去除默认暗色遮罩与切窗动画，消除打开/关闭全屏预览器与编辑器时的闪白/闪黑。 */
@Composable
fun SyncFullscreenDialogWindow(canvasColor: Color = G.canvas) {
    val view = LocalView.current
    val parentHost = LocalInWindowModalHost.current
    val argb = canvasColor.toArgb()
    SideEffect {
        (view.parent as? DialogWindowProvider)?.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(argb))
            w.setDimAmount(0f)
            w.setWindowAnimations(0)
        }
    }
    if (parentHost != null && parentHost.windowView !== view) {
        val unhosted = remember(view) { ActiveModalChildWindow.Unhosted(view, nextModalLayerOrder()) }
        DisposableEffect(parentHost, unhosted) {
            parentHost.registerChildDialog(unhosted)
            onDispose { parentHost.unregisterChildDialog(unhosted) }
        }
    }
}

/** 透明独立窗口同步（用于独立底部抽屉/全屏弹窗内部嵌套的二次模态框，消除系统默认 60Hz dim 遮罩与切窗卡顿）。 */
@Composable
internal fun SyncTransparentModalDialogWindow() {
    val view = LocalView.current
    SideEffect {
        (view.parent as? DialogWindowProvider)?.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
            w.setDimAmount(0f)
            w.setWindowAnimations(0)
        }
    }
}

@Stable
internal class InWindowModalEntry(
    val id: Any,
    onDismissRequest: () -> Unit,
    content: @Composable (requestDismiss: () -> Unit) -> Unit,
) {
    var onDismissRequest by mutableStateOf(onDismissRequest)
    var content by mutableStateOf(content)
    var exiting by mutableStateOf(false)
}

@Stable
internal class InWindowModalHostState(
    val windowView: Any,
    val parent: InWindowModalHostState? = null,
) {
    val entries = mutableStateListOf<InWindowModalEntry>()
    val childDialogs = mutableStateListOf<ActiveModalChildWindow>()

    /** Walk nested hosts on the same Android window so they share one child-dialog registry. */
    fun windowRoot(): InWindowModalHostState {
        var cur = this
        while (true) {
            val p = cur.parent ?: break
            if (p.windowView !== windowView) break
            cur = p
        }
        return cur
    }

    fun registerChildDialog(child: ActiveModalChildWindow) {
        val root = windowRoot()
        if (root.childDialogs.none { it === child }) root.childDialogs.add(child)
    }

    fun unregisterChildDialog(child: ActiveModalChildWindow) {
        windowRoot().childDialogs.remove(child)
    }

    /**
     * Resolve the topmost in-window modal host for a modal opened at [modalOrder].
     * Returns `null` when an unhosted child Dialog opened before [modalOrder] covers this window,
     * signaling the caller to open a separate Android [Dialog] above it.
     */
    fun resolveActiveTargetHostFor(
        modalOrder: Long,
        fallbackSameWindowHost: InWindowModalHostState = this,
    ): InWindowModalHostState? {
        val root = windowRoot()
        var activeChild: ActiveModalChildWindow? = null
        for (candidate in root.childDialogs) {
            if (candidate.order >= modalOrder) continue
            if (candidate is ActiveModalChildWindow.Unhosted &&
                root.childDialogs.any { it is ActiveModalChildWindow.Hosted && it.windowView === candidate.windowView }
            ) {
                continue
            }
            if (activeChild == null || candidate.order >= activeChild.order) {
                activeChild = candidate
            }
        }
        return when (activeChild) {
            null -> fallbackSameWindowHost
            is ActiveModalChildWindow.Unhosted -> null
            is ActiveModalChildWindow.Hosted ->
                activeChild.host.resolveActiveTargetHostFor(modalOrder, activeChild.host)
        }
    }

    fun upsert(entry: InWindowModalEntry) {
        if (entries.none { it === entry }) entries.add(entry)
    }

    fun remove(entry: InWindowModalEntry) {
        // The caller has already removed its state. Only the last frame may remain during the exit.
        entry.exiting = true
    }
}

internal val LocalInWindowModalHost = compositionLocalOf<InWindowModalHostState?> { null }

/** Give sheets and full-screen editors their own modal layer without changing anchored menu focus. */
@Composable
internal fun InWindowModalHost(
    layerOrder: Long = remember { nextModalLayerOrder() },
    registerAsActiveDialog: Boolean = true,
    content: @Composable BoxScope.() -> Unit,
) {
    val view = LocalView.current
    val parentHost = LocalInWindowModalHost.current
    val host = remember(view, parentHost) { InWindowModalHostState(view, parent = parentHost) }
    if (registerAsActiveDialog && parentHost != null && parentHost.windowView !== view) {
        val registration = remember(host, layerOrder) { ActiveModalChildWindow.Hosted(host, layerOrder) }
        DisposableEffect(parentHost, registration) {
            parentHost.registerChildDialog(registration)
            onDispose { parentHost.unregisterChildDialog(registration) }
        }
    }
    val anchor = remember { FocusRequester() }
    val hasOverlay = host.entries.any { !it.exiting }
    if (hasOverlay) {
        DisposableEffect(anchor) {
            val saved = anchor.saveFocusedChild()
            onDispose { if (saved) anchor.restoreFocusedChild() }
        }
    }
    CompositionLocalProvider(LocalInWindowModalHost provides host) {
        Box(Modifier.fillMaxSize().focusRequester(anchor).focusGroup()) {
            content()
            InWindowModalOverlay(host)
        }
    }
}

@Composable
internal fun InWindowModalOverlay(host: InWindowModalHostState) {
    if (host.entries.isEmpty()) return
    val topEntry = host.entries.lastOrNull { !it.exiting }
    Box(modifier = Modifier.fillMaxSize().zIndex(100f)) {
        host.entries.forEach { entry ->
            key(entry.id) {
                BackHandler(enabled = entry === topEntry) {
                    if (!entry.exiting) entry.onDismissRequest()
                }
                // The menu owns Back and touch above its card, below any subsequent dialog.
                InWindowPopoverHost(Modifier.fillMaxSize()) {
                    GaliaisModalLayer(
                        onDismissRequest = { if (!entry.exiting) entry.onDismissRequest() },
                        exiting = entry.exiting,
                        onExited = { host.entries.remove(entry) },
                        content = { requestDismiss -> entry.content(requestDismiss) },
                    )
                }
            }
        }
    }
}

@Composable
private fun GaliaisModalLayer(
    onDismissRequest: () -> Unit,
    exiting: Boolean = false,
    onExited: (() -> Unit)? = null,
    content: @Composable (requestDismiss: () -> Unit) -> Unit,
) {
    val reducedMotion = LocalReducedMotion.current
    val scope = rememberCoroutineScope()
    val progress = remember { Animatable(if (reducedMotion) 1f else 0f) }
    var dismissing by remember { mutableStateOf(false) }
    val scrimColor = Color.Black.copy(alpha = if (G.dark) 0.58f else 0.38f)

    val latestDismiss by rememberUpdatedState(onDismissRequest)
    val exitSpec = remember { tween<Float>(SolMotionTokens.MICRO_MS, easing = SolMotionTokens.Linear) }
    KeepHighRefreshWhile(progress.isRunning)

    LaunchedEffect(reducedMotion, exiting) {
        when {
            exiting -> {
                if (!reducedMotion && progress.value > 0f) progress.animateTo(0f, exitSpec)
                onExited?.invoke()
            }
            reducedMotion -> progress.snapTo(1f)
            !dismissing -> progress.animateTo(1f, tween(SolMotionTokens.MICRO_MS, easing = SolMotionTokens.EaseOut))
        }
    }

    val requestAnimatedDismiss: () -> Unit = {
        if (!exiting && !dismissing) {
            if (onExited != null || reducedMotion) {
                // An in-window host observes actual removal, including custom buttons and async completion.
                latestDismiss()
            } else {
                dismissing = true
                scope.launch {
                    progress.animateTo(0f, exitSpec)
                    latestDismiss()
                }
            }
        }
    }

    // Keep a display list of the card only. Do not run deleted rows, effects or actions during exit.
    val card = if (onExited != null && !reducedMotion) rememberGraphicsLayer() else null
    if (exiting && card == null) return
    val group = remember { FocusRequester() }
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    LaunchedEffect(exiting) {
        if (!exiting && keyboard) group.requestFocus()
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .solDismissOnEscape(requestAnimatedDismiss)
            .focusRequester(group)
            .focusProperties {
                onExit = {
                    if (requestedFocusDirection == androidx.compose.ui.focus.FocusDirection.Next ||
                        requestedFocusDirection == androidx.compose.ui.focus.FocusDirection.Previous) {
                        cancelFocusChange()
                    }
                }
            }
            .focusGroup()
            .semantics { isTraversalGroup = true },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = progress.value }
                .background(scrimColor)
                .pointerInput(exiting, reducedMotion) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        requestAnimatedDismiss()
                    }
                },
        )
        Box(
            modifier = Modifier
                .fillMaxSize()
                .systemBarsPadding()
                .imePadding()
                .padding(horizontal = 24.dp, vertical = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .graphicsLayer {
                        val p = progress.value
                        alpha = p
                        val s = 0.94f + 0.06f * p
                        scaleX = s
                        scaleY = s
                    }
                    .drawWithContent {
                        if (card == null) {
                            drawContent()
                        } else {
                            if (!exiting) card.record { this@drawWithContent.drawContent() }
                            drawLayer(card)
                        }
                    }
                    .pointerInput(Unit) {
                        // 拦截卡片区域内空白处触控，防止误透传至背板触发关闭
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                        }
                    },
            ) {
                if (exiting && card != null) {
                    Layout(content = {}) { _, _ -> layout(card.size.width, card.size.height) {} }
                } else {
                    content(requestAnimatedDismiss)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GaliaisModalCard(
    title: String,
    titleColor: Color,
    scrollable: Boolean,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)?,
    body: @Composable ColumnScope.() -> Unit,
) {
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val maxCardHeight = (screenHeight * 0.82f).coerceAtLeast(240.dp)
    val borderWidth = if (D.cardStyle == "hardware_tactile") 1.15.dp else 0.9.dp
    val borderColor = G.borderStrong.copy(alpha = if (G.dark) 0.78f else 0.62f)
    Surface(
        modifier = Modifier
            .widthIn(min = 280.dp, max = 420.dp)
            .fillMaxWidth()
            .heightIn(max = maxCardHeight),
        shape = D.dialogShape,
        color = G.surfaceElevated,
        contentColor = G.ink,
        border = BorderStroke(borderWidth, borderColor),
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = title,
                style = SolTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = titleColor,
            )
            CompositionLocalProvider(LocalFlatCardContext provides true) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false)
                        .let { if (scrollable) it.verticalScroll(rememberScrollState()) else it },
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    content = body,
                )
            }
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                dismissButton?.invoke()
                confirmButton()
            }
        }
    }
}

@Composable
internal fun GaliaisModalHostDispatch(
    onDismissRequest: () -> Unit,
    content: @Composable (requestDismiss: () -> Unit) -> Unit,
) {
    val host = LocalInWindowModalHost.current
    val currentView = LocalView.current
    val modalOrder = remember { nextModalLayerOrder() }
    val targetHost = if (host != null && host.windowView === currentView) {
        host.resolveActiveTargetHostFor(modalOrder, host)
    } else {
        null
    }
    if (targetHost != null) {
        val entry = remember(targetHost) {
            InWindowModalEntry(
                id = Any(),
                onDismissRequest = onDismissRequest,
                content = content,
            )
        }
        SideEffect {
            entry.onDismissRequest = onDismissRequest
            entry.content = content
        }
        DisposableEffect(targetHost, entry) {
            targetHost.upsert(entry)
            onDispose { targetHost.remove(entry) }
        }
    } else {
        Dialog(
            onDismissRequest = onDismissRequest,
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
        ) {
            InWindowModalHost(layerOrder = modalOrder) {
                SyncTransparentModalDialogWindow()
                GaliaisModalLayer(
                    onDismissRequest = onDismissRequest,
                    content = content,
                )
            }
        }
    }
}

/**
 * 全站统一顶栏原语（52dp 紧凑稳重，消除 4 个一级 Tab 切换上下跳动）。
 */
@Composable
fun GaliaisTopBar(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    countLabel: String? = null,
    onBack: (() -> Unit)? = null,
    loading: Boolean = false,
    applyStatusBarPadding: Boolean = false,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Column(modifier.fillMaxWidth().let { if (applyStatusBarPadding) it.statusBarsPadding() else it }) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 52.dp)
                .padding(start = if (onBack != null) 4.dp else 16.dp, end = 12.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    SolIcon(GaliaisIcons.ArrowBack, contentDescription = "返回", tint = G.ink, modifier = Modifier.size(20.dp))
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = title,
                        style = SolTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = G.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (!countLabel.isNullOrBlank()) {
                        Text(
                            text = countLabel,
                            style = SolTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum"),
                            color = G.inkMuted,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(bottom = 2.dp),
                        )
                    }
                }
                if (!subtitle.isNullOrBlank()) {
                    Text(
                        text = subtitle,
                        style = SolTheme.typography.labelSmall,
                        color = G.inkMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            actions()
        }
        HeaderProgressSlot(loading)
    }
}

/**
 * 轻量交互动作按钮（与主/次按钮同源设计语言，30dp 紧凑高度 + 扁平色阶按压反馈，支持 ghost 轻量文字形态）。
 */
@Composable @UiComposable
fun CompactActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    primary: Boolean = false,
    tonal: Boolean = false,
    danger: Boolean = false,
    ghost: Boolean = false,
) {
    val tone = when {
        danger -> SolTone.Danger
        primary || tonal || ghost -> SolTone.Accent
        else -> SolTone.Neutral
    }
    val variant = when {
        ghost -> SolButtonVariant.Ghost
        primary && !danger && D.buttonStyle != "tonal_soft" -> SolButtonVariant.Solid
        else -> SolButtonVariant.Tonal
    }
    SolLabeledButton(
        text, if (danger) guardDangerAction(onClick) else onClick, modifier, variant, tone, enabled, icon, SolButtonLayout.Compact,
        feedback = if (danger) SolActionFeedback.Reject else SolActionFeedback.Tick,
    )
}

// A second tap or accessibility action can arrive before Compose removes the first action.
@Composable
private fun guardDangerAction(onClick: () -> Unit): () -> Unit {
    val scope = rememberCoroutineScope()
    var submitted by remember { mutableStateOf(false) }
    return {
        if (!submitted) {
            submitted = true
            scope.launch { withFrameNanos { submitted = false } }
            onClick()
        }
    }
}

/** Keep short headings and actions inline. Wrap actions below a long heading without measuring it twice. */
@Composable @UiComposable
fun SectionHeader(
    title: String,
    modifier: Modifier = Modifier,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Layout(
        modifier = modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp),
        content = {
            Text(
                title,
                style = SolTheme.typography.labelMedium,
                color = G.inkMuted,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp, bottom = 2.dp),
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) { trailing() }
        },
    ) { children, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val heading = children[0].measure(loose)
        val actions = children[1].measure(loose)
        val gap = if (actions.width > 0) 8.dp.roundToPx() else 0
        val naturalWidth = heading.width + gap + actions.width
        val width = naturalWidth.coerceIn(constraints.minWidth, constraints.maxWidth)
        val inline = naturalWidth <= width
        val below = heading.height + 6.dp.roundToPx()
        val height = if (inline) maxOf(heading.height, actions.height) else below + actions.height
        layout(width, height.coerceIn(constraints.minHeight, constraints.maxHeight)) {
            heading.placeRelative(0, if (inline) (height - heading.height) / 2 else 0)
            actions.placeRelative(if (inline) width - actions.width else 0, if (inline) (height - actions.height) / 2 else below)
        }
    }
}

/** 统一底部抽屉脚手架：固定 titleLarge 顶栏 + 单层可滚正文 + Hairline 吸底操作栏 + 单次 ime.union(navigationBars) 避让。 */
@Composable @UiComposable
fun GaliaisSheetScaffold(
    title: String,
    onDismiss: () -> Unit,
    subtitle: String? = null,
    scrollable: Boolean = true,
    headerAction: @Composable (() -> Unit)? = null,
    footer: @Composable (RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 2.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = SolTheme.typography.titleLarge, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (!subtitle.isNullOrBlank()) {
                        Text(subtitle, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                headerAction?.invoke()
                SolIconButton(
                    icon = GaliaisIcons.Close,
                    contentDescription = "关闭",
                    onClick = onDismiss,
                    size = SolSize.Sm,
                )
            }
            val scrollState = if (scrollable) rememberScrollState() else null
            val scrolled by remember(scrollState) { derivedStateOf { (scrollState?.value ?: 0) > 0 } }
            if (scrolled) Hairline()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .let { m ->
                        if (scrollState != null) {
                            m.solVerticalScrollFade(
                                state = scrollState,
                                topFadeHeight = 0.dp,
                                bottomFadeHeight = if (footer != null) 12.dp else 0.dp,
                            ).verticalScroll(scrollState)
                        } else m
                    }
                    .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = if (footer == null) 20.dp else 12.dp),
                verticalArrangement = Arrangement.spacedBy(D.space(10.dp)),
                content = content,
            )
            if (footer != null) {
                Hairline()
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    content = footer,
                )
            }
        }
    }
}

/** 统一主题化对话框（同窗口 120Hz GPU 零卡顿渲染 + 独立窗口零动画回退，自动应用主题圆角、描边与滚动保护）。 */
@Composable @UiComposable
fun GaliaisAlertDialog(
    title: String,
    onDismissRequest: () -> Unit,
    confirmText: String,
    onConfirm: () -> Unit,
    confirmEnabled: Boolean = true,
    danger: Boolean = false,
    dismissText: String? = "取消",
    scrollable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    GaliaisModalHostDispatch(onDismissRequest = onDismissRequest) { requestDismiss ->
        GaliaisModalCard(
            title = title,
            titleColor = if (danger) G.danger else G.ink,
            scrollable = scrollable,
            confirmButton = {
                CompactActionButton(
                    text = confirmText,
                    primary = !danger,
                    danger = danger,
                    enabled = confirmEnabled,
                    onClick = onConfirm,
                )
            },
            dismissButton = dismissText?.let { label ->
                {
                    CompactActionButton(
                        text = label,
                        onClick = requestDismiss,
                    )
                }
            },
            body = content,
        )
    }
}

/** 统一主题化对话框（兼容自定义 confirmButton / dismissButton / text 插槽，同窗口 120Hz 渲染零卡顿）。 */
@Composable @UiComposable
fun GaliaisAlertDialog(
    title: String,
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    titleColor: Color? = null,
    scrollable: Boolean = true,
    text: @Composable () -> Unit,
) {
    GaliaisModalHostDispatch(onDismissRequest = onDismissRequest) { _ ->
        GaliaisModalCard(
            title = title,
            titleColor = titleColor ?: G.ink,
            scrollable = scrollable,
            confirmButton = confirmButton,
            dismissButton = dismissButton,
        ) {
            text()
        }
    }
}

/** 统一二次确认弹窗（区分危险红色与中性强调色，短文案免 ScrollState 开销）。 */
@Composable @UiComposable
fun GaliaisConfirmDialog(
    title: String,
    message: String,
    confirmText: String,
    danger: Boolean = false,
    confirmEnabled: Boolean = true,
    dismissText: String? = "取消",
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    GaliaisAlertDialog(
        title = title,
        onDismissRequest = onDismiss,
        confirmText = confirmText,
        onConfirm = onConfirm,
        confirmEnabled = confirmEnabled,
        danger = danger,
        dismissText = dismissText,
        scrollable = message.length > 260,
    ) {
        Text(message, style = SolTheme.typography.bodyMedium, color = G.inkMuted)
    }
}

/** 统一空态占位卡片（默认居中大卡，compact=true 为图标锚定的紧凑行内轻卡）。 */
@Composable
fun EmptyStateView(
    icon: ImageVector,
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    compact: Boolean = false,
    actionIcon: ImageVector? = null,
) {
    if (compact) {
        CrispCard(modifier = modifier, padding = PaddingValues(horizontal = 14.dp, vertical = 14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(D.shape(10.dp))
                        .background(G.surfaceSubtle)
                        .border(0.65.dp, G.border.copy(alpha = 0.78f), D.shape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    SolIcon(icon, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(18.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(title, style = SolTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink)
                    if (description.isNotBlank()) {
                        Text(description, style = SolTheme.typography.labelSmall, color = G.inkMuted)
                    }
                }
                if (!actionLabel.isNullOrBlank() && onAction != null) {
                    CompactActionButton(text = actionLabel, tonal = true, onClick = onAction, icon = actionIcon)
                }
            }
        }
        return
    }
    CrispCard(modifier = modifier, padding = PaddingValues(horizontal = 20.dp, vertical = 28.dp)) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(D.shape(12.dp))
                    .background(G.surfaceSubtle)
                    .border(0.65.dp, G.border.copy(alpha = 0.78f), D.shape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                SolIcon(icon, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(22.dp))
            }
            Text(title, style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink, textAlign = TextAlign.Center)
            Text(description, style = SolTheme.typography.bodySmall, color = G.inkMuted, textAlign = TextAlign.Center)
            if (!actionLabel.isNullOrBlank() && onAction != null) {
                Spacer(Modifier.height(4.dp))
                PrimaryPillButton(actionLabel, onClick = onAction, icon = actionIcon)
            }
        }
    }
}

/**
 * 等待页面推入转场（默认 280ms）结束后再触发重型后台 RPC，防止首帧与 NavHost 滑入动画抢占主线程造成掉帧。
 */
@Composable
internal fun rememberNavTransitionSettled(key: Any? = Unit, delayMs: Long = 280L): Boolean {
    val reducedMotion = LocalReducedMotion.current
    var settled by remember(key) { mutableStateOf(reducedMotion || delayMs <= 0L) }
    LaunchedEffect(key, reducedMotion) {
        if (reducedMotion || delayMs <= 0L) {
            settled = true
        } else {
            kotlinx.coroutines.delay(delayMs)
            settled = true
        }
    }
    return settled
}

/** Keep the state of visited pages and animate in the visual order of the tab strip. */
@Composable
fun <T : Any> KeepAliveTabHost(
    activeTab: T,
    modifier: Modifier = Modifier,
    validTabs: Set<T>? = null,
    tabOrder: List<T>? = null,
    content: @Composable (T) -> Unit,
) {
    RetainedTabs(activeTab, tabPosition(activeTab, tabOrder), modifier, validTabs ?: tabOrder?.toSet(), content = content)
}

@Composable
private fun <T : Any> RetainedTabs(
    activeTab: T,
    index: Int,
    modifier: Modifier,
    validTabs: Set<T>?,
    previous: T? = null,
    preview: BackPreview? = null,
    content: @Composable (T) -> Unit,
) {
    val visited = remember { linkedSetOf<T>() }
    val pages = visited.filterTo(mutableListOf()) { validTabs == null || it in validTabs }
    if (activeTab !in pages) pages.add(activeTab)
    SideEffect {
        if (validTabs != null) visited.retainAll(validTabs)
        visited.add(activeTab)
    }
    if (preview != null && previous != null && previous !in pages) pages.add(previous)
    val change = rememberTabChange(activeTab, index, previewing = preview != null, validTabs = validTabs, keepInterrupted = true)
    PageLayers(pages, activeTab, modifier, previous, preview, change, content = content)
}

@Composable
fun KeepAliveTabHost(
    activeTab: Int,
    tabCount: Int,
    modifier: Modifier = Modifier,
    onBackToHome: (() -> Unit)? = null,
    content: @Composable (Int) -> Unit,
) {
    val count = tabCount.coerceAtLeast(1)
    val active = activeTab.coerceIn(0, count - 1)
    val valid = remember(count) { (0 until count).toSet() }
    val preview = rememberBackPreview(active, active != 0 && onBackToHome != null && LocalPageAnimationsActive.current) {
        onBackToHome?.invoke()
    }
    RetainedTabs(active, active, modifier, valid, previous = 0, preview = preview, content = content)
}

/** Short-lived form pages use the same motion and release the old composition on completion. */
@Composable
fun <T : Any> AnimatedTabContent(
    targetState: T,
    modifier: Modifier = Modifier,
    tabOrder: List<T>? = null,
    contentAlignment: Alignment = Alignment.TopStart,
    animateSize: Boolean = true,
    label: String = "animatedTabContent",
    content: @Composable (T) -> Unit,
) {
    val change = rememberTabChange(targetState, tabPosition(targetState, tabOrder), keepInterrupted = true, label = label)
    val pages = if (change == null) listOf(targetState) else listOfNotNull(change.trailing?.tab, change.outgoing, targetState)
    val resized = if (animateSize && !LocalReducedMotion.current) {
        modifier.animateContentSize(tween(SolMotionTokens.TAB_CONTENT_MS, easing = GaliaisMotion.NavEasing))
    } else modifier
    PageLayers(pages, targetState, resized, change = change) { page ->
        Box(contentAlignment = contentAlignment) { content(page) }
    }
}

/** 全站共享线程安全时间格式化池：彻底消除列表滚动/高频重组中反复分配 SimpleDateFormat 带来的 GC 抖动。 */
object UiTimeFormat {
    private val dateIso = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd", Locale.US) }
    private val monthDayTime = ThreadLocal.withInitial { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    private val monthDayTimeSec = ThreadLocal.withInitial { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }
    private val timeSec = ThreadLocal.withInitial { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    private val fullDateTime = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }

    fun formatDateIso(millis: Long): String = dateIso.get()!!.format(Date(millis))
    fun parseDateIso(day: String): Date? = runCatching { dateIso.get()!!.parse(day) }.getOrNull()
    fun formatMonthDayTime(millis: Long): String = monthDayTime.get()!!.format(Date(millis))
    fun formatMonthDayTimeSec(millis: Long): String = monthDayTimeSec.get()!!.format(Date(millis))
    fun formatTimeSec(millis: Long): String = timeSec.get()!!.format(Date(millis))
    fun formatFullDateTime(millis: Long): String = fullDateTime.get()!!.format(Date(millis))
}

/** 全站统一下拉选择字段（替代 4 种风格分裂的选择框）。 */
@Composable
fun PickerField(
    label: String,
    value: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "点击选择",
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (label.isNotBlank()) {
            Text(label, style = SolTheme.typography.labelMedium, color = G.inkMuted, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
        }
        Surface(
            onClick = onClick,
            enabled = enabled,
            shape = D.fieldShape,
            color = if (enabled) G.surface else G.surfaceSubtle.copy(alpha = 0.62f),
            border = BorderStroke(D.borderWidth, G.borderStrong.copy(alpha = if (enabled) 0.65f else 0.40f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = SolControlSpec.InputMinHeight).padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (icon != null) SolIcon(icon, null, Modifier.size(17.dp), tint = if (enabled) G.accent else G.inkSubtle)
                Text(
                    text = value.ifBlank { placeholder },
                    style = SolTheme.typography.bodyMedium,
                    color = if (value.isNotBlank()) G.ink else G.inkSubtle,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                SolIcon(GaliaisIcons.ChevronDown, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(16.dp))
            }
        }
    }
}
