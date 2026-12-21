/**
 * Server-side web tools for models reached through a custom provider whose
 * backend can't search or fetch by itself.
 *
 * The Claude CLI is given plain `web_search` and `web_fetch` function tools
 * instead of Anthropic's server tools (`web_search_20250305`,
 * `web_fetch_20250910`), whose calls a third-party Anthropic-compatible
 * endpoint would reject. This module runs the searches in the host and hands
 * the pages back to the model as the tool's ordinary output. Each page's
 * title, address and what it says go to the model as the search API returned
 * them; no model is asked to read a page first.
 *
 * `web_fetch` reads the page the agent names with the host's own fetch
 * (web-fetch-proxy.mjs), from public addresses only. Only the tool *result*
 * reaches the model, never the query or URL on the provider's side: both are
 * the tool's JSON arguments, so a provider that can't see them can't search
 * or fetch for them.
 */

import {webFetch, WEB_FETCH_TOOL_NAME, WEB_FETCH_TOOL_SPEC} from "./web-fetch-proxy.mjs";
import {readDownloadNetwork} from "./download-network.mjs";
import {resolveEffectiveProxyUrl, proxiedFetch} from "./provider-gateway.mjs";

const YOU_FREE_SEARCH_URL = "https://api.you.com/v1/agents/search";
const DOMAIN_RE = /^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$/i;

/** How many pages a search is asked for when the tool names no count. */
export const DEFAULT_SEARCH_COUNT = 6;
/** The most pages one search may name (Brave and Tavily cap at 20). */
export const MAX_SEARCH_COUNT = 20;
/** The most of a page's text a hit carries, in characters. */
export const PAGE_TEXT_CHARS = 1500;
/** The most pages a single text result hands the model, in characters. */
export const RESULTS_TEXT_CHARS = 20_000;
/** A search API's refusal code: it won't search with this key right now. */
const REFUSAL_STATUSES = new Set([401, 402, 403, 429, 432, 433]);
const QUERY_MAX_CHARS = {deepseek: 128, volcengine: 100, contextdev: 500};
/** How long one search API may take; the MCP tool's own timeout is longer. */
const SEARCH_TIMEOUT_MS = 20_000;
/** Upper bound on a search API response body to guard mobile memory against misbehaving endpoints. */
export const MAX_SEARCH_RESPONSE_BYTES = 2 << 20;
/** How many same-host redirects one search request may follow. */
const MAX_SEARCH_REDIRECTS = 3;
/** The statuses a search API's redirect may carry. */
const REDIRECT_STATUSES = new Set([301, 302, 303, 307, 308]);

/**
 * Validates a saved search configuration. Keys must be plain, non-empty
 * strings; `url` must be an absolute http(s) address without query or hash.
 * The result always has every field, so callers never branch on missing ones.
 */
export function normalizeWebSearchConfig(raw) {
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) throw new Error("网页搜索配置必须为 JSON 对象");
  const api = raw.api ?? "none";
  if (typeof api !== "string" || !api.trim()) throw new Error("网页搜索 API 无效");
  const text = (value, label) => {
    if (value === undefined || value === null) return "";
    if (typeof value !== "string") throw new Error(`${label}必须为字符串`);
    if (/[\s\x00-\x1f]/.test(value.trim())) throw new Error(`${label}不能包含空白字符`);
    return value.trim();
  };
  const key = text(raw.key, "网页搜索 API Key");
  const urlText = text(raw.url, "网页搜索 API 地址");
  let url = "";
  if (urlText) {
    let parsed;
    try { parsed = new URL(urlText); } catch { throw new Error("网页搜索 API 地址格式无效"); }
    if (!["http:", "https:"].includes(parsed.protocol) || !parsed.hostname || parsed.search || parsed.hash) {
      throw new Error("网页搜索 API 地址必须是 http(s) 绝对地址，且不能带查询参数或片段");
    }
    url = parsed.toString().replace(/\/+$/, "");
  }
  return {api: api.trim(), key, url};
}

