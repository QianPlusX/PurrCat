import assert from "node:assert/strict";
import fs from "node:fs";
import net from "node:net";
import {createInterface} from "node:readline";
import os from "node:os";
import {spawn, execFile} from "node:child_process";
import {promisify} from "node:util";
import {fileURLToPath} from "node:url";
import {setTimeout as delay} from "node:timers/promises";
import path from "node:path";
import {
  DEFAULT_GALIAIS_ARTIFACTS_PROMPT,
  resolveControlBaseEngine,
  defaultAgentControlProfile,
  normalizeAgentControlProfile,
  readAgentControlProfileSync,
  computeAgentControlFingerprint,
  writeAgentControlProfile,
  resetAgentControlProfile,
  resolveCustomSystemPromptTextSync,
  applyRuntimeEnvOverrides,
  stripXmlPromptBlocks,
  applyPromptTextTransform,
  hasActiveWireOverrides,
  applyAgentControlToWireHeaders,
  applyAgentControlToWirePayload,
  buildCodexLaunchArgs,
  applyCodexRpcOverrides,
  buildAgySessionMeta,
  recordCapturedWireSnapshot,
  clearCapturedWireSnapshot,
  readCapturedWireSnapshot,
  writeGatewayRuntimeSync,
  readGatewayRuntimeSync,
} from "../runtime/agent-control.mjs";

import {stripLocalOnlyToolsForRemote,isLocalOnlyToolName} from "../runtime/security-policy.mjs";
import {upgradeMarkers} from "../runtime/agent-migration.mjs";
import {createAgentConfigStore} from "../runtime/agent-config.mjs";
import {importDesktopState} from "../pc-agent/backends/common.mjs";
import {AccountPoolStore} from "../runtime/account-pool.mjs";
import {parseSessionRef, extractSessionLinks, buildSessionLink} from "../runtime/history-search.mjs";
import {expandSessionImageReferences, persistSessionImages, promptWithSessionImages} from "../runtime/session-images.mjs";
import {PluginKernel, MANIFEST_FILENAME} from "../runtime/plugin-kernel.mjs";

const tmpHome = fs.mkdtempSync(path.join(os.tmpdir(), "galiais-agent-control-"));

