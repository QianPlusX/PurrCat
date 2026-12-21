import assert from "node:assert/strict";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {
  SCHEMA_VERSION,
  LEDGER_ENTRY_TYPE,
  TERMINAL_PHASES,
  EVENT_KINDS,
  MAX_TEXT,
  MAX_PHASE,
  MAX_ARTIFACT_KEY,
  MAX_TRIED,
  MAX_ARTIFACTS,
  MAX_EVENTS,
  MAX_EVENT_TAIL,
  MAX_ENTRY_BYTES,
  MAX_STATE_BYTES,
  LedgerEntryTooLarge,
  LedgerUnavailable,
  LedgerAccessDenied,
  computeStoreName,
  resolvedWithin,
  foldLedgerEntries,
  recordLedgerUpdate,
  readLedgerState,
  excludeLedgerUnits,
  registerLedgerAlias,
  renderLedgerSnapshot,
  fitLedgerRead,
  createLedgerTokenGuard,
  verifyLedgerToken,
} from "../runtime/session-ledger.mjs";

function testConstantsAndPureFolding() {
  assert.equal(SCHEMA_VERSION, 1);
  assert.equal(LEDGER_ENTRY_TYPE, "ledger/recorded");
  assert.ok(TERMINAL_PHASES.has("done") && TERMINAL_PHASES.has("abandoned"));
  for (const k of ["progress", "decision", "tried", "blocked", "unblocked", "phase", "note"]) {
    assert.ok(EVENT_KINDS.has(k));
  }
  assert.equal(MAX_TEXT, 2000);
  assert.equal(MAX_PHASE, 128);
  assert.equal(MAX_ARTIFACT_KEY, 128);
  assert.equal(MAX_TRIED, 50);
  assert.equal(MAX_ARTIFACTS, 32);
  assert.equal(MAX_EVENTS, 100);
  assert.equal(MAX_EVENT_TAIL, 20);
  assert.equal(MAX_ENTRY_BYTES, 32768);
  assert.equal(MAX_STATE_BYTES, 1_000_000);

  // Store name collision resistance
  const s1 = computeStoreName("repo/a/b");
  const s2 = computeStoreName("repo_a_b");
  assert.notEqual(s1, s2);
  assert.match(s1, /^repo_a_b-[0-9a-f]{8}$/);

  // Re-clamp on read, LRU artifact refresh before evicting oldest past 32, terminal finished_at set & cleared
  const artifactsInit = {};
  for (let i = 0; i < 32; i++) artifactsInit[`k${String(i).padStart(2, "0")}`] = `v${i}`;
  const entries = [
    {
      type: LEDGER_ENTRY_TYPE,
      ts: "2026-12-01T00:00:00.000Z",
      goal: "g".repeat(2500),
      phase: "p".repeat(200),
      next: "n".repeat(2500),
      tried: Array.from({length: 60}, (_, i) => `try-${i}`),
      artifacts: artifactsInit,
      event: "started",
      event_kind: "phase",
    },
    {
      type: LEDGER_ENTRY_TYPE,
      ts: "2026-12-01T01:00:00.000Z",
      // Refresh k00 (oldest!) before inserting k32 -> k01 must be evicted, NOT k00!
      artifacts: {k00: "refreshed", k32: "newest", ["x".repeat(200)]: "long-key"},
      event: "lru refreshed",
      event_kind: "progress",
    },
    {
      type: LEDGER_ENTRY_TYPE,
      ts: "2026-12-01T02:00:00.000Z",
      phase: "done",
      event: "completed",
      event_kind: "phase",
    },
  ];
  const doneState = foldLedgerEntries(entries);
  assert.equal(doneState.schema, 1);
  assert.equal(doneState.goal.length, MAX_TEXT);
  assert.equal(doneState.next.length, MAX_TEXT);
  assert.equal(doneState.tried.length, MAX_TRIED);
  assert.equal(doneState.tried[0], "try-10");
  assert.equal(Object.keys(doneState.artifacts).length, MAX_ARTIFACTS);
  assert.equal(doneState.artifacts.k00, "refreshed");
  assert.equal(doneState.artifacts.k01, undefined);
  assert.equal(doneState.artifacts.k02, undefined); // evicted when long-key added as 34th
  assert.equal(doneState.artifacts["x".repeat(MAX_ARTIFACT_KEY)], "long-key");
  assert.equal(doneState.created_at, "2026-12-01T00:00:00.000Z");
  assert.equal(doneState.last_progress_at, "2026-12-01T02:00:00.000Z");
  assert.equal(doneState.finished_at, "2026-12-01T02:00:00.000Z");

  // Resuming from terminal phase clears finished_at
  const resumedState = foldLedgerEntries([
    ...entries,
    {type: LEDGER_ENTRY_TYPE, ts: "2026-12-01T03:00:00.000Z", phase: "implement", event: "reopened", event_kind: "unblocked"},
  ]);
  assert.equal(resumedState.phase, "implement");
  assert.equal(resumedState.finished_at, null);
  assert.equal(resumedState.last_progress_at, "2026-12-01T03:00:00.000Z");

  // Event cap at MAX_EVENTS=100
  const manyEvents = Array.from({length: 130}, (_, i) => ({
    type: LEDGER_ENTRY_TYPE,
    ts: `2026-12-01T00:${String(i % 60).padStart(2, "0")}:00.000Z`,
    event: `ev-${i}`,
    event_kind: "progress",
  }));
  const foldedMany = foldLedgerEntries(manyEvents);
  assert.equal(foldedMany.events.length, MAX_EVENTS);
  assert.equal(foldedMany.events[0].text, "ev-30");
  assert.equal(foldedMany.events[99].text, "ev-129");
}

