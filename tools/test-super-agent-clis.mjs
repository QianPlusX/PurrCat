import assert from "node:assert/strict";
import fs from "node:fs/promises";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import vm from "node:vm";
import {randomBytes, randomUUID} from "node:crypto";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {fileURLToPath} from "node:url";
import {resolveCliInstallation} from "../runtime/cli-components.mjs";
import {agyFailureMessage, agyToolDetails} from "../runtime/tool-details.mjs";
import {agyModelOptions} from "../runtime/agent-model-options.mjs";
import {AcpStreamStallError, computeStallTimeoutMs, extractStepUpdateDelta, parseAgyInternalRetryLine} from "../runtime/acp-driver.mjs";
import {parsePlanSteps} from "../runtime/plan-progress.mjs";

// Opt-in integration suite: installed binaries, production Claude host and Agy
// driver, deterministic local model endpoints. No external provider is needed.
function rpcProcess(binary, args, options) {
  const child = spawn(binary, args, {...options, detached: process.platform === "linux", stdio: ["pipe", "pipe", "pipe"]});
  const pending = new Map(), events = [], listeners = new Set();
  let seq = 0, stderr = "";
  child.stderr.on("data", data => { stderr = (stderr + data).slice(-2000); });
  const lines = createInterface({input: child.stdout});
  lines.on("line", line => {
    let msg;
    try { msg = JSON.parse(line); } catch { return; }
    if (msg.id != null && pending.has(msg.id)) pending.get(msg.id)(msg);
    else {
      events.push(msg);
      for (const listener of [...listeners]) listener();
      // Model fixtures never request tools; reject unexpected permission requests.
      if (msg.id != null) child.stdin.write(JSON.stringify({id: msg.id, error: {code: -32000, message: "Unexpected fixture tool request"}}) + "\n");
    }
  });
  child.on("error", () => {});
  const call = (method, params = {}) => new Promise((resolve, reject) => {
    const id = ++seq;
    const timer = setTimeout(() => { pending.delete(id); reject(new Error(`${method} timed out: ${stderr}`)); }, 60_000);
    pending.set(id, msg => { clearTimeout(timer); pending.delete(id); msg.error ? reject(new Error(msg.error.message)) : resolve(msg.result); });
    child.stdin.write(JSON.stringify({jsonrpc: "2.0", id, method, params}) + "\n");
  });
  return {
    call, events,
    notify(method, params = {}) { child.stdin.write(JSON.stringify({jsonrpc: "2.0", method, params}) + "\n"); },
    wait(predicate, after = 0) {
      return new Promise((resolve, reject) => {
        const timer = setTimeout(() => { listeners.delete(check); reject(new Error(`Event timed out: ${stderr}; events=${JSON.stringify(events.slice(after).map(e => ({method: e.method, type: e.params?.message?.type, subtype: e.params?.message?.subtype, reason: e.params?.reason})))}`)); }, 60_000);
        function check() {
          const match = events.slice(after).find(predicate);
          if (match) { clearTimeout(timer); listeners.delete(check); resolve(match); }
        }
        listeners.add(check); check();
      });
    },
    async close() {
      if (child.exitCode != null || child.signalCode != null) return;
      const closed = new Promise(resolve => child.once("close", resolve));
      child.stdin.end();
      const kill = setTimeout(() => {
        try { process.platform === "linux" ? process.kill(-child.pid, "SIGKILL") : child.kill("SIGKILL"); } catch {}
      }, 3000);
      await closed; clearTimeout(kill); lines.close();
    },
  };
}

