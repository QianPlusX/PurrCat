#!/usr/bin/env node
import {MuxReplay, mayRedeliver} from "../runtime/mux-replay.mjs";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import net from "node:net";
import {spawn, execFileSync} from "node:child_process";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";

const ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

function sleep(ms) {
  return new Promise(resolve => setTimeout(resolve, ms));
}

async function waitFor(fn, timeoutMs = 6000, label = "condition") {
  const deadline = Date.now() + timeoutMs;
  let lastErr = null;
  while (Date.now() < deadline) {
    try {
      const val = await fn();
      if (val) return val;
    } catch (e) {
      lastErr = e;
    }
    await sleep(40);
  }
  throw new Error(`Timed out waiting for ${label}${lastErr ? `: ${lastErr.message}` : ""}`);
}

function testShellAndManifestContracts() {
  // 1. Shell POSIX syntax checks
  execFileSync("sh", ["-n", path.join(ROOT, "runtime", "chroot-keepalive.sh")], {stdio: "pipe"});
  execFileSync("sh", ["-n", path.join(ROOT, "runtime", "run-linux.sh")], {stdio: "pipe"});

  // 2. components.json must register chroot-keepalive.sh
  const manifest = JSON.parse(fs.readFileSync(path.join(ROOT, "runtime", "components.json"), "utf8"));
  assert.ok(manifest.runtimeFiles.includes("chroot-keepalive.sh"), "chroot-keepalive.sh must be listed in runtime/components.json");

  // 3. chroot-keepalive.sh must be pure POSIX without awk dependency and use event-driven FIFO read
  const keepaliveSrc = fs.readFileSync(path.join(ROOT, "runtime", "chroot-keepalive.sh"), "utf8");
  assert.ok(!/\bawk\b/.test(keepaliveSrc), "chroot-keepalive.sh must not depend on awk (missing on stock Android Toybox)");
  assert.ok(keepaliveSrc.includes("guard.ctl"), "chroot-keepalive.sh must use guard.ctl FIFO");
  assert.ok(keepaliveSrc.includes("/sys/power/wake_lock") && keepaliveSrc.includes("/sys/power/wake_unlock"), "chroot-keepalive.sh must manage kernel wake_lock/wake_unlock");
  assert.ok(keepaliveSrc.includes("oom_score_adj"), "chroot-keepalive.sh must harden oom_score_adj");
  assert.ok(keepaliveSrc.includes("verify_zero_brick_invariants"), "chroot-keepalive.sh must enforce zero-brick sandbox path invariants");
  assert.ok(keepaliveSrc.includes("resolve_safe_daemon_oom_score"), "chroot-keepalive.sh must enforce MemAvailable low-memory watermark");
  assert.ok(keepaliveSrc.includes("harden_android_app_process") && keepaliveSrc.includes("-700"), "chroot-keepalive.sh must elevate Android host process to SYSTEM_SERVICE (-700)");
  assert.ok(keepaliveSrc.includes("--disable-system-hardening") && keepaliveSrc.includes("disable_system_hardening"), "chroot-keepalive.sh must support toggling off and reverting system-service hardening");
  assert.ok(keepaliveSrc.includes("persist.sys.safemode") && keepaliveSrc.includes("boot_circuit_file"), "chroot-keepalive.sh boot script must check Safe Mode and 2-strike bootloop circuit breaker");
  assert.ok(keepaliveSrc.includes('com.galiais.agent.START_RUNTIME'), "chroot-keepalive.sh must revive VmRuntimeService with exact START_RUNTIME action");
  assert.ok(!keepaliveSrc.includes('com.galiais.agent.action.START'), "chroot-keepalive.sh must not use invalid action.START");
  assert.ok(keepaliveSrc.includes('-f 0x00000020'), "chroot-keepalive.sh must include FLAG_INCLUDE_STOPPED_PACKAGES when reviving service");
  assert.ok(keepaliveSrc.includes('CLIENT_DETACHED') && keepaliveSrc.includes('tempwhitelist'), "chroot-keepalive.sh must handle idle CLIENT_DETACHED revive with tempwhitelist");
  assert.ok(keepaliveSrc.includes('guard_ver_file') && keepaliveSrc.includes('script_fingerprint'), "chroot-keepalive.sh must auto-restart stale guard-loop after APK update");
  assert.ok(keepaliveSrc.includes('stop_guard_process_only'), "chroot-keepalive.sh must separate internal guard restart from explicit stop_power_guard");
  assert.ok(keepaliveSrc.includes('modules_update_dir') && keepaliveSrc.includes('chmod 755 "$stage/system/priv-app/Galiais/lib/"*/*.so') && keepaliveSrc.includes('u:object_r:system_file:s0'), "chroot-keepalive.sh must stage live updates into modules_update, preserve 0755 on native .so, and restore SELinux labels");
  assert.ok(keepaliveSrc.includes('runtime-target.state'), "chroot-keepalive.sh must respect explicit runtime-target.state before reviving VmRuntimeService");
  assert.ok(!keepaliveSrc.includes('/dev/cpuctl/top-app/cgroup.procs'), "chroot-keepalive.sh must never force background daemons into top-app cpuctl boost group");
  assert.ok(keepaliveSrc.includes('/dev/cpuset/system-background/cgroup.procs') && keepaliveSrc.includes('demote_build_daemons'), "chroot-keepalive.sh must pin background daemons to efficiency cpuset and demote build daemons");
  assert.ok(keepaliveSrc.includes('wl_ns="${wl_sec}000000000"') && keepaliveSrc.includes('v2_has_cpu_controllers'), "chroot-keepalive.sh must build nanosecond timeout via decimal string (avoiding 32-bit mksh overflow) and detect cgroup v2 controllers");
  assert.ok(!keepaliveSrc.includes('wl_ns=$((wl_sec * 1000000000))'), "chroot-keepalive.sh must NOT compute nanoseconds via 32-bit shell arithmetic (overflows on Android mksh)");
  assert.ok(!/printf '%s\\n' "\$wlock_name"\s*>\s*"?(?:\$wake_lock_file|\/sys\/power\/wake_lock)/.test(keepaliveSrc), "chroot-keepalive.sh must NOT fall back to unbounded bare-name kernel wakelock");
  assert.ok(!keepaliveSrc.includes('IFS= read -r _kids < "$ch_f" 2>/dev/null || continue'), "chroot-keepalive.sh must not skip no-LF /proc/*/children files via `read || continue`");
  // Regression guards for Toybox `tr < /proc/...` 100% CPU spin & incomplete guard-tree teardown:
  assert.ok(!/\btr\b[^|\n]*<\s*"?(?:\/proc\/|\$cmd_f)/.test(keepaliveSrc), "chroot-keepalive.sh must NEVER redirect /proc/* directly into tr (Android Toybox infinite CPU spin on exiting PIDs)");
  assert.ok(!keepaliveSrc.includes('/proc/[0-9]*/cmdline'), "chroot-keepalive.sh must NOT scan /proc/[0-9]*/cmdline in shell loops");
  assert.ok(keepaliveSrc.includes('read_proc_cmdline') && keepaliveSrc.includes('bs=4096 count=1'), "chroot-keepalive.sh must read /proc/<pid>/cmdline via bounded dd count=1 pipe");
  assert.ok(keepaliveSrc.includes('kill -TERM -- "-$_pg"') && keepaliveSrc.includes('kill -KILL -- "-$_pg"'), "stop_guard_process_only must terminate verified exclusive guard process groups and descendant trees");
  assert.ok(keepaliveSrc.includes('run_bounded') && keepaliveSrc.includes('timeout -k 2'), "run_bounded must enforce hard timeout with SIGKILL escalation");
  assert.ok(keepaliveSrc.includes('guard_lifecycle_lock') && keepaliveSrc.includes('guard_meta_file') && keepaliveSrc.includes('GALIAIS_GUARD_TOKEN'), "guard lifecycle must use cross-process mutex lock and persisted instance token");

  // 3a. Behavioral POSIX sh tests for read_proc_cmdline, read_proc_int, and ps-based exact PKG matching
  const cmdlineOut = execFileSync("sh", ["-c", `
    _rpc_pid="$$"
    dd if="/proc/$_rpc_pid/cmdline" bs=4096 count=1 2>/dev/null | tr '\\000' ' '
  `], {encoding: "utf8"});
  assert.ok(cmdlineOut.includes("sh"), "bounded dd count=1 + tr pipe must read /proc/<pid>/cmdline cleanly");

  const psMatchOut = execFileSync("sh", ["-c", `
    PKG="com.galiais.agent"
    mock_ps="  PID ARGS
  101 com.galiais.agent:remote
  102 /system/bin/sh /data/user/0/com.galiais.agent/files/vm-runtime/chroot-keepalive.sh --guard-loop
  103 com.galiais.agent --extra
  104 com.galiais.agent   "
    printf '%s\\n' "$mock_ps" | while IFS=' ' read -r _p _cmd; do
      case "$_p" in ''|*[!0-9]*) continue ;; esac
      _first="\${_cmd%% *}"
      _rest="\${_cmd#"\$_first"}"
      case "$_first" in
        "$PKG")
          case "$_rest" in
            *[!" "]*) continue ;;
          esac
          printf '%s' "$_p"
          break
          ;;
      esac
    done
  `], {encoding: "utf8"});
  assert.equal(psMatchOut, "104", "ps fallback in find_android_app_pid must match exact package name with optional trailing spaces only");

  // 3a-2. Behavioral POSIX sh test: stop_guard_process_only's process-group + descendant sweep must terminate nested children (e.g., stuck tr)
  const sweepOut = execFileSync("sh", ["-c", `
    set -eu
    # Launch a setsid process group leader that spawns a nested subshell + sleeping child (simulating guard -> subshell -> tr)
    tmp_child_pid=$(mktemp)
    tmp_leader_pid=$(mktemp)
    trap 'rm -f "$tmp_child_pid" "$tmp_leader_pid"' EXIT
    setsid sh -c '
      echo "$$" > "'"$tmp_leader_pid"'"
      (
        sleep 30 &
        echo "$!" > "'"$tmp_child_pid"'"
        wait
      ) &
      wait
    ' </dev/null >/dev/null 2>&1 &
    i=0
    while [ "$i" -lt 30 ] && [ ! -s "$tmp_child_pid" ]; do sleep 0.05; i=$((i + 1)); done
    lpid=$(cat "$tmp_leader_pid")
    cpid=$(cat "$tmp_child_pid")
    kill -0 "$lpid" && kill -0 "$cpid"
    kill -TERM -- "-$lpid" 2>/dev/null || kill -TERM "-$lpid" 2>/dev/null || true
    i=0
    while [ "$i" -lt 20 ] && { kill -0 "$lpid" 2>/dev/null || kill -0 "$cpid" 2>/dev/null; }; do
      sleep 0.05
      i=$((i + 1))
    done
    kill -KILL -- "-$lpid" 2>/dev/null || kill -KILL "-$lpid" 2>/dev/null || true
    sleep 0.05
    if kill -0 "$lpid" 2>/dev/null || kill -0 "$cpid" 2>/dev/null; then
      echo "LEAKED"
      exit 1
    fi
    echo "CLEAN"
  `], {encoding: "utf8"}).trim();
  assert.equal(sweepOut, "CLEAN", "process-group termination must cleanly stop both guard leader and nested children");

  // 3b. Behavioral POSIX sh test: reading a /proc/<pid>/task/<tid>/children file with NO trailing newline must not drop PIDs
  const noLfOut = execFileSync("sh", ["-c", `
    tmpf=$(mktemp)
    trap 'rm -f "$tmpf"' EXIT
    printf '101 202 303' > "$tmpf"
    _kids=""
    IFS= read -r _kids < "$tmpf" 2>/dev/null || true
    printf '%s' "$_kids"
  `], {encoding: "utf8"});
  assert.equal(noLfOut, "101 202 303", "POSIX sh read pattern must retain PIDs from no-trailing-LF children files");

  // 3c. guest-mux.mjs must enforce bounded backpressure and propagate appForeground
  const muxSrc = fs.readFileSync(path.join(ROOT, "runtime", "guest-mux.mjs"), "utf8");
  assert.ok(muxSrc.includes("MAX_CLIENT_WRITE_BYTES") && muxSrc.includes("resumeChildStdout") && muxSrc.includes("appForeground"), "guest-mux.mjs must enforce socket/stdin backpressure and propagate appForeground");

  // 4. acp-driver.mjs and claude-host.mjs must notify guard.ctl with HARDEN when spawning Level-2 worker processes
  const acpDriverSrc = fs.readFileSync(path.join(ROOT, "runtime", "acp-driver.mjs"), "utf8");
  assert.ok(acpDriverSrc.includes("HARDEN ${child.pid}"), "acp-driver.mjs must notify guard.ctl on child spawn");
  const claudeHostFull = fs.readFileSync(path.join(ROOT, "runtime", "claude-host.mjs"), "utf8");
  assert.ok(claudeHostFull.includes("notifyPowerGuardHarden"), "claude-host.mjs must notify guard.ctl when starting Claude processes");

  // 4. agent-hub.mjs 0Hz idle invariants: no unconditional 1Hz disk polling; handles galiais/clientState & on-demand idle timer
  const hubSrc = fs.readFileSync(path.join(ROOT, "runtime", "agent-hub.mjs"), "utf8");
  assert.ok(!/setInterval\(\s*syncUsageNow\s*,\s*1000\s*\)/.test(hubSrc), "agent-hub.mjs must not poll disk at 1Hz unconditionally");
  assert.ok(hubSrc.includes("galiais/clientState") && hubSrc.includes("clientAppForeground"), "agent-hub.mjs must handle galiais/clientState including appForeground");
  assert.ok(hubSrc.includes("stopUsageWatchers"), "agent-hub.mjs must stop usage watchers when detached/screenOff");
  assert.ok(hubSrc.includes("ensureDriverIdleTimer"), "agent-hub.mjs must arm ACP idle hibernation timer only while drivers exist");

  // 5. claude-host.mjs and provider-gateway.mjs must handle/ignore id-less JSON-RPC notifications (galiais/clientState) without throwing Invalid RPC identity
  const claudeHostSrc = fs.readFileSync(path.join(ROOT, "runtime", "claude-host.mjs"), "utf8");
  assert.ok(claudeHostSrc.includes('packet.method === "galiais/clientState"'), "claude-host.mjs must handle galiais/clientState notification");
  assert.ok(claudeHostSrc.includes("if (packet.id === undefined) continue;"), "claude-host.mjs must ignore id-less notifications before handle(packet)");
  const gatewaySrc = fs.readFileSync(path.join(ROOT, "runtime", "provider-gateway.mjs"), "utf8");
  assert.ok(gatewaySrc.includes("if (packet.id === undefined) continue;"), "provider-gateway.mjs must ignore id-less notifications");
}

function connectMux(sockPath) {
  return new Promise((resolve, reject) => {
    const socket = net.createConnection(sockPath);
    const messages = [];
    const rl = createInterface({input: socket, crlfDelay: Infinity});
    rl.on("line", line => {
      if (!line.trim()) return;
      try { messages.push(JSON.parse(line)); } catch {}
    });
    socket.once("connect", () => resolve({
      socket,
      messages,
      send(obj) { socket.write(JSON.stringify(obj) + "\n"); },
      async waitForMsg(pred, label, timeoutMs = 5000) {
        return waitFor(() => messages.find(pred), timeoutMs, label);
      },
      close() {
        rl.close();
        socket.destroy();
      },
    }));
    socket.once("error", reject);
  });
}

async function testGuestMuxPowerGuardAndAutoHeal() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "galiais-keepalive-"));
  const muxDir = path.join(tmpDir, "mux");
  fs.mkdirSync(muxDir, {recursive: true});
  const guardFifo = path.join(muxDir, "guard.ctl");
  execFileSync("mkfifo", [guardFifo]);

  // Open FIFO RDWR with a POSIX sh reader (mirrors chroot-keepalive.sh's exact `exec 3<>"$fifo"` pattern)
  const guardReader = spawn("sh", ["-c", 'exec 3<>"$1"; while IFS= read -r line <&3; do printf "%s\\n" "$line"; done', "_", guardFifo], {
    stdio: ["ignore", "pipe", "pipe"],
  });
  const guardLines = [];
  const fifoRl = createInterface({input: guardReader.stdout, crlfDelay: Infinity});
  fifoRl.on("line", line => {
    if (line.trim()) guardLines.push(line.trim());
  });
  // Give the reader shell a brief moment to open fd 3 RDWR before daemon spawns
  await sleep(100);

  const stateLog = path.join(tmpDir, "backend-events.log");
  const mockBackend = path.join(tmpDir, "mock-backend.mjs");
  fs.writeFileSync(mockBackend, `
import fs from "node:fs";
import {createInterface} from "node:readline";

const logFile = process.env.TEST_BACKEND_LOG;
function record(entry) {
  fs.appendFileSync(logFile, JSON.stringify({pid: process.pid, ...entry}) + "\\n");
}
record({event: "boot"});
const rl = createInterface({input: process.stdin, crlfDelay: Infinity});
rl.on("line", line => {
  if (!line.trim()) return;
  let msg;
  try { msg = JSON.parse(line); } catch { return; }
  record({event: "rx", method: msg.method, params: msg.params, id: msg.id});
  if (msg.method === "initialize") {
    process.stdout.write(JSON.stringify({jsonrpc: "2.0", id: msg.id, result: {ok: true, pid: process.pid}}) + "\\n");
  } else if (msg.method === "turn/start") {
    process.stdout.write(JSON.stringify({jsonrpc: "2.0", id: msg.id, result: {started: true}}) + "\\n");
    process.stdout.write(JSON.stringify({method: "turn/started", params: {id: "t1"}}) + "\\n");
    setTimeout(() => {
      process.stdout.write(JSON.stringify({method: "turn/completed", params: {id: "t1", output: "done-offline"}}) + "\\n");
    }, 350);
  } else if (msg.method === "ping") {
    process.stdout.write(JSON.stringify({jsonrpc: "2.0", id: msg.id, result: {pong: true, pid: process.pid}}) + "\\n");
  } else if (msg.method === "crash/now") {
    process.exit(42);
  }
});
`);

  const muxScript = path.join(ROOT, "runtime", "guest-mux.mjs");
  const env = {
    ...process.env,
    HOME: tmpDir,
    GALIAIS_MUX_DIR: muxDir,
    GALIAIS_MUX_TEST_SCRIPT: mockBackend,
    GALIAIS_MUX_TEST_CLIENT_STATE: "1",
    GALIAIS_MUX_TEST_AUTO_HEAL: "1",
    TEST_BACKEND_LOG: stateLog,
  };

  // Start daemon directly via --daemon mode
  const daemon = spawn(process.execPath, [muxScript, "--daemon", "test"], {
    env,
    stdio: ["ignore", "pipe", "pipe"],
  });
  let daemonStderr = "";
  daemon.stderr.on("data", d => { daemonStderr += d.toString(); });

  const sockPath = path.join(muxDir, "test.sock");
  let c1 = null;
  let c2 = null;
  let c3 = null;
  try {
    await waitFor(() => fs.existsSync(sockPath), 5000, "mux socket");

    // Verify HARDEN notifications sent to guard.ctl for daemon and child
    await waitFor(() => guardLines.filter(l => l.startsWith("HARDEN ")).length >= 2, 4000, "HARDEN guard notifications");

    // 1. Connect client 1 and initialize with keepAlive=true
    c1 = await connectMux(sockPath);
    c1.send({jsonrpc: "2.0", id: 1, method: "initialize", params: {galiaisKeepAlive: true}});
    const initRes = await c1.waitForMsg(m => m.id === 1, "initialize response");
    const firstChildPid = initRes.result.pid;
    assert.ok(firstChildPid > 0);

    // 2. Push screenOff=true via galiais/powerState and verify backend received clientState
    c1.send({jsonrpc: "2.0", id: 2, method: "galiais/powerState", params: {screenOff: true, activeTurn: false}});
    const psRes = await c1.waitForMsg(m => m.id === 2, "powerState response");
    assert.equal(psRes.result.screenOff, true);
    assert.equal(psRes.result.guardLockActive, false, "must NOT hold kernel wakelock while idle");

    await waitFor(() => {
      if (!fs.existsSync(stateLog)) return false;
      const entries = fs.readFileSync(stateLog, "utf8").trim().split("\n").map(l => JSON.parse(l));
      return entries.some(e => e.method === "galiais/clientState" && e.params?.attached === true && e.params?.screenOff === true);
    }, 3000, "backend clientState attached+screenOff");

    // 3. Start a turn and immediately detach client 1 (simulating Android app killed / swiped away mid-turn)
    c1.send({jsonrpc: "2.0", id: 3, method: "turn/start", params: {}});
    await c1.waitForMsg(m => m.method === "turn/started", "turn/started");
    c1.close();
    c1 = null;

    // Verify backend notified attached=false AND guard.ctl received TURN_START
    await waitFor(() => guardLines.some(l => l.startsWith("TURN_START test ")), 3000, "guard TURN_START on detached turn");
    // Wait for detached turn to complete (~350ms) and verify guard.ctl immediately gets TURN_END
    await waitFor(() => guardLines.some(l => l === "TURN_END test"), 4000, "guard TURN_END after offline completion");

    // 4. Reattach client 2 -> must get cached initialize AND replayed offline turn/completed event
    c2 = await connectMux(sockPath);
    c2.send({jsonrpc: "2.0", id: 10, method: "initialize", params: {galiaisKeepAlive: true}});
    const init2 = await c2.waitForMsg(m => m.id === 10, "cached initialize response");
    assert.equal(init2.result.pid, firstChildPid);
    const replayed = await c2.waitForMsg(m => m.method === "turn/completed" && m.params?.output === "done-offline", "replayed offline turn/completed");
    assert.equal(replayed.params.id, "t1");

    // 5. Simulate backend crash while client detaches -> verify bounded auto-heal respawns child & queues galiais/daemonRecovered
    c2.send({jsonrpc: "2.0", id: 11, method: "crash/now", params: {}});
    c2.close();
    c2 = null;

    // Wait for second boot in backend log (1s first backoff)
    await waitFor(() => {
      const entries = fs.readFileSync(stateLog, "utf8").trim().split("\n").map(l => JSON.parse(l));
      return entries.some(e => e.event === "boot" && e.pid !== firstChildPid);
    }, 5000, "auto-healed backend respawn");

    // Wait for silent re-initialize to complete on the new child
    await waitFor(() => {
      const entries = fs.readFileSync(stateLog, "utf8").trim().split("\n").map(l => JSON.parse(l));
      return entries.some(e => e.pid !== firstChildPid && e.method === "initialized");
    }, 4000, "silent re-initialize after auto-heal");

    // Reconnect client 3 -> receives galiais/daemonRecovered and ping works on the new child PID
    c3 = await connectMux(sockPath);
    c3.send({jsonrpc: "2.0", id: 20, method: "initialize", params: {galiaisKeepAlive: true}});
    await c3.waitForMsg(m => m.id === 20, "post-heal initialize");
    const recovered = await c3.waitForMsg(m => m.method === "galiais/daemonRecovered", "daemonRecovered notice");
    assert.equal(recovered.params.channel, "test");
    assert.equal(recovered.params.code, 42);

    c3.send({jsonrpc: "2.0", id: 21, method: "ping", params: {}});
    const pong = await c3.waitForMsg(m => m.id === 21, "ping after auto-heal");
    assert.equal(pong.result.pong, true);
    assert.notEqual(pong.result.pid, firstChildPid, "child must have been respawned with a new PID");
    c3.close();
    c3 = null;
  } finally {
    if (c1) c1.close();
    if (c2) c2.close();
    if (c3) c3.close();
    try { daemon.kill("SIGTERM"); } catch {}
    await new Promise(resolve => {
      const timer = setTimeout(resolve, 2500);
      daemon.once("exit", () => { clearTimeout(timer); resolve(); });
    });
    fifoRl.close();
    try { guardReader.kill("SIGKILL"); } catch {}
    fs.rmSync(tmpDir, {recursive: true, force: true});
    if (daemonStderr.trim()) {
      // Only informational; do not fail unless assertion failed
    }
  }
}

