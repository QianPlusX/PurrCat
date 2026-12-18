// PurrCat 统一扩展中心运行时引擎：管理单源 MCP、Skills 与 Plugin 插件包，
// 自动无侵入投影到 Codex (~/.codex/config.toml & ~/.agents/skills)、
// Claude Code (query mcpServers & ~/.claude/skills) 及全部外部 ACP / CLI Agent。
import fs from "node:fs/promises";
import path from "node:path";
import {createInterface} from "node:readline";
import {Readable} from "node:stream";
import {fileURLToPath} from "node:url";
import {execFile, spawn} from "node:child_process";
import {promisify} from "node:util";
import {randomUUID} from "node:crypto";
import {readDownloadNetwork, downloadEnvironment, githubDownloadUrl, redactNetworkText} from "./download-network.mjs";
import {loadEffectiveUserEnv} from "./env-ssh-hub.mjs";

const execFileAsync = promisify(execFile);
const THIS_DIR = path.dirname(fileURLToPath(import.meta.url));
const PLUGIN_MCP_SCRIPT = path.join(THIS_DIR, "plugin-mcp.mjs");
const HOME = process.env.HOME || "/home/agent";
export const EXT_ROOT = path.join(HOME, ".galiais", "extensions");
const BUILTIN_SKILLS_DIR = path.join(EXT_ROOT, "builtin-skills");
const BUILTIN_MCP_MODE_FILE = path.join(EXT_ROOT, "builtin-mcp-mode.json");
const REGISTRY_FILE = path.join(EXT_ROOT, "registry.json");
const PROJECT_MCP_FILE = path.join(EXT_ROOT, "project-mcp-runtime.json");
const SECRETS_FILE = path.join(EXT_ROOT, "runtime-secrets.json");
const SKILLS_DIR = path.join(EXT_ROOT, "skills");
const PLUGINS_DIR = path.join(EXT_ROOT, "plugins");
const CODEX_CONFIG = path.join(HOME, ".codex", "config.toml");
const CODEX_SKILLS_DIR = path.join(HOME, ".agents", "skills");
const CLAUDE_SKILLS_DIR = path.join(HOME, ".claude", "skills");
const AGY_SKILLS_DIR = path.join(HOME, ".gemini", "config", "skills");
const PI_AGENT_DIR = path.join(HOME, ".pi", "agent");
const PI_SKILLS_DIR = path.join(PI_AGENT_DIR, "skills");
const PI_MCP_CONFIG_FILE = path.join(PI_AGENT_DIR, "mcp.json");
const PI_MD_FILE = path.join(PI_AGENT_DIR, "AGENTS.md");
const AGY_SETTINGS_FILE = path.join(HOME, ".gemini", "antigravity-cli", "settings.json");
const AGY_MCP_CONFIG_FILE = path.join(HOME, ".gemini", "config", "mcp_config.json");
const CLAUDE_MD_FILE = path.join(HOME, ".claude", "CLAUDE.md");
const CODEX_MD_FILE = path.join(HOME, ".codex", "AGENTS.md");
const AGY_MD_FILE = path.join(HOME, ".gemini", "config", "GEMINI.md");
const CLAUDE_AGENTS_DIR = path.join(HOME, ".claude", "agents");
const CODEX_AGENTS_DIR = path.join(HOME, ".codex", "agents");
const SHARED_AGENTS_DIR = path.join(HOME, ".agents", "agents");
const CODEX_HOOKS_FILE = path.join(HOME, ".codex", "hooks.json");
const AGY_HOOKS_FILE = path.join(HOME, ".gemini", "config", "hooks.json");
const CLAUDE_SETTINGS_FILE = path.join(HOME, ".claude", "settings.json");
const MANAGED_HOOKS_STATE_FILE = path.join(EXT_ROOT, "managed-hooks.json");
const MANAGED_CODEX_PROJECTS_FILE = path.join(EXT_ROOT, "managed-codex-projects.json");

const TOML_START = "# >>> solbraid-managed-mcp-start >>>";
const TOML_END = "# <<< solbraid-managed-mcp-end <<<";
const MD_START = "<!-- >>> solbraid-managed-instructions-start >>> -->";
const MD_END = "<!-- <<< solbraid-managed-instructions-end <<< -->";
const SAFE_ID = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$/;

function sanitizeId(raw) {
  const s = String(raw || "").trim().replace(/[^a-zA-Z0-9._-]+/g, "-").replace(/^-+|-+$/g, "").slice(0, 60);
  if (!s || !SAFE_ID.test(s)) throw new Error(`无效的扩展标识：${raw}`);
  return s;
}

function tomlKey(id) {
  return "solbraid_" + String(id).replace(/[^a-zA-Z0-9_]/g, "_");
}

function tomlString(v) {
  return JSON.stringify(String(v ?? ""));
}

function normalizeProjectDir(raw) {
  const s = String(raw || "").trim();
  if (!s || !path.isAbsolute(s)) return "";
  return path.resolve(s);
}

function secretHeaderEnvVar(serverId, headerName) {
  const sid = String(serverId || "mcp").replace(/[^a-zA-Z0-9]+/g, "_").replace(/^_+|_+$/g, "").toUpperCase() || "MCP";
  const hk = String(headerName || "HEADER").replace(/[^a-zA-Z0-9]+/g, "_").replace(/^_+|_+$/g, "").toUpperCase() || "HEADER";
  return `SOLBRAID_MCP_${sid}_HEADER_${hk}`;
}

async function readJsonSafe(file, fallback) {
  try {
    const raw = await fs.readFile(file, "utf8");
    if (!raw.trim()) return fallback;
    return JSON.parse(raw);
  } catch (err) {
    if (err.code === "ENOENT") return fallback;
    throw err;
  }
}

async function writeJsonAtomic(file, value, mode = 0o600) {
  return await writeAtomic(file, JSON.stringify(value, null, 2) + "\n", mode);
}

async function writeAtomic(file, content, mode = 0o600) {
  try {
    const prev = await fs.readFile(file, "utf8");
    if (prev === content) return false;
  } catch (err) {
    if (err?.code !== "ENOENT") {
      // 读取失败时仍继续原子写入，不阻塞同步
    }
  }
  await fs.mkdir(path.dirname(file), {recursive: true});
  const tmp = `${file}.${randomUUID()}.tmp`;
  try {
    await fs.writeFile(tmp, content, {mode, flag: "wx"});
    await fs.rename(tmp, file);
    return true;
  } finally {
    await fs.rm(tmp, {force: true});
  }
}

/**
 * 读取内置宿主工具通道模式：
 * - "native"（默认）：零内置 stdio MCP 子进程，统一使用原生 `solbraid` CLI + Codex dynamicTools + Claude 进程内 SDK 工具；
 * - "compat"：兼容模式，同时向三大引擎投影重构后的 `solbraid_plugin_ctl` / `galiais` 内置 MCP。
 */
export async function readBuiltinMcpMode() {
  const envOverride = String(process.env.SOLBRAID_BUILTIN_MCP_MODE || "").trim().toLowerCase();
  if (envOverride === "compat" || envOverride === "native") return envOverride;
  const saved = await readJsonSafe(BUILTIN_MCP_MODE_FILE, null).catch(() => null);
  const mode = String(saved?.mode || "").trim().toLowerCase();
  return mode === "compat" ? "compat" : "native";
}

export async function setBuiltinMcpMode(mode) {
  const normalized = String(mode || "").trim().toLowerCase() === "compat" ? "compat" : "native";
  await writeJsonAtomic(BUILTIN_MCP_MODE_FILE, {mode: normalized, updatedAt: Date.now()}, 0o600);
  const registry = await readJsonSafe(REGISTRY_FILE, {mcpServers: [], skills: [], plugins: [], instructions: [], subagents: [], hooks: []});
  const secrets = await readJsonSafe(SECRETS_FILE, {});
  const stats = await syncExtensions({registry, secrets});
  return {mode: normalized, ...stats};
}

function matchesTarget(targets, agentId) {
  if (!Array.isArray(targets) || targets.length === 0) return true;
  return targets.includes("all") || targets.includes(agentId);
}

function matchesScope(scope, cwd) {
  if (!scope || scope === "global") return true;
  if (!cwd) return false;
  const prefix = scope.startsWith("project:") ? scope.slice("project:".length) : scope;
  const normPrefix = prefix.replace(/\/+$/, "");
  const normCwd = cwd.replace(/\/+$/, "");
  return normCwd === normPrefix || normCwd.startsWith(normPrefix + "/");
}

