import {legacyName, currentProfilePath} from "./agent-migration.mjs";
import fs from "node:fs/promises";
import path from "node:path";
import toml from "./vendor-smol-toml.cjs";
import {persistSessionImages, readSessionImage, sessionImagePath, profileSessionDirectory} from "./session-images.mjs";
import {randomUUID} from "node:crypto";
import {resolveSafeHomePath} from "./safe-file-io.mjs";

const BASE_IDS = new Set(["codex", "claude", "antigravity", "pi", "opencode2", "omp"]);
const PREFIXES = {codex: "cx_", claude: "cc_", antigravity: "ag_", pi: "pi_", opencode2: "oc_", omp: "omp_"};
const IMAGE_PLACEHOLDER = new RegExp(String.raw`\[\[(?:galiais|${legacyName})-image:[^\]]+\]\]|\[(?:图片|Image #\d+)\]`, "gi");
const CLONE_ID = /^(cx|cc|cl|ag|pi|oc|omp)_[a-z0-9_-]{1,29}$/;
export function checkProfileEngine(profile, base) {
  if (!BASE_IDS.has(base) || (profile.isBase ? profile.id !== base :
      !CLONE_ID.test(profile.id) || !(profile.id.startsWith(PREFIXES[base]) || base === "claude" && profile.id.startsWith("cl_")))) throw new Error("分身与基础引擎不匹配");
}
const SAFE_ID_RE = /^[a-z0-9][a-z0-9_-]{1,31}$/;

/**
 * 克隆 Agent 分身隔离管理与策略 1 跨环境会话复制引擎。
 * 物理隔离目录：/opt/galiais-profiles/<profileId>（映射到 Android filesDir/ap/<profileId>），
 * 严禁反向写入默认基准三 Agent（codex / claude / antigravity）的任何配置文件或会话。
 */
export function resolveProfilePaths(profileId, {baseHome = process.env.HOME || "/home/agent", profilesRoot = process.env.GALIAIS_PROFILES_ROOT || "/opt/galiais-profiles"} = {}) {
  const id = String(profileId || "").trim().toLowerCase();
  if (!id || BASE_IDS.has(id)) {
    return {
      id: id || "claude",
      isBase: true,
      root: baseHome,
      home: baseHome,
      codexHome: path.join(baseHome, ".codex"),
      claudeConfigDir: path.join(baseHome, ".claude"),
      claudeJsonFile: path.join(baseHome, ".claude.json"),
      geminiDir: path.join(baseHome, ".gemini"),
      piAgentDir: path.join(baseHome, ".pi", "agent"),
      openCodeConfigDir: path.join(baseHome, ".config", "opencode"),
      ompAgentDir: path.join(baseHome, ".omp", "agent"),
      xdgConfigHome: path.join(baseHome, ".config"),
      extensionsDir: path.join(baseHome, ".galiais", "extensions"),
      sessionsDir: path.join(baseHome, ".galiais", "agent-sessions"),
    };
  }
  if (!SAFE_ID_RE.test(id)) throw new Error(`无效的分身 ID: ${profileId}`);
  const root = path.join(profilesRoot, id);
  return {
    id,
    isBase: false,
    root,
    home: path.join(root, "home"),
    codexHome: path.join(root, "codex"),
    claudeConfigDir: path.join(root, "claude"),
    claudeJsonFile: path.join(root, "claude", ".claude.json"),
    geminiDir: path.join(root, "gemini"),
    piAgentDir: path.join(root, "pi"),
    openCodeConfigDir: path.join(root, "xdg-config", "opencode"),
    ompAgentDir: path.join(root, "home", ".omp", "agent"),
    xdgConfigHome: path.join(root, "xdg-config"),
    extensionsDir: path.join(root, "extensions"),
    sessionsDir: path.join(root, "sessions"),
  };
}

export function buildProfileEnv(baseEngineId, profileId, extraEnv = {}, opts = {}) {
  const paths = resolveProfilePaths(profileId, opts);
  const env = {...extraEnv};
  if (paths.isBase) return env;
  env.GALIAIS_PROFILE_ID = paths.id;
  env.GALIAIS_PROFILE_ROOT = paths.root;
  if (baseEngineId === "codex") {
    env.CODEX_HOME = paths.codexHome;
    env.HOME = paths.home;
  } else if (baseEngineId === "claude") {
    env.CLAUDE_CONFIG_DIR = paths.claudeConfigDir;
  } else if (baseEngineId === "pi") {
    env.PI_CODING_AGENT_DIR = paths.piAgentDir;
    env.HOME = paths.home;
  } else if (baseEngineId === "opencode2") {
    env.XDG_CONFIG_HOME = paths.xdgConfigHome;
    env.XDG_DATA_HOME = path.join(paths.home, ".local", "share");
    env.HOME = paths.home;
  } else if (baseEngineId === "omp") {
    env.HOME = paths.home;
    env.PI_CONFIG_DIR = path.join(paths.home, ".omp");
    env.XDG_CONFIG_HOME = paths.xdgConfigHome;
  } else {
    env.XDG_CONFIG_HOME = paths.xdgConfigHome;
    env.HOME = paths.home;
  }
  return env;
}

