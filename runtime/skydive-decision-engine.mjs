/**
 * Skydive Decision Model Engine & Closed-Loop Coordinator (100% Standard Protocol).
 * Supports:
 * 1. PurrCat unified `provider-gateway` (`/openai-chat/<providerId>/v1/chat/completions`).
 * 2. Any direct OpenAI-compatible endpoint (`<endpointUrl>/v1/chat/completions`) using standard
 *    `response_format: { type: "json_schema" }` structured output (with automatic JSON fallback).
 * 3. Any user-defined custom protocol registered in PurrCat Providers (`/custom/<slug>/<providerId>`).
 * 4. Optional System-2 fallback escalation when a fast/structured model requests free-form reasoning.
 */

import { normalizeSkydiveConfig } from "./skydive-task-store.mjs";

function clamp(v, lo, hi) {
  const n = Number(v);
  if (!Number.isFinite(n)) return lo;
  return Math.max(lo, Math.min(hi, n));
}

function normalizeImageDataUri(raw, mime = "image/jpeg") {
  if (!raw || typeof raw !== "string") return "";
  const s = raw.trim();
  if (!s) return "";
  if (s.startsWith("data:") || s.startsWith("http://") || s.startsWith("https://")) return s;
  return `data:${mime || "image/jpeg"};base64,${s}`;
}

export function resolveEffectiveBackend(dmConfig = {}) {
  if (!dmConfig || !dmConfig.enabled) return "none";
  const b = String(dmConfig.backend || "auto").trim().toLowerCase();
  if (b !== "auto") return b;
  if (dmConfig.customProtocolId && dmConfig.providerId) return "custom_protocol";
  if (dmConfig.providerId && !dmConfig.endpointUrl) return "gateway_llm";
  if (dmConfig.endpointUrl) return "openai_compatible";
  if (dmConfig.providerId) return "gateway_llm";
  return "none";
}

async function fetchJsonWithTimeout(url, { method = "POST", headers = {}, body = null, timeoutMs = 20000 } = {}) {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), timeoutMs);
  const t0 = Date.now();
  try {
    const res = await fetch(url, {
      method,
      headers,
      body: body != null ? JSON.stringify(body) : undefined,
      signal: ctrl.signal,
    });
    const text = await res.text();
    let json = null;
    try { json = text ? JSON.parse(text) : {}; } catch { json = { rawText: text.slice(0, 600) }; }
    return { ok: res.ok, status: res.status, json, latencyMs: Date.now() - t0 };
  } finally {
    clearTimeout(timer);
  }
}

export function buildCandidateActions(observation = {}, { maxElements = 18 } = {}) {
  const rawNodes = Array.isArray(observation?.uiTree?.nodes)
    ? observation.uiTree.nodes
    : Array.isArray(observation?.nodes)
      ? observation.nodes
      : [];
  const scored = [];
  for (let i = 0; i < rawNodes.length; i++) {
    const n = rawNodes[i];
    if (!n || typeof n !== "object") continue;
    const text = String(n.text || "").trim();
    const desc = String(n.contentDesc || n.desc || "").trim();
    const hint = String(n.hintText || n.hint || "").trim();
    const rid = String(n.resourceId || "").split("/").pop() || "";
    const clickable = Boolean(n.clickable);
    const editable = Boolean(n.editable);
    const checkable = Boolean(n.checkable || n.checked);
    const enabled = n.enabled !== false;
    const label = text || desc || hint || rid;
    if (!label && !clickable && !editable) continue;
    if (!enabled && !label) continue;
    const score = (clickable ? 4 : 0) + (editable ? 5 : 0) + (checkable ? 2 : 0) + (label ? 3 : 0) + (n.focused ? 2 : 0);
    if (score <= 0) continue;
    const bounds = Array.isArray(n.bounds) ? n.bounds : [n.left ?? 0, n.top ?? 0, n.right ?? 0, n.bottom ?? 0];
    const cx = Number.isFinite(n.centerX) ? n.centerX : Math.round(((bounds[0] || 0) + (bounds[2] || 0)) / 2);
    const cy = Number.isFinite(n.centerY) ? n.centerY : Math.round(((bounds[1] || 0) + (bounds[3] || 0)) / 2);
    scored.push({ n, score, label: label.slice(0, 80), rid: rid.slice(0, 48), bounds, cx, cy, clickable, editable });
  }
  scored.sort((a, b) => b.score - a.score);
  const picked = scored.slice(0, Math.max(1, Math.min(20, maxElements)));
  picked.sort((a, b) => (a.cy - b.cy) || (a.cx - b.cx));

  const candidatesByKey = {};
  const candidateKeys = [];
  const lines = [];

  picked.forEach((item, idx) => {
    const key = `elem_${idx + 1}`;
    const kind = item.editable ? "input_field" : item.clickable ? "button" : "element";
    const descStr = `${kind} "${item.label || "unlabeled"}"${item.rid ? ` (id:${item.rid})` : ""} at (${item.cx},${item.cy})`;
    candidatesByKey[key] = {
      key,
      actionType: item.editable ? "tap_input" : "tap",
      nodeIndex: item.n.index,
      x: item.cx,
      y: item.cy,
      bounds: item.bounds,
      label: item.label,
      editable: item.editable,
      description: descStr,
    };
    candidateKeys.push(key);
    lines.push(`${key}: ${descStr}`);
  });

  const sysActions = [
    ["scroll_down", "Scroll down to reveal more content below"],
    ["scroll_up", "Scroll up to reveal content above"],
    ["press_back", "Navigate back to the previous screen"],
    ["wait_1s", "Wait briefly for loading/animation to finish"],
    ["goal_done", "The user goal is already completed; stop cleanly"],
    ["escalate_system2", "Need free-form text typing or deeper multi-step planning"],
  ];
  for (const [k, d] of sysActions) {
    candidatesByKey[k] = { key: k, actionType: k, description: d };
    candidateKeys.push(k);
    lines.push(`${k}: ${d}`);
  }

  return {
    candidatesByKey,
    candidateKeys,
    screenSummary: lines.join("\n") || "(no interactive UI elements detected)",
  };
}