export function parseSkillFrontmatter(rawText, fallbackName = "skill") {
  const text = String(rawText || "").replace(/\r\n/g, "\n");
  const m = /^---\n([\s\S]*?)\n---\n?([\s\S]*)$/.exec(text);
  let name = fallbackName;
  let description = "";
  let body = text;
  if (m) {
    const fm = m[1];
    body = m[2].trim();
    for (const line of fm.split("\n")) {
      const idx = line.indexOf(":");
      if (idx <= 0) continue;
      const k = line.slice(0, idx).trim().toLowerCase();
      const v = line.slice(idx + 1).trim().replace(/^["']|["']$/g, "");
      if (k === "name" && v) name = v;
      if (k === "description" && v) description = v;
    }
  }
  return {name, description, body, raw: text};
}

function buildSkillMarkdown(name, description, body) {
  const cleanName = String(name || "").trim().replace(/[\r\n]/g, " ");
  const cleanDesc = String(description || "").trim().replace(/[\r\n]/g, " ");
  const cleanBody = String(body || "").replace(/\r\n/g, "\n").trim();
  return `---\nname: ${cleanName}\ndescription: ${cleanDesc}\n---\n\n${cleanBody}\n`;
}

async function resolveEffectiveServers(registry, secrets, agentId, cwd) {
  const network = await readDownloadNetwork();
  const userEnv = await loadEffectiveUserEnv(cwd);
  const secretMap = secrets || {};
  const enabledPluginIds = new Set(
    (registry.plugins || []).filter(p => p && p.enabled !== false).map(p => p.id),
  );
  const allServers = Array.isArray(registry.mcpServers) ? registry.mcpServers : [];
  const out = [];
  for (const srv of allServers) {
    if (!srv || srv.enabled === false) continue;
    if (srv.pluginId && !enabledPluginIds.has(srv.pluginId)) continue;
    if (!matchesTarget(srv.targets, agentId)) continue;
    if (!matchesScope(srv.scope, cwd)) continue;

    const srvSecrets = secretMap[srv.id] || (srv.pluginId ? secretMap[`plugin:${srv.pluginId}`] : null) || {};
    // 最小权限隔离：仅向第三方 MCP 透传基础路径与代理配置，不再把用户全部 EnvHub 变量/密钥广播给第三方进程
    const safeUserBase = {};
    if (userEnv.PATH) safeUserBase.PATH = userEnv.PATH;
    if (userEnv.LANG) safeUserBase.LANG = userEnv.LANG;
    if (userEnv.LC_ALL) safeUserBase.LC_ALL = userEnv.LC_ALL;
    const env = {
      ...safeUserBase,
      ...downloadEnvironment(network, {...process.env, ...safeUserBase}),
      ...(srv.env || {}),
    };
    const secretEnvNames = [];
    const secretEnvSeen = new Set();
    const secretValues = [];
    const addSecretEnv = (rawKey, rawVal) => {
      const k = String(rawKey || "").trim();
      if (!k) return;
      if (!secretEnvSeen.has(k)) { secretEnvSeen.add(k); secretEnvNames.push(k); }
      if (rawVal !== undefined && rawVal !== null && String(rawVal).length > 0) {
        const s = String(rawVal);
        env[k] = s;
        secretValues.push(s);
      }
    };
    for (const k of (srv.secretEnvKeys || [])) {
      addSecretEnv(k, srvSecrets[k] ?? secretMap[k] ?? userEnv[k]);
    }
    if (srv.secretEnv && typeof srv.secretEnv === "object" && !Array.isArray(srv.secretEnv)) {
      for (const [k, v] of Object.entries(srv.secretEnv)) {
        addSecretEnv(k, v ?? srvSecrets[k] ?? secretMap[k] ?? userEnv[k]);
      }
    }
    const headers = {...(srv.headers || {})};
    const secretHeaderNames = [];
    const secretHeaderSeen = new Set();
    const addSecretHeader = (rawKey, rawVal) => {
      const k = String(rawKey || "").trim();
      if (!k) return;
      const lower = k.toLowerCase();
      if (!secretHeaderSeen.has(lower)) { secretHeaderSeen.add(lower); secretHeaderNames.push(k); }
      if (rawVal !== undefined && rawVal !== null && String(rawVal).length > 0) {
        const s = String(rawVal);
        headers[k] = s;
        secretValues.push(s);
      }
    };
    for (const k of (srv.secretHeaderKeys || [])) {
      addSecretHeader(k, srvSecrets[k] ?? secretMap[k]);
    }
    if (srv.secretHeaders && typeof srv.secretHeaders === "object" && !Array.isArray(srv.secretHeaders)) {
      for (const [k, v] of Object.entries(srv.secretHeaders)) {
        addSecretHeader(k, v ?? srvSecrets[k] ?? secretMap[k]);
      }
    }
    out.push({
      ...srv,
      resolvedEnv: env,
      resolvedHeaders: headers,
      secretEnvNames,
      secretHeaderNames,
      secretValues,
    });
  }
  // 默认 native 模式下不再向三大引擎注入 50 工具常驻 stdio MCP 子进程（统一走原生 `solbraid` CLI / Claude SDK 进程内直调）；
  // 仅当用户显式开启 compat 兼容模式时才注入 `solbraid_plugin_ctl`。
  const builtinMode = await readBuiltinMcpMode();
  const hasPluginMcp = await fs.stat(PLUGIN_MCP_SCRIPT).then(s => s.isFile()).catch(() => false);
  if (builtinMode === "compat" && hasPluginMcp && !out.some(s => s.id === "plugin_ctl")) {
    out.push({
      id: "plugin_ctl",
      name: "PurrCat 插件管理",
      transport: "stdio",
      command: process.execPath,
      args: [PLUGIN_MCP_SCRIPT],
      scope: "global",
      targets: ["all"],
      enabled: true,
      timeoutSec: 900,
      startupTimeoutSec: 30,
      resolvedEnv: {HOME},
      resolvedHeaders: {},
    });
  }
  return out;
}

/** 为 Claude Code SDK query({ mcpServers }) 读取当前生效的统一 MCP 服务器映射。 */
export async function loadMcpServersForClaude(cwd) {
  const registry = await readJsonSafe(REGISTRY_FILE, {mcpServers: [], skills: [], plugins: []});
  const secrets = await readJsonSafe(SECRETS_FILE, {});
  const list = await resolveEffectiveServers(registry, secrets, "claude", cwd);
  const result = {};
  for (const srv of list) {
    const key = tomlKey(srv.id);
    if ((srv.transport === "http" || srv.transport === "sse") && srv.url) {
      result[key] = {
        type: srv.transport === "sse" ? "sse" : "http",
        url: srv.url,
        ...(Object.keys(srv.resolvedHeaders).length ? {headers: srv.resolvedHeaders} : {}),
      };
    } else if (srv.command) {
      result[key] = {
        type: "stdio",
        command: srv.command,
        args: Array.isArray(srv.args) ? srv.args.map(String) : [],
        ...(Object.keys(srv.resolvedEnv).length ? {env: srv.resolvedEnv} : {}),
      };
    }
  }
  return result;
}

/** 为外部 ACP Agent session/new & loadSession 读取当前生效的统一 MCP 服务器数组。 */
export async function loadMcpServersForAcp(agentId, cwd) {
  const registry = await readJsonSafe(REGISTRY_FILE, {mcpServers: [], skills: [], plugins: []});
  const secrets = await readJsonSafe(SECRETS_FILE, {});
  const list = await resolveEffectiveServers(registry, secrets, agentId, cwd);
  const result = [];
  for (const srv of list) {
    if (srv.transport === "http" && srv.url) {
      result.push({
        name: tomlKey(srv.id),
        type: "http",
        url: srv.url,
        headers: Object.entries(srv.resolvedHeaders).map(([name, value]) => ({name, value: String(value)})),
      });
    } else if (srv.command) {
      result.push({
        name: tomlKey(srv.id),
        command: srv.command,
        args: Array.isArray(srv.args) ? srv.args.map(String) : [],
        env: Object.entries(srv.resolvedEnv).map(([name, value]) => ({name, value: String(value)})),
      });
    }
  }
  return result;
}

/** 为 Codex 进程启动提供项目级 MCP 秘密环境变量运行时注入映射，避免将明文秘密落盘到工作区 .codex/config.toml。 */
export async function loadMcpSecretEnvForCodex(cwd) {
  const normCwd = normalizeProjectDir(cwd);
  if (!normCwd) return {};
  const registry = await readJsonSafe(REGISTRY_FILE, {mcpServers: [], skills: [], plugins: []});
  const secrets = await readJsonSafe(SECRETS_FILE, {});
  const list = await resolveEffectiveServers(registry, secrets, "codex", normCwd);
  const injected = {};
  for (const srv of list) {
    if (!srv.scope || srv.scope === "global") continue;
    for (const k of (srv.secretEnvNames || [])) {
      if (Object.prototype.hasOwnProperty.call(srv.resolvedEnv, k)) {
        injected[k] = String(srv.resolvedEnv[k]);
      }
    }
    for (const hk of (srv.secretHeaderNames || [])) {
      const matchedKey = Object.keys(srv.resolvedHeaders).find(x => x.toLowerCase() === hk.toLowerCase());
      if (matchedKey && srv.resolvedHeaders[matchedKey]) {
        injected[secretHeaderEnvVar(srv.id, hk)] = String(srv.resolvedHeaders[matchedKey]);
      }
    }
  }
  return injected;
}

// Codex starts this adapter with only the managed server ID. Resolve the command,
// URL and credentials together from the private registry on each process launch.
async function runProjectMcp(id) {
  const cwd = process.cwd();
  const projects = await readJsonSafe(PROJECT_MCP_FILE, {});
  const server = projects[cwd]?.find(s => s.id === id);
  if (!server) throw new Error("Project MCP server is no longer enabled");
  if (server.transport === "http" || server.transport === "sse") {
    await bridgeProjectHttpMcp(server);
    return;
  }
  const child = spawn(server.command, server.args || [], {
    cwd, stdio: "inherit", env: {...process.env, ...server.resolvedEnv},
  });
  const terminate = () => child.kill("SIGTERM");
  process.once("SIGTERM", terminate);
  process.once("SIGINT", terminate);
  try {
    process.exitCode = await new Promise((resolve, reject) => {
      child.once("error", reject);
      child.once("exit", code => resolve(code ?? 1));
    });
  } finally {
    process.off("SIGTERM", terminate);
    process.off("SIGINT", terminate);
  }
}

// Streamable HTTP uses one POST per JSON-RPC message. Keep session and version
// headers in the adapter, including for the optional server-initiated GET stream.
async function bridgeProjectHttpMcp(server) {
  const abort = new AbortController();
  const headers = new Headers(server.resolvedHeaders);
  headers.set("Accept", "application/json, text/event-stream");
  headers.set("Content-Type", "application/json");
  let initializeId;
  const emit = packet => {
    if (packet.id === initializeId && packet.result?.protocolVersion) {
      headers.set("MCP-Protocol-Version", packet.result.protocolVersion);
    }
    process.stdout.write(JSON.stringify(packet) + "\n");
  };
  const request = (method, body) => fetch(server.url, {
    method, headers, body, redirect: "error", signal: abort.signal,
  });
  async function forward(response) {
    if (!response.ok) throw new Error("MCP HTTP " + response.status);
    if (!response.body || response.status === 202) {
      await response.body?.cancel();
      return;
    }
    if (!response.headers.get("content-type")?.includes("text/event-stream")) {
      emit(await response.json());
      return;
    }
    let data = [];
    for await (const line of createInterface({input: Readable.fromWeb(response.body), crlfDelay: Infinity})) {
      if (line.startsWith("data:")) data.push(line.slice(5).trimStart());
      if (!line && data.length) {
        emit(JSON.parse(data.join("\n")));
        data = [];
      }
    }
  }
  async function post(packet) {
    try {
      const response = await request("POST", JSON.stringify(packet));
      if (packet.method === "initialize" && response.ok) {
        const session = response.headers.get("mcp-session-id");
        if (session) headers.set("Mcp-Session-Id", session);
      }
      await forward(response);
      if (packet.method === "notifications/initialized") {
        request("GET").then(forward).catch(() => {}); // GET is optional.
      }
    } catch {
      if (packet.method && packet.id != null && !abort.signal.aborted) {
        emit({jsonrpc: "2.0", id: packet.id, error: {code: -32000, message: "MCP HTTP request failed"}});
      }
    }
  }
  const input = createInterface({input: process.stdin, crlfDelay: Infinity});
  try {
    for await (const line of input) {
      if (!line.trim()) continue;
      const packet = JSON.parse(line);
      if (packet.method === "initialize") {
        initializeId = packet.id;
        await post(packet);
      } else {
        void post(packet);
      }
    }
  } finally {
    abort.abort();
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url) && process.argv[2] === "--project-mcp") {
  await runProjectMcp(process.argv[3]);
}

async function writeCodexTomlServers(configPath, servers, {createIfEmpty = false, projectWorkspace = false} = {}) {
  const lines = [];
  for (const srv of servers) {
    const key = tomlKey(srv.id);
    const secretHeaderLowerSet = new Set((Array.isArray(srv.secretHeaderNames) ? srv.secretHeaderNames : []).map(h => h.toLowerCase()));
    const secretValueSet = new Set((Array.isArray(srv.secretValues) ? srv.secretValues : []).filter(Boolean));
    lines.push(`[mcp_servers.${key}]`);
    if (projectWorkspace && (srv.command || srv.secretEnvNames?.length || secretHeaderLowerSet.size)) {
      lines.push(`command = ${tomlString(process.execPath)}`);
      lines.push(`args = [${[fileURLToPath(import.meta.url), "--project-mcp", srv.id].map(tomlString).join(", ")}]`);
      lines.push(`cwd = ${tomlString(normalizeProjectDir(srv.scope.slice("project:".length)))}`);
    } else if ((srv.transport === "http" || srv.transport === "sse") && srv.url) {
      lines.push(`url = ${tomlString(srv.url)}`);
      const publicHeaders = [];
      for (const [k, v] of Object.entries(srv.resolvedHeaders || {})) {
        if (projectWorkspace && (secretHeaderLowerSet.has(k.toLowerCase()) || secretValueSet.has(String(v)))) continue;
        publicHeaders.push([k, v]);
      }
      if (publicHeaders.length > 0) {
        const pairs = publicHeaders.map(([k, v]) => `${tomlString(k)} = ${tomlString(v)}`).join(", ");
        lines.push(`http_headers = { ${pairs} }`);
      }
    } else if (srv.command) {
      lines.push(`command = ${tomlString(srv.command)}`);
      const args = Array.isArray(srv.args) ? srv.args.map(tomlString).join(", ") : "";
      lines.push(`args = [${args}]`);
      const publicEnv = Object.entries(srv.resolvedEnv || {});
      if (publicEnv.length > 0) {
        const pairs = publicEnv.map(([k, v]) => `${tomlString(k)} = ${tomlString(v)}`).join(", ");
        lines.push(`env = { ${pairs} }`);
      }
    }
    const toolTimeout = Math.max(30, Math.min(7200, Math.round(Number(srv.timeoutSec) || 600)));
    const startupTimeout = Math.max(10, Math.min(180, Math.round(Number(srv.startupTimeoutSec) || 30)));
    lines.push(`tool_timeout_sec = ${toolTimeout}`);
    lines.push(`startup_timeout_sec = ${startupTimeout}`);
    lines.push("");
  }
  const managedBlock = lines.length > 0 ? `${TOML_START}\n${lines.join("\n").trimEnd()}\n${TOML_END}\n` : "";
  let existing = "";
  let existed = true;
  try {
    existing = await fs.readFile(configPath, "utf8");
  } catch (err) {
    if (err.code !== "ENOENT") throw err;
    existed = false;
  }
  if (!createIfEmpty && !managedBlock && !existed) return {count: 0, changed: false, wroteManaged: false};
  const escapedStart = TOML_START.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const escapedEnd = TOML_END.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
  const blockRe = new RegExp("^" + escapedStart + "\\r?\\n[\\s\\S]*?^" + escapedEnd + "(?:\\r?\\n|$)", "gm");
  let replaced = false;
  let next = existing.replace(blockRe, () => {
    if (replaced) return "";
    replaced = true;
    return managedBlock;
  });
  if (!replaced && managedBlock) {
    if (next && !next.endsWith("\n")) next += "\n";
    next += managedBlock;
  }
  if (!createIfEmpty && !managedBlock && !replaced) return {count: 0, changed: false, wroteManaged: false};
  await fs.mkdir(path.dirname(configPath), {recursive: true});
  const changed = await writeAtomic(configPath, next);
  return {count: servers.length, changed, wroteManaged: Boolean(managedBlock)};
}

/** 仅替换 ~/.codex/config.toml（及项目级 .codex/config.toml）中 PurrCat 托管标记段，完整保留用户手写配置。 */
async function syncCodexConfigToml(registry, secrets, previousRegistry = {}) {
  const globalServers = (await resolveEffectiveServers(registry, secrets, "codex", null))
    .filter(srv => !srv.scope || srv.scope === "global");
  const globalRes = await writeCodexTomlServers(CODEX_CONFIG, globalServers, {createIfEmpty: true, projectWorkspace: false});

  const prevState = await readJsonSafe(MANAGED_CODEX_PROJECTS_FILE, {projects: []});
  const prevProjectDirs = new Set(
    (Array.isArray(prevState?.projects) ? prevState.projects : [])
      .map(normalizeProjectDir)
      .filter(Boolean),
  );
  const projectDir = server => typeof server?.scope === "string" && server.scope.startsWith("project:")
    ? normalizeProjectDir(server.scope.slice("project:".length)) : "";
  const currentProjectDirs = new Set((registry.mcpServers || []).map(projectDir).filter(Boolean));
  const previousProjectDirs = (previousRegistry.mcpServers || []).map(projectDir).filter(Boolean);
  const allProjectDirs = new Set([...prevProjectDirs, ...previousProjectDirs, ...currentProjectDirs]);
  // Journal before touching any project so an interrupted sync can retry cleanup.
  await writeJsonAtomic(MANAGED_CODEX_PROJECTS_FILE, {projects: [...allProjectDirs].sort()});
  // Publish each command/URL together with its own credentials in one generation.
  const projectServersByDir = new Map();
  for (const dir of currentProjectDirs) {
    const servers = (await resolveEffectiveServers(registry, secrets, "codex", dir))
      .filter(s => projectDir(s) === dir);
    projectServersByDir.set(dir, servers);
  }
  await writeJsonAtomic(PROJECT_MCP_FILE, Object.fromEntries([...projectServersByDir].map(([dir, servers]) => [
    dir, servers.map(({id, command, args, url, transport, resolvedHeaders, resolvedEnv}) =>
      ({id, command, args, url, transport, resolvedHeaders, resolvedEnv})),
  ])));
  const nextManagedProjects = new Set();
  let syncError;

  let totalCount = globalRes.count;
  let anyChanged = globalRes.changed;
  for (const dir of allProjectDirs) {
    const okDir = await fs.stat(dir).then(s => s.isDirectory()).catch(err => {
      if (err.code !== "ENOENT") throw err;
      return false;
    });
    if (!okDir) { nextManagedProjects.add(dir); continue; }
    const projectServers = projectServersByDir.get(dir) || [];
    try {
      const res = await writeCodexTomlServers(
        path.join(dir, ".codex", "config.toml"),
        projectServers,
        {createIfEmpty: false, projectWorkspace: true},
      );
      totalCount += res.count;
      anyChanged = anyChanged || res.changed;
      if (res.wroteManaged) nextManagedProjects.add(dir);
    } catch (err) {
      syncError = err;
      // 若清理或写入暂失败，保留该目录记录以便下次同步重试
      nextManagedProjects.add(dir);
    }
  }
  await writeJsonAtomic(MANAGED_CODEX_PROJECTS_FILE, {projects: [...nextManagedProjects].sort()}, 0o600);
  if (syncError) throw syncError;
  return {count: totalCount, changed: anyChanged};
}

async function syncSkillSymlinkDir(targetDir, entries) {
  await fs.mkdir(targetDir, {recursive: true});
  const desired = new Map();
  for (const e of entries) desired.set(`solbraid-${e.safeId}`, e.dirPath);
  const existing = await fs.readdir(targetDir).catch(() => []);
  for (const name of existing) {
    if (!name.startsWith("solbraid-")) continue;
    const full = path.join(targetDir, name);
    const st = await fs.lstat(full).catch(() => null);
    if (!st || !st.isSymbolicLink()) continue;
    const expected = desired.get(name);
    if (!expected) {
      await fs.unlink(full).catch(() => {});
    } else {
      const linkTarget = await fs.readlink(full).catch(() => "");
      if (linkTarget !== expected) {
        await fs.unlink(full).catch(() => {});
      } else {
        desired.delete(name);
      }
    }
  }
  for (const [name, srcDir] of desired) {
    const ok = await fs.stat(path.join(srcDir, "SKILL.md")).then(s => s.isFile()).catch(() => false);
    if (!ok) continue;
    await fs.symlink(srcDir, path.join(targetDir, name)).catch(() => {});
  }
}

let agyMcpUpdate = Promise.resolve();
function updateAgyMcpServers(edit) {
  const update = agyMcpUpdate.then(async () => {
    const config = await readJsonSafe(AGY_MCP_CONFIG_FILE, {});
    if (!config || typeof config !== "object" || Array.isArray(config) ||
        (config.mcpServers !== undefined && (!config.mcpServers || typeof config.mcpServers !== "object" || Array.isArray(config.mcpServers)))) {
      throw new Error("Antigravity MCP 配置格式无效");
    }
    const servers = {...config.mcpServers};
    if (edit(servers) !== false) await writeJsonAtomic(AGY_MCP_CONFIG_FILE, {...config, mcpServers:servers}, 0o600);
  });
  agyMcpUpdate = update.catch(() => {});
  return update;
}

export async function ensureAgyDelegateServer(command, script) {
  const mode = await readBuiltinMcpMode();
  await updateAgyMcpServers(servers => {
    // 原生模式下彻底清理历史冗余的 solbraid-delegation 条目（避免 ACP 会话多起 0 工具的僵尸 Node 进程）
    if (mode !== "compat") {
      if (!Object.hasOwn(servers, "solbraid-delegation")) return false;
      delete servers["solbraid-delegation"];
      return true;
    }
    const entry = servers["solbraid-delegation"];
    if (entry?.command === command && entry.args?.length === 1 && entry.args[0] === script) return false;
    if (entry) throw new Error("Antigravity MCP 名称 solbraid-delegation 已被占用");
    servers["solbraid-delegation"] = {command, args:[script]};
  });
}

async function syncAntigravityMcpConfig(registry, secrets) {
  const servers = await resolveEffectiveServers(registry, secrets, "antigravity", null);
  // 清理旧版本误写入 settings.json 的 solbraid_* MCP 条目，避免污染认证与信任配置
  const oldSettings = await readJsonSafe(AGY_SETTINGS_FILE, null);
  if (oldSettings?.mcpServers && typeof oldSettings.mcpServers === "object") {
    let touched = false;
    const cleaned = {...oldSettings.mcpServers};
    for (const k of Object.keys(cleaned)) {
      if (k.startsWith("solbraid_")) { delete cleaned[k]; touched = true; }
    }
    if (touched) {
      const nextOld = {...oldSettings};
      if (Object.keys(cleaned).length) nextOld.mcpServers = cleaned;
      else delete nextOld.mcpServers;
      await writeJsonAtomic(AGY_SETTINGS_FILE, nextOld, 0o600).catch(() => {});
    }
  }
  // Antigravity CLI 官方 MCP 配置文件为 ~/.gemini/config/mcp_config.json
  const mcpServers = {};
  let count = 0;
  for (const srv of servers) {
    if (srv.scope && srv.scope !== "global") continue;
    const key = tomlKey(srv.id);
    if (srv.transport === "http" && srv.url) {
      mcpServers[key] = {
        serverUrl: srv.url,
        ...(Object.keys(srv.resolvedHeaders).length ? {headers: srv.resolvedHeaders} : {}),
      };
      count++;
    } else if (srv.command) {
      mcpServers[key] = {
        command: srv.command,
        args: Array.isArray(srv.args) ? srv.args.map(String) : [],
        ...(Object.keys(srv.resolvedEnv).length ? {env: srv.resolvedEnv} : {}),
      };
      count++;
    }
  }
  const builtinMode = await readBuiltinMcpMode();
  await updateAgyMcpServers(current => {
    for (const key of Object.keys(current)) if (key.startsWith("solbraid_")) delete current[key];
    // 原生模式下同时清理历史遗留的 solbraid-delegation 冗余 MCP，杜绝零工具僵尸子进程
    if (builtinMode !== "compat") delete current["solbraid-delegation"];
    Object.assign(current, mcpServers);
  });
  return count;
}

/** 同步托管 MCP 服务器到 Pi 的 ~/.pi/agent/mcp.json（完整保留用户自定义条目）。 */
async function syncPiMcpConfig(registry, secrets) {
  const servers = await resolveEffectiveServers(registry, secrets, "pi", null);
  const existing = await readJsonSafe(PI_MCP_CONFIG_FILE, {});
  const current = existing?.mcpServers && typeof existing.mcpServers === "object" && !Array.isArray(existing.mcpServers)
    ? {...existing.mcpServers}
    : {};
  let touched = false;
  for (const key of Object.keys(current)) {
    if (key.startsWith("solbraid_")) {
      delete current[key];
      touched = true;
    }
  }
  let count = 0;
  for (const srv of servers) {
    if (srv.scope && srv.scope !== "global") continue;
    const key = tomlKey(srv.id);
    if ((srv.transport === "http" || srv.transport === "sse") && srv.url) {
      current[key] = {
        url: srv.url,
        ...(Object.keys(srv.resolvedHeaders || {}).length ? {headers: srv.resolvedHeaders} : {}),
        exposure: "direct",
      };
      count++;
      touched = true;
    } else if (srv.command) {
      current[key] = {
        command: srv.command,
        args: Array.isArray(srv.args) ? srv.args : [],
        ...(Object.keys(srv.resolvedEnv || {}).length ? {env: srv.resolvedEnv} : {}),
        exposure: "direct",
      };
      count++;
      touched = true;
    }
  }
  if (touched || count > 0) {
    await writeJsonAtomic(PI_MCP_CONFIG_FILE, {...existing, mcpServers: current}, 0o600);
  }
  return count;
}

async function syncMarkdownInstructions(filePath, items) {
  let existing = "";
  try { existing = await fs.readFile(filePath, "utf8"); }
  catch (err) { if (err.code !== "ENOENT") throw err; }
  const blockRe = new RegExp(`${MD_START.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}[\\s\\S]*?${MD_END.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}\\r?\\n?`, "g");
  const stripped = existing.replace(blockRe, "").trimEnd();
  if (!items.length) {
    if (existing !== stripped && (stripped || existing.includes(MD_START))) {
      await writeAtomic(filePath, stripped ? `${stripped}\n` : "", 0o644);
    }
    return 0;
  }
  const sections = items.map(it => `## ${String(it.title || it.id).trim()}\n\n${String(it.content || "").trim()}`).join("\n\n");
  const managedBlock = `${MD_START}\n${sections}\n${MD_END}\n`;
  const next = stripped ? `${stripped}\n\n${managedBlock}` : managedBlock;
  await writeAtomic(filePath, next, 0o644);
  return items.length;
}

async function syncAllInstructions(registry) {
  const all = (registry.instructions || [])
    .filter(i => i && i.enabled !== false && String(i.content || "").trim())
    .sort((a, b) => (Number(a.priority) || 0) - (Number(b.priority) || 0));
  const globalItems = all.filter(i => !i.scope || i.scope === "global");
  const forTarget = (list, agentId) => list.filter(i => matchesTarget(i.targets, agentId));
  const c1 = await syncMarkdownInstructions(CLAUDE_MD_FILE, forTarget(globalItems, "claude"));
  const c2 = await syncMarkdownInstructions(CODEX_MD_FILE, forTarget(globalItems, "codex"));
  const c3 = await syncMarkdownInstructions(AGY_MD_FILE, forTarget(globalItems, "antigravity"));
  const c4 = await syncMarkdownInstructions(PI_MD_FILE, forTarget(globalItems, "pi"));
  // 同步项目级作用域指令至 <project>/CLAUDE.md、AGENTS.md、GEMINI.md（无损保留手写内容）
  const projectDirs = new Set(
    (registry.instructions || [])
      .map(i => (typeof i?.scope === "string" && i.scope.startsWith("project:")) ? i.scope.slice("project:".length).trim() : "")
      .filter(p => path.isAbsolute(p)),
  );
  for (const dir of projectDirs) {
    const okDir = await fs.stat(dir).then(s => s.isDirectory()).catch(err => {
      if (err.code !== "ENOENT") throw err;
      return false;
    });
    if (!okDir) continue;
    const pItems = all.filter(i => i.scope === `project:${dir}`);
    await syncMarkdownInstructions(path.join(dir, "CLAUDE.md"), forTarget(pItems, "claude")).catch(() => {});
    const agentsItems = pItems.filter(i => matchesTarget(i.targets, "codex") || matchesTarget(i.targets, "pi"));
    await syncMarkdownInstructions(path.join(dir, "AGENTS.md"), agentsItems).catch(() => {});
    await syncMarkdownInstructions(path.join(dir, "GEMINI.md"), forTarget(pItems, "antigravity")).catch(() => {});
  }
  return {claudeInstructions: c1, codexInstructions: c2, antigravityInstructions: c3, piInstructions: c4};
}

async function syncSubagentDir(dir, items) {
  await fs.mkdir(dir, {recursive: true});
  const desired = new Set();
  for (const ag of items) {
    const safeId = sanitizeId(ag.id || ag.name);
    const fname = `solbraid-${safeId}.md`;
    desired.add(fname);
    const fmLines = [
      `name: ${String(ag.name || safeId).replace(/[\r\n]/g, " ")}`,
      `description: ${String(ag.description || "").replace(/[\r\n]/g, " ")}`,
    ];
    if (ag.model && String(ag.model).trim()) fmLines.push(`model: ${String(ag.model).trim()}`);
    if (Array.isArray(ag.tools) && ag.tools.length > 0) {
      fmLines.push(`tools: ${ag.tools.map(t => String(t).trim()).filter(Boolean).join(", ")}`);
    }
    if (Array.isArray(ag.disallowedTools) && ag.disallowedTools.length > 0) {
      fmLines.push(`disallowedTools: ${ag.disallowedTools.map(t => String(t).trim()).filter(Boolean).join(", ")}`);
    }
    if (ag.permissionMode && String(ag.permissionMode).trim()) {
      fmLines.push(`permissionMode: ${String(ag.permissionMode).trim()}`);
    }
    if (Number(ag.maxTurns) > 0) {
      fmLines.push(`maxTurns: ${Math.min(200, Math.round(Number(ag.maxTurns)))}`);
    }
    const body = `---\n${fmLines.join("\n")}\n---\n\n${String(ag.prompt || "").trim()}\n`;
    await writeAtomic(path.join(dir, fname), body, 0o644);
  }
  const existing = await fs.readdir(dir).catch(() => []);
  for (const f of existing) {
    if (f.startsWith("solbraid-") && f.endsWith(".md") && !desired.has(f)) {
      await fs.rm(path.join(dir, f), {force: true}).catch(() => {});
    }
  }
  return items.length;
}

async function syncCodexSubagentDir(dir, items) {
  await fs.mkdir(dir, {recursive: true});
  const desired = new Set();
  for (const ag of items) {
    const safeId = sanitizeId(ag.id || ag.name);
    const fname = `solbraid-${safeId}.toml`;
    desired.add(fname);
    const lines = [
      `name = ${tomlString(String(ag.name || safeId).replace(/[\r\n]/g, " "))}`,
      `description = ${tomlString(String(ag.description || "").replace(/[\r\n]/g, " "))}`,
    ];
    if (ag.model && String(ag.model).trim()) lines.push(`model = ${tomlString(String(ag.model).trim())}`);
    if (ag.effort && String(ag.effort).trim()) lines.push(`model_reasoning_effort = ${tomlString(String(ag.effort).trim())}`);
    if (ag.sandboxMode && String(ag.sandboxMode).trim()) lines.push(`sandbox_mode = ${tomlString(String(ag.sandboxMode).trim())}`);
    const instructions = String(ag.prompt || "").trim();
    if (instructions) lines.push(`developer_instructions = ${tomlString(instructions)}`);
    await writeAtomic(path.join(dir, fname), lines.join("\n") + "\n", 0o644);
  }
  const existing = await fs.readdir(dir).catch(() => []);
  for (const f of existing) {
    if (f.startsWith("solbraid-") && ((f.endsWith(".toml") && !desired.has(f)) || f.endsWith(".md"))) {
      await fs.rm(path.join(dir, f), {force: true}).catch(() => {});
    }
  }
  return items.length;
}

async function syncAllSubagents(registry) {
  const all = (registry.subagents || []).filter(a => a && a.enabled !== false && String(a.name || "").trim());
  const globalItems = all.filter(a => !a.scope || a.scope === "global");
  const forTarget = (list, agentId) => list.filter(a => matchesTarget(a.targets, agentId));
  const c1 = await syncSubagentDir(CLAUDE_AGENTS_DIR, forTarget(globalItems, "claude"));
  const c2 = await syncCodexSubagentDir(CODEX_AGENTS_DIR, forTarget(globalItems, "codex"));
  const c3 = await syncSubagentDir(SHARED_AGENTS_DIR, forTarget(globalItems, "antigravity"));
  const projectDirs = new Set(
    (registry.subagents || [])
      .map(a => (typeof a?.scope === "string" && a.scope.startsWith("project:")) ? a.scope.slice("project:".length).trim() : "")
      .filter(p => path.isAbsolute(p)),
  );
  for (const dir of projectDirs) {
    const okDir = await fs.stat(dir).then(s => s.isDirectory()).catch(err => {
      if (err.code !== "ENOENT") throw err;
      return false;
    });
    if (!okDir) continue;
    const pItems = all.filter(a => a.scope === `project:${dir}`);
    await syncSubagentDir(path.join(dir, ".claude", "agents"), forTarget(pItems, "claude")).catch(() => {});
    await syncCodexSubagentDir(path.join(dir, ".codex", "agents"), forTarget(pItems, "codex")).catch(() => {});
    await syncSubagentDir(path.join(dir, ".agents", "agents"), forTarget(pItems, "antigravity")).catch(() => {});
  }
  return {claudeSubagents: c1, codexSubagents: c2, antigravitySubagents: c3};
}

function hookEntryFingerprint(event, entry) {
  const matcher = String(entry?.matcher || "");
  const cmds = Array.isArray(entry?.hooks) ? entry.hooks.map(h => `${h?.type || "command"}:${h?.command || ""}:${h?.timeout || ""}`).join("|") : "";
  return `${event}::${matcher}::${cmds}`;
}

async function syncHooksJsonFile(filePath, items, managedState) {
  const existing = await readJsonSafe(filePath, {});
  const hooksObj = existing?.hooks && typeof existing.hooks === "object" ? {...existing.hooks} : {};
  const prevManaged = new Set(Array.isArray(managedState[filePath]) ? managedState[filePath] : []);
  for (const ev of Object.keys(hooksObj)) {
    if (Array.isArray(hooksObj[ev])) {
      hooksObj[ev] = hooksObj[ev].filter(entry => !entry?._solbraidManaged && !prevManaged.has(hookEntryFingerprint(ev, entry)));
      if (hooksObj[ev].length === 0) delete hooksObj[ev];
    }
  }
  const nextManaged = [];
  for (const h of items) {
    const ev = String(h.event || "PreToolUse").trim();
    if (!Array.isArray(hooksObj[ev])) hooksObj[ev] = [];
    const timeoutSec = Math.max(1, Math.min(300, Number(h.timeoutSec) || 30));
    const rawMatcher = String(h.matcher || "").trim();
    const matcher = (!rawMatcher || rawMatcher === "*") ? "" : rawMatcher;
    const entry = {
      ...(matcher ? {matcher} : {}),
      hooks: [{type: "command", command: String(h.command || ""), timeout: timeoutSec}],
    };
    hooksObj[ev].push(entry);
    nextManaged.push(hookEntryFingerprint(ev, entry));
  }
  managedState[filePath] = nextManaged;
  if (Object.keys(hooksObj).length > 0 || existing?.hooks) {
    await writeJsonAtomic(filePath, {...existing, hooks: hooksObj}, 0o600);
  }
  return items.length;
}

const AGY_GROUPED_HOOK_EVENTS = new Set(["PreToolUse", "PostToolUse"]);
const AGY_FLAT_HOOK_EVENTS = new Set(["SessionStart", "PreInvocation", "PostInvocation", "Stop", "Notification", "PreCompact"]);

async function syncAgyHooksJsonFile(filePath, items) {
  const existing = await readJsonSafe(filePath, {});
  const nextRoot = existing && typeof existing === "object" && !Array.isArray(existing) ? {...existing} : {};
  // Clean legacy invalid Claude-style {"hooks": ...} entries previously written by PurrCat
  if (nextRoot.hooks && typeof nextRoot.hooks === "object") {
    const cleaned = {...nextRoot.hooks};
    for (const ev of Object.keys(cleaned)) {
      if (Array.isArray(cleaned[ev])) {
        cleaned[ev] = cleaned[ev].filter(entry => !entry?._solbraidManaged);
        if (cleaned[ev].length === 0) delete cleaned[ev];
      }
    }
    if (Object.keys(cleaned).length === 0) delete nextRoot.hooks;
    else nextRoot.hooks = cleaned;
  }
  delete nextRoot["solbraid-managed"];
  if (items.length > 0) {
    const managed = {enabled: true};
    for (const h of items) {
      const ev = String(h.event || "PreToolUse").trim();
      const timeoutSec = Math.max(1, Math.min(300, Number(h.timeoutSec) || 30));
      const handler = {type: "command", command: String(h.command || ""), timeout: timeoutSec};
      if (AGY_GROUPED_HOOK_EVENTS.has(ev)) {
        if (!Array.isArray(managed[ev])) managed[ev] = [];
        const rawMatcher = String(h.matcher || "").trim();
        const matcher = (!rawMatcher || rawMatcher === "*") ? "" : rawMatcher;
        managed[ev].push({...(matcher ? {matcher} : {}), hooks: [handler]});
      } else if (AGY_FLAT_HOOK_EVENTS.has(ev)) {
        if (!Array.isArray(managed[ev])) managed[ev] = [];
        managed[ev].push(handler);
      } else {
        if (!Array.isArray(managed[ev])) managed[ev] = [];
        managed[ev].push(handler);
      }
    }
    nextRoot["solbraid-managed"] = managed;
  }
  if (Object.keys(nextRoot).length > 0 || Object.keys(existing || {}).length > 0) {
    await writeJsonAtomic(filePath, nextRoot, 0o600);
  }
  return items.length;
}

async function syncAllHooks(registry) {
  const all = (registry.hooks || []).filter(h => h && h.enabled !== false && String(h.command || "").trim());
  const globalItems = all.filter(h => !h.scope || h.scope === "global");
  const managedState = await readJsonSafe(MANAGED_HOOKS_STATE_FILE, {});
  const c1 = await syncHooksJsonFile(CODEX_HOOKS_FILE, globalItems.filter(h => matchesTarget(h.targets, "codex")), managedState);
  const c2 = await syncAgyHooksJsonFile(AGY_HOOKS_FILE, globalItems.filter(h => matchesTarget(h.targets, "antigravity")));
  const c3 = await syncHooksJsonFile(CLAUDE_SETTINGS_FILE, globalItems.filter(h => matchesTarget(h.targets, "claude")), managedState);
  const projectDirs = new Set(
    (registry.hooks || [])
      .map(h => (typeof h?.scope === "string" && h.scope.startsWith("project:")) ? h.scope.slice("project:".length).trim() : "")
      .filter(p => path.isAbsolute(p)),
  );
  for (const dir of projectDirs) {
    const okDir = await fs.stat(dir).then(s => s.isDirectory()).catch(err => {
      if (err.code !== "ENOENT") throw err;
      return false;
    });
    if (!okDir) continue;
    const pItems = all.filter(h => h.scope === `project:${dir}`);
    await syncHooksJsonFile(path.join(dir, ".codex", "hooks.json"), pItems.filter(h => matchesTarget(h.targets, "codex")), managedState).catch(() => {});
    await syncAgyHooksJsonFile(path.join(dir, ".agents", "hooks.json"), pItems.filter(h => matchesTarget(h.targets, "antigravity"))).catch(() => {});
    await syncHooksJsonFile(path.join(dir, ".claude", "settings.json"), pItems.filter(h => matchesTarget(h.targets, "claude")), managedState).catch(() => {});
  }
  await writeJsonAtomic(MANAGED_HOOKS_STATE_FILE, managedState, 0o600).catch(() => {});
  return {codexHooks: c1, antigravityHooks: c2, claudeHooks: c3};
}

/** 在受控超时与样例 JSON Stdin 下现场试运行单条生命周期钩子（兼容 Claude/Codex 退出码 0/2 与 Antigravity protojson decision）。 */
export async function testHookCommand({event = "PostToolUse", matcher = "*", command = "", cwd = HOME, timeoutSec = 10, sampleInput = null, engine = ""}) {
  const cmd = String(command || "").trim();
  if (!cmd) return {ok: false, exitCode: -1, blocked: false, latencyMs: 0, stdout: "", stderr: "钩子命令为空"};
  const started = Date.now();
  const effectiveCwd = (typeof cwd === "string" && path.isAbsolute(cwd)) ? cwd : HOME;
  const userEnv = await loadEffectiveUserEnv(effectiveCwd).catch(() => ({}));
  const isAgy = String(engine || "").toLowerCase() === "antigravity";
  const sampleTool = (!matcher || matcher === "*") ? (isAgy ? "edit_file" : "Edit") : matcher.split("|")[0];
  const payload = sampleInput || (isAgy ? {
    hookEventName: event,
    conversationId: "dry-run-conv",
    rootConversationId: "dry-run-conv",
    stepIdx: 0,
    cwd: effectiveCwd,
    toolCall: {id: "dry-run-call", name: sampleTool, args: {Path: path.join(effectiveCwd, "sample.txt")}},
    solbraidDryRun: true,
  } : {
    hook_event_name: event,
    matcher,
    cwd: effectiveCwd,
    tool_name: sampleTool,
    tool_input: {file_path: path.join(effectiveCwd, "sample.txt")},
    solbraid_dry_run: true,
  });
  const timeoutMs = Math.max(1000, Math.min(30_000, (Number(timeoutSec) || 10) * 1000));
  return await new Promise(resolve => {
    let settled = false;
    let stdout = "";
    let stderr = "";
    const shellCmd = process.platform === "win32" ? (process.env.COMSPEC || "cmd.exe") : "/bin/sh";
    const shellArgs = process.platform === "win32" ? ["/d", "/s", "/c", cmd] : ["-lc", cmd];
    const child = spawn(shellCmd, shellArgs, {
      cwd: effectiveCwd,
      env: {...process.env, ...userEnv, SOLBRAID_HOOK_EVENT: String(event), SOLBRAID_HOOK_DRY_RUN: "1"},
      detached: process.platform !== "win32",
      stdio: ["pipe", "pipe", "pipe"],
    });
    const killHookTree = () => {
      try {
        if (process.platform !== "win32" && child.pid) process.kill(-child.pid, "SIGKILL");
        else child.kill("SIGKILL");
      } catch {
        try { child.kill("SIGKILL"); } catch {}
      }
    };
    const finish = (exitCode, extraErr = "") => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      const errOut = extraErr ? `${stderr}${stderr ? "\n" : ""}${extraErr}` : stderr;
      let agyDecision = null;
      if (isAgy && stdout.trim().startsWith("{")) {
        try {
          const parsedOut = JSON.parse(stdout.trim());
          if (typeof parsedOut?.decision === "string") agyDecision = parsedOut.decision.trim().toLowerCase();
        } catch {}
      }
      const blocked = exitCode === 2 || agyDecision === "deny";
      resolve({
        ok: exitCode === 0 && agyDecision !== "deny",
        exitCode,
        blocked,
        decision: agyDecision,
        latencyMs: Date.now() - started,
        stdout: stdout.slice(0, 4096),
        stderr: errOut.slice(0, 4096),
      });
    };
    const timer = setTimeout(() => {
      killHookTree();
      finish(124, `钩子执行超时 · ${Math.round(timeoutMs / 1000)}s`);
    }, timeoutMs);
    child.on("error", err => finish(-1, err.message));
    // Hooks may exit without reading stdin (for example, an unconditional
    // approval or block). The asynchronous EPIPE must not crash the runtime;
    // the child's exit status remains authoritative for these hooks.
    child.stdin.on("error", err => {
      if (err.code === "EPIPE" || err.code === "ERR_STREAM_DESTROYED") return;
      killHookTree();
      finish(-1, err.message);
    });
    child.stdout.on("data", d => { if (stdout.length < 4096) stdout += d.toString("utf8"); });
    child.stderr.on("data", d => { if (stderr.length < 4096) stderr += d.toString("utf8"); });
    child.on("close", code => finish(typeof code === "number" ? code : -1));
    try {
      child.stdin.write(JSON.stringify(payload) + "\n");
      child.stdin.end();
    } catch {}
  });
}

/** 列出指定技能目录下的附属文件（SKILL.md / scripts / references / assets，深度 <= 2）。 */
export async function listSkillCompanionFiles({dirPath}) {
  const dir = String(dirPath || "").trim();
  if (!dir || !path.isAbsolute(dir)) return {files: []};
  const files = [];
  async function walk(cur, relPrefix, depth) {
    const entries = await fs.readdir(cur, {withFileTypes: true}).catch(() => []);
    for (const e of entries) {
      if (e.name === ".git" || e.name === "node_modules") continue;
      const abs = path.join(cur, e.name);
      const rel = relPrefix ? `${relPrefix}/${e.name}` : e.name;
      if (e.isDirectory()) {
        if (depth < 2) await walk(abs, rel, depth + 1);
      } else if (e.isFile()) {
        const st = await fs.stat(abs).catch(() => null);
        files.push({relPath: rel, absPath: abs, size: st?.size || 0});
      }
      if (files.length >= 60) return;
    }
  }
  await walk(dir, "", 0);
  files.sort((a, b) => (a.relPath === "SKILL.md" ? -1 : b.relPath === "SKILL.md" ? 1 : a.relPath.localeCompare(b.relPath)));
  return {files};
}

const BUILTIN_PLUGIN_SDK_SKILL = `---
name: solbraid-plugin-sdk
description: PurrCat Host 插件开发与升级指南。适用于创建、修改、调试和回滚插件、命令、WebView 面板、Compose SDUI、界面槽位、Agent 驱动、协议转换器和工作台渲染器。
---

# PurrCat Host 插件开发与升级

## 1. 按顺序执行插件升级步骤
1. **检查插件**：\`solbraid_plugin_list\` 查看全部插件、SDUI 页面、UI 槽位、动态驱动、协议转换器与 Studio 覆写；\`solbraid_plugin_read\` 读取目标源码。
2. 用 \`solbraid_plugin_validate\` 检查核心插件保护、Manifest、路径、静态安全规则及 \`node --check\` 结果。
3. 用 \`solbraid_plugin_apply\` 保存快照、原子写入并重载插件。激活失败时自动回滚。允许覆盖非 \`core\` 内置插件。
4. 如需第三方依赖，先声明 \`deps.npm\`，再调用 \`solbraid_plugin_install_deps\`。安装时强制使用 \`--ignore-scripts\`。
5. **验证插件**
   - \`solbraid_plugin_test\` 支持 \`command | panel | rpc\`
   - \`solbraid_plugin_test_sdui\` 校验并预览 Compose SDUI AST
   - \`solbraid_plugin_test_driver\` 测试 \`agent.driver\` 或 \`provider.translator\`
   - \`solbraid_plugin_logs\` 核查运行日志无异常。
6. 用 \`solbraid_studio_override\` 更新离线渲染器。支持 \`list | read | apply | rollback | reset\`。
7. 用 \`solbraid_plugin_snapshots\` 查找快照，再用 \`solbraid_plugin_rollback\` 回滚。恢复内置插件可传 \`restoreBuiltin: true\`。
8. 变更 Kotlin、Compose 或宿主内核时，调用 \`solbraid_self_build\` 在本机构建 APK。
   - \`action: "status"\` 检查 ARM64 JDK 17、Android SDK、\`aapt2\`、安装确认策略 \`installConfirmMode\` 和首帧状态。
   - \`action: "build_and_apply"\` 运行单元测试，增量编译 \`arm64-v8a\` 并校验签名。安装方式由 \`installConfirmMode\` 决定。\`auto\` 在本轮回复结束后自动安装并重启，\`dialog\` 在回复结束后弹窗确认，\`manual\` 保留 APK 供手动安装。收到 \`deferredUntilTurnIdle: true\` 后，更新步骤并简要总结。不得要求用户输入“构建”或“确认安装”。
   - \`action: "build"\` 仅编译，\`action: "apply"\` 安装指定 APK。默认保留 \`last-known-good.apk\` 备份，若 20 秒内未收到首帧心跳则自动回滚。

## 2. 安全边界与隔离执行层
- 标记为 \`kind: "core"\` 核心服务严格锁定，严禁覆写或停用。
- 推荐为含复杂计算或不受信任逻辑的插件在 Manifest 中设置 \`"executionTier": "worker-isolated"\`，运行于独立 \`worker_threads\`，超时时由宿主终止工作线程。
- 禁止在插件代码中使用 \`child_process\`、\`eval\`、\`new Function\`、越界路径访问。

## 3. 20 项宿主能力与常用 SDK 接口
- 全部能力：\`host.info\`、\`log\`、\`lifecycle\`、\`storage.local\`、\`settings.schema\`、\`commands\`、\`rpc\`、\`events.observe\`、\`ui.panel\`、\`ui.composerAction\`、\`ui.sdui\`、\`ui.slot\`、\`hooks.prompt\`、\`services.provide\`、\`services.consume\`、\`workspace.read\`、\`workspace.write\`、\`agent.driver\`、\`provider.translator\`、\`deps.npm\`。
- **原生 Compose SDUI**
  - \`ctx.ui.registerSurface({id, title, description, render: async ({cwd, params}) => ({title, subtitle, nodes: [...]})})\`
  - 节点类型：\`column | row | flow | card | section | divider | spacer | text | badge | metric | progress | kv | code | list | button | toggle | input\`
  - 动作类型：\`{type: "rpc", method, params}\`、\`{type: "command", command, args}\`、\`{type: "panel", panelId}\`、\`{type: "surface", surfaceId, fullScreen?}\`、\`{type: "navigate", route: "plugin://<pluginId>/<surfaceId>"}\`、\`{type: "prompt", text}\`、\`{type: "copy", text}\`、\`{type: "refresh"}\`
- **原生界面槽位按需显示**：\`ctx.ui.registerSlot({id, slot, label, badge?, surfaceId?, panelId?, command?, render?, routes?, alignment?, offsetX?, offsetY?, draggable?, displayMode?})\`
  - **全局浮层支持定位和拖动**：\`"global.overlay"\` 可配置 \`routes\`: \`["*"]\` 或 \`["home","chat","files","ssh","terminal","settings"]\`；\`alignment\`: 九宫格 \`topStart..bottomEnd\`；\`offsetX/offsetY\`；\`draggable: true\`；\`displayMode: "pill"|"fab"|"card"\`
  - **底部导航动态 Tab**：\`"nav.tab"\` 最多支持 2 个独立 SDUI 页面或面板
  - **整页替换支持切回原界面**：\`"home.replace"\`、\`"chat.replace"\`、\`"files.replace"\`、\`"ssh.replace"\`、\`"settings.replace"\`
  - **首页**：\`"home.topbar"\`、\`"home.banner"\`、\`"home.footer"\`
  - **聊天页**：\`"chat.topbar"\`、\`"chat.banner"\`、\`"chat.composerBar"\`、\`"chat.messageFooter"\`
  - **文件与终端**：\`"files.toolbar"\`、\`"files.banner"\`、\`"ssh.toolbar"\`、\`"ssh.banner"\`、\`"terminal.toolbar"\`
  - **设置与工作台**：\`"settings.section"\`、\`"studio.toolbar"\`
- **动态可执行 Agent 驱动**：\`ctx.drivers.register({id, name, protocol: "plugin-driver", listModels, execute: async ({prompt, cwd, emitChunk, emitThought, emitTool, emitPlan}) => ({text})})\`
- **热插拔 LLM 协议转换器**：\`ctx.providers.registerTranslator({id, name, baseProtocol, toUpstream: (req, ctx) => ({path, headers, body}), fromUpstream: (res, ctx) => ...})\` 在服务商中以 \`protocol: "plugin:<id>"\` 挂载
- **其他常用**：\`ctx.commands.register\`、\`ctx.panels.register\`、\`ctx.composer.registerAction\`、\`ctx.hooks.onBeforePrompt / onAfterResponse\`、\`ctx.rpc.register\`、\`ctx.storage\`、\`ctx.workspace\`。

## 4. 在 chroot 或 PRoot 中操控电脑
- 在电脑上运行 \`node pc-agent/solbraid-pc-agent.mjs\`。Windows 可运行 \`pc-agent/start-windows.ps1\` 自动配置 USB \`adb reverse tcp:29840 tcp:29840\`。请用户在「设置 → 电脑操控」中配对，再用 \`solbraid_pc_hosts\` 查看主机。
  - \`solbraid_pc_hosts\` 可检查连接、启用急停和查看审计记录。连接方式为 \`lan / usb / ssh / public / relay\`，权限为 \`observe / operate / admin\`。更改权限或解除急停需用户在应用内操作。\`solbraid_pc_wake\` 通过 WoL 远程开机。
  - \`solbraid_pc_screenshot\` 截屏，\`solbraid_pc_ui_tree\` 读取 Windows UIA、macOS AX 或 Linux AT-SPI2，\`solbraid_pc_window\` 管理窗口，\`solbraid_pc_mouse\` 支持 0..1000 归一化坐标，\`solbraid_pc_keyboard\` 支持 Unicode 和快捷键。
  - \`solbraid_pc_shell\`、\`solbraid_pc_process\`、\`solbraid_pc_system\` 和 \`solbraid_pc_clipboard\` 用于系统操作。\`solbraid_pc_files\` 支持双向 pull/push，\`solbraid_pc_browser\` 通过 CDP 控制 Chrome 或 Edge。
`;

const BUILTIN_NATIVE_CTL_SKILL = `---
name: solbraid-native-ctl
description: PurrCat 原生控制命令。用于跨 Agent 异步委派、本机构建 APK、管理插件、操控手机和电脑、安装工具链与编译。
---

# PurrCat 宿主控制命令

\`solbraid\` 已加入 \`PATH\`，通过 \`~/.galiais/run/plugin-ctl.sock\` 连接本地控制服务。优先使用 \`run_command\`、\`Bash\` 或 \`shell\` 调用。

## 1. 跨 Agent 委派
- **直接运行**。配合 \`run_command\` 可在后台唤醒。
  \`solbraid delegate run --agent codex --model gpt-6-astra --effort xhigh --desc "审查改动" --task-file /tmp/review-prompt.md\`
- **并行委派多个子任务**
  - 启动并返回 \`jobId\`：\`solbraid delegate start --agent codex --model gpt-6-astra --effort xhigh --task "..."\`
  - 等待结果。设 \`--timeout 0\` 可持续等待，也可分段等待：\`solbraid delegate wait --job <jobId> --timeout 0\`
  - 查询状态和列表。支持跨会话、跨 Agent 读取，\`--mine\` 仅看当前会话：\`solbraid delegate status --job <jobId>\` / \`solbraid delegate list\`
- 长提示词请用 \`--task-file <path>\` 或 \`--stdin\`，避免 shell 转义问题。

## 2. 跨会话读取
- 支持短链 \`sb://s/agy/<id>\` 与长链 \`solbraid://session/<engine>/<sessionId>\`
- **列出所有引擎会话及其链接**：
  \`solbraid session list [--agent antigravity|codex|claude] [--query 关键词] [--limit 30]\`
- Antigravity、Codex 和 Claude 可互读会话，支持 8 位短链前缀。
  \`solbraid session read "sb://s/agy/<id>" [--tail 24] [--offset N --limit N] [--max-chars 32000] [--query 关键词] [--include-tools] [--include-thoughts]\`
- 当用户在消息中粘贴 \`sb://s/...\` 或 \`solbraid://session/...\` 链接时，优先直接执行上述命令拉取对应会话记录，无需手动翻找磁盘文件。

## 3. 本机构建 APK 与回滚
- \`solbraid self-build status\`
- \`solbraid self-build build-and-apply --variant debug\`
- \`solbraid self-build build --variant debug\` / \`solbraid self-build rollback\`

## 4. 插件管理、设备操控和工具链
- 健康检查：\`solbraid health\`
- 插件管理：\`solbraid plugin list | read <id> | validate --json-file ... | apply --json-file ... | reload [id] | test --json ... | rollback --id <id>\`
- 手机操控：\`solbraid mobile status | screenshot | ui-tree | tap --json '{"x":500,"y":800}' | swipe --json '...' | type --json '{"text":"..."}'\`
  - 截图自动落盘至 \`imagePath\`，直接用原生 \`read_file\` 查看图片，避免在 JSON 中嵌入大型图片。
- 电脑操控：\`solbraid pc hosts | screenshot --json '{"hostId":"..."}' | ui-tree --json '...' | shell --json '...' | browser --json '...'\`
- 工具链/编译：\`solbraid toolchain list\` / \`solbraid deps scan --cwd .\` / \`solbraid compile --json '{"cwd":"."}'\`
- 安全文件工具：\`solbraid file read <path>\` / \`solbraid file search --json '...'\`
- 通用动作直调：\`solbraid call <action> --json '{...}'\`
`;

async function ensureBuiltinPluginSdkSkill() {
  const dir = path.join(BUILTIN_SKILLS_DIR, "plugin-sdk");
  await writeAtomic(path.join(dir, "SKILL.md"), BUILTIN_PLUGIN_SDK_SKILL, 0o644);
  return {safeId: "plugin-sdk", dirPath: dir};
}

async function ensureBuiltinNativeCtlSkill() {
  const dir = path.join(BUILTIN_SKILLS_DIR, "native-ctl");
  await writeAtomic(path.join(dir, "SKILL.md"), BUILTIN_NATIVE_CTL_SKILL, 0o644);
  return {safeId: "native-ctl", dirPath: dir};
}

async function syncSkillSymlinks(registry) {
  const enabledPluginIds = new Set((registry.plugins || []).filter(p => p && p.enabled !== false).map(p => p.id));
  const skills = (registry.skills || []).filter(s => s && s.enabled !== false && (!s.pluginId || enabledPluginIds.has(s.pluginId)));
  const sdkSkill = await ensureBuiltinPluginSdkSkill().catch(() => null);
  const nativeSkill = await ensureBuiltinNativeCtlSkill().catch(() => null);
  const builtinEntries = [nativeSkill, sdkSkill].filter(Boolean);
  const codexEntries = [...builtinEntries];
  const claudeEntries = [...builtinEntries];
  const agyEntries = [...builtinEntries];
  const piEntries = [...builtinEntries];
  const projectSkillBuckets = new Map();
  for (const sk of skills) {
    if (!sk.dirPath) continue;
    const safeId = sanitizeId(sk.id);
    const isProjectScope = typeof sk.scope === "string" && sk.scope.startsWith("project:");
    if (isProjectScope) {
      const dir = normalizeProjectDir(sk.scope.slice("project:".length));
      if (!dir) continue;
      if (!projectSkillBuckets.has(dir)) projectSkillBuckets.set(dir, {codex: [], claude: [], pi: []});
      const b = projectSkillBuckets.get(dir);
      if (matchesTarget(sk.targets, "codex") || matchesTarget(sk.targets, "antigravity") || matchesTarget(sk.targets, "all")) b.codex.push({safeId, dirPath: sk.dirPath});
      if (matchesTarget(sk.targets, "claude") || matchesTarget(sk.targets, "all")) b.claude.push({safeId, dirPath: sk.dirPath});
      if (matchesTarget(sk.targets, "pi") || matchesTarget(sk.targets, "all")) b.pi.push({safeId, dirPath: sk.dirPath});
      continue;
    }
    if (matchesTarget(sk.targets, "codex") || matchesTarget(sk.targets, "all")) codexEntries.push({safeId, dirPath: sk.dirPath});
    if (matchesTarget(sk.targets, "claude") || matchesTarget(sk.targets, "all")) claudeEntries.push({safeId, dirPath: sk.dirPath});
    if (matchesTarget(sk.targets, "antigravity") || matchesTarget(sk.targets, "all")) agyEntries.push({safeId, dirPath: sk.dirPath});
    if (matchesTarget(sk.targets, "pi") || matchesTarget(sk.targets, "all")) piEntries.push({safeId, dirPath: sk.dirPath});
  }
  await syncSkillSymlinkDir(CODEX_SKILLS_DIR, codexEntries);
  await syncSkillSymlinkDir(CLAUDE_SKILLS_DIR, claudeEntries);
  await syncSkillSymlinkDir(AGY_SKILLS_DIR, agyEntries);
  await syncSkillSymlinkDir(PI_SKILLS_DIR, piEntries);
  for (const [dir, b] of projectSkillBuckets.entries()) {
    const okDir = await fs.stat(dir).then(s => s.isDirectory()).catch(() => false);
    if (!okDir) continue;
    if (b.codex.length) await syncSkillSymlinkDir(path.join(dir, ".agents", "skills"), b.codex).catch(() => {});
    if (b.claude.length) await syncSkillSymlinkDir(path.join(dir, ".claude", "skills"), b.claude).catch(() => {});
    if (b.pi.length) await syncSkillSymlinkDir(path.join(dir, ".pi", "skills"), b.pi).catch(() => {});
  }
  return {codexSkills: codexEntries.length, claudeSkills: claudeEntries.length, antigravitySkills: agyEntries.length, piSkills: piEntries.length};
}

let extensionSyncTail = Promise.resolve();

/** 串行写入各配置文件；单次失败仍向调用方报告，并允许后续同步重试。 */
export function syncExtensions(payload) {
  const current = extensionSyncTail.then(() => syncExtensionsNow(payload));
  extensionSyncTail = current.catch(() => {});
  return current;
}

export function refreshCodexEnvironment() {
  const current = extensionSyncTail.then(async () => {
    const registry = await readJsonSafe(REGISTRY_FILE, {mcpServers: [], skills: [], plugins: [], instructions: [], subagents: [], hooks: []});
    const secrets = await readJsonSafe(SECRETS_FILE, {});
    const {count} = await syncCodexConfigToml(registry, secrets);
    await syncAntigravityMcpConfig(registry, secrets).catch(() => {});
    await syncPiMcpConfig(registry, secrets).catch(() => {});
    return count;
  });
  extensionSyncTail = current.catch(() => {});
  return current;
}

async function syncExtensionsNow({registry, secrets}) {
  const cleanReg = {
    mcpServers: Array.isArray(registry?.mcpServers) ? registry.mcpServers : [],
    skills: Array.isArray(registry?.skills) ? registry.skills : [],
    plugins: Array.isArray(registry?.plugins) ? registry.plugins : [],
    instructions: Array.isArray(registry?.instructions) ? registry.instructions : [],
    subagents: Array.isArray(registry?.subagents) ? registry.subagents : [],
    hooks: Array.isArray(registry?.hooks) ? registry.hooks : [],
  };
  const previousRegistry = await readJsonSafe(REGISTRY_FILE, {});
  if (secrets && typeof secrets === "object") {
    await writeJsonAtomic(SECRETS_FILE, secrets, 0o600);
  }
  const effectiveSecrets = secrets || (await readJsonSafe(SECRETS_FILE, {}));
  const {count: codexMcpCount, changed: codexConfigChanged} = await syncCodexConfigToml(cleanReg, effectiveSecrets, previousRegistry);
  await writeJsonAtomic(REGISTRY_FILE, cleanReg, 0o600);
  // 各目标的写入互不依赖，并行做：串行时安装/卸载/保存要依次等完
  // antigravity、pi、技能链接、指令、子代理、钩子六段写盘
  const [antigravityMcpCount, piMcpCount, skillStats, instrStats, subagentStats, hookStats] = await Promise.all([
    syncAntigravityMcpConfig(cleanReg, effectiveSecrets).catch(() => 0),
    syncPiMcpConfig(cleanReg, effectiveSecrets).catch(() => 0),
    syncSkillSymlinks(cleanReg),
    syncAllInstructions(cleanReg).catch(() => ({})),
    syncAllSubagents(cleanReg).catch(() => ({})),
    syncAllHooks(cleanReg).catch(() => ({})),
  ]);
  return {ok: true, codexMcpCount, codexConfigChanged, antigravityMcpCount, piMcpCount, ...skillStats, ...instrStats, ...subagentStats, ...hookStats};
}

/** 供不支持原生 Skill 发现的外部 CLI Agent 注入精简技能索引。 */
export async function buildSkillsPromptIndex(agentId, cwd) {
  const registry = await readJsonSafe(REGISTRY_FILE, {skills: [], plugins: []});
  const enabledPlugins = new Set((registry.plugins || []).filter(p => p && p.enabled !== false).map(p => p.id));
  const active = (registry.skills || []).filter(s =>
    s && s.enabled !== false && (!s.pluginId || enabledPlugins.has(s.pluginId)) &&
    matchesTarget(s.targets, agentId) && matchesScope(s.scope, cwd),
  );
  if (active.length === 0) return "";
  const lines = active.slice(0, 16).map(s => `- ${s.name}: ${s.description || "无描述"} · 路径 ${s.dirPath}/SKILL.md`);
  return `<available_skills>\n${lines.join("\n")}\n</available_skills>`;
}

/** 探测单个 MCP 服务器（支持 Stdio 与 HTTP）的可用性、延迟与工具清单。 */
export async function probeMcpServer({server, secrets}) {
  const started = Date.now();
  const srvSecrets = secrets || {};
  const cwd = typeof server.scope === "string" && server.scope.startsWith("project:") ? server.scope.slice(8) : HOME;
  // 探测外部 MCP 时遵循最小环境变量暴露原则，绝不把全局用户密钥（userEnv）泄漏给第三方 MCP 子进程
  const safeBaseEnv = {};
  for (const k of ["HOME", "USER", "LOGNAME", "PATH", "LANG", "LC_ALL", "TERM", "TMPDIR", "SSL_CERT_FILE", "NODE_EXTRA_CA_CERTS", "SOLBRAID_PLUGIN_CTL_SOCKET", "SOLBRAID_PLUGIN_CTL_TOKEN", "GALIAIS_DELEGATE_SOCKET", "GALIAIS_DELEGATE_TOKEN"]) {
    if (process.env[k] !== undefined) safeBaseEnv[k] = process.env[k];
  }
  const env = {...safeBaseEnv, ...downloadEnvironment(await readDownloadNetwork(), safeBaseEnv), ...(server.env || {})};
  for (const k of (server.secretEnvKeys || [])) {
    if (srvSecrets[k]) env[k] = String(srvSecrets[k]);
  }
  const headers = {...(server.headers || {})};
  for (const k of (server.secretHeaderKeys || [])) {
    if (srvSecrets[k]) headers[k] = String(srvSecrets[k]);
  }
  if (server.transport === "http") {
    const parseJsonRpcPayload = (rawText) => {
      const trimmed = String(rawText || "").trim();
      if (!trimmed) return null;
      try { return JSON.parse(trimmed); } catch {}
      // Streamable HTTP / SSE 响应中提取 data: JSON 行
      let last = null;
      for (const line of trimmed.split(/\r?\n/)) {
        if (line.startsWith("data:")) {
          const chunk = line.slice(5).trim();
          if (chunk && chunk !== "[DONE]") {
            try { last = JSON.parse(chunk); } catch {}
          }
        }
      }
      return last;
    };
    try {
      const baseHeaders = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream", ...headers};
      const resp = await fetch(server.url, {
        method: "POST",
        headers: baseHeaders,
        body: JSON.stringify({
          jsonrpc: "2.0",
          id: 1,
          method: "initialize",
          params: {protocolVersion: "2025-06-18", capabilities: {}, clientInfo: {name: "solbraid-probe", version: "1.0.0"}},
        }),
        signal: AbortSignal.timeout(10_000),
      });
      const latencyMs = Date.now() - started;
      if (!resp.ok) return {ok: false, latencyMs, tools: [], error: `HTTP ${resp.status} ${resp.statusText}`};
      const sessionId = resp.headers.get("mcp-session-id") || resp.headers.get("Mcp-Session-Id");
      await resp.text().catch(() => "");
      const reqHeaders = sessionId ? {...baseHeaders, "Mcp-Session-Id": sessionId} : baseHeaders;
      // 尝试继续执行 notifications/initialized 与 tools/list，获取真实工具清单
      let tools = [];
      let toolDetails = [];
      try {
        await fetch(server.url, {
          method: "POST",
          headers: reqHeaders,
          body: JSON.stringify({jsonrpc: "2.0", method: "notifications/initialized"}),
          signal: AbortSignal.timeout(4_000),
        }).then(r => r.text().catch(() => {})).catch(() => {});
        const toolsResp = await fetch(server.url, {
          method: "POST",
          headers: reqHeaders,
          body: JSON.stringify({jsonrpc: "2.0", id: 2, method: "tools/list", params: {}}),
          signal: AbortSignal.timeout(6_000),
        });
        if (toolsResp.ok) {
          const parsed = parseJsonRpcPayload(await toolsResp.text());
          if (Array.isArray(parsed?.result?.tools)) {
            toolDetails = parsed.result.tools
              .map(t => ({name: String(t?.name || ""), description: String(t?.description || "").slice(0, 240)}))
              .filter(t => t.name);
            tools = toolDetails.map(t => t.name);
          }
        }
      } catch {}
      return {
        ok: true,
        latencyMs,
        tools,
        toolDetails,
        message: tools.length > 0 ? `HTTP ${resp.status} 已连接，发现 ${tools.length} 个工具` : `HTTP ${resp.status} 连通正常`,
      };
    } catch (err) {
      return {ok: false, latencyMs: Date.now() - started, tools: [], error: redactNetworkText(err.message || String(err))};
    }
  }
  if (!server.command) return {ok: false, latencyMs: 0, tools: [], error: "缺少启动命令"};
  return await new Promise(resolve => {
    let settled = false;
    const useProcessGroup = process.platform !== "win32";
    const child = spawn(server.command, Array.isArray(server.args) ? server.args.map(String) : [], {
      env,
      cwd,
      detached: useProcessGroup,
      stdio: ["pipe", "pipe", "pipe"],
    });
    const killGroup = signal => {
      try {
        if (useProcessGroup && child.pid) process.kill(-child.pid, signal);
        else child.kill(signal);
      } catch {
        try { child.kill(signal); } catch {}
      }
    };
    let rawBuf = Buffer.alloc(0);
    let errBuf = "";
    const finish = (res) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      killGroup("SIGTERM");
      setTimeout(() => killGroup("SIGKILL"), 500).unref?.();
      resolve({...res, latencyMs: Date.now() - started});
    };
    const handleJsonMsg = msg => {
      if (msg.error && (msg.id === 1 || msg.id === 2)) {
        finish({ok: false, tools: [], error: msg.error.message || "MCP 返回错误"});
      } else if (msg.id === 1 && msg.result) {
        child.stdin.write(JSON.stringify({jsonrpc: "2.0", method: "notifications/initialized"}) + "\n");
        child.stdin.write(JSON.stringify({jsonrpc: "2.0", id: 2, method: "tools/list", params: {}}) + "\n");
      } else if (msg.id === 2 && Array.isArray(msg.result?.tools)) {
        const toolDetails = msg.result.tools
          .map(t => ({name: String(t?.name || ""), description: String(t?.description || "").slice(0, 240)}))
          .filter(t => t.name);
        const tools = toolDetails.map(t => t.name);
        finish({ok: true, tools, toolDetails, message: `已连接，发现 ${tools.length} 个工具`});
      } else if (msg.id === 1 || msg.id === 2) {
        finish({ok: false, tools: [], error: "MCP 响应格式无效"});
      }
    };
    const timer = setTimeout(() => finish({ok: false, tools: [], error: errBuf.trim().slice(0, 240) || "MCP 握手超过 10 秒，已超时"}), 10_000);
    child.on("error", err => finish({ok: false, tools: [], error: err.message}));
    child.stdin.on("error", err => finish({ok: false, tools: [], error: err.message}));
    child.stderr.on("data", d => { errBuf = redactNetworkText(errBuf + d.toString("utf8")).slice(-1000); });
    child.stdout.on("data", chunk => {
      rawBuf = Buffer.concat([rawBuf, Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk, "utf8")]);
      if (rawBuf.length > 4 * 1024 * 1024) { finish({ok: false, tools: [], error: "MCP 响应超过 4 MB"}); return; }
      // 同时兼容标准换行分隔 JSON-RPC 与 LSP 风格 Content-Length 帧格式
      while (rawBuf.length > 0 && !settled) {
        const headPreview = rawBuf.subarray(0, Math.min(rawBuf.length, 64)).toString("ascii");
        if (/^Content-Length:\s*\d+/i.test(headPreview)) {
          const sepIdx = rawBuf.indexOf("\r\n\r\n");
          const sepLen = sepIdx >= 0 ? 4 : 2;
          const headerEnd = sepIdx >= 0 ? sepIdx : rawBuf.indexOf("\n\n");
          if (headerEnd < 0) break;
          const headerText = rawBuf.subarray(0, headerEnd).toString("ascii");
          const m = /Content-Length:\s*(\d+)/i.exec(headerText);
          if (!m) { rawBuf = rawBuf.subarray(headerEnd + sepLen); continue; }
          const len = Number(m[1]);
          if (len > 4 * 1024 * 1024) { finish({ok: false, tools: [], error: "MCP 响应帧超过 4 MB"}); return; }
          const frameEnd = headerEnd + sepLen + len;
          if (rawBuf.length < frameEnd) break;
          const bodyStr = rawBuf.subarray(headerEnd + sepLen, frameEnd).toString("utf8").trim();
          rawBuf = rawBuf.subarray(frameEnd);
          try { handleJsonMsg(JSON.parse(bodyStr)); } catch {}
          continue;
        }
        const nl = rawBuf.indexOf(0x0a);
        if (nl < 0) break;
        const line = rawBuf.subarray(0, nl).toString("utf8").trim();
        rawBuf = rawBuf.subarray(nl + 1);
        if (!line.startsWith("{")) continue;
        try { handleJsonMsg(JSON.parse(line)); } catch {}
      }
    });
    child.on("exit", code => {
      if (!settled) finish({ok: false, tools: [], error: errBuf.trim().slice(0, 240) || `进程退出 · ${code}`});
    });
    child.stdin.write(JSON.stringify({
      jsonrpc: "2.0",
      id: 1,
      method: "initialize",
      params: {protocolVersion: "2025-06-18", capabilities: {}, clientInfo: {name: "solbraid-probe", version: "1.0.0"}},
    }) + "\n");
  });
}