async function optionalStat(file) {
  try { return await fs.lstat(file); }
  catch (err) { if (err.code !== "ENOENT") throw err; }
}

async function checkPlainPath(root, file) {
  if (await fs.realpath(root) !== root ||
      await resolveSafeHomePath(file, {allowedRoot:root, allowMissing:true}) !== file) {
    throw new Error("分身路径包含符号链接");
  }
}

async function copyEntryDereference(src, dst, extensionsDir) {
  const st = await optionalStat(src);
  if (!st) return false;
  if (st.isSymbolicLink() && extensionsDir && ["galiais-", legacyName + "-"].some(prefix => path.basename(src).startsWith(prefix))
      && path.basename(path.dirname(src)) === "skills") {
    const target = await fs.realpath(src);
    if (["skills", "plugins", "builtin-skills"].some(dir => target.startsWith(path.join(extensionsDir, dir) + path.sep))) {
      return copyEntryDereference(target, dst);
    }
  }
  if (st.isDirectory()) {
    await fs.mkdir(dst, {recursive:true, mode:0o700});
    for (const name of await fs.readdir(src)) {
      await copyEntryDereference(path.join(src, name), path.join(dst, name), extensionsDir);
    }
  } else {
    if (!st.isFile()) throw new Error("复制内容包含未托管的链接或特殊文件");
    await fs.mkdir(path.dirname(dst), {recursive:true, mode:0o700});
    await fs.copyFile(src, dst, fs.constants.COPYFILE_EXCL);
  }
  return true;
}

export async function ensureProfileLayout(profileId, opts = {}) {
  const p = resolveProfilePaths(profileId, opts);
  if (p.isBase) return p;
  for (const dir of [
    p.root, p.home, p.codexHome, p.claudeConfigDir, p.geminiDir, p.piAgentDir,
    p.openCodeConfigDir, p.ompAgentDir,
    path.join(p.home, ".local", "share", "opencode"),
    path.join(p.geminiDir, "antigravity-cli"),
    path.join(p.geminiDir, "config"),
    p.xdgConfigHome, p.extensionsDir, p.sessionsDir,
  ]) {
    await fs.mkdir(dir, {recursive: true, mode: 0o700});
  }
  // Ensure $HOME/.gemini points to p.geminiDir so root `agy` CLI (which lacks --gemini-dir)
  // shares the exact same isolated Antigravity directory as `agy acp --gemini-dir`.
  const homeGeminiLink = path.join(p.home, ".gemini");
  try {
    await fs.lstat(homeGeminiLink);
  } catch (err) {
    if (err?.code === "ENOENT") {
      await fs.symlink(p.geminiDir, homeGeminiLink);
    } else throw err;
  }
  return p;
}

/** 克隆基准三 Agent 或已有分身到独立隔离目录，支持按模块精细勾选深拷贝或空白初始化。 */
export async function cloneAgentProfile({
  baseEngineId,
  profileId,
  sourceProfileId = baseEngineId,
  options = {},
  baseHome = process.env.HOME || "/home/agent",
  profilesRoot = process.env.GALIAIS_PROFILES_ROOT || "/opt/galiais-profiles",
}) {
  const base = String(baseEngineId || "").toLowerCase();
  if (!BASE_IDS.has(base)) throw new Error(`不支持的基础引擎: ${baseEngineId}`);
  const dst = resolveProfilePaths(profileId, {baseHome, profilesRoot});
  if (dst.isBase) throw new Error("禁止覆盖默认基准三 Agent");
  const src = resolveProfilePaths(sourceProfileId || base, {baseHome, profilesRoot});
  checkProfileEngine(dst, base);
  checkProfileEngine(src, base);
  if (!src.isBase) {
    const meta = path.join(src.root, "profile.meta.json");
    await checkPlainPath(src.root, meta);
    const record = JSON.parse(await fs.readFile(meta, "utf8"));
    if (record.id !== src.id || record.baseEngineId !== base) throw new Error("来源分身信息不匹配");
  }
  await fs.mkdir(profilesRoot, {recursive: true, mode: 0o700});
  if (await fs.realpath(profilesRoot) !== profilesRoot) throw new Error("分身存储路径无效");
  // Only a caller that created the directory may roll it back.
  await fs.mkdir(dst.root, {mode: 0o700});
  try {
    await ensureProfileLayout(profileId, {baseHome, profilesRoot});
    return await populateProfile(base, dst, src, options);
  } catch (err) {
    await fs.rm(dst.root, {recursive: true, force: true}).catch(() => {});
    throw err;
  }
}

