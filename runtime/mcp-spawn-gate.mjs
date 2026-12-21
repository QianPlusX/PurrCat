/**
 * MCP 子进程启动闸门（SpawnGate）：
 * 限制冷启动尖峰并发，提供 fg/bg 优先级队列、防饥饿旁路上限（FOREGROUND_BYPASS_LIMIT = 4）、
 * 排队保活回调、初始化窗口提前释放（watchInitialize）以及按不同 server 聚合的慢启动/宿主机失败遥测。
 */

export const StartOrder = Object.freeze({
  FOREGROUND: "fg",
  BACKGROUND: "bg",
});

export const FOREGROUND_BYPASS_LIMIT = 4;

const VALID_OUTCOMES = new Set(["success", "failure", "refused", "neutral"]);
const EPOCH_MS_THRESHOLD = 1_000_000_000_000;

export class SpawnGateClosed extends Error {
  constructor(message = "MCP SpawnGate is closed") {
    super(message);
    this.name = "SpawnGateClosed";
    this.code = "SPAWN_GATE_CLOSED";
  }
}

export class SpawnGateTimeout extends Error {
  constructor(message = "Timed out waiting for MCP SpawnGate permit") {
    super(message);
    this.name = "SpawnGateTimeout";
    this.code = "SPAWN_GATE_TIMEOUT";
  }
}

export class Permit {
  constructor({label = "", server = "", priority = StartOrder.FOREGROUND, acquiredAt = Date.now(), onSettle, onReleaseSlot}) {
    this.label = String(label || "");
    this.server = String(server || label || "");
    this.priority = priority === StartOrder.BACKGROUND ? StartOrder.BACKGROUND : StartOrder.FOREGROUND;
    this.acquiredAt = acquiredAt;
    this.settled = false;
    this.outcome = null;
    this.hostPressure = false;
    this.released = false;
    this._slotReleased = false;
    this._onSettle = onSettle;
    this._onReleaseSlot = onReleaseSlot;
  }

  /**
   * 精确结算一次本次启动结果：
   * - `"success" | "failure" | "refused" | "neutral"`
   * - `"refused"` 永不计入宿主机压力（hostPressure 强制为 false）。
   */
  settle(outcome, {hostPressure} = {}) {
    if (this.settled) return false;
    const normalized = String(outcome || "").trim().toLowerCase();
    if (!VALID_OUTCOMES.has(normalized)) {
      throw new TypeError(`Invalid Permit outcome: ${outcome}`);
    }
    this.settled = true;
    this.outcome = normalized;
    if (normalized === "refused" || normalized === "success" || normalized === "neutral") {
      this.hostPressure = false;
    } else {
      // failure 默认计入宿主机压力，除非调用方明确标记 hostPressure: false
      this.hostPressure = hostPressure !== false;
    }
    this._onSettle?.(this, this.outcome, this.hostPressure);
    return true;
  }

  /** 仅释放并发槽位而不提前结算 outcome（供 watchInitialize 超出 initWindowMs 时使用）。 */
  _releaseSlotOnly() {
    if (this._slotReleased) return false;
    this._slotReleased = true;
    this._onReleaseSlot?.(this);
    return true;
  }

  /** 幂等释放许可；若尚未结算则自动按 `"neutral"` 结算。 */
  release() {
    if (this.released) return false;
    this.released = true;
    if (!this.settled) {
      this.settle("neutral");
    }
    this._releaseSlotOnly();
    return true;
  }
}

export class SpawnGate {
  constructor({
    capacity = 4,
    floor = 1,
    ceiling = 8,
    initWindowMs = 30_000,
    slowInitFraction = 0.8,
    slowWindowMs = 60_000,
    queuedKeepaliveMs = 5_000,
    now = () => Date.now(),
  } = {}) {
    this._now = typeof now === "function" ? now : () => Date.now();
    this.floor = Math.max(0, Math.floor(Number(floor)));
    if (!Number.isFinite(this.floor)) this.floor = 1;
    this.ceiling = Math.max(this.floor, Math.floor(Number(ceiling)));
    if (!Number.isFinite(this.ceiling)) this.ceiling = Math.max(this.floor, 8);
    const initialCap = Math.floor(Number(capacity));
    this.capacity = Number.isFinite(initialCap)
      ? Math.max(this.floor, Math.min(this.ceiling, initialCap))
      : Math.max(this.floor, Math.min(this.ceiling, 4));
    this.initWindowMs = Math.max(0, Number(initWindowMs) || 0);
    this.slowInitFraction = Math.min(1, Math.max(0.05, Number(slowInitFraction) || 0.8));
    this.slowWindowMs = Math.max(1000, Number(slowWindowMs) || 60_000);
    this.queuedKeepaliveMs = Math.max(10, Number(queuedKeepaliveMs) || 5_000);

    this.inFlight = 0;
    this._fgQueue = [];
    this._bgQueue = [];
    this._fgBypassCount = 0;
    this.closed = false;

    this._outcomeEvents = [];
    this._slowInitEvents = [];
  }

