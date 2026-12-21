package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.ui.ds.SolTextRole
import com.galiais.agent.ui.ds.SolWorkspaceFrame
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ArtifactKind
import com.galiais.agent.engine.ChatArtifact
import com.galiais.agent.engine.WorkspaceFiles
import com.galiais.agent.engine.fs.ClipboardMode
import com.galiais.agent.engine.fs.ExternalStorageBridge
import com.galiais.agent.engine.fs.FileNode
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.FileScope
import com.galiais.agent.engine.fs.LocalFsHelper
import com.galiais.agent.engine.fs.MediaFilter
import com.galiais.agent.engine.fs.MountInfo
import com.galiais.agent.engine.fs.MountedSafTree
import com.galiais.agent.engine.fs.SearchHit
import com.galiais.agent.engine.fs.TextCodec
import com.galiais.agent.engine.fs.ViewMode
import com.galiais.agent.engine.fs.ViewerCategory
import com.galiais.agent.engine.fs.compressInPlace
import com.galiais.agent.engine.fs.compressToZipUri
import com.galiais.agent.engine.fs.exportSingleFileToUri
import com.galiais.agent.engine.fs.extractArchive
import com.galiais.agent.engine.fs.importExternalFolderTree
import com.galiais.agent.engine.fs.importExternalUris
import com.galiais.agent.engine.fs.joinVfsPath
import com.galiais.agent.engine.fs.normalizeVfsPath
import com.galiais.agent.engine.fs.pasteClipboard
import com.galiais.agent.engine.fs.pushWorkspaceToSafTree
import com.galiais.agent.engine.fs.useExternalWorkspace
import com.galiais.agent.engine.fs.removeExternalTree
import com.galiais.agent.engine.fs.directWorkspace
import com.galiais.agent.engine.fs.connectedGuest
import com.galiais.agent.engine.fs.externalDisplayPath
import com.galiais.agent.ui.files.SafWorkspaceAction
import com.galiais.agent.engine.fs.DirectAvailability
import com.galiais.agent.engine.fs.DirectAccessRequired
import com.galiais.agent.engine.fs.TreeGrantRequired
import com.galiais.agent.engine.fs.search
import com.galiais.agent.engine.fs.syncSafTreeToWorkspace
import com.galiais.agent.ui.files.BatchRenameDialog
import com.galiais.agent.ui.files.CodeEditorDialog
import com.galiais.agent.ui.files.CreateFileDialog
import com.galiais.agent.ui.files.CompactRootStatusBar
import com.galiais.agent.ui.files.CreateAndImportSheet
import com.galiais.agent.ui.files.DiskUsageAnalyzerSheet
import com.galiais.agent.ui.files.ExportFileSheet
import com.galiais.agent.ui.files.FileActionSheet
import com.galiais.agent.ui.files.FileBookmarksAndTrashSheet
import com.galiais.agent.ui.files.FileListRow
import com.galiais.agent.ui.files.FilePropertiesSheet
import com.galiais.agent.ui.files.FilesDualPaneDock
import com.galiais.agent.ui.files.FilesHeaderMoreMenuContent
import com.galiais.agent.ui.files.FilesProOverlayHost
import com.galiais.agent.ui.files.FilesProState
import com.galiais.agent.ui.files.dispatchSelectedDiff
import com.galiais.agent.ui.files.triggerQuickShareFile
import com.galiais.agent.ui.files.DirectoryPageLayers
import com.galiais.agent.ui.files.FilterAndSortTray
import com.galiais.agent.ui.files.MediaGridTile
import com.galiais.agent.ui.files.MultiSelectActionBar
import com.galiais.agent.ui.files.PathAndUtilityBar
import com.galiais.agent.ui.files.SafActiveBridgeBar
import com.galiais.agent.ui.files.SafMountStrip
import com.galiais.agent.ui.files.SafWorkspaceMirrorBar
import com.galiais.agent.ui.files.ScopeSegmentedHeader
import com.galiais.agent.ui.files.TabCounterButton
import com.galiais.agent.ui.files.TabManagerSheet
import com.galiais.agent.ui.files.TransferDock
import com.galiais.agent.ui.files.TwoFileDiffSheet
import com.galiais.agent.ui.files.UniversalFileViewerDialog
import com.galiais.agent.ui.files.buildPathBreadcrumbs
import com.galiais.agent.ui.ds.SolActionStrip
import com.galiais.agent.ui.ds.SolCallout
import com.galiais.agent.ui.ds.SolTone
import com.galiais.agent.ui.ds.solLazyGridEdgeFade
import com.galiais.agent.ui.ds.solLazyListEdgeFade
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.regex.PatternSyntaxException

@Composable
private fun rememberSafWorkspaceAction(
    app: GaliaisApplication,
    tree: MountedSafTree,
    path: String,
    reload: Int,
    runtime: com.galiais.agent.engine.RuntimeSnapshot,
    busy: Boolean,
    onPickTree: () -> Unit,
    onUse: (String, Boolean) -> Unit,
): SafWorkspaceAction {
    val context = LocalContext.current
    var revision by remember { mutableIntStateOf(0) }
    var confirm by remember(tree.id, path) { mutableStateOf(false) }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) { revision++ }
    val status by rememberBackgroundValue(DirectAvailability("正在检查目录权限…"), tree, path, reload, revision, runtime.ready) {
        withContext(Dispatchers.IO) {
            try {
                val (current, _, docId) = app.fileManager.parseSafRef(path)
                directWorkspace(app, current, docId)
                DirectAvailability(connected = app.connectedGuest(current, docId) != null)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                DirectAvailability(
                    issue = failure.message ?: "无法直接使用该目录",
                    requestAccess = failure is DirectAccessRequired,
                    requestTree = failure is TreeGrantRequired,
                )
            }
        }
    }
    if (confirm) {
        val name = buildPathBreadcrumbs(path, listOf(tree)).last().first.removePrefix("SAF · ")
        val runtimeNotice = if (runtime.idle) "将启动本地环境。" else "将重启本地环境，请先保存终端工作。"
        GaliaisConfirmDialog(
            title = "直接使用「$name」？",
            message = "将设为默认项目。Agent 和终端会直接修改原文件。$runtimeNotice",
            confirmText = "直接使用",
            onConfirm = { confirm = false; onUse(path, true) },
            onDismiss = { confirm = false },
        )
    }
    return when {
        status.requestTree -> SafWorkspaceAction(status.issue, "重新授权", !busy, onPickTree)
        status.requestAccess -> SafWorkspaceAction(status.issue, "去授权", !busy) {
            ExternalStorageBridge.openAllFilesPermissionSettings(context)
        }
        status.issue != null -> SafWorkspaceAction(status.issue, null, false) {}
        else -> {
            val enabled = runtime.bound && (runtime.ready || runtime.idle)
            val detail = when {
                !enabled -> "正在准备本地环境…"
                status.connected -> "已关联工作区，修改会直接保存到原目录。"
                else -> "直接使用会修改原文件，副本可单独编辑。"
            }
            SafWorkspaceAction(detail, status.actionLabel, enabled && !busy) {
                if (status.connected) onUse(path, false) else confirm = true
            }
        }
    }
}

internal fun validateFileSearchRegex(query: String, useRegex: Boolean): String? {
    if (!useRegex || query.isBlank()) return null
    return try {
        Regex(query)
        null
    } catch (e: PatternSyntaxException) {
        "正则表达式无效：${e.description ?: "请检查语法"}"
    }
}

/** 全功能四域文件管理器主页面（Editorial Craft 轻盈分层架构 + 单手拇指 FAB + 全格式查看与专业代码编辑）。 */
private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "avif")

private data class SafTreePickResult(val uri: Uri, val grantedFlags: Int)

/** 保留结果 Intent 授权掩码的 SAF 目录树选择契约，便于按实际权限精确持久化并兼容只读提供程序。 */
private class OpenPersistableDocumentTreeContract : ActivityResultContract<Uri?, SafTreePickResult?>() {
    override fun createIntent(context: Context, input: Uri?): Intent {
        return Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            if (input != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                putExtra(DocumentsContract.EXTRA_INITIAL_URI, input)
            }
        }
    }

    override fun parseResult(resultCode: Int, intent: Intent?): SafTreePickResult? {
        if (resultCode != Activity.RESULT_OK || intent == null) return null
        val uri = intent.data ?: return null
        return SafTreePickResult(uri, intent.flags)
    }
}

