import assert from "node:assert/strict";
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {
  Severity,
  ResetsOn,
  Outcome,
  migrateKey,
  storageKey,
  sanitizeLabel,
  usableBound,
  stateFilePath,
  evaluateIrqTick,
  pollIrq,
  getIrqStatus,
  listIrqStates,
  resetIrqState,
} from "../runtime/irq-controller.mjs";
import {
  DELEGATE_TOOLS,
  validateDelegateTaskArgs,
  createDelegateMcpHandler,
} from "../runtime/delegate-mcp.mjs";

async function testPureHelpersAndSentinels() {
  assert.equal(Severity.WAKE, "wake");
  assert.equal(Severity.IMMEDIATE, "immediate");
  assert.equal(Severity.TERMINAL, "terminal");
  assert.equal(ResetsOn.REVISION, "revision");
  assert.equal(ResetsOn.NEVER, "never");
  assert.equal(Outcome.QUIET, "quiet");
  assert.equal(Outcome.WAKE, "wake");
  assert.equal(Outcome.TERMINAL, "terminal");
  assert.equal(Outcome.FALLBACK, "fallback");

  // migrateKey & storageKey sentinels
  assert.equal(migrateKey("ci_fail"), "=ci_fail");
  assert.equal(migrateKey("=ci_fail"), "=ci_fail");
  assert.equal(migrateKey("~sticky_comment"), "~sticky_comment");
  assert.equal(migrateKey("blind"), "blind");
  assert.equal(storageKey("ci_fail", ResetsOn.REVISION), "=ci_fail");
  assert.equal(storageKey("review", ResetsOn.NEVER), "~review");

  // sanitizeLabel strips unsafe chars and caps at 120
  assert.equal(sanitizeLabel("PR #42: fix(a/b)+c [ok]\n<script>"), "PR #42: fix(a/b)+c [ok]__script_");
  assert.equal(sanitizeLabel("a".repeat(200)).length, 120);
  assert.equal(sanitizeLabel(null), "");

  // usableBound rejects NaN/Inf/negative/bool/huge/objects
  assert.equal(usableBound("x", 120, 60), 120);
  assert.equal(usableBound("x", 0, 60), 0);
  assert.equal(usableBound("x", NaN, 60), 60);
  assert.equal(usableBound("x", Infinity, 60), 60);
  assert.equal(usableBound("x", -1, 60), 60);
  assert.equal(usableBound("x", true, 60), 60);
  assert.equal(usableBound("x", false, 60), 60);
  assert.equal(usableBound("x", 1e15, 60), 60);
  assert.equal(usableBound("x", [], 60), 60);
  assert.equal(usableBound("x", "", 60), 60);

  // stateFilePath prevents fold-equivalent collisions
  const p1 = stateFilePath("/tmp/irq-test", "pr", "owner/repo#1", "job-a");
  const p2 = stateFilePath("/tmp/irq-test", "pr", "owner_repo_1", "job-a");
  assert.notEqual(p1, p2);
  assert.ok(path.basename(p1).startsWith("pr__owner_repo_1__job-a__"));
  assert.ok(path.basename(p2).startsWith("pr__owner_repo_1__job-a__"));
}

