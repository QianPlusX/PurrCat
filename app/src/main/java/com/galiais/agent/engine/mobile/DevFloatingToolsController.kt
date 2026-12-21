package com.galiais.agent.engine.mobile

import com.galiais.agent.BuildConfig.APP_NAME
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.galiais.agent.GaliaisApplication
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.StringReader
import java.util.Locale
import java.util.UUID
import javax.xml.parsers.SAXParserFactory
import kotlin.math.roundToInt

data class ActivityRecordEntry(val packageName: String, val activityName: String, val timestampMs: Long)
data class InspectedWidgetInfo(
    val className: String, val resourceId: String, val text: String, val contentDesc: String,
    val bounds: String, val clickable: Boolean, val packageName: String,
)
data class PickedColorInfo(val argb: Int, val hex: String, val rgb: String, val x: Int, val y: Int, val timestampMs: Long)
data class DevFloatingToolsState(
    val activityMonitorRunning: Boolean = false, val layoutInspectorRunning: Boolean = false,
    val colorPickerRunning: Boolean = false, val currentActivity: ActivityRecordEntry? = null,
    val activityHistory: List<ActivityRecordEntry> = emptyList(), val lastInspectedWidget: InspectedWidgetInfo? = null,
    val lastPickedColor: PickedColorInfo? = null, val statusMessage: String? = null,
)

internal data class WidgetBox(
    val info: InspectedWidgetInfo, val left: Int, val top: Int, val right: Int, val bottom: Int, val depth: Int,
)

class DevFloatingToolsController(private val app: GaliaisApplication) {
    private enum class Tool { ACTIVITY, LAYOUT, COLOR }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val jobs = mutableMapOf<Tool, Job>()
    private val views = mutableMapOf<Tool, View>()
    private val mutable = MutableStateFlow(DevFloatingToolsState())
    val state: StateFlow<DevFloatingToolsState> = mutable.asStateFlow()
    private val context: Context by lazy {
        if (Build.VERSION.SDK_INT < 30) app else {
            val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            app.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        }
    }
    private val windows by lazy { context.getSystemService(WindowManager::class.java) }
    private fun dp(value: Int) = (context.resources.displayMetrics.density * value).roundToInt()

    fun toggleActivityMonitor() = toggle(Tool.ACTIVITY) { monitor() }
    fun toggleLayoutInspector() = toggle(Tool.LAYOUT) { inspector() }
    fun toggleColorPicker() = toggle(Tool.COLOR) { picker() }

    fun stopAll() {
        scope.launch { jobs.values.toList().forEach { it.cancel() } }
    }