async function testGuestMuxClaudeSessionsAndInitError() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), "galiais-mux-p0-"));
  const muxDir = path.join(tmpDir, "mux");
  fs.mkdirSync(muxDir, {recursive: true});
  const guardFifo = path.join(muxDir, "guard.ctl");
  execFileSync("mkfifo", [guardFifo]);

  const guardLines = [];
  const guardReader = spawn("sh", ["-c", 'exec 3<>"$1"; while IFS= read -r line <&3; do printf "%s\\n" "$line"; done', "_", guardFifo], {
    stdio: ["ignore", "pipe", "pipe"],
  });
  const fifoRl = createInterface({input: guardReader.stdout, crlfDelay: Infinity});
  fifoRl.on("line", line => { if (line.trim()) guardLines.push(line.trim()); });
  await sleep(100);

  const mockBackend = path.join(tmpDir, "mock-claude-hub.mjs");
  fs.writeFileSync(mockBackend, `
import {createInterface} from "node:readline";
let initCount = 0;
const rl = createInterface({input: process.stdin, crlfDelay: Infinity});
rl.on("line", line => {
  if (!line.trim()) return;
  const msg = JSON.parse(line);
  if (msg.method === "initialize") {
    initCount++;
    if (initCount === 1) {
      process.stdout.write(JSON.stringify({jsonrpc: "2.0", id: msg.id, error: {code: -32000, message: "transient boot error"}}) + "\\n");
    } else {
      process.stdout.write(JSON.stringify({jsonrpc: "2.0", id: msg.id, result: {ok: true, initCount}}) + "\\n");
    }
  } else if (msg.method === "claude/send") {
    process.stdout.write(JSON.stringify({jsonrpc: "2.0", id: msg.id, result: {accepted: true}}) + "\\n");
    setTimeout(() => {
      process.stdout.write(JSON.stringify({jsonrpc: "2.0", method: "claude/message", params: {message: {type: "result", subtype: "success"}}}) + "\\n");
    }, 150);
  } else if (msg.method === "sessions/prompt") {
    process.stdout.write(JSON.stringify({jsonrpc: "2.0", id: msg.id, result: {accepted: true}}) + "\\n");
    setTimeout(() => {
      process.stdout.write(JSON.stringify({jsonrpc: "2.0", method: "sessions/completed", params: {sessionId: "s1"}}) + "\\n");
    }, 150);
  }
});
`);

  const muxScript = path.join(ROOT, "runtime", "guest-mux.mjs");
  const sockPath = path.join(muxDir, "test.sock");
  const daemonArgs = [muxScript, "--daemon", "test"];
  const daemonEnv = {
    ...process.env,
    HOME: tmpDir,
    GALIAIS_MUX_DIR: muxDir,
    GALIAIS_MUX_TEST_SCRIPT: mockBackend,
  };
  const d1 = spawn(process.execPath, daemonArgs, {env: daemonEnv, stdio: ["ignore", "pipe", "pipe"]});
  // Spawn a racing second --daemon immediately to verify exclusive startup lockfile avoids split-brain
  const d2 = spawn(process.execPath, daemonArgs, {env: daemonEnv, stdio: ["ignore", "pipe", "pipe"]});

  let c1 = null;
  let c2 = null;
  try {
    await waitFor(() => fs.existsSync(sockPath), 5000, "mux socket ready");
    // Wait briefly for the racing daemon to exit cleanly
    await new Promise(resolve => {
      let done = false;
      const fin = () => { if (!done) { done = true; resolve(); } };
      d1.once("exit", fin);
      d2.once("exit", fin);
      setTimeout(fin, 1500);
    });
    const aliveDaemons = [d1, d2].filter(d => d.exitCode === null);
    assert.equal(aliveDaemons.length, 1, "exactly one daemon must win the startup lockfile");

    // 1. First initialize returns JSON-RPC error -> must clear initReqId so second initialize succeeds!
    c1 = await connectMux(sockPath);
    c1.send({jsonrpc: "2.0", id: 1, method: "initialize", params: {galiaisKeepAlive: true}});
    const initErr = await c1.waitForMsg(m => m.id === 1, "first initialize error");
    assert.ok(initErr.error, "first initialize should propagate backend error");
    c1.close();
    c1 = null;

    c2 = await connectMux(sockPath);
    c2.send({jsonrpc: "2.0", id: 2, method: "initialize", params: {galiaisKeepAlive: true}});
    const initOk = await c2.waitForMsg(m => m.id === 2, "second initialize after error");
    assert.equal(initOk.result?.ok, true, "second initialize must not deadlock after prior init error");

    // 2. Claude turn signal: claude/send + client detach -> guard TURN_START, then claude/message {type:"result"} -> TURN_END
    c2.send({jsonrpc: "2.0", id: 3, method: "claude/send", params: {}});
    await c2.waitForMsg(m => m.id === 3, "claude/send ack");
    c2.close();
    c2 = null;
    await waitFor(() => guardLines.some(l => l.startsWith("TURN_START test ")), 3000, "claude TURN_START");
    await waitFor(() => guardLines.some(l => l === "TURN_END test"), 3000, "claude TURN_END on result message");

    // 3. Agent Hub sessions/prompt + client detach -> guard TURN_START, then sessions/completed -> TURN_END
    const beforeCount = guardLines.length;
    c2 = await connectMux(sockPath);
    c2.send({jsonrpc: "2.0", id: 20, method: "initialize", params: {galiaisKeepAlive: true}});
    await c2.waitForMsg(m => m.id === 20, "cached initialize before sessions/prompt");
    c2.send({jsonrpc: "2.0", id: 4, method: "sessions/prompt", params: {}});
    await c2.waitForMsg(m => m.id === 4, "sessions/prompt ack");
    c2.close();
    c2 = null;
    await waitFor(() => guardLines.slice(beforeCount).some(l => l.startsWith("TURN_START test ")), 3000, "sessions/prompt TURN_START");
    await waitFor(() => guardLines.slice(beforeCount).some(l => l === "TURN_END test"), 3000, "sessions/completed TURN_END");
  } finally {
    if (c1) c1.close();
    if (c2) c2.close();
    for (const d of [d1, d2]) { try { d.kill("SIGTERM"); } catch {} }
    await sleep(300);
    fifoRl.close();
    try { guardReader.kill("SIGKILL"); } catch {}
    fs.rmSync(tmpDir, {recursive: true, force: true});
  }
}

