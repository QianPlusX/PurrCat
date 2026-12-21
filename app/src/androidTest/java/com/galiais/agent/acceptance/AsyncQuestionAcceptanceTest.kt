package com.galiais.agent.acceptance

import com.galiais.agent.ui.SnackbarHostState
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import android.view.View
import android.view.autofill.AutofillManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.test.*
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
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

/** Exercises native choice controls through the real adapter and outbound JSON-RPC. */
@RunWith(AndroidJUnit4::class)
class AsyncQuestionAcceptanceTest {
    @get:Rule(order = 0) val compose = createEmptyComposeRule()
    @get:Rule(order = 1) val evidence = object : TestWatcher() {
        override fun failed(error: Throwable, description: Description) {
            runCatching { screenshot("${description.methodName}-failure") }
            DeviceEvidence.write("${description.methodName}-failure.txt", error.stackTraceToString().toByteArray(), "text/plain")
        }
    }
    private lateinit var display: IsolatedTestDisplay
    private lateinit var app: GaliaisApplication
    private lateinit var fixture: ProtocolFixture
    private lateinit var key: ConversationKey
    private val questionId = "async-choice"

    @After fun close() {
        if (!::display.isInitialized) return
        try {
            compose.runOnUiThread {
                display.activity.getSystemService(AutofillManager::class.java)?.cancel()
                display.activity.setContent {}
                if (::key.isInitialized) app.conversations.remove(key)
                if (::fixture.isInitialized) fixture.close()
            }
        } finally {
            display.close()
        }
    }

    @Test fun runningQuestionIsInteractiveRetryableAndRestored() {
        show(running = true)
        question()
        compose.onNodeWithText("引导").assertIsDisplayed()
        compose.onNodeWithText("插话").assertDoesNotExist()
        compose.onNodeWithText("提交").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Continue now").performScrollTo().performClick().assertIsSelected()
        assertTrue(app.conversations.requests.value.isEmpty())
        // A subsequent final answer must not hide the async card inside the trace.
        item(JSONObject().put("id", "later-final").put("type", "agentMessage").put("phase", "final_answer").put("text", "Other work completed."))
        compose.onNodeWithText("Continue now").performScrollTo().assertIsSelected()
        screenshot("async-question-selected")
        compose.onNodeWithText("提交").performScrollTo().performClick()
        val first = awaitRequest("turn/steer")
        assertEquals("device-turn", first.getJSONObject("params").getString("expectedTurnId"))
        assertInput(first, "Continue testing?\n回答：Continue now")
        assertNull(currentQuestion().questionAnswers)
        compose.onNodeWithText("正在提交…").performScrollTo().assertIsNotEnabled()
        fixture.complete(first, error = "Acceptance fixture: retry required")
        compose.waitUntil(5_000) { !currentQuestion().questionSubmitting }
        compose.onNodeWithText("Continue now").performScrollTo().assertIsSelected()
        compose.onNodeWithText("提交").performScrollTo().assertIsEnabled().performClick()
        fixture.complete(awaitRequest("turn/steer", 2))
        compose.waitUntil(5_000) { currentQuestion().questionAnswers != null }
        assertEquals(listOf("Continue now"), currentQuestion().questionAnswers?.get("q_0"))
        assertEquals("Draft retained", app.settings.conversationDraft(key.route))
        replayQuestion()
        compose.onNodeWithText("已提交回答").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("提交").assertDoesNotExist()
        compose.onAllNodesWithText("回答：", substring = true).assertCountEquals(0)
        assertEquals(listOf("Continue now"), currentQuestion().questionAnswers?.get("q_0"))
        screenshot("async-question-answered")
    }

