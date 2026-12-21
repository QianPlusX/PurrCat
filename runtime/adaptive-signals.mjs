/**
 * 自适应背压纯信号分类与健康遥测（零副作用、零外部依赖）：
 * - 10 路信号覆盖宿主机内存/事件循环/FD/进程、启动 P95、SpawnGate 跨服务失败/慢启动、执行异常与单 Provider 限流
 * - 严格三路隔离：
 *   1) execSignals 排除 loop_lag 与 memory，且需 >= 2 路相互印证的工作信号才触发降载
 *   2) gateSignals 排除 loop_lag，在 memory / gate_failures / gate_slow_inits 或 >= 2 路信号时触发降载
 *   3) throttledProviders（单 Provider 429/限流）永不进入 execSignals/gateSignals，永不削减宿主机并发上限
 */

export const DEFAULT_THRESHOLDS = Object.freeze({
  memPressureMb: 1024,
  memCriticalMb: 512,
  lagDecreaseMs: 250,
  lagIncreaseMs: 100,
  lagSevereMs: 2000,
  fdRatio: 0.8,
  procRatio: 0.9,
  startP95Ms: 30_000,
  gateFailMinServers: 2,
  gateSlowMinServers: 2,
  execTimeoutMinCount: 2,
  execErrorRate: 0.3,
});

export const SIGNAL_NAMES = Object.freeze([
  "memory",
  "memory_critical",
  "loop_lag",
  "fd_pressure",
  "proc_pressure",
  "start_p95",
  "gate_failures",
  "gate_slow_inits",
  "exec_failures",
  "provider_throttled",
]);

function finiteNum(value) {
  if (value === null || value === undefined || value === "") return null;
  const n = Number(value);
  return Number.isFinite(n) ? n : null;
}

function extractThrottledProviders(sample) {
  const set = new Set();
  const list = sample?.throttledProviders;
  if (Array.isArray(list) || list instanceof Set) {
    for (const item of list) {
      const id = String(item || "").trim().toLowerCase();
      if (id) set.add(id);
    }
  }
  const byProvider = sample?.providerErrors;
  if (byProvider && typeof byProvider === "object") {
    for (const [providerId, info] of Object.entries(byProvider)) {
      if (!info || typeof info !== "object") continue;
      if (info.throttled === true || info.status === 429 || info.status === 529 || Number(info.rateLimitCount || 0) > 0) {
        const id = String(providerId || "").trim().toLowerCase();
        if (id) set.add(id);
      }
    }
  }
  return [...set].sort();
}