async function testKeepAliveFunctionsDirectly() {
  const scriptPath = path.join(ROOT, "runtime", "chroot-keepalive.sh");

  // 1. Direct execution of acquire_kernel_wakelock: 0-overflow decimal nanoseconds, clamping, leading zeros, no bare-name fallback
  const wlRes = execFileSync("sh", ["-c", `
    set -eu
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    GALIAIS_KEEPALIVE_LIB_ONLY=1 . "${scriptPath}"
    wake_lock_file="$tmp/wake_lock"
    : > "$wake_lock_file"
    acquire_kernel_wakelock 90
    l1=$(cat "$wake_lock_file")
    acquire_kernel_wakelock 090
    l2=$(cat "$wake_lock_file")
    acquire_kernel_wakelock 999
    l3=$(cat "$wake_lock_file")
    acquire_kernel_wakelock 5
    l4=$(cat "$wake_lock_file")
    wake_lock_file="$tmp/missing_readonly_wl"
    if acquire_kernel_wakelock 90; then echo "SHOULD_FAIL"; exit 1; fi
    printf '%s|%s|%s|%s\n' "$l1" "$l2" "$l3" "$l4"
  `], {encoding: "utf8"}).trim();
  assert.equal(
    wlRes,
    "galiais_chroot_turn 90000000000|galiais_chroot_turn 90000000000|galiais_chroot_turn 120000000000|galiais_chroot_turn 30000000000",
    "acquire_kernel_wakelock must write exact positive nanosecond strings without 32-bit overflow",
  );

  // 2. Direct execution of stop_guard_process_only: shared PGID (RootFsDaemon 700 + guard 701 + unrelated 702 + guard child 703)
  const sharedGroupLog = execFileSync("sh", ["-c", `
    set -eu
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    GALIAIS_KEEPALIVE_LIB_ONLY=1 . "${scriptPath}"
    guard_pid_file="$tmp/guard.pid"
    guard_meta_file="$tmp/guard.meta"
    guard_ver_file="$tmp/guard.ver"
    guard_state_file="$tmp/guard.state"
    revive_lock_dir="$tmp/.revive.lock"
    wake_unlock_file="$tmp/wake_unlock"
    klog="$tmp/kills.log"
    : > "$klog"
    read_proc_stat_identity() {
      case "$1" in
        "$$") printf 'R 500 500 100' ;;
        700) printf 'S 700 700 101' ;;
        701) printf 'S 700 700 102' ;;
        702) printf 'S 700 700 103' ;;
        703) printf 'S 700 700 104' ;;
        *) return 1 ;;
      esac
    }
    ps() {
      printf '  PID  PPID  PGID ARGS\n'
      printf '  700     1   700 /system/bin/sh RootFsDaemon\n'
      printf '  701   700   700 /system/bin/sh /data/user/0/com.galiais.agent/files/vm-runtime/chroot-keepalive.sh --guard-loop\n'
      printf '  702   700   700 unrelated-command\n'
      printf '  703   701   700 sleep 99\n'
    }
    kill() { printf '%s\n' "$*" >> "$klog"; return 0; }
    is_pid_running_same_instance() {
      case "$1" in 701|703) [ ! -f "$tmp/dead_$1" ] ;; *) return 1 ;; esac
    }
    kill() {
      printf '%s\n' "$*" >> "$klog"
      case "$1" in
        -TERM|-KILL)
          for _a in "$@"; do
            case "$_a" in [0-9]*) : > "$tmp/dead_$_a" ;; esac
          done
          ;;
      esac
      return 0
    }
    stop_guard_process_only
    cat "$klog"
  `], {encoding: "utf8"}).trim();
  assert.ok(!sharedGroupLog.includes("-700"), `Shared PGID -700 must NEVER be group-killed: ${sharedGroupLog}`);
  assert.ok(!/\b700\b/.test(sharedGroupLog), `RootFsDaemon PID 700 must NEVER be killed: ${sharedGroupLog}`);
  assert.ok(!/\b702\b/.test(sharedGroupLog), `Unrelated sibling PID 702 must NEVER be killed: ${sharedGroupLog}`);
  assert.ok(/\b701\b/.test(sharedGroupLog) && /\b703\b/.test(sharedGroupLog), `Guard 701 and its verified child 703 must be terminated: ${sharedGroupLog}`);

  // 3. Direct execution of stop_guard_process_only: dead leader (600) + orphaned PPID=1 child (29981) recovered via persisted meta token
  const orphanLog = execFileSync("sh", ["-c", `
    set -eu
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    GALIAIS_KEEPALIVE_LIB_ONLY=1 . "${scriptPath}"
    guard_pid_file="$tmp/guard.pid"
    guard_meta_file="$tmp/guard.meta"
    guard_ver_file="$tmp/guard.ver"
    guard_state_file="$tmp/guard.state"
    revive_lock_dir="$tmp/.revive.lock"
    wake_unlock_file="$tmp/wake_unlock"
    klog="$tmp/kills.log"
    : > "$klog"
    printf '600 600 600 12345 1 sg-tok-abc\n' > "$guard_meta_file"
    read_proc_stat_identity() {
      case "$1" in
        "$$") printf 'R 500 500 100' ;;
        29981) printf 'R 600 600 12399' ;;
        *) return 1 ;;
      esac
    }
    proc_has_env_exact() { [ "$1" = "29981" ] && [ "$2" = "GALIAIS_GUARD_TOKEN=sg-tok-abc" ]; }
    ps() {
      printf '  PID  PPID  PGID ARGS\n'
      printf '29981     1   600 tr \\000  \n'
    }
    is_pid_running_same_instance() { [ "$1" = "29981" ] && [ ! -f "$tmp/dead_29981" ]; }
    kill() {
      printf '%s\n' "$*" >> "$klog"
      case "$*" in *KILL*29981*|*KILL*-600*) : > "$tmp/dead_29981" ;; esac
      return 0
    }
    stop_guard_process_only
    cat "$klog"
  `], {encoding: "utf8"}).trim();
  assert.ok(orphanLog.includes("-600") && orphanLog.includes("29981"), `Dead-leader orphan 29981 in exclusive PGID 600 must be killed via token recovery: ${orphanLog}`);
  assert.ok(orphanLog.includes("-KILL"), `TERM-resistant orphan must escalate to SIGKILL: ${orphanLog}`);

  // 4. Direct execution of stop_guard_process_only: unknown self PGID must conservatively forbid any group kill
  const unknownSelfLog = execFileSync("sh", ["-c", `
    set -eu
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    GALIAIS_KEEPALIVE_LIB_ONLY=1 . "${scriptPath}"
    guard_pid_file="$tmp/guard.pid"
    guard_meta_file="$tmp/guard.meta"
    guard_ver_file="$tmp/guard.ver"
    guard_state_file="$tmp/guard.state"
    revive_lock_dir="$tmp/.revive.lock"
    wake_unlock_file="$tmp/wake_unlock"
    klog="$tmp/kills.log"
    : > "$klog"
    read_proc_stat_identity() {
      case "$1" in
        "$$") return 1 ;;
        801) printf 'S 801 801 200' ;;
        *) return 1 ;;
      esac
    }
    ps() {
      printf '  PID  PPID  PGID ARGS\n'
      printf '  801     1   801 /system/bin/sh /data/user/0/com.galiais.agent/files/vm-runtime/chroot-keepalive.sh --guard-loop\n'
    }
    is_pid_running_same_instance() { [ "$1" = "801" ] && [ ! -f "$tmp/dead_801" ]; }
    kill() { printf '%s\n' "$*" >> "$klog"; : > "$tmp/dead_801"; return 0; }
    stop_guard_process_only
    cat "$klog"
  `], {encoding: "utf8"}).trim();
  assert.ok(!unknownSelfLog.includes("-801"), `Unknown self PGID must never emit group kill -801: ${unknownSelfLog}`);
  assert.ok(unknownSelfLog.includes("801"), `Guard PID 801 itself must still be killed individually: ${unknownSelfLog}`);

  // 5. Direct execution of run_bounded on a TERM-ignoring command: must SIGKILL promptly instead of running full sleep
  const t0 = Date.now();
  const rbOut = execFileSync("sh", ["-c", `
    set -eu
    GALIAIS_KEEPALIVE_LIB_ONLY=1 . "${scriptPath}"
    if run_bounded 1 sh -c 'trap "" TERM; sleep 10'; then
      echo "UNEXPECTED_OK"
      exit 1
    else
      echo "TIMED_OUT:$?"
    fi
  `], {encoding: "utf8"}).trim();
  const elapsedMs = Date.now() - t0;
  assert.ok(rbOut.startsWith("TIMED_OUT:"), `run_bounded must fail on timeout: ${rbOut}`);
  assert.ok(elapsedMs < 6000, `run_bounded must escalate to SIGKILL promptly (took ${elapsedMs}ms)`);

  // 6. Direct execution of print_status: valid JSON even when guard_pid_file vanishes + real wake_lock cross-check
  const statusJsonStr = execFileSync("sh", ["-c", `
    set -eu
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    GALIAIS_KEEPALIVE_LIB_ONLY=1 . "${scriptPath}"
    base="$tmp"
    mux_dir="$tmp/mux"
    mkdir -p "$mux_dir"
    guard_pid_file="$tmp/guard.pid"
    guard_state_file="$tmp/guard.state"
    hardening_disabled_file="$tmp/disabled"
    boot_circuit_file="$tmp/circuit"
    boot_dir="$tmp/no_boot"
    boot_script="$tmp/no_boot_script"
    modules_dir="$tmp/no_mods"
    sys_mod_dir="$tmp/no_sysmod"
    sys_mod_update_dir="$tmp/no_sysmod_upd"
    sys_wl_mounted="$tmp/no_wl_mounted"
    wake_lock_file="$tmp/wake_lock"
    printf 'other_lock galiais_chroot_turn\n' > "$wake_lock_file"
    run_bounded() { return 1; }
    find_android_app_pid() { return 1; }
    print_status
  `], {encoding: "utf8"}).trim();
  const parsedStatus = JSON.parse(statusJsonStr);
  assert.equal(parsedStatus.guardRunning, false);
  assert.equal(parsedStatus.guardPid, 0);
  assert.equal(parsedStatus.kernelWakelockHeld, true, "print_status must cross-check actual kernel wake_lock file even when guard is dead");

  // 7. Direct execution of acquire_dir_lock / release_dir_lock: live owner lock must not be stolen
  const lockRes = execFileSync("sh", ["-c", `
    set -eu
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    GALIAIS_KEEPALIVE_LIB_ONLY=1 . "${scriptPath}"
    ld="$tmp/.test.lock"
    acquire_dir_lock "$ld" 0
    if acquire_dir_lock "$ld" 0; then echo "STOLEN"; exit 1; fi
    release_dir_lock "$ld"
    [ ! -d "$ld" ]
    echo "LOCK_OK"
  `], {encoding: "utf8"}).trim();
  assert.equal(lockRes, "LOCK_OK", "acquire_dir_lock must refuse to steal a live lock and release cleanly");

  // 8. Direct execution of trusted_dir: accept standard /data/local (0:2000:751) and Magisk/KSU /data/adb (0:0:770), reject untrusted
  const trustedDirOut = execFileSync("sh", ["-c", `
    set -eu
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    GALIAIS_KEEPALIVE_LIB_ONLY=1 . "${scriptPath}"
    d="$tmp/real"
    mkdir -p "$d"
    ln -s "$d" "$tmp/sym"
    check_case() {
      _u=$1 _g=$2 _m=$3
      stat() {
        case "$2" in
          %u) echo "$_u" ;;
          %g) echo "$_g" ;;
          %a) echo "$_m" ;;
          %u:%g:%a) echo "$_u:$_g:$_m" ;;
        esac
      }
      trusted_dir "$d"
    }
    for ok_spec in "0:2000:751" "0:0:700" "0:0:755" "0:0:770" "0:0:771" "0:2000:750" "0:0:0770"; do
      IFS=':' read -r u g m <<EOF
$ok_spec
EOF
      check_case "$u" "$g" "$m" || { echo "REJECTED_VALID:$ok_spec"; exit 1; }
    done
    for bad_spec in "0:2000:771" "0:0:777" "0:0:752" "1000:0:700"; do
      IFS=':' read -r u g m <<EOF
$bad_spec
EOF
      if check_case "$u" "$g" "$m"; then echo "ACCEPTED_BAD:$bad_spec"; exit 1; fi
    done
    if trusted_dir "$tmp/sym"; then echo "ACCEPTED_SYMLINK"; exit 1; fi
    echo "TRUSTED_DIR_OK"
  `], {encoding: "utf8"}).trim();
  assert.equal(trustedDirOut, "TRUSTED_DIR_OK");

  // 9. Direct execution of migrate_boot_entries: skip cleanly when no legacy entries exist; migrate under 0:2000:751 + 0:0:770; fail loudly under world-writable /data/adb
  const migrateOut = execFileSync("sh", ["-c", `
    set -eu
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    GALIAIS_KEEPALIVE_LIB_ONLY=1 . "${scriptPath}"
    adb_dir="$tmp/adb"
    boot_script="$adb_dir/service.d/99-galiais-chroot.sh"
    modules_dir="$adb_dir/modules"
    sys_mod_dir="$modules_dir/galiais_systemize"
    sys_mod_update_dir="$adb_dir/modules_update/galiais_systemize"
    local_dir="$tmp/local"
    host_dir="$local_dir/galiais-keepalive"
    script_dir="$host_dir"
    mkdir -p "$adb_dir" "$modules_dir" "$host_dir"
    : > "$host_dir/chroot-keepalive.sh"
    : > "$host_dir/run-linux.sh"
    : > "$host_dir/host-identity.sh"

    # Case 0: symlinked host-identity.sh must be rejected by verify_host_entries
    stat() {
      case "$2" in %u) echo 0 ;; %g) echo 0 ;; %a) echo 700 ;; %u:%g:%a) echo "0:0:700" ;; esac
    }
    rm -f "$host_dir/host-identity.sh"
    ln -s "$host_dir/chroot-keepalive.sh" "$host_dir/host-identity.sh"
    if verify_host_entries 2>/dev/null; then echo "EXPECTED_HOST_ID_SYMLINK_FAIL"; exit 1; fi
    rm -f "$host_dir/host-identity.sh"
    : > "$host_dir/host-identity.sh"

    # Case A: no legacy boot script or module -> returns 0 even if /data/adb is world-writable
    stat() {
      case "$2" in %u) echo 0 ;; %g) echo 0 ;; %a) echo 777 ;; %u:%g:%a) echo "0:0:777" ;; esac
    }
    migrate_boot_entries

    # Case B: legacy module service.sh with /data/local=0:2000:751 & /data/adb=0:0:770 -> migrates cleanly
    mkdir -p "$sys_mod_dir"
    printf '#!/system/bin/sh\n/data/user/0/com.galiais.agent/files/vm-runtime/chroot-keepalive.sh --harden-host\n' > "$sys_mod_dir/service.sh"
    stat() {
      _fmt=$2 _p=$3
      case "$_p" in
        */local) _u=0 _g=2000 _m=751 ;;
        */adb|*/modules|*/galiais_systemize) _u=0 _g=0 _m=770 ;;
        *) _u=0 _g=0 _m=700 ;;
      esac
      case "$_fmt" in
        %u) echo "$_u" ;;
        %g) echo "$_g" ;;
        %a) echo "$_m" ;;
        %u:%g:%a) echo "$_u:$_g:$_m" ;;
      esac
    }
    migrate_boot_entries
    ! grep -qF '/vm-runtime/' "$sys_mod_dir/service.sh"
    grep -qF "$host_dir/chroot-keepalive.sh" "$sys_mod_dir/service.sh"

    # Case C: legacy module present + world-writable /data/adb (0:0:777) -> fails with explicit stderr
    printf '#!/system/bin/sh\n/data/user/0/com.galiais.agent/files/vm-runtime/chroot-keepalive.sh --harden-host\n' > "$sys_mod_dir/service.sh"
    stat() {
      _fmt=$2 _p=$3
      case "$_p" in
        */adb) _u=0 _g=0 _m=777 ;;
        *) _u=0 _g=0 _m=700 ;;
      esac
      case "$_fmt" in %u) echo "$_u" ;; %g) echo "$_g" ;; %a) echo "$_m" ;; %u:%g:%a) echo "$_u:$_g:$_m" ;; esac
    }
    err=$(migrate_boot_entries 2>&1 >/dev/null || true)
    [ -n "$err" ]
    if migrate_boot_entries 2>/dev/null; then echo "EXPECTED_FAIL"; exit 1; fi
    echo "MIGRATE_OK"
  `], {encoding: "utf8"}).trim();
  assert.equal(migrateOut, "MIGRATE_OK");

  // 10. Direct execution of revive_app_service_if_needed: dead host fast-path (2s gap, direct am without tempwhitelist) + fallback tempwhitelist on attempt 1 failure + live host 8s/120s throttle
  const reviveOut = execFileSync("sh", ["-c", `
    set -eu
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    GALIAIS_KEEPALIVE_LIB_ONLY=1 . "${scriptPath}"
    hardening_disabled_file="$tmp/disabled"
    stop_stamp_file="$tmp/stop"
    target_state_file="$tmp/target.state"
    revive_lock_dir="$tmp/.revive.lock"
    revive_stamp_file="$tmp/revive.stamp"
    revive_fail_file="$tmp/revive.fail"
    user_id=0
    PKG="com.galiais.agent"
    printf 'running\n' > "$target_state_file"
    calls="$tmp/calls.log"
    : > "$calls"
    escape_pid_cgroups() { :; }
    set_pid_oom() { :; }
    sleep() { :; }
    now_t=1000
    date() { printf '%s\n' "$now_t"; }
    mock_apid=""
    find_android_app_pid() { [ -n "$mock_apid" ] && printf '%s' "$mock_apid"; }
    fail_first_am=0
    run_bounded() {
      shift
      printf '%s\n' "$*" >> "$calls"
      if [ "$1" = "am" ] && [ "$fail_first_am" = 1 ]; then
        fail_first_am=0
        return 1
      fi
      return 0
    }

    # Case A: Dead host PID -> attempt 1 invokes am directly without tempwhitelist
    revive_app_service_if_needed immediate
    grep -q '^am start-foreground-service' "$calls"
    ! grep -q 'tempwhitelist' "$calls"

    # Case B: Dead host PID at +1s is throttled (<2s), at +2s succeeds immediately (no 8s blind delay)
    : > "$calls"
    now_t=1001
    revive_app_service_if_needed immediate
    [ ! -s "$calls" ]
    now_t=1002
    revive_app_service_if_needed immediate
    grep -q '^am start-foreground-service' "$calls"

    # Case C: Live host PID still enforces 8s gap for immediate and 120s gap for lease
    mock_apid="$$"
    : > "$calls"
    now_t=1006
    revive_app_service_if_needed immediate
    [ ! -s "$calls" ]
    now_t=1010
    revive_app_service_if_needed lease
    [ ! -s "$calls" ]
    now_t=1010
    revive_app_service_if_needed immediate
    grep -q '^am start-foreground-service' "$calls"

    # Case D: Attempt 1 am failure triggers tempwhitelist fallback then retries am and clears fail counter
    mock_apid=""
    : > "$calls"
    now_t=1020
    fail_first_am=1
    revive_app_service_if_needed immediate
    am_cnt=$(grep -c '^am start-foreground-service' "$calls")
    wl_cnt=$(grep -c '^cmd deviceidle tempwhitelist' "$calls")
    [ "$am_cnt" = 2 ] && [ "$wl_cnt" = 1 ] && [ ! -f "$revive_fail_file" ]
    echo "REVIVE_OK"
  `], {encoding: "utf8"}).trim();
  assert.equal(reviveOut, "REVIVE_OK");
}

