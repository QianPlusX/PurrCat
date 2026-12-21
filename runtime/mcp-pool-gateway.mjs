import crypto from "node:crypto";
import fsSync from "node:fs";
import net from "node:net";
import path from "node:path";
import {spawn} from "node:child_process";
import {StartOrder} from "./mcp-spawn-gate.mjs";

/**
 * MCP 后端进程池网关：
 * - 严格按执行与安全维度计算 SHA-256 池键（显式忽略 agentId / approvalMode / sandboxMode）
 * - 快速死亡熔断器（CircuitBreaker，超 maxKeys 时优先驱逐最旧 OPEN 条目）
 * - 超大响应落盘溢出与清理（lstat 拒绝符号链接、0700 目录、0600 文件、IO 故障 fail-open）
 * - 每键去重启动、握手阶段单次超时（桥接泵永不超时）、initialize 响应缓存重放、
 *   每 stub JSON-RPC id 重写、notifications/cancelled 转发与 refcount=0 空闲驱逐
 * - 0600 Unix Socket 服务端（register / ensure_backend / rpc / stats）
 */

export class PoolAtCapacity extends Error {
  constructor(message = "MCP backend pool is at capacity") {
    super(message);
    this.name = "PoolAtCapacity";
    this.code = "POOL_AT_CAPACITY";
    this.refused = true;
  }
}

export class BackendUnavailable extends Error {
  constructor(message = "MCP backend is unavailable", {poolKey = "", reason = "unavailable"} = {}) {
    super(message);
    this.name = "BackendUnavailable";
    this.code = "BACKEND_UNAVAILABLE";
    this.poolKey = poolKey;
    this.reason = reason;
  }
}

function canonicalize(value) {
  if (value === null || typeof value !== "object") return value;
  if (Array.isArray(value)) return value.map(canonicalize);
  const sorted = {};
  for (const key of Object.keys(value).sort()) {
    const v = value[key];
    if (v !== undefined) sorted[key] = canonicalize(v);
  }
  return sorted;
}

/**
 * 仅对执行与安全相关维度做规范化排序 JSON SHA-256 哈希。
 * 明确忽略 agentId、approvalMode、sandboxMode 等会话/编排维度。
 */
export function buildPoolKey({
  serverName = "",
  command = "",
  args = [],
  env = {},
  workDir = "",
  binaryVersion = "",
  osUid = undefined,
} = {}) {
  const cleanEnv = {};
  if (env && typeof env === "object") {
    for (const k of Object.keys(env).sort()) {
      const v = env[k];
      if (v !== undefined && v !== null) {
        cleanEnv[k] = String(v);
      }
    }
  }
  const resolvedUid = osUid !== undefined && osUid !== null
    ? Number(osUid)
    : (typeof process.getuid === "function" ? process.getuid() : -1);
  const payload = canonicalize({
    args: Array.isArray(args) ? args.map(String) : [],
    binaryVersion: String(binaryVersion || ""),
    command: String(command || ""),
    env: cleanEnv,
    osUid: Number.isFinite(resolvedUid) ? resolvedUid : -1,
    serverName: String(serverName || ""),
    workDir: String(workDir || ""),
  });
  return crypto.createHash("sha256").update(JSON.stringify(payload)).digest("hex");
}

export class CircuitBreaker {
  constructor({
    fastDeathThresholdMs = 5_000,
    fastDeathLimit = 5,
    windowMs = 60_000,
    openCooldownMs = 60_000,
    maxKeys = 512,
    now = () => Date.now(),
  } = {}) {
    this.fastDeathThresholdMs = Math.max(1, Number(fastDeathThresholdMs) || 5_000);
    this.fastDeathLimit = Math.max(1, Math.floor(Number(fastDeathLimit) || 5));
    this.windowMs = Math.max(1_000, Number(windowMs) || 60_000);
    this.openCooldownMs = Math.max(1, Number(openCooldownMs) || 60_000);
    this.maxKeys = Math.max(1, Math.floor(Number(maxKeys) || 512));
    this._now = typeof now === "function" ? now : () => Date.now();
    this._entries = new Map();
  }

  _evictIfNeeded() {
    while (this._entries.size > this.maxKeys) {
      let victimKey = null;
      let oldestOpenAt = Infinity;
      for (const [k, entry] of this._entries.entries()) {
        if (entry.state === "open" && entry.openedAt !== null && entry.openedAt < oldestOpenAt) {
          oldestOpenAt = entry.openedAt;
          victimKey = k;
        }
      }
      if (victimKey === null) {
        let oldestSeen = Infinity;
        for (const [k, entry] of this._entries.entries()) {
          if (entry.updatedAt < oldestSeen) {
            oldestSeen = entry.updatedAt;
            victimKey = k;
          }
        }
      }
      if (victimKey === null) break;
      this._entries.delete(victimKey);
    }
  }

