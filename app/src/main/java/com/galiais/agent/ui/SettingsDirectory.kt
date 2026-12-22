package com.galiais.agent.ui

import com.galiais.agent.BuildConfig
import com.galiais.agent.BuildConfig.APP_NAME

/** Stable targets identify a tab and a visible control. Navigation never changes a preference. */
internal enum class SettingsTarget(val route: String, val tab: Int, val label: String, vararg val aliases: String) {
    MODE("settings/runtime", 0, "运行模式", "免 Root", "PRoot", "切换模式"),
    DOWNLOAD("settings/runtime", 0, "下载与网络", "下载源", "镜像源", "下载镜像与代理", "IPv4 兼容模式", "npm Registry", "GitHub 镜像"),
    COMPONENTS("settings/runtime", 0, "运行组件", "组件版本"),
    KEEP_ALIVE("settings/runtime", 1, "启动与保活", "保活"),
    AUTO_START("settings/runtime", 1, "打开应用时自动启动", "自动启动"),
    KEEP_RUNNING("settings/runtime", 1, "关闭应用后保持运行", "后台运行", "低耗能", "熄屏"),
    STANDBY("settings/runtime", 1, "停止环境后保持常驻待命", "常驻待命", "待命"),
    BACKGROUND("settings/runtime", 1, "后台保活", "开机自启", "开机自动恢复", "省电", "幻影进程", "Doze", "WakeLock", "唤醒锁", "Cgroup"),
    STORAGE("settings/runtime", 2, "存储占用", "存储与维护", "清理缓存"),
    CHANNELS("settings/runtime", 2, "核心通道与 CLI 状态", "检查 Agent 更新", "CLI 更新", "重启生效", "Agent Hub"),
    DIAGNOSIS("settings/runtime", 2, "诊断与快捷维护", "运行环境自检"),
    RESET("settings/runtime", 2, "重置与删除", "重置运行环境", "重置工作区与会话", "删除当前环境"),
    EDITOR("settings/general", 0, "输入框与编辑器", "纯文本", "输入框", "启用纯文本编辑器", "输入语法高亮", "自动预览", "快捷格式工具栏", "显示快捷格式工具栏", "括号与引号自动配对"),
    MONOSPACE("settings/general", 0, "输入框使用等宽字体", "等宽字体"),
    WORD_COUNT("settings/general", 0, "显示字数与 Token 估算", "字数", "Token 估算"),
    ENTER("settings/general", 0, "Enter 直接发送", "回车发送"),
    DRAFT("settings/general", 0, "保留未发送草稿", "草稿"),
    SHADOW("settings/general", 0, "输入框阴影"),
    RENDER("settings/general", 0, "消息与内容渲染", "用户消息渲染"),
    RICH_TEXT("settings/general", 0, "助手回复富文本渲染", "富文本", "助手回复", "数学公式", "自动渲染数学公式", "对话内联可视化组件"),
    STREAM("settings/general", 0, "流式输出动效", "流式", "输出速度", "输出动画效果"),
    HAPTICS("settings/general", 0, "流式输出微触觉", "微触觉", "振动反馈"),
    FILTER("settings/general", 0, "会话筛选方式", "会话筛选", "标签栏", "下拉菜单"),
    ANCHOR_TOP("settings/general", 0, "提问置顶流式阅读", "提问置顶", "流式阅读"),
    FOLLOW("settings/general", 0, "自动跟随新消息", "自动跟随", "自动滚动"),
    THINKING("settings/general", 0, "默认展开执行过程", "执行过程"),
    USAGE_RING("settings/general", 0, "显示上下文用量环", "用量环"),
    CWD("settings/workspace", 0, "默认工作区", "默认目录", "工作目录", "默认 Linux 工作目录", "cwd"),
    WRAP("settings/workspace", 0, "工作区文件自动换行", "自动换行", "文件编辑", "折行"),
    INDENT("settings/workspace", 0, "编辑器缩进宽度", "缩进", "Tab 宽度"),
    DELEGATE("settings/workspace", 0, "允许跨 Agent 委派", "跨 Agent", "委派"),
    SUBAGENT("settings/workspace", 0, "默认子代理和模型", "默认子代理"),
    SUMMARY("settings/workspace", 0, "推理摘要", "思考摘要"),
    SOUND("settings/island", 0, "审批与提问提示音", "提示音", "审批提示音", "提问提示音", "轻提示音"),
    NOTIFICATIONS("settings/island", 0, "灵动岛与实况通知", "显示与场景", "展示场景", "显示模式", "启用灵动岛与实况通知"),
    BUBBLES("settings/island", 0, "Android 系统悬浮气泡", "后台 Agent 悬浮气泡", "启用后台 Agent 悬浮气泡", "气泡"),
    ADAPTATION("settings/island", 1, "设备适配状态", "预览与适配", "通知权限"),
    PREVIEW("settings/island", 1, "外观预览与即时测试", "灵动岛预览"),
    DISPLAY("settings/mobileuse", 0, "作用屏幕", "独立副屏", "副屏", "主屏", "控制当前屏幕", "Mobile Use"),
    DRIVER("settings/mobileuse", 0, "驱动与权限", "Shizuku", "无障碍"),
    ABILITIES("settings/mobileuse", 1, "能力权限", "能力与策略", "手机权限"),
    LAUNCH_APP("settings/mobileuse", 1, "自动启动应用与浏览器"),
    DEVICE_CONTROL("settings/mobileuse", 1, "设备与系统设置"),
    APP_CONTROL("settings/mobileuse", 1, "应用生命周期管理"),
    READ_NOTIFICATIONS("settings/mobileuse", 1, "读取与回复通知"),
    READ_SMS("settings/mobileuse", 1, "读取短信"),
    SEND_SMS("settings/mobileuse", 1, "发送短信"),
    CONTACTS("settings/mobileuse", 1, "通讯录管理"),
    CALLS("settings/mobileuse", 1, "通话记录与拨号"),
    MEDIA("settings/mobileuse", 1, "日历与媒体库"),
    LOCATION("settings/mobileuse", 1, "读取设备定位"),
    AUTO_GRANT("settings/mobileuse", 1, "自动授予已开能力权限"),
    CONFIRM_SENSITIVE("settings/mobileuse", 1, "敏感写入与外发二次确认"),
    HOST_SHELL("settings/mobileuse", 1, "执行系统命令", "Android 命令", "系统命令", "host shell"),
    POLICY("settings/mobileuse", 1, "驱动与安全策略", "安全策略", "首选驱动", "敏感界面策略"),
    OVERLAY_STOP("settings/mobileuse", 1, "显示悬浮急停按钮", "悬浮按钮", "急停按钮"),
    RECIPIENTS("settings/mobileuse", 1, "外发号码白名单", "短信白名单", "白名单"),
    BLOCKED_APPS("settings/mobileuse", 1, "禁止访问应用", "黑名单", "应用黑名单"),
    SENSITIVE_APPS("settings/mobileuse", 1, "敏感应用确认名单", "敏感应用"),
    CHECK("settings/mobileuse", 2, "连接检查", "检查截屏与控件", "检查与记录"),
    AUDIT("settings/mobileuse", 2, "操作记录", "手机操作记录", "操控记录"),
    WEB("settings/mobile-server", 0, "Web 工作台", "LAN 工作台", "Web 端口", "Web 配对码"),
    READ_ONLY("settings/mobile-server", 0, "只读保护模式", "只读模式"),
    SHARE("settings/mobile-server", 1, "分享与投递", "快传", "扫码快传", "文件分享"),
    INBOX("settings/mobile-server", 1, "来宾投递箱", "投递箱", "投递"),
    MCP("settings/mobile-server", 2, "MCP 服务", "MCP Server", "MCP 服务器", "监听端口", "允许局域网设备访问"),
    MCP_BALL("settings/mobile-server", 2, "后台保活悬浮球", "悬浮球"),
    MCP_PATH("settings/mobile-server", 2, "路径 ACL 规则", "ACL", "路径 ACL", "路径规则"),
    MCP_AUTH("settings/mobile-server", 2, "多客户端认证 Token", "Bearer", "Bearer Token", "启用 Bearer Token 认证", "客户端令牌"),
    MCP_TOOLS("settings/mobile-server", 2, "MCP 工具开放范围", "工具开放范围"),
    MCP_AUDIT("settings/mobile-server", 2, "实时调用审计日志", "调用审计", "审计日志"),
    BUILD("settings/selfbuild", 0, "构建配置", "构建与权限", "启用本机构建与更新"),
    BUILD_PERMISSIONS("settings/selfbuild", 0, "构建与安装权限", "构建权限", "允许 Agent 触发编译", "允许 Agent 触发安装", "编译前运行单元测试"),
    BUILD_HEALTH("settings/selfbuild", 0, "启动健康检查与自动回滚", "启动检查", "启动健康检查", "自动回滚"),
    BUILD_PARAMS("settings/selfbuild", 0, "构建与启动检查参数", "快速构建", "自定义超时秒数", "附加 Gradle 参数"),
    BUILD_PATH("settings/selfbuild", 0, "工具链与目录路径", "签名配置", "签名配置文件路径", "JDK 路径", "Android SDK 目录", "JDK 17 目录", "aapt2 路径"),
    BUILD_ACTIONS("settings/selfbuild", 1, "检查与执行", "工具链与操作", "工具链检查", "手动构建", "工具链检查与手动操作", "仅构建独立会话界面"),
}

