// 三大桌面端同账号自动发现与二维码/链接智能解析（手机 -> 电脑桌面端）
// 严格复用本机三大官方 CLI 已登录的 OAuth 凭据与官方远控 API，绝不伪造签名或绕过鉴权。
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {computeDesktopHostShortFingerprint, splitCodexAddress} from "./native-remote-bridges.mjs";

const DEFAULT_HOME = process.env.HOME || os.homedir() || "/home/agent";
// The Android request expires after 20 seconds. Leave room for the fallback origins.
const DEFAULT_TIMEOUT_MS = 12_000;

function readJsonSafe(filePath) {
  try {
    if (!filePath || !fs.existsSync(filePath)) return null;
    const raw = fs.readFileSync(filePath, "utf8").trim();
    return raw ? JSON.parse(raw) : null;
  } catch {
    return null;
  }
}

function decodeJwtPayload(jwt) {
  if (typeof jwt !== "string" || !jwt.includes(".")) return null;
  const parts = jwt.split(".");
  if (parts.length < 2) return null;
  try {
    return JSON.parse(Buffer.from(parts[1], "base64url").toString("utf8"));
  } catch {
    return null;
  }
}

/** 读取本机已登录的 Claude Code OAuth 凭据（~/.claude/.credentials.json + ~/.claude.json + 环境变量）。 */
export function readClaudeAccountCredential(home = DEFAULT_HOME) {
  const envToken = String(process.env.CLAUDE_CODE_OAUTH_TOKEN || "").trim();
  const creds = readJsonSafe(path.join(home, ".claude", ".credentials.json"));
  const state = readJsonSafe(path.join(home, ".claude.json"));
  const oauth = creds?.claudeAiOauth || (creds?.accessToken ? creds : null);
  const accessToken = String(oauth?.accessToken || envToken || "").trim();
  const expiresAt = Number(oauth?.expiresAt || 0) || 0;
  const orgUuid = String(
    creds?.organizationUuid ||
    oauth?.organizationUuid ||
    state?.oauthAccount?.organizationUuid ||
    "",
  ).trim();
  const email = String(
    state?.oauthAccount?.emailAddress ||
    state?.oauthAccount?.email ||
    oauth?.email ||
    "",
  ).trim().toLowerCase();
  const plan = String(
    oauth?.subscriptionType ||
    state?.oauthAccount?.subscriptionType ||
    state?.oauthAccount?.organizationName ||
    "",
  ).trim();
  const expired = expiresAt > 0 && Date.now() >= expiresAt - 30_000;
  return {
    loggedIn: Boolean(accessToken),
    accessToken,
    orgUuid,
    email,
    plan,
    expired,
    source: oauth?.accessToken ? "credentials_file" : (envToken ? "env" : "none"),
  };
}

/** 读取本机已登录的 Codex ChatGPT 凭据（$CODEX_HOME/auth.json 或 ~/.codex/auth.json）。 */
export function readCodexAccountCredential(home = DEFAULT_HOME) {
  const codexHome = process.env.CODEX_HOME || path.join(home, ".codex");
  const auth = readJsonSafe(path.join(codexHome, "auth.json"));
  const tokens = auth?.tokens || {};
  const accessToken = String(tokens.access_token || "").trim();
  const accountId = String(tokens.account_id || "").trim();
  const access = decodeJwtPayload(accessToken);
  const jwt = decodeJwtPayload(tokens.id_token) || access;
  const email = String(
    jwt?.email ||
    jwt?.["https://api.openai.com/profile"]?.email ||
    "",
  ).trim().toLowerCase();
  const authClaim = jwt?.["https://api.openai.com/auth"] || {};
  const plan = String(authClaim.chatgpt_plan_type || "").trim();
  const resolvedAccountId = accountId || String(authClaim.chatgpt_account_id || "").trim();
  const exp = Number(access?.exp || jwt?.exp || 0) * 1000;
  const expired = exp > 0 && Date.now() >= exp - 30_000;
  return {
    loggedIn: Boolean(accessToken),
    hasApiKeyOnly: !accessToken && Boolean(auth?.OPENAI_API_KEY),
    accessToken,
    accountId: resolvedAccountId,
    email,
    plan,
    expired,
  };
}

