import {statePath, legacyName, legacyTitle} from "./agent-migration.mjs";
import fs from "node:fs";
import fsp from "node:fs/promises";
import path from "node:path";
import os from "node:os";
import {createHash, randomBytes} from "node:crypto";

/**
 * 全 Agent 完整掌控覆盖引擎（Codex / Claude Code / Antigravity / Pi 及全部分身）：
 * - 统一持久化至 ~/.galiais/agent-control-overrides.json（原子写、0600 权限、带 mtime 缓存）
 * - 三层协同打破 CLI 内置硬编码限制：
 *   1) 原生 CLI / SDK / App-Server / ACP 启动参数、环境变量与内置开关覆写
 *   2) 本地网关 & Antigravity CloudCode 线级系统提示词替换/追加/剥离/正则补丁、内置工具过滤、采样参数与深层 JSON 覆写
 *   3) 实时线级抓包快照（~/.galiais/agent-wire-captures/<agentId>.json），让用户直观查看并一键接管 CLI 实际注入的提示词与工具列表
 */

const BLOCKED_OBJECT_KEYS = new Set(["__proto__", "constructor", "prototype"]);
const PROMPT_MODES = new Set(["default", "append", "prepend", "replace", "empty"]);
const TOOL_MODES = new Set(["default", "allowlist", "blocklist", "none"]);
const VALID_CODEX_SANDBOX = new Set(["", "danger-full-access", "workspace-write", "read-only"]);
const VALID_CODEX_VERBOSITY = new Set(["", "low", "medium", "high"]);
const VALID_CLAUDE_THINKING = new Set(["", "adaptive", "enabled", "disabled"]);
const VALID_CLAUDE_SOURCES = new Set(["user", "project", "local"]);
const VALID_TOOL_CHOICE = new Set(["", "auto", "none", "required"]);
const SENSITIVE_HEADER_RE = /^(?:authorization|x-api-key|api-key|x-goog-api-key|cookie|set-cookie|proxy-authorization)$/i;

export const DEFAULT_GALIAIS_ARTIFACTS_PROMPT = [
  "You are running inside PurrCat mobile workspace with an offline Artifact Studio renderer.",
  "When the user asks for an interactive app, UI mockup, dashboard, chart, diagram, SVG illustration, React widget, or formatted LaTeX document, wrap the complete deliverable in an <antArtifact> tag:",
  '<antArtifact identifier="short-kebab-id" type="MIME_TYPE" title="Descriptive Title">...complete self-contained content...</antArtifact>',
  "Supported MIME_TYPE values: text/html (offline single-file HTML/CSS/JS, zero external CDN links), image/svg+xml (clean standalone SVG with viewBox), application/vnd.ant.mermaid (Mermaid flowchart/sequence/state/class/er/pie/gantt/mindmap/xychart-beta), text/latex (complete LaTeX document or formula sheet), application/vnd.ant.react (self-contained JSX component), text/markdown, text/csv.",
  "Reuse the same identifier when revising an existing artifact so PurrCat tracks versions cleanly. For normal code edits in the repository, continue using file tools as usual.",
  "Cross-session reading: when the user shares a PurrCat session link like sb://s/agy/<id> or galiais://session/<engine>/<sessionId>, read that session's messages across any engine via Bash: `galiais session read \"<link>\"` (supports `--tail N`, `--offset N --limit N`, `--query <kw>`, `--include-tools`), or list sessions via `galiais session list`.",
].join("\n");

export function resolveControlBaseEngine(agentId) {
  const id = String(agentId || "").trim();
  if (!id) return "unknown";
  if (id === "codex" || id.startsWith("cx_")) return "codex";
  if (id === "claude" || id.startsWith("cc_") || id.startsWith("cl_")) return "claude";
  if (id === "antigravity" || id.startsWith("ag_")) return "antigravity";
  if (id === "pi" || id.startsWith("pi_")) return "pi";
  if (id === "opencode2" || id.startsWith("oc_")) return "opencode2";
  if (id === "omp" || id.startsWith("omp_")) return "omp";
  return id;
}

export function defaultAgentControlProfile() {
  return {
    enabled: false,
    captureEnabled: false,
    prompt: {
      mode: "default",
      customSystemPrompt: "",
      customSystemPromptFile: "",
      developerInstructions: "",
      compactPrompt: "",
      planModeInstructions: "",
      includeGaliaisArtifactsPrompt: true,
      galiaisArtifactsPromptOverride: "",
      stripBillingHeader: false,
      stripXmlBlocks: [],
      promptPatches: [],
    },
    injections: {
      // Codex 原生内置注入与引擎开关
      codexIncludePermissionsInstructions: null,
      codexIncludeEnvironmentContext: null,
      codexIncludeEnvironmentContextTime: null,
      codexIncludeCollaborationModeInstructions: null,
      codexIncludeAppsInstructions: null,
      codexHideAgentReasoning: null,
      codexShowRawAgentReasoning: null,
      codexAllowLoginShell: null,
      codexAnalyticsEnabled: null,
      codexCheckUpdates: null,
      codexOmitSkillDescriptions: null,
      codexSkipHostSkillDiscovery: null,
      codexSuppressModelChangeAnnouncements: null,
      codexVerbosity: "",
      codexSandboxMode: "",
      codexContextWindow: null,
      codexAutoCompactLimit: null,
      codexToolOutputTokenLimit: null,
      codexFeatures: {},
      codexConfigOverrides: {},
      // Claude Code 原生 SDK 与环境开关
      claudeSettingSources: null,
      claudeVerbatimPrompts: null,
      claudeStrictMcpConfig: null,
      claudePromptSuggestions: null,
      claudeAgentProgressSummaries: null,
      claudeEnableFileCheckpointing: null,
      claudePersistSession: null,
      claudeIncludeHookEvents: null,
      claudeSandboxEnabled: null,
      claudeSandboxConfig: {},
      claudeMaxTurns: null,
      claudeMaxThinkingTokens: null,
      claudeThinkingMode: "",
      claudeTaskBudget: null,
      claudeBetas: [],
      claudeSkillsMode: "",
      claudeSkillsList: [],
      claudeMcpToolTimeoutMs: null,
      claudeDisableNonEssentialTraffic: null,
      claudeDisableAutoMemory: null,
      claudeDisableClaudeMds: null,
      claudeDisablePromptCaching: null,
      claudeAutoCompactPct: null,
      claudeMaxOutputTokens: null,
      claudeSettingsPatch: {},
      // Antigravity 原生 CLI / ACP / 环境开关
      agyIncludeDefaultCustomizations: null,
      agyDisableSlashCommands: null,
      agyDisableTelemetry: null,
      agyDisableLatex: null,
      agyDisableEmbeddedRipgrep: null,
      agyAutoCompactOverride: "",
      agyCmdOutputPercentage: null,
      agyPrintTimeoutSec: null,
      agyOverrideUserAgent: "",
      agyAutoReview: null,
      agyCustomMeta: {},
    },
    tools: {
      mode: "default",
      allowedTools: [],
      disallowedTools: [],
      toolAliases: {},
      disableDynamicDelegationTools: false,
    },
    runtime: {
      extraCliArgs: [],
      extraEnv: {},
      unsetEnv: [],
    },
    wire: {
      enableForOfficial: false,
      temperature: null,
      topP: null,
      topK: null,
      maxOutputTokens: null,
      stopSequences: [],
      parallelToolCalls: null,
      toolChoice: "",
      extraHeaders: {},
      removeHeaders: [],
      bodyPatch: {},
      deleteBodyKeys: [],
    },
  };
}

function isPlainObject(v) {
  return v !== null && typeof v === "object" && !Array.isArray(v);
}

function optBool(v) {
  return typeof v === "boolean" ? v : null;
}

function optInt(v, min = 0, max = 2147483647) {
  if (v === null || v === undefined || v === "") return null;
  const n = Number(v);
  if (!Number.isFinite(n) || !Number.isInteger(n) || n < min || n > max) return null;
  return n;
}

