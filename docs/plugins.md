# 宿主插件

在「资源库 → 插件 → 本地插件」管理当前 Linux 环境的扩展。宿主插件可以提供命令、页面、事件流程、协议转换和 Agent 驱动。下方的「插件包」用于管理命令、技能与 MCP 配置。资源库备份只保存登记信息，迁移源码请单独导出插件。

## 安装与授权

| 入口 | 用法 |
| --- | --- |
| 新建 | 选择模板和运行方式，填写唯一 ID 与名称，创建后在当前环境加载 |
| 导入 | 选择 JSON 文件或粘贴内容。支持未签名的开发包、签名包及导出的 `payload` 包装 |
| 插件市场 | 订阅签名来源，按插件、作者或来源搜索，选择版本并预检 |

1. 预检会检查清单、入口、路径、静态规则和脚本语法，不执行插件。检查通过仍需核对来源。未签名包的作者名称由清单自行声明。
2. 首次导入签名包时，从发布者的独立渠道核对完整的 SHA-256 公钥指纹，再点「信任此来源」。签名有效仅说明内容与签名密钥匹配。信任来源后仍要单独确认安装。
3. 查看插件 ID、版本、运行方式、依赖、连接对象和事件流程。首次安装的可选权限默认关闭，更新时沿用仍受支持的已授权项。安装包中的授权字段不能代替用户选择。
4. 确认后写入。同 ID 更新会替换原有源码，覆盖本地改动前请先导出。若插件、源码、来源或依赖在预检后发生变化，重新预检。停用的插件保持停用，安全模式下的扩展暂不启动。

插件菜单中的「管理权限」可撤销授权。基础权限 `host.info`、`log`、`lifecycle` 始终生效。缺少必需权限时插件无法运行。声明式命令和面板也需要 `commands`、`ui.panel`。未显式声明时，预检会把对应权限列为必需。

## 市场与更新

市场默认没有订阅来源。在「插件市场 → 订阅来源」输入 HTTPS 目录直链并选择「验证来源」，或打开签名目录、单个签名插件文件。核对来源 ID、地址和公钥指纹后，选择「信任并订阅」。来源身份同时绑定 ID、公钥与地址。手动文件和在线地址分别核验。

- **刷新目录**会重新获取在线来源。手动来源需要重新打开新版签名文件。拉取或校验失败会保留上次验证通过的缓存并显示错误。
- **历史版本**可选择指定版本。降级前确认数据兼容性，降级后自动更新关闭。目录序号回退、同序号换内容、同一已发布版本换内容都会被拒绝。
- **自动更新**按插件单独开启。宿主启动约 30 秒后尝试检查，空闲时每 6 小时检查一次，忙碌或处于安全模式时约 5 分钟后重试。也可选择「执行自动更新」。自动检查仅拉取已获更新许可且运行中的插件所用来源。
- 自动更新只安装更高版本。来源不匹配、本地源码被修改、运行方式改变、新增权限、可选权限改为必需、跨插件连接或流程改变时，需要手动核对。未签名包或其他发布者的包不能覆盖已有签名插件。
- **取消订阅**保留已安装插件，关闭该来源的自动更新。卸载后重新安装需要重新开启自动更新。

`manifest.dependencies` 用插件 ID 映射版本范围，最多 32 项。支持精确版本、`*`、`^1.2.0`、`~1.2.0` 和 `>=1.0.0 <2.0.0` 等范围。预检显示所需版本和已安装版本。缺少依赖时先手动安装。自动更新会先尝试升级已获更新许可的依赖，并检查已记录的签名插件依赖冲突和循环依赖。

## 运行方式

| 清单中的 `executionTier` | 运行边界 |
| --- | --- |
| `process-isolated` 受限进程 | 每个插件使用独立 Linux 进程。系统限制生效后才发送源码。禁止直接打开文件、联网、创建子进程或执行系统命令。隔离失败时停止加载 |
| `worker-isolated` 独立线程 | 有独立 JavaScript 执行环境，仍共享宿主进程的系统权限。只运行可信代码 |
| `trusted-in-process` 主线程 | 直接运行在宿主主线程，可访问同进程服务。耗时同步任务会阻塞宿主 |

新建或导入本地/社区插件时，若未声明 `executionTier`，宿主默认以 `process-isolated` 启动。

受限进程可通过宿主受控 Broker 申请三类高级能力（均默认关闭、需在清单声明并经用户明确授权）：
- `net.http`（须在清单声明 `allowedDomains` 域名白名单）：仅允许 HTTPS、校验每跳 DNS 为公网 IP 防 SSRF、强制流式响应上限。
- `secrets.local`：将 Token 等敏感配置独立加密/隔离存于插件专属密钥库，不出现在诊断快照或普通 `settings` 中。
- `llm.invoke`：允许受限进程内的 `agent.driver` / `bot.driver` 经本地 Provider Gateway 调用宿主已配置模型。
- 声明 `workspaceScopes` 可将 `workspace.read`/`workspace.write` 限定在工作区子目录，同时永久拦截 `.git`、`.env`、`.ssh`、`.galiais` 与宿主运行脚本写入。

