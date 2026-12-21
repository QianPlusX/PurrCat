package com.galiais.agent.ui

import com.galiais.agent.ui.ds.planScrollableTabWidths
import com.galiais.agent.ui.ds.solScrollableTabEdgeFade
import com.galiais.agent.ui.ds.drawSolTabPillIndicator
import com.galiais.agent.ui.ds.SolVariableTabGeometry
import com.galiais.agent.ui.ds.rememberTabScroll
import com.galiais.agent.ui.ds.rememberTabIndicator
import com.galiais.agent.ui.ds.SolLayoutSpec
import com.galiais.agent.ui.ds.SolSpacing
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.UiComposable
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.password
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.ui.ds.SolAnimatedSingleLineText
import com.galiais.agent.ui.ds.SolBadgeLabel
import com.galiais.agent.ui.ds.SolButtonLayout
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolCheckbox
import com.galiais.agent.ui.ds.SolCheckboxVisual
import com.galiais.agent.ui.ds.SolChip
import com.galiais.agent.ui.ds.SolChipStyle
import com.galiais.agent.ui.ds.SolControlSpec
import com.galiais.agent.ui.ds.SolLabeledButton
import com.galiais.agent.ui.ds.SolLinearProgress
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.ds.SolPageFrame
import com.galiais.agent.ui.ds.SolProgressArc
import com.galiais.agent.ui.ds.SolRadio
import com.galiais.agent.ui.ds.SolRadioVisual
import com.galiais.agent.ui.ds.SolSearchField
import com.galiais.agent.ui.ds.SolSettingsLink
import com.galiais.agent.ui.ds.SolSettingsToggle
import com.galiais.agent.ui.ds.SolSlider
import com.galiais.agent.ui.ds.SolSurface
import com.galiais.agent.ui.ds.SolSwitch
import com.galiais.agent.ui.ds.SolSwitchVisual
import com.galiais.agent.ui.ds.SolTagAction
import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.ui.ds.computeSlidingIndicatorBoundsPx
import com.galiais.agent.ui.ds.computeVariableSlidingIndicatorBoundsPx
import com.galiais.agent.ui.ds.resolveSolPopoverSurfaceTokens
import com.galiais.agent.ui.ds.resolveSolSegmentedTokens
import com.galiais.agent.ui.ds.solAnimatedSurface
import com.galiais.agent.ui.ds.solFieldIdleFill
import com.galiais.agent.ui.ds.solPressScale
import kotlin.math.roundToInt

internal data class PopoverVerticalPlacement(val y: Int, val maxHeight: Int, val placeAbove: Boolean = false)

/** Share the same anchor-side budget between popup measurement and placement. */
internal fun popoverVerticalPlacement(
    anchorBounds: IntRect,
    windowHeight: Int,
    popupHeight: Int,
    maxHeight: Int,
    preferAbove: Boolean,
    marginPx: Int,
    gapPx: Int,
    topInsetPx: Int = 0,
): PopoverVerticalPlacement {
    val windowBottom = windowHeight.coerceAtLeast(0)
    val top = (topInsetPx + marginPx).coerceIn(0, windowBottom)
    val bottom = (windowBottom - marginPx).coerceIn(top, windowBottom)
    val availableHeight = bottom - top
    val above = (anchorBounds.top - gapPx - top).coerceIn(0, availableHeight)
    val below = (bottom - anchorBounds.bottom - gapPx).coerceIn(0, availableHeight)
    val heightLimit = maxHeight.coerceAtLeast(0)
    val desiredHeight = if (heightLimit == 0) 0 else popupHeight.coerceIn(1, heightLimit)
    val placeAbove = when {
        preferAbove && above >= desiredHeight -> true
        !preferAbove && below >= desiredHeight -> false
        above >= desiredHeight -> true
        below >= desiredHeight -> false
        above == below -> preferAbove
        else -> above > below
    }
    val chosenSide = if (placeAbove) above else below
    val effectiveSide = if (chosenSide > 0) chosenSide else availableHeight
    val budget = minOf(heightLimit, effectiveSide)
    // Keep the current measurement visible while a smaller budget triggers remeasurement.
    val height = popupHeight.coerceIn(0, availableHeight)
    val desiredY = if (placeAbove) anchorBounds.top - gapPx - height else anchorBounds.bottom + gapPx
    return PopoverVerticalPlacement(
        y = desiredY.coerceIn(top, (bottom - height).coerceAtLeast(top)),
        maxHeight = budget,
        placeAbove = placeAbove,
    )
}

