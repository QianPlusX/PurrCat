// PurrCat Skydive 宿主控制 MCP 工具定义（屏幕引导浮层、ClickPacing 原地确认、决策模型单步/闭环协调与任务 VFS 笔记）。

export const MCP_SKYDIVE_TOOLS = Object.freeze([
  {
    name: "galiais_skydive_status",
    description: "查看 Skydive 核心配置、决策模型连接状态、物理输入防抢占（InputGuard）与最近任务概览。",
    inputSchema: {
      type: "object",
      properties: {
        includeMobile: {type: "boolean", description: "是否同时读取 Android 端实时 InputGuard 状态，默认 true"},
      },
    },
  },
  {
    name: "galiais_skydive_config",
    description: "读取、更新或实时连通性测试 Skydive 与决策模型配置（支持 PurrCat 统一网关服务商、OpenAI 兼容端点与用户自定义协议接口）。",
    inputSchema: {
      type: "object",
      properties: {
        operation: {type: "string", enum: ["get", "set", "test"], description: "get 读取、set 更新、test 实测决策模型连通性与单次决策推理"},
        config: {type: "object", description: "operation=set 或 test 时传入的 SkydiveConfig 部分/完整对象"},
      },
    },
  },
  {
    name: "galiais_skydive_guide",
    description: "在手机屏幕绘制非阻塞 Skydive 矢量/墨迹引导浮层（box/circle/arrow/polyline/ink/label/platter）或移动 AI 虚拟指针，支持 Guide 模式纯视觉指导。",
    inputSchema: {
      type: "object",
      properties: {
        operation: {type: "string", enum: ["annotate", "clear_annotations", "cursor", "hide_cursor"], description: "默认 annotate"},
        banner: {type: "string", description: "顶部引导横幅文案"},
        shapes: {type: "array", items: {type: "object"}, description: "标注图形数组 [{kind,x,y,width,height,x2,y2,radius,points,label,color,highlighter}]"},
        replace: {type: "boolean", description: "是否替换现有标注，默认 true"},
        ttlMs: {type: "integer", description: "自动清除毫秒数（500-120000）"},
        x: {type: "number", description: "operation=cursor 时的 X 坐标"},
        y: {type: "number", description: "operation=cursor 时的 Y 坐标"},
        label: {type: "string", description: "虚拟指针气泡文案"},
        mode: {type: "string", enum: ["act", "guide"], description: "指针配色模式"},
      },
    },
  },
  {
    name: "galiais_skydive_confirm",
    description: "在屏幕坐标 (x, y) 附近弹出 Skydive ClickPacing 原地倒计时确认卡片（超时默认 fail-closed 取消），用于高风险或低置信度操作确认。",
    inputSchema: {
      type: "object",
      properties: {
        x: {type: "integer", description: "目标 X 坐标"},
        y: {type: "integer", description: "目标 Y 坐标"},
        title: {type: "string", description: "确认标题"},
        rationale: {type: "string", description: "操作理由与风险说明"},
        timeoutMs: {type: "integer", description: "倒计时毫秒（2000-60000）"},
        autoApproveOnTimeout: {type: "boolean", description: "超时是否自动放行，默认 false（fail-closed）"},
      },
      required: ["x", "y"],
    },
  },
  {
    name: "galiais_skydive_decide",
    description: "调用已配置的决策模型（标准 OpenAI JSON Schema 结构化决策 / PurrCat 网关模型 / 用户自定义协议）执行单步下一步动作决策或安全守护审核。",
    inputSchema: {
      type: "object",
      properties: {
        operation: {type: "string", enum: ["decide", "guard"], description: "decide 下一步决策（默认）；guard 安全守护审核"},
        goal: {type: "string", description: "用户任务目标"},
        mode: {type: "string", enum: ["act", "guide", "hybrid"], description: "执行模式"},
        observation: {type: "object", description: "观测快照（省略且 autoObserve=true 时自动抓取手机裁剪 UI 树与截图）"},
        action: {type: "object", description: "operation=guard 时待审核的候选动作"},
        autoObserve: {type: "boolean", description: "未提供 observation 时自动调用手机 observe，默认 true"},
        history: {type: "array", items: {type: "object"}, description: "近期步骤历史"},
        notes: {type: "string", description: "当前任务工作笔记"},
        config: {type: "object", description: "可选单次覆盖的决策模型配置"},
      },
      required: ["goal"],
    },
  },
  {
    name: "galiais_skydive_run",
    description: "启动 Skydive 闭环视觉协调会话（自动感知裁剪 UI 树 + 决策模型规划 + 安全守护 + ClickPacing 原地确认 + 触屏抢占 NACK + 引导浮层）。",
    inputSchema: {
      type: "object",
      properties: {
        goal: {type: "string", description: "完整任务目标"},
        target: {type: "string", enum: ["mobile", "pc"], description: "目标端，默认 mobile"},
        mode: {type: "string", enum: ["act", "guide", "hybrid"], description: "act 自动执行 / guide 仅屏幕引导 / hybrid 低置信度原地确认"},
        maxSteps: {type: "integer", description: "最多执行步数（1-32）"},
        taskId: {type: "string", description: "复用已有 Skydive 任务 ID"},
        resumeAfterNack: {type: "boolean", description: "用户触屏抢占后是否继续重观测，默认 false（立即让权暂停）"},
        config: {type: "object", description: "可选临时覆盖的 Skydive 配置"},
      },
      required: ["goal"],
    },
  },
  {
    name: "galiais_skydive_task",
    description: "管理 Skydive 持久化任务状态机与隔离工作笔记 VFS（支持 *** Begin Patch 补丁读写与全文检索）。",
    inputSchema: {
      type: "object",
      properties: {
        operation: {
          type: "string",
          enum: ["list", "create", "get", "update", "notes_list", "notes_read", "notes_write", "notes_patch", "notes_search"],
          description: "任务或笔记操作",
        },
        taskId: {type: "string", description: "任务 ID"},
        goal: {type: "string", description: "create 时的任务目标"},
        title: {type: "string", description: "create 时的短标题"},
        target: {type: "string", enum: ["mobile", "pc"]},
        mode: {type: "string", enum: ["act", "guide", "hybrid"]},
        status: {type: "string", enum: ["active", "queued", "paused", "done", "cancelled"]},
        summary: {type: "string", description: "update 时的阶段摘要"},
        path: {type: "string", description: "笔记相对路径，如 plan.md"},
        content: {type: "string", description: "notes_write 写入内容"},
        append: {type: "boolean", description: "notes_write 是否追加"},
        patch: {type: "string", description: "notes_patch 的 *** Begin Patch 文本"},
        query: {type: "string", description: "notes_search 搜索词"},
      },
    },
  },
]);

export const MCP_SKYDIVE_ACTIONS = Object.freeze({
  galiais_skydive_status: "skydiveStatus",
  galiais_skydive_config: "skydiveConfig",
  galiais_skydive_guide: "skydiveGuide",
  galiais_skydive_confirm: "skydiveConfirm",
  galiais_skydive_decide: "skydiveDecide",
  galiais_skydive_run: "skydiveRun",
  galiais_skydive_task: "skydiveTask",
});
