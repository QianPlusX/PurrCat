package com.galiais.agent.engine.fs

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class PasswordVault(private val storageFile: File) {
    private val initial: JSONObject = if (storageFile.exists()) {
        runCatching { JSONObject(storageFile.readText()) }.getOrElse {
            // 坏文件留档后按空密码本启动，避免文件页解压入口因读取异常闪退。
            runCatching { storageFile.renameTo(File(storageFile.parentFile, "${storageFile.name}.corrupt-${System.currentTimeMillis()}")) }
            JSONObject()
        }
    } else JSONObject()
    private val state = MutableStateFlow(initial.optJSONArray("passwords")?.let { array ->
        List(array.length()) { array.opt(it) as? String }.filterNotNull().filter { it.isNotEmpty() }.distinct()
    }.orEmpty())
    val passwords = state.asStateFlow()

    @Volatile
    var lastMatchedPassword: String? = initial.optString("lastMatchedPassword").takeIf { it.isNotEmpty() }
        private set

    @Synchronized
    fun add(pw: String) {
        if (pw.isNotEmpty() && pw !in state.value) save(state.value + pw, lastMatchedPassword)
    }

    @Synchronized
    fun remove(pw: String) = save(state.value - pw, lastMatchedPassword?.takeUnless { it == pw })

    @Synchronized
    fun move(from: Int, to: Int) {
        val list = state.value.toMutableList()
        require(from in list.indices && to in list.indices)
        list.add(to, list.removeAt(from))
        save(list, lastMatchedPassword)
    }

    @Synchronized
    fun recordMatch(pw: String) {
        require(pw.isNotEmpty())
        save(if (pw in state.value) state.value else state.value + pw, pw)
    }

    private fun save(list: List<String>, matched: String?) {
        val obj = JSONObject().put("passwords", JSONArray(list)).put("lastMatchedPassword", matched)
        writeFsAtomically(storageFile) { it.writeText(obj.toString()) }
        lastMatchedPassword = matched
        state.value = list
    }
}
