import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";

const HUB = fileURLToPath(new URL("../runtime/agent-hub.mjs", import.meta.url));
const OMP_SID = "01a27642-b22b-75a9-8241-82adfa8c6101";
const OPENCODE_SID = "ses_live_context_fixture";

const acpFixtureSource = String.raw`
const readline = require("node:readline");
const kind = process.argv[2];
const sessionId = kind === "omp" ? "01a27642-b22b-75a9-8241-82adfa8c6101" : "ses_live_context_fixture";
const send = value => process.stdout.write(JSON.stringify(value) + "\n");
const update = payload => send({jsonrpc: "2.0", method: "session/update", params: {sessionId, update: payload}});
const rl = readline.createInterface({input: process.stdin});
rl.on("line", line => {
  const message = JSON.parse(line);
  if (message.method === "initialize") {
    send({jsonrpc: "2.0", id: message.id, result: {protocolVersion: 1, agentCapabilities: {loadSession: true}}});
  } else if (message.method === "session/new") {
    send({jsonrpc: "2.0", id: message.id, result: {
      sessionId,
      ...(kind === "omp" ? {modes: {availableModes: [{id:"default"}, {id:"plan"}], currentModeId:"default"}} : {}),
      models: {availableModels: [], currentModelId: null},
      configOptions: kind === "omp" ? [] : [{id:"mode", type:"select", currentValue:"build", options:[{value:"build"},{value:"plan"}]}],
    }});
  } else if (message.method === "session/set_mode") {
    send({jsonrpc:"2.0", id:message.id, error:{code:-32602, message:"mode refused"}});
  } else if (message.method === "session/set_config_option") {
    const changed = require("node:fs").existsSync(process.env.HOME + "/mode-changed");
    send({jsonrpc:"2.0", id:message.id, result:{configOptions:[{id:"mode", currentValue:changed ? "build" : message.params.value}]}});
  } else if (message.method === "session/prompt") {
    require("node:fs").appendFileSync(process.env.HOME + "/dispatches", kind + "\n");
    update({sessionUpdate: "agent_message_chunk", content: {type: "text", text: "live-" + kind}});
    setTimeout(() => {
      const usage = kind === "omp"
        ? {inputTokens: 300, outputTokens: 10, totalTokens: 1210, cachedReadTokens: 900}
        : {inputTokens: 300, outputTokens: 10, totalTokens: 1214, cachedReadTokens: 900, thoughtTokens: 4};
      send({jsonrpc: "2.0", id: message.id, result: {stopReason: "end_turn", usage}});
    }, 700);
  } else if (message.id !== undefined) {
    send({jsonrpc: "2.0", id: message.id, result: {}});
  }
});
`;

function liveUsageEvent(frames, agentId, sessionId) {
  return frames
    .filter(frame => frame.method === "agent/event" && frame.params?.agentId === agentId && frame.params?.sessionId === sessionId)
    .map(frame => frame.params.update)
    .find(update => update?.sessionUpdate === "usage_update" && update.contextOnly === true);
}

function startHub(home) {
  const env = {...process.env, HOME: home, USERPROFILE: home, GALIAIS_PLUGIN_CTL_SOCKET: path.join(home, "ctl.sock")};
  for (const key of ["PI_CONFIG_DIR", "PI_PROFILE", "OMP_PROFILE", "PI_CODING_AGENT_DIR", "PI_CODING_AGENT_SESSION_DIR", "XDG_CONFIG_HOME", "XDG_DATA_HOME", "OPENCODE_CONFIG_CONTENT", "OPENCODE_DB"]) delete env[key];
  const child = spawn(process.execPath, [HUB], {env, stdio: ["pipe", "pipe", "pipe"]});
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
  createInterface({input: child.stdout, crlfDelay: Infinity}).on("line", line => {
    let packet;
    try { packet = JSON.parse(line); } catch (error) { fail(error); return; }
    frames.push(packet);
    const entry = pending.get(packet.id);
    if (!entry) return;
    pending.delete(packet.id);
    clearTimeout(entry.timer);
    if (packet.error) entry.reject(new Error(packet.error.message));
    else entry.resolve(packet.result);
  });
  const rpc = (method, params = {}) => new Promise((resolve, reject) => {
    const id = ++seq;
    const timer = setTimeout(() => {
      pending.delete(id);
      reject(new Error(`Hub RPC timeout: ${method}; ${stderr}`));
    }, 15_000);
    pending.set(id, {
      resolve: value => { clearTimeout(timer); resolve(value); },
      reject: error => { clearTimeout(timer); reject(error); },
    });
    child.stdin.write(JSON.stringify({id, method, params}) + "\n");
  });
  return {child, frames, rpc};
}