async function testDurabilityOrderingExclusionsAndSecurity() {
  const tmpDir = await fsp.mkdtemp(path.join(os.tmpdir(), "purrcat-ledger-test-"));
  try {
    const slotKey = "repo:/home/agent/proj#main";
    const storeName = computeStoreName(slotKey);

    // Reject phase without event or valid event_kind
    await assert.rejects(
      recordLedgerUpdate({baseDir: tmpDir, slotKey, unitId: "u1", update: {phase: "build"}}),
      /Phase update requires/,
    );
    await assert.rejects(
      recordLedgerUpdate({baseDir: tmpDir, slotKey, unitId: "u1", update: {phase: "build", event: "ok", event_kind: "bogus"}}),
      /Phase update requires/,
    );

    // Reject oversized entry BEFORE append (LedgerEntryTooLarge)
    const hugeArtifacts = {};
    for (let i = 0; i < 25; i++) hugeArtifacts[`art_${i}`] = "v".repeat(1800);
    await assert.rejects(
      recordLedgerUpdate({baseDir: tmpDir, slotKey, unitId: "u1", update: {artifacts: hugeArtifacts}}),
      err => err instanceof LedgerEntryTooLarge && err.bytes > MAX_ENTRY_BYTES,
    );
    // Confirm unit file was NOT created on rejected oversized write
    const u1File = path.join(tmpDir, "logs", storeName, "units", "u1.jsonl");
    await assert.rejects(fsp.stat(u1File), {code: "ENOENT"});

    // Causal order immune to NTP wall-clock rollback:
    // u1 recorded first with FUTURE timestamp 2027-01-01; u2 recorded second with OLDER timestamp 2025-01-01!
    const r1 = await recordLedgerUpdate({
      baseDir: tmpDir,
      slotKey,
      unitId: "u1",
      nowMs: Date.parse("2027-01-01T00:00:00.000Z"),
      update: {goal: "Ship Pillar 2", phase: "plan", next: "write code", event: "planned", event_kind: "phase"},
    });
    assert.equal(r1.durable, true);
    assert.equal((await fsp.stat(u1File)).mode & 0o777, 0o600);
    assert.equal((await fsp.stat(path.join(tmpDir, "control", storeName))).mode & 0o777, 0o700);

    const r2 = await recordLedgerUpdate({
      baseDir: tmpDir,
      slotKey,
      unitId: "u2",
      nowMs: Date.parse("2025-01-01T00:00:00.000Z"),
      update: {phase: "implement", next: "run tests", tried: ["approach-1"], event: "coding", event_kind: "phase"},
    });
    assert.equal(r2.durable, true);
    // u2 MUST win over u1 despite older wall-clock timestamp!
    assert.equal(r2.state.phase, "implement");
    assert.equal(r2.state.next, "run tests");
    assert.equal(r2.state.goal, "Ship Pillar 2");

    // liveUnitId folds LAST even if earlier in unit-order
    const liveU1 = await readLedgerState({baseDir: tmpDir, slotKey, liveUnitId: "u1"});
    assert.equal(liveU1.phase, "plan");
    assert.equal(liveU1.next, "write code");

    // Aliases join historical unit into fold
    await recordLedgerUpdate({
      baseDir: tmpDir,
      slotKey,
      unitId: "legacy-u0",
      nowMs: Date.parse("2024-06-01T00:00:00.000Z"),
      update: {artifacts: {legacy_doc: "v0"}, event: "archived", event_kind: "note"},
    });
    await registerLedgerAlias({baseDir: tmpDir, slotKey, aliasUnitId: "legacy-u0", targetUnitId: "u1"});
    const withAlias = await readLedgerState({baseDir: tmpDir, slotKey, liveUnitId: "u2"});
    assert.equal(withAlias.artifacts.legacy_doc, "v0");
    assert.equal(withAlias.phase, "implement");

    // Exclude u2 -> reverts to u1 state
    await excludeLedgerUnits({baseDir: tmpDir, slotKey, unitIds: ["u2"]});
    const afterExclude = await readLedgerState({baseDir: tmpDir, slotKey});
    assert.equal(afterExclude.phase, "plan");
    assert.deepEqual(afterExclude.tried, []);

    // Fail-closed if deleted-units is corrupt / symlinked
    const deletedPath = path.join(tmpDir, "control", storeName, "deleted-units");
    await fsp.writeFile(deletedPath, "bad/unit/../id\n", {mode: 0o600});
    await assert.rejects(
      readLedgerState({baseDir: tmpDir, slotKey}),
      err => err instanceof LedgerUnavailable,
    );
    await fsp.unlink(deletedPath);
    await fsp.symlink("/etc/hosts", deletedPath);
    await assert.rejects(
      readLedgerState({baseDir: tmpDir, slotKey}),
      err => err instanceof LedgerUnavailable,
    );
    await fsp.unlink(deletedPath);

    // resolvedWithin rejects path traversal & symlink escape
    await assert.rejects(
      resolvedWithin(tmpDir, path.join(tmpDir, "..", "outside")),
      err => err instanceof LedgerUnavailable,
    );

    // Parallel writes serialize cleanly under SQLite BEGIN IMMEDIATE lock
    await Promise.all(
      Array.from({length: 8}, (_, i) =>
        recordLedgerUpdate({
          baseDir: tmpDir,
          slotKey: "concurrent-slot",
          unitId: "u-conc",
          update: {tried: [`step-${i}`], event: `ev-${i}`, event_kind: "progress"},
        }),
      ),
    );
    const concState = await readLedgerState({baseDir: tmpDir, slotKey: "concurrent-slot"});
    assert.equal(concState.tried.length, 8);
    assert.equal(concState.events.length, 8);
  } finally {
    await fsp.rm(tmpDir, {recursive: true, force: true});
  }
}

