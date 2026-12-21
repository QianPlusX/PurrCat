package com.galiais.agent.engine.mobile

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.galiais.agent.quote
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

internal class MobileOutcomeUnknown(cause: Throwable? = null) :
    IllegalStateException("操作结果未知，请检查设备状态。未重复执行。", cause)

/** 纯 JVM 可测的常驻控制通道帧编解码与节点反序列化工具。 */
internal object MobileControlProtocol {
    const val MAX_FRAME_BYTES = 16 * 1024 * 1024

    data class FrameResponse(val meta: JSONObject, val binary: ByteArray?)

    fun writeRequest(out: DataOutputStream, request: JSONObject) {
        val bytes = request.toString().toByteArray(StandardCharsets.UTF_8)
        require(bytes.size in 1..MAX_FRAME_BYTES) { "控制请求帧大小非法：${bytes.size}" }
        out.writeInt(bytes.size)
        out.write(bytes)
        out.flush()
    }

    fun readResponse(input: DataInputStream): FrameResponse {
        val metaLen = input.readInt()
        check(metaLen in 1..MAX_FRAME_BYTES) { "控制响应元数据长度非法：$metaLen" }
        val metaBytes = ByteArray(metaLen)
        input.readFully(metaBytes)
        val meta = JSONObject(String(metaBytes, StandardCharsets.UTF_8))
        val binLen = input.readInt()
        check(binLen in 0..MAX_FRAME_BYTES) { "控制响应二进制载荷长度非法：$binLen" }
        val bin = if (binLen > 0) ByteArray(binLen).also { input.readFully(it) } else null
        return FrameResponse(meta, bin)
    }

    // 新动作默认视作有副作用。写帧后仅接受成功或宿主明确确认尚未派发。
    fun exchange(input: DataInputStream, output: DataOutputStream, request: JSONObject): FrameResponse {
        val readOnly = when (request.optString("cmd")) {
            "ping", "screen_info", "foreground_package", "ui_tree", "screenshot", "clipboard_read" -> true
            else -> false
        }
        val response = try {
            writeRequest(output, request)
            readResponse(input)
        } catch (error: Exception) {
            if (readOnly || error is CancellationException) throw error
            throw MobileOutcomeUnknown(error)
        }
        if (!readOnly && response.meta.opt("ok") != true && response.meta.opt("notExecuted") != true) {
            throw MobileOutcomeUnknown()
        }
        return response
    }

    fun parseUiNodes(arr: JSONArray?): List<UiTreeNode> {
        if (arr == null || arr.length() == 0) return emptyList()
        val out = ArrayList<UiTreeNode>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out += UiTreeNode(
                index = o.optInt("index", i),
                text = o.optString("text"),
                contentDesc = o.optString("contentDesc"),
                hintText = o.optString("hintText"),
                stateDescription = o.optString("stateDescription"),
                resourceId = o.optString("resourceId"),
                className = o.optString("className"),
                packageName = o.optString("packageName"),
                left = o.optInt("left"),
                top = o.optInt("top"),
                right = o.optInt("right"),
                bottom = o.optInt("bottom"),
                clickable = o.optBoolean("clickable"),
                longClickable = o.optBoolean("longClickable"),
                editable = o.optBoolean("editable"),
                scrollable = o.optBoolean("scrollable"),
                checked = o.optBoolean("checked"),
                selected = o.optBoolean("selected"),
                focused = o.optBoolean("focused"),
                enabled = o.optBoolean("enabled", true),
                isPassword = o.optBoolean("isPassword"),
            )
        }
        return out
    }
}

internal data class MobileControlDaemonStatus(
    val connected: Boolean = false,
    val backend: MobileBackendKind = MobileBackendKind.NONE,
    val uid: Int = -1,
    val inputReady: Boolean = false,
    val displayRouting: Boolean = false,
    val screenshotReady: Boolean = false,
    val clipboardReady: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("connected", connected)
        .put("backend", backend.id)
        .put("uid", if (uid >= 0) uid else JSONObject.NULL)
        .put("input", inputReady)
        .put("displayRouting", displayRouting)
        .put("screenshot", screenshotReady)
        .put("clipboard", clipboardReady)
}

internal data class DaemonScreenshotResult(
    val bitmap: Bitmap,
    val screenWidth: Int,
    val screenHeight: Int,
    val jpegBytes: ByteArray,
    val width: Int,
    val height: Int,
)

