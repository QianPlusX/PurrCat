<h1 align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/purrcat-dark.svg">
    <img src="docs/images/purrcat.svg" width="100%" alt="PurrCat">
  </picture>
</h1>

<p align="center">
  <strong>在 Android 上用 Codex、Claude Code、Antigravity、OpenCode、Pi 和 OMP 写代码</strong><br>
  本地 Ubuntu 24.04 &nbsp;·&nbsp; Android 9 及以上 &nbsp;·&nbsp; ARM64 &nbsp;·&nbsp; 支持免 Root
</p>

<p align="center">
  <a href="https://github.com/GALIAIS/PurrCat/releases/latest"><strong>下载 APK</strong></a>
  &nbsp; · &nbsp; <a href="#快速开始">快速开始</a>
  &nbsp; · &nbsp; <a href="docs/building.md">构建指南</a>
  &nbsp; · &nbsp; <a href="https://github.com/GALIAIS/PurrCat/issues">反馈问题</a>
</p>

<picture>
  <source media="(max-width: 640px)" srcset="docs/images/workflow-mobile.webp">
  <img src="docs/images/workflow.webp" width="100%" alt="PurrCat 会话示意图。Codex 查看项目文件，Claude Code 请求运行 npm test，Antigravity 展示 README.md 的修改。">
</picture>

<p align="center"><sub>界面示意图，项目和会话内容均为虚构。</sub></p>

## 快速开始

