// PurrCat 插件生命周期与调试 MCP 工具定义（单一职责：仅含插件域）。
export const MCP_PLUGIN_TOOLS = [
  {
    "name": "galiais_plugin_list",
    "description": "列出核心、内置、本地和社区插件，返回运行代际、状态、授权、命令、面板、输入栏槽位、覆盖标记和快照数。",
    "inputSchema": {
      "type": "object",
      "properties": {},
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_plugin_read",
    "description": "读取指定本地/社区/覆写插件的 galiais-plugin.json 清单与全部源码文件；核心内核插件禁止覆写。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "pluginId": {
          "type": "string",
          "description": "目标插件 ID，例如 local.hello.kit"
        }
      },
      "required": [
        "pluginId"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_plugin_scaffold",
    "description": "创建本地插件模板并立即激活。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "id": {
          "type": "string",
          "description": "插件 ID 由小写字母、数字、点、短横线和下划线组成，例如 local.git.summary"
        },
        "name": {
          "type": "string",
          "description": "插件展示名称"
        },
        "description": {
          "type": "string",
          "description": "插件功能简介"
        },
        "template": {
          "type": "string",
          "enum": [
            "basic",
            "sdui",
            "hook",
            "translator",
            "flow",
            "bot",
            "driver"
          ]
        },
        "executionTier": {
          "type": "string",
          "enum": [
            "process-isolated",
            "worker-isolated",
            "trusted-in-process"
          ],
          "description": "默认 process-isolated（强隔离安全沙箱）"
        }
      },
      "required": [
        "id",
        "name"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_plugin_validate",
    "description": "只读预检插件清单和源码。校验核心插件保护、Manifest、路径和静态安全规则，并用 node --check 检查语法。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "pluginId": {
          "type": "string",
          "description": "目标插件 ID"
        },
        "manifest": {
          "type": "object",
          "description": "完整 galiais-plugin.json 对象"
        },
        "files": {
          "type": "object",
          "description": "相对路径到文本源码的映射，如 {\"index.mjs\": \"export async function activate(ctx){...}\"}"
        }
      },
      "required": [
        "pluginId",
        "manifest",
        "files"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_plugin_apply",
    "description": "预检插件语法和安全规则，保存旧版快照后原子写入并重载插件。激活失败时自动回滚并返回错误堆栈。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "pluginId": {
          "type": "string",
          "description": "目标插件 ID，允许更新本地、社区和非 core 内置插件"
        },
        "manifest": {
          "type": "object",
          "description": "完整 galiais-plugin.json 对象"
        },
        "files": {
          "type": "object",
          "description": "相对路径到源码文本的映射，须包含 entrypoint 指定的入口文件"
        },
        "expectedGenerationId": {
          "type": "string",
          "description": "读取源码时返回的 generationId，版本变化时拒绝覆盖"
        },
        "note": {
          "type": "string",
          "description": "写入快照元数据的变更说明"
        },
        "dryRun": {
          "type": "boolean",
          "description": "为 true 时仅执行预检不落盘"
        }
      },
      "required": [
        "pluginId",
        "manifest",
        "files"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_plugin_patch",
    "description": "增量编辑或删除插件中的单个源码文件（无需重传整个插件包），自动保存快照并原子热重载。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "pluginId": {
          "type": "string",
          "description": "目标插件 ID"
        },
        "filePath": {
          "type": "string",
          "description": "相对插件根目录的文件路径，如 index.mjs"
        },
        "content": {
          "type": "string",
          "description": "直接替换整文件的新内容（与 oldText/newText 二选一）"
        },
        "oldText": {
          "type": "string",
          "description": "局部替换的目标原文本"
        },
        "newText": {
          "type": "string",
          "description": "局部替换的新文本"
        },
        "replaceAll": {
          "type": "boolean",
          "description": "是否替换所有匹配项"
        },
        "deleteFile": {
          "type": "boolean",
          "description": "为 true 时删除该辅助文件"
        },
        "expectedGenerationId": {
          "type": "string",
          "description": "读取源码时返回的 generationId"
        },
        "note": {
          "type": "string",
          "description": "写入快照元数据的变更说明"
        },
        "dryRun": {
          "type": "boolean",
          "description": "为 true 时仅预检不落盘"
        }
      },
      "required": [
        "pluginId",
        "filePath"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_plugin_reload",
    "description": "传入 pluginId 重载指定插件，省略时重载全部插件，无需重启应用。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "pluginId": {
          "type": "string",
          "description": "可选；指定时仅增量重载该插件"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_plugin_test",
    "description": "测试已激活插件的 command 命令、panel 面板、rpc 接口、slot 槽位或 hook 钩子，返回耗时、输出和最近日志。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "pluginId": {
          "type": "string",
          "description": "目标插件 ID"
        },
        "kind": {
          "type": "string",
          "enum": [
            "command",
            "panel",
            "rpc",
            "slot",
            "hook"
          ],
          "description": "测试目标类型"
        },
        "target": {
          "type": "string",
          "description": "命令名、面板 ID、RPC 方法名、槽位 ID 或 beforePrompt/afterResponse"
        },
        "args": {
          "type": "string",
          "description": "command 模式的文本参数"
        },
        "params": {
          "type": "object",
          "description": "rpc 模式的参数对象"
        },
        "cwd": {
          "type": "string",
          "description": "可选工作区目录"
        }
      },
      "required": [
        "pluginId",
        "kind"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_plugin_metrics",
    "description": "查看插件激活时间、调用耗时、错误、服务端点和可调试的 RPC 方法。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "pluginId": {
          "type": "string",
          "description": "目标插件 ID"
        }
      },
      "required": [
        "pluginId"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_plugin_logs",
    "description": "获取指定插件最近运行日志、当前状态、激活错误与授权能力明细。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "pluginId": {
          "type": "string",
          "description": "目标插件 ID"
        }
      },
      "required": [
        "pluginId"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_plugin_snapshots",
    "description": "按时间从新到旧列出指定插件的源码快照，供回滚时选择。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "pluginId": {
          "type": "string",
          "description": "目标插件 ID"
        }
      },
      "required": [
        "pluginId"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_plugin_rollback",
    "description": "回滚到指定快照，默认使用最近一次快照。已覆盖的内置插件可恢复到 APK 原版。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "pluginId": {
          "type": "string",
          "description": "目标插件 ID"
        },
        "snapshotId": {
          "type": "string",
          "description": "指定历史快照 ID，留空恢复最新快照"
        },
        "expectedGenerationId": {
          "type": "string",
          "description": "插件运行代次"
        },
        "restoreBuiltin": {
          "type": "boolean",
          "description": "为 true 时移除内置插件的磁盘覆写并恢复原版"
        }
      },
      "required": [
        "pluginId"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_plugin_install_deps",
    "description": "为本地插件安装 npm 依赖。插件须声明 deps.npm。使用已配置的镜像和代理，强制启用 --ignore-scripts 禁止安装脚本。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "pluginId": {
          "type": "string",
          "description": "目标插件 ID"
        },
        "packages": {
          "type": "array",
          "items": {
            "type": "string"
          },
          "description": "待安装的 npm 包列表，如 [\"zod@3\", \"marked\"]"
        },
        "dryRun": {
          "type": "boolean",
          "description": "为 true 时仅校验包名与权限，不执行安装"
        }
      },
      "required": [
        "pluginId",
        "packages"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_plugin_test_sdui",
    "description": "渲染并校验通过 ctx.ui.registerSurface 注册的 Compose SDUI 页面，返回节点数、AST 校验结果和完整结构。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "pluginId": {
          "type": "string",
          "description": "目标插件 ID"
        },
        "surfaceId": {
          "type": "string",
          "description": "可选；目标 SDUI 页面 ID，留空则自动测试首个页面"
        },
        "cwd": {
          "type": "string",
          "description": "可选工作区目录"
        },
        "params": {
          "type": "object",
          "description": "可选页面渲染参数"
        }
      },
      "required": [
        "pluginId"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_plugin_test_driver",
    "description": "使用 kind=driver 测试 Agent 驱动，使用 kind=translator 测试协议转换器。返回流式输出或转换后的协议数据。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "kind": {
          "type": "string",
          "enum": [
            "driver",
            "translator"
          ],
          "description": "测试目标类型"
        },
        "id": {
          "type": "string",
          "description": "驱动 ID 或协议转换器 ID"
        },
        "prompt": {
          "type": "string",
          "description": "kind=driver 时的测试提示词"
        },
        "request": {
          "type": "object",
          "description": "kind=translator 时的模拟入站请求对象"
        },
        "response": {
          "type": "object",
          "description": "kind=translator 时可选的模拟上游响应对象"
        },
        "cwd": {
          "type": "string",
          "description": "可选工作区目录"
        }
      },
      "required": [
        "kind",
        "id"
      ],
      "additionalProperties": false
    }
  }
];

export const MCP_PLUGIN_ACTIONS = Object.freeze({
  "galiais_plugin_list": "list",
  "galiais_plugin_read": "read",
  "galiais_plugin_scaffold": "scaffold",
  "galiais_plugin_validate": "validate",
  "galiais_plugin_apply": "apply",
  "galiais_plugin_patch": "patch",
  "galiais_plugin_reload": "reload",
  "galiais_plugin_test": "test",
  "galiais_plugin_metrics": "metrics",
  "galiais_plugin_logs": "logs",
  "galiais_plugin_snapshots": "snapshots",
  "galiais_plugin_rollback": "rollback",
  "galiais_plugin_install_deps": "installDeps",
  "galiais_plugin_test_sdui": "testSdui",
  "galiais_plugin_test_driver": "testDriver"
});