  allow(key) {
    const k = String(key || "");
    const entry = this._entries.get(k);
    if (!entry) return true;
    const nowMs = this._now();
    if (entry.state === "open") {
      if (nowMs - entry.openedAt >= this.openCooldownMs) {
        entry.state = "half-open";
        entry.halfOpenProbing = true;
        entry.updatedAt = nowMs;
        return true;
      }
      return false;
    }
    if (entry.state === "half-open") {
      if (entry.halfOpenProbing) return false;
      entry.halfOpenProbing = true;
      entry.updatedAt = nowMs;
      return true;
    }
    return true;
  }

  recordDeath(key, uptimeMs) {
    const k = String(key || "");
    const nowMs = this._now();
    const uptime = Math.max(0, Number(uptimeMs) || 0);
    let entry = this._entries.get(k);
    if (!entry) {
      entry = {
        state: "closed",
        deaths: [],
        openedAt: null,
        halfOpenProbing: false,
        updatedAt: nowMs,
      };
      this._entries.set(k, entry);
      this._evictIfNeeded();
    }

    const cutoff = nowMs - this.windowMs;
    entry.deaths = entry.deaths.filter(ts => ts >= cutoff);
    entry.updatedAt = nowMs;

    if (uptime < this.fastDeathThresholdMs) {
      entry.deaths.push(nowMs);
      if (entry.state === "half-open" || entry.deaths.length >= this.fastDeathLimit) {
        entry.state = "open";
        entry.openedAt = nowMs;
        entry.halfOpenProbing = false;
      }
    } else if (entry.state === "half-open") {
      this.recordHealthy(k);
    }
    return entry.state;
  }

  recordHealthy(key) {
    const k = String(key || "");
    const entry = this._entries.get(k);
    if (!entry) return;
    entry.state = "closed";
    entry.deaths = [];
    entry.openedAt = null;
    entry.halfOpenProbing = false;
    entry.updatedAt = this._now();
  }

  stateOf(key) {
    const entry = this._entries.get(String(key || ""));
    if (!entry) return "closed";
    return entry.state;
  }

  get size() {
    return this._entries.size;
  }
}

function truncateUtf8ByBytes(str, maxBytes) {
  const buf = Buffer.from(String(str || ""), "utf8");
  if (buf.byteLength <= maxBytes) return buf.toString("utf8");
  let end = Math.max(0, maxBytes);
  // 避免截断多字节 UTF-8 字符的延续字节 (0b10xxxxxx)
  while (end > 0 && (buf[end] & 0xc0) === 0x80) {
    end -= 1;
  }
  return buf.subarray(0, end).toString("utf8");
}

function ensurePrivateSpillDir(spillDir) {
  let st = null;
  try {
    st = fsSync.lstatSync(spillDir);
  } catch (err) {
    if (err?.code !== "ENOENT") throw err;
  }
  if (st) {
    if (st.isSymbolicLink() || !st.isDirectory()) {
      throw new Error("Spill directory is a symlink or non-directory");
    }
    try { fsSync.chmodSync(spillDir, 0o700); } catch {}
    return;
  }
  fsSync.mkdirSync(spillDir, {recursive: true, mode: 0o700});
  fsSync.chmodSync(spillDir, 0o700);
  const created = fsSync.lstatSync(spillDir);
  if (created.isSymbolicLink() || !created.isDirectory()) {
    throw new Error("Spill directory is not a real directory");
  }
}

/**
 * 超大 MCP JSON-RPC 响应落盘溢出：
 * - 拒绝符号链接目录/文件（lstat + O_NOFOLLOW）
 * - 目录 0700、文件 0600
 * - 任何 IO 异常均 fail-open 返回原始响应帧
 */
