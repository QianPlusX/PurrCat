package com.galiais.agent.acceptance

import com.galiais.agent.ui.SnackbarHostState
import android.graphics.Bitmap
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ChatScreen
import com.galiais.agent.ui.GaliaisTheme
import com.galiais.agent.ui.WorkspaceSettingsScreen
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

/** Uses the production Codex adapter and records outbound requests without calling a model provider. */
@RunWith(AndroidJUnit4::class)
class ReasoningEffortAcceptanceTest {
    @get:Rule(order = 0) val compose = mainScreenComposeRule()
    @get:Rule(order = 1) val evidence = object : TestWatcher() {
        override fun failed(error: Throwable, description: Description) {
            runCatching { screenshot("${description.methodName}-failure") }
            DeviceEvidence.write("${description.methodName}-failure.txt", error.stackTraceToString().toByteArray(), "text/plain")
        }
    }
    private lateinit var app: GaliaisApplication
    private lateinit var fixture: ProtocolFixture
    private lateinit var key: ConversationKey
    private val providerId = "acceptance-s2a-openai"
    private val model = "gpt-6.1-sol"

    @After fun close() {
        if (::fixture.isInitialized) fixture.close()
        if (::app.isInitialized) app.settings.deleteProvider(providerId)
    }

    private fun show(manyModels: Boolean = false) {
        app = compose.activity.application as GaliaisApplication
        key = ConversationKey(EngineKind.CODEX, "reasoning-${System.nanoTime()}")
        compose.runOnUiThread {
            app.conversations.conversations.value.keys.toList().forEach(app.conversations::remove)
            fixture = ProtocolFixture(app, ready = true)
            app.settings.trust(app.filesDir.path)
            app.settings.saveProvider(CustomProvider(providerId, "s2a-openai", ProviderProtocol.OPENAI_RESPONSES,
                "https://example.invalid/v1", ProviderAuthMode.NONE,
                (if (manyModels) (0 until 80).map { "custom-model-$it" } else emptyList()) + model))
            app.settings.setConversationDraft(key.route, "保留的草稿")
            @Suppress("UNCHECKED_CAST")
            (getField(app.conversations.codex, "attached") as MutableSet<String>).add(key.id)
            app.conversations.update(key) { it.copy(
                summary = it.summary.copy(title = "模型与推理设置", cwd = app.filesDir.path),
                loaded = true, model = model, providerId = providerId, effort = "xhigh",
                approvalPolicy = "never", approvalsReviewer = "user",
            ) }
        }
        compose.setContent {
            GaliaisTheme(dark = false) { ChatScreen(app, key, SnackbarHostState(), onBack = {}, onOpenConversation = {}) }
        }
        fixture.complete(awaitRequest("model/list", 1), catalog())
        compose.waitForIdle()
    }

    @Test fun claudeHighlightsPersistForWorkspaceAndConversation() {
        val application = compose.activity.application as GaliaisApplication
        val previous = application.settings.state.value.claudeThinkingDisplay
        val session = ConversationKey(EngineKind.CLAUDE, "highlights-${System.nanoTime()}")
        try {
            compose.setContent {
                GaliaisTheme(dark = false) { WorkspaceSettingsScreen(application, SnackbarHostState(), onBack = {}) }
            }
            compose.onNodeWithText("要点").performScrollTo().performClick()
            compose.waitUntil(5_000) { application.settings.state.value.claudeThinkingDisplay == "highlights" }
            compose.waitForIdle()
            choice("要点").assertIsSelected()
            val settings = AppSettings(application)
            assertEquals("highlights", settings.state.value.defaultReasoningSummaryFor(EngineKind.CLAUDE))
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            screenshot("claude-summary-highlights")
            compose.runOnUiThread {
                application.conversations.update(session) { it.copy(loaded = true, reasoningSummary = "none") }
                application.conversations.setReasoningSummary(session, "highlights")
            }
            compose.waitUntil(5_000) { settings.conversationOptions(session)?.reasoningSummary == "highlights" }
        } finally {
            compose.runOnUiThread {
                application.settings.setClaudeThinkingDisplay(previous)
                application.conversations.remove(session)
                application.settings.removeConversationOptions(session)
            }
        }
    }

