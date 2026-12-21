import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {spawn} from "node:child_process";
import {
  LivenessVerdict,
  LivenessEvidence,
  readPidStat,
  iterDescendantPids,
  readPidIoBytes,
  isPidStuckOnStdin,
  hasEstablishedTcpSocket,
  SessionLivenessOracle,
  createProcessStallGuard,
} from "../runtime/liveness-oracle.mjs";
import {AcpDriver, AcpStreamStallError} from "../runtime/acp-driver.mjs";
import {PiRpcDriver} from "../runtime/pi-rpc-driver.mjs";

function makeFakeProc() {
  return fs.mkdtempSync(path.join(os.tmpdir(), "purrcat-fake-proc-"));
}

function writeProcPid(procRoot, pid, {
  comm = "node",
  state = "S",
  ppid = 1,
  utime = 10,
  stime = 5,
  cutime = 0,
  cstime = 0,
  startTicks = 1000,
  children = [],
  writeChildren = true,
  rchar = 100,
  wchar = 50,
  wchan = "",
  syscall = "",
  fds = {},
  fdinfo = {},
  tcpRows = null,
  tcp6Rows = null,
} = {}) {
  const dir = path.join(procRoot, String(pid));
  fs.mkdirSync(path.join(dir, "task", String(pid)), {recursive: true});
  // stat fields: pid (comm) state ppid pgrp session tty_nr tpgid flags minflt cminflt majflt cmajflt utime stime cutime cstime priority nice num_threads itrealvalue starttime
  const statLine = `${pid} (${comm}) ${state} ${ppid} 1 1 0 -1 0 0 0 0 0 ${utime} ${stime} ${cutime} ${cstime} 20 0 1 0 ${startTicks} 0 0\n`;
  fs.writeFileSync(path.join(dir, "stat"), statLine);
  const childrenPath = path.join(dir, "task", String(pid), "children");
  if (writeChildren) {
    fs.writeFileSync(childrenPath, children.join(" "));
  } else {
    try { fs.unlinkSync(childrenPath); } catch {}
  }
  if (rchar !== null && wchar !== null) {
    fs.writeFileSync(path.join(dir, "io"), `rchar: ${rchar}\nwchar: ${wchar}\n`);
  }
  if (wchan) fs.writeFileSync(path.join(dir, "wchan"), `${wchan}\n`);
  if (syscall) fs.writeFileSync(path.join(dir, "syscall"), `${syscall}\n`);
  if (fds && Object.keys(fds).length > 0) {
    const fdDir = path.join(dir, "fd");
    fs.mkdirSync(fdDir, {recursive: true});
    for (const [fd, target] of Object.entries(fds)) {
      const linkPath = path.join(fdDir, String(fd));
      try { fs.unlinkSync(linkPath); } catch {}
      fs.symlinkSync(target, linkPath);
    }
  }
  if (fdinfo && Object.keys(fdinfo).length > 0) {
    const fdInfoDir = path.join(dir, "fdinfo");
    fs.mkdirSync(fdInfoDir, {recursive: true});
    for (const [fd, flagsOctal] of Object.entries(fdinfo)) {
      fs.writeFileSync(path.join(fdInfoDir, String(fd)), `pos:\t0\nflags:\t${flagsOctal}\nmnt_id:\t14\n`);
    }
  }
  const tcpHeader = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n";
  if (tcpRows !== null) {
    fs.mkdirSync(path.join(dir, "net"), {recursive: true});
    fs.writeFileSync(path.join(dir, "net", "tcp"), tcpHeader + tcpRows.join("\n") + "\n");
  }
  if (tcp6Rows !== null) {
    fs.mkdirSync(path.join(dir, "net"), {recursive: true});
    fs.writeFileSync(path.join(dir, "net", "tcp6"), tcpHeader + tcp6Rows.join("\n") + "\n");
  }
}