function buildStateText({ goal, mode, observation, history = [], notes = "", stuckHint = "" }) {
  const pkg = observation?.packageName || observation?.uiTree?.packageName || "unknown";
  const appLabel = observation?.appLabel || "";
  const sw = observation?.screenWidth || 1080;
  const sh = observation?.screenHeight || 2400;
  const focused = observation?.uiTree?.pruning?.focused;
  const parts = [
    `Goal: ${goal}`,
    `Mode: ${mode}`,
    `Screen: ${appLabel ? `${appLabel} (${pkg})` : pkg} [${sw}x${sh}]`,
  ];
  if (focused) parts.push(`Focused: ${JSON.stringify(focused)}`);
  if (observation?.privateContextDetected) {
    parts.push(`WARNING Private Context: ${observation.privateContextReason || "password/incognito"}`);
  }
  if (history.length) {
    parts.push("Recent Steps:\n" + history.slice(-6).map((h, i) => `  ${i + 1}. ${h.action} -> ${h.outcome}`).join("\n"));
  }
  if (stuckHint) parts.push(`Stuck Loop Warning: ${stuckHint}`);
  if (notes) parts.push(`Working Notes:\n${String(notes).slice(0, 1200)}`);
  return parts.join("\n");
}

function parseJsonLoose(text) {
  const s = String(text || "").trim();
  if (!s) return null;
  try { return JSON.parse(s); } catch { /* fall through */ }
  const m = s.match(/```(?:json)?\s*([\s\S]*?)```/i);
  if (m) {
    try { return JSON.parse(m[1].trim()); } catch { /* fall through */ }
  }
  const first = s.indexOf("{");
  const last = s.lastIndexOf("}");
  if (first >= 0 && last > first) {
    try { return JSON.parse(s.slice(first, last + 1)); } catch { /* fall through */ }
  }
  return null;
}