    private fun toggle(tool: Tool, run: suspend CoroutineScope.() -> Unit) {
        scope.launch {
            jobs[tool]?.let { it.cancel(); return@launch }
            if (!Settings.canDrawOverlays(app)) {
                message("请先在系统设置中允许 $APP_NAME 显示悬浮窗")
                return@launch
            }
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    running(tool, true)
                    run()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    message(e.localizedMessage ?: "开发工具启动失败")
                } finally {
                    remove(tool)
                    jobs.remove(tool)
                    running(tool, false)
                }
            }
            jobs[tool] = job
            job.start()
        }
    }

    private fun running(tool: Tool, enabled: Boolean) {
        val s = mutable.value
        mutable.value = when (tool) {
            Tool.ACTIVITY -> s.copy(activityMonitorRunning = enabled)
            Tool.LAYOUT -> s.copy(layoutInspectorRunning = enabled)
            Tool.COLOR -> s.copy(colorPickerRunning = enabled)
        }.let { if (enabled) it.copy(statusMessage = null) else it }
    }

    private fun message(text: String) { mutable.value = mutable.value.copy(statusMessage = text) }

    private fun remove(tool: Tool) {
        views.remove(tool)?.let { runCatching { windows.removeViewImmediate(it) } }
    }

    private fun show(tool: Tool, view: View, full: Boolean) {
        remove(tool)
        check(Settings.canDrawOverlays(app)) { "悬浮窗权限已关闭" }
        val size = if (full) -1 else -2
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            (if (full) WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN else 0)
        val params = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            if (!full) { x = dp(12); y = dp(if (tool == Tool.ACTIVITY) 68 else 128) }
        }
        windows.addView(view, params)
        views[tool] = view
    }

    private fun bar(vertical: Boolean = false) = LinearLayout(context).apply {
        orientation = if (vertical) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(8), dp(3), dp(8), dp(3))
        background = GradientDrawable().apply { setColor(0xf0212429.toInt()); cornerRadius = dp(14).toFloat() }
    }

    private fun label(row: LinearLayout, text: String, tap: (() -> Unit)? = null) = TextView(context).apply {
        this.text = text
        textSize = 13f
        setTextColor(if (tap == null) Color.WHITE else 0xff97d6ff.toInt())
        setPadding(dp(6), dp(8), dp(6), dp(8))
        if (tap != null) setOnClickListener { tap() }
        row.addView(this)
    }

    private fun drag(handle: View, bar: View) {
        var deltaX = 0f
        var deltaY = 0f
        handle.setOnTouchListener { _, event ->
            val params = bar.layoutParams as WindowManager.LayoutParams
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { deltaX = event.rawX - params.x; deltaY = event.rawY - params.y }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (event.rawX - deltaX).roundToInt().coerceAtLeast(0)
                    params.y = (event.rawY - deltaY).roundToInt().coerceAtLeast(0)
                    windows.updateViewLayout(bar, params)
                }
                MotionEvent.ACTION_UP -> handle.performClick()
            }
            true
        }
    }

    private fun copy(text: String) {
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(APP_NAME, text))
    }

    private suspend fun monitor() {
        val row = bar()
        val title = label(row, "正在读取 Activity…")
        title.maxWidth = dp(238)
        drag(title, row)
        label(row, "复制") { state.value.currentActivity?.let { copy(it.packageName + "/" + it.activityName) } }
        label(row, "关闭") { jobs[Tool.ACTIVITY]?.cancel() }
        show(Tool.ACTIVITY, row, false)
        while (true) {
            try {
                val result = app.mobileUse.runDebugPrivilegedCommand(
                    "dumpsys activity activities | grep -E 'topResumedActivity|mResumedActivity|ResumedActivity:|Resumed:|mTopResumedActivity'",
                ) ?: error("读取 Activity 需要 Root 或 Shizuku")
                val entry = parseResumedActivityOutput(result.stdout) ?: error("未找到前台 Activity")
                val previous = state.value.currentActivity
                if (entry.packageName != previous?.packageName || entry.activityName != previous.activityName) {
                    mutable.value = state.value.copy(currentActivity = entry, activityHistory = (state.value.activityHistory + entry).takeLast(50))
                }
                title.text = entry.packageName + " / " + entry.activityName.removePrefix(entry.packageName + ".").let {
                    if (entry.activityName.startsWith(entry.packageName + ".")) ".$it" else it
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { title.text = e.localizedMessage ?: "读取失败"; message(title.text.toString()) }
            delay(1200)
        }
    }

    private suspend fun CoroutineScope.inspector() {
        val row = bar()
        drag(label(row, "布局"), row)
        var capture: Job? = null
        label(row, "采集布局") {
            if (capture?.isActive != true) capture = launch {
                row.visibility = View.INVISIBLE
                try {
                    delay(100)
                    val boxes = readLayout()
                    ensureActive()
                    check(boxes.isNotEmpty()) { "未采集到可见控件" }
                    showInspection(boxes)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { row.visibility = View.VISIBLE; message(e.localizedMessage ?: "布局采集失败") }
            }
        }
        label(row, "关闭") { jobs[Tool.LAYOUT]?.cancel() }
        show(Tool.LAYOUT, row, false)
        awaitCancellation()
    }

    private suspend fun readLayout(): List<WidgetBox> = withContext(Dispatchers.IO) {
        val service = GaliaisAccessibilityService.instance
        if (service != null) {
            return@withContext withContext(Dispatchers.Main.immediate) {
                val root = checkNotNull(service.rootInActiveWindow) { "无法获取当前窗口" }
                val nodes = mutableListOf<WidgetBox>()
                fun visit(node: android.view.accessibility.AccessibilityNodeInfo, depth: Int) {
                    val pkg = node.packageName?.toString().orEmpty()
                    if (!node.isVisibleToUser || MobileUseLogic.isHardDeniedPackage(pkg) || depth > 64 || nodes.size >= 2048) return
                    val rect = Rect().also(node::getBoundsInScreen)
                    val bounds = "[" + rect.left + "," + rect.top + "][" + rect.right + "," + rect.bottom + "]"
                    if (!rect.isEmpty) {
                        val info = InspectedWidgetInfo(node.className?.toString().orEmpty(), node.viewIdResourceName.orEmpty(),
                            if (node.isPassword) "••••" else node.text?.toString().orEmpty(),
                            if (node.isPassword) "" else node.contentDescription?.toString().orEmpty(), bounds, node.isClickable, pkg)
                        nodes += WidgetBox(info, rect.left, rect.top, rect.right, rect.bottom, depth)
                    }
                    for (i in 0 until node.childCount) node.getChild(i)?.let { visit(it, depth + 1) }
                }
                visit(root, 0)
                nodes
            }
        }
        val tmp = "/data/local/tmp/galiais-inspect-" + UUID.randomUUID() + ".xml"
        val cmd = "trap 'rm -f $tmp' EXIT; uiautomator dump $tmp >/dev/null && cat $tmp"
        val output = app.mobileUse.runDebugPrivilegedCommand(cmd, 25) ?: error("采集布局需要无障碍、Root 或 Shizuku")
        check(output.exitCode == 0) { "无法导出当前布局" }
        parseUiHierarchyNodes(output.stdout)
    }

    private fun showInspection(boxes: List<WidgetBox>) {
        val root = FrameLayout(context)
        val card = bar(true)
        val text = label(card, "点击控件查看详情")
        text.maxLines = 7
        var details = ""
        val surface = BoxView(context, boxes) { info ->
            mutable.value = state.value.copy(lastInspectedWidget = info)
            details = listOf(info.className, info.resourceId, info.text, info.contentDesc, info.bounds, info.packageName)
                .filter(String::isNotBlank).joinToString("\n")
            text.text = details
        }
        val actions = bar()
        label(actions, "复制") { if (details.isNotEmpty()) copy(details) }
        label(actions, "关闭") { jobs[Tool.LAYOUT]?.cancel() }
        card.addView(actions)
        root.addView(surface)
        root.addView(card, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        show(Tool.LAYOUT, root, true)
    }

    private class BoxView(context: Context, val boxes: List<WidgetBox>, val select: (InspectedWidgetInfo) -> Unit) : View(context) {
        private val paint = Paint().apply { style = Paint.Style.STROKE }
        private val location = IntArray(2)
        private var selected: WidgetBox? = null

        override fun onDraw(canvas: Canvas) {
            getLocationOnScreen(location)
            canvas.save()
            canvas.translate(-location[0].toFloat(), -location[1].toFloat())
            paint.color = 0xaa51ccff.toInt()
            paint.strokeWidth = 1.5f
            fun draw(box: WidgetBox) = canvas.drawRect(box.left.toFloat(), box.top.toFloat(), box.right.toFloat(), box.bottom.toFloat(), paint)
            boxes.forEach(::draw)
            paint.color = Color.YELLOW
            paint.strokeWidth = 4f
            selected?.let(::draw)
            canvas.restore()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                performClick()
                selected = deepestWidgetAt(boxes, event.rawX.toInt(), event.rawY.toInt())
                selected?.let { select(it.info) }
                invalidate()
            }
            return true
        }
        override fun performClick(): Boolean { super.performClick(); return true }
    }


    private suspend fun captureFrame(): Bitmap {
        val service = GaliaisAccessibilityService.instance
        if (service != null && Build.VERSION.SDK_INT >= 30) return service.captureScreenshotBitmap()
        return withContext(Dispatchers.IO) {
            withPrivateScreenshotFile(app.cacheDir) { file ->
                val engine = app.mobileUse
                val code = if (engine.shizuku.refreshStatus().ready) {
                    engine.shizuku.execToFile("screencap -p", file)
                } else {
                    val path = file.absolutePath.replace("'", "'\\''")
                    engine.runDebugPrivilegedCommand("screencap -p > '$path'", 20)?.exitCode
                }
                check(code == 0) { "截屏需要无障碍、Root 或 Shizuku" }
                checkNotNull(BitmapFactory.decodeFile(file.path)) { "无法读取截屏像素" }
            }
        }
    }

    private suspend fun picker() {
        val bitmap = captureFrame()
        try {
            val root = FrameLayout(context)
            val tools = bar()
            val readout = label(tools, "")
            val surface = ColorView(context, bitmap) { color ->
                mutable.value = state.value.copy(lastPickedColor = color)
                readout.text = color.hex + "   (" + color.x + ", " + color.y + ")\n" + color.rgb
            }
            root.addView(surface)
            label(tools, "复制") { state.value.lastPickedColor?.let { copy(it.hex + "  " + it.rgb + "  (" + it.x + ", " + it.y + ")") } }
            label(tools, "关闭") { jobs[Tool.COLOR]?.cancel() }
            root.addView(tools, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
            show(Tool.COLOR, root, true)
            awaitCancellation()
        } finally {
            remove(Tool.COLOR)
            bitmap.recycle()
        }
    }

    private class ColorView(context: Context, val frame: Bitmap, val picked: (PickedColorInfo) -> Unit) : View(context) {
        private var px = frame.width / 2
        private var py = frame.height / 2
        private val dest = RectF()
        private val zoomDest = RectF()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = false }
        private val circle = Path()
        private val radius = 44f * resources.displayMetrics.density

        init { setBackgroundColor(Color.BLACK); publish() }

        private fun publish() {
            val argb = frame.getPixel(px, py)
            val hex = String.format(Locale.ROOT, "#%06X", argb and 0xffffff)
            val rgb = "rgb(" + Color.red(argb) + "," + Color.green(argb) + "," + Color.blue(argb) + ")"
            picked(PickedColorInfo(argb, hex, rgb, px, py, System.currentTimeMillis()))
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            val scale = minOf(w.toFloat() / frame.width, h.toFloat() / frame.height)
            val x = (w - frame.width * scale) / 2
            val y = (h - frame.height * scale) / 2
            dest.set(x, y, w - x, h - y)
        }

        override fun onDraw(canvas: Canvas) {
            canvas.drawBitmap(frame, null, dest, paint)
            if (dest.isEmpty) return
            val x = dest.left + (px + 0.5f) * dest.width() / frame.width
            val y = dest.top + (py + 0.5f) * dest.height() / frame.height
            val r = minOf(radius, width / 2f, height / 2f)
            val cx = x.coerceIn(r, width - r)
            val cy = (if (y > r * 2.5f) y - r * 1.5f else y + r * 1.5f).coerceIn(r, height - r)
            circle.reset()
            circle.addCircle(cx, cy, r, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(circle)
            canvas.drawColor(Color.DKGRAY)
            val zoom = r / 7.5f
            val left = cx - (px + 0.5f) * zoom
            val top = cy - (py + 0.5f) * zoom
            zoomDest.set(left, top, left + frame.width * zoom, top + frame.height * zoom)
            canvas.drawBitmap(frame, null, zoomDest, paint)
            canvas.restore()
            paint.style = Paint.Style.STROKE
            paint.color = Color.BLACK
            paint.strokeWidth = 4f
            fun cross() {
                canvas.drawCircle(cx, cy, r - 2f, paint)
                canvas.drawLine(cx - r / 2, cy, cx + r / 2, cy, paint)
                canvas.drawLine(cx, cy - r / 2, cx, cy + r / 2, paint)
                canvas.drawCircle(x, y, 5f, paint)
            }
            cross()
            paint.color = Color.WHITE
            paint.strokeWidth = 1.5f
            cross()
            paint.style = Paint.Style.FILL
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val action = event.actionMasked
            if ((action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP) &&
                dest.contains(event.x, event.y)) {
                px = ((event.x - dest.left) * frame.width / dest.width()).toInt().coerceIn(0, frame.width - 1)
                py = ((event.y - dest.top) * frame.height / dest.height()).toInt().coerceIn(0, frame.height - 1)
                publish()
                invalidate()
            }
            if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
            return true
        }
        override fun performClick(): Boolean { super.performClick(); return true }
    }

    companion object {
        private val resumed = Regex("""\b(topResumedActivity|mTopResumedActivity|mResumedActivity|ResumedActivity|Resumed)\s*[:=]""")
        private val component = Regex("""\b([\w.]+)/([.\w$]+)""")
        private val boundsPattern = Regex("""\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")

        internal fun parseResumedActivityOutput(stdout: String): ActivityRecordEntry? {
            var fallback: ActivityRecordEntry? = null
            for (line in stdout.lineSequence()) {
                val marker = resumed.find(line) ?: continue
                val match = component.find(line, marker.range.last + 1) ?: continue
                val (pkg, cls) = match.destructured
                val entry = ActivityRecordEntry(pkg, if (cls.startsWith('.')) pkg + cls else cls, System.currentTimeMillis())
                if (marker.value.contains("top", true)) return entry
                if (fallback == null) fallback = entry
            }
            return fallback
        }

        internal fun parseUiHierarchyNodes(xml: String): List<WidgetBox> {
            require(xml.length <= 4_000_000 && !xml.contains("<!DOCTYPE", true)) { "布局 XML 无效" }
            val boxes = mutableListOf<WidgetBox>()
            val reader = SAXParserFactory.newInstance().newSAXParser().xmlReader
            reader.entityResolver = org.xml.sax.EntityResolver { _, _ -> error("禁止外部实体") }
            reader.contentHandler = object : DefaultHandler() {
                private var depth = 0
                override fun startElement(uri: String?, localName: String?, qName: String, attrs: Attributes) {
                    require(++depth <= 256) { "布局层级过深" }
                    if (qName != "node") return
                    fun value(name: String) = attrs.getValue(name).orEmpty()
                    val bounds = value("bounds")
                    val match = boundsPattern.matchEntire(bounds) ?: return
                    val coords = match.groupValues.drop(1).map { it.toIntOrNull() ?: return }
                    if (coords[2] <= coords[0] || coords[3] <= coords[1]) return
                    val password = value("password").toBoolean()
                    val info = InspectedWidgetInfo(value("class"), value("resource-id"), if (password) "••••" else value("text"),
                        if (password) "" else value("content-desc"), bounds, value("clickable").toBoolean(), value("package"))
                    if (!MobileUseLogic.isHardDeniedPackage(info.packageName)) {
                        boxes += WidgetBox(info, coords[0], coords[1], coords[2], coords[3], depth)
                    }
                }
                override fun endElement(uri: String?, localName: String?, qName: String?) { depth-- }
            }
            reader.parse(InputSource(StringReader(xml)))
            return boxes
        }

        internal fun deepestWidgetAt(boxes: List<WidgetBox>, x: Int, y: Int): WidgetBox? =
            boxes.asReversed().asSequence().filter { x >= it.left && x < it.right && y >= it.top && y < it.bottom }
                .maxByOrNull { it.depth }
    }
}