/** 读取本机已登录的 Antigravity Google OAuth 凭据。 */
export function readAntigravityAccountCredential(home = DEFAULT_HOME) {
  const candidates = [
    path.join(home, ".gemini", "antigravity-cli", "antigravity-oauth-token"),
    path.join(home, ".gemini", "jetski-standalone-oauth-token"),
    path.join(home, ".gemini", "antigravity", "oauth_creds.json"),
    path.join(home, ".config", "antigravity", "auth.json"),
    path.join(home, ".gemini", "antigravity-cli", "auth.json"),
    path.join(home, ".gemini", "oauth_creds.json"),
  ];
  for (const filePath of candidates) {
    const parsed = readJsonSafe(filePath);
    if (!parsed) continue;
    let tokObj = parsed.token && typeof parsed.token === "object" ? parsed.token : parsed;
    if (typeof parsed.token === "string" && parsed.token.trim().startsWith("{")) {
      try { tokObj = JSON.parse(parsed.token); } catch {}
    }
    const accessToken = String(tokObj?.access_token || tokObj?.accessToken || parsed?.access_token || "").trim();
    if (!accessToken) continue;
    const idJwt = decodeJwtPayload(tokObj?.id_token || parsed?.id_token || "");
    const email = String(
      parsed.id_token_email ||
      parsed.email ||
      parsed.account_email ||
      parsed.user?.email ||
      idJwt?.email ||
      "",
    ).trim().toLowerCase();
    const expiryRaw = tokObj?.expiry || tokObj?.expiry_date || parsed?.expiry || "";
    const expiryMs = typeof expiryRaw === "number" ? expiryRaw : (expiryRaw ? Date.parse(String(expiryRaw)) : 0);
    const expired = Number.isFinite(expiryMs) && expiryMs > 0 && Date.now() >= expiryMs - 30_000;
    return {
      loggedIn: true,
      accessToken,
      email,
      expired,
      authMethod: String(parsed.auth_method || parsed.authMethod || "oauth-personal"),
    };
  }
  return {loggedIn: false, accessToken: "", email: "", expired: false, authMethod: "none"};
}

async function fetchJsonWithTimeout(url, options = {}, {timeoutMs = DEFAULT_TIMEOUT_MS, fetchImpl = globalThis.fetch} = {}) {
  const ctl = new AbortController();
  const timer = setTimeout(() => ctl.abort(), timeoutMs);
  try {
    const res = await fetchImpl(url, {...options, redirect: "error", signal: ctl.signal});
    const text = await res.text().catch(() => "");
    let json = null;
    try { json = text ? JSON.parse(text) : null; } catch {}
    return {ok: res.ok, status: res.status, json, text};
  } finally {
    clearTimeout(timer);
  }
}

function accountServiceBase(value, allowedOrigins) {
  const url = new URL(value);
  if (!allowedOrigins.includes(url.origin) || url.username || url.password ||
      url.pathname !== "/" || url.search || url.hash) {
    throw new Error("账号发现仅支持官方 HTTPS 服务地址");
  }
  return url.origin;
}

/** 构造官方 Claude Code CCR 请求头（对齐 claude 2.1.346）。 */
export function buildClaudeCcrHeaders(token, {orgUuid = "", includeBeta = true} = {}) {
  const headers = {
    "Authorization": `Bearer ${token}`,
    "Content-Type": "application/json",
    "anthropic-version": "2023-06-01",
    "anthropic-client-platform": "cli",
    "User-Agent": "claude-code/2.1.346",
  };
  if (includeBeta) headers["anthropic-beta"] = "ccr-byoc-2025-07-29";
  if (orgUuid) headers["x-organization-uuid"] = orgUuid;
  return headers;
}

function extractClaudeSessionMeta(raw) {
  const id = String(raw?.id || raw?.session_id || "").trim();
  if (!id) return null;
  const tags = Array.isArray(raw?.tags) ? raw.tags.map(t => String(t || "").trim()).filter(Boolean) : [];
  const nameTag = tags.find(t => t.startsWith("name:"))?.slice(5).trim() || "";
  const machineTag = tags.find(t => t.startsWith("machine-id:"))?.slice(11).trim() || "";
  const isRemoteControl = raw?.source === "remote-control" ||
    tags.some(t => t.startsWith("remote-control") || t === "rc-child") ||
    Boolean(raw?.self_hosted || raw?.environment_id);
  const sources = Array.isArray(raw?.config?.sources) ? raw.config.sources
    : (Array.isArray(raw?.session_context?.sources) ? raw.session_context.sources : []);
  const gitSrc = sources.find(s => s?.type === "git_repository") || null;
  const repo = String(gitSrc?.url || gitSrc?.repo || raw?.repo || "").trim();
  const status = ["archived", "deleted"].includes(String(raw?.status).toLowerCase())
    ? "archived"
    : String(raw?.worker_status || raw?.status || raw?.connection_status || "idle").trim();
  const updatedAt = raw?.updated_at || raw?.created_at || "";
  const updatedAtMs = typeof updatedAt === "number" ? updatedAt : (Date.parse(String(updatedAt)) || 0);
  const title = String(raw?.title || nameTag || id).replace(/\s+/g, " ").trim();
  return {
    id,
    engine: "claude",
    kind: "claude_ccr",
    title,
    machineName: nameTag || machineTag || "",
    status,
    isRemoteControl,
    connectable: !["archived", "deleted", "offline", "disconnected"].includes(status.toLowerCase()),
    repo,
    webUrl: `https://claude.ai/code/${encodeURIComponent(id)}`,
    updatedAtMs,
  };
}