/** Whether `config` names an API that can search (an API with no key is allowed only when the API is keyless). */
export function webSearchConfigured(config) {
  if (!config || config.api === "none") return false;
  return KEYLESS_APIS.has(config.api) || Boolean(config.key);
}

// Channels that also work without an API key (aligned with Magpie SearchVendors):
// SearXNG (self-hosted), You.com (free endpoint), and Context.dev (keyless rate-limited tier).
const KEYLESS_APIS = new Set(["searxng", "you", "contextdev"]);

/**
 * One page a search found. `age` is how old the search said it is, "" when
 * it didn't say.
 */
function foundPage(title, url, text, age) {
  return {title, url, text, age};
}

const HTML_ENTITIES = {amp: "&", lt: "<", gt: ">", quot: "\"", apos: "'", nbsp: " "};

function decodeHtmlEntities(value) {
  return String(value ?? "").replace(/&(#x[0-9a-f]+|#\d+|[a-z]+);/gi, (match, code) => {
    const lower = code.toLowerCase();
    if (lower in HTML_ENTITIES) return HTML_ENTITIES[lower];
    if (lower.startsWith("#x")) {
      const cp = parseInt(lower.slice(2), 16);
      return Number.isFinite(cp) && cp > 0 && cp <= 0x10ffff ? String.fromCodePoint(cp) : match;
    }
    if (lower.startsWith("#")) {
      const cp = parseInt(lower.slice(1), 10);
      return Number.isFinite(cp) && cp > 0 && cp <= 0x10ffff ? String.fromCodePoint(cp) : match;
    }
    return match;
  });
}

function cleanText(value) {
  return decodeHtmlEntities(String(value ?? "").replace(/<[^>]*>/g, "")).replace(/\s+/g, " ").trim();
}

function clipText(text, max) {
  const chars = [...text];
  return chars.length <= max ? text : `${chars.slice(0, max).join("")}…`;
}

function firstChars(text, max) {
  return [...text].slice(0, max).join("");
}

function toPages(results) {
  const pages = [];
  for (const r of results) {
    if (!r || typeof r.url !== "string" || !r.url.trim()) continue;
    const text = cleanText(r.text);
    pages.push(foundPage(cleanText(r.title) || r.url.trim(), r.url.trim(), clipText(text, PAGE_TEXT_CHARS), String(r.age ?? "").trim()));
  }
  return pages;
}

/** The pages as the model is given them: numbered, each with its address and text. */
function pagesText(pages) {
  const said = pages
    .map((page, i) => {
      const heading = page.title === page.url ? page.url : `${page.title} — ${page.url}`;
      return [`${i + 1}. ${heading}`, page.text].filter(Boolean).join("\n");
    })
    .join("\n\n");
  return clipText(said, RESULTS_TEXT_CHARS);
}

