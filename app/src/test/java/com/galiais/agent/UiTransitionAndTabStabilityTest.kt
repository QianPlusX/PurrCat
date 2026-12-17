package com.galiais.agent

import androidx.compose.ui.unit.LayoutDirection
import androidx.navigationevent.NavigationEvent
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.engine.fs.FileTab
import com.galiais.agent.ui.ModalWindowStack
import com.galiais.agent.ui.TabChange
import com.galiais.agent.ui.backDirection
import com.galiais.agent.ui.ds.computeSlidingIndicatorBoundsPx
import com.galiais.agent.ui.ds.slideTabIndicator
import com.galiais.agent.ui.ds.tabRevealOffset
import com.galiais.agent.ui.ds.tabSlotLeft
import com.galiais.agent.ui.tabDirection
import com.galiais.agent.ui.tabPosition
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiTransitionAndTabStabilityTest {

    private fun uiFile(relativePath: String): String {
        val candidates = listOf(
            File("src/main/java/com/galiais/agent/ui/$relativePath"),
            File("app/src/main/java/com/galiais/agent/ui/$relativePath"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate ui/$relativePath from ${File(".").absolutePath}")
        return file.readText()
    }

    @Test
    fun slidingIndicatorBoundsAreContinuousClampedAndProportional() {
        // Basic 4-slot layout with gap
        val (left0, width0) = computeSlidingIndicatorBoundsPx(
            containerWidthPx = 406f,
            slotCount = 4,
            gapPx = 2f,
            animatedIndex = 0f,
        )
        assertEquals(0f, left0, 1e-3f)
        assertEquals(100f, width0, 1e-3f)

        val (leftMid, widthMid) = computeSlidingIndicatorBoundsPx(
            containerWidthPx = 406f,
            slotCount = 4,
            gapPx = 2f,
            animatedIndex = 1.5f,
        )
        assertEquals(153f, leftMid, 1e-3f) // 1.5 * (100 + 2)
        assertEquals(100f, widthMid, 1e-3f)

        val (leftLast, widthLast) = computeSlidingIndicatorBoundsPx(
            containerWidthPx = 406f,
            slotCount = 4,
            gapPx = 2f,
            animatedIndex = 3f,
        )
        assertEquals(306f, leftLast, 1e-3f)
        assertEquals(100f, widthLast, 1e-3f)

        // Clamping out-of-range indices
        val (clampedNegLeft, _) = computeSlidingIndicatorBoundsPx(406f, 4, 2f, -2f)
        val (clampedHighLeft, _) = computeSlidingIndicatorBoundsPx(406f, 4, 2f, 99f)
        assertEquals(0f, clampedNegLeft, 1e-3f)
        assertEquals(306f, clampedHighLeft, 1e-3f)

        // Zero-width / invalid slot count safety
        val (zeroLeft, zeroWidth) = computeSlidingIndicatorBoundsPx(0f, 4, 2f, 2f)
        assertEquals(0f, zeroLeft, 1e-3f)
        assertEquals(0f, zeroWidth, 1e-3f)
    }

    @Test
    fun indicatorMovesAcrossAdjacentAndDistantTabsAndCanReverse() {
        assertFalse(slideTabIndicator(2f, 2, false))
        assertFalse(slideTabIndicator(-1f, 0, false))
        assertFalse(slideTabIndicator(1f, -1, false))
        assertTrue(slideTabIndicator(0f, 1, false))
        assertTrue(slideTabIndicator(2f, 1, false))
        assertTrue(slideTabIndicator(0.45f, 0, false))
        assertTrue(slideTabIndicator(0.45f, 2, false))
        assertTrue(slideTabIndicator(0f, 3, false))
        assertFalse(slideTabIndicator(1f, 2, true))
    }

    @Test
    fun tabOrderFollowsTheVisualStripIncludingRtl() {
        val order = listOf("code", "settings", "plan")
        assertEquals(2, tabPosition("plan", order))
        assertEquals(0, tabPosition(false, null))
        assertEquals(1, tabPosition(true, null))
        assertEquals(3, tabPosition(3, null))
        assertEquals(FileScope.HOST_ROOT.ordinal, tabPosition(FileScope.HOST_ROOT, null))
        assertEquals(1, tabDirection(0, 3, LayoutDirection.Ltr))
        assertEquals(-1, tabDirection(3, 0, LayoutDirection.Ltr))
        assertEquals(-1, tabDirection(0, 3, LayoutDirection.Rtl))
        assertEquals(1, tabDirection(3, 0, LayoutDirection.Rtl))
    }

    @Test
    fun tabBodiesBothMoveAndPassThroughVisibleIntermediateFrames() = runBlocking {
        for (direction in listOf(1, -1)) {
            val change = TabChange("first", direction)
            var last = 0f
            var blendedFrames = 0
            for (frame in 0..21) {
                change.progress.snapTo(frame / 21f)
                val opacity = change.incomingAlpha
                assertTrue(opacity in last..1f)
                assertEquals(1f, opacity + change.outgoingAlpha, 0.0001f)
                if (opacity > 0.05f && opacity < 0.95f) {
                    assertTrue(change.incomingOffset * direction > 0f)
                    assertTrue(change.outgoingOffset * direction < 0f)
                    blendedFrames++
                }
                if (frame == 0) assertEquals(0f, opacity, 0f)
                last = opacity
            }
            assertTrue(blendedFrames >= 8)
            assertEquals(1f, last, 0f)
            assertEquals(0f, change.incomingOffset, 0f)
        }
    }

    @Test
    fun rapidReversalStartsAtBothExistingLayerPositionsAndOpacities() = runBlocking {
        val change = TabChange("first", 1)
        for (progress in listOf(0f, 0.2f, 0.38f, 0.6f, 0.9f)) {
            change.progress.snapTo(progress)
            val reverse = change.redirect("second", "first", -1)
            assertEquals("second", reverse.outgoing)
            assertEquals(change.outgoingOffset, reverse.incomingOffset, 0.0001f)
            assertEquals(change.incomingOffset, reverse.outgoingOffset, 0.0001f)
            assertEquals(change.incomingAlpha, reverse.outgoingAlpha, 0.0001f)
            assertEquals(change.outgoingAlpha, reverse.incomingAlpha, 0.0001f)
            assertTrue(reverse.outgoingOnTop)
            val third = change.redirect("second", "third", 1)
            assertEquals(if (change.incomingAlpha < 0.5f) "first" else "second", third.outgoing)
        }
    }

    @Test
    fun motionPrimitivesUseWellDampedSpringAndStableGraphicsLayer() {
        val motion = uiFile("Motion.kt")
        assertFalse(
            "BouncyPressSpring must not use severely under-damped 0.5f / 10_000f spring",
            motion.contains("dampingRatio = 0.5f"),
        )
        assertTrue(
            "bouncyPressScale must keep graphicsLayer node attached across enabled state toggles",
            motion.contains("scaleState.value"),
        )

        val solPrimitives = uiFile("ds/SolPrimitives.kt")
        assertTrue(
            "SolPrimitives must provide draw-phase solAnimatedSurface modifier",
            solPrimitives.contains("fun Modifier.solAnimatedSurface("),
        )
        assertTrue(
            "solPressScale must read scaleState.value inside graphicsLayer draw block",
            solPrimitives.contains("scaleState.value"),
        )
    }

    @Test
    fun segmentedBarsAndBottomNavAvoidBoxWithConstraintsIndicatorFlyIn() {
        val components = uiFile("Components.kt")
        val segStart = components.indexOf("fun <T> SegmentedPillBar(")
        val segEnd = components.indexOf("fun <T> GaliaisScrollableTabBar(", segStart)
        assertTrue("SegmentedPillBar block not found", segStart >= 0 && segEnd > segStart)
        val segBlock = components.substring(segStart, segEnd)
        assertFalse(
            "SegmentedPillBar must not use BoxWithConstraints indicator subcomposition",
            segBlock.contains("BoxWithConstraints"),
        )
        assertTrue(
            "SegmentedPillBar must draw sliding indicator via drawBehind + computeSlidingIndicatorBoundsPx",
            segBlock.contains("computeSlidingIndicatorBoundsPx") && segBlock.contains("drawBehind"),
        )

        val galiaisApp = uiFile("GaliaisApp.kt")
        val barStart = galiaisApp.indexOf("fun GaliaisBottomBar(")
        val barEnd = galiaisApp.indexOf("private fun FloatingDockTrack(", barStart)
        assertTrue("GaliaisBottomBar block not found", barStart >= 0 && barEnd > barStart)
        val bottomBarSection = galiaisApp.substring(barStart)
        assertFalse(
            "GaliaisBottomBar and FloatingDockTrack must not use BoxWithConstraints for sliding indicator",
            bottomBarSection.contains("BoxWithConstraints"),
        )
        assertTrue(
            "GaliaisBottomBar must use computeSlidingIndicatorBoundsPx",
            bottomBarSection.contains("computeSlidingIndicatorBoundsPx"),
        )
    }

    @Test
    fun keepAliveTabHostAndCoreScreensPreventTabFlickerAndTeardown() {
        val uiPrimitives = uiFile("UiPrimitives.kt")
        assertTrue(uiPrimitives.contains("RetainedTabs(active"))
        assertTrue(uiPrimitives.contains("rememberTabChange(targetState"))
        assertTrue(uiPrimitives.contains("rememberTabChange(activeTab"))
        assertFalse(uiPrimitives.contains("computeKeepAliveSharedAxisFrame"))
        val nav = uiFile("NavigationMotion.kt")
        assertTrue(nav.contains("key(page)") && nav.contains("front.place(0, 0)"))

        val usageScreen = uiFile("UsageScreen.kt")
        assertFalse(
            "UsageScreen must not destroy LazyColumn with key(mainTab)",
            usageScreen.contains("key(mainTab)"),
        )
        assertTrue(
            "UsageScreen must isolate per-tab results and keep tabs alive in KeepAliveTabHost",
            usageScreen.contains("val tabResults = remember") && usageScreen.contains("KeepAliveTabHost("),
        )

        val sshScreen = uiFile("SshScreen.kt")
        assertTrue(
            "SshScreen must host its 4 sections in KeepAliveTabHost",
            sshScreen.contains("KeepAliveTabHost(") && sshScreen.contains("activeTab = section"),
        )

        val themeSettings = uiFile("ThemeSettingsScreen.kt")
        val themeHostIdx = themeSettings.indexOf("KeepAliveTabHost(")
        val themeScrollIdx = themeSettings.indexOf("val tabScrollState = rememberScrollState()")
        assertTrue(
            "ThemeSettingsScreen must create independent scroll state inside KeepAliveTabHost",
            themeHostIdx >= 0 && themeScrollIdx > themeHostIdx,
        )

        val extensionsScreen = uiFile("ExtensionsScreen.kt")
        val extHostIdx = extensionsScreen.indexOf("KeepAliveTabHost(")
        val extScrollIdx = extensionsScreen.indexOf("val tabScrollState = rememberScrollState()")
        assertTrue(
            "ExtensionsScreen must create independent scroll state inside KeepAliveTabHost",
            extHostIdx >= 0 && extScrollIdx > extHostIdx,
        )
    }

    @Test
    fun revealingTabsMinimizesTravelAndRespectsViewportBounds() {
        assertEquals(40, tabRevealOffset(50 until 140, 40, 100, 220))
        assertEquals(20, tabRevealOffset(20 until 75, 40, 100, 220))
        assertEquals(60, tabRevealOffset(91 until 160, 40, 100, 220))
        assertEquals(90, tabRevealOffset(91 until 160, 40, 70, 220))
        assertEquals(40, tabRevealOffset(10 until 180, 40, 100, 220))
        assertEquals(80, tabRevealOffset(10 until 180, 190, 100, 220))
        assertEquals(220, tabRevealOffset(270 until 360, 0, 100, 220))
        assertEquals(40, tabRevealOffset(IntRange.EMPTY, 40, 100, 220))
        assertEquals(40, tabRevealOffset(0 until 30, 40, 0, 220))
        assertEquals(40, tabRevealOffset(0 until 30, 40, 100, Int.MAX_VALUE))
    }

    @Test
    fun gestureDirectionIsPhysicalButToolbarAndTabPositionsFollowLayoutDirection() {
        for (dir in LayoutDirection.entries) {
            assertEquals(1, backDirection(NavigationEvent.EDGE_LEFT, dir))
            assertEquals(-1, backDirection(NavigationEvent.EDGE_RIGHT, dir))
            val logical = if (dir == LayoutDirection.Ltr) 1 else -1
            assertEquals(logical, backDirection(NavigationEvent.EDGE_NONE, dir))
            assertEquals(logical, backDirection(null, dir))
        }
        assertEquals(16f, tabSlotLeft(16f, 80f, 400f, LayoutDirection.Ltr), 0f)
        assertEquals(304f, tabSlotLeft(16f, 80f, 400f, LayoutDirection.Rtl), 0f)
    }

    @Test
    fun fileBackPreviewUsesTheSameHistoryOrParentAsTheCommittedReturn() {
        val root = FileTab(scope = FileScope.LINUX_WORKSPACE, path = "/")
        assertEquals(null, root.backTarget)
        assertEquals(null, root.copy(scope = FileScope.ANDROID_STORAGE, path = "saf://mount").backTarget)
        assertEquals(FileRef(root.scope, "/home"), root.copy(path = "/home/agent").backTarget)
        val history = listOf("old|/folder", "${FileScope.ANDROID_STORAGE.id}|/sdcard/a|b")
        val tab = root.copy(backStack = history)
        assertEquals(FileRef(FileScope.ANDROID_STORAGE, "/sdcard/a|b"), tab.backTarget)
        assertEquals(history, tab.backStack)
    }

    @Test
    fun allPrimaryAndSecondaryTabSurfacesUseSmoothTransitionContainers() {
        val debugToolbox = uiFile("DebugToolboxScreen.kt")
        assertTrue(debugToolbox.contains("GaliaisScrollableTabBar(") && debugToolbox.contains("KeepAliveTabHost("))

        val debugPanels = uiFile("DebugToolboxPanels.kt")
        assertTrue(debugPanels.contains("SegmentedPillBar(") && debugPanels.contains("KeepAliveTabHost("))

        val debugSys = uiFile("DebugToolboxSystemPanels.kt")
        assertTrue(debugSys.contains("KeepAliveTabHost(") && debugSys.contains("GaliaisScrollableTabBar("))

        val mobileServer = uiFile("MobileServerConsoleScreen.kt")
        assertTrue(mobileServer.contains("SegmentedPillBar(") && mobileServer.contains("AnimatedTabContent("))

        val linuxEnvDetail = uiFile("LinuxEnvDetailScreen.kt")
        assertTrue(linuxEnvDetail.contains("GaliaisScrollableTabBar(") && linuxEnvDetail.contains("KeepAliveTabHost("))

        val workspaceSheets = uiFile("WorkspaceSheets.kt")
        assertTrue(workspaceSheets.contains("AnimatedTabContent("))

        val superAgent = uiFile("SuperAgentUi.kt")
        assertTrue(superAgent.contains("AnimatedTabContent("))

        val fileDialogs = uiFile("files/FileDialogs.kt")
        assertTrue(fileDialogs.contains("AnimatedTabContent("))

        val sqliteEditor = uiFile("files/SqliteProEditorViewer.kt")
        assertTrue(sqliteEditor.contains("SegmentedPillBar(") && sqliteEditor.contains("KeepAliveTabHost("))

        val filesScreen = uiFile("FilesScreen.kt")
        assertTrue(filesScreen.contains("PageLayers(") && filesScreen.contains("rememberBackPreview("))
    }

    @Test
    fun modalWindowStackKeepsOnlyTheLatestSheetOnTop() {
        val first = Any()
        val second = Any()
        ModalWindowStack.push(first)
        assertTrue(ModalWindowStack.isTop(first))
        assertEquals(1, ModalWindowStack.depth())

        // 后显示的弹窗必须完全盖住先显示的弹窗。
        ModalWindowStack.push(second)
        assertFalse(ModalWindowStack.isTop(first))
        assertTrue(ModalWindowStack.isTop(second))
        assertEquals(2, ModalWindowStack.depth())

        // 顶层弹窗关闭后，先前被覆盖的弹窗恢复可见。
        ModalWindowStack.pop(second)
        assertTrue(ModalWindowStack.isTop(first))
        assertEquals(1, ModalWindowStack.depth())

        // 重复登记同一窗口不会留下悬挂层。
        ModalWindowStack.push(first)
        assertEquals(1, ModalWindowStack.depth())
        ModalWindowStack.pop(first)
        assertEquals(0, ModalWindowStack.depth())
        assertFalse(ModalWindowStack.isTop(first))
    }

    @Test
    fun nestedDialogsInsideSheetsStayInTheSheetWindow() {
        // 抽屉内的确认框必须渲染在抽屉内容里，否则会被抽屉窗口遮住。
        val fileDialogs = uiFile("files/FileDialogs.kt")
        val sheetStart = fileDialogs.indexOf("fun FileBookmarksAndTrashSheet(")
        assertTrue(sheetStart > 0)
        val sheetBody = fileDialogs.substring(sheetStart)
        val confirmIndex = sheetBody.indexOf("GaliaisConfirmDialog(")
        assertTrue(confirmIndex > 0)
        val contentStart = sheetBody.indexOf("GaliaisSheet(")
        assertTrue(contentStart in 0 until confirmIndex)
    }
}
