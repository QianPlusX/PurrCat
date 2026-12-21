package com.galiais.agent.acceptance

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.Intent
import android.provider.DocumentsContract
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import com.galiais.agent.engine.fs.*
import com.galiais.agent.ui.FilesScreen
import com.galiais.agent.ui.selectDirectoryAsProject
import com.galiais.agent.ui.projectDisplayName
import com.galiais.agent.ui.GaliaisTheme
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Opt in only. Use the system picker on a secondary display for this app's own disposable media folder. */
class ExternalTreePickerTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun clickText(label: String) {
        compose.waitUntil(8_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(label).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun clickIcon(label: String) {
        compose.waitUntil(8_000) {
            compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        }
        compose.onNodeWithContentDescription(label).performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun expectFile(name: String) {
        compose.waitUntil(8_000) { compose.onAllNodesWithText(name).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(name).assertIsDisplayed()
    }

    @Test fun persistBindAndRevoke() = runBlocking {
        assumeTrue(android.os.Build.VERSION.SDK_INT >= 31)
        assumeTrue(InstrumentationRegistry.getArguments().getString("testPicker") == "true" &&
            InstrumentationRegistry.getArguments().getString("liveRuntime") == "true")
        val inst = InstrumentationRegistry.getInstrumentation()
        val app = inst.targetContext.applicationContext as GaliaisApplication
        check(app.packageName == "com.galiais.agent.acceptance")
        val power = app.getSystemService(android.os.PowerManager::class.java)
        val keyguard = app.getSystemService(android.app.KeyguardManager::class.java)
        check(power.isInteractive && !keyguard.isKeyguardLocked) {
            "System picker requires an awake, unlocked device"
        }
        val automation = inst.uiAutomation
        val serviceInfo = checkNotNull(automation.serviceInfo) { "Android UI automation is unavailable" }
        val flags = serviceInfo.flags
        val leaf = "pc-test-${System.nanoTime()}"
        val source = File(app.externalMediaDirs.first(), leaf)
        val docId = "primary:Android/media/${app.packageName}/$leaf"
        val authority = "com.android.externalstorage.documents"
        val runtime = app.runtime
        var created = false
        val expectedUri = DocumentsContract.buildTreeDocumentUri(authority, docId)
        val log = File(app.filesDir, "picker-test.log")
        log.writeText("begin\n")
        val display = IsolatedTestDisplay(allowSystemPicker = true)
        val settings = app.settings
        val original = settings.state.value
        val paths = mutableListOf<String>()
        try {
            check(source.mkdir())
            created = true
            check(source.canonicalPath.endsWith("/" + docId.substringAfter(':')))
            File(source, "hello.txt").writeText("read")
            val nested = File(source, "子目录 a").apply { check(mkdir()) }
            File(nested, "inside.txt").writeText("in")
            val sibling = File(source, "sibling").apply { check(mkdir()) }
            File(source, "$leaf.check").writeText("bound")
            automation.serviceInfo = serviceInfo.apply {
                this.flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            }
            val activityHost = display.activity
            val displayId = display.displayId
            val fm = app.fileManager
            val origin = fm.activeTab
            val opened = java.util.concurrent.CopyOnWriteArrayList<String>()
            val answer = CompletableDeferred<ActivityResult>()
            // Use the production contract and callback. Only select the test display and initial folder here.
            var requests = 0
            val owner = object : ActivityResultRegistryOwner {
                override val activityResultRegistry = object : ActivityResultRegistry() {
                    override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>,
                                                  input: I, options: ActivityOptionsCompat?) {
                        val intent = contract.createIntent(activityHost, input)
                        check(intent.action == Intent.ACTION_OPEN_DOCUMENT_TREE)
                        if (++requests == 1) {
                            dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                            return
                        }
                        val launcher = activityHost.activityResultRegistry.register(
                            "external-tree", ActivityResultContracts.StartActivityForResult()
                        ) { result ->
                            answer.complete(result)
                            dispatchResult(requestCode, result.resultCode, result.data)
                        }
                        launcher.launch(intent.setPackage("com.android.documentsui")
                            .putExtra(ActivityResultContracts.StartActivityForResult.EXTRA_ACTIVITY_OPTIONS_BUNDLE, display.options)
                            .putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(authority, docId)))
                    }
                }
            }
            inst.runOnMainSync {
                activityHost.setContent {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                        GaliaisTheme(dark = false) {
                            FilesScreen(app, Modifier, onUseDirectory = {
                                app.selectDirectoryAsProject(it)
                                opened.add(it)
                            }, onReferenceFile = { _, _ -> })
                        }
                    }
                }
            }
            val previous = fm.mountedSafTrees.value
            clickIcon("更多工具")
            clickText("挂载外部目录")
            compose.waitForIdle()
            check(requests == 1 && fm.activeTab == origin && fm.mountedSafTrees.value == previous)
            inst.requireMainImeIdle()
            clickIcon("更多工具")
            clickText("挂载外部目录")
            check(requests == 2)
            fun pickerRoot(): AccessibilityNodeInfo? =
                automation.windowsOnAllDisplays.get(displayId).orEmpty().firstNotNullOfOrNull {
                    it.root?.takeIf { node -> node.packageName.toString() in setOf("com.android.documentsui", "com.google.android.documentsui") }
                }
            suspend fun clickExactFolderButton(confirm: Boolean) {
                inst.requireMainImeIdle()
                repeat(35) {
                    delay(200)
                    val root = pickerRoot() ?: return@repeat
                    val nodes = mutableListOf<AccessibilityNodeInfo>()
                    fun collect(node: AccessibilityNodeInfo) {
                        if (nodes.size >= 120) return
                        nodes.add(node)
                        for (i in 0 until node.childCount) node.getChild(i)?.let(::collect)
                    }
                    collect(root)
                    val match = nodes.any { node ->
                        node.text?.contains(leaf) == true || node.contentDescription?.contains(leaf) == true
                    }
                    if (!match) return@repeat
                    // Never consent to any other directory even if the picker ignores the initial URI.
                    val target = nodes.singleOrNull { node ->
                        node.isEnabled && node.isClickable &&
                            if (confirm) node.viewIdResourceName?.endsWith("/button1") == true && nodes.none { it.text?.toString() == "$leaf.check" }
                            else node.viewIdResourceName?.substringAfterLast('/') in setOf("action_menu_select", "button1") &&
                                nodes.any { it.text?.toString() == "$leaf.check" }
                    }
                    if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                }
                error("Could not verify the test directory in DocumentsUI")
            }
            clickExactFolderButton(false)
            log.appendText("selected\n")
            if (!answer.isCompleted) clickExactFolderButton(true)
            val data = requireNotNull(withTimeout(5000) { answer.await() }.data)
            val uri = requireNotNull(data.data)
            check(uri.authority == authority && DocumentsContract.getTreeDocumentId(uri) == docId)
            compose.waitUntil(8_000) { fm.mountedSafTrees.value.any { it.uriString == uri.toString() } }
            val tree = fm.mountedSafTrees.value.single { it.uriString == uri.toString() }
            check(tree.displayName == leaf && directWorkspace(app, tree, docId).source == source)
            val rootPath = "saf://${tree.id}"
            expectFile("hello.txt")
            check(fm.activeTab.path == rootPath)
            fun expectLocalOnly(action: () -> Unit) {
                val warning = async(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    app.conversations.messages.first { it.contains("仅支持本地目录") }
                }
                try {
                    action()
                    compose.waitUntil(5_000) { warning.isCompleted }
                    check(fm.activeTab.path == rootPath)
                    compose.onNodeWithText("文件夹对比与同步").assertDoesNotExist()
                } finally { warning.cancel() }
            }
            for (label in listOf("远程存储 · WebDAV、S3、FTP", "应用管理与 APK 提取", "局域网扫码接收文件")) {
                clickIcon("更多工具")
                expectLocalOnly { clickText(label) }
            }
            compose.onNodeWithText(nested.name).performSemanticsAction(SemanticsActions.OnLongClick)
            clickText(sibling.name)
            expectLocalOnly { clickText("对比差异") }
            clickIcon("更多工具")
            clickText("双栏分屏联动模式")
            compose.onNodeWithText(".. 返回上级").assertDoesNotExist()
            expectLocalOnly { clickText("对比两栏") }
            clickText("切为主栏")
            compose.waitUntil(5_000) { fm.activeTab.id == origin.id }
            clickText("关闭")
            compose.waitUntil(5_000) { compose.onAllNodesWithText("对比两栏").fetchSemanticsNodes().isEmpty() }
            clickText(nested.name)
            expectFile("inside.txt")
            check(fm.activeTab.path.startsWith("$rootPath/"))
            clickIcon("返回上级")
            expectFile("hello.txt")
            clickIcon("返回上级")
            compose.waitUntil(5_000) { fm.activeTab.scope == origin.scope }
            clickText("手机存储")
            expectFile("hello.txt")
            check(fm.activeTab.path == rootPath)
            log.appendText("persisted and reopened\n")
            withTimeout(90_000) {
                runtime.snapshot.first { it.bound }
                withContext(Dispatchers.Main) {
                    runtime.switchMode(RUNTIME_MODE_PROOT)
                    if (runtime.snapshot.value.idle) runtime.start()
                }
                runtime.snapshot.first { it.ready }
                app.conversations.initialSyncDone.first { it }
            }
            clickText("直接用作工作区")
            clickText("取消")
            check(opened.isEmpty() && settings.state.value.defaultCwd == original.defaultCwd)
            clickText("直接用作工作区")
            clickText("直接使用")
            compose.waitUntil(45_000) { opened.isNotEmpty() }
            val path = opened.single()
            check(settings.state.value.defaultCwd == path && path in settings.state.value.projects)
            check(projectDisplayName(path, fm.mountedSafTrees.value) == leaf)
            log.appendText("connected\n")
            val files = WorkspaceFiles(runtime, app.envSsh)
            check(files.exec(listOf("cat", "hello.txt"), path).stdout == "read")
            files.write("$path/hello.txt", "edited")
            check(File(source, "hello.txt").readText() == "edited")
            val current = fm.mountedSafTrees.value.single { it.id == tree.id }
            check(current.directDocuments == listOf(docId) && current.workspaceMirrorPath == null)
            val child = "$path/${nested.name}"
            val unrelated = "$path-other"
            paths.addAll(listOf(path, child, unrelated))
            val interruption = async(start = CoroutineStart.UNDISPATCHED) { runtime.snapshot.first { !it.ready } }
            try {
                clickText("打开工作区")
                compose.waitUntil(8_000) { opened.size == 2 }
                check(opened.last() == path)
                clickText(nested.name)
                expectFile("inside.txt")
                clickText("打开工作区")
                compose.waitUntil(8_000) { opened.size == 3 }
                check(opened.last() == child && settings.state.value.defaultCwd == child)
                check(!interruption.isCompleted && fm.mountedSafTrees.value.single { it.id == tree.id } == current)
                check(files.exec(listOf("cat", "inside.txt"), child).stdout == "in")
                clickIcon("返回上级")
                expectFile("hello.txt")
                log.appendText("reopened root and child without restart\n")
            } finally { interruption.cancel() }
            val mirror = fm.syncSafTreeToWorkspace(tree.id).mirrorPath
            check(mirror == "$DEFAULT_WORKSPACE/mounts/$leaf")
            try {
                check(files.exec(listOf("cat", "hello.txt"), mirror).stdout == "edited")
                files.write("$mirror/hello.txt", "copy only")
                check(File(source, "hello.txt").readText() == "edited" && !File(nested, "mounts").exists())
                clickText("写回原目录")
                clickText("取消")
                check(File(source, "hello.txt").readText() == "edited")
                clickText("写回原目录")
                clickText("确认写回")
                compose.waitUntil(10_000) {
                    runCatching { File(source, "hello.txt").readText() }.getOrNull() == "copy only" &&
                        compose.onAllNodesWithText("正在写回原目录…").fetchSemanticsNodes().isEmpty()
                }
                check(File(source, "hello.txt").readText() == "copy only")
                files.write("$path/hello.txt", "edited")
                log.appendText("isolated copy and explicit writeback\n")
            } finally {
                files.remove(mirror)
            }
            settings.toggleProjectCollapsed(path)
            paths.forEach(settings::trust)
            clickIcon("管理挂载目录 $leaf")
            clickText("卸载此外部目录")
            clickText("卸载")
            compose.waitUntil(45_000) { fm.mountedSafTrees.value.none { it.id == tree.id } && !runtime.snapshot.value.ready }
            compose.waitUntil(45_000) { runtime.snapshot.value.ready }
            compose.waitForIdle()
            check(fm.tabs.value.all { tab ->
                !tab.path.startsWith(rootPath) && (tab.backStack + tab.forwardStack).none { rootPath in it }
            })
            check(app.contentResolver.persistedUriPermissions.none { it.uri == uri })
            check(fm.directMount(path) == null)
            check(files.exec(listOf("test", "!", "-e", "$path/hello.txt"), DEFAULT_WORKSPACE).exitCode == 0)
            check(File(source, "hello.txt").readText() == "edited")
            val state = settings.state.value
            check(path !in state.projects && path !in state.collapsedProjects && state.defaultCwd != path)
            check(unrelated in state.trustedProjects)
            val trusted = paths.take(2).filter { it in state.trustedProjects }
            log.appendText("revoked, residual trusts=${trusted.size}\n")
            check(child !in state.projects && state.defaultCwd != child)
            check(trusted.isEmpty()) { "Stale project trust=$trusted" }
            Unit
        } finally {
            withContext(NonCancellable) {
                try {
                    app.fileManager.mountedSafTrees.value.singleOrNull { it.uriString == expectedUri.toString() }?.let {
                        app.fileManager.unmountSafTree(it.id)
                    }
                    paths.forEach { settings.untrust(it); settings.removeProject(it) }
                    settings.setDefaultCwd(original.defaultCwd)
                    withContext(Dispatchers.Main) { if (runtime.snapshot.value.ready) runtime.stop() }
                } finally {
                    // Android can disconnect UiAutomation before the instrumentation timeout is reported.
                    runCatching { automation.serviceInfo = serviceInfo.apply { this.flags = flags } }
                        .onFailure { log.appendText("UI automation disconnected\n") }
                    try { display.close() } finally { if (created) source.deleteRecursively() }
                }
            }
        }
    }
}
