package com.galiais.agent.engine.mobile

/**
 * 通过 Shizuku（无线调试 shell uid=2000）写入系统安全设置来启用或停用内置无障碍服务。
 *
 * `com.android.shell` 持有 `android.permission.WRITE_SECURE_SETTINGS`，因此 Shizuku 授权后可直接改写
 * `enabled_accessibility_services` 与 `accessibility_enabled`，由系统 AccessibilityManager 重新绑定服务，
 * 用户无需手动进入系统无障碍设置页。
 *
 * 组件名归一、列表合并与命令生成为纯函数，便于 JVM 单测覆盖边界（重复写入、其他服务保留、空列表清理）。
 */
internal object AccessibilityShizukuController {
    /** 系统安全设置键：已启用的无障碍服务组件列表（冒号分隔）。 */
    const val KEY_ENABLED_SERVICES = "enabled_accessibility_services"

    /** 系统安全设置键：无障碍服务总开关。 */
    const val KEY_ACCESSIBILITY_ENABLED = "accessibility_enabled"

    /** 归一化组件键：短名写法（`pkg/.Cls`）与全名写法（`pkg/a.b.Cls`）视为同一个服务。 */
    fun serviceKey(component: String): String {
        val trimmed = component.trim()
        if (trimmed.isEmpty()) return ""
        val pkg = trimmed.substringBefore('/').trim()
        val cls = trimmed.substringAfter('/', "").trim()
        val simple = cls.substringAfterLast('.').ifEmpty { cls }
        return if (pkg.isEmpty()) simple else "$pkg/$simple"
    }

    /** 解析 `settings get secure enabled_accessibility_services` 的输出，忽略空值与 `null` 占位。 */
    fun parseEnabledServices(raw: String?): List<String> =
        raw.orEmpty()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
            .flatMap { line -> line.split(':') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { serviceKey(it) }
            .toList()

    /** 把目标服务并入已启用列表（幂等，保留其他服务的原始写法与顺序）。 */
    fun mergeEnabledServices(current: List<String>, component: String): List<String> {
        val target = serviceKey(component)
        if (target.isEmpty()) return current
        if (current.any { serviceKey(it) == target }) return current
        return current + component.trim()
    }

    /** 从已启用列表移除目标服务（其余服务原样保留）。 */
    fun removeEnabledService(current: List<String>, component: String): List<String> {
        val target = serviceKey(component)
        if (target.isEmpty()) return current
        return current.filter { serviceKey(it) != target }
    }

    /** 读取当前已启用无障碍服务列表的脚本。 */
    fun readScript(): String = "settings get secure $KEY_ENABLED_SERVICES"

    /** 生成启用脚本：写入组件列表并打开无障碍总开关。 */
    fun buildEnableScript(component: String, current: List<String>): String {
        val merged = mergeEnabledServices(current, component)
        val list = merged.joinToString(":") { shQuote(it) }
        return buildString {
            append("settings put secure $KEY_ENABLED_SERVICES ").append(list).append('\n')
            append("settings put secure $KEY_ACCESSIBILITY_ENABLED 1")
        }
    }

    /**
     * 生成停用脚本：移除目标服务。
     * 仍有其他无障碍服务时只改列表并保留总开关，避免影响用户已启用的其他服务。
     */
    fun buildDisableScript(component: String, current: List<String>): String {
        val remaining = removeEnabledService(current, component)
        return if (remaining.isEmpty()) {
            buildString {
                append("settings delete secure $KEY_ENABLED_SERVICES\n")
                append("settings put secure $KEY_ACCESSIBILITY_ENABLED 0")
            }
        } else {
            "settings put secure $KEY_ENABLED_SERVICES ${remaining.joinToString(":") { shQuote(it) }}"
        }
    }

    /** 单引号包裹 shell 参数，避免冒号与斜杠被解释。 */
    fun shQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
