package com.galiais.agent.ui

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_CAPPED
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_MAX_DP
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_MAX_PERCENT
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_MIN_DP
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_MIN_PERCENT
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_DEFAULT_VALUE
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_UNIT_DP
import com.galiais.agent.engine.CHAT_EXPANDED_HEIGHT_UNIT_PERCENT
import com.galiais.agent.engine.SettingsState

/**
 * 聊天页「展开内容高度」换算（纯函数，供 JVM 回归直接验证）：
 * - `full`：全部展开，返回 null 表示不限制高度；
 * - `capped` + `dp`：返回用户输入的具体高度值（dp），并夹取到允许区间；
 * - `capped` + `percent`：返回页面实际高度的百分比换算结果（dp）。
 *
 * @param pageHeightDp 聊天页实际可用高度（dp），百分比模式以此为基准。
 */
fun chatExpandedMaxHeightDp(
    mode: String,
    unit: String,
    value: Int,
    pageHeightDp: Int,
): Int? {
    if (mode != CHAT_EXPANDED_HEIGHT_CAPPED) return null
    return when (unit) {
        CHAT_EXPANDED_HEIGHT_UNIT_DP -> value.coerceIn(CHAT_EXPANDED_HEIGHT_MIN_DP, CHAT_EXPANDED_HEIGHT_MAX_DP)
        CHAT_EXPANDED_HEIGHT_UNIT_PERCENT -> {
            if (pageHeightDp <= 0) return null
            val percent = value.coerceIn(CHAT_EXPANDED_HEIGHT_MIN_PERCENT, CHAT_EXPANDED_HEIGHT_MAX_PERCENT)
            (pageHeightDp * percent / 100).coerceAtLeast(1)
        }
        else -> null
    }
}

/** 按当前单位把输入值夹取到允许区间，避免越界数值写入设置。 */
fun chatExpandedHeightValueInRange(unit: String, value: Int): Int = when (unit) {
    CHAT_EXPANDED_HEIGHT_UNIT_DP -> value.coerceIn(CHAT_EXPANDED_HEIGHT_MIN_DP, CHAT_EXPANDED_HEIGHT_MAX_DP)
    CHAT_EXPANDED_HEIGHT_UNIT_PERCENT -> value.coerceIn(CHAT_EXPANDED_HEIGHT_MIN_PERCENT, CHAT_EXPANDED_HEIGHT_MAX_PERCENT)
    else -> value
}

/** 聊天页展开区最大高度（null = 全部展开，不限制高度）。 */
fun chatExpandedMaxHeight(settings: SettingsState, pageHeightDp: Int): Dp? =
    chatExpandedMaxHeightDp(
        mode = settings.chatExpandedHeightMode,
        unit = settings.chatExpandedHeightUnit,
        value = settings.chatExpandedHeightValue,
        pageHeightDp = pageHeightDp,
    )?.dp

/**
 * 切换高度单位时给出与新单位匹配的合理数值：
 * - dp 模式沿用区间内的旧值，否则回落到默认 800dp；
 * - percent 模式沿用区间内的旧值，否则回落到 50%。
 */
fun chatExpandedHeightSaneValue(unit: String, currentValue: Int): Int = when (unit) {
    CHAT_EXPANDED_HEIGHT_UNIT_DP ->
        if (currentValue in CHAT_EXPANDED_HEIGHT_MIN_DP..CHAT_EXPANDED_HEIGHT_MAX_DP) currentValue else CHAT_EXPANDED_HEIGHT_DEFAULT_VALUE
    CHAT_EXPANDED_HEIGHT_UNIT_PERCENT ->
        if (currentValue in CHAT_EXPANDED_HEIGHT_MIN_PERCENT..CHAT_EXPANDED_HEIGHT_MAX_PERCENT) currentValue else 50
    else -> currentValue
}