function optNum(v, min, max) {
  if (v === null || v === undefined || v === "") return null;
  const n = Number(v);
  if (!Number.isFinite(n) || n < min || n > max) return null;
  return n;
}

function cleanStr(v, maxLen = 65536) {
  if (typeof v !== "string") return "";
  return v.length > maxLen ? v.slice(0, maxLen) : v;
}

function cleanStrList(v, maxItems = 128, maxLen = 256) {
  if (!Array.isArray(v)) return [];
  const out = [];
  const seen = new Set();
  for (const item of v) {
    const s = String(item ?? "").trim();
    if (!s || s.length > maxLen || seen.has(s)) continue;
    seen.add(s);
    out.push(s);
    if (out.length >= maxItems) break;
  }
  return out;
}

function cleanStringMap(v, maxEntries = 128, maxKeyLen = 128, maxValLen = 4096) {
  if (!isPlainObject(v)) return {};
  const out = {};
  let count = 0;
  for (const [rawK, rawV] of Object.entries(v)) {
    const k = String(rawK || "").trim();
    if (!k || k.length > maxKeyLen || BLOCKED_OBJECT_KEYS.has(k)) continue;
    if (rawV === null || rawV === undefined) continue;
    out[k] = cleanStr(String(rawV), maxValLen);
    if (++count >= maxEntries) break;
  }
  return out;
}

function cleanBoolMap(v, maxEntries = 128) {
  if (!isPlainObject(v)) return {};
  const out = {};
  let count = 0;
  for (const [rawK, rawV] of Object.entries(v)) {
    const k = String(rawK || "").trim();
    if (!k || k.length > 128 || BLOCKED_OBJECT_KEYS.has(k)) continue;
    if (typeof rawV !== "boolean") continue;
    out[k] = rawV;
    if (++count >= maxEntries) break;
  }
  return out;
}

function sanitizeJsonObject(v, depth = 0) {
  if (depth > 8 || !isPlainObject(v)) return {};
  const out = {};
  let count = 0;
  for (const [k, val] of Object.entries(v)) {
    if (!k || BLOCKED_OBJECT_KEYS.has(k)) continue;
    if (val === undefined) continue;
    if (isPlainObject(val)) out[k] = sanitizeJsonObject(val, depth + 1);
    else if (Array.isArray(val)) out[k] = val.slice(0, 256).map(x => (isPlainObject(x) ? sanitizeJsonObject(x, depth + 1) : x));
    else if (["string", "number", "boolean"].includes(typeof val) || val === null) out[k] = val;
    if (++count >= 256) break;
  }
  return out;
}

function cleanPromptPatches(v) {
  if (!Array.isArray(v)) return [];
  const out = [];
  for (const item of v.slice(0, 64)) {
    if (!isPlainObject(item)) continue;
    const find = cleanStr(item.find ?? "", 8192);
    if (!find) continue;
    const isRegex = Boolean(item.isRegex);
    const flags = cleanStr(item.flags ?? "g", 8).replace(/[^gimsu]/g, "") || "g";
    if (isRegex) {
      try { new RegExp(find, flags); } catch { continue; }
    }
    out.push({
      id: cleanStr(item.id || `patch_${out.length + 1}`, 64) || `patch_${out.length + 1}`,
      enabled: item.enabled !== false,
      find,
      replace: cleanStr(item.replace ?? "", 32768),
      isRegex,
      flags,
    });
  }
  return out;
}