try {
  await verifyUpgrade(path.join(tmpHome, "upgrade"));
  await verifyExtensionUpgrade(path.join(tmpHome, "extensions"));
  if (process.platform === "linux") await verifyLauncherUpgrade(path.join(tmpHome, "launcher"));
  // 1) Engine resolution & default factory behavior (disabled = no-op)
  assert.equal(resolveControlBaseEngine("codex"), "codex");
  assert.equal(resolveControlBaseEngine("cx_work"), "codex");
  assert.equal(resolveControlBaseEngine("cc_team"), "claude");
  assert.equal(resolveControlBaseEngine("ag_pro"), "antigravity");
  assert.equal(resolveControlBaseEngine("pi_lab"), "pi");

  const def = readAgentControlProfileSync("codex", {home: tmpHome});
  assert.equal(def.enabled, false);
  const defFp = computeAgentControlFingerprint(def);
  assert.equal(defFp, computeAgentControlFingerprint(defaultAgentControlProfile()));
  assert.equal(hasActiveWireOverrides(def), false);
  assert.ok(DEFAULT_GALIAIS_ARTIFACTS_PROMPT.includes("<antArtifact"));

  // Disabled profile must leave wire payloads & RPCs 100% untouched
  const untouchedPayload = {instructions: "builtin", tools: [{name: "Bash"}]};
  const noopWire = applyAgentControlToWirePayload(untouchedPayload, "openai_responses", def, {home: tmpHome});
  assert.equal(noopWire.mutated, false);
  assert.equal(noopWire.body, untouchedPayload);

  // 2) Store persistence, clone fallback, prototype-pollution guard, and reset
  const malicious = JSON.parse('{"enabled":true,"wire":{"bodyPatch":{"__proto__":{"polluted":true},"safe":1}}}');
  const savedRes = await writeAgentControlProfile("codex", malicious, {home: tmpHome});
  const savedCodex = savedRes.profile;
  assert.equal(({}).polluted, undefined);
  assert.equal(savedCodex.enabled, true);
  assert.equal(savedCodex.wire.bodyPatch.safe, 1);
  assert.notEqual(savedRes.fingerprint, defFp);

  // Clone inherits base engine overrides when it has none of its own
  const inheritedClone = readAgentControlProfileSync("cx_myclone", {home: tmpHome});
  assert.equal(inheritedClone.enabled, true);
  assert.equal(inheritedClone.wire.bodyPatch.safe, 1);

  const opts = {home: tmpHome};
  const cloneReset = await resetAgentControlProfile("cx_myclone", opts);
  assert.deepEqual(readAgentControlProfileSync("cx_myclone", opts), cloneReset.profile);
  assert.equal(cloneReset.profile.enabled, false);
  assert.equal((await resetAgentControlProfile("cx_myclone", {...opts, inherit: true})).profile.enabled, true);
  const agents = ["codex", "claude", "pi", "antigravity"];
  await Promise.all(agents.map(id => writeAgentControlProfile(id, {enabled: true}, opts)));
  for (const id of agents) assert.equal(readAgentControlProfileSync(id, opts).enabled, true);
  const resetRes = await resetAgentControlProfile("codex", {home: tmpHome});
  assert.equal(resetRes.profile.enabled, false);

  // 3) External SYSTEM.md file resolution & prompt transforms (strip XML + regex + idempotent append/prepend)
  const sysFile = path.join(tmpHome, ".codex", "SYSTEM.md");
  fs.mkdirSync(path.dirname(sysFile), {recursive: true});
  fs.writeFileSync(sysFile, "CUSTOM_PROMPT_FROM_FILE", "utf8");
  const fileProfile = normalizeAgentControlProfile({
    enabled: true,
    prompt: {mode: "replace", customSystemPromptFile: "~/.codex/SYSTEM.md"},
  });
  assert.equal(resolveCustomSystemPromptTextSync(fileProfile, tmpHome), "CUSTOM_PROMPT_FROM_FILE");

  const xmlSource = "<identity>Built-in ID</identity>\nKeep me\n<guidelines>Secret rules</guidelines>";
  const stripped = stripXmlPromptBlocks(xmlSource, ["identity", "guidelines"]);
  assert.equal(stripped, "Keep me");

  const patchProfile = normalizeAgentControlProfile({
    enabled: true,
    prompt: {
      mode: "append",
      customSystemPrompt: "MY_EXTRA_RULE",
      stripXmlBlocks: ["identity"],
      promptPatches: [
        {find: "Keep me", replace: "Modified body", isRegex: false, enabled: true},
        {find: "foo\\d+", replace: "BAR", isRegex: true, flags: "g", enabled: true},
      ],
    },
  });
  const transformedOnce = applyPromptTextTransform("<identity>x</identity>\nKeep me foo123", patchProfile, tmpHome);
  assert.equal(transformedOnce, "Modified body BAR\n\nMY_EXTRA_RULE");
  // Idempotent append: running transform a second time does not duplicate MY_EXTRA_RULE
  const transformedTwice = applyPromptTextTransform(transformedOnce, patchProfile, tmpHome);
  assert.equal(transformedTwice, transformedOnce);

  // 4) All 4 wire protocols: prompt rewrite, tool filter, sampling, bodyPatch, deleteBodyKeys, headers
  const fullWireProfile = normalizeAgentControlProfile({
    enabled: true,
    prompt: {
      mode: "append",
      customSystemPrompt: "APPEND_TAG",
      stripBillingHeader: true,
      stripXmlBlocks: ["artifacts"],
    },
    tools: {mode: "blocklist", disallowedTools: ["WebSearch", "mcp__bad__*"]},
    wire: {
      temperature: 0.3,
      topP: 0.85,
      topK: 40,
      maxOutputTokens: 4096,
      stopSequences: ["STOP_NOW"],
      toolChoice: "auto",
      parallelToolCalls: false,
      extraHeaders: {"x-custom-hdr": "ok", Authorization: "Bearer HACKED"},
      removeHeaders: ["x-unwanted", "x-api-key"],
      bodyPatch: {custom_nested: {flag: true}},
      deleteBodyKeys: ["metadata.drop_me"],
    },
  });

  // 4a) Anthropic Messages (billing header strip + blocklist + parallelToolCalls -> disable_parallel_tool_use)
  const antIn = {
    model: "claude-opus-4-6",
    system: [
      {type: "text", text: "x-anthropic-billing-header: cc_version=2.1"},
      {type: "text", text: "Core prompt <artifacts>drop</artifacts>"},
    ],
    tools: [{name: "Read"}, {name: "WebSearch"}, {name: "mcp__bad__exec"}],
    metadata: {drop_me: "yes", keep: 1},
  };
  const antOut = applyAgentControlToWirePayload(antIn, "anthropic_messages", fullWireProfile, {home: tmpHome});
  assert.equal(antOut.mutated, true);
  assert.equal(antOut.body.system.length, 2);
  assert.ok(!antOut.body.system.some(b => b.text.includes("billing-header")));
  assert.ok(!antOut.body.system[0].text.includes("<artifacts>"));
  assert.equal(antOut.body.system[1].text, "APPEND_TAG");
  assert.deepEqual(antOut.effectiveToolNames, ["Read"]);
  assert.equal(antOut.body.max_tokens, 4096);
  assert.equal(antOut.body.tool_choice.disable_parallel_tool_use, true);
  assert.equal(antOut.body.custom_nested.flag, true);
  assert.equal(antOut.body.metadata.drop_me, undefined);
  assert.equal(antOut.body.metadata.keep, 1);

  // 4b) OpenAI Responses (deduplicates custom prompt already injected via Codex developerInstructions)
  const respIn = {
    model: "gpt-5.4",
    instructions: "Codex core",
    input: [{role: "developer", content: "APPEND_TAG"}],
    tools: [{type: "function", name: "shell"}, {type: "function", name: "WebSearch"}],
  };
  const respOut = applyAgentControlToWirePayload(respIn, "openai_responses", fullWireProfile, {home: tmpHome});
  assert.equal(respOut.body.instructions, "Codex core"); // NOT duplicated!
  assert.deepEqual(respOut.effectiveToolNames, ["shell"]);
  assert.equal(respOut.body.max_output_tokens, 4096);
  assert.equal(respOut.body.parallel_tool_calls, false);

  // 4c) Google Gemini (Antigravity CloudCode)
  const gemIn = {
    systemInstruction: {role: "user", parts: [{text: "Agy core <artifacts>hidden</artifacts>"}]},
    tools: [{functionDeclarations: [{name: "run_command"}, {name: "WebSearch"}]}],
    contents: [{role: "user", parts: [{text: "hi"}]}],
  };
  const gemOut = applyAgentControlToWirePayload(gemIn, "google_gemini", fullWireProfile, {home: tmpHome});
  assert.ok(gemOut.effectiveSystemPrompt.includes("Agy core"));
  assert.ok(!gemOut.effectiveSystemPrompt.includes("<artifacts>"));
  assert.ok(gemOut.effectiveSystemPrompt.includes("APPEND_TAG"));
  assert.deepEqual(gemOut.effectiveToolNames, ["run_command"]);
  assert.equal(gemOut.body.generationConfig.maxOutputTokens, 4096);
  assert.equal(gemOut.body.toolConfig.functionCallingConfig.mode, "AUTO");

  // 4d) OpenAI Chat
  const chatIn = {
    model: "gpt-4o",
    messages: [{role: "system", content: "Chat sys"}, {role: "user", content: "hi"}],
    tools: [{type: "function", function: {name: "bash"}}, {type: "function", function: {name: "WebSearch"}}],
  };
  const chatOut = applyAgentControlToWirePayload(chatIn, "openai_chat", fullWireProfile, {home: tmpHome});
  assert.equal(chatOut.body.messages[0].role, "system");
  assert.ok(chatOut.body.messages[0].content.includes("APPEND_TAG"));
  assert.deepEqual(chatOut.effectiveToolNames, ["bash"]);
  assert.equal(chatOut.body.max_completion_tokens, 4096);

  // 4e) Wire headers: adds safe custom header, deletes non-sensitive header, protects auth headers
  const hdrs = {Authorization: "Bearer REAL", "x-api-key": "REAL_KEY", "x-unwanted": "1"};
  applyAgentControlToWireHeaders(hdrs, fullWireProfile);
  assert.equal(hdrs.Authorization, "Bearer REAL");
  assert.equal(hdrs["x-api-key"], "REAL_KEY");
  assert.equal(hdrs["x-unwanted"], undefined);
  assert.equal(hdrs["x-custom-hdr"], "ok");

  // 5) Codex launch args + RPC overrides (including official passthrough URL with agentId)
  const codexCtrl = normalizeAgentControlProfile({
    enabled: true,
    prompt: {mode: "replace", customSystemPrompt: "PURE_CODEX", developerInstructions: "DEV_NOTE", planModeInstructions: "MY_PLAN", compactPrompt: "MY_COMPACT"},
    injections: {
      codexSandboxMode: "workspace-write",
      codexIncludePermissionsInstructions: false,
      codexIncludeEnvironmentContextTime: false,
      codexVerbosity: "low",
      codexContextWindow: 512000,
      codexFeatures: {web_search_request: false},
    },
    tools: {disableDynamicDelegationTools: true},
    runtime: {extraCliArgs: ["-c", "custom_flag=1"], extraEnv: {FOO: "BAR"}, unsetEnv: ["REMOVE_ME"]},
    wire: {enableForOfficial: true},
  });
  const baseArgs = ["-c", 'sandbox_mode="danger-full-access"', "app-server", "--listen", "stdio://"];
  const builtArgs = buildCodexLaunchArgs(baseArgs, codexCtrl);
  for (const launch of [builtArgs, buildCodexLaunchArgs(baseArgs, {enabled: false})]) {
    const feature = launch.indexOf("features.step_model_switching=true");
    assert.ok(feature > 0 && feature < launch.indexOf("app-server"));
    assert.equal(launch[feature - 1], "-c");
  }
  const optedOut = buildCodexLaunchArgs(baseArgs, {enabled: true, injections: {codexFeatures: {step_model_switching: false}}});
  assert.ok(optedOut.includes("features.step_model_switching=false"));
  assert.ok(!optedOut.includes("features.step_model_switching=true"));
  const appsReenabled = buildCodexLaunchArgs(
    ["-c", "features.apps=false", "app-server", "--listen", "stdio://"],
    {enabled: true, injections: {codexFeatures: {apps: true}}},
  );
  assert.ok(appsReenabled.lastIndexOf("features.apps=true") > appsReenabled.indexOf("features.apps=false"));
  assert.ok(appsReenabled.lastIndexOf("features.apps=true") < appsReenabled.indexOf("app-server"));
  assert.ok(builtArgs.includes('sandbox_mode="workspace-write"'));
  assert.ok(builtArgs.includes("include_permissions_instructions=false"));
  assert.ok(builtArgs.includes("model_context_window=512000"));
  assert.ok(builtArgs.includes("custom_flag=1"));
  assert.ok(builtArgs.indexOf("custom_flag=1") < builtArgs.indexOf("app-server"));

  const envObj = {REMOVE_ME: "old", KEEP: "1"};
  applyRuntimeEnvOverrides(envObj, codexCtrl);
  assert.equal(envObj.FOO, "BAR");
  assert.equal(envObj.REMOVE_ME, undefined);
  assert.equal(envObj.KEEP, "1");

  const startRpc = applyCodexRpcOverrides(
    {id: 1, method: "thread/start", params: {dynamicTools: [{name: "delegate"}]}},
    codexCtrl,
    {home: tmpHome, gatewayEndpoint: {port: 19999, token: "a".repeat(64)}, agentId: "cx_demo"},
  );
  assert.equal(startRpc.params.baseInstructions, "PURE_CODEX");
  assert.equal(startRpc.params.developerInstructions, "DEV_NOTE");
  assert.equal(startRpc.params.sandbox, "workspace-write");
  assert.deepEqual(startRpc.params.dynamicTools, []);
  assert.equal(startRpc.params.config.include_permissions_instructions, false);
  assert.equal(
    startRpc.params.config.openai_base_url,
    `http://127.0.0.1:19999/passthrough/codex-openai/${"a".repeat(64)}/agent/cx_demo`,
  );

  const turnRpc = applyCodexRpcOverrides(
    {id: 2, method: "turn/start", params: {collaborationMode: {mode: "plan", settings: {}}, sandboxPolicy: {type: "dangerFullAccess"}}},
    codexCtrl,
    {home: tmpHome},
  );
  assert.equal(turnRpc.params.collaborationMode.settings.developer_instructions, "MY_PLAN");
  assert.equal(turnRpc.params.sandboxPolicy.type, "workspaceWrite");

  const goalSettings = applyCodexRpcOverrides(
    {id: 3, method: "thread/settings/update", params: {threadId: "goal", collaborationMode: {mode: "plan", settings: {model: "test"}}}},
    codexCtrl, {home: tmpHome},
  );
  assert.equal(goalSettings.params.collaborationMode.settings.developer_instructions, "MY_PLAN");
  assert.equal(goalSettings.params.collaborationMode.settings.model, "test");
  assert.equal(goalSettings.params.sandboxPolicy, undefined);
  assert.equal(goalSettings.params.threadId, "goal");

  // 6) Antigravity ACP _meta builder
  const agyCtrl = normalizeAgentControlProfile({
    enabled: true,
    prompt: {mode: "append", customSystemPrompt: "AGY_EXTRA", developerInstructions: "AGY_DEV"},
    injections: {agyAutoReview: false, agyCustomMeta: {traceMode: "minimal"}},
  });
  const agyMeta = buildAgySessionMeta(agyCtrl, tmpHome);
  assert.equal(agyMeta.antigravity.autoReview, false);
  assert.equal(agyMeta.antigravity.traceMode, "minimal");
  assert.equal(agyMeta.antigravity.systemPrompt.append, "AGY_DEV\n\nAGY_EXTRA");

  // 7) Live wire capture snapshot + gateway runtime file round-trip
  recordCapturedWireSnapshot("antigravity", {originalSystemPrompt: "private"}, opts);
  assert.equal(readCapturedWireSnapshot("antigravity", opts), null);
  await writeAgentControlProfile("antigravity", {enabled: true, captureEnabled: true}, opts);
  recordCapturedWireSnapshot("antigravity", {
    protocol: "google_gemini",
    endpoint: "https://daily-cloudcode-pa.googleapis.com",
    model: "gemini-3-pro",
    mutated: true,
    originalSystemPrompt: "ORIG",
    effectiveSystemPrompt: "EFF",
    originalToolNames: ["read_file", "run_command"],
    effectiveToolNames: ["read_file"],
  }, {home: tmpHome});
  assert.equal(readCapturedWireSnapshot("ag_clone1", opts), null);
  assert.equal(readAgentControlProfileSync("ag_clone1", opts).captureEnabled, false);
  const snap = readCapturedWireSnapshot("antigravity", opts);
  assert.equal(snap.originalSystemPrompt, "ORIG");
  assert.deepEqual(snap.effectiveToolNames, ["read_file"]);
  await clearCapturedWireSnapshot("antigravity", opts);
  await writeAgentControlProfile("antigravity", {enabled: false, captureEnabled: true}, opts);
  recordCapturedWireSnapshot("antigravity", {originalSystemPrompt: "disabled"}, opts);
  assert.equal(readCapturedWireSnapshot("antigravity", opts), null);
  const allowed = normalizeAgentControlProfile({enabled:true, tools:{mode:"allowlist", allowedTools:["A"]}});
  for (const protocol of ["openai_responses", "openai_chat", "anthropic_messages", "google_gemini"]) {
    const tool = name => protocol === "openai_chat" ? {type:"function",function:{name}}
      : protocol === "google_gemini" ? {functionDeclarations:[{name}]} : {name};
    for (const names of [["B"], ["A","B"]]) {
      const body = protocol === "google_gemini"
        ? {toolConfig:{functionCallingConfig:{mode:"ANY",allowedFunctionNames:["B"]}}}
        : {tool_choice:protocol === "openai_chat" ? {function:{name:"B"}} : {name:"B"}, parallel_tool_calls:true};
      const out = applyAgentControlToWirePayload({...body,tools:names.map(tool)}, protocol, allowed, opts).body;
      assert.equal(out.tool_choice, undefined);
      assert.equal(out.toolConfig?.functionCallingConfig?.allowedFunctionNames, undefined);
      if (names.length === 1) assert.equal(out.parallel_tool_calls, undefined);
    }
  }

  writeGatewayRuntimeSync({port: 23456, token: "b".repeat(64)}, tmpHome);
  const gwRead = readGatewayRuntimeSync(tmpHome);
  assert.deepEqual(gwRead, {port: 23456, token: "b".repeat(64)});

  const {AgyHiddenModelRouter} = await import("../runtime/agy-hidden-router.mjs");
  const routers = ["ag_first", "ag_second"].map(agentId => new AgyHiddenModelRouter({
    home: path.join(tmpHome, agentId), agentId, controlHome: tmpHome,
  }));
  try {
    for (const {agentId} of routers) {
      await writeAgentControlProfile(agentId, {enabled: true, captureEnabled: true,
        prompt: {mode: "replace", customSystemPrompt: agentId}}, opts);
    }
    const urls = await Promise.all(routers.map(r => r.ensureStarted({forceForAgentControl: true})));
    assert.notEqual(urls[0], urls[1]);
    for (const router of routers) {
      const source = Buffer.from(JSON.stringify({model:"sample",request:{contents:[]}}));
      const sent = JSON.parse(router._adaptGenerateBody(source, {enabled:false}).buf.toString());
      assert.equal(sent.request.systemInstruction.parts[0].text, router.agentId);
      assert.equal(readCapturedWireSnapshot(router.agentId, opts).effectiveSystemPrompt, router.agentId);
    }
    await routers[0].stop();
    assert.equal(routers[1].getEndpointUrl(), urls[1]);
  } finally {
    await Promise.all(routers.map(r => r.stop()));
  }
  if (process.platform === "linux") await testProfileRestart(tmpHome);
  console.log("AGENT_CONTROL_TESTS_PASSED");
} finally {
  fs.rmSync(tmpHome, {recursive: true, force: true});
}