async function testBlindBackstopAndRecovery() {
  let state = {epoch: "rev1", alerted: {"=old": 100}, coalescing: {"=c": {opened_at: 100, brief: "c"}}};
  // 5 consecutive fetchOk=false -> FALLBACK (never QUIET), preserves alerted/coalescing
  for (let i = 1; i <= 5; i++) {
    const r = evaluateIrqTick(state, {fetchOk: false, error: "503", observations: [{key: "ignored", severity: Severity.TERMINAL}]}, {nowSec: 1000 + i * 10});
    assert.equal(r.outcome, Outcome.FALLBACK);
    assert.equal(r.state.errors, i);
    assert.equal(r.state.alerted["=old"], 100);
    assert.ok(r.state.coalescing["=c"]);
    state = r.state;
  }
  // 6th consecutive fetchOk=false -> WAKE (blind backstop) and stamps alerted.blind
  const r6 = evaluateIrqTick(state, {fetchOk: false, error: "503"}, {nowSec: 1100, realertSecs: 21600});
  assert.equal(r6.outcome, Outcome.WAKE);
  assert.equal(r6.blind, true);
  assert.equal(r6.state.errors, 6);
  assert.equal(r6.state.alerted.blind, 1100);

  // 7th within realertSecs -> FALLBACK (not QUIET, not double-alerting)
  const r7 = evaluateIrqTick(r6.state, {fetchOk: false, error: "503"}, {nowSec: 1200, realertSecs: 21600});
  assert.equal(r7.outcome, Outcome.FALLBACK);
  assert.equal(r7.state.errors, 7);

  // After realertSecs -> WAKE again
  const rRe = evaluateIrqTick(r7.state, {fetchOk: false, error: "503"}, {nowSec: 1100 + 21600, realertSecs: 21600});
  assert.equal(rRe.outcome, Outcome.WAKE);
  assert.equal(rRe.blind, true);
  assert.equal(rRe.state.alerted.blind, 1100 + 21600);

  // Clock rollback (nowSec < blindTs) -> blind stale, re-alerts instead of suppressing forever
  const rRollback = evaluateIrqTick(rRe.state, {fetchOk: false, error: "503"}, {nowSec: 500, realertSecs: 21600});
  assert.equal(rRollback.outcome, Outcome.WAKE);
  assert.equal(rRollback.blind, true);

  // fetchOk=false + !persistOk -> WAKE with persist warning
  const rPersistFail = evaluateIrqTick({errors: 0}, {fetchOk: false, error: "timeout"}, {nowSec: 2000, persistOk: false});
  assert.equal(rPersistFail.outcome, Outcome.WAKE);
  assert.equal(rPersistFail.persistOk, false);
  assert.ok(rPersistFail.warnings.length > 0);

  // Recovery: fetchOk=true resets errors=0 and deletes alerted.blind
  const rOk = evaluateIrqTick(rRe.state, {fetchOk: true, epoch: "rev1", observations: []}, {nowSec: 30000});
  assert.equal(rOk.outcome, Outcome.QUIET);
  assert.equal(rOk.state.errors, 0);
  assert.equal(rOk.state.alerted.blind, undefined);
}

