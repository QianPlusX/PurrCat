package com.galiais.agent.acceptance

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test

class ProviderSwitchTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext.applicationContext as GaliaisApplication
    private val key = ConversationKey(EngineKind.CODEX, UUID.randomUUID().toString())
    private val official = ConversationKey(EngineKind.CODEX, UUID.randomUUID().toString())
    @Volatile private var migrated: ConversationKey? = null
    private val source = CustomProvider("switch-source", "原服务商", ProviderProtocol.OPENAI_RESPONSES,
        "https://example.invalid/v1", ProviderAuthMode.NONE, listOf("old-model"))
    private val multi = source.copy(id = "switch-multi", name = "多模型", models = listOf("model-a", "model-b"))
    private val manual = source.copy(id = "switch-manual", name = "手动配置", models = emptyList())
    private val single = source.copy(id = "switch-one", name = "单模型", models = listOf("new-model"))
    private val draft = "保留这条草稿"

    private fun choice(provider: CustomProvider) =
        compose.onNodeWithText(provider.name + " · " + provider.displayTypeBadge())

    private fun ProtocolFixture.request(method: String, index: Int = 0): JSONObject {
        compose.waitUntil(5_000) { sent(method).size > index }
        return sent(method)[index]
    }

    @Suppress("UNCHECKED_CAST")
    private fun chat(verify: ProtocolFixture.() -> Unit) {
        check(app.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        val attached = getField(app.conversations.codex, "attached") as MutableSet<String>
        val providers = listOf(source, multi, manual, single)
        lateinit var rpc: ProtocolFixture
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                rpc = ProtocolFixture(app, ready = true)
                snapshot.value = snapshot.value.copy(engineInfo = jsonOf("gateway" to jsonOf("port" to 1234, "token" to key.id)))
                providers.forEach { app.settings.saveProvider(it) }
                attached.add(key.id)
                app.settings.setConversationDraft(key.route, draft)
                app.conversations.update(key) { it.copy(
                    summary = it.summary.copy(title = "测试会话", cwd = app.settings.state.value.defaultCwd),
                    loaded = true, model = source.models.single(), providerId = source.id, effort = "xhigh", serviceTier = "fast",
                    items = listOf(TimelineItem.UserMessage("earlier", "已有消息", turnId = "old-turn")),
                ) }
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        InWindowPopoverHost(Modifier.fillMaxSize()) {
                            ChatScreen(app, key, remember { SnackbarHostState() }, onBack = {}, onOpenConversation = { migrated = it })
                        }
                    }
                }
            }
            try {
                rpc.complete(rpc.request("thread/goal/get"), jsonOf("goal" to JSONObject.NULL))
                rpc.complete(rpc.request("model/list"), jsonOf("data" to JSONArray().put(jsonOf("model" to "old-model"))))
                openSheet()
                rpc.verify()
            } finally {
                inst.runOnMainSync {
                    display.activity.setContent {}
                    for (session in listOf(key, official)) {
                        attached.remove(session.id)
                        app.conversations.remove(session)
                        app.settings.removeConversationOptions(session)
                        app.settings.setConversationDraft(session.route, "")
                    }
                    providers.forEach { app.settings.deleteProvider(it.id) }
                    rpc.close()
                    snapshot.value = previous
                }
            }
        }
    }

    private fun openSheet() {
        compose.onNodeWithTag("composer-model").performClick()
        compose.onNodeWithContentDescription("更多模型与服务商").performClick()
        compose.onNodeWithText("模型与权限").assertIsDisplayed().assert(hasAnyAncestor(isDialog()))
    }

    private fun ProtocolFixture.readSource(index: Int) {
        val read = request("thread/read", index)
        check(read.getJSONObject("params").getString("threadId") == key.id)
        complete(read, jsonOf("thread" to jsonOf("id" to key.id, "modelProvider" to "galiais",
            "status" to jsonOf("type" to "idle"))))
        complete(request("providers/sync"))
        complete(request("config/batchWrite"))
    }

    private fun ProtocolFixture.finishSwitch(provider: CustomProvider, model: String, readIndex: Int = 0) {
        readSource(readIndex)
        val route = request("providers/setCodexRoute")
        val params = route.getJSONObject("params")
        check(params.getString("threadId") == key.id && params.getString("providerId") == provider.id)
        check(params.getString("model") == model && params.isNull("serviceTier") && params.isNull("effort"))
        complete(route, params)
        compose.waitUntil(5_000) { app.settings.conversationOptions(key)?.model == model }
        choice(provider).assertIsSelected()
        check(app.conversations.state(key)?.providerId == provider.id)
    }

    @Test fun activeTurnBlocksSwitchUntilIdleThenManualModelIsApplied() = chat {
        compose.runOnIdle { app.conversations.update(key) { it.copy(running = true, activeTurnId = "busy") } }
        choice(manual).assertIsNotEnabled()
        compose.onNodeWithText("本轮结束后可切换服务商").assertIsDisplayed()
        check(sent("thread/read").isEmpty())
        compose.runOnIdle { app.conversations.update(key) { it.copy(running = false, activeTurnId = null) } }
        choice(manual).assertIsEnabled().performClick()
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("  custom-id  ")
        compose.onNodeWithText("切换").performClick()
        finishSwitch(manual, "custom-id")
    }

    @Test fun switchingBackToOfficialMigratesOnlyAfterConfirmation() = chat {
        compose.onNodeWithText("OpenAI 官方").performClick()
        readSource(0)
        val fork = request("thread/fork")
        val params = fork.getJSONObject("params")
        check(params.getString("threadId") == key.id && params.getString("modelProvider") == "openai")
        check(sent("thread/archive").isEmpty() && migrated == null)
        complete(fork, jsonOf("thread" to jsonOf("id" to official.id, "modelProvider" to "openai",
            "forkedFromId" to key.id), "model" to "official-model"))
        val archive = request("thread/archive")
        check(archive.getJSONObject("params").getString("threadId") == key.id)
        complete(archive)
        compose.waitUntil(5_000) { migrated == official }
        val state = checkNotNull(app.conversations.state(official))
        check(state.providerId == null && state.model == "official-model")
        check(state.unsentMessage?.text == draft && state.items.any { it.id == "earlier" })
        check(sent("providers/setCodexRoute").isEmpty())
    }

    @Test fun modelPromptIsInsideTheSheetAndCancellationDoesNotSwitch() = chat {
        choice(manual).assertIsDisplayed().performClick()
        // A hidden Activity overlay can still pass assertIsDisplayed. Require the sheet window.
        compose.onNodeWithText("切换到手动配置").assertIsDisplayed().assert(hasAnyAncestor(isDialog()))
        compose.onNodeWithText("切换").assertIsNotEnabled()
        compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog())).performTextReplacement("manual-model")
        compose.onNodeWithText("切换").assertIsEnabled()
        compose.onNodeWithText("取消").performClick()
        choice(source).assertIsSelected()
        choice(manual).performClick()
        compose.onNodeWithText("切换").assertIsNotEnabled()
        compose.onNodeWithText("取消").performClick()
        check(sent("thread/read").isEmpty() && sent("providers/setCodexRoute").isEmpty())
    }

    @Test fun singleModelFailureIsVisibleAndCanBeRetried() = chat {
        choice(single).performClick()
        val first = request("thread/read")
        choice(single).assertIsNotEnabled()
        complete(first, error = "读取会话失败")
        compose.waitUntil(5_000) { !app.conversations.isConversationBusy(key) }
        choice(source).assertIsSelected()
        compose.onNode(hasText("读取会话失败", substring = true) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        choice(single).assertIsEnabled().performClick()
        finishSwitch(single, single.models.single(), readIndex = 1)
        compose.onNodeWithText("读取会话失败", substring = true).assertDoesNotExist()
    }

    @Test fun codexSwitchUsesChosenModelInTheSameConversation() = chat {
        choice(multi).performClick()
        compose.onNodeWithText("model-b").assertIsDisplayed().assert(hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("切换").assertIsEnabled().performClick()
        finishSwitch(multi, "model-b")
        compose.onNodeWithText("完成").performClick()
        compose.onNode(hasSetTextAction()).assertTextContains(draft)
        openSheet()
        choice(multi).assertIsSelected()
        compose.onNodeWithText("完成").performClick()
        compose.onNodeWithContentDescription("发送").performClick()
        val turn = request("turn/start")
        check(turn.getJSONObject("params").getString("threadId") == key.id)
        check(turn.getJSONObject("params").getString("model") == "model-b")
        check(sent("thread/fork").isEmpty() && sent("providers/setCodexRoute").size == 1)
        check(app.conversations.state(key)?.items?.any { it.id == "earlier" } == true)
        complete(turn, jsonOf("turn" to jsonOf("id" to "next")))
    }
}
