/**
 * PurrCat 统一扩展能力桥接层（Wave 2 中央分发模块）：
 * 聚合 IRQ 中断、事件溯源 Session Work Ledger、持久化记忆/经验库、离线 Dreaming、
 * Crystallize 技能审核队列、哈希链安全审计（SEL）与自适应背压状态，
 * 使 `agent-hub.mjs` 与 `plugin-kernel.mjs` 保持精简、零膨胀且与所有底层模块单向解耦。
 */
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {
  pollIrq,
  getIrqStatus,
  listIrqStates,
  resetIrqState,
} from "./irq-controller.mjs";
import {SpawnGate} from "./mcp-spawn-gate.mjs";
import {McpBackendPool, startMcpPoolServer} from "./mcp-pool-gateway.mjs";
import {
  recordLedgerUpdate,
  readLedgerState,
  excludeLedgerUnits,
  renderLedgerSnapshot,
  fitLedgerRead,
  verifyLedgerToken,
} from "./session-ledger.mjs";
import {MemoryStore} from "./memory-store.mjs";
import {gateLessonWrite, gateConsolidationFacts} from "./memory-origin-gate.mjs";
import {
  runMemoryDream,
  listDreamProposals,
  approveDreamProposal,
  dismissDreamProposal,
} from "./memory-dream.mjs";
import {
  defaultSkillsDir,
  stageCandidateSkill,
  listPendingSkills,
  getPendingSkill,
  approvePendingSkill,
  dismissPendingSkill,
  listSkillVersions,
  rollbackSkillVersion,
} from "./skill-crystallize.mjs";
import {SecurityEventLog} from "./security-event-log.mjs";
import {classifyPathDisposition, assertPathAccess} from "./security-policy.mjs";
import {AdaptiveSampler} from "./adaptive-policy.mjs";
import {createProcessStallGuard} from "./liveness-oracle.mjs";
import {evaluatePreToolUse, buildPermissionDenyDecision, PreToolAction} from "./pre-tool-gate.mjs";

export {createProcessStallGuard, buildPermissionDenyDecision, PreToolAction};

export function evaluateHubPreToolUse(req = {}, ctx = {}) {
  const home = resolveHome(ctx.homeDir);
  return evaluatePreToolUse(req, {
    ...ctx,
    homeDir: home,
    sel: ctx.sel || getSharedSecurityEventLog(home),
  });
}

const storeByHome = new Map();
const selByHome = new Map();
const mcpPoolByHome = new Map();
const mcpPoolStartingByHome = new Map();
const compactedLedgerSlots = new Set();
const hydratedLedgerSlots = new Set();
const hydratedLessonSlots = new Set();
const idleDreamTimers = new Map();

function resolveHome(homeDir) {
  return homeDir || process.env.HOME || os.homedir();
}

export function stampTurnOrigin(params = {}, record = null) {
  const isBot = Boolean(record?.botSession || params?.botSession);
  const isSubagent = Boolean(record?.isSubagent || params?.isSubagent || params?.delegateToken);
  const synthetic = Boolean(params?.synthetic || params?.human === false);
  if (!isBot && !isSubagent && !synthetic) {
    return {human: true};
  }
  return {
    human: false,
    ...(isBot ? {botSession: true} : {}),
    ...(isSubagent ? {delegate: true} : {}),
  };
}

export function markSessionCompacted(slotKey) {
  const key = String(slotKey || "").trim();
  if (!key) return;
  compactedLedgerSlots.add(key);
  hydratedLedgerSlots.delete(key);
}

export function resetPromptInjectionState(slotKey = "") {
  if (slotKey) {
    compactedLedgerSlots.delete(slotKey);
    hydratedLedgerSlots.delete(slotKey);
    hydratedLessonSlots.delete(slotKey);
    return;
  }
  compactedLedgerSlots.clear();
  hydratedLedgerSlots.clear();
  hydratedLessonSlots.clear();
}

