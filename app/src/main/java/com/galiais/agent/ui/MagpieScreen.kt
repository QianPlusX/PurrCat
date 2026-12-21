package com.galiais.agent.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.toClipEntry
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.setMagpieAutoStart
import com.galiais.agent.engine.magpie.MAGPIE_WEB_PORT
import com.galiais.agent.engine.magpie.MagpiePhase
import com.galiais.agent.engine.magpie.MagpieState
import com.galiais.agent.engine.magpie.magpieGatewayBaseUrl
import com.galiais.agent.ui.ds.SolLayoutSpec
import kotlinx.coroutines.launch

/** 内置 magpie 网关：状态、启动开关与内嵌网页控制台。 */
@Composable
fun MagpieScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
    onOpenRuntime: () -> Unit = {},
) {
    val state by app.magpie.state.collectAsState()
    val settings by app.settings.state.collectAsState()
    val runtime by app.runtime.snapshot.collectAsState()
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // 每次进入 magpie 页面（即经由 App 请求内置网关的入口）先确保网关在运行：
    // 已停止就拉起，正在运行则探活，连续失败按看门狗阈值自动重启。
    LaunchedEffect(runtime.ready) {
        if (runtime.ready) app.magpie.ensureRunning()
    }

    fun copy(label: String, value: String) {
        if (value.isBlank()) return
        scope.launch {
            clipboard.setClipEntry(ClipData.newPlainText(label, value).toClipEntry())
            app.conversations.notify("已复制$label")
        }
    }

    SubPageScaffold(
        title = "magpie",
        onBack = onBack,
        snackbar = snackbar,
        scrollable = false,
        contentPadding = PaddingValues(0.dp),
        actions = {
            if (state.running || state.busy) {
                CompactActionButton("重启", onClick = { app.magpie.restart() })
            }
        },
    ) {
        Spacer(Modifier.height(8.dp))
        MagpieStatusCard(
            state = state,
            runtimeReady = runtime.ready,
            onStart = { app.magpie.start() },
            onStop = { app.magpie.stop() },
            onCopyGateway = { copy("网关地址", state.gatewayBaseUrl) },
            onCopyWeb = { copy("网页地址", state.webUrl) },
            onOpenBrowser = { openInBrowser(context, state.webUrl) },
            onOpenRuntime = onOpenRuntime,
            modifier = Modifier.padding(horizontal = SolLayoutSpec.PageGutter),
        )
        CrispCard(modifier = Modifier.padding(horizontal = SolLayoutSpec.PageGutter), padding = PaddingValues(horizontal = 14.dp, vertical = 2.dp)) {
            SettingsToggleRow(
                title = "随运行环境自动启动",
                subtitle = "本地 Ubuntu 就绪后在后台拉起 magpie 网关（3425）与网页控制台（3430）",
                checked = settings.magpieAutoStart,
                onCheckedChange = app.settings::setMagpieAutoStart,
            )
        }
        if (state.running) {
            MagpieWebPanel(
                url = state.webUrl,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = SolLayoutSpec.PageGutter),
            )
        } else {
            MagpieIdlePanel(
                state = state,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = SolLayoutSpec.PageGutter),
            )
        }
        Spacer(Modifier.height(6.dp))
    }
}

@Composable
private fun MagpieStatusCard(
    state: MagpieState,
    runtimeReady: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onCopyGateway: () -> Unit,
    onCopyWeb: () -> Unit,
    onOpenBrowser: () -> Unit,
    onOpenRuntime: () -> Unit,
    modifier: Modifier = Modifier,
) {
    CrispCard(
        modifier = modifier,
        background = if (state.running) G.successTint.copy(alpha = 0.18f) else G.surface,
        borderColor = if (state.running) G.success.copy(alpha = 0.4f) else G.border,
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TagPill(
                    text = when (state.phase) {
                        MagpiePhase.RUNNING -> "运行中"
                        MagpiePhase.INSTALLING -> "安装中"
                        MagpiePhase.STARTING -> "启动中"
                        MagpiePhase.ERROR -> "异常"
                        MagpiePhase.STOPPED -> "未启动"
                    },
                    fg = when (state.phase) {
                        MagpiePhase.RUNNING -> G.success
                        MagpiePhase.ERROR -> G.danger
                        else -> G.inkMuted
                    },
                    bg = when (state.phase) {
                        MagpiePhase.RUNNING -> G.successTint
                        MagpiePhase.ERROR -> G.dangerTint
                        else -> G.surfaceSubtle
                    },
                )
                if (state.providerReady) TagPill("服务商已内置", fg = G.accent, bg = G.accentContainer)
                Spacer(Modifier.weight(1f))
            }
            Text(
                state.message,
                style = SolTheme.typography.bodyMedium,
                color = if (state.phase == MagpiePhase.ERROR) G.danger else G.inkMuted,
            )
            MagpieAddressRow(label = "网关地址", value = state.gatewayBaseUrl, onCopy = onCopyGateway)
            if (state.webUrl.isNotBlank()) {
                MagpieAddressRow(label = "网页控制台", value = state.webUrl, onCopy = onCopyWeb)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                when {
                    state.busy -> PrimaryPillButton(text = "请稍候…", enabled = false, onClick = {})
                    state.running -> PrimaryPillButton(text = "停止 magpie", onClick = onStop)
                    else -> PrimaryPillButton(text = "启动 magpie", enabled = runtimeReady, onClick = onStart)
                }
                if (state.running) {
                    SecondaryPillButton("在浏览器打开", onClick = onOpenBrowser)
                }
                if (!runtimeReady) {
                    SecondaryPillButton("先启动运行环境", onClick = onOpenRuntime)
                }
            }
            if (!runtimeReady) {
                Text(
                    "magpie 运行在内置 Ubuntu 环境中，请先在「本地运行环境」启动 PRoot/Root 环境。",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
            }
        }
    }
}

