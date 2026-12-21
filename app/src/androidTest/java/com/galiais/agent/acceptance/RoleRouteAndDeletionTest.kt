package com.galiais.agent.acceptance

import android.graphics.Color as Pixel
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.AppSettings
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.engine.CustomProvider
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ModelOption
import com.galiais.agent.engine.ProviderAuthMode
import com.galiais.agent.engine.ProviderProtocol
import com.galiais.agent.engine.RoleRouteConfig
import com.galiais.agent.engine.RuntimeSnapshot
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.ui.*
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test

class RoleRouteAndDeletionTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst get() = InstrumentationRegistry.getInstrumentation()

    private val app get() = (inst.targetContext.applicationContext as GaliaisApplication).also {
        check(it.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
    }

    private fun tap(label: String) = compose.onNodeWithText(label).performSemanticsAction(SemanticsActions.OnClick)

    private fun waitFor(label: String) = compose.waitUntil(5_000) {
        compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
    }

    private fun show(content: @Composable () -> Unit, verify: () -> Unit) {
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    Box(Modifier.fillMaxSize().background(Color.White).testTag("screen")) { content() }
                }
            }
            compose.waitUntil(8_000) {
                compose.onAllNodesWithTag("screen").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            verify()
        }
    }

    @Test fun applyingTheOrchestratorModelPreservesExplicitEffort() {
        val role = RoleRouteConfig.ROLE_ORCHESTRATOR
        val before = app.settings.state.value.roleRoutes
        val previous = before.getValue(role)
        val route = RoleRouteConfig("antigravity", model = "gemini-4-neon")
        try {
            inst.runOnMainSync { app.settings.setRoleRoute(role, route) }
            show({
                GaliaisTheme(dark = true, reducedMotion = true) {
                    SuperAgentSettingsScreen(app, remember { SnackbarHostState() }, onBack = {})
                }
            }) {
                fun tap(label: String) = compose.onAllNodesWithText(label)[0].performScrollTo()
                    .performSemanticsAction(SemanticsActions.OnClick)
                fun saved() = AppSettings(app).state.value.roleRoutes.getValue(role)
                check(saved() == route)
                tap("极高")
                val chosen = route.copy(effort = "xhigh")
                check(saved() == chosen)
                tap("应用")
                check(saved() == chosen) { "Apply replaced $chosen with ${saved()}" }
                compose.onAllNodesWithText("极高")[0].assertIsSelected()
                compose.onAllNodes(hasSetTextAction())[0].performTextReplacement(" custom-model ")
                tap("应用")
                check(saved() == chosen.copy(model = "custom-model"))
                check(AppSettings(app).state.value.roleRoutes - role == before - role)
                tap("自动")
                tap("应用")
                check(saved() == route.copy(model = "custom-model"))
            }
        } finally {
            inst.runOnMainSync { app.settings.setRoleRoute(role, previous) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun explicitOfficialCatalogKeepsCompatibleEffortWhenDefaultIsThirdParty() {
        val settings = app.settings
        val before = settings.state.value
        val role = RoleRouteConfig.ROLE_ORCHESTRATOR
        val route = RoleRouteConfig("antigravity", "", "gemini-4-neon", "xhigh")
        val catalog = getField(app.conversations.hub, "globalModels") as MutableMap<String, List<ModelOption>>
        val oldCatalog = catalog[route.engineId]
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        val provider = CustomProvider("test-${System.nanoTime()}", "临时服务商", ProviderProtocol.OPENAI_RESPONSES,
            "https://example.invalid/v1", ProviderAuthMode.NONE, listOf("proxy-only"))
        try {
            inst.runOnMainSync {
                settings.saveProvider(provider)
                settings.setAgentProvider(route.engineId, provider.id)
                settings.setRoleRoute(role, route)
                catalog[route.engineId] = listOf(
                    ModelOption("gemini-4-neon", "Gemini 4 Neon", efforts = listOf("high", "xhigh")),
                    ModelOption("compatible", "兼容模型", efforts = listOf("xhigh")),
                    ModelOption("limited", "受限模型", efforts = listOf("low")),
                )
                snapshot.value = RuntimeSnapshot("ready", "Device acceptance")
            }
            show({
                GaliaisTheme(dark = false, reducedMotion = true) {
                    SuperAgentSettingsScreen(app, remember { SnackbarHostState() }, onBack = {})
                }
            }) {
                fun saved() = AppSettings(app).state.value.roleRoutes.getValue(role)
                waitFor("Gemini 4 Neon")
                compose.onNodeWithText("Gemini 4 Neon").performScrollTo().assertIsSelected()
                compose.onNodeWithText("proxy-only").assertDoesNotExist()
                compose.onAllNodesWithText("应用")[0].performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
                check(saved() == route)
                tap("兼容模型")
                check(saved() == route.copy(model = "compatible"))
                tap("受限模型")
                check(saved() == route.copy(model = "limited", effort = null))
                compose.onAllNodesWithText("自动")[0].assertIsSelected()
            }
        } finally {
            inst.runOnMainSync {
                snapshot.value = previous
                if (oldCatalog == null) catalog.remove(route.engineId) else catalog[route.engineId] = oldCatalog
                settings.setRoleRoute(role, before.roleRoutes.getValue(role))
                settings.setAgentProvider(route.engineId, before.agentProviders[route.engineId])
                settings.setAgentModel(route.engineId, before.agentModels[route.engineId])
                settings.setAntigravityEffort(before.antigravityEffort)
                settings.deleteProvider(provider.id)
            }
        }
    }

    @Test fun confirmingDeletionFadesTheScrimInsteadOfFlashingThePage() {
        val visible = mutableStateOf(true)
        var deletes = 0
        var cancels = 0
        show({
            GaliaisTheme(dark = true, reducedMotion = false) {
                InWindowPopoverHost(Modifier.fillMaxSize()) {
                    if (visible.value) GaliaisConfirmDialog(
                        title = "删除会话？", message = "删除这条记录", confirmText = "删除", danger = true,
                        onConfirm = { deletes++; visible.value = false },
                        onDismiss = { cancels++; visible.value = false },
                    )
                }
            }
        }) {
            compose.onNodeWithText("删除").assertIsDisplayed()
            val (dim, card) = brightness()
            check(dim < 180) { "Expected a dimmed page, got $dim" }
            compose.mainClock.autoAdvance = false
            try {
                tap("删除")
                compose.mainClock.advanceTimeBy(64)
                val (middle, fadingCard) = brightness()
                compose.onNodeWithText("删除").assertDoesNotExist()
                compose.onNodeWithTag("screen").performTouchInput { click(center) }
                compose.mainClock.advanceTimeBy(48)
                val (late, lateCard) = brightness()
                compose.mainClock.advanceTimeBy(132)
                val (end, _) = brightness()
                check(fadingCard in (card + 1) until (middle - 8)) { "Card $card -> $fadingCard, scrim $middle" }
                check(late in (middle + 1) until end && lateCard in (fadingCard + 1) until late)
                val frames = "scrim $dim -> $middle -> $late -> $end, card $card -> $fadingCard -> $lateCard"
                DeviceEvidence.write("delete-frames.txt", frames.toByteArray(), "text/plain")
                check(middle in (dim + 1) until end && end >= 250) { "Delete brightness $dim -> $middle -> $end" }
                compose.onNodeWithText("删除").assertDoesNotExist()
                check(deletes == 1 && cancels == 0)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    // Sample the backdrop and the card separately. A scrim-only fade must not mask a missing card.
    private fun brightness(): Pair<Int, Int> {
        val bitmap = compose.onNodeWithTag("screen").captureToImage().asAndroidBitmap()
        return try {
            fun red(y: Int) = Pixel.red(bitmap.getPixel(bitmap.width / 2, y))
            red(bitmap.height / 5) to red(bitmap.height / 2)
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun dismissalOnlyFollowsActualRemovalAndAllowsRetry() {
        val visible = mutableStateOf(true)
        val busy = mutableStateOf(false)
        val failed = mutableStateOf(false)
        var submissions = 0
        var cancels = 0
        show({
            GaliaisTheme(dark = true, reducedMotion = false) {
                InWindowPopoverHost(Modifier.fillMaxSize()) {
                    if (visible.value) GaliaisConfirmDialog(
                        title = "删除文件？", message = if (failed.value) "操作失败" else "删除后无法恢复",
                        confirmText = "删除", danger = true, confirmEnabled = !busy.value,
                        onConfirm = { submissions++; busy.value = true },
                        onDismiss = { if (!busy.value) { cancels++; visible.value = false } },
                    )
                }
            }
        }) {
            val (dim, _) = brightness()
            tap("删除")
            compose.onNodeWithText("删除").assertIsNotEnabled()
            tap("取消")
            compose.mainClock.advanceTimeBy(250)
            check(brightness().first == dim)
            compose.runOnIdle { busy.value = false; failed.value = true }
            compose.onNodeWithText("操作失败").assertIsDisplayed()
            tap("删除")
            check(submissions == 2 && cancels == 0)
            compose.runOnIdle { visible.value = false }
            compose.onNodeWithText("删除").assertDoesNotExist()
            check(brightness().first >= 250)
            compose.runOnIdle { busy.value = false; visible.value = true }
            tap("取消")
            check(brightness().first >= 250 && cancels == 1 && submissions == 2)
        }
    }

    @Test fun repeatedActivationBeforeTheNextFrameDeletesOnlyOnce() {
        var count = 0
        val visible = mutableStateOf(true)
        show({
            GaliaisTheme(dark = false) {
                InWindowPopoverHost(Modifier.fillMaxSize()) {
                    if (visible.value) GaliaisConfirmDialog(
                        "确认删除？", "删除后无法恢复", "删除", danger = true,
                        onConfirm = { count++; visible.value = false }, onDismiss = { error("Unexpected cancellation") },
                    )
                }
            }
        }) {
            compose.onNodeWithText("删除").performSemanticsAction(SemanticsActions.OnClick) { click ->
                click()
                click()
            }
            compose.onNodeWithText("删除").assertDoesNotExist()
            check(count == 1) { "One item submitted $count times" }
        }
    }

    @Test fun sheetBackDismissesOnlyTheTopConfirmation() {
        val visible = mutableStateOf(true)
        lateinit var back: OnBackPressedDispatcher
        var cancels = 0
        var deletes = 0
        show({
            GaliaisTheme(dark = false) {
                InWindowPopoverHost(Modifier.fillMaxSize()) {
                    GaliaisSheet(onDismissRequest = { error("Unexpected sheet dismissal") }) {
                        back = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                        CompactActionButton("移除配置", onClick = { visible.value = true })
                        if (visible.value) GaliaisConfirmDialog(
                            "删除配置？", "删除后无法恢复", "删除", danger = true,
                            onConfirm = { deletes++; visible.value = false },
                            onDismiss = { cancels++; visible.value = false },
                        )
                    }
                }
            }
        }) {
            compose.onNodeWithText("删除").assertIsDisplayed()
            compose.runOnIdle { back.onBackPressed() }
            compose.onNodeWithText("删除").assertDoesNotExist()
            check(cancels == 1 && deletes == 0)
            tap("移除配置")
            tap("删除")
            compose.onNodeWithText("删除").assertDoesNotExist()
            compose.onNodeWithText("移除配置").assertIsDisplayed()
            check(cancels == 1 && deletes == 1)
        }
    }

    @Test fun siblingConfirmDialogRendersAboveSheetAndBackDismissesOnlyConfirm() {
        val confirmVisible = mutableStateOf(false)
        lateinit var back: OnBackPressedDispatcher
        var cancels = 0
        var confirmed = 0
        show({
            GaliaisTheme(dark = false) {
                InWindowPopoverHost(Modifier.fillMaxSize()) {
                    GaliaisSheet(onDismissRequest = { error("Unexpected sheet dismissal") }) {
                        back = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
                        CompactActionButton("清空回收站", onClick = { confirmVisible.value = true })
                    }
                    if (confirmVisible.value) {
                        GaliaisConfirmDialog(
                            title = "永久清空回收站？",
                            message = "将永久删除回收站中的 3 项，操作无法撤销。",
                            confirmText = "永久清空",
                            danger = true,
                            onConfirm = { confirmed++; confirmVisible.value = false },
                            onDismiss = { cancels++; confirmVisible.value = false },
                        )
                    }
                }
            }
        }) {
            tap("清空回收站")
            compose.onNodeWithText("永久清空").assertIsDisplayed()
            compose.runOnIdle { back.onBackPressed() }
            compose.onNodeWithText("永久清空").assertDoesNotExist()
            compose.onNodeWithText("清空回收站").assertIsDisplayed()
            check(cancels == 1 && confirmed == 0)
            tap("清空回收站")
            tap("永久清空")
            compose.onNodeWithText("永久清空").assertDoesNotExist()
            compose.onNodeWithText("清空回收站").assertIsDisplayed()
            check(cancels == 1 && confirmed == 1)
        }
    }

    @Test fun reducedMotionClosesWithoutLeavingAScrim() {
        val visible = mutableStateOf(true)
        show({
            GaliaisTheme(dark = false, reducedMotion = true) {
                InWindowPopoverHost(Modifier.fillMaxSize()) {
                    if (visible.value) GaliaisConfirmDialog(
                        "删除配置？", "删除后无法恢复", "删除", danger = true,
                        onConfirm = { visible.value = false }, onDismiss = { error("Unexpected cancellation") },
                    )
                }
            }
        }) {
            check(brightness().first < 200)
            compose.mainClock.autoAdvance = false
            try {
                tap("删除")
                compose.mainClock.advanceTimeBy(32)
                check(brightness().first >= 250)
                compose.onNodeWithText("删除").assertDoesNotExist()
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test fun deletingAProviderLeavesOtherSettingsIntact() {
        val settings = app.settings
        val original = settings.state.value.providers
        val provider = CustomProvider("test-${System.nanoTime()}", "临时服务商", ProviderProtocol.OPENAI_RESPONSES,
            "https://example.invalid/v1", ProviderAuthMode.NONE, listOf("sample"))
        try {
            inst.runOnMainSync { settings.saveProvider(provider) }
            show({
                GaliaisTheme(dark = false) {
                    InWindowPopoverHost(Modifier.fillMaxSize()) {
                        ProvidersSettingsScreen(app, remember { SnackbarHostState() }, onBack = {})
                    }
                }
            }) {
                val index = settings.state.value.providers.indexOfFirst { it.id == provider.id }
                compose.onAllNodesWithContentDescription("更多操作")[index].performScrollTo()
                    .performSemanticsAction(SemanticsActions.OnClick)
                tap("删除服务商")
                compose.onNodeWithText("将删除「临时服务商」", substring = true).assertIsDisplayed()
                tap("删除")
                compose.onNodeWithText("删除服务商？").assertDoesNotExist()
                compose.onNodeWithText(provider.name).assertDoesNotExist()
                check(AppSettings(app).state.value.providers == original)
            }
        } finally {
            inst.runOnMainSync { if (settings.state.value.providers.any { it.id == provider.id }) settings.deleteProvider(provider.id) }
        }
    }

    @Test fun deletingAFileKeepsItsSiblingAndCurrentDirectory() {
        val files = app.fileManager
        val original = files.activeTab
        val directory = File(checkNotNull(app.getExternalFilesDir(null)), "delete-${System.nanoTime()}")
        check(directory.mkdir())
        val target = File(directory, "remove.txt").apply { writeText("delete") }
        val sibling = File(directory, "keep.txt").apply { writeText("keep") }
        var opened: String? = null
        try {
            inst.runOnMainSync {
                files.openTab(FileScope.ANDROID_STORAGE, directory.absolutePath)
                opened = files.activeTab.id
            }
            show({
                GaliaisTheme(dark = true) {
                    InWindowPopoverHost(Modifier.fillMaxSize()) {
                        FilesScreen(app, Modifier, onUseDirectory = {}, onReferenceFile = { _, _ -> })
                    }
                }
            }) {
                waitFor(target.name)
                compose.onNodeWithText(target.name).performSemanticsAction(SemanticsActions.OnLongClick)
                tap("删除")
                compose.onNodeWithText("即将删除「remove.txt」。").assertIsDisplayed()
                tap("移入回收站，可在书签中恢复")
                tap("永久删除")
                compose.waitUntil(5_000) {
                    compose.onNodeWithText(sibling.name).assertExists()
                    !target.exists() && compose.onAllNodesWithText(target.name).fetchSemanticsNodes().isEmpty()
                }
                check(sibling.readText() == "keep" && files.activeTab.path == directory.absolutePath)
            }
        } finally {
            inst.runOnMainSync { opened?.let(files::closeTab); files.selectTab(original.id) }
            directory.deleteRecursively()
        }
    }

    @Suppress("UNCHECKED_CAST")
    @Test fun conversationDeletionSendsOnceAndRestoresOnFailure() {
        val repo = app.conversations
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val before = snapshot.value
        val key = ConversationKey(EngineKind.CODEX, "delete-${System.nanoTime()}")
        val title = "待删除的临时会话"
        lateinit var rpc: ProtocolFixture
        try {
            inst.runOnMainSync {
                rpc = ProtocolFixture(app, ready = true)
                repo.update(key) { it.copy(summary = it.summary.copy(title = title, cwd = app.settings.state.value.defaultCwd)) }
            }
            show({
                GaliaisTheme(dark = false) {
                    InWindowPopoverHost(Modifier.fillMaxSize()) {
                        ConversationListScreen(app, Modifier, open = {})
                    }
                }
            }) {
                fun requestDelete(count: Int) {
                    waitFor(title)
                    compose.onNodeWithContentDescription("「$title」的会话操作").performSemanticsAction(SemanticsActions.OnClick)
                    tap("删除")
                    compose.onNodeWithText("删除会话？").assertIsDisplayed()
                    tap("删除")
                    compose.waitUntil(5_000) { rpc.sent("thread/delete").size >= count }
                    compose.onNodeWithText(title).assertDoesNotExist()
                    check(rpc.sent("thread/delete").size == count)
                    check(rpc.sent("thread/delete").last().getJSONObject("params").getString("threadId") == key.id)
                }
                requestDelete(1)
                rpc.complete(rpc.sent("thread/delete").single(), error = "disk full")
                requestDelete(2)
                rpc.complete(rpc.sent("thread/delete").last())
                compose.waitForIdle()
                check(repo.state(key) == null)
            }
        } finally {
            inst.runOnMainSync { repo.remove(key); rpc.close(); snapshot.value = before }
        }
    }
}