export async function prepareSessionPromptInjection({
  homeDir,
  slotKey = "",
  liveUnitId = "",
  text = "",
  query = "",
  cwd = "",
  isBotSession = false,
  isSubagent = false,
  consumedContextBridge = false,
  skipStandingRules = false,
  deferCommit = false,
  rulesBudgetChars = 2400,
  findingsBudgetChars = 1200,
} = {}) {
  const rawText = String(text ?? "");
  const rawQuery = String(query || rawText);
  const trimmedQuery = rawQuery.trim();
  const noopCommit = () => {};
  if (
    process.env.GALIAIS_DISABLE_MEMORY_INJECT === "1" ||
    isBotSession ||
    isSubagent ||
    !trimmedQuery ||
    trimmedQuery.startsWith("/compact")
  ) {
    return {text: rawText, injectedLedger: false, injectedLessonIds: [], commit: noopCommit};
  }
  const home = resolveHome(homeDir);
  const key = String(slotKey || "").trim();
  const parts = [];
  let injectedLedger = false;
  let injectedLessonIds = [];
  let markLedgerHydrated = false;
  let markLessonHydrated = false;

  const needLedger = Boolean(key) && (
    Boolean(consumedContextBridge) ||
    compactedLedgerSlots.has(key) ||
    !hydratedLedgerSlots.has(key)
  );
  if (needLedger) {
    try {
      const ledgerBase = path.join(home, ".galiais", "session-ledger");
      if (fs.existsSync(ledgerBase)) {
        const state = await readLedgerState({
          baseDir: ledgerBase,
          slotKey: key,
          liveUnitId: liveUnitId || undefined,
        });
        const snap = renderLedgerSnapshot(state);
        if (snap) {
          parts.push(snap);
          injectedLedger = true;
        }
      }
      markLedgerHydrated = true;
    } catch {}
  }

  try {
    const dbPath = path.join(home, ".galiais", "memory", "memory.db");
    if (fs.existsSync(dbPath)) {
      const store = getSharedMemoryStore(home);
      const isFirstLessonInject = !key || !hydratedLessonSlots.has(key);
      const effRulesBudget = (isFirstLessonInject && !skipStandingRules) ? rulesBudgetChars : 0;
      const rendered = store.renderLessonTiers({
        query: trimmedQuery,
        projectDir: String(cwd || ""),
        rulesBudgetChars: effRulesBudget,
        findingsBudgetChars,
      });
      if (isFirstLessonInject && effRulesBudget > 0 && rendered?.combinedText) {
        parts.push(rendered.combinedText);
        injectedLessonIds = rendered.injectedIds || [];
      } else if (rendered?.findingsText && (rendered.injectedFindings?.length || 0) > 0) {
        parts.push(`## Relevant Lessons\n${rendered.findingsText}`);
        injectedLessonIds = rendered.injectedFindings.map(l => l.id);
      }
      if (key) markLessonHydrated = true;
    }
  } catch {}

  const commit = () => {
    if (markLedgerHydrated && key) {
      hydratedLedgerSlots.add(key);
      compactedLedgerSlots.delete(key);
    }
    if (markLessonHydrated && key) {
      hydratedLessonSlots.add(key);
    }
  };
  if (!deferCommit) commit();

  if (!parts.length) {
    return {text: rawText, injectedLedger: false, injectedLessonIds: [], commit};
  }
  return {
    text: `${parts.join("\n\n")}\n\n${rawText}`,
    injectedLedger,
    injectedLessonIds,
    commit,
  };
}

export function getStandingLessonsInstructionItems(homeDir) {
  try {
    const home = resolveHome(homeDir);
    const dbPath = path.join(home, ".galiais", "memory", "memory.db");
    if (!fs.existsSync(dbPath)) return [];
    const store = getSharedMemoryStore(home);
    const standing = store.listLessons().filter(l => l.applies === "always" && (!l.scope || l.scope === "global"));
    if (!standing.length) return [];
    const lines = standing.slice(0, 40).map(l => {
      const neg = l.negative ? ` (DO NOT: ${l.negative})` : "";
      return `- ${l.rule}${neg}`;
    });
    return [{
      id: "__galiais_standing_lessons__",
      title: "长期经验与偏好（PurrCat Memory）",
      content: lines.join("\n"),
      enabled: true,
      targets: ["all"],
      scope: "global",
      priority: 999,
    }];
  } catch {
    return [];
  }
}