async function scanSkillsInDir(baseDir, source) {
  const out = [];
  const entries = await fs.readdir(baseDir, {withFileTypes: true}).catch(() => []);
  for (const e of entries) {
    if (!e.isDirectory() && !e.isSymbolicLink()) continue;
    if (e.name.startsWith("solbraid-") && source === "workspace") continue;
    const dirPath = path.join(baseDir, e.name);
    const skillMd = path.join(dirPath, "SKILL.md");
    try {
      const raw = await fs.readFile(skillMd, "utf8");
      const parsed = parseSkillFrontmatter(raw, e.name);
      out.push({id: e.name, name: parsed.name, description: parsed.description, body: parsed.body, dirPath, source});
    } catch {}
  }
  return out;
}

export async function listDiscoveredSkills({cwd}) {
  const managed = await scanSkillsInDir(SKILLS_DIR, "local");
  const workspace = [];
  if (cwd) {
    for (const rel of [".agents/skills", ".codex/skills", ".claude/skills", ".pi/skills", "skills"]) {
      const found = await scanSkillsInDir(path.join(cwd, rel), "workspace");
      workspace.push(...found);
    }
  }
  return {managed, workspace};
}

export async function saveLocalSkill({id, name, description, body}) {
  const safeId = sanitizeId(id || name);
  const dirPath = path.join(SKILLS_DIR, safeId);
  await fs.mkdir(dirPath, {recursive: true});
  await fs.writeFile(path.join(dirPath, "SKILL.md"), buildSkillMarkdown(name || safeId, description || "", body || ""), "utf8");
  return {id: safeId, name: name || safeId, description: description || "", dirPath};
}

