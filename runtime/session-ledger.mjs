// PurrCat 持久化会话进度账本（从 KiroCrew Session Ledger 移植，零外部依赖）：
// 采用只追加 JSONL (0600 + fsync) 与 SQLite BEGIN IMMEDIATE 跨进程锁，
// 通过 causal unit-order 抵御 NTP 时钟回拨，支持 fail-closed 删除排除、LRU 产物裁剪、
// 预算自适应有效 JSON 截断与子代理 fail-closed 令牌隔离。
import crypto from "node:crypto";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";

export const SCHEMA_VERSION = 1;
export const LEDGER_ENTRY_TYPE = "ledger/recorded";
export const TERMINAL_PHASES = new Set(["done", "abandoned"]);
export const EVENT_KINDS = new Set(["progress", "decision", "tried", "blocked", "unblocked", "phase", "note"]);

export const MAX_TEXT = 2000;
export const MAX_PHASE = 128;
export const MAX_ARTIFACT_KEY = 128;
export const MAX_TRIED = 50;
export const MAX_ARTIFACTS = 32;
export const MAX_EVENTS = 100;
export const MAX_EVENT_TAIL = 20;
export const MAX_ENTRY_BYTES = 32768;
export const MAX_STATE_BYTES = 1_000_000;

export const DEFAULT_LEDGER_DIR = path.join(os.homedir(), ".galiais", "session-ledger");
const LOCK_WAIT_TIMEOUT_MS = 15_000;
const VALID_UNIT_ID_RE = /^[a-zA-Z0-9._:-]{1,128}$/;

export class LedgerEntryTooLarge extends Error {
  constructor(message = "Ledger entry exceeds MAX_ENTRY_BYTES", bytes = 0) {
    super(message);
    this.name = "LedgerEntryTooLarge";
    this.code = "LEDGER_ENTRY_TOO_LARGE";
    this.bytes = bytes;
    this.limit = MAX_ENTRY_BYTES;
  }
}

export class LedgerUnavailable extends Error {
  constructor(message = "Session ledger unavailable") {
    super(message);
    this.name = "LedgerUnavailable";
    this.code = "LEDGER_UNAVAILABLE";
  }
}

export class LedgerAccessDenied extends Error {
  constructor(message = "Session ledger access denied") {
    super(message);
    this.name = "LedgerAccessDenied";
    this.code = "LEDGER_ACCESS_DENIED";
  }
}

/** 计算槽位存储目录名：<safe80>-<sha256(exactSlotKey).slice(0,8)> */
export function computeStoreName(slotKey) {
  if (typeof slotKey !== "string" || slotKey.length === 0) {
    throw new Error("Invalid slotKey: expected non-empty string");
  }
  const safe80 = slotKey
    .replace(/[^a-zA-Z0-9._-]+/g, "_")
    .replace(/^_+|_+$/g, "")
    .slice(0, 80) || "slot";
  const digest = crypto.createHash("sha256").update(slotKey, "utf8").digest("hex").slice(0, 8);
  return `${safe80}-${digest}`;
}

function assertValidUnitId(unitId) {
  if (typeof unitId !== "string" || !VALID_UNIT_ID_RE.test(unitId) || unitId === "." || unitId === "..") {
    throw new Error(`Invalid unitId: ${String(unitId)}`);
  }
  return unitId;
}

/**
 * 符号链接安全的边界 Containment 校验：
 * 1) 词法路径不得跳出 rootDir；
 * 2) rootDir 下每一段已存在路径组件均不得为 symlink；
 * 3) 若目标已存在，realpath 必须在 rootReal 内。
 */
export async function resolvedWithin(rootDir, targetPath) {
  const rootAbs = path.resolve(String(rootDir || ""));
  const targetAbs = path.resolve(String(targetPath || ""));
  const rel = path.relative(rootAbs, targetAbs);
  if (!rootAbs || rel.startsWith("..") || path.isAbsolute(rel)) {
    throw new LedgerUnavailable(`Ledger path escapes root directory: ${targetPath}`);
  }
  let rootReal = rootAbs;
  try {
    rootReal = await fsp.realpath(rootAbs);
  } catch (err) {
    if (err?.code !== "ENOENT") {
      throw new LedgerUnavailable(`Ledger root unreadable: ${err?.message || err}`);
    }
  }
  if (rel && rel !== ".") {
    const parts = rel.split(path.sep);
    let cursor = rootAbs;
    for (const part of parts) {
      cursor = path.join(cursor, part);
      let st;
      try {
        st = await fsp.lstat(cursor);
      } catch (err) {
        if (err?.code === "ENOENT") break;
        throw new LedgerUnavailable(`Ledger path unreadable: ${err?.message || err}`);
      }
      if (st.isSymbolicLink()) {
        throw new LedgerUnavailable(`Symlink rejected in ledger storage: ${cursor}`);
      }
    }
  }
  try {
    const targetReal = await fsp.realpath(targetAbs);
    const relReal = path.relative(rootReal, targetReal);
    if (relReal.startsWith("..") || path.isAbsolute(relReal)) {
      throw new LedgerUnavailable(`Resolved ledger path escapes root: ${targetPath}`);
    }
  } catch (err) {
    if (err instanceof LedgerUnavailable) throw err;
    if (err?.code !== "ENOENT") {
      throw new LedgerUnavailable(`Ledger target inaccessible: ${err?.message || err}`);
    }
  }
  return targetAbs;
}

