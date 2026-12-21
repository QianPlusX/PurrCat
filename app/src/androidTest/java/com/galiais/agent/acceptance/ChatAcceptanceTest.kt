package com.galiais.agent.acceptance

import com.galiais.agent.ui.SnackbarHostState
import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.CliRpcConnection
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.VmRuntimeService
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ChatScreen
import com.galiais.agent.ui.GaliaisTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/** Real Compose UI, engine adapters and approval response serialization on Android. */
@RunWith(AndroidJUnit4::class)
class ChatAcceptanceTest {
    @get:Rule(order = 1) val evidence = object : TestWatcher() {
        override fun failed(error: Throwable, description: Description) {
            runCatching { screenshot("${description.methodName}-failure") }
            DeviceEvidence.write("${description.methodName}-failure.txt", error.stackTraceToString().toByteArray(), "text/plain")
        }
    }
    @get:Rule(order = 0) val compose = mainScreenComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var app: GaliaisApplication
    private lateinit var fixture: ProtocolFixture
    private lateinit var key: ConversationKey
    private var sequence = 0
    private var originalCodexMode: String? = null

    @After fun close() {
        originalCodexMode?.let { app.settings.setCodexCollaborationMode(it) }
        if (::fixture.isInitialized) fixture.close()
    }

    @Test fun codexApprovalAndPlan() = verify(EngineKind.CODEX)
    @Test fun claudeApprovalAndPlan() = verify(EngineKind.CLAUDE)
    @Test fun antigravityApprovalAndPlan() = verify(EngineKind.of("antigravity"))

    @Test fun secondaryLaunchWaitsWithoutDismissingTheActiveKeyboard() {
        val activity = compose.activity
        check(activity.packageName == "com.galiais.agent.acceptance")
        lateinit var editor: android.widget.EditText
        compose.runOnUiThread {
            editor = android.widget.EditText(activity).apply { setText("keep draft") }
            activity.setContentView(editor)
            check(editor.display.displayId == android.view.Display.DEFAULT_DISPLAY && editor.requestFocus())
            androidx.core.view.WindowCompat.getInsetsController(activity.window, editor)
                .show(WindowInsetsCompat.Type.ime())
        }
        fun keyboardVisible() = ViewCompat.getRootWindowInsets(editor)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        compose.waitUntil(5_000) {
            compose.runOnUiThread { editor.hasWindowFocus() && editor.isFocused && keyboardVisible() }
        }
        var interrupted = false
        val monitor = android.view.ViewTreeObserver.OnPreDrawListener {
            if (!editor.hasWindowFocus() || !editor.isFocused || !keyboardVisible()) interrupted = true
            true
        }
        compose.runOnUiThread { editor.viewTreeObserver.addOnPreDrawListener(monitor) }
        try {
            assertEquals(true, kotlinx.coroutines.runBlocking { instrumentation.readMainImeForAcceptance() })
            val blocked = assertThrows(IllegalStateException::class.java) {
                IsolatedTestDisplay(imeTimeoutMs = 900L).use { fail("secondary window opened while typing") }
            }
            assertTrue(blocked.message.orEmpty().contains("main keyboard"))
            compose.runOnUiThread {
                assertFalse("keyboard or focus changed during the probe", interrupted)
                assertTrue(editor.hasWindowFocus() && editor.isFocused && keyboardVisible())
                assertEquals("keep draft", editor.text.toString())
            }
        } finally {
            compose.runOnUiThread { editor.viewTreeObserver.removeOnPreDrawListener(monitor) }
        }
        // Only dismiss the keyboard attached to the test's own editor, then check recovery.
        compose.runOnUiThread {
            check(editor.hasWindowFocus() && editor.isFocused)
            androidx.core.view.WindowCompat.getInsetsController(activity.window, editor)
                .hide(WindowInsetsCompat.Type.ime())
        }
        compose.waitUntil(5_000) { compose.runOnUiThread { !keyboardVisible() } }
        instrumentation.requireMainImeIdle()
        assertEquals(false, kotlinx.coroutines.runBlocking { instrumentation.readMainImeForAcceptance() })
        IsolatedTestDisplay().use { display ->
            assertEquals(display.displayId, display.activity.window.decorView.display.displayId)
            assertTrue(display.displayId > 0)
        }
    }