/** 复用已登录 Claude 账号自动发现同账号下电脑端活跃的 CCR 远控会话。 */
export async function discoverClaudeDesktopSessions({
  home = DEFAULT_HOME,
  baseUrl = "https://api.anthropic.com",
  timeoutMs = DEFAULT_TIMEOUT_MS,
  fetchImpl = globalThis.fetch,
} = {}) {
  const cred = readClaudeAccountCredential(home);
  const account = {
    engine: "claude",
    loggedIn: cred.loggedIn,
    email: cred.email,
    plan: cred.plan,
    expired: cred.expired,
    setupCommand: "claude remote-control",
    setupHint: "在电脑的项目目录运行 claude remote-control，或在 Claude 中输入 /remote-control。然后刷新列表或扫描终端二维码",
  };
  if (!cred.loggedIn) {
    return {...account, ok: true, items: [], error: ""};
  }
  const cleanBase = accountServiceBase(baseUrl || "https://api.anthropic.com", ["https://api.anthropic.com"]);
  const urls = [
    `${cleanBase}/v1/code/sessions?limit=30&include_pinned_beyond_page=true`,
    `${cleanBase}/v1/sessions`,
  ];
  let lastErr = "";
  for (let i = 0; i < urls.length; i++) {
    try {
      const headers = buildClaudeCcrHeaders(cred.accessToken, {
        orgUuid: cred.orgUuid,
        includeBeta: i > 0 || Boolean(cred.orgUuid),
      });
      const res = await fetchJsonWithTimeout(urls[i], {method: "GET", headers}, {timeoutMs, fetchImpl});
      if (res.ok && res.json) {
        const list = [res.json.data, res.json.sessions, res.json.items, res.json].find(Array.isArray);
        if (!list) { lastErr = "无法识别 Claude 会话列表"; continue; }
        const items = list
          .map(extractClaudeSessionMeta)
          .filter(Boolean)
          .filter(item => item.status !== "archived")
          .sort((a, b) => Number(b.isRemoteControl) - Number(a.isRemoteControl) || (b.updatedAtMs - a.updatedAtMs));
        return {...account, ok: true, items, error: ""};
      }
      if (res.status === 401) return {...account, ok: false, expired: true, error: "请重新登录 Claude"};
      if (res.status === 403) return {...account, ok: false, error: "请确认 Claude 账号和组织的远程访问权限"};
      lastErr = `HTTP ${res.status}${res.json?.error?.message ? `：${res.json.error.message}` : ""}`;
    } catch (err) {
      lastErr = err?.name === "AbortError" ? "请求超时" : (err?.message || String(err));
    }
  }
  return {...account, ok: false, items: [], error: lastErr || "获取 Claude 远控会话失败"};
}