async function modelServer() {
  let mode = "success", sequence = 0;
  const requests = [], waiters = new Set();
  const server = http.createServer(async (req, res) => {
    let raw = "";
    for await (const data of req) raw += data;
    const body = raw ? JSON.parse(raw) : {};
    if (req.url.includes("count_tokens")) { res.setHeader("Content-Type", "application/json"); res.end('{"input_tokens":10}'); return; }
    if (req.method !== "POST") { res.writeHead(404); res.end(); return; }
    requests.push({url: req.url, model: body.model});
    for (const waiter of [...waiters]) waiter();
    if (mode === "hold") return;
    if (mode === "error") {
      res.writeHead(400, {"Content-Type": "application/json"});
      res.end(JSON.stringify({type: "error", error: {type: "invalid_request_error", code: "invalid_request", message: "Local fixture rejects this request"}}));
      return;
    }
    const id = `fixture-${++sequence}`, text = "SUPER_AGENT_CLI_OK";
    res.writeHead(200, {"Content-Type": "text/event-stream", "Cache-Control": "no-cache"});
    const emit = (type, value) => res.write(`event: ${type}\ndata: ${JSON.stringify(value)}\n\n`);
    if (req.url.includes("responses")) {
      const message = {id: `msg-${id}`, type: "message", role: "assistant", status: "completed", content: [{type: "output_text", text, annotations: []}]};
      const response = {id, object: "response", created_at: Math.floor(Date.now() / 1000), model: body.model, status: "in_progress", output: []};
      emit("response.created", {type: "response.created", response});
      emit("response.output_item.added", {type: "response.output_item.added", output_index: 0, item: {...message, status: "in_progress", content: []}});
      emit("response.content_part.added", {type: "response.content_part.added", output_index: 0, item_id: message.id, content_index: 0, part: {type: "output_text", text: "", annotations: []}});
      emit("response.output_text.delta", {type: "response.output_text.delta", output_index: 0, item_id: message.id, content_index: 0, delta: text});
      emit("response.output_text.done", {type: "response.output_text.done", output_index: 0, item_id: message.id, content_index: 0, text});
      emit("response.output_item.done", {type: "response.output_item.done", output_index: 0, item: message});
      emit("response.completed", {type: "response.completed", response: {...response, status: "completed", output: [message], usage: {input_tokens: 10, output_tokens: 5, total_tokens: 15}}});
    } else if (req.url.includes("messages")) {
      emit("message_start", {type: "message_start", message: {id, type: "message", role: "assistant", model: body.model, content: [], stop_reason: null, stop_sequence: null, usage: {input_tokens: 10, output_tokens: 0}}});
      emit("content_block_start", {type: "content_block_start", index: 0, content_block: {type: "text", text: ""}});
      emit("content_block_delta", {type: "content_block_delta", index: 0, delta: {type: "text_delta", text}});
      emit("content_block_stop", {type: "content_block_stop", index: 0});
      emit("message_delta", {type: "message_delta", delta: {stop_reason: "end_turn", stop_sequence: null}, usage: {output_tokens: 5}});
      emit("message_stop", {type: "message_stop"});
    } else if (req.url.includes("generateContent") || req.url.includes("streamGenerateContent")) {
      res.write(`data: ${JSON.stringify({candidates: [{content: {role: "model", parts: [{text}]}, finishReason: "STOP", index: 0}], usageMetadata: {promptTokenCount: 10, candidatesTokenCount: 5, totalTokenCount: 15}})}\n\n`);
    } else { res.end(); return; }
    res.end();
  });
  await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
  return {
    url: `http://127.0.0.1:${server.address().port}`, requests,
    setMode(value) { mode = value; },
    waitRequest(after) {
      return new Promise((resolve, reject) => {
        const timer = setTimeout(() => { waiters.delete(check); reject(new Error("CLI did not contact the local model")); }, 45_000);
        function check() { if (requests.length > after) { clearTimeout(timer); waiters.delete(check); resolve(); } }
        waiters.add(check); check();
      });
    },
    async close() { server.closeAllConnections(); await new Promise(resolve => server.close(resolve)); },
  };
}

function isolatedEnv(fixture) {
  return {
    PATH: process.env.PATH, HOME: process.env.HOME, LANG: "C.UTF-8", TMPDIR: fixture,
    CLAUDE_CONFIG_DIR: path.join(fixture, "claude"),
    DISABLE_TELEMETRY: "1", DISABLE_ERROR_REPORTING: "1", CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: "1",
    HTTP_PROXY: "http://127.0.0.1:1", HTTPS_PROXY: "http://127.0.0.1:1", ALL_PROXY: "http://127.0.0.1:1", NO_PROXY: "127.0.0.1,localhost",
  };
}