    @Test fun highestEffortsAreSelectablePersistedAndSent() {
        show()
        openPicker()
        for ((value, label) in listOf("max" to "Max", "ultra" to "Ultra")) {
            val previous = fixture.sent("model/list").size
            val routes = fixture.sent("providers/setCodexRoute").size
            choice(label).assertIsDisplayed().performClick()
            val route = awaitRequest("providers/setCodexRoute", routes + 1)
            assertEquals(value, route.getJSONObject("params").getString("effort"))
            fixture.complete(route)
            compose.waitUntil(5_000) { app.conversations.state(key)?.effort == value }
            assertEquals(previous, fixture.sent("model/list").size)
            choice(label).assertIsSelected().assertIsEnabled()
            assertEquals(value, app.settings.conversationOptions(key)?.effort)
            screenshot("reasoning-$value-selected")
            closePicker()
            compose.onNode(hasSetTextAction()).assertTextEquals("保留的草稿")
            openPicker()
            choice(label).assertIsSelected()
        }
        closePicker()
        compose.onNode(hasSetTextAction()).performTextReplacement("Verify the selected reasoning effort.")
        val previous = fixture.sent("model/list").size
        compose.onNodeWithContentDescription("发送").performClick()
        val start = awaitRequest("turn/start", 1)
        assertEquals(previous, fixture.sent("model/list").size)
        assertEquals("ultra", start.getJSONObject("params").getString("effort"))
        assertEquals("detailed", start.getJSONObject("params").getString("summary"))
        assertEquals("ultra", start.getJSONObject("params").getJSONObject("collaborationMode")
            .getJSONObject("settings").getString("reasoning_effort"))
        fixture.complete(start, JSONObject().put("turn", JSONObject().put("id", "effort-turn")))
        DeviceEvidence.write("reasoning-selection-passed.json", JSONObject().put("highestSelectable", true)
            .put("ultraSelectable", true).put("persisted", true).put("draftPreserved", true)
            .put("turnRequestVerified", true).toString(2).toByteArray(), "application/json")
    }

    @Test fun longModelListKeepsReasoningVisibleAndRetainsCapabilitiesOnRefreshFailure() {
        show(manyModels = true)
        setField(app.conversations.codex, "cachedOpenAiCatalog", null)
        val previous = fixture.sent("model/list").size
        compose.onNodeWithTag("composer-model").performClick()
        fixture.complete(awaitRequest("model/list", previous + 1), error = "Model catalog temporarily unavailable")
        compose.waitForIdle()
        choice("Max").assertIsDisplayed()
        choice("Ultra").assertIsDisplayed()
        compose.onNodeWithTag("model-switcher-list").assertIsDisplayed()
            .assert(hasAnyDescendant(hasText("GPT 6.1 Sol")))
        assertTrue("Only visible models should be composed", compose.onAllNodes(hasText("custom-model-", substring = true))
            .fetchSemanticsNodes().size < 20)
        compose.onNodeWithText("推理摘要").assertDoesNotExist()
        screenshot("compact-model-picker")
        compose.onNodeWithText("更多参数").performClick()
        compose.onNodeWithText("推理摘要").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("更多参数").performScrollTo().performClick()
        compose.onNodeWithText("推理摘要").assertDoesNotExist()
        closePicker()
        compose.onNode(hasSetTextAction()).assertTextEquals("保留的草稿")
        DeviceEvidence.write("model-picker-passed.json", JSONObject().put("reasoningVisible", true)
            .put("currentModelVisible", true).put("lazyModelList", true).put("advancedOptionsToggle", true)
            .put("failedRefreshKeepsCapabilities", true).toString(2).toByteArray(), "application/json")
    }

    private fun openPicker() {
        val previous = fixture.sent("model/list").size
        compose.onNodeWithTag("composer-model").performClick()
        compose.waitForIdle()
        assertEquals(previous, fixture.sent("model/list").size)
    }
    private fun closePicker() {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
        compose.waitForIdle()
    }
    private fun choice(label: String) = compose.onNode(hasText(label) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Selected))
    private fun awaitRequest(method: String, count: Int): JSONObject {
        compose.waitUntil(10_000) { fixture.sent(method).size >= count }
        return fixture.sent(method)[count - 1]
    }
    private fun catalog() = JSONObject().put("data", JSONArray().put(JSONObject()
        .put("id", model).put("model", model).put("displayName", "GPT 6.1 Sol").put("defaultReasoningEffort", "low")
        .put("supportedReasoningEfforts", JSONArray(listOf("low", "medium", "high", "xhigh", "max", "ultra")
            .map { JSONObject().put("reasoningEffort", it) })))).put("nextCursor", JSONObject.NULL)
    private fun screenshot(name: String) {
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: error("Screenshot unavailable")
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        DeviceEvidence.write("$name.png", bytes, "image/png")
    }
}