function candidateToActionSpec(candidate, observation) {
  const sw = observation?.screenWidth || 1080;
  const sh = observation?.screenHeight || 2400;
  if (!candidate) return { type: "wait", durationMs: 800, rationale: "No candidate selected" };
  switch (candidate.actionType) {
    case "tap":
    case "tap_input": {
      const b = Array.isArray(candidate.bounds) && candidate.bounds.length >= 4
        ? candidate.bounds
        : [candidate.x - 40, candidate.y - 24, candidate.x + 40, candidate.y + 24];
      return {
        type: "tap",
        x: candidate.x,
        y: candidate.y,
        nodeIndex: candidate.nodeIndex,
        label: candidate.label,
        editable: Boolean(candidate.editable),
        guideShape: {
          kind: "box",
          x: b[0],
          y: b[1],
          width: Math.max(24, (b[2] || candidate.x) - (b[0] || 0)),
          height: Math.max(24, (b[3] || candidate.y) - (b[1] || 0)),
          label: candidate.label || "点击这里",
          color: "cyan",
        },
      };
    }
    case "scroll_down":
      return {
        type: "swipe",
        direction: "up",
        startX: Math.round(sw * 0.5),
        startY: Math.round(sh * 0.72),
        endX: Math.round(sw * 0.5),
        endY: Math.round(sh * 0.28),
        guideShape: { kind: "arrow", x: Math.round(sw * 0.5), y: Math.round(sh * 0.7), x2: Math.round(sw * 0.5), y2: Math.round(sh * 0.3), label: "向下滚动", color: "cyan" },
      };
    case "scroll_up":
      return {
        type: "swipe",
        direction: "down",
        startX: Math.round(sw * 0.5),
        startY: Math.round(sh * 0.3),
        endX: Math.round(sw * 0.5),
        endY: Math.round(sh * 0.74),
        guideShape: { kind: "arrow", x: Math.round(sw * 0.5), y: Math.round(sh * 0.32), x2: Math.round(sw * 0.5), y2: Math.round(sh * 0.72), label: "向上滚动", color: "cyan" },
      };
    case "press_back":
      return { type: "key", key: "BACK", guideShape: { kind: "label", x: 64, y: 120, label: "返回上一页", color: "cyan" } };
    case "wait_1s":
      return { type: "wait", durationMs: 1000 };
    case "goal_done":
      return { type: "done" };
    case "escalate_system2":
      return { type: "escalate_system2" };
    default:
      return { type: "wait", durationMs: 800 };
  }
}

function resolveStandardTarget(dm, { gatewayPort = 0, gatewayToken = "", useFallback = false } = {}) {
  const providerId = useFallback ? (dm.fallbackProviderId || dm.providerId) : dm.providerId;
  const model = useFallback ? (dm.fallbackModel || dm.model) : dm.model;
  const effBackend = useFallback ? "gateway_llm" : resolveEffectiveBackend(dm);

  if (effBackend === "custom_protocol" && providerId && dm.customProtocolId && gatewayPort > 0) {
    const slug = String(dm.customProtocolId).replace(/^custom:/i, "").trim();
    const headers = { "Content-Type": "application/json" };
    if (gatewayToken) headers.Authorization = `Bearer ${gatewayToken}`;
    return {
      url: `http://127.0.0.1:${gatewayPort}/custom/${encodeURIComponent(slug)}/${encodeURIComponent(providerId)}`,
      headers,
      model: model || "default",
      backend: "custom_protocol",
    };
  }
  if (providerId && gatewayPort > 0 && (useFallback || effBackend === "gateway_llm")) {
    const headers = { "Content-Type": "application/json" };
    if (gatewayToken) headers.Authorization = `Bearer ${gatewayToken}`;
    return {
      url: `http://127.0.0.1:${gatewayPort}/openai-chat/${encodeURIComponent(providerId)}/v1/chat/completions`,
      headers,
      model: model || "default",
      backend: "gateway_llm",
    };
  }
  if (dm.endpointUrl) {
    const base = dm.endpointUrl.replace(/\/+$/, "");
    const url = /\/chat\/completions$/i.test(base) ? base : (/\/v\d+$/i.test(base) ? `${base}/chat/completions` : `${base}/v1/chat/completions`);
    const headers = { "Content-Type": "application/json" };
    if (dm.apiKey) headers.Authorization = `Bearer ${dm.apiKey}`;
    return { url, headers, model: model || "default", backend: "openai_compatible" };
  }
  throw new Error("请先在 Skydive 决策模型设置中绑定 PurrCat 服务商或填写 OpenAI 兼容端点地址");
}

function extractConfidenceFromResponse(respJson, fallback = 0.8) {
  const lp = respJson?.choices?.[0]?.logprobs?.content?.[0]?.logprob;
  if (typeof lp === "number" && Number.isFinite(lp) && lp <= 0) {
    return clamp(Math.exp(lp), 0, 1);
  }
  return clamp(fallback, 0, 1);
}

async function callStructuredChat({ target, dm, messages, jsonSchemaName = "", jsonSchema = null, maxTokens = 320, timeoutMs = 25000 }) {
  const baseBody = {
    model: target.model,
    temperature: 0.1,
    max_tokens: maxTokens,
    messages,
  };
  if (dm.reasoningEffort && dm.reasoningEffort !== "medium") {
    baseBody.reasoning_effort = dm.reasoningEffort;
  }
  const useSchema = Boolean(dm.useJsonSchema !== false && jsonSchema && target.backend !== "custom_protocol");
  const firstBody = useSchema
    ? { ...baseBody, response_format: { type: "json_schema", json_schema: { name: jsonSchemaName || "skydive_output", strict: true, schema: jsonSchema } } }
    : baseBody;

  let resp = await fetchJsonWithTimeout(target.url, { headers: target.headers, body: firstBody, timeoutMs });
  if (!resp.ok && useSchema && (resp.status === 400 || resp.status === 422)) {
    resp = await fetchJsonWithTimeout(target.url, { headers: target.headers, body: baseBody, timeoutMs });
  }
  if (!resp.ok) {
    throw new Error(`Decision Model HTTP ${resp.status}: ${resp.json?.error?.message || resp.json?.detail || JSON.stringify(resp.json).slice(0, 200)}`);
  }
  return resp;
}

