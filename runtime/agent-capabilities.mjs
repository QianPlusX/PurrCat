import fsSync from "node:fs";
import path from "node:path";

/**
 * 叶子能力注册表（零内部依赖）：
 * 以正白名单（positive-identity）定义各 Agent Harness 的引导协议、模型/思考配置选项、
 * MCP 启动预裁剪与内联压缩语义；未知 agentId 严格 fail-closed。
 */

function freezeSet(items) {
  const set = new Set(items);
  const deny = () => {
    throw new TypeError("Cannot mutate frozen capability set");
  };
  Object.defineProperties(set, {
    add: {value: deny, enumerable: false, configurable: false, writable: false},
    delete: {value: deny, enumerable: false, configurable: false, writable: false},
    clear: {value: deny, enumerable: false, configurable: false, writable: false},
  });
  return Object.freeze(set);
}

export const DEFAULT_STEER_PROTOCOL = "interrupt-continue";

export const HARNESS_STEER_PROTOCOL = Object.freeze({
  pi: "pi-rpc",
  codex: "steering-request",
  claude: "steering-request",
  antigravity: "steering-request",
  omp: "steering-request",
  kiro: "session-steer",
  kas: "session-steer",
  goose: "session-steer",
  opencode: "concurrent-prompt",
  opencode2: "concurrent-prompt",
});

export const HARNESS_STEER_NEEDS_LOSS_RECOVERY = freezeSet([
  "codex",
  "claude",
  "goose",
]);

export const HARNESS_MODEL_VIA_CONFIG_OPTION = freezeSet([
  "codex",
  "claude",
  "opencode2",
  "antigravity",
  "pi",
  "goose",
  "deepseek",
  "copilot",
]);

export const HARNESS_EFFORT_VIA_CONFIG_OPTION = freezeSet([
  "codex",
  "claude",
  "antigravity",
  "pi",
  "goose",
  "deepseek",
  "copilot",
]);

export const HARNESS_EFFORT_FROM_ADVERTISED = freezeSet([
  "antigravity",
  "pi",
  "opencode2",
  "omp",
  "goose",
  "deepseek",
  "copilot",
]);

export const HARNESS_MODEL_SELECT_UNCHECKED = freezeSet([
  "antigravity",
  "opencode2",
  "omp",
]);

export const HARNESS_PRUNE_UNSTARTABLE_MCP = freezeSet([
  "codex",
  "claude",
  "antigravity",
  "opencode2",
  "omp",
  "pi",
  "goose",
]);

export const HARNESS_COMPACTS_INLINE = freezeSet([
  "pi",
  "codex",
  "claude",
]);

const KNOWN_HARNESSES = freezeSet([
  ...Object.keys(HARNESS_STEER_PROTOCOL),
  ...HARNESS_STEER_NEEDS_LOSS_RECOVERY,
  ...HARNESS_MODEL_VIA_CONFIG_OPTION,
  ...HARNESS_EFFORT_VIA_CONFIG_OPTION,
  ...HARNESS_EFFORT_FROM_ADVERTISED,
  ...HARNESS_MODEL_SELECT_UNCHECKED,
  ...HARNESS_PRUNE_UNSTARTABLE_MCP,
  ...HARNESS_COMPACTS_INLINE,
]);

function normalizeAgentKey(agentId, manifest = null) {
  const base = manifest && typeof manifest === "object" && typeof manifest.baseEngineId === "string" && manifest.baseEngineId.trim()
    ? manifest.baseEngineId
    : agentId;
  return typeof base === "string" ? base.trim().toLowerCase() : "";
}

export function effortConfigOptionId(agentId) {
  const id = normalizeAgentKey(agentId);
  if (id === "antigravity") return "thinking_level";
  if (id === "pi") return "thought_level";
  if (id === "codex" || id === "deepseek" || id === "copilot") return "reasoning_effort";
  if (id === "goose") return "thinking_effort";
  return "effort";
}

function extractErrorDetails(err) {
  if (!err) return {message: "", code: "", dataText: "", combined: ""};
  if (typeof err === "string") {
    const clean = err.trim();
    return {message: clean, code: "", dataText: "", combined: clean};
  }
  const message = String(err.message || "").trim();
  const code = err.code !== undefined && err.code !== null ? String(err.code).trim() : "";
  let dataText = "";
  if (err.data !== undefined && err.data !== null) {
    if (typeof err.data === "string") dataText = err.data.trim();
    else {
      try { dataText = JSON.stringify(err.data); } catch { dataText = String(err.data); }
    }
  }
  const combined = [message, dataText].filter(Boolean).join(" ").trim();
  return {message, code, dataText, combined};
}

