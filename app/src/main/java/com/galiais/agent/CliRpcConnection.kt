package com.galiais.agent

import com.galiais.agent.BuildConfig.APP_NAME
import android.content.Context
import com.galiais.agent.engine.RUNTIME_MODE_ROOT
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class CliRpcException(val code: Int, message: String, val data: Any?) : Exception(message)

internal fun isValidRpcTimeoutMs(timeoutMs: Long): Boolean =
    timeoutMs == CliRpcConnection.NO_TIMEOUT_MS || timeoutMs in 1L..CliRpcConnection.MAX_TIMEOUT_MS

/** Only the primary consumer may acknowledge a replay, after successful dispatch. */
internal class DeliveredEvent(
    line: String,
    val confirm: (JSONObject) -> Unit,
    val fail: (String) -> Unit,
) : JSONObject(line) {
    constructor(line: String, confirm: (JSONObject) -> Unit) : this(line, confirm, {})
    val delivery = remove("galiaisDelivery") as JSONObject
    val replayed = (remove("galiaisReplayed") as? Boolean) == true
}

internal class ReplayCursor {
    private val positions = linkedMapOf<String, Long>()
    suspend fun consume(data: JSONObject, handle: suspend () -> Unit) {
        if (data !is DeliveredEvent) return handle()
        val epoch = data.delivery.getString("epoch")
        val seq = data.delivery.getLong("seq")
        require(epoch.isNotBlank() && seq > 0)
        val previous = positions[epoch]
        if (previous == null || previous < seq) {
            if (previous == null) positions[epoch] = seq - 1
            check(positions[epoch] == seq - 1) { "事件序号不连续，请核对会话历史" }
            handle()
            positions[epoch] = seq
            if (positions.size > 128) positions.remove(positions.keys.first())
        }
        data.confirm(data.delivery)
    }
}

