// Galiais 零信任安全策略模块：
// 对齐 Antigravity appTiers / appPolicyStore（HMAC-SHA256 防篡改）、Claude validateSocketSecurity 四重校验
// 与 Antigravity remoteWindowSecurity localOnly 远端降权边界。
import {legacyName} from "./agent-migration.mjs";
import crypto from "node:crypto";
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";

/** 敏感应用分级硬禁单（对齐 Antigravity appTiers 与 Claude app-cu-helper 密码框/敏感窗口护栏）。 */
export const HARD_DENY_DESKTOP_APPS = Object.freeze([
  // 密码管理器与钥匙串
  "1password", "bitwarden", "keepass", "keepassxc", "lastpass", "dashlane", "enpass",
  "nordpass", "proton pass", "roboform", "keychain access", "com.apple.keychainaccess",
  "seahorse", "gnome-keyring", "kwalletmanager", "credential manager",
  // 系统安全与认证弹窗
  "securityagent", "coreautha", "localauthentication", "polkit", "uac", "consent.exe",
  "system preferences", "system settings", "com.apple.systempreferences",
  // 宿主机自保护
  "galiais", legacyName, "purrcat", "com.galiais.agent",
]);

export const CONFIRM_REQUIRED_DESKTOP_APPS = Object.freeze([
  // 终端、IDE 与邮箱/即时通讯（禁止自动静默放行，要求显式确认）
  "terminal", "iterm", "iterm2", "warp", "ghostty", "kitty", "alacritty", "wezterm",
  "powershell", "pwsh", "cmd.exe", "windowsterminal",
  "mail", "messages", "slack", "discord", "telegram", "wechat", "weixin", "signal", "whatsapp",
  "finder", "explorer.exe", "registry editor", "regedit",
]);

export const HARD_DENY_MOBILE_PACKAGES = Object.freeze([
  "com.galiais.agent",
  "com.agilebits.onepassword", "com.onepassword.android",
  "com.x8bit.bitwarden", "keepass2android.keepass2android", "com.kunzisoft.keepass.free",
  "com.lastpass.lpandroid", "com.dashlane", "io.enpass.app", "proton.android.pass",
  "com.google.android.apps.authenticator2", "com.authy.authy", "com.azure.authenticator",
  "com.android.systemui.keyguard", "com.android.settings.biometrics",
  "com.google.android.gms.auth", "com.android.packageinstaller",
]);

export const LOCAL_ONLY_TOOL_PREFIXES = Object.freeze([
  "galiais_mobile_",
  "galiais_pc_",
  "galiais_browser_",
  "galiais_file_",
  "galiais_self_build",
  "galiais_plugin_scaffold",
  "galiais_plugin_apply",
  "galiais_plugin_patch",
  "galiais_plugin_reload",
  "galiais_plugin_install_deps",
  "galiais_plugin_rollback",
  "galiais_studio_override",
]);

export const LOCAL_ONLY_MCP_SERVERS = Object.freeze([
  "galiais_plugin_ctl",
  "galiais-plugin-ctl",
  "galiais-mobile",
  "galiais-pc",
]);

/**
 * 评估目标应用/窗口的安全分级（hard_deny / confirm_required / allow）。
 * 若检测到密码框或安全输入（isPassword / secureInput / FLAG_SECURE），立即硬拦截。
 */
