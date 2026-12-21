// PurrCat 电脑操控 MCP 工具定义（桌面截屏/键鼠/终端/文件/CDP）。
export const MCP_PC_TOOLS = [
  {
    "name": "galiais_pc_hosts",
    "description": "查看已配对电脑、用 discover_lan 发现主机、用 build_status 查看构建状态、用 ping 测速、启停 SSH 隧道、开启急停和查看审计日志。增删或修改主机、修改权限、SSH 部署和解除急停须由用户在应用内操作。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "action": {
          "type": "string",
          "enum": [
            "list",
            "ping",
            "emergency_stop",
            "audit",
            "ssh_tunnel_start",
            "ssh_tunnel_stop",
            "discover_lan",
            "build_status"
          ],
          "description": "操作类型，emergency_stop 只允许传 enabled=true 开启急停"
        },
        "hostId": {
          "type": "string",
          "description": "目标主机 ID，留空使用默认主机"
        },
        "enabled": {
          "type": "boolean",
          "description": "emergency_stop 仅允许传 true 开启急停；解除急停请用户在 App 界面操作"
        },
        "limit": {
          "type": "integer",
          "description": "audit 返回条数上限"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_screenshot",
    "description": "截取电脑全屏、指定显示器、指定窗口或局部区域画面，自动压缩缩放并以原生多模态图像返回，同时返回真实屏幕分辨率与缩放坐标映射信息。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标主机 ID，留空使用默认主机"
        },
        "monitor": {
          "type": "integer",
          "description": "显示器索引，0 为主屏，-1 为全部显示器拼接"
        },
        "windowTitle": {
          "type": "string",
          "description": "按标题关键词截取窗口"
        },
        "region": {
          "type": "object",
          "description": "以物理像素指定裁剪区域",
          "properties": {
            "x": {
              "type": "integer"
            },
            "y": {
              "type": "integer"
            },
            "width": {
              "type": "integer"
            },
            "height": {
              "type": "integer"
            }
          }
        },
        "maxWidth": {
          "type": "integer",
          "description": "最大输出宽度默认为 1280 像素"
        },
        "quality": {
          "type": "integer",
          "description": "JPEG 质量为 30 至 95，默认 72"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_ui_tree",
    "description": "通过 Windows UIA、macOS AX 或 Linux AT-SPI2 读取控件树，返回按钮、输入框和菜单的文本与坐标。可按名称点击控件。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "windowTitle": {
          "type": "string",
          "description": "目标窗口标题关键词，留空取当前前台激活窗口"
        },
        "query": {
          "type": "string",
          "description": "按控件名称或 AutomationId 过滤"
        },
        "maxDepth": {
          "type": "integer",
          "description": "遍历深度上限，默认 5"
        },
        "maxNodes": {
          "type": "integer",
          "description": "最大返回节点数，默认 120"
        },
        "clickName": {
          "type": "string",
          "description": "点击首个名称匹配的控件，需要 operate 权限"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_window",
    "description": "列出可见窗口的标题、进程、PID 和坐标。可置顶、最小化、最大化、还原、移动、缩放或关闭窗口。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "list",
            "active",
            "focus",
            "minimize",
            "maximize",
            "restore",
            "move",
            "close"
          ],
          "description": "窗口操作"
        },
        "hwnd": {
          "type": "string",
          "description": "目标窗口句柄或 ID"
        },
        "title": {
          "type": "string",
          "description": "按窗口标题子串匹配"
        },
        "pid": {
          "type": "integer",
          "description": "按进程 PID 匹配"
        },
        "x": {
          "type": "integer"
        },
        "y": {
          "type": "integer"
        },
        "width": {
          "type": "integer"
        },
        "height": {
          "type": "integer"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_mouse",
    "description": "移动鼠标、单击、双击、右击、中击、拖动或滚动。默认使用物理坐标，normalized=true 时将 0 至 1000 的坐标映射到屏幕分辨率。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "move",
            "click",
            "double_click",
            "right_click",
            "middle_click",
            "down",
            "up",
            "drag",
            "scroll"
          ],
          "description": "鼠标动作"
        },
        "x": {
          "type": "number",
          "description": "目标 X 坐标"
        },
        "y": {
          "type": "number",
          "description": "目标 Y 坐标"
        },
        "toX": {
          "type": "number",
          "description": "drag 终点 X"
        },
        "toY": {
          "type": "number",
          "description": "drag 终点 Y"
        },
        "normalized": {
          "type": "boolean",
          "description": "为 true 时按 0..1000 相对坐标自动换算至目标显示器分辨率"
        },
        "monitor": {
          "type": "integer",
          "description": "目标显示器索引，默认 0 为主屏，与 normalized 配合使用"
        },
        "deltaY": {
          "type": "integer",
          "description": "scroll 垂直滚动量，正数向上，负数向下，如 -360"
        },
        "deltaX": {
          "type": "integer",
          "description": "scroll 水平滚动量"
        },
        "button": {
          "type": "string",
          "enum": [
            "left",
            "right",
            "middle"
          ]
        },
        "durationMs": {
          "type": "integer",
          "description": "drag 持续毫秒数"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_keyboard",
    "description": "输入 Unicode 文本，发送单键或组合键，如 Ctrl+Shift+Esc、Win+R、Alt+Tab 和 Cmd+Space。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "type",
            "key",
            "hotkey"
          ],
          "description": "键盘动作：type 输入文本 / key 单键 / hotkey 组合键"
        },
        "text": {
          "type": "string",
          "description": "type 要输入的文本，支持中文和符号"
        },
        "key": {
          "type": "string",
          "description": "key 单键名称，如 Enter/Tab/Escape/Backspace/Delete/Space/Up/Down/Left/Right/F1..F12 等"
        },
        "keys": {
          "type": "array",
          "items": {
            "type": "string"
          },
          "description": "hotkey 组合键数组，如 [\"Ctrl\", \"Shift\", \"Esc\"] 或 [\"Win\", \"r\"]"
        },
        "pressEnter": {
          "type": "boolean",
          "description": "type 完成后是否自动按回车"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_shell",
    "description": "在电脑上运行 PowerShell、cmd、bash 或 zsh 命令。可指定工作目录和超时。高风险或破坏性命令需要 admin 权限和用户在应用内审批。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "command": {
          "type": "string",
          "description": "要执行的命令"
        },
        "shell": {
          "type": "string",
          "enum": [
            "auto",
            "powershell",
            "cmd",
            "bash",
            "zsh",
            "sh"
          ],
          "description": "Shell 类型，默认 auto"
        },
        "cwd": {
          "type": "string",
          "description": "工作目录"
        },
        "timeoutSec": {
          "type": "integer",
          "description": "超时秒数，1~180，默认 30"
        },
        "elevated": {
          "type": "boolean",
          "description": "是否请求提权执行，高危，需用户审批"
        }
      },
      "required": [
        "command"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_process",
    "description": "列出高负载进程、按关键词查找进程、启动程序、打开文件或网址。kill 结束进程属于高风险操作，需用户审批。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "list",
            "launch",
            "kill"
          ],
          "description": "操作类型"
        },
        "query": {
          "type": "string",
          "description": "list 过滤关键词"
        },
        "limit": {
          "type": "integer",
          "description": "返回条数上限，默认 40"
        },
        "target": {
          "type": "string",
          "description": "launch 目标程序路径、命令或 URL"
        },
        "args": {
          "type": "array",
          "items": {
            "type": "string"
          },
          "description": "launch 参数列表"
        },
        "pid": {
          "type": "integer",
          "description": "kill 目标 PID"
        },
        "name": {
          "type": "string",
          "description": "kill 目标进程名"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_system",
    "description": "查询硬件、内存、磁盘、显示器和网络信息，调整音量或静音。锁屏、休眠、重启和关机等电源操作需 admin 权限和用户在应用内审批。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "info",
            "monitors",
            "volume",
            "mute",
            "lock",
            "sleep",
            "restart",
            "shutdown"
          ],
          "description": "系统动作"
        },
        "level": {
          "type": "integer",
          "description": "volume 目标音量 0~100"
        },
        "muted": {
          "type": "boolean",
          "description": "mute 开关"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_files",
    "description": "列出目录、读写文本、按名称或内容搜索。删除属于高风险操作，需用户审批。pull 下载到手机工作区，push 推送到电脑。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "list",
            "stat",
            "read",
            "write",
            "search",
            "delete",
            "pull",
            "push"
          ],
          "description": "文件动作"
        },
        "path": {
          "type": "string",
          "description": "电脑端文件或目录路径"
        },
        "localPath": {
          "type": "string",
          "description": "pull/push 时的手机端路径，位于 /home/agent 内，禁止 ~/.galiais 与 ~/.ssh"
        },
        "content": {
          "type": "string",
          "description": "write 写入的 UTF-8 文本"
        },
        "query": {
          "type": "string",
          "description": "search 匹配关键词"
        },
        "maxBytes": {
          "type": "integer",
          "description": "read 最大字节数，默认 131072"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_clipboard",
    "description": "读取或写入远程电脑剪贴板，便于手机与电脑间快速同步文本与代码片段。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "get",
            "set"
          ],
          "description": "get 读取 / set 写入"
        },
        "text": {
          "type": "string",
          "description": "set 要写入的文本"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_browser",
    "description": "通过 CDP 操控 Chrome 或 Edge。支持管理标签页、导航并等待页面加载、用 snapshot 和 ref 定位元素、执行 click、type、press 和 scroll、用 wait_for 等待条件、发现和调用 WebMCP 工具及网页截屏。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "目标电脑主机 ID"
        },
        "action": {
          "type": "string",
          "enum": [
            "tabs",
            "open",
            "close",
            "navigate",
            "wait_for",
            "snapshot",
            "read",
            "eval",
            "click",
            "type",
            "press",
            "scroll",
            "screenshot",
            "launch",
            "webmcp_list",
            "webmcp_call"
          ],
          "description": "CDP 操作"
        },
        "cdpPort": {
          "type": "integer",
          "description": "CDP 调试端口，默认 9222"
        },
        "targetId": {
          "type": "string",
          "description": "使用 launch、open 或 tabs 返回的标签页 ID。后台页面操作必须指定此值。"
        },
        "url": {
          "type": "string",
          "description": "open/navigate/launch 目标网址"
        },
        "waitUntil": {
          "type": "string",
          "enum": [
            "domcontentloaded",
            "load",
            "none"
          ],
          "description": "navigate 等待页面就绪策略，默认 domcontentloaded"
        },
        "timeoutMs": {
          "type": "integer",
          "description": "navigate/wait_for 最大等待毫秒数"
        },
        "visible": {
          "type": "boolean",
          "description": "wait_for 是否要求元素可见"
        },
        "maxElements": {
          "type": "integer",
          "description": "snapshot 最多提取交互元素数量，默认 80"
        },
        "ref": {
          "type": "string",
          "description": "click 或 type 使用的元素编号，由 snapshot 返回，例如 e1 或 e2"
        },
        "selector": {
          "type": "string",
          "description": "click/type/wait_for 的 CSS 选择器"
        },
        "x": {
          "type": "number",
          "description": "click 可选直接点击 X 坐标"
        },
        "y": {
          "type": "number",
          "description": "click 可选直接点击 Y 坐标"
        },
        "text": {
          "type": "string",
          "description": "type 填入的文本或 wait_for 等待出现的页面文本"
        },
        "clear": {
          "type": "boolean",
          "description": "type 输入前是否清空原内容，默认 true"
        },
        "submit": {
          "type": "boolean",
          "description": "type 输入后是否自动按回车提交"
        },
        "key": {
          "type": "string",
          "description": "press 按键名，如 Enter、Escape、Tab、ArrowDown"
        },
        "direction": {
          "type": "string",
          "enum": [
            "up",
            "down",
            "top",
            "bottom"
          ],
          "description": "scroll 滚动方向"
        },
        "deltaX": {
          "type": "number",
          "description": "scroll 水平像素偏移"
        },
        "deltaY": {
          "type": "number",
          "description": "scroll 垂直像素偏移"
        },
        "expression": {
          "type": "string",
          "description": "eval 要执行的 JavaScript 表达式"
        },
        "browser": {
          "type": "string",
          "enum": [
            "auto",
            "chrome",
            "edge"
          ],
          "description": "launch 启动浏览器类型"
        },
        "transport": {
          "type": "string",
          "enum": [
            "port",
            "pipe"
          ],
          "description": "launch 传输方式，Linux 和 macOS 支持无需 TCP 端口的 pipe"
        },
        "tool": {
          "type": "string",
          "description": "webmcp_call 要调用的页面 WebMCP 工具名"
        },
        "arguments": {
          "type": "object",
          "description": "webmcp_call 传给工具的参数对象"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_pc_wake",
    "description": "通过局域网发送 WoL 唤醒包，唤醒支持远程开机的电脑。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "hostId": {
          "type": "string",
          "description": "已配置 MAC 地址的主机 ID"
        },
        "mac": {
          "type": "string",
          "description": "目标电脑网卡 MAC 地址，如 AA:BB:CC:DD:EE:FF"
        },
        "broadcast": {
          "type": "string",
          "description": "广播地址，默认 255.255.255.255"
        },
        "port": {
          "type": "integer",
          "description": "UDP 端口，默认 9"
        }
      },
      "additionalProperties": false
    }
  }
];

export const MCP_PC_ACTIONS = Object.freeze({
  "galiais_pc_hosts": "pcHosts",
  "galiais_pc_screenshot": "pcScreenshot",
  "galiais_pc_ui_tree": "pcUiTree",
  "galiais_pc_window": "pcWindow",
  "galiais_pc_mouse": "pcMouse",
  "galiais_pc_keyboard": "pcKeyboard",
  "galiais_pc_shell": "pcShell",
  "galiais_pc_process": "pcProcess",
  "galiais_pc_system": "pcSystem",
  "galiais_pc_files": "pcFiles",
  "galiais_pc_clipboard": "pcClipboard",
  "galiais_pc_browser": "pcBrowser",
  "galiais_pc_wake": "pcWake"
});
