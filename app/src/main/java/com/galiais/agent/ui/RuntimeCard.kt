package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RuntimeSnapshot
import com.galiais.agent.isUpgradeBlockedRuntimeError
import com.galiais.agent.ui.ds.SolTextRole

private val FIRST_SETUP_STEPS = listOf("安装系统", "准备组件", "连接引擎")

internal data class RuntimeErrorActionPlan(
    val primaryLabel: String,
    val primaryForcesRestart: Boolean,
    val secondaryLabel: String? = null,
    val secondaryForcesRestart: Boolean = false,
)

internal fun formatFriendlyRuntimeError(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return "运行环境启动异常，请点击重试或强制重启。"
    val lower = trimmed.lowercase()
    val hint = when {
        "enospc" in lower || "no space left" in lower ->
            "存储空间不足：请清理设备空间后重试。"
        "econnrefused" in lower || "connection refused" in lower ->
            "本地守护通道未响应：请点击「强制重启」重建连接。"
        "etimedout" in lower || "timed out" in lower || "timeout" in lower ->
            "环境启动超时：设备负载较高或后台受限，建议重试或放宽电池优化。"
        "eacces" in lower || "permission denied" in lower ->
            "权限不足：请检查 Root 授权或存储权限后重试。"
        "phantom" in lower || "exit 137" in lower || "sigkill" in lower ->
            "进程被系统回收（OOM/幻影进程限制）：请关闭电池优化并点击重试。"
        else -> null
    }
    return if (hint != null && !trimmed.startsWith(hint.substringBefore('：'))) "$hint\n($trimmed)" else trimmed
}

internal fun resolveRuntimeErrorActionPlan(
    message: String,
    installed: Boolean,
    hasRestart: Boolean,
): RuntimeErrorActionPlan {
    if (!hasRestart) {
        return RuntimeErrorActionPlan(primaryLabel = "重新启动", primaryForcesRestart = false)
    }
    if (isUpgradeBlockedRuntimeError(message)) {
        return RuntimeErrorActionPlan(
            primaryLabel = "强制重启",
            primaryForcesRestart = true,
            secondaryLabel = "重试重连",
            secondaryForcesRestart = false,
        )
    }
    if (installed) {
        return RuntimeErrorActionPlan(
            primaryLabel = "重新启动",
            primaryForcesRestart = false,
            secondaryLabel = "强制重启",
            secondaryForcesRestart = true,
        )
    }
    return RuntimeErrorActionPlan(primaryLabel = "重新启动", primaryForcesRestart = true)
}