export function normalizeAgentControlProfile(raw = {}) {
  const base = defaultAgentControlProfile();
  if (!isPlainObject(raw)) return base;
  const p = isPlainObject(raw.prompt) ? raw.prompt : {};
  const inj = isPlainObject(raw.injections) ? raw.injections : {};
  const t = isPlainObject(raw.tools) ? raw.tools : {};
  const rt = isPlainObject(raw.runtime) ? raw.runtime : {};
  const w = isPlainObject(raw.wire) ? raw.wire : {};

  const settingSources = Array.isArray(inj.claudeSettingSources)
    ? [...new Set(inj.claudeSettingSources.map(x => String(x || "").trim()).filter(x => VALID_CLAUDE_SOURCES.has(x)))]
    : null;

  return {
    enabled: Boolean(raw.enabled),
    captureEnabled: raw.captureEnabled === true,
    prompt: {
      mode: PROMPT_MODES.has(p.mode) ? p.mode : "default",
      customSystemPrompt: cleanStr(p.customSystemPrompt ?? "", 262144),
      customSystemPromptFile: cleanStr(p.customSystemPromptFile ?? "", 512).trim(),
      developerInstructions: cleanStr(p.developerInstructions ?? "", 131072),
      compactPrompt: cleanStr(p.compactPrompt ?? "", 65536),
      planModeInstructions: cleanStr(p.planModeInstructions ?? "", 65536),
      includeGaliaisArtifactsPrompt: (p.includeGaliaisArtifactsPrompt ?? p["include" + legacyTitle + "ArtifactsPrompt"]) !== false,
      galiaisArtifactsPromptOverride: cleanStr(p.galiaisArtifactsPromptOverride ?? p[legacyName + "ArtifactsPromptOverride"] ?? "", 65536),
      stripBillingHeader: Boolean(p.stripBillingHeader),
      stripXmlBlocks: cleanStrList(p.stripXmlBlocks, 64, 96),
      promptPatches: cleanPromptPatches(p.promptPatches),
    },
    injections: {
      codexIncludePermissionsInstructions: optBool(inj.codexIncludePermissionsInstructions),
      codexIncludeEnvironmentContext: optBool(inj.codexIncludeEnvironmentContext),
      codexIncludeEnvironmentContextTime: optBool(inj.codexIncludeEnvironmentContextTime),
      codexIncludeCollaborationModeInstructions: optBool(inj.codexIncludeCollaborationModeInstructions),
      codexIncludeAppsInstructions: optBool(inj.codexIncludeAppsInstructions),
      codexHideAgentReasoning: optBool(inj.codexHideAgentReasoning),
      codexShowRawAgentReasoning: optBool(inj.codexShowRawAgentReasoning),
      codexAllowLoginShell: optBool(inj.codexAllowLoginShell),
      codexAnalyticsEnabled: optBool(inj.codexAnalyticsEnabled),
      codexCheckUpdates: optBool(inj.codexCheckUpdates),
      codexOmitSkillDescriptions: optBool(inj.codexOmitSkillDescriptions),
      codexSkipHostSkillDiscovery: optBool(inj.codexSkipHostSkillDiscovery),
      codexSuppressModelChangeAnnouncements: optBool(inj.codexSuppressModelChangeAnnouncements),
      codexVerbosity: VALID_CODEX_VERBOSITY.has(inj.codexVerbosity) ? inj.codexVerbosity : "",
      codexSandboxMode: VALID_CODEX_SANDBOX.has(inj.codexSandboxMode) ? inj.codexSandboxMode : "",
      codexContextWindow: optInt(inj.codexContextWindow, 1024, 10_000_000),
      codexAutoCompactLimit: optInt(inj.codexAutoCompactLimit, 1024, 10_000_000),
      codexToolOutputTokenLimit: optInt(inj.codexToolOutputTokenLimit, 256, 2_000_000),
      codexFeatures: cleanBoolMap(inj.codexFeatures),
      codexConfigOverrides: sanitizeJsonObject(inj.codexConfigOverrides),

      claudeSettingSources: settingSources,
      claudeVerbatimPrompts: optBool(inj.claudeVerbatimPrompts),
      claudeStrictMcpConfig: optBool(inj.claudeStrictMcpConfig),
      claudePromptSuggestions: optBool(inj.claudePromptSuggestions),
      claudeAgentProgressSummaries: optBool(inj.claudeAgentProgressSummaries),
      claudeEnableFileCheckpointing: optBool(inj.claudeEnableFileCheckpointing),
      claudePersistSession: optBool(inj.claudePersistSession),
      claudeIncludeHookEvents: optBool(inj.claudeIncludeHookEvents),
      claudeSandboxEnabled: optBool(inj.claudeSandboxEnabled),
      claudeSandboxConfig: sanitizeJsonObject(inj.claudeSandboxConfig),
      claudeMaxTurns: optInt(inj.claudeMaxTurns, 1, 10000),
      claudeMaxThinkingTokens: optInt(inj.claudeMaxThinkingTokens, 0, 1_000_000),
      claudeThinkingMode: VALID_CLAUDE_THINKING.has(inj.claudeThinkingMode) ? inj.claudeThinkingMode : "",
      claudeTaskBudget: optInt(inj.claudeTaskBudget, 1000, 100_000_000),
      claudeBetas: cleanStrList(inj.claudeBetas, 32, 128),
      claudeSkillsMode: ["", "all", "none", "custom"].includes(inj.claudeSkillsMode) ? inj.claudeSkillsMode : "",
      claudeSkillsList: cleanStrList(inj.claudeSkillsList, 128, 128),
      claudeMcpToolTimeoutMs: optInt(inj.claudeMcpToolTimeoutMs, 1000, 86_400_000),
      claudeDisableNonEssentialTraffic: optBool(inj.claudeDisableNonEssentialTraffic),
      claudeDisableAutoMemory: optBool(inj.claudeDisableAutoMemory),
      claudeDisableClaudeMds: optBool(inj.claudeDisableClaudeMds),
      claudeDisablePromptCaching: optBool(inj.claudeDisablePromptCaching),
      claudeAutoCompactPct: optInt(inj.claudeAutoCompactPct, 5, 99),
      claudeMaxOutputTokens: optInt(inj.claudeMaxOutputTokens, 256, 512_000),
      claudeSettingsPatch: sanitizeJsonObject(inj.claudeSettingsPatch),

      agyIncludeDefaultCustomizations: optBool(inj.agyIncludeDefaultCustomizations),
      agyDisableSlashCommands: optBool(inj.agyDisableSlashCommands),
      agyDisableTelemetry: optBool(inj.agyDisableTelemetry),
      agyDisableLatex: optBool(inj.agyDisableLatex),
      agyDisableEmbeddedRipgrep: optBool(inj.agyDisableEmbeddedRipgrep),
      agyAutoCompactOverride: cleanStr(inj.agyAutoCompactOverride ?? "", 64).trim(),
      agyCmdOutputPercentage: optInt(inj.agyCmdOutputPercentage, 1, 100),
      agyPrintTimeoutSec: optInt(inj.agyPrintTimeoutSec, 5, 86_400),
      agyOverrideUserAgent: cleanStr(inj.agyOverrideUserAgent ?? "", 160).trim(),
      agyAutoReview: optBool(inj.agyAutoReview),
      agyCustomMeta: sanitizeJsonObject(inj.agyCustomMeta),
    },
    tools: {
      mode: TOOL_MODES.has(t.mode) ? t.mode : "default",
      allowedTools: cleanStrList(t.allowedTools, 256, 128),
      disallowedTools: cleanStrList(t.disallowedTools, 256, 128),
      toolAliases: cleanStringMap(t.toolAliases, 128, 128, 128),
      disableDynamicDelegationTools: Boolean(t.disableDynamicDelegationTools),
    },
    runtime: {
      extraCliArgs: cleanStrList(rt.extraCliArgs, 128, 1024),
      extraEnv: cleanStringMap(rt.extraEnv, 128, 128, 4096),
      unsetEnv: cleanStrList(rt.unsetEnv, 128, 128),
    },
    wire: {
      enableForOfficial: Boolean(w.enableForOfficial),
      temperature: optNum(w.temperature, 0, 2),
      topP: optNum(w.topP, 0, 1),
      topK: optInt(w.topK, 1, 10000),
      maxOutputTokens: optInt(w.maxOutputTokens, 1, 2_000_000),
      stopSequences: cleanStrList(w.stopSequences, 32, 256),
      parallelToolCalls: optBool(w.parallelToolCalls),
      toolChoice: VALID_TOOL_CHOICE.has(w.toolChoice) ? w.toolChoice : "",
      extraHeaders: cleanStringMap(w.extraHeaders, 64, 128, 2048),
      removeHeaders: cleanStrList(w.removeHeaders, 64, 128),
      bodyPatch: sanitizeJsonObject(w.bodyPatch),
      deleteBodyKeys: cleanStrList(w.deleteBodyKeys, 64, 128),
    },
  };
}

const fileCache = new Map(); // filePath -> {mtimeMs, size, data}

export function agentControlFilePath(home = process.env.HOME || os.homedir()) {
  return statePath(home, "agent-control-overrides.json");
}

export function agentWireCapturePath(agentId, home = process.env.HOME || os.homedir()) {
  const safe = String(agentId || "unknown").replace(/[^a-zA-Z0-9._-]/g, "_").slice(0, 64) || "unknown";
  return path.join(statePath(home, "agent-wire-captures"), `${safe}.json`);
}

function readStoreFileSync(filePath) {
  try {
    const st = fs.statSync(filePath);
    const cached = fileCache.get(filePath);
    if (cached && cached.ino === st.ino && cached.mtimeMs === st.mtimeMs && cached.size === st.size) return cached.data;
    const raw = fs.readFileSync(filePath, "utf8");
    const parsed = JSON.parse(raw);
    const data = isPlainObject(parsed) ? parsed : {version: 1, agents: {}};
    if (!isPlainObject(data.agents)) data.agents = {};
    fileCache.set(filePath, {ino: st.ino, mtimeMs: st.mtimeMs, size: st.size, data});
    return data;
  } catch {
    return {version: 1, agents: {}};
  }
}

export function readAgentControlProfileSync(agentId, {home = process.env.HOME || os.homedir(), fallbackToBase = true} = {}) {
  const id = String(agentId || "").trim();
  if (!id) return defaultAgentControlProfile();
  const store = readStoreFileSync(agentControlFilePath(home));
  const direct = store.agents[id];
  if (isPlainObject(direct)) return normalizeAgentControlProfile(direct);
  if (fallbackToBase) {
    const base = resolveControlBaseEngine(id);
    if (base !== id && isPlainObject(store.agents[base])) {
      return {...normalizeAgentControlProfile(store.agents[base]), captureEnabled: false};
    }
  }
  return defaultAgentControlProfile();
}

export function readProfileLaunchSync(id, {profilesRoot = process.env.GALIAIS_PROFILES_ROOT || "/opt/galiais-profiles"} = {}) {
  if (!/^(cx|cc|cl|ag|pi|oc|omp)_[a-z0-9_-]{1,29}$/.test(id)) return null;
  const root = path.join(profilesRoot, id);
  const file = path.join(root, "profile.launch.json");
  let instance;
  try {
    if (fs.realpathSync(file) !== file || !fs.lstatSync(file).isFile()) throw new Error("分身启动配置路径无效");
    instance = JSON.parse(fs.readFileSync(file, "utf8"));
  } catch (err) {
    if (err.code === "ENOENT") return null;
    throw err;
  }
  if (instance.id !== id) throw new Error("分身启动配置不匹配");
  return instance;
}

