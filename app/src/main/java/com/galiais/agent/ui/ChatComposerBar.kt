package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolSpacing
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import com.galiais.agent.ui.ds.SolProgressArc
import com.galiais.agent.ui.ds.normalizedSolProgress
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.QueuedSubmission
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.ui.ds.solPressScale
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val ComposerTapSpring = GaliaisMotion.BouncyPressSpring

/** 极简无框图标按钮（对标 ChatGPT App 底栏 `+` 与 `🛡`）：常态零底色零描边，仅按压/展开浮现轻柔柔光。 */
@Composable
internal fun ComposerBorderlessIconButton(
    icon: ImageVector,
    tint: Color,
    contentDescription: String,
    enabled: Boolean = true,
    expanded: Boolean = false,
    iconSize: Dp = 19.dp,
    rotationDegrees: Float = 0f,
    badgeDotColor: Color? = null,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberGaliaisHaptics()
    val reducedMotion = LocalReducedMotion.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val rot by animateFloatAsState(
        targetValue = rotationDegrees,
        animationSpec = tween(SolMotionTokens.resolveDuration(SolMotionTokens.POPOVER_MS, reducedMotion), easing = FastOutSlowInEasing),
        label = "composerIconRot",
    )
    val bg by animateColorAsState(
        targetValue = when {
            expanded -> G.surfaceSubtle.copy(alpha = if (G.dark) 0.85f else 0.92f)
            enabled && pressed -> G.surfaceSubtle.copy(alpha = if (G.dark) 0.65f else 0.78f)
            else -> G.surfaceSubtle.copy(alpha = 0f)
        },
        animationSpec = tween(SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)),
        label = "composerIconBg",
    )
    Box(
        modifier = modifier
            .size(40.dp)
            .solPressScale(interaction, enabled = enabled, pressedScale = 0.92f)
            .clip(CircleShape)
            .background(bg)
            .semantics { this.contentDescription = contentDescription }
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = {
                    haptics.segmentTick()
                    onClick()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        SolIcon(
            icon,
            contentDescription = null,
            tint = if (enabled) tint else G.inkSubtle.copy(alpha = 0.55f),
            modifier = Modifier
                .size(iconSize)
                .graphicsLayer { rotationZ = rot },
        )
        if (badgeDotColor != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 6.dp, end = 5.dp)
                    .size(5.5.dp)
                    .clip(CircleShape)
                    .background(badgeDotColor),
            )
        }
    }
}