export function evaluateAppTier({appName = "", packageName = "", windowTitle = "", isPassword = false, secureInput = false, platform = "desktop"} = {}) {
  if (isPassword || secureInput) {
    return {
      tier: "hard_deny",
      allowed: false,
      requiresConfirm: false,
      dwellMs: 0,
      reason: "检测到密码输入框或受保护安全输入环境，已自动熔断操作以防凭据泄露",
    };
  }
  const haystack = `${appName} ${packageName} ${windowTitle}`.toLowerCase().trim();
  if (!haystack) return {tier: "allow", allowed: true, requiresConfirm: false, dwellMs: 0, reason: ""};
  if (platform === "mobile") {
    const pkg = String(packageName || "").trim().toLowerCase();
    for (const denied of HARD_DENY_MOBILE_PACKAGES) {
      if (pkg === denied || pkg.startsWith(`${denied}.`) || haystack.includes(denied)) {
        return {
          tier: "hard_deny",
          allowed: false,
          requiresConfirm: false,
          dwellMs: 0,
          reason: `安全策略禁止自动化操控高敏感应用：${packageName || appName || denied}`,
        };
      }
    }
    return {tier: "allow", allowed: true, requiresConfirm: false, dwellMs: 0, reason: ""};
  }
  for (const denied of HARD_DENY_DESKTOP_APPS) {
    if (haystack.includes(denied)) {
      return {
        tier: "hard_deny",
        allowed: false,
        requiresConfirm: false,
        dwellMs: 0,
        reason: `安全策略禁止操控受保护系统/凭据应用：${appName || windowTitle || denied}`,
      };
    }
  }
  for (const guarded of CONFIRM_REQUIRED_DESKTOP_APPS) {
    if (haystack.includes(guarded)) {
      return {
        tier: "confirm_required",
        allowed: true,
        requiresConfirm: true,
        dwellMs: 500,
        reason: `${appName || guarded} 涉及敏感操作，需人工确认并停留 500 毫秒`,
      };
    }
  }
  return {tier: "allow", allowed: true, requiresConfirm: false, dwellMs: 0, reason: ""};
}

/**
 * 四重 Unix Domain Socket 安全校验（对齐 Claude Desktop validateSocketSecurity）：
 * 1) 路径本身不得为符号链接；2) 父目录权限为 0700；3) Socket 权限为 0600；4) 归属当前 UID。
 */
export function validateSocketSecurity(socketPath, {requireExists = true, requireDir0700 = true} = {}) {
  const resolved = path.resolve(String(socketPath || ""));
  if (!resolved) return {ok: false, reason: "Socket 路径为空"};
  if (process.platform === "win32") return {ok: true, path: resolved};
  const myUid = typeof process.getuid === "function" ? process.getuid() : null;
  const dir = path.dirname(resolved);
  try {
    const dirStat = fs.lstatSync(dir);
    if (dirStat.isSymbolicLink()) return {ok: false, reason: `Socket 父目录为符号链接：${dir}`};
    if (!dirStat.isDirectory()) return {ok: false, reason: `Socket 父路径不是目录：${dir}`};
    const isStickyRootTmp = !requireDir0700 && dirStat.uid === 0 && (dirStat.mode & 0o1000) !== 0;
    if (myUid !== null && dirStat.uid !== myUid && !isStickyRootTmp) return {ok: false, reason: `Socket 父目录属主不匹配 · uid=${dirStat.uid}`};
    if (requireDir0700 && (dirStat.mode & 0o077) !== 0) {
      return {ok: false, reason: `Socket 父目录权限过宽 · mode=0${(dirStat.mode & 0o777).toString(8)}，要求 0700`};
    }
  } catch (err) {
    return {ok: false, reason: `无法检查 Socket 父目录：${err?.message || err}`};
  }
  let stat;
  try {
    stat = fs.lstatSync(resolved);
  } catch (err) {
    if (!requireExists && err?.code === "ENOENT") return {ok: true, path: resolved, exists: false};
    return {ok: false, reason: `Socket 不存在或不可访问：${err?.message || err}`};
  }
  if (stat.isSymbolicLink()) return {ok: false, reason: `拒绝通过符号链接连接 Socket：${resolved}`};
  if (!stat.isSocket()) return {ok: false, reason: `目标不是 Unix Socket：${resolved}`};
  if (myUid !== null && stat.uid !== myUid) return {ok: false, reason: `Socket 属主不匹配 · uid=${stat.uid}`};
  if ((stat.mode & 0o077) !== 0) {
    return {ok: false, reason: `Socket 权限过宽 · mode=0${(stat.mode & 0o777).toString(8)}，要求 0600`};
  }
  return {ok: true, path: resolved, exists: true, uid: stat.uid, mode: stat.mode & 0o777};
}