async function populateProfile(base, dst, src, options) {
  const config = options.copyConfig !== false;
  const extensions = options.copyExtensions !== false;
  const auth = options.copyAuth === true;
  const prompt = options.copySystemPrompt === undefined ? config : options.copySystemPrompt === true;
  const env = options.copyEnvVars === undefined ? config : options.copyEnvVars === true;
  const routing = options.copyProviderRouting === undefined ? config : options.copyProviderRouting === true;
  const copied = [];
  const dirs = {
    codex: "codexHome",
    claude: "claudeConfigDir",
    pi: "piAgentDir",
    opencode2: "openCodeConfigDir",
    omp: "ompAgentDir",
    antigravity: "geminiDir",
  };
  const copy = async (files, dir = dirs[base]) => {
    for (const f of files) {
      const file = path.join(src[dir], f);
      await checkPlainPath(src.root, file);
      if (await copyEntryDereference(file, path.join(dst[dir], f), src.extensionsDir)) copied.push(f);
    }
  };
  const select = async (fileName, special = false) => {
    const from = special ? src.claudeJsonFile : path.join(src[dirs[base]], fileName);
    const to = special ? dst.claudeJsonFile : path.join(dst[dirs[base]], fileName);
    await checkPlainPath(src.root, from);
    const st = await optionalStat(from);
    if (!st) return;
    if (!st.isFile()) throw new Error("来源配置文件无效");
    const raw = await fs.readFile(from, "utf8");
    const isToml = fileName.endsWith(".toml");
    const data = isToml ? toml.parse(raw) : JSON.parse(raw);
    if (!data || typeof data !== "object" || Array.isArray(data)) throw new Error("配置格式无效");
    let changed = false;
    const allow = key => {
      if (key === "mcpServers" || key === "mcp_servers") return extensions;
      if (base === "pi" && fileName === "models.json" && key === "providers") return routing;
      if (special) return auth && ["oauthAccount","primaryApiKey","userID","hasCompletedOnboarding"].includes(key);
      if (["hooks","plugins","enabledPlugins","extraKnownMarketplaces","skills","packages","extensions","agents","prompts","themes"].includes(key)) return extensions;
      if (["env","shell_environment_policy"].includes(key)) return env;
      if (["developer_instructions","instructions","model_instructions_file","systemPrompt","notify_instructions"].includes(key)) return prompt;
      if (["model","model_provider","model_providers","model_reasoning_effort","defaultProvider","defaultModel","defaultThinkingLevel"].includes(key)) return routing;
      return config;
    };
    for (const k of Object.keys(data)) {
      if (!allow(k)) { delete data[k]; changed = true; }
    }
    const strip = obj => {
      if (!obj || typeof obj !== "object") return;
      for (const [key, value] of Object.entries(obj)) {
        if ((!auth && /^(api_?key|access_?token|refresh_?token|bearer_?token|experimental_bearer_token|authorization|x-api-key|.*_(api_key|auth_token))$/i.test(key)) ||
            (!env && key === "env")) {
          delete obj[key];
          changed = true;
        } else strip(value);
      }
    };
    strip(data);
    if ((changed || special) && !Object.keys(data).length) return;
    const body = !changed ? raw : isToml ? toml.stringify(data) : JSON.stringify(data, null, 2) + "\n";
    await fs.writeFile(to, body, {mode:0o600, flag:"wx"});
    copied.push(fileName);
  };
  if (config || extensions || prompt || env || routing) {
    if (base === "codex") await select("config.toml");
    else if (base === "opencode2") {
      await select("opencode.json").catch(() => {});
      if (config) await copy(["opencode.jsonc"]);
    } else if (base === "omp") {
      if (config) await copy(["config.yml", "settings.json"]);
      if (routing) await copy(["models.yml"]);
    } else {
      await select("settings.json");
      if (base === "antigravity") await select("antigravity-cli/settings.json");
    }
  }
  if (base === "codex") {
    if (prompt) await copy(["AGENTS.md", "AGENTS.override.md"]);
    if (extensions) {
      await copy(["rules", "skills", "agents", "prompts", "hooks.json"]);
      await copy([".agents/skills"], "home");
    }
    if (auth) await copy(["auth.json"]);
  } else if (base === "claude") {
    if (prompt) await copy(["CLAUDE.md"]);
    if (extensions) await copy(["rules","skills","agents","commands","hooks"]);
    if (auth) await copy([".credentials.json"]);
    if (auth || extensions) await select(".claude.json", true);
  } else if (base === "pi") {
    if (prompt) await copy(["AGENTS.md","AGENTS.override.md","SYSTEM.md","APPEND_SYSTEM.md"]);
    if (config) await copy(["keybindings.json"]);
    if (routing) await select("models.json");
    if (extensions) {
      await select("mcp.json");
      await copy(["extensions","skills","prompts","themes"]);
      await copy([".agents/skills"], "home");
    }
    if (auth) await copy(["auth.json"]);
  } else if (base === "opencode2") {
    if (prompt) await copy(["AGENTS.md"]);
    if (extensions) {
      await copy(["skills", "agents", "commands", "plugins", "themes"]);
      await copy([".agents/skills"], "home");
    }
    if (auth) {
      await copy([".local/share/opencode/opencode.db", ".local/share/opencode/auth.json"], "home");
    }
  } else if (base === "omp") {
    if (prompt) await copy(["AGENTS.md", "SYSTEM.md"]);
    if (extensions) {
      await select("mcp.json").catch(() => {});
      await copy(["extensions", "hooks", "skills", "agents", "commands", "prompts", "themes"]);
      await copy([".agents/skills"], "home");
    }
    if (auth) await copy(["agent.db"]);
  } else {
    if (prompt) await copy(["config/GEMINI.md","GEMINI.md"]);
    if (extensions) {
      await select("config/mcp_config.json");
      await copy(["config/skills","antigravity/skills","antigravity-cli/agents","agents","commands","skills"]);
      await copy([".agents/rules",".agents/workflows",".agents/skills",".agents/agents",".agents/hooks.json"], "home");
    }
    if (auth) {
      await copy(["antigravity-cli/antigravity-oauth-token","jetski-standalone-oauth-token","antigravity/oauth_creds.json","oauth_creds.json"]);
      await copy(["antigravity"], "xdgConfigHome");
    }
  }

  await fs.writeFile(path.join(dst.root, "profile.meta.json"), JSON.stringify({
    id: dst.id, baseEngineId: base, sourceProfileId: src.id, createdAt: Date.now(), copied,
  }, null, 2) + "\n", {mode: 0o600});
  return {ok: true, profileId: dst.id, root: dst.root, copied};
}

