import assert from "node:assert/strict";
import fs from "node:fs/promises";
import fsSync from "node:fs";
import os from "node:os";
import path from "node:path";
import {PassThrough} from "node:stream";
import {SpawnGate, StartOrder} from "../runtime/mcp-spawn-gate.mjs";
import {
  buildPoolKey,
  CircuitBreaker,
  maybeSpillMcpResponse,
  cleanupSpillDir,
  PoolAtCapacity,
  BackendUnavailable,
  McpBackendPool,
  startMcpPoolServer,
} from "../runtime/mcp-pool-gateway.mjs";
import {createMcpPoolStub, PoolStubError} from "../runtime/mcp-pool-stub.mjs";

const MOCK_MCP_SERVER = `
const readline = require("node:readline");
const rl = readline.createInterface({input: process.stdin, crlfDelay: Infinity});
let initCount = 0;
let initializedNotifs = 0;
const cancelledIds = [];
const slowTimers = new Map();
function send(obj) { process.stdout.write(JSON.stringify(obj) + "\\n"); }
rl.on("line", line => {
  const s = line.trim();
  if (!s) return;
  const msg = JSON.parse(s);
  if (msg.method === "initialize") {
    initCount += 1;
    const delayMs = Number(process.env.MOCK_INIT_DELAY_MS || 0);
    const reply = () => send({
      jsonrpc: "2.0",
      id: msg.id,
      result: {protocolVersion: "2025-03-26", serverInfo: {name: "mock-mcp", pid: process.pid, initCount}},
    });
    if (delayMs > 0) setTimeout(reply, delayMs);
    else reply();
    return;
  }
  if (msg.method === "notifications/initialized") {
    initializedNotifs += 1;
    return;
  }
  if (msg.method === "notifications/cancelled") {
    const rid = msg.params && msg.params.requestId;
    cancelledIds.push(rid);
    const t = slowTimers.get(rid);
    if (t) {
      clearTimeout(t);
      slowTimers.delete(rid);
      send({jsonrpc: "2.0", id: rid, result: {cancelled: true, upstreamId: rid}});
    }
    return;
  }
  if (msg.method === "tools/call") {
    const name = msg.params && msg.params.name;
    if (name === "echo") {
      const delay = Number(msg.params.delayMs || 0);
      const reply = () => send({
        jsonrpc: "2.0",
        id: msg.id,
        result: {content: [{type: "text", text: String(msg.params.tag || "")}], pid: process.pid, initCount, initializedNotifs},
      });
      if (delay > 0) {
        const t = setTimeout(() => { slowTimers.delete(msg.id); reply(); }, delay);
        slowTimers.set(msg.id, t);
      } else {
        reply();
      }
      return;
    }
    if (name === "big") {
      return send({
        jsonrpc: "2.0",
        id: msg.id,
        result: {content: [{type: "text", text: "A".repeat(4000)}]},
      });
    }
    if (name === "inspect") {
      return send({
        jsonrpc: "2.0",
        id: msg.id,
        result: {pid: process.pid, initCount, initializedNotifs, cancelledIds},
      });
    }
  }
});
`;

function sleep(ms) {
  return new Promise(resolve => setTimeout(resolve, ms));
}

function readJsonLine(stream) {
  return new Promise((resolve, reject) => {
    let buf = "";
    const onData = chunk => {
      buf += chunk.toString("utf8");
      const idx = buf.indexOf("\n");
      if (idx >= 0) {
        stream.off("data", onData);
        stream.off("error", onErr);
        resolve(JSON.parse(buf.slice(0, idx)));
      }
    };
    const onErr = err => {
      stream.off("data", onData);
      reject(err);
    };
    stream.on("data", onData);
    stream.once("error", onErr);
  });
}

