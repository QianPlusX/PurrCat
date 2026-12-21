import dns from "node:dns/promises";
import fs from "node:fs/promises";
import net from "node:net";
import path from "node:path";
import {isPublicAddress, publicAddresses} from "./web-fetch-proxy.mjs";
import {writeJsonAtomicFsync} from "./plugin-store.mjs";
import {appendSecurityEvent} from "./security-event-log.mjs";

const MAX_NET_RESPONSE_BYTES = 512 * 1024;
const MAX_NET_REDIRECTS = 5;
const MAX_SECRETS_PER_PLUGIN = 64;
const MAX_SECRET_VALUE_BYTES = 16 * 1024;
const SECRET_KEY_RE = /^[A-Za-z0-9_.-]{1,64}$/;
const ALLOWED_HTTP_METHODS = new Set(["GET", "HEAD", "POST", "PUT", "PATCH", "DELETE"]);
const FORBIDDEN_REQUEST_HEADERS = new Set(["host", "connection", "content-length", "transfer-encoding", "upgrade", "proxy-authorization"]);

/** 敏感工作区写保护黑名单（防止持有 workspace.write 的沙箱插件篡改 git 钩子、密钥或运行内核）。 */
const WORKSPACE_WRITE_DENY_PATTERNS = [
  /(?:^|\/)\.git(?:\/|$)/i,
  /(?:^|\/)\.env(?:\.[^/]+)?$/i,
  /(?:^|\/)\.ssh(?:\/|$)/i,
  /(?:^|\/)\.galiais(?:\/|$)/i,
  /(?:^|\/)\.(?:npmrc|gitconfig|netrc|pypirc)$/i,
  /(?:^|\/)\.(?:claude|codex|agents)(?:\/|$)/i,
  /(?:^|\/)PurrCat\/runtime\/[^/]+\.(?:m?js|cjs|sh|c)$/i,
  /(?:^|\/)node_modules\/\.bin(?:\/|$)/i,
];

const WORKSPACE_READ_DENY_PATTERNS = [
  /(?:^|\/)\.env(?:\.[^/]+)?$/i,
  /(?:^|\/)\.git\/config$/i,
  /(?:^|\/)\.ssh(?:\/|$)/i,
  /(?:^|\/)\.galiais(?:\/|$)/i,
  /(?:^|\/)\.(?:npmrc|netrc|pypirc)$/i,
  /(?:^|\/)\.(?:claude|codex)\/[^/]*cred/i,
];

export function isWorkspaceWritePathDenied(relPath) {
  const norm = String(relPath || "").replace(/\\/g, "/").replace(/^\/+/, "");
  return WORKSPACE_WRITE_DENY_PATTERNS.some(re => re.test(norm));
}

export function isWorkspaceReadPathDenied(relPath) {
  const norm = String(relPath || "").replace(/\\/g, "/").replace(/^\/+/, "");
  return WORKSPACE_READ_DENY_PATTERNS.some(re => re.test(norm));
}

export function mergePluginSettingsSafely(schema, currentSettings, incomingSettings) {
  const merged = {...(currentSettings || {})};
  const props = schema && typeof schema === "object" && schema.properties && typeof schema.properties === "object" ? schema.properties : {};
  for (const [k, v] of Object.entries(incomingSettings || {})) {
    const isSecret = Boolean(props[k]?.secret || props[k]?.format === "password" || /secret|token|password|apikey|api_key/i.test(k));
    if (isSecret && v === "••••••••") continue;
    merged[k] = v;
  }
  return merged;
}

export function redactPluginSettingsView(schema, settings) {
  const out = {...(settings || {})};
  const props = schema && typeof schema === "object" && schema.properties && typeof schema.properties === "object" ? schema.properties : {};
  for (const k of Object.keys(out)) {
    const isSecret = Boolean(props[k]?.secret || props[k]?.format === "password" || /secret|token|password|apikey|api_key/i.test(k));
    if (isSecret && out[k]) out[k] = "••••••••";
  }
  return out;
}

export function isDomainAllowedByManifest(hostname, allowedDomains = []) {
  const host = String(hostname || "").trim().toLowerCase().replace(/\.$/, "");
  if (!host || !Array.isArray(allowedDomains) || allowedDomains.length === 0) return false;
  for (const rawRule of allowedDomains) {
    const rule = String(rawRule || "").trim().toLowerCase().replace(/\.$/, "");
    if (!rule) continue;
    if (rule === host) return true;
    if (rule.startsWith("*.")) {
      const suffix = rule.slice(1); // ".example.com"
      if (host.endsWith(suffix) && host.length > suffix.length) return true;
    }
  }
  return false;
}

