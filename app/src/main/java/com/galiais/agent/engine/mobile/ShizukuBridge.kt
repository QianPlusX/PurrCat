package com.galiais.agent.engine.mobile

import com.galiais.agent.BuildConfig.APP_NAME
import android.app.Application
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.DeadObjectException
import android.os.IBinder
import android.os.RemoteException
import com.galiais.agent.BuildConfig
import com.galiais.agent.engine.fs.RootFsDaemon
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import rikka.shizuku.Shizuku

data class ShizukuStatus(
    val installed: Boolean = false,
    val binderAlive: Boolean = false,
    val permissionGranted: Boolean = false,
    val serviceBound: Boolean = false,
    val uid: Int = -1,
    val version: Int = -1,
) {
    val ready: Boolean get() = binderAlive && permissionGranted
}

/**
 * Shizuku 免 Root 进阶提权桥（第三级后端：`Root > Shizuku > Accessibility`）：
 * - 在未 Root 但开启了无线调试 Shizuku 的手机上，自动通过官方 UserService AIDL 解锁 `uid=2000` (shell) 级能力；
 * - 未安装或未启动 Shizuku 时零崩溃静默降级为无障碍服务。
 */
internal class ShizukuBridge(private val app: Application) {
    private val statusFlow = MutableStateFlow(ShizukuStatus())
    val status: StateFlow<ShizukuStatus> = statusFlow.asStateFlow()

    private val bindMutex = Mutex()
    @Volatile private var service: IGaliaisShizukuService? = null
    @Volatile private var pendingBind: CompletableDeferred<IGaliaisShizukuService>? = null
    private var listenersRegistered = false

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        Shizuku.UserServiceArgs(ComponentName(app.packageName, GaliaisShizukuUserService::class.java.name))
            .daemon(false)
            .processNameSuffix("shizuku_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = if (binder != null && binder.pingBinder()) IGaliaisShizukuService.Stub.asInterface(binder) else null
            service = svc
            val pending = pendingBind
            if (svc != null) {
                pending?.complete(svc)
            } else {
                pending?.completeExceptionally(IllegalStateException("Shizuku UserService Binder 无效"))
            }
            if (pendingBind === pending) pendingBind = null
            refreshStatus()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            refreshStatus()
        }

        override fun onBindingDied(name: ComponentName?) {
            service = null
            val pending = pendingBind
            pending?.completeExceptionally(IllegalStateException("Shizuku UserService 连接已中止"))
            if (pendingBind === pending) pendingBind = null
            refreshStatus()
        }