async function testUpdateReplay() {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "pc-replay-"));
  const backend = path.join(home, "fixture.cjs");
  const socket = path.join(home, "test.sock");
  fs.writeFileSync(backend, `
    const send = obj => console.log(JSON.stringify(obj));
    require("node:readline").createInterface({input:process.stdin}).on("line", line => {
      const msg = JSON.parse(line);
      if (msg.method === "initialize") send({id:msg.id, result:{pid:process.pid}});
      if (msg.method === "turn/start") {
        send({id:msg.id,result:{}});
        send({method:"turn/started",params:{threadId:"a",turnId:"turn-1"}});
        send({method:"mobileUse/execute",id:"host-1"});
        setTimeout(() => {
          for (let i=0;i<2200;i++) send({method:"item/delta",params:{i}});
          send({method:"turn/completed",params:{threadId:"a",turnId:"turn-1"}});
          require("node:fs").writeFileSync(process.env.HOME+"/finished","1");
        }, 250);
      }
      if (msg.id === "host-1" && msg.error) send({method:"fixture/unknown",params:{code:msg.error.code}});
    });
  `);
  const env = {HOME:home,PATH:process.env.PATH,GALIAIS_MUX_DIR:home,GALIAIS_MUX_TEST_SCRIPT:backend,GALIAIS_RUNTIME_GENERATION:"old"};
  const mux = path.join(ROOT, "runtime/guest-mux.mjs");
  const daemon = spawn(process.execPath, [mux, "--daemon", "test"], {env, stdio:"ignore"});
  let c;
  async function connect() {
    c = await connectMux(socket);
    c.send({id:1,method:"initialize",params:{galiaisReplay:1}});
    return (await c.waitForMsg(m => m.id === 1, "initialize")).result.pid;
  }
  async function probeReloadState() {
    const s = net.createConnection(socket);
    try {
      s.write('{"method":"galiais/reloadState"}\n');
      let reply = "";
      for await (const chunk of s) {
        reply += chunk;
        if (reply.includes("\n")) break;
      }
      return JSON.parse(reply.trim());
    } finally { s.destroy(); }
  }
  try {
    await waitFor(() => fs.existsSync(socket));
    const pid = await connect();
    c.send({id:2,method:"turn/start",params:{threadId:"a"}});
    await c.waitForMsg(m => m.id === "host-1");
    c.close();
    await waitFor(() => fs.existsSync(path.join(home,"finished")));
    await sleep(100);
    const pendingState = await probeReloadState();
    assert.equal(pendingState.busy, true);
    assert.equal(pendingState.activeWork, true);
    assert.equal(pendingState.hasReplay, true);
    assert.equal(pendingState.hasClient, false);
    assert.equal(await connect(), pid);
    const end = await c.waitForMsg(m => m.method === "turn/completed");
    assert.equal(c.messages.filter(m => m.method === "item/delta").length, 2200);
    assert.equal(c.messages.some(m => m.id === "host-1"), false, "ambiguous operation must not run twice");
    await c.waitForMsg(m => m.method === "fixture/unknown" && m.params.code === -32009);
    c.close();
    await sleep(50);
    const replayOnlyState = await probeReloadState();
    assert.equal(replayOnlyState.busy, true);
    assert.equal(replayOnlyState.activeWork, false);
    assert.equal(replayOnlyState.hasReplay, true);
    assert.equal(replayOnlyState.hasClient, false);
    assert.equal(await connect(), pid);
    const repeated = await c.waitForMsg(m => m.method === "turn/completed");
    assert.deepEqual(repeated.galiaisDelivery, end.galiaisDelivery);
    assert.ok(end.galiaisDelivery.seq > 0);
    const delivered = c.messages.filter(m => m.galiaisDelivery);
    assert.deepEqual(delivered.filter(m => m.method === "item/delta").map(m => m.params.i), Array.from({length:2200},(_,i)=>i));
    c.send({method:"galiais/ack",params:delivered.at(-1).galiaisDelivery});
    c.send({id:4,method:"galiais/powerState",params:{}});
    assert.equal((await c.waitForMsg(m => m.id === 4)).result.unconfirmed, 0);
    c.close();
    await sleep(50);
    const idleState = await probeReloadState();
    assert.equal(idleState.busy, false);
    assert.equal(idleState.activeWork, false);
    assert.equal(idleState.hasReplay, false);
    assert.equal(idleState.hasClient, false);
    assert.equal(await connect(), pid);
    c.send({id:5,method:"galiais/powerState",params:{}});
    await c.waitForMsg(m => m.id === 5);
    assert.equal(c.messages.some(m => m.method === "turn/completed"), false);
    const clientOnlyState = await probeReloadState();
    assert.equal(clientOnlyState.busy, true);
    assert.equal(clientOnlyState.activeWork, false);
    assert.equal(clientOnlyState.hasReplay, false);
    assert.equal(clientOnlyState.hasClient, true);
    const replacement = spawn(process.execPath, [mux,"test"], {env:{...env,GALIAIS_RUNTIME_GENERATION:"new"},stdio:"ignore",timeout:4000});
    assert.equal(await new Promise(resolve => replacement.once("exit", resolve)), 1);
    assert.equal(daemon.exitCode,null);
  } finally {
    c?.close();
    if (daemon.exitCode === null && daemon.signalCode === null) {
      daemon.kill();
      await new Promise(resolve => daemon.once("exit",resolve));
    }
    fs.rmSync(home,{force:true,recursive:true});
  }
}