async function testFakeProcReadersAndVerdicts() {
  const procRoot = makeFakeProc();
  try {
    // 1. comm with spaces/parens + recursive descendants
    writeProcPid(procRoot, 100, {
      comm: "node worker (main)",
      state: "S",
      utime: 20,
      stime: 10,
      startTicks: 500,
      children: [101],
      rchar: 1000,
      wchar: 200,
      fds: {3: "socket:[9999]"},
      tcpRows: ["   0: 0100007F:9999 0100007F:01BB 01 00000000:00000000 00:00000000 00000000  1000        0 9999 1 0"],
    });
    writeProcPid(procRoot, 101, {
      comm: "gradle (daemon)",
      state: "R",
      utime: 40,
      stime: 5,
      startTicks: 520,
      children: [102],
      rchar: 500,
      wchar: 500,
    });
    writeProcPid(procRoot, 102, {
      comm: "javac",
      state: "R",
      utime: 10,
      stime: 0,
      startTicks: 530,
      rchar: 0,
      wchar: 0,
    });

    const st = readPidStat(procRoot, 100);
    assert.deepEqual(st, {state: "S", cpuTicks: 30, startTicks: 500});
    const tree = iterDescendantPids(procRoot, 100);
    assert.equal(tree.childrenReadable, true);
    assert.deepEqual(new Set(tree.pids), new Set([100, 101, 102]));
    assert.equal(readPidIoBytes(procRoot, 100), 1200);
    assert.equal(hasEstablishedTcpSocket(procRoot, 100, tree.pids), true);

    // 2. Baseline -> SAMPLING; moving CPU/IO -> WORKING; hardCap -> HARD_CAP_REACHED
    let clock = 10_000;
    const oracle = new SessionLivenessOracle({
      pid: 100,
      procRoot,
      now: () => clock,
      sampleMinMs: 1_000,
      hardCapMs: 60_000,
      deadFlatThreshold: 3,
      stuckInputThreshold: 2,
    });
    const s0 = oracle.probe({hasActiveTools: true});
    assert.equal(s0.verdict, LivenessVerdict.UNKNOWN);
    assert.equal(s0.evidence, LivenessEvidence.SAMPLING);

    clock += 2_000;
    writeProcPid(procRoot, 102, {comm: "javac", state: "R", utime: 35, stime: 2, startTicks: 530, rchar: 10, wchar: 20});
    const s1 = oracle.probe({hasActiveTools: true});
    assert.equal(s1.verdict, LivenessVerdict.WORKING);
    assert.equal(s1.evidence, LivenessEvidence.TOOL_TREE_ACTIVE);
    assert.ok(s1.cpuDelta >= 27);

    // Hard cap exceeded stops indefinite WORKING
    clock += 70_000;
    writeProcPid(procRoot, 102, {comm: "javac", state: "R", utime: 90, stime: 2, startTicks: 530, rchar: 50, wchar: 50});
    const sCap = oracle.probe({hasActiveTools: true});
    assert.equal(sCap.verdict, LivenessVerdict.UNKNOWN);
    assert.equal(sCap.evidence, LivenessEvidence.HARD_CAP_REACHED);

    // 3. STUCK_INPUT: non-root child blocked in aarch64 SYS_read(63) on TTY fd=0, ONLY when hasActiveTools && !multiTenant
    oracle.reset();
    oracle.probe({hasActiveTools: true});
    writeProcPid(procRoot, 102, {
      comm: "read_prompt",
      state: "S",
      ppid: 101,
      utime: 90,
      stime: 2,
      startTicks: 530,
      rchar: 50,
      wchar: 50,
      wchan: "n_tty_read",
      syscall: "63 0x0 0x7fff 0x100 0 0 0",
      fds: {0: "/dev/pts/0"},
    });
    assert.equal(isPidStuckOnStdin(procRoot, 102, [100, 101, 102]), true);
    // Must NEVER emit STUCK_INPUT during model-wait (hasActiveTools: false)
    clock += 2_000;
    const mwFlat1 = oracle.probe({hasActiveTools: false});
    assert.notEqual(mwFlat1.verdict, LivenessVerdict.STUCK_INPUT);
    clock += 2_000;
    const mwFlat2 = oracle.probe({hasActiveTools: false});
    assert.notEqual(mwFlat2.verdict, LivenessVerdict.STUCK_INPUT);

    // Must NEVER emit STUCK_INPUT in multi-tenant even with active tools
    const mtStuck = new SessionLivenessOracle({
      pid: 100,
      procRoot,
      now: () => clock,
      sampleMinMs: 1_000,
      multiTenant: true,
      stuckInputThreshold: 1,
    });
    mtStuck.probe({hasActiveTools: true});
    clock += 2_000;
    const mtStuckRes = mtStuck.probe({hasActiveTools: true});
    assert.equal(mtStuckRes.verdict, LivenessVerdict.UNKNOWN);
    assert.equal(mtStuckRes.evidence, LivenessEvidence.TOOL_TREE_FLAT);

    // Single-tenant + active tools DOES catch TTY child as STUCK_INPUT after 2 consecutive flat probes
    oracle.reset();
    oracle.probe({hasActiveTools: true});
    clock += 2_000;
    const flat1 = oracle.probe({hasActiveTools: true});
    assert.equal(flat1.verdict, LivenessVerdict.UNKNOWN); // requires 2 consecutive flat samples
    clock += 2_000;
    const flat2 = oracle.probe({hasActiveTools: true});
    assert.equal(flat2.verdict, LivenessVerdict.STUCK_INPUT);
    assert.equal(flat2.evidence, LivenessEvidence.STDIN_BLOCKED);

    // 4. Model-wait: established socket flat -> ESTABLISHED_FLAT; no socket respects minNoSocketDeadMs then -> DEAD
    writeProcPid(procRoot, 100, {
      comm: "node",
      state: "S",
      utime: 20,
      stime: 10,
      startTicks: 500,
      children: [],
      rchar: 1000,
      wchar: 200,
      fds: {3: "socket:[9999]"},
      tcpRows: ["   0: 0100007F:9999 0100007F:01BB 01 00000000:00000000 00:00000000 00000000  1000        0 9999 1 0"],
    });
    oracle.reset();
    oracle.probe({hasActiveTools: false});
    clock += 2_000;
    const est = oracle.probe({hasActiveTools: false});
    assert.equal(est.verdict, LivenessVerdict.UNKNOWN);
    assert.equal(est.evidence, LivenessEvidence.ESTABLISHED_FLAT);

    // Close TCP socket -> stays UNKNOWN during minNoSocketDeadMs (429/503 retry backoff protection), then DEAD
    writeProcPid(procRoot, 100, {
      comm: "node",
      state: "S",
      utime: 20,
      stime: 10,
      startTicks: 500,
      children: [],
      rchar: 1000,
      wchar: 200,
      fds: {3: "socket:[9999]"},
      tcpRows: [],
    });
    oracle.reset();
    oracle.probe({hasActiveTools: false});
    clock += 2_000;
    assert.equal(oracle.probe({hasActiveTools: false}).verdict, LivenessVerdict.UNKNOWN);
    clock += 2_000;
    assert.equal(oracle.probe({hasActiveTools: false}).verdict, LivenessVerdict.UNKNOWN);
    clock += 2_000;
    const earlyFlat = oracle.probe({hasActiveTools: false});
    assert.equal(earlyFlat.verdict, LivenessVerdict.UNKNOWN, "Must not false-DEAD before minNoSocketDeadMs");
    assert.equal(earlyFlat.evidence, LivenessEvidence.COUNTERS_FLAT);
    clock += 60_000;
    const dead = oracle.probe({hasActiveTools: false});
    assert.equal(dead.verdict, LivenessVerdict.DEAD);
    assert.equal(dead.evidence, LivenessEvidence.NO_BACKEND_SOCKET_FLAT);

    // 5. Dynamic multiTenant predicate: degrades while shared=true, catches DEAD/STUCK_INPUT when shared=false
    let shared = true;
    const dynMt = new SessionLivenessOracle({
      pid: 100,
      procRoot,
      now: () => clock,
      sampleMinMs: 1_000,
      multiTenant: () => shared,
      minNoSocketDeadMs: 0,
      deadFlatThreshold: 2,
    });
    dynMt.probe({hasActiveTools: false});
    clock += 2_000;
    dynMt.probe({hasActiveTools: false});
    clock += 2_000;
    const mtRes = dynMt.probe({hasActiveTools: false});
    assert.equal(mtRes.verdict, LivenessVerdict.UNKNOWN);
    assert.equal(mtRes.evidence, LivenessEvidence.SHARED_TREE);
    shared = false;
    clock += 2_000;
    const singleRes = dynMt.probe({hasActiveTools: false});
    assert.equal(singleRes.verdict, LivenessVerdict.DEAD);
    assert.equal(singleRes.evidence, LivenessEvidence.NO_BACKEND_SOCKET_FLAT);

    // 6. OS PID reuse (root startTicks changed) -> immediate DEAD (ROOT_EXITED) even inside sampleMinMs
    oracle.reset();
    oracle.probe({hasActiveTools: false});
    writeProcPid(procRoot, 100, {comm: "other_proc", state: "S", utime: 5, stime: 1, startTicks: 9999});
    const reused = oracle.probe({hasActiveTools: false});
    assert.equal(reused.verdict, LivenessVerdict.DEAD);
    assert.equal(reused.evidence, LivenessEvidence.ROOT_EXITED);

    // 7. Zombie / vanished root -> immediate DEAD
    writeProcPid(procRoot, 100, {comm: "node", state: "Z", utime: 20, stime: 10, startTicks: 500});
    const zombie = oracle.probe({hasActiveTools: false});
    assert.equal(zombie.verdict, LivenessVerdict.DEAD);
    assert.equal(zombie.evidence, LivenessEvidence.ROOT_EXITED);

    // 8. Missing procRoot degrades safely to UNKNOWN (never false-kills)
    const unavail = new SessionLivenessOracle({pid: 100, procRoot: path.join(procRoot, "nope")});
    const uRes = unavail.probe({});
    assert.equal(uRes.verdict, LivenessVerdict.UNKNOWN);
    assert.equal(uRes.evidence, LivenessEvidence.PROC_UNAVAILABLE);
    assert.ok(Number.isInteger(unavail.now()) && unavail.now() >= 0, "Default clock must be monotonic integer ms");
  } finally {
    fs.rmSync(procRoot, {recursive: true, force: true});
  }
}

