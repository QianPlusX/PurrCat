import {createHash} from "node:crypto";

export const SUPPORTED_PLUGIN_TEMPLATES = Object.freeze([
  "basic",
  "sdui",
  "hook",
  "translator",
  "bot",
  "flow",
  "driver",
]);

/**
 * 构建本地插件脚手架（默认执行层级为 `worker-isolated`，`bot` 模板强制 `process-isolated`）。
 * 支持 basic | sdui | hook | translator | bot | flow | driver。
 */
export function buildPluginScaffold({
  cleanId,
  cleanName,
  description = "",
  executionTier = "worker-isolated",
  template = "basic",
}) {
  if (!["trusted-in-process", "worker-isolated", "process-isolated"].includes(executionTier)) {
    throw new Error("不支持的运行方式");
  }
  if (!SUPPORTED_PLUGIN_TEMPLATES.includes(template)) {
    throw new Error(`不支持的插件模板：${template}，可选 ${SUPPORTED_PLUGIN_TEMPLATES.join(" | ")}`);
  }
  const tier = template === "bot" ? "process-isolated" : executionTier;
  const cmdName = cleanId.split(".").pop().replace(/[^a-z0-9_-]/g, "").replace(/^[^a-z0-9]+/, "").slice(0, 24) || "hello";

  let capabilities = {
    required: ["commands", "settings.schema", "ui.panel", "storage.local"],
    optional: ["events.observe"],
  };
  let settingsSchema = {
    type: "object",
    properties: {
      greeting: {type: "string", title: "问候语", description: "执行命令与面板展示时使用的提示文本", default: `你好，来自 ${cleanName}`},
      showTimestamp: {type: "boolean", title: "显示时间戳", default: true},
    },
    required: ["greeting"],
  };
  let connections = {};
  let entryCode = "";

  if (template === "bot") {
    capabilities = {required: ["agent.driver", "bot.driver"], optional: ["llm.invoke"]};
    settingsSchema = {};
    const driverId = "bot-" + cleanId.replace(/\.{2,}/g, "-").slice(0, 34) + "-" + createHash("sha256").update(cleanId).digest("hex").slice(0, 8);
    entryCode = [
      "export function activate(ctx) {",
      "  ctx.drivers.register({",
      "    id: " + JSON.stringify(driverId) + ", name: " + JSON.stringify(cleanName) + ",",
      '    listModels: () => [{id: "stats", label: "文本统计"}, {id: "tasks", label: "提取待办"}, {id: "llm", label: "宿主模型协作"}],',
      "    async execute({prompt, model, emitChunk}) {",
      '      if (model === "llm" && ctx.llm?.complete) {',
      "        const res = await ctx.llm.complete({prompt, maxTokens: 1024});",
      "        if (res?.text) { emitChunk?.(res.text); return {text: res.text}; }",
      "      }",
      "      const lines = String(prompt || '').split(/\\r?\\n/).map(s => s.trim()).filter(Boolean);",
      '      if (model === "tasks") {',
      '        const tasks = lines.filter(s => /^(?:[-*] +\\[ \\]|待办[：:]|TODO\\b)/i.test(s));',
      '        return [...new Set(tasks)].join("\\n") || "未找到待办项";',
      "      }",
      '      return "共 " + lines.length + " 行非空文本，" + Array.from(String(prompt || "")).length + " 个字符";',
      "    },",
      "  });",
      "}",
      "",
    ].join("\n");
  } else if (template === "driver") {
    capabilities = {required: ["agent.driver", "llm.invoke"], optional: ["storage.local", "settings.schema"]};
    settingsSchema = {
      type: "object",
      properties: {
        systemPrompt: {type: "string", title: "系统角色提示词", default: "你是一个简洁精准的代码与架构助理。"},
      },
    };
    const driverId = "drv-" + cmdName.slice(0, 24);
    entryCode = [
      "export function activate(ctx) {",
      "  ctx.drivers.register({",
      "    id: " + JSON.stringify(driverId) + ", name: " + JSON.stringify(cleanName) + ",",
      '    listModels: () => [{id: "default", label: "默认宿主模型"}],',
      "    async execute({prompt, history, emitChunk, signal}) {",
      "      const cfg = ctx.settings.get();",
      "      const messages = [...(Array.isArray(history) ? history : []), {role: 'user', content: prompt}];",
      "      const res = await ctx.llm.complete({system: cfg.systemPrompt || '', messages, signal});",
      "      const text = String(res?.text || '');",
      "      if (text) emitChunk?.(text);",
      "      return {text};",
      "    },",
      "  });",
      "}",
      "",
    ].join("\n");
  } else if (template === "flow") {
    capabilities = {required: ["commands", "events.observe", "bridge.call", "bridge.provide"], optional: []};
    connections = {
      bridgeTargets: [cleanId],
      bridgeClients: [cleanId],
      flows: [{when: "session.completed", steps: [{pluginId: cleanId, name: "count"}]}],
    };
    settingsSchema = {};
    entryCode = [
      "export function activate(ctx) {",
      "  let count = 0;",
      '  ctx.bridge.provide("count", () => ++count);',
      "  ctx.commands.register(" + JSON.stringify(cmdName) + ", {",
      '    description: "本次启动后完成的会话回合数",',
      '    handler: () => ({kind: "notice", message: "已完成 " + count + " 个回合"}),',
      "  });",
      "}",
      "",
    ].join("\n");
  } else if (template === "sdui") {
    capabilities = {required: ["ui.sdui", "ui.slot", "rpc", "storage.local"], optional: ["settings.schema"]};
    settingsSchema = {
      type: "object",
      properties: {
        headline: {type: "string", title: "卡片标题", default: cleanName},
        showOnHome: {type: "boolean", title: "挂载到首页横幅", default: false},
      },
    };
    const nameLit = JSON.stringify(cleanName);
    entryCode = [
      `export async function activate(ctx) {`,
      `  ctx.log.info(${nameLit} + " SDUI 插件已激活");`,
      `  ctx.rpc.register("ping", async () => ({ok: true, ts: Date.now()}));`,
      `  ctx.ui.registerSurface({`,
      `    id: "main",`,
      `    title: ${nameLit},`,
      `    description: "原生 Compose SDUI 交互界面",`,
      `    async render({cwd}) {`,
      `      const cfg = ctx.settings.get();`,
      `      const hits = (Number(await ctx.storage.get("views")) || 0) + 1;`,
      `      await ctx.storage.set("views", hits);`,
      `      return {`,
      `        title: cfg.headline || ${nameLit},`,
      `        subtitle: cwd,`,
      `        nodes: [`,
      `          {type: "row", children: [{type: "metric", label: "访问次数", value: String(hits), tone: "accent"}, {type: "metric", label: "代际", value: ctx.host.generationId, tone: "ink"}]},`,
      `          {type: "card", title: "状态", children: [{type: "text", text: "原生 Jetpack Compose SDUI 已就绪。"}, {type: "button", label: "刷新", style: "primary", action: {type: "refresh"}}]},`,
      `        ],`,
      `      };`,
      `    },`,
      `  });`,
      `  ctx.ui.registerSlot({`,
      `    id: "home-card", slot: "home.banner", priority: 50, label: ${nameLit}, surfaceId: "main",`,
      `    async render() {`,
      `      if (!ctx.settings.get().showOnHome) return null;`,
      `      return {title: ${nameLit}, nodes: [{type: "button", label: "打开面板", style: "primary", action: {type: "surface", surfaceId: "main"}}]};`,
      `    },`,
      `  });`,
      `}`,
      ``,
    ].join("\n");
  } else if (template === "hook") {
    capabilities = {required: ["hooks.prompt", "settings.schema"], optional: ["commands"]};
    settingsSchema = {
      type: "object",
      properties: {
        prefix: {type: "string", title: "自动附加提示词前缀", default: ""},
        enabledNotice: {type: "boolean", title: "触发时显示轻提示", default: true},
      },
    };
    const nameLit = JSON.stringify(cleanName);
    entryCode = [
      `export async function activate(ctx) {`,
      `  ctx.log.info(${nameLit} + " Prompt Hook 已激活");`,
      `  ctx.hooks.onBeforePrompt(({text}) => {`,
      `    const cfg = ctx.settings.get();`,
      `    const p = String(cfg.prefix || "").trim();`,
      `    if (!p) return null;`,
      `    return {text: p + "\\n\\n" + text, notice: cfg.enabledNotice ? (${nameLit} + " 已附加前缀") : ""};`,
      `  });`,
      `}`,
      ``,
    ].join("\n");
  } else if (template === "translator") {
    capabilities = {required: ["provider.translator"], optional: ["settings.schema"]};
    settingsSchema = {type: "object", properties: {customHeader: {type: "string", title: "附加请求头 X-Custom", default: ""}}};
    const nameLit = JSON.stringify(cleanName);
    const adapterIdLit = JSON.stringify(`${cmdName}-adapter`);
    entryCode = [
      `export async function activate(ctx) {`,
      `  ctx.log.info(${nameLit} + " 协议转换器已激活");`,
      `  ctx.providers.registerTranslator({`,
      `    id: ${adapterIdLit},`,
      `    name: ${nameLit},`,
      `    baseProtocol: "openai_chat",`,
      `    description: "自定义 OpenAI 兼容协议适配层（支持真流式与请求头注入）",`,
      `    toUpstream(req) {`,
      `      const h = String(ctx.settings.get().customHeader || "").trim();`,
      `      return {body: req, ...(h ? {headers: {"X-Custom": h}} : {})};`,
      `    },`,
      `    fromUpstreamChunk(chunk) {`,
      `      return chunk;`,
      `    },`,
      `  });`,
      `}`,
      ``,
    ].join("\n");
  } else {
    const nameLit = JSON.stringify(cleanName);
    const cmdLit = JSON.stringify(cmdName);
    entryCode = [
      `export async function activate(ctx) {`,
      `  ctx.log.info(${nameLit} + " 已启动");`,
      `  ctx.commands.register(${cmdLit}, {`,
      `    description: "运行 " + ${nameLit} + " 命令",`,
      `    async handler({cwd}) {`,
      `      const cfg = ctx.settings.get();`,
      `      const count = (Number(await ctx.storage.get("runs")) || 0) + 1;`,
      `      await ctx.storage.set("runs", count);`,
      `      const ts = cfg.showTimestamp ? \` (\${new Date().toLocaleTimeString()})\` : "";`,
      `      return {kind: "notice", message: \`\${cfg.greeting}\${ts} · 第 \${count} 次调用 · \${cwd}\`};`,
      `    },`,
      `  });`,
      `  ctx.panels.register({`,
      `    id: "main",`,
      `    title: ${nameLit} + " 面板",`,
      `    description: "插件自带隔离 WebView 交互面板",`,
      `    async render({cwd}) {`,
      `      const cfg = ctx.settings.get();`,
      `      const runs = Number(await ctx.storage.get("runs")) || 0;`,
      `      const esc = s => String(s ?? "").replace(/[&<>"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));`,
      `      const pluginTitle = ${nameLit};`,
      `      return \`<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><style>html{min-height:100%;background:var(--bg,#0f172a)}body{margin:0;min-height:100vh;font-family:system-ui,sans-serif;padding:18px;background:var(--bg,#0f172a);color:var(--ink,#e2e8f0);box-sizing:border-box}h1{font-size:18px;margin:0 0 8px}.card{background:var(--surface,#1e293b);border:1px solid var(--border,#334155);border-radius:12px;padding:14px;margin-top:12px}code{color:var(--accent,#38bdf8)}</style></head><body><h1>\${esc(pluginTitle)}</h1><p>\${esc(cfg.greeting)}</p><div class="card"><div>工作区：<code>\${esc(cwd)}</code></div><div>命令累计调用：<strong>\${runs}</strong></div><div>Generation：<code>\${esc(ctx.host.generationId)}</code></div></div></body></html>\`;`,
      `    },`,
      `  });`,
      `  ctx.events?.observe("session.completed", ev => {`,
      `    ctx.log.info(\`观测到会话完成：\${ev.agentId}:\${ev.sessionId}\`);`,
      `  });`,
      `}`,
      ``,
    ].join("\n");
  }

  const manifest = {
    manifestVersion: "1.0.0",
    apiVersion: ">=1.0.0 <2.0.0",
    id: cleanId,
    name: cleanName,
    version: "0.1.0",
    description: String(description || "本地 PurrCat 扩展插件").trim(),
    kind: "local",
    executionTier: tier,
    ...connections,
    entrypoint: "index.mjs",
    capabilities,
    settingsSchema,
  };

  const initialGrants = tier === "process-isolated"
    ? [...new Set([...(capabilities.required || []), ...(capabilities.optional || [])])]
    : undefined;
  return {manifest, entryCode, initialGrants};
}