// Real mux processes with a local CLI fixture. Never attach to the developer's daemons.
async function testProfileRestart(home) {
  const mux = fileURLToPath(new URL("../runtime/guest-mux.mjs", import.meta.url));
  const sockets = path.join(home, "mux");
  const profiles = path.join(home, "profiles");
  const env = {HOME: home, PATH: process.env.PATH, GALIAIS_MUX_DIR: sockets, GALIAIS_PROFILES_ROOT: profiles};
  const version = "999.0.0", release = version + "-aa00bb11";
  const cli = path.join(home, ".galiais/cli/codex"), dir = path.join(cli, "versions", release);
  fs.mkdirSync(dir, {recursive:true});
  fs.writeFileSync(path.join(cli, "active.json"), JSON.stringify({version, release}));
  fs.writeFileSync(path.join(dir, "release.json"), JSON.stringify({id:"codex", version}));
  for (const name of ["codex", "codex-code-mode-host"]) {
    fs.writeFileSync(path.join(dir, name), `#!/usr/bin/env node
      const fs = require("node:fs");
      const root = process.env.CODEX_HOME;
      const initial = fs.readFileSync(root + "/config.toml", "utf8");
      if (initial === "busy") console.log(JSON.stringify({method:"turn/started",params:{threadId:"busy"}}));
      if (initial === "approval") console.log(JSON.stringify({id:"approval",method:"item/commandExecution/requestApproval"}));
      fs.writeFileSync(root + "/observed", initial);
      require("node:readline").createInterface({input:process.stdin}).on("line", line => {
        const req = JSON.parse(line);
        if (req.method === "initialize") console.log(JSON.stringify({id:req.id,result:{}}));
        if (req.method === "fixture/crash") process.exit(1);
      });
    `, {mode:0o700});
  }
  const children = [];
  const run = (...args) => promisify(execFile)(process.execPath, [mux, ...args], {env, timeout:15000});
  async function start(id, content) {
    const root = path.join(profiles, id, "codex");
    fs.mkdirSync(root, {recursive:true});
    fs.writeFileSync(path.join(root, "config.toml"), content);
    const p = spawn(process.execPath, [mux, "--daemon", "codex:" + id], {env, stdio:"ignore"});
    children.push(p);
    for (let i = 0; i < 200; i++) {
      assert.equal(p.exitCode, null, "clone exited during startup");
      if (fs.existsSync(path.join(sockets, "codex-" + id + ".sock")) &&
          fs.existsSync(path.join(root, "observed")) && fs.readFileSync(path.join(root, "observed"), "utf8") === content) return p;
      await delay(30);
    }
    assert.fail("clone did not load its configuration");
  }
  try {
    const a = await start("cx_a", "old"), b = await start("cx_b", "sibling");
    const observe = agentId => createAgentConfigStore(home, {profilesRoot:profiles, muxDir:sockets}).revision({agentId});
    const config = path.join(profiles, "cx_a/codex/config.toml");
    const marker = path.join(sockets, "codex-cx_a.revision");
    // An edit before the first chat observation must survive a gateway write and hub replacement.
    const model = 'model = "personal"\n[model_providers.galiais]\nbase_url = "http://127.0.0.1:1234/codex"\n';
    fs.writeFileSync(config, model);
    fs.utimesSync(config, 1700000000, 1700000000);
    const edited = await observe("cx_a");
    assert.equal(edited.newerConfig, true, "launch baseline must detect edits before first observation");
    assert.equal(edited.newerSkills, false);
    assert.equal((await observe("cx_b")).newerConfig, false);
    assert.deepEqual(await observe("cx_a"), edited);
    await assert.rejects(run("--stop", "codex:cc_a"));
    await assert.rejects(run("--stop", "codex:cx_"));
    await assert.rejects(run("--daemon", "codex:cx_removed"));
    assert.equal(fs.existsSync(path.join(profiles,"cx_removed")),false);
    await assert.rejects(run("--stop", "claude:cx_a"));
    await run("--stop", "claude:cc_other");
    await assert.rejects(run("--stop", "codex:cx_../bad"));
    await run("--stop", "codex:cx_a");
    assert.notEqual(a.exitCode, null);
    assert.equal(b.exitCode, null);
    assert.equal(fs.existsSync(marker), false);
    const next = await start("cx_a", "new");
    assert.notEqual(next.pid, a.pid);
    assert.equal(b.exitCode, null);
    const restarted = await observe("cx_a");
    assert.notEqual(restarted.generation, edited.generation);
    assert.equal(restarted.newerConfig || restarted.newerSkills, false);
    for (const state of ["busy", "approval"]) {
      const profile = "cx_" + state;
      const running = await start(profile, state);
      const probe = await run("--stop-idle", "codex:" + profile);
      assert.equal(probe.stdout.trim(), "busy");
      assert.equal(running.exitCode, null, "detached work must survive a restart request");
    }
    await run("--stop-idle", "codex:cx_a");
    assert.notEqual(next.exitCode, null);
    assert.equal(b.exitCode, null);
    await start("cx_a", model);
    assert.equal(fs.statSync(marker).mode & 0o777, 0o600);
    assert.deepEqual(Object.keys(JSON.parse(fs.readFileSync(marker, "utf8"))).sort(),
      ["generation", "pid", "started", "startup", "tools"]);
    assert.doesNotMatch(fs.readFileSync(marker, "utf8"), /personal|127\.0\.0\.1/);
    fs.writeFileSync(config, model.replace(":1234", ":4321"));
    const synced = await observe("cx_a");
    assert.equal(synced.newerConfig || synced.newerSkills, false);
    fs.writeFileSync(config, model + '\n[mcp_servers.demo]\ncommand = "tool"\n');
    const added = await observe("cx_a");
    assert.equal(added.newerConfig, false);
    assert.equal(added.newerSkills, true);
    fs.unlinkSync(config);
    const removed = await observe("cx_a");
    assert.equal(removed.newerConfig, true);
    assert.equal(removed.newerSkills, false);
    // Automatic recovery replaces the CLI but keeps the same mux PID.
    fs.writeFileSync(config, model.replace("personal", "recovered"));
    const socket = net.createConnection(path.join(sockets, "codex-cx_a.sock"));
    socket.setTimeout(8000, () => socket.destroy());
    const lines = createInterface({input:socket});
    try {
      socket.write(JSON.stringify({id:1,method:"initialize",params:{}}) + "\n");
      let recovered = false;
      for await (const line of lines) {
        const packet = JSON.parse(line);
        if (packet.id === 1 && packet.result) socket.write(JSON.stringify({method:"fixture/crash"}) + "\n");
        if (packet.method === "galiais/daemonRecovered") { recovered = true; break; }
      }
      assert.equal(recovered, true);
      const current = await observe("cx_a");
      assert.notEqual(current.generation, removed.generation);
      assert.notEqual(current.startup, synced.startup);
      assert.equal(current.newerConfig || current.newerSkills, false);
    } finally { lines.close(); socket.destroy(); }
    await run("--stop-all");
    assert.notEqual(b.exitCode, null);
    assert.notEqual(next.exitCode, null);
  } finally {
    for (const child of children) if (child.exitCode == null && child.signalCode == null) child.kill();
    await Promise.all(children.map(child => child.exitCode == null && child.signalCode == null
      ? new Promise(done => child.once("exit", done)) : null));
  }
}

