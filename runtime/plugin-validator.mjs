// PurrCat Host 插件静态校验模块（纯无状态函数：Manifest、能力协商、SDUI AST 校验）。
import path from "node:path";
import {pluginConnections} from "./plugin-operations.mjs";
import {satisfiesSemverRange} from "./plugin-store.mjs";

export const HOST_API_VERSION = "1.0.0";
export const MANIFEST_FILENAME = "galiais-plugin.json";

export const ALLOWED_UI_SLOTS = Object.freeze([
  "nav.tab",
  "global.overlay",
  "home.topbar",
  "home.banner",
  "home.footer",
  "home.replace",
  "chat.topbar",
  "chat.banner",
  "chat.composerBar",
  "chat.messageFooter",
  "chat.replace",
  "files.toolbar",
  "files.banner",
  "files.replace",
  "ssh.toolbar",
  "ssh.banner",
  "ssh.replace",
  "terminal.toolbar",
  "settings.section",
  "settings.replace",
  "studio.toolbar",
]);

export const ALLOWED_OVERLAY_ALIGNMENTS = new Set([
  "topStart", "topCenter", "topEnd",
  "centerStart", "center", "centerEnd",
  "bottomStart", "bottomCenter", "bottomEnd",
]);

export const ALLOWED_SDUI_TYPES = new Set([
  "column", "row", "flow", "card", "section", "divider", "spacer",
  "text", "badge", "metric", "progress", "kv", "code", "list",
  "button", "toggle", "input", "container", "field", "form_item", "actions", "tag", "action", "switch", "textarea",
  "checkbox", "number", "number_field", "avatar", "task", "tool", "sources", "citations",
  "chart", "table", "tabs", "accordion", "collapsible", "stepper", "timeline", "swimlane",
  "graph", "dag", "slider", "select", "segmented", "chips", "radio", "combobox", "multi_select",
  "checklist", "tree", "diff", "callout", "alert", "meter", "context_meter", "banner", "kbd",
  "empty", "skeleton", "breadcrumb", "agent_branches", "checkpoints", "trace", "waterfall", "flowchart", "grid",
  "markdown", "image", "compare", "before_after",
]);

export const ALLOWED_SDUI_ACTIONS = new Set([
  "rpc", "command", "panel", "surface", "navigate", "prompt",
  "copy", "refresh", "set", "reset", "notify", "submit",
]);

export const KNOWN_CAPABILITIES = Object.freeze([
  "host.info",
  "log",
  "lifecycle",
  "storage.local",
  "secrets.local",
  "net.http",
  "llm.invoke",
  "settings.schema",
  "commands",
  "rpc",
  "events.observe",
  "events.publish",
  "bridge.provide",
  "bridge.call",
  "bot.observe",
  "bot.driver",
  "ui.panel",
  "ui.composerAction",
  "ui.sdui",
  "ui.slot",
  "hooks.prompt",
  "services.provide",
  "services.consume",
  "workspace.read",
  "workspace.write",
  "agent.driver",
  "provider.translator",
  "deps.npm",
]);

export const ALWAYS_GRANTED_CAPABILITIES = new Set(["host.info", "log", "lifecycle"]);

export const HOST_DESCRIPTOR = Object.freeze({
  hostId: "galiais-host",
  apiVersion: HOST_API_VERSION,
  manifestVersion: "1.0.0",
  executionTier: "trusted-in-process",
  capabilities: KNOWN_CAPABILITIES,
  executionTiers: ["trusted-in-process", "worker-isolated", "process-isolated"],
  note: "受限进程要求系统调用过滤。主线程和独立线程共享宿主系统权限。",
});

