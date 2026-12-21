import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";
import {setTimeout as delay} from "node:timers/promises";
import {AcpDriver, AcpStreamStallError} from "../runtime/acp-driver.mjs";
import {createAgyStreamDriverClass} from "../runtime/agy-stream-driver.mjs";
import {CliBridgeDriver} from "../runtime/cli-bridge-driver.mjs";

const hubFile = fileURLToPath(new URL("../runtime/agent-hub.mjs", import.meta.url));
const agentId = "long-turn-fixture";
const pluginId = "local.long-turn";

async function waitFor(read, label, timeoutMs = 5_000) {
  const deadline = Date.now() + timeoutMs;
  do {
    const value = await read();
    if (value) return value;
    await delay(10);
  } while (Date.now() < deadline);
  throw new Error(`Timed out waiting for ${label}`);
}

async function closeChild(child) {
  if (!child || child.exitCode !== null || child.signalCode !== null) return;
  const closed = new Promise(resolve => child.once("close", resolve));
  child.kill("SIGTERM");
  const timer = setTimeout(() => child.kill("SIGKILL"), 4_000);
  try { await closed; } finally { clearTimeout(timer); }
}

function startHub(fixtureHome) {
  const child = spawn(process.execPath, [hubFile], {
    env: {...process.env, HOME: fixtureHome, USERPROFILE: fixtureHome,
      GALIAIS_PLUGIN_CTL_SOCKET: process.platform === "win32"
        ? `\\\\.\\pipe\\galiais-long-turn-${process.pid}` : path.join(fixtureHome, "ctl.sock")},
    stdio: ["pipe", "pipe", "pipe"],
  });
  const frames = [];
  const pending = new Map();
  let seq = 0;
  let stderr = "";
  const fail = error => {
    for (const entry of pending.values()) entry.reject(error);
    pending.clear();
  };
  child.stderr.on("data", chunk => { stderr = (stderr + chunk).slice(-8_192); });
  child.on("error", fail);
  child.stdin.on("error", fail);
  child.on("close", (code, signal) => fail(new Error(`Hub closed (${code ?? signal}): ${stderr}`)));
  const rl = createInterface({input: child.stdout, crlfDelay: Infinity});
  rl.on("line", line => {
    let packet;
    try { packet = JSON.parse(line); } catch (error) { fail(error); return; }
    frames.push(packet);
    const entry = pending.get(packet.id);
    if (!entry) return;
    pending.delete(packet.id);
    if (packet.error) entry.reject(new Error(packet.error.message));
    else entry.resolve(packet.result);
  });
  const rpc = (method, params = {}) => new Promise((resolve, reject) => {
    const id = ++seq;
    const timer = setTimeout(() => {
      pending.delete(id);
      reject(new Error(`Hub RPC timeout: ${method}; ${stderr}`));
    }, 8_000);
    pending.set(id, {
      resolve: value => { clearTimeout(timer); resolve(value); },
      reject: error => { clearTimeout(timer); reject(error); },
    });
    child.stdin.write(JSON.stringify({id, method, params}) + "\n");
  });
  return {child, frames, rpc};
}

const pluginSource = String.raw`
export function activate(ctx) {
  const runs = [], finished = [], afters = [], hookWaiters = new Map();
  ctx.rpc.register("state", () => ({runs, finished, afters, hooks: [...hookWaiters.keys()]}));
  ctx.rpc.register("release", ({sessionId}) => {
    hookWaiters.get(sessionId)?.();
    hookWaiters.delete(sessionId);
    return {};
  });
  ctx.hooks.onBeforePrompt(async ({text, sessionId}) => {
    if (text === "cancel-before-start" || text === "cancel-in-hook") {
      await new Promise(resolve => hookWaiters.set(sessionId, resolve));
    }
  });
  ctx.hooks.onAfterResponse(({sessionId}) => {
    afters.push(sessionId);
    return {notice: "after-hook-note"};
  });
  const pause = (ms, signal) => new Promise(resolve => {
    const done = () => { clearTimeout(timer); signal.removeEventListener("abort", done); resolve(); };
    const timer = setTimeout(done, ms);
    if (signal.aborted) done(); else signal.addEventListener("abort", done, {once: true});
  });
  ctx.drivers.register({
    id: "long-turn-fixture", name: "Long turn fixture", protocol: "plugin-driver",
    listModels: () => [{id: "fixture-model", label: "Fixture"}],
    execute: async ({prompt, sessionId, signal, emitChunk, emitThought, emitTool, emitPlan}) => {
      runs.push({sessionId, prompt});
      try {
        if (prompt === "fail") throw new Error("long-turn fixture failure");
        if (prompt === "fallback") return {text: "unstreamed reply"};
        if (prompt === "large") return {text: "界".repeat(700_000)};
        if (prompt === "slow") {
          await pause(600, signal);
          if (signal.aborted) return {stopReason: "cancelled"};
          emitThought("inspect");
          emitTool({toolCallId: "fixture-tool", title: "inspect", status: "completed"});
          emitPlan({id: "fixture-plan", markdown: "plan"});
          for (const text of ["first ", "second ", "done"]) {
            emitChunk(text);
            await pause(100, signal);
            if (signal.aborted) return {stopReason: "cancelled"};
          }
          return {usage: {input_tokens: 12, output_tokens: 4}};
        }
        if (prompt === "delete") {
          emitChunk("before delete");
          await pause(2_000, signal);
          emitChunk("must not escape after delete");
          return {stopReason: signal.aborted ? "cancelled" : "end_turn"};
        }
        emitChunk("reply:" + prompt);
        return {stopReason: "end_turn"};
      } finally { finished.push(sessionId); }
    },
  });
}
`;