internal data class SettingsSearchEntry(
    val route: String,
    val title: String,
    val section: String,
    val keywords: List<String>,
    val target: SettingsTarget? = null,
) {
    val destination: String get() = target?.let { "$route?focus=${it.name}" } ?: route
}

internal val settingsSearchCatalog = listOf(
    SettingsSearchEntry("settings/runtime", "运行环境", "运行环境", listOf(
        "本地运行", "本地运行环境", "runtime", "Ubuntu", "Linux", "Root", "PRoot", "免 Root", "Agent Hub", "启动", "停止", "重启", "后台运行", "保活", "低耗能", "熄屏", "省电", "幻影进程", "cgroup", "Doze", "开机自启", "WakeLock", "ADB", "存储", "重置",
    )),
    SettingsSearchEntry("settings/agents", "Agent 管理", "模型与 Agent", listOf(
        "agent", "智能体", "安装", "更新", "Codex", "Claude Code", "Gemini", "Antigravity", "Pi", "OpenCode", "OMP", "oh-my-pi", "网页搜索", "web search", "模型", "默认",
    )),
    SettingsSearchEntry("settings/providers", "服务商与模型", "模型与 Agent", listOf(
        "服务商", "provider", "API", "Key", "OpenAI", "Claude", "Anthropic", "Gemini", "路由", "代理", "接口", "密钥", "订阅", "账号", "模型", "计费",
    )),
    SettingsSearchEntry("settings/clones", "Agent 分身", "模型与 Agent", listOf(
        "Agent 克隆分身", "clone", "profile", "克隆", "分身", "隔离", "套装", "跨环境会话", "复制会话", "Codex", "Claude", "Antigravity", "Pi", "OpenCode", "OMP", "沙箱",
    )),
    SettingsSearchEntry("settings/extensions", "资源库", "模型与 Agent", listOf(
        "extension", "MCP", "技能", "Skill", "插件", "plugin", "Hook", "子代理", "subagent", "指令", "instruction", "工具",
    )),
    SettingsSearchEntry("settings/usage", "用量与费用", "模型与 Agent", listOf(
        "用量中心", "usage", "token", "cost", "用量", "费用", "估算", "请求", "统计", "会话", "账单",
    )),
    SettingsSearchEntry("settings/general", "对话与输入", "对话与外观", listOf(
        "常规", "general", "editor", "编辑器", "纯文本", "Markdown", "实时预览", "助手", "富文本", "渲染", "输入", "卡片", "流式",
    )),
    SettingsSearchEntry("settings/theme", "主题与外观", "对话与外观", listOf(
        "theme", "appearance", "dark", "light", "默认主题", "线团猫", "yuidot", "猫爪线迹", "奶白纸", "可可夜", "插画", "主题预览", "桌面快捷方式", "深色", "暗黑", "浅色", "字体", "字号", "圆角", "柔和底栏", "用户消息样式", "对比度", "配色", "颜色", "行内代码", "链接颜色", "链接样式", "阴影",
    ) + if (BuildConfig.DESIGN_TOOLS) listOf("组件库", "图标图鉴") else emptyList()),
    SettingsSearchEntry("settings/island", "通知与灵动岛", "对话与外观", listOf(
        "灵动岛与实况通知", "island", "dynamic", "live", "update", "capsule", "灵动岛", "超级岛", "流体云", "原子岛", "实况通知", "焦点通知", "胶囊", "悬浮", "Now Bar", "Flyme", "HyperOS", "ColorOS", "OriginOS",
    )),
    SettingsSearchEntry("settings/workspace", "工作区与文件", "工作区与协作", listOf(
        "工作区与会话", "workspace", "session", "cwd", "目录", "工作目录", "跨 Agent", "委派", "会话", "归档", "推理摘要",
    )),
    SettingsSearchEntry("settings/bots", "Bot 中心", "工作区与协作", listOf(
        "Bot", "机器人", "群聊", "私聊", "接力", "定时", "汇总",
    )),
    SettingsSearchEntry("settings/superagent", "Super Agent 编排", "工作区与协作", listOf(
        "Super-Agent 编排", "superagent", "orchestration", "worker", "多智能体", "并行", "任务", "委派", "协作", "编排",
    )),
    SettingsSearchEntry("settings/mobileuse", "手机操控", "设备与连接", listOf(
        "mobile", "phone", "Android", "Root", "Shizuku", "无障碍", "accessibility", "手机操控", "权限", "自动化", "急停",
    )),
    SettingsSearchEntry("settings/computeruse", "电脑操控", "设备与连接", listOf(
        "Computer Use", "键鼠", "电脑遥控", "computer", "desktop", "PC", "USB", "局域网", "SSH", "公网", "中继", "配对", "配对令牌", "远程控制", "权限", "急停",
        "安全护栏", "防误擦", "命令规则", "自定义命令", "白名单", "命令拦截", "rm -rf", "mkfs", "wipefs",
    )),
    SettingsSearchEntry("settings/remote", "连接桌面 Agent", "设备与连接", listOf(
        "连接电脑桌面端", "桌面", "电脑", "远连", "扫码", "二维码", "QR", "remote", "CCR", "WebSocket", "Codex", "Claude", "Antigravity", "同账号",
    )),
    SettingsSearchEntry("settings/mobile-server", "Web 与 MCP 服务", "设备与连接", listOf(
        "移动服务器", "MCP", "server", "Web", "LAN", "局域网", "分享", "快传", "投递箱", "扫码快传", "剪贴板", "ACL", "Token", "Bearer", "Web工作台", "文件管理",
    )),
    SettingsSearchEntry("settings/linux-envs", LINUX_MANAGEMENT_TITLE, "Linux 与开发", listOf(
        "多 Linux", "多 Linux 环境", "Linux 环境", "多发行版管理", "切换发行版", "发行版管理", "linux", "distro", "发行版", "环境配方", "存储空间", "Ubuntu", "Debian", "Alpine", "musl", "Arch", "Fedora", "Kali", "openSUSE", "Void",
        "OCI", "Docker", "Tar", "RootFS", "快照", "备份", "挂载", "Bind Mount", "sdcard", "shared", "换源", "TUNA", "包管理", "apt", "apk", "pacman", "dnf", "cgroup", "USB", "GPU", "PRoot", "chroot",
    )),
    SettingsSearchEntry("settings/env", "环境变量与 Git", "Linux 与开发", listOf(
        "环境中心", "environment", "env", "PATH", "变量", "别名", "alias", "Git", ".env", "工具链路径",
    )),
    SettingsSearchEntry("settings/toolchains", "工具链", "Linux 与开发", listOf(
        "工具链中心", "toolchain", "APT", "编译器", "compiler", "SDK", "依赖", "dependency", "Ubuntu", "交叉编译", "Java", "Kotlin", "Node", "Python", "Rust",
    )),
    SettingsSearchEntry("settings/selfbuild", "本机构建 APK", "Linux 与开发", listOf(
        "APK", "build", "compile", "signing", "编译", "构建", "签名", "ARM64", "工具链", "自更新", "看门狗",
    )),
    SettingsSearchEntry("settings/magpie", "magpie 网关", "Linux 与开发", listOf(
        "magpie", "gateway", "网关", "聚合", "模型池", "订阅池", "网页控制台", "3425", "3430", "本地网关", "OpenAI", "Claude", "Gemini",
    )),
    SettingsSearchEntry("settings/debug", "调试工具箱", "Linux 与开发", listOf(
        "debug", "devtools", "toolbox", "调试", "工具箱", "体检", "诊断", "logcat", "日志", "dmesg", "journalctl", "EventLog",
        "进程", "端口", "服务", "网络", "DNS", "TCP", "TLS", "HTTP", "电池", "电流", "功耗", "刷新率", "HUD",
        "抓包", "Wiretap", "RPC", "MCP", "UI树", "getprop", "ADB", "CDP", "浏览器", "Docker", "缓存",
        "Android", "Linux", "Windows", "macOS", "SSH",
    )),
    SettingsSearchEntry("settings/about", "关于 $APP_NAME", "关于", listOf(
        "about", "version", "版本", APP_NAME, "开源", "许可", "license",
    )),
)
internal val settingsHomeGroups = settingsSearchCatalog
    .filterNot { it.route == "settings/runtime" || it.route == "settings/about" }
    .groupBy { it.section }