function testSnapshotFitReadAndTokenGuard() {
  // Empty or terminal snapshot -> ""
  assert.equal(renderLedgerSnapshot(null), "");
  assert.equal(renderLedgerSnapshot(foldLedgerEntries([])), "");
  assert.equal(
    renderLedgerSnapshot(foldLedgerEntries([{phase: "done", goal: "g", event: "done", event_kind: "phase"}])),
    "",
  );
  assert.equal(
    renderLedgerSnapshot(foldLedgerEntries([{phase: "abandoned", goal: "g", event: "stop", event_kind: "phase"}])),
    "",
  );

  // Active snapshot: <= 1600 chars, fields <= 300 chars, last 3 tried only
  const bigState = foldLedgerEntries([
    {
      ts: "2026-12-01T00:00:00.000Z",
      goal: "G".repeat(800),
      phase: "build",
      next: "N".repeat(800),
      tried: ["try-1", "try-2", "try-3", "try-4", "T".repeat(600)],
      artifacts: {a1: "A".repeat(400), a2: "B".repeat(400), a3: "C".repeat(400)},
      event: "E".repeat(600),
      event_kind: "progress",
    },
  ]);
  const snap = renderLedgerSnapshot(bigState);
  assert.ok(snap.length > 0 && snap.length <= 1600);
  assert.ok(!snap.includes("try-1") && !snap.includes("try-2"));
  assert.ok(snap.includes("try-3") && snap.includes("try-4"));
  assert.ok(!snap.includes("G".repeat(310)));

  // fitLedgerRead: valid JSON progressive trimming with truncated counts
  const largeEntries = [];
  for (let i = 0; i < 40; i++) {
    largeEntries.push({
      ts: `2026-12-01T00:${String(i).padStart(2, "0")}:00.000Z`,
      goal: "Complete full architecture migration " + "x".repeat(400),
      phase: "implement",
      next: "Verify integration " + "y".repeat(400),
      tried: [`attempt-${i}-` + "t".repeat(120)],
      artifacts: {[`art_${i % 20}`]: "a".repeat(200)},
      event: `progress-event-${i}-` + "e".repeat(150),
      event_kind: "progress",
    });
  }
  const heavyState = foldLedgerEntries(largeEntries);

  // Default 90k budget caps events to MAX_EVENT_TAIL=20 and records truncated.events=20
  const fit90k = fitLedgerRead(heavyState, 90_000);
  const parsed90k = JSON.parse(fit90k);
  assert.ok(fit90k.length <= 90_000);
  assert.equal(parsed90k.events.length, MAX_EVENT_TAIL);
  assert.equal(parsed90k.truncated.events, 20);

  // Tight budget progressively trims events -> tried -> artifacts -> fields and stays valid JSON
  for (const budget of [4000, 1200, 400, 120]) {
    const fitted = fitLedgerRead(heavyState, budget);
    assert.ok(fitted.length <= budget, `length ${fitted.length} exceeded budget ${budget}`);
    const obj = JSON.parse(fitted);
    assert.equal(obj.schema, SCHEMA_VERSION);
    assert.ok(obj.truncated, `expected truncated metadata at budget ${budget}`);
  }

  // Token guard: fail-closed subagent refusal
  const guard = createLedgerTokenGuard();
  assert.ok(guard.token.length >= 64);
  assert.equal(guard.verify(guard.token, false), true);
  assert.throws(() => guard.verify(guard.token, true), err => err instanceof LedgerAccessDenied);
  assert.throws(() => guard.verify("wrong-token", false), err => err instanceof LedgerAccessDenied);
  assert.throws(() => verifyLedgerToken("", "abc", false), err => err instanceof LedgerAccessDenied);
  assert.throws(() => verifyLedgerToken(guard.token, "", false), err => err instanceof LedgerAccessDenied);
}

testConstantsAndPureFolding();
await testDurabilityOrderingExclusionsAndSecurity();
testSnapshotFitReadAndTokenGuard();
console.log("SESSION_LEDGER_TESTS_PASSED");
