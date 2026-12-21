package com.galiais.agent.engine.browser

import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject

/**
 * 面向全部 6 大 Agent 引擎的内置浏览器 RPC 执行器（对标 Codex Desktop IAB Backend）：
 * - 统一承载 `tabs` / `navigate` / `observe` / `act` / `eval` 五大动作域；
 * - 每次写操作前校验人工接管代次（`userInterruptedGeneration`），用户接管后严格 Fail-Closed；
 * - 自动在无头后台与前台可见 UI 之间复用同一套 WebView 实例、Cookie、本地 VM 隧道与状态树。
 */
internal class InAppBrowserAgentExecutor(
    private val engine: InAppBrowserEngine,
) {
    suspend fun execute(domain: String, params: JSONObject): JSONObject {
        val action = params.optString("action").trim().lowercase()
        if (action.isEmpty()) return errorJson("缺少 action 参数")

        // 持久化人工接管保护：用户接管或待人工处理期间拒绝一切写操作，仅放行纯只读查询
        val bookmarkOp = params.optString("bookmarkOp", "list").trim().lowercase()
        val isReadOnly = (domain == "tabs" && (action in setOf("list", "get_visibility", "history") ||
            (action == "bookmarks" && bookmarkOp in setOf("list", "search", "")))) ||
            (domain == "observe") ||
            (domain == "eval" && action == "webmcp_list")
        val ctrl = engine.state.value.agentControl
        if (!isReadOnly && (ctrl.userTakeoverLocked || ctrl.takeoverRequested)) {
            val detail = if (ctrl.takeoverRequested) {
                "浏览器正在等待用户完成人工接管操作（${ctrl.takeoverMessage.ifBlank { ctrl.takeoverReason }}），请等待用户点击「已完成」后再继续"
            } else {
                "用户已手动接管浏览器控制（browser_control_interrupted），请向用户说明当前状态并在用户恢复控制或发出新指令后再继续"
            }
            return errorJson(detail).put("interruptedByUser", true)
        }

        return try {
            when (domain) {
                "tabs" -> handleTabs(action, params)
                "navigate" -> handleNavigate(action, params)
                "observe" -> handleObserve(action, params)
                "act" -> handleAct(action, params)
                "eval" -> handleEval(action, params)
                else -> errorJson("未知浏览器控制域：$domain")
            }
        } catch (e: IllegalArgumentException) {
            errorJson(e.message ?: "浏览器参数错误")
        }
    }

    private fun ensureTargetTabId(params: JSONObject): String {
        val requested = params.optString("tabId").trim()
        val cur = engine.state.value
        if (requested.isNotEmpty()) {
            if (cur.tabs.any { it.id == requested }) return requested
            throw IllegalArgumentException("未找到标签页：$requested")
        }
        cur.activeTabId?.takeIf { id -> cur.tabs.any { it.id == id } }?.let { return it }
        return cur.tabs.firstOrNull()?.id ?: engine.createTab("about:blank", select = true)
    }

    private suspend fun handleTabs(action: String, params: JSONObject): JSONObject {
        val st = engine.state.value
        return when (action) {
            "list" -> {
                val arr = JSONArray()
                st.tabs.forEach { t ->
                    arr.put(JSONObject().apply {
                        put("id", t.id)
                        put("selected", t.id == st.activeTabId)
                        put("title", t.title)
                        put("url", t.displayUrl.ifBlank { t.url })
                        put("loading", t.loading)
                        put("suspended", t.suspended)
                        put("canGoBack", t.canGoBack)
                        put("canGoForward", t.canGoForward)
                        put("zoomPercent", t.zoomPercent)
                        put("pendingAnnotations", t.pendingAnnotationCount)
                        put("webMcpToolCount", t.webMcpTools.size)
                        if (t.vmPort != null) put("vmPort", t.vmPort)
                    })
                }
                val pendingDlg = st.pendingJsDialog
                JSONObject()
                    .put("ok", true)
                    .put("visible", st.visible)
                    .put("activeTabId", st.activeTabId ?: JSONObject.NULL)
                    .put("userTakeoverLocked", st.agentControl.userTakeoverLocked)
                    .put("takeoverRequested", st.agentControl.takeoverRequested)
                    .apply {
                        if (pendingDlg != null) {
                            put(
                                "pendingJsDialog",
                                JSONObject()
                                    .put("id", pendingDlg.id)
                                    .put("tabId", pendingDlg.tabId)
                                    .put("kind", pendingDlg.kind)
                                    .put("message", pendingDlg.message),
                            )
                        }
                    }
                    .put("tabs", arr)
            }
            "new" -> {
                val rawUrl = params.optString("url").trim()
                val isBlank = rawUrl.isEmpty() || rawUrl.equals("about:blank", ignoreCase = true)
                if (!isBlank) {
                    val norm = InAppBrowserPromptFormatter.normalizeInput(rawUrl, allowSearchFallback = false)
                    if (norm.error != null) return errorJson(norm.error)
                }
                val id = engine.createTab(initialUrl = "about:blank", select = true)
                if (!isBlank) {
                    engine.navigate(id, rawUrl, allowSearchFallback = false)
                    engine.awaitTabLoad(id, params.optLong("timeoutMs", 6_000L).coerceIn(500L, 30_000L))
                    delay(80L)
                }
                val tab = engine.state.value.tabs.firstOrNull { it.id == id }
                JSONObject()
                    .put("ok", tab?.pageError == null)
                    .put("tabId", id)
                    .put("url", tab?.displayUrl?.ifBlank { tab.url } ?: rawUrl.ifEmpty { "about:blank" })
                    .put("title", tab?.title ?: "新标签页")
                    .apply { if (tab?.pageError != null) put("error", tab.pageError) }
            }
            "select" -> {
                val id = ensureTargetTabId(params)
                engine.selectTab(id)
                JSONObject().put("ok", true).put("activeTabId", id)
            }
            "close" -> {
                val id = ensureTargetTabId(params)
                engine.closeTab(id)
                JSONObject().put("ok", true).put("closedTabId", id)
            }
            "clone" -> {
                val id = ensureTargetTabId(params)
                val nextId = engine.cloneTab(id) ?: return errorJson("无法复制标签页：$id")
                JSONObject().put("ok", true).put("tabId", nextId)
            }
            "reopen_closed" -> {
                val nextId = engine.reopenClosedTab() ?: return errorJson("没有可恢复的最近关闭标签页")
                JSONObject().put("ok", true).put("tabId", nextId)
            }
            "get_visibility" -> JSONObject().put("ok", true).put("visible", st.visible)
            "set_visibility" -> {
                val visible = params.optBoolean("visible", true)
                engine.setVisible(visible)
                JSONObject().put("ok", true).put("visible", visible)
            }
            "set_viewport" -> {
                val id = ensureTargetTabId(params)
                val preset = BrowserViewportPreset.fromWire(params.optString("preset"))
                val w = params.optInt("width", 0).takeIf { it in 240..3840 }
                val h = params.optInt("height", 0).takeIf { it in 240..3840 }
                val hasDesktopUa = params.has("desktopUa")
                val desktopUa = params.optBoolean("desktopUa", false)
                engine.updateViewport(id) { cur ->
                    val nextPreset = preset ?: if (w != null && h != null) BrowserViewportPreset.CUSTOM else cur.preset
                    cur.copy(
                        preset = nextPreset,
                        customWidthPx = w ?: cur.customWidthPx,
                        customHeightPx = h ?: cur.customHeightPx,
                        desktopUa = if (hasDesktopUa) desktopUa else (preset?.desktopUaDefault ?: cur.desktopUa),
                        showDeviceToolbar = nextPreset != BrowserViewportPreset.ADAPTIVE,
                    )
                }
                val vp = engine.state.value.tabs.firstOrNull { it.id == id }?.viewport
                JSONObject()
                    .put("ok", true)
                    .put("tabId", id)
                    .put("preset", vp?.preset?.wire ?: "adaptive")
                    .put("width", vp?.effectiveWidthPx ?: JSONObject.NULL)
                    .put("height", vp?.effectiveHeightPx ?: JSONObject.NULL)
            }
            "reset_viewport" -> {
                val id = ensureTargetTabId(params)
                engine.updateViewport(id) { BrowserViewportConfig() }
                JSONObject().put("ok", true).put("tabId", id).put("preset", "adaptive")
            }
            "request_takeover" -> {
                val id = ensureTargetTabId(params)
                val reason = params.optString("reason", "user_requested")
                val msg = params.optString("message", "需要你在内置浏览器中手动完成当前操作")
                engine.requestUserTakeover(id, reason, msg)
                JSONObject()
                    .put("ok", true)
                    .put("tabId", id)
                    .put("takeoverRequested", true)
                    .put("reason", reason)
                    .put("message", msg)
            }
            "history" -> {
                val q = params.optString("query").trim().lowercase()
                val limit = params.optInt("limit", 40).coerceIn(1, 200)
                val items = st.history
                    .filter { q.isEmpty() || it.title.lowercase().contains(q) || it.url.lowercase().contains(q) }
                    .take(limit)
                val arr = JSONArray()
                items.forEach { h ->
                    arr.put(JSONObject().put("id", h.id).put("title", h.title).put("url", h.url).put("visitedAt", h.visitedAt))
                }
                JSONObject().put("ok", true).put("history", arr)
            }
            "bookmarks" -> {
                val op = params.optString("bookmarkOp", "list").lowercase()
                when (op) {
                    "add" -> {
                        val url = params.optString("url").trim()
                        val norm = InAppBrowserPromptFormatter.normalizeInput(url, allowSearchFallback = false)
                        if (url.isEmpty() || norm.error != null || !InAppBrowserPromptFormatter.isHttpOrHttps(norm.displayUrl)) {
                            return errorJson(norm.error ?: "请提供合法的 http/https 书签地址")
                        }
                        val bm = engine.addBookmark(
                            title = params.optString("title").ifBlank { norm.displayUrl },
                            url = norm.displayUrl,
                            folder = params.optString("folder", "默认书签"),
                        ) ?: return errorJson("添加书签失败：地址不合法")
                        JSONObject().put("ok", true).put("bookmark", JSONObject().put("id", bm.id).put("title", bm.title).put("url", bm.url).put("folder", bm.folder))
                    }
                    "remove" -> {
                        val id = params.optString("bookmarkId")
                            .ifBlank { params.optString("url") }
                            .ifBlank { params.optString("tabId") }
                            .ifBlank { params.optString("query") }
                            .trim()
                        if (id.isEmpty()) return errorJson("请指定要移除的书签 bookmarkId 或 url")
                        val match = st.bookmarks.firstOrNull { it.id == id || it.url == id }
                            ?: return errorJson("未找到对应书签：$id")
                        engine.removeBookmark(match.id)
                        JSONObject().put("ok", true).put("removedId", match.id)
                    }
                    else -> {
                        val q = params.optString("query").trim().lowercase()
                        val limit = params.optInt("limit", 60).coerceIn(1, 200)
                        val arr = JSONArray()
                        st.bookmarks
                            .filter { q.isEmpty() || it.title.lowercase().contains(q) || it.url.lowercase().contains(q) || it.folder.lowercase().contains(q) }
                            .take(limit)
                            .forEach { b ->
                                arr.put(JSONObject().put("id", b.id).put("title", b.title).put("url", b.url).put("folder", b.folder))
                            }
                        JSONObject().put("ok", true).put("bookmarks", arr)
                    }
                }
            }
            else -> errorJson("未知 tabs 操作：$action")
        }
    }

    private suspend fun handleNavigate(action: String, params: JSONObject): JSONObject {
        if (action == "handle_dialog") {
            val dlg = engine.state.value.pendingJsDialog
                ?: return errorJson("当前没有待处理的页面 JavaScript 弹窗")
            engine.respondJsDialog(
                dialogId = dlg.id,
                accept = params.optBoolean("accept", true),
                promptText = if (params.has("promptText")) params.optString("promptText") else null,
            )
            return JSONObject().put("ok", true).put("handledKind", dlg.kind).put("message", dlg.message)
        }
        val tabId = ensureTargetTabId(params)
        engine.setAgentControlActive(true, tabId, "导航：$action")
        return try {
            when (action) {
                "goto" -> {
                    val url = params.optString("url").trim()
                    if (url.isEmpty()) return errorJson("缺少目标 url")
                    val norm = InAppBrowserPromptFormatter.normalizeInput(url, allowSearchFallback = false)
                    if (norm.error != null) return errorJson(norm.error)
                    engine.navigate(tabId, url, allowSearchFallback = false)
                    engine.awaitTabLoad(tabId, params.optLong("timeoutMs", 10_000L).coerceIn(500L, 30_000L))
                    delay(80L)
                    tabStatusJson(tabId)
                }
                "back" -> {
                    engine.goBack(tabId)
                    engine.awaitTabLoad(tabId, 4_000L)
                    delay(80L)
                    tabStatusJson(tabId)
                }
                "forward" -> {
                    engine.goForward(tabId)
                    engine.awaitTabLoad(tabId, 4_000L)
                    delay(80L)
                    tabStatusJson(tabId)
                }
                "reload" -> {
                    engine.reload(tabId, ignoreCache = params.optBoolean("ignoreCache", false))
                    engine.awaitTabLoad(tabId, params.optLong("timeoutMs", 8_000L).coerceIn(500L, 30_000L))
                    delay(80L)
                    tabStatusJson(tabId)
                }
                "stop" -> {
                    engine.stopLoading(tabId)
                    tabStatusJson(tabId)
                }
                "wait_for" -> {
                    val timeoutMs = params.optLong("timeoutMs", 10_000L).coerceIn(200L, 30_000L)
                    val selector = params.optString("selector").trim()
                    val text = params.optString("text").trim()
                    val urlContains = params.optString("urlContains").trim()
                    val deadline = System.currentTimeMillis() + timeoutMs
                    if (selector.isEmpty() && text.isEmpty() && urlContains.isEmpty()) {
                        delay(timeoutMs.coerceAtMost(5_000L))
                        return tabStatusJson(tabId)
                    }
                    while (System.currentTimeMillis() < deadline) {
                        val curCtrl = engine.state.value.agentControl
                        if (curCtrl.userTakeoverLocked || curCtrl.takeoverRequested) {
                            return errorJson("用户已接管浏览器控制（browser_control_interrupted）").put("interruptedByUser", true)
                        }
                        val tab = engine.state.value.tabs.firstOrNull { it.id == tabId }
                        val curUrl = tab?.displayUrl?.ifBlank { tab.url }.orEmpty()
                        val urlOk = urlContains.isEmpty() || curUrl.contains(urlContains, ignoreCase = true)
                        var domOk = true
                        if (selector.isNotEmpty() || text.isNotEmpty()) {
                            val expr = buildString {
                                append("(function(){")
                                if (selector.isNotEmpty()) append("if(!document.querySelector(${JSONObject.quote(selector)})) return false;")
                                if (text.isNotEmpty()) append("if(!(document.body&&document.body.innerText&&document.body.innerText.indexOf(${JSONObject.quote(text)})>=0)) return false;")
                                append("return true;})()")
                            }
                            val res = engine.evaluateJs(tabId, expr, timeoutMs = 2_000L)
                            domOk = res.optBoolean("ok", false) && res.optBoolean("value", false)
                        }
                        if (urlOk && domOk) return tabStatusJson(tabId).put("matched", true)
                        delay(250L)
                    }
                    errorJson("等待页面条件超时（${timeoutMs}ms）").put("tabId", tabId)
                }
                else -> errorJson("未知 navigate 操作：$action")
            }
        } finally {
            engine.setAgentControlActive(false, tabId)
        }
    }

    private suspend fun handleObserve(action: String, params: JSONObject): JSONObject {
        val tabId = ensureTargetTabId(params)
        val tab = engine.state.value.tabs.firstOrNull { it.id == tabId }
            ?: return errorJson("未找到标签页：$tabId")
        return when (action) {
            "ax_snapshot" -> {
                val res = engine.execRuntime(tabId, "ax_snapshot", params)
                if (res.optBoolean("ok", false)) {
                    val stateText = res.optString("state")
                    engine.updateTab(tabId) { it.copy(lastAxSnapshot = stateText) }
                }
                res.put("tabId", tabId)
            }
            "screenshot" -> {
                val shot = engine.captureScreenshot(
                    tabId = tabId,
                    maxWidth = params.optInt("maxWidth", 1280).coerceIn(320, 2048),
                    quality = params.optInt("quality", 78).coerceIn(40, 95),
                ) ?: return errorJson("无法截取当前标签页画面")
                JSONObject()
                    .put("ok", true)
                    .put("tabId", tabId)
                    .put("url", tab.displayUrl.ifBlank { tab.url })
                    .put("title", tab.title)
                    .put("bytes", shot.bytes)
                    .put("_mcpImageBase64", shot.base64)
                    .put("_mcpMimeType", shot.mimeType)
            }
            "dom_snapshot" -> engine.execRuntime(tabId, "dom_snapshot", params).put("tabId", tabId)
            "text_content" -> engine.execRuntime(tabId, "text_content", params).put("tabId", tabId)
            "element_info" -> engine.execRuntime(tabId, "inspect_element", params).put("tabId", tabId)
            "console_logs" -> {
                val wantLvl = params.optString("level", "all").lowercase()
                val limit = params.optInt("limit", 80).coerceIn(1, 250)
                val arr = JSONArray()
                tab.consoleLogs
                    .filter { wantLvl == "all" || it.level.equals(wantLvl, true) }
                    .takeLast(limit)
                    .forEach { c ->
                        arr.put(JSONObject().put("level", c.level).put("message", c.message).put("timestamp", c.timestamp))
                    }
                JSONObject().put("ok", true).put("tabId", tabId).put("logs", arr)
            }
            "network_logs" -> {
                val limit = params.optInt("limit", 60).coerceIn(1, 200)
                val arr = JSONArray()
                tab.networkLogs.takeLast(limit).forEach { n ->
                    arr.put(JSONObject().apply {
                        put("kind", n.kind)
                        put("method", n.method)
                        put("url", n.url)
                        put("status", n.status)
                        put("ok", n.ok)
                        put("durationMs", n.durationMs)
                        if (n.error.isNotBlank()) put("error", n.error)
                        if (n.requestHeaders.isNotEmpty()) {
                            val hdr = JSONObject()
                            n.requestHeaders.forEach { (k, v) -> hdr.put(k, v) }
                            put("requestHeaders", hdr)
                        }
                        put("timestamp", n.timestamp)
                    })
                }
                JSONObject().put("ok", true).put("tabId", tabId).put("requests", arr)
            }
            "annotations" -> {
                JSONObject()
                    .put("ok", true)
                    .put("tabId", tabId)
                    .put("commentCount", tab.annotations.size)
                    .put("designChangeCount", tab.designChanges.count { it.adjustmentCount > 0 || it.note.isNotBlank() })
                    .put("formatted", InAppBrowserPromptFormatter.formatAnnotationsPrompt(tab))
            }
            else -> errorJson("未知 observe 操作：$action")
        }
    }

    private suspend fun handleAct(action: String, params: JSONObject): JSONObject {
        val tabId = ensureTargetTabId(params)
        engine.setAgentControlActive(true, tabId, "操作：$action")
        return try {
            when (action) {
                "find_in_page" -> {
                    val query = params.optString("query")
                    if (query.isEmpty()) {
                        engine.setFindOpen(tabId, false)
                    } else {
                        engine.setFindQuery(tabId, query)
                        if (params.has("forward")) engine.findNext(tabId, params.optBoolean("forward", true))
                        delay(200L)
                    }
                    val fs = engine.state.value.tabs.firstOrNull { it.id == tabId }?.findState ?: BrowserFindState()
                    JSONObject()
                        .put("ok", true)
                        .put("tabId", tabId)
                        .put("query", fs.query)
                        .put("activeOrdinal", fs.activeOrdinal)
                        .put("totalMatches", fs.totalMatches)
                }
                "zoom" -> {
                    val pct = params.optInt("zoomPercent", 100)
                    engine.setZoomPercent(tabId, pct)
                    JSONObject().put("ok", true).put("tabId", tabId).put("zoomPercent", pct.coerceIn(50, 200))
                }
                else -> {
                    val res = engine.execRuntime(tabId, "act", params)
                    res.put("tabId", tabId)
                }
            }
        } finally {
            engine.setAgentControlActive(false, tabId)
        }
    }

    private suspend fun handleEval(action: String, params: JSONObject): JSONObject {
        val tabId = ensureTargetTabId(params)
        return when (action) {
            "evaluate" -> {
                val expr = params.optString("expression").trim()
                if (expr.isEmpty()) return errorJson("缺少 expression 脚本")
                engine.setAgentControlActive(true, tabId, "执行 JS")
                try {
                    engine.evaluateJs(tabId, expr).put("tabId", tabId)
                } finally {
                    engine.setAgentControlActive(false, tabId)
                }
            }
            "webmcp_list" -> engine.execRuntime(tabId, "webmcp_list", JSONObject()).put("tabId", tabId)
            "webmcp_call" -> {
                val toolName = params.optString("toolName").trim()
                if (toolName.isEmpty()) return errorJson("缺少 WebMCP toolName")
                val args = params.optJSONObject("arguments") ?: JSONObject()
                engine.setAgentControlActive(true, tabId, "WebMCP：$toolName")
                try {
                    engine.execRuntime(
                        tabId,
                        "webmcp_call",
                        JSONObject().put("name", toolName).put("arguments", args),
                        timeoutMs = 20_000L,
                    ).put("tabId", tabId)
                } finally {
                    engine.setAgentControlActive(false, tabId)
                }
            }
            "clear_data" -> {
                engine.clearBrowsingData(
                    cache = params.optBoolean("cache", false),
                    cookies = params.optBoolean("cookies", false),
                    storage = params.optBoolean("storage", false),
                    history = params.optBoolean("history", false),
                )
                JSONObject().put("ok", true).put("tabId", tabId)
            }
            else -> errorJson("未知 eval 操作：$action")
        }
    }

    private fun tabStatusJson(tabId: String): JSONObject {
        val st = engine.state.value
        val tab = st.tabs.firstOrNull { it.id == tabId }
        val pendingDlg = st.pendingJsDialog?.takeIf { it.tabId == tabId }
        return JSONObject()
            .put("ok", tab?.pageError == null)
            .put("tabId", tabId)
            .put("url", tab?.displayUrl?.ifBlank { tab.url }.orEmpty())
            .put("title", tab?.title.orEmpty())
            .put("loading", tab?.loading == true)
            .apply {
                if (tab?.pageError != null) put("error", tab.pageError)
                if (pendingDlg != null) {
                    put(
                        "pendingJsDialog",
                        JSONObject()
                            .put("id", pendingDlg.id)
                            .put("kind", pendingDlg.kind)
                            .put("message", pendingDlg.message),
                    )
                }
            }
    }

    private fun errorJson(msg: String): JSONObject =
        JSONObject().put("ok", false).put("error", msg)
}