export const PLUGIN_ID_RE = /^[a-z0-9][a-z0-9._-]{1,63}$/;
export const SEMVER_RE = /^(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)(?:-(?:0|[1-9]\d*|\d*[a-zA-Z-][0-9a-zA-Z-]*)(?:\.(?:0|[1-9]\d*|\d*[a-zA-Z-][0-9a-zA-Z-]*))*)?$/;
const ALLOWED_DOMAIN_RE = /^(?:\*\.)?[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$/i;

/** 静态校验 galiais-plugin.json 清单（无需执行任何插件代码即可完成检查）。 */
export function validatePluginManifest(raw, {allowCore = false} = {}) {
  const errors = [];
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) {
    return {ok: false, errors: ["Manifest 必须是 JSON 对象"], manifest: null};
  }
  const id = String(raw.id || "").trim();
  if (!PLUGIN_ID_RE.test(id)) errors.push(`无效插件 ID：${id || "空"}`);
  const name = String(raw.name || "").trim();
  if (!name || name.length > 80) errors.push("插件名称必填且不超过 80 字符");
  const version = String(raw.version || "1.0.0").trim();
  if (!SEMVER_RE.test(version)) errors.push(`无效 SemVer 版本号：${version}`);
  const manifestVersion = String(raw.manifestVersion || "1.0.0").trim();
  if (!satisfiesSemverRange("1.0.0", manifestVersion) && !/^1\.\d+\.\d+$/.test(manifestVersion)) {
    errors.push(`不支持的 manifestVersion：${manifestVersion}`);
  }
  const apiVersion = String(raw.apiVersion || ">=1.0.0 <2.0.0").trim();
  if (!satisfiesSemverRange(HOST_API_VERSION, apiVersion)) {
    errors.push(`插件 apiVersion 为 ${apiVersion}，与宿主版本 ${HOST_API_VERSION} 不兼容`);
  }

  const kindRaw = String(raw.kind || "local").trim().toLowerCase();
  const allowedKinds = allowCore ? ["core", "builtin", "community", "local"] : ["builtin", "community", "local"];
  const kind = allowedKinds.includes(kindRaw) ? kindRaw : "local";

  let entrypoint = null;
  if (raw.entrypoint !== undefined && raw.entrypoint !== null && String(raw.entrypoint).trim() !== "") {
    const ep = String(raw.entrypoint).trim().replace(/\\/g, "/");
    if (path.isAbsolute(ep) || ep.split("/").includes("..") || !/\.(?:mjs|js|cjs)$/.test(ep)) {
      errors.push(`非法入口路径：${ep}`);
    } else {
      entrypoint = ep;
    }
  }

  const capsObj = raw.capabilities && typeof raw.capabilities === "object" ? raw.capabilities : {};
  const required = Array.isArray(capsObj.required) ? [...new Set(capsObj.required.map(String))] : [];
  const optional = Array.isArray(capsObj.optional) ? [...new Set(capsObj.optional.map(String))] : [];
  const settingsSchema = raw.settingsSchema && typeof raw.settingsSchema === "object" && !Array.isArray(raw.settingsSchema)
    ? raw.settingsSchema
    : null;
  const contributes = raw.contributes && typeof raw.contributes === "object" ? raw.contributes : {};
  const commands = Array.isArray(contributes.commands)
    ? contributes.commands.map(c => ({
        name: String(c?.name || "").replace(/^\/+/, "").trim(),
        description: String(c?.description || "").trim(),
        promptTemplate: c?.promptTemplate ? String(c.promptTemplate) : null,
      })).filter(c => /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,39}$/.test(c.name))
    : [];
  const panels = Array.isArray(contributes.panels)
    ? contributes.panels.map(p => ({
        id: String(p?.id || "").trim(),
        title: String(p?.title || "").trim(),
        description: String(p?.description || "").trim(),
        htmlFile: p?.htmlFile ? String(p.htmlFile).trim().replace(/\\/g, "/") : null,
      })).filter(p => p.id && p.title && (!p.htmlFile || (!path.isAbsolute(p.htmlFile) && !p.htmlFile.split("/").includes(".."))))
    : [];

  for (const [entries, cap] of [[commands, "commands"], [panels, "ui.panel"]]) {
    if (entries.length && !required.includes(cap) && !optional.includes(cap)) required.push(cap);
  }

  const defaultTier = (kind === "core" || kind === "builtin")
    ? "trusted-in-process"
    : "process-isolated";
  const tierRaw = raw.executionTier === undefined ? defaultTier : String(raw.executionTier).trim();
  if (!["worker-isolated", "process-isolated", "trusted-in-process"].includes(tierRaw)) errors.push("不支持的运行方式 " + tierRaw);
  const executionTier = kind === "core" ? "trusted-in-process" : tierRaw;
  if (executionTier === "process-isolated" && entrypoint && !/\.m?js$/.test(entrypoint)) {
    errors.push("受限进程的入口必须使用 .js 或 .mjs");
  }
  const connections = pluginConnections(raw, errors);
  const declared = new Set([...required, ...optional]);
  if (required.includes("bot.driver") && (!required.includes("agent.driver") ||
      required.some(cap => !ALWAYS_GRANTED_CAPABILITIES.has(cap) && !["agent.driver", "bot.driver", "llm.invoke"].includes(cap)))) {
    errors.push("Bot 驱动只允许声明 agent.driver、bot.driver 与可选 llm.invoke 为必需业务权限");
  }
  if (connections.flows.length && (!declared.has("events.observe") || !declared.has("bridge.call"))) {
    errors.push("插件流程需声明 events.observe 和 bridge.call");
  }
  const allowedDomains = [];
  if (raw.allowedDomains !== undefined) {
    if (!Array.isArray(raw.allowedDomains) || raw.allowedDomains.length > 32) {
      errors.push("allowedDomains 须为不超过 32 项的域名数组");
    } else {
      for (const d of raw.allowedDomains) {
        const clean = String(d || "").trim().toLowerCase();
        if (!ALLOWED_DOMAIN_RE.test(clean)) errors.push(`非法 allowedDomains 条目：${d}`);
        else if (!allowedDomains.includes(clean)) allowedDomains.push(clean);
      }
    }
  }
  const workspaceScopes = [];
  if (raw.workspaceScopes !== undefined) {
    if (!Array.isArray(raw.workspaceScopes) || raw.workspaceScopes.length > 16) {
      errors.push("workspaceScopes 须为不超过 16 项的相对目录数组");
    } else {
      for (const sc of raw.workspaceScopes) {
        const clean = String(sc || "").trim().replace(/\\/g, "/").replace(/^\/+|\/+$/g, "");
        if (!clean || clean.includes("..") || /[\0\r\n]/.test(clean)) errors.push(`非法 workspaceScopes 条目：${sc}`);
        else if (!workspaceScopes.includes(clean)) workspaceScopes.push(clean);
      }
    }
  }
  if (connections.flows.some(f => f.when.startsWith("bot.")) && !declared.has("bot.observe")) {
    errors.push("Bot 流程需声明 bot.observe");
  }

  const uiSlots = Array.isArray(raw.contributes?.uiSlots)
    ? raw.contributes.uiSlots.slice(0, 16).map(s => ({
        slot: String(s?.slot || s?.slotId || "").trim(),
        title: String(s?.title || "").trim().slice(0, 60),
      })).filter(s => s.slot)
    : [];

  return {
    ok: errors.length === 0,
    errors,
    manifest: errors.length === 0 ? {
      manifestVersion,
      apiVersion,
      id,
      name,
      version,
      description: String(raw.description || "").trim().slice(0, 280),
      author: String(raw.author || "").trim().slice(0, 80),
      kind,
      executionTier,
      entrypoint,
      capabilities: {required, optional},
      settingsSchema,
      contributes: {commands, panels, uiSlots},
      ...connections,
      allowedDomains,
      workspaceScopes,
      dependencies: raw.dependencies ?? {},
    } : null,
  };
}