async function assertPublicHost(hostname, lookupImpl = dns.lookup) {
  const cleanHost = String(hostname || "").trim().toLowerCase().replace(/^\[|\]$/g, "");
  if (!cleanHost || cleanHost === "localhost" || cleanHost.endsWith(".localhost") || cleanHost.endsWith(".local")) {
    throw new Error(`禁止访问本地或保留域名：${hostname}`);
  }
  if (net.isIP(cleanHost)) {
    if (!isPublicAddress(cleanHost)) throw new Error(`禁止访问非公网地址：${cleanHost}`);
    return;
  }
  try {
    await publicAddresses(cleanHost, host => lookupImpl(host, {all: true, verbatim: true}));
  } catch (err) {
    if (err?.code === "PRIVATE_ADDRESS") {
      throw new Error(`目标域名解析到非公网地址（已拦截 SSRF）：${cleanHost}`);
    }
    throw err;
  }
}

/**
 * 严格受控 HTTPS 请求（供 Capability Broker `net.http` 与 `hostAutomation.httpGet` 共用）：
 * - 强制 HTTPS（拒绝协议降级）
 * - 每跳重定向独立校验目标域名白名单 + DNS 公网地址（阻断 SSRF / 内网元数据）
 * - 流式字节上限控制（防止 OOM）
 */
export async function safeHttpsFetch(rawUrl, {
  method = "GET",
  headers = {},
  body = undefined,
  timeoutMs = 10_000,
  maxBytes = MAX_NET_RESPONSE_BYTES,
  allowedDomains = null,
  signal = null,
  fetchImpl = globalThis.fetch,
  lookupImpl = dns.lookup,
} = {}) {
  const cleanMethod = String(method || "GET").trim().toUpperCase();
  if (!ALLOWED_HTTP_METHODS.has(cleanMethod)) {
    throw new Error(`不支持的 HTTP 方法：${cleanMethod}`);
  }
  const cleanHeaders = {};
  if (headers && typeof headers === "object" && !Array.isArray(headers)) {
    for (const [k, v] of Object.entries(headers)) {
      const lk = String(k || "").trim().toLowerCase();
      if (!lk || FORBIDDEN_REQUEST_HEADERS.has(lk) || /[\r\n\0]/.test(lk)) continue;
      const sv = String(v ?? "");
      if (/[\r\n\0]/.test(sv)) continue;
      cleanHeaders[k] = sv.slice(0, 4096);
    }
  }
  let bodyPayload = undefined;
  if (body !== undefined && body !== null && !["GET", "HEAD"].includes(cleanMethod)) {
    bodyPayload = typeof body === "string" ? body : JSON.stringify(body);
    if (Buffer.byteLength(bodyPayload, "utf8") > 256 * 1024) {
      throw new Error("请求体超过 256 KiB 上限");
    }
  }

  const effectiveTimeout = Math.max(1000, Math.min(20_000, Number(timeoutMs) || 10_000));
  const effectiveMaxBytes = Math.max(1024, Math.min(MAX_NET_RESPONSE_BYTES, Number(maxBytes) || MAX_NET_RESPONSE_BYTES));
  const signals = [AbortSignal.timeout(effectiveTimeout)];
  if (signal) signals.push(signal);
  const combinedSignal = AbortSignal.any(signals);

  let currentUrl = new URL(String(rawUrl || "").trim());
  const startedAt = Date.now();
  let hops = 0;

  while (true) {
    if (currentUrl.protocol !== "https:") {
      throw new Error(`仅允许 https:// 地址，已拦截：${currentUrl.protocol}`);
    }
    if (currentUrl.username || currentUrl.password) {
      throw new Error("禁止在 URL 中嵌入凭据");
    }
    if (allowedDomains !== null && !isDomainAllowedByManifest(currentUrl.hostname, allowedDomains)) {
      throw new Error(`域名未在插件 allowedDomains 白名单中声明：${currentUrl.hostname}`);
    }
    await assertPublicHost(currentUrl.hostname, lookupImpl);

    const res = await fetchImpl(currentUrl.href, {
      method: hops > 0 && cleanMethod !== "HEAD" ? "GET" : cleanMethod,
      headers: cleanHeaders,
      body: hops > 0 ? undefined : bodyPayload,
      redirect: "manual",
      signal: combinedSignal,
    });

    if (res.status >= 300 && res.status < 400 && res.headers.get("location")) {
      if (hops >= MAX_NET_REDIRECTS) throw new Error("重定向次数超过安全上限");
      hops += 1;
      const nextUrl = new URL(res.headers.get("location"), currentUrl);
      if (nextUrl.protocol !== "https:") {
        throw new Error(`拦截不安全的重定向协议降级：${nextUrl.protocol}`);
      }
      // 跨主机重定向自动剥离 Authorization / Cookie，防止凭证外泄
      if (nextUrl.host !== currentUrl.host) {
        for (const key of Object.keys(cleanHeaders)) {
          if (["authorization", "cookie"].includes(key.toLowerCase())) delete cleanHeaders[key];
        }
      }
      currentUrl = nextUrl;
      await res.body?.cancel?.().catch(() => {});
      continue;
    }

    const chunks = [];
    let total = 0;
    let truncated = false;
    if (res.body && typeof res.body.getReader === "function") {
      const reader = res.body.getReader();
      try {
        while (true) {
          const {done, value} = await reader.read();
          if (done) break;
          const buf = Buffer.from(value);
          if (total + buf.length > effectiveMaxBytes) {
            const remain = effectiveMaxBytes - total;
            if (remain > 0) chunks.push(buf.subarray(0, remain));
            total = effectiveMaxBytes;
            truncated = true;
            await reader.cancel().catch(() => {});
            break;
          }
          chunks.push(buf);
          total += buf.length;
        }
      } finally {
        reader.releaseLock?.();
      }
    } else {
      const raw = Buffer.from(await res.arrayBuffer());
      if (raw.length > maxBytes) {
        chunks.push(raw.subarray(0, maxBytes));
        truncated = true;
      } else {
        chunks.push(raw);
      }
    }
    const text = Buffer.concat(chunks).toString("utf8");
    let json = null;
    try { json = JSON.parse(text); } catch {}
    const respHeaders = {};
    for (const [k, v] of res.headers.entries()) {
      if (["content-type", "etag", "last-modified", "x-ratelimit-remaining", "x-ratelimit-reset", "retry-after"].includes(k.toLowerCase())) {
        respHeaders[k.toLowerCase()] = v;
      }
    }
    return {
      ok: res.ok,
      status: res.status,
      statusCode: res.status,
      url: currentUrl.href,
      headers: respHeaders,
      latencyMs: Date.now() - startedAt,
      truncated,
      body: text,
      json,
    };
  }
}