async function testHubLifecycle(fixtureHome) {
  const cwd = path.join(fixtureHome, "workspace");
  const pluginDir = path.join(fixtureHome, ".galiais", "plugins", pluginId);
  await fs.mkdir(cwd, {recursive: true});
  await fs.mkdir(pluginDir, {recursive: true});
  await fs.writeFile(path.join(pluginDir, "galiais-plugin.json"), JSON.stringify({
    manifestVersion: "1.0.0", apiVersion: ">=1.0.0 <2.0.0", id: pluginId,
    name: "Long turn lifecycle fixture", version: "1.0.0", kind: "local",
    executionTier: "trusted-in-process", entrypoint: "index.mjs",
    capabilities: {required: ["agent.driver", "hooks.prompt", "rpc"], optional: []},
  }));
  await fs.writeFile(path.join(pluginDir, "index.mjs"), pluginSource);
  const hub = startHub(fixtureHome);
  const state = () => hub.rpc(`plugin.${pluginId}.state`);
  const create = async () => (await hub.rpc("sessions/create", {agentId, cwd})).session.id;
  const prompt = (sessionId, text, extra = {}) => hub.rpc("sessions/prompt", {agentId, sessionId, text, async: true, ...extra});
  const event = (method, turnId) => waitFor(
    () => hub.frames.find(f => f.method === method && f.params?.turnId === turnId)?.params, `${method}: ${turnId}`);
  const loadSession = async sessionId => {
    let res = await hub.rpc("sessions/load", {agentId, sessionId});
    if (res && typeof res.transfer === "string" && typeof res.chunk === "string") {
      let json = res.chunk;
      let offset = res.chunk.length;
      while (!res.done) {
        res = await hub.rpc("sessions/load", {agentId, sessionId, transfer: res.transfer, offset});
        json += res.chunk;
        offset += res.chunk.length;
      }
      return JSON.parse(json);
    }
    return res;
  };
  const idle = sessionId => waitFor(async () => {
    const loaded = await loadSession(sessionId);
    return !loaded.session.running && loaded.session;
  }, `released turn: ${sessionId}`);
  const sessionFile = sessionId => path.join(fixtureHome, ".galiais", "agent-sessions", agentId, `${sessionId}.json`);
  const isChunk = f => f.method === "agent/event" && f.params?.update?.sessionUpdate === "agent_message_chunk";
  try {
    assert.equal((await hub.rpc("initialize")).capabilities?.asyncPrompt, true);
    const sid = await create();
    const start = Date.now();
    const accepted = await prompt(sid, "slow", {clientMessageId: "client-long-turn"});
    assert.ok(Date.now() - start < 500, "Async RPC must accept the slow turn within 500 ms");
    assert.deepEqual(Object.keys(accepted).sort(), ["accepted", "async", "messageId", "turnId"]);
    assert.equal(accepted.accepted, true);
    assert.equal(accepted.async, true);
    assert.match(accepted.turnId, /^turn-[0-9a-f-]{36}$/);
    assert.equal(accepted.messageId, "client-long-turn");
    const started = await event("sessions/started", accepted.turnId);
    assert.equal(started.messageId, accepted.messageId);
    await Promise.all([
      assert.rejects(prompt(sid, "concurrent"), /该会话正在处理请求/),
      assert.rejects(hub.rpc("sessions/setModel", {agentId, sessionId: sid, model: "fixture-model"}), /该会话正在处理请求/),
    ]);
    const completed = await event("sessions/completed", accepted.turnId);
    assert.equal(completed.messageId, accepted.messageId);
    assert.equal(completed.stopReason, "end_turn");
    assert.equal(completed.text, "first second done");
    assert.equal(completed.textStreamed, true);
    assert.equal(completed.usage.inputTokens, 12);
    assert.equal(completed.usage.outputTokens, 4);
    for (const key of ["turnDiff", "contextUsage", "remoteSessionId"]) assert.ok(Object.hasOwn(completed, key));
    const responseIndex = hub.frames.findIndex(f => f.result?.turnId === accepted.turnId);
    const chunkIndex = hub.frames.findIndex(f => isChunk(f) && f.params.sessionId === sid);
    assert.ok(responseIndex >= 0 && chunkIndex > responseIndex, "Acceptance must precede streamed output on stdout");
    assert.ok(hub.frames.findIndex(f => f.method === "sessions/completed" && f.params.turnId === accepted.turnId) > chunkIndex);
    const record = await idle(sid);
    for (const role of ["user", "thought", "tool", "plan", "agent"]) assert.ok(record.messages.some(m => m.role === role), `Missing persisted ${role}`);

    // Omitted async retains the exact synchronous result shape, even for an immediate reply.
    const sync = await prompt(sid, "sync", {async: undefined});
    assert.deepEqual(Object.keys(sync).sort(), ["contextUsage", "remoteSessionId", "stopReason", "text", "turnDiff", "usage"]);
    assert.equal(sync.text, "reply:sync");
    const fast = await prompt(sid, "fast");
    await event("sessions/completed", fast.turnId);
    assert.notEqual(fast.turnId, accepted.turnId);
    const fastResponse = hub.frames.findIndex(f => f.result?.turnId === fast.turnId);
    const fastChunk = hub.frames.findIndex(f => isChunk(f) && f.params.update.content.text === "reply:fast");
    assert.ok(fastChunk > fastResponse, "Even an immediate driver must stream after acceptance");
    await idle(sid);
    for (const [text, expected] of [["fallback", "unstreamed reply"], ["large", ""]]) {
      const turn = await prompt(sid, text);
      const result = await event("sessions/completed", turn.turnId);
      assert.equal(result.text, expected);
      assert.equal(result.textStreamed, false);
      await idle(sid);
    }

    // A hook gate makes both immediate cancellation and cancellation during an awaited hook deterministic.
    for (const text of ["cancel-before-start", "cancel-in-hook"]) {
      const cancelSid = await create();
      const turn = await prompt(cancelSid, text);
      if (text === "cancel-in-hook") await waitFor(async () => (await state()).hooks.includes(cancelSid), "before-prompt hook");
      assert.equal((await hub.rpc("sessions/cancel", {agentId, sessionId: cancelSid})).ok, true);
      await hub.rpc(`plugin.${pluginId}.release`, {sessionId: cancelSid});
      const cancelled = await event("sessions/completed", turn.turnId);
      assert.equal(cancelled.stopReason, "cancelled");
      assert.equal(cancelled.messageId, turn.messageId);
      assert.equal(cancelled.text, "");
      assert.equal(cancelled.textStreamed, false);
      assert.ok(!(await state()).runs.some(run => run.sessionId === cancelSid), "Cancelled preparation must not invoke a driver");
      assert.ok(!hub.frames.some(f => isChunk(f) && f.params.sessionId === cancelSid));
      await idle(cancelSid);
      const next = await prompt(cancelSid, "recovered");
      assert.equal((await event("sessions/completed", next.turnId)).stopReason, "end_turn");
      await idle(cancelSid);
    }

    const failure = await prompt(sid, "fail");
    const failed = await event("sessions/failed", failure.turnId);
    assert.equal(failed.messageId, failure.messageId);
    assert.match(failed.message, /long-turn fixture failure/);
    await idle(sid);
    const saved = JSON.parse(await fs.readFile(sessionFile(sid), "utf8"));
    assert.ok(saved.messages.some(m => m.error && m.text === failed.message), "Failure must be persisted");
    assert.ok(!hub.frames.some(f => f.method === "sessions/completed" && f.params.turnId === failure.turnId));
    const recovered = await prompt(sid, "after-failure");
    assert.equal((await event("sessions/completed", recovered.turnId)).text, "reply:after-failure");
    await idle(sid);
    await assert.rejects(prompt(sid, "fail", {async: false}), /long-turn fixture failure/);
    await idle(sid);

    const deleteSid = await create();
    const deleting = await prompt(deleteSid, "delete");
    await waitFor(() => hub.frames.some(f => isChunk(f) && f.params.sessionId === deleteSid), "driver before deletion");
    const deleteStart = hub.frames.length;
    assert.equal((await hub.rpc("sessions/delete", {agentId, sessionId: deleteSid})).ok, true);
    await waitFor(async () => {
      const snapshot = await state();
      return snapshot.finished.includes(deleteSid) && snapshot.afters.includes(deleteSid);
    }, "deleted driver and turn finalization");
    await assert.rejects(fs.stat(sessionFile(deleteSid)), {code: "ENOENT"});
    await assert.rejects(hub.rpc("sessions/load", {agentId, sessionId: deleteSid}), /会话不存在/);
    assert.ok(!hub.frames.slice(deleteStart).some(f =>
      (f.method === "sessions/completed" || f.method === "sessions/failed") && f.params.turnId === deleting.turnId), "Deleted turn must not emit a ghost terminal event");
    assert.ok(!hub.frames.slice(deleteStart).some(f => isChunk(f) && f.params.sessionId === deleteSid));
    assert.ok(!hub.frames.slice(deleteStart).some(f =>
      f.method === "agent/event" && f.params?.kind === "notice" && f.params?.sessionId === deleteSid), "Deleted turn must not emit ghost afterHook notices");
  } finally {
    await closeChild(hub.child);
  }
}