/** 彻底删除克隆分身全部目录与数据（严禁删除默认三 Agent）。 */
export async function deleteAgentProfile({profileId, profilesRoot = process.env.GALIAIS_PROFILES_ROOT || "/opt/galiais-profiles"}) {
  const id = String(profileId || "").trim().toLowerCase();
  if (!CLONE_ID.test(id) || profileId !== id) throw new Error(`拒绝删除受保护或非法分身: ${profileId}`);
  const target = path.join(profilesRoot, id);
  if (await optionalStat(profilesRoot) && await fs.realpath(profilesRoot) !== profilesRoot) throw new Error("分身存储路径无效");
  await fs.rm(target, {recursive: true, force: true});
  return {ok: true, profileId: id, deleted: target};
}

/** 读写克隆分身专属配置文件（路径严格校验在分身隔离根内，无法越界触碰基准三 Agent）。 */
export function resolveProfileEditableFile(baseEngineId, profileId, relFile, opts = {}) {
  const p = resolveProfilePaths(profileId, opts);
  if (p.isBase) throw new Error("请通过常规设置修改基准 Agent，克隆编辑器仅限操作克隆分身");
  let cleanRel = String(relFile || "").replace(/^\/+/, "");
  if (!cleanRel || cleanRel.includes("..")) throw new Error("非法配置文件路径");
  const base = String(baseEngineId || "").toLowerCase();
  checkProfileEngine(p, base);
  const prefix = base === "codex" ? "codex/"
    : base === "claude" ? "claude/"
      : base === "pi" ? "pi/"
        : base === "opencode2" ? "opencode/"
          : base === "omp" ? "omp/"
            : "gemini/";
  if (cleanRel.startsWith(prefix)) cleanRel = cleanRel.slice(prefix.length);
  const anchor = base === "codex" ? p.codexHome
    : base === "claude" ? p.claudeConfigDir
      : base === "pi" ? p.piAgentDir
        : base === "opencode2" ? p.openCodeConfigDir
          : base === "omp" ? p.ompAgentDir
            : p.geminiDir;
  const full = path.resolve(anchor, cleanRel);
  if (!full.startsWith(path.resolve(p.root) + path.sep)) throw new Error("越界路径已被拒绝");
  return full;
}

async function safeProfileConfigFile(base, id, relative, options) {
  const full = resolveProfileEditableFile(base, id, relative, options);
  const {root} = resolveProfilePaths(id, options);
  if (await fs.realpath(root) !== root ||
      await resolveSafeHomePath(full, {allowedRoot: root, allowMissing: true}) !== full) {
    throw new Error("分身配置路径包含符号链接");
  }
  return full;
}

export async function readProfileConfigFile(arg1, profileId, relFile, opts = {}) {
  const isObj = arg1 && typeof arg1 === "object";
  const baseEngineId = isObj ? arg1.baseEngineId : arg1;
  const pid = isObj ? arg1.profileId : profileId;
  const rel = isObj ? (arg1.relFile || arg1.relPath) : relFile;
  const o = isObj ? arg1 : opts;
  const full = await safeProfileConfigFile(baseEngineId, pid, rel, o);
  try { return {exists: true, path: full, content: await fs.readFile(full, "utf8")}; }
  catch (error) {
    if (error.code !== "ENOENT") throw error;
    return {exists: false, path: full, content: ""};
  }
}

export async function writeProfileConfigFile(arg1, profileId, relFile, content, opts = {}) {
  const isObj = arg1 && typeof arg1 === "object";
  const baseEngineId = isObj ? arg1.baseEngineId : arg1;
  const pid = isObj ? arg1.profileId : profileId;
  const rel = isObj ? (arg1.relFile || arg1.relPath) : relFile;
  const body = isObj ? arg1.content : content;
  const o = isObj ? arg1 : opts;
  const full = await safeProfileConfigFile(baseEngineId, pid, rel, o);
  await fs.mkdir(path.dirname(full), {recursive: true, mode: 0o700});
  const pending = full + "." + randomUUID() + ".tmp";
  try {
    await fs.writeFile(pending, String(body ?? ""), {mode: 0o600, flag: "wx"});
    await fs.rename(pending, full);
  } finally { await fs.rm(pending, {force:true}); }
  return {ok: true, path: full};
}