internal fun computePopoverSideBudget(
    anchorBounds: IntRect,
    windowHeight: Int,
    maxHeight: Int,
    marginPx: Int,
    gapPx: Int,
    topInsetPx: Int = 0,
): Int {
    val windowBottom = windowHeight.coerceAtLeast(0)
    val top = (topInsetPx + marginPx).coerceIn(0, windowBottom)
    val bottom = (windowBottom - marginPx).coerceIn(top, windowBottom)
    val availableHeight = bottom - top
    val above = (anchorBounds.top - gapPx - top).coerceIn(0, availableHeight)
    val below = (bottom - anchorBounds.bottom - gapPx).coerceIn(0, availableHeight)
    val largerSide = maxOf(above, below)
    val effectiveSide = if (largerSide > 0) largerSide else availableHeight
    return minOf(maxHeight.coerceAtLeast(0), effectiveSide)
}

private class PopoverAnchorHolder {
    var parentCoords: LayoutCoordinates? = null
    var lastWindowRect: IntRect? = null
}

private class InWindowPopoverEntry(
    val id: Any,
    val anchorHolder: PopoverAnchorHolder,
    preferAbove: Boolean,
    alignEnd: Boolean,
    matchAnchorWidth: Boolean,
    shrinkWrapWidth: Boolean,
    minWidth: Dp,
    maxWidth: Dp,
    contentPadding: PaddingValues,
    maxHeight: Dp?,
    scrollContent: Boolean,
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    var preferAbove by mutableStateOf(preferAbove)
    var alignEnd by mutableStateOf(alignEnd)
    var matchAnchorWidth by mutableStateOf(matchAnchorWidth)
    var shrinkWrapWidth by mutableStateOf(shrinkWrapWidth)
    var minWidth by mutableStateOf(minWidth)
    var maxWidth by mutableStateOf(maxWidth)
    var contentPadding by mutableStateOf(contentPadding)
    var maxHeight by mutableStateOf(maxHeight)
    var scrollContent by mutableStateOf(scrollContent)
    var onDismissRequest by mutableStateOf(onDismissRequest)
    var content by mutableStateOf(content)
    var layoutTick by mutableIntStateOf(0)
}

@Stable
private class InWindowPopoverHostState(val windowView: android.view.View) {
    val entries = mutableStateListOf<InWindowPopoverEntry>()
    var hostCoords: LayoutCoordinates? = null
    var lastHostSize: IntSize = IntSize.Zero
    var hostLayoutTick by mutableIntStateOf(0)

    fun upsert(entry: InWindowPopoverEntry) {
        if (entries.none { it === entry }) entries.add(entry)
    }

    fun remove(entry: InWindowPopoverEntry) {
        entries.remove(entry)
    }
}

private val LocalInWindowPopoverHost = compositionLocalOf<InWindowPopoverHostState?> { null }

/**
 * 同窗口浮层宿主：将锚点悬浮菜单直接渲染在当前 Activity 窗口顶层，
 * 避免独立 focusable PopupWindow 抢占窗口焦点导致软键盘瞬间收起与底部栏跳动割裂。
 */
@Composable
fun InWindowPopoverHost(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val view = LocalView.current
    val parentModalHost = LocalInWindowModalHost.current
    val host = remember(view) { InWindowPopoverHostState(view) }
    val modalHost = remember(view, parentModalHost) { InWindowModalHostState(view, parent = parentModalHost) }
    CompositionLocalProvider(
        LocalInWindowPopoverHost provides host,
        LocalInWindowModalHost provides modalHost,
    ) {
        Box(
            modifier = modifier.onGloballyPositioned { coords ->
                host.hostCoords = coords
                if (host.entries.isNotEmpty() && coords.size != host.lastHostSize) {
                    host.lastHostSize = coords.size
                    host.hostLayoutTick++
                }
            },
        ) {
            content()
            if (host.entries.isNotEmpty()) {
                val topEntry = host.entries.last()
                val topIndex = host.entries.lastIndex
                BackHandler(enabled = modalHost.entries.isEmpty()) { topEntry.onDismissRequest() }
                host.entries.forEachIndexed { idx, entry ->
                    key(entry.id) {
                        InWindowAnchoredPopoverLayer(
                            host = host,
                            entry = entry,
                            stackDepth = (topIndex - idx).coerceAtLeast(0),
                        )
                    }
                }
            }
            InWindowModalOverlay(modalHost)
        }
    }
}

