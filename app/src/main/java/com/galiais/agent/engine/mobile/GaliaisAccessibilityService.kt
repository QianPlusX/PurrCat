package com.galiais.agent.engine.mobile

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Galiais 内置无障碍服务（PRoot / 免 Root 手机操控核心引擎）：
 * - Android 11+ (API 30+) 原生 `takeScreenshot(DEFAULT_DISPLAY)` 零弹窗截屏；
 * - 毫秒级 `rootInActiveWindow` UI 节点树读取；
 * - `dispatchGesture` 精准点击 / 长按 / 滑动；
 * - `ACTION_SET_TEXT` 原生中文与 Emoji 文本输入；
 * - `TYPE_ACCESSIBILITY_OVERLAY` 复用贴边急停按钮。
 */
class GaliaisAccessibilityService : AccessibilityService() {

    data class ScreenshotBytes(
        val jpeg: ByteArray,
        val screenWidth: Int,
        val screenHeight: Int,
        val width: Int,
        val height: Int,
    )

    data class UiTreeDump(
        val packageName: String,
        val nodes: List<UiTreeNode>,
        val filteredWindowCount: Int = 0,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainExecutor = Executor { cmd -> mainHandler.post(cmd) }
    internal val stopOverlay = MobileStopOverlay()
    @Volatile private var lastWindowPackage: String = ""

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        connectedFlow.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val pkg = event?.packageName?.toString()?.trim()
        if (!pkg.isNullOrEmpty()) lastWindowPackage = pkg
        if (event != null) {
            val scope = when (event.eventType) {
                AccessibilityEvent.TYPE_VIEW_CLICKED,
                AccessibilityEvent.TYPE_VIEW_LONG_CLICKED,
                AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> SkydiveInputGuard.Scope.POINTER
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
                AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED -> SkydiveInputGuard.Scope.KEYBOARD
                AccessibilityEvent.TYPE_VIEW_SCROLLED -> SkydiveInputGuard.Scope.SCROLL
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> SkydiveInputGuard.Scope.WINDOW
                else -> null
            }
            if (scope != null) {
                SkydiveInputGuard.recordPhysicalUserEvent(scope, pkg.orEmpty())
            }
        }
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        stopOverlay.hide()
        SkydiveDrawingOverlay.releaseAll()
        if (instance === this) instance = null
        connectedFlow.value = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopOverlay.hide()
        SkydiveDrawingOverlay.releaseAll()
        if (instance === this) instance = null
        connectedFlow.value = false
        super.onDestroy()
    }

    fun currentForegroundPackage(): String {
        val rootPkg = runCatching { displayRoot(null, null)?.packageName?.toString()?.trim() }.getOrNull()
        return rootPkg.orEmpty()
    }

    /** Android 11+ 原生无障碍截屏并返回原始软位图（供裁剪与 SoM 标注）。 */
    suspend fun captureScreenshotBitmap(): Bitmap {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw IllegalStateException("免 Root 无障碍截屏需要 Android 11 及以上系统")
        }
        return suspendCancellableCoroutine { cont ->
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val buffer = screenshot.hardwareBuffer
                    var hwBitmap: Bitmap? = null
                    try {
                        val colorSpace = screenshot.colorSpace
                        hwBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                            ?: throw IllegalStateException("无法解码系统截屏帧缓冲")
                        val softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            ?: throw IllegalStateException("无法转换系统截屏位图")
                        if (cont.isActive) cont.resume(softBitmap) else softBitmap.recycle()
                    } catch (e: Exception) {
                        if (cont.isActive) cont.resumeWithException(e)
                    } finally {
                        runCatching { hwBitmap?.recycle() }
                        runCatching { buffer.close() }
                    }
                }

