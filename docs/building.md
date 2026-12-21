# 构建指南

本文说明 ARM64（`arm64-v8a`）Android 安装包的构建方式。获取源码后，构建命令均在仓库根目录执行，Gradle 使用仓库提供的 Wrapper。

## 环境准备

- Git。
- JDK 17。
- Android SDK：Android 36 平台与 Build Tools 36.0.0。
- Node.js 24，用于生成运行时资源和执行组件脚本。
- 构建主程序还需要能生成目标 Linux 共享库的 GCC，或搭配 `ld.lld` 的 Clang。

通过 `ANDROID_HOME` 指定 Android SDK 路径，或在仓库根目录的 `local.properties` 中设置 `sdk.dir`。构建主机使用的 Node.js 与 APK 内置的 Node.js 是独立组件；内置版本由[组件清单](../runtime/components.json)指定。

获取源码：

```sh
git clone https://github.com/GALIAIS/PurrCat.git
cd PurrCat
```

## 单独更新会话界面

首次接入时等待任务结束，先用原签名更新主程序。保留已安装的主程序和数据。在「设置 → 本机构建 APK」开启「仅构建独立会话界面」，点「编译并安装会话界面」。也可在已配置的本机构建环境执行 `galiais self-build build-and-apply --target panel`。免 Root 环境在系统安装器中确认。

在开发机执行 `bash gradlew :panel:assembleDebug`，产物为 `panel/build/outputs/apk/debug/panel-debug.apk`。两包使用相同的签名和构建变体。独立包不包含 Linux、Agent 或插件。覆盖安装只关闭会话界面，重新打开「PurrCat 会话」可查看原任务。界面只显示最近会话与部分消息，支持发送文本。审批和完整历史在主程序处理。

仅修改 `panel/src` 且保持原协议时可单独更新。原主界面、运行服务、桥接协议和内置运行组件变更仍需更新主程序。应用内自更新会等待空闲。外部安装器直接覆盖主程序、强制停止或重启手机仍可能中断任务。离线回放只在原后台通道存活期间有效，最多保留 65536 条或 64 MiB。超限后请核对会话历史。

## 准备运行时组件

### 编译插件隔离组件

Gradle 按 `-PgaliaisAbis` 指定的架构编译 [Linux 插件隔离组件](../runtime/plugin-sandbox.c)。目标是应用内的 Linux 环境，无需 Android NDK、目标系统头文件或 Node.js 头文件。只构建 `:panel:assembleDebug` 时可跳过这一步。

| 构建主机 | 目标 APK | Ubuntu 工具包 |
| --- | --- | --- |
| ARM64 或 x86_64 Linux | 与主机架构一致 | `gcc` |
| x86_64 Linux | `arm64-v8a` | `gcc-aarch64-linux-gnu` |
| ARM64 Linux | `x86_64` | `gcc-x86-64-linux-gnu` |

也可在 Linux、macOS 或 Windows 上安装 LLVM，将 `clang` 和 `ld.lld` 加入 `PATH`。macOS 使用支持 Linux 目标的 LLVM 工具链。手机自构建会检查所选架构缺少的编译器，有系统安装权限时可在「本机构建 APK」中初始化工具链。

省略 `-PgaliaisAbis` 时，Gradle 默认构建两种架构，需要两套离线组件及对应编译器。准备好编译器后，可单独执行 `node tools/runtime-assets.cjs --check-plugin-guards`，检查两种架构的 ELF 文件、Node.js 模块入口和 16 KiB 对齐。此命令无需下载离线归档。构建单一架构只需要对应工具链。

运行时按架构加载 `plugin-sandbox-arm64.node` 或 `plugin-sandbox-x64.node`。系统无法对所有线程启用 seccomp 过滤时，进程隔离插件会拒绝启动。

### 离线归档

运行时归档未纳入 Git 版本控制。构建前须根据当前源码中的[组件清单](../runtime/components.json)准备以下文件：