/** 极简无框模型与推理档位文本触发器（对标 ChatGPT App `6.2 Sol 低`）：零胶囊零描边零箭头，纯排印层次。 */
@Composable
internal fun ComposerModelTextTrigger(
    modelLabel: String,
    effortLabel: String?,
    fastTierActive: Boolean,
    enabled: Boolean,
    expanded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberGaliaisHaptics()
    val reducedMotion = LocalReducedMotion.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = D.shape(10.dp)
    val bg by animateColorAsState(
        targetValue = when {
            expanded -> G.surfaceSubtle.copy(alpha = if (G.dark) 0.85f else 0.90f)
            enabled && pressed -> G.surfaceSubtle.copy(alpha = if (G.dark) 0.60f else 0.72f)
            else -> G.surfaceSubtle.copy(alpha = 0f)
        },
        animationSpec = tween(SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)),
        label = "composerModelTextBg",
    )
    val primaryFg = if (enabled) G.ink else G.inkSubtle
    val secondaryFg = if (enabled) G.inkMuted else G.inkSubtle
    Row(
        modifier = modifier
            .testTag("composer-model")
            .defaultMinSize(minHeight = 40.dp)
            .solPressScale(interaction, enabled = enabled, pressedScale = 0.97f)
            .semantics {
                contentDescription = listOfNotNull("模型 $modelLabel", effortLabel, "快速模式".takeIf { fastTierActive }).joinToString("，")
            }
            .clip(shape)
            .background(bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = {
                    haptics.segmentTick()
                    onClick()
                },
            )
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.5.dp),
    ) {
        val detailStyle = SpanStyle(color = secondaryFg, fontSize = SolTheme.typography.labelMedium.fontSize, fontWeight = FontWeight.Medium)
        val fastStyle = detailStyle.copy(color = G.warning)
        Text(
            buildAnnotatedString {
                append(modelLabel)
                if (!effortLabel.isNullOrBlank()) withStyle(detailStyle) { append(" · $effortLabel") }
                if (fastTierActive) withStyle(fastStyle) { append(" · 快速") }
            },
            style = SolTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            color = primaryFg,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 极简无框上下文进度环（常态零圆底零描边，与 `+` / `🛡` 等光学线宽，点击弹出完整用量与压缩卡片）。 */
@Composable
internal fun ComposerBorderlessContextRing(
    ratio: Float?,
    hasData: Boolean,
    expanded: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = rememberGaliaisHaptics()
    val reducedMotion = LocalReducedMotion.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val progress = normalizedSolProgress(ratio).takeIf { hasData }
    val bg by animateColorAsState(
        targetValue = when {
            expanded -> G.surfaceSubtle.copy(alpha = if (G.dark) 0.85f else 0.92f)
            pressed -> G.surfaceSubtle.copy(alpha = if (G.dark) 0.65f else 0.78f)
            else -> G.surfaceSubtle.copy(alpha = 0f)
        },
        animationSpec = tween(SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)),
        label = "composerRingBg",
    )
    val scale = if (pressed && !reducedMotion) 0.92f else 1f
    val track = G.borderStrong.copy(alpha = if (hasData) 0.56f else 0.42f)
    val arc = when {
        !hasData -> Color.Transparent
        progress != null && progress >= 0.85f -> G.danger
        progress != null && progress >= 0.65f -> G.warning
        else -> G.ink
    }
    val unknownTint = if (expanded) G.accent else G.inkMuted
    val desc = when {
        !hasData -> "尚无上下文用量数据"
        progress == null -> "已统计用量，上限未知"
        else -> "上下文用量 ${(progress * 100).toInt()}%"
    }
    Box(
        modifier = modifier
            .size(40.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(CircleShape)
            .background(bg)
            .semantics { contentDescription = desc }
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = {
                    haptics.clockTick()
                    onClick()
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        SolProgressArc(
            color = arc, progress = progress ?: 0f, size = 20.dp,
            strokeWidth = 2.dp, trackColor = track, decorative = true,
        )
        if (hasData && progress == null) {
            SolIcon(GaliaisIcons.ListCheck, contentDescription = null, tint = unknownTint, modifier = Modifier.size(10.dp))
        }
    }
}

internal const val COMPOSER_STOP_HOLD_DURATION_MS = 3_000L

internal enum class RunningHoldOutcome { PAUSE, STOP, CANCELLED }

/** 解析运行态单按钮手势结果：长按 ≥ 3 秒触发停止，短按松开触发暂停，拖离/取消则无动作。 */
internal fun resolveRunningButtonHoldOutcome(
    heldMs: Long,
    completedHold: Boolean,
    releasedInside: Boolean,
): RunningHoldOutcome = when {
    completedHold || heldMs >= COMPOSER_STOP_HOLD_DURATION_MS -> RunningHoldOutcome.STOP
    releasedInside -> RunningHoldOutcome.PAUSE
    else -> RunningHoldOutcome.CANCELLED
}

/** 唯一视觉焦点主按钮（对标 ChatGPT App）：空态隐藏省出留白，输入/运行（轻按暂停·长按3秒停止）/暂停（继续）/编辑态平滑切换。 */
@Composable
internal fun ComposerPrimaryActionSlot(
    visible: Boolean,
    isRunning: Boolean,
    isEditingMode: Boolean,
    canSend: Boolean,
    onSend: () -> Unit,
    onInterrupt: () -> Unit,
    modifier: Modifier = Modifier,
    isPaused: Boolean = false,
    onPause: (() -> Unit)? = null,
    onResume: (() -> Unit)? = null,
    onHoldStopProgress: ((Float) -> Unit)? = null,
) {
    val sizeDp = 40.dp
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = expandHorizontally(tween(150, easing = GaliaisMotion.SnappyEaseOut), expandFrom = Alignment.End) +
            fadeIn(tween(120, easing = GaliaisMotion.SnappyEaseOut)) +
            scaleIn(tween(150, easing = GaliaisMotion.SnappyEaseOut), initialScale = 0.80f),
        exit = shrinkHorizontally(tween(120, easing = GaliaisMotion.SnappyEaseExit), shrinkTowards = Alignment.End) +
            fadeOut(tween(90, easing = GaliaisMotion.SnappyEaseExit)) +
            scaleOut(tween(120, easing = GaliaisMotion.SnappyEaseExit), targetScale = 0.80f),
    ) {
        val slotMode = when {
            isRunning -> 1
            isEditingMode -> 2
            isPaused && !canSend && onResume != null -> 3
            else -> 0
        }
        AnimatedContent(
            targetState = slotMode,
            modifier = Modifier.padding(start = 2.dp).height(sizeDp),
            contentAlignment = Alignment.Center,
            transitionSpec = { (fadeIn(tween(120)) togetherWith fadeOut(tween(90))).using(null) },
            label = "composerPrimaryAction",
        ) { mode ->
            val haptics = rememberGaliaisHaptics()
            val reducedMotion = LocalReducedMotion.current
            val interaction = remember { MutableInteractionSource() }
            val pressed by interaction.collectIsPressedAsState()
            val clickableNow = mode == 1 || mode == 3 || canSend
            val scale by animateFloatAsState(
                targetValue = if (clickableNow && pressed && !reducedMotion) 0.92f else 1f,
                animationSpec = if (reducedMotion) tween(0) else ComposerTapSpring,
                label = "composerActionScale",
            )
            val buttonShape = if (D.cardStyle == "hardware_tactile" || D.buttonStyle == "chamfer_tactile") {
                RoundedCornerShape(8.dp)
            } else {
                CircleShape
            }
            if (mode == 1) {
                val scope = rememberCoroutineScope()
                var holding by remember { mutableStateOf(false) }
                var holdProgress by remember { mutableFloatStateOf(0f) }
                val latestOnPause by rememberUpdatedState(onPause ?: onInterrupt)
                val latestOnInterrupt by rememberUpdatedState(onInterrupt)
                val latestOnHoldProgress by rememberUpdatedState(onHoldStopProgress)
                DisposableEffect(Unit) {
                    onDispose { latestOnHoldProgress?.invoke(0f) }
                }
                val holdScale by animateFloatAsState(
                    targetValue = if (holding && !reducedMotion) 0.93f else 1f,
                    animationSpec = if (reducedMotion) tween(0) else ComposerTapSpring,
                    label = "composerHoldScale",
                )
                val baseBg = lerp(G.accentContainer, G.danger, holdProgress.coerceIn(0f, 1f))
                val iconTint = if (holdProgress >= 0.45f) G.onDanger else G.onAccentContainer
                val ringColor = G.danger
                Box(
                    modifier = Modifier
                        .size(sizeDp)
                        .graphicsLayer { scaleX = holdScale; scaleY = holdScale }
                        .clip(CircleShape)
                        .background(baseBg)
                        .border(0.8.dp, if (holdProgress > 0.02f) ringColor.copy(alpha = 0.5f) else G.accent.copy(alpha = 0.22f), CircleShape)
                        .semantics {
                            role = Role.Button
                            contentDescription = "轻按暂停，长按3秒停止"
                            onClick(label = "暂停任务") {
                                haptics.confirm()
                                latestOnPause()
                                true
                            }
                            customActions = listOf(
                                CustomAccessibilityAction("停止任务") {
                                    haptics.reject()
                                    latestOnInterrupt()
                                    true
                                },
                            )
                        }
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onPress = {
                                    val startNs = System.nanoTime()
                                    var firedStop = false
                                    holding = true
                                    val ticker = scope.launch {
                                        var lastTickSec = 0
                                        while (true) {
                                            val elapsed = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                                            val p = (elapsed.toFloat() / COMPOSER_STOP_HOLD_DURATION_MS.toFloat()).coerceIn(0f, 1f)
                                            holdProgress = p
                                            latestOnHoldProgress?.invoke(p)
                                            val wholeSec = (elapsed / 1000L).toInt()
                                            if (wholeSec in 1..2 && wholeSec > lastTickSec) {
                                                lastTickSec = wholeSec
                                                haptics.clockTick()
                                            }
                                            if (elapsed >= COMPOSER_STOP_HOLD_DURATION_MS) {
                                                firedStop = true
                                                haptics.reject()
                                                latestOnInterrupt()
                                                break
                                            }
                                            delay(32L)
                                        }
                                    }
                                    val releasedInside = try {
                                        tryAwaitRelease()
                                    } finally {
                                        ticker.cancel()
                                        holding = false
                                        holdProgress = 0f
                                        latestOnHoldProgress?.invoke(0f)
                                    }
                                    val heldMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                                    when (resolveRunningButtonHoldOutcome(heldMs, firedStop, releasedInside)) {
                                        RunningHoldOutcome.PAUSE -> {
                                            haptics.confirm()
                                            latestOnPause()
                                        }
                                        RunningHoldOutcome.STOP -> if (!firedStop) {
                                            haptics.reject()
                                            latestOnInterrupt()
                                        }
                                        RunningHoldOutcome.CANCELLED -> Unit
                                    }
                                },
                            )
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (holdProgress > 0.01f) {
                        Canvas(Modifier.fillMaxSize()) {
                            val strokePx = 3.dp.toPx()
                            val inset = strokePx / 2f
                            drawArc(
                                color = ringColor,
                                startAngle = -90f,
                                sweepAngle = 360f * holdProgress.coerceIn(0f, 1f),
                                useCenter = false,
                                topLeft = Offset(inset, inset),
                                size = Size(size.width - strokePx, size.height - strokePx),
                                style = Stroke(width = strokePx, cap = StrokeCap.Round),
                            )
                        }
                    }
                    SolIcon(
                        imageVector = if (holdProgress >= 0.14f) GaliaisIcons.Stop else GaliaisIcons.Pause,
                        contentDescription = null,
                        tint = iconTint,
                        modifier = Modifier.size(14.dp),
                    )
                }
            } else if (mode == 3 && onResume != null) {
                val bg by animateColorAsState(
                    targetValue = if (pressed) lerp(G.accent, Color.Black, 0.10f) else G.accent,
                    animationSpec = tween(120),
                    label = "composerResumeBg",
                )
                Row(
                    modifier = Modifier
                        .height(sizeDp)
                        .graphicsLayer { scaleX = scale; scaleY = scale }
                        .clip(buttonShape)
                        .background(bg)
                        .semantics { contentDescription = "继续执行" }
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Button,
                            onClick = {
                                haptics.confirm()
                                onResume()
                            },
                        )
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SolIcon(GaliaisIcons.Play, contentDescription = null, tint = G.onAccent, modifier = Modifier.size(13.dp))
                    Text(
                        "继续",
                        style = SolTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = G.onAccent,
                        maxLines = 1,
                    )
                }
            } else if (mode == 2) {
                val baseBg = if (canSend) G.accent else G.surfaceSubtle
                val bg by animateColorAsState(
                    targetValue = if (canSend && pressed) lerp(baseBg, Color.Black, 0.10f) else baseBg,
                    animationSpec = tween(120),
                    label = "composerResendBg",
                )
                Row(
                    modifier = Modifier
                        .height(sizeDp)
                        .graphicsLayer { scaleX = scale; scaleY = scale }
                        .clip(buttonShape)
                        .background(bg)
                        .semantics { contentDescription = "确认重发消息" }
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            enabled = canSend,
                            role = Role.Button,
                            onClick = onSend,
                        )
                        .padding(horizontal = 13.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    SolIcon(
                        GaliaisIcons.ArrowUp,
                        contentDescription = null,
                        tint = if (canSend) G.onAccent else G.inkSubtle,
                        modifier = Modifier.size(15.dp),
                    )
                    Text(
                        "重发",
                        style = SolTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = if (canSend) G.onAccent else G.inkSubtle,
                        maxLines = 1,
                    )
                }
            } else {
                val baseBg = if (canSend) G.accent else G.surfaceSubtle
                val bg by animateColorAsState(
                    targetValue = if (canSend && pressed) lerp(baseBg, Color.Black, 0.10f) else baseBg,
                    animationSpec = tween(120),
                    label = "composerSendBg",
                )
                Box(
                    modifier = Modifier
                        .size(sizeDp)
                        .graphicsLayer { scaleX = scale; scaleY = scale }
                        .clip(buttonShape)
                        .background(bg)
                        .semantics { contentDescription = "发送" }
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            enabled = canSend,
                            role = Role.Button,
                            onClick = onSend,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    SolIcon(
                        GaliaisIcons.ArrowUp,
                        contentDescription = null,
                        tint = if (canSend) G.onAccent else G.inkSubtle,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

internal fun queueDockAccent(colors: GaliaisColors, background: Color): Color =
    ColorEngine.ensureTextContrast(colors.accent, background, minRatio = 4.55, preferDarker = !colors.dark)

@Composable
internal fun ChatQueueAndSteerDock(
    queuedSubmissions: List<QueuedSubmission>,
    isRunning: Boolean,
    canSteerMode: Boolean,
    canSteer: Boolean,
    canQueue: Boolean,
    onQueue: () -> Unit,
    onSteer: () -> Unit,
    onRecallQueued: (QueuedSubmission) -> Unit,
    onSteerQueued: (String) -> Unit,
    onStartQueued: (String) -> Unit,
    onDeleteQueued: (String) -> Unit,
    onOpenQueueManager: () -> Unit,
    modifier: Modifier = Modifier,
    onScrollToLatest: (() -> Unit)? = null,
) {
    val visible = shouldShowExternalQueueSteerDock(
        queuedCount = queuedSubmissions.size,
        canSteer = canSteer,
        canQueue = canQueue,
    )
    val reducedMotion = LocalReducedMotion.current
    val enterDur = SolMotionTokens.resolveDuration(SolMotionTokens.POPOVER_MS, reducedMotion)
    val exitDur = SolMotionTokens.resolveDuration(SolMotionTokens.MICRO_MS, reducedMotion)

    AnimatedVisibility(
        visible = visible,
        modifier = modifier.fillMaxWidth(),
        enter = expandVertically(tween(enterDur, easing = GaliaisMotion.SnappyEaseOut), expandFrom = Alignment.Bottom) +
            fadeIn(tween(enterDur)),
        exit = shrinkVertically(tween(exitDur, easing = GaliaisMotion.SnappyEaseExit), shrinkTowards = Alignment.Bottom) +
            fadeOut(tween(exitDur)),
    ) {
        val colors = G
        val dockShape = D.shape(12.dp)
        val dockBg = if (colors.dark) colors.surfaceElevated else colors.surfaceSubtle
        val dockAccent = remember(colors, dockBg) { queueDockAccent(colors, dockBg) }
        val dockBorder = BorderStroke(D.borderWidth, colors.border)

        val showDeliveryBar = canSteer || canQueue
        Column(
            modifier = Modifier.fillMaxWidth().testTag("chat-queue-steer-dock"),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Give the control its own measured space above the actions, even at large font scales.
            if (showDeliveryBar) {
                AnimatedVisibility(
                    visible = onScrollToLatest != null,
                    enter = expandVertically(tween(enterDur), expandFrom = Alignment.Bottom) + fadeIn(tween(enterDur)),
                    exit = shrinkVertically(tween(exitDur), shrinkTowards = Alignment.Bottom) + fadeOut(tween(exitDur)),
                ) {
                    ScrollToBottomFab(
                        onClick = { onScrollToLatest?.invoke() },
                        running = isRunning,
                        modifier = Modifier.padding(bottom = 7.dp),
                    )
                }
            }
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp, vertical = 3.dp),
                shape = dockShape,
                color = dockBg,
                border = dockBorder,
                shadowElevation = 0.dp,
            ) {
                Column(Modifier.fillMaxWidth()) {
                    val showQueued = queuedSubmissions.isNotEmpty()

                    if (showQueued) {
                        val previewItems = queuedSubmissions.take(2)
                        previewItems.forEachIndexed { idx, item ->
                            if (idx > 0) Hairline(Modifier.padding(horizontal = 10.dp))
                            QueuedFollowUpRow(
                                item = item,
                                accent = dockAccent,
                                index = idx,
                                showIndexNumber = queuedSubmissions.size > 1,
                                isRunning = isRunning,
                                canSteerMode = canSteerMode,
                                onRecall = { onRecallQueued(item) },
                                onSteerNow = { onSteerQueued(item.id) },
                                onStartNow = { onStartQueued(item.id) },
                                onDelete = { onDeleteQueued(item.id) },
                            )
                        }
                        if (queuedSubmissions.size > 1) {
                            Hairline(Modifier.padding(horizontal = 10.dp))
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(role = Role.Button, onClick = onOpenQueueManager)
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(
                                    text = if (queuedSubmissions.size > 2) {
                                        "共 ${queuedSubmissions.size} 条排队 · 还有 ${queuedSubmissions.size - 2} 条"
                                    } else {
                                        "共 2 条排队 · 点击文本可回填编辑"
                                    },
                                    style = SolTheme.typography.labelSmall,
                                    color = G.inkMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "管理队列",
                                    style = SolTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = dockAccent,
                                    maxLines = 1,
                                )
                            }
                        }
                    }

                    if (showDeliveryBar) {
                        if (showQueued) Hairline()
                        FlowRow(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalArrangement = Arrangement.spacedBy(D.space(SolSpacing.Xs)),
                        ) {
                            Row(
                                modifier = Modifier.align(Alignment.CenterVertically).padding(end = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                SolIcon(
                                    imageVector = GaliaisIcons.Send,
                                    contentDescription = null,
                                    tint = dockAccent,
                                    modifier = Modifier.size(16.dp).testTag("chat-delivery-icon"),
                                )
                                Text(
                                    text = resolveRunningDeliveryHint(canQueue = canQueue, canSteer = canSteer),
                                    style = SolTheme.typography.labelSmall,
                                    color = G.inkMuted,
                                )
                            }
                            // Keep the actions together whenever they fit on a line of their own.
                            FlowRow(
                                modifier = Modifier.align(Alignment.CenterVertically),
                                horizontalArrangement = Arrangement.spacedBy(D.space(SolSpacing.Xs), Alignment.End),
                                verticalArrangement = Arrangement.spacedBy(D.space(SolSpacing.Xs)),
                            ) {
                                if (canQueue) {
                                    SolButton(
                                        text = "排队",
                                        onClick = onQueue,
                                        variant = if (canSteer) SolButtonVariant.Tonal else SolButtonVariant.Solid,
                                        tone = if (canSteer) SolTone.Neutral else SolTone.Accent,
                                        size = SolSize.Sm,
                                        leadingIcon = GaliaisIcons.Clock,
                                    )
                                }
                                if (canSteer) {
                                    SolButton(
                                        text = "引导",
                                        onClick = onSteer,
                                        variant = SolButtonVariant.Solid,
                                        tone = SolTone.Accent,
                                        size = SolSize.Sm,
                                        leadingIcon = GaliaisIcons.ArrowUp,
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

@Composable
private fun QueuedFollowUpRow(
    item: QueuedSubmission,
    accent: Color,
    index: Int,
    showIndexNumber: Boolean,
    isRunning: Boolean,
    canSteerMode: Boolean,
    onRecall: () -> Unit,
    onSteerNow: () -> Unit,
    onStartNow: () -> Unit,
    onDelete: () -> Unit,
) {
    val haptics = rememberGaliaisHaptics()
    val deleteInteraction = remember { MutableInteractionSource() }
    val preview = remember(item) { item.displayPreview }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 36.dp)
            .padding(start = 10.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(D.shape(6.dp))
                .clickable(role = Role.Button, onClick = onRecall)
                .padding(vertical = 3.dp, horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showIndexNumber) {
                Text(
                    text = "#${index + 1}",
                    style = SolTextRole.CodeCaption.style(),
                    fontWeight = FontWeight.SemiBold,
                    color = accent,
                    maxLines = 1,
                    softWrap = false,
                )
            } else {
                SolIcon(
                    imageVector = GaliaisIcons.Clock,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(12.5.dp),
                )
            }
            Text(
                text = preview,
                style = SolTheme.typography.bodySmall,
                color = G.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
        if (isRunning && canSteerMode && item.canSteerNow) {
            SolButton(
                text = "引导",
                onClick = onSteerNow,
                variant = SolButtonVariant.Tonal,
                tone = SolTone.Accent,
                size = SolSize.Xs,
            )
        } else if (!isRunning) {
            SolButton(
                text = "发送",
                onClick = onStartNow,
                variant = SolButtonVariant.Tonal,
                tone = SolTone.Accent,
                size = SolSize.Xs,
            )
        }
        Box(
            modifier = Modifier
                .size(28.dp)
                .solPressScale(deleteInteraction, pressedScale = 0.88f)
                .clip(CircleShape)
                .semantics {
                    role = Role.Button
                    contentDescription = "移除排队消息"
                }
                .clickable(
                    interactionSource = deleteInteraction,
                    indication = null,
                    role = Role.Button,
                    onClick = {
                        haptics.segmentTick()
                        onDelete()
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            SolIcon(
                imageVector = GaliaisIcons.Close,
                contentDescription = null,
                tint = G.inkMuted,
                modifier = Modifier.size(13.dp),
            )
        }
    }
}
