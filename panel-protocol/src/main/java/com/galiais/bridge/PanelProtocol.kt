package com.galiais.bridge

import android.content.pm.PackageManager

object PanelProtocol {
    const val VERSION = 1
    const val SERVICE = "com.galiais.agent.SessionPanelService"
    const val METADATA = "com.galiais.panel.PROTOCOL"
    const val SUBSCRIBE = 1
    const val SNAPSHOT = 2
    const val SEND = 3
    const val RECEIPT = 4
    const val MAX_MESSAGE = 16000
    private const val BASE = "com.galiais.agent"
    fun corePackage(panel: String) = BASE + panel.removePrefix("$BASE.panel")
    fun panelPackage(core: String) = "$BASE.panel" + core.removePrefix(BASE)

    @Suppress("DEPRECATION")
    fun trusted(pm: PackageManager, local: String, peer: String, uid: Int? = null): Boolean = runCatching {
        val peerUid = pm.getApplicationInfo(peer, 0).uid
        (uid == null || uid == peerUid) && pm.getPackagesForUid(peerUid)?.singleOrNull() == peer &&
            pm.checkSignatures(local, peer) == PackageManager.SIGNATURE_MATCH
    }.getOrDefault(false)
}