async function testPureUnits(tmpDir) {
  // 1. buildPoolKey: ignores agentId/approvalMode/sandboxMode, sorts env, sensitive to security dims
  const k1 = buildPoolKey({
    serverName: "fs",
    command: "node",
    args: ["srv.js"],
    env: {B: "2", A: "1"},
    workDir: "/work/a",
    binaryVersion: "1.0.0",
    osUid: 1000,
    agentId: "codex",
    approvalMode: "auto",
    sandboxMode: "strict",
  });
  const k2 = buildPoolKey({
    serverName: "fs",
    command: "node",
    args: ["srv.js"],
    env: {A: "1", B: "2"},
    workDir: "/work/a",
    binaryVersion: "1.0.0",
    osUid: 1000,
    agentId: "claude",
    approvalMode: "manual",
    sandboxMode: "none",
  });
  const kDiffUid = buildPoolKey({
    serverName: "fs", command: "node", args: ["srv.js"],
    env: {A: "1", B: "2"}, workDir: "/work/a", binaryVersion: "1.0.0", osUid: 1001,
  });
  const kDiffDir = buildPoolKey({
    serverName: "fs", command: "node", args: ["srv.js"],
    env: {A: "1", B: "2"}, workDir: "/work/b", binaryVersion: "1.0.0", osUid: 1000,
  });
  assert.equal(k1.length, 64);
  assert.equal(k1, k2);
  assert.notEqual(k1, kDiffUid);
  assert.notEqual(k1, kDiffDir);

  // 2. CircuitBreaker: fast deaths, cooldown half-open, healthy reset, oldest-OPEN eviction
  let clock = 1_000;
  const cb = new CircuitBreaker({fastDeathThresholdMs: 5000, fastDeathLimit: 3, windowMs: 60_000, openCooldownMs: 10_000, maxKeys: 3, now: () => clock});
  assert.equal(cb.allow("k1"), true);
  cb.recordDeath("k1", 6000); // slow death doesn't trip
  assert.equal(cb.allow("k1"), true);
  cb.recordDeath("k1", 100);
  cb.recordDeath("k1", 200);
  assert.equal(cb.allow("k1"), true);
  cb.recordDeath("k1", 300); // 3rd fast death -> OPEN
  assert.equal(cb.allow("k1"), false);
  clock += 10_000;
  assert.equal(cb.allow("k1"), true, "half-open probe allowed after cooldown");
  assert.equal(cb.allow("k1"), false, "concurrent second probe blocked while half-open probing");
  cb.recordHealthy("k1");
  assert.equal(cb.stateOf("k1"), "closed");
  assert.equal(cb.allow("k1"), true);

  // Oldest-OPEN eviction at maxKeys=3
  const cbEvict = new CircuitBreaker({fastDeathThresholdMs: 5000, fastDeathLimit: 3, windowMs: 60_000, openCooldownMs: 10_000, maxKeys: 3, now: () => clock});
  clock = 50_000;
  for (let i = 0; i < 3; i++) cbEvict.recordDeath("open-old", 50);
  clock = 51_000;
  for (let i = 0; i < 3; i++) cbEvict.recordDeath("open-new", 50);
  clock = 52_000;
  cbEvict.recordDeath("closed-k", 50);
  assert.equal(cbEvict.size, 3);
  clock = 53_000;
  cbEvict.recordDeath("fourth", 50); // triggers eviction -> must evict "open-old"
  assert.equal(cbEvict.size, 3);
  assert.equal(cbEvict.stateOf("open-old"), "closed", "oldest OPEN entry should have been evicted");
  assert.equal(cbEvict.stateOf("open-new"), "open");
}

async function testSpillAndCleanup(tmpDir) {
  const spillDir = path.join(tmpDir, "spill");
  const bigMsg = JSON.stringify({jsonrpc: "2.0", id: 7, result: {content: [{type: "text", text: "X".repeat(2000)}]}});
  const smallMsg = JSON.stringify({jsonrpc: "2.0", id: 8, result: {ok: true}});

  const noSpill = maybeSpillMcpResponse(Buffer.from(smallMsg), "demo", {thresholdBytes: 512, inlinePrefixBytes: 256, spillDir});
  assert.equal(noSpill.spilled, false);

  const spilled = maybeSpillMcpResponse(Buffer.from(bigMsg), "demo", {thresholdBytes: 512, inlinePrefixBytes: 256, spillDir});
  assert.equal(spilled.spilled, true);
  assert.ok(spilled.filePath && fsSync.existsSync(spilled.filePath));
  assert.equal(fsSync.statSync(spillDir).mode & 0o777, 0o700, "spillDir must be 0700");
  assert.equal(fsSync.statSync(spilled.filePath).mode & 0o777, 0o600, "spill file must be 0600");
  const compact = JSON.parse(spilled.lineBuf.toString("utf8"));
  assert.equal(compact.id, 7);
  assert.equal(compact.result._spilled.filePath, spilled.filePath);

  // Symlink spillDir must be refused (fail-open, returns original line untouched)
  const realTarget = path.join(tmpDir, "real-target");
  await fs.mkdir(realTarget, {recursive: true});
  const symDir = path.join(tmpDir, "sym-spill");
  await fs.symlink(realTarget, symDir);
  const symRes = maybeSpillMcpResponse(Buffer.from(bigMsg), "demo", {thresholdBytes: 512, inlinePrefixBytes: 256, spillDir: symDir});
  assert.equal(symRes.spilled, false, "symlink spillDir must fail-open without spilling");
  assert.equal((await fs.readdir(realTarget)).length, 0);

  // cleanupSpillDir refuses symlink files & symlink dirs, removes expired files
  const outsideFile = path.join(tmpDir, "keep-me.txt");
  await fs.writeFile(outsideFile, "important", "utf8");
  await fs.symlink(outsideFile, path.join(spillDir, "evil-link.json"));
  const freshFile = path.join(spillDir, "fresh.json");
  await fs.writeFile(freshFile, "{}", "utf8");
  const oldTime = new Date(Date.now() - 10_000);
  await fs.utimes(spilled.filePath, oldTime, oldTime);

  const symClean = cleanupSpillDir(symDir, 1000);
  assert.equal(symClean.removed, 0);
  const cleaned = cleanupSpillDir(spillDir, 5_000);
  assert.equal(cleaned.removed, 1);
  assert.equal(fsSync.existsSync(spilled.filePath), false);
  assert.equal(fsSync.existsSync(freshFile), true);
  assert.equal(fsSync.existsSync(outsideFile), true, "symlink target must NEVER be deleted");
}

