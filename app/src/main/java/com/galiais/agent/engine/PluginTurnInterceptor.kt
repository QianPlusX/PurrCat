package com.galiais.agent.engine

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * 跨 6 大引擎统一插件生命周期拦截器（Wave 2）：
 * - Antigravity / Pi / OpenCode / OMP 已在 `agent-hub.mjs` 原生触发 `hooks.prompt` 与 `session.*` 事件；
 * - Codex 与 Claude Code 直连各自进程，本拦截器通过 `agent-hub` RPC 补齐 `beforePrompt` / `afterResponse`
 *   钩子与 `session.started` / `session.completed` / `session.failed` 观测事件，实现全 6 引擎 100% 行为对齐。
 */
internal class PluginTurnInterceptor(
    private val runtime: RuntimeClient,
    private val snapshotProvider: () -> HostPluginSnapshot,
    private val scope: CoroutineScope,
    private val onNotify: (String) -> Unit,
) {
    private fun needsExternalBridge(engine: EngineKind): Boolean =
        engine.isCodexFamily || engine.isClaudeFamily

    private fun hasActiveCapability(cap: String): Boolean {
        val snap = snapshotProvider()
        if (snap.safeMode) return false
        return snap.plugins.any { it.status == "active" && !it.isCore && cap in it.grantedCapabilities }
    }

    suspend fun interceptBeforePrompt(key: ConversationKey, text: String, cwd: String): String {
        if (text.isBlank()) return text
        val isBotSession = key.id.startsWith("bot-")
        if (!isBotSession) {
            val galiaisApp = runtime.app as? com.galiais.agent.GaliaisApplication
            runCatching { galiaisApp?.inAppBrowserIfInitialized()?.onUserChatTurnStarted() }
        }
        if (!needsExternalBridge(key.engine) || !runtime.hubAvailable) return text
        if (!hasActiveCapability("hooks.prompt")) return text
        return try {
            val res = runtime.hubRequest(
                "plugins/runBeforePrompt",
                jsonOf(
                    "agentId" to key.engine.id,
                    "sessionId" to key.id,
                    "cwd" to cwd,
                    "text" to text,
                ),
                timeoutMs = 5_000,
            )
            res.arr("notices").objects().forEach { n ->
                val pid = n.optString("pluginId")
                val msg = n.optString("message")
                if (msg.isNotBlank()) onNotify(if (pid.isNotBlank()) "[$pid] $msg" else msg)
            }
            res.optString("text", text).ifEmpty { text }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (err: Exception) {
            Log.w("GALIAIS", "plugins/runBeforePrompt 失败（已降级直通）", err)
            text
        }
    }

    fun observeTurnTransition(key: ConversationKey, before: ConversationState, after: ConversationState) {
        if (!needsExternalBridge(key.engine) || !runtime.hubAvailable) return
        if (before.running == after.running) return
        val cwd = after.summary.cwd.orEmpty()
        val hasObserve = hasActiveCapability("events.observe")
        val hasPromptHooks = hasActiveCapability("hooks.prompt")
        if (!hasObserve && !hasPromptHooks) return

        if (!before.running && after.running) {
            if (hasObserve) {
                scope.launch {
                    runCatching {
                        runtime.hubRequest(
                            "plugins/emitSessionEvent",
                            jsonOf("phase" to "started", "agentId" to key.engine.id, "sessionId" to key.id, "cwd" to cwd),
                            timeoutMs = 4_000,
                        )
                    }
                }
            }
            return
        }

        // running: true -> false（仅检查本轮最后一条用户消息之后的回复与中断状态，避免错拿上轮文本）
        val lastUserIdx = after.items.indexOfLast { it is TimelineItem.UserMessage }
        val turnItems = if (lastUserIdx >= 0) after.items.subList(lastUserIdx + 1, after.items.size) else after.items
        val lastNotice = turnItems.lastOrNull() as? TimelineItem.Notice
        val wasCancelled = turnItems.any { it is TimelineItem.Notice && !it.error && (it.text.contains("已中断") || it.text.contains("已取消")) }
        val lastError = lastNotice?.takeIf { it.error && it.text.isNotBlank() }?.text
        val lastAgentText = turnItems.asReversed()
            .firstOrNull { it is TimelineItem.AgentMessage }
            ?.let { (it as TimelineItem.AgentMessage).text }
            .orEmpty()
        scope.launch {
            if (hasObserve) {
                val phase = when {
                    lastError != null -> "failed"
                    wasCancelled -> "cancelled"
                    else -> "completed"
                }
                runCatching {
                    runtime.hubRequest(
                        "plugins/emitSessionEvent",
                        jsonOf(
                            "phase" to phase,
                            "agentId" to key.engine.id,
                            "sessionId" to key.id,
                            "cwd" to cwd,
                            "error" to lastError,
                        ),
                        timeoutMs = 4_000,
                    )
                }
            }
            if (hasPromptHooks && lastError == null && !wasCancelled && lastAgentText.isNotBlank()) {
                runCatching {
                    val res = runtime.hubRequest(
                        "plugins/runAfterResponse",
                        jsonOf(
                            "agentId" to key.engine.id,
                            "sessionId" to key.id,
                            "cwd" to cwd,
                            "text" to lastAgentText.take(32_000),
                            "stopReason" to "end_turn",
                        ),
                        timeoutMs = 5_000,
                    )
                    res.arr("notices").objects().forEach { n ->
                        val pid = n.optString("pluginId")
                        val msg = n.optString("message")
                        if (msg.isNotBlank()) onNotify(if (pid.isNotBlank()) "[$pid] $msg" else msg)
                    }
                }
            }
        }
    }
}

data class PluginSurfaceInvalidation(
    val pluginId: String,
    val surfaceId: String = "",
    val generationId: String = "",
    val timestampMs: Long = System.currentTimeMillis(),
)