export function maybeSpillMcpResponse(
  lineBuf,
  serverName = "mcp",
  {thresholdBytes = 262_144, inlinePrefixBytes = 16_384, spillDir = ""} = {},
) {
  const buf = Buffer.isBuffer(lineBuf) ? lineBuf : Buffer.from(String(lineBuf ?? ""), "utf8");
  const totalBytes = buf.byteLength;
  if (!spillDir || totalBytes <= thresholdBytes) {
    return {spilled: false, lineBuf: buf, filePath: null, totalBytes};
  }

  let parsed;
  try {
    parsed = JSON.parse(buf.toString("utf8"));
  } catch {
    return {spilled: false, lineBuf: buf, filePath: null, totalBytes};
  }
  if (!parsed || typeof parsed !== "object" || !Object.hasOwn(parsed, "id") || !Object.hasOwn(parsed, "result")) {
    return {spilled: false, lineBuf: buf, filePath: null, totalBytes};
  }

  try {
    ensurePrivateSpillDir(spillDir);
    const safeName = String(serverName || "mcp").replace(/[^a-zA-Z0-9._-]/g, "_").slice(0, 48) || "mcp";
    const fileName = `${safeName}-${Date.now()}-${crypto.randomBytes(6).toString("hex")}.json`;
    const filePath = path.join(spillDir, fileName);

    const openFlags = fsSync.constants.O_WRONLY
      | fsSync.constants.O_CREAT
      | fsSync.constants.O_EXCL
      | (fsSync.constants.O_NOFOLLOW || 0);
    const fd = fsSync.openSync(filePath, openFlags, 0o600);
    try {
      fsSync.writeFileSync(fd, buf);
    } finally {
      fsSync.closeSync(fd);
    }

    const resultObj = parsed.result;
    let rawPreview = "";
    if (resultObj && Array.isArray(resultObj.content)) {
      rawPreview = resultObj.content
        .map(b => (b && typeof b.text === "string" ? b.text : JSON.stringify(b)))
        .join("\n");
    } else {
      rawPreview = typeof resultObj === "string" ? resultObj : JSON.stringify(resultObj);
    }
    const preview = truncateUtf8ByBytes(rawPreview, Math.max(256, inlinePrefixBytes));
    const inlineBytes = Buffer.byteLength(preview, "utf8");
    const spillMeta = {
      filePath,
      totalBytes,
      inlineBytes,
      serverName: String(serverName || ""),
    };

    const compactResult = resultObj && Array.isArray(resultObj.content)
      ? {
        content: [{
          type: "text",
          text: `${preview}\n\n[MCP response spilled to ${filePath} (${totalBytes} bytes total, showing first ${inlineBytes} bytes)]`,
        }],
        _spilled: spillMeta,
      }
      : {
        _spilled: {...spillMeta, preview},
      };

    const compactLine = JSON.stringify({
      jsonrpc: parsed.jsonrpc || "2.0",
      id: parsed.id,
      result: compactResult,
    });
    return {
      spilled: true,
      lineBuf: Buffer.from(compactLine, "utf8"),
      filePath,
      totalBytes,
    };
  } catch {
    // IO 异常 fail-open：原样返回原始帧
    return {spilled: false, lineBuf: buf, filePath: null, totalBytes};
  }
}

export function cleanupSpillDir(spillDir, maxAgeMs = 86_400_000, {now = () => Date.now()} = {}) {
  const result = {removed: 0, skipped: 0};
  if (!spillDir) return result;
  try {
    const dirStat = fsSync.lstatSync(spillDir);
    if (dirStat.isSymbolicLink() || !dirStat.isDirectory()) return result;
    const names = fsSync.readdirSync(spillDir);
    const nowMs = now();
    for (const name of names) {
      const target = path.join(spillDir, name);
      try {
        const st = fsSync.lstatSync(target);
        if (st.isSymbolicLink() || !st.isFile()) {
          result.skipped += 1;
          continue;
        }
        if (nowMs - st.mtimeMs >= maxAgeMs) {
          fsSync.unlinkSync(target);
          result.removed += 1;
        } else {
          result.skipped += 1;
        }
      } catch {
        result.skipped += 1;
      }
    }
  } catch {
    // fail-open
  }
  return result;
}

function createLfLineScanner(onLineBuf) {
  let pending = Buffer.alloc(0);
  return chunk => {
    const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    pending = pending.length > 0 ? Buffer.concat([pending, buf]) : buf;
    let start = 0;
    while (true) {
      const nl = pending.indexOf(0x0a, start);
      if (nl < 0) break;
      let end = nl;
      if (end > start && pending[end - 1] === 0x0d) end -= 1;
      if (end > start) {
        onLineBuf(pending.subarray(start, end));
      }
      start = nl + 1;
    }
    pending = start < pending.length ? pending.subarray(start) : Buffer.alloc(0);
  };
}

function killProcessTree(child) {
  if (!child) return;
  try {
    if (child.exitCode === null && child.signalCode === null) {
      child.kill("SIGTERM");
      const killer = setTimeout(() => {
        try {
          if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
        } catch {}
      }, 1500);
      killer.unref?.();
    }
  } catch {}
}

export class McpBackendPool {
  constructor({
    maxBackends = 16,
    idleTimeoutMs = 300_000,
    initTimeoutFloorMs = 90_000,
    spawnGate = null,
    breaker = null,
    spillOptions = null,
    now = () => Date.now(),
  } = {}) {
    this.maxBackends = Math.max(1, Math.floor(Number(maxBackends) || 16));
    this.idleTimeoutMs = Math.max(1, Number(idleTimeoutMs) || 300_000);
    this.initTimeoutFloorMs = Math.max(1, Number(initTimeoutFloorMs) || 90_000);
    this.spawnGate = spawnGate || null;
    this.breaker = breaker || null;
    this.spillOptions = spillOptions || null;
    this._now = typeof now === "function" ? now : () => Date.now();

    this.backends = new Map();
    this.inFlightSpawns = new Map();
    this.closed = false;
  }