                override fun onFailure(errorCode: Int) {
                    val reason = when (errorCode) {
                        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "截屏过于频繁，请等待 1 秒后重试"
                        ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "无障碍截屏权限未生效，请重新开关无障碍服务"
                        ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "当前窗口受 FLAG_SECURE 隐私保护，系统禁止截屏"
                        else -> "无障碍截屏失败 · 错误码 $errorCode"
                    }
                    if (cont.isActive) cont.resumeWithException(IllegalStateException(reason))
                }
            })
        }
    }

    /** Android 11+ 原生无障碍截屏（无需 Root、无需每次录屏授权弹窗）。 */
    suspend fun captureScreenshot(maxWidth: Int, quality: Int): ScreenshotBytes {
        val softBitmap = captureScreenshotBitmap()
        val origW = softBitmap.width
        val origH = softBitmap.height
        val scaled = if (origW > maxWidth) {
            val targetH = ((origH.toFloat() * maxWidth) / origW).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(softBitmap, maxWidth, targetH, true).also {
                if (it !== softBitmap) softBitmap.recycle()
            }
        } else {
            softBitmap
        }
        val outW = scaled.width
        val outH = scaled.height
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 95), baos)
        scaled.recycle()
        return ScreenshotBytes(baos.toByteArray(), origW, origH, outW, outH)
    }

    /** 毫秒级遍历当前活动窗口（可选遍历全部交互窗口，含输入法、弹窗、画中画与分屏）返回统一精简节点列表。 */
    private fun displayRoot(id: Int?, pkg: String?): AccessibilityNodeInfo? {
        if (id == null) {
            val root = rootInActiveWindow ?: return null
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && windowsOnAllDisplays[Display.DEFAULT_DISPLAY].orEmpty().none { it.id == root.windowId }) return null
            return root
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || id <= 0) return null
        return windowsOnAllDisplays[id].orEmpty().sortedByDescending { it.layer }
            .firstOrNull { it.isFocused && it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION && it.root?.packageName?.toString() == pkg }?.root
    }

    internal suspend fun windowScope(displayId: Int): Set<Pair<Int, String>> = withContext(Dispatchers.Main) {
        val visible = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) windowsOnAllDisplays[displayId].orEmpty()
            else windows.orEmpty()
        check(visible.isNotEmpty()) { "无法确认可见窗口范围" }
        visible.map { it.id to it.root?.packageName?.toString().orEmpty() }.toSet()
    }

    suspend fun dumpUiTree(
        maxNodes: Int = 160,
        allWindows: Boolean = false,
        displayId: Int? = null,
        targetPackage: String? = null,
        windowPackageFilter: ((String) -> Boolean)? = null,
        expectedWindows: Set<Pair<Int, String>>? = null,
        bypassBuiltinGuards: Boolean = false,
        userBlockedPackages: List<String> = emptyList(),
    ): UiTreeDump = withContext(Dispatchers.Main) {
        val activeRoot = displayRoot(displayId, targetPackage)
        if (windowPackageFilter != null) check(activeRoot != null) { "无法确认当前活动窗口" }
        val activeRootPkg = activeRoot?.packageName?.toString()?.trim().orEmpty()
        if (windowPackageFilter != null) check(windowPackageFilter(activeRootPkg)) { "活动窗口缺少本次授权" }
        if (activeRootPkg.isNotEmpty() && MobileUseLogic.isHardDeniedPackage(activeRootPkg, userBlockedPackages, bypassBuiltinGuards = bypassBuiltinGuards)) {
            throw SecurityException("禁止读取凭据或锁屏窗口 $activeRootPkg")
        }
        fun isWindowAllowed(pkgName: String): Boolean {
            val clean = pkgName.trim()
            if (clean.isEmpty() || MobileUseLogic.isHardDeniedPackage(clean, userBlockedPackages, bypassBuiltinGuards = bypassBuiltinGuards)) return false
            if (windowPackageFilter != null && !windowPackageFilter(clean)) return false
            return true
        }

        val roots = ArrayList<AccessibilityNodeInfo>()
        var filteredWindowCount = 0
        if (allWindows || expectedWindows != null) {
            val id = displayId ?: Display.DEFAULT_DISPLAY
            val winList = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) windowsOnAllDisplays[id].orEmpty()
                else windows.orEmpty()).sortedByDescending { it.layer }
            if (expectedWindows != null) {
                MobileUseSecurityPolicy.requireSameWindows(expectedWindows, winList.map { it.id to it.root?.packageName?.toString().orEmpty() }.toSet())
            }
            for (win in winList) {
                if (!allWindows && win.id != activeRoot?.windowId) continue
                if (win.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && win.displayId != id) continue
                val r = runCatching { win.root }.getOrNull() ?: continue
                val winPkg = r.packageName?.toString()?.trim().orEmpty()
                if (expectedWindows != null) check((win.id to winPkg) in expectedWindows) { "采集窗口已变化" }
                if ((displayId != null && winPkg != targetPackage) || !isWindowAllowed(winPkg)) {
                    filteredWindowCount++
                    continue
                }
                if (roots.none { it == r }) roots += r
            }
        }
        if (roots.isEmpty()) {
            val fallback = activeRoot
                ?: throw IllegalStateException("无法获取当前活动窗口，请确保屏幕已亮起且无障碍服务处于开启状态")
            if (!isWindowAllowed(activeRootPkg)) {
                throw SecurityException("未获授权，无法读取敏感或未知窗口 ${activeRootPkg.ifBlank { "unknown" }}")
            }
            roots += fallback
        }
        val nodes = ArrayList<UiTreeNode>(minOf(maxNodes, 160))
        val pkg = activeRootPkg.takeIf { it.isNotEmpty() && isWindowAllowed(it) }
            ?: roots.firstOrNull()?.packageName?.toString()?.trim().orEmpty()
                .ifEmpty { lastWindowPackage.takeIf { isWindowAllowed(it) }.orEmpty() }
        val rect = Rect()
        var idx = 0

        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 48 || nodes.size >= maxNodes) return
            if (!node.isVisibleToUser) return
            val nodePkg = node.packageName?.toString()?.trim().orEmpty()
            if (!isWindowAllowed(nodePkg)) return
            node.getBoundsInScreen(rect)
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) node.hintText?.toString()?.trim().orEmpty() else ""
            val stateDesc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) node.stateDescription?.toString()?.trim().orEmpty() else ""
            val resId = node.viewIdResourceName?.trim().orEmpty().substringAfterLast('/')
            val cls = node.className?.toString()?.trim().orEmpty()
            val clickable = node.isClickable
            val longClickable = node.isLongClickable
            val editable = node.isEditable || cls.contains("EditText", ignoreCase = true)
            val scrollable = node.isScrollable
            @Suppress("DEPRECATION")
            val checked = node.isChecked
            val selected = node.isSelected
            val focused = node.isFocused
            val enabled = node.isEnabled
            val isPassword = node.isPassword
            val validRect = rect.right > rect.left && rect.bottom > rect.top
            if (validRect && (text.isNotEmpty() || desc.isNotEmpty() || hint.isNotEmpty() || stateDesc.isNotEmpty() || clickable || editable || scrollable || focused || isPassword)) {
                nodes += UiTreeNode(
                    index = idx++,
                    text = if (isPassword) "[REDACTED_PASSWORD]" else text.take(160),
                    contentDesc = if (isPassword) "[REDACTED_PASSWORD]" else desc.take(160),
                    hintText = if (isPassword) "" else hint.take(120),
                    stateDescription = stateDesc.take(80),
                    resourceId = resId,
                    className = cls,
                    packageName = nodePkg,
                    left = rect.left,
                    top = rect.top,
                    right = rect.right,
                    bottom = rect.bottom,
                    clickable = clickable,
                    longClickable = longClickable,
                    editable = editable,
                    scrollable = scrollable,
                    checked = checked,
                    selected = selected,
                    focused = focused,
                    enabled = enabled,
                    isPassword = isPassword,
                )
            }
            val count = node.childCount
            for (i in 0 until count) {
                if (nodes.size >= maxNodes) break
                val child = node.getChild(i) ?: continue
                visit(child, depth + 1)
            }
        }

        for (r in roots) {
            if (nodes.size >= maxNodes) break
            visit(r, 0)
        }
        UiTreeDump(packageName = pkg, nodes = nodes, filteredWindowCount = filteredWindowCount)
    }

    suspend fun performTap(x: Int, y: Int, durationMs: Long = 80L, beforeAction: () -> Unit = {}): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(40L, 2500L)))
            .build()
        return dispatchGestureAwait(gesture, beforeAction)
    }

    suspend fun performDoubleTap(x: Int, y: Int, beforeAction: () -> Unit = {}): Boolean {
        val p1 = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val p2 = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0L, 55L))
            .addStroke(GestureDescription.StrokeDescription(p2, 120L, 55L))
            .build()
        return dispatchGestureAwait(gesture, beforeAction)
    }

    suspend fun performSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 320L, beforeAction: () -> Unit = {}): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceIn(80L, 2500L)))
            .build()
        return dispatchGestureAwait(gesture, beforeAction)
    }

    /** 长按后平滑拖拽（如拖动滑块、排序卡片或图标）。 */
    suspend fun performDrag(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        holdMs: Long = 450L,
        moveMs: Long = 420L,
        beforeAction: () -> Unit = {},
    ): Boolean {
        val hold = holdMs.coerceIn(150L, 2000L)
        val move = moveMs.coerceIn(120L, 2500L)
        val pHold = Path().apply { moveTo(x1.toFloat(), y1.toFloat()) }
        val pMove = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val s1 = GestureDescription.StrokeDescription(pHold, 0L, hold, true)
        val s2 = s1.continueStroke(pMove, hold, move, false)
        if (!dispatchGestureAwait(GestureDescription.Builder().addStroke(s1).build(), beforeAction)) return false
        return dispatchGestureAwait(GestureDescription.Builder().addStroke(s2).build(), beforeAction)
    }

    /** 真双指缩放手势（地图、相册、网页放大缩小）。 */
    suspend fun performPinch(
        finger1: IntArray,
        finger2: IntArray,
        durationMs: Long = 380L,
        beforeAction: () -> Unit = {},
    ): Boolean {
        val dur = durationMs.coerceIn(120L, 2000L)
        val p1 = Path().apply {
            moveTo(finger1[0].toFloat(), finger1[1].toFloat())
            lineTo(finger1[2].toFloat(), finger1[3].toFloat())
        }
        val p2 = Path().apply {
            moveTo(finger2[0].toFloat(), finger2[1].toFloat())
            lineTo(finger2[2].toFloat(), finger2[3].toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p1, 0L, dur))
            .addStroke(GestureDescription.StrokeDescription(p2, 0L, dur))
            .build()
        return dispatchGestureAwait(gesture, beforeAction)
    }

    suspend fun isMainDisplayImeVisible(): Boolean = withContext(Dispatchers.Main.immediate) {
        val main = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowsOnAllDisplays[Display.DEFAULT_DISPLAY]
        } else windows
        main.orEmpty().any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    }

    // Recheck on the service thread after resolving a node and before each individual action.
    private fun verifySecondaryTarget(
        displayId: Int,
        targetPackage: String?,
        target: AccessibilityNodeInfo,
        bypassBuiltinGuards: Boolean = false,
        userBlockedPackages: List<String> = emptyList(),
    ) {
        check(displayId > 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
        val windows = windowsOnAllDisplays
        check(windows[Display.DEFAULT_DISPLAY].orEmpty().none {
            it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD
        }) { "主屏正在输入，副屏操作已暂停" }
        val focused = windows[displayId].orEmpty().firstOrNull { it.isFocused }
        val actual = focused?.root?.packageName?.toString()
        MobileUseSecurityPolicy.assertNotHardDenied(
            actual,
            context = "独立副屏操作",
            userBlockedPackages = userBlockedPackages,
            bypassBuiltinGuards = bypassBuiltinGuards,
        )
        check(!actual.isNullOrBlank() && actual == targetPackage && target.packageName?.toString() == actual &&
            focused.id == target.windowId) { "副屏操作窗口已变化" }
    }

    suspend fun performNodeAction(
        target: UiTreeNode,
        actionName: String = "click",
        beforeAction: () -> Unit = {},
        displayId: Int? = null,
        targetPackage: String? = null,
    ): Boolean = withContext(Dispatchers.Main) {
        beforeAction()
        val root = displayRoot(displayId, targetPackage) ?: return@withContext false
        val rect = Rect()
        fun findMatch(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (node == null || depth > 48) return null
            node.getBoundsInScreen(rect)
            val boundsClose = kotlin.math.abs(rect.left - target.left) <= 6 &&
                kotlin.math.abs(rect.top - target.top) <= 6 &&
                kotlin.math.abs(rect.right - target.right) <= 6 &&
                kotlin.math.abs(rect.bottom - target.bottom) <= 6
            val textSame = target.text.isEmpty() || node.text?.toString()?.trim() == target.text
            if (boundsClose && textSame) return node
            for (i in 0 until node.childCount) {
                val hit = findMatch(node.getChild(i), depth + 1)
                if (hit != null) return hit
            }
            return null
        }
        var cur = findMatch(root, 0) ?: return@withContext false
        if (displayId != null && cur.isEditable) return@withContext false
        val actionId = when (actionName.lowercase()) {
            "long_click", "longpress" -> AccessibilityNodeInfo.ACTION_LONG_CLICK
            "scroll_forward" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            "scroll_backward" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            "focus" -> AccessibilityNodeInfo.ACTION_FOCUS
            else -> AccessibilityNodeInfo.ACTION_CLICK
        }
        var hops = 0
        while (actionId == AccessibilityNodeInfo.ACTION_CLICK && !cur.isClickable && cur.parent != null && hops < 5) {
            cur = cur.parent
            hops++
        }
        if (displayId != null && (cur.isEditable || (actionId == AccessibilityNodeInfo.ACTION_CLICK && !cur.isClickable))) {
            return@withContext false
        }
        if (displayId != null) verifySecondaryTarget(displayId, targetPackage, cur)
        beforeAction()
        cur.performAction(actionId)
    }

    private suspend fun dispatchGestureAwait(gesture: GestureDescription, beforeAction: () -> Unit): Boolean =
        suspendCancellableCoroutine { cont ->
            val dispatch = Runnable {
                if (!cont.isActive) return@Runnable
                try { beforeAction() } catch (e: Exception) {
                    if (cont.isActive) cont.resumeWithException(e)
                    return@Runnable
                }
                val accepted = dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(true)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (cont.isActive) cont.resume(false)
                    }
                }, mainHandler)
                if (!accepted && cont.isActive) cont.resume(false)
            }
            cont.invokeOnCancellation { mainHandler.removeCallbacks(dispatch) }
            mainHandler.post(dispatch)
        }

    /** 原生中文/Unicode 文本输入：自动寻找当前聚焦或可见可编辑输入框并执行 ACTION_SET_TEXT。 */
    suspend fun performTextInput(
        text: String,
        clearFirst: Boolean,
        submit: Boolean,
        beforeAction: () -> Unit = {},
        displayId: Int? = null,
        targetPackage: String? = null,
        bypassBuiltinGuards: Boolean = false,
        userBlockedPackages: List<String> = emptyList(),
    ): Boolean =
        withContext(Dispatchers.Main) {
            val root = displayRoot(displayId, targetPackage) ?: return@withContext false
            val rootPkg = root.packageName?.toString()?.trim().orEmpty()
            if (rootPkg.isNotEmpty() && MobileUseLogic.isHardDeniedPackage(rootPkg, userBlockedPackages, bypassBuiltinGuards = bypassBuiltinGuards)) {
                throw SecurityException("禁止向凭据或锁屏窗口输入文字 · $rootPkg")
            }
            val target = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?.takeIf { it.isEditable && (displayId == null || it.windowId == root.windowId) }
                ?: findFirstEditable(root, 0)
                ?: return@withContext false
            fun checkTarget() {
                beforeAction()
                MobileUseSecurityPolicy.assertNotHardDenied(
                    target.packageName?.toString(),
                    context = "文本输入",
                    userBlockedPackages = userBlockedPackages,
                    bypassBuiltinGuards = bypassBuiltinGuards,
                )
                if (displayId != null) verifySecondaryTarget(
                    displayId, targetPackage, target,
                    bypassBuiltinGuards = bypassBuiltinGuards,
                    userBlockedPackages = userBlockedPackages,
                )
            }
            setMobileText(target, text, clearFirst, submit, allowPasswordInput = bypassBuiltinGuards, checkTarget = ::checkTarget)
        }

    private fun findFirstEditable(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 36) return null
        if (node.isVisibleToUser && node.isEditable) return node
        for (i in 0 until node.childCount) {
            val hit = findFirstEditable(node.getChild(i), depth + 1)
            if (hit != null) return hit
        }
        return null
    }

    suspend fun performSystemKey(canonicalKey: String, beforeAction: () -> Unit = {}): Boolean = withContext(Dispatchers.Main) {
        val action = when (MobileUseLogic.normalizeKeyName(canonicalKey)) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_LOCK_SCREEN else return@withContext false
            "screenshot" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_TAKE_SCREENSHOT else return@withContext false
            else -> return@withContext false
        }
        beforeAction()
        performGlobalAction(action)
    }

    companion object {
        @Volatile var instance: GaliaisAccessibilityService? = null
            private set

        private val connectedFlow = MutableStateFlow(false)
        val connected: StateFlow<Boolean> = connectedFlow.asStateFlow()

        fun isEnabledInSystemSettings(context: Context): Boolean {
            val expected = ComponentName(context, GaliaisAccessibilityService::class.java).flattenToString()
            val expectedShort = ComponentName(context, GaliaisAccessibilityService::class.java).flattenToShortString()
            val enabled = runCatching {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            }.getOrNull().orEmpty()
            return enabled.split(':').any { it.equals(expected, ignoreCase = true) || it.equals(expectedShort, ignoreCase = true) }
        }
    }
}

