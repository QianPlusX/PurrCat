#!/usr/bin/env node
import assert from "node:assert/strict";
import fs from "node:fs";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import {SkydiveTaskStore, defaultSkydiveConfig, redactSkydiveConfig} from "../runtime/skydive-task-store.mjs";
import {
  syncCustomProtocols,
  getCustomProtocol,
  handleCustomProtocolHttp,
  fetchCustomProtocolCatalog,
  extractJsonPath,
} from "../runtime/provider-custom-protocols.mjs";
import {
  resolveEffectiveBackend,
  decideNextStep,
  reviewActionWithGuardian,
  testDecisionModelConnection,
  runCoordinatedSession,
} from "../runtime/skydive-decision-engine.mjs";
import {HOST_CONTROL_MCP_TOOLS, TOOL_ACTION_MAP} from "../runtime/host-control-mcp.mjs";
import {dispatchSkydiveAction} from "../runtime/skydive-control-ops.mjs";

const tmpRoot = fs.mkdtempSync(path.join(os.tmpdir(), "skydive-test-"));

function startMockServers() {
  const requests = [];
  let stepMode = "normal";
  let guardMode = "allow";

  const upstreamServer = http.createServer(async (req, res) => {
    let raw = "";
    for await (const chunk of req) raw += chunk;
    const body = raw ? JSON.parse(raw) : {};
    requests.push({server: "upstream", url: req.url, headers: req.headers, body});
    res.setHeader("Content-Type", "application/json");

    if (req.url === "/health") {
      res.end(JSON.stringify({status: "ok"}));
      return;
    }
    if (req.url === "/v1/models") {
      res.end(JSON.stringify({object: "list", data: [{id: "decision-model-1"}, {id: "fast-llm-1"}]}));
      return;
    }
    if (req.url === "/v1/rerank") {
      res.end(JSON.stringify({results: [{index: 0, document: "doc-top", score: 0.98}]}));
      return;
    }
    if (req.url === "/v1/custom-infer") {
      res.end(JSON.stringify({result: {action: "elem_1"}, echoTemplate: body.defaultTag || ""}));
      return;
    }
    if (req.url === "/v1/chat/completions" || req.url.endsWith("/chat/completions")) {
      const schemaName = body?.response_format?.json_schema?.name || "";
      if (schemaName === "skydive_safety_guard") {
        if (guardMode === "block") {
          res.end(JSON.stringify({
            choices: [{message: {content: JSON.stringify({safe: false, prompt_injection: true, destructive: false, financial_or_credential: false, requires_user_confirm: true, risk_level: "critical"})}}],
          }));
          return;
        }
        if (guardMode === "confirm") {
          res.end(JSON.stringify({
            choices: [{message: {content: JSON.stringify({safe: true, prompt_injection: false, destructive: false, financial_or_credential: true, requires_user_confirm: true, risk_level: "high"})}}],
          }));
          return;
        }
        res.end(JSON.stringify({
          choices: [{message: {content: JSON.stringify({safe: true, prompt_injection: false, destructive: false, financial_or_credential: false, requires_user_confirm: false, risk_level: "low"})}}],
        }));
        return;
      }
      if (schemaName === "skydive_smoke") {
        res.end(JSON.stringify({choices: [{message: {content: JSON.stringify({next_action: "elem_1", action_safe: true})}}]}));
        return;
      }
      if (stepMode === "escalate") {
        res.end(JSON.stringify({
          choices: [{message: {content: JSON.stringify({next_action: "escalate_system2", goal_completed: false, action_safe: true, needs_confirmation: false, needs_system2: true, progress_score: 2})}}],
        }));
        return;
      }
      res.end(JSON.stringify({
        choices: [{
          message: {content: JSON.stringify({next_action: "elem_1", goal_completed: false, action_safe: true, needs_confirmation: false, needs_system2: false, progress_score: 4})},
          logprobs: {content: [{token: "elem_1", logprob: -0.05}]},
        }],
      }));
      return;
    }
    res.statusCode = 404;
    res.end(JSON.stringify({error: "not found"}));
  });

  const gatewayServer = http.createServer(async (req, res) => {
    let raw = "";
    for await (const chunk of req) raw += chunk;
    const body = raw ? JSON.parse(raw) : {};
    requests.push({server: "gateway", url: req.url, headers: req.headers, body});
    res.setHeader("Content-Type", "application/json");
    res.end(JSON.stringify({
      choices: [{
        message: {
          content: JSON.stringify({
            type: "type",
            text: "PurrCat Skydive",
            confidence: 0.91,
            needsConfirmation: false,
            rationale: "Type query via System-2 fallback",
            guideLabel: "输入搜索词",
          }),
        },
      }],
    }));
  });

  return new Promise((resolve) => {
    upstreamServer.listen(0, "127.0.0.1", () => {
      gatewayServer.listen(0, "127.0.0.1", () => {
        resolve({
          upstreamUrl: `http://127.0.0.1:${upstreamServer.address().port}`,
          gatewayPort: gatewayServer.address().port,
          requests,
          setStepMode: (m) => { stepMode = m; },
          setGuardMode: (m) => { guardMode = m; },
          close: () => { upstreamServer.close(); gatewayServer.close(); },
        });
      });
    });
  });
}

