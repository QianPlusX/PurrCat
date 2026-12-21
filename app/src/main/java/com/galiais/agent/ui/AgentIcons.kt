package com.galiais.agent.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.agent.R
import com.galiais.agent.yarnBadge
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.ds.solAnimatedSurface
import com.galiais.agent.ui.ds.solPressScale

@Composable
internal fun YarnAgentBadge(baseId: String, label: String, size: Dp, modifier: Modifier = Modifier) {
    val badge = yarnBadge(baseId)
    Box(
        modifier.size(size).clearAndSetSemantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Image(painterResource(badge ?: R.drawable.sol_yarn_agent_custom), null, Modifier.fillMaxSize())
        if (badge == null) {
            val name = label.trim().ifEmpty { "A" }
            val initial = String(Character.toChars(Character.toUpperCase(name.codePointAt(0))))
            val glyphSize = with(LocalDensity.current) { (size * 0.46f).toSp() }
            Text(
                initial,
                modifier = Modifier.offset(y = size * 0.05f),
                color = Color(0xFF333333),
                fontWeight = FontWeight.Bold,
                fontSize = glyphSize,
                lineHeight = glyphSize,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
fun AgentAppIcon(
    engine: EngineKind,
    size: Dp = 36.dp,
    modifier: Modifier = Modifier,
) {
    if (D.yarnCat) {
        YarnAgentBadge(engine.baseEngineId, engine.label, size, modifier)
        return
    }
    val dark = G.dark
    val shape = RoundedCornerShape((size.value * 0.24f).coerceAtLeast(3.5f).dp)
    val borderStroke = G.border.copy(alpha = if (dark) 0.85f else 0.7f)

    data class Spec(val resId: Int, val bg: Color, val insetFraction: Float)

    val baseId = engine.baseEngineId
    val spec: Spec? = when (baseId) {
        "codex" -> Spec(R.drawable.agent_codex, Color.White, 0f)
        "claude" -> Spec(R.drawable.agent_claude, if (dark) Color(0xFF261B17) else Color(0xFFFFF6F1), 0.17f)
        "antigravity" -> Spec(R.drawable.agent_antigravity, if (dark) Color(0xFF171C26) else Color(0xFFF7FAFF), 0.16f)
        "pi" -> Spec(R.drawable.ic_agent_pi, Color(0xFF141414), 0f)
        "gemini" -> Spec(R.drawable.agent_gemini, Color(0xFF1E1E2E), 0f)
        "opencode", "opencode2" -> Spec(R.drawable.ic_agent_opencode, Color(0xFF131010), 0f)
        "omp" -> Spec(R.drawable.ic_agent_omp, Color(0xFF0F0A14), 0f)
        "qwen" -> Spec(R.drawable.agent_qwen, if (dark) Color(0xFF151B36) else Color(0xFFF2F5FF), 0.17f)
        "goose" -> Spec(R.drawable.ic_agent_goose, Color(0xFF111827), 0.17f)
        "aider" -> Spec(R.drawable.agent_aider, Color(0xFF052E1E), 0f)
        else -> null
    }

    if (spec != null) {
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(spec.bg)
                .border(0.5.dp, borderStroke, shape)
                .let { if (spec.insetFraction > 0f) it.padding(size * spec.insetFraction) else it },
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(spec.resId),
                contentDescription = engine.label,
                contentScale = if (spec.insetFraction > 0f) ContentScale.Fit else ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
    } else {
        val accent = agentAccent(engine)
        val initial = engine.label.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"
        Box(
            modifier = modifier
                .size(size)
                .clip(shape)
                .background(Brush.linearGradient(listOf(accent, accent.copy(alpha = 0.72f))))
                .border(0.5.dp, borderStroke, shape),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = initial,
                color = Color.White,
                style = TextStyle(
                    fontWeight = FontWeight.Bold,
                    fontSize = (size.value * 0.46f).sp,
                    lineHeight = (size.value * 0.46f).sp,
                    platformStyle = PlatformTextStyle(includeFontPadding = false),
                ),
            )
        }
    }
}

/** 新建会话和并行对比使用的 Agent 选择按钮。 */
@Composable
fun AgentSelectableChip(
    engine: EngineKind,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val g = G
    val d = D
    val reducedMotion = LocalReducedMotion.current
    val dur = SolMotionTokens.resolveDuration(SolMotionTokens.PRESS_MS, reducedMotion)
    val targetFg = if (selected) g.onAccent else g.ink
    val targetBg = if (selected) g.accent else g.surfaceSubtle
    val targetBorder = if (selected) Color.Transparent else g.border
    val fg by animateColorAsState(targetFg, tween(dur), label = "agentChipFg")
    val bgState = animateColorAsState(targetBg, tween(dur), label = "agentChipBg")
    val borderState = animateColorAsState(targetBorder, tween(dur), label = "agentChipBorder")
    val shape = d.chipShape
    val interaction = androidx.compose.runtime.remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    Row(
        modifier = modifier
            .solPressScale(interaction, enabled = true, pressedScale = 0.965f)
            .solAnimatedSurface(shape = shape, backgroundColor = bgState, borderColor = borderState, borderWidth = 0.75.dp)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        AgentAppIcon(engine = engine, size = 18.dp)
        Text(
            text = engine.label,
            style = SolTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = fg,
            maxLines = 1,
            softWrap = false,
        )
    }
}