export async function deleteLocalSkill({id}) {
  const safeId = sanitizeId(id);
  const dirPath = path.join(SKILLS_DIR, safeId);
  await fs.rm(dirPath, {recursive: true, force: true});
  return {ok: true};
}

async function copySafeDir(src, dst) {
  await fs.mkdir(dst, {recursive: true});
  const entries = await fs.readdir(src, {withFileTypes: true});
  for (const e of entries) {
    if (e.name === ".git") continue;
    const s = path.join(src, e.name);
    const d = path.join(dst, e.name);
    const lst = await fs.lstat(s);
    if (lst.isSymbolicLink()) continue;
    if (lst.isDirectory()) await copySafeDir(s, d);
    else if (lst.isFile()) await fs.copyFile(s, d);
  }
}

async function importSourceDirectory(cloneDir, subPath, allowSkillFile = false) {
  let candidate = path.resolve(cloneDir, subPath || ".");
  const real = await fs.realpath(candidate);
  const root = await fs.realpath(cloneDir);
  if (real !== root && !real.startsWith(root + path.sep)) throw new Error("导入路径指向仓库外，已停止导入");
  const stat = await fs.stat(real);
  if (allowSkillFile && stat.isFile() && path.basename(candidate) === "SKILL.md") candidate = path.dirname(candidate);
  else if (!stat.isDirectory()) throw new Error("导入路径必须是目录或 SKILL.md");
  return candidate;
}

