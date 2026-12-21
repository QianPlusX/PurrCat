// PurrCat 手机操控 MCP 工具定义（Android 无障碍/Root/Shizuku/系统数据）。
export const MCP_MOBILE_TOOLS = [
  {
    "name": "galiais_mobile_status",
    "description": "查询手机驱动、常驻 Binder 极速引擎、通知监听、屏幕与急停状态以及 capabilities 能力矩阵。hostShell 显示 Android 命令权限、UID、审批要求和不可用原因。linuxRuntime 只描述 Linux 控制服务。",
    "inputSchema": {
      "type": "object",
      "properties": {},
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_observe",
    "description": "一站式感知当前手机界面状态：单次原子返回前台包名、锁屏/亮屏状态、屏幕尺寸、增量 UI 节点树（含 hintText/stateDescription）、可选标注截屏与活跃通知数，大幅减少多轮查询开销。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "displayId": {
          "type": "integer",
          "description": "副屏操作须传入 app.launch 返回的 displayId"
        },
        "includeUiTree": {
          "type": "boolean",
          "description": "是否返回 UI 节点树，默认 true"
        },
        "includeScreenshot": {
          "type": "boolean",
          "description": "是否同时附带截屏，默认 false"
        },
        "annotate": {
          "type": "boolean",
          "description": "附带截屏时是否叠加 #0/#1 编号标注"
        },
        "includeImage": {
          "type": "boolean",
          "description": "附带截屏时是否在 MCP 中内嵌图片，默认 true"
        },
        "diff": {
          "type": "boolean",
          "description": "UI 树是否启用紧凑增量 diff，默认 true"
        },
        "forceFull": {
          "type": "boolean",
          "description": "强制返回全量 UI 树"
        },
        "maxNodes": {
          "type": "integer",
          "description": "最大 UI 节点数，10–240，默认 120"
        },
        "allWindows": {
          "type": "boolean",
          "description": "是否遍历全部交互窗口"
        },
        "includeOtp": {
          "type": "boolean",
          "description": "已开启通知读取时是否附带近期验证码"
        },
        "maxWidth": {
          "type": "integer",
          "description": "截屏最大宽度，360–1440"
        },
        "quality": {
          "type": "integer",
          "description": "JPEG 质量，40–95"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_batch",
    "description": "在手机端按顺序原子连续执行多步操作（最多 15 步，如启动应用 → 等待点击 → 输入文本 → 感知结果），大幅降低往返延迟。每一步均完整遵守安全护栏、能力域开关与高危确认。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "steps": {
          "type": "array",
          "description": "顺序步骤数组，每项含 action（如 app/intent/tap/type/swipe/key/observe）与 params 对象；禁止嵌套 batch",
          "items": {
            "type": "object",
            "properties": {
              "action": {
                "type": "string",
                "description": "子步骤动作名，如 app、intent、tap、type、swipe、key、ui_tree、observe、device"
              },
              "params": {
                "type": "object",
                "description": "传给该动作的参数，可选 afterDelayMs 覆盖本步后延迟"
              }
            },
            "required": [
              "action"
            ]
          }
        },
        "delayMs": {
          "type": "integer",
          "description": "步骤间默认等待毫秒数，0–5000，默认 180"
        },
        "stopOnError": {
          "type": "boolean",
          "description": "某一步失败时是否立即中止后续步骤，默认 true"
        },
        "displayId": {
          "type": "integer",
          "description": "可选统一透传给未指定 displayId 的子步骤的副屏 ID"
        }
      },
      "required": [
        "steps"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_screenshot",
    "description": "截取手机屏幕。Root 和 Shizuku 使用 screencap，无障碍截屏需要 Android 11 或更高版本。annotate=true 返回可用于 nodeIndex 的编号。支持 crop 裁剪、Root 亮屏和 recordSec 录屏。默认返回图片并保存到 ~/.galiais/mobile-shots/。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "displayId": {
          "type": "integer",
          "description": "副屏操作须传入 app.launch 返回的 displayId"
        },
        "maxWidth": {
          "type": "integer",
          "description": "最大宽度为 360 至 1440 像素，默认按设置取值，初始值为 720"
        },
        "quality": {
          "type": "integer",
          "description": "JPEG 质量为 40 至 95，默认 78"
        },
        "includeImage": {
          "type": "boolean",
          "description": "是否在 MCP 结果中内嵌图片，默认 true"
        },
        "annotate": {
          "type": "boolean",
          "description": "设为 true 可标注 #0、#1 等编号，并返回 marks 索引"
        },
        "crop": {
          "type": "array",
          "items": {
            "type": "integer"
          },
          "description": "按原图像素裁剪，格式为 [x, y, width, height]"
        },
        "wakeScreen": {
          "type": "boolean",
          "description": "Root/Shizuku 下先点亮屏幕再截屏"
        },
        "recordSec": {
          "type": "integer",
          "description": "录屏 1 至 30 秒，仅支持 Root 或 Shizuku。MP4 保存到容器"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_ui_tree",
    "description": "读取前台或全部交互窗口的界面节点，支持 waitFor 和 waitGone。缓存的节点索引可用于 galiais_mobile_tap 的 nodeIndex 参数。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "displayId": {
          "type": "integer",
          "description": "副屏操作须传入 app.launch 返回的 displayId"
        },
        "maxNodes": {
          "type": "integer",
          "description": "可选最大节点数，10–240，默认 140"
        },
        "query": {
          "type": "string",
          "description": "可选过滤关键词，仅返回文本/描述/resourceId 匹配的节点"
        },
        "allWindows": {
          "type": "boolean",
          "description": "设为 true 可遍历全部交互窗口，包括软键盘、弹窗、画中画和分屏。需要无障碍服务"
        },
        "waitFor": {
          "type": "string",
          "description": "等待指定文本或 resourceId 出现在界面中"
        },
        "waitGone": {
          "type": "string",
          "description": "等待指定文本或 resourceId 从界面消失"
        },
        "timeoutMs": {
          "type": "integer",
          "description": "waitFor 和 waitGone 的等待时间为 500 至 30000 毫秒，默认 10000"
        },
        "diff": {
          "type": "boolean",
          "description": "启用紧凑增量 UI 树 diff，减少重复 token，默认 false"
        },
        "forceFull": {
          "type": "boolean",
          "description": "与 diff 配合使用时强制返回全量 UI 树"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_tap",
    "description": "单击、双击或长按。使用像素坐标 x 和 y、界面树或截图编号 nodeIndex、text、contentDesc 或 resourceId 定位。useNodeAction 可触发无障碍节点操作。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "displayId": {
          "type": "integer",
          "description": "副屏操作须传入 app.launch 返回的 displayId"
        },
        "x": {
          "type": "integer",
          "description": "点击位置的 X 坐标，单位为像素"
        },
        "y": {
          "type": "integer",
          "description": "点击位置的 Y 坐标，单位为像素"
        },
        "nodeIndex": {
          "type": "integer",
          "description": "使用最近一次 ui_tree 或带编号截图返回的节点索引。截屏时设置 annotate=true"
        },
        "text": {
          "type": "string",
          "description": "按控件显示文本、无障碍描述或输入框提示 hint 自动定位点击"
        },
        "hint": {
          "type": "string",
          "description": "按输入框 hintText（占位提示文字）定位点击"
        },
        "contentDesc": {
          "type": "string",
          "description": "按无障碍描述自动定位点击"
        },
        "resourceId": {
          "type": "string",
          "description": "按 View resourceId 自动定位点击"
        },
        "className": {
          "type": "string",
          "description": "按控件类名筛选，如 Button 或 EditText"
        },
        "matchIndex": {
          "type": "integer",
          "description": "多匹配项时的索引，默认 0"
        },
        "waitMs": {
          "type": "integer",
          "description": "未立即找到元素时最长轮询等待毫秒数（0–15000）"
        },
        "scrollIfNotFound": {
          "type": "boolean",
          "description": "未找到元素时是否自动滚动查找并点击，默认 false"
        },
        "scrollDirection": {
          "type": "string",
          "enum": [
            "up",
            "down",
            "left",
            "right"
          ],
          "description": "自动滚动方向，默认 up"
        },
        "maxScrolls": {
          "type": "integer",
          "description": "scrollIfNotFound 最大滚动次数，1–15，默认 5"
        },
        "longPress": {
          "type": "boolean",
          "description": "是否为长按，默认 false"
        },
        "doubleTap": {
          "type": "boolean",
          "description": "是否为双击，默认 false"
        },
        "useNodeAction": {
          "type": "boolean",
          "description": "使用语义 ACTION_CLICK/ACTION_LONG_CLICK（无障碍或常驻 Binder 均支持）"
        },
        "durationMs": {
          "type": "integer",
          "description": "按住时长以毫秒计。点击默认 80，长按默认 650"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_swipe",
    "description": "滑动或翻页。drag=true 可长按拖动，scale 和 pinch 用于双指缩放，scrollUntilText 用于滚动查找文本。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "displayId": {
          "type": "integer",
          "description": "副屏操作须传入 app.launch 返回的 displayId"
        },
        "direction": {
          "type": "string",
          "enum": [
            "up",
            "down",
            "left",
            "right"
          ],
          "description": "手指滑动方向，例如 up 表示向上滑动以浏览下方内容"
        },
        "distanceRatio": {
          "type": "number",
          "description": "滑动距离占屏幕的比例为 0.15 至 0.85，默认 0.48"
        },
        "x1": {
          "type": "integer",
          "description": "起点 X"
        },
        "y1": {
          "type": "integer",
          "description": "起点 Y"
        },
        "x2": {
          "type": "integer",
          "description": "终点 X"
        },
        "y2": {
          "type": "integer",
          "description": "终点 Y"
        },
        "durationMs": {
          "type": "integer",
          "description": "滑动时长默认为 320 毫秒"
        },
        "drag": {
          "type": "boolean",
          "description": "设为 true 可长按并拖动"
        },
        "pinch": {
          "type": "boolean",
          "description": "设为 true 可双指缩放（Root/Shizuku 常驻 Binder 或无障碍服务均支持）"
        },
        "scale": {
          "type": "number",
          "description": "缩放倍率大于 1 时放大，小于 1 时缩小，例如 1.8 或 0.5"
        },
        "cx": {
          "type": "integer",
          "description": "双指缩放中心 X"
        },
        "cy": {
          "type": "integer",
          "description": "双指缩放中心 Y"
        },
        "scrollUntilText": {
          "type": "string",
          "description": "自动按 direction 循环滚动直到出现该文本"
        },
        "maxScrolls": {
          "type": "integer",
          "description": "scrollUntilText 最大滚动次数，默认 8，上限 20"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_type",
    "description": "在输入框中输入中文、英文、表情或标点。支持先按坐标/nodeIndex/targetText/hint/resourceId 自动点击聚焦目标输入框，再清空、输入并回车提交。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "displayId": {
          "type": "integer",
          "description": "副屏操作须传入 app.launch 返回的 displayId"
        },
        "text": {
          "type": "string",
          "description": "输入文本，支持中文和表情"
        },
        "x": {
          "type": "integer",
          "description": "可选先点击聚焦的输入框 X 坐标"
        },
        "y": {
          "type": "integer",
          "description": "可选先点击聚焦的输入框 Y 坐标"
        },
        "nodeIndex": {
          "type": "integer",
          "description": "可选先聚焦的目标节点编号"
        },
        "targetText": {
          "type": "string",
          "description": "可选按文本定位目标输入框"
        },
        "hint": {
          "type": "string",
          "description": "可选按占位提示 hintText 定位目标输入框"
        },
        "contentDesc": {
          "type": "string",
          "description": "可选按无障碍描述定位目标输入框"
        },
        "resourceId": {
          "type": "string",
          "description": "可选按 resourceId 定位目标输入框"
        },
        "waitMs": {
          "type": "integer",
          "description": "定位目标输入框的最长等待毫秒数"
        },
        "clearFirst": {
          "type": "boolean",
          "description": "输入前是否清空当前输入框内容，默认 false"
        },
        "submit": {
          "type": "boolean",
          "description": "输入完成后是否触发回车/搜索提交，默认 false"
        }
      },
      "required": [
        "text"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_key",
    "description": "发送系统导航、媒体或硬件按键事件，支持 back、home、recents、notifications、quick_settings、enter、delete、volume_up、volume_down、power、wakeup、sleep、media_play_pause、screenshot 等。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "displayId": {
          "type": "integer",
          "description": "副屏操作须传入 app.launch 返回的 displayId"
        },
        "key": {
          "type": "string",
          "description": "按键名称或 Android KeyCode 数字"
        }
      },
      "required": [
        "key"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_app",
    "description": "list 列出应用，foreground 查前台，launch 后台直启应用（Root/Shizuku 走 am start 免手动打开，可选 url/wakeScreen），info 查版本和权限，permissions 查已授/未授权限，default_apps 查默认浏览器/短信/拨号，running 查近期任务，open_settings 打开详情，extract_apk 提取 APK。高危应用管理需用户开启开关：install/uninstall/stop/clear_data/freeze/unfreeze/grant/revoke/appops。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "displayId": {
          "type": "integer",
          "description": "副屏操作须传入 app.launch 返回的 displayId"
        },
        "operation": {
          "type": "string",
          "enum": [
            "list",
            "launch",
            "close_display",
            "foreground",
            "info",
            "permissions",
            "components",
            "default_apps",
            "running",
            "usage_stats",
            "memory",
            "open_settings",
            "extract_apk",
            "install",
            "uninstall",
            "stop",
            "clear_cache",
            "clear_data",
            "freeze",
            "unfreeze",
            "grant",
            "revoke",
            "appops",
            "battery_whitelist",
            "standby_bucket"
          ],
          "description": "操作类型，默认 list"
        },
        "packageName": {
          "type": "string",
          "description": "目标应用包名"
        },
        "name": {
          "type": "string",
          "description": "launch 模式可选按应用名称模糊匹配启动"
        },
        "url": {
          "type": "string",
          "description": "launch 模式可选直接携带要打开的 URL（如在浏览器直开网页）"
        },
        "wakeScreen": {
          "type": "boolean",
          "description": "Root/Shizuku 下启动前是否点亮并唤醒非安全锁屏，默认 true"
        },
        "exportedOnly": {
          "type": "boolean",
          "description": "components 模式是否仅列出导出组件，默认 true"
        },
        "bucket": {
          "type": "string",
          "enum": [
            "active",
            "working_set",
            "frequent",
            "rare",
            "restricted"
          ],
          "description": "standby_bucket 目标分桶"
        },
        "query": {
          "type": "string",
          "description": "list 模式的名称或包名过滤关键词"
        },
        "limit": {
          "type": "integer",
          "description": "list 模式最大返回条数，默认 60"
        },
        "apkPath": {
          "type": "string",
          "description": "install 的 APK 路径，可使用容器路径或 /sdcard 路径"
        },
        "destPath": {
          "type": "string",
          "description": "extract_apk 模式容器保存路径"
        },
        "permission": {
          "type": "string",
          "description": "grant 或 revoke 的 Android 权限名，如 android.permission.CAMERA"
        },
        "opName": {
          "type": "string",
          "description": "appops 操作名称，如 SYSTEM_ALERT_WINDOW / READ_CLIPBOARD_IN_BACKGROUND"
        },
        "mode": {
          "type": "string",
          "enum": [
            "get",
            "allow",
            "ignore",
            "deny",
            "default",
            "foreground",
            "list",
            "add",
            "remove"
          ],
          "description": "appops 或 battery_whitelist 操作模式"
        },
        "silent": {
          "type": "boolean",
          "description": "Root/Shizuku 下 install/uninstall 是否静默执行，默认 true"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_clipboard",
    "description": "在 Root chroot 或免 Root PRoot 中读取、写入或清空手机剪贴板（Root/Shizuku 支持后台剪贴板权限）。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "operation": {
          "type": "string",
          "enum": [
            "read",
            "write",
            "clear"
          ],
          "description": "read 读取 / write 写入 / clear 清空"
        },
        "text": {
          "type": "string",
          "description": "operation=write 时要写入剪贴板的文本"
        }
      },
      "required": [
        "operation"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_device",
    "description": "整机硬件与系统控制：telemetry 遥测，network_info 网络与蓝牙详情，battery_stats 电池详情，get_location 获取定位（需开启定位开关），volume 调音量，ringer_mode 响铃/震动/静音，torch 手电筒，vibrate 振动，media 媒体播放，brightness/auto_rotate/rotation/screen_timeout 显示设置，wifi/data/bluetooth/airplane/nfc/dark_mode/dnd/location/power_save/stay_awake/wake/sleep/dismiss_keyguard/wm_size/wm_density 系统级开关。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "operation": {
          "type": "string",
          "enum": [
            "telemetry",
            "network_info",
            "battery_stats",
            "sensors_thermal",
            "get_location",
            "wifi_list",
            "wifi_connect",
            "hotspot",
            "bluetooth_devices",
            "ime",
            "tts",
            "volume",
            "ringer_mode",
            "torch",
            "vibrate",
            "media",
            "brightness",
            "auto_rotate",
            "rotation",
            "screen_timeout",
            "wifi",
            "data",
            "bluetooth",
            "airplane",
            "nfc",
            "dark_mode",
            "dnd",
            "location",
            "power_save",
            "stay_awake",
            "wake",
            "sleep",
            "dismiss_keyguard",
            "wm_size",
            "wm_density"
          ],
          "description": "操作类型，默认 telemetry"
        },
        "enabled": {
          "type": "boolean",
          "description": "开关状态，用于 torch/wifi/data/bluetooth/airplane/nfc/dark_mode/dnd/auto_rotate/location/power_save/stay_awake/hotspot"
        },
        "mode": {
          "type": "string",
          "enum": [
            "normal",
            "vibrate",
            "silent",
            "list",
            "set"
          ],
          "description": "ringer_mode 响铃模式或 ime 的 list/set"
        },
        "ssid": {
          "type": "string",
          "description": "wifi_connect / hotspot 的 Wi-Fi SSID"
        },
        "security": {
          "type": "string",
          "enum": [
            "open",
            "wpa2",
            "wpa3"
          ],
          "description": "wifi_connect 加密方式"
        },
        "password": {
          "type": "string",
          "description": "wifi_connect / hotspot 密码"
        },
        "saved": {
          "type": "boolean",
          "description": "wifi_list 为 true 时列出已保存网络"
        },
        "imeId": {
          "type": "string",
          "description": "ime mode=set 时的目标输入法 ID"
        },
        "text": {
          "type": "string",
          "description": "tts 语音播报文本"
        },
        "lang": {
          "type": "string",
          "description": "tts 语言，如 zh/en/ja"
        },
        "rate": {
          "type": "number",
          "description": "tts 语速，0.5–2.5"
        },
        "stop": {
          "type": "boolean",
          "description": "tts 为 true 时停止播报"
        },
        "degrees": {
          "type": "integer",
          "description": "rotation 目标角度：0/90/180/270"
        },
        "stream": {
          "type": "string",
          "enum": [
            "music",
            "ring",
            "alarm",
            "notification",
            "call"
          ],
          "description": "volume 通道"
        },
        "level": {
          "type": "integer",
          "description": "volume 绝对挡位"
        },
        "percent": {
          "type": "integer",
          "description": "volume 或 brightness 百分比，范围为 0 至 100"
        },
        "delta": {
          "type": "integer",
          "description": "volume 相对增减"
        },
        "mute": {
          "type": "boolean",
          "description": "volume 静音开关"
        },
        "showUi": {
          "type": "boolean",
          "description": "调音量时是否显示系统音量条"
        },
        "durationMs": {
          "type": "integer",
          "description": "vibrate 振动时长为 30 至 2000 毫秒"
        },
        "command": {
          "type": "string",
          "enum": [
            "play_pause",
            "play",
            "pause",
            "next",
            "previous",
            "stop"
          ],
          "description": "media 控制指令"
        },
        "value": {
          "type": "string",
          "description": "brightness 为 1 至 255，wm_size 为 WxH 或 reset，wm_density 为数字或 reset"
        },
        "auto": {
          "type": "boolean",
          "description": "brightness 自动亮度开关"
        },
        "seconds": {
          "type": "integer",
          "description": "screen_timeout 息屏时间为 15 至 3600 秒"
        },
        "openPanelFallback": {
          "type": "boolean",
          "description": "免 Root 无法静默开关时是否弹出系统设置面板，默认 true"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_intent",
    "description": "跨应用直达与免手动打开浏览器：browser 自动识别默认浏览器并直开网页（Root/Shizuku 走 am start 后台直启，副屏模式亦可直接打开），open_url 打开深层链接，open_settings 打开设置，dial/sms_draft/email_draft/set_alarm/set_timer/share_file，以及 start_activity/start_service/broadcast。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "operation": {
          "type": "string",
          "enum": [
            "open_url",
            "browser",
            "open_settings",
            "dial",
            "sms_draft",
            "email_draft",
            "set_alarm",
            "set_timer",
            "share_file",
            "start_activity",
            "start_service",
            "broadcast"
          ],
          "description": "操作类型"
        },
        "url": {
          "type": "string",
          "description": "open_url / browser 的网页链接或 Deep Link"
        },
        "preferBrowser": {
          "type": "boolean",
          "description": "open_url 是否优先直接指定浏览器包名避免弹窗选择器"
        },
        "wakeScreen": {
          "type": "boolean",
          "description": "Root/Shizuku 下直达前是否唤醒非安全锁屏"
        },
        "displayId": {
          "type": "integer",
          "description": "可选指定副屏 displayId"
        },
        "foreground": {
          "type": "boolean",
          "description": "start_service 是否启动前台服务"
        },
        "page": {
          "type": "string",
          "description": "open_settings 目标页可选 main/wifi/bluetooth/apps/app_details/battery/location/accessibility/notifications/overlay/write_settings/display/sound/storage/developer/panel_internet/panel_volume/panel_nfc"
        },
        "packageName": {
          "type": "string",
          "description": "可选指定接收应用的包名"
        },
        "phone": {
          "type": "string",
          "description": "dial / sms_draft 的手机号"
        },
        "to": {
          "type": "string",
          "description": "email_draft 的收件邮箱"
        },
        "subject": {
          "type": "string",
          "description": "email_draft 主题"
        },
        "body": {
          "type": "string",
          "description": "sms_draft / email_draft 正文"
        },
        "hour": {
          "type": "integer",
          "description": "set_alarm 小时，0–23"
        },
        "minute": {
          "type": "integer",
          "description": "set_alarm 分钟，0–59"
        },
        "seconds": {
          "type": "integer",
          "description": "set_timer 秒数"
        },
        "message": {
          "type": "string",
          "description": "闹钟或倒计时备注"
        },
        "skipUi": {
          "type": "boolean",
          "description": "设闹钟/倒计时是否跳过确认界面，默认 true"
        },
        "path": {
          "type": "string",
          "description": "share_file 的容器或 /sdcard 文件路径"
        },
        "mimeType": {
          "type": "string",
          "description": "可选 MIME 类型"
        },
        "open": {
          "type": "boolean",
          "description": "share_file 为 true 时使用 ACTION_VIEW 打开而非分享"
        },
        "title": {
          "type": "string",
          "description": "分享选择器标题"
        },
        "action": {
          "type": "string",
          "description": "start_activity / start_service / broadcast 的 Intent Action"
        },
        "component": {
          "type": "string",
          "description": "start_activity / start_service 组件名，格式为 pkg/cls"
        },
        "data": {
          "type": "string",
          "description": "start_activity 的 Data URI"
        },
        "extras": {
          "type": "object",
          "description": "Intent 附加键值 extras"
        }
      },
      "required": [
        "operation"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_notification",
    "description": "在 chroot 或 PRoot 中使用 list 读取通知，otp 提取近期验证码，reply 直接回复，action 点击按钮，dismiss 清除通知，post 发送本地提醒通知。auto_grant 自动授权通知监听，需要 Root 或 Shizuku。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "operation": {
          "type": "string",
          "enum": [
            "status",
            "list",
            "otp",
            "wait",
            "reply",
            "action",
            "dismiss",
            "post",
            "auto_grant"
          ],
          "description": "操作类型，默认 list"
        },
        "query": {
          "type": "string",
          "description": "list / wait 过滤关键词"
        },
        "packageName": {
          "type": "string",
          "description": "list / wait 按包名过滤"
        },
        "limit": {
          "type": "integer",
          "description": "list 最大条数，默认 40"
        },
        "maxAgeSec": {
          "type": "integer",
          "description": "otp 查找最近多少秒内的验证码，默认 600"
        },
        "timeoutSec": {
          "type": "integer",
          "description": "wait 最长等待秒数，3–120，默认 30"
        },
        "lookbackSec": {
          "type": "integer",
          "description": "wait 回溯窗口秒数，默认 2"
        },
        "key": {
          "type": "string",
          "description": "list 返回的通知 key"
        },
        "title": {
          "type": "string",
          "description": "post 本地提醒标题"
        },
        "text": {
          "type": "string",
          "description": "reply 回复文本或 post 本地提醒正文"
        },
        "id": {
          "type": "integer",
          "description": "post 可选通知 ID"
        },
        "actionIndex": {
          "type": "integer",
          "description": "action 按钮索引，默认 0"
        },
        "clearAll": {
          "type": "boolean",
          "description": "dismiss 为 true 时清空全部可清除通知"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_sms",
    "description": "受用户独立开关与安全护栏保护的短信能力：list/search/threads 读取短信，otp 提取近期短信验证码，send 发送短信（高危外发，受独立开关、号码白名单、每分钟频控与强制确认弹窗保护），draft 打开短信草稿。chroot 优先原生或 Root content 查询，PRoot 走系统运行时权限。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "operation": {
          "type": "string",
          "enum": [
            "status",
            "list",
            "search",
            "read",
            "threads",
            "otp",
            "wait_otp",
            "mark_read",
            "send",
            "draft"
          ],
          "description": "操作类型，默认 list"
        },
        "box": {
          "type": "string",
          "enum": [
            "all",
            "inbox",
            "sent",
            "draft"
          ],
          "description": "短信箱筛选，默认 all"
        },
        "query": {
          "type": "string",
          "description": "按内容或号码过滤关键词"
        },
        "address": {
          "type": "string",
          "description": "按收发号码过滤"
        },
        "id": {
          "type": "string",
          "description": "mark_read 短信 ID"
        },
        "threadId": {
          "type": "string",
          "description": "mark_read 会话 ID"
        },
        "limit": {
          "type": "integer",
          "description": "最大条数，默认 30"
        },
        "maxAgeSec": {
          "type": "integer",
          "description": "otp 查找时间窗（秒），默认 600"
        },
        "timeoutSec": {
          "type": "integer",
          "description": "wait_otp 最长等待秒数，5–120，默认 45"
        },
        "lookbackSec": {
          "type": "integer",
          "description": "wait_otp 回溯窗口秒数，默认 5"
        },
        "phone": {
          "type": "string",
          "description": "send / draft 收件人电话号码"
        },
        "body": {
          "type": "string",
          "description": "send / draft 短信正文（不超过 1000 字）"
        },
        "simSlot": {
          "type": "integer",
          "description": "双卡设备可选卡槽索引（0 或 1）"
        },
        "draftFallback": {
          "type": "boolean",
          "description": "无 SEND_SMS 权限时是否降级打开短信草稿"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_contacts",
    "description": "受用户「读取与管理通讯录」开关保护：list/search/lookup 查询联系人姓名与号码，add 新建联系人（需确认）。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "operation": {
          "type": "string",
          "enum": [
            "status",
            "list",
            "search",
            "lookup",
            "add",
            "delete"
          ],
          "description": "操作类型，默认 list"
        },
        "query": {
          "type": "string",
          "description": "按姓名或号码搜索关键词"
        },
        "phone": {
          "type": "string",
          "description": "lookup 号码反查或 add 的手机号"
        },
        "name": {
          "type": "string",
          "description": "add 新建联系人姓名"
        },
        "contactId": {
          "type": "string",
          "description": "delete 目标联系人 ID"
        },
        "limit": {
          "type": "integer",
          "description": "最大返回条数，默认 50"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_phone",
    "description": "受用户「通话记录与拨号控制」开关保护：state 查询通话与运营商状态，call_log 读取通话记录，dial 预填拨号盘，call 直接拨打电话（高危外呼，受白名单、频控与确认弹窗保护），answer/end_call 接听或挂断。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "operation": {
          "type": "string",
          "enum": [
            "status",
            "state",
            "sim_info",
            "call_log",
            "dial",
            "call",
            "answer",
            "end_call"
          ],
          "description": "操作类型，默认 state"
        },
        "phone": {
          "type": "string",
          "description": "dial / call 目标号码"
        },
        "query": {
          "type": "string",
          "description": "call_log 过滤关键词"
        },
        "limit": {
          "type": "integer",
          "description": "call_log 最大条数，默认 30"
        },
        "dialFallback": {
          "type": "boolean",
          "description": "PRoot 未授权 CALL_PHONE 时是否降级打开拨号盘，默认 true"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_data",
    "description": "全手机结构化数据访问：calendar_list/calendar_events/calendar_add 读写日历日程，media_list/media_search/downloads 查询手机照片、截图、视频、音频与下载文件，content_query/insert/update/delete 受安全护栏保护的通用 Android ContentProvider 访问（Root/Shizuku + 允许系统命令）。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "operation": {
          "type": "string",
          "enum": [
            "status",
            "calendar_list",
            "calendar_events",
            "calendar_add",
            "calendar_delete",
            "alarms",
            "media_list",
            "media_search",
            "downloads",
            "content_query",
            "content_insert",
            "content_update",
            "content_delete"
          ],
          "description": "操作类型"
        },
        "eventId": {
          "type": "string",
          "description": "calendar_delete 目标日程事件 ID"
        },
        "kind": {
          "type": "string",
          "enum": [
            "images",
            "photos",
            "screenshots",
            "videos",
            "audio",
            "downloads",
            "all"
          ],
          "description": "media_list 媒体类型"
        },
        "query": {
          "type": "string",
          "description": "日程或媒体文件名过滤关键词"
        },
        "limit": {
          "type": "integer",
          "description": "最大返回条数"
        },
        "fromMs": {
          "type": "integer",
          "description": "calendar_events 起始时间戳（毫秒）"
        },
        "toMs": {
          "type": "integer",
          "description": "calendar_events 结束时间戳（毫秒）"
        },
        "calendarId": {
          "type": "integer",
          "description": "calendar_add 目标日历 ID"
        },
        "title": {
          "type": "string",
          "description": "calendar_add 日程标题"
        },
        "description": {
          "type": "string",
          "description": "calendar_add 日程备注"
        },
        "location": {
          "type": "string",
          "description": "calendar_add 日程地点"
        },
        "startMs": {
          "type": "integer",
          "description": "calendar_add 开始时间戳（毫秒）"
        },
        "endMs": {
          "type": "integer",
          "description": "calendar_add 结束时间戳（毫秒）"
        },
        "uri": {
          "type": "string",
          "description": "content_* 目标 content:// URI（硬拒绝凭据与锁屏 URI）"
        },
        "projection": {
          "type": "string",
          "description": "content_query 冒号分隔字段名，如 _id:name"
        },
        "where": {
          "type": "string",
          "description": "content_* WHERE 条件"
        },
        "sort": {
          "type": "string",
          "description": "content_query 排序表达式"
        },
        "values": {
          "type": "object",
          "description": "content_insert/update 字段键值对象"
        }
      },
      "required": [
        "operation"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_files",
    "description": "在手机与 Linux 容器间传输与检索文件。list 列目录，stat 查看属性，search 按文件名搜索，mkdir 建目录，pull 下载到容器，push 推送到手机并刷新媒体库，delete 删除文件，media_scan 扫描媒体库。免 Root 模式可访问 /sdcard 共享存储。Root 模式仍受路径安全策略限制。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "operation": {
          "type": "string",
          "enum": [
            "list",
            "stat",
            "search",
            "mkdir",
            "pull",
            "push",
            "delete",
            "media_scan"
          ],
          "description": "操作类型，默认 list"
        },
        "hostPath": {
          "type": "string",
          "description": "仅 list/search 可省略。delete 递归删除指定绝对路径及全部子项，禁止系统和共享存储根目录。"
        },
        "guestPath": {
          "type": "string",
          "description": "Linux 容器侧绝对路径，如 /home/agent/workspace/a.pdf"
        },
        "query": {
          "type": "string",
          "description": "search 文件名关键词"
        },
        "maxDepth": {
          "type": "integer",
          "description": "search 最大目录深度，1–8，默认 4"
        },
        "limit": {
          "type": "integer",
          "description": "list/search 最大条目数，默认 100"
        }
      },
      "if": {
        "required": [
          "operation"
        ],
        "properties": {
          "operation": {
            "enum": [
              "delete",
              "push",
              "pull",
              "media_scan",
              "stat",
              "mkdir"
            ]
          }
        }
      },
      "then": {
        "required": [
          "hostPath"
        ],
        "properties": {
          "hostPath": {
            "type": "string",
            "pattern": "^/"
          }
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_mobile_host",
    "description": "执行 Android 系统命令（主屏与独立副屏均可用）。先查 mobileStatus 的 hostShell。Root 驱动可直接执行 Root 命令，Shizuku 以授权 UID 执行。Linux 权限独立。用户须开启「执行系统命令」。支持 shell、logcat、settings_get、settings_put、getprop、setprop、dumpsys、ps 和 service_list。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "operation": {
          "type": "string",
          "enum": [
            "shell",
            "logcat",
            "settings_get",
            "settings_put",
            "getprop",
            "setprop",
            "dumpsys",
            "ps",
            "service_list"
          ],
          "description": "操作类型，默认 shell"
        },
        "command": {
          "type": "string",
          "description": "operation=shell 时的 Android 宿主命令"
        },
        "timeoutSec": {
          "type": "integer",
          "description": "超时秒数，1–90，默认 20"
        },
        "lines": {
          "type": "integer",
          "description": "logcat 行数，10–600，默认 120"
        },
        "tag": {
          "type": "string",
          "description": "logcat 过滤 tag"
        },
        "level": {
          "type": "string",
          "enum": [
            "V",
            "D",
            "I",
            "W",
            "E"
          ],
          "description": "logcat 最低级别，默认 D"
        },
        "packageName": {
          "type": "string",
          "description": "logcat 按包名过滤"
        },
        "clear": {
          "type": "boolean",
          "description": "logcat 为 true 时清空日志缓冲区"
        },
        "namespace": {
          "type": "string",
          "enum": [
            "system",
            "secure",
            "global"
          ],
          "description": "settings_get/put 命名空间"
        },
        "key": {
          "type": "string",
          "description": "settings 或 prop 键名"
        },
        "value": {
          "type": "string",
          "description": "settings_put 或 setprop 写入值"
        },
        "service": {
          "type": "string",
          "description": "dumpsys 目标服务名，如 battery/window/meminfo/package"
        },
        "args": {
          "type": "string",
          "description": "dumpsys 附加参数"
        },
        "query": {
          "type": "string",
          "description": "ps 进程名过滤关键词"
        }
      },
      "additionalProperties": false
    }
  }
];

export const MCP_MOBILE_ACTIONS = Object.freeze({
  "galiais_mobile_status": "mobileStatus",
  "galiais_mobile_observe": "mobileObserve",
  "galiais_mobile_batch": "mobileBatch",
  "galiais_mobile_screenshot": "mobileScreenshot",
  "galiais_mobile_ui_tree": "mobileUiTree",
  "galiais_mobile_tap": "mobileTap",
  "galiais_mobile_swipe": "mobileSwipe",
  "galiais_mobile_type": "mobileType",
  "galiais_mobile_key": "mobileKey",
  "galiais_mobile_app": "mobileApp",
  "galiais_mobile_clipboard": "mobileClipboard",
  "galiais_mobile_device": "mobileDevice",
  "galiais_mobile_intent": "mobileIntent",
  "galiais_mobile_notification": "mobileNotification",
  "galiais_mobile_sms": "mobileSms",
  "galiais_mobile_contacts": "mobileContacts",
  "galiais_mobile_phone": "mobilePhone",
  "galiais_mobile_data": "mobileData",
  "galiais_mobile_files": "mobileFiles",
  "galiais_mobile_host": "mobileHost"
});
