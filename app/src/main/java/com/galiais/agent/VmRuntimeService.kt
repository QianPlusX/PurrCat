package com.galiais.agent

import com.galiais.agent.BuildConfig.APP_NAME
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.system.Os
import com.galiais.agent.engine.Decision
import com.galiais.agent.engine.nativeProfileMuxChannel
import com.galiais.agent.engine.PendingRequest
import com.galiais.agent.island.DynamicIslandNotificationAdapter
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RUNTIME_MODE_ROOT
import com.galiais.agent.engine.WorkspaceArchive
import org.json.JSONObject
import java.io.File
import java.io.Reader
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import com.galiais.sol.SolAction
import com.galiais.sol.SolOperation
import com.galiais.sol.SolPhase
import com.galiais.sol.SolRequestGate
import com.galiais.sol.SolRuntime
import com.galiais.sol.SolTokens

/**
 * 本地运行环境前台服务（支持 Root 原生 chroot 优先 + 免 Root PRoot 双模式，含实时配置进度上报）。
 */
class VmRuntimeService : Service() {
    companion object {
        const val START = "com.galiais.agent.START_RUNTIME"
        const val STOP = "com.galiais.agent.STOP_RUNTIME"
        const val STANDBY = "com.galiais.agent.STANDBY_RUNTIME"
        const val EXIT_STANDBY = "com.galiais.agent.EXIT_STANDBY"
        const val RESTART = "com.galiais.agent.RESTART_RUNTIME"
        internal const val MAX_ACTIVE_TURN_WAKELOCK_MS = 2 * 60 * 60 * 1000L
        const val MAINTAIN = "com.galiais.agent.MAINTAIN_RUNTIME"
        const val APPROVE_REQ = "com.galiais.agent.APPROVE_REQ"
        const val DENY_REQ = "com.galiais.agent.DENY_REQ"
        const val EXTRA_OPERATION = "operation"
        const val EXTRA_DELETE_CACHE = "deleteCache"
        const val EXTRA_RESTART = "restart"
        const val EXTRA_MODE = "mode"
        const val EXTRA_FORCE_STOP = "forceStop"
        const val EXTRA_RESTART_UPDATED_RUNTIME = "restartUpdatedRuntime"
        const val EXTRA_ENGINE = "engine"
        const val EXTRA_CONVERSATION_ID = "approvalConversationId"
        const val EXTRA_REQ_ID = "reqId"
        const val EXTRA_APPROVAL_INSTANCE = "approvalInstance"
        const val OP_RESET_VM = "reset-vm"
        const val OP_DELETE_ALL = "delete-all"
        const val OP_RESTORE_LEGACY = "restore-legacy-backup"
        const val APPROVAL_CHANNEL = "agent-approvals"
        const val APPROVAL_NOTIFICATION = 3
        internal const val CHANNEL = "linux-runtime"
        private const val NOTIFICATION = 2
        private const val RUNTIME_ASSETS = "galiais/runtime"
        private const val MAXIMUM_EVENTS = 8192
        private const val MAXIMUM_EVENT_BYTES = 16 * 1024 * 1024
        private const val GUEST_NODE = "/opt/galiais-codex/usr/lib/chatgpt/resources/node"
        private const val GUEST_MUX = "/opt/galiais-codex/android/guest-mux.mjs"
        internal const val EXTRA_SURFACE_REVISION = "runtimeRevision"
        private val surfaceIds = AtomicLong(System.nanoTime())

        /** Tile and notification callbacks arrive on the main thread. Never toggle a newer runtime. */
        internal fun surfaceAction(revision: Long, command: String) {
            val service = activeInstance ?: return
            if (service.destroyed.get() || service.stopping.get() || service.maintaining ||
                service.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) return
            val phase = SolPhase.of(service.state)
            val permitted = when (command) {
                START -> phase.action == SolAction.START && !service.busy
                STOP -> phase.action == SolAction.STOP
                EXIT_STANDBY -> phase == SolPhase.STANDBY
                else -> false
            }
            if (!permitted || revision != service.surfaceRevision ||
                !service.surfaceRequests.claim(revision, android.os.SystemClock.elapsedRealtime())) return
            try {
                when (command) {
                    START -> service.startForegroundService(Intent(service, VmRuntimeService::class.java)
                        .setAction(START).putExtra(EXTRA_SURFACE_REVISION, revision))
                    STOP -> service.requestStop()
                    EXIT_STANDBY -> service.requestExitStandby()
                }
            } catch (error: RuntimeException) {
                service.surfaceRequests.failed(revision)
                android.util.Log.w("GALIAIS", "系统入口未能执行运行操作", error)
                android.widget.Toast.makeText(service, "请打开应用重试", android.widget.Toast.LENGTH_SHORT).show()
            }
        }

        @Volatile private var activeInstance: VmRuntimeService? = null

        /** 只更新仍在显示的运行通知，保留当前进度、操作和唤醒提示。 */
        internal fun refreshStatusIcon() {
            val service = activeInstance ?: return
            if (service.destroyed.get() || !service.startedByCommand) return
            runCatching {
                val manager = service.getSystemService(NotificationManager::class.java)
                val current = manager.activeNotifications.firstOrNull { it.id == NOTIFICATION && it.tag == null }
                    ?: return
                val updated = Notification.Builder.recoverBuilder(service, current.notification)
                    .setSmallIcon(service.statusIcon())
                    .setOnlyAlertOnce(true)
                    .build()
                manager.notify(NOTIFICATION, updated)
            }
        }

        /** 同进程内直接请求停止正在运行的运行服务，避免 Android 12+ 后台调用 startService() 抛出异常。 */
        fun requestStopIfRunning(): Boolean {
            val instance = activeInstance ?: return false
            instance.main.post { instance.requestStop(exitStandby = false) }
            return true
        }

        /** 同进程内仅在服务已处于 started+standby 前台态时走快捷路径，避免绕过 onStartCommand 导致非 started 绑定服务缺失 START_STICKY。 */
        fun requestStartIfRunning(mode: String? = null): Boolean {
            val instance = activeInstance ?: return false
            if (instance.destroyed.get() || !instance.startedByCommand || instance.state != "standby") return false
            instance.main.post {
                if (instance.destroyed.get() || !instance.startedByCommand) return@post
                if (!instance.busy && instance.state == "standby") {
                    instance.exitStandbyRequested.set(false)
                    instance.beginRun(mode ?: instance.settings.effectiveRuntimeMode)
                }
            }
            return true
        }

        /** 同进程内请求彻底退出待命常驻前台服务。 */
        fun requestExitStandbyIfRunning(): Boolean {
            val instance = activeInstance ?: return false
            instance.main.post { instance.requestExitStandby() }
            return true
        }
    }

    /** 同进程 LocalBinder 直接传递的结构化运行时事件包，避免每次事件都在主线程反复序列化与 JSONObject 重解析。 */
    sealed interface RuntimePacket {
        val approxBytes: Int
        data class State(
            val state: String,
            val message: String,
            val engineInfo: JSONObject?,
            val reattached: Boolean,
            val mode: String,
            val progress: Float?,
            val stepIndex: Int,
            val stepTotal: Int,
            val stepLabel: String,
            val firstTimeSetup: Boolean,
            val operation: SolOperation?,
            val revision: Long,
            val serial: Long,
        ) : RuntimePacket {
            override val approxBytes: Int get() = 256
        }

        data class Engine(
            val engineName: String,
            val data: JSONObject,
            override val approxBytes: Int = 512,
        ) : RuntimePacket
    }

