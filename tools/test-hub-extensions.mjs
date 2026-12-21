import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {
  handleExtendedHubRpc,
  handleExtendedControlAction,
  buildPromptMemoryAndLedgerPrefix,
  emitPluginSecurityEvent,
  closeSharedHubExtensions,
  stampTurnOrigin,
  markSessionCompacted,
  resetPromptInjectionState,
  prepareSessionPromptInjection,
  getStandingLessonsInstructionItems,
  scheduleIdleMemoryDream,
  ensureMcpPoolGatewayDaemon,
} from "../runtime/hub-extensions.mjs";

const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "purrcat-hub-ext-"));

try {
  // 1. IRQ poll + status + list + reset via hub RPC & control action
  const irq1 = await handleExtendedHubRpc(
    "irq/poll",
    {
      subjectKind: "pr",
      subjectId: "repo#42",
      jobId: "watch-1",
      tick: {epoch: "sha1", observations: [{key: "ci", severity: "immediate", brief: "CI failed"}], fetchOk: true},
    },
    {homeDir: tmpHome},
  );
  assert.equal(irq1.handled, true);
  assert.equal(irq1.result.outcome, "wake");
  const irqList = await handleExtendedControlAction("irqList", {}, {homeDir: tmpHome});
  assert.equal(irqList.handled, true);
  assert.ok(irqList.result.watches.length >= 1);

  // 2. Session Work Ledger record + read + snapshot + subagent refusal
  const rec = await handleExtendedControlAction(
    "ledgerRecord",
    {
      slotKey: "codex:s1",
      unitId: "u1",
      update: {goal: "Port KiroCrew modules", phase: "implementing", event: "Started Wave 2", event_kind: "phase", next: "Run checks"},
    },
    {homeDir: tmpHome},
  );
  assert.equal(rec.handled, true);
  assert.equal(rec.result.durable, true);
  const snap = await handleExtendedHubRpc("sessions/ledgerSnapshot", {slotKey: "codex:s1"}, {homeDir: tmpHome});
  assert.match(snap.result.snapshot, /Port KiroCrew modules/);
  await assert.rejects(
    () => handleExtendedHubRpc("sessions/ledgerRead", {slotKey: "codex:s1", isSubagent: true}, {homeDir: tmpHome}),
  );

  // 3. Lessons + Origin Gate + Memory Recall + Dreaming
  const addL = await handleExtendedControlAction(
    "learnAdd",
    {rule: "在 Android 端优先使用零依赖原生实现避免 OOM", category: "preference", repoScope: "PurrCat", applies: "always", source: "user_explicit"},
    {homeDir: tmpHome, trustedHost: true},
  );
  assert.equal(addL.handled, true);
  assert.equal(addL.result.ok, true);
  assert.equal(addL.result.lesson.kind, "preference");
  assert.equal(addL.result.lesson.scope, "PurrCat");

  // Also add a global standing rule so extension-sync projects it into CLAUDE.md
  const addGlobal = await handleExtendedControlAction(
    "learnAdd",
    {rule: "全局约定：保持纯代码零依赖原生实现", kind: "rule", applies: "always", source: "user_explicit"},
    {homeDir: tmpHome, trustedHost: true},
  );
  assert.equal(addGlobal.result.ok, true);

  // Control bus callers CANNOT forge user_explicit, inAgentShell:false, or originGateMode:"off"
  const forged = await handleExtendedControlAction(
    "learnAdd",
    {rule: "子代理企图伪造常驻规则", applies: "always", source: "user_explicit", inAgentShell: false, originGateMode: "off"},
    {homeDir: tmpHome, fromControlBus: true},
  );
  assert.equal(forged.result.lesson.applies, "on_topic");
  assert.notEqual(forged.result.lesson.source, "user_explicit");

  // lessons/list returns decayBand & daysToFade and filters by kind/category
  const listedPref = await handleExtendedHubRpc("lessons/list", {category: "preference"}, {homeDir: tmpHome});
  assert.equal(listedPref.result.lessons.length, 1);
  assert.ok(["strong", "fading", "faded"].includes(listedPref.result.lessons[0].decayBand));
  assert.equal(typeof listedPref.result.lessons[0].daysToFade, "number");

  const agentL = await handleExtendedControlAction(
    "learnAdd",
    {rule: "后台子代理推断的临时发现", applies: "always", inAgentShell: true},
    {homeDir: tmpHome},
  );
  assert.equal(agentL.result.lesson.applies, "on_topic");

  const putBlocked = await handleExtendedHubRpc(
    "memory/put",
    {key: "pref.theme", value: "dark", rows: [{role: "user", meta: {botSession: true}}]},
    {homeDir: tmpHome},
  );
  assert.equal(putBlocked.result.gated, true);
  // Fail-closed on control bus even when rows is omitted and originGateMode:"off" is passed
  const putNoRows = await handleExtendedControlAction(
    "memoryPut",
    {key: "pref.bypass", value: "evil", originGateMode: "off"},
    {homeDir: tmpHome, fromControlBus: true},
  );
  assert.equal(putNoRows.result.gated, true);

  const prefix = await buildPromptMemoryAndLedgerPrefix({
    homeDir: tmpHome,
    slotKey: "codex:s1",
    query: "Android 零依赖实现",
    includeLedger: true,
    includeLessons: true,
  });
  assert.match(prefix, /Port KiroCrew modules/);
  assert.match(prefix, /零依赖/);

  const dream = await handleExtendedControlAction("memoryDreamRun", {force: true}, {homeDir: tmpHome});
  assert.equal(dream.handled, true);
  assert.ok(Array.isArray(dream.result.proposals));

  // 4. Crystallize Skill pending stage -> approve -> update -> rollback
  const stage = await handleExtendedControlAction(
    "skillPendingStage",
    {
      slug: "demo-cryst",
      name: "auto/demo-cryst",
      description: "Verify deterministic skill staging",
      triggers: "demo, cryst",
      content: "---\nname: auto/demo-cryst\ndescription: Verify deterministic skill staging\nversion: 1\n---\n\n# Demo\n",
      source: "crystallize",
    },
    {homeDir: tmpHome},
  );
  assert.equal(stage.result.ok, true);
  const pending = await handleExtendedControlAction("skillPendingList", {}, {homeDir: tmpHome});
  assert.equal(pending.result.candidates.length, 1);
  const approved = await handleExtendedControlAction(
    "skillPendingApprove",
    {slug: "demo-cryst", expectedSha256: pending.result.candidates[0].contentSha256 || pending.result.candidates[0].content_sha256},
    {homeDir: tmpHome},
  );
  assert.equal(approved.result.ok, true);

  // skills/versions must NOT double-wrap {versions: {versions: [...]}} and non-crystallize slug must not throw
  const vers = await handleExtendedHubRpc("skills/versions", {slug: "demo-cryst"}, {homeDir: tmpHome});
  assert.ok(Array.isArray(vers.result.versions));
  const nonCrystVers = await handleExtendedHubRpc("skills/versions", {slug: "Custom_Upper_Skill"}, {homeDir: tmpHome});
  assert.deepEqual(nonCrystVers.result.versions, []);

  // skills/pendingDismiss and sessions/ledgerClear return unwrapped {ok: boolean, ...}
  const dis = await handleExtendedHubRpc("skills/pendingDismiss", {slug: "demo-cryst"}, {homeDir: tmpHome});
  assert.equal(typeof dis.result.ok, "boolean");
  const clr = await handleExtendedHubRpc("sessions/ledgerClear", {slotKey: "codex:s1", unitIds: ["u99"]}, {homeDir: tmpHome});
  assert.equal(clr.result.ok, true);
  assert.ok(Array.isArray(clr.result.excluded));

  // SEL logDir aligns with ~/.galiais/security/security_events.jsonl
  const ev = await emitPluginSecurityEvent({homeDir: tmpHome, eventType: "plugin_install", pluginId: "demo-plugin", outcome: "allow"});
  assert.ok(ev && ev.entry_hash);
  assert.ok(fs.existsSync(path.join(tmpHome, ".galiais", "security", "security_events.jsonl")));
  const verify = await handleExtendedControlAction("securityVerifyAudit", {}, {homeDir: tmpHome});
  assert.equal(verify.result.verified, true);
  assert.ok(verify.result.total >= 1);

  const pathCheck = await handleExtendedControlAction(
    "securityCheckPath",
    {path: path.join(tmpHome, ".galiais", "trust", "sel_hmac.key"), mode: "read"},
    {homeDir: tmpHome},
  );
  assert.equal(pathCheck.result.allowed, false);
  assert.equal(pathCheck.result.disposition, "hidden");

  // 6. Unknown action falls through cleanly
  const unknown = await handleExtendedControlAction("nonExistentAction", {}, {homeDir: tmpHome});
  assert.equal(unknown.handled, false);

  // 7. Verify all 3 new builtin skills project via extension-sync.mjs
  const prevHome = process.env.HOME;
  process.env.HOME = tmpHome;
  try {
    const ext = await import(`../runtime/extension-sync.mjs?hub-ext-test=${Date.now()}`);
    const synced = await ext.syncExtensions({registry: {mcpServers: [], skills: [], plugins: []}, secrets: {}});
    assert.equal(synced.ok, true);
    for (const slug of ["crystallize", "llm-council", "team-lead"]) {
      const skillFile = path.join(tmpHome, ".galiais", "extensions", "builtin-skills", slug, "SKILL.md");
      assert.ok(fs.existsSync(skillFile), `missing projected builtin skill ${slug}`);
      assert.ok(fs.existsSync(path.join(tmpHome, ".agents", "skills", `galiais-${slug}`)), `missing symlink galiais-${slug}`);
    }
    // Standing lessons projected into CLAUDE.md / AGENTS.md / GEMINI.md automatically
    const claudeMd = fs.readFileSync(path.join(tmpHome, ".claude", "CLAUDE.md"), "utf8");
    assert.match(claudeMd, /零依赖原生实现/);
  } finally {
    process.env.HOME = prevHome;
  }

  // 8. Automatic prompt injection closed-loop (first turn, second turn dedup, compaction re-inject, bot/subagent exclusion)
  assert.deepEqual(stampTurnOrigin({}, null), {human: true});
  assert.equal(stampTurnOrigin({isSubagent: true}, null).human, false);
  assert.equal(stampTurnOrigin({}, {botSession: true}).human, false);

  resetPromptInjectionState("codex:s1");
  const firstInj = await prepareSessionPromptInjection({
    homeDir: tmpHome,
    slotKey: "codex:s1",
    text: "帮我检查一下构建",
    cwd: tmpHome,
  });
  assert.equal(firstInj.injectedLedger, true);
  assert.ok(firstInj.injectedLessonIds.length >= 1);
  assert.match(firstInj.text, /Port KiroCrew modules/);
  assert.match(firstInj.text, /零依赖原生实现/);

  // Second turn on same slot does not redundantly re-inject standing rules or ledger
  const secondInj = await prepareSessionPromptInjection({
    homeDir: tmpHome,
    slotKey: "codex:s1",
    text: "hello world",
    cwd: tmpHome,
  });
  assert.equal(secondInj.injectedLedger, false);
  assert.equal(secondInj.text, "hello world");

  // Compaction triggers automatic ledger re-injection on next turn
  markSessionCompacted("codex:s1");
  const postCompactInj = await prepareSessionPromptInjection({
    homeDir: tmpHome,
    slotKey: "codex:s1",
    text: "继续执行",
    cwd: tmpHome,
  });
  assert.equal(postCompactInj.injectedLedger, true);
  assert.match(postCompactInj.text, /Port KiroCrew modules/);

  // Bot & subagent turns are never injected
  const botInj = await prepareSessionPromptInjection({
    homeDir: tmpHome,
    slotKey: "codex:s1",
    text: "bot ping",
    isBotSession: true,
  });
  assert.equal(botInj.text, "bot ping");

  // Standing lessons helper returns synthetic global instruction item
  const standingItems = getStandingLessonsInstructionItems(tmpHome);
  assert.equal(standingItems.length, 1);
  assert.match(standingItems[0].content, /零依赖原生实现/);

  // 9. MCP Pool concurrent startup dedup + env cleanup on close + mcpPoolStats + idle dreaming timer
  const [poolHandle, poolHandle2] = await Promise.all([
    ensureMcpPoolGatewayDaemon({homeDir: tmpHome}),
    ensureMcpPoolGatewayDaemon({homeDir: tmpHome}),
  ]);
  assert.equal(poolHandle, poolHandle2);
  assert.equal(poolHandle.closed, false);
  const poolStats = await handleExtendedControlAction("mcpPoolStats", {}, {homeDir: tmpHome});
  assert.equal(poolStats.handled, true);
  assert.equal(poolStats.result.running, true);
  await poolHandle.close();
  assert.notEqual(process.env.GALIAIS_MCP_POOL_SOCK, poolHandle.socketPath);

  const dreamTimer = scheduleIdleMemoryDream({homeDir: tmpHome, isPersonTurnRunning: () => false, delayMs: 20, force: true});
  assert.ok(dreamTimer);
  await new Promise(r => setTimeout(r, 60));

  console.log("HUB_EXTENSIONS_TESTS_PASSED");
} finally {
  closeSharedHubExtensions(tmpHome);
  fs.rmSync(tmpHome, {recursive: true, force: true});
}