async function closeHub(hub) {
  const child = hub?.child;
  if (!child || child.exitCode !== null || child.signalCode !== null) return;
  const closed = new Promise(resolve => child.once("close", resolve));
  child.kill("SIGTERM");
  await Promise.race([closed, new Promise(resolve => setTimeout(resolve, 3_000))]);
}

async function writeOmpFixture(home, usage) {
  const dir = path.join(home, ".omp", "agent", "sessions", "-workspace");
  await fs.mkdir(dir, {recursive: true});
  const file = path.join(dir, `2026-12-14T00-00-00-000Z_${OMP_SID}.jsonl`);
  await fs.writeFile(file, [
    JSON.stringify({type: "session", version: 3, id: OMP_SID, cwd: "/workspace"}),
    JSON.stringify({type: "message", id: "msg-1", message: {role: "assistant", stopReason: "stop", content: [{type: "text", text: "ok"}], usage}}),
  ].join("\n") + "\n", "utf8");
}

async function writeOpenCodeFixture(home) {
  const dir = path.join(home, ".local", "share", "opencode");
  await fs.mkdir(dir, {recursive: true});
  const dbFile = path.join(dir, "opencode.db");
  const {DatabaseSync} = await import("node:sqlite");
  const db = new DatabaseSync(dbFile);
  db.exec("CREATE TABLE session_message (id TEXT PRIMARY KEY, session_id TEXT NOT NULL, type TEXT NOT NULL, seq INTEGER NOT NULL, time_created INTEGER, time_updated INTEGER, data TEXT NOT NULL)");
  db.prepare("INSERT INTO session_message (id, session_id, type, seq, time_created, time_updated, data) VALUES (?,?,?,?,?,?,?)")
    .run("msg-1", OPENCODE_SID, "assistant", 1, Date.now(), Date.now(), JSON.stringify({
      time: {created: Date.now()},
      tokens: {input: 300, output: 10, reasoning: 4, cache: {read: 900, write: 0}},
    }));
  db.close();
}

