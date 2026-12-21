package com.galiais.agent

import android.content.Context
import androidx.annotation.DrawableRes

/** 系统入口在 Compose 之外绘制。用户解锁前使用默认图标。 */
internal val Context.usesYarnIcons: Boolean
    get() = (applicationContext as? GaliaisApplication)?.yarnIconsEnabled == true

@DrawableRes
internal fun Context.statusIcon(approval: Boolean = false): Int = when {
    usesYarnIcons -> if (approval) R.drawable.sol_yarn_notif_approval else R.drawable.sol_yarn_notif_runtime
    approval -> R.drawable.ic_notif_approval
    else -> R.drawable.ic_notif_runtime
}

/** 克隆的 Agent 使用基础引擎的徽章。 */
@DrawableRes
internal fun yarnBadge(baseEngineId: String?): Int? = when (baseEngineId) {
    "codex" -> R.drawable.sol_yarn_agent_codex
    "claude" -> R.drawable.sol_yarn_agent_claude
    "antigravity" -> R.drawable.sol_yarn_agent_antigravity
    "pi" -> R.drawable.sol_yarn_agent_pi
    "omp" -> R.drawable.sol_yarn_agent_omp
    "gemini" -> R.drawable.sol_yarn_agent_gemini
    "opencode", "opencode2" -> R.drawable.sol_yarn_agent_opencode
    "qwen" -> R.drawable.sol_yarn_agent_qwen
    "goose" -> R.drawable.sol_yarn_agent_goose
    "aider" -> R.drawable.sol_yarn_agent_aider
    else -> null
}
