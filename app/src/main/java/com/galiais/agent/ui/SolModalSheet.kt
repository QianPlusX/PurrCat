package com.galiais.agent.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.UiComposable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.galiais.agent.ui.ds.SolMotionTokens
import kotlinx.coroutines.launch

/** 支持拖动手柄、内容到顶下拉、轻点遮罩和系统返回的底部抽屉。 */
@Composable
@UiComposable
fun GaliaisSheet(
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val reducedMotion = LocalReducedMotion.current
    val latestOnDismiss by rememberUpdatedState(onDismissRequest)
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current

    val reveal = remember { Animatable(if (reducedMotion) 1f else 0f) }
    val dragOffsetPx = remember { Animatable(0f) }
    var sheetHeightPx by remember { mutableFloatStateOf(0f) }
    var dismissing by remember { mutableStateOf(false) }

    val enterMs = SolMotionTokens.resolveDuration(SolMotionTokens.NAV_MS, reducedMotion)
    val exitMs = SolMotionTokens.resolveDuration(SolMotionTokens.EXPAND_MS, reducedMotion)
    val dismissThresholdPx = with(density) { 88.dp.toPx() }
    val velocityThresholdPx = with(density) { 680.dp.toPx() }

    LaunchedEffect(Unit) {
        if (!reducedMotion) {
            reveal.animateTo(1f, tween(enterMs, easing = SolMotionTokens.EaseOut))
        } else {
            reveal.snapTo(1f)
        }
    }

    fun requestAnimatedDismiss() {
        if (dismissing) return
        dismissing = true
        if (reducedMotion) {
            latestOnDismiss()
            return
        }
        scope.launch {
            reveal.animateTo(0f, tween(exitMs, easing = SolMotionTokens.EaseExit))
            latestOnDismiss()
        }
    }

    fun settleDrag(velocityY: Float) {
        if (dismissing) return
        val currentOffset = dragOffsetPx.value
        val threshold = if (sheetHeightPx > 0f) minOf(dismissThresholdPx, sheetHeightPx * 0.28f) else dismissThresholdPx
        if (currentOffset > threshold || velocityY > velocityThresholdPx) {
            dismissing = true
            scope.launch {
                val target = if (sheetHeightPx > 0f) sheetHeightPx else currentOffset + dismissThresholdPx * 2f
                dragOffsetPx.animateTo(target, tween(exitMs, easing = SolMotionTokens.EaseExit))
                latestOnDismiss()
            }
        } else if (currentOffset > 0f) {
            scope.launch {
                dragOffsetPx.animateTo(0f, tween(SolMotionTokens.resolveDuration(SolMotionTokens.POPOVER_MS, reducedMotion), easing = SolMotionTokens.EaseOut))
            }
        }
    }

    val nestedScrollConnection = remember(dismissThresholdPx, velocityThresholdPx) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val cur = dragOffsetPx.value
                if (available.y < 0f && cur > 0f) {
                    val consumedY = maxOf(available.y, -cur)
                    scope.launch { dragOffsetPx.snapTo((cur + consumedY).coerceAtLeast(0f)) }
                    return Offset(0f, consumedY)
                }
                return Offset.Zero
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (available.y > 0f && source == NestedScrollSource.UserInput) {
                    scope.launch { dragOffsetPx.snapTo((dragOffsetPx.value + available.y).coerceAtLeast(0f)) }
                    return Offset(0f, available.y)
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (dragOffsetPx.value > 0f) {
                    settleDrag(available.y)
                    return available
                }
                return Velocity.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                if (dragOffsetPx.value > 0f) {
                    settleDrag(available.y)
                    return available
                }
                return Velocity.Zero
            }
        }
    }

    KeepHighRefreshWhile(reveal.isRunning || dragOffsetPx.isRunning)
    val sheetOrder = remember { nextModalLayerOrder() }

    Dialog(
        onDismissRequest = ::requestAnimatedDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        InWindowModalHost(
            layerOrder = sheetOrder,
            registerAsActiveDialog = !dismissing,
        ) {
        SyncTransparentModalDialogWindow()
        // 独立窗口弹窗登记到全局栈：后显示的弹窗必须完全盖住先显示的弹窗。
        val windowKey = remember {
            val key = Any()
            ModalWindowStack.push(key)
            key
        }
        DisposableEffect(windowKey) {
            onDispose { ModalWindowStack.pop(windowKey) }
        }
        val windowOnTop = ModalWindowStack.isTop(windowKey)
        val scrimMaxAlpha = if (G.dark) 0.56f else 0.34f
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        val dragFrac = if (sheetHeightPx > 0f) (1f - (dragOffsetPx.value / sheetHeightPx)).coerceIn(0f, 1f) else 1f
                        alpha = if (windowOnTop) (reveal.value * dragFrac).coerceIn(0f, 1f) else 0f
                    }
                    .background(Color.Black.copy(alpha = scrimMaxAlpha))
                    .pointerInput(windowOnTop) {
                        // 被后显示的弹窗覆盖时不再响应点击，避免误触关闭不可见窗口。
                        if (!windowOnTop) return@pointerInput
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            down.consume()
                            requestAnimatedDismiss()
                        }
                    },
            )
            Surface(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .onSizeChanged { sheetHeightPx = it.height.toFloat() }
                    .graphicsLayer {
                        val baseH = if (sheetHeightPx > 0f) sheetHeightPx else size.height
                        translationY = (1f - reveal.value) * baseH + dragOffsetPx.value
                        alpha = if (windowOnTop) 1f else 0f
                    }
                    .pointerInput(windowOnTop) {
                        // 被后显示的弹窗覆盖时不再吞事件，交由上层弹窗处理。
                        if (!windowOnTop) return@pointerInput
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                        }
                    },
                shape = D.sheetShape,
                color = G.surface,
                contentColor = G.ink,
            ) {
                CompositionLocalProvider(LocalFlatCardContext provides true) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .nestedScroll(nestedScrollConnection),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .draggable(
                                    orientation = Orientation.Vertical,
                                    state = rememberDraggableState { delta ->
                                        scope.launch {
                                            dragOffsetPx.snapTo((dragOffsetPx.value + delta).coerceAtLeast(0f))
                                        }
                                    },
                                    onDragStopped = { velocity -> settleDrag(velocity) },
                                )
                                .padding(top = 10.dp, bottom = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(34.dp)
                                    .height(4.dp)
                                    .clip(CircleShape)
                                    .background(G.borderStrong.copy(alpha = if (G.dark) 0.65f else 0.55f)),
                            )
                        }
                        content()
                    }
                }
            }
        }
    }
}
