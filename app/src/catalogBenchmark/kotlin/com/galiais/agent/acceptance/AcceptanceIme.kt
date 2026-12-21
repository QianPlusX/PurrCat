package com.galiais.agent.acceptance

import android.app.Instrumentation
import android.os.Build
import android.os.Looper
import android.os.ParcelFileDescriptor
import com.galiais.agent.engine.mobile.MainDisplayIme
import com.galiais.agent.engine.mobile.MobileUseLogic
import kotlinx.coroutines.runBlocking

internal suspend fun Instrumentation.readMainImeForAcceptance(): Boolean? = MainDisplayIme.read {
    if (Build.VERSION.SDK_INT >= 31) {
        // UiAutomation doesn't interpret pipelines, so write the production probe to sh.
        val (output, input) = uiAutomation.executeShellCommandRw("/system/bin/sh")
        ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use { reader ->
            ParcelFileDescriptor.AutoCloseOutputStream(input).bufferedWriter().use {
                it.write(MainDisplayIme.PROBE + "\n")
            }
            reader.readText()
        }
    } else {
        // Before API 31 there is no stdin pipe for sh. Retain only the visibility fields.
        fun fields(command: String, pattern: Regex) =
            ParcelFileDescriptor.AutoCloseInputStream(uiAutomation.executeShellCommand(command))
                .bufferedReader().useLines { lines ->
                    lines.flatMap { pattern.findAll(it) }.joinToString("\n") { it.value }
                }
        fields("dumpsys input_method", Regex("""m(?:InputShown|ImeWindowVis|ShowRequested|CurTokenDisplayId)=[a-zA-Z0-9-]+""")) +
            "\n" + fields("dumpsys window displays", Regex("""Display: mDisplayId=\d+|type=ime .*visible=\w+|mImeShowing=\w+"""))
    }
}

/** Run on the instrumentation thread. A hidden keyboard on a virtual display says nothing about display 0. */
internal fun Instrumentation.requireMainImeIdle(timeoutMs: Long = 12_000L) {
    check(Looper.myLooper() != Looper.getMainLooper())
    val idle = runBlocking {
        MobileUseLogic.waitUntilMainImeIdle(timeoutMs = timeoutMs, isImeVisible = { readMainImeForAcceptance() })
    }
    check(idle) { "Cannot confirm that the main keyboard is idle. Test window not opened." }
}