async function testHubLiveUsage() {
  const home = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-hub-live-"));
  let hub;
  try {
    const cwd = path.join(home, "workspace");
    await fs.mkdir(cwd, {recursive: true});
    const agentScript = path.join(home, "fixture-acp.cjs");
    await fs.writeFile(agentScript, acpFixtureSource, "utf8");
    hub = startHub(home);
    await hub.rpc("initialize");
    await hub.rpc("hub/configure", {
      manifests: [
        {id: "omp", name: "OMP Fixture", protocol: "acp", launch: {command: process.execPath, args: [agentScript, "omp"]}},
        {id: "opencode2", name: "OpenCode Fixture", protocol: "acp", launch: {command: process.execPath, args: [agentScript, "opencode2"]}},
      ],
    });

    const omp = await hub.rpc("sessions/create", {agentId: "omp", cwd});
    assert.equal(omp.session.remoteSessionId, OMP_SID);
    await writeOmpFixture(home, {input: 300, output: 10, cacheRead: 900, cacheWrite: 0, totalTokens: 1210, reasoningTokens: 4});
    const ompResult = await hub.rpc("sessions/prompt", {agentId: "omp", sessionId: omp.session.id, text: "probe"});
    assert.equal(ompResult.text, "live-omp");
    const ompLive = liveUsageEvent(hub.frames, "omp", omp.session.id);
    assert.ok(ompLive, "OMP hub must stream live usage_update with token breakdown");
    assert.equal(ompLive.used, 1210);
    assert.equal(ompLive.inputTokens, 1200);
    assert.equal(ompLive.cachedReadTokens, 900);
    assert.equal(ompLive.cachedWriteTokens, 0);
    assert.equal(ompLive.outputTokens, 10);
    assert.equal(ompLive.thoughtTokens, 4);
    assert.equal(ompResult.usage.inputTokens, 1200);
    assert.equal(ompResult.usage.cachedReadTokens, 900);
    assert.equal(ompResult.usage.outputTokens, 10);
    assert.equal(ompResult.contextUsage.used, 1210);

    const openCode = await hub.rpc("sessions/create", {agentId: "opencode2", cwd});
    assert.equal(openCode.session.remoteSessionId, OPENCODE_SID);
    await writeOpenCodeFixture(home);
    const openCodeResult = await hub.rpc("sessions/prompt", {agentId: "opencode2", sessionId: openCode.session.id, text: "probe"});
    assert.equal(openCodeResult.text, "live-opencode2");
    const openCodeLive = liveUsageEvent(hub.frames, "opencode2", openCode.session.id);
    assert.ok(openCodeLive, "OpenCode hub must stream live usage_update with token breakdown");
    assert.equal(openCodeLive.used, 1214);
    assert.equal(openCodeLive.inputTokens, 1200);
    assert.equal(openCodeLive.cachedReadTokens, 900);
    assert.equal(openCodeLive.cachedWriteTokens, 0);
    assert.equal(openCodeLive.outputTokens, 10);
    assert.equal(openCodeLive.thoughtTokens, 4);
    assert.equal(openCodeResult.usage.inputTokens, 1200);
    assert.equal(openCodeResult.usage.cachedReadTokens, 900);
    assert.equal(openCodeResult.usage.outputTokens, 10);
    assert.equal(openCodeResult.usage.thoughtTokens, 4);
    assert.equal(openCodeResult.contextUsage.used, 1214);
    const bot = {cwd, botSession: true, mode: "plan"};
    const planned = (await hub.rpc("sessions/create", {...bot, agentId:"opencode2"})).session;
    assert.equal(planned.mode, "plan");
    assert.equal(planned.configOptions.find(o => o.id === "mode").currentValue, "plan");
    await assert.rejects(hub.rpc("sessions/create", {...bot, agentId:"omp"}), /mode refused/);
    await assert.rejects(hub.rpc("sessions/create", {...bot, agentId:"omp", mode:"auto"}), /模式/);
    await assert.rejects(hub.rpc("sessions/create", {...bot, agentId:"opencode2", bypassPermissions:true}), /只读/);
    const owner = {agentId: "opencode2", sessionId: planned.id};
    const prompt = {...owner, text: "read only", expectedBotPermissions: {mode: "plan", bypassPermissions: false}};
    const sent = () => fs.readFile(path.join(home, "dispatches"), "utf8");
    const before = await sent();
    const changed = await hub.rpc("sessions/setConfigOption", {...owner, configId: "mode", value: "build"});
    assert.equal(changed.configOptions.find(o => o.id === "mode").currentValue, "build");
    await assert.rejects(hub.rpc("sessions/prompt", prompt), /权限/);
    await hub.rpc("sessions/setMode", {...owner, mode: "plan"});
    await assert.rejects(hub.rpc("sessions/setBypass", {...owner, enabled: true}), /只读/);
    await hub.rpc("sessions/setMode", {...owner, mode: "build"});
    await hub.rpc("sessions/setBypass", {...owner, enabled: true});
    await assert.rejects(hub.rpc("sessions/prompt", {...prompt, expectedBotPermissions: {mode: "build", bypassPermissions: false}}), /权限/);
    await hub.rpc("sessions/setBypass", {...owner, enabled: false});
    await hub.rpc("sessions/setMode", {...owner, mode: "plan"});
    await fs.writeFile(path.join(home, "mode-changed"), "1");
    const refused = await hub.rpc("sessions/prompt", prompt).catch(error => ({error: error.message}));
    assert.match(String(refused.error), /未确认会话模式/);
    assert.equal(await sent(), before, "changed permissions or rejected mode must not reach session/prompt");
    await fs.unlink(path.join(home, "mode-changed"));
    assert.equal((await hub.rpc("sessions/prompt", prompt)).text, "live-opencode2");
    assert.equal(await sent(), before + "opencode2\n");
  } finally {
    await closeHub(hub);
    await fs.rm(home, {recursive: true, force: true}).catch(() => {});
  }
}

await testHubLiveUsage();
console.log("LIVE_CONTEXT_USAGE_TESTS_PASSED");
