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
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test

class AgentReloadAcceptanceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext.applicationContext as GaliaisApplication
    private lateinit var key: ConversationKey

    private fun ProtocolFixture.request(method: String, index: Int = 0): JSONObject {
        compose.waitUntil(8_000) { sent(method).size > index }
        return sent(method)[index]
    }

    @Suppress("UNCHECKED_CAST")
    private fun chat(engine: EngineKind = EngineKind.CODEX, openActions: Boolean = true, verify: ProtocolFixture.() -> Unit) {
        key = ConversationKey(engine, UUID.randomUUID().toString())
        check(app.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        lateinit var rpc: ProtocolFixture
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                rpc = ProtocolFixture(app, ready = true)
                if (!openActions) snapshot.value = snapshot.value.copy(engineInfo = jsonOf("agentHub" to JSONObject()))
                app.conversations.update(key) { it.copy(
                    summary = it.summary.copy(title = "重载验收", cwd = DEFAULT_WORKSPACE), loaded = true,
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
                if (openActions) {
                    compose.onNodeWithContentDescription("更多操作").performClick()
                    compose.onNodeWithText("重启当前 Agent").assertIsDisplayed()
                }
                rpc.verify()
            } finally {
                inst.runOnMainSync {
                    display.activity.setContent {}
                    app.conversations.cliUpdates.disconnected()
                    if (engine == EngineKind.CLAUDE) {
                        (getField(app.conversations.claude, "connected") as MutableSet<String>).remove(key.id)
                    }
                    app.conversations.remove(key)
                    app.settings.removeConversationOptions(key)
                    rpc.close()
                    snapshot.value = previous
                }
            }
        }
    }

    @Test fun ignoredGlobalChangeStaysDismissedUntilTheNextEdit() = chat(openActions = false) {
        val updater = app.conversations.cliUpdates
        val generation = UUID.randomUUID().toString()
        fun reply(index: Int, cwd: String, startup: String) {
            val packet = request("agentConfig/revision", index)
            check(packet.getJSONObject("params").getString("cwd") == cwd)
            complete(packet, jsonOf(
                "generation" to generation, "startup" to startup, "mcp" to "none", "skills" to "none",
                "global" to jsonOf("startup" to startup, "tools" to "none", "newerConfig" to true),
                "newerConfig" to true,
            ))
            compose.waitUntil(5_000) { updater.changes.value["codex" to cwd]?.revision?.configuration == startup }
            compose.waitForIdle()
        }
        fun switchWorkspace(cwd: String) = inst.runOnMainSync {
            updater.disconnected()
            app.conversations.update(key) { it.copy(summary = it.summary.copy(cwd = cwd)) }
        }
        reply(0, DEFAULT_WORKSPACE, "first")
        compose.onNodeWithText("Agent 配置已更新").assertIsDisplayed()
        compose.onNodeWithText("忽略").performClick()
        compose.onNodeWithText("Agent 配置已更新").assertDoesNotExist()
        val other = "$DEFAULT_WORKSPACE/second"
        switchWorkspace(other)
        reply(1, other, "first")
        compose.onNodeWithText("Agent 配置已更新").assertDoesNotExist()
        switchWorkspace(DEFAULT_WORKSPACE)
        reply(2, DEFAULT_WORKSPACE, "edited")
        compose.onNodeWithText("Agent 配置已更新").assertIsDisplayed()
        check(sent("turn/start").isEmpty() && sent("config/mcpServer/reload").isEmpty())
    }

    @Test fun restartCanBeDismissedOrCancelledWhileBusy() = chat {
        inst.runOnMainSync { app.conversations.update(key) { it.copy(running = true, activeTurnId = "busy") } }
        compose.onNodeWithText("重启当前 Agent").performClick()
        compose.onNodeWithText("确认重启").assertIsDisplayed()
        compose.onNodeWithText("取消").performClick()
        check(app.conversations.cliUpdates.reloads.value.isEmpty())
        compose.onNodeWithText("重启当前 Agent").performClick()
        compose.onNodeWithText("确认重启").performClick()
        compose.onNode(hasText("取消排队") and hasAnyAncestor(isDialog())).performClick()
        compose.onNodeWithText("重启当前 Agent").assertIsDisplayed()
        check(app.conversations.cliUpdates.reloads.value.isEmpty())
        // The service also publishes screen and foreground changes as one-way notifications.
        val (restartProbes, notifications) = sent("galiais/powerState").partition { it.has("id") }
        check(restartProbes.isEmpty() && sent("turn/interrupt").isEmpty())
        notifications.forEach { packet ->
            val params = packet.getJSONObject("params")
            check(params.get("activeTurn") is Boolean && params.get("screenOff") is Boolean &&
                params.get("appForeground") is Boolean)
        }
        check(app.conversations.state(key)?.let { it.running && it.activeTurnId == "busy" } == true)
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun claudeReloadChecksTheSelectedSessionAndRejectsFailedServers() = chat(EngineKind.CLAUDE) {
        inst.runOnMainSync { (getField(app.conversations.claude, "connected") as MutableSet<String>).add(key.id) }
        val revision = jsonOf("startup" to "one", "skills" to "two", "mcp" to "three", "servers" to JSONArray().put("demo"))
        compose.onNodeWithText("重载 MCP 与技能").performClick()
        complete(request("agentConfig/revision"), revision)
        fun replyToSession(method: String, result: JSONObject) {
            val packet = request(method)
            check(packet.getJSONObject("params").getString("sessionId") == key.id)
            complete(packet, result)
        }
        replyToSession("session/reloadPlugins", jsonOf("held" to false, "error_count" to 0))
        replyToSession("mcp/reload", jsonOf("servers" to JSONArray().put("demo")))
        replyToSession("session/reloadSkills", jsonOf("skills" to JSONArray().put(jsonOf("name" to "demo"))))
        replyToSession("mcp/list", jsonOf("servers" to JSONArray().put(jsonOf("name" to "demo", "status" to "failed"))))
        compose.waitUntil(5_000) { app.conversations.cliUpdates.reloads.value["claude"]?.phase == ReloadPhase.Failed }
        compose.onNodeWithText("MCP 服务不可用 · demo", substring = true).assertIsDisplayed()
        check(sent("turn/start").isEmpty())
    }

    @Test fun reloadVerifiesEveryPageAndTheSelectedWorkspace() = chat {
        val revision = jsonOf("startup" to "one", "skills" to "two", "mcp" to "three", "servers" to JSONArray().put("demo"))
        compose.onNodeWithText("重载 MCP 与技能").performClick()
        complete(request("agentConfig/revision"), revision)
        complete(request("config/mcpServer/reload"))
        val skills = request("skills/list")
        val params = skills.getJSONObject("params")
        check(params.getBoolean("forceReload") && params.getJSONArray("cwds").getString(0) == DEFAULT_WORKSPACE)
        complete(skills, jsonOf("data" to JSONArray().put(jsonOf("skills" to JSONArray().put(jsonOf("name" to "local"))))))
        complete(request("mcpServerStatus/list"), jsonOf("data" to JSONArray(), "nextCursor" to "more"))
        val next = request("mcpServerStatus/list", 1)
        check(next.getJSONObject("params").getString("cursor") == "more")
        complete(next, jsonOf("data" to JSONArray().put(jsonOf("name" to "demo", "tools" to jsonOf("hello" to jsonOf())))))
        complete(request("agentConfig/revision", 1), revision)
        compose.waitUntil(5_000) { app.conversations.cliUpdates.reloads.value["codex"]?.phase == ReloadPhase.Done }
        compose.onNodeWithText("1 个 MCP 服务、1 个工具、1 项技能", substring = true).assertIsDisplayed()
        check(sent("turn/start").isEmpty())
    }
}
