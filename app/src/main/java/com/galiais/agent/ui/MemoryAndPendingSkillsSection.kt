package com.galiais.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.engine.LessonItem
import com.galiais.agent.engine.MemoryDecayBand
import com.galiais.agent.engine.MemoryDreamProposal
import com.galiais.agent.engine.PcAuditIntegrity
import com.galiais.agent.engine.PendingSkillCandidate
import com.galiais.agent.engine.SkillVersionSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** 待审结晶技能队列卡片：无候选时隐藏，有候选时支持一键批准（CAS 校验）或忽略。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PendingSkillsQueueSection(
    app: GaliaisApplication,
    runtimeReady: Boolean,
    refreshNonce: Int = 0,
    onApproved: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    var candidates by remember { mutableStateOf<List<PendingSkillCandidate>>(emptyList()) }
    var busySlug by remember { mutableStateOf<String?>(null) }

    suspend fun reloadNow() {
        if (!runtimeReady) return
        try {
            candidates = app.extensions.listPendingSkills()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            // 保留上次成功加载的列表，避免瞬时错误闪空
        }
    }

    LaunchedEffect(runtimeReady, refreshNonce) { reloadNow() }
    if (candidates.isEmpty()) return

    SectionHeader("待审技能 · ${candidates.size}") {
        CompactActionButton("刷新", enabled = runtimeReady, onClick = { scope.launch { reloadNow() } })
    }
    CrispCard(padding = PaddingValues(0.dp)) {
        candidates.forEachIndexed { idx, c ->
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 11.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        c.name.ifBlank { c.slug },
                        style = SolTheme.typography.titleSmall,
                        color = G.ink,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    TagPill(
                        if (c.isUpdate) "更新 v${c.baseVersion + 1}" else "新增",
                        fg = G.accent,
                        bg = G.accentContainer,
                    )
                    if (c.hasScripts) {
                        TagPill("${c.scripts.size} 脚本", fg = G.warning, bg = G.warningTint)
                    }
                }
                if (c.description.isNotBlank()) {
                    Text(c.description, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (!c.integrityError.isNullOrBlank()) {
                    Text(c.integrityError, style = SolTheme.typography.labelSmall, color = G.danger)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    CompactActionButton(
                        text = "批准生效",
                        primary = true,
                        enabled = runtimeReady && busySlug == null && c.integrityError.isNullOrBlank(),
                        onClick = {
                            busySlug = c.slug
                            scope.launch {
                                try {
                                    app.extensions.approvePendingSkill(c.slug, c.contentSha256.ifBlank { null })
                                    app.conversations.notify("已批准技能：${c.slug}")
                                    reloadNow()
                                    onApproved()
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (e: Exception) {
                                    app.conversations.notify("批准失败：${e.message}")
                                } finally {
                                    busySlug = null
                                }
                            }
                        },
                    )
                    CompactActionButton(
                        text = "忽略",
                        enabled = runtimeReady && busySlug == null,
                        onClick = {
                            busySlug = c.slug
                            scope.launch {
                                try {
                                    app.extensions.dismissPendingSkill(c.slug)
                                    reloadNow()
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (e: Exception) {
                                    app.conversations.notify("忽略失败：${e.message}")
                                } finally {
                                    busySlug = null
                                }
                            }
                        },
                    )
                }
            }
            if (idx != candidates.lastIndex) Hairline()
        }
    }
}

/** 技能历史版本回滚抽屉（`.versions/v<N>-SKILL.md`）。 */
@Composable
internal fun SkillVersionsDialog(
    slug: String,
    versions: List<SkillVersionSnapshot>,
    loading: Boolean,
    rollingBack: Boolean = false,
    onDismiss: () -> Unit,
    onRollback: (Int) -> Unit,
) {
    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("版本历史 · $slug", style = SolTheme.typography.titleMedium, color = G.ink, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                CompactActionButton("关闭", enabled = !rollingBack, onClick = onDismiss)
            }
            if (loading) {
                Text("正在读取历史版本…", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            } else if (versions.isEmpty()) {
                Text("暂无可回滚的历史版本。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
            } else {
                versions.forEach { snap ->
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("v${snap.version} · ${snap.filename}", style = SolTheme.typography.labelLarge, color = G.ink)
                            if (snap.mtimeMs > 0L) {
                                Text(UiTimeFormat.formatMonthDayTimeSec(snap.mtimeMs), style = SolTheme.typography.labelSmall, color = G.inkSubtle)
                            }
                        }
                        CompactActionButton(
                            text = if (rollingBack) "回滚中…" else "回滚",
                            tonal = true,
                            enabled = !loading && !rollingBack,
                            onClick = { onRollback(snap.version) },
                        )
                    }
                }
            }
        }
    }
}