function testReplayWindow() {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "pc-replay-window-"));
  const replay = new MuxReplay(home);
  const received = [];
  const send = line => { received.push(JSON.parse(line).galiaisDelivery.seq); return true; };
  try {
    replay.reconnect(96);
    for (let i = 1; i <= 201; i++) assert.ok(replay.append(JSON.stringify({method:"item/delta",params:{i}})));
    assert.deepEqual(fs.readdirSync(home), []);
    replay.pump(send);
    assert.equal(received.length, 96);
    replay.ack({epoch:"wrong",seq:96});
    replay.ack({epoch:replay.epoch,seq:97});
    assert.equal(replay.size, 201);
    replay.ack({epoch:replay.epoch,seq:70});
    replay.reconnect(96);
    replay.pump(send);
    assert.deepEqual(received.slice(96), Array.from({length:96}, (_,i) => i + 71));
    replay.ack({epoch:replay.epoch,seq:166});
    replay.pump(send);
    assert.equal(received.at(-1),201);
    replay.ack({epoch:replay.epoch,seq:201});
    assert.equal(replay.size,0);
    assert.equal(replay.fd,null);
    replay.markGap("test");
    replay.markGap("test");
    assert.equal(replay.size,1);
    replay.pump(send);
    replay.reconnect(96);
    replay.pump(line => {
      const msg = JSON.parse(line);
      assert.equal(msg.method,"galiais/replayGap");
      assert.equal(msg.galiaisDelivery.seq,202);
      return true;
    });
    replay.ack({epoch:replay.epoch,seq:202});
    assert.equal(replay.size,0);
    assert.ok(mayRedeliver("agent/requestElicitation"));
    assert.equal(mayRedeliver("mobileUse/execute"),false);
  } finally {
    replay.close();
    fs.rmSync(home,{force:true,recursive:true});
  }
}