    @Test fun restoredCodexControlCallsReachTheSameHubExactlyOnce() {
        app = compose.activity.application as GaliaisApplication
        key = ConversationKey(EngineKind.CODEX, "device-control-compat")
        compose.runOnUiThread {
            fixture = ProtocolFixture(app, ready = true)
            app.conversations.update(key) { it.copy(loaded = true, running = true, activeTurnId = "compat") }
        }
        val method = "hostControl/call"
        val tools = listOf("${PREVIOUS_NAMESPACE}_ctl", GALIAIS_CTL_TOOL)
        for ((index, tool) in tools.withIndex()) {
            val id = "control-$index"
            val args = JSONObject().put("action", "hostHealth")
            val packet = JSONObject().put("id", id).put("method", "item/tool/call").put("params",
                JSONObject().put("threadId", key.id).put("tool", tool).put("arguments", args))
            compose.runOnUiThread { fixture.emit(key.engine, packet) }
            compose.waitUntil(5000) { fixture.sent(method).size > index }
            val request = fixture.sent(method)[index]
            assertEquals("hostHealth", request.getJSONObject("params").getString("action"))
            assertEquals("codex", request.getJSONObject("params").getString("engine"))
            fixture.complete(request, JSONObject("""{"ok":true,"data":{"protocol":"fixture"}}"""))
            compose.waitUntil(5000) { fixture.reply(id) != null }
            val result = fixture.reply(id)!!.getJSONObject("result")
            assertTrue(result.getBoolean("success"))
            assertTrue(result.getJSONArray("contentItems").getJSONObject(0).getString("text").contains("fixture"))
        }
        assertEquals(tools.size, fixture.sent(method).size)
    }

    @Test fun composerUsageDistinguishesZeroUnknownAndMissingReadings() {
        val sample = androidx.compose.runtime.mutableStateOf<Pair<Boolean, Float?>>(true to 0f)
        compose.setContent {
            GaliaisTheme(dark = true) {
                com.galiais.agent.ui.ComposerBorderlessContextRing(sample.value.second, sample.value.first, false, {})
            }
        }
        compose.onNodeWithContentDescription("上下文用量 0%").assertHasClickAction().assertIsDisplayed()
        compose.runOnIdle { sample.value = true to 0.5f }
        compose.onNodeWithContentDescription("上下文用量 50%").assertIsDisplayed()
        compose.runOnIdle { sample.value = true to null }
        compose.onNodeWithContentDescription("已统计用量，上限未知").assertIsDisplayed()
        compose.runOnIdle { sample.value = false to null }
        compose.onNodeWithContentDescription("尚无上下文用量数据").assertIsDisplayed()
    }

