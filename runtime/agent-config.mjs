import {legacyName} from "./agent-migration.mjs";
import fs from "node:fs/promises";
import {constants} from "node:fs";
import path from "node:path";
import {createHash, randomBytes} from "node:crypto";
import {computeAgentControlFingerprint, readLaunchControlSync, readProfileLaunchSync} from "./agent-control.mjs";
import {resolveProfilePaths} from "./profile-manager.mjs";
import toml from "./vendor-smol-toml.cjs";
import {resolveSafeHomePath} from "./safe-file-io.mjs";

// smol-toml 1.4.2, vendored from npm; license shipped alongside the parser.
const SPECS = {
  codex: {
    global: [".codex/config.toml", ".codex/SYSTEM.md", ".codex/AGENTS.md", ".codex/AGENTS.override.md", ".codex/rules/default.rules", ".codex/hooks.json"],
    project: [".codex/config.toml", ".codex/hooks.json", "AGENTS.md", "AGENTS.override.md"],
    dirs: [".codex/agents", ".codex/rules", ".codex/prompts", ".codex/skills", ".codex/plugins", ".agents/skills"],
  },
  claude: {
    global: [".claude/settings.json", ".claude/SYSTEM.md", ".claude/CLAUDE.md", ".claude/keybindings.json", ".claude.json"],
    project: [".claude/settings.json", ".claude/settings.local.json", ".mcp.json", "CLAUDE.md", "CLAUDE.local.md", ".claude/CLAUDE.md"],
    dirs: [".claude/agents", ".claude/rules", ".claude/commands", ".claude/hooks", ".claude/skills", ".claude/output-styles", ".claude/plugins"],
  },
  antigravity: {
    global: [
      ".gemini/antigravity-cli/settings.json",
      ".gemini/config/config.json",
      ".gemini/config/mcp_config.json",
      ".gemini/config/hooks.json",
      ".gemini/SYSTEM.md",
      ".gemini/config/GEMINI.md",
      ".gemini/config/skills.json",
      ".gemini/config/plugins.json",
      ".gemini/config/rules.json",
      ".gemini/settings.json",
    ],
    project: [".gemini/settings.json", ".agents/hooks.json", "GEMINI.md", "AGENTS.md", ".agents/rules/GEMINI.md"],
    dirs: [
      ".gemini/config/skills",
      ".gemini/config/plugins",
      ".gemini/antigravity-cli/agents",
      ".gemini/agents",
      ".gemini/commands",
      ".agents/rules",
      ".agents/workflows",
      ".agents/plugins",
      ".gemini/skills",
      ".agents/skills",
    ],
  },
  pi: {
    global: [
      ".pi/agent/settings.json",
      ".pi/agent/models.json",
      ".pi/agent/mcp.json",
      ".pi/agent/keybindings.json",
      ".pi/agent/AGENTS.md",
      ".pi/agent/AGENTS.override.md",
      ".pi/agent/SYSTEM.md",
      ".pi/agent/APPEND_SYSTEM.md",
    ],
    project: [".pi/settings.json", ".pi/mcp.json", "AGENTS.md", "AGENTS.override.md"],
    dirs: [
      ".pi/agent/extensions",
      ".pi/agent/skills",
      ".pi/agent/prompts",
      ".pi/agent/themes",
      ".pi/extensions",
      ".pi/skills",
      ".pi/prompts",
      ".agents/skills",
    ],
  },
  omp: {
    global: [
      ".omp/agent/config.yml",
      ".omp/agent/config.yaml",
      ".omp/agent/models.yml",
      ".omp/agent/models.yaml",
      ".omp/agent/mcp.json",
      ".omp/agent/settings.json",
      ".omp/agent/AGENTS.md",
      ".omp/agent/RULES.md",
      ".omp/agent/SYSTEM.md",
      ".omp/agent/SYSTEM_TEMPLATE.md",
      ".omp/agent/APPEND_SYSTEM.md",
    ],
    project: [
      ".omp/config.yml",
      ".omp/config.yaml",
      ".omp/models.yml",
      ".omp/models.yaml",
      ".omp/mcp.json",
      "AGENTS.md",
      ".omp/AGENTS.md",
      ".omp/RULES.md",
      ".omp/SYSTEM.md",
      ".omp/SYSTEM_TEMPLATE.md",
      ".omp/APPEND_SYSTEM.md",
    ],
    dirs: [
      ".omp/agent/agents",
      ".omp/agent/skills",
      ".omp/agent/commands",
      ".omp/agent/extensions",
      ".omp/agent/hooks",
      ".omp/agent/prompts",
      ".omp/agent/themes",
      ".omp/agents",
      ".omp/skills",
      ".omp/commands",
      ".omp/extensions",
      ".omp/hooks",
      ".omp/prompts",
      ".omp/themes",
      ".agents/skills",
    ],
  },
  opencode2: {
    global: [
      ".config/opencode/opencode.json",
      ".config/opencode/opencode.jsonc",
      ".config/opencode/AGENTS.md",
    ],
    project: [
      "opencode.json",
      "opencode.jsonc",
      ".opencode/opencode.json",
      ".opencode/opencode.jsonc",
      "AGENTS.md",
    ],
    dirs: [
      ".config/opencode/agents",
      ".config/opencode/commands",
      ".config/opencode/skills",
      ".config/opencode/plugins",
      ".opencode/agents",
      ".opencode/commands",
      ".opencode/skills",
      ".opencode/plugins",
      ".agents/skills",
    ],
  },
};