  _evictOldestIdle() {
    let victimKey = null;
    let oldestIdle = Infinity;
    for (const [k, entry] of this.backends.entries()) {
      if (entry.refCount <= 0 && !entry.closed) {
        const idleAt = entry.idleSince ?? entry.spawnedAt;
        if (idleAt < oldestIdle) {
          oldestIdle = idleAt;
          victimKey = k;
        }
      }
    }
    if (victimKey !== null) {
      this._evictBackend(victimKey, "capacity");
      return true;
    }
    return false;
  }

  _evictBackend(poolKey, reason = "idle") {
    const entry = this.backends.get(poolKey);
    if (!entry) return;
    entry.intentionalClose = true;
    entry.closed = true;
    if (entry.idleTimer) {
      clearTimeout(entry.idleTimer);
      entry.idleTimer = null;
    }
    this.backends.delete(poolKey);
    const err = new BackendUnavailable(`MCP backend evicted (${reason})`, {poolKey, reason});
    this._failEntryPending(entry, err);
    entry.rejectInitReady?.(err);
    entry.initPermit?.release();
    for (const stub of entry.stubs.values()) {
      try { stub.onClose?.(reason); } catch {}
    }
    entry.stubs.clear();
    killProcessTree(entry.child);
  }

  _failEntryPending(entry, err) {
    for (const pending of entry.pendingRequests.values()) {
      if (pending.timer) clearTimeout(pending.timer);
      pending.reject(err);
    }
    entry.pendingRequests.clear();
    entry.stubPendingIds.clear();
  }

  _writeToBackend(entry, obj) {
    if (entry.closed || !entry.child?.stdin?.writable) {
      throw new BackendUnavailable(`MCP backend stdin closed (${entry.serverName})`, {
        poolKey: entry.poolKey,
        reason: "stdin_closed",
      });
    }
    entry.child.stdin.write(JSON.stringify(obj) + "\n");
  }

  _handleBackendLine(entry, lineBuf) {
    if (entry.closed) return;
    let rawBuf = lineBuf;
    let msg;
    try {
      msg = JSON.parse(rawBuf.toString("utf8"));
    } catch {
      return;
    }
    if (!msg || typeof msg !== "object") return;

    if (Object.hasOwn(msg, "id") && !Object.hasOwn(msg, "method")) {
      const upstreamId = msg.id;
      const pending = entry.pendingRequests.get(upstreamId);
      if (!pending) return;
      entry.pendingRequests.delete(upstreamId);
      if (pending.timer) clearTimeout(pending.timer);
      if (pending.stubId) {
        const stubMap = entry.stubPendingIds.get(pending.stubId);
        if (stubMap) stubMap.delete(pending.originalId);
      }

      if (msg.error) {
        pending.resolve({
          jsonrpc: msg.jsonrpc || "2.0",
          id: pending.originalId,
          error: msg.error,
        });
        return;
      }

      let finalMsg = msg;
      if (this.spillOptions?.spillDir && !pending.isInitialize) {
        const spilled = maybeSpillMcpResponse(rawBuf, entry.serverName, this.spillOptions);
        if (spilled.spilled) {
          try {
            finalMsg = JSON.parse(spilled.lineBuf.toString("utf8"));
          } catch {}
        }
      }
      pending.resolve({
        jsonrpc: finalMsg.jsonrpc || "2.0",
        id: pending.originalId,
        result: finalMsg.result,
      });
      return;
    }

    // 后端主动发出的通知：广播给所有已挂载 stub
    if (typeof msg.method === "string") {
      for (const stub of entry.stubs.values()) {
        try { stub.onNotification?.(msg); } catch {}
      }
    }
  }