/** 复用已登录 ChatGPT 账号自动发现同账号下注册的 Codex 桌面远控环境。 */
export async function discoverCodexDesktopEnvironments({
  home = DEFAULT_HOME,
  baseUrl = "https://chatgpt.com",
  timeoutMs = DEFAULT_TIMEOUT_MS,
  fetchImpl = globalThis.fetch,
} = {}) {
  const cred = readCodexAccountCredential(home);
  const account = {
    engine: "codex",
    loggedIn: cred.loggedIn,
    hasApiKeyOnly: cred.hasApiKeyOnly,
    email: cred.email,
    plan: cred.plan,
    expired: cred.expired,
    setupCommand: "codex app-server --listen ws://0.0.0.0:4500 --ws-auth capability-token --ws-token-sha256 <SHA256>",
    setupHint: "在电脑启动 app-server 后填写 ws:// 地址即可在本应用内直接对话（点「配置直连」可自动生成令牌与命令），或改用 SSH。ChatGPT 官方配对二维码仅限官方 ChatGPT 手机应用。",
  };
  if (!cred.loggedIn) {
    return {...account, ok: true, items: [], error: ""};
  }
  const cleanBase = accountServiceBase(baseUrl, ["https://chatgpt.com"]);
  const headers = {
    "Authorization": `Bearer ${cred.accessToken}`,
    "Accept": "application/json",
    ...(cred.accountId ? {"ChatGPT-Account-Id": cred.accountId} : {}),
  };
  const items = new Map();
  const partial = error => ({...account, ok: false, items: Array.from(items.values()), error});
  const deadline = Date.now() + Math.min(timeoutMs * 2, 15_000);
  const seen = new Set();
  let cursor = "";
  // Only inventory remote-control hosts. Cloud task environments are not computers.
  for (const prefix of ["wham", "codex"]) {
    do {
      const remaining = deadline - Date.now();
      if (remaining <= 0) return partial("刷新超时，已保留本次获取的电脑");
      const url = new URL(`/backend-api/${prefix}/remote/control/environments`, cleanBase);
      url.searchParams.set("limit", "100");
      if (cursor) url.searchParams.set("cursor", cursor);
      try {
        const res = await fetchJsonWithTimeout(url.href, {method: "GET", headers},
          {timeoutMs: Math.min(timeoutMs, remaining), fetchImpl});
        if (res.status === 401) return {...account, ok: false, expired: true, error: "请重新登录 ChatGPT"};
        if (res.status === 403) return {...account, ok: false, error: "请在 ChatGPT 确认设备验证和工作区远控权限"};
        if (res.status === 404 && !cursor) break;
        if (!res.ok) return partial(`读取 ChatGPT 电脑列表失败 · HTTP ${res.status}`);
        const body = res.json;
        const rows = [body?.items, body?.environments, body?.data, body].find(Array.isArray);
        if (!rows) return partial("无法识别 ChatGPT 返回的电脑列表");
        for (const e of rows) {
          const id = String(e?.env_id || e?.environment_id || e?.server_id || e?.id || "").trim();
          if (!id || items.has(id)) continue;
          const machineName = String(e.host_name || e.hostname || e.server_name || "").trim();
          const title = String(e.display_name || e.server_name || e.label || e.name || "").trim() || machineName || id;
          const state = String(e.status || e.connection_status || "").trim().toLowerCase();
          const offline = e.online === false || /^(offline|archived|disconnected|deleted|disabled)$/.test(state);
          const status = offline ? "offline" : e.busy ? "busy" : state || (e.online ? "online" : "enrolled");
          let wsUrl = String(e.websocket_url || e.ws_url || "").trim();
          if (wsUrl) {
            try { splitCodexAddress(wsUrl); } catch { wsUrl = ""; }
          }
          items.set(id, {
            id, engine: "codex", kind: wsUrl ? "codex_ws" : "codex_remote_control", title, machineName, status,
            isRemoteControl: true, connectable: !offline && Boolean(wsUrl), wsUrl,
            webUrl: "https://chatgpt.com/codex",
            updatedAtMs: Date.parse(String(e.updated_at || e.last_seen_at || "")) || 0,
          });
        }
        cursor = String(body?.cursor || body?.next_cursor || "").trim();
        if (!cursor) return {...account, ok: true, items: Array.from(items.values()), error: ""};
        if (seen.has(cursor) || seen.size >= 9) return partial("电脑列表未完整返回，请在 ChatGPT 查看");
        seen.add(cursor);
      } catch (err) {
        return partial(err?.name === "AbortError" ? "刷新电脑列表超时" : "无法读取 ChatGPT 电脑列表，请检查网络");
      }
    } while (cursor);
  }
  return partial("此账号暂未提供电脑列表，请在 ChatGPT 查看");
}

function normalizeAntigravityInstanceStatus(raw) {
  const s = String(raw || "").trim().toLowerCase();
  if (!s || s === "unknown" || s === "instance_status_unspecified") return "unknown";
  if (s === "online" || s === "connected" || s === "instance_status_connected") return "online";
  if (s === "idle" || s === "instance_status_idle") return "idle";
  if (s === "busy" || s === "running" || s === "instance_status_busy" || s === "instance_status_running") return "busy";
  if (s === "offline" || s === "disconnected" || s === "instance_status_disconnected") return "offline";
  return s;
}

