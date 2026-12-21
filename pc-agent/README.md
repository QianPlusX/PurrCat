# PurrCat 电脑代理

通过 PurrCat 连接并控制 Windows、macOS 或 Linux 电脑。支持 **Go 原生单文件代理**（`pc-agent-native/`，零外部依赖、内置 Win32 系统托盘与开机自启）以及 **Node.js 代理**（需要 Node.js 18+，浏览器控制推荐 Node.js 22+）。

## 1. 一键安装：开机自启 + 后台驻留 + 最小化托盘 + USB 自动识别

### 原生单文件版（推荐，可在手机「电脑操控 → 构建部署」离线编译或 SSH 一键部署）
```powershell
# Windows：安装登录自启并立即后台驻留到系统托盘（双击 exe 同样自动最小化到托盘）
.\galiais-desktop.exe --host 0.0.0.0 --port 29840 --auto-tls --permission operate --install

# 常用管理命令
.\galiais-desktop.exe --status             # 查看后台驻留状态、开机自启状态与日志路径
.\galiais-desktop.exe --stop               # 停止后台进程
.\galiais-desktop.exe --uninstall-service  # 停止并卸载开机自启
```

```bash
# macOS / Linux：注册 LaunchAgent 或 systemd/XDG 登录自启并后台驻留
./galiais-desktop --host 0.0.0.0 --port 29840 --auto-tls --permission operate --install
```

### Windows 脚本一键安装（自动优先选用原生 exe，否则为 Node 代理启用系统托盘）
```powershell
powershell -ExecutionPolicy Bypass -File pc-agent/install-windows.ps1 -BindHost 0.0.0.0 -Port 29840
# 卸载：
powershell -ExecutionPolicy Bypass -File pc-agent/install-windows.ps1 -Uninstall
```

- **系统托盘右键菜单**（Windows）：查看在线状态与已识别 USB 手机、一键复制配对 JSON、打开本地配对与状态页、立即重新识别 USB 手机、切换急停保护、切换开机自启、打开配置与日志目录、停止退出。
- **插上运行 PurrCat 的手机自动识别**：代理内置零轮询 ADB `host:track-devices` 监听器；手机插线后自动建立 `adb reverse tcp:<port> -> tcp:<port>` 并唤醒手机端 PurrCat 识别：
  - 已配对电脑：经 HMAC 校验后自动优先走零延迟 USB 通道（拔线后无缝回退原局域网/SSH/中继通道）；
  - 新电脑：手机端「电脑操控」顶部弹出识别卡片，一键预填配对信息。

## 2. 临时前台启动与四种连接模式

```powershell
# Windows 前台启动（可附加 -BackgroundTray 或 -InstallAutostart）
powershell -ExecutionPolicy Bypass -File pc-agent/start-windows.ps1
```

```bash
# macOS / Linux 前台启动
node pc-agent/galiais-pc-agent.mjs --host 0.0.0.0 --port 29840 --permission operate
```

- **macOS 首次权限**：在 `系统设置 → 隐私与安全性` 中开启「屏幕录制」与「辅助功能」。
- **Linux 依赖**：X11 推荐安装 `scrot xdotool wmctrl xclip`；Wayland 推荐安装 `grim ydotool wtype wl-clipboard`。

| 连接模式 | 适用场景 | 启动与配对要点 |
| :--- | :--- | :--- |
| **USB 直连 (`usb`)** | 手机通过 USB 连接电脑 | 电脑代理插线自动建立 `adb reverse`，手机自动识别（或配对 `127.0.0.1:29840`） |
| **局域网直连 (`lan`)** | 同 Wi-Fi 无线控制 | 电脑启动 `--host 0.0.0.0 --auto-tls`，手机「扫局域网」或粘贴配对 JSON |
| **SSH 隧道 (`ssh`)** | 通过已配置的 SSH 主机连接 | 电脑仅监听 `127.0.0.1:29840`，手机配对 `transport="ssh", sshAlias="<SSH 主机>"` |
| **公网中继 (`relay`)** | 电脑位于 NAT 后 | 中继设置 `GALIAIS_RELAY_SECRET` 并经 HTTPS 暴露；电脑与手机使用相同的 `--relay`、`--pair-id` 与 `--relay-secret` |

## 3. 安全护栏与双端急停

- **密钥隔离**：配对令牌与中继密钥仅持久化于 `0600` 权限的 `~/.galiais-pc-agent/config.json`，绝不写入自启命令行或 `/usb-hello` 环回发现接口。
- **三档权限**：`observe`（只读观察） / `operate`（常规键鼠与命令） / `admin`（电源/强杀/删除，且需显式 `confirmHighRisk: true`）。
- **双端急停**：手机端一键急停，或在电脑系统托盘勾选「急停保护」（等价创建 `~/.galiais-pc-agent/STOP`）。