/** 校验命令行参数中不包含明文 Token / Password / Key（对齐 Antigravity 零 argv 秘密规范）。 */
export function assertNoSecretInArgv(args = []) {
  const list = Array.isArray(args) ? args : [];
  const SECRET_FLAG_ONLY_RE = /^--(?:token|api-?key|password|secret|bearer|csrf)$/i;
  for (let i = 0; i < list.length; i++) {
    const s = String(list[i] || "");
    if (/^--(?:token|api-?key|password|secret|bearer|csrf)[=\s]+\S+/i.test(s)) {
      throw new Error("安全策略拒绝通过命令行 argv 传递敏感凭据，请改用 stdin 或 0600 私有文件");
    }
    if (SECRET_FLAG_ONLY_RE.test(s) && i + 1 < list.length && String(list[i + 1] || "").trim().length > 0) {
      throw new Error("安全策略拒绝通过命令行 argv 传递敏感凭据，请改用 stdin 或 0600 私有文件");
    }
  }
  return true;
}

/** 远端 SSH/云端会话降权过滤：移除仅限本机的危险工具与 MCP 服务器（对齐 Antigravity localOnly 隔离）。 */
export function currentToolName(value) {
  const name = String(value || "").trim().toLowerCase();
  return name.replaceAll(legacyName + "_", "galiais_").replaceAll(legacyName + "-", "galiais-");
}

export function stripLocalOnlyToolsForRemote(mcpServers = {}) {
  if (!mcpServers || typeof mcpServers !== "object" || Array.isArray(mcpServers)) return {};
  const out = {};
  for (const [name, cfg] of Object.entries(mcpServers)) {
    const low = currentToolName(name);
    if (LOCAL_ONLY_MCP_SERVERS.includes(low)) continue;
    if (LOCAL_ONLY_TOOL_PREFIXES.some(p => low.startsWith(p))) continue;
    out[name] = cfg;
  }
  return out;
}

export function isLocalOnlyToolName(toolName = "") {
  const low = currentToolName(toolName);
  if (!low) return false;
  return LOCAL_ONLY_TOOL_PREFIXES.some(p => low.startsWith(p))
    || LOCAL_ONLY_MCP_SERVERS.some(s => low.startsWith(`mcp__${s}__`));
}

const O_NOFOLLOW = fs.constants.O_NOFOLLOW || 0;
const O_NONBLOCK = fs.constants.O_NONBLOCK || 0;

/**
 * HMAC-SHA256 完整性防篡改策略存储（对齐 Antigravity appPolicyStore）：
 * 32 字节随机密钥单独存于 0600 密钥文件（支持独立 trustDir 信任根 keyDir，或外部注入环境变量密钥），
 * 读写均强制 O_NOFOLLOW 与 nlink === 1 防符号链接/硬链接替换，验签失败按 fail-closed 返回默认值并标记 tampered=true。
 */
export class HmacPolicyStore {
  constructor(filePath, {keyPath = null, keyDir = null, keyName = null, secretHex = null} = {}) {
    this.filePath = path.resolve(filePath);
    if (keyPath) {
      this.keyPath = path.resolve(keyPath);
    } else if (keyDir) {
      const derivedName = keyName || `${path.basename(this.filePath, path.extname(this.filePath))}.key`;
      this.keyPath = path.resolve(keyDir, derivedName);
    } else {
      this.keyPath = `${this.filePath}.key`;
    }
    this.secretHex = secretHex || process.env.GALIAIS_POLICY_HMAC_KEY || null;
    this._writeQueue = Promise.resolve();
  }