// Combine instance settings only at launch. The control editor must never persist this merged view.
export function readLaunchControlSync(id, options = {}, instance = readProfileLaunchSync(id, options)) {
  if (!instance) return readAgentControlProfileSync(id, options);
  const store = readStoreFileSync(agentControlFilePath(options.home || process.env.HOME || os.homedir()));
  const direct = store.agents[id];
  const control = isPlainObject(direct) ? normalizeAgentControlProfile(direct) : defaultAgentControlProfile();
  const base = store.agents[resolveControlBaseEngine(id)];
  if (!isPlainObject(direct) && instance.copyConfig !== false && isPlainObject(base) && options.fallbackToBase !== false) {
    const inherited = {...normalizeAgentControlProfile(base), captureEnabled:false};
    if (instance.copySystemPrompt === false) inherited.prompt = defaultAgentControlProfile().prompt;
    if (instance.copyEnvVars === false) {
      inherited.runtime.extraEnv = {};
      inherited.runtime.unsetEnv = [];
    }
    Object.assign(control,inherited);
  }
  const merged = control.enabled ? control : defaultAgentControlProfile();
  const prefix = String(instance.systemPromptPrefix || "").trim();
  const applyLaunchRuntime = /^(cx|cc|cl|pi|oc|omp)_/.test(id);
  if (prefix) {
    merged.prompt.developerInstructions = [prefix, merged.prompt.developerInstructions].filter(Boolean).join("\n\n");
    merged.enabled = true;
  }
  if (applyLaunchRuntime) {
    const env = instance.extraEnv || {};
    const args = Array.isArray(instance.extraCliArgs) ? instance.extraCliArgs : [];
    if (Object.keys(env).length || args.length) {
      merged.runtime.extraEnv = {...merged.runtime.extraEnv, ...env};
      merged.runtime.extraCliArgs = [...merged.runtime.extraCliArgs, ...args];
      merged.enabled = true;
    }
  }
  return normalizeAgentControlProfile(merged);
}

export function computeAgentControlFingerprint(profile) {
  return createHash("sha256").update(JSON.stringify(profile || {})).digest("hex").slice(0, 20);
}

// A single file contains every agent. Hold the lock from the fresh read through rename.
async function updateControlProfile(agentId, profile, home) {
  const id = String(agentId || "").trim();
  if (!id || BLOCKED_OBJECT_KEYS.has(id) || id.length > 64) throw new Error("无效的 Agent 标识");
  const filePath = agentControlFilePath(home);
  await fsp.mkdir(path.dirname(filePath), {recursive: true, mode: 0o700});
  const lock = filePath + ".lock";
  const deadline = Date.now() + 8000;
  for (;;) {
    try {
      await fsp.mkdir(lock, {mode: 0o700});
      break;
    } catch (err) {
      if (err.code !== "EEXIST") throw err;
      const stat = await fsp.stat(lock).catch(() => null);
      if (stat && Date.now() - stat.mtimeMs > 60000) await fsp.rmdir(lock).catch(() => {});
      if (Date.now() >= deadline) throw new Error("配置正在写入，请稍后重试");
      await new Promise(resolve => setTimeout(resolve, 10 + Math.random() * 20));
    }
  }
  const tmp = filePath + "." + randomBytes(6).toString("hex") + ".tmp";
  try {
    const raw = await fsp.readFile(filePath, "utf8").catch(err => {
      if (err.code !== "ENOENT") throw err;
      return '{"agents":{}}';
    });
    const store = JSON.parse(raw);
    if (!isPlainObject(store?.agents)) throw new Error("配置文件损坏，已保留原文件");
    if (profile === null) delete store.agents[id];
    else store.agents[id] = profile;
    const payload = {...store, version: 1, updatedAt: new Date().toISOString()};
    await fsp.writeFile(tmp, JSON.stringify(payload, null, 2) + "\n", {mode: 0o600});
    await fsp.rename(tmp, filePath);
    fileCache.delete(filePath);
    const effective = readAgentControlProfileSync(id, {home});
    return {agentId: id, baseEngineId: resolveControlBaseEngine(id), profile: effective, fingerprint: computeAgentControlFingerprint(effective)};
  } finally {
    await fsp.rm(tmp, {force: true}).catch(() => {});
    await fsp.rmdir(lock);
  }
}

export function writeAgentControlProfile(agentId, rawProfile, {home = process.env.HOME || os.homedir()} = {}) {
  return updateControlProfile(agentId, normalizeAgentControlProfile(rawProfile), home);
}

export function resetAgentControlProfile(agentId, {home = process.env.HOME || os.homedir(), inherit = false} = {}) {
  const clone = resolveControlBaseEngine(agentId) !== String(agentId || "").trim();
  return updateControlProfile(agentId, clone && !inherit ? defaultAgentControlProfile() : null, home);
}

export function clearCapturedWireSnapshot(agentId, {home = process.env.HOME || os.homedir()} = {}) {
  return fsp.rm(agentWireCapturePath(agentId, home), {force: true});
}

export function resolveCustomSystemPromptTextSync(profile, home = process.env.HOME || os.homedir()) {
  if (!profile?.enabled) return "";
  const fileSpec = String(profile.prompt?.customSystemPromptFile || "").trim();
  if (fileSpec) {
    try {
      const expanded = fileSpec.startsWith("~/") ? path.join(home, fileSpec.slice(2)) : fileSpec;
      const resolved = path.resolve(expanded);
      const allowedRoot = path.resolve(home);
      if (resolved === allowedRoot || resolved.startsWith(allowedRoot + path.sep)) {
        const st = fs.statSync(resolved);
        if (st.isFile() && st.size <= 512 * 1024) {
          const text = fs.readFileSync(resolved, "utf8");
          if (text.trim()) return text;
        }
      }
    } catch {}
  }
  return String(profile.prompt?.customSystemPrompt || "");
}

export function applyRuntimeEnvOverrides(env, profile) {
  if (!profile?.enabled || !env || typeof env !== "object") return env;
  const unset = profile.runtime?.unsetEnv || [];
  for (const k of unset) {
    if (k && k !== "HOME" && k !== "PATH") delete env[k];
  }
  const extra = profile.runtime?.extraEnv || {};
  for (const [k, v] of Object.entries(extra)) {
    if (k && !BLOCKED_OBJECT_KEYS.has(k)) env[k] = String(v);
  }
  return env;
}

export function stripXmlPromptBlocks(text, tags) {
  let out = String(text || "");
  if (!out || !Array.isArray(tags) || !tags.length) return out;
  for (const rawTag of tags) {
    const tag = String(rawTag || "").trim();
    if (!tag) continue;
    const escaped = tag.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    const re = new RegExp(`<${escaped}(?:\\s[^>]*)?>[\\s\\S]*?<\\/${escaped}>\\s*`, "gi");
    out = out.replace(re, "");
  }
  return out.replace(/\n{3,}/g, "\n\n").trim();
}

export function applyPromptTextTransform(originalText, profile, home = process.env.HOME || os.homedir()) {
  const base = String(originalText ?? "");
  if (!profile?.enabled) return base;
  const p = profile.prompt || {};
  const custom = resolveCustomSystemPromptTextSync(profile, home);
  let next = base;

  if (p.mode === "empty") {
    next = "";
  } else if (p.mode === "replace") {
    next = custom;
  } else {
    if (Array.isArray(p.stripXmlBlocks) && p.stripXmlBlocks.length) {
      next = stripXmlPromptBlocks(next, p.stripXmlBlocks);
    }
    if (Array.isArray(p.promptPatches) && p.promptPatches.length) {
      for (const patch of p.promptPatches) {
        if (!patch?.enabled || !patch.find) continue;
        try {
          if (patch.isRegex) {
            const re = new RegExp(patch.find, patch.flags || "g");
            next = next.replace(re, patch.replace ?? "");
          } else {
            next = next.split(patch.find).join(patch.replace ?? "");
          }
        } catch {}
      }
    }
    const trimmedCustom = custom.trim();
    if (p.mode === "prepend" && trimmedCustom && !next.includes(trimmedCustom)) {
      next = next.trim() ? `${trimmedCustom}\n\n${next}` : trimmedCustom;
    } else if (p.mode === "append" && trimmedCustom && !next.includes(trimmedCustom)) {
      next = next.trim() ? `${next}\n\n${trimmedCustom}` : trimmedCustom;
    }
  }
  return next;
}