function clampString(raw, maxLen) {
  if (raw === undefined || raw === null) return "";
  return String(raw).trim().slice(0, maxLen);
}

function normalizeTimestamp(raw, fallbackIso = null) {
  if (typeof raw === "string" && raw.trim()) {
    const ms = Date.parse(raw);
    if (Number.isFinite(ms)) return new Date(ms).toISOString();
    return raw.trim().slice(0, 64);
  }
  if (typeof raw === "number" && Number.isFinite(raw)) {
    return new Date(raw).toISOString();
  }
  return fallbackIso;
}

export function createEmptyLedgerState() {
  return {
    schema: SCHEMA_VERSION,
    goal: "",
    phase: "",
    next: "",
    tried: [],
    artifacts: {},
    events: [],
    created_at: null,
    last_progress_at: null,
    finished_at: null,
  };
}

function isLedgerStateEmpty(state) {
  if (!state || typeof state !== "object") return true;
  return !state.goal
    && !state.phase
    && !state.next
    && (!Array.isArray(state.tried) || state.tried.length === 0)
    && (!state.artifacts || Object.keys(state.artifacts).length === 0)
    && (!Array.isArray(state.events) || state.events.length === 0);
}

/**
 * 纯函数折叠账本记录序列：
 * - 读写两端均强制重钳制 MAX_TEXT / MAX_PHASE / MAX_ARTIFACT_KEY / MAX_TRIED / MAX_ARTIFACTS / MAX_EVENTS；
 * - artifacts 更新同名键时先删后插以刷新 LRU 顺序，超过 32 项时淘汰最旧条目；
 * - phase 进入 terminal 时写入 finished_at，若后续恢复至非终态则清空 finished_at。
 */
export function foldLedgerEntries(entries = []) {
  const state = createEmptyLedgerState();
  const artifactMap = new Map();
  const triedList = [];
  const eventList = [];

  if (!Array.isArray(entries)) return state;

  for (const raw of entries) {
    if (!raw || typeof raw !== "object" || Array.isArray(raw)) continue;
    if (raw.type !== undefined && raw.type !== LEDGER_ENTRY_TYPE) continue;

    const ts = normalizeTimestamp(raw.ts ?? raw.at ?? raw.recorded_at, null);
    let touched = false;

    if (typeof raw.goal === "string") {
      state.goal = clampString(raw.goal, MAX_TEXT);
      touched = true;
    }

    if (typeof raw.next === "string") {
      state.next = clampString(raw.next, MAX_TEXT);
      touched = true;
    }

    if (typeof raw.phase === "string" && raw.phase.trim()) {
      const clampedPhase = clampString(raw.phase, MAX_PHASE);
      state.phase = clampedPhase;
      if (TERMINAL_PHASES.has(clampedPhase.toLowerCase())) {
        state.finished_at = ts || state.finished_at || new Date(0).toISOString();
      } else {
        state.finished_at = null;
      }
      touched = true;
    }

    if (raw.tried !== undefined) {
      const items = Array.isArray(raw.tried) ? raw.tried : [raw.tried];
      for (const item of items) {
        if (typeof item !== "string") continue;
        const clean = clampString(item, MAX_TEXT);
        if (!clean) continue;
        triedList.push(clean);
        touched = true;
      }
      if (triedList.length > MAX_TRIED) {
        triedList.splice(0, triedList.length - MAX_TRIED);
      }
    }

    if (raw.artifacts && typeof raw.artifacts === "object" && !Array.isArray(raw.artifacts)) {
      for (const [k, v] of Object.entries(raw.artifacts)) {
        const key = clampString(k, MAX_ARTIFACT_KEY);
        if (!key) continue;
        if (v === null) {
          artifactMap.delete(key);
          touched = true;
          continue;
        }
        if (typeof v !== "string") continue;
        const val = clampString(v, MAX_TEXT);
        // 更新已有键时先删除再重插入以刷新 LRU 位置，避免误淘汰活跃产物
        if (artifactMap.has(key)) {
          artifactMap.delete(key);
        }
        artifactMap.set(key, val);
        while (artifactMap.size > MAX_ARTIFACTS) {
          const oldestKey = artifactMap.keys().next().value;
          if (oldestKey === undefined) break;
          artifactMap.delete(oldestKey);
        }
        touched = true;
      }
    }

    if (typeof raw.event === "string" && raw.event.trim()) {
      const rawKind = String(raw.event_kind ?? raw.eventKind ?? "note").trim().toLowerCase();
      const kind = EVENT_KINDS.has(rawKind) ? rawKind : "note";
      const text = clampString(raw.event, MAX_TEXT);
      const ev = {
        at: ts,
        kind,
        text,
        ...(typeof raw.phase === "string" && raw.phase.trim() ? {phase: clampString(raw.phase, MAX_PHASE)} : {}),
      };
      eventList.push(ev);
      if (eventList.length > MAX_EVENTS) {
        eventList.splice(0, eventList.length - MAX_EVENTS);
      }
      touched = true;
    }

    if (touched && ts) {
      if (state.created_at === null) state.created_at = ts;
      state.last_progress_at = ts;
    }
  }

  state.tried = triedList.slice(-MAX_TRIED);
  state.artifacts = Object.fromEntries(artifactMap.entries());
  state.events = eventList.slice(-MAX_EVENTS);

  // 兜底保护：确保折叠后状态总字节数绝不超过 MAX_STATE_BYTES
  enforceMaxStateBytes(state);
  return state;
}

