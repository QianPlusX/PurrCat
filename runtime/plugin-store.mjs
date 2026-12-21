import fs from "node:fs/promises";
import path from "node:path";
import {randomUUID} from "node:crypto";
import {writeJsonAtomicFsync, writeTextAtomicFsync} from "./fs-atomic.mjs";

export {writeJsonAtomicFsync, writeTextAtomicFsync};

export const SEMVER_CORE_RE = /^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$/;

export function parseSemver(raw) {
  const m = SEMVER_CORE_RE.exec(String(raw || "").trim());
  if (!m) return null;
  return {
    major: Number(m[1]),
    minor: Number(m[2]),
    patch: Number(m[3]),
    pre: m[4] ? m[4].split(".") : [],
  };
}

export function compareSemver(a, b) {
  const pa = typeof a === "string" ? parseSemver(a) : a;
  const pb = typeof b === "string" ? parseSemver(b) : b;
  if (!pa || !pb) return 0;
  for (const field of ["major", "minor", "patch"]) {
    if (pa[field] !== pb[field]) return pa[field] - pb[field];
  }
  if (!pa.pre.length && !pb.pre.length) return 0;
  if (!pa.pre.length) return 1;
  if (!pb.pre.length) return -1;
  const len = Math.max(pa.pre.length, pb.pre.length);
  for (let i = 0; i < len; i++) {
    const x = pa.pre[i];
    const y = pb.pre[i];
    if (x === undefined) return -1;
    if (y === undefined) return 1;
    if (x === y) continue;
    const nx = /^\d+$/.test(x);
    const ny = /^\d+$/.test(y);
    if (nx && ny) return Number(x) - Number(y);
    if (nx) return -1;
    if (ny) return 1;
    return x < y ? -1 : 1;
  }
  return 0;
}

/**
 * 严格 SemVer 范围求值：支持 `>=1.0.0 <2.0.0`、`^1.0.0`、`~1.2.0`、`1.0.0`、`*` 及 `||` 分支。
 * 彻底替代脆弱的 `.includes("1.")` 子串匹配。
 */
export function satisfiesSemverRange(version, range) {
  const ver = parseSemver(version);
  if (!ver) return false;
  const text = String(range || "").trim();
  if (!text) return false;
  const branches = text.split("||").map(s => s.trim()).filter(Boolean);
  if (!branches.length) return false;

  for (const branch of branches) {
    const tokens = branch.split(/[\s,]+/).filter(Boolean);
    if (!tokens.length) continue;
    let allMatch = true;
    for (const tok of tokens) {
      if (tok === "*" || tok === "x" || tok === "X") continue;
      const m = /^(>=|<=|>|<|=|\^|~)?(.+)$/.exec(tok);
      if (!m) { allMatch = false; break; }
      const op = m[1] || "=";
      const target = parseSemver(m[2]);
      if (!target) { allMatch = false; break; }
      const cmp = compareSemver(ver, target);
      if (op === ">=") { if (cmp < 0) { allMatch = false; break; } }
      else if (op === "<=") { if (cmp > 0) { allMatch = false; break; } }
      else if (op === ">") { if (cmp <= 0) { allMatch = false; break; } }
      else if (op === "<") { if (cmp >= 0) { allMatch = false; break; } }
      else if (op === "=") { if (cmp !== 0) { allMatch = false; break; } }
      else if (op === "^") {
        const upper = target.major > 0
          ? {major: target.major + 1, minor: 0, patch: 0, pre: []}
          : target.minor > 0
            ? {major: 0, minor: target.minor + 1, patch: 0, pre: []}
            : {major: 0, minor: 0, patch: target.patch + 1, pre: []};
        if (cmp < 0 || compareSemver(ver, upper) >= 0) { allMatch = false; break; }
      } else if (op === "~") {
        const upper = {major: target.major, minor: target.minor + 1, patch: 0, pre: []};
        if (cmp < 0 || compareSemver(ver, upper) >= 0) { allMatch = false; break; }
      } else {
        allMatch = false;
        break;
      }
    }
    if (allMatch) return true;
  }
  return false;
}

/** 损坏状态文件备份（容错：目标缺失或不可读时不阻塞后续 saveState）。 */
export async function preserveDamagedStateSafe(file) {
  try {
    const original = await fs.readFile(file);
    await fs.writeFile(`${file}.damaged-${randomUUID()}`, original, {flag: "wx", mode: 0o600});
    return true;
  } catch {
    return false;
  }
}

/**
 * 启动期孤儿目录自愈：
 * - 清理上次中途崩毁遗留的 `.<id>.stage-*` / `.<id>.rollback-*` 暂存目录；
 * - 若 `.<id>.bak-*` 存在且正式目录 `<id>` 丢失，自动将最新备份还原为 `<id>`，避免插件神秘消失。
 */