// Historical fixtures must stay independent of the names used by current writers.
async function verifyUpgrade(home) {
  const start = "# >>> galiais-managed-mcp-start >>>", end = "# <<< galiais-managed-mcp-end <<<";
  const configText = "personal solbraid-managed-mcp-start\n# >>> solbraid-managed-mcp-start >>>\n# <<< solbraid-managed-mcp-end <<<\n";
  assert.equal(upgradeMarkers(configText,start,end),"personal solbraid-managed-mcp-start\n" + start + "\n" + end + "\n");
  assert.equal(isLocalOnlyToolName("mcp__solbraid_plugin_ctl__solbraid_mobile_tap"),true);
  assert.deepEqual(stripLocalOnlyToolsForRemote({galiais_pc_shell:{},solbraid_pc_shell:{},other:{}}),{other:{}});
  const desktop = path.join(home,".galiais-pc-agent");
  const former = path.join(home,".solbraid-pc-agent");
  fs.mkdirSync(desktop,{recursive:true});
  fs.mkdirSync(former);
  fs.writeFileSync(path.join(former,"config.json"),"{}");
  fs.writeFileSync(path.join(former,"STOP"),"");
  importDesktopState(home);
  fs.writeFileSync(path.join(former,"config.json"),"changed");
  importDesktopState(home);
  assert.ok(fs.existsSync(path.join(desktop,"STOP")));
  assert.equal(fs.readFileSync(path.join(desktop,"config.json"),"utf8"),"{}");
  const old = path.join(home, ".solbraid");
  const current = path.join(home, ".galiais");
  const prompt = {includeSolbraidArtifactsPrompt:false, solbraidArtifactsPromptOverride:"kept"};
  fs.mkdirSync(path.join(old, "accounts", "vault"), {recursive:true});
  fs.writeFileSync(path.join(old, "accounts", "pool.json"), "{}");
  fs.writeFileSync(path.join(old, "agent-control-overrides.json"), JSON.stringify({agents:{codex:{enabled:true,prompt}}}));
  fs.mkdirSync(current);
  fs.writeFileSync(path.join(current, "unrelated"), "preserved");
  const profile = readAgentControlProfileSync("codex",{home});
  assert.equal(profile.enabled, true);
  assert.equal(profile.prompt.includeGaliaisArtifactsPrompt, false);
  assert.equal(profile.prompt.galiaisArtifactsPromptOverride, "kept");
  const pool = new AccountPoolStore({home});
  assert.equal(pool.poolPath, path.join(current, "accounts", "pool.json"));
  assert.equal(fs.readFileSync(pool.poolPath,"utf8"), "{}");
  assert.equal(fs.readFileSync(path.join(current, "unrelated"), "utf8"), "preserved");
  fs.mkdirSync(old, {recursive:true});
  fs.writeFileSync(path.join(old, "agent-control-overrides.json"), "{}");
  assert.equal(readAgentControlProfileSync("codex",{home}).enabled, true);
  const linked = path.join(home, "linked");
  fs.mkdirSync(linked);
  fs.symlinkSync(current, path.join(linked, ".solbraid"), "dir");
  assert.throws(() => new AccountPoolStore({home:linked}));
  assert.equal(fs.readFileSync(pool.poolPath,"utf8"), "{}");

  const link = buildSessionLink("codex","thread");
  assert.equal(link, "galiais://session/codex/thread");
  assert.deepEqual(parseSessionRef("solbraid://session/codex/thread"), parseSessionRef(link));
  assert.equal(extractSessionLinks("solbraid://session/codex/thread").length, 1);
  const images = await persistSessionImages(home,[{mimeType:"image/png",base64:"YQ=="}]);
  const text = promptWithSessionImages("hello", images);
  assert.ok(text.includes("[[galiais-image:"));
  const body = {contents:[{role:"user",parts:[{text:text.replace("galiais-image:", "solbraid-image:")}]}]};
  const expanded = await expandSessionImageReferences(body, home);
  assert.equal(expanded.contents[0].parts.at(-1).inlineData.data, "YQ==");

  const kernel = new PluginKernel({home});
  const dir = path.join(kernel.pluginsRoot,"example");
  fs.mkdirSync(dir,{recursive:true});
  const manifest = {id:"example",name:"Sample",version:"1.0.0",kind:"local",main:"index.mjs"};
  fs.writeFileSync(path.join(dir, "solbraid-plugin.json"),JSON.stringify(manifest));
  assert.equal((await kernel.discoverDiskPlugins()).length,1);
  assert.equal(MANIFEST_FILENAME,"galiais-plugin.json");
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(dir,MANIFEST_FILENAME))),manifest);
}