function enforceMaxStateBytes(state) {
  const bytesOf = (s) => Buffer.byteLength(JSON.stringify(s), "utf8");
  if (bytesOf(state) <= MAX_STATE_BYTES) return;
  while (state.events.length > 0 && bytesOf(state) > MAX_STATE_BYTES) {
    state.events.shift();
  }
  while (state.tried.length > 0 && bytesOf(state) > MAX_STATE_BYTES) {
    state.tried.shift();
  }
  const artKeys = Object.keys(state.artifacts);
  while (artKeys.length > 0 && bytesOf(state) > MAX_STATE_BYTES) {
    delete state.artifacts[artKeys.shift()];
  }
}

// 进程内按锁路径串行化，再叠加跨进程 SQLite BEGIN IMMEDIATE 排他锁
const inProcessLocks = new Map();

async function withStoreLock(baseDir, storeName, fn) {
  const rootDir = path.resolve(baseDir || DEFAULT_LEDGER_DIR);
  const controlRoot = path.join(rootDir, "control");
  const controlDir = path.join(controlRoot, storeName);
  await resolvedWithin(rootDir, controlDir);
  await fsp.mkdir(rootDir, {recursive: true, mode: 0o700});
  await fsp.mkdir(controlRoot, {recursive: true, mode: 0o700});
  await fsp.mkdir(controlDir, {recursive: true, mode: 0o700});
  try { await fsp.chmod(controlDir, 0o700); } catch {}
  const lockDbPath = await resolvedWithin(rootDir, path.join(controlDir, "ledger-lock.sqlite"));

  const prev = inProcessLocks.get(lockDbPath) || Promise.resolve();
  let releaseNext;
  const current = new Promise(resolve => { releaseNext = resolve; });
  const tail = prev.then(() => current);
  inProcessLocks.set(lockDbPath, tail);

  await prev;
  try {
    const {DatabaseSync} = await import("node:sqlite");
    const db = new DatabaseSync(lockDbPath);
    try {
      db.exec("PRAGMA busy_timeout = 5000");
      const deadline = Date.now() + LOCK_WAIT_TIMEOUT_MS;
      for (;;) {
        try {
          db.exec("BEGIN IMMEDIATE");
          break;
        } catch (err) {
          const isBusy = err?.errcode === 5 || /database is locked/i.test(String(err?.message || ""));
          if (!isBusy || Date.now() >= deadline) {
            throw new LedgerUnavailable(`Unable to acquire session ledger lock: ${err?.message || err}`);
          }
          await new Promise(r => setTimeout(r, 50 + Math.random() * 100));
        }
      }
      return await fn();
    } finally {
      try { db.exec("COMMIT"); } catch { try { db.exec("ROLLBACK"); } catch {} }
      try { db.close(); } catch {}
    }
  } finally {
    releaseNext();
    if (inProcessLocks.get(lockDbPath) === tail) {
      inProcessLocks.delete(lockDbPath);
    }
  }
}