export function scheduleIdleMemoryDream({
  homeDir,
  isPersonTurnRunning = () => false,
  getNewSessionsCount = () => 0,
  onDreamCompleted = null,
  delayMs = 30_000,
  force = false,
} = {}) {
  const home = resolveHome(homeDir);
  const prev = idleDreamTimers.get(home);
  if (prev) clearTimeout(prev);
  const timer = setTimeout(() => {
    idleDreamTimers.delete(home);
    try {
      if (isPersonTurnRunning()) return;
      const dbPath = path.join(home, ".galiais", "memory", "memory.db");
      if (!fs.existsSync(dbPath)) return;
      const store = getSharedMemoryStore(home);
      const newSessionsCount = typeof getNewSessionsCount === "function" ? Number(getNewSessionsCount()) || 0 : Number(getNewSessionsCount) || 0;
      const res = runMemoryDream(store, {force, isPersonTurnRunning, newSessionsCount});
      if (res?.ok && !res.skipped) {
        try { onDreamCompleted?.(res); } catch {}
      }
    } catch {}
  }, Math.max(10, Number(delayMs) || 30_000));
  timer.unref?.();
  idleDreamTimers.set(home, timer);
  return timer;
}

export async function ensureMcpPoolGatewayDaemon({homeDir, socketPath} = {}) {
  const home = resolveHome(homeDir);
  const existing = mcpPoolByHome.get(home);
  if (existing && !existing.closed) return existing;
  const inflight = mcpPoolStartingByHome.get(home);
  if (inflight) return await inflight;
  const startPromise = (async () => {
    const muxDir = path.join(home, ".galiais", "mux");
    fs.mkdirSync(muxDir, {recursive: true, mode: 0o700});
    const sock = socketPath || path.join(muxDir, "mcp-pool.sock");
    const spawnGate = new SpawnGate({capacity: 4, floor: 1, ceiling: 8});
    const pool = new McpBackendPool({
      maxBackends: 16,
      idleTimeoutMs: 300_000,
      spawnGate,
      spillOptions: {spillDir: path.join(home, ".galiais", "mcp-spill")},
    });
    const server = await startMcpPoolServer({socketPath: sock, pool, spawnGate});
    const handle = {
      socketPath: sock,
      pool,
      spawnGate,
      server,
      closed: false,
      async close() {
        if (this.closed) return;
        this.closed = true;
        try { await server.close(); } catch {}
        try { await pool.close(); } catch {}
        try { spawnGate.close(); } catch {}
        if (mcpPoolByHome.get(home) === this) mcpPoolByHome.delete(home);
        if (process.env.GALIAIS_MCP_POOL_SOCK === this.socketPath) delete process.env.GALIAIS_MCP_POOL_SOCK;
      },
    };
    mcpPoolByHome.set(home, handle);
    if (!process.env.GALIAIS_MCP_POOL_SOCK) process.env.GALIAIS_MCP_POOL_SOCK = sock;
    return handle;
  })();
  mcpPoolStartingByHome.set(home, startPromise);
  try {
    return await startPromise;
  } finally {
    if (mcpPoolStartingByHome.get(home) === startPromise) mcpPoolStartingByHome.delete(home);
  }
}

export function getMcpPoolStats(homeDir) {
  const home = resolveHome(homeDir);
  const handle = mcpPoolByHome.get(home);
  if (!handle || handle.closed) {
    return {running: false, socketPath: process.env.GALIAIS_MCP_POOL_SOCK || null, pool: null, spawnGate: null};
  }
  return {
    running: true,
    socketPath: handle.socketPath,
    pool: handle.pool.stats(),
    spawnGate: handle.spawnGate.snapshot(),
  };
}

export function getSharedMemoryStore(homeDir) {
  const home = resolveHome(homeDir);
  let store = storeByHome.get(home);
  if (!store) {
    store = new MemoryStore({baseDir: path.join(home, ".galiais", "memory")});
    storeByHome.set(home, store);
  }
  return store;
}

export function getSharedSecurityEventLog(homeDir) {
  const home = resolveHome(homeDir);
  let sel = selByHome.get(home);
  if (!sel) {
    sel = new SecurityEventLog({
      logDir: path.join(home, ".galiais", "security"),
      trustDir: path.join(home, ".galiais", "trust"),
    });
    selByHome.set(home, sel);
  }
  return sel;
}