  _pruneWindow(nowMs = this._now()) {
    const cutoff = nowMs - this.slowWindowMs;
    while (this._outcomeEvents.length > 0 && this._outcomeEvents[0].ts < cutoff) {
      this._outcomeEvents.shift();
    }
    while (this._slowInitEvents.length > 0 && this._slowInitEvents[0].ts < cutoff) {
      this._slowInitEvents.shift();
    }
  }

  _recordOutcome(permit, outcome, hostPressure) {
    const ts = this._now();
    this._pruneWindow(ts);
    this._outcomeEvents.push({
      ts,
      outcome,
      hostPressure: Boolean(hostPressure),
      server: permit.server || permit.label || "",
    });
  }

  _recordSlowInit(server, durationMs) {
    const ts = this._now();
    this._pruneWindow(ts);
    this._slowInitEvents.push({
      ts,
      server: String(server || ""),
      durationMs: Math.max(0, Number(durationMs) || 0),
    });
  }

  _createPermit({label, server, priority}) {
    this.inFlight += 1;
    return new Permit({
      label,
      server,
      priority,
      acquiredAt: this._now(),
      onSettle: (permit, outcome, hostPressure) => this._recordOutcome(permit, outcome, hostPressure),
      onReleaseSlot: () => {
        this.inFlight = Math.max(0, this.inFlight - 1);
        this._drain();
      },
    });
  }

  _positionOf(waiter) {
    if (waiter.priority === StartOrder.FOREGROUND) {
      const idx = this._fgQueue.indexOf(waiter);
      return idx >= 0 ? idx + 1 : 0;
    }
    const idx = this._bgQueue.indexOf(waiter);
    return idx >= 0 ? this._fgQueue.length + idx + 1 : 0;
  }

  _removeWaiter(waiter) {
    const q = waiter.priority === StartOrder.FOREGROUND ? this._fgQueue : this._bgQueue;
    const idx = q.indexOf(waiter);
    if (idx >= 0) q.splice(idx, 1);
    this._cleanupWaiterTimers(waiter);
  }

  _cleanupWaiterTimers(waiter) {
    if (waiter.deadlineTimer) {
      clearTimeout(waiter.deadlineTimer);
      waiter.deadlineTimer = null;
    }
    if (waiter.keepaliveTimer) {
      clearInterval(waiter.keepaliveTimer);
      waiter.keepaliveTimer = null;
    }
  }

  _dequeueNext() {
    const hasFg = this._fgQueue.length > 0;
    const hasBg = this._bgQueue.length > 0;
    if (hasFg && hasBg) {
      if (this._fgBypassCount >= FOREGROUND_BYPASS_LIMIT) {
        this._fgBypassCount = 0;
        return this._bgQueue.shift();
      }
      this._fgBypassCount += 1;
      return this._fgQueue.shift();
    }
    if (hasFg) {
      this._fgBypassCount = 0;
      return this._fgQueue.shift();
    }
    if (hasBg) {
      this._fgBypassCount = 0;
      return this._bgQueue.shift();
    }
    return null;
  }

  _drain() {
    if (this.closed) return;
    while (this.inFlight < this.capacity) {
      const waiter = this._dequeueNext();
      if (!waiter) break;
      if (waiter.done) continue;
      waiter.done = true;
      this._cleanupWaiterTimers(waiter);
      const permit = this._createPermit(waiter);
      waiter.resolve(permit);
    }
  }

  acquire({
    label = "",
    server = "",
    deadlineMs = 0,
    priority = StartOrder.FOREGROUND,
    onQueued = null,
  } = {}) {
    if (this.closed) {
      return Promise.reject(new SpawnGateClosed());
    }
    const prio = priority === StartOrder.BACKGROUND ? StartOrder.BACKGROUND : StartOrder.FOREGROUND;
    const hasWaiters = this._fgQueue.length > 0 || this._bgQueue.length > 0;
    if (!hasWaiters && this.inFlight < this.capacity) {
      return Promise.resolve(this._createPermit({label, server, priority: prio}));
    }

    let timeoutMs = null;
    if (typeof deadlineMs === "number" && Number.isFinite(deadlineMs) && deadlineMs !== 0) {
      if (deadlineMs < 0) {
        return Promise.reject(new SpawnGateTimeout(`Deadline expired before acquire (${label || server || "mcp"})`));
      }
      timeoutMs = deadlineMs >= EPOCH_MS_THRESHOLD
        ? deadlineMs - this._now()
        : deadlineMs;
      if (timeoutMs <= 0) {
        return Promise.reject(new SpawnGateTimeout(`Deadline expired before acquire (${label || server || "mcp"})`));
      }
    }

    return new Promise((resolve, reject) => {
      const enqueuedAt = this._now();
      const waiter = {
        label: String(label || ""),
        server: String(server || label || ""),
        priority: prio,
        enqueuedAt,
        onQueued: typeof onQueued === "function" ? onQueued : null,
        resolve,
        reject,
        done: false,
        deadlineTimer: null,
        keepaliveTimer: null,
      };
      if (prio === StartOrder.FOREGROUND) {
        this._fgQueue.push(waiter);
      } else {
        this._bgQueue.push(waiter);
      }

      if (waiter.onQueued) {
        const emitQueued = () => {
          if (waiter.done || this.closed) return;
          try {
            waiter.onQueued({
              position: this._positionOf(waiter),
              capacity: this.capacity,
              waitedMs: Math.max(0, this._now() - waiter.enqueuedAt),
            });
          } catch {}
        };
        emitQueued();
        waiter.keepaliveTimer = setInterval(emitQueued, this.queuedKeepaliveMs);
        waiter.keepaliveTimer.unref?.();
      }

      if (timeoutMs !== null) {
        waiter.deadlineTimer = setTimeout(() => {
          if (waiter.done) return;
          waiter.done = true;
          this._removeWaiter(waiter);
          reject(new SpawnGateTimeout(`Timed out after ${Math.round(timeoutMs)}ms waiting for SpawnGate (${waiter.server || "mcp"})`));
        }, timeoutMs);
      }
    });
  }

