package com.galiais.agent

import com.galiais.agent.engine.RateLimitSummary
import com.galiais.agent.engine.mergeCodexSearchMetadata
import com.galiais.agent.engine.claudeToolResultText
import com.galiais.agent.engine.buildCodexGuardianAssessmentEvent
import com.galiais.agent.engine.extractClaudeCacheWrite1h
import com.galiais.agent.engine.formatClaudePermissionDenials
import com.galiais.agent.engine.formatClaudeResultNotice
import com.galiais.agent.engine.formatClaudeStartupFailure
import com.galiais.agent.engine.formatClaudeTaskTypePrefix
import com.galiais.agent.engine.formatClaudeTerminalReason
import com.galiais.agent.engine.formatCodexPlanType
import com.galiais.agent.engine.formatCodexTurnError
import com.galiais.agent.engine.inferModelContextWindow
import com.galiais.agent.engine.isClaudeMissingConversation
import com.galiais.agent.engine.claudeAuthRetryStatus
import com.galiais.agent.engine.isClaudeExternalAuth
import com.galiais.agent.engine.claudeSyntheticGoalNotice
import com.galiais.agent.engine.ClaudeGoalChangeKind
import com.galiais.agent.engine.parseClaudeGoalChange
import com.galiais.agent.engine.parseClaudeGoalCheck
import com.galiais.agent.engine.formatClaudeHookOutcomeNotice
import com.galiais.agent.engine.isClaudeAbortedTerminalReason
import com.galiais.agent.engine.mergeClaudeSessionList
import com.galiais.agent.engine.isCodexAuthenticationFailure
import com.galiais.agent.engine.parseCodexGoalStatus
import com.galiais.agent.engine.setCodexThreadNameWithRolloutRetry
import com.galiais.agent.engine.parseClaudeCompactionBoundary
import com.galiais.agent.engine.parseClaudeLocalCommandOutput
import com.galiais.agent.engine.parseClaudeStopHookFeedback
import com.galiais.agent.engine.sanitizeClaudePermissionText
import com.galiais.agent.engine.parseClaudeCommandMessageText
import com.galiais.agent.engine.hasUncheckedClaudeActions
import com.galiais.agent.engine.claudeUserMessage
import com.galiais.agent.engine.isClaudeTaskNotificationFrame
import com.galiais.agent.engine.isClaudeTaskNotificationTurnStart
import com.galiais.agent.engine.parseClaudeModelFallbackBlock
import com.galiais.agent.engine.hubSessionNeedsReloadOnReconnect
import com.galiais.agent.engine.isToggleableCodexFeatureName
import com.galiais.agent.engine.parseAntigravityUsageWindows
import com.galiais.agent.engine.parseClaudeRateLimitWindows
import com.galiais.agent.engine.parseCodexAccountSessionState
import com.galiais.agent.engine.parseCodexAccountSessions
import com.galiais.agent.engine.parseCodexBackgroundTerminals
import com.galiais.agent.engine.parseCodexDiagnosticsMetrics
import com.galiais.agent.engine.parseCodexExperimentalFeatures
import com.galiais.agent.engine.parseCodexGoalText
import com.galiais.agent.engine.parseCodexHookStarted
import com.galiais.agent.engine.parseCodexHooks
import com.galiais.agent.engine.parseCodexPlugins
import com.galiais.agent.engine.parseCodexPredictionText
import com.galiais.agent.engine.parseCodexRateLimits
import com.galiais.agent.engine.parseCodexUsageSummary
import com.galiais.agent.engine.summarizeCodexGuardianAction
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.ui.TurnBlockIncrementalCache
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentProtocolAdaptationTest {

    @Test fun monitorLifetimeIsDisplayedOnlyForAnExplicitSdkFlag() {
        val meta = JSONObject().put("tool_use_result", JSONObject().put("endsWithFinalResponse", true))
        assertEquals("监控将在调用方发出最终回复时结束\nstarted", claudeToolResultText("Monitor", "started", meta, JSONObject()))
        assertEquals("started", claudeToolResultText("Monitor", "started", JSONObject(), JSONObject()))
        assertEquals("started", claudeToolResultText("Read", "started", meta, JSONObject()))
    }

    @Test fun savedSearchSourcesStayWithTheirOriginalTurnAndItem() {
        val raw = JSONObject().put("id", "w1").put("type", "webSearch")
        val turn = JSONObject().put("id", "t1").put("items", JSONArray().put(raw))
        fun page(turnId: String, source: String, url: String) = JSONObject().put("data", JSONArray().put(JSONObject()
            .put("turnId", turnId).put("sourceItemId", source).put("record", JSONObject()
                .put("type", "webSearch").put("query", "docs")
                .put("links", JSONArray().put(JSONObject().put("url", url).put("title", "Docs"))))))
        mergeCodexSearchMetadata(turn, page("old", "w1", "https://old.invalid"))
        mergeCodexSearchMetadata(turn, page("t1", "w2", "https://other.invalid"))
        assertTrue(raw.isNull("results"))
        mergeCodexSearchMetadata(turn, page("t1", "w1", "https://docs.example"))
        mergeCodexSearchMetadata(turn, page("t1", "w1", "https://late.invalid"))
        assertEquals("docs", raw.getString("query"))
        assertEquals("Docs · https://docs.example", raw.getString("results"))
    }

    @Test
    fun bundledVersionsReflectLatestSyncedManifest() {
        assertEquals("0.177.3", BuildConfig.BUNDLED_CODEX_VERSION)
        assertEquals("2.1.346", BuildConfig.BUNDLED_CLAUDE_VERSION)
        assertEquals("1.5.29", BuildConfig.BUNDLED_ANTIGRAVITY_VERSION)
    }

    @Test
    fun codexExperimentalFeaturesIncludeCuratedStableAndDynamicBeta() {
        val data = JSONArray()
            .put(JSONObject().put("name", "memories").put("stage", "stable").put("displayName", JSONObject.NULL).put("enabled", true))
            .put(JSONObject().put("name", "multi_agent_v2").put("stage", "stable").put("enabled", false))
            .put(JSONObject().put("name", "new_beta_flag").put("stage", "beta").put("displayName", "New Beta").put("description", "desc").put("enabled", true))
            .put(JSONObject().put("name", "js_repl").put("stage", "removed").put("enabled", false))
            .put(JSONObject().put("name", "windows_sandbox").put("stage", "beta").put("displayName", "Win Sandbox").put("enabled", false))
            .put(JSONObject().put("name", "multi_agent").put("stage", "deprecated").put("enabled", false))

        val parsed = parseCodexExperimentalFeatures(data)
        val names = parsed.map { it.name }
        assertEquals(listOf("memories", "multi_agent_v2", "new_beta_flag"), names)
        assertEquals("长期记忆", parsed[0].displayName)
        assertTrue(parsed[0].enabled)
        assertFalse(isToggleableCodexFeatureName("js_repl"))
        assertFalse(isToggleableCodexFeatureName("undo"))
        assertFalse(isToggleableCodexFeatureName("windows_sandbox"))
        assertTrue(isToggleableCodexFeatureName("memories"))
    }

    @Test
    fun codexRateLimitsAndUsageParseMultiBucketAndThreadUsage() {
        val rlRes = JSONObject()
            .put("rateLimits", JSONObject()
                .put("limitId", "codex")
                .put("primary", JSONObject().put("usedPercent", 35).put("windowDurationMins", 300).put("resetsAt", 1_796_370_000L))
                .put("secondary", JSONObject().put("usedPercent", 60).put("windowDurationMins", 10080)))
            .put("rateLimitsByLimitId", JSONObject()
                .put("codex", JSONObject().put("limitId", "codex").put("primary", JSONObject().put("usedPercent", 35)))
                .put("spark", JSONObject().put("limitId", "spark").put("limitName", "GPT-5.4 Spark")
                    .put("primary", JSONObject().put("usedPercent", 12).put("windowDurationMins", 300))))
            .put("rateLimitResetCredits", JSONObject().put("availableCount", 2L))

        val windows = parseCodexRateLimits(rlRes) { ts -> if (ts < 10_000_000_000L) ts * 1000L else ts }
        assertEquals(3, windows.size)
        assertEquals(35, windows[0].usedPercent)
        assertNotNull(windows[0].resetsAt)
        assertTrue(windows[2].label.contains("GPT-5.4 Spark"))

        val usageRes = JSONObject()
            .put("summary", JSONObject()
                .put("lifetimeTokens", 2_500_000L)
                .put("peakDailyTokens", 450_000L)
                .put("currentStreakDays", 5L)
                .put("longestStreakDays", 12L))
            .put("threadUsage", JSONObject()
                .put("nativeUsageUsdMicros", 125_000L)
                .put("groups", JSONArray().put(
                    JSONObject().put("model", "gpt-5.4").put("reasoningEffort", "high").put("totalTokens", 18_500L),
                )))
        val parsed = parseCodexUsageSummary(usageRes, rlRes)
        assertEquals(0.125, parsed.sessionCostUsd ?: -1.0, 1e-6)
        assertEquals(18_500L, parsed.threadTotalTokens)
        assertTrue(parsed.breakdown.any { it.first == "可用配额重置积分" && it.second == "2 次" })
        assertTrue(parsed.breakdown.any { it.first == "账号累计 Token" && it.second == "2.50M" })
        assertTrue(parsed.breakdown.any { it.first == "gpt-5.4 · high" })
    }

    @Test
    fun codexDiagnosticsTerminalsGoalPredictionSessionsHooksPluginsAndGuardian() {
        val diag = parseCodexDiagnosticsMetrics(
            JSONObject().put("process", JSONObject().put("id", 4321).put("residentMemoryBytes", 64L * 1024 * 1024).put("physicalFootprintBytes", 48L * 1024 * 1024)),
        )
        assertTrue(diag.contains("PID" to "4321"))
        assertTrue(diag.contains("常驻内存" to "64 MB"))
        assertTrue(diag.contains("物理内存占用" to "48 MB"))

        val terms = parseCodexBackgroundTerminals(
            JSONObject().put("data", JSONArray().put(
                JSONObject().put("itemId", "it-1").put("processId", "proc-9").put("command", "npm run dev").put("cwd", "/w").put("osPid", 991).put("rssKb", 20480L),
            )),
        )
        assertEquals(1, terms.size)
        assertEquals("proc-9", terms[0].id)
        assertTrue(terms[0].status.contains("PID 991"))

        assertEquals("Ship v2", parseCodexGoalText(JSONObject().put("goal", JSONObject().put("objective", "Ship v2"))))
        assertEquals("Run tests", parseCodexPredictionText(JSONObject().put("result", JSONObject().put("type", "completed").put("text", "Run tests"))))
        assertNull(parseCodexPredictionText(JSONObject().put("result", JSONObject().put("type", "failed"))))

        val sessions = parseCodexAccountSessions(
            JSONObject().put("activeSessionId", "s1").put("sessions", JSONArray().put(
                JSONObject()
                    .put("sessionId", "s1")
                    .put("email", "dev@example.com")
                    .put("isActive", true)
                    .put("selectedWorkspaceAccountId", "ws-2")
                    .put("workspaces", JSONArray()
                        .put(JSONObject().put("accountId", "ws-1").put("name", "Personal"))
                        .put(JSONObject().put("accountId", "ws-2").put("name", "Team"))),
            )),
        )
        assertEquals(2, sessions.size)
        assertFalse(sessions[0].active)
        assertEquals("ws-1", sessions[0].accountId)
        assertTrue(sessions[1].active)
        assertEquals("ws-2", sessions[1].accountId)
        assertEquals("Team", sessions[1].workspaceName)

        val hooks = parseCodexHooks(
            JSONObject().put("data", JSONArray().put(
                JSONObject().put("cwd", "/w").put("hooks", JSONArray()
                    .put(JSONObject().put("key", "lint").put("eventName", "PostToolUse").put("handlerType", "command").put("command", "npm run lint").put("enabled", true))
                    .put(JSONObject().put("key", "notify").put("eventName", "Stop").put("handlerType", "mcpTool").put("server", "slack").put("tool", "post").put("enabled", false))),
            )),
        )
        assertEquals(2, hooks.size)
        assertEquals("PostToolUse", hooks[0].event)
        assertEquals("npm run lint", hooks[0].command)
        assertEquals("slack/post", hooks[1].command)
        assertFalse(hooks[1].enabled)

        val (hookId, hookLabel) = parseCodexHookStarted(
            JSONObject().put("run", JSONObject().put("id", "run-7").put("eventName", "PreToolUse").put("statusMessage", "Running security check")),
        )
        assertEquals("run-7", hookId)
        assertEquals("Running security check", hookLabel)

        val plugins = parseCodexPlugins(
            listRes = JSONObject().put("marketplaces", JSONArray().put(
                JSONObject().put("name", "official").put("path", JSONObject.NULL).put("plugins", JSONArray().put(
                    JSONObject()
                        .put("id", "pl-1")
                        .put("name", "github-helper")
                        .put("version", "1.2.0")
                        .put("installed", false)
                        .put("interface", JSONObject().put("displayName", "GitHub Helper").put("shortDescription", "PR tools")),
                )),
            )),
            installedRes = JSONObject().put("marketplaces", JSONArray().put(
                JSONObject().put("name", "official").put("plugins", JSONArray().put(
                    JSONObject().put("id", "pl-1").put("installed", true),
                )),
            )),
        )
        assertEquals(1, plugins.size)
        assertEquals("GitHub Helper", plugins[0].name)
        assertEquals("github-helper", plugins[0].pluginName)
        assertEquals("official", plugins[0].remoteMarketplaceName)
        assertTrue(plugins[0].installed)

        val guardianParams = JSONObject()
            .put("reviewId", "rev-42")
            .put("turnId", "turn-9")
            .put("targetItemId", "item-3")
            .put("decisionSource", "autoReview")
            .put("review", JSONObject().put("status", "denied").put("riskLevel", "high").put("rationale", "Writes outside workspace"))
            .put("action", JSONObject().put("type", "applyPatch").put("files", JSONArray().put("/etc/hosts")))
        assertEquals("修改文件：/etc/hosts", summarizeCodexGuardianAction(guardianParams.optJSONObject("action"), guardianParams.optJSONObject("review")))
        val ev = buildCodexGuardianAssessmentEvent(guardianParams)
        assertEquals("rev-42", ev.getString("id"))
        assertEquals("item-3", ev.getString("target_item_id"))
        assertEquals("apply_patch", ev.getJSONObject("action").getString("type"))
    }

    @Test
    fun claudeUsagePreciseStartupFailuresAndCacheWrite1h() {
        val rl = JSONObject()
            .put("five_hour", JSONObject().put("utilization", 18).put("utilization_precise", 17.6).put("resets_at", "2026-12-04T11:00:00Z"))
            .put("model_scoped", JSONArray().put(
                JSONObject().put("display_name", "Opus 4.6").put("utilization", 42).put("utilization_precise", 42.3).put("resets_at", "2026-12-10T00:00:00Z"),
            ))
            .put("extra_usage", JSONObject().put("is_enabled", true).put("utilization", 25.5).put("used_credits", 12.75).put("monthly_limit", 50.0).put("currency", "USD"))

        val windows = parseClaudeRateLimitWindows(rl)
        assertEquals(3, windows.size)
        assertEquals("17.6%", windows[0].formattedPercent())
        assertEquals("7 天 Opus 4.6 配额", windows[1].label)
        assertEquals("42.3%", windows[1].formattedPercent())
        assertTrue(windows[2].label.contains("12.75/50.00 USD"))

        val wholePrecise = RateLimitSummary("test", 20, null, 20.0)
        assertEquals("20%", wholePrecise.formattedPercent())

        val usage = JSONObject().put("cache_creation", JSONObject().put("ephemeral_1h_input_tokens", 12_345L))
        assertEquals(12_345L, extractClaudeCacheWrite1h(usage))

        val orgEnded = formatClaudeStartupFailure("org_signin_ended", "session expired")
        assertTrue(orgEnded.contains("请勿先退出登录"))
        assertTrue(orgEnded.contains("本地凭据和 MCP 授权"))
        val terms = formatClaudeStartupFailure("consumer_terms_review_in_terminal", "")
        assertTrue(terms.contains("claude"))
        val badCfg = formatClaudeStartupFailure(
            "config_file_invalid",
            "bad json",
            JSONObject().put("file_path", "/home/agent/.claude.json").put("backup_path", "/home/agent/.claude.json.bak"),
        )
        assertTrue(badCfg.contains("/home/agent/.claude.json"))
        assertTrue(badCfg.contains(".bak"))
        assertTrue(formatClaudeStartupFailure("session_held_by_background", "").contains("后台任务占用"))
        assertTrue(formatClaudeStartupFailure("bypass_root", "").contains("Root"))
        assertTrue(formatClaudeStartupFailure("session_held_by_background", "x").isNotBlank())
    }

    @Test
    fun codexGoalStatusFiltersPausedGoalFromActiveState() {
        assertEquals("paused", parseCodexGoalStatus(org.json.JSONObject()
            .put("goal", org.json.JSONObject().put("objective", "x").put("status", "paused"))))
        assertEquals("active", parseCodexGoalStatus(org.json.JSONObject()
            .put("goal", org.json.JSONObject().put("status", "active"))))
        assertEquals("usageLimited", parseCodexGoalStatus(org.json.JSONObject().put("status", "usageLimited")))
        assertNull(parseCodexGoalStatus(org.json.JSONObject().put("goal", org.json.JSONObject().put("objective", "x"))))
        assertNull(parseCodexGoalStatus(null))
    }

    @Test
    fun claudeExternalAuthDetectedFromApiKeySource() {
        assertFalse(isClaudeExternalAuth(null, null))
        assertTrue(isClaudeExternalAuth("custom-provider", null))
        assertTrue(isClaudeExternalAuth(null, "ANTHROPIC_API_KEY"))
        assertTrue(isClaudeExternalAuth(null, "apiKeyHelper"))
        assertFalse(isClaudeExternalAuth(null, "none"))
    }

    @Test
    fun stopHookFeedbackBecomesStatusRow() {
        assertEquals("测试未通过，请修复", parseClaudeStopHookFeedback("Stop hook feedback:\n测试未通过，请修复"))
        // exit-2 钩子会带 [命令]: 前缀，逐行剥掉。
        assertEquals("请先提交代码\n然后继续",
            parseClaudeStopHookFeedback("Stop hook feedback:\n[check.sh]: 请先提交代码\n[check.sh]: 然后继续"))
        assertNull(parseClaudeStopHookFeedback("Stop hook feedback:"))
        assertNull(parseClaudeStopHookFeedback("普通用户消息"))
        assertNull(parseClaudeStopHookFeedback(null))
    }

    @Test
    fun codexAuthFailureDetectedOnlyForUnauthorizedOr401() {
        assertTrue(isCodexAuthenticationFailure("unauthorized", null, "sign-in expired"))
        assertTrue(isCodexAuthenticationFailure(null, org.json.JSONObject().put("status", 401), "stream failed"))
        assertTrue(isCodexAuthenticationFailure(null, null, "response failed (code 401)"))
        assertFalse(isCodexAuthenticationFailure("rateLimit", org.json.JSONObject().put("status", 429), "too many"))
        assertFalse(isCodexAuthenticationFailure(null, null, "connection reset"))
    }

    @Test
    fun codexRenameRetriesOnEmptyRollout() = runBlocking {
        // 新线程首次记录未落盘时 rollout empty 拒绝，短退避重试后成功。
        var attempts = 0
        setCodexThreadNameWithRolloutRetry({
            attempts++
            if (attempts < 3) throw IllegalStateException("rollout at /home/agent/.codex is empty")
        }, "thread-1", "新标题")
        assertEquals(3, attempts)
        // 非 rollout 错误立即抛出，不做重试。
        var seen = 0
        try {
            setCodexThreadNameWithRolloutRetry({ seen++; throw IllegalStateException("thread not found") }, "t", "n")
        } catch (e: IllegalStateException) {
            assertEquals("thread not found", e.message)
        }
        assertEquals(1, seen)
    }

    @Test
    fun claudeSessionListMergesCrossWorkspaceRecords() {
        val rich = org.json.JSONObject().put("sessionId", "same-id").put("cwd", "/home/agent/workspace/vela-ide")
            .put("firstPrompt", "继续调研 Vela IDE").put("lastModified", 200L)
        val thin = org.json.JSONObject().put("sessionId", "same-id").put("lastModified", 999L)
        val other = org.json.JSONObject().put("sessionId", "other-id").put("lastModified", 100L)
        assertEquals(listOf("same-id", "other-id"),
            mergeClaudeSessionList(listOf(thin, rich, other)).map { it.getString("sessionId") })
        // 内容更完整的记录优先，即使更新时间更早。
        assertEquals("/home/agent/workspace/vela-ide",
            mergeClaudeSessionList(listOf(thin, rich)).single().getString("cwd"))
        // 同一记录重复传入时按 id 去重。
        assertEquals(1, mergeClaudeSessionList(listOf(rich, rich)).size)
    }

    @Test
    fun localCommandOutputAndCommandMessagesBecomeReadableRows() {
        val stdout = org.json.JSONObject().put("type", "system").put("subtype", "local_command")
            .put("content", "<local-command-stdout>Goal set: 调研</local-command-stdout>")
        assertEquals("Goal set: 调研" to false, parseClaudeLocalCommandOutput(stdout))
        assertEquals("boom" to true, parseClaudeLocalCommandOutput(org.json.JSONObject()
            .put("content", "<local-command-stderr>boom</local-command-stderr>")))
        assertNull(parseClaudeLocalCommandOutput(org.json.JSONObject().put("content", "plain")))
        // 展开后的斜杠命令消息恢复为「/命令 参数」，不显示 XML 标签。
        assertEquals("/goal 调研 orca",
            parseClaudeCommandMessageText("<command-name>/goal</command-name>\n<command-args>调研 orca</command-args>"))
        assertEquals("/cost", parseClaudeCommandMessageText("<command-name>/cost</command-name>"))
        assertNull(parseClaudeCommandMessageText("普通文本"))
    }

    @Test
    fun taskNotificationFramesAreNotUserMessagesAndCanStartTurns() {
        fun frame(vararg fields: Pair<String, Any>) = org.json.JSONObject().put("type", "user")
            .put("origin", org.json.JSONObject().put("kind", "task-notification"))
            .apply { fields.forEach { (k, v) -> put(k, v) } }
        assertTrue(isClaudeTaskNotificationFrame(frame()))
        assertTrue(isClaudeTaskNotificationTurnStart(frame()))
        assertFalse(isClaudeTaskNotificationTurnStart(frame("isMeta" to true)))
        assertFalse(isClaudeTaskNotificationTurnStart(frame("isSynthetic" to true)))
        assertFalse(isClaudeTaskNotificationFrame(org.json.JSONObject().put("type", "user")
            .put("origin", org.json.JSONObject().put("kind", "human"))))
        // 通知帧不建用户气泡。
        assertNull(claudeUserMessage(frame("message" to org.json.JSONObject().put("role", "user")
            .put("content", "Background task completed"))))
    }

    @Test
    fun uncheckedClaudeActionsAreWarningsNotFailures() {
        fun result(denial: org.json.JSONObject) = org.json.JSONObject().put("subtype", "success")
            .put("is_error", true).put("permission_denials", org.json.JSONArray().put(denial))
        assertTrue(hasUncheckedClaudeActions(result(org.json.JSONObject().put("auto_mode_unchecked", "Bash: rm -rf"))))
        assertFalse(hasUncheckedClaudeActions(result(org.json.JSONObject().put("tool_name", "Bash"))))
        assertFalse(hasUncheckedClaudeActions(org.json.JSONObject().put("subtype", "success").put("is_error", false)))
    }

    @Test
    fun claudeModelFallbackBlockIsVisible() {
        val fallback = parseClaudeModelFallbackBlock(org.json.JSONObject().put("type", "fallback")
            .put("from", org.json.JSONObject().put("model", "claude-opus-5-5"))
            .put("to", org.json.JSONObject().put("model", "claude-sonnet-5-5")))
        assertEquals("claude-opus-5-5" to "claude-sonnet-5-5", fallback)
        assertNull(parseClaudeModelFallbackBlock(org.json.JSONObject().put("type", "text")))
        assertNull(parseClaudeModelFallbackBlock(org.json.JSONObject().put("type", "fallback")
            .put("from", org.json.JSONObject().put("model", "same")).put("to", org.json.JSONObject().put("model", "same"))))
    }

    @Test
    fun compactionBoundaryReadsLiveAndSavedShapes() {
        val live = parseClaudeCompactionBoundary(org.json.JSONObject()
            .put("compact_metadata", org.json.JSONObject().put("trigger", "auto").put("pre_tokens", 120_000L).put("post_tokens", 18_500L)))
        assertEquals("上下文已自动压缩 · 120.0k → 18.5k tokens", live.label)
        assertEquals(18_500L, live.postTokens)
        // 保存的 transcript 用 camelCase，历史回放也要显示 token 变化。
        val saved = parseClaudeCompactionBoundary(org.json.JSONObject()
            .put("compactMetadata", org.json.JSONObject().put("trigger", "manual").put("preTokens", 50_000L).put("postTokens", 9_000L)))
        assertEquals("上下文已压缩 · 50.0k → 9.0k tokens", saved.label)
        assertEquals(9_000L, saved.postTokens)
        assertEquals("上下文已压缩", parseClaudeCompactionBoundary(org.json.JSONObject()).label)
    }

    @Test
    fun claudeAbortedTerminalReasonsAreUserStopsNotFailures() {
        assertTrue(isClaudeAbortedTerminalReason("aborted_streaming"))
        assertTrue(isClaudeAbortedTerminalReason("aborted_tools"))
        assertTrue(isClaudeAbortedTerminalReason(" ABORTED_TOOLS "))
        assertFalse(isClaudeAbortedTerminalReason("max_turns"))
        assertFalse(isClaudeAbortedTerminalReason(null))
    }

    @Test
    fun claudeHookOutcomeNoticesExplainBlockedPrompts() {
        assertEquals("提示词被 hook 拦截：危险命令", formatClaudeHookOutcomeNotice("任意文本", "blocked_by_hook", "危险命令"))
        assertEquals("提示词被 hook 停止", formatClaudeHookOutcomeNotice("x", "stopped_by_hook", null))
        assertEquals("提示词被 hook 拦截：检查未通过", formatClaudeHookOutcomeNotice("Bash operation blocked by hook: 检查未通过"))
        assertEquals("提示词被 hook 停止", formatClaudeHookOutcomeNotice("Operation stopped by hook:"))
        assertEquals("提示词被 hook 拦截：原因", formatClaudeHookOutcomeNotice("Edit operation blocked by hook: 原因\n\nOriginal prompt:\n原始提示"))
        assertNull(formatClaudeHookOutcomeNotice("普通 warning 文本"))
        assertNull(formatClaudeHookOutcomeNotice(""))
    }

    @Test
    fun claudeSyntheticGoalRepliesBecomeStatusRows() {
        fun synthetic(text: String) = org.json.JSONObject().put("type", "assistant").put("message", org.json.JSONObject()
            .put("model", "<synthetic>").put("content", org.json.JSONArray().put(org.json.JSONObject().put("type", "text").put("text", text))))
        assertEquals("已设置目标：修复登录问题", claudeSyntheticGoalNotice(synthetic("Goal set: 修复登录问题")))
        assertEquals("目标已清除", claudeSyntheticGoalNotice(synthetic("Goal cleared after an unrecoverable error (boom)")))
        assertEquals("当前没有目标", claudeSyntheticGoalNotice(synthetic("No goal set")))
        assertEquals("目标进行中：修复登录问题 (3 turns)", claudeSyntheticGoalNotice(synthetic("Goal active: 修复登录问题 (3 turns)")))
        assertEquals("目标已暂停", claudeSyntheticGoalNotice(synthetic("Goal paused: 修复登录问题")))
        assertNull(claudeSyntheticGoalNotice(synthetic("普通助手回答")))
        assertEquals("目标已完成：修复登录问题", claudeSyntheticGoalNotice(synthetic("Goal complete: 修复登录问题")))
        // 非合成模型即使文本相同也按正常回答处理。
        assertNull(claudeSyntheticGoalNotice(org.json.JSONObject().put("message", org.json.JSONObject()
            .put("model", "claude-sonnet-5-5").put("content", org.json.JSONArray().put(org.json.JSONObject().put("type", "text").put("text", "Goal set: x"))))))

        // 目标回显状态（对齐 Orca claude-thread-goal）：set/active 为活跃，cleared/paused 清空，complete 保留目标。
        val set = parseClaudeGoalChange(synthetic("Goal set: 修复登录问题"))!!
        assertEquals(ClaudeGoalChangeKind.ACTIVE, set.kind)
        assertEquals("修复登录问题", set.objective)
        val active = parseClaudeGoalChange(synthetic("Goal active: 修复登录问题 (3 turns)"))!!
        assertEquals(ClaudeGoalChangeKind.ACTIVE, active.kind)
        assertEquals("修复登录问题", active.objective)
        assertEquals("修复登录问题", parseClaudeGoalChange(synthetic("Goal active: 修复登录问题 (not yet evaluated)"))!!.objective)
        assertEquals(ClaudeGoalChangeKind.CLEARED, parseClaudeGoalChange(synthetic("No goal set"))!!.kind)
        assertEquals(ClaudeGoalChangeKind.CLEARED, parseClaudeGoalChange(synthetic("Goal cleared after an unrecoverable error (boom)"))!!.kind)
        assertEquals(ClaudeGoalChangeKind.PAUSED, parseClaudeGoalChange(synthetic("Goal paused: 修复登录问题"))!!.kind)
        assertEquals(ClaudeGoalChangeKind.COMPLETE, parseClaudeGoalChange(synthetic("Goal complete: 修复登录问题"))!!.kind)
        assertNull(parseClaudeGoalChange(synthetic("普通助手回答")))

        // Stop hook 目标检查：标签必须与当前目标一致，复合反馈不算。
        assertEquals("Still no banana.",
            parseClaudeGoalCheck("Stop hook feedback:\n[watch for banana]: Still no banana.", "watch for banana"))
        assertNull(parseClaudeGoalCheck("Stop hook feedback:\n[other]: x", "watch for banana"))
        assertNull(parseClaudeGoalCheck("Stop hook feedback:\n[watch for banana]: one\n[other]: two", "watch for banana"))
        val longGoal = "g".repeat(600)
        assertEquals("reason", parseClaudeGoalCheck(
            "Stop hook feedback:\n[" + "g".repeat(500) + "… [+100 chars]]: reason", longGoal))

        // 权限请求展示文本去掉 ANSI 转义与终端控制字符（对齐 orca claude-permission-presentation）。
        assertEquals("危险 命令", sanitizeClaudePermissionText("\u001B[31m危险\u001B[0m 命令\u0007"))
        assertEquals("标题正文", sanitizeClaudePermissionText("\u001B]0;窗口标题\u0007标题正文"))
        assertEquals(null, sanitizeClaudePermissionText("  \u001B[0m  "))
        assertEquals("plain", sanitizeClaudePermissionText("plain"))
    }

    @Test
    fun claudeAuthRetryStopsBlindAuthLoops() {
        fun retry(status: Int, attempt: Int, parent: String? = null) = org.json.JSONObject()
            .put("type", "system").put("subtype", "api_retry")
            .put("error_status", status).put("attempt", attempt)
            .apply { parent?.let { put("parent_tool_use_id", it) } }
        // 403 凭据被拒：重试无用，立即停止。
        assertEquals(403, claudeAuthRetryStatus(retry(403, 1), externalAuth = false))
        assertEquals(403, claudeAuthRetryStatus(retry(403, 1), externalAuth = true))
        // 401：给 CLI 自己刷新一次的机会，第三次仍在重试即判定盲循环。
        assertNull(claudeAuthRetryStatus(retry(401, 2), externalAuth = false))
        assertEquals(401, claudeAuthRetryStatus(retry(401, 3), externalAuth = false))
        // 外部认证（自定义服务商）的 401 可能是瞬态网关错误，不中断。
        assertNull(claudeAuthRetryStatus(retry(401, 3), externalAuth = true))
        // 子代理帧不影响主轮次判定。
        assertNull(claudeAuthRetryStatus(retry(401, 5, parent = "toolu_1"), externalAuth = false))
        assertNull(claudeAuthRetryStatus(org.json.JSONObject().put("type", "system").put("subtype", "status"), externalAuth = false))
    }

    @Test
    fun hubReconnectReloadsOnlyPreviouslyOpenedSessions() {
        assertTrue(hubSessionNeedsReloadOnReconnect(loaded = false, itemCount = 3))
        assertFalse(hubSessionNeedsReloadOnReconnect(loaded = true, itemCount = 3))
        assertFalse(hubSessionNeedsReloadOnReconnect(loaded = false, itemCount = 0))
    }

    @Test
    fun claudeMissingConversationIsDetectedForFreshReopen() {
        assertTrue(isClaudeMissingConversation("Error: No conversation found with session ID: 2b3c4d5e-0000-0000-0000-000000000000"))
        assertTrue(isClaudeMissingConversation("startup_failure_reason=resume_target_not_found"))
        assertFalse(isClaudeMissingConversation("authentication failed"))
        assertFalse(isClaudeMissingConversation(null))
    }

    @Test
    fun antigravityUsageWindowsFilterEpochResetsAndKeepPrecisePercent() {
        val quota = JSONObject().put(
            "windows",
            JSONArray()
                .put(JSONObject().put("id", "gemini-5h").put("label", "Gemini Models · 5h").put("usedPercent", 7).put("usedPercentPrecise", 7.4).put("resetTime", "2026-12-04T10:15:57Z"))
                .put(JSONObject().put("id", "3p-5h").put("label", "Claude and GPT models · 5h").put("usedPercent", 0).put("usedPercentPrecise", 0.0).put("resetTime", "1970-01-01T00:00:00Z")),
        )
        val windows = parseAntigravityUsageWindows(quota)
        assertEquals(2, windows.size)
        assertEquals("7.4%", windows[0].formattedPercent())
        assertEquals("2026-12-04 10:15", windows[0].resetsAt)
        assertEquals("0%", windows[1].formattedPercent())
        assertNull(windows[1].resetsAt)
    }

    @Test
    fun incrementalTurnBlockCachePreservesPriorTurnsOnLargeRunningConversation() {
        val cache = TurnBlockIncrementalCache()
        val items = mutableListOf<TimelineItem>()
        for (turn in 0 until 20) {
            items += TimelineItem.UserMessage("u-$turn", "Prompt $turn")
            for (step in 0 until 8) {
                items += TimelineItem.ToolCall("t-$turn-$step", "read_file", "reading $step", "ok", com.galiais.agent.engine.ItemStatus.COMPLETED)
            }
            items += TimelineItem.AgentMessage("a-$turn", "Answer $turn", streaming = false)
        }
        items += TimelineItem.UserMessage("u-live", "Running task")
        items += TimelineItem.AgentMessage("a-live", "Partial stream", streaming = true)
        assertTrue(items.size > 160)

        val first = cache.group(items, emptyMap(), running = true)
        assertEquals(21, first.size)
        assertTrue(first.last().inProgress)

        val nextItems = items.dropLast(1) + TimelineItem.AgentMessage("a-live", "Partial stream + delta", streaming = true)
        val second = cache.group(nextItems, emptyMap(), running = true)
        assertEquals(21, second.size)
        // Prior completed turns must keep identical reference to avoid LazyColumn flicker on streaming updates
        for (i in 0 until 20) {
            assertTrue("Turn $i should be reused by reference", first[i] === second[i])
        }
        assertEquals("Partial stream + delta", second.last().finalMessage?.text)
    }

    @Test
    fun authPanelHidesAutomaticallyAfterSuccessfulLogin() {
        val running = com.galiais.agent.engine.AgentAuthState(
            agentId = "antigravity",
            running = true,
            url = "https://accounts.google.com/o/oauth2/auth",
            done = false,
            ok = null,
        )
        assertTrue(running.shouldShowPanel)

        val succeeded = running.copy(running = false, done = true, ok = true)
        assertFalse(succeeded.shouldShowPanel)

        val failed = running.copy(running = false, done = true, ok = false)
        assertTrue(failed.shouldShowPanel)

        val idle = com.galiais.agent.engine.AgentAuthState(agentId = "claude")
        assertFalse(idle.shouldShowPanel)
    }

    @Test
    fun usageScreenCacheClearQuotasResetsStaleAccountQuotaAndVersion() {
        com.galiais.agent.ui.seedUsageQuotaCacheForTest(
            JSONObject().put(
                "antigravity",
                JSONObject().put("email", "acct-a@example.com").put("fiveHourUsedPercent", 12),
            ),
            accountVersion = 3L,
        )
        com.galiais.agent.ui.invalidateUsageQuotaCache()
        val (quotas, version) = com.galiais.agent.ui.readUsageQuotaCacheForTest()
        assertNull(quotas)
        assertEquals(-1L, version)
    }

    @Test
    fun codex0179AccountSessionsErrorsPlansFeaturesAndReserveContext() {
        val snap = parseCodexAccountSessionState(
            JSONObject()
                .put("activeSessionId", "s1")
                .put("supportsChatgptAccountSwitching", true)
                .put(
                    "sessions",
                    JSONArray().put(
                        JSONObject()
                            .put("sessionId", "s1")
                            .put("email", "ops@example.com")
                            .put("selectedWorkspaceAccountId", "ws-active")
                            .put(
                                "workspaces",
                                JSONArray()
                                    .put(
                                        JSONObject()
                                            .put("accountId", "ws-active")
                                            .put("name", "GovCloud")
                                            .put("canAccessWithSession", true)
                                            .put("isDeactivated", false)
                                            .put("isFedrampCompliantWorkspace", true),
                                    )
                                    .put(
                                        JSONObject()
                                            .put("accountId", "ws-old")
                                            .put("name", "Archive")
                                            .put("canAccessWithSession", false)
                                            .put("isDeactivated", true)
                                            .put("isFedrampCompliantWorkspace", false),
                                    ),
                            ),
                    ),
                ),
        )
        assertTrue(snap.supportsChatgptAccountSwitching)
        assertEquals(2, snap.sessions.size)
        assertTrue(snap.sessions[0].active)
        assertEquals(true, snap.sessions[0].canAccessWithSession)
        assertTrue(snap.sessions[0].isFedrampCompliantWorkspace)
        assertFalse(snap.sessions[0].isDeactivated)
        assertTrue(snap.sessions[1].isDeactivated)
        assertEquals(false, snap.sessions[1].canAccessWithSession)

        assertEquals("FinServ", formatCodexPlanType("finserv"))
        assertEquals("Healthcare Consumption", formatCodexPlanType("hc_consumption"))
        assertEquals("Legal", formatCodexPlanType("law"))
        assertEquals("Pro Max", formatCodexPlanType("promax"))

        val gwErr = formatCodexTurnError(
            JSONObject().put("codexErrorInfo", "gatewaySpendLimitExceeded").put("additionalDetails", "monthly cap"),
            "Budget reached",
        )
        assertTrue(gwErr.contains("网关消费上限已触顶"))
        assertTrue(gwErr.contains("gatewaySpendLimitExceeded"))
        assertTrue(gwErr.contains("monthly cap"))

        val httpObjErr = formatCodexTurnError(
            JSONObject().put("codexErrorInfo", JSONObject().put("httpConnectionFailed", JSONObject().put("httpStatusCode", 502))),
            "upstream down",
        )
        assertTrue(httpObjErr.contains("HTTP 连接失败"))
        assertTrue(httpObjErr.contains("HTTP 502"))
        val otherErr = formatCodexTurnError(JSONObject().put("codexErrorInfo", "other"), "plain failure")
        assertFalse(otherErr.contains("[other]"))

        // P1-1 & P2-1: supportsChatgptAccountSwitching defaults to false; multi-workspace with null selectedWorkspaceAccountId is not all active
        val defaultSnap = parseCodexAccountSessionState(
            JSONObject()
                .put("activeSessionId", "s1")
                .put(
                    "sessions",
                    JSONArray().put(
                        JSONObject()
                            .put("sessionId", "s1")
                            .put(
                                "workspaces",
                                JSONArray()
                                    .put(JSONObject().put("accountId", "ws-1").put("name", "W1"))
                                    .put(JSONObject().put("accountId", "ws-2").put("name", "W2")),
                            ),
                    ),
                ),
        )
        assertFalse(defaultSnap.supportsChatgptAccountSwitching)
        assertTrue(defaultSnap.sessions.none { it.active })

        assertFalse(isToggleableCodexFeatureName("defer_environment_context"))
        val feats = parseCodexExperimentalFeatures(
            JSONArray()
                .put(JSONObject().put("name", "external_agent_memory_import").put("stage", "stable").put("enabled", true))
                .put(JSONObject().put("name", "prefer_search_mcp").put("stage", "underDevelopment").put("enabled", false))
                .put(JSONObject().put("name", "defer_environment_context").put("stage", "stable").put("enabled", false)),
        )
        assertEquals(listOf("external_agent_memory_import", "prefer_search_mcp"), feats.map { it.name })
        assertEquals(272_000L, inferModelContextWindow("gpt-reserve"))
    }

    @Test
    fun claudeSdk03346TerminalReasonsPermissionDenialsTaskTypesAndHooks() {
        assertNull(formatClaudeTerminalReason("completed"))
        assertTrue(formatClaudeTerminalReason("five_hour_line_reached")!!.contains("5 小时"))
        assertTrue(formatClaudeTerminalReason("rapid_refill_breaker")!!.contains("熔断"))
        assertTrue(formatClaudeTerminalReason("budget_exhausted")!!.contains("预算"))
        assertTrue(formatClaudeTerminalReason("tool_deferred_unavailable")!!.contains("延迟工具"))

        val denials = JSONArray().put(
            JSONObject().put("tool_name", "Bash").put("tool_use_id", "tu-1").put("auto_mode_unchecked", "no_verdict"),
        )
        val denialText = formatClaudePermissionDenials(denials)
        assertNotNull(denialText)
        assertTrue(denialText!!.contains("Bash"))
        assertTrue(denialText.contains("自动审批未得出明确判定"))

        assertEquals("后台命令", formatClaudeTaskTypePrefix("local_bash"))
        assertEquals("记忆整理任务", formatClaudeTaskTypePrefix("dream"))
        assertEquals("MCP 监听任务", formatClaudeTaskTypePrefix("monitor_mcp"))

        val nonErrStop = formatClaudeResultNotice(
            JSONObject().put("terminal_reason", "five_hour_line_reached").put("permission_denials", denials),
            failed = false,
            detail = "",
            startupFailure = null,
            retryCount = 0,
            formatNetworkReason = { it },
        )
        assertNotNull(nonErrStop)
        assertTrue(nonErrStop!!.second)
        assertTrue(nonErrStop.first.contains("5 小时"))
        assertTrue(nonErrStop.first.contains("Bash"))

        // P2-4: normal completed turn with ordinary permission_denials must not spam a trailing notice
        val normalDenial = JSONArray().put(JSONObject().put("tool_name", "Bash").put("tool_use_id", "tu-2"))
        assertNull(
            formatClaudeResultNotice(
                JSONObject().put("terminal_reason", "completed").put("permission_denials", normalDenial),
                failed = false,
                detail = "",
                startupFailure = null,
                retryCount = 0,
                formatNetworkReason = { it },
            ),
        )
        // P1-4: failed result with blank detail + auto_mode_unchecked formats concise interception notice
        val autoUncheckedFail = formatClaudeResultNotice(
            JSONObject().put("subtype", "success").put("is_error", true).put("permission_denials", denials),
            failed = true,
            detail = "",
            startupFailure = null,
            retryCount = 0,
            formatNetworkReason = { it },
        )
        assertNotNull(autoUncheckedFail)
        assertTrue(autoUncheckedFail!!.second)
        assertTrue(autoUncheckedFail.first.contains("自动审批拦截"))
        assertTrue(autoUncheckedFail.first.contains("Bash"))

        val hookEvents = com.galiais.agent.ui.HOOK_EVENT_SPECS.map { it.first }.toSet()
        assertTrue("Interrupt" in hookEvents)
        assertTrue("PreSkillShellCommand" in hookEvents)
        assertEquals(setOf("claude"), com.galiais.agent.ui.HOOK_EVENT_TARGETS["PreSkillShellCommand"])
        assertEquals(setOf("codex", "claude"), com.galiais.agent.ui.HOOK_EVENT_TARGETS["Interrupt"])
        assertFalse(com.galiais.agent.ui.builtInSlashCommands(com.galiais.agent.engine.EngineKind.of("antigravity")).any { it.name == "browser" })
        assertTrue(com.galiais.agent.ui.builtInSlashCommands(com.galiais.agent.engine.EngineKind.CODEX).any { it.name == "browser" })
    }
}