async function testCodex(binary, fixture, server) {
  const config = {
    model: '"gpt-6.1-sol"', model_provider: '"super_agent_fixture"',
    'model_providers.super_agent_fixture': `{name="Local fixture",base_url="${server.url}/v1",wire_api="responses",requires_openai_auth=false,request_max_retries=0,stream_max_retries=0}`,
    'history.persistence': '"none"', mcp_servers: '{}',
  };
  const rpc = rpcProcess(binary, ["app-server", "--listen", "stdio://", ...Object.entries(config).flatMap(([key, value]) => ["-c", `${key}=${value}`])], {cwd: fixture, env: isolatedEnv(fixture)});
  try {
    await rpc.call("initialize", {clientInfo: {name: "super-agent-test", version: "1.0.0"}, capabilities: {experimentalApi: true}});
    rpc.notify("initialized");
    const started = await rpc.call("thread/start", {cwd: fixture, ephemeral: true, model: "gpt-6.1-sol", modelProvider: "super_agent_fixture", approvalPolicy: "never", sandbox: "read-only"});
    const threadId = started.thread.id;
    const turn = () => rpc.call("turn/start", {threadId, input: [{type: "text", text: "Reply SUPER_AGENT_CLI_OK. Do not call tools.", text_elements: []}]});
    const completed = (after) => rpc.wait(e => e.method === "turn/completed" && e.params.threadId === threadId, after);
    let after = rpc.events.length;
    await turn();
    assert.equal((await completed(after)).params.turn.status, "completed");
    assert.ok(rpc.events.slice(after).some(e => e.method === "item/agentMessage/delta" && e.params.delta.includes("SUPER_AGENT_CLI_OK")));
    server.setMode("hold"); after = rpc.events.length;
    const requestCount = server.requests.length;
    const pending = await turn(); await server.waitRequest(requestCount);
    await rpc.call("turn/interrupt", {threadId, turnId: pending.turn.id});
    assert.equal((await completed(after)).params.turn.status, "interrupted");
    server.setMode("success"); after = rpc.events.length; await turn();
    assert.equal((await completed(after)).params.turn.status, "completed");
    server.setMode("error"); after = rpc.events.length; await turn();
    assert.equal((await completed(after)).params.turn.status, "failed");
    console.log("CODEX_REAL_CLI_PASSED: complete, interrupt, retry, provider error");
  } finally { await rpc.close(); server.setMode("success"); }
}

async function testClaude(fixture, server) {
  const rpc = rpcProcess(process.execPath, [fileURLToPath(new URL("../runtime/claude-host.mjs", import.meta.url))], {cwd: fixture, env: isolatedEnv(fixture)});
  let sessionId;
  try {
    await rpc.call("initialize");
    const options = {cwd: fixture, trustProject: true, customProvider: true, apiKey: "local-fixture", baseUrl: server.url, model: "claude-sonnet-4-6", allowDelegation: false, artifactsEnabled: false};
    const opened = await rpc.call("session/open", options);
    sessionId = opened.sessionId;
    await rpc.call("session/setEffort", {sessionId, effort: "high"});
    console.log("Claude session opened and effort applied");
    const turn = () => rpc.call("turn/start", {sessionId, clientMessageId: randomUUID(), content: "Reply SUPER_AGENT_CLI_OK. Do not call tools."});
    const completed = (after) => rpc.wait(e => e.method === "claude/message" && e.params.sessionId === sessionId && e.params.message.type === "result", after);
    let after = rpc.events.length;
    await turn();
    let result = (await completed(after)).params.message;
    assert.equal(result.is_error, false); assert.equal(result.result.trim(), "SUPER_AGENT_CLI_OK");
    console.log("Claude first turn completed");
    server.setMode("hold"); after = rpc.events.length;
    const requestCount = server.requests.length;
    await turn(); await server.waitRequest(requestCount);
    console.log("Claude held request reached fixture; interrupting");
    await rpc.call("turn/interrupt", {sessionId});
    const interrupted = await rpc.wait(e => e.params?.sessionId === sessionId &&
      ((e.method === "claude/sessionClosed" && e.params.interrupted) || (e.method === "claude/message" && e.params.message.type === "result")), after);
    assert.ok(interrupted.params.interrupted || interrupted.params.message?.solbraidInterrupted, "Interrupted Claude turn must carry an interruption outcome");
    console.log("Claude interruption confirmed");
    assert.ok((await rpc.call("session/active")).sessions.every(s => s.sessionId !== sessionId || !s.busy));
    server.setMode("success");
    if (interrupted.method === "claude/sessionClosed") await rpc.call("session/open", {...options, resume: sessionId});
    console.log("Claude session ready to retry");
    after = rpc.events.length; await turn();
    assert.equal((await completed(after)).params.message.result.trim(), "SUPER_AGENT_CLI_OK");
    console.log("Claude retry completed");
    server.setMode("error"); after = rpc.events.length; await turn();
    assert.equal((await completed(after)).params.message.is_error, true);
    console.log("CLAUDE_REAL_HOST_PASSED: complete, effort, interrupt, retry, provider error");
  } finally {
    if (sessionId) await rpc.call("session/close", {sessionId}).catch(() => {});
    await rpc.close(); server.setMode("success");
  }
}