async function testStallGuardBehavior() {
  const procRoot = makeFakeProc();
  try {
    let clock = 50_000;
    writeProcPid(procRoot, 200, {comm: "worker", state: "R", utime: 10, stime: 0, startTicks: 700, rchar: 100, wchar: 0});
    let stalled = null;
    let activeTools = true;
    const guard = createProcessStallGuard({
      getPid: () => 200,
      stallTimeoutMs: 5_000,
      toolStallTimeoutMs: 12_000,
      tickIntervalMs: 60_000, // drive deterministically via probeNow()
      procRoot,
      now: () => clock,
      hasActiveTools: () => activeTools,
      onStall: detail => { stalled = detail; },
    });
    // Baseline
    guard.probeNow();
    assert.equal(stalled, null);

    // Active CPU keeps refreshing progress well past base stallTimeoutMs (5s) and toolStallTimeoutMs (12s)
    for (let i = 1; i <= 4; i++) {
      clock += 4_000;
      writeProcPid(procRoot, 200, {comm: "worker", state: "R", utime: 10 + i * 25, stime: 0, startTicks: 700, rchar: 100 + i * 50, wchar: 0});
      const r = guard.probeNow();
      assert.equal(r.verdict, LivenessVerdict.WORKING);
      assert.equal(stalled, null);
    }

    // Now tool freezes flat: should NOT stall at +5s, SHOULD stall at +12s (toolStallTimeoutMs)
    clock += 6_000;
    guard.probeNow();
    assert.equal(stalled, null);
    clock += 7_000;
    guard.probeNow();
    assert.ok(stalled, "frozen active tool must eventually trip toolStallTimeoutMs");
    assert.equal(stalled.evidence, LivenessEvidence.TOOL_TREE_FLAT);
    guard.stop();
  } finally {
    fs.rmSync(procRoot, {recursive: true, force: true});
  }
}

