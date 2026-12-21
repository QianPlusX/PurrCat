package com.galiais.agent.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 宿主控制面与配置/自构建/文件撤回/插件浮层偏好的统一仓库边界，
 * 收口 Compose UI 层此前直调 `app.runtime.hubRequest(...)` 与 `getSharedPreferences(...)` 的全部越界调用。
 */
class HostOperationsRepository(
    context: Context,
    private val runtime: RuntimeClient,
) {
    private val overlayPrefs = context.getSharedPreferences("purrcat_plugin_overlay_prefs", Context.MODE_PRIVATE)

    fun readOverlayFloat(key: String, defaultValue: Float): Float = overlayPrefs.getFloat(key, defaultValue)
    fun readOverlayBoolean(key: String, defaultValue: Boolean): Boolean = overlayPrefs.getBoolean(key, defaultValue)
    fun readOverlayString(key: String, defaultValue: String = ""): String = overlayPrefs.getString(key, defaultValue).orEmpty()
    fun writeOverlayState(slotKey: String, x: Float, y: Float, collapsed: Boolean) {
        overlayPrefs.edit().putFloat("x:$slotKey", x).putFloat("y:$slotKey", y).putBoolean("c:$slotKey", collapsed).apply()
    }
    fun writeOverlayBoolean(key: String, value: Boolean) {
        overlayPrefs.edit().putBoolean(key, value).apply()
    }
    fun writeOverlayString(key: String, value: String) {
        overlayPrefs.edit().putString(key, value).apply()
    }
    suspend fun readAgentControl(agentId: String, lightweight: Boolean = false, timeoutMs: Long = 10_000): JSONObject =
        runtime.hubRequest(
            "agentControl/read",
            jsonOf("agentId" to agentId).apply { if (lightweight) put("lightweight", true) },
            timeoutMs = timeoutMs,
        )

    suspend fun writeAgentControl(agentId: String, profile: JSONObject, timeoutMs: Long = 15_000): JSONObject =
        runtime.hubRequest("agentControl/write", jsonOf("agentId" to agentId, "profile" to profile), timeoutMs = timeoutMs)

    suspend fun resetAgentControl(agentId: String, inherit: Boolean, timeoutMs: Long = 15_000): JSONObject =
        runtime.hubRequest("agentControl/reset", jsonOf("agentId" to agentId, "inherit" to inherit), timeoutMs = timeoutMs)

    suspend fun readAgentControlCapture(agentId: String, clear: Boolean = false, timeoutMs: Long = 10_000): JSONObject =
        runtime.hubRequest(
            if (clear) "agentControl/clearCapture" else "agentControl/capture",
            jsonOf("agentId" to agentId),
            timeoutMs = timeoutMs,
        )

    suspend fun agentConfigRequest(action: String, params: JSONObject, timeoutMs: Long = 15_000): JSONObject =
        runtime.hubRequest("agentConfig/$action", params, timeoutMs = timeoutMs)

    suspend fun probeAgentStatus(agentId: String, timeoutMs: Long = 15_000): JSONObject =
        runtime.hubRequest("agents/status", jsonOf("agentId" to agentId), timeoutMs = timeoutMs)

    suspend fun revertFileCheckpoint(sessionId: String, filePath: String, cwd: String, timeoutMs: Long = 15_000): JSONObject =
        runtime.hubRequest(
            "files/revertCheckpoint",
            jsonOf("sessionId" to sessionId, "filePath" to filePath, "cwd" to cwd),
            timeoutMs = timeoutMs,
        )

    suspend fun selfBuildRequest(action: String, params: JSONObject, timeoutMs: Long = 30_000): JSONObject =
        runtime.hubRequest("selfBuild/$action", params, timeoutMs = timeoutMs)

    suspend fun pluginMarketRequest(method: String, args: JSONObject, timeoutMs: Long = 120_000): JSONObject =
        withContext(Dispatchers.Default) {
            runtime.hubRequest("plugins/market/$method", args, timeoutMs)
        }

    suspend fun pluginWorkbenchRequest(method: String, payload: JSONObject, timeoutMs: Long = 25_000): JSONObject =
        withContext(Dispatchers.Default) {
            runtime.hubRequest("plugins/$method", payload, timeoutMs)
        }

    suspend fun invokeHostPluginRpc(
        pluginId: String,
        method: String,
        params: JSONObject,
        expectedGenerationId: String,
        timeoutMs: Long = 15_000,
    ): JSONObject = runtime.hubRequest(
        "plugins/invokeRpc",
        JSONObject()
            .put("pluginId", pluginId)
            .put("method", method)
            .put("params", params)
            .put("expectedGenerationId", expectedGenerationId),
        timeoutMs = timeoutMs,
    )
}