1. **安装应用**　从[发布页](https://github.com/GALIAIS/PurrCat/releases/latest)下载 `arm64-v8a.apk` 结尾的文件。同名的 `.sha256` 文件用于校验下载内容。
2. **启动 Ubuntu**　首次打开选「免 Root 模式」即可。应用会从安装包中解压并启动本地环境。
3. **选装 Agent**　在会话首页点「选择安装」，或打开「设置 → Agent 管理」。只安装需要的 Agent，Pi、OpenCode 与 OMP 通过 npm 安装。
4. **连接模型**　打开「设置 → Agent 管理」完成账号授权。使用 API 密钥时，在「设置 → 服务商」填写服务地址、密钥和模型。
5. **打开项目**　新建会话，选定项目目录、Agent 和模型。可以先让它读一遍项目。

> 请找出这个项目的启动入口和测试命令，列出你参考的文件。先不要修改代码。

展开执行记录可查看读过的文件和运行过的命令。展开图片记录可预览缩略图，点按后查看原图。收到授权请求时，先检查命令和工作目录。文件修改后，点「查看变更」逐行核对。

## 在手机上开发

| 你想做什么 | 在 PurrCat 里怎么做 |
| --- | --- |
| 调试本地项目 | 在编辑器里修改文件，切到 Ubuntu 终端运行测试。缺少编译器或 SDK 时，打开「工具链中心」安装。 |
| 直接编辑手机上的项目 | 从「创建项目 → 手机目录」或「文件 → 挂载外部目录」进入项目文件夹，点「直接用作工作区」。 |
| 定期巡检 | 在 Super Agent 的「维护」中检查项目文件、用量、插件和配对电脑。可先只读试跑，再决定是否启用[有限返工](docs/super-agent-testing.md)。 |
| 比较两种方案 | 从同一条消息分出新会话，分别尝试不同思路。需要隔离文件改动时，用 Super-Agent 为任务创建独立的 Git 工作树。 |
| 连接远程主机 | 通过 SSH 打开终端，用 SFTP 传输文件，或把远程开发服务的端口转发到手机。 |
| 接入更多工具 | 为 Agent 配置指令、技能、MCP 服务和插件，在用量页面查看模型用量与预估费用。 |
| 跨设备协作 | 按需授权手机操控，或通过 [PC Agent](pc-agent/README.md) 配对 Windows、macOS 和 Linux 电脑。 |

## 常见问题

<details>
<summary><strong>哪些功能可以离线使用？</strong></summary>

APK 包含 Ubuntu、Node.js 和基础工具，首次安装不含任何 Agent。文件编辑和终端可离线使用。安装 Agent、调用在线模型、下载工具链或获取项目依赖时需要联网。使用在线模型时，请留意会发送给服务商的代码和上下文。

</details>

<details>
<summary><strong>切换运行模式后，为什么找不到原来的会话？</strong></summary>

免 Root 模式使用 PRoot，Root 模式使用 chroot。两个环境分别安装 Agent，独立保存本地工作区和会话。切换时不会自动迁移数据。在「设置 → 本地运行环境」切回原来的模式即可。

</details>

<details>
<summary><strong>直接使用外部工作区会修改原文件吗？</strong></summary>

会。直接使用会把所选目录设为默认项目。主环境的终端、Agent 和编辑器共用原文件。首次连接会启动或重启本地环境，请先保存终端工作。再次进入该目录或其子目录，点「打开工作区」即可。

「同步副本」会把整个挂载目录复制到 Linux 中，修改副本后需主动写回。卸载会清除关联项目和信任记录，保留原文件及副本。系统收回授权后，请重新选择目录。

直接读写需要系统文件选择器的读写授权和本地路径访问权限。部分设备还需要「所有文件访问」权限。云盘、只读目录和无法直接访问的路径可使用同步副本。共享存储可能限制执行权限和符号链接，依赖这些能力的项目适合放在 Ubuntu 内。

</details>

<details>
<summary><strong>安装时提示「安装包没有签名文件」怎么办？</strong></summary>

v1.0.6 发布包只使用 V2 签名。若安装器无法识别，请使用包含 V1、V2、V3 签名的新版 ARM64 安装包。下载完成后核对同名文件的 SHA-256，从系统文件管理器打开原始 APK。校验不一致时重新下载。请保留已安装的应用和数据，不要自行重签。

</details>

<details>
<summary><strong>升级时如何保留项目和设置？</strong></summary>

PurrCat 的 Android 包名仍为 `com.galiais.agent`。使用与原安装包签名一致、版本号不低于当前版本的 APK 覆盖安装。已单独安装的 Agent 会继续使用。此前只用随包版本的用户，升级后需选装要继续使用的 Agent。遇到签名冲突时，请先备份项目和会话，再核对安装包来源。直接卸载会清除应用私有数据。

内置命令现为 `galiais`，控制工具为 `galiais_ctl`。升级后，旧会话保留的工具名仍可使用。旧会话链接和 `sb://s/` 短链仍可在应用内打开。使用电脑操控时，请同步更新电脑端。若无障碍服务或通知监听失效，请在 Android 设置中重新授权。

</details>

<details>
<summary><strong>如何检查 Android 系统命令权限？</strong></summary>

运行 `galiais mobile status`，查看 `hostShell.ready` 和 `hostShell.reason`。Linux 环境与 Android 宿主权限独立。手机能点击或截屏，也可能没有系统命令权限。

用户需在「设置 → 手机操控」将作用屏幕设为主屏，并在「能力与策略」中开启「执行系统命令」。Root 驱动可直接运行 Android Root 命令。Shizuku 使用授权身份，通常为 UID 2000。只有 UID 0 代表 Root。

获得授权后，可用以下命令查看 Android 身份，按提示确认。

```sh
galiais mobile host --json '{"operation":"shell","command":"id"}'
```

工具入口为 `galiais_ctl` 的 `mobileHost`，将上述 JSON 作为 `params`。运行 `galiais actions` 查看所有动作。

</details>

## 构建与贡献

PurrCat 使用 Kotlin 和 Jetpack Compose 开发。构建需要 JDK 17、Android SDK 36 和 Node.js 24。请先按[构建指南](docs/building.md)准备[运行时组件](runtime/components.json)，再在仓库根目录执行以下命令。

```sh
bash gradlew :app:assembleDebug -PgaliaisAbis=arm64-v8a
```

提交改动前请阅读[贡献指南](CONTRIBUTING.md)和[设备验收说明](docs/device-testing.md)。涉及密钥、权限或数据泄露的问题，请按[安全政策](SECURITY.md)私下报告。

感谢 [LINUX DO](https://linux.do) 社区的反馈。项目代码采用 [AGPL-3.0](LICENSE) 许可证，第三方组件遵循各自的许可证。
