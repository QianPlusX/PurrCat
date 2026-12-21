package com.galiais.agent.acceptance

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.ui.ChatScreen
import com.galiais.agent.ui.GaliaisTheme
import com.galiais.agent.ui.SnackbarHostState
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlin.math.abs
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test

class ChatTopEdgeTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun lightChatKeepsFirstLineClear() = checkEdge(dark = false)
    @Test fun darkChatKeepsFirstLineClear() = checkEdge(dark = true)
    @Test fun streamingChatKeepsFirstLineClear() = checkEdge(dark = true, running = true)

    @Suppress("UNCHECKED_CAST")
    private fun checkEdge(dark: Boolean, running: Boolean = false) {
        val inst = InstrumentationRegistry.getInstrumentation()
        check(inst.targetContext.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val app = inst.targetContext.applicationContext as GaliaisApplication
        val key = ConversationKey(EngineKind.CODEX, UUID.randomUUID().toString())
        val original = app.settings.state.value.progressiveGlassChrome
        val snapshot = getField(app.runtime, "snapshotFlow") as MutableStateFlow<RuntimeSnapshot>
        val previous = snapshot.value
        val history = (1..6).flatMap {
            listOf(
                TimelineItem.UserMessage("request-$it", "第 $it 轮", turnId = "turn-$it"),
                TimelineItem.AgentMessage("answer-$it", "滚动后第一行文字仍然清晰可读。".repeat(52), phase = "final_answer"),
            )
        }
        var fixture: ProtocolFixture? = null
        try {
            IsolatedTestDisplay().use { display ->
                inst.runOnMainSync {
                    fixture = ProtocolFixture(app)
                    app.settings.setProgressiveGlassChrome(false)
                    app.conversations.update(key) { it.copy(
                        summary = it.summary.copy(title = "聊天边缘", cwd = app.settings.state.value.defaultCwd),
                        loaded = true, items = history, running = running,
                    ) }
                    display.activity.setContent {
                        GaliaisTheme(ThemeConfig.DEFAULT.copy(fontScale = if (dark) 1.3f else 1f), dark = dark) {
                            ChatScreen(app, key, remember { SnackbarHostState() }, onBack = {}, onOpenConversation = {})
                        }
                    }
                }
                verifyTimeline(app, dark, running)
            }
        } finally {
            inst.runOnMainSync {
                app.settings.setProgressiveGlassChrome(original)
                app.conversations.remove(key)
                fixture?.close()
                snapshot.value = previous
            }
        }
    }

    private fun verifyTimeline(app: GaliaisApplication, dark: Boolean, running: Boolean) {
        compose.waitUntil(10_000) {
            compose.onAllNodesWithTag("chat-timeline").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        val list = compose.onNodeWithTag("chat-timeline")
        val band = with(list.fetchSemanticsNode().layoutInfo.density) { 10.dp.roundToPx() }
        val composer = compose.onNodeWithTag("chat-composer")
        // Exclude the animated running dots from both sides of the pixel comparison.
        fun Bitmap.lowerEdge(up: Int = 0) = rows(height - 2 * band - up, 2 * band).also {
            val halfGap = 3 * band
            for (y in 0 until 2 * band) {
                val center = y * width + width / 2
                it.fill(it.first(), center - halfGap, center + halfGap)
            }
        }
        fun scrollRange() = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        fun setShadow(enabled: Boolean) = compose.runOnIdle { app.settings.setProgressiveGlassChrome(enabled) }
        compose.waitUntil(5_000) {
            val range = scrollRange()
            range.value() > 0f && range.value() == range.maxValue()
        }
        val (tail, tailBottom) = list.capture { rows(0, band) to lowerEdge() }
        setShadow(true)
        val tailChanges = differences(tail, list.capture { rows(0, band) })
        val tailBottomChanges = differences(tailBottom, list.capture { lowerEdge() }, tolerance = 0)
        setShadow(false)

        // A user drag releases follow-latest even when a reply is still streaming.
        list.performTouchInput { swipeDown() }
        list.performScrollToIndex(0)
        // Place text at the edge, so a blank gap cannot pass the comparison.
        val offset = list.capture {
            (12 * band until 22 * band).maxBy { y -> inkPixels(rows(y, 1)) }
        }
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, offset.toFloat()) }
        compose.waitForIdle()
        val range = scrollRange()
        check(range.value() > 0f && range.value() < range.maxValue())
        val mode = if (running) "streaming" else if (dark) "dark" else "light"
        val (top, bottom) = list.capture { rows(0, band) to lowerEdge() }
        check(inkPixels(top) > band * 5) { "No text at the top of the $mode chat" }
        val card = composer.capture { rows(height - band, band) }
        setShadow(true)
        val shadowChanges = differences(card, composer.capture { rows(height - band, band) }, tolerance = 0)
        list.capture {
            val changed = differences(top, rows(0, band))
            val below = differences(bottom, lowerEdge(), tolerance = 0)
            saveCrop("chat-top-$mode.png", 0, 6 * band)
            saveCrop("chat-bottom-$mode.png", height - 6 * band, 6 * band)
            val result = "$mode: top=$changed/${top.size}, topAtTail=$tailChanges, bottom=$below, " +
                "bottomAtTail=$tailBottomChanges, shadow=$shadowChanges"
            DeviceEvidence.write("chat-top-$mode.txt", result.toByteArray(), "text/plain")
            check(changed == 0 && tailChanges == 0) { result }
            check(below == 0 && tailBottomChanges == 0) { result }
            if (!running && Build.VERSION.SDK_INT >= 33) check(shadowChanges > band * 5) { result }
        }

        // A fixed gradient can survive both settings. Move the same text into its former bounds.
        setShadow(false)
        val (distance, reference) = list.capture {
            (3..9).map { it * band to lowerEdge(it * band) }.maxBy { inkPixels(it.second) }
        }
        check(inkPixels(reference) > band * 5) { "No text near the lower edge of the $mode chat" }
        list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -distance.toFloat()) }
        compose.waitForIdle()
        val moved = differences(reference, list.capture { lowerEdge() })
        check(moved == 0) { "$mode: $moved pixels changed as text reached the lower edge" }
    }

    private fun Bitmap.saveCrop(name: String, y: Int, cropHeight: Int) {
        val crop = Bitmap.createBitmap(this, 0, y, width, cropHeight)
        val png = ByteArrayOutputStream()
        crop.compress(Bitmap.CompressFormat.PNG, 100, png)
        crop.recycle()
        DeviceEvidence.write(name, png.toByteArray(), "image/png")
    }

    private fun <T> SemanticsNodeInteraction.capture(read: Bitmap.() -> T): T {
        val bitmap = captureToImage().asAndroidBitmap()
        return try { bitmap.read() } finally { bitmap.recycle() }
    }

    private fun inkPixels(pixels: IntArray) =
        pixels.count { abs(Color.green(it) - Color.green(pixels.first())) > 80 }

    private fun Bitmap.rows(y: Int, count: Int) = IntArray(width * count).also {
        getPixels(it, 0, width, 0, y, width, count)
    }

    private fun differences(a: IntArray, b: IntArray, tolerance: Int = 12) = a.indices.count {
        abs(Color.red(a[it]) - Color.red(b[it])) > tolerance ||
            abs(Color.green(a[it]) - Color.green(b[it])) > tolerance ||
            abs(Color.blue(a[it]) - Color.blue(b[it])) > tolerance
    }
}