const acpFixture = String.raw`
import {createInterface} from "node:readline";
import {setTimeout as delay} from "node:timers/promises";
const send = value => process.stdout.write(JSON.stringify(value) + "\n");
const requests = new Map(), runs = new Map();
let seq = 0;
const request = (method, params) => new Promise(resolve => {
  const id = "client-" + ++seq;
  requests.set(id, resolve);
  send({jsonrpc: "2.0", id, method, params});
});
createInterface({input: process.stdin}).on("line", async line => {
  const m = JSON.parse(line);
  if (!m.method) { requests.get(m.id)?.(m); requests.delete(m.id); return; }
  if (m.method === "initialize") { send({id: m.id, result: {protocolVersion: 1}}); return; }
  const sessionId = m.params?.sessionId;
  if (m.method === "session/cancel") {
    const run = runs.get(sessionId);
    if (run) { run.cancelled = true; send({id: run.id, result: {stopReason: "cancelled"}}); }
    return;
  }
  if (m.method !== "session/prompt") return;
  const run = {id: m.id, cancelled: false};
  runs.set(sessionId, run);
  const update = update => send({method: "session/update", params: {sessionId, update}});
  update({sessionUpdate: "focus_update", focus: "ready"});
  const mode = m.params.prompt[0].text;
  if (mode === "stream") {
    for (let i = 0; i < 6 && !run.cancelled; i++) {
      update({sessionUpdate: "agent_message_chunk", content: {type: "text", text: "chunk"}});
      await delay(90);
    }
  } else if (mode === "tool") {
    update({sessionUpdate: "tool_call", toolCallId: "active", title: "execute", status: "in_progress"});
    await delay(520);
    update({sessionUpdate: "tool_call_update", toolCallId: "active", status: "completed"});
  } else if (mode === "terminal-status-tools") {
    for (const status of ["completed", "FAILED", "cancelled", "canceled", "declined"]) {
      update({sessionUpdate: "tool_call", toolCallId: status, title: "execute", status});
    }
    update({sessionUpdate: "tool_call", toolCallId: "declined-later", title: "execute", status: "in_progress"});
    update({sessionUpdate: "tool_call_update", toolCallId: "declined-later", status: "declined"});
    return;
  } else if (mode === "terminal-stall" || mode === "client-activity") {
    const created = await request("terminal/create", {sessionId, command: process.execPath,
      args: ["-e", mode === "terminal-stall" ? "setTimeout(() => {}, 520)" : ""]});
    if (created.error) throw new Error(created.error.message);
    const terminalId = created.result.terminalId;
    if (mode === "terminal-stall") return;
    await request("terminal/wait_for_exit", {sessionId, terminalId});
    // With no running terminal or session/update events, client traffic alone must count as progress.
    for (let i = 0; i < 7; i++) {
      await request(i % 2 ? "fs/read_text_file" : "terminal/output",
        {sessionId, terminalId, path: process.env.LONG_TURN_READ_PATH});
      await delay(80);
    }
  } else if (mode === "permission") {
    await request("session/request_permission", {sessionId, options: [{optionId: "allow", kind: "allow_once"}]});
  } else if (mode === "exit") {
    process.exit(7);
  } else if (mode === "cancel") {
    return;
  }
  if (!run.cancelled) send({id: m.id, result: {stopReason: "end_turn"}});
  runs.delete(sessionId);
});
`;