export function classify(sample = {}, thresholds = DEFAULT_THRESHOLDS) {
  const th = {...DEFAULT_THRESHOLDS, ...(thresholds && typeof thresholds === "object" ? thresholds : {})};
  const s = sample && typeof sample === "object" ? sample : {};

  const memAvailMb = finiteNum(s.memAvailMb);
  const lagMs = finiteNum(s.eventLoopLagMs ?? s.loopLagMs);
  const fdRatio = finiteNum(s.fdRatio);
  const procRatio = finiteNum(s.procRatio);
  const startP95Ms = finiteNum(s.startP95Ms);

  const gate = s.gate && typeof s.gate === "object" ? s.gate : null;
  const failingServers = Array.isArray(gate?.failingServers)
    ? gate.failingServers
    : (Array.isArray(s.failingServers) ? s.failingServers : []);
  const slowInitServers = Array.isArray(gate?.slowInitServers)
    ? gate.slowInitServers
    : (Array.isArray(s.slowInitServers) ? s.slowInitServers : []);
  const failingServerCount = Math.max(failingServers.length, finiteNum(s.gateFailingServers) ?? 0);
  const slowInitServerCount = Math.max(slowInitServers.length, finiteNum(s.gateSlowInitServers) ?? 0);

  const execTimeouts = finiteNum(s.execTimeouts) ?? 0;
  const execErrorRate = finiteNum(s.execErrorRate) ?? 0;
  const throttledProviders = extractThrottledProviders(s);

  const memoryCritical = memAvailMb !== null && memAvailMb <= th.memCriticalMb;
  const memory = memAvailMb !== null && memAvailMb <= th.memPressureMb;
  const loopLag = lagMs !== null && lagMs >= th.lagDecreaseMs;
  const fdPressure = fdRatio !== null && fdRatio >= th.fdRatio;
  const procPressure = procRatio !== null && procRatio >= th.procRatio;
  const startP95 = startP95Ms !== null && startP95Ms >= th.startP95Ms;
  const gateFailures = failingServerCount >= th.gateFailMinServers;
  const gateSlowInits = slowInitServerCount >= th.gateSlowMinServers;
  const execFailures = execTimeouts >= th.execTimeoutMinCount || execErrorRate >= th.execErrorRate;
  const providerThrottled = throttledProviders.length > 0;

  const signalFlags = Object.freeze({
    memory,
    memory_critical: memoryCritical,
    loop_lag: loopLag,
    fd_pressure: fdPressure,
    proc_pressure: procPressure,
    start_p95: startP95,
    gate_failures: gateFailures,
    gate_slow_inits: gateSlowInits,
    exec_failures: execFailures,
    provider_throttled: providerThrottled,
  });

  const signals = SIGNAL_NAMES.filter(name => signalFlags[name]);

  // Lane 1 (execSignals): 严格排除 loop_lag、memory/memory_critical 与 provider_throttled；需 >= 2 路印证
  const execSignals = [];
  if (fdPressure) execSignals.push("fd_pressure");
  if (procPressure) execSignals.push("proc_pressure");
  if (startP95) execSignals.push("start_p95");
  if (gateFailures) execSignals.push("gate_failures");
  if (gateSlowInits) execSignals.push("gate_slow_inits");
  if (execFailures) execSignals.push("exec_failures");
  const execPressure = execSignals.length >= 2;

  // Lane 2 (gateSignals): 严格排除 loop_lag 与 provider_throttled；在 memory/gate_failures/gate_slow_inits 或 >= 2 路时印证
  const gateSignals = [];
  if (memory) gateSignals.push("memory");
  if (memoryCritical) gateSignals.push("memory_critical");
  if (fdPressure) gateSignals.push("fd_pressure");
  if (procPressure) gateSignals.push("proc_pressure");
  if (startP95) gateSignals.push("start_p95");
  if (gateFailures) gateSignals.push("gate_failures");
  if (gateSlowInits) gateSignals.push("gate_slow_inits");
  const gatePressure = memory || memoryCritical || gateFailures || gateSlowInits || gateSignals.length >= 2;

  const loopLagBlocksIncrease = lagMs !== null && lagMs >= th.lagIncreaseMs;
  const severeLoopLag = lagMs !== null && lagMs >= th.lagSevereMs;

  return {
    signals,
    signalFlags,
    execSignals,
    execPressure,
    gateSignals,
    gatePressure,
    throttledProviders,
    memoryCritical,
    loopLagBlocksIncrease,
    severeLoopLag,
  };
}

export function healthTelemetry(sample = {}, healthTh = DEFAULT_THRESHOLDS, nowMs = Date.now()) {
  const s = sample && typeof sample === "object" ? sample : {};
  const cls = classify(s, healthTh);
  const warnings = [];
  if (cls.memoryCritical) warnings.push("memory_critical");
  else if (cls.signalFlags.memory) warnings.push("memory_pressure");
  if (cls.severeLoopLag) warnings.push("loop_lag_severe");
  else if (cls.signalFlags.loop_lag) warnings.push("loop_lag");
  if (cls.signalFlags.fd_pressure) warnings.push("fd_pressure");
  if (cls.signalFlags.proc_pressure) warnings.push("proc_pressure");
  if (cls.signalFlags.gate_failures) warnings.push("gate_failures");
  if (cls.signalFlags.gate_slow_inits) warnings.push("gate_slow_inits");

  let status = "healthy";
  if (cls.memoryCritical || cls.severeLoopLag) {
    status = "critical";
  } else if (cls.execPressure || cls.gatePressure || cls.signalFlags.loop_lag || cls.throttledProviders.length > 0) {
    status = "degraded";
  }

  return {
    ts: nowMs,
    status,
    memAvailMb: finiteNum(s.memAvailMb),
    memTotalMb: finiteNum(s.memTotalMb),
    eventLoopLagMs: finiteNum(s.eventLoopLagMs ?? s.loopLagMs),
    fdRatio: finiteNum(s.fdRatio),
    procRatio: finiteNum(s.procRatio),
    startP95Ms: finiteNum(s.startP95Ms),
    signals: cls.signals,
    execSignals: cls.execSignals,
    gateSignals: cls.gateSignals,
    throttledProviders: cls.throttledProviders,
    execPressure: cls.execPressure,
    gatePressure: cls.gatePressure,
    memoryCritical: cls.memoryCritical,
    severeLoopLag: cls.severeLoopLag,
    warnings,
  };
}
