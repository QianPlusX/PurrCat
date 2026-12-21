package com.galiais.agent.engine.mobile

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * 吸收 Codex Skydive 屏幕引导浮层（Vector/Ink Annotations + AI Virtual Cursor + ClickPacing 原地确认环）：
 * - 默认完全穿透点击（FLAG_NOT_TOUCHABLE），绝不阻挡用户操作；
 * - 截屏前通过 `withHiddenForCapture` 临时隐身，避免自污染视觉观测；
 * - 仅在弹出 ClickPacing 原地倒计时确认卡片时启用局部可交互窗口，超时默认 fail-closed 取消。
 */
internal object SkydiveDrawingOverlay {

    data class ShapeSpec(
        val id: String,
        val kind: String, // box | rect | circle | line | arrow | polyline | ink | label | platter
        val x: Float = 0f,
        val y: Float = 0f,
        val width: Float = 0f,
        val height: Float = 0f,
        val x2: Float = 0f,
        val y2: Float = 0f,
        val radius: Float = 36f,
        val points: List<PointF> = emptyList(),
        val label: String = "",
        val color: Int = 0xFF38BDF8.toInt(),
        val strokeWidth: Float = 5f,
        val fillAlpha: Int = 34,
        val highlighter: Boolean = false,
        val expiresAtMs: Long = 0L,
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var canvasView: SkydiveCanvasView? = null
    private var confirmRoot: View? = null
    private var autoClearRunnable: Runnable? = null
    private var hiddenCount = 0

    private fun resolveOverlayHost(appContext: Context): Pair<Context, Int>? {
        val svc = GaliaisAccessibilityService.instance
        if (svc != null) return svc to WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        if (Settings.canDrawOverlays(appContext)) {
            return appContext to WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        return null
    }

    private fun ensureCanvas(appContext: Context): SkydiveCanvasView? {
        canvasView?.let { return it }
        val (hostCtx, winType) = resolveOverlayHost(appContext) ?: return null
        val manager = hostCtx.getSystemService(WindowManager::class.java) ?: return null
        val view = SkydiveCanvasView(hostCtx)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            winType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        return runCatching {
            manager.addView(view, lp)
            wm = manager
            canvasView = view
            view.visibility = if (hiddenCount > 0) View.INVISIBLE else View.VISIBLE
            view
        }.getOrNull()
    }

    fun parseColor(raw: String?, fallback: Int): Int {
        if (raw.isNullOrBlank()) return fallback
        val s = raw.trim().lowercase()
        return when (s) {
            "cyan", "sky", "guide" -> 0xFF38BDF8.toInt()
            "green", "act", "safe" -> 0xFF22C55E.toInt()
            "amber", "warn", "yellow" -> 0xFFF59E0B.toInt()
            "red", "danger", "block" -> 0xFFEF4444.toInt()
            "purple", "decision" -> 0xFFA855F7.toInt()
            else -> runCatching { Color.parseColor(raw.trim()) }.getOrDefault(fallback)
        }
    }

    fun parseShapes(arr: JSONArray?, defaultTtlMs: Long): List<ShapeSpec> {
        if (arr == null) return emptyList()
        val now = System.currentTimeMillis()
        val out = ArrayList<ShapeSpec>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val kind = o.optString("kind", o.optString("type", "box")).trim().lowercase()
            val ttl = o.optLong("ttlMs", defaultTtlMs).coerceIn(500L, 120_000L)
            val pts = ArrayList<PointF>()
            val ptsArr = o.optJSONArray("points")
            if (ptsArr != null) {
                for (j in 0 until ptsArr.length()) {
                    val p = ptsArr.optJSONObject(j)
                    if (p != null) {
                        pts += PointF(p.optDouble("x", 0.0).toFloat(), p.optDouble("y", 0.0).toFloat())
                    } else {
                        val pair = ptsArr.optJSONArray(j)
                        if (pair != null && pair.length() >= 2) {
                            pts += PointF(pair.optDouble(0, 0.0).toFloat(), pair.optDouble(1, 0.0).toFloat())
                        }
                    }
                }
            }
            val defaultColor = if (kind == "ink" && o.optBoolean("highlighter", false)) 0xFFFACC15.toInt() else 0xFF38BDF8.toInt()
            out += ShapeSpec(
                id = o.optString("id", "shape_${i}_${now}"),
                kind = kind,
                x = o.optDouble("x", o.optDouble("left", 0.0)).toFloat(),
                y = o.optDouble("y", o.optDouble("top", 0.0)).toFloat(),
                width = o.optDouble("width", o.optDouble("w", 0.0)).toFloat(),
                height = o.optDouble("height", o.optDouble("h", 0.0)).toFloat(),
                x2 = o.optDouble("x2", o.optDouble("endX", 0.0)).toFloat(),
                y2 = o.optDouble("y2", o.optDouble("endY", 0.0)).toFloat(),
                radius = o.optDouble("radius", o.optDouble("r", 38.0)).toFloat().coerceAtLeast(8f),
                points = pts,
                label = o.optString("label", o.optString("text", "")).trim().take(120),
                color = parseColor(o.optString("color", ""), defaultColor),
                strokeWidth = o.optDouble("strokeWidth", 5.0).toFloat().coerceIn(2f, 28f),
                fillAlpha = o.optInt("fillAlpha", if (o.optBoolean("highlighter", false)) 72 else 34).coerceIn(0, 220),
                highlighter = o.optBoolean("highlighter", false),
                expiresAtMs = now + ttl,
            )
        }
        return out
    }

    fun showAnnotations(
        appContext: Context,
        shapes: List<ShapeSpec>,
        replace: Boolean = true,
        bannerText: String = "",
        ttlMs: Long = 12_000L,
    ): Boolean {
        if (shapes.isEmpty() && bannerText.isBlank()) {
            clearAnnotations()
            return true
        }
        val clampedTtl = ttlMs.coerceIn(500L, 120_000L)
        mainHandler.post {
            val view = ensureCanvas(appContext) ?: return@post
            view.setAnnotations(shapes, replace, bannerText.trim().take(120))
            autoClearRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable { canvasView?.pruneExpired() }
            autoClearRunnable = r
            mainHandler.postDelayed(r, clampedTtl + 120L)
        }
        return resolveOverlayHost(appContext) != null
    }

    fun clearAnnotations() {
        mainHandler.post {
            autoClearRunnable?.let { mainHandler.removeCallbacks(it) }
            autoClearRunnable = null
            canvasView?.clearAnnotations()
            maybeDetachCanvasLocked()
        }
    }

    fun animateCursor(
        appContext: Context,
        x: Float,
        y: Float,
        pulse: Boolean = true,
        label: String = "",
        mode: String = "act",
        holdMs: Long = 1_600L,
    ): Boolean {
        val color = if (mode.equals("guide", ignoreCase = true)) 0xFF38BDF8.toInt() else 0xFF22C55E.toInt()
        mainHandler.post {
            val view = ensureCanvas(appContext) ?: return@post
            view.moveCursor(x, y, pulse, label.trim().take(48), color, holdMs.coerceIn(400L, 12_000L))
        }
        return resolveOverlayHost(appContext) != null
    }

    fun hideCursor() {
        mainHandler.post {
            canvasView?.hideCursor()
            maybeDetachCanvasLocked()
        }
    }

    suspend fun <T> withHiddenForCapture(block: suspend () -> T): T {
        withContext(Dispatchers.Main) {
            hiddenCount++
            canvasView?.visibility = View.INVISIBLE
            confirmRoot?.visibility = View.INVISIBLE
        }
        return try {
            block()
        } finally {
            withContext(Dispatchers.Main) {
                hiddenCount = (hiddenCount - 1).coerceAtLeast(0)
                if (hiddenCount == 0) {
                    canvasView?.visibility = View.VISIBLE
                    confirmRoot?.visibility = View.VISIBLE
                }
            }
        }
    }

    /**
     * 吸收 Codex Skydive `ClickPacing` 原地确认倒计时浮层：
     * 在目标操作坐标 `(x, y)` 附近弹出紧凑卡片与进度环，用户可点击「继续」/「取消」，超时默认取消（fail-closed）。
     */
    suspend fun confirmInPlace(
        appContext: Context,
        x: Int,
        y: Int,
        title: String,
        rationale: String,
        timeoutMs: Long = 12_000L,
        autoApproveOnTimeout: Boolean = false,
    ): JSONObject = withContext(Dispatchers.Main) {
        val host = resolveOverlayHost(appContext)
            ?: return@withContext JSONObject()
                .put("approved", false)
                .put("status", "overlay_unavailable")
                .put("reason", "无障碍浮层或悬浮窗权限不可用，已按 fail-closed 拦截")
        val (hostCtx, winType) = host
        val manager = hostCtx.getSystemService(WindowManager::class.java)
            ?: return@withContext JSONObject().put("approved", false).put("status", "window_manager_unavailable")

        dismissConfirmLocked()
        val clampedTimeout = timeoutMs.coerceIn(2_000L, 60_000L)
        val dm = hostCtx.resources.displayMetrics
        val dp = { v: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, dm).toInt() }

        // Highlight target ring on canvas while confirm card is active
        ensureCanvas(appContext)?.setAnnotations(
            listOf(
                ShapeSpec(
                    id = "click_pacing_target",
                    kind = "circle",
                    x = x.toFloat(),
                    y = y.toFloat(),
                    radius = dp(24f).toFloat(),
                    color = 0xFFF59E0B.toInt(),
                    strokeWidth = dp(3f).toFloat(),
                    fillAlpha = 52,
                    expiresAtMs = System.currentTimeMillis() + clampedTimeout + 500L,
                ),
            ),
            replace = false,
            banner = "",
        )

        suspendCancellableCoroutine { cont ->
            var settled = false
            var timerAnim: ValueAnimator? = null

            fun finish(approved: Boolean, status: String) {
                if (settled) return
                settled = true
                timerAnim?.cancel()
                dismissConfirmLocked()
                canvasView?.removeById("click_pacing_target")
                maybeDetachCanvasLocked()
                if (cont.isActive) {
                    cont.resume(
                        JSONObject()
                            .put("approved", approved)
                            .put("status", status)
                            .put("x", x)
                            .put("y", y)
                            .put("timeoutMs", clampedTimeout),
                    )
                }
            }

            val card = LinearLayout(hostCtx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14f), dp(11f), dp(14f), dp(11f))
                background = GradientDrawable().apply {
                    setColor(0xEE18181B.toInt())
                    cornerRadius = dp(16f).toFloat()
                    setStroke(dp(1.5f), 0xFFF59E0B.toInt())
                }
                elevation = dp(8f).toFloat()
            }

