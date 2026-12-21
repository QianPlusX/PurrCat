package com.galiais.agent.engine

import android.util.Log
import com.galiais.agent.GaliaisApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * 统一路由 Linux 运行时发往 Android 宿主的扩展反向 RPC（`mobileUse/execute`、`browser/execute` 与 `computerUse` 回调），
 * 让 `UniversalAgentEngine` 保持精简并确保所有宿主能力共用一致的取消与错误回传契约。
 */
internal fun dispatchHostExtensionPacket(
    packet: JSONObject,
    method: String,
    params: JSONObject,
    runtime: RuntimeClient,
    scope: CoroutineScope,
): Boolean {
    if (packet.has("id") && method == "mobileUse/execute") {
        val reqId = packet.get("id")
        val action = params.optString("action")
        val actionParams = params.optJSONObject("params") ?: JSONObject()
        scope.launch {
            try {
                val mobile = (runtime.app as GaliaisApplication).mobileUse
                val result = mobile.execute(action, actionParams)
                runCatching { runtime.hubRespond(reqId, result) }
                    .onFailure { Log.w("GALIAIS", "回传 mobileUse/execute 结果失败 ($action)", it) }
            } catch (cancel: CancellationException) {
                runCatching { runtime.hubReject(reqId, -32000, "手机操控请求已取消") }
                throw cancel
            } catch (err: Exception) {
                val msg = err.message?.trim()?.takeIf { it.isNotEmpty() } ?: "手机操控执行失败（${err.javaClass.simpleName}）"
                runCatching { runtime.hubReject(reqId, -32000, msg) }
                    .onFailure { Log.w("GALIAIS", "回传 mobileUse/execute 错误失败 ($action): $msg", it) }
            }
        }
        return true
    }
    if (packet.has("id") && method == "browser/execute") {
        val reqId = packet.get("id")
        val action = params.optString("action")
        val actionParams = params.optJSONObject("params") ?: JSONObject()
        scope.launch {
            try {
                val browser = (runtime.app as GaliaisApplication).inAppBrowser
                val result = browser.execute(action, actionParams)
                runCatching { runtime.hubRespond(reqId, result) }
                    .onFailure { Log.w("GALIAIS", "回传 browser/execute 结果失败 ($action)", it) }
            } catch (cancel: CancellationException) {
                runCatching { runtime.hubReject(reqId, -32000, "内置浏览器请求已取消") }
                throw cancel
            } catch (err: Exception) {
                val msg = err.message?.trim()?.takeIf { it.isNotEmpty() } ?: "内置浏览器执行失败（${err.javaClass.simpleName}）"
                runCatching { runtime.hubReject(reqId, -32000, msg) }
                    .onFailure { Log.w("GALIAIS", "回传 browser/execute 错误失败 ($action): $msg", it) }
            }
        }
        return true
    }
    if (packet.has("id") && method == "computerUse/approveHighRisk") {
        val reqId = packet.get("id")
        scope.launch {
            try {
                val cu = (runtime.app as GaliaisApplication).computerUse
                val decision = cu.requestHighRiskApproval(params)
                runCatching { runtime.hubRespond(reqId, decision) }
            } catch (cancel: CancellationException) {
                runCatching { runtime.hubReject(reqId, -32000, "高危电脑操作审批已取消") }
                throw cancel
            } catch (err: Exception) {
                runCatching { runtime.hubReject(reqId, -32000, err.message ?: "高危电脑操作审批失败") }
            }
        }
        return true
    }
    if (method == "computerUse/emergencyStop") {
        (runtime.app as? GaliaisApplication)?.computerUse?.acceptEmergencyStop(params.getBoolean("enabled"))
        return true
    }
    if (method == "computerUse/changed") {
        (runtime.app as? GaliaisApplication)?.computerUse?.refreshHostsAsync()
        return true
    }
    return false
}