/**
 * PurrCat 常驻零子进程 Binder 控制客户端：
 * - 通过受 Peer-Credential (uid 0/2000) 校验的 LocalSocket 复用单一 `app_process` (`MobileControlHost`)；
 * - 仅在尚未派发或宿主明确确认未执行时降级写操作；
 * - 急停或关闭操控时立刻关闭套接字，宿主进程即时回收退出，零后台残留。
 */
internal class MobileControlDaemon : Closeable {
    private val ioLock = Mutex()
    @Volatile private var socket: LocalSocket? = null
    @Volatile private var input: DataInputStream? = null
    @Volatile private var output: DataOutputStream? = null
    @Volatile private var activeBackend: MobileBackendKind = MobileBackendKind.NONE
    @Volatile private var daemonUid: Int = -1
    @Volatile private var capInput: Boolean = false
    @Volatile private var capDisplayRouting: Boolean = false
    @Volatile private var capScreenshot: Boolean = false
    @Volatile private var capClipboard: Boolean = false
    @Volatile private var lastConnectFailedAtMs: Long = 0L

    fun snapshot(): MobileControlDaemonStatus = MobileControlDaemonStatus(
        connected = socket != null,
        backend = activeBackend,
        uid = daemonUid,
        inputReady = capInput,
        displayRouting = capDisplayRouting,
        screenshotReady = capScreenshot,
        clipboardReady = capClipboard,
    )

    private var connectionEpoch = 0L

    /** 半双工串行协议在空闲态不应出现对端可读/挂起/异常事件；用于发帧前剔除已死守护进程，避免误报 MobileOutcomeUnknown。 */
    private fun isSocketHealthyLocked(s: LocalSocket): Boolean = runCatching {
        val fd = s.fileDescriptor ?: return@runCatching false
        val pfd = StructPollfd().apply {
            this.fd = fd
            events = (OsConstants.POLLIN or OsConstants.POLLHUP or OsConstants.POLLERR).toShort()
        }
        Os.poll(arrayOf(pfd), 0) == 0
    }.getOrDefault(false)

    @Synchronized override fun close() {
        connectionEpoch++
        val s = socket
        socket = null
        input = null
        output = null
        activeBackend = MobileBackendKind.NONE
        daemonUid = -1
        capInput = false
        capDisplayRouting = false
        capScreenshot = false
        capClipboard = false
        runCatching { s?.shutdownInput() }
        runCatching { s?.shutdownOutput() }
        runCatching { s?.close() }
    }

    suspend fun ensureConnected(
        backend: MobileBackendKind,
        apkPath: String,
        launch: suspend (String) -> Unit,
    ): Boolean = ioLock.withLock {
        if (backend != MobileBackendKind.ROOT && backend != MobileBackendKind.SHIZUKU) return@withLock false
        val existing = socket
        if (existing != null && activeBackend == backend) {
            if (isSocketHealthyLocked(existing)) return@withLock true
            close()
            lastConnectFailedAtMs = 0L
        } else if (existing != null) {
            close()
            lastConnectFailedAtMs = 0L
        }
        // 防止短时间启动失败时高频反复拉起 app_process
        val now = System.currentTimeMillis()
        if (now - lastConnectFailedAtMs < 2_500L) return@withLock false

        val epoch = synchronized(this) { connectionEpoch }
        val sockName = "galiais-ctl-${UUID.randomUUID()}"
        val server = runCatching { LocalServerSocket(sockName) }.getOrNull() ?: return@withLock false
        try {
            val launcher = if (backend == MobileBackendKind.ROOT) "/system/bin/setsid " else ""
            val cmd = "CLASSPATH=${quote(apkPath)} ${launcher}/system/bin/app_process /system/bin " +
                "com.galiais.agent.engine.mobile.MobileControlHost $sockName </dev/null >/dev/null 2>&1 &"
            launch(cmd)
            val wait = StructPollfd().apply { fd = server.fileDescriptor; events = OsConstants.POLLIN.toShort() }
            if (Os.poll(arrayOf(wait), 4500) <= 0) {
                lastConnectFailedAtMs = System.currentTimeMillis()
                return@withLock false
            }
            val conn = server.accept()
            try {
                val peerUid = conn.peerCredentials.uid
                if (peerUid !in setOf(0, 2000)) {
                    conn.close()
                    lastConnectFailedAtMs = System.currentTimeMillis()
                    return@withLock false
                }
                conn.soTimeout = 10_000
                val dis = DataInputStream(conn.inputStream)
                val dos = DataOutputStream(conn.outputStream)
                val hello = MobileControlProtocol.readResponse(dis).meta
                if (!hello.optBoolean("ok", false)) {
                    conn.close()
                    lastConnectFailedAtMs = System.currentTimeMillis()
                    return@withLock false
                }
                synchronized(this) {
                    if (epoch != connectionEpoch) {
                        conn.close()
                        return@withLock false
                    }
                    input = dis
                    output = dos
                    activeBackend = backend
                    daemonUid = hello.optInt("uid", peerUid)
                    capInput = hello.optBoolean("input", false)
                    capDisplayRouting = hello.optBoolean("displayRouting", false)
                    capScreenshot = hello.optBoolean("screenshot", false)
                    capClipboard = hello.optBoolean("clipboard", false)
                    socket = conn
                }
                return@withLock true
            } catch (error: Throwable) {
                runCatching { conn.close() }
                if (error is CancellationException) throw error
                lastConnectFailedAtMs = System.currentTimeMillis()
                return@withLock false
            }
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            lastConnectFailedAtMs = System.currentTimeMillis()
            return@withLock false
        } finally {
            runCatching { server.close() }
        }
    }