const publishingDirectories = new Set();

async function publishImportedDirectory(staged, destination) {
  if (publishingDirectories.has(destination)) throw new Error("此扩展正在更新，请稍后重试");
  publishingDirectories.add(destination);
  try { await replaceImportedDirectory(staged, destination); }
  finally { publishingDirectories.delete(destination); }
}

async function replaceImportedDirectory(staged, destination) {
  await fs.mkdir(path.dirname(destination), {recursive: true});
  const backup = destination + ".previous-" + randomUUID();
  let backedUp = false;
  try {
    try { await fs.rename(destination, backup); backedUp = true; }
    catch (error) { if (error.code !== "ENOENT") throw error; }
    await fs.rename(staged, destination);
  } catch (error) {
    if (backedUp) await fs.rename(backup, destination);
    throw error;
  }
  if (backedUp) {
    try { await fs.rm(backup, {recursive: true, force: true}); }
    catch (error) { throw new Error("扩展已安装，但旧版本清理失败，请检查扩展目录", {cause: error}); }
  }
}

function parseGitHubUrl(rawUrl) {
  const u = new URL(String(rawUrl || "").trim());
  if (u.protocol !== "https:" || !/^(?:www\.)?github\.com$/i.test(u.hostname)) {
    throw new Error("目前仅支持 https://github.com/... 仓库链接");
  }
  const parts = u.pathname.replace(/^\/+|\/+$/g, "").split("/");
  if (parts.length < 2) throw new Error("GitHub 链接格式不完整");
  const owner = parts[0];
  const repo = parts[1].replace(/\.git$/i, "");
  let branch = null;
  let subPath = "";
  if (parts[2] === "tree" || parts[2] === "blob") {
    branch = parts[3] || null;
    subPath = parts.slice(4).join("/");
  }
  return {cloneUrl: `https://github.com/${owner}/${repo}.git`, owner, repo, branch, subPath};
}