const AGENT_ID_ALIASES = {opencode: "opencode2"};

function canonicalAgentId(agentId) {
  const id = String(agentId || "").trim();
  return AGENT_ID_ALIASES[id] || id;
}

function resolveAgentSpecId(agentId) {
  const id = canonicalAgentId(agentId);
  if (SPECS[id]) return id;
  if (id.startsWith("cx_")) return "codex";
  if (id.startsWith("cc_") || id.startsWith("cl_")) return "claude";
  if (id.startsWith("ag_")) return "antigravity";
  if (id.startsWith("pi_")) return "pi";
  if (id.startsWith("oc_")) return "opencode2";
  if (id.startsWith("omp_")) return "omp";
  return id;
}
const MAX_BYTES = 1024 * 1024;
const locks = new Map();
const digest = value => createHash("sha256").update(value).digest("hex");
// Android can give two equal-length writes the same mtime and ctime.
// Hash editable text within the editor limit, never following a substituted link.
async function readChecked(file, stat) {
  let handle;
  try {
    handle = await fs.open(file, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
    const current = await handle.stat({bigint: true});
    if (!current.isFile() || current.dev !== stat.dev || current.ino !== stat.ino || current.size !== stat.size) {
      throw new Error("配置文件已变化，请重新检查");
    }
    const bytes = Buffer.alloc(Number(stat.size));
    let offset = 0;
    while (offset < bytes.length) {
      const {bytesRead} = await handle.read(bytes, offset, bytes.length - offset);
      if (!bytesRead) throw new Error("配置文件已变化，请重新检查");
      offset += bytesRead;
    }
    return bytes;
  } finally {
    await handle?.close();
  }
}
async function fileRevision(file, stat) {
  const metadata = [String(stat.mtimeNs), String(stat.ctimeNs), Number(stat.size)];
  if (stat.size > MAX_BYTES) return metadata;
  try { return digest(await readChecked(file, stat)); }
  catch (error) {
    if (error.code === "EACCES" || error.code === "EPERM") return metadata;
    throw error;
  }
}
// TOML table order is immaterial. Preserve ordered values such as command arguments.
function encode(value) {
  return JSON.stringify(value, (_, v) => {
    if (typeof v === "bigint") return String(v);
    if (v && typeof v === "object" && !Array.isArray(v)) {
      return Object.fromEntries(Object.keys(v).sort().map(key => [key, v[key]]));
    }
    return v;
  });
}

async function readMarker(file, limit) {
  const stat = await fs.lstat(file, {bigint:true});
  if (!stat.isFile() || stat.size > limit) throw new Error("运行标记无效");
  return {stat, text:(await readChecked(file, stat)).toString("utf8")};
}

async function runningInstance(prefix, codex) {
  if (!codex) return {started:await fs.stat(prefix + ".pid").then(s => s.mtimeMs, () => 0)};
  const marker = await readMarker(prefix + ".pid", 32).catch(() => null);
  if (!marker || !/^\d+$/.test(marker.text.trim())) return {started:0};
  const pid = Number(marker.text);
  const launch = await readMarker(prefix + ".revision", 1024).then(m => JSON.parse(m.text)).catch(() => null);
  if (launch?.pid === pid && Number.isSafeInteger(launch.started) && /^[a-f0-9]{32}$/.test(launch.generation) &&
      [launch.startup, launch.tools].every(hash => /^[a-f0-9]{64}$/.test(hash))) {
    const {started, generation, startup, tools} = launch;
    return {started, generation, baseline:{startup, tools}};
  }
  // A mux kept alive across an app upgrade may predate launch digests.
  const {mtimeNs, ino} = marker.stat;
  return {started:Number(marker.stat.mtimeMs), generation:digest([prefix, pid, ino, mtimeNs].join(":"))};
}
function stripJsonc(text) {
  let out = "";
  let inString = false;
  let escaped = false;
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    const next = text[i + 1];
    if (inString) {
      out += ch;
      if (escaped) escaped = false;
      else if (ch === "\\") escaped = true;
      else if (ch === "\"") inString = false;
      continue;
    }
    if (ch === "\"") {
      inString = true;
      out += ch;
    } else if (ch === "/" && next === "/") {
      i += 1;
      while (i + 1 < text.length && text[i + 1] !== "\n") i += 1;
    } else if (ch === "/" && next === "*") {
      i += 1;
      while (i + 1 < text.length && !(text[i] === "*" && text[i + 1] === "/")) i += 1;
      i += 1;
    } else {
      out += ch;
    }
  }
  return out.replace(/,\s*([}\]])/g, "$1");
}