  async _openRegularRead(targetPath, label) {
    let fh;
    try {
      fh = await fsp.open(targetPath, fs.constants.O_RDONLY | O_NOFOLLOW | O_NONBLOCK);
    } catch (err) {
      if (err?.code === "ELOOP") {
        throw Object.assign(new Error(`${label}不可为符号链接`), {code: "ELOOP"});
      }
      throw err;
    }
    try {
      const st = await fh.stat();
      if (!st.isFile()) {
        throw Object.assign(new Error(`${label}不是普通文件`), {code: "ENOTREG"});
      }
      if (st.nlink !== 1) {
        throw Object.assign(new Error(`${label}存在硬链接（nlink=${st.nlink}），已拒绝访问`), {code: "EMLINK"});
      }
      return fh;
    } catch (err) {
      await fh.close().catch(() => {});
      throw err;
    }
  }

  async _readKeyIfExists() {
    if (this.secretHex && /^[0-9a-f]{32,}$/i.test(this.secretHex)) {
      return Buffer.from(this.secretHex, "hex");
    }
    const keyDir = path.dirname(this.keyPath);
    const dirStat = await fsp.lstat(keyDir);
    if (dirStat.isSymbolicLink() || !dirStat.isDirectory()) {
      throw new Error("策略密钥目录不可为符号链接");
    }
    const fh = await this._openRegularRead(this.keyPath, "策略密钥文件");
    try {
      const raw = (await fh.readFile("utf8")).trim();
      if (/^[0-9a-f]{64}$/i.test(raw)) return Buffer.from(raw, "hex");
      throw new Error("策略密钥文件格式损坏");
    } finally {
      await fh.close().catch(() => {});
    }
  }

  async _ensureKey() {
    try {
      return await this._readKeyIfExists();
    } catch (err) {
      if (err?.code !== "ENOENT") throw err;
    }
    const dir = path.dirname(this.keyPath);
    await fsp.mkdir(dir, {recursive: true, mode: 0o700});
    const dirStat = await fsp.lstat(dir);
    if (dirStat.isSymbolicLink() || !dirStat.isDirectory()) {
      throw new Error("策略密钥目录不可为符号链接");
    }
    const key = crypto.randomBytes(32);
    const flags = fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL | O_NOFOLLOW;
    let fh;
    try {
      // 独占原子创建（O_CREAT | O_EXCL | O_NOFOLLOW），避免并发进程互覆密钥或跟随符号链接
      fh = await fsp.open(this.keyPath, flags, 0o600);
      await fh.writeFile(key.toString("hex") + "\n", "utf8");
      const st = await fh.stat();
      if (!st.isFile() || st.nlink !== 1) throw new Error("策略密钥文件状态异常");
      try { await fh.chmod(0o600); } catch {}
      return key;
    } catch (err) {
      if (err?.code === "EEXIST") {
        return await this._readKeyIfExists();
      }
      throw err;
    } finally {
      await fh?.close().catch(() => {});
    }
  }

  _sign(key, payloadStr) {
    return crypto.createHmac("sha256", key).update(payloadStr, "utf8").digest("hex");
  }

