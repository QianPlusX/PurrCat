package com.galiais.agent.acceptance

import com.galiais.agent.ui.SnackbarHostState
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ChatScreen
import com.galiais.agent.ui.GaliaisTheme
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/** Exercises activity transitions and the scroll control on the production chat screen. */
@RunWith(AndroidJUnit4::class)
class ActivityStatusAcceptanceTest {
    @get:Rule(order = 1) val evidence = object : TestWatcher() {
        override fun failed(error: Throwable, description: Description) {
            runCatching { screenshot("${description.methodName}-failure") }
            DeviceEvidence.write("${description.methodName}-failure.txt", error.stackTraceToString().toByteArray(), "text/plain")
        }
    }
    @get:Rule(order = 0) val compose = mainScreenComposeRule()
    private lateinit var app: GaliaisApplication
    private lateinit var fixture: ProtocolFixture
    private lateinit var key: ConversationKey
    private val header = "trace-status-status-user"
    private val thinking = "thinking-status-reason"

    @After fun close() { if (::fixture.isInitialized) fixture.close() }
    @Test fun codexActivityStatus() = verify(EngineKind.CODEX)
    @Test fun claudeActivityStatus() = verify(EngineKind.CLAUDE)
    @Test fun antigravityActivityStatus() = verify(EngineKind.of("antigravity"))

    @Test fun codexWireSummaryCommandAndExitStatus() {
        start(EngineKind.CODEX)
        update { it.copy(focusText = null, items = it.items.take(1)) }
        fun send(method: String, payload: JSONObject) {
            compose.runOnUiThread {
                fixture.emit(key.engine, JSONObject().put("method", method)
                    .put("params", payload.put("threadId", key.id).put("turnId", "status-turn")))
            }
        }
        send("item/reasoning/summaryTextDelta", JSONObject().put("itemId", "r1").put("summaryIndex", 0).put("delta", "核对构建配置"))
        waitForStatus("核对构建配置")
        send("item/completed", JSONObject().put("item", JSONObject().put("id", "r1").put("type", "reasoning")))
        val shell = JSONObject().put("id", "cmd").put("type", "commandExecution").put("command", "/bin/bash -lc 'npm test'")
        send("item/started", JSONObject().put("item", shell.put("status", "inProgress")))
        waitForStatus("正在运行命令 · npm test")
        send("item/completed", JSONObject().put("item", shell.put("status", "completed").put("exitCode", 0)))
        waitForStatus("等待响应 · 已完成 · npm test · 退出码 0")
        screenshot("codex-wire-exit")
    }

    @Test fun claudeWireTaskProgressAndFile() {
        start(EngineKind.CLAUDE)
        update { it.copy(focusText = null, items = it.items.take(1)) }
        fun send(message: JSONObject) {
            compose.runOnUiThread {
                fixture.emit(key.engine, JSONObject().put("method", "claude/message")
                    .put("params", JSONObject().put("sessionId", key.id).put("message", message)))
            }
        }
        send(JSONObject().put("type", "system").put("subtype", "task_progress")
            .put("task_id", "review").put("summary", "核对依赖版本").put("description", "检查项目"))
        waitForStatus("任务进度 · 核对依赖版本")
        val tool = JSONObject().put("type", "tool_use").put("id", "read").put("name", "Read")
            .put("input", JSONObject().put("file_path", "/workspace/README.md"))
        send(JSONObject().put("type", "assistant").put("message",
            JSONObject().put("id", "msg1").put("content", JSONArray().put(tool))))
        waitForStatus("正在读取文件 · README.md")
        screenshot("claude-wire-read")
    }