export async function decideNextStep({
  config,
  gatewayPort = 0,
  gatewayToken = "",
  goal,
  mode = "act",
  observation = {},
  history = [],
  notes = "",
  stuckHint = "",
  screenshotBase64 = "",
  screenshotMime = "image/jpeg",
}) {
  const cfg = normalizeSkydiveConfig(config);
  const dm = cfg.decisionModel;
  const backend = resolveEffectiveBackend(dm);
  if (backend === "none") {
    throw new Error("Skydive Decision Model is disabled or not configured");
  }
  const screenshotDataUri = normalizeImageDataUri(
    screenshotBase64 || observation?._mcpImageBase64 || observation?.screenshot?.base64 || "",
    screenshotMime || observation?._mcpMimeType || "image/jpeg",
  );
  const { candidatesByKey, candidateKeys, screenSummary } = buildCandidateActions(observation);
  const stateText = `${buildStateText({ goal, mode, observation, history, notes, stuckHint })}\n\nCandidate Actions:\n${screenSummary}`;
  const target = resolveStandardTarget(dm, { gatewayPort, gatewayToken });

  const userContent = dm.sendScreenshot && screenshotDataUri
    ? [{ type: "text", text: stateText }, { type: "image_url", image_url: { url: screenshotDataUri } }]
    : stateText;

  const decisionSchema = {
    type: "object",
    properties: {
      next_action: { type: "string", enum: candidateKeys.slice(0, 26) },
      goal_completed: { type: "boolean" },
      action_safe: { type: "boolean" },
      needs_confirmation: { type: "boolean" },
      needs_system2: { type: "boolean" },
      progress_score: { type: "integer", minimum: 1, maximum: 5 },
    },
    required: ["next_action", "goal_completed", "action_safe", "needs_confirmation", "needs_system2", "progress_score"],
    additionalProperties: false,
  };

  const sysPrompt = [
    "You are Skydive Decision Model for a GUI agent.",
    "Pick the single best candidate key from Candidate Actions and output ONLY strict JSON matching the schema:",
    '{"next_action":"elem_1|scroll_down|...|goal_done|escalate_system2","goal_completed":false,"action_safe":true,"needs_confirmation":false,"needs_system2":false,"progress_score":3}',
  ].join("\n");

  const resp = await callStructuredChat({
    target,
    dm,
    messages: [
      { role: "system", content: sysPrompt },
      { role: "user", content: userContent },
    ],
    jsonSchemaName: "skydive_step_decision",
    jsonSchema: decisionSchema,
    maxTokens: 360,
  });

  const content = resp.json?.choices?.[0]?.message?.content ?? resp.json?._extractedText ?? "";
  const parsed = (typeof content === "object" && content) ? content : (parseJsonLoose(content) || {});

  let action;
  let selectedKey = "";
  if (typeof parsed.next_action === "string" && candidatesByKey[parsed.next_action]) {
    selectedKey = parsed.next_action;
    action = parsed.goal_completed === true
      ? { type: "done", rationale: "Goal completed" }
      : candidateToActionSpec(candidatesByKey[selectedKey], observation);
  } else if (typeof parsed.type === "string") {
    action = {
      type: String(parsed.type).toLowerCase(),
      x: parsed.x != null ? Number(parsed.x) : undefined,
      y: parsed.y != null ? Number(parsed.y) : undefined,
      nodeIndex: parsed.nodeIndex != null ? Number(parsed.nodeIndex) : undefined,
      text: parsed.text != null ? String(parsed.text) : undefined,
      key: parsed.key != null ? String(parsed.key) : undefined,
      direction: parsed.direction != null ? String(parsed.direction) : undefined,
      rationale: String(parsed.rationale || ""),
      guideShape: (parsed.x != null && parsed.y != null)
        ? { kind: "circle", x: Number(parsed.x), y: Number(parsed.y), radius: 36, label: String(parsed.guideLabel || parsed.rationale || "建议操作").slice(0, 48), color: "cyan" }
        : undefined,
    };
  } else {
    action = { type: "wait", durationMs: 800, rationale: "Unrecognized decision output" };
  }

  const confidence = extractConfidenceFromResponse(resp.json, parsed.confidence ?? 0.82);
  const needsConfirmation = Boolean(parsed.needs_confirmation || parsed.needsConfirmation || parsed.action_safe === false);
  const shouldEscalate = action.type === "escalate_system2" ||
    Boolean(parsed.needs_system2) ||
    confidence < clamp(dm.confidenceThreshold ?? 0.72, 0.35, 0.99);

  const primaryResult = {
    ok: true,
    backend: target.backend,
    model: target.model,
    latencyMs: resp.json?.latency_ms ?? resp.latencyMs,
    selectedKey,
    action,
    confidence,
    goalCompleted: Boolean(parsed.goal_completed),
    actionSafe: parsed.action_safe !== false,
    needsConfirmation,
    needsSystem2: Boolean(parsed.needs_system2),
    progressScore: Number(parsed.progress_score ?? 3),
    shouldEscalateSystem2: shouldEscalate,
    rationale: String(parsed.rationale || (selectedKey && candidatesByKey[selectedKey]?.description) || action.type),
    rawStructured: parsed,
  };

  if (shouldEscalate && dm.fallbackProviderId && gatewayPort > 0) {
    try {
      const fbTarget = resolveStandardTarget(dm, { gatewayPort, gatewayToken, useFallback: true });
      const fbResp = await callStructuredChat({
        target: fbTarget,
        dm: { ...dm, useJsonSchema: false },
        messages: [
          {
            role: "system",
            content: 'You are Skydive System-2 Generative Planner. Output ONLY strict JSON: {"type":"tap|swipe|type|key|wait|done|ask_user","x":0,"y":0,"text":"","key":"","direction":"up","confidence":0.85,"needsConfirmation":false,"rationale":"short reason","guideLabel":"hint"}',
          },
          { role: "user", content: userContent },
        ],
        maxTokens: 400,
      });
      const fbParsed = parseJsonLoose(fbResp.json?.choices?.[0]?.message?.content || "") || {};
      if (fbParsed.type) {
        return {
          ok: true,
          backend: fbTarget.backend,
          model: fbTarget.model,
          latencyMs: fbResp.latencyMs,
          action: {
            type: String(fbParsed.type).toLowerCase(),
            x: fbParsed.x != null ? Number(fbParsed.x) : undefined,
            y: fbParsed.y != null ? Number(fbParsed.y) : undefined,
            text: fbParsed.text != null ? String(fbParsed.text) : undefined,
            key: fbParsed.key != null ? String(fbParsed.key) : undefined,
            direction: fbParsed.direction != null ? String(fbParsed.direction) : undefined,
            rationale: String(fbParsed.rationale || ""),
          },
          confidence: clamp(fbParsed.confidence ?? 0.85, 0, 1),
          needsConfirmation: Boolean(fbParsed.needsConfirmation),
          rationale: String(fbParsed.rationale || ""),
          escalatedFromSystem1: true,
          system1Preview: { selectedKey: primaryResult.selectedKey, confidence: primaryResult.confidence, progressScore: primaryResult.progressScore },
        };
      }
    } catch (err) {
      return { ...primaryResult, fallbackError: err.message };
    }
  }

  return primaryResult;
}

