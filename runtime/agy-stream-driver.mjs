import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {randomBytes} from "node:crypto";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {parsePlanSteps} from "./plan-progress.mjs";
import {agyModelOptions} from "./agent-model-options.mjs";
import {agyFailureMessage, agyToolDetails} from "./tool-details.mjs";
import {
  readAgentControlProfileSync,
  readLaunchControlSync,
  computeAgentControlFingerprint,
} from "./agent-control.mjs";
import {
  AcpStreamStallError,
  computeStallTimeoutMs,
  isAgyModelCatalogError,
  isSoftAgentErrorReply,
  parseAgyInternalRetryLine,
  extractStepUpdateDelta,
} from "./acp-driver.mjs";
import {createProcessStallGuard} from "./liveness-oracle.mjs";

const DEFAULT_HOME = process.env.HOME || os.homedir();

export const AGY_EFFORT_SUFFIX = /-(low|medium|high|xhigh|max)$/i;
export const AGY_EFFORT_ORDER = ["low", "medium", "high", "xhigh", "max"];
export const AGY_CLI_ONLY_SLASH_RE = /^\/(?:help|model|models|usage|credits|changelog|config|btw|agents|skills|hooks|plugins|permissions|effort)\b/i;

let cachedAgyRawModels = [];

export function getCachedAgyRawModels() {
  return cachedAgyRawModels;
}

export function setCachedAgyRawModels(models) {
  cachedAgyRawModels = Array.isArray(models) ? models : [];
  return cachedAgyRawModels;
}