            val titleTv = TextView(hostCtx).apply {
                text = title.ifBlank { "Skydive 操作确认" }.take(64)
                setTextColor(0xFFFAFAFA.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val bodyTv = TextView(hostCtx).apply {
                text = rationale.ifBlank { "确认执行坐标 ($x, $y) 处的操作？" }.take(160)
                setTextColor(0xFFD4D4D8.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, dp(3f), 0, dp(8f))
            }
            val countdownTv = TextView(hostCtx).apply {
                setTextColor(0xFFFBBF24.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, 0, 0, dp(8f))
            }

            val btnRow = LinearLayout(hostCtx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
            }
            fun makeBtn(label: String, bg: Int, fg: Int, onClick: () -> Unit): TextView = TextView(hostCtx).apply {
                text = label
                setTextColor(fg)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(14f), dp(7f), dp(14f), dp(7f))
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = dp(10f).toFloat()
                }
                setOnClickListener { onClick() }
            }

            val cancelBtn = makeBtn("取消", 0xFF3F3F46.toInt(), 0xFFFAFAFA.toInt()) { finish(false, "cancelled") }
            val approveBtn = makeBtn("继续", 0xFF22C55E.toInt(), 0xFF052E16.toInt()) { finish(true, "approved") }
            val spacer = View(hostCtx).apply { layoutParams = LinearLayout.LayoutParams(dp(8f), 1) }
            btnRow.addView(cancelBtn)
            btnRow.addView(spacer)
            btnRow.addView(approveBtn)

