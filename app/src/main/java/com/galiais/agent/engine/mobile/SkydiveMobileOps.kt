package com.galiais.agent.engine.mobile

import android.app.Application
import org.json.JSONArray
import org.json.JSONObject

/**
 * Skydive 原生手机控制扩展处理器（从 MobileUseEngine 独立解耦以保持主引擎精简）：
 * - 处理 `skydive` 动作族（status / annotate / clear_annotations / cursor / hide_cursor / confirm_inplace / input_guard / ack_user_input）；
 * - 提供 `guardFreshnessBeforeMutation`（PhysicalInputMonitor + NACK 抢占保护）；
 * - 提供 `runInjectedGesture`（自注入回声屏蔽 + 虚拟指针动效）；
 * - 提供 `applyUiTreePruningAndMeta`（9 阶段 UI 树语义裁剪 + 焦点上下文 + 隐私屏检测 + observationRevision 签发）。
 */
internal object SkydiveMobileOps {

    suspend fun execute(app: Application, cfg: MobileUseConfig, params: JSONObject): JSONObject {
        val op = params.optString("operation", "status").trim().lowercase()
        if (!cfg.skydive.enabled && op !in setOf("status", "input_guard", "clear_annotations", "clear", "hide_cursor")) {
            return JSONObject()
                .put("ok", false)
                .put("disabled", true)
                .put("reason", "Skydive 视觉协同引擎默认已关闭，请在「手机操控 → 能力与策略」中手动开启")
        }
        return when (op) {
            "status" -> JSONObject()
                .put("ok", true)
                .put("skydive", cfg.skydive.toJson(redactSecret = true))
                .put("inputGuard", SkydiveInputGuard.statusJson())

            "input_guard" -> JSONObject()
                .put("ok", true)
                .put("inputGuard", SkydiveInputGuard.statusJson())

            "ack_user_input" -> {
                val rev = SkydiveInputGuard.markObservation(params.optString("packageName", ""))
                JSONObject()
                    .put("ok", true)
                    .put("observationRevision", rev)
                    .put("inputGuard", SkydiveInputGuard.statusJson())
            }

            "annotate", "guide" -> {
                if (!cfg.skydive.enableGuideOverlay) {
                    return JSONObject()
                        .put("ok", false)
                        .put("reason", "屏幕引导标注浮层已在 Skydive 设置中关闭")
                }
                val ttlMs = params.optLong("ttlMs", 12_000L).coerceIn(500L, 120_000L)
                val replace = params.optBoolean("replace", true)
                val banner = params.optString("banner", params.optString("instruction", "")).trim()
                val shapes = SkydiveDrawingOverlay.parseShapes(params.optJSONArray("shapes"), ttlMs)
                val shown = SkydiveDrawingOverlay.showAnnotations(app, shapes, replace, banner, ttlMs)
                JSONObject()
                    .put("ok", shown)
                    .put("shapeCount", shapes.size)
                    .put("banner", banner)
                    .put("ttlMs", ttlMs)
                    .apply { if (!shown) put("reason", "无障碍浮层或悬浮窗权限未就绪") }
            }

            "clear_annotations", "clear" -> {
                SkydiveDrawingOverlay.clearAnnotations()
                JSONObject().put("ok", true).put("cleared", true)
            }

            "cursor" -> {
                val x = params.optDouble("x", 0.0).toFloat()
                val y = params.optDouble("y", 0.0).toFloat()
                val pulse = params.optBoolean("pulse", true)
                val label = params.optString("label", "")
                val mode = params.optString("mode", cfg.skydive.defaultMode)
                val holdMs = params.optLong("holdMs", 1_600L)
                val shown = SkydiveDrawingOverlay.animateCursor(app, x, y, pulse, label, mode, holdMs)
                JSONObject().put("ok", shown).put("x", x).put("y", y).put("mode", mode)
            }

            "hide_cursor" -> {
                SkydiveDrawingOverlay.hideCursor()
                JSONObject().put("ok", true)
            }

            "confirm_inplace", "click_pacing" -> {
                val x = params.optInt("x", 540)
                val y = params.optInt("y", 960)
                val title = params.optString("title", "Skydive 操作确认")
                val rationale = params.optString("rationale", params.optString("reason", ""))
                val timeoutMs = params.optLong("timeoutMs", cfg.skydive.clickPacingTimeoutMs.toLong())
                val autoApprove = params.optBoolean("autoApproveOnTimeout", false)
                val res = SkydiveDrawingOverlay.confirmInPlace(
                    app, x, y, title, rationale, timeoutMs, autoApprove,
                )
                res.put("ok", true)
            }

            else -> throw IllegalArgumentException("不支持的 Skydive 操作：$op")
        }
    }