/** 长期经验与离线 Dreaming 整理提案标签页。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MemoryAndLessonsTab(
    app: GaliaisApplication,
    runtimeReady: Boolean,
    searchQuery: String,
    refreshNonce: Int = 0,
) {
    val scope = rememberCoroutineScope()
    var lessons by remember { mutableStateOf<List<LessonItem>>(emptyList()) }
    var proposals by remember { mutableStateOf<List<MemoryDreamProposal>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var addingOpen by remember { mutableStateOf(false) }
    var newRule by remember { mutableStateOf("") }
    var newNegative by remember { mutableStateOf("") }
    var newApplies by remember { mutableStateOf("on_topic") }

    suspend fun reloadAllNow() {
        if (!runtimeReady) return
        try {
            lessons = app.extensions.listLessons()
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            // 保留已有列表
        }
        try {
            proposals = app.extensions.listDreamProposals("pending")
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            // 保留已有列表
        }
    }

    LaunchedEffect(runtimeReady, refreshNonce) { reloadAllNow() }

    val q = searchQuery.trim().lowercase()
    val filteredLessons = remember(lessons, q) {
        if (q.isEmpty()) lessons else lessons.filter { it.rule.lowercase().contains(q) || it.scope.lowercase().contains(q) }
    }

    SectionHeader("长期经验 · ${filteredLessons.size}") {
        CompactActionButton("刷新", enabled = runtimeReady && !busy, onClick = { scope.launch { reloadAllNow() } })
        CompactActionButton("新增", icon = GaliaisIcons.Add, primary = true, enabled = runtimeReady && !busy, onClick = { addingOpen = true })
    }
    if (filteredLessons.isEmpty()) {
        CrispCard {
            Text(
                if (lessons.isEmpty()) "暂无持久化经验。新增常驻规则或按主题经验后，会话将自动注入。"
                else "没有匹配「$searchQuery」的经验条目。",
                style = SolTheme.typography.bodySmall,
                color = G.inkMuted,
            )
        }
    } else {
        CrispCard(padding = PaddingValues(0.dp)) {
            filteredLessons.forEachIndexed { idx, item ->
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Text(item.rule, style = SolTheme.typography.bodyMedium, color = G.ink)
                    if (item.negative.isNotBlank()) {
                        Text("避免：${item.negative}", style = SolTheme.typography.bodySmall, color = G.danger)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        TagPill(
                            if (item.isStandingRule) "常驻" else "按主题",
                            fg = if (item.isStandingRule) G.accent else G.inkMuted,
                            bg = if (item.isStandingRule) G.accentContainer else G.surfaceSubtle,
                        )
                        val (bandLabel, bandFg, bandBg) = when (item.decayBand) {
                            MemoryDecayBand.STRONG -> Triple("活跃", G.success, G.successTint)
                            MemoryDecayBand.FADING -> Triple("衰减", G.warning, G.warningTint)
                            MemoryDecayBand.FADED -> Triple("已淡", G.inkSubtle, G.surfaceSubtle)
                        }
                        TagPill(bandLabel, fg = bandFg, bg = bandBg)
                        if (item.scope.isNotBlank() && item.scope != "global") {
                            TagPill(item.scope, fg = G.inkMuted, bg = G.surfaceSubtle)
                        }
                        Spacer(Modifier.weight(1f))
                        CompactActionButton(
                            "删除",
                            enabled = runtimeReady && !busy,
                            onClick = {
                                busy = true
                                scope.launch {
                                    try {
                                        app.extensions.removeLesson(item.id)
                                        reloadAllNow()
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (e: Exception) {
                                        app.conversations.notify("删除失败：${e.message}")
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        )
                    }
                }
                if (idx != filteredLessons.lastIndex) Hairline()
            }
        }
    }

    SectionHeader("离线整理提案 · ${proposals.size}") {
        CompactActionButton(
            text = "立即整理",
            tonal = true,
            enabled = runtimeReady && !busy,
            onClick = {
                busy = true
                scope.launch {
                    try {
                        val result = app.extensions.runMemoryDream(force = true)
                        proposals = result.proposals.filter { it.isPending }
                        if (result.skipped) {
                            val reasonText = when (result.reason) {
                                "person_turn_running" -> "有会话正在运行"
                                "lock_busy" -> "已有整理任务在执行"
                                "daily_auto_cap" -> "今日已达到整理上限"
                                "min_hours_not_elapsed" -> "距上次整理间隔不足"
                                "insufficient_new_activity" -> "暂无足够新增记录"
                                else -> result.reason.ifBlank { "条件未满足" }
                            }
                            app.conversations.notify("已跳过本次整理：$reasonText")
                        } else if (!result.ok) {
                            app.conversations.notify("整理未完成：${result.reason.ifBlank { "请稍后重试" }}")
                        } else {
                            app.conversations.notify("整理完成，共 ${proposals.size} 条待审提案")
                        }
                    } catch (c: CancellationException) {
                        throw c
                    } catch (e: Exception) {
                        app.conversations.notify("整理失败：${e.message}")
                    } finally {
                        busy = false
                    }
                }
            },
        )
    }
    if (proposals.isEmpty()) {
        CrispCard {
            Text("暂无待审整理提案。点击「立即整理」执行零 Token 去重、归并、技能化与清理扫描。", style = SolTheme.typography.bodySmall, color = G.inkMuted)
        }
    } else {
        CrispCard(padding = PaddingValues(0.dp)) {
            proposals.forEachIndexed { idx, p ->
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TagPill(dreamKindLabel(p.kind), fg = G.accent, bg = G.accentContainer)
                        Text(
                            p.summary.ifBlank { p.reason.ifBlank { p.kind } },
                            style = SolTheme.typography.bodyMedium,
                            color = G.ink,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (!p.mergedText.isNullOrBlank()) {
                        Text(p.mergedText, style = SolTheme.typography.bodySmall, color = G.inkMuted, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        CompactActionButton(
                            "批准",
                            primary = true,
                            enabled = runtimeReady && !busy,
                            onClick = {
                                busy = true
                                scope.launch {
                                    try {
                                        app.extensions.approveDreamProposal(p.id)
                                        reloadAllNow()
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (e: Exception) {
                                        app.conversations.notify("批准失败：${e.message}")
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        )
                        CompactActionButton(
                            "忽略",
                            enabled = runtimeReady && !busy,
                            onClick = {
                                busy = true
                                scope.launch {
                                    try {
                                        app.extensions.dismissDreamProposal(p.id)
                                        reloadAllNow()
                                    } catch (c: CancellationException) {
                                        throw c
                                    } catch (e: Exception) {
                                        app.conversations.notify("忽略失败：${e.message}")
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        )
                    }
                }
                if (idx != proposals.lastIndex) Hairline()
            }
        }
    }

    if (addingOpen) {
        GaliaisSheet(onDismissRequest = { addingOpen = false }) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("新增长期经验", style = SolTheme.typography.titleMedium, color = G.ink, fontWeight = FontWeight.SemiBold)
                GaliaisTextField(
                    value = newRule,
                    onValueChange = { newRule = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("经验规则") },
                    placeholder = { Text("例如：优先使用零依赖原生实现") },
                    singleLine = false,
                )
                GaliaisTextField(
                    value = newNegative,
                    onValueChange = { newNegative = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("可选避免项") },
                    placeholder = { Text("例如：不要引入重型第三方依赖") },
                    singleLine = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SelectableChip("按主题注入", selected = newApplies == "on_topic", onClick = { newApplies = "on_topic" })
                    SelectableChip("常驻规则", selected = newApplies == "always", onClick = { newApplies = "always" })
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    CompactActionButton("取消", onClick = { addingOpen = false })
                    CompactActionButton(
                        "保存",
                        primary = true,
                        enabled = newRule.isNotBlank() && !busy,
                        onClick = {
                            busy = true
                            scope.launch {
                                try {
                                    app.extensions.addLesson(
                                        rule = newRule.trim(),
                                        negative = newNegative.trim().ifBlank { null },
                                        applies = newApplies,
                                    )
                                    newRule = ""
                                    newNegative = ""
                                    addingOpen = false
                                    reloadAllNow()
                                } catch (c: CancellationException) {
                                    throw c
                                } catch (e: Exception) {
                                    app.conversations.notify("保存失败：${e.message}")
                                } finally {
                                    busy = false
                                }
                            }
                        },
                    )
                }
            }
        }
    }
}

private fun dreamKindLabel(kind: String): String = when (kind) {
    "exact_copy", "near_duplicate" -> "去重"
    "work_state" -> "清理瞬态"
    "numbered_family" -> "同族归类"
    "legacy_tier" -> "降级常驻"
    "skillify" -> "建议技能化"
    "retire_unused" -> "淘汰闲置"
    else -> kind
}

/** 电脑操控 HMAC-SHA256 安全审计链（SEL）完整性状态卡。 */
@Composable
internal fun SelAuditIntegrityCard(
    integrity: PcAuditIntegrity?,
    runtimeReady: Boolean,
    verifying: Boolean,
    onVerify: () -> Unit,
) {
    CrispCard(padding = PaddingValues(12.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("哈希链审计校验", style = SolTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                    when {
                        integrity == null -> TagPill("待校验", fg = G.inkMuted, bg = G.surfaceSubtle)
                        integrity.verified -> TagPill("完整 · ${integrity.valid}/${integrity.total}", fg = G.success, bg = G.successTint)
                        integrity.tampered + integrity.chainBreaks + integrity.hmacMismatches == 0 ->
                            TagPill("异常 · ${integrity.errorCount.coerceAtLeast(1)} 处", fg = G.danger, bg = G.dangerTint)
                        else -> TagPill("异常 · ${integrity.tampered.coerceAtLeast(1)} 处", fg = G.danger, bg = G.dangerTint)
                    }
                }
                val summary = when {
                    integrity == null -> "HMAC-SHA256 防篡改审计链"
                    integrity.verified -> "链式签名与前序哈希校验通过"
                    integrity.tampered + integrity.chainBreaks + integrity.hmacMismatches == 0 ->
                        integrity.firstErrorReason.ifBlank { "审计校验失败，请检查日志文件与密钥" }
                    else -> buildString {
                        append("断链 ${integrity.chainBreaks} · 签名不匹配 ${integrity.hmacMismatches}")
                        if (integrity.firstErrorReason.isNotBlank()) append(" · ${integrity.firstErrorReason}")
                    }
                }
                Text(summary, style = SolTheme.typography.bodySmall, color = if (integrity?.verified == false) G.danger else G.inkMuted)
            }
            CompactActionButton(
                text = if (verifying) "校验中" else "校验",
                tonal = true,
                enabled = runtimeReady && !verifying,
                onClick = onVerify,
            )
        }
    }
}