    @Test fun codexModeSelectionAndNativePlanReview() {
        app = compose.activity.application as GaliaisApplication
        key = ConversationKey(EngineKind.CODEX, "device-codex-plan")
        compose.runOnUiThread {
            app.conversations.conversations.value.keys.toList().forEach(app.conversations::remove)
            fixture = ProtocolFixture(app)
            originalCodexMode = app.settings.state.value.codexCollaborationMode
            app.settings.setCodexCollaborationMode("plan")
            app.settings.trust(app.filesDir.path)
            app.conversations.update(key) { it.copy(
                summary = it.summary.copy(title = "Codex plan review", cwd = app.filesDir.path),
                loaded = true, collaborationMode = null, approvalPolicy = "never", approvalsReviewer = "user",
            ) }
        }
        compose.setContent {
            GaliaisTheme(dark = false) {
                ChatScreen(app, key, SnackbarHostState(), onBack = {}, onOpenConversation = {})
            }
        }
        compose.onNodeWithContentDescription("计划模式，审批：", substring = true).assertIsDisplayed().performClick()
        compose.onNodeWithText("执行模式").performClick()
        compose.onNodeWithContentDescription("权限模式：完全访问").assertIsDisplayed()
        assertEquals("default", app.conversations.state(key)?.collaborationMode)
        assertEquals("never", app.conversations.state(key)?.approvalPolicy)

        event("item/completed", JSONObject().put("threadId", key.id).put("item", JSONObject()
            .put("id", "plain-plan").put("type", "agentMessage").put("text", "1. Inspect the screen.\nPlease approve this plan.")))
        assertTrue(app.conversations.state(key)?.items?.none { it is TimelineItem.Plan } == true)
        compose.onNodeWithText("批准并执行").assertDoesNotExist()

        for (sentMode in listOf("plan", "default")) {
            val nextMode = if (sentMode == "plan") "default" else "plan"
            compose.runOnUiThread {
                app.conversations.update(key) { it.copy(items = emptyList(), collaborationMode = sentMode) }
                // Capture the same submitted snapshot as turn/start without contacting a provider.
                @Suppress("UNCHECKED_CAST")
                (getField(app.conversations.codex, "submittedModes") as MutableMap<String, CodexTurnMode>)[key.id] =
                    CodexTurnMode(sentMode, "plan")
            }
            event("turn/started", JSONObject().put("threadId", key.id).put("turn", JSONObject().put("id", "turn-$sentMode")))
            compose.onNodeWithContentDescription(if (sentMode == "plan") "计划模式，审批：" else "权限模式：", substring = true).performClick()
            compose.onNodeWithText("工作模式 · 下轮生效").assertIsDisplayed()
            compose.onNodeWithText(if (nextMode == "plan") "计划模式" else "执行模式").performClick()
            event("thread/settings/updated", JSONObject().put("threadId", key.id).put("threadSettings", JSONObject()
                .put("collaborationMode", JSONObject().put("mode", sentMode))))
            assertEquals(nextMode, app.conversations.state(key)?.collaborationMode)
            event("item/completed", JSONObject().put("threadId", key.id).put("item", JSONObject()
                .put("id", "native-$sentMode").put("type", "plan").put("text", "# UI review\n1. Inspect the approval controls.")))
            event("turn/completed", JSONObject().put("threadId", key.id).put("turn", JSONObject()
                .put("id", "turn-$sentMode").put("status", "completed")))
            val plan = app.conversations.state(key)!!.items.filterIsInstance<TimelineItem.Plan>().single()
            assertEquals(sentMode == "plan", plan.requestFeedback)
            assertEquals(if (sentMode == "plan") ItemStatus.RUNNING else ItemStatus.COMPLETED, plan.status)
            if (sentMode == "plan") {
                compose.onNodeWithText("批准并执行").assertIsDisplayed()
                compose.onNodeWithText("提出修改意见").assertIsDisplayed()
                screenshot("codex-native-plan-review")
            }
        }
        DeviceEvidence.write("codex-plan-review-passed.json", JSONObject().put("inheritedModeVisible", true)
            .put("modeMenu", true).put("plainTextNotAPlan", true).put("submittedModePreserved", true)
            .put("nativeReviewControls", true).toString(2).toByteArray(), "application/json")
    }