async function testRealLinuxProcIntegration() {
  if (process.platform !== "linux" || !fs.existsSync("/proc/self/stat")) return;
  const child = spawn(process.execPath, ["-e", "let x = 0; setInterval(() => { for (let i = 0; i < 2e6; i++) x += i; }, 20);"], {
    stdio: "ignore",
  });
  try {
    const oracle = new SessionLivenessOracle({pid: child.pid, sampleMinMs: 50});
    const b = oracle.probe({hasActiveTools: true});
    assert.equal(b.verdict, LivenessVerdict.UNKNOWN);
    assert.equal(b.evidence, LivenessEvidence.SAMPLING);

    await new Promise(r => setTimeout(r, 250));
    const w = oracle.probe({hasActiveTools: true});
    assert.equal(w.verdict, LivenessVerdict.WORKING);
    assert.ok(w.cpuDelta > 0 || (w.ioDelta !== null && w.ioDelta > 0));

    child.kill("SIGKILL");
    await new Promise(r => child.once("close", r));
    const d = oracle.probe({hasActiveTools: true});
    assert.equal(d.verdict, LivenessVerdict.DEAD);
    assert.equal(d.evidence, LivenessEvidence.ROOT_EXITED);
  } finally {
    try { child.kill("SIGKILL"); } catch {}
  }
}

async function testAcpDriverStallErrorSurface() {
  const errDead = new AcpStreamStallError(300_000, {verdict: "dead", evidence: "no_backend_socket_flat"});
  assert.equal(errDead.livenessVerdict, "dead");
  assert.equal(errDead.livenessEvidence, "no_backend_socket_flat");
  assert.match(errDead.message, /上游连接已断开/);

  const errStuck = new AcpStreamStallError(300_000, {verdict: "stuck_input", evidence: "stdin_blocked"});
  assert.equal(errStuck.livenessVerdict, "stuck_input");
  assert.match(errStuck.message, /非交互/);

  // Verify real AcpDriver uses createProcessStallGuard & clears it cleanly
  const drv = new AcpDriver({
    agentId: "test-agent",
    manifest: {id: "test-agent", launch: {command: process.execPath, args: []}},
    env: process.env,
    cwd: os.tmpdir(),
  });
  assert.equal(typeof drv.clearPromptWatcher, "function");
}

async function testPerPidDeltaAndCutime() {
  const procRoot = makeFakeProc();
  try {
    let clock = 1_000;
    // Root(100) + heavy child(101: cpu=5000) + steady child(102: cpu=10)
    writeProcPid(procRoot, 100, {comm: "agent", state: "S", utime: 20, stime: 10, cutime: 0, cstime: 0, startTicks: 500, children: [101, 102], rchar: 100, wchar: 0});
    writeProcPid(procRoot, 101, {comm: "heavy_link", state: "R", ppid: 100, utime: 4500, stime: 500, startTicks: 510, rchar: 9000, wchar: 9000});
    writeProcPid(procRoot, 102, {comm: "worker", state: "R", ppid: 100, utime: 10, stime: 0, startTicks: 520, rchar: 50, wchar: 0});

    const oracle = new SessionLivenessOracle({pid: 100, procRoot, now: () => clock, sampleMinMs: 500});
    assert.equal(oracle.probe({hasActiveTools: true}).evidence, LivenessEvidence.SAMPLING);

    // Heavy child(101) disappears; aggregate total drops from 5040 -> 55, yet child(102) gained +15 CPU ticks!
    clock += 1_000;
    writeProcPid(procRoot, 100, {comm: "agent", state: "S", utime: 20, stime: 10, cutime: 0, cstime: 0, startTicks: 500, children: [102], rchar: 100, wchar: 0});
    fs.rmSync(path.join(procRoot, "101"), {recursive: true, force: true});
    writeProcPid(procRoot, 102, {comm: "worker", state: "R", ppid: 100, utime: 25, stime: 0, startTicks: 520, rchar: 50, wchar: 0});
    const afterHeavyExit = oracle.probe({hasActiveTools: true});
    assert.equal(afterHeavyExit.verdict, LivenessVerdict.WORKING);
    assert.equal(afterHeavyExit.cpuDelta, 15, "Disappearing heavy child must never clamp surviving child delta to 0");

    // Newly spawned short child(103) appears while child(102) exits -> new PID ticks count as progress
    clock += 1_000;
    writeProcPid(procRoot, 100, {comm: "agent", state: "S", utime: 20, stime: 10, cutime: 0, cstime: 0, startTicks: 500, children: [103], rchar: 100, wchar: 0});
    fs.rmSync(path.join(procRoot, "102"), {recursive: true, force: true});
    writeProcPid(procRoot, 103, {comm: "cc", state: "R", ppid: 100, utime: 8, stime: 2, startTicks: 600, rchar: 200, wchar: 100});
    const newChildRes = oracle.probe({hasActiveTools: true});
    assert.equal(newChildRes.verdict, LivenessVerdict.WORKING);
    assert.equal(newChildRes.cpuDelta, 10);

    // Short-lived child reaped between probes: parent's cutime + cstime rises -> readPidStat & oracle see progress!
    clock += 1_000;
    fs.rmSync(path.join(procRoot, "103"), {recursive: true, force: true});
    writeProcPid(procRoot, 100, {comm: "agent", state: "S", utime: 20, stime: 10, cutime: 35, cstime: 5, startTicks: 500, children: [], rchar: 100, wchar: 0});
    assert.equal(readPidStat(procRoot, 100).cpuTicks, 70);
    const reapedRes = oracle.probe({hasActiveTools: true});
    assert.equal(reapedRes.verdict, LivenessVerdict.WORKING);
    assert.equal(reapedRes.cpuDelta, 40, "Parent cutime+cstime must count reaped short-lived build children");
  } finally {
    fs.rmSync(procRoot, {recursive: true, force: true});
  }
}