@Composable
fun RuntimeCard(
    runtime: RuntimeSnapshot,
    onStart: () -> Unit,
    onStop: () -> Unit,
    installed: Boolean = false,
    onRestart: (() -> Unit)? = null,
    onExitStandby: (() -> Unit)? = null,
    onRollback: (() -> Unit)? = null,
) {
    val isProot = runtime.mode == RUNTIME_MODE_PROOT
    CrispCard {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("本地运行环境", style = SolTheme.typography.titleMedium, color = G.ink, modifier = Modifier.weight(1f))
            TagPill(if (isProot) "免 Root" else "Root", fg = G.inkMuted, bg = G.surfaceSubtle)
            RuntimeBadge(runtime)
        }
        Spacer(Modifier.height(8.dp))
        Text(
            if (runtime.state == "error") formatFriendlyRuntimeError(runtime.message) else runtime.message,
            style = SolTheme.typography.bodyMedium,
            color = if (runtime.state == "error") G.danger else G.inkMuted,
        )
        if (runtime.busy) {
            Spacer(Modifier.height(10.dp))
            val p = runtime.progress
            if (p != null && runtime.stepTotal > 0) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "步骤 ${runtime.stepIndex}/${runtime.stepTotal} · ${runtime.stepLabel}",
                        style = SolTheme.typography.labelMedium,
                        color = G.accent,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        "${(p.coerceIn(0f, 1f) * 100).toInt()}%",
                        style = SolTextRole.Code.style(),
                        fontWeight = FontWeight.Bold,
                        color = G.accent,
                    )
                }
            }
            GaliaisProgressBar(thin = false, progress = p)
            if (runtime.firstTimeSetup && runtime.stepTotal == FIRST_SETUP_STEPS.size) {
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FIRST_SETUP_STEPS.forEachIndexed { idx, name ->
                        val stepNo = idx + 1
                        val done = runtime.stepIndex > stepNo
                        val active = runtime.stepIndex == stepNo
                        val dotColor = when {
                            done -> G.success
                            active -> G.accent
                            else -> G.borderStrong
                        }
                        val textColor = when {
                            done -> G.success
                            active -> G.ink
                            else -> G.inkSubtle
                        }
                        val visual = when {
                            done -> StatusVisual.SUCCESS
                            active -> StatusVisual.RUNNING
                            else -> StatusVisual.PENDING
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            StatusGlyph(visual = visual, color = dotColor, size = 13.5.dp)
                            Text(
                                name,
                                style = SolTheme.typography.labelSmall,
                                color = textColor,
                                fontWeight = if (active || done) FontWeight.SemiBold else FontWeight.Normal,
                            )
                        }
                    }
                }
            }
        }
        if (!runtime.ready && !runtime.busy && !installed) {
            Spacer(Modifier.height(8.dp))
            Text(
                if (isProot)
                    "从安装包准备免 Root 运行环境，在线模型需联网。"
                else
                    "将从安装包配置运行环境，需要 Root 权限。使用在线模型时需联网。",
                style = SolTheme.typography.bodySmall,
                color = G.inkSubtle,
            )
        }
        if (runtime.maintenance) return@CrispCard
        Spacer(Modifier.height(12.dp))
        if (runtime.busy || runtime.ready) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (runtime.ready && onRestart != null) {
                    SecondaryPillButton("重启环境", onClick = onRestart, modifier = Modifier.weight(1f))
                }
                SecondaryPillButton("停止运行环境", onClick = onStop, enabled = runtime.state != "stopping", modifier = Modifier.weight(1f))
            }
        } else if (runtime.standby && onExitStandby != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                PrimaryPillButton(
                    text = if (!installed) "安装并启动" else "启动运行环境",
                    solid = true,
                    onClick = onStart,
                    enabled = runtime.bound,
                    modifier = Modifier.weight(1f),
                )
                SecondaryPillButton(
                    text = "退出常驻",
                    onClick = onExitStandby,
                    modifier = Modifier.weight(0.75f),
                )
            }
        } else if (runtime.state == "error") {
            val plan = resolveRuntimeErrorActionPlan(runtime.message, installed, hasRestart = onRestart != null)
            val primaryClick = if (plan.primaryForcesRestart && onRestart != null) onRestart else onStart
            if (plan.secondaryLabel != null) {
                val secondaryClick = if (plan.secondaryForcesRestart && onRestart != null) onRestart else onStart
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = plan.primaryLabel,
                        solid = true,
                        onClick = primaryClick,
                        enabled = runtime.bound,
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryPillButton(
                        text = plan.secondaryLabel,
                        onClick = secondaryClick,
                        enabled = runtime.bound,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (onRollback != null) {
                    Spacer(Modifier.height(8.dp))
                    SecondaryPillButton(
                        text = "回滚上一版",
                        danger = true,
                        onClick = onRollback,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            } else if (onRollback != null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PrimaryPillButton(
                        text = plan.primaryLabel,
                        solid = true,
                        onClick = primaryClick,
                        enabled = runtime.bound,
                        modifier = Modifier.weight(1f),
                    )
                    SecondaryPillButton(text = "回滚上一版", danger = true, onClick = onRollback, modifier = Modifier.weight(1f))
                }
            } else {
                PrimaryPillButton(
                    text = plan.primaryLabel,
                    solid = true,
                    onClick = primaryClick,
                    enabled = runtime.bound,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else {
            PrimaryPillButton(
                text = if (!installed) "安装运行环境" else "启动运行环境",
                solid = true,
                onClick = onStart,
                enabled = runtime.bound,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
