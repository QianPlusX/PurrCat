package com.galiais.agent.ui.files

import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Surface
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.galiais.agent.GaliaisApplication
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.CustomSyntaxLoader
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisAlertDialog
import com.galiais.agent.ui.GaliaisSheet
import com.galiais.agent.ui.GaliaisTextField
import com.galiais.agent.ui.Mono
import com.galiais.agent.ui.SyntaxHighlight
import com.galiais.agent.ui.TagPill
import com.galiais.agent.ui.galiaisTextFieldColors
import java.io.File

/** 声明式自定义语法规则管理面板（展示 10 种内置扩展语法 + 导入自定义 JSON 语法）。 */
@Composable
internal fun CustomSyntaxManagerSheet(
    app: GaliaisApplication,
    onDismiss: () -> Unit,
) {
    val syntaxDirs = remember(app) {
        listOf(
            File(app.filesDir, "syntaxes"),
            File(app.filesDir, "linux/home/agent/workspace/.galiais/syntaxes"),
        )
    }
    var grammars by remember { mutableStateOf(SyntaxHighlight.allCustomGrammars()) }
    var userIds by remember { mutableStateOf(SyntaxHighlight.userCustomGrammars().map { it.id }.toSet()) }
    var showImport by remember { mutableStateOf(false) }

    fun reload() {
        SyntaxHighlight.reloadCustomGrammars(syntaxDirs)
        grammars = SyntaxHighlight.allCustomGrammars()
        userIds = SyntaxHighlight.userCustomGrammars().map { it.id }.toSet()
    }

    GaliaisSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("声明式语法扩展 · ${grammars.size}", style = SolTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = G.ink, modifier = Modifier.weight(1f))
                CompactActionButton("导入 JSON", icon = GaliaisIcons.Upload, primary = true, onClick = { showImport = true })
            }
            Text("自动扫描 syntaxes/ 与工作区 .galiais/syntaxes/*.json，用户规则优先覆盖内置语言。", style = SolTheme.typography.labelSmall, color = G.inkMuted)
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                items(grammars, key = { it.id }) { g ->
                    val isUser = g.id in userIds
                    Surface(Modifier.fillMaxWidth(), shape = D.shape(8.dp), color = G.surfaceSubtle, border = BorderStroke(D.hairline, G.border)) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(g.name, style = SolTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = G.ink)
                                    TagPill(if (isUser) "自定义" else "内置扩展", fg = if (isUser) G.accent else G.inkMuted, bg = if (isUser) G.accentContainer else G.surface)
                                }
                                Text(
                                    "后缀：${g.extensions.joinToString(" ") { ".$it" }}" + if (g.lineComment != null) " · 注释 ${g.lineComment}" else "",
                                    style = SolTextRole.CodeCaption.style(), color = G.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (isUser) {
                                CompactActionButton("删除", danger = true, onClick = {
                                    syntaxDirs.forEach { d -> File(d, "${g.id}.json").delete() }
                                    reload()
                                    app.conversations.notify("已删除自定义语法 ${g.name}")
                                })
                            }
                        }
                    }
                }
            }
        }

        if (showImport) {
            var jsonInput by remember {
                mutableStateOf(
                    """{"id":"my_dsl","name":"MyDSL","extensions":["mydsl"],"lineComment":"//","keywords":["fn","let","return"],"types":["Int","Str"]}""",
                )
            }
            var err by remember { mutableStateOf<String?>(null) }
            GaliaisAlertDialog(
                onDismissRequest = { showImport = false },
                title = "导入声明式 JSON 语法",
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        GaliaisTextField(
                            value = jsonInput,
                            onValueChange = { jsonInput = it },
                            label = { Text("JSON 语法定义") },
                            maxLines = 10,
                            shape = D.fieldShape,
                            colors = galiaisTextFieldColors(),
                            textStyle = SolTheme.typography.bodySmall.copy(fontFamily = Mono),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        err?.let { Text(it, color = G.danger, style = SolTheme.typography.labelSmall) }
                    }
                },
                confirmButton = {
                    CompactActionButton("校验并保存", primary = true, onClick = {
                        runCatching {
                            val saved = CustomSyntaxLoader.saveUserGrammar(syntaxDirs.first(), jsonInput)
                            reload()
                            saved
                        }.onSuccess { g ->
                            showImport = false
                            app.conversations.notify("已加载语法：${g.name}")
                        }.onFailure { err = it.message ?: "语法 JSON 无效" }
                    })
                },
                dismissButton = { CompactActionButton("取消", ghost = true, onClick = { showImport = false }) },
            )
        }
    }

}