async function testLivePoolAndStubs(tmpDir) {
  const mockScript = path.join(tmpDir, "mock-mcp.cjs");
  await fs.writeFile(mockScript, MOCK_MCP_SERVER, "utf8");
  const spillDir = path.join(tmpDir, "pool-spill");
  const sockPath = path.join(tmpDir, "pool.sock");

  const gate = new SpawnGate({capacity: 1, floor: 1, ceiling: 4, queuedKeepaliveMs: 25});
  const breaker = new CircuitBreaker();
  const pool = new McpBackendPool({
    maxBackends: 2,
    idleTimeoutMs: 120,
    initTimeoutFloorMs: 120,
    spawnGate: gate,
    breaker,
    spillOptions: {thresholdBytes: 1024, inlinePrefixBytes: 256, spillDir},
  });
  const server = await startMcpPoolServer({socketPath: sockPath, pool, spawnGate: gate});

  try {
    assert.equal(fsSync.statSync(sockPath).mode & 0o777, 0o600, "Unix socket must be 0600");

    const baseSpec = {
      socketPath: sockPath,
      serverName: "mock-a",
      command: process.execPath,
      args: [mockScript],
      workDir: tmpDir,
      binaryVersion: "1.0",
      osUid: 1000,
    };

    // Two concurrent stubs sharing identical poolKey -> spawn dedup + initialize cache replay + id rewrite
    const inA = new PassThrough();
    const outA = new PassThrough();
    const inB = new PassThrough();
    const outB = new PassThrough();
    const stubA = createMcpPoolStub({...baseSpec, input: inA, output: outA});
    const stubB = createMcpPoolStub({...baseSpec, input: inB, output: outB});
    const [readyA, readyB] = await Promise.all([stubA.ready, stubB.ready]);
    assert.equal(readyA.poolKey, readyB.poolKey);
    assert.ok(readyA.capabilities.includes("ensure_backend"));
    assert.ok(readyA.capabilities.includes("spawn_queue"));
    assert.ok(readyA.capabilities.includes("poolable_ack"));
    assert.equal(pool.stats().activeBackends, 1, "concurrent stubs must dedup to 1 backend");

    // Stub A sends initialize + notifications/initialized
    const initRespA = readJsonLine(outA);
    inA.write(JSON.stringify({jsonrpc: "2.0", id: 1, method: "initialize", params: {protocolVersion: "2025-03-26"}}) + "\n");
    const rInitA = await initRespA;
    assert.equal(rInitA.id, 1);
    assert.equal(rInitA.result.serverInfo.initCount, 1);
    inA.write(JSON.stringify({jsonrpc: "2.0", method: "notifications/initialized"}) + "\n");

    // Stub B sends initialize -> MUST replay cached result without re-initializing backend
    const initRespB = readJsonLine(outB);
    inB.write(JSON.stringify({jsonrpc: "2.0", id: 99, method: "initialize", params: {protocolVersion: "2025-03-26"}}) + "\n");
    const rInitB = await initRespB;
    assert.equal(rInitB.id, 99);
    assert.equal(rInitB.result.serverInfo.pid, rInitA.result.serverInfo.pid);
    assert.equal(rInitB.result.serverInfo.initCount, 1);
    inB.write(JSON.stringify({jsonrpc: "2.0", method: "notifications/initialized"}) + "\n");

    // Concurrent calls with IDENTICAL id=1 from both stubs + bridge pump exceeding initTimeoutFloorMs (NO timeout!)
    const callA = readJsonLine(outA);
    const callB = readJsonLine(outB);
    inA.write(JSON.stringify({jsonrpc: "2.0", id: 1, method: "tools/call", params: {name: "echo", tag: "from-A", delayMs: 180}}) + "\n");
    inB.write(JSON.stringify({jsonrpc: "2.0", id: 1, method: "tools/call", params: {name: "echo", tag: "from-B", delayMs: 20}}) + "\n");
    const [resA, resB] = await Promise.all([callA, callB]);
    assert.equal(resA.id, 1);
    assert.equal(resB.id, 1);
    assert.equal(resA.result.content[0].text, "from-A");
    assert.equal(resB.result.content[0].text, "from-B");
    assert.equal(resA.result.initCount, 1);
    assert.equal(resA.result.initializedNotifs, 1);

    // notifications/cancelled forwarding with rewritten upstream requestId
    const cancelRespP = readJsonLine(outA);
    inA.write(JSON.stringify({jsonrpc: "2.0", id: 55, method: "tools/call", params: {name: "echo", tag: "cancel-me", delayMs: 5000}}) + "\n");
    await sleep(30);
    inA.write(JSON.stringify({jsonrpc: "2.0", method: "notifications/cancelled", params: {requestId: 55, reason: "user_stop"}}) + "\n");
    const cancelResp = await cancelRespP;
    assert.equal(cancelResp.id, 55);
    assert.equal(cancelResp.result.cancelled, true);

    // Oversized response automatic disk spill
    const bigP = readJsonLine(outA);
    inA.write(JSON.stringify({jsonrpc: "2.0", id: 66, method: "tools/call", params: {name: "big"}}) + "\n");
    const bigRes = await bigP;
    assert.equal(bigRes.id, 66);
    assert.ok(bigRes.result._spilled?.filePath && fsSync.existsSync(bigRes.result._spilled.filePath));

    // Capacity rejection (maxBackends=2): fill 2nd backend while testing queued keepalive on SpawnGate(capacity=1)
    const holdPermit = await gate.acquire({server: "external-hold", priority: StartOrder.FOREGROUND});
    const queuedFrames = [];
    const inC = new PassThrough();
    const outC = new PassThrough();
    const stubC = createMcpPoolStub({
      ...baseSpec,
      serverName: "mock-b",
      input: inC,
      output: outC,
      onQueued: info => queuedFrames.push(info),
    });
    await sleep(60);
    holdPermit.release();
    await stubC.ready;
    assert.ok(queuedFrames.length >= 1, "stub must receive queued keepalive frames while SpawnGate is full");
    assert.equal(pool.stats().activeBackends, 2);

    const inD = new PassThrough();
    const outD = new PassThrough();
    const stubD = createMcpPoolStub({...baseSpec, serverName: "mock-c", input: inD, output: outD});
    await assert.rejects(
      () => stubD.ready,
      err => err instanceof PoolStubError && err.code === "POOL_AT_CAPACITY",
    );

    // Detach all stubs -> idle eviction after idleTimeoutMs (120ms)
    stubA.close();
    stubB.close();
    stubC.close();
    await sleep(220);
    assert.equal(pool.stats().activeBackends, 0, "idle backends with refCount=0 must be evicted");

    // Handshake-only timeout: server with slow init > initTimeoutFloorMs times out
    const slowSpec = {...baseSpec, serverName: "slow-init", env: {MOCK_INIT_DELAY_MS: "400"}};
    const slowEntry = await pool.ensureBackend(slowSpec, {initTimeoutMs: 50}); // floored to 120ms
    await assert.rejects(
      () => pool.sendRpc(slowEntry.poolKey, "direct", {jsonrpc: "2.0", id: 1, method: "initialize", params: {}}),
      err => err instanceof BackendUnavailable && err.reason === "init_timeout",
    );
  } finally {
    pool.close();
    await server.close();
    gate.close();
  }
}

async function runTests() {
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-pool-"));
  try {
    await testPureUnits(tmpDir);
    await testSpillAndCleanup(tmpDir);
    await testLivePoolAndStubs(tmpDir);
  } finally {
    await fs.rm(tmpDir, {recursive: true, force: true});
  }
  console.log("MCP_POOL_GATEWAY_TESTS_PASSED");
}

runTests().catch(err => {
  console.error("test-mcp-pool-gateway FAILED:", err);
  process.exit(1);
});
