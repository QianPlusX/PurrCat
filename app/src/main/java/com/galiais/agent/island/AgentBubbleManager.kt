package com.galiais.agent.island

import com.galiais.agent.BuildConfig.APP_NAME
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.galiais.agent.R
import com.galiais.agent.statusIcon
import com.galiais.agent.usesYarnIcons
import com.galiais.agent.yarnBadge
import com.galiais.agent.engine.ConversationKey

/**
 * Android 11+ 原生系统悬浮气泡（Bubbles）管理器（对标 ChatGPT `CodexRemoteBubbleActivity`）：
 * - 注册对话快捷方式与支持 Bubbles 的通知通道；
 * - 将正在运行的 Agent 任务或待确认审批以系统悬浮气泡展示在屏幕边缘，任意 App 切换时随时点开审批或追问。
 */
internal object AgentBubbleManager {
    private const val BUBBLE_CHANNEL_ID = "galiais_agent_bubbles"
    private const val BUBBLE_NOTIFICATION_ID = 44019
    private const val BUBBLE_SHORTCUT_ID = "galiais_active_agent_bubble"

    const val EXTRA_BUBBLE_ENGINE = "bubble_engine"
    const val EXTRA_BUBBLE_CONV_ID = "bubble_conv_id"

    fun isSupportedOnDevice(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    fun canPostBubbles(context: Context): Boolean {
        if (!isSupportedOnDevice()) return false
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            nm.bubblePreference != NotificationManager.BUBBLE_PREFERENCE_NONE
        } else {
            @Suppress("DEPRECATION")
            nm.areBubblesAllowed()
        }
    }

    fun buildBubbleSettingsIntent(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Intent(Settings.ACTION_APP_NOTIFICATION_BUBBLE_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun ensureChannel(context: Context): NotificationManager? {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return null
        if (nm.getNotificationChannel(BUBBLE_CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                BUBBLE_CHANNEL_ID,
                "Agent 悬浮气泡",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "以 Android 系统悬浮气泡展示进行中的 Agent 任务与审批"
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setAllowBubbles(true)
                }
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
        return nm
    }

    @Volatile
    private var lastPushedShortcutSig: String? = null

    fun postOrUpdate(
        context: Context,
        state: DynamicIslandState,
        autoExpand: Boolean = false,
    ): Boolean {
        if (!isSupportedOnDevice()) return false
        val nm = ensureChannel(context) ?: return false
        if (!nm.areNotificationsEnabled()) return false

        val avatar = if (context.usesYarnIcons) {
            yarnBadge(state.conversationKey?.engine?.baseEngineId) ?: R.drawable.sol_yarn_mark
        } else R.drawable.ic_galiais_brand
        val personIcon = IconCompat.createWithResource(context, avatar)
        val agentPerson = Person.Builder()
            .setName(state.engineLabel.ifBlank { "$APP_NAME Agent" })
            .setIcon(personIcon)
            .setImportant(true)
            .build()

        val bubbleIntent = Intent(context, AgentBubbleActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            state.conversationKey?.let { key ->
                putExtra(EXTRA_BUBBLE_ENGINE, key.engine.id)
                putExtra(EXTRA_BUBBLE_CONV_ID, key.id)
            }
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val bubblePendingIntent = PendingIntent.getActivity(context, BUBBLE_NOTIFICATION_ID, bubbleIntent, piFlags)

        val shortLabel = state.conversationTitle.ifBlank { "$APP_NAME 工作台" }.take(24)
        val longLabel = state.title.ifBlank { "$APP_NAME Agent 悬浮窗" }.take(48)
        val shortcutSig = "$avatar|${state.conversationKey?.route}|${state.engineLabel}|$shortLabel|$longLabel"
        if (shortcutSig != lastPushedShortcutSig) {
            val shortcut = ShortcutInfoCompat.Builder(context, BUBBLE_SHORTCUT_ID)
                .setShortLabel(shortLabel)
                .setLongLabel(longLabel)
                .setIcon(personIcon)
                .setPerson(agentPerson)
                .setLongLived(true)
                .setIntent(bubbleIntent)
                .build()
            if (runCatching { ShortcutManagerCompat.pushDynamicShortcut(context, shortcut) }.isSuccess) {
                lastPushedShortcutSig = shortcutSig
            }
        }

        val bubbleMeta = NotificationCompat.BubbleMetadata.Builder(bubblePendingIntent, personIcon)
            .setDesiredHeight(540)
            .setAutoExpandBubble(autoExpand)
            .setSuppressNotification(false)
            .build()

        val summaryLine = state.subtitle.ifBlank { state.chipText.ifBlank { "点击气泡查看与追问 Agent" } }
        val style = NotificationCompat.MessagingStyle(agentPerson)
            .setConversationTitle(state.conversationTitle.ifBlank { "$APP_NAME Agent" })
            .addMessage(summaryLine, state.updatedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis(), agentPerson)

        val notification = NotificationCompat.Builder(context, BUBBLE_CHANNEL_ID)
            .setSmallIcon(context.statusIcon(approval = state.isUrgent))
            .setContentTitle(state.title.ifBlank { "$APP_NAME Agent" })
            .setContentText(summaryLine)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setShortcutId(BUBBLE_SHORTCUT_ID)
            .setStyle(style)
            .setBubbleMetadata(bubbleMeta)
            .setContentIntent(bubblePendingIntent)
            .setOnlyAlertOnce(!autoExpand)
            .setOngoing(state.isOngoing)
            .build()

        return runCatching {
            nm.notify(BUBBLE_NOTIFICATION_ID, notification)
            true
        }.getOrDefault(false)
    }

    fun launchPreviewBubble(context: Context, key: ConversationKey? = null): Boolean {
        val now = System.currentTimeMillis()
        val preview = DynamicIslandState(
            phase = IslandPhase.TOOL_RUNNING,
            conversationKey = key,
            engineLabel = key?.engine?.label ?: APP_NAME,
            conversationTitle = "悬浮气泡工作台",
            chipText = "实时气泡",
            title = "$APP_NAME · Agent 悬浮气泡",
            subtitle = "可随时在任意应用上展开查看进度、确认审批或追问 Agent",
            startedAtMs = now,
            updatedAtMs = now,
            isPreview = true,
        )
        return postOrUpdate(context, preview, autoExpand = true)
    }

    fun cancel(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(BUBBLE_NOTIFICATION_ID)
        }
    }
}
