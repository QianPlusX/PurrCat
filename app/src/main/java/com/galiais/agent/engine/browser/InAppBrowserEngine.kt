package com.galiais.agent.engine.browser

import android.annotation.SuppressLint
import android.content.Context
import android.content.MutableContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.print.PrintAttributes
import android.print.PrintManager
import android.util.Base64
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ImageAttachment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * PurrCat 内置浏览器引擎（全功能加固版，对标 Codex Desktop IAB + BrowserSidebarManager）：
 * - 单例多标签管理，支持离屏无头 Agent 操控与前台可见 Compose WebView 无缝复用；
 * - 异步加载持久化与页面脚本，绝不在 UI 主线程阻塞磁盘 I/O；
 * - 每次页面导航轮换密码学随机 Nonce 并通过匿名闭包参数注入，杜绝第三方脚本劫持与跨源窃取；
 * - 严格隔离外部页面与本机回环服务、受管下载防重定向 SSRF 与 Cookie 泄露、弹窗/权限防死锁、
 *   以及持久化人工接管中断锁。
 */
class InAppBrowserEngine(
    private val app: GaliaisApplication,
    private val onVisibilityChanged: (Boolean) -> Unit = {},
) {
    companion object {
        private const val TAG = "InAppBrowser"
        const val MAX_LIVE_WEBVIEWS = 4
        const val MAX_CLOSED_TABS = 16
        const val MAX_CONSOLE_ENTRIES = 250
        const val MAX_NETWORK_ENTRIES = 200
        private const val BRIDGE_NAME = "__galiaisBrowserHost"
        private const val DESKTOP_UA =
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"
    }

    internal data class WebViewSession(
        val tabId: String,
        val webView: WebView,
        val contextWrapper: MutableContextWrapper,
        @Volatile var nonce: String,
        @Volatile var loadGeneration: Long = 0L,
        @Volatile var runtimeInjected: Boolean = false,
        @Volatile var attachedToUi: Boolean = false,
        val runtimeInjectMutex: Mutex = Mutex(),
    )

    private data class PendingLoadEntry(
        val deferred: CompletableDeferred<Unit>,
        @Volatile var dispatched: Boolean = false,
        @Volatile var expectedGeneration: Long = 0L,
    )
    private data class PendingAsyncEntry(val tabId: String, val deferred: CompletableDeferred<JSONObject>)
    private data class PendingDialogEntry(val tabId: String, val handler: (Boolean, String?) -> Unit)
    private data class PendingPermEntry(val tabId: String, val requestRef: Any? = null, val handler: (Boolean) -> Unit)

    private val mainHandler = Handler(Looper.getMainLooper())
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val secureRandom = SecureRandom()
    private val store = InAppBrowserStore(File(app.filesDir, "in-app-browser"))
    private val downloadsDir = File(app.filesDir, "in-app-browser/downloads")
    private val persistMutex = Mutex()
    private val downloader = InAppBrowserDownloader(
        downloadsDir = downloadsDir,
        scope = scope,
        onAddDownload = { item -> _state.update { it.copy(downloads = (listOf(item) + it.downloads).take(InAppBrowserStore.MAX_DOWNLOADS)) } },
        onUpdateDownload = { id, fn -> _state.update { cur -> cur.copy(downloads = cur.downloads.map { if (it.id == id) fn(it) else it }) } },
        onNotify = ::notifyStatus,
        onPersist = ::persistStoreAsync,
    )

    private val _state = MutableStateFlow(InAppBrowserState())
    val state: StateFlow<InAppBrowserState> = _state.asStateFlow()

    internal val webViewSessions = ConcurrentHashMap<String, WebViewSession>()
    private val navigateJobs = ConcurrentHashMap<String, Job>()
    private val loadDeferreds = ConcurrentHashMap<String, PendingLoadEntry>()
    private val pendingAsyncResults = ConcurrentHashMap<String, PendingAsyncEntry>()
    private val pendingJsDialogHandlers = ConcurrentHashMap<String, PendingDialogEntry>()
    private val pendingPermissionHandlers = ConcurrentHashMap<String, PendingPermEntry>()

    @Volatile private var runtimeScriptCache: String? = null
    private val runtimeScriptMutex = Mutex()
    @Volatile private var persistJob: Job? = null
    @Volatile private var lastThemeDark: Boolean = false
    @Volatile private var lastCanvasArgb: Int? = null
    internal val agentExecutor: InAppBrowserAgentExecutor by lazy { InAppBrowserAgentExecutor(this) }

    init {
        scope.launch {
            val snap = store.load()
            _state.update { cur ->
                cur.copy(
                    bookmarks = if (cur.bookmarks.isEmpty()) snap.bookmarks else cur.bookmarks,
                    history = if (cur.history.isEmpty()) snap.history else cur.history,
                    downloads = if (cur.downloads.isEmpty()) snap.downloads else cur.downloads,
                    preferences = snap.preferences,
                )
            }
            ensureRuntimeScriptLoaded()
        }
    }

    private suspend fun ensureRuntimeScriptLoaded(): String {
        runtimeScriptCache?.let { return it }
        return runtimeScriptMutex.withLock {
            runtimeScriptCache?.let { return@withLock it }
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    app.assets.open("galiais/runtime/browser-page-runtime.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
                }.getOrElse { err ->
                    Log.w(TAG, "无法读取 browser-page-runtime.js 资产", err)
                    ""
                }
            }
            runtimeScriptCache = loaded
            loaded
        }
    }

    private fun persistStoreAsync() {
        persistJob?.cancel()
        persistJob = scope.launch {
            delay(180L)
            persistMutex.withLock {
                val cur = _state.value
                store.save(
                    InAppBrowserStore.Snapshot(
                        bookmarks = cur.bookmarks,
                        history = cur.history,
                        downloads = cur.downloads,
                        preferences = cur.preferences,
                    ),
                )
            }
        }
    }

    private fun generateNonce(): String {
        val bytes = ByteArray(24)
        secureRandom.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    internal suspend fun <T> onMain(block: () -> T): T =
        withContext(Dispatchers.Main.immediate) { block() }

    fun setVisible(visible: Boolean) {
        if (visible && _state.value.tabs.isEmpty()) {
            createTab(initialUrl = "about:blank", select = true)
        }
        _state.update { cur ->
            cur.copy(
                visible = visible,
                editingAnnotation = if (!visible) null else cur.editingAnnotation,
                editingDesignChange = if (!visible) null else cur.editingDesignChange,
                statusNotice = if (!visible) null else cur.statusNotice,
            )
        }
        onVisibilityChanged(visible)
    }

    fun openWithPort(port: Int, path: String = "/") {
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        val targetUrl = "http://localhost:$port$cleanPath"
        val existing = _state.value.tabs.firstOrNull { it.vmPort == port }
        val tabId = if (existing != null) {
            selectTab(existing.id)
            existing.id
        } else {
            createTab(initialUrl = "about:blank", select = true)
        }
        setVisible(true)
        navigate(tabId, targetUrl, allowSearchFallback = false, explicitVmPort = port)
    }

    fun openWithUrl(url: String? = null) {
        val clean = url?.trim().orEmpty()
        if (clean.isEmpty()) {
            if (_state.value.tabs.isEmpty()) createTab("about:blank", select = true)
            setVisible(true)
            return
        }
        val existing = _state.value.tabs.firstOrNull { it.displayUrl == clean || it.url == clean }
        if (existing != null) {
            selectTab(existing.id)
            setVisible(true)
        } else {
            val id = createTab(initialUrl = "about:blank", select = true)
            setVisible(true)
            navigate(id, clean)
        }
    }

    fun createTab(initialUrl: String = "about:blank", select: Boolean = true): String {
        val id = "tab-${UUID.randomUUID().toString().take(8)}"
        val prefs = _state.value.preferences
        val tab = BrowserTab(
            id = id,
            url = "about:blank",
            displayUrl = if (initialUrl == "about:blank") "" else initialUrl,
            title = if (initialUrl == "about:blank") "新标签页" else initialUrl,
            viewport = BrowserViewportConfig(
                desktopUa = prefs.defaultDesktopUa,
                showDeviceToolbar = prefs.showDeviceToolbarInNewTabs,
            ),
            lastActiveAt = System.currentTimeMillis(),
        )
        _state.update { cur ->
            cur.copy(
                tabs = cur.tabs + tab,
                activeTabId = if (select || cur.activeTabId == null) id else cur.activeTabId,
                editingAnnotation = if (select) null else cur.editingAnnotation,
                editingDesignChange = if (select) null else cur.editingDesignChange,
            )
        }
        if (initialUrl.isNotBlank() && !initialUrl.equals("about:blank", ignoreCase = true)) {
            navigate(id, initialUrl)
        }
        return id
    }

    fun selectTab(tabId: String) {
        val tab = _state.value.tabs.firstOrNull { it.id == tabId } ?: return
        val now = System.currentTimeMillis()
        _state.update { cur ->
            cur.copy(
                activeTabId = tabId,
                tabs = cur.tabs.map { if (it.id == tabId) it.copy(lastActiveAt = now) else it },
                editingAnnotation = null,
                editingDesignChange = null,
            )
        }
        if (tab.suspended && tab.url.isNotBlank() && tab.url != "about:blank") {
            navigate(tabId, tab.displayUrl.ifBlank { tab.url }, allowSearchFallback = false, explicitVmPort = tab.vmPort)
        }
    }

    fun cloneTab(tabId: String): String? {
        val src = _state.value.tabs.firstOrNull { it.id == tabId } ?: return null
        val targetUrl = src.displayUrl.ifBlank { src.url }
        val newId = createTab(initialUrl = "about:blank", select = true)
        if (targetUrl.isNotBlank() && !targetUrl.equals("about:blank", ignoreCase = true)) {
            navigate(newId, targetUrl, allowSearchFallback = false, explicitVmPort = src.vmPort)
        }
        return newId
    }

    fun closeTab(tabId: String) {
        val target = _state.value.tabs.firstOrNull { it.id == tabId } ?: return
        navigateJobs.remove(tabId)?.cancel()
        cancelPendingForTab(tabId, "标签页已关闭")
        destroyWebViewForTab(tabId)
        target.vmPort?.let { port -> releaseVmTunnelIfUnused(port, excludeTabId = tabId) }
        val closedEntry = if (target.url != "about:blank" || target.displayUrl.isNotBlank()) {
            BrowserClosedTabEntry(title = target.title, url = target.displayUrl.ifBlank { target.url }, vmPort = target.vmPort)
        } else null
        _state.update { cur ->
            val nextTabs = cur.tabs.filterNot { it.id == tabId }
            val nextActive = if (cur.activeTabId != tabId) cur.activeTabId else nextTabs.lastOrNull()?.id
            val nextClosed = if (closedEntry != null) (listOf(closedEntry) + cur.closedTabs).take(MAX_CLOSED_TABS) else cur.closedTabs
            cur.copy(
                tabs = nextTabs,
                activeTabId = nextActive,
                closedTabs = nextClosed,
                editingAnnotation = cur.editingAnnotation?.takeIf { it.tabId != tabId },
                editingDesignChange = cur.editingDesignChange?.takeIf { it.tabId != tabId },
            )
        }
        if (_state.value.tabs.isEmpty() && _state.value.visible) {
            createTab("about:blank", select = true)
        }
    }

    fun closeOtherTabs(keepTabId: String) {
        _state.value.tabs.map { it.id }.filter { it != keepTabId }.forEach { closeTab(it) }
        selectTab(keepTabId)
    }

    fun reopenClosedTab(): String? {
        val entry = _state.value.closedTabs.firstOrNull() ?: return null
        _state.update { it.copy(closedTabs = it.closedTabs.drop(1)) }
        val id = createTab(initialUrl = "about:blank", select = true)
        navigate(id, entry.url, allowSearchFallback = false, explicitVmPort = entry.vmPort)
        return id
    }

    private fun releaseVmTunnelIfUnused(port: Int, excludeTabId: String? = null) {
        val stillUsed = _state.value.tabs.any { it.id != excludeTabId && it.vmPort == port }
        if (!stillUsed) {
            scope.launch { runCatching { app.conversations.hub.portForwarder.closeTunnel(port) } }
        }
    }

    fun navigate(
        tabId: String,
        rawInput: String,
        allowSearchFallback: Boolean = true,
        explicitVmPort: Int? = null,
    ): CompletableDeferred<Unit> {
        val done = CompletableDeferred<Unit>()
        val norm = InAppBrowserPromptFormatter.normalizeInput(rawInput, allowSearchFallback)
        if (norm.error != null) {
            updateTab(tabId) { it.copy(pageError = norm.error, loading = false, progress = 100) }
            notifyStatus(norm.error)
            done.complete(Unit)
            return done
        }
        val oldVmPort = _state.value.tabs.firstOrNull { it.id == tabId }?.vmPort
        navigateJobs.remove(tabId)?.cancel()
        val loadEntry = PendingLoadEntry(done)
        loadDeferreds.put(tabId, loadEntry)?.deferred?.complete(Unit)
        updateTab(tabId) {
            it.copy(
                displayUrl = norm.displayUrl,
                pageError = null,
                loading = norm.url != "about:blank",
                progress = if (norm.url == "about:blank") 100 else 0,
                suspended = false,
                rendererCrashed = false,
                lastActiveAt = System.currentTimeMillis(),
            )
        }
        val job = scope.launch {
            val resolvedUrl: String
            var vmPort: Int? = null
            var tunnelPort: Int? = null
            if (norm.vmPort != null) {
                val listening = runCatching { app.conversations.hub.refreshListeningPorts() }.getOrDefault(emptyList())
                val allowed = norm.vmPort in listening || (explicitVmPort != null && explicitVmPort == norm.vmPort)
                if (!allowed) {
                    val errMsg = "未检测到 Linux 环境中监听端口 ${norm.vmPort}（已阻止回落至宿主回环地址）"
                    updateTab(tabId) { it.copy(loading = false, progress = 100, pageError = errMsg) }
                    notifyStatus(errMsg)
                    completeLoadDeferred(tabId)
                    return@launch
                }
                val forwarded = runCatching { app.conversations.hub.portForwarder.ensureTunnel(norm.vmPort) }.getOrNull()
                if (forwarded == null) {
                    val errMsg = "建立本地 VM 端口 ${norm.vmPort} 隧道失败"
                    updateTab(tabId) { it.copy(loading = false, progress = 100, pageError = errMsg) }
                    notifyStatus(errMsg)
                    completeLoadDeferred(tabId)
                    return@launch
                }
                vmPort = norm.vmPort
                tunnelPort = forwarded
                resolvedUrl = "${norm.scheme}://127.0.0.1:$forwarded${norm.vmPath}"
            } else {
                resolvedUrl = norm.url
            }

            // Re-check tab still exists before creating WebView (eliminates closeTab vs navigate zombie leak)
            if (_state.value.tabs.none { it.id == tabId }) {
                if (vmPort != null) releaseVmTunnelIfUnused(vmPort)
                completeLoadDeferred(tabId)
                return@launch
            }
            if (oldVmPort != null && oldVmPort != vmPort) {
                releaseVmTunnelIfUnused(oldVmPort, excludeTabId = tabId)
            }
            updateTab(tabId) {
                it.copy(url = resolvedUrl, displayUrl = norm.displayUrl, vmPort = vmPort, localTunnelPort = tunnelPort)
            }
            onMain {
                if (_state.value.tabs.none { it.id == tabId }) {
                    completeLoadDeferred(tabId)
                    return@onMain
                }
                val session = getOrCreateWebViewSession(tabId)
                loadEntry.expectedGeneration = session.loadGeneration + 1L
                loadEntry.dispatched = true
                session.webView.resumeTimers()
                session.webView.onResume()
                session.webView.loadUrl(resolvedUrl)
            }
        }
        navigateJobs[tabId] = job
        return done
    }

    internal suspend fun awaitTabLoad(tabId: String, timeoutMs: Long) {
        val d = loadDeferreds[tabId]?.deferred ?: return
        withTimeoutOrNull(timeoutMs) { d.await() }
    }

    private fun completeLoadDeferred(tabId: String, generation: Long? = null, requireDispatched: Boolean = false) {
        val entry = loadDeferreds[tabId] ?: return
        if (requireDispatched && !entry.dispatched) return
        if (generation != null && generation < entry.expectedGeneration) return
        if (loadDeferreds.remove(tabId, entry)) {
            entry.deferred.complete(Unit)
        }
    }

    fun goBack(tabId: String) {
        val done = CompletableDeferred<Unit>()
        val loadEntry = PendingLoadEntry(done)
        loadDeferreds.put(tabId, loadEntry)?.deferred?.complete(Unit)
        mainHandler.post {
            val session = webViewSessions[tabId]
            val wv = session?.webView
            if (wv != null && wv.canGoBack()) {
                loadEntry.expectedGeneration = session.loadGeneration + 1L
                loadEntry.dispatched = true
                updateTab(tabId) { it.copy(loading = true, progress = 0, pageError = null) }
                wv.goBack()
            } else {
                done.complete(Unit)
                loadDeferreds.remove(tabId, loadEntry)
            }
        }
    }

    fun goForward(tabId: String) {
        val done = CompletableDeferred<Unit>()
        val loadEntry = PendingLoadEntry(done)
        loadDeferreds.put(tabId, loadEntry)?.deferred?.complete(Unit)
        mainHandler.post {
            val session = webViewSessions[tabId]
            val wv = session?.webView
            if (wv != null && wv.canGoForward()) {
                loadEntry.expectedGeneration = session.loadGeneration + 1L
                loadEntry.dispatched = true
                updateTab(tabId) { it.copy(loading = true, progress = 0, pageError = null) }
                wv.goForward()
            } else {
                done.complete(Unit)
                loadDeferreds.remove(tabId, loadEntry)
            }
        }
    }

    fun reload(tabId: String, ignoreCache: Boolean = false) {
        val tab = _state.value.tabs.firstOrNull { it.id == tabId } ?: return
        if (tab.rendererCrashed || tab.suspended || !webViewSessions.containsKey(tabId)) {
            destroyWebViewForTab(tabId)
            navigate(tabId, tab.displayUrl.ifBlank { tab.url }, allowSearchFallback = false, explicitVmPort = tab.vmPort)
            return
        }
        val done = CompletableDeferred<Unit>()
        val loadEntry = PendingLoadEntry(done)
        loadDeferreds.put(tabId, loadEntry)?.deferred?.complete(Unit)
        mainHandler.post {
            val session = webViewSessions[tabId]
            val wv = session?.webView
            if (wv == null) {
                done.complete(Unit)
                loadDeferreds.remove(tabId, loadEntry)
                return@post
            }
            loadEntry.expectedGeneration = session.loadGeneration + 1L
            loadEntry.dispatched = true
            updateTab(tabId) { it.copy(loading = true, progress = 0, pageError = null) }
            if (ignoreCache) wv.clearCache(true)
            wv.resumeTimers()
            wv.onResume()
            wv.reload()
        }
    }

    fun stopLoading(tabId: String) = mainHandler.post {
        webViewSessions[tabId]?.webView?.stopLoading()
        updateTab(tabId) { it.copy(loading = false, progress = 100) }
        completeLoadDeferred(tabId)
    }

    fun setZoomPercent(tabId: String, percent: Int) {
        val clamped = percent.coerceIn(50, 200)
        updateTab(tabId) { it.copy(zoomPercent = clamped) }
        mainHandler.post { webViewSessions[tabId]?.webView?.settings?.textZoom = clamped }
    }

    fun stepZoom(tabId: String, delta: Int) {
        val cur = _state.value.tabs.firstOrNull { it.id == tabId }?.zoomPercent ?: 100
        setZoomPercent(tabId, cur + delta)
    }

    fun updateViewport(tabId: String, transform: (BrowserViewportConfig) -> BrowserViewportConfig) {
        var uaChanged = false
        var nextDesktopUa = false
        var nextConfig = BrowserViewportConfig()
        updateTab(tabId) { tab ->
            val next = transform(tab.viewport)
            uaChanged = next.desktopUa != tab.viewport.desktopUa
            nextDesktopUa = next.desktopUa
            nextConfig = next
            tab.copy(viewport = next)
        }
        mainHandler.post {
            val session = webViewSessions[tabId] ?: return@post
            val wv = session.webView
            if (!session.attachedToUi) {
                val w = (nextConfig.effectiveWidthPx ?: 1080).coerceIn(240, 2560)
                val h = (nextConfig.effectiveHeightPx ?: 1920).coerceIn(240, 2560)
                wv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                wv.layout(0, 0, w, h)
            }
            if (uaChanged) {
                wv.settings.userAgentString = if (nextDesktopUa) DESKTOP_UA else WebSettings.getDefaultUserAgent(app)
                wv.settings.useWideViewPort = true
                wv.settings.loadWithOverviewMode = true
                wv.reload()
            }
        }
    }

    fun setFindOpen(tabId: String, open: Boolean) {
        updateTab(tabId) { tab -> tab.copy(findState = if (open) tab.findState.copy(open = true) else BrowserFindState()) }
        if (!open) mainHandler.post { webViewSessions[tabId]?.webView?.clearMatches() }
    }

    fun setFindQuery(tabId: String, query: String) {
        updateTab(tabId) { tab -> tab.copy(findState = tab.findState.copy(open = true, query = query)) }
        mainHandler.post {
            val wv = webViewSessions[tabId]?.webView ?: return@post
            if (query.isEmpty()) {
                wv.clearMatches()
                updateTab(tabId) { it.copy(findState = it.findState.copy(activeOrdinal = 0, totalMatches = 0)) }
            } else {
                wv.findAllAsync(query)
            }
        }
    }

    fun findNext(tabId: String, forward: Boolean) = mainHandler.post {
        webViewSessions[tabId]?.webView?.findNext(forward)
    }


    // ─── 书签 / 历史 / 下载 / 隐私 / 打印 ────────────────────────────────────────────

    fun toggleBookmark(tabId: String) {
        val tab = _state.value.tabs.firstOrNull { it.id == tabId } ?: return
        val url = tab.displayUrl.ifBlank { tab.url }.trim()
        if (url.isEmpty() || !InAppBrowserPromptFormatter.isHttpOrHttps(url)) return
        val existing = _state.value.bookmarks.firstOrNull { it.url == url }
        if (existing != null) {
            removeBookmark(existing.id)
            notifyStatus("已移除书签")
        } else {
            addBookmark(title = tab.title.ifBlank { url }, url = url)
            notifyStatus("已添加到书签")
        }
    }

    fun addBookmark(title: String, url: String, folder: String = "默认书签"): BrowserBookmark? {
        val norm = InAppBrowserPromptFormatter.normalizeInput(url, allowSearchFallback = false)
        if (norm.error != null || !InAppBrowserPromptFormatter.isHttpOrHttps(norm.displayUrl)) {
            notifyStatus(norm.error ?: "仅支持添加 http/https 书签地址")
            return null
        }
        val cleanUrl = norm.displayUrl.trim()
        val existing = _state.value.bookmarks.firstOrNull { it.url == cleanUrl }
        if (existing != null) return existing
        val bm = BrowserBookmark(
            id = "bm-${UUID.randomUUID().toString().take(8)}",
            title = title.trim().ifBlank { cleanUrl }.take(120),
            url = cleanUrl,
            folder = folder.trim().ifBlank { "默认书签" }.take(60),
        )
        _state.update { it.copy(bookmarks = listOf(bm) + it.bookmarks) }
        persistStoreAsync()
        return bm
    }

    fun updateBookmark(id: String, title: String, url: String, folder: String): Boolean {
        val norm = InAppBrowserPromptFormatter.normalizeInput(url, allowSearchFallback = false)
        if (norm.error != null || !InAppBrowserPromptFormatter.isHttpOrHttps(norm.displayUrl)) {
            notifyStatus(norm.error ?: "仅支持 http/https 书签地址")
            return false
        }
        val cleanUrl = norm.displayUrl.trim()
        _state.update { cur ->
            cur.copy(
                bookmarks = cur.bookmarks.map { bm ->
                    if (bm.id == id) {
                        bm.copy(
                            title = title.trim().ifBlank { cleanUrl }.take(120),
                            url = cleanUrl,
                            folder = folder.trim().ifBlank { "默认书签" }.take(60),
                        )
                    } else bm
                },
            )
        }
        persistStoreAsync()
        return true
    }

    fun removeBookmark(id: String) {
        _state.update { cur -> cur.copy(bookmarks = cur.bookmarks.filterNot { it.id == id }) }
        persistStoreAsync()
    }

    private fun recordHistory(url: String, title: String) {
        val clean = url.trim()
        if (clean.isEmpty() || !InAppBrowserPromptFormatter.isHttpOrHttps(clean)) return
        val entry = BrowserHistoryEntry(
            id = "his-${UUID.randomUUID().toString().take(8)}",
            url = clean,
            title = title.trim().ifBlank { clean }.take(160),
        )
        _state.update { cur ->
            val deduped = cur.history.filterNot { it.url == clean && (System.currentTimeMillis() - it.visitedAt) < 120_000L }
            cur.copy(history = (listOf(entry) + deduped).take(InAppBrowserStore.MAX_HISTORY))
        }
        persistStoreAsync()
    }

    fun removeHistoryEntry(id: String) {
        _state.update { cur -> cur.copy(history = cur.history.filterNot { it.id == id }) }
        persistStoreAsync()
    }

    fun clearHistory() {
        _state.update { it.copy(history = emptyList()) }
        persistStoreAsync()
    }

    fun removeDownload(id: String) {
        downloader.cancel(id)
        val item = _state.value.downloads.firstOrNull { it.id == id }
        _state.update { cur -> cur.copy(downloads = cur.downloads.filterNot { it.id == id }) }
        if (item != null && downloader.isInsideDownloadsDir(item.localPath)) {
            scope.launch { runCatching { File(item.localPath).delete() } }
        }
        persistStoreAsync()
    }

    fun clearDownloads() {
        val toDelete = _state.value.downloads
            .filter { it.status != "downloading" && downloader.isInsideDownloadsDir(it.localPath) }
            .map { it.localPath }
        _state.update { cur -> cur.copy(downloads = cur.downloads.filter { it.status == "downloading" }) }
        if (toDelete.isNotEmpty()) {
            scope.launch { toDelete.forEach { path -> runCatching { File(path).delete() } } }
        }
        persistStoreAsync()
    }

    fun clearConsoleLogs(tabId: String) {
        updateTab(tabId) { it.copy(consoleLogs = emptyList()) }
    }

    fun clearNetworkLogs(tabId: String) {
        updateTab(tabId) { it.copy(networkLogs = emptyList()) }
    }

    fun clearBrowsingData(
        cache: Boolean,
        cookies: Boolean,
        storage: Boolean,
        history: Boolean,
        downloads: Boolean = false,
    ) {
        if (history) _state.update { it.copy(history = emptyList()) }
        if (downloads) clearDownloads()
        mainHandler.post {
            if (cache) webViewSessions.values.forEach { runCatching { it.webView.clearCache(true) } }
            if (cookies) {
                runCatching {
                    val cm = CookieManager.getInstance()
                    cm.removeAllCookies(null)
                    cm.flush()
                }
            }
            if (storage) runCatching { WebStorage.getInstance().deleteAllData() }
        }
        persistStoreAsync()
        notifyStatus("已清理所选浏览数据")
    }

    fun updatePreferences(transform: (BrowserPreferences) -> BrowserPreferences) {
        val before = _state.value.preferences
        _state.update { cur -> cur.copy(preferences = transform(cur.preferences)) }
        persistStoreAsync()
        val after = _state.value.preferences
        if (before.followAppDarkTheme != after.followAppDarkTheme) {
            mainHandler.post {
                webViewSessions.values.forEach { applyThemeToWebView(it.webView) }
            }
        }
        val showMarkers = after.showMarkers
        val activeId = _state.value.activeTabId
        if (activeId != null && webViewSessions.containsKey(activeId)) {
            scope.launch { execRuntime(activeId, "set_show_markers", JSONObject().put("show", showMarkers)) }
        }
    }

    fun syncWebViewTheme(isDark: Boolean, canvasArgb: Int) {
        if (lastThemeDark == isDark && lastCanvasArgb == canvasArgb) return
        lastThemeDark = isDark
        lastCanvasArgb = canvasArgb
        mainHandler.post {
            webViewSessions.values.forEach { applyThemeToWebView(it.webView) }
        }
    }

    private fun applyThemeToWebView(wv: WebView) {
        runCatching {
            lastCanvasArgb?.let { wv.setBackgroundColor(it) }
            val wantDark = lastThemeDark && _state.value.preferences.followAppDarkTheme
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                wv.settings.isAlgorithmicDarkeningAllowed = wantDark
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                wv.settings.forceDark = if (wantDark) WebSettings.FORCE_DARK_ON else WebSettings.FORCE_DARK_OFF
            }
        }
    }

    fun printCurrentPage(tabId: String, activityContext: Context) {
        val session = webViewSessions[tabId] ?: run {
            notifyStatus("当前页面尚未就绪，无法打印")
            return
        }
        val tab = _state.value.tabs.firstOrNull { it.id == tabId }
        val pm = activityContext.getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: run {
            notifyStatus("当前系统不支持打印服务")
            return
        }
        val jobName = (tab?.title?.ifBlank { "PurrCat-Page" } ?: "PurrCat-Page").take(64)
        mainHandler.post {
            runCatching {
                val adapter = session.webView.createPrintDocumentAdapter(jobName)
                pm.print(jobName, adapter, PrintAttributes.Builder().build())
            }.onFailure { err ->
                notifyStatus("拉起系统打印失败：${err.message}")
            }
        }
    }

    // ─── JS 弹窗与权限提示（含跨导航/关页自动释放防死锁） ─────────────────────────────

    fun respondJsDialog(dialogId: String, accept: Boolean, promptText: String? = null) {
        val entry = pendingJsDialogHandlers.remove(dialogId)
        _state.update { cur ->
            if (cur.pendingJsDialog?.id == dialogId) cur.copy(pendingJsDialog = null) else cur
        }
        mainHandler.post { runCatching { entry?.handler?.invoke(accept, promptText) } }
    }

    fun respondPermissionPrompt(promptId: String, grant: Boolean) {
        val entry = pendingPermissionHandlers.remove(promptId)
        _state.update { cur ->
            if (cur.pendingPermissionPrompt?.id == promptId) cur.copy(pendingPermissionPrompt = null) else cur
        }
        mainHandler.post { runCatching { entry?.handler?.invoke(grant) } }
    }

    private fun cancelPendingForTab(tabId: String, reason: String, completeLoad: Boolean = true) {
        pendingJsDialogHandlers.entries.filter { it.value.tabId == tabId }.forEach { (id, entry) ->
            if (pendingJsDialogHandlers.remove(id) != null) {
                mainHandler.post { runCatching { entry.handler.invoke(false, null) } }
            }
        }
        pendingPermissionHandlers.entries.filter { it.value.tabId == tabId }.forEach { (id, entry) ->
            if (pendingPermissionHandlers.remove(id) != null) {
                mainHandler.post { runCatching { entry.handler.invoke(false) } }
            }
        }
        pendingAsyncResults.entries.filter { it.value.tabId == tabId }.forEach { (id, entry) ->
            if (pendingAsyncResults.remove(id) != null) {
                entry.deferred.complete(JSONObject().put("ok", false).put("error", reason))
            }
        }
        _state.update { cur ->
            cur.copy(
                pendingJsDialog = cur.pendingJsDialog?.takeIf { it.tabId != tabId },
                pendingPermissionPrompt = cur.pendingPermissionPrompt?.takeIf { it.tabId != tabId },
            )
        }
        if (completeLoad) completeLoadDeferred(tabId)
    }

    // ─── 可视化批注 / Design Editor / 原貌切换 ───────────────────────────────────────

    fun setInteractionMode(tabId: String, mode: BrowserInteractionMode) {
        updateTab(tabId) { it.copy(interactionMode = mode) }
        if (webViewSessions.containsKey(tabId)) {
            scope.launch { execRuntime(tabId, "set_mode", JSONObject().put("mode", mode.wire)) }
        }
    }

    fun setOriginalViewEnabled(tabId: String, enabled: Boolean) {
        updateTab(tabId) { it.copy(originalViewEnabled = enabled) }
        if (webViewSessions.containsKey(tabId)) {
            scope.launch { execRuntime(tabId, "set_original_view", JSONObject().put("enabled", enabled)) }
        }
    }

    fun startEditingAnnotation(annotation: BrowserAnnotation?) {
        _state.update { it.copy(editingAnnotation = annotation) }
    }

    fun startEditingDesignChange(design: BrowserDesignChange?) {
        _state.update { it.copy(editingDesignChange = design) }
    }

    fun saveAnnotation(tabId: String, annotation: BrowserAnnotation) {
        val bound = annotation.copy(tabId = tabId)
        updateTab(tabId) { tab ->
            val exists = tab.annotations.any { it.id == bound.id }
            val next = if (exists) {
                tab.annotations.map { if (it.id == bound.id) bound else it }
            } else {
                val nextNum = (tab.annotations.maxOfOrNull { it.number } ?: 0) + 1
                tab.annotations + bound.copy(number = nextNum)
            }
            tab.copy(annotations = next)
        }
        _state.update { it.copy(editingAnnotation = null) }
        syncMarkersToPage(tabId)
    }

    fun deleteAnnotation(tabId: String, annotationId: String) {
        updateTab(tabId) { tab ->
            val filtered = tab.annotations.filterNot { it.id == annotationId }
                .mapIndexed { idx, ann -> ann.copy(number = idx + 1) }
            tab.copy(annotations = filtered)
        }
        _state.update { cur ->
            if (cur.editingAnnotation?.id == annotationId) cur.copy(editingAnnotation = null) else cur
        }
        syncMarkersToPage(tabId)
    }

    fun captureTextSelectionAnnotation(tabId: String) {
        scope.launch {
            val res = execRuntime(tabId, "capture_text_selection", JSONObject())
            val selected = res.optString("selectedText").trim()
            if (!res.optBoolean("ok", false) || selected.isEmpty()) {
                notifyStatus("请先在网页中长按选中一段文本，再点击「选区批注」")
                return@launch
            }
            val tab = _state.value.tabs.firstOrNull { it.id == tabId } ?: return@launch
            val rectObj = res.optJSONObject("rect")
            val ptObj = res.optJSONObject("point")
            val rect = BrowserRect(
                x = rectObj?.optInt("x", 0) ?: 0,
                y = rectObj?.optInt("y", 0) ?: 0,
                width = rectObj?.optInt("width", 0) ?: 0,
                height = rectObj?.optInt("height", 0) ?: 0,
            )
            val draft = BrowserAnnotation(
                id = "ann-${UUID.randomUUID().toString().take(8)}",
                tabId = tabId,
                number = (tab.annotations.maxOfOrNull { it.number } ?: 0) + 1,
                kind = BrowserAnnotationKind.TEXT,
                pageUrl = tab.displayUrl.ifBlank { tab.url },
                title = tab.title,
                comment = "",
                selector = res.optString("selector"),
                elementPath = res.optString("elementPath"),
                selectedText = selected,
                nearbyText = res.optString("nearbyText"),
                rect = rect,
                xPercent = ptObj?.optDouble("xPercent", 50.0) ?: 50.0,
                yPercent = ptObj?.optDouble("yPercent", 50.0) ?: 50.0,
            )
            _state.update { it.copy(editingAnnotation = draft) }
        }
    }

    private fun buildDesignDraftJson(dc: BrowserDesignChange): JSONObject {
        val stylesObj = JSONObject()
        dc.styles.forEach { (k, v) -> stylesObj.put(k, v) }
        return JSONObject().apply {
            put("id", dc.id)
            put("selector", dc.selector)
            put("styles", stylesObj)
            if (dc.originalText != null) put("originalText", dc.originalText)
            if (dc.editedText != null) put("editedText", dc.editedText)
        }
    }

    fun upsertDesignChange(tabId: String, change: BrowserDesignChange) {
        val bound = change.copy(tabId = tabId, updatedAt = System.currentTimeMillis())
        updateTab(tabId) { tab ->
            val exists = tab.designChanges.any { it.id == bound.id }
            val next = if (exists) {
                tab.designChanges.map { if (it.id == bound.id) bound else it }
            } else {
                tab.designChanges + bound
            }
            tab.copy(designChanges = next)
        }
        _state.update { cur ->
            if (cur.editingDesignChange?.id == bound.id) cur.copy(editingDesignChange = bound) else cur
        }
        scope.launch {
            execRuntime(tabId, "apply_design_draft", JSONObject().put("draft", buildDesignDraftJson(bound)))
        }
    }

    fun deleteDesignChange(tabId: String, changeId: String) {
        updateTab(tabId) { tab -> tab.copy(designChanges = tab.designChanges.filterNot { it.id == changeId }) }
        _state.update { cur ->
            if (cur.editingDesignChange?.id == changeId) cur.copy(editingDesignChange = null) else cur
        }
        scope.launch { execRuntime(tabId, "remove_design_draft", JSONObject().put("id", changeId)) }
    }

    fun discardAllAnnotations(tabId: String) {
        updateTab(tabId) { it.copy(annotations = emptyList(), designChanges = emptyList(), originalViewEnabled = false) }
        _state.update { cur ->
            cur.copy(
                editingAnnotation = cur.editingAnnotation?.takeIf { it.tabId != tabId },
                editingDesignChange = cur.editingDesignChange?.takeIf { it.tabId != tabId },
            )
        }
        if (webViewSessions.containsKey(tabId)) {
            scope.launch {
                execRuntime(tabId, "clear_design_drafts", JSONObject())
                execRuntime(tabId, "sync_markers", JSONObject().put("markers", JSONArray()).put("showMarkers", _state.value.preferences.showMarkers))
            }
        }
    }

    private fun syncMarkersToPage(tabId: String) {
        if (!webViewSessions.containsKey(tabId)) return
        val tab = _state.value.tabs.firstOrNull { it.id == tabId } ?: return
        val arr = JSONArray()
        tab.annotations.forEach { ann ->
            arr.put(
                JSONObject()
                    .put("id", ann.id)
                    .put("number", ann.number)
                    .put("kind", ann.kind.wire)
                    .put("selector", ann.selector)
                    .put("rect", JSONObject().put("x", ann.rect.x).put("y", ann.rect.y).put("width", ann.rect.width).put("height", ann.rect.height))
                    .put("xPercent", ann.xPercent)
                    .put("yPercent", ann.yPercent),
            )
        }
        scope.launch {
            execRuntime(tabId, "sync_markers", JSONObject().put("markers", arr).put("showMarkers", _state.value.preferences.showMarkers))
        }
    }

    private fun replayDesignDraftsToPage(tabId: String) {
        val tab = _state.value.tabs.firstOrNull { it.id == tabId } ?: return
        if (tab.designChanges.isEmpty() || !webViewSessions.containsKey(tabId)) return
        scope.launch {
            tab.designChanges.forEach { dc ->
                execRuntime(tabId, "apply_design_draft", JSONObject().put("draft", buildDesignDraftJson(dc)))
            }
            if (tab.originalViewEnabled) {
                execRuntime(tabId, "set_original_view", JSONObject().put("enabled", true))
            }
        }
    }

    // ─── Agent 接管与控制状态（持久化人工接管锁，防止下一发工具调用绕过） ─────────────

    fun takeOverFromAgent() {
        val targetTabId = _state.value.agentControl.activeTabId ?: _state.value.activeTabId
        _state.update { cur ->
            val nextGen = cur.agentControl.takeoverGeneration + 1L
            cur.copy(
                agentControl = cur.agentControl.copy(
                    active = false,
                    takeoverRequested = false,
                    userTakeoverLocked = true,
                    takeoverGeneration = nextGen,
                    userInterruptedGeneration = nextGen,
                    statusText = "已切换为人工控制",
                ),
            )
        }
        if (targetTabId != null && webViewSessions.containsKey(targetTabId)) {
            scope.launch { execRuntime(targetTabId, "set_agent_controlling", JSONObject().put("active", false)) }
        }
        notifyStatus("已接管浏览器控制权，Agent 写操作已锁定，点击「恢复 Agent」或发送新消息后恢复")
    }

    fun requestUserTakeover(tabId: String, reason: String, message: String) {
        _state.update { cur ->
            val nextGen = cur.agentControl.takeoverGeneration + 1L
            cur.copy(
                visible = true,
                activeTabId = tabId,
                agentControl = cur.agentControl.copy(
                    active = false,
                    activeTabId = tabId,
                    takeoverRequested = true,
                    userTakeoverLocked = true,
                    takeoverReason = reason,
                    takeoverMessage = message,
                    takeoverGeneration = nextGen,
                    statusText = "等待人工接管：$message",
                ),
            )
        }
        onVisibilityChanged(true)
        if (webViewSessions.containsKey(tabId)) {
            scope.launch { execRuntime(tabId, "set_agent_controlling", JSONObject().put("active", false)) }
        }
    }

    fun clearTakeoverRequest() {
        _state.update { cur ->
            cur.copy(
                agentControl = cur.agentControl.copy(
                    takeoverRequested = false,
                    userTakeoverLocked = false,
                    takeoverReason = "",
                    takeoverMessage = "",
                    statusText = "",
                ),
            )
        }
        notifyStatus("已恢复 Agent 浏览器控制权限")
    }

    /** 用户在聊天中发起新一轮显式对话时，自动解除此前手动「接管控制」锁定（不解除待完成的 CAPTCHA/登录接管请求）。 */
    fun onUserChatTurnStarted() {
        _state.update { cur ->
            if (cur.agentControl.userTakeoverLocked && !cur.agentControl.takeoverRequested) {
                cur.copy(
                    agentControl = cur.agentControl.copy(
                        userTakeoverLocked = false,
                        statusText = "",
                    ),
                )
            } else cur
        }
    }

    internal fun setAgentControlActive(active: Boolean, tabId: String?, statusText: String = "") {
        _state.update { cur ->
            cur.copy(
                agentControl = cur.agentControl.copy(
                    active = active,
                    activeTabId = if (active) tabId else cur.agentControl.activeTabId,
                    statusText = if (active) statusText else if (cur.agentControl.userTakeoverLocked) cur.agentControl.statusText else "",
                ),
            )
        }
        if (tabId != null && webViewSessions.containsKey(tabId)) {
            scope.launch { execRuntime(tabId, "set_agent_controlling", JSONObject().put("active", active)) }
        }
    }

    fun consumeStatusNotice() {
        _state.update { it.copy(statusNotice = null) }
    }

    fun notifyStatus(msg: String) {
        _state.update { it.copy(statusNotice = msg) }
    }

    internal fun updateTab(tabId: String, transform: (BrowserTab) -> BrowserTab) {
        _state.update { cur ->
            cur.copy(tabs = cur.tabs.map { if (it.id == tabId) transform(it) else it })
        }
    }


    // ─── 截图 / WebView 生命周期与安全客户端 ────────────────────────────────────────

    suspend fun captureScreenshot(
        tabId: String,
        maxWidth: Int = 1280,
        quality: Int = 78,
        cropRect: BrowserRect? = null,
        viewportWidth: Int = 0,
        viewportHeight: Int = 0,
    ): ImageAttachment? {
        ensureTabActiveForScript(tabId)
        val tab = _state.value.tabs.firstOrNull { it.id == tabId } ?: return null
        data class RawShot(val bmp: Bitmap, val scaleX: Float, val scaleY: Float)
        val rawShot = onMain {
            val session = webViewSessions[tabId] ?: return@onMain null
            val wv = session.webView
            if (wv.width <= 0 || wv.height <= 0) {
                val w = (tab.viewport.effectiveWidthPx ?: 1080).coerceIn(320, 2048)
                val h = (tab.viewport.effectiveHeightPx ?: 1920).coerceIn(320, 2400)
                wv.measure(
                    View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
                )
                wv.layout(0, 0, w, h)
            }
            val w = wv.width.coerceAtLeast(1)
            val h = wv.height.coerceAtLeast(1)
            val bmp = runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull()
                ?: return@onMain null
            val canvas = Canvas(bmp)
            canvas.save()
            canvas.translate(-wv.scrollX.toFloat(), -wv.scrollY.toFloat())
            wv.draw(canvas)
            canvas.restore()
            val density = wv.resources.displayMetrics.density.coerceAtLeast(1f)
            val sx = if (viewportWidth > 0) w.toFloat() / viewportWidth.toFloat() else density
            val sy = if (viewportHeight > 0) h.toFloat() / viewportHeight.toFloat() else density
            RawShot(bmp, sx, sy)
        } ?: return null

        return withContext(Dispatchers.Default) {
            var cropped: Bitmap = rawShot.bmp
            var scaled: Bitmap = rawShot.bmp
            try {
                if (cropRect != null && cropRect.width > 8 && cropRect.height > 8) {
                    val left = (cropRect.x * rawShot.scaleX).toInt().coerceIn(0, rawShot.bmp.width - 1)
                    val top = (cropRect.y * rawShot.scaleY).toInt().coerceIn(0, rawShot.bmp.height - 1)
                    val cw = (cropRect.width * rawShot.scaleX).toInt().coerceIn(1, rawShot.bmp.width - left)
                    val ch = (cropRect.height * rawShot.scaleY).toInt().coerceIn(1, rawShot.bmp.height - top)
                    cropped = Bitmap.createBitmap(rawShot.bmp, left, top, cw, ch)
                }
                scaled = if (cropped.width > maxWidth) {
                    val nh = (cropped.height * (maxWidth.toFloat() / cropped.width)).toInt().coerceAtLeast(1)
                    Bitmap.createScaledBitmap(cropped, maxWidth, nh, true)
                } else cropped
                val baos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 95), baos)
                val bytes = baos.toByteArray()
                ImageAttachment(
                    id = "browser-shot-${UUID.randomUUID().toString().take(8)}",
                    name = "browser-${tab.id}.jpg",
                    mimeType = "image/jpeg",
                    base64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
                    bytes = bytes.size,
                )
            } catch (e: Exception) {
                Log.w(TAG, "截图编码失败", e)
                null
            } finally {
                if (scaled !== cropped && !scaled.isRecycled) scaled.recycle()
                if (cropped !== rawShot.bmp && !cropped.isRecycled) cropped.recycle()
                if (!rawShot.bmp.isRecycled) rawShot.bmp.recycle()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    internal fun getOrCreateWebViewSession(tabId: String, hostContext: Context? = null): WebViewSession {
        webViewSessions[tabId]?.let { existing ->
            if (hostContext != null) existing.contextWrapper.baseContext = hostContext
            return existing
        }
        enforceWebViewBudget(excludeTabId = tabId)
        val tab = _state.value.tabs.firstOrNull { it.id == tabId }
        val wrapper = MutableContextWrapper(hostContext ?: app)
        val nonce = generateNonce()
        val wv = WebView(wrapper)
        val session = WebViewSession(
            tabId = tabId,
            webView = wv,
            contextWrapper = wrapper,
            nonce = nonce,
        )
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = true
            displayZoomControls = false
            setSupportZoom(true)
            allowFileAccess = false
            allowContentAccess = false
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            textZoom = tab?.zoomPercent ?: 100
            if (tab?.viewport?.desktopUa == true) userAgentString = DESKTOP_UA
        }
        applyThemeToWebView(wv)
        runCatching { CookieManager.getInstance().setAcceptThirdPartyCookies(wv, false) }
        wv.addJavascriptInterface(HostBridge(session), BRIDGE_NAME)
        wv.setFindListener { activeMatchOrdinal, numberOfMatches, _ ->
            updateTab(tabId) {
                it.copy(
                    findState = it.findState.copy(
                        activeOrdinal = if (numberOfMatches > 0) activeMatchOrdinal + 1 else 0,
                        totalMatches = numberOfMatches,
                    ),
                )
            }
        }
        wv.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimetype, contentLength ->
            val tunnelPort = _state.value.tabs.firstOrNull { it.id == tabId }?.localTunnelPort
            downloader.start(url, userAgent, contentDisposition, mimetype, contentLength, allowedTunnelPort = tunnelPort)
        })
        wv.webViewClient = createWebViewClient(session)
        wv.webChromeClient = createWebChromeClient(tabId)
        wv.resumeTimers()
        wv.onResume()
        webViewSessions[tabId] = session
        return session
    }

    fun attachWebViewToHost(tabId: String, hostContext: Context): WebView {
        val session = getOrCreateWebViewSession(tabId, hostContext)
        session.contextWrapper.baseContext = hostContext
        session.attachedToUi = true
        (session.webView.parent as? ViewGroup)?.removeView(session.webView)
        session.webView.resumeTimers()
        session.webView.onResume()
        return session.webView
    }

    /** 前台 Activity 暂停时仅暂停当前 WebView 渲染，不剥离父容器，避免回到前台白屏。 */
    fun onUiLifecyclePaused(tabId: String) {
        val session = webViewSessions[tabId] ?: return
        if (!_state.value.agentControl.active) {
            mainHandler.post { runCatching { session.webView.onPause() } }
        }
    }

    fun onUiLifecycleResumed(tabId: String) {
        val session = webViewSessions[tabId] ?: return
        mainHandler.post {
            runCatching {
                session.webView.resumeTimers()
                session.webView.onResume()
            }
        }
    }

    fun detachWebViewFromHost(tabId: String) {
        val session = webViewSessions[tabId] ?: return
        session.attachedToUi = false
        session.contextWrapper.baseContext = app
        mainHandler.post {
            (session.webView.parent as? ViewGroup)?.removeView(session.webView)
            // 仅在无 Agent 后台执行时暂停单实例渲染；绝不调用全局 pauseTimers() 冻结其他标签页 JS
            if (!_state.value.agentControl.active) {
                runCatching { session.webView.onPause() }
            }
        }
    }

    private fun enforceWebViewBudget(excludeTabId: String) {
        if (webViewSessions.size < MAX_LIVE_WEBVIEWS) return
        val activeId = _state.value.activeTabId
        val agentId = _state.value.agentControl.activeTabId
        val victim = _state.value.tabs
            .filter { it.id != excludeTabId && it.id != activeId && it.id != agentId && webViewSessions.containsKey(it.id) }
            .minByOrNull { it.lastActiveAt }
            ?: return
        destroyWebViewForTab(victim.id)
        updateTab(victim.id) { it.copy(suspended = true) }
    }

    private fun destroyWebViewForTab(tabId: String) {
        val session = webViewSessions.remove(tabId)
        cancelPendingForTab(tabId, "页面视图已销毁")
        if (session == null) return
        session.attachedToUi = false
        session.contextWrapper.baseContext = app
        mainHandler.post { safeDestroyWebView(session.webView) }
    }

    private fun safeDestroyWebView(wv: WebView) {
        runCatching { wv.removeJavascriptInterface(BRIDGE_NAME) }
        runCatching { wv.stopLoading() }
        runCatching { wv.onPause() }
        runCatching { (wv.parent as? ViewGroup)?.removeView(wv) }
        runCatching { wv.destroy() }
    }

    private fun formatDisplayUrl(rawUrl: String, tab: BrowserTab?): String {
        if (tab?.vmPort != null && tab.localTunnelPort != null) {
            val tunnelPrefixHttp = "http://127.0.0.1:${tab.localTunnelPort}"
            val tunnelPrefixHttps = "https://127.0.0.1:${tab.localTunnelPort}"
            if (rawUrl.startsWith(tunnelPrefixHttp, ignoreCase = true)) {
                return "http://localhost:${tab.vmPort}" + rawUrl.removePrefix(tunnelPrefixHttp)
            }
            if (rawUrl.startsWith(tunnelPrefixHttps, ignoreCase = true)) {
                return "https://localhost:${tab.vmPort}" + rawUrl.removePrefix(tunnelPrefixHttps)
            }
        }
        return rawUrl
    }

    private fun isUrlOnTabTunnel(rawUrl: String, tab: BrowserTab?): Boolean {
        val tunnelPort = tab?.localTunnelPort ?: return false
        return runCatching {
            val u = URI(rawUrl)
            InAppBrowserPromptFormatter.isLoopbackHost(u.host) && u.port == tunnelPort
        }.getOrDefault(false)
    }

    private fun createWebViewClient(session: WebViewSession): WebViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val uri = request?.url ?: return false
            val target = uri.toString()
            if (!InAppBrowserPromptFormatter.isSafeNavigationUrl(target)) {
                notifyStatus("已阻止不安全协议跳转：${uri.scheme ?: target}")
                return true
            }
            val tab = _state.value.tabs.firstOrNull { it.id == session.tabId }
            if (InAppBrowserPromptFormatter.isLoopbackHost(uri.host)) {
                val allowedTunnel = tab?.localTunnelPort != null && uri.port == tab.localTunnelPort
                if (!allowedTunnel) {
                    notifyStatus("已阻止外部页面跳转至本机回环地址")
                    return true
                }
            }
            return false
        }

        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            val uri = request?.url ?: return null
            if (InAppBrowserPromptFormatter.isLoopbackHost(uri.host)) {
                val tab = _state.value.tabs.firstOrNull { it.id == session.tabId }
                val allowedTunnel = tab?.localTunnelPort != null && uri.port == tab.localTunnelPort
                if (!allowedTunnel) {
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        403,
                        "Forbidden",
                        emptyMap(),
                        ByteArrayInputStream(ByteArray(0)),
                    )
                }
            }
            return super.shouldInterceptRequest(view, request)
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            session.nonce = generateNonce()
            session.loadGeneration += 1L
            session.runtimeInjected = false
            cancelPendingForTab(session.tabId, "页面已重新导航", completeLoad = false)
            val raw = url.orEmpty()
            val curTab = _state.value.tabs.firstOrNull { it.id == session.tabId }
            val keepTunnel = isUrlOnTabTunnel(raw, curTab)
            val oldVmPort = curTab?.vmPort
            val display = if (keepTunnel) formatDisplayUrl(raw, curTab) else raw
            updateTab(session.tabId) { tab ->
                tab.copy(
                    url = raw.ifBlank { tab.url },
                    displayUrl = if (raw == "about:blank") "" else display,
                    vmPort = if (keepTunnel) tab.vmPort else null,
                    localTunnelPort = if (keepTunnel) tab.localTunnelPort else null,
                    loading = raw != "about:blank",
                    progress = if (raw == "about:blank") 100 else 10,
                    pageError = null,
                    rendererCrashed = false,
                    canGoBack = view?.canGoBack() == true,
                    canGoForward = view?.canGoForward() == true,
                    webMcpTools = emptyList(),
                )
            }
            if (!keepTunnel && oldVmPort != null) {
                releaseVmTunnelIfUnused(oldVmPort, excludeTabId = session.tabId)
            }
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            val raw = url.orEmpty()
            if (raw.isBlank() || raw == "about:blank") return
            val curTab = _state.value.tabs.firstOrNull { it.id == session.tabId }
            val display = formatDisplayUrl(raw, curTab)
            updateTab(session.tabId) { tab ->
                tab.copy(
                    url = raw,
                    displayUrl = display,
                    canGoBack = view?.canGoBack() == true,
                    canGoForward = view?.canGoForward() == true,
                )
            }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            val raw = url.orEmpty()
            val curTab = _state.value.tabs.firstOrNull { it.id == session.tabId }
            val display = formatDisplayUrl(raw, curTab)
            val pageTitle = view?.title?.trim().orEmpty()
            updateTab(session.tabId) { tab ->
                tab.copy(
                    url = raw.ifBlank { tab.url },
                    displayUrl = if (raw == "about:blank") "" else display,
                    title = pageTitle.ifBlank { if (raw == "about:blank") "新标签页" else display },
                    loading = false,
                    progress = 100,
                    canGoBack = view?.canGoBack() == true,
                    canGoForward = view?.canGoForward() == true,
                )
            }
            completeLoadDeferred(session.tabId, generation = session.loadGeneration, requireDispatched = true)
            if (raw.isNotBlank() && raw != "about:blank") {
                recordHistory(display, pageTitle)
                injectRuntimeIntoSession(session)
            }
        }

        override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
            if (request?.isForMainFrame != true) return
            val desc = error?.description?.toString()?.ifBlank { "页面加载失败" } ?: "页面加载失败"
            updateTab(session.tabId) { it.copy(loading = false, progress = 100, pageError = desc) }
            completeLoadDeferred(session.tabId, requireDispatched = true)
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            webViewSessions.remove(session.tabId)
            cancelPendingForTab(session.tabId, "页面渲染进程意外终止")
            if (view != null) mainHandler.post { safeDestroyWebView(view) }
            updateTab(session.tabId) {
                it.copy(
                    loading = false,
                    progress = 100,
                    rendererCrashed = true,
                    rendererCrashCount = it.rendererCrashCount + 1,
                    pageError = "页面渲染进程意外终止，请点击刷新恢复",
                )
            }
            return true
        }
    }

    private fun createWebChromeClient(tabId: String): WebChromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            updateTab(tabId) { it.copy(progress = newProgress) }
        }

        override fun onReceivedTitle(view: WebView?, title: String?) {
            val clean = title?.trim().orEmpty()
            if (clean.isNotEmpty()) updateTab(tabId) { it.copy(title = clean) }
        }

        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
            if (webViewSessions[tabId]?.runtimeInjected == true) return true
            val msg = consoleMessage ?: return false
            val lvl = when (msg.messageLevel()) {
                ConsoleMessage.MessageLevel.ERROR -> "error"
                ConsoleMessage.MessageLevel.WARNING -> "warn"
                ConsoleMessage.MessageLevel.DEBUG -> "debug"
                else -> "log"
            }
            appendConsoleLog(tabId, lvl, msg.message().orEmpty())
            return true
        }

        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
            val r = result ?: return false
            _state.value.pendingJsDialog?.let { respondJsDialog(it.id, false, null) }
            val id = "dlg-${UUID.randomUUID().toString().take(8)}"
            pendingJsDialogHandlers[id] = PendingDialogEntry(tabId) { accept, _ -> if (accept) r.confirm() else r.cancel() }
            _state.update {
                it.copy(pendingJsDialog = BrowserJsDialog(id = id, tabId = tabId, kind = "alert", url = url.orEmpty(), message = message.orEmpty()))
            }
            return true
        }

        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
            val r = result ?: return false
            _state.value.pendingJsDialog?.let { respondJsDialog(it.id, false, null) }
            val id = "dlg-${UUID.randomUUID().toString().take(8)}"
            pendingJsDialogHandlers[id] = PendingDialogEntry(tabId) { accept, _ -> if (accept) r.confirm() else r.cancel() }
            _state.update {
                it.copy(pendingJsDialog = BrowserJsDialog(id = id, tabId = tabId, kind = "confirm", url = url.orEmpty(), message = message.orEmpty()))
            }
            return true
        }

        override fun onJsPrompt(
            view: WebView?,
            url: String?,
            message: String?,
            defaultValue: String?,
            result: JsPromptResult?,
        ): Boolean {
            val r = result ?: return false
            _state.value.pendingJsDialog?.let { respondJsDialog(it.id, false, null) }
            val id = "dlg-${UUID.randomUUID().toString().take(8)}"
            pendingJsDialogHandlers[id] = PendingDialogEntry(tabId) { accept, text ->
                if (accept) r.confirm(text ?: defaultValue.orEmpty()) else r.cancel()
            }
            _state.update {
                it.copy(
                    pendingJsDialog = BrowserJsDialog(
                        id = id,
                        tabId = tabId,
                        kind = "prompt",
                        url = url.orEmpty(),
                        message = message.orEmpty(),
                        defaultPrompt = defaultValue.orEmpty(),
                    ),
                )
            }
            return true
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            val req = request ?: return
            _state.value.pendingPermissionPrompt?.let { respondPermissionPrompt(it.id, false) }
            val id = "perm-${UUID.randomUUID().toString().take(8)}"
            pendingPermissionHandlers[id] = PendingPermEntry(tabId, requestRef = req) { grant ->
                if (grant) req.grant(req.resources) else req.deny()
            }
            _state.update {
                it.copy(
                    pendingPermissionPrompt = BrowserPermissionPrompt(
                        id = id,
                        tabId = tabId,
                        origin = req.origin?.toString().orEmpty(),
                        resources = req.resources.toList(),
                    ),
                )
            }
        }

        override fun onPermissionRequestCanceled(request: PermissionRequest?) {
            val req = request ?: return
            val matchedIds = pendingPermissionHandlers.entries
                .filter { it.value.tabId == tabId && it.value.requestRef === req }
                .map { it.key }
            matchedIds.forEach { pendingPermissionHandlers.remove(it) }
            if (matchedIds.isNotEmpty()) {
                _state.update { cur ->
                    if (cur.pendingPermissionPrompt?.id in matchedIds) cur.copy(pendingPermissionPrompt = null) else cur
                }
            }
        }

        override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback?) {
            val cb = callback ?: return
            _state.value.pendingPermissionPrompt?.let { respondPermissionPrompt(it.id, false) }
            val id = "perm-${UUID.randomUUID().toString().take(8)}"
            pendingPermissionHandlers[id] = PendingPermEntry(tabId) { grant -> cb.invoke(origin, grant, false) }
            _state.update {
                it.copy(
                    pendingPermissionPrompt = BrowserPermissionPrompt(
                        id = id,
                        tabId = tabId,
                        origin = origin.orEmpty(),
                        resources = listOf("地理位置"),
                    ),
                )
            }
        }
    }


    private fun appendConsoleLog(tabId: String, level: String, message: String) {
        val redacted = InAppBrowserPromptFormatter.redactSecretText(message, 1500)
        val entry = BrowserConsoleEntry(
            id = "con-${UUID.randomUUID().toString().take(8)}",
            level = level,
            message = redacted,
        )
        updateTab(tabId) { tab -> tab.copy(consoleLogs = (tab.consoleLogs + entry).takeLast(MAX_CONSOLE_ENTRIES)) }
    }

    // ─── 页面运行时注入与双向协议执行 ────────────────────────────────────────────────

    private suspend fun ensureRuntimeInjected(session: WebViewSession): Boolean {
        if (session.runtimeInjected) return true
        return session.runtimeInjectMutex.withLock {
            if (session.runtimeInjected) return@withLock true
            val script = ensureRuntimeScriptLoaded()
            if (script.isBlank()) return@withLock false
            val gen = session.loadGeneration
            val nonce = session.nonce
            val ready = CompletableDeferred<Boolean>()
            val wrapped = "(function(__GALIAIS_INJECTED_NONCE__){\n$script\n})(${JSONObject.quote(nonce)});"
            onMain {
                if (webViewSessions[session.tabId] !== session || session.loadGeneration != gen) {
                    ready.complete(false)
                    return@onMain
                }
                session.webView.resumeTimers()
                session.webView.onResume()
                session.webView.evaluateJavascript(wrapped) {
                    val ok = webViewSessions[session.tabId] === session && session.loadGeneration == gen
                    if (ok) session.runtimeInjected = true
                    ready.complete(ok)
                }
            }
            withTimeoutOrNull(4_000L) { ready.await() } == true
        }
    }

    private fun injectRuntimeIntoSession(session: WebViewSession) {
        val gen = session.loadGeneration
        scope.launch {
            if (!ensureRuntimeInjected(session) || session.loadGeneration != gen) return@launch
            val tab = _state.value.tabs.firstOrNull { it.id == session.tabId } ?: return@launch
            execRuntime(session.tabId, "set_mode", JSONObject().put("mode", tab.interactionMode.wire))
            execRuntime(session.tabId, "set_agent_controlling", JSONObject().put("active", _state.value.agentControl.active))
            syncMarkersToPage(session.tabId)
            replayDesignDraftsToPage(session.tabId)
            execRuntime(session.tabId, "webmcp_list", JSONObject())
        }
    }

    private suspend fun ensureTabActiveForScript(tabId: String) {
        val tab = _state.value.tabs.firstOrNull { it.id == tabId } ?: return
        val needsRevive = tab.suspended || tab.rendererCrashed || !webViewSessions.containsKey(tabId)
        val targetUrl = tab.displayUrl.ifBlank { tab.url }
        if (needsRevive && targetUrl.isNotBlank() && !targetUrl.equals("about:blank", ignoreCase = true)) {
            navigate(tabId, targetUrl, allowSearchFallback = false, explicitVmPort = tab.vmPort)
            awaitTabLoad(tabId, 8_000L)
        }
    }

    internal suspend fun execRuntime(
        tabId: String,
        op: String,
        payload: JSONObject,
        timeoutMs: Long = 12_000L,
    ): JSONObject {
        ensureTabActiveForScript(tabId)
        val session = onMain { getOrCreateWebViewSession(tabId) }
        if (!session.runtimeInjected) {
            ensureRuntimeInjected(session)
        }
        val reqId = "req-${UUID.randomUUID().toString().take(8)}"
        val asyncDef = CompletableDeferred<JSONObject>()
        pendingAsyncResults[reqId] = PendingAsyncEntry(tabId, asyncDef)
        val payloadWithId = JSONObject(payload.toString()).put("_asyncId", reqId)
        val js = "(function(){if(!window.__galiaisBrowserExec){return JSON.stringify({ok:false,error:'页面运行时尚未就绪'});}" +
            "return window.__galiaisBrowserExec(${JSONObject.quote(session.nonce)},${JSONObject.quote(op)},${JSONObject.quote(payloadWithId.toString())});})()"
        val syncDeferred = CompletableDeferred<String?>()
        onMain {
            session.webView.resumeTimers()
            session.webView.onResume()
            session.webView.evaluateJavascript(js) { raw -> syncDeferred.complete(raw) }
        }
        val rawStr = withTimeoutOrNull(timeoutMs) { syncDeferred.await() }
        if (rawStr == null) {
            pendingAsyncResults.remove(reqId)
            return JSONObject().put("ok", false).put("error", "页面脚本执行超时")
        }
        val decoded = decodeEvaluateJsString(rawStr)
        val parsed = runCatching { JSONObject(decoded) }.getOrElse {
            pendingAsyncResults.remove(reqId)
            return JSONObject().put("ok", false).put("error", "无法解析页面返回值：$decoded")
        }
        if (parsed.optBoolean("pending", false)) {
            return try {
                withTimeoutOrNull(timeoutMs) { asyncDef.await() }
                    ?: JSONObject().put("ok", false).put("error", "页面异步调用超时")
            } finally {
                pendingAsyncResults.remove(reqId)
            }
        }
        pendingAsyncResults.remove(reqId)
        return parsed
    }

    internal suspend fun evaluateJs(tabId: String, expression: String, timeoutMs: Long = 10_000L): JSONObject {
        ensureTabActiveForScript(tabId)
        val session = onMain { getOrCreateWebViewSession(tabId) }
        val reqId = "eval-${UUID.randomUUID().toString().take(8)}"
        val asyncDef = CompletableDeferred<JSONObject>()
        pendingAsyncResults[reqId] = PendingAsyncEntry(tabId, asyncDef)
        val wrapped = """
            (function(){
              var __src = ${JSONObject.quote(expression)};
              var __reqId = ${JSONObject.quote(reqId)};
              var __nonce = ${JSONObject.quote(session.nonce)};
              function __ser(v){
                if (v === undefined) return {ok:true, value:null, undefined:true};
                if (typeof v === 'string' || typeof v === 'number' || typeof v === 'boolean' || v === null) return {ok:true, value:v};
                try { return {ok:true, value:JSON.parse(JSON.stringify(v, function(_, val){ return typeof val === 'bigint' ? String(val) : val; }))}; }
                catch(e){ return {ok:true, value:String(v)}; }
              }
              try {
                var __res;
                try { __res = (0, eval)('(' + __src + ')'); }
                catch(__synErr) {
                  if (__synErr instanceof SyntaxError) { __res = (new Function(__src))(); }
                  else { throw __synErr; }
                }
                if (__res && typeof __res.then === 'function') {
                  __res.then(function(val){
                    if (window.$BRIDGE_NAME) window.$BRIDGE_NAME.postMessage(JSON.stringify({nonce:__nonce, type:'async_result', payload:{id:__reqId, ok:true, data:__ser(val)}}));
                  }, function(err){
                    if (window.$BRIDGE_NAME) window.$BRIDGE_NAME.postMessage(JSON.stringify({nonce:__nonce, type:'async_result', payload:{id:__reqId, ok:false, error:String(err && err.message || err)}}));
                  });
                  return JSON.stringify({pending:true, asyncId:__reqId});
                }
                return JSON.stringify(__ser(__res));
              } catch(e) {
                return JSON.stringify({ok:false, error:String(e && e.message || e)});
              }
            })()
        """.trimIndent()
        val deferred = CompletableDeferred<String?>()
        onMain {
            session.webView.resumeTimers()
            session.webView.onResume()
            session.webView.evaluateJavascript(wrapped) { raw -> deferred.complete(raw) }
        }
        val raw = withTimeoutOrNull(timeoutMs) { deferred.await() }
        if (raw == null) {
            pendingAsyncResults.remove(reqId)
            return JSONObject().put("ok", false).put("error", "JS 执行超时")
        }
        val decoded = decodeEvaluateJsString(raw)
        val parsed = runCatching { JSONObject(decoded) }.getOrElse {
            pendingAsyncResults.remove(reqId)
            return JSONObject().put("ok", false).put("error", "返回解析失败：$decoded")
        }
        if (parsed.optBoolean("pending", false)) {
            return try {
                withTimeoutOrNull(timeoutMs) { asyncDef.await() }
                    ?: JSONObject().put("ok", false).put("error", "JS Promise 等待超时")
            } finally {
                pendingAsyncResults.remove(reqId)
            }
        }
        pendingAsyncResults.remove(reqId)
        return parsed
    }

    private fun decodeEvaluateJsString(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed == "null" || trimmed.isEmpty()) return "{}"
        return runCatching { JSONArray("[$trimmed]").optString(0, trimmed) }.getOrDefault(trimmed)
    }

    private inner class HostBridge(private val session: WebViewSession) {
        @JavascriptInterface
        fun postMessage(rawJson: String) {
            val envelope = runCatching { JSONObject(rawJson) }.getOrNull() ?: return
            if (envelope.optString("nonce") != session.nonce) return
            val type = envelope.optString("type")
            val p = envelope.optJSONObject("payload") ?: JSONObject()
            val tabId = session.tabId
            when (type) {
                "url_changed" -> {
                    val nextUrl = p.optString("url").trim()
                    val nextTitle = p.optString("title").trim()
                    if (nextUrl.isNotEmpty() && InAppBrowserPromptFormatter.isSafeNavigationUrl(nextUrl)) {
                        val curTab = _state.value.tabs.firstOrNull { it.id == tabId }
                        val display = formatDisplayUrl(nextUrl, curTab)
                        updateTab(tabId) { tab ->
                            tab.copy(
                                url = nextUrl,
                                displayUrl = if (nextUrl == "about:blank") "" else display,
                                title = nextTitle.ifBlank { tab.title },
                            )
                        }
                    }
                }
                "async_result" -> {
                    val reqId = p.optString("id")
                    val ok = p.optBoolean("ok", false)
                    val out = if (ok) {
                        val dataObj = p.optJSONObject("data")
                        if (dataObj != null) {
                            if (!dataObj.has("ok")) dataObj.put("ok", true)
                            dataObj
                        } else {
                            JSONObject().put("ok", true).put("value", p.opt("data"))
                        }
                    } else {
                        JSONObject().put("ok", false).put("error", p.optString("error", "页面异步调用失败"))
                    }
                    val pending = pendingAsyncResults[reqId]
                    if (pending != null && pending.tabId == tabId && pendingAsyncResults.remove(reqId, pending)) {
                        pending.deferred.complete(out)
                    }
                }
                "console" -> {
                    val lvl = p.optString("level", "log")
                    val msg = p.optString("message")
                    if (msg.isNotEmpty()) appendConsoleLog(tabId, lvl, msg)
                }
                "network" -> {
                    val headersObj = p.optJSONObject("requestHeaders")
                    val rawHeaders = buildMap {
                        if (headersObj != null) {
                            val keys = headersObj.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                put(k, headersObj.optString(k))
                            }
                        }
                    }
                    val entry = BrowserNetworkEntry(
                        id = "net-${UUID.randomUUID().toString().take(8)}",
                        kind = p.optString("kind", "fetch"),
                        method = p.optString("method", "GET"),
                        url = InAppBrowserPromptFormatter.redactSecretText(p.optString("url"), 500),
                        status = p.optInt("status", 0),
                        ok = p.optBoolean("ok", false),
                        durationMs = p.optLong("durationMs", 0L),
                        error = p.optString("error"),
                        requestHeaders = InAppBrowserPromptFormatter.redactHeaders(rawHeaders),
                    )
                    updateTab(tabId) { tab -> tab.copy(networkLogs = (tab.networkLogs + entry).takeLast(MAX_NETWORK_ENTRIES)) }
                }
                "webmcp_inventory" -> {
                    val arr = p.optJSONArray("tools") ?: JSONArray()
                    val tools = buildList {
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val name = o.optString("name").trim()
                            if (name.isEmpty()) continue
                            add(
                                BrowserWebMcpTool(
                                    name = name,
                                    description = o.optString("description"),
                                    inputSchemaJson = o.optJSONObject("inputSchema")?.toString() ?: "{}",
                                    source = o.optString("source", "imperative"),
                                ),
                            )
                        }
                    }
                    updateTab(tabId) { it.copy(webMcpTools = tools) }
                }
                "element_selected", "region_selected" -> {
                    val tab = _state.value.tabs.firstOrNull { it.id == tabId } ?: return
                    val rectObj = p.optJSONObject("rect")
                    val ptObj = p.optJSONObject("point")
                    val vpObj = p.optJSONObject("viewport")
                    val vpW = vpObj?.optInt("width", 0) ?: 0
                    val vpH = vpObj?.optInt("height", 0) ?: 0
                    val rect = BrowserRect(
                        x = rectObj?.optInt("x", 0) ?: 0,
                        y = rectObj?.optInt("y", 0) ?: 0,
                        width = rectObj?.optInt("width", 0) ?: 0,
                        height = rectObj?.optInt("height", 0) ?: 0,
                    )
                    val kind = if (type == "region_selected") BrowserAnnotationKind.REGION else BrowserAnnotationKind.ELEMENT
                    val annId = "ann-${UUID.randomUUID().toString().take(8)}"
                    val draft = BrowserAnnotation(
                        id = annId,
                        tabId = tabId,
                        number = (tab.annotations.maxOfOrNull { it.number } ?: 0) + 1,
                        kind = kind,
                        pageUrl = tab.displayUrl.ifBlank { tab.url },
                        title = tab.title,
                        comment = "",
                        selector = p.optString("selector"),
                        elementPath = p.optString("elementPath"),
                        role = p.optString("role"),
                        name = p.optString("name"),
                        tag = p.optString("tag"),
                        nearbyText = p.optString("nearbyText"),
                        frameworkHint = p.optString("frameworkHint"),
                        rect = rect,
                        xPercent = ptObj?.optDouble("xPercent", 50.0) ?: 50.0,
                        yPercent = ptObj?.optDouble("yPercent", 50.0) ?: 50.0,
                    )
                    _state.update { it.copy(editingAnnotation = draft) }
                    scope.launch {
                        val shot = captureScreenshot(
                            tabId = tabId,
                            maxWidth = 960,
                            quality = 75,
                            cropRect = if (kind == BrowserAnnotationKind.REGION) rect else null,
                            viewportWidth = vpW,
                            viewportHeight = vpH,
                        )
                        if (shot != null) {
                            _state.update { cur ->
                                if (cur.editingAnnotation?.id == annId) {
                                    cur.copy(editingAnnotation = cur.editingAnnotation.copy(screenshotBase64 = shot.base64))
                                } else cur
                            }
                        }
                    }
                }
                "design_element_selected" -> {
                    val tab = _state.value.tabs.firstOrNull { it.id == tabId } ?: return
                    val sel = p.optString("selector")
                    val existing = tab.designChanges.firstOrNull { it.selector == sel && sel.isNotEmpty() }
                    val stylesObj = p.optJSONObject("computedStyles")
                    val computed = buildMap {
                        if (stylesObj != null) {
                            val keys = stylesObj.keys()
                            while (keys.hasNext()) {
                                val k = keys.next()
                                put(k, stylesObj.optString(k))
                            }
                        }
                    }
                    val rectObj = p.optJSONObject("rect")
                    val rect = BrowserRect(
                        x = rectObj?.optInt("x", 0) ?: 0,
                        y = rectObj?.optInt("y", 0) ?: 0,
                        width = rectObj?.optInt("width", 0) ?: 0,
                        height = rectObj?.optInt("height", 0) ?: 0,
                    )
                    val canEditText = p.optBoolean("canEditText", false)
                    val immText = if (canEditText) p.optString("immediateText") else null
                    val design = existing?.copy(computedStyles = computed, rect = rect) ?: BrowserDesignChange(
                        id = "des-${UUID.randomUUID().toString().take(8)}",
                        tabId = tabId,
                        pageUrl = tab.displayUrl.ifBlank { tab.url },
                        tag = p.optString("tag", "div"),
                        selector = sel,
                        elementPath = p.optString("elementPath"),
                        frameworkHint = p.optString("frameworkHint"),
                        rect = rect,
                        computedStyles = computed,
                        styles = emptyMap(),
                        originalText = immText,
                        editedText = immText,
                        canEditText = canEditText,
                    )
                    _state.update { it.copy(editingDesignChange = design) }
                }
                "marker_clicked" -> {
                    val annId = p.optString("id")
                    val tab = _state.value.tabs.firstOrNull { it.id == tabId } ?: return
                    val ann = tab.annotations.firstOrNull { it.id == annId } ?: return
                    _state.update { it.copy(editingAnnotation = ann) }
                }
            }
        }
    }

    // ─── Agent 统一 RPC 执行入口 ─────────────────────────────────────────────────────

    suspend fun execute(action: String, params: JSONObject): JSONObject =
        agentExecutor.execute(action, params)
}