| 目录 | 内容 |
| --- | --- |
| `downloads/offline/arm64-v8a/` | `native.arm64-v8a` 中标记为 `source: "offline"` 的文件 |
| `downloads/runtime/` | `plan` 和 `terminal` 指定的归档 |

标记为 `download` 的 Agent 和配套 Claude SDK 仅在用户选择安装后下载。打包不需要这些文件。即使本地仍有旧版文件，打包任务也会排除它们。

保留清单中的文件名和归档格式。构建任务会检查文件大小、摘要和打包内容；缺少文件或校验不符会导致构建失败。

### 使用下载脚本

[组件下载脚本](../.github/scripts/fetch-components.cjs)从上游下载可直接获取的 Node.js、ripgrep 和终端组件。项目封装的 Ubuntu 根文件系统、安装工具、npm 和 Plan 归档另行存放。

默认情况下，脚本从本仓库的 `ci-components` Release 草稿获取项目归档。使用此方式需要安装并登录 GitHub CLI（`gh`），且账号具有该仓库的写入权限；公开仓库的匿名访问权限不能读取 Release 草稿。脚本还会调用 `curl`、`tar` 和 `unzip`。

```sh
node .github/scripts/fetch-components.cjs
```

如果没有匹配当前清单的组件包，脚本会尝试使用已有组件包，并按清单固定的 Ubuntu 软件包版本重新构建安装工具。此路径还需要 Bash、APT、`dpkg-deb`、GNU tar 和 zip，建议在 Ubuntu 24.04 上执行。其余组件仍须通过当前清单的校验；成功后，脚本将新组件包上传到同一草稿。

### 使用组件镜像或本地文件

无法访问 Release 草稿时，需要取得匹配清单的组件文件并放入上述目录，或使用维护者提供的 HTTPS 组件镜像。镜像须按 `offline/arm64-v8a/` 和 `runtime/` 保留项目归档的相对路径。

将环境变量 `COMPONENTS_URL` 设为镜像根目录，再运行下载脚本。该地址须使用 HTTPS，且不得包含用户名、密码、查询参数或片段。脚本仍从上游获取具有官方来源的组件，并对下载结果进行摘要校验。

## 普通构建

准备好运行时组件后，执行对应平台的命令：

| 平台 | 命令 |
| --- | --- |
| Linux / macOS | `bash gradlew :app:assembleDebug -PgaliaisAbis=arm64-v8a` |
| Windows PowerShell | `.\gradlew.bat :app:assembleDebug -PgaliaisAbis=arm64-v8a` |

输出文件：

```text
app/build/outputs/apk/debug/app-arm64-v8a-debug.apk
```

使用 `:app:testDebugUnitTest` 运行 Android 模块的本地单元测试。

默认 Debug 和 Release 均启用 R8 与资源裁剪。普通包保留业务页面、插件和主题使用的组件与图标。若组件目录、示例、注册表、图鉴或验收代码未被移除，R8 检查会使构建失败。

## 快速构建

在「设置 → 本机构建 APK」选择 Debug，开启「快速构建」。此选项默认关闭，只对本机 Debug 生效。快速包沿用调试签名和应用 ID，保留单元测试设置及 APK 内容校验。它跳过 R8 和资源裁剪，可能包含未使用的开发代码与图标。分发前请关闭快速构建或使用 Release。

已配置本机签名的 Linux 环境可以在仓库根目录运行同一流程。

```sh
bash runtime/self-build-apk.sh build --repo "$PWD" --abi arm64-v8a --fast
```

首次编译会生成缓存。反复修改界面时，保持构建参数一致并保留 `.gradle` 和 `app/build`。脚本的 `elapsedSeconds` 从启动构建计至 APK 摘要计算完成。无改动重建、修改源码后的增量构建和首次构建应分别计时。

