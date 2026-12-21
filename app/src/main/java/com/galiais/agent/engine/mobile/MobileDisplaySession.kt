package com.galiais.agent.engine.mobile

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.galiais.agent.quote
import java.io.DataInputStream
import java.io.Closeable
import java.util.UUID

internal class MobileDisplaySession private constructor(val id: Int, private val socket: LocalSocket) : Closeable {
    fun screenshot(): Bitmap {
        socket.outputStream.write('S'.code)
        val input = DataInputStream(socket.inputStream)
        val size = input.readInt()
        check(size in 1..8_000_000) { "副屏暂时没有画面，请重试" }
        val bytes = ByteArray(size)
        input.readFully(bytes)
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("副屏图像无效")
    }

    override fun close() { socket.close() }

    companion object {
        fun supported(backend: MobileBackendKind) =
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                (backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU)

        suspend fun start(
            backend: MobileBackendKind,
            apkPath: String,
            launch: suspend (String) -> Unit,
        ): MobileDisplaySession {
            check(supported(backend)) { "当前系统或驱动不支持独立副屏" }
            val name = "galiais-display-" + UUID.randomUUID()
            val server = LocalServerSocket(name)
            try {
                // Root 单次命令结束会回收整个进程组。副屏服务由会话套接字管理，断开时释放。
                val launcher = if (backend == MobileBackendKind.ROOT) "/system/bin/setsid " else ""
                launch(
                    "CLASSPATH=${quote(apkPath)} ${launcher}/system/bin/app_process /system/bin " +
                        "com.galiais.agent.engine.mobile.MobileDisplayHost $name </dev/null >/dev/null 2>&1 &",
                )
                val wait = StructPollfd().apply { fd = server.fileDescriptor; events = OsConstants.POLLIN.toShort() }
                check(Os.poll(arrayOf(wait), 8000) > 0) { "副屏服务未启动，请检查 Root 或 Shizuku 授权" }
                val socket = server.accept()
                try {
                    check(socket.peerCredentials.uid in setOf(0, 2000)) { "副屏服务身份无效" }
                    socket.soTimeout = 8000
                    val input = DataInputStream(socket.inputStream)
                    val id = input.readInt()
                    if (id < 0) error("无法创建独立副屏：" + input.readUTF())
                    check(id > 0) { "系统未分配独立副屏" }
                    return MobileDisplaySession(id, socket)
                } catch (e: Throwable) { socket.close(); throw e }
            } finally { server.close() }
        }
    }
}