  async read(fallback = {}) {
    let raw;
    let fh;
    try {
      fh = await this._openRegularRead(this.filePath, "策略文件");
      raw = await fh.readFile("utf8");
    } catch (err) {
      if (err?.code === "ENOENT") return {data: fallback, verified: true, tampered: false, missing: true};
      return {data: fallback, verified: false, tampered: true, reason: err?.message || String(err)};
    } finally {
      await fh?.close().catch(() => {});
    }
    let parsed;
    try { parsed = JSON.parse(raw); } catch {
      return {data: fallback, verified: false, tampered: true, reason: "策略文件 JSON 损坏"};
    }
    if (!parsed || typeof parsed !== "object" || !["galiais-hmac-v1", legacyName + "-hmac-v1"].includes(parsed.format) || typeof parsed.payload !== "string" || typeof parsed.hmac !== "string") {
      return {data: fallback, verified: false, tampered: true, reason: "策略文件缺少 HMAC 封装头"};
    }
    let key;
    try {
      // 读取阶段绝不自动生成新密钥，密钥缺失直接按 fail-closed 判篡改
      key = await this._readKeyIfExists();
    } catch (err) {
      return {data: fallback, verified: false, tampered: true, reason: `策略密钥不可用：${err?.message || err}`};
    }
    const expected = this._sign(key, parsed.payload);
    const a = Buffer.from(parsed.hmac, "hex");
    const b = Buffer.from(expected, "hex");
    if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) {
      return {data: fallback, verified: false, tampered: true, reason: "策略文件 HMAC-SHA256 验签失败，疑似遭到篡改"};
    }
    try {
      return {data: JSON.parse(parsed.payload), verified: true, tampered: false, updatedAt: parsed.updatedAt || 0};
    } catch {
      return {data: fallback, verified: false, tampered: true, reason: "策略载荷 JSON 损坏"};
    }
  }

  async write(data) {
    const run = this._writeQueue.then(async () => {
      const key = await this._ensureKey();
      const payload = JSON.stringify(data);
      const envelope = {
        format: "galiais-hmac-v1",
        updatedAt: Date.now(),
        hmac: this._sign(key, payload),
        payload,
      };
      const dir = path.dirname(this.filePath);
      await fsp.mkdir(dir, {recursive: true, mode: 0o700});
      const dirStat = await fsp.lstat(dir);
      if (dirStat.isSymbolicLink() || !dirStat.isDirectory()) {
        throw new Error("策略目录不可为符号链接");
      }
      const tmp = `${this.filePath}.${process.pid}.${crypto.randomUUID()}.tmp`;
      const flags = fs.constants.O_WRONLY | fs.constants.O_CREAT | fs.constants.O_EXCL | O_NOFOLLOW;
      let fh;
      try {
        fh = await fsp.open(tmp, flags, 0o600);
        await fh.writeFile(JSON.stringify(envelope, null, 2), "utf8");
        const st = await fh.stat();
        if (!st.isFile() || st.nlink !== 1) {
          throw new Error("策略暂存文件状态异常（非普通文件或存在硬链接）");
        }
        try { await fh.chmod(0o600); } catch {}
        await fh.close();
        fh = null;
        await fsp.rename(tmp, this.filePath);
        try { await fsp.chmod(this.filePath, 0o600); } catch {}
      } catch (err) {
        await fh?.close().catch(() => {});
        await fsp.unlink(tmp).catch(() => {});
        throw err;
      }
      return {ok: true, updatedAt: envelope.updatedAt};
    });
    this._writeQueue = run.then(() => {}, () => {});
    return await run;
  }
}


// ── 路径策略叶子分级与访问守卫（Pairwise-Disjoint Policy Leaves）──────────────

export const PathDisposition = Object.freeze({
  HIDDEN: "hidden",
  READONLY: "readonly",
  VISIBLE: "visible",
  EXTERNAL: "external",
});

/** ~/.galiais 下完全隐藏的敏感叶子（禁止任意普通读写：信任根密钥、凭据、主机配对令牌、签名证书等）。 */
export const GALIAIS_HIDDEN_LEAVES = Object.freeze([
  "trust",
  "secrets",
  "credentials",
  "keys",
  "auth",
  "tokens",
  "ssh",
  "run",
  "computer-use",
  "galiais-signing.keystore",
  "release-signing.properties",
  "self-build-signing.properties",
  "gateway-runtime.json",
  "providers.json",
  "remote-endpoints.json",
  "remote-endpoints.json.key",
  "accounts",
  "plugins-secrets",
]);