private fun String.searchKey() = filterNot { it.isWhitespace() || it == '-' }.lowercase()
private val sshQueries = setOf("ssh", "ssh工作台", "终端", "sftp", "terminal", "隧道", "tunnel", "文件传输")
internal fun settingsSshHint(query: String): Boolean = query.searchKey() in sshQueries

internal fun settingsTargetFor(route: String, focus: String?): SettingsTarget? =
    SettingsTarget.entries.firstOrNull { it.route == route && it.name == focus }

private class IndexedTarget(val target: SettingsTarget) {
    val label = target.label.searchKey()
    val aliases = target.aliases.map { it.searchKey() }
}

private class IndexedSettingsPage(val page: SettingsSearchEntry) {
    val title = page.title.searchKey()
    val section = page.section.searchKey()
    val keywords = page.keywords.map { it.searchKey() }
    val controls = SettingsTarget.entries.filter { it.route == page.route }.map(::IndexedTarget)
}

private val searchIndex = settingsSearchCatalog.map(::IndexedSettingsPage)

internal fun searchSettingsDestinations(query: String): List<SettingsSearchEntry> {
    val key = query.searchKey()
    if (key.isEmpty()) return emptyList()
    return searchIndex.mapNotNull { index ->
        val entry = index.page
        val exact = index.controls.firstOrNull { it.label == key || key in it.aliases }
        val match = exact ?: index.controls.firstOrNull { key.length >= 2 && key in it.label }
        val rank = when {
            index.title == key -> 0
            // Bare MCP historically leads to installed extensions. MCP 服务 opens the server tab.
            key == "mcp" && entry.route == "settings/extensions" -> 1
            exact != null -> 2
            key in index.title -> 3
            key in index.keywords -> 4
            match != null -> 5
            index.keywords.any { key in it } -> 6
            key in index.section -> 7
            else -> return@mapNotNull null
        }
        rank to if (match == null || rank == 0) entry else entry.copy(target = match.target)
    }.sortedWith(compareBy({ it.first }, {
        if (it.second.route == "settings/agents" || it.second.route == "settings/superagent") 0 else 1
    })).map { it.second }
}
