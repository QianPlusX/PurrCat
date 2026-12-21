import assert from "node:assert/strict";
import {
  DEFAULT_THRESHOLDS,
  SIGNAL_NAMES,
  classify,
  healthTelemetry,
} from "../runtime/adaptive-signals.mjs";
import {
  AdaptivePolicy,
  AdaptiveSampler,
  readLinuxHostMetrics,
} from "../runtime/adaptive-policy.mjs";

function sleep(ms) {
  return new Promise(resolve => setTimeout(resolve, ms));
}

async function testSignalsAndIsolation() {
  // 1. Mobile-tuned defaults & 10 signals
  assert.equal(DEFAULT_THRESHOLDS.memPressureMb, 1024);
  assert.equal(DEFAULT_THRESHOLDS.memCriticalMb, 512);
  assert.equal(DEFAULT_THRESHOLDS.lagDecreaseMs, 250);
  assert.equal(DEFAULT_THRESHOLDS.lagIncreaseMs, 100);
  assert.equal(DEFAULT_THRESHOLDS.lagSevereMs, 2000);
  assert.equal(DEFAULT_THRESHOLDS.fdRatio, 0.8);
  assert.equal(DEFAULT_THRESHOLDS.procRatio, 0.9);
  assert.equal(DEFAULT_THRESHOLDS.startP95Ms, 30_000);
  assert.equal(SIGNAL_NAMES.length, 10);

  // 2. loop_lag alone MUST NOT enter execSignals or gateSignals
  const lagOnly = classify({memAvailMb: 4096, eventLoopLagMs: 2500});
  assert.equal(lagOnly.signalFlags.loop_lag, true);
  assert.equal(lagOnly.severeLoopLag, true);
  assert.equal(lagOnly.loopLagBlocksIncrease, true);
  assert.deepEqual(lagOnly.execSignals, []);
  assert.deepEqual(lagOnly.gateSignals, []);
  assert.equal(lagOnly.execPressure, false);
  assert.equal(lagOnly.gatePressure, false);

  // 3. memory pressure enters gateSignals ONLY (excluded from execSignals)
  const memOnly = classify({memAvailMb: 800, eventLoopLagMs: 10});
  assert.equal(memOnly.signalFlags.memory, true);
  assert.equal(memOnly.memoryCritical, false);
  assert.deepEqual(memOnly.execSignals, []);
  assert.equal(memOnly.execPressure, false);
  assert.ok(memOnly.gateSignals.includes("memory"));
  assert.equal(memOnly.gatePressure, true);

  // 4. Single work signal does NOT corroborate execPressure; 2 work signals DO
  const oneWork = classify({memAvailMb: 4096, fdRatio: 0.85});
  assert.deepEqual(oneWork.execSignals, ["fd_pressure"]);
  assert.equal(oneWork.execPressure, false);
  assert.equal(oneWork.gatePressure, false, "single fd_pressure alone must not cut gate");

  const twoWork = classify({memAvailMb: 4096, fdRatio: 0.85, startP95Ms: 35_000});
  assert.deepEqual(twoWork.execSignals, ["fd_pressure", "start_p95"]);
  assert.equal(twoWork.execPressure, true);
  assert.equal(twoWork.gatePressure, true);

  // 5. Gate failures & slow inits require >= 2 distinct servers
  const singleSrv = classify({
    memAvailMb: 4096,
    gate: {failingServers: ["broken-only"], slowInitServers: ["slow-only"]},
  });
  assert.equal(singleSrv.signalFlags.gate_failures, false);
  assert.equal(singleSrv.signalFlags.gate_slow_inits, false);
  assert.equal(singleSrv.gatePressure, false);

  const multiSrv = classify({
    memAvailMb: 4096,
    gate: {failingServers: ["srv-1", "srv-2"]},
  });
  assert.equal(multiSrv.signalFlags.gate_failures, true);
  assert.equal(multiSrv.gatePressure, true);
  assert.equal(multiSrv.execPressure, false, "gate_failures alone is only 1 exec signal");

  // 6. Per-provider throttling strictly isolated — NEVER cuts host caps
  const provOnly = classify({
    memAvailMb: 4096,
    throttledProviders: ["anthropic"],
    providerErrors: {openai: {status: 429}},
  });
  assert.deepEqual(provOnly.throttledProviders, ["anthropic", "openai"]);
  assert.equal(provOnly.signalFlags.provider_throttled, true);
  assert.deepEqual(provOnly.execSignals, []);
  assert.deepEqual(provOnly.gateSignals, []);
  assert.equal(provOnly.execPressure, false);
  assert.equal(provOnly.gatePressure, false);

  // 7. healthTelemetry statuses
  assert.equal(healthTelemetry({memAvailMb: 4096, eventLoopLagMs: 12}, DEFAULT_THRESHOLDS, 1000).status, "healthy");
  assert.equal(healthTelemetry({memAvailMb: 900, eventLoopLagMs: 12}, DEFAULT_THRESHOLDS, 1000).status, "degraded");
  const crit = healthTelemetry({memAvailMb: 400, eventLoopLagMs: 2500}, DEFAULT_THRESHOLDS, 1000);
  assert.equal(crit.status, "critical");
  assert.ok(crit.warnings.includes("memory_critical"));
  assert.ok(crit.warnings.includes("loop_lag_severe"));
}

