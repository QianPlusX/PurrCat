package com.galiais.agent

import com.galiais.agent.engine.PREVIOUS_NAMESPACE
import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.lifecycleScope
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisApp
import com.galiais.agent.ui.GaliaisTheme
import com.galiais.agent.ui.SmartRefreshRateController
import com.galiais.agent.ui.configureAdaptiveRefreshRateWindow
import com.galiais.agent.ui.smartAdaptiveFrameRate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun resolveHeartbeatFrameWaitMs(isInteractive: Boolean): Long =
    if (isInteractive) 6_000L else 1_200L

class MainActivity : ComponentActivity() {
    private val requestNotificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** 首帧渲染完成后原子写入启动健康心跳，并在更新校验模式下继续观测运行环境与引擎就绪状态。 */
    private suspend fun writeSelfUpdateHealthHeartbeat(
        app: GaliaisApplication,
        explicitTxId: String? = null,
        renderedFrame: Boolean = true,
        verifyRuntime: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        val txId = explicitTxId ?: intent?.getStringExtra("galiaisUpdateTx") ?: intent?.getStringExtra("${PREVIOUS_NAMESPACE}UpdateTx")
        val interactive = runCatching {
            getSystemService(PowerManager::class.java)?.isInteractive == true
        }.getOrDefault(true)
        val mode = app.settings.state.value.effectiveRuntimeMode
        val installed = runCatching {
            val linux = LinuxRuntime(this@MainActivity, mode)
            linux.ready && linux.vmProvisioned
        }.getOrDefault(false)
        app.mobileUse.observePostUpdateHealth(
            txId = txId,
            renderedFrame = renderedFrame,
            interactive = interactive,
            verifyRuntime = verifyRuntime,
            runtimeInstalled = installed,
        )
    }

