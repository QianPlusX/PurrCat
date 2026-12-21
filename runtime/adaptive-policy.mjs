import fsSync from "node:fs";
import {monitorEventLoopDelay} from "node:perf_hooks";
import {DEFAULT_THRESHOLDS, classify, healthTelemetry} from "./adaptive-signals.mjs";

/**
 * 自适应背压 AIMD 策略引擎 + 周期采样器：
 * - `"adaptive"` 模式：乘性降载 max(ceil(cap * 0.5), healthyInFlight)、30s 冷却、
 *   慢启动 x2/5s、拥塞避免 +1/30s（仅在满载完成需求时增长）、60s 空闲恢复、
 *   连续 2 次内存临界触发 SpawnGate 暂停与探测恢复。
 * - `"fixed"` 旁路模式：保持固定上限但仍输出健康遥测。
 */

function createLaneState({floor, ceiling, initial}) {
  const f = Math.max(1, Math.floor(Number(floor) || 1));
  const c = Math.max(f, Math.floor(Number(ceiling) || f));
  const init = Math.max(f, Math.min(c, Math.floor(Number(initial ?? c))));
  return {
    floor: f,
    ceiling: c,
    initial: init,
    cap: init,
    inSlowStart: init < c,
    lastDecreaseAt: null,
    lastIncreaseAt: null,
    idleCleanSince: null,
    demandCompletions: 0,
  };
}

export class AdaptivePolicy {
  constructor({
    mode = "adaptive",
    thresholds = DEFAULT_THRESHOLDS,
    execFloor = 1,
    execCeiling = 3,
    execInitial = 3,
    gateFloor = 1,
    gateCeiling = 8,
    gateInitial = 4,
    decreaseFactor = 0.5,
    decreaseCooldownMs = 30_000,
    slowStartIntervalMs = 5_000,
    congestionAvoidanceIntervalMs = 30_000,
    idleRecoveryMs = 60_000,
    criticalMemPauseSamples = 2,
    gateProbeIntervalMs = 30_000,
  } = {}) {
    this.mode = mode === "fixed" ? "fixed" : "adaptive";
    this.thresholds = {...DEFAULT_THRESHOLDS, ...(thresholds || {})};
    this.decreaseFactor = Math.min(0.95, Math.max(0.1, Number(decreaseFactor) || 0.5));
    this.decreaseCooldownMs = Math.max(0, Number(decreaseCooldownMs) ?? 30_000);
    this.slowStartIntervalMs = Math.max(1, Number(slowStartIntervalMs) || 5_000);
    this.congestionAvoidanceIntervalMs = Math.max(1, Number(congestionAvoidanceIntervalMs) || 30_000);
    this.idleRecoveryMs = Math.max(1, Number(idleRecoveryMs) || 60_000);
    this.criticalMemPauseSamples = Math.max(1, Math.floor(Number(criticalMemPauseSamples) || 2));
    this.gateProbeIntervalMs = Math.max(1, Number(gateProbeIntervalMs) || 30_000);

    this._initParams = {execFloor, execCeiling, execInitial, gateFloor, gateCeiling, gateInitial};
    this.reset();
  }

  reset() {
    this.exec = createLaneState({
      floor: this._initParams.execFloor,
      ceiling: this._initParams.execCeiling,
      initial: this._initParams.execInitial,
    });
    this.gate = createLaneState({
      floor: this._initParams.gateFloor,
      ceiling: this._initParams.gateCeiling,
      initial: this._initParams.gateInitial,
    });
    this.consecutiveCriticalMem = 0;
    this.gatePaused = false;
    this.gateProbing = false;
    this.gatePausedAt = null;
    this.lastGateProbeAt = null;
    this.lastDecision = null;
  }

  setMode(mode) {
    this.mode = mode === "fixed" ? "fixed" : "adaptive";
    return this.mode;
  }