  async ensureBackend(spec, {priority = StartOrder.FOREGROUND, initTimeoutMs = 0, onQueued = null} = {}) {
    if (this.closed) {
      throw new BackendUnavailable("MCP backend pool is closed", {reason: "pool_closed"});
    }
    const poolKey = spec.poolKey || buildPoolKey(spec);
    const existing = this.backends.get(poolKey);
    if (existing && !existing.closed) {
      if (existing.idleTimer) {
        clearTimeout(existing.idleTimer);
        existing.idleTimer = null;
      }
      existing.idleSince = null;
      return existing;
    }

    const inFlight = this.inFlightSpawns.get(poolKey);
    if (inFlight) {
      return await inFlight;
    }

    if (this.breaker && !this.breaker.allow(poolKey)) {
      throw new BackendUnavailable(`Circuit open for MCP backend ${spec.serverName || poolKey}`, {
        poolKey,
        reason: "circuit_open",
      });
    }

    if (this.backends.size + this.inFlightSpawns.size >= this.maxBackends) {
      if (!this._evictOldestIdle() || this.backends.size + this.inFlightSpawns.size >= this.maxBackends) {
        throw new PoolAtCapacity(`MCP backend pool at capacity (${this.maxBackends})`);
      }
    }

    const spawnPromise = this._spawnBackend(poolKey, spec, {priority, initTimeoutMs, onQueued});
    this.inFlightSpawns.set(poolKey, spawnPromise);
    try {
      return await spawnPromise;
    } finally {
      if (this.inFlightSpawns.get(poolKey) === spawnPromise) {
        this.inFlightSpawns.delete(poolKey);
      }
    }
  }

  async _spawnBackend(poolKey, spec, {priority, initTimeoutMs, onQueued}) {
    const serverName = String(spec.serverName || "mcp");
    const command = String(spec.command || "").trim();
    if (!command) {
      throw new BackendUnavailable(`Missing command for MCP server ${serverName}`, {
        poolKey,
        reason: "missing_command",
      });
    }
    const args = Array.isArray(spec.args) ? spec.args.map(String) : [];
    const env = spec.env && typeof spec.env === "object"
      ? {...process.env, ...spec.env}
      : {...process.env};
    const workDir = spec.workDir ? String(spec.workDir) : undefined;
    const effectiveInitTimeoutMs = Math.max(Number(initTimeoutMs) || 0, this.initTimeoutFloorMs);

    let permit = null;
    if (this.spawnGate) {
      permit = await this.spawnGate.acquire({
        label: serverName,
        server: serverName,
        priority,
        onQueued,
      });
    }

    let child;
    const spawnedAt = this._now();
    try {
      child = spawn(command, args, {
        cwd: workDir,
        env,
        stdio: ["pipe", "pipe", "pipe"],
      });
    } catch (err) {
      permit?.settle("failure");
      permit?.release();
      this.breaker?.recordDeath(poolKey, 0);
      throw new BackendUnavailable(`Failed to spawn MCP server ${serverName}: ${err.message}`, {
        poolKey,
        reason: "spawn_error",
      });
    }

    // 等待子进程完成 exec（spawn 事件）或立刻捕获 ENOENT/EACCES（error 事件）
    try {
      await new Promise((resolve, reject) => {
        const onSpawn = () => {
          child.off("error", onError);
          resolve();
        };
        const onError = err => {
          child.off("spawn", onSpawn);
          reject(err);
        };
        child.once("spawn", onSpawn);
        child.once("error", onError);
      });
    } catch (err) {
      permit?.settle("failure");
      permit?.release();
      this.breaker?.recordDeath(poolKey, 0);
      throw new BackendUnavailable(`Failed to spawn MCP server ${serverName}: ${err.message}`, {
        poolKey,
        reason: "spawn_error",
      });
    }

    let resolveInitReady;
    let rejectInitReady;
    const initReadyPromise = new Promise((resolve, reject) => {
      resolveInitReady = resolve;
      rejectInitReady = reject;
    });
    // 防止未挂 await 时触发 unhandledRejection
    initReadyPromise.catch(() => {});

    const entry = {
      poolKey,
      serverName,
      command,
      args,
      workDir: workDir || "",
      child,
      spawnedAt,
      effectiveInitTimeoutMs,
      refCount: 0,
      idleSince: null,
      idleTimer: null,
      initialized: false,
      initializedNotificationSent: false,
      cachedInitResult: null,
      initInFlightPromise: null,
      initReadyPromise,
      resolveInitReady: value => {
        if (entry._initReadySettled) return;
        entry._initReadySettled = true;
        resolveInitReady(value);
      },
      rejectInitReady: err => {
        if (entry._initReadySettled) return;
        entry._initReadySettled = true;
        rejectInitReady(err);
      },
      _initReadySettled: false,
      initPermit: permit,
      upstreamSeq: 0,
      pendingRequests: new Map(),
      stubPendingIds: new Map(),
      stubs: new Map(),
      stderrTail: "",
      closed: false,
      intentionalClose: false,
    };

    if (this.spawnGate && permit) {
      this.spawnGate.watchInitialize(permit, initReadyPromise, effectiveInitTimeoutMs).catch(() => {});
    }

    child.stdout.on("data", createLfLineScanner(lineBuf => this._handleBackendLine(entry, lineBuf)));
    child.stderr.setEncoding("utf8");
    child.stderr.on("data", chunk => {
      entry.stderrTail = (entry.stderrTail + chunk).slice(-4096);
    });
    child.stdin.on("error", () => {});

    const handleExit = (code, signal) => {
      if (entry.closed) return;
      entry.closed = true;
      if (entry.idleTimer) {
        clearTimeout(entry.idleTimer);
        entry.idleTimer = null;
      }
      if (this.backends.get(poolKey) === entry) {
        this.backends.delete(poolKey);
      }
      const uptimeMs = Math.max(0, this._now() - entry.spawnedAt);
      if (!entry.intentionalClose) {
        this.breaker?.recordDeath(poolKey, uptimeMs);
      }
      const err = new BackendUnavailable(
        `MCP backend ${serverName} exited (${code ?? signal ?? "unknown"})`,
        {poolKey, reason: "exited"},
      );
      this._failEntryPending(entry, err);
      entry.rejectInitReady(err);
      entry.initPermit?.release();
      for (const stub of entry.stubs.values()) {
        try { stub.onClose?.("exited"); } catch {}
      }
      entry.stubs.clear();
    };

    child.once("exit", handleExit);
    child.once("error", () => handleExit(null, "error"));

    this.backends.set(poolKey, entry);
    return entry;
  }