class CliRpcConnection(private val context: Context, private val event: (JSONObject) -> Unit,
    private val stopped: (String) -> Unit, private val launcher: String = "launch-engine.sh",
    private val mode: String = RUNTIME_MODE_ROOT,
    private val arguments: List<String> = emptyList(),
    private val directSocketFile: File? = null,
    private val expectedGeneration: String? = null) : AutoCloseable {
    companion object {
        const val NO_TIMEOUT_MS = 0L
        const val MAX_TIMEOUT_MS = 1_800_000L
    }

    private val sequence = AtomicLong()
    private val connectionId = newId()
    private val pending = ConcurrentHashMap<String, CompletableFuture<Any?>>()
    private val closeCause = AtomicReference<Exception?>(null)
    private val isClosed get() = closeCause.get() != null
    private val failureReported = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private val recovering = AtomicBoolean(false)
    private val backendGeneration = AtomicLong()
    private val launched = CompletableFuture<Unit>()
    private val writer = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(64))
    private val reader = Executors.newFixedThreadPool(2)
    private val timers = Executors.newSingleThreadScheduledExecutor()
    private val queuedBytes = AtomicLong()
    @Volatile private var process: Process? = null
    @Volatile private var ownedProcess: ManagedProcess? = null
    @Volatile private var directSocket: android.net.LocalSocket? = null

    @Synchronized fun start(): JSONObject {
        ensureOpen()
        check(process == null && directSocket == null) { "引擎已经启动" }
        require(launcher in setOf(
            "launch-engine.sh", "launch-claude.sh", "launch-gateway.sh", "launch-agent-hub.sh",
            "launch-engine-proot.sh", "launch-claude-proot.sh", "launch-gateway-proot.sh", "launch-agent-hub-proot.sh",
            "run-linux.sh", "run-proot.sh",
        )) { "未知引擎启动器" }
        val attachedSocket = directSocketFile?.let { tryOpenDirectMuxSocket(it, expectedGeneration) }
        if (attachedSocket != null) {
            directSocket = attachedSocket
            if (isClosed) {
                runCatching { attachedSocket.close() }
                throw closeCause.get() ?: IllegalStateException("引擎连接已关闭")
            }
            launched.complete(Unit)
            reader.execute {
                try {
                    val input = java.io.InputStreamReader(attachedSocket.inputStream, strictUtf8Decoder()).buffered()
                    while (!isClosed) {
                        val line = boundedTextLine(input) ?: break
                        if (line.isNotBlank()) {
                            val packet = if (line.startsWith("{\"galiaisDelivery\":")) DeliveredEvent(line, ::acknowledge, ::failure) else JSONObject(line)
                            receive(packet)
                        }
                    }
                    if (!isClosed) failure("后台引擎通道已断开")
                } catch (error: Exception) { if (!isClosed) failure(error.message ?: "读取引擎失败") }
            }
        } else {
            val managed = launchPlatformProcess(context, mode, File(context.filesDir, "vm-runtime/$launcher"), arguments)
            ownedProcess = managed
            val child = managed.process
            process = child
            if (isClosed) {
                runCatching { managed.close() }
                throw closeCause.get() ?: IllegalStateException("引擎连接已关闭")
            }
            reader.execute {
                try {
                    val input = java.io.InputStreamReader(child.inputStream, strictUtf8Decoder()).buffered()
                    managed.acknowledge(input)
                    launched.complete(Unit)
                    while (!isClosed) {
                        val line = boundedTextLine(input) ?: break
                        if (line.isNotBlank()) {
                            val packet = if (line.startsWith("{\"galiaisDelivery\":")) DeliveredEvent(line, ::acknowledge, ::failure) else JSONObject(line)
                            receive(packet)
                        }
                    }
                    if (!isClosed) failure("引擎连接结束，退出码 ${child.waitFor()}")
                } catch (error: Exception) { if (!isClosed) failure(error.message ?: "读取引擎失败") }
            }
            reader.execute {
                try {
                    BufferedInputStream(child.errorStream).use { input ->
                        val decoder = Charsets.UTF_8.newDecoder()
                            .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
                            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
                        val readerErr = java.io.BufferedReader(java.io.InputStreamReader(input, decoder))
                        while (!isClosed) {
                            val line = readerErr.readLine() ?: break
                            recordStderrLine(line)
                            if (line.contains("No usable sandbox")) event(JSONObject().put("type", "platform-warning").put("message", "引擎仍要求当前设备不支持的沙箱，请检查引擎配置"))
                        }
                    }
                } catch (_: java.io.IOException) {
                    if (!isClosed) failure("引擎诊断通道断开")
                } catch (_: Exception) {
                    // 诊断流异常不导致引擎进程崩溃
                }
            }
        }
        try {
            launched.get(35, TimeUnit.SECONDS)
            val emulatedGuest = mode == com.galiais.agent.engine.RUNTIME_MODE_PROOT &&
                android.os.Build.SUPPORTED_ABIS.firstOrNull() == "x86_64" &&
                (android.os.Build.VERSION.SDK_INT == 28 || android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE) > 4096)
            val initializeTimeoutMs = if (emulatedGuest) 120_000L else 30_000L
            val result = request("initialize", JSONObject().put("clientInfo", JSONObject()
                .put("name", "galiais_android").put("title", "$APP_NAME Android").put("version", BuildConfig.VERSION_NAME))
                .put("capabilities", JSONObject().put("experimentalApi", true))
                .put("galiaisReplay", 1).put("galiaisWindow", 96)
                .put("galiaisKeepAlive", (context.applicationContext as GaliaisApplication).settings.state.value.keepRuntimeOnExit), initializeTimeoutMs).get()
            notify("initialized", JSONObject())
            started.set(true)
            return result as? JSONObject ?: error("引擎返回了无效启动状态")
        } catch (error: Exception) {
            val cause = (error as? ExecutionException)?.cause as? Exception ?: error
            try { close(cause) } catch (cleanup: Exception) { cause.addSuppressed(cleanup) }
            throw cause
        }
    }
    @Synchronized fun request(method: String, params: JSONObject? = null, timeoutMs: Long = 120_000): CompletableFuture<Any?> {
        ensureOpen()
        check(process != null || directSocket != null) { "引擎尚未启动" }
        check(!recovering.get()) { "引擎正在恢复，请稍后重试" }
        require(method.isNotBlank() && method.length <= 200) { "引擎方法无效" }
        require(isValidRpcTimeoutMs(timeoutMs)) { "引擎超时范围无效" }
        check(pending.size < 64) { "等待中的引擎请求过多，请稍后再试" }
        val id = "android-$connectionId-${sequence.incrementAndGet()}"
        val future = CompletableFuture<Any?>()
        pending[id] = future
        try {
            val timeout = if (timeoutMs > 0L) timers.schedule({ pending.remove(id)?.completeExceptionally(java.util.concurrent.TimeoutException("引擎请求超时：$method；执行结果未知，未自动重试。请先核对任务状态")) }, timeoutMs, TimeUnit.MILLISECONDS) else null
            future.whenComplete { _, failure ->
                timeout?.cancel(false)
                pending.remove(id, future)
                if (method == "thread/sample" && !isClosed && (future.isCancelled || failure is java.util.concurrent.TimeoutException)) {
                    try { request("thread/sample/cancel", JSONObject().put("requestId", id)) }
                    catch (e: Exception) { android.util.Log.w("GALIAIS", "取消 Codex 标题请求失败", e) }
                }
            }
            send(JSONObject().put("id", id).put("method", method).apply { if (params != null) put("params", params) })
        } catch (error: Exception) { pending.remove(id); future.completeExceptionally(closeCause.get() ?: error) }
        return future
    }
    fun notify(method: String, params: JSONObject, muxControl: Boolean = false) =
        send(JSONObject().put("method", method).put("params", params), muxControl = muxControl)
    fun respond(id: Any, result: Any?) = send(JSONObject().put("id", id).put("result", result ?: JSONObject.NULL))
    fun reject(id: Any, code: Int, message: String) = send(JSONObject().put("id", id).put("error", JSONObject().put("code", code).put("message", message)))
    private fun send(packet: JSONObject, muxControl: Boolean = false) {
        ensureOpen()
        val generation = backendGeneration.get()
        val bytes = (packet.toString() + "\n").toByteArray(Charsets.UTF_8)
        require(bytes.size <= 16 * 1024 * 1024) { "引擎消息超过 16 MB" }
        val size = bytes.size.toLong()
        if (queuedBytes.addAndGet(size) > 16 * 1024 * 1024) {
            queuedBytes.addAndGet(-size)
            error("请求未发送：发送队列已满，请稍后重试")
        }
        try {
            writer.execute {
                try {
                    ensureOpen()
                    if (!muxControl && generation != backendGeneration.get()) return@execute
                    val output = directSocket?.outputStream ?: process?.outputStream ?: error("引擎尚未启动")
                    output.write(bytes); output.flush()
                } catch (error: Exception) { if (!isClosed) failure(error.message ?: "发送引擎消息失败") }
                finally { queuedBytes.addAndGet(-size) }
            }
        } catch (error: Exception) { queuedBytes.addAndGet(-size); throw error }
    }
    private val pendingAck = AtomicReference<JSONObject?>()
    private fun acknowledge(receipt: JSONObject) {
        if (isClosed || pendingAck.getAndSet(receipt) != null) return
        try {
            timers.schedule({
                val ack = pendingAck.getAndSet(null) ?: return@schedule
                if (!isClosed) runCatching { notify("galiais/ack", ack, muxControl = true) }
                    .onFailure { failure("无法确认离线事件，请重新连接") }
            }, 24L, TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // A closed proxy must leave delivery pending for the next connection.
        }
    }

    private fun receive(packet: JSONObject) {
        if (packet.has("method")) {
            when (packet.optString("method")) {
                "galiais/daemonRestarting" -> {
                    recovering.set(true)
                    backendGeneration.incrementAndGet()
                    val error = IllegalStateException("引擎已重启，操作结果未知；请核对任务状态后重试")
                    pending.values.toList().forEach { it.completeExceptionally(error) }
                }
                "galiais/daemonRecovered" -> recovering.set(false)
            }
            event(packet)
            return
        }
        val id = packet.opt("id")?.toString() ?: error("引擎响应缺少 ID")
        val future = pending.remove(id) ?: return
        val error = packet.optJSONObject("error")
        if (error != null) future.completeExceptionally(CliRpcException(error.getInt("code"), error.getString("message"), error.opt("data")))
        else if (packet.has("result")) future.complete(packet.opt("result").takeUnless { it == JSONObject.NULL })
        else future.completeExceptionally(IllegalStateException("引擎响应既无结果也无错误"))
    }
    private val stderrTail = ArrayDeque<String>()
    private var stderrTailChars = 0

    private fun recordStderrLine(line: String) {
        val clean = line.trim().take(512)
        if (clean.isEmpty()) return
        val redacted = clean.replace(Regex("(Bearer\\s+|sk-|AIza|ghp_|gho_|x-api-key[\"':=\\s]+)[^\\s\"',;}]+", RegexOption.IGNORE_CASE), "$1[redacted]")
        synchronized(stderrTail) {
            stderrTail.addLast(redacted)
            stderrTailChars += redacted.length
            while (stderrTail.size > 40 || stderrTailChars > 16_384) {
                stderrTailChars -= stderrTail.removeFirst().length
            }
        }
    }

    internal fun recentStderrSummary(): String = synchronized(stderrTail) {
        stderrTail.takeLast(6).joinToString(" | ").take(600)
    }

    private fun boundedTextLine(input: java.io.Reader): String? {
        val line = StringBuilder(256)
        while (true) {
            val value = input.read()
            if (value < 0) return if (line.isEmpty()) null else error("引擎消息被截断")
            if (value == '\n'.code) return line.toString()
            check(line.length < 16 * 1024 * 1024) { "引擎消息超过 16 MB" }
            line.append(value.toChar())
        }
    }
    private fun failure(message: String) {
        if (!failureReported.compareAndSet(false, true) || isClosed) return
        var reason = message
        try { close(IllegalStateException(message)) } catch (error: Exception) { reason += "；" + (error.message ?: "无法确认引擎进程清理结果") }
        // 仅在握手完成并正式运行后才异步上报 stopped；启动握手期间由 start() 同步抛出异常，避免竞态打断 CLI 自动回退重试
        if (started.get()) stopped(reason)
    }
    private fun ensureOpen() { closeCause.get()?.let { throw it } }

    override fun close() = close(IllegalStateException("引擎连接已关闭；操作未自动重试，请核对任务状态"))

    private fun close(cause: Exception) {
        // 先记录首个失败原因再解除等待，防止启动线程抢先用通用关闭错误覆盖根因。
        if (!closeCause.compareAndSet(null, cause)) return
        launched.completeExceptionally(cause)
        pending.values.forEach { it.completeExceptionally(cause) }; pending.clear()
        var cleanupError: Exception? = null
        try {
            directSocket?.let { sock ->
                runCatching { sock.shutdownInput() }
                runCatching { sock.shutdownOutput() }
                try { sock.close() } catch (error: Exception) { cleanupError = error }
            }
            try { ownedProcess?.close() } catch (error: Exception) { if (cleanupError == null) cleanupError = error }
        } finally {
            // 给读线程一次有界排空机会，避免丢掉 CLI 退出前的最后一帧 result；
            // 继承管道的子进程若仍持有写端，超时后强制回收，不让 close 永久悬挂。
            try { reader.awaitTermination(2, TimeUnit.SECONDS) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            timers.shutdownNow(); writer.shutdownNow(); reader.shutdownNow()
        }
        cleanupError?.let { throw it }
    }
}