async function testAntigravity(binary, fixture, server) {
  const source = await fs.readFile(new URL("../runtime/agent-hub.mjs", import.meta.url), "utf8");
  const start = source.indexOf("function inferModelContextWindow(");
  const end = source.indexOf("\nasync function queryAgyCatalog(", start);
  const settingsPath = path.join(fixture, "agy-settings.json");
  const model = "gpt-6.1-sol";
  await fs.writeFile(settingsPath, JSON.stringify({modelProvider: "gemini", model, customModelsConfig: {customModels: {[model]: {apiProvider: "gemini", modelName: model}}}}));
  const Driver = vm.runInNewContext(source.slice(start, end) + "\nAgyStreamJsonDriver", {
    fs, path, process, spawn, createInterface, setTimeout, clearTimeout, setInterval, clearInterval, AcpStreamStallError, computeStallTimeoutMs, extractStepUpdateDelta, parseAgyInternalRetryLine,
        acpStallClock: () => ({monotonicMs: 0}),
    agyFailureMessage, agyToolDetails, agyModelOptions, parsePlanSteps, resolveAgyConcreteModel: value => value, hubDelegateTokenMap: new Map(),
    writeAgyCustomSettings: async () => settingsPath,
  });
  const updates = [];
  const driver = new Driver({agentId: "antigravity", binary, cwd: fixture, providerInfo: {id: "fixture"},
    env: {...isolatedEnv(fixture), GEMINI_API_KEY: "fixture", GOOGLE_GEMINI_BASE_URL: server.url, GEMINI_API_BASE_URL: server.url,
      AGY_LLM_GATEWAY_URL: server.url, AGY_LLM_GATEWAY_API_KEY: "fixture", AGY_LLM_GATEWAY_MODELS: model},
    onEvent: event => updates.push(event.update),
  });
  try {
    const turn = () => driver.prompt(randomBytes(8).toString("hex"), "Reply SUPER_AGENT_CLI_OK. Do not call tools.", {model, effort: "high"});
    let result = await turn();
    assert.equal(result.stopReason, "end_turn"); assert.equal(result.text.trim(), "SUPER_AGENT_CLI_OK");
    assert.ok(updates.some(e => e.sessionUpdate === "agent_message_complete"));
    server.setMode("hold"); const requestCount = server.requests.length;
    const pending = turn(); await server.waitRequest(requestCount); await driver.cancel();
    assert.equal((await pending).stopReason, "cancelled");
    server.setMode("success"); assert.equal((await turn()).stopReason, "end_turn");
    server.setMode("error"); await assert.rejects(turn());
    console.log("ANTIGRAVITY_REAL_DRIVER_PASSED: complete, interrupt, retry, provider error");
  } finally { driver.close(); server.setMode("success"); }
}

export async function testSuperAgentClis(selected = ["codex", "claude", "antigravity"]) {
  const fixture = await fs.mkdtemp(path.join(os.tmpdir(), "solbraid-superagent-clis-"));
  const server = await modelServer();
  try {
    for (const id of selected) {
      const installation = await resolveCliInstallation(id);
      console.log(`Testing ${id} ${installation.version}`);
      if (id === "codex") await testCodex(installation.binary, fixture, server);
      else if (id === "claude") await testClaude(fixture, server);
      else if (id === "antigravity") await testAntigravity(installation.binary, fixture, server);
      else throw new Error(`Unknown engine ${id}`);
    }
  } finally {
    await server.close();
    await fs.rm(fixture, {recursive: true, force: true, maxRetries: 5, retryDelay: 100});
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await testSuperAgentClis(process.argv.length > 2 ? process.argv.slice(2) : undefined);
  console.log("SUPER_AGENT_REAL_CLI_TESTS_PASSED");
}
