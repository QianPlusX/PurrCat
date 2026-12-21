package com.galiais.agent.acceptance

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.engine.*
import com.galiais.agent.ui.*
import java.io.ByteArrayOutputStream
import org.junit.Rule
import org.junit.Test

class DesktopConnectTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst get() = InstrumentationRegistry.getInstrumentation()

    private fun capture(name: String, node: SemanticsNodeInteraction) {
        val bitmap = node.captureToImage().asAndroidBitmap()
        val bytes = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        DeviceEvidence.write("desktop-$name.png", bytes.toByteArray(), "image/png")
    }

    @Test fun officialPairingOnlyHandsCodeToChatGptAfterConfirmation() {
        val code = "pair-test-private"
        val link = "https://chatgpt.com/codex/pair?pairing_code=$code"
        val pair = RemoteQrParser.parse(link) as ParsedRemoteQr.OpenWeb
        var chosen = ""
        IsolatedTestDisplay(densityDpi = 540).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        QrParsedActionDialog(pair, onDismiss = {}) { chosen = it }
                    }
                }
            }
            compose.onNodeWithText(code, substring = true).assertDoesNotExist()
            check(chosen.isEmpty())
            capture("pair", compose.onNode(isDialog()))
            compose.onNodeWithText("前往 ChatGPT 验证").performClick()
            compose.runOnIdle { check(chosen == link) }
        }
        val handoff = officialDesktopIntent(chosen)
        check(handoff.`package` == "com.openai.chatgpt" && handoff.dataString == link)
        check(runCatching { officialDesktopIntent(link.replace("chatgpt.com", "chatgpt.com.test")) }.isFailure)
        check(runCatching { officialDesktopIntent("$link&pairing_code=another") }.isFailure)
    }

    @Test fun accountControllersAreAvailableWithoutLocalRuntime() {
        var selected = ""
        IsolatedTestDisplay(densityDpi = 540).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        Column(Modifier.fillMaxSize().background(G.canvas).verticalScroll(rememberScrollState())) {
                            for ((id, title) in listOf("codex" to "Codex", "claude" to "Claude", "antigravity" to "Antigravity")) {
                                EngineDiscoveryRow(id, title, EngineKind.of(id), EngineDiscoveryState(id),
                                    null, false, null, true, null, {}, { error("No direct host") }, { selected = it }, {})
                            }
                        }
                    }
                }
            }
            capture("accounts", compose.onRoot())
            for ((action, url) in listOf("打开 ChatGPT" to "https://chatgpt.com/codex",
                "打开 Claude" to "https://claude.ai/code", "打开控制台" to "https://antigravity.google.com")) {
                compose.onNodeWithText(action).performScrollTo().performClick()
                compose.runOnIdle { check(selected == url) }
                if (action != "打开 ChatGPT") {
                    val tab = officialDesktopIntent(url)
                    check(tab.dataString == url && tab.hasExtra("android.support.customtabs.extra.SESSION"))
                }
            }
            compose.onNodeWithText("连接").assertDoesNotExist()
        }
    }

    @Test fun failedProbeKeepsDraftAndLetsUserSaveWithoutConnecting() {
        val draft = RemoteEndpointConfig(engine = "codex", kind = RemoteEndpointKind.CODEX_WS,
            name = "测试电脑", url = "wss://pc.example/route", bearerToken = "fixture")
        var attempts = 0
        var dismissed = false
        IsolatedTestDisplay(densityDpi = 540).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        AddRemoteEndpointDialog(draft, onDismiss = { dismissed = true }) { endpoint, active, _ ->
                            check(endpoint.bearerToken == "fixture" && endpoint.url == draft.url)
                            attempts++
                            if (active) error("未收到初始化响应")
                        }
                    }
                }
            }
            compose.onNodeWithText("验证并连接").performClick()
            compose.onNodeWithText("未收到初始化响应").assertIsDisplayed()
            check(attempts == 1 && !dismissed)
            capture("draft", compose.onNode(isDialog()))
            compose.onNodeWithText("Claude").performClick()
            compose.onNodeWithText("云会话").performClick()
            compose.onNodeWithText(draft.url).assertDoesNotExist()
            compose.onNodeWithText("Codex").performClick()
            compose.onNodeWithText(draft.url).assertExists()
            compose.onNodeWithText("仅保存").performClick()
            compose.runOnIdle { check(dismissed && attempts == 2) }
        }
    }

    @Test fun sshDraftKeepsCustomPortAndMethodAcrossTabs() {
        val draft = RemoteEndpointConfig(engine = "codex", kind = RemoteEndpointKind.CODEX_SSH,
            name = "工作站", sshHost = "desktop", sshPort = 2202)
        var saved: RemoteEndpointConfig? = null
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = true) {
                        AddRemoteEndpointDialog(draft, onDismiss = {}) { endpoint, _, _ -> saved = endpoint }
                    }
                }
            }
            compose.onNode(hasSetTextAction() and hasText("2202")).performScrollTo().performTextReplacement("3422")
            compose.onNodeWithText("WebSocket").performScrollTo().performClick()
            compose.onNodeWithText("SSH").performScrollTo().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasSetTextAction() and hasText("3422"))
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
            }
            compose.onNodeWithText("3422").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Claude").performScrollTo().performClick()
            compose.onNodeWithText("3422").assertDoesNotExist()
            compose.onNodeWithText("Codex").performScrollTo().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodes(hasSetTextAction() and hasText("3422"))
                    .fetchSemanticsNodes(atLeastOneRootRequired = false).size == 1
            }
            compose.onNodeWithText("3422").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("仅保存").performClick()
            compose.runOnIdle { check(saved == draft.copy(sshPort = 3422)) }
        }
    }

    @Test fun pcPairingKeepsOriginalSshDetailsAfterRejectedSave() {
        val draft = PcHostDraft.parsePairingJson("""{"id":"desk","name":"测试电脑","transport":"ssh","sshAlias":"desk","sshPort":2202,"broadcast":"10.1.2.255","token":"fixture"}""")
        val saving = kotlinx.coroutines.CompletableDeferred<Unit>()
        val app = inst.targetContext.applicationContext as com.galiais.agent.GaliaisApplication
        var attempts = 0
        var dismissed = false
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        PcHostEditorSheet(app, null, draft, emptyList(), { dismissed = true }) { input, editing ->
                            check(!editing && input.sshPort == 2202 && input.broadcast == "10.1.2.255")
                            check(input.token == "fixture" && input.toRpcParams().getBoolean("createOnly"))
                            if (++attempts == 1) {
                                saving.await()
                                error("主机 ID 已存在")
                            }
                        }
                    }
                }
            }
            compose.onNodeWithText("保存").performClick()
            compose.onNodeWithText("保存中").assertIsNotEnabled()
            compose.onNodeWithText("2202").assertIsNotEnabled()
            saving.complete(Unit)
            compose.onNodeWithText("主机 ID 已存在").assertIsDisplayed()
            check(!dismissed)
            compose.onNodeWithText("2202").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("保存").performClick()
            compose.runOnIdle { check(dismissed && attempts == 2) }
        }
    }

    @Test fun desktopSessionsEnterFromHomeAndActiveConnectionWithoutLocalAgents() {
        val targets = listOf(RemoteEndpointKind.CODEX_WS, RemoteEndpointKind.CLAUDE_CCR, RemoteEndpointKind.ANTIGRAVITY_SSH)
            .map { RemoteEndpointConfig(it.id, it.engine, it, "PC-${it.engine}") }
        var selected = ""
        IsolatedTestDisplay(densityDpi = 520).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = true) {
                        Column(Modifier.fillMaxSize().background(G.canvas).verticalScroll(rememberScrollState())) {
                            DesktopSessionTargets(targets) { selected = it.id }
                            SavedEndpointCard(targets.first(), true, true, null, "", null, {}, {}, {}, null, {},
                                onOpenSessions = { selected = "active" })
                            SavedEndpointCard(targets.last(), false, true, null, "", null, {}, {}, {}, null, {},
                                onOpenSessions = { error("inactive") })
                        }
                    }
                }
            }
            for (target in targets) {
                compose.onAllNodesWithText(target.name)[0].performScrollTo().performClick()
                compose.runOnIdle { check(selected == target.id) }
            }
            compose.onNodeWithText("打开会话").performScrollTo().performClick()
            compose.runOnIdle { check(selected == "active") }
        }
    }

    @Test fun discoveryReachesSeventhDesktopAndIdentifiesSavedAction() {
        val items = (1..7).map { n ->
            DiscoveredDesktopItem("pc-$n", "codex", "codex_ws", "工作站 $n", status = "online", connectable = true)
        }
        val profile = RemoteEndpointConfig(id = "ws", engine = "codex", kind = RemoteEndpointKind.CODEX_WS,
            name = "开发机", url = "ws://pc.example/desktop?channel=hidden")
        var connected = ""
        IsolatedTestDisplay(densityDpi = 520).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = true) {
                        Column(Modifier.fillMaxSize().background(G.canvas).verticalScroll(rememberScrollState())) {
                            SavedEndpointCard(profile, true, true, "ws", "切换", null, {}, {}, {}, null, {})
                            EngineDiscoveryRow("codex", "Codex", EngineKind.CODEX,
                                EngineDiscoveryState("codex", loggedIn = true, items = items),
                                null, true, null, false, null, {}, { connected = it.id }, {}, {})
                        }
                    }
                }
            }
            compose.onNodeWithText("切换中").assertIsNotEnabled()
            compose.onNodeWithText("测试连接").assertIsNotEnabled()
            compose.onNodeWithText("hidden", substring = true).assertDoesNotExist()
            compose.onNodeWithText("工作站 7").assertDoesNotExist()
            capture("list", compose.onRoot())
            compose.onNodeWithText("显示更多", substring = true).performScrollTo().performClick()
            compose.onNodeWithText("工作站 7").performScrollTo().assertIsDisplayed()
            compose.onAllNodesWithText("连接")[6].performScrollTo().performClick()
            compose.runOnIdle { check(connected == "pc-7") }
        }
    }
}