    private fun verify(kind: EngineKind) {
        // Automatic advancement cancels infinite animations in Compose tests.
        // Keep a manual clock from the first composition so real spinner frames can be compared.
        compose.mainClock.autoAdvance = false
        app = compose.activity.application as GaliaisApplication
        key = ConversationKey(kind, "device-${kind.id}")
        compose.runOnUiThread {
            app.conversations.conversations.value.keys.toList().forEach(app.conversations::remove)
            fixture = ProtocolFixture(app)
            app.settings.trust(app.filesDir.path)
            app.settings.setConversationDraft(key.route, "Draft retained")
            app.conversations.update(key) { it.copy(
                summary = it.summary.copy(title = "${kind.label} device acceptance", cwd = app.filesDir.path),
                loaded = true, running = true, activeTurnId = "device-turn",
                items = listOf(TimelineItem.UserMessage("user", "Check approvals and plan progress on this device.")),
            ) }
        }
        compose.setContent {
            GaliaisTheme(dark = false) {
                ChatScreen(app, key, SnackbarHostState(), onBack = {}, onOpenConversation = {})
            }
        }
        updatePlan(listOf("in_progress", "pending", "pending"))
        assertPlanAboveComposer()
        compose.onNodeWithTag("plan-toggle").assert(state("已折叠"))
        compose.onNodeWithTag("plan-step-0").assertDoesNotExist()
        screenshot("${kind.id}-compact-progress")
        compose.onNodeWithTag("plan-toggle").performClick()
        settleUi()
        compose.onNodeWithTag("plan-toggle").assert(state("已展开")).performClick()
        settleUi()
        compose.onNodeWithTag("plan-toggle").assert(state("已折叠"))
        compose.onNodeWithTag("plan-step-0").assertDoesNotExist()
        updatePlan(listOf("in_progress", "pending", "pending"))
        compose.onNodeWithTag("plan-toggle").assert(state("已折叠"))
        compose.onNodeWithTag("plan-toggle").performClick()
        settleUi()
        compose.onNodeWithTag("plan-step-0").assert(state("执行中"))
        compose.onNodeWithTag("plan-step-1").assert(state("待执行"))
        assertAnimation("plan-step-0", moving = true)
        screenshot("${kind.id}-running")

        requestApproval("approve-1", long = true)
        compose.onNodeWithTag("chat-composer").assertIsDisplayed()
        assertApprovalAboveComposer()
        compose.onNode(hasSetTextAction()).assertTextEquals("Draft retained")
        screenshot("${kind.id}-approval")

        compose.onNode(hasSetTextAction()).performClick()
        settleUi()
        compose.onNode(hasSetTextAction()).performTextInput(" while waiting")
        settleUi()
        compose.waitUntil(10_000) {
            var visible = false
            instrumentation.runOnMainSync {
                visible = ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            visible
        }
        assertApprovalAboveComposer()
        assertPlanAboveComposer()
        compose.onNodeWithTag("plan-toggle").assert(state("已折叠")).performClick()
        settleUi()
        compose.onNodeWithTag("plan-toggle").assert(state("已展开")).performClick()
        settleUi()
        compose.onNodeWithTag("plan-toggle").assert(state("已折叠"))
        compose.onNode(hasSetTextAction()).assertTextContains("while waiting", substring = true)
        assertAnimation("chat-plan", moving = false)
        screenshot("${kind.id}-approval-keyboard")
        compose.onNodeWithText("允许本次").assertIsDisplayed().performClick()
        compose.waitUntil(5000) { app.conversations.requests.value.isEmpty() }
        compose.waitUntil(5000) { fixture.reply("approve-1") != null }
        settleUi()
        val allowed = fixture.reply("approve-1")!!.getJSONObject("result")
        when (kind.id) {
            "codex" -> assertEquals("accept", allowed.getString("decision"))
            "claude" -> assertEquals("allow", allowed.getString("behavior"))
            else -> assertEquals("once", allowed.getJSONObject("outcome").getString("optionId"))
        }
        compose.onNode(hasSetTextAction()).assertTextContains("while waiting", substring = true)
        instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitUntil(5000) {
            settleUi()
            compose.onAllNodesWithTag("plan-step-0").fetchSemanticsNodes().isNotEmpty()
        }

        updatePlan(listOf("completed", "in_progress", "pending"))
        compose.onNodeWithTag("plan-step-0").assert(state("已完成"))
        compose.onNodeWithText("${kind.label} 执行步骤").assertDoesNotExist()
        compose.onNodeWithTag("plan-progress").assertIsDisplayed().assertRangeInfoEquals(
            androidx.compose.ui.semantics.ProgressBarRangeInfo(1f / 3f, 0f..1f),
        )
        compose.onNodeWithTag("plan-step-1").assert(state("执行中"))
        assertAnimation("plan-step-0", moving = false)
        assertAnimation("plan-step-1", moving = true)
        screenshot("${kind.id}-next-step")

        // More than one outstanding approval must remain navigable and independently resolvable.
        requestApproval("approve-2")
        requestApproval("approve-3")
        compose.onNodeWithText("1/2").assertIsDisplayed()
        compose.onNodeWithText("›").performClick()
        settleUi()
        compose.onNodeWithText("2/2").assertIsDisplayed()
        compose.onNodeWithText("允许本次").assertIsDisplayed().performClick()
        compose.waitUntil(5000) { fixture.reply("approve-3") != null }
        settleUi()
        compose.onNodeWithText("拒绝", useUnmergedTree = true).assertIsDisplayed().performClick()
        settleUi()
        compose.onNodeWithText("拒绝并让其继续").assertIsDisplayed().performClick()
        compose.waitUntil(5000) { fixture.reply("approve-2") != null }
        val denied = fixture.reply("approve-2")!!.getJSONObject("result")
        when (kind.id) {
            "codex" -> assertEquals("decline", denied.getString("decision"))
            "claude" -> assertEquals("deny", denied.getString("behavior"))
            else -> assertEquals("cancelled", denied.getJSONObject("outcome").getString("outcome"))
        }
        compose.waitUntil(5000) { app.conversations.requests.value.isEmpty() }

        compose.runOnUiThread { app.conversations.update(key) { it.copy(running = false) } }
        settleUi()
        assertPlanInHistory()
        compose.onNodeWithTag("plan-toggle").assert(state("已折叠")).performClick()
        settleUi()
        compose.onNodeWithTag("plan-step-1").assert(state("未完成"))
        assertAnimation("plan-step-1", moving = false)
        screenshot("${kind.id}-paused")
        compose.runOnUiThread { app.conversations.update(key) { it.copy(running = true) } }
        updatePlan(listOf("completed", "completed", "completed"))
        settleUi()
        assertPlanInHistory()
        // This turn was already opened after a stop; updating it must not add a second output.
        assertEquals(1, compose.onAllNodesWithTag("plan-output-user").fetchSemanticsNodes().size)
        if (compose.onAllNodesWithTag("plan-step-0").fetchSemanticsNodes().isEmpty()) {
            compose.onNodeWithTag("plan-toggle").performClick()
        }
        settleUi()
        repeat(3) { compose.onNodeWithTag("plan-step-$it").assert(state("已完成")) }
        assertAnimation("plan-step-2", moving = false)
        screenshot("${kind.id}-complete")
        compose.runOnUiThread { app.conversations.update(key) { it.copy(running = false) } }
        settleUi()
        compose.onNodeWithTag("plan-toggle").assert(state("已展开"))
        compose.onNodeWithTag("plan-toggle").performClick()
        settleUi()
        compose.onNodeWithTag("chat-plan").assertDoesNotExist()
        screenshot("${kind.id}-complete-in-history")
        val expectedOutput = (app.conversations.state(key)!!.items.first() as TimelineItem.UserMessage).executionPlan
        compose.runOnUiThread {
            app.conversations.mutateItem(key, "user", { null }) {
                (it as TimelineItem.UserMessage).copy(id = "confirmed-user")
            }
        }
        val historyUser = TimelineItem.UserMessage("confirmed-user", "Check approvals and plan progress on this device.")
        var restored: TimelineItem.UserMessage? = null
        compose.waitUntil(5000) {
            restored = app.conversations.restoreMessageMetadata(key, historyUser) as TimelineItem.UserMessage
            restored.executionPlan == expectedOutput
        }
        compose.runOnUiThread {
            // Simulate a fresh provider history page, which contains no local progress metadata.
            app.conversations.update(key, restoringHistory = true) { it.copy(items = listOf(restored!!),
                plan = listOf(PlanStep("Old provider snapshot", "pending")), planExplanation = null) }
        }
        settleUi()
        assertPlanInHistory("confirmed-user")
        compose.runOnUiThread {
            app.conversations.upsertItem(key, TimelineItem.UserMessage("next-user", "Continue with another task."))
            app.conversations.update(key) { it.copy(running = true) }
        }
        settleUi()
        compose.onNodeWithTag("chat-plan").assertDoesNotExist()
        assertEquals(listOf("completed", "completed", "completed"),
            (app.conversations.state(key)!!.items.first() as TimelineItem.UserMessage).executionPlan!!.steps.map { it.status })
        updatePlan(listOf("in_progress", "pending", "pending"))
        assertPlanAboveComposer()
        updatePlan(emptyList())
        compose.onNodeWithTag("chat-plan").assertDoesNotExist()
        DeviceEvidence.write("${kind.id}-passed.json", JSONObject().put("engine", kind.id)
            .put("approvalAboveComposer", true).put("keyboard", true).put("draftRetained", true)
            .put("approvalResponses", true).put("queue", true).put("animatedActiveStep", true)
            .put("completedAndPausedStatic", true).put("clearPlan", true)
            .put("planAboveComposer", true).put("finishedPlanInHistory", true)
            .put("nextTurnDoesNotInheritPlan", true).put("historyRestoredAfterMessageIdChange", true)
            .toString(2).toByteArray(), "application/json")
    }

    private fun state(label: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label)

    private fun assertPlanInHistory(userId: String = "user") {
        compose.onNodeWithTag("chat-plan").assertDoesNotExist()
        compose.waitUntil(5000) {
            settleUi()
            runCatching { compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag("plan-output-$userId")) }.isSuccess
        }
        compose.onNodeWithTag("plan-output-$userId").assertIsDisplayed()
            .assert(hasAnyAncestor(hasTestTag("chat-timeline")))
    }