function deepMergePlain(base, patch, depth = 0) {
  if (depth > 8 || !isPlainObject(patch)) return base;
  const out = isPlainObject(base) ? {...base} : {};
  for (const [k, v] of Object.entries(patch)) {
    if (!k || BLOCKED_OBJECT_KEYS.has(k)) continue;
    out[k] = isPlainObject(v) ? deepMergePlain(out[k], v, depth + 1) : structuredClone(v);
  }
  return out;
}

function deleteByDotPath(obj, dotPath) {
  if (!isPlainObject(obj) || typeof dotPath !== "string" || !dotPath.trim()) return;
  const parts = dotPath.split(".").map(s => s.trim()).filter(Boolean);
  if (!parts.length || parts.some(p => BLOCKED_OBJECT_KEYS.has(p))) return;
  let cur = obj;
  for (let i = 0; i < parts.length - 1; i++) {
    const next = cur[parts[i]];
    if (!isPlainObject(next)) return;
    cur = next;
  }
  delete cur[parts[parts.length - 1]];
}

export function hasActiveWireOverrides(profile) {
  if (!profile?.enabled) return false;
  if (profile.captureEnabled) return true;
  const p = profile.prompt || {};
  const t = profile.tools || {};
  const w = profile.wire || {};
  if (p.mode !== "default") return true;
  if (p.stripBillingHeader) return true;
  if (p.stripXmlBlocks?.length) return true;
  if (p.promptPatches?.some(x => x?.enabled && x.find)) return true;
  if (t.mode && t.mode !== "default") return true;
  if (w.temperature != null || w.topP != null || w.topK != null || w.maxOutputTokens != null) return true;
  if (w.stopSequences?.length || w.parallelToolCalls != null || w.toolChoice) return true;
  if (Object.keys(w.extraHeaders || {}).length || w.removeHeaders?.length) return true;
  if (Object.keys(w.bodyPatch || {}).length || w.deleteBodyKeys?.length) return true;
  return false;
}

function toolMatchesList(name, list) {
  const target = String(name || "").trim().toLowerCase();
  if (!target || !Array.isArray(list) || !list.length) return false;
  for (const raw of list) {
    const pat = String(raw || "").trim().toLowerCase();
    if (!pat) continue;
    if (pat === target) return true;
    if (pat.endsWith("*") && target.startsWith(pat.slice(0, -1))) return true;
    if (pat.startsWith("*") && target.endsWith(pat.slice(1))) return true;
  }
  return false;
}

function isToolAllowedByPolicy(name, toolsCfg) {
  const mode = toolsCfg?.mode || "default";
  if (mode === "none") return false;
  if (mode === "allowlist") return toolMatchesList(name, toolsCfg.allowedTools);
  if (mode === "blocklist") return !toolMatchesList(name, toolsCfg.disallowedTools);
  return true;
}

function extractToolName(item, protocol) {
  if (!item || typeof item !== "object") return "";
  if (protocol === "openai_chat") return String(item.function?.name || item.name || "").trim();
  return String(item.name || item.type || "").trim();
}

export function extractWireToolNames(payload, protocol) {
  const names = [];
  if (!isPlainObject(payload) || !Array.isArray(payload.tools)) return names;
  if (protocol === "google_gemini") {
    for (const group of payload.tools) {
      if (Array.isArray(group?.functionDeclarations)) {
        for (const fn of group.functionDeclarations) {
          if (fn?.name) names.push(String(fn.name));
        }
      } else if (group && typeof group === "object") {
        for (const k of Object.keys(group)) {
          if (k !== "functionDeclarations") names.push(k);
        }
      }
    }
    return [...new Set(names)];
  }
  for (const t of payload.tools) {
    const n = extractToolName(t, protocol);
    if (n) names.push(n);
  }
  return [...new Set(names)];
}

export function extractWireSystemPrompt(payload, protocol) {
  if (!isPlainObject(payload)) return "";
  if (protocol === "openai_responses") {
    return typeof payload.instructions === "string" ? payload.instructions : "";
  }
  if (protocol === "anthropic_messages") {
    if (typeof payload.system === "string") return payload.system;
    if (Array.isArray(payload.system)) {
      return payload.system
        .filter(b => b && typeof b === "object" && typeof b.text === "string")
        .map(b => b.text)
        .join("\n\n");
    }
    return "";
  }
  if (protocol === "google_gemini") {
    const si = payload.systemInstruction || payload.system_instruction;
    if (typeof si === "string") return si;
    if (Array.isArray(si?.parts)) {
      return si.parts.filter(p => typeof p?.text === "string").map(p => p.text).join("\n\n");
    }
    return "";
  }
  if (protocol === "openai_chat" && Array.isArray(payload.messages)) {
    return payload.messages
      .filter(m => m && (m.role === "system" || m.role === "developer"))
      .map(m => (typeof m.content === "string" ? m.content : Array.isArray(m.content) ? m.content.filter(c => typeof c?.text === "string").map(c => c.text).join("\n") : ""))
      .filter(Boolean)
      .join("\n\n");
  }
  return "";
}

export function applyAgentControlToWireHeaders(headers, profile) {
  const out = (headers && typeof headers === "object") ? headers : {};
  if (!profile?.enabled) return out;
  const w = profile.wire || {};
  const removeSet = new Set((w.removeHeaders || []).map(h => String(h || "").trim().toLowerCase()).filter(Boolean));
  if (removeSet.size > 0) {
    for (const key of Object.keys(out)) {
      if (removeSet.has(key.toLowerCase()) && !SENSITIVE_HEADER_RE.test(key)) {
        delete out[key];
      }
    }
  }
  for (const [k, v] of Object.entries(w.extraHeaders || {})) {
    const cleanKey = String(k || "").trim();
    if (!cleanKey || SENSITIVE_HEADER_RE.test(cleanKey) || /[\r\n]/.test(cleanKey) || /[\r\n]/.test(String(v))) continue;
    out[cleanKey] = String(v);
  }
  return out;
}