async function testChildrenFallbackAndDegrade() {
  const procRoot = makeFakeProc();
  try {
    // 1. FIFO BFS ordering + PPID scan fallback when task/<tid>/children is absent
    writeProcPid(procRoot, 100, {comm: "root", ppid: 1, writeChildren: false, fds: {3: "socket:[1111]"}, tcpRows: []});
    writeProcPid(procRoot, 101, {comm: "c1", ppid: 100, writeChildren: false});
    writeProcPid(procRoot, 102, {comm: "c2", ppid: 100, writeChildren: false});
    writeProcPid(procRoot, 103, {comm: "gc1", ppid: 101, writeChildren: false});
    writeProcPid(procRoot, 999, {comm: "unrelated", ppid: 1, writeChildren: false});

    const fb = iterDescendantPids(procRoot, 100);
    assert.equal(fb.childrenReadable, true, "PPID scan fallback must succeed when /proc is readable");
    assert.equal(fb.pids[0], 100);
    assert.deepEqual(new Set(fb.pids.slice(1, 3)), new Set([101, 102]), "FIFO BFS must visit direct children before grandchildren");
    assert.equal(fb.pids[3], 103);
    assert.ok(!fb.pids.includes(999));

    // 2. When task/children is absent AND /proc cannot be listed (execute-only 0o111, like Android SELinux),
    // iterDescendantPids returns childrenReadable=false and probe() degrades to UNKNOWN (COUNTERS_FLAT), never DEAD!
    if (process.getuid?.() !== 0) {
      const restrictedProc = makeFakeProc();
      try {
        writeProcPid(restrictedProc, 200, {
          comm: "agent",
          ppid: 1,
          writeChildren: false,
          fds: {3: "socket:[2222]"},
          tcpRows: [],
        });
        fs.chmodSync(restrictedProc, 0o111);
        const res = iterDescendantPids(restrictedProc, 200);
        assert.equal(res.childrenReadable, false);
        assert.deepEqual(res.pids, [200]);

        let clock = 10_000;
        const oracle = new SessionLivenessOracle({
          pid: 200,
          procRoot: restrictedProc,
          now: () => clock,
          sampleMinMs: 500,
          minNoSocketDeadMs: 0,
          deadFlatThreshold: 2,
        });
        oracle.probe({hasActiveTools: false});
        clock += 2_000;
        oracle.probe({hasActiveTools: false});
        clock += 2_000;
        const flat = oracle.probe({hasActiveTools: false});
        assert.equal(flat.verdict, LivenessVerdict.UNKNOWN, "Must never emit DEAD when !childrenReadable");
        assert.equal(flat.evidence, LivenessEvidence.COUNTERS_FLAT);
      } finally {
        try { fs.chmodSync(restrictedProc, 0o700); } catch {}
        fs.rmSync(restrictedProc, {recursive: true, force: true});
      }
    }
  } finally {
    fs.rmSync(procRoot, {recursive: true, force: true});
  }
}