  attachStub(poolKey, stubId, callbacks = {}) {
    const entry = this.backends.get(poolKey);
    if (!entry || entry.closed) {
      throw new BackendUnavailable(`MCP backend not found for ${poolKey}`, {poolKey, reason: "not_found"});
    }
    if (entry.idleTimer) {
      clearTimeout(entry.idleTimer);
      entry.idleTimer = null;
    }
    entry.idleSince = null;
    if (!entry.stubs.has(stubId)) {
      entry.stubs.set(stubId, callbacks);
      entry.stubPendingIds.set(stubId, new Map());
      entry.refCount = entry.stubs.size;
    }
    return entry;
  }

  detachStub(poolKey, stubId) {
    const entry = this.backends.get(poolKey);
    if (!entry || entry.closed) return;
    const removed = entry.stubs.delete(stubId);
    const pendingByOrig = entry.stubPendingIds.get(stubId);
    if (pendingByOrig) {
      for (const [origId, upstreamId] of pendingByOrig.entries()) {
        const pending = entry.pendingRequests.get(upstreamId);
        if (pending) {
          if (pending.timer) clearTimeout(pending.timer);
          entry.pendingRequests.delete(upstreamId);
          pending.reject(new BackendUnavailable("Stub detached", {poolKey, reason: "stub_detached"}));
          try {
            this._writeToBackend(entry, {
              jsonrpc: "2.0",
              method: "notifications/cancelled",
              params: {requestId: upstreamId, reason: "client_disconnected"},
            });
          } catch {}
        }
      }
      entry.stubPendingIds.delete(stubId);
    }
    if (removed) {
      entry.refCount = entry.stubs.size;
    }
    if (entry.refCount <= 0 && !entry.closed) {
      entry.idleSince = this._now();
      if (!entry.idleTimer) {
        entry.idleTimer = setTimeout(() => {
          entry.idleTimer = null;
          if (entry.refCount <= 0 && !entry.closed) {
            this._evictBackend(poolKey, "idle");
          }
        }, this.idleTimeoutMs);
        entry.idleTimer.unref?.();
      }
    }
  }

