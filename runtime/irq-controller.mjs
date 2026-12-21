// PurrCat IRQ 自主监控控制器（从 KiroCrew IRQ 状态机移植，零外部依赖）：
// 提供无噪声状态评估、revision(=)/never(~) 双域重置、盲区兜底(blind backstop)、
// 窗口聚合(coalescing)与局部触发(partial fire)、静默路径变更时原子持久化(0600)。
import crypto from "node:crypto";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";

export const Severity = Object.freeze({
  WAKE: "wake",
  IMMEDIATE: "immediate",
  TERMINAL: "terminal",
});

export const ResetsOn = Object.freeze({
  REVISION: "revision",
  NEVER: "never",
});

export const Outcome = Object.freeze({
  QUIET: "quiet",
  WAKE: "wake",
  TERMINAL: "terminal",
  FALLBACK: "fallback",
});

export const DEFAULT_REALERT_SECS = 21600;
export const DEFAULT_MAX_CONSECUTIVE_ERRORS = 6;
export const DEFAULT_COALESCE_SECS = 240;
export const DEFAULT_COALESCE_MAX_SECS = 1800;

const MAX_USABLE_BOUND = 1_000_000_000;
const SEVERITY_RANK = Object.freeze({
  [Severity.WAKE]: 1,
  [Severity.IMMEDIATE]: 2,
  [Severity.TERMINAL]: 3,
});