async function testPipeWriterAndTcpEdgeCases() {
  const procRoot = makeFakeProc();
  try {
    // 1. Idle stdio MCP server: root(100) holds write end (O_WRONLY 0100001) of pipe:[7777];
    // child MCP server(101) blocked in pipe_read on fd 0 -> MUST NOT be flagged as STUCK_INPUT!
    writeProcPid(procRoot, 100, {
      comm: "agent",
      children: [101, 102, 103],
      fds: {5: "pipe:[7777]", 3: "socket:[5555]"},
      fdinfo: {5: "0100001"}, // O_WRONLY
      tcpRows: [],
      tcp6Rows: ["   0: 00000000000000000000000001000000:9999 00000000000000000000000001000000:01BB 01 00000000:00000000 00:00000000 00000000  1000        0 5555 1 0"],
    });
    writeProcPid(procRoot, 101, {
      comm: "mcp-stdio",
      ppid: 100,
      wchan: "pipe_read",
      syscall: "0 0x0 0x7fff 0x100 0 0 0",
      fds: {0: "pipe:[7777]"},
      fdinfo: {0: "0100000"}, // O_RDONLY
    });
    // 2. Shell pipeline cmd1(102) | cmd2(103): cmd1 holds O_RDWR (0100002) on pipe:[8888], cmd2 reads fd 0 -> NOT stuck!
    writeProcPid(procRoot, 102, {
      comm: "cmd1",
      ppid: 100,
      fds: {1: "pipe:[8888]"},
      fdinfo: {1: "0100002"}, // O_RDWR
    });
    writeProcPid(procRoot, 103, {
      comm: "cmd2",
      ppid: 100,
      wchan: "pipe_wait",
      syscall: "63 0x0 0x7fff 0x100 0 0 0",
      fds: {0: "pipe:[8888]"},
      fdinfo: {0: "0100000"},
    });

    const allPids = [100, 101, 102, 103];
    assert.equal(isPidStuckOnStdin(procRoot, 101, allPids), false, "Idle stdio MCP server with parent writer must NOT be killed");
    assert.equal(isPidStuckOnStdin(procRoot, 103, allPids), false, "Shell pipeline reader with sibling writer must NOT be killed");

    // Verify oracle during active tools does NOT false-kill MCP server or pipeline
    let clock = 10_000;
    const oracle = new SessionLivenessOracle({pid: 100, procRoot, now: () => clock, sampleMinMs: 500, stuckInputThreshold: 1});
    oracle.probe({hasActiveTools: true});
    clock += 2_000;
    const pipeFlat = oracle.probe({hasActiveTools: true});
    assert.equal(pipeFlat.verdict, LivenessVerdict.UNKNOWN);
    assert.equal(pipeFlat.evidence, LivenessEvidence.TOOL_TREE_FLAT);

    // 3. Orphaned inherited pipe read (only O_RDONLY in tree, no writer in tree) -> caught as stuck
    writeProcPid(procRoot, 104, {
      comm: "orphan_read",
      ppid: 100,
      wchan: "pipe_read",
      syscall: "0 0x0 0x7fff 0x100 0 0 0",
      fds: {0: "pipe:[9991]"},
      fdinfo: {0: "0100000"},
    });
    assert.equal(isPidStuckOnStdin(procRoot, 104, [100, 104]), true);

    // 4. tcp6 ESTABLISHED (01) and TCP_SYN_SENT (02) count as live backend sockets
    assert.equal(hasEstablishedTcpSocket(procRoot, 100, [100]), true, "tcp6 01 (ESTABLISHED) must count as live");
    writeProcPid(procRoot, 100, {
      comm: "agent",
      children: [101],
      fds: {3: "socket:[5555]"},
      tcpRows: ["   0: 0100007F:9999 0100007F:01BB 02 00000000:00000000 00:00000000 00000000  1000        0 5555 1 0"],
      tcp6Rows: [],
    });
    assert.equal(hasEstablishedTcpSocket(procRoot, 100, [100]), true, "tcp 02 (SYN_SENT) must count as live");

    // 5. Partial EACCES checks (non-root)
    if (process.getuid?.() !== 0) {
      // (a) Child fd dir EACCES -> isPidStuckOnStdin returns false (fail-safe) & hasEstablishedTcpSocket returns null
      writeProcPid(procRoot, 100, {comm: "agent", children: [105], fds: {3: "socket:[5555]"}, tcpRows: [], tcp6Rows: []});
      writeProcPid(procRoot, 105, {
        comm: "secret_child",
        ppid: 100,
        wchan: "n_tty_read",
        syscall: "63 0x0 0x7fff 0x100 0 0 0",
        fds: {0: "/dev/pts/0"},
      });
      const childFdDir = path.join(procRoot, "105", "fd");
      fs.chmodSync(childFdDir, 0o000);
      try {
        assert.equal(isPidStuckOnStdin(procRoot, 105, [100, 105]), false, "Unreadable fd must fail-safe false");
        assert.equal(hasEstablishedTcpSocket(procRoot, 100, [100, 105]), null, "Partial fd EACCES must return null, never false");
      } finally {
        fs.chmodSync(childFdDir, 0o700);
      }

      // (b) net/tcp readable (empty) while net/tcp6 is EACCES -> hasEstablishedTcpSocket MUST return null
      const tcp6Path = path.join(procRoot, "100", "net", "tcp6");
      fs.chmodSync(tcp6Path, 0o000);
      try {
        assert.equal(hasEstablishedTcpSocket(procRoot, 100, [100]), null, "EACCES on tcp6 must return null, never false");
      } finally {
        fs.chmodSync(tcp6Path, 0o600);
      }
    }
  } finally {
    fs.rmSync(procRoot, {recursive: true, force: true});
  }
}