const TRANSPORT_OR_INFRA_ERROR_RE = /\b(?:ECONNRESET|ECONNREFUSED|ECONNABORTED|ETIMEDOUT|EPIPE|ENOTFOUND|EAI_AGAIN|ENETUNREACH|EHOSTUNREACH|EPERM|ACP_STREAM_STALL)\b|unexpected\s+eof|socket\s+hang\s+up|connection\s+(?:reset|refused|aborted|closed|lost)|broken\s+pipe|stream\s+(?:closed|disconnected|aborted|reset|reading\s+error)|premature\s+close|http2:|RST_STREAM|GOAWAY|PROTOCOL_ERROR|timed?\s*out\b|deadline\s+exceeded|请求超时|进程未运行|已退出|Agent\s*已停止|rate\s*limit|too\s+many\s+requests|\b(?:401|403|429|500|502|503|504|529)\b|unauthenticated|unauthorized|invalid\s+api\s+key|quota\s+exceeded|insufficient_quota|credit\s+balance|service\s+unavailable|bad\s+gateway|gateway\s+timeout|overloaded/i;

const EFFORT_SUBJECT_RE = /\b(?:reasoning[_\s-]?effort|thinking[_\s-]?level|thought[_\s-]?level|thinking[_\s-]?effort|thinking[_\s-]?budget|extended[_\s-]?thinking|effort[_\s-]?level|effort)\b/i;

const REFUSAL_VERB_RE = /\b(?:not\s+supported|unsupported|invalid|unknown|unrecognized|rejected|refused|disallowed|not\s+allowed|not\s+available|unavailable|not\s+valid|not\s+advertised|not\s+in\s+advertised|does\s+not\s+support|cannot\s+(?:set|use|accept|apply)|incompatible|out\s+of\s+range)\b/i;

const MODEL_REFUSAL_RE = /\b(?:model[_\s-]?not[_\s-]?found|unknown\s+model(?:\s+(?:key|id|name))?|invalid\s+model(?:\s+(?:id|name|value|option))?|unsupported\s+model|unrecognized\s+model|no\s+such\s+model|model\s+not\s+advertised|not\s+in\s+advertised\s+models|model\s+(?:is\s+)?(?:not\s+(?:found|supported|available|allowed|valid|enabled|advertised)|does\s+not\s+exist|unavailable|invalid|unsupported|deprecated|retired|denied|rejected)|requested\s+model\s+[^\n]*?(?:not\s+found|unavailable|not\s+supported|invalid|rejected)|cannot\s+(?:use|select|switch\s+to)\s+model)\b/i;