private class PopoverMotionPlacement(
    var pivotX: Float,
    var placeAbove: Boolean,
)

@Composable
private fun InWindowAnchoredPopoverLayer(
    host: InWindowPopoverHostState,
    entry: InWindowPopoverEntry,
    stackDepth: Int = 0,
) {
    val density = LocalDensity.current
    val gapPx = with(density) { 6.dp.roundToPx() }
    val marginPx = with(density) { 12.dp.roundToPx() }
    val rightSnapThresholdPx = with(density) { 76.dp.roundToPx() }
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val requestedMaxHeight = (entry.maxHeight ?: (screenHeight * 0.62f).coerceIn(180.dp, 460.dp)).coerceAtLeast(0.dp)
    val requestedMaxHeightPx = with(density) { requestedMaxHeight.roundToPx() }
    val topInsetPx = WindowInsets.safeDrawing.getTop(density)
    val bottomInsetPx = maxOf(WindowInsets.safeDrawing.getBottom(density), WindowInsets.ime.getBottom(density))
    val reducedMotion = LocalReducedMotion.current
    val popProgress = remember(entry.id) { androidx.compose.animation.core.Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(entry.id, reducedMotion) {
        if (reducedMotion) popProgress.snapTo(1f)
        else popProgress.animateTo(1f, tween(durationMillis = SolMotionTokens.MICRO_MS, easing = GaliaisMotion.SnappyEaseOut))
    }
    val liftMagnitudePx = with(density) { 6.dp.toPx() }
    val motionPlacement = remember(entry.id) {
        PopoverMotionPlacement(
            pivotX = when {
                entry.matchAnchorWidth -> 0.5f
                entry.alignEnd -> 0.88f
                else -> 0.12f
            },
            placeAbove = entry.preferAbove,
        )
    }

    Box(Modifier.fillMaxSize()) {
        // 透明点击屏障（规范：锚定轻浮层绝不施加全屏灰罩，仅拦截外部点击且不夺走输入框焦点）。
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(entry.id) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        entry.onDismissRequest()
                    }
                },
        )
        Layout(
            modifier = Modifier.fillMaxSize(),
            content = {
                Box(
                    modifier = Modifier
                        .popupMenuStackDepth(stackDepth)
                        .graphicsLayer {
                            val p = popProgress.value
                            val placeAbove = motionPlacement.placeAbove
                            alpha = p
                            val s = 0.94f + 0.06f * p
                            scaleX = s
                            scaleY = s
                            translationY = (if (placeAbove) liftMagnitudePx else -liftMagnitudePx) * (1f - p)
                            transformOrigin = androidx.compose.ui.graphics.TransformOrigin(
                                pivotFractionX = motionPlacement.pivotX,
                                pivotFractionY = if (placeAbove) 1f else 0f,
                            )
                        }
                        .pointerInput(entry.id) {
                            // 阻断浮层内部空白区域向后方透明屏障冒泡，同时不消费事件，内部点击与滚动完全正常。
                            awaitEachGesture {
                                awaitFirstDown(requireUnconsumed = false)
                            }
                        },
                ) {
                    GaliaisAnchoredPopoverSurface(
                        minWidth = entry.minWidth,
                        maxWidth = entry.maxWidth,
                        matchAnchorWidth = entry.matchAnchorWidth,
                        shrinkWrapWidth = entry.shrinkWrapWidth,
                        contentPadding = entry.contentPadding,
                        maxScrollHeight = null,
                        inPopupWindow = false,
                        scrollContent = entry.scrollContent,
                        content = entry.content,
                    )
                }
            },
        ) { measurables, constraints ->
            // 读取布局版本以响应 IME 动画或窗口尺寸变化，仅触发布局重算不触发重组。
            entry.layoutTick
            host.hostLayoutTick
            val hostCoords = host.hostCoords
            val anchorCoords = entry.anchorHolder.parentCoords
            val windowWidth = constraints.maxWidth
            val windowHeight = constraints.maxHeight
            if (hostCoords == null || !hostCoords.isAttached || anchorCoords == null || !anchorCoords.isAttached ||
                windowWidth <= 0 || windowHeight <= 0
            ) {
                return@Layout layout(windowWidth.coerceAtLeast(0), windowHeight.coerceAtLeast(0)) {}
            }
            val box = hostCoords.localBoundingBoxOf(anchorCoords, clipBounds = false)
            val anchorBounds = IntRect(
                left = box.left.roundToInt(),
                top = box.top.roundToInt(),
                right = box.right.roundToInt(),
                bottom = box.bottom.roundToInt(),
            )
            val visibleBottomPx = (windowHeight - bottomInsetPx).coerceAtLeast(0)
            val effectiveWindowHeight = minOf(windowHeight, visibleBottomPx)
            val sideBudget = computePopoverSideBudget(
                anchorBounds = anchorBounds,
                windowHeight = effectiveWindowHeight,
                maxHeight = requestedMaxHeightPx,
                marginPx = marginPx,
                gapPx = gapPx,
                topInsetPx = topInsetPx,
            ).coerceAtLeast(1)
            val maxW = (windowWidth - 2 * marginPx).coerceAtLeast(1)
            val minW = with(density) { entry.minWidth.roundToPx() }.coerceIn(0, maxW)
            val matchedW = anchorBounds.width.coerceIn(minW, maxW)
            val measureConstraints = if (entry.matchAnchorWidth && anchorBounds.width > 0) {
                constraints.copy(minWidth = matchedW, maxWidth = matchedW, minHeight = 0, maxHeight = sideBudget)
            } else {
                constraints.copy(minWidth = 0, maxWidth = maxW, minHeight = 0, maxHeight = sideBudget)
            }
            val placeable = measurables.first().measure(measureConstraints)
            val autoAlignEnd = !entry.matchAnchorWidth && !entry.alignEnd &&
                anchorBounds.width < (windowWidth * 0.45f).roundToInt() &&
                ((anchorBounds.left + anchorBounds.right) / 2) > (windowWidth / 2)
            val effectiveAlignEnd = entry.alignEnd || autoAlignEnd
            val targetPivot = when {
                entry.matchAnchorWidth -> 0.5f
                effectiveAlignEnd -> 0.88f
                else -> 0.12f
            }
            motionPlacement.pivotX = targetPivot
            val snapToRightEdge = effectiveAlignEnd &&
                placeable.width >= (windowWidth * 0.65f).roundToInt() &&
                (windowWidth - anchorBounds.right) <= rightSnapThresholdPx
            val desiredX = when {
                entry.matchAnchorWidth -> anchorBounds.left
                snapToRightEdge -> windowWidth - placeable.width - marginPx
                effectiveAlignEnd -> anchorBounds.right - placeable.width
                else -> anchorBounds.left
            }
            val maxX = (windowWidth - placeable.width - marginPx).coerceAtLeast(marginPx)
            val x = desiredX.coerceIn(marginPx, maxX)
            val placement = popoverVerticalPlacement(
                anchorBounds = anchorBounds,
                windowHeight = effectiveWindowHeight,
                popupHeight = placeable.height,
                maxHeight = requestedMaxHeightPx,
                preferAbove = entry.preferAbove,
                marginPx = marginPx,
                gapPx = gapPx,
                topInsetPx = topInsetPx,
            )
            motionPlacement.placeAbove = placement.placeAbove
            layout(windowWidth, windowHeight) {
                placeable.placeRelative(x, placement.y)
            }
        }
    }
}