/** 校验声明式原生 Compose SDUI AST，防止越界深度或非法节点影响 Android 宿主稳定性。 */
export function validateSduiTree(tree) {
  const errors = [];
  const warnings = [];
  let nodeCount = 0;
  if (!tree || typeof tree !== "object" || Array.isArray(tree)) {
    return {ok: false, errors: ["SDUI 渲染结果必须是 JSON 对象"], warnings, nodeCount: 0};
  }
  const nodes = Array.isArray(tree.nodes) ? tree.nodes : (Array.isArray(tree.children) ? tree.children : null);
  if (!nodes) {
    return {ok: false, errors: ["SDUI 对象必须包含 nodes 数组"], warnings, nodeCount: 0};
  }
  const checkAction = (act, loc) => {
    if (!act) return;
    if (typeof act !== "object" || Array.isArray(act)) { errors.push(`${loc}.action 必须是对象`); return; }
    if (!ALLOWED_SDUI_ACTIONS.has(String(act.type || ""))) {
      errors.push(`${loc}.action.type 不受支持：${act.type}`);
    }
  };
  const walkArray = (entries, depth, loc, kind = "node") => {
    if (!Array.isArray(entries)) return;
    for (let i = 0; i < entries.length && nodeCount <= 240; i++) {
      const entry = entries[i];
      const here = loc + "[" + i + "]";
      if (++nodeCount > 240) { errors.push("SDUI 节点总数超过 240 上限"); break; }
      if (depth > 10) { errors.push(here + " 嵌套深度超过 10 层上限"); break; }
      if (kind === "item" && (!entry || typeof entry !== "object" || Array.isArray(entry))) continue;
      if (!entry || typeof entry !== "object" || Array.isArray(entry)) {
        errors.push(here + " 必须是节点对象");
        continue;
      }
      checkAction(entry.action, here);
      if (kind === "item") continue;
      if (kind === "branch" || kind === "tab") {
        walkArray(entry.children, depth + 1, here + ".children", kind === "branch" ? "branch" : "node");
        continue;
      }
      const type = entry.type;
      if (!ALLOWED_SDUI_TYPES.has(type)) {
        errors.push(here + " 存在未知节点类型：" + (type || "空"));
        continue;
      }
      if (entry.rewindAction) checkAction(entry.rewindAction, here + ".rewindAction");
      walkArray(entry.children, depth + 1, here + ".children", type === "tree" ? "branch" : "node");
      walkArray(entry.items, depth + 1, here + ".items", type === "tree" ? "branch" : "item");
      if (type === "tabs") walkArray(entry.tabs, depth + 1, here + ".tabs", "tab");
      for (const key of ["steps", "sources", "rows", "nodes", "spans", "options"]) {
        walkArray(entry[key], depth + 1, here + "." + key, "item");
      }
    }
  };
  walkArray(nodes, 1, "nodes");
  return {ok: errors.length === 0, errors, warnings, nodeCount};
}