  _stepLane(lane, {now, pressure, loopLagBlocksIncrease, inFlight, healthyInFlight, queued, completions, completionsAtCap, demandAtCap}) {
    if (pressure) {
      lane.idleCleanSince = null;
      lane.demandCompletions = 0;
      if (lane.lastDecreaseAt !== null && now - lane.lastDecreaseAt < this.decreaseCooldownMs) {
        return "cooldown";
      }
      const healthy = Math.max(0, Math.floor(Number(healthyInFlight) || 0));
      const cutTarget = Math.max(Math.ceil(lane.cap * this.decreaseFactor), healthy);
      lane.cap = Math.max(lane.floor, Math.min(lane.cap, cutTarget));
      lane.inSlowStart = false;
      lane.lastDecreaseAt = now;
      return "decrease";
    }

    if (lane.cap >= lane.ceiling) {
      lane.inSlowStart = false;
      lane.idleCleanSince = null;
      lane.demandCompletions = 0;
      return "hold";
    }

    if (loopLagBlocksIncrease) {
      lane.idleCleanSince = null;
      return "hold";
    }

    const atCap = Boolean(demandAtCap || inFlight >= lane.cap || queued > 0);
    const addedCompletions = Number(completionsAtCap) > 0
      ? Math.floor(Number(completionsAtCap))
      : (atCap && Number(completions) > 0 ? Math.floor(Number(completions)) : 0);
    if (addedCompletions > 0) {
      lane.demandCompletions += addedCompletions;
    }

    const isIdle = inFlight === 0 && queued === 0 && !atCap && addedCompletions === 0;
    if (isIdle) {
      if (lane.idleCleanSince === null) {
        lane.idleCleanSince = now;
        return "hold";
      }
      if (now - lane.idleCleanSince >= this.idleRecoveryMs) {
        lane.cap = Math.min(lane.ceiling, lane.cap + 1);
        lane.idleCleanSince = now;
        lane.lastIncreaseAt = now;
        return "idle_recover";
      }
      return "hold";
    }

    lane.idleCleanSince = null;

    if (lane.inSlowStart) {
      const canStep = lane.lastIncreaseAt === null || now - lane.lastIncreaseAt >= this.slowStartIntervalMs;
      if (canStep && (lane.demandCompletions > 0 || atCap)) {
        lane.cap = Math.min(lane.ceiling, Math.max(lane.cap + 1, lane.cap * 2));
        lane.lastIncreaseAt = now;
        lane.demandCompletions = 0;
        if (lane.cap >= lane.ceiling) lane.inSlowStart = false;
        return "slow_start";
      }
      return "hold";
    }

    const sinceInc = lane.lastIncreaseAt === null ? Infinity : now - lane.lastIncreaseAt;
    const sinceDec = lane.lastDecreaseAt === null ? Infinity : now - lane.lastDecreaseAt;
    if (lane.demandCompletions > 0 && sinceInc >= this.congestionAvoidanceIntervalMs && sinceDec >= this.congestionAvoidanceIntervalMs) {
      lane.cap = Math.min(lane.ceiling, lane.cap + 1);
      lane.lastIncreaseAt = now;
      lane.demandCompletions = 0;
      return "increase";
    }
    return "hold";
  }

