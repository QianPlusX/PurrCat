package com.galiais.agent.ui

import com.galiais.agent.ui.ds.SolControlSpec
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import kotlinx.coroutines.flow.map
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.EngineKind

/** Keeps phone spacing unchanged and centers the reading column in wider viewports. */
internal fun computeChatReadingHorizontalPaddingDp(
    viewportWidthDp: Float,
    basePaddingDp: Float = 14f,
    maxContentWidthDp: Float = 780f,
): Float {
    if (!viewportWidthDp.isFinite() || viewportWidthDp <= 0f) return basePaddingDp
    val centered = (viewportWidthDp - maxContentWidthDp) / 2f
    return maxOf(basePaddingDp, centered)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatEmptyConversationWelcome(
    engine: EngineKind,
    cwd: String?,
    starterPrompts: List<String>,
    onPickStarter: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 40.dp, bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (D.yarnCat) {
            YarnKitten(Modifier.size(154.dp, 84.dp), playful = true)
        } else {
            AgentAppIcon(engine = engine, size = 48.dp)
        }
        EngineLabel(engine)
        Text(
            "向 ${engine.label} 描述你的任务",
            style = SolTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = G.ink,
            textAlign = TextAlign.Center,
        )
        if (cwd != null) {
            Surface(
                modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = "当前工作目录：$cwd" },
                shape = D.chipShape,
                color = G.surfaceSubtle,
                border = BorderStroke(D.borderWidth, G.border),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    SolIcon(GaliaisIcons.Folder, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(12.5.dp))
                    Text(
                        projectDisplayName(cwd),
                        style = SolTextRole.Code.style(),
                        color = G.inkMuted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            starterPrompts.forEach { hint ->
                val shape = D.chipShape
                Surface(
                    modifier = Modifier
                        .clip(shape)
                        .clickable(role = Role.Button) { onPickStarter(hint) },
                    shape = shape,
                    color = G.surface,
                    border = BorderStroke(D.borderWidth, G.border),
                ) {
                    Text(
                        hint,
                        style = SolTheme.typography.bodySmall,
                        color = G.ink,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }
    }
}

@Composable
internal fun ChatMessageSearchBar(
    query: String,
    matchCount: Int,
    snippet: String?,
    activeIndex: Int,
    onQueryChange: (String) -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit,
) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = D.shape(12.dp),
        color = G.surface,
        border = BorderStroke(D.borderWidth, G.border),
    ) {
        Column(Modifier.fillMaxWidth().padding(start = 11.dp, end = 4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = SolControlSpec.SearchMinHeight),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                SolIcon(GaliaisIcons.Search, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(15.dp))
                Box(Modifier.weight(1f).padding(start = 6.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)) {
                    if (query.isEmpty()) {
                        Text("搜索已加载消息…", style = SolTheme.typography.bodySmall, color = G.inkSubtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    BasicTextField(
                        value = query,
                        onValueChange = onQueryChange,
                        singleLine = true,
                        textStyle = SolTheme.typography.bodySmall.copy(color = G.ink),
                        cursorBrush = SolidColor(G.accent),
                        modifier = Modifier.fillMaxWidth().focusRequester(focus).semantics { contentDescription = "搜索会话消息" },
                    )
                }
                if (query.isNotEmpty()) {
                    Text(
                        if (matchCount > 0) "${activeIndex + 1}/$matchCount" else "无匹配",
                        style = SolTextRole.CodeCaption.style(),
                        color = if (matchCount > 0) G.inkMuted else G.inkSubtle,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 4.dp),
                    )
                    Box(
                        modifier = Modifier.size(28.dp).clip(CircleShape)
                            .semantics { contentDescription = "清空搜索" }
                            .clickable(role = Role.Button) { onQueryChange("") },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.size(18.dp).clip(CircleShape).background(G.surfaceSubtle), contentAlignment = Alignment.Center) {
                            SolIcon(GaliaisIcons.Close, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(10.dp))
                        }
                    }
                }
                IconButton(onClick = onPrevious, enabled = matchCount > 0, modifier = Modifier.size(32.dp)) {
                    SolIcon(GaliaisIcons.ArrowUp, contentDescription = "上一处匹配", tint = if (matchCount > 0) G.ink else G.inkSubtle, modifier = Modifier.size(15.dp))
                }
                IconButton(onClick = onNext, enabled = matchCount > 0, modifier = Modifier.size(32.dp)) {
                    SolIcon(GaliaisIcons.ArrowDown, contentDescription = "下一处匹配", tint = if (matchCount > 0) G.ink else G.inkSubtle, modifier = Modifier.size(15.dp))
                }
                IconButton(onClick = onClose, modifier = Modifier.size(32.dp)) {
                    SolIcon(GaliaisIcons.Close, contentDescription = "关闭搜索", tint = G.inkMuted, modifier = Modifier.size(15.dp))
                }
            }
            if (matchCount > 0 && !snippet.isNullOrBlank()) {
                Hairline(Modifier.padding(end = 7.dp))
                Text(
                    snippet,
                    modifier = Modifier.fillMaxWidth().padding(end = 8.dp, top = 5.dp, bottom = 7.dp),
                    style = SolTheme.typography.labelSmall,
                    color = G.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** 独立订阅远端桌面连接状态的顶栏副行包装，防止远连状态刷新触发 ChatScreen 顶栏整树重组。 */
@Composable
internal fun ChatTopBarStatusRowWithDesktop(
    app: GaliaisApplication,
    key: ConversationKey,
    cwd: String?,
    status: ChatTopBarStatus,
    running: Boolean?,
    turnStartedAt: Long?,
) {
    val remoteState by app.remoteConnections.state.collectAsState()
    val desktop by remember(app, key) { app.conversations.conversations.map { it[key]?.desktop } }
        .collectAsState(initial = app.conversations.state(key)?.desktop)
    val desktopConnected = desktop?.matches(remoteState.activeEndpointFor(key.engine.id)) == true
    ChatTopBarStatusRow(
        key = key,
        cwd = cwd,
        status = status,
        running = running,
        turnStartedAt = turnStartedAt,
        remoteDesktopName = desktop?.name,
        desktopConnected = desktopConnected,
    )
}

@Composable
internal fun ChatTopBarStatusRow(
    key: ConversationKey,
    cwd: String?,
    status: ChatTopBarStatus,
    running: Boolean?,
    turnStartedAt: Long?,
    remoteDesktopName: String? = null,
    desktopConnected: Boolean = true,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val agentMaxWidth = maxWidth * 0.48f
        val compact = maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f) < 176.dp
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (compact) {
                AgentAppIcon(key.engine, size = 16.dp, modifier = Modifier.semantics { contentDescription = key.engine.label })
            } else {
                EngineLabel(key.engine, modifier = Modifier.widthIn(max = agentMaxWidth))
            }
            val remote = remoteDesktopName?.takeIf { it.isNotBlank() }
            val project = cwd?.let { projectDisplayName(it) }
            val location = when {
                remote == null -> project
                !desktopConnected -> "未连接 · $remote"
                compact || project == null -> "桌面 · $remote"
                else -> "桌面 · $remote · $project"
            }
            if (!location.isNullOrBlank()) {
                Text(
                    location,
                    style = SolTextRole.CodeCaption.style(),
                    color = when { remote == null -> G.inkMuted; desktopConnected -> G.success; else -> G.warning },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            ChatRunStatus(key, status, running, turnStartedAt)
        }
    }
}

@Composable
private fun ChatRunStatus(key: ConversationKey, status: ChatTopBarStatus, running: Boolean?, turnStartedAt: Long?) {
    when (status) {
        ChatTopBarStatus.PROVIDER_DELETED -> Text(
            "服务商已删",
            style = SolTheme.typography.labelSmall,
            color = G.danger,
            maxLines = 1,
            softWrap = false,
        )
        ChatTopBarStatus.PROVIDER_DISABLED -> Text(
            "已停用",
            style = SolTheme.typography.labelSmall,
            color = G.warning,
            maxLines = 1,
            softWrap = false,
        )
        ChatTopBarStatus.AWAITING_APPROVAL -> {
            SolIcon(GaliaisIcons.Clock, contentDescription = null, tint = G.warning, modifier = Modifier.size(13.dp))
            Text("等待确认", style = SolTheme.typography.labelSmall, color = G.warning, maxLines = 1, softWrap = false)
        }
        ChatTopBarStatus.RUNNING -> {
            val fallbackTurnStart = remember(key, running) { System.currentTimeMillis() }
            SolIcon(GaliaisIcons.Clock, contentDescription = "正在运行", tint = agentAccent(key.engine), modifier = Modifier.size(13.dp))
            ElapsedTimerText(turnStartedAt ?: fallbackTurnStart)
        }
        ChatTopBarStatus.IDLE -> Unit
    }
}
