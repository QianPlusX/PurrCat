package com.galiais.agent.acceptance

import android.graphics.Bitmap
import android.os.Build
import androidx.activity.BackEventCompat
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.engine.fs.ViewMode
import com.galiais.agent.ui.FilesScreen
import com.galiais.agent.ui.GaliaisTheme
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.files.DirectoryListContent
import com.galiais.agent.ui.files.rememberDirectoryListing
import com.galiais.agent.ui.galiaisCanvasBackground
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

class FilesScreenTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun withBrowser(
        extraFolders: Int = 0,
        theme: ThemeConfig = ThemeConfig.DEFAULT,
        test: (IsolatedTestDisplay, GaliaisApplication, File, File) -> Unit,
    ) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        val fm = app.fileManager
        val origin = fm.activeTab.id
        val originalView = fm.viewMode.value
        val root = File(app.getExternalFilesDir(null), "motion-${System.nanoTime()}")
        val child = File(root, "test-folder")
        check(child.mkdirs())
        File(root, "parent.txt").writeText("parent")
        File(child, "child.txt").writeText("child")
        repeat(extraFolders) { check(File(root, "z-folder-$it").mkdir()) }
        inst.runOnMainSync {
            fm.openTab(FileScope.ANDROID_STORAGE, root.path)
            fm.setViewMode(ViewMode.DETAILED)
        }
        val temporary = fm.activeTab.id
        try {
            IsolatedTestDisplay().use { display ->
                inst.runOnMainSync {
                    display.activity.setContent {
                        GaliaisTheme(theme, dark = false) {
                            Box(Modifier.testTag("browser").galiaisCanvasBackground()) {
                                FilesScreen(app, Modifier, onUseDirectory = {}, onReferenceFile = { _, _ -> })
                            }
                        }
                    }
                }
                compose.waitUntil(8_000) {
                    compose.onAllNodesWithText(child.name).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                compose.waitForIdle()
                test(display, app, root, child)
            }
        } finally {
            compose.mainClock.autoAdvance = true
            inst.runOnMainSync { fm.selectTab(origin); fm.closeTab(temporary); fm.setViewMode(originalView) }
            root.deleteRecursively()
        }
    }

    @Test fun returningFromFolderKeepsBackdropAcrossTheListAndRevealedParent() {
        val theme = ThemeConfig.DEFAULT.copy(backdropArt = "cyber_atelier", backdropOpacity = 0.75f, canvasTexture = "clean")
        withBrowser(theme = theme) { display, app, root, child ->
            compose.onNodeWithText(child.name).performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(6_000) { compose.onAllNodesWithText("child.txt").fetchSemanticsNodes().isNotEmpty() }
            val history = app.fileManager.activeTab
            val back = display.activity.onBackPressedDispatcher
            fun sample(name: String? = null): IntArray {
                val frame = compose.onNodeWithTag("browser").captureToImage().asAndroidBitmap()
                return try {
                    if (name != null) {
                        val png = ByteArrayOutputStream()
                        check(frame.compress(Bitmap.CompressFormat.PNG, 100, png))
                        DeviceEvidence.write("folder-$name.png", png.toByteArray(), "image/png")
                    }
                    // Neither directory has rows this far down. Include both sides of the moving seam.
                    IntArray(frame.width).also { frame.getPixels(it, 0, frame.width, 0, frame.height * 2 / 3, frame.width, 1) }
                } finally { frame.recycle() }
            }
            compose.waitUntil(6_000) { sample().distinct().size > 8 }
            val reference = sample("rest")
            fun childLeft() = compose.onNodeWithText("child.txt").getUnclippedBoundsInRoot().left.value
            val start = childLeft()
            val bounds = compose.onNodeWithTag("browser").getUnclippedBoundsInRoot()
            val width = (bounds.right - bounds.left).value
            val failures = mutableListOf<String>()
            fun compare(name: String) {
                val frame = sample(name)
                val changed = frame.indices.count { frame[it] != reference[it] }
                if (changed != 0) failures += "$name changed $changed of ${frame.size} pixels"
            }
            for (edge in listOf(BackEventCompat.EDGE_LEFT, BackEventCompat.EDGE_RIGHT)) {
                compose.runOnUiThread {
                    back.dispatchOnBackStarted(BackEventCompat(0f, 400f, 0f, edge))
                    back.dispatchOnBackProgressed(BackEventCompat(500f, 400f, 0.5f, edge))
                }
                compose.waitForIdle()
                check(app.fileManager.activeTab == history)
                val expected = if (edge == BackEventCompat.EDGE_LEFT) width / 2 else -width / 2
                check(kotlin.math.abs(childLeft() - start - expected) < 1f) { "Folder did not follow edge $edge" }
                compare(if (edge == BackEventCompat.EDGE_LEFT) "left" else "right")
                if (edge == BackEventCompat.EDGE_LEFT) {
                    compose.runOnUiThread { back.dispatchOnBackCancelled() }
                    compose.waitForIdle()
                    check(app.fileManager.activeTab == history)
                    compare("cancel")
                } else {
                    compose.runOnUiThread { back.onBackPressed() }
                    compose.waitUntil(6_000) { compose.onAllNodesWithText("parent.txt").fetchSemanticsNodes().isNotEmpty() }
                    check(app.fileManager.activeTab.path == root.path)
                    compare("commit")
                }
            }
            check(failures.isEmpty()) { failures.joinToString() }
        }
    }

    @Test fun openingAndReturningFromFolderMovesListInOppositeDirections() {
        withBrowser { _, app, root, child ->
            fun travel(name: String, click: SemanticsNodeInteraction, direction: Int) {
                compose.mainClock.autoAdvance = false
                click.performSemanticsAction(SemanticsActions.OnClick)
                compose.waitUntil(5_000) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty()
                }
                val row = compose.onNodeWithText(name)
                fun x() = row.fetchSemanticsNode().boundsInRoot.left
                val start = x()
                compose.mainClock.advanceTimeBy(64)
                val middle = x()
                compose.mainClock.advanceTimeBy(240)
                val end = x()
                compose.mainClock.autoAdvance = true
                check((start - middle) * direction > 2 && (middle - end) * direction > 2) {
                    "Expected horizontal travel for $name, got $start → $middle → $end"
                }
                row.assertIsDisplayed()
            }
            travel("child.txt", compose.onNodeWithText(child.name), 1)
            travel("parent.txt", compose.onNodeWithContentDescription("返回上级"), -1)
            check(app.fileManager.activeTab.path == root.path)
        }
    }

    @Test fun gridEmptyStateSearchAndGestureReturnRestoreTheScrolledFolder() {
        withBrowser(extraFolders = 40) { display, app, root, _ ->
            val fm = app.fileManager
            fun await(text: String) {
                compose.waitUntil(6_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
                compose.waitForIdle()
                compose.onNodeWithText(text).assertIsDisplayed()
            }
            fun tapAction(description: String) {
                compose.onNodeWithContentDescription(description).performSemanticsAction(SemanticsActions.OnClick)
                compose.waitForIdle()
            }
            fun back() {
                compose.runOnUiThread { display.activity.onBackPressedDispatcher.onBackPressed() }
                compose.waitForIdle()
            }
            tapAction("当前：详细列表，点击切换紧凑")
            tapAction("当前：紧凑列表，点击切换网格")
            check(fm.viewMode.value == ViewMode.GRID)
            compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("z-folder-35"))
            val folder = compose.onNodeWithText("z-folder-35")
            val before = folder.fetchSemanticsNode().boundsInRoot.top
            folder.performSemanticsAction(SemanticsActions.OnClick)
            check(fm.activeTab.path == File(root, "z-folder-35").path)
            val accessError = "尚未授予「所有文件访问权限」"
            compose.waitUntil(6_000) {
                compose.onAllNodes(hasText("当前目录为空") or hasText(accessError, substring = true)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(accessError, substring = true).assertDoesNotExist()
            await("当前目录为空")
            val history = fm.activeTab
            val dispatcher = display.activity.onBackPressedDispatcher
            fun swipe(edge: Int, cancel: Boolean) {
                compose.runOnUiThread {
                    dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 400f, 0f, edge))
                    dispatcher.dispatchOnBackProgressed(BackEventCompat(500f, 400f, 0.5f, edge))
                }
                compose.waitForIdle()
                check(fm.activeTab == history)
                compose.runOnUiThread { if (cancel) dispatcher.dispatchOnBackCancelled() else dispatcher.onBackPressed() }
                compose.waitForIdle()
            }
            swipe(BackEventCompat.EDGE_RIGHT, cancel = true)
            check(fm.activeTab == history)
            await("当前目录为空")
            swipe(BackEventCompat.EDGE_LEFT, cancel = false)
            await("z-folder-35")
            check(fm.activeTab.path == root.path)
            check(kotlin.math.abs(folder.fetchSemanticsNode().boundsInRoot.top - before) <= 1f)
            tapAction("搜索文件")
            compose.onNode(hasSetTextAction()).performTextReplacement("child.txt")
            await("child.txt")
            compose.onNode(hasSetTextAction()).performTextReplacement("test-folder")
            await("test-folder")
            compose.onNodeWithText("child.txt").assertDoesNotExist()
            back()
            await("z-folder-35")
            check(kotlin.math.abs(folder.fetchSemanticsNode().boundsInRoot.top - before) <= 1f)
            check(fm.activeTab.path == root.path)
        }
    }

    @Test fun delayedDirectoryStaysVisibleButInertAndOnlyLatestResultMovesIn() {
        val inst = InstrumentationRegistry.getInstrumentation()
        var path by mutableStateOf("/first")
        var reload by mutableIntStateOf(0)
        var reduced by mutableStateOf(false)
        val slow = CompletableDeferred<Unit>()
        val late = CompletableDeferred<Unit>()
        var taps = 0
        val visible = mutableSetOf<String>()
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false, reducedMotion = reduced) {
                        val listing = rememberDirectoryListing(path, reload) { request ->
                            when (request) {
                                "/late" -> withContext(NonCancellable) { late.await() }
                                "/slow" -> slow.await()
                                "/fail" -> error("读取失败")
                            }
                            request to if (request == "/empty") emptyList() else listOf("file")
                        }
                        Box(Modifier.fillMaxWidth().testTag("viewport")) {
                            DirectoryListContent(listing) { page, rows, _ ->
                                DisposableEffect(page) {
                                    visible += page
                                    onDispose { visible -= page }
                                }
                                Text(
                                    "$page/${rows.single()}",
                                    modifier = Modifier.fillMaxWidth().height(64.dp).clickable { taps++ },
                                )
                            }
                        }
                    }
                }
            }
            try {
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithText("/first/file").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                compose.waitForIdle()
                val viewport = compose.onNodeWithTag("viewport")
                val height = viewport.fetchSemanticsNode().boundsInRoot.height
                viewport.performTouchInput { click(center) }
                check(taps == 1)
                compose.mainClock.autoAdvance = false
                fun select(next: String) {
                    inst.runOnMainSync { path = next }
                    compose.mainClock.advanceTimeBy(48)
                }
                select("/late")
                select("/slow")
                compose.mainClock.advanceTimeBy(640)
                check(visible == setOf("/first"))
                check(viewport.fetchSemanticsNode().boundsInRoot.height == height)
                compose.onNodeWithText("/first/file").assertDoesNotExist()
                compose.onNodeWithText("当前目录为空").assertDoesNotExist()
                viewport.performTouchInput { click(center); longClick(center) }
                check(taps == 1)
                slow.complete(Unit)
                compose.waitUntil(5_000) {
                    compose.mainClock.advanceTimeByFrame()
                    compose.onAllNodesWithText("/slow/file").fetchSemanticsNodes().isNotEmpty()
                }
                val row = compose.onNodeWithText("/slow/file")
                fun left() = row.fetchSemanticsNode().boundsInRoot.left
                val start = left()
                compose.mainClock.advanceTimeBy(64)
                val middle = left()
                check(start > middle && middle > 0 && visible == setOf("/first", "/slow"))
                late.complete(Unit)
                compose.mainClock.advanceTimeBy(300)
                check(left() == 0f && visible == setOf("/slow"))
                inst.runOnMainSync { reload++ }
                compose.mainClock.advanceTimeBy(48)
                check(left() == 0f && visible == setOf("/slow"))
                inst.runOnMainSync { reduced = true }
                select("/other")
                compose.onNodeWithText("/other/file").assertIsDisplayed()
                check(visible == setOf("/other"))
                select("/fail")
                compose.onNodeWithText("读取失败").assertIsDisplayed()
                compose.onNodeWithText("当前目录为空").assertDoesNotExist()
                check(visible.isEmpty())
                select("/empty")
                compose.onNodeWithText("当前目录为空").assertIsDisplayed()
                compose.onNodeWithText("读取失败").assertDoesNotExist()
            } finally {
                slow.complete(Unit)
                late.complete(Unit)
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test fun lostTreeIsRecoverableFromTheFilesScreen() {
        assumeTrue(Build.VERSION.SDK_INT >= 31 && InstrumentationRegistry.getArguments().getString("liveRuntime") != "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        val fm = app.fileManager
        val origin = fm.activeTab
        IsolatedTestDisplay().use { display ->
            inst.runOnMainSync {
                display.activity.setContent {
                    GaliaisTheme(dark = false) {
                        FilesScreen(app, Modifier, onUseDirectory = {}, onReferenceFile = { _, _ -> })
                    }
                }
            }
            compose.waitUntil(8_000) {
                compose.onAllNodesWithContentDescription("更多工具").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
            }
            compose.onNodeWithContentDescription("更多工具").assertIsDisplayed()
            for (path in listOf("saf://expired", "saf://expired/primary%3ACode%2Fsrc")) {
                inst.runOnMainSync { fm.navigate(FileScope.ANDROID_STORAGE, path) }
                val message = "外部目录挂载已失效，请重新选择目录"
                compose.waitUntil(5_000) { compose.onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(message).assertIsDisplayed()
                compose.onNodeWithText("重试").performSemanticsAction(SemanticsActions.OnClick)
                compose.onNodeWithContentDescription("返回上级").performSemanticsAction(SemanticsActions.OnClick)
                compose.waitUntil(5_000) { fm.activeTab.path == origin.path && fm.activeTab.scope == origin.scope }
                compose.onNodeWithText(message).assertDoesNotExist()
            }
        }
    }
}
