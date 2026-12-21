package com.galiais.agent.engine.mobile

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import androidx.compose.ui.graphics.toArgb
import com.galiais.agent.R
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.ui.GaliaisColors
import com.galiais.agent.ui.galiaisColors
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.roundToInt

internal enum class MobileStopMode(val icon: Int) {
    CURRENT(R.drawable.sol_yarn_ic_smartphone),
    SECONDARY(R.drawable.sol_yarn_ic_monitor),
    APPROVAL(R.drawable.sol_yarn_ic_clock),
}

/** One palette per overlay, reused across short commands without retaining the window context. */
internal class MobileStopPalette {
    private var lastTheme: ThemeConfig? = null
    private var cached: GaliaisColors? = null

    fun resolve(context: Context): GaliaisColors {
        val theme = (context.applicationContext as? GaliaisApplication)?.settings?.state?.value?.theme ?: ThemeConfig.DEFAULT
        val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val dark = theme.mode == "dark" || (theme.mode == "system" && night == Configuration.UI_MODE_NIGHT_YES)
        cached?.takeIf { lastTheme == theme && it.dark == dark }?.let { return it }
        return galiaisColors(theme, dark).also { lastTheme = theme; cached = it }
    }
}

/** A single, tightly bounded touch target, shared by both overlay window types. Main thread only. */
internal class MobileStopButton(
    context: Context,
    type: Int,
    private val palette: MobileStopPalette,
    private val onStop: () -> Unit,
) : View(context) {
    private val wm = context.getSystemService(WindowManager::class.java)
    private val prefs = context.getSharedPreferences("mobile-stop-position", Context.MODE_PRIVATE)
    private var anchor = MobileStopAnchor(prefs.getBoolean("right", true), prefs.getFloat("fraction", .32f))
    private var area = safeArea()
    private var position = area.dock(anchor)
    private var paths = emptyList<IntArray>()
    private val window = WindowManager.LayoutParams(
        area.width, area.height, type,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        x = position.x
        y = position.y
        softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNCHANGED or
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        if (Build.VERSION.SDK_INT >= 30) {
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }
    private var mode = MobileStopMode.CURRENT
    private var icon = checkNotNull(context.getDrawable(mode.icon)).mutate()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var down = position
    private var downX = 0f
    private var downY = 0f
    private var tracking = false
    var onTouchFinished: (() -> Unit)? = null
    val handlingTouch: Boolean get() = tracking
    private var dragging = false
    private var snap: ValueAnimator? = null

    private var colors: GaliaisColors? = null
    private var stopColor = 0
    private var stopGlyph = 0

    private fun refreshArtwork() {
        val next = palette.resolve(context)
        if (colors !== next) {
            colors = next
            val density = resources.displayMetrics.density
            val surface = GradientDrawable().apply {
                setColor(next.surfaceElevated.toArgb())
                cornerRadius = 22 * density
                setStroke(density.roundToInt().coerceAtLeast(1), next.borderStrong.toArgb())
            }
            val ripple = next.ink.copy(alpha = 0.16f).toArgb()
            background = RippleDrawable(ColorStateList.valueOf(ripple), surface, null)
            stopColor = next.danger.toArgb()
            stopGlyph = next.onDanger.toArgb()
        }
        icon.setTint(when (mode) {
            MobileStopMode.APPROVAL -> next.warning
            MobileStopMode.SECONDARY -> next.accent
            MobileStopMode.CURRENT -> next.ink
        }.toArgb())
        invalidate()
    }

    init {
        elevation = 3 * resources.displayMetrics.density
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        setOnClickListener { onStop() }
    }

    override fun getAccessibilityClassName(): CharSequence = Button::class.java.name

    fun show(label: String, state: MobileStopMode) {
        paths = emptyList()
        contentDescription = "紧急停止手机操控，$label"
        if (Build.VERSION.SDK_INT >= 30) stateDescription = when (state) {
            MobileStopMode.CURRENT -> "当前屏幕"
            MobileStopMode.SECONDARY -> "独立副屏"
            MobileStopMode.APPROVAL -> "等待确认"
        }
        if (mode != state) {
            mode = state
            icon = checkNotNull(context.getDrawable(mode.icon)).mutate()
        }
        refreshArtwork()
        if (parent == null) wm.addView(this, window)
        else if (!tracking) settle()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val save = canvas.save()
        canvas.scale(width / 64f, height / 44f)
        icon.setBounds(8, 12, 28, 32)
        icon.draw(canvas)
        paint.color = stopColor
        canvas.drawCircle(44f, 22f, 14f, paint)
        paint.color = stopGlyph
        canvas.drawRoundRect(38.5f, 16.5f, 49.5f, 27.5f, 2.6f, 2.6f, paint)
        canvas.restoreToCount(save)
    }

    @Suppress("DEPRECATION")
    private fun safeArea(): MobileStopArea {
        val dm = resources.displayMetrics
        if (Build.VERSION.SDK_INT >= 30) {
            val metrics = runCatching { wm.currentWindowMetrics }.getOrNull()
                ?: return MobileStopArea(dm.widthPixels, dm.heightPixels, dm.density)
            val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            val ime = metrics.windowInsets.getInsets(WindowInsets.Type.ime())
            return MobileStopArea(metrics.bounds.width(), metrics.bounds.height(), dm.density,
                bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
        }
        val insets = rootWindowInsets
        return MobileStopArea(dm.widthPixels, dm.heightPixels, dm.density,
            insets?.stableInsetLeft ?: 0, insets?.stableInsetTop ?: 0,
            insets?.stableInsetRight ?: 0, insets?.systemWindowInsetBottom ?: 0)
    }

    private val refreshBounds = Runnable {
        if (isAttachedToWindow && !tracking) {
            area = safeArea()
            snap?.cancel()
            move(area.clearPosition(anchor, paths) ?: area.dock(anchor))
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshArtwork()
        removeCallbacks(refreshBounds)
        post(refreshBounds)
    }

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        removeCallbacks(refreshBounds)
        post(refreshBounds)
        return super.onApplyWindowInsets(insets)
    }

    private fun move(target: MobileStopPoint) {
        if (position == target && window.width == area.width && window.height == area.height) return
        position = target
        window.x = target.x
        window.y = target.y
        window.width = area.width
        window.height = area.height
        if (parent != null) runCatching { wm.updateViewLayout(this, window) }.onFailure { dismiss() }
    }

    /** A layout request alone does not move Android's input window. Check the actual frame before injection. */
    suspend fun avoid(gestures: List<IntArray>) {
        paths = gestures
        val target = checkNotNull(area.clearPosition(anchor, paths)) { "急停按钮无法避开手势，请调整操作位置" }
        snap?.cancel()
        move(target)
        val location = IntArray(2)
        fun clear(): Boolean {
            if (parent == null) return true
            if (!isLaidOut) return false
            getLocationOnScreen(location)
            val actual = MobileStopPoint(location[0], location[1])
            return paths.none { area.blocks(actual, it) }
        }
        if (!clear()) {
            check(withTimeoutOrNull(400L) {
                while (!clear()) awaitFrame()
                true
            } == true) { "急停按钮尚未移开，请重试" }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                snap?.cancel()
                down = position
                downX = event.rawX
                downY = event.rawY
                tracking = true
                dragging = false
                drawableHotspotChanged(event.x, event.y)
                isPressed = true
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> if (tracking) {
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                if (dx * dx + dy * dy > slop * slop) dragging = true
                if (dragging) {
                    isPressed = false
                    val p = area.clamp(MobileStopPoint(down.x + dx.roundToInt(), down.y + dy.roundToInt()))
                    if (paths.none { area.blocks(p, it) }) move(p)
                }
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    tracking = false
                    isPressed = false
                    if (dragging) {
                        anchor = area.anchor(position)
                        prefs.edit().putBoolean("right", anchor.right).putFloat("fraction", anchor.fraction).apply()
                        settle()
                    } else {
                        performClick()
                    }
                    onTouchFinished?.invoke()
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> {
                tracking = false
                isPressed = false
                settle()
                onTouchFinished?.invoke()
            }
        }
        return true
    }

    private fun settle() {
        val target = area.clearPosition(anchor, paths) ?: return
        if (position == target) return
        if (paths.isNotEmpty() || !ValueAnimator.areAnimatorsEnabled()) return move(target)
        val from = position
        snap?.cancel()
        snap = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 160
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedFraction
                move(MobileStopPoint(from.x + ((target.x - from.x) * t).roundToInt(),
                    from.y + ((target.y - from.y) * t).roundToInt()))
            }
            start()
        }
    }

    fun dismiss() {
        onTouchFinished = null
        snap?.cancel()
        removeCallbacks(refreshBounds)
        if (parent != null) runCatching { wm.removeViewImmediate(this) }
    }

    override fun onDetachedFromWindow() {
        snap?.cancel()
        removeCallbacks(refreshBounds)
        super.onDetachedFromWindow()
    }
}