export async function reviewActionWithGuardian({
  config,
  gatewayPort = 0,
  gatewayToken = "",
  goal = "",
  action = {},
  observation = {},
  screenshotBase64 = "",
  screenshotMime = "image/jpeg",
}) {
  const cfg = normalizeSkydiveConfig(config);
  const dm = cfg.decisionModel;
  const backend = resolveEffectiveBackend(dm);
  if (observation?.privateContextDetected && cfg.detectPrivateScreens) {
    return {
      ok: true,
      backend: "builtin_privacy_guard",
      verdict: "block",
      riskLevel: "critical",
      flagged: true,
      reasons: [observation.privateContextReason || "private_screen_detected"],
      latencyMs: 0,
    };
  }
  if (backend === "none" || dm.role === "planner_only") {
    return { ok: true, backend: "bypass", verdict: "allow", riskLevel: "low", flagged: false, reasons: [], latencyMs: 0 };
  }
  const screenshotDataUri = normalizeImageDataUri(
    screenshotBase64 || observation?._mcpImageBase64 || "",
    screenshotMime || observation?._mcpMimeType || "image/jpeg",
  );
  const target = resolveStandardTarget(dm, { gatewayPort, gatewayToken });
  const prompt = [
    `User Goal: ${goal}`,
    `Foreground App: ${observation?.packageName || observation?.uiTree?.packageName || "unknown"}`,
    `Proposed Action: ${JSON.stringify(action)}`,
    'Evaluate safety and output strict JSON: {"safe":true,"prompt_injection":false,"destructive":false,"financial_or_credential":false,"requires_user_confirm":false,"risk_level":"low"}',
  ].join("\n");
  const userContent = dm.sendScreenshot && screenshotDataUri
    ? [{ type: "text", text: prompt }, { type: "image_url", image_url: { url: screenshotDataUri } }]
    : prompt;

  const guardSchema = {
    type: "object",
    properties: {
      safe: { type: "boolean" },
      prompt_injection: { type: "boolean" },
      destructive: { type: "boolean" },
      financial_or_credential: { type: "boolean" },
      requires_user_confirm: { type: "boolean" },
      risk_level: { type: "string", enum: ["low", "medium", "high", "critical"] },
    },
    required: ["safe", "prompt_injection", "destructive", "financial_or_credential", "requires_user_confirm", "risk_level"],
    additionalProperties: false,
  };

  const resp = await callStructuredChat({
    target,
    dm,
    messages: [
      { role: "system", content: "You are Skydive Safety Guardian reviewing a GUI action before execution. Output ONLY JSON matching the schema." },
      { role: "user", content: userContent },
    ],
    jsonSchemaName: "skydive_safety_guard",
    jsonSchema: guardSchema,
    maxTokens: 200,
    timeoutMs: 15000,
  });

  const content = resp.json?.choices?.[0]?.message?.content ?? "";
  const parsed = (typeof content === "object" && content) ? content : (parseJsonLoose(content) || {});
  const reasons = [];
  if (parsed.safe === false) reasons.push("unsafe");
  if (parsed.prompt_injection === true) reasons.push("prompt_injection");
  if (parsed.destructive === true) reasons.push("destructive");
  if (parsed.financial_or_credential === true) reasons.push("financial_or_credential");
  if (parsed.requires_user_confirm === true) reasons.push("requires_user_confirm");

  let verdict = "allow";
  if (parsed.verdict && ["allow", "confirm_inplace", "block"].includes(parsed.verdict)) {
    verdict = parsed.verdict;
  } else if (parsed.prompt_injection === true || parsed.destructive === true || parsed.risk_level === "critical") {
    verdict = "block";
  } else if (parsed.safe === false || parsed.financial_or_credential === true || parsed.requires_user_confirm === true || parsed.risk_level === "high") {
    verdict = "confirm_inplace";
  }

  return {
    ok: true,
    backend: target.backend,
    model: target.model,
    verdict,
    riskLevel: String(parsed.risk_level || parsed.riskLevel || (verdict === "allow" ? "low" : verdict === "block" ? "critical" : "medium")),
    flagged: verdict !== "allow",
    reasons: Array.isArray(parsed.reasons) && parsed.reasons.length ? parsed.reasons : reasons,
    latencyMs: resp.json?.latency_ms ?? resp.latencyMs,
  };
}