    @Test fun idleMultipleQuestionsSendOneTurnWithCustomAnswer() {
        show(running = false)
        question(multiple = true)
        compose.onNodeWithText("下一题").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText("Later").performScrollTo().performClick()
        compose.onNodeWithText("下一题").performScrollTo().performClick()
        compose.onNodeWithText("输入回答").performScrollTo().performTextInput("After the build completes")
        awaitIsolatedImeHidden()
        compose.waitForIdle()
        compose.onNodeWithText("上一题").performScrollTo().performClick()
        compose.onNodeWithText("Later").performScrollTo().assertIsSelected()
        awaitIsolatedImeHidden()
        compose.waitForIdle()
        val modelsBefore = fixture.sent("model/list").size
        compose.onNodeWithText("提交全部 · 2 项").performScrollTo().performClick()
        val start = awaitRequest("turn/start")
        assertEquals(modelsBefore, fixture.sent("model/list").size)
        assertInput(start, "Continue testing?\n回答：Later\n\nWhen should testing continue?\n回答：After the build completes")
        assertTrue(fixture.sent("turn/steer").isEmpty())
        fixture.complete(start, JSONObject().put("turn", JSONObject().put("id", "new-turn")))
        compose.waitUntil(5_000) { currentQuestion().questionAnswers?.size == 2 }
        assertEquals("Draft retained", app.settings.conversationDraft(key.route))
        compose.onNodeWithText("已提交回答").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithText("回答：", substring = true).assertCountEquals(0)
        assertTrue(app.conversations.state(key)!!.items.filterIsInstance<TimelineItem.UserMessage>()
            .any { it.text.contains("回答：After the build completes") })
        replayQuestion(multiple = true)
        compose.onAllNodesWithText("回答：", substring = true).assertCountEquals(0)
        assertEquals(listOf("After the build completes"), currentQuestion().questionAnswers?.get("q_1"))
        screenshot("async-question-multiple-answered")
    }

    @Test fun skippingAnAsyncQuestionDoesNotStopTheAgentOrSendAnAnswer() {
        show(running = true)
        question()
        compose.onNodeWithText("跳过").performScrollTo().performClick()
        compose.waitUntil(5_000) { currentQuestion().questionAnswers != null }
        assertTrue(currentQuestion().questionAnswers!!.isEmpty())
        assertTrue(app.conversations.state(key)!!.running)
        assertTrue(fixture.sent("turn/steer").isEmpty())
        assertTrue(fixture.sent("turn/start").isEmpty())
        replayQuestion()
        compose.onNodeWithText("已跳过提问").performScrollTo().assertIsDisplayed()
        assertTrue(currentQuestion().questionAnswers!!.isEmpty())
    }

    @Test fun restoredBatchExpandsWithoutExposingSecretAnswers() {
        show(running = false)
        val questions = JSONArray().put(jsonOf("title" to "选择系统"))
            .put(jsonOf("title" to "访问凭据", "isSecret" to true))
            .put(jsonOf("title" to "完成条件"))
        compose.runOnUiThread {
            app.settings.saveAsyncQuestionAnswers(key, questionId, mapOf(
                "q_0" to listOf("Android"), "q_1" to listOf("private-fixture"), "q_2" to listOf("全部通过")))
        }
        item(jsonOf("id" to questionId, "type" to "agentMessage", "delivery" to "async",
            "text" to "批量确认", "questions" to questions))
        compose.onNodeWithText("完成条件").assertDoesNotExist()
        compose.onNodeWithText("展开其余 2 项").performScrollTo().performClick()
        compose.onNodeWithText("回答已隐藏").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("private-fixture", substring = true).assertDoesNotExist()
        compose.onNodeWithText("全部通过").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("收起").performScrollTo().performClick()
        compose.onNodeWithText("完成条件").assertDoesNotExist()
    }

    @Test fun inlineCodeRendersWithoutChangingTheSubmittedText() {
        show(running = true)
        val title = "确认推送 `v1.0.7` 吗"
        item(jsonOf("id" to questionId, "type" to "agentMessage", "delivery" to "async",
            "phase" to "final_answer", "text" to title, "questions" to JSONArray().put(
                jsonOf("title" to title, "options" to JSONArray(listOf("先验证", "取消"))))))
        // Inline code has a non-breaking space on each side for the rounded background.
        val rendered = "确认推送 \u00a0v1.0.7\u00a0 吗"
        compose.onNodeWithText(rendered).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("先验证").performScrollTo().performClick()
        compose.onNodeWithText("提交").performScrollTo().performClick()
        val steer = awaitRequest("turn/steer")
        val reply = "$title\n回答：先验证"
        assertInput(steer, reply)
        fixture.complete(steer)
        compose.waitUntil(5_000) { currentQuestion().questionAnswers != null }
        item(jsonOf("id" to "answer-echo", "clientId" to steer.getJSONObject("params").getString("clientUserMessageId"), "type" to "userMessage",
            "content" to JSONArray().put(jsonOf("type" to "text", "text" to reply))))
        compose.onNodeWithText("已提交回答").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(rendered).assertIsDisplayed()
        compose.onAllNodesWithText("先验证", substring = true).assertCountEquals(1)
        compose.onAllNodesWithText("回答：", substring = true).assertCountEquals(0)
        screenshot("async-answer-inline")
    }

