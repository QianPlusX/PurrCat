package com.galiais.agent

import com.galiais.agent.engine.runtimeSelfHealWanted
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/** 前台 hub 探活与引擎断线自动重连。状态判定和事件投递由运行环境服务提供。 */
internal class VmRuntimeSelfHeal(
    private val worker: Executor,
    private val onMain: (Runnable) -> Unit,
    private val shouldHeal: () -> Boolean,
    private val isStopping: () -> Boolean,
    private val isDestroyed: () -> Boolean,
    private val isReady: () -> Boolean,
    private val isMaintaining: () -> Boolean,
    private val isCurrentHub: (CliRpcConnection) -> Boolean,
    private val closeHub: (CliRpcConnection) -> Unit,
    private val onHubFailure: (String) -> Unit,
    private val updateStatus: (String) -> Unit,
    private val reloadEngine: (String) -> CompletableFuture<*>,
    private val onEngineEvent: (String, JSONObject) -> Unit,
) {
    private val engineReconnecting = ConcurrentHashMap.newKeySet<String>()

    fun probeHub(hub: CliRpcConnection?, timeoutMs: Long): CompletableFuture<Boolean> {
        val future = CompletableFuture<Boolean>()
        if (hub == null || !isReady() || isStopping() || isMaintaining()) {
            future.complete(false)
            return future
        }
        worker.execute {
            val ok = try {
                hub.request("network/poke", JSONObject(), timeoutMs).get(timeoutMs + 1_000, TimeUnit.MILLISECONDS)
                true
            } catch (error: Exception) {
                android.util.Log.w("VmRuntimeService", "Agent Hub 前台探活失败：${error.message}")
                false
            }
            if (!ok && !isStopping() && isCurrentHub(hub)) {
                runCatching { closeHub(hub) }
                onHubFailure("Agent 服务无响应")
            }
            future.complete(ok)
        }
        return future
    }

    /** 断线后短暂等待再热重载；最多 5 次、每次间隔 5 秒，耗尽只提示一次。 */
    fun reconnectEngine(id: String, reason: String) {
        if (!shouldHeal() || !isReady() || isStopping() || isDestroyed() || isMaintaining()) return
        if (!engineReconnecting.add(id)) return
        updateStatus("$id 引擎已断开，正在自动重连…")
        worker.execute {
            try {
                Thread.sleep(1500L)
                var attempt = 1
                while (true) {
                    if (isStopping() || isDestroyed() || !isReady()) return@execute
                    try {
                        reloadEngine(id).get(90, TimeUnit.SECONDS)
                        android.util.Log.i("VmRuntimeService", "$id 引擎自动重连成功（第 $attempt 次）")
                        onMain {
                            if (!isStopping() && !isDestroyed() && isReady()) updateStatus("$id 引擎已自动重连")
                        }
                        return@execute
                    } catch (error: Exception) {
                        if (isStopping() || isDestroyed() || !isReady()) return@execute
                        if (attempt >= 5) {
                            android.util.Log.w("VmRuntimeService", "$id 引擎自动重连失败（已重试 5 次）：${error.message}")
                            onMain {
                                if (!isStopping() && !isDestroyed() && isReady()) {
                                    onEngineEvent(id, JSONObject().put("method", "galiais/daemonRestarting")
                                        .put("params", JSONObject().put("disconnected", true).put("giveUp", true)
                                            .put("reason", reason.take(512))))
                                    updateStatus("$id 引擎重连失败（已重试 5 次），请在 Agent 管理页重新加载")
                                }
                            }
                            return@execute
                        }
                        attempt++
                        android.util.Log.w("VmRuntimeService", "$id 引擎自动重连第 $attempt 次失败：${error.message}，5 秒后重试")
                        onMain {
                            if (!isStopping() && !isDestroyed() && isReady()) {
                                updateStatus("$id 引擎重连失败，第 $attempt 次重试中（5 秒后）")
                            }
                        }
                        Thread.sleep(5000L)
                    }
                }
            } finally {
                engineReconnecting.remove(id)
            }
        }
    }

    companion object {
        internal fun shouldHeal(keepRuntimeOnExit: Boolean, residentStandby: Boolean, targetState: String?): Boolean =
            runtimeSelfHealWanted(keepRuntimeOnExit, residentStandby, targetState)
    }
}