async function testGuardExtraPidsAndTouchHardCap() {
  const procRoot = makeFakeProc();
  try {
    let clock = 10_000;
    // Root(200) is flat; detached terminal child(300) is tracked via getExtraPids
    writeProcPid(procRoot, 200, {comm: "acp-root", state: "S", utime: 10, stime: 0, startTicks: 700, children: [], rchar: 100, wchar: 0});
    writeProcPid(procRoot, 300, {comm: "detached-build", state: "R", utime: 5, stime: 0, startTicks: 750, children: [], rchar: 10, wchar: 0});
    let stalled = null;
    const guard = createProcessStallGuard({
      getPid: () => 200,
      getExtraPids: () => [300],
      stallTimeoutMs: 10_000,
      toolStallTimeoutMs: 20_000,
      tickIntervalMs: 60_000,
      hardCapMs: 60_000,
      procRoot,
      now: () => clock,
      hasActiveTools: () => true,
      onStall: detail => { stalled = detail; },
    });
    guard.probeNow(); // baseline

    // Advance 45s while detached extraPid(300) burns CPU -> WORKING
    clock += 45_000;
    writeProcPid(procRoot, 300, {comm: "detached-build", state: "R", utime: 50, stime: 0, startTicks: 750, children: [], rchar: 500, wchar: 0});
    assert.equal(guard.probeNow().verdict, LivenessVerdict.WORKING);

    // Stream event arrives -> guard.touch() resets oracle.startedAt so 45s + 45s (90s > 60s hardCapMs) stays WORKING!
    guard.touch();
    clock += 45_000;
    writeProcPid(procRoot, 300, {comm: "detached-build", state: "R", utime: 120, stime: 0, startTicks: 750, children: [], rchar: 900, wchar: 0});
    const afterTouch = guard.probeNow();
    assert.equal(afterTouch.verdict, LivenessVerdict.WORKING, "guard.touch() must reset hardCapMs window");
    assert.equal(stalled, null);

    // Without touch(), crossing hardCapMs stops WORKING with HARD_CAP_REACHED
    clock += 20_000; // 65s since last touch()
    writeProcPid(procRoot, 300, {comm: "detached-build", state: "R", utime: 200, stime: 0, startTicks: 750, children: [], rchar: 1200, wchar: 0});
    const capRes = guard.probeNow();
    assert.equal(capRes.verdict, LivenessVerdict.UNKNOWN);
    assert.equal(capRes.evidence, LivenessEvidence.HARD_CAP_REACHED);
    guard.stop();
  } finally {
    fs.rmSync(procRoot, {recursive: true, force: true});
  }
}

