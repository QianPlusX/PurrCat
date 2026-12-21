package com.galiais.agent.engine.mobile

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import java.io.Closeable

/**
 * 独立副屏会话：VirtualDisplay 由 Shizuku UserService 进程（shell 域 uid 2000）创建并持有，
 * 本类只保存 displayId 与 binder 代理，截图/释放都走 Shizuku binder。
 *
 * 旧实现用 LocalSocket（app 当 server、shell 里的 app_process 当 client），但在 enforcing
 * SELinux 上被 avc denied connectto（shell → untrusted_app）拒绝，副屏服务永远启动不起来。
 */
internal class MobileDisplaySession private constructor(
    val id: Int,
    private val service: IGaliaisShizukuService,
) : Closeable {
    fun screenshot(): Bitmap {
        val pfd: ParcelFileDescriptor? = try {
            service.screenshotPrivateDisplay()
        } catch (e: Exception) {
            throw IllegalStateException("副屏读取画面失败：${e.message}", e)
        }
        val bytes = try {
            if (pfd == null) ByteArray(0) else ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        } catch (e: Exception) {
            throw IllegalStateException("副屏读取画面失败：${e.message}", e)
        }
        check(bytes.isNotEmpty()) { "副屏暂时没有画面，请重试" }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: error("副屏图像无效")
    }

    override fun close() {
        runCatching { service.closePrivateDisplay() }
    }

    companion object {
        fun supported(backend: MobileBackendKind) =
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                (backend == MobileBackendKind.ROOT || backend == MobileBackendKind.SHIZUKU)

        suspend fun start(bridge: ShizukuBridge): MobileDisplaySession {
            val svc = bridge.ensureService()
            val id = try {
                svc.createPrivateDisplay()
            } catch (e: Exception) {
                throw IllegalStateException("副屏服务未启动：${e.message ?: "请检查 Root 或 Shizuku 授权"}", e)
            }
            check(id > 0) { "系统未分配独立副屏" }
            return MobileDisplaySession(id, svc)
        }
    }
}