    private var shareDelivery = SystemShareDelivery()

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("shareDeliveryHandled", shareDelivery.handled)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        configureAdaptiveRefreshRateWindow(window)
        SmartRefreshRateController.setWindowFocused(hasWindowFocus())
        val app = application as GaliaisApplication
        shareDelivery = SystemShareDelivery(savedInstanceState?.getBoolean("shareDeliveryHandled") == true)
        handleIncomingShareIntent(app, intent)
        // 已安装环境：每次打开应用按设置自动启动；更新验证拉起时强制启动运行环境以验证新组件可用性。
        val verifyRuntimeOnLaunch = intent?.getBooleanExtra("galiaisVerifyRuntime", false) == true
        if (savedInstanceState == null) app.runtime.requestAutoStart(forceForUpdateVerify = verifyRuntimeOnLaunch)
        setContent {
            val settings by app.settings.state.collectAsState()
            val runtimeSnap by app.runtime.snapshot.collectAsState()
            LaunchedEffect(runtimeSnap.busy, runtimeSnap.ready) {
                if ((runtimeSnap.busy || runtimeSnap.ready) &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
            val theme = settings.theme
            val dark = when (theme.mode) {
                "dark" -> true
                "light" -> false
                else -> isSystemInDarkTheme()
            }
            LaunchedEffect(dark) {
                val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            GaliaisTheme(config = theme, dark = dark) {
                // 实时同步原生 Window 底色为当前主题画布色，彻底杜绝转场与切换主题时闪白。
                val canvasArgb = G.canvas.toArgb()
                LaunchedEffect(canvasArgb) {
                    window.setBackgroundDrawable(ColorDrawable(canvasArgb))
                    window.decorView.setBackgroundColor(canvasArgb)
                }
                Box(Modifier.fillMaxSize().smartAdaptiveFrameRate()) {
                    GaliaisApp(app)
                }
                LaunchedEffect(Unit) {
                    val interactive = runCatching {
                        getSystemService(PowerManager::class.java)?.isInteractive == true
                    }.getOrDefault(true)
                    val frameRendered = withTimeoutOrNull(resolveHeartbeatFrameWaitMs(interactive)) {
                        withFrameNanos { }
                        true
                    } == true
                    // 首帧渲染（或息屏完成初始组合）后立即写入阶段一心跳，并异步继续验证运行环境就绪状态。
                    writeSelfUpdateHealthHeartbeat(app, renderedFrame = frameRendered, verifyRuntime = verifyRuntimeOnLaunch)
                    if (!frameRendered) {
                        launch {
                            withFrameNanos { }
                            writeSelfUpdateHealthHeartbeat(app, renderedFrame = true, verifyRuntime = verifyRuntimeOnLaunch)
                        }
                    }
                    runCatching {
                        com.galiais.agent.ui.ChatTimelinePrepCache.warmColdUiEngines(this@MainActivity)
                    }
                    app.mobileUse.checkRecentWatchdogOutcomeOnce()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 锁屏解锁或从后台切回前台时，立即唤醒因后台 EPERM 网络受限而等待重连的会话
        (application as GaliaisApplication).conversations.hub.notifyNetworkRecovered()
        SmartRefreshRateController.boostInteractive()
    }

    override fun onPause() {
        SmartRefreshRateController.onActivityPaused()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        SmartRefreshRateController.setWindowFocused(hasFocus)
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev != null) {
            SmartRefreshRateController.onDispatchTouchEvent(ev.actionMasked)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        shareDelivery = SystemShareDelivery()
        setIntent(intent)
        handleIncomingShareIntent(application as GaliaisApplication, intent)
        val updateTx = (intent.getStringExtra("galiaisUpdateTx") ?: intent.getStringExtra("${PREVIOUS_NAMESPACE}UpdateTx"))?.takeIf { it.isNotBlank() }
        val verifyRt = intent.getBooleanExtra("galiaisVerifyRuntime", false)
        if (updateTx != null) {
            val app = application as GaliaisApplication
            if (verifyRt) app.runtime.requestAutoStart(forceForUpdateVerify = true)
            lifecycleScope.launch { writeSelfUpdateHealthHeartbeat(app, explicitTxId = updateTx, renderedFrame = true, verifyRuntime = verifyRt) }
        }
    }

    @Suppress("DEPRECATION")
    private fun handleIncomingShareIntent(app: GaliaisApplication, incoming: Intent?) {
        if (incoming == null) return
        val openEngine = incoming.getStringExtra(com.galiais.agent.island.DynamicIslandNotificationAdapter.EXTRA_OPEN_CONV_ENGINE)
        val openConvId = incoming.getStringExtra(com.galiais.agent.island.DynamicIslandNotificationAdapter.EXTRA_OPEN_CONV_ID)
        if (!openEngine.isNullOrBlank() && !openConvId.isNullOrBlank()) {
            app.conversations.requestOpenConversation(
                com.galiais.agent.engine.ConversationKey(
                    com.galiais.agent.engine.EngineKind.of(openEngine),
                    openConvId,
                ),
            )
            incoming.removeExtra(com.galiais.agent.island.DynamicIslandNotificationAdapter.EXTRA_OPEN_CONV_ENGINE)
            incoming.removeExtra(com.galiais.agent.island.DynamicIslandNotificationAdapter.EXTRA_OPEN_CONV_ID)
        }
        if (incoming.action == Intent.ACTION_VIEW || incoming.action == Intent.ACTION_EDIT) {
            val rawUri = incoming.dataString?.trim().orEmpty()
            if (rawUri.startsWith("galiais://provider/", true) || rawUri.startsWith("$PREVIOUS_NAMESPACE://provider/", true)) {
                val draft = com.galiais.agent.engine.parseProviderImportUri(rawUri)
                if (draft != null) {
                    app.conversations.requestImportProviderDraft(draft)
                } else {
                    app.conversations.notify("无效的服务商导入链接")
                }
                incoming.data = null
                return
            }
            val dataUri = incoming.data
            if (dataUri != null && dataUri.scheme in setOf("content", "file")) {
                app.fileManager.enqueueSharedUris(listOf(dataUri))
                incoming.data = null
                incoming.action = null
                return
            }
        }
        shareDelivery.consume(incoming.action) { action ->
            val uris: List<Uri> = when (action) {
                Intent.ACTION_SEND -> listOfNotNull(
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        incoming.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        incoming.getParcelableExtra(Intent.EXTRA_STREAM)
                    },
                )
                else -> (
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        incoming.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        incoming.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                    }
                ).orEmpty()
            }
            val clipUris = incoming.clipData?.let { clip ->
                (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
            }.orEmpty()
            val streams = (uris + clipUris).distinct()
            if (streams.isNotEmpty()) app.fileManager.enqueueSharedUris(streams)
            incoming.removeExtra(Intent.EXTRA_STREAM)
            incoming.removeExtra(Intent.EXTRA_TEXT)
            incoming.clipData = null
            incoming.action = null
        }
    }
}

/** One delivery per Activity intent, including empty or dismissed shares. */
internal class SystemShareDelivery(handled: Boolean = false) {
    var handled = handled
        private set

    fun consume(action: String?, enqueue: (String) -> Unit) {
        if (handled || (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE)) return
        enqueue(action)
        handled = true
    }
}
