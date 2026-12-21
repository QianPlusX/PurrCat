package com.galiais.agent.acceptance

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.BackEventCompat
import androidx.activity.BackEventCompat.Companion.EDGE_LEFT
import androidx.activity.BackEventCompat.Companion.EDGE_RIGHT
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.ui.*
import com.galiais.agent.ui.ds.rememberTabIndicator
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MotionAcceptanceTest {
    @get:Rule val compose = mainScreenComposeRule()

    private fun show(
        direction: LayoutDirection = LayoutDirection.Ltr,
        reduced: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            GaliaisTheme(dark = false, reducedMotion = reduced) {
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    Box(Modifier.fillMaxSize().testTag("root")) { content() }
                }
            }
        }
        compose.waitForIdle()
    }

    private fun dispatch(action: androidx.activity.OnBackPressedDispatcher.() -> Unit) {
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.action() }
        compose.waitForIdle()
    }

    private fun start(edge: Int) = dispatch {
        dispatchOnBackStarted(BackEventCompat(if (edge == EDGE_LEFT) 1f else 1000f, 500f, 0f, edge))
    }

    private fun move(edge: Int, fraction: Float) = dispatch {
        val x = if (edge == EDGE_LEFT) fraction else 1f - fraction
        dispatchOnBackProgressed(BackEventCompat(x * 1000, 500f, fraction, edge))
    }

    private fun cancel() = dispatch { dispatchOnBackCancelled() }
    private fun commit() = dispatch { onBackPressed() }

    private fun image() = compose.onNodeWithTag("root").captureToImage().asAndroidBitmap()

    private fun save(name: String) {
        val bytes = ByteArrayOutputStream()
        image().compress(Bitmap.CompressFormat.PNG, 100, bytes)
        DeviceEvidence.write("$name.png", bytes.toByteArray(), "image/png")
    }

    // Measure actual pixels across the page seam, including the direction after reversing a drag.
    private fun checkFrame(edge: Int, expected: Float) {
        val bitmap = image()
        val width = bitmap.width
        val line = IntArray(width)
        bitmap.getPixels(line, 0, width, 0, bitmap.height / 2, width, 1)
        if (edge == EDGE_RIGHT) line.reverse()
        val revealed = line.takeWhile { android.graphics.Color.blue(it) > 180 }.size
        val actual = revealed.toFloat() / width
        assertEquals("edge=$edge, first=${line.first().toUInt().toString(16)}, last=${line.last().toUInt().toString(16)}", expected, actual, 0.035f)
        assertTrue("Uncovered or displaced page at $edge, $expected", line.drop(revealed + 2).all { android.graphics.Color.red(it) > 220 })
    }

    @Composable private fun Page(home: Boolean, onClick: () -> Unit = {}) {
        Box(Modifier.fillMaxSize().background(if (home) Color.Blue else Color.Red)
            .testTag(if (home) "home" else "detail").clickable { onClick() })
    }

    private fun navigation(direction: LayoutDirection, reduced: Boolean = false): NavHostController {
        lateinit var nav: NavHostController
        show(direction, reduced) {
            nav = rememberNavController()
            SolNavHost(nav, "home", Modifier.fillMaxSize()) {
                composable("home") { Page(true) }
                composable("detail") { Page(false) }
            }
        }
        compose.runOnIdle { nav.navigate("detail") }
        compose.onNodeWithTag("detail").assertIsDisplayed()
        return nav
    }

    private fun verifyRoutes(direction: LayoutDirection) {
        val nav = navigation(direction)
        for (edge in listOf(EDGE_RIGHT, EDGE_LEFT)) {
            start(edge)
            for (fraction in listOf(0.23f, 0.66f, 0.37f)) {
                move(edge, fraction)
                checkFrame(edge, fraction)
                compose.runOnIdle { assertEquals("detail", nav.currentDestination?.route) }
            }
            cancel()
            checkFrame(edge, 0f)
            compose.runOnIdle { assertEquals("detail", nav.currentDestination?.route) }
        }
        start(EDGE_RIGHT)
        move(EDGE_RIGHT, 0.42f)
        commit()
        checkFrame(EDGE_RIGHT, 1f)
        compose.runOnIdle { assertEquals("home", nav.currentDestination?.route); nav.navigate("detail") }
        compose.waitForIdle()
        commit()
        compose.runOnIdle { assertEquals("home", nav.currentDestination?.route) }
        checkFrame(EDGE_LEFT, 1f)
    }

    @Test fun routesFollowBothPhysicalEdgesAndCanReverse() = verifyRoutes(LayoutDirection.Ltr)

    @Test fun releasingAnEdgeSwipeFinishesTowardTheSameSide() {
        val nav = navigation(LayoutDirection.Ltr)
        val systemInput = InstrumentationRegistry.getArguments().getString("systemEdgeInput") == "true"
        for (edge in listOf(EDGE_LEFT, EDGE_RIGHT)) {
            if (systemInput) {
                swipeFromSystemEdge(edge)
            } else {
                start(edge)
                move(edge, 0.39f)
                checkFrame(edge, 0.39f)
                compose.mainClock.autoAdvance = false
                commit()
                compose.mainClock.advanceTimeBy(80)
                val frame = image()
                val x = if (edge == EDGE_LEFT) frame.width / 5 else frame.width * 4 / 5
                assertTrue(android.graphics.Color.blue(frame.getPixel(x, frame.height / 2)) > 180)
                compose.mainClock.autoAdvance = true
            }
            compose.waitForIdle()
            checkFrame(edge, 1f)
            compose.runOnIdle {
                assertEquals("home", nav.currentDestination?.route)
                if (edge == EDGE_LEFT) nav.navigate("detail")
            }
            compose.waitForIdle()
        }
    }

    // Opt in only on an unlocked gesture-navigation device running the isolated test activity.
    private fun swipeFromSystemEdge(edge: Int) {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val view = compose.activity.window.decorView
        check(compose.activity.packageName == "com.galiais.agent.acceptance")
        compose.waitUntil(3_000) { view.hasWindowFocus() }
        val down = SystemClock.uptimeMillis()
        fun touch(action: Int, fraction: Float) {
            val offset = 1f + fraction * view.width
            val x = if (edge == EDGE_LEFT) offset else view.width - offset
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, view.height * 0.55f, 0)
            try {
                event.source = InputDevice.SOURCE_TOUCHSCREEN
                check(automation.injectInputEvent(event, true))
            } finally {
                event.recycle()
            }
        }
        touch(MotionEvent.ACTION_DOWN, 0f)
        val frame: Bitmap
        try {
            for (step in 1..16) {
                SystemClock.sleep(12)
                touch(MotionEvent.ACTION_MOVE, step * 0.018f)
            }
            SystemClock.sleep(100)
            frame = image()
        } finally {
            touch(MotionEvent.ACTION_UP, 0.288f)
        }
        compose.waitForIdle()
        val start = if (edge == EDGE_LEFT) 0 else frame.width - 1
        val end = frame.width - 1 - start
        val row = frame.height / 3
        val first = frame.getPixel(start, row)
        val last = frame.getPixel(end, row)
        assertTrue("No preview at edge $edge: $first, $last", android.graphics.Color.blue(first) > 180)
        assertTrue("Wrong direction at edge $edge: $first, $last", android.graphics.Color.red(last) > 220)
    }

    @Test fun rtlDoesNotMirrorPhysicalBackGestures() = verifyRoutes(LayoutDirection.Rtl)

    @Test fun quickRightEdgeFlickStillExitsLeftBeforeTheFirstPreviewFrame() {
        val nav = navigation(LayoutDirection.Ltr)
        compose.mainClock.autoAdvance = false
        dispatch {
            dispatchOnBackStarted(BackEventCompat(1000f, 500f, 0f, EDGE_RIGHT))
            dispatchOnBackProgressed(BackEventCompat(750f, 500f, 0.25f, EDGE_RIGHT))
            onBackPressed()
        }
        compose.mainClock.advanceTimeBy(112)
        val frame = image()
        val first = frame.getPixel(2, frame.height / 2)
        val last = frame.getPixel(frame.width - 3, frame.height / 2)
        assertTrue("Quick flick went the wrong way: $first, $last",
            android.graphics.Color.red(first) > 220 && android.graphics.Color.blue(last) > 180)
        compose.mainClock.autoAdvance = true
        compose.runOnIdle { assertEquals("home", nav.currentDestination?.route) }
    }

    @Test fun cancelledRightSwipeDoesNotSetTheDirectionOfTheNextBackButton() {
        val nav = navigation(LayoutDirection.Ltr)
        start(EDGE_RIGHT)
        move(EDGE_RIGHT, 0.48f)
        cancel()
        checkFrame(EDGE_RIGHT, 0f)
        compose.mainClock.autoAdvance = false
        commit()
        compose.mainClock.advanceTimeBy(96)
        val frame = image()
        val first = frame.getPixel(2, frame.height / 2)
        val last = frame.getPixel(frame.width - 3, frame.height / 2)
        assertTrue("Cancelled edge leaked into button return: $first, $last",
            android.graphics.Color.blue(first) > 180 && android.graphics.Color.red(last) > 220)
        compose.mainClock.autoAdvance = true
        compose.runOnIdle { assertEquals("home", nav.currentDestination?.route) }
    }

    @Test fun reducedMotionHoldsTheCurrentPageUntilCommit() {
        val nav = navigation(LayoutDirection.Ltr, reduced = true)
        start(EDGE_LEFT)
        move(EDGE_LEFT, 0.67f)
        checkFrame(EDGE_LEFT, 0f)
        cancel()
        checkFrame(EDGE_LEFT, 0f)
        start(EDGE_RIGHT)
        move(EDGE_RIGHT, 0.65f)
        commit()
        checkFrame(EDGE_RIGHT, 1f)
        compose.runOnIdle { assertEquals("home", nav.currentDestination?.route) }
    }

    @Test fun homePreviewCannotConsumeTouchesOrCommitBeforeRelease() {
        var selected by mutableIntStateOf(0)
        var commits = 0
        var clicks = 0
        show {
            KeepAliveTabHost(selected, 3, Modifier.fillMaxSize(), onBackToHome = { selected = 0; commits++ }) {
                Page(it == 0) { clicks++ }
            }
        }
        compose.runOnIdle { selected = 2 }
        compose.onNodeWithTag("detail").assertIsDisplayed()
        for (edge in listOf(EDGE_RIGHT, EDGE_LEFT)) {
            start(edge)
            move(edge, 0.61f)
            checkFrame(edge, 0.61f)
            compose.onNodeWithTag("root").performTouchInput { click() }
            move(edge, 0.28f)
            checkFrame(edge, 0.28f)
            cancel()
            checkFrame(edge, 0f)
            compose.runOnIdle { assertEquals(2, selected); assertEquals(0, commits); assertEquals(0, clicks) }
        }
        start(EDGE_RIGHT)
        move(EDGE_RIGHT, 0.52f)
        commit()
        checkFrame(EDGE_RIGHT, 1f)
        compose.runOnIdle { assertEquals(0, selected); assertEquals(1, commits) }
    }

    @Test fun directoryPreviewLeavesHistoryAloneAndRespectsSearchAndHiddenTabs() {
        val app = compose.activity.application as GaliaisApplication
        val fm = app.fileManager
        val original = fm.activeTab.id
        val root = File(app.getExternalFilesDir(null), "back-test-${System.nanoTime()}")
        val folder = File(root, "subfolder")
        check(folder.mkdirs())
        val sample = File(folder, "inside.txt").apply { writeText("preview") }
        File(root, "outside.txt").writeText("parent")
        fm.openTab(FileScope.ANDROID_STORAGE, folder.path)
        val initial = fm.activeTab
        var tab by mutableIntStateOf(1)
        try {
            show {
                KeepAliveTabHost(tab, 3, Modifier.fillMaxSize(), onBackToHome = { tab = 0 }) { index ->
                    if (index == 1) {
                        FilesScreen(app, Modifier.systemBarsPadding(), onUseDirectory = {}, onReferenceFile = { _, _ -> })
                    } else Page(index == 0)
                }
            }
            fun awaitEntry(name: String) {
                compose.waitUntil(8_000) { compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(name).assertIsDisplayed()
            }
            awaitEntry(sample.name)
            compose.onNodeWithContentDescription("搜索文件").performClick()
            compose.onNodeWithContentDescription("关闭搜索").assertIsDisplayed()
            commit()
            compose.onNodeWithContentDescription("搜索文件").assertIsDisplayed()
            assertEquals(initial, fm.activeTab)
            start(EDGE_RIGHT)
            move(EDGE_RIGHT, 0.45f)
            assertEquals(initial, fm.activeTab)
            cancel()
            awaitEntry(sample.name)
            assertEquals(initial, fm.activeTab)
            start(EDGE_LEFT)
            move(EDGE_LEFT, 0.54f)
            commit()
            awaitEntry("outside.txt")
            assertEquals(root.path, fm.activeTab.path)
            assertTrue(fm.activeTab.backStack.isEmpty())
            compose.onNodeWithText(folder.name).performClick()
            awaitEntry(sample.name)
            val history = fm.activeTab
            assertEquals(1, history.backStack.size)
            compose.runOnIdle { tab = 2 }
            compose.onNodeWithTag("detail").assertIsDisplayed()
            commit()
            compose.onNodeWithTag("home").assertIsDisplayed()
            assertEquals(history, fm.activeTab)
            compose.runOnIdle { tab = 1 }
            awaitEntry(sample.name)
            start(EDGE_RIGHT)
            move(EDGE_RIGHT, 0.55f)
            commit()
            awaitEntry("outside.txt")
            assertEquals(root.path, fm.activeTab.path)
        } finally {
            fm.selectTab(original)
            fm.closeTab(initial.id)
            root.deleteRecursively()
        }
    }

    @Test fun galleryKeepsDetailPreviewAndFilterThroughBothEdges() {
        val app = compose.activity.application as GaliaisApplication
        show { ThemeSettingsScreen(app, remember { SnackbarHostState() }, onBack = {}) }
        compose.onNodeWithText("组件库").assertIsDisplayed().performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("SolButton")
        compose.onNodeWithText("按钮").performClick()
        compose.onNodeWithText("深色").performClick().assertIsOn()
        for (edge in listOf(EDGE_LEFT, EDGE_RIGHT)) {
            start(edge)
            move(edge, 0.44f)
            save(if (edge == EDGE_LEFT) "from-left" else "from-right")
            cancel()
            compose.onNodeWithText("深色").assertIsOn()
        }
        start(EDGE_RIGHT)
        move(EDGE_RIGHT, 0.56f)
        commit()
        compose.onNodeWithText("按钮").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertTextContains("SolButton")
        start(EDGE_LEFT)
        move(EDGE_LEFT, 0.46f)
        save("gallery-to-theme")
        cancel()
        compose.onNode(hasSetTextAction()).assertTextContains("SolButton")
        start(EDGE_LEFT)
        move(EDGE_LEFT, 0.51f)
        commit()
        compose.onNodeWithText("收藏方案").assertExists()
    }

    @Test fun everyBottomBarKeepsTheSelectedHighlightUnderTheRtlLabel() {
        val styles = listOf("floating_glass", "hardware_slots", "editorial_bar", "tonal_bar", "split_fab")
        var style by mutableStateOf(styles.first())
        var tab by mutableIntStateOf(0)
        compose.setContent {
            GaliaisTheme(ThemeConfig(navBarStyle = style), dark = false, reducedMotion = false) {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                    Box(Modifier.fillMaxWidth().background(G.canvas).testTag("bar")) {
                        GaliaisBottomBar(tab, { tab = it }, previewOnly = true)
                    }
                }
            }
        }
        for (name in styles) {
            compose.runOnIdle { style = name; tab = 0 }
            val home = compose.onNodeWithText("会话").assertIsSelected()
            val bounds = home.fetchSemanticsNode().boundsInRoot
            val before = compose.onNodeWithTag("bar").captureToImage().asAndroidBitmap()
            assertTrue("$name RTL", bounds.center.x > before.width / 2)
            compose.onNodeWithText("文件").performTouchInput { click() }.assertIsSelected()
            home.assertIsNotSelected()
            val after = compose.onNodeWithTag("bar").captureToImage().asAndroidBitmap()
            var changed = 0
            for (y in 0 until before.height) for (x in bounds.left.toInt() until bounds.right.toInt()) {
                if (before.getPixel(x, y) != after.getPixel(x, y)) changed++
            }
            assertTrue("$name highlight absent", changed > bounds.width * bounds.height * 0.08f)
        }
    }

    @Test fun bothTabHostsRenderIntermediateFramesAndReducedMotionSettlesDirectly() {
        var selected by mutableIntStateOf(0)
        var reduced by mutableStateOf(false)
        compose.setContent {
            GaliaisTheme(dark = false, reducedMotion = reduced) {
                Column(Modifier.fillMaxSize().background(Color.Black)) {
                    KeepAliveTabHost(selected, 4, Modifier.weight(1f).fillMaxWidth().testTag("retained")) {
                        Page(it == 0)
                    }
                    AnimatedTabContent(selected, Modifier.weight(1f).fillMaxWidth().testTag("form")) {
                        Page(it == 0)
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        fun frames(check: (Int) -> Unit) {
            for (tag in listOf("retained", "form")) {
                val frame = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
                check(frame.getPixel(frame.width / 2, frame.height / 2))
            }
        }
        frames { assertEquals(android.graphics.Color.BLUE, it) }
        compose.runOnUiThread { selected = 3 }
        compose.mainClock.advanceTimeBy(96)
        frames {
            assertTrue("No incoming content", android.graphics.Color.red(it) > 15)
            assertTrue("No outgoing content", android.graphics.Color.blue(it) > 15)
        }
        compose.mainClock.advanceTimeBy(200)
        frames { assertEquals(android.graphics.Color.RED, it) }
        compose.runOnUiThread { reduced = true; selected = 0 }
        compose.mainClock.advanceTimeByFrame()
        frames { assertEquals(android.graphics.Color.BLUE, it) }
        compose.mainClock.autoAdvance = true
    }

    @Test fun rapidTabSelectionPutsOnlyTheFinalPageOnScreenAndRetainsScroll() {
        val options = listOf(0 to "会话", 1 to "项目", 2 to "文件", 3 to "设置")
        var active by mutableIntStateOf(0)
        var selections = 0
        var taps = 0
        show {
            Column(Modifier.fillMaxSize().systemBarsPadding()) {
                SegmentedPillBar(options, active, { active = it; selections++ })
                KeepAliveTabHost(active, 4, Modifier.weight(1f)) { page ->
                    var count by remember { mutableIntStateOf(0) }
                    val scroll = rememberScrollState()
                    Column(Modifier.fillMaxSize().testTag("list$page").verticalScroll(scroll)) {
                        repeat(40) { row ->
                            Box(Modifier.fillMaxWidth().height(52.dp).testTag("page$page:$row:$count")
                                .clickable { count++; taps += page + 1 })
                        }
                    }
                }
            }
        }
        compose.onNodeWithTag("page0:26:0").performScrollTo().performTouchInput { click() }
        val row = compose.onNodeWithTag("page0:26:1")
        val top = row.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
        compose.mainClock.autoAdvance = false
        for (index in listOf(1, 3, 3, 2, 1, 0)) {
            compose.onNodeWithText(options[index].second).performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("list$index").assertExists()
            for (other in options.indices - index) compose.onNodeWithTag("list$other").assertIsNotDisplayed()
        }
        compose.mainClock.autoAdvance = true
        assertEquals(top, row.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        compose.runOnIdle { assertEquals(1, taps); assertEquals(5, selections) }
    }

    @Test fun adjacentAndDistantIndicatorsMoveAndSettleWithoutOvershoot() {
        var active by mutableIntStateOf(0)
        var reduced by mutableStateOf(false)
        lateinit var position: State<Float>
        show { position = rememberTabIndicator(active, 4, reduced) }
        compose.mainClock.autoAdvance = false
        fun select(next: Int) {
            compose.runOnUiThread { active = next }
            compose.mainClock.advanceTimeByFrame()
        }
        select(1)
        compose.mainClock.advanceTimeBy(64)
        val halfway = position.value
        assertTrue("position=$halfway", halfway > 0f && halfway < 1f)
        select(0)
        compose.mainClock.advanceTimeBy(64)
        assertTrue(position.value in 0f..halfway)
        select(3)
        compose.mainClock.advanceTimeBy(64)
        assertTrue(position.value > 0f && position.value < 3f)
        compose.mainClock.advanceTimeBy(210)
        assertEquals(3f, position.value, 0f)
        select(2)
        compose.mainClock.advanceTimeBy(180)
        assertEquals(2f, position.value, 0f)
        compose.runOnUiThread { reduced = true }
        select(1)
        assertEquals(1f, position.value, 0f)
        compose.mainClock.autoAdvance = true
    }

    @Test fun scrollableTabBarLeavesVisibleLabelsStillAndRevealsClippedOnesInBothDirections() {
        val options = (0..10).map { it to "标签$it" }
        var active by mutableIntStateOf(0)
        var layout by mutableStateOf(LayoutDirection.Ltr)
        show {
            CompositionLocalProvider(LocalLayoutDirection provides layout) {
                Box(Modifier.systemBarsPadding().width(264.dp).testTag("strip")) {
                    GaliaisScrollableTabBar(options, active, { active = it })
                }
            }
        }
        fun item(id: Int) = compose.onNodeWithText(options[id].second)
        fun bounds(id: Int) = item(id).fetchSemanticsNode().boundsInRoot
        val strip = compose.onNodeWithTag("strip").fetchSemanticsNode().boundsInRoot
        for (direction in LayoutDirection.entries) {
            compose.runOnIdle { active = 0; layout = direction }
            val before = bounds(0)
            item(1).assertIsDisplayed().performClick().assertIsSelected()
            assertEquals(before, bounds(0))
            compose.runOnIdle { active = 8 }
            item(8).assertIsDisplayed().assertIsSelected()
            val rect = bounds(8)
            assertEquals(before.width, rect.width, 2f)
            assertTrue(if (direction == LayoutDirection.Ltr) rect.left > strip.center.x else rect.right < strip.center.x)
            val neighbor = bounds(7)
            item(7).performClick().assertIsSelected()
            assertEquals(neighbor, bounds(7))
            compose.runOnIdle { active = 0 }
            item(0).assertIsDisplayed().assertIsSelected()
        }
    }
}
