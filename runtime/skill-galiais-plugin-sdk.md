---
name: galiais-plugin-sdk
description: PurrCat Host 插件开发与升级指南。适用于创建、修改、调试和回滚插件、命令、WebView 面板、Compose SDUI、界面槽位、Agent 驱动、协议转换器和工作台渲染器。
---

# PurrCat Host 插件开发与升级

## 1. 按顺序执行插件升级步骤
1. **检查插件**：`galiais_plugin_list` 查看全部插件、SDUI 页面、UI 槽位、动态驱动、协议转换器与 Studio 覆写；`galiais_plugin_read` 读取目标源码。
2. 用 `galiais_plugin_validate` 检查核心插件保护、Manifest、路径、静态安全规则及 `node --check` 结果。
3. 用 `galiais_plugin_apply` 保存快照、原子写入并重载插件（单文件增量修改优先用 `galiais_plugin_patch`）。激活失败时自动回滚。允许覆盖非 `core` 内置插件。
4. 如需第三方依赖，先声明 `deps.npm`，再调用 `galiais_plugin_install_deps`。安装时强制使用 `--ignore-scripts`。
5. **验证插件**
   - `galiais_plugin_test` 支持 `command | panel | rpc | slot | hook`
   - `galiais_plugin_test_sdui` 校验并预览 Compose SDUI AST
   - `galiais_plugin_test_driver` 测试 `agent.driver` 或 `provider.translator`
   - `galiais_plugin_logs` 核查运行日志无异常。
6. 用 `galiais_studio_override` 更新离线渲染器。支持 `list | read | apply | rollback | reset`。
7. 用 `galiais_plugin_snapshots` 查找快照，再用 `galiais_plugin_rollback` 回滚。恢复内置插件可传 `restoreBuiltin: true`。
8. 变更 Kotlin、Compose 或宿主内核时，调用 `galiais_self_build` 在本机构建 APK。
   - `action: "status"` 检查 ARM64 JDK 17、Android SDK、`aapt2`、安装确认策略 `installConfirmMode` 和首帧状态。
   - `action: "build_and_apply"` 运行单元测试，增量编译 `arm64-v8a` 并校验签名。安装方式由 `installConfirmMode` 决定。`auto` 在本轮回复结束后自动安装并重启，`dialog` 在回复结束后弹窗确认，`manual` 保留 APK 供手动安装。收到 `deferredUntilTurnIdle: true` 后，更新步骤并简要总结。不得要求用户输入“构建”或“确认安装”。
   - `action: "build"` 仅编译，`action: "apply"` 安装指定 APK。默认保留 `last-known-good.apk` 备份，若 20 秒内未收到首帧心跳则自动回滚。

## 2. 安全边界与隔离执行层
- 标记为 `kind: "core"` 核心服务严格锁定，严禁覆写或停用。
- 优先使用 process-isolated。受限进程依赖 Linux 系统调用过滤，不支持时拒绝启动。只加载插件目录内的 .js 和 .mjs 相对模块，源码总计最多 2 MiB。不支持 npm、原生模块和直接文件或网络访问。
- worker-isolated 隔离 JavaScript 线程，trusted-in-process 在宿主主线程执行。两者都共享系统权限，仅用于可信代码。
- 在插件市场核对来源和公钥指纹，签名覆盖清单和源文件。自动更新由用户逐个开启，禁止跳过预检、扩展授权或覆盖本地修改。
- 禁止在插件代码中使用 child_process、eval、new Function 或越界访问。workspace.read 和 workspace.write 只允许在工作区内操作，文件不能有硬链接。

