package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.galiais.agent.MainActivity
import com.galiais.agent.R

private const val SHORTCUT_ID = "galiais.yarn"

@Composable
internal fun YarnShortcutButton() {
    val context = LocalContext.current
    SecondaryPillButton(
        text = "添加线团猫桌面快捷方式",
        onClick = { requestYarnShortcut(context) },
        modifier = Modifier.fillMaxWidth(),
    )
}

private const val LONG_LABEL = "$APP_NAME 线团猫"

private fun yarnShortcut(context: Context) = ShortcutInfo.Builder(context, SHORTCUT_ID)
    .setShortLabel(APP_NAME)
    .setLongLabel(LONG_LABEL)
    .setIcon(Icon.createWithResource(context, R.mipmap.sol_yarn_shortcut))
    .setIntent(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
    .build()

// 旧版固定的快捷方式由桌面单独缓存。更新原 ID，不重复请求固定。
internal fun refreshPinnedYarnShortcut(context: Context) {
    runCatching {
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        val pin = manager.pinnedShortcuts.firstOrNull { it.id == SHORTCUT_ID } ?: return
        if (!pin.isImmutable && (pin.shortLabel != APP_NAME || pin.longLabel != LONG_LABEL)) {
            manager.updateShortcuts(listOf(yarnShortcut(context)))
        }
    }.onFailure { android.util.Log.w("YarnShortcut", "桌面快捷方式更新失败", it) }
}

// 固定独立快捷方式，不禁用 MainActivity，也不变更分享、深链或原有桌面入口。
private fun requestYarnShortcut(context: Context) {
    val message = runCatching {
        val manager = context.getSystemService(ShortcutManager::class.java)
        when {
            manager == null || !manager.isRequestPinShortcutSupported -> "当前桌面不支持添加快捷方式"
            manager.pinnedShortcuts.any { it.id == SHORTCUT_ID } -> {
                refreshPinnedYarnShortcut(context)
                "已添加线团猫快捷方式"
            }
            manager.requestPinShortcut(yarnShortcut(context), null) -> null
            else -> "桌面未接受快捷方式请求"
        }
    }.getOrElse { "无法添加快捷方式" }
    if (message != null) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}