function testGuardIsolationBetweenPackages() {
  const scriptPath = path.join(ROOT, "runtime/chroot-keepalive.sh");
  const out = execFileSync("sh", ["-c", `
    set -eu
    GALIAIS_KEEPALIVE_LIB_ONLY=1 . "${scriptPath}"
    host_dir="/data/local/galiais-keepalive"
    base="/data/user/0/com.galiais.agent/files"
    PKG="com.galiais.agent"
    host_suffix=""
    is_guard_cmdline "/system/bin/sh /data/local/galiais-keepalive/chroot-keepalive.sh --guard-loop" && echo "P_OWN"
    is_guard_cmdline "/system/bin/sh /data/local/galiais-keepalive-com.galiais.agent.acceptance-10200/chroot-keepalive.sh --guard-loop" && echo "P_LEAK" || echo "P_SAFE"
    host_dir="/data/local/galiais-keepalive-com.galiais.agent.acceptance-10200"
    base="/data/user/0/com.galiais.agent.acceptance/files"
    PKG="com.galiais.agent.acceptance"
    host_suffix="-com.galiais.agent.acceptance-10200"
    is_guard_cmdline "/system/bin/sh /data/local/galiais-keepalive-com.galiais.agent.acceptance-10200/chroot-keepalive.sh --guard-loop" && echo "A_OWN"
    is_guard_cmdline "/system/bin/sh /data/local/galiais-keepalive/chroot-keepalive.sh --guard-loop" && echo "A_LEAK" || echo "A_SAFE"
  `], {encoding: "utf8"}).trim().split(/\r?\n/);
  assert.deepEqual(out, ["P_OWN", "P_SAFE", "A_OWN", "A_SAFE"]);
}

