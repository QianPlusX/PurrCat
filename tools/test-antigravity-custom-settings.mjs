import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import vm from "node:vm";
import {randomBytes} from "node:crypto";
import {spawn} from "node:child_process";
import {fileURLToPath} from "node:url";
import {agyModelOptions} from "../runtime/agent-model-options.mjs";
import {persistSessionImages, promptWithSessionImages} from "../runtime/session-images.mjs";
import {startEffortGateway} from "./test-agent-model-options.mjs";

// Run without CLI arguments for the settings contract; pass real agy binaries to
// additionally verify CLI parsing and a complete Gemini stream against localhost.
export async function testAntigravityCustomSettings(binaries = []) {
  const home = await fs.mkdtemp(path.join(os.tmpdir(), "solbraid-agy-settings-"));
  let gateway;
  try {
    // Load the production writer without starting the hub or touching user state.
    const source = await fs.readFile(new URL("../runtime/agent-hub.mjs", import.meta.url), "utf8");
    // 内置 CLI 的卸载必须走“恢复内置版本”，不得再拒绝卸载。
    const uninstallStart = source.indexOf('case "agents/uninstall":');
    const uninstallEnd = source.indexOf('case "workspace/exec":', uninstallStart);
    assert.ok(uninstallStart >= 0 && uninstallEnd > uninstallStart, "agents/uninstall case must be present");
    const uninstallBody = source.slice(uninstallStart, uninstallEnd);
    assert.ok(uninstallBody.includes("cliUpdater.restore"), "agents/uninstall must restore the bundled CLI");
    assert.ok(!uninstallBody.includes("此 CLI 不支持通过包管理器卸载"), "agents/uninstall must not refuse builtin agents");
    const start = source.indexOf("async function writeAgyCustomSettings(");
    const end = source.indexOf("\nfunction inferModelContextWindow(", start);
    assert.ok(start >= 0 && end > start, "Production settings writer must be present");
    const writeSettings = vm.runInNewContext(
      `${source.slice(start, end)}\nwriteAgyCustomSettings`,
      {fs, path, randomBytes, HOME: home},
    );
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
      assert.ok(!JSON.stringify(requests[0].body).includes("solbraid-image:"));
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