  step(sample = {}) {
    const s = sample && typeof sample === "object" ? sample : {};
    const now = Number.isFinite(Number(s.ts ?? s.nowMs)) ? Number(s.ts ?? s.nowMs) : Date.now();
    const cls = classify(s, this.thresholds);
    const health = healthTelemetry(s, this.thresholds, now);

    if (this.mode === "fixed") {
      const decision = {
        ts: now,
        mode: "fixed",
        execCap: this.exec.initial,
        gateCap: this.gate.initial,
        gateBaseCap: this.gate.initial,
        gatePaused: false,
        gateProbing: false,
        execAction: "fixed",
        gateAction: "fixed",
        throttledProviders: cls.throttledProviders,
        classification: cls,
        health,
      };
      this.lastDecision = decision;
      return decision;
    }

    const execInFlight = Math.max(0, Number(s.execInFlight ?? s.exec?.inFlight ?? 0) || 0);
    const execAction = this._stepLane(this.exec, {
      now,
      pressure: cls.execPressure,
      loopLagBlocksIncrease: cls.loopLagBlocksIncrease,
      inFlight: execInFlight,
      healthyInFlight: s.execHealthyInFlight ?? s.exec?.healthyInFlight ?? execInFlight,
      queued: Math.max(0, Number(s.execQueued ?? s.exec?.queued ?? 0) || 0),
      completions: Number(s.execCompletions ?? s.exec?.completions ?? 0) || 0,
      completionsAtCap: Number(s.execCompletionsAtCap ?? s.exec?.completionsAtCap ?? 0) || 0,
      demandAtCap: Boolean(s.execDemandAtCap ?? s.exec?.demandAtCap),
    });

    const gateInFlight = Math.max(0, Number(s.gateInFlight ?? s.gate?.inFlight ?? 0) || 0);
    let gateAction = this._stepLane(this.gate, {
      now,
      pressure: cls.gatePressure,
      loopLagBlocksIncrease: cls.loopLagBlocksIncrease,
      inFlight: gateInFlight,
      healthyInFlight: s.gateHealthyInFlight ?? s.gate?.healthyInFlight ?? gateInFlight,
      queued: Math.max(0, Number(s.gateQueued ?? s.gate?.queued ?? 0) || 0),
      completions: Number(s.gateCompletions ?? s.gate?.outcomes?.success ?? 0) || 0,
      completionsAtCap: Number(s.gateCompletionsAtCap ?? s.gate?.completionsAtCap ?? 0) || 0,
      demandAtCap: Boolean(s.gateDemandAtCap ?? s.gate?.demandAtCap),
    });

    // 连续 2 次内存临界触发 SpawnGate 暂停与探测恢复
    if (cls.memoryCritical) {
      this.consecutiveCriticalMem += 1;
    } else {
      this.consecutiveCriticalMem = 0;
    }

    if (this.consecutiveCriticalMem >= this.criticalMemPauseSamples) {
      if (!this.gatePaused) {
        this.gatePaused = true;
        this.gateProbing = false;
        this.gatePausedAt = now;
        this.lastGateProbeAt = now;
        gateAction = "paused";
      } else if (now - this.lastGateProbeAt >= this.gateProbeIntervalMs) {
        this.gateProbing = true;
        this.lastGateProbeAt = now;
        gateAction = "probe";
      } else {
        this.gateProbing = false;
        gateAction = "paused";
      }
    } else if (this.gatePaused) {
      this.gatePaused = false;
      this.gateProbing = true;
      this.gate.cap = this.gate.floor;
      this.gate.inSlowStart = false;
      this.gate.lastDecreaseAt = now;
      gateAction = "probe";
    } else if (this.gateProbing && !cls.gatePressure) {
      this.gateProbing = false;
    }

    const effectiveGateCap = this.gatePaused
      ? (this.gateProbing ? Math.min(1, this.gate.ceiling) : 0)
      : this.gate.cap;

    const decision = {
      ts: now,
      mode: "adaptive",
      execCap: this.exec.cap,
      gateCap: effectiveGateCap,
      gateBaseCap: this.gate.cap,
      gatePaused: this.gatePaused,
      gateProbing: this.gateProbing,
      execAction,
      gateAction,
      throttledProviders: cls.throttledProviders,
      classification: cls,
      health,
    };
    this.lastDecision = decision;
    return decision;
  }

  snapshot() {
    return {
      mode: this.mode,
      execCap: this.exec.cap,
      gateCap: this.gatePaused && !this.gateProbing ? 0 : this.gate.cap,
      gateBaseCap: this.gate.cap,
      gatePaused: this.gatePaused,
      gateProbing: this.gateProbing,
      consecutiveCriticalMem: this.consecutiveCriticalMem,
      lastDecision: this.lastDecision,
    };
  }
}

