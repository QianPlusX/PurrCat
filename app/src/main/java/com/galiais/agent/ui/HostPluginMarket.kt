package com.galiais.agent.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val sourceDigest = Regex("[0-9a-f]{64}")
private class ReviewedSource(val request: JSONObject, val identity: JSONObject) {
    init {
        require(identity.optString("id").isNotBlank() && identity.optString("name").isNotBlank() &&
            identity.optInt("count") > 0 && sourceDigest.matches(identity.optString("fingerprint")) &&
            sourceDigest.matches(identity.optString("sourceFingerprint"))) { "来源或公钥指纹无效" }
    }

    fun subscription(): JSONObject = jsonOf(
        "url" to request.opt("url"), "catalog" to request.optJSONObject("catalog"),
        "fingerprint" to identity.getString("fingerprint"), "sourceFingerprint" to identity.getString("sourceFingerprint"),
    )
}
private data class MarketConfirmation(val title: String, val detail: String, val action: () -> Unit)

@Composable
internal fun PluginMarketSheet(
    app: GaliaisApplication,
    host: (() -> PluginReviewHost)? = null,
    market: suspend (String, JSONObject) -> JSONObject = { method, args ->
        app.hostOps.pluginMarketRequest(method, args)
    },
    preview: suspend (JSONObject) -> HostPluginReview = app.extensions::reviewPlugin,
    install: suspend (HostPluginReview, Set<String>) -> Unit = app.extensions::installReviewedPlugin,
    dismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val (current, gate) = pluginReviewSession(app, host)
    val active = gate.available(current)
    var catalog by remember { mutableStateOf(JSONObject()) }
    var source by remember { mutableStateOf<ReviewedSource?>(null) }
    var review by remember { mutableStateOf<HostPluginReview?>(null) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var confirm by remember { mutableStateOf<MarketConfirmation?>(null) }
    var sourcesPage by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var updatesOnly by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    val idle = busy.isEmpty() && active
    suspend fun request(method: String, args: JSONObject = JSONObject()): JSONObject {
        gate.verify(current)
        val result = market(method, args)
        if (method == "update") check(gate.available()) { "运行环境已变化，请重新打开市场" }
        else gate.verify(current)
        return result
    }
    fun runAction(title: String, clearNotice: Boolean = true, task: suspend () -> Unit) {
        if (!idle || busy.isNotEmpty() || !gate.begin(current)) return
        busy = title
        error = ""
        if (clearNotice) notice = ""
        scope.launch {
            try {
                gate.verify(current)
                task()
                withFrameNanos { }
            }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message?.take(500) ?: "操作失败" }
            finally {
                gate.finish()
                busy = ""
            }
        }
    }
    fun back() {
        if (busy.isNotEmpty()) return
        error = ""
        notice = ""
        when {
            !active -> dismiss()
            review != null -> review = null
            source != null -> source = null
            sourcesPage -> sourcesPage = false
            else -> dismiss()
        }
    }
    var refreshAfterChange by remember { mutableStateOf(false) }
    LaunchedEffect(current) {
        source = null
        review = null
        selected = emptySet()
        confirm = null
        if (!active) catalog = JSONObject()
        refreshAfterChange = active
    }
    LaunchedEffect(refreshAfterChange, idle) {
        if (refreshAfterChange && idle) {
            refreshAfterChange = false
            runAction("加载市场", clearNotice = false) { catalog = request("list") }
        }
    }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runAction("验证文件") {
            val raw = readPluginDocument(app, uri)
            val input = withContext(Dispatchers.Default) {
                val parsed = JSONObject(raw)
                require(parsed.toString().toByteArray().size <= 7 * 1024 * 1024) { "目录不能超过 7 MB" }
                jsonOf("catalog" to parsed)
            }
            source = ReviewedSource(input, request("inspect", input))
        }
    }
    val sources = remember(catalog) { catalog.arr("sources").objects() }
    val plugins = remember(catalog, query, updatesOnly) {
        val q = query.trim()
        catalog.arr("plugins").objects().filter { item ->
            (!updatesOnly || item.optBoolean("updateAvailable")) && (q.isEmpty() ||
                listOf("id", "name", "author", "description", "sourceId").any { item.optString(it).contains(q, true) })
        }
    }
    var count by remember(query, updatesOnly, catalog) { mutableIntStateOf(12) }
    val checked = review?.takeIf { active && it.generation == current.generation }
    val origin = source?.takeIf { active }
    val title = when {
        checked != null -> "核对插件版本"
        origin != null -> "核对来源"
        sourcesPage -> "订阅来源"
        else -> "插件市场"
    }
    PluginTaskSheet(
        title = title, subtitle = busy.takeIf { it.isNotBlank() }, busy = busy.isNotBlank(), back = ::back, error = error,
        footer = {
            SecondaryPillButton(if (checked == null && !sourcesPage) "关闭" else "返回", ::back,
                modifier = Modifier.testTag("plugin-market-back"), enabled = busy.isEmpty())
            when {
                checked != null -> PrimaryPillButton(
                    when { checked.downgrade -> "确认降级"; checked.previousVersion != null -> "确认更新"; else -> "确认安装" },
                    onClick = { runAction("安装中") {
                        gate.verify(current, checked)
                        check(checked.trusted && checked.fingerprint.isNotBlank() && checked.blockedReason.isBlank()) {
                            "请重新核对来源和版本"
                        }
                        install(checked, selected)
                        review = null
                        refreshAfterChange = true
                    } }, enabled = idle && checked.blockedReason.isBlank() && checked.trusted,
                    modifier = Modifier.weight(1f).testTag("plugin-market-install"),
                )
                origin != null -> PrimaryPillButton("信任并订阅", onClick = { runAction("验证来源") {
                    catalog = request("subscribe", origin.subscription())
                    source = null
                    url = ""
                    sourcesPage = false
                    query = ""
                    updatesOnly = false
                } }, enabled = idle, modifier = Modifier.weight(1f).testTag("plugin-market-subscribe"))
                !sourcesPage -> PrimaryPillButton("订阅来源", { sourcesPage = true; error = ""; notice = "" },
                    modifier = Modifier.weight(1f).testTag("plugin-market-sources"), enabled = idle)
                else -> PrimaryPillButton("验证来源", onClick = { runAction("验证签名") {
                    val input = jsonOf("url" to url.trim())
                    source = ReviewedSource(input, request("inspect", input))
                } }, modifier = Modifier.weight(1f).testTag("plugin-market-inspect"),
                    enabled = idle && url.isNotBlank() && url.trim().length <= 2048)
            }
        },
    ) {
        if (!active) PluginNote("运行环境已变化，请重新打开市场。", true)
        if (notice.isNotEmpty()) PluginNote(notice)
        when {
            checked != null -> PluginReviewDetails(checked, selected, { selected = it }, idle)
            origin != null -> {
                SourceDetails(origin.identity)
                PluginNote("请从独立渠道核对发布者公钥指纹。订阅后仍需单独确认安装和授权。", true)
            }
            sourcesPage -> {
                GaliaisTextField(url, { url = it; error = "" }, Modifier.fillMaxWidth().testTag("plugin-market-url"),
                    enabled = idle, label = { Text("HTTPS 目录地址") }, maxLines = 4, isError = url.trim().length > 2048)
                if (url.trim().length > 2048) PluginNote("来源地址不能超过 2048 个字符", true)
                CompactActionButton("打开签名目录或插件文件", enabled = idle, icon = GaliaisIcons.File,
                    onClick = { file.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) })
                if (sources.isNotEmpty()) SectionLabel("已订阅 · ${sources.size}")
                sources.forEach { item ->
                    CrispCard {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            SourceDetails(item)
                            CompactActionButton("取消订阅", enabled = idle, danger = true, onClick = {
                                confirm = MarketConfirmation("取消订阅", "将停止此来源的自动更新，已安装插件会保留。") {
                                    runAction("移除来源") { catalog = request("remove", jsonOf("sourceId" to item.getString("id"))) }
                                }
                            })
                        }
                    }
                }
            }
            else -> {
                if (sources.isEmpty()) {
                    PluginNote("从受信的 HTTPS 目录或本地签名文件添加插件。市场不会自动订阅第三方来源。")
                    if (error.isNotEmpty()) CompactActionButton("重试", enabled = idle, onClick = {
                        runAction("加载市场") { catalog = request("list") }
                    })
                } else {
                    SearchBar(query, { query = it }, "搜索插件、作者或来源")
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        SelectableChip("可更新", selected = updatesOnly, enabled = idle, onClick = { updatesOnly = !updatesOnly })
                        CompactActionButton("刷新目录", enabled = idle, onClick = {
                            runAction("检查更新") { catalog = request("refresh") }
                        })
                        CompactActionButton("执行自动更新", enabled = idle, onClick = { runAction("更新已授权的插件") {
                            val next = request("update")
                            catalog = next
                            val rows = next.arr("results").objects()
                            notice = rows.joinToString("\n") {
                                it.getString("id") + " · " + when (it.optString("status")) {
                                    "updated" -> "已更新"
                                    "current" -> "已是最新版本"
                                    else -> it.optString("error", "已跳过")
                                }
                            }.ifBlank { "尚未为插件开启自动更新" }
                            if (rows.any { it.optString("status") == "updated" }) app.extensions.refreshHostPlugins()
                        } })
                    }
                    sources.filter { it.optString("error").isNotBlank() }.forEach {
                        PluginNote(it.optString("name") + " · " + it.optString("error"), true)
                    }
                    if (plugins.isEmpty()) PluginNote("没有符合条件的插件")
                    plugins.take(count).forEach { item ->
                        val id = item.getString("id")
                        val sid = item.getString("sourceId")
                        key(sid, id) {
                            MarketListing(item, idle, { version ->
                                runAction("预检版本") {
                                    val request = jsonOf("pluginId" to id, "sourceId" to sid, "version" to version)
                                    val result = preview(request)
                                    gate.verify(current, result)
                                    check(result.trusted && result.sourceId == sid && result.manifest.id == id &&
                                        result.manifest.version == version && result.fingerprint == item.optString("fingerprint")) {
                                        "来源或版本已变化，请刷新目录"
                                    }
                                    selected = result.initialSelection
                                    review = result
                                }
                            }) { enabled ->
                                fun updatePolicy() = runAction("保存更新策略") {
                                    catalog = request("policy", jsonOf("pluginId" to id, "sourceId" to sid, "enabled" to enabled))
                                }
                                if (!enabled) updatePolicy()
                                else confirm = MarketConfirmation("开启自动更新", "仅在空闲时安装同一来源的新版本。权限或运行方式变化时仍需手动确认。", ::updatePolicy)
                            }
                        }
                    }
                    if (plugins.size > count) CompactActionButton("加载更多", onClick = { count += 12 })
                }
            }
        }
        confirm?.let { dialog ->
            GaliaisAlertDialog(dialog.title, { confirm = null }, "确认", confirmEnabled = idle, onConfirm = {
                if (dialog === confirm && idle) {
                    confirm = null
                    dialog.action()
                }
            }) { PluginNote(dialog.detail) }
        }
    }
}