/** ~/.galiais 下只读审计/策略/运行态叶子（可读供诊断，禁止通过普通文件通道写入篡改）。 */
export const GALIAIS_READONLY_LEAVES = Object.freeze([
  "security",
  "policy",
  "policies",
  "audit",
  "logs",
  "usage",
  "checkpoints",
  "agent-config-backups",
  "plugins-state.json",
  "plugins-last-known-good.json",
  "plugins-snapshots",
  "agent-control-overrides.json",
  "codex-routes.json",
  "provider-learned.json",
  "download-network.json",
  "self-build-config.json",
  "env",
  "toolchains",
  "mux",
  "vm",
  "cli",
]);

/** ~/.galiais 下允许受控访问的可见数据叶子。 */
export const GALIAIS_VISIBLE_LEAVES = Object.freeze([
  "plugins",
  "plugins-config",
  "plugins-data",
  "plugins-cache",
  "plugin-market",
  "extensions",
  "studio-overrides",
  "worktrees",
  "agent-sessions",
  "deliveries",
  "tickets",
  "mobile-shots",
  "tmp",
  "npm-cache",
  "npm-global",
]);

/** 家目录根级敏感凭据目录与文件（一律归类为 HIDDEN）。 */
export const HOME_SENSITIVE_PATHS = Object.freeze([
  ".ssh",
  ".aws",
  ".gnupg",
  ".docker",
  ".kube",
  ".npmrc",
  ".pypirc",
  ".netrc",
  ".git-credentials",
]);

/** 家目录下特定敏感凭据子路径（仅隐藏凭据文件本身，不屏蔽同目录的 skills/instructions/config）。 */
export const HOME_SENSITIVE_SUBPATHS = Object.freeze([
  ".claude/.credentials.json",
  ".codex/auth.json",
]);

const HIDDEN_LEAF_SET = new Set(GALIAIS_HIDDEN_LEAVES);
const READONLY_LEAF_SET = new Set(GALIAIS_READONLY_LEAVES);
const VISIBLE_LEAF_SET = new Set(GALIAIS_VISIBLE_LEAVES);
const HOME_SENSITIVE_SET = new Set(HOME_SENSITIVE_PATHS);

const DISPOSITION_RANK = Object.freeze({
  [PathDisposition.EXTERNAL]: 0,
  [PathDisposition.VISIBLE]: 1,
  [PathDisposition.READONLY]: 2,
  [PathDisposition.HIDDEN]: 3,
});

function strictestDisposition(a, b) {
  return (DISPOSITION_RANK[b] ?? 3) > (DISPOSITION_RANK[a] ?? 0) ? b : a;
}

function resolveDeepestRealPath(absPath) {
  let cur = path.resolve(absPath);
  const tail = [];
  for (;;) {
    try {
      const real = fs.realpathSync(cur);
      return tail.length ? path.join(real, ...tail.reverse()) : real;
    } catch (err) {
      if (err?.code !== "ENOENT" && err?.code !== "ENOTDIR") return path.resolve(absPath);
      const parent = path.dirname(cur);
      if (parent === cur) return path.resolve(absPath);
      tail.push(path.basename(cur));
      cur = parent;
    }
  }
}

function resolveDanglingSymlinkTarget(absPath) {
  try {
    const st = fs.lstatSync(absPath);
    if (!st.isSymbolicLink()) return null;
    const raw = fs.readlinkSync(absPath);
    return path.resolve(path.dirname(absPath), raw);
  } catch {
    return null;
  }
}