async function testAcpTimeouts(fixtureHome) {
  const events = [];
  const driver = new AcpDriver({agentId: "acp-long-turn", cwd: fixtureHome,
    manifest: {name: "ACP fixture", launch: {command: process.execPath, args: ["--input-type=module", "-e", acpFixture]}},
    env: {...process.env, LONG_TURN_READ_PATH: hubFile}, onEvent: e => events.push(e),
    onPermissionRequest: async () => { await delay(420); return {outcome: {outcome: "selected", optionId: "allow"}}; },
  });
  let child;
  const prompt = (sid, mode = sid, options = {}) => driver.prompt(sid, [{type: "text", text: mode}], {stallTimeoutMs: 180, ...options});
  const ready = sid => waitFor(() => events.some(e => e.sessionId === sid && e.update?.focus === "ready"), `ACP ${sid}`);
  const clean = () => { assert.equal(driver.pending.size, 0); assert.equal(driver.promptWatchers.size, 0); };
  try {
    await driver.start();
    child = driver.child;
    for (const mode of ["stream", "tool", "permission", "client-activity"]) {
      const result = prompt(mode);
      await ready(mode);
      assert.equal([...driver.pending.values()][0]?.timer, null, "Default prompt must have no wall-clock timer");
      assert.equal((await result).stopReason, "end_turn");
      clean();
    }
    const start = Date.now();
    await assert.rejects(prompt("hard-timeout", "stream", {timeoutMs: 110}), /ACP 请求超时：session\/prompt/);
    assert.ok(Date.now() - start >= 90 && Date.now() - start < 500, "Explicit timeout must remain strict during streaming");
    clean();
    await driver.cancel("hard-timeout");
    await assert.rejects(prompt("terminal-status-tools"), error => error instanceof AcpStreamStallError);
    clean();

    // Retain the exited terminal in the map: only running terminals may suspend stall detection.
    const terminalOutcome = prompt("terminal-stall").then(
      value => ({value, at: Date.now()}), error => ({error, at: Date.now()}));
    const term = await waitFor(() => [...driver.terminals.values()].find(t => !t.exited), "running ACP terminal");
    await delay(280);
    assert.equal(term.exited, false);
    assert.equal(driver.pending.size, 1, "A silent running terminal must protect its turn");
    await term.exitPromise;
    const exitedAt = Date.now();
    const stalled = await terminalOutcome;
    assert.ok(stalled.error instanceof AcpStreamStallError);
    assert.ok(stalled.at >= exitedAt + 90, "Stall countdown must resume after terminal exit");
    assert.equal(driver.hasRunningTerminal(), false);
    assert.ok(driver.terminals.size > 0);
    clean();
    const cancelled = prompt("cancel");
    await ready("cancel");
    await driver.cancel("cancel");
    assert.equal((await cancelled).stopReason, "cancelled");
    clean();
    await assert.rejects(prompt("exit"), /已退出/);
    clean();
  } finally {
    driver.close();
    await closeChild(child);
  }
}