internal fun setMobileText(
    target: AccessibilityNodeInfo,
    text: String,
    clearFirst: Boolean,
    submit: Boolean,
    allowPasswordInput: Boolean = false,
    checkTarget: () -> Unit,
): Boolean {
    fun verifyEditor() {
        checkTarget()
        if (!allowPasswordInput && target.isPassword) throw SecurityException("禁止向密码输入框自动输入")
        check(target.isEditable && target.isEnabled) { "目标输入框不可编辑" }
    }

    // ACTION_SET_TEXT 可直接写入。先点击会调起软键盘，还可能触发应用的点击事件。
    verifyEditor()
    val finalText = if (clearFirst || target.isShowingHintText) text else target.text?.toString().orEmpty() + text
    val args = Bundle().apply {
        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText)
    }
    if (!target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
    if (submit && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        // 系统 EditText 仅在聚焦时处理回车。写入后失败不能回退到粘贴，否则会重复输入。
        check(target.refresh()) { "文字已写入，输入框已关闭" }
        verifyEditor()
        if (!target.isFocused) {
            check(target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) && target.refresh() && target.isFocused) {
                "文字已写入，无法聚焦提交"
            }
            verifyEditor()
        }
        check(target.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
            "文字已写入，输入框不支持提交"
        }
    }
    return true
}