async function testAimdPolicy() {
  // 1. Slow-start x2/5s when starting below ceiling with demand-at-cap
  {
    const policy = new AdaptivePolicy({execFloor: 1, execCeiling: 8, execInitial: 2, gateFloor: 1, gateCeiling: 8, gateInitial: 2});
    let t = 10_000;
    const d1 = policy.step({ts: t, memAvailMb: 4096, eventLoopLagMs: 10, gateInFlight: 2, gateCompletionsAtCap: 1});
    assert.equal(d1.gateCap, 4);
    assert.equal(d1.gateAction, "slow_start");
    // Too soon (< 5s): holds
    t += 3_000;
    const d2 = policy.step({ts: t, memAvailMb: 4096, eventLoopLagMs: 10, gateInFlight: 4, gateCompletionsAtCap: 1});
    assert.equal(d2.gateCap, 4);
    assert.equal(d2.gateAction, "hold");
    // >= 5s elapsed: doubles 4 -> 8
    t += 2_500;
    const d3 = policy.step({ts: t, memAvailMb: 4096, eventLoopLagMs: 10, gateInFlight: 4, gateCompletionsAtCap: 1});
    assert.equal(d3.gateCap, 8);
    assert.equal(d3.gateAction, "slow_start");
  }

  // 2. Multiplicative cut max(ceil(cap * 0.5), healthyInFlight) + 30s cooldown + congestion avoidance +1/30s
  {
    const policy = new AdaptivePolicy({execFloor: 1, execCeiling: 8, execInitial: 8, gateFloor: 1, gateCeiling: 8, gateInitial: 8});
    let t = 100_000;
    // Healthy in-flight = 6 protects cap from dropping to 4 -> cuts 8 -> 6
    const cut1 = policy.step({
      ts: t, memAvailMb: 4096, fdRatio: 0.9, startP95Ms: 35_000,
      execInFlight: 6, execHealthyInFlight: 6,
      gateInFlight: 2, gateHealthyInFlight: 2,
    });
    assert.equal(cut1.execCap, 6, "max(ceil(8*0.5), 6) = 6");
    assert.equal(cut1.execAction, "decrease");
    assert.equal(cut1.gateCap, 4, "max(ceil(8*0.5), 2) = 4");
    assert.equal(cut1.gateAction, "decrease");

    // Within 30s cooldown: MUST NOT cut again
    t += 15_000;
    const cool = policy.step({ts: t, memAvailMb: 4096, fdRatio: 0.9, startP95Ms: 35_000, execHealthyInFlight: 1, gateHealthyInFlight: 1});
    assert.equal(cool.execCap, 6);
    assert.equal(cool.execAction, "cooldown");
    assert.equal(cool.gateCap, 4);
    assert.equal(cool.gateAction, "cooldown");

    // After 30s cooldown: clean with lag >= lagIncreaseMs (100ms) -> increase blocked
    t += 20_000;
    const lagHold = policy.step({ts: t, memAvailMb: 4096, eventLoopLagMs: 150, gateInFlight: 4, gateCompletionsAtCap: 2});
    assert.equal(lagHold.gateCap, 4);
    assert.equal(lagHold.gateAction, "hold");

    // Clean, calm loop lag, demand-at-cap completions -> congestion avoidance +1 (4 -> 5)
    t += 1_000;
    const inc = policy.step({ts: t, memAvailMb: 4096, eventLoopLagMs: 15, gateInFlight: 4, gateCompletionsAtCap: 1});
    assert.equal(inc.gateCap, 5);
    assert.equal(inc.gateAction, "increase");

    // Per-provider throttle MUST NOT cut host caps
    t += 35_000;
    const prov = policy.step({ts: t, memAvailMb: 4096, eventLoopLagMs: 10, throttledProviders: ["anthropic"], execInFlight: 1, gateInFlight: 1});
    assert.equal(prov.execCap, 6);
    assert.equal(prov.gateCap, 5);
    assert.deepEqual(prov.throttledProviders, ["anthropic"]);
  }

  // 3. 60s idle recovery when idle & clean
  {
    const policy = new AdaptivePolicy({execFloor: 1, execCeiling: 3, execInitial: 3, gateFloor: 1, gateCeiling: 4, gateInitial: 4});
    let t = 200_000;
    const cut = policy.step({ts: t, memAvailMb: 800, gateInFlight: 0, gateHealthyInFlight: 0});
    assert.equal(cut.gateCap, 2);
    // Enter clean idle at t + 5s
    t += 5_000;
    const idleStart = policy.step({ts: t, memAvailMb: 4096, eventLoopLagMs: 10, gateInFlight: 0, gateQueued: 0});
    assert.equal(idleStart.gateCap, 2);
    assert.equal(idleStart.gateAction, "hold");
    // 59s later: still holding
    const idle59 = policy.step({ts: t + 59_000, memAvailMb: 4096, eventLoopLagMs: 10, gateInFlight: 0, gateQueued: 0});
    assert.equal(idle59.gateCap, 2);
    // 60s elapsed: recovers +1 (2 -> 3)
    const idle60 = policy.step({ts: t + 60_000, memAvailMb: 4096, eventLoopLagMs: 10, gateInFlight: 0, gateQueued: 0});
    assert.equal(idle60.gateCap, 3);
    assert.equal(idle60.gateAction, "idle_recover");
  }

  // 4. Spawn-gate pause/probe after 2 consecutive critical-memory samples
  {
    const policy = new AdaptivePolicy({gateFloor: 1, gateCeiling: 8, gateInitial: 4});
    let t = 300_000;
    // 1st critical sample: cuts cap, NOT paused yet
    const c1 = policy.step({ts: t, memAvailMb: 400});
    assert.equal(c1.gatePaused, false);
    assert.equal(c1.gateCap, 2);
    // 2nd consecutive critical sample: PAUSED (gateCap = 0)
    t += 5_000;
    const c2 = policy.step({ts: t, memAvailMb: 380});
    assert.equal(c2.gatePaused, true);
    assert.equal(c2.gateCap, 0);
    assert.equal(c2.gateAction, "paused");
    // Sustained critical memory for 30s -> periodic probe (gateCap = 1)
    t += 30_000;
    const probe = policy.step({ts: t, memAvailMb: 380});
    assert.equal(probe.gatePaused, true);
    assert.equal(probe.gateProbing, true);
    assert.equal(probe.gateCap, 1);
    assert.equal(probe.gateAction, "probe");
    // Next critical sample re-pauses (0)
    t += 5_000;
    const repause = policy.step({ts: t, memAvailMb: 380});
    assert.equal(repause.gatePaused, true);
    assert.equal(repause.gateCap, 0);
    // Critical memory clears -> exits pause into probe at floor (1)
    t += 5_000;
    const recover = policy.step({ts: t, memAvailMb: 2048});
    assert.equal(recover.gatePaused, false);
    assert.equal(recover.gateProbing, true);
    assert.equal(recover.gateCap, 1);
    assert.equal(recover.gateAction, "probe");
  }

  // 5. Fixed bypass mode
  {
    const fixed = new AdaptivePolicy({mode: "fixed", execInitial: 3, gateInitial: 4});
    const d1 = fixed.step({ts: 1000, memAvailMb: 100, fdRatio: 0.99, procRatio: 0.99});
    const d2 = fixed.step({ts: 6000, memAvailMb: 100, fdRatio: 0.99, procRatio: 0.99});
    assert.equal(d1.mode, "fixed");
    assert.equal(d1.execCap, 3);
    assert.equal(d1.gateCap, 4);
    assert.equal(d2.gatePaused, false);
    assert.equal(d2.health.status, "critical");
  }
}