    private suspend fun transact(request: JSONObject, timeoutMs: Int = 10_000): MobileControlProtocol.FrameResponse? = ioLock.withLock {
        val s = socket ?: return@withLock null
        val dis = input ?: return@withLock null
        val dos = output ?: return@withLock null
        // 写帧前先检查对端是否已在空闲期退出，已死连接直接优雅降级，不误抛 MobileOutcomeUnknown
        if (!isSocketHealthyLocked(s)) {
            close()
            lastConnectFailedAtMs = 0L
            return@withLock null
        }
        return@withLock try {
            s.soTimeout = timeoutMs
            MobileControlProtocol.exchange(dis, dos, request)
        } catch (error: Exception) {
            close()
            if (error is MobileOutcomeUnknown || error is CancellationException) throw error
            null
        }
    }

    suspend fun tap(displayId: Int, x: Int, y: Int, durationMs: Long, doubleTap: Boolean): Boolean {
        if (!capInput || (displayId > 0 && !capDisplayRouting)) return false
        val resp = transact(
            JSONObject()
                .put("cmd", "tap")
                .put("displayId", displayId)
                .put("x", x)
                .put("y", y)
                .put("durationMs", durationMs)
                .put("doubleTap", doubleTap),
            timeoutMs = (durationMs.toInt() + 4_000).coerceAtLeast(6_000),
        )
        return resp?.meta?.optBoolean("ok", false) == true
    }

    suspend fun swipe(displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, durationMs: Long): Boolean {
        if (!capInput || (displayId > 0 && !capDisplayRouting)) return false
        val resp = transact(
            JSONObject()
                .put("cmd", "swipe")
                .put("displayId", displayId)
                .put("x1", x1)
                .put("y1", y1)
                .put("x2", x2)
                .put("y2", y2)
                .put("holdMs", holdMs)
                .put("durationMs", durationMs),
            timeoutMs = ((holdMs + durationMs).toInt() + 5_000).coerceAtLeast(8_000),
        )
        return resp?.meta?.optBoolean("ok", false) == true
    }

    suspend fun pinch(displayId: Int, finger1: IntArray, finger2: IntArray, durationMs: Long): Boolean {
        if (!capInput || (displayId > 0 && !capDisplayRouting)) return false
        val resp = transact(
            JSONObject()
                .put("cmd", "pinch")
                .put("displayId", displayId)
                .put("finger1", JSONArray(finger1.toList()))
                .put("finger2", JSONArray(finger2.toList()))
                .put("durationMs", durationMs),
            timeoutMs = (durationMs.toInt() + 5_000).coerceAtLeast(8_000),
        )
        return resp?.meta?.optBoolean("ok", false) == true
    }

    suspend fun key(displayId: Int, keyCode: Int, metaState: Int = 0): Boolean {
        if (!capInput || (displayId > 0 && !capDisplayRouting)) return false
        val resp = transact(
            JSONObject()
                .put("cmd", "key")
                .put("displayId", displayId)
                .put("keyCode", keyCode)
                .put("metaState", metaState),
            timeoutMs = 5_000,
        )
        return resp?.meta?.optBoolean("ok", false) == true
    }

    suspend fun textAscii(displayId: Int, text: String, clearFirst: Boolean, submit: Boolean): Boolean {
        if (!capInput || (displayId > 0 && !capDisplayRouting)) return false
        val resp = transact(
            JSONObject()
                .put("cmd", "text_ascii")
                .put("displayId", displayId)
                .put("text", text)
                .put("clearFirst", clearFirst)
                .put("submit", submit),
            timeoutMs = 8_000,
        )
        return resp?.meta?.optBoolean("ok", false) == true
    }