/** 复用已登录 Google 账号自动发现同账号下注册的 Antigravity 桌面远控实例（Boq ApiService/ListInstances）。 */
export async function discoverAntigravityDesktopInstances({
  home = DEFAULT_HOME,
  baseUrls = [
    "https://antigravity.google.com",
    "https://daily-cloudcode-pa.googleapis.com",
    "https://cloudcode-pa.googleapis.com",
  ],
  timeoutMs = DEFAULT_TIMEOUT_MS,
  fetchImpl = globalThis.fetch,
} = {}) {
  const cred = readAntigravityAccountCredential(home);
  const account = {
    engine: "antigravity",
    loggedIn: cred.loggedIn,
    email: cred.email,
    plan: "",
    expired: cred.expired,
    setupCommand: "agy remote-control start",
    setupHint: "在电脑端登录同一 Google 账号，启动远控后打开官方网页。应用内直连请使用 SSH。",
  };
  if (!cred.loggedIn) {
    return {...account, ok: true, items: [], error: ""};
  }
  const headers = {
    "Authorization": `Bearer ${cred.accessToken}`,
    "Content-Type": "application/json",
    "Accept": "application/json",
  };
  const allowedOrigins = [
    "https://antigravity.google.com",
    "https://daily-cloudcode-pa.googleapis.com",
    "https://cloudcode-pa.googleapis.com",
  ];
  let lastErr = "";
  let sawNotFoundOnly = false;
  for (const rawBase of (Array.isArray(baseUrls) ? baseUrls : [baseUrls])) {
    if (!rawBase) continue;
    try {
      const cleanBase = accountServiceBase(rawBase, allowedOrigins);
      const endpointUrl = cleanBase === "https://antigravity.google.com"
        ? `${cleanBase}/$rpc/devtools_jetski_boq_api_proto.ApiService/ListInstances`
        : `${cleanBase}/v1internal:listInstances`;
      const res = await fetchJsonWithTimeout(
        endpointUrl,
        {method: "POST", headers, body: "{}"},
        {timeoutMs, fetchImpl},
      );
      if (res.ok && res.json) {
        const rawList = Array.isArray(res.json.instances)
          ? res.json.instances
          : (Array.isArray(res.json.instanceDetails) ? res.json.instanceDetails : []);
        const items = rawList.map((inst, idx) => {
          const rawUuid = String(inst?.uuid || inst?.instanceId || inst?.id || "").trim();
          const uuid = rawUuid || `agy-inst-${idx}`;
          const meta = inst?.metadata || {};
          const title = String(meta.name || meta.instanceName || meta.hostname || meta.displayName || inst?.name || uuid).trim();
          const status = normalizeAntigravityInstanceStatus(inst?.status);
          const updatedAtMs = Date.parse(String(inst?.statusLastUpdatedAt || inst?.updatedAt || "")) || 0;
          return {
            id: uuid,
            engine: "antigravity",
            kind: "antigravity_remote_control",
            title,
            machineName: String(meta.hostname || meta.instanceName || meta.name || "").trim(),
            status,
            isRemoteControl: true,
            connectable: false,
            webUrl: rawUuid ? `https://antigravity.google.com/r/${encodeURIComponent(rawUuid)}` : "https://antigravity.google.com",
            updatedAtMs,
          };
        });
        return {...account, ok: true, items, error: ""};
      }
      if (res.status === 401) return {...account, ok: false, expired: true, error: "请重新登录 Antigravity"};
      if (res.status === 403) return {...account, ok: false, error: "请在官方控制台确认 Google 账号的远控权限"};
      if (res.status === 404) {
        sawNotFoundOnly = true;
        continue;
      }
      sawNotFoundOnly = false;
      lastErr = `HTTP ${res.status}`;
    } catch (err) {
      sawNotFoundOnly = false;
      lastErr = err?.name === "AbortError" ? "请求超时" : (err?.message || String(err));
    }
  }
  // Google Boq 远控代理地址由服务端动态下发，公共 cloudcode-pa 端点返回 404 属正常，静默退回官方 Web 远控入口
  if (sawNotFoundOnly && !lastErr) {
    return {...account, ok: true, items: [], error: ""};
  }
  return {...account, ok: false, items: [], error: lastErr || "获取 Antigravity 远控实例失败"};
}

/** 并行发现三大桌面端同账号在线会话/实例。 */
export async function discoverDesktopTargets(opts = {}) {
  const perAttempt = opts.timeoutMs ?? 5_500;
  const [claude, codex, antigravity] = await Promise.all([
    discoverClaudeDesktopSessions({
      home: opts.home,
      baseUrl: opts.claudeBaseUrl,
      timeoutMs: perAttempt,
      fetchImpl: opts.fetchImpl,
    }),
    discoverCodexDesktopEnvironments({
      home: opts.home,
      baseUrl: opts.codexBaseUrl,
      timeoutMs: perAttempt,
      fetchImpl: opts.fetchImpl,
    }),
    discoverAntigravityDesktopInstances({
      home: opts.home,
      baseUrls: opts.antigravityBaseUrls,
      timeoutMs: perAttempt,
      fetchImpl: opts.fetchImpl,
    }),
  ]);
  return {
    ok: true,
    refreshedAt: Date.now(),
    engines: {claude, codex, antigravity},
  };
}