async function atomicWriteFile0600(rootDir, filePath, content) {
  await resolvedWithin(rootDir, filePath);
  const dir = path.dirname(filePath);
  await fsp.mkdir(dir, {recursive: true, mode: 0o700});
  await resolvedWithin(rootDir, filePath);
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

function storePaths(baseDir, slotKey) {
  const rootDir = path.resolve(baseDir || DEFAULT_LEDGER_DIR);
  const storeName = computeStoreName(slotKey);
  const logsDir = path.join(rootDir, "logs", storeName);
  const unitsDir = path.join(logsDir, "units");
  const controlDir = path.join(rootDir, "control", storeName);
  return {
    rootDir,
    storeName,
    logsDir,
    unitsDir,
    controlDir,
    unitOrderPath: path.join(controlDir, "unit-order"),
    deletedUnitsPath: path.join(controlDir, "deleted-units"),
    aliasesPath: path.join(controlDir, "aliases"),
    unitPath: (unitId) => path.join(unitsDir, `${assertValidUnitId(unitId)}.jsonl`),
  };
}

async function readLineSetFile(rootDir, filePath, {failClosed = true} = {}) {
  await resolvedWithin(rootDir, filePath);
  let st;
  try {
    st = await fsp.lstat(filePath);
  } catch (err) {
    if (err?.code === "ENOENT") return [];
    throw new LedgerUnavailable(`Control file unreadable (${path.basename(filePath)}): ${err?.message || err}`);
  }
  if (st.isSymbolicLink() || !st.isFile()) {
    throw new LedgerUnavailable(`Control file is invalid or symlink: ${filePath}`);
  }
  let raw;
  try {
    raw = await fsp.readFile(filePath, "utf8");
  } catch (err) {
    if (failClosed) {
      throw new LedgerUnavailable(`Failed to read control file (${path.basename(filePath)}): ${err?.message || err}`);
    }
    return [];
  }
  const out = [];
  const seen = new Set();
  for (const line of raw.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed) continue;
    if (!VALID_UNIT_ID_RE.test(trimmed)) {
      if (failClosed) {
        throw new LedgerUnavailable(`Corrupt unit entry in ${path.basename(filePath)}`);
      }
      continue;
    }
    if (!seen.has(trimmed)) {
      seen.add(trimmed);
      out.push(trimmed);
    }
  }
  return out;
}

async function readAliasesFile(rootDir, filePath) {
  await resolvedWithin(rootDir, filePath);
  let st;
  try {
    st = await fsp.lstat(filePath);
  } catch (err) {
    if (err?.code === "ENOENT") return {};
    throw new LedgerUnavailable(`Aliases control file unreadable: ${err?.message || err}`);
  }
  if (st.isSymbolicLink() || !st.isFile()) {
    throw new LedgerUnavailable(`Aliases control file is invalid or symlink: ${filePath}`);
  }
  let raw;
  try {
    raw = await fsp.readFile(filePath, "utf8");
  } catch (err) {
    throw new LedgerUnavailable(`Failed to read aliases control file: ${err?.message || err}`);
  }
  const trimmed = raw.trim();
  if (!trimmed) return {};
  if (trimmed.startsWith("{")) {
    let parsed;
    try { parsed = JSON.parse(trimmed); } catch (err) {
      throw new LedgerUnavailable(`Corrupt aliases JSON: ${err?.message || err}`);
    }
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
      throw new LedgerUnavailable("Aliases file must be a JSON object");
    }
    const out = {};
    for (const [k, v] of Object.entries(parsed)) {
      if (typeof v === "string" && VALID_UNIT_ID_RE.test(k) && VALID_UNIT_ID_RE.test(v)) {
        out[k] = v;
      }
    }
    return out;
  }
  // 兼容行格式 alias=target
  const out = {};
  for (const line of trimmed.split(/\r?\n/)) {
    const eq = line.indexOf("=");
    if (eq <= 0) continue;
    const k = line.slice(0, eq).trim();
    const v = line.slice(eq + 1).trim();
    if (VALID_UNIT_ID_RE.test(k) && VALID_UNIT_ID_RE.test(v)) {
      out[k] = v;
    }
  }
  return out;
}