    suspend fun typeUnicode(
        displayId: Int,
        text: String,
        clearFirst: Boolean,
        submit: Boolean,
        allowPasswordInput: Boolean = false,
    ): Boolean {
        val resp = transact(
            JSONObject()
                .put("cmd", "type_unicode")
                .put("displayId", displayId)
                .put("text", text)
                .put("clearFirst", clearFirst)
                .put("submit", submit)
                .put("allowPasswordInput", allowPasswordInput),
            timeoutMs = 8_000,
        )
        return resp?.meta?.optBoolean("ok", false) == true
    }

    suspend fun screenshot(maxWidth: Int, quality: Int, crop: IntArray? = null): DaemonScreenshotResult? {
        if (!capScreenshot) return null
        val req = JSONObject()
            .put("cmd", "screenshot")
            .put("maxWidth", maxWidth)
            .put("quality", quality)
        if (crop != null && crop.size >= 4) req.put("crop", JSONArray(crop.toList()))
        val resp = transact(req, timeoutMs = 8_000) ?: return null
        if (!resp.meta.optBoolean("ok", false)) {
            if (resp.meta.optBoolean("fallback", false)) capScreenshot = false
            return null
        }
        val bytes = resp.binary ?: return null
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return DaemonScreenshotResult(
            bitmap = bmp,
            screenWidth = resp.meta.optInt("screenWidth", bmp.width),
            screenHeight = resp.meta.optInt("screenHeight", bmp.height),
            jpegBytes = bytes,
            width = resp.meta.optInt("width", bmp.width),
            height = resp.meta.optInt("height", bmp.height),
        )
    }

    suspend fun nodeAction(displayId: Int, node: UiTreeNode, actionName: String = "click"): Boolean {
        val resp = transact(
            JSONObject()
                .put("cmd", "node_action")
                .put("displayId", displayId)
                .put("left", node.left)
                .put("top", node.top)
                .put("right", node.right)
                .put("bottom", node.bottom)
                .put("text", node.text)
                .put("actionName", actionName),
            timeoutMs = 5_000,
        )
        return resp?.meta?.optBoolean("ok", false) == true
    }

    suspend fun globalAction(actionName: String): Boolean {
        val resp = transact(
            JSONObject().put("cmd", "global_action").put("actionName", actionName),
            timeoutMs = 5_000,
        )
        return resp?.meta?.optBoolean("ok", false) == true
    }

    suspend fun foregroundPackage(displayId: Int): String? {
        val resp = transact(
            JSONObject().put("cmd", "foreground_package").put("displayId", displayId),
            timeoutMs = 3_000,
        ) ?: return null
        if (!resp.meta.optBoolean("ok", false)) return null
        return resp.meta.optString("packageName").trim().takeIf { it.isNotEmpty() }
    }

    suspend fun uiTree(maxNodes: Int, allWindows: Boolean, displayId: Int): Pair<String, List<UiTreeNode>>? {
        val resp = transact(
            JSONObject()
                .put("cmd", "ui_tree")
                .put("maxNodes", maxNodes)
                .put("allWindows", allWindows)
                .put("displayId", displayId),
            timeoutMs = 8_000,
        ) ?: return null
        if (!resp.meta.optBoolean("ok", false)) return null
        val nodes = MobileControlProtocol.parseUiNodes(resp.meta.optJSONArray("nodes"))
        if (nodes.isEmpty()) return null
        return resp.meta.optString("packageName") to nodes
    }

    suspend fun clipboardRead(): String? {
        if (!capClipboard) return null
        val resp = transact(JSONObject().put("cmd", "clipboard_read"), timeoutMs = 4_000) ?: return null
        if (!resp.meta.optBoolean("ok", false)) return null
        return resp.meta.optString("text", "")
    }

    suspend fun clipboardWrite(text: String): Boolean {
        if (!capClipboard) return false
        val resp = transact(JSONObject().put("cmd", "clipboard_write").put("text", text), timeoutMs = 4_000)
        return resp?.meta?.optBoolean("ok", false) == true
    }

    suspend fun clipboardClear(): Boolean {
        if (!capClipboard) return false
        val resp = transact(JSONObject().put("cmd", "clipboard_clear"), timeoutMs = 4_000)
        return resp?.meta?.optBoolean("ok", false) == true
    }
}
