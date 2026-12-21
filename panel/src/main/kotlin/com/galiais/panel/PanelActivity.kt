package com.galiais.panel

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.galiais.bridge.PanelProtocol as Wire
import com.galiais.sol.SolTokens
import org.json.JSONObject

class PanelActivity : ComponentActivity(), ServiceConnection {
    private val core by lazy { Wire.corePackage(packageName) }
    private var bound = false
    private var host: Messenger? = null
    private var coreUid = -1
    private var token = ""
    private var subscriptionId = ""
    private var route by mutableStateOf("")
    private var snapshot by mutableStateOf<JSONObject?>(null)
    private var status by mutableStateOf("正在连接")
    private var pending by mutableStateOf(false)
    private var draft by mutableStateOf("")
    private var notice by mutableStateOf("")
    private val mainHandler = Handler(Looper.getMainLooper())
    private var reconnectAttempts = 0
    private val pendingTimeoutRunnable = Runnable {
        if (pending) {
            pending = false
            notice = "发送超时，请核对会话状态后重试"
        }
    }
    private val reconnectRunnable = Runnable { if (bound) connect() }
    private val replies = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (host != null && coreUid >= 0 && message.sendingUid == coreUid &&
            message.arg1 == Wire.VERSION && message.data.getString("route") == route &&
            message.data.getString("subscription") == subscriptionId) {
            val payload = message.data.getString("payload").orEmpty()
            val ticket = message.data.getString("token").orEmpty()
            when (message.what) {
                Wire.SNAPSHOT -> {
                    snapshot = runCatching { JSONObject(payload) }.getOrNull()
                    token = ticket
                }
                Wire.RECEIPT -> if (pending && ticket == token) {
                    mainHandler.removeCallbacks(pendingTimeoutRunnable)
                    pending = false
                    getPreferences(MODE_PRIVATE).edit().remove("sending:$route").apply()
                    if (payload.isEmpty()) {
                        draft = ""
                        getPreferences(MODE_PRIVATE).edit().remove("draft:$route").apply()
                    }
                    notice = payload
                }
            }
        }
        true
    })

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        route = savedInstanceState?.getString("route") ?: getPreferences(MODE_PRIVATE).getString("route", "").orEmpty()
        val prefs = getPreferences(MODE_PRIVATE)
        draft = savedInstanceState?.getString("draft") ?: prefs.getString("draft:$route", "").orEmpty()
        if (savedInstanceState?.getBoolean("sending") == true || prefs.getBoolean("sending:$route", false)) {
            notice = "发送结果未知，请先核对会话"
        }
        setContent { Panel() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("route", route)
        outState.putString("draft", draft)
        outState.putBoolean("sending", pending)
        super.onSaveInstanceState(outState)
    }

    override fun onStart() {
        super.onStart()
        connect()
    }

    private fun connect() {
        if (bound) runCatching { unbindService(this) }
        bound = false
        disconnect()
        if (!Wire.trusted(packageManager, packageName, core)) {
            status = "请安装同签名的 PurrCat 主程序"
            return
        }
        status = "正在连接"
        bound = runCatching {
            bindService(Intent().setClassName(core, Wire.SERVICE), this, Context.BIND_AUTO_CREATE)
        }.getOrDefault(false)
        if (!bound) status = "请先更新 PurrCat 主程序"
    }

    override fun onStop() {
        saveDraft()
        if (bound) runCatching { unbindService(this) }
        bound = false
        disconnect()
        super.onStop()
    }

    private fun disconnect() {
        host = null
        coreUid = -1
        token = ""
        snapshot = null
        status = "连接已断开"
        if (pending) notice = "发送结果未知，请先核对会话"
        pending = false
    }

    override fun onServiceConnected(name: ComponentName, service: IBinder) {
        if (!bound || name.packageName != core || !Wire.trusted(packageManager, packageName, core)) return
        coreUid = runCatching { packageManager.getApplicationInfo(core, 0).uid }.getOrDefault(-1)
        if (coreUid < 0) { disconnect(); return }
        reconnectAttempts = 0
        mainHandler.removeCallbacks(reconnectRunnable)
        host = Messenger(service)
        request(Wire.SUBSCRIBE)
    }
    override fun onServiceDisconnected(name: ComponentName) = disconnect()
    override fun onBindingDied(name: ComponentName) {
        if (!bound) return
        disconnect()
        if (reconnectAttempts < 6) {
            val delayMs = (500L shl reconnectAttempts.coerceAtMost(4)).coerceAtMost(8_000L)
            reconnectAttempts++
            mainHandler.removeCallbacks(reconnectRunnable)
            mainHandler.postDelayed(reconnectRunnable, delayMs)
        } else {
            status = "连接已断开，请点击重新连接"
        }
    }
    override fun onNullBinding(name: ComponentName) = disconnect()

    private fun request(what: Int) {
        val endpoint = host ?: return
        if (what == Wire.SUBSCRIBE) subscriptionId = java.util.UUID.randomUUID().toString()
        if (what == Wire.SEND) {
            if (token.isBlank() || pending || draft.isBlank()) return
            pending = true
            mainHandler.removeCallbacks(pendingTimeoutRunnable)
            mainHandler.postDelayed(pendingTimeoutRunnable, 15_000L)
            getPreferences(MODE_PRIVATE).edit().putString("draft:$route", draft).putBoolean("sending:$route", true).apply()
            notice = ""
        }
        try {
            endpoint.send(Message.obtain(null, what).apply {
                arg1 = Wire.VERSION
                replyTo = replies
                data = Bundle().apply {
                    putString("route", route)
                    putString("subscription", subscriptionId)
                    if (what == Wire.SEND) {
                        putString("token", token)
                        putString("text", draft)
                    }
                }
            })
        } catch (_: RemoteException) { disconnect() }
    }

    private fun saveDraft() {
        if (route.isEmpty()) return
        val edit = getPreferences(MODE_PRIVATE).edit()
        if (draft.isEmpty()) edit.remove("draft:$route").remove("sending:$route")
        else edit.putString("draft:$route", draft)
        edit.apply()
    }

    private fun select(next: String) {
        if (pending) return
        saveDraft()
        route = next
        draft = getPreferences(MODE_PRIVATE).getString("draft:$next", "").orEmpty()
        getPreferences(MODE_PRIVATE).edit().putString("route", next).apply()
        notice = if (getPreferences(MODE_PRIVATE).getBoolean("sending:$next", false)) "发送结果未知，请先核对会话" else ""
        snapshot = null
        token = ""
        request(Wire.SUBSCRIBE)
    }

    private fun openApp() {
        if (!Wire.trusted(packageManager, packageName, core)) return
        val launch = packageManager.getLaunchIntentForPackage(core) ?: return
        val target = Intent().setComponent(launch.component).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP,
        )
        if (route.isNotEmpty()) {
            target.putExtra("com.galiais.agent.EXTRA_OPEN_CONV_ENGINE", route.substringBefore('/'))
            target.putExtra("com.galiais.agent.EXTRA_OPEN_CONV_ID", android.net.Uri.decode(route.substringAfter('/')))
        }
        runCatching { startActivity(target) }
    }

    @Composable private fun Panel() {
        val dark = isSystemInDarkTheme()
        val paper = Color(if (dark) SolTokens.DARK_BG else SolTokens.LIGHT_BG)
        val card = Color(if (dark) SolTokens.DARK_CARD else SolTokens.LIGHT_CARD)
        val ink = Color(if (dark) SolTokens.DARK_INK else SolTokens.LIGHT_INK)
        val green = Color(if (dark) SolTokens.DARK_OK else SolTokens.LIGHT_OK)
        val muted = Color(if (dark) SolTokens.DARK_MUTED else SolTokens.LIGHT_MUTED)
        val data = snapshot
        val detail = route.isNotEmpty()
        val rows = data?.optJSONArray("rows")
        val enabled = data?.optBoolean("canSend") == true && !pending
        val shape = RoundedCornerShape(18.dp)
        BackHandler(detail) { select("") }
        Column(Modifier.fillMaxSize().background(paper).safeDrawingPadding().imePadding().padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
                if (detail) Label("返回", green, Modifier.clickable { select("") }.padding(vertical = 14.dp, horizontal = 6.dp))
                Label(if (detail) data?.optString("title").orEmpty().ifBlank { "会话" } else "PurrCat 会话",
                    ink, Modifier.weight(1f).padding(horizontal = 6.dp), 19, true, 2)
                Label("主程序", green, Modifier.clickable { openApp() }.padding(vertical = 14.dp))
            }
            if (data == null) {
                Label(status, muted, Modifier.padding(16.dp))
                Label("重新连接", green, Modifier.clickable { connect() }.padding(16.dp))
                return@Column
            }
            val hint = when {
                !data.optBoolean("ready") -> "请在主程序启动运行环境"
                data.optBoolean("approval") -> "请在主程序处理待确认请求"
                data.optBoolean("running") -> data.optString("focus").ifBlank { "正在运行" }
                data.optBoolean("unsent") -> "有消息未发送，请在主程序检查草稿"
                detail -> data.optString("name").ifBlank { "会话未载入" }
                else -> "最近会话"
            }
            Label(hint, green, Modifier.padding(bottom = 12.dp), 14, maxLines = 3)
            if (rows == null || rows.length() == 0) Label("暂无内容", muted, Modifier.padding(16.dp))
            key(route) {
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), reverseLayout = detail,
                    verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(vertical = 10.dp)) {
                    items(rows?.length() ?: 0) { i ->
                        val row = rows!!.getJSONObject(i)
                        val mine = row.optBoolean("mine")
                        val next = row.optString("route")
                        val badge = when {
                            row.optBoolean("approval") -> " · 待确认"
                            row.optBoolean("running") -> " · 运行中"
                            else -> ""
                        }
                        Column(Modifier.fillMaxWidth().padding(start = if (mine) 44.dp else 0.dp)
                            .background(if (mine) green.copy(alpha = .12f) else card, shape)
                            .then(if (!detail) Modifier.clickable { select(next) } else Modifier).padding(16.dp)) {
                            Label(row.optString("name") + badge, green, size = 13, bold = true)
                            Spacer(Modifier.height(5.dp))
                            if (detail) SelectionContainer { Label(row.optString("text"), ink) }
                            else Label(row.optString("text").ifBlank { "未命名会话" }, ink, maxLines = 2)
                        }
                    }
                }
            }
            if (detail) {
                if (notice.isNotBlank()) Label(notice, muted, Modifier.padding(6.dp), 14)
                Row(Modifier.fillMaxWidth().padding(vertical = 8.dp).background(card, shape).padding(start = 14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    BasicTextField(draft, { if (it.length <= Wire.MAX_MESSAGE) draft = it },
                        modifier = Modifier.weight(1f).padding(vertical = 14.dp), readOnly = pending, maxLines = 6,
                        textStyle = TextStyle(color = ink, fontSize = 16.sp), cursorBrush = SolidColor(green),
                        decorationBox = { field -> Box { if (draft.isEmpty()) Label("输入消息", muted); field() } })
                    Label(if (pending) "提交中" else "发送", if (enabled) green else muted,
                        Modifier.clickable(enabled && draft.isNotBlank()) { request(Wire.SEND) }.padding(16.dp), bold = true)
                }
            }
        }
    }
}

@Composable private fun Label(text: String, color: Color, modifier: Modifier = Modifier, size: Int = 16,
                              bold: Boolean = false, maxLines: Int = Int.MAX_VALUE) {
    BasicText(text, modifier, style = TextStyle(color = color, fontSize = size.sp, lineHeight = (size + 7).sp,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal), maxLines = maxLines)
}