            card.addView(titleTv)
            card.addView(bodyTv)
            card.addView(countdownTv)
            card.addView(btnRow)

            val cardW = dp(268f).coerceAtMost((dm.widthPixels * 0.84f).toInt())
            val targetX = (x - cardW / 2).coerceIn(dp(12f), (dm.widthPixels - cardW - dp(12f)).coerceAtLeast(dp(12f)))
            val above = y > dm.heightPixels / 2
            val targetY = if (above) (y - dp(170f)).coerceAtLeast(dp(48f)) else (y + dp(44f)).coerceAtMost((dm.heightPixels - dp(190f)).coerceAtLeast(dp(48f)))

            val lp = WindowManager.LayoutParams(
                cardW,
                WindowManager.LayoutParams.WRAP_CONTENT,
                winType,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                this.x = targetX
                this.y = targetY
            }

            val added = runCatching {
                manager.addView(card, lp)
                confirmRoot = card
                wm = manager
                true
            }.getOrDefault(false)

            if (!added) {
                finish(false, "overlay_add_failed")
                return@suspendCancellableCoroutine
            }

            timerAnim = ValueAnimator.ofInt(clampedTimeout.toInt(), 0).apply {
                duration = clampedTimeout
                addUpdateListener { a ->
                    val remSec = ((a.animatedValue as Int) + 999) / 1000
                    val suffix = if (autoApproveOnTimeout) "秒后自动继续" else "秒后默认取消"
                    countdownTv.text = "ClickPacing · $remSec $suffix"
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (!settled) {
                            finish(autoApproveOnTimeout, if (autoApproveOnTimeout) "timeout_approved" else "timeout_cancelled")
                        }
                    }
                })
                start()
            }

            cont.invokeOnCancellation {
                mainHandler.post { finish(false, "coroutined_cancelled") }
            }
        }
    }

    fun releaseAll() {
        mainHandler.post {
            autoClearRunnable?.let { mainHandler.removeCallbacks(it) }
            autoClearRunnable = null
            dismissConfirmLocked()
            canvasView?.let { v -> runCatching { wm?.removeViewImmediate(v) } }
            canvasView = null
        }
    }

    private fun dismissConfirmLocked() {
        confirmRoot?.let { v -> runCatching { wm?.removeViewImmediate(v) } }
        confirmRoot = null
    }

    private fun maybeDetachCanvasLocked() {
        val v = canvasView ?: return
        if (!v.hasActiveVisuals()) {
            runCatching { wm?.removeViewImmediate(v) }
            canvasView = null
        }
    }
}