function classifySingleAbsPath(absPath, homeAbs, galiaisAbs) {
  const relG = path.relative(galiaisAbs, absPath);
  if (relG === "") return PathDisposition.READONLY;
  if (!relG.startsWith("..") && !path.isAbsolute(relG)) {
    const leaf = relG.split(path.sep)[0];
    if (HIDDEN_LEAF_SET.has(leaf)) return PathDisposition.HIDDEN;
    if (READONLY_LEAF_SET.has(leaf)) return PathDisposition.READONLY;
    if (VISIBLE_LEAF_SET.has(leaf)) return PathDisposition.VISIBLE;
    return PathDisposition.READONLY; // 未知 ~/.galiais 叶子按 fail-closed 降为只读
  }
  const relH = path.relative(homeAbs, absPath);
  if (relH && !relH.startsWith("..") && !path.isAbsolute(relH)) {
    const parts = relH.split(path.sep);
    if (HOME_SENSITIVE_SET.has(parts[0])) return PathDisposition.HIDDEN;
    const relHNorm = parts.join("/");
    for (const sub of HOME_SENSITIVE_SUBPATHS) {
      if (relHNorm === sub || relHNorm.startsWith(`${sub}/`)) return PathDisposition.HIDDEN;
    }
  }
  return PathDisposition.EXTERNAL;
}

/**
 * 计算目标路径的安全处置分级（hidden / readonly / visible / external）。
 * 同时检查词法路径、realpath 与悬空符号链接目标，取最严格分级，杜绝符号链接绕过。
 */
export function classifyPathDisposition(targetPath, {homeDir = os.homedir(), galiaisDir, lexicalOnly = false} = {}) {
  const raw = String(targetPath || "").trim();
  if (!raw || raw.includes("\0")) return PathDisposition.HIDDEN;
  const homeAbs = path.resolve(homeDir || process.env.HOME || os.homedir());
  const galiaisAbs = path.resolve(galiaisDir || path.join(homeAbs, ".galiais"));
  const abs = path.resolve(raw);

  let disp = classifySingleAbsPath(abs, homeAbs, galiaisAbs);
  if (lexicalOnly) return disp;

  const realHomeAbs = resolveDeepestRealPath(homeAbs);
  const realGaliaisAbs = resolveDeepestRealPath(galiaisAbs);
  const realAbs = resolveDeepestRealPath(abs);
  disp = strictestDisposition(disp, classifySingleAbsPath(realAbs, realHomeAbs, realGaliaisAbs));
  const linkTarget = resolveDanglingSymlinkTarget(abs);
  if (linkTarget) {
    disp = strictestDisposition(disp, classifySingleAbsPath(linkTarget, homeAbs, galiaisAbs));
    disp = strictestDisposition(disp, classifySingleAbsPath(resolveDeepestRealPath(linkTarget), realHomeAbs, realGaliaisAbs));
  }
  return disp;
}

function hardlinkAliasesSensitiveFile(targetStat, homeAbs, galiaisAbs) {
  const dirsToScan = [
    ...GALIAIS_HIDDEN_LEAVES.map(leaf => path.join(galiaisAbs, leaf)),
    ...HOME_SENSITIVE_PATHS.map(name => path.join(homeAbs, name)),
    ...HOME_SENSITIVE_SUBPATHS.map(sub => path.join(homeAbs, sub)),
  ];
  const checkNode = (p, depth) => {
    if (depth > 4) return false;
    let st;
    try { st = fs.lstatSync(p); } catch { return false; }
    if (st.isSymbolicLink()) return false;
    if (st.isFile()) {
      return st.dev === targetStat.dev && st.ino === targetStat.ino;
    }
    if (st.isDirectory()) {
      let names;
      try { names = fs.readdirSync(p); } catch { return false; }
      for (const name of names) {
        if (checkNode(path.join(p, name), depth + 1)) return true;
      }
    }
    return false;
  };
  for (const root of dirsToScan) {
    if (checkNode(root, 0)) return true;
  }
  return false;
}

/** 检测已存在目标文件是否为指向任一隐藏敏感路径的硬链接别名（nlink > 1 且 dev/ino 命中）。 */
export function isHardlinkToSensitiveFile(targetPath, {homeDir = os.homedir(), galiaisDir} = {}) {
  const raw = String(targetPath || "").trim();
  if (!raw || raw.includes("\0")) return false;
  const resolved = path.resolve(raw);
  let st = null;
  try { st = fs.lstatSync(resolved); } catch { return false; }
  if (st.isSymbolicLink()) {
    try { st = fs.statSync(resolved); } catch { return false; }
  }
  if (!st.isFile() || st.nlink <= 1) return false;
  const homeAbs = path.resolve(homeDir || process.env.HOME || os.homedir());
  const galiaisAbs = path.resolve(galiaisDir || path.join(homeAbs, ".galiais"));
  return hardlinkAliasesSensitiveFile(st, homeAbs, galiaisAbs);
}