协议转换器除 `toUpstream`/`fromUpstream` 外，现支持 `fromUpstreamChunk` 实现逐帧 SSE 零缓冲透传，自动保留请求 `body` 与思考链/缓存 Token 用量。

规范 TypeScript 类型与 JSON Schema 单一事实来源位于 [sdk/plugin-sdk](../sdk/plugin-sdk/package.json)，三份官方示范插件位于 [plugins/official](../plugins/official/github-pulse/galiais-plugin.json)。

受限进程使用插件目录内的 `.mjs` 或 `.js` 模块，通过相对路径导入。可加载源码合计最多 2 MiB。不能直接导入 Node.js 内置模块、npm 包或符号链接。隔离组件支持 Linux arm64 和 x64。独立线程和受限进程均不能通过 `services.provide`、`services.consume` 传递同进程对象，可使用下文的 JSON 服务。

SDK 仅开放已授权的接口。即使在受限进程中，授权 `workspace.read`、`workspace.write` 仍允许插件通过宿主读写工作区。宿主按真实路径限定在 `~/workspace` 内。请按实际用途授权。

## 开发工作台

打开插件菜单中的「开发工作台」。草稿只保存在当前编辑器内存中。关闭前确认是否放弃改动。

| 页面 | 操作 |
| --- | --- |
| 源码 | 同步源码，新建、编辑或移除文件。打开包含 `nodes` 或 `children` 数组的 JSON，选择「预览原生页」。预览中的操作不会提交 |
| 变更 | 逐文件查看差异、撤销修改、校验和应用。运行方式、权限、连接对象、依赖或流程改变时，校验后核对授权再更新。已签名插件变更授权需由原发布者签发新版。可在「源码快照」读取并恢复旧版 |
| 调试 | 测试已安装版本的命令、网页面板、原生页和 RPC。测试会执行真实代码，可能写入工作区或插件数据。未应用的草稿不会运行 |
| 监控 | 查看激活耗时、调用次数、耗时、异常和日志。可筛选「仅异常」或开启「每 5 秒刷新」。离开页面或窗口失去焦点时暂停刷新 |

原生页面支持表单、图表、表格、标签、任务和时间轴等组件，嵌套最多 10 层，节点和交互条目合计最多 240 项。宿主拒绝未知组件与动作，调用 RPC 时核对插件归属和加载代次。切换 Linux 环境或重载插件后，先同步源码再操作。

## 示例一 · 在会话完成后调用服务

把以下两段 JSON 分别保存为 `service.json` 和 `flow.json`，依次导入并授权。先安装服务端 `demo.notice`，它只接受 `demo.flow` 的调用，并在日志中记录调用者。

```json
{
  "manifest": {
    "id": "demo.notice",
    "name": "完成通知",
    "version": "1.0.0",
    "executionTier": "process-isolated",
    "entrypoint": "index.mjs",
    "capabilities": {"required": ["bridge.provide"]},
    "bridgeClients": ["demo.flow"]
  },
  "files": {
    "index.mjs": "export function activate(ctx) { ctx.bridge.provide('notify', (event, {callerId}) => { ctx.log.info('收到完成通知 ' + callerId); return {ok: true}; }); }"
  }
}
```

调用端 `demo.flow` 订阅 `session.completed`。完成一次会话后，在 `demo.notice` 的「诊断日志」中查找「收到完成通知 demo.flow」。

```json
{
  "manifest": {
    "id": "demo.flow",
    "name": "会话完成流程",
    "version": "1.0.0",
    "executionTier": "process-isolated",
    "capabilities": {"required": ["events.observe", "bridge.call"]},
    "dependencies": {"demo.notice": "^1.0.0"},
    "bridgeTargets": ["demo.notice"],
    "flows": [
      {"when": "session.completed", "steps": [{"pluginId": "demo.notice", "name": "notify"}]}
    ]
  },
  "files": {}
}
```

调用双方都要授权并在 `bridgeTargets` 与 `bridgeClients` 中互相列出。代码可直接使用 `ctx.bridge.call`。每条流程依次执行 1 至 8 个步骤，第一步接收事件，后续步骤接收上一步返回值。单次服务调用限时 5 秒，输入和输出各限 64 KiB JSON。每个插件最多声明 16 条流程。同一流程尚未完成时拒绝重入。

`when` 支持 `session` 和 `bot` 的 `started`、`completed`、`failed` 事件。订阅 Bot 事件还需 `bot.observe`。声明 `events.publish` 后可通过 `ctx.events.publish` 发布自定义事件，订阅名为 `plugin:插件ID:主题`。Bot 事件只包含阶段、引擎、模式和轮次。事件订阅权限与 Bot 驱动权限分别管理。