const cliFixture = String.raw`
const mode = process.argv[1];
const delay = ms => new Promise(resolve => setTimeout(resolve, ms));
(async () => {
  if (mode === "silent") { await delay(560); return; }
  const fragments = ['{"type":', '"text",', '"text":', '"partial', ' output', ' done"', '}\n'];
  for (let i = 0; i < 7; i++) {
    if (mode === "stderr") process.stderr.write("working\n");
    else process.stdout.write(mode === "partial" ? fragments[i] : "chunk;");
    await delay(80);
  }
  if (mode === "stderr") process.stdout.write("done");
})();
`;

async function testCliTimeouts(fixtureHome) {
  for (const [protocol, mode] of [["exec-stream", "stdout"], ["exec-stream", "stderr"], ["ndjson", "partial"]]) {
    const driver = new CliBridgeDriver({agentId: "cli-long-turn", env: process.env, onEvent() {},
      manifest: {name: "CLI fixture", protocol, launch: {command: process.execPath, args: ["-e", cliFixture, "{{prompt}}"]}},
    });
    try {
      const start = Date.now();
      // 冷启动到首条输出属于启动开销：给 1200ms 启动宽限，静默断言仍按 220ms 计。
      const result = await driver.prompt("stream", mode, {cwd: fixtureHome, idleTimeoutMs: 220, startupGraceMs: 1200});
      assert.equal(result.stopReason, "end_turn");
      assert.equal(result.text, mode === "stderr" ? "done" : mode === "partial" ? "partial output done" : "chunk;".repeat(7));
      assert.ok(Date.now() - start > 450, "Active output must outlive the idle timeout");
      const quietStart = Date.now();
      await assert.rejects(driver.prompt("silent", "silent", {cwd: fixtureHome, idleTimeoutMs: 220}), /执行超时/);
      assert.ok(Date.now() - quietStart >= 200 && Date.now() - quietStart < 520);
      await assert.rejects(driver.prompt("hard", mode, {cwd: fixtureHome, idleTimeoutMs: 220, timeoutMs: 180}), /执行超时/);
      assert.equal(driver.activeProcs.size, 0);
      if (mode === "stdout") {
        assert.equal((await driver.prompt("disabled", "silent", {cwd: fixtureHome, idleTimeoutMs: 0})).stopReason, "end_turn");
      }
    } finally {
      const children = [...driver.activeProcs.values()];
      driver.close();
      await Promise.all(children.map(closeChild));
    }
  }
}