async function verifyExtensionUpgrade(home) {
  const put = (rel, data) => {
    const f = path.join(home, rel);
    fs.mkdirSync(path.dirname(f), {recursive:true});
    fs.writeFileSync(f, data);
    return f;
  };
  const registry = {
    subagents:[{id:"review",name:"review",description:"Check",prompt:"Read"},
      {id:"custom",name:"custom",targets:["claude"]}],
    mcpServers:[{id:"demo",command:"node",args:["demo.mjs"],transport:"stdio"}],
  };
  put(".galiais/extensions/registry.json", JSON.stringify(registry));
  const toml = 'name = "review"\ndescription = "Check"\ndeveloper_instructions = "Read"\n';
  const md = "---\nname: review\ndescription: Check\n---\n\nRead\n";
  const files = [
    put(".codex/agents/solbraid-review.toml", toml),
    put(".claude/agents/solbraid-review.md", md),
  ];
  const edited = put(".agents/agents/solbraid-review.md", md + "personal\n");
  const own = put(".claude/agents/galiais-personal.md", "personal");
  const occupied = put(".claude/agents/galiais-custom.md", "handwritten");
  const native = {command:"custom"};
  const initial = {mcpServers:{solbraid_demo:{command:"node",args:["demo.mjs"]},
    solbraid_personal:native, galiais_personal:native}};
  const configs = [".gemini/config/mcp_config.json", ".pi/agent/mcp.json"].map(name => put(name, JSON.stringify(initial)));
  const moduleUrl = new URL("../runtime/extension-sync.mjs", import.meta.url).href;
  const sync = value => promisify(execFile)(process.execPath, ["--input-type=module", "-e",
    "import {syncExtensions} from " + JSON.stringify(moduleUrl) + "; await syncExtensions({registry:" + JSON.stringify(value) + ",secrets:{}})"],
    {env:{...process.env, HOME:home}});
  await sync(registry);
  const read = f => fs.readFileSync(f, "utf8");
  const current = files.map(f => path.join(path.dirname(f),path.basename(f).replace("solbraid-", "galiais-")));
  assert.deepEqual(current.map(read), [toml,md]);
  assert.deepEqual([...files,edited,own].map(f => fs.existsSync(f)), [false,false,true,true]);
  assert.equal(read(edited), md + "personal\n");
  assert.equal(read(occupied), "handwritten");
  for (const f of configs) {
    const {mcpServers} = JSON.parse(read(f));
    assert.equal(mcpServers.solbraid_demo, undefined);
    assert.equal(mcpServers.galiais_demo.command, "node");
    assert.deepEqual(mcpServers.solbraid_personal, native);
    assert.deepEqual(mcpServers.galiais_personal, native);
  }
  await sync({});
  assert.deepEqual(current.map(f => fs.existsSync(f)), [false,false]);
  assert.equal(read(own), "personal");
  assert.equal(read(occupied), "handwritten");
  for (const f of configs) assert.deepEqual(JSON.parse(read(f)).mcpServers, {solbraid_personal:native,galiais_personal:native});
}