@Composable
private fun SourceDetails(item: JSONObject) {
    Text(item.getString("name"), style = SolTheme.typography.titleSmall, color = G.ink)
    PluginNote(item.getString("id") + " · " + item.getInt("count") + " 个插件")
    SelectionContainer { PluginNote(item.cleanStr("url") ?: "本地签名文件") }
    SectionLabel("发布者公钥 · SHA-256")
    SelectionContainer { PluginNote(item.getString("fingerprint")) }
    item.optString("error").takeIf { it.isNotEmpty() }?.let { PluginNote(it, true) }
}

@Composable
private fun MarketListing(item: JSONObject, idle: Boolean, preview: (String) -> Unit, policy: (Boolean) -> Unit) {
    val current = item.optString("installedVersion")
    val newest = item.getString("version")
    var versions by remember { mutableStateOf(false) }
    CrispCard {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(item.getString("name"), style = SolTheme.typography.titleSmall, color = G.ink)
            PluginNote(item.getString("id") + " · " + item.getString("sourceId"))
            item.optString("description").takeIf(String::isNotEmpty)?.let { PluginNote(it) }
            PluginNote(if (current.isEmpty()) "最新 $newest" else "已安装 $current · 最新 $newest")
            val history = item.arr("versions").strings().distinct().filter { it.isNotBlank() && it != newest }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                CompactActionButton(if (item.optBoolean("updateAvailable")) "预检更新" else "查看版本",
                    enabled = idle, primary = true, onClick = { preview(newest) })
                if (history.isNotEmpty()) CompactActionButton(if (versions) "收起版本" else "历史版本",
                    enabled = idle, onClick = { versions = !versions })
            }
            if (versions) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                history.forEach { version ->
                    SelectableChip(version, version == current, { preview(version) }, enabled = idle)
                }
            }
            if (current.isNotBlank()) {
                val auto = item.optBoolean("autoUpdate")
                val canEnable = item.optBoolean("canAutoUpdate")
                SettingsToggleRow("自动更新", item.optString("blockedReason").ifBlank { "更新前自动保存源码快照" },
                    auto, policy, enabled = idle && (auto || canEnable))
            }
        }
    }
}
