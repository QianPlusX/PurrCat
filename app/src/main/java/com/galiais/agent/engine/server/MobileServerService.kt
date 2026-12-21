package com.galiais.agent.engine.server

import com.galiais.agent.BuildConfig.APP_NAME
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.R
import com.galiais.agent.usesYarnIcons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class MobileServerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val commands = Channel<Pair<Int, Intent?>>(Channel.UNLIMITED)
    private val coordinator by lazy { MobileServerCoordinator.get(application as GaliaisApplication) }
    private val prefs by lazy { getSharedPreferences("mobile-server-service", Context.MODE_PRIVATE) }
    private val notifications get() = getSystemService(NotificationManager::class.java)
    private var ball: TextView? = null
    private var foreground = false

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onCreate() {
        super.onCreate()
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "移动服务器", NotificationManager.IMPORTANCE_LOW))
        scope.launch {
            for ((id, intent) in commands) {
                withContext(Dispatchers.IO) {
                    runCatching { execute(intent) }.onFailure { Log.e("MobileServer", "服务器操作失败", it) }
                }
                if (coordinator.mcpServer.port == 0 && coordinator.webServer.port == 0) stopSelfResult(id)
            }
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foreground) {
            val note = notification("正在启动移动服务器")
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTIFICATION, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            else startForeground(NOTIFICATION, note)
            foreground = true
            scope.launch {
                val artwork = (application as GaliaisApplication).settings.state
                    .map { it.theme.illustrationStyle }.distinctUntilChanged()
                combine(coordinator.snapshot, artwork) { state, _ -> state }.collect { render(it) }
            }
        }
        commands.trySend(startId to intent)
        return START_STICKY
    }
    private fun execute(intent: Intent?) {
        val action = intent?.action
        val port = intent?.getIntExtra("port", prefs.getInt("webPort", 18766)) ?: prefs.getInt("webPort", 18766)
        val lan = intent?.getBooleanExtra("bindLan", prefs.getBoolean("webLan", true)) ?: prefs.getBoolean("webLan", true)
        val servers = coordinator
        when (action) {
            START_MCP -> servers.runMcp()
            START_WEB -> servers.runWeb(port, lan)
            STOP_MCP -> servers.mcpServer.stop()
            STOP_WEB -> servers.webServer.stop()
            STOP_ALL -> servers.shutdown()
            null -> {
                if (prefs.getBoolean("mcp", intent != null)) servers.runMcp()
                if (prefs.getBoolean("web", false)) servers.runWeb(port, lan)
            }
        }
        prefs.edit().putBoolean("mcp", servers.mcpServer.port > 0).putBoolean("web", servers.webServer.port > 0)
            .putInt("webPort", port).putBoolean("webLan", lan).apply()
    }

    private fun notification(text: String): Notification {
        val stop = PendingIntent.getService(this, 0, Intent(this, MobileServerService::class.java).setAction(STOP_ALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val openApp = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }?.let { launchIntent ->
            PendingIntent.getActivity(this, 1, launchIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val icon = if (usesYarnIcons) R.drawable.sol_yarn_notif_runtime else android.R.drawable.stat_notify_sync
        return Notification.Builder(this, CHANNEL).setSmallIcon(icon)
            .setContentTitle("$APP_NAME 移动服务器").setContentText(text).setOngoing(true)
            .setOnlyAlertOnce(true).setShowWhen(false)
            .apply { if (openApp != null) setContentIntent(openApp) }
            .addAction(Notification.Action.Builder(null, "停止服务", stop).build()).build()
    }
    private fun render(state: MobileServerSnapshot) {
        val active = listOfNotNull(
            if (state.mcpRunning) "MCP · ${state.mcpPort}" else null,
            if (state.webRunning) "Web · ${state.webPort} · ${state.devices.size} 台设备${if (state.quickTransfers.isNotEmpty()) " · ${state.quickTransfers.size} 分享" else ""}" else null,
        )
        notifications.notify(NOTIFICATION, notification(active.joinToString("    ").ifEmpty { "准备中" }))
        if (active.isNotEmpty() && state.keepAliveBall && Settings.canDrawOverlays(this)) showBall() else hideBall()
    }
    private fun showBall() {
        val yarn = usesYarnIcons
        fun TextView.applyArtwork() {
            if (tag == yarn) return
            tag = yarn
            text = if (yarn) "" else APP_NAME.take(1)
            if (yarn) {
                setBackgroundResource(R.mipmap.sol_yarn_shortcut)
            } else {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xdd265168.toInt()) }
            }
        }
        ball?.let { it.applyArtwork(); return }
        val wm = getSystemService(WindowManager::class.java)
        val size = (42 * resources.displayMetrics.density).roundToInt()
        val params = WindowManager.LayoutParams(size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; y = size }
        val view = TextView(this).apply {
            applyArtwork()
            contentDescription = "$APP_NAME 移动服务器运行中"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
        }
        var dx = 0f
        var dy = 0f
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dx = event.rawX - params.x; dy = event.rawY - params.y; true }
                MotionEvent.ACTION_MOVE -> {
                    params.x = (event.rawX - dx).roundToInt()
                    params.y = (event.rawY - dy).roundToInt()
                    wm.updateViewLayout(v, params)
                    true
                }
                MotionEvent.ACTION_UP -> { v.performClick(); true }
                else -> false
            }
        }
        runCatching { wm.addView(view, params); ball = view }
    }
    private fun hideBall() {
        ball?.let { view -> runCatching { getSystemService(WindowManager::class.java).removeView(view) } }
        ball = null
    }
    override fun onDestroy() {
        scope.cancel()
        commands.close()
        coordinator.shutdown()
        hideBall()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    companion object {
        private const val CHANNEL = "mobile-servers"
        private const val NOTIFICATION = 18765
        const val START_MCP = "com.galiais.agent.server.START_MCP"
        const val START_WEB = "com.galiais.agent.server.START_WEB"
        const val STOP_MCP = "com.galiais.agent.server.STOP_MCP"
        const val STOP_WEB = "com.galiais.agent.server.STOP_WEB"
        const val STOP_ALL = "com.galiais.agent.server.STOP_ALL"
    }
}