    /**
     * 执行变更前检查物理输入抢占：若启用 `pauseOnUserTouch` 且调用方携带 `expectedObservationRevision`（或显式开启 `checkUserInterruption`），
     * 一旦检测到用户物理触屏/切窗则立刻返回结构化 NACK，中断过期坐标动作并要求重新观测。
     */
    fun guardFreshnessBeforeMutation(
        cfg: MobileUseConfig,
        act: String,
        params: JSONObject,
    ): JSONObject? {
        if (!cfg.skydive.enabled || !cfg.skydive.pauseOnUserTouch) return null
        if (act !in setOf("tap", "swipe", "type", "key")) return null
        val hasExpected = params.has("expectedObservationRevision") && !params.isNull("expectedObservationRevision")
        val checkFlag = params.optBoolean("checkUserInterruption", hasExpected)
        if (!checkFlag) return null
        val expected = if (hasExpected) params.optLong("expectedObservationRevision", 0L) else SkydiveInputGuard.currentObservationRevision()
        val check = SkydiveInputGuard.checkFreshness(expected)
        if (!check.nacked) return null
        return JSONObject()
            .put("ok", false)
            .put("nacked", true)
            .put("code", "user_input_interruption")
            .put("action", act)
            .put("error", check.reason)
            .put("inputGuard", check.toJson())
    }

    /** 包装真实注入手势：屏蔽自注入回声并可选绘制 AI 虚拟指针。 */
    suspend fun runInjectedGesture(
        app: Application,
        cfg: MobileUseConfig,
        act: String,
        params: JSONObject,
        block: suspend () -> JSONObject,
    ): JSONObject {
        if (!cfg.skydive.enabled) return block()
        if (cfg.skydive.showVirtualCursor && act in setOf("tap", "swipe")) {
            val x = params.optDouble("x", params.optDouble("startX", Double.NaN))
            val y = params.optDouble("y", params.optDouble("startY", Double.NaN))
            if (!x.isNaN() && !y.isNaN()) {
                val label = params.optString("cursorLabel", if (act == "tap") "AI 点击" else "AI 滑动")
                SkydiveDrawingOverlay.animateCursor(app, x.toFloat(), y.toFloat(), pulse = act == "tap", label = label, mode = cfg.skydive.defaultMode)
            }
        }
        return SkydiveInputGuard.withInjecting(settleEchoMs = 340L) {
            block()
        }
    }

    /** 对 UI 树执行 9 阶段语义裁剪并写入 observationRevision、焦点上下文与隐私检测摘要。 */
    fun applyUiTreePruningAndMeta(
        cfg: MobileUseConfig,
        params: JSONObject,
        pkg: String,
        rawNodes: List<UiTreeNode>,
        out: JSONObject,
    ): List<UiTreeNode> {
        val rev = SkydiveInputGuard.markObservation(pkg)
        out.put("observationRevision", rev)
        out.put("userInputRevision", SkydiveInputGuard.currentUserInputRevision())
        val shouldPrune = params.optBoolean("prune", cfg.skydive.enabled && cfg.skydive.pruneUiTree)
        if (!shouldPrune) {
            if (cfg.skydive.enabled && cfg.skydive.detectPrivateScreens) {
                val privReason = SkydiveUiPruner.detectPrivateScreen(pkg, rawNodes)
                out.put("privateContextDetected", privReason != null)
                if (privReason != null) out.put("privateContextReason", privReason)
            }
            return rawNodes
        }
        val pruned = SkydiveUiPruner.prune(rawNodes, pkg)
        val arr = JSONArray()
        pruned.nodes.forEach { arr.put(it.toJson()) }
        out.put("pruning", pruned.toMetadataJson())
        out.put("privateContextDetected", cfg.skydive.detectPrivateScreens && pruned.privateContextDetected)
        if (cfg.skydive.detectPrivateScreens && !pruned.privateContextReason.isNullOrBlank()) {
            out.put("privateContextReason", pruned.privateContextReason)
        }
        if (out.optJSONObject("uiTreeDiff")?.optString("mode") != "diff") {
            out.put("nodes", arr)
            out.put("nodeCount", pruned.nodes.size)
        }
        return pruned.nodes
    }

    suspend fun <T> withOverlayHidden(block: suspend () -> T): T =
        SkydiveDrawingOverlay.withHiddenForCapture(block)
}
