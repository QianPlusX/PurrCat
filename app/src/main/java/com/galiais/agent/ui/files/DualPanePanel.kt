package com.galiais.agent.ui.files

import com.galiais.agent.ui.SolTheme
import com.galiais.agent.ui.Surface
import com.galiais.agent.ui.Text
import com.galiais.agent.ui.SolIcon
import com.galiais.agent.ui.ds.SolTextRole
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import com.galiais.agent.ui.AnimatedExpandable
import com.galiais.agent.ui.HeaderProgressSlot
import com.galiais.agent.engine.fs.FileRef
import com.galiais.agent.engine.fs.FileTab
import com.galiais.agent.engine.fs.formatFileSize
import com.galiais.agent.ui.CompactActionButton
import com.galiais.agent.ui.D
import com.galiais.agent.ui.G
import com.galiais.agent.ui.GaliaisIcons
import com.galiais.agent.ui.TagPill

/**
 * MT 风格双栏联动副窗口面板：
 * 展示对侧标签页目录，支持一键切换焦点、进入目录、同步路径、跨栏直传（复制/移动）及两栏文件夹对比。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DualPaneSecondaryStrip(
    app: GaliaisApplication,
    peerTab: FileTab,
    selectedCount: Int,
    reloadKey: Int,
    onFocusPeer: () -> Unit,
    onSyncPeerToCurrent: () -> Unit,
    onCopyToPeer: () -> Unit,
    onMoveToPeer: () -> Unit,
    onComparePanes: () -> Unit,
    onNavigatePeer: (String) -> Unit,
    onCloseDualPane: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(true) }
    val listing = rememberDirectoryListing(peerTab.path, reloadKey, peerTab.scope) { path ->
        path to app.fileManager.list(peerTab.scope, path).take(80)
    }

    Surface(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        shape = D.shape(12.dp),
        color = G.surfaceElevated,
        border = BorderStroke(D.borderWidth, G.accent.copy(alpha = 0.35f)),
    ) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TagPill("对侧窗口", fg = G.accent, bg = G.accentContainer)
                Text(
                    "${peerTab.scope.shortLabel} · ${peerTab.path}",
                    style = SolTextRole.CodeCaption.style(),
                    color = G.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).clickable { onFocusPeer() },
                )
                CompactActionButton(if (expanded) "收起" else "展开", onClick = { expanded = !expanded })
                CompactActionButton("关闭", onClick = onCloseDualPane)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                CompactActionButton("切为主栏", tonal = true, onClick = onFocusPeer)
                CompactActionButton("同步路径", onClick = onSyncPeerToCurrent)
                CompactActionButton("对比两栏", onClick = onComparePanes)
                if (selectedCount > 0) {
                    CompactActionButton("复制到对侧 · $selectedCount", primary = true, onClick = onCopyToPeer)
                    CompactActionButton("移动到对侧 · $selectedCount", tonal = true, onClick = onMoveToPeer)
                }
            }
            AnimatedExpandable(expanded) {
                HeaderProgressSlot(listing.loading)
                DirectoryListContent(listing, emptyText = null) { path, peerEntries, _ ->
                    val parentPath = FileRef(peerTab.scope, path).parentPath
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 156.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (path != parentPath && path != peerTab.scope.defaultRoot) {
                            item(key = "..") {
                                Row(
                                    modifier = Modifier.fillMaxWidth().clickable { onNavigatePeer(parentPath) }.padding(horizontal = 6.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    SolIcon(GaliaisIcons.Folder, contentDescription = null, tint = G.inkMuted, modifier = Modifier.size(14.dp))
                                    Text(".. 返回上级", style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                                }
                            }
                        }
                        if (peerEntries.isEmpty()) item {
                            Text("当前目录为空", style = SolTheme.typography.bodySmall, color = G.inkMuted)
                        }
                        items(peerEntries, key = { it.path }) { item ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (item.isDirectory) onNavigatePeer(item.path) else onFocusPeer()
                                    }
                                    .padding(horizontal = 6.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                SolIcon(
                                    if (item.isDirectory) GaliaisIcons.Folder else GaliaisIcons.File,
                                    contentDescription = null,
                                    tint = if (item.isDirectory) G.codex else G.inkMuted,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(item.name, style = SolTheme.typography.labelSmall, fontWeight = if (item.isDirectory) FontWeight.Medium else FontWeight.Normal, color = G.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                if (!item.isDirectory) {
                                    Text(formatFileSize(item.size), style = SolTextRole.CodeCaption.style(), color = G.inkMuted)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