    private fun show(running: Boolean) {
        display = IsolatedTestDisplay()
        app = display.activity.application as GaliaisApplication
        key = ConversationKey(EngineKind.CODEX, "async-device-${System.nanoTime()}")
        compose.runOnUiThread {
            display.activity.window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            display.activity.getSystemService(AutofillManager::class.java)?.cancel()
            app.conversations.conversations.value.keys.toList().forEach(app.conversations::remove)
            fixture = ProtocolFixture(app, ready = true)
            app.settings.trust(app.filesDir.path)
            app.settings.setConversationDraft(key.route, "Draft retained")
            @Suppress("UNCHECKED_CAST")
            (getField(app.conversations.codex, "attached") as MutableSet<String>).add(key.id)
            app.conversations.update(key) { it.copy(
                summary = it.summary.copy(title = "Async question acceptance", cwd = app.filesDir.path),
                loaded = true, running = running, activeTurnId = if (running) "device-turn" else null,
                model = "test-model", approvalPolicy = "never", approvalsReviewer = "user",
                items = listOf(TimelineItem.UserMessage("user", "Continue device testing.")),
            ) }
            display.activity.setContent {
                GaliaisTheme(dark = false) { ChatScreen(app, key, SnackbarHostState(), onBack = {}, onOpenConversation = {}) }
            }
        }
        fixture.complete(awaitRequest("model/list"), modelList())
    }

    private fun modelList() = JSONObject().put("data", JSONArray().put(JSONObject()
        .put("id", "test-model").put("model", "test-model").put("displayName", "Test")
        .put("supportedReasoningEfforts", JSONArray()))).put("nextCursor", JSONObject.NULL)

    private fun question(multiple: Boolean = false) {
        val questions = JSONArray().put(JSONObject().put("title", "Continue testing?")
            .put("options", JSONArray(listOf("Continue now", "Later"))))
        if (multiple) questions.put(JSONObject().put("title", "When should testing continue?"))
        item(JSONObject().put("id", questionId).put("type", "agentMessage").put("delivery", "async")
            .put("phase", "final_answer").put("text", "Continue testing?\n- Continue now\n- Later").put("questions", questions))
    }

    private fun replayQuestion(multiple: Boolean = false) {
        // Remove the in-memory card before replaying history to exercise persisted answer restoration.
        compose.runOnUiThread { app.conversations.update(key) { it.copy(items = it.items.filterNot { item -> item.id == questionId }) } }
        question(multiple)
    }

    private fun item(item: JSONObject) {
        compose.runOnUiThread { fixture.emit(EngineKind.CODEX, JSONObject().put("method", "item/completed")
            .put("params", JSONObject().put("threadId", key.id).put("turnId", "device-turn").put("item", item))) }
        compose.waitForIdle()
    }

    private fun currentQuestion() = app.conversations.state(key)!!.items.filterIsInstance<TimelineItem.AgentMessage>().single { it.id == questionId }

    private fun awaitIsolatedImeHidden() {
        // The display policy must keep the IME hidden without sending a global hide request.
        var hiddenSince = 0L
        compose.waitUntil(5_000) {
            var visible = false
            compose.runOnUiThread {
                visible = ViewCompat.getRootWindowInsets(display.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            }
            val now = android.os.SystemClock.uptimeMillis()
            if (visible) hiddenSince = 0L else if (hiddenSince == 0L) hiddenSince = now
            hiddenSince != 0L && now - hiddenSince >= 350L
        }
    }

    private fun awaitRequest(method: String, count: Int = 1): JSONObject {
        compose.waitUntil(10_000) { fixture.sent(method).size >= count }
        return fixture.sent(method)[count - 1]
    }

    private fun assertInput(packet: JSONObject, expected: String) {
        val params = packet.getJSONObject("params")
        assertEquals(key.id, params.getString("threadId"))
        assertEquals(expected, params.getJSONArray("input").getJSONObject(0).getString("text"))
    }

    private fun screenshot(name: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        DeviceEvidence.write("$name.png", bytes, "image/png")
    }
}
