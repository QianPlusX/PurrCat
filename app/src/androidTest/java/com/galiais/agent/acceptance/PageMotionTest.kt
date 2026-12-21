package com.galiais.agent.acceptance

import android.graphics.Color as Pixel
import androidx.activity.BackEventCompat
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.ui.AnimatedTabContent
import com.galiais.agent.ui.GaliaisTheme
import com.galiais.agent.ui.KeepAliveTabHost
import com.galiais.agent.ui.LocalPageStack
import com.galiais.agent.ui.SolNavHost
import com.galiais.agent.ui.Text
import org.junit.Rule
import org.junit.Test

class PageMotionTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun tabFramesBlendWithoutExposingTheBackdrop() {
        val inst = InstrumentationRegistry.getInstrumentation()
        var tab by mutableIntStateOf(0)
        var reference by mutableIntStateOf(0)
        var reduced by mutableStateOf(false)
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false, reducedMotion = reduced) {
                        Column(Modifier.fillMaxSize().background(Color.Black)) {
                            val panel = Modifier.weight(1f).fillMaxWidth()
                            KeepAliveTabHost(tab, 3, panel.testTag("retained")) { ColorPage(it) }
                            AnimatedTabContent(tab, panel.testTag("form"), animateSize = false) { ColorPage(it) }
                            AnimatedTabContent(reference, panel.testTag("reference"), animateSize = false) { ColorPage(it) }
                        }
                    }
                }
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("form").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            fun sample(tag: String): Int {
                val frame = compose.onNodeWithTag(tag).captureToImage().asAndroidBitmap()
                return frame.getPixel(frame.width / 2, frame.height / 2)
            }
            fun pixels() = listOf(sample("retained"), sample("form"))
            fun List<Int>.hex() = map { it.toUInt().toString(16) }
            compose.mainClock.autoAdvance = false
            try {
                check(pixels().all { it == Pixel.BLUE })
                inst.runOnMainSync { tab = 1; reference = 1 }
                compose.mainClock.advanceTimeBy(96)
                val middle = pixels()
                check(middle.all { Pixel.red(it) > 15 && Pixel.blue(it) > 15 && Pixel.red(it) + Pixel.blue(it) >= 252 }) {
                    "Expected two visible pages without a dark dip, got ${middle.hex()}"
                }
                inst.runOnMainSync { tab = 0 }
                compose.mainClock.advanceTimeByFrame()
                val reverse = pixels()
                // Compose advances animations before recomposition. Compare both paths at the same frame.
                val forward = sample("reference")
                val frames = "middle ${middle.hex()} reverse ${reverse.hex()} reference ${forward.toUInt().toString(16)}"
                check(reverse.all { kotlin.math.abs(Pixel.red(it) - Pixel.red(forward)) < 4 &&
                    kotlin.math.abs(Pixel.blue(it) - Pixel.blue(forward)) < 4 }) { frames }
                inst.runOnMainSync { tab = 2 }
                compose.mainClock.advanceTimeByFrame()
                val redirected = pixels()
                DeviceEvidence.write("tab-frames.txt", "$frames redirected ${redirected.hex()}".toByteArray(), "text/plain")
                check(redirected.zip(reverse).all { (a, b) ->
                    kotlin.math.abs(Pixel.red(a) - Pixel.red(b)) < 4 && kotlin.math.abs(Pixel.blue(a) - Pixel.blue(b)) < 4
                }) { "Lost a visible layer while changing target. $frames redirected ${redirected.hex()}" }
                compose.mainClock.advanceTimeBy(96)
                check(pixels().all { Pixel.red(it) + Pixel.blue(it) + Pixel.green(it) >= 252 &&
                    Pixel.red(it) > 15 && Pixel.blue(it) > 15 && Pixel.green(it) > 15 })
                compose.mainClock.advanceTimeBy(250)
                check(pixels().all { it == Pixel.GREEN })
                inst.runOnMainSync { reduced = true; tab = 0 }
                compose.mainClock.advanceTimeByFrame()
                check(pixels().all { it == Pixel.BLUE })
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Composable
    private fun ColorPage(tab: Int) {
        Box(Modifier.fillMaxSize().background(when (tab) {
            0 -> Color.Blue
            1 -> Color.Red
            else -> Color.Green
        }))
    }

    @Test fun conversationRouteMovesOnlyTheFrontPageAndReleasesItAfterPop() {
        val inst = InstrumentationRegistry.getInstrumentation()
        lateinit var nav: NavHostController
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        nav = rememberNavController()
                        SolNavHost(nav, "chat/first", Modifier.fillMaxSize()) {
                            composable("chat/{id}") { entry ->
                                Box(Modifier.fillMaxSize().padding(start = 36.dp)) {
                                    Text(checkNotNull(entry.arguments?.getString("id")))
                                }
                            }
                        }
                    }
                }
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("first").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            fun left(id: String) = compose.onNodeWithText(id).fetchSemanticsNode().boundsInRoot.left
            val rest = left("first")
            compose.mainClock.autoAdvance = false
            try {
                inst.runOnMainSync { nav.navigate("chat/second") }
                compose.mainClock.advanceTimeBy(80)
                check(left("second") > rest && left("first") == rest)
                compose.mainClock.advanceTimeBy(260)
                check(left("second") == rest)
                compose.onNodeWithText("first").assertDoesNotExist()
                inst.runOnMainSync { check(nav.popBackStack()) }
                compose.mainClock.advanceTimeBy(80)
                check(left("second") > rest && left("first") == rest)
                compose.mainClock.advanceTimeBy(260)
                check(left("first") == rest)
                compose.onNodeWithText("second").assertDoesNotExist()
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test fun localPagesReverseInPlaceAndFollowBackGestureWithoutReplaying() {
        val inst = InstrumentationRegistry.getInstrumentation()
        var depth by mutableIntStateOf(0)
        val visible = mutableSetOf<Int>()
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        LocalPageStack(depth, (depth - 1).takeIf { it >= 0 }, { depth-- }, depth) { page ->
                            DisposableEffect(page) {
                                visible += page
                                onDispose { visible -= page }
                            }
                            Box(Modifier.padding(start = 48.dp)) { Text("page $page") }
                        }
                    }
                }
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("page 0").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            fun left(page: Int) = compose.onNodeWithText("page $page").fetchSemanticsNode().boundsInRoot.left
            val rest = left(0)
            compose.mainClock.autoAdvance = false
            try {
                inst.runOnMainSync { depth = 1 }
                compose.mainClock.advanceTimeBy(80)
                check(left(1) > rest && visible == setOf(0, 1))
                inst.runOnMainSync { depth = 0 }
                compose.mainClock.advanceTimeByFrame()
                check(left(0) < rest)
                compose.mainClock.advanceTimeBy(300)
                check(left(0) == rest && visible == setOf(0))
                inst.runOnMainSync { depth = 1 }
                compose.mainClock.advanceTimeBy(300)
                inst.runOnMainSync { depth = 2 }
                compose.mainClock.advanceTimeBy(300)
                val back = display.activity.onBackPressedDispatcher
                fun swipe(edge: Int) {
                    inst.runOnMainSync {
                        back.dispatchOnBackStarted(BackEventCompat(0f, 500f, 0f, edge))
                        back.dispatchOnBackProgressed(BackEventCompat(200f, 500f, 0.5f, edge))
                    }
                    compose.mainClock.advanceTimeBy(48)
                }
                swipe(BackEventCompat.EDGE_RIGHT)
                check(left(2) < rest && depth == 2)
                inst.runOnMainSync { back.dispatchOnBackCancelled() }
                compose.mainClock.advanceTimeBy(250)
                check(left(2) == rest && visible == setOf(2))
                swipe(BackEventCompat.EDGE_LEFT)
                check(left(2) > rest && depth == 2)
                inst.runOnMainSync { back.onBackPressed() }
                compose.mainClock.advanceTimeBy(160)
                check(depth == 1 && left(1) == rest && visible == setOf(1))
                inst.runOnMainSync { back.onBackPressed() }
                compose.mainClock.advanceTimeBy(64)
                check(left(0) < rest)
                compose.mainClock.advanceTimeBy(260)
                check(left(0) == rest && visible == setOf(0))
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }
}
