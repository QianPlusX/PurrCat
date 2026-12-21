package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.DelegationApprovalSnapshot
import com.galiais.agent.engine.DelegationOverride
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.FileDiff
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.MAX_CONCURRENT_DELEGATIONS_PER_PARENT
import com.galiais.agent.engine.MAX_DELEGATION_TASK_CHARS
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.SettingsState
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.cleanDelegationText
import com.galiais.agent.engine.formatDelegationDuration
import com.galiais.agent.engine.formatDelegationResultForParent
import com.galiais.agent.engine.normalizeDelegationEffort
import com.galiais.agent.engine.resolveDelegationLaunchConfig
import com.galiais.agent.engine.resolveDelegationProviderId
import com.galiais.agent.engine.shouldAutoApproveDelegation
import com.galiais.agent.engine.summarizeDelegationChildProgress
import com.galiais.agent.engine.validateDelegationRequest
import com.galiais.agent.ui.findTurnSearchMatches
import com.galiais.agent.ui.groupIntoTurnBlocks
import com.galiais.agent.ui.turnActivityLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DelegationCoordinatorTest {
    private val antigravity = EngineKind.of("antigravity")
    private val parentKey = ConversationKey(antigravity, "parent-1")
    private val childKey = ConversationKey(EngineKind.CODEX, "child-1")

    private fun stateOf(
        key: ConversationKey,
        items: List<TimelineItem> = emptyList(),
        running: Boolean = true,
        approvalPolicy: String? = null,
        permissionMode: String = "default",
        focusText: String? = null,
    ) = ConversationState(
        summary = ConversationSummary(key, "测试会话", "", "/home/agent/workspace", 1L),
        items = items,
        running = running,
        approvalPolicy = approvalPolicy,
        permissionMode = permissionMode,
        focusText = focusText,
    )

    @Test
    fun validateAllowsParallelAndLongTasksAndBlocksGrandchildrenAndInvalidFields() {
        assertNull(
            validateDelegationRequest(
                delegationEnabled = true,
                parent = parentKey,
                parentIsChild = false,
                targetAvailable = true,
                task = "a".repeat(MAX_DELEGATION_TASK_CHARS),
                activeCountForParent = MAX_CONCURRENT_DELEGATIONS_PER_PARENT - 1,
                rawEffort = "MAX",
                resumeSessionId = "child_session-01.abc",
            ),
        )
        assertNotNull(
            validateDelegationRequest(
                delegationEnabled = false,
                parent = parentKey,
                parentIsChild = false,
                targetAvailable = true,
                task = "run tests",
                activeCountForParent = 0,
            ),
        )
        assertNotNull(
            validateDelegationRequest(
                delegationEnabled = true,
                parent = parentKey,
                parentIsChild = true,
                targetAvailable = true,
                task = "nested",
                activeCountForParent = 0,
            ),
        )
        assertNotNull(
            validateDelegationRequest(
                delegationEnabled = true,
                parent = parentKey,
                parentIsChild = false,
                targetAvailable = true,
                task = "run tests",
                activeCountForParent = MAX_CONCURRENT_DELEGATIONS_PER_PARENT,
            ),
        )
        assertNotNull(
            validateDelegationRequest(
                delegationEnabled = true,
                parent = parentKey,
                parentIsChild = false,
                targetAvailable = true,
                task = "a".repeat(MAX_DELEGATION_TASK_CHARS + 1),
                activeCountForParent = 0,
            ),
        )
        assertNotNull(
            validateDelegationRequest(
                delegationEnabled = true,
                parent = parentKey,
                parentIsChild = false,
                targetAvailable = true,
                task = "run tests",
                activeCountForParent = 0,
                rawEffort = "extreme",
            ),
        )
        assertNotNull(
            validateDelegationRequest(
                delegationEnabled = true,
                parent = parentKey,
                parentIsChild = false,
                targetAvailable = true,
                task = "run tests",
                activeCountForParent = 0,
                resumeSessionId = "../escape",
            ),
        )
    }

    @Test
    fun normalizationCleansEffortAndDescriptionStrings() {
        assertEquals("max", normalizeDelegationEffort("  MAX "))
        assertEquals("xhigh", normalizeDelegationEffort("xHigh"))
        assertEquals("ultra", normalizeDelegationEffort("ultra"))
        assertNull(normalizeDelegationEffort("inherit"))
        assertNull(normalizeDelegationEffort("extreme"))
        assertNull(normalizeDelegationEffort("   "))
        assertEquals("审查 API 改动", cleanDelegationText("  审查\n  API\t改动  ", 120))
        assertEquals("12345", cleanDelegationText("123456789", 5))
        assertNull(cleanDelegationText("   ", 20))
    }

    @Test
    fun autoApproveRespectsClaudeTrustInvariantAndParentBypassModes() {
        val cwd = "/home/agent/workspace/project"
        val untrusted = SettingsState(trustedProjects = emptySet())
        val trusted = SettingsState(trustedProjects = setOf(cwd))
        val agyBypass = stateOf(parentKey, permissionMode = "bypass")
        val agyDefault = stateOf(parentKey, permissionMode = "default")
        val codexNever = stateOf(ConversationKey(EngineKind.CODEX, "c1"), approvalPolicy = "never")
        val claudeBypass = stateOf(ConversationKey(EngineKind.CLAUDE, "cl1"), permissionMode = "bypassPermissions")

        // Claude 目标在未信任目录上即使开启了 bypass 或会话免确认也必须拦截询问
        assertFalse(shouldAutoApproveDelegation(antigravity, agyBypass, untrusted, EngineKind.CLAUDE, cwd, sessionAutoApproved = true))
        assertTrue(shouldAutoApproveDelegation(antigravity, agyBypass, trusted, EngineKind.CLAUDE, cwd, sessionAutoApproved = false))
        assertTrue(shouldAutoApproveDelegation(antigravity, agyDefault, trusted, EngineKind.CLAUDE, cwd, sessionAutoApproved = true))
        assertFalse(shouldAutoApproveDelegation(antigravity, agyDefault, trusted, EngineKind.CLAUDE, cwd, sessionAutoApproved = false))

        // 非 Claude 目标在完全访问或会话授权下可直接放行（含同引擎隔离派生）
        assertTrue(shouldAutoApproveDelegation(antigravity, agyBypass, untrusted, antigravity, cwd, sessionAutoApproved = false))
        assertTrue(shouldAutoApproveDelegation(EngineKind.CODEX, codexNever, untrusted, EngineKind.CODEX, cwd, sessionAutoApproved = false))
        assertTrue(shouldAutoApproveDelegation(EngineKind.CLAUDE, claudeBypass, untrusted, EngineKind.CODEX, cwd, sessionAutoApproved = false))
        assertFalse(shouldAutoApproveDelegation(antigravity, agyDefault, untrusted, EngineKind.CODEX, cwd, sessionAutoApproved = false))
    }

    @Test
    fun providerResolutionMatchesDefaultOrCompatibleCustomProvider() {
        val openaiProvider = CustomProvider(
            id = "p-openai",
            name = "OpenAI Custom",
            baseUrl = "https://example.com/v1",
            protocol = ProviderProtocol.OPENAI_RESPONSES,
            authMode = ProviderAuthMode.BEARER,
            models = listOf("gpt-6-astra", "gpt-5.4"),
            enabled = true,
        )
        val anthropicOnly = CustomProvider(
            id = "p-anthropic",
            name = "Anthropic Only",
            baseUrl = "https://anthropic.example.com",
            protocol = ProviderProtocol.ANTHROPIC_MESSAGES,
            authMode = ProviderAuthMode.X_API_KEY,
            models = listOf("claude-opus-4-6"),
            enabled = true,
        )
        val disabled = CustomProvider(
            id = "p-disabled",
            name = "Disabled",
            baseUrl = "https://disabled.example.com/v1",
            protocol = ProviderProtocol.OPENAI_RESPONSES,
            authMode = ProviderAuthMode.BEARER,
            models = listOf("gpt-disabled"),
            enabled = false,
        )
        val settings = SettingsState(
            providers = listOf(openaiProvider, anthropicOnly, disabled),
            agentProviders = mapOf("codex" to "p-openai"),
        )
        assertNull(resolveDelegationProviderId(settings, EngineKind.CODEX, null))
        assertEquals("p-openai", resolveDelegationProviderId(settings, EngineKind.CODEX, "gpt-6-astra"))
        // Codex 不兼容 ANTHROPIC_MESSAGES 协议服务商
        assertNull(resolveDelegationProviderId(settings, EngineKind.CODEX, "claude-opus-4-6"))
        assertEquals("p-anthropic", resolveDelegationProviderId(settings, EngineKind.CLAUDE, "claude-opus-4-6"))
        assertNull(resolveDelegationProviderId(settings, EngineKind.CODEX, "gpt-disabled"))
    }

    @Test
    fun childProgressCountsOnlyCurrentTurnAndPrioritizesApprovalState() {
        val priorTurn = listOf(
            TimelineItem.UserMessage("u1", "old"),
            TimelineItem.CommandRun("c0", "ls", null, "", 0, ItemStatus.COMPLETED),
            TimelineItem.FileEdit("f0", listOf(FileDiff("old.kt", "update", "")), ItemStatus.COMPLETED),
        )
        val currentTurn = listOf(
            TimelineItem.UserMessage("u2", "follow-up"),
            TimelineItem.ToolCall("t1", "read_file", "{}", "ok", ItemStatus.COMPLETED),
            TimelineItem.FileEdit("f1", listOf(FileDiff("a.kt", "update", ""), FileDiff("b.kt", "update", "")), ItemStatus.COMPLETED),
            TimelineItem.FileEdit("f2", listOf(FileDiff("a.kt", "update", "")), ItemStatus.COMPLETED),
            TimelineItem.CommandRun("c1", "bash gradlew test", null, "", null, ItemStatus.RUNNING),
        )
        val childState = stateOf(childKey, items = priorTurn + currentTurn, running = true)

        val runningTelemetry = summarizeDelegationChildProgress(childState, baselineItemCount = priorTurn.size, awaitingApproval = false)
        assertEquals(4, runningTelemetry.toolCount)
        assertEquals(2, runningTelemetry.fileEditCount)
        assertEquals("正在运行：bash gradlew test", runningTelemetry.liveActivity)
        assertFalse(runningTelemetry.awaitingApproval)

        val approvalTelemetry = summarizeDelegationChildProgress(childState, baselineItemCount = priorTurn.size, awaitingApproval = true)
        assertEquals("等待审批确认", approvalTelemetry.liveActivity)
        assertTrue(approvalTelemetry.awaitingApproval)
    }

    @Test
    fun durationAndParentResultFormattingIncludeResumeHintAndBoundOutput() {
        assertEquals("42s", formatDelegationDuration(42_500L))
        assertEquals("3m 5s", formatDelegationDuration(185_000L))
        assertEquals("2h 1m 9s", formatDelegationDuration((2 * 3600 + 69) * 1000L))

        val huge = "x".repeat(65_000)
        val (cardText, replyText) = formatDelegationResultForParent(
            target = EngineKind.CODEX,
            child = childKey,
            rawResult = huge,
            durationMs = 125_000L,
            toolCount = 7,
            fileEditCount = 3,
        )
        assertTrue(cardText.contains("已截断"))
        assertTrue(replyText.contains("session_id=child-1"))
        assertTrue(replyText.contains("resume_session_id=\"child-1\""))
        assertTrue(replyText.contains("耗时=2m 5s"))
        assertTrue(replyText.contains("工具=7"))
        assertTrue(replyText.contains("文件=3"))
    }

    @Test
    fun activityStatusAndChatSearchHandleParallelDelegationsAndDescriptions() {
        val d1 = TimelineItem.Delegation(
            id = "del-1",
            target = EngineKind.CODEX,
            task = "审查协议实现",
            child = childKey,
            result = null,
            status = ItemStatus.RUNNING,
            description = "协议并发审查",
            liveActivity = "正在运行：node self-test.mjs",
        )
        val d2 = TimelineItem.Delegation(
            id = "del-2",
            target = EngineKind.CLAUDE,
            task = "核对 UI 布局",
            child = ConversationKey(EngineKind.CLAUDE, "child-2"),
            result = null,
            status = ItemStatus.RUNNING,
            description = "UI 审查",
            awaitingApproval = true,
        )

        val singleBlock = groupIntoTurnBlocks(listOf(TimelineItem.UserMessage("u1", "start"), d1), emptyMap(), running = true).last()
        assertEquals("子代理 Codex · 正在运行：node self-test.mjs", turnActivityLabel(singleBlock, null, false))

        val parallelBlock = groupIntoTurnBlocks(listOf(TimelineItem.UserMessage("u1", "start"), d1, d2.copy(awaitingApproval = false)), emptyMap(), running = true).last()
        assertEquals("2 个子代理并行执行中", turnActivityLabel(parallelBlock, null, false))

        val waitingBlock = groupIntoTurnBlocks(listOf(TimelineItem.UserMessage("u1", "start"), d1, d2), emptyMap(), running = true).last()
        assertEquals("子代理等待审批 · Claude Code", turnActivityLabel(waitingBlock, null, false))

        val matches = findTurnSearchMatches(listOf(singleBlock), "协议并发审查")
        assertEquals(1, matches.size)
        assertEquals("del-1", matches.first().itemId)
    }

    @Test
    fun readOnlyDelegationForcesLeastPrivilegeAcrossAllEnginesAndNeverInheritsBypass() {
        val cwd = "/home/agent/workspace/project"
        val trustedSettings = SettingsState(trustedProjects = setOf(cwd), approvalPolicy = "never")
        val codexFullParent = stateOf(ConversationKey(EngineKind.CODEX, "p-cx"), approvalPolicy = "never")
        val claudeFullParent = stateOf(ConversationKey(EngineKind.CLAUDE, "p-cl"), permissionMode = "bypassPermissions")
        val openCodeEngine = EngineKind.of("opencode2")
        val openCodeFullParent = stateOf(ConversationKey(openCodeEngine, "p-oc"), permissionMode = "build").copy(bypassPermissions = true)

        val codexRo = resolveDelegationLaunchConfig(
            from = EngineKind.CODEX, parentState = codexFullParent, settings = trustedSettings,
            resolvedCwd = cwd, explicitTarget = EngineKind.CODEX, readOnly = true,
        )
        assertTrue(codexRo.readOnly)
        assertEquals("read-only", codexRo.permissionMode)
        assertEquals("read-only", codexRo.sandboxMode)
        assertEquals("plan", codexRo.collaborationMode)
        assertFalse(codexRo.bypassPermissions)

        val claudeRo = resolveDelegationLaunchConfig(
            from = EngineKind.CLAUDE, parentState = claudeFullParent, settings = trustedSettings,
            resolvedCwd = cwd, explicitTarget = EngineKind.CLAUDE, readOnly = true,
        )
        assertTrue(claudeRo.readOnly)
        assertEquals("plan", claudeRo.permissionMode)
        assertFalse(claudeRo.bypassPermissions)

        val openCodeRo = resolveDelegationLaunchConfig(
            from = openCodeEngine, parentState = openCodeFullParent, settings = trustedSettings,
            resolvedCwd = cwd, explicitTarget = openCodeEngine, readOnly = true,
        )
        assertTrue(openCodeRo.readOnly)
        assertEquals("plan", openCodeRo.permissionMode)
        assertFalse(openCodeRo.bypassPermissions)

        // Approval snapshot edits must preserve readOnly and never escalate to bypass
        val snapshot = DelegationApprovalSnapshot(
            from = EngineKind.CLAUDE, parent = claudeFullParent, settings = trustedSettings,
            cwd = cwd, original = claudeRo, resuming = false, readOnly = true,
        )
        val editedToCodex = snapshot.edited(DelegationOverride(agentId = "codex"))
        assertTrue(editedToCodex.readOnly)
        assertEquals("read-only", editedToCodex.permissionMode)
        assertEquals("read-only", editedToCodex.sandboxMode)
        assertFalse(editedToCodex.bypassPermissions)

        val pendingReq = PendingRequest.Delegation(
            engine = EngineKind.CLAUDE, requestId = "r1", conversation = parentKey,
            target = EngineKind.CODEX, task = "audit", cwd = cwd, readOnly = true,
        )
        assertTrue(pendingReq.readOnly)
    }
}
