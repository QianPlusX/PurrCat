package com.galiais.agent.engine

/** 聊天页展开内容高度模式：全部展开（不限制）。 */
const val CHAT_EXPANDED_HEIGHT_FULL = "full"
/** 聊天页展开内容高度模式：限制最大高度。 */
const val CHAT_EXPANDED_HEIGHT_CAPPED = "capped"
val CHAT_EXPANDED_HEIGHT_MODES = setOf(CHAT_EXPANDED_HEIGHT_FULL, CHAT_EXPANDED_HEIGHT_CAPPED)
/** 高度单位：具体 dp 高度值。 */
const val CHAT_EXPANDED_HEIGHT_UNIT_DP = "dp"
/** 高度单位：页面实际高度的百分比。 */
const val CHAT_EXPANDED_HEIGHT_UNIT_PERCENT = "percent"
val CHAT_EXPANDED_HEIGHT_UNITS = setOf(CHAT_EXPANDED_HEIGHT_UNIT_DP, CHAT_EXPANDED_HEIGHT_UNIT_PERCENT)
/** 默认最大高度（dp 模式 800dp，percent 模式按百分比换算）。 */
const val CHAT_EXPANDED_HEIGHT_DEFAULT_VALUE = 800
/** dp 模式允许的最小高度。 */
const val CHAT_EXPANDED_HEIGHT_MIN_DP = 120
/** dp 模式允许的最大高度。 */
const val CHAT_EXPANDED_HEIGHT_MAX_DP = 4000
/** percent 模式允许的最小百分比。 */
const val CHAT_EXPANDED_HEIGHT_MIN_PERCENT = 10
/** percent 模式允许的最大百分比。 */
const val CHAT_EXPANDED_HEIGHT_MAX_PERCENT = 100

/** 聊天页展开内容高度模式：full（全部展开）/ capped（限制最大高度）。 */
fun AppSettings.setChatExpandedHeightMode(value: String) {
    require(value in CHAT_EXPANDED_HEIGHT_MODES) { "不支持的聊天展开高度模式：$value" }
    edit { putString("chat.expandedHeightMode", value) }
}

/** 聊天页展开内容高度单位：dp（具体高度）/ percent（页面实际高度百分比）。 */
fun AppSettings.setChatExpandedHeightUnit(value: String) {
    require(value in CHAT_EXPANDED_HEIGHT_UNITS) { "不支持的聊天展开高度单位：$value" }
    edit { putString("chat.expandedHeightUnit", value) }
}

/** 聊天页展开内容高度数值：dp 模式为 dp 值，percent 模式为百分比。 */
fun AppSettings.setChatExpandedHeightValue(value: Int) {
    require(value > 0) { "聊天展开高度必须为正数：$value" }
    edit { putInt("chat.expandedHeightValue", value) }
}

/** 本地运行环境就绪后是否自动拉起内置 magpie 网关。 */
fun AppSettings.setMagpieAutoStart(value: Boolean) = edit { putBoolean("magpie.autoStart", value) }

/** 最近一次打开的会话 route（进程被杀/运行环境重启后恢复聊天页）。 */
fun AppSettings.lastOpenedConversation(): String? =
    prefs.getString("chat.lastOpenedConversation", null)?.takeIf { it.isNotBlank() }

fun AppSettings.setLastOpenedConversation(route: String?) = edit {
    if (route.isNullOrBlank()) remove("chat.lastOpenedConversation") else putString("chat.lastOpenedConversation", route)
}

fun AppSettings.setClaudeAlwaysTrust(value: Boolean) = edit { putBoolean("claude.alwaysTrust", value) }

/** 是否信任指定项目目录：开启「始终信任」后所有目录视为已信任。 */
fun AppSettings.isProjectTrusted(project: String): Boolean {
    val s = stateFlow.value
    return s.claudeAlwaysTrust || project in s.trustedProjects
}