@Composable
private fun MagpieAddressRow(label: String, value: String, onCopy: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = SolTheme.typography.bodySmall, color = G.inkMuted)
        Text(
            value,
            style = SolTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            color = G.ink,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        CompactActionButton("复制", onClick = onCopy)
    }
}

@Composable
private fun MagpieIdlePanel(state: MagpieState, modifier: Modifier = Modifier) {
    val scroll = rememberScrollState()
    val log = state.log
    LaunchedEffect(log.size) { if (log.isNotEmpty()) scroll.animateScrollTo(scroll.maxValue) }
    Column(
        modifier = modifier
            .clip(D.shape(14.dp))
            .background(G.surface)
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .verticalScroll(scroll),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("诊断日志", style = SolTheme.typography.titleSmall, color = G.ink)
        if (log.isEmpty()) {
            Text(
                "启动后这里会显示 magpie 网关输出。网页控制台首次打开会自动登录，无需手动填写密钥。",
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
        } else {
            log.forEach { line ->
                Text(
                    line,
                    style = SolTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    color = G.inkMuted,
                )
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun MagpieWebPanel(url: String, modifier: Modifier = Modifier) {
    var failure by remember(url) { mutableStateOf<String?>(null) }
    // magpie 收到 ?k= 后 303 到去掉 k= 的地址，view.url 因此永远不等于目标 url。
    // 用本地记录判“已加载过这次的目标”，否则每次状态变更（日志）触发的重组都会重新 loadUrl，页面被无限重载、显示不全。
    var loadedUrl by remember { mutableStateOf<String?>(null) }
    Box(
        modifier = modifier
            .clip(D.shape(14.dp))
            .background(G.surface),
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { context ->
                WebView(context).apply {
                    setBackgroundColor(android.graphics.Color.TRANSPARENT)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.cacheMode = WebSettings.LOAD_DEFAULT
                    // magpie 页面是响应式的（max-width:760px 收窄布局）：按真实视口宽度渲染，
                    // 否则 WebView 用 ~980px 桌面视口再整体缩小，内容挤窄并出现横向滚动条（显示不全）。
                    settings.useWideViewPort = false
                    settings.loadWithOverviewMode = false
                    settings.setSupportZoom(false)
                    settings.builtInZoomControls = false
                    settings.displayZoomControls = false
                    settings.layoutAlgorithm = WebSettings.LayoutAlgorithm.NORMAL
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                        // 页面自带 prefers-color-scheme 处理，避免系统自动暗化再叠一层灰。
                        settings.forceDark = WebSettings.FORCE_DARK_OFF
                    }
                    // 登录 cookie（magpie_web_3430）必须跨会话持久化；关闭第三方 cookie，
                    // 避免 127.0.0.1 上其他服务的 cookie 占额挤掉登录态。
                    val self = this
                    android.webkit.CookieManager.getInstance().apply {
                        setAcceptCookie(true)
                        setAcceptThirdPartyCookies(self, false)
                    }
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            failure = null
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?,
                        ) {
                            if (request?.isForMainFrame == true) {
                                failure = error?.description?.toString()?.takeIf { it.isNotBlank() } ?: "网页加载失败"
                            }
                        }
                    }
                    loadUrl(url)
                    loadedUrl = url
                }
            },
            update = { view ->
                if (url.isNotBlank() && loadedUrl != url) {
                    loadedUrl = url
                    view.loadUrl(url)
                }
            },
            onRelease = { view ->
                // 登录 cookie 落盘，App 重启后仍保持网页控制台登录态。
                runCatching { android.webkit.CookieManager.getInstance().flush() }
                view.stopLoading()
                view.destroy()
            },
        )
        failure?.let { message ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(G.surface)
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("无法打开 magpie 网页", style = SolTheme.typography.titleSmall, color = G.ink)
                Text(message, style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
        }
    }
}

private fun openInBrowser(context: Context, url: String) {
    if (url.isBlank()) return
    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}