export function applyAgentControlToWirePayload(payload, protocol, profile, {home = process.env.HOME || os.homedir(), isCompact = false} = {}) {
  const originalSystemPrompt = extractWireSystemPrompt(payload, protocol);
  const originalToolNames = extractWireToolNames(payload, protocol);
  if (!isPlainObject(payload) || !profile?.enabled) {
    return {body: payload, originalSystemPrompt, effectiveSystemPrompt: originalSystemPrompt, originalToolNames, effectiveToolNames: originalToolNames, mutated: false};
  }

  let body = structuredClone(payload);
  let mutated = false;
  const p = profile.prompt || {};
  const t = profile.tools || {};
  const w = profile.wire || {};

  // 1) 系统提示词覆写（支持全部 4 种协议）
  const promptNeedsChange = p.mode !== "default" || p.stripBillingHeader || p.stripXmlBlocks?.length > 0 || p.promptPatches?.some(x => x?.enabled && x.find) || (isCompact && p.compactPrompt);
  if (promptNeedsChange) {
    if (protocol === "openai_responses") {
      if (isCompact && p.compactPrompt) {
        body.instructions = p.compactPrompt;
        mutated = true;
      } else {
        const customForDedup = (p.mode === "append" || p.mode === "prepend") ? resolveCustomSystemPromptTextSync(profile, home).trim() : "";
        const alreadyInInput = Boolean(customForDedup && Array.isArray(body.input) && body.input.some(item => {
          if (!isPlainObject(item) || (item.role !== "developer" && item.role !== "system")) return false;
          if (typeof item.content === "string") return item.content.includes(customForDedup);
          if (Array.isArray(item.content)) return item.content.some(c => typeof c?.text === "string" && c.text.includes(customForDedup));
          return false;
        }));
        const effectiveProfile = alreadyInInput ? {...profile, prompt: {...p, mode: "default"}} : profile;
        const nextInstr = applyPromptTextTransform(typeof body.instructions === "string" ? body.instructions : "", effectiveProfile, home);
        if (nextInstr !== (body.instructions ?? "")) {
          if (nextInstr) body.instructions = nextInstr;
          else delete body.instructions;
          mutated = true;
        }
      }
    } else if (protocol === "anthropic_messages") {
      let blocks = [];
      if (typeof body.system === "string") blocks = [{type: "text", text: body.system}];
      else if (Array.isArray(body.system)) blocks = body.system.map(b => (isPlainObject(b) ? {...b} : b));
      if (p.stripBillingHeader) {
        blocks = blocks.filter(b => !(typeof b?.text === "string" && /^\s*x-anthropic-billing-header\s*:/i.test(b.text)));
      }
      if (p.mode === "empty") {
        delete body.system;
        mutated = true;
      } else if (p.mode === "replace") {
        const custom = resolveCustomSystemPromptTextSync(profile, home);
        if (custom.trim()) body.system = [{type: "text", text: custom}];
        else delete body.system;
        mutated = true;
      } else {
        const transformed = [];
        for (const blk of blocks) {
          if (isPlainObject(blk) && typeof blk.text === "string") {
            let txt = blk.text;
            if (p.stripXmlBlocks?.length) txt = stripXmlPromptBlocks(txt, p.stripXmlBlocks);
            for (const patch of p.promptPatches || []) {
              if (!patch?.enabled || !patch.find) continue;
              try {
                txt = patch.isRegex ? txt.replace(new RegExp(patch.find, patch.flags || "g"), patch.replace ?? "") : txt.split(patch.find).join(patch.replace ?? "");
              } catch {}
            }
            if (txt.trim()) transformed.push({...blk, text: txt});
          } else {
            transformed.push(blk);
          }
        }
        const custom = resolveCustomSystemPromptTextSync(profile, home).trim();
        const combinedText = transformed.map(b => (typeof b?.text === "string" ? b.text : "")).join("\n");
        if (p.mode === "prepend" && custom && !combinedText.includes(custom)) transformed.unshift({type: "text", text: custom});
        else if (p.mode === "append" && custom && !combinedText.includes(custom)) transformed.push({type: "text", text: custom});
        if (transformed.length) body.system = transformed;
        else delete body.system;
        mutated = true;
      }
    } else if (protocol === "google_gemini") {
      const targetKey = body.system_instruction && !body.systemInstruction ? "system_instruction" : "systemInstruction";
      const nextText = applyPromptTextTransform(originalSystemPrompt, profile, home);
      if (nextText !== originalSystemPrompt || p.mode === "empty" || p.mode === "replace") {
        if (nextText.trim()) {
          body[targetKey] = {role: "user", parts: [{text: nextText}]};
        } else {
          delete body.systemInstruction;
          delete body.system_instruction;
        }
        mutated = true;
      }
    } else if (protocol === "openai_chat" && Array.isArray(body.messages)) {
      const nextText = applyPromptTextTransform(originalSystemPrompt, profile, home);
      if (nextText !== originalSystemPrompt || p.mode === "empty" || p.mode === "replace") {
        const rest = body.messages.filter(m => !(m && (m.role === "system" || m.role === "developer")));
        body.messages = nextText.trim() ? [{role: "system", content: nextText}, ...rest] : rest;
        mutated = true;
      }
    }
  }

  // 2) 工具列表线级过滤（突破 CLI 内置硬编码工具限制）
  if (t.mode && t.mode !== "default" && Array.isArray(body.tools)) {
    if (t.mode === "none") {
      delete body.tools;
      delete body.tool_choice;
      delete body.toolConfig;
      mutated = true;
    } else if (protocol === "google_gemini") {
      const filteredGroups = [];
      for (const group of body.tools) {
        if (!isPlainObject(group)) continue;
        if (Array.isArray(group.functionDeclarations)) {
          const fns = group.functionDeclarations.filter(fn => isToolAllowedByPolicy(fn?.name, t));
          if (fns.length) filteredGroups.push({...group, functionDeclarations: fns});
        } else {
          const keys = Object.keys(group);
          if (keys.some(k => isToolAllowedByPolicy(k, t))) filteredGroups.push(group);
        }
      }
      if (filteredGroups.length) body.tools = filteredGroups;
      else delete body.tools;
      mutated = true;
    } else {
      const filtered = body.tools.filter(item => isToolAllowedByPolicy(extractToolName(item, protocol), t));
      if (filtered.length) body.tools = filtered;
      else delete body.tools;
      mutated = true;
    }
  }

  // 3) 采样与生成参数线级覆写
  const isGemini = protocol === "google_gemini";
  const isAnthropic = protocol === "anthropic_messages";
  const isResponses = protocol === "openai_responses";
  if (isGemini && (w.temperature != null || w.topP != null || w.topK != null || w.maxOutputTokens != null || w.stopSequences?.length)) {
    body.generationConfig = isPlainObject(body.generationConfig) ? {...body.generationConfig} : {};
  }
  const gen = isGemini ? body.generationConfig : body;
  if (w.temperature != null) { gen.temperature = isAnthropic ? Math.min(1, w.temperature) : w.temperature; mutated = true; }
  if (w.topP != null) { gen[isGemini ? "topP" : "top_p"] = w.topP; mutated = true; }
  if (w.topK != null && !isResponses) { gen[isGemini ? "topK" : "top_k"] = w.topK; mutated = true; }
  if (w.maxOutputTokens != null) {
    if (isGemini) gen.maxOutputTokens = w.maxOutputTokens;
    else if (isResponses) body.max_output_tokens = w.maxOutputTokens;
    else if (isAnthropic) body.max_tokens = w.maxOutputTokens;
    else { delete body.max_tokens; body.max_completion_tokens = w.maxOutputTokens; }
    mutated = true;
  }
  if (w.stopSequences?.length && !isResponses) {
    gen[isGemini ? "stopSequences" : isAnthropic ? "stop_sequences" : "stop"] = w.stopSequences;
    mutated = true;
  }
  if (w.toolChoice && body.tools?.length) {
    if (isAnthropic) body.tool_choice = {type: w.toolChoice === "required" ? "any" : w.toolChoice};
    else if (isGemini) body.toolConfig = {...(body.toolConfig || {}), functionCallingConfig: {...(body.toolConfig?.functionCallingConfig || {}), mode: {auto: "AUTO", none: "NONE", required: "ANY"}[w.toolChoice]}};
    else body.tool_choice = w.toolChoice;
    mutated = true;
  }
  if (w.parallelToolCalls != null) {
    if (isAnthropic && body.tool_choice?.type !== "none") {
      body.tool_choice = {...(body.tool_choice || {type: "auto"}), disable_parallel_tool_use: !w.parallelToolCalls};
      mutated = true;
    } else if (!isGemini) {
      body.parallel_tool_calls = w.parallelToolCalls;
      mutated = true;
    }
  }

  // 4) 任意深层 JSON 补丁与字段删除（无 protectedFields 限制，完全交由用户掌控）
  if (isPlainObject(w.bodyPatch) && Object.keys(w.bodyPatch).length) {
    body = deepMergePlain(body, w.bodyPatch);
    mutated = true;
  }
  if (Array.isArray(w.deleteBodyKeys) && w.deleteBodyKeys.length) {
    for (const kp of w.deleteBodyKeys) deleteByDotPath(body, kp);
    mutated = true;
  }

  if (t.mode && t.mode !== "default") {
    const names = new Set(extractWireToolNames(body, protocol));
    if (!names.size) {
      delete body.tool_choice;
      delete body.parallel_tool_calls;
      delete body.toolConfig;
      delete body.tool_config;
    } else {
      const choice = body.tool_choice;
      const selected = choice?.function?.name || choice?.name;
      if (selected && !names.has(selected)) delete body.tool_choice;
      const config = body.toolConfig?.functionCallingConfig;
      if (Array.isArray(config?.allowedFunctionNames)) {
        config.allowedFunctionNames = config.allowedFunctionNames.filter(name => names.has(name));
        if (!config.allowedFunctionNames.length) {
          delete config.allowedFunctionNames;
          if (config.mode === "ANY") config.mode = "AUTO";
        }
      }
    }
    mutated = true;
  }
  return {
    body,
    originalSystemPrompt,
    effectiveSystemPrompt: extractWireSystemPrompt(body, protocol),
    originalToolNames,
    effectiveToolNames: extractWireToolNames(body, protocol),
    mutated,
  };
}