async function testAgyTimeouts(fixtureHome) {
  const timers = [];
  const Driver = createAgyStreamDriverClass({
    home: fixtureHome,
    // Accelerate a regressed 20-minute wall timer without changing stream or stall timing.
    setTimeout: (fn, ms, ...args) => { timers.push(ms); return setTimeout(fn, ms >= 20 * 60 * 1000 ? 160 : ms, ...args); },
    resolveAgyConcreteModel: model => model,
    hubDelegateTokenMap: new Map(),
  });
  const binary = path.join(fixtureHome, "agy-long-turn");
  await fs.writeFile(binary, `#!${process.execPath}\n` + String.raw`
const emit = value => process.stdout.write(JSON.stringify(value) + "\n");
process.on("SIGTERM", () => process.exit(0));
let ticks = 0;
const timer = setInterval(() => {
  emit({event: "step_update", step_update: {step_type: "agent_response", state: "RUNNING", text_delta: "tick"}});
  if (++ticks === 7) {
    clearInterval(timer);
    emit({event: "result", result: {status: "SUCCESS"}});
  }
}, 80);
`, {mode: 0o755});
  const driver = new Driver({agentId: "antigravity", binary, cwd: fixtureHome, env: process.env, onEvent() {}});
  try {
    assert.equal((await driver.prompt("default", "stream")).stopReason, "end_turn");
    assert.ok(!timers.some(ms => ms >= 20 * 60 * 1000), `Default Antigravity prompt must not schedule a >= 20m wall timer; saw ${JSON.stringify(timers)}`);
    await assert.rejects(driver.prompt("timeout", "stream", {timeoutMs: 180}), /Antigravity 执行超时/);
    assert.equal(driver.activeProcs.size, 0, "A timed out CLI must be reaped, including one that exits 0 on SIGTERM");
  } finally {
    const children = [...driver.activeProcs];
    driver.close();
    await Promise.all(children.map(closeChild));
  }
}