/** 能力协商（Fail-Closed）：required 能力缺失或未获授权时直接拒载，不伪装成功。 */
export function negotiateCapabilities(manifest, grantedSet = null) {
  const supported = new Set(HOST_DESCRIPTOR.capabilities);
  if (manifest?.executionTier !== "process-isolated") supported.delete("bot.driver");
  if (manifest?.executionTier === "process-isolated") supported.delete("deps.npm");
  if (["worker-isolated", "process-isolated"].includes(manifest?.executionTier)) {
    supported.delete("services.provide");
    supported.delete("services.consume");
  }
  const missingRequired = [];
  const deniedRequired = [];
  const granted = new Set(ALWAYS_GRANTED_CAPABILITIES);
  const degradedOptional = [];

  for (const cap of manifest.capabilities.required) {
    if (!supported.has(cap)) {
      missingRequired.push(cap);
    } else if (grantedSet && !ALWAYS_GRANTED_CAPABILITIES.has(cap) && !grantedSet.has(cap)) {
      deniedRequired.push(cap);
    } else {
      granted.add(cap);
    }
  }
  for (const cap of manifest.capabilities.optional) {
    if (!supported.has(cap)) {
      degradedOptional.push({capability: cap, reason: "unsupported"});
    } else if (grantedSet && !ALWAYS_GRANTED_CAPABILITIES.has(cap) && !grantedSet.has(cap)) {
      degradedOptional.push({capability: cap, reason: "denied"});
    } else {
      granted.add(cap);
    }
  }
  return {
    compatible: missingRequired.length === 0 && deniedRequired.length === 0,
    missingRequired,
    deniedRequired,
    degradedOptional,
    granted: [...granted],
  };
}
