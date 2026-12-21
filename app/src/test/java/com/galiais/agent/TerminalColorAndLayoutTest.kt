package com.galiais.agent

import com.galiais.agent.engine.terminal.GaliaisTerminalEngine
import com.galiais.agent.engine.terminal.TerminalChromePalette
import com.galiais.agent.engine.terminal.TerminalLayoutCalculator
import com.galiais.agent.engine.terminal.TerminalLayoutMode
import com.galiais.agent.engine.terminal.TerminalSemanticHighlighter
import com.galiais.agent.engine.terminal.TerminalSemanticRole
import com.galiais.agent.engine.terminal.TerminalStyle
import com.galiais.agent.engine.terminal.TerminalThemes
import com.galiais.agent.ui.ColorEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalColorAndLayoutTest {

    @Test
    fun autoFitModeGuaranteesEightyColumnsAcrossPortraitPhonesAndScalesUpInLandscape() {
        for (widthDp in listOf(360f, 393f, 412f, 428f)) {
            val density = 3f
            val metrics = TerminalLayoutCalculator.compute(
                viewportWidthPx = widthDp * density,
                viewportHeightPx = 760f * density,
                density = density,
                fontScale = 1f,
                preferredFontSizeSp = 11f,
                mode = TerminalLayoutMode.AUTO_FIT,
            )
            assertEquals("Portrait ${widthDp}dp should fit exact 80 cols", 80, metrics.cols)
            assertFalse(metrics.isHorizontallyScrollable)
            assertTrue(metrics.effectiveFontSizeSp >= 7.2f)
            assertTrue(metrics.rows >= 30)
        }

        val landscape = TerminalLayoutCalculator.compute(
            viewportWidthPx = 840f * 3f,
            viewportHeightPx = 360f * 3f,
            density = 3f,
            fontScale = 1f,
            preferredFontSizeSp = 11f,
            mode = TerminalLayoutMode.AUTO_FIT,
        )
        assertEquals(11f, landscape.effectiveFontSizeSp, 0.05f)
        assertTrue("Landscape should naturally expand beyond 120 cols, got ${landscape.cols}", landscape.cols >= 120)
        assertFalse(landscape.isHorizontallyScrollable)
    }

    @Test
    fun autoFitModeRespectsReadabilityFloorOnNarrowSplitPane() {
        val narrowSplit = TerminalLayoutCalculator.compute(
            viewportWidthPx = 185f * 3f,
            viewportHeightPx = 640f * 3f,
            density = 3f,
            fontScale = 1f,
            preferredFontSizeSp = 11f,
            mode = TerminalLayoutMode.AUTO_FIT,
        )
        assertTrue("Narrow split pane must stay readable (>=7.2sp)", narrowSplit.effectiveFontSizeSp >= 7.19f)
        assertTrue(narrowSplit.cols in 35..55)
    }

    @Test
    fun widePanModeKeepsLargeFontAndProvidesHundredColumnHorizontalScroll() {
        val wide = TerminalLayoutCalculator.compute(
            viewportWidthPx = 393f * 3f,
            viewportHeightPx = 760f * 3f,
            density = 3f,
            fontScale = 1f,
            preferredFontSizeSp = 11.5f,
            mode = TerminalLayoutMode.WIDE_PAN,
        )
        assertEquals(11.5f, wide.effectiveFontSizeSp, 0.01f)
        assertEquals(100, wide.cols)
        assertTrue(wide.viewportCols < 80)
        assertTrue(wide.isHorizontallyScrollable)
        assertTrue(wide.maxPanXPx > 100f)
    }

    @Test
    fun manualModeHonorsPreferredFontSizeWithoutHorizontalScroll() {
        val manual = TerminalLayoutCalculator.compute(
            viewportWidthPx = 393f * 3f,
            viewportHeightPx = 760f * 3f,
            density = 3f,
            fontScale = 1f,
            preferredFontSizeSp = 13.5f,
            mode = TerminalLayoutMode.MANUAL,
        )
        assertEquals(13.5f, manual.effectiveFontSizeSp, 0.01f)
        assertEquals(manual.viewportCols, manual.cols)
        assertFalse(manual.isHorizontallyScrollable)
        assertEquals(0f, manual.maxPanXPx, 0.01f)
    }

    @Test
    fun allTwelveThemesPreventInvisibleAnsiColorsAndMaintainChromeContrast() {
        assertEquals(12, TerminalThemes.ALL.size)
        for (scheme in TerminalThemes.ALL) {
            assertNotEquals("${scheme.label} ansi16[0] must not equal background", scheme.background, scheme.ansi16[0])
            assertNotEquals("${scheme.label} ansi16[8] must not equal background", scheme.background, scheme.ansi16[8])

            val palette = TerminalChromePalette.from(scheme)
            assertTrue(
                "${scheme.label} mutedFg contrast too low",
                ColorEngine.contrastRatio(palette.mutedFg, scheme.chromeColor) >= 4.0,
            )
            assertTrue(
                "${scheme.label} danger contrast too low",
                ColorEngine.contrastRatio(palette.danger, scheme.keyColor) >= 4.0,
            )
            assertTrue(
                "${scheme.label} accentFgOnSurface contrast too low",
                ColorEngine.contrastRatio(palette.accentFgOnSurface, palette.accentSurface) >= 4.2,
            )
        }
    }

    @Test
    fun contrastLiftAchievesReadableRatioWhilePreservingChroma() {
        val darkBg = 0xFF0C0D10.toInt()
        val darkBlue = 0xFF0037DA.toInt()
        val liftedBlue = TerminalStyle.ensureReadableContrast(darkBlue, darkBg)
        assertTrue("Lifted dark blue ratio=${TerminalStyle.contrastRatio(liftedBlue, darkBg)}", TerminalStyle.contrastRatio(liftedBlue, darkBg) >= 4.2f)
        val b = liftedBlue and 0xFF
        val r = (liftedBlue ushr 16) and 0xFF
        assertTrue("Blue channel should remain dominant over red (r=$r, b=$b)", b > r + 40)

        val lightBg = 0xFFFFFFFF.toInt()
        val paleYellow = 0xFFFEFDC2.toInt()
        val darkened = TerminalStyle.ensureReadableContrast(paleYellow, lightBg)
        assertTrue(TerminalStyle.contrastRatio(darkened, lightBg) >= 4.2f)
    }

    @Test
    fun semanticHighlighterColorsPromptsMotdMetricsIpsUrlsAndWarningsCleanly() {
        val engine = GaliaisTerminalEngine(100, 10, onSendInput = {})
        engine.writeText("Welcome to Ubuntu 24.04.4 LTS (GNU/Linux 6.8.0-138-generic x86_64)\r\n")
        engine.writeText("  Swap usage:   0%                 IPv4 address for eth0: 172.16.145.80\r\n")
        engine.writeText("Learn more at https://ubuntu.com/esm or /var/log/unattended-upgrades/log.txt\r\n")
        engine.writeText("*** System restart required ***\r\n")
        engine.writeText("Last login: Mon Dec 7 17:26:30 2026 from 211.90.236.86\r\n")
        engine.writeText("root@iZbp194xsmiqbq4qv9x01gZ:~# ")

        val snap = engine.captureViewport(0)
        val welcomeSpans = TerminalSemanticHighlighter.analyzeRow(snap.visibleRows[0])
        assertTrue(welcomeSpans.any { it.role == TerminalSemanticRole.HEADING && it.bold })

        val motdSpans = TerminalSemanticHighlighter.analyzeRow(snap.visibleRows[1])
        assertTrue(motdSpans.any { it.role == TerminalSemanticRole.KEY_LABEL })
        assertTrue(motdSpans.any { it.role == TerminalSemanticRole.METRIC })
        assertTrue(motdSpans.any { it.role == TerminalSemanticRole.IP_ADDR })

        val urlPathSpans = TerminalSemanticHighlighter.analyzeRow(snap.visibleRows[2])
        assertTrue(urlPathSpans.any { it.role == TerminalSemanticRole.URL && it.underline })
        assertTrue(urlPathSpans.any { it.role == TerminalSemanticRole.FILE_PATH })

        val warnSpans = TerminalSemanticHighlighter.analyzeRow(snap.visibleRows[3])
        assertTrue(warnSpans.any { it.role == TerminalSemanticRole.STATUS_WARN && it.bold })

        val loginSpans = TerminalSemanticHighlighter.analyzeRow(snap.visibleRows[4])
        assertTrue(loginSpans.any { it.role == TerminalSemanticRole.IP_ADDR })
        assertTrue(loginSpans.any { it.role == TerminalSemanticRole.MUTED_META })

        val promptSpans = TerminalSemanticHighlighter.analyzeRow(snap.visibleRows[5])
        assertTrue(promptSpans.any { it.role == TerminalSemanticRole.PROMPT_ROOT })
        assertTrue(promptSpans.any { it.role == TerminalSemanticRole.PROMPT_HOST })
        assertTrue(promptSpans.any { it.role == TerminalSemanticRole.PROMPT_PATH })
        assertTrue(promptSpans.any { it.role == TerminalSemanticRole.PROMPT_SYMBOL })

        // 验证任意行的语义区间直接按 startCol 严格递增且无重叠（与 Canvas 单向游标契约一致，禁止依赖测试侧排序）
        for (r in 0..5) {
            val rawSpans = TerminalSemanticHighlighter.analyzeRow(snap.visibleRows[r])
            for (i in rawSpans.indices) {
                assertTrue(rawSpans[i].startCol >= 0)
                assertTrue(rawSpans[i].endCol < snap.cols)
                if (i > 0) {
                    assertTrue(
                        "Row $r spans must already be sorted and non-overlapping: prev=${rawSpans[i - 1]}, cur=${rawSpans[i]}",
                        rawSpans[i].startCol > rawSpans[i - 1].endCol,
                    )
                }
            }
        }
    }

    @Test
    fun semanticHighlighterReturnsPreSortedSpansWhenLaterRuleMatchesEarlierColumn() {
        val engine = GaliaisTerminalEngine(80, 4, onSendInput = {})
        engine.writeText("ERROR at https://example.com/status\r\n")
        engine.writeText("Last login: Mon Dec 7 17:26:30 2026 from 211.90.236.86\r\n")
        val snap = engine.captureViewport(0)

        val errUrlSpans = TerminalSemanticHighlighter.analyzeRow(snap.visibleRows[0])
        assertTrue("Expected both STATUS_ERROR and URL spans, got $errUrlSpans", errUrlSpans.size >= 2)
        assertEquals(TerminalSemanticRole.STATUS_ERROR, errUrlSpans[0].role)
        assertEquals(TerminalSemanticRole.URL, errUrlSpans[1].role)
        assertTrue(errUrlSpans[0].endCol < errUrlSpans[1].startCol)

        val loginSpans = TerminalSemanticHighlighter.analyzeRow(snap.visibleRows[1])
        for (i in 1 until loginSpans.size) {
            assertTrue(
                "Login spans must be strictly sorted by startCol: ${loginSpans[i - 1]} vs ${loginSpans[i]}",
                loginSpans[i].startCol > loginSpans[i - 1].endCol,
            )
        }
    }
}
