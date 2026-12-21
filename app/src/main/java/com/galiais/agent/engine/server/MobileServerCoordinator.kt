package com.galiais.agent.engine.server

import com.galiais.agent.BuildConfig.APP_NAME
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.fs.FileScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

data class MobileServerSnapshot(
    val mcpRunning: Boolean = false, val mcpPort: Int = 0, val mcpUrls: List<String> = emptyList(),
    val authEnabled: Boolean = true, val clientCount: Int = 0,
    val webRunning: Boolean = false, val webPort: Int = 0, val webUrls: List<String> = emptyList(),
    val pairingCode: String = "", val devices: List<PairedWebDevice> = emptyList(),
    val quickTransfers: List<QuickTransferItem> = emptyList(),
    val droppedItems: List<DropReceivedItem> = emptyList(),
    val webReadOnly: Boolean = false,
    val webBindLan: Boolean = true,
    val keepAliveBall: Boolean = false,
)

class MobileServerCoordinator(private val app: GaliaisApplication) {
    val aclStore = McpAclStore(File(app.filesDir, "mobile-server/mcp-tokens.json"))
    val mcpServer = GaliaisMcpServer(aclStore, AndroidMcpHostBridge(app))
    val mediaServer = LocalMediaStreamServer()
    private val mounts = listOf(FileScope.LINUX_WORKSPACE, FileScope.ANDROID_STORAGE).map { scope ->
        WebMount(scope.id, scope.label, File(app.fileManager.physicalPathFor(scope, scope.defaultRoot)), scope.defaultRoot)
    }
    private val clipboard get() = app.getSystemService(ClipboardManager::class.java)
    val webServer = LanWebManagerServer(mounts,
        assetLoader = { name -> app.assets.open(name).use { it.readBytes() } },
        tempDir = File(app.cacheDir, "mobile-server"),
        bookmarks = { JSONArray(app.fileManager.bookmarks.value.filter { bookmark ->
            mounts.any { mount -> mount.id == bookmark.scope.id && File(bookmark.path).inside(File(mount.defaultRoot)) }
        }.map { it.toJson().put("label", it.title) }) },
        clipboardRead = { runBlocking(Dispatchers.Main.immediate) {
            clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
        } },
        clipboardWrite = { text -> runBlocking(Dispatchers.Main.immediate) {
            clipboard?.setPrimaryClip(ClipData.newPlainText(APP_NAME, text))
        } },
        deviceLabel = {
            listOf(Build.MANUFACTURER, Build.MODEL)
                .map { it.orEmpty().trim() }
                .filter { it.isNotEmpty() }
                .distinct()
                .joinToString(" ")
                .ifBlank { APP_NAME }
        },
        mcpStatus = { (mcpServer.port > 0) to mcpServer.port },
        onDropReceived = { rec ->
            app.conversations.notify("投递箱收到${if (rec.kind == "text") "文本" else "文件"}：${rec.name}")
        },
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val addresses = MutableStateFlow(listOf("127.0.0.1"))
    private val binding = MutableStateFlow(false to true)
    private val mcp = combine(mcpServer.boundPort, aclStore.configFlow, aclStore.tokens) { port, cfg, tokens ->
        MobileServerSnapshot(mcpRunning = port > 0, mcpPort = port, authEnabled = cfg.authEnabled,
            clientCount = tokens.size, keepAliveBall = cfg.keepAliveBall)
    }
    private val webCore = combine(webServer.boundPort, webServer.pairingCodes, webServer.devices, webServer.quickTransfers) { port, code, devices, shares ->
        MobileServerSnapshot(webRunning = port > 0, webPort = port, pairingCode = code, devices = devices, quickTransfers = shares)
    }
    private val web = combine(webCore, webServer.droppedItems, webServer.readOnly) { base, drops, ro ->
        base.copy(droppedItems = drops, webReadOnly = ro)
    }
    val snapshot = combine(mcp, web, addresses, binding) { m, w, ips, lan ->
        fun urls(port: Int, localNetwork: Boolean, path: String) = if (port == 0) emptyList() else
            (if (localNetwork) ips else listOf("127.0.0.1")).map { "http://$it:$port$path" }
        m.copy(
            mcpUrls = urls(m.mcpPort, lan.first, "/mcp"),
            webUrls = urls(w.webPort, lan.second, "/"),
            webRunning = w.webRunning,
            webPort = w.webPort,
            pairingCode = w.pairingCode,
            devices = w.devices,
            quickTransfers = w.quickTransfers,
            droppedItems = w.droppedItems,
            webReadOnly = w.webReadOnly,
            webBindLan = lan.second,
        )
    }.stateIn(scope, SharingStarted.Eagerly, MobileServerSnapshot(authEnabled = aclStore.config.authEnabled))

    init {
        instance = this
        scope.launch {
            while (true) {
                if (webServer.port > 0 || mcpServer.port > 0) {
                    addresses.value = (lanAddresses() + "127.0.0.1").distinct()
                    webServer.pruneShares()
                }
                delay(15_000)
            }
        }
    }

    fun startMcp() = command(MobileServerService.START_MCP)
    fun startWeb(port: Int = 18766, bindLan: Boolean = true) {
        require(port in 0..65535)
        val intent = Intent(app, MobileServerService::class.java).setAction(MobileServerService.START_WEB)
            .putExtra("port", port).putExtra("bindLan", bindLan)
        app.startForegroundService(intent)
    }
    fun stopMcp() = command(MobileServerService.STOP_MCP)
    fun stopWeb() = command(MobileServerService.STOP_WEB)
    fun stopAll() = command(MobileServerService.STOP_ALL)
    private fun command(action: String) {
        app.startForegroundService(Intent(app, MobileServerService::class.java).setAction(action))
    }
    internal fun runMcp() {
        if (mcpServer.port != 0) return
        val cfg = aclStore.config
        mcpServer.start(cfg.port, cfg.bindLan)
        binding.value = cfg.bindLan to binding.value.second
        addresses.value = (lanAddresses() + "127.0.0.1").distinct()
    }
    internal fun runWeb(port: Int, bindLan: Boolean) {
        if (webServer.port != 0) return
        webServer.start(port, bindLan)
        binding.value = binding.value.first to bindLan
        addresses.value = (lanAddresses() + "127.0.0.1").distinct()
    }
    internal fun shutdown() { mcpServer.stop(); webServer.stop(); mediaServer.stop() }

    companion object {
        @Volatile private var instance: MobileServerCoordinator? = null
        @Synchronized fun get(app: GaliaisApplication): MobileServerCoordinator = instance ?: MobileServerCoordinator(app)
        fun lanAddresses(): List<String> = runCatching {
            NetworkInterface.getNetworkInterfaces()?.asSequence().orEmpty().filter { it.isUp && !it.isLoopback }
                .flatMap { it.inetAddresses.asSequence() }.filterIsInstance<Inet4Address>()
                .filterNot { it.isLoopbackAddress || it.isLinkLocalAddress }.mapNotNull { it.hostAddress }.distinct().toList()
        }.getOrDefault(emptyList())
    }
}