async function testPiRpcDriverStallAndUiPause() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "purrcat-pi-stall-"));
  const mockScript = path.join(tmpDir, "mock-pi-stall.mjs");
  fs.writeFileSync(mockScript, `
let buf = Buffer.alloc(0);
function send(obj) { process.stdout.write(JSON.stringify(obj) + "\\n"); }
function handle(cmd) {
  const id = cmd.id;
  if (cmd.type === "get_state") return send({type: "response", id, command: cmd.type, success: true, data: {sessionId: "s-1", model: {provider: "openai", id: "gpt-5"}}});
  if (cmd.type === "get_available_models") return send({type: "response", id, command: cmd.type, success: true, data: {models: []}});
  if (cmd.type === "get_available_thinking_levels") return send({type: "response", id, command: cmd.type, success: true, data: {levels: ["medium"]}});
  if (cmd.type === "get_commands") return send({type: "response", id, command: cmd.type, success: true, data: {commands: []}});
  if (cmd.type === "get_session_stats") return send({type: "response", id, command: cmd.type, success: true, data: {}});
  if (cmd.type === "abort") {
    send({type: "response", id, command: cmd.type, success: true, data: {}});
    send({type: "agent_end"});
    send({type: "agent_settled", aborted: true});
    return;
  }
  if (cmd.type === "extension_ui_response") {
    const text = cmd.id === "ui-confirm" ? (cmd.confirmed ? "confirm-ok" : "confirm-no") : ("input:" + (cmd.value || ""));
    send({type: "message_update", assistantMessageEvent: {type: "text_delta", delta: text}});
    send({type: "agent_end"});
    send({type: "agent_settled"});
    return;
  }
  if (cmd.type === "prompt") {
    send({type: "response", id, command: cmd.type, success: true, data: {}});
    if (cmd.message === "ui-confirm") {
      send({type: "extension_ui_request", id: "ui-confirm", method: "confirm", title: "Confirm", message: "Proceed?"});
      return;
    }
    if (cmd.message === "ui-input") {
      send({type: "extension_ui_request", id: "ui-input", method: "input", title: "Input", placeholder: "Name?"});
      return;
    }
    if (cmd.message === "tool-leak") {
      send({type: "tool_execution_start", toolName: "bash", args: {command: "echo hi"}});
      send({type: "tool_execution_end", toolCallId: "", toolName: "bash", isError: false, result: {content: [{type: "text", text: "hi"}]}});
      send({type: "tool_execution_start", toolCallId: "t-retry", toolName: "bash", args: {command: "retry"}});
      send({type: "agent_end", willRetry: true});
      send({type: "tool_execution_start", toolCallId: "t-err", toolName: "bash", args: {command: "err"}});
      send({type: "message_update", assistantMessageEvent: {type: "error", reason: "network"}});
      send({type: "message_update", assistantMessageEvent: {type: "text_delta", delta: "cleaned"}});
      send({type: "agent_end"});
      send({type: "agent_settled"});
      return;
    }
    if (cmd.message === "silent-hang") {
      return;
    }
  }
}
process.stdin.on("data", chunk => {
  buf = Buffer.concat([buf, chunk]);
  let start = 0;
  while (true) {
    const nl = buf.indexOf(0x0a, start);
    if (nl < 0) break;
    const line = buf.subarray(start, nl).toString("utf8").replace(/\\r$/, "");
    start = nl + 1;
    if (line) handle(JSON.parse(line));
  }
  buf = start < buf.length ? Buffer.from(buf.subarray(start)) : Buffer.alloc(0);
});
`, "utf8");

  const fakeProc = makeFakeProc();
  let driver = null;
  let driver2 = null;
  try {
    let sawActiveConfirm = false;
    let sawActiveInput = false;
    let exitedCount = 0;
    driver = new PiRpcDriver({
      agentId: "pi",
      manifest: {launch: {command: process.execPath, args: [mockScript]}},
      env: {...process.env},
      cwd: tmpDir,
      sessionId: "pi-stall-test",
      onEvent: () => {},
      onPermissionRequest: async () => {
        sawActiveConfirm = driver.activeClientRequests === 1;
        await new Promise(r => setTimeout(r, 260));
        return {outcome: {outcome: "selected", optionId: "allow"}};
      },
      onUserInputRequest: async () => {
        sawActiveInput = driver.activeClientRequests === 1;
        await new Promise(r => setTimeout(r, 260));
        return {cancelled: false, answers: {value: "alice"}};
      },
      onExit: () => { exitedCount += 1; },
    });
    await driver.start();

    const missingProc = path.join(fakeProc, "nonexistent-proc");

    // 1. UI confirm & input requests taking longer than stallTimeoutMs (120ms) MUST pause stallGuard and succeed
    const rConfirm = await driver.prompt("pi-stall-test", "ui-confirm", {stallTimeoutMs: 120, tickIntervalMs: 30, procRoot: missingProc});
    assert.equal(rConfirm.text, "confirm-ok");
    assert.equal(sawActiveConfirm, true);
    assert.equal(driver.activeClientRequests, 0);

    const rInput = await driver.prompt("pi-stall-test", "ui-input", {stallTimeoutMs: 120, tickIntervalMs: 30, procRoot: missingProc});
    assert.equal(rInput.text, "input:alice");
    assert.equal(sawActiveInput, true);
    assert.equal(driver.activeClientRequests, 0);

    // 2. activeTools leak prevention (missing toolCallId, agent_end willRetry, message_update error)
    let activeToolsBeforeFinish = -1;
    const origOnEvent = driver.onEvent;
    driver.onEvent = evt => {
      if (evt?.update?.content?.text === "cleaned") {
        activeToolsBeforeFinish = driver.activePrompt?.activeTools?.size ?? -1;
      }
      origOnEvent?.(evt);
    };
    const rTools = await driver.prompt("pi-stall-test", "tool-leak", {stallTimeoutMs: 5_000, procRoot: missingProc});
    driver.onEvent = origOnEvent;
    assert.equal(rTools.text, "cleaned");
    assert.equal(activeToolsBeforeFinish, 0, "activeTools must be cleared after empty-id tool_execution_end, willRetry, and message_update error");

    // 3. cancel() stops stallGuard before abort so it resolves cancelled cleanly
    const pCancel = driver.prompt("pi-stall-test", "silent-hang", {stallTimeoutMs: 180, tickIntervalMs: 30, procRoot: missingProc});
    await new Promise(r => setTimeout(r, 40));
    await driver.cancel("pi-stall-test");
    const rCancel = await pCancel;
    assert.equal(rCancel.stopReason, "cancelled");

    // 4. DEAD verdict from oracle rejects with AcpStreamStallError AND closes/recycles process cleanly
    // fakeProc exists as a dir but does not contain driver.child.pid -> readPidStat returns null -> DEAD (ROOT_EXITED)
    const deadErr = await driver.prompt("pi-stall-test", "silent-hang", {stallTimeoutMs: 2_000, tickIntervalMs: 30, procRoot: fakeProc}).catch(e => e);
    assert.ok(deadErr instanceof AcpStreamStallError, `Expected AcpStreamStallError, got ${deadErr}`);
    assert.equal(deadErr.livenessVerdict, LivenessVerdict.DEAD);
    assert.equal(driver.closed, true, "DEAD stall must close/recycle PiRpcDriver cleanly");
    assert.equal(driver.child, null);
    assert.equal(exitedCount, 1);

    // 5. Flat UNKNOWN stall with non-existent procRoot degrades to base stallTimeoutMs and rejects AcpStreamStallError
    driver2 = new PiRpcDriver({
      agentId: "pi",
      manifest: {launch: {command: process.execPath, args: [mockScript]}},
      env: {...process.env},
      cwd: tmpDir,
      sessionId: "pi-stall-test-2",
      onEvent: () => {},
    });
    await driver2.start();
    const flatErr = await driver2.prompt("pi-stall-test-2", "silent-hang", {
      stallTimeoutMs: 120,
      tickIntervalMs: 30,
      procRoot: missingProc,
    }).catch(e => e);
    assert.ok(flatErr instanceof AcpStreamStallError);
    assert.equal(flatErr.livenessVerdict, LivenessVerdict.UNKNOWN);
  } finally {
    driver?.close({immediate: true});
    driver2?.close({immediate: true});
    fs.rmSync(fakeProc, {recursive: true, force: true});
    fs.rmSync(tmpDir, {recursive: true, force: true});
  }
}

await testFakeProcReadersAndVerdicts();
await testPerPidDeltaAndCutime();
await testChildrenFallbackAndDegrade();
await testPipeWriterAndTcpEdgeCases();
await testStallGuardBehavior();
await testGuardExtraPidsAndTouchHardCap();
await testRealLinuxProcIntegration();
await testAcpDriverStallErrorSurface();
await testPiRpcDriverStallAndUiPause();
console.log("LIVENESS_ORACLE_TESTS_PASSED");