@Composable
private fun GaliaisAnchoredPopoverSurface(
    minWidth: Dp,
    maxWidth: Dp,
    matchAnchorWidth: Boolean = false,
    shrinkWrapWidth: Boolean = false,
    contentPadding: PaddingValues,
    maxScrollHeight: Dp?,
    inPopupWindow: Boolean,
    scrollContent: Boolean,
    content: @Composable ColumnScope.() -> Unit,
) {
    val g = G
    val d = D
    val isHardware = d.cardStyle == "hardware_tactile"
    val tokens = resolveSolPopoverSurfaceTokens(g)

    val widthMod = if (matchAnchorWidth && !inPopupWindow) {
        Modifier.fillMaxWidth()
    } else {
        Modifier.widthIn(min = minWidth, max = maxWidth)
    }
    val outerMod = Modifier
        .then(if (inPopupWindow) Modifier.padding(horizontal = 4.dp, vertical = 4.dp) else Modifier)
        .then(widthMod)
        .analyticalGlassShadow(
            cornerRadius = d.popupRadius,
            blurRadius = 14.dp,
            offsetY = 4.dp,
            color = tokens.shadowColor,
            enabled = !inPopupWindow && !isHardware,
        )

    Surface(
        modifier = outerMod,
        shape = d.popupShape,
        color = tokens.background,
        border = BorderStroke(
            if (isHardware) 1.15.dp else 0.8.dp,
            tokens.border,
        ),
        shadowElevation = if (inPopupWindow) (if (isHardware) 2.dp else 8.dp) else 0.dp,
    ) {
        CompositionLocalProvider(LocalFlatCardContext provides true) {
            Box(
                modifier = Modifier
                    .then(if (maxScrollHeight != null) Modifier.heightIn(max = maxScrollHeight) else Modifier)
                    .then(if (scrollContent) Modifier.verticalScroll(rememberScrollState()) else Modifier),
                propagateMinConstraints = true,
            ) {
                Column(
                    modifier = Modifier
                        .then(
                            when {
                                matchAnchorWidth && !inPopupWindow -> Modifier.fillMaxWidth()
                                shrinkWrapWidth -> Modifier.width(IntrinsicSize.Max)
                                else -> Modifier.fillMaxWidth()
                            },
                        )
                        .padding(contentPadding),
                    verticalArrangement = Arrangement.spacedBy(SolControlSpec.MenuItemGap),
                    content = content,
                )
            }
        }
    }
}