    private fun assertPlanAboveComposer() {
        val plan = compose.onNodeWithTag("chat-plan").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val composer = compose.onNodeWithTag("chat-composer").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Plan must sit immediately above the composer: $plan / $composer", kotlin.math.abs(plan.bottom - composer.top) <= 2f)
    }

    private fun assertApprovalAboveComposer() {
        settleUi()
        val approval = compose.onNodeWithTag("chat-approval").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val composer = compose.onNodeWithTag("chat-composer").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("Approval overlaps the composer: $approval / $composer", approval.bottom <= composer.top + 1)
        assertTrue("Approval was measured with no usable height", approval.height > 64)
        assertTrue("Composer has no usable height", composer.height > 64)
    }

    private fun assertAnimation(tag: String, moving: Boolean) {
        val autoAdvance = compose.mainClock.autoAdvance
        compose.mainClock.autoAdvance = false
        try {
            compose.mainClock.advanceTimeBy(700)
            compose.waitForIdle()
            val first = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
            compose.mainClock.advanceTimeBy(320)
            compose.waitForIdle()
            val second = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
            assertEquals("Unexpected animation state for $tag", moving, !first.sameAs(second))
        } finally { compose.mainClock.autoAdvance = autoAdvance }
    }

    private fun settleUi() {
        if (!compose.mainClock.autoAdvance) compose.mainClock.advanceTimeBy(700)
        compose.waitForIdle()
    }