新建插件时选择「事件流程」，可直接生成会话完成计数示例。选择「Bot 驱动」，可生成本地文本统计与待办提取示例。Agent 可通过 `galiais plugin scaffold` 传入 `template` 和 `executionTier`，用 `galiais plugin metrics --json '{"pluginId":"demo.notice"}'` 查看运行数据。

## 示例二 · 只读文本 Bot

Bot 驱动须在受限进程中运行，除三项基础权限外，只能获授 `agent.driver` 和 `bot.driver`。下面的 `bot.json` 注册一个统计输入字符数的本地驱动，不连接模型服务。

```json
{
  "manifest": {
    "id": "demo.counter",
    "name": "字符统计",
    "version": "1.0.0",
    "executionTier": "process-isolated",
    "entrypoint": "index.mjs",
    "capabilities": {"required": ["agent.driver", "bot.driver"]}
  },
  "files": {
    "index.mjs": "export function activate(ctx) { ctx.drivers.register({id: 'demo.count', name: '字符统计', execute({prompt}) { return {text: '输入字符数 ' + Array.from(prompt).length}; }}); }"
  }
}
```

导入并启用后，在 Bot 编辑器中选择该驱动。绑定会核对已加载的源码、版本和权限。任一项改变后，先核对插件并重新绑定。插件 Bot 仅参与只读文本对话，不支持自动定时运行、委派或配置服务商。统计对象是驱动接收的完整提示文本，可能含房间上下文。房间使用方式见 [Bot 指南](bots.md)。

## 签名发布

在仓库根目录运行 [发布工具](../tools/plugin-publish.mjs)。下面用示例一的两个文件创建签名目录。私钥只生成一次，保存在仓库外，仅所有者可读写。妥善备份私钥，切勿随插件或目录分发。

```sh
node tools/plugin-publish.mjs keygen "$HOME/purrcat-publisher.pem"
node tools/plugin-publish.mjs pack plugins/official/github-pulse github-pulse.signed.json --sign "$HOME/purrcat-publisher.pem"
node tools/plugin-publish.mjs sign "$HOME/purrcat-publisher.pem" service.json service.signed.json
node tools/plugin-publish.mjs sign "$HOME/purrcat-publisher.pem" flow.json flow.signed.json
node tools/plugin-publish.mjs catalog "$HOME/purrcat-publisher.pem" demo.source "示例插件" 1 catalog.json service.signed.json flow.signed.json --expires-days 30
node tools/plugin-publish.mjs verify catalog.json
node tools/plugin-publish.mjs verify catalog.json https://example.org/plugins/catalog.json
```

- `pack` 直接打包插件目录（支持 `--sign` 一步签名）。`sign` 使用 Ed25519 签名，生成包含 `manifest`、`files` 和 `signature` 的社区插件。`catalog` 兼容 `purrcat-market-v1` 与 `purrcat-market-v2`（支持 `--expires-days` 目录过期防冻结、`--revoked` 紧急撤回熔断与 `--next-key` 无缝密钥轮换）。工具会校验每个包的签名，不覆盖已有输出文件。
- `verify` 校验本地文件。最后一行的 HTTPS 地址用于计算在线来源指纹，不会上传或下载。将地址换成最终直链，发布 `catalog.json`，通过独立渠道公布 `fingerprint` 的完整值。目录内已包含签名插件包。HTTPS 地址不能带用户名、密码或片段，服务器应直接返回 JSON。
- 每次发布提高目录序号，为变更过的插件设置新版本。要提供历史版本，把新旧签名包一同传给 `catalog`。保留相同的来源 ID、公钥与线上地址。
- 每个插件包最多 32 个 UTF-8 文本文件，单文件最多 256 KiB。插件包和整个签名目录分别限 7 MiB，单个目录最多收录 128 个版本。每个环境最多订阅 12 个来源，合计最多 256 个插件条目。

## 恢复与迁移

- 从「异常」筛选查看失败详情。更新时宿主先保存源码快照。若新版本激活失败，会尝试恢复旧目录、授权和启停状态。恢复失败时请保留诊断日志。停用或安全模式下未执行激活验证，首次启用后需核对状态。
- 「源码快照」最多保留最近 10 份。恢复快照会保留当前配置、授权与受管依赖。「恢复上次正常状态」只恢复启停和权限。权限记录损坏时仅运行核心服务，保存新状态前会保留损坏文件。
- 「导出到文件」包含清单与源码。只有内容与安装时的签名一致才会附带原签名。导出包不含受管依赖目录、锁文件、运行数据或用户配置。分享前请检查源码中的私密内容。
- 卸载会移除源码、配置、插件数据和快照。需要保留的源码请提前导出。

[插件内核](../runtime/plugin-kernel.mjs) · [签名市场](../runtime/plugin-market.mjs) · [受限进程](../runtime/plugin-sandbox.mjs) · [服务与事件](../runtime/plugin-operations.mjs) · [工作台](../app/src/main/java/com/galiais/agent/ui/PluginWorkbench.kt) · [设备验收](device-testing.md)
