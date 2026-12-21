package com.galiais.agent

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import com.galiais.agent.engine.ConversationState
import com.galiais.agent.engine.TimelineItem
import com.galiais.agent.engine.blocksAgentReload
import com.galiais.bridge.PanelProtocol as Wire
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A panel can disappear at any time. Only drop its subscription, never its conversation. */
class SessionPanelService : Service() {
    private val app get() = application as GaliaisApplication
    private val repository get() = app.conversations
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var subscription: Job? = null
    private var client: Messenger? = null
    private var death: IBinder.DeathRecipient? = null
    private var route = ""
    private var grant = ""
    private var subscriptionId = ""
    private val inbox by lazy { Messenger(Handler(Looper.getMainLooper()) { receive(it); true }) }

    override fun onBind(intent: Intent): IBinder = inbox.binder

    override fun onUnbind(intent: Intent): Boolean {
        disconnect()
        return false
    }

    override fun onDestroy() {
        disconnect()
        scope.cancel()
        super.onDestroy()
    }

    private fun disconnect() {
        subscription?.cancel()
        subscription = null
        death?.let { runCatching { client?.binder?.unlinkToDeath(it, 0) } }
        death = null
        client = null
        grant = ""
    }

    private fun reply(what: Int, payload: String, token: String = grant) {
        try {
            client?.send(Message.obtain(null, what).apply {
                arg1 = Wire.VERSION
                data = Bundle().apply {
                    putString("route", route)
                    putString("subscription", subscriptionId)
                    putString("token", token)
                    putString("payload", payload)
                }
            })
        } catch (_: RemoteException) { disconnect() }
    }

    private fun selected() = repository.conversations.value.values.firstOrNull { it.summary.key.route == route }

    private fun receive(message: Message) {
        val sender = message.replyTo ?: return
        if (message.arg1 != Wire.VERSION ||
            !Wire.trusted(packageManager, packageName, Wire.panelPackage(packageName), message.sendingUid)) return
        val target = message.data.getString("route") ?: return
        val subscriptionKey = message.data.getString("subscription") ?: return
        if (target.length > 2048 || subscriptionKey.length != 36) return
        if (message.what == Wire.SUBSCRIBE) {
            disconnect()
            subscriptionId = subscriptionKey
            client = sender
            route = target
            grant = UUID.randomUUID().toString()
            val listener = IBinder.DeathRecipient { scope.launch { if (client == sender && subscriptionId == subscriptionKey) disconnect() } }
            try { sender.binder.linkToDeath(listener, 0) } catch (_: RemoteException) { disconnect(); return }
            death = listener
            subscription = scope.launch {
                var previous: String? = null
                var opened = false
                combine(repository.conversations, repository.requests, app.runtime.snapshot) { map, requests, runtime ->
                    Triple(map, requests, runtime.ready)
                }.collect { (map, requests, ready) ->
                    if (!ready) opened = false
                    val targetState = if (target.isNotEmpty()) map.values.firstOrNull { it.summary.key.route == target } else null
                    if (ready && targetState != null && !targetState.loaded && !targetState.running && !opened) {
                        opened = true
                        repository.open(targetState.summary.key)
                    }
                    val canSubmit = targetState?.summary?.key?.let { repository.canSubmitFromPanel(it) } ?: false
                    val snapshot = withContext(Dispatchers.Default) {
                        panelSnapshot(map.values, target, ready, requests.mapNotNull { it.conversation }.toSet(), canSubmit = canSubmit)
                    }
                    if (previous != snapshot) {
                        previous = snapshot
                        reply(Wire.SNAPSHOT, snapshot)
                    }
                    delay(150)
                }
            }
        } else if (message.what == Wire.SEND) {
            val token = message.data.getString("token").orEmpty()
            if (client != sender || subscriptionKey != subscriptionId || route != target || route.isEmpty() || token.isBlank() || token != grant) {
                runCatching {
                    sender.send(Message.obtain(null, Wire.RECEIPT).apply {
                        arg1 = Wire.VERSION
                        data = Bundle().apply {
                            putString("route", target)
                            putString("subscription", subscriptionKey)
                            putString("token", token)
                            putString("payload", "会话状态已刷新，请核对后重试")
                        }
                    })
                }
                return
            }
            val text = message.data.getString("text").orEmpty()
            val state = selected()
            val key = state?.summary?.key
            if (key == null || !state.loaded || state.blocksAgentReload() || !repository.canSubmitFromPanel(key) ||
                repository.requests.value.any { it.conversation == key } || !app.runtime.snapshot.value.ready ||
                text.isBlank() || text.length > Wire.MAX_MESSAGE) {
                reply(Wire.RECEIPT, "会话状态已变化，请核对后再发送", token)
                return
            }
            // Consume the single-use grant before dispatch. A rebind gets a fresh grant.
            grant = UUID.randomUUID().toString()
            val sendErr = runCatching { repository.send(key, text) }.exceptionOrNull()
            if (sendErr != null) {
                reply(Wire.RECEIPT, sendErr.message ?: "发送失败，请重试", token)
                return
            }
            reply(Wire.RECEIPT, "", token)
            scope.launch {
                val nextState = repository.state(key) ?: state
                val snap = withContext(Dispatchers.Default) {
                    panelSnapshot(
                        listOf(nextState),
                        route,
                        app.runtime.snapshot.value.ready,
                        repository.requests.value.mapNotNull { it.conversation }.toSet(),
                        canSubmit = repository.canSubmitFromPanel(key),
                    )
                }
                reply(Wire.SNAPSHOT, snap)
            }
        }
    }
}