const steerAcpFixture = String.raw`
import {createInterface} from "node:readline";
import {setTimeout as delay} from "node:timers/promises";
const send = value => process.stdout.write(JSON.stringify(value) + "\n");
const runs = new Map();
let sessSeq = 0;
createInterface({input: process.stdin}).on("line", async line => {
  const m = JSON.parse(line);
  if (!m.method) return;
  if (m.method === "initialize") {
    send({id: m.id, result: {protocolVersion: 1, agentCapabilities: {loadSession: true}}});
    return;
  }
  if (m.method === "session/new") {
    send({id: m.id, result: {sessionId: "remote-" + (++sessSeq)}});
    return;
  }
  const sessionId = m.params?.sessionId;
  const update = upd => send({method: "session/update", params: {sessionId, update: upd}});
  if (m.method === "_session/steering") {
    const run = runs.get(sessionId);
    if (!run || !run.supportsNativeSteer) {
      send({id: m.id, error: {code: -32601, message: "unsupported"}});
      return;
    }
    const steerText = (m.params?.prompt || []).map(b => b.text || "").join("");
    run.nativeSteerText = steerText;
    run.onNativeSteer?.(steerText);
    send({id: m.id, result: {outcome: "steered"}});
    return;
  }
  if (m.method === "session/cancel") {
    const run = runs.get(sessionId);
    if (run && !run.finished) {
      run.cancelled = true;
      run.finished = true;
      run.onCancel?.();
      send({id: run.id, result: {stopReason: "cancelled"}});
      runs.delete(sessionId);
    }
    return;
  }
  if (m.method !== "session/prompt") return;
  const promptText = (m.params?.prompt || []).map(b => b.text || "").join("");
  const supportsNativeSteer = promptText.startsWith("native:");
  const run = {id: m.id, cancelled: false, finished: false, supportsNativeSteer, onCancel: null, onNativeSteer: null};
  runs.set(sessionId, run);
  if (promptText === "multi-seg-turn1") {
    update({sessionUpdate: "agent_thought_chunk", content: {type: "text", text: "turn1-thought-0"}});
    update({sessionUpdate: "tool_call", toolCallId: "t1-tool-1", title: "check_nodes", status: "in_progress"});
    update({sessionUpdate: "tool_call_update", toolCallId: "t1-tool-1", status: "completed", rawOutput: "ok"});
    update({sessionUpdate: "agent_message_chunk", content: {type: "text", text: "seg-0-mihomo"}});
    update({sessionUpdate: "tool_call", toolCallId: "t1-tool-2", title: "probe_nodes", status: "in_progress"});
    update({sessionUpdate: "tool_call_update", toolCallId: "t1-tool-2", status: "completed", rawOutput: "48 nodes"});
    update({sessionUpdate: "agent_message_chunk", content: {type: "text", text: "seg-1-probed"}});
    await new Promise(resolve => {
      run.onCancel = resolve;
      setTimeout(resolve, 4_000);
    });
    if (!run.finished) {
      run.finished = true;
      send({id: m.id, result: {stopReason: "end_turn"}});
      runs.delete(sessionId);
    }
    return;
  }
  if (supportsNativeSteer) {
    update({sessionUpdate: "agent_thought_chunk", content: {type: "text", text: "pre-steer-thought"}});
    update({sessionUpdate: "tool_call", toolCallId: "native-tool-1", title: "long_check", status: "in_progress"});
    update({sessionUpdate: "agent_message_chunk", content: {type: "text", text: "pre-steer-progress"}});
    const steered = await new Promise(resolve => {
      run.onNativeSteer = resolve;
      run.onCancel = () => resolve(null);
      setTimeout(() => resolve(null), 4_000);
    });
    if (run.finished) return;
    if (steered) {
      // Simulate in-flight tool completing after steer acceptance, then post-steer work.
      update({sessionUpdate: "tool_call_update", toolCallId: "native-tool-1", status: "completed", rawOutput: "done-before-steer"});
      await delay(30);
      update({sessionUpdate: "agent_thought_chunk", content: {type: "text", text: "post-steer-thought"}});
      update({sessionUpdate: "agent_message_chunk", content: {type: "text", text: "post-steer-reply:" + steered}});
    }
    run.finished = true;
    send({id: m.id, result: {stopReason: "end_turn"}});
    runs.delete(sessionId);
    return;
  }
  update({sessionUpdate: "agent_thought_chunk", content: {type: "text", text: "turn2-thought"}});
  update({sessionUpdate: "agent_message_chunk", content: {type: "text", text: "turn2-reply:" + promptText}});
  run.finished = true;
  send({id: m.id, result: {stopReason: "end_turn"}});
  runs.delete(sessionId);
});
`;