function encodeClaudeProjectDir(cwd) {
  return String(cwd || "/home/agent/workspace").replace(/[^a-zA-Z0-9]/g, "-");
}

async function findFileRecursive(dir, predicate, maxDepth = 4) {
  if (maxDepth < 0) return null;
  let entries;
  try { entries = await fs.readdir(dir, {withFileTypes: true}); } catch (err) { if (err.code === "ENOENT") return null; throw err; }
  for (const ent of entries) {
    const full = path.join(dir, ent.name);
    if (ent.isFile() && predicate(ent.name, full)) return full;
    if (ent.isDirectory()) {
      const found = await findFileRecursive(full, predicate, maxDepth - 1);
      if (found) return found;
    }
  }
  return null;
}

async function readMirrorSession(profile, sessionId) {
  if (typeof sessionId !== "string" || !/^[a-zA-Z0-9_-]+$/.test(sessionId)) throw new Error("会话标识无效");
  const file = path.join(profileSessionDirectory(profile), sessionId + ".json");
  await checkPlainPath(profile.root, file);
  const rec = JSON.parse(await fs.readFile(file, "utf8"));
  if (!Array.isArray(rec.messages)) throw new Error("会话记录缺少 messages: " + file);
  return rec;
}

async function writeVerifiedCopy(file, content) {
  const tmp = file + ".part";
  try {
    await fs.writeFile(tmp, content, {mode: 0o600, flag: "wx"});
    if (await fs.readFile(tmp, "utf8") !== content) throw new Error("目标会话校验失败");
    await fs.rename(tmp, file);
  } finally { await fs.rm(tmp, {force: true}); }
}

function imageBlock(value) {
  return ["image", "image_url", "input_image", "localImage"].includes(value?.type) || value?.inlineData?.mimeType?.startsWith("image/");
}

async function copyImageFields(value, context, attachment = false) {
  const {includeImages, src, dst, legacyRoot} = context;
  if (Array.isArray(value)) {
    const items = includeImages ? value : value.filter(item => !imageBlock(item));
    for (let i = 0; i < items.length; i++) items[i] = await copyImageFields(items[i], context, attachment);
    return items;
  }
  if (!value || typeof value !== "object") return value;
  if (!includeImages) {
    delete value.images;
    if (Object.hasOwn(value, "imageCount")) value.imageCount = 0;
    for (const key of ["text", "content", "preview", "firstPromptPreview"]) {
      if (typeof value[key] === "string") value[key] = value[key].replace(IMAGE_PLACEHOLDER, "");
    }
  } else if (attachment || imageBlock(value)) {
    const ref = value.path ? value : value.source;
    if (typeof ref?.path === "string") {
      const hash = path.basename(ref.path);
      let data;
      if (/^[a-f0-9]{64}$/.test(hash)) {
        const inheritedRoot = context.inheritedRoot;
        const inheritedFile = inheritedRoot && sessionImagePath(inheritedRoot, hash);
        data = await readSessionImage(profileSessionDirectory(src), hash, legacyRoot,
          currentProfilePath(ref.path) === inheritedFile ? inheritedRoot : null);
      } else {
        const file = await fs.realpath(path.resolve(profileSessionDirectory(src), currentProfilePath(ref.path)));
        const owner = await fs.realpath(src.root);
        if (!file.startsWith(owner + path.sep)) throw new Error("图片路径超出源 profile");
        const stat = await fs.stat(file);
        if (!stat.isFile() || stat.size > 7 * 1024 * 1024) throw new Error("图片大小无效");
        data = await fs.readFile(file);
        const signature = data.subarray(0, 12).toString("hex");
        if (!/^(?:89504e470d0a1a0a|ffd8ff|474946383[79]61|424d|52494646.{8}57454250)/.test(signature)) {
          throw new Error("文件引用不是受支持的图片");
        }
      }
      const [copy] = await persistSessionImages(profileSessionDirectory(dst), [{
        mimeType: value.mimeType || ref.media_type || ref.mimeType || "image/jpeg",
        name: value.name, base64: data.toString("base64"),
      }]);
      ref.path = copy.path;
    }
  }
  for (const [key, child] of Object.entries(value)) {
    if (!includeImages && imageBlock(child)) delete value[key];
    else if (child && typeof child === "object") value[key] = await copyImageFields(child, context, key === "images");
  }
  return value;
}

function transcriptRole(role) {
  if (role === "user") return "user";
  if (["agent", "assistant", "model"].includes(role)) return "assistant";
  return null;
}