本机构建复用 Gradle 进程，空闲五分钟后自动退出。需要立即释放进程时，可在本次命令前设置 `GALIAIS_GRADLE_NO_DAEMON=1`。

## 界面开发与验收

运行 `node tools/sol-preview.mjs` 生成离线工作台 `app/build/reports/design/Sol.html`。直接用浏览器打开即可查看组件、桌面界面和权限降级。工作台不需要 Android SDK，也不随普通 APK 分发。

跨端令牌或状态变更后运行 `python3 tools/sol-tokens.py`，再执行 `python3 tools/sol-tokens.py --check`。生成文件随源码维护，日常构建无需运行生成器。详见 [Sol 接入与验收](design/Sol-platform.md)。

组件源码与图标共用一份。按需选择构建参数，无须搬移文件或维护打包清单。

| 用途 | Debug 构建参数 | 应用 ID |
| --- | --- | --- |
| 日常使用 | 无 | `com.galiais.agent` |
| 查看组件库和图标图鉴 | `-PgaliaisDesignTools=true` | `com.galiais.agent.design` |
| [设备验收](device-testing.md) | `-PgaliaisDeviceAcceptance=true` | `com.galiais.agent.acceptance` |

开发版和验收版默认关闭裁剪。两者可以和普通版并存。Release 忽略设计工具与验收开关。

```sh
bash gradlew :app:assembleDebug -PgaliaisAbis=arm64-v8a -PgaliaisDesignTools=true
```

普通 Debug 默认不可附加调试器。传入 `-PgaliaisDebuggable=true` 可调试。显式关闭 R8 的调试包可能保留未调用的代码与图形，不能用于核对裁剪结果。

## 正式签名与构建

Debug、自构建和 Release 均使用各自的原证书同时生成 V1、V2、V3 签名。每次打包后，Gradle 校验三种签名且要求只有一个签名者。升级正式包时要比对新旧证书的 SHA-256，不能用调试密钥替换。

官方发布证书的 SHA-256 为 `d3a8007725d49e156ed0e47904aa6c1568bdb847c94dd4a8a6deb9f4edf4f844`。官方仓库的工作流校验此指纹，派生项目可用自己的证书。

可使用 SDK Build Tools 单独复核。校验下限设为 API 23 可检查完整的 JAR 签名链，应用最低系统版本仍为 API 28。

```sh
apk=app/build/outputs/apk/release/app-arm64-v8a-release.apk
tools="$ANDROID_HOME/build-tools/36.0.0"
"$tools/apksigner" verify --min-sdk-version 23 --verbose --print-certs "$apk"
"$tools/zipalign" -c -P 16 4 "$apk"
```

Release 构建需要独立的签名密钥库和 Java properties 配置文件。配置须包含以下字段：

| 字段 | 含义 |
| --- | --- |
| `storeFile` | 密钥库文件路径；相对路径以签名配置文件所在目录为基准 |
| `storePassword` | 密钥库密码 |
| `keyAlias` | 签名密钥别名 |
| `keyPassword` | 签名密钥密码 |

可通过 Gradle 参数 `-PgaliaisReleaseSigningProperties=<文件路径>` 显式指定配置，也可使用环境变量 `GALIAIS_RELEASE_SIGNING_PROPERTIES` 指定配置文件路径，或将配置保存为仓库根目录的 `release-signing.properties` 或用户主目录下的 `.galiais/release-signing.properties`。

正式构建不接受名为 `debug.keystore` 的密钥库、`androiddebugkey` 别名或默认密码 `android`，两项密码均须至少 12 个字符。密钥库和签名配置不应提交到版本库。签名规则以[应用构建配置](../app/build.gradle.kts)为准。

| 平台 | 命令 |
| --- | --- |
| Linux / macOS | `bash gradlew :app:assembleRelease -PgaliaisAbis=arm64-v8a` |
| Windows PowerShell | `.\gradlew.bat :app:assembleRelease -PgaliaisAbis=arm64-v8a` |

