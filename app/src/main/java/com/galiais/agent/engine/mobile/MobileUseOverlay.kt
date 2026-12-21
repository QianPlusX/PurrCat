package com.galiais.agent.engine.mobile

import com.galiais.agent.BuildConfig.APP_NAME
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import com.galiais.agent.MainActivity
import com.galiais.agent.statusIcon
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/** The accessibility service also releases its own window on unbind. */
internal class MobileStopOverlay {
    var button: MobileStopButton? = null
        private set

    private val close = Runnable { hide() }
    private val palette = MobileStopPalette()

    fun show(context: Context, type: Int, label: String, mode: MobileStopMode, stop: () -> Unit) {
        runCatching {
            val view = button ?: MobileStopButton(context, type, palette, stop).also { button = it }
            view.removeCallbacks(close)
            view.onTouchFinished = null
            view.show(label, mode)
        }.onFailure { hide() }
    }

    // A short command can finish between finger down and up. Do not drop the user's drag or stop.
    fun finish() {
        val view = button ?: return
        if (!view.handlingTouch) return hide()
        view.onTouchFinished = { view.post(close) }
        view.postDelayed(close, 5_000L)
    }

    fun hide() {
        button?.removeCallbacks(close)
        button?.dismiss()
        button = null
    }
}

internal class MobileUseGuardUi(
    private val app: Application,
    private val onEmergencyStop: () -> Unit,
) {
    // Match Dispatchers.Main's asynchronous queue so a gesture cannot overtake a pending show.
    private val mainHandler = Handler.createAsync(Looper.getMainLooper())
    private val appOverlay = MobileStopOverlay()
    private var activeOverlay: MobileStopOverlay? = null
    private var channelReady = false
    private val uiGeneration = AtomicLong(0L)

    private fun ensureChannel() {
        if (channelReady) return
        channelReady = true
        runCatching {
            val nm = app.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "手机操控状态", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "操控手机时提供实时状态与紧急停止入口"
                },
            )
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_APPROVAL_ID, "手机操作确认", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "敏感或高危操作需要确认时发送提醒"
                },
            )
        }
    }

    fun showActive(actionLabel: String, showPill: Boolean, mode: MobileStopMode = MobileStopMode.CURRENT) {
        val gen = uiGeneration.incrementAndGet()
        mainHandler.post {
            if (uiGeneration.get() != gen) return@post
            val service = GaliaisAccessibilityService.instance
            val overlay = when {
                !showPill -> null
                service != null -> service.stopOverlay
                Settings.canDrawOverlays(app) -> appOverlay
                else -> null
            }
            if (overlay !== activeOverlay) activeOverlay?.hide()
            activeOverlay = overlay
            if (overlay != null) {
                val type = if (service != null) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                    else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                overlay.show(service ?: overlayWindowContext(), type, actionLabel, mode, onEmergencyStop)
            }
        }
        postGuardNotification(actionLabel, stopped = false, isApproval = mode == MobileStopMode.APPROVAL)
    }

    suspend fun avoidGesture(vararg paths: IntArray) = withContext(Dispatchers.Main) {
        activeOverlay?.button?.avoid(paths.asList())
    }

    fun hideButton() {
        val gen = uiGeneration.incrementAndGet()
        mainHandler.post {
            if (uiGeneration.get() != gen) return@post
            activeOverlay?.hide()
            activeOverlay = null
        }
    }

    fun showStoppedNotice() {
        hideButton()
        postGuardNotification("可在手机操控设置中恢复", stopped = true, isApproval = false)
    }

    fun hideAll(finishTouch: Boolean = false) {
        val gen = uiGeneration.incrementAndGet()
        if (finishTouch) {
            mainHandler.post {
                if (uiGeneration.get() != gen) return@post
                activeOverlay?.finish()
            }
        } else {
            mainHandler.post {
                if (uiGeneration.get() != gen) return@post
                activeOverlay?.hide()
                activeOverlay = null
            }
        }
        runCatching { app.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
    }

    private fun postGuardNotification(label: String, stopped: Boolean, isApproval: Boolean) {
        ensureChannel()
        runCatching {
            val openIntent = PendingIntent.getActivity(
                app,
                401,
                Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val channel = if (isApproval && !stopped) CHANNEL_APPROVAL_ID else CHANNEL_ID
            val priority = if (isApproval && !stopped) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW
            val builder = NotificationCompat.Builder(app, channel)
                .setSmallIcon(app.statusIcon())
                .setContentTitle(
                    when {
                        stopped -> "$APP_NAME 已停止手机操控"
                        isApproval -> "$APP_NAME 请求操作确认"
                        else -> "$APP_NAME 正在操控手机"
                    },
                )
                .setContentText(label)
                .setContentIntent(openIntent)
                .setOnlyAlertOnce(!isApproval)
                .setOngoing(!stopped)
                .setAutoCancel(stopped)
                .setPriority(priority)
            if (!stopped) {
                val stopPi = PendingIntent.getBroadcast(
                    app,
                    402,
                    Intent(app, MobileUseStopReceiver::class.java).setAction(MobileUseStopReceiver.ACTION_EMERGENCY_STOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                builder.addAction(0, "紧急停止", stopPi)
            }
            app.getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, builder.build())
        }
    }

    private fun overlayWindowContext(): android.content.Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val dm = app.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(Display.DEFAULT_DISPLAY)
            if (display != null) {
                return runCatching {
                    app.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
                }.getOrDefault(app)
            }
        }
        return app
    }

    companion object {
        private const val CHANNEL_ID = "mobile-use-guard"
        private const val CHANNEL_APPROVAL_ID = "mobile-use-approval"
        private const val NOTIFICATION_ID = 41
    }
}