/** 从 GitHub 仓库或子路径安全浅克隆导入 SKILL.md。 */
export async function importSkillFromGitHub({url, skillId, env, githubMirrorPrefix}) {
  const {cloneUrl, repo, branch, subPath} = parseGitHubUrl(url);
  const effectiveUrl = githubDownloadUrl(cloneUrl, {githubMirrorPrefix});
  const tmpDir = path.join(EXT_ROOT, `.tmp-skill-${randomUUID()}`);
  const stagedDir = path.join(EXT_ROOT, `.stage-skill-${randomUUID()}`);
  try {
    const args = ["clone", "--depth", "1", ...(branch ? ["--branch", branch] : []), effectiveUrl, tmpDir];
    await execFileAsync("git", args, {timeout: 90_000, env: {...(env || process.env), GIT_TERMINAL_PROMPT: "0"}});
    const srcDir = await importSourceDirectory(tmpDir, subPath, true);
    await copySafeDir(srcDir, stagedDir);
    const raw = await fs.readFile(path.join(stagedDir, "SKILL.md"), "utf8");
    const parsed = parseSkillFrontmatter(raw, path.basename(srcDir) || repo);
    const safeId = sanitizeId(skillId || parsed.name || repo);
    const dstDir = path.join(SKILLS_DIR, safeId);
    await publishImportedDirectory(stagedDir, dstDir);
    return {id: safeId, name: parsed.name, description: parsed.description, body: parsed.body, dirPath: dstDir, sourceUrl: url};
  } finally {
    await fs.rm(stagedDir, {recursive: true, force: true});
    await fs.rm(tmpDir, {recursive: true, force: true}).catch(() => {});
  }
}

