import assert from "node:assert/strict";
import {
  StartOrder,
  FOREGROUND_BYPASS_LIMIT,
  SpawnGateClosed,
  SpawnGateTimeout,
  Permit,
  SpawnGate,
} from "../runtime/mcp-spawn-gate.mjs";

function sleep(ms) {
  return new Promise(resolve => setTimeout(resolve, ms));
}

async function runTests() {
  // 1. Constants & exports
  assert.equal(StartOrder.FOREGROUND, "fg");
  assert.equal(StartOrder.BACKGROUND, "bg");
  assert.ok(Object.isFrozen(StartOrder));
  assert.equal(FOREGROUND_BYPASS_LIMIT, 4);

  // 2. Permit semantics: exactly-once settle, refused never counts as host pressure, idempotent release auto-neutral
  {
    let clock = 10_000;
    const gate = new SpawnGate({capacity: 4, now: () => clock});

    const p1 = await gate.acquire({label: "l1", server: "srv-a"});
    assert.ok(p1 instanceof Permit);
    assert.equal(p1.settle("refused", {hostPressure: true}), true);
    assert.equal(p1.hostPressure, false, "refused must NEVER count as host pressure");
    assert.equal(p1.settle("failure", {hostPressure: true}), false, "settle must be exactly-once");
    assert.equal(p1.outcome, "refused");
    assert.equal(p1.release(), true);
    assert.equal(p1.release(), false, "release must be idempotent");

    const p2 = await gate.acquire({label: "l2", server: "srv-b"});
    assert.throws(() => p2.settle("bogus"), TypeError);
    p2.release(); // auto-settles neutral
    assert.equal(p2.outcome, "neutral");

    const p3 = await gate.acquire({label: "l3", server: "srv-c"});
    p3.settle("failure"); // defaults hostPressure = true
    p3.release();

    const p4 = await gate.acquire({label: "l4", server: "srv-d"});
    p4.settle("failure", {hostPressure: false});
    p4.release();

    const snap = gate.snapshot();
    assert.equal(snap.inFlight, 0);
    assert.equal(snap.queued, 0);
    assert.equal(snap.outcomes.refused, 1);
    assert.equal(snap.outcomes.neutral, 1);
    assert.equal(snap.outcomes.failure, 2);
    assert.equal(snap.outcomes.hostPressureFailures, 1);
    assert.deepEqual(snap.failingServers, ["srv-c"]);

    // Rolling window expiry
    clock += 65_000;
    const aged = gate.snapshot();
    assert.equal(aged.outcomes.failure, 0);
    assert.deepEqual(aged.failingServers, []);
  }

  // 3. fg/bg priority queue + anti-starvation bypass cap (4)
  {
    const gate = new SpawnGate({capacity: 1});
    const holder = await gate.acquire({server: "holder", priority: StartOrder.FOREGROUND});
    const order = [];

    const bg1 = gate.acquire({server: "bg-1", priority: StartOrder.BACKGROUND}).then(p => {
      order.push("bg-1");
      p.settle("success");
      p.release();
    });
    const fgs = [];
    for (let i = 1; i <= 6; i++) {
      fgs.push(
        gate.acquire({server: `fg-${i}`, priority: StartOrder.FOREGROUND}).then(p => {
          order.push(`fg-${i}`);
          p.settle("success");
          p.release();
        }),
      );
    }

    assert.equal(gate.snapshot().queued, 7);
    holder.settle("success");
    holder.release();
    await Promise.all([bg1, ...fgs]);

    assert.deepEqual(
      order,
      ["fg-1", "fg-2", "fg-3", "fg-4", "bg-1", "fg-5", "fg-6"],
      "bg waiter must run after at most FOREGROUND_BYPASS_LIMIT (4) fg bypasses",
    );
  }

  // 4. onQueued keepalives & deadlineMs timeout (relative + expired absolute epoch)
  {
    const gate = new SpawnGate({capacity: 1, queuedKeepaliveMs: 25});
    const hold = await gate.acquire({server: "hold"});
    const keepalives = [];

    await assert.rejects(
      () => gate.acquire({
        server: "timed-out",
        deadlineMs: 70,
        onQueued: info => keepalives.push(info),
      }),
      err => err instanceof SpawnGateTimeout && err.code === "SPAWN_GATE_TIMEOUT",
    );

    assert.ok(keepalives.length >= 2, `expected periodic onQueued keepalives, got ${keepalives.length}`);
    assert.equal(keepalives[0].position, 1);
    assert.equal(keepalives[0].capacity, 1);
    assert.equal(gate.snapshot().queued, 0, "timed-out waiter must be removed from queue");

    // Expired absolute epoch deadline rejects immediately
    await assert.rejects(
      () => gate.acquire({server: "past-epoch", deadlineMs: Date.now() - 1000}),
      SpawnGateTimeout,
    );

    hold.release();
  }

  // 5. watchInitialize frees slot after initWindowMs and tracks slow init spread per distinct server
  {
    const gate = new SpawnGate({
      capacity: 1,
      initWindowMs: 40,
      slowInitFraction: 0.8,
      slowWindowMs: 60_000,
    });

    const p1 = await gate.acquire({server: "slow-srv-1"});
    assert.equal(gate.snapshot().inFlight, 1);

    let finishInit1;
    const init1 = new Promise(resolve => { finishInit1 = resolve; });
    const watched1 = gate.watchInitialize(p1, init1, 100); // slow threshold = 80ms

    // Wait for initWindowMs (40ms) to free the slot while init1 is still pending
    await sleep(65);
    assert.equal(gate.snapshot().inFlight, 0, "watchInitialize must free slot after initWindowMs");

    // Second acquire succeeds immediately while init1 is still running
    const p2 = await gate.acquire({server: "slow-srv-2"});
    assert.equal(gate.snapshot().inFlight, 1);

    // Let both cross the 80ms slow threshold
    await sleep(95);
    finishInit1({ready: true});
    const res1 = await watched1;
    assert.deepEqual(res1, {ready: true});

    // watchInitialize on a second distinct server that rejects slowly
    const p2Start = gate.watchInitialize(p2, sleep(90).then(() => { throw new Error("boom"); }), 100);
    await assert.rejects(() => p2Start, /boom/);

    const snap = gate.snapshot();
    assert.equal(snap.inFlight, 0);
    assert.equal(snap.outcomes.success, 1);
    assert.equal(snap.outcomes.failure, 1);
    assert.equal(snap.outcomes.hostPressureFailures, 1);
    assert.equal(snap.slowInits, 2);
    assert.deepEqual(snap.slowInitServers, ["slow-srv-1", "slow-srv-2"]);
    assert.deepEqual(snap.failingServers, ["slow-srv-2"]);
  }

  // 6. setCapacity clamping, waking waiters on increase, natural shrink on decrease
  {
    const gate = new SpawnGate({capacity: 2, floor: 1, ceiling: 4});
    assert.equal(gate.setCapacity(99), 4);
    assert.equal(gate.setCapacity(-5), 1);
    assert.equal(gate.setCapacity(2), 2);

    const a = await gate.acquire({server: "a"});
    const b = await gate.acquire({server: "b"});
    let cGranted = false;
    const cPromise = gate.acquire({server: "c"}).then(p => { cGranted = true; return p; });

    // Shrink below inFlight: active permits remain untouched, waiter stays queued
    assert.equal(gate.setCapacity(1), 1);
    assert.equal(gate.snapshot().inFlight, 2);
    assert.equal(gate.snapshot().queued, 1);

    // Release one -> inFlight becomes 1 === capacity(1), so c MUST still wait
    a.release();
    await sleep(15);
    assert.equal(cGranted, false, "natural shrink must not grant until inFlight < capacity");

    // Increase capacity to 3 -> c wakes immediately
    assert.equal(gate.setCapacity(3), 3);
    const c = await cPromise;
    assert.equal(cGranted, true);
    assert.equal(gate.snapshot().inFlight, 2);
    b.release();
    c.release();
    assert.equal(gate.snapshot().inFlight, 0);
  }

  // 7. close() rejects queued and future acquires with SpawnGateClosed
  {
    const gate = new SpawnGate({capacity: 1});
    const h = await gate.acquire({server: "h"});
    const queued = gate.acquire({server: "q"});
    gate.close();
    await assert.rejects(() => queued, SpawnGateClosed);
    await assert.rejects(() => gate.acquire({server: "after-close"}), SpawnGateClosed);
    h.release();
  }

  console.log("MCP_SPAWN_GATE_TESTS_PASSED");
}

runTests().catch(err => {
  console.error("test-mcp-spawn-gate FAILED:", err);
  process.exit(1);
});