export function readLinuxHostMetrics() {
  const out = {memAvailMb: null, memTotalMb: null, fdRatio: null, procRatio: null};
  if (process.platform !== "linux") return out;
  try {
    const meminfo = fsSync.readFileSync("/proc/meminfo", "utf8");
    const parseKb = name => {
      const m = new RegExp(`^${name}:\\s+(\\d+)\\s+kB`, "m").exec(meminfo);
      return m ? Number(m[1]) : null;
    };
    const totalKb = parseKb("MemTotal");
    const availKb = parseKb("MemAvailable") ?? (() => {
      const free = parseKb("MemFree");
      const buf = parseKb("Buffers") ?? 0;
      const cached = parseKb("Cached") ?? 0;
      return free !== null ? free + buf + cached : null;
    })();
    if (totalKb !== null) out.memTotalMb = Math.round((totalKb / 1024) * 10) / 10;
    if (availKb !== null) out.memAvailMb = Math.round((availKb / 1024) * 10) / 10;
  } catch {}

  let limitsText = "";
  try { limitsText = fsSync.readFileSync("/proc/self/limits", "utf8"); } catch {}
  try {
    const openFds = fsSync.readdirSync("/proc/self/fd").length;
    const m = /^Max open files\s+(\d+|unlimited)/m.exec(limitsText);
    const maxFds = m && m[1] !== "unlimited" ? Number(m[1]) : null;
    if (maxFds && maxFds > 0) out.fdRatio = Math.min(1, openFds / maxFds);
  } catch {}

  try {
    const statusText = fsSync.readFileSync("/proc/self/status", "utf8");
    const tm = /^Threads:\s+(\d+)/m.exec(statusText);
    const pm = /^Max processes\s+(\d+|unlimited)/m.exec(limitsText);
    const threads = tm ? Number(tm[1]) : null;
    const maxProcs = pm && pm[1] !== "unlimited" ? Number(pm[1]) : null;
    if (threads !== null && maxProcs && maxProcs > 0) {
      out.procRatio = Math.min(1, threads / maxProcs);
    }
  } catch {}
  return out;
}

export class AdaptiveSampler {
  constructor({
    intervalMs = 5_000,
    mode = "adaptive",
    policy = null,
    thresholds = DEFAULT_THRESHOLDS,
    getGateSnapshot = null,
    getExecSnapshot = null,
    getExtraMetrics = null,
    onDecision = null,
  } = {}) {
    this.intervalMs = Math.max(50, Number(intervalMs) || 5_000);
    this.policy = policy || new AdaptivePolicy({mode, thresholds});
    this.getGateSnapshot = typeof getGateSnapshot === "function" ? getGateSnapshot : null;
    this.getExecSnapshot = typeof getExecSnapshot === "function" ? getExecSnapshot : null;
    this.getExtraMetrics = typeof getExtraMetrics === "function" ? getExtraMetrics : null;
    this.onDecision = typeof onDecision === "function" ? onDecision : null;
    this._eld = null;
    this._timer = null;
    this.running = false;
  }

  sampleOnce() {
    const host = readLinuxHostMetrics();
    let eventLoopLagMs = null;
    if (this._eld) {
      const p99Ns = Number(this._eld.percentile(99));
      if (Number.isFinite(p99Ns) && p99Ns >= 0) {
        eventLoopLagMs = Math.round((p99Ns / 1e6) * 100) / 100;
      }
      this._eld.reset();
    }
    const gate = this.getGateSnapshot ? this.getGateSnapshot() : null;
    const exec = this.getExecSnapshot ? this.getExecSnapshot() : null;
    const extra = this.getExtraMetrics ? this.getExtraMetrics() : null;
    const sample = {
      ts: Date.now(),
      ...host,
      eventLoopLagMs,
      ...(gate ? {gate} : {}),
      ...(exec ? {exec} : {}),
      ...(extra && typeof extra === "object" ? extra : {}),
    };
    const decision = this.policy.step(sample);
    if (this.onDecision) {
      try { this.onDecision(decision, sample); } catch {}
    }
    return decision;
  }

  start() {
    if (this.running) return;
    this.running = true;
    try {
      this._eld = monitorEventLoopDelay({resolution: 20});
      this._eld.enable();
    } catch {
      this._eld = null;
    }
    this._timer = setInterval(() => {
      try { this.sampleOnce(); } catch {}
    }, this.intervalMs);
    this._timer.unref?.();
  }

  stop() {
    if (!this.running) return;
    this.running = false;
    if (this._timer) {
      clearInterval(this._timer);
      this._timer = null;
    }
    if (this._eld) {
      try { this._eld.disable(); } catch {}
      this._eld = null;
    }
  }
}
