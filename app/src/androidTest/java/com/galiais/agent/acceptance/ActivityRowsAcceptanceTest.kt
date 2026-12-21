package com.galiais.agent.acceptance

import com.galiais.agent.ui.SnackbarHostState
import android.graphics.Bitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ChatScreen
import com.galiais.agent.ui.GaliaisTheme
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

/** Checks direct activity access, independent expansion and lazy scrolling through long traces. */
@RunWith(AndroidJUnit4::class)
class ActivityRowsAcceptanceTest {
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
    private val cwd = "/home/agent/workspace"

    @After fun close() { if (::fixture.isInitialized) fixture.close() }

    @Test fun codexActivities() = verify(EngineKind.CODEX)
    @Test fun claudeActivities() = verify(EngineKind.CLAUDE)
    @Test fun antigravityActivities() = verify(EngineKind.of("antigravity"))

    private fun start(kind: EngineKind, body: List<TimelineItem>) {
        app = compose.activity.application as GaliaisApplication
        key = ConversationKey(kind, "direct-activities-${kind.id}")
        compose.runOnUiThread {
            app.conversations.conversations.value.keys.toList().forEach(app.conversations::remove)
            fixture = ProtocolFixture(app)
            app.settings.trust(cwd)
            app.conversations.update(key) { it.copy(
                summary = it.summary.copy(title = "${kind.label} execution details", cwd = cwd), loaded = true,
                items = listOf(TimelineItem.UserMessage("activity-user", "查看本轮操作的执行结果。", durationMs = 101_000)) + body +
                    TimelineItem.AgentMessage("final", "操作记录已整理完成。", phase = "final_answer"),
            ) }
        }
        compose.setContent {
            GaliaisTheme(dark = false) { ChatScreen(app, key, SnackbarHostState(), onBack = {}, onOpenConversation = {}) }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("trace-toggle-activity-user").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag("trace-toggle-activity-user"))
        compose.onNodeWithTag("trace-toggle-activity-user").assert(state("已折叠")).performClick()
        compose.waitForIdle()
    }

    private fun verify(kind: EngineKind) {
        val ids = listOf("command", "read", "search", "edit", "image", "failure")
        start(kind, listOf(
            TimelineItem.AgentMessage("commentary", "依次检查目录、读取文件、搜索内容并查看修改结果。", phase = "commentary"),
            TimelineItem.CommandRun("command", "pwd", cwd, cwd, 0, ItemStatus.COMPLETED, durationMs = 266),
            TimelineItem.ToolCall("read", "read_file", "{\"path\":\"$cwd/README.md\"}", "Project documentation", ItemStatus.COMPLETED),
            TimelineItem.ToolCall("search", "search_code", "{\"query\":\"preview\"}", "src/Preview.kt:12", ItemStatus.COMPLETED, kind = "search"),
            TimelineItem.FileEdit("edit", listOf(FileDiff("$cwd/README.md", "update", "@@ -1 +1 @@\n-old\n+updated")), ItemStatus.COMPLETED),
            TimelineItem.ToolCall("image", "view_image", "{\"path\":\"$cwd/preview.jpg\"}", "Image inspected", ItemStatus.COMPLETED),
            TimelineItem.CommandRun("failure", "false", cwd, "Command exited with status 1", 1, ItemStatus.FAILED, durationMs = 446),
        ))
        val positions = ids.map { id ->
            compose.onNodeWithTag("activity-toggle-$id").assertIsDisplayed().assert(state("已折叠"))
                .fetchSemanticsNode().boundsInRoot.top
        }
        assertEquals("Activities must retain their original order", positions.sorted(), positions)
        compose.onNodeWithText("退出码 1", useUnmergedTree = true).assertIsDisplayed()
        screenshot("${kind.id}-direct-activities")
        // Each activity opens its own details with one tap, without opening a containing group.
        for (id in ids) {
            compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag("activity-toggle-$id"))
            compose.onNodeWithTag("activity-toggle-$id").performTouchInput { click(center) }
            compose.waitForIdle()
            compose.onNodeWithTag("activity-details-$id").assertExists()
            compose.onNodeWithTag("activity-toggle-$id").assert(state("已展开"))
            compose.onNodeWithTag("activity-toggle-$id").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("activity-details-$id").assertDoesNotExist()
        }
        compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag("activity-toggle-command"))
        compose.onNodeWithTag("activity-toggle-command").performClick()
        compose.waitForIdle()
        compose.runOnUiThread {
            app.conversations.mutateItem(key, "command", { null }) {
                (it as TimelineItem.CommandRun).copy(output = "Output updated without closing details")
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("activity-toggle-command").assert(state("已展开"))
        compose.onNodeWithTag("activity-toggle-read").assert(state("已折叠"))
        compose.onNodeWithText("Output updated without closing details").assertExists()
        compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag("trace-toggle-activity-user"))
        compose.onNodeWithTag("trace-toggle-activity-user").performClick()
        compose.waitForIdle()
        ids.forEach { compose.onNodeWithTag("activity-toggle-$it").assertDoesNotExist() }
        compose.onNodeWithTag("trace-toggle-activity-user").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("activity-toggle-command").assertIsDisplayed()
        DeviceEvidence.write("${kind.id}-activities-passed.json", JSONObject().put("engine", kind.id)
            .put("directAccess", true).put("originalOrder", true).put("independentExpansion", true)
            .put("outputUpdatePreservesExpansion", true).put("failureVisible", true).put("traceToggle", true)
            .toString(2).toByteArray(), "application/json")
    }

    @Test fun longExecutionTraceComposesOnlyVisibleRows() {
        start(EngineKind.CODEX, (0 until 250).map { index ->
            TimelineItem.CommandRun("bulk-$index", "printf '$index'", cwd, "Output $index", 0, ItemStatus.COMPLETED)
        })
        val traceRow = SemanticsMatcher("An activity row") {
            it.config.getOrElse(SemanticsProperties.TestTag) { "" }.startsWith("trace-item-")
        }
        assertTrue("The trace must not compose all 250 activities", compose.onAllNodes(traceRow).fetchSemanticsNodes().size < 40)
        compose.onNodeWithTag("chat-timeline").performScrollToNode(hasTestTag("activity-toggle-bulk-249"))
        compose.onNodeWithTag("activity-toggle-bulk-249").assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Output 249").assertExists()
        assertTrue("Offscreen activities must remain uncomposed", compose.onAllNodes(traceRow).fetchSemanticsNodes().size < 40)
        DeviceEvidence.write("long-activities-passed.json", JSONObject().put("activities", 250).put("lazyRendering", true)
            .put("lastActivityReachable", true).toString(2).toByteArray(), "application/json")
    }

    private fun state(label: String) = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label)
    private fun screenshot(name: String) {
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: error("Screenshot unavailable")
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        DeviceEvidence.write("$name.png", bytes, "image/png")
    }
}
