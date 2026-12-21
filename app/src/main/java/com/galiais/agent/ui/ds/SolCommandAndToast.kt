package com.galiais.agent.ui.ds

import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.ui.focus.onFocusChanged
import com.galiais.sol.solMoveIndex

import com.galiais.agent.ui.SolTheme
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.galiais.agent.ui.SolIcon
import com.galiais.agent.ui.D
import com.galiais.agent.ui.GaliaisModalHostDispatch
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.Hairline
import com.galiais.agent.ui.LocalReducedMotion
import com.galiais.agent.ui.rememberGaliaisHaptics
import kotlinx.coroutines.delay

/**
 * Galiais 扩展包 A（Part 2）：可滑动清除的 Toast 通知栈与命令面板（Command Palette）。
 * 吸收 beUI `Animated Toast Stack` / `Command Palette`、Base UI `Toast` 与 shadcn `Command`。
 */

@Immutable
data class SolToastItem(
    val id: String,
    val title: String,
    val description: String = "",
    val tone: SolTone = SolTone.Neutral,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
    val durationMs: Long = 3_500L,
)

/** Headless Toast 通知栈控制器（有界最大可见条数 + 自动去重与定时消失）。 */
@Stable
class SolToastController(val maxVisible: Int = 3) {
    // Each show has its own lifetime, even when id, duration and text are unchanged.
    internal class Entry(val item: SolToastItem)
    private val visible = mutableStateListOf<Entry>()
    internal val entries: List<Entry> get() = visible
    val items: List<SolToastItem> get() = visible.map { it.item }

    fun show(item: SolToastItem) {
        dismiss(item.id)
        visible.add(0, Entry(item))
        while (visible.size > maxVisible.coerceAtLeast(1)) visible.removeAt(visible.lastIndex)
    }

    internal fun dismiss(entry: Entry) { visible.remove(entry) }
    fun dismiss(id: String) { visible.removeAll { it.item.id == id } }
    fun clear() = visible.clear()
}

@Composable
fun rememberSolToastController(maxVisible: Int = 3): SolToastController =
    remember(maxVisible) { SolToastController(maxVisible) }

