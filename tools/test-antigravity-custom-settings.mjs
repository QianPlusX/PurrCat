import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {spawn} from "node:child_process";
import {fileURLToPath} from "node:url";
import {agyModelOptions} from "../runtime/agent-model-options.mjs";
import {
  writeAgyCustomSettings,
  extractAgyTurnUsage,
  computeAgyStepDelta,
  enrichAgyUsageUpdate,
  resolveAcpWireMode,
  resolveAgyConcreteModel,
  groupAgyModelsList,
  inferModelContextWindow,
} from "../runtime/agy-stream-driver.mjs";
import {estimateCostUsd} from "../runtime/usage-ledger.mjs";
import {hookEventSupportedByEngine} from "../runtime/extension-sync.mjs";
import {buildPerStepUsageRecords} from "../runtime/acp-driver.mjs";
import {persistSessionImages, promptWithSessionImages} from "../runtime/session-images.mjs";
import {startEffortGateway} from "./test-agent-model-options.mjs";

// Run without CLI arguments for the settings contract; pass real agy binaries to
// additionally verify CLI parsing and a complete Gemini stream against localhost.
export async function testAntigravityCustomSettings(binaries = []) {
  const home = await fs.mkdtemp(path.join(os.tmpdir(), "galiais-agy-settings-"));
  let gateway;
  try {
    const writeSettings = (provider, modelName, sid = "default") =>
      writeAgyCustomSettings(provider, modelName, sid, home);
    const userSettings = path.join(home, ".gemini", "antigravity-cli", "settings.json");
    await fs.mkdir(path.dirname(userSettings), {recursive: true});
    const original = '{"model":"personal-default"}\n';
    await fs.writeFile(userSettings, original);
    assert.equal(await writeSettings(null, "official-model"), null);

    const model = "gpt-6.1-sol";
    const provider = {id: "test-provider", model: "provider/model-high"};
    const [settingsPath, otherPath] = await Promise.all([
      writeSettings(provider, ` ${model} `, "first-session"),
      writeSettings(provider, null, "second-session"),
    ]);
    assert.notEqual(settingsPath, otherPath, "Concurrent sessions need isolated settings");
    const settings = JSON.parse(await fs.readFile(settingsPath, "utf8"));
    assert.equal(settings.model, model);
    assert.equal(settings.modelProvider, "gemini");
    // agy 1.5.15 and 1.5.19 require a string-keyed map, and resolve --model by its key.
    assert.equal(Array.isArray(settings.customModelsConfig.customModels), false);
    assert.deepEqual(Object.keys(settings.customModelsConfig.customModels), [model]);
    assert.deepEqual(settings.customModelsConfig.customModels[model], {apiProvider: "gemini", modelName: model});
    const fallback = JSON.parse(await fs.readFile(otherPath, "utf8"));
    assert.equal(fallback.model, provider.model);
    assert.equal(fallback.customModelsConfig.customModels[provider.model].modelName, provider.model);
    // The next prompt must replace a stale settings file, including files created by the old bug.
    await fs.writeFile(otherPath, JSON.stringify({customModelsConfig: {customModels: []}}));
    await writeSettings(provider, "vendor/new-model-high", "second-session");
    const updated = JSON.parse(await fs.readFile(otherPath, "utf8"));
    assert.deepEqual(Object.keys(updated.customModelsConfig.customModels), ["vendor/new-model-high"]);
    assert.equal(await fs.readFile(userSettings, "utf8"), original);
    if (process.platform !== "win32") assert.equal((await fs.stat(settingsPath)).mode & 0o777, 0o600);

    // Antigravity 1.6.0: _meta.antigravity.turnUsage exclusive input normalization, per-step deltas, mode fallback, models & hook allowlists
    const rawUpd = {
      sessionUpdate: "usage_update",
      used: 26_100,
      size: 1_048_576,
      _meta: {antigravity: {turnUsage: {inputTokens: 15_000, outputTokens: 600, cachedReadTokens: 10_000, cachedWriteTokens: 500, thoughtTokens: 250, totalTokens: 26_100}}},
    };
    const extracted = extractAgyTurnUsage(rawUpd);
    assert.deepEqual(extracted, {inputTokens: 15_000, outputTokens: 600, cachedReadTokens: 10_000, cachedWriteTokens: 500, thoughtTokens: 250, totalTokens: 26_100});
    const enriched = enrichAgyUsageUpdate(rawUpd);
    assert.equal(enriched.inputTokens, 25_500);
    assert.equal(enriched.cachedReadTokens, 10_000);
    assert.equal(enriched.cachedWriteTokens, 500);
    assert.equal(enriched.thoughtTokens, 250);
    const step1Delta = computeAgyStepDelta(extracted, null);
    assert.deepEqual(step1Delta, {in: 25_500, out: 600, cacheRead: 10_000, cacheWrite: 500, reasoning: 250});
    const step2Cum = {inputTokens: 17_000, outputTokens: 1_000, cachedReadTokens: 35_000, cachedWriteTokens: 500, thoughtTokens: 400, totalTokens: 53_500};
    const step2Delta = computeAgyStepDelta(step2Cum, extracted);
    assert.deepEqual(step2Delta, {in: 27_000, out: 400, cacheRead: 25_000, cacheWrite: 0, reasoning: 150});
    const perStep = buildPerStepUsageRecords({
      steps: [
        {used: 26_100, apiMs: 800, exactStepUsage: step1Delta},
        {used: 27_400, apiMs: 600, exactStepUsage: step2Delta},
      ],
    });
    assert.equal(perStep.length, 2);
    assert.equal(perStep[0].in, 25_500);
    assert.equal(perStep[0].cacheWrite, 500);
    assert.equal(perStep[1].in, 27_000);
    assert.equal(perStep[1].cacheRead, 25_000);
    assert.equal(perStep[1].exact, true);
    assert.equal(resolveAcpWireMode("antigravity", "auto", [{id: "default"}, {id: "accept-edits"}, {id: "plan"}]), "accept-edits");
    assert.equal(resolveAcpWireMode("antigravity", "auto", [], null, true), "accept-edits");
    assert.equal(resolveAcpWireMode("antigravity", "auto", [{id: "default"}, {id: "accept-edits"}, {id: "auto"}, {id: "plan"}]), "auto");
    assert.equal(resolveAcpWireMode("opencode2", "auto", [{id: "default"}, {id: "accept-edits"}]), "auto");
    assert.equal(resolveAgyConcreteModel("gemini-4-neon", null, [{modelId: "gemini-4-neon"}, {modelId: "gemini-4-neon-high"}]), "gemini-4-neon-high");
    assert.equal(hookEventSupportedByEngine("claude", "PreSkillShellCommand"), true);
    assert.equal(hookEventSupportedByEngine("codex", "PreSkillShellCommand"), false);
    assert.equal(hookEventSupportedByEngine("antigravity", "PreSkillShellCommand"), false);
    assert.equal(hookEventSupportedByEngine("claude", "PreInvocation"), false);
    assert.equal(hookEventSupportedByEngine("antigravity", "PreInvocation"), true);
    assert.equal(hookEventSupportedByEngine("codex", "Interrupt"), true);
    assert.equal(hookEventSupportedByEngine("antigravity", "Interrupt"), false);
    const grouped = groupAgyModelsList([
      {modelId: "gemini-helium-low", name: "Gemini Helium (Low)"},
      {modelId: "gemini-helium-high", name: "Gemini Helium (High)"},
      {modelId: "gemini-helium-xhigh", name: "Gemini Helium (XHigh)"},
      {modelId: "claude-opus-5-5-medium", name: "Claude Opus 5.5 (Medium)"},
      {modelId: "claude-opus-5-5-high", name: "Claude Opus 5.5 (High)"},
    ]);
    const helium = grouped.find(m => m.id === "gemini-helium");
    assert.equal(helium?.name, "Gemini Helium");
    assert.deepEqual(helium?.efforts, ["low", "high", "xhigh"]);
    const opus55 = grouped.find(m => m.id === "claude-opus-5-5");
    assert.equal(opus55?.name, "Claude Opus 5.5");
    assert.deepEqual(opus55?.efforts, ["medium", "high"]);
    assert.equal(inferModelContextWindow("gemini-helium-high"), 1_048_576);
    assert.equal(inferModelContextWindow("gpt-reserve"), 272_000);
    assert.equal(estimateCostUsd("gemini-helium-high", {in: 1_000_000, out: 0}, 1.0, "payg"), 1.25);
    assert.equal(estimateCostUsd("gpt-reserve", {in: 1_000_000, out: 0}, 1.0, "payg"), 2.5);

    if (!binaries.length) return;
    gateway = await startEffortGateway(home);
    const {requests, baseUrl, token} = gateway;
    const imageBase64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/l9sAAAAASUVORK5CYII=";
    const images = await persistSessionImages(path.join(home, ".galiais", "agent-sessions"), [{mimeType: "image/png", base64: imageBase64}]);
    for (const binary of binaries) {
      requests.length = 0;
      const {code, stdout, stderr} = await new Promise((resolve, reject) => {
        const options = agyModelOptions({
          GEMINI_API_KEY: token, GOOGLE_GEMINI_BASE_URL: baseUrl, GEMINI_API_BASE_URL: baseUrl,
          AGY_LLM_GATEWAY_URL: baseUrl, AGY_LLM_GATEWAY_API_KEY: token, AGY_LLM_GATEWAY_MODELS: model,
        }, "xhigh", true);
        const child = spawn(binary, ["--settings", settingsPath, "--model", model, ...options.args,
          "--output-format", "stream-json", "--print-timeout", "10s", "-p", promptWithSessionImages("Reply OK", images)], {
          cwd: home,
          // No inherited API keys, OAuth, MCP config, or access to a paid provider.
          env: {
            PATH: process.env.PATH, HOME: home, USERPROFILE: home, TMPDIR: home,
            ...options.env,
            HTTP_PROXY: "http://127.0.0.1:1", HTTPS_PROXY: "http://127.0.0.1:1", ALL_PROXY: "http://127.0.0.1:1",
            NO_PROXY: "127.0.0.1,localhost",
          },
          stdio: ["ignore", "pipe", "pipe"],
        });
        let stdout = "", stderr = "";
        const timer = setTimeout(() => child.kill("SIGKILL"), 15_000);
        child.stdout.on("data", d => { stdout += d; });
        child.stderr.on("data", d => { stderr += d; });
        child.once("error", err => { clearTimeout(timer); reject(err); });
        child.once("close", code => { clearTimeout(timer); resolve({code, stdout, stderr}); });
      });
      assert.equal(code, 0, `${binary}: ${stderr}`);
      const events = stdout.trim().split("\n").map(line => JSON.parse(line));
      assert.equal(events.find(e => e.event === "init")?.init?.model, model);
      const result = events.find(e => e.event === "result")?.result;
      assert.equal(result?.status, "SUCCESS");
      assert.equal(result?.response?.trim(), "LOCAL_GATEWAY_OK");
      assert.equal(requests.length, 1);
      assert.equal(requests[0].url, "/v1/chat/completions");
      assert.equal(requests[0].body.model, model);
      assert.equal(requests[0].body.reasoning_effort, "xhigh");
      assert.ok(requests[0].body.messages.length > 0);
      const imageParts = requests[0].body.messages.flatMap(m => Array.isArray(m.content) ? m.content : []).filter(p => p.type === "image_url");
      assert.equal(imageParts.length, 1, "Real CLI input must reach the provider as image content");
      assert.equal(imageParts[0].image_url.url, "data:image/png;base64," + imageBase64);
      assert.ok(!JSON.stringify(requests[0].body).includes("galiais-image:"));
    }
  } finally {
    if (gateway) await gateway.close();
    await fs.rm(home, {recursive: true, force: true, maxRetries: 10, retryDelay: 100});
  }
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  await testAntigravityCustomSettings(process.argv.slice(2));
  console.log(`ANTIGRAVITY_CUSTOM_SETTINGS_PASSED (${process.argv.length - 2} real CLIs)`);
}
