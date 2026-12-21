package com.galiais.agent

import com.galiais.agent.engine.AgentCapabilities
import com.galiais.agent.engine.AgentCatalog
import com.galiais.agent.engine.AgentProfile
import com.galiais.agent.engine.BackgroundTaskEntry
import com.galiais.agent.engine.BotApproval
import com.galiais.agent.engine.BotWorkspacePolicy
import com.galiais.agent.engine.BuiltInAgents
import com.galiais.agent.engine.ContextCategoryRow
import com.galiais.agent.engine.ContextGridCell
import com.galiais.agent.engine.ContextUsageBreakdown
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationOptions
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.GuardianDeniedAction
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.acpFileDiffs
import com.galiais.agent.engine.botApprovals
import com.galiais.agent.engine.isNativePermissionBotEngine
import com.galiais.agent.engine.supportsBotWorkspace
import com.galiais.agent.ui.ToolCallKind
import com.galiais.agent.ui.builtInSlashCommands
import com.galiais.agent.ui.describeToolCall
import com.galiais.agent.ui.isHighRiskApprovalRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentParityModelTest {
    @Test
    fun capabilitiesReflectThreeAgentParity() {
        assertTrue(AgentCapabilities.CODEX.modes)
        assertTrue(AgentCapabilities.CLAUDE.archive)
        assertTrue(BuiltInAgents.ANTIGRAVITY.capabilities.fork)
        assertTrue(BuiltInAgents.ANTIGRAVITY.capabilities.archive)
        assertTrue(AgentCatalog.capabilitiesOf(EngineKind.of("antigravity")).fork)
        assertTrue(BuiltInAgents.PI.capabilities.steer)
        assertTrue(BuiltInAgents.ALL.all { it.capabilities.steer })
    }

    @Test
    fun unifiedSlashCommandsCoverAllThreeEngines() {
        val universal = setOf("usage", "context", "fork", "compact", "queue", "rewind", "clear", "artifact", "agents", "add-dir", "doctor", "tui", "archive", "review", "diff", "preview", "export")
        val codexCmds = builtInSlashCommands(EngineKind.CODEX).map { it.name }.toSet()
        assertTrue((universal + setOf("tasks", "memory", "plan")).all { it in codexCmds })

        val claudeCmds = builtInSlashCommands(EngineKind.CLAUDE).map { it.name }.toSet()
        assertTrue((universal + setOf("tasks", "reload", "plan")).all { it in claudeCmds })

        val agyCmds = builtInSlashCommands(EngineKind.of("antigravity")).map { it.name }.toSet()
        assertTrue((universal + setOf("plan")).all { it in agyCmds })

        val piCmds = builtInSlashCommands(EngineKind.PI).map { it.name }.toSet()
        assertTrue(universal.all { it in piCmds })

        val ocCmds = builtInSlashCommands(EngineKind.of("opencode2")).map { it.name }.toSet()
        assertTrue((universal + setOf("plan")).all { it in ocCmds })

        val ompCmds = builtInSlashCommands(EngineKind.of("omp")).map { it.name }.toSet()
        assertTrue((universal + setOf("plan")).all { it in ompCmds })
    }

    @Test
    fun piOpenCodeAndOmpFullParityAcrossProfilesBotsDiffsAndTools() {
        val oc = EngineKind.of("opencode2")
        val omp = EngineKind.of("omp")
        val pi = EngineKind.PI

        // Profiles & clone prefix routing
        assertFalse(AgentCatalog.isClonedProfile("opencode2"))
        assertFalse(AgentCatalog.isClonedProfile("omp"))
        assertTrue(AgentCatalog.isClonedProfile("oc_dev1"))
        assertTrue(AgentCatalog.isClonedProfile("omp_dev1"))
        assertEquals("opencode2", AgentCatalog.baseEngineOf("oc_dev1"))
        assertEquals("omp", AgentCatalog.baseEngineOf("omp_dev1"))
        assertTrue(AgentProfile.matchesEngine(AgentProfile.newProfileId("opencode2"), "opencode2"))
        assertTrue(AgentProfile.matchesEngine(AgentProfile.newProfileId("omp"), "omp"))
        assertEquals("OpenCode", AgentProfile.baseEngineLabel("opencode2"))
        assertEquals("OMP", AgentProfile.baseEngineLabel("omp"))

        // Short session links
        val ocKey = ConversationKey(oc, "12345678-1234-1234-1234-1234567890ab")
        val ompKey = ConversationKey(omp, "abcdef12-1234-1234-1234-1234567890ab")
        assertEquals("sb://s/oc/12345678", ocKey.shortSessionLink)
        assertEquals("sb://s/omp/abcdef12", ompKey.shortSessionLink)
        assertEquals(oc, ConversationKey.parseSessionLink("sb://s/oc/12345678")?.engine)
        assertEquals(omp, ConversationKey.parseSessionLink("sb://s/omp/abcdef12")?.engine)

        // Bot workspace & approval parity
        assertTrue(pi.isNativePermissionBotEngine)
        assertFalse(oc.isNativePermissionBotEngine)
        assertFalse(omp.isNativePermissionBotEngine)
        assertTrue(oc.supportsBotWorkspace(BotWorkspacePolicy.DIRECT_WORKSPACE))
        assertTrue(oc.supportsBotWorkspace(BotWorkspacePolicy.ISOLATED_WORKTREE))
        assertTrue(omp.supportsBotWorkspace(BotWorkspacePolicy.DIRECT_WORKSPACE))
        assertTrue(omp.supportsBotWorkspace(BotWorkspacePolicy.ISOLATED_WORKTREE))
        assertTrue(BotApproval.FULL_ACCESS in oc.botApprovals(BotWorkspacePolicy.DIRECT_WORKSPACE))
        assertTrue(BotApproval.FULL_ACCESS in omp.botApprovals(BotWorkspacePolicy.DIRECT_WORKSPACE))

        // OpenCode camelCase diffs
        val diffs = acpFileDiffs(
            "edit",
            JSONObject().put("filePath", "src/a.kt").put("oldString", "val a = 1").put("newString", "val a = 2"),
            emptyList(),
        )
        assertEquals(1, diffs.size)
        assertEquals("src/a.kt", diffs[0].path)
        assertTrue(diffs[0].diff.contains("-val a = 1") && diffs[0].diff.contains("+val a = 2"))

        // High-risk dwell & tool normalization
        val execReq = PendingRequest.ToolApproval(
            engine = oc,
            requestId = "r1",
            conversation = ocKey,
            toolName = "shell_exec",
            input = JSONObject().put("command", "rm -rf /tmp/x"),
            changes = emptyList(),
            reason = "execute",
        )
        assertTrue(isHighRiskApprovalRequest(execReq))
        assertEquals(ToolCallKind.PLAN_TODO, describeToolCall("enter_plan_mode", "{}").kind)
        assertEquals(ToolCallKind.PLAN_TODO, describeToolCall("exit_plan_mode", "{}").kind)
        assertEquals(ToolCallKind.SEARCH_CODE, describeToolCall("ast_grep", """{"pattern":"foo"}""").kind)
        assertEquals(ToolCallKind.EDIT_FILE, describeToolCall("ast_edit", """{"path":"a.ts"}""").kind)
        assertEquals("向用户提问", describeToolCall("question", """{"question":"Proceed?"}""").badge)
    }

    @Test
    fun parityStateModelsSupportDynamicModesTasksGridAndGuardian() {
        val opts = ConversationOptions.fromJson(
            JSONObject()
                .put("version", 1)
                .put("collaborationMode", "pair-review")
                .put("permissionMode", "plan"),
        )
        assertEquals("pair-review", opts.collaborationMode)

        val breakdown = ContextUsageBreakdown(
            engine = EngineKind.CLAUDE,
            model = "claude-sonnet-4-6",
            totalTokens = 45_000,
            maxTokens = 200_000,
            percentage = 22.5,
            categories = listOf(
                ContextCategoryRow("system_prompt", "系统提示词", 8_000, "used", "#6366F1"),
                ContextCategoryRow("free_space", "剩余可用窗口", 155_000, "free"),
            ),
            gridRows = listOf(listOf(ContextGridCell("system_prompt", "#6366F1", "used"))),
        )
        assertEquals(1, breakdown.gridRows.size)

        val st = ConversationState(
            summary = ConversationSummary(
                key = ConversationKey(EngineKind.CLAUDE, "s1"),
                title = "t",
                preview = "",
                cwd = "/home/agent/workspace",
                updatedAt = 1L,
                tag = "release",
                gitBranch = "main",
            ),
            backgroundTasks = listOf(BackgroundTaskEntry("task-1", "Run build", "gradle", "running")),
            guardianDenied = GuardianDeniedAction("rev-1", "rm -rf", "high", "destructive"),
            claudeAccountSummary = "dev@example.com / MAX",
            fastModeDisabledReason = "plan unsupported",
        )
        assertEquals("release", st.summary.tag)
        assertEquals("main", st.summary.gitBranch)
        assertEquals(1, st.backgroundTasks.size)
        assertEquals("rev-1", st.guardianDenied?.reviewId)
    }

    @Test
    fun capabilitiesExposeSteerProtocolCompactsInlineAndEffortFromAdvertised() {
        assertEquals("steering-request", BuiltInAgents.CODEX.capabilities.steerProtocol)
        assertTrue(BuiltInAgents.CODEX.capabilities.compactsInline)
        assertFalse(BuiltInAgents.CODEX.capabilities.effortFromAdvertised)

        assertEquals("steering-request", BuiltInAgents.CLAUDE.capabilities.steerProtocol)
        assertTrue(BuiltInAgents.CLAUDE.capabilities.compactsInline)
        assertFalse(BuiltInAgents.CLAUDE.capabilities.effortFromAdvertised)

        assertEquals("pi-rpc", BuiltInAgents.PI.capabilities.steerProtocol)
        assertTrue(BuiltInAgents.PI.capabilities.compactsInline)
        assertTrue(BuiltInAgents.PI.capabilities.effortFromAdvertised)

        assertEquals("steering-request", BuiltInAgents.ANTIGRAVITY.capabilities.steerProtocol)
        assertFalse(BuiltInAgents.ANTIGRAVITY.capabilities.compactsInline)
        assertTrue(BuiltInAgents.ANTIGRAVITY.capabilities.effortFromAdvertised)

        assertEquals("concurrent-prompt", BuiltInAgents.OPENCODE2.capabilities.steerProtocol)
        assertFalse(BuiltInAgents.OPENCODE2.capabilities.compactsInline)
        assertTrue(BuiltInAgents.OPENCODE2.capabilities.effortFromAdvertised)

        assertEquals("steering-request", BuiltInAgents.OMP.capabilities.steerProtocol)
        assertFalse(BuiltInAgents.OMP.capabilities.compactsInline)
        assertTrue(BuiltInAgents.OMP.capabilities.effortFromAdvertised)

        // Default / unknown fail-closed semantics & JSON round-trip
        val defaults = AgentCapabilities()
        assertEquals("interrupt-continue", defaults.steerProtocol)
        assertFalse(defaults.compactsInline)
        assertFalse(defaults.effortFromAdvertised)

        val roundTrip = AgentCapabilities.fromJson(BuiltInAgents.PI.capabilities.toJson())
        assertEquals("pi-rpc", roundTrip.steerProtocol)
        assertTrue(roundTrip.compactsInline)
        assertTrue(roundTrip.effortFromAdvertised)
    }
}
