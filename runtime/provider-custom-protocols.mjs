/**
 * Generic Full-Protocol & User-Defined Custom Protocol Runtime for PurrCat Provider Gateway.
 * - Exposes full standard OpenAI-family REST endpoints (`/embeddings`, `/rerank`, `/moderations`, `/completions`)
 *   on existing `/openai-chat/<providerId>/*` & `/openai-responses/<providerId>/*` gateway routes.
 * - Executes user-defined custom protocols (`/custom/<slug>/<providerId>/*` & `custom:<id>`), supporting
 *   custom auth headers, default headers, named sub-endpoint maps, JSON template merging,
 *   JSONPath response extraction, model discovery, and health probing.
 */

export const CUSTOM_PROTOCOL_RE = /^custom:([a-z0-9][a-z0-9_-]{1,47})$/i;
const EXTRA_OPENAI_REST_RE = /^\/(?:openai-chat|openai-responses)\/([a-z0-9_-]+)(?:\/v1)?\/(embeddings|rerank|moderations|completions)$/i;

const customProtocols = new Map();

export function isCustomProtocol(proto) {
  return CUSTOM_PROTOCOL_RE.test(String(proto || "").trim());
}

export function normalizeCustomProtocolSpec(raw) {
  if (!raw || typeof raw !== "object") return null;
  const rawId = String(raw.id || "").trim().replace(/^custom:/i, "").toLowerCase();
  if (!/^[a-z0-9][a-z0-9_-]{1,47}$/.test(rawId)) return null;
  const cleanHeaders = {};
  if (raw.defaultHeaders && typeof raw.defaultHeaders === "object") {
    for (const [k, v] of Object.entries(raw.defaultHeaders)) {
      if (typeof k === "string" && typeof v === "string" && k.trim() && !/[\r\n]/.test(k + v)) {
        cleanHeaders[k.trim()] = v.trim();
      }
    }
  }
  const cleanExtras = {};
  if (raw.extraEndpoints && typeof raw.extraEndpoints === "object") {
    for (const [k, v] of Object.entries(raw.extraEndpoints)) {
      const ck = String(k || "").trim().toLowerCase().replace(/[^a-z0-9_-]/g, "");
      const cv = String(v || "").trim();
      if (ck && cv) cleanExtras[ck] = cv.startsWith("/") || /^https?:\/\//i.test(cv) ? cv : `/${cv}`;
    }
  }
  let requestTemplate = null;
  if (typeof raw.requestTemplateJson === "string" && raw.requestTemplateJson.trim()) {
    try {
      const p = JSON.parse(raw.requestTemplateJson);
      if (p && typeof p === "object" && !Array.isArray(p)) requestTemplate = p;
    } catch { /* ignore invalid */ }
  }
  const customAuthHeader = String(raw.customAuthHeader || "").trim().replace(/[\r\n\s]+/g, "").slice(0, 64);
  const endpointPath = String(raw.endpointPath || "/v1/chat/completions").trim();
  const modelsPath = String(raw.modelsPath ?? "/v1/models").trim();
  const healthPath = String(raw.healthPath ?? "/health").trim();
  return {
    id: rawId,
    wireId: `custom:${rawId}`,
    name: String(raw.name || rawId).trim().slice(0, 64),
    shortLabel: String(raw.shortLabel || raw.name || rawId).trim().slice(0, 20),
    description: String(raw.description || "").trim().slice(0, 240),
    baseProtocol: String(raw.baseProtocol || "openai_chat").trim().toLowerCase(),
    endpointPath: endpointPath ? (endpointPath.startsWith("/") || /^https?:\/\//i.test(endpointPath) ? endpointPath : `/${endpointPath}`) : "/",
    modelsPath: modelsPath ? (modelsPath.startsWith("/") || /^https?:\/\//i.test(modelsPath) ? modelsPath : `/${modelsPath}`) : "",
    healthPath: healthPath ? (healthPath.startsWith("/") || /^https?:\/\//i.test(healthPath) ? healthPath : `/${healthPath}`) : "",
    httpMethod: ["POST", "GET", "PUT"].includes(String(raw.httpMethod || "POST").toUpperCase())
      ? String(raw.httpMethod || "POST").toUpperCase()
      : "POST",
    defaultAuth: String(raw.defaultAuth || "bearer").trim().toLowerCase(),
    customAuthHeader,
    defaultHeaders: cleanHeaders,
    extraEndpoints: cleanExtras,
    requestTemplate,
    responseTextPath: String(raw.responseTextPath || "").trim().slice(0, 128),
    supportsStreaming: raw.supportsStreaming !== false,
    supportsVision: raw.supportsVision !== false,
    isDecisionProtocol: Boolean(raw.isDecisionProtocol),
  };
}

export function syncCustomProtocols(rawList) {
  customProtocols.clear();
  for (const item of (Array.isArray(rawList) ? rawList : [])) {
    const spec = normalizeCustomProtocolSpec(item);
    if (spec) customProtocols.set(spec.wireId, spec);
  }
  return customProtocols.size;
}

export function getCustomProtocol(protocolId) {
  const s = String(protocolId || "").trim().toLowerCase();
  if (!s) return null;
  return customProtocols.get(s.startsWith("custom:") ? s : `custom:${s}`) || null;
}

export function listCustomProtocols() {
  return [...customProtocols.values()];
}

export function normalizeCustomProtocolEndpoints(rawObj, validateUrl) {
  const out = {};
  if (!rawObj || typeof rawObj !== "object") return out;
  for (const [k, v] of Object.entries(rawObj)) {
    const ck = String(k || "").trim();
    const cv = String(v || "").trim();
    if (!ck || !cv) continue;
    try { out[ck] = validateUrl(cv, false); } catch { /* skip invalid */ }
  }
  return out;
}

export function extractJsonPath(obj, expr) {
  const path = String(expr || "").trim().replace(/^\$\.?/, "");
  if (!path || obj == null) return undefined;
  const tokens = [];
  const re = /([^.[\]]+)|\[(\d+)\]/g;
  let m;
  while ((m = re.exec(path)) !== null) {
    tokens.push(m[1] !== undefined ? m[1] : Number(m[2]));
  }
  let cur = obj;
  for (const tok of tokens) {
    if (cur == null || typeof cur !== "object") return undefined;
    cur = cur[tok];
  }
  return cur;
}

function deepMergeDefaults(defaults, payload) {
  if (!defaults || typeof defaults !== "object" || Array.isArray(defaults)) return payload;
  const out = {...defaults};
  if (payload && typeof payload === "object" && !Array.isArray(payload)) {
    for (const [k, v] of Object.entries(payload)) {
      if (v && typeof v === "object" && !Array.isArray(v) && out[k] && typeof out[k] === "object" && !Array.isArray(out[k])) {
        out[k] = deepMergeDefaults(out[k], v);
      } else {
        out[k] = v;
      }
    }
  }
  return out;
}

function joinCustomPath(baseUrl, relPath, queryParams = {}) {
  let finalUrl;
  if (/^https?:\/\//i.test(relPath)) {
    finalUrl = new URL(relPath);
  } else {
    const base = String(baseUrl || "").replace(/\/+$/, "");
    const cleanRel = relPath.startsWith("/") ? relPath : `/${relPath}`;
    const dedupRel = /\/v\d+(?:beta\d*)?$/i.test(base) && /^\/v\d+(?:beta\d*)?(\/|$)/i.test(cleanRel)
      ? cleanRel.replace(/^\/v\d+(?:beta\d*)?/i, "") || "/"
      : cleanRel;
    finalUrl = new URL(`${base}${dedupRel}`);
  }
  for (const [k, v] of Object.entries(queryParams || {})) {
    if (k && v != null && !finalUrl.searchParams.has(k)) finalUrl.searchParams.set(k, String(v));
  }
  return finalUrl.toString();
}

function applyCustomAuthAndHeaders(headers, spec, apiKey) {
  const out = {...(spec?.defaultHeaders || {}), ...headers};
  if (spec?.customAuthHeader && apiKey) {
    delete out.Authorization;
    delete out["x-api-key"];
    delete out["x-goog-api-key"];
    delete out["api-key"];
    out[spec.customAuthHeader] = apiKey;
  }
  return out;
}

export function resolveStandardAdapterProtocol(protocolId) {
  const spec = getCustomProtocol(protocolId);
  if (!spec) return protocolId;
  if (["openai_chat", "openai_responses", "anthropic_messages", "google_gemini"].includes(spec.baseProtocol)) {
    return spec.baseProtocol;
  }
  return "openai_chat";
}

/**
 * Handles:
 * 1. Extra full-protocol OpenAI-family endpoints (`/openai-chat/<pid>/v1/embeddings|rerank|moderations|completions`)
 * 2. User-defined custom protocols (`/custom/<slug>/<pid>(/<subpath>)?` & `/protocol/custom:<slug>/<pid>(/<subpath>)?`)
 */
export async function handleCustomProtocolHttp(req, res, url, ctx) {
  const extraOpenAiMatch = EXTRA_OPENAI_REST_RE.exec(url.pathname);
  const customMatch = /^\/(?:custom\/|protocol\/custom:)([a-z0-9][a-z0-9_-]{1,47})\/([a-z0-9_-]+)(\/.*)?$/i.exec(url.pathname);
  if (!extraOpenAiMatch && !customMatch) return false;

  if (!ctx.tokenValid(req)) {
    ctx.sendError(res, "openai", 401, "Unauthorized local gateway request");
    return true;
  }

  let providerId;
  let spec = null;
  let targetPath;
  let baseUrl;
  let protoId;

  if (extraOpenAiMatch) {
    providerId = extraOpenAiMatch[1];
    const provider = ctx.providers.get(providerId);
    if (!provider || provider.enabled === false) {
      ctx.sendError(res, "openai", 404, `服务商不存在或已禁用：${providerId}`);
      return true;
    }
    baseUrl = provider.chatUrl || provider.baseUrl;
    targetPath = `/v1/${extraOpenAiMatch[2].toLowerCase()}`;
    protoId = "openai_chat";
  } else {
    const slug = customMatch[1].toLowerCase();
    providerId = customMatch[2];
    const rawSubPath = customMatch[3] || "";
    spec = getCustomProtocol(slug);
    if (!spec) {
      ctx.sendError(res, "openai", 404, `未找到自定义协议接口：custom:${slug}`);
      return true;
    }
    const provider = ctx.providers.get(providerId);
    if (!provider || provider.enabled === false) {
      ctx.sendError(res, "openai", 404, `服务商不存在或已禁用：${providerId}`);
      return true;
    }
    baseUrl = provider.customProtocolEndpoints?.[spec.wireId] || provider.customProtocolEndpoints?.[spec.id] || provider.baseUrl;
    const subClean = rawSubPath.replace(/^\/+/, "");
    const subKey = subClean.split("/")[0].toLowerCase();
    if (!subClean) targetPath = spec.endpointPath;
    else if (subClean === "health" && spec.healthPath) targetPath = spec.healthPath;
    else if (subClean === "models" && spec.modelsPath) targetPath = spec.modelsPath;
    else if (spec.extraEndpoints[subKey]) targetPath = spec.extraEndpoints[subKey];
    else targetPath = `/${subClean}`;
    protoId = spec.wireId;
  }

  const provider = ctx.providers.get(providerId);
  let bodyObj = null;
  let rawBodyText = "";
  if (req.method === "POST" || req.method === "PUT" || req.method === "PATCH") {
    rawBodyText = await ctx.readRequestText(req);
    if (rawBodyText.trim()) {
      try { bodyObj = JSON.parse(rawBodyText); } catch { bodyObj = null; }
    }
  }
  if (spec) {
    const modelVal = String(bodyObj?.model || provider.models?.[0] || "").trim();
    targetPath = targetPath.replace(/\{model\}/g, encodeURIComponent(modelVal));
  }

  const queryObj = {...(provider.queryParams || {})};
  for (const [k, v] of url.searchParams.entries()) {
    if (k !== "extract" && k !== "galiais_sid") queryObj[k] = v;
  }
  const upstreamUrl = joinCustomPath(baseUrl, targetPath, queryObj);
  const subClean = (customMatch?.[3] || "").replace(/^\/+/, "");
  const method = req.method === "GET" ? "GET" : (spec?.httpMethod && !subClean ? spec.httpMethod : req.method);

  let finalBody = rawBodyText;
  if (bodyObj && typeof bodyObj === "object" && !Array.isArray(bodyObj)) {
    let merged = bodyObj;
    if (spec?.requestTemplate) merged = deepMergeDefaults(spec.requestTemplate, merged);
    if (provider.extraBody) merged = deepMergeDefaults(provider.extraBody, merged);
    finalBody = JSON.stringify(merged);
  }

  const entries = ctx.orderedKeyEntries(provider, protoId);
  const controller = new AbortController();
  req.on("close", () => { if (!res.writableEnded) controller.abort(); });

  let lastResp = null;
  let lastErr = null;
  for (let i = 0; i < entries.length; i++) {
    const {key, meta} = entries[i];
    const baseHeaders = ctx.buildHeaders(provider, {}, key, provider.authMode || spec?.defaultAuth || "bearer");
    const headers = applyCustomAuthAndHeaders(baseHeaders, spec, key);
    if (method === "GET") delete headers["Content-Type"];
    const tOpts = ctx.transportOptsFor(provider, meta);
    try {
      const resp = await ctx.safeFetch(upstreamUrl, {
        method,
        headers,
        body: method === "GET" ? undefined : finalBody,
        signal: controller.signal,
        transportOpts: tOpts,
      });
      lastResp = resp;
      if (resp.ok || (resp.status < 500 && resp.status !== 401 && resp.status !== 403 && resp.status !== 429)) break;
      if (i + 1 < entries.length) resp.body?.cancel?.().catch(() => {});
    } catch (err) {
      lastErr = err;
    }
  }

  if (!lastResp) {
    ctx.sendError(res, "openai", 502, lastErr?.message || "上游协议接口请求失败");
    return true;
  }

  const ct = lastResp.headers.get("content-type") || "application/json";
  const text = await lastResp.text();
  if (spec?.responseTextPath && url.searchParams.get("extract") === "1" && lastResp.ok) {
    try {
      const parsed = JSON.parse(text);
      const extracted = extractJsonPath(parsed, spec.responseTextPath);
      res.writeHead(lastResp.status, {"Content-Type": "application/json"});
      res.end(JSON.stringify({...parsed, _extractedText: extracted != null ? String(extracted) : ""}));
      return true;
    } catch { /* fall through raw */ }
  }
  res.writeHead(lastResp.status, {"Content-Type": ct});
  res.end(text);
  return true;
}

export async function fetchCustomProtocolCatalog(provider, ctx) {
  const proto = String(provider.protocol || "").trim();
  if (!isCustomProtocol(proto)) return null;
  const spec = getCustomProtocol(proto);
  if (!spec) {
    throw new Error(`自定义协议接口「${proto}」未同步或已删除，请在「服务商与模型 → 协议接口」中检查`);
  }

  const baseUrl = provider.customProtocolEndpoints?.[spec.wireId] || provider.customProtocolEndpoints?.[spec.id] || provider.baseUrl;
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 15000);
  try {
    const entries = ctx.orderedKeyEntries(provider, proto);
    const {key, meta} = entries[0] || {key: "", meta: null};
    const tOpts = ctx.transportOptsFor(provider, meta);
    const makeHeaders = () => {
      const h = applyCustomAuthAndHeaders(ctx.buildHeaders(provider, {}, key, provider.authMode || spec.defaultAuth || "bearer"), spec, key);
      delete h["Content-Type"];
      return h;
    };

    if (spec.modelsPath) {
      const modelsUrl = joinCustomPath(baseUrl, spec.modelsPath, provider.queryParams);
      const resp = await ctx.safeFetch(modelsUrl, {method: "GET", headers: makeHeaders(), signal: controller.signal, transportOpts: tOpts});
      if (resp.ok) {
        const data = await resp.json().catch(() => ({}));
        const rawList = Array.isArray(data?.data) ? data.data : Array.isArray(data?.models) ? data.models : [];
        const models = rawList.map(m => (typeof m === "string" ? m : String(m?.id || m?.name || ""))).filter(Boolean);
        return {
          models: models.length ? models : (provider.models || []),
          catalog: rawList.filter(m => m && typeof m === "object" && m.id).map(m => ({id: String(m.id), description: String(m.description || "")})),
        };
      }
      if (!spec.healthPath) {
        const err = new Error(`HTTP ${resp.status}: ${await resp.text().catch(() => "")}`.slice(0, 260));
        err.httpStatus = resp.status;
        throw err;
      }
    }

    if (spec.healthPath) {
      const healthUrl = joinCustomPath(baseUrl, spec.healthPath, provider.queryParams);
      const resp = await ctx.safeFetch(healthUrl, {method: "GET", headers: makeHeaders(), signal: controller.signal, transportOpts: tOpts});
      if (!resp.ok) {
        const err = new Error(`健康检查失败 HTTP ${resp.status}`);
        err.httpStatus = resp.status;
        throw err;
      }
      return {models: Array.isArray(provider.models) ? provider.models : [], catalog: []};
    }

    return {models: Array.isArray(provider.models) ? provider.models : [], catalog: []};
  } finally {
    clearTimeout(timer);
  }
}
