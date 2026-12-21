package com.galiais.agent.acceptance

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.galiais.agent.engine.ItemStatus
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.ThemePresetCatalog
import com.galiais.agent.ui.*
import com.galiais.agent.ui.ds.*
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AdaptiveAppearanceAcceptanceTest {
    @get:Rule val compose = mainScreenComposeRule()

    private data class Scene(
        val width: Int = 360,
        val scale: Float = 1f,
        val rtl: Boolean = false,
        val dark: Boolean = false,
        val preset: Int = -1,
    )

    /** Vary logical constraints only. No change to system font size or display density. */
    @Composable
    private fun Viewport(scene: Scene, content: @Composable () -> Unit) {
        val config = ThemePresetCatalog.PRESETS.getOrNull(scene.preset)?.config ?: ThemeConfig()
        BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding()) {
            val density = Density(constraints.maxWidth.toFloat() / scene.width, scene.scale)
            CompositionLocalProvider(
                LocalDensity provides density,
                LocalLayoutDirection provides if (scene.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                GaliaisTheme(config, dark = scene.dark, reducedMotion = true, content = content)
            }
        }
    }

    @Composable
    private fun SettingsSample() {
        Column(Modifier.fillMaxWidth().testTag("fixture").background(G.canvas).padding(SolSpacing.Md),
            verticalArrangement = Arrangement.spacedBy(SolSpacing.Sm)) {
            SolText("通知设置", SolTextRole.Heading)
            SolSettingsLink("显示通知摘要", "收到通知时显示最近一次操作", GaliaisIcons.Gear, {},
                badge = { SolBadge("开启", tone = SolTone.Success) })
            SolSettingsToggle("自动换行", "长文本在行末换行", true, {})
            SolActionStrip(wrap = true) {
                SolButton("保存", {}, leadingIcon = GaliaisIcons.Check)
                SolButton("取消", {}, variant = SolButtonVariant.Outline)
            }
            SolMeter(0.72f, label = "本月用量", valueText = "72%")
        }
    }

    private fun snapshot(tag: String, name: String) {
        val image = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
        val bytes = ByteArrayOutputStream()
        assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, bytes))
        DeviceEvidence.write("$name.png", bytes.toByteArray(), "image/png")
    }

    private fun assertReadable(label: String, scene: Scene): Int {
        val node = compose.onNodeWithText(label, useUnmergedTree = true).assertIsDisplayed()
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { action -> action(layouts) }
        val layout = layouts.single()
        val bounds = node.fetchSemanticsNode().boundsInRoot
        val lines = (0 until layout.lineCount).map { "${layout.getLineLeft(it)}..${layout.getLineRight(it)} ellipsis=${layout.isLineEllipsized(it)}" }
        val message = "$scene $label $bounds ${layout.size} paragraph=${layout.multiParagraph.width}x${layout.multiParagraph.height} " +
            "overflow=${layout.didOverflowWidth}/${layout.didOverflowHeight} lines=$lines"
        assertTrue(message, bounds.width > 0f && bounds.height > 0f)
        assertTrue(message, bounds.width + 1 >= layout.size.width && bounds.height + 1 >= layout.size.height)
        // Compose may lay out a paragraph at the full available width while the node wraps
        // its actual glyphs. Check the visible line widths, final offset and height separately.
        assertFalse(message, layout.didOverflowHeight)
        assertEquals(message, label.length, layout.getLineEnd(layout.lineCount - 1))
        for (index in 0 until layout.lineCount) {
            assertTrue(message, layout.getLineRight(index) - layout.getLineLeft(index) <= bounds.width + 1)
        }
        assertFalse(message, (0 until layout.lineCount).any { layout.isLineEllipsized(it) })
        return layout.lineCount
    }

    @Test fun presetPairsAndScaledWindowsKeepRealTextVisible() {
        val presets = ThemePresetCatalog.PRESETS
        val cases = buildList {
            for (index in presets.indices) for (dark in listOf(false, true)) add(Scene(dark = dark, preset = index))
            for (width in listOf(320, 360, 412, 600, 840)) for (scale in listOf(1f, 1.3f, 1.5f, 2f)) {
                for (rtl in listOf(false, true)) add(Scene(width, scale, rtl, dark = scale > 1.3f))
            }
        }
        var scene by mutableStateOf(cases.first())
        compose.setContent { Viewport(scene) { SettingsSample() } }
        val rows = StringBuilder("preset\tdark\twidthDp\tfontScale\tdirection\tlabels\ttotalLines\tvisiblePx\n")
        val labels = listOf("通知设置", "显示通知摘要", "收到通知时显示最近一次操作", "开启", "自动换行",
            "长文本在行末换行", "保存", "取消", "本月用量", "72%")
        for (next in cases) {
            compose.runOnUiThread { scene = next }
            val lines = labels.sumOf { assertReadable(it, next) }
            val frame = compose.onNodeWithTag("fixture").fetchSemanticsNode().boundsInRoot
            val preset = presets.getOrNull(next.preset)
            val scale = next.scale * (preset?.config?.fontScale ?: 1f)
            val direction = if (next.rtl) "rtl" else "ltr"
            rows.appendLine("${preset?.id ?: "default"}\t${next.dark}\t${next.width}\t$scale\t$direction\t${labels.size}\t$lines\t${frame.width.toInt()}x${frame.height.toInt()}")
        }
        DeviceEvidence.write("appearance-matrix.tsv", rows.toString().toByteArray(), "text/tab-separated-values")
    }

    @Test fun choicesBalanceAndKeepTheEntireTokenAtLargeText() {
        val yarn = ThemePresetCatalog.PRESETS.indexOfFirst { it.id == ThemeConfig.YARN_CAT }
        assertTrue(yarn >= 0)
        val labels = listOf("默认", "低", "中", "高", "极高", "Max", "Ultra", "persistent")
        val long = "custom-".padEnd(48, 'w')
        var scene by mutableStateOf(Scene(344, preset = yarn))
        var value by mutableStateOf<String?>("极高")
        var enabled by mutableStateOf(true)
        compose.setContent {
            Viewport(scene) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(10.dp)) {
                    AgentOptionChips(
                        "推理强度", (labels + long).map { it to it }, value, enabled = enabled, compact = true,
                        icon = GaliaisIcons.Lightbulb,
                    ) { value = it }
                }
            }
        }
        val bounds = labels.map { compose.onNodeWithText(it).assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
        assertEquals(2, bounds.map { it.top }.distinct().size)
        assertEquals(bounds[0].top, bounds[3].top, 1f)
        assertEquals(bounds[4].top, bounds[7].top, 1f)
        bounds.forEachIndexed { i, box -> assertTrue(bounds.drop(i + 1).none { it.overlaps(box) }) }
        compose.onNodeWithText("极高").assertIsSelected()
        compose.onNodeWithText("Ultra").performClick().assertIsSelected()
        compose.onNodeWithText("极高").assertIsNotSelected()
        for (next in listOf(Scene(280, 2f, rtl = true, dark = true, preset = yarn), Scene(320, 1.5f))) {
            compose.runOnIdle { scene = next }
            for (label in listOf("Max", "Ultra", "persistent", long)) {
                compose.onNodeWithText(label).performScrollTo()
                assertReadable(label, next)
            }
            compose.onNodeWithText(long).performClick().assertIsSelected()
        }
        compose.runOnIdle { enabled = false }
        compose.onNodeWithText(long).assertIsNotEnabled()
    }

    @Test fun modelMenuLoadsOnlyVisibleRowsAndRestoresSelectionInSmallViewport() {
        val options = (1..80).map { com.galiais.agent.engine.ModelOption("entry-$it", "Model $it") }
        var selected by mutableStateOf<String?>("entry-77")
        compose.setContent {
            Viewport(Scene(320, preset = ThemePresetCatalog.PRESETS.indexOfFirst { it.id == ThemeConfig.YARN_CAT })) {
                InWindowPopoverHost(Modifier.fillMaxWidth().height(320.dp)) {
                    ModelPickerRow("模型", selected, options + options.last()) { selected = it }
                }
            }
        }
        compose.onNodeWithText("Model 77").performClick()
        compose.onNodeWithText("entry-77").assertIsDisplayed().assertIsSelected()
        assertTrue(compose.onAllNodes(hasText("entry-", substring = true)).fetchSemanticsNodes().size < 20)
        compose.onNodeWithText("entry-78").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals("entry-78", selected) }
        compose.onNodeWithText("entry-77").assertDoesNotExist()
    }

    @Test fun multipleChoiceKeepsIndependentCheckStates() {
        var selected by mutableStateOf(setOf("Max"))
        compose.setContent {
            Viewport(Scene(320)) {
                SolChoiceGrid(
                    listOf("Max" to "Max", "Ultra" to "Ultra"),
                    isSelected = { it in selected }, multiple = true,
                ) { selected = if (it in selected) selected - it else selected + it }
            }
        }
        compose.onNodeWithText("Max").assertIsOn()
        compose.onNodeWithText("Ultra").assertIsOff().performClick().assertIsOn()
        compose.onNodeWithText("Max").assertIsOn().performClick().assertIsOff()
        compose.onNodeWithText("Ultra").assertIsOn()
    }

    @Test fun deliveryHintKeepsItsIconAndBothActionsReadableAtLargeText() {
        val yarn = ThemePresetCatalog.PRESETS.indexOfFirst { it.id == ThemeConfig.YARN_CAT }
        val events = mutableListOf<String>()
        var scene by mutableStateOf(Scene(width = 412))
        var queue by mutableStateOf(true)
        var steer by mutableStateOf(true)
        var showLatest by mutableStateOf(false)
        var latestClicks = 0
        compose.setContent {
            Viewport(scene) {
                ChatQueueAndSteerDock(
                    queuedSubmissions = emptyList(), isRunning = true, canSteerMode = steer,
                    canSteer = steer, canQueue = queue, onQueue = { events += "排队" }, onSteer = { events += "引导" },
                    onRecallQueued = {}, onSteerQueued = {}, onStartQueued = {}, onDeleteQueued = {}, onOpenQueueManager = {},
                    onScrollToLatest = if (showLatest) ({ latestClicks++ }) else null,
                )
            }
        }
        for (next in listOf(scene, Scene(320, 2f, preset = yarn), Scene(280, 2f, rtl = true, dark = true))) {
            compose.runOnIdle { scene = next }
            val icon = compose.onNodeWithTag("chat-delivery-icon", useUnmergedTree = true).assertIsDisplayed()
            val hint = resolveRunningDeliveryHint(canQueue = true, canSteer = true)
            assertReadable(hint, next)
            val hintBounds = compose.onNodeWithText(hint).fetchSemanticsNode().boundsInRoot
            assertFalse(icon.fetchSemanticsNode().boundsInRoot.overlaps(hintBounds))
            val buttons = listOf("排队", "引导").map { label ->
                assertEquals(1, assertReadable(label, next))
                val action = compose.onNodeWithText(label)
                action.assertIsEnabled().performClick()
                action.fetchSemanticsNode().boundsInRoot
            }
            assertFalse(buttons[0].overlaps(buttons[1]))
            assertTrue(buttons.none { it.overlaps(hintBounds) })
            if (next.width == 320) assertEquals(buttons[0].top, buttons[1].top, 1f)
            compose.runOnIdle { showLatest = true }
            val latest = compose.onNodeWithTag("scroll-to-latest").assertIsDisplayed()
            val bounds = latest.fetchSemanticsNode().boundsInRoot
            val dock = compose.onNodeWithTag("chat-queue-steer-dock").fetchSemanticsNode().boundsInRoot
            assertTrue(dock.contains(bounds.center))
            assertEquals(dock.center.x, bounds.center.x, 1f)
            icon.assertIsDisplayed()
            for (label in listOf(hint, "排队", "引导")) {
                assertReadable(label, next)
                assertFalse(bounds.overlaps(compose.onNodeWithText(label).fetchSemanticsNode().boundsInRoot))
            }
            latest.performClick()
            compose.runOnIdle { showLatest = false }
            compose.onNodeWithTag("scroll-to-latest").assertDoesNotExist()
        }
        compose.runOnIdle {
            assertEquals(3, latestClicks)
            assertEquals(List(3) { listOf("排队", "引导") }.flatten(), events)
            steer = false
        }
        compose.onNodeWithText("引导").assertDoesNotExist()
        assertReadable(resolveRunningDeliveryHint(canQueue = true, canSteer = false), scene)
        compose.runOnIdle { queue = false; steer = true }
        compose.onNodeWithText("排队").assertDoesNotExist()
        assertReadable(resolveRunningDeliveryHint(canQueue = false, canSteer = true), scene)
        compose.runOnIdle { steer = false }
        compose.onNodeWithTag("chat-queue-steer-dock").assertDoesNotExist()
    }

    @Test fun commandReportUsesCodeColorsAndOnlyAppearsAfterCompletion() {
        var compact by mutableStateOf(true)
        var expected = 0
        var item by mutableStateOf(TimelineItem.CommandRun(
            "report", "pytest", null, "FAILED tests/test_one.py::test_run\n2 passed, 1 failed, 3 skipped in 0.2s",
            null, ItemStatus.RUNNING,
        ))
        val scene = Scene(width = 320, scale = 1.5f)
        compose.setContent {
            Viewport(scene) {
                expected = G.codeHeader.toArgb()
                Column(Modifier.background(G.codeBg)) { CommandDetails(item, compact) }
            }
        }
        val card = compose.onNodeWithTag("test-build-report")
        card.assertDoesNotExist()
        compose.runOnIdle { item = item.copy(status = ItemStatus.FAILED, exitCode = 1) }
        for (inline in listOf(true, false)) {
            compose.runOnIdle { compact = inline }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("test-build-report").fetchSemanticsNodes().size == 1 }
            for (label in listOf("pytest", "通过 2", "失败 1", "跳过 3")) assertReadable(label, scene)
            val image = card.captureToImage().asAndroidBitmap()
            val pixels = IntArray(image.width * image.height)
            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            assertTrue("Report must use the code surface", pixels.count { it == expected } > pixels.size / 3)
            compose.onNodeWithText("tests/test_one.py::test_run").assertIsDisplayed()
            compose.onNodeWithText("失败用例 · 1").performClick()
            compose.onNodeWithText("tests/test_one.py::test_run").assertDoesNotExist()
            compose.onNodeWithText("失败用例 · 1").performClick()
        }
        compose.runOnIdle { item = item.copy(output = "verification 18 passed checks") }
        card.assertDoesNotExist()
    }

    @Test fun commandExpansionTracksWrappedLinesAndSurvivesStreamingOutput() {
        val command = "printf '" + "a".repeat(52) + "'"
        var scene by mutableStateOf(Scene(width = 600))
        var item by mutableStateOf(TimelineItem.CommandRun("wrapped", command, null, "", null, ItemStatus.RUNNING))
        compose.setContent {
            Viewport(scene) {
                Column(Modifier.background(G.codeBg)) { CommandDetails(item, compact = true) }
            }
        }
        compose.onNodeWithText("展开").assertDoesNotExist()
        compose.onNodeWithText("复制输出").assertDoesNotExist()
        compose.runOnIdle { scene = Scene(240, 1.5f) }
        compose.onNodeWithText("展开").assertIsDisplayed().performClick()
        compose.runOnIdle { item = item.copy(output = "updated") }
        compose.onNodeWithText("updated").assertIsDisplayed()
        compose.onNodeWithText("收起").assertIsDisplayed().performClick()
        for (label in listOf("展开", "复制命令", "复制输出")) assertEquals(1, assertReadable(label, scene))
        compose.runOnIdle { scene = Scene(600) }
        compose.onNodeWithText("展开").assertDoesNotExist()
        compose.onNodeWithText("收起").assertDoesNotExist()
    }

    @Test fun bothCommandCardsCopyTheFullPayloadEvenWhenThePreviewIsBounded() {
        val command = (1..7).joinToString("\r\n") { "echo $it" }
        val output = "prefix-" + ("x".repeat(100) + "\n").repeat(200) + "-end"
        val item = TimelineItem.CommandRun("seven", command, null, output, 0, ItemStatus.COMPLETED)
        val writes = mutableListOf<String>()
        var compact by mutableStateOf(true)
        val scene = Scene(320, 1.5f)
        compose.setContent {
            Viewport(scene) {
                val original = LocalClipboard.current
                val clipboard = remember(original) {
                    object : Clipboard by original {
                        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                            writes += requireNotNull(clipEntry).clipData.getItemAt(0).text.toString()
                        }
                    }
                }
                CompositionLocalProvider(LocalClipboard provides clipboard) {
                    Column(Modifier.background(G.codeBg)) {
                        if (compact) CommandDetails(item, compact = true)
                        else TimelineItemView(item, onOpenConversation = {})
                    }
                }
            }
        }
        for (inline in listOf(true, false)) {
            compose.runOnIdle { compact = inline }
            if (!inline) compose.onNodeWithText("echo 1", substring = true).performClick()
            val limit = if (inline) 12_000 else 20_000
            compose.onNodeWithText("仅显示末尾 $limit 个字符，复制可获取全部输出").assertIsDisplayed()
            for (label in listOf("展开 7 行", "复制命令", "复制输出")) assertEquals(1, assertReadable(label, scene))
            compose.onNodeWithText("展开 7 行").performClick()
            compose.onNodeWithText("收起").assertIsDisplayed().performClick()
            compose.onNodeWithText("复制命令").performClick()
            compose.onNodeWithText("复制输出").performClick()
            compose.runOnIdle {
                assertEquals(listOf(command, output), writes)
                writes.clear()
            }
        }
    }

    @Test fun catalogSwitchesColumnsAndLinearizesAtLargeText() {
        var scene by mutableStateOf(Scene())
        compose.setContent { Viewport(scene) { SolComponentGallery(ThemeConfig(), {}) } }
        for ((next, columns) in listOf(Scene(320) to 1, Scene(600) to 2, Scene(840) to 3,
            Scene(840, 1.3f) to 2, Scene(840, 2f) to 1)) {
            compose.runOnUiThread { scene = next }
            val entries = SolComponentRegistry.all.take(columns + 1).map {
                compose.onNodeWithText(it.title, useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            }
            assertEquals(next.toString(), columns, entries.take(columns).map { it.left }.distinct().size)
            assertTrue(next.toString(), entries.last().top > entries.first().top)
            assertEquals(entries.first().left, entries.last().left, 1f)
            if (next.width == 840 && next.scale == 1f) snapshot("component-catalog", "wide-catalog")
        }
    }

    @Test fun catalogRowsKeepTheirActionAndScrollPositionInBothDirections() {
        var scene by mutableStateOf(Scene())
        compose.setContent { Viewport(scene) { SolComponentGallery(ThemeConfig(), {}) } }
        val entries = SolComponentRegistry.all
        for ((next, index) in listOf(Scene() to 31, Scene(320, 1.3f, rtl = true, dark = true) to 54)) {
            compose.runOnUiThread { scene = next }
            val list = compose.onNodeWithTag("component-catalog")
            list.performScrollToIndex(index)
            val entry = entries[index]
            val label = "${entry.layer.shortCode} · ${entry.category.label}"
            val row = compose.onNode(hasText(entry.title) and hasText(entry.summary) and hasText(label) and hasClickAction())
            row.assertIsDisplayed()
            val before = row.fetchSemanticsNode().boundsInRoot
            row.performTouchInput {
                val inset = 8.dp.toPx()
                click(Offset(if (next.rtl) inset else width - inset, centerY))
            }
            compose.onNodeWithText("重置预览").assertIsDisplayed()
            compose.onNodeWithText(entry.id).performScrollTo().assertIsDisplayed()
            compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
            row.assertIsDisplayed()
            assertEquals(before.top, row.fetchSemanticsNode().boundsInRoot.top, 1f)
            list.performScrollToIndex(entries.lastIndex)
            compose.onNode(hasText(entries.last().title) and hasClickAction()).assertIsDisplayed()
            list.performScrollToIndex(0)
            compose.onNode(hasText(entries.first().title) and hasClickAction()).assertIsDisplayed()
        }
    }

    @Test fun captureStableLightDarkLargeAndRtlReferences() {
        var scene by mutableStateOf(Scene())
        compose.setContent { Viewport(scene) { SettingsSample() } }
        for ((name, next) in listOf("light" to Scene(), "dark" to Scene(dark = true),
            "large" to Scene(320, 2f, dark = true), "rtl" to Scene(412, 1.3f, rtl = true))) {
            compose.runOnUiThread { scene = next }
            assertReadable("保存", next)
            snapshot("fixture", "reference-$name")
        }
    }
}
