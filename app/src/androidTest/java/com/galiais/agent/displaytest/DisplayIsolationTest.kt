package com.galiais.agent.displaytest

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.acceptance.requireMainImeIdle
import com.galiais.agent.engine.mobile.focusedPackageOnDisplay
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

class DisplayIsolationTest : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        val result = Bundle()
        val app = targetContext.applicationContext as GaliaisApplication
        fun shell(command: String): String = ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }
        val testPackage = context.packageName
        val success = runCatching {
            check(app.packageName == "com.galiais.agent.acceptance")
            requireMainImeIdle()
            runBlocking {
                val engine = app.mobileUse
                val status = engine.execute("status")
                check(status.getString("controlMode") == "background")
                val opened = engine.execute("app", JSONObject().put("operation","launch").put("packageName",testPackage))
                val id = opened.getInt("displayId")
                check(id > 0)
                requireMainImeIdle()
                val main = shell("am start -W --display 0 -f 0x18000000 -n $testPackage/com.galiais.agent.displaytest.InputActivity")
                check(!main.contains("Error")) { main }
                delay(350)
                val front = async(Dispatchers.IO) {
                    for (text in listOf("FRONT1", "FRONT2")) {
                        requireMainImeIdle()
                        val windows = shell("dumpsys window displays")
                        check(focusedPackageOnDisplay(windows, 0) == testPackage)
                        shell("input -d 0 text $text")
                    }
                }
                fun target() = JSONObject().put("displayId", id)
                check(runCatching { engine.execute("type", JSONObject().put("text","untargeted")) }.isFailure)
                engine.execute("tap", target().put("x", 120).put("y", 120))
                engine.execute("type", target().put("text","BACK1"))
                engine.execute("type", target().put("text","BACK2"))
                front.await()
                val frontText = shell("run-as $testPackage cat files/display-0")
                val backText = shell("run-as $testPackage cat files/display-$id")
                check(frontText == "FRONT1FRONT2" && backText == "BACK1BACK2") { "文本校验失败 front=$frontText back=$backText" }
                val shot = engine.execute("screenshot", target().put("includeImage", false))
                check(shot.getInt("displayId") == id && shot.getInt("bytes") > 0)
                engine.execute("key", target().put("key","back"))
                delay(450)
                check(runCatching { engine.execute("type", target().put("text","LOST")) }.isFailure)
                engine.execute("app", target().put("operation","close_display"))
                check(runCatching { engine.execute("type", target().put("text","CLOSED")) }.isFailure)
                check(shell("run-as $testPackage cat files/display-0") == frontText)
                result.putString("result", "display=$id front=$frontText back=$backText screenshot=${shot.getInt("bytes")} staleInput=blocked")
            }
        }.onFailure { result.putString("failure", it.stackTraceToString().take(2500)) }.isSuccess
        finish(if (success) Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
    }
}