function sanitizeUpdateRecord(unitId, update, nowMs) {
  if (!update || typeof update !== "object" || Array.isArray(update)) {
    throw new Error("Invalid ledger update: expected object");
  }
  const hasPhase = update.phase !== undefined;
  const rawPhase = hasPhase ? clampString(update.phase, MAX_PHASE) : undefined;
  const rawEvent = update.event !== undefined ? clampString(update.event, MAX_TEXT) : undefined;
  const rawKindInput = update.event_kind !== undefined ? update.event_kind : update.eventKind;
  const rawKind = rawKindInput !== undefined ? String(rawKindInput).trim().toLowerCase() : undefined;

  if (hasPhase) {
    if (!rawPhase) {
      throw new Error("Invalid phase: expected non-empty string");
    }
    if (!rawEvent) {
      throw new Error("Phase update requires non-empty event description");
    }
    if (!rawKind || !EVENT_KINDS.has(rawKind)) {
      throw new Error(`Phase update requires valid event_kind (${[...EVENT_KINDS].join(", ")})`);
    }
  } else if (rawKind !== undefined && !EVENT_KINDS.has(rawKind)) {
    throw new Error(`Invalid event_kind: ${rawKind}`);
  }

  const record = {
    schema: SCHEMA_VERSION,
    type: LEDGER_ENTRY_TYPE,
    ts: new Date(Number.isFinite(nowMs) ? nowMs : Date.now()).toISOString(),
    unit_id: unitId,
  };

  if (update.goal !== undefined) {
    if (typeof update.goal !== "string") throw new Error("Invalid goal: expected string");
    record.goal = clampString(update.goal, MAX_TEXT);
  }
  if (hasPhase) {
    record.phase = rawPhase;
  }
  if (update.next !== undefined) {
    if (typeof update.next !== "string") throw new Error("Invalid next: expected string");
    record.next = clampString(update.next, MAX_TEXT);
  }
  if (update.tried !== undefined) {
    const items = Array.isArray(update.tried) ? update.tried : [update.tried];
    const cleanTried = [];
    for (const item of items) {
      if (typeof item !== "string") continue;
      const c = clampString(item, MAX_TEXT);
      if (c) cleanTried.push(c);
    }
    record.tried = cleanTried.slice(-MAX_TRIED);
  }
  if (update.artifacts !== undefined) {
    if (!update.artifacts || typeof update.artifacts !== "object" || Array.isArray(update.artifacts)) {
      throw new Error("Invalid artifacts: expected plain object");
    }
    const artMap = new Map();
    for (const [k, v] of Object.entries(update.artifacts)) {
      const key = clampString(k, MAX_ARTIFACT_KEY);
      if (!key) continue;
      if (v === null) {
        artMap.delete(key);
        artMap.set(key, null);
      } else if (typeof v === "string") {
        artMap.delete(key);
        artMap.set(key, clampString(v, MAX_TEXT));
      }
      while (artMap.size > MAX_ARTIFACTS) {
        const oldest = artMap.keys().next().value;
        if (oldest === undefined) break;
        artMap.delete(oldest);
      }
    }
    record.artifacts = Object.fromEntries(artMap.entries());
  }
  if (rawEvent) {
    record.event = rawEvent;
    record.event_kind = rawKind || "progress";
  }

  return record;
}

async function readEntriesFromUnitFile(rootDir, filePath) {
  await resolvedWithin(rootDir, filePath);
  let st;
  try {
    st = await fsp.lstat(filePath);
  } catch (err) {
    if (err?.code === "ENOENT") return [];
    throw new LedgerUnavailable(`Unit log unreadable: ${err?.message || err}`);
  }
  if (st.isSymbolicLink() || !st.isFile()) {
    throw new LedgerUnavailable(`Unit log is symlink or non-file: ${filePath}`);
  }
  const raw = await fsp.readFile(filePath, "utf8");
  const out = [];
  for (const line of raw.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed) continue;
    if (Buffer.byteLength(trimmed, "utf8") > MAX_ENTRY_BYTES * 2) continue;
    try {
      const parsed = JSON.parse(trimmed);
      if (parsed && typeof parsed === "object" && parsed.type === LEDGER_ENTRY_TYPE) {
        out.push(parsed);
      }
    } catch {
      // 跳过截断或损坏的单行，避免阻塞整个槽位恢复
    }
  }
  return out;
}

async function readLedgerStateUnlocked({baseDir, slotKey, unitIds = [], liveUnitId = null}) {
  const paths = storePaths(baseDir, slotKey);
  await resolvedWithin(paths.rootDir, paths.logsDir);
  await resolvedWithin(paths.rootDir, paths.controlDir);

  // fail-closed：若 deleted-units 存在但不可读/损坏/为符号链接，必须直接拒绝读取
  const deletedList = await readLineSetFile(paths.rootDir, paths.deletedUnitsPath, {failClosed: true});
  const deletedSet = new Set(deletedList);
  const unitOrder = await readLineSetFile(paths.rootDir, paths.unitOrderPath, {failClosed: true});
  const aliases = await readAliasesFile(paths.rootDir, paths.aliasesPath);

  const isExcluded = (uId) => {
    if (deletedSet.has(uId)) return true;
    const mapped = aliases[uId];
    if (mapped && deletedSet.has(mapped)) return true;
    return false;
  };

  // 构建由旧到新的因果序列：unit-order + aliases 关联 + 显式 unitIds
  const ordered = [];
  const seen = new Set();
  const pushUnique = (id) => {
    if (!id || seen.has(id) || isExcluded(id)) return;
    seen.add(id);
    ordered.push(id);
  };

  // 先为 unitOrder 中的每个单元前置注入指向它的旧别名单元，再加入本单元
  const reverseAliases = new Map();
  for (const [aliasId, targetId] of Object.entries(aliases)) {
    if (!reverseAliases.has(targetId)) reverseAliases.set(targetId, []);
    reverseAliases.get(targetId).push(aliasId);
  }

  for (const uId of unitOrder) {
    const incoming = reverseAliases.get(uId) || [];
    for (const aId of incoming) pushUnique(aId);
    pushUnique(uId);
  }

  // 加入未在 unit-order 中但通过 aliases 或显式 unitIds 引用的单元
  for (const [aliasId, targetId] of Object.entries(aliases)) {
    pushUnique(aliasId);
    pushUnique(targetId);
  }
  if (Array.isArray(unitIds)) {
    for (const rawId of unitIds) {
      if (typeof rawId !== "string" || !rawId.trim()) continue;
      const uId = assertValidUnitId(rawId.trim());
      if (aliases[uId]) pushUnique(aliases[uId]);
      pushUnique(uId);
    }
  }

  // liveUnitId 始终放在最后折叠（保证当前活跃单元拥有最高优先级）
  if (typeof liveUnitId === "string" && liveUnitId.trim()) {
    const live = assertValidUnitId(liveUnitId.trim());
    if (!isExcluded(live)) {
      const idx = ordered.indexOf(live);
      if (idx >= 0) ordered.splice(idx, 1);
      ordered.push(live);
    }
  }

  const allEntries = [];
  for (const uId of ordered) {
    const entries = await readEntriesFromUnitFile(paths.rootDir, paths.unitPath(uId));
    for (const e of entries) allEntries.push(e);
  }
  return foldLedgerEntries(allEntries);
}