export function closeSharedHubExtensions(homeDir) {
  if (homeDir) {
    const home = resolveHome(homeDir);
    const t = idleDreamTimers.get(home);
    if (t) { clearTimeout(t); idleDreamTimers.delete(home); }
    const pool = mcpPoolByHome.get(home);
    if (pool) { void pool.close().catch(() => {}); mcpPoolByHome.delete(home); }
    const store = storeByHome.get(home);
    if (store) {
      try { store.close(); } catch {}
      storeByHome.delete(home);
    }
    selByHome.delete(home);
    return;
  }
  for (const t of idleDreamTimers.values()) clearTimeout(t);
  idleDreamTimers.clear();
  for (const pool of mcpPoolByHome.values()) void pool.close().catch(() => {});
  mcpPoolByHome.clear();
  for (const store of storeByHome.values()) {
    try { store.close(); } catch {}
  }
  storeByHome.clear();
  selByHome.clear();
}

export async function emitPluginSecurityEvent({
  homeDir,
  eventType = "plugin_event",
  pluginId = "",
  outcome = "allow",
  operation = "",
  error = "",
  metadata = {},
} = {}) {
  try {
    const sel = getSharedSecurityEventLog(homeDir);
    return await sel.append({
      event_type: String(eventType || "plugin_event"),
      caller_identity: pluginId ? `plugin:${pluginId}` : "plugin-kernel",
      agent: "plugin-kernel",
      source: "plugin-kernel",
      operation: String(operation || eventType || "plugin_event"),
      tool_kind: "plugin",
      outcome: String(outcome || "allow"),
      resources: pluginId ? [String(pluginId)] : [],
      error: error ? String(error) : "",
      metadata: metadata && typeof metadata === "object" ? metadata : {},
    });
  } catch {
    return null;
  }
}

export function createHubAdaptiveController({onPressureUpdate, getGateSnapshot, intervalMs = 5000} = {}) {
  const mode = String(process.env.GALIAIS_ADAPTIVE_MODE || "adaptive").trim().toLowerCase() === "fixed"
    ? "fixed"
    : "adaptive";
  const sampler = new AdaptiveSampler({
    intervalMs,
    mode,
    getGateSnapshot: typeof getGateSnapshot === "function" ? getGateSnapshot : null,
    onDecision: (decision, sample) => {
      if (typeof onPressureUpdate === "function") {
        onPressureUpdate({
          mode: decision.mode,
          execCap: decision.execCap,
          gateCap: decision.gateCap,
          gatePaused: decision.gatePaused === true,
          execSignals: decision.report?.execSignals || [],
          gateSignals: decision.report?.gateSignals || [],
          throttledProviders: decision.report?.throttledProviders || [],
          reason: decision.reason || null,
          memAvailableMb: sample?.memAvailableMb ?? null,
          eventLoopLagMs: sample?.eventLoopLagMs ?? null,
          ts: Date.now(),
        });
      }
    },
  });
  return sampler;
}

export async function buildPromptMemoryAndLedgerPrefix({
  homeDir,
  slotKey = "",
  liveUnitId = "",
  query = "",
  projectDir = "",
  includeLedger = false,
  includeLessons = true,
  rulesBudgetChars = 2400,
  findingsBudgetChars = 1200,
} = {}) {
  const parts = [];
  const home = resolveHome(homeDir);
  if (includeLedger && slotKey) {
    try {
      const state = await readLedgerState({
        baseDir: path.join(home, ".galiais", "session-ledger"),
        slotKey,
        liveUnitId: liveUnitId || undefined,
      });
      const snap = renderLedgerSnapshot(state);
      if (snap) parts.push(snap);
    } catch {}
  }
  if (includeLessons) {
    try {
      const store = getSharedMemoryStore(home);
      const rendered = store.renderLessonTiers({
        query: String(query || ""),
        projectDir: String(projectDir || ""),
        rulesBudgetChars,
        findingsBudgetChars,
      });
      if (rendered?.combinedText) parts.push(rendered.combinedText);
    } catch {}
  }
  return parts.join("\n\n");
}