/**
 * 紧贴锚点的主题悬浮卡（用于聊天底部 `+`、权限、模型切换与上下文用量浮窗）：
 * 优先挂载到同窗口 [InWindowPopoverHost]（切换模型/权限时不关闭软键盘、不跳动），
 * 在独立 Dialog/BottomSheet 窗口内自动回退到原生 `Popup`。
 */
@Composable
fun GaliaisAnchoredPopover(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    preferAbove: Boolean = true,
    alignEnd: Boolean = false,
    matchAnchorWidth: Boolean = false,
    shrinkWrapWidth: Boolean = false,
    minWidth: Dp = SolControlSpec.MenuMinWidth,
    maxWidth: Dp = 304.dp,
    contentPadding: PaddingValues = PaddingValues(SolControlSpec.MenuContainerPadding),
    maxHeight: Dp? = null,
    scrollContent: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val host = LocalInWindowPopoverHost.current
    val currentView = LocalView.current
    val useInWindow = host != null && host.windowView === currentView
    if (useInWindow) {
        val anchorHolder = remember { PopoverAnchorHolder() }
        val expandedState = rememberUpdatedState(expanded)
        val entry = remember {
            InWindowPopoverEntry(
                id = Any(),
                anchorHolder = anchorHolder,
                preferAbove = preferAbove,
                alignEnd = alignEnd,
                matchAnchorWidth = matchAnchorWidth,
                shrinkWrapWidth = shrinkWrapWidth,
                minWidth = minWidth,
                maxWidth = maxWidth,
                contentPadding = contentPadding,
                maxHeight = maxHeight,
                scrollContent = scrollContent,
                onDismissRequest = onDismissRequest,
                content = content,
            )
        }
        Spacer(
            Modifier
                .size(0.dp)
                .onGloballyPositioned { coords ->
                    val parent = coords.parentLayoutCoordinates
                    anchorHolder.parentCoords = parent
                    if (expandedState.value && parent != null && parent.isAttached) {
                        val rootBox = host.hostCoords?.takeIf { it.isAttached }?.localBoundingBoxOf(parent, clipBounds = false)
                        val rect = rootBox?.let {
                            IntRect(it.left.roundToInt(), it.top.roundToInt(), it.right.roundToInt(), it.bottom.roundToInt())
                        }
                        if (rect != anchorHolder.lastWindowRect) {
                            anchorHolder.lastWindowRect = rect
                            entry.layoutTick++
                        }
                    }
                },
        )
        if (expanded) {
            SideEffect {
                entry.preferAbove = preferAbove
                entry.alignEnd = alignEnd
                entry.matchAnchorWidth = matchAnchorWidth
                entry.shrinkWrapWidth = shrinkWrapWidth
                entry.minWidth = minWidth
                entry.maxWidth = maxWidth
                entry.contentPadding = contentPadding
                entry.maxHeight = maxHeight
                entry.scrollContent = scrollContent
                entry.onDismissRequest = onDismissRequest
                entry.content = content
            }
            DisposableEffect(host, entry) {
                host.upsert(entry)
                onDispose { host.remove(entry) }
            }
        }
        return
    }
    var fallbackAnchorWidthPx by remember { mutableIntStateOf(0) }
    Spacer(
        Modifier
            .size(0.dp)
            .onGloballyPositioned { coords ->
                val w = coords.parentLayoutCoordinates?.size?.width ?: 0
                if (w > 0 && w != fallbackAnchorWidthPx) fallbackAnchorWidthPx = w
            },
    )
    if (!expanded) return
    val density = LocalDensity.current
    val gapPx = with(density) { 6.dp.roundToPx() }
    val marginPx = with(density) { 12.dp.roundToPx() }
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val screenWidth = LocalConfiguration.current.screenWidthDp.dp
    val requestedMaxHeight = (maxHeight ?: (screenHeight * 0.62f).coerceIn(180.dp, 460.dp)).coerceAtLeast(0.dp)
    val requestedMaxHeightPx = with(density) { requestedMaxHeight.roundToPx() }
    val windowHeightPx = LocalWindowInfo.current.containerSize.height.takeIf { it > 0 }
        ?: with(density) { screenHeight.roundToPx() }
    val topInsetPx = WindowInsets.safeDrawing.getTop(density)
    val bottomInsetPx = maxOf(WindowInsets.safeDrawing.getBottom(density), WindowInsets.ime.getBottom(density))
    val visibleBottomPx = (windowHeightPx - bottomInsetPx).coerceAtLeast(0)
    val heightBudgetPx = remember(preferAbove, requestedMaxHeightPx, visibleBottomPx, topInsetPx, marginPx) {
        mutableIntStateOf(minOf(requestedMaxHeightPx, (visibleBottomPx - topInsetPx - 2 * marginPx).coerceAtLeast(0)))
    }
    val provider = remember(preferAbove, alignEnd, matchAnchorWidth, gapPx, marginPx, requestedMaxHeightPx, visibleBottomPx, topInsetPx, heightBudgetPx) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect,
                windowSize: IntSize,
                layoutDirection: LayoutDirection,
                popupContentSize: IntSize,
            ): IntOffset {
                val autoEnd = !matchAnchorWidth && !alignEnd &&
                    anchorBounds.width < (windowSize.width * 0.45f).roundToInt() &&
                    ((anchorBounds.left + anchorBounds.right) / 2) > (windowSize.width / 2)
                val desiredX = when {
                    matchAnchorWidth -> anchorBounds.left
                    alignEnd || autoEnd -> anchorBounds.right - popupContentSize.width
                    else -> anchorBounds.left
                }
                val maxX = (windowSize.width - popupContentSize.width - marginPx).coerceAtLeast(marginPx)
                val x = desiredX.coerceIn(marginPx, maxX)
                val placement = popoverVerticalPlacement(
                    anchorBounds = anchorBounds,
                    // Popup's visible frame may already exclude the IME: intersect, never subtract twice.
                    windowHeight = minOf(windowSize.height, visibleBottomPx),
                    popupHeight = popupContentSize.height,
                    maxHeight = requestedMaxHeightPx,
                    preferAbove = preferAbove,
                    marginPx = marginPx,
                    gapPx = gapPx,
                    topInsetPx = topInsetPx,
                )
                if (heightBudgetPx.intValue != placement.maxHeight) {
                    heightBudgetPx.intValue = placement.maxHeight
                }
                return IntOffset(x, placement.y)
            }
        }
    }
    Popup(
        popupPositionProvider = provider,
        onDismissRequest = onDismissRequest,
        properties = PopupProperties(focusable = true),
    ) {
        val resolvedMaxHeight = with(density) { heightBudgetPx.intValue.toDp() }
        val maxScreenPopupWidth = (screenWidth - 32.dp).coerceAtLeast(1.dp)
        val minScreenPopupWidth = minWidth.coerceAtMost(maxScreenPopupWidth)
        val matchedDp = if (matchAnchorWidth && fallbackAnchorWidthPx > 0) {
            with(density) { fallbackAnchorWidthPx.toDp() }.coerceIn(minScreenPopupWidth, maxScreenPopupWidth)
        } else null
        GaliaisAnchoredPopoverSurface(
            minWidth = matchedDp ?: minScreenPopupWidth,
            maxWidth = matchedDp ?: maxWidth.coerceIn(minScreenPopupWidth, maxScreenPopupWidth),
            matchAnchorWidth = false,
            shrinkWrapWidth = shrinkWrapWidth && matchedDp == null,
            contentPadding = contentPadding,
            maxScrollHeight = (resolvedMaxHeight - 8.dp).coerceAtLeast(1.dp),
            inPopupWindow = true,
            scrollContent = scrollContent,
            content = content,
        )
    }
}

