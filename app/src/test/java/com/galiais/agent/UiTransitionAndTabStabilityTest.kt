package com.galiais.agent

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.navigationevent.NavigationEvent
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.engine.fs.FileTab
import com.galiais.agent.ui.BackReveal
import com.galiais.agent.ui.TabChange
import com.galiais.agent.ui.backDirection
import com.galiais.agent.ui.ds.computeSlidingIndicatorBoundsPx
import com.galiais.agent.ui.ds.planScrollableTabWidths
import com.galiais.agent.ui.ds.slideTabIndicator
import com.galiais.agent.ui.ds.tabRevealOffset
import com.galiais.agent.ui.ds.tabSlotLeft
import com.galiais.agent.ui.tabDirection
import com.galiais.agent.ui.tabPosition
import java.io.File
import kotlin.math.roundToInt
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
    fun thirdTabKeepsBothVisibleFramesAndCanReturnToEitherOne() = runBlocking {
        val first = TabChange(0, 1)
        for (fraction in listOf(0.15f, 0.38f, 0.55f)) {
            first.progress.snapTo(fraction)
            val third = first.redirect(1, 2, 1)
            val trailing = checkNotNull(third.trailing)
            assertEquals(setOf(0, 1), setOf(third.outgoing, trailing.tab))
            assertEquals(0f, third.incomingAlpha, 0f)
            val oldAlpha = if (trailing.tab == 1) first.incomingAlpha else first.outgoingAlpha
            val oldOffset = if (trailing.tab == 1) first.incomingOffset else first.outgoingOffset
            assertEquals(oldAlpha, third.trailingAlpha, 0.0001f)
            assertEquals(oldOffset, third.trailingOffset, 0.0001f)
            for (frame in 0..10) {
                third.progress.snapTo(frame / 10f)
                assertEquals(1f, third.incomingAlpha + third.outgoingAlpha + third.trailingAlpha, 0.0001f)
                for (target in listOf(third.outgoing, trailing.tab)) {
                    val reverse = third.redirect(2, target, -1)
                    val primary = target == third.outgoing
                    assertEquals(if (primary) third.outgoingAlpha else third.trailingAlpha, reverse.incomingAlpha, 0.0001f)
                    assertEquals(if (primary) third.outgoingOffset else third.trailingOffset, reverse.incomingOffset, 0.0001f)
                    assertEquals(1f, reverse.incomingAlpha + reverse.outgoingAlpha + reverse.trailingAlpha, 0.0001f)
                }
            }
            assertEquals(null, first.redirect(1, 2, 1, keepInterrupted = false).trailing)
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
        val floatingSection = galiaisApp.substring(barEnd)
        assertFalse(
            "FloatingDockTrack must never use fillMaxHeight() inside unbounded Box parent",
            floatingSection.contains("fillMaxHeight()"),
        )
        val chatScreen = uiFile("ChatScreen.kt")
        assertTrue(
            "ChatScreen root Scaffold must paint galiaisCanvasBackground() so swipe-back and nav transitions never render transparent",
            Regex("""Scaffold\(\s*containerColor\s*=\s*Color\.Transparent,\s*contentWindowInsets\s*=\s*WindowInsets\(0,\s*0,\s*0,\s*0\),\s*modifier\s*=\s*Modifier\.fillMaxSize\(\)\.galiaisCanvasBackground\(\)""").containsMatchIn(chatScreen),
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
    fun backRevealClipsOnlyTheExposedStripAfterParallax() {
        val width = 997
        val density = Density(2.75f)
        for (layout in LayoutDirection.entries) {
            for (direction in listOf(-1, 1)) {
                for (progress in listOf(0f, 0.001f, 0.3f, 0.999f, 1f)) {
                    val reveal = BackReveal(width, direction, progress)
                    val rect = reveal.createOutline(Size(width.toFloat(), 540f), layout, density).rect
                    val left = if (direction > 0) 0f else width * (1f - progress)
                    assertEquals(left, rect.left + reveal.translationX, 0.001f)
                    assertEquals(width * progress, rect.width, 0.001f)
                    assertEquals(540f, rect.height, 0f)
                    assertEquals(-direction * width * 0.12f * (1f - progress), reveal.translationX, 0.001f)
                    val narrow = reveal.createOutline(Size(320f, 240f), layout, density).rect
                    assertEquals(rect.left.coerceAtMost(320f), narrow.left, 0f)
                    assertEquals(rect.right.coerceAtMost(320f), narrow.right, 0f)
                }
            }
        }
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

        val settingsTabs = uiFile("SettingsTabs.kt")
        assertTrue(settingsTabs.contains("SegmentedPillBar(") && settingsTabs.contains("AnimatedTabContent("))
        assertTrue(settingsTabs.contains("SaveableStateProvider(tab)") && settingsTabs.contains("rememberScrollState()"))
        for (name in listOf("MobileServerConsoleScreen", "SettingsRuntimeScreen", "SettingsMobileUseScreen",
            "SettingsDynamicIslandScreen", "SettingsSelfBuildScreen")) {
            assertTrue(name, uiFile("$name.kt").contains("SettingsTabs("))
        }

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
    fun scrollableTabWidthPlannerEliminatesNearFitOverhangAndTrailingDeadZones() {
        // 1. Exact ExtensionsScreen 7-tab near-fit scenario on 360dp phone (viewport=322dp):
        // previously 12dp padding overflowed by ~33dp leaving a trailing gap + 2px sliver of "钩".
        val extMinWidths = intArrayOf(38, 38, 40, 38, 38, 50, 38) // text + 2*7dp min side padding
        val extPlanned = planScrollableTabWidths(
            minWidthsPx = extMinWidths,
            viewportWidthPx = 322,
            gapPx = 3,
            minSidePadPx = 7,
            extraPreferredPerTabPx = 10,
            minPeekTextPx = 18,
            fillViewport = true,
            maxFlushExpandPerTabPx = 12,
        )
        assertEquals(322, extPlanned.sum() + 3 * (extMinWidths.size - 1))
        for (i in extMinWidths.indices) {
            assertTrue("tab $i shrunk below min width", extPlanned[i] >= extMinWidths[i])
        }

        // 2. Wrap mode (fillViewport=false) keeps natural preferred width when comfortably fitting,
        // and tightens cleanly on near-fit without spilling a lone tab.
        val shortTabs = intArrayOf(40, 40, 40)
        val wrapped = planScrollableTabWidths(
            minWidthsPx = shortTabs,
            viewportWidthPx = 320,
            gapPx = 3,
            minSidePadPx = 6,
            extraPreferredPerTabPx = 8,
            minPeekTextPx = 18,
            fillViewport = false,
            maxFlushExpandPerTabPx = 12,
        )
        assertEquals(listOf(48, 48, 48), wrapped.toList())
        val nearFitWrapped = planScrollableTabWidths(
            minWidthsPx = extMinWidths,
            viewportWidthPx = 322,
            gapPx = 3,
            minSidePadPx = 7,
            extraPreferredPerTabPx = 10,
            minPeekTextPx = 18,
            fillViewport = false,
            maxFlushExpandPerTabPx = 12,
        )
        assertEquals(322, nearFitWrapped.sum() + 3 * (extMinWidths.size - 1))

        // 3. Genuine overflow across 200 viewport widths (240..439dp), multiple densities (1x..3.5x),
        // and both fillViewport = true / false across real tab strips:
        // zero dead-zone stubs and uniform per-tab extra width so equal labels keep identical width.
        val strips = listOf(
            extMinWidths,
            intArrayOf(50, 62, 62, 62, 74), // AgentControlCenterSheet
            intArrayOf(74, 74, 74, 74, 74), // LinuxEnvDetailScreen
            intArrayOf(62, 62, 62, 62, 62, 69, 62), // DebugToolboxScreen
            intArrayOf(38, 62, 62, 62, 62, 62, 74, 62), // ThemeSettingsScreen
        )
        for (density in floatArrayOf(1.0f, 2.625f, 3.0f, 3.5f)) {
            val gap = (3 * density).roundToInt()
            val minSide = (7 * density).roundToInt()
            val prefExtra = (10 * density).roundToInt()
            val minPeek = (18 * density).roundToInt()
            val maxFlush = (12 * density).roundToInt()
            for (fillViewport in booleanArrayOf(true, false)) {
                for (minsDp in strips) {
                    val mins = IntArray(minsDp.size) { (minsDp[it] * density).roundToInt() }
                    val totalGap = gap * (mins.size - 1)
                    val prefSum = mins.sum() + mins.size * prefExtra + totalGap
                    for (vpDp in 240 until 440) {
                        val vp = (vpDp * density).roundToInt()
                        val planned = planScrollableTabWidths(
                            minWidthsPx = mins,
                            viewportWidthPx = vp,
                            gapPx = gap,
                            minSidePadPx = minSide,
                            extraPreferredPerTabPx = prefExtra,
                            minPeekTextPx = minPeek,
                            fillViewport = fillViewport,
                            maxFlushExpandPerTabPx = maxFlush,
                        )
                        val total = planned.sum() + totalGap
                        if (total <= vp) {
                            val expectedTotal = if (fillViewport || prefSum > vp) vp else prefSum
                            assertEquals(
                                "All-fit strip mismatch at d=$density fill=$fillViewport vp=$vp",
                                expectedTotal,
                                total,
                            )
                        } else {
                            val extra0 = planned[0] - mins[0]
                            for (i in mins.indices) {
                                assertEquals("Scrollable tabs must keep uniform extra padding", extra0, planned[i] - mins[i])
                            }
                            var x = 0
                            for (i in mins.indices) {
                                val end = x + planned[i]
                                if (end > vp) {
                                    if (i > 0) {
                                        val trailing = vp - (x - gap)
                                        val textW = (mins[i] - 2 * minSide).coerceAtLeast(0)
                                        val sidePad = (planned[i] - textW) / 2
                                        val visText = vp - (x + sidePad)
                                        val reqPeek = minOf(minPeek, (textW * 0.7f).roundToInt().coerceAtLeast(1))
                                        assertTrue(
                                            "Dead-zone trailing stub at d=$density fill=$fillViewport vp=$vp idx=$i trailing=$trailing gap=$gap visText=$visText req=$reqPeek",
                                            trailing <= gap || visText >= reqPeek,
                                        )
                                    }
                                    break
                                }
                                x = end + gap
                            }
                        }
                    }
                }
            }
        }

        // 4. Edge cases: empty, zero viewport, count == 1, fillTargetWidthPx, floorWidthPx, strict rem <= safeGap,
        // single oversized tab, ultra-wide 2-tab flush expand, and wide 3-tab near-flush at 1x/3x density.
        assertEquals(0, planScrollableTabWidths(IntArray(0), 320, 3, 7, 10, 18).size)
        assertEquals(listOf(50, 60), planScrollableTabWidths(intArrayOf(40, 50), 0, 3, 7, 10, 18).toList())
        assertEquals(listOf(320), planScrollableTabWidths(intArrayOf(40), 320, 3, 7, 10, 18, fillViewport = true).toList())
        assertEquals(listOf(50), planScrollableTabWidths(intArrayOf(40), 320, 3, 7, 10, 18, fillViewport = false).toList())
        assertEquals(
            listOf(200),
            planScrollableTabWidths(intArrayOf(40), 354, 3, 6, 8, 18, fillViewport = false, maxFlushExpandPerTabPx = 12, fillTargetWidthPx = 200).toList(),
        )
        assertEquals(listOf(410), planScrollableTabWidths(intArrayOf(400), 320, 3, 7, 10, 18, fillViewport = true).toList())
        assertEquals(listOf(410, 110), planScrollableTabWidths(intArrayOf(400, 100), 300, 3, 7, 10, 18).toList())
        val twoWide = planScrollableTabWidths(intArrayOf(200, 200), 220, 3, 7, 10, 18, true, 12)
        assertEquals(220, twoWide[0])
        val threeWide1x = planScrollableTabWidths(intArrayOf(124, 124, 124), 272, 3, 7, 10, 18, true, 12)
        assertEquals(listOf(134, 134, 134), threeWide1x.toList())
        val threeWide3xZeroAdd = planScrollableTabWidths(intArrayOf(372, 372, 372), 814, 9, 21, 30, 54, true, 36)
        assertEquals(listOf(402, 402, 402), threeWide3xZeroAdd.toList())
        val threeWide3xFlush = planScrollableTabWidths(intArrayOf(372, 372, 372), 816, 9, 21, 30, 54, true, 36)
        assertEquals(listOf(403, 403, 403), threeWide3xFlush.toList())

        // fillTargetWidthPx: widthIn(min = 200dp) inside 354dp viewport fills 200dp (not 354dp),
        // preserves natural width in 200..354dp, and still tightens near-fit against viewportWidthPx.
        assertEquals(
            listOf(65, 65, 64),
            planScrollableTabWidths(intArrayOf(40, 40, 40), 354, 3, 6, 8, 18, fillViewport = false, maxFlushExpandPerTabPx = 12, fillTargetWidthPx = 200).toList(),
        )
        assertEquals(
            listOf(78, 78, 78),
            planScrollableTabWidths(intArrayOf(70, 70, 70), 354, 3, 6, 8, 18, fillViewport = false, maxFlushExpandPerTabPx = 12, fillTargetWidthPx = 200).toList(),
        )
        val fillTargetNearFit = planScrollableTabWidths(
            extMinWidths, 322, 3, 7, 10, 18, fillViewport = false, maxFlushExpandPerTabPx = 12, fillTargetWidthPx = 200,
        )
        assertEquals(322, fillTargetNearFit.sum() + 3 * (extMinWidths.size - 1))
        assertEquals(
            listOf(116, 116, 116),
            planScrollableTabWidths(intArrayOf(40, 40, 40), 354, 3, 6, 8, 18, fillViewport = false, maxFlushExpandPerTabPx = 12, fillTargetWidthPx = 354).toList(),
        )

        // floorWidthPx = 44: SolTabs short tabs stay at 44dp (never inflate to 52dp), near-fit preserves floor,
        // and overflow inspect() computes true centered sidePad = (w - textW) / 2 instead of overestimating visText.
        assertEquals(
            listOf(44, 44, 44),
            planScrollableTabWidths(intArrayOf(26, 26, 26), 320, 4, 6, 8, 18, fillViewport = false, maxFlushExpandPerTabPx = 12, floorWidthPx = 44).toList(),
        )
        assertEquals(
            listOf(44, 68),
            planScrollableTabWidths(intArrayOf(26, 60), 320, 4, 6, 8, 18, fillViewport = false, maxFlushExpandPerTabPx = 12, floorWidthPx = 44).toList(),
        )
        assertEquals(
            listOf(44, 65),
            planScrollableTabWidths(intArrayOf(26, 60), 112, 3, 6, 8, 18, fillViewport = false, maxFlushExpandPerTabPx = 12, floorWidthPx = 44).toList(),
        )
        assertEquals(
            listOf(67, 67, 67, 67, 44, 67),
            planScrollableTabWidths(intArrayOf(60, 60, 60, 60, 26, 60), 309, 4, 6, 8, 18, fillViewport = false, maxFlushExpandPerTabPx = 12, floorWidthPx = 44).toList(),
        )

        // Strict rem <= safeGap flush guard: needed=9 across 5 items leaves rem=4 > safeGap=1,
        // so flush-expand is rejected in favor of bestExtra=0 (maximizing visible text instead of dead zone).
        assertEquals(
            listOf(60, 60, 60, 60, 60, 60),
            planScrollableTabWidths(intArrayOf(60, 60, 60, 60, 60, 60), 323, 1, 10, 2, 30, fillViewport = true, maxFlushExpandPerTabPx = 12).toList(),
        )

        // 5. All scrollable / variable tab bars share concentric clipping, edge fade, width planning,
        // accessibility grouping, and explicit pure-intrinsic MeasurePolicy.
        val components = uiFile("Components.kt")
        val segStart = components.indexOf("fun <T> SegmentedPillBar(")
        val segKDoc = components.substring((segStart - 400).coerceAtLeast(0), segStart)
        assertFalse("SegmentedPillBar KDoc must not mention stale solAnimatedSurface", segKDoc.contains("solAnimatedSurface"))
        val segWrap = components.substringAfter("fun <T> SegmentedPillBar(").substringBefore("fun <T> GaliaisScrollableTabBar(")
        assertTrue(segWrap.contains("constraints.minWidth > naturalSum"))
        assertTrue(segWrap.contains("naturalSum > constraints.maxWidth"))
        assertTrue(segWrap.contains(".clip(inner)"))
        assertTrue("SegmentedPillBar must apply selectableGroup to both branches", segWrap.split(".selectableGroup()").size >= 3)
        assertTrue(
            "SegmentedPillBar wrap branch must use explicit MeasurePolicy with pure intrinsics",
            segWrap.contains("object : MeasurePolicy") &&
                segWrap.contains("minIntrinsicWidth(") &&
                segWrap.contains("maxIntrinsicWidth(") &&
                segWrap.contains("minIntrinsicHeight(") &&
                segWrap.contains("maxIntrinsicHeight("),
        )
        val scrTab = components.substringAfter("fun <T> GaliaisScrollableTabBar(").substringBefore("fun GaliaisSwitch(")
        assertTrue(scrTab.contains(".clip(inner)") && scrTab.contains(".solScrollableTabEdgeFade("))
        assertTrue(scrTab.contains("planScrollableTabWidths("))
        assertTrue(scrTab.contains(".selectableGroup()"))
        assertTrue(
            "GaliaisScrollableTabBar must use explicit MeasurePolicy with pure intrinsics",
            scrTab.contains("object : MeasurePolicy") &&
                scrTab.contains("minIntrinsicWidth(") &&
                scrTab.contains("maxIntrinsicWidth(") &&
                scrTab.contains("minIntrinsicHeight(") &&
                scrTab.contains("maxIntrinsicHeight("),
        )

        val solControls = uiFile("ds/SolControlsAndNavigation.kt")
        val solSegStart = solControls.indexOf("fun <T> SolSegmentedControl(")
        val solSegKDoc = solControls.substring((solSegStart - 250).coerceAtLeast(0), solSegStart)
        assertFalse(solSegKDoc.contains("solAnimatedSurface") || solSegKDoc.contains("表面渐变"))
        val solSegScroll = solControls.substringAfter("fun <T> SolSegmentedControl(").substringBefore("fun <T> SolTabs(")
        assertTrue(solSegScroll.contains(".clip(innerShape)") && solSegScroll.contains(".solScrollableTabEdgeFade("))
        assertTrue(solSegScroll.contains("planScrollableTabWidths("))
        assertTrue(solSegScroll.contains("fillTargetWidthPx = constraints.minWidth"))
        assertTrue("SolSegmentedControl must apply selectableGroup to both branches", solSegScroll.split(".selectableGroup()").size >= 3)
        assertFalse("SolSegmentedControl must not mutate viewport inside Modifier.layout", solSegScroll.contains(".layout {"))
        assertFalse("SolSegmentedControl must not duplicate selected semantics alongside selectable", solSegScroll.contains(".semantics { this.selected"))
        assertTrue(
            "SolSegmentedControl scrollable must use explicit MeasurePolicy for viewport + strip",
            solSegScroll.split("object : MeasurePolicy").size >= 3 &&
                solSegScroll.contains("minIntrinsicWidth(") &&
                solSegScroll.contains("maxIntrinsicWidth("),
        )
        val solTabs = solControls.substringAfter("fun <T> SolTabs(").substringBefore("data class SolStepItem")
        assertTrue(solTabs.contains("minTabWidth: Dp = Dp.Unspecified"))
        assertTrue(solTabs.contains("planScrollableTabWidths(") && solTabs.contains("floorWidthPx ="))
        assertTrue(solTabs.contains(".selectableGroup()") && solTabs.contains("SolAnimatedSingleLineText("))
        assertFalse("SolTabs must not duplicate selected semantics alongside selectable", solTabs.contains(".semantics { this.selected"))
        assertFalse("SolTabs must not recompose label via by animateColorAsState", solTabs.contains("by animateColorAsState("))
        assertTrue(
            "SolTabs must use explicit MeasurePolicy with pure intrinsics",
            solTabs.contains("object : MeasurePolicy") &&
                solTabs.contains("minIntrinsicWidth(") &&
                solTabs.contains("maxIntrinsicWidth(") &&
                solTabs.contains("minIntrinsicHeight(") &&
                solTabs.contains("maxIntrinsicHeight("),
        )

        val solTabMotion = uiFile("ds/SolTabMotion.kt")
        assertTrue(solTabMotion.contains("if (trackBg.alpha <= 0f)"))
        assertTrue(solTabMotion.contains("trackBg.alpha * 0.72f"))
        assertTrue(solTabMotion.contains("val half = strokeW / 2f"))
    }
}