/** 从任意引擎原生或镜像会话中提取结构化对话历史，供策略 1 的通用上下文桥接复制使用。 */
export async function extractPortableTranscript({baseEngineId, profileId, sessionId, baseHome, profilesRoot, maxChars = 28000}) {
  const src = resolveProfilePaths(profileId || baseEngineId, {baseHome, profilesRoot});
  const turns = [];
  if (baseEngineId === "claude") {
    const file = await findFileRecursive(path.join(src.claudeConfigDir, "projects"), name => name === `${sessionId}.jsonl`, 2);
    if (!file) throw new Error("找不到源会话 " + sessionId);
    const lines = (await fs.readFile(file, "utf8")).split(/\r?\n/).filter(Boolean);
    for (const line of lines) {
      const obj = JSON.parse(line);
      const role = transcriptRole(obj.message?.role || obj.type);
      if (!role) continue;
      const content = obj.message?.content;
      let text = typeof content === "string"
        ? content
        : Array.isArray(content)
          ? content.filter(b => b?.type === "text" && b.text).map(b => b.text).join("\n")
          : "";
      if (Array.isArray(content)) {
        // 工具调用只保留一行摘要，避免桥接交接丢失工具轨迹。
        const tools = content.filter(b => b?.type === "tool_use" && b.name)
          .map(b => `[工具] ${b.name}${b.input ? " " + JSON.stringify(b.input).slice(0, 120) : ""}`);
        if (tools.length) text = (text.trim() ? text.trim() + "\n" : "") + tools.join("\n");
      }
      if (text.trim()) turns.push({role, text: text.trim()});
    }
  } else if (baseEngineId === "codex") {
    const file = await findFileRecursive(path.join(src.codexHome, "sessions"), name => name.endsWith(sessionId + ".jsonl"), 5);
    if (!file) throw new Error("找不到源会话 " + sessionId);
    const lines = (await fs.readFile(file, "utf8")).split(/\r?\n/).filter(Boolean);
    for (const line of lines) {
      const obj = JSON.parse(line);
      if (obj.type === "response_item" && obj.payload?.type === "message") {
        const role = transcriptRole(obj.payload.role);
        if (!role) continue;
        const parts = Array.isArray(obj.payload.content) ? obj.payload.content : [];
        const text = parts.map(p => p?.text || "").filter(Boolean).join("\n");
        if (text.trim()) turns.push({role, text: text.trim()});
      }
    }
  } else {
    const rec = await readMirrorSession(src, sessionId);
    for (const message of rec.messages) {
      const role = transcriptRole(message.role);
      if (role && typeof message.text === "string" && message.text.trim()) {
        turns.push({role, text: message.text.trim()});
      }
    }
  }
  let out = "";
  let truncated = false;
  for (let i = turns.length - 1; i >= 0; i--) {
    const t = turns[i];
    const block = `[${t.role === "user" ? "User" : "Assistant"}]\n${t.text}\n\n`;
    out = block.slice(0, maxChars - out.length) + out;
    if (out.length >= maxChars) { truncated = true; break; }
  }
  const summaryText = truncated
    ? `（较早对话已截断，仅含最近对话）\n\n${out.trim()}`
    : out.trim();
  return {turns, summaryText};
}

/**
 * 策略 1 跨环境 / 跨克隆会话复制：
 * - mode === "native" 且同引擎：深拷贝原生会话文件、重写新 sessionId 与目标 cwd、剔除跨账号不兼容 thinking 签名；
 * - mode === "bridge" 或跨引擎（及原生文件缺失时自动降级）：提取结构化上下文写入目标分身桥接会话。
 */
