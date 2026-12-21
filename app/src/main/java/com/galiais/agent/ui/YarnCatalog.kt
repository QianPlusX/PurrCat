package com.galiais.agent.ui

import com.galiais.agent.BuildConfig.APP_NAME
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private const val AGENTS = "Agent"

private val badgeSamples = listOf(
    "codex" to "Codex", "claude" to "Claude", "antigravity" to "Antigravity",
    "pi" to "Pi", "omp" to "OMP", "gemini" to "Gemini", "opencode" to "OpenCode",
    "qwen" to "Qwen", "goose" to "Goose", "aider" to "Aider", "custom" to "自定义",
)

/** 仅从预览打开，切换分组时按需读取对应的图形。 */
@Composable
internal fun YarnCatalog() {
    val sections = remember { YarnCatalogIcon.entries.groupBy { it.section } }
    val order = remember(sections) { sections.keys.toList() + AGENTS }
    var selected by rememberSaveable { mutableStateOf(order.first()) }
    val shape = D.shape(20.dp)
    Column(
        Modifier.fillMaxWidth().background(G.canvas, shape).border(1.dp, G.borderStrong, shape).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            YarnWordmark(Modifier.weight(1f))
            Text("${YarnCatalogIcon.entries.size} 枚图标", style = SolTheme.typography.labelMedium, color = G.inkMuted)
        }
        GaliaisScrollableTabBar(
            options = remember(order) { order.map { it to it } },
            selected = selected,
            onSelect = { selected = it },
        )
        KeepAliveTabHost(selected, tabOrder = order, modifier = Modifier.fillMaxWidth()) { section ->
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                if (section == AGENTS) {
                    for ((id, name) in badgeSamples) {
                        Column(Modifier.width(90.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            YarnAgentBadge(id, if (id == "custom") APP_NAME else name, 40.dp, Modifier.clearAndSetSemantics {})
                            Caption(name)
                        }
                    }
                } else {
                    for (item in sections[section].orEmpty()) {
                        Column(Modifier.width(68.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            SolIcon(item.original(), null, Modifier.size(24.dp), tint = G.ink)
                            Caption(item.label)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Caption(text: String) {
    Text(
        text, style = SolTheme.typography.labelSmall, color = G.inkMuted,
        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp),
    )
}

internal enum class YarnCatalogIcon(
    val label: String,
    val section: String,
    val original: () -> ImageVector,
) {
    Comments("会话", "常用", { GaliaisIcons.Comments }),
    Terminal("终端", "常用", { GaliaisIcons.Terminal }),
    Folders("文件管理", "常用", { GaliaisIcons.Folders }),
    Gear("设置", "常用", { GaliaisIcons.Gear }),
    Search("搜索", "常用", { GaliaisIcons.Search }),
    Add("新增", "常用", { GaliaisIcons.Add }),
    Close("关闭", "常用", { GaliaisIcons.Close }),
    Check("确认", "常用", { GaliaisIcons.Check }),
    Sparkles("闪光", "常用", { GaliaisIcons.Sparkles }),
    Send("发送", "常用", { GaliaisIcons.Send }),
    Stop("停止", "常用", { GaliaisIcons.Stop }),
    Pause("暂停", "常用", { GaliaisIcons.Pause }),
    Play("播放", "常用", { GaliaisIcons.Play }),
    Bot("助手", "常用", { GaliaisIcons.Bot }),
    MoreHoriz("更多", "常用", { GaliaisIcons.MoreHoriz }),
    Refresh("刷新", "常用", { GaliaisIcons.Refresh }),
    Info("信息", "常用", { GaliaisIcons.Info }),
    Palette("调色板", "常用", { GaliaisIcons.Palette }),
    Bookmark("书签", "常用", { GaliaisIcons.Bookmark }),
    Star("星标", "常用", { GaliaisIcons.Star }),
    Thumbtack("置顶", "常用", { GaliaisIcons.Thumbtack }),
    Paperclip("附件", "常用", { GaliaisIcons.Paperclip }),
    Brain("记忆", "常用", { GaliaisIcons.Brain }),
    Users("群组协作", "常用", { GaliaisIcons.Users }),
    ArrowBack("返回", "导航", { GaliaisIcons.ArrowBack }),
    ArrowForward("前进", "导航", { GaliaisIcons.ArrowForward }),
    ExternalLink("外部打开", "导航", { GaliaisIcons.ExternalLink }),
    ChevronUp("收起", "导航", { GaliaisIcons.ChevronUp }),
    ChevronDown("展开", "导航", { GaliaisIcons.ChevronDown }),
    ChevronLeft("上一项", "导航", { GaliaisIcons.ChevronLeft }),
    ChevronRight("下一项", "导航", { GaliaisIcons.ChevronRight }),
    ArrowUp("向上", "导航", { GaliaisIcons.ArrowUp }),
    ArrowDown("向下", "导航", { GaliaisIcons.ArrowDown }),
    ArrowLeft("向左", "导航", { GaliaisIcons.ArrowLeft }),
    ArrowRight("向右", "导航", { GaliaisIcons.ArrowRight }),
    SwapHoriz("交换", "导航", { GaliaisIcons.SwapHoriz }),
    Undo("撤销", "导航", { GaliaisIcons.Undo }),
    Redo("重做", "导航", { GaliaisIcons.Redo }),
    History("历史", "导航", { GaliaisIcons.History }),
    ListView("列表", "导航", { GaliaisIcons.ListView }),
    LayoutGrid("网格", "导航", { GaliaisIcons.LayoutGrid }),
    Filter("筛选", "导航", { GaliaisIcons.Filter }),
    File("文件", "文件", { GaliaisIcons.File }),
    FileLines("文档", "文件", { GaliaisIcons.FileLines }),
    FilePlus("新建文件", "文件", { GaliaisIcons.FilePlus }),
    FileMinus("删除文件", "文件", { GaliaisIcons.FileMinus }),
    FilePen("编辑文件", "文件", { GaliaisIcons.FilePen }),
    FileDiff("文件差异", "文件", { GaliaisIcons.FileDiff }),
    FilePdf("PDF文档", "文件", { GaliaisIcons.FilePdf }),
    FileCode("代码文件", "文件", { GaliaisIcons.FileCode }),
    FileSpreadsheet("表格文件", "文件", { GaliaisIcons.FileSpreadsheet }),
    FileWord("文字文档", "文件", { GaliaisIcons.FileWord }),
    FileZipper("压缩包", "文件", { GaliaisIcons.FileZipper }),
    Music("音频", "文件", { GaliaisIcons.Music }),
    Film("视频", "文件", { GaliaisIcons.Film }),
    Folder("文件夹", "文件", { GaliaisIcons.Folder }),
    FolderPlus("新建目录", "文件", { GaliaisIcons.FolderPlus }),
    FolderSearch("搜索目录", "文件", { GaliaisIcons.FolderSearch }),
    Image("图片", "文件", { GaliaisIcons.Image }),
    Archive("归档", "文件", { GaliaisIcons.Archive }),
    Download("下载", "文件", { GaliaisIcons.Download }),
    Upload("上传", "文件", { GaliaisIcons.Upload }),
    Share("分享", "文件", { GaliaisIcons.Share }),
    Trash("删除", "文件", { GaliaisIcons.Trash }),
    GitBranch("分支", "文件", { GaliaisIcons.GitBranch }),
    Code("代码", "编辑", { GaliaisIcons.Code }),
    AtSign("提及", "编辑", { GaliaisIcons.AtSign }),
    Slash("斜杠", "编辑", { GaliaisIcons.Slash }),
    Quote("引用", "编辑", { GaliaisIcons.Quote }),
    Edit("编辑", "编辑", { GaliaisIcons.Edit }),
    Copy("复制", "编辑", { GaliaisIcons.Copy }),
    ClipboardPaste("粘贴", "编辑", { GaliaisIcons.ClipboardPaste }),
    Scissors("剪切", "编辑", { GaliaisIcons.Scissors }),
    Eraser("橡皮擦", "编辑", { GaliaisIcons.Eraser }),
    WrapText("自动换行", "编辑", { GaliaisIcons.WrapText }),
    FontSize("字号", "编辑", { GaliaisIcons.FontSize }),
    Eye("显示", "编辑", { GaliaisIcons.Eye }),
    EyeOff("隐藏", "编辑", { GaliaisIcons.EyeOff }),
    Layers("图层", "编辑", { GaliaisIcons.Layers }),
    Link("链接", "编辑", { GaliaisIcons.Link }),
    Compress("压缩", "编辑", { GaliaisIcons.Compress }),
    Sliders("参数调节", "编辑", { GaliaisIcons.Sliders }),
    Server("服务器", "设备", { GaliaisIcons.Server }),
    Database("数据库", "设备", { GaliaisIcons.Database }),
    Cubes("容器环境", "设备", { GaliaisIcons.Cubes }),
    Hammer("构建", "设备", { GaliaisIcons.Hammer }),
    PuzzlePiece("插件", "设备", { GaliaisIcons.PuzzlePiece }),
    Bug("调试", "设备", { GaliaisIcons.Bug }),
    Cpu("处理器", "设备", { GaliaisIcons.Cpu }),
    Smartphone("手机", "设备", { GaliaisIcons.Smartphone }),
    Monitor("电脑", "设备", { GaliaisIcons.Monitor }),
    Keyboard("键盘", "设备", { GaliaisIcons.Keyboard }),
    SplitVertical("上下分屏", "设备", { GaliaisIcons.SplitVertical }),
    SplitHorizontal("左右分屏", "设备", { GaliaisIcons.SplitHorizontal }),
    Maximize("最大化", "设备", { GaliaisIcons.Maximize }),
    Minimize("最小化", "设备", { GaliaisIcons.Minimize }),
    Sun("亮度", "设备", { GaliaisIcons.Sun }),
    Moon("深色模式", "设备", { GaliaisIcons.Moon }),
    Volume("音量", "设备", { GaliaisIcons.Volume }),
    VolumeMute("静音", "设备", { GaliaisIcons.VolumeMute }),
    Wifi("无线网络", "设备", { GaliaisIcons.Wifi }),
    Cloud("云同步", "设备", { GaliaisIcons.Cloud }),
    Plug("插头", "设备", { GaliaisIcons.Plug }),
    Wrench("工具", "设备", { GaliaisIcons.Wrench }),
    Globe("网络", "设备", { GaliaisIcons.Globe }),
    TunnelLink("隧道", "设备", { GaliaisIcons.TunnelLink }),
    QrCode("二维码", "设备", { GaliaisIcons.QrCode }),
    Key("密钥", "设备", { GaliaisIcons.Key }),
    Clock("时钟", "状态", { GaliaisIcons.Clock }),
    Activity("活动", "状态", { GaliaisIcons.Activity }),
    BarChart("图表", "状态", { GaliaisIcons.BarChart }),
    AlertTriangle("警告", "状态", { GaliaisIcons.AlertTriangle }),
    ShieldCheck("安全", "状态", { GaliaisIcons.ShieldCheck }),
    BookOpen("手册", "状态", { GaliaisIcons.BookOpen }),
    ListCheck("清单", "状态", { GaliaisIcons.ListCheck }),
    Lightbulb("灵感", "状态", { GaliaisIcons.Lightbulb }),
    Bell("通知", "状态", { GaliaisIcons.Bell }),
    CheckCircle("成功", "状态", { GaliaisIcons.CheckCircle }),
    XCircle("失败", "状态", { GaliaisIcons.XCircle }),
    MinusCircle("移除", "状态", { GaliaisIcons.MinusCircle }),
    CirclePending("待处理", "状态", { GaliaisIcons.CirclePending }),
    PowerOff("电源", "状态", { GaliaisIcons.PowerOff }),
    Gauge("运行监控", "状态", { GaliaisIcons.Gauge }),
    Lock("锁定", "状态", { GaliaisIcons.Lock }),
    LockOpen("已解锁", "状态", { GaliaisIcons.LockOpen }),
    CircleQuestion("帮助提问", "状态", { GaliaisIcons.CircleQuestion }),
}