const CONTROL_TO_RPC_METHOD = Object.freeze({
  irqPoll: "irq/poll",
  irqStatus: "irq/status",
  irqReset: "irq/reset",
  irqList: "irq/list",
  ledgerRead: "sessions/ledgerRead",
  ledgerRecord: "sessions/ledgerRecord",
  ledgerSnapshot: "sessions/ledgerSnapshot",
  ledgerClear: "sessions/ledgerClear",
  learnAdd: "lessons/add",
  learnList: "lessons/list",
  learnRemove: "lessons/remove",
  learnEdit: "lessons/edit",
  memoryRecall: "memory/recall",
  memoryPut: "memory/put",
  memoryStatus: "memory/status",
  memoryDreamRun: "memory/dreamRun",
  memoryDreamList: "memory/dreamList",
  memoryDreamApprove: "memory/dreamApprove",
  memoryDreamDismiss: "memory/dreamDismiss",
  skillPendingList: "skills/pendingList",
  skillPendingStage: "skills/pendingStage",
  skillPendingApprove: "skills/pendingApprove",
  skillPendingDismiss: "skills/pendingDismiss",
  skillVersions: "skills/versions",
  skillRollback: "skills/rollback",
  securityVerifyAudit: "security/verifyAudit",
  securityRecentEvents: "security/recentEvents",
  securityCheckPath: "security/checkPath",
  adaptiveStatus: "adaptive/status",
  mcpPoolStats: "mcpPool/stats",
});

export const EXTENDED_CONTROL_ACTIONS = new Set(Object.keys(CONTROL_TO_RPC_METHOD));