const MODEL_NAMED_REFUSAL_RE = /\bmodel\s+['"`]?[a-z0-9._:/-]{2,80}['"`]?\s+(?:is\s+)?(?:not\s+(?:found|supported|available|allowed|valid|advertised|in\s+advertised)|does\s+not\s+exist|unavailable|invalid|unsupported|rejected|refused)\b/i;

export function isEffortRefusedByModel(agentId, err) {
  const {code, combined} = extractErrorDetails(err);
  if (!combined && !code) return false;
  if (TRANSPORT_OR_INFRA_ERROR_RE.test(combined) || TRANSPORT_OR_INFRA_ERROR_RE.test(code)) {
    return false;
  }
  if (code === "EFFORT_NOT_SUPPORTED" || code === "INVALID_EFFORT") return true;
  const optId = effortConfigOptionId(agentId);
  const mentionsEffort = EFFORT_SUBJECT_RE.test(combined) || combined.toLowerCase().includes(optId.toLowerCase());
  if (!mentionsEffort) return false;
  if (code === "CONFIG_OPTION_NOT_ADVERTISED") return true;
  return REFUSAL_VERB_RE.test(combined);
}

export function isModelRefusalError(agentId, err) {
  const {code, combined} = extractErrorDetails(err);
  if (!combined && !code) return false;
  if (TRANSPORT_OR_INFRA_ERROR_RE.test(combined) || TRANSPORT_OR_INFRA_ERROR_RE.test(code)) {
    return false;
  }
  if (code === "MODEL_NOT_ADVERTISED" || code === "INVALID_MODEL" || code === "MODEL_REFUSED") {
    return true;
  }
  // 区分“当前模型拒绝某个思考强度/effort”与“模型本身被拒绝”
  if (isEffortRefusedByModel(agentId, err)) return false;
  return MODEL_REFUSAL_RE.test(combined) || MODEL_NAMED_REFUSAL_RE.test(combined);
}

export function resolveHarnessCapabilities(agentId, manifest = null, negotiatedCaps = null) {
  const id = normalizeAgentKey(agentId, manifest);
  const known = Boolean(id && KNOWN_HARNESSES.has(id));
  if (!known) {
    return Object.freeze({
      agentId: id,
      known: false,
      steerProtocol: DEFAULT_STEER_PROTOCOL,
      steerNeedsLossRecovery: false,
      modelViaConfigOption: false,
      effortViaConfigOption: false,
      effortFromAdvertised: false,
      effortConfigOptionId: effortConfigOptionId(id),
      modelSelectUnchecked: false,
      pruneUnstartableMcp: false,
      compactsInline: false,
      supportsSessionClose: false,
      supportsSessionFork: false,
      supportsSessionResume: false,
      supportsLoadSession: false,
    });
  }

  const neg = negotiatedCaps && typeof negotiatedCaps === "object" ? negotiatedCaps : null;
  const manifestCaps = manifest && typeof manifest === "object" && manifest.capabilities && typeof manifest.capabilities === "object"
    ? manifest.capabilities
    : null;

  return Object.freeze({
    agentId: id,
    known: true,
    steerProtocol: Object.hasOwn(HARNESS_STEER_PROTOCOL, id)
      ? HARNESS_STEER_PROTOCOL[id]
      : DEFAULT_STEER_PROTOCOL,
    steerNeedsLossRecovery: HARNESS_STEER_NEEDS_LOSS_RECOVERY.has(id),
    modelViaConfigOption: HARNESS_MODEL_VIA_CONFIG_OPTION.has(id),
    effortViaConfigOption: HARNESS_EFFORT_VIA_CONFIG_OPTION.has(id),
    effortFromAdvertised: HARNESS_EFFORT_FROM_ADVERTISED.has(id),
    effortConfigOptionId: effortConfigOptionId(id),
    modelSelectUnchecked: HARNESS_MODEL_SELECT_UNCHECKED.has(id),
    pruneUnstartableMcp: HARNESS_PRUNE_UNSTARTABLE_MCP.has(id),
    compactsInline: HARNESS_COMPACTS_INLINE.has(id),
    supportsSessionClose: Boolean(neg?.sessionCapabilities?.close),
    supportsSessionFork: Boolean(neg?.sessionCapabilities?.fork ?? manifestCaps?.fork),
    supportsSessionResume: Boolean(neg?.sessionCapabilities?.resume),
    supportsLoadSession: Boolean(neg?.loadSession),
  });
}

function isRemoteMcpServer(server) {
  if (!server || typeof server !== "object") return false;
  const type = String(server.type || server.transport || "").trim().toLowerCase();
  if (type === "http" || type === "sse" || type === "streamable-http" || type === "streamable_http") {
    return true;
  }
  if (typeof server.url === "string" && server.url.trim().length > 0 && !server.command) {
    return true;
  }
  return false;
}

function checkExecutableCandidate(filePath) {
  let st;
  try {
    st = fsSync.statSync(filePath);
  } catch (err) {
    if (err?.code === "EACCES" || err?.code === "EPERM") return {ok: false, reason: "permission_denied"};
    return {ok: false, reason: "not_found"};
  }
  if (!st.isFile()) return {ok: false, reason: "not_a_file"};
  try {
    fsSync.accessSync(filePath, fsSync.constants.X_OK);
    return {ok: true, reason: null};
  } catch {
    return {ok: false, reason: "not_executable"};
  }
}

function checkCommandRunnable(command, pathEnv) {
  const cmd = typeof command === "string" ? command.trim() : "";
  if (!cmd) return {ok: false, reason: "missing_command"};
  if (path.isAbsolute(cmd) || cmd.includes("/") || (path.sep !== "/" && cmd.includes(path.sep))) {
    return checkExecutableCandidate(cmd);
  }
  const dirs = String(pathEnv || "").split(path.delimiter).filter(Boolean);
  let fallbackReason = "not_found";
  for (const dir of dirs) {
    const res = checkExecutableCandidate(path.join(dir, cmd));
    if (res.ok) return res;
    if (res.reason === "not_executable" || res.reason === "permission_denied") {
      fallbackReason = res.reason;
    } else if (res.reason === "not_a_file" && fallbackReason === "not_found") {
      fallbackReason = "not_a_file";
    }
  }
  return {ok: false, reason: fallbackReason};
}

export function pruneUnstartableMcpServers(servers, pathEnv = process.env.PATH) {
  const runnable = [];
  const pruned = [];
  if (!Array.isArray(servers) || servers.length === 0) {
    return {runnable, pruned};
  }
  for (const srv of servers) {
    if (!srv || typeof srv !== "object") continue;
    if (isRemoteMcpServer(srv)) {
      runnable.push(srv);
      continue;
    }
    const name = String(srv.name || "").trim();
    const command = typeof srv.command === "string" ? srv.command.trim() : "";
    const check = checkCommandRunnable(command, pathEnv);
    if (check.ok) {
      runnable.push(srv);
    } else {
      pruned.push({name, command, reason: check.reason});
    }
  }
  return {runnable, pruned};
}
