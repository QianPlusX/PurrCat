package com.galiais.agent.engine.mobile

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel

data class DhizukuStatus(val installed: Boolean, val active: Boolean, val granted: Boolean, val summary: String)

object DhizukuBridge {
    private const val PACKAGE = "com.rosan.dhizuku"
    private const val SERVER = "$PACKAGE.aidl.IDhizuku"
    private const val CLIENT = "$PACKAGE.aidl.IDhizukuClient"

    // IDhizukuClient.getVersionCode() is AIDL method 0. Keep one client death token per process.
    private val client by lazy {
        object : Binder() {
            init { attachInterface(null, CLIENT) }

            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
                data.enforceInterface(CLIENT)
                reply?.writeNoException()
                reply?.writeInt(1)
                return true
            }
        }
    }

    @Suppress("DEPRECATION")
    fun isInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    }.getOrDefault(false)

    fun queryStatus(context: Context): DhizukuStatus {
        val installed = isInstalled(context)
        return runCatching {
            val uri = Uri.parse("content://$PACKAGE.server.provider")
            val extras = Bundle().apply { putBinder("client", client) }
            val binder = context.contentResolver.call(uri, "client", null, extras)?.getBinder("dhizuku_binder")
            val policy = context.getSystemService(DevicePolicyManager::class.java)
            val active = binder?.isBinderAlive == true &&
                (policy?.isDeviceOwnerApp(PACKAGE) == true || policy?.isProfileOwnerApp(PACKAGE) == true)
            val granted = active && runCatching { permissionGranted(checkNotNull(binder)) }.getOrDefault(false)
            val message = when {
                granted -> "Dhizuku 已授权"
                active -> "Dhizuku 已激活，尚未授权"
                installed || binder != null -> "Dhizuku 尚未激活"
                else -> "未找到 Dhizuku"
            }
            DhizukuStatus(installed || binder != null, active, granted, message)
        }.getOrElse {
            val reason = if (installed) "无法连接 Dhizuku 服务" else "未找到可访问的 Dhizuku 服务"
            DhizukuStatus(installed, false, false, reason)
        }
    }

    private fun permissionGranted(server: IBinder): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(SERVER)
            // Explicit IDhizuku.isPermissionGranted() AIDL ordinal.
            if (!server.transact(IBinder.FIRST_CALL_TRANSACTION + 2, data, reply, 0)) return false
            reply.readException()
            return reply.readInt() != 0
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    fun openDhizukuApp(context: Context): Boolean = runCatching {
        val intent = context.packageManager.getLaunchIntentForPackage(PACKAGE) ?: return false
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    }.getOrDefault(false)

    /** 优先触发 Dhizuku 权限授权入口，回退至打开 Dhizuku 主应用。 */
    fun requestPermission(context: Context): Boolean {
        val direct = runCatching {
            val intent = Intent("$PACKAGE.action.request.permission").apply {
                setPackage(PACKAGE)
                putExtra("package", context.packageName)
                putExtra("uid", android.os.Process.myUid())
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (context.packageManager.resolveActivity(intent, 0) != null) {
                context.startActivity(intent)
                true
            } else false
        }.getOrDefault(false)
        return direct || openDhizukuApp(context)
    }
}
