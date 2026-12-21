package com.galiais.agent

import androidx.compose.ui.graphics.compositeOver
import com.galiais.agent.engine.ThemePresetCatalog
import com.galiais.agent.ui.ColorEngine
import com.galiais.agent.ui.designOf
import com.galiais.agent.ui.ds.*
import com.galiais.agent.ui.galiaisColors
import com.galiais.agent.ui.parseSduiDocument
import com.galiais.agent.ui.previewSampleSize
import org.junit.Assert.*
import androidx.compose.ui.unit.dp
import org.junit.Test
import com.galiais.sol.*
import com.galiais.agent.engine.RuntimeSnapshot
import com.galiais.agent.engine.EngineKind
import com.galiais.agent.engine.ConversationKey
import com.galiais.agent.island.DynamicIslandState
import com.galiais.agent.island.IslandPhase
import com.galiais.agent.island.matchesTask
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class SolComponentContractTest {
    @Test fun catalogHasUniqueNamesDocumentedBehaviorAndUnambiguousNodeBindings() {
        val all = SolComponentRegistry.all
        assertEquals(74, all.size)
        assertEquals(all.size, all.distinctBy { it.title }.size)
        assertEquals(all.size, all.distinctBy { it.id }.size)
        val nodes = all.flatMap { it.sduiNodeTypes }
        assertEquals(53, nodes.size)
        assertEquals(nodes.size, nodes.distinct().size)
        for (spec in all) {
            for (rule in listOf(spec.title, spec.summary, spec.accessibilityRule, spec.narrowScreenRule, spec.reducedMotionRule)) {
                assertTrue(spec.id, rule.isNotBlank() && rule.none { it in "（）()" })
            }
            for (node in spec.sduiNodeTypes) {
                assertSame(spec, SolComponentRegistry.forSduiNode("  ${node.uppercase()} "))
            }
            assertSame(spec, SolComponentRegistry.search(spec.title).first())
            assertSame(spec, SolComponentRegistry.search(spec.id.uppercase()).first())
        }
        assertNull(SolComponentRegistry.forSduiNode("approval"))
        assertNull(SolComponentRegistry.forSduiNode("otp"))
    }

    @Test fun gallerySearchCombinesLabelsCodesAndNodeNames() {
        assertEquals("sol-button", SolComponentRegistry.search("  按钮\t SOLBUTTON   solid   ").single().id)
        assertEquals("sol-combobox", SolComponentRegistry.search("MULTI_SELECT").single().id)
        assertTrue(SolComponentRegistry.search("按钮 空白缺失").isEmpty())
        assertEquals(SolComponentRegistry.all, SolComponentRegistry.search("  "))
    }

    @Test fun enabledButtonLabelsMeetContrastOnEveryBaseSurfaceIncludingPress() {
        for (preset in ThemePresetCatalog.PRESETS) for (dark in listOf(false, true)) {
            val c = galiaisColors(preset.config, dark)
            for (tone in SolTone.entries) for (variant in SolButtonVariant.entries) {
                val pair = resolveToneColors(c, tone, variant)
                for (host in listOf(c.surface, c.canvas, c.surfaceElevated, c.surfaceSubtle, c.surfaceFilled)) {
                    for (container in listOf(pair.container, pair.pressedContainer)) {
                        val bg = container.compositeOver(host)
                        val ratio = ColorEngine.contrastRatio(pair.content.compositeOver(bg), bg)
                        assertTrue("${preset.id} dark=$dark $tone $variant on $host with $container gives $ratio", ratio >= 4.5)
                    }
                }
            }
        }
    }

    @Test fun disabledActionsRemainLegibleWithoutAPressedState() {
        for (preset in ThemePresetCatalog.PRESETS) for (dark in listOf(false, true)) {
            val c = galiaisColors(preset.config, dark)
            for (variant in SolButtonVariant.entries) {
                val pair = resolveToneColors(c, SolTone.Accent, variant, enabled = false)
                assertEquals(pair.container, pair.pressedContainer)
                for (host in listOf(c.surface, c.canvas, c.surfaceElevated, c.surfaceSubtle, c.surfaceFilled)) {
                    val bg = pair.container.compositeOver(host)
                    val ratio = ColorEngine.contrastRatio(pair.content.compositeOver(bg), bg)
                    assertTrue("${preset.id} disabled $variant $dark $ratio", ratio >= 3.0)
                }
            }
        }
    }

    @Test fun segmentedLabelsStayReadableInBothStates() {
        for (preset in ThemePresetCatalog.PRESETS) for (dark in listOf(false, true)) {
            val pair = resolveSolSegmentedTokens(galiaisColors(preset.config, dark), designOf(preset.config, dark))
            assertTrue("${preset.id} active $dark", ColorEngine.contrastRatio(pair.activeFg, pair.activeBg) >= 4.5)
            assertTrue("${preset.id} inactive $dark", ColorEngine.contrastRatio(pair.inactiveFg, pair.trackBg) >= 4.5)
        }
    }

    @Test fun decimalStepPreservesOriginPrecisionAndFiniteBounds() {
        assertEquals(100000.0001, stepSolNumber(100000.0, 1, step = 0.0001), 0.0)
        assertEquals(0.35, stepSolNumber(0.05, 3, step = 0.1), 0.0)
        assertEquals(1.5, stepSolNumber(2.0, -1, 2.0, 1.0, 0.5), 0.0)
        assertEquals(1.0, stepSolNumber(Double.NaN, 1, step = Double.NaN), 0.0)
        assertEquals(Double.MAX_VALUE, stepSolNumber(Double.MAX_VALUE, Int.MAX_VALUE, step = Double.MAX_VALUE), 0.0)
    }

    @Test fun sliderAvoidsOverflowAndRejectsBrokenRanges() {
        assertEquals(0f, snapSolSliderValue(0f, -Float.MAX_VALUE..Float.MAX_VALUE, Int.MAX_VALUE), 0f)
        assertEquals(0.5f, snapSolSliderValue(0.5f, 1f..0f, Int.MAX_VALUE), 0f)
        assertEquals(0f, snapSolSliderValue(0.5f, Float.NaN..1f), 0f)
        assertEquals(4f, snapSolSliderValue(Float.NaN, 4f..8f), 0f)
    }

    @Test fun previewSamplingBoundsBothOrientationsAndLargeDimensions() {
        assertEquals(1, previewSampleSize(2048, 1080, 2048))
        assertEquals(2, previewSampleSize(1280, 2049, 2048))
        assertEquals(8, previewSampleSize(9000, 3000, 2048))
        assertEquals(1 shl 20, previewSampleSize(Int.MAX_VALUE, 1, 2048))
    }

    @Test fun waterfallRetainsOrderingAcrossLongRangeAndMillisecondGaps() {
        fun span(t: Long) = SolTraceSpan(t.toString(), "步骤", startMs = t, durationMs = 1L, depth = 0)
        val bars = computeSolWaterfallBars(listOf(span(Long.MIN_VALUE), span(0), span(Long.MAX_VALUE)), Float.NaN)
        assertEquals(0.5f, bars[1].startFraction, 0.0001f)
        for (bar in bars) {
            assertTrue(bar.startFraction >= 0f && bar.widthFraction > 0f)
            assertTrue(bar.startFraction + bar.widthFraction <= 1f)
        }
        val near = computeSolWaterfallBars(listOf(span(Long.MAX_VALUE - 1), span(Long.MAX_VALUE)))
        assertEquals(0.5f, near.last().startFraction, 0f)
    }

    @Test fun viewportKeepsTheGestureAnchorFixedAtZoomLimit() {
        val start = SolCanvasViewport(1.25f, 30f, 10f)
        val next = transformSolViewport(start, 180f, 260f, 4f, 10f, -20f)
        assertEquals(2.2f, next.scale, 0f)
        assertEquals(190f, 120f * next.scale + next.offsetX, 0.001f)
        assertEquals(240f, 200f * next.scale + next.offsetY, 0.001f)
    }

    @Test fun staleTimeoutCannotDismissNewToastWithIdenticalIdAndText() {
        val controller = SolToastController()
        val toast = SolToastItem("save", "已保存")
        controller.show(toast)
        val old = controller.entries.single()
        controller.show(toast)
        controller.dismiss(old)
        assertEquals(listOf(toast), controller.items)
        controller.dismiss("save")
        assertTrue(controller.items.isEmpty())
    }

    @Test fun avatarKeepsSupplementaryCharactersIntact() {
        assertEquals("李𠮷", extractSolAvatarInitials("李𠮷明"))
        assertEquals("🧭图", extractSolAvatarInitials("🧭图标"))
    }

    @Test fun documentUnwrapsOnlyEnvelopesAndKeepsTypedContainers() {
        val card = parseSduiDocument("""{"type":"card","children":[{"type":"text"}]}""")!!.nodes.single()
        assertEquals("card", card.getString("type"))
        assertEquals(1, card.getJSONArray("children").length())
        val graph = parseSduiDocument("""{"type":"flowchart","nodes":[{"id":"a"}]}""")!!.nodes.single()
        assertEquals("flowchart", graph.getString("type"))
        assertEquals("a", graph.getJSONArray("nodes").getJSONObject(0).getString("id"))
        val envelope = parseSduiDocument("""{"type":"document","nodes":[{"type":"input"}]}""")!!
        assertEquals("input", envelope.nodes.single().getString("type"))
    }

    @Test fun systemActionsUseTheSamePhaseAndOperationAcrossSurfaces() {
        for (phase in SolPhase.entries) {
            val runtime = RuntimeSnapshot(phase.wire, "")
            assertEquals(phase, runtime.surface.phase)
            assertEquals(phase.action == SolAction.START, runtime.idle)
            assertEquals(phase.action == SolAction.STOP, runtime.ready)
            if (runtime.busy) assertEquals(SolAction.WAIT, phase.action)
        }
        assertEquals("恢复中", RuntimeSnapshot("backing-up", "", operation = SolOperation.RESTORE).surface.label)
        assertEquals("备份中", RuntimeSnapshot("backing-up", "", operation = SolOperation.BACKUP).surface.label)
        assertEquals("删除环境中", RuntimeSnapshot("maintenance", "", operation = SolOperation.DELETE).surface.label)
        assertEquals("运行中", RuntimeSnapshot("ready", "", operation = SolOperation.DELETE).surface.label)
        assertEquals("运行异常", RuntimeSnapshot("error", "").surface.label)
        assertEquals(SolAction.WAIT, RuntimeSnapshot("new-state", "").surface.action)
        assertEquals(SolAction.WAIT, RuntimeSnapshot("connecting", "").surface.action)
    }

    @Test fun onlyOneConcurrentRequestWinsAndAnOldFailureCannotUnlockItsSuccessor() {
        val gate = SolRequestGate()
        val start = CountDownLatch(1)
        val accepted = AtomicInteger()
        val callers = List(24) {
            kotlin.concurrent.thread {
                start.await()
                if (gate.claim(34, 100)) accepted.incrementAndGet()
            }
        }
        start.countDown()
        callers.forEach { it.join() }
        assertEquals(1, accepted.get())
        assertTrue(gate.claim(35, 101))
        gate.failed(34)
        assertFalse(gate.claim(35, 102))
        assertFalse(gate.claim(34, 6000))
        gate.failed(35)
        assertTrue(gate.claim(35, 103))
        assertTrue(gate.claim(35, 5103))
    }

    @Test fun islandActionCannotMoveToAnotherTurnOrConversation() {
        val key = ConversationKey(EngineKind.CODEX, "first")
        val initial = DynamicIslandState(IslandPhase.APPROVAL, key, startedAtMs = 200)
        assertTrue(initial.matchesTask(initial.copy(title = "new title")))
        assertFalse(initial.matchesTask(initial.copy(startedAtMs = 201)))
        assertFalse(initial.matchesTask(initial.copy(conversationKey = key.copy(id = "second"))))
        assertFalse(initial.matchesTask(initial.copy(phase = IslandPhase.COMPLETED)))
        assertFalse(initial.matchesTask(initial.copy(isPreview = true)))
    }

    @Test fun portsKeepAccessibleAlternativesAndRespectTheWorkArea() {
        assertEquals("3.0.0", SolComponentRegistry.SCHEMA_VERSION)
        for (c in SolComponentRegistry.all) {
            assertTrue(c.inputModes.isNotEmpty() && c.fallbackRule.isNotBlank() && c.focusRule.isNotBlank())
            assertEquals(setOf("android", "windows", "macos", "linux"), c.platformAdapters.keys)
        }
        assertEquals(4, SolLayoutSpec.catalogColumns(1280.dp, 1f))
        assertEquals(5, SolLayoutSpec.catalogColumns(1600.dp, 1f))
        assertEquals(2, SolLayoutSpec.catalogColumns(1600.dp, 2f))
        assertEquals(SolFrame(0, 320, 360, 480), SolWorkArea(360, 800).fit(SolFrame(-300, 890, 1125, 480)))
        assertEquals(SolFallback.BLOCKED, SolCapability.APPROVAL.resolve(SolAccess.AVAILABLE, locked = true))
        for (access in listOf(SolAccess.UNSUPPORTED, SolAccess.DENIED)) {
            assertEquals(SolFallback.MANUAL, SolCapability.CLIPBOARD.resolve(access))
            assertEquals(SolFallback.IN_APP, SolCapability.TRAY.resolve(access))
            assertEquals(SolFallback.IN_APP, SolCapability.NOTIFICATION.resolve(access))
            assertEquals(SolFallback.STATIC, SolCapability.SHADER.resolve(access))
            assertEquals(SolFallback.STATIC, SolCapability.HAPTIC.resolve(access))
            assertEquals(SolFallback.STATIC, SolCapability.SOUND.resolve(access))
            assertEquals(SolFallback.REVIEW, SolCapability.APPROVAL.resolve(access))
        }
        for (capability in SolCapability.entries) {
            assertEquals(SolFallback.NATIVE, capability.resolve(SolAccess.AVAILABLE))
            for (os in SolPlatform.entries) for (access in SolAccess.entries) {
                val supported = when (capability) {
                    SolCapability.TRAY -> os != SolPlatform.ANDROID
                    SolCapability.TILE, SolCapability.ISLAND -> os == SolPlatform.ANDROID
                    else -> true
                }
                val result = if (supported && access == SolAccess.AVAILABLE) SolFallback.NATIVE else capability.fallback
                assertEquals(result, capability.resolve(access, platform = os))
                if (capability.requiresUnlock) assertEquals(SolFallback.BLOCKED, capability.resolve(access, true, os))
            }
        }
        assertEquals(SolFallback.BLOCKED, SolCapability.CLIPBOARD.resolve(SolAccess.AVAILABLE, locked = true))
        for (os in SolPlatform.entries) {
            assertTrue(os.primaryShortcut(os != SolPlatform.MACOS, os == SolPlatform.MACOS, false))
            assertFalse(os.primaryShortcut(true, true, false))
            assertFalse(os.primaryShortcut(true, false, true))
        }
        val enabled = listOf(false, true, false, true)
        assertEquals(1, solMoveIndex(-1, 1, enabled))
        assertEquals(3, solMoveIndex(1, -1, enabled))
        assertEquals(1, solMoveIndex(3, 1, enabled))
        assertEquals(-1, solMoveIndex(-1, 1, listOf(false, false)))
    }
}