    private fun screenshot(name: String) {
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("Device screenshot unavailable")
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        DeviceEvidence.write("$name.png", bytes, "image/png")
    }

    private fun event(method: String, params: JSONObject, id: String? = null) {
        val packet = JSONObject().put("method", method).put("params", params)
        if (id != null) packet.put("id", id)
        compose.runOnUiThread { fixture.emit(key.engine, packet) }
        settleUi()
    }

    private fun requestApproval(id: String, long: Boolean = false) {
        val detail = if (long) (1..30).joinToString("\n") { "Approval detail $it: inspect the acceptance fixture." } else "Inspect the acceptance fixture."
        when (key.engine.id) {
            "codex" -> event("item/commandExecution/requestApproval", JSONObject().put("threadId", key.id)
                .put("command", "pwd").put("reason", detail).put("cwd", app.filesDir.path), id)
            "claude" -> event("galiais/userRequest", JSONObject().put("sessionId", key.id).put("kind", "permission")
                .put("toolName", "Bash").put("input", JSONObject().put("command", "pwd").put("description", detail)), id)
            else -> event("agent/requestPermission", JSONObject().put("agentId", key.engine.id).put("sessionId", key.id)
                .put("toolCall", JSONObject().put("title", "Read workspace").put("kind", "read").put("rawInput", JSONObject().put("command", "pwd").put("description", detail)))
                .put("options", JSONArray().put(JSONObject().put("optionId", "once").put("name", "允许本次").put("kind", "allow_once"))), id)
        }
        compose.waitUntil(5000) { app.conversations.requests.value.any { it.requestId == id } }
        settleUi()
    }

    private fun updatePlan(statuses: List<String>) {
        val labels = listOf("Inspect workspace", "Implement change", "Verify result")
        val entries = JSONArray().apply { statuses.forEachIndexed { index, status ->
            put(JSONObject().put("id", (index + 1).toString()).put("step", labels[index]).put("content", labels[index]).put("status", status))
        } }
        when (key.engine.id) {
            "codex" -> event("turn/plan/updated", JSONObject().put("threadId", key.id).put("plan", entries))
            "claude" -> {
                val id = "todos-${sequence++}"
                fun message(type: String, block: JSONObject) {
                    val body = JSONObject().put("type", type).put("message", JSONObject().put("id", "$type-$id").put("content", JSONArray().put(block)))
                    event("claude/message", JSONObject().put("sessionId", key.id).put("message", body))
                }
                message("assistant", JSONObject().put("type", "tool_use").put("id", id)
                    .put("name", "TodoWrite").put("input", JSONObject().put("todos", entries)))
                message("user", JSONObject().put("type", "tool_result").put("tool_use_id", id).put("content", "Updated"))
            }
            else -> {
                val id = "steps-${sequence++}"
                fun update(value: JSONObject) = event("agent/event", JSONObject().put("agentId", key.engine.id).put("sessionId", key.id).put("kind", "acp-update").put("update", value))
                update(JSONObject().put("sessionUpdate", "tool_call").put("toolCallId", id).put("title", "Run update_steps")
                    .put("status", "in_progress").put("rawInput", JSONObject().put("steps", entries)))
                update(JSONObject().put("sessionUpdate", "tool_call_update").put("toolCallId", id).put("status", "completed"))
            }
        }
        compose.waitUntil(5000) { app.conversations.state(key)?.plan?.map { it.status } == statuses }
        settleUi()
    }
}