/**
 * 每插件独立受保护秘钥库（0600 落盘于 ~/.galiais/plugins-secrets/<id>.json，绝不回显至 snapshot/logs）。
 */
export class PluginSecretVault {
  constructor(secretsRoot) {
    this.secretsRoot = secretsRoot;
    this.queues = new Map();
  }

  #fileFor(pluginId) {
    return path.join(this.secretsRoot, `${pluginId}.json`);
  }

  #serialize(pluginId, fn) {
    const prev = this.queues.get(pluginId) || Promise.resolve();
    const run = prev.then(fn, fn);
    const tail = run.catch(() => {});
    this.queues.set(pluginId, tail);
    tail.finally(() => { if (this.queues.get(pluginId) === tail) this.queues.delete(pluginId); });
    return run;
  }

  async #readMap(pluginId) {
    try {
      const parsed = JSON.parse(await fs.readFile(this.#fileFor(pluginId), "utf8"));
      return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : {};
    } catch (err) {
      if (err?.code === "ENOENT") return {};
      throw err;
    }
  }

  get(pluginId, key) {
    const cleanKey = String(key || "").trim();
    if (!SECRET_KEY_RE.test(cleanKey)) throw new Error(`无效秘钥键名：${key}`);
    return this.#serialize(pluginId, async () => {
      const map = await this.#readMap(pluginId);
      return Object.prototype.hasOwnProperty.call(map, cleanKey) ? map[cleanKey] : null;
    });
  }

  has(pluginId, key) {
    const cleanKey = String(key || "").trim();
    if (!SECRET_KEY_RE.test(cleanKey)) return Promise.resolve(false);
    return this.#serialize(pluginId, async () => {
      const map = await this.#readMap(pluginId);
      return Object.prototype.hasOwnProperty.call(map, cleanKey) && Boolean(map[cleanKey]);
    });
  }

  listKeys(pluginId) {
    return this.#serialize(pluginId, async () => Object.keys(await this.#readMap(pluginId)).sort());
  }

  set(pluginId, key, value) {
    const cleanKey = String(key || "").trim();
    if (!SECRET_KEY_RE.test(cleanKey)) throw new Error(`无效秘钥键名：${key}`);
    const strVal = String(value ?? "");
    if (strVal.includes("\0") || Buffer.byteLength(strVal, "utf8") > MAX_SECRET_VALUE_BYTES) {
      throw new Error("秘钥值包含非法字符或超过 16 KiB 上限");
    }
    return this.#serialize(pluginId, async () => {
      const map = await this.#readMap(pluginId);
      if (!Object.prototype.hasOwnProperty.call(map, cleanKey) && Object.keys(map).length >= MAX_SECRETS_PER_PLUGIN) {
        throw new Error(`单插件秘钥数量超过上限（${MAX_SECRETS_PER_PLUGIN}）`);
      }
      map[cleanKey] = strVal;
      await fs.mkdir(this.secretsRoot, {recursive: true, mode: 0o700});
      await writeJsonAtomicFsync(this.#fileFor(pluginId), map, 0o600);
      return true;
    });
  }

  delete(pluginId, key) {
    const cleanKey = String(key || "").trim();
    if (!SECRET_KEY_RE.test(cleanKey)) return Promise.resolve(false);
    return this.#serialize(pluginId, async () => {
      const map = await this.#readMap(pluginId);
      if (!Object.prototype.hasOwnProperty.call(map, cleanKey)) return false;
      delete map[cleanKey];
      await writeJsonAtomicFsync(this.#fileFor(pluginId), map, 0o600);
      return true;
    });
  }

  removeAll(pluginId) {
    return this.#serialize(pluginId, () => fs.rm(this.#fileFor(pluginId), {force: true}).catch(() => {}));
  }
}

