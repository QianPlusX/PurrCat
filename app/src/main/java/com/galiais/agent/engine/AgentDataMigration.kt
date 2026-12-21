package com.galiais.agent.engine

import android.content.Context
import android.content.SharedPreferences
import java.io.File

/** 旧版持久化标识只用于读取。新配置和对外链接始终使用当前名称。 */
internal const val PREVIOUS_NAMESPACE = "solbraid"
internal const val PREVIOUS_TITLE = "Solbraid"
internal const val PREVIOUS_SESSION = "$PREVIOUS_NAMESPACE://session/"

private val migrationLock = Any()

/** 首次访问时合并尚未写入新文件的选项。保留原文件，重复启动不会覆盖新选择。 */
internal fun Context.galiaisPreferences(name: String): SharedPreferences {
    require(name in setOf("galiais-files-v2", "galiais_watchdog_ui", "galiais_diff_prefs"))
    val current = getSharedPreferences(name, Context.MODE_PRIVATE)
    val marker = "namespaceMigratedV1"
    if (current.contains(marker)) return current
    synchronized(migrationLock) {
        if (current.contains(marker)) return current
        val oldName = PREVIOUS_NAMESPACE + name.removePrefix("galiais")
        val prefsDir = File(applicationInfo.dataDir, "shared_prefs")
        val editor = current.edit()
        if (File(prefsDir, "$oldName.xml").isFile || File(prefsDir, "$oldName.xml.bak").isFile) {
            for ((key, value) in getSharedPreferences(oldName, Context.MODE_PRIVATE).all) {
                if (current.contains(key)) continue
                when (value) {
                    is Boolean -> editor.putBoolean(key, value)
                    is String -> editor.putString(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
                }
            }
        }
        editor.putBoolean(marker, true).apply()
    }
    return current
}
