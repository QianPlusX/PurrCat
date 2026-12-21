package com.galiais.agent.acceptance

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import androidx.activity.BackEventCompat
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.HostPluginUiSlot
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.island.AgentBubbleWorkbench
import com.galiais.agent.ui.*
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class BackdropImportAcceptanceTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val directory = File(context.cacheDir, "exports/backdrop-test-" + System.nanoTime()).apply { mkdirs() }
    private val imported = mutableListOf<String>()

    @After fun clean() {
        runBlocking { imported.forEach { ThemeBackdropStore.deleteCustom(context, it) } }
        directory.deleteRecursively()
    }

    private suspend fun load(file: File): File {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
        val saved = ThemeBackdropStore.importFromUri(context, uri)
        imported += saved
        return requireNotNull(ThemeBackdropStore.resolveCustomFile(context, saved)).also { assertTrue(it.isFile) }
    }

    @Test fun floatingTabsKeepOneBackdropBelowTheStatusBar() = checkTabs(dark = true, floating = true)
    @Test fun dockedTabsKeepOneBackdropBelowTheStatusBar() = checkTabs(dark = false, floating = false)

    private fun stripeTheme(floating: Boolean): ThemeConfig {
        check(context.packageName == "com.galiais.agent.acceptance")
        check(InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val source = File(directory, "stripe.png")
        // A second crop below the inset repeats the red stripe over the green area.
        val image = Bitmap.createBitmap(360, 792, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.GREEN)
        image.setPixels(IntArray(360 * 20) { Color.RED }, 0, 360, 0, 0, 360, 20)
        image.setPixels(IntArray(90 * 700) { Color.YELLOW }, 0, 90, 100, 80, 90, 700)
        source.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        image.recycle()
        return ThemeConfig.DEFAULT.copy(
            backdropArt = ThemeConfig.BACKDROP_CUSTOM,
            customBackdropPath = runBlocking { load(source).name },
            backdropOpacity = 0.75f,
            navBarStyle = if (floating) "floating_glass" else "tonal_bar",
        )
    }

    private fun awaitCanvas(): SemanticsNodeInteraction {
        compose.waitUntil(8_000) {
            compose.onAllNodesWithTag("canvas").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        return compose.onNodeWithTag("canvas")
    }

    private fun checkTabs(dark: Boolean, floating: Boolean) {
        val theme = stripeTheme(floating)
        val app = context.applicationContext as GaliaisApplication
        val selected = mutableIntStateOf(-1)
        val inset = if (floating) 40.dp else 28.dp
        IsolatedTestDisplay().use { display ->
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(theme, dark = dark, reducedMotion = true) {
                        Box(Modifier.fillMaxSize().testTag("canvas").galiaisCanvasBackground()) {
                            if (selected.intValue >= 0) {
                                KeepAliveTabHost(selected.intValue, 5, Modifier.fillMaxSize()) { page ->
                                    // The secondary display has no status bar. Supply a deterministic inset.
                                    val body = Modifier.fillMaxSize().padding(top = inset, bottom = if (floating) 0.dp else 76.dp)
                                        .testTag("tab-$page")
                                    when (page) {
                                        0 -> ConversationListScreen(app, body, open = {})
                                        1 -> SshScreen(app, body, onOpenEnvironmentHub = {})
                                        2 -> FilesScreen(app, body, onUseDirectory = {}, onReferenceFile = { _, _ -> })
                                        3 -> SettingsScreen(app, body, onNavigate = {}, onOpenSsh = { selected.intValue = 1 })
                                        4 -> PluginFullTabScreen(app, HostPluginUiSlot("fixture", "tab", "nav.tab", label = "插件"), null, body)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val canvas = awaitCanvas()
            val density = canvas.fetchSemanticsNode().layoutInfo.density
            val top = with(density) { inset.roundToPx() }
            val band = with(density) { 10.dp.roundToPx() }
            fun sample(): IntArray {
                val bitmap = canvas.captureToImage().asAndroidBitmap()
                return try {
                    IntArray(2 * band) { i -> bitmap.getPixel(3, if (i < band) i else top + i - band) }
                } finally { bitmap.recycle() }
            }
            compose.waitUntil(8_000) {
                val pixels = sample()
                Color.red(pixels[0]) - Color.green(pixels[0]) > 80 &&
                    Color.green(pixels[band]) - Color.red(pixels[band]) > 80
            }
            val reference = sample()
            val mismatches = mutableListOf<String>()
            for (page in listOf(1, 2, 3, 4, 0, 1)) {
                compose.runOnIdle { selected.intValue = page }
                compose.onNodeWithTag("tab-$page").assertIsDisplayed()
                val actual = sample()
                val changed = actual.indices.count { actual[it] != reference[it] }
                if (changed > 0) mismatches += "tab $page changed $changed of ${actual.size} pixels"
            }
            assertTrue(mismatches.joinToString(), mismatches.isEmpty())
        }
    }

    @Test fun standalonePagesUseTheFullWindowBackdrop() {
        val theme = stripeTheme(floating = false)
        val app = context.applicationContext as GaliaisApplication
        val page = mutableIntStateOf(0)
        IsolatedTestDisplay().use { display ->
            compose.runOnUiThread {
                display.activity.setContent {
                    GaliaisTheme(theme, dark = false) {
                        Box(Modifier.fillMaxSize().testTag("canvas")) {
                            when (page.intValue) {
                                0 -> Box(Modifier.fillMaxSize().galiaisCanvasBackground())
                                1 -> ModeSelectionContent(app)
                                2 -> AgentBubbleWorkbench(app, null) {}
                                3 -> SubPageScaffold("设置", onBack = {}) {}
                            }
                        }
                    }
                }
            }
            val canvas = awaitCanvas()
            fun margin(): Int {
                val frame = canvas.captureToImage().asAndroidBitmap()
                return try { frame.getPixel(3, frame.height / 2) } finally { frame.recycle() }
            }
            compose.waitUntil(8_000) { margin().let { Color.green(it) - Color.red(it) > 50 } }
            val reference = margin()
            val mismatches = listOf("mode", "bubble", "settings").filterIndexed { index, _ ->
                compose.runOnIdle { page.intValue = index + 1 }
                margin() != reference
            }
            assertTrue("Missing backdrop on $mismatches", mismatches.isEmpty())
        }
    }

    @Test fun returningHomeRevealsOnlyTheExposedStripOverTheImportedBackdrop() = checkReveal(tabs = true)
    @Test fun rtlLocalStackRevealsOnlyTheExposedStripOverTheImportedBackdrop() = checkReveal(tabs = false)

    private fun checkReveal(tabs: Boolean) {
        val theme = stripeTheme(floating = tabs).copy(fontScale = if (tabs) 1f else 1.3f)
        val direction = if (tabs) LayoutDirection.Ltr else LayoutDirection.Rtl
        val active = mutableIntStateOf(1)
        val reduced = mutableStateOf(false)
        IsolatedTestDisplay(densityDpi = if (tabs) 480 else 540).use { display ->
            compose.runOnUiThread {
                display.activity.setContent {
                    GaliaisTheme(theme, dark = tabs, reducedMotion = reduced.value) {
                        CompositionLocalProvider(LocalLayoutDirection provides direction) {
                            Box(Modifier.fillMaxSize().testTag("canvas")) {
                                val page: @Composable (Int) -> Unit = { index ->
                                    if (!tabs) SubPageScaffold("设置", onBack = {}) {}
                                    Box(Modifier.fillMaxSize().padding(top = 40.dp), contentAlignment = Alignment.Center) {
                                        if (index == 0) {
                                            Box(Modifier.fillMaxWidth().height(24.dp).background(androidx.compose.ui.graphics.Color.Blue))
                                        }
                                    }
                                }
                                val back = { active.intValue = 0 }
                                if (tabs) {
                                    KeepAliveTabHost(active.intValue, 2, Modifier.fillMaxSize().galiaisCanvasBackground(), back, page)
                                } else {
                                    LocalPageStack(active.intValue, 0.takeIf { active.intValue == 1 }, back) { index ->
                                        // Theme settings and its gallery each own a local stack.
                                        LocalPageStack(0, null, {}) { page(index) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            val canvas = awaitCanvas()
            val top = with(canvas.fetchSemanticsNode().layoutInfo.density) { 40.dp.roundToPx() }
            fun pixels(): IntArray {
                val frame = canvas.captureToImage().asAndroidBitmap()
                return try {
                    IntArray(frame.width).also { frame.getPixels(it, 0, frame.width, 0, (frame.height + top) / 2, frame.width, 1) }
                } finally { frame.recycle() }
            }
            compose.waitUntil(8_000) { pixels().first().let { Color.green(it) - Color.red(it) > 50 } }
            val rest = pixels()
            val back = display.activity.onBackPressedDispatcher
            for (edge in listOf(BackEventCompat.EDGE_RIGHT, BackEventCompat.EDGE_LEFT)) {
                compose.runOnUiThread { back.dispatchOnBackStarted(BackEventCompat(0f, 400f, 0f, edge)) }
                for (progress in listOf(0.2f, 0.8f, 1f, 0f, 0.5f)) {
                    compose.runOnUiThread { back.dispatchOnBackProgressed(BackEventCompat(500f, 400f, progress, edge)) }
                    compose.waitForIdle()
                    val actual = pixels()
                    val revealed = (rest.size * progress).toInt()
                    val changed = actual.indices.count { x ->
                        val distance = if (edge == BackEventCompat.EDGE_LEFT) x else actual.lastIndex - x
                        actual[x] != if (distance < revealed) Color.BLUE else rest[x]
                    }
                    assertEquals("edge $edge progress $progress mismatched pixels", 0, changed)
                    assertEquals(1, active.intValue)
                }
                if (edge == BackEventCompat.EDGE_RIGHT) {
                    compose.runOnUiThread { back.dispatchOnBackCancelled() }
                    compose.waitForIdle()
                    assertArrayEquals(rest, pixels())
                } else {
                    compose.runOnUiThread { back.onBackPressed() }
                    compose.waitForIdle()
                    assertEquals(0, active.intValue)
                    assertTrue(pixels().all { it == Color.BLUE })
                }
            }
            compose.runOnIdle { reduced.value = true; active.intValue = 1 }
            compose.waitForIdle()
            compose.runOnUiThread {
                back.dispatchOnBackStarted(BackEventCompat(0f, 400f, 0f, BackEventCompat.EDGE_LEFT))
                back.dispatchOnBackProgressed(BackEventCompat(500f, 400f, 0.5f, BackEventCompat.EDGE_LEFT))
            }
            compose.waitForIdle()
            assertArrayEquals(rest, pixels())
            compose.runOnUiThread { back.onBackPressed() }
            compose.waitForIdle()
            assertEquals(0, active.intValue)
            assertTrue(pixels().all { it == Color.BLUE })
        }
    }

    @Test fun contentUriAppliesJpegOrientationBeforeScaling() = runBlocking {
        val file = File(directory, "rotated.jpg")
        val source = Bitmap.createBitmap(1920, 960, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.BLUE)
        file.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.JPEG, 95, it)) }
        source.recycle()
        ExifInterface(file.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        val saved = load(file)
        assertEquals("jpg", saved.extension)
        val decoded = requireNotNull(BitmapFactory.decodeFile(saved.path))
        try {
            assertEquals(720, decoded.width)
            assertEquals(1440, decoded.height)
            assertTrue(Color.blue(decoded.getPixel(12, 12)) > 235)
        } finally {
            decoded.recycle()
        }
    }

    @Test fun transparentPngAndFailedReplacement() = runBlocking {
        val file = File(directory, "transparent.png")
        val source = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888)
        source.eraseColor(0x4000ff00)
        file.outputStream().use { assertTrue(source.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        source.recycle()
        val saved = load(file)
        assertEquals("png", saved.extension)
        val decoded = requireNotNull(BitmapFactory.decodeFile(saved.path))
        try {
            assertEquals(64, decoded.width)
            assertEquals(32, decoded.height)
            assertEquals(64, Color.alpha(decoded.getPixel(0, 0)))
        } finally {
            decoded.recycle()
        }
        val previous = saved.readBytes()
        val invalid = File(directory, "invalid.jpg").apply { writeText("damaged image") }
        assertTrue(runCatching { load(invalid) }.isFailure)
        assertArrayEquals(previous, saved.readBytes())
        assertEquals(1, imported.size)
    }
}