export async function handleExtendedHubRpc(method, params = {}, ctx = {}) {
  const fromControlBus = ctx.fromControlBus === true;
  const trustedHost = !fromControlBus && (ctx.trustedHost === true || ctx.inAgentShell !== true);
  const home = resolveHome(ctx.homeDir || (!fromControlBus ? params?.homeDir : undefined));
  const irqDir = path.join(home, ".galiais", "irq");
  const ledgerDir = path.join(home, ".galiais", "session-ledger");
  const skillsDir = (!fromControlBus && ctx.allowCustomSkillsDir === true && params?.skillsDir)
    ? params.skillsDir
    : (ctx.skillsDir || defaultSkillsDir(home));

  switch (method) {
    case "irq/poll":
      return {
        handled: true,
        result: await pollIrq({
          stateDir: irqDir,
          subjectKind: String(params?.subjectKind || "generic"),
          subjectId: String(params?.subjectId || "default"),
          jobId: String(params?.jobId || "default"),
          tick: params?.tick || {},
          wakeSuffix: typeof params?.wakeSuffix === "string" ? params.wakeSuffix : "",
          realertSecs: params?.realertSecs,
          maxConsecutiveErrors: params?.maxConsecutiveErrors,
          coalesceSecs: params?.coalesceSecs,
          coalesceMaxSecs: params?.coalesceMaxSecs,
          nowMs: params?.nowMs,
        }),
      };
    case "irq/status":
      return {
        handled: true,
        result: await getIrqStatus({
          stateDir: irqDir,
          subjectKind: String(params?.subjectKind || "generic"),
          subjectId: String(params?.subjectId || "default"),
          jobId: String(params?.jobId || "default"),
        }),
      };
    case "irq/list":
      return {handled: true, result: {watches: await listIrqStates(irqDir)}};
    case "irq/reset": {
      const resetRes = await resetIrqState({
        stateDir: irqDir,
        subjectKind: String(params?.subjectKind || "generic"),
        subjectId: String(params?.subjectId || "default"),
        jobId: String(params?.jobId || "default"),
      });
      return {handled: true, result: {ok: true, ...resetRes}};
    }

    case "sessions/ledgerRead": {
      if (params?.isSubagent === true || ctx.isSubagent === true || Boolean(ctx.expectedLedgerToken)) {
        verifyLedgerToken(ctx.expectedLedgerToken || "", params?.ledgerToken || "", true);
      }
      const slotKey = String(params?.slotKey || params?.sessionId || "").trim();
      if (!slotKey) throw new Error("缺少 slotKey");
      const state = await readLedgerState({
        baseDir: ledgerDir,
        slotKey,
        unitIds: Array.isArray(params?.unitIds) ? params.unitIds : undefined,
        liveUnitId: params?.liveUnitId ? String(params.liveUnitId) : undefined,
      });
      const budget = Number(params?.budgetChars);
      return {
        handled: true,
        result: Number.isFinite(budget) && budget > 0 ? fitLedgerRead(state, budget) : {state},
      };
    }
    case "sessions/ledgerSnapshot": {
      const slotKey = String(params?.slotKey || params?.sessionId || "").trim();
      if (!slotKey) throw new Error("缺少 slotKey");
      const state = await readLedgerState({
        baseDir: ledgerDir,
        slotKey,
        liveUnitId: params?.liveUnitId ? String(params.liveUnitId) : undefined,
      });
      return {handled: true, result: {snapshot: renderLedgerSnapshot(state), state}};
    }
    case "sessions/ledgerRecord": {
      if (params?.isSubagent === true || ctx.isSubagent === true || Boolean(ctx.expectedLedgerToken)) {
        verifyLedgerToken(ctx.expectedLedgerToken || "", params?.ledgerToken || "", true);
      }
      const slotKey = String(params?.slotKey || params?.sessionId || "").trim();
      const unitId = String(params?.unitId || params?.sessionId || "default").trim();
      if (!slotKey) throw new Error("缺少 slotKey");
      const update = params?.update && typeof params.update === "object" ? params.update : params;
      return {
        handled: true,
        result: await recordLedgerUpdate({baseDir: ledgerDir, slotKey, unitId, update}),
      };
    }
    case "sessions/ledgerClear": {
      const slotKey = String(params?.slotKey || params?.sessionId || "").trim();
      if (!slotKey) throw new Error("缺少 slotKey");
      const unitIds = Array.isArray(params?.unitIds) ? params.unitIds.map(String) : [];
      return {
        handled: true,
        result: await excludeLedgerUnits({baseDir: ledgerDir, slotKey, unitIds}),
      };
    }

    case "lessons/add": {
      const store = getSharedMemoryStore(home);
      const rows = Array.isArray(params?.rows) ? params.rows : [];
      const inAgentShell = fromControlBus || ctx.inAgentShell === true || params?.inAgentShell === true;
      const isExplicitUser = trustedHost && !inAgentShell && params?.source === "user_explicit";
      const gateMode = fromControlBus ? "enforce" : (params?.originGateMode || (isExplicitUser ? "off" : "enforce"));
      const rawKind = String(params?.kind || params?.category || "rule").trim().toLowerCase();
      const normalizedKind = rawKind === "knowledge" ? "rule" : rawKind;
      const normalizedScope = params?.scope ?? params?.repoScope ?? "global";
      const gated = gateLessonWrite(
        {
          rule: params?.rule,
          negative: params?.negative ?? "",
          kind: normalizedKind,
          applies: params?.applies || "on_topic",
          scope: normalizedScope || "global",
          source: isExplicitUser ? "user_explicit" : (params?.source && params.source !== "user_explicit" ? params.source : "agent_learn_add"),
          importance: params?.importance,
        },
        rows,
        {inAgentShell, mode: gateMode},
      );
      const added = store.addLesson(gated.lesson);
      return {handled: true, result: {...added, downgraded: gated.downgraded === true, origin: gated.origin}};
    }
    case "lessons/list": {
      const store = getSharedMemoryStore(home);
      const kindFilter = params?.kind || params?.category;
      return {
        handled: true,
        result: {
          lessons: store.listLessons({
            projectDir: params?.projectDir ? String(params.projectDir) : undefined,
            kind: kindFilter ? String(kindFilter) : undefined,
          }),
        },
      };
    }
    case "lessons/remove": {
      const store = getSharedMemoryStore(home);
      return {handled: true, result: store.removeLesson(String(params?.id || ""))};
    }
    case "lessons/edit": {
      const store = getSharedMemoryStore(home);
      return {handled: true, result: store.editLesson(String(params?.id || ""), params?.patch && typeof params.patch === "object" ? params.patch : params)};
    }

    case "memory/put": {
      const store = getSharedMemoryStore(home);
      const allowUncheckedUser = trustedHost && !fromControlBus && params?.source === "user_explicit" && !Array.isArray(params?.rows);
      if (!allowUncheckedUser) {
        const rows = Array.isArray(params?.rows) ? params.rows : [];
        const gateMode = fromControlBus ? "enforce" : (params?.originGateMode || "enforce");
        const gated = gateConsolidationFacts(
          {semantic: [{key: params?.key, value: params?.value}]},
          rows,
          {mode: gateMode, db: store.db},
        );
        if (!gated.result.semantic.length) {
          return {handled: true, result: {ok: false, gated: true, reason: "fact_origin_gate"}};
        }
      }
      const item = store.putSemantic(String(params?.key || ""), String(params?.value || ""), {
        scope: params?.repoScope || params?.scope || "global",
        importance: params?.importance,
        source: fromControlBus && params?.source === "user_explicit" ? "agent_memory_put" : params?.source,
      });
      return {handled: true, result: item};
    }
    case "memory/recall": {
      const store = getSharedMemoryStore(home);
      return {
        handled: true,
        result: store.recall({
          query: String(params?.query || ""),
          projectDir: params?.projectDir ? String(params.projectDir) : undefined,
          sessionId: params?.sessionId ? String(params.sessionId) : undefined,
          limit: Number(params?.limit) || 12,
        }),
      };
    }
    case "memory/status": {
      const store = getSharedMemoryStore(home);
      return {handled: true, result: store.status()};
    }
    case "memory/dreamRun": {
      const store = getSharedMemoryStore(home);
      const run = runMemoryDream(store, {
        force: params?.force !== false,
        isPersonTurnRunning: typeof ctx.isPersonTurnRunning === "function" ? ctx.isPersonTurnRunning : () => false,
        newSessionsCount: Number(params?.newSessionsCount) || 0,
      });
      return {handled: true, result: {...run, proposals: listDreamProposals(store, {status: "pending"})}};
    }
    case "memory/dreamList": {
      const store = getSharedMemoryStore(home);
      return {handled: true, result: {proposals: listDreamProposals(store, {status: params?.status || "pending"})}};
    }
    case "memory/dreamApprove": {
      const store = getSharedMemoryStore(home);
      return {handled: true, result: approveDreamProposal(store, String(params?.id || params?.proposalId || ""))};
    }
    case "memory/dreamDismiss": {
      const store = getSharedMemoryStore(home);
      return {handled: true, result: dismissDreamProposal(store, String(params?.id || params?.proposalId || ""))};
    }

    case "skills/pendingList":
      return {handled: true, result: {candidates: listPendingSkills(skillsDir)}};
    case "skills/pendingStage":
      return {handled: true, result: stageCandidateSkill({...params, skillsDir})};
    case "skills/pendingApprove":
      return {
        handled: true,
        result: {
          ok: true,
          ...approvePendingSkill(skillsDir, String(params?.slug || ""), {
            expectedSha256: params?.expectedSha256 ? String(params.expectedSha256) : undefined,
          }),
        },
      };
    case "skills/pendingDismiss":
      return {handled: true, result: dismissPendingSkill(skillsDir, String(params?.slug || ""))};
    case "skills/versions":
      return {handled: true, result: listSkillVersions(skillsDir, String(params?.slug || ""))};
    case "skills/rollback":
      return {
        handled: true,
        result: {ok: true, ...rollbackSkillVersion(skillsDir, String(params?.slug || ""), Number(params?.version))},
      };

    case "security/verifyAudit": {
      const sel = getSharedSecurityEventLog(home);
      return {handled: true, result: await sel.verifyIntegrity()};
    }
    case "security/recentEvents": {
      const sel = getSharedSecurityEventLog(home);
      return {
        handled: true,
        result: {
          events: await sel.recent({
            limit: Number(params?.limit) || 50,
            since: params?.since,
            until: params?.until,
          }),
          integrity: await sel.verifyIntegrity(),
        },
      };
    }
    case "security/checkPath": {
      const targetPath = String(params?.path || "");
      const mode = params?.mode === "write" ? "write" : "read";
      const disposition = classifyPathDisposition(targetPath, {homeDir: home});
      let allowed = true;
      let error = null;
      try {
        assertPathAccess(targetPath, mode, {homeDir: home});
      } catch (e) {
        allowed = false;
        error = e?.message || String(e);
      }
      return {handled: true, result: {path: targetPath, mode, disposition, allowed, error}};
    }

    case "adaptive/status": {
      const snapshot = typeof ctx.getAdaptiveSnapshot === "function" ? ctx.getAdaptiveSnapshot() : null;
      return {handled: true, result: {ok: true, snapshot}};
    }

    case "mcpPool/stats": {
      return {handled: true, result: {ok: true, ...getMcpPoolStats(home)}};
    }

    default:
      return {handled: false};
  }
}

export async function handleExtendedControlAction(action, params = {}, ctx = {}) {
  if (!Object.hasOwn(CONTROL_TO_RPC_METHOD, action)) return {handled: false};
  const method = CONTROL_TO_RPC_METHOD[action];
  const out = await handleExtendedHubRpc(method, params, ctx);
  return out;
}