/**
 * 写入一条会话账本更新：
 * - phase 更新强制要求非空 event 与合法 event_kind；
 * - 写入前预检单行字节数 <= MAX_ENTRY_BYTES（超限直接抛 LedgerEntryTooLarge，绝不污染磁盘）；
 * - 持有 SQLite BEGIN IMMEDIATE 跨进程锁，先追加 JSONL 并 fsync，成功后才更新 causal unit-order。
 */
export async function recordLedgerUpdate({
  baseDir = DEFAULT_LEDGER_DIR,
  slotKey,
  unitId,
  update,
  nowMs = Date.now(),
} = {}) {
  const cleanUnitId = assertValidUnitId(unitId);
  const paths = storePaths(baseDir, slotKey);
  const record = sanitizeUpdateRecord(cleanUnitId, update, nowMs);
  const line = JSON.stringify(record) + "\n";
  const lineBytes = Buffer.byteLength(line, "utf8");
  if (lineBytes > MAX_ENTRY_BYTES) {
    throw new LedgerEntryTooLarge(
      `Serialized ledger entry (${lineBytes} bytes) exceeds limit (${MAX_ENTRY_BYTES} bytes)`,
      lineBytes,
    );
  }

  return await withStoreLock(paths.rootDir, paths.storeName, async () => {
    await resolvedWithin(paths.rootDir, paths.logsDir);
    await resolvedWithin(paths.rootDir, paths.unitsDir);
    await resolvedWithin(paths.rootDir, paths.controlDir);

    await fsp.mkdir(path.join(paths.rootDir, "logs"), {recursive: true, mode: 0o700});
    await fsp.mkdir(paths.logsDir, {recursive: true, mode: 0o700});
    await fsp.mkdir(paths.unitsDir, {recursive: true, mode: 0o700});
    await fsp.mkdir(paths.controlDir, {recursive: true, mode: 0o700});

    const unitFile = await resolvedWithin(paths.rootDir, paths.unitPath(cleanUnitId));
    let fh;
    try {
      fh = await fsp.open(unitFile, "a", 0o600);
      await fh.writeFile(line, "utf8");
      await fh.sync();
      await fh.close();
      fh = null;
      try { await fsp.chmod(unitFile, 0o600); } catch {}
    } catch (err) {
      if (fh) { try { await fh.close(); } catch {} }
      throw new LedgerUnavailable(`Failed to append ledger unit log: ${err?.message || err}`);
    }

    // 仅在 JSONL 追加并 fsync 成功后登记 causal unit-order（免疫 NTP 时钟回拨）
    const existingOrder = await readLineSetFile(paths.rootDir, paths.unitOrderPath, {failClosed: true});
    if (!existingOrder.includes(cleanUnitId)) {
      existingOrder.push(cleanUnitId);
      await atomicWriteFile0600(paths.rootDir, paths.unitOrderPath, existingOrder.join("\n") + "\n");
    }

    const state = await readLedgerStateUnlocked({
      baseDir: paths.rootDir,
      slotKey,
      liveUnitId: cleanUnitId,
    });
    return {state, durable: true, unitId: cleanUnitId, entry: record};
  });
}

/** 读取并折叠槽位完整账本状态（结合 unit-order + aliases，过滤 deleted-units，liveUnitId 置尾）。 */
export async function readLedgerState({
  baseDir = DEFAULT_LEDGER_DIR,
  slotKey,
  unitIds = [],
  liveUnitId = null,
} = {}) {
  return await readLedgerStateUnlocked({baseDir, slotKey, unitIds, liveUnitId});
}