internal fun panelSnapshot(
    states: Collection<ConversationState>,
    route: String,
    ready: Boolean,
    approvals: Set<com.galiais.agent.engine.ConversationKey>,
    canSubmit: Boolean = true,
): String {
    val rows = JSONArray()
    val result = JSONObject().put("ready", ready).put("rows", rows)
    var budget = 42000
    fun append(row: JSONObject): Boolean {
        budget -= row.toString().length + 1
        if (budget < 0) return false
        rows.put(row)
        return true
    }
    if (route.isEmpty()) {
        for (state in states.filter { !it.summary.archived || it.running }
            .sortedWith(compareByDescending<ConversationState> { it.running }.thenByDescending { it.summary.updatedAt })) {
            val s = state.summary
            if (s.key.route.length > 2048) continue
            if (!append(JSONObject().put("route", s.key.route).put("name", s.key.engine.label.take(80))
                .put("text", s.title.ifBlank { s.preview }.take(120)).put("running", state.running)
                .put("approval", s.key in approvals))) break
            if (rows.length() >= 64) break
        }
    } else {
        val state = states.firstOrNull { it.summary.key.route == route }
        if (state != null) {
            val key = state.summary.key
            result.put("title", state.summary.title.take(120)).put("name", key.engine.label.take(80))
                .put("running", state.running).put("approval", key in approvals)
                .put("canSend", ready && canSubmit && state.loaded && !state.blocksAgentReload() && key !in approvals)
                .put("unsent", state.unsentMessage != null)
                .put("focus", state.focusText.orEmpty().take(180))
            for (item in state.items.asReversed().take(120)) {
                val (name, text) = when (item) {
                    is TimelineItem.UserMessage -> "我" to com.galiais.agent.engine.browser.InAppBrowserPromptFormatter.stripAmbientContext(item.text).ifBlank { "附件" }
                    is TimelineItem.AgentMessage -> key.engine.label to item.text
                    is TimelineItem.CommandRun -> "命令" to (item.actionSummary ?: item.command)
                    is TimelineItem.ToolCall -> "工具" to item.name
                    is TimelineItem.FileEdit -> "文件" to "修改了 ${item.changes.size} 个文件"
                    is TimelineItem.Plan -> "计划" to item.text
                    is TimelineItem.Notice -> "提示" to item.text
                    else -> continue
                }
                val tail = if (text.length > 6000) "…"+text.takeLast(6000).dropWhile { it.isLowSurrogate() } else text
                if (!append(JSONObject().put("name", name.take(80)).put("text", tail)
                    .put("mine", item is TimelineItem.UserMessage))) break
                if (rows.length() >= 48) break
            }
        }
    }
    // Binder has a shared 1 MiB transaction buffer. Bound encoded UTF-16 including JSON escapes.
    return result.toString()
}