    inner class LocalBinder : Binder() { val runtime: VmRuntimeService get() = this@VmRuntimeService }
    internal val worker = Executors.newSingleThreadExecutor()
    private val hardeningExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "galiais-root-harden").apply { isDaemon = true }
    }
    internal val main = Handler(Looper.getMainLooper())
    private val cancelled = AtomicBoolean(false)
    private val stopping = AtomicBoolean(false)
    private val exitStandbyRequested = AtomicBoolean(false)
    internal val destroyed = AtomicBoolean(false)
    private val surfaceRequests = SolRequestGate()
    @Volatile internal var surfaceRevision = surfaceIds.incrementAndGet()
    @Volatile internal var surfaceOperation: SolOperation? = null
    private var snapshotSerial = 0L
    private val lifecycleGen = AtomicLong(0L)
    @Volatile private var startedByCommand = false
    private var pendingNotifyRunnable: Runnable? = null
    private val observers = CopyOnWriteArraySet<(RuntimePacket) -> Unit>()
    private val reloadingChannels = CopyOnWriteArraySet<String>()
    private val recoveringChannels = CopyOnWriteArraySet<String>()
    private val events = ArrayDeque<RuntimePacket>()
    private val serverRequests = linkedMapOf<String, Pair<String, JSONObject>>()
    private var serverRequestBytes = 0
    private var eventBytes = 0
    private var drainScheduled = false
    @Volatile private var command: ManagedProcess? = null
    @Volatile private var engine: CliRpcConnection? = null
    @Volatile private var claude: CliRpcConnection? = null
    @Volatile private var gateway: CliRpcConnection? = null
    @Volatile internal var agentHub: CliRpcConnection? = null
    private val profileConnections = java.util.concurrent.ConcurrentHashMap<String, CliRpcConnection>()
    @Volatile internal var busy = false
    @Volatile internal var maintaining = false
    @Volatile internal var pendingMaintenance: Intent? = null
    @Volatile private var pendingRestartMode: String? = null
    @Volatile internal var resetBackupReady = false
    @Volatile var activeMode = RUNTIME_MODE_ROOT
        internal set
    @Volatile var reattached = false
        private set
    @Volatile var firstTimeSetup = false
        internal set
    @Volatile var progress: Float? = null
        private set
    @Volatile var stepIndex = 0
        private set
    @Volatile var stepTotal = 0
        private set
    @Volatile var stepLabel = ""
        private set
    @Volatile var state = "stopped"
        private set
    @Volatile var message = "运行环境已停止"
        private set
    @Volatile var engineInfo: String? = null
        private set
    @Volatile var codexVersion: String? = null
        private set
    private val lockSync = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var turnWakeLock: PowerManager.WakeLock? = null
    private var turnWifiLock: WifiManager.WifiLock? = null
    @Volatile private var activeTurnRunning = false
    @Volatile private var screenOff = false
    @Volatile private var appForeground = true
    private val hubAutoHealing = AtomicBoolean(false)
    private val selfHeal = VmRuntimeSelfHeal(
        worker = worker,
        onMain = main::post,
        shouldHeal = { VmRuntimeSelfHeal.shouldHeal(settings.keepRuntimeOnExit, settings.residentStandby, readTargetState()) },
        isStopping = stopping::get, isDestroyed = destroyed::get,
        isReady = { state == "ready" }, isMaintaining = { maintaining },
        isCurrentHub = { agentHub === it },
        closeHub = { it.close() }, onHubFailure = ::hubDisconnected,
        updateStatus = { update(state, it, progress = progress) },
        reloadEngine = ::reloadSingleEngine,
        onEngineEvent = ::engineEvent,
    )
    private var screenReceiverRegistered = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    internal fun acquireStartupWakeLock(tag: String) {
        synchronized(lockSync) {
            runCatching {
                val wl = wakeLock ?: getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)
                    ?.also { it.setReferenceCounted(false); wakeLock = it }
                wl?.acquire(30 * 60 * 1000L)
            }
        }
    }

    internal fun releaseStartupWakeLock() {
        synchronized(lockSync) {
            runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
            wakeLock = null
        }
    }

    private fun releaseTurnLocks() {
        synchronized(lockSync) {
            runCatching { turnWakeLock?.let { if (it.isHeld) it.release() } }
            turnWakeLock = null
            runCatching { turnWifiLock?.let { if (it.isHeld) it.release() } }
            turnWifiLock = null
        }
    }

    private fun releaseAllPowerLocks() {
        synchronized(lockSync) {
            runCatching { wakeLock?.let { if (it.isHeld) it.release() } }
            wakeLock = null
            runCatching { turnWakeLock?.let { if (it.isHeld) it.release() } }
            turnWakeLock = null
            runCatching { turnWifiLock?.let { if (it.isHeld) it.release() } }
            turnWifiLock = null
        }
    }

    internal fun startForegroundSafely(text: String): Boolean =
        runCatching { startForeground(NOTIFICATION, notification(text)) }.isSuccess
    private val dnsSyncRunnable = Runnable {
        if (destroyed.get() || state != "ready" || stopping.get()) return@Runnable
        val mode = activeMode
        kotlin.concurrent.thread(isDaemon = true, name = "galiais-dns-sync") {
            runCatching { LinuxRuntime(this@VmRuntimeService, mode).syncResolvConf(installControl) }
        }
    }
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_TIMEZONE_CHANGED) {
                (application as? GaliaisApplication)?.linuxEnvs?.syncHostAlignedTimezonesAsync()
                return
            }
            val isOff = when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> true
                Intent.ACTION_SCREEN_ON -> false
                else -> return
            }
            screenOff = isOff
            broadcastPowerStateToMux()
            if (isOff && !activeTurnRunning && state == "ready") {
                // 熄屏且无活跃任务时强制确认所有 Android 唤醒锁与 Wi-Fi 锁已归零，允许 SoC 进入真深睡
                releaseAllPowerLocks()
            } else if (!isOff && state == "ready") {
                main.removeCallbacks(dnsSyncRunnable)
                main.postDelayed(dnsSyncRunnable, 1200L)
            }
        }
    }

    val isAndroidWakeLockHeld: Boolean
        get() = synchronized(lockSync) { wakeLock?.isHeld == true || turnWakeLock?.isHeld == true }
    val isWifiLockHeld: Boolean
        get() = synchronized(lockSync) { turnWifiLock?.isHeld == true }

    fun setAppForeground(foreground: Boolean) {
        if (appForeground == foreground) return
        appForeground = foreground
        broadcastPowerStateToMux()
    }

    /**
     * 前台恢复时的 hub 半开探活（对齐 Orca #5049）：连接层可能因 Doze/隧道闪断留下半开管道，
     * 不会收到 onclose；主动发 network/poke，超时即断开并复用 hubDisconnected 的保活重连路径。
     */
    fun probeAgentHub(timeoutMs: Long = 5_000): CompletableFuture<Boolean> = selfHeal.probeHub(agentHub, timeoutMs)

    private fun broadcastPowerStateToMux() {
        if (state != "ready" || stopping.get()) return
        val payload = JSONObject()
            .put("activeTurn", activeTurnRunning)
            .put("screenOff", screenOff)
            .put("appForeground", appForeground)
        val targets = listOfNotNull(engine, claude, agentHub, gateway) + profileConnections.values
        if (targets.isEmpty()) return
        worker.execute {
            targets.forEach { conn ->
                runCatching { conn.notify("galiais/powerState", payload) }
            }
        }
    }

    private fun targetStateFile(): File = File(filesDir, "runtime-target.state")

    private fun writeTargetState(target: String) {
        runCatching {
            val tmp = File(filesDir, "runtime-target.state.tmp")
            tmp.writeText("$target\n", Charsets.UTF_8)
            if (!tmp.renameTo(targetStateFile())) {
                targetStateFile().writeText("$target\n", Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun readTargetState(): String? = runCatching {
        val f = targetStateFile()
        if (!f.isFile) null else f.readText(Charsets.UTF_8).trim().takeIf { it in setOf("running", "standby", "stopped") }
    }.getOrNull()

    @Synchronized
    private fun cancelPendingNotificationUpdate() {
        pendingNotifyRunnable?.let { main.removeCallbacks(it) }
        pendingNotifyRunnable = null
    }

    private fun scheduleAsyncRootHardening(mode: String) {
        if (mode != RUNTIME_MODE_ROOT || !settings.keepRuntimeOnExit) return
        val expectedGen = lifecycleGen.get()
        val applyPolicy = settings.chrootSystemHardening
        val startGuard = settings.chrootPowerGuard
        val disablePhantom = settings.chrootDisablePhantomKiller
        runCatching {
            hardeningExecutor.execute {
                if (destroyed.get() || stopping.get() || lifecycleGen.get() != expectedGen || state != "ready") return@execute
                runCatching {
                    if (applyPolicy) {
                        RuntimeKeepAliveManager.applyRootSystemHardeningSync(
                            context = this@VmRuntimeService,
                            disablePhantomKiller = disablePhantom,
                            startPowerGuard = startGuard,
                        )
                    } else {
                        RuntimeKeepAliveManager.setRootSystemHardeningSync(
                            context = this@VmRuntimeService,
                            enabled = false,
                            disablePhantomKiller = disablePhantom,
                            startPowerGuard = startGuard,
                        )
                        if (startGuard && lifecycleGen.get() == expectedGen && !stopping.get()) {
                            RuntimeKeepAliveManager.setRootPowerGuardSync(this@VmRuntimeService, true)
                        }
                    }
                }
            }
        }
    }
    private var installControl = RunControl()
    private val processLock = Any()
    private data class QueuedSend(val lockId: String, var sent: Boolean = false)
    private val queuedSends = linkedMapOf<String, QueuedSend>()

    internal val settings get() = (application as GaliaisApplication).settings.state.value
    private fun linuxRoot(mode: String = activeMode) = File(filesDir, if (mode == RUNTIME_MODE_PROOT) "linux-proot" else "linux")
    private fun runScript(mode: String = activeMode) = if (mode == RUNTIME_MODE_PROOT) "run-proot.sh" else "run-linux.sh"
    private fun prepareScript(mode: String = activeMode) = if (mode == RUNTIME_MODE_PROOT) "prepare-proot-runtime.sh" else "prepare-vm-runtime.sh"

    private fun writeNativeLibMarker() {
        val partial = File(filesDir, "native-lib.path.part")
        partial.writeText(RuntimeCheckpoint.activeNativeDirectory(this, activeMode).absolutePath + "\n", Charsets.UTF_8)
        check(partial.renameTo(File(filesDir, "native-lib.path"))) { "无法保存运行组件路径" }
    }

    private fun sendIdentity(params: JSONObject): Pair<String, String> {
        val conversation = params.getString("conversationId")
        val message = params.getString("messageId")
        val lock = params.getString("lockId")
        require(listOf(conversation, message, lock).all { it.isNotBlank() && it.length <= 200 && !it.contains('\u0000') }) { "队列发送标识无效" }
        return JSONObject().put("conversation", conversation).put("message", message).toString() to lock
    }
    fun acquireQueuedSend(params: JSONObject): JSONObject = synchronized(queuedSends) {
        val (key, lock) = sendIdentity(params)
        val previous = queuedSends[key]
        if (previous != null) return@synchronized JSONObject().put("acquired", !previous.sent && previous.lockId == lock)
        check(queuedSends.values.count { !it.sent } < 64) { "待确认的队列发送过多，请先核对运行中的任务" }
        if (queuedSends.size >= 1024) queuedSends.entries.firstOrNull { it.value.sent }?.let { queuedSends.remove(it.key) }
        queuedSends[key] = QueuedSend(lock)
        JSONObject().put("acquired", true)
    }
    fun releaseQueuedSend(params: JSONObject) = synchronized(queuedSends) {
        val (key, lock) = sendIdentity(params)
        val current = queuedSends[key] ?: error("队列发送锁已失效")
        check(current.lockId == lock && !current.sent) { "队列发送锁不属于此操作" }
        if (params.getBoolean("sent")) current.sent = true else queuedSends.remove(key)
        Unit
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        activeMode = settings.effectiveRuntimeMode
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "本地 Linux 运行环境", NotificationManager.IMPORTANCE_LOW))
        screenOff = runCatching { getSystemService(PowerManager::class.java)?.isInteractive == false }.getOrDefault(false)
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(screenReceiver, filter)
            }
            screenReceiverRegistered = true
        }
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java)
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    main.removeCallbacks(dnsSyncRunnable)
                    main.postDelayed(dnsSyncRunnable, 2000L)
                }
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    main.removeCallbacks(dnsSyncRunnable)
                    main.postDelayed(dnsSyncRunnable, 2000L)
                }
            }
            cm?.registerDefaultNetworkCallback(cb)
            networkCallback = cb
        }
    }
    override fun onBind(intent: Intent?): IBinder = LocalBinder()
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 12+ 要求 startForegroundService 启动后 5 秒内必须调用 startForeground()，非停止/审批类指令均先进入前台防止超时崩溃
        val needsForeground = intent == null || intent.action !in setOf(STOP, EXIT_STANDBY, APPROVE_REQ, DENY_REQ)
        if (needsForeground) {
            runCatching {
                val initText = when {
                    state == "ready" -> if (activeTurnRunning) "任务执行中，熄屏后保持唤醒" else message
                    busy -> message
                    intent?.action == STANDBY -> "Agent 与耗电模块已停止，随时可启动"
                    else -> "正在准备本地运行环境"
                }
                startForeground(NOTIFICATION, notification(initText))
            }
        }
        val stickyMode = if (settings.keepRuntimeOnExit || settings.residentStandby ||
            readTargetState() == "running" || state == "ready" || intent?.action == START) START_STICKY else START_NOT_STICKY
        when (intent?.action) {
            STOP -> {
                (application as? GaliaisApplication)?.runtime?.noteUserStop()
                if (settings.residentStandby) startedByCommand = true
                requestStop(exitStandby = false)
                return if (settings.residentStandby) START_STICKY else START_NOT_STICKY
            }
            EXIT_STANDBY -> {
                (application as? GaliaisApplication)?.runtime?.noteUserStop()
                requestExitStandby()
                return START_NOT_STICKY
            }
            STANDBY -> {
                startedByCommand = true
                if (!busy && state != "ready") {
                    enterStandbyMode()
                }
                return START_STICKY
            }
            RESTART -> {
                startedByCommand = true
                exitStandbyRequested.set(false)
                requestRestart(
                    intent.getStringExtra(EXTRA_MODE) ?: settings.effectiveRuntimeMode,
                    forceStop = intent.getBooleanExtra(EXTRA_FORCE_STOP, true),
                )
                return stickyMode
            }
            MAINTAIN -> {
                startedByCommand = true
                requestMaintenance(intent)
                return START_NOT_STICKY
            }
            APPROVE_REQ, DENY_REQ -> {
                handleNotificationDecision(application as GaliaisApplication, intent)
                if (!busy && state != "standby") {
                    startedByCommand = false
                    stopSelf()
                }
                return if (state == "standby") START_STICKY else START_NOT_STICKY
            }
        }
        if (intent == null) {
            // 系统因低内存杀掉服务后由 START_STICKY 自动拉起：严格按持久化目标状态恢复，不靠 mux 残留猜测用户意图。
            val chosenMode = settings.runtimeMode ?: settings.effectiveRuntimeMode
            val linux = LinuxRuntime(this, chosenMode)
            val target = readTargetState()
            val shouldRun = when (target) {
                // 目标仍是 running 说明不是手动停止（手动会写 stopped/standby）：系统回收后无条件恢复。
                "running" -> linux.ready && linux.vmProvisioned
                "standby", "stopped" -> false
                else -> settings.keepRuntimeOnExit && linux.ready && linux.vmProvisioned
            }
            if (shouldRun) {
                startedByCommand = true
                if (!busy) beginRun(chosenMode)
                return START_STICKY
            }
            if ((target == "standby" || (target == null && settings.residentStandby)) && settings.residentStandby) {
                startedByCommand = true
                if (!busy) enterStandbyMode()
                return START_STICKY
            }
            if (!busy) {
                startedByCommand = false
                cancelPendingNotificationUpdate()
                stopForeground(STOP_FOREGROUND_REMOVE)
                getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (intent.hasExtra(EXTRA_SURFACE_REVISION)) {
            val revision = intent.getLongExtra(EXTRA_SURFACE_REVISION, 0)
            if (revision != surfaceRevision || SolPhase.of(state).action != SolAction.START ||
                getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) {
                surfaceRequests.failed(revision)
                if (!busy && state != "standby") {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf(startId)
                }
                return stickyMode
            }
        }
        startedByCommand = true
        if (busy) {
            return stickyMode
        }
        exitStandbyRequested.set(false)
        beginRun(intent.getStringExtra(EXTRA_MODE) ?: settings.effectiveRuntimeMode)
        return stickyMode
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (state == "standby" && settings.residentStandby) {
            // 轻量化常驻待命模式：划卡不退出宿主待命壳，零 Agent、零唤醒锁。
            super.onTaskRemoved(rootIntent)
            return
        }
        if (busy && !maintaining) {
            if (!settings.keepRuntimeOnExit) stopRuntime()
            else if (state == "ready") {
                val bgText = if (activeMode == RUNTIME_MODE_ROOT) {
                    "Root 后台运行中，可从通知栏返回"
                } else {
                    "PRoot 后台运行中，可从通知栏返回"
                }
                update("ready", bgText, progress = 1f)
                // 划卡时 AMS 会重算宿主进程优先级，Root 模式下延迟补一次异步加固
                if (activeMode == RUNTIME_MODE_ROOT) {
                    main.postDelayed({
                        if (!destroyed.get() && !stopping.get() && state == "ready") {
                            scheduleAsyncRootHardening(activeMode)
                        }
                    }, 1200L)
                }
            }
        } else if (!busy && !(state == "standby" && settings.residentStandby)) {
            stopSelf()
        }
        super.onTaskRemoved(rootIntent)
    }

    internal fun beginRun(mode: String) {
        lifecycleGen.incrementAndGet()
        writeTargetState("running")
        busy = true
        resetBackupReady = false
        activeMode = mode
        reattached = false
        val linux = LinuxRuntime(this, mode)
        firstTimeSetup = !linux.ready || !linux.vmProvisioned
        stepTotal = if (firstTimeSetup) 3 else 2
        stepIndex = 1
        stepLabel = if (firstTimeSetup) "安装 Linux 系统" else "检查运行环境"
        progress = 0.04f
        cancelled.set(false); stopping.set(false)
        installControl = RunControl()
        if (!startForegroundSafely(if (firstTimeSetup) "正在安装运行环境" else "正在准备本地运行环境")) {
            busy = false
            startedByCommand = false
            writeTargetState(if (settings.residentStandby) "standby" else "stopped")
            update("error", "系统当前限制在后台启动前台服务，请打开应用后重试", progress = null, step = 0, label = "", postNotification = false)
            stopSelf()
            return
        }
        update("preparing", "正在准备本地运行环境", progress = progress)
        acquireStartupWakeLock("GALIAIS:runtime")
        worker.execute {
            try { runtimeMain(mode) }
            catch (error: Exception) { if (!stopping.get()) fail(error.message ?: "无法启动本地运行环境") }
        }
    }

    private fun muxSocketFile(channel: String, mode: String = activeMode): File =
        File(linuxRoot(mode), "home/agent/.galiais/mux/$channel.sock")

    private fun expectedDaemonGeneration(mode: String): String? {
        val native = runCatching { RuntimeCheckpoint.activeNativeDirectory(this, mode).absolutePath }.getOrNull() ?: return null
        val mounts = File(filesDir, "workspace-mounts.list")
        val suffix = if (mounts.length() == 0L) "" else {
            check(mounts.length() <= 1024 * 1024 && !java.nio.file.Files.isSymbolicLink(mounts.toPath()))
            ":" + java.security.MessageDigest.getInstance("SHA-256").digest(mounts.readBytes())
                .joinToString("") { "%02x".format(it) }
        }
        return native + suffix
    }

    private fun canReattachExistingDaemons(mode: String, checkpoint: RuntimeCheckpoint, expectedGen: String? = expectedDaemonGeneration(mode)): Boolean {
        if (checkpoint.changed || expectedGen == null) return false
        val linux = LinuxRuntime(this, mode)
        return linux.ready && linux.vmProvisioned && linux.daemonGenerationMatches(expectedGen)
    }

    private fun runtimeMain(mode: String) {
        val checkpoint = RuntimeCheckpoint(this, mode)
        var recovered = checkpoint.useBaseline
        val expectedGen = expectedDaemonGeneration(mode)
        val canReattach = canReattachExistingDaemons(mode, checkpoint, expectedGen)
        // Before extracting, migrating or remounting, probe without initialize. Never cold-retry
        // across a live turn. The panel never enters this path when it rebinds.
        val protectedReport = inspectProtectedWork(mode, upgrading = !canReattach)
        if (protectedReport.blocked) {
            check(canReattach) { protectedReport.formatUpgradeBlockedMessage() }
            reattached = true
            update("starting-engine", "正在连接原任务", progress = 0.68f, step = 2, label = "连接引擎")
            startEngine(mode, recovered = recovered, expectedGeneration = expectedGen, fastReattach = true)
            if (!stopping.get() && !cancelled.get() && state == "ready") main.postDelayed(dnsSyncRunnable, 200L)
            return
        }
        val tzTuning = settings.linuxEnv(com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID)?.tuning ?: com.galiais.agent.engine.LinuxRuntimeTuning()
        com.galiais.agent.engine.LinuxEnvTimezone.writeEnvTimezoneMarker(filesDir, com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID, tzTuning)
        val effectiveTz = com.galiais.agent.engine.resolveEffectiveLinuxTimezone(tzTuning)
        val linux = LinuxRuntime(this, mode)
        if (linux.ready) runCatching { linux.syncTimezone(installControl, effectiveTz) }
        if (shouldFastReattachRuntime(checkpoint.changed, checkpoint.hasHealthyBaseline, recovered, linux.ready, linux.vmProvisioned, daemonPresent(mode), canReattach, File(filesDir, "vm-runtime/${runScript(mode)}").isFile)) {
            reattached = true
            try {
                startEngine(mode, recovered = false, expectedGeneration = expectedGen, fastReattach = true)
                if (!stopping.get() && !cancelled.get() && state == "ready") {
                    main.postDelayed(dnsSyncRunnable, 200L)
                    return
                }
            } catch (_: Exception) {
                if (stopping.get() || cancelled.get()) return
                closeStartupConnections(mode, stopDaemons = false)
            }
        }
        try {
            startRuntimeVersion(mode, checkpoint, recovered)
        } catch (first: Exception) {
            if (recovered || firstTimeSetup || !checkpoint.changed || cancelled.get() || stopping.get() || reattached) throw first
            // 同一份新组件先冷启动重试，瞬时断连不会直接进入安全模式。
            try {
                closeStartupConnections(mode, upgrading = checkpoint.changed)
                startRuntimeVersion(mode, checkpoint, false)
            } catch (second: Exception) {
                if (cancelled.get() || stopping.get()) throw second
                update("preparing", "新组件启动失败，正在尝试上次可用版本", progress = 0.25f, step = 1, label = "恢复运行组件")
                try {
                    closeStartupConnections(mode, stopDaemons = false)
                    val fallbackReport = inspectProtectedWork(mode, upgrading = true)
                    check(!fallbackReport.blocked) { fallbackReport.formatUpgradeBlockedMessage() }
                    restoreRuntimeAssets(checkpoint)
                    writeNativeLibMarker()
                    syncHotRuntimeScripts(mode)
                    if (daemonPresent(mode) || LinuxRuntime(this, mode).hasAnyMuxArtifacts()) stopMuxDaemons(mode)
                    startRuntimeVersion(mode, checkpoint, true, restored = true)
                    recovered = true
                } catch (fallback: Exception) {
                    throw IllegalStateException("新组件启动失败：${second.message}；上次可用版本启动失败：${fallback.message}", fallback)
                }
            }
        }
        if (stopping.get() || cancelled.get() || state != "ready") return
        try {
            checkpoint.markReady(recovered)
        } catch (error: Exception) {
            update("ready", "$message；无法保存启动恢复记录：${error.message}", progress = 1f)
        }
    }

    private fun closeStartupConnections(mode: String, stopDaemons: Boolean = true, upgrading: Boolean = false) {
        profileConnections.values.forEach { runCatching { it.close() } }
        profileConnections.clear()
        agentHub?.close(); agentHub = null
        claude?.close(); claude = null
        engine?.close(); engine = null
        gateway?.close(); gateway = null
        recoveringChannels.clear()
        synchronized(serverRequests) { serverRequests.clear(); serverRequestBytes = 0 }
        reattached = false
        if (stopDaemons && (daemonPresent(mode) || LinuxRuntime(this, mode).hasAnyMuxArtifacts())) {
            val report = inspectProtectedWork(mode, upgrading = upgrading)
            check(!report.blocked) { if (upgrading) report.formatUpgradeBlockedMessage() else "仍有后台任务，已暂停重启" }
            stopMuxDaemons(mode)
        }
    }

    private fun startRuntimeVersion(mode: String, checkpoint: RuntimeCheckpoint, recovered: Boolean, restored: Boolean = false) {
        check(!cancelled.get()) { "启动已取消" }
        if (!recovered) checkpoint.selectInstalledNative()
        if (mode == RUNTIME_MODE_PROOT) {
            check(LinuxRuntime.prootBinariesPresent(this)) { "安装包缺少 libproot.so" }
        }
        update("preparing", if (firstTimeSetup) "正在准备安装文件" else "正在检查本地运行环境",
            progress = if (firstTimeSetup) 0.05f else 0.18f, step = 1, label = if (firstTimeSetup) "安装 Linux 系统" else "检查运行环境")
        if (!restored) {
            if (recovered) restoreRuntimeAssets(checkpoint)
            else copyRuntimeAssets()
        }
        writeNativeLibMarker()
        val linux = LinuxRuntime(this, mode)
        val mountGeneration = (application as GaliaisApplication).fileManager.refreshDirectMounts()
        linux.syncResolvConf(installControl)
        val tzTuning = settings.linuxEnv(com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID)?.tuning ?: com.galiais.agent.engine.LinuxRuntimeTuning()
        com.galiais.agent.engine.LinuxEnvTimezone.writeEnvTimezoneMarker(filesDir, com.galiais.agent.engine.DEFAULT_LINUX_ENV_ID, tzTuning)
        linux.syncTimezone(installControl, com.galiais.agent.engine.resolveEffectiveLinuxTimezone(tzTuning))
        if (linux.ready && linux.vmProvisioned && (daemonPresent(mode) || linux.hasAnyMuxArtifacts())) {
            syncHotRuntimeScripts(mode)
            val expectedGen = RuntimeCheckpoint.activeNativeDirectory(this, mode).absolutePath + mountGeneration
            if (daemonPresent(mode) && linux.daemonGenerationMatches(expectedGen)) {
                reattached = true
                update("starting-engine", "正在重新连接后台引擎", progress = 0.68f, step = 2, label = "连接引擎")
                startEngine(mode, recovered = recovered, expectedGeneration = expectedGen, fastReattach = true)
                return
            }
            val upgradeReport = inspectProtectedWork(mode, upgrading = true)
            check(!upgradeReport.blocked) { upgradeReport.formatUpgradeBlockedMessage() }
            update("preparing", "检测到新版本，正在自动重启引擎加载新组件", progress = 0.25f, step = 1, label = "更新运行组件")
            runCatching { stopMuxDaemons(mode) }.onFailure {
                // 即使单通道异常也继续校验是否已停稳，若仍有旧代残留则抛出明确错误
                if (daemonPresent(mode)) throw it
            }
            check(!cancelled.get()) { "已取消运行环境更新" }
        }
        prepare(linux)
        startEngine(mode, recovered = recovered)
    }

    fun observe(callback: (RuntimePacket) -> Unit): AutoCloseable {
        synchronized(events) {
            observers.add(callback)
            scheduleDrainLocked()
        }
        callback(snapshot())
        synchronized(serverRequests) {
            serverRequests.values.map { (eng, data) -> RuntimePacket.Engine(eng, data, 1024) }
        }.forEach(callback)
        return AutoCloseable { synchronized(events) { observers.remove(callback) } }
    }
    private fun registeredProfileChannel(id: String): String? {
        val channel = nativeProfileMuxChannel(id) ?: return null
        return channel.takeIf { settings.agentProfiles.any { it.id == id && it.baseEngineId == channel.substringBefore(':') } }
    }

    private val profileLock = Any()

    private fun startProfileConnection(id: String, mode: String): Pair<CliRpcConnection, JSONObject> {
        val channel = registeredProfileChannel(id) ?: error("分身不存在或类型不匹配")
        check(!stopping.get() && state == "ready" && mode == activeMode) { "运行环境已切换" }
        lateinit var conn: CliRpcConnection
        conn = CliRpcConnection(
            context = this,
            event = { engineEvent(id, it) },
            stopped = { reason ->
                if (profileConnections.remove(id, conn)) {
                    android.util.Log.w("VmRuntimeService", "分身通道 $id 已停止")
                    engineEvent(id, JSONObject().put("method", "galiais/daemonRestarting")
                        .put("params", JSONObject().put("disconnected", true).put("reason", reason.take(512))))
                }
            },
            launcher = runScript(mode),
            mode = mode,
            arguments = listOf(GUEST_NODE, GUEST_MUX, channel),
            directSocketFile = muxSocketFile(channel.replace(':', '-'), mode),
            expectedGeneration = expectedDaemonGeneration(mode),
        )
        try {
            val info = conn.start()
            check(!stopping.get() && mode == activeMode && registeredProfileChannel(id) == channel) { "分身或运行环境已变更" }
            profileConnections[id] = conn
            return conn to info
        } catch (error: Exception) {
            runCatching { conn.close() }
            throw error
        }
    }

    internal fun needsProfileConnection(id: String) =
        nativeProfileMuxChannel(id) != null && id !in profileConnections.keys

    private fun getOrStartProfileConnection(id: String): CliRpcConnection =
        profileConnections[id] ?: synchronized(profileLock) {
            check(id !in reloadingChannels) { "分身正在重启" }
            profileConnections[id] ?: startProfileConnection(id, activeMode).first
        }

    fun stopProfileConnection(profileId: String, stopDaemon: Boolean = true): CompletableFuture<Unit> {
        val mux = nativeProfileMuxChannel(profileId) ?: return CompletableFuture.completedFuture(Unit)
        val mode = activeMode
        val generation = lifecycleGen.get()
        return CompletableFuture.supplyAsync({
            check(generation == lifecycleGen.get()) { "运行环境已切换" }
            val removed = synchronized(profileLock) { profileConnections.remove(profileId) }
            removed?.close()
            clearProfileRequests(profileId)
            if (stopDaemon && state == "ready") stopSingleMuxDaemon(mode, mux)
            recoveringChannels.remove(profileId)
            Unit
        }, worker)
    }

    private fun clearProfileRequests(profileId: String) {
        synchronized(serverRequests) {
            serverRequests.keys.filter { it.startsWith("$profileId:") }.toList().forEach { key ->
                serverRequests.remove(key)?.let { (_, data) ->
                    serverRequestBytes = (serverRequestBytes - data.toString().length).coerceAtLeast(0)
                }
            }
        }
    }

    private fun connection(name: String): CliRpcConnection = when (name) {
        "codex" -> engine ?: error("Codex 连接已断开")
        "claude" -> claude ?: error("Claude Code 连接已断开")
        "gateway" -> gateway ?: error("本地协议网关已断开")
        "agent-hub" -> agentHub ?: error("Agent 服务已断开")
        else -> if (nativeProfileMuxChannel(name) != null) getOrStartProfileConnection(name) else error("未知编码引擎：$name")
    }
    fun request(method: String, params: JSONObject? = null, engineName: String = "codex", timeoutMs: Long = 120_000): CompletableFuture<Any?> {
        check(state == "ready") { "引擎尚未连接，请先启动运行环境" }
        check(engineName !in reloadingChannels && engineName !in recoveringChannels) { "引擎正在重新加载，请稍后重试" }
        return connection(engineName).request(method, params, timeoutMs)
    }
    fun respond(id: Any, result: Any?, engineName: String = "codex") {
        synchronized(serverRequests) {
            check(serverRequests.containsKey("$engineName:$id")) { "审批请求已失效；未发送决定" }
            connection(engineName).respond(id, result)
            removeServerRequest(id, engineName)
        }
    }
    fun reject(id: Any, code: Int, reason: String, engineName: String = "codex") {
        synchronized(serverRequests) {
            check(serverRequests.containsKey("$engineName:$id")) { "审批请求已失效；未发送决定" }
            connection(engineName).reject(id, code, reason)
            removeServerRequest(id, engineName)
        }
    }
    private fun removeServerRequest(id: Any, engineName: String) {
        serverRequests.remove("$engineName:$id")?.let { (_, data) ->
            serverRequestBytes = (serverRequestBytes - data.toString().length).coerceAtLeast(0)
        }
    }
    private fun engineEvent(engineName: String, event: JSONObject) {
        val method = event.optString("method")
        if (method == "galiais/daemonRestarting") {
            recoveringChannels.add(engineName)
            synchronized(serverRequests) {
                serverRequests.keys.filter { it.startsWith("$engineName:") }.toList().forEach { key ->
                    serverRequests.remove(key)?.let { (_, data) ->
                        serverRequestBytes = (serverRequestBytes - data.toString().length).coerceAtLeast(0)
                    }
                }
            }
        } else if (method == "galiais/daemonRecovered") {
            val info = event.getJSONObject("params").getJSONObject("info")
            synchronized(processLock) {
                val merged = JSONObject(engineInfo ?: "{}")
                merged.put(if (engineName == "agent-hub") "agentHub" else engineName, info)
                engineInfo = merged.toString()
                recoveringChannels.remove(engineName)
            }
            emit(snapshot())
        }
        if ((engineName in setOf("claude", "agent-hub") || engineName.startsWith("cc_")) && method == "galiais/requestResolved") synchronized(serverRequests) {
            removeServerRequest(event.getJSONObject("params").get("id"), engineName)
        }
        if ((engineName == "codex" || engineName.startsWith("cx_")) && method == "serverRequest/resolved") synchronized(serverRequests) {
            removeServerRequest(event.getJSONObject("params").get("requestId"), engineName)
        }
        var approx = 512
        if (method.isNotEmpty() && event.has("id")) synchronized(serverRequests) {
            val size = event.toString().length
            approx = size.coerceAtLeast(512)
            check(serverRequests.size < 64 && serverRequestBytes + size <= 8 * 1024 * 1024) { "未处理的引擎审批请求超过限制；请重新连接并核对任务状态" }
            val key = "$engineName:${event.get("id")}"
            check(!serverRequests.containsKey(key)) { "引擎重复发送同一审批请求" }
            serverRequests[key] = engineName to event
            serverRequestBytes += size
        } else {
            val params = event.optJSONObject("params")
            if (params != null) {
                val deltaLen = params.optString("delta").length + params.optString("data").length
                if (deltaLen > 0) approx = (deltaLen + 256)
            }
        }
        emit(RuntimePacket.Engine(engineName, event, approx))
    }
    @Synchronized
    private fun snapshot() = RuntimePacket.State(
        serial = ++snapshotSerial,
        revision = surfaceRevision,
        operation = surfaceOperation,
        state = state,
        message = message,
        engineInfo = engineInfo?.let { runCatching { JSONObject(it) }.getOrNull() },
        reattached = reattached,
        mode = activeMode,
        progress = progress,
        stepIndex = stepIndex,
        stepTotal = stepTotal,
        stepLabel = stepLabel,
        firstTimeSetup = firstTimeSetup,
    )

    @Synchronized
    internal fun update(
        next: String,
        text: String,
        progress: Float? = this.progress,
        step: Int = this.stepIndex,
        label: String = this.stepLabel,
        postNotification: Boolean = true,
        operation: SolOperation? = if (next == state) surfaceOperation else null,
    ) {
        // Late setup callbacks must not resurrect a cancelled launch.
        if (stopping.get() && next in setOf("preparing", "starting-engine", "downloading", "starting-vm", "ready")) return
        val stateChanged = state != next || surfaceOperation != operation
        if (stateChanged) surfaceRevision = surfaceIds.incrementAndGet()
        surfaceOperation = operation
        state = next
        message = text
        this.progress = progress?.coerceIn(0f, 1f)
        this.stepIndex = step
        this.stepLabel = label
        val notifyText = if (progress != null && next in setOf("preparing", "downloading", "starting-vm", "starting-engine"))
            "${(progress.coerceIn(0f, 1f) * 100).toInt()}% · $text" else text
        val revision = surfaceRevision
        val task = Runnable {
            if (postNotification && !destroyed.get() && revision == surfaceRevision) {
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(notifyText))
            }
        }
        // Notification coalescing may cancel a runnable. Never lose the first refresh of a new phase.
        if (stateChanged) main.post { if (!destroyed.get()) RuntimeQuickTileService.requestRefresh(this) }
        cancelPendingNotificationUpdate()
        if (postNotification) {
            pendingNotifyRunnable = task
            main.post(task)
        }
        emit(snapshot())
    }
    private fun scheduleDrainLocked() {
        if (drainScheduled || events.isEmpty() || observers.isEmpty()) return
        drainScheduled = true
        main.post(::drainEvents)
    }

    private fun drainEvents() {
        repeat(64) {
            val clients: Iterator<(RuntimePacket) -> Unit>
            val next = synchronized(events) {
                clients = observers.iterator()
                if (!clients.hasNext() || events.isEmpty()) {
                    drainScheduled = false
                    return
                }
                events.removeFirst().also { eventBytes = (eventBytes - it.approxBytes).coerceAtLeast(0) }
            }
            clients.forEach { it(next) }
        }
        synchronized(events) {
            drainScheduled = false
            scheduleDrainLocked()
        }
    }

    private fun emit(packet: RuntimePacket) {
        synchronized(events) {
            // A rebind can race a replay. Keep its place in the existing bounded FIFO until observe.
            if (observers.isEmpty()) {
                // State and outstanding RPCs have their own snapshot, live streams cannot be resumed.
                if (packet !is RuntimePacket.Engine || packet.data.has("id")) return
                when (packet.data.optString("method")) {
                    "pty/output", "tcp/data", "tcp/closed" -> return
                }
            }
            if (events.size < MAXIMUM_EVENTS && packet.approxBytes <= MAXIMUM_EVENT_BYTES - eventBytes) {
                events.addLast(packet)
                eventBytes += packet.approxBytes
                scheduleDrainLocked()
                return
            }
        }
        fail("界面未及时接收引擎消息，连接已停止，请核对会话历史")
    }

    private fun restoreRuntimeAssets(checkpoint: RuntimeCheckpoint) {
        val host = File(filesDir, "vm-runtime")
        checkpoint.restore(host) { cancelled.get() }
        for (name in listOf("run-proot.sh", "run-linux.sh", "chroot-keepalive.sh", "host-identity.sh")) copyRuntimeAsset(host, name)
        copyProotGuestAssets()
    }

    private fun copyRuntimeAssets() {
        val directory = File(filesDir, "vm-runtime")
        check(directory.isDirectory || directory.mkdirs()) { "无法创建平台程序目录" }
        val runtimeAssets = assets.list(RUNTIME_ASSETS)?.sorted().orEmpty()
        check("prepare-vm-runtime.sh" in runtimeAssets && "run-linux.sh" in runtimeAssets && "run-proot.sh" in runtimeAssets) { "安装包缺少运行环境平台程序" }
        for (name in runtimeAssets) {
            check(!cancelled.get()) { "已取消准备运行环境" }
            copyRuntimeAsset(directory, name)
        }
        copyProotGuestAssets()
    }

    private fun copyProotGuestAssets() {
        val cli = setOf(
            "galiais-cli.mjs", "galiais-ctl-client.mjs",
            "security-policy.mjs",
            "env-pty-bridge.mjs",
            "terminal-hub.mjs",
            "agent-migration.mjs",
        )
        for (name in assets.list(RUNTIME_ASSETS).orEmpty()) {
            val directory = when {
                name.endsWith(".tgz") -> "proot-archives"
                name in cli -> "proot-guest"
                else -> continue
            }
            copyRuntimeAsset(File(filesDir, directory), name)
        }
    }

    private fun copyRuntimeAsset(directory: File, name: String) {
        val target = checkedLocalChild(filesDir, File(directory, name))
        check(directory.isDirectory || directory.mkdirs())
        val bytes = assets.open("$RUNTIME_ASSETS/$name").use { it.readBytes() }
        if (!java.nio.file.Files.isSymbolicLink(target.toPath()) && target.isFile &&
            target.length() == bytes.size.toLong() && target.readBytes().contentEquals(bytes)) return
        val partial = File.createTempFile(".asset-", ".part", directory)
        try {
            partial.outputStream().use { output -> output.write(bytes); output.fd.sync() }
            check(partial.renameTo(target)) { "无法更新平台程序：$name" }
        } finally {
            partial.delete()
        }
    }

    private fun prepare(linux: LinuxRuntime) {
        val mode = linux.mode
        val isFirst = firstTimeSetup
        if (!linux.ready) {
            linux.install(installControl) { frac, msg ->
                update("preparing", msg, progress = 0.05f + frac * 0.48f, step = 1, label = "安装 Linux 系统")
            }
        } else if (isFirst) {
            update("preparing", "Linux 系统已就绪", progress = 0.53f, step = 1, label = "安装 Linux 系统")
        }
        check(filesDir.usableSpace >= 1_000_000_000L || linux.vmProvisioned) { "本地 Linux 运行环境至少需要 1 GB 可用空间" }
        val directory = File(filesDir, "vm-runtime")
        val prepStep = if (isFirst) 2 else 1
        val prepLabel = if (isFirst) "准备运行组件" else "检查运行环境"
        update("preparing", "正在准备 Node.js 和共享工具",
            progress = if (isFirst) 0.55f else 0.35f, step = prepStep, label = prepLabel)
        if (mode == RUNTIME_MODE_PROOT) {
            linux.prepareProotPayloads(directory, installControl)
        }
        val setup = synchronized(processLock) {
            check(!cancelled.get()) { "已取消组件安装" }
            launchPlatformProcess(this, mode, File(directory, prepareScript(mode)), emptyList()).also { command = it }
        }
        try {
            val input = setup.process.inputStream.bufferedReader(Charsets.UTF_8)
            setup.acknowledge(input)
            val error = CompletableFuture<String>()
            kotlin.concurrent.thread(isDaemon = true, name = "prepare-stderr") {
                try { error.complete(setup.process.errorStream.bufferedReader().use(::diagnosticTail)) } catch (failure: Exception) { error.completeExceptionally(failure) }
            }
            while (true) {
                val line = readLine(input) ?: break
                check(!cancelled.get()) { "已取消组件安装" }
                if (line.startsWith("GALIAIS_PROGRESS ")) {
                    val rest = line.removePrefix("GALIAIS_PROGRESS ").trim()
                    val split = rest.split(" ", limit = 2)
                    val pct = split[0].toIntOrNull()?.coerceIn(0, 100)
                    val msg = split.getOrNull(1)?.trim().orEmpty()
                    if (pct != null && msg.isNotEmpty()) {
                        val overall = if (isFirst) 0.55f + (pct / 100f) * 0.22f else 0.35f + (pct / 100f) * 0.25f
                        update("preparing", msg, progress = overall, step = prepStep, label = prepLabel)
                    }
                }
            }
            check(setup.process.waitFor(30, TimeUnit.SECONDS)) { "组件安装进程未正常退出" }
            check(setup.process.exitValue() == 0) { "组件安装失败：${error.get(5, TimeUnit.SECONDS)}" }
        } finally { synchronized(processLock) { if (command === setup) command = null }; setup.close() }
    }

    private data class RootResult(val code: Int, val output: String, val diagnostic: String)

    private fun runPlatform(mode: String, script: String, arguments: List<String>, timeoutSeconds: Long): RootResult {
        val managed = launchPlatformProcess(this, mode, File(filesDir, "vm-runtime/$script"), arguments)
        try {
            val input = managed.process.inputStream.bufferedReader(Charsets.UTF_8)
            managed.acknowledge(input)
            val output = CompletableFuture<String>()
            val diagnostic = CompletableFuture<String>()
            kotlin.concurrent.thread(isDaemon = true, name = "platform-stdout") {
                try { output.complete(diagnosticTail(input)) } catch (failure: Exception) { output.completeExceptionally(failure) }
            }
            kotlin.concurrent.thread(isDaemon = true, name = "platform-stderr") {
                try { diagnostic.complete(managed.process.errorStream.bufferedReader().use(::diagnosticTail)) } catch (failure: Exception) { diagnostic.completeExceptionally(failure) }
            }
            check(managed.process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) { "平台脚本执行超时：$script" }
            return RootResult(managed.process.exitValue(),
                runCatching { output.get(5, TimeUnit.SECONDS) }.getOrDefault(""),
                runCatching { diagnostic.get(5, TimeUnit.SECONDS) }.getOrDefault(""))
        } finally { managed.close() }
    }

    private fun probeMuxChannelPrivileged(mode: String, channel: String): MuxReloadProbeStatus {
        if (mode != RUNTIME_MODE_ROOT || !File(filesDir, "vm-runtime/${runScript(mode)}").isFile) return MuxReloadProbeStatus.UNKNOWN
        val res = runCatching { runPlatform(mode, runScript(mode), listOf(GUEST_NODE, GUEST_MUX, "--probe", channel), 8) }.getOrNull()
        return if (res != null && res.code == 0) parsePrivilegedMuxProbeStatus(res.output, channel) else MuxReloadProbeStatus.UNKNOWN
    }

    private fun resolveUnknownMuxProbe(mode: String, sock: File, name: String, error: Throwable?): MuxReloadProbeStatus {
        val expected = canonicalMuxChannelName(name)
        if (isMuxPidAlive(File(sock.parentFile, "$name.pid"), expected) == false) return MuxReloadProbeStatus.UNAVAILABLE
        if (error != null && isMuxPermissionError(error)) return probeMuxChannelPrivileged(mode, expected)
        return MuxReloadProbeStatus.UNKNOWN
    }

    private fun probeMuxChannel(mode: String, sock: File, name: String): MuxReloadProbeStatus {
        val stat = try { Os.lstat(sock.path) } catch (e: android.system.ErrnoException) {
            if (e.errno == android.system.OsConstants.ENOENT || e.errno == android.system.OsConstants.ENOTDIR) return MuxReloadProbeStatus.UNAVAILABLE
            return resolveUnknownMuxProbe(mode, sock, name, e)
        }
        check(android.system.OsConstants.S_ISSOCK(stat.st_mode)) { "后台引擎通道异常" }
        android.net.LocalSocket().use { socket ->
            var connected = false
            try {
                connectUnixDomainSocket(socket, sock)
                connected = true
                socket.soTimeout = 1000
                socket.outputStream.write("{\"method\":\"galiais/reloadState\"}\n".toByteArray())
                socket.outputStream.flush()
                val input = socket.inputStream.buffered()
                val line = StringBuilder()
                while (true) {
                    val ch = input.read()
                    if (ch < 0) return resolveUnknownMuxProbe(mode, sock, name, null)
                    if (ch == 10) break
                    check(ch in 32..126 && line.length < 1024) { "后台引擎状态无效" }
                    line.append(ch.toChar())
                }
                return classifyMuxReloadReply(JSONObject(line.toString()), socket.peerCredentials.pid, canonicalMuxChannelName(name))
            } catch (e: java.io.IOException) {
                val status = classifyMuxProbeFailure(e, connected)
                if (status != MuxReloadProbeStatus.UNKNOWN) return status
                val resolved = resolveUnknownMuxProbe(mode, sock, name, e)
                if (resolved == MuxReloadProbeStatus.UNKNOWN) android.util.Log.w("VmRuntimeService", "无法确认 $name 后台状态，保留任务")
                return resolved
            } catch (e: android.system.ErrnoException) {
                return resolveUnknownMuxProbe(mode, sock, name, e)
            }
        }
    }

    private fun inspectProtectedWork(mode: String, upgrading: Boolean = false): ProtectedWorkReport {
        val dir = File(linuxRoot(mode), "home/agent/.galiais/mux")
        val channels = (LinuxRuntime(this, mode).muxChannels() +
            settings.agentProfiles.mapNotNull { nativeProfileMuxChannel(it.id)?.replace(':', '-') }).distinct()
        val issues = mutableListOf<MuxChannelIssue>()
        for (name in channels) {
            val sock = File(dir, "$name.sock")
            var status = probeMuxChannel(mode, sock, name)
            // 旧客户端可能仍在断开、或刚完成自更新断连回收。超时和未知状态仍保持保守，但给出足够宽限期等待平稳退出。
            if (upgrading) {
                var retries = 0
                while (isProtectedMuxStatus(status, upgrading) && !stopping.get() && !cancelled.get()) {
                    if (retries >= muxUpgradeRetryLimit(status)) break
                    Thread.sleep(300L)
                    status = probeMuxChannel(mode, sock, name)
                    retries++
                }
            }
            if (isProtectedMuxStatus(status, upgrading)) issues += MuxChannelIssue(canonicalMuxChannelName(name), status)
        }
        return ProtectedWorkReport(issues)
    }

    internal fun daemonPresent(mode: String = activeMode): Boolean =
        (LinuxRuntime(this, mode).muxChannels() +
            settings.agentProfiles.mapNotNull { nativeProfileMuxChannel(it.id)?.replace(':', '-') }).any { channel ->
            val sockFile = File(linuxRoot(mode), "home/agent/.galiais/mux/$channel.sock")
            val absent = try {
                Os.lstat(sockFile.absolutePath)
                false
            } catch (e: android.system.ErrnoException) {
                e.errno == android.system.OsConstants.ENOENT || e.errno == android.system.OsConstants.ENOTDIR
            }
            if (absent) return@any false
            try {
                android.net.LocalSocket().use { ls -> connectUnixDomainSocket(ls, sockFile); true }
            } catch (e: java.io.IOException) {
                val msg = e.message.orEmpty()
                if (msg.contains("ECONNREFUSED", true) || msg.contains("ENOENT", true) || msg.contains("Connection refused", true)) false
                else isMuxPidAlive(File(linuxRoot(mode), "home/agent/.galiais/mux/$channel.pid"), canonicalMuxChannelName(channel)) == true
            } catch (_: android.system.ErrnoException) {
                isMuxPidAlive(File(linuxRoot(mode), "home/agent/.galiais/mux/$channel.pid"), canonicalMuxChannelName(channel)) == true
            }
        }

    private fun syncHotRuntimeScripts(mode: String) {
        val script = if (mode == RUNTIME_MODE_PROOT) "sync-hot-runtime-proot.sh" else "sync-hot-runtime.sh"
        val result = runPlatform(mode, script, emptyList(), 20)
        check(result.code == 0) { "更新运行组件失败：${result.diagnostic.ifBlank { result.output }}" }
    }

    internal fun stopMuxDaemons(mode: String) {
        writeNativeLibMarker()
        if (!File(filesDir, "vm-runtime/${runScript(mode)}").isFile) copyRuntimeAssets()
        val result = runPlatform(mode, runScript(mode), listOf(GUEST_NODE, GUEST_MUX, "--stop-all"), 30)
        check(result.code == 0) { "未能停止后台引擎：${result.diagnostic.ifBlank { result.output }}" }
    }

    private fun stopSingleMuxDaemon(mode: String, channel: String, onlyIdle: Boolean = false, ignoreStaleReplay: Boolean = false): Boolean {
        require(channel in setOf("codex", "claude") || nativeProfileMuxChannel(channel.substringAfter(':')) == channel) { "不支持单通道停止：$channel" }
        writeNativeLibMarker()
        if (!File(filesDir, "vm-runtime/${runScript(mode)}").isFile) copyRuntimeAssets()
        val command = when {
            onlyIdle && ignoreStaleReplay -> "--stop-detached"
            onlyIdle -> "--stop-idle"
            else -> "--stop"
        }
        val result = runPlatform(mode, runScript(mode), listOf(GUEST_NODE, GUEST_MUX, command, channel), 30)
        check(result.code == 0) { "未能停止 $channel 后台引擎 · ${result.diagnostic.ifBlank { result.output }}" }
        return !onlyIdle || result.output.lineSequence().none { it.trim() == "busy" }
    }

    /** 按完整实例 ID 重启，保留其他守护进程和终端。 */
    fun reloadSingleEngine(channel: String, stopOnly: Boolean = false): CompletableFuture<JSONObject> {
        val future = CompletableFuture<JSONObject>()
        val mux = registeredProfileChannel(channel) ?: channel.takeIf { it == "codex" || it == "claude" }
        if (mux == null || state != "ready" || stopping.get() || maintaining || destroyed.get()) {
            future.completeExceptionally(IllegalStateException("当前 Agent 无法重启"))
            return future
        }
        if (!reloadingChannels.add(channel)) {
            future.completeExceptionally(IllegalStateException("当前 Agent 正在重启"))
            return future
        }
        val mode = activeMode
        val generation = lifecycleGen.get()
        val previousLaunch = JSONObject(engineInfo ?: "{}").optJSONObject(channel)?.optString("galiaisGeneration")
        fun checkRuntime() = check(state == "ready" && !stopping.get() && !destroyed.get() &&
            !maintaining && lifecycleGen.get() == generation && mode == activeMode) { "运行环境已变更" }

        fun restart(): JSONObject {
            checkRuntime()
            val previous = when (channel) {
                "codex" -> engine
                "claude" -> claude
                else -> synchronized(profileLock) { profileConnections[channel] }
            }
            // 重连时界面可能还没有收到积压的任务和审批。
            val power = previous?.request("galiais/powerState", JSONObject(), 5_000)?.get(6, TimeUnit.SECONDS) as? JSONObject
            check(previous == null || power?.opt("activeTurn") is Boolean) { "未确认后台任务状态" }
            val oldGeneration = power?.optString("generation")?.takeIf { it.isNotBlank() } ?: previousLaunch
            if (power?.optBoolean("activeTurn") == true || (power?.optInt("unconfirmed") ?: 0) > 0 ||
                (power?.optInt("pendingRequests") ?: 0) > 0 || synchronized(serverRequests) {
                    serverRequests.keys.any { it.startsWith("$channel:") }
                }) return JSONObject().put("busy", true)
            checkRuntime()
            when (channel) {
                "codex" -> engine = null
                "claude" -> claude = null
                else -> profileConnections.remove(channel)
            }
            try {
                previous?.close()
                // 断连态（previous == null）下仅当后台仍有活跃回合或在线客户端时拦截，不被积压的旧通知重放死锁重载
                if (!stopSingleMuxDaemon(mode, mux, onlyIdle = previous == null, ignoreStaleReplay = previous == null)) {
                    return JSONObject().put("busy", true)
                }
                checkRuntime()
                if (stopOnly) {
                    recoveringChannels.remove(channel)
                    if (channel == "codex") codexVersion = null
                    engineInfo = JSONObject(engineInfo ?: "{}").apply { remove(channel) }.toString()
                    emit(snapshot())
                    return JSONObject().put("channel", channel).put("info", JSONObject().put("stopped", true))
                }
                val info = if (mux != channel) {
                    synchronized(profileLock) { startProfileConnection(channel, mode).second }
                } else {
                    val script = if (channel == "codex") "launch-engine" else "launch-claude"
                    val launcher = script + if (mode == RUNTIME_MODE_PROOT) "-proot.sh" else ".sh"
                    newOptionalConnection(channel, launcher, mode).start()
                }
                val launch = info.optString("galiaisGeneration")
                check(launch.isNotBlank() && launch != oldGeneration) { "未确认新进程启动" }
                synchronized(processLock) {
                    checkRuntime()
                    if (channel == "codex") {
                        codexVersion = info.optString("userAgent").substringAfter('/', "").substringBefore(' ').ifBlank { BuildConfig.BUNDLED_CODEX_VERSION }
                    }
                    recoveringChannels.remove(channel)
                    engineInfo = JSONObject(engineInfo ?: "{}").put(channel, info).toString()
                }
                emit(snapshot())
                return JSONObject().put("channel", channel).put("info", info)
            } catch (error: Exception) {
                if (lifecycleGen.get() == generation) {
                    val failed = when (channel) {
                        "codex" -> engine.also { engine = null; codexVersion = null }
                        "claude" -> claude.also { claude = null }
                        else -> profileConnections.remove(channel)
                    }
                    runCatching { failed?.close() }
                    engineInfo = JSONObject(engineInfo ?: "{}").apply { remove(channel) }.toString()
                    emit(snapshot())
                }
                throw error
            }
        }
        try {
            worker.execute {
                val result = runCatching { restart() }
                reloadingChannels.remove(channel)
                result.fold({ future.complete(it) }, { future.completeExceptionally(it) })
            }
        } catch (error: java.util.concurrent.RejectedExecutionException) {
            reloadingChannels.remove(channel)
            future.completeExceptionally(error)
        }
        return future
    }

    @Volatile
    private var turnWakeLockStartedAtMs: Long = 0L

    private val wakeLockRenewRunnable = object : Runnable {
        override fun run() {
            if (destroyed.get() || !activeTurnRunning || state != "ready") return
            val elapsedMs = (android.os.SystemClock.elapsedRealtime() - turnWakeLockStartedAtMs).coerceAtLeast(0L)
            // 单次回合连续续租设置 2 小时硬上限，避免异常断连或僵尸 running 状态整夜锁死 CPU 深睡
            if (elapsedMs >= MAX_ACTIVE_TURN_WAKELOCK_MS) {
                releaseTurnLocks()
                return
            }
            synchronized(lockSync) {
                runCatching { turnWakeLock?.acquire(20 * 60 * 1000L) }
            }
            main.postDelayed(this, 15 * 60 * 1000L)
        }
    }

    @Suppress("DEPRECATION")
    fun setActiveTurnRunning(active: Boolean) {
        main.post {
            if (destroyed.get()) return@post
            activeTurnRunning = active
            main.removeCallbacks(wakeLockRenewRunnable)
            if (active && state == "ready") {
                turnWakeLockStartedAtMs = android.os.SystemClock.elapsedRealtime()
                synchronized(lockSync) {
                    runCatching {
                        val wl = turnWakeLock ?: getSystemService(PowerManager::class.java)
                            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GALIAIS:active-turn")
                            ?.also { it.setReferenceCounted(false); turnWakeLock = it }
                        // 单次租约 20 分钟并每 15 分钟自动续期（总上限 2 小时），防止长任务被 Doze 拦截同时避免异常状态无限持锁；
                        // 不再申请 WIFI_MODE_FULL_LOW_LATENCY（会禁止高通 Wi-Fi 芯片进入 DTIM 省电休眠，HTTP/SSE 流式请求仅凭 Doze/Netpolicy 白名单即可保活）。
                        wl?.acquire(20 * 60 * 1000L)
                    }
                    runCatching { turnWifiLock?.let { if (it.isHeld) it.release() } }
                    turnWifiLock = null
                }
                main.postDelayed(wakeLockRenewRunnable, 15 * 60 * 1000L)
                getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification("任务执行中，熄屏后保持唤醒"))
                broadcastPowerStateToMux()
            } else {
                turnWakeLockStartedAtMs = 0L
                releaseTurnLocks()
                broadcastPowerStateToMux()
                if (state == "ready") {
                    getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification(message))
                }
            }
        }
    }

    fun applyKeepAlive(keep: Boolean) {
        if (state != "ready") return
        val connections = listOfNotNull(engine, claude, gateway, agentHub)
        worker.execute {
            try {
                connections.forEach { it.request("galiais/keepAlive", JSONObject().put("keep", keep), 5000).get(6, TimeUnit.SECONDS) }
                main.post { if (state == "ready") update("ready", if (keep) "后台运行已开启" else "后台运行已关闭，断开连接后将停止引擎", progress = 1f) }
            } catch (error: Exception) {
                main.post { if (state == "ready") update("ready", "后台设置应用失败，请重启运行环境：${error.message}", progress = 1f) }
            }
        }
    }

    private fun readLine(input: Reader): String? {
        val line = StringBuilder()
        while (true) {
            val value = input.read()
            if (value < 0) return if (line.isEmpty()) null else error("运行环境状态消息被截断")
            if (value == 10) return line.toString()
            check(line.length < 65536) { "运行环境状态消息过长" }
            line.append(value.toChar())
        }
    }
    private fun diagnosticTail(input: Reader): String {
        val tail = StringBuilder()
        val buffer = CharArray(4096)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return tail.toString()
            tail.append(buffer, 0, count)
            if (tail.length > 16384) tail.delete(0, tail.length - 16384)
        }
    }
    // Serialize disconnect handling with startup and reload. A late callback cannot clear a replacement.
    private fun newOptionalConnection(id: String, launcher: String, mode: String, expectedGeneration: String? = null): CliRpcConnection = synchronized(processLock) {
        check(!stopping.get()) { "运行环境正在停止" }
        lateinit var connection: CliRpcConnection
        connection = CliRpcConnection(this, { engineEvent(id, it) }, { reason ->
            if (!destroyed.get()) worker.execute {
                if (state != "ready" || stopping.get()) return@execute
                synchronized(processLock) {
                    if ((if (id == "codex") engine else claude) !== connection) return@execute
                    if (id == "codex") { engine = null; codexVersion = null } else claude = null
                    engineInfo = JSONObject(engineInfo ?: "{}").apply { remove(id) }.toString()
                }
                android.util.Log.w("VmRuntimeService", "$id 引擎已断开，工作区服务保持运行")
                emit(snapshot())
                engineEvent(id, JSONObject().put("method", "galiais/daemonRestarting")
                    .put("params", JSONObject().put("disconnected", true).put("reason", reason.take(512))))
                selfHeal.reconnectEngine(id, reason)
            }
        }, launcher, mode, directSocketFile = muxSocketFile(id, mode), expectedGeneration = expectedGeneration)
        if (id == "codex") engine = connection else claude = connection
        connection
    }

    private fun startEngine(mode: String, recovered: Boolean = false, expectedGeneration: String? = expectedDaemonGeneration(mode), fastReattach: Boolean = false) {
        if (stopping.get() || gateway != null) return
        val engStep = if (firstTimeSetup) 3 else 2
        val proot = mode == RUNTIME_MODE_PROOT
        val gwLauncher = if (proot) "launch-gateway-proot.sh" else "launch-gateway.sh"
        val hubLauncher = if (proot) "launch-agent-hub-proot.sh" else "launch-agent-hub.sh"
        val codexLauncher = if (proot) "launch-engine-proot.sh" else "launch-engine.sh"
        val claudeLauncher = if (proot) "launch-claude-proot.sh" else "launch-claude.sh"
        if (!fastReattach) update("starting-engine", "正在启动服务商网关", progress = if (firstTimeSetup) 0.80f else 0.72f, step = engStep, label = "连接引擎")
        val gatewayConnection = synchronized(processLock) {
            if (stopping.get()) return
            CliRpcConnection(this, { engineEvent("gateway", it) }, { fail("协议网关：$it") },
                gwLauncher, mode, directSocketFile = muxSocketFile("gateway", mode), expectedGeneration = expectedGeneration).also { gateway = it }
        }
        var connecting = "协议网关"
        try {
            val hub: CliRpcConnection
            val gatewayInfo: JSONObject
            val hubInfo: JSONObject
            var codexInfo: JSONObject? = null
            var claudeInfo: JSONObject? = null
            if (fastReattach) {
                hub = synchronized(processLock) {
                    if (stopping.get()) return
                    CliRpcConnection(this, { engineEvent("agent-hub", it) }, ::hubDisconnected,
                        hubLauncher, mode, directSocketFile = muxSocketFile("agent-hub", mode), expectedGeneration = expectedGeneration).also { agentHub = it }
                }
                val liveCodex = runCatching { Os.lstat(muxSocketFile("codex", mode).path); true }.getOrDefault(false)
                val liveClaude = runCatching { Os.lstat(muxSocketFile("claude", mode).path); true }.getOrDefault(false)
                val codexConn = if (liveCodex) newOptionalConnection("codex", codexLauncher, mode, expectedGeneration) else null
                val claudeConn = if (liveClaude) newOptionalConnection("claude", claudeLauncher, mode, expectedGeneration) else null
                val par = connectChannelsInParallel(
                    startGateway = gatewayConnection::start,
                    startHub = hub::start,
                    startCodex = codexConn?.let { c -> { c.start() } },
                    startClaude = claudeConn?.let { c -> { c.start() } },
                    onOptionalFailure = { id, error ->
                        val failed = if (id == "codex") codexConn else claudeConn
                        runCatching { failed?.close() }
                        synchronized(processLock) { if (id == "codex" && engine === failed) engine = null else if (id == "claude" && claude === failed) claude = null }
                        android.util.Log.w("VmRuntimeService", "$id 快速重连失败", error)
                    },
                )
                gatewayInfo = par.gatewayInfo; hubInfo = par.hubInfo; codexInfo = par.codexInfo; claudeInfo = par.claudeInfo
                connecting = "Agent 服务"
            } else {
                gatewayInfo = gatewayConnection.start()
                connecting = "Agent 服务"
                update("starting-engine", "正在启动工作区服务", progress = 0.86f, step = engStep, label = "连接服务")
                hub = synchronized(processLock) {
                    if (stopping.get()) return
                    CliRpcConnection(this, { engineEvent("agent-hub", it) }, ::hubDisconnected,
                        hubLauncher, mode, directSocketFile = muxSocketFile("agent-hub", mode), expectedGeneration = expectedGeneration).also { agentHub = it }
                }
                hubInfo = hub.start()
            }
            val restoredSnapshot = WorkspaceArchive.restoreAfterVmResetIfNeeded(this, hub, mode)
            val info = JSONObject().put("gateway", gatewayInfo).put("agentHub", hubInfo)
            codexInfo?.let { info.put("codex", it); codexVersion = resolveFastReattachCodexVersion(it, BuildConfig.BUNDLED_CODEX_VERSION) }
            claudeInfo?.let { info.put("claude", it) }
            if (codexInfo == null || claudeInfo == null) {
                val statuses = (hub.request("cli/status", JSONObject(), 15_000).get(16, TimeUnit.SECONDS) as JSONObject).getJSONArray("updates")
                val desktopAgents = runCatching {
                    val snapshot = hub.request("remote/list", JSONObject(), 5_000).get(6, TimeUnit.SECONDS) as JSONObject
                    snapshot.optJSONObject("activeByEngine")?.takeIf { snapshot.optBoolean("verified") && !snapshot.optBoolean("tampered") }
                }.getOrNull()
                for (index in 0 until statuses.length()) {
                    val status = statuses.getJSONObject(index)
                    val id = status.getString("id")
                    if (id !in setOf("codex", "claude") || info.has(id) || (status.optString("installedVersion").isBlank() &&
                            desktopAgents?.optString(id).isNullOrBlank())) continue
                    if (stopping.get()) return
                    val label = if (id == "codex") "Codex" else "Claude Code"
                    if (!fastReattach) update("starting-engine", "正在连接 $label", progress = 0.93f, step = engStep, label = "连接引擎")
                    val connection = newOptionalConnection(id, if (id == "codex") codexLauncher else claudeLauncher, mode, expectedGeneration)
                    try {
                        info.put(id, connection.start())
                        if (id == "codex") codexVersion = status.optString("installedVersion").takeIf { it.isNotBlank() }
                    } catch (error: Exception) {
                        runCatching { connection.close() }
                        if (id == "codex") engine = null else claude = null
                        android.util.Log.w("VmRuntimeService", "$label 未能启动", error)
                    }
                }
            }
            engineInfo = info.toString()
            if (!stopping.get()) {
                // 启动与准备阶段完成，释放唤醒锁避免空闲后台 24/7 持续耗电
                releaseStartupWakeLock()
                val modeTag = if (proot) "免 Root" else "Root"
                val readyText = when {
                    recovered -> "$modeTag 安全模式已就绪"
                    restoredSnapshot -> "$modeTag 环境已就绪，项目备份已恢复"
                    reattached -> if (proot) "PRoot 后台运行中" else "Root 后台运行中"
                    settings.keepRuntimeOnExit && !proot -> "Root 后台运行中"
                    settings.keepRuntimeOnExit -> "PRoot 后台运行中"
                    else -> "$modeTag 环境已就绪"
                }
                hubAutoHealing.set(false)
                update("ready", readyText, progress = 1f, step = stepTotal, label = "已就绪")
                broadcastPowerStateToMux()
                scheduleAsyncRootHardening(mode)
            }
        } catch (error: Exception) {
            if (fastReattach && error is IllegalStateException) throw error
            throw IllegalStateException("$connecting：${error.message ?: "引擎连接失败"}", error)
        }
    }
    private fun fail(reason: String) { stopRuntime(reason, killDaemons = false) }

    private fun hubDisconnected(reason: String) {
        main.post {
            if (agentHub == null || stopping.get()) return@post
            agentHub = null
            synchronized(serverRequests) {
                serverRequests.keys.filter { it.startsWith("agent-hub:") }.toList().forEach { key ->
                    serverRequests.remove(key)?.let { (_, data) ->
                        serverRequestBytes = (serverRequestBytes - data.toString().length).coerceAtLeast(0)
                    }
                }
            }
            // 运行环境目标仍在运行时（前台保活、常驻待命或目标状态仍为 running），Agent Hub 意外闪断
            // 自动执行有界静默重连（对接 guest-mux 自愈），无需用户手动重启环境
            if (shouldSelfHeal() && state == "ready" && !maintaining && hubAutoHealing.compareAndSet(false, true)) {
                val mode = activeMode
                val proot = mode == RUNTIME_MODE_PROOT
                update(state, "Agent 服务正在自动重连…", progress = progress)
                worker.execute {
                    var lastError = reason
                    for (attempt in 1..5) {
                        try {
                            if (attempt == 1) Thread.sleep(1500L) else Thread.sleep(3000L)
                            if (stopping.get() || destroyed.get() || state != "ready" || !shouldSelfHeal()) {
                                hubAutoHealing.set(false)
                                return@execute
                            }
                            val hubConnection = synchronized(processLock) {
                                if (stopping.get() || destroyed.get()) {
                                    hubAutoHealing.set(false)
                                    return@execute
                                }
                                CliRpcConnection(
                                    this@VmRuntimeService,
                                    { engineEvent("agent-hub", it) },
                                    ::hubDisconnected,
                                    if (proot) "launch-agent-hub-proot.sh" else "launch-agent-hub.sh",
                                    mode,
                                    directSocketFile = muxSocketFile("agent-hub", mode),
                                    expectedGeneration = expectedDaemonGeneration(mode),
                                ).also { agentHub = it }
                            }
                            val info = hubConnection.start()
                            if (stopping.get() || destroyed.get() || state != "ready") {
                                synchronized(processLock) {
                                    if (agentHub === hubConnection) agentHub = null
                                }
                                runCatching { hubConnection.close() }
                                hubAutoHealing.set(false)
                                return@execute
                            }
                            main.post {
                                if (!stopping.get() && !destroyed.get() && state == "ready" && agentHub === hubConnection) {
                                    engineInfo = engineInfo?.let { JSONObject(it).put("agentHub", info).toString() }
                                    broadcastPowerStateToMux()
                                    scheduleAsyncRootHardening(mode)
                                    update("ready", if (proot) "PRoot 前台保活已恢复" else "Root 系统保活已恢复", progress = 1f)
                                    // 通知客户端重新连接成功：清掉断线标记并刷新会话与列表，避免恢复后仍显示已断开。
                                    engineEvent("agent-hub", JSONObject().put("method", "hub/reconnected")
                                        .put("params", JSONObject().put("message", "外部 Agent 服务已重新连接")))
                                } else {
                                    synchronized(processLock) {
                                        if (agentHub === hubConnection) agentHub = null
                                    }
                                    worker.execute { runCatching { hubConnection.close() } }
                                }
                                hubAutoHealing.set(false)
                            }
                            return@execute
                        } catch (error: Exception) {
                            lastError = error.message ?: reason
                            android.util.Log.w("VmRuntimeService", "Agent 服务自动重连第 $attempt 次失败：$lastError")
                            agentHub = null
                            if (attempt < 5 && (stopping.get() || destroyed.get() || state != "ready" || !shouldSelfHeal())) {
                                hubAutoHealing.set(false)
                                return@execute
                            }
                        }
                    }
                    main.post {
                        agentHub = null
                        hubAutoHealing.set(false)
                        if (stopping.get() || destroyed.get() || state != "ready") return@post
                        engineInfo = engineInfo?.let { JSONObject(it).put("agentHub", JSONObject().put("error", lastError)).toString() }
                        engineEvent("agent-hub", JSONObject().put("method", "hub/disconnected").put("params", JSONObject().put("message", lastError)))
                        update(state, "外部 Agent 服务已断开 · $lastError。请重启运行环境", progress = progress)
                    }
                }
                return@post
            }
            engineInfo = engineInfo?.let { JSONObject(it).put("agentHub", JSONObject().put("error", reason)).toString() }
            engineEvent("agent-hub", JSONObject().put("method", "hub/disconnected").put("params", JSONObject().put("message", reason)))
            update(state, "外部 Agent 服务已断开 · $reason。请重启运行环境", progress = progress)
        }
    }

    /**
     * 运行环境是否仍应保持自愈：前台/系统保活、常驻待命，或用户目标状态仍为 running
     * （与 START_STICKY 及系统杀进程后的自动恢复口径一致；手动停止会写 stopped/standby）。
     */
    private fun shouldSelfHeal(): Boolean =
        VmRuntimeSelfHeal.shouldHeal(settings.keepRuntimeOnExit, settings.residentStandby, readTargetState())

    private fun requestRestart(mode: String, forceStop: Boolean = true) {
        if (maintaining || state == "backing-up") return
        pendingMaintenance = null
        val targetTag = if (mode == RUNTIME_MODE_PROOT) "免 Root" else "Root"
        if (busy) {
            pendingRestartMode = mode
            val switchStatus = if (activeMode != mode) "正在停止旧环境并切换启动 $targetTag 模式" else "正在重启本地运行环境"
            stopRuntime(null, killDaemons = true, statusText = switchStatus, forceKillDaemons = forceStop)
            return
        }
        val otherMode = if (mode == RUNTIME_MODE_PROOT) RUNTIME_MODE_ROOT else RUNTIME_MODE_PROOT
        val otherLinux = LinuxRuntime(this, otherMode)
        val targetLinux = LinuxRuntime(this, mode)
        val modesToStop = buildList {
            if (shouldStopModeOnRestart(otherLinux.ready, otherLinux.vmProvisioned, daemonPresent(otherMode), otherLinux.hasAnyMuxArtifacts(), forceStop = false)) add(otherMode)
            if (shouldStopModeOnRestart(targetLinux.ready, targetLinux.vmProvisioned, daemonPresent(mode), targetLinux.hasAnyMuxArtifacts(), forceStop = forceStop)) add(mode)
        }
        if (modesToStop.isNotEmpty()) {
            if (!stopping.compareAndSet(false, true)) return
            pendingRestartMode = mode
            busy = true
            val stopText = if (otherMode in modesToStop) "正在停止旧环境并切换启动 $targetTag 模式" else "正在重启本地运行环境"
            startForegroundSafely(stopText)
            update("stopping", stopText, progress = null)
            kotlin.concurrent.thread(name = "restart-detached-mux") {
                val errors = mutableListOf<String>()
                for (m in modesToStop) {
                    try { stopMuxDaemons(m) } catch (error: Exception) { errors += (error.message ?: "停止 $m 后台进程失败") }
                }
                val failure = errors.takeIf { it.isNotEmpty() }?.joinToString("；")
                main.post { finishStop(failure) }
            }
            return
        }
        pendingRestartMode = null
        beginRun(mode)
    }

    private fun enterStandbyMode() {
        val expectedGen = lifecycleGen.incrementAndGet()
        writeTargetState("standby")
        cancelPendingNotificationUpdate()
        main.removeCallbacks(dnsSyncRunnable)
        main.removeCallbacks(wakeLockRenewRunnable)
        releaseAllPowerLocks()
        activeTurnRunning = false
        busy = false
        stopping.set(false)
        reattached = false
        firstTimeSetup = false
        exitStandbyRequested.set(false)
        activeMode = settings.effectiveRuntimeMode
        val standbyText = "Agent 与耗电模块已停止，随时可启动"
        update("standby", standbyText, progress = null, step = 0, label = "", postNotification = false)
        if (!startForegroundSafely(standbyText)) {
            startedByCommand = false
            writeTargetState("stopped")
            update("stopped", "运行环境已停止", progress = null, step = 0, label = "", postNotification = false)
            stopSelf()
            return
        }

        if (activeMode == RUNTIME_MODE_ROOT && settings.chrootSystemHardening) {
            runCatching {
                hardeningExecutor.execute {
                    if (destroyed.get() || stopping.get() || lifecycleGen.get() != expectedGen || state != "standby") return@execute
                    runCatching { RuntimeKeepAliveManager.hardenHostOnlySync(this@VmRuntimeService) }
                }
            }
        }
    }

    private fun requestExitStandby() {
        exitStandbyRequested.set(true)
        lifecycleGen.incrementAndGet()
        writeTargetState("stopped")
        if (busy || daemonPresent(settings.effectiveRuntimeMode)) {
            requestStop(exitStandby = true)
            return
        }
        cancelPendingNotificationUpdate()
        main.removeCallbacks(dnsSyncRunnable)
        main.removeCallbacks(wakeLockRenewRunnable)
        releaseAllPowerLocks()
        activeTurnRunning = false
        startedByCommand = false
        update("stopped", "运行环境已停止", progress = null, step = 0, label = "", postNotification = false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
        stopSelf()
    }

    internal fun stopPowerGuardSerialized(): Exception? = try {
        hardeningExecutor.submit<Unit> {
            RuntimeKeepAliveManager.setRootPowerGuardSync(this@VmRuntimeService, false)
        }.get(16, TimeUnit.SECONDS)
        null
    } catch (e: Exception) {
        (e as? java.util.concurrent.ExecutionException)?.cause as? Exception ?: e
    }

    private fun requestStop(exitStandby: Boolean = false) {
        if (maintaining || state == "backing-up") return
        exitStandbyRequested.set(exitStandby)
        lifecycleGen.incrementAndGet()
        val wantStandby = !exitStandby && settings.residentStandby && !destroyed.get()
        writeTargetState(if (wantStandby) "standby" else "stopped")
        pendingMaintenance = null
        pendingRestartMode = null
        if (busy) { stopRuntime(null, killDaemons = true); return }
        val mode = settings.effectiveRuntimeMode
        val linux = LinuxRuntime(this, mode)
        if (daemonPresent(mode) || (linux.ready && linux.vmProvisioned && linux.hasAnyMuxArtifacts())) {
            if (!stopping.compareAndSet(false, true)) return
            busy = true
            startForegroundSafely("正在停止后台引擎")
            update("stopping", "正在停止后台引擎", progress = null)
            kotlin.concurrent.thread(name = "stop-detached-mux") {
                val errors = mutableListOf<String>()
                if (mode == RUNTIME_MODE_ROOT) {
                    stopPowerGuardSerialized()?.let { errors += (it.message ?: "停止 Root 守卫失败") }
                }
                try { stopMuxDaemons(mode) } catch (error: Exception) { errors += (error.message ?: "停止后台引擎失败") }
                val failure = errors.takeIf { it.isNotEmpty() }?.joinToString("；")
                main.post { finishStop(failure) }
            }
        } else if (wantStandby) {
            enterStandbyMode()
        } else {
            cancelPendingNotificationUpdate()
            startedByCommand = false
            update("stopped", "运行环境已停止", progress = null, step = 0, label = "", postNotification = false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
            stopSelf()
        }
    }

    internal fun stopRuntime(error: String? = null, killDaemons: Boolean = error == null, statusText: String = "正在停止本地引擎", forceKillDaemons: Boolean = false) {
        if (!stopping.compareAndSet(false, true)) return
        lifecycleGen.incrementAndGet()
        synchronized(processLock) { cancelled.set(true) }
        installControl.cancel()
        val mode = activeMode
        update(if (error == null) "stopping" else "error", error ?: statusText, progress = null)
        Thread({
            var failure = error
            fun record(cleanup: Exception) { failure = (failure?.plus("；") ?: "") + cleanup.message }
            // 串行等待所有在途加固任务完成后再停 Root 守卫，彻底杜绝迟到的异步加固删掉停止标记并恢复守卫
            if (killDaemons && mode == RUNTIME_MODE_ROOT) {
                stopPowerGuardSerialized()?.let(::record)
            }
            val profiles = synchronized(profileLock) { profileConnections.values.toList().also { profileConnections.clear() } }
            profiles.forEach { try { it.close() } catch (cleanup: Exception) { record(cleanup) } }
            val (hubConn, engConn, claudeConn, gwConn, cmdProc) = synchronized(processLock) {
                val snap = arrayOf(agentHub, engine, claude, gateway, command)
                agentHub = null; gateway = null; claude = null; engine = null; engineInfo = null; codexVersion = null; command = null
                snap
            }
            listOf(hubConn, engConn, claudeConn, gwConn).forEach { conn ->
                try { (conn as? CliRpcConnection)?.close() } catch (cleanup: Exception) { record(cleanup) }
            }
            recoveringChannels.clear()
            synchronized(serverRequests) { serverRequests.clear(); serverRequestBytes = 0 }
            try { (cmdProc as? ManagedProcess)?.close() } catch (cleanup: Exception) { record(cleanup) }
            val modeLinux = LinuxRuntime(this, mode)
            if (killDaemons && shouldStopModeOnRestart(modeLinux.ready, modeLinux.vmProvisioned, daemonPresent(mode), modeLinux.hasAnyMuxArtifacts(), forceKillDaemons)) {
                try { stopMuxDaemons(mode) } catch (cleanup: Exception) { record(cleanup) }
            }
            if (destroyed.get()) {
                runCatching { hardeningExecutor.shutdownNow() }
                worker.shutdown()
            }
            main.post { finishStop(failure) }
        }, "stop-linux-runtime").start()
    }

    private fun finishStop(failure: String?) {
        busy = false
        stopping.set(false)
        reattached = false
        firstTimeSetup = false
        val queued = pendingMaintenance
        pendingMaintenance = null
        val restartMode = pendingRestartMode
        pendingRestartMode = null
        val incompleteReset = queued?.getStringExtra(EXTRA_OPERATION) == OP_RESET_VM && !resetBackupReady
        val finalFailure = failure ?: if (incompleteReset) "项目备份未完成，已取消重置" else null
        if (queued != null && finalFailure == null && !destroyed.get()) { runMaintenance(queued); return }
        if (restartMode != null && finalFailure == null && !destroyed.get()) {
            val targetTag = if (restartMode == RUNTIME_MODE_PROOT) "免 Root" else "Root"
            update("stopped", "旧环境已停止，正在自动准备 $targetTag 环境", progress = null, step = 0, label = "")
            beginRun(restartMode)
            return
        }
        main.removeCallbacks(dnsSyncRunnable)
        main.removeCallbacks(wakeLockRenewRunnable)
        releaseAllPowerLocks()
        activeTurnRunning = false
        if (finalFailure == null && !destroyed.get() && settings.residentStandby && !exitStandbyRequested.get()) {
            enterStandbyMode()
            return
        }
        exitStandbyRequested.set(false)
        startedByCommand = false
        cancelPendingNotificationUpdate()
        if (finalFailure == null) {
            writeTargetState("stopped")
            update("stopped", "运行环境已停止", progress = null, step = 0, label = "", postNotification = false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)
        } else {
            update("error", finalFailure, progress = null, step = 0, label = "", postNotification = true)
            stopForeground(STOP_FOREGROUND_DETACH)
            // 非手动停止（启动失败、引擎/网关错误、服务意外结束）自动退避恢复。
            (application as? GaliaisApplication)?.runtime?.scheduleRuntimeRecovery(finalFailure)
        }
        stopSelf()
    }

    override fun onDestroy() {
        destroyed.set(true)
        startedByCommand = false
        lifecycleGen.incrementAndGet()
        if (activeInstance === this) activeInstance = null
        cancelPendingNotificationUpdate()
        main.removeCallbacks(dnsSyncRunnable)
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
        networkCallback?.let { cb ->
            runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        main.removeCallbacks(wakeLockRenewRunnable)
        releaseAllPowerLocks()
        activeTurnRunning = false
        if (busy && !stopping.get() && !maintaining) {
            stopRuntime("运行服务已结束，任务未自动重试", killDaemons = !settings.keepRuntimeOnExit)
        } else {
            runCatching { hardeningExecutor.shutdownNow() }
            if (!busy) worker.shutdown()
        }
        observers.clear()
        super.onDestroy()
    }
}