/** 将指定 unitId 列表持久化写入 deleted-units 排除集（原子 0600）。 */
export async function excludeLedgerUnits({
  baseDir = DEFAULT_LEDGER_DIR,
  slotKey,
  unitIds = [],
} = {}) {
  if (!Array.isArray(unitIds)) {
    throw new Error("Invalid unitIds: expected array");
  }
  const cleanIds = unitIds.map(id => assertValidUnitId(id));
  const paths = storePaths(baseDir, slotKey);
  return await withStoreLock(paths.rootDir, paths.storeName, async () => {
    const existing = await readLineSetFile(paths.rootDir, paths.deletedUnitsPath, {failClosed: true});
    const merged = [...existing];
    for (const id of cleanIds) {
      if (!merged.includes(id)) merged.push(id);
    }
    await atomicWriteFile0600(paths.rootDir, paths.deletedUnitsPath, merged.join("\n") + (merged.length ? "\n" : ""));
    return {ok: true, excluded: merged};
  });
}

/** 记录单元别名映射（aliasUnitId -> targetUnitId），供跨重绑/历史续接折叠。 */
export async function registerLedgerAlias({
  baseDir = DEFAULT_LEDGER_DIR,
  slotKey,
  aliasUnitId,
  targetUnitId,
} = {}) {
  const alias = assertValidUnitId(aliasUnitId);
  const target = assertValidUnitId(targetUnitId);
  const paths = storePaths(baseDir, slotKey);
  return await withStoreLock(paths.rootDir, paths.storeName, async () => {
    const aliases = await readAliasesFile(paths.rootDir, paths.aliasesPath);
    aliases[alias] = target;
    await atomicWriteFile0600(paths.rootDir, paths.aliasesPath, JSON.stringify(aliases, null, 2) + "\n");
    return {ok: true, aliases};
  });
}

function clipField(text, maxLen = 300) {
  const s = String(text ?? "").replace(/\s+/g, " ").trim();
  if (s.length <= maxLen) return s;
  return s.slice(0, Math.max(0, maxLen - 1)) + "…";
}

/**
 * 渲染紧凑账本快照（用于上下文恢复注入）：
 * - 空账本或终态（done / abandoned）返回空字符串 ""；
 * - 单字段上限 300 字符，最多展示最近 3 条 tried，总长硬上限 1600 字符。
 */
export function renderLedgerSnapshot(state) {
  if (!state || typeof state !== "object" || isLedgerStateEmpty(state)) return "";
  const phaseNorm = String(state.phase || "").trim().toLowerCase();
  if (TERMINAL_PHASES.has(phaseNorm)) return "";

  const lines = ["[Session Ledger Snapshot]"];
  if (state.goal) lines.push(`Goal: ${clipField(state.goal, 300)}`);
  if (state.phase) lines.push(`Phase: ${clipField(state.phase, 300)}`);
  if (state.next) lines.push(`Next: ${clipField(state.next, 300)}`);

  const tried = Array.isArray(state.tried) ? state.tried.slice(-3) : [];
  if (tried.length > 0) {
    lines.push("Recent tried:");
    for (const item of tried) {
      lines.push(`- ${clipField(item, 300)}`);
    }
  }

  const artEntries = state.artifacts && typeof state.artifacts === "object"
    ? Object.entries(state.artifacts)
    : [];
  if (artEntries.length > 0) {
    const shown = artEntries.slice(-4).map(([k, v]) => `${clipField(k, 64)}=${clipField(v, 120)}`);
    lines.push(`Artifacts (${artEntries.length}): ${clipField(shown.join("; "), 300)}`);
  }

  const events = Array.isArray(state.events) ? state.events.slice(-2) : [];
  if (events.length > 0) {
    lines.push("Recent events:");
    for (const ev of events) {
      const kind = ev?.kind ? `[${ev.kind}] ` : "";
      lines.push(`- ${clipField(kind + (ev?.text || ""), 300)}`);
    }
  }

  const joined = lines.join("\n");
  if (joined.length <= 1600) return joined;
  return joined.slice(0, 1599) + "…";
}

/**
 * 预算自适应读取：保证返回严格合法的 JSON 字符串且长度 <= budgetChars，
 * 渐进裁剪顺序：events（先取尾部 MAX_EVENT_TAIL 再逐级缩减） -> tried -> artifacts -> 文本字段，
 * 并在输出对象中记录 truncated 统计计数。
 */