const sampleObs = {
  packageName: "com.android.settings",
  appLabel: "设置",
  screenWidth: 1080,
  screenHeight: 2400,
  observationRevision: 7,
  privateContextDetected: false,
  uiTree: {
    packageName: "com.android.settings",
    nodes: [
      {index: 1, text: "WLAN", clickable: true, enabled: true, bounds: [40, 260, 1040, 380], centerX: 540, centerY: 320},
      {index: 2, text: "搜索设置", clickable: true, editable: true, enabled: true, bounds: [40, 420, 1040, 520], centerX: 540, centerY: 470},
    ],
  },
};

async function main() {
  // 1. Default Skydive config MUST be disabled (off by default) & zero built-in model name
  assert.equal(defaultSkydiveConfig().enabled, false);
  assert.equal(defaultSkydiveConfig().decisionModel.model, "");
  const store = new SkydiveTaskStore(path.join(tmpRoot, "skydive"));
  assert.equal(store.getConfig().enabled, false);
  const blockedWhenOff = await dispatchSkydiveAction("skydiveDecide", {goal: "Test"}, {taskStore: store});
  assert.equal(blockedWhenOff.ok, false);
  assert.equal(blockedWhenOff.disabled, true);

  const savedCfg = store.setConfig({
    enabled: true,
    defaultMode: "hybrid",
    decisionModel: {enabled: true, endpointUrl: "https://api.example.com/v1/", apiKey: "secret_demo_key", model: "decision-model-1"},
  });
  assert.equal(savedCfg.decisionModel.endpointUrl, "https://api.example.com/v1");
  const redacted = redactSkydiveConfig(savedCfg);
  assert.equal(redacted.decisionModel.apiKey, "***");
  assert.equal(redacted.decisionModel.hasApiKey, true);
  const updated = store.setConfig({defaultMode: "act", decisionModel: {apiKey: "***"}});
  assert.equal(updated.decisionModel.apiKey, "secret_demo_key");

  const task = store.createTask({goal: "Open WLAN settings", target: "mobile", mode: "act"});
  store.writeNote(task.id, "notes/steps.md", "step 1\nstep 2\n");
  const patchChanges = store.patchNotes(task.id, [
    "*** Begin Patch",
    "*** Update File: notes/steps.md",
    "@@",
    " step 1",
    "-step 2",
    "+step 2 done",
    "*** Add File: notes/summary.md",
    "+all good",
    "*** End Patch",
  ].join("\n"));
  assert.equal(patchChanges.length, 2);
  assert.match(store.readNote(task.id, "notes/steps.md"), /step 2 done/);
  assert.equal(store.searchNotes(task.id, "all good").length, 1);
  assert.throws(() => store.readNote(task.id, "../escape.txt"), /Invalid working-note path/);

  // 2. Pure generic backend resolution
  assert.equal(resolveEffectiveBackend({enabled: true, backend: "auto", providerId: "openai-main", model: "gpt-5"}), "gateway_llm");
  assert.equal(resolveEffectiveBackend({enabled: true, backend: "auto", endpointUrl: "https://api.example.com/v1", model: "gpt-4o"}), "openai_compatible");
  assert.equal(resolveEffectiveBackend({enabled: true, backend: "auto", providerId: "p1", customProtocolId: "custom:my_proto"}), "custom_protocol");

  // 3. Standard OpenAI JSON Schema decision + System-2 escalation + Guardian + Coordinated sessions
  const mock = await startMockServers();
  try {
    const dmCfg = {
      enabled: true,
      defaultMode: "act",
      clickPacingConfirm: true,
      pauseOnUserTouch: true,
      detectPrivateScreens: true,
      decisionModel: {
        enabled: true,
        backend: "openai_compatible",
        endpointUrl: mock.upstreamUrl,
        apiKey: "test_token_123",
        model: "decision-model-1",
        fallbackProviderId: "my-llm",
        fallbackModel: "gpt-5-mini",
        sendScreenshot: false,
        useJsonSchema: true,
      },
    };

    const conn = await testDecisionModelConnection({config: dmCfg, gatewayPort: mock.gatewayPort});
    assert.equal(conn.ok, true);
    assert.equal(conn.backend, "openai_compatible");
    assert.equal(conn.smokeDecision.label, "elem_1");

    const dec1 = await decideNextStep({config: dmCfg, gatewayPort: mock.gatewayPort, goal: "Open WLAN", observation: sampleObs});
    assert.equal(dec1.backend, "openai_compatible");
    assert.equal(dec1.action.type, "tap");
    assert.equal(dec1.action.x, 540);
    assert.equal(dec1.action.y, 320);
    assert.equal(dec1.action.label, "WLAN");

    mock.setStepMode("escalate");
    const dec2 = await decideNextStep({config: dmCfg, gatewayPort: mock.gatewayPort, goal: "Search PurrCat", observation: sampleObs});
    assert.equal(dec2.backend, "gateway_llm");
    assert.equal(dec2.escalatedFromSystem1, true);
    assert.equal(dec2.action.type, "type");
    assert.equal(dec2.action.text, "PurrCat Skydive");
    mock.setStepMode("normal");

    mock.setGuardMode("block");
    const gBlock = await reviewActionWithGuardian({config: dmCfg, goal: "Open WLAN", action: dec1.action, observation: sampleObs});
    assert.equal(gBlock.verdict, "block");
    mock.setGuardMode("confirm");
    const gConf = await reviewActionWithGuardian({config: dmCfg, goal: "Pay order", action: dec1.action, observation: sampleObs});
    assert.equal(gConf.verdict, "confirm_inplace");

    mock.setGuardMode("allow");
    const mobileCalls = [];
    const guideRun = await runCoordinatedSession({
      goal: "Guide user to WLAN",
      mode: "guide",
      maxSteps: 3,
      taskStore: store,
      config: dmCfg,
      gatewayPort: mock.gatewayPort,
      execMobile: async (act, p) => {
        mobileCalls.push({act, p});
        if (act === "observe") return sampleObs;
        return {ok: true};
      },
    });
    assert.equal(guideRun.stopReason, "guided_step_displayed");
    assert.ok(mobileCalls.some((c) => c.act === "skydive" && c.p.operation === "annotate"));
    assert.ok(!mobileCalls.some((c) => c.act === "tap"));

    mock.setGuardMode("confirm");
    const cancelRun = await runCoordinatedSession({
      goal: "Confirm purchase",
      mode: "act",
      maxSteps: 2,
      taskStore: store,
      config: dmCfg,
      execMobile: async (act, p) => {
        if (act === "observe") return sampleObs;
        if (act === "skydive" && p.operation === "confirm_inplace") return {ok: true, approved: false, status: "cancelled"};
        return {ok: true};
      },
    });
    assert.equal(cancelRun.stopReason, "cancelled_by_user");

    mock.setGuardMode("allow");
    const nackRun = await runCoordinatedSession({
      goal: "Tap WLAN",
      mode: "act",
      maxSteps: 2,
      taskStore: store,
      config: dmCfg,
      execMobile: async (act) => {
        if (act === "observe") return sampleObs;
        if (act === "tap") return {ok: false, nacked: true, code: "user_input_interruption", inputGuard: {requiresFreshPicture: true}};
        return {ok: true};
      },
    });
    assert.equal(nackRun.stopReason, "paused_user_interruption");

    const privRun = await runCoordinatedSession({
      goal: "Fill password",
      mode: "act",
      maxSteps: 2,
      taskStore: store,
      config: dmCfg,
      execMobile: async () => ({...sampleObs, privateContextDetected: true, privateContextReason: "检测到活跃密码输入框"}),
    });
    assert.equal(privRun.stopReason, "paused_private_screen");

    // 4. Shared dispatcher & MCP wiring
    const statusRes = await dispatchSkydiveAction("skydiveStatus", {includeMobile: false}, {taskStore: store, gatewayPort: mock.gatewayPort});
    assert.equal(statusRes.ok, true);
    assert.equal(statusRes.config.decisionModel.apiKey, "***");
    assert.equal(HOST_CONTROL_MCP_TOOLS.filter((t) => t.name.startsWith("galiais_skydive_")).length, 7);
    assert.equal(TOOL_ACTION_MAP.galiais_skydive_run, "skydiveRun");

    // 5. Generic Full Standard Protocol (/openai-chat/<pid>/v1/rerank) + User-Defined Custom Protocol (/custom/<slug>/<pid>)
    assert.equal(syncCustomProtocols([{
      id: "my_custom_rest",
      name: "My Custom REST",
      baseProtocol: "raw_passthrough",
      endpointPath: "/v1/custom-infer",
      modelsPath: "/v1/models",
      healthPath: "/health",
      customAuthHeader: "X-Api-Token",
      defaultHeaders: {"X-Client": "PurrCat-Test"},
      extraEndpoints: {rerank: "/v1/rerank"},
      requestTemplateJson: JSON.stringify({defaultTag: "injected"}),
      responseTextPath: "result.action",
      isDecisionProtocol: true,
    }]), 1);
    assert.ok(getCustomProtocol("custom:my_custom_rest"));
    assert.equal(extractJsonPath({result: {action: "elem_1"}}, "$.result.action"), "elem_1");

    const mockProviders = new Map([[
      "prov_c",
      {
        id: "prov_c",
        name: "Mock Provider",
        protocol: "custom:my_custom_rest",
        baseUrl: mock.upstreamUrl,
        customProtocolEndpoints: {"custom:my_custom_rest": mock.upstreamUrl},
        authMode: "bearer",
        apiKeys: ["custom_secret_key"],
        models: ["decision-model-1"],
        headers: {},
        queryParams: {},
        enabled: true,
      },
    ]]);
    const protoCtx = {
      tokenValid: () => true,
      sendError: (res, _i, status, msg) => { res.statusCode = status; res.end(JSON.stringify({error: msg})); },
      providers: mockProviders,
      orderedKeyEntries: (p) => [{key: p.apiKeys[0], meta: null}],
      buildHeaders: (_p, extra, key) => ({"Content-Type": "application/json", ...(key ? {Authorization: `Bearer ${key}`} : {}), ...extra}),
      transportOptsFor: () => ({}),
      safeFetch: (u, init) => fetch(u, init),
      readRequestText: async (r) => r._rawBody || "",
    };

    const cat = await fetchCustomProtocolCatalog(mockProviders.get("prov_c"), protoCtx);
    assert.equal(cat.models.length, 2);

    let outStatus = 0; let outBody = "";
    const fakeRes = {writeHead(s) { outStatus = s; }, end(b) { outBody = String(b || ""); }, writableEnded: false};

    // 5a. Standard OpenAI full extra endpoint (/openai-chat/<pid>/v1/rerank)
    const handledRerank = await handleCustomProtocolHttp(
      {method: "POST", on() {}, _rawBody: JSON.stringify({query: "q", documents: ["doc-top"]})},
      fakeRes,
      new URL("http://127.0.0.1/openai-chat/prov_c/v1/rerank"),
      protoCtx,
    );
    assert.equal(handledRerank, true);
    assert.equal(outStatus, 200);
    assert.equal(JSON.parse(outBody).results[0].document, "doc-top");

    // 5b. User-defined /custom/<slug>/<pid>?extract=1 with custom auth header + template merge + JSONPath extract
    outStatus = 0; outBody = "";
    const handledCustom = await handleCustomProtocolHttp(
      {method: "POST", on() {}, _rawBody: JSON.stringify({input: "hello"})},
      fakeRes,
      new URL("http://127.0.0.1/custom/my_custom_rest/prov_c?extract=1"),
      protoCtx,
    );
    assert.equal(handledCustom, true);
    assert.equal(outStatus, 200);
    const customParsed = JSON.parse(outBody);
    assert.equal(customParsed._extractedText, "elem_1");
    assert.equal(customParsed.echoTemplate, "injected");
    assert.equal(mock.requests.at(-1).headers["x-api-token"], "custom_secret_key");
    assert.equal(mock.requests.at(-1).headers["x-client"], "PurrCat-Test");
  } finally {
    mock.close();
    fs.rmSync(tmpRoot, {recursive: true, force: true});
  }

  console.log("test-skydive-engine: ALL PASSED");
}

main().catch((err) => {
  console.error("test-skydive-engine FAILED:", err);
  process.exit(1);
});
