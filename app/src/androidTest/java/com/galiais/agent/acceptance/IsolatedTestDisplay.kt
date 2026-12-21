package com.galiais.agent.acceptance

import android.app.ActivityOptions
import android.content.Intent
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.engine.mobile.MobileDisplayHost
import java.io.Closeable

// A Compose activity rule launches its window before the test body and @Before callbacks.
internal fun mainScreenComposeRule() = InstrumentationRegistry.getInstrumentation().run {
    requireMainImeIdle()
    createAndroidComposeRule<ChatAcceptanceActivity>()
}

/** Keeps the acceptance app visible without putting its activity on the user's screen. */
internal class IsolatedTestDisplay(
    allowSystemPicker: Boolean = false,
    densityDpi: Int = 480,
    imeTimeoutMs: Long = 12_000L,
) : Closeable {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val app = inst.targetContext.also { check(it.packageName == "com.galiais.agent.acceptance") }
    private val reader = ImageReader.newInstance(1080, 2376, PixelFormat.RGBA_8888, 3)
    private val worker = HandlerThread("test-display").apply { start() }
    val handler = Handler(worker.looper)
    private var display: VirtualDisplay? = null
    private var host: ChatAcceptanceActivity? = null
    val activity get() = checkNotNull(host)
    val displayId get() = checkNotNull(display).display.displayId.also { check(it > 0) }
    val options get() = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle()

    init {
        try {
            inst.requireMainImeIdle(imeTimeoutMs)
            reader.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, handler)
            // Android 12 and 13 support IME isolation but lack per-display focus flags.
            val independentFocus = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
            val focusFlags = if (independentFocus) MobileDisplayHost.ISOLATED_FLAGS else 1 shl 10
            val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or focusFlags or
                (if (allowSystemPicker) DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC else 0)
            val automation = inst.uiAutomation
            automation.adoptShellPermissionIdentity("android.permission.ADD_TRUSTED_DISPLAY")
            display = try {
                app.getSystemService(DisplayManager::class.java)
                    .createVirtualDisplay("PurrCat tests", 1080, 2376, densityDpi, reader.surface, flags)
            } finally { automation.dropShellPermissionIdentity() }
            // Check Android's actual grants before any window can open an input connection.
            val required = if (independentFocus) MobileDisplayHost.REQUIRED_DISPLAY_FLAGS else 1 shl 7
            check(checkNotNull(display).display.flags and required == required) { "Missing display isolation flags" }
            check(displayImePolicy(displayId, isolate = true) == 2) { "Test display IME isolation failed" }
            val intent = Intent(app, ChatAcceptanceActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            inst.requireMainImeIdle(imeTimeoutMs)
            host = inst.startActivitySync(intent, options) as ChatAcceptanceActivity
            check(activity.window.decorView.display?.displayId == displayId)
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    override fun close() {
        try {
            inst.runOnMainSync { host?.finishAndRemoveTask() }
        } finally {
            display?.release()
            reader.close()
            worker.quitSafely()
        }
    }
}

/** Only the shell process can access the system window manager APIs. */
internal fun displayImePolicy(id: Int, isolate: Boolean = false): Int {
    val inst = InstrumentationRegistry.getInstrumentation()
    check(inst.targetContext.packageName == "com.galiais.agent.acceptance")
    require(!isolate || id > 0)
    val classpath = "${inst.context.applicationInfo.sourceDir}:${inst.targetContext.applicationInfo.sourceDir}"
    val command = "env CLASSPATH=$classpath /system/bin/timeout 8 /system/bin/app_process /system/bin " +
        "com.galiais.agent.displaytest.DisplayImeProbe $id" + if (isolate) " isolate" else ""
    val output = ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command))
        .bufferedReader().use { it.readText().trim() }
    return checkNotNull(output.toIntOrNull()) { "Cannot verify IME policy for display $id" }
}