/** 清理标签：仅保留安全字符集，超出截断至 120 字符。 */
export function sanitizeLabel(val) {
  if (val === undefined || val === null) return "";
  return String(val)
    .replace(/[^\w .,:()\[\]/+#-]/g, "_")
    .slice(0, 120);
}

/** 校验数值边界：拒绝 NaN / Inf / 负数 / 布尔 / 对象 / 异常超大值，回落到默认值。 */
export function usableBound(name, raw, def) {
  if (raw === undefined || raw === null || raw === "" || typeof raw === "boolean" || typeof raw === "object") {
    return def;
  }
  const n = typeof raw === "number" ? raw : Number(raw);
  if (!Number.isFinite(n) || n < 0 || n > MAX_USABLE_BOUND) {
    return def;
  }
  return n;
}

/** 迁移旧版裸键至 "=" 前缀（"blind" 与已带 "=" / "~" 前缀的键保持原样）。 */
export function migrateKey(k) {
  const s = String(k ?? "");
  if (!s) return "";
  if (s === "blind" || s.startsWith("=") || s.startsWith("~")) return s;
  return `=${s}`;
}

/** 根据 resetsOn 生成带哨兵前缀的存储键。 */
export function storageKey(key, resetsOn = ResetsOn.REVISION) {
  const raw = String(key ?? "").trim();
  if (!raw) return "";
  if (raw === "blind") return "blind";
  const bare = (raw.startsWith("=") || raw.startsWith("~")) ? raw.slice(1) : raw;
  return resetsOn === ResetsOn.NEVER ? `~${bare}` : `=${bare}`;
}

function foldStem(val, maxLen = 32) {
  const folded = String(val ?? "")
    .replace(/[^a-zA-Z0-9._-]+/g, "_")
    .replace(/^_+|_+$/g, "")
    .slice(0, maxLen);
  return folded || "x";
}

/** 生成防折叠碰撞的状态文件路径：可读折叠前缀 + 未折叠精确身份 SHA-256 摘要。 */
export function stateFilePath(stateDir, subjectKind, subjectId, jobId) {
  const dir = path.resolve(String(stateDir || path.join(os.homedir(), ".galiais", "irq-state")));
  const kind = String(subjectKind ?? "");
  const id = String(subjectId ?? "");
  const job = String(jobId ?? "");
  const exactIdentity = JSON.stringify([kind, id, job]);
  const digest = crypto.createHash("sha256").update(exactIdentity, "utf8").digest("hex").slice(0, 16);
  const fileName = `${foldStem(kind, 24)}__${foldStem(id, 36)}__${foldStem(job, 24)}__${digest}.json`;
  const resolved = path.resolve(dir, fileName);
  const rel = path.relative(dir, resolved);
  if (rel.startsWith("..") || path.isAbsolute(rel)) {
    throw new Error("IRQ state file path escapes stateDir");
  }
  return resolved;
}

function createEmptyState(meta = {}) {
  return {
    version: 1,
    ...(meta.subjectKind ? {subjectKind: String(meta.subjectKind)} : {}),
    ...(meta.subjectId ? {subjectId: String(meta.subjectId)} : {}),
    ...(meta.jobId ? {jobId: String(meta.jobId)} : {}),
    epoch: "",
    errors: 0,
    alerted: {},
    coalescing: {},
  };
}

function normalizeState(raw, meta = {}) {
  const base = createEmptyState(meta);
  if (!raw || typeof raw !== "object" || Array.isArray(raw)) return base;
  if (typeof raw.subjectKind === "string" && raw.subjectKind) base.subjectKind = raw.subjectKind;
  if (typeof raw.subjectId === "string" && raw.subjectId) base.subjectId = raw.subjectId;
  if (typeof raw.jobId === "string" && raw.jobId) base.jobId = raw.jobId;
  base.epoch = typeof raw.epoch === "string" ? raw.epoch : "";
  const errs = Number(raw.errors);
  base.errors = Number.isFinite(errs) && errs > 0 ? Math.floor(errs) : 0;

  if (raw.alerted && typeof raw.alerted === "object" && !Array.isArray(raw.alerted)) {
    for (const [k, ts] of Object.entries(raw.alerted)) {
      const mk = migrateKey(k);
      if (!mk) continue;
      const n = Number(ts);
      if (Number.isFinite(n)) {
        // 若迁移产生同键，保留较大的时间戳
        if (base.alerted[mk] === undefined || n > base.alerted[mk]) {
          base.alerted[mk] = Math.floor(n);
        }
      }
    }
  }

  if (raw.coalescing && typeof raw.coalescing === "object" && !Array.isArray(raw.coalescing)) {
    for (const [k, entry] of Object.entries(raw.coalescing)) {
      const mk = migrateKey(k);
      if (!mk || mk === "blind") continue;
      if (!entry || typeof entry !== "object" || Array.isArray(entry)) continue;
      const openedRaw = entry.opened_at ?? entry.openedAt;
      const opened = typeof openedRaw === "number" && Number.isFinite(openedRaw) ? Math.floor(openedRaw) : NaN;
      base.coalescing[mk] = {
        opened_at: opened,
        brief: sanitizeLabel(entry.brief ?? ""),
        ...(entry.sticky === true ? {sticky: true} : {}),
      };
    }
  }
  return base;
}

function serializeState(state) {
  const sortedObj = (obj) => {
    const out = {};
    for (const k of Object.keys(obj).sort()) {
      out[k] = obj[k];
    }
    return out;
  };
  const coalescingSorted = {};
  for (const k of Object.keys(state.coalescing || {}).sort()) {
    const e = state.coalescing[k];
    coalescingSorted[k] = {
      opened_at: e.opened_at,
      brief: e.brief,
      ...(e.sticky === true ? {sticky: true} : {}),
    };
  }
  const canonical = {
    version: 1,
    ...(state.subjectKind ? {subjectKind: state.subjectKind} : {}),
    ...(state.subjectId ? {subjectId: state.subjectId} : {}),
    ...(state.jobId ? {jobId: state.jobId} : {}),
    epoch: state.epoch || "",
    errors: state.errors || 0,
    alerted: sortedObj(state.alerted || {}),
    coalescing: coalescingSorted,
  };
  return JSON.stringify(canonical, null, 2) + "\n";
}

function isTimestampFresh(ts, nowSec, realertSecs) {
  if (typeof ts !== "number" || !Number.isFinite(ts)) return false;
  const elapsed = nowSec - ts;
  return elapsed >= 0 && elapsed < realertSecs;
}

function normalizeObservations(rawList) {
  if (!Array.isArray(rawList)) return [];
  const byKey = new Map();
  for (const item of rawList) {
    if (!item || typeof item !== "object") continue;
    const rawKey = String(item.key ?? item.id ?? "").trim();
    if (!rawKey) continue;
    const rawSev = String(item.severity || Severity.WAKE).toLowerCase();
    const severity = (rawSev === Severity.TERMINAL || rawSev === Severity.IMMEDIATE || rawSev === Severity.WAKE)
      ? rawSev
      : Severity.WAKE;
    const rawResets = String(item.resetsOn ?? item.resets_on ?? ResetsOn.REVISION).toLowerCase();
    const resetsOn = rawResets === ResetsOn.NEVER ? ResetsOn.NEVER : ResetsOn.REVISION;
    const sk = storageKey(rawKey, resetsOn);
    if (!sk || sk === "blind") continue;
    const brief = sanitizeLabel(item.brief ?? item.summary ?? item.message ?? rawKey);
    const sticky = item.sticky === true;
    const existing = byKey.get(sk);
    if (!existing || SEVERITY_RANK[severity] > SEVERITY_RANK[existing.severity]) {
      byKey.set(sk, {
        key: rawKey,
        storageKey: sk,
        severity,
        resetsOn,
        brief,
        sticky: existing ? (existing.sticky || sticky) : sticky,
      });
    } else if (sticky && !existing.sticky) {
      existing.sticky = true;
    }
  }
  return [...byKey.values()];
}

function formatMessage(header, items, wakeSuffix, warnings) {
  const lines = [];
  if (header) lines.push(header);
  for (const item of items) {
    const label = sanitizeLabel(item.brief || item.key || item.storageKey || "");
    if (label) lines.push(`- ${label}`);
  }
  for (const w of warnings) {
    lines.push(`[warning] ${w}`);
  }
  if (wakeSuffix && String(wakeSuffix).trim()) {
    lines.push(String(wakeSuffix).trim());
  }
  return lines.join("\n");
}

function resolveOpts(opts = {}) {
  const realertSecs = usableBound("realertSecs", opts.realertSecs, DEFAULT_REALERT_SECS);
  const rawMaxErr = usableBound("maxConsecutiveErrors", opts.maxConsecutiveErrors, DEFAULT_MAX_CONSECUTIVE_ERRORS);
  const maxConsecutiveErrors = rawMaxErr >= 1 ? Math.floor(rawMaxErr) : DEFAULT_MAX_CONSECUTIVE_ERRORS;
  const coalesceSecs = usableBound("coalesceSecs", opts.coalesceSecs, DEFAULT_COALESCE_SECS);
  let coalesceMaxSecs = usableBound("coalesceMaxSecs", opts.coalesceMaxSecs, DEFAULT_COALESCE_MAX_SECS);
  if (coalesceSecs > 0 && coalesceMaxSecs < coalesceSecs) {
    coalesceMaxSecs = coalesceSecs;
  }
  const nowSec = Number.isFinite(opts.nowSec)
    ? Math.floor(opts.nowSec)
    : Math.floor((Number.isFinite(opts.nowMs) ? opts.nowMs : Date.now()) / 1000);
  const wakeSuffix = typeof opts.wakeSuffix === "string" ? opts.wakeSuffix : "";
  return {
    realertSecs,
    maxConsecutiveErrors,
    coalesceSecs,
    coalesceMaxSecs,
    nowSec,
    wakeSuffix,
  };
}

/**
 * 内部两阶段评估：Phase 1 计算合并窗口与 epoch 状态（用于先持久化再判定是否触发），
 * Phase 2 执行触发/局部触发/失败降级判定。
 */
function prepareIrqPhase(rawState, tick, resolvedOpts, meta = {}) {
  const next = normalizeState(rawState, meta);
  const {realertSecs, maxConsecutiveErrors, coalesceSecs, nowSec} = resolvedOpts;
  const safeTick = tick && typeof tick === "object" ? tick : {fetchOk: false};
  const fetchOk = safeTick.fetchOk === true;

  if (!fetchOk) {
    next.errors = (next.errors || 0) + 1;
    const blindTs = next.alerted.blind;
    const blindFresh = isTimestampFresh(blindTs, nowSec, realertSecs);
    const blindTriggered = next.errors >= maxConsecutiveErrors && !blindFresh;
    if (blindTriggered) {
      next.alerted.blind = nowSec;
    }
    return {
      kind: "fetch_failed",
      state: next,
      blindTriggered,
      errorDetail: sanitizeLabel(safeTick.error ?? "fetch failed"),
    };
  }

  // fetchOk === true：恢复错误计数与盲区标记
  next.errors = 0;
  delete next.alerted.blind;

  const tickEpoch = typeof safeTick.epoch === "string" ? safeTick.epoch.trim() : "";
  const epochChanged = Boolean(tickEpoch && next.epoch !== tickEpoch);
  if (epochChanged) {
    next.epoch = tickEpoch;
    const keptAlerted = {};
    for (const [sk, ts] of Object.entries(next.alerted)) {
      // Epoch 切换时仅保留 "~" 条目，并回收超过 realertSecs 的陈旧 "~"
      if (sk.startsWith("~") && isTimestampFresh(ts, nowSec, realertSecs)) {
        keptAlerted[sk] = ts;
      }
    }
    next.alerted = keptAlerted;

    const keptCoalescing = {};
    for (const [sk, entry] of Object.entries(next.coalescing)) {
      if (sk.startsWith("~")) {
        const ts = entry.opened_at;
        const clamped = (typeof ts === "number" && Number.isFinite(ts) && ts >= 0 && ts <= nowSec) ? ts : nowSec;
        keptCoalescing[sk] = {...entry, opened_at: clamped};
      }
    }
    next.coalescing = keptCoalescing;
  }

  const observations = normalizeObservations(safeTick.observations);
  const terminalObs = observations.filter(o => o.severity === Severity.TERMINAL);
  const immediateObs = observations.filter(
    o => o.severity === Severity.IMMEDIATE && !isTimestampFresh(next.alerted[o.storageKey], nowSec, realertSecs),
  );
  const wakeObs = observations.filter(o => o.severity === Severity.WAKE);
  const currentKeys = new Set(observations.map(o => o.storageKey));

  // 清理已恢复的 "=" 聚合项（"~" 项豁免），并将未来/损坏时间戳钳制到 nowSec
  for (const [sk, entry] of Object.entries(next.coalescing)) {
    const ts = entry.opened_at;
    if (typeof ts !== "number" || !Number.isFinite(ts) || ts < 0 || ts > nowSec) {
      entry.opened_at = nowSec;
    }
    if (isTimestampFresh(next.alerted[sk], nowSec, realertSecs)) {
      delete next.coalescing[sk];
      continue;
    }
    if (sk.startsWith("=") && !currentKeys.has(sk)) {
      delete next.coalescing[sk];
    }
  }

  if (terminalObs.length > 0) {
    for (const obs of terminalObs) {
      next.alerted[obs.storageKey] = nowSec;
      delete next.coalescing[obs.storageKey];
    }
    return {
      kind: "terminal",
      state: next,
      epochChanged,
      delivered: terminalObs,
    };
  }

  if (immediateObs.length > 0) {
    for (const obs of immediateObs) {
      next.alerted[obs.storageKey] = nowSec;
      delete next.coalescing[obs.storageKey];
    }
    return {
      kind: "immediate",
      state: next,
      epochChanged,
      delivered: immediateObs,
    };
  }

  // WAKE 路径：插入新鲜 wake 到聚合窗口（刷新 brief 但不重置 opened_at）
  const brandNewOnEpoch = new Set();
  for (const obs of wakeObs) {
    if (isTimestampFresh(next.alerted[obs.storageKey], nowSec, realertSecs)) continue;
    const existing = next.coalescing[obs.storageKey];
    if (existing) {
      existing.brief = obs.brief;
      if (obs.sticky) existing.sticky = true;
    } else {
      next.coalescing[obs.storageKey] = {
        opened_at: nowSec,
        brief: obs.brief,
        ...(obs.sticky ? {sticky: true} : {}),
      };
      if (epochChanged && obs.storageKey.startsWith("=")) {
        brandNewOnEpoch.add(obs.storageKey);
      }
    }
  }

  const pending = Math.floor(usableBound("pending", safeTick.pending ?? safeTick.pendingCount, 0));
  return {
    kind: "coalesce",
    state: next,
    epochChanged,
    brandNewOnEpoch,
    pending,
    coalesceSecs,
  };
}

function finalizeIrqPhase(prepared, resolvedOpts, {persistOk = true, persistError = ""} = {}) {
  const {coalesceSecs, coalesceMaxSecs, nowSec, wakeSuffix} = resolvedOpts;
  const warnings = [];
  if (!persistOk) {
    warnings.push(`IRQ state persistence failed (fail-open): ${sanitizeLabel(persistError || "write error")}`);
  }

  if (prepared.kind === "fetch_failed") {
    if (!persistOk) {
      return {
        outcome: Outcome.WAKE,
        severity: Severity.IMMEDIATE,
        reason: "persist_failed",
        blind: false,
        persistOk: false,
        warnings,
        delivered: [],
        state: prepared.state,
        message: formatMessage(
          `IRQ poll unreadable (${prepared.errorDetail}) and state persistence failed`,
          [],
          wakeSuffix,
          warnings,
        ),
      };
    }
    if (prepared.blindTriggered) {
      return {
        outcome: Outcome.WAKE,
        severity: Severity.WAKE,
        reason: "blind_backstop",
        blind: true,
        persistOk: true,
        warnings,
        delivered: [{key: "blind", storageKey: "blind", severity: Severity.WAKE, brief: `blind for ${prepared.state.errors} consecutive polls (${prepared.errorDetail})`}],
        state: prepared.state,
        message: formatMessage(
          `IRQ blind backstop triggered after ${prepared.state.errors} consecutive unreadable polls: ${prepared.errorDetail}`,
          [],
          wakeSuffix,
          warnings,
        ),
      };
    }
    return {
      outcome: Outcome.FALLBACK,
      severity: null,
      reason: "fetch_failed",
      blind: false,
      persistOk: true,
      warnings,
      delivered: [],
      state: prepared.state,
      message: `IRQ poll unreadable (${prepared.state.errors} consecutive errors): ${prepared.errorDetail}`,
    };
  }

  if (prepared.kind === "terminal") {
    return {
      outcome: Outcome.TERMINAL,
      severity: Severity.TERMINAL,
      reason: "terminal_observation",
      blind: false,
      persistOk,
      warnings,
      delivered: prepared.delivered,
      state: prepared.state,
      message: formatMessage("IRQ terminal condition reached:", prepared.delivered, wakeSuffix, warnings),
    };
  }

  if (prepared.kind === "immediate") {
    return {
      outcome: Outcome.WAKE,
      severity: Severity.IMMEDIATE,
      reason: "immediate_observation",
      blind: false,
      persistOk,
      warnings,
      delivered: prepared.delivered,
      state: prepared.state,
      message: formatMessage("IRQ immediate wake:", prepared.delivered, wakeSuffix, warnings),
    };
  }

  // coalesce 分支
  const state = prepared.state;
  const entries = Object.entries(state.coalescing).map(([sk, e]) => ({
    storageKey: sk,
    key: sk.startsWith("=") || sk.startsWith("~") ? sk.slice(1) : sk,
    resetsOn: sk.startsWith("~") ? ResetsOn.NEVER : ResetsOn.REVISION,
    severity: Severity.WAKE,
    opened_at: e.opened_at,
    age: Math.max(0, nowSec - e.opened_at),
    brief: e.brief,
    sticky: e.sticky === true,
  }));

  if (entries.length === 0) {
    return {
      outcome: Outcome.QUIET,
      severity: null,
      reason: "no_observations",
      blind: false,
      persistOk,
      warnings,
      delivered: [],
      coalescingCount: 0,
      state,
      message: "",
    };
  }

  // 持久化失败且聚合窗口非空：fail-open 立即投递全部待发事件并附带持久化告警
  if (!persistOk) {
    const delivered = entries.map(e => ({
      key: e.key,
      storageKey: e.storageKey,
      resetsOn: e.resetsOn,
      severity: Severity.WAKE,
      brief: e.brief,
      sticky: e.sticky,
    }));
    for (const e of entries) {
      state.alerted[e.storageKey] = nowSec;
      delete state.coalescing[e.storageKey];
    }
    return {
      outcome: Outcome.WAKE,
      severity: Severity.WAKE,
      reason: "persist_failed_failopen",
      blind: false,
      persistOk: false,
      warnings,
      delivered,
      coalescingCount: 0,
      state,
      message: formatMessage("IRQ wake (fail-open due to state persist error):", delivered, wakeSuffix, warnings),
    };
  }

  let toFire = [];
  let fireReason = "coalesced";

  if (coalesceSecs === 0) {
    toFire = entries;
    fireReason = "coalesce_disabled";
  } else {
    const oldestAge = entries.reduce((max, e) => (e.age > max ? e.age : max), 0);
    if (oldestAge >= coalesceMaxSecs) {
      // 超过最大聚合窗口时 flush 全部合格条目，但排除 epochChanged 新到达且 age < coalesceSecs 的 "=" 条目
      toFire = entries.filter(e => {
        if (prepared.epochChanged && prepared.brandNewOnEpoch.has(e.storageKey) && e.age < coalesceSecs) {
          return false;
        }
        return true;
      });
      fireReason = "coalesce_max_flush";
    } else {
      // 局部触发：仅投递 age >= coalesceSecs && (pending === 0 || sticky)，其余保留原 opened_at
      toFire = entries.filter(e => e.age >= coalesceSecs && (prepared.pending === 0 || e.sticky));
      fireReason = toFire.length === entries.length ? "coalesce_ready" : "coalesce_partial";
    }
  }

  if (toFire.length === 0) {
    return {
      outcome: Outcome.QUIET,
      severity: null,
      reason: "coalescing",
      blind: false,
      persistOk: true,
      warnings,
      delivered: [],
      coalescingCount: entries.length,
      state,
      message: "",
    };
  }

  const delivered = toFire.map(e => ({
    key: e.key,
    storageKey: e.storageKey,
    resetsOn: e.resetsOn,
    severity: Severity.WAKE,
    brief: e.brief,
    sticky: e.sticky,
  }));
  for (const e of toFire) {
    state.alerted[e.storageKey] = nowSec;
    delete state.coalescing[e.storageKey];
  }
  return {
    outcome: Outcome.WAKE,
    severity: Severity.WAKE,
    reason: fireReason,
    blind: false,
    persistOk: true,
    warnings,
    delivered,
    coalescingCount: Object.keys(state.coalescing).length,
    state,
    message: formatMessage("IRQ wake:", delivered, wakeSuffix, warnings),
  };
}

/** 纯函数评估单次 IRQ tick，便于无磁盘单测与上层协调器复用。 */
export function evaluateIrqTick(state, tick, opts = {}) {
  const resolved = resolveOpts(opts);
  const prepared = prepareIrqPhase(state, tick, resolved);
  return finalizeIrqPhase(prepared, resolved, {
    persistOk: opts.persistOk !== false,
    persistError: opts.persistError || "",
  });
}

async function readStateFile(filePath) {
  let st;
  try {
    st = await fsp.lstat(filePath);
  } catch (err) {
    if (err?.code === "ENOENT") return {exists: false, raw: null, data: null, symlink: false};
    throw err;
  }
  if (st.isSymbolicLink()) {
    return {exists: true, raw: null, data: null, symlink: true};
  }
  const raw = await fsp.readFile(filePath, "utf8");
  try {
    return {exists: true, raw, data: JSON.parse(raw), symlink: false};
  } catch {
    return {exists: true, raw: null, data: null, symlink: false, corrupt: true};
  }
}

async function atomicPersist0600(filePath, content) {
  const dir = path.dirname(filePath);
  await fsp.mkdir(dir, {recursive: true, mode: 0o700});
  const dirStat = await fsp.lstat(dir);
  if (dirStat.isSymbolicLink()) {
    throw new Error(`Refusing symlinked IRQ state directory: ${dir}`);
  }
  try {
    const existing = await fsp.lstat(filePath);
    if (existing.isSymbolicLink()) {
      throw new Error(`Refusing symlinked IRQ state file: ${filePath}`);
    }
  } catch (err) {
    if (err?.code !== "ENOENT") throw err;
  }
  const tmpPath = `${filePath}.${process.pid}.${crypto.randomBytes(6).toString("hex")}.tmp`;
  let fh;
  try {
    fh = await fsp.open(tmpPath, "wx", 0o600);
    await fh.writeFile(content, "utf8");
    await fh.sync();
    await fh.close();
    fh = null;
    try { await fsp.chmod(tmpPath, 0o600); } catch {}
    await fsp.rename(tmpPath, filePath);
    try { await fsp.chmod(filePath, 0o600); } catch {}
  } catch (err) {
    if (fh) { try { await fh.close(); } catch {} }
    try { await fsp.unlink(tmpPath); } catch {}
    throw err;
  }
}

/** 磁盘持久化 IRQ 轮询入口：聚合路径先落盘再做触发决策，静默且状态未变化时零写盘。 */
export async function pollIrq({
  stateDir,
  subjectKind,
  subjectId,
  jobId,
  tick,
  wakeSuffix = "",
  realertSecs = DEFAULT_REALERT_SECS,
  maxConsecutiveErrors = DEFAULT_MAX_CONSECUTIVE_ERRORS,
  coalesceSecs = DEFAULT_COALESCE_SECS,
  coalesceMaxSecs = DEFAULT_COALESCE_MAX_SECS,
  nowMs = Date.now(),
} = {}) {
  const meta = {subjectKind, subjectId, jobId};
  const filePath = stateFilePath(stateDir, subjectKind, subjectId, jobId);
  const resolved = resolveOpts({
    realertSecs,
    maxConsecutiveErrors,
    coalesceSecs,
    coalesceMaxSecs,
    nowMs,
    wakeSuffix,
  });

  let loaded = {exists: false, raw: null, data: null, symlink: false};
  let readErr = null;
  try {
    loaded = await readStateFile(filePath);
    if (loaded.symlink) readErr = new Error(`Refusing symlinked IRQ state file: ${filePath}`);
  } catch (err) {
    readErr = err;
  }

  const baselineSerialized = loaded.raw !== null ? loaded.raw : serializeState(createEmptyState(meta));
  const prepared = prepareIrqPhase(loaded.data, tick, resolved, meta);

  let wroteCount = 0;
  const tryPersist = async (stateObj) => {
    if (readErr) return {ok: false, error: readErr.message, persisted: false};
    const nextSerialized = serializeState(stateObj);
    if (nextSerialized === baselineSerialized) {
      return {ok: true, error: "", persisted: false};
    }
    try {
      await atomicPersist0600(filePath, nextSerialized);
      wroteCount += 1;
      return {ok: true, error: "", persisted: true};
    } catch (err) {
      return {ok: false, error: err?.message || String(err), persisted: false};
    }
  };

  if (prepared.kind === "fetch_failed") {
    const p = await tryPersist(prepared.state);
    const result = finalizeIrqPhase(prepared, resolved, {persistOk: p.ok, persistError: p.error});
    return {...result, statePath: filePath, persisted: wroteCount > 0, writeCount: wroteCount};
  }

  if (prepared.kind === "terminal" || prepared.kind === "immediate") {
    const p = await tryPersist(prepared.state);
    const result = finalizeIrqPhase(prepared, resolved, {persistOk: p.ok, persistError: p.error});
    return {...result, statePath: filePath, persisted: wroteCount > 0, writeCount: wroteCount};
  }

  // Coalesce 路径：先持久化聚合窗口再决定是否触发（未变化时跳过写入）
  const prePersist = await tryPersist(prepared.state);
  const preSerialized = serializeState(prepared.state);
  const result = finalizeIrqPhase(prepared, resolved, {
    persistOk: prePersist.ok,
    persistError: prePersist.error,
  });

  // 若触发了事件，需要再将 alerted 与剩余 coalescing 写回磁盘
  if (result.outcome === Outcome.WAKE && prePersist.ok) {
    const postSerialized = serializeState(result.state);
    if (postSerialized !== preSerialized) {
      try {
        await atomicPersist0600(filePath, postSerialized);
        wroteCount += 1;
      } catch (err) {
        const msg = err?.message || String(err);
        result.persistOk = false;
        result.warnings.push(`IRQ post-fire state persistence failed: ${sanitizeLabel(msg)}`);
        result.message = formatMessage(
          "IRQ wake (post-fire state persist warning):",
          result.delivered,
          resolved.wakeSuffix,
          result.warnings,
        );
      }
    }
  }

  return {...result, statePath: filePath, persisted: wroteCount > 0, writeCount: wroteCount};
}

function resolveIdentityArgs(arg1, subjectKind, subjectId, jobId) {
  if (arg1 && typeof arg1 === "object" && !Array.isArray(arg1)) {
    return arg1;
  }
  return {stateDir: arg1, subjectKind, subjectId, jobId};
}

/** 读取单个 IRQ 监控目标的当前状态。 */
export async function getIrqStatus(arg1, subjectKind, subjectId, jobId) {
  const {stateDir, subjectKind: kind, subjectId: id, jobId: job} = resolveIdentityArgs(arg1, subjectKind, subjectId, jobId);
  const filePath = stateFilePath(stateDir, kind, id, job);
  const loaded = await readStateFile(filePath);
  if (loaded.symlink) {
    throw new Error(`Refusing symlinked IRQ state file: ${filePath}`);
  }
  if (!loaded.exists || !loaded.data) {
    return {
      exists: false,
      statePath: filePath,
      state: createEmptyState({subjectKind: kind, subjectId: id, jobId: job}),
    };
  }
  return {
    exists: true,
    statePath: filePath,
    state: normalizeState(loaded.data, {subjectKind: kind, subjectId: id, jobId: job}),
  };
}

/** 列出 stateDir 下全部有效 IRQ 状态文件（跳过符号链接与损坏文件）。 */
export async function listIrqStates(stateDir) {
  const dir = path.resolve(String(stateDir || path.join(os.homedir(), ".galiais", "irq-state")));
  let entries;
  try {
    const dirStat = await fsp.lstat(dir);
    if (dirStat.isSymbolicLink() || !dirStat.isDirectory()) return [];
    entries = await fsp.readdir(dir);
  } catch (err) {
    if (err?.code === "ENOENT") return [];
    throw err;
  }
  const results = [];
  for (const name of entries.sort()) {
    if (!name.endsWith(".json")) continue;
    const fp = path.join(dir, name);
    try {
      const loaded = await readStateFile(fp);
      if (loaded.symlink || !loaded.exists || !loaded.data) continue;
      results.push({
        file: name,
        statePath: fp,
        state: normalizeState(loaded.data),
      });
    } catch {
      // 跳过单个不可读文件
    }
  }
  return results;
}

/** 重置并删除单个 IRQ 监控目标的状态文件。 */
export async function resetIrqState(arg1, subjectKind, subjectId, jobId) {
  const {stateDir, subjectKind: kind, subjectId: id, jobId: job} = resolveIdentityArgs(arg1, subjectKind, subjectId, jobId);
  const filePath = stateFilePath(stateDir, kind, id, job);
  try {
    const st = await fsp.lstat(filePath);
    if (st.isSymbolicLink()) {
      throw new Error(`Refusing to unlink symlinked IRQ state file: ${filePath}`);
    }
    await fsp.unlink(filePath);
    return {ok: true, removed: true, statePath: filePath};
  } catch (err) {
    if (err?.code === "ENOENT") {
      return {ok: true, removed: false, statePath: filePath};
    }
    throw err;
  }
}
