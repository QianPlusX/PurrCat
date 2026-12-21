package com.galiais.agent

import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.ThemePresetCatalog
import com.galiais.agent.ui.ActiveModalChildWindow
import com.galiais.agent.ui.ColorEngine
import com.galiais.agent.ui.InWindowModalHostState
import com.galiais.agent.ui.designOf
import com.galiais.agent.ui.galiaisColors
import com.galiais.agent.ui.nextModalLayerOrder
import com.galiais.agent.ui.resolveAgentAccentAndTint
import com.galiais.agent.ui.ds.SolControlSpec
import com.galiais.agent.ui.ds.computeVariableSlidingIndicatorBoundsPx
import com.galiais.agent.ui.ds.resolveSolPopoverSurfaceTokens
import com.galiais.agent.ui.ds.resolveSolSegmentedTokens
import com.galiais.agent.ui.ds.resolveSolSliderFraction
import com.galiais.agent.ui.ds.snapSolSliderValue
import com.galiais.agent.ui.ds.SolAiEffectLevel
import com.galiais.agent.ui.ds.SolAiEffectPolicy
import com.galiais.agent.ui.ds.SolBranchNode
import com.galiais.agent.ui.ds.SolBreadcrumbEntry
import com.galiais.agent.ui.ds.SolButtonVariant
import com.galiais.agent.ui.ds.SolCanvasViewport
import com.galiais.agent.ui.ds.SolCommandItem
import com.galiais.agent.ui.ds.SolComponentCategory
import com.galiais.agent.ui.ds.SolComponentLayer
import com.galiais.agent.ui.ds.SolComponentRegistry
import com.galiais.agent.ui.ds.SolDisclosureState
import com.galiais.agent.ui.ds.SolHoldOutcome
import com.galiais.agent.ui.ds.SolHoldSpec
import com.galiais.agent.ui.ds.SolMotionTokens
import com.galiais.agent.ui.ds.SolSelectOption
import com.galiais.agent.ui.ds.SolSelectionState
import com.galiais.agent.ui.ds.SolSoundCue
import com.galiais.agent.ui.ds.SolStatusKind
import com.galiais.agent.ui.ds.SolSwipeSnap
import com.galiais.agent.ui.ds.SolToastController
import com.galiais.agent.ui.ds.SolToastItem
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.ui.ds.SolTraceSpan
import com.galiais.agent.ui.ds.clampSolCanvasViewport
import com.galiais.agent.ui.ds.collapseSolBreadcrumbs
import com.galiais.agent.ui.ds.computeSolFlowEdgePoint
import com.galiais.agent.ui.ds.computeSolGooeyBridgeFactor
import com.galiais.agent.ui.ds.computeSolGridRevealAlpha
import com.galiais.agent.ui.ds.computeSolIndeterminateSpan
import com.galiais.agent.ui.ds.computeSolProgressFillWidth
import com.galiais.agent.ui.ds.computeSolScrollFadeStrength
import com.galiais.agent.ui.ds.computeSolSplitFraction
import com.galiais.agent.ui.ds.computeSolWaterfallBars
import com.galiais.agent.ui.ds.extractSolAvatarInitials
import com.galiais.agent.ui.ds.filterSolCommands
import com.galiais.agent.ui.ds.filterSolOptions
import com.galiais.agent.ui.ds.formatSolCompactTokenCount
import com.galiais.agent.ui.ds.formatSolElapsedShort
import com.galiais.agent.ui.ds.layoutSolBranchGraph
import com.galiais.agent.ui.ds.reorderSolList
import com.galiais.agent.ui.ds.resolveSolBreadcrumbEntries
import com.galiais.agent.ui.ds.resolveSolHoldOutcome
import com.galiais.agent.ui.ds.resolveSolMeterTone
import com.galiais.agent.ui.ds.resolveSolStepStatus
import com.galiais.agent.ui.ds.resolveSolSwipeSnap
import com.galiais.agent.ui.ds.resolveToneColors
import com.galiais.agent.ui.ds.sanitizeSolOtp
import com.galiais.agent.ui.ds.smoothSolAudioLevel
import com.galiais.agent.ui.ds.solStatusTone
import com.galiais.agent.ui.ds.stepSolNumber
import com.galiais.agent.ui.ds.synthesizeSolTonePcm
import kotlin.math.abs
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class SolDesignSystemTest {

    private fun repoRoot(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        return if (File(cwd, "docs/design/component-registry.json").isFile) cwd else cwd.parentFile ?: cwd
    }

    @Test
    fun aiEffectPolicyEnforcesLibrariesDevRestraintRules() {
        // Under 2 seconds: zero ambient effects
        assertEquals(SolAiEffectLevel.NONE, SolAiEffectPolicy.resolve(elapsedMs = 0L, active = true))
        assertEquals(SolAiEffectLevel.NONE, SolAiEffectPolicy.resolve(elapsedMs = 1_999L, active = true))

        // 2s..3s: thinking indicator only
        assertEquals(SolAiEffectLevel.THINKING_INDICATOR, SolAiEffectPolicy.resolve(elapsedMs = 2_000L, active = true))
        assertEquals(SolAiEffectLevel.THINKING_INDICATOR, SolAiEffectPolicy.resolve(elapsedMs = 3_000L, active = true))

        // Over 3s: border beam permitted on active element
        assertEquals(SolAiEffectLevel.BORDER_BEAM, SolAiEffectPolicy.resolve(elapsedMs = 3_001L, active = true))

        // Inactive, reduced motion, or sibling ambient effect MUST downgrade to NONE
        assertEquals(SolAiEffectLevel.NONE, SolAiEffectPolicy.resolve(elapsedMs = 10_000L, active = false))
        assertEquals(SolAiEffectLevel.NONE, SolAiEffectPolicy.resolve(elapsedMs = 10_000L, active = true, reducedMotion = true))
        assertEquals(SolAiEffectLevel.NONE, SolAiEffectPolicy.resolve(elapsedMs = 10_000L, active = true, hasSiblingEffect = true))

        assertTrue(SolAiEffectPolicy.shouldAllowSecondaryEffect(siblingHasAmbientEffect = false))
        assertFalse(SolAiEffectPolicy.shouldAllowSecondaryEffect(siblingHasAmbientEffect = true))
    }

    @Test
    fun motionTokensStayUnder300msAndHonorReducedMotion() {
        assertTrue(SolMotionTokens.PRESS_MS < 300)
        assertTrue(SolMotionTokens.MICRO_MS < 300)
        assertTrue(SolMotionTokens.POPOVER_MS < 300)
        assertTrue(SolMotionTokens.EXPAND_MS < 300)
        assertTrue(SolMotionTokens.NAV_MS < 300)
        assertEquals(180, SolMotionTokens.resolveDuration(180, reducedMotion = false))
        assertEquals(0, SolMotionTokens.resolveDuration(180, reducedMotion = true))
    }

    @Test
    fun headlessHoldDisclosureAndSelectionStatesBehaveDeterministically() {
        val spec = SolHoldSpec(holdDurationMs = 3_000L)
        assertEquals(3_000L, spec.holdDurationMs)

        assertEquals(SolHoldOutcome.TAP, resolveSolHoldOutcome(heldMs = 250L, completedHold = false, releasedInside = true))
        assertEquals(SolHoldOutcome.TAP, resolveSolHoldOutcome(heldMs = 2_999L, completedHold = false, releasedInside = true))
        assertEquals(SolHoldOutcome.HOLD_COMPLETED, resolveSolHoldOutcome(heldMs = 3_000L, completedHold = false, releasedInside = true))
        assertEquals(SolHoldOutcome.HOLD_COMPLETED, resolveSolHoldOutcome(heldMs = 1_000L, completedHold = true, releasedInside = false))
        assertEquals(SolHoldOutcome.CANCELLED, resolveSolHoldOutcome(heldMs = 2_500L, completedHold = false, releasedInside = false))

        val disclosure = SolDisclosureState(initialExpanded = false)
        assertFalse(disclosure.expanded)
        disclosure.toggle()
        assertTrue(disclosure.expanded)
        disclosure.close()
        assertFalse(disclosure.expanded)
        disclosure.open()
        assertTrue(disclosure.expanded)

        val selection = SolSelectionState("all")
        assertTrue(selection.isSelected("all"))
        selection.select("ai")
        assertFalse(selection.isSelected("all"))
        assertTrue(selection.isSelected("ai"))
    }

    @Test
    fun meterThresholdsAndElapsedTimeFormattingAreAccurate() {
        assertEquals(SolTone.Accent, resolveSolMeterTone(0.0f))
        assertEquals(SolTone.Accent, resolveSolMeterTone(0.74f))
        assertEquals(SolTone.Warning, resolveSolMeterTone(0.75f))
        assertEquals(SolTone.Warning, resolveSolMeterTone(0.89f))
        assertEquals(SolTone.Danger, resolveSolMeterTone(0.90f))
        assertEquals(SolTone.Danger, resolveSolMeterTone(1.5f))

        assertEquals("0s", formatSolElapsedShort(-100L))
        assertEquals("59s", formatSolElapsedShort(59_000L))
        assertEquals("1m 5s", formatSolElapsedShort(65_000L))
        assertEquals("1h 2m", formatSolElapsedShort(3_720_000L))

        assertEquals(SolTone.Accent, solStatusTone(SolStatusKind.Running))
        assertEquals(SolTone.Success, solStatusTone(SolStatusKind.Completed))
        assertEquals(SolTone.Warning, solStatusTone(SolStatusKind.Paused))
        assertEquals(SolTone.Warning, solStatusTone(SolStatusKind.WaitingApproval))
        assertEquals(SolTone.Danger, solStatusTone(SolStatusKind.Failed))
    }

    @Test
    fun resolvedToneColorsGuaranteeWcagContrastAcrossAllPresetsInLightAndDark() {
        for (preset in ThemePresetCatalog.PRESETS) {
            for (dark in listOf(false, true)) {
                val colors = galiaisColors(preset.config, dark = dark)
                val surfaceBg = if (dark) colors.surface else colors.canvas
                for (tone in SolTone.entries) {
                    val solid = resolveToneColors(colors, tone, SolButtonVariant.Solid, enabled = true)
                    val solidRatio = ColorEngine.contrastRatio(solid.content, solid.container)
                    assertTrue(
                        "Preset ${preset.id} dark=$dark tone=$tone Solid contrast=$solidRatio must be >= 3.0",
                        solidRatio >= 3.0,
                    )

                    val tonal = resolveToneColors(colors, tone, SolButtonVariant.Tonal, enabled = true)
                    val tonalRatio = ColorEngine.contrastRatio(tonal.content, tonal.container)
                    assertTrue(
                        "Preset ${preset.id} dark=$dark tone=$tone Tonal contrast=$tonalRatio must be >= 4.45",
                        tonalRatio >= 4.45,
                    )

                    val outline = resolveToneColors(colors, tone, SolButtonVariant.Outline, enabled = true)
                    val outlineRatio = ColorEngine.contrastRatio(outline.content, surfaceBg)
                    assertTrue(
                        "Preset ${preset.id} dark=$dark tone=$tone Outline contrast=$outlineRatio must be >= 4.45",
                        outlineRatio >= 4.45,
                    )

                    val ghost = resolveToneColors(colors, tone, SolButtonVariant.Ghost, enabled = true)
                    val ghostRatio = ColorEngine.contrastRatio(ghost.content, surfaceBg)
                    assertTrue(
                        "Preset ${preset.id} dark=$dark tone=$tone Ghost contrast=$ghostRatio must be >= 4.45",
                        ghostRatio >= 4.45,
                    )
                }
            }
        }
    }

    @Test
    fun componentRegistryMatchesJsonManifestAndSupportsAgentDiscovery() {
        val ids = SolComponentRegistry.all.map { it.id }
        assertEquals("Component IDs must be unique", ids.size, ids.toSet().size)
        assertEquals(6, SolComponentLayer.entries.size)
        for (layer in SolComponentLayer.entries) {
            assertTrue(layer.code, SolComponentRegistry.byLayer(layer).isNotEmpty())
        }
        assertTrue(SolComponentRegistry.byCategory(SolComponentCategory.AI_AGENT).size >= 6)

        assertEquals(74, SolComponentRegistry.all.size)
        assertNotNull(SolComponentRegistry.find("sol-linear-progress"))
        assertNotNull(SolComponentRegistry.find("sol-scroll-edge-fade"))
        assertNotNull(SolComponentRegistry.find("sol-hold-action-button"))
        assertNotNull(SolComponentRegistry.find("sol-command-palette"))
        assertNotNull(SolComponentRegistry.find("sol-agent-branch-graph"))
        assertNotNull(SolComponentRegistry.find("sol-fluid-orb"))
        assertNotNull(SolComponentRegistry.find("sol-sound-kit"))
        assertNotNull(SolComponentRegistry.find("sol-switch"))
        assertNotNull(SolComponentRegistry.find("sol-slider"))
        assertNotNull(SolComponentRegistry.find("sol-segmented-control"))
        assertNotNull(SolComponentRegistry.find("sol-context-meter"))
        assertNotNull(SolComponentRegistry.find("sol-skeleton"))
        assertNotNull(SolComponentRegistry.find("sol-dialog-frame"))
        assertTrue(SolComponentRegistry.search("approval").any { it.id == "sol-approval-frame" })
        assertTrue(SolComponentRegistry.search("Libraries.dev").any { it.id == "sol-border-beam" })
        assertTrue(SolComponentRegistry.search("callout").any { it.id == "sol-callout" })
        assertTrue(SolComponentRegistry.search("waterfall").any { it.id == "sol-trace-waterfall" })

        val runtimeJson = SolComponentRegistry.toJsonCatalog()
        assertEquals(SolComponentRegistry.all.size, runtimeJson.getInt("count"))

        val root = repoRoot()
        val manifestFile = File(root, "docs/design/component-registry.json")
        assertTrue("Missing component-registry.json", manifestFile.isFile)
        val generated = File(root, "app/build/reports/design/component-registry.json")
        generated.parentFile?.mkdirs()
        generated.writeText(runtimeJson.toString(2) + "\n")
        val manifest = JSONObject(manifestFile.readText())
        fun normalized(value: Any): Any = when (value) {
            is JSONObject -> value.keys().asSequence().associateWith { normalized(value.get(it)) }
            is org.json.JSONArray -> (0 until value.length()).map { normalized(value.get(it)) }
            else -> value
        }
        assertEquals("Review $generated and sync $manifestFile", normalized(runtimeJson), normalized(manifest))
        assertEquals(SolComponentRegistry.SCHEMA_VERSION, manifest.getString("schemaVersion"))
        assertEquals(SolComponentRegistry.PACKAGE_NAME, manifest.getString("package"))
        assertEquals(SolComponentRegistry.all.size, manifest.getInt("count"))
        val jsonArr = manifest.getJSONArray("components")
        assertEquals(SolComponentRegistry.all.size, jsonArr.length())
        for (i in 0 until jsonArr.length()) {
            val item = jsonArr.getJSONObject(i)
            val id = item.getString("id")
            val spec = SolComponentRegistry.find(id)
            assertNotNull("Manifest item $id must exist in SolComponentRegistry", spec)
            assertEquals("Layer mismatch for $id", spec!!.layer.code, item.getString("layer"))
            assertEquals("Category mismatch for $id", spec.category.code, item.getString("category"))
        }
    }

    @Test
    fun packAFormsToastsAndCommandPaletteLogicWorks() {
        assertEquals(15.0, stepSolNumber(10.0, 1, min = 0.0, max = 20.0, step = 5.0), 1e-6)
        assertEquals(20.0, stepSolNumber(18.0, 1, min = 0.0, max = 20.0, step = 5.0), 1e-6)
        assertEquals(0.0, stepSolNumber(2.0, -1, min = 0.0, max = 20.0, step = 5.0), 1e-6)
        assertEquals(0.3, stepSolNumber(0.1, 2, min = 0.0, max = 1.0, step = 0.1), 1e-6)

        assertEquals("123456", sanitizeSolOtp("12a3-4b5678", length = 6, digitsOnly = true))
        assertEquals("AB12C", sanitizeSolOtp("a b-1 2_c", length = 6, digitsOnly = false).uppercase())

        val options = listOf(
            SolSelectOption("codex", "Codex CLI", "OpenAI 本地编码代理", "gpt"),
            SolSelectOption("claude", "Claude Code", "Anthropic 终端智能体", "sonnet"),
        )
        assertEquals(1, filterSolOptions(options, "anthropic").size)
        assertEquals("codex", filterSolOptions(options, "gpt").single().id)

        val toasts = SolToastController(maxVisible = 2)
        toasts.show(SolToastItem("t1", "已保存"))
        toasts.show(SolToastItem("t2", "构建中"))
        toasts.show(SolToastItem("t3", "已部署", tone = SolTone.Success))
        assertEquals(listOf("t3", "t2"), toasts.items.map { it.id })
        toasts.show(SolToastItem("t2", "构建完成"))
        assertEquals(listOf("t2", "t3"), toasts.items.map { it.id })
        toasts.dismiss("t3")
        assertEquals(listOf("t2"), toasts.items.map { it.id })

        val commands = listOf(
            SolCommandItem("c1", "切换主题", group = "外观", keywords = "theme"),
            SolCommandItem("c2", "打开终端", group = "工作区", keywords = "shell"),
        )
        val grouped = filterSolCommands(commands, "theme")
        assertEquals(setOf("外观"), grouped.keys)
        assertEquals("c1", grouped["外观"]?.single()?.id)
    }

    @Test
    fun packBGesturesAndMultiAgentCanvasLayoutWorkSafely() {
        assertEquals(SolSwipeSnap.OPEN, resolveSolSwipeSnap(offsetPx = -95f, velocityPxPerSec = 0f, revealWidthPx = 200f))
        assertEquals(SolSwipeSnap.CLOSED, resolveSolSwipeSnap(offsetPx = -40f, velocityPxPerSec = 0f, revealWidthPx = 200f))
        assertEquals(SolSwipeSnap.OPEN, resolveSolSwipeSnap(offsetPx = -10f, velocityPxPerSec = -600f, revealWidthPx = 200f))
        assertEquals(SolSwipeSnap.CLOSED, resolveSolSwipeSnap(offsetPx = -180f, velocityPxPerSec = 600f, revealWidthPx = 200f))

        assertEquals(listOf("b", "c", "a"), reorderSolList(listOf("a", "b", "c"), 0, 2))
        assertEquals(listOf("a", "b", "c"), reorderSolList(listOf("a", "b", "c"), -1, 2))

        assertEquals(0.05f, computeSolSplitFraction(-10f, 300f), 1e-6f)
        assertEquals(0.95f, computeSolSplitFraction(500f, 300f), 1e-6f)
        assertEquals(0.5f, computeSolSplitFraction(150f, 300f), 1e-6f)

        val branches = layoutSolBranchGraph(
            listOf(
                SolBranchNode("n1", "主规划", lane = -1, isCheckpoint = true),
                SolBranchNode("n2", "审查代理", lane = 5, parentId = "n1", status = SolStatusKind.Running),
                SolBranchNode("n3", "汇总节点", lane = 0, parentId = "n2", mergeToId = "n1"),
            ),
        )
        assertEquals(3, branches.size)
        assertEquals(2, branches.first().laneCount)
        assertEquals(0, branches[0].laneIndex)
        assertEquals(1, branches[1].laneIndex)

        val bars = computeSolWaterfallBars(
            listOf(
                SolTraceSpan("s1", "Root", startMs = 1000L, durationMs = 1000L, depth = 0),
                SolTraceSpan("s2", "Fast", startMs = 1500L, durationMs = 1L, depth = 1),
            ),
            minWidthFraction = 0.04f,
        )
        assertEquals(0f, bars[0].startFraction, 1e-6f)
        assertEquals(1f, bars[0].widthFraction, 1e-6f)
        assertEquals(0.5f, bars[1].startFraction, 1e-6f)
        assertTrue(bars[1].widthFraction >= 0.04f)
        assertTrue(computeSolWaterfallBars(emptyList()).isEmpty())

        val clamped = clampSolCanvasViewport(SolCanvasViewport(scale = 5f, offsetX = -3000f, offsetY = 4000f))
        assertEquals(2.2f, clamped.scale, 1e-6f)
        assertEquals(-1200f, clamped.offsetX, 1e-6f)
        assertEquals(1200f, clamped.offsetY, 1e-6f)
    }

    @Test
    fun packCShadersVoiceAndSoundSynthesisRespectBoundsAndSilence() {
        assertEquals(0.28f, smoothSolAudioLevel(0f, 1.5f, alpha = 0.28f), 1e-4f)
        assertEquals(0.72f, smoothSolAudioLevel(1f, -0.5f, alpha = 0.28f), 1e-4f)

        assertEquals(0f, computeSolGridRevealAlpha(0, 0, 8, 6, progress = 0f), 1e-6f)
        assertEquals(1f, computeSolGridRevealAlpha(7, 5, 8, 6, progress = 1f), 1e-6f)
        val topLeftMid = computeSolGridRevealAlpha(0, 0, 8, 6, progress = 0.5f)
        val bottomRightMid = computeSolGridRevealAlpha(7, 5, 8, 6, progress = 0.5f)
        assertTrue(topLeftMid >= bottomRightMid)

        assertEquals(1f, computeSolGooeyBridgeFactor(0f), 1e-6f)
        assertEquals(0f, computeSolGooeyBridgeFactor(1.4f), 1e-6f)

        for (cue in SolSoundCue.entries) {
            val pcm = synthesizeSolTonePcm(cue)
            assertTrue("Sound cue $cue must synthesize samples", pcm.size >= 64)
            assertEquals("Sound cue $cue must start at zero envelope", 0, pcm.first().toInt())
            assertTrue("Sound cue $cue must taper off without click", abs(pcm.last().toInt()) < 300)
        }
    }

    @Test
    fun completionPackControlsBreadcrumbsStepperAvatarAndContextMeterWork() {
        assertEquals(listOf("home", "…", "ui", "ds"), collapseSolBreadcrumbs(listOf("home", "agent", "workspace", "Galiais", "ui", "ds"), maxVisible = 4))
        assertEquals(listOf("a", "b"), collapseSolBreadcrumbs(listOf("a", "", "  ", "b"), maxVisible = 4))

        assertEquals(SolStatusKind.Completed, resolveSolStepStatus(0, activeIndex = 1))
        assertEquals(SolStatusKind.Running, resolveSolStepStatus(1, activeIndex = 1))
        assertEquals(SolStatusKind.Failed, resolveSolStepStatus(1, activeIndex = 1, failed = true))
        assertEquals(SolStatusKind.Pending, resolveSolStepStatus(2, activeIndex = 1))

        assertEquals("CC", extractSolAvatarInitials("Claude Code"))
        assertEquals("前端", extractSolAvatarInitials("前端专家"))
        assertEquals("?", extractSolAvatarInitials("   "))

        assertEquals("0", formatSolCompactTokenCount(-5L))
        assertEquals("950", formatSolCompactTokenCount(950L))
        assertEquals("64K", formatSolCompactTokenCount(64_000L))
        assertEquals("1.5M", formatSolCompactTokenCount(1_500_000L))
    }

    @Test
    fun designSystemSourceEnforcesReducedMotionAndZeroInfiniteTransitions() {
        val root = repoRoot()
        val dsDir = File(root, "app/src/main/java/com/galiais/agent/ui/ds")
        val dsFiles = dsDir.listFiles { f -> f.isFile && f.extension == "kt" }?.toList().orEmpty()
        assertTrue("Expected at least 13 DS Kotlin files (core + packs A/B/C + completion)", dsFiles.size >= 13)

        val sduiSrc = File(root, "app/src/main/java/com/galiais/agent/ui/SduiExtendedNodes.kt").readText()
        assertTrue(sduiSrc.contains("SolCallout("))
        assertTrue(sduiSrc.contains("SolAgentBranchGraph("))
        assertTrue(sduiSrc.contains("SolTraceWaterfall("))
        assertTrue(sduiSrc.contains("SolContextMeter("))

        for (file in dsFiles) {
            val src = file.readText()
            assertFalse(
                "${file.name} must not use raw rememberInfiniteTransition; use AmbientAnimationClock instead",
                src.contains("rememberInfiniteTransition("),
            )
        }

        val shadersSrc = File(dsDir, "SolShadersAndVoice.kt").readText()
        assertTrue("AGSL must guard against < API 33", shadersSrc.contains("Build.VERSION_CODES.TIRAMISU"))
        assertTrue("Shaders must sync with AmbientAnimationClock", shadersSrc.contains("AmbientAnimationClock"))

        val soundSrc = File(dsDir, "SolSoundKit.kt").readText()
        assertTrue("SoundKit must default to disabled opt-in", soundSrc.contains("compositionLocalOf { false }"))

        val motionSrc = File(root, "app/src/main/java/com/galiais/agent/ui/Motion.kt").readText()
        assertTrue(motionSrc.contains("val LocalReducedMotion"))
        assertTrue(motionSrc.contains("!LocalReducedMotion.current"))

        val themeSrc = File(root, "app/src/main/java/com/galiais/agent/ui/Theme.kt").readText()
        assertTrue(themeSrc.contains("LocalReducedMotion provides"))

        val aiSrc = File(dsDir, "SolAiComponents.kt").readText()
        assertTrue(aiSrc.contains("AmbientAnimationClock"))
        assertTrue(aiSrc.contains("SolAiEffectPolicy.resolve"))

        assertTrue(File(root, "docs/design/UI_ECOSYSTEM_BENCHMARK.md").isFile)
        assertTrue(File(root, "docs/design/GALIAIS_UI_SPEC.md").isFile)
    }

    @Test
    fun auditP0P1RegressionAndSourceGuardsWork() {
        // 1. Waterfall IEEE-754 near-end edge case must not throw IllegalArgumentException
        val nearEndBars = computeSolWaterfallBars(
            listOf(
                SolTraceSpan("root", "Root", startMs = 1_000L, durationMs = 1_000L, depth = 0),
                SolTraceSpan("tail", "Tail", startMs = 1_999L, durationMs = 1L, depth = 1),
            ),
            minWidthFraction = 0.03f,
        )
        assertEquals(2, nearEndBars.size)
        val tailBar = nearEndBars[1]
        assertTrue(tailBar.startFraction in 0f..1f)
        assertTrue(tailBar.widthFraction >= 0f)
        assertTrue(tailBar.startFraction + tailBar.widthFraction <= 1.0001f)

        // 2. NaN / Infinity / reversed-bounds hardening across pure helpers
        val nanStep = stepSolNumber(Double.NaN, deltaSteps = 1, min = 0.0, max = 10.0, step = 1.0)
        assertTrue(nanStep.isFinite() && nanStep in 0.0..10.0)
        val revStep = stepSolNumber(5.0, deltaSteps = 1, min = 10.0, max = 2.0, step = Double.NaN)
        assertTrue(revStep.isFinite() && revStep in 2.0..10.0)

        val safeSplit = computeSolSplitFraction(Float.NaN, Float.NaN, minFraction = 0.8f, maxFraction = 0.2f)
        assertTrue(safeSplit.isFinite() && safeSplit in 0.2f..0.8f)

        val safeViewport = clampSolCanvasViewport(
            SolCanvasViewport(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY),
            minScale = 2f,
            maxScale = 0.5f,
            maxPanPx = -10f,
        )
        assertTrue(safeViewport.scale.isFinite())
        assertTrue(safeViewport.offsetX.isFinite())
        assertTrue(safeViewport.offsetY.isFinite())

        val safeLevel = smoothSolAudioLevel(Float.NaN, Float.POSITIVE_INFINITY, alpha = Float.NaN)
        val safeReveal = computeSolGridRevealAlpha(0, 0, 8, 6, Float.NaN)
        val safeGooey = computeSolGooeyBridgeFactor(Float.NaN)
        assertTrue(safeLevel.isFinite() && safeLevel in 0f..1f)
        assertTrue(safeReveal.isFinite() && safeReveal in 0f..1f)
        assertTrue(safeGooey.isFinite() && safeGooey in 0f..1f)
        assertEquals(SolTone.Accent, resolveSolMeterTone(Float.NaN))
        assertEquals(SolTone.Accent, resolveSolMeterTone(Float.POSITIVE_INFINITY))
        assertEquals(SolTone.Danger, resolveSolMeterTone(1.5f))

        // 3. Breadcrumb entries preserve original non-blank indices across ellipsis collapse
        val entries = resolveSolBreadcrumbEntries(
            listOf("home", "", "agent", "workspace", "Galiais", "ui", "ds"),
            maxVisible = 4,
        )
        assertEquals(
            listOf(
                SolBreadcrumbEntry(0, "home"),
                SolBreadcrumbEntry(-1, "…", isEllipsis = true),
                SolBreadcrumbEntry(5, "ui"),
                SolBreadcrumbEntry(6, "ds"),
            ),
            entries,
        )

        // 4. Flow edge coordinate math respects DPI density, canvas scale, and pan
        val edgePt = computeSolFlowEdgePoint(nodeDp = 100f, offsetDp = 24f, density = 3f, scale = 1.5f, panPx = 40f)
        assertEquals((100f + 24f) * 3f * 1.5f + 40f, edgePt, 1e-4f)

        // 5. Compact token count formatting is Locale-independent (period decimal under comma locales)
        val prevLocale = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            assertEquals("1.5M", formatSolCompactTokenCount(1_500_000L))
        } finally {
            Locale.setDefault(prevLocale)
        }

        // 6. P0/P1 source guards for runtime isolation, resource lifecycle, and Compose state
        val root = repoRoot()
        val uiDir = File(root, "app/src/main/java/com/galiais/agent/ui")
        val dsDir = File(uiDir, "ds")

        val shadersSrc = File(dsDir, "SolShadersAndVoice.kt").readText()
        assertTrue(shadersSrc.contains("interface SolAgslHandle"))
        assertTrue(shadersSrc.contains("@RequiresApi(Build.VERSION_CODES.TIRAMISU)"))
        assertTrue(shadersSrc.contains("class SolAgslShaderHandle"))

        val soundSrc = File(dsDir, "SolSoundKit.kt").readText()
        assertTrue(soundSrc.contains("object SolSoundPlaybackEngine"))
        assertTrue(soundSrc.contains("MAX_CONCURRENT_TRACKS"))
        assertFalse(soundSrc.substringAfter("class SolSoundKit").contains("CoroutineScope("))

        val framesSrc = File(dsDir, "SolMediaSkeletonAndFrames.kt").readText()
        assertTrue(framesSrc.contains("Locale.US"))
        assertTrue(framesSrc.contains("weight(1f, fill = false)"))

        val animatedVisRegex = Regex("""AnimatedVisibility\s*\(\s*visible\s*=\s*true""")
        val toastSrc = File(dsDir, "SolCommandAndToast.kt").readText()
        val formsSrc = File(dsDir, "SolFormsAndOverlays.kt").readText()
        assertFalse("SolCommandAndToast must use MutableTransitionState for entry animation", animatedVisRegex.containsMatchIn(toastSrc))
        assertFalse("SolFormsAndOverlays must use MutableTransitionState for popover animation", animatedVisRegex.containsMatchIn(formsSrc))

        val motionSrc = File(uiDir, "Motion.kt").readText()
        assertTrue(motionSrc.contains("ContentObserver"))
        assertTrue(motionSrc.contains("ANIMATOR_DURATION_SCALE"))

        val sduiSrc = File(uiDir, "SduiExtendedNodes.kt").readText()
        assertTrue(sduiSrc.contains("safeFiniteDouble"))
    }

    @Test
    fun linearProgressMathAndZeroRawMaterial3LinearProgressGuard() {
        // 0%、负数、非有限值及零宽画布必须返回 0f（彻底消除零值残留圆点）
        assertEquals(0f, computeSolProgressFillWidth(0f, 300f, 15f), 1e-4f)
        assertEquals(0f, computeSolProgressFillWidth(-0.5f, 300f, 15f), 1e-4f)
        assertEquals(0f, computeSolProgressFillWidth(Float.NaN, 300f, 15f), 1e-4f)
        assertEquals(0f, computeSolProgressFillWidth(Float.POSITIVE_INFINITY, 300f, 15f), 1e-4f)
        assertEquals(0f, computeSolProgressFillWidth(0.5f, 0f, 15f), 1e-4f)

        // 极小非零百分比保持圆头胶囊最小可见宽度，常见与满格比例精确对齐
        assertEquals(15f, computeSolProgressFillWidth(0.005f, 300f, 15f), 1e-4f)
        assertEquals(15f, computeSolProgressFillWidth(0.05f, 300f, 15f), 1e-4f)
        assertEquals(150f, computeSolProgressFillWidth(0.5f, 300f, 15f), 1e-4f)
        assertEquals(300f, computeSolProgressFillWidth(1f, 300f, 15f), 1e-4f)
        assertEquals(300f, computeSolProgressFillWidth(1.5f, 300f, 15f), 1e-4f)

        val phases = listOf(0f, 0.15f, 0.45f, 0.72f, 0.9f, 1f, -0.3f, Float.NaN, Float.POSITIVE_INFINITY)
        for (p in phases) {
            val (start, end) = computeSolIndeterminateSpan(p)
            assertTrue("start must be finite for phase=$p", start.isFinite())
            assertTrue("end must be finite for phase=$p", end.isFinite())
            assertTrue("span out of range [$start, $end] for phase=$p", start in 0f..1f && end in 0f..1f && start <= end)
        }
        val (midStart, midEnd) = computeSolIndeterminateSpan(0.45f)
        assertTrue("Expected visible indeterminate sweep width at phase 0.45", midEnd - midStart > 0.2f)

        // 全仓守卫：禁止任何生产源码残留 Material 3 原生 LinearProgressIndicator
        val root = repoRoot()
        val mainPkgDir = File(root, "app/src/main/java/com/galiais/agent")
        val ktFiles = mainPkgDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(ktFiles.isNotEmpty())
        for (file in ktFiles) {
            val src = file.readText()
            assertFalse("${file.name} must use SolLinearProgress / GaliaisProgressBar instead of LinearProgressIndicator(", src.contains("LinearProgressIndicator("))
            assertFalse("${file.name} must not import Material 3 LinearProgressIndicator", src.contains("import androidx.compose.material3.LinearProgressIndicator"))
        }

        val feedbackSrc = File(root, "app/src/main/java/com/galiais/agent/ui/ds/SolLayoutAndFeedback.kt").readText()
        assertTrue(feedbackSrc.contains("fun SolLinearProgress("))
        assertTrue(feedbackSrc.contains("progressSemantics("))
    }

    @Test
    fun scrollEdgeFadeMathAndScaffoldAntiClippingGuardsWork() {
        assertEquals(0f, computeSolScrollFadeStrength(0f, 24f), 1e-4f)
        assertEquals(0f, computeSolScrollFadeStrength(-5f, 24f), 1e-4f)
        assertEquals(0f, computeSolScrollFadeStrength(0.4f, 24f), 1e-4f)
        assertEquals(0f, computeSolScrollFadeStrength(Float.NaN, 24f), 1e-4f)
        assertEquals(0f, computeSolScrollFadeStrength(Float.POSITIVE_INFINITY, 24f), 1e-4f)
        assertEquals(0.5f, computeSolScrollFadeStrength(12f, 24f), 1e-4f)
        assertEquals(1f, computeSolScrollFadeStrength(24f, 24f), 1e-4f)
        assertEquals(1f, computeSolScrollFadeStrength(120f, 24f), 1e-4f)
        assertEquals(1f, computeSolScrollFadeStrength(10f, 0f), 1e-4f)

        val root = repoRoot()
        val uiDir = File(root, "app/src/main/java/com/galiais/agent/ui")

        val feedbackSrc = File(uiDir, "ds/SolLayoutAndFeedback.kt").readText()
        assertTrue(feedbackSrc.contains("fun Modifier.solScrollEdgeFade("))
        assertTrue(feedbackSrc.contains("CompositingStrategy.Offscreen"))
        assertTrue(feedbackSrc.contains("BlendMode.DstIn"))
        assertTrue("topFadeHeight must default to 0.dp to prevent top text occlusion", feedbackSrc.contains("topFadeHeight: Dp = 0.dp"))
        assertFalse("solScrollEdgeFade must not contain an opaque-to-transparent 0.22f cutout plateau", feedbackSrc.contains("0.22f to Color.Transparent"))

        val componentsSrc = File(uiDir, "Components.kt").readText()
        assertTrue(componentsSrc.substringAfter("fun SubPageScaffold(").substringBefore("\n}").contains("SolPageFrame("))
        val subPageBody = File(uiDir, "ds/SolTemplates.kt").readText().substringAfter("fun SolPageFrame(")
        assertTrue(subPageBody.contains("solVerticalScrollFade("))
        assertTrue(subPageBody.contains("topFadeHeight = 0.dp"))
        assertFalse(
            "SubPageScaffold must not append trailing Spacer inside spacedBy Column",
            subPageBody.contains("if (scrollable) Spacer(Modifier.height(24.dp))"),
        )
        val popoverSrc = File(uiDir, "AnchoredPopover.kt").readText()
        assertTrue("InWindowPopoverHost must mount InWindowModalOverlay", popoverSrc.contains("InWindowModalOverlay("))

        val primitivesSrc = File(uiDir, "UiPrimitives.kt").readText()
        assertTrue(primitivesSrc.substringAfter("fun GaliaisSheetScaffold(").contains("solVerticalScrollFade("))
        assertTrue("GaliaisAlertDialog must dispatch via in-window GPU modal host", primitivesSrc.contains("GaliaisModalHostDispatch("))
        assertTrue("Secondary-window modal fallback must clear OS dim/blur", primitivesSrc.contains("fun SyncTransparentModalDialogWindow("))

        val generalSrc = File(uiDir, "GeneralSettingsScreen.kt").readText()
        assertFalse(
            "GeneralSettingsScreen must not stack extra bottom Spacer below reset button",
            generalSrc.substringAfter("恢复默认设置").substringBefore("if (confirmReset)").contains("Spacer(Modifier.height(16.dp))"),
        )

        val guardedScreens = listOf(
            "SettingsScreen.kt",
            "AgentsScreen.kt",
            "ConversationListScreen.kt",
            "FilesScreen.kt",
            "SshScreen.kt",
            "ThemeSettingsScreen.kt",
            "UsageScreen.kt",
            "AgentCloneStudioScreen.kt",
            "LinuxEnvManagerScreen.kt",
            "LinuxEnvDetailScreen.kt",
            "ComputerUseScreen.kt",
            "ToolchainStudioScreen.kt",
            "DebugToolboxScreen.kt",
        )
        for (name in guardedScreens) {
            val src = File(uiDir, name).readText()
            val hasFade = src.contains("solVerticalScrollFade(") ||
                src.contains("solLazyListEdgeFade(") ||
                src.contains("solLazyGridEdgeFade(")
            assertTrue("$name must apply edge fade to prevent header clipping artifacts", hasFade)
        }
    }

    @Test
    fun unifiedCustomSwitchAndAnchoredDropdownGuardsWork() {
        val root = repoRoot()
        val mainPkgDir = File(root, "app/src/main/java/com/galiais/agent")
        val ktFiles = mainPkgDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(ktFiles.isNotEmpty())
        val rawSwitchCall = Regex("""(?<![A-Za-z0-9_])Switch\(""")
        for (file in ktFiles) {
            val src = file.readText()
            assertFalse("${file.name} must not import raw Material 3 Switch", src.contains("import androidx.compose.material3.Switch"))
            assertFalse("${file.name} must use GaliaisSwitch/SolSwitch instead of raw Switch(", rawSwitchCall.containsMatchIn(src))
        }

        val componentsSrc = File(root, "app/src/main/java/com/galiais/agent/ui/Components.kt").readText()
        assertFalse("Components.kt must not import raw Material 3 DropdownMenu", componentsSrc.contains("import androidx.compose.material3.DropdownMenu"))
        assertTrue("GaliaisDropdownMenu must route through GaliaisAnchoredPopover", componentsSrc.substringAfter("fun GaliaisDropdownMenu(").substringBefore("internal data class PopoverVerticalPlacement").contains("GaliaisAnchoredPopover("))
        assertTrue("GaliaisDropdownMenu must support matchAnchorWidth", componentsSrc.contains("matchAnchorWidth: Boolean = false"))
        val toggleRowSrc = componentsSrc.substringAfter("fun SettingsToggleRow(").substringBefore("fun SearchBar(")
        val settings = File(root, "app/src/main/java/com/galiais/agent/ui/ds/SolSettings.kt").readText()
        val labels = File(root, "app/src/main/java/com/galiais/agent/ui/ds/SolTextAndProgress.kt").readText()
        assertTrue(toggleRowSrc.contains("SolSettingsToggle(") && settings.contains("SolLabelBlock("))
        assertTrue("SettingsToggleRow must keep generous horizontal spacing", settings.contains("Arrangement.spacedBy(SolControlSpec.SettingsToggleGap)") && SolControlSpec.SettingsToggleGap == 14.dp)
        assertTrue("SettingsToggleRow must guard title ellipsis", labels.contains("overflow = TextOverflow.Ellipsis"))
    }

    @Test
    fun unifiedLegacyComponentReplacementTabsAndAgentTintContrastGuardsWork() {
        // 1. Variable-width sliding indicator math
        val lefts = floatArrayOf(0f, 64f, 148f, 220f)
        val widths = floatArrayOf(60f, 80f, 68f, 92f)
        val (l0, w0) = computeVariableSlidingIndicatorBoundsPx(lefts, widths, 0f)
        assertEquals(0f, l0, 1e-4f)
        assertEquals(60f, w0, 1e-4f)
        val (lMid, wMid) = computeVariableSlidingIndicatorBoundsPx(lefts, widths, 1.5f)
        assertEquals(106f, lMid, 1e-4f)
        assertEquals(74f, wMid, 1e-4f)
        val (lClampHi, wClampHi) = computeVariableSlidingIndicatorBoundsPx(lefts, widths, 99f)
        assertEquals(220f, lClampHi, 1e-4f)
        assertEquals(92f, wClampHi, 1e-4f)
        assertEquals(0f to 0f, computeVariableSlidingIndicatorBoundsPx(FloatArray(0), FloatArray(0), 0f))
        assertEquals(0f to 0f, computeVariableSlidingIndicatorBoundsPx(lefts, widths, Float.NaN))

        // 2. SolSlider pure math & snapping
        assertEquals(0f, resolveSolSliderFraction(0f, 200f, 10f), 1e-4f)
        assertEquals(0.5f, resolveSolSliderFraction(100f, 200f, 10f), 1e-4f)
        assertEquals(1f, resolveSolSliderFraction(200f, 200f, 10f), 1e-4f)
        assertEquals(0f, resolveSolSliderFraction(Float.NaN, 200f, 10f), 1e-4f)
        assertEquals(50f, snapSolSliderValue(52f, 0f..100f, steps = 3), 1e-4f) // intervals=4 -> 0, 25, 50, 75, 100
        assertEquals(0.85f, snapSolSliderValue(0.84f, 0.85f..1.25f, steps = 7), 1e-4f)
        assertEquals(1.0f, snapSolSliderValue(1.02f, 0.85f..1.25f, steps = 7), 1e-4f)
        assertEquals(10f, snapSolSliderValue(Float.NaN, 10f..20f, steps = 0), 1e-4f)

        // 3. Agent accent & opaque tint contrast across all presets and all engines
        val engines = listOf(
            "codex" to 0xFF10A37FL,
            "claude" to 0xFFD97757L,
            "antigravity" to 0xFF4285F4L,
            "pi" to 0xFF4F8EB3L,
            "custom-bright" to 0xFFFEF08AL,
            "custom-dark" to 0xFF0A0F2CL,
        )
        for (preset in ThemePresetCatalog.PRESETS) {
            for (dark in listOf(false, true)) {
                val colors = galiaisColors(preset.config, dark = dark)
                for ((engineId, hex) in engines) {
                    val (accent, tint) = resolveAgentAccentAndTint(engineId, hex, colors)
                    assertEquals("Preset ${preset.id} dark=$dark engine=$engineId tint must be opaque (alpha=1)", 1f, tint.alpha, 1e-5f)
                    if (engineId !in setOf("codex", "claude")) {
                        val onTint = ColorEngine.contrastRatio(accent, tint)
                        val onSurface = ColorEngine.contrastRatio(accent, colors.surface)
                        assertTrue("Preset ${preset.id} dark=$dark engine=$engineId accent/tint contrast=$onTint < 4.45", onTint >= 4.45)
                        assertTrue("Preset ${preset.id} dark=$dark engine=$engineId accent/surface contrast=$onSurface < 4.45", onSurface >= 4.45)
                    }
                }
            }
        }

        // 4. Full-repo zero Material 3 dependency & import guard (100% self-developed Compose Foundation DS)
        val root = repoRoot()
        val gradleBuild = File(root, "app/build.gradle.kts").readText()
        assertFalse("app/build.gradle.kts must not depend on androidx.compose.material3", gradleBuild.contains("androidx.compose.material3"))
        val mainPkgDir = File(root, "app/src/main/java/com/galiais/agent")
        val androidTestDir = File(root, "app/src/androidTest/java/com/galiais/agent")
        val allAppKtFiles = (mainPkgDir.walkTopDown() + androidTestDir.walkTopDown())
            .filter { it.isFile && it.extension == "kt" }
            .toList()
        for (file in allAppKtFiles) {
            val src = file.readText()
            assertFalse("${file.name} must not import androidx.compose.material3", src.contains("androidx.compose.material3"))
            assertFalse("${file.name} must not reference MaterialTheme", src.contains("MaterialTheme."))
            assertFalse("${file.name} must not use OutlinedTextField(", src.contains("OutlinedTextField("))
        }

        // 5. Scrollable tab bar, KeepAliveTabHost, ExtensionsScreen & ChatScreen run bar guards
        val uiDir = File(root, "app/src/main/java/com/galiais/agent/ui")
        val componentsSrc = File(uiDir, "Components.kt").readText()
        val scrTabSrc = componentsSrc.substringAfter("fun <T> GaliaisScrollableTabBar(").substringBefore("fun GaliaisSwitch(")
        assertTrue("GaliaisScrollableTabBar must use computeVariableSlidingIndicatorBoundsPx + drawBehind", scrTabSrc.contains("computeVariableSlidingIndicatorBoundsPx") && scrTabSrc.contains("drawBehind"))
        assertFalse("GaliaisScrollableTabBar must not use legacy LazyRow", scrTabSrc.contains("LazyRow("))
        assertFalse("GaliaisScrollableTabBar must not fade pills per-item via .solAnimatedSurface(", scrTabSrc.contains(".solAnimatedSurface("))

        val extSrc = File(uiDir, "ExtensionsScreen.kt").readText()
        assertFalse("ExtensionsScreen must not use DropdownMenuItem", extSrc.contains("DropdownMenuItem("))
        assertTrue("ExtensionsScreen must use GaliaisMenuRow", extSrc.contains("GaliaisMenuRow("))
        assertTrue("ExtensionsScreen must pin tabs with scrollable = false", extSrc.contains("scrollable = false"))
        val extHostIdx = extSrc.indexOf("KeepAliveTabHost(")
        val extScrollIdx = extSrc.indexOf("val tabScrollState = rememberScrollState()")
        assertTrue("ExtensionsScreen must create independent tabScrollState inside KeepAliveTabHost", extHostIdx >= 0 && extScrollIdx > extHostIdx)

        val primitivesSrc = File(uiDir, "UiPrimitives.kt").readText()
        val layers = File(uiDir, "NavigationMotion.kt").readText()
        assertTrue("KeepAliveTabHost must retain visited tabs by key", primitivesSrc.contains("RetainedTabs(") && layers.contains("key(page)"))
        assertTrue("A tab animation needs a departing layer and a moving destination",
            layers.contains("switch.outgoingOffset") && layers.contains("switch.incomingOffset"))
        assertTrue("The outgoing layer must stop receiving touches and accessibility actions",
            layers.contains("clearAndSetSemantics {}.consumePageTouches()"))
        val motion = File(uiDir, "TabContentMotion.kt").readText()
        assertTrue("Reduced motion and predictive back must bypass tab animation",
            motion.contains("!LocalReducedMotion.current") && motion.contains("!previewing") && motion.contains("last.previewing"))
        assertFalse("Keep text at its native size", layers.contains("scaleX") || layers.contains("scaleY"))

        val chatSrc = File(uiDir, "ChatScreen.kt").readText()
        assertFalse("ChatScreen must not keep legacy in-composer runBarTint strip", chatSrc.contains("runBarTint"))
        assertTrue("ChatScreen must mount external ChatQueueAndSteerDock", chatSrc.contains("ChatQueueAndSteerDock("))
        val composerBarSrc = File(uiDir, "ChatComposerBar.kt").readText()
        val dockSrc = composerBarSrc.substringAfter("internal fun ChatQueueAndSteerDock(")
        assertTrue("ChatQueueAndSteerDock must use theme-adaptive SolButton", dockSrc.contains("SolButton("))
        assertFalse("ChatQueueAndSteerDock must not hardcode engine accent colors", dockSrc.contains("agentAccent(") || dockSrc.contains("agentTint("))
    }

    @Test
    fun designSystemV2ConcentricSpecSingleKernelAndPopoverDiscipline() {
        // 1. Bounded 5-tier concentric radius scale across all presets and extreme corner multipliers
        val testConfigs = ThemePresetCatalog.PRESETS.map { it.id to it.config } +
            listOf(0.4f, 0.7f, 1.0f, 1.25f, 1.5f).map { c -> "corner-$c" to ThemeConfig(corner = c) } +
            listOf("hardware" to ThemeConfig(cardStyle = "hardware_tactile", buttonStyle = "chamfer_tactile", corner = 1.5f))

        for ((label, cfg) in testConfigs) {
            for (dark in listOf(false, true)) {
                val d = designOf(cfg, dark = dark)
                val tag = "$label dark=$dark"
                assertTrue("$tag microRadius=${d.microRadius} must be in 3..7dp", d.microRadius in 3.dp..7.dp)
                assertTrue("$tag controlRadius=${d.controlRadius} must be in 4..11dp", d.controlRadius in 4.dp..11.dp)
                assertTrue("$tag fieldRadius=${d.fieldRadius} must be <= 12dp", d.fieldRadius <= 12.dp)
                assertTrue("$tag popupRadius=${d.popupRadius} must be in 6..14dp", d.popupRadius in 6.dp..14.dp)
                assertTrue("$tag cardRadius=${d.cardRadius} must be <= 16dp (no pill-tube cards)", d.cardRadius <= 16.dp)
                assertTrue("$tag segmentedOuterRadius=${d.segmentedOuterRadius} must be <= 14dp", d.segmentedOuterRadius <= 14.dp)
                assertEquals(
                    "$tag menuRowRadius must stay concentric with popupRadius - 5dp",
                    (d.popupRadius - 5.dp).coerceAtLeast(4.dp),
                    d.menuRowRadius,
                )
                assertTrue("$tag microRadius <= controlRadius", d.microRadius <= d.controlRadius)
                assertTrue("$tag controlRadius <= popupRadius", d.controlRadius <= d.popupRadius)
            }
        }

        // 2. Unified segmented & popover surface tokens across all presets x light/dark
        for (preset in ThemePresetCatalog.PRESETS) {
            for (dark in listOf(false, true)) {
                val d = designOf(preset.config, dark = dark)
                val colors = galiaisColors(preset.config, dark = dark)
                val seg = resolveSolSegmentedTokens(colors, d)
                assertEquals("${preset.id} dark=$dark seg.trackBg must be opaque", 1f, seg.trackBg.alpha, 1e-5f)
                assertEquals("${preset.id} dark=$dark seg.activeBg must be opaque", 1f, seg.activeBg.alpha, 1e-5f)
                val activeContrast = ColorEngine.contrastRatio(seg.activeFg, seg.activeBg)
                assertTrue("${preset.id} dark=$dark seg active contrast=$activeContrast < 4.5", activeContrast >= 4.5)

                val pop = resolveSolPopoverSurfaceTokens(colors)
                assertEquals("${preset.id} dark=$dark popover background must be opaque", 1f, pop.background.alpha, 1e-5f)
                val popInkContrast = ColorEngine.contrastRatio(colors.ink, pop.background)
                assertTrue("${preset.id} dark=$dark popover ink contrast=$popInkContrast < 4.5", popInkContrast >= 4.5)
            }
        }

        // 3. SolControlSpec geometric sanity
        assertEquals(42.dp, SolControlSpec.SwitchWidth)
        assertEquals(24.dp, SolControlSpec.SwitchHeight)
        assertEquals(18.dp, SolControlSpec.SwitchThumbSize)
        assertEquals(3.dp, SolControlSpec.SwitchInset)
        assertTrue(SolControlSpec.MenuMinWidth in 150.dp..180.dp)
        assertTrue(SolControlSpec.MenuMaxWidth in 220.dp..260.dp)
        assertEquals(34.dp, SolControlSpec.SegmentedItemHeight)

        // 4. Source guards: single-kernel delegation, shrink-wrap zero-scrim popovers, and v2.0 spec doc
        val root = repoRoot()
        val uiDir = File(root, "app/src/main/java/com/galiais/agent/ui")
        val componentsSrc = File(uiDir, "Components.kt").readText()
        val switchSrc = componentsSrc.substringAfter("fun GaliaisSwitch(").substringBefore("fun GaliaisCheckbox(")
        val checkSrc = componentsSrc.substringAfter("fun GaliaisCheckbox(").substringBefore("fun GaliaisRadio(")
        val radioSrc = componentsSrc.substringAfter("fun GaliaisRadio(").substringBefore("fun GaliaisSlider(")
        assertTrue("GaliaisSwitch must delegate to SolSwitchVisual", switchSrc.contains("SolSwitchVisual("))
        assertTrue("GaliaisCheckbox must delegate to SolCheckboxVisual", checkSrc.contains("SolCheckboxVisual("))
        assertTrue("GaliaisRadio must delegate to SolRadioVisual", radioSrc.contains("SolRadioVisual("))

        val popoverSrc = File(uiDir, "AnchoredPopover.kt").readText()
        val popoverLayerSrc = popoverSrc.substringAfter("fun InWindowAnchoredPopoverLayer(").substringBefore("fun GaliaisAnchoredPopover(")
        assertFalse("InWindowAnchoredPopoverLayer must not paint a full-screen dark scrim", popoverLayerSrc.contains("scrimColor"))
        assertTrue("GaliaisAnchoredPopoverSurface must shrink-wrap menus with IntrinsicSize.Max", popoverSrc.contains("IntrinsicSize.Max"))
        assertTrue("GaliaisDropdownMenu must use SolControlSpec.MenuMinWidth", componentsSrc.contains("SolControlSpec.MenuMinWidth"))
        assertTrue("SegmentedPillBar must use resolveSolSegmentedTokens", componentsSrc.substringAfter("fun <T> SegmentedPillBar(").substringBefore("fun <T> GaliaisScrollableTabBar(").contains("resolveSolSegmentedTokens("))
        assertTrue("GaliaisScrollableTabBar must use resolveSolSegmentedTokens", componentsSrc.substringAfter("fun <T> GaliaisScrollableTabBar(").substringBefore("fun GaliaisSwitch(").contains("resolveSolSegmentedTokens("))

        val solControlsSrc = File(uiDir, "ds/SolControlsAndNavigation.kt").readText()
        assertTrue("SolSegmentedControl must use resolveSolSegmentedTokens", solControlsSrc.contains("resolveSolSegmentedTokens("))
        assertTrue("SolMenu must delegate to SolPopover", solControlsSrc.substringAfter("fun SolMenu(").contains("SolPopover("))

        val solOverlaysSrc = File(uiDir, "ds/SolFormsAndOverlays.kt").readText()
        assertTrue("SolPopover must use resolveSolPopoverSurfaceTokens", solOverlaysSrc.contains("resolveSolPopoverSurfaceTokens("))
        assertTrue("SolPopover must shrink-wrap with IntrinsicSize.Max", solOverlaysSrc.contains("IntrinsicSize.Max"))

        val specDoc = File(root, "docs/design/GALIAIS_UI_SPEC.md").readText()
        assertTrue("GALIAIS_UI_SPEC.md must codify v2.0 concentric radius & SolControlSpec rules", specDoc.contains("设计规范 v2.0") && specDoc.contains("SolControlSpec") && specDoc.contains("resolveSolPopoverSurfaceTokens"))

        // 5. Regression guard against D8 >= 256 DEX register truncation crash in ChatScreen
        val chatHoldersSrc = File(uiDir, "ChatScreenStateHolders.kt").readText()
        val chatOverlaysSrc = File(uiDir, "ChatScreenOverlays.kt").readText()
        assertTrue(
            "ChatScreen must group modal/session/draft MutableStates into @Stable state holders to stay strictly below 256 DEX registers",
            chatHoldersSrc.contains("class ChatUiOverlayState") &&
                chatHoldersSrc.contains("class ChatSessionUiState") &&
                chatHoldersSrc.contains("class ChatDraftUiState") &&
                chatOverlaysSrc.contains("fun ChatScreenSecondarySheets("),
        )
        val verifierSrc = File(root, "tools/verify-runtime-package.cjs").readText()
        assertTrue(
            "verify-runtime-package.cjs must enforce DEX register budget <= 255 across all app classes",
            verifierSrc.contains("function verifyDexRegisterBudget(") && verifierSrc.contains("maxAllowedRegisters = 255"),
        )

        // 6. Performance regression guards (caching, zero-alloc shapes, Modifier.Node, single-Canvas controls, zero offscreen FBO)
        val perfColors = galiaisColors(ThemeConfig(), dark = false)
        assertTrue(
            "resolveToneColors must cache per-palette instance (===)",
            resolveToneColors(perfColors, SolTone.Accent, SolButtonVariant.Tonal, true) ===
                resolveToneColors(perfColors, SolTone.Accent, SolButtonVariant.Tonal, true),
        )
        assertTrue(
            "resolveSolPopoverSurfaceTokens must cache per-palette instance (===)",
            resolveSolPopoverSurfaceTokens(perfColors) === resolveSolPopoverSurfaceTokens(perfColors),
        )
        val perfDesign = designOf(ThemeConfig(), dark = false)
        assertTrue("GaliaisDesign.cardShape must be pre-allocated (===)", perfDesign.cardShape === perfDesign.cardShape)
        assertTrue("GaliaisDesign.microShape must be pre-allocated (===)", perfDesign.microShape === perfDesign.microShape)
        assertTrue("GaliaisDesign.controlShape must be pre-allocated (===)", perfDesign.controlShape === perfDesign.controlShape)
        assertTrue("GaliaisDesign.popupShape must be pre-allocated (===)", perfDesign.popupShape === perfDesign.popupShape)
        assertTrue(
            "GaliaisDesign.cardShapeFor(FIRST) must be pre-allocated (===)",
            perfDesign.cardShapeFor(com.galiais.agent.ui.CardGroupPos.FIRST) ===
                perfDesign.cardShapeFor(com.galiais.agent.ui.CardGroupPos.FIRST),
        )

        val solPrimitivesSrc = File(uiDir, "ds/SolPrimitives.kt").readText()
        assertFalse("solPressScale must not import deprecated composed {}", solPrimitivesSrc.contains("import androidx.compose.ui.composed"))
        assertFalse("solPressScale must use ModifierNodeElement instead of deprecated composed {}", solPrimitivesSrc.contains("= composed {"))
        assertTrue("solPressScale must use ModifierNodeElement", solPrimitivesSrc.contains("ModifierNodeElement<SolPressScaleNode>"))
        assertTrue("solAnimatedSurface must cache Outline/Stroke via drawWithCache", solPrimitivesSrc.contains(".drawWithCache {"))

        val switchVisualSrc = solControlsSrc.substringAfter("fun SolSwitchVisual(").substringBefore("fun SolSwitch(")
        assertTrue("SolSwitchVisual must render via single Canvas", switchVisualSrc.contains("Canvas("))
        assertFalse("SolSwitchVisual must not recompose via by animateColorAsState", switchVisualSrc.contains("by animateColorAsState"))
        val radioVisualSrc = solControlsSrc.substringAfter("fun SolRadioVisual(").substringBefore("fun SolRadio(")
        assertTrue("SolRadioVisual must render via single Canvas", radioVisualSrc.contains("Canvas("))
        assertFalse("SolRadioVisual must not recompose via by animateFloatAsState", radioVisualSrc.contains("by animateFloatAsState"))

        val tagPillSrc = componentsSrc.substringAfter("fun TagPill(").substringBefore("fun SelectableChip(")
        val badge = File(uiDir, "ds/SolCoreComponents.kt").readText()
            .substringAfter("fun SolBadgeLabel(").substringBefore("fun SolTagAction(")
        assertTrue("TagPill must keep static badges independent of the action branch",
            tagPillSrc.substringAfter("if (onClick == null)").substringBefore("} else").contains("SolBadgeLabel("))
        assertTrue(badge.contains("SolSingleLineText("))
        for (cost in listOf("MutableInteractionSource", "animateColorAsState", "SolActionSurface(", ".clickable(")) {
            assertFalse("Static badges must not use $cost", cost in badge || cost in tagPillSrc)
        }
        val scrTabPerfSrc = componentsSrc.substringAfter("fun <T> GaliaisScrollableTabBar(").substringBefore("fun GaliaisSwitch(")
        assertFalse("Components.kt must not import CompositingStrategy", componentsSrc.contains("import androidx.compose.ui.graphics.CompositingStrategy"))
        assertFalse("GaliaisScrollableTabBar must avoid offscreen GPU FBO", scrTabPerfSrc.contains("compositingStrategy"))
    }

    @Test
    fun modalHostStateRoutesDialogsAboveActiveChildSheetsAndDialogs() {
        val mainView = Any()
        val sheet1View = Any()
        val sheet2View = Any()
        val nestedSheetView = Any()
        val rawDialogView = Any()

        val rootHost = InWindowModalHostState(mainView)
        val chatHost = InWindowModalHostState(mainView, parent = rootHost)
        assertSame("Nested same-window hosts must share one windowRoot", rootHost, chatHost.windowRoot())

        val orderBeforeSheet = nextModalLayerOrder()
        assertSame(rootHost, rootHost.resolveActiveTargetHostFor(orderBeforeSheet))
        assertSame(chatHost, chatHost.resolveActiveTargetHostFor(orderBeforeSheet))

        // Sheet 1 opens inside nested chatHost (same mainView); global dialogs on rootHost must see it.
        val sheet1Order = nextModalLayerOrder()
        val sheet1Host = InWindowModalHostState(sheet1View, parent = chatHost)
        val sheet1Child = ActiveModalChildWindow.Hosted(sheet1Host, sheet1Order)
        chatHost.registerChildDialog(sheet1Child)

        val siblingDialogOrder = nextModalLayerOrder()
        assertSame(
            "Dialog opened after sheet must forward into active sheet host",
            sheet1Host,
            rootHost.resolveActiveTargetHostFor(siblingDialogOrder),
        )
        assertSame(
            "Dialog opened before sheet must not jump in front of newer sheet",
            rootHost,
            rootHost.resolveActiveTargetHostFor(orderBeforeSheet),
        )

        // Nested sheet inside sheet 1 must recursively become the topmost target.
        val nestedOrder = nextModalLayerOrder()
        val nestedHost = InWindowModalHostState(nestedSheetView, parent = sheet1Host)
        val nestedChild = ActiveModalChildWindow.Hosted(nestedHost, nestedOrder)
        sheet1Host.registerChildDialog(nestedChild)

        val modalAboveNested = nextModalLayerOrder()
        assertSame(nestedHost, rootHost.resolveActiveTargetHostFor(modalAboveNested))

        // Closing nested sheet restores forwarding to sheet 1.
        sheet1Host.unregisterChildDialog(nestedChild)
        assertSame(sheet1Host, rootHost.resolveActiveTargetHostFor(modalAboveNested))

        // Second sibling sheet takes precedence over sheet 1; unregistering falls back cleanly.
        val sheet2Order = nextModalLayerOrder()
        val sheet2Host = InWindowModalHostState(sheet2View, parent = rootHost)
        val sheet2Child = ActiveModalChildWindow.Hosted(sheet2Host, sheet2Order)
        rootHost.registerChildDialog(sheet2Child)

        val modalAboveSheet2 = nextModalLayerOrder()
        assertSame(sheet2Host, rootHost.resolveActiveTargetHostFor(modalAboveSheet2))

        rootHost.unregisterChildDialog(sheet2Child)
        assertSame(sheet1Host, rootHost.resolveActiveTargetHostFor(modalAboveSheet2))

        // Unhosted entry on the SAME windowView as an already Hosted child is superseded by Hosted.
        val redundantUnhosted = ActiveModalChildWindow.Unhosted(sheet1View, nextModalLayerOrder())
        rootHost.registerChildDialog(redundantUnhosted)
        assertSame(sheet1Host, rootHost.resolveActiveTargetHostFor(nextModalLayerOrder()))
        rootHost.unregisterChildDialog(redundantUnhosted)

        // Truly unhosted raw Dialog window forces fallback (null -> separate Android Dialog window above it).
        val unhostedChild = ActiveModalChildWindow.Unhosted(rawDialogView, nextModalLayerOrder())
        rootHost.registerChildDialog(unhostedChild)
        assertNull(
            "Unhosted child Dialog covering the window must force separate fallback Dialog",
            rootHost.resolveActiveTargetHostFor(nextModalLayerOrder()),
        )

        rootHost.unregisterChildDialog(unhostedChild)
        chatHost.unregisterChildDialog(sheet1Child)
        assertSame(rootHost, rootHost.resolveActiveTargetHostFor(nextModalLayerOrder()))
    }

    @Test
    fun everyUiDialogWindowMountsInWindowModalHostAndRecycleBinOwnsConfirm() {
        val root = repoRoot()
        val uiDir = File(root, "app/src/main/java/com/galiais/agent/ui")
        val rawDialogRegex = Regex("""(?<![A-Za-z0-9_])Dialog\s*\(""")
        val dialogFiles = mutableListOf<String>()

        for (file in uiDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }) {
            val lines = file.readLines()
            lines.forEachIndexed { idx, line ->
                val trimmed = line.trim()
                if (trimmed.startsWith("//") || trimmed.startsWith("*")) return@forEachIndexed
                if (!rawDialogRegex.containsMatchIn(line)) return@forEachIndexed
                dialogFiles += "${file.name}:${idx + 1}"
                val window = lines.subList(idx, minOf(lines.size, idx + 14)).joinToString("\n")
                assertTrue(
                    "${file.name}:${idx + 1} Dialog(...) must mount InWindowModalHost so modals above it never render behind",
                    window.contains("InWindowModalHost(") || window.contains("InWindowModalHost {"),
                )
            }
        }
        assertTrue("Expected UI Dialog call sites to be audited", dialogFiles.size >= 15)

        val popoverSrc = File(uiDir, "AnchoredPopover.kt").readText()
        assertTrue(
            "InWindowPopoverHost must link nested modalHost to parentModalHost",
            popoverSrc.contains("InWindowModalHostState(view, parent = parentModalHost)"),
        )
        val sheetSrc = File(uiDir, "SolModalSheet.kt").readText()
        assertTrue(
            "GaliaisSheet must unregister from active dialog routing while dismissing",
            sheetSrc.contains("registerAsActiveDialog = !dismissing"),
        )
        val fileDialogsSrc = File(uiDir, "files/FileDialogs.kt").readText()
        val trashSheetBody = fileDialogsSrc
            .substringAfter("fun FileBookmarksAndTrashSheet(")
            .substringBefore("fun DiskUsageAnalyzerSheet(")
        val sheetOpenIdx = trashSheetBody.indexOf("GaliaisSheet(onDismissRequest = onDismiss)")
        val confirmIdx = trashSheetBody.indexOf("if (confirmEmptyTrash)")
        val lastBraceIdx = trashSheetBody.lastIndexOf('}')
        val sheetCloseIdx = trashSheetBody.lastIndexOf('}', lastBraceIdx - 1)
        assertTrue(
            "Recycle bin empty confirmation dialog must live inside GaliaisSheet",
            sheetOpenIdx in 0 until confirmIdx && confirmIdx < sheetCloseIdx,
        )
    }

    @Test
    fun zeroPaddingCardsNeverDirectlyWrapSettingsToggleRows() {
        val uiDir = File(repoRoot(), "app/src/main/java/com/galiais/agent/ui")
        val toggleCall = Regex("""\b(?:SettingsToggleRow|SolSettingsToggle)\(""")
        val padCall = Regex("""padding\([^)]*(?:horizontal|start|\d+\.dp)""")
        val violations = mutableListOf<String>()
        for (file in uiDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }) {
            val lines = file.readLines()
            lines.forEachIndexed { idx, line ->
                if (!toggleCall.containsMatchIn(line)) return@forEachIndexed
                var depth = 0
                for (j in idx - 1 downTo maxOf(0, idx - 24)) {
                    val prev = lines[j]
                    depth += prev.count { it == '}' } - prev.count { it == '{' }
                    if (depth < 0) {
                        val openingLine = lines[j]
                        if (padCall.containsMatchIn(openingLine)) break
                        val header = lines.subList(maxOf(0, j - 2), j + 1).joinToString(" ")
                        if (header.contains("CrispCard(") && header.contains("PaddingValues(0.dp)")) {
                            val inner = lines.subList(j, idx).joinToString(" ")
                            if (!padCall.containsMatchIn(inner)) {
                                violations += "${file.name}:${idx + 1} wraps SettingsToggleRow directly inside CrispCard(padding = PaddingValues(0.dp))"
                            }
                        }
                        break
                    }
                }
            }
        }
        assertTrue("Zero-padding toggle card violations:\n${violations.joinToString("\n")}", violations.isEmpty())
    }
}
