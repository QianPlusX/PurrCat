package com.galiais.agent.acceptance

import com.galiais.agent.ui.SnackbarHostState
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.view.KeyEvent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.ui.ChatScreen
import com.galiais.agent.ui.GaliaisTheme
import com.galiais.agent.ui.LocalImageDirectory
import com.galiais.agent.ui.Markdown
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.util.Base64
import kotlin.concurrent.thread

/** Uses real image bytes, file resolution and physical taps through the production chat screen. */
@RunWith(AndroidJUnit4::class)
class ChatImageAcceptanceTest {
    @get:Rule(order = 1) val evidence = object : TestWatcher() {
        override fun failed(error: Throwable, description: Description) {
            runCatching { screenshot("${description.methodName}-failure") }
            DeviceEvidence.write("${description.methodName}-failure.txt", error.stackTraceToString().toByteArray(), "text/plain")
        }
    }
    @get:Rule(order = 0) val compose = mainScreenComposeRule()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private lateinit var app: GaliaisApplication
    private lateinit var fixture: ProtocolFixture
    private lateinit var directory: File
    private lateinit var png: ByteArray
    private val cwd = "/home/agent/workspace/image-click-acceptance"
    private val imageName = "预览 a+b.png"
    private val imagePath get() = "$cwd/$imageName"

    @After fun close() {
        if (::fixture.isInitialized) fixture.close()
        if (::directory.isInitialized) directory.deleteRecursively()
    }