    private fun waitForStatus(expected: String) {
        compose.waitUntil(5000) {
            compose.mainClock.advanceTimeBy(100)
            compose.onAllNodes(hasTestTag(header) and hasText(expected), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        node(header).assertIsDisplayed().assertTextEquals(expected)
    }

    private fun start(kind: EngineKind, history: List<TimelineItem> = emptyList()) {
        compose.mainClock.autoAdvance = false
        app = compose.activity.application as GaliaisApplication
        key = ConversationKey(kind, "activity-status-${kind.id}")
        compose.runOnUiThread {
            app.conversations.conversations.value.keys.toList().forEach(app.conversations::remove)
            fixture = ProtocolFixture(app)
            app.settings.trust(app.filesDir.path)
            app.conversations.update(key) { it.copy(
                summary = it.summary.copy(title = "${kind.label} activity status", cwd = app.filesDir.path),
                loaded = true, running = true, activeTurnId = "status-turn", focusText = "执行既定计划",
                items = history + listOf(TimelineItem.UserMessage("status-user", "检查当前任务的状态变化。"),
                    TimelineItem.Reasoning("reason", "**分析执行流程**\n检查状态更新的位置。", streaming = true)),
            ) }
        }
        compose.setContent {
            GaliaisTheme(dark = false) { ChatScreen(app, key, SnackbarHostState(), onBack = {}, onOpenConversation = {}) }
        }
        settle()
    }

    private fun verify(kind: EngineKind) {
        start(kind)
        node(header).assertTextEquals("分析执行流程")
        node(thinking).assertTextEquals("分析执行流程")
        animation(header, moving = true)
        animation(thinking, moving = true)
        screenshot("${kind.id}-thinking-status")
        update { it.copy(items = it.items.map { item ->
            if (item is TimelineItem.Reasoning) item.copy(text = "定位状态同步边界") else item
        }) }
        node(header).assertTextEquals("定位状态同步边界")
        node(thinking).assertTextEquals("定位状态同步边界")

        requestApproval()
        node(header).assertTextEquals("等待确认")
        if (kind == EngineKind.CLAUDE) {
            compose.onNodeWithText("本次申请访问的域名").assertIsDisplayed()
            compose.onNodeWithText("docs.example").assertIsDisplayed()
        }
        animation(header, moving = false)
        animation(thinking, moving = false)
        compose.onNodeWithText("允许本次").performClick()
        settle()
        node(header).assertTextEquals("定位状态同步边界")
        animation(header, moving = true)

        update { it.copy(items = it.items.map { item ->
            if (item is TimelineItem.Reasoning) item.copy(streaming = false) else item
        } + TimelineItem.CommandRun("command", "cat README.md", app.filesDir.path, "", null, ItemStatus.RUNNING)
            + TimelineItem.ToolCall("trailing", "read_file", "{}", "Done", ItemStatus.COMPLETED)) }
        node(header).assertTextEquals("正在读取文件 · README.md")
        animation(thinking, moving = false)
        screenshot("${kind.id}-tool-status")
        update { it.copy(items = it.items.map { item ->
            if (item is TimelineItem.CommandRun) item.copy(status = ItemStatus.COMPLETED, exitCode = 0) else item
        } + TimelineItem.AgentMessage("answer", "本轮已完成", streaming = true, phase = "final_answer")) }
        node(header).assertTextEquals("正在回复")
        update { it.copy(running = false, items = it.items.map { item -> item.finishStreaming(100L) }) }
        node(header).assertTextEquals("执行记录 · 思考 · 2 步操作")
        animation(header, moving = false)
        // An interrupted provider may leave an old streaming flag in its last item.
        update { it.copy(items = it.items.filterNot { item -> item is TimelineItem.AgentMessage }.map { item ->
            if (item is TimelineItem.Reasoning) item.copy(streaming = true) else item
        }) }
        animation(header, moving = false)
        animation(thinking, moving = false)
        DeviceEvidence.write("${kind.id}-activity-status-passed.json", JSONObject().put("engine", kind.id)
            .put("summaryUpdates", true).put("toolUpdates", true).put("approvalPausesAnimation", true)
            .put("completedReasoningStatic", true).put("completedAndInterruptedTurnStatic", true)
            .toString(2).toByteArray(), "application/json")
    }

    @Test fun slashSuggestionsStayBelowRunningActionsAndTouchTheEditorWithIme() {
        val history = (0 until 20).flatMap { i -> listOf(
            TimelineItem.UserMessage("user-$i", "任务 $i"),
            TimelineItem.AgentMessage("answer-$i", "历史回答 $i\n".repeat(5), phase = "final_answer"),
        ) }
        start(EngineKind.CODEX, history)
        node("chat-timeline").performTouchInput {
            swipeDown(startY = height * 0.25f, endY = height * 0.65f, durationMillis = 400)
        }
        settle()
        val input = compose.onNode(hasSetTextAction())
        input.performClick()
        settle()
        compose.waitUntil(10_000) {
            compose.runOnUiThread {
                ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
        }
        settle()
        fun bounds(tag: String) = node(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val before = bounds("chat-editor-card")
        for (draft in listOf("/", "／queue")) {
            input.performTextReplacement(draft)
            settle()
            val editor = bounds("chat-editor-card")
            val panel = bounds("chat-inline-slash-popup")
            val dock = bounds("chat-queue-steer-dock")
            val latest = bounds("scroll-to-latest")
            assertTrue(dock.contains(latest.center))
            assertTrue(dock.bottom <= panel.top + 1f)
            for (label in listOf("排队", "引导")) {
                val button = compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue(button.bottom <= panel.top + 1f)
            }
            assertEquals(editor.left, panel.left, 1f)
            assertEquals(editor.right, panel.right, 1f)
            assertEquals(before.bottom, editor.bottom, 1f)
            assertTrue(editor.top - panel.bottom in 0f..(8f * compose.activity.resources.displayMetrics.density))
            input.assertIsFocused().assertTextEquals(draft)
        }
        compose.onNodeWithText("/queue").assertIsDisplayed().performClick()
        settle()
        node("chat-inline-slash-popup").assertDoesNotExist()
        compose.onNodeWithText("消息队列与后台终端").assertIsDisplayed()
        assertTrue(fixture.sent("turn/start").isEmpty() && fixture.sent("turn/steer").isEmpty())
    }

    @Test fun runningScrollControlUsesDotsAndStillScrollsToTheLatestMessage() {
        val history = (0 until 20).flatMap { index -> listOf(
            TimelineItem.UserMessage("old-user-$index", "历史任务 $index"),
            TimelineItem.AgentMessage("old-answer-$index", "历史任务 $index 已完成。\n".repeat(5), phase = "final_answer"),
        ) }
        start(EngineKind.CODEX, history)
        fun checkCentered() {
            val list = node("chat-timeline").fetchSemanticsNode().boundsInRoot
            val control = node("scroll-to-latest").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertEquals(list.center.x, control.center.x, 1f)
        }
        compose.onNodeWithTag("chat-timeline").performTouchInput {
            swipeDown(startY = height * 0.25f, endY = height * 0.65f, durationMillis = 400)
        }
        settle()
        node("scroll-running-dots").assertIsDisplayed()
        node("scroll-idle-arrow").assertDoesNotExist()
        animation("scroll-running-dots", moving = true)
        checkCentered()
        screenshot("running-scroll-dots")
        val original = node("chat-timeline").fetchSemanticsNode().boundsInRoot
        compose.onNode(hasSetTextAction()).performTextReplacement("逐项复核输出和失败用例\n".repeat(9))
        settle()
        val viewport = node("chat-timeline").fetchSemanticsNode().boundsInRoot
        val composer = node("chat-composer").fetchSemanticsNode().boundsInRoot
        assertTrue(viewport.height < original.height)
        assertTrue(viewport.bottom <= composer.top + 1f)
        val dock = node("chat-queue-steer-dock").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(dock.contains(node("scroll-to-latest").fetchSemanticsNode().boundsInRoot.center))
        checkCentered()
        screenshot("long-draft-scroll-control")
        compose.onNodeWithTag("scroll-to-latest").performClick()
        settle()
        node(thinking).assertIsDisplayed()
        compose.onNodeWithTag("scroll-to-latest").assertDoesNotExist()
        compose.onNode(hasSetTextAction()).performTextClearance()
        settle()
        compose.onNodeWithTag("chat-timeline").performTouchInput {
            swipeDown(startY = height * 0.25f, endY = height * 0.65f, durationMillis = 400)
        }
        settle()
        update { it.copy(running = false, items = it.items.map { item -> item.finishStreaming(100L) }
            + TimelineItem.AgentMessage("answer", "本轮已完成", phase = "final_answer")) }
        node("scroll-idle-arrow").assertIsDisplayed()
        node("scroll-running-dots").assertDoesNotExist()
        animation("scroll-idle-arrow", moving = false)
        checkCentered()
        val idle = node("scroll-to-latest").fetchSemanticsNode().boundsInRoot
        assertTrue(idle.bottom <= node("chat-composer").fetchSemanticsNode().boundsInRoot.top)
        screenshot("idle-scroll-arrow")
        compose.onNodeWithTag("scroll-to-latest").performClick()
        settle()
        compose.onNodeWithText("本轮已完成").assertIsDisplayed()
        compose.onNodeWithTag("scroll-to-latest").assertDoesNotExist()
        DeviceEvidence.write("scroll-control-passed.json", JSONObject().put("runningDots", true)
            .put("completedArrow", true).put("bothStatesScrollToLatest", true).toString(2).toByteArray(), "application/json")
    }

    private fun requestApproval() {
        val params = JSONObject()
        val method = when (key.engine.id) {
            "codex" -> {
                params.put("threadId", key.id).put("command", "pwd").put("cwd", app.filesDir.path)
                "item/commandExecution/requestApproval"
            }
            "claude" -> {
                params.put("sessionId", key.id).put("kind", "permission").put("toolName", "Bash")
                    .put("input", JSONObject().put("command", "pwd").put("allowed_domains", JSONArray().put("docs.example")))
                "galiais/userRequest"
            }
            else -> {
                params.put("agentId", key.engine.id).put("sessionId", key.id)
                    .put("toolCall", JSONObject().put("title", "Read workspace").put("kind", "read"))
                    .put("options", JSONArray().put(JSONObject().put("optionId", "once").put("name", "允许本次").put("kind", "allow_once")))
                "agent/requestPermission"
            }
        }
        compose.runOnUiThread { fixture.emit(key.engine, JSONObject().put("id", "status-approval").put("method", method).put("params", params)) }
        compose.waitUntil(5000) { app.conversations.requests.value.any { it.requestId == "status-approval" } }
        settle()
    }

    private fun update(change: (ConversationState) -> ConversationState) {
        compose.runOnUiThread { app.conversations.update(key, block = change) }
        settle()
    }
    private fun node(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true)
    private fun settle() { compose.mainClock.advanceTimeBy(1200); compose.waitForIdle() }
    private fun animation(tag: String, moving: Boolean) {
        val first = node(tag).captureToImage().asAndroidBitmap()
        var changed = false
        repeat(5) {
            compose.mainClock.advanceTimeBy(260)
            compose.waitForIdle()
            changed = changed || !first.sameAs(node(tag).captureToImage().asAndroidBitmap())
        }
        assertEquals("Unexpected animation state for $tag", moving, changed)
    }
    private fun screenshot(name: String) {
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: error("Screenshot unavailable")
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        DeviceEvidence.write("$name.png", bytes, "image/png")
    }
}