        override fun onNullBinding(name: ComponentName?) {
            service = null
            val pending = pendingBind
            pending?.completeExceptionally(IllegalStateException("Shizuku UserService 返回空绑定"))
            if (pendingBind === pending) pendingBind = null
            refreshStatus()
        }
    }

    private val receivedListener = Shizuku.OnBinderReceivedListener { refreshStatus() }
    private val deadListener = Shizuku.OnBinderDeadListener {
        service = null
        pendingBind?.completeExceptionally(IllegalStateException("Shizuku 服务已断开"))
        pendingBind = null
        refreshStatus()
    }
    private val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
        if (requestCode == REQ_PERMISSION) refreshStatus()
    }

    init {
        ensureListeners()
        refreshStatus()
    }

    private fun ensureListeners() {
        if (listenersRegistered) return
        listenersRegistered = true
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(receivedListener)
            Shizuku.addBinderDeadListener(deadListener)
            Shizuku.addRequestPermissionResultListener(permissionListener)
        }
    }

    fun isShizukuAppInstalled(): Boolean = runCatching {
        app.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
        true
    }.getOrDefault(false)

    fun refreshStatus(): ShizukuStatus {
        val installed = isShizukuAppInstalled()
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val granted = if (alive) {
            runCatching {
                !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        } else false
        val ver = if (alive) runCatching { Shizuku.getVersion() }.getOrDefault(-1) else -1
        val activeSvc = service?.takeIf { runCatching { it.asBinder().pingBinder() }.getOrDefault(false) }
        if (activeSvc == null) service = null
        val bound = activeSvc != null
        val uid = if (activeSvc != null) runCatching { activeSvc.uid }.getOrDefault(-1)
            else if (alive) runCatching { Shizuku.getUid() }.getOrDefault(-1)
            else -1
        val next = ShizukuStatus(
            installed = installed,
            binderAlive = alive,
            permissionGranted = granted,
            serviceBound = bound,
            uid = uid,
            version = ver,
        )
        statusFlow.value = next
        return next
    }

    fun requestPermission(): Boolean {
        val st = refreshStatus()
        if (!st.binderAlive) return false
        if (st.permissionGranted) return true
        return runCatching {
            if (!Shizuku.isPreV11()) {
                Shizuku.requestPermission(REQ_PERMISSION)
                true
            } else false
        }.getOrDefault(false)
    }

    internal suspend fun ensureService(): IGaliaisShizukuService = bindMutex.withLock {
        val existing = service
        if (existing != null && runCatching { existing.asBinder().pingBinder() }.getOrDefault(false)) {
            return existing
        }
        val st = refreshStatus()
        check(st.binderAlive) { "Shizuku 服务未运行，请先打开 Shizuku 并通过无线调试启动" }
        check(st.permissionGranted) { "尚未向 $APP_NAME 授予 Shizuku 权限，请在「设置 → 手机操控」中点击授权 Shizuku" }
        val deferred = CompletableDeferred<IGaliaisShizukuService>()
        pendingBind = deferred
        withContext(Dispatchers.Main) {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }
        try {
            withTimeout(8_000L) { deferred.await() }
        } catch (e: Exception) {
            if (pendingBind === deferred) pendingBind = null
            runCatching {
                withContext(Dispatchers.Main) {
                    Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
                }
            }
            throw IllegalStateException("连接 Shizuku UserService 超时：${e.message}", e)
        }
    }

    fun cancelCurrent() {
        runCatching { service?.cancelCurrent() }
    }

    /** 通过 ParcelFileDescriptor 管道直接流式接收 Shizuku 命令原始二进制输出（彻底规避 Binder 1MB 限制，适用于 screencap -p 等）。 */
    suspend fun execToFile(command: String, destFile: java.io.File, timeoutSec: Int = 25, maxBytes: Long = 32L * 1024 * 1024): Int =
        withContext(Dispatchers.IO) {
            var lastErr: Exception? = null
            for (attempt in 0..1) {
                val svc = ensureService()
                destFile.parentFile?.mkdirs()
                val pipe = android.os.ParcelFileDescriptor.createPipe()
                val readFd = pipe[0]
                val writeFd = pipe[1]
                var readErr: Exception? = null
                val readerThread = Thread({
                    try {
                        android.os.ParcelFileDescriptor.AutoCloseInputStream(readFd).use { ins ->
                            destFile.outputStream().use { out ->
                                val buf = ByteArray(32_768)
                                var total = 0L
                                while (true) {
                                    val n = ins.read(buf)
                                    if (n < 0) break
                                    total += n
                                    if (total > maxBytes) {
                                        throw IllegalStateException("Shizuku 输出超过 ${maxBytes / (1024 * 1024)} MB")
                                    }
                                    out.write(buf, 0, n)
                                }
                                out.flush()
                            }
                        }
                    } catch (e: Exception) {
                        readErr = e
                    }
                }, "shizuku-fd-reader").apply { isDaemon = true; start() }
                try {
                    val exitCode = try {
                        svc.execToFd(command, timeoutSec, writeFd)
                    } catch (e: Exception) {
                        service = null
                        refreshStatus()
                        if (attempt == 0 && (e is DeadObjectException || e is RemoteException) && refreshStatus().ready) {
                            lastErr = e
                            continue
                        }
                        throw IllegalStateException("Shizuku 流式执行失败：${e.message}", e)
                    } finally {
                        runCatching { writeFd.close() }
                    }
                    readerThread.join(10_000L)
                    readErr?.let { throw it }
                    return@withContext exitCode
                } finally {
                    runCatching { writeFd.close() }
                    runCatching { readFd.close() }
                }
            }
            throw IllegalStateException("Shizuku 流式执行失败：${lastErr?.message}", lastErr)
        }

    suspend fun exec(command: String, timeoutSec: Int = 25, retryOnDisconnect: Boolean = true): RootFsDaemon.ExecOutput = withContext(Dispatchers.IO) {
        val lastAttempt = if (retryOnDisconnect) 1 else 0
        var lastErr: Exception? = null
        for (attempt in 0..lastAttempt) {
            val svc = ensureService()
            val raw = try {
                svc.exec(command, timeoutSec)
            } catch (e: Exception) {
                service = null
                val st = refreshStatus()
                if (attempt < lastAttempt && (e is DeadObjectException || e is RemoteException) && st.ready) {
                    lastErr = e
                    continue
                }
                throw IllegalStateException("Shizuku 执行失败：${e.message}", e)
            }
            val obj = runCatching { JSONObject(raw) }.getOrNull()
                ?: return@withContext RootFsDaemon.ExecOutput(1, raw)
            return@withContext RootFsDaemon.ExecOutput(obj.optInt("exitCode", 1), obj.optString("stdout"))
        }
        throw IllegalStateException("Shizuku 执行失败：${lastErr?.message}", lastErr)
    }

    companion object {
        private const val REQ_PERMISSION = 4910
    }
}
