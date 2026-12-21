package com.galiais.agent.acceptance

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.ParcelFileDescriptor
import android.text.InputType
import android.view.Display
import android.view.MotionEvent
import android.view.WindowManager
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import androidx.test.platform.app.InstrumentationRegistry
import com.galiais.agent.engine.mobile.MobileBackendKind
import com.galiais.agent.engine.mobile.MobileDisplaySession
import com.galiais.agent.engine.mobile.MobileStopMode
import com.galiais.agent.engine.mobile.MobileStopOverlay
import com.galiais.agent.engine.mobile.setMobileText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class MobileUseImeTest {
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = inst.targetContext
    private val displays get() = app.getSystemService(DisplayManager::class.java)

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(inst.uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }

    private fun launchHost(command: String): Int {
        val (output, input) = inst.uiAutomation.executeShellCommandRw("/system/bin/setsid -w /system/bin/sh")
        return ParcelFileDescriptor.AutoCloseInputStream(output).bufferedReader().use { reader ->
            ParcelFileDescriptor.AutoCloseOutputStream(input).bufferedWriter().use {
                it.write("$command\necho \$!\n")
            }
            reader.readText().trim().toInt()
        }
    }

    @Test fun floatingStopAvoidsGesturesAndKeepsEditorFocus() = runBlocking {
        IsolatedTestDisplay().use { display ->
            val overlay = MobileStopOverlay()
            val activity = display.activity
            val prefs = activity.getSharedPreferences("mobile-stop-position", 0)
            prefs.edit().clear().apply()
            var stops = 0
            lateinit var editor: EditText
            fun show(mode: MobileStopMode) {
                // Only a child of the isolated activity. No system overlay permission or input injection.
                overlay.show(activity, WindowManager.LayoutParams.TYPE_APPLICATION_PANEL,
                    "副屏 · " + "操作".repeat(80), mode) { stops++ }
            }
            try {
                inst.runOnMainSync {
                    editor = EditText(activity).apply { showSoftInputOnFocus = false }
                    activity.setContentView(editor)
                    editor.requestFocus()
                    show(MobileStopMode.SECONDARY)
                }
                inst.waitForIdleSync()
                withContext(Dispatchers.Main) {
                    val button = checkNotNull(overlay.button)
                    val lp = button.layoutParams as WindowManager.LayoutParams
                    check(lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
                    check(lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL != 0)
                    assertEquals(WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED,
                        lp.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE)
                    check(button.display.displayId == display.displayId)
                    assertEquals(192, button.width)
                    assertEquals(132, button.height)
                    check(button.contentDescription.contains("紧急停止"))
                    if (android.os.Build.VERSION.SDK_INT >= 30) assertEquals("独立副屏", button.stateDescription)
                    val before = IntArray(2).also(button::getLocationOnScreen)
                    val x = before[0] + button.width / 2
                    val y = before[1] + button.height / 2
                    button.avoid(listOf(intArrayOf(x, y, x, y)))
                    val after = IntArray(2).also(button::getLocationOnScreen)
                    check(x !in after[0] until after[0] + button.width || y !in after[1] until after[1] + button.height)
                    fun touch(action: Int, dx: Float = 0f) {
                        val event = MotionEvent.obtain(0L, 0L, action, 80f + dx, 50f, 0)
                        try { button.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                    touch(MotionEvent.ACTION_DOWN)
                    touch(MotionEvent.ACTION_CANCEL)
                    touch(MotionEvent.ACTION_DOWN)
                    touch(MotionEvent.ACTION_MOVE, -740f)
                    touch(MotionEvent.ACTION_UP, -740f)
                    assertEquals(0, stops)
                    check(!prefs.getBoolean("right", true))
                    show(MobileStopMode.APPROVAL)
                    check(overlay.button === button)
                    if (android.os.Build.VERSION.SDK_INT >= 30) assertEquals("等待确认", button.stateDescription)
                    touch(MotionEvent.ACTION_DOWN)
                    overlay.finish()
                    check(button.isAttachedToWindow)
                    touch(MotionEvent.ACTION_UP)
                    assertEquals(1, stops)
                    check(editor.hasFocus())
                    overlay.hide()
                    check(!button.isAttachedToWindow)
                    show(MobileStopMode.CURRENT)
                    check((checkNotNull(overlay.button).layoutParams as WindowManager.LayoutParams).x < 540)
                }
            } finally {
                inst.runOnMainSync { overlay.hide() }
                prefs.edit().clear().apply()
            }
        }
    }

    @Test fun isolatedDisplayNeverRoutesEditorRequestsToMainScreen() = runBlocking {
        for (backend in listOf(MobileBackendKind.ROOT, MobileBackendKind.SHIZUKU)) {
            onMobileDisplay(backend) { display ->
                exerciseEditor(display.id)
                display.screenshot().recycle()
            }
        }
    }

    @Test fun acceptanceDisplaysIsolateEditorsFromTheMainScreen() = runBlocking {
        assertThrows(IllegalArgumentException::class.java) {
            displayImePolicy(Display.DEFAULT_DISPLAY, isolate = true)
        }
        for (publicDisplay in listOf(false, true)) {
            verifyMainImeUnchanged {
                IsolatedTestDisplay(allowSystemPicker = publicDisplay).use { display ->
                    val id = display.displayId
                    assertEquals("acceptance display IME policy", 2, displayImePolicy(id))
                    val required = (1 shl 7) or (1 shl 11) or (1 shl 12)
                    assertEquals("trusted display with independent focus", required,
                        checkNotNull(displays.getDisplay(id)).flags and required)
                    exerciseEditor(id, display.activity)
                    assertEquals(2, displayImePolicy(id))
                    id
                }
            }
        }
    }

    private suspend fun onMobileDisplay(
        backend: MobileBackendKind = MobileBackendKind.SHIZUKU,
        test: suspend (MobileDisplaySession) -> Unit,
    ) {
        verifyMainImeUnchanged {
            var pid = 0
            MobileDisplaySession.start(backend, app.applicationInfo.sourceDir) { command ->
                pid = launchHost(command)
            }.use { display ->
                check(display.id > 0 && displays.getDisplay(display.id) != null)
                if (backend == MobileBackendKind.ROOT) {
                    // Root commands reap their process group when they finish.
                    val group = shell("cat /proc/$pid/stat").substringAfterLast(") ").split(' ')[2].toInt()
                    assertEquals("display host must own its group", pid, group)
                }
                // Verify routing before any editor can request an IME on a user's display.
                assertEquals("Mobile Use display IME policy", 2, displayImePolicy(display.id))
                test(display)
                assertEquals(2, displayImePolicy(display.id))
                display.id
            }
        }
    }

    private suspend fun verifyMainImeUnchanged(openAndCloseDisplay: suspend () -> Int) {
        check(app.packageName == "com.galiais.agent.acceptance")
        val automation = inst.uiAutomation
        val oldFlags = automation.serviceInfo.flags
        val original = displayImePolicy(Display.DEFAULT_DISPLAY)
        try {
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = oldFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            }
            inst.requireMainImeIdle()
            val mainIme = mainImeWindows()
            check(mainIme.isEmpty()) { "Main screen keyboard appeared before the test" }
            coroutineScope {
                // A keyboard can appear and disappear while a blocking input command is running.
                val monitor = launch(Dispatchers.IO) {
                    while (isActive) {
                        assertEquals("main screen IME during operation", mainIme, mainImeWindows())
                        delay(40)
                    }
                }
                try {
                    val id = openAndCloseDisplay()
                    withTimeout(5_000) { while (displays.getDisplay(id) != null) delay(40) }
                    assertEquals(original, displayImePolicy(Display.DEFAULT_DISPLAY))
                    assertEquals("main screen IME after release", mainIme, mainImeWindows())
                } finally {
                    monitor.cancel()
                }
            }
        } finally {
            automation.serviceInfo = automation.serviceInfo.apply { flags = oldFlags }
        }
    }

    private fun mainImeWindows() = inst.uiAutomation.windowsOnAllDisplays[Display.DEFAULT_DISPLAY]
        .also { check(!it.isNullOrEmpty()) }
        .filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
        .map { it.id }.toSet()

    private fun startActivity(id: Int): Activity {
        check(id > 0)
        inst.requireMainImeIdle()
        return inst.startActivitySync(
            Intent(app, ChatAcceptanceActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
            ActivityOptions.makeBasic().setLaunchDisplayId(id).toBundle(),
        )
    }

    private suspend fun exerciseEditor(id: Int, host: Activity? = null) {
        val mainIme = mainImeWindows()
        val activity = host ?: startActivity(id)
        try {
            check(activity.display?.displayId == id)
            lateinit var editor: EditText
            inst.runOnMainSync {
                editor = EditText(activity)
                check(editor.showSoftInputOnFocus)
                activity.setContentView(editor)
                check(editor.requestFocus())
            }
            inst.waitForIdleSync()
            repeat(3) {
                // Separate taps so Android doesn't select the previous word on a double tap.
                if (it != 0) delay(ViewConfiguration.getDoubleTapTimeout().toLong())
                inst.requireMainImeIdle()
                shell("input -d $id tap 600 600")
                inst.runOnMainSync {
                    check(editor.hasWindowFocus() && editor.isFocused)
                    assertEquals(editor.length(), editor.selectionStart)
                    checkNotNull(editor.windowInsetsController).show(WindowInsets.Type.ime())
                }
                inst.requireMainImeIdle()
                shell("input -d $id text test")
                inst.waitForIdleSync()
                assertEquals("main screen IME windows", mainIme, mainImeWindows())
                inst.runOnMainSync {
                    check(editor.rootWindowInsets.isVisible(WindowInsets.Type.ime()).not())
                    assertEquals("test".repeat(it + 1), editor.text.toString())
                }
            }
        } finally {
            if (host == null) inst.runOnMainSync { activity.finishAndRemoveTask() }
        }
    }

    @Test fun accessibilityWritesWithoutSyntheticClicksOrFocusChanges() = runBlocking {
        onMobileDisplay { display ->
            val automation = inst.uiAutomation
            val activity = startActivity(display.id)
            lateinit var editor: EditText
            var clicks = 0
            var submits = 0
            try {
                check(activity.display?.displayId == display.id)
                inst.runOnMainSync {
                    val owner = Button(activity).apply { isFocusableInTouchMode = true; text = "保留焦点" }
                    editor = EditText(activity).apply {
                        id = android.R.id.edit
                        hint = "请输入"
                        setOnClickListener { clicks++ }
                        setOnEditorActionListener { _, _, _ -> submits++; true }
                    }
                    activity.setContentView(LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(owner)
                        addView(editor)
                    })
                    check(owner.requestFocus())
                }
                inst.waitForIdleSync()
                fun field(): AccessibilityNodeInfo? = automation.windowsOnAllDisplays[display.id].orEmpty()
                    .firstNotNullOfOrNull { window -> window.root?.takeIf { it.packageName == app.packageName }
                        ?.findAccessibilityNodeInfosByViewId("android:id/edit")?.singleOrNull() }
                withTimeout(5_000) { while (field() == null) delay(60) }
                fun write(value: String, clear: Boolean, submit: Boolean = false) {
                    val target = checkNotNull(field())
                    check(target.refresh() && target.isEditable)
                    check(setMobileText(target, value, clear, submit) { check(field()?.windowId == target.windowId) })
                    inst.waitForIdleSync()
                    inst.runOnMainSync {
                        assertEquals("synthetic editor clicks", 0, clicks)
                        assertEquals(submit, editor.isFocused)
                        assertEquals(if (submit) 1 else 0, submits)
                    }
                }
                write("独立", false)
                write("输入", false)
                inst.runOnMainSync { assertEquals("独立输入", editor.text.toString()) }
                write("重写", true)
                inst.runOnMainSync { assertEquals("重写", editor.text.toString()) }
                write("提交", false, submit = true)
                inst.runOnMainSync {
                    assertEquals("重写提交", editor.text.toString())
                    editor.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                val password = checkNotNull(field())
                check(password.refresh() && password.isPassword)
                assertThrows(SecurityException::class.java) {
                    setMobileText(password, "拒绝", true, true) {}
                }
                inst.runOnMainSync {
                    assertEquals("重写提交", editor.text.toString())
                    assertEquals(1, submits)
                }
            } finally {
                inst.runOnMainSync { activity.finishAndRemoveTask() }
            }
        }
    }
}