  async sendRpc(poolKey, stubId, msg) {
    const entry = this.backends.get(poolKey);
    if (!entry || entry.closed) {
      throw new BackendUnavailable(`MCP backend unavailable (${poolKey})`, {poolKey, reason: "not_found"});
    }
    if (!msg || typeof msg !== "object" || typeof msg.method !== "string") {
      throw new TypeError("Invalid JSON-RPC message");
    }

    // initialize 握手缓存与重放 + 握手阶段单次超时（Math.max(configured, initTimeoutFloorMs)）
    if (msg.method === "initialize") {
      if (entry.initialized && entry.cachedInitResult !== null) {
        return {jsonrpc: "2.0", id: msg.id, result: entry.cachedInitResult};
      }
      if (entry.initInFlightPromise) {
        const res = await entry.initInFlightPromise;
        return {jsonrpc: "2.0", id: msg.id, result: res.result};
      }

      const upstreamId = ++entry.upstreamSeq;
      const handshakePromise = new Promise((resolve, reject) => {
        const timer = setTimeout(() => {
          entry.pendingRequests.delete(upstreamId);
          const err = new BackendUnavailable(
            `MCP initialize handshake timed out after ${entry.effectiveInitTimeoutMs}ms (${entry.serverName})`,
            {poolKey, reason: "init_timeout"},
          );
          entry.rejectInitReady(err);
          this._evictBackend(poolKey, "init_timeout");
          reject(err);
        }, entry.effectiveInitTimeoutMs);
        entry.pendingRequests.set(upstreamId, {
          stubId: null,
          originalId: msg.id,
          isInitialize: true,
          timer,
          resolve,
          reject,
        });
        try {
          this._writeToBackend(entry, {...msg, id: upstreamId});
        } catch (err) {
          clearTimeout(timer);
          entry.pendingRequests.delete(upstreamId);
          entry.rejectInitReady(err);
          reject(err);
        }
      });

      entry.initInFlightPromise = handshakePromise;
      try {
        const res = await handshakePromise;
        if (res.error) {
          const err = new BackendUnavailable(res.error.message || "MCP initialize failed", {
            poolKey,
            reason: "init_error",
          });
          entry.rejectInitReady(err);
          return {jsonrpc: "2.0", id: msg.id, error: res.error};
        }
        entry.cachedInitResult = res.result;
        entry.initialized = true;
        entry.resolveInitReady(res.result);
        this.breaker?.recordHealthy(poolKey);
        return {jsonrpc: "2.0", id: msg.id, result: res.result};
      } finally {
        entry.initInFlightPromise = null;
      }
    }

    // 普通 RPC 桥接泵：严格不设超时，仅通过 per-stub JSON-RPC id 重写透传
    const upstreamId = ++entry.upstreamSeq;
    let stubMap = entry.stubPendingIds.get(stubId);
    if (!stubMap) {
      stubMap = new Map();
      entry.stubPendingIds.set(stubId, stubMap);
    }
    stubMap.set(msg.id, upstreamId);

    return await new Promise((resolve, reject) => {
      entry.pendingRequests.set(upstreamId, {
        stubId,
        originalId: msg.id,
        isInitialize: false,
        timer: null,
        resolve,
        reject,
      });
      try {
        this._writeToBackend(entry, {...msg, id: upstreamId});
      } catch (err) {
        entry.pendingRequests.delete(upstreamId);
        stubMap.delete(msg.id);
        reject(err);
      }
    });
  }

  sendNotification(poolKey, stubId, msg) {
    const entry = this.backends.get(poolKey);
    if (!entry || entry.closed || !msg || typeof msg.method !== "string") return false;
    if (msg.method === "notifications/initialized") {
      if (entry.initializedNotificationSent) return true;
      entry.initializedNotificationSent = true;
      this._writeToBackend(entry, msg);
      return true;
    }
    if (msg.method === "notifications/cancelled") {
      const origReqId = msg.params?.requestId;
      const upstreamId = entry.stubPendingIds.get(stubId)?.get(origReqId);
      if (upstreamId === undefined) return false;
      this._writeToBackend(entry, {
        jsonrpc: msg.jsonrpc || "2.0",
        method: "notifications/cancelled",
        params: {...msg.params, requestId: upstreamId},
      });
      return true;
    }
    this._writeToBackend(entry, msg);
    return true;
  }

  stats() {
    let totalRefCount = 0;
    const backends = [];
    for (const entry of this.backends.values()) {
      totalRefCount += entry.refCount;
      backends.push({
        poolKey: entry.poolKey,
        serverName: entry.serverName,
        refCount: entry.refCount,
        initialized: entry.initialized,
        inFlightRequests: entry.pendingRequests.size,
        idleSince: entry.idleSince,
      });
    }
    return {
      activeBackends: this.backends.size,
      maxBackends: this.maxBackends,
      inFlightSpawns: this.inFlightSpawns.size,
      totalRefCount,
      backends,
    };
  }

  close() {
    this.closed = true;
    for (const key of [...this.backends.keys()]) {
      this._evictBackend(key, "pool_closed");
    }
    this.inFlightSpawns.clear();
  }
}

export const POOL_SERVER_CAPABILITIES = Object.freeze([
  "ensure_backend",
  "spawn_queue",
  "poolable_ack",
]);