async function testOversizedRpcGuardAndStopDetached() {
  const {guardOversizedRpcLine} = await import("../runtime/guest-mux.mjs");
  // 1. plugin/list 超限响应应优先裁剪 keywords 并保住连接
  const bigPlugins = Array.from({length: 250}, (_, i) => ({
    id: `p_${i}`,
    name: `Plugin ${i}`,
    release: {display_name: `Plugin ${i}`, keywords: "x".repeat(400)},
  }));
  const pluginMsg = {jsonrpc: "2.0", id: "req-plugins", result: {marketplaces: [{name: "remote", plugins: bigPlugins}]}};
  const pluginLine = JSON.stringify(pluginMsg);
  const compacted = guardOversizedRpcLine(pluginLine, pluginMsg, 50_000);
  const parsedCompacted = JSON.parse(compacted);
  assert.equal(parsedCompacted.id, "req-plugins");
  assert.ok(Array.isArray(parsedCompacted.result.marketplaces));
  assert.equal(parsedCompacted.result.marketplaces[0].plugins.length, 200);
  assert.equal(parsedCompacted.result.marketplaces[0].plugins[0].release.keywords, undefined);

  // 2. 无法压缩的超限响应应转为 -32009 单请求错误，不破坏整条连接
  const giantMsg = {jsonrpc: "2.0", id: "req-giant", result: {blob: "z".repeat(40_000)}};
  const errLine = guardOversizedRpcLine(JSON.stringify(giantMsg), giantMsg, 10_000);
  const parsedErr = JSON.parse(errLine);
  assert.equal(parsedErr.id, "req-giant");
  assert.equal(parsedErr.error.code, -32009);

  // 3. 超限通知应单条丢弃（返回 null）
  const giantNotif = {method: "app/list/updated", params: {blob: "n".repeat(40_000)}};
  assert.equal(guardOversizedRpcLine(JSON.stringify(giantNotif), giantNotif, 10_000), null);

  // 4. --stop-detached 应能在 activeWork=false 且仅有积压 hasReplay=true 时停止断连守护，而不死锁重载
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "galiais-stop-detached-"));
  const socket = path.join(home, "test.sock");
  const backend = path.join(home, "backend.mjs");
  fs.writeFileSync(backend, `
    import readline from "node:readline";
    const send = o => process.stdout.write(JSON.stringify(o) + "\\n");
    readline.createInterface({input: process.stdin}).on("line", line => {
      const m = JSON.parse(line);
      if (m.method === "initialize") send({id: m.id, result: {ok: true}});
      if (m.method === "emit/stale") {
        setTimeout(() => send({method: "account/rateLimits/updated", params: {}}), 60);
      }
    });
  `);
  const env = {HOME: home, PATH: process.env.PATH, GALIAIS_MUX_DIR: home, GALIAIS_MUX_TEST_SCRIPT: backend};
  const mux = path.join(ROOT, "runtime/guest-mux.mjs");
  const daemon = spawn(process.execPath, [mux, "--daemon", "test"], {env, stdio: "ignore"});
  const runMuxCli = (...args) => new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [mux, ...args], {env, stdio: ["ignore", "pipe", "pipe"]});
    let stdout = "", stderr = "";
    child.stdout.on("data", d => { stdout += d.toString(); });
    child.stderr.on("data", d => { stderr += d.toString(); });
    child.once("error", reject);
    child.once("exit", code => {
      if (code === 0) resolve(stdout.trim());
      else reject(new Error(`exit ${code}: ${stderr.trim() || stdout.trim()}`));
    });
  });
  try {
    await waitFor(() => fs.existsSync(socket));
    const c = await connectMux(socket);
    c.send({id: 1, method: "initialize", params: {galiaisReplay: 1, galiaisKeepAlive: true}});
    await c.waitForMsg(m => m.id === 1, "init");
    c.send({method: "emit/stale", params: {}});
    c.close();
    await sleep(150);
    // --stop-idle 仍保持严格：因 hasReplay=true 返回 busy
    const idleOut = await runMuxCli("--stop-idle", "test");
    assert.equal(idleOut, "busy");
    // --stop-detached 放行无活跃任务且无客户端的断连守护
    const detachedOut = await runMuxCli("--stop-detached", "test");
    assert.equal(detachedOut, "");
    await waitFor(() => daemon.exitCode !== null, 5000);
  } finally {
    try { daemon.kill("SIGKILL"); } catch {}
    fs.rmSync(home, {force: true, recursive: true});
  }

  // 5. 冷启动首帧尚未 initialize 前发出的反向 RPC 请求（如插件首轮 mobileUse/execute），须在首次 initialize 完成后立即重放
  const coldHome = fs.mkdtempSync(path.join(os.tmpdir(), "galiais-cold-reverse-rpc-"));
  const coldSock = path.join(coldHome, "test.sock");
  const coldBackend = path.join(coldHome, "backend.mjs");
  fs.writeFileSync(coldBackend, `
    import readline from "node:readline";
    const send = o => process.stdout.write(JSON.stringify(o) + "\\n");
    // 在任何客户端连接之前即发出反向请求，模拟插件首轮 mobileHost 轮询
    send({id: "hub-cold-1", method: "mobileUse/execute", params: {action: "host", params: {command: "id"}}});
    readline.createInterface({input: process.stdin}).on("line", line => {
      const m = JSON.parse(line);
      if (m.method === "initialize") send({id: m.id, result: {ok: true}});
      if (m.id === "hub-cold-1" && m.result?.uid === 0) {
        send({method: "galiais/coldReverseVerified", params: {uid: 0}});
      }
    });
  `);
  const coldEnv = {HOME: coldHome, PATH: process.env.PATH, GALIAIS_MUX_DIR: coldHome, GALIAIS_MUX_TEST_SCRIPT: coldBackend};
  const coldDaemon = spawn(process.execPath, [mux, "--daemon", "test"], {env: coldEnv, stdio: "ignore"});
  try {
    await waitFor(() => fs.existsSync(coldSock));
    await sleep(120);
    const c = await connectMux(coldSock);
    c.send({id: 1, method: "initialize", params: {galiaisReplay: 1, galiaisKeepAlive: true}});
    await c.waitForMsg(m => m.id === 1 && m.result?.ok === true, "cold init");
    const rev = await c.waitForMsg(m => m.id === "hub-cold-1" && m.method === "mobileUse/execute", "cold reverse rpc replay");
    assert.equal(rev.params.action, "host");
    c.send({id: rev.id, result: {ok: true, uid: 0}});
    const ack = await c.waitForMsg(m => m.method === "galiais/coldReverseVerified", "cold reverse response roundtrip");
    assert.equal(ack.params.uid, 0);
    c.close();
  } finally {
    try { coldDaemon.kill("SIGKILL"); } catch {}
    fs.rmSync(coldHome, {force: true, recursive: true});
  }
}

