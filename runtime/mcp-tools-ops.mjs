// PurrCat 宿主运维、文件、自构建、工具链与安全审计 MCP 工具定义。
export const MCP_OPS_TOOLS = [
  {
    "name": "galiais_studio_override",
    "description": "管理 ~/.galiais/studio-overrides/ 中允许替换的离线渲染器。支持列出、读取、语法校验、备份后替换、回滚和恢复 APK 原版。安全模式下禁用替换。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "action": {
          "type": "string",
          "enum": [
            "list",
            "read",
            "apply",
            "rollback",
            "reset"
          ],
          "description": "操作类型"
        },
        "fileName": {
          "type": "string",
          "enum": [
            "artifact-viewer.html",
            "artifact-renderer.js",
            "artifact-latex.js",
            "artifact-mermaid.js"
          ],
          "description": "目标渲染器文件名"
        },
        "content": {
          "type": "string",
          "description": "action=apply 时的完整文件内容"
        },
        "snapshotId": {
          "type": "string",
          "description": "action=rollback 时可选指定历史快照 ID"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_self_build",
    "description": "在「设置 → 本机构建 APK」中启用并授权后，可构建 ARM64 APK。status 检查工具链和心跳，build 仅编译，apply 安装指定 APK。build_and_apply 运行单测、编译并校验签名，按设置在回复结束后自动安装、弹窗确认或保留 APK 供手动安装。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "action": {
          "type": "string",
          "enum": [
            "status",
            "build",
            "build_and_apply",
            "apply"
          ],
          "description": "操作类型，build_and_apply 按配置构建并安装"
        },
        "repoDir": {
          "type": "string",
          "description": "可选；覆盖配置中的 PurrCat 源码仓库目录"
        },
        "variant": {
          "type": "string",
          "enum": [
            "debug",
            "release"
          ],
          "description": "覆盖构建变体，可选 debug 或 release"
        },
        "apkPath": {
          "type": "string",
          "description": "action=apply 时的候选 APK 路径"
        },
        "confirmInstall": {
          "type": "boolean",
          "description": "非 auto 模式下，action=apply 需传 true。build_and_apply 遵循已设置的安装确认策略"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_file_read",
    "description": "按行分页读取文件。识别 UTF-8、BOM、GB18030、GBK、UTF-16 和 CRLF、LF 换行。检查文件前 8 KB，拒绝二进制、ELF 和 SQLite 文件。大文件按需流式读取，返回的 sha256 可用于 galiais_file_edit 并发校验。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "path": {
          "type": "string",
          "description": "用户目录内的绝对路径或相对 cwd 的路径"
        },
        "cwd": {
          "type": "string",
          "description": "可选工作目录，解析相对路径时使用"
        },
        "startLine": {
          "type": "integer",
          "description": "起始行号从 1 开始，默认 1"
        },
        "endLine": {
          "type": "integer",
          "description": "结束行号从 1 开始，包含该行"
        },
        "limit": {
          "type": "integer",
          "description": "最多返回的行数，默认上限为 4000 行或 256 KB"
        },
        "encoding": {
          "type": "string",
          "description": "强制使用 utf-8、utf-8-bom、gb18030、utf-16le 或 utf-16be 编码"
        }
      },
      "required": [
        "path"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_file_edit",
    "description": "用 edits[] 或 oldText 和 newText 原子替换文本，也可用 startLine 到 endLine 流式编辑大文件。expectedSha256 用于防止覆盖并发修改。保留原编码、BOM、换行、POSIX 权限和符号链接。写入前保存检查点，返回 Myers 差异。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "path": {
          "type": "string",
          "description": "目标文件路径"
        },
        "cwd": {
          "type": "string",
          "description": "可选工作目录"
        },
        "oldText": {
          "type": "string",
          "description": "单段替换时的原精确文本片段"
        },
        "newText": {
          "type": "string",
          "description": "单段替换或行区间替换的新文本"
        },
        "replaceAll": {
          "type": "boolean",
          "description": "是否替换全部匹配项，默认 false，要求唯一匹配"
        },
        "edits": {
          "type": "array",
          "description": "原子多段替换列表，任一匹配失败整体不落盘",
          "items": {
            "type": "object",
            "properties": {
              "oldText": {
                "type": "string"
              },
              "newText": {
                "type": "string"
              },
              "replaceAll": {
                "type": "boolean"
              }
            },
            "required": [
              "oldText",
              "newText"
            ],
            "additionalProperties": false
          }
        },
        "startLine": {
          "type": "integer",
          "description": "起始行号从 1 开始，与 endLine 和 newText 配合进行流式替换"
        },
        "endLine": {
          "type": "integer",
          "description": "结束行号从 1 开始，包含该行"
        },
        "expectedSha256": {
          "type": "string",
          "description": "galiais_file_read 返回的 sha256，校验不一致时中止写入"
        },
        "sessionId": {
          "type": "string",
          "description": "可选会话 ID，用于归档写前检查点"
        }
      },
      "required": [
        "path"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_file_create",
    "description": "默认用 O_EXCL 独占创建文件，保留已有文件并自动创建父目录。.sh 或含 Shebang 的脚本默认权限为 0755。可指定编码和换行，写入前保留检查点以便撤回。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "path": {
          "type": "string",
          "description": "新文件路径，支持多级相对路径，例如 src/utils/cache.kt"
        },
        "cwd": {
          "type": "string",
          "description": "可选工作目录"
        },
        "content": {
          "type": "string",
          "description": "初始文本，默认为空"
        },
        "conflictPolicy": {
          "type": "string",
          "enum": [
            "fail_if_exists",
            "auto_rename",
            "overwrite_with_backup"
          ],
          "description": "重名策略，默认 fail_if_exists，禁止覆盖"
        },
        "encoding": {
          "type": "string",
          "description": "指定编码，可选 utf-8、utf-8-bom、gb18030 或 utf-16le"
        },
        "lineEnding": {
          "type": "string",
          "enum": [
            "LF",
            "CRLF"
          ],
          "description": "换行符默认为 LF"
        },
        "mode": {
          "type": "string",
          "description": "八进制权限，如 644 或 755。脚本默认 755"
        },
        "sessionId": {
          "type": "string",
          "description": "可选会话 ID"
        }
      },
      "required": [
        "path"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_file_search",
    "description": "PurrCat 超大文件零 OOM 流式单文件检索：支持子串或正则、自动识别 GBK/UTF-16 与二进制拦截，返回命中行号与预览片段。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "path": {
          "type": "string",
          "description": "目标文件路径"
        },
        "cwd": {
          "type": "string",
          "description": "可选工作目录"
        },
        "query": {
          "type": "string",
          "description": "检索关键词或正则表达式"
        },
        "useRegex": {
          "type": "boolean",
          "description": "是否按正则匹配，默认 false"
        },
        "caseSensitive": {
          "type": "boolean",
          "description": "是否区分大小写，默认 false"
        },
        "maxHits": {
          "type": "integer",
          "description": "最大命中数，默认 80，上限 200"
        }
      },
      "required": [
        "path",
        "query"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_file_revert",
    "description": "将文件恢复到最近一次修改前的状态。回滚前备份当前内容，新建文件会被删除。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "path": {
          "type": "string",
          "description": "目标文件路径"
        },
        "cwd": {
          "type": "string",
          "description": "可选工作目录"
        },
        "checkpointId": {
          "type": "string",
          "description": "可选指定检查点 ID，留空默认回滚最近一次修改"
        },
        "sessionId": {
          "type": "string",
          "description": "可选会话 ID"
        }
      },
      "required": [
        "path"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_toolchains",
    "description": "管理 Go、Zig、Rust、C/C++、Python 和 uv、Node、pnpm、Bun、OpenJDK、Android SDK、Gradle、Kotlin、Maven、.NET、Dart 和 WASI SDK。可查询历史版本、校验 SHA-256 或 SHA-512、切换或卸载版本、停止任务、更换镜像和清理缓存。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "action": {
          "type": "string",
          "enum": [
            "list",
            "versions",
            "install",
            "use",
            "uninstall",
            "cancel",
            "mirror_preset",
            "caches",
            "clean_caches"
          ],
          "description": "操作类型"
        },
        "id": {
          "type": "string",
          "enum": [
            "go",
            "zig",
            "rust",
            "cpp-apt",
            "python",
            "node",
            "pnpm",
            "bun",
            "java",
            "android-sdk",
            "gradle",
            "kotlin",
            "maven",
            "dotnet",
            "dart",
            "wasi-sdk"
          ],
          "description": "目标编译器或 SDK ID"
        },
        "version": {
          "type": "string",
          "description": "安装、切换或卸载的版本号，如 1.23.6 或 android-36。留空使用推荐稳定版"
        },
        "setDefault": {
          "type": "boolean",
          "description": "安装完成后是否设为默认激活版本，默认 true"
        },
        "refresh": {
          "type": "boolean",
          "description": "versions 时是否强制跳过缓存刷新官方索引"
        },
        "extraTargets": {
          "type": "array",
          "items": {
            "type": "string"
          },
          "description": "Rust 交叉编译目标或 Android SDK 组件，如 platform-tools、build-tools、arm64-aapt2 或 ndk;版本号"
        },
        "aptComponents": {
          "type": "array",
          "items": {
            "type": "string"
          },
          "description": "可选：cpp-apt 细选安装的 Ubuntu 软件包列表"
        },
        "preset": {
          "type": "string",
          "enum": [
            "cn",
            "official"
          ],
          "description": "mirror_preset 可选 cn 国内镜像或 official 官方源"
        },
        "ids": {
          "type": "array",
          "items": {
            "type": "string"
          },
          "description": "clean_caches 要清理的缓存项 ID 列表"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_deps",
    "description": "扫描 Node、Go、Rust、Python、Gradle、Maven、Dart、.NET、CMake 和 Zig 项目清单与版本约束。支持安装、添加、移除和检查依赖更新，以及搜索、更新、安装和卸载 Ubuntu APT 软件包。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "action": {
          "type": "string",
          "enum": [
            "scan",
            "install",
            "add",
            "remove",
            "outdated",
            "tidy",
            "apt_list",
            "apt_search",
            "apt_update",
            "apt_install",
            "apt_remove"
          ],
          "description": "操作类型"
        },
        "cwd": {
          "type": "string",
          "description": "目标项目目录"
        },
        "ecosystem": {
          "type": "string",
          "enum": [
            "node",
            "go",
            "rust",
            "python",
            "maven",
            "dart",
            "dotnet"
          ],
          "description": "项目语言生态"
        },
        "packages": {
          "type": "array",
          "items": {
            "type": "string"
          },
          "description": "要安装/添加/卸载的包名列表"
        },
        "dev": {
          "type": "boolean",
          "description": "添加到开发依赖 devDependencies"
        },
        "query": {
          "type": "string",
          "description": "APT 搜索或过滤关键词"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_compile",
    "description": "在手机上编译或测试工程和单个文件。支持 Go、Zig、Rust 交叉编译及 C/C++、Java、Kotlin、Dart、.NET、Gradle、Maven、Node 和 WASI 构建。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "cwd": {
          "type": "string",
          "description": "项目或源文件目录"
        },
        "ecosystem": {
          "type": "string",
          "enum": [
            "auto",
            "go",
            "rust",
            "node",
            "gradle",
            "maven",
            "dotnet",
            "dart",
            "cpp",
            "zig"
          ],
          "description": "构建类型默认为 auto，自动识别项目"
        },
        "file": {
          "type": "string",
          "description": "单文件编译目标，如 main.c / main.cpp / main.go / main.rs / Main.java / Main.kt / main.dart"
        },
        "targetOs": {
          "type": "string",
          "enum": [
            "linux",
            "windows",
            "darwin"
          ],
          "description": "交叉编译目标操作系统"
        },
        "targetArch": {
          "type": "string",
          "enum": [
            "amd64",
            "arm64"
          ],
          "description": "交叉编译目标架构"
        },
        "outputPath": {
          "type": "string",
          "description": "自定义产物输出路径"
        },
        "command": {
          "type": "string",
          "description": "自定义编译命令"
        },
        "args": {
          "type": "array",
          "items": {
            "type": "string"
          },
          "description": "自定义编译参数"
        }
      },
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_irq_poll",
    "description": "对外部监控对象执行一次确定性 IRQ 探针评估（QUIET / WAKE / TERMINAL / FALLBACK），避免空烧模型 Token。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "subjectKind": {
          "type": "string"
        },
        "subjectId": {
          "type": "string"
        },
        "jobId": {
          "type": "string"
        },
        "tick": {
          "type": "object"
        }
      },
      "required": [
        "subjectKind",
        "subjectId",
        "tick"
      ],
      "additionalProperties": true
    }
  },
  {
    "name": "galiais_ledger_read",
    "description": "读取当前会话的事件溯源工作账本（goal/phase/next/tried/artifacts/events）。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "slotKey": {
          "type": "string"
        },
        "budgetChars": {
          "type": "number"
        }
      },
      "required": [
        "slotKey"
      ],
      "additionalProperties": true
    }
  },
  {
    "name": "galiais_ledger_record",
    "description": "向当前会话的事件溯源工作账本追加一条原子状态更新并返回 durable 落盘回执。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "slotKey": {
          "type": "string"
        },
        "unitId": {
          "type": "string"
        },
        "update": {
          "type": "object"
        }
      },
      "required": [
        "slotKey",
        "update"
      ],
      "additionalProperties": true
    }
  },
  {
    "name": "galiais_learn_add",
    "description": "记录一条持久化经验/教训（自动经过反注入、易变事实与来源门控校验）。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "rule": {
          "type": "string"
        },
        "negative": {
          "type": "string"
        },
        "category": {
          "type": "string"
        },
        "applies": {
          "type": "string"
        },
        "repoScope": {
          "type": "string"
        }
      },
      "required": [
        "rule"
      ],
      "additionalProperties": true
    }
  },
  {
    "name": "galiais_memory_recall",
    "description": "使用 CJK 双字切分 + BM25 + 遗忘曲线召回长期语义/情景记忆。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "query": {
          "type": "string"
        },
        "projectDir": {
          "type": "string"
        },
        "limit": {
          "type": "number"
        }
      },
      "required": [
        "query"
      ],
      "additionalProperties": true
    }
  },
  {
    "name": "galiais_security_verify_audit",
    "description": "流式校验 HMAC-SHA256 哈希链安全审计日志（SEL）完整性并检测篡改。",
    "inputSchema": {
      "type": "object",
      "properties": {},
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_host_health",
    "description": "检查 PurrCat 统一宿主控制总线状态、当前活跃插件数量、正在执行的委派任务数与当前工具通道模式。",
    "inputSchema": {
      "type": "object",
      "properties": {},
      "additionalProperties": false
    }
  },
  {
    "name": "galiais_ctl",
    "description": "调用 PurrCat 宿主操作，如 list、sessionList、sessionRead、selfBuild、mobileScreenshot、pcHosts、toolchains、compile 或 delegateStart。用 mobileStatus 查看 hostShell，再用 mobileHost 执行 Android 系统命令。Root 与 Shizuku 权限独立于 Linux。",
    "inputSchema": {
      "type": "object",
      "properties": {
        "action": {
          "type": "string",
          "description": "宿主控制总线动作名，例如 list、sessionList、sessionRead、selfBuild、mobileStatus、mobileHost、pcHosts、toolchains、compile、hostHealth"
        },
        "params": {
          "type": "object",
          "description": "操作参数对象"
        },
        "inlineImage": {
          "type": "boolean",
          "description": "默认内嵌 Base64 截图。传 false 仅返回文件路径 imagePath"
        }
      },
      "required": [
        "action"
      ],
      "additionalProperties": false
    }
  }
];

export const MCP_OPS_ACTIONS = Object.freeze({
  "galiais_studio_override": "studioOverride",
  "galiais_self_build": "selfBuild",
  "galiais_file_read": "fileRead",
  "galiais_file_edit": "fileEdit",
  "galiais_file_create": "fileCreate",
  "galiais_file_search": "fileSearch",
  "galiais_file_revert": "fileRevert",
  "galiais_toolchains": "toolchains",
  "galiais_deps": "deps",
  "galiais_compile": "compile",
  "galiais_irq_poll": "irqPoll",
  "galiais_ledger_read": "ledgerRead",
  "galiais_ledger_record": "ledgerRecord",
  "galiais_learn_add": "learnAdd",
  "galiais_memory_recall": "memoryRecall",
  "galiais_security_verify_audit": "securityVerifyAudit",
  "galiais_host_health": "hostHealth"
});