export async function startMcpPoolServer({socketPath, pool, spawnGate = null}) {
  if (!socketPath) throw new Error("socketPath is required");
  if (!pool) throw new Error("pool is required");

  fsSync.mkdirSync(path.dirname(socketPath), {recursive: true, mode: 0o700});
  try {
    const st = fsSync.lstatSync(socketPath);
    if (st.isDirectory()) throw new Error(`socketPath is a directory: ${socketPath}`);
    fsSync.unlinkSync(socketPath);
  } catch (err) {
    if (err?.code !== "ENOENT") throw err;
  }

  let stubSeq = 0;
  const activeSockets = new Set();

  const server = net.createServer(socket => {
    activeSockets.add(socket);
    const stubId = `stub-${++stubSeq}`;
    let registered = null;
    let attachedPoolKey = null;

    const sendFrame = frame => {
      if (socket.destroyed || !socket.writable) return;
      try {
        socket.write(JSON.stringify(frame) + "\n");
      } catch {}
    };

    const handleFrame = async frame => {
      if (!frame || typeof frame !== "object") return;
      const type = String(frame.type || "");

      if (type === "register") {
        const poolKey = frame.poolKey || buildPoolKey(frame);
        registered = {
          poolKey,
          poolable: frame.poolable !== false,
          priority: frame.priority === StartOrder.BACKGROUND ? StartOrder.BACKGROUND : StartOrder.FOREGROUND,
          serverName: frame.serverName || "",
          command: frame.command || "",
          args: Array.isArray(frame.args) ? frame.args : [],
          env: frame.env && typeof frame.env === "object" ? frame.env : undefined,
          workDir: frame.workDir || "",
          binaryVersion: frame.binaryVersion || "",
          osUid: frame.osUid,
          initTimeoutMs: Number(frame.initTimeoutMs) || 0,
        };
        sendFrame({
          type: "registered",
          stubId,
          poolKey,
          poolable: registered.poolable,
          capabilities: [...POOL_SERVER_CAPABILITIES],
        });
        return;
      }

      if (type === "ensure_backend") {
        const spec = {
          ...(registered || {}),
          ...frame,
          poolKey: frame.poolKey || registered?.poolKey || buildPoolKey(frame),
        };
        try {
          const entry = await pool.ensureBackend(spec, {
            priority: spec.priority || StartOrder.FOREGROUND,
            initTimeoutMs: Number(spec.initTimeoutMs) || 0,
            onQueued: info => sendFrame({type: "queued", ...info}),
          });
          if (attachedPoolKey && attachedPoolKey !== entry.poolKey) {
            pool.detachStub(attachedPoolKey, stubId);
          }
          attachedPoolKey = entry.poolKey;
          pool.attachStub(entry.poolKey, stubId, {
            onNotification: payload => sendFrame({type: "rpc", payload}),
            onClose: reason => sendFrame({type: "backend_closed", poolKey: entry.poolKey, reason}),
          });
          sendFrame({
            type: "backend_ready",
            poolKey: entry.poolKey,
            cachedInit: Boolean(entry.initialized),
          });
        } catch (err) {
          sendFrame({
            type: "error",
            code: err?.code || "BACKEND_ERROR",
            message: err?.message || "Failed to ensure MCP backend",
          });
        }
        return;
      }

      if (type === "rpc") {
        const payload = frame.payload;
        const poolKey = frame.poolKey || attachedPoolKey || registered?.poolKey;
        if (!poolKey || !payload || typeof payload !== "object") {
          sendFrame({type: "error", code: "INVALID_RPC", message: "Missing poolKey or payload"});
          return;
        }
        if (Object.hasOwn(payload, "id") && typeof payload.method === "string") {
          try {
            const response = await pool.sendRpc(poolKey, stubId, payload);
            sendFrame({type: "rpc", payload: response});
          } catch (err) {
            sendFrame({
              type: "rpc",
              payload: {
                jsonrpc: "2.0",
                id: payload.id,
                error: {code: -32000, message: err?.message || "MCP backend error"},
              },
            });
          }
        } else if (typeof payload.method === "string") {
          try {
            pool.sendNotification(poolKey, stubId, payload);
          } catch {}
        }
        return;
      }

      if (type === "stats") {
        sendFrame({
          type: "stats",
          pool: pool.stats(),
          gate: spawnGate ? spawnGate.snapshot() : null,
        });
        return;
      }

      sendFrame({type: "error", code: "UNKNOWN_FRAME", message: `Unknown frame type: ${type}`});
    };

    socket.on("data", createLfLineScanner(lineBuf => {
      let frame;
      try {
        frame = JSON.parse(lineBuf.toString("utf8"));
      } catch {
        return;
      }
      handleFrame(frame).catch(err => {
        sendFrame({type: "error", code: err?.code || "INTERNAL_ERROR", message: err?.message || "Internal error"});
      });
    }));

    const cleanup = () => {
      activeSockets.delete(socket);
      if (attachedPoolKey) {
        pool.detachStub(attachedPoolKey, stubId);
        attachedPoolKey = null;
      }
    };
    socket.once("close", cleanup);
    socket.once("error", cleanup);
  });

  await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(socketPath, () => {
      server.off("error", reject);
      try {
        fsSync.chmodSync(socketPath, 0o600);
      } catch (err) {
        reject(err);
        return;
      }
      resolve();
    });
  });

  return {
    server,
    socketPath,
    async close() {
      for (const s of [...activeSockets]) {
        try { s.destroy(); } catch {}
      }
      activeSockets.clear();
      await new Promise(resolve => server.close(() => resolve()));
      try {
        const st = fsSync.lstatSync(socketPath);
        if (!st.isDirectory()) fsSync.unlinkSync(socketPath);
      } catch {}
    },
  };
}
