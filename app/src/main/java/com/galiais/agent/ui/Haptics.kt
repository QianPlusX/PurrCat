package com.galiais.agent.ui

import android.os.Build
import com.galiais.agent.ui.ds.LocalSolPlatform
import com.galiais.agent.ui.ds.SolPlatformAdapter
import com.galiais.sol.SolHaptic
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalView

/**
 * Galiais 语义化分级触觉反馈体系（对标 Android 14+ 原生线性马达语义常量）：
 * - [confirm]: 发送消息、批准操作、复制/保存成功等正向确认；
 * - [reject]: 中断生成、拒绝审批、错误拦截等反向拒止；
 * - [segmentTick]: 模型/档位/权限模式/标签页切换等精密刻度；
 * - [threshold]: 下拉加载历史越过阈值、轻甩退场越过阈值、回底点击等手势激活；
 * - [clockTick]: 引用、编辑、重生成、折叠展开等轻触微反馈。
 */
@Immutable
class GaliaisHaptics(private val view: View, private val host: SolPlatformAdapter? = null) {
    private fun play(effect: SolHaptic, code: Int) {
        runCatching {
            if (host != null) host.haptic(effect) else view.performHapticFeedback(code)
        }
    }

    fun confirm() {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.CONFIRM
        } else {
            HapticFeedbackConstants.CONTEXT_CLICK
        }
        play(SolHaptic.CONFIRM, code)
    }

    fun reject() {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            HapticFeedbackConstants.REJECT
        } else {
            HapticFeedbackConstants.LONG_PRESS
        }
        play(SolHaptic.REJECT, code)
    }

    fun segmentTick() {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.SEGMENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        play(SolHaptic.SELECT, code)
    }

    fun threshold() {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        play(SolHaptic.THRESHOLD, code)
    }

    fun clockTick() {
        play(SolHaptic.TICK, HapticFeedbackConstants.CLOCK_TICK)
    }

    /** 流式输出逐字揭示专用超轻刻度（Android 14+ 原生高频分段微震，低版本回落 CLOCK_TICK）。 */
    fun streamTick() {
        val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            HapticFeedbackConstants.SEGMENT_FREQUENT_TICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        play(SolHaptic.STREAM, code)
    }
}

@Composable
fun rememberGaliaisHaptics(): GaliaisHaptics {
    val view = LocalView.current
    val host = LocalSolPlatform.current
    return remember(view, host) { GaliaisHaptics(view, host) }
}