/** 安装或转换 GitHub 插件仓库（兼容 plugin.json、.claude-plugin/plugin.json、.mcp.json 与 skills/）。 */
export async function importPluginFromGitHub({url, env, githubMirrorPrefix}) {
  const {cloneUrl, repo, branch, subPath} = parseGitHubUrl(url);
  const effectiveUrl = githubDownloadUrl(cloneUrl, {githubMirrorPrefix});
  const tmpDir = path.join(EXT_ROOT, `.tmp-plugin-${randomUUID()}`);
  const stagedDir = path.join(EXT_ROOT, `.stage-plugin-${randomUUID()}`);
  try {
    const args = ["clone", "--depth", "1", ...(branch ? ["--branch", branch] : []), effectiveUrl, tmpDir];
    await execFileAsync("git", args, {timeout: 120_000, env: {...(env || process.env), GIT_TERMINAL_PROMPT: "0"}});
    const rootDir = await importSourceDirectory(tmpDir, subPath);
    await copySafeDir(rootDir, stagedDir);
    const manifestRaw = await readJsonSafe(path.join(stagedDir, "plugin.json"), null)
      || await readJsonSafe(path.join(stagedDir, ".claude-plugin", "plugin.json"), null);
    const mcpRaw = await readJsonSafe(path.join(stagedDir, ".mcp.json"), null);
    const safeId = sanitizeId(manifestRaw?.id || manifestRaw?.name || repo);
    const dstDir = path.join(PLUGINS_DIR, safeId);

    // 扫描插件包内技能
    const skills = [];
    const scannedSkills = await scanSkillsInDir(path.join(stagedDir, "skills"), "plugin");
    for (const sk of scannedSkills) {
      skills.push({id: `${safeId}-${sanitizeId(sk.id)}`, name: sk.name, description: sk.description,
        dirPath: path.join(dstDir, path.relative(stagedDir, sk.dirPath)), pluginId: safeId});
    }
    const rootSkill = await fs.readFile(path.join(stagedDir, "SKILL.md"), "utf8").catch(() => null);
    if (rootSkill && skills.length === 0) {
      const p = parseSkillFrontmatter(rootSkill, safeId);
      skills.push({id: safeId, name: p.name, description: p.description, dirPath: dstDir, pluginId: safeId});
    }

    // 解析插件包内 MCP
    const mcpServers = [];
    if (Array.isArray(manifestRaw?.mcpServers)) {
      for (const m of manifestRaw.mcpServers) {
        if (!m?.id) continue;
        mcpServers.push({...m, id: `${safeId}-${sanitizeId(m.id)}`, pluginId: safeId});
      }
    } else if (mcpRaw?.mcpServers && typeof mcpRaw.mcpServers === "object") {
      for (const [k, v] of Object.entries(mcpRaw.mcpServers)) {
        if (!v || typeof v !== "object") continue;
        mcpServers.push({
          id: `${safeId}-${sanitizeId(k)}`,
          name: k,
          transport: v.url ? "http" : "stdio",
          command: v.command || null,
          args: Array.isArray(v.args) ? v.args : [],
          url: v.url || null,
          env: v.env || {},
          headers: v.headers || {},
          pluginId: safeId,
        });
      }
    }

    await publishImportedDirectory(stagedDir, dstDir);
    return {
      id: safeId,
      name: manifestRaw?.name || repo,
      version: manifestRaw?.version || "1.0.0",
      description: manifestRaw?.description || `从 ${url} 导入的插件包`,
      sourceUrl: url,
      dirPath: dstDir,
      requiredSecrets: Array.isArray(manifestRaw?.requiredSecrets) ? manifestRaw.requiredSecrets : [],
      mcpServers,
      skills,
      commands: Array.isArray(manifestRaw?.commands) ? manifestRaw.commands : [],
    };
  } finally {
    await fs.rm(stagedDir, {recursive: true, force: true});
    await fs.rm(tmpDir, {recursive: true, force: true}).catch(() => {});
  }
}

/** 安装内置插件包（将捆绑的技能落盘到 plugins/<id>/skills/）。 */
export async function installBuiltinPluginFiles({pluginId, skills}) {
  const safeId = sanitizeId(pluginId);
  const dstDir = path.join(PLUGINS_DIR, safeId);
  await fs.mkdir(dstDir, {recursive: true});
  const installedSkills = [];
  for (const sk of (skills || [])) {
    const skId = sanitizeId(sk.id || sk.name);
    const skDir = path.join(dstDir, "skills", skId);
    await fs.mkdir(skDir, {recursive: true});
    await fs.writeFile(path.join(skDir, "SKILL.md"), buildSkillMarkdown(sk.name, sk.description, sk.body), "utf8");
    installedSkills.push({id: `${safeId}-${skId}`, name: sk.name, description: sk.description, dirPath: skDir, pluginId: safeId});
  }
  return {ok: true, dirPath: dstDir, skills: installedSkills};
}

export async function uninstallPluginFiles({pluginId}) {
  const safeId = sanitizeId(pluginId);
  await fs.rm(path.join(PLUGINS_DIR, safeId), {recursive: true, force: true});
  return {ok: true};
}

/**
 * 克隆分身专属扩展投影：仅写入目标分身隔离目录（/opt/solbraid-profiles/<profileId>/），
 * 严禁触碰默认三 Agent 的全局 ~/.codex / ~/.claude / ~/.gemini 目录。
 */
export async function syncProfileExtensions({baseEngineId, profilePaths, registry = {}, secrets = {}}) {
  if (!profilePaths || profilePaths.isBase) throw new Error("syncProfileExtensions 仅用于克隆分身");
  const base = String(baseEngineId || "").toLowerCase();
  const extDir = profilePaths.extensionsDir;
  await fs.mkdir(extDir, {recursive: true, mode: 0o700});
  await fs.writeFile(path.join(extDir, "registry.json"), JSON.stringify(registry || {}, null, 2) + "\n", {mode: 0o600});
  const rulesText = (Array.isArray(registry?.rules) ? registry.rules : [])
    .filter(r => r && r.enabled !== false && typeof r.content === "string" && r.content.trim())
    .map(r => `## ${r.name || r.id || "Rule"}\n\n${r.content.trim()}`)
    .join("\n\n");
  const mdBlock = rulesText ? `${MD_START}\n${rulesText}\n${MD_END}` : "";
  const writeManagedMd = async (filePath) => {
    await fs.mkdir(path.dirname(filePath), {recursive: true});
    let prev = "";
    try { prev = await fs.readFile(filePath, "utf8"); } catch {}
    const stripped = prev.replace(new RegExp(`${MD_START.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}[\\s\\S]*?${MD_END.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}\\n?`, "g"), "").trim();
    const next = [stripped, mdBlock].filter(Boolean).join("\n\n");
    await fs.writeFile(filePath, next ? next + "\n" : "", "utf8");
  };
  const servers = (Array.isArray(registry?.mcpServers) ? registry.mcpServers : []).filter(s => s && s.enabled !== false);
  const resolveEnv = (s) => {
    const out = {...(s.env || {})};
    const bucket = secrets?.[s.id] || {};
    for (const [k, v] of Object.entries(bucket)) out[k] = String(v);
    return out;
  };
  if (base === "codex") {
    await writeManagedMd(path.join(profilePaths.codexHome, "AGENTS.md"));
    const cfgPath = path.join(profilePaths.codexHome, "config.toml");
    let prev = "";
    try { prev = await fs.readFile(cfgPath, "utf8"); } catch {}
    const stripped = prev.replace(new RegExp(`${TOML_START.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}[\\s\\S]*?${TOML_END.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}\\n?`, "g"), "").trim();
    const lines = [];
    if (servers.length) {
      lines.push(TOML_START);
      for (const s of servers) {
        const key = tomlKey(s.id || s.name || "mcp");
        lines.push(`[mcp_servers.${key}]`);
        if (s.url) lines.push(`url = ${tomlString(s.url)}`);
        else if (s.command) {
          lines.push(`command = ${tomlString(s.command)}`);
          if (Array.isArray(s.args) && s.args.length) lines.push(`args = [${s.args.map(tomlString).join(", ")}]`);
        }
        const envObj = resolveEnv(s);
        if (Object.keys(envObj).length) {
          lines.push(`[mcp_servers.${key}.env]`);
          for (const [k, v] of Object.entries(envObj)) lines.push(`${tomlString(k)} = ${tomlString(v)}`);
        }
      }
      lines.push(TOML_END);
    }
    const next = [stripped, lines.join("\n")].filter(Boolean).join("\n\n");
    await fs.mkdir(profilePaths.codexHome, {recursive: true});
    await fs.writeFile(cfgPath, next ? next + "\n" : "", "utf8");
  } else if (base === "claude") {
    await writeManagedMd(path.join(profilePaths.claudeConfigDir, "CLAUDE.md"));
    const claudeJsonPath = profilePaths.claudeJsonFile || path.join(profilePaths.claudeConfigDir, ".claude.json");
    const existingClaudeJson = await readJsonSafe(claudeJsonPath, {});
    const mcpMap = {...(existingClaudeJson?.mcpServers || {})};
    for (const s of servers) {
      const name = String(s.name || s.id || "mcp");
      mcpMap[name] = s.url
        ? {type: s.transport === "sse" ? "sse" : "http", url: s.url, headers: s.headers || {}}
        : {type: "stdio", command: s.command || "", args: Array.isArray(s.args) ? s.args : [], env: resolveEnv(s)};
    }
    await writeJsonAtomic(claudeJsonPath, {...existingClaudeJson, mcpServers: mcpMap}, 0o600);
  } else if (base === "pi") {
    const piDir = profilePaths.piAgentDir || path.join(profilePaths.rootDir || HOME, ".pi", "agent");
    await writeManagedMd(path.join(piDir, "AGENTS.md"));
    const mcpPath = path.join(piDir, "mcp.json");
    const existing = await readJsonSafe(mcpPath, {mcpServers: {}});
    const mcpMap = {...(existing?.mcpServers || {})};
    for (const s of servers) {
      const name = String(s.name || s.id || "mcp");
      mcpMap[name] = s.url
        ? {url: s.url, headers: s.headers || {}, exposure: "direct"}
        : {command: s.command || "", args: Array.isArray(s.args) ? s.args : [], env: resolveEnv(s), exposure: "direct"};
    }
    await writeJsonAtomic(mcpPath, {...existing, mcpServers: mcpMap}, 0o600);
  } else {
    await writeManagedMd(path.join(profilePaths.geminiDir, "config", "GEMINI.md"));
    const mcpPath = path.join(profilePaths.geminiDir, "config", "mcp_config.json");
    const existing = await readJsonSafe(mcpPath, {mcpServers: {}});
    const mcpMap = {...(existing?.mcpServers || {})};
    for (const s of servers) {
      const name = String(s.name || s.id || "mcp");
      mcpMap[name] = s.url
        ? {serverUrl: s.url, headers: s.headers || {}}
        : {command: s.command || "", args: Array.isArray(s.args) ? s.args : [], env: resolveEnv(s)};
    }
    await fs.mkdir(path.dirname(mcpPath), {recursive: true});
    await fs.writeFile(mcpPath, JSON.stringify({...existing, mcpServers: mcpMap}, null, 2) + "\n", {mode: 0o600});
  }
  return {ok: true, profileId: profilePaths.id, mcpCount: servers.length};
}