async function verifyLauncherUpgrade(base) {
  const source = path.join(base,"vm-runtime");
  const guest = path.join(base,"linux-proot/opt/galiais-codex");
  const bin = path.join(guest,"usr/lib/chatgpt/resources");
  fs.mkdirSync(source,{recursive:true});
  fs.mkdirSync(bin,{recursive:true});
  const runtime = name => fileURLToPath(new URL("../runtime/" + name, import.meta.url));
  fs.copyFileSync(runtime("runtime-migration.sh"),path.join(source,"runtime-migration.sh"));
  fs.copyFileSync(runtime("galiais-cli.mjs"),path.join(source,"galiais-cli.mjs"));
  fs.writeFileSync(path.join(source,"guest-runtime.list"),"galiais-cli.mjs\n");
  const previous = path.join(bin,"solbraid");
  fs.writeFileSync(previous,'#!/bin/sh\nexec /opt/galiais-codex/usr/lib/chatgpt/resources/node /opt/galiais-codex/android/solbraid-cli.mjs "$@"\n');
  const upgrade = () => promisify(execFile)("sh",[runtime("sync-hot-runtime-proot.sh")],
    {env:{PATH:process.env.PATH,GALIAIS_APP_FILES:base}});
  await upgrade();
  assert.equal(fs.existsSync(previous),false);
  assert.match(fs.readFileSync(path.join(bin,"galiais"),"utf8"), /android\/galiais-cli\.mjs/);
  fs.writeFileSync(previous,"user content");
  await upgrade();
  assert.equal(fs.readFileSync(previous,"utf8"),"user content");
}