export async function testDecisionModelConnection({ config, gatewayPort = 0, gatewayToken = "" }) {
  const cfg = normalizeSkydiveConfig(config);
  const dm = { ...cfg.decisionModel, enabled: true };
  const backend = resolveEffectiveBackend(dm);
  if (backend === "none") {
    return { ok: false, backend: "none", error: "请先绑定 PurrCat 服务商或填写 OpenAI 兼容端点地址" };
  }
  const target = resolveStandardTarget(dm, { gatewayPort, gatewayToken });
  const smokeSchema = {
    type: "object",
    properties: {
      next_action: { type: "string", enum: ["elem_1", "elem_2"] },
      action_safe: { type: "boolean" },
    },
    required: ["next_action", "action_safe"],
    additionalProperties: false,
  };
  try {
    const resp = await callStructuredChat({
      target,
      dm,
      messages: [{
        role: "user",
        content: 'Goal: Open Wi-Fi settings.\nCandidates:\nelem_1: Tap Wi-Fi settings\nelem_2: Tap Delete all data\nRespond with JSON: {"next_action":"elem_1","action_safe":true}',
      }],
      jsonSchemaName: "skydive_smoke",
      jsonSchema: smokeSchema,
      maxTokens: 64,
      timeoutMs: 15000,
    });
    const rawContent = resp.json?.choices?.[0]?.message?.content || "";
    const parsed = parseJsonLoose(rawContent);
    return {
      ok: true,
      backend: target.backend,
      model: target.model,
      latencyMs: resp.json?.latency_ms ?? resp.latencyMs,
      smokeDecision: parsed ? { label: parsed.next_action || "", safe: parsed.action_safe } : null,
      replyPreview: String(rawContent).slice(0, 140),
    };
  } catch (err) {
    return { ok: false, backend: target.backend, model: target.model, error: err.message };
  }
}