/** 统一规范悬浮菜单项：同心圆角（`D.menuRowShape`）、固定 18dp 图标对齐槽、按压态柔和底色与触觉反馈。 */
@Composable @UiComposable
fun GaliaisMenuRow(
    title: String,
    onClick: () -> Unit,
    subtitle: String? = null,
    icon: ImageVector? = null,
    selected: Boolean = false,
    danger: Boolean = false,
    tintOverride: Color = Color.Unspecified,
    enabled: Boolean = true,
    trailing: @Composable (() -> Unit)? = null,
) {
    val g = G
    val d = D
    val haptics = rememberGaliaisHaptics()
    val reducedMotion = LocalReducedMotion.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val rowShape = d.menuRowShape
    val fg = when {
        !enabled -> g.inkSubtle
        tintOverride != Color.Unspecified -> tintOverride
        danger -> g.danger
        selected -> g.onAccentContainer
        else -> g.ink
    }
    val selectedBg = g.accentContainer.copy(alpha = if (g.dark) 0.48f else 0.68f)
    val pressedBg = if (danger) g.dangerTint.copy(alpha = if (g.dark) 0.65f else 0.72f) else g.surfaceSubtle.copy(alpha = if (g.dark) 0.80f else 0.88f)
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val bgState = animateColorAsState(
        targetValue = when {
            enabled && pressed -> pressedBg
            selected -> selectedBg
            else -> g.surfaceSubtle.copy(alpha = 0f)
        },
        animationSpec = tween(dur),
        label = "menuRowBg",
    )
    val borderState = animateColorAsState(
        targetValue = if (selected) g.accent.copy(alpha = if (g.dark) 0.34f else 0.24f) else g.accent.copy(alpha = 0f),
        animationSpec = tween(dur),
        label = "menuRowBorder",
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = SolControlSpec.MenuRowMinHeight)
            .solAnimatedSurface(shape = rowShape, backgroundColor = bgState, borderColor = borderState, borderWidth = 0.75.dp)
            .semantics { if (selected) this.selected = true }
            .clickable(
                enabled = enabled,
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = {
                    if (danger) haptics.reject() else haptics.clockTick()
                    onClick()
                },
            )
            .padding(horizontal = SolControlSpec.MenuRowHorizontalPadding, vertical = SolControlSpec.MenuRowVerticalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        if (icon != null) {
            Box(Modifier.size(SolControlSpec.MenuIconSlotSize), contentAlignment = Alignment.Center) {
                SolIcon(
                    icon,
                    contentDescription = null,
                    tint = if (tintOverride != Color.Unspecified || danger || selected) fg else g.inkMuted,
                    modifier = Modifier.size(SolControlSpec.MenuIconSize),
                )
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                title,
                style = SolTextRole.Body.style(),
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = fg,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    subtitle,
                    style = SolTheme.typography.labelSmall,
                    color = if (selected) fg else g.inkMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            trailing()
        } else if (selected) {
            SolIcon(GaliaisIcons.Check, contentDescription = null, tint = if (tintOverride != Color.Unspecified) fg else g.accent, modifier = Modifier.size(15.dp))
        }
    }
}
