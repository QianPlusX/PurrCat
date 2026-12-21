import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {
  DEFAULT_STEER_PROTOCOL,
  HARNESS_STEER_PROTOCOL,
  HARNESS_STEER_NEEDS_LOSS_RECOVERY,
  HARNESS_MODEL_VIA_CONFIG_OPTION,
  HARNESS_EFFORT_VIA_CONFIG_OPTION,
  HARNESS_EFFORT_FROM_ADVERTISED,
  HARNESS_MODEL_SELECT_UNCHECKED,
  HARNESS_PRUNE_UNSTARTABLE_MCP,
  HARNESS_COMPACTS_INLINE,
  effortConfigOptionId,
  isModelRefusalError,
  isEffortRefusedByModel,
  resolveHarnessCapabilities,
  pruneUnstartableMcpServers,
} from "../runtime/agent-capabilities.mjs";
import {AcpDriver} from "../runtime/acp-driver.mjs";

const MOCK_ACP_CHILD = `
const readline = require("node:readline");
const rl = readline.createInterface({input: process.stdin, crlfDelay: Infinity});
const seen = {steers: [], retracts: [], setModels: [], setConfigs: [], closes: []};
function send(obj) { process.stdout.write(JSON.stringify(obj) + "\\n"); }
rl.on("line", line => {
  const trimmed = line.trim();
  if (!trimmed) return;
  const msg = JSON.parse(trimmed);
  if (msg.method === "initialize") {
    return send({
      jsonrpc: "2.0",
      id: msg.id,
      result: {
        protocolVersion: 1,
        agentCapabilities: {sessionCapabilities: {close: true}},
        agentInfo: {name: "mock-acp", version: "1.0.0"},
      },
    });
  }
  if (msg.method === "session/new") {
    return send({
      jsonrpc: "2.0",
      id: msg.id,
      result: {
        sessionId: "sess-1",
        models: {availableModels: [{modelId: "model-alpha"}, {modelId: "model-beta"}]},
        configOptions: [
          {id: "model", options: [{value: "model-alpha"}, {value: "model-beta"}]},
          {id: "thinking_level", options: [{value: "low"}, {value: "high"}]},
        ],
      },
    });
  }
  if (msg.method === "session/set_model") {
    seen.setModels.push(msg.params);
    return send({jsonrpc: "2.0", id: msg.id, result: {ok: true, modelId: msg.params.modelId}});
  }
  if (msg.method === "session/set_config_option") {
    seen.setConfigs.push(msg.params);
    return send({jsonrpc: "2.0", id: msg.id, result: {ok: true, configId: msg.params.configId, value: msg.params.value}});
  }
  if (msg.method === "session/close") {
    seen.closes.push(msg.params.sessionId);
    return send({jsonrpc: "2.0", id: msg.id, result: {ok: true}});
  }
  if (msg.method === "_session/steer") {
    seen.steers.push(msg.params);
    return send({jsonrpc: "2.0", method: "session/update", params: {sessionId: msg.params.sessionId, update: {sessionUpdate: "steer_ack", count: seen.steers.length}}});
  }
  if (msg.method === "_session/steer/clear") {
    seen.retracts.push(msg.params);
    return send({jsonrpc: "2.0", method: "session/update", params: {sessionId: msg.params.sessionId, update: {sessionUpdate: "steer_clear_ack", count: seen.retracts.length}}});
  }
  if (msg.method === "_test/inspect") {
    return send({jsonrpc: "2.0", id: msg.id, result: seen});
  }
  if (msg.id !== undefined) {
    return send({jsonrpc: "2.0", id: msg.id, result: {}});
  }
});
`;