async function testEpochPriorityAndCoalescing() {
  // Epoch change wipes "=" in alerted & coalescing, preserves "~" (and GCs stale "~" in alerted)
  const preEpoch = {
    epoch: "sha1",
    errors: 0,
    alerted: {
      "=ci": 1000,
      "~fresh_comment": 1000,
      "~stale_comment": 10,
      bare_legacy: 1000, // migrates to "=bare_legacy" and gets wiped on epoch change
    },
    coalescing: {
      "=pending_ci": {opened_at: 900, brief: "old ci"},
      "~never_wake": {opened_at: 500, brief: "human review"},
    },
  };
  const rEpoch = evaluateIrqTick(
    preEpoch,
    {
      fetchOk: true,
      epoch: "sha2",
      pending: 0,
      observations: [{key: "new_ci", severity: Severity.WAKE, resetsOn: ResetsOn.REVISION, brief: "new sha2 fail"}],
    },
    {nowSec: 2500, realertSecs: 2000, coalesceSecs: 240, coalesceMaxSecs: 1800},
  );
  // oldest in coalescing is ~never_wake (age=2000 >= 1800) -> flushes ~never_wake,
  // while brand-new =new_ci on epochChanged (age=0 < 240) MUST NOT be flushed!
  assert.equal(rEpoch.outcome, Outcome.WAKE);
  assert.deepEqual(rEpoch.delivered.map(d => d.storageKey), ["~never_wake"]);
  assert.equal(rEpoch.state.epoch, "sha2");
  assert.equal(rEpoch.state.alerted["=ci"], undefined);
  assert.equal(rEpoch.state.alerted["=bare_legacy"], undefined);
  assert.equal(rEpoch.state.alerted["~stale_comment"], undefined);
  assert.equal(rEpoch.state.alerted["~fresh_comment"], 1000);
  assert.equal(rEpoch.state.alerted["~never_wake"], 2500);
  assert.equal(rEpoch.state.coalescing["=pending_ci"], undefined);
  assert.equal(rEpoch.state.coalescing["=new_ci"].opened_at, 2500);

  // Priority: TERMINAL > IMMEDIATE > WAKE
  const rTerm = evaluateIrqTick(
    {},
    {
      fetchOk: true,
      epoch: "sha3",
      observations: [
        {key: "w1", severity: Severity.WAKE, brief: "wake"},
        {key: "i1", severity: Severity.IMMEDIATE, brief: "imm"},
        {key: "t1", severity: Severity.TERMINAL, brief: "merged"},
      ],
    },
    {nowSec: 3000},
  );
  assert.equal(rTerm.outcome, Outcome.TERMINAL);
  assert.deepEqual(rTerm.delivered.map(d => d.key), ["t1"]);

  const rImm = evaluateIrqTick(
    {},
    {
      fetchOk: true,
      epoch: "sha3",
      observations: [
        {key: "w1", severity: Severity.WAKE, brief: "wake"},
        {key: "i1", severity: Severity.IMMEDIATE, brief: "imm"},
      ],
    },
    {nowSec: 3000},
  );
  assert.equal(rImm.outcome, Outcome.WAKE);
  assert.equal(rImm.severity, Severity.IMMEDIATE);
  assert.deepEqual(rImm.delivered.map(d => d.key), ["i1"]);

  // Coalescing: brief refresh keeps opened_at, future timestamp clamped, partial fire preserves remaining, cleared "=" pruned while "~" exempt
  let cState = {
    epoch: "sha4",
    coalescing: {
      "=future_bug": {opened_at: 999999, brief: "corrupt future"},
      "=cleared_ci": {opened_at: 1000, brief: "will disappear"},
      "~sticky_note": {opened_at: 1000, brief: "persists even if absent", sticky: true},
    },
  };
  const rClamp = evaluateIrqTick(
    cState,
    {
      fetchOk: true,
      epoch: "sha4",
      pending: 2,
      observations: [
        {key: "future_bug", severity: Severity.WAKE, brief: "updated brief"},
        {key: "fresh_nonsticky", severity: Severity.WAKE, brief: "waits for pending=0"},
      ],
    },
    {nowSec: 1300, coalesceSecs: 240, coalesceMaxSecs: 1800},
  );
  // ~sticky_note has age=300 >= 240 and sticky=true -> fires even with pending=2!
  // =cleared_ci pruned; =future_bug clamped to 1300 (brief updated) and =fresh_nonsticky at 1300 remain!
  assert.equal(rClamp.outcome, Outcome.WAKE);
  assert.deepEqual(rClamp.delivered.map(d => d.storageKey), ["~sticky_note"]);
  assert.equal(rClamp.state.coalescing["=cleared_ci"], undefined);
  assert.equal(rClamp.state.coalescing["=future_bug"].opened_at, 1300);
  assert.equal(rClamp.state.coalescing["=future_bug"].brief, "updated brief");
  assert.equal(rClamp.state.coalescing["=fresh_nonsticky"].opened_at, 1300);

  // At t=1600 with pending=0: both remaining entries fire; brief refreshed without resetting opened_at at t=1400 first
  const rRefresh = evaluateIrqTick(
    rClamp.state,
    {
      fetchOk: true,
      epoch: "sha4",
      pending: 1,
      observations: [
        {key: "future_bug", severity: Severity.WAKE, brief: "second brief"},
        {key: "fresh_nonsticky", severity: Severity.WAKE, brief: "still waiting"},
      ],
    },
    {nowSec: 1400, coalesceSecs: 240, coalesceMaxSecs: 1800},
  );
  assert.equal(rRefresh.outcome, Outcome.QUIET);
  assert.equal(rRefresh.state.coalescing["=future_bug"].opened_at, 1300);
  assert.equal(rRefresh.state.coalescing["=future_bug"].brief, "second brief");
}

