#!/usr/bin/env node
// Hash-chained Security Event Log (SEL) unit & cross-process concurrency tests.
import assert from "node:assert/strict";
import {execFileSync, spawn} from "node:child_process";
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {
  GENESIS_HASH,
  SecurityEventLog,
  SelHmacKeyTooShortError,
  appendSecurityEvent,
  readRecentSecurityEvents,
  verifySecurityEventLog,
} from "../runtime/security-event-log.mjs";
import {CREDENTIAL_REDACTION_TAGS} from "../runtime/credential-redactor.mjs";
import {createComputerUseHub} from "../runtime/computer-use-hub.mjs";

const selModuleUrl = new URL("../runtime/security-event-log.mjs", import.meta.url).href;
const tmpRoot = await fsp.mkdtemp(path.join(os.tmpdir(), "purrcat-sel-test-"));

try {
  // 1. Trust root permissions (dir 0700, key 0600, >= 32 bytes) + redaction + hash chaining
  const home1 = path.join(tmpRoot, "home1");
  const sel = new SecurityEventLog({homeDir: home1});
  const e1 = await sel.append({
    event_type: "secret_scan",
    resources: [["ghp", "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789"].join("_")],
    error: "failed postgres://admin:p@ssword@db.local/app " + "z".repeat(600),
    metadata: {header: "Authorization: Bearer superSecretBearer123456"},
  });
  const e2 = await sel.append({event_type: "policy_check", metadata: {ok: true}});
  const e3 = await sel.append({event_type: "session_end", metadata: {seq: 3}});

  assert.equal(e1.prev_hash, GENESIS_HASH);
  assert.equal(e2.prev_hash, e1.entry_hash);
  assert.equal(e3.prev_hash, e2.entry_hash);
  assert.equal(e1.resources[0], CREDENTIAL_REDACTION_TAGS.DIRECT);
  assert.ok(!e1.error.includes("p@ssword") && e1.error.length <= 500);
  assert.equal(e1.metadata.header, `Authorization: Bearer ${CREDENTIAL_REDACTION_TAGS.DIRECT}`);

  const trustStat = await fsp.lstat(sel.trustDir);
  const keyStat = await fsp.lstat(sel.keyPath);
  assert.equal(trustStat.mode & 0o777, 0o700);
  assert.equal(keyStat.mode & 0o777, 0o600);
  assert.ok(keyStat.size >= 32);

  const v1 = await sel.verifyIntegrity();
  assert.equal(v1.verified, true);
  assert.equal(v1.total, 3);
  assert.equal(v1.valid, 3);
  assert.equal(v1.tampered, 0);
  assert.equal(v1.chainBreaks, 0);
  assert.equal(v1.hmacMismatches, 0);

  // 2. Short HMAC key (< 32 bytes) throws SelHmacKeyTooShortError
  const homeShort = path.join(tmpRoot, "home-short");
  const shortTrust = path.join(homeShort, ".galiais", "trust");
  await fsp.mkdir(shortTrust, {recursive: true, mode: 0o700});
  await fsp.writeFile(path.join(shortTrust, "sel_hmac.key"), Buffer.alloc(16, 0x41), {mode: 0o600});
  const selShort = new SecurityEventLog({homeDir: homeShort});
  await assert.rejects(() => selShort.append({event_type: "x"}), err => err instanceof SelHmacKeyTooShortError);
  await fsp.mkdir(selShort.logDir, {recursive: true, mode: 0o700});
  await fsp.writeFile(selShort.logFile, JSON.stringify({ts: 1, prev_hash: GENESIS_HASH, entry_hash: "a".repeat(64)}) + "\n");
  await assert.rejects(() => selShort.verifyIntegrity(), err => err instanceof SelHmacKeyTooShortError);

  // 3. Symlink refusal on trustDir, keyPath, logFile + FIFO refusal without hanging
  const homeSym = path.join(tmpRoot, "home-sym");
  await fsp.mkdir(path.join(homeSym, ".galiais"), {recursive: true});
  const realDir = path.join(tmpRoot, "real-trust");
  await fsp.mkdir(realDir, {recursive: true, mode: 0o700});
  await fsp.symlink(realDir, path.join(homeSym, ".galiais", "trust"));
  const selSymDir = new SecurityEventLog({homeDir: homeSym});
  await assert.rejects(() => selSymDir.append({event_type: "x"}), /符号链接/);

  const homeSymLog = path.join(tmpRoot, "home-symlog");
  const selSymLog = new SecurityEventLog({homeDir: homeSymLog});
  await fsp.mkdir(selSymLog.logDir, {recursive: true, mode: 0o700});
  const targetLog = path.join(tmpRoot, "target.jsonl");
  await fsp.writeFile(targetLog, "");
  await fsp.symlink(targetLog, selSymLog.logFile);
  const symRes = await selSymLog.verifyIntegrity();
  assert.equal(symRes.verified, false);
  assert.equal(symRes.errors[0]?.reason, "symlink_refused");

  const homeFifo = path.join(tmpRoot, "home-fifo");
  const selFifo = new SecurityEventLog({homeDir: homeFifo});
  await fsp.mkdir(selFifo.logDir, {recursive: true, mode: 0o700});
  let hasMkfifo = false;
  try { execFileSync("mkfifo", [selFifo.logFile], {stdio: "pipe"}); hasMkfifo = true; } catch {}
  if (hasMkfifo) {
    const fifoRes = await selFifo.verifyIntegrity();
    assert.equal(fifoRes.verified, false);
    assert.equal(fifoRes.errors[0]?.reason, "non_regular_file_refused");
  }

  // 4. Tamper detection: payload modification & deleted middle line
  const rawLines = (await fsp.readFile(sel.logFile, "utf8")).trim().split("\n");
  const modifiedLines = [...rawLines];
  const rec2 = JSON.parse(modifiedLines[1]);
  rec2.metadata = {ok: false};
  modifiedLines[1] = JSON.stringify(rec2);
  await fsp.writeFile(sel.logFile, modifiedLines.join("\n") + "\n");
  const vMod = await sel.verifyIntegrity();
  assert.equal(vMod.verified, false);
  assert.equal(vMod.hmacMismatches, 1);
  assert.equal(vMod.tampered, 1);

  // Deleted middle entry -> chain break
  await fsp.writeFile(sel.logFile, [rawLines[0], rawLines[2]].join("\n") + "\n");
  const vDel = await sel.verifyIntegrity();
  assert.equal(vDel.verified, false);
  assert.equal(vDel.chainBreaks, 1);
  assert.equal(vDel.tampered, 1);

  // 5. Safe rotation + retention + independent genesis chains + sel_rotation metadata check
  const homeRot = path.join(tmpRoot, "home-rot");
  const selRot = new SecurityEventLog({homeDir: homeRot, maxFileBytes: 550, maxRotatedFiles: 3});
  for (let i = 0; i < 16; i++) {
    await selRot.append({event_type: "rot_evt", metadata: {idx: i, pad: "x".repeat(90)}});
  }
  const rotatedSegs = await selRot.listRotatedSegments();
  assert.ok(rotatedSegs.length >= 1 && rotatedSegs.length <= 3, `Expected 1..3 rotated segments, got ${rotatedSegs.length}`);

  let lastClosedHash = "";
  for (const seg of rotatedSegs) {
    const vSeg = await selRot.verifyIntegrity(seg);
    assert.equal(vSeg.verified, true, `Rotated segment ${seg} must verify independently`);
    const segLines = (await fsp.readFile(seg, "utf8")).trim().split("\n");
    assert.equal(JSON.parse(segLines[0]).prev_hash, GENESIS_HASH, "Each rotated segment starts from GENESIS_HASH");
    if (seg === rotatedSegs[0]) {
      lastClosedHash = JSON.parse(segLines.at(-1)).entry_hash;
    }
  }
  const liveVerify = await selRot.verifyIntegrity();
  assert.equal(liveVerify.verified, true);
  const liveLines = (await fsp.readFile(selRot.logFile, "utf8")).trim().split("\n");
  const firstLive = JSON.parse(liveLines[0]);
  assert.equal(firstLive.event_type, "sel_rotation");
  assert.equal(firstLive.prev_hash, GENESIS_HASH);
  assert.ok(typeof firstLive.metadata.closed_segment === "string" && firstLive.metadata.closed_segment.startsWith("security_events."));
  assert.ok(Number(firstLive.metadata.closed_bytes) > 0);
  assert.ok(!JSON.stringify(firstLive).includes(lastClosedHash), "sel_rotation MUST NOT include closed segment final entry_hash");

  // 6. recent({ limit, since, until }) backward tail read
  const homeRec = path.join(tmpRoot, "home-recent");
  const selRec = new SecurityEventLog({homeDir: homeRec});
  const baseTs = 1_700_000_000_000;
  for (let i = 0; i < 8; i++) {
    await selRec.append({ts: baseTs + i * 1000, event_type: "tick", metadata: {i}});
  }
  const top3 = await selRec.recent({limit: 3});
  assert.equal(top3.length, 3);
  assert.deepEqual(top3.map(e => e.metadata.i), [7, 6, 5]);
  const windowEvents = await selRec.recent({limit: 20, since: baseTs + 2000, until: baseTs + 5000});
  assert.deepEqual(windowEvents.map(e => e.metadata.i), [5, 4, 3, 2]);

  // 7. Cross-process serialization via SQLite BEGIN IMMEDIATE (3 workers x 5 appends = 15 chained entries)
  const homeProc = path.join(tmpRoot, "home-proc");
  const childCode = `
    import {SecurityEventLog} from ${JSON.stringify(selModuleUrl)};
    const sel = new SecurityEventLog({homeDir: process.env.SEL_HOME});
    for (let i = 0; i < 5; i++) {
      await sel.append({event_type: "worker_evt", metadata: {worker: process.env.SEL_WORKER, i}});
    }
  `;
  await Promise.all([1, 2, 3].map(w => new Promise((resolve, reject) => {
    const child = spawn(process.execPath, ["--input-type=module", "-e", childCode], {
      env: {...process.env, SEL_HOME: homeProc, SEL_WORKER: String(w)},
      stdio: ["ignore", "pipe", "pipe"],
    });
    let stderr = "";
    child.stderr.on("data", d => { stderr += d.toString(); });
    child.once("error", reject);
    child.once("exit", code => (code === 0 ? resolve() : reject(new Error(`worker ${w} exited ${code}: ${stderr}`))));
  })));
  const procVerify = await verifySecurityEventLog({homeDir: homeProc});
  assert.equal(procVerify.verified, true);
  assert.equal(procVerify.total, 15);
  assert.equal(procVerify.valid, 15);
  assert.equal(procVerify.chainBreaks, 0);
  assert.equal(procVerify.hmacMismatches, 0);

  // 8. Convenience exports round-trip
  const homeConv = path.join(tmpRoot, "home-conv");
  await appendSecurityEvent({event_type: "conv_a"}, {homeDir: homeConv});
  await appendSecurityEvent({event_type: "conv_b"}, {homeDir: homeConv});
  assert.equal((await verifySecurityEventLog({homeDir: homeConv})).total, 2);
  assert.deepEqual((await readRecentSecurityEvents({homeDir: homeConv, limit: 2})).map(e => e.event_type), ["conv_b", "conv_a"]);

  // 9. ComputerUseHub audit wired through SEL + integrity summary + verify_audit
  const homePc = path.join(tmpRoot, "home-pc");
  const hub = createComputerUseHub({home: homePc});
  await hub.hosts({action: "add", id: "desk", address: "127.0.0.1", port: 29840, token: "secret-tok-1234", transport: "lan"});
  const auditRes = await hub.hosts({action: "audit", limit: 20});
  assert.equal(auditRes.ok, true);
  assert.ok(auditRes.entries.length >= 1);
  assert.equal(auditRes.integrity.verified, true);
  assert.equal(auditRes.integrity.valid, auditRes.integrity.total);

  // Tamper audit.jsonl directly -> verify_audit catches it
  const auditFile = path.join(homePc, ".galiais", "computer-use", "audit.jsonl");
  const auditText = await fsp.readFile(auditFile, "utf8");
  await fsp.writeFile(auditFile, auditText.replace('"host_add"', '"host_evil"'));
  const verifyAfterTamper = await hub.hosts({action: "verify_audit"});
  assert.equal(verifyAfterTamper.ok, true);
  assert.equal(verifyAfterTamper.integrity.verified, false);
  assert.ok(verifyAfterTamper.integrity.tampered >= 1);
  hub.dispose();

  console.log("SECURITY_EVENT_LOG_TESTS_PASSED");
} finally {
  await fsp.rm(tmpRoot, {recursive: true, force: true});
}