export async function recoverInterruptedSwaps(pluginsRoot) {
  const entries = await fs.readdir(pluginsRoot, {withFileTypes: true}).catch(() => []);
  const restored = [];
  const cleaned = [];
  const backupsById = new Map();

  for (const ent of entries) {
    if (!ent.name.startsWith(".")) continue;
    const full = path.join(pluginsRoot, ent.name);
    if (/^\.[a-z0-9][a-z0-9._-]{1,63}\.(?:stage|rollback)-[a-f0-9-]+$/i.test(ent.name)) {
      await fs.rm(full, {recursive: true, force: true}).catch(() => {});
      cleaned.push(ent.name);
      continue;
    }
    const bakMatch = /^\.([a-z0-9][a-z0-9._-]{1,63})\.bak-[a-f0-9-]+$/i.exec(ent.name);
    if (bakMatch && ent.isDirectory()) {
      const id = bakMatch[1];
      const st = await fs.stat(full).catch(() => null);
      const list = backupsById.get(id) || [];
      list.push({name: ent.name, full, mtimeMs: st?.mtimeMs || 0});
      backupsById.set(id, list);
    }
  }

  for (const [id, list] of backupsById.entries()) {
    list.sort((a, b) => b.mtimeMs - a.mtimeMs);
    const liveDir = path.join(pluginsRoot, id);
    const hasLive = await fs.stat(liveDir).then(s => s.isDirectory()).catch(() => false);
    if (!hasLive && list.length > 0) {
      const latest = list.shift();
      try {
        await fs.rename(latest.full, liveDir);
        restored.push(id);
      } catch {
        // 无法恢复时保留备份供人工排查
      }
    }
    for (const stale of list) {
      await fs.rm(stale.full, {recursive: true, force: true}).catch(() => {});
      cleaned.push(stale.name);
    }
  }
  return {restored, cleaned};
}

/**
 * 启动循环熔断哨兵：
 * 若宿主在激活用户插件期间连续崩溃 >= 2 次（5 分钟窗口内），下次启动自动进入安全模式。
 */
export class BootLoopSentinel {
  constructor(filePath, {threshold = 2, windowMs = 5 * 60 * 1000} = {}) {
    this.filePath = filePath;
    this.threshold = threshold;
    this.windowMs = windowMs;
  }

  async beginBoot() {
    const now = Date.now();
    let prev = null;
    try {
      prev = JSON.parse(await fs.readFile(this.filePath, "utf8"));
    } catch {}
    const recentCount = (prev && prev.inProgress && now - Number(prev.startedAt || 0) <= this.windowMs)
      ? Number(prev.crashCount || 0) + 1
      : 0;
    const tripSafeMode = recentCount >= this.threshold;
    await writeJsonAtomicFsync(this.filePath, {
      inProgress: !tripSafeMode,
      startedAt: now,
      crashCount: tripSafeMode ? 0 : recentCount,
      trippedAt: tripSafeMode ? now : null,
    }).catch(() => {});
    return {tripSafeMode, consecutiveCrashes: recentCount};
  }

  async finishBoot() {
    await fs.rm(this.filePath, {force: true}).catch(() => {});
  }
}

/** 插件数据与配置事务快照（配合源码升级失败/手动回滚时无损恢复状态）。 */
export async function capturePluginDataSnapshot(pluginId, {dataRoot, configRoot}) {
  const readRaw = async file => {
    try { return await fs.readFile(file, "utf8"); }
    catch (err) { if (err?.code === "ENOENT") return null; throw err; }
  };
  return {
    dataFile: path.join(dataRoot, `${pluginId}.json`),
    configFile: path.join(configRoot, `${pluginId}.json`),
    dataRaw: await readRaw(path.join(dataRoot, `${pluginId}.json`)),
    configRaw: await readRaw(path.join(configRoot, `${pluginId}.json`)),
  };
}

export async function restorePluginDataSnapshot(snap) {
  if (!snap) return;
  for (const [file, raw] of [[snap.dataFile, snap.dataRaw], [snap.configFile, snap.configRaw]]) {
    if (raw === null) {
      await fs.rm(file, {force: true}).catch(() => {});
    } else {
      await writeTextAtomicFsync(file, raw, 0o600).catch(() => {});
    }
  }
}

/** 独立每插件错误熔断器（滑动窗口统计错误并在阈值触发自动隔离）。 */
export class PluginCircuitBreaker {
  constructor({maxFailures = 8, windowMs = 60_000, cooldownMs = 30_000} = {}) {
    this.maxFailures = maxFailures;
    this.windowMs = windowMs;
    this.cooldownMs = cooldownMs;
    this.records = new Map();
  }

  recordSuccess(pluginId) {
    const st = this.records.get(pluginId);
    if (!st) return;
    st.failures = st.failures.filter(ts => Date.now() - ts <= this.windowMs);
    if (st.openUntil && Date.now() >= st.openUntil) {
      st.openUntil = 0;
      st.failures = [];
    }
  }

  recordFailure(pluginId) {
    const now = Date.now();
    const st = this.records.get(pluginId) || {failures: [], openUntil: 0, trips: 0};
    st.failures = st.failures.filter(ts => now - ts <= this.windowMs);
    st.failures.push(now);
    let tripped = false;
    if (st.failures.length >= this.maxFailures) {
      st.openUntil = now + this.cooldownMs;
      st.trips += 1;
      tripped = true;
    }
    this.records.set(pluginId, st);
    return {tripped, failureCount: st.failures.length, openUntil: st.openUntil, trips: st.trips};
  }

  isOpen(pluginId) {
    const st = this.records.get(pluginId);
    if (!st || !st.openUntil) return false;
    if (Date.now() >= st.openUntil) {
      st.openUntil = 0;
      st.failures = [];
      return false;
    }
    return true;
  }

  reset(pluginId) {
    this.records.delete(pluginId);
  }

  status(pluginId) {
    const st = this.records.get(pluginId);
    if (!st) return {open: false, recentFailures: 0, trips: 0, openUntil: 0};
    const now = Date.now();
    const open = Boolean(st.openUntil && now < st.openUntil);
    return {
      open,
      recentFailures: st.failures.filter(ts => now - ts <= this.windowMs).length,
      trips: st.trips,
      openUntil: open ? st.openUntil : 0,
    };
  }
}