/** 可横向轻扫关闭的分层 Toast 堆叠容器（自动响应减弱动效与触觉阈值）。 */
@Composable
fun SolToastStack(
    controller: SolToastController,
    modifier: Modifier = Modifier,
) {
    val reducedMotion = LocalReducedMotion.current
    val items = controller.entries
    val accessibility = LocalAccessibilityManager.current
    if (items.isEmpty()) return

    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = D.space(SolSpacing.Md)),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(D.space(SolSpacing.Xs)),
    ) {
        items.forEachIndexed { index, entry ->
            val item = entry.item
            key(entry) {
                val visibleState = remember(entry) { MutableTransitionState(false).apply { targetState = true } }
                if (!visibleState.targetState && visibleState.isIdle) {
                    LaunchedEffect(entry) { controller.dismiss(entry) }
                }
                LaunchedEffect(entry, accessibility) {
                    if (item.durationMs > 0L) {
                        val timeout = accessibility?.calculateRecommendedTimeoutMillis(
                            item.durationMs, containsIcons = true, containsText = true, containsControls = true,
                        ) ?: item.durationMs
                        delay(timeout)
                        visibleState.targetState = false
                    }
                }
                val scale = if (reducedMotion) 1f else (1f - index * 0.03f).coerceAtLeast(0.92f)

                AnimatedVisibility(
                    visibleState = visibleState,
                    enter = if (reducedMotion) fadeIn(tween(0))
                    else slideInVertically(tween(SolMotionTokens.POPOVER_MS, easing = SolMotionTokens.EaseOut)) { -it / 2 } + fadeIn(tween(SolMotionTokens.MICRO_MS)),
                    exit = if (reducedMotion) fadeOut(tween(0))
                    else slideOutVertically(tween(SolMotionTokens.PRESS_MS, easing = SolMotionTokens.EaseExit)) { -it / 2 } + fadeOut(tween(SolMotionTokens.PRESS_MS)),
                ) {
                    SolFloatingNotice(
                        title = item.title,
                        description = item.description,
                        tone = item.tone,
                        modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth().graphicsLayer { scaleX = scale; scaleY = scale },
                        onDismiss = { visibleState.targetState = false },
                        showClose = true,
                        actionLabel = item.actionLabel,
                        onAction = item.onAction?.let { action ->
                            {
                                if (visibleState.targetState) {
                                    visibleState.targetState = false
                                    action()
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

@Immutable
data class SolCommandItem(
    val id: String,
    val title: String,
    val group: String = "常用",
    val subtitle: String = "",
    val shortcut: String? = null,
    val icon: ImageVector? = null,
    val keywords: String = "",
    val onExecute: () -> Unit = {},
)

/** 纯函数命令检索：按标题、分组、副标题与关键字过滤，并按分组有序归类。 */
fun filterSolCommands(
    items: List<SolCommandItem>,
    query: String,
): Map<String, List<SolCommandItem>> {
    val q = query.trim().lowercase()
    val matched = if (q.isEmpty()) {
        items
    } else {
        items.filter { c ->
            c.title.lowercase().contains(q) ||
                c.group.lowercase().contains(q) ||
                c.subtitle.lowercase().contains(q) ||
                c.keywords.lowercase().contains(q) ||
                c.id.lowercase().contains(q)
        }
    }
    return matched.groupBy { it.group.ifBlank { "常用" } }
}

/** 全局命令面板（对标 shadcn `Command` / beUI `Command Palette` / Beautiful UI `15 Search`）。 */
@Composable
fun SolCommandPalette(
    visible: Boolean,
    items: List<SolCommandItem>,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "输入命令、页面或操作…",
) {
    if (!visible) return
    val g = G
    val d = D
    val haptics = rememberGaliaisHaptics()
    var query by remember { mutableStateOf("") }
    val grouped = remember(items, query) { filterSolCommands(items, query) }

    val results = remember(grouped) { grouped.values.flatten() }
    val indices = remember(results) { results.mapIndexed { i, item -> item.id to i }.toMap() }
    val targets = remember(indices) { List(results.size) { FocusRequester() } }
    val search = remember { FocusRequester() }
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    var focusedRow by remember(query) { mutableStateOf<String?>(null) }
    var submitted by remember { mutableStateOf(false) }
    fun execute(cmd: SolCommandItem) {
        if (submitted) return
        submitted = true
        haptics.confirm()
        onDismiss()
        cmd.onExecute()
    }
    GaliaisModalHostDispatch(onDismissRequest = onDismiss) { requestDismiss ->
        LaunchedEffect(Unit) { if (keyboard) search.requestFocus() }
        Box(
            modifier = modifier
                .onPreviewKeyEvent { event ->
                    if (event.key != Key.DirectionDown && event.key != Key.DirectionUp) return@onPreviewKeyEvent false
                    if (results.isEmpty()) return@onPreviewKeyEvent false
                    if (event.type == KeyEventType.KeyDown) {
                        val index = results.indexOfFirst { it.id == focusedRow }
                        val next = solMoveIndex(index, if (event.key == Key.DirectionUp) -1 else 1, results.map { true })
                        if (index == 0 && event.key == Key.DirectionUp) search.requestFocus()
                        else targets[next].requestFocus()
                    }
                    true
                }
                .fillMaxWidth()
                .padding(horizontal = d.space(SolSpacing.Lg), vertical = d.space(SolSpacing.Xl)),
        ) {
            SolSurface(
                modifier = Modifier.fillMaxWidth(),
                role = SolSurfaceRole.Elevated,
                shape = d.dialogShape,
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = d.space(12.dp), vertical = d.space(10.dp)),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
                    ) {
                        SolTextInput(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = placeholder,
                            leadingIcon = GaliaisIcons.Search,
                            clearable = true,
                            singleLine = true,
                            modifier = Modifier.weight(1f).focusRequester(search)
                                .onFocusChanged { if (it.hasFocus) focusedRow = null }
                                .onKeyEvent { event ->
                                    if (event.key != Key.Enter || results.isEmpty()) false else {
                                        if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) execute(results.first())
                                        true
                                    }
                                },
                            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { results.firstOrNull()?.let(::execute) }),
                        )
                        SolIconButton(
                            icon = GaliaisIcons.Close,
                            contentDescription = "关闭命令面板",
                            onClick = requestDismiss,
                            size = SolSize.Sm,
                            variant = SolButtonVariant.Ghost,
                        )
                    }
                    Hairline()
                    if (grouped.isEmpty()) {
                        SolEmptyState(
                            title = "没有匹配的命令",
                            description = "尝试换个关键词，例如“主题”、“终端”或“新建”。",
                            icon = GaliaisIcons.Search,
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 360.dp)
                                .verticalScroll(rememberScrollState())
                                .padding(vertical = d.space(SolSpacing.Xs)),
                        ) {
                            grouped.forEach { (groupName, cmds) ->
                                SolSingleLineText(
                                    text = groupName,
                                    color = g.inkSubtle,
                                    style = SolTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(
                                        horizontal = d.space(14.dp),
                                        vertical = d.space(SolSpacing.Xs),
                                    ),
                                )
                                cmds.forEach { cmd ->
                                    val source = remember(cmd.id) { MutableInteractionSource() }
                                    val index = indices.getValue(cmd.id)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .focusRequester(targets[index])
                                            .onFocusChanged { if (it.isFocused) focusedRow = cmd.id }
                                            .solFocusIndicator(source, d.menuRowShape, g.ink, true)
                                            .clickable(interactionSource = source, indication = null, role = Role.Button) { execute(cmd) }
                                            .padding(horizontal = d.space(14.dp), vertical = d.space(9.dp)),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(SolSpacing.Sm),
                                    ) {
                                        if (cmd.icon != null) {
                                            SolIcon(
                                                imageVector = cmd.icon,
                                                contentDescription = null,
                                                tint = g.inkMuted,
                                                modifier = Modifier.size(16.dp),
                                            )
                                        }
                                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                            SolSingleLineText(
                                                text = cmd.title,
                                                color = g.ink,
                                                style = SolTheme.typography.labelLarge,
                                                fontWeight = FontWeight.Medium,
                                            )
                                            if (cmd.subtitle.isNotBlank()) {
                                                SolSingleLineText(
                                                    text = cmd.subtitle,
                                                    color = g.inkMuted,
                                                    style = SolTheme.typography.labelSmall,
                                                )
                                            }
                                        }
                                        if (!cmd.shortcut.isNullOrBlank()) {
                                            SolKbd(keys = cmd.shortcut)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