/**
 * 统一解析桌面端二维码、链接或配对文本（手机扫码 -> 电脑桌面端）：
 * 1) Claude Code Remote QR: https://claude.ai/code/cse_* | session_* | ?session=...
 * 2) Codex WebSocket QR: ws://host:port | wss://host:port（支持 ?token= / #token= 自动提取 Bearer Token）
 * 3) Codex ChatGPT / 配对码: https://chatgpt.com/codex... 或配对 JSON
 * 4) Antigravity Remote / DesktopHost: https://antigravity.google.com/... 或 ECDSA P-256 PEM 公钥 / antigravity://pair
 * 5) SSH URI: ssh://user@host:port/remoteCwd?engine=codex|claude|antigravity
 * 6) PurrCat JSON 远端端点或 PC Agent 识别
 */
export function officialWebService(raw) {
  if (!/^https:\/\//i.test(raw) || /[\s\\]/.test(raw)) return null;
  let url;
  try { url = new URL(raw); } catch { return null; }
  const [, authority, pathname] = /^https:\/\/([^/?#]+)([^?#]*)/i.exec(raw) || [];
  if (!authority || ![url.hostname, url.hostname + ":443"].includes(authority.toLowerCase())) return null;
  if (url.protocol !== "https:" || url.username || url.password || url.port) return null;
  if (!/^(?:\/[A-Za-z0-9._~-]*)*$/.test(pathname) || pathname.split("/").some(p => p === "." || p === "..")) return null;
  if (url.hostname === "claude.ai" && /^\/code(?:\/|$)/.test(pathname)) return "claude";
  if (["chatgpt.com", "www.chatgpt.com"].includes(url.hostname) && /^\/codex(?:\/|$)/.test(pathname)) return "codex";
  if (url.hostname === "antigravity.google.com") {
    return ["", "/", "/pair", "/pair/", "/remote", "/remote/"].includes(pathname)
      || pathname.startsWith("/remote/")
      || pathname.startsWith("/r/")
      ? "antigravity"
      : null;
  }
  return null;
}

function codexPairingAction(code) {
  if (typeof code !== "string" || !/^[A-Za-z0-9._~+/=-]{1,2048}$/.test(code)) throw new Error("Codex 配对码无效");
  return {
    ok: true, action: "open_web", engine: "codex", label: "配对 ChatGPT 设备",
    webUrl: "https://chatgpt.com/codex/pair?pairing_code=" + encodeURIComponent(code),
    detail: "此二维码仅限官方 ChatGPT 手机应用配对，网页登录无法回传到本应用。如需在本应用内直接对话，请使用 WebSocket 或 SSH 直连电脑。",
  };
}

export function parseRemoteQrPayload(rawInput) {
  const raw = String(rawInput || "").trim();
  if (!raw) throw new Error("二维码内容为空");

  // 1. JSON 格式（PurrCat 远端端点 / DesktopHost / PC Agent）
  if (raw.startsWith("{") && raw.endsWith("}")) {
    let obj;
    try { obj = JSON.parse(raw); } catch { obj = null; }
    if (obj && typeof obj === "object") {
      if (Object.hasOwn(obj, "pairingCode")) {
        const expires = Number(obj.expiresAt);
        if (obj.expiresAt != null && (!Number.isFinite(expires) || (expires < 1e12 ? expires * 1000 : expires) <= Date.now())) {
          throw new Error("Codex 配对码已过期，请在电脑上重新生成");
        }
        return codexPairingAction(obj.pairingCode);
      }
      if (obj.transport && ["usb", "lan", "ssh", "relay", "public"].includes(String(obj.transport)) && obj.token && !obj.kind) {
        return {
          ok: true,
          action: "pc_agent_hint",
          engine: "pc",
          label: "PurrCat 电脑操控配对码",
          detail: "已识别电脑配对信息，请在「设置 → 电脑操控」中导入。",
          raw,
        };
      }
      const kind = String(obj.kind || "").trim() || inferKindFromJson(obj);
      if (kind) {
        const engine = kind.startsWith("codex_") ? "codex"
          : kind.startsWith("claude_") ? "claude"
          : "antigravity";
        const ws = kind === "codex_ws" ? splitCodexAddress(obj.url) : null;
        const token = String(obj.bearerToken || obj.token || "").trim();
        if (ws?.bearerToken && token && token !== ws.bearerToken) throw new Error("地址与输入的令牌不一致");
        const pubKey = String(obj.desktopHostPubKey || obj.pubKey || obj.publicKey || "").trim();
        return {
          ok: true,
          action: "upsert_endpoint",
          engine,
          label: String(obj.name || obj.title || kind),
          endpoint: {
            engine,
            kind,
            name: String(obj.name || obj.title || obj.sshHost || (ws && new URL(ws.url).host) || kind).trim().slice(0, 80),
            url: ws?.url || String(obj.url || "").trim(),
            socketPath: String(obj.socketPath || "").trim(),
            sshHost: String(obj.sshHost || obj.host || "").trim(),
            sshUser: String(obj.sshUser || obj.user || "").trim(),
            sshPort: (() => {
              if (!kind.endsWith("_ssh")) return 22;
              const rawPort = obj.sshPort !== undefined && obj.sshPort !== null ? obj.sshPort
                : (obj.port !== undefined && obj.port !== null ? obj.port : 22);
              const parsed = typeof rawPort === "number" ? rawPort : Number(String(rawPort).trim());
              if (!Number.isInteger(parsed) || parsed < 1 || parsed > 65535) throw new Error("SSH 端口无效");
              return parsed;
            })(),
            remoteCwd: String(obj.remoteCwd || obj.cwd || "").trim(),
            remoteBinary: String(obj.remoteBinary || "").trim(),
            sessionId: String(obj.sessionId || "").trim(),
            bearerToken: token || ws?.bearerToken || "",
            accountAuth: obj.accountAuth === true || (!obj.bearerToken && !obj.token && kind === "claude_ccr"),
            desktopHostPubKey: pubKey,
            ...(pubKey ? {desktopHostFingerprint: computeDesktopHostShortFingerprint(pubKey)} : {}),
            localOnlyGuard: true,
          },
        };
      }
    }
  }

  // 2. PEM 公钥（Antigravity DesktopHost ECDSA P-256）
  if (raw.includes("BEGIN PUBLIC KEY")) {
    const fp = computeDesktopHostShortFingerprint(raw);
    return {
      ok: true,
      action: "upsert_endpoint",
      engine: "antigravity",
      label: `Antigravity DesktopHost · ${fp}`,
      endpoint: {
        engine: "antigravity",
        kind: "antigravity_desktop_host",
        name: `DesktopHost ${fp.slice(0, 9)}`,
        desktopHostPubKey: raw,
        desktopHostFingerprint: fp,
        localOnlyGuard: true,
      },
    };
  }

  // 3. Claude Code Remote Control URL (https://claude.ai/code/cse_... | session_...)
  const service = officialWebService(raw);
  let sessionId = raw.match(/^(?:cse|session)_[A-Za-z0-9_-]{8,}$/)?.[0];
  if (service === "claude") {
    const url = new URL(raw);
    const candidate = url.pathname.match(/^\/code\/((?:cse|session)_[A-Za-z0-9_-]+)\/?$/)?.[1]
      || url.searchParams.get("session") || url.searchParams.get("session_id");
    sessionId = candidate && /^(?:cse|session)_[A-Za-z0-9_-]+$/.test(candidate) ? candidate : null;
  }
  if (sessionId) {
    return {
      ok: true,
      action: "upsert_endpoint",
      engine: "claude",
      label: `Claude 桌面会话 · ${sessionId.slice(0, 14)}`,
      endpoint: {
        engine: "claude",
        kind: "claude_ccr",
        name: `Claude 桌面 · ${sessionId.slice(-6)}`,
        url: "https://api.anthropic.com",
        sessionId,
        accountAuth: true,
        webUrl: `https://claude.ai/code/${encodeURIComponent(sessionId)}`,
        localOnlyGuard: true,
      },
    };
  }

  // 4. Codex WebSocket直连 URL (ws:// 或 wss://，自动剥离并保存 ?token= / #token=)
  if (/^wss?:\/\//i.test(raw)) {
    const parsed = new URL(raw);
    const {url: cleanUrl, bearerToken} = splitCodexAddress(raw);
    const hostLabel = parsed.host || cleanUrl;
    return {
      ok: true,
      action: "upsert_endpoint",
      engine: "codex",
      label: `Codex 桌面 · ${hostLabel}`,
      endpoint: {
        engine: "codex",
        kind: "codex_ws",
        name: `Codex 桌面 · ${hostLabel}`,
        url: cleanUrl,
        bearerToken,
        localOnlyGuard: true,
      },
    };
  }

  // 5. SSH URI (ssh://user@host:port/path?engine=codex|claude|antigravity)
  if (/^ssh:\/\//i.test(raw)) {
    const parsed = new URL(raw);
    const engParam = String(parsed.searchParams.get("engine") || "codex").trim().toLowerCase();
    if (!["codex", "claude", "antigravity"].includes(engParam) || parsed.password || !parsed.hostname || parsed.port === "0") throw new Error("SSH 地址或引擎无效");
    const engine = engParam;
    const kind = `${engine}_ssh`;
    const sshHost = parsed.hostname;
    const sshUser = decodeURIComponent(parsed.username || "");
    const sshPort = Number(parsed.port || 22) || 22;
    const remoteCwd = decodeURIComponent(parsed.pathname || "").replace(/^\/+/, "/");
    return {
      ok: true,
      action: "upsert_endpoint",
      engine,
      label: `${engine} SSH · ${sshHost}`,
      endpoint: {
        engine,
        kind,
        name: `${engine === "codex" ? "Codex" : engine === "claude" ? "Claude" : "Antigravity"} · ${sshHost}`,
        sshHost,
        sshUser,
        sshPort,
        remoteCwd: remoteCwd === "/" ? "" : remoteCwd,
        localOnlyGuard: true,
      },
    };
  }

  // 6. Antigravity Remote Control URL / antigravity://pair
  if (service === "antigravity" || raw.split("?")[0].toLowerCase() === "antigravity://pair") {
    let pubKey = "";
    let name = "Antigravity 桌面端";
    try {
      const u = new URL(raw);
      pubKey = String(u.searchParams.get("pubkey") || u.searchParams.get("public_key") || "").trim();
      const inst = String(u.searchParams.get("instance") || u.searchParams.get("name") || "").trim();
      if (inst) name = `Antigravity · ${inst}`;
    } catch {}
    if (pubKey) {
      const fp = computeDesktopHostShortFingerprint(pubKey);
      return {
        ok: true,
        action: "upsert_endpoint",
        engine: "antigravity",
        label: `${name} · ${fp}`,
        endpoint: {
          engine: "antigravity",
          kind: "antigravity_desktop_host",
          name,
          desktopHostPubKey: pubKey,
          desktopHostFingerprint: fp,
          webUrl: service === "antigravity" ? raw : "https://antigravity.google.com",
          localOnlyGuard: true,
        },
      };
    }
    return {
      ok: true,
      action: "open_web",
      engine: "antigravity",
      label: name,
      webUrl: service === "antigravity" ? raw : "https://antigravity.google.com",
      detail: "已识别 Antigravity 远控链接，将在浏览器中打开。请使用同一 Google 账号登录。",
    };
  }

  // 7. Codex ChatGPT 远控链接或配对二维码
  if (service === "codex") {
    const url = new URL(raw);
    if (/^\/codex\/pair\/?$/.test(url.pathname)) {
      const entries = [...url.searchParams];
      if (entries.length !== 1 || entries[0][0] !== "pairing_code" || raw.includes("#")) throw new Error("Codex 配对链接无效");
      return codexPairingAction(entries[0][1]);
    }
    return {
      ok: true,
      action: "open_web",
      engine: "codex",
      label: "ChatGPT Codex 远控",
      webUrl: raw,
      detail: "请在 ChatGPT 中选择已配对的电脑。",
    };
  }

  // 8. 通用 claude.ai/code 链接
  if (service === "claude") {
    return {
      ok: true,
      action: "open_web",
      engine: "claude",
      label: "Claude Code 远控页",
      webUrl: raw,
      detail: "claude.ai/code 链接未指定会话。可直接打开，或点击「刷新同账号」查看会话列表。",
    };
  }

  throw new Error("无法识别二维码。支持 Claude 远控链接、Codex ws:// 或 wss:// 地址、SSH URI、Antigravity 链接或公钥及 JSON 配置");
}

function inferKindFromJson(obj) {
  const eng = String(obj.engine || "").trim().toLowerCase();
  if (obj.desktopHostPubKey || obj.pubKey || obj.publicKey) return "antigravity_desktop_host";
  if (obj.sessionId && /^((?:cse|session)_)/i.test(String(obj.sessionId))) return "claude_ccr";
  if (obj.url && /^wss?:\/\//i.test(String(obj.url))) return "codex_ws";
  if (obj.socketPath) return "codex_daemon";
  if (obj.sshHost || obj.host) {
    if (eng === "claude") return "claude_ssh";
    if (eng === "antigravity") return "antigravity_ssh";
    return "codex_ssh";
  }
  return "";
}