private class SkydiveCanvasView(context: Context) : View(context) {
    private val shapes = ArrayList<SkydiveDrawingOverlay.ShapeSpec>()
    private var bannerText: String = ""
    private var cursorVisible = false
    private var cursorX = 0f
    private var cursorY = 0f
    private var cursorColor = 0xFF22C55E.toInt()
    private var cursorLabel = ""
    private var rippleRadius = 0f
    private var rippleAlpha = 0
    private var cursorAnim: AnimatorSet? = null
    private var hideCursorRunnable: Runnable? = null

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12.5f, context.resources.displayMetrics)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    fun hasActiveVisuals(): Boolean = shapes.isNotEmpty() || bannerText.isNotBlank() || cursorVisible

    fun setAnnotations(next: List<SkydiveDrawingOverlay.ShapeSpec>, replace: Boolean, banner: String) {
        if (replace) shapes.clear()
        shapes.addAll(next)
        if (replace || banner.isNotBlank()) bannerText = banner
        invalidate()
    }

    fun removeById(id: String) {
        if (shapes.removeAll { it.id == id }) invalidate()
    }

    fun pruneExpired() {
        val now = System.currentTimeMillis()
        shapes.removeAll { it.expiresAtMs in 1..now }
        if (shapes.isEmpty()) bannerText = ""
        invalidate()
    }

    fun clearAnnotations() {
        shapes.clear()
        bannerText = ""
        invalidate()
    }

    fun moveCursor(x: Float, y: Float, pulse: Boolean, label: String, color: Int, holdMs: Long) {
        val fromX = if (cursorVisible) cursorX else x
        val fromY = if (cursorVisible) cursorY else y
        cursorVisible = true
        cursorColor = color
        cursorLabel = label
        cursorAnim?.cancel()
        val animX = ValueAnimator.ofFloat(fromX, x).apply {
            duration = if (hypot((x - fromX).toDouble(), (y - fromY).toDouble()) < 8.0) 60L else 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { cursorX = it.animatedValue as Float; invalidate() }
        }
        val animY = ValueAnimator.ofFloat(fromY, y).apply {
            duration = animX.duration
            interpolator = DecelerateInterpolator()
            addUpdateListener { cursorY = it.animatedValue as Float; invalidate() }
        }
        val set = AnimatorSet()
        if (pulse) {
            val ripple = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 380L
                addUpdateListener {
                    val f = it.animatedValue as Float
                    rippleRadius = 14f + f * 48f
                    rippleAlpha = ((1f - f) * 190f).toInt()
                    invalidate()
                }
            }
            set.play(animX).with(animY)
            set.play(ripple).after(animX)
        } else {
            rippleAlpha = 0
            set.play(animX).with(animY)
        }
        cursorAnim = set
        set.start()
        hideCursorRunnable?.let { removeCallbacks(it) }
        val r = Runnable { hideCursor() }
        hideCursorRunnable = r
        postDelayed(r, holdMs)
    }

    fun hideCursor() {
        hideCursorRunnable?.let { removeCallbacks(it) }
        hideCursorRunnable = null
        cursorAnim?.cancel()
        cursorVisible = false
        rippleAlpha = 0
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val dp = resources.displayMetrics.density
        if (bannerText.isNotBlank()) {
            drawPill(canvas, width / 2f, dp * 44f, bannerText, 0xCC0F172A.toInt(), 0xFF38BDF8.toInt(), center = true)
        }
        for (s in shapes) drawShape(canvas, s, dp)
        if (cursorVisible) drawCursor(canvas, dp)
    }

    private fun drawShape(canvas: Canvas, s: SkydiveDrawingOverlay.ShapeSpec, dp: Float) {
        strokePaint.color = s.color
        strokePaint.strokeWidth = s.strokeWidth * (if (s.highlighter) 3.2f else 1f)
        strokePaint.alpha = if (s.highlighter) 96 else 240
        fillPaint.color = s.color
        fillPaint.alpha = s.fillAlpha

        when (s.kind) {
            "box", "rect" -> {
                val rect = RectF(s.x, s.y, s.x + s.width.coerceAtLeast(16f), s.y + s.height.coerceAtLeast(16f))
                if (s.fillAlpha > 0) canvas.drawRoundRect(rect, dp * 10f, dp * 10f, fillPaint)
                canvas.drawRoundRect(rect, dp * 10f, dp * 10f, strokePaint)
                if (s.label.isNotBlank()) drawPill(canvas, rect.left, (rect.top - dp * 28f).coerceAtLeast(dp * 12f), s.label, 0xDD0F172A.toInt(), s.color, center = false)
            }
            "circle", "ring" -> {
                if (s.fillAlpha > 0) canvas.drawCircle(s.x, s.y, s.radius, fillPaint)
                canvas.drawCircle(s.x, s.y, s.radius, strokePaint)
                if (s.label.isNotBlank()) drawPill(canvas, s.x, (s.y - s.radius - dp * 26f).coerceAtLeast(dp * 12f), s.label, 0xDD0F172A.toInt(), s.color, center = true)
            }
            "line", "arrow" -> {
                canvas.drawLine(s.x, s.y, s.x2, s.y2, strokePaint)
                if (s.kind == "arrow") {
                    val ang = atan2((s.y2 - s.y).toDouble(), (s.x2 - s.x).toDouble())
                    val head = dp * 14f
                    val a1 = ang - Math.PI / 6.0
                    val a2 = ang + Math.PI / 6.0
                    canvas.drawLine(s.x2, s.y2, (s.x2 - head * cos(a1)).toFloat(), (s.y2 - head * sin(a1)).toFloat(), strokePaint)
                    canvas.drawLine(s.x2, s.y2, (s.x2 - head * cos(a2)).toFloat(), (s.y2 - head * sin(a2)).toFloat(), strokePaint)
                }
                if (s.label.isNotBlank()) drawPill(canvas, (s.x + s.x2) / 2f, (s.y + s.y2) / 2f - dp * 20f, s.label, 0xDD0F172A.toInt(), s.color, center = true)
            }
            "polyline", "ink" -> if (s.points.size >= 2) {
                val path = Path().apply {
                    moveTo(s.points[0].x, s.points[0].y)
                    for (i in 1 until s.points.size) lineTo(s.points[i].x, s.points[i].y)
                }
                canvas.drawPath(path, strokePaint)
            }
            "label", "platter" -> {
                if (s.label.isNotBlank()) drawPill(canvas, s.x, s.y, s.label, 0xE6111827.toInt(), s.color, center = false)
            }
        }
    }

    private fun drawCursor(canvas: Canvas, dp: Float) {
        if (rippleAlpha > 0) {
            strokePaint.color = cursorColor
            strokePaint.strokeWidth = dp * 2.5f
            strokePaint.alpha = rippleAlpha
            canvas.drawCircle(cursorX, cursorY, rippleRadius, strokePaint)
        }
        val pointer = Path().apply {
            moveTo(cursorX, cursorY)
            lineTo(cursorX + dp * 2f, cursorY + dp * 22f)
            lineTo(cursorX + dp * 8f, cursorY + dp * 16f)
            lineTo(cursorX + dp * 16f, cursorY + dp * 15f)
            close()
        }
        fillPaint.color = cursorColor
        fillPaint.alpha = 245
        canvas.drawPath(pointer, fillPaint)
        strokePaint.color = Color.WHITE
        strokePaint.strokeWidth = dp * 1.8f
        strokePaint.alpha = 255
        canvas.drawPath(pointer, strokePaint)
        if (cursorLabel.isNotBlank()) {
            drawPill(canvas, cursorX + dp * 18f, cursorY + dp * 14f, cursorLabel, 0xE609090B.toInt(), cursorColor, center = false)
        }
    }

    private fun drawPill(canvas: Canvas, x: Float, y: Float, text: String, bg: Int, border: Int, center: Boolean) {
        val dp = resources.displayMetrics.density
        val padH = dp * 9f
        val padV = dp * 5f
        val tw = textPaint.measureText(text)
        val fm = textPaint.fontMetrics
        val th = fm.descent - fm.ascent
        val left = (if (center) x - (tw / 2f + padH) else x).coerceIn(dp * 6f, (width - tw - padH * 2 - dp * 6f).coerceAtLeast(dp * 6f))
        val top = y.coerceIn(dp * 6f, (height - th - padV * 2 - dp * 6f).coerceAtLeast(dp * 6f))
        val rect = RectF(left, top, left + tw + padH * 2, top + th + padV * 2)
        labelBgPaint.color = bg
        canvas.drawRoundRect(rect, dp * 8f, dp * 8f, labelBgPaint)
        strokePaint.color = border
        strokePaint.strokeWidth = dp * 1.2f
        strokePaint.alpha = 230
        canvas.drawRoundRect(rect, dp * 8f, dp * 8f, strokePaint)
        canvas.drawText(text, left + padH, top + padV - fm.ascent, textPaint)
    }
}
