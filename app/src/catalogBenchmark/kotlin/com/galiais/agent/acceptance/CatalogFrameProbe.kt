package com.galiais.agent.acceptance

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.Trace
import android.view.FrameMetrics
import android.view.MotionEvent
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import com.galiais.agent.engine.ThemeConfig
import com.galiais.agent.ui.GaliaisTheme
import com.galiais.agent.ui.SolComponentGallery
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/** Platform-only entry point for the isolated app. No test library crosses the R8 boundary. */
class CatalogFrameRunner : Instrumentation() {
    private var reducedMotion = true

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        reducedMotion = arguments?.getString("reducedMotion") != "false"
        start()
    }

    override fun callApplicationOnCreate(app: Application) = Unit

    override fun onStart() {
        val result = Bundle()
        try {
            check(targetContext.packageName == "com.galiais.agent.acceptance")
            val dir = File(checkNotNull(targetContext.getExternalFilesDir(null)), "device-acceptance")
            check(dir.isDirectory || dir.mkdirs()) { "Cannot create benchmark directory" }
            CatalogFrameProbe(this) { name, data -> File(dir, name).writeBytes(data) }.run(reducedMotion)
            result.putString("status", "catalog-scroll-passed")
            finish(Activity.RESULT_OK, result)
        } catch (e: Throwable) {
            result.putString("error", e.stackTraceToString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}

class CatalogFrameProbe(
    private val instrumentation: Instrumentation,
    private val save: (String, ByteArray) -> Unit,
) {
    private fun drag(x: Float, start: Float, end: Float) {
        val down = SystemClock.uptimeMillis()
        for (i in 0..28) {
            val action = when (i) {
                0 -> MotionEvent.ACTION_DOWN
                28 -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val y = start + (end - start) * (i / 28f)
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
            SystemClock.sleep(15)
        }
    }

    fun run(reducedMotion: Boolean) {
        // Choreographer drives the real window without a Compose test clock.
        val intent = Intent(instrumentation.targetContext, ChatAcceptanceActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        instrumentation.requireMainImeIdle()
        val activity = instrumentation.startActivitySync(intent) as ChatAcceptanceActivity
        try {
            val ready = CountDownLatch(1)
            val firstLayoutNs = AtomicLong()
            val scrolled = AtomicInteger()
            val observer = object : NestedScrollConnection {
                override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                    scrolled.addAndGet(abs(consumed.y).toInt())
                    return Offset.Zero
                }
            }
            var x = 0f
            var high = 0f
            var low = 0f
            var hz = 0f
            instrumentation.runOnMainSync {
                hz = activity.window.decorView.display.refreshRate
                val startNs = System.nanoTime()
                activity.setContent {
                    Box(Modifier.fillMaxSize().nestedScroll(observer).onGloballyPositioned {
                        val rect = it.boundsInWindow()
                        x = rect.center.x
                        high = rect.height * 0.46f
                        low = rect.height * 0.86f
                        firstLayoutNs.compareAndSet(0L, System.nanoTime() - startNs)
                        ready.countDown()
                    }) {
                        GaliaisTheme(dark = false, reducedMotion = reducedMotion) { SolComponentGallery(ThemeConfig(), {}) }
                    }
                }
            }
            check(ready.await(10, TimeUnit.SECONDS)) { "Catalog did not lay out" }
            SystemClock.sleep(400)
            drag(x, low, high)
            drag(x, high, low)
            SystemClock.sleep(350)
            scrolled.set(0)
            val start = SystemClock.elapsedRealtimeNanos()
            val frames = measure(activity, hz, x, high, low)
            val elapsed = SystemClock.elapsedRealtimeNanos() - start
            val header = "firstLayoutNs\tscrollNs\tconsumedPx\tswipePx\treducedMotion\n"
            val row = "${firstLayoutNs.get()}\t$elapsed\t${scrolled.get()}\t${low - high}\t$reducedMotion\n"
            check(scrolled.get() > (low - high) * 3) { "The catalog must actually scroll" }
            save("catalog-frames.tsv", frames)
            save("catalog-run.tsv", (header + row).toByteArray())
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
        }
    }

    private fun measure(activity: Activity, hz: Float, x: Float, high: Float, low: Float): ByteArray {
        val thread = HandlerThread("catalog-frames").apply { start() }
        val handler = Handler(thread.looper)
        val rows = linkedMapOf<Long, String>()
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, lost ->
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            val deadline = if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.DEADLINE) else -1L
            val vsync = metrics.getMetric(FrameMetrics.INTENDED_VSYNC_TIMESTAMP)
            // Some display drivers send the same vsync twice with a revised deadline.
            if (duration > 0 && vsync > 0 && vsync !in rows) {
                val gpu = if (Build.VERSION.SDK_INT >= 31) metrics.getMetric(FrameMetrics.GPU_DURATION) else -1L
                val vsyncDelay = metrics.getMetric(FrameMetrics.VSYNC_TIMESTAMP) - vsync
                rows[vsync] = "$vsync\t$duration\t$deadline\t$hz\t$lost\t$vsyncDelay" +
                    "\t${metrics.getMetric(FrameMetrics.UNKNOWN_DELAY_DURATION)}" +
                    "\t${metrics.getMetric(FrameMetrics.INPUT_HANDLING_DURATION)}" +
                    "\t${metrics.getMetric(FrameMetrics.ANIMATION_DURATION)}" +
                    "\t${metrics.getMetric(FrameMetrics.LAYOUT_MEASURE_DURATION)}" +
                    "\t${metrics.getMetric(FrameMetrics.DRAW_DURATION)}" +
                    "\t${metrics.getMetric(FrameMetrics.SYNC_DURATION)}" +
                    "\t${metrics.getMetric(FrameMetrics.COMMAND_ISSUE_DURATION)}" +
                    "\t${metrics.getMetric(FrameMetrics.SWAP_BUFFERS_DURATION)}\t$gpu"
            }
        }
        try {
            instrumentation.runOnMainSync { activity.window.addOnFrameMetricsAvailableListener(listener, handler) }
            Trace.beginSection("Galiais.catalog.scroll")
            try {
                repeat(3) { drag(x, low, high) }
                repeat(3) { drag(x, high, low) }
                SystemClock.sleep(350)
            } finally {
                Trace.endSection()
                instrumentation.runOnMainSync { activity.window.removeOnFrameMetricsAvailableListener(listener) }
            }
            val drained = CountDownLatch(1)
            handler.post { drained.countDown() }
            check(drained.await(3, TimeUnit.SECONDS)) { "Frame metrics did not drain" }
            check(rows.size > 30) { "Insufficient frames: ${rows.size}" }
            val header = "intendedVsyncNs\ttotalNs\tdeadlineNs\tstartHz\tlostReports" +
                "\tvsyncDelayNs\tunknownNs\tinputNs\tanimationNs\tlayoutNs\tdrawNs\tsyncNs\tcommandNs\tswapNs\tgpuNs\n"
            return (header + rows.values.joinToString("\n", postfix = "\n")).toByteArray()
        } finally {
            thread.quitSafely()
        }
    }
}