function tomlLiteralValue(v) {
  if (typeof v === "boolean") return v ? "true" : "false";
  if (typeof v === "number" && Number.isFinite(v)) return String(v);
  if (typeof v === "string") return JSON.stringify(v);
  if (Array.isArray(v)) return `[${v.map(tomlLiteralValue).join(", ")}]`;
  if (isPlainObject(v)) return `{${Object.entries(v).map(([k, val]) => `${JSON.stringify(k)} = ${tomlLiteralValue(val)}`).join(", ")}}`;
  return JSON.stringify(String(v ?? ""));
}

/** 为 Codex app-server 构造解除硬编码限制后的启动参数数组（支持沙箱、特性门控、config 键值与自定义 CLI 参数）。 */
export function buildCodexLaunchArgs(baseArgs, profile) {
  const args = Array.isArray(baseArgs) ? [...baseArgs] : [];
  // Codex rejects turn/settings/update without this flag, even on supported models.
  const server = args.indexOf("app-server");
  const configured = profile?.enabled && typeof profile.injections?.codexFeatures?.step_model_switching === "boolean";
  if (server >= 0 && !configured && !args.some(arg => String(arg).startsWith("features.step_model_switching="))) {
    args.splice(server, 0, "-c", "features.step_model_switching=true");
  }
  if (!profile?.enabled) return args;
  const inj = profile.injections || {};
  const extra = [];

  if (inj.codexSandboxMode && VALID_CODEX_SANDBOX.has(inj.codexSandboxMode)) {
    for (let i = 0; i < args.length - 1; i++) {
      if (args[i] === "-c" && typeof args[i + 1] === "string" && args[i + 1].startsWith("sandbox_mode=")) {
        args[i + 1] = `sandbox_mode=${JSON.stringify(inj.codexSandboxMode)}`;
      }
    }
  }
  const boolFlags = [
    ["include_permissions_instructions", inj.codexIncludePermissionsInstructions],
    ["include_environment_context", inj.codexIncludeEnvironmentContext],
    ["include_environment_context_time", inj.codexIncludeEnvironmentContextTime],
    ["include_collaboration_mode_instructions", inj.codexIncludeCollaborationModeInstructions],
    ["include_apps_instructions", inj.codexIncludeAppsInstructions],
    ["hide_agent_reasoning", inj.codexHideAgentReasoning],
    ["show_raw_agent_reasoning", inj.codexShowRawAgentReasoning],
    ["allow_login_shell", inj.codexAllowLoginShell],
    ["analytics.enabled", inj.codexAnalyticsEnabled],
    ["check_for_update_on_startup", inj.codexCheckUpdates],
    ["features.omit_skill_descriptions", inj.codexOmitSkillDescriptions],
    ["features.skip_host_skill_discovery", inj.codexSkipHostSkillDiscovery],
    ["features.suppress_model_change_announcements", inj.codexSuppressModelChangeAnnouncements],
  ];
  for (const [key, val] of boolFlags) {
    if (typeof val === "boolean") extra.push("-c", `${key}=${val ? "true" : "false"}`);
  }
  for (const [feat, val] of Object.entries(inj.codexFeatures || {})) {
    if (typeof val === "boolean" && /^[a-zA-Z0-9_.-]+$/.test(feat)) {
      extra.push("-c", `features.${feat}=${val ? "true" : "false"}`);
    }
  }
  if (inj.codexVerbosity) extra.push("-c", `model_verbosity=${JSON.stringify(inj.codexVerbosity)}`);
  if (inj.codexContextWindow != null) extra.push("-c", `model_context_window=${inj.codexContextWindow}`);
  if (inj.codexAutoCompactLimit != null) extra.push("-c", `model_auto_compact_token_limit=${inj.codexAutoCompactLimit}`);
  if (inj.codexToolOutputTokenLimit != null) extra.push("-c", `tool_output_token_limit=${inj.codexToolOutputTokenLimit}`);
  if (profile.prompt?.compactPrompt) extra.push("-c", `compact_prompt=${JSON.stringify(profile.prompt.compactPrompt)}`);

  const subIdx = args.indexOf("app-server");
  const insertAt = subIdx >= 0 ? subIdx : args.length;
  const userCli = Array.isArray(profile.runtime?.extraCliArgs) ? profile.runtime.extraCliArgs : [];
  args.splice(insertAt, 0, ...extra, ...userCli);
  return args;
}

