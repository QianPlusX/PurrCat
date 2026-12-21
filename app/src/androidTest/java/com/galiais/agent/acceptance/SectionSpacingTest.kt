package com.galiais.agent.acceptance

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.SettingsState
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.WorkspaceGitProbe
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.engine.fs.MountedSafTree
import com.galiais.agent.ui.*
import com.galiais.agent.ui.ds.SolSpacing
import com.galiais.agent.ui.files.BatchRenameDialog
import com.galiais.agent.ui.files.SafActiveBridgeBar
import com.galiais.agent.ui.files.SafWorkspaceAction
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test

class SectionSpacingTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val inst get() = InstrumentationRegistry.getInstrumentation()

    private fun show(content: @Composable () -> Unit, densityDpi: Int = 480, verify: () -> Unit) {
        IsolatedTestDisplay(densityDpi = densityDpi).use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    Box(Modifier.testTag("fixture")) { content() }
                }
            }
            compose.waitUntil(8_000) {
                compose.onAllNodesWithTag("fixture").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            verify()
        }
    }

    private fun bounds(text: String) = compose.onNodeWithText(text).assertIsDisplayed().getUnclippedBoundsInRoot()

    @Test fun settingsFocusScrollsOnceAndEachTabKeepsItsPosition() {
        show({
            GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = 1.3f), dark = true, reducedMotion = false) {
                Box(Modifier.width(320.dp).height(480.dp)) {
                    CompositionLocalProvider(LocalSettingsTarget provides SettingsTarget.AUDIT) {
                        SettingsTabs(
                            "手机操控", listOf("驱动与权限", "能力与策略", "检查与记录"), {},
                            remember { SnackbarHostState() },
                            pinned = { CompactActionButton("立即停止", onClick = {}) },
                            first = { repeat(24) { Text("驱动 $it") } },
                            second = { Text("能力") },
                            third = {
                                repeat(24) { Text("记录 $it") }
                                SectionLabel("操作记录", Modifier.settingsAnchor(SettingsTarget.AUDIT))
                            },
                        )
                    }
                }
            }
        }) {
            compose.onNodeWithText("操作记录").assertIsDisplayed()
            val stopTop = bounds("立即停止").top
            compose.onNodeWithText("记录 0").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("驱动与权限").performScrollTo().performClick()
            compose.onNodeWithText("驱动 23").performScrollTo().assertIsDisplayed()
            check(bounds("立即停止").top == stopTop)
            compose.onNodeWithText("检查与记录").performScrollTo().performClick()
            compose.onNodeWithText("记录 0").assertIsDisplayed()
            compose.onNodeWithText("操作记录").assertIsNotDisplayed()
            compose.onNodeWithText("驱动与权限").performScrollTo().performClick()
            compose.onNodeWithText("驱动 23").assertIsDisplayed()
            check(bounds("立即停止").top == stopTop)
        }
    }

    @Test fun inboxDeepLinkSelectsDropModeWithoutStartingServers() {
        val app = inst.targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        val before = app.mobileServers.snapshot.value
        show({
            GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = 1.3f), dark = false, reducedMotion = true) {
                val nav = rememberNavController()
                val messages = remember { SnackbarHostState() }
                NavHost(nav, startDestination = "menu", modifier = Modifier.width(320.dp)) {
                    composable("menu") {
                        CompactActionButton("搜索投递箱", onClick = {
                            nav.navigate(searchSettingsDestinations("投递箱").first().destination)
                        })
                    }
                    settingsDestination("settings/mobile-server") {
                        MobileServerConsoleScreen(app, messages, onBack = { nav.popBackStack() })
                    }
                }
            }
        }) {
            compose.onNodeWithText("搜索投递箱").performClick()
            compose.onNodeWithTag("settings-anchor-INBOX", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("生成来宾投递箱链接").performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("MCP 服务").performScrollTo().performClick()
            compose.onNodeWithTag("settings-anchor-MCP", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithText("分享与投递").performScrollTo().performClick()
            compose.onNodeWithText("生成来宾投递箱链接").assertIsDisplayed()
            val after = app.mobileServers.snapshot.value
            check(before.webRunning == after.webRunning && before.mcpRunning == after.mcpRunning)
            check(before.quickTransfers == after.quickTransfers)
        }
    }

    @Test fun projectChipsClearTheWorkspaceCardEvenWhenWrapped() {
        val root = "/home/agent/workspace"
        val projects = mutableStateOf(listOf(root))
        val wide = mutableStateOf(true)
        val reduced = mutableStateOf(false)
        val selected = mutableStateOf(root)
        val last = "Antigravity Reverse Proxy"
        show({
            val theme = ThemeConfig.DEFAULT.copy(
                fontScale = if (wide.value) 1f else 1.3f,
                density = if (wide.value) "standard" else "compact",
            )
            GaliaisTheme(theme, dark = wide.value, reducedMotion = reduced.value) {
                Box(Modifier.width(if (wide.value) 328.dp else 288.dp).testTag("workspace-controls")) {
                    AnimatedExpandable(expanded = true) {
                        WorkspaceDispatchControls(
                            settings = SettingsState(projects = projects.value),
                            targetCwd = selected.value, onSelectCwd = { selected.value = it },
                            gitProbe = WorkspaceGitProbe(WorkspaceGitProbe.STATUS_NOT_REPO, reason = "非 Git 仓库，将直接在当前目录执行"),
                            probingGit = false, isolateWorktree = false, onToggleIsolate = {},
                            autoReview = false, onToggleAutoReview = {}, onOpenGitWorkbench = {},
                        )
                    }
                }
            }
        }) {
            fun controls() = compose.onNodeWithTag("workspace-controls").getUnclippedBoundsInRoot()
            for (narrow in listOf(false, true)) for (instant in listOf(false, true)) {
                compose.runOnIdle {
                    projects.value = listOf(root)
                    selected.value = root
                    wide.value = !narrow
                    reduced.value = instant
                }
                // Without a picker the card is the only child. Its height is unchanged when the picker appears.
                val single = controls()
                val card = single.bottom - single.top
                compose.runOnIdle {
                    projects.value = if (narrow) listOf(root, "/tools", "/demo", "/$last") else listOf(root, "/$last")
                }
                val chip = bounds(last)
                val gap = controls().bottom - card - chip.bottom
                val expected = if (narrow) 9.84.dp else 12.dp
                check(gap in (expected - 0.5.dp)..(expected + 0.5.dp)) { "Project to card gap $gap, narrow=$narrow, reducedMotion=$instant" }
                if (narrow) check(chip.top - bounds("tools").bottom >= 4.dp)
                compose.onNodeWithText(last).performClick()
                compose.onNodeWithText("/$last").assertIsDisplayed()
            }
        }
    }

    @Test fun cardSpacingOnlySeparatesVisibleChildren() {
        val separate = mutableStateOf(false)
        val second = mutableStateOf(true)
        show({
            GaliaisTheme(ThemeConfig.DEFAULT.copy(density = "relaxed"), dark = true, reducedMotion = true) {
                CrispCard(
                    modifier = Modifier.testTag("card"),
                    padding = PaddingValues(0.dp),
                    verticalSpacing = if (separate.value) SolSpacing.Sm else 0.dp,
                ) {
                    CompactActionButton("First", onClick = {})
                    if (second.value) CompactActionButton("Second", onClick = {})
                }
            }
        }) {
            val first = bounds("First")
            check(bounds("Second").top == first.bottom)
            compose.runOnIdle { separate.value = true }
            val spaced = bounds("Second")
            check(spaced.top - first.bottom in 9.dp..10.dp)
            check(compose.onNodeWithTag("card").getUnclippedBoundsInRoot().bottom == spaced.bottom)
            compose.runOnIdle { second.value = false }
            val card = compose.onNodeWithTag("card").getUnclippedBoundsInRoot()
            check(card.top == first.top && card.bottom == first.bottom)
        }
    }

    @Test fun dispatchTemplatesStayReadableAndSelectable() {
        val app = inst.targetContext.applicationContext as GaliaisApplication
        show({
            GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = 1.3f), dark = true, reducedMotion = false) {
                SuperAgentBoardSheet(app, "/home/agent/workspace", onOpenConversation = {}, onDismiss = {})
            }
        }, densityDpi = 600) {
            compose.onNodeWithText("手动派发").performClick()
            val template = compose.onNodeWithText("A/B 对比").performScrollTo()
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText("A/B 对比", useUnmergedTree = true).assertIsDisplayed()
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            check(!layouts.single().isLineEllipsized(0)) { "Last template is clipped" }
            val gap = bounds("A/B 对比").top - bounds("实现 + 审查").bottom
            check(gap >= 5.dp) { "Template row gap $gap" }
            template.performClick()
            compose.onNodeWithText("方案 B").performScrollTo().assertIsDisplayed()
        }
    }

    @Test fun wrappedExternalDirectoryActionsHaveRowSpacing() {
        var clicked = false
        show({
            GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = 1.3f), dark = false, reducedMotion = true) {
                Box(Modifier.width(240.dp)) {
                    SafActiveBridgeBar(
                        tree = MountedSafTree("fixture", "content://fixture", "fixture", "/copy"),
                        atRoot = false, progress = null,
                        directAction = SafWorkspaceAction("外部目录", "关联工作区", true) {},
                        onSyncToWorkspace = {}, onOpenMirror = {}, onPushToSaf = { clicked = true },
                    )
                }
            }
        }) {
            val rows = listOf("关联工作区", "同步整个挂载目录", "打开副本", "写回原目录").map(::bounds).groupBy { it.top }
            check(rows.size > 1)
            rows.values.zipWithNext { a, b ->
                val gap = b.first().top - a.maxOf { it.bottom }
                check(gap >= 5.dp) { "External directory action gap $gap" }
            }
            compose.onNodeWithText("写回原目录").performClick()
            compose.runOnIdle { check(clicked) }
        }
    }

    @Test fun batchRenameOptionsClearTheNextLine() {
        val app = inst.targetContext.applicationContext as GaliaisApplication
        val refs = listOf(FileRef(FileScope.LINUX_WORKSPACE, "/photo.jpg"))
        show({
            GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = 1.3f), dark = true, reducedMotion = true) {
                InWindowPopoverHost(Modifier.width(288.dp)) {
                    BatchRenameDialog(app, refs, onDone = {}, onDismiss = {})
                }
            }
        }) {
            compose.onNodeWithText("{E} 拍摄时间").performScrollTo()
            val gap = bounds("{E} 拍摄时间").top - bounds("序号 _001").bottom
            check(gap >= 5.dp) { "Batch rename option gap $gap" }
            compose.onNodeWithText("序号 _001").performClick()
            compose.onNodeWithText("photo_001.jpg", substring = true).performScrollTo().assertIsDisplayed()
        }
    }

    @Test fun previewRetryClearsTheFailureMessage() {
        val recovery = PreviewRecovery().apply { crashed() }
        show({
            GaliaisTheme(dark = false, reducedMotion = true) { PreviewRecoveryCard(recovery) }
        }) {
            val gap = bounds("重新加载").top - bounds("预览进程已退出。").bottom
            check(gap >= 5.dp) { "Preview retry gap $gap" }
            compose.onNodeWithText("重新加载").performClick()
            compose.runOnIdle { check(!recovery.failed) }
        }
    }

    @Test fun pluginContainerSeparatesButtons() {
        val node = JSONObject("""{"type":"container","children":[
            {"type":"button","label":"First","action":{}},{"type":"button","label":"Second","action":{}}
        ]}""")
        show({
            GaliaisTheme(dark = true, reducedMotion = true) { PluginSduiNode(node, mutableMapOf(), {}) }
        }) {
            val gap = bounds("Second").top - bounds("First").bottom
            check(gap >= 6.dp) { "Plugin button gap $gap" }
        }
    }

    @Test fun narrowQueueDockSeparatesActions() {
        show({
            GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = 1.3f), dark = true, reducedMotion = true) {
                ChatQueueAndSteerDock(
                    queuedSubmissions = emptyList(), isRunning = true, canSteerMode = true, canSteer = true, canQueue = true,
                    onQueue = {}, onSteer = {}, onRecallQueued = {}, onSteerQueued = {}, onStartQueued = {},
                    onDeleteQueued = {}, onOpenQueueManager = {}, modifier = Modifier.width(172.dp),
                )
            }
        }) {
            val gap = bounds("引导").top - bounds("排队").bottom
            check(gap >= 5.dp) { "Queue action gap $gap" }
        }
    }
}
