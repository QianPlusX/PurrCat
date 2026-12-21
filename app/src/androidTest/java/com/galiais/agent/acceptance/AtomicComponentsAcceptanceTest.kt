package com.galiais.agent.acceptance

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.ui.*
import com.galiais.agent.ui.ds.*
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AtomicComponentsAcceptanceTest {
    @get:Rule val compose = mainScreenComposeRule()

    private fun show(reducedMotion: Boolean = true, content: @Composable () -> Unit) {
        compose.setContent {
            GaliaisTheme(dark = false, reducedMotion = reducedMotion) {
                Column(
                    Modifier.fillMaxSize().background(G.canvas).systemBarsPadding().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) { content() }
            }
        }
    }

    private fun snapshot(name: String) {
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        val bytes = ByteArrayOutputStream()
        assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        DeviceEvidence.write("$name.png", bytes.toByteArray(), "image/png")
    }

    @Test fun actionAdaptersDispatchOnceAndBlockDisabledOrBusyTouches() {
        val events = mutableListOf<String>()
        show {
            SolButton("保存", { events += "保存" })
            PrimaryPillButton("运行", { events += "运行" })
            SecondaryPillButton("撤销", { events += "撤销" })
            CompactActionButton("复制", { events += "复制" })
            SolIconButton(GaliaisIcons.Add, "新建", { events += "新建" })
            SolButton("正在保存", { events += "重复" }, loading = true)
            CompactActionButton("禁用", { events += "禁用" }, enabled = false)
            SolIconButton(GaliaisIcons.Close, "关闭", { events += "关闭" }, enabled = false)
        }
        val expected = listOf("保存", "运行", "撤销", "复制")
        val button = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)
        for (label in expected) {
            compose.onNodeWithText(label).assert(button).assertIsEnabled().performTouchInput { click() }
        }
        compose.onNodeWithContentDescription("新建").assert(button).performClick()
        compose.onNodeWithText("正在保存").assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "处理中"))
            .performTouchInput { click() }
        compose.onNodeWithText("禁用").assertIsNotEnabled().performTouchInput { click() }
        compose.onNodeWithContentDescription("关闭").assertIsNotEnabled().performTouchInput { click() }
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo), true).assertCountEquals(0)
        compose.runOnIdle { assertEquals(expected + "新建", events) }
    }

    @Test fun horizontalStripsPreserveActualTextBoundsAndTrailingIcons() {
        show {
            SolActionStrip {
                SolButton("允许", {}, size = SolSize.Sm)
                SolButton("拒绝", {}, size = SolSize.Sm, trailingIcon = GaliaisIcons.Close)
            }
            SolActionStrip {
                CompactActionButton("复制", {})
                PrimaryPillButton("运行", {})
                SecondaryPillButton("撤销", {})
            }
            SolActionStrip { SolToolChip("读取文件", meta = "3 行") }
            SolActionStrip { SolThinkingIndicator("正在分析", active = true, elapsedMs = 4000) }
            SolActionStrip { SolCheckbox(true, {}, label = "包含子目录") }
        }
        for (label in listOf("允许", "拒绝", "复制", "运行", "撤销", "读取文件", "正在分析", "包含子目录")) {
            compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed().assertWidthIsAtLeast(16.dp)
        }
        val plain = compose.onNodeWithText("允许").fetchSemanticsNode().boundsInRoot
        val withIcon = compose.onNodeWithText("拒绝").fetchSemanticsNode().boundsInRoot
        assertTrue(withIcon.width > plain.width)
    }

    @Test fun badgesAndFiltersRetainDistinctActionsAndSelectionRoles() {
        var chosen by mutableStateOf(false)
        var checked by mutableStateOf(false)
        val calls = mutableListOf<String>()
        show {
            TagPill("已完成")
            TagPill("打开记录", onClick = { calls += "open" })
            SelectableChip("构建", chosen, { chosen = true; calls += "tab" })
            SelectableChip("仅错误", checked, { checked = !checked; calls += "filter" },
                role = Role.Checkbox, warningAccent = true)
            SolChip("禁止切换", { calls += "disabled" }, enabled = false, role = Role.Switch)
            SolChip("单选", {}, role = Role.RadioButton, selected = true)
        }
        compose.onNodeWithText("已完成").assertHasNoClickAction()
        compose.onNodeWithText("打开记录").assertHasClickAction().performTouchInput { click() }
        compose.onNodeWithText("构建").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
            .assertIsNotSelected().performClick().assertIsSelected()
        compose.onNodeWithText("仅错误").assertIsOff().performClick().assertIsOn().performClick().assertIsOff()
        compose.onNodeWithText("禁止切换").assertIsNotEnabled().assertIsOff().performTouchInput { click() }
        compose.onNodeWithText("单选").assertIsSelected()
        compose.runOnIdle { assertEquals(listOf("open", "tab", "filter", "filter"), calls) }
    }

    @Test fun settingsHaveExactlyOneActionAndOneSwitchStatePerRow() {
        var checked by mutableStateOf(false)
        val changes = mutableListOf<Boolean>()
        var links = 0
        show {
            SettingsNavRow(GaliaisIcons.Gear, "主题", "颜色与字体", { links++ }, badge = "浅色")
            SettingsToggleRow("自动换行", "长文本在行末换行", checked, { changes += it; checked = it })
            SolSettingsToggle("自动保存", "不可用", false, { changes += it }, enabled = false)
        }
        val switches = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
        compose.onAllNodes(switches, useUnmergedTree = true).assertCountEquals(2)
        compose.onAllNodes(hasClickAction(), useUnmergedTree = true).assertCountEquals(3)
        compose.onNodeWithText("主题").performTouchInput { click(Offset(width - 6f, centerY)) }
        val row = compose.onNodeWithText("自动换行").assert(switches).assertIsOff().assertHeightIsAtLeast(SolControlSpec.SettingsToggleMinHeight)
        row.performTouchInput { click(Offset(width * 0.93f, centerY)) }
        row.assertIsOn().performTouchInput { click(Offset(width * 0.12f, centerY)) }
        row.assertIsOff()
        compose.onNodeWithText("自动保存").assertIsNotEnabled().performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(true, false), changes); assertEquals(1, links) }
    }

    @Test fun decorativeControlsExposeNoAdditionalActions() {
        val events = mutableListOf<String>()
        show {
            Row {
                GaliaisCheckbox(false, { events += "checkbox" }, modifier = Modifier.testTag("check"))
                GaliaisRadio(false, { events += "radio" }, modifier = Modifier.testTag("radio"))
                GaliaisSwitch(false, { events += "switch" }, modifier = Modifier.testTag("switch"))
            }
            Row {
                GaliaisCheckbox(true, null)
                GaliaisRadio(true, null)
                GaliaisSwitch(true, null)
            }
        }
        compose.onAllNodes(hasClickAction(), useUnmergedTree = true).assertCountEquals(3)
        for (id in listOf("check", "radio", "switch")) compose.onNodeWithTag(id).performClick()
        compose.runOnIdle { assertEquals(listOf("checkbox", "radio", "switch"), events) }
    }

    @Test fun searchAndInputClearIndependentlyAndExposeErrors() {
        var search by mutableStateOf("")
        var value by mutableStateOf("文件")
        var clears = 0
        show {
            SearchBar(search, { search = it; if (it.isEmpty()) clears++ }, "搜索文件")
            SolTextInput(value, { value = it }, placeholder = "文件名称", clearable = true, isError = true)
            SolSearchField("锁定", { error("Disabled field edited") }, "只读搜索", enabled = false)
        }
        val field = compose.onNodeWithContentDescription("搜索文件")
        field.performClick().performTextInput("日志")
        field.assertTextContains("日志")
        compose.onAllNodesWithContentDescription("清除搜索").assertCountEquals(1)
        compose.onNodeWithContentDescription("清除搜索").performClick()
        compose.onNodeWithContentDescription("清除搜索").assertDoesNotExist()
        compose.onNodeWithContentDescription("文件名称").assertTextContains("文件")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, "输入有误"))
        compose.onNodeWithContentDescription("清空输入").performClick()
        compose.onNodeWithContentDescription("只读搜索").assertIsNotEnabled()
        compose.runOnIdle { assertEquals("", search); assertEquals("", value); assertEquals(1, clears) }
    }

    @Test fun cardPaddingConsumesTapsAndLongPressOnlyOnce() {
        var taps = 0
        var holds = 0
        var nested = 0
        show {
            Box(Modifier.fillMaxWidth().testTag("container")) {
                CrispCard(onClick = { taps++ }, onLongClick = { holds++ }) {
                    SolText("卡片", SolTextRole.Title)
                    SolButton("子操作", { nested++ })
                }
            }
        }
        val card = compose.onNodeWithText("卡片").assertHasClickAction()
        val container = compose.onNodeWithTag("container").fetchSemanticsNode().boundsInRoot
        assertEquals(container, card.fetchSemanticsNode().boundsInRoot)
        // Point inside the painted right edge, away from the rounded cutout.
        card.performTouchInput { click(Offset(width - 6f, centerY)) }
        compose.runOnIdle { assertEquals("tap", 1, taps) }
        card.performTouchInput { longClick(Offset(width - 10f, centerY)) }
        compose.runOnIdle { assertEquals("hold", 1, holds) }
        compose.onNodeWithText("子操作").performTouchInput { click() }
        compose.runOnIdle { assertEquals(1, taps); assertEquals(1, holds); assertEquals(1, nested) }
    }

    @Test fun progressDistinguishesZeroFullAndUnknownInPixelsAndSemantics() {
        show {
            Row(Modifier.background(Color.White)) {
                listOf("zero" to 0f, "full" to 1f, "unknown" to Float.NaN).forEach { (id, value) ->
                    SolProgressArc(Color.Black, 64.dp, progress = value, strokeWidth = 4.dp, modifier = Modifier.testTag(id))
                }
            }
            SolLinearProgress(progress = Float.POSITIVE_INFINITY, modifier = Modifier.testTag("invalid"))
        }
        val key = SemanticsProperties.ProgressBarRangeInfo
        val zero = compose.onNodeWithTag("zero")
        val full = compose.onNodeWithTag("full")
        assertEquals(0f, zero.fetchSemanticsNode().config[key].current, 0f)
        assertEquals(1f, full.fetchSemanticsNode().config[key].current, 0f)
        for (tag in listOf("unknown", "invalid")) {
            compose.onNodeWithTag(tag).assert(SemanticsMatcher.expectValue(key, ProgressBarRangeInfo.Indeterminate))
        }
        fun darkPixels(node: SemanticsNodeInteraction): Int {
            val image = node.captureToImage().asAndroidBitmap()
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            return pixels.count { android.graphics.Color.red(it) < 100 }
        }
        assertEquals(0, darkPixels(zero))
        assertTrue(darkPixels(full) > 100)
    }

    @Test fun aRunningClockDoesNotRecomposeStaticContent() {
        val commits = AtomicInteger()
        show(reducedMotion = false) {
            SideEffect { commits.incrementAndGet() }
            SolLabelBlock("静态标题", subtitle = "保持可见")
            SolProgressArc(modifier = Modifier.testTag("waiting"))
        }
        compose.onNodeWithTag("waiting").assertIsDisplayed()
        val start = compose.runOnIdle { AmbientAnimationClock.smoothState.value }
        val settled = commits.get()
        compose.waitUntil(4_000) { AmbientAnimationClock.smoothState.value - start >= 250L }
        compose.runOnIdle { assertEquals(settled, commits.get()) }
    }

    @Test fun pageScrollAndWeightedWorkspaceStayWithinTheirBounds() {
        show {
            SolWorkspaceFrame(Modifier.fillMaxWidth().height(180.dp), header = {
                Box(Modifier.fillMaxWidth().height(48.dp).testTag("header"))
            }) {
                Box(Modifier.fillMaxWidth().weight(1f).testTag("body"))
            }
            SolPageFrame(
                modifier = Modifier.fillMaxWidth().height(160.dp),
                padding = PaddingValues(top = 8.dp, bottom = 24.dp),
            ) {
                repeat(12) { SolText("记录 $it", SolTextRole.Body) }
            }
        }
        compose.onNodeWithTag("header").assertHeightIsEqualTo(48.dp)
        compose.onNodeWithTag("body").assertHeightIsEqualTo(132.dp)
        compose.onNodeWithText("记录 11").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("记录 0").performScrollTo().assertIsDisplayed()
    }

    @Test fun layerMenuAndDependencyDrillDownKeepFiltersAndPreviewState() {
        var exits = 0
        compose.setContent {
            GaliaisTheme(dark = false, reducedMotion = true) {
                SolComponentGallery(ThemeConfig(), onBack = { exits++ })
            }
        }
        fun back() = compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithTag("catalog-layer").performClick()
        compose.onNodeWithText("L4 · 业务组件").performScrollTo().performClick()
        compose.onNodeWithText("${SolComponentRegistry.byLayer(SolComponentLayer.BUSINESS).size} 项").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextReplacement("审批卡片")
        compose.onNode(hasText("审批卡片") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)).performClick()
        compose.onNodeWithText("大字").performClick().assertIsOn()
        compose.onNodeWithTag("dependency:sol-card-header").performScrollTo().assertIsDisplayed()
        for (label in listOf("允许", "拒绝")) {
            compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed().assertWidthIsAtLeast(16.dp)
        }
        snapshot("dependencies")
        for (id in listOf("sol-card-header", "sol-label-block", "sol-text")) {
            compose.onNodeWithTag("dependency:$id").performScrollTo().performClick()
            compose.onNodeWithTag("sample:$id").assertExists()
        }
        repeat(3) { back(); compose.waitForIdle() }
        compose.onNodeWithText("大字").performScrollTo().assertIsOn()
        back()
        compose.onNodeWithTag("catalog-layer").assertTextContains("业务组件")
        compose.onNode(hasSetTextAction()).assertTextContains("审批卡片")
        compose.onNode(hasText("审批卡片") and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performTextReplacement("页面模板")
        compose.onNodeWithText("清除筛选").performClick()
        compose.onNodeWithText("${SolComponentRegistry.all.size} 项").assertIsDisplayed()
        compose.runOnIdle { assertEquals(0, exits) }
    }
}
