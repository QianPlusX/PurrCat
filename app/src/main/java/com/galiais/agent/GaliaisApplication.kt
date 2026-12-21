package com.galiais.agent

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.UserManager
import android.util.Log
import com.galiais.agent.engine.AgentProfileManager
import com.galiais.agent.engine.AppSettings
import com.galiais.agent.engine.ComputerUseRepository
import com.galiais.agent.engine.ConversationRepository
import com.galiais.agent.engine.EnvSshRepository
import com.galiais.agent.engine.ExtensionRepository
import com.galiais.agent.engine.HostOperationsRepository
import com.galiais.agent.engine.LinuxEnvManager
import com.galiais.agent.engine.MemoryRepository
import com.galiais.agent.engine.RemoteConnectionRepository
import com.galiais.agent.engine.RuntimeClient
import com.galiais.agent.engine.SuperAgentCoordinator
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.engine.ToolchainRepository
import com.galiais.agent.engine.UsbPcBridgeReceiver
import com.galiais.agent.engine.browser.InAppBrowserEngine
import com.galiais.agent.engine.debug.DebugToolboxRepository
import com.galiais.agent.engine.magpie.MagpieRepository
import com.galiais.agent.engine.fs.PasswordVault
import com.galiais.agent.engine.fs.RemoteStorageStore
import com.galiais.agent.engine.fs.RemoteVfsClient
import com.galiais.agent.engine.fs.UnifiedFileRepository
import com.galiais.agent.engine.fs.recheckExternalGrants
import com.galiais.agent.engine.mobile.DevFloatingToolsController
import com.galiais.agent.engine.mobile.MobileUseEngine
import com.galiais.agent.engine.server.MobileServerCoordinator
import com.galiais.agent.island.DynamicIslandCoordinator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 线程安全且禁止同线程循环重入的惰性单例委托：
 * Kotlin 标准库 `SynchronizedLazyImpl` 基于可重入 `synchronized` 锁，若初始化链路出现隐式环路
 * （例如 A.init 同步访问 B，B 又依赖 A），会静默构造出两个 A 实例并导致事件/委派被双倍消费。
 * 此委托在检测到同线程重入时立即 fail-fast 抛出异常，从机制上杜绝僵尸双实例。
 */
internal fun <T> nonReentrantLazy(name: String, initializer: () -> T): Lazy<T> =
    NonReentrantSynchronizedLazy(name, initializer)

private object UninitializedLazyValue

private class NonReentrantSynchronizedLazy<out T>(
    private val name: String,
    initializer: () -> T,
) : Lazy<T> {
    private var initializer: (() -> T)? = initializer
    @Volatile private var _value: Any? = UninitializedLazyValue
    private var initializing = false
    private val lock = Any()

    @Suppress("UNCHECKED_CAST")
    override val value: T
        get() {
            val v1 = _value
            if (v1 !== UninitializedLazyValue) return v1 as T
            return synchronized(lock) {
                val v2 = _value
                if (v2 !== UninitializedLazyValue) return@synchronized v2 as T
                check(!initializing) { "检测到循环依赖重入初始化：$name" }
                initializing = true
                try {
                    val typed = initializer!!()
                    _value = typed
                    initializer = null
                    typed
                } finally {
                    initializing = false
                }
            }
        }

    override fun isInitialized(): Boolean = _value !== UninitializedLazyValue
}