function normalizeDomainFilter(list, label) {
  if (list === undefined || list === null) return [];
  if (!Array.isArray(list)) throw new Error(`${label} 必须为域名数组`);
  const out = [];
  for (const raw of list) {
    const cleaned = String(raw ?? "").trim().toLowerCase()
      .replace(/^https?:\/\//, "")
      .replace(/\/.*$/, "")
      .replace(/:\d+$/, "")
      .replace(/^\*\./, "");
    if (!cleaned || !DOMAIN_RE.test(cleaned)) throw new Error(`${label} 包含无效域名`);
    if (!out.includes(cleaned)) out.push(cleaned);
    if (out.length > 10) throw new Error(`${label} 最多支持 10 个域名`);
  }
  return out;
}

function applyDomainFilters(query, allowedDomains, blockedDomains) {
  const parts = [query];
  if (allowedDomains.length === 1) {
    parts.push(`site:${allowedDomains[0]}`);
  } else if (allowedDomains.length > 1) {
    parts.push(`(${allowedDomains.map(d => `site:${d}`).join(" OR ")})`);
  }
  for (const d of blockedDomains) parts.push(`-site:${d}`);
  return parts.join(" ");
}

function wsaCntFor(n) {
  return Math.min(Math.max(Math.ceil(n / 10) * 10, 10), 50);
}

/** An error Tencent Cloud Yuanbao Search (wsa) reports inside a 200 reply. */
function readWsaSearchError(body) {
  const error = body?.Response?.Error;
  if (!error || !error.Code) return null;
  const rawCode = String(error.Code).trim();
  const message = `${rawCode} ${String(error.Message ?? "").trim()}`.trim();
  const prefix = rawCode.split(".")[0];
  if (["AuthFailure", "UnauthorizedOperation", "ResourceNotFound"].includes(prefix)) return [403, message];
  if (["ResourceUnavailable", "LimitExceeded", "ResourceInsufficient"].includes(prefix)) return [402, message];
  if (prefix === "RequestLimitExceeded") return [429, message];
  return [502, message];
}

function readWsaPages(body) {
  const rawPages = body?.Response?.Pages;
  if (!Array.isArray(rawPages)) return [];
  const out = [];
  for (const item of rawPages) {
    let h = item;
    if (typeof item === "string") {
      try { h = JSON.parse(item); } catch { continue; }
    }
    if (!h || typeof h !== "object" || !h.url) continue;
    let text = String(h.passage ?? "");
    if (!cleanText(text) || cleanText(text) === cleanText(h.title)) {
      if (cleanText(h.content)) text = String(h.content);
    }
    out.push(foundPage(h.title, h.url, text, h.date ?? ""));
  }
  return out;
}

/** The most n pages a request may name, held to 1..MAX_SEARCH_COUNT. */
function searchCount(n) {
  if (n === undefined || n === null) return DEFAULT_SEARCH_COUNT;
  if (!Number.isInteger(n)) throw new Error("网页搜索数量必须为整数");
  return Math.min(Math.max(n, 1), MAX_SEARCH_COUNT);
}

const BASE_VENDORS = {
  tavily: {
    request: (query, n) => ({method: "POST", path: "/search", body: {query, max_results: n, search_depth: "basic"}}),
    read: b => (b.results || []).map(r => foundPage(r.title, r.url, r.content, r.published_date ?? "")),
  },
  brave: {
    request: (query, n) => ({method: "GET", path: "/res/v1/web/search", query: {q: query, count: String(n)}}),
    read: b => ((b.web && b.web.results) || []).map(r => foundPage(r.title, r.url, r.description, r.age ?? "")),
  },
  exa: {
    request: (query, n) => ({method: "POST", path: "/search", body: {query, numResults: n, contents: {text: {maxCharacters: PAGE_TEXT_CHARS}}}}),
    read: b => (b.results || []).map(r => foundPage(r.title, r.url, r.text, r.publishedDate ?? "")),
    keyHeader: "x-api-key",
  },
  firecrawl: {
    request: (query, n) => ({method: "POST", path: "/v2/search", body: {query, limit: n}}),
    read: b => {
      const data = b.data ?? {};
      const list = Array.isArray(data) ? data : (data.web || []);
      return list.map(r => foundPage(r.title, r.url, r.markdown || r.description || r.content, ""));
    },
  },
  deepseek: {
    request: (query, n) => ({method: "POST", path: "/v1/tools/search", body: {query: firstChars(query, QUERY_MAX_CHARS.deepseek), count: n}}),
    read: b => (b.results || []).map(r => foundPage(r.title, r.url, r.summary || r.content || r.snippet, r.date ?? "")),
  },
  ollama: {
    request: (query, n) => ({method: "POST", path: "/api/web_search", body: {query, max_results: Math.min(n, 10)}}),
    read: b => (b.results || []).map(r => foundPage(r.title, r.url, r.content, "")),
  },
  volcengine: {
    request: (query, n) => ({
      method: "POST",
      path: "/search_api/web_search",
      body: {Query: firstChars(query, QUERY_MAX_CHARS.volcengine), SearchType: "web", Count: n, Filter: {NeedUrl: true}},
    }),
    // Volcengine reports errors inside a 200 reply; readVolcSearchError checks them first.
    read: b => (((b.Result || {}).WebResults) || []).map(r => foundPage(r.Title, r.Url, r.Summary || r.Snippet, edgeAge(r.PublishTime))),
    error: readVolcSearchError,
  },
  wsa: {
    request: (query, n) => ({
      method: "POST",
      path: "/SearchPro",
      body: {Query: query, Cnt: wsaCntFor(n)},
    }),
    read: readWsaPages,
    error: readWsaSearchError,
  },
  tinyfish: {
    request: (query, n) => ({method: "GET", path: "/", query: {query}}),
    read: b => (b.results || []).map(r => foundPage(r.title, r.url, r.snippet || r.text || r.content, r.date ?? "")),
    keyHeader: "x-api-key",
  },
  jina: {
    request: (query, n) => ({method: "POST", path: "/", body: {q: query, num: n}, headers: {"X-Respond-With": "no-content"}}),
    read: b => {
      const list = Array.isArray(b.data) ? b.data : (Array.isArray(b.results) ? b.results : []);
      return list.map(r => foundPage(r.title, r.url, r.content || r.description, edgeAge(r.date || r.publishedTime)));
    },
  },
  contextdev: {
    request: (query, n) => ({method: "POST", path: "/v1/web/search", body: {query: firstChars(query, QUERY_MAX_CHARS.contextdev), numResults: n}}),
    read: b => (b.results || []).map(r => foundPage(r.title, r.url, r.description, "")),
  },
  searxng: {
    request: (query, n) => ({method: "GET", path: "/search", query: {q: query, format: "json"}}),
    read: b => (b.results || []).slice(0, MAX_SEARCH_COUNT).map(r => foundPage(r.title, r.url, r.content, r.publishedDate ?? "")),
  },
  you: {
    request: (query, n, apiConfig) => {
      if (apiConfig?.key) return {method: "POST", path: "/v1/search", body: {query, count: n}};
      if (apiConfig?.url) return {method: "GET", path: "/v1/agents/search", query: {query, count: String(n)}};
      return {method: "GET", absoluteUrl: YOU_FREE_SEARCH_URL, query: {query, count: String(n)}};
    },
    read: b => {
      const r = b.results || {};
      return [...(r.web || []), ...(r.news || [])].map(h => foundPage(h.title, h.url, (h.snippets || []).join(" ") || h.description, h.page_age ?? ""));
    },
    keyHeader: "x-api-key",
  },
};

function edgeAge(value) {
  const text = String(value ?? "").trim();
  return text.startsWith("1970-01-01") ? "" : text;
}

/** An error Volcengine reports inside a 200 reply: [status, message], or null when it reports none. */
function readVolcSearchError(body) {
  const error = body?.ResponseMetadata?.Error;
  if (!error) return null;
  const code = Number(error.CodeN ?? error.Code) || 0;
  const message = `${code} ${String(error.Message ?? "").trim()}`;
  if ([10401, 10403, 10409].includes(code)) return [403, message];
  if ([10406, 10408, 10410, 10412].includes(code)) return [402, message];
  if (code === 700429) return [429, message];
  return [502, message];
}

function searchRequest(api) {
  const vendor = BASE_VENDORS[api];
  if (!vendor) throw new Error(`未知的网页搜索 API：${api}`);
  return vendor;
}

function authHeader(api, key) {
  if (!key) return {};
  const vendor = BASE_VENDORS[api];
  const name = vendor?.keyHeader ?? (api === "brave" ? "x-subscription-token" : "authorization");
  const value = name === "authorization" ? `Bearer ${key}` : key;
  return {[name]: value};
}

function maskKey(text, key) {
  const s = String(text ?? "");
  if (!key) return s;
  const replacement = key.length <= 8 ? "***" : `${key.slice(0, 3)}…${key.slice(-3)}`;
  return s.split(key).join(replacement);
}

/** Reads at most maxBytes of a fetch Response body as UTF-8 text. */
async function readLimitedText(response, maxBytes = MAX_SEARCH_RESPONSE_BYTES) {
  if (!response?.body || typeof response.body.getReader !== "function") {
    const text = await response.text();
    if (Buffer.byteLength(text, "utf8") > maxBytes) {
      throw new Error(`搜索响应体超过 ${Math.round(maxBytes / (1024 * 1024))} MiB 上限`);
    }
    return text;
  }
  const reader = response.body.getReader();
  const chunks = [];
  let total = 0;
  try {
    for (;;) {
      const {done, value} = await reader.read();
      if (done) break;
      const buf = Buffer.from(value.buffer, value.byteOffset, value.byteLength);
      total += buf.length;
      if (total > maxBytes) {
        try { await reader.cancel(); } catch {}
        throw new Error(`搜索响应体超过 ${Math.round(maxBytes / (1024 * 1024))} MiB 上限`);
      }
      chunks.push(buf);
    }
  } finally {
    try { reader.releaseLock(); } catch {}
  }
  return Buffer.concat(chunks, total).toString("utf8");
}

/** Reads an API's error body for a sentence to show; a key echoed back is masked. */
function apiErrorText(api, status, bodyText, key) {
  let message = String(bodyText ?? "").trim().slice(0, 600);
  try {
    const parsed = JSON.parse(bodyText);
    const candidate = parsed?.error?.message ?? parsed?.message ?? parsed?.error ?? parsed?.error_description;
    if (typeof candidate === "string" && candidate.trim()) message = candidate.trim();
    if (api === "jina" && typeof parsed?.readableMessage === "string" && parsed.readableMessage.trim()
      && (!parsed?.message || String(parsed.message) === String(parsed.status))) {
      message = parsed.readableMessage.trim();
    }
    if (api === "contextdev") {
      if (typeof parsed?.message === "string" && parsed.message.trim()) {
        if (key && status === 401 && parsed.error_code === "NOT_FOUND") {
          message = `API Key 无效或已移除（${parsed.message.trim()}）`;
        } else if (key && status === 401 && parsed.error_code === "DISABLED") {
          message = `API Key 已停用（${parsed.message.trim()}）`;
        } else {
          message = parsed.message.trim();
        }
      } else if (Array.isArray(parsed?.message)) {
        const issues = parsed.message.map(item => {
          const p = Array.isArray(item?.path) && item.path.length ? `${item.path.join(".")}: ` : "";
          return item?.message ? `${p}${item.message}` : "";
        }).filter(Boolean);
        if (issues.length) message = issues.join("; ");
      }
    }
  } catch {
    // The body isn't JSON; the raw text stays the message.
  }
  message = maskKey(message, key);
  return `HTTP ${status}：${message || "无响应正文"}`;
}

/**
 * Sends one search request and follows same-host redirects by hand. Fetch
 * would drop the Authorization header when it follows a redirect, and the key
 * must never reach a host/port the user didn't name: cross-host/port redirects
 * and HTTPS-to-HTTP downgrades are refused, while the configured host's own
 * canonical redirects (for example `/` to `/search`) keep the request and key.
 */
async function sendSearchRequest(apiConfig, requestUrl, init, fetchImpl) {
  let target = requestUrl;
  for (let hop = 0; ; hop += 1) {
    let response;
    try {
      response = await fetchImpl(target.toString(), init);
    } catch (error) {
      const why = error?.name === "TimeoutError" ? `超过 ${SEARCH_TIMEOUT_MS / 1000} 秒未响应` : maskKey(error?.message || error, apiConfig.key);
      throw new Error(`${apiConfig.api} 搜索请求失败（${init.method} ${target.origin}${target.pathname}）：${why}`);
    }
    if (!REDIRECT_STATUSES.has(response.status)) return response;
    const location = response.headers.get("location");
    if (!location) return response;
    // Cancel/drain the redirect body without buffering unbounded bytes.
    try { await response.body?.cancel?.(); } catch {}
    if (hop >= MAX_SEARCH_REDIRECTS) {
      throw new Error(`${apiConfig.api} 连续重定向超过 ${MAX_SEARCH_REDIRECTS} 次，停在 ${target.origin}${target.pathname}；请把“API 地址”改为最终地址`);
    }
    let next;
    try {
      next = new URL(location, target);
    } catch {
      throw new Error(`${apiConfig.api} 返回了无效的重定向地址（HTTP ${response.status}）；请把“API 地址”改为最终地址`);
    }
    if (!["http:", "https:"].includes(next.protocol)) {
      throw new Error(`${apiConfig.api} 返回重定向（HTTP ${response.status}）到非 HTTP 地址；请把“API 地址”改为最终地址`);
    }
    if (next.host !== requestUrl.host) {
      throw new Error(`${apiConfig.api} 返回重定向（HTTP ${response.status}）到 ${next.origin}；为避免把 API Key 发往填写地址以外的主机或端口，拒绝跨主机/端口跳转，请把“API 地址”改为最终地址`);
    }
    if (requestUrl.protocol === "https:" && next.protocol === "http:") {
      throw new Error(`${apiConfig.api} 返回重定向（HTTP ${response.status}）从 HTTPS 降级到 ${next.origin}；请把“API 地址”改为最终地址`);
    }
    if (init.method !== "GET" && init.method !== "HEAD" && response.status !== 307 && response.status !== 308) {
      throw new Error(`${apiConfig.api} 返回重定向（HTTP ${response.status}），非 GET 请求只跟随 307/308；请把“API 地址”改为最终地址`);
    }
    target = next;
  }
}

async function defaultSearchFetch(urlStr, init) {
  const netCfg = await readDownloadNetwork().catch(() => ({}));
  const proxyRaw = resolveEffectiveProxyUrl(new URL(urlStr), netCfg);
  if (proxyRaw) {
    return await proxiedFetch(urlStr, init, proxyRaw);
  }
  return await globalThis.fetch(urlStr, init);
}

/**
 * Asks one search API. Returns its pages (possibly none) or throws an error
 * naming the API, the query parameters that were sent and the status —
 * never the type of failure the caller can't act on.
 */
async function askSearchApi(apiConfig, query, n, fetchImpl) {
  const vendor = searchRequest(apiConfig.api);
  // A custom address is the complete endpoint; the official base gets the vendor's path.
  const req = vendor.request(query, n, apiConfig);
  const url = new URL(req.absoluteUrl || (apiConfig.url ? (apiConfig.api === "you" && !apiConfig.key && !apiConfig.url.endsWith("/v1/agents/search") ? `${apiConfig.url}${req.path}` : apiConfig.url) : defaultBase(apiConfig.api) + req.path));
  for (const [k, v] of Object.entries(req.query || {})) url.searchParams.set(k, v);
  const init = {
    method: req.method,
    headers: {Accept: "application/json", "User-Agent": "PurrCat-WebSearch/1.0", ...(req.headers || {}), ...authHeader(apiConfig.api, apiConfig.key)},
    // Redirects are followed by hand in sendSearchRequest: fetch drops the
    // Authorization header, and only the configured host/port may receive the key.
    redirect: "manual",
    signal: AbortSignal.timeout(SEARCH_TIMEOUT_MS),
  };
  if (req.body !== undefined) {
    init.headers["Content-Type"] = "application/json";
    init.body = JSON.stringify(req.body);
  }
  const response = await sendSearchRequest(apiConfig, url, init, fetchImpl);
  if (response.status >= 300 && response.status < 400) {
    const location = response.headers.get("location");
    let targetLabel = "";
    if (location) {
      try { targetLabel = `到 ${new URL(location, url).origin}`; } catch { targetLabel = "到无效地址"; }
    }
    throw new Error(`${apiConfig.api} 返回重定向（HTTP ${response.status}）${targetLabel}；请把“API 地址”改为最终地址`);
  }
  const bodyText = await readLimitedText(response, MAX_SEARCH_RESPONSE_BYTES);
  let body;
  try { body = bodyText ? JSON.parse(bodyText) : {}; }
  catch { throw new Error(`${apiConfig.api} 返回了非 JSON 响应（HTTP ${response.status}）：${maskKey(bodyText.slice(0, 300), apiConfig.key)}`); }
  let status = response.status;
  let message = "";
  const embedded = vendor.error ? vendor.error(body) : null;
  if (embedded) [status, message] = embedded;
  if (status >= 300) {
    const detail = message ? maskKey(message, apiConfig.key) : apiErrorText(apiConfig.api, status, bodyText, apiConfig.key);
    throw new SearchRefusedError(status, `${apiConfig.api} 拒绝搜索：${detail}`);
  }
  return toPages(vendor.read(body));
}

function defaultBase(api) {
  switch (api) {
    case "tavily": return "https://api.tavily.com";
    case "brave": return "https://api.search.brave.com";
    case "exa": return "https://api.exa.ai";
    case "firecrawl": return "https://api.firecrawl.dev";
    case "deepseek": return "https://api.deepseek.com";
    case "ollama": return "https://ollama.com";
    case "volcengine": return "https://open.feedcoopapi.com";
    case "wsa": return "https://api.wsa.cloud.tencent.com";
    case "tinyfish": return "https://api.search.tinyfish.ai";
    case "jina": return "https://s.jina.ai";
    case "contextdev": return "https://api.context.dev";
    case "you": return "https://ydc-index.io";
    default: throw new Error(`网页搜索 API ${api} 没有默认地址，请填写“API 地址”`);
  }
}

/** A search API's refusal: bad key, no credit, rate limit. */
class SearchRefusedError extends Error {
  constructor(status, message) {
    super(message);
    this.name = "SearchRefusedError";
    this.status = status;
  }
}

/**
 * Searches the web with the configured API and returns what it found as text
 * for the model, or throws an actionable error. The implementation is
 * injected so a test can answer without a network.
 */
export async function webSearch(query, {n, config, fetchImpl, allowedDomains, blockedDomains} = {}) {
  const rawQuery = String(query ?? "").trim();
  if (!rawQuery) throw new Error("网页搜索的 query 不能为空");
  if (!webSearchConfigured(config)) {
    throw new Error("尚未配置网页搜索：在 Agent 管理 › 网页搜索 中填写搜索 API（Tavily / Brave / Exa / Firecrawl / DeepSeek / 火山豆包 / 腾讯云元宝 / You.com / Context.dev 等）");
  }
  const allowed = normalizeDomainFilter(allowedDomains, "allowed_domains");
  const blocked = normalizeDomainFilter(blockedDomains, "blocked_domains");
  const text = applyDomainFilters(rawQuery, allowed, blocked);
  const count = searchCount(n);
  try {
    const candidates = await askSearchApi(config, text, count, fetchImpl ?? defaultSearchFetch);
    const pages = candidates.filter(page => {
      if (!allowed.length && !blocked.length) return true;
      let url;
      try { url = new URL(page.url); } catch { return false; }
      if (!["http:", "https:"].includes(url.protocol)) return false;
      const host = url.hostname.replace(/\.$/, "");
      const matches = domain => host === domain || host.endsWith("." + domain);
      return (!allowed.length || allowed.some(matches)) && !blocked.some(matches);
    }).slice(0, count);
    if (pages.length === 0) throw new Error(`网页搜索（${config.api}）没有找到任何页面，请换一个更具体的关键词`);
    return pagesText(pages);
  } catch (error) {
    if (REFUSAL_STATUSES.has(error?.status)) {
      throw new Error(`${error.message}。请检查 API Key、额度或稍后再试（Agent 管理 › 网页搜索）`);
    }
    throw error;
  }
}

/** The name the CLI sees the search tool under. */
export const WEB_SEARCH_TOOL_NAME = "web_search";

/** The tool as the CLI lists it: a plain function tool with a JSON schema. */
export const WEB_SEARCH_TOOL_SPEC = {
  name: WEB_SEARCH_TOOL_NAME,
  description: "Search the web for current information: news, releases, documentation, prices, anything after your training or that you are unsure of. Returns what the pages found say, with their URLs. Cite the URLs you use.",
  inputSchema: {
    type: "object",
    properties: {
      query: {type: "string", description: "What to search for"},
      count: {type: "integer", minimum: 1, maximum: MAX_SEARCH_COUNT, description: "How many pages to return, 1-20; defaults to 6"},
      allowed_domains: {type: "array", items: {type: "string"}, description: "Optional list of domains to restrict results to (e.g. [\"kotlinlang.org\"])"},
      blocked_domains: {type: "array", items: {type: "string"}, description: "Optional list of domains to exclude from results"},
    },
    required: ["query"],
  },
};

/**
 * The web tools' MCP server, spoken directly over the SDK transport: the CLI
 * wants a raw JSON schema, and the SDK's own tool helper wants a zod shape
 * the host doesn't carry. `searchConfig` is held for the session's life.
 */
export function createWebSearchMcpHandler(searchConfig, configError, options = {}) {
  const isDisabled = typeof options?.isDisabled === "function" ? options.isDisabled : () => false;
  return async function handleMessage(message) {
    if (!message || typeof message !== "object") return null;
    const {id, method, params} = message;
    if (id === undefined) return null;
    try {
      if (method === "initialize") {
        return {jsonrpc: "2.0", id, result: {
          protocolVersion: params?.protocolVersion ?? "2025-06-18",
          capabilities: {tools: {}},
          serverInfo: {name: "purrcat-websearch", version: "1.0.0"},
        }};
      }
      if (method === "ping") return {jsonrpc: "2.0", id, result: {}};
      if (method === "tools/list") return {jsonrpc: "2.0", id, result: {tools: [WEB_SEARCH_TOOL_SPEC, WEB_FETCH_TOOL_SPEC]}};
      if (method === "tools/call") {
        const name = String(params?.name || "");
        const args = params?.arguments && typeof params.arguments === "object" ? params.arguments : {};
        if (name !== WEB_FETCH_TOOL_NAME && name !== WEB_SEARCH_TOOL_NAME) {
          throw Object.assign(new Error(`未知工具：${name}`), {code: -32602});
        }
        if (isDisabled()) {
          return {jsonrpc: "2.0", id, result: {content: [{type: "text", text: "Web access is disabled for this session. Enable web search in the session options to search or fetch pages."}], isError: true}};
        }
        if (name === WEB_FETCH_TOOL_NAME) {
          try {
            const text = await webFetch(args.url, {maxChars: args.max_chars ?? null, offset: args.offset ?? null});
            return {jsonrpc: "2.0", id, result: {content: [{type: "text", text}]}};
          } catch (error) {
            return {jsonrpc: "2.0", id, result: {content: [{type: "text", text: `web fetch failed: ${error?.message || error}`}], isError: true}};
          }
        }
        if (configError) {
          return {jsonrpc: "2.0", id, result: {content: [{type: "text", text: `web search failed: ${configError}`}], isError: true}};
        }
        try {
          const text = await webSearch(args.query, {
            n: args.count ?? null,
            config: searchConfig,
            allowedDomains: args.allowed_domains,
            blockedDomains: args.blocked_domains,
          });
          return {jsonrpc: "2.0", id, result: {content: [{type: "text", text}]}};
        } catch (error) {
          return {jsonrpc: "2.0", id, result: {content: [{type: "text", text: `web search failed: ${error?.message || error}`}], isError: true}};
        }
      }
      throw Object.assign(new Error(`Method not found: ${method}`), {code: -32601});
    } catch (error) {
      return {jsonrpc: "2.0", id, error: {code: error.code ?? -32603, message: error.message}};
    }
  };
}