async function testUpgradeDeadlockFixes() {
  const mux = path.join(ROOT, "runtime/guest-mux.mjs");
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "galiais-upgrade-deadlock-"));
  const socket = path.join(home, "test.sock");
  const backend = path.join(home, "backend.mjs");
  fs.writeFileSync(backend, `
    import readline from "node:readline";
    const send = o => process.stdout.write(JSON.stringify(o) + "\\n");
    readline.createInterface({input: process.stdin}).on("line", line => {
      const m = JSON.parse(line);
      if (m.method === "initialize") { send({id: m.id, result: {ok: true, pid: process.pid}}); return; }
      if (m.method === "selfBuild/rollback") {
        send({id: "rev-rollback", method: "selfBuild/hostRollback", params: {}});
        send({id: "rev-apt", method: "toolchains/aptStatus", params: {}});
        return;
      }
      if (m.id === "rev-rollback" && m.error) {
        send({method: "fixture/evicted", params: {id: m.id, code: m.error.code}});
        return;
      }
      if (m.id === "rev-apt" && m.error) {
        send({method: "fixture/evicted", params: {id: m.id, code: m.error.code}});
        return;
      }
      if (m.method === "sessions/prompt") {
        send({id: m.id, result: {accepted: true, async: true, turnId: "t1"}});
        send({method: "sessions/started", params: {agentId: "agy", sessionId: m.params.sessionId, turnId: "t1"}});
        return;
      }
      if (m.method === "sessions/delete") {
        // 模拟 agent-hub 删除运行中会话时不补发 sessions/completed
        send({id: m.id, result: {deleted: true}});
        return;
      }
      if (m.method === "turn/start") {
        send({id: m.id, result: {messageId: "m1"}});
        send({method: "turn/started", params: {sessionId: m.params.sessionId, threadId: m.params.threadId}});
        return;
      }
      if (m.method === "session/close") {
        // 模拟 claude-host 主动 closeSession 时不补发 claude/sessionClosed
        send({id: m.id, result: {closed: true}});
        return;
      }
      if (m.method === "emit/kindEnd") {
        send({method: "agent/event", params: {agentId: "agy", sessionId: m.params.sessionId, kind: "turn_completed"}});
        return;
      }
      if (m.method === "emit/threadArchived") {
        send({method: "thread/archived", params: {threadId: m.params.threadId}});
        return;
      }
      if (m.method === "emit/stale") {
        setTimeout(() => send({method: "account/rateLimits/updated", params: {}}), 50);
        return;
      }
      if (m.method === "emit/undeliveredSelfBuild") {
        setTimeout(() => send({id: "rev-deferred", method: "selfBuild/installApk", params: {apkPath: "/tmp/a.apk"}}), 80);
      }
    });
  `);
  const env = {
    HOME: home,
    PATH: process.env.PATH,
    GALIAIS_MUX_DIR: home,
    GALIAIS_MUX_TEST_SCRIPT: backend,
    GALIAIS_RUNTIME_GENERATION: "gen-old",
  };
  const runMuxCli = (args, extraEnv = {}) => new Promise((resolve, reject) => {
    const child = spawn(process.execPath, [mux, ...args], {env: {...env, ...extraEnv}, stdio: ["ignore", "pipe", "pipe"]});
    let stdout = "", stderr = "";
    child.stdout.on("data", d => { stdout += d.toString(); });
    child.stderr.on("data", d => { stderr += d.toString(); });
    child.once("error", reject);
    child.once("exit", code => {
      if (code === 0) resolve(stdout.trim());
      else reject(new Error(`exit ${code}: ${stderr.trim() || stdout.trim()}`));
    });
  });
  const daemon = spawn(process.execPath, [mux, "--daemon", "test"], {env, stdio: "ignore"});
  try {
    await waitFor(() => fs.existsSync(socket));
    // 1. 已投递给旧客户端的 selfBuild/* 与 toolchains/aptStatus 反向 RPC，在断连瞬间即回收，不再锁死 activeWork=true
    let c = await connectMux(socket);
    c.send({id: 1, method: "initialize", params: {galiaisReplay: 1, galiaisKeepAlive: true}});
    await c.waitForMsg(m => m.id === 1, "init");
    c.send({id: 2, method: "selfBuild/rollback", params: {}});
    await c.waitForMsg(m => m.id === "rev-rollback", "rev-rollback delivered");
    await c.waitForMsg(m => m.id === "rev-apt", "rev-apt delivered");
    c.close();
    await sleep(100);
    const probeAfterEvict = JSON.parse(await runMuxCli(["--probe", "test"]));
    assert.equal(probeAfterEvict.activeWork, false, "selfBuild/* and aptStatus must evict immediately on detach");
    assert.equal(probeAfterEvict.hasClient, false);

    // 2. trackWork 防泄漏：sessions/delete、session/close、agent/event(kind)、thread/archived 均须清零 activeWork
    c = await connectMux(socket);
    c.send({id: 10, method: "initialize", params: {galiaisReplay: 1, galiaisKeepAlive: true}});
    await c.waitForMsg(m => m.id === 10, "reinit");
    c.send({id: 11, method: "sessions/prompt", params: {agentId: "agy", sessionId: "s-del"}});
    await c.waitForMsg(m => m.method === "sessions/started", "s-del started");
    c.send({id: 12, method: "sessions/delete", params: {agentId: "agy", sessionId: "s-del"}});
    await c.waitForMsg(m => m.id === 12, "s-del deleted");

    c.send({id: 13, method: "turn/start", params: {sessionId: "c-close"}});
    await c.waitForMsg(m => m.method === "turn/started", "c-close started");
    c.send({id: 14, method: "session/close", params: {sessionId: "c-close"}});
    await c.waitForMsg(m => m.id === 14, "c-close closed");

    c.send({id: 15, method: "sessions/prompt", params: {agentId: "agy", sessionId: "s-kind"}});
    await c.waitForMsg(m => m.method === "sessions/started" && m.params.sessionId === "s-kind", "s-kind started");
    c.send({method: "emit/kindEnd", params: {sessionId: "s-kind"}});

    c.send({id: 16, method: "turn/start", params: {threadId: "th-arch"}});
    await c.waitForMsg(m => m.method === "turn/started" && m.params.threadId === "th-arch", "th-arch started");
    c.send({method: "emit/threadArchived", params: {threadId: "th-arch"}});
    await sleep(80);
    const probeClientOnly = JSON.parse(await runMuxCli(["--probe", "test"]));
    assert.equal(probeClientOnly.status, "client_only", `expected activeWork=false after session cleanup, got ${JSON.stringify(probeClientOnly)}`);
    assert.equal(probeClientOnly.activeWork, false);
    c.close();
    await sleep(60);

    // 3. runProxy 在 stdin 结束时立即销毁套接字退出，不残留 CLIENT_ONLY 孤儿代理
    const proxy = spawn(process.execPath, [mux, "test"], {env, stdio: ["pipe", "pipe", "pipe"]});
    const proxyLines = [];
    proxy.stdout.on("data", d => proxyLines.push(d.toString()));
    proxy.stdin.write(JSON.stringify({id: 20, method: "initialize", params: {galiaisReplay: 1, galiaisKeepAlive: true}}) + "\n");
    await waitFor(() => proxyLines.join("").includes('"id":20'), 4000);
    const probeWithProxy = JSON.parse(await runMuxCli(["--probe", "test"]));
    assert.equal(probeWithProxy.status, "client_only");
    proxy.stdin.end();
    const proxyExit = await new Promise(resolve => proxy.once("exit", resolve));
    assert.equal(proxyExit, 0);
    await sleep(60);
    const probeAfterProxy = JSON.parse(await runMuxCli(["--probe", "test"]));
    assert.equal(probeAfterProxy.hasClient, false, "daemon must release activeClient immediately when proxy exits");

    // 4. 跨版本 runProxy 升级应自动放行 REPLAY_ONLY 旧代（不再卡死在旧代重放队列）
    c = await connectMux(socket);
    c.send({id: 30, method: "initialize", params: {galiaisReplay: 1, galiaisKeepAlive: true}});
    await c.waitForMsg(m => m.id === 30, "init before stale replay");
    c.send({method: "emit/stale", params: {}});
    c.close();
    await sleep(120);
    const probeReplayOnly = JSON.parse(await runMuxCli(["--probe", "test"]));
    assert.equal(probeReplayOnly.status, "replay_only");

    const upgradeProxy = spawn(process.execPath, [mux, "test"], {
      env: {...env, GALIAIS_RUNTIME_GENERATION: "gen-new"},
      stdio: ["pipe", "pipe", "pipe"],
    });
    const upgradeOut = [];
    upgradeProxy.stdout.on("data", d => upgradeOut.push(d.toString()));
    upgradeProxy.stdin.write(JSON.stringify({id: 31, method: "initialize", params: {galiaisReplay: 1, galiaisKeepAlive: true}}) + "\n");
    await waitFor(() => upgradeOut.join("").includes('"id":31'), 6000);
    assert.equal(fs.readFileSync(path.join(home, "test.generation"), "utf8"), "gen-new");
    upgradeProxy.stdin.end();
    await new Promise(resolve => upgradeProxy.once("exit", resolve));
    await sleep(60);

    // 5. 未投递的延后 selfBuild/installApk（断连后才由后端发出）仍须保留给重连客户端
    c = await connectMux(socket);
    c.send({id: 40, method: "initialize", params: {galiaisReplay: 1, galiaisKeepAlive: true}});
    await c.waitForMsg(m => m.id === 40, "init for deferred install");
    c.send({method: "emit/undeliveredSelfBuild", params: {}});
    c.close();
    await sleep(140);
    const probeDeferred = JSON.parse(await runMuxCli(["--probe", "test"]));
    assert.equal(probeDeferred.activeWork, true, "undelivered selfBuild/installApk must stay queued until reconnect");

    // 6. 缺失 .pid 文件但套接字存活时，--stop 仍能经 reloadState + /proc 找回 PID 干净停止
    fs.unlinkSync(path.join(home, "test.pid"));
    await runMuxCli(["--stop", "test"]);
    assert.equal(fs.existsSync(socket), false);

    // 7. 残留假 .sock + 死亡 .pid 必须被 --probe 识别为 unavailable（不再误判 unknown 死锁）
    const fakeServer = net.createServer();
    await new Promise(resolve => fakeServer.listen(socket, resolve));
    fs.writeFileSync(path.join(home, "test.pid"), "999999\n");
    fakeServer.close();
    if (!fs.existsSync(socket)) fs.writeFileSync(socket, "");
    const probeStale = JSON.parse(await runMuxCli(["--probe", "test"]));
    assert.equal(probeStale.status, "unavailable");
  } finally {
    try { await runMuxCli(["--stop", "test"]); } catch {}
    try { daemon.kill("SIGKILL"); } catch {}
    fs.rmSync(home, {force: true, recursive: true});
  }
}

async function main() {
  testReplayWindow();
  await testUpdateReplay();
  await testOversizedRpcGuardAndStopDetached();
  await testUpgradeDeadlockFixes();
  testShellAndManifestContracts();
  testGuardIsolationBetweenPackages();
  await testKeepAliveFunctionsDirectly();
  await testGuestMuxPowerGuardAndAutoHeal();
  await testGuestMuxClaudeSessionsAndInitError();
  console.log("KEEPALIVE_TESTS_PASSED");
}

main().catch(err => {
  console.error("KEEPALIVE_TESTS_FAILED:", err);
  process.exit(1);
});