class GaliaisApplication : Application() {
    val settings: AppSettings by nonReentrantLazy("settings") { AppSettings(this) }
    val runtime: RuntimeClient by nonReentrantLazy("runtime") { RuntimeClient(this) }
    val conversations: ConversationRepository by nonReentrantLazy("conversations") { ConversationRepository(runtime, settings) }
    val fileManager: UnifiedFileRepository by nonReentrantLazy("fileManager") { UnifiedFileRepository(this, runtime, settings) }
    val mobileUse: MobileUseEngine by nonReentrantLazy("mobileUse") {
        MobileUseEngine(
            app = this,
            runtime = runtime,
            settings = settings,
            fileManager = fileManager,
            agentBusyFlow = conversations.updateBlockedFlow,
            onNotify = { conversations.notify(it) },
        )
    }
    val computerUse: ComputerUseRepository by nonReentrantLazy("computerUse") { ComputerUseRepository(runtime) { conversations.notify(it) } }
    val toolchains: ToolchainRepository by nonReentrantLazy("toolchains") { ToolchainRepository(runtime, settings) { conversations.notify(it) } }
    val extensions: ExtensionRepository by nonReentrantLazy("extensions") { conversations.extensions }
    val memory: MemoryRepository by nonReentrantLazy("memory") { extensions.memory }
    val hostOps: HostOperationsRepository by nonReentrantLazy("hostOps") { HostOperationsRepository(this, runtime) }
    val envSsh: EnvSshRepository by nonReentrantLazy("envSsh") { conversations.envSsh }
    val remoteConnections: RemoteConnectionRepository get() = conversations.desktops
    val superAgent: SuperAgentCoordinator by nonReentrantLazy("superAgent") { conversations.superAgent }
    val linuxEnvs: LinuxEnvManager by nonReentrantLazy("linuxEnvs") { LinuxEnvManager(this, runtime, settings) { conversations.notify(it) } }
    val agentProfiles: AgentProfileManager by nonReentrantLazy("agentProfiles") { AgentProfileManager(this, runtime, settings, conversations) }
    val dynamicIsland: DynamicIslandCoordinator by nonReentrantLazy("dynamicIsland") { DynamicIslandCoordinator(this, settings, conversations) }
    val debugToolbox: DebugToolboxRepository by nonReentrantLazy("debugToolbox") { DebugToolboxRepository(this) }
    val mobileServers: MobileServerCoordinator by nonReentrantLazy("mobileServers") { MobileServerCoordinator.get(this) }
    val magpie: MagpieRepository by nonReentrantLazy("magpie") { MagpieRepository(this, settings, runtime) }
    val remoteStorageStore: RemoteStorageStore by nonReentrantLazy("remoteStorageStore") { RemoteStorageStore(File(filesDir, "remote-mounts.json")) }
    val remoteVfs: RemoteVfsClient by nonReentrantLazy("remoteVfs") { RemoteVfsClient(envSsh, File(cacheDir, "remote-vfs")) }
    val passwordVault: PasswordVault by nonReentrantLazy("passwordVault") { PasswordVault(File(filesDir, "archive-passwords.json")) }
    val devFloatingTools: DevFloatingToolsController by nonReentrantLazy("devFloatingTools") { DevFloatingToolsController(this) }
    private val _inAppBrowserVisible = kotlinx.coroutines.flow.MutableStateFlow(false)
    val inAppBrowserVisible: kotlinx.coroutines.flow.StateFlow<Boolean> = _inAppBrowserVisible
    private val inAppBrowserLazy: Lazy<InAppBrowserEngine> = nonReentrantLazy("inAppBrowser") {
        InAppBrowserEngine(this) { vis -> _inAppBrowserVisible.value = vis }
    }
    val inAppBrowser: InAppBrowserEngine by inAppBrowserLazy
    internal fun inAppBrowserIfInitialized(): InAppBrowserEngine? =
        if (inAppBrowserLazy.isInitialized()) inAppBrowser else null
    fun openInAppBrowser(port: Int? = null, url: String? = null) {
        when {
            port != null -> inAppBrowser.openWithPort(port)
            !url.isNullOrBlank() -> inAppBrowser.openWithUrl(url)
            else -> inAppBrowser.setVisible(true)
        }
    }
    private val ceInitialized = AtomicBoolean(false)
    internal val yarnIconsEnabled: Boolean
        get() {
            val theme = if (ceInitialized.get()) settings.state.value.theme else ThemeConfig.DEFAULT
            return theme.illustrationStyle == ThemeConfig.YARN_CAT
        }
    internal val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        installLocalCrashAndExitTelemetry()
        fun isUnlocked() = runCatching { getSystemService(UserManager::class.java)?.isUserUnlocked == true }.getOrDefault(false)
        if (isUnlocked()) {
            initializeCredentialEncryptedComponents()
        } else {
            // 系统化常驻模式在锁屏解锁前被拉起时，延后到 ACTION_USER_UNLOCKED 再访问 CE 存储，防止直启崩溃。
            val unlockReceiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action == Intent.ACTION_USER_UNLOCKED) finish()
                }

                fun finish() {
                    runCatching { unregisterReceiver(this) }
                    initializeCredentialEncryptedComponents()
                }
            }
            val filter = IntentFilter(Intent.ACTION_USER_UNLOCKED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(unlockReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(unlockReceiver, filter)
            }
            if (isUnlocked()) unlockReceiver.finish()
        }
    }

    private fun initializeCredentialEncryptedComponents() {
        if (!ceInitialized.compareAndSet(false, true)) return
        cleanupStaleLeases()
        // 后台异步修剪超额文件预览暂存与过期临时包，避免阻塞冷启动同时根治 cache/file-viewer 失控膨胀
        kotlin.concurrent.thread(start = true, isDaemon = true, name = "galiais-cache-prune") {
            runCatching { LinuxRuntime.pruneTransientAppCaches(this@GaliaisApplication) }
            runCatching {
                com.galiais.agent.ui.SyntaxHighlight.reloadCustomGrammars(
                    listOf(
                        File(filesDir, "syntaxes"),
                        File(filesDir, "linux/home/agent/workspace/.galiais/syntaxes"),
                    ),
                )
            }
        }
        runtime.bind()
        if (settings.state.value.runtimeMode == com.galiais.agent.engine.RUNTIME_MODE_ROOT) {
            runtime.probeRoot()
        }
        if (settings.state.value.mobileUse.enabled) {
            mobileUse.onAppStarted()
        }
        if (settings.state.value.linuxEnvs.any { it.backup.enabled }) linuxEnvs.toString()
        conversations.toString() // 立即开始订阅运行服务事件
        dynamicIsland.toString() // 启动灵动岛 / 实时更新协调器
        magpie.ensureProviderConfigured() // 内置 magpie 网关：服务商默认出现且随环境自动启动
        appScope.launch {
            dynamicIsland.isAppForeground.collect { fg ->
                runtime.setAppForeground(fg)
                if (fg) launch {
                    if (settings.state.value.mobileUse.enabled) {
                        runCatching { mobileUse.onAppResumed() }
                    }
                    try {
                        recheckExternalGrants()
                    } catch (cancel: kotlinx.coroutines.CancellationException) {
                        throw cancel
                    } catch (failure: Exception) {
                        Log.w("GALIAIS", "无法核对外部目录权限", failure)
                        conversations.notify("无法核对外部目录权限，请检查系统授权")
                    }
                }
            }
        }
        appScope.launch {
            settings.state.map { it.theme.illustrationStyle }.distinctUntilChanged().drop(1).collect {
                RuntimeQuickTileService.requestRefresh(this@GaliaisApplication)
                VmRuntimeService.refreshStatusIcon()
            }
        }
        registerUsbAutoDetectReceiver()
    }

    private fun registerUsbAutoDetectReceiver() {
        runCatching {
            val filter = IntentFilter().apply {
                addAction(UsbPcBridgeReceiver.ACTION_USB_STATE)
                addAction(Intent.ACTION_POWER_CONNECTED)
            }
            val receiver = UsbPcBridgeReceiver()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
        }.onFailure {
            Log.w("GaliaisApp", "注册 USB 插线自动识别监听失败: ${it.message}")
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_UI_HIDDEN) {
            val aggressive = level >= TRIM_MEMORY_BACKGROUND
            runCatching { com.galiais.agent.ui.ArtifactWebViewPool.clear() }
            runCatching { com.galiais.agent.ui.clearThemeBackdropCache() }
            runCatching { com.galiais.agent.ui.trimMessageBitmapCache(aggressive) }
            runCatching { com.galiais.agent.ui.files.trimFileThumbnailCache(aggressive) }
            runCatching { com.galiais.agent.ui.clearMarkdownDocCache() }
            runCatching { com.galiais.agent.ui.trimUsageScreenCache() }
            runCatching { com.galiais.agent.ui.ChatTimelinePrepCache.trimMemory(aggressive) }
        }
        // 系统内存吃紧时自动恢复运行环境；服务进程本身被杀走 START_STICKY 目标状态恢复。
        if (level >= TRIM_MEMORY_COMPLETE) {
            runCatching { runtime.requestLowMemoryRecovery() }
        }
    }

    private fun installLocalCrashAndExitTelemetry() {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val dir = File(filesDir, "crash-reports").apply { mkdirs() }
                val ts = System.currentTimeMillis()
                val report = buildString {
                    appendLine("ts=$ts thread=${thread.name} pid=${android.os.Process.myPid()} version=${BuildConfig.VERSION_NAME}(${BuildConfig.VERSION_CODE})")
                    appendLine(Log.getStackTraceString(throwable).take(32_768))
                }
                File(dir, "crash-$ts.log").writeText(report)
                dir.listFiles { f -> f.isFile && f.name.startsWith("crash-") }
                    ?.sortedByDescending { it.lastModified() }
                    ?.drop(10)
                    ?.forEach { runCatching { it.delete() } }
            }
            prev?.uncaughtException(thread, throwable)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            kotlin.concurrent.thread(start = true, isDaemon = true, name = "galiais-exit-info") {
                runCatching {
                    val am = getSystemService(android.app.ActivityManager::class.java) ?: return@runCatching
                    val exits = am.getHistoricalProcessExitReasons(packageName, 0, 8)
                    if (exits.isNotEmpty()) {
                        val dir = File(filesDir, "crash-reports").apply { mkdirs() }
                        val summary = exits.joinToString("\n") { info ->
                            "ts=${info.timestamp} pid=${info.pid} reason=${info.reason} status=${info.status} pssKb=${info.pss} rssKb=${info.rss} desc=${info.description.orEmpty().take(240)}"
                        }
                        File(dir, "exit-reasons.log").writeText(summary)
                    }
                }
            }
        }
    }

    private fun cleanupStaleLeases() {
        val cutoff = System.currentTimeMillis() - 60_000L
        filesDir.listFiles { file ->
            file.isFile && file.name.startsWith("root-session-") && file.name.endsWith(".lease") && file.lastModified() < cutoff
        }?.forEach { runCatching { it.delete() } }
    }
}