/** 将用户配置应用到 Codex 线程和轮次。 */
export function applyCodexRpcOverrides(msg, profile, {home = process.env.HOME || os.homedir(), gatewayEndpoint = null, agentId = "codex"} = {}) {
  if (!isPlainObject(msg) || !profile?.enabled) return msg;
  const method = String(msg.method || "");
  if (method !== "thread/start" && method !== "thread/resume" && method !== "turn/start" && method !== "thread/settings/update") return msg;

  const p = profile.prompt || {};
  const inj = profile.injections || {};
  const t = profile.tools || {};
  const w = profile.wire || {};
  const next = {...msg, params: isPlainObject(msg.params) ? structuredClone(msg.params) : {}};
  const params = next.params;

  if (method === "thread/start" || method === "thread/resume") {
    const customPrompt = resolveCustomSystemPromptTextSync(profile, home);
    if (p.mode === "empty") {
      params.baseInstructions = "";
    } else if (p.mode === "replace" && customPrompt) {
      params.baseInstructions = customPrompt;
    }
    const devParts = [];
    if (p.developerInstructions.trim()) devParts.push(p.developerInstructions.trim());
    if ((p.mode === "append" || p.mode === "prepend") && customPrompt.trim()) {
      if (p.mode === "prepend") devParts.unshift(customPrompt.trim());
      else devParts.push(customPrompt.trim());
    }
    if (devParts.length) {
      params.developerInstructions = devParts.join("\n\n");
    }
    if (inj.codexSandboxMode && VALID_CODEX_SANDBOX.has(inj.codexSandboxMode)) {
      params.sandbox = inj.codexSandboxMode;
    }
    if (t.disableDynamicDelegationTools || t.mode === "none") {
      params.dynamicTools = [];
    }
    const cfg = isPlainObject(params.config) ? {...params.config} : {};
    const setIf = (k, v) => { if (v !== null && v !== undefined && v !== "") cfg[k] = v; };
    setIf("include_permissions_instructions", inj.codexIncludePermissionsInstructions);
    setIf("include_environment_context", inj.codexIncludeEnvironmentContext);
    setIf("include_environment_context_time", inj.codexIncludeEnvironmentContextTime);
    setIf("include_collaboration_mode_instructions", inj.codexIncludeCollaborationModeInstructions);
    setIf("include_apps_instructions", inj.codexIncludeAppsInstructions);
    setIf("hide_agent_reasoning", inj.codexHideAgentReasoning);
    setIf("show_raw_agent_reasoning", inj.codexShowRawAgentReasoning);
    setIf("allow_login_shell", inj.codexAllowLoginShell);
    if (inj.codexAnalyticsEnabled !== null) cfg["analytics.enabled"] = inj.codexAnalyticsEnabled;
    setIf("check_for_update_on_startup", inj.codexCheckUpdates);
    if (inj.codexOmitSkillDescriptions !== null) cfg["features.omit_skill_descriptions"] = inj.codexOmitSkillDescriptions;
    if (inj.codexSkipHostSkillDiscovery !== null) cfg["features.skip_host_skill_discovery"] = inj.codexSkipHostSkillDiscovery;
    if (inj.codexSuppressModelChangeAnnouncements !== null) cfg["features.suppress_model_change_announcements"] = inj.codexSuppressModelChangeAnnouncements;
    setIf("model_verbosity", inj.codexVerbosity);
    setIf("model_context_window", inj.codexContextWindow);
    setIf("model_auto_compact_token_limit", inj.codexAutoCompactLimit);
    setIf("tool_output_token_limit", inj.codexToolOutputTokenLimit);
    setIf("compact_prompt", p.compactPrompt);
    for (const [feat, val] of Object.entries(inj.codexFeatures || {})) {
      if (typeof val === "boolean") cfg[`features.${feat}`] = val;
    }
    if (isPlainObject(inj.codexConfigOverrides)) {
      for (const [k, v] of Object.entries(inj.codexConfigOverrides)) {
        if (k && !BLOCKED_OBJECT_KEYS.has(k)) cfg[k] = v;
      }
    }
    // 官方账号按需透传至本地网关以启用线级提示词/工具/参数覆写（自定义服务商本就走网关，不覆盖）
    const isOfficialCodex = !params.modelProvider || params.modelProvider === "openai";
    if (isOfficialCodex && w.enableForOfficial && gatewayEndpoint?.port > 0 && gatewayEndpoint?.token && hasActiveWireOverrides(profile)) {
      const tok = encodeURIComponent(gatewayEndpoint.token);
      const aid = encodeURIComponent(String(agentId || "codex"));
      cfg.openai_base_url = `http://127.0.0.1:${gatewayEndpoint.port}/passthrough/codex-openai/${tok}/agent/${aid}`;
      cfg.chatgpt_base_url = `http://127.0.0.1:${gatewayEndpoint.port}/passthrough/codex-chatgpt/${tok}/agent/${aid}`;
    }
    if (Object.keys(cfg).length) params.config = cfg;
    return next;
  }

  // Native goals use thread settings for subsequent turns.
  if (method === "turn/start" || method === "thread/settings/update") {
    if (p.planModeInstructions.trim() && isPlainObject(params.collaborationMode)) {
      const modeName = String(params.collaborationMode.mode || "").toLowerCase();
      if (modeName === "plan") {
        params.collaborationMode = {
          ...params.collaborationMode,
          settings: {
            ...(isPlainObject(params.collaborationMode.settings) ? params.collaborationMode.settings : {}),
            developer_instructions: p.planModeInstructions.trim(),
          },
        };
      }
    }
    if (inj.codexSandboxMode && VALID_CODEX_SANDBOX.has(inj.codexSandboxMode) && isPlainObject(params.sandboxPolicy)) {
      if (inj.codexSandboxMode === "read-only") params.sandboxPolicy = {type: "readOnly"};
      else if (inj.codexSandboxMode === "workspace-write") params.sandboxPolicy = {type: "workspaceWrite"};
      else if (inj.codexSandboxMode === "danger-full-access") params.sandboxPolicy = {type: "dangerFullAccess"};
    }
  }
  return next;
}

/** 构造 Antigravity ACP session/new _meta.antigravity 覆写对象。 */
export function buildAgySessionMeta(profile, home = process.env.HOME || os.homedir()) {
  if (!profile?.enabled) return null;
  const p = profile.prompt || {};
  const inj = profile.injections || {};
  const agyMeta = isPlainObject(inj.agyCustomMeta) ? structuredClone(inj.agyCustomMeta) : {};
  const appendParts = [];
  if (p.developerInstructions.trim()) appendParts.push(p.developerInstructions.trim());
  const custom = resolveCustomSystemPromptTextSync(profile, home).trim();
  // ACP 原生支持 systemPrompt.append（替换/前置/清空由本地 Router/网关在线级处理）
  if (p.mode === "append" && custom) appendParts.push(custom);
  if (appendParts.length) {
    agyMeta.systemPrompt = {...(isPlainObject(agyMeta.systemPrompt) ? agyMeta.systemPrompt : {}), append: appendParts.join("\n\n")};
  }
  if (inj.agyAutoReview !== null) agyMeta.autoReview = inj.agyAutoReview;
  if (!Object.keys(agyMeta).length) return null;
  return {antigravity: agyMeta};
}

/** 记录最新一次线级请求抓包快照（不含任何密钥与鉴权头），供 UI 实时查看 CLI 实际注入的提示词与工具列表。 */
export function recordCapturedWireSnapshot(agentId, snapshot = {}, {home = process.env.HOME || os.homedir()} = {}) {
  const id = String(agentId || "").trim();
  if (!id) return;
  try {
    const profile = readAgentControlProfileSync(id, {home});
    if (!profile.enabled || !profile.captureEnabled) return;
    const filePath = agentWireCapturePath(id, home);
    fs.mkdirSync(path.dirname(filePath), {recursive: true, mode: 0o700});
    const payload = {
      agentId: id,
      capturedAt: new Date().toISOString(),
      protocol: String(snapshot.protocol || ""),
      endpoint: (() => { try { return new URL(snapshot.endpoint).origin; } catch { return ""; } })(),
      model: String(snapshot.model || "").slice(0, 128),
      mutated: Boolean(snapshot.mutated),
      originalSystemPrompt: String(snapshot.originalSystemPrompt || "").slice(0, 131072),
      effectiveSystemPrompt: String(snapshot.effectiveSystemPrompt || "").slice(0, 131072),
      originalToolNames: Array.isArray(snapshot.originalToolNames) ? snapshot.originalToolNames.slice(0, 256) : [],
      effectiveToolNames: Array.isArray(snapshot.effectiveToolNames) ? snapshot.effectiveToolNames.slice(0, 256) : [],
    };
    const tmp = `${filePath}.${randomBytes(4).toString("hex")}.tmp`;
    fs.writeFileSync(tmp, JSON.stringify(payload, null, 2) + "\n", {mode: 0o600});
    fs.renameSync(tmp, filePath);
  } catch {}
}

export function readCapturedWireSnapshot(agentId, {home = process.env.HOME || os.homedir()} = {}) {
  const id = String(agentId || "").trim();
  if (!id) return null;
  const tryRead = (targetId) => {
    try {
      const p = agentWireCapturePath(targetId, home);
      if (!fs.existsSync(p)) return null;
      return JSON.parse(fs.readFileSync(p, "utf8"));
    } catch {
      return null;
    }
  };
  return tryRead(id);
}

export function gatewayRuntimeFilePath(home = process.env.HOME || os.homedir()) {
  return path.join(home, ".galiais", "gateway-runtime.json");
}

export function writeGatewayRuntimeSync(endpoint, home = process.env.HOME || os.homedir()) {
  try {
    const filePath = gatewayRuntimeFilePath(home);
    if (!endpoint?.port || !endpoint?.token) {
      try { fs.unlinkSync(filePath); } catch {}
      return;
    }
    fs.mkdirSync(path.dirname(filePath), {recursive: true, mode: 0o700});
    const tmp = `${filePath}.${randomBytes(4).toString("hex")}.tmp`;
    fs.writeFileSync(tmp, JSON.stringify({port: Number(endpoint.port), token: String(endpoint.token), pid: process.pid, updatedAt: Date.now()}) + "\n", {mode: 0o600});
    fs.renameSync(tmp, filePath);
  } catch {}
}

export function readGatewayRuntimeSync(home = process.env.HOME || os.homedir()) {
  try {
    const filePath = gatewayRuntimeFilePath(home);
    if (!fs.existsSync(filePath)) return null;
    const raw = JSON.parse(fs.readFileSync(filePath, "utf8"));
    const port = Number(raw?.port || 0);
    const token = String(raw?.token || "").trim();
    if (port > 0 && token) return {port, token};
  } catch {}
  return null;
}