async function testDiskPersistenceAndFailOpen() {
  const tmpDir = await fsp.mkdtemp(path.join(os.tmpdir(), "purrcat-irq-test-"));
  try {
    const baseOpts = {
      stateDir: tmpDir,
      subjectKind: "pr",
      subjectId: "org/repo#99",
      jobId: "watch-ci",
      wakeSuffix: "Next: inspect CI logs",
      coalesceSecs: 240,
      coalesceMaxSecs: 1800,
    };

    // Tick 1: new wake enters coalescing -> QUIET, persisted to disk with 0600
    const t1 = await pollIrq({
      ...baseOpts,
      nowMs: 1_000_000,
      tick: {fetchOk: true, epoch: "e1", pending: 0, observations: [{key: "unit_fail", brief: "unit tests failed"}]},
    });
    assert.equal(t1.outcome, Outcome.QUIET);
    assert.equal(t1.persisted, true);
    assert.equal(t1.writeCount, 1);
    const st1 = await fsp.stat(t1.statePath);
    assert.equal(st1.mode & 0o777, 0o600);
    const mtime1 = st1.mtimeMs;

    // Tick 2: identical quiet tick within coalesce window -> ZERO disk writes (persist-if-changed!)
    const t2 = await pollIrq({
      ...baseOpts,
      nowMs: 1_060_000,
      tick: {fetchOk: true, epoch: "e1", pending: 0, observations: [{key: "unit_fail", brief: "unit tests failed"}]},
    });
    assert.equal(t2.outcome, Outcome.QUIET);
    assert.equal(t2.persisted, false);
    assert.equal(t2.writeCount, 0);
    assert.equal((await fsp.stat(t1.statePath)).mtimeMs, mtime1);

    // Tick 3: after coalesceSecs -> WAKE + wakeSuffix
    const t3 = await pollIrq({
      ...baseOpts,
      nowMs: 1_240_000,
      tick: {fetchOk: true, epoch: "e1", pending: 0, observations: [{key: "unit_fail", brief: "unit tests failed"}]},
    });
    assert.equal(t3.outcome, Outcome.WAKE);
    assert.equal(t3.persisted, true);
    assert.ok(t3.message.includes("Next: inspect CI logs"));

    // Tick 4: already alerted -> QUIET with ZERO writes
    const t4 = await pollIrq({
      ...baseOpts,
      nowMs: 1_300_000,
      tick: {fetchOk: true, epoch: "e1", pending: 0, observations: [{key: "unit_fail", brief: "unit tests failed"}]},
    });
    assert.equal(t4.outcome, Outcome.QUIET);
    assert.equal(t4.writeCount, 0);

    // Status, list, reset
    const status = await getIrqStatus({stateDir: tmpDir, subjectKind: "pr", subjectId: "org/repo#99", jobId: "watch-ci"});
    assert.equal(status.exists, true);
    assert.equal(status.state.epoch, "e1");
    const list = await listIrqStates(tmpDir);
    assert.equal(list.length, 1);
    const reset = await resetIrqState({stateDir: tmpDir, subjectKind: "pr", subjectId: "org/repo#99", jobId: "watch-ci"});
    assert.equal(reset.removed, true);
    assert.equal((await listIrqStates(tmpDir)).length, 0);

    // Fail-open when stateDir is unwritable (symlinked target file triggers persist failure even as root)
    const roDir = path.join(tmpDir, "symlink-failopen");
    await fsp.mkdir(roDir, {recursive: true});
    const targetPath = stateFilePath(roDir, "pr", "org/repo#100", "job");
    await fsp.symlink("/nonexistent-target", targetPath);
    const failOpen = await pollIrq({
      stateDir: roDir,
      subjectKind: "pr",
      subjectId: "org/repo#100",
      jobId: "job",
      nowMs: 2_000_000,
      coalesceSecs: 240,
      tick: {fetchOk: true, epoch: "e2", observations: [{key: "lint", brief: "lint failed"}]},
    });
    assert.equal(failOpen.outcome, Outcome.WAKE);
    assert.equal(failOpen.persistOk, false);
    assert.ok(failOpen.warnings.length > 0);
    assert.equal(failOpen.delivered.length, 1);
  } finally {
    await fsp.rm(tmpDir, {recursive: true, force: true});
  }
}

async function testDelegateMcpReadOnly() {
  for (const toolName of ["delegate_to_agent", "delegate_to_codex", "delegate_start"]) {
    const tool = DELEGATE_TOOLS.find(t => t.name === toolName);
    assert.ok(tool, `missing tool ${toolName}`);
    assert.equal(tool.inputSchema.properties.read_only?.type, "boolean");
  }
  const pTrue = validateDelegateTaskArgs("delegate_to_agent", {agent_id: "codex", task: "review PR", read_only: true});
  assert.equal(pTrue.readOnly, true);
  const pFalse = validateDelegateTaskArgs("delegate_to_agent", {agent_id: "codex", task: "edit code", read_only: false});
  assert.equal(pFalse.readOnly, undefined);
  assert.throws(
    () => validateDelegateTaskArgs("delegate_to_agent", {task: "bad", read_only: "true"}),
    err => err.code === -32602,
  );

  let captured = null;
  const handler = createDelegateMcpHandler({
    enabled: true,
    invoke: async (op, payload) => {
      captured = {op, payload};
      return {ok: true, text: "done"};
    },
  });
  const reply = await handler({
    jsonrpc: "2.0",
    id: 1,
    method: "tools/call",
    params: {name: "delegate_to_agent", arguments: {agent_id: "claude", task: "audit auth", read_only: true}},
  });
  assert.equal(reply.result.isError, false);
  assert.equal(captured.op, "run");
  assert.equal(captured.payload.readOnly, true);
}

await testPureHelpersAndSentinels();
await testBlindBackstopAndRecovery();
await testEpochPriorityAndCoalescing();
await testDiskPersistenceAndFailOpen();
await testDelegateMcpReadOnly();
console.log("IRQ_CONTROLLER_TESTS_PASSED");