export function missingNativeConversation(message) {
  if (/\b(?:token|credentials?|authentication|authorization)\b/i.test(message)) return false;
  const detail = message.replace(/[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}/gi, "")
    .replace(/[\s:"'\x60]+/g, " ");
  return /\b(?:unknown|invalid|no such) (?:session|conversation|trajectory)\b|\b(?:session|conversation|trajectory)(?: (?:with )?id)? (?:was |is )?(?:not found|does not exist|expired)\b/i.test(detail);
}

export function updateConfigOptionValues(configOptions, patch) {
  if (!Array.isArray(configOptions) || !patch || typeof patch !== "object") return configOptions || [];
  return configOptions.map(opt => {
    if (!opt || !Object.hasOwn(patch, opt.id)) return opt;
    const nextVal = patch[opt.id];
    return nextVal ? {...opt, currentValue: nextVal} : opt;
  });
}

export function thoughtConfigOption(configOptions) {
  return (Array.isArray(configOptions) ? configOptions : []).find(opt => {
    const probe = `${opt?.category || ""} ${opt?.id || ""} ${opt?.name || ""}`.toLowerCase();
    return probe.includes("thought") || probe.includes("thinking") || probe.includes("effort") || probe.includes("reasoning");
  }) || null;
}

/** Normalize provider-specific thought option ids to thought_level while keeping the wire id as an alias. */
export function normalizeAcpConfigOptions(configOptions) {
  const list = Array.isArray(configOptions) ? configOptions.map(opt => ({...opt})) : [];
  const thought = thoughtConfigOption(list);
  const aliases = {};
  if (thought && thought.id !== "thought_level") {
    aliases.thought_level = thought.id;
    thought.id = "thought_level";
  }
  if (thought && !thought.category) thought.category = "thought_level";
  if (thought) {
    // OpenCode reports "default" as an effort value; the app models the unset level as null.
    if (Array.isArray(thought.options)) {
      thought.options = thought.options.filter(option => String(option?.value || "").trim().toLowerCase() !== "default");
    }
    if (String(thought.currentValue || "").trim().toLowerCase() === "default") thought.currentValue = "";
  }
  return {configOptions: list, aliases};
}

export function modelsFromConfigOptions(configOptions) {
  const modelOpt = (Array.isArray(configOptions) ? configOptions : []).find(opt => opt?.id === "model" || opt?.category === "model");
  if (!modelOpt || !Array.isArray(modelOpt.options)) return [];
  return modelOpt.options.map(option => ({
    modelId: String(option?.value || ""),
    name: String(option?.name || option?.value || ""),
    description: String(option?.description || ""),
  })).filter(option => option.modelId);
}

export function splitAgyModelEffort(rawId) {
  const clean = String(rawId || "").trim();
  if (!clean) return {baseId: "", effort: null};
  const m = AGY_EFFORT_SUFFIX.exec(clean);
  if (!m) return {baseId: clean, effort: null};
  return {baseId: clean.slice(0, -m[0].length), effort: m[1].toLowerCase()};
}

export function agyConcreteModelCoversEffort(agentId, concreteModel, desiredEffort, isAgyEngineFn = null) {
  const isAgy = typeof isAgyEngineFn === "function"
    ? isAgyEngineFn(agentId)
    : (agentId === "antigravity" || /^antigravity(?::|[-_])/i.test(String(agentId || "")));
  if (!isAgy || !concreteModel || !desiredEffort) return false;
  const {effort} = splitAgyModelEffort(concreteModel);
  return Boolean(effort) && effort === String(desiredEffort).trim().toLowerCase();
}

export function groupAgyModelsList(rawList) {
  const grouped = new Map();
  for (const item of rawList || []) {
    const id = String(item?.modelId || item?.id || "").trim();
    if (!id) continue;
    const rawName = String(item?.name || id).trim();
    const {baseId, effort} = splitAgyModelEffort(id);
    const cleanName = effort ? rawName.replace(/\s*\((?:low|medium|high|xhigh|extra|max)\)\s*$/i, "").trim() : rawName;
    if (!grouped.has(baseId)) {
      grouped.set(baseId, {
        id: baseId,
        modelId: baseId,
        name: cleanName || baseId,
        efforts: [],
        variants: [],
        variantMap: {},
      });
    }
    const entry = grouped.get(baseId);
    if (effort) {
      if (!entry.efforts.includes(effort)) entry.efforts.push(effort);
      entry.variantMap[effort] = id;
    } else {
      entry.variantMap.default = id;
    }
    if (!entry.variants.includes(id)) entry.variants.push(id);
  }
  return [...grouped.values()].map(entry => ({
    ...entry,
    efforts: entry.efforts.sort((a, b) => AGY_EFFORT_ORDER.indexOf(a) - AGY_EFFORT_ORDER.indexOf(b)),
  }));
}

export function resolveAgyConcreteModel(modelId, effort, knownModels = null, fallbackGroupedModels = null) {
  const clean = String(modelId || "").trim();
  if (!clean) return null;
  const source = Array.isArray(knownModels) && knownModels.length ? knownModels : cachedAgyRawModels;
  const rawIds = new Set(source.map(m => String(m?.modelId || m?.id || "").trim()).filter(Boolean));
  // 进程重启后内存 cachedAgyRawModels 为空时，回退读取持久化在会话中的 grouped availableModels 变体表
  if (rawIds.size === 0 && Array.isArray(fallbackGroupedModels)) {
    for (const g of fallbackGroupedModels) {
      if (Array.isArray(g?.variants)) {
        for (const v of g.variants) {
          const s = String(v || "").trim();
          if (s) rawIds.add(s);
        }
      }
      if (g?.variantMap && typeof g.variantMap === "object") {
        for (const v of Object.values(g.variantMap)) {
          const s = String(v || "").trim();
          if (s) rawIds.add(s);
        }
      }
    }
  }
  const {baseId, effort: embeddedEffort} = splitAgyModelEffort(clean);
  const desiredEffort = String(effort || embeddedEffort || "").trim().toLowerCase();
  if (desiredEffort) {
    const candidate = `${baseId}-${desiredEffort}`;
    if (rawIds.has(candidate)) return candidate;
  }
  if (embeddedEffort && rawIds.has(clean)) return clean;
  // 若传入的是分组基名（如 gemini-4-neon），优先挑选默认 high -> medium -> 任意可用变体，避免隐藏路由注入的裸基名掩盖官方 concrete 变体
  for (const pref of ["high", "medium", "low", "xhigh", "max"]) {
    const c = `${baseId}-${pref}`;
    if (rawIds.has(c)) return c;
  }
  if (rawIds.has(clean)) return clean;
  return clean;
}

/** 为每个自定义服务商会话生成独立隔离 settings 文件，消除多并发会话竞争同一文件，且不污染用户 settings.json。 */
export async function writeAgyCustomSettings(providerInfo, model, sessionId = "default", targetHome = DEFAULT_HOME) {
  if (!providerInfo?.id) return null;
  const dir = path.join(targetHome || DEFAULT_HOME, ".gemini", "antigravity-cli", "galiais-sessions");
  await fs.mkdir(dir, {recursive: true, mode: 0o700});
  const safeSid = String(sessionId || "default").replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 64) || "default";
  const settingsPath = path.join(dir, `settings-${safeSid}.json`);
  const tmpPath = `${settingsPath}.${randomBytes(4).toString("hex")}.tmp`;
  const modelName = String(model || providerInfo.model || "gemini-2.5-pro").trim();
  const payload = {
    modelProvider: "gemini",
    model: modelName,
    customModelsConfig: {
      // CLI 的 customModels 是按模型选择键索引的对象（不是数组）；名称须与 --model 一致。
      // gemini 指 CLI 到本地网关的协议，上游模型可以是 GPT/Claude 等任意自定义名称。
      customModels: {[modelName]: {apiProvider: "gemini", modelName}},
    },
  };
  await fs.writeFile(tmpPath, JSON.stringify(payload, null, 2) + "\n", {mode: 0o600});
  await fs.rename(tmpPath, settingsPath);
  return settingsPath;
}

/** Context window the app explicitly configured for this provider/model. */
export function providerContextWindow(providerInfo, model) {
  const capabilities = providerInfo?.modelCapabilities;
  if (!capabilities || typeof capabilities !== "object" || Array.isArray(capabilities)) return 0;
  const candidates = [model, providerInfo?.modelMap?.[model]];
  for (const candidate of candidates) {
    const value = Number(capabilities[candidate]?.contextWindow);
    if (Number.isFinite(value) && value > 0) return Math.round(value);
  }
  return 0;
}

export function resolveAcpWireMode(agentId, mode, availableModes = null, isAgyEngineFn = null, fallbackWhenEmpty = false) {
  const clean = typeof mode === "string" ? mode.trim() : "";
  if (!clean) return clean;
  const isAgy = typeof isAgyEngineFn === "function"
    ? isAgyEngineFn(agentId)
    : (agentId === "antigravity" || /^antigravity(?::|[-_])/i.test(String(agentId || "")));
  if (!isAgy || clean !== "auto") return clean;
  if (!Array.isArray(availableModes) || availableModes.length === 0) {
    return fallbackWhenEmpty ? "accept-edits" : clean;
  }
  const ids = new Set(availableModes.map(m => String(m?.id || m?.value || "").trim()).filter(Boolean));
  if (!ids.has("auto") && ids.has("accept-edits")) return "accept-edits";
  return clean;
}

/** 计算会话当前是否处于完全访问（bypassPermissions）态，兼容旧记录仅有 mode==="bypass" 或仅有 launchOpts.bypassPermissions 的情况。 */
export function effectiveSessionBypass(record, launchOverrides = null) {
  if (typeof launchOverrides?.bypassPermissions === "boolean") return launchOverrides.bypassPermissions;
  if (typeof record?.launchOpts?.bypassPermissions === "boolean") return record.launchOpts.bypassPermissions;
  if (typeof record?.bypassPermissions === "boolean") return record.bypassPermissions;
  return record?.mode === "bypass";
}

/** Antigravity 1.6.0 ACP 在 `--dangerously-skip-permissions` 下仍回报 `currentModeId: "default"`；对外统一归一化为 `"bypass"`。 */
export function normalizeAgySessionMode(isAgy, mode, bypassPermissions) {
  if (isAgy && bypassPermissions === true) return "bypass";
  return mode;
}

/** 统一计算 `sessions/setMode` 状态迁移，避免 Antigravity 切到 `bypass` 后 `record.mode` 仍残留在旧模式或切回时漏同步 ACP 模式。 */
export function resolveSetModeTransition({
  isAgy = false,
  protocol = "acp",
  previousMode = null,
  previousBypass = false,
  nextMode = null,
  effectiveMode = null,
  readOnly = false,
  botSession = false,
} = {}) {
  const wantBypass = nextMode === "bypass";
  if (wantBypass && (readOnly || (botSession && previousMode === "plan"))) {
    throw new Error("只读会话禁止启用全自动放行模式");
  }
  const wasBypass = Boolean(previousBypass);
  const bypassChanged = wantBypass !== wasBypass;
  const storedMode = wantBypass ? (isAgy ? "bypass" : previousMode) : effectiveMode;
  const shouldRestartDriver = protocol === "acp" && bypassChanged;
  const shouldSetPendingModeSync = protocol === "acp" && !wantBypass && Boolean(effectiveMode) && (effectiveMode !== previousMode || bypassChanged);
  return {wantBypass, wasBypass, bypassChanged, storedMode, shouldRestartDriver, shouldSetPendingModeSync};
}

/** 提取 Antigravity 1.6.0+ ACP `usage_update._meta.antigravity.turnUsage` 精确令牌结构。 */
export function extractAgyTurnUsage(update) {
  const tu = update?._meta?.antigravity?.turnUsage;
  if (!tu || typeof tu !== "object") return null;
  const num = k => (typeof tu[k] === "number" && Number.isFinite(tu[k]) && tu[k] >= 0 ? Math.round(tu[k]) : 0);
  const inputTokens = num("inputTokens");
  const outputTokens = num("outputTokens");
  const cachedReadTokens = num("cachedReadTokens");
  const cachedWriteTokens = num("cachedWriteTokens");
  const thoughtTokens = num("thoughtTokens");
  const totalTokens = num("totalTokens");
  if (inputTokens === 0 && outputTokens === 0 && cachedReadTokens === 0 && cachedWriteTokens === 0 && thoughtTokens === 0 && totalTokens === 0) {
    return null;
  }
  return {inputTokens, outputTokens, cachedReadTokens, cachedWriteTokens, thoughtTokens, totalTokens};
}

/** 根据 Antigravity 1.6.0 轮内累计 `turnUsage` 计算单步精确增量并归一化为统一总输入口径。 */
export function computeAgyStepDelta(curr, prev = null) {
  if (!curr || typeof curr !== "object") return null;
  const sub = (k) => {
    const c = Math.max(0, Number(curr[k] || 0));
    const p = prev ? Math.max(0, Number(prev[k] || 0)) : 0;
    return c >= p ? c - p : c;
  };
  const rawIn = sub("inputTokens");
  const out = sub("outputTokens");
  const cacheRead = sub("cachedReadTokens");
  const cacheWrite = sub("cachedWriteTokens");
  const reasoning = sub("thoughtTokens");
  const rawTotal = sub("totalTokens");
  const totalIn = resolveNormalizedTotalInput(rawIn, out, cacheRead, cacheWrite, rawTotal, true, reasoning);
  if (totalIn <= 0 && out <= 0) return null;
  return {in: totalIn, out, cacheRead, cacheWrite, reasoning};
}

/** 将 `_meta.antigravity.turnUsage` 归一化并展平到 `usage_update` 顶层字段，供前端实时令牌面板直接消费。 */
export function enrichAgyUsageUpdate(update) {
  if (!update || update.sessionUpdate !== "usage_update") return update;
  if (update.inputTokens !== undefined || update.outputTokens !== undefined) return update;
  const tu = extractAgyTurnUsage(update);
  if (!tu) return update;
  const normalizedIn = resolveNormalizedTotalInput(
    tu.inputTokens, tu.outputTokens, tu.cachedReadTokens, tu.cachedWriteTokens, tu.totalTokens, true, tu.thoughtTokens,
  );
  return {...update, ...tu, inputTokens: normalizedIn};
}

export function inferModelContextWindow(model, isCustomProvider = false) {
  const m = String(model || "").trim().toLowerCase();
  if (m.includes("[1m]") || m.includes("1m-context")) return 1_000_000;
  if (m.startsWith("gemini") || m.includes("gemini-")) return 1_048_576;
  if (m.startsWith("gpt-4.1")) return 1_047_576;
  if (m.startsWith("gpt-6.2-sol") || m.startsWith("gpt-6.1-sol") || m.startsWith("gpt-6.1-terra")) return 500_000;
  if (m.startsWith("gpt-daybreak-red")) return 372_000;
  if (m.startsWith("gpt-6") || m.startsWith("gpt-5") || m.startsWith("gpt-reserve") || m.includes("codex") || m.startsWith("gpt-daybreak")) return 272_000;
  if (m.startsWith("o1") || m.startsWith("o3") || m.startsWith("o4")) return 200_000;
  if (m.startsWith("claude") || m.includes("claude-")) return 200_000;
  if (m.includes("qwen3") || m.includes("qwen-3")) return 262_144;
  if (m.includes("kimi") || m.includes("moonshot") || m.includes("grok-4") || m.includes("grok-3") || m.includes("doubao")) return 256_000;
  if (m.includes("glm-5") || m.includes("minimax")) return 200_000;
  if (m.includes("deepseek") || m.includes("glm-4") || m.includes("gpt-4") || m.includes("gpt-oss") || m.includes("qwen")) return 128_000;
  return isCustomProvider ? 128_000 : 1_048_576;
}

/** 将各驱动返回的 input/cache/output 归一化为统一总输入口径（totalIn = uncached + cacheRead + cacheWrite）。 */
export function resolveNormalizedTotalInput(rawIn, outTok, cacheR, cacheW, rawTotal, exclusiveByDefault = false, reasoningTok = 0) {
  const inNum = Math.max(0, Number(rawIn || 0));
  const cSum = Math.max(0, Number(cacheR || 0)) + Math.max(0, Number(cacheW || 0));
  const outNum = Math.max(0, Number(outTok || 0));
  const reasonNum = Math.max(0, Number(reasoningTok || 0));
  const totNum = Math.max(0, Number(rawTotal || 0));
  if (cSum <= 0) return inNum;
  if (inNum > 0 && inNum < cSum) return inNum + cSum;
  if (totNum > 0) {
    const diffExcl = Math.min(
      Math.abs(totNum - (inNum + cSum + outNum)),
      Math.abs(totNum - (inNum + cSum + outNum + reasonNum)),
    );
    const diffIncl = Math.min(
      Math.abs(totNum - (inNum + outNum)),
      Math.abs(totNum - (inNum + outNum + reasonNum)),
    );
    if (diffExcl < diffIncl) return inNum + cSum;
    if (diffIncl < diffExcl) return inNum;
  }
  return exclusiveByDefault ? (inNum + cSum) : inNum;
}

export function stepContextTokensOf(u, exclusiveByDefault = false) {
  if (!u || typeof u !== "object") return 0;
  const rawIn = Number(u.input_tokens ?? u.inputTokens ?? u.prompt_tokens ?? u.promptTokenCount ?? 0);
  const outTok = Number(u.output_tokens ?? u.outputTokens ?? u.completion_tokens ?? u.candidatesTokenCount ?? 0);
  const cacheR = Number(u.cache_read_tokens ?? u.cached_read_tokens ?? u.cachedReadTokens ?? u.cacheReadTokens ?? u.cachedContentTokenCount ?? 0);
  const cacheW = Number(u.cache_write_tokens ?? u.cached_write_tokens ?? u.cachedWriteTokens ?? u.cacheWriteTokens ?? 0);
  const reasoning = Number(u.thinking_tokens ?? u.thoughtTokens ?? u.reasoningTokens ?? u.thoughtsTokenCount ?? 0);
  const total = Number(u.total_tokens ?? u.totalTokens ?? u.totalTokenCount ?? 0);
  if (rawIn > 0 || outTok > 0 || cacheR > 0 || cacheW > 0) {
    const totalIn = resolveNormalizedTotalInput(rawIn, outTok, cacheR, cacheW, total, exclusiveByDefault, reasoning);
    return totalIn + Math.max(0, outTok);
  }
  return total;
}

/**
 * stream-json 与原生终端共用的会话参数。推理强度（agyModelOptions）与自定义模型注册
 * （writeAgyCustomSettings 生成 --settings）由调用方处理，两条路径因此保持同一模型、档位与服务商配置。
 */
export function agyConversationArgs(
  {model, effort, mode, remoteSessionId, availableModels, additionalDirectories = [], launchOpts = {}, agentId = "antigravity"},
  provider,
  {home = DEFAULT_HOME, resolveConcreteModel = resolveAgyConcreteModel} = {},
) {
  const effectiveModel = provider?.id ? (model || provider.model) : resolveConcreteModel(model, effort, null, availableModels);
  const args = [];
  if (effectiveModel) args.push("--model", effectiveModel);
  if (launchOpts?.bypassPermissions || mode === "bypass") args.push("--dangerously-skip-permissions");
  else if (mode === "auto" && !launchOpts?.sandbox) args.push("--mode", "accept-edits");
  else if (["accept-edits", "auto", "plan"].includes(mode)) args.push("--mode", mode);
  if (launchOpts?.sandbox) args.push("--sandbox");
  if (launchOpts?.agentName) args.push("--agent", launchOpts.agentName);
  const dirs = Array.isArray(additionalDirectories) && additionalDirectories.length
    ? additionalDirectories
    : (Array.isArray(launchOpts?.additionalDirectories) ? launchOpts.additionalDirectories : []);
  for (const rawDir of dirs.slice(0, 16)) {
    const clean = typeof rawDir === "string" ? rawDir.trim() : "";
    if (clean && path.isAbsolute(clean)) args.push("--add-dir", clean);
  }
  const ctrl = typeof readAgentControlProfileSync === "function"
    ? readLaunchControlSync(agentId || "antigravity", {home})
    : {enabled: false};
  if (ctrl.enabled) {
    const inj = ctrl.injections || {};
    if (inj.agyDisableSlashCommands === true) args.push("--disable-slash-commands");
    if (inj.agyPrintTimeoutSec != null) args.push("--print-timeout", String(inj.agyPrintTimeoutSec));
    if (inj.agyOverrideUserAgent?.trim()) args.push("--override_user_agent_name", inj.agyOverrideUserAgent.trim());
    if (Array.isArray(ctrl.runtime?.extraCliArgs) && ctrl.runtime.extraCliArgs.length) {
      args.push(...ctrl.runtime.extraCliArgs);
    }
  }
  if (remoteSessionId) args.push("--conversation", remoteSessionId);
  return {args, effectiveModel};
}

// stdout 的步骤错误和 stderr 的重试日志可能交错到达。以步骤错误为准，
// 迟到的同一条日志只记录重试信息，保留新步骤的增量前缀和会话内容。
export function createAgyStepRecovery(onEvent, restoreText) {
  const stepThoughtEmitted = new Map();
  const stepTextEmitted = new Map();
  // 正数为待配对的步骤错误，负数为先到的重试日志。每轮会话独立计数。
  const unpaired = new Map();
  function pair(reason, delta) {
    const balance = (unpaired.get(reason) || 0) + delta;
    if (balance) unpaired.set(reason, balance);
    else unpaired.delete(reason);
    return balance;
  }
  function rollback() {
    stepThoughtEmitted.clear();
    stepTextEmitted.clear();
    restoreText();
  }
  function onStepError(su, reason) {
    pair(reason, 1);
    rollback();
    onEvent({kind: "agy-step-error", stepIndex: su.step_index ?? null, stepType: su.step_type || "", reason});
  }
  function onInternalRetry(info, finished = false) {
    const noticeOnly = finished || pair(info.reason, -1) >= 0;
    if (!noticeOnly) rollback();
    onEvent({kind: "agy-internal-retry", info, noticeOnly});
  }
  return {stepThoughtEmitted, stepTextEmitted, onStepError, onInternalRetry};
}

/** Antigravity 自定义服务商通过官方网关环境变量配置，stream-json 支持双向长驻管道（--input-format stream-json）与单轮回退。 */
export function createAgyStreamDriverClass(deps = {}) {
  const HOME = deps.home || DEFAULT_HOME;
  const hubDelegateTokenMap = deps.hubDelegateTokenMap || new Map();
  const extSync = deps.extSync || null;
  const ensureSessionDelegateToken = deps.ensureSessionDelegateToken || (() => "");
  const ensureHubDelegateServer = deps.ensureHubDelegateServer || (async () => "");
  const DELEGATE_MCP_SCRIPT = deps.delegateMcpScript || "";
  const resolveConcreteModel = deps.resolveAgyConcreteModel || resolveAgyConcreteModel;
  const writeCustomSettings = deps.writeAgyCustomSettings || writeAgyCustomSettings;
  const readControlProfileSync = deps.readAgentControlProfileSync !== undefined ? deps.readAgentControlProfileSync : readAgentControlProfileSync;
  const readLaunchControl = deps.readLaunchControlSync || readLaunchControlSync;
  const controlFingerprint = deps.computeAgentControlFingerprint !== undefined ? deps.computeAgentControlFingerprint : computeAgentControlFingerprint;
  const stallTimeoutFn = deps.computeStallTimeoutMs !== undefined ? deps.computeStallTimeoutMs : computeStallTimeoutMs;
  const stallGuardFn = deps.createProcessStallGuard !== undefined ? deps.createProcessStallGuard : createProcessStallGuard;
  const StallErrorCtor = deps.AcpStreamStallError || AcpStreamStallError;
  const modelOptionsFn = deps.agyModelOptions || agyModelOptions;
  const toolDetailsFn = deps.agyToolDetails || agyToolDetails;
  const failureMessageFn = deps.agyFailureMessage || agyFailureMessage;
  const planStepsFn = deps.parsePlanSteps || parsePlanSteps;
  const parseRetryLineFn = deps.parseAgyInternalRetryLine || parseAgyInternalRetryLine;
  const extractStepDeltaFn = deps.extractStepUpdateDelta || extractStepUpdateDelta;
  const isSoftErrFn = deps.isSoftAgentErrorReply || isSoftAgentErrorReply;
  const isCatalogErrFn = deps.isAgyModelCatalogError || isAgyModelCatalogError;
  const missingConvFn = deps.missingNativeConversation || missingNativeConversation;
  const scheduleTimeout = deps.setTimeout || setTimeout;
  const cancelTimeout = deps.clearTimeout || clearTimeout;

  return class AgyStreamJsonDriver {
    constructor({agentId, binary, env, cwd, launchOpts, providerInfo, onEvent}) {
      this.agentId = agentId;
      this.binary = binary;
      this.env = env;
      this.cwd = cwd;
      this.launchOpts = launchOpts || {};
      this.providerInfo = providerInfo || null;
      this.onEvent = onEvent;
      this.activeProcs = new Set();
      this.settingsFiles = new Set();
      this.closed = false;
      this.cancelGeneration = 0;
      this.lastActivity = Date.now();
      this.persistent = null;
      this.persistentDisabled = this.launchOpts?.persistentStreamJson !== true;
    }

    _killPersistent() {
      const p = this.persistent;
      if (!p) return;
      this.persistent = null;
      if (p.idleTimer) clearTimeout(p.idleTimer);
      if (p.delegateToken) hubDelegateTokenMap.delete(p.delegateToken);
      this.activeProcs.delete(p.child);
      try { p.rl?.close(); } catch {}
      try { p.child?.stdin?.end(); } catch {}
      try {
        if (process.platform !== "win32" && p.child?.pid) process.kill(-p.child.pid, "SIGTERM");
        else p.child?.kill("SIGTERM");
      } catch {}
      const killChild = p.child;
      const settleTurn = p.currentTurn;
      if (killChild && killChild.exitCode === null && killChild.signalCode === null) {
        const t = setTimeout(() => {
          if (killChild.exitCode !== null || killChild.signalCode !== null) return;
          try {
            if (process.platform !== "win32" && killChild.pid) process.kill(-killChild.pid, "SIGKILL");
            else killChild.kill("SIGKILL");
          } catch {}
        }, 2500);
        t.unref?.();
      }
      if (settleTurn) {
        const st = setTimeout(() => {
          if (p.currentTurn === settleTurn) {
            p.currentTurn = null;
            settleTurn.onProcessExit(null, "SIGKILL", p.stderrTail, p.initReceived);
          }
        }, 4000);
        st.unref?.();
      }
    }

    async _promptPersistent(sessionId, text, {cwd, model, effort, mode, remoteSessionId, availableModels, additionalDirectories = [], allowDelegation, timeoutMs, generation, sessionArgs, effectiveModel, settingsFile, modelOptions, env}) {
      const targetCwd = cwd || this.cwd || path.join(HOME, "workspace");
      const extraDirs = Array.isArray(additionalDirectories) && additionalDirectories.length
        ? [...additionalDirectories].sort()
        : (Array.isArray(this.launchOpts?.additionalDirectories) ? [...this.launchOpts.additionalDirectories].sort() : []);
      const pKey = JSON.stringify([
        targetCwd,
        effectiveModel || "",
        effort || "",
        mode || "",
        Boolean(allowDelegation),
        settingsFile || "",
        Boolean(this.launchOpts?.sandbox),
        Boolean(this.launchOpts?.bypassPermissions),
        this.launchOpts?.agentName || "",
        extraDirs,
        (typeof readControlProfileSync === "function" && typeof controlFingerprint === "function")
          ? controlFingerprint(readLaunchControl(this.agentId, {home: HOME}))
          : "off",
      ]);
      const canReuse = Boolean(this.persistent
        && !this.persistent.busy
        && this.persistent.key === pKey
        && this.persistent.child?.exitCode === null
        && this.persistent.child?.stdin?.writable
        && (!remoteSessionId || !this.persistent.convId || this.persistent.convId === remoteSessionId));

      if (!canReuse) {
        this._killPersistent();
        const pArgs = ["--input-format", "stream-json", "--output-format", "stream-json",
          ...(settingsFile ? ["--settings", settingsFile] : []), ...sessionArgs, ...modelOptions.args];
        const child = spawn(this.binary, pArgs, {
          cwd: targetCwd,
          env,
          detached: process.platform === "linux",
          stdio: ["pipe", "pipe", "pipe"],
        });
        this.activeProcs.add(child);
        const rl = createInterface({input: child.stdout, crlfDelay: Infinity});
        const state = {
          child,
          rl,
          key: pKey,
          convId: remoteSessionId || null,
          busy: false,
          currentTurn: null,
          initReceived: false,
          stderrTail: "",
          stderrLineRemainder: "",
          delegateToken: env.GALIAIS_DELEGATE_TOKEN || null,
          idleTimer: null,
        };
        this.persistent = state;
        const resetIdle = () => {
          if (state.idleTimer) clearTimeout(state.idleTimer);
          state.idleTimer = setTimeout(() => {
            if (this.persistent === state && !state.busy) this._killPersistent();
          }, 15 * 60 * 1000);
          state.idleTimer.unref?.();
        };
        rl.on("line", line => {
          const turn = state.currentTurn;
          const trimmed = line.trim();
          if (!trimmed.startsWith("{")) return;
          let obj;
          try { obj = JSON.parse(trimmed); } catch { return; }
          if (obj.event === "init") {
            state.initReceived = true;
            if (obj.conversation_id) state.convId = String(obj.conversation_id);
            return;
          }
          if (!turn) return;
          turn.onJsonLine(obj);
        });
        child.stdin?.on("error", () => {});
        child.stderr.setEncoding("utf8");
        child.stderr.on("data", d => {
          const s = String(d || "");
          state.stderrTail = (state.stderrTail + s).slice(-4096);
          const turn = state.currentTurn;
          if (turn && /retrying|attempt|http_helpers|streamGenerateContent/i.test(s)) turn.touch();
          const combined = state.stderrLineRemainder + s;
          const lines = combined.split(/\r?\n/);
          state.stderrLineRemainder = lines.pop() || "";
          for (const errLine of lines) {
            const parsed = parseRetryLineFn(errLine);
            if (parsed && turn) turn.onInternalRetry(parsed);
          }
        });
        const onDie = (errOrCode, signal) => {
          if (this.persistent === state) {
            this.persistent = null;
            if (state.idleTimer) clearTimeout(state.idleTimer);
            if (state.delegateToken) hubDelegateTokenMap.delete(state.delegateToken);
          }
          this.activeProcs.delete(child);
          const turn = state.currentTurn;
          state.currentTurn = null;
          if (turn) turn.onProcessExit(errOrCode, signal, state.stderrTail, state.initReceived);
        };
        child.once("error", err => onDie(err, null));
        child.once("close", (code, signal) => onDie(code, signal));
        resetIdle();
      }

      const onEvent = this.onEvent;
      const state = this.persistent;
      if (!state || !state.child?.stdin?.writable) {
        throw new Error("PERSISTENT_FALLBACK");
      }
      if (state.idleTimer) { clearTimeout(state.idleTimer); state.idleTimer = null; }
      state.busy = true;
      const ctxWindowSize = inferModelContextWindow(effectiveModel || model, Boolean(this.providerInfo?.id));
      const stallTimeoutMs = typeof stallTimeoutFn === "function" ? stallTimeoutFn(effort) : 300_000;

      return await new Promise((resolve, reject) => {
        let fullText = "";
        let committedFullTextLen = 0;
        let convId = state.convId || remoteSessionId || null;
        let usage = null;
        let lastStepUsage = null;
        let emittedStepUsage = false;
        let cliError = "";
        let receivedStep = false;
        let settled = false;
        const seenTools = new Set();
        const activeTools = new Set();
        const {stepThoughtEmitted, stepTextEmitted, onStepError, onInternalRetry} = createAgyStepRecovery(onEvent, () => {
          fullText = fullText.slice(0, committedFullTextLen);
        });
        let timedOutError = null;
        let stalledError = null;
        let errorGraceTimer = null;

        const finish = (ok, val) => {
          if (settled) return;
          settled = true;
          if (timeoutTimer) cancelTimeout(timeoutTimer);
          if (errorGraceTimer) clearTimeout(errorGraceTimer);
          stallGuard.stop();
          state.currentTurn = null;
          state.busy = false;
          if (convId) state.convId = convId;
          if (this.persistent === state) {
            state.idleTimer = setTimeout(() => {
              if (this.persistent === state && !state.busy) this._killPersistent();
            }, 15 * 60 * 1000);
            state.idleTimer.unref?.();
          }
          if (ok) resolve(val); else reject(val);
        };

        const timeoutTimer = Number(timeoutMs) > 0 ? scheduleTimeout(() => {
          timedOutError = new Error("Antigravity 执行超时");
          this._killPersistent();
        }, Number(timeoutMs)) : null;

        const stallGuard = typeof stallGuardFn === "function" ? stallGuardFn({
          getPid: () => state.child?.pid || 0,
          stallTimeoutMs,
          hasActiveTools: () => activeTools.size > 0,
          onStall: detail => { if (!settled) { stalledError = new StallErrorCtor(stallTimeoutMs, detail); this._killPersistent(); } },
        }) : {touch() {}, stop() {}};

        state.currentTurn = {
          touch: () => { stallGuard.touch(); },
          onInternalRetry,
          onJsonLine: obj => {
            stallGuard.touch();
            if (obj.conversation_id) convId = String(obj.conversation_id);
            if (obj.event === "error" || (obj.event !== "result" && (obj.result?.is_error || obj.result?.error))) {
              const detail = obj.error || obj.result?.error || obj.result?.response || obj.message;
              cliError = typeof detail === "string" ? detail : String(detail?.message || "Antigravity 请求失败");
              if (!errorGraceTimer) {
                errorGraceTimer = setTimeout(() => {
                  if (!settled) {
                    this._killPersistent();
                    finish(false, new Error(cliError || "Antigravity 请求失败"));
                  }
                }, 2500);
                errorGraceTimer.unref?.();
              }
              return;
            }
            if (obj.event === "step_update" && obj.step_update) {
              receivedStep = true;
              const su = obj.step_update;
              if (su.usage) {
                usage = su.usage;
                lastStepUsage = su.usage;
                const stepCtx = stepContextTokensOf(su.usage, true);
                if (stepCtx > 0) {
                  emittedStepUsage = true;
                  onEvent({kind: "acp-update", update: {sessionUpdate: "usage_update", used: stepCtx, size: ctxWindowSize}});
                }
              }
              const stepKey = String(su.step_index ?? "0");
              const isThinkingStep = su.step_type === "thinking" || su.step_type === "thought";
              const isResponseStep = su.step_type === "agent_response";
              const isNonAssistantStep = su.step_type === "error_message" || su.step_type === "system_message" || su.step_type === "user_input" || su.step_type === "plan";
              const stepErrText = String(su.error_message || su.error || "").trim();
              if (su.step_type === "error_message") {
                const errBody = stepErrText || String(su.text || su.text_delta || "").trim();
                if (errBody && !cliError) cliError = errBody;
              } else if (su.state === "ERROR" && (isThinkingStep || isResponseStep) && stepErrText) {
                onStepError(su, stepErrText);
              } else {
                const rawThoughtDelta = su.thinking_delta ?? su.thought_delta ?? su.reasoning_delta ?? (isThinkingStep ? su.text_delta : null);
                const rawThoughtFull = isThinkingStep ? (su.thinking ?? su.thought ?? su.text ?? null) : (su.thinking ?? su.thought ?? null);
                const thoughtChunk = extractStepDeltaFn(
                  stepThoughtEmitted, stepKey,
                  rawThoughtDelta != null ? String(rawThoughtDelta) : null,
                  rawThoughtFull != null ? String(rawThoughtFull) : null,
                );
                if (thoughtChunk) onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_chunk", content: {type: "text", text: thoughtChunk}}});
                if (!isThinkingStep && !isNonAssistantStep) {
                  const textDelta = extractStepDeltaFn(
                    stepTextEmitted, stepKey,
                    su.text_delta != null ? String(su.text_delta) : null,
                    isResponseStep && su.text != null ? String(su.text) : null,
                  );
                  if (textDelta) {
                    fullText += textDelta;
                    onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_chunk", content: {type: "text", text: textDelta}}});
                  }
                }
                if (su.state === "DONE" || su.state === "ERROR") {
                  stepThoughtEmitted.delete(stepKey);
                  stepTextEmitted.delete(stepKey);
                  if (isThinkingStep) onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_complete"}});
                  else if (isResponseStep) {
                    if (su.state === "DONE") committedFullTextLen = fullText.length;
                    onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_complete"}});
                    onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_complete"}});
                  }
                }
              }
              const planEntries = Array.isArray(su.steps) ? su.steps : Array.isArray(su.todos) ? su.todos : Array.isArray(su.plan) ? su.plan : null;
              const planMarkdown = typeof su.plan_markdown === "string" ? su.plan_markdown
                : (su.step_type === "plan" && typeof (su.text || su.content) === "string" ? (su.text || su.content) : null);
              if (planEntries || planMarkdown) {
                onEvent({
                  kind: "acp-update",
                  update: {
                    sessionUpdate: "plan",
                    ...(planEntries ? {entries: planStepsFn(planEntries)} : {}),
                    ...(planMarkdown ? {markdown: planMarkdown} : {}),
                    ...(su.explanation ? {explanation: String(su.explanation)} : {}),
                  },
                });
              }
              const toolDetails = su.step_type ? toolDetailsFn(su) : null;
              if (toolDetails) {
                committedFullTextLen = fullText.length;
                const tid = `agy-step-${su.step_index ?? 0}`;
                const kind = seenTools.has(tid) ? "tool_call_update" : "tool_call";
                seenTools.add(tid);
                if (toolDetails.status === "in_progress") activeTools.add(tid);
                else activeTools.delete(tid);
                onEvent({kind: "acp-update", update: {sessionUpdate: kind, toolCallId: tid, ...toolDetails}});
              }
            } else if (obj.event === "result" && obj.result) {
              const resultStatus = String(obj.result.status || "").toUpperCase();
              const resultError = obj.result.error?.message || obj.result.error || obj.result.message || null;
              if (obj.result.conversation_id) convId = String(obj.result.conversation_id);
              if (obj.result.usage) usage = obj.result.usage;
              if (resultStatus === "SUCCESS" && !cliError && !fullText && typeof obj.result.response === "string") {
                fullText = obj.result.response;
                if (!isSoftErrFn(fullText)) {
                  onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_chunk", content: {type: "text", text: fullText}}});
                }
              }
              onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_complete"}});
              onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_complete"}});
              if (!emittedStepUsage) {
                const ctxUsed = stepContextTokensOf(lastStepUsage || usage, true);
                if (ctxUsed > 0) onEvent({kind: "acp-update", update: {sessionUpdate: "usage_update", used: ctxUsed, size: ctxWindowSize}});
              }
              const ctxUsed = stepContextTokensOf(lastStepUsage || usage, true);
              const contextUsage = ctxUsed > 0 ? {used: ctxUsed, size: ctxWindowSize} : null;
              if (resultStatus === "SUCCESS" && !cliError) {
                finish(true, {text: fullText, stopReason: "end_turn", remoteSessionId: convId, usage, contextUsage, persistentReused: canReuse});
              } else {
                const detail = cliError || (resultError ? String(resultError) : `Antigravity 未返回成功结果 · ${resultStatus || "ERROR"}`);
                const err = new Error(detail.length > 2000 ? detail.slice(0, 2000) : detail);
                err.promptStarted = receivedStep;
                if (convId) err.remoteSessionId = convId;
                if (remoteSessionId && !receivedStep && !fullText && missingConvFn(detail) && !isCatalogErrFn(detail)) {
                  err.code = "AGY_CONVERSATION_NOT_FOUND";
                }
                finish(false, err);
              }
            }
          },
          onProcessExit: (codeOrErr, signal, stderrTail, initReceived) => {
            const explicitCancel = this.closed || generation !== this.cancelGeneration || state.child?.galiaisCancelled;
            if (!explicitCancel && timedOutError) { timedOutError.promptStarted = receivedStep; if (convId) timedOutError.remoteSessionId = convId; finish(false, timedOutError); return; }
            if (!explicitCancel && stalledError) { stalledError.promptStarted = receivedStep; if (convId) stalledError.remoteSessionId = convId; finish(false, stalledError); return; }
            if (explicitCancel || signal === "SIGTERM" || signal === "SIGINT") {
              const ctxUsed = stepContextTokensOf(lastStepUsage || usage, true);
              finish(true, {text: fullText, stopReason: "cancelled", remoteSessionId: convId, usage, contextUsage: ctxUsed > 0 ? {used: ctxUsed, size: ctxWindowSize} : null});
              return;
            }
            if (!initReceived && !receivedStep && /unknown.*input-format|flag provided but not defined/i.test(stderrTail || "")) {
              this.persistentDisabled = true;
              const fb = new Error("PERSISTENT_FALLBACK");
              fb.code = "PERSISTENT_FALLBACK";
              finish(false, fb);
              return;
            }
            const detail = codeOrErr instanceof Error ? codeOrErr.message : failureMessageFn(null, stderrTail, codeOrErr ?? signal);
            const err = new Error(detail.slice(-400) || "Antigravity 双向管道意外退出");
            err.promptStarted = receivedStep;
            if (convId) err.remoteSessionId = convId;
            finish(false, err);
          },
        };

        try {
          state.child.stdin.write(JSON.stringify({event: "user", message: {role: "user", content: text}}) + "\n");
        } catch {
          this._killPersistent();
          const fb = new Error("PERSISTENT_FALLBACK");
          fb.code = "PERSISTENT_FALLBACK";
          finish(false, fb);
        }
      });
    }

    async prompt(sessionId, text, {cwd, model, effort, mode, remoteSessionId, availableModels, additionalDirectories = [], allowDelegation = false, timeoutMs = 0} = {}) {
      const onEvent = this.onEvent;
      const generation = this.cancelGeneration;
      this.lastActivity = Date.now();
      const ctrl = typeof readControlProfileSync === "function"
        ? readLaunchControl(this.agentId, {home: HOME})
        : {enabled: false};
      const {args: sessionArgs, effectiveModel} = agyConversationArgs(
        {model, effort, mode, remoteSessionId, availableModels, additionalDirectories, launchOpts: this.launchOpts, agentId: this.agentId},
        this.providerInfo,
        {home: HOME, resolveConcreteModel},
      );
      const settingsFile = this.providerInfo?.id ? await writeCustomSettings(this.providerInfo, effectiveModel, sessionId, this.env?.HOME || HOME) : null;
      if (settingsFile) this.settingsFiles.add(settingsFile);
      const modelOptions = modelOptionsFn(this.env, effort, Boolean(this.providerInfo?.id));
      const env = modelOptions.env;
      delete env.GALIAIS_DELEGATE_TOKEN;
      delete env.GALIAIS_DELEGATE_SOCKET;
      delete env.GALIAIS_DELEGATE_DISABLED;
      const delegationBlocked = Boolean(ctrl.enabled && (ctrl.tools?.disableDynamicDelegationTools || ctrl.tools?.mode === "none"));
      if (allowDelegation && !delegationBlocked) {
        const builtinMode = extSync?.readBuiltinMcpMode ? await extSync.readBuiltinMcpMode().catch(() => "native") : "native";
        const tok = ensureSessionDelegateToken(this.agentId, sessionId, cwd);
        env.GALIAIS_DELEGATE_TOKEN = tok;
        if (builtinMode === "compat") {
          if (extSync?.ensureAgyDelegateServer) await extSync.ensureAgyDelegateServer(process.execPath, DELEGATE_MCP_SCRIPT);
          env.GALIAIS_DELEGATE_SOCKET = await ensureHubDelegateServer();
        }
      } else {
        env.GALIAIS_DELEGATE_DISABLED = "1";
      }
      if (this.closed || generation !== this.cancelGeneration) {
        return {text: "", stopReason: "cancelled", remoteSessionId: remoteSessionId || null};
      }
      if (!this.persistentDisabled && !AGY_CLI_ONLY_SLASH_RE.test(String(text || "").trim())) {
        try {
          return await this._promptPersistent(sessionId, text, {
            cwd, model, effort, mode, remoteSessionId, availableModels, additionalDirectories, allowDelegation, timeoutMs,
            generation, sessionArgs, effectiveModel, settingsFile, modelOptions, env,
          });
        } catch (err) {
          if (err?.code !== "PERSISTENT_FALLBACK" && err?.message !== "PERSISTENT_FALLBACK") {
            throw err;
          }
        }
      }
      const args = ["--output-format", "stream-json", ...(settingsFile ? ["--settings", settingsFile] : []),
        ...sessionArgs, ...modelOptions.args, "-p", text];
      return await new Promise((resolve, reject) => {
        const child = spawn(this.binary, args, {
          cwd: cwd || this.cwd || path.join(HOME, "workspace"),
          env,
          detached: process.platform === "linux",
          stdio: ["ignore", "pipe", "pipe"],
        });
        this.activeProcs.add(child);
        let fullText = "";
        let committedFullTextLen = 0;
        let resultStatus = null;
        let resultError = null;
        let convId = remoteSessionId || null;
        let usage = null;
        let lastStepUsage = null;
        let emittedStepUsage = false;
        const ctxWindowSize = inferModelContextWindow(effectiveModel || model, Boolean(this.providerInfo?.id));
        let stderrTail = "";
        let cliError = "";
        let receivedStep = false;
        let settled = false;
        const seenTools = new Set();
        const activeTools = new Set();
        const {stepThoughtEmitted, stepTextEmitted, onStepError, onInternalRetry} = createAgyStepRecovery(onEvent, () => {
          fullText = fullText.slice(0, committedFullTextLen);
        });
        let stderrLineRemainder = "";
        let stalledError = null;
        let timedOutError = null;
        let killEscalationTimer = null;
        let killSettleTimer = null;
        const stallTimeoutMs = typeof stallTimeoutFn === "function" ? stallTimeoutFn(effort) : 300_000;
        const sendChildSignal = sig => { try { if (process.platform !== "win32" && child.pid) process.kill(-child.pid, sig); else child.kill(sig); } catch {} };
        const killChild = () => {
          sendChildSignal("SIGTERM");
          if (!killEscalationTimer) { killEscalationTimer = setTimeout(() => { killEscalationTimer = null; sendChildSignal("SIGKILL"); }, 2500); killEscalationTimer.unref?.(); }
          if (!killSettleTimer) { killSettleTimer = setTimeout(() => { killSettleTimer = null; rlClosed = true; procClosed = true; maybeFinish(); }, 4000); killSettleTimer.unref?.(); }
        };
        child._galiaisKill = killChild;
        const timeoutTimer = Number(timeoutMs) > 0 ? scheduleTimeout(() => {
          timedOutError = new Error("Antigravity 执行超时");
          killChild();
        }, Number(timeoutMs)) : null;
        const stallGuard = typeof stallGuardFn === "function" ? stallGuardFn({
          getPid: () => child.pid || 0,
          stallTimeoutMs,
          hasActiveTools: () => activeTools.size > 0,
          onStall: detail => { if (!settled) { stalledError = new StallErrorCtor(stallTimeoutMs, detail); killChild(); } },
        }) : {touch() {}, stop() {}};
        const rl = createInterface({input: child.stdout, crlfDelay: Infinity});
        rl.on("line", line => {
          stallGuard.touch();
          const trimmed = line.trim();
          if (!trimmed.startsWith("{")) return;
          let obj;
          try { obj = JSON.parse(trimmed); } catch { return; }
          if (obj.conversation_id) convId = String(obj.conversation_id);
          if (obj.event === "error" || obj.result?.is_error || obj.result?.error) {
            const detail = obj.error || obj.result?.error || obj.result?.response || obj.message;
            cliError = typeof detail === "string" ? detail : String(detail?.message || "Antigravity 请求失败");
            return;
          }
          if (obj.event === "step_update" && obj.step_update) {
            receivedStep = true;
            const su = obj.step_update;
            if (su.usage) {
              usage = su.usage;
              lastStepUsage = su.usage;
              const stepCtx = stepContextTokensOf(su.usage, true);
              if (stepCtx > 0) {
                emittedStepUsage = true;
                onEvent({kind: "acp-update", update: {sessionUpdate: "usage_update", used: stepCtx, size: ctxWindowSize}});
              }
            }
            const stepKey = String(su.step_index ?? "0");
            const isThinkingStep = su.step_type === "thinking" || su.step_type === "thought";
            const isResponseStep = su.step_type === "agent_response";
            const isNonAssistantStep = su.step_type === "error_message" || su.step_type === "system_message" || su.step_type === "user_input" || su.step_type === "plan";
            const stepErrText = String(su.error_message || su.error || "").trim();
            if (su.step_type === "error_message") {
              const errBody = stepErrText || String(su.text || su.text_delta || "").trim();
              if (errBody && !cliError) cliError = errBody;
            } else if (su.state === "ERROR" && (isThinkingStep || isResponseStep) && stepErrText) {
              onStepError(su, stepErrText);
            } else {
              const rawThoughtDelta = su.thinking_delta ?? su.thought_delta ?? su.reasoning_delta ?? (isThinkingStep ? su.text_delta : null);
              const rawThoughtFull = isThinkingStep
                ? (su.thinking ?? su.thought ?? su.text ?? null)
                : (su.thinking ?? su.thought ?? null);
              const thoughtChunk = extractStepDeltaFn(
                stepThoughtEmitted,
                stepKey,
                rawThoughtDelta != null ? String(rawThoughtDelta) : null,
                rawThoughtFull != null ? String(rawThoughtFull) : null,
              );
              if (thoughtChunk) {
                onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_chunk", content: {type: "text", text: thoughtChunk}}});
              }
              if (!isThinkingStep && !isNonAssistantStep) {
                const textDelta = extractStepDeltaFn(
                  stepTextEmitted,
                  stepKey,
                  su.text_delta != null ? String(su.text_delta) : null,
                  isResponseStep && su.text != null ? String(su.text) : null,
                );
                if (textDelta) {
                  fullText += textDelta;
                  onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_chunk", content: {type: "text", text: textDelta}}});
                }
              }
              if (su.state === "DONE" || su.state === "ERROR") {
                stepThoughtEmitted.delete(stepKey);
                stepTextEmitted.delete(stepKey);
                if (isThinkingStep) {
                  onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_complete"}});
                } else if (isResponseStep) {
                  if (su.state === "DONE") committedFullTextLen = fullText.length;
                  // Some models emit their reasoning inside the response step.
                  onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_complete"}});
                  onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_complete"}});
                }
              }
            }
            const planEntries = Array.isArray(su.steps) ? su.steps
              : Array.isArray(su.todos) ? su.todos
              : Array.isArray(su.plan) ? su.plan
              : null;
            const planMarkdown = typeof su.plan_markdown === "string" ? su.plan_markdown
              : (su.step_type === "plan" && typeof (su.text || su.content) === "string" ? (su.text || su.content) : null);
            if (planEntries || planMarkdown) {
              onEvent({
                kind: "acp-update",
                update: {
                  sessionUpdate: "plan",
                  ...(planEntries ? {entries: planStepsFn(planEntries)} : {}),
                  ...(planMarkdown ? {markdown: planMarkdown} : {}),
                  ...(su.explanation ? {explanation: String(su.explanation)} : {}),
                },
              });
            }
            const toolDetails = su.step_type ? toolDetailsFn(su) : null;
            if (toolDetails) {
              committedFullTextLen = fullText.length;
              const st = toolDetails.status;
              const tid = `agy-step-${su.step_index ?? 0}`;
              const kind = seenTools.has(tid) ? "tool_call_update" : "tool_call";
              seenTools.add(tid);
              if (st === "in_progress") activeTools.add(tid);
              else activeTools.delete(tid);
              onEvent({
                kind: "acp-update",
                update: {
                  sessionUpdate: kind,
                  toolCallId: tid,
                  ...toolDetails,
                },
              });
            }
          } else if (obj.event === "result" && obj.result) {
            resultStatus = String(obj.result.status || "").toUpperCase();
            resultError = obj.result.error?.message || obj.result.error || obj.result.message || null;
            if (obj.result.conversation_id) convId = String(obj.result.conversation_id);
            if (obj.result.usage) usage = obj.result.usage;
            if (resultStatus === "SUCCESS" && !cliError && !fullText && typeof obj.result.response === "string") {
              fullText = obj.result.response;
              if (!isSoftErrFn(fullText)) {
                onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_chunk", content: {type: "text", text: fullText}}});
              }
            }
            onEvent({kind: "acp-update", update: {sessionUpdate: "agent_thought_complete"}});
            onEvent({kind: "acp-update", update: {sessionUpdate: "agent_message_complete"}});
            // 若本轮 step_update 尚未上报过 usage_update，再用 result 兜底上报，避免重复发射一条虚增的 llmSteps 记录
            if (!emittedStepUsage) {
              const ctxUsed = stepContextTokensOf(lastStepUsage || usage, true);
              if (ctxUsed > 0) {
                onEvent({kind: "acp-update", update: {sessionUpdate: "usage_update", used: ctxUsed, size: ctxWindowSize}});
              }
            }
          }
        });
        child.stdin?.on("error", () => {});
        child.stderr.setEncoding("utf8");
        child.stderr.on("data", d => {
          const s = String(d || "");
          if (/retrying|attempt|http_helpers|streamGenerateContent/i.test(s)) stallGuard.touch();
          stderrTail = (stderrTail + s).slice(-4096);
          const combined = stderrLineRemainder + s;
          const lines = combined.split(/\r?\n/);
          stderrLineRemainder = lines.pop() || "";
          for (const errLine of lines) {
            const parsed = parseRetryLineFn(errLine);
            if (parsed) onInternalRetry(parsed, resultStatus !== null);
          }
        });
        child.once("error", err => {
          if (settled) return;
          settled = true;
          if (timeoutTimer) cancelTimeout(timeoutTimer);
          if (killEscalationTimer) clearTimeout(killEscalationTimer);
          if (killSettleTimer) clearTimeout(killSettleTimer);
          stallGuard.stop();
          this.activeProcs.delete(child);
          reject(err);
        });
        // 等待 stdout/readline 与子进程完全关闭（close 而非 exit），防止尾部 result/usage 行被截断
        let rlClosed = false;
        let procClosed = false;
        let exitCode = null, exitSignal = null;
        const maybeFinish = () => {
          if (settled || !rlClosed || !procClosed) return;
          settled = true;
          if (timeoutTimer) cancelTimeout(timeoutTimer);
          if (killEscalationTimer) clearTimeout(killEscalationTimer);
          if (killSettleTimer) clearTimeout(killSettleTimer);
          stallGuard.stop();
          this.activeProcs.delete(child);
          if (timedOutError) {
            timedOutError.promptStarted = receivedStep;
            if (convId) timedOutError.remoteSessionId = convId;
            reject(timedOutError);
            return;
          }
          if (stalledError) {
            stalledError.promptStarted = receivedStep;
            if (convId) stalledError.remoteSessionId = convId;
            reject(stalledError);
            return;
          }
          const ctxUsed = stepContextTokensOf(lastStepUsage || usage, true);
          const contextUsage = ctxUsed > 0 ? {used: ctxUsed, size: ctxWindowSize} : null;
          if (child.galiaisCancelled || exitSignal === "SIGTERM" || exitSignal === "SIGINT") {
            resolve({text: fullText, stopReason: "cancelled", remoteSessionId: convId, usage, contextUsage});
          } else if (exitCode === 0 && !cliError && resultStatus === "SUCCESS") {
            resolve({text: fullText, stopReason: "end_turn", remoteSessionId: convId, usage, contextUsage});
          } else {
            const detail = cliError || (exitCode === 0
              ? (resultError ? String(resultError) : `Antigravity 未返回成功结果 · ${resultStatus || "输出提前结束"}`)
              : failureMessageFn(resultError, stderrTail, exitCode ?? exitSignal));
            const normalizedDetail = detail.length > 2000 ? detail.slice(0, 2000) : detail;
            const error = new Error(normalizedDetail || `Antigravity Stream-JSON 退出 · ${exitCode ?? exitSignal}`);
            error.promptStarted = receivedStep;
            if (convId) error.remoteSessionId = convId;
            if (remoteSessionId && !receivedStep && !fullText && missingConvFn(detail) && !isCatalogErrFn(detail)) {
              error.code = "AGY_CONVERSATION_NOT_FOUND";
            }
            reject(error);
          }
        };
        rl.once("close", () => { rlClosed = true; maybeFinish(); });
        child.once("close", (code, signal) => { exitCode = code; exitSignal = signal; procClosed = true; maybeFinish(); });
      });
    }

    async cancel() {
      this.cancelGeneration++;
      if (this.persistent?.child) this.persistent.child.galiaisCancelled = true;
      this._killPersistent();
      for (const child of this.activeProcs) {
        child.galiaisCancelled = true;
        if (typeof child._galiaisKill === "function") child._galiaisKill();
        else { try { if (process.platform !== "win32" && child.pid) process.kill(-child.pid, "SIGTERM"); else child.kill("SIGTERM"); } catch {} }
      }
    }

    close() {
      this.closed = true;
      void this.cancel();
      for (const f of this.settingsFiles) {
        fs.rm(f, {force: true}).catch(() => {});
      }
      this.settingsFiles.clear();
    }
  };
}
