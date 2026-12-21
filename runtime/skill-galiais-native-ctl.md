---
name: galiais-native-ctl
description: PurrCat 原生控制命令。支持 Android Root 与 Shizuku 命令、手机与电脑操控、跨 Agent 委派、构建 APK、管理插件与工具链。
---

# PurrCat 宿主控制命令

`galiais` 已加入 `PATH`，通过 `~/.galiais/run/plugin-ctl.sock` 连接本地控制服务。优先使用 `run_command`、`Bash` 或 `shell` 调用。

## Android 系统命令

- 先运行 `galiais mobile status` 或调用 `galiais_ctl` 的 `mobileStatus`。检查 `hostShell.ready`、`backend`、`uid`、`root`、`approvalRequired` 和 `reason`。顶层 `ready` 只反映手机操控状态，`hostHealth` 只检查服务。
- 当前 Linux 环境与 Android 宿主权限独立。`linuxRuntime.hubUid` 是 Linux 控制服务的 UID。终端的 `id` 和 Linux 运行模式都不能证明 Android 已授权。
- 用户需在「设置 → 手机操控 → 能力与策略」中开启「执行系统命令」（主屏与独立副屏均可使用）。Root 驱动可直接执行 Android Root 命令。Shizuku 以授权 UID 执行，通常为 Shell 用户 2000。只有 UID 0 才是 Root。无障碍服务不支持系统命令。
- 已获授权时，用 `galiais mobile host --json '{"operation":"shell","command":"id"}'` 查看 Android 身份。等价工具调用为 `galiais_ctl`，参数为 `{"action":"mobileHost","params":{"operation":"shell","command":"id"}}`。检查返回的 `scope`、`exitCode` 和 `output`。
- `operation` 支持 `shell`、`logcat`、`settings_get`、`settings_put`、`getprop`、`setprop`、`dumpsys` 和 `ps`。命令超时 `timeoutSec` 默认为 20 秒，可设为 1 至 90 秒。
- 遵守用户授权、审批和急停。遇到拒绝或权限变化时停止操作，按 `reason` 提示用户。不要切换通道规避限制。电脑命令用 `pcShell`。运行 `galiais actions` 查看动作名。

## 1. 跨 Agent 委派
- **直接运行**。配合 `run_command` 可在后台唤醒。
  `galiais delegate run --agent codex --model gpt-6-astra --effort xhigh --desc "审查改动" --task-file /tmp/review-prompt.md`
- **并行委派多个子任务**
  - 启动并返回 `jobId`：`galiais delegate start --agent codex --model gpt-6-astra --effort xhigh --task "..."`
  - 等待结果。设 `--timeout 0` 可持续等待，也可分段等待：`galiais delegate wait --job <jobId> --timeout 0`
  - 查询状态和列表。支持跨会话、跨 Agent 读取，`--mine` 仅看当前会话：`galiais delegate status --job <jobId>` / `galiais delegate list`
- 长提示词请用 `--task-file <path>` 或 `--stdin`，避免 shell 转义问题。

## 2. 跨会话读取
- 支持短链 `sb://s/agy/<id>` 与长链 `galiais://session/<engine>/<sessionId>`
- **列出所有引擎会话及其链接**：
  `galiais session list [--agent antigravity|codex|claude] [--query 关键词] [--limit 30]`
- Antigravity、Codex 和 Claude 可互读会话，支持 8 位短链前缀。
  `galiais session read "sb://s/agy/<id>" [--tail 24] [--offset N --limit N] [--max-chars 32000] [--query 关键词] [--include-tools] [--include-thoughts]`
- 当用户在消息中粘贴 `sb://s/...` 或 `galiais://session/...` 链接时，优先直接执行上述命令拉取对应会话记录，无需手动翻找磁盘文件。

## 3. 本机构建 APK 与回滚
- `galiais self-build status`
- `galiais self-build build-and-apply`（默认 `release` 正式发布签名，也支持 `--variant debug`）
- `galiais self-build build` / `galiais self-build rollback`