/** 将设置了 `secret: true` 的 settings 字段脱敏，防止在 snapshot() / 日志中明文回显。 */
export function redactSecretSettings(settings = {}, settingsSchema = null) {
  if (!settings || typeof settings !== "object") return {};
  const props = settingsSchema?.properties;
  if (!props || typeof props !== "object") return {...settings};
  const out = {};
  for (const [k, v] of Object.entries(settings)) {
    const def = props[k];
    if (def?.secret === true || def?.format === "password") {
      out[k] = v ? "••••••••" : "";
    } else {
      out[k] = v;
    }
  }
  return out;
}

/**
 * 构建插件能力代理（Capability Broker v2）：
 * - 统一服务 `trusted-in-process` 与 `process-isolated` / `worker-isolated`
 * - 提供 `net.http`、`secrets.local`、`llm.invoke` 及受审计的 `workspace` 写保护校验
 */
export function createPluginBroker({
  home,
  secretsRoot,
  onInvokeLlm = null,
  fetchImpl = globalThis.fetch,
  lookupImpl = dns.lookup,
} = {}) {
  const vault = new PluginSecretVault(secretsRoot || path.join(home, ".galiais", "plugins-secrets"));
  const rateBuckets = new Map(); // `${pluginId}:${bucket}` -> number[]

  function checkRateLimit(pluginId, bucket, maxPerMinute) {
    const key = `${pluginId}:${bucket}`;
    const now = Date.now();
    const list = (rateBuckets.get(key) || []).filter(ts => now - ts <= 60_000);
    if (list.length >= maxPerMinute) {
      throw new Error(`插件 ${pluginId} 的 ${bucket} 调用频率超过每分钟 ${maxPerMinute} 次上限`);
    }
    list.push(now);
    rateBuckets.set(key, list);
  }

  function auditEvent(type, pluginId, detail = {}) {
    void appendSecurityEvent({
      homeDir: home,
      type,
      actor: `plugin:${pluginId}`,
      detail,
    }).catch(() => {});
  }

  return {
    vault,

    async fetchForPlugin(rec, rawUrl, opts = {}, signal = null) {
      const pluginId = rec.manifest.id;
      const allowedDomains = Array.isArray(rec.manifest.allowedDomains) ? rec.manifest.allowedDomains : [];
      if (!allowedDomains.length) {
        throw new Error(`插件 ${pluginId} 申请了 net.http，但未在 manifest.allowedDomains 声明允许访问的域名`);
      }
      checkRateLimit(pluginId, "net.http", 30);
      try {
        const res = await safeHttpsFetch(rawUrl, {
          ...opts,
          allowedDomains,
          signal,
          fetchImpl,
          lookupImpl,
        });
        auditEvent("plugin.net.fetch", pluginId, {url: res.url, status: res.status, ok: res.ok});
        return res;
      } catch (err) {
        auditEvent("plugin.net.blocked", pluginId, {url: String(rawUrl || "").slice(0, 200), error: err?.message || String(err)});
        throw err;
      }
    },

    async invokeLlmForPlugin(rec, req = {}, signal = null) {
      const pluginId = rec.manifest.id;
      if (typeof onInvokeLlm !== "function") {
        throw new Error("宿主尚未连接模型推理通道，请先配置并启用默认模型服务商");
      }
      checkRateLimit(pluginId, "llm.invoke", 15);
      const prompt = typeof req.prompt === "string" ? req.prompt.slice(0, 64_000) : "";
      const system = typeof req.system === "string" ? req.system.slice(0, 16_000) : "";
      const messages = Array.isArray(req.messages)
        ? req.messages.slice(-24).map(m => ({
            role: ["user", "assistant", "system"].includes(m?.role) ? m.role : "user",
            content: String(m?.content ?? m?.text ?? "").slice(0, 32_000),
          }))
        : (prompt ? [{role: "user", content: prompt}] : []);
      if (!messages.length) throw new Error("llm.invoke 需要非空的 prompt 或 messages");
      const maxTokens = Math.max(32, Math.min(4096, Number(req.maxTokens) || 1024));
      const temperature = Number.isFinite(Number(req.temperature))
        ? Math.max(0, Math.min(2, Number(req.temperature)))
        : undefined;
      auditEvent("plugin.llm.invoke", pluginId, {model: String(req.model || "default"), messageCount: messages.length, maxTokens});
      return await onInvokeLlm({
        pluginId,
        model: typeof req.model === "string" ? req.model.trim() : "",
        system,
        messages,
        maxTokens,
        temperature,
        signal,
      });
    },

    assertWorkspaceReadAllowed(rec, relPath) {
      const pluginId = rec.manifest.id;
      const norm = String(relPath || "").replace(/\\/g, "/").replace(/^\/+/, "");
      if (norm && isWorkspaceReadPathDenied(norm)) {
        auditEvent("plugin.workspace.read_denied", pluginId, {path: relPath});
        throw new Error(`安全拦截：插件禁止读取敏感路径 ${relPath}`);
      }
      const scopes = Array.isArray(rec.manifest.workspaceScopes) ? rec.manifest.workspaceScopes : [];
      if (scopes.length > 0 && norm) {
        const matched = scopes.some(sc => {
          const prefix = String(sc || "").replace(/\\/g, "/").replace(/^\/+|\/+$/g, "");
          return prefix && (norm === prefix || norm.startsWith(`${prefix}/`));
        });
        if (!matched) {
          auditEvent("plugin.workspace.read_scope_denied", pluginId, {path: relPath, scopes});
          throw new Error(`安全拦截：路径 ${relPath} 超出插件声明的 workspaceScopes 授权范围`);
        }
      }
    },

    assertWorkspaceWriteAllowed(rec, relPath) {
      const pluginId = rec.manifest.id;
      if (isWorkspaceWritePathDenied(relPath)) {
        auditEvent("plugin.workspace.write_denied", pluginId, {path: relPath});
        throw new Error(`安全拦截：插件禁止写入敏感路径 ${relPath}`);
      }
      const scopes = Array.isArray(rec.manifest.workspaceScopes) ? rec.manifest.workspaceScopes : [];
      if (scopes.length > 0) {
        const norm = String(relPath || "").replace(/\\/g, "/").replace(/^\/+/, "");
        const matched = scopes.some(sc => {
          const prefix = String(sc || "").replace(/\\/g, "/").replace(/^\/+|\/+$/g, "");
          return prefix && (norm === prefix || norm.startsWith(`${prefix}/`));
        });
        if (!matched) {
          auditEvent("plugin.workspace.scope_denied", pluginId, {path: relPath, scopes});
          throw new Error(`安全拦截：路径 ${relPath} 超出插件声明的 workspaceScopes 授权范围`);
        }
      }
      auditEvent("plugin.workspace.write", pluginId, {path: relPath});
    },
  };
}