async function runTests() {
  // 1. Frozen positive-identity sets & maps
  assert.ok(Object.isFrozen(HARNESS_STEER_PROTOCOL));
  assert.throws(() => { HARNESS_STEER_PROTOCOL.evil = "pi-rpc"; }, TypeError);
  for (const s of [
    HARNESS_STEER_NEEDS_LOSS_RECOVERY,
    HARNESS_MODEL_VIA_CONFIG_OPTION,
    HARNESS_EFFORT_VIA_CONFIG_OPTION,
    HARNESS_EFFORT_FROM_ADVERTISED,
    HARNESS_MODEL_SELECT_UNCHECKED,
    HARNESS_PRUNE_UNSTARTABLE_MCP,
    HARNESS_COMPACTS_INLINE,
  ]) {
    assert.ok(s instanceof Set);
    assert.ok(Object.isFrozen(s));
    assert.throws(() => s.add("evil"), TypeError);
    assert.throws(() => s.delete("codex"), TypeError);
    assert.throws(() => s.clear(), TypeError);
  }

  assert.equal(HARNESS_STEER_PROTOCOL.pi, "pi-rpc");
  assert.equal(HARNESS_STEER_PROTOCOL.codex, "steering-request");
  assert.equal(HARNESS_STEER_PROTOCOL.claude, "steering-request");
  assert.equal(HARNESS_STEER_PROTOCOL.antigravity, "steering-request");
  assert.equal(HARNESS_STEER_PROTOCOL.kiro, "session-steer");
  assert.equal(HARNESS_STEER_PROTOCOL.kas, "session-steer");
  assert.equal(HARNESS_STEER_PROTOCOL.goose, "session-steer");
  assert.equal(HARNESS_STEER_PROTOCOL.opencode, "concurrent-prompt");
  assert.equal(HARNESS_STEER_PROTOCOL.opencode2, "concurrent-prompt");

  assert.deepEqual([...HARNESS_STEER_NEEDS_LOSS_RECOVERY].sort(), ["claude", "codex", "goose"]);
  assert.deepEqual([...HARNESS_MODEL_SELECT_UNCHECKED].sort(), ["antigravity", "omp", "opencode2"]);
  assert.deepEqual([...HARNESS_COMPACTS_INLINE].sort(), ["claude", "codex", "pi"]);

  // 2. effortConfigOptionId
  assert.equal(effortConfigOptionId("antigravity"), "thinking_level");
  assert.equal(effortConfigOptionId("pi"), "thought_level");
  assert.equal(effortConfigOptionId("codex"), "reasoning_effort");
  assert.equal(effortConfigOptionId("deepseek"), "reasoning_effort");
  assert.equal(effortConfigOptionId("copilot"), "reasoning_effort");
  assert.equal(effortConfigOptionId("goose"), "thinking_effort");
  assert.equal(effortConfigOptionId("claude"), "effort");
  assert.equal(effortConfigOptionId("unknown-cli"), "effort");

  // 3. isModelRefusalError vs isEffortRefusedByModel vs transport errors
  assert.equal(isModelRefusalError("codex", new Error("Unknown model 'gpt-99'")), true);
  assert.equal(isModelRefusalError("claude", new Error("model_not_found: claude-99")), true);
  assert.equal(isModelRefusalError("antigravity", {code: "MODEL_NOT_ADVERTISED", message: "not listed"}), true);
  assert.equal(isModelRefusalError("antigravity", new Error("Unknown model key MODEL_XYZ")), true);

  // Effort refusal MUST NOT be misclassified as model refusal
  const effortErr = new Error("reasoning_effort 'xhigh' is not supported by model gpt-4o-mini");
  assert.equal(isEffortRefusedByModel("codex", effortErr), true);
  assert.equal(isModelRefusalError("codex", effortErr), false);

  assert.equal(isEffortRefusedByModel("antigravity", new Error("thinking_level 'ultra' is invalid")), true);
  assert.equal(isEffortRefusedByModel("pi", new Error("thought_level not allowed for this model")), true);
  assert.equal(isEffortRefusedByModel("goose", new Error("thinking_effort unsupported value")), true);
  assert.equal(isEffortRefusedByModel("claude", {code: "EFFORT_NOT_SUPPORTED", message: "effort refused"}), true);

  // Transport, timeout, auth, rate-limit errors MUST return false for both
  for (const infraErr of [
    new Error("ECONNRESET: socket hang up"),
    new Error("ACP 请求超时：session/set_model"),
    new Error("429 Too Many Requests: rate limit exceeded"),
    new Error("401 Unauthorized: invalid api key"),
    new Error("503 Service Unavailable"),
    new Error("unexpected EOF on http2: RST_STREAM"),
    new Error("Agent 已停止"),
  ]) {
    assert.equal(isModelRefusalError("codex", infraErr), false, `model refusal false positive: ${infraErr.message}`);
    assert.equal(isEffortRefusedByModel("codex", infraErr), false, `effort refusal false positive: ${infraErr.message}`);
  }

  // 4. resolveHarnessCapabilities — known + unknown fail-closed
  const agyCaps = resolveHarnessCapabilities("antigravity", null, {sessionCapabilities: {close: true, fork: true}, loadSession: true});
  assert.ok(Object.isFrozen(agyCaps));
  assert.equal(agyCaps.known, true);
  assert.equal(agyCaps.steerProtocol, "steering-request");
  assert.equal(agyCaps.steerNeedsLossRecovery, false);
  assert.equal(agyCaps.modelViaConfigOption, true);
  assert.equal(agyCaps.effortViaConfigOption, true);
  assert.equal(agyCaps.effortFromAdvertised, true);
  assert.equal(agyCaps.effortConfigOptionId, "thinking_level");
  assert.equal(agyCaps.modelSelectUnchecked, true);
  assert.equal(agyCaps.pruneUnstartableMcp, true);
  assert.equal(agyCaps.compactsInline, false);
  assert.equal(agyCaps.supportsSessionClose, true);
  assert.equal(agyCaps.supportsSessionFork, true);
  assert.equal(agyCaps.supportsLoadSession, true);

  // Cloned profile inherits baseEngineId from manifest
  const clonedCodex = resolveHarnessCapabilities("cx_work", {id: "cx_work", baseEngineId: "codex"});
  assert.equal(clonedCodex.known, true);
  assert.equal(clonedCodex.steerProtocol, "steering-request");
  assert.equal(clonedCodex.steerNeedsLossRecovery, true);
  assert.equal(clonedCodex.compactsInline, true);

  // Unknown agentId MUST fail closed even if manifest/negotiatedCaps passed
  for (const unknownId of ["custom-unknown", "", null, undefined, "toString", "__proto__"]) {
    const caps = resolveHarnessCapabilities(unknownId, {capabilities: {fork: true}}, {sessionCapabilities: {close: true, fork: true}, loadSession: true});
    assert.ok(Object.isFrozen(caps));
    assert.equal(caps.steerProtocol, DEFAULT_STEER_PROTOCOL);
    for (const [k, v] of Object.entries(caps)) {
      if (typeof v === "boolean") {
        assert.equal(v, false, `unknown agentId=${String(unknownId)} must fail closed on ${k}`);
      }
    }
  }

  // 5. pruneUnstartableMcpServers
  const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-caps-"));
  try {
    const binDir = path.join(tmpDir, "bin");
    await fs.mkdir(binDir, {recursive: true});
    const okBin = path.join(binDir, "ok-mcp");
    const noExecBin = path.join(binDir, "no-exec-mcp");
    const dirCmd = path.join(binDir, "dir-as-cmd");
    const absBin = path.join(tmpDir, "abs-mcp");

    await fs.writeFile(okBin, "#!/bin/sh\nexit 0\n", {mode: 0o755});
    await fs.chmod(okBin, 0o755);
    await fs.writeFile(noExecBin, "#!/bin/sh\nexit 0\n", {mode: 0o644});
    await fs.chmod(noExecBin, 0o644);
    await fs.mkdir(dirCmd, {recursive: true});
    await fs.writeFile(absBin, "#!/bin/sh\nexit 0\n", {mode: 0o755});
    await fs.chmod(absBin, 0o755);

    const servers = [
      {name: "path-ok", command: "ok-mcp", args: ["--stdio"]},
      {name: "abs-ok", command: absBin},
      {name: "http-srv", type: "http", url: "https://mcp.example.com/rpc"},
      {name: "sse-srv", type: "sse", url: "https://mcp.example.com/sse"},
      {name: "url-only", url: "https://mcp.example.com/stream"},
      {name: "missing-bin", command: "does-not-exist-anywhere"},
      {name: "no-exec", command: "no-exec-mcp"},
      {name: "dir-cmd", command: dirCmd},
      {name: "empty-cmd", command: ""},
    ];

    const res = pruneUnstartableMcpServers(servers, binDir);
    assert.deepEqual(res.runnable.map(s => s.name), ["path-ok", "abs-ok", "http-srv", "sse-srv", "url-only"]);
    assert.deepEqual(res.pruned, [
      {name: "missing-bin", command: "does-not-exist-anywhere", reason: "not_found"},
      {name: "no-exec", command: "no-exec-mcp", reason: "not_executable"},
      {name: "dir-cmd", command: dirCmd, reason: "not_a_file"},
      {name: "empty-cmd", command: "", reason: "missing_command"},
    ]);

    // 6. AcpDriver: no duplicate closeSession, closeSession never calls start(), steer notifications, validateAdvertised
    const acpSrc = await fs.readFile(new URL("../runtime/acp-driver.mjs", import.meta.url), "utf8");
    const closeSessionMatches = acpSrc.match(/\basync\s+closeSession\s*\(/g) || [];
    assert.equal(closeSessionMatches.length, 1, "AcpDriver must have exactly one closeSession() method");

    // 6a. Unstarted / closed AcpDriver.closeSession MUST NOT invoke start()
    let startCalled = false;
    const idleDriver = new AcpDriver({
      agentId: "opencode2",
      manifest: {name: "OpenCode", launch: {command: "false", args: []}},
      env: process.env,
      cwd: tmpDir,
      onEvent: () => {},
    });
    const origStart = idleDriver.start.bind(idleDriver);
    idleDriver.start = async () => { startCalled = true; return origStart(); };
    const idleCloseRes = await idleDriver.closeSession("sess-idle");
    assert.equal(startCalled, false, "closeSession on unstarted driver must never call start()");
    assert.equal(idleCloseRes.ok, false);
    assert.equal(idleCloseRes.closed, true);
    assert.equal(idleDriver.retractSteer("sess-idle"), false);

    // 6b. Live mock ACP child process: steer notification, retractSteer, validateAdvertised, closeSession
    const mockScript = path.join(tmpDir, "mock-acp.cjs");
    await fs.writeFile(mockScript, MOCK_ACP_CHILD, "utf8");
    const events = [];
    const drv = new AcpDriver({
      agentId: "antigravity",
      manifest: {name: "MockACP", launch: {command: process.execPath, args: [mockScript]}},
      env: process.env,
      cwd: tmpDir,
      onEvent: ev => events.push(ev),
    });

    try {
      await drv.start();
      const sess = await drv.newSession(tmpDir);
      assert.equal(sess.sessionId, "sess-1");

      // Advertised options captured automatically from session/new
      await assert.rejects(
        () => drv.setModel("sess-1", "model-unlisted", {validateAdvertised: true}),
        err => err.code === "MODEL_NOT_ADVERTISED" && isModelRefusalError("antigravity", err),
      );
      await assert.rejects(
        () => drv.setConfigOption("sess-1", "thinking_level", "ultra", {validateAdvertised: true}),
        err => err.code === "CONFIG_OPTION_NOT_ADVERTISED" && isEffortRefusedByModel("antigravity", err),
      );
      // Explicit advertisedModels override works too
      await assert.rejects(
        () => drv.setModel("sess-1", "model-alpha", {validateAdvertised: true, advertisedModels: ["only-gamma"]}),
        err => err.code === "MODEL_NOT_ADVERTISED",
      );

      // Listed values succeed and reach mock backend
      const okModel = await drv.setModel("sess-1", "model-beta", {validateAdvertised: true});
      assert.equal(okModel.modelId, "model-beta");
      const okCfg = await drv.setConfigOption("sess-1", "thinking_level", "high", {validateAdvertised: true});
      assert.equal(okCfg.value, "high");

      // Steer notification & retractSteer
      drv.sendSteerNotification("sess-1", [{type: "text", text: "pivot now"}]);
      assert.equal(drv.retractSteer("sess-1"), true);

      // Wait briefly for mock notifications to round-trip via an inspect RPC
      const inspected = await drv.request("_test/inspect", {}, 5_000);
      assert.equal(inspected.setModels.length, 1);
      assert.equal(inspected.setModels[0].modelId, "model-beta");
      assert.equal(inspected.setConfigs.length, 1);
      assert.equal(inspected.setConfigs[0].value, "high");
      assert.equal(inspected.steers.length, 1);
      assert.equal(inspected.steers[0].sessionId, "sess-1");
      assert.equal(inspected.steers[0].prompt[0].text, "pivot now");
      assert.equal(inspected.retracts.length, 1);
      assert.equal(inspected.retracts[0].sessionId, "sess-1");

      const closeRes = await drv.closeSession("sess-1");
      assert.equal(closeRes.ok, true);

      // After driver.close(), closeSession must NOT restart driver
      drv.close();
      let restartAttempted = false;
      drv.start = async () => { restartAttempted = true; };
      const postClose = await drv.closeSession("sess-1");
      assert.equal(restartAttempted, false);
      assert.equal(postClose.closed, true);
    } finally {
      drv.close();
    }
  } finally {
    await fs.rm(tmpDir, {recursive: true, force: true});
  }

  console.log("AGENT_CAPABILITIES_TESTS_PASSED");
}

runTests().catch(err => {
  console.error("test-agent-capabilities FAILED:", err);
  process.exit(1);
});