export async function copySessionAcrossProfiles({
  sourceBaseEngineId,
  sourceProfileId,
  sourceEngineId,
  sourceSessionId,
  targetBaseEngineId,
  targetProfileId,
  targetEngineId,
  targetCwd = "/home/agent/workspace",
  mode = "native",
  targetTitle = "",
  titlePrefix = "",
  includeImages = true,
  stripThinkingSignatures = true,
  baseHome = process.env.HOME || "/home/agent",
  profilesRoot = process.env.GALIAIS_PROFILES_ROOT || "/opt/galiais-profiles",
}) {
  if (typeof sourceSessionId !== "string" || !/^[a-zA-Z0-9_-]+$/.test(sourceSessionId)) throw new Error("源会话标识无效");
  const srcBase = String(sourceBaseEngineId || "").toLowerCase();
  const dstBase = String(targetBaseEngineId || "").toLowerCase();
  const resolvedTitle = targetTitle || titlePrefix || "";
  const src = resolveProfilePaths(sourceProfileId || sourceEngineId || srcBase, {baseHome, profilesRoot});
  const dst = resolveProfilePaths(targetProfileId || targetEngineId || dstBase, {baseHome, profilesRoot});
  checkProfileEngine(src, srcBase);
  checkProfileEngine(dst, dstBase);
  for (const [p, engine] of [[src, srcBase], [dst, dstBase]]) {
    if (!await optionalStat(p.root)) continue;
    const dirs = [profileSessionDirectory(p), path.join(profileSessionDirectory(p), ".images")];
    if (p === dst) dirs.push(path.join(p.root, "session-bridges"));
    if (engine === "codex") dirs.push(path.join(p.codexHome, "sessions"));
    if (engine === "claude") dirs.push(path.join(p.claudeConfigDir, "projects"));
    if (engine === "antigravity") {
      dirs.push(path.join(p.geminiDir, "antigravity-cli", "conversations"),
          path.join(p.geminiDir, "antigravity-cli", "brain"));
    }
    for (const dir of dirs) await checkPlainPath(p.root, dir);
  }
  const newSessionId = randomUUID();
  const imageContext = {includeImages, src, dst, legacyRoot: resolveProfilePaths("antigravity", {baseHome}).sessionsDir};
  const sameEngine = srcBase === dstBase;

  if (mode === "native" && sameEngine) {
    if (srcBase === "claude") {
      const srcFile = await findFileRecursive(path.join(src.claudeConfigDir, "projects"), name => name === `${sourceSessionId}.jsonl`, 2);
      if (srcFile) {
        const lines = (await fs.readFile(srcFile, "utf8")).split(/\r?\n/).filter(Boolean);
        const rewritten = [];
        for (const line of lines) {
          const obj = await copyImageFields(JSON.parse(line), imageContext);
          if (obj.sessionId) obj.sessionId = newSessionId;
          if (obj.cwd) obj.cwd = targetCwd;
          if (stripThinkingSignatures && Array.isArray(obj.message?.content)) {
            obj.message.content = obj.message.content.filter(b => b?.type !== "thinking" && b?.type !== "redacted_thinking");
          }
          rewritten.push(JSON.stringify(obj));
        }
        if (!rewritten.length) throw new Error("源 Claude 会话文件为空");
        const dstDir = path.join(dst.claudeConfigDir, "projects", encodeClaudeProjectDir(targetCwd));
        if (await optionalStat(dst.root)) await checkPlainPath(dst.root, dstDir);
        await fs.mkdir(dstDir, {recursive: true, mode: 0o700});
        const dstFile = path.join(dstDir, `${newSessionId}.jsonl`);
        await writeVerifiedCopy(dstFile, rewritten.join("\n") + "\n");
        return {ok: true, modeUsed: "native", actualMode: "native", targetSessionId: newSessionId, newSessionId, targetFile: dstFile};
      }
    } else if (srcBase === "codex") {
      const srcFile = await findFileRecursive(path.join(src.codexHome, "sessions"), name => name.endsWith(sourceSessionId + ".jsonl"), 5);
      if (srcFile) {
        let copiedSessionMeta = false;
        const stripEncrypted = (node) => {
          if (!node || typeof node !== "object") return;
          if (Array.isArray(node)) { node.forEach(stripEncrypted); return; }
          if (Object.hasOwn(node, "encrypted_content")) delete node.encrypted_content;
          for (const v of Object.values(node)) stripEncrypted(v);
        };
        const lines = (await fs.readFile(srcFile, "utf8")).split(/\r?\n/).filter(Boolean);
        const rewritten = [];
        for (const line of lines) {
          const obj = await copyImageFields(JSON.parse(line), imageContext);
          if (obj.type === "session_meta" && obj.payload && typeof obj.payload === "object") {
            copiedSessionMeta = true;
            obj.payload.id = newSessionId;
            if (targetCwd) obj.payload.cwd = targetCwd;
          }
          if (stripThinkingSignatures) stripEncrypted(obj);
          rewritten.push(JSON.stringify(obj));
        }
        if (!copiedSessionMeta) throw new Error("源 Codex 会话缺少 session_meta");
        const now = new Date();
        const y = String(now.getUTCFullYear());
        const m = String(now.getUTCMonth() + 1).padStart(2, "0");
        const d = String(now.getUTCDate()).padStart(2, "0");
        const stamp = now.toISOString().replace(/[:.]/g, "-").slice(0, 19);
        const dstDir = path.join(dst.codexHome, "sessions", y, m, d);
        if (await optionalStat(dst.root)) await checkPlainPath(dst.root, dstDir);
        await fs.mkdir(dstDir, {recursive: true, mode: 0o700});
        const dstFile = path.join(dstDir, `rollout-${stamp}-${newSessionId}.jsonl`);
        await writeVerifiedCopy(dstFile, rewritten.join("\n") + "\n");
        return {ok: true, modeUsed: "native", actualMode: "native", targetSessionId: newSessionId, newSessionId, targetFile: dstFile};
      }
    } else if (srcBase === "antigravity") {
      const rec = await readMirrorSession(src, sourceSessionId);
      // Older native copies retained their parent's absolute .images path.
      if (includeImages && rec.copiedFrom?.profileId) {
        imageContext.inheritedRoot = profileSessionDirectory(resolveProfilePaths(rec.copiedFrom.profileId, {baseHome, profilesRoot}));
      }
      await copyImageFields(rec, imageContext);
      const dstAgentDir = profileSessionDirectory(dst);
      await fs.mkdir(dstAgentDir, {recursive: true, mode: 0o700});
      let copiedRemoteId = null;
      if (includeImages && typeof rec.remoteSessionId === "string" && /^[a-zA-Z0-9_-]+$/.test(rec.remoteSessionId)) {
        const srcDb = path.join(src.geminiDir, "antigravity-cli", "conversations", `${rec.remoteSessionId}.db`);
        const newRemoteId = randomUUID();
        const dstDb = path.join(dst.geminiDir, "antigravity-cli", "conversations", `${newRemoteId}.db`);
        if (await copyEntryDereference(srcDb, dstDb)) {
          copiedRemoteId = newRemoteId;
          // Rewrite trajectory_meta IDs in the copied SQLite DB so agy resumes cleanly under newRemoteId
          try {
            const {DatabaseSync} = await import("node:sqlite");
            const db = new DatabaseSync(dstDb);
            try {
              const cols = db.prepare("PRAGMA table_info(trajectory_meta)").all().map(c => String(c.name));
              if (cols.includes("trajectory_id")) {
                db.prepare("UPDATE trajectory_meta SET trajectory_id = ?").run(newRemoteId);
              }
              if (cols.includes("cascade_id")) {
                db.prepare("UPDATE trajectory_meta SET cascade_id = ?").run(newRemoteId);
              }
            } finally {
              db.close();
            }
          } catch {}
          // Also copy brain artifacts directory if present
          const srcBrain = path.join(src.geminiDir, "antigravity-cli", "brain", rec.remoteSessionId);
          const dstBrain = path.join(dst.geminiDir, "antigravity-cli", "brain", newRemoteId);
          await copyEntryDereference(srcBrain, dstBrain).catch(() => {});
        }
      }
      const clonedRec = {
        ...rec,
        id: newSessionId,
        agentId: dst.isBase ? "antigravity" : dst.id,
        cwd: targetCwd || rec.cwd,
        title: resolvedTitle || `${rec.title || "会话"} 副本`,
        remoteSessionId: copiedRemoteId,
        pendingContextBridge: !copiedRemoteId && Array.isArray(rec.messages) && rec.messages.length > 0,
        copiedFrom: {profileId: src.id, sessionId: sourceSessionId},
        updatedAt: Date.now(),
      };
      const dstFile = path.join(dstAgentDir, `${newSessionId}.json`);
      await writeVerifiedCopy(dstFile, JSON.stringify(clonedRec, null, 2) + "\n");
      return {ok: true, modeUsed: "native", actualMode: "native", targetSessionId: newSessionId, newSessionId, targetFile: dstFile};
    }
  }

  // 通用上下文桥接复制（全引擎 + 跨发行版 + 跨账号 100% 通用）
  const portable = await extractPortableTranscript({
    baseEngineId: srcBase,
    profileId: src.id,
    sessionId: sourceSessionId,
    baseHome,
    profilesRoot,
  });
  const bridgePrompt = portable.summaryText
    ? `会话来源 · ${src.id}/${sourceSessionId}\n请根据以下对话记录继续处理。\n\n${portable.summaryText}`
    : "";
  if (!bridgePrompt) throw new Error("源会话没有可迁移的对话上下文");
  const bridgeDir = path.join(dst.root, "session-bridges");
  await fs.mkdir(bridgeDir, {recursive: true, mode: 0o700});
  const bridgeFile = path.join(bridgeDir, `${newSessionId}.json`);
  await fs.writeFile(bridgeFile, JSON.stringify({
    id: newSessionId,
    sourceProfileId: src.id,
    sourceBaseEngineId: srcBase,
    sourceSessionId,
    targetProfileId: dst.id,
    targetBaseEngineId: dstBase,
    targetCwd,
    title: targetTitle || `来自 ${src.id} 的会话`,
    turns: portable.turns,
    bridgePrompt,
    createdAt: Date.now(),
  }, null, 2) + "\n", {mode: 0o600});

  // 若目标为 Hub 托管引擎（Antigravity / Pi / OpenCode / OMP 及分身），直接物化为 hub 会话记录以便立即在列表可见
  const hubStoredTarget = ["antigravity", "pi", "opencode2", "omp"].includes(dstBase);
  if (hubStoredTarget) {
    const dstAgentDir = profileSessionDirectory(dst);
    await fs.mkdir(dstAgentDir, {recursive: true, mode: 0o700});
    await writeVerifiedCopy(path.join(dstAgentDir, `${newSessionId}.json`), JSON.stringify({
      id: newSessionId,
      agentId: dst.isBase ? dstBase : dst.id,
      cwd: targetCwd,
      title: resolvedTitle || `来自 ${src.id} 的会话`,
      messages: portable.turns.map((t, i) => ({id: `m_${i}`, role: t.role === "assistant" ? "agent" : t.role, text: t.text, ts: Date.now()})),
      remoteSessionId: null,
      pendingContextBridge: portable.turns.length > 0,
      copiedFrom: {profileId: src.id, sessionId: sourceSessionId},
      updatedAt: Date.now(),
    }, null, 2) + "\n");
  }

  return {
    ok: hubStoredTarget,
    modeUsed: "bridge",
    actualMode: "context_bridge",
    ...(hubStoredTarget ? {targetSessionId: newSessionId, newSessionId} : {requiresCreation: true}),
    bridgeFile,
    bridgePrompt,
    turnCount: portable.turns.length,
  };
}