async function testHubSteerOrdering(fixtureHome) {
  const steerHome = path.join(fixtureHome, "steer-hub");
  const cwd = path.join(steerHome, "workspace");
  await fs.mkdir(cwd, {recursive: true});
  const steerAgentId = "acp-steer-fixture";
  const hub = startHub(steerHome);
  const findEvent = (method, predicate) => waitFor(
    () => hub.frames.find(f => f.method === method && predicate(f.params))?.params,
    `${method}`,
  );
  try {
    await hub.rpc("initialize");
    await hub.rpc("hub/configure", {
      manifests: [{
        id: steerAgentId,
        name: "ACP Steer Fixture",
        protocol: "acp",
        launch: {command: process.execPath, args: ["--input-type=module", "-e", steerAcpFixture]},
      }],
    });

    // 1) interrupt_continue steer (Antigravity / generic ACP fallback):
    // Multi-segment Turn 1 is superseded mid-turn by steered User 2.
    const created1 = await hub.rpc("sessions/create", {agentId: steerAgentId, cwd});
    const sid1 = created1.session.id;
    const t1 = await hub.rpc("sessions/prompt", {
      agentId: steerAgentId,
      sessionId: sid1,
      clientMessageId: "user-t1",
      text: "multi-seg-turn1",
      async: true,
    });
    await findEvent("agent/event", p => p.sessionId === sid1 && p.update?.content?.text === "seg-1-probed");

    const steer1 = await hub.rpc("sessions/steer", {
      agentId: steerAgentId,
      sessionId: sid1,
      clientMessageId: "user-steer-2",
      text: "frp-direct-only",
    });
    assert.equal(steer1.ok, true);
    assert.equal(steer1.mode, "interrupt_continue");
    assert.equal(steer1.accepted, true);
    assert.notEqual(steer1.turnId, t1.turnId);

    const comp1 = await findEvent("sessions/completed", p => p.sessionId === sid1 && p.turnId === t1.turnId);
    assert.equal(comp1.stopReason, "cancelled");
    assert.equal(comp1.supersededBySteer, true);
    assert.equal(comp1.messageId, "user-t1");
    assert.equal(comp1.textStreamed, true);

    const comp2 = await findEvent("sessions/completed", p => p.sessionId === sid1 && p.turnId === steer1.turnId);
    assert.equal(comp2.stopReason, "end_turn");
    assert.equal(comp2.supersededBySteer, false);
    assert.equal(comp2.messageId, "user-steer-2");
    assert.equal(comp2.text, "turn2-reply:frp-direct-only");

    const loaded1 = await hub.rpc("sessions/load", {agentId: steerAgentId, sessionId: sid1});
    const seq1 = loaded1.session.messages.map(m => `${m.role}:${m.role === "tool" ? m.id : m.text}`);
    assert.deepEqual(seq1, [
      "user:multi-seg-turn1",
      "thought:turn1-thought-0",
      "tool:t1-tool-1",
      "agent:seg-0-mihomo",
      "tool:t1-tool-2",
      "agent:seg-1-probed",
      "user:frp-direct-only",
      "thought:turn2-thought",
      "agent:turn2-reply:frp-direct-only",
    ]);

    // 2) Native in-turn steer (_session/steering):
    // Pre-steer items + running tool must stay ABOVE the steered user message both live and on disk!
    const created2 = await hub.rpc("sessions/create", {agentId: steerAgentId, cwd});
    const sid2 = created2.session.id;
    const tNative = await hub.rpc("sessions/prompt", {
      agentId: steerAgentId,
      sessionId: sid2,
      clientMessageId: "user-native-1",
      text: "native:start",
      async: true,
    });
    await findEvent("agent/event", p => p.sessionId === sid2 && p.update?.content?.text === "pre-steer-progress");

    const steer2 = await hub.rpc("sessions/steer", {
      agentId: steerAgentId,
      sessionId: sid2,
      clientMessageId: "user-native-2",
      text: "keep-frp-direct",
    });
    assert.equal(steer2.ok, true);
    assert.equal(steer2.mode, "native");
    assert.equal(steer2.turnId, tNative.turnId);

    const steerApplied = await findEvent("agent/event", p => p.sessionId === sid2 && p.kind === "steer-applied");
    assert.equal(steerApplied.turnId, tNative.turnId);
    assert.equal(steerApplied.messageId, "user-native-2");

    // Mid-turn sessions/load snapshot must already place pre-steer items BEFORE user-native-2!
    const midLoad = await hub.rpc("sessions/load", {agentId: steerAgentId, sessionId: sid2});
    const midIdxPre = midLoad.session.messages.findIndex(m => m.role === "agent" && m.text === "pre-steer-progress");
    const midIdxSteer = midLoad.session.messages.findIndex(m => m.id === "user-native-2");
    assert.ok(midIdxPre >= 0 && midIdxSteer > midIdxPre, `Mid-turn load must keep pre-steer reply above steer user: ${JSON.stringify(midLoad.session.messages)}`);

    const compNative = await findEvent("sessions/completed", p => p.sessionId === sid2 && p.turnId === tNative.turnId);
    assert.equal(compNative.stopReason, "end_turn");
    assert.equal(compNative.messageId, "user-native-2");
    assert.equal(compNative.textStreamed, true);
    assert.equal(compNative.text, "post-steer-reply:keep-frp-direct");

    const loaded2 = await hub.rpc("sessions/load", {agentId: steerAgentId, sessionId: sid2});
    const seq2 = loaded2.session.messages.map(m => `${m.role}:${m.role === "tool" ? `${m.id}:${m.status}` : m.text}`);
    assert.deepEqual(seq2, [
      "user:native:start",
      "thought:pre-steer-thought",
      "tool:native-tool-1:completed",
      "agent:pre-steer-progress",
      "user:keep-frp-direct",
      "thought:post-steer-thought",
      "agent:post-steer-reply:keep-frp-direct",
    ]);
  } finally {
    await closeChild(hub.child);
  }
}

export async function testLongTurnLifecycle() {
  const fixtureHome = await fs.mkdtemp(path.join(os.tmpdir(), "galiais-long-turn-"));
  try {
    await testHubLifecycle(fixtureHome);
    await testHubSteerOrdering(fixtureHome);
    await testAcpTimeouts(fixtureHome);
    await testCliTimeouts(fixtureHome);
    if (process.platform !== "win32") await testAgyTimeouts(fixtureHome);
  } finally {
    await fs.rm(fixtureHome, {recursive: true, force: true});
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await testLongTurnLifecycle();
  console.log("LONG_TURN_LIFECYCLE_TESTS_PASSED");
}