/**
 * 强制校验目标路径的读写权限与防链接逃逸边界：
 * - HIDDEN 路径禁止 read 与 write；
 * - READONLY 路径禁止 write；
 * - 拒绝指向敏感路径或逃逸出 allowedRoot 的符号链接；
 * - 拒绝敏感文件（~/.galiais/*、家目录敏感路径或硬链接指向隐藏敏感文件）的 nlink > 1 硬链接别名。
 */
export function assertPathAccess(targetPath, mode = "read", opts = {}) {
  const accessMode = String(mode || "read").trim().toLowerCase();
  if (accessMode !== "read" && accessMode !== "write") {
    throw new Error(`不支持的路径访问模式：${mode}`);
  }
  const raw = String(targetPath || "").trim();
  if (!raw || raw.includes("\0")) {
    throw new Error("目标路径无效或包含非法 NUL 字符");
  }
  const homeAbs = path.resolve(opts.homeDir || process.env.HOME || os.homedir());
  const galiaisAbs = path.resolve(opts.galiaisDir || path.join(homeAbs, ".galiais"));
  const resolved = path.resolve(raw);
  const realPath = resolveDeepestRealPath(resolved);

  if (opts.allowedRoot) {
    const rootAbs = resolveDeepestRealPath(path.resolve(opts.allowedRoot));
    const rootPrefix = rootAbs.endsWith(path.sep) ? rootAbs : (rootAbs + path.sep);
    if (realPath !== rootAbs && !realPath.startsWith(rootPrefix)) {
      throw new Error(`符号链接或路径逃逸出允许根目录，已拒绝${accessMode === "write" ? "写入" : "读取"}：${targetPath}`);
    }
  }

  const linkTarget = resolveDanglingSymlinkTarget(resolved);
  if (linkTarget) {
    if (opts.allowedRoot) {
      const rootAbs = resolveDeepestRealPath(path.resolve(opts.allowedRoot));
      const rootPrefix = rootAbs.endsWith(path.sep) ? rootAbs : (rootAbs + path.sep);
      const realLink = resolveDeepestRealPath(linkTarget);
      if (realLink !== rootAbs && !realLink.startsWith(rootPrefix)) {
        throw new Error(`符号链接指向允许根目录之外，已拒绝访问：${targetPath}`);
      }
    }
  }

  const disposition = classifyPathDisposition(resolved, {homeDir: homeAbs, galiaisDir: galiaisAbs});
  if (disposition === PathDisposition.HIDDEN) {
    throw new Error(`安全策略拒绝${accessMode === "write" ? "写入" : "读取"}受保护敏感路径：${targetPath}`);
  }
  if (disposition === PathDisposition.READONLY && accessMode === "write") {
    throw new Error(`安全策略禁止写入只读受保护路径：${targetPath}`);
  }

  let st = null;
  try { st = fs.lstatSync(resolved); } catch {}
  if (st?.isSymbolicLink()) {
    try { st = fs.statSync(resolved); } catch { st = null; }
  }
  if (st?.isFile() && st.nlink > 1) {
    const isSensitiveScope = disposition !== PathDisposition.EXTERNAL || opts.rejectHardlinks === true;
    if (isSensitiveScope || hardlinkAliasesSensitiveFile(st, homeAbs, galiaisAbs)) {
      throw new Error(`安全策略拒绝访问存在硬链接（nlink=${st.nlink}）的敏感文件：${targetPath}`);
    }
  }

  return {ok: true, path: resolved, realPath, disposition};
}