    private fun prepare() {
        app = compose.activity.application as GaliaisApplication
        directory = File(app.fileManager.physicalPathFor(FileScope.LINUX_WORKSPACE, cwd)).apply { mkdirs() }
        val bitmap = Bitmap.createBitmap(320, 480, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint()
        val colors = listOf(0xff315d9a.toInt(), 0xffe2bc75.toInt(), 0xff779d89.toInt(), 0xffc97971.toInt())
        colors.forEachIndexed { index, color ->
            paint.color = color
            val x = (index % 2) * 160f
            val y = (index / 2) * 240f
            canvas.drawRect(x, y, x + 160f, y + 240f, paint)
        }
        png = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bitmap.recycle()
        File(directory, imageName).writeBytes(png)
    }

    @Test fun codexImagePreview() = verify(EngineKind.CODEX)
    @Test fun claudeImagePreview() = verify(EngineKind.CLAUDE)
    @Test fun antigravityImagePreview() = verify(EngineKind.of("antigravity"))

    private fun verify(kind: EngineKind) {
        prepare()
        val key = ConversationKey(kind, "image-click-${kind.id}")
        compose.runOnUiThread {
            app.conversations.conversations.value.keys.toList().forEach(app.conversations::remove)
            fixture = ProtocolFixture(app)
            app.settings.trust(cwd)
            app.conversations.update(key) { it.copy(
                summary = it.summary.copy(title = "${kind.label} image preview", cwd = cwd), loaded = true,
                items = listOf(TimelineItem.UserMessage("user", "Open the image in this conversation.")),
            ) }
        }
        compose.setContent {
            GaliaisTheme(dark = false) { ChatScreen(app, key, SnackbarHostState(), onBack = {}, onOpenConversation = {}) }
        }
        fun show(label: String, source: String) {
            compose.runOnUiThread {
                app.conversations.update(key) { it.copy(items = listOf(
                    TimelineItem.UserMessage("user", "Open the image in this conversation."),
                    TimelineItem.AgentMessage("image-$label", "![$label](<$source>)", phase = "final_answer"),
                )) }
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription("查看图片：$label").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("chat-timeline").performScrollToNode(hasContentDescription("查看图片：$label"))
        }
        val fileUri = URI("file", "", imagePath, null).toASCIIString()
        val sources = linkedMapOf(
            "Absolute path" to imagePath,
            "Relative path" to URI(null, null, imageName, null).toASCIIString(),
            "File URI" to fileUri,
            "Base64 image" to "data:image/png;base64,${Base64.getEncoder().encodeToString(png)}",
        )
        ImageServer(png).use { server ->
            sources["Remote image"] = server.url
            for ((label, source) in sources) {
                show(label, source)
                awaitNode("message-image-bitmap")
                compose.onNodeWithContentDescription("查看图片：$label").assertHasClickAction().performTouchInput { click(center) }
                awaitNode("image-preview-bitmap")
                if (label == "Absolute path") {
                    screenshot("${kind.id}-image-preview")
                    val before = compose.onNodeWithTag("image-preview-bitmap").captureToImage().asAndroidBitmap()
                    compose.onNodeWithTag("image-preview-bitmap").performTouchInput { doubleClick(center) }
                    compose.waitForIdle()
                    val zoomed = compose.onNodeWithTag("image-preview-bitmap").captureToImage().asAndroidBitmap()
                    assertFalse("Double tap must zoom the image", before.sameAs(zoomed))
                    compose.onNodeWithContentDescription("关闭图片预览").performTouchInput { click(center) }
                } else instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                compose.waitUntil(5000) { compose.onAllNodesWithTag("image-preview").fetchSemanticsNodes().isEmpty() }
            }
        }
        // Missing files must open an error view, and retry must re-read the source after it becomes available.
        show("Missing image", "retry.png")
        compose.onNodeWithContentDescription("查看图片：Missing image").performTouchInput { click(center) }
        awaitNode("image-preview-error")
        File(directory, "retry.png").writeBytes(png)
        compose.onNodeWithTag("image-preview-retry").performTouchInput { click(center) }
        awaitNode("image-preview-bitmap")
        compose.onNodeWithContentDescription("关闭图片预览").performClick()
        compose.waitUntil(5000) { compose.onAllNodesWithTag("image-preview").fetchSemanticsNodes().isEmpty() }

        // User attachments retain the same tap-to-preview behavior after sharing the loader.
        compose.runOnUiThread {
            app.conversations.update(key) { it.copy(items = listOf(TimelineItem.UserMessage("attachment", "", 1,
                images = listOf(MessageImage(sources.getValue("Base64 image"), "image/png", "Attachment"))))) }
        }
        compose.waitUntil(5000) { compose.onAllNodesWithContentDescription("查看图片：Attachment").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("查看图片：Attachment").performTouchInput { click(center) }
        awaitNode("image-preview-bitmap")
        compose.onNodeWithContentDescription("关闭图片预览").performClick()
        DeviceEvidence.write("${kind.id}-image-passed.json", JSONObject().put("engine", kind.id)
            .put("absolutePath", true).put("relativePath", true).put("fileUri", true).put("unicodeAndPlus", true)
            .put("base64", true).put("remoteImage", true).put("doubleTapZoom", true).put("closeAndBack", true)
            .put("missingFileRetry", true).put("userAttachment", true).toString(2).toByteArray(), "application/json")
    }

    @Test fun compactMarkdownImageOpensPreview() {
        prepare()
        compose.setContent {
            GaliaisTheme(dark = false) {
                CompositionLocalProvider(LocalImageDirectory provides cwd) {
                    Markdown("![Compact image](<${URI(null, null, imageName, null).toASCIIString()}>)", compact = true)
                }
            }
        }
        compose.waitUntil(5000) { compose.onAllNodesWithText("[Compact image]").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("[Compact image]").performTouchInput { click(center) }
        awaitNode("image-preview-bitmap")
        compose.onNodeWithContentDescription("关闭图片预览").performClick()
    }

    private fun awaitNode(tag: String) {
        compose.waitUntil(15_000) { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed()
    }

    private fun screenshot(name: String) {
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: error("Device screenshot unavailable")
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        DeviceEvidence.write("$name.png", bytes, "image/png")
    }
}

private class ImageServer(private val bytes: ByteArray) : AutoCloseable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val url = "http://127.0.0.1:${server.localPort}/image.png"
    private val worker = thread(isDaemon = true, name = "image-acceptance-http") {
        while (!server.isClosed) {
            val socket = runCatching { server.accept() }.getOrNull() ?: break
            socket.use {
                it.soTimeout = 5000
                val reader = it.getInputStream().bufferedReader()
                while (!reader.readLine().isNullOrEmpty()) Unit
                it.getOutputStream().apply {
                    write("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    write(bytes)
                    flush()
                }
            }
        }
    }
    override fun close() { server.close(); worker.join(1000) }
}
