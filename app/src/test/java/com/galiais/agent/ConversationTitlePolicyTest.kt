package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.ConversationTitlePolicy
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.TimelineItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationTitlePolicyTest {
    private fun stateWith(
        title: String,
        preview: String = "",
        items: List<TimelineItem> = emptyList(),
    ): ConversationState = ConversationState(
        summary = ConversationSummary(
            key = ConversationKey(EngineKind.of("antigravity"), "conv-1"),
            title = title,
            preview = preview,
            cwd = "/home/agent/workspace",
            updatedAt = 1_000L,
        ),
        items = items,
    )

    @Test
    fun sanitizeStripsAmbientContextBridgePrefixAndMojibake() {
        assertNull(ConversationTitlePolicy.sanitizeTitle("[以下为此会话此前的对话上下文，请自然承接]"))
        assertEquals(
            "修复内置浏览器",
            ConversationTitlePolicy.sanitizeTitle("修复内置浏览器\n<in-app-browser-context>url: https://a.b</in-app-browser-context>"),
        )
        assertEquals(
            "移植 Codex 浏览…",
            ConversationTitlePolicy.sanitizeTitle("移植 Codex 浏览\uFFFD\uFFFD..."),
        )
        assertTrue(ConversationTitlePolicy.isPlaceholderTitle("新会话"))
        assertTrue(ConversationTitlePolicy.isPlaceholderTitle("未命名会话"))
        assertTrue(ConversationTitlePolicy.isPlaceholderTitle("New session"))
        assertFalse(ConversationTitlePolicy.isPlaceholderTitle("修复会话标题"))
    }

    @Test
    fun acpAutoTitleUpgradesTurnOnePreviewOnceAndRejectsLaterTurnDrift() {
        val turn1Item = TimelineItem.UserMessage(id = "u1", text = "帮我移植 Codex App 浏览器")
        val turn2Item = TimelineItem.UserMessage(id = "u2", text = "顺便把 Linux 时区对齐本机")

        // Turn 1 with placeholder accepts first generated title
        val placeholderState = stateWith(title = "新会话", items = listOf(turn1Item))
        assertEquals(
            "移植 Codex App 浏览器",
            ConversationTitlePolicy.resolveIncomingAcpTitle(placeholderState, "移植 Codex App 浏览器", explicit = false),
        )

        // Turn 1 with raw first-prompt preview accepts first AI summary once
        val previewState = stateWith(
            title = "帮我移植 Codex App 浏览器",
            preview = "帮我移植 Codex App 浏览器",
            items = listOf(turn1Item),
        )
        assertEquals(
            "移植 Codex App 浏览器",
            ConversationTitlePolicy.resolveIncomingAcpTitle(previewState, "移植 Codex App 浏览器", explicit = false),
        )

        // Once settled to a generated or custom title, subsequent automatic updates are rejected
        val settledTurn1 = stateWith(
            title = "移植 Codex App 浏览器",
            preview = "帮我移植 Codex App 浏览器",
            items = listOf(turn1Item),
        )
        assertNull(
            ConversationTitlePolicy.resolveIncomingAcpTitle(settledTurn1, "二次飘移标题", explicit = false),
        )

        // Turn 2+ unconditionally rejects automatic title drift
        val turn2State = stateWith(
            title = "帮我移植 Codex App 浏览器",
            preview = "帮我移植 Codex App 浏览器",
            items = listOf(turn1Item, turn2Item),
        )
        assertNull(
            ConversationTitlePolicy.resolveIncomingAcpTitle(turn2State, "Linux 环境时区优化", explicit = false),
        )

        // Explicit user rename ALWAYS succeeds even on Turn 2+
        assertEquals(
            "手动重命名标题",
            ConversationTitlePolicy.resolveIncomingAcpTitle(turn2State, "手动重命名标题", explicit = true),
        )
    }

    @Test
    fun mergeTitleNeverDowngradesSettledTitleToPlaceholder() {
        assertEquals(
            "移植 Codex App 浏览器",
            ConversationTitlePolicy.mergeTitle("新会话", "移植 Codex App 浏览器", "移植 Codex App 浏览器"),
        )
        assertEquals(
            "刚重命名的标题",
            ConversationTitlePolicy.mergeTitle("旧标题", "旧标题", "刚重命名的标题"),
        )
        assertEquals(
            "服务端首个标题",
            ConversationTitlePolicy.mergeTitle("服务端首个标题", "新会话", "新会话"),
        )
    }

    @Test
    fun claudeRefreshPinsFirstTitleAndBlocksSummaryDriftOnReopen() {
        // Turn 1 completes: no customTitle yet -> accept summary and pin once
        val turn1 = ConversationTitlePolicy.decideClaudeRefresh(
            previousTitle = "帮我实现登录",
            infoCustomTitle = null,
            resolvedInfoTitle = "实现用户登录模块",
            infoFirstPrompt = "帮我实现登录",
            pinIfMissing = true,
            alreadyPinned = false,
        )
        assertEquals("实现用户登录模块", turn1.updatedTitle)
        assertEquals("实现用户登录模块", turn1.titleToPin)

        // Reopen existing session without customTitle: keep settled previousTitle, ignore drifted summary, and pin previousTitle
        val reopen = ConversationTitlePolicy.decideClaudeRefresh(
            previousTitle = "实现用户登录模块",
            infoCustomTitle = null,
            resolvedInfoTitle = "修复构建脚本报错",
            infoFirstPrompt = "帮我实现登录",
            pinIfMissing = false,
            alreadyPinned = false,
        )
        assertNull(reopen.updatedTitle)
        assertEquals("实现用户登录模块", reopen.titleToPin)

        // Session with authoritative customTitle always follows customTitle without re-pinning
        val explicit = ConversationTitlePolicy.decideClaudeRefresh(
            previousTitle = "实现用户登录模块",
            infoCustomTitle = "认证重构专场",
            resolvedInfoTitle = "认证重构专场",
            infoFirstPrompt = "帮我实现登录",
            pinIfMissing = false,
            alreadyPinned = false,
        )
        assertEquals("认证重构专场", explicit.updatedTitle)
        assertNull(explicit.titleToPin)
    }
}