@Composable
internal fun rememberExternalTreePicker(
    app: GaliaisApplication,
    onMounted: (MountedSafTree) -> Unit,
): () -> Unit {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(remember { OpenPersistableDocumentTreeContract() }) { picked ->
        if (picked == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching {
                val (treeUri, grantedFlags) = picked
                withContext(Dispatchers.IO) {
                    check(DocumentsContract.isTreeUri(treeUri)) { "所选路径不是可挂载的目录" }
                    runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrElse {
                        throw IllegalStateException("所选外部目录授权无效，请重新选择", it)
                    }
                    ExternalStorageBridge.takePersistableTreePermission(context, treeUri, grantedFlags)
                    val name = ExternalStorageBridge.queryDisplayName(context, treeUri)
                    app.fileManager.mountSafTree(treeUri, name)
                }
            }.onSuccess { mounted ->
                app.conversations.notify("已挂载「${mounted.displayName}」")
                onMounted(mounted)
            }.onFailure { e ->
                if (e is CancellationException) throw e
                app.conversations.notify(e.message ?: "挂载失败，请重新选择目录")
            }
        }
    }
    return {
        runCatching { launcher.launch(null) }.onFailure {
            app.conversations.notify("无法打开系统目录选择器")
        }
    }
}

internal fun projectBrowserScope(path: String, trees: List<MountedSafTree>): FileScope? = when {
    path.startsWith("/") -> FileScope.LINUX_WORKSPACE
    path.startsWith("saf://") && trees.any { path == "saf://${it.id}" } -> FileScope.ANDROID_STORAGE
    else -> null
}

private data class FileSearch(
    val directory: FileRef,
    val query: String,
    val content: Boolean,
    val regex: Boolean,
    val attempt: Int,
)

private data class BrowserPage(
    val tabId: String,
    val directory: FileRef,
    val mode: ViewMode,
    val filter: MediaFilter,
)

private class BrowserScrollPositions : LinkedHashMap<BrowserPage, Pair<Int, Int>>(32, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<BrowserPage, Pair<Int, Int>>?) = size > 32
}

