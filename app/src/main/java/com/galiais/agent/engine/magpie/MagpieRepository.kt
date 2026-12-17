package com.galiais.agent.engine.magpie

import android.app.Application
import android.content.Context
import android.os.Build
import android.system.Os
import android.util.Log
import com.galiais.agent.BuildConfig
import com.galiais.agent.ManagedProcess
import com.galiais.agent.engine.AppSettings
import com.galiais.agent.engine.RUNTIME_MODE_PROOT
import com.galiais.agent.engine.RuntimeClient
import com.galiais.agent.launchPlatformProcess
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 内置 magpie 网关的生命周期管理：
 * - 把 APK 内的 arm64 静态二进制安装到当前 Linux 根系统（PRoot 或 Root chroot）的 `/opt/magpie`；
 * - 由平台脚本托管 `magpie serve --web`，网关监听 3425，网页控制台监听 3430；
 * - 幂等写入内置 `magpie` 服务商，并在网关就绪后从 `/v1/models` 回填模型列表。
 *
 * magpie 以 portable 模式运行（可执行文件旁存在 `data` 目录），所有配置与缓存都留在 `/opt/magpie/data`，
 * 不会污染用户 Linux 主目录。
 */
class MagpieRepository(
    private val app: Application,
    private val settings: AppSettings,
    private val runtime: RuntimeClient,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutex = Mutex()
    private val mutable = MutableStateFlow(MagpieState(runtimeReady = runtime.snapshot.value.ready))
    val state: StateFlow<MagpieState> = mutable.asStateFlow()

    private val logLines = ArrayDeque<String>()
    /** magpie 进程启动代数：每次换 managed 递增，旧 pump 协程据此跳过，避免换进程时旧协程误触发 failOrRestart。 */
    @Volatile private var pumpGeneration = 0L
    private var managed: ManagedProcess? = null
    private var startJob: Job? = null
    private var watchdogJob: Job? = null
    private var autoRestartJob: Job? = null
    @Volatile private var stopping = false
    /** 用户手动停止后的抑制位：期间任何路径都不得重新拉起 magpie，直到用户再次点启动或重启。 */
    @Volatile private var manuallyStopped = false
    /** 本次启动是否因端口被占用而失败：命中则自动换一组端口重试。 */
    @Volatile private var portConflict = false
    /** 运行期看门狗连续探测失败次数；达到阈值即触发自动重启。 */
    @Volatile private var probeFailures = 0
    /** 自动重启已尝试次数，用于指数退避与上限保护；用户手动启动/重启时归零。 */
    @Volatile private var autoRestartAttempts = 0

    init {
        scope.launch {
            runtime.snapshot.collect { snapshot ->
                mutable.update { it.copy(runtimeReady = snapshot.ready) }
                if (snapshot.ready && settings.state.value.magpieAutoStart) startIfIdle()
            }
        }
    }

    /** 幂等写入内置服务商；用户自行修改的模型、路由等字段不会被覆盖。 */
    fun ensureProviderConfigured() {
        val existing = settings.state.value.providers.firstOrNull { it.id == MAGPIE_PROVIDER_ID }
        runCatching {
            if (existing == null) {
                settings.saveProvider(magpieProvider(), apiKey = MAGPIE_GATEWAY_KEY)
            } else if (!existing.hasApiKey) {
                settings.saveProvider(existing, apiKey = MAGPIE_GATEWAY_KEY)
            }
        }.onFailure { Log.w(TAG, "无法写入内置 magpie 服务商", it) }
        mutable.update { it.copy(providerReady = true) }
    }

    /** 网页控制台密钥：首次生成后持久化，保证浏览器登录 cookie 长期有效。 */
    fun webKey(): String {
        val existing = prefs.getString(KEY_WEB_KEY, null)
        if (existing != null && isValidMagpieWebKey(existing)) return existing
        val generated = generateMagpieWebKey()
        prefs.edit().putString(KEY_WEB_KEY, generated).apply()
        return generated
    }

    fun start() {
        if (startJob?.isActive == true) return
        autoRestartJob?.cancel()
        autoRestartAttempts = 0
        manuallyStopped = false
        stopping = false
        startJob = scope.launch { startInternal() }
    }

    /** 用户手动停止：置停止抑制，看门狗/请求守卫/自动重启都不得再拉起，直到用户再点启动。 */
    fun stop() {
        stopping = true
        manuallyStopped = true
        autoRestartJob?.cancel()
        autoRestartAttempts = 0
        probeFailures = 0
        startJob?.takeIf { it.isActive }?.cancel()
        scope.launch { mutex.withLock { stopLocked("magpie 已停止") } }
    }

    fun restart() {
        autoRestartJob?.cancel()
        autoRestartAttempts = 0
        manuallyStopped = false
        scope.launch {
            stopping = true
            startJob?.takeIf { it.isActive }?.cancel()
            mutex.withLock { stopLocked("正在重启 magpie") }
            stopping = false
            startInternal()
        }
    }

    /**
     * 请求守卫：在每次对外提供 magpie 网关前调用。若运行环境已就绪、自动启动开启，
     * 而网关并未运行（停止、异常或进程悄悄退出），立即拉起；正在运行则做一次探活，
     * 探活失败按看门狗阈值处理，连续失败即自动重启。这满足“每次请求发现断开/异常即自动重启”。
     */
    fun ensureRunning() {
        if (stopping || manuallyStopped) return
        if (!settings.state.value.magpieAutoStart) return
        if (!runtime.snapshot.value.ready) return
        val s = state.value
        when {
            s.running -> scope.launch { probeAndHeal() }
            s.busy -> Unit
            else -> {
                autoRestartAttempts = 0
                startIfIdle()
            }
        }
    }

    /** 让「启动/停止」在页面上是一个开关，避免并发重复拉起。 */
    fun toggle() {
        if (state.value.running || state.value.busy) stop() else start()
    }

    private fun startIfIdle() {
        if (manuallyStopped) return
        if (startJob?.isActive == true) return
        if (state.value.phase != MagpiePhase.STOPPED && state.value.phase != MagpiePhase.ERROR) return
        startJob = scope.launch { startInternal() }
    }

    private suspend fun startInternal() = mutex.withLock {
        if (manuallyStopped) return@withLock
        if (managed?.process?.isAlive == true) return@withLock
        val snapshot = runtime.snapshot.value
        if (!snapshot.ready) {
            fail("本地运行环境未就绪，请先在「本地运行环境」里启动 Ubuntu")
            return@withLock
        }
        if (!magpieAbiSupported(Build.SUPPORTED_ABIS.toList())) {
            fail("内置 magpie 仅支持 arm64 设备，当前设备为 ${Build.SUPPORTED_ABIS.firstOrNull() ?: "未知架构"}")
            return@withLock
        }
        ensureProviderConfigured()
        val key = webKey()
        mutable.update {
            it.copy(
                phase = MagpiePhase.INSTALLING,
                message = "正在安装 magpie 运行时",
                webKey = key,
                lastError = null,
            )
        }
        try {
            installBinary(snapshot.mode)
            mutable.update { it.copy(phase = MagpiePhase.STARTING, message = "正在启动 magpie 网关") }
            val scriptName = if (snapshot.mode == RUNTIME_MODE_PROOT) "launch-magpie-proot.sh" else "launch-magpie.sh"
            val script = File(app.filesDir, "vm-runtime/$scriptName")
            check(script.isFile) { "缺少 $scriptName 启动脚本，请先重启本地运行环境" }
            // 端口被占用（别的服务或上次残留）时自动顺延：每次尝试换一组端口。
            var attempt = 0
            while (true) {
                val gatewayPort = MAGPIE_GATEWAY_PORT + attempt
                val webPort = MAGPIE_WEB_PORT + attempt
                portConflict = false
                val process = launchPlatformProcess(
                    app,
                    snapshot.mode,
                    script,
                    emptyList(),
                    mapOf(
                        "MAGPIE_WEB_KEY" to key,
                        "MAGPIE_BIN" to MAGPIE_GUEST_BIN,
                        "MAGPIE_WEB_ADDR" to "127.0.0.1:$webPort",
                        "MAGPIE_ADDR" to "127.0.0.1:$gatewayPort",
                    ),
                )
                managed = process
                pumpGeneration++
                val output = process.process.inputStream.bufferedReader()
                process.acknowledge(output)
                pump(process.process, output)
                if (awaitHealthy(process.process, key, gatewayPort, webPort)) {
                    mutable.update {
                        it.copy(
                            phase = MagpiePhase.RUNNING,
                            message = "magpie 网关运行中",
                            gatewayPort = gatewayPort,
                            webPort = webPort,
                            lastError = null,
                        )
                    }
                    syncProviderEndpoint(gatewayPort)
                    autoRestartAttempts = 0
                    startWatchdog()
                    refreshProviderModels()
                    return@withLock
                }
                runCatching { process.close(3) }
                if (managed === process) managed = null
                // 端口被占用才换端口重试；其它原因直接走失败/自动重启。
                if (!portConflict || attempt >= MAGPIE_MAX_PORT_ATTEMPTS) {
                    failOrRestart(
                        if (portConflict) "magpie 端口 $gatewayPort/$webPort 被占用，已尝试 ${attempt + 1} 组端口"
                        else "magpie 网关启动超时",
                    )
                    return@withLock
                }
                attempt++
                appendLog("端口 $gatewayPort/$webPort 被占用，改用 $gatewayPort/${webPort + 1}")
            }
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) throw error
            runCatching { managed?.close(3) }
            managed = null
            failOrRestart(error.message ?: "magpie 启动失败")
        }
    }

    /** 端口顺延后同步内置服务商的网关地址，Agent 才能走到实际端口。 */
    private fun syncProviderEndpoint(gatewayPort: Int) {
        val baseUrl = magpieGatewayBaseUrl(gatewayPort)
        val current = settings.state.value.providers.firstOrNull { it.id == MAGPIE_PROVIDER_ID } ?: return
        if (current.baseUrl == baseUrl) return
        runCatching { settings.saveProvider(current.copy(baseUrl = baseUrl)) }
            .onFailure { Log.w(TAG, "无法同步 magpie 服务商网关地址", it) }
    }

    private fun stopLocked(message: String) {
        stopWatchdog()
        val current = managed
        managed = null
        if (current != null) runCatching { current.close(5) }
        mutable.update {
            it.copy(
                phase = MagpiePhase.STOPPED,
                message = message,
                runtimeReady = runtime.snapshot.value.ready,
                lastError = null,
            )
        }
        stopping = false
    }

    private fun fail(message: String) {
        if (stopping) return
        mutable.update { it.copy(phase = MagpiePhase.ERROR, message = message, lastError = message) }
    }

    /** 启动失败或进程退出后：自动启动开启时按退避重启，达到上限才停在 ERROR。 */
    private fun failOrRestart(message: String) {
        if (stopping || manuallyStopped) return
        if (!settings.state.value.magpieAutoStart) {
            fail(message)
            return
        }
        scheduleAutoRestart(message)
    }

    /** 排队一次自动重启；指数退避、上限保护、并发去重。 */
    @Synchronized
    private fun scheduleAutoRestart(reason: String) {
        if (stopping || manuallyStopped) return
        if (autoRestartJob?.isActive == true) return
        stopWatchdog()
        if (!settings.state.value.magpieAutoStart) {
            fail(reason)
            return
        }
        if (autoRestartAttempts >= MAGPIE_MAX_AUTO_RESTARTS) {
            fail("$reason（已自动重启 $autoRestartAttempts 次仍失败，请手动重试）")
            return
        }
        val delayMs = magpieAutoRestartBackoffMs(autoRestartAttempts)
        autoRestartAttempts++
        appendLog("自动重启 #$autoRestartAttempts：$reason（${delayMs / 1000}s 后）")
        mutable.update {
            it.copy(
                phase = MagpiePhase.STARTING,
                message = "magpie 异常：$reason，${delayMs / 1000}s 后自动重启",
                lastError = reason,
            )
        }
        autoRestartJob = scope.launch {
            delay(delayMs)
            if (stopping) return@launch
            if (!runtime.snapshot.value.ready) {
                fail("$reason（本地运行环境已停止，暂停自动重启）")
                return@launch
            }
            startJob?.takeIf { it.isActive }?.cancel()
            mutex.withLock { stopLocked("正在自动重启 magpie") }
            startInternal()
        }
    }

    /** 运行期看门狗：只要网关在运行，就周期性探活；连续失败即自动重启。 */
    private fun startWatchdog() {
        stopWatchdog()
        probeFailures = 0
        watchdogJob = scope.launch {
            while (isActive) {
                delay(MAGPIE_WATCHDOG_INTERVAL_MS)
                if (stopping || state.value.phase != MagpiePhase.RUNNING) continue
                if (probeHello()) {
                    probeFailures = 0
                    continue
                }
                probeFailures++
                appendLog("看门狗：网关探测失败（$probeFailures/$MAGPIE_WATCHDOG_FAIL_THRESHOLD）")
                if (probeFailures >= MAGPIE_WATCHDOG_FAIL_THRESHOLD) {
                    probeFailures = 0
                    // 另起协程排队重启，避免取消自身看门狗协程打断后续清理。
                    scope.launch { scheduleAutoRestart("网关连续 $MAGPIE_WATCHDOG_FAIL_THRESHOLD 次无响应") }
                }
            }
        }
    }

    private fun stopWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = null
    }

    /** 请求前的一次探活：失败累计到阈值即重启，供 ensureRunning() 使用。 */
    private suspend fun probeAndHeal() {
        if (stopping || state.value.phase != MagpiePhase.RUNNING) return
        if (probeHello()) {
            probeFailures = 0
            return
        }
        probeFailures++
        appendLog("请求前探测失败（$probeFailures/$MAGPIE_WATCHDOG_FAIL_THRESHOLD）")
        if (probeFailures >= MAGPIE_WATCHDOG_FAIL_THRESHOLD) {
            probeFailures = 0
            scheduleAutoRestart("请求前连续 $MAGPIE_WATCHDOG_FAIL_THRESHOLD 次探测失败")
        }
    }

    private fun installBinary(mode: String) {
        val root = File(app.filesDir, if (mode == RUNTIME_MODE_PROOT) "linux-proot" else "linux")
        check(root.isDirectory) { "未找到 Linux 根文件系统" }
        val directory = File(root, MAGPIE_GUEST_DIR.removePrefix("/"))
        check(directory.isDirectory || directory.mkdirs()) { "无法创建 magpie 安装目录" }
        val data = File(directory, "data")
        if (!data.isDirectory) check(data.mkdirs()) { "无法创建 magpie 数据目录" }
        val target = File(directory, "magpie")
        val stamp = File(directory, ".installed")
        val expected = "${BuildConfig.VERSION_CODE}:${target.length()}"
        val installed = runCatching { stamp.takeIf { it.isFile }?.readText()?.trim() }.getOrNull()
        if (target.isFile && installed == expected) return
        // stamp 失配时先删，保证任何中断路径下次都全量重装（否则 stamp 被旧 versionCode 钉死，每次启动都覆盖运行中的二进制）。
        stamp.delete()
        val partial = File(directory, "magpie.part")
        app.assets.open(MAGPIE_BINARY_ASSET).use { input ->
            partial.outputStream().use { output ->
                input.copyTo(output, 1 shl 20)
                output.fd.sync()
            }
        }
        Os.chmod(partial.absolutePath, "755".toInt(8))
        check(partial.renameTo(target)) { "无法安装 magpie 可执行文件" }
        stamp.writeText("${BuildConfig.VERSION_CODE}:${target.length()}")
    }

    private fun pump(process: Process, stdout: BufferedReader) {
        val myGeneration = pumpGeneration
        scope.launch {
            runCatching {
                while (true) {
                    if (pumpGeneration != myGeneration) break
                    val line = stdout.readLine() ?: break
                    if (line.isNotBlank()) {
                        if (line.contains("address already in use")) portConflict = true
                        appendLog(line)
                    }
                }
            }
        }
        scope.launch {
            runCatching {
                process.errorStream.bufferedReader().use { reader ->
                    while (true) {
                        if (pumpGeneration != myGeneration) break
                        val line = reader.readLine() ?: break
                        if (line.isNotBlank()) {
                            if (line.contains("address already in use")) portConflict = true
                            appendLog(line)
                        }
                    }
                }
            }
        }
        scope.launch {
            val code = runCatching { process.waitFor() }.getOrDefault(-1)
            // 已被 stop/restart 接管的进程不算异常退出（代数过期、managed 换人或清空）。
            if (pumpGeneration != myGeneration || managed !== process) return@launch
            managed = null
            if (stopping) return@launch
            if (state.value.phase == MagpiePhase.RUNNING || state.value.phase == MagpiePhase.STARTING) {
                appendLog("magpie 进程已退出（退出码 $code）")
                failOrRestart("magpie 进程退出（$code）")
            }
        }
    }

    private fun appendLog(line: String) {
        synchronized(logLines) {
            if (logLines.size >= MAX_LOG_LINES) logLines.removeFirst()
            logLines.addLast(line.take(500))
        }
        mutable.update { it.copy(log = synchronized(logLines) { logLines.toList() }) }
    }

    private suspend fun awaitHealthy(process: Process, key: String, gatewayPort: Int, webPort: Int): Boolean {
        val deadline = System.currentTimeMillis() + HEALTH_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (stopping) return false
            if (!process.isAlive) return false
            // 网关健康只说明该端口上有人在应答，未必是本进程（可能是上次崩溃残留、或别的 magpie）。
            // 再核对网页控制台确实接受本机密钥，否则内嵌网页会显示 Sign in。
            if (probeHello(gatewayPort) && probeWebKey(key, webPort)) return true
            delay(500)
        }
        return false
    }

    /** 用本机密钥访问网页控制台，只有回 303（换 cookie）才算这个 magpie 是我们的。 */
    private fun probeWebKey(key: String, webPort: Int): Boolean {
        if (key.isEmpty()) return false
        return runCatching {
            val connection = (URL(magpieWebUrl(key, webPort)).openConnection() as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 1500
                requestMethod = "GET"
                instanceFollowRedirects = false
            }
            try {
                magpieWebKeyAccepted(connection.responseCode)
            } finally {
                connection.disconnect()
            }
        }.getOrDefault(false)
    }

    private fun probeHello(port: Int = state.value.gatewayPort): Boolean = runCatching {
        val connection = (URL(magpieHealthUrl(port)).openConnection() as HttpURLConnection).apply {
            connectTimeout = 1500
            readTimeout = 1500
            requestMethod = "GET"
        }
        try {
            val code = connection.responseCode
            if (code in 200..299) {
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                JSONObject(body).optString("name") == "magpie"
            } else {
                false
            }
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)

    private suspend fun refreshProviderModels() {
        val models = fetchModels()
        if (models.isEmpty()) return
        val current = settings.state.value.providers.firstOrNull { it.id == MAGPIE_PROVIDER_ID } ?: return
        if (current.models == models) return
        runCatching { settings.saveProvider(current.copy(models = models)) }
            .onFailure { Log.w(TAG, "无法回填 magpie 模型列表", it) }
    }

    private fun fetchModels(): List<String> = runCatching {
        val connection = (URL("${magpieGatewayBaseUrl(state.value.gatewayPort)}/models").openConnection() as HttpURLConnection).apply {
            connectTimeout = 2500
            readTimeout = 4000
            requestMethod = "GET"
            setRequestProperty("Authorization", "Bearer $MAGPIE_GATEWAY_KEY")
        }
        try {
            if (connection.responseCode !in 200..299) {
                emptyList()
            } else {
                parseMagpieModels(connection.inputStream.bufferedReader().use { it.readText() })
            }
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(emptyList())

    private companion object {
        const val TAG = "Magpie"
        const val PREFS_NAME = "galiais-magpie"
        const val KEY_WEB_KEY = "webKey"
        const val MAX_LOG_LINES = 60
        const val HEALTH_TIMEOUT_MS = 120_000L
    }
}