async function testSampler() {
  const host = readLinuxHostMetrics();
  if (process.platform === "linux") {
    assert.ok(typeof host.memAvailMb === "number" && host.memAvailMb > 0, "Linux /proc/meminfo memAvailMb");
    assert.ok(host.fdRatio === null || (host.fdRatio >= 0 && host.fdRatio <= 1));
  }
  const decisions = [];
  const sampler = new AdaptiveSampler({
    intervalMs: 60,
    getGateSnapshot: () => ({inFlight: 0, queued: 0, failingServers: [], slowInitServers: [], outcomes: {success: 0}}),
    onDecision: d => decisions.push(d),
  });
  sampler.start();
  try {
    const first = sampler.sampleOnce();
    assert.equal(first.mode, "adaptive");
    await sleep(90);
    assert.ok(decisions.length >= 2, `expected periodic sampler decisions, got ${decisions.length}`);
  } finally {
    sampler.stop();
  }
  assert.equal(sampler.running, false);
}

async function runTests() {
  await testSignalsAndIsolation();
  await testAimdPolicy();
  await testSampler();
  console.log("ADAPTIVE_BACKPRESSURE_TESTS_PASSED");
}

runTests().catch(err => {
  console.error("test-adaptive-backpressure FAILED:", err);
  process.exit(1);
});