  /**
   * 监视 MCP initialize 握手：
   * - 超出 `initWindowMs` 后提前释放并发槽位（避免慢启动永久占坑）；
   * - 当耗时达到 `effectiveInitTimeoutMs * slowInitFraction` 时按 distinct server 记录慢启动；
   * - 握手成功/失败后自动结算 permit 并幂等释放。
   */
  async watchInitialize(permit, initPromise, effectiveInitTimeoutMs = 90_000) {
    const startTs = this._now();
    const slowThresholdMs = effectiveInitTimeoutMs > 0
      ? effectiveInitTimeoutMs * this.slowInitFraction
      : 0;
    let slowRecorded = false;
    const maybeRecordSlow = () => {
      if (slowRecorded || slowThresholdMs <= 0) return;
      const elapsed = Math.max(0, this._now() - startTs);
      if (elapsed >= slowThresholdMs) {
        slowRecorded = true;
        this._recordSlowInit(permit?.server || permit?.label || "", elapsed);
      }
    };

    let windowTimer = null;
    if (this.initWindowMs > 0 && permit && typeof permit._releaseSlotOnly === "function") {
      windowTimer = setTimeout(() => {
        windowTimer = null;
        permit._releaseSlotOnly();
        maybeRecordSlow();
      }, this.initWindowMs);
      windowTimer.unref?.();
    }

    try {
      const result = await initPromise;
      maybeRecordSlow();
      if (permit) {
        permit.settle("success");
        permit.release();
      }
      return result;
    } catch (err) {
      maybeRecordSlow();
      if (permit) {
        const isRefused = Boolean(err?.refused === true || err?.code === "SPAWN_REFUSED" || err?.code === "POOL_AT_CAPACITY");
        if (isRefused) {
          permit.settle("refused");
        } else {
          permit.settle("failure", {hostPressure: err?.hostPressure !== false});
        }
        permit.release();
      }
      throw err;
    } finally {
      if (windowTimer) {
        clearTimeout(windowTimer);
        windowTimer = null;
      }
    }
  }

  setCapacity(n) {
    const parsed = Math.floor(Number(n));
    if (!Number.isFinite(parsed)) return this.capacity;
    const next = Math.max(this.floor, Math.min(this.ceiling, parsed));
    const prev = this.capacity;
    this.capacity = next;
    if (next > prev) {
      this._drain();
    }
    return this.capacity;
  }

  close() {
    if (this.closed) return;
    this.closed = true;
    const err = new SpawnGateClosed();
    for (const q of [this._fgQueue, this._bgQueue]) {
      while (q.length > 0) {
        const waiter = q.shift();
        if (waiter.done) continue;
        waiter.done = true;
        this._cleanupWaiterTimers(waiter);
        waiter.reject(err);
      }
    }
  }

  snapshot() {
    this._pruneWindow();
    const outcomes = {
      success: 0,
      failure: 0,
      refused: 0,
      neutral: 0,
      hostPressureFailures: 0,
    };
    const failingSet = new Set();
    for (const ev of this._outcomeEvents) {
      if (Object.hasOwn(outcomes, ev.outcome)) {
        outcomes[ev.outcome] += 1;
      }
      if (ev.outcome === "failure" && ev.hostPressure) {
        outcomes.hostPressureFailures += 1;
        if (ev.server) failingSet.add(ev.server);
      }
    }
    const slowSet = new Set();
    for (const ev of this._slowInitEvents) {
      if (ev.server) slowSet.add(ev.server);
    }
    return {
      capacity: this.capacity,
      floor: this.floor,
      ceiling: this.ceiling,
      inFlight: this.inFlight,
      queued: this._fgQueue.length + this._bgQueue.length,
      outcomes,
      slowInits: this._slowInitEvents.length,
      failingServers: [...failingSet].sort(),
      slowInitServers: [...slowSet].sort(),
    };
  }
}