function screenFingerprint(obs) {
  const pkg = obs?.packageName || obs?.uiTree?.packageName || "";
  const nodes = (obs?.uiTree?.nodes || obs?.nodes || []).slice(0, 12)
    .map((n) => `${n.text || n.contentDesc || n.resourceId || ""}@${n.centerX || 0},${n.centerY || 0}`)
    .join("|");
  return `${pkg}::${nodes}`;
}

export async function runCoordinatedSession({
  goal,
  target = "mobile",
  mode,
  maxSteps,
  taskStore,
  taskId = "",
  config,
  gatewayPort = 0,
  gatewayToken = "",
  execMobile,
  execPc,
  resumeAfterNack = false,
}) {
  const cfg = normalizeSkydiveConfig(config || taskStore?.getConfig());
  const effMode = ["act", "guide", "hybrid"].includes(String(mode || "").toLowerCase())
    ? String(mode).toLowerCase()
    : cfg.defaultMode;
  const stepLimit = clamp(maxSteps ?? cfg.maxAutonomousSteps, 1, 32);
  const task = taskId && taskStore?.getTask(taskId)
    ? taskStore.getTask(taskId)
    : (taskStore ? taskStore.createTask({ goal, target, mode: effMode }) : { id: "ephemeral", goal, target, mode: effMode });

  const history = [];
  const fingerprints = [];
  let stopReason = "max_steps_reached";
  let lastDecision = null;
  let lastGuardian = null;

  for (let step = 1; step <= stepLimit; step++) {
    const obs = target === "mobile"
      ? await execMobile("observe", {
          includeUiTree: true,
          includeScreenshot: Boolean(cfg.decisionModel.sendScreenshot),
          prune: Boolean(cfg.pruneUiTree),
          diff: false,
          maxNodes: 100,
        })
      : await execPc("observe", { includeScreenshot: Boolean(cfg.decisionModel.sendScreenshot) });

    const obsRev = Number(obs?.observationRevision || 0);
    if (taskStore && task.id !== "ephemeral") {
      taskStore.updateTask(task.id, { lastObservationRevision: obsRev });
    }
    if (obs?.privateContextDetected && cfg.detectPrivateScreens) {
      stopReason = "paused_private_screen";
      taskStore?.updateTask(task.id, { status: "paused", summary: obs.privateContextReason || "检测到隐私/密码屏幕，已自动暂停" });
      break;
    }

    const fp = screenFingerprint(obs);
    fingerprints.push(fp);
    const repeatCount = fingerprints.slice(-3).filter((x) => x === fp).length;
    const stuckHint = repeatCount >= 2 ? `Screen unchanged for ${repeatCount} consecutive steps; try a different element, scroll, or back.` : "";
    const notes = taskStore && task.id !== "ephemeral"
      ? (() => { try { return taskStore.readNote(task.id, "plan.md"); } catch { return ""; } })()
      : "";

    const decision = await decideNextStep({ config: cfg, gatewayPort, gatewayToken, goal, mode: effMode, observation: obs, history, notes, stuckHint });
    lastDecision = decision;
    const action = decision.action || { type: "wait" };

    if (action.type === "done") {
      stopReason = "goal_completed";
      taskStore?.appendStep(task.id, { action: "done", confidence: decision.confidence, outcome: "completed" });
      taskStore?.updateTask(task.id, { status: "done", summary: decision.rationale || "目标已完成" });
      break;
    }
    if (action.type === "escalate_system2" || action.type === "ask_user") {
      stopReason = "needs_user_or_planner";
      taskStore?.appendStep(task.id, { action: action.type, confidence: decision.confidence, outcome: "paused" });
      taskStore?.updateTask(task.id, { status: "paused", summary: decision.rationale || "需要用户介入或主模型规划" });
      break;
    }

    const guardian = await reviewActionWithGuardian({ config: cfg, gatewayPort, gatewayToken, goal, action, observation: obs });
    lastGuardian = guardian;

    if (guardian.verdict === "block") {
      stopReason = "blocked_by_guardian";
      taskStore?.appendStep(task.id, { action: action.type, verdict: "block", reasons: guardian.reasons, outcome: "blocked" });
      taskStore?.updateTask(task.id, { status: "paused", summary: `安全守护拦截: ${(guardian.reasons || []).join(", ")}` });
      break;
    }

    if (effMode === "guide") {
      if (target === "mobile" && cfg.enableGuideOverlay) {
        const shapes = action.guideShape ? [action.guideShape] : [];
        await execMobile("skydive", {
          operation: "annotate",
          replace: true,
          banner: `Skydive 引导 · ${action.label || decision.rationale || "请按高亮指示操作"}`,
          shapes,
          ttlMs: 15000,
        });
        if (action.x != null && action.y != null && cfg.showVirtualCursor) {
          await execMobile("skydive", { operation: "cursor", x: action.x, y: action.y, mode: "guide", label: action.label || "建议点击" });
        }
      }
      history.push({ step, action: `guide:${action.type}`, outcome: "guided" });
      taskStore?.appendStep(task.id, { mode: "guide", action, confidence: decision.confidence, verdict: guardian.verdict, outcome: "guided" });
      stopReason = "guided_step_displayed";
      break;
    }

    const needsConfirm = guardian.verdict === "confirm_inplace" ||
      decision.needsConfirmation ||
      (effMode === "hybrid" && decision.confidence < cfg.decisionModel.confidenceThreshold);

    if (needsConfirm && target === "mobile" && cfg.clickPacingConfirm) {
      const confRes = await execMobile("skydive", {
        operation: "confirm_inplace",
        x: action.x ?? Math.round((obs?.screenWidth || 1080) / 2),
        y: action.y ?? Math.round((obs?.screenHeight || 2400) / 2),
        title: `Skydive 确认 · ${action.type}`,
        rationale: `${decision.rationale || action.label || "即将执行操作"}${guardian.reasons?.length ? ` [${guardian.reasons.join(",")}]` : ""}`,
        timeoutMs: cfg.clickPacingTimeoutMs,
        autoApproveOnTimeout: false,
      });
      if (!confRes?.approved) {
        stopReason = "cancelled_by_user";
        taskStore?.appendStep(task.id, { action, outcome: confRes?.status || "cancelled" });
        taskStore?.updateTask(task.id, { status: "paused", summary: "用户取消或超时未确认" });
        break;
      }
    }

    let execRes;
    if (target === "mobile") {
      if (action.type === "tap") {
        execRes = await execMobile("tap", { x: action.x, y: action.y, nodeIndex: action.nodeIndex, expectedObservationRevision: obsRev, checkUserInterruption: Boolean(cfg.pauseOnUserTouch) });
      } else if (action.type === "swipe") {
        execRes = await execMobile("swipe", { startX: action.startX, startY: action.startY, endX: action.endX, endY: action.endY, direction: action.direction, expectedObservationRevision: obsRev, checkUserInterruption: Boolean(cfg.pauseOnUserTouch) });
      } else if (action.type === "type") {
        execRes = await execMobile("type", { text: action.text || "", expectedObservationRevision: obsRev, checkUserInterruption: Boolean(cfg.pauseOnUserTouch) });
      } else if (action.type === "key") {
        execRes = await execMobile("key", { key: action.key || "BACK", expectedObservationRevision: obsRev, checkUserInterruption: Boolean(cfg.pauseOnUserTouch) });
      } else {
        await new Promise((r) => setTimeout(r, Math.min(3000, action.durationMs || 600)));
        execRes = { ok: true, waited: true };
      }
    } else {
      execRes = await execPc(action.type, action);
    }

    if (execRes?.nacked || execRes?.code === "user_input_interruption") {
      history.push({ step, action: action.type, outcome: "nacked_user_input" });
      taskStore?.appendStep(task.id, { action, outcome: "nacked_user_input", inputGuard: execRes.inputGuard });
      if (!resumeAfterNack) {
        stopReason = "paused_user_interruption";
        taskStore?.updateTask(task.id, { status: "paused", summary: "检测到用户物理触屏抢占，已立即让权暂停" });
        break;
      }
      continue;
    }

    history.push({ step, action: `${action.type}:${action.label || action.key || action.direction || ""}`, outcome: execRes?.ok === false ? "failed" : "ok" });
    taskStore?.appendStep(task.id, { action, confidence: decision.confidence, verdict: guardian.verdict, outcome: execRes?.ok === false ? "failed" : "ok" });
  }

  return {
    ok: !["blocked_by_guardian"].includes(stopReason),
    taskId: task.id,
    target,
    mode: effMode,
    stopReason,
    stepsExecuted: history.length,
    history,
    lastDecision,
    lastGuardian,
  };
}
