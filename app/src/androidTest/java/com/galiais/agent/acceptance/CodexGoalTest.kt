package com.galiais.agent.acceptance

import androidx.activity.compose.setContent
import androidx.compose.runtime.remember
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ChatScreen
import com.galiais.agent.ui.GaliaisTheme
import com.galiais.agent.ui.SnackbarHostState
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Rule
import org.junit.Test

class CodexGoalTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext.applicationContext as GaliaisApplication
    private val key = ConversationKey(EngineKind.CODEX, UUID.randomUUID().toString())
    private val target = "修复构建并运行回归"

    @Suppress("UNCHECKED_CAST")
    private fun chat(model: String = "gpt-5.4", provider: CustomProvider? = null, verify: ProtocolFixture.() -> Unit) {
        check(inst.targetContext.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        lateinit var rpc: ProtocolFixture
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                rpc = ProtocolFixture(app, ready = true)
                if (provider != null) {
                    app.settings.saveProvider(provider)
                    (getField(app.conversations.codex, "attached") as MutableSet<String>).add(key.id)
                }
                app.conversations.update(key) { it.copy(
                    summary = it.summary.copy(title = "持续模式验收", cwd = app.settings.state.value.defaultCwd),
                    loaded = true, model = model, providerId = provider?.id,
                ) }
                display.activity.setContent {
                    GaliaisTheme(dark = true) {
                        ChatScreen(app, key, remember { SnackbarHostState() }, onBack = {}, onOpenConversation = {})
                    }
                }
            }
            try {
                compose.waitUntil(8_000) {
                    compose.onAllNodesWithTag("chat-composer").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                rpc.verify()
            } finally {
                inst.runOnMainSync {
                    display.activity.setContent {}
                    app.conversations.remove(key)
                    app.settings.removeConversationOptions(key)
                    if (provider != null) app.settings.deleteProvider(provider.id)
                    rpc.close()
                    snapshot.value = previous
                }
            }
        }
    }

    private fun goal(status: String, used: Long = 43) = jsonOf(
        "threadId" to key.id, "objective" to target, "status" to status,
        "tokenBudget" to 1200, "tokensUsed" to used, "timeUsedSeconds" to 61,
        "createdAt" to 100, "updatedAt" to 101,
    )

    private fun ProtocolFixture.event(method: String, params: JSONObject) = inst.runOnMainSync {
        emit(key.engine, jsonOf("method" to method, "params" to params.put("threadId", key.id)))
    }

    @Test fun budgetLimitIsVisibleOnComposer() = chat {
        event("thread/goal/updated", jsonOf("goal" to goal("budgetLimited", 1234)))
        compose.waitForIdle()
        compose.onNodeWithText("预算已用尽", substring = true).assertIsDisplayed()
    }

    @Test fun slashDraftDoesNotSendChatMessage() = chat {
        val command = "/goal $target"
        compose.onNode(hasSetTextAction()).performTextReplacement(command)
        compose.onNodeWithContentDescription("发送").assertIsEnabled().performClick()
        compose.waitForIdle()
        check(app.conversations.state(key)?.items.orEmpty().none { it is TimelineItem.UserMessage && it.text == command })
        compose.onNodeWithText("持续模式").assertIsDisplayed()
        compose.onNodeWithText(target).assertIsDisplayed()
        check(sent("turn/start").isEmpty())
    }

    private fun ProtocolFixture.request(method: String, index: Int = 0): JSONObject {
        compose.waitUntil(5_000) { sent(method).size > index }
        return sent(method)[index].also { check(it.getJSONObject("params").getString("threadId") == key.id) }
    }

    private fun ProtocolFixture.attachThread() {
        val thread = jsonOf("id" to key.id, "modelProvider" to "openai",
            "cwd" to app.settings.state.value.defaultCwd, "status" to jsonOf("type" to "idle"))
        complete(request("thread/read"), jsonOf("thread" to thread))
        complete(request("thread/resume"), jsonOf("thread" to thread, "model" to app.conversations.state(key)?.model))
    }

    private fun waitForStatus(label: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("codex-goal-status") and hasText(label, substring = true))
                .fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun submitSlash(argument: String) {
        compose.onNode(hasSetTextAction()).performTextReplacement("/goal $argument")
        compose.onNodeWithContentDescription("发送").performClick()
    }

    @Test fun slashPauseResumeAndEditKeepTheExistingObjective() = chat {
        complete(request("thread/goal/get"), jsonOf("goal" to goal("active")))
        waitForStatus("持续推进中")
        submitSlash("PAUSE")
        val pause = request("thread/goal/set")
        check(pause.getJSONObject("params").getString("status") == "paused")
        check(!pause.getJSONObject("params").has("objective"))
        complete(pause, jsonOf("goal" to goal("paused")))
        waitForStatus("已暂停")
        submitSlash("resume")
        attachThread()
        complete(request("thread/settings/update"))
        val resume = request("thread/goal/set", 1)
        check(resume.getJSONObject("params").getString("status") == "active")
        check(!resume.getJSONObject("params").has("objective") && !resume.getJSONObject("params").has("tokenBudget"))
        complete(resume, jsonOf("goal" to goal("active")))
        waitForStatus("持续推进中")
        submitSlash("edit")
        compose.onNodeWithTag("codex-goal-objective").assertTextContains(target)
        check(sent("thread/goal/set").size == 2 && sent("turn/start").isEmpty())
    }

    @Test fun slashClearWaitsForConfirmationAndRejectsFalse() = chat {
        complete(request("thread/goal/get"), jsonOf("goal" to goal("paused")))
        waitForStatus("已暂停")
        submitSlash("clear")
        compose.onNodeWithText("清除目标？").assertIsDisplayed()
        check(sent("thread/goal/clear").isEmpty())
        compose.onAllNodesWithText("清除目标").onLast().performClick()
        complete(request("thread/goal/clear"), jsonOf("cleared" to false))
        compose.waitUntil(5_000) { compose.onAllNodesWithText("无法确认目标已清除", substring = true).fetchSemanticsNodes().isNotEmpty() }
        check(app.conversations.state(key)?.codexGoal?.goal?.objective == target)
        check(sent("turn/start").isEmpty() && sent("thread/goal/set").isEmpty())
    }

    @Test fun persistentSurvivesResumeAndAppliesToNativeGoalSettings() = chat("gpt-6.3-astra") {
        complete(request("thread/goal/get"), jsonOf("goal" to goal("paused")))
        compose.waitUntil(5_000) { sent("model/list").isNotEmpty() }
        complete(sent("model/list").first(), jsonOf("data" to JSONArray().put(jsonOf(
            "model" to "gpt-6.3-astra", "defaultReasoningEffort" to "high",
            "supportedReasoningEfforts" to JSONArray().put(jsonOf("reasoningEffort" to "high"))
                .put(jsonOf("reasoningEffort" to "persistent"))))))
        waitForStatus("已暂停")
        compose.onNodeWithTag("codex-goal-status").performClick()
        compose.onNodeWithText("持续推理").performScrollTo().performClick()
        compose.waitUntil(5_000) { app.settings.conversationOptions(key)?.effort == "persistent" }
        compose.onNodeWithText("继续").performScrollTo().performClick()
        attachThread()
        check(request("thread/resume").getJSONObject("params").getJSONObject("config").getString("model_reasoning_effort") == "persistent")
        val settings = request("thread/settings/update")
        settings.getJSONObject("params").let {
            check(it.getString("effort") == "persistent")
            check(it.getJSONObject("collaborationMode").getJSONObject("settings").getString("reasoning_effort") == "persistent")
        }
        complete(settings)
        val resume = request("thread/goal/set")
        check(!resume.getJSONObject("params").has("effort"))
        complete(resume, jsonOf("goal" to goal("active")))
        waitForStatus("持续推进中")
        check(sent("turn/start").isEmpty())
        event("turn/started", jsonOf("turn" to jsonOf("id" to "native-goal-turn", "status" to "inProgress")))
        compose.waitUntil(5_000) { app.conversations.state(key)?.activeTurnId == "native-goal-turn" }
        inst.runOnMainSync { app.conversations.setEffort(key, null) }
        val next = request("thread/settings/update", 1)
        check(next.getJSONObject("params").getString("effort") == "high")
        complete(next)
        val live = request("turn/settings/update")
        check(live.getJSONObject("params").getString("effort") == "high")
        complete(live)
        compose.waitUntil(5_000) { app.settings.conversationOptions(key)?.effort == null }
        inst.runOnMainSync { app.conversations.setEffort(key, "persistent") }
        complete(request("thread/settings/update", 2), error = "unsupported")
        compose.waitForIdle()
        check(app.conversations.state(key)?.effort == null)
        check(sent("turn/settings/update").size == 1 && sent("turn/start").isEmpty())
    }

    @Test fun unsupportedModelDoesNotOfferPersistentOrResumeExhaustedGoal() = chat {
        complete(request("thread/goal/get"), jsonOf("goal" to goal("budgetLimited", 1201)))
        waitForStatus("预算已用尽")
        submitSlash("resume")
        compose.onNodeWithText("请提高预算或移除上限后继续").assertExists()
        compose.onNodeWithText("持续推理").assertDoesNotExist()
        compose.onNodeWithTag("codex-goal-objective").assertTextContains(target)
        check(sent("thread/goal/set").isEmpty() && sent("thread/resume").isEmpty() && sent("turn/start").isEmpty())
    }

    @Test fun customRouteAndOrdinaryChatUsePersistentWithoutAGoal() {
        val model = "gpt-6.3-astra"
        val provider = CustomProvider("persistent-fixture", "Test", ProviderProtocol.OPENAI_RESPONSES,
            "https://example.invalid/v1", ProviderAuthMode.NONE, listOf(model, "other"))
        chat(model, provider) {
            complete(request("thread/goal/get"), jsonOf("goal" to JSONObject.NULL))
            compose.waitUntil(5_000) { sent("model/list").isNotEmpty() }
            complete(sent("model/list").first(), jsonOf("data" to JSONArray()
                .put(jsonOf("model" to model, "supportedReasoningEfforts" to JSONArray()
                    .put(jsonOf("reasoningEffort" to "persistent"))))
                .put(jsonOf("model" to "other", "defaultReasoningEffort" to "medium",
                    "supportedReasoningEfforts" to JSONArray().put(jsonOf("reasoningEffort" to "medium"))))))
            compose.waitForIdle()
            inst.runOnMainSync { app.conversations.setEffort(key, "persistent") }
            val route = request("providers/setCodexRoute")
            check(route.getJSONObject("params").getString("effort") == "persistent")
            complete(route)
            compose.waitUntil(5_000) { app.settings.conversationOptions(key)?.effort == "persistent" }
            compose.onNode(hasSetTextAction()).performTextReplacement("Verify settings")
            compose.onNodeWithContentDescription("发送").performClick()
            val turn = request("turn/start")
            val params = turn.getJSONObject("params")
            check(params.getString("effort") == "persistent")
            check(params.getJSONObject("collaborationMode").getJSONObject("settings").getString("reasoning_effort") == "persistent")
            complete(turn, jsonOf("turn" to jsonOf("id" to "ordinary")))
            event("turn/started", jsonOf("turn" to jsonOf("id" to "ordinary", "status" to "inProgress")))
            compose.waitUntil(5_000) { app.conversations.state(key)?.activeTurnId == "ordinary" }
            inst.runOnMainSync { app.conversations.setModel(key, "other") }
            val changed = request("providers/setCodexRoute", 1)
            check(changed.getJSONObject("params").isNull("effort"))
            complete(changed)
            val update = request("turn/settings/update")
            check(update.getJSONObject("params").getString("effort") == "medium")
            complete(update)
            compose.waitUntil(5_000) { app.settings.conversationOptions(key)?.model == "other" }
            check(app.conversations.state(key)?.effort == null && sent("thread/goal/set").isEmpty())
        }
    }

    @Test fun nativeStartPauseAndResumeNeverSendSyntheticTurns() = chat {
        complete(request("thread/goal/get"), jsonOf("goal" to JSONObject.NULL))
        compose.onNode(hasSetTextAction()).performTextReplacement("/goal $target")
        compose.onNodeWithContentDescription("发送").performClick()
        val budget = compose.onNodeWithTag("codex-goal-budget")
        budget.performTextReplacement("0")
        compose.onNodeWithText("开始").assertIsNotEnabled()
        budget.performTextReplacement("1200")
        compose.onNodeWithText("开始").assertIsEnabled().performClick()
        attachThread()
        val settings = request("thread/settings/update")
        settings.getJSONObject("params").let {
            check(it.getString("model") == "gpt-5.4")
            check(it.getJSONObject("collaborationMode").getJSONObject("settings").getString("model") == "gpt-5.4")
            check(!it.has("sandboxPolicy"))
        }
        check(sent("thread/goal/set").isEmpty())
        complete(settings)
        val start = request("thread/goal/set")
        start.getJSONObject("params").let {
            check(it.getString("objective") == target && it.getString("origin") == "user")
            check(it.getLong("tokenBudget") == 1200L && it.getString("status") == "active")
        }
        complete(start, jsonOf("goal" to goal("active")))
        waitForStatus("持续推进中")
        compose.onNodeWithTag("codex-goal-status").performClick()
        compose.onNodeWithText("43 / 1200 Token · 1 分 1 秒").assertIsDisplayed()
        compose.onNodeWithText("暂停续跑").performClick()
        val pause = request("thread/goal/set", 1)
        check(pause.getJSONObject("params").getString("status") == "paused")
        check(!pause.getJSONObject("params").has("tokenBudget"))
        complete(pause, jsonOf("goal" to goal("paused")))
        compose.waitUntil(5_000) { compose.onAllNodesWithText("继续").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("继续").performClick()
        complete(request("thread/settings/update", 1))
        val resume = request("thread/goal/set", 2)
        check(resume.getJSONObject("params").getString("status") == "active")
        check(!resume.getJSONObject("params").has("objective") && !resume.getJSONObject("params").has("tokenBudget"))
        complete(resume, jsonOf("goal" to goal("active")))
        waitForStatus("持续推进中")
        event("thread/goal/updated", jsonOf("goal" to goal("complete", 105)))
        waitForStatus("已完成")
        check(sent("turn/start").isEmpty() && sent("thread/goal/set").size == 3)
    }

    @Test fun reloadFailureAndLateReadPreserveNewerGoal() = chat {
        val read = request("thread/goal/get")
        event("thread/goal/updated", jsonOf("goal" to goal("paused")))
        complete(read, jsonOf("goal" to goal("active")))
        waitForStatus("已暂停")
        compose.onNodeWithTag("codex-goal-status").performClick()
        compose.onNodeWithTag("codex-goal-objective").performTextReplacement("保留未提交的编辑")
        event("thread/goal/updated", jsonOf("goal" to goal("blocked", 84)))
        compose.onNodeWithText("保留未提交的编辑").assertIsDisplayed()
        compose.onNodeWithText("刷新").performClick()
        complete(request("thread/goal/get", 1), error = "offline")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("offline", substring = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("保留未提交的编辑").assertIsDisplayed()
        check(app.conversations.state(key)?.codexGoal?.goal?.status == CodexGoalStatus.BLOCKED)
        check(sent("thread/goal/set").isEmpty() && sent("turn/start").isEmpty())
    }

    @Test fun interruptPausesSchedulingBeforeStoppingCurrentTurn() = chat {
        complete(request("thread/goal/get"), jsonOf("goal" to goal("active")))
        waitForStatus("持续推进中")
        event("turn/started", jsonOf("turn" to jsonOf("id" to "turn-1", "status" to "inProgress")))
        compose.waitUntil(5_000) { app.conversations.state(key)?.activeTurnId == "turn-1" }
        inst.runOnMainSync { app.conversations.pause(key) }
        val pause = request("thread/goal/set")
        check(sent("turn/interrupt").isEmpty())
        check(pause.getJSONObject("params").getString("status") == "paused")
        complete(pause, jsonOf("goal" to goal("paused")))
        val stop = request("turn/interrupt")
        check(stop.getJSONObject("params").getString("turnId") == "turn-1")
        complete(stop)
        event("turn/completed", jsonOf("turn" to jsonOf("id" to "turn-1", "status" to "interrupted")))
        compose.waitUntil(5_000) { app.conversations.state(key)?.let { !it.running && !it.paused } == true }
        waitForStatus("已暂停")
        check(sent("turn/start").isEmpty() && sent("thread/goal/set").size == 1)
    }

    @Test fun clearRequiresConfirmationAndKeepsStateOnFailure() = chat {
        complete(request("thread/goal/get"), jsonOf("goal" to goal("usageLimited")))
        waitForStatus("额度受限")
        check(sent("thread/resume").isEmpty())
        compose.onNodeWithTag("codex-goal-status").performClick()
        fun confirmClear(i: Int): JSONObject {
            compose.onNodeWithText("清除目标").performClick()
            compose.onNodeWithText("清除目标？").assertIsDisplayed()
            check(sent("thread/goal/clear").size == i)
            compose.onAllNodesWithText("清除目标").onLast().performClick()
            return request("thread/goal/clear", i)
        }
        complete(confirmClear(0), error = "clear failed")
        compose.waitUntil(5_000) { compose.onAllNodesWithText("clear failed").fetchSemanticsNodes().isNotEmpty() }
        check(app.conversations.state(key)?.codexGoal?.goal?.objective == target)
        val clear = confirmClear(1)
        check(clear.getJSONObject("params").getString("origin") == "user")
        event("thread/goal/cleared", JSONObject())
        complete(clear, jsonOf("cleared" to true))
        compose.waitUntil(5_000) { app.conversations.state(key)?.codexGoal?.let { !it.saving && it.goal == null } == true }
        compose.onNodeWithTag("codex-goal-status").assertDoesNotExist()
        check(sent("thread/goal/clear").size == 2 && sent("turn/start").isEmpty())
    }

    @Test fun rejectedSettingsKeepDraftAndDoNotStart() = chat {
        complete(request("thread/goal/get"), jsonOf("goal" to JSONObject.NULL))
        val command = "/goal $target"
        compose.onNode(hasSetTextAction()).performTextReplacement(command)
        compose.onNodeWithContentDescription("发送").performClick()
        compose.onNodeWithText("开始").assertIsEnabled().performClick()
        attachThread()
        complete(request("thread/settings/update"), error = "model unavailable")
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("model unavailable", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("codex-goal-objective").assertTextContains(target)
        compose.onNodeWithText("开始").assertIsEnabled()
        check(sent("thread/goal/set").isEmpty() && sent("turn/start").isEmpty())
        check(app.conversations.state(key)?.codexGoal?.goal == null)
    }

    @Test fun coldGoalWaitsForSettingsBeforeResuming() = chat {
        val read = request("thread/goal/get")
        event("thread/status/changed", jsonOf("status" to jsonOf("type" to "notLoaded")))
        complete(read, jsonOf("goal" to goal("active")))
        waitForStatus("待恢复")
        check(sent("thread/resume").isEmpty() && sent("thread/goal/set").isEmpty())
        compose.onNodeWithTag("codex-goal-status").performClick()
        compose.onNodeWithText("继续").performClick()
        val pause = request("thread/goal/set")
        check(pause.getJSONObject("params").getString("status") == "paused")
        check(sent("thread/resume").isEmpty())
        complete(pause, jsonOf("goal" to goal("paused")))
        attachThread()
        val settings = request("thread/settings/update")
        check(sent("thread/goal/set").size == 1)
        complete(settings)
        val resume = request("thread/goal/set", 1)
        check(resume.getJSONObject("params").getString("status") == "active")
        complete(resume, jsonOf("goal" to goal("active")))
        waitForStatus("持续推进中")
        check(sent("turn/start").isEmpty())
    }

    @Test fun plusMenuOpensGoalWithoutConsumingUnrelatedDraft() = chat {
        complete(request("thread/goal/get"), jsonOf("goal" to JSONObject.NULL))
        val draft = "稍后发送的消息"
        compose.onNode(hasSetTextAction()).performTextReplacement(draft)
        compose.onNodeWithContentDescription("添加附件或快捷指令").performClick()
        compose.onNodeWithText("持续模式").assertIsDisplayed().performClick()
        compose.onNodeWithTag("codex-goal-objective").assertIsDisplayed()
        compose.onNodeWithText("开始").assertIsNotEnabled()
        compose.onNodeWithText(draft).assertExists()
        check(sent("thread/goal/set").isEmpty() && sent("turn/start").isEmpty())
    }
}
