package com.galiais.agent

import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.ConversationSnapshotCache
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.ConversationSummary
import com.galiais.agent.engine.AGENT_FAILURE_RETRY_DELAY_MS
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.FAILURE_CONTINUATION_PROMPT
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.MAX_AGENT_FAILURE_RETRIES
import com.galiais.agent.engine.NETWORK_CONTINUATION_PROMPT
import com.galiais.agent.engine.INTERRUPTED_TURN_NOTICE_ID
import com.galiais.agent.engine.interruptRunningOnRuntimeRestart
import com.galiais.agent.engine.QueuedSubmission
import com.galiais.agent.engine.NetworkObservation
import com.galiais.agent.engine.NetworkRecoveryGate
import com.galiais.agent.engine.NetworkRevival
import com.galiais.agent.engine.NetworkRevivalDetector
import com.galiais.agent.engine.shouldParkNetworkRetry
import com.galiais.agent.engine.isDeterministicAgentFailure
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.collectClaudeRetractedMessageUuids
import com.galiais.agent.engine.computeAgentRetryDelayMs
import com.galiais.agent.engine.runtimeRecoveryBackoffMs
import com.galiais.agent.engine.runtimeSelfHealWanted
import com.galiais.agent.engine.deduplicateTurnReasoningAndReplies
import com.galiais.agent.engine.discardUncommittedTurnStepItems
import com.galiais.agent.engine.evictClaudeAbandonedStreamBlocks
import com.galiais.agent.engine.extractClaudeTaskExitCode
import com.galiais.agent.engine.formatAgentNetworkReason
import com.galiais.agent.engine.formatAgyErrorNotice
import com.galiais.agent.engine.isAgyMediaBudgetError
import com.galiais.agent.engine.isAgyQuotaNotice
import com.galiais.agent.engine.isAgyRetryNotice
import com.galiais.agent.engine.isAgySessionLostNotice
import com.galiais.agent.engine.isAgyPredictionPermissionDenied
import com.galiais.agent.engine.isAgyVerificationError
import com.galiais.agent.engine.formatClaudeApiRetryFocus
import com.galiais.agent.engine.formatCodexStreamRetryFocus
import com.galiais.agent.engine.hasCurrentTurnNotice
import com.galiais.agent.engine.isClaudeApiErrorMessage
import com.galiais.agent.engine.isDuplicateErrorAgentText
import com.galiais.agent.engine.isMidTurnTraceNotice
import com.galiais.agent.engine.isRetryableAgentNetworkError
import com.galiais.agent.engine.isSoftAgentErrorMessage
import com.galiais.agent.engine.isSyntheticInterruptMarkerText
import com.galiais.agent.engine.isSyntheticNetworkContinuationPrompt
import com.galiais.agent.engine.isSyntheticNonUserTimelineMessage
import com.galiais.agent.engine.isTransientNetworkStatusFocus
import com.galiais.agent.engine.isUserInitiatedInterruptMarkerText
import com.galiais.agent.engine.needsNetworkRecoveryWait
import com.galiais.agent.engine.normalizeSoftErrorAgentMessage
import com.galiais.agent.engine.normalizeSoftErrorTimelineItems
import com.galiais.agent.engine.resolveClaudeTaskIsBackgrounded
import com.galiais.agent.engine.splitTrailingSoftAgentError
import com.galiais.agent.engine.stripCurrentTurnInterruptAgentMessages
import com.galiais.agent.engine.stripCurrentTurnSoftErrorAgentMessages
import com.galiais.agent.engine.stripDuplicateErrorAgentMessages
import com.galiais.agent.engine.stripSoftErrorPrefix
import com.galiais.agent.ui.groupIntoTurnBlocks
import com.galiais.agent.ui.hasBackgroundableClaudeForegroundTask
import java.nio.file.Files
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class NetworkResilienceTest {

    @Test
    fun networkRevivalDetectorIgnoresRepeatedTuplesAndNudgesRealChanges() {
        var clock = 1_000_000L
        val detector = NetworkRevivalDetector { clock }
        fun note(connected: Boolean, reachable: Boolean, type: String?, ip: String?) =
            detector.note(NetworkObservation(connected, reachable, type, ip))

        // Android 对同一网络元组每约 5 秒重复上报，首次为基线，其余不得触发恢复探测
        assertEquals(NetworkRevival.Baseline, note(true, true, "wifi", "192.168.1.42"))
        for (i in 0 until 16) assertEquals(NetworkRevival.Duplicate, note(true, true, "wifi", "192.168.1.42"))
        clock += 5_000
        assertEquals(NetworkRevival.Duplicate, note(true, true, "wifi", "192.168.1.42"))
        // 活跃 IPv4 变化说明路径变了
        assertEquals(NetworkRevival.Changed, note(true, true, "wifi", "100.64.1.2"))
        assertEquals(NetworkRevival.Duplicate, note(true, true, "wifi", "100.64.1.2"))
        // 断开后再联网、网络类型切换都算恢复
        assertEquals(NetworkRevival.Duplicate, note(false, false, null, null))
        assertEquals(NetworkRevival.Changed, note(true, true, "cellular", "10.0.5.19"))
        // 无 IPv4 的蜂窝首次提醒，之后同元组只在 60 秒节流窗口结束后再提醒
        assertEquals(NetworkRevival.Changed, note(true, true, "cellular", "0.0.0.0"))
        clock += 5_000
        assertEquals(NetworkRevival.Duplicate, note(true, true, "cellular", "0.0.0.0"))
        clock += 60_000
        assertEquals(NetworkRevival.Changed, note(true, true, "cellular", "0.0.0.0"))
        clock += 5_000
        assertEquals(NetworkRevival.Duplicate, note(true, true, "cellular", "0.0.0.0"))
        // 系统时钟回拨时不压制提醒
        clock -= 30_000
        assertEquals(NetworkRevival.Changed, note(true, true, "cellular", "0.0.0.0"))

        // 强制门户解除（可达性恢复）要提醒；可达性丢失本身不提醒
        val portal = NetworkRevivalDetector { clock }
        assertEquals(NetworkRevival.Baseline, portal.note(NetworkObservation(true, false, "wifi", "192.168.1.5")))
        assertEquals(NetworkRevival.Duplicate, portal.note(NetworkObservation(true, false, "wifi", "192.168.1.5")))
        assertEquals(NetworkRevival.Changed, portal.note(NetworkObservation(true, true, "wifi", "192.168.1.5")))
        assertEquals(NetworkRevival.Duplicate, portal.note(NetworkObservation(true, true, "wifi", "192.168.1.5")))
    }

    @Test
    fun runtimeRestartMarksInterruptedTurnPausedAndSurvivesSnapshot() {
        val key = ConversationKey(EngineKind.CLAUDE, "sess-restart")
        val summary = ConversationSummary(key, "测试", "", "/home/agent/workspace", 1L)
        val running = ConversationState(
            summary = summary,
            items = listOf(TimelineItem.UserMessage("u1", "跑个任务")),
            loaded = true,
            running = true,
            activeTurnId = "turn-1",
        )
        val interrupted = running.interruptRunningOnRuntimeRestart(atMs = 4242L)
        assertFalse(interrupted.running)
        assertNull(interrupted.activeTurnId)
        assertTrue(interrupted.paused)
        assertEquals(4242L, interrupted.pausedAtMs)
        // 重复中断不叠加提示
        assertEquals(
            interrupted.items.filter { it.id == INTERRUPTED_TURN_NOTICE_ID }.size,
            interrupted.interruptRunningOnRuntimeRestart(atMs = 5000L).items.filter { it.id == INTERRUPTED_TURN_NOTICE_ID }.size,
        )
        // 已停止的会话不受影响
        val idle = running.copy(running = false)
        assertEquals(idle, idle.interruptRunningOnRuntimeRestart())

        // 「继续」入口依赖 paused 跨进程保留：快照头部要带上 paused
        val tmpDir = Files.createTempDirectory("solbraid-paused-snap").toFile()
        try {
            val cache = ConversationSnapshotCache(tmpDir)
            val queued = interrupted.copy(queuedSubmissions = listOf(
                QueuedSubmission("q-1", "排队消息一", true),
                QueuedSubmission("q-2", "排队消息二", false),
            ))
            assertTrue(cache.save(key, queued))
            val loaded = cache.load(key)
            assertNotNull(loaded)
            assertEquals(true, loaded!!.paused)
            assertEquals(false, loaded.running)
            assertTrue(loaded.items.any { it.id == INTERRUPTED_TURN_NOTICE_ID })
            // 用户排队的消息不能被进程重启吞掉
            assertEquals(listOf("q-1", "q-2"), loaded.queuedSubmissions.map { it.id })
            assertEquals(listOf("排队消息一", "排队消息二"), loaded.queuedSubmissions.map { it.text })
            assertEquals(listOf(true, false), loaded.queuedSubmissions.map { it.editable })
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun classifiesRetryableNetworkAndStreamErrors() {
        val retryableSamples = listOf(
            "stream reading error: unexpected EOF",
            "http2: client connection lost",
            "received GOAWAY frame ENHANCE_YOUR_CALM",
            "RST_STREAM: INTERNAL_ERROR",
            "UND_ERR_SOCKET: other side closed",
            "ERR_STREAM_PREMATURE_CLOSE",
            "read ECONNRESET",
            "connect ETIMEDOUT 104.18.1.1:443",
            "write udp 198.18.0.1->1.1.1.1:53: operation not permitted (EPERM)",
            "connect: network is unreachable",
            "TLS handshake timeout",
            "HTTP 429 Too Many Requests",
            "502 Bad Gateway",
            "503 Service Unavailable",
            "504 Gateway Timeout",
            "529 overloaded_error",
            "stream disconnected before completion",
            "网络连接已断开，请重试",
        )
        for (sample in retryableSamples) {
            assertTrue("Expected retryable: $sample", isRetryableAgentNetworkError(sample))
        }
    }

    @Test
    fun rejectsNonRetryableAuthQuotaContextAndUserCancelErrors() {
        val nonRetryableSamples = listOf(
            null,
            "",
            "   ",
            "HTTP 401 Unauthorized: invalid_api_key",
            "403 Forbidden: permission_denied",
            "400 Bad Request: invalid_request_error",
            "404 model_not_found",
            "insufficient_quota: please check billing",
            "credit balance is too low",
            "context_length_exceeded: maximum context length",
            "prompt is too long",
            "turn interrupted by user",
            "aborted by user",
            "cancelled by user",
            "SyntaxError: unexpected token",
        )
        for (sample in nonRetryableSamples) {
            assertFalse("Expected non-retryable: $sample", isRetryableAgentNetworkError(sample))
        }
    }

    @Test
    fun identifiesErrorsRequiringNetworkRecoveryWait() {
        assertTrue(needsNetworkRecoveryWait("write: operation not permitted (EPERM)"))
        assertTrue(needsNetworkRecoveryWait("connect: network is unreachable"))
        assertTrue(needsNetworkRecoveryWait("no route to host"))
        assertTrue(needsNetworkRecoveryWait("getaddrinfo ENOTFOUND api.openai.com"))
        assertTrue(needsNetworkRecoveryWait("Temporary failure in name resolution"))
        assertFalse(needsNetworkRecoveryWait("stream reading error: unexpected EOF"))
        assertFalse(needsNetworkRecoveryWait("503 Service Unavailable"))
        assertFalse(needsNetworkRecoveryWait("HTTP 429 Too Many Requests"))
    }

    @Test
    fun formatsReadableNetworkReasonsAndProgressiveBackoff() {
        assertEquals("HTTP/2 流式连接中断", formatAgentNetworkReason("http2: received GOAWAY"))
        assertEquals("流式连接意外断开", formatAgentNetworkReason("stream reading error: unexpected EOF"))
        assertEquals("上游模型服务暂时过载", formatAgentNetworkReason("HTTP 529 overloaded"))
        assertEquals("上游服务触发限流", formatAgentNetworkReason("429 Too Many Requests"))
        assertEquals("网络请求超时", formatAgentNetworkReason("ETIMEDOUT"))

        assertEquals(10, com.galiais.agent.engine.MAX_AGENT_NETWORK_RETRIES)
        val expectedDelays = listOf(
            2_000L, 4_000L, 7_000L, 10_000L, 15_000L,
            22_000L, 30_000L, 40_000L, 50_000L, 60_000L,
        )
        expectedDelays.forEachIndexed { idx, expected ->
            assertEquals("Attempt $idx delay", expected, computeAgentRetryDelayMs(idx))
            if (idx > 0) {
                assertTrue("Attempt $idx delay must strictly increase", computeAgentRetryDelayMs(idx) > computeAgentRetryDelayMs(idx - 1))
            }
        }
        assertEquals(60_000L, computeAgentRetryDelayMs(15))
    }

    @Test
    fun failureRetriesAreBoundedToFiveAttemptsEveryFiveSeconds() {
        // 非网络类失败（如 API Error 400）也自动重试：最多 5 次、固定间隔 5 秒。
        assertEquals(5, MAX_AGENT_FAILURE_RETRIES)
        assertEquals(5_000L, AGENT_FAILURE_RETRY_DELAY_MS)
        // 失败重试提示词属内部合成消息，不得在时间线渲染为真实用户气泡。
        assertTrue(isSyntheticNetworkContinuationPrompt(FAILURE_CONTINUATION_PROMPT))
        assertTrue(isSyntheticNetworkContinuationPrompt(NETWORK_CONTINUATION_PROMPT))
        // 合成续跑提示词不得被当成可重试的网络错误。
        assertFalse(isRetryableAgentNetworkError(FAILURE_CONTINUATION_PROMPT))
    }

    @Test
    fun identifiesTransientNetworkFocusStringsWithoutClearingNormalTaskFocus() {
        val transientSamples = listOf(
            "正在重连 Claude Code · 第 1/3 次",
            "网络请求超时，2 秒后重连 Codex · 第 1/10 次",
            "连接已重建，正在继续生成 · 第 2/5 次重试",
            "网络波动（流式连接意外断开），Antigravity 正在重试（第 4 次）…",
            "流式连接意外断开，切换至 HTTP/1.1 兼容模式重建连接（第 1/5 次）…",
            "网络连接被对端重置，Codex 正在自动重试…",
            "后台网络受限，等待锁屏解除或网络恢复后自动重连（第 2/5 次）…",
            "正在重连 Claude Code 并继续任务（第 1/3 次）…",
            "网络已恢复，正在重连 Antigravity…",
            "代理或 TLS 连接中断，等待网络恢复后自动重连 · 第 1/10 次",
            "网络或代理连接中断导致模型配置未加载，15 秒后重建连接 · 第 5/10 次",
        )
        for (sample in transientSamples) {
            assertTrue("Expected transient network focus: $sample", isTransientNetworkStatusFocus(sample))
        }
        val normalSamples = listOf(
            null,
            "",
            "   ",
            "正在编译调试包",
            "运行全量编译与单元测试验证",
            "Analyzing codebase",
        )
        for (sample in normalSamples) {
            assertFalse("Expected normal focus preserved: $sample", isTransientNetworkStatusFocus(sample))
        }
    }

    @Test
    fun htmlProxyPagesAreRetriedUnlessTheyAreSignInFailures() {
        // 代理/网关用网页代替 API 响应：链路问题可重试，且提示可操作。
        val proxyPage = "Unexpected token '<', \"<!DOCTYPE html>\" is not valid JSON"
        assertTrue(isRetryableAgentNetworkError(proxyPage))
        assertTrue(formatAgentNetworkReason(proxyPage).contains("网页"))
        // 网页本身是登录失效页：按认证失败处理，不重试。
        val signInPage = "<html><body>401 Unauthorized: token_revoked</body></html>"
        assertFalse(isRetryableAgentNetworkError(signInPage))
        assertTrue(formatAgentNetworkReason(signInPage).contains("重新登录"))
        assertFalse(isRetryableAgentNetworkError("api_key_auth_disabled"))
        assertTrue(formatAgentNetworkReason("api_key_auth_disabled").contains("重新登录"))
        // 网页代替 API 响应不能当助手正文展示。
        assertTrue(isSoftAgentErrorMessage("<!DOCTYPE html><html><body>502 Bad Gateway</body></html>"))
        assertFalse(isSoftAgentErrorMessage("这是正常的 Markdown 回答，提到 <html> 标签。"))
    }

    @Test
    fun runtimeRecoveryBackoffDoublesAndCapsAtOneMinute() {
        assertEquals(2_000L, runtimeRecoveryBackoffMs(1))
        assertEquals(4_000L, runtimeRecoveryBackoffMs(2))
        assertEquals(32_000L, runtimeRecoveryBackoffMs(5))
        assertEquals(60_000L, runtimeRecoveryBackoffMs(6))
        assertEquals(60_000L, runtimeRecoveryBackoffMs(99))
        assertEquals(2_000L, runtimeRecoveryBackoffMs(0))

        // Agent Hub/引擎闪断后的自愈口径与运行环境保活一致：目标仍为 running 时即使关闭前台保活也要自愈；手动停止后不再自愈
        assertTrue(runtimeSelfHealWanted(true, false, "stopped"))
        assertTrue(runtimeSelfHealWanted(false, true, "standby"))
        assertTrue(runtimeSelfHealWanted(false, false, "running"))
        assertFalse(runtimeSelfHealWanted(false, false, "stopped"))
        assertFalse(runtimeSelfHealWanted(false, false, "standby"))
        assertFalse(runtimeSelfHealWanted(false, false, null))
    }

    @Test
    fun deterministicFailuresSkipFailureRetries() {
        // 参数/鉴权/上下文超限等确定性错误重试只会重复失败。
        assertTrue(isDeterministicAgentFailure("API Error: 400 invalid request"))
        assertTrue(isDeterministicAgentFailure("Prompt is too long"))
        assertTrue(isDeterministicAgentFailure("400 Bad Request"))
        // 未知失败与进程退出仍保留一次失败重试机会。
        assertFalse(isDeterministicAgentFailure("Claude Code exited; no task was replayed"))
        assertFalse(isDeterministicAgentFailure(null))
    }

    @Test
    fun exhaustedNetworkRetriesParkOnlyWhenRevivalCanHelp() {
        // 用户主动中断、运行环境停止或错误本身不可重试时不能挂起，否则会无限复活。
        assertFalse(shouldParkNetworkRetry(userInterrupted = true, runtimeReady = true, errorDetail = "ECONNRESET"))
        assertFalse(shouldParkNetworkRetry(userInterrupted = false, runtimeReady = false, errorDetail = "ECONNRESET"))
        assertFalse(shouldParkNetworkRetry(userInterrupted = false, runtimeReady = true, errorDetail = "invalid_api_key"))
        assertTrue(shouldParkNetworkRetry(userInterrupted = false, runtimeReady = true, errorDetail = "socket hang up"))
    }

    @Test
    fun recoveryGateWakesImmediatelyWhenNetworkReturns() = runBlocking {
        val online = AtomicBoolean(false)
        val started = System.currentTimeMillis()
        val waiter = async {
            NetworkRecoveryGate.awaitRecovery(
                context = null,
                minDelayMs = 2_000L,
                maxWaitMs = 15_000L,
                pollIntervalMs = 5_000L,
                settleDelayMs = 20L,
                isCancelled = { false },
                hasNetwork = { online.get() },
            )
        }
        delay(80L)
        online.set(true)
        NetworkRecoveryGate.notifyRecovered()
        val ok = waiter.await()
        val elapsed = System.currentTimeMillis() - started
        assertTrue("Gate should return true once network recovers", ok)
        assertTrue("Gate should wake quickly on notifyRecovered() instead of waiting full poll interval (elapsed=${elapsed}ms)", elapsed < 2_500L)
    }

    @Test
    fun recoveryGateWakesEarlyDuringOnlineBackoffAndRespectsCancel() = runBlocking {
        // 1. 取消时立刻返回 false
        val cancelledResult = NetworkRecoveryGate.awaitRecovery(
            context = null,
            minDelayMs = 5_000L,
            maxWaitMs = 10_000L,
            settleDelayMs = 0L,
            isCancelled = { true },
            hasNetwork = { false },
        )
        assertFalse(cancelledResult)

        // 2. 在线退避期间收到网络恢复事件应提前唤醒
        val started = System.currentTimeMillis()
        val waiter = async {
            NetworkRecoveryGate.awaitRecovery(
                context = null,
                minDelayMs = 8_000L,
                maxWaitMs = 15_000L,
                settleDelayMs = 10L,
                isCancelled = { false },
                hasNetwork = { true },
            )
        }
        delay(80L)
        NetworkRecoveryGate.notifyRecovered()
        val ok = waiter.await()
        val elapsed = System.currentTimeMillis() - started
        assertTrue(ok)
        assertTrue("Online backoff should wake early on notifyRecovered() (elapsed=${elapsed}ms)", elapsed < 3_000L)
    }

    @Test
    fun discardsUncommittedStepThoughtsAndMessagesAfterLastToolWhilePreservingCommittedSteps() {
        val prevTurnUser = TimelineItem.UserMessage("u-0", "上一轮问题")
        val prevTurnReply = TimelineItem.AgentMessage("a-0", "上一轮回答", streaming = false)
        val curUser = TimelineItem.UserMessage("u-1", "对主题与外观重审查，更合理完美的设计")
        val committedThought = TimelineItem.Reasoning("t-1", "Auditing theme files first", streaming = false, completedAtMs = 100L)
        val committedMsg = TimelineItem.AgentMessage("a-1", "已完成色彩引擎升级，接下来优化基础组件。", streaming = false)
        val committedEdit = TimelineItem.FileEdit("edit-1", emptyList(), ItemStatus.COMPLETED)
        // Step 2: thought already closed by agent_thought_complete/agent_message_chunk before stream EOF
        val abortedStepThought = TimelineItem.Reasoning("t-2-attempt1", "Targeting Step 2 component styling", streaming = false, completedAtMs = 200L)
        val abortedStepMsg = TimelineItem.AgentMessage("a-2-attempt1", "正在修改 Components.kt…", streaming = false)

        val timeline = listOf(
            prevTurnUser,
            prevTurnReply,
            curUser,
            committedThought,
            committedMsg,
            committedEdit,
            abortedStepThought,
            abortedStepMsg,
        )
        val rolledBack = discardUncommittedTurnStepItems(timeline, discardThought = true, discardMessage = true)
        assertEquals(
            listOf(prevTurnUser, prevTurnReply, curUser, committedThought, committedMsg, committedEdit),
            rolledBack,
        )

        // When no tools have run yet in the current turn, rolls back to the current user message
        val noToolTimeline = listOf(prevTurnUser, prevTurnReply, curUser, abortedStepThought, abortedStepMsg)
        val rolledBackNoTool = discardUncommittedTurnStepItems(noToolTimeline, discardThought = true, discardMessage = true)
        assertEquals(listOf(prevTurnUser, prevTurnReply, curUser), rolledBackNoTool)
    }

    @Test
    fun deduplicatesReasoningAndPreservesDistinctRepliesAcrossReconnects() {
        val curUser = TimelineItem.UserMessage("u-1", "继续")
        val r1 = TimelineItem.Reasoning("r-1", "Inspecting CrispCard border tokens", streaming = false)
        val m1 = TimelineItem.AgentMessage("m-1", "已完成色彩引擎、画布纹理与原型级随机混搭升级，接下来优化全站基础 UI 组件。", streaming = false)
        val tool1 = TimelineItem.ToolCall("tool-1", "Read", "{}", "ok", ItemStatus.COMPLETED)
        val r1Dup = TimelineItem.Reasoning("r-2", "Inspecting   CrispCard\nborder tokens", streaming = false)
        val m1ExactDup = TimelineItem.AgentMessage("m-2", "已完成色彩引擎、画布纹理与原型级随机混搭升级，接下来优化全站基础 UI 组件。", streaming = false)
        val m2WithRepeatedPrefix = TimelineItem.AgentMessage(
            "m-3",
            "已完成色彩引擎、画布纹理与原型级随机混搭升级，接下来优化全站基础 UI 组件。\n\n全部基础组件与底栏磨砂改造均已验证通过。",
            streaming = false,
        )

        val deduped = deduplicateTurnReasoningAndReplies(
            listOf(curUser, r1, m1, tool1, r1Dup, m1ExactDup, m2WithRepeatedPrefix),
        )
        assertEquals(6, deduped.size)
        assertEquals("r-1", deduped[1].id)
        assertEquals("m-1", deduped[2].id)
        assertEquals("tool-1", deduped[3].id)
        assertEquals(m1ExactDup, deduped[4])
        assertEquals(m2WithRepeatedPrefix, deduped[5])
    }

    @Test
    fun detectsSyntheticNetworkContinuationPrompts() {
        assertTrue(isSyntheticNetworkContinuationPrompt(NETWORK_CONTINUATION_PROMPT))
        assertTrue(isSyntheticNetworkContinuationPrompt("上一轮请求在流式传输或生成大工具调用时连接中断（unexpected EOF）。请直接从中断处继续完成上一条用户请求"))
        assertFalse(isSyntheticNetworkContinuationPrompt("继续完成上一条请求"))
        assertFalse(isSyntheticNetworkContinuationPrompt(null))
    }

    @Test
    fun discardsUncommittedStreamingToolCardWithoutBlockingPrecedingThoughtRollback() {
        val u1 = TimelineItem.UserMessage("u-1", "修复接口")
        val committedThought = TimelineItem.Reasoning("msg0:0", "Step 1 reading files", streaming = false)
        val committedTool = TimelineItem.ToolCall("toolu_done", "Read", "{}", "ok", ItemStatus.COMPLETED)
        val abortedThought = TimelineItem.Reasoning("msg1:0", "Step 2 planning edit", streaming = false)
        val abortedMsg = TimelineItem.AgentMessage("msg1:1", "接下来修改代码…", streaming = false)
        val streamingUncommittedTool = TimelineItem.ToolCall("toolu_streaming", "Edit", "", null, ItemStatus.RUNNING)

        val rolledBack = discardUncommittedTurnStepItems(
            items = listOf(u1, committedThought, committedTool, abortedThought, abortedMsg, streamingUncommittedTool),
            discardThought = true,
            discardMessage = true,
            uncommittedItemIds = setOf("toolu_streaming"),
        )
        assertEquals(listOf(u1, committedThought, committedTool), rolledBack)
    }

    @Test
    fun deduplicatesAllTurnsInHistoryAndSupersedesTruncatedReasoningPrefixWithinSameStep() {
        val u1 = TimelineItem.UserMessage("u-1", "第一轮")
        val truncatedThought = TimelineItem.Reasoning(
            "t-1a",
            "Inspecting theme contrast tokens and surface container hierarchy before editing",
            streaming = false,
        )
        val fullRetryThought = TimelineItem.Reasoning(
            "t-1b",
            "Inspecting theme contrast tokens and surface container hierarchy before editing components and bottom dock styling cleanly.",
            streaming = false,
        )
        val a1 = TimelineItem.AgentMessage("a-1", "第一轮已完成色彩引擎与对比度修复。", streaming = false)
        val a1Dup = TimelineItem.AgentMessage("a-1-dup", "第一轮已完成色彩引擎与对比度修复。", streaming = false)
        val u2 = TimelineItem.UserMessage("u-2", "第二轮")
        val t2a = TimelineItem.Reasoning("t-2a", "Verifying step 2 tool execution flow carefully", streaming = false)
        val tool2 = TimelineItem.ToolCall("tool-2", "Bash", "{}", "ok", ItemStatus.COMPLETED)
        val t2bAcrossTool = TimelineItem.Reasoning(
            "t-2b",
            "Verifying step 2 tool execution flow carefully and continuing to step 3 verification.",
            streaming = false,
        )

        val allDeduped = deduplicateTurnReasoningAndReplies(
            listOf(u1, truncatedThought, fullRetryThought, a1, a1Dup, u2, t2a, tool2, t2bAcrossTool),
            allTurns = true,
        )
        // 不同消息 ID 的回复即使文本相同也必须保留，工具边界后的思考仍是独立步骤。
        assertEquals(listOf(u1, fullRetryThought, a1, a1Dup, u2, t2a, tool2, t2bAcrossTool), allDeduped)
    }

    @Test
    fun claudeNativeAbandonedBlocksApiRetryAndRetractionWorkAccurately() {
        val u1 = TimelineItem.UserMessage("u-1", "重构")
        val b0 = TimelineItem.Reasoning("msg_abc:0", "Thinking about refactor", streaming = false)
        val b1 = TimelineItem.AgentMessage("msg_abc:1", "准备重构", streaming = false)
        val b2Tool = TimelineItem.ToolCall("toolu_99", "Edit", "", null, ItemStatus.RUNNING)
        val toolMap = mapOf(2 to "toolu_99")

        // Partial eviction from block index 1 keeps thinking block 0 and drops block 1 + streaming tool block 2
        val partial = evictClaudeAbandonedStreamBlocks(listOf(u1, b0, b1, b2Tool), "msg_abc", 1, toolMap)
        assertEquals(listOf(u1, b0), partial)

        // Full eviction from block index 0 drops entire response
        val full = evictClaudeAbandonedStreamBlocks(listOf(u1, b0, b1, b2Tool), "msg_abc", 0, toolMap)
        assertEquals(listOf(u1), full)

        // api_retry formatting
        val retryJson = JSONObject()
            .put("type", "system")
            .put("subtype", "api_retry")
            .put("attempt", 2)
            .put("max_retries", 5)
            .put("retry_delay_ms", 4000L)
            .put("error_status", 429)
            .put("error", "rate_limit")
        val focus = formatClaudeApiRetryFocus(retryJson)
        assertTrue(focus.contains("限流"))
        assertTrue(focus.contains("第 2/5 次"))
        assertTrue(focus.contains("4秒后"))

        val noRespFocus = formatClaudeApiRetryFocus(
            JSONObject()
                .put("attempt", 1)
                .put("max_retries", 1)
                .put("no_response", JSONObject().put("waited_ms", 30000)),
        )
        assertTrue(noRespFocus.contains("首字节超时"))

        // Retracted UUID collection across supersedes / model_refusal_fallback / tombstone
        val retracted = collectClaudeRetractedMessageUuids(
            listOf(
                JSONObject().put("type", "assistant").put("supersedes", JSONArray().put("uuid-old-1")),
                JSONObject()
                    .put("type", "system")
                    .put("subtype", "model_refusal_fallback")
                    .put("retracted_message_uuids", JSONArray().put("uuid-old-2").put("uuid-tool-res-3")),
                JSONObject().put("type", "tombstone").put("message", JSONObject().put("uuid", "uuid-tomb-4")),
            ),
        )
        assertEquals(setOf("uuid-old-1", "uuid-old-2", "uuid-tool-res-3", "uuid-tomb-4"), retracted)
    }

    @Test
    fun codexNativeStreamRetryFocusPreservesReconnectProgressAndTransportFallback() {
        val progress = formatCodexStreamRetryFocus("Reconnecting... 2/5 (unexpected EOF)")
        assertTrue(progress.contains("第 2/5 次"))
        assertTrue(progress.contains("流式连接意外断开"))

        val fallback = formatCodexStreamRetryFocus("Falling back from WebSockets to HTTPS transport. Reconnecting... 1/3")
        assertTrue(fallback.contains("HTTPS"))
        assertTrue(fallback.contains("第 1/3 次"))

        val netWait = formatCodexStreamRetryFocus("Reconnecting... waiting for network")
        assertTrue(netWait.contains("等待网络恢复"))
    }

    @Test
    fun claudeApiErrorDetectionAndDuplicateAgentMessageCleanupPreventDoubleOutput() {
        val fullError = "API Error: 502 (request id: 202612091308308561007348268d9d6SkNNKaAF). " +
            "This is a server-side issue, usually temporary — try again in a moment. " +
            "If it persists, check your inference gateway (127.0.0.1:44465)."
        assertTrue("Sample error must exceed old 200-char truncation cap", fullError.length > 200)

        // isApiErrorMessage=true 或合成 API Error 均识别为错误消息，避免再生成普通助手文本气泡
        assertTrue(
            isClaudeApiErrorMessage(
                JSONObject()
                    .put("type", "assistant")
                    .put("isApiErrorMessage", true)
                    .put("message", JSONObject().put("content", JSONArray().put(JSONObject().put("type", "text").put("text", fullError)))),
            ),
        )
        assertTrue(
            isClaudeApiErrorMessage(
                JSONObject()
                    .put("type", "assistant")
                    .put("message", JSONObject()
                        .put("model", "<synthetic>")
                        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", fullError)))),
            ),
        )
        assertFalse(
            isClaudeApiErrorMessage(
                JSONObject()
                    .put("type", "assistant")
                    .put("subtype", "local_command")
                    .put("message", JSONObject()
                        .put("model", "<synthetic>")
                        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "Goal set: 测试")))),
            ),
        )
        assertFalse(
            isClaudeApiErrorMessage(
                JSONObject()
                    .put("type", "assistant")
                    .put("isApiErrorMessage", false)
                    .put("message", JSONObject()
                        .put("model", "claude-sonnet-4-6")
                        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "正常回复内容")))),
            ),
        )

        // 当前轮次中与失败 detail 重复的普通助手文本会被清理，仅保留后续红色 Notice；真实中途文本和历史轮次不受影响
        val prevUser = TimelineItem.UserMessage("u0", "上一轮")
        val prevReply = TimelineItem.AgentMessage("a0", fullError, streaming = false)
        val curUser = TimelineItem.UserMessage("u1", "继续细节打磨")
        val realPartial = TimelineItem.AgentMessage("a1", "先分析已有代码结构…", streaming = false)
        val dupErrorReply = TimelineItem.AgentMessage("a2", fullError, streaming = false)

        val cleaned = stripDuplicateErrorAgentMessages(listOf(prevUser, prevReply, curUser, realPartial, dupErrorReply), fullError)
        assertEquals(listOf(prevUser, prevReply, curUser, realPartial), cleaned)
    }

    @Test
    fun claudeBackgroundTaskShortcutOnlyAppearsWhenBlockingForegroundToolRuns() {
        val u1 = TimelineItem.UserMessage("u1", "帮我看一下代码")
        val thinking = TimelineItem.Reasoning("r1", "思考中", streaming = true)
        val readTool = TimelineItem.ToolCall("t1", "Read", "{}", null, ItemStatus.RUNNING)
        val runningBash = TimelineItem.CommandRun("c1", "npm test", null, "", null, ItemStatus.RUNNING)
        val doneBash = TimelineItem.CommandRun("c1", "npm test", null, "ok", 0, ItemStatus.COMPLETED)
        val runningAgent = TimelineItem.ToolCall("t2", "Agent", "{}", null, ItemStatus.RUNNING)

        // 纯思考 / 读文件 / 未运行 / 已结束的 Bash 都不应常驻「转入后台 (Ctrl+B)」
        assertFalse(hasBackgroundableClaudeForegroundTask(listOf(u1, thinking), running = true))
        assertFalse(hasBackgroundableClaudeForegroundTask(listOf(u1, readTool), running = true))
        assertFalse(hasBackgroundableClaudeForegroundTask(listOf(u1, doneBash), running = true))
        assertFalse(hasBackgroundableClaudeForegroundTask(listOf(u1, runningBash), running = false))
        // 历史轮次的遗留状态也不影响当前轮次
        assertFalse(hasBackgroundableClaudeForegroundTask(listOf(u1, runningBash, TimelineItem.UserMessage("u2", "下一轮")), running = true))

        // 只有当前活跃工具波次存在真正运行中的前景 Bash 或子代理任务时才显示
        assertTrue(hasBackgroundableClaudeForegroundTask(listOf(u1, runningBash), running = true))
        assertTrue(hasBackgroundableClaudeForegroundTask(listOf(u1, runningAgent), running = true))
        // 同波次并发工具中即使 Read 已完成、Bash 仍在运行，仍应允许转后台
        val readDone = TimelineItem.ToolCall("t-read-done", "Read", "{}", "ok", ItemStatus.COMPLETED)
        assertTrue(hasBackgroundableClaudeForegroundTask(listOf(u1, runningBash, readDone), running = true))
        // 已转入后台（run_in_background / Ctrl+B / task_started）的工具绝不能再显示「转入后台 (Ctrl+B)」
        assertFalse(hasBackgroundableClaudeForegroundTask(listOf(u1, runningBash), running = true, backgroundedToolIds = setOf("c1")))
        // 一旦模型在后续步骤已继续输出正文或思考，更早遗留的 RUNNING 工具不再阻塞前景
        val laterMsg = TimelineItem.AgentMessage("m-later", "I can verify every file's content hash.", streaming = false)
        val laterCmd = TimelineItem.CommandRun("c-later", "cd /opt/galiais-codex", null, "", 0, ItemStatus.COMPLETED)
        val laterNotice = TimelineItem.Notice("task-1", "后台任务已失败 (1074s)：Background command \"Run debug assemble\" failed with exit code 144", error = true)
        assertFalse(hasBackgroundableClaudeForegroundTask(listOf(u1, runningBash, laterMsg, laterCmd, laterNotice), running = true))
    }

    @Test
    fun claudeTaskClassificationAndMidTurnErrorNoticesStayInChronologicalTrace() {
        // 1. 区分 Claude 2.1.336 前景 local_bash 与真正后台任务，避免误报「后台任务已失败」
        val fgStart = JSONObject()
            .put("type", "system")
            .put("subtype", "task_started")
            .put("task_id", "b-fg")
            .put("task_type", "local_bash")
            .put("is_backgrounded", false)
        assertFalse(resolveClaudeTaskIsBackgrounded("task_started", fgStart, null, false, "tool-fg", emptySet()))

        val fgNotif = JSONObject()
            .put("type", "system")
            .put("subtype", "task_notification")
            .put("task_id", "b-fg")
            .put("status", "failed")
            .put("summary", "Probe npm registry directly for plan")
        assertFalse(resolveClaudeTaskIsBackgrounded("task_notification", fgNotif, false, false, "tool-fg", emptySet()))

        val bgPromoted = JSONObject()
            .put("type", "system")
            .put("subtype", "task_updated")
            .put("task_id", "b-fg")
            .put("patch", JSONObject().put("is_backgrounded", true))
        assertTrue(resolveClaudeTaskIsBackgrounded("task_updated", bgPromoted, false, false, "tool-fg", emptySet()))

        val bgNotif = JSONObject()
            .put("type", "system")
            .put("subtype", "task_notification")
            .put("task_id", "b-bg")
            .put("status", "failed")
            .put("summary", "Background command \"Run debug assemble\" failed with exit code 144")
        assertTrue(resolveClaudeTaskIsBackgrounded("task_notification", bgNotif, null, false, null, emptySet()))
        assertEquals(144, extractClaudeTaskExitCode(bgNotif.getString("summary")))
        assertEquals(null, extractClaudeTaskExitCode("Probe npm registry directly for plan"))

        // 2. 轮次执行中的 task-* / denied-* / guardian-* 通知必须留在 traceItems 原始时间位，绝不提到 trailingNotices 底部拼成红墙
        val u1 = TimelineItem.UserMessage("u1", "完成项目构建")
        val cmd1 = TimelineItem.CommandRun("c1", "./gradlew assembleDebug", null, "", 144, ItemStatus.FAILED)
        val n1 = TimelineItem.Notice("task-1", "后台任务已失败（1074s）：Background command \"Run debug assemble\" failed with exit code 144", error = true)
        val n2 = TimelineItem.Notice("task-2", "后台任务已失败（206s）：Background command \"Block until build process exits\" failed with exit code 144", error = true)
        val midMsg = TimelineItem.AgentMessage("m1", "I can verify every file's content hash.", streaming = false)
        val cmd2 = TimelineItem.CommandRun("c2", "cd /opt/galiais-codex/official-plan", null, "", 0, ItemStatus.COMPLETED)
        val finalReply = TimelineItem.AgentMessage("m2", "构建已完成。", streaming = false)

        assertTrue(isMidTurnTraceNotice(n1))
        assertTrue(isMidTurnTraceNotice(TimelineItem.Notice("denied-1", "权限拦截（Bash）", error = true)))
        assertTrue(isMidTurnTraceNotice(TimelineItem.Notice("guardian-1", "Guardian 自动审校拦截", error = true)))
        assertFalse(isMidTurnTraceNotice(TimelineItem.Notice("result-1", "Claude Code 本轮失败：HTTP 502", error = true)))

        // 运行中：n1/n2 留在 traceItems 原始位置（cmd1 之后、midMsg 与 cmd2 之前），trailingNotices 为空
        val runningBlocks = groupIntoTurnBlocks(listOf(u1, cmd1, n1, n2, midMsg, cmd2), emptyMap(), running = true)
        assertEquals(1, runningBlocks.size)
        assertTrue(runningBlocks[0].trailingNotices.isEmpty())
        assertEquals(listOf("c1", "task-1", "task-2", "m1", "c2"), runningBlocks[0].traceItems.map { it.id })

        // 轮次成功完成后：n1/n2 仍留在可折叠 traceItems 中，不会把整轮误判为失败
        val doneBlocks = groupIntoTurnBlocks(listOf(u1, cmd1, n1, n2, midMsg, cmd2, finalReply), emptyMap(), running = false)
        assertEquals(1, doneBlocks.size)
        assertTrue(doneBlocks[0].trailingNotices.isEmpty())
        assertEquals(finalReply, doneBlocks[0].finalMessage)
        assertEquals(listOf("c1", "task-1", "task-2", "m1", "c2"), doneBlocks[0].traceItems.map { it.id })

        // 真正位于轮次末端的致命报错仍保留在 trailingNotices
        val fatalErr = TimelineItem.Notice("result-99", "Claude Code 本轮失败：HTTP 502 Bad Gateway", error = true)
        val failedBlocks = groupIntoTurnBlocks(listOf(u1, cmd1, n1, fatalErr), emptyMap(), running = false)
        assertEquals(1, failedBlocks.size)
        assertEquals(listOf(fatalErr), failedBlocks[0].trailingNotices)
        assertEquals(listOf("c1", "task-1"), failedBlocks[0].traceItems.map { it.id })
    }

    @Test
    fun antigravitySoftErrorMessagesUpgradeToErrorNoticesAcrossTimelineAndSnapshotCache() {
        val locationErr = "⚠ FAILED_PRECONDITION (code 400): User location is not supported for the API use."
        val cleanLocationErr = "FAILED_PRECONDITION (code 400): User location is not supported for the API use."
        val notFoundErr = "\n⚠ NOT_FOUND (code 404): Requested entity was not found.\n"
        val cleanNotFoundErr = "NOT_FOUND (code 404): Requested entity was not found."

        assertTrue(isSoftAgentErrorMessage(locationErr))
        assertTrue(isSoftAgentErrorMessage(notFoundErr))
        assertTrue(isSoftAgentErrorMessage(cleanLocationErr))
        assertEquals(cleanLocationErr, stripSoftErrorPrefix(locationErr))
        assertFalse(isSoftAgentErrorMessage("⚠️ 注意：操作前请先备份。"))
        assertFalse(isSoftAgentErrorMessage("状态栏示例：\n```text\n⚠ 完全访问 ▾\n```"))

        // Antigravity 失败分类：配额/空回复重试/会话损坏/验证/预测权限与提示文案
        val quota = "⚠ Individual quota reached. Please upgrade your subscription. Resets in 2h30m0s."
        val mediaBudget = "⚠ agent executor error: resolving message[52] media: mediaresolve: request inline media budget exceeded: request media exceeds limit 25165824"
        val verification = "⚠ PERMISSION_DENIED (code 403): reason:VALIDATION_REQUIRED"
        assertTrue(isAgyQuotaNotice(quota))
        assertTrue(isSoftAgentErrorMessage(quota))
        assertFalse(isRetryableAgentNetworkError(quota))
        assertTrue(isAgyRetryNotice("⚠ Model produced invalid output."))
        assertTrue(isSoftAgentErrorMessage("⚠ Model produced invalid output."))
        assertTrue(isRetryableAgentNetworkError("⚠ Model produced invalid output."))
        assertTrue(isAgyMediaBudgetError(mediaBudget))
        assertTrue(isAgySessionLostNotice(mediaBudget))
        assertTrue(isSoftAgentErrorMessage(mediaBudget))
        assertFalse(isRetryableAgentNetworkError(mediaBudget))
        assertTrue(formatAgyErrorNotice(mediaBudget)!!.contains("24 MiB 上限"))
        val corrupted = "⚠ Corrupted thought signature: bad (code 400)"
        assertTrue(isAgySessionLostNotice(corrupted))
        assertFalse(isRetryableAgentNetworkError(corrupted))
        assertTrue(isAgySessionLostNotice("⚠ Agent connection was lost and could not be re-established: Failed to rebuild agent: boom"))
        assertTrue(isAgyVerificationError(verification))
        assertTrue(formatAgyErrorNotice(verification)!!.contains("需要完成 Google 账号验证"))
        assertFalse(isRetryableAgentNetworkError(verification))
        assertTrue(isAgyPredictionPermissionDenied("⚠ Error 403 PERMISSION_DENIED: permission aiplatform.endpoints.predict denied"))
        assertTrue(isSoftAgentErrorMessage("⚠ Error 403 PERMISSION_DENIED: permission aiplatform.endpoints.predict denied"))
        assertEquals(
            "Google 拒绝了 API Key：API key not valid. Please pass a valid API key.",
            formatAgyErrorNotice("⚠ agent executor error: generating and executing: Error 400, Message: API key not valid. Please pass a valid API key., Status: INVALID_ARGUMENT, Details: [map[reason:API_KEY_INVALID]]"),
        )
        assertEquals(null, formatAgyErrorNotice("普通助手回复，不是错误"))
        assertEquals(null, splitTrailingSoftAgentError("示例：\n```text\n⚠ FAILED_PRECONDITION (code 400): demo\n```"))

        // 单独软错误消息升格为 error Notice；正文末尾拼接的 `\n⚠ ...` 拆分为正文 + error Notice
        assertEquals(
            listOf(TimelineItem.Notice("a1", cleanLocationErr, error = true)),
            normalizeSoftErrorAgentMessage("a1", locationErr),
        )
        assertEquals(
            listOf(
                TimelineItem.AgentMessage("a2", "已完成前序步骤。", streaming = false),
                TimelineItem.Notice("a2-err", cleanNotFoundErr, error = true),
            ),
            normalizeSoftErrorAgentMessage("a2", "已完成前序步骤。\n\n$notFoundErr"),
        )

        // 轮次分组对软错误自动升格：不作为普通黑色 finalMessage 展示，归入 trailingNotices 红色错误卡片
        val user = TimelineItem.UserMessage("u1", "看视频分析设计规范")
        val legacySoftErrMsg = TimelineItem.AgentMessage("a-err", locationErr, streaming = false)
        val blocks = groupIntoTurnBlocks(listOf(user, legacySoftErrMsg), emptyMap(), running = false)
        assertEquals(1, blocks.size)
        assertEquals(null, blocks[0].finalMessage)
        assertEquals(listOf(TimelineItem.Notice("a-err", cleanLocationErr, error = true)), blocks[0].trailingNotices)

        // sessions/failed 到达时清理当前轮次残留的软错误普通气泡，杜绝上下重复两块，同时保留前序正常进度文本
        val midProgress = TimelineItem.AgentMessage("a-ok", "已完成前序工具调用", streaming = false)
        val straySoft = TimelineItem.AgentMessage("a-stray", locationErr, streaming = false)
        assertEquals(
            listOf(user, midProgress),
            stripCurrentTurnSoftErrorAgentMessages(listOf(user, midProgress, straySoft), cleanLocationErr),
        )

        // 同一轮次已有重复 error Notice 时去重并清洗 `⚠ ` 前缀
        val normalized = normalizeSoftErrorTimelineItems(
            listOf(
                user,
                TimelineItem.AgentMessage("a-raw", locationErr, streaming = false),
                TimelineItem.Notice("n-dup", locationErr, error = true),
            ),
            allTurns = true,
        )
        assertEquals(listOf(user, TimelineItem.Notice("a-raw", cleanLocationErr, error = true)), normalized)

        // 旧快照缓存反序列化时即刻升格为错误 Notice，保证秒开首帧不闪现黑色 `⚠ ...`
        val tmpDir = Files.createTempDirectory("galiais-soft-err-snap").toFile()
        try {
            val cache = ConversationSnapshotCache(tmpDir)
            val key = ConversationKey(EngineKind.of("antigravity"), "sess-err-render")
            val state = ConversationState(
                summary = ConversationSummary(key, "测试", "", "/home/agent/workspace", 1000L),
                items = listOf(user, legacySoftErrMsg),
                loaded = true,
                running = false,
            )
            assertTrue(cache.save(key, state))
            val loaded = cache.load(key)
            assertEquals(listOf(user, TimelineItem.Notice("a-err", cleanLocationErr, error = true)), loaded?.items)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun syntheticInterruptAndDuplicateErrorTextAreStrippedAcrossAllAgents() {
        // 1. 各 Agent 合成中断/内部包装标记不应伪装成真实用户消息或助手正文，但绝不误伤讨论它们的正常文本
        assertTrue(isSyntheticNonUserTimelineMessage("[Request interrupted by user]"))
        assertTrue(isSyntheticNonUserTimelineMessage("[Request interrupted by user for tool use]"))
        assertTrue(isSyntheticNonUserTimelineMessage("[Request interrupted: the session ended before this agent finished. Nobody asked it to stop.]"))
        assertTrue(isSyntheticNonUserTimelineMessage("[This turn ended before it finished.]"))
        assertTrue(isSyntheticNonUserTimelineMessage("[Tool call skipped: the turn ended to deliver the message that follows before this call ran. Nothing refused it; re-run it if still needed.]"))
        assertTrue(isSyntheticNonUserTimelineMessage("The user doesn't want to take this action right now. STOP what you are doing and wait for the user to tell you how to proceed."))
        assertTrue(isSyntheticNonUserTimelineMessage("<turn_aborted>\nThe user interrupted the previous turn.\n</turn_aborted>"))
        assertTrue(isSyntheticNonUserTimelineMessage("<local-command-caveat>note</local-command-caveat>\n<local-command-stdout>ok</local-command-stdout>"))
        assertTrue(isSyntheticNonUserTimelineMessage("<environment_context><cwd>/tmp</cwd></environment_context>"))
        assertTrue(isUserInitiatedInterruptMarkerText("[Request interrupted by user]"))
        assertTrue(isUserInitiatedInterruptMarkerText("[Request interrupted by user for tool use]"))
        assertFalse(isUserInitiatedInterruptMarkerText("[This turn ended before it finished.]"))

        assertFalse(isSyntheticNonUserTimelineMessage("请帮我修复 [Request interrupted by user] 变成用户气泡的问题"))
        assertFalse(isSyntheticNonUserTimelineMessage("为什么会出现 <turn_aborted> 标签？"))
        assertFalse(isSyntheticNonUserTimelineMessage("<turn_aborted>x</turn_aborted> 请继续"))

        // 2. 助手侧合成中断/空响应占位与 ede_diagnostic / API Error 软错误识别
        assertTrue(isSyntheticInterruptMarkerText("Request was aborted."))
        assertTrue(isSyntheticInterruptMarkerText("API Error: Request was aborted."))
        assertTrue(isSyntheticInterruptMarkerText("No response requested."))
        assertFalse(isSyntheticInterruptMarkerText("Request was aborted because timeout expired; retrying."))
        assertTrue(isSoftAgentErrorMessage("[ede_diagnostic] result_type=user last_content_type=n/a stop_reason=tool_use"))
        assertTrue(isSoftAgentErrorMessage("API Error: Request was aborted."))
        assertTrue(isSoftAgentErrorMessage("API Error: Connection error."))
        assertEquals(emptyList<TimelineItem>(), normalizeSoftErrorAgentMessage("a-nr", "No response requested."))
        assertTrue(
            isClaudeApiErrorMessage(
                JSONObject("""{"type":"assistant","message":{"model":"<synthetic>","content":[{"type":"text","text":"Prompt is too long"}]}}"""),
            ),
        )

        // 3. 还原截图场景：旧时间线/旧快照中残留 `[Request interrupted by user]` 用户气泡 + `[ede_diagnostic]` 报错卡
        //    → 轮次分组绝不把 `[Request interrupted by user]` 渲染成新轮次用户气泡，报错卡归属原轮次且不会多出一条文本
        val realUser = TimelineItem.UserMessage("u1", "提取 MT 管理器安装包")
        val cmd = TimelineItem.CommandRun("c1", "rm -rf /tmp/mt_apk_raw", null, "", 0, ItemStatus.COMPLETED)
        val bogusInterruptUser = TimelineItem.UserMessage("u-int", "[Request interrupted by user]")
        val edeNotice = TimelineItem.Notice(
            "result-1",
            "Claude Code 本轮失败：[ede_diagnostic] result_type=user last_content_type=n/a stop_reason=tool_use",
            error = true,
        )
        val blocks = groupIntoTurnBlocks(listOf(realUser, cmd, bogusInterruptUser, edeNotice), emptyMap(), running = false)
        assertEquals(1, blocks.size)
        assertEquals(realUser, blocks[0].userMessage)
        assertEquals(listOf(cmd), blocks[0].traceItems)
        assertEquals(listOf(edeNotice), blocks[0].trailingNotices)
        assertEquals(null, blocks[0].finalMessage)

        // 4. 任意 Agent 同轮次同时存在错误 Notice 与重复报错 AgentMessage（含带前缀/短错误/Codex/Pi/Claude/CLI 场景）
        assertTrue(isDuplicateErrorAgentText("HTTP 502", "上游网关暂时不可用，已自动重试 3 次仍失败：HTTP 502"))
        assertTrue(isDuplicateErrorAgentText("Prompt is too long", "Claude Code 本轮失败：Prompt is too long"))
        assertTrue(isDuplicateErrorAgentText("HTTP 502", "进程非零退出（1）：HTTP 502"))
        assertTrue(isDuplicateErrorAgentText("HTTP 502", "进程非零退出 · 1 · HTTP 502"))
        assertFalse(isDuplicateErrorAgentText("已完成第一步分析，正在修改配置。", "Claude Code 本轮失败：HTTP 502 Bad Gateway"))

        val partialOk = TimelineItem.AgentMessage("a-partial", "已完成第一步分析，正在修改配置。", streaming = false)
        val dupErrBubble = TimelineItem.AgentMessage("a-dup", "Prompt is too long", streaming = false)
        val errNotice = TimelineItem.Notice("n-err", "Claude Code 本轮失败：Prompt is too long", error = true)
        val cleanedTimeline = normalizeSoftErrorTimelineItems(listOf(realUser, partialOk, dupErrBubble, errNotice), allTurns = true)
        assertEquals(listOf(realUser, partialOk, errNotice), cleanedTimeline)

        // 5. 中断时清理合成中断/软错误助手气泡并保留正常中途回复；同轮重复 Notice 幂等去重
        val strayAbort = TimelineItem.AgentMessage("a-ab", "Request was aborted.", streaming = false)
        assertEquals(
            listOf(realUser, partialOk),
            stripCurrentTurnInterruptAgentMessages(listOf(realUser, partialOk, strayAbort)),
        )
        assertTrue(hasCurrentTurnNotice(listOf(realUser, TimelineItem.Notice("i1", "已中断", error = false)), "已中断", error = false))
        assertFalse(hasCurrentTurnNotice(listOf(realUser, TimelineItem.Notice("i1", "已中断", error = false), TimelineItem.UserMessage("u2", "下一轮")), "已中断", error = false))

        // 6. 旧快照缓存反序列化时自动过滤 `[Request interrupted by user]` 与重复报错助手文本
        val tmpDir = Files.createTempDirectory("galiais-synth-snap").toFile()
        try {
            val cache = ConversationSnapshotCache(tmpDir)
            val key = ConversationKey(EngineKind.CLAUDE, "sess-int-snap")
            val state = ConversationState(
                summary = ConversationSummary(key, "测试", "", "/home/agent/workspace", 2000L),
                items = listOf(realUser, cmd, bogusInterruptUser, dupErrBubble, errNotice),
                loaded = true,
                running = false,
            )
            assertTrue(cache.save(key, state))
            val loaded = cache.load(key)
            assertEquals(listOf(realUser, cmd, errNotice), loaded?.items)
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
