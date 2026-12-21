package com.galiais.agent.ui

import com.galiais.agent.ui.ds.rememberSolClipboard

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.ui.ds.LocalSolCodeActions
import com.galiais.agent.ui.ds.SolActionStrip
import com.galiais.agent.ui.ds.SolButton
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolCopyAction
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.ds.SolSize
import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.ds.SolTone

/** Shared by the inline activity and the standalone command card. */
@Composable
internal fun CommandDetails(
    item: TimelineItem.CommandRun,
    compact: Boolean,
    sessionCwd: String? = null,
) {
    val command = item.command.takeIf { it.isNotBlank() }
    val output = item.output.takeIf { it.isNotBlank() }
    var expanded by remember(item.id, command) { mutableStateOf(false) }
    var overflow by remember(item.id, command) { mutableStateOf(false) }
    val lines = remember(command) { command?.lineSequence()?.count() ?: 0 }
    val path = item.cwd?.takeIf { it.isNotBlank() && it != sessionCwd }?.let { stripCwdPrefix(it, sessionCwd) }
    val exitCode = item.exitCode.takeIf { compact }
    val inset = if (compact) 10.dp else 12.dp
    val gap = if (compact) 6.dp else 8.dp

    Column(Modifier.fillMaxWidth()) {
        if (command != null) {
            val header = if (compact) {
                Modifier.background(G.codeHeader)
            } else {
                val shape = D.shape(7.dp)
                Modifier.padding(start = inset, end = inset, top = inset)
                    .background(G.codeHeader, shape).border(D.hairline, G.codeBorder, shape)
            }
            CommandPreview(command, compact, expanded, header) { overflow = it }
        }
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = inset).padding(top = gap, bottom = inset),
            verticalArrangement = Arrangement.spacedBy(gap),
        ) {
            if (path != null || exitCode != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                ) {
                    if (path != null) {
                        Text(
                            path, style = SolTextRole.CodeCaption.style(), color = G.codeMuted,
                            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                        )
                    }
                    if (exitCode != null) {
                        Text(
                            "exit $exitCode", style = SolTextRole.CodeCaption.style(),
                            color = if (exitCode == 0) G.codeSuccess else G.codeDanger,
                            maxLines = 1, softWrap = false,
                        )
                    }
                }
            }
            if (command != null || output != null) {
                val toggle = when {
                    command == null -> null
                    expanded -> "收起"
                    lines > 2 -> "展开 $lines 行"
                    overflow -> "展开"
                    else -> null
                }
                CommandActions(command, output, toggle, expanded) { expanded = !expanded }
            }
            CommandOutput(item, output, compact)
        }
    }
}

@Composable
private fun CommandPreview(
    command: String,
    compact: Boolean,
    expanded: Boolean,
    modifier: Modifier,
    onOverflow: (Boolean) -> Unit,
) {
    val motion = if (LocalReducedMotion.current) Modifier else {
        Modifier.animateContentSize(tween(SolMotionTokens.EXPAND_MS, easing = GaliaisMotion.NavEasing))
    }
    Row(
        modifier = modifier.fillMaxWidth().then(motion).padding(horizontal = 10.dp, vertical = 7.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        val style = if (compact) SolTextRole.CodeCaption.style() else SolTextRole.Code.style()
        Text("$", style = style, color = G.codeCodex, fontWeight = FontWeight.Bold)
        val scroll = if (expanded) {
            Modifier.heightIn(max = if (compact) 132.dp else 124.dp).verticalScroll(rememberScrollState())
        } else Modifier
        Text(
            text = command,
            modifier = Modifier.weight(1f).then(scroll),
            style = style,
            color = G.codeInk,
            maxLines = if (expanded) Int.MAX_VALUE else 2,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { layout ->
                // Only the two-line preview can tell us whether it needs a disclosure.
                if (!expanded) onOverflow(layout.hasVisualOverflow)
            },
        )
    }
}

@Composable
private fun CommandActions(
    command: String?,
    output: String?,
    toggleLabel: String?,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val clipboard = rememberSolClipboard()
    CompositionLocalProvider(LocalSolCodeActions provides true) {
        SolActionStrip(wrap = true) {
            if (toggleLabel != null) {
                SolButton(
                    text = toggleLabel,
                    onClick = onToggle,
                    modifier = Modifier.semantics { stateDescription = if (expanded) "已展开" else "已折叠" },
                    leadingIcon = if (expanded) GaliaisIcons.ArrowUp else GaliaisIcons.ArrowDown,
                    variant = SolButtonVariant.Tonal,
                    tone = SolTone.Accent,
                    size = SolSize.Xs,
                    hapticFeedback = false,
                )
            }
            if (command != null) {
                SolCopyAction("复制命令", targetKey = command) {
                    clipboard.write("cmd", command)
                }
            }
            if (output != null) {
                SolCopyAction("复制输出", targetKey = output) {
                    clipboard.write("output", output)
                }
            }
        }
    }
}

@Composable
private fun CommandOutput(item: TimelineItem.CommandRun, output: String?, compact: Boolean) {
    if (output != null) {
        if (item.status != ItemStatus.RUNNING) {
            val report by rememberBackgroundValue<TestBuildReport?>(null, item.command, output, item.exitCode) {
                parseTestBuildReport(item.command, output, item.exitCode)
            }
            report?.let { TestBuildReportCard(it, onCode = true) }
        }
        val limit = if (compact) 12_000 else 20_000
        if (output.length > limit) {
            Text("仅显示末尾 $limit 个字符，复制可获取全部输出", style = SolTextRole.CodeCaption.style(), color = G.codeMuted)
        }
        SelectionContainer {
            Text(
                text = remember(output, limit) { output.takeLast(limit) },
                fontFamily = Mono,
                fontSize = D.codeSize(if (compact) 11.5f else 12f),
                lineHeight = D.codeSize(if (compact) 16f else 17f),
                color = G.codeInk,
                modifier = Modifier.fillMaxWidth().heightIn(max = if (compact) 220.dp else 280.dp)
                    .verticalScroll(rememberScrollState()),
            )
        }
    } else if (item.status == ItemStatus.RUNNING) {
        Text("等待输出…", style = SolTextRole.CodeCaption.style(), color = G.codeMuted)
    } else if (compact) {
        Text("无标准输出", style = SolTextRole.CodeCaption.style(), color = G.codeMuted)
    }
}