const formatOf = file => file.endsWith(".toml") ? "toml" : file.endsWith(".json") ? "json" : "text";
const pointer = keys => "/" + keys.map(k => k.replace(/~/g, "~0").replace(/\//g, "~1")).join("/");
function parse(content, format) {
  const data = format === "toml" ? toml.parse(content) : JSON.parse(stripJsonc(content));
  if (!data || typeof data !== "object" || Array.isArray(data)) throw new Error("配置根节点必须为对象");
  return data;
}
function literal(value, format) {
  if (format !== "toml") return JSON.stringify(value);
  if (value instanceof Date) return value.toISOString();
  if (typeof value === "number") return Number.isNaN(value) ? "nan" : value === Infinity ? "inf" : value === -Infinity ? "-inf" : String(value);
  if (typeof value === "bigint") return String(value);
  if (Array.isArray(value)) return `[${value.map(v => literal(v, format)).join(", ")}]`;
  if (value && typeof value === "object") return `{${Object.entries(value).map(([k, v]) => `${JSON.stringify(k)} = ${literal(v, format)}`).join(", ")}}`;
  return JSON.stringify(value);
}
function fieldsOf(value, keys = [], out = [], format = "json") {
  for (const [key, val] of Object.entries(value)) {
    const next = [...keys, key];
    if (val && typeof val === "object" && !Array.isArray(val) && !(val instanceof Date) && Object.keys(val).length) fieldsOf(val, next, out, format);
    else out.push({pointer: pointer(next), kind: typeof val === "string" ? "string" : typeof val === "boolean" ? "boolean" : "literal",
      value: typeof val === "string" ? val : literal(val, format)});
  }
  return out;
}

// Only the user's own file may supply commands to the SDK. Project .mcp.json stays
// under the CLI's project trust and approval checks.
export async function claudeSessionMcp({home, profilesRoot, agentId, cwd, control, loadManaged}) {
  if (agentId !== "claude" && !/^(cc|cl)_[a-z0-9_-]{1,29}$/.test(agentId)) throw new Error("无效的 Claude 实例");
  const profile = resolveProfilePaths(agentId, {baseHome:home, profilesRoot});
  const injections = control?.enabled ? control.injections || {} : {};
  const sources = injections.claudeStrictMcpConfig === true ? [] :
    injections.claudeSettingSources ?? ["user", "local", "project"];
  const file = profile.claudeJsonFile;
  let data = {};
  if (sources.length) {
    try {
      if (await fs.realpath(file) !== file) throw new Error();
      const stat = await fs.lstat(file);
      if (!stat.isFile() || stat.size > 8 * MAX_BYTES) throw new Error();
      data = parse(await fs.readFile(file, "utf8"), "json");
    } catch (error) {
      if (error.code !== "ENOENT") throw new Error("无法读取 Claude 的 MCP 配置");
    }
  }
  const local = cwd ? data.projects?.[cwd] : null;
  const disabled = new Set([data.disabledMcpServers, local?.disabledMcpServers].filter(Array.isArray).flat());
  const definitions = {
    ...(sources.includes("user") && data.mcpServers),
    ...(sources.includes("local") && local?.mcpServers),
  };
  const servers = {};
  for (const [name, value] of Object.entries(definitions)) {
    if (!name.trim() || ["galiais", "galiais_plugin_ctl", legacyName + "_plugin_ctl", "__proto__", "constructor", "prototype"].includes(name) ||
        disabled.has(name) || value?.enabled === false || value?.disabled === true) continue;
    if ((!value?.type || value.type === "stdio") && typeof value?.command === "string" && value.command.trim()) {
      servers[name] = {type:"stdio", command:value.command, args:Array.isArray(value.args) ? value.args.map(String) : [],
        ...(value.env && {env:value.env})};
    } else if (["http", "sse"].includes(value?.type) && typeof value.url === "string" && /^https?:\/\//i.test(value.url)) {
      servers[name] = {type:value.type, url:value.url, ...(value.headers && {headers:value.headers})};
    } else {
      throw new Error(`无法重载 MCP 服务 ${name}`);
    }
  }
  if (profile.isBase && loadManaged) {
    for (const [name, value] of Object.entries(await loadManaged(cwd))) {
      if (!disabled.has(name)) servers[name] = value;
    }
  }
  return {servers, disabled, project:sources.includes("project")};
}

export function createAgentConfigStore(home, {
  profilesRoot = process.env.GALIAIS_PROFILES_ROOT || "/opt/galiais-profiles", loadClaudeManaged,
  muxDir = process.env.GALIAIS_MUX_DIR || path.join(home, ".galiais", "mux"),
} = {}) {
  // Projects are opened lazily. Keep the first observation for this backend only.
  const observed = new Map();
  function compare(scope, current, baseline) {
    const previous = baseline ?? observed.get(scope);
    if (!previous) {
      if (observed.size >= 128) observed.delete(observed.keys().next().value);
      observed.set(scope, current);
      return current;
    }
    return {
      ...current,
      newerConfig: previous.newerConfig || previous.startup !== current.startup,
      newerSkills: previous.newerSkills || previous.tools !== current.tools,
    };
  }

  async function location(params, scope) {
    const id = String(params.agentId || "");
    const canonicalId = canonicalAgentId(id);
    const engine = resolveAgentSpecId(id);
    if (!Object.hasOwn(SPECS, engine) || (canonicalId !== engine && !/^(cx|cc|cl|ag|pi|oc|omp)_[a-z0-9_-]{1,29}$/.test(canonicalId))) {
      throw new Error("无效的 Agent");
    }
    if (scope === "project" || canonicalId === engine) {
      const base = scope === "project" ? await resolveSafeHomePath(params.cwd, {allowedRoot: home}) : home;
      return {base, locate: name => path.join(base, name)};
    }
    const profile = resolveProfilePaths(id, {baseHome: home, profilesRoot: await fs.realpath(profilesRoot)});
    const base = profile.root;
    if (await fs.realpath(base) !== base) throw new Error("分身目录无效");
    const roots = [
      [".codex", profile.codexHome], [".claude", profile.claudeConfigDir],
      [".claude.json", profile.claudeJsonFile], [".pi/agent", profile.piAgentDir],
      [".config/opencode", profile.openCodeConfigDir], [".omp/agent", profile.ompAgentDir],
      [".gemini", profile.geminiDir],
    ];
    return {base, locate(name) {
      const prefix = roots.find(([key]) => name === key || name.startsWith(key + "/"));
      return prefix ? path.join(prefix[1], name.slice(prefix[0].length)) : path.join(profile.home, name);
    }};
  }

  // Return digests and enabled server names only. Never return file bodies or credentials.
  async function revision(params, captureSignal) {
    const id = canonicalAgentId(params.agentId);
    const engine = resolveAgentSpecId(id);
    const global = await location(params, "global");
    const spec = SPECS[engine];
    const launch = readProfileLaunchSync(id, {profilesRoot});
    const control = readLaunchControlSync(id, {home}, launch);
    const servers = new Set();
    const claude = engine === "claude" ? await claudeSessionMcp({
      home, profilesRoot, agentId:id, cwd:params.cwd, control, loadManaged:loadClaudeManaged,
    }) : null;
    const key = id === engine ? id : engine + "-" + id;
    const prefix = path.join(muxDir, key);
    const {started, generation, baseline} = captureSignal ? {started:0} : await runningInstance(prefix, engine === "codex");
    let scanned = 0;
    const managedRoots = ["skills", "plugins", "builtin-skills"].map(dir =>
      path.join(global.base, id === engine ? ".galiais/extensions" : "extensions", dir) + path.sep);
    async function physical(file) {
      try { return await fs.realpath(file) === file; }
      catch (e) {
        if (e.code !== "ENOENT" && e.code !== "ENOTDIR") throw e;
        return false;
      }
    }
    async function scan({base, locate}, scope) {
      const startup = [], mcp = [], skills = [];
      let newerConfig = false, newerSkills = false;
      if (scope === "global") {
        startup.push(computeAgentControlFingerprint(control));
        if (launch) {
          startup.push(digest(encode(launch)));
          if (!baseline && started > 0) newerConfig = (await fs.lstat(path.join(base, "profile.launch.json"))).mtimeMs > started;
        }
        if (claude) {
          mcp.push(["claude", digest(encode(claude.servers))]);
          for (const name of Object.keys(claude.servers)) servers.add(name);
        }
      }
      for (const name of spec[scope]) {
        captureSignal?.throwIfAborted();
        if (name === ".claude.json" || (name === ".mcp.json" && !claude?.project)) continue;
        const file = locate(name);
        if (!await physical(file)) continue;
        const stat = await fs.lstat(file, {bigint:true});
        if (!stat.isFile()) continue;
        const newer = started > 0 && Number(stat.mtimeMs) > started;
        const isCodex = name === ".codex/config.toml";
        const isClaude = name === ".mcp.json";
        const isStandaloneMcp = name === ".pi/agent/mcp.json" || name === ".pi/mcp.json"
          || name === ".omp/agent/mcp.json" || name === ".omp/mcp.json"
          || name === ".gemini/config/mcp_config.json";
        const isOpenCodeCfg = engine === "opencode2" && /(?:^|\/)opencode\.jsonc?$/i.test(name);
        if ((isCodex || isClaude || isStandaloneMcp || isOpenCodeCfg) && stat.size <= MAX_BYTES) {
          const content = (await readChecked(file, stat)).toString("utf8");
          let data;
          try { data = parse(content, formatOf(name)); } catch { /* Track malformed files as text. */ }
          if (data) {
            // config/batchWrite updates the whole file on reconnect. Without a launch
            // digest its mtime cannot date either the user's settings or their MCPs.
            let generated = false;
            if (isCodex && data.model_providers && typeof data.model_providers === "object") {
              for (const wire of Object.keys(data.model_providers)) {
                if (wire === "galiais" || wire === legacyName || wire.startsWith("galiais_")) {
                  delete data.model_providers[wire];
                  generated = true;
                }
              }
              if (!Object.keys(data.model_providers).length) delete data.model_providers;
            }
            const definitions = isCodex ? data.mcp_servers
              : isOpenCodeCfg ? (data.mcp?.servers || data.mcp)
                : data.mcpServers;
            if (definitions && typeof definitions === "object" && Object.keys(definitions).length) {
              mcp.push([file, digest(encode(definitions))]);
              for (const [server, value] of Object.entries(definitions)) {
                if (claude?.disabled.has(server) || value?.enabled === false || value?.disabled === true) servers.delete(server);
                else servers.add(server);
              }
              newerSkills ||= newer && !generated;
            }
            if (isClaude || isStandaloneMcp) continue;
            if (isCodex) delete data.mcp_servers;
            if (isOpenCodeCfg) delete data.mcp;
            if (Object.keys(data).length) {
              startup.push([file, digest(encode(data))]);
              newerConfig ||= newer && !generated;
            }
            continue;
          }
        }
        startup.push([file, await fileRevision(file, stat)]);
        newerConfig ||= newer;
      }
      async function recordSkill(file, identity) {
        const stat = await fs.lstat(file, {bigint:true});
        if (!stat.isFile()) return;
        skills.push([identity, file, await fileRevision(file, stat)]);
        newerSkills ||= started > 0 && Number(stat.mtimeMs) > started;
      }
      async function visit(dir, depth) {
        if (!dir.startsWith(base + path.sep) || !await physical(dir)) return;
        // Codex provisions this directory itself before completing initialization.
        if (scope === "global" && engine === "codex" && dir === locate(".codex/skills/.system")) {
          const marker = path.join(dir, ".codex-system-skills.marker");
          if (await physical(marker) && (await fs.lstat(marker)).isFile()) return;
        }
        const entries = await fs.opendir(dir);
        for await (const entry of entries) {
          captureSignal?.throwIfAborted();
          if (++scanned > 4096) throw new Error("技能目录过大，无法核对变更");
          const file = path.join(dir, entry.name);
          if (entry.isDirectory() && depth < 4 && ![".git", "node_modules"].includes(entry.name)) {
            await visit(file, depth + 1);
          } else if (entry.isSymbolicLink() && entry.name.startsWith("galiais-")) {
            const target = await fs.realpath(file).catch(() => null);
            if (!target || !managedRoots.some(root => target.startsWith(root))) continue;
            const manifest = path.join(target, "SKILL.md");
            if (await physical(manifest)) {
              const link = await fs.lstat(file);
              newerSkills ||= started > 0 && link.mtimeMs > started;
              await recordSkill(manifest, file);
            }
          } else if (entry.isFile() && entry.name === "SKILL.md") {
            await recordSkill(file, file);
          }
        }
      }
      for (const dir of spec.dirs.filter(d => d.endsWith("/skills"))) await visit(locate(dir), 0);
      return {startup, mcp, skills, newerConfig, newerSkills};
    }
    const summary = ({startup, mcp, skills, newerConfig, newerSkills}) => ({
      startup:digest(encode(startup)), tools:digest(encode([mcp, skills.sort()])), newerConfig, newerSkills,
    });
    const files = await scan(global, "global");
    if (captureSignal) return summary(files);
    const project = params.cwd ? await location(params, "project").catch(() => null) : null;
    const local = project && project.base !== global.base ? await scan(project, "project") : null;
    const scopes = {};
    if (generation) {
      scopes.generation = generation;
      scopes.global = compare(generation, summary(files), baseline);
      if (local) scopes.project = compare(generation + ":" + project.base, summary(local));
    }
    const startup = files.startup.concat(local?.startup ?? []);
    const mcp = files.mcp.concat(local?.mcp ?? []);
    const skills = files.skills.concat(local?.skills ?? []);
    const changes = [scopes.global ?? files, scopes.project ?? local];
    return {
      configuration: digest(encode([startup, mcp])),
      startup: digest(encode(startup)), mcp: digest(encode(mcp)),
      skills: digest(encode(skills.sort())), servers: [...servers].sort(),
      newerConfig:changes.some(entry => entry?.newerConfig),
      newerSkills:changes.some(entry => entry?.newerSkills),
      ...scopes,
    };
  }

  async function target(params) {
    const specId = resolveAgentSpecId(params.agentId);
    const spec = SPECS[specId];
    if (!spec) throw new Error("仅支持 Codex、Claude Code、Antigravity、Pi、OMP 和 OpenCode 配置");
    const scope = params.scope === "project" ? "project" : "global";
    const {base, locate} = await location(params, scope);
    if (!(await fs.stat(base)).isDirectory()) throw new Error("项目目录不存在");
    const relative = String(params.file || "").replace(/\\/g, "/");
    if (path.isAbsolute(relative) || relative.split("/").some(p => !p || p === "." || p === "..")) throw new Error("配置路径无效");
    if (!spec[scope].includes(relative) && !spec.dirs.some(dir => relative.startsWith(dir + "/"))) throw new Error("请选择此 Agent 的配置文件、规则、命令、扩展或子代理目录");
    const isHookScript = (relative.startsWith(".claude/hooks/") || relative.startsWith(".codex/hooks/") || relative.startsWith(".agents/hooks/")) && /\.(sh|mjs|js|cjs|py)$/i.test(relative);
    const isPiExtension = (relative.startsWith(".pi/agent/extensions/") || relative.startsWith(".pi/extensions/")) && /\.(ts|tsx|mjs|js|cjs)$/i.test(relative);
    if (!isHookScript && !isPiExtension && !/\.(json|jsonc|toml|md|rules|yaml|yml)$/i.test(relative)) throw new Error("不支持的配置文件类型");
    const file = await resolveSafeHomePath(locate(relative), {allowedRoot: base, allowMissing: true});
    // Do not let a symlink change which configuration the user is editing.
    if (file !== locate(relative)) throw new Error("配置文件是符号链接，请直接编辑其实际路径");
    return {file, format: formatOf(relative), relative, scope};
  }
  async function snapshot(file) {
    try {
      const stat = await fs.stat(file);
      if (!stat.isFile() || stat.size > MAX_BYTES) throw new Error("仅支持 1 MB 以内的文本配置文件");
      const content = await fs.readFile(file, "utf8");
      if (content.includes("\0")) throw new Error("配置文件不是文本");
      return {content, revision: digest(content), exists: true};
    } catch (error) {
      if (error.code !== "ENOENT") throw error;
      return {content: "", revision: "missing", exists: false};
    }
  }
  function describe(content, format, agentId = "", relative = "") {
    if (format === "text") return {fields: [], validation: "文本文件"};
    try {
      const parsed = parse(content, format);
      const warnings = [];
      if (agentId === "codex" && relative.endsWith("config.toml")) {
        const providers = parsed?.model_providers;
        if (providers && typeof providers === "object") {
          for (const [name, cfg] of Object.entries(providers)) {
            if (cfg && typeof cfg === "object" && String(cfg.wire_api || "").toLowerCase() === "chat") {
              warnings.push(`model_providers.${name}.wire_api = "chat" 在 Codex 0.174+ 已移除，请改为 "responses"`);
            }
          }
        }
        if (typeof parsed?.wire_api === "string" && parsed.wire_api.toLowerCase() === "chat") {
          warnings.push(`wire_api = "chat" 在 Codex 0.174+ 已移除，请改为 "responses"`);
        }
        if (Object.hasOwn(parsed, "personality")) {
          warnings.push("personality 已在 Codex 0.174+ 废弃");
        }
        if (Object.hasOwn(parsed, "multi_agent_mode")) {
          warnings.push("multi_agent_mode 已废弃，请改用推理强度 ultra");
        }
      }
      return {
        fields: fieldsOf(parsed, [], [], format),
        validation: warnings.length ? `格式有效，需注意以下问题 · ${warnings.join("、")}` : "格式有效",
        ...(warnings.length ? {warnings} : {}),
      };
    } catch (error) { return {fields: [], validationError: error.message}; }
  }
  function check(content, format) {
    if (typeof content !== "string" || Buffer.byteLength(content) > MAX_BYTES || content.includes("\0")) throw new Error("配置内容必须为 1 MB 以内的文本");
    if (format !== "text") parse(content, format);
  }
  const backupPath = file => path.join(home, ".galiais", "agent-config-backups", digest(file) + ".json");
  async function atomic(file, content) {
    await fs.mkdir(path.dirname(file), {recursive: true, mode: 0o700});
    const tmp = `${file}.${randomBytes(8).toString("hex")}.tmp`;
    try {
      await fs.writeFile(tmp, content, {mode: 0o600, flag: "wx"});
      await fs.rename(tmp, file);
    } finally { await fs.rm(tmp, {force: true}); }
  }
  async function read(params) {
    const t = await target(params);
    const state = await snapshot(t.file);
    if (!state.exists && t.format === "json") state.content = "{}\n";
    const hasBackup = await fs.access(backupPath(t.file)).then(() => true, () => false);
    return {...t, ...state, ...describe(state.content, t.format, resolveAgentSpecId(params.agentId), t.relative), hasBackup};
  }
  return {
    revision: params => revision(params),
    async recordCodexLaunch(agentId) {
      if (resolveAgentSpecId(agentId) !== "codex") throw new Error("无效的 Codex 实例");
      // Leave the mux handshake time for the CLI even with thousands of installed skills.
      const signal = AbortSignal.timeout(1000);
      const {startup, tools} = await revision({agentId}, signal);
      signal.throwIfAborted();
      const key = agentId === "codex" ? agentId : "codex-" + agentId;
      // The mux owns this marker. A backend respawn gets a new generation even if the mux PID stays the same.
      await atomic(path.join(muxDir, key + ".revision"), JSON.stringify({
        pid:process.pid, generation:randomBytes(16).toString("hex"), started:Date.now(), startup, tools,
      }));
    },
    async list(params) {
      const specId = resolveAgentSpecId(params.agentId);
      const spec = SPECS[specId];
      if (!spec) throw new Error("未知 Agent");
      const scope = params.scope === "project" ? "project" : "global";
      const {base, locate} = await location(params, scope);
      const names = new Set(spec[scope]);
      async function walk(dir, depth = 0) {
        if (depth > 5 || names.size >= 300) return;
        const safe = await resolveSafeHomePath(locate(dir), {allowedRoot: base, allowMissing: true});
        for (const entry of await fs.readdir(safe, {withFileTypes: true}).catch(e => { if (e.code === "ENOENT") return []; throw e; })) {
          if (entry.isSymbolicLink()) continue;
          const relative = `${dir}/${entry.name}`;
          if (entry.isDirectory()) await walk(relative, depth + 1);
          else if (
            /\.(json|jsonc|toml|md|rules|yaml|yml)$/i.test(entry.name) ||
            (dir.endsWith("/hooks") && /\.(sh|mjs|js|cjs|py|ts)$/i.test(entry.name)) ||
            ((dir.endsWith("/extensions") || dir.endsWith("/plugins")) && /\.(ts|tsx|mjs|js|cjs)$/i.test(entry.name))
          ) names.add(relative);
          if (names.size >= 300) break;
        }
      }
      for (const dir of spec.dirs) await walk(dir);
      const files = await Promise.all([...names].map(async file => {
        const target = locate(file);
        const exists = await fs.realpath(target).then(async actual =>
          actual === target && (await fs.lstat(target)).isFile(), () => false);
        return {file, exists, format: formatOf(file)};
      }));
      return {files, directories: spec.dirs, scope, base};
    },
    read,
    async validate(params) {
      const t = await target(params);
      check(params.content, t.format);
      return {ok: true, ...describe(params.content, t.format, resolveAgentSpecId(params.agentId), t.relative)};
    },
    async editField(params) {
      const t = await target(params);
      if (t.format === "text") throw new Error("此文件请使用文本编辑");
      check(params.content, t.format);
      const obj = parse(params.content, t.format);
      if (!String(params.pointer || "").startsWith("/")) throw new Error("字段路径以 / 开头，例如 /permissions/allow");
      const keys = params.pointer.slice(1).split("/").map(k => k.replace(/~1/g, "/").replace(/~0/g, "~"));
      if (keys.some(k => ["__proto__", "constructor", "prototype"].includes(k))) throw new Error("无效字段名");
      let parent = obj;
      for (const key of keys.slice(0, -1)) {
        if (!Object.hasOwn(parent, key)) parent[key] = {};
        if (!parent[key] || typeof parent[key] !== "object" || Array.isArray(parent[key])) throw new Error("父字段不是对象");
        parent = parent[key];
      }
      const key = keys.at(-1);
      if (params.remove) delete parent[key];
      else parent[key] = params.kind === "string" ? String(params.value ?? "")
        : t.format === "toml" ? toml.parse(`value = ${params.value}`).value : JSON.parse(params.value);
      const content = t.format === "toml" ? toml.stringify(obj) : JSON.stringify(obj, null, 2) + "\n";
      check(content, t.format);
      return {content, ...describe(content, t.format, resolveAgentSpecId(params.agentId), t.relative)};
    },
    async write(params, restore = false) {
      const t = await target(params);
      const previous = locks.get(t.file) || Promise.resolve();
      const work = previous.catch(() => {}).then(async () => {
        const before = await snapshot(t.file);
        if (params.revision !== before.revision) throw new Error("文件已被其他操作修改，请重新读取后再保存");
        const backup = backupPath(t.file);
        const saved = restore ? JSON.parse(await fs.readFile(backup, "utf8")) : null;
        const content = restore ? saved.content : params.content;
        if (!restore || saved.exists) check(content, t.format);
        await atomic(backup, JSON.stringify(before));
        if (restore && !saved.exists) await fs.rm(t.file, {force: true});
        else await atomic(t.file, content);
        return {...await read(params), saved: true};
      });
      locks.set(t.file, work);
      try { return await work; } finally { if (locks.get(t.file) === work) locks.delete(t.file); }
    },
  };
}

function canonicalizeJson(value) {
  if (value === null || typeof value !== "object") return JSON.stringify(value);
  if (Array.isArray(value)) return `[${value.map(canonicalizeJson).join(",")}]`;
  const keys = Object.keys(value).sort();
  return `{${keys.map(k => `${JSON.stringify(k)}:${canonicalizeJson(value[k])}`).join(",")}}`;
}

export function agyGrantFingerprint(item) {
  return createHash("sha256").update(canonicalizeJson(item)).digest("hex").slice(0, 24);
}

async function readAgyConfigStrict(cfgPath) {
  let raw;
  try {
    raw = await fs.readFile(cfgPath, "utf8");
  } catch (err) {
    if (err?.code === "ENOENT") {
      return {exists: false, raw: "", revision: "missing", cfg: {}};
    }
    throw new Error(`读取 Antigravity 配置文件失败：${err?.message || String(err)}`);
  }
  if (!raw.trim()) {
    throw new Error("Antigravity 配置文件为空或已损坏，已中止操作以防止覆盖配置");
  }
  let parsed;
  try {
    parsed = JSON.parse(raw);
  } catch (err) {
    throw new Error(`Antigravity 配置文件 JSON 解析失败，已中止操作以防止覆盖配置：${err?.message || String(err)}`);
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new Error("Antigravity 配置文件根节点不是有效 JSON 对象，已中止操作");
  }
  return {exists: true, raw, revision: digest(raw), cfg: parsed};
}

function formatAgyGrantsPayload(cfgPath, cfg, revision) {
  const permissions = (cfg?.permissions && typeof cfg.permissions === "object" && !Array.isArray(cfg.permissions))
    ? cfg.permissions
    : {};
  const grantsV2 = Array.isArray(cfg?.grants_v2)
    ? cfg.grants_v2
    : (Array.isArray(cfg?.grantsV2) ? cfg.grantsV2 : []);
  const grantFingerprints = grantsV2.map(item => agyGrantFingerprint(item));
  return {
    path: cfgPath,
    revision,
    permissions,
    grantsV2,
    grantFingerprints,
  };
}

async function writeAgyConfigAtomic(cfgPath, content) {
  await fs.mkdir(path.dirname(cfgPath), {recursive: true, mode: 0o700});
  const tmp = `${cfgPath}.${randomBytes(8).toString("hex")}.tmp`;
  try {
    await fs.writeFile(tmp, content, {mode: 0o600, flag: "wx"});
    await fs.rename(tmp, cfgPath);
  } finally {
    await fs.rm(tmp, {force: true}).catch(() => {});
  }
}

export async function listAgyGrants(cfgPath) {
  const state = await readAgyConfigStrict(cfgPath);
  return formatAgyGrantsPayload(cfgPath, state.cfg, state.revision);
}

export async function revokeAgyGrant(cfgPath, params = {}) {
  const previous = locks.get(cfgPath) || Promise.resolve();
  const work = previous.catch(() => {}).then(async () => {
    const state = await readAgyConfigStrict(cfgPath);
    const expectedRevision = typeof params.expectedRevision === "string" ? params.expectedRevision.trim() : "";
    if (expectedRevision && expectedRevision !== state.revision) {
      throw new Error("权限配置已被其他操作修改，请刷新后重试");
    }
    if (!state.exists) {
      if (params.clearAll === true) {
        return {ok: true, changed: false, ...formatAgyGrantsPayload(cfgPath, {}, "missing")};
      }
      throw new Error("未找到可撤销的持久化权限配置");
    }
    const cfg = state.cfg;
    let changed = false;
    if (params.clearAll === true) {
      if (Object.hasOwn(cfg, "permissions") || Object.hasOwn(cfg, "grants_v2") || Object.hasOwn(cfg, "grantsV2")) {
        delete cfg.permissions;
        delete cfg.grants_v2;
        delete cfg.grantsV2;
        changed = true;
      }
    } else if (typeof params.bucket === "string" && typeof params.rule === "string") {
      const bucket = params.bucket.trim();
      const rule = params.rule.trim();
      if (!bucket || !rule) throw new Error("缺少权限分类或规则内容");
      if (!cfg.permissions || typeof cfg.permissions !== "object" || !Array.isArray(cfg.permissions[bucket])) {
        throw new Error("未找到指定的持久化权限分类");
      }
      const before = cfg.permissions[bucket].length;
      cfg.permissions[bucket] = cfg.permissions[bucket].filter(item => String(item) !== rule);
      if (cfg.permissions[bucket].length === before) {
        throw new Error("未找到指定的持久化权限规则，可能已被撤销");
      }
      changed = true;
    } else if (typeof params.fingerprint === "string" && params.fingerprint.trim()) {
      const targetFp = params.fingerprint.trim();
      const key = Array.isArray(cfg.grants_v2) ? "grants_v2" : (Array.isArray(cfg.grantsV2) ? "grantsV2" : null);
      if (!key) throw new Error("当前不存在可撤销的 V2 授权规则");
      const idx = cfg[key].findIndex(item => agyGrantFingerprint(item) === targetFp);
      if (idx < 0) throw new Error("未找到指定的持久化授权规则，可能已被撤销");
      cfg[key].splice(idx, 1);
      changed = true;
    } else if (typeof params.index === "number" && Number.isInteger(params.index)) {
      const key = Array.isArray(cfg.grants_v2) ? "grants_v2" : (Array.isArray(cfg.grantsV2) ? "grantsV2" : null);
      if (!key) throw new Error("当前不存在可撤销的 V2 授权规则");
      if (params.index < 0 || params.index >= cfg[key].length) {
        throw new Error("持久化授权规则索引越界，请刷新后重试");
      }
      cfg[key].splice(params.index, 1);
      changed = true;
    } else {
      throw new Error("缺少有效的权限撤销目标");
    }
    if (!changed) {
      return {ok: true, changed: false, ...formatAgyGrantsPayload(cfgPath, cfg, state.revision)};
    }
    const nextContent = JSON.stringify(cfg, null, 2) + "\n";
    await writeAgyConfigAtomic(cfgPath, nextContent);
    const nextRevision = digest(nextContent);
    return {ok: true, changed: true, ...formatAgyGrantsPayload(cfgPath, cfg, nextRevision)};
  });
  locks.set(cfgPath, work);
  try {
    return await work;
  } finally {
    if (locks.get(cfgPath) === work) locks.delete(cfgPath);
  }
}