/** Records outbound JSON-RPC bytes while leaving production dispatch and serialization intact. */
internal class ProtocolFixture(private val app: GaliaisApplication, private val ready: Boolean = false) : AutoCloseable {
    private val service = VmRuntimeService()
    private val output = ByteArrayOutputStream()
    private val connections = listOf("engine", "claude", "agentHub", "gateway").map { field ->
        CliRpcConnection(app, {}, {}).also { connection ->
            setField(connection, "process", object : Process() {
                override fun getOutputStream() = output
                override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
                override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
                override fun waitFor() = 0
                override fun exitValue() = 0
                override fun destroy() = Unit
            })
            setField(service, field, connection)
        }
    }
    init {
        if (ready) {
            setField(app.conversations.codex, "cachedOpenAiCatalog", null)
            android.content.ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }.set(service, app)
            android.app.Service::class.java.getDeclaredField("mApplication").apply { isAccessible = true }.set(service, app)
            service.onCreate()
            setField(service, "state", "ready")
        }
        setField(app.runtime, "service", service)
        @Suppress("UNCHECKED_CAST")
        (getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>).value = RuntimeSnapshot("ready", "Device acceptance")
    }
    fun emit(engine: EngineKind, packet: JSONObject) {
        val channel = if (engine.id in setOf("codex", "claude")) engine.id else "agent-hub"
        if (packet.has("id")) {
            @Suppress("UNCHECKED_CAST")
            (getField(service, "serverRequests") as MutableMap<String, Pair<String, JSONObject>>)["$channel:${packet.get("id")}"] = channel to packet
        }
        val receive = RuntimeClient::class.java.getDeclaredMethod("receive", VmRuntimeService.RuntimePacket::class.java).apply { isAccessible = true }
        receive.invoke(app.runtime, VmRuntimeService.RuntimePacket.Engine(channel, packet))
    }
    fun reply(id: String): JSONObject? = output.toString(Charsets.UTF_8.name()).lineSequence().filter { it.isNotBlank() }
        .mapNotNull { runCatching { JSONObject(it) }.getOrNull() }.firstOrNull { it.optString("id") == id }
    fun sent(method: String): List<JSONObject> = output.toString(Charsets.UTF_8.name()).lineSequence()
        .mapNotNull { runCatching { JSONObject(it) }.getOrNull() }.filter { it.optString("method") == method }.toList()
    fun complete(request: JSONObject, result: JSONObject = JSONObject(), error: String? = null) {
        val packet = JSONObject().put("id", request.get("id"))
        if (error == null) packet.put("result", result)
        else packet.put("error", JSONObject().put("code", -32000).put("message", error))
        val method = request.optString("method")
        val connection = when {
            method.startsWith("providers/") -> connections.last()
            method.startsWith("session/") || method.startsWith("mcp/") -> connections[1]
            method.startsWith("hostControl/") || method.startsWith("sessions/") || method.startsWith("maintenance/") || method.startsWith("agentConfig/") -> connections[2]
            else -> connections.first()
        }
        CliRpcConnection::class.java.getDeclaredMethod("receive", JSONObject::class.java).apply { isAccessible = true }
            .invoke(connection, packet)
    }
    override fun close() {
        connections.forEach { it.close() }
        setField(app.runtime, "service", null)
        if (ready) {
            setField(service, "state", "stopped")
            service.onDestroy()
        }
    }
}

internal fun getField(target: Any, name: String): Any? = target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
internal fun setField(target: Any, name: String, value: Any?) = target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