## 3. 宿主能力与常用 SDK 接口
- 用 galiais_plugin_list 查看宿主能力和实际授权。galiais_plugin_scaffold 的 template 支持 basic、sdui、hook、translator、flow、bot、driver，默认 executionTier 为 process-isolated。
- 受限进程可声明并请求受控能力：`net.http`（需声明 `allowedDomains`）、`secrets.local`（隔离密钥库）、`llm.invoke`（经本地网关推理，bot 驱动亦可申请）；`workspaceScopes` 可进一步收窄工作区读写目录。
- 读取源码后，将 generationId 作为 expectedGenerationId 传给更新或回滚请求。运行方式、权限或服务连接变更时，应从插件中心重新导入并确认。
- 用 galiais_plugin_metrics 查看激活时间、调用耗时、错误和可用服务。命令行可用 galiais plugin metrics。
- 声明 bridge.provide 和 bridgeClients 后用 ctx.bridge.provide(name, handler) 提供服务。调用方需要 bridge.call 和 bridgeTargets，调用 ctx.bridge.call(pluginId, name, data)。回调接收 data 和含 callerId 的对象。单次 JSON 限 64 KB，超时为 5 秒。
- events.publish 允许 ctx.events.publish(topic, data)。订阅方使用 events.observe 和 ctx.events.observe("plugin:插件ID:主题", handler)。flows 数组中每条规则包含 when 和 steps。步骤填写 pluginId 和 name，前一步输出作为下一步输入。
- bot.observe 配合 events.observe 接收 bot.started、bot.completed、bot.failed，只含阶段、引擎、模式和轮次。参与 Bot 对话的驱动仅使用受限进程，同时申请 agent.driver 与 bot.driver，不可申请其他业务权限。用户在 Bot 编辑器选择驱动，源码、版本或权限变化后须重新选择。
- **原生 Compose SDUI**
  - `ctx.ui.registerSurface({id, title, description, render})` 与 `ctx.ui.invalidateSurface(surfaceId?)` 实时推新；`registerSlot` 支持 `priority` 排序。
  - 节点类型：`column | row | flow | card | section | divider | spacer | text | badge | metric | progress | kv | code | list | button | toggle | input`
  - 动作类型：`{type: "rpc", method, params}`、`{type: "command", command, args}`、`{type: "panel", panelId}`、`{type: "surface", surfaceId, fullScreen?}`、`{type: "navigate", route: "plugin://<pluginId>/<surfaceId>"}`、`{type: "prompt", text}`、`{type: "copy", text}`、`{type: "refresh"}`
- **原生界面槽位按需显示**：`ctx.ui.registerSlot({id, slot, label, badge?, surfaceId?, panelId?, command?, render?, routes?, alignment?, offsetX?, offsetY?, draggable?, displayMode?})`
  - **全局浮层支持定位和拖动**：`"global.overlay"` 可配置 `routes`: `["*"]` 或 `["home","chat","files","ssh","terminal","settings"]`；`alignment`: 九宫格 `topStart..bottomEnd`；`offsetX/offsetY`；`draggable: true`；`displayMode: "pill"|"fab"|"card"`
  - **底部导航动态 Tab**：`"nav.tab"` 最多支持 2 个独立 SDUI 页面或面板
  - **整页替换支持切回原界面**：`"home.replace"`、`"chat.replace"`、`"files.replace"`、`"ssh.replace"`、`"settings.replace"`
  - **首页**：`"home.topbar"`、`"home.banner"`、`"home.footer"`
  - **聊天页**：`"chat.topbar"`、`"chat.banner"`、`"chat.composerBar"`、`"chat.messageFooter"`
  - **文件与终端**：`"files.toolbar"`、`"files.banner"`、`"ssh.toolbar"`、`"ssh.banner"`、`"terminal.toolbar"`
  - **设置与工作台**：`"settings.section"`、`"studio.toolbar"`
- **动态可执行 Agent 驱动**：`ctx.drivers.register({id, name, protocol: "plugin-driver", listModels, execute: async ({prompt, cwd, emitChunk, emitThought, emitTool, emitPlan}) => ({text})})`
- **热插拔 LLM 协议转换器**：`ctx.providers.registerTranslator({id, name, baseProtocol, toUpstream, fromUpstream, fromUpstreamChunk?})` 在服务商中以 `protocol: "plugin:<id>"` 挂载（`fromUpstreamChunk` 支持逐帧 SSE 透传）
- **其他常用**：`ctx.commands.register`、`ctx.panels.register`、`ctx.composer.registerAction`、`ctx.hooks.onBeforePrompt / onAfterResponse`（已覆全部 6 引擎）、`ctx.rpc.register`、`ctx.storage`、`ctx.secrets`、`ctx.net.fetch`、`ctx.llm.complete`、`ctx.workspace`。

## 4. 在 chroot 或 PRoot 中操控电脑
- 在电脑上运行 `node pc-agent/galiais-pc-agent.mjs`。Windows 可运行 `pc-agent/start-windows.ps1` 自动配置 USB `adb reverse tcp:29840 tcp:29840`。请用户在「设置 → 电脑操控」中配对，再用 `galiais_pc_hosts` 查看主机。
  - `galiais_pc_hosts` 可检查连接、启用急停和查看审计记录。连接方式为 `lan / usb / ssh / public / relay`，权限为 `observe / operate / admin`。更改权限或解除急停需用户在应用内操作。`galiais_pc_wake` 通过 WoL 远程开机。
  - `galiais_pc_screenshot` 截屏，`galiais_pc_ui_tree` 读取 Windows UIA、macOS AX 或 Linux AT-SPI2，`galiais_pc_window` 管理窗口，`galiais_pc_mouse` 支持 0..1000 归一化坐标，`galiais_pc_keyboard` 支持 Unicode 和快捷键。
  - `galiais_pc_shell`、`galiais_pc_process`、`galiais_pc_system` 和 `galiais_pc_clipboard` 用于系统操作。`galiais_pc_files` 支持双向 pull/push，`galiais_pc_browser` 通过 CDP 控制 Chrome 或 Edge。