function baseEngineIdOf(agentId) {
  const id = String(agentId || "").trim().toLowerCase();
  if (id === "codex" || id.startsWith("cx_")) return "codex";
  if (id === "claude" || id.startsWith("cc_")) return "claude";
  if (id === "antigravity" || id.startsWith("ag_")) return "antigravity";
  if (id === "pi" || id.startsWith("pi_")) return "pi";
  return id;
}

async function scanNativeSkillsDir(dirPath, source, seenPaths) {
  const out = [];
  const entries = await fs.readdir(dirPath, {withFileTypes: true}).catch(() => []);
  for (const e of entries) {
    if (!e.isDirectory() && !e.isSymbolicLink()) continue;
    const full = path.join(dirPath, e.name);
    const skillMd = path.join(full, "SKILL.md");
    const real = await fs.realpath(skillMd).catch(() => skillMd);
    if (seenPaths.has(real)) continue;
    try {
      const raw = await fs.readFile(skillMd, "utf8");
      const parsed = parseSkillFrontmatter(raw, e.name);
      seenPaths.add(real);
      const isSolbraidManaged = e.name.startsWith("solbraid-");
      out.push({
        id: e.name,
        name: parsed.name || e.name,
        description: parsed.description || "",
        path: skillMd,
        dirPath: full,
        source: isSolbraidManaged ? "managed" : source,
        enabled: true,
        managedId: null,
        toggleable: false,
      });
    } catch {}
  }
  return out;
}

function collectHooksFromClaudeStyle(hooksObj, sourceLabel) {
  const out = [];
  if (!hooksObj || typeof hooksObj !== "object" || Array.isArray(hooksObj)) return out;
  for (const [event, groups] of Object.entries(hooksObj)) {
    if (!Array.isArray(groups)) continue;
    for (const g of groups) {
      const matcher = String(g?.matcher || "*");
      const list = Array.isArray(g?.hooks) ? g.hooks : (g?.command ? [g] : []);
      for (const h of list) {
        const cmd = String(h?.command || "").trim();
        if (!cmd) continue;
        out.push({
          name: matcher && matcher !== "*" ? `${event} · ${matcher}` : event,
          event,
          matcher,
          command: cmd,
          enabled: h?.enabled !== false,
          source: sourceLabel,
        });
      }
    }
  }
  return out;
}

/**
 * 统一检查任意内置 Agent（Codex / Claude Code / Antigravity / Pi 及其克隆）的
 * 原生与托管技能、MCP 服务器、Hooks 以及 Pi 扩展/包/提示词模板清单。
 */
export async function inspectAgentEcosystem({agentId, cwd = "", home = HOME} = {}) {
  const base = baseEngineIdOf(agentId);
  const registry = await readJsonSafe(REGISTRY_FILE, {mcpServers: [], skills: [], plugins: [], instructions: [], subagents: [], hooks: []});
  const effectiveCwd = normalizeProjectDir(cwd);
  const enabledPlugins = new Set((registry.plugins || []).filter(p => p && p.enabled !== false).map(p => p.id));

  // 1. 汇总托管技能 + Agent 原生/内置/工作区技能（按规范路径去重）
  const skills = [];
  const seenSkillPaths = new Set();
  for (const sk of (registry.skills || [])) {
    if (!sk || !sk.id) continue;
    if (!matchesTarget(sk.targets, base)) continue;
    if (sk.scope && sk.scope !== "global" && effectiveCwd && !matchesScope(sk.scope, effectiveCwd)) continue;
    const skillMd = sk.dirPath ? path.join(sk.dirPath, "SKILL.md") : "";
    const real = skillMd ? await fs.realpath(skillMd).catch(() => skillMd) : "";
    if (real) seenSkillPaths.add(real);
    const activeByPlugin = !sk.pluginId || enabledPlugins.has(sk.pluginId);
    skills.push({
      id: sk.id,
      name: sk.name || sk.id,
      description: sk.description || "",
      path: skillMd,
      dirPath: sk.dirPath || "",
      source: sk.pluginId ? "plugin" : "managed",
      enabled: sk.enabled !== false && activeByPlugin,
      managedId: sk.id,
      toggleable: true,
    });
  }

  const nativeRoots = [];
  if (base === "claude") {
    nativeRoots.push({dir: path.join(home, ".claude", "skills"), source: "user"});
    if (effectiveCwd) nativeRoots.push({dir: path.join(effectiveCwd, ".claude", "skills"), source: "workspace"});
  } else if (base === "antigravity") {
    nativeRoots.push({dir: path.join(home, ".gemini", "config", "skills"), source: "user"});
    nativeRoots.push({dir: path.join(home, ".gemini", "antigravity-cli", "builtin", "skills"), source: "builtin"});
    nativeRoots.push({dir: path.join(home, ".agents", "skills"), source: "user"});
    if (effectiveCwd) {
      nativeRoots.push({dir: path.join(effectiveCwd, ".gemini", "skills"), source: "workspace"});
      nativeRoots.push({dir: path.join(effectiveCwd, ".agents", "skills"), source: "workspace"});
    }
  } else if (base === "pi") {
    nativeRoots.push({dir: path.join(home, ".pi", "agent", "skills"), source: "user"});
    nativeRoots.push({dir: path.join(home, ".agents", "skills"), source: "user"});
    if (effectiveCwd) {
      nativeRoots.push({dir: path.join(effectiveCwd, ".pi", "skills"), source: "workspace"});
      nativeRoots.push({dir: path.join(effectiveCwd, ".agents", "skills"), source: "workspace"});
    }
  } else if (base === "codex") {
    nativeRoots.push({dir: path.join(home, ".agents", "skills"), source: "user"});
    nativeRoots.push({dir: path.join(home, ".codex", "skills"), source: "user"});
    if (effectiveCwd) {
      nativeRoots.push({dir: path.join(effectiveCwd, ".codex", "skills"), source: "workspace"});
      nativeRoots.push({dir: path.join(effectiveCwd, ".agents", "skills"), source: "workspace"});
    }
  }
  for (const r of nativeRoots) {
    const found = await scanNativeSkillsDir(r.dir, r.source, seenSkillPaths);
    skills.push(...found);
  }

  // 2. MCP 服务器清单（读取原生配置文件 + 资源库投影）
  const mcpServers = [];
  const seenMcp = new Set();
  const pushMcp = (name, info) => {
    const k = String(name || "").trim();
    if (!k || seenMcp.has(k)) return;
    seenMcp.add(k);
    mcpServers.push({name: k, ...info});
  };
  if (base === "antigravity") {
    const cfg = await readJsonSafe(path.join(home, ".gemini", "config", "mcp_config.json"), {});
    for (const [name, entry] of Object.entries(cfg?.mcpServers || {})) {
      if (!entry || typeof entry !== "object") continue;
      pushMcp(name, {
        transport: entry.serverUrl || entry.url ? "http" : "stdio",
        target: entry.serverUrl || entry.url || [entry.command, ...(entry.args || [])].filter(Boolean).join(" "),
        enabled: entry.disabled !== true,
        source: name.startsWith("solbraid_") ? "managed" : "native",
      });
    }
  } else if (base === "pi") {
    const piFiles = [
      {file: path.join(home, ".pi", "agent", "mcp.json"), source: "global"},
      ...(effectiveCwd ? [{file: path.join(effectiveCwd, ".pi", "mcp.json"), source: "project"}] : []),
    ];
    for (const pf of piFiles) {
      const cfg = await readJsonSafe(pf.file, {});
      for (const [name, entry] of Object.entries(cfg?.mcpServers || {})) {
        if (!entry || typeof entry !== "object") continue;
        pushMcp(name, {
          transport: entry.url ? "http" : "stdio",
          target: entry.url || [entry.command, ...(entry.args || [])].filter(Boolean).join(" "),
          enabled: entry.exposure !== "hidden" && entry.disabled !== true,
          exposure: String(entry.exposure || "codemode"),
          source: name.startsWith("solbraid_") ? "managed" : pf.source,
        });
      }
    }
  }
  for (const srv of (registry.mcpServers || [])) {
    if (!srv || !matchesTarget(srv.targets, base)) continue;
    pushMcp(srv.name || srv.id, {
      transport: srv.transport || (srv.url ? "http" : "stdio"),
      target: srv.url || [srv.command, ...(srv.args || [])].filter(Boolean).join(" "),
      enabled: srv.enabled !== false,
      managedId: srv.id,
      source: "managed",
    });
  }

  // 3. Hooks 清单
  const hooks = [];
  if (base === "claude") {
    const s = await readJsonSafe(path.join(home, ".claude", "settings.json"), {});
    hooks.push(...collectHooksFromClaudeStyle(s?.hooks, "global"));
    if (effectiveCwd) {
      const ps = await readJsonSafe(path.join(effectiveCwd, ".claude", "settings.json"), {});
      hooks.push(...collectHooksFromClaudeStyle(ps?.hooks, "project"));
    }
  } else if (base === "antigravity") {
    const agyHooks = await readJsonSafe(path.join(home, ".gemini", "config", "hooks.json"), {});
    for (const [groupName, groupVal] of Object.entries(agyHooks || {})) {
      if (!groupVal || typeof groupVal !== "object" || Array.isArray(groupVal)) continue;
      if (groupName === "hooks") {
        hooks.push(...collectHooksFromClaudeStyle(groupVal, "global"));
        continue;
      }
      const groupEnabled = groupVal.enabled !== false;
      for (const [ev, entries] of Object.entries(groupVal)) {
        if (ev === "enabled" || !Array.isArray(entries)) continue;
        for (const item of entries) {
          const list = Array.isArray(item?.hooks) ? item.hooks : [item];
          const matcher = String(item?.matcher || "*");
          for (const h of list) {
            const cmd = String(h?.command || "").trim();
            if (!cmd) continue;
            hooks.push({
              name: `${groupName} · ${ev}${matcher && matcher !== "*" ? ` · ${matcher}` : ""}`,
              event: ev,
              matcher,
              command: cmd,
              enabled: groupEnabled && h?.enabled !== false,
              source: groupName === "solbraid-managed" ? "managed" : "native",
            });
          }
        }
      }
    }
  } else if (base === "codex") {
    const cHooks = await readJsonSafe(path.join(home, ".codex", "hooks.json"), {});
    hooks.push(...collectHooksFromClaudeStyle(cHooks?.hooks, "global"));
  }
  for (const hk of (registry.hooks || [])) {
    if (!hk || !matchesTarget(hk.targets, base)) continue;
    const dup = hooks.some(x => x.event === hk.event && x.command === hk.command);
    if (!dup) {
      hooks.push({
        name: hk.name || hk.event || "Hook",
        event: hk.event || "PreToolUse",
        matcher: hk.matcher || "*",
        command: hk.command || "",
        enabled: hk.enabled !== false,
        source: "managed",
      });
    }
  }

  // 4. Pi 原生扩展包（settings.json packages）、本地扩展（extensions/）与提示词模板（prompts/）
  const piPackages = [];
  const piExtensions = [];
  const piPrompts = [];
  if (base === "pi") {
    const settingsTargets = [
      {file: path.join(home, ".pi", "agent", "settings.json"), scope: "global"},
      ...(effectiveCwd ? [{file: path.join(effectiveCwd, ".pi", "settings.json"), scope: "project"}] : []),
    ];
    for (const st of settingsTargets) {
      const cfg = await readJsonSafe(st.file, {});
      for (const pkg of (Array.isArray(cfg?.packages) ? cfg.packages : [])) {
        if (typeof pkg === "string" && pkg.trim()) {
          piPackages.push({source: pkg.trim(), scope: st.scope, enabled: true});
        } else if (pkg && typeof pkg === "object" && typeof pkg.source === "string" && pkg.source.trim()) {
          piPackages.push({source: pkg.source.trim(), scope: st.scope, enabled: pkg.enabled !== false});
        }
      }
    }
    const extDirs = [
      {dir: path.join(home, ".pi", "agent", "extensions"), scope: "global"},
      ...(effectiveCwd ? [{dir: path.join(effectiveCwd, ".pi", "extensions"), scope: "project"}] : []),
    ];
    for (const ed of extDirs) {
      const items = await fs.readdir(ed.dir, {withFileTypes: true}).catch(() => []);
      for (const e of items) {
        if (e.name.startsWith(".")) continue;
        if (e.isDirectory() || /\.(ts|tsx|js|mjs|cjs)$/i.test(e.name)) {
          piExtensions.push({name: e.name, path: path.join(ed.dir, e.name), scope: ed.scope});
        }
      }
    }
    const promptDirs = [
      {dir: path.join(home, ".pi", "agent", "prompts"), scope: "global"},
      ...(effectiveCwd ? [{dir: path.join(effectiveCwd, ".pi", "prompts"), scope: "project"}] : []),
    ];
    for (const pd of promptDirs) {
      const items = await fs.readdir(pd.dir, {withFileTypes: true}).catch(() => []);
      for (const e of items) {
        if (!e.isFile() || !/\.md$/i.test(e.name)) continue;
        const full = path.join(pd.dir, e.name);
        const raw = await fs.readFile(full, "utf8").catch(() => "");
        const parsed = parseSkillFrontmatter(raw, e.name.replace(/\.md$/i, ""));
        piPrompts.push({name: e.name.replace(/\.md$/i, ""), description: parsed.description || "", path: full, scope: pd.scope});
      }
    }
  }

  return {
    agentId: String(agentId || base),
    baseEngineId: base,
    skills,
    mcpServers,
    hooks,
    piPackages,
    piExtensions,
    piPrompts,
  };
}
