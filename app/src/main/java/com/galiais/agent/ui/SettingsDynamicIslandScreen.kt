package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.island.DynamicIslandDesign
import com.galiais.agent.island.DynamicIslandRomSupport
import com.galiais.agent.island.EffectiveIslandBackend
import com.galiais.agent.island.ISLAND_MODE_AUTO
import com.galiais.agent.island.ISLAND_MODE_NATIVE
import com.galiais.agent.island.ISLAND_MODE_OVERLAY
import com.galiais.agent.island.IslandPhase
import com.galiais.agent.island.IslandRomFlavor

/** 灵动岛与实况通知设置页：设备能力探测、授权引导、展示模式与实时预览。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DynamicIslandSettingsScreen(
    app: GaliaisApplication,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val settings by app.settings.state.collectAsState()
    val cfg = settings.dynamicIsland
    val caps by app.dynamicIsland.capabilities.collectAsState()
    val islandState by app.dynamicIsland.state.collectAsState()
    val backend = caps.resolveBackend(cfg)

    LaunchedEffect(Unit) {
        app.dynamicIsland.refreshCapabilities()
    }

    val (badgeFg, badgeBg) = when (backend) {
        EffectiveIslandBackend.ANDROID_16_LIVE_UPDATES,
        EffectiveIslandBackend.XIAOMI_HYPER_ISLAND,
        EffectiveIslandBackend.MEIZU_FLYME_CAPSULE,
        EffectiveIslandBackend.OVERLAY_FLOATING_ISLAND,
        -> G.success to G.successTint
        EffectiveIslandBackend.STANDARD_NOTIFICATION -> G.warning to G.warningTint
        EffectiveIslandBackend.DISABLED -> G.inkMuted to G.surfaceSubtle
    }

    SettingsTabs("通知与灵动岛", listOf("显示与场景", "预览与适配"), onBack, snackbar, first = {
        CrispCard(modifier = Modifier.settingsAnchor(SettingsTarget.SOUND)) {
            SettingsToggleRow(
                title = "审批与提问提示音",
                subtitle = "等待确认或回答时播放，系统静音时不播放",
                checked = settings.approvalSoundEnabled,
                onCheckedChange = app.settings::setApprovalSoundEnabled,
                icon = GaliaisIcons.Bell,
            )
        }
        CrispCard(
            modifier = Modifier.settingsAnchor(SettingsTarget.NOTIFICATIONS),
            background = if (cfg.enabled) G.accentContainer.copy(alpha = 0.22f) else G.surface,
            borderColor = if (cfg.enabled) G.accent.copy(alpha = 0.45f) else G.border,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    TagPill(text = backend.label, fg = badgeFg, bg = badgeBg)
                    TagPill(text = "${caps.rom.displayName} · API ${caps.sdkInt}", fg = G.inkMuted, bg = G.surfaceSubtle)
                }
                SettingsToggleRow(
                    title = "启用灵动岛与实况通知",
                    subtitle = "在状态栏胶囊、锁屏实况或悬浮岛展示 Agent 动态",
                    checked = cfg.enabled,
                    onCheckedChange = { enabled ->
                        app.settings.updateDynamicIsland { it.copy(enabled = enabled) }
                    },
                )
            }
        }

        // 3. 模式与触发场景
        if (cfg.enabled) {
        SectionLabel("显示模式")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("呈现方式", style = SolTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = G.ink)
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                listOf(
                                    ISLAND_MODE_AUTO to "系统原生优先",
                                    ISLAND_MODE_NATIVE to "仅系统原生",
                                    ISLAND_MODE_OVERLAY to "悬浮灵动岛",
                                ).forEach { (modeId, label) ->
                                    SelectableChip(
                                        text = label,
                                        selected = cfg.mode == modeId,
                                        onClick = {
                                            app.settings.updateDynamicIsland { it.copy(mode = modeId) }
                                            if (modeId == ISLAND_MODE_OVERLAY && !caps.canDrawOverlays) {
                                                app.conversations.notify("请先授予悬浮窗权限以启用悬浮灵动岛")
                                            }
                                        },
                                    )
                                }
                            }
                            Text(
                                when (cfg.mode) {
                                    ISLAND_MODE_NATIVE -> "使用系统实时更新或厂商实况通知，无需悬浮窗"
                                    ISLAND_MODE_OVERLAY -> "在屏幕顶部显示悬浮胶囊，需悬浮窗权限"
                                    else -> "优先使用 Android 16 实时更新、小米超级岛或 Flyme 实况胶囊，不可用时可回退悬浮窗"
                                },
                                style = SolTheme.typography.labelSmall,
                                color = G.inkSubtle,
                            )
                        }

                        if (cfg.mode == ISLAND_MODE_AUTO) {
                            Hairline()
                            SettingsToggleRow(
                                title = "原生通知不可用时改用悬浮窗",
                                subtitle = if (caps.canDrawOverlays) "在屏幕顶部显示悬浮胶囊" else "需先在上方授予悬浮窗权限",
                                checked = cfg.overlayFallback,
                                onCheckedChange = { checked ->
                                    app.settings.updateDynamicIsland { it.copy(overlayFallback = checked) }
                                    if (checked && !caps.canDrawOverlays) {
                                        runCatching { context.startActivity(DynamicIslandRomSupport.buildOverlayPermissionIntent(context)) }
                                    }
                                },
                            )
                        }

                        if (cfg.mode == ISLAND_MODE_OVERLAY || (cfg.mode == ISLAND_MODE_AUTO && cfg.overlayFallback)) {
                            Hairline()
                            SettingsToggleRow(
                                title = "应用在前台时也显示悬浮灵动岛",
                                subtitle = "默认切出应用后自动浮出，不遮挡顶栏",
                                checked = cfg.showInForeground,
                                onCheckedChange = { checked ->
                                    app.settings.updateDynamicIsland { it.copy(showInForeground = checked) }
                                },
                            )
                            Hairline()
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    if (cfg.overlayOffsetYDp == 0) "悬浮胶囊顶部位置"
                                    else "顶部偏移量 · ${cfg.overlayOffsetYDp} dp",
                                    style = SolTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = G.ink,
                                )
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf(0 to "自动贴合", 4 to "4dp", 8 to "8dp", 14 to "14dp", 24 to "24dp").forEach { (dpVal, lbl) ->
                                        SelectableChip(
                                            text = lbl,
                                            selected = cfg.overlayOffsetYDp == dpVal,
                                            onClick = {
                                                app.settings.updateDynamicIsland { it.copy(overlayOffsetYDp = dpVal) }
                                            },
                                        )
                                    }
                                }
                            }
                        }
            }
        }

        SectionLabel("展示场景")
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                SettingsToggleRow(
                    title = "Agent 任务执行状态与耗时",
                    subtitle = "展示推理、工具、计划进度与用时，支持停止",
                    checked = cfg.showAgentProgress,
                    onCheckedChange = { v -> app.settings.updateDynamicIsland { it.copy(showAgentProgress = v) } },
                )
                Hairline()
                SettingsToggleRow(
                    title = "操作审批与异步提问",
                    subtitle = "置顶显示审批与提问，可直接响应",
                    checked = cfg.showApprovalsAndQuestions,
                    onCheckedChange = { v -> app.settings.updateDynamicIsland { it.copy(showApprovalsAndQuestions = v) } },
                )
                Hairline()
                SettingsToggleRow(
                    title = "任务完成短暂提示",
                    subtitle = "完成后保留 5 秒结果胶囊，点击直达会话",
                    checked = cfg.showCompletionToast,
                    onCheckedChange = { v -> app.settings.updateDynamicIsland { it.copy(showCompletionToast = v) } },
                )
            }
        }
        } else {
            CrispCard(background = G.surfaceSubtle) {
                Text("启用后可配置呈现方式与展示场景", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            }
        }

        if (com.galiais.agent.island.AgentBubbleManager.isSupportedOnDevice()) {
            SectionLabel("Android 系统悬浮气泡", Modifier.settingsAnchor(SettingsTarget.BUBBLES))
            CrispCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SettingsToggleRow(
                        title = "启用后台 Agent 悬浮气泡",
                        subtitle = "切出应用时通过系统气泡快速审批或追问",
                        checked = cfg.bubblesEnabled,
                        onCheckedChange = { v -> app.settings.updateDynamicIsland { it.copy(bubblesEnabled = v) } },
                    )
                    Hairline()
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        CompactActionButton(
                            text = "弹出测试气泡",
                            primary = true,
                            onClick = {
                                val ok = app.dynamicIsland.launchBubblePreview()
                                app.conversations.notify(
                                    if (ok) "已发送气泡通知。若未显示，请检查系统气泡权限"
                                    else "请先授予通知权限并在系统设置中允许气泡",
                                )
                            },
                        )
                        CompactActionButton(
                            text = "系统气泡设置",
                            tonal = true,
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        com.galiais.agent.island.AgentBubbleManager.buildBubbleSettingsIntent(context),
                                    )
                                }
                            },
                        )
                    }
                }
            }
        } else if (LocalSettingsTarget.current == SettingsTarget.BUBBLES) {
            Text(
                "当前设备不支持系统悬浮气泡。",
                modifier = Modifier.settingsAnchor(SettingsTarget.BUBBLES),
                style = SolTheme.typography.bodySmall, color = G.inkMuted,
            )
        }
    }, second = {
        // 1. 当前设备探测与生效通道卡片
        SectionLabel("设备适配状态", Modifier.settingsAnchor(SettingsTarget.ADAPTATION))
        CrispCard {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            "${caps.rom.displayName} · API ${caps.sdkInt}",
                            style = SolTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = G.ink,
                        )
                        if (caps.romVersion.isNotBlank()) {
                            Text(caps.romVersion, style = SolTheme.typography.labelSmall, color = G.inkSubtle)
                        }
                    }
                    TagPill(text = backend.label, fg = badgeFg, bg = badgeBg)
                }

                Text(
                    caps.diagnosticSummary(cfg),
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )

                // 权限与协议状态芯片
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    TagPill(
                        text = if (caps.notificationsEnabled) "通知权限 已开启" else "通知权限 未开启",
                        fg = if (caps.notificationsEnabled) G.success else G.danger,
                        bg = if (caps.notificationsEnabled) G.successTint else G.dangerTint,
                    )
                    if (caps.supportsAndroid16LiveUpdates) {
                        TagPill(
                            text = if (caps.canPostPromotedNotifications) "Android 16 实时更新 已授权" else "Android 16 实时更新 未授权",
                            fg = if (caps.canPostPromotedNotifications) G.success else G.warning,
                            bg = if (caps.canPostPromotedNotifications) G.successTint else G.warningTint,
                        )
                    }
                    if (caps.rom == IslandRomFlavor.XIAOMI_HYPEROS && caps.supportsHyperOsFocus) {
                        TagPill(
                            text = if (caps.hasHyperOsFocusPermission) "已授权小米超级岛和焦点通知" else "小米焦点通知 未获白名单",
                            fg = if (caps.hasHyperOsFocusPermission) G.success else G.warning,
                            bg = if (caps.hasHyperOsFocusPermission) G.successTint else G.warningTint,
                        )
                    }
                    if (caps.rom == IslandRomFlavor.MEIZU_FLYME && caps.supportsFlymeLive) {
                        TagPill(text = "Flyme 实况胶囊 已支持", fg = G.success, bg = G.successTint)
                    }
                    TagPill(
                        text = if (caps.canDrawOverlays) "悬浮窗权限 已授权" else "悬浮窗权限 未授权",
                        fg = if (caps.canDrawOverlays) G.success else G.inkMuted,
                        bg = if (caps.canDrawOverlays) G.successTint else G.surfaceSubtle,
                    )
                }

                Hairline()

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!caps.notificationsEnabled) {
                        CompactActionButton(
                            text = "开启通知权限",
                            primary = true,
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }
                            },
                        )
                    }
                    if (caps.supportsAndroid16LiveUpdates && !caps.canPostPromotedNotifications) {
                        CompactActionButton(
                            text = "开启实时更新授权",
                            primary = true,
                            onClick = {
                                runCatching { context.startActivity(DynamicIslandRomSupport.buildPromotedNotificationSettingsIntent(context)) }
                            },
                        )
                    }
                    if (!caps.canDrawOverlays) {
                        CompactActionButton(
                            text = "授予悬浮窗权限",
                            tonal = true,
                            onClick = {
                                runCatching { context.startActivity(DynamicIslandRomSupport.buildOverlayPermissionIntent(context)) }
                            },
                        )
                    }
                    CompactActionButton(
                        text = "刷新状态",
                        onClick = {
                            app.dynamicIsland.refreshCapabilities()
                            app.conversations.notify("已刷新设备灵动岛能力检测")
                        },
                    )
                }
            }
        }

        // 2. 实时预览测试区（内置收起纤薄双翼胶囊 + 展开卡片外观直览）
        SectionLabel("外观预览与即时测试", Modifier.settingsAnchor(SettingsTarget.PREVIEW))
        CrispCard {
            var samplePhase by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(IslandPhase.TOOL_RUNNING) }
            val palette = DynamicIslandDesign.paletteFor(samplePhase)
            val sampleGlyph = if (D.yarnCat) DynamicIslandDesign.yarnGlyph(samplePhase, null) else 0
            val accent = Color(palette.accentColor)
            val softAccent = Color(palette.softAccentText)
            val rimColor = Color(palette.rimStrokeColor)
            val sample = when (samplePhase) {
                IslandPhase.APPROVAL -> IslandSamplePreview(
                    chip = "待审批",
                    meta = "0:08",
                    title = "确认执行命令",
                    subtitle = "./gradlew :app:testDebugUnitTest",
                    primary = "允许本次",
                    secondary = "拒绝",
                )
                IslandPhase.COMPLETED -> IslandSamplePreview(
                    chip = "已完成",
                    meta = "0:24",
                    title = "重构灵动岛外观",
                    subtitle = "单元测试全部通过 · 点击查看详情",
                    primary = "查看结果",
                    secondary = "关闭",
                )
                else -> IslandSamplePreview(
                    chip = "执行中",
                    meta = "3/5",
                    title = "重构灵动岛外观",
                    subtitle = "[3/5 步] 正在运行单元测试与构建校验…",
                    primary = "查看会话",
                    secondary = "中止任务",
                )
            }
            val (chipLabel, metaLabel, cardTitle, cardSub, primaryLabel, secondaryLabel) = sample
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // 纤薄双翼胶囊直览（模拟居中挖孔居中包裹）
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(G.surfaceSubtle)
                        .padding(horizontal = 12.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // 收起态 26dp 极简双翼胶囊
                    Row(
                        modifier = Modifier
                            .height(26.dp)
                            .clip(CircleShape)
                            .background(Color(DynamicIslandDesign.SURFACE_COLLAPSED))
                            .border(0.6.dp, rimColor, CircleShape)
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            modifier = Modifier.width(48.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (sampleGlyph != 0) {
                                Image(painterResource(sampleGlyph), null, Modifier.size(14.dp), colorFilter = ColorFilter.tint(accent))
                            } else Box(
                                modifier = Modifier
                                    .size(12.dp)
                                    .clip(CircleShape)
                                    .border(1.4.dp, accent, CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(Modifier.size(4.dp).clip(CircleShape).background(accent))
                            }
                            Text(metaLabel, style = SolTextRole.CodeCaption.style(), color = Color(DynamicIslandDesign.TEXT_MUTED), maxLines = 1)
                        }
                        // 模拟物理前置挖孔（融入纯黑基底）
                        Box(
                            modifier = Modifier
                                .padding(horizontal = 5.dp)
                                .size(13.dp)
                                .clip(CircleShape)
                                .background(DarkOverlayTokens.chrome)
                                .border(0.5.dp, Color.White.copy(alpha = 0.10f), CircleShape),
                        )
                        Box(modifier = Modifier.width(48.dp), contentAlignment = Alignment.CenterEnd) {
                            Text(chipLabel, style = SolTextRole.Metadata.style(), fontWeight = FontWeight.Medium, color = Color(DynamicIslandDesign.TEXT_PRIMARY), maxLines = 1)
                        }
                    }

                    // 展开态曜石黑玻璃交互卡片预览
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(22.dp))
                            .background(Color(DynamicIslandDesign.SURFACE_EXPANDED))
                            .border(0.6.dp, rimColor, RoundedCornerShape(22.dp))
                            .padding(horizontal = 13.dp, vertical = 11.dp),
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(Color(palette.emblemFillColor))
                                    .border(0.6.dp, Color(palette.emblemStrokeColor), CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (sampleGlyph != 0) {
                                    Image(painterResource(sampleGlyph), null, Modifier.size(19.dp), colorFilter = ColorFilter.tint(accent))
                                } else Box(Modifier.size(8.dp).clip(CircleShape).background(accent))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text("Claude Code · $chipLabel", style = SolTextRole.Metadata.style(), fontWeight = FontWeight.Medium, color = softAccent, modifier = Modifier.weight(1f), maxLines = 1)
                                    Text(metaLabel, style = SolTextRole.CodeCaption.style(), color = Color(DynamicIslandDesign.TEXT_MUTED))
                                }
                                Text(cardTitle, style = SolTextRole.ActionLarge.style(), fontWeight = FontWeight.SemiBold, color = Color(DynamicIslandDesign.TEXT_PRIMARY), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Box(
                                modifier = Modifier.size(24.dp).clip(CircleShape).background(Color(DynamicIslandDesign.CLOSE_BG_COLOR)),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (D.yarnCat) {
                                    SolIcon(GaliaisIcons.Close, null, Modifier.size(14.dp), Color(DynamicIslandDesign.TEXT_SECONDARY))
                                } else Text("×", style = SolTextRole.ActionLarge.style(), color = Color(DynamicIslandDesign.TEXT_SECONDARY))
                            }
                        }
                        Text(cardSub, style = SolTextRole.Caption.style(), color = Color(DynamicIslandDesign.TEXT_SECONDARY), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (samplePhase == IslandPhase.TOOL_RUNNING) {
                            Box(Modifier.fillMaxWidth().height(3.dp).clip(CircleShape).background(DarkOverlayTokens.trackInactive)) {
                                Box(Modifier.fillMaxWidth(0.62f).height(3.dp).clip(CircleShape).background(accent))
                            }
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            Box(
                                modifier = Modifier.weight(1f).height(29.dp).clip(CircleShape).background(accent),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(primaryLabel, style = SolTextRole.Caption.style(), fontWeight = FontWeight.SemiBold, color = Color(palette.primaryBtnText))
                            }
                            val isDanger = samplePhase == IslandPhase.APPROVAL || samplePhase == IslandPhase.TOOL_RUNNING
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .height(29.dp)
                                    .clip(CircleShape)
                                    .background(Color(if (isDanger) DynamicIslandDesign.DANGER_BTN_FILL else DynamicIslandDesign.GLASS_BTN_FILL))
                                    .border(0.6.dp, Color(if (isDanger) DynamicIslandDesign.DANGER_BTN_STROKE else DynamicIslandDesign.GLASS_BTN_STROKE), CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(secondaryLabel, style = SolTextRole.Caption.style(), color = Color(if (isDanger) DynamicIslandDesign.DANGER_BTN_TEXT else DynamicIslandDesign.TEXT_PRIMARY))
                            }
                        }
                        Box(Modifier.align(Alignment.CenterHorizontally).width(24.dp).height(2.5.dp).clip(CircleShape).background(Color(DynamicIslandDesign.HANDLE_COLOR)))
                    }

                    // 切换态预览药丸
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            IslandPhase.TOOL_RUNNING to "执行态",
                            IslandPhase.APPROVAL to "审批态",
                            IslandPhase.COMPLETED to "完成态",
                        ).forEach { (ph, lbl) ->
                            SelectableChip(text = lbl, selected = samplePhase == ph, onClick = { samplePhase = ph })
                        }
                    }
                }

                Text(
                    "预览当前设备通知效果，持续 10 秒",
                    style = SolTheme.typography.bodySmall,
                    color = G.inkMuted,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CompactActionButton(
                        text = "实测任务胶囊",
                        primary = true,
                        enabled = cfg.enabled,
                        onClick = { app.dynamicIsland.startPreview(approvalPreview = false) },
                    )
                    CompactActionButton(
                        text = "实测审批卡片",
                        tonal = true,
                        enabled = cfg.enabled,
                        onClick = { app.dynamicIsland.startPreview(approvalPreview = true) },
                    )
                    if (islandState.isPreview) {
                        CompactActionButton(
                            text = "结束预览",
                            onClick = { app.dynamicIsland.stopPreview() },
                        )
                    }
                }
            }
        }
    })
}

private data class IslandSamplePreview(
    val chip: String,
    val meta: String,
    val title: String,
    val subtitle: String,
    val primary: String,
    val secondary: String,
)