## 4. 插件管理、设备操控和工具链
- 健康检查：`galiais health`
- 插件管理：`galiais plugin list | read <id> | validate --json-file ... | apply --json-file ... | reload [id] | test --json ... | rollback --id <id>`
- 手机操控（全手机能力 + 用户分层授权）：
  - 先用 `galiais mobile status` 查看 `capabilities` 矩阵、`controlDaemonConnected`（Root/Shizuku 零子进程常驻 Binder 极速引擎）、`hostShell`、驱动状态与权限开关（chroot 自动优先 Root 零手动直启；PRoot 优先 Shizuku → 无障碍 + Android 原生权限）。
  - 高效组合交互：
    - 一站式感知：`galiais mobile observe --json '{"includeUiTree":true,"includeScreenshot":false,"diff":true}'`（单次返回前台应用、锁屏状态、增量 UI 树含 `hintText`/`stateDescription`、可选标注截屏与活跃通知数）。
    - 多步原子编排：`galiais mobile batch --json '{"steps":[{"action":"app","params":{"operation":"launch","name":"设置"}},{"action":"tap","params":{"text":"网络","waitMs":4000}},{"action":"observe"}]}'`（最多 15 步，每步仍遵守全部安全策略）。
    - 智能点击与输入：`tap` 支持 `waitMs` 等待元素出现、`scrollIfNotFound:true` 自动滚动查找、`hint` 匹配输入框占位符；`type` 支持先按 `hint`/`targetText`/`resourceId`/`nodeIndex` 自动聚焦再清空输入并提交。
    - 异步事件等待：`sms.wait_otp` 实时等待新验证码短信/通知到达；`notification.wait` 实时等待目标应用新通知。
  - 视觉与基础交互：`galiais mobile screenshot | ui-tree | tap --json '{"x":500,"y":800}' | swipe --json '...' | type --json '{"text":"..."}' | key --json '{"key":"back"}'`
    - 截图自动落盘至 `imagePath`，直接用原生 `read_file` 查看图片，避免在 JSON 中嵌入大型图片。
  - 零手动打开应用与浏览器：`galiais mobile intent --json '{"operation":"browser","url":"https://example.com"}'` 或 `galiais mobile app --json '{"operation":"launch","name":"Chrome","url":"https://..."}'`（Root/Shizuku 走 `am start -W` 后台直启，独立副屏模式也可直接拉起浏览器网页）。
  - 整机通信、数据与深度系统管理（遵守用户独立开关与高危二次确认）：
    - 短信：`galiais mobile sms --json '{"operation":"list|search|threads|otp|wait_otp|mark_read|send|draft",...}'`
    - 通讯录：`galiais mobile contacts --json '{"operation":"list|search|lookup|add|delete",...}'`
    - 通话：`galiais mobile phone --json '{"operation":"state|sim_info|call_log|dial|call|answer|end_call",...}'`
    - 日历/闹钟/相册媒体/系统数据：`galiais mobile data --json '{"operation":"calendar_events|calendar_add|calendar_delete|alarms|media_list|downloads|content_query",...}'`
    - 应用深度管理：`app` 除启动/安装/卸载/冻结/权限外还支持 `components`（导出组件）、`clear_cache`、`battery_whitelist`、`standby_bucket`、`usage_stats`、`memory`。
    - 通知/剪贴板/设备/文件：`device` 支持遥测/网络/电池/温控/Wi-Fi 扫描与连接/个人热点/蓝牙设备/输入法切换/语音播报 TTS/音量/响铃静音/亮度/勿扰/定位/非安全锁屏唤醒等。
- 电脑操控：`galiais pc hosts | screenshot --json '{"hostId":"..."}' | ui-tree --json '...' | shell --json '...' | browser --json '...'`
- 内置浏览器（对标 Codex IAB，与用户可见浏览器共享标签页/登录态/本地 VM 隧道）：
  - `galiais browser tabs --json '{"action":"list|new|select|close|clone|reopen_closed|set_visibility|get_visibility|set_viewport|reset_viewport|request_takeover|history|bookmarks",...}'`
  - `galiais browser navigate --json '{"action":"goto|back|forward|reload|stop|wait_for|handle_dialog","url":"http://localhost:3000"}'`
  - `galiais browser observe --json '{"action":"ax_snapshot|screenshot|dom_snapshot|text_content|element_info|console_logs|network_logs|annotations"}'`（首选 `ax_snapshot` 增量无障碍树与编号交互）
  - `galiais browser act --json '{"action":"click|double_click|hover|type|set_value|press_key|select_option|scroll|drag|find_in_page|zoom","elementIndex":0}'`
  - `galiais browser eval --json '{"action":"evaluate|webmcp_list|webmcp_call|clear_data",...}'`
- 工具链/编译：`galiais toolchain list` / `galiais deps scan --cwd .` / `galiais compile --json '{"cwd":"."}'`
- 安全文件工具：`galiais file read <path>` / `galiais file search --json '...'`
- 通用动作直调：`galiais call <action> --json '{...}'`