export function fitLedgerRead(state, budgetChars = 90_000) {
  const budget = Math.max(32, Number.isFinite(Number(budgetChars)) ? Math.floor(Number(budgetChars)) : 90_000);
  const src = state && typeof state === "object" ? state : createEmptyLedgerState();
  const fullEvents = Array.isArray(src.events) ? src.events : [];
  const fullTried = Array.isArray(src.tried) ? src.tried : [];
  const fullArtEntries = src.artifacts && typeof src.artifacts === "object" ? Object.entries(src.artifacts) : [];

  let keptEvents = fullEvents.slice(-MAX_EVENT_TAIL);
  let keptTried = [...fullTried];
  let keptArts = [...fullArtEntries];
  let goal = String(src.goal || "");
  let phase = String(src.phase || "");
  let next = String(src.next || "");
  let truncatedFields = 0;

  const serializeCurrent = () => {
    const droppedEvents = fullEvents.length - keptEvents.length;
    const droppedTried = fullTried.length - keptTried.length;
    const droppedArtifacts = fullArtEntries.length - keptArts.length;
    const hasTrunc = droppedEvents > 0 || droppedTried > 0 || droppedArtifacts > 0 || truncatedFields > 0;
    const obj = {
      schema: src.schema ?? SCHEMA_VERSION,
      goal,
      phase,
      next,
      tried: keptTried,
      artifacts: Object.fromEntries(keptArts),
      events: keptEvents,
      created_at: src.created_at ?? null,
      last_progress_at: src.last_progress_at ?? null,
      finished_at: src.finished_at ?? null,
      ...(hasTrunc ? {
        truncated: {
          events: droppedEvents,
          tried: droppedTried,
          artifacts: droppedArtifacts,
          fields: truncatedFields,
        },
      } : {}),
    };
    return JSON.stringify(obj);
  };

  let out = serializeCurrent();
  if (out.length <= budget) return out;

  // 1) 渐进裁剪最旧 events
  while (keptEvents.length > 0 && out.length > budget) {
    const drop = Math.max(1, Math.ceil(keptEvents.length / 2));
    keptEvents = keptEvents.slice(drop);
    out = serializeCurrent();
  }
  if (out.length <= budget) return out;

  // 2) 渐进裁剪最旧 tried
  while (keptTried.length > 0 && out.length > budget) {
    const drop = Math.max(1, Math.ceil(keptTried.length / 2));
    keptTried = keptTried.slice(drop);
    out = serializeCurrent();
  }
  if (out.length <= budget) return out;

  // 3) 渐进裁剪最旧 artifacts
  while (keptArts.length > 0 && out.length > budget) {
    const drop = Math.max(1, Math.ceil(keptArts.length / 2));
    keptArts = keptArts.slice(drop);
    out = serializeCurrent();
  }
  if (out.length <= budget) return out;

  // 4) 渐进缩短文本字段（next / goal / phase）
  const trimCaps = [1000, 500, 200, 80, 32, 0];
  for (const cap of trimCaps) {
    let trimmedNow = 0;
    const shorten = (s) => {
      if (s.length <= cap) return s;
      trimmedNow += 1;
      return cap > 1 ? s.slice(0, cap - 1) + "…" : "";
    };
    const nextGoal = shorten(goal);
    const nextNext = shorten(next);
    const nextPhase = shorten(phase);
    if (trimmedNow > 0) {
      goal = nextGoal;
      next = nextNext;
      phase = nextPhase;
      truncatedFields = Math.max(truncatedFields, trimmedNow);
      out = serializeCurrent();
      if (out.length <= budget) return out;
    }
  }

  // 5) 极小预算兜底：仍保证合法 JSON
  const minimal = JSON.stringify({
    schema: SCHEMA_VERSION,
    truncated: {
      events: fullEvents.length,
      tried: fullTried.length,
      artifacts: fullArtEntries.length,
      fields: Math.max(1, truncatedFields),
    },
  });
  if (minimal.length <= budget) return minimal;
  return JSON.stringify({schema: SCHEMA_VERSION, truncated: true});
}

/** 校验账本访问令牌：子代理永远 fail-closed 拒绝，主会话须恒定时间比对令牌一致。 */
export function verifyLedgerToken(expectedToken, providedToken, isSubagent = false) {
  if (isSubagent) {
    throw new LedgerAccessDenied("Subagents are not permitted to access or mutate parent session ledger");
  }
  if (typeof expectedToken !== "string" || expectedToken.length < 16) {
    throw new LedgerAccessDenied("Session ledger token guard is not initialized");
  }
  if (typeof providedToken !== "string" || providedToken.length === 0) {
    throw new LedgerAccessDenied("Missing session ledger token");
  }
  const a = Buffer.from(expectedToken, "utf8");
  const b = Buffer.from(providedToken, "utf8");
  if (a.length !== b.length || !crypto.timingSafeEqual(a, b)) {
    throw new LedgerAccessDenied("Invalid session ledger token");
  }
  return true;
}

/** 创建会话级账本访问令牌守卫（32 字节随机 hex，默认拒绝子代理）。 */
export function createLedgerTokenGuard({token} = {}) {
  const expectedToken = (typeof token === "string" && token.length >= 16)
    ? token
    : crypto.randomBytes(32).toString("hex");
  return Object.freeze({
    token: expectedToken,
    verify(providedToken, isSubagent = false) {
      return verifyLedgerToken(expectedToken, providedToken, isSubagent);
    },
  });
}