同时执行单元测试和打包时，使用与发布工作流一致的命令，避免额外编译 Debug。

```sh
bash gradlew :app:testReleaseUnitTest :app:assembleRelease \
  -Pandroid.onlyEnableUnitTestForTheTestedBuildType=false -PgaliaisAbis=arm64-v8a --max-workers=2
```

输出文件：

```text
app/build/outputs/apk/release/app-arm64-v8a-release.apk
```

## GitHub Actions 发布

[Android 工作流](../.github/workflows/android.yml)在推送以 `v` 开头的 SemVer 标签时运行，例如 `v1.0.0`。单元测试和打包共用 Release 编译结果。跨任务缓存只保存 Gradle 发行包和依赖。工作流校验签名和包内容后，上传两个文件。

- `PurrCat-<tag>-arm64-v8a.apk`
- `PurrCat-<tag>-arm64-v8a.apk.sha256`

`v1.1.0-rc.1` 等预发布标签会生成标记为预发布的 Release。

### 仓库配置

在仓库的 Actions Secrets 中设置：

| 名称 | 内容 |
| --- | --- |
| `GALIAIS_RELEASE_KEYSTORE_BASE64` | 正式密钥库文件的 Base64 内容 |
| `GALIAIS_RELEASE_SIGNING_PROPERTIES` | Java properties 格式的 `keyAlias`、`keyPassword` 和 `storePassword`；`storeFile` 由工作流设置 |

旧版签名密钥与组件地址仅作迁移回退。请使用新名称配置后续构建。

组件默认取自 `ci-components` Release 草稿。使用镜像时，在 Actions Variables 中设置 `GALIAIS_COMPONENTS_URL`；工作流会将其传给下载脚本的 `COMPONENTS_URL` 环境变量。

### 按标签重新构建

在 Actions 中手动运行 Android 工作流，选择 `main` 分支并填写版本标签。工作流从标签读取应用源码和组件清单，从 `main` 读取组件下载脚本。构建期间标签指向发生变化时，工作流会停止发布。

首次发布失败时，只有已合入 `main` 的提交可以补建。工作流会核对原标签、提交和自动构建失败记录。补建成功后创建 Release，无需重新打标签。草稿版本不支持补建。

对于已发布版本，工作流只替换内容有变化的 APK 和校验文件。手动重建更名前的历史版本时，沿用该版本的原始文件名和发布标题。

### 发布说明

版本说明保存在 `docs/releases/<tag>.md`。写作约定见[贡献指南](../CONTRIBUTING.md#发布说明)，正文同步由[发布说明工作流](../.github/workflows/release-notes.yml)处理。

## 更新组件清单

组件版本、下载来源和摘要统一维护在[组件清单](../runtime/components.json)中：

- `engines`：三个原生 Agent 首次安装的推荐版本。Codex 与 Code Mode Host 使用同一版本。
- `buildComponents.arm64-v8a`：上游下载地址、归档成员、组件版本或安装工具的软件包版本。下载地址中的 `{version}` 由脚本替换。
- `native.arm64-v8a`：各组件的安装方式、文件大小和 SHA-256。
- `sdk`、`plan`、`terminal`：Claude SDK、Plan 和 xterm 的归档名称、版本与摘要。Claude SDK 与 Claude Code 配套安装。

升级时同步更新下载来源、归档摘要及最终文件信息。对于项目封装的组件，先将匹配清单的文件放入 `downloads/`，再打包：

```sh
node .github/scripts/fetch-components.cjs --pack
```

此命令校验并打包无法直接从上游取得的项目归档，输出带内容摘要的 `galiais-components-arm64-<摘要>.zip` 路径；Linux / macOS 使用 zip，Windows 使用 `tar.exe`。维护者须按生成的文件名将其上传到 `ci-components` Release 草稿，供后续构建获取。