@Composable
fun FilesScreen(
    app: GaliaisApplication,
    modifier: Modifier,
    requestedPath: String? = null,
    onConsumeRequestedPath: () -> Unit = {},
    requestedFile: FileRevealRequest? = null,
    onConsumeRequestedFile: () -> Unit = {},
    onOpenSsh: () -> Unit = {},
    onOpenTerminal: (cwd: String, onClosed: () -> Unit) -> Unit = { _, _ -> },
    onUseDirectory: (String) -> Unit,
    onReferenceFile: (cwd: String, file: String) -> Unit,
) {
    val fm = app.fileManager
    val runtime by app.runtime.snapshot.collectAsStateWithLifecycle()
    val rootAvailable by app.runtime.rootAvailable.collectAsStateWithLifecycle()
    val tabs by fm.tabs.collectAsStateWithLifecycle()
    val activeTabId by fm.activeTabId.collectAsStateWithLifecycle()
    val clipboard by fm.clipboard.collectAsStateWithLifecycle()
    val transfers by fm.transfers.collectAsStateWithLifecycle()
    val sortField by fm.sortField.collectAsStateWithLifecycle()
    val sortAsc by fm.sortAsc.collectAsStateWithLifecycle()
    val viewMode by fm.viewMode.collectAsStateWithLifecycle()
    val showHidden by fm.showHidden.collectAsStateWithLifecycle()
    val rootWriteUnlocked by fm.rootWriteUnlocked.collectAsStateWithLifecycle()
    val backupOnRootEdit by fm.backupOnRootEdit.collectAsStateWithLifecycle()
    val pendingSharedUris by fm.pendingSharedUris.collectAsStateWithLifecycle()
    val safTrees by fm.mountedSafTrees.collectAsStateWithLifecycle()

    val activeTab = tabs.firstOrNull { it.id == activeTabId } ?: tabs.first()
    val activeScope = activeTab.scope
    val path = activeTab.path
    val directory = remember(activeScope, path) { FileRef(activeScope, path) }
    val backTarget = remember(activeTab) { activeTab.backTarget }
    val hasRoot = rootAvailable == true

    val legacyFiles = remember { WorkspaceFiles(app.runtime, app.envSsh) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    val scrollPositions = remember { BrowserScrollPositions() }
    var entries by remember { mutableStateOf<List<FileNode>>(emptyList()) }
    var gitStatuses by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var mountInfo by remember(directory) { mutableStateOf<MountInfo?>(null) }
    var loading by remember(directory) { mutableStateOf(true) }
    var error by remember(directory) { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    var loadedDirectory by remember { mutableStateOf<FileRef?>(null) }
    var revealedFile by remember { mutableStateOf<FileRevealRequest?>(null) }
    var pendingRevealScroll by remember { mutableStateOf<FileRef?>(null) }
    var mediaFilter by remember { mutableStateOf(MediaFilter.ALL) }
    var showFilterTray by remember { mutableStateOf(false) }

    // 多选态
    var selectedPaths by remember(activeTabId, directory) { mutableStateOf<Set<String>>(emptySet()) }
    val selectionMode = selectedPaths.isNotEmpty()

    // 搜索态（文件名搜索 + 全文 Grep 搜索）
    var searching by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }
    var searchContentMode by remember { mutableStateOf(false) }
    var searchRegex by remember { mutableStateOf(false) }
    var searchRetry by remember { mutableIntStateOf(0) }
    val searchRequest = remember(searching, directory, searchQuery, searchContentMode, searchRegex, searchRetry) {
        if (searching && searchQuery.isNotBlank()) FileSearch(directory, searchQuery, searchContentMode, searchRegex, searchRetry) else null
    }
    var searchResults by remember(searchRequest) { mutableStateOf<List<SearchHit>?>(null) }
    var searchError by remember(searchRequest) { mutableStateOf<String?>(null) }
    val searchBusy = searchRequest != null && searchResults == null && searchError == null
    val searchRegexError = remember(searchQuery, searchRegex) { validateFileSearchRegex(searchQuery, searchRegex) }

    // 编辑器与全格式查看器路由态
    var editorTarget by remember { mutableStateOf<Pair<FileRef, Int?>?>(null) }
    var viewerTarget by remember { mutableStateOf<FileRef?>(null) }

    // 各类抽屉与弹窗态（绝大多数收纳进 proState 避免主函数 DEX 寄存器膨胀）
    var showCreateSheet by remember { mutableStateOf(false) }
    var showTabSheet by remember { mutableStateOf(false) }
    var actionSheetNode by remember { mutableStateOf<FileNode?>(null) }
    var showBookmarksSheet by remember { mutableStateOf(false) }
    var propertiesNode by remember { mutableStateOf<FileNode?>(null) }
    var exportTarget by remember { mutableStateOf<FileRef?>(null) }
    var batchRenameTargets by remember { mutableStateOf<List<FileRef>?>(null) }
    var pendingSaveAsRef by remember { mutableStateOf<FileRef?>(null) }
    var pendingZipExportRefs by remember { mutableStateOf<List<FileRef>?>(null) }
    var openingPluginSurface by remember { mutableStateOf<Pair<String, String>?>(null) }
    val proState = remember { FilesProState() }
    var openingPluginPanel by remember { mutableStateOf<Pair<String, ChatArtifact>?>(null) }
    var safProgress by remember { mutableStateOf<String?>(null) }

    val activeSafTree = remember(activeScope, path, safTrees) {
        if (activeScope == FileScope.ANDROID_STORAGE && path.startsWith("saf://")) {
            val id = path.removePrefix("saf://").substringBefore('/')
            safTrees.firstOrNull { it.id == id }
        } else null
    }
    val linkedWorkspaceSafTree = remember(activeScope, path, safTrees) {
        if (activeScope == FileScope.LINUX_WORKSPACE) fm.findSafTreeForWorkspacePath(path) else null
    }

    var confirmDetach by remember { mutableStateOf<MountedSafTree?>(null) }
    fun changeWorkspace(progress: String, action: suspend () -> Unit) {
        if (safProgress != null) return
        safProgress = progress
        scope.launch {
            try {
                action()
                reload++
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                app.conversations.notify(failure.message ?: "工作区设置失败")
                reload++
            } finally { safProgress = null }
        }
    }
    val pickExternalTree = rememberExternalTreePicker(app) { tree ->
        fm.navigate(FileScope.ANDROID_STORAGE, "saf://${tree.id}")
        reload++
    }
    val directAction = activeSafTree?.let { tree ->
        rememberSafWorkspaceAction(app, tree, path, reload, runtime, safProgress != null, pickExternalTree) { selected, newMount ->
            changeWorkspace(if (newMount) "正在连接工作区…" else "正在打开工作区…") {
                onUseDirectory(app.useExternalWorkspace(selected, allowNewMount = newMount))
            }
        }
    }
    fun detach(tree: MountedSafTree) {
        if (tree.directDocuments.isNotEmpty()) confirmDetach = tree
        else changeWorkspace("正在卸载目录…") { app.removeExternalTree(tree) }
    }
    confirmDetach?.let { tree ->
        GaliaisConfirmDialog(
            title = "卸载外部工作区？",
            message = if (runtime.idle) "将移除「${tree.displayName}」的关联项目和信任记录，保留原文件。"
                else "将移除「${tree.displayName}」的关联项目和信任记录，保留原文件。运行环境将重启，请先保存终端工作。",
            confirmText = "卸载",
            onConfirm = { confirmDetach = null; changeWorkspace("正在卸载目录…") { app.removeExternalTree(tree) } },
            onDismiss = { confirmDetach = null },
        )
    }

    fun runSyncSafToWorkspace(tree: MountedSafTree, navigateToMirror: Boolean = true) {
        changeWorkspace("正在同步副本…") {
            val res = fm.syncSafTreeToWorkspace(tree.id)
            app.conversations.notify("已更新「${tree.displayName}」副本，共 ${res.copiedFiles} 项，跳过 ${res.skippedFiles} 项")
            if (navigateToMirror) fm.navigate(FileScope.LINUX_WORKSPACE, res.mirrorPath)
        }
    }

    var confirmWriteBack by remember { mutableStateOf<MountedSafTree?>(null) }
    fun runPushWorkspaceToSaf(tree: MountedSafTree) {
        if (safProgress == null) confirmWriteBack = tree
    }
    confirmWriteBack?.let { tree ->
        GaliaisConfirmDialog(
            title = "写回「${tree.displayName}」？",
            message = "将把整个副本的改动写入原目录，可能覆盖同名文件。此操作无法撤销。",
            confirmText = "确认写回",
            danger = true,
            onConfirm = {
                confirmWriteBack = null
                changeWorkspace("正在写回原目录…") {
                    val res = fm.pushWorkspaceToSafTree(tree.id)
                    app.conversations.notify("已写回「${tree.displayName}」，共 ${res.copiedFiles} 项，跳过 ${res.skippedFiles} 项")
                }
            },
            onDismiss = { confirmWriteBack = null },
        )
    }

    // SAF 启动器
    val uploadFilesLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching { fm.importExternalUris(uris, activeScope, path, extractZip = false) }
                .onSuccess { app.conversations.notify(it); reload++ }
                .onFailure { error = "上传失败：${it.message}" }
        }
    }
    val uploadZipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching { fm.importExternalUris(listOf(uri), activeScope, path, extractZip = true) }
                .onSuccess { app.conversations.notify(it); reload++ }
                .onFailure { error = "ZIP 导入失败：${it.message}" }
        }
    }
    val uploadFolderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching { fm.importExternalFolderTree(treeUri, activeScope, path) }
                .onSuccess { app.conversations.notify(it); reload++ }
                .onFailure { error = "文件夹上传失败：${it.message}" }
        }
    }
    fun launchSafSafely(label: String, action: () -> Unit) {
        runCatching(action).onFailure { e ->
            app.conversations.notify("无法打开系统$label：${e.message ?: "未找到系统文件选择器"}")
        }
    }

    val saveAsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val target = pendingSaveAsRef
        pendingSaveAsRef = null
        if (uri == null || target == null) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching { fm.exportSingleFileToUri(target, uri) }
                .onSuccess { app.conversations.notify("已另存为：${target.name}") }
                .onFailure { app.conversations.notify("另存为失败：${it.message}") }
        }
    }
    val exportZipLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val refs = pendingZipExportRefs
        pendingZipExportRefs = null
        if (uri == null || refs.isNullOrEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            runCatching { fm.compressToZipUri(refs, uri, excludeBuildDirs = refs.size == 1 && refs.first().path == path) }
                .onSuccess { cnt -> app.conversations.notify("已打包导出 $cnt 个文件为 ZIP") }
                .onFailure { app.conversations.notify("导出 ZIP 失败：${it.message}") }
        }
    }

    LaunchedEffect(Unit) { app.runtime.probeRoot() }
    LaunchedEffect(requestedPath) {
        val target = requestedPath ?: return@LaunchedEffect
        val scope = projectBrowserScope(target, fm.mountedSafTrees.value)
        if (scope != null) {
            revealedFile = null
            pendingRevealScroll = null
            searching = false
            fm.navigate(scope, target)
        } else {
            app.conversations.notify("目录已失效，请重新选择")
        }
        onConsumeRequestedPath()
    }

    LaunchedEffect(requestedFile) {
        val request = requestedFile ?: return@LaunchedEffect
        try {
            val node = fm.stat(request.ref)
            searching = false
            searchQuery = ""
            selectedPaths = emptySet()
            mediaFilter = MediaFilter.ALL
            editorTarget = null
            viewerTarget = null
            if (node.name.startsWith('.')) fm.setShowHidden(true)
            if (node.isDirectory) {
                revealedFile = null
                pendingRevealScroll = null
                fm.navigate(node.scope, node.path)
            } else {
                revealedFile = request.copy(ref = node.ref)
                pendingRevealScroll = node.ref
                fm.navigate(node.scope, node.ref.parentPath)
            }
            reload++
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            app.conversations.notify("无法定位文件：${failure.message ?: request.ref.path}")
        }
        onConsumeRequestedFile()
    }

    // The visible layer owns the previous rows. Only publish a result after the read succeeds.
    LaunchedEffect(directory, sortField, sortAsc, showHidden, reload, hasRoot) {
        loading = true
        error = null
        val nodes = try {
            fm.list(activeScope, path)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ensureActive()
            error = failure.message ?: "读取目录失败"
            entries = emptyList()
            selectedPaths = emptySet()
            loadedDirectory = null
            mountInfo = null
            gitStatuses = emptyMap()
            loading = false
            return@LaunchedEffect
        }
        ensureActive()
        if (loadedDirectory != directory) gitStatuses = emptyMap()
        entries = nodes
        loadedDirectory = directory
        loading = false
        val mount = if (activeScope.isRootElevated) {
            try {
                fm.queryMountInfo(activeScope, path)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
        } else null
        ensureActive()
        mountInfo = mount
        val statuses: Map<String, String> = if (runtime.ready && activeScope in setOf(FileScope.LINUX_WORKSPACE, FileScope.LINUX_ROOT)) {
            try {
                val res = legacyFiles.exec(listOf("git", "-c", "core.quotepath=false", "status", "--porcelain", "-uall"), path, timeoutMs = 4_000)
                if (res.exitCode != 0) emptyMap()
                else buildMap {
                    res.stdout.lineSequence().forEach { line ->
                        if (line.length >= 4) {
                            val code = line.substring(0, 2).trim().take(1)
                            val rel = line.substring(3).trim().removeSurrounding("\"").substringBefore('/')
                            if (rel.isNotBlank() && code.isNotBlank()) put(rel, code)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                emptyMap()
            }
        } else emptyMap()
        ensureActive()
        gitStatuses = statuses
    }

    // 双模搜索防抖
    LaunchedEffect(searchRequest) {
        if (searchRequest == null) return@LaunchedEffect
        if (searchRegexError != null) {
            searchError = searchRegexError
            return@LaunchedEffect
        }
        delay(220)
        try {
            val results = fm.search(activeScope, path, searchRequest.query, contentSearch = searchRequest.content, useRegex = searchRequest.regex)
            ensureActive()
            searchResults = results
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            ensureActive()
            searchError = failure.message?.takeIf { it.isNotBlank() } ?: "搜索失败，请重试"
        }
    }

    fun openNodeSmart(node: FileNode) {
        if (node.isDirectory) {
            fm.navigate(node.scope, node.path)
            return
        }
        if (node.isSpecialFile) {
            app.conversations.notify("特殊设备或管道文件无法直接打开：${node.name}")
            return
        }
        fm.recordRecent(node.ref)
        val requestedLine = revealedFile?.takeIf { it.ref == node.ref }?.line
        val quickCat = TextCodec.classifyFile(node.name, ByteArray(0))
        if (quickCat != ViewerCategory.TEXT_CODE) {
            viewerTarget = node.ref
            return
        }
        // 无扩展名或未知后缀文件：先仅读 8KB 文件头执行魔数/二进制守卫，避免将 ELF/SQLite/压缩包强解码为文本
        val hasKnownTextExt = SyntaxHighlight.languageFromPath(node.name) != null || node.extension in setOf("txt", "log", "md", "markdown", "csv", "tsv")
        if (hasKnownTextExt || node.size == 0L) {
            editorTarget = node.ref to requestedLine
            return
        }
        scope.launch {
            val header = runCatching { fm.readHeaderBytes(node.ref, 8192) }.getOrDefault(ByteArray(0))
            val resolved = TextCodec.classifyFile(node.name, header)
            if (resolved == ViewerCategory.TEXT_CODE) editorTarget = node.ref to requestedLine else viewerTarget = node.ref
        }
    }

    val pageActive = LocalPageAnimationsActive.current
    BackHandler(enabled = pageActive && (selectionMode || searching)) {
        if (selectionMode) selectedPaths = emptySet()
        else { searching = false; searchQuery = "" }
    }
    var previewEntries by remember(activeTab, sortField, sortAsc, showHidden, hasRoot) {
        mutableStateOf<List<FileNode>?>(null)
    }
    val preview = rememberBackPreview(activeTab, pageActive && !selectionMode && !searching && backTarget != null) {
        if (fm.activeTab == activeTab && backTarget != null && fm.goBack()) {
            // Hand off the preview while the normal load refreshes the directory and its metadata.
            previewEntries?.let {
                entries = it
                loadedDirectory = backTarget
                gitStatuses = emptyMap()
            }
        }
    }
    LaunchedEffect(preview, backTarget, sortField, sortAsc, showHidden, hasRoot) {
        previewEntries = null
        if (preview == null || backTarget == null) return@LaunchedEffect
        try {
            previewEntries = fm.list(backTarget.scope, backTarget.path)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // An unavailable folder still has a path. Report access errors only after navigation.
        }
    }

    val ready = loadedDirectory == directory
    val visibleEntries = remember(ready, entries, mediaFilter, gitStatuses) {
        if (!ready) return@remember emptyList()
        val filtered = if (mediaFilter == MediaFilter.ALL) entries
        else entries.filter { TextCodec.matchesMediaFilter(it, mediaFilter) }
        if (gitStatuses.isEmpty()) filtered else filtered.map { node ->
            gitStatuses[node.name]?.let { node.copy(gitStatus = it) } ?: node
        }
    }

    Box(modifier.fillMaxSize()) {
        SolWorkspaceFrame(Modifier.fillMaxSize(), header = {
            // ── 第 1 层：极简对齐页头（统一 56/64dp，与会话/SSH 页视觉节奏完全一致） ──
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(start = if (selectionMode || backTarget != null) 6.dp else 16.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (selectionMode) {
                    IconButton(onClick = { selectedPaths = emptySet() }, modifier = Modifier.size(38.dp)) {
                        SolIcon(GaliaisIcons.Close, contentDescription = "退出多选", tint = G.ink, modifier = Modifier.size(18.dp))
                    }
                    Text("已选 ${selectedPaths.size} 项", style = SolTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = G.ink, modifier = Modifier.weight(1f))
                    CompactActionButton(text = "全选", tonal = true, onClick = { selectedPaths = visibleEntries.map { it.path }.toSet() })
                    Spacer(Modifier.size(4.dp))
                    CompactActionButton(text = "反选", onClick = {
                        val all = visibleEntries.map { it.path }.toSet()
                        selectedPaths = all - selectedPaths
                    })
                    Spacer(Modifier.size(6.dp))
                } else {
                    if (backTarget != null) {
                        IconButton(
                            onClick = { fm.goBack() },
                            modifier = Modifier.size(38.dp),
                        ) {
                            SolIcon(GaliaisIcons.ArrowBack, contentDescription = "返回上级", tint = G.ink, modifier = Modifier.size(19.dp))
                        }
                    }
                    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("文件", style = SolTheme.typography.titleLarge, fontWeight = FontWeight.Bold, color = G.ink)
                        if (visibleEntries.isNotEmpty()) {
                            Text("${visibleEntries.size} 项", style = SolTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.padding(bottom = 2.dp))
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = { searching = !searching; if (!searching) searchQuery = "" }, modifier = Modifier.size(38.dp)) {
                        SolIcon(if (searching) GaliaisIcons.Close else GaliaisIcons.Search, contentDescription = if (searching) "关闭搜索" else "搜索文件", tint = if (searching) G.accent else G.inkMuted, modifier = Modifier.size(19.dp))
                    }
                    TabCounterButton(count = tabs.size, onClick = { showTabSheet = true })
                    IconButton(onClick = { showBookmarksSheet = true }, modifier = Modifier.size(38.dp)) {
                        SolIcon(GaliaisIcons.Bookmark, contentDescription = "书签与回收站", tint = G.inkMuted, modifier = Modifier.size(19.dp))
                    }
                    Box {
                        IconButton(onClick = { proState.showHeaderMore = true }, modifier = Modifier.size(38.dp)) {
                            SolIcon(GaliaisIcons.MoreHoriz, contentDescription = "更多工具", tint = G.inkMuted, modifier = Modifier.size(19.dp))
                        }
                        GaliaisDropdownMenu(expanded = proState.showHeaderMore, onDismissRequest = { proState.showHeaderMore = false }) {
                            FilesHeaderMoreMenuContent(
                                showHidden = showHidden,
                                runtimeReady = runtime.ready,
                                directory = directory,
                                tabsCount = tabs.size,
                                proState = proState,
                                onReload = { reload++ },
                                onToggleHidden = { fm.setShowHidden(!showHidden) },
                                onOpenSecondTab = { fm.openTab(activeScope, path) },
                                onMountSaf = pickExternalTree,
                                onOpenTerminal = { onOpenTerminal(path) { reload++ } },
                                onOpenSsh = onOpenSsh,
                            )
                        }
                    }
                }
            }
            HeaderProgressSlot(loading || searchBusy || safProgress != null)

            // ── 第 2 层：统一四域分段条（单标签时不占额外行） ──────────────────
            Spacer(Modifier.height(4.dp))
            ScopeSegmentedHeader(
                tabs = tabs,
                activeTabId = activeTabId,
                activeScope = activeScope,
                safTrees = safTrees,
                onSwitchScope = { sc ->
                    if (sc == FileScope.HOST_ROOT && !hasRoot) {
                        app.runtime.probeRoot()
                        app.conversations.notify("正在检查 Root 权限")
                    }
                    fm.switchScope(sc)
                },
                onSelectTab = fm::selectTab,
                onOpenNewTab = { fm.openTab(activeScope, path) },
                onCloseTab = fm::closeTab,
            )

            // ── 传输进度与上下文提示（全部按需显现，常态 0dp 零负担） ──────────
            TransferDock(jobs = transfers, onCancel = fm::cancelTransfer, onDismiss = fm::dismissTransfer)
            FilesDualPaneDock(
                app = app,
                proState = proState,
                tabs = tabs,
                activeTabId = activeTabId,
                activeScope = activeScope,
                path = path,
                selectedPaths = selectedPaths,
                visibleEntries = visibleEntries,
                reloadKey = reload,
                onClearSelection = { selectedPaths = emptySet() },
                onReload = { reload++ },
            )

            if (pendingSharedUris.isNotEmpty()) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 3.dp),
                    shape = D.shape(10.dp),
                    color = G.successTint,
                    border = BorderStroke(0.75.dp, G.success.copy(alpha = 0.5f)),
                ) {
                    Row(Modifier.padding(horizontal = 10.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("收到 ${pendingSharedUris.size} 个分享文件，保存到此处？", style = SolTheme.typography.labelSmall, color = G.ink, modifier = Modifier.weight(1f))
                        TagPill("保存", fg = G.onSuccess, bg = G.success, onClick = {
                            val uris = fm.consumeSharedUris()
                            scope.launch {
                                runCatching { fm.importExternalUris(uris, activeScope, path) }
                                    .onSuccess { app.conversations.notify(it); reload++ }
                                    .onFailure { app.conversations.notify("保存分享失败：${it.message}") }
                            }
                        })
                        CompactActionButton(text = "忽略", onClick = { fm.consumeSharedUris() })
                    }
                }
            }
        }) {
            val searchPanel: @Composable ColumnScope.() -> Unit = {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SearchBar(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = if (searchContentMode) "在当前目录全文 Grep 搜索代码/正文…" else "按文件名递归搜索当前目录…",
                    )
                    SolActionStrip(spacing = 8.dp) {
                        SelectableChip("文件名", selected = !searchContentMode, onClick = { searchContentMode = false })
                        SelectableChip("全文 Grep", selected = searchContentMode, onClick = { searchContentMode = true })
                        SelectableChip("正则 .*", selected = searchRegex, onClick = { searchRegex = !searchRegex })
                    }
                    searchError?.let { message ->
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            shape = D.shape(10.dp),
                            color = G.dangerTint,
                            border = BorderStroke(0.75.dp, G.danger.copy(alpha = 0.45f)),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(message, style = SolTheme.typography.bodySmall, color = G.danger)
                                    if (searchRegexError != null) {
                                        Text("请修改表达式，或关闭「正则 .*」后搜索。", style = SolTheme.typography.labelSmall, color = G.danger)
                                    }
                                }
                                if (searchRegexError == null) {
                                    CompactActionButton(text = "重试", danger = true, onClick = { searchRetry++ })
                                }
                            }
                        }
                    }
                    if (searchQuery.isNotBlank() && !searchBusy && searchError == null && !searchResults.isNullOrEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                "找到 ${searchResults.orEmpty().size} 处匹配",
                                style = SolTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                color = G.inkMuted,
                                maxLines = 1,
                            )
                            Text(
                                "· ${safTrees.externalDisplayPath(path) ?: path.replaceFirst("/home/agent", "~")}",
                                style = SolTextRole.CodeCaption.style(),
                                color = G.inkSubtle,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
                val floatingNavBottom = LocalFloatingNavBottomInset.current
                if (searchRequest != null && searchError == null) {
                    DirectoryPageLayers(
                        requested = searchRequest,
                        rows = searchResults,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        animateSize = false,
                        retainWhileLoading = { it.directory == directory },
                        isBack = { false },
                    ) { page, hits, _ ->
                        if (hits == null) return@DirectoryPageLayers
                        val searchListState = rememberLazyListState()
                        LazyColumn(
                            state = searchListState,
                            modifier = Modifier.fillMaxSize().solLazyListEdgeFade(searchListState),
                            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 4.dp, bottom = 24.dp + floatingNavBottom),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (hits.isEmpty()) {
                                item {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp),
                                        shape = D.shape(12.dp),
                                        color = G.surface,
                                        border = BorderStroke(0.75.dp, G.border),
                                    ) {
                                        Column(
                                            Modifier.padding(horizontal = 20.dp, vertical = 24.dp),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            SolIcon(GaliaisIcons.Search, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(28.dp))
                                            Text("未找到与「${page.query}」匹配的结果", style = SolTheme.typography.bodyMedium, color = G.ink, textAlign = TextAlign.Center)
                                            Text("试试更短的关键词，或切换文件名 / 全文搜索。", style = SolTheme.typography.bodySmall, color = G.inkMuted, textAlign = TextAlign.Center)
                                            CompactActionButton(text = "清空搜索", ghost = true, onClick = { searchQuery = "" })
                                        }
                                    }
                                }
                            }
                            itemsIndexed(hits, key = { idx, h -> "${h.path}:${h.lineNumber}:$idx" }, contentType = { _, _ -> "search-hit" }) { _, hit ->
                                val hitRef = FileRef(hit.scope, hit.path)
                                CrispCard(
                                    padding = PaddingValues(horizontal = 12.dp, vertical = 9.dp),
                                    onClick = {
                                        if (hit.isDirectory) {
                                            searching = false; searchQuery = ""
                                            fm.navigate(hit.scope, hit.path)
                                        } else if (hit.lineNumber != null) {
                                            editorTarget = hitRef to hit.lineNumber
                                        } else {
                                            openNodeSmart(FileNode(hit.scope, hit.path, hit.name, isDirectory = false, size = hit.size))
                                        }
                                    },
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text(hit.name, style = SolTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                        hit.lineNumber?.let { TagPill("L$it", fg = G.accent, bg = G.accentContainer) }
                                    }
                                    Text(hit.path, style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    hit.previewLine?.let { Text(it, style = SolTextRole.CodeCaption.style(), color = G.ink, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                                }
                            }
                        }
                    }
                }
            }
            val browserPanel: @Composable ColumnScope.() -> Unit = browser@{
                // ── 第 2.5 层：一体化路径面包屑 + 筛选/视图工具栏 ──────────────
                PathAndUtilityBar(
                    path = path,
                    viewMode = viewMode,
                    filterActive = mediaFilter != MediaFilter.ALL,
                    filterExpanded = showFilterTray,
                    safTrees = safTrees,
                    onNavigate = { fm.navigate(activeScope, it) },
                    onManualPath = { proState.showManualPath = true },
                    onToggleFilterTray = { showFilterTray = !showFilterTray },
                    onCycleViewMode = {
                        val next = when (viewMode) {
                            ViewMode.DETAILED -> ViewMode.COMPACT
                            ViewMode.COMPACT -> ViewMode.GRID
                            ViewMode.GRID -> ViewMode.DETAILED
                        }
                        fm.setViewMode(next)
                    },
                )

                FilterAndSortTray(
                    visible = showFilterTray,
                    mediaFilter = mediaFilter,
                    sortField = sortField,
                    sortAsc = sortAsc,
                    showHidden = showHidden,
                    onSelectFilter = { mediaFilter = it },
                    onSelectSort = { fm.setSort(it) },
                    onToggleHidden = { fm.setShowHidden(!showHidden) },
                )
                AnimatedExpandable(!showFilterTray && mediaFilter != MediaFilter.ALL) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CompactActionButton(text = "清除" + mediaFilter.label + "筛选", icon = GaliaisIcons.Close, tonal = true, onClick = { mediaFilter = MediaFilter.ALL })
                    }
                }

                if (activeScope.isRootElevated) {
                    CompactRootStatusBar(
                        scope = activeScope,
                        mountInfo = mountInfo,
                        writeUnlocked = rootWriteUnlocked,
                        backupOnEdit = backupOnRootEdit,
                        onToggleUnlock = { fm.setRootWriteUnlocked(!rootWriteUnlocked) },
                        onToggleBackup = { fm.setBackupOnRootEdit(!backupOnRootEdit) },
                    )
                }

                if (activeScope == FileScope.ANDROID_STORAGE && safTrees.isNotEmpty()) {
                    SafMountStrip(
                        safTrees = safTrees,
                        currentPath = path,
                        directAction = directAction,
                        onSelectInternalStorage = {
                            fm.navigate(FileScope.ANDROID_STORAGE, Environment.getExternalStorageDirectory().absolutePath)
                        },
                        onSelectTree = { tree ->
                            fm.navigate(FileScope.ANDROID_STORAGE, "saf://${tree.id}")
                        },
                        onSyncToWorkspace = { tree -> runSyncSafToWorkspace(tree, navigateToMirror = true) },
                        onOpenMirror = { tree ->
                            tree.workspaceMirrorPath?.let { fm.navigate(FileScope.LINUX_WORKSPACE, it) }
                        },
                        onPushToSaf = { tree -> runPushWorkspaceToSaf(tree) },
                        onOpenInNewTab = { tree -> fm.openTab(FileScope.ANDROID_STORAGE, "saf://${tree.id}") },
                        onUnmount = ::detach,
                        onMountNew = pickExternalTree,
                    )
                }

                if (activeSafTree != null && directAction != null) {
                    val tree = activeSafTree
                    SafActiveBridgeBar(
                        tree = tree,
                        atRoot = path == "saf://${tree.id}",
                        progress = safProgress,
                        directAction = directAction,
                        onSyncToWorkspace = { runSyncSafToWorkspace(tree, navigateToMirror = true) },
                        onOpenMirror = {
                            tree.workspaceMirrorPath?.let { fm.navigate(FileScope.LINUX_WORKSPACE, it) }
                        },
                        onPushToSaf = { runPushWorkspaceToSaf(tree) },
                    )
                }

                linkedWorkspaceSafTree?.let { tree ->
                    SafWorkspaceMirrorBar(
                        tree = tree,
                        busy = safProgress != null,
                        onPullFromSaf = { runSyncSafToWorkspace(tree, navigateToMirror = false) },
                        onPushToSaf = { runPushWorkspaceToSaf(tree) },
                        onOpenExternal = { fm.navigate(FileScope.ANDROID_STORAGE, "saf://${tree.id}") },
                    )
                }

                if (activeScope == FileScope.ANDROID_STORAGE && !hasRoot && !path.startsWith("saf://") &&
                    !LocalFsHelper.hasAllFilesAccess(context) && !fm.isAppStorageDirectory(path)
                ) {
                    SolCallout(
                        title = "访问外部存储需要授权",
                        body = if (safTrees.isNotEmpty()) "已挂载 ${safTrees.size} 个外部目录可在上方切换；访问完整内部存储需授予所有文件权限"
                        else "授予所有文件权限或挂载 SAF 目录即可免 Root 读写",
                        tone = SolTone.Accent,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 3.dp),
                        actions = {
                            CompactActionButton(text = "去授权", primary = true, onClick = { ExternalStorageBridge.openAllFilesPermissionSettings(context) })
                            CompactActionButton(text = "挂载外部目录", tonal = true, onClick = pickExternalTree)
                        },
                    )
                }

                if (activeScope == FileScope.LINUX_WORKSPACE && !runtime.ready && entries.isEmpty() && !loading && error != null) {
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 3.dp),
                        shape = D.shape(10.dp),
                        color = G.surfaceSubtle,
                        border = BorderStroke(0.75.dp, G.border),
                    ) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("启动运行环境后可访问 Linux 工作区", style = SolTheme.typography.labelSmall, color = G.inkMuted, modifier = Modifier.weight(1f))
                            CompactActionButton(text = "启动环境", primary = true, onClick = { app.runtime.start() })
                        }
                    }
                }

                PluginSlotActionBar(
                    app = app,
                    slotName = "files.toolbar",
                    cwd = path,
                    scrollable = true,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp),
                    onOpenSurface = { pid, sid -> openingPluginSurface = pid to sid },
                    onOpenPanel = { pid, art -> openingPluginPanel = pid to art },
                )
                PluginSlotBannerColumn(
                    app = app,
                    slotName = "files.banner",
                    cwd = path,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 3.dp),
                    onOpenSurface = { pid, sid -> openingPluginSurface = pid to sid },
                    onOpenPanel = { pid, art -> openingPluginPanel = pid to art },
                )

                error?.let { msg ->
                    Surface(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
                        shape = D.shape(10.dp),
                        color = G.dangerTint,
                        border = BorderStroke(0.75.dp, G.danger.copy(alpha = 0.45f)),
                    ) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(msg, style = SolTheme.typography.bodySmall, color = G.danger, modifier = Modifier.weight(1f))
                            TagPill("重试", fg = G.onAccent, bg = G.danger, onClick = { app.runtime.probeRoot(); reload++ })
                        }
                    }
                }

                if (!ready && error != null) return@browser
                val floatingNavBottom = LocalFloatingNavBottomInset.current
                val tabIndex = tabs.indexOfFirst { it.id == activeTabId }.coerceAtLeast(0)
                val requested = BrowserPage(activeTab.id, directory, viewMode, mediaFilter)
                val previewRows = remember(previewEntries, mediaFilter) {
                    if (mediaFilter == MediaFilter.ALL) previewEntries else previewEntries?.filter { TextCodec.matchesMediaFilter(it, mediaFilter) }
                }
                DirectoryPageLayers(
                    requested = requested,
                    rows = visibleEntries.takeIf { ready },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    index = tabIndex * FileScope.entries.size + activeScope.ordinal,
                    previous = backTarget?.let { requested.copy(directory = it) },
                    preview = preview,
                    previewRows = previewRows,
                    animateSize = false,
                    retainWhileLoading = { old ->
                        (!old.directory.scope.isRootElevated || hasRoot) &&
                            (!old.directory.path.startsWith("saf://") || safTrees.any { it.id == old.directory.path.removePrefix("saf://").substringBefore('/') })
                    },
                    isBack = { old ->
                        val from = old.directory
                        old.tabId == requested.tabId && when {
                            from == directory -> if (old.mode != viewMode) viewMode < old.mode else mediaFilter < old.filter
                            activeTab.forwardStack.lastOrNull() == "${from.scope.id}|${from.path}" -> true
                            from.scope != directory.scope -> false
                            else -> from.parentPath == path || from.path.startsWith(path.trimEnd('/') + "/")
                        }
                    },
                ) { page, rows, interactive ->
                    if (rows == null) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(page.directory.path, style = SolTextRole.CodeCaption.style(), color = G.inkMuted,
                                maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                        return@DirectoryPageLayers
                    }
                    if (rows.isEmpty()) {
                        Column(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 56.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            SolIcon(GaliaisIcons.Folder, contentDescription = null, tint = G.inkSubtle, modifier = Modifier.size(34.dp))
                            Text(if (page.filter == MediaFilter.ALL) "当前目录为空" else "该分类下暂无文件", style = SolTheme.typography.bodyMedium, color = G.inkMuted)
                            Text("点击右下角 + 可新建文件、目录或从外部上传", style = SolTheme.typography.labelSmall, color = G.inkSubtle)
                        }
                        return@DirectoryPageLayers
                    }
                    val anchor = remember { scrollPositions[page] }
                    if (page.mode == ViewMode.GRID) {
                        val gridState = rememberLazyGridState(anchor?.first ?: 0, anchor?.second ?: 0)
                        DisposableEffect(gridState) {
                            onDispose { scrollPositions[page] = gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset }
                        }
                        LaunchedEffect(interactive, pendingRevealScroll, loadedDirectory, rows) {
                            if (!interactive) return@LaunchedEffect
                            val target = pendingRevealScroll ?: return@LaunchedEffect
                            if (loadedDirectory != FileRef(target.scope, target.parentPath)) return@LaunchedEffect
                            val index = rows.indexOfFirst { it.ref == target }
                            if (index >= 0) {
                                gridState.scrollToItem(index)
                                pendingRevealScroll = null
                            }
                        }
                        LazyVerticalGrid(
                            state = gridState,
                            columns = GridCells.Fixed(3),
                            modifier = Modifier.fillMaxSize().solLazyGridEdgeFade(gridState),
                            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 96.dp + floatingNavBottom),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(rows, key = { it.path }, contentType = { if (it.isDirectory) "grid-dir" else "grid-file" }) { node ->
                                val sel = node.path in selectedPaths
                                MediaGridTile(
                                    app = app,
                                    node = node,
                                    selectionMode = selectionMode,
                                    selected = sel,
                                    highlighted = revealedFile?.ref == node.ref,
                                    onClick = {
                                        if (selectionMode) selectedPaths = if (sel) selectedPaths - node.path else selectedPaths + node.path
                                        else openNodeSmart(node)
                                    },
                                    onLongClick = { selectedPaths = if (sel) selectedPaths - node.path else selectedPaths + node.path },
                                    onOpenActions = { actionSheetNode = node },
                                )
                            }
                        }
                    } else {
                        val listState = rememberLazyListState(anchor?.first ?: 0, anchor?.second ?: 0)
                        DisposableEffect(listState) {
                            onDispose { scrollPositions[page] = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset }
                        }
                        val (dirEntries, fileEntries) = remember(rows) { rows.partition { it.isDirectory } }
                        LaunchedEffect(interactive, pendingRevealScroll, loadedDirectory, dirEntries, fileEntries) {
                            if (!interactive) return@LaunchedEffect
                            val target = pendingRevealScroll ?: return@LaunchedEffect
                            if (loadedDirectory != FileRef(target.scope, target.parentPath)) return@LaunchedEffect
                            val index = fileRevealListIndex(dirEntries, fileEntries, target.path)
                            if (index >= 0) {
                                listState.scrollToItem(index)
                                pendingRevealScroll = null
                            }
                        }
                        val showSectionHeaders = dirEntries.isNotEmpty() && fileEntries.isNotEmpty()
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize().solLazyListEdgeFade(listState),
                            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 6.dp, bottom = 96.dp + floatingNavBottom),
                        ) {
                            if (showSectionHeaders) {
                                item(key = "sec_dirs", contentType = "section") { SectionLabel("文件夹 · ${dirEntries.size}") }
                            }
                            itemsIndexed(dirEntries, key = { _, n -> "d:${n.path}" }, contentType = { _, _ -> "dir-row" }) { idx, node ->
                                GroupedFileItemWrapper(
                                    isFirst = idx == 0,
                                    isLast = idx == dirEntries.lastIndex,
                                    showDividerBelow = idx < dirEntries.lastIndex,
                                    compact = page.mode == ViewMode.COMPACT,
                                ) {
                                    val sel = node.path in selectedPaths
                                    // 目录大小走增量索引：命中即秒显，未命中后台统计后刷新本行。
                                    var dirSize by remember(node.path) { mutableStateOf(app.fileManager.folderSize(node.ref)) }
                                    LaunchedEffect(node.path) {
                                        if (dirSize == null) dirSize = app.fileManager.refreshFolderSize(node.ref)
                                    }
                                    FileListRow(
                                        node = node,
                                        viewMode = page.mode,
                                        selectionMode = selectionMode,
                                        selected = sel,
                                        highlighted = revealedFile?.ref == node.ref,
                                        folderSize = dirSize,
                                        onClick = { openNodeSmart(node) },
                                        onLongClick = { selectedPaths = if (sel) selectedPaths - node.path else selectedPaths + node.path },
                                        onOpenActions = { actionSheetNode = node },
                                    )
                                }
                            }
                            if (showSectionHeaders) {
                                item(key = "sec_files", contentType = "section") { SectionLabel("文件 · ${fileEntries.size}", modifier = Modifier.padding(top = 6.dp)) }
                            }
                            itemsIndexed(fileEntries, key = { _, n -> "f:${n.path}" }, contentType = { _, _ -> "file-row" }) { idx, node ->
                                GroupedFileItemWrapper(
                                    isFirst = idx == 0,
                                    isLast = idx == fileEntries.lastIndex,
                                    showDividerBelow = idx < fileEntries.lastIndex,
                                    compact = page.mode == ViewMode.COMPACT,
                                ) {
                                    val sel = node.path in selectedPaths
                                    FileListRow(
                                        node = node,
                                        viewMode = page.mode,
                                        selectionMode = selectionMode,
                                        selected = sel,
                                        highlighted = revealedFile?.ref == node.ref,
                                        onClick = { openNodeSmart(node) },
                                        onLongClick = { selectedPaths = if (sel) selectedPaths - node.path else selectedPaths + node.path },
                                        onOpenActions = { actionSheetNode = node },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            AnimatedTabContent(searching, Modifier.weight(1f).fillMaxWidth(), animateSize = false, label = "fileSearch") { search ->
                Column(Modifier.fillMaxSize(), content = if (search) searchPanel else browserPanel)
            }
        }

        // ── 底部拇指黄金区：多选操作坞 OR 智能剪贴板粘贴条 + 悬浮 + FAB ──────
        if (selectionMode) {
            val chosenNodes = remember(selectedPaths, visibleEntries) {
                visibleEntries.filter { it.path in selectedPaths }
            }
            val chosenRefs = remember(chosenNodes) { chosenNodes.map { it.ref } }
            val canDiffSelected = chosenNodes.size == 2 && (chosenNodes.all { !it.isDirectory } || chosenNodes.all { it.isDirectory })
            MultiSelectActionBar(
                count = chosenRefs.size,
                canDiffTwo = canDiffSelected,
                onCopy = { fm.setClipboard(ClipboardMode.COPY, chosenRefs); selectedPaths = emptySet(); app.conversations.notify("已复制 ${chosenRefs.size} 项") },
                onCut = { fm.setClipboard(ClipboardMode.CUT, chosenRefs); selectedPaths = emptySet(); app.conversations.notify("已剪切 ${chosenRefs.size} 项") },
                onCompress = { proState.compressTargets = chosenRefs; selectedPaths = emptySet() },
                onBatchRename = { batchRenameTargets = chosenRefs; selectedPaths = emptySet() },
                onDiffTwo = {
                    selectedPaths = emptySet()
                    dispatchSelectedDiff(chosenNodes, proState) { proState.diffTargets = it }
                },
                onExportZip = {
                    pendingZipExportRefs = chosenRefs
                    selectedPaths = emptySet()
                    launchSafSafely("保存选择器") { exportZipLauncher.launch("${APP_NAME}_selection.zip") }
                },
                onDelete = { proState.deleteTargets = chosenRefs; selectedPaths = emptySet() },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = LocalFloatingNavBottomInset.current),
            )
        } else if (!searching) {
            Row(
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 14.dp + LocalFloatingNavBottomInset.current),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                clipboard?.let { cb ->
                    Surface(
                        shape = CircleShape,
                        color = G.success,
                        shadowElevation = 0.dp,
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val verb = if (cb.mode == ClipboardMode.CUT) "移动到此" else "粘贴到此"
                            Text(
                                "$verb · ${cb.items.size}",
                                style = SolTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = G.onAccent,
                                modifier = Modifier.clickable {
                                    scope.launch {
                                        runCatching { fm.pasteClipboard(activeScope, path) }
                                            .onSuccess { cnt -> app.conversations.notify("已粘贴 $cnt 项"); reload++ }
                                            .onFailure { app.conversations.notify("粘贴失败：${it.message}") }
                                    }
                                },
                            )
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .clip(CircleShape)
                                    .background(G.onAccent.copy(alpha = 0.2f))
                                    .clickable { fm.clearClipboard() },
                                contentAlignment = Alignment.Center,
                            ) {
                                SolIcon(GaliaisIcons.Close, contentDescription = "清空剪贴板", tint = G.onAccent, modifier = Modifier.size(13.dp))
                            }
                        }
                    }
                }
                Surface(
                    onClick = { showCreateSheet = true },
                    shape = D.fabShape,
                    color = G.accent,
                    shadowElevation = 0.dp,
                    modifier = Modifier.size(52.dp).semantics { contentDescription = "新建与上传" },
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        SolIcon(GaliaisIcons.Add, contentDescription = null, tint = G.onAccent, modifier = Modifier.size(22.dp))
                    }
                }
            }
        }
    }

    // ── 单文件操作抽屉 / 新建导入抽屉 / 多标签管理抽屉 ────────────────────────

    actionSheetNode?.let { node ->
        val isZip = !node.isDirectory && node.extension in setOf("zip", "jar", "apk", "aar")
        val isTextFile = !node.isDirectory && TextCodec.classifyFile(node.name, ByteArray(0)) == ViewerCategory.TEXT_CODE
        FileActionSheet(
            node = node,
            isTextFile = isTextFile,
            onPrimaryOpen = { openNodeSmart(node) },
            onOpenEditor = { editorTarget = node.ref to null },
            onExport = { exportTarget = node.ref },
            onCopy = { fm.setClipboard(ClipboardMode.COPY, listOf(node.ref)); app.conversations.notify("已复制：${node.name}") },
            onCut = { fm.setClipboard(ClipboardMode.CUT, listOf(node.ref)); app.conversations.notify("已剪切：${node.name}") },
            onDuplicate = {
                scope.launch {
                    runCatching { fm.duplicate(node.ref, parentDir = path) }
                        .onSuccess { app.conversations.notify("已创建副本：${it.name}"); reload++ }
                        .onFailure { app.conversations.notify("创建副本失败：${it.message}") }
                }
            },
            onRename = { proState.renamingNode = node },
            onCompress = { proState.compressTargets = listOf(node.ref) },
            onExtract = if (isZip) ({
                scope.launch {
                    val subName = node.name.substringBeforeLast('.', "").ifBlank { "${node.name}_extracted" }
                    runCatching {
                        val targetDirRef = fm.createDirectoryIn(activeScope, path, subName)
                        fm.extractArchive(node.ref, targetDirRef.scope, targetDirRef.path)
                    }
                        .onSuccess { cnt -> app.conversations.notify("已解压 $cnt 个文件到 $subName"); reload++ }
                        .onFailure { app.conversations.notify("解压失败：${it.message}") }
                }
            }) else null,
            onProperties = { propertiesNode = node },
            onQuickShare = if (!node.isDirectory && !fm.isSafPath(node.scope, node.path) && node.scope in setOf(FileScope.LINUX_WORKSPACE, FileScope.ANDROID_STORAGE)) ({
                scope.launch { triggerQuickShareFile(app, node.ref, proState) }
            }) else null,
            onReference = if (activeScope in setOf(FileScope.LINUX_WORKSPACE, FileScope.LINUX_ROOT)) ({
                onReferenceFile(path, node.name)
            }) else null,
            onStartMultiSelect = { selectedPaths = selectedPaths + node.path },
            onDelete = { proState.deleteTargets = listOf(node.ref) },
            onDismiss = { actionSheetNode = null },
        )
    }

    if (showCreateSheet) {
        val sheetDisplayPath = remember(path, safTrees) {
            if (path.startsWith("saf://")) buildPathBreadcrumbs(path, safTrees).joinToString(" / ") { it.first } else safTrees.externalDisplayPath(path) ?: path
        }
        CreateAndImportSheet(
            scope = activeScope,
            path = path,
            displayPath = sheetDisplayPath,
            runtimeReady = runtime.ready,
            onUploadMultiFiles = { launchSafSafely("文件选择器") { uploadFilesLauncher.launch(arrayOf("*/*")) } },
            onUploadFolderTree = { launchSafSafely("目录选择器") { uploadFolderLauncher.launch(null) } },
            onUploadZipExtract = { launchSafSafely("文件选择器") { uploadZipLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream", "*/*")) } },
            onMountSafTree = pickExternalTree,
            onCreateFile = { proState.creatingFile = true },
            onCreateDir = { proState.creatingDir = true },
            onCreateSymlink = if (!path.startsWith("saf://")) ({ proState.creatingSymlink = true }) else null,
            onBookmarkDir = {
                val label = if (path.startsWith("saf://")) {
                    val treeId = path.removePrefix("saf://").substringBefore('/')
                    safTrees.firstOrNull { it.id == treeId }?.displayName?.ifBlank { null } ?: FileRef(activeScope, path).name
                } else {
                    activeTab.displayTitle(safTrees)
                }
                fm.addBookmark(label, activeScope, path)
                app.conversations.notify("已收藏当前目录")
            },
            onExportDirZip = {
                pendingZipExportRefs = listOf(FileRef(activeScope, path))
                val dirName = if (path.startsWith("saf://")) {
                    val treeId = path.removePrefix("saf://").substringBefore('/')
                    ExternalStorageBridge.sanitizeFilename(
                        safTrees.firstOrNull { it.id == treeId }?.displayName?.ifBlank { null } ?: FileRef(activeScope, path).name,
                    )
                } else {
                    ExternalStorageBridge.sanitizeFilename(activeTab.displayTitle(safTrees))
                }
                launchSafSafely("保存选择器") { exportZipLauncher.launch("$dirName.zip") }
            },
            directAction = directAction,
            onSyncSafToWorkspace = activeSafTree?.let { tree -> { runSyncSafToWorkspace(tree, navigateToMirror = true) } },
            onOpenSafMirror = activeSafTree?.workspaceMirrorPath?.let { mirror -> { fm.navigate(FileScope.LINUX_WORKSPACE, mirror) } },
            onPushWorkspaceToSaf = (activeSafTree?.takeIf { !it.workspaceMirrorPath.isNullOrBlank() } ?: linkedWorkspaceSafTree)
                ?.let { tree -> { runPushWorkspaceToSaf(tree) } },
            onUnmountSaf = activeSafTree?.let { tree -> { detach(tree) } },
            onUseAsProject = if (activeScope in setOf(FileScope.LINUX_WORKSPACE, FileScope.LINUX_ROOT)) ({ onUseDirectory(path) }) else null,
            onOpenTerminal = if (activeScope in setOf(FileScope.LINUX_WORKSPACE, FileScope.LINUX_ROOT)) ({ onOpenTerminal(path) {} }) else null,
            onOpenGit = null,
            onOpenDiskUsage = null,
            onDismiss = { showCreateSheet = false },
        )
    }

    if (showTabSheet) {
        TabManagerSheet(
            tabs = tabs,
            activeTabId = activeTabId,
            safTrees = safTrees,
            onSelectTab = fm::selectTab,
            onCloseTab = fm::closeTab,
            onOpenNewTab = { fm.openTab(activeScope, path) },
            onDismiss = { showTabSheet = false },
        )
    }

    // ── 编辑器 / 查看器 / 属性 / 书签 / 磁盘分析 / 导出 / 插件浮层 ────────────

    editorTarget?.let { (ref, initLine) ->
        CodeEditorDialog(
            app = app,
            fileRef = ref,
            initialLine = initLine,
            onDismiss = { editorTarget = null },
            onSaved = { reload++ },
            onSendToAgent = if (ref.scope in setOf(FileScope.LINUX_WORKSPACE, FileScope.LINUX_ROOT)) ({ cwd, reference ->
                editorTarget = null
                onReferenceFile(cwd, reference)
            }) else null,
            onSaveExternal = { r -> exportTarget = r },
            onSwitchFile = { nextRef -> editorTarget = nextRef to null },
        )
    }

    viewerTarget?.let { ref ->
        val siblingImages = remember(ready, entries) {
            if (!ready) emptyList() else entries.mapNotNull {
                if (!it.isDirectory && it.extension in IMAGE_EXTENSIONS) it.ref else null
            }
        }
        UniversalFileViewerDialog(
            app = app,
            fileRef = ref,
            siblingImages = siblingImages.ifEmpty { listOf(ref) },
            onOpenInEditor = { r -> viewerTarget = null; editorTarget = r to null },
            onSaveExternal = { r -> exportTarget = r },
            onExtracted = { reload++ },
            onDismiss = { viewerTarget = null },
        )
    }

    propertiesNode?.let { node ->
        FilePropertiesSheet(
            app = app,
            node = node,
            onJumpToPath = { sc, targetPath -> fm.navigate(sc, targetPath) },
            onChanged = { reload++ },
            onDismiss = { propertiesNode = null },
        )
    }

    if (showBookmarksSheet) {
        FileBookmarksAndTrashSheet(
            app = app,
            onNavigate = { sc, targetPath -> fm.navigate(sc, targetPath) },
            onOpenRecentFile = { ref -> openNodeSmart(FileNode(ref.scope, ref.path, ref.name, isDirectory = false)) },
            onMountSafTree = pickExternalTree,
            onUnmount = ::detach,
            onRestored = { reload++ },
            onDismiss = { showBookmarksSheet = false },
        )
    }

    batchRenameTargets?.let { refs ->
        BatchRenameDialog(app = app, refs = refs, onDone = { reload++ }, onDismiss = { batchRenameTargets = null })
    }

    FilesProOverlayHost(
        app = app,
        state = proState,
        activeScope = activeScope,
        currentPath = path,
        legacyFiles = legacyFiles,
        onOpenEditor = { ref -> editorTarget = ref to null },
        onReload = { reload++ },
    )

    exportTarget?.let { ref ->
        ExportFileSheet(
            app = app,
            fileRef = ref,
            actionScope = scope,
            onSaveAsDocument = { r -> pendingSaveAsRef = r; launchSafSafely("保存选择器") { saveAsLauncher.launch(r.name) } },
            onDismiss = { exportTarget = null },
        )
    }

    PluginSlotOverlayHost(
        app = app,
        cwd = path,
        openingSurface = openingPluginSurface,
        openingPanel = openingPluginPanel,
        onOpenSurface = { openingPluginSurface = it },
        onOpenPanel = { openingPluginPanel = it },
    )
}

/** 懒加载分组卡片行容器：响应主题 cardStyle，呈现无双倍粗边框的一体化分组卡片与动态内缩极细分割线。 */
@Composable
private fun GroupedFileItemWrapper(
    isFirst: Boolean,
    isLast: Boolean,
    showDividerBelow: Boolean,
    compact: Boolean = false,
    content: @Composable () -> Unit,
) {
    val r = D.cardRadius
    val borderColor = G.border
    val borderWidth = D.borderWidth
    val showBorder = D.cardStyle !in setOf("filled", "elevated")
    val bgColor = when (D.cardStyle) {
        "filled" -> G.surfaceFilled
        "elevated" -> G.surfaceElevated
        else -> G.surface
    }
    val shape = RoundedCornerShape(
        topStart = if (isFirst) r else 0.dp,
        topEnd = if (isFirst) r else 0.dp,
        bottomStart = if (isLast) r else 0.dp,
        bottomEnd = if (isLast) r else 0.dp,
    )
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clipToBounds()
            .let { mod ->
                if (!showBorder) mod else mod.drawWithContent {
                    drawContent()
                    val strokePx = borderWidth.toPx()
                    val half = strokePx / 2f
                    val rPx = r.toPx()
                    val topExt = if (isFirst) 0f else rPx + strokePx
                    val botExt = if (isLast) 0f else rPx + strokePx
                    drawRoundRect(
                        color = borderColor,
                        topLeft = Offset(half, half - topExt),
                        size = Size(size.width - strokePx, size.height - strokePx + topExt + botExt),
                        cornerRadius = CornerRadius(rPx, rPx),
                        style = Stroke(width = strokePx),
                    )
                }
            },
        shape = shape,
        color = bgColor,
    ) {
        Column(Modifier.fillMaxWidth()) {
            content()
            if (showDividerBelow) {
                Hairline(Modifier.padding(start = if (compact) 52.dp else 58.dp, end = 12.dp))
            }
        }
    }
}

/** 识别可进入可视化画布预览的文件后缀（供文件页、编辑器与 Agent 文件预览共用）。 */
internal fun visualArtifactKindForFile(path: String): ArtifactKind? {
    val ext = path.substringAfterLast('/', path).substringAfterLast('.', "").lowercase()
    return when (ext) {
        "html", "htm" -> ArtifactKind.HTML
        "svg" -> ArtifactKind.SVG
        "mmd", "mermaid" -> ArtifactKind.MERMAID
        "tex", "latex" -> ArtifactKind.LATEX
        "md", "markdown" -> ArtifactKind.MARKDOWN
        else -> null
    }
}
