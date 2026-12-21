package com.galiais.agent.engine

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.galiais.agent.GaliaisApplication

/**
 * 接收来自电脑端 Galiais 代理（经由 ADB）的 USB 插线唤醒信号或系统 USB 状态变化。
 * 安全边界：严禁信任或解析任何 Intent 附带的 URL/令牌/端口，仅触发本机 127.0.0.1 环回探测。
 */
class UsbPcBridgeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val app = context.applicationContext as? GaliaisApplication ?: return
        when (action) {
            ACTION_PC_USB_ATTACHED -> {
                if (app.runtime.hubAvailable) {
                    app.computerUse.probeUsbHostsAsync(autoNotify = true, initialDelayMs = 150L)
                }
            }
            ACTION_USB_STATE -> {
                val connected = intent.getBooleanExtra("connected", false)
                if (connected) {
                    if (app.runtime.hubAvailable) {
                        app.computerUse.probeUsbHostsAsync(autoNotify = true, initialDelayMs = 900L)
                    }
                } else {
                    app.computerUse.clearUsbDetectedHosts()
                }
            }
            Intent.ACTION_POWER_CONNECTED -> {
                if (app.runtime.hubAvailable) {
                    app.computerUse.probeUsbHostsAsync(autoNotify = true, initialDelayMs = 1200L)
                }
            }
        }
    }

    companion object {
        const val ACTION_PC_USB_ATTACHED = "com.galiais.agent.ACTION_PC_USB_ATTACHED"
        const val ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE"
    }
}
