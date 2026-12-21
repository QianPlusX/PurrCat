#!/usr/bin/env node
import assert from "node:assert/strict";
import {execFile} from "node:child_process";
import {generateKeyPairSync} from "node:crypto";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {promisify} from "node:util";
import {
  ALLOWED_SDUI_ACTIONS,
  ALLOWED_SDUI_TYPES,
  ALLOWED_UI_SLOTS,
  KNOWN_CAPABILITIES,
  PluginKernel,
  satisfiesSemverRange,
  validateSduiTree,
} from "../runtime/plugin-kernel.mjs";
import {
  BootLoopSentinel,
  PluginCircuitBreaker,
  capturePluginDataSnapshot,
  recoverInterruptedSwaps,
  restorePluginDataSnapshot,
} from "../runtime/plugin-store.mjs";
import {
  PluginSecretVault,
  isDomainAllowedByManifest,
  isWorkspaceWritePathDenied,
  safeHttpsFetch,
} from "../runtime/plugin-broker.mjs";
import {
  extractRichTranslatedPayload,
  normalizePluginRequestBody,
  streamPluginSseUpstream,
} from "../runtime/plugin-translator-bridge.mjs";
import {
  createPluginMarket,
  inspectPluginCatalog,
  publisherFingerprint,
  signPluginBundle,
  signPluginCatalog,
} from "../runtime/plugin-market.mjs";
import {manageStudioOverride} from "../runtime/studio-overrides.mjs";

const exec = promisify(execFile);
const REPO_ROOT = path.resolve(path.dirname(new URL(import.meta.url).pathname), "..");

async function withTempHome(fn) {
  const dir = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-plugin-v2-"));
  try {
    return await fn(dir);
  } finally {
    await fs.rm(dir, {recursive: true, force: true}).catch(() => {});
  }
}

async function testWave0SemverSduiAndStudioOverrides() {
  assert.equal(satisfiesSemverRange("1.0.0", "^1.0.0"), true);
  assert.equal(satisfiesSemverRange("1.5.2", ">=1.0.0 <2.0.0"), true);
  assert.equal(satisfiesSemverRange("99.1.0", "^1.0.0"), false);
  assert.equal(satisfiesSemverRange("2.0.0", ">=1.0.0 <2.0.0"), false);

  const sdui = validateSduiTree({
    title: "Wave0 Extended",
    nodes: [
      {type: "markdown", text: "**ok**"},
      {type: "image", src: "data:image/png;base64,iVBORw0KGgo="},
      {type: "compare", before: "data:image/png;base64,AA==", after: "data:image/png;base64,BB=="},
      {type: "before_after", before: "data:image/png;base64,AA==", after: "data:image/png;base64,BB=="},
    ],
  });
  assert.equal(sdui.ok, true, sdui.errors?.join("; "));

  await withTempHome(async home => {
    const studioOverridesRoot = path.join(home, ".galiais", "studio-overrides");
    const baseline = await manageStudioOverride({
      studioOverridesRoot,
      safeMode: false,
      action: "read",
      fileName: "artifact-renderer.js",
    });
    assert.equal(baseline.ok, true);
    assert.equal(baseline.overridden, false);
    assert.equal(baseline.baseline, true);
    assert.ok(baseline.content.length > 100);

    await assert.rejects(
      manageStudioOverride({
        studioOverridesRoot,
        safeMode: true,
        action: "apply",
        fileName: "artifact-renderer.js",
        content: "// blocked",
      }),
      /安全模式/,
    );
  });
  console.log("ok wave0 semver, sdui extended types and studio override safeMode");
}

async function testWave0EffectsDisposeAndPatch() {
  await withTempHome(async home => {
    const kernel = new PluginKernel({home});
    await kernel.boot();
    const initGen = kernel.snapshot().generationId;
    await kernel.installPluginBundle({
      expectedGenerationId: initGen,
      grantedCapabilities: ["host.info", "log", "lifecycle", "events.observe", "hooks.prompt", "storage.local", "commands", "ui.slot"],
      manifest: {
        id: "demo.effects",
        name: "Effects Test",
        version: "1.0.0",
        executionTier: "trusted-in-process",
        entrypoint: "index.mjs",
        capabilities: {required: ["events.observe", "hooks.prompt", "storage.local", "commands", "ui.slot"]},
      },
      files: {
        "index.mjs": `
          export const seen = [];
          export function activate(ctx) {
            ctx.events.observe("session.completed", () => seen.push("obs1"));
            ctx.events.observe("session.completed", () => seen.push("obs2"));
            ctx.hooks.onBeforePrompt(({text}) => ({text: text + " [h1]"}));
            ctx.hooks.onBeforePrompt(({text}) => ({text: text + " [h2]"}));
            ctx.ui.registerSlot({
              id: "banner-a",
              slot: "home.banner",
              label: "Banner A",
              priority: 25,
              render: () => ({title: "Banner A", nodes: [{type: "text", text: "ok"}]}),
            });
          }
        `,
        "helper.txt": "keep-me",
      },
    });
    const pluginDir = path.join(home, ".galiais", "plugins", "demo.effects");
    const beforeHook = await kernel.runBeforePromptHooks({text: "hi"});
    assert.equal(beforeHook.text, "hi [h1] [h2]");

    // Test slot & hook testPlugin kinds
    const slotRes = await kernel.testPlugin({pluginId: "demo.effects", kind: "slot", target: "banner-a"});
    assert.equal(slotRes.ok, true);
    assert.equal(slotRes.result?.title, "Banner A");

    const hookRes = await kernel.testPlugin({pluginId: "demo.effects", kind: "hook", target: "beforePrompt", params: {text: "ping"}});
    assert.equal(hookRes.ok, true);
    assert.equal(hookRes.result?.text, "ping [h1] [h2]");

    // Single-file incremental patch preserves sibling helper.txt
    const gen = kernel.snapshot().generationId;
    const patched = await kernel.patchPluginFile({
      pluginId: "demo.effects",
      filePath: "index.mjs",
      content: `
        export function activate(ctx) {
          ctx.commands.register("ping", {description: "ping", handler: () => ({ok: true, message: "pong"})});
        }
      `,
      expectedGenerationId: gen,
    });
    assert.equal(patched.ok, true);
    assert.equal(await fs.readFile(path.join(pluginDir, "helper.txt"), "utf8"), "keep-me");
    // Prior two beforePrompt hooks must be 100% disposed on reload (zero leak!)
    const afterReload = await kernel.runBeforePromptHooks({text: "clean"});
    assert.equal(afterReload.text, "clean");

    await kernel.dispose();
  });
  console.log("ok wave0 multi-effect cleanup, slot/hook test and incremental patch");
}

async function testWave1StoreResilience() {
  await withTempHome(async home => {
    const pluginsDir = path.join(home, "plugins");
    await fs.mkdir(pluginsDir, {recursive: true});
    // Simulate interrupted swap: .demo.x.bak-123 exists while formal dir demo.x disappeared, plus orphan .stage
    await fs.mkdir(path.join(pluginsDir, ".demo.x.bak-1700000000000"), {recursive: true});
    await fs.writeFile(path.join(pluginsDir, ".demo.x.bak-1700000000000", "ok.txt"), "restored");
    await fs.mkdir(path.join(pluginsDir, ".demo.y.stage-abc"), {recursive: true});
    const report = await recoverInterruptedSwaps(pluginsDir);
    assert.ok(report.restored.includes("demo.x"));
    assert.equal(await fs.readFile(path.join(pluginsDir, "demo.x", "ok.txt"), "utf8"), "restored");
    await assert.rejects(fs.stat(path.join(pluginsDir, ".demo.y.stage-abc")));

    // BootLoopSentinel trips safeMode after 2 crashes
    const sentinel = new BootLoopSentinel(path.join(home, "boot-sentinel.json"), {threshold: 2, windowMs: 60_000});
    assert.equal((await sentinel.beginBoot()).tripSafeMode, false);
    // Simulate crash (no finishBoot called)
    assert.equal((await sentinel.beginBoot()).tripSafeMode, false);
    // 3rd boot after 2 unfinished crashes trips safeMode
    assert.equal((await sentinel.beginBoot()).tripSafeMode, true);
    await sentinel.finishBoot();
    assert.equal((await sentinel.beginBoot()).tripSafeMode, false);

    // CircuitBreaker
    const breaker = new PluginCircuitBreaker({maxFailures: 2, cooldownMs: 5_000});
    assert.equal(breaker.isOpen("p1"), false);
    breaker.recordFailure("p1");
    assert.equal(breaker.isOpen("p1"), false);
    breaker.recordFailure("p1");
    assert.equal(breaker.isOpen("p1"), true);
    breaker.reset("p1");
    assert.equal(breaker.isOpen("p1"), false);

    // Plugin data snapshot & restore
    const dataDir = path.join(home, "plugin-data");
    const cfgDir = path.join(home, "plugin-config");
    await fs.mkdir(dataDir, {recursive: true});
    await fs.mkdir(cfgDir, {recursive: true});
    await fs.writeFile(path.join(dataDir, "demo.x.json"), JSON.stringify({count: 42}));
    const snap = await capturePluginDataSnapshot("demo.x", {dataRoot: dataDir, configRoot: cfgDir});
    await fs.writeFile(path.join(dataDir, "demo.x.json"), JSON.stringify({count: 999}));
    await restorePluginDataSnapshot(snap);
    assert.equal(JSON.parse(await fs.readFile(path.join(dataDir, "demo.x.json"), "utf8")).count, 42);
  });
  console.log("ok wave1 swap recovery, boot-loop sentinel, circuit breaker and data snapshots");
}

async function testWave2BrokerAndStreamingTranslator() {
  // Domain allowlist + workspace denylist
  assert.equal(isDomainAllowedByManifest("api.github.com", ["api.github.com"]), true);
  assert.equal(isDomainAllowedByManifest("sub.example.com", ["*.example.com"]), true);
  assert.equal(isDomainAllowedByManifest("evil.com", ["api.github.com"]), false);
  assert.equal(isWorkspaceWritePathDenied(".git/hooks/pre-commit"), true);
  assert.equal(isWorkspaceWritePathDenied("proj/.env.local"), true);
  assert.equal(isWorkspaceWritePathDenied("PurrCat/runtime/agent-hub.mjs"), true);
  assert.equal(isWorkspaceWritePathDenied("src/index.ts"), false);

  // safeHttpsFetch: allowlisted public HTTPS allowed; non-allowlisted / HTTP / private IP blocked; cross-host redirect strips Auth
  const capturedHeaders = [];
  const mockFetch = async (url, init) => {
    capturedHeaders.push({url, headers: {...(init?.headers || {})}});
    if (url.startsWith("https://api.github.com/redir")) {
      return new Response("", {status: 302, headers: {location: "https://cdn.github.com/final"}});
    }
    return new Response(JSON.stringify({ok: true}), {status: 200, headers: {"content-type": "application/json"}});
  };
  const publicLookup = async () => [{address: "140.82.121.6", family: 4}];
  const privateLookup = async () => [{address: "127.0.0.1", family: 4}];

  const okRes = await safeHttpsFetch("https://api.github.com/redir", {
    headers: {Authorization: "Bearer top-secret"},
    allowedDomains: ["api.github.com", "cdn.github.com"],
    fetchImpl: mockFetch,
    lookupImpl: publicLookup,
  });
  assert.equal(okRes.status, 200);
  assert.equal(capturedHeaders[0].headers.Authorization, "Bearer top-secret");
  assert.equal(capturedHeaders[1].headers.Authorization, undefined, "cross-host redirect must strip Authorization");

  await assert.rejects(
    safeHttpsFetch("http://api.github.com/x", {allowedDomains: ["api.github.com"], fetchImpl: mockFetch, lookupImpl: publicLookup}),
    /https/,
  );
  await assert.rejects(
    safeHttpsFetch("https://evil.example.com/x", {allowedDomains: ["api.github.com"], fetchImpl: mockFetch, lookupImpl: publicLookup}),
    /白名单/,
  );
  await assert.rejects(
    safeHttpsFetch("https://api.github.com/ssrf", {allowedDomains: ["api.github.com"], fetchImpl: mockFetch, lookupImpl: privateLookup}),
    /SSRF|非公网/,
  );
  // TUN Fake-IP (198.18.0.0/15) for a real public domain is allowed, while raw Fake-IP literals and mixed private answers stay blocked
  const fakeIpLookup = async () => [{address: "198.18.106.73", family: 4}];
  const mixedFakePrivateLookup = async () => [{address: "198.18.106.73", family: 4}, {address: "10.0.0.1", family: 4}];
  const fakeOk = await safeHttpsFetch("https://sub.trycloudflare.com/metrics", {
    allowedDomains: ["*.trycloudflare.com"],
    fetchImpl: mockFetch,
    lookupImpl: fakeIpLookup,
  });
  assert.equal(fakeOk.status, 200, "TUN Fake-IP DNS answer for public domain must pass");
  await assert.rejects(
    safeHttpsFetch("https://198.18.106.73/metrics", {fetchImpl: mockFetch, lookupImpl: fakeIpLookup}),
    /非公网/,
    "raw Fake-IP literal must remain blocked",
  );
  await assert.rejects(
    safeHttpsFetch("https://sub.trycloudflare.com/metrics", {
      allowedDomains: ["*.trycloudflare.com"],
      fetchImpl: mockFetch,
      lookupImpl: mixedFakePrivateLookup,
    }),
    /SSRF|非公网/,
    "mixed Fake-IP + private IP answer must remain blocked",
  );

  // Secret Vault
  await withTempHome(async home => {
    const vault = new PluginSecretVault(home);
    await vault.set("demo.s", "api_key", "sk-test-123");
    assert.equal(await vault.has("demo.s", "api_key"), true);
    assert.equal(await vault.get("demo.s", "api_key"), "sk-test-123");
    assert.deepEqual(await vault.listKeys("demo.s"), ["api_key"]);
    await vault.delete("demo.s", "api_key");
    assert.equal(await vault.get("demo.s", "api_key"), null);
  });

  // Translator Bridge: body preservation + rich extraction + SSE streaming
  const origBody = {model: "gpt-4o", messages: [{role: "user", content: "hi"}]};
  assert.deepEqual(normalizePluginRequestBody({headers: {"x-tag": "1"}}, origBody), origBody);
  assert.deepEqual(normalizePluginRequestBody({body: {custom: true}}, origBody), {custom: true});

  const rich = extractRichTranslatedPayload({
    choices: [{delta: {content: "hello", reasoning_content: "think"}, finish_reason: "stop"}],
    usage: {prompt_tokens: 100, completion_tokens: 20, prompt_tokens_details: {cached_tokens: 60}},
  });
  assert.equal(rich.text, "hello");
  assert.equal(rich.thinking, "think");
  assert.equal(rich.usage.cacheReadTokens, 60);

  const sseText = [
    `data: ${JSON.stringify({choices: [{delta: {reasoning_content: "step1 "}}]})} \n\n`,
    `data: ${JSON.stringify({choices: [{delta: {content: "answer"}}], usage: {prompt_tokens: 50, completion_tokens: 10, prompt_tokens_details: {cached_tokens: 30}}})}\n\n`,
    `data: [DONE]\n\n`,
  ].join("");
  const fakeUpstream = new Response(sseText, {status: 200, headers: {"content-type": "text/event-stream"}});
  const chunks = [];
  const streamRes = await streamPluginSseUpstream({
    upstream: fakeUpstream,
    translatorId: "demo",
    route: "chat",
    model: "m1",
    signal: null,
    callBridge: async (_op, params) => params.chunk,
    onDelta: ev => chunks.push(ev),
  });
  assert.equal(chunks.length, 2);
  assert.equal(chunks[0].thinking, "step1 ");
  assert.equal(chunks[1].text, "answer");
  assert.equal(streamRes.usage.cacheReadTokens, 30);
  console.log("ok wave2 broker SSRF/secrets/denylist and streaming translator bridge");
}

async function testWave4SchemasMarketV2AndOfficialPlugins() {
  // 1. Single-source-of-truth schema drift check
  const manifestSchema = JSON.parse(await fs.readFile(path.join(REPO_ROOT, "sdk/plugin-sdk/schema/manifest.schema.json"), "utf8"));
  const sduiSchema = JSON.parse(await fs.readFile(path.join(REPO_ROOT, "sdk/plugin-sdk/schema/sdui.schema.json"), "utf8"));
  assert.deepEqual([...manifestSchema.$defs.capability.enum].sort(), [...KNOWN_CAPABILITIES].sort());
  assert.deepEqual([...manifestSchema.$defs.uiSlot.enum].sort(), [...ALLOWED_UI_SLOTS].sort());
  assert.deepEqual([...sduiSchema.$defs.nodeType.enum].sort(), [...ALLOWED_SDUI_TYPES].sort());
  assert.deepEqual([...sduiSchema.$defs.actionType.enum].sort(), [...ALLOWED_SDUI_ACTIONS].sort());

  // 2. Market v2: expiresAt, revoked kill-switch, nextPublicKey rollover, syncAfterRollback, and CLI pack
  await withTempHome(async home => {
    const key1 = generateKeyPairSync("ed25519").privateKey;
    const key2 = generateKeyPairSync("ed25519").privateKey;
    const keyFile = path.join(home, "pub1.pem");
    await fs.writeFile(keyFile, key1.export({type: "pkcs8", format: "pem"}), {mode: 0o600});

    // Pack & sign all 3 official plugins via tools/plugin-publish.mjs pack
    const officialNames = ["github-pulse", "code-reviewer-bot", "openai-compat-stream"];
    const signedBundles = {};
    for (const name of officialNames) {
      const outFile = path.join(home, `${name}.signed.json`);
      const {stdout} = await exec(process.execPath, [
        path.join(REPO_ROOT, "tools/plugin-publish.mjs"),
        "pack",
        path.join(REPO_ROOT, "plugins/official", name),
        outFile,
        "--sign",
        keyFile,
      ]);
      const info = JSON.parse(stdout);
      assert.ok(info.fingerprint);
      signedBundles[name] = JSON.parse(await fs.readFile(outFile, "utf8"));
    }

    // Expired catalog rejected
    const expiredCat = signPluginCatalog(key1, {
      id: "official.src",
      name: "Official",
      sequence: 1,
      packages: [signedBundles["github-pulse"]],
      expiresAt: new Date(Date.now() - 60_000).toISOString(),
    });
    assert.throws(() => inspectPluginCatalog(expiredCat), /已过期/);

    // Valid v2 catalog with future expiresAt + nextPublicKey announcement
    const cat1 = signPluginCatalog(key1, {
      id: "official.src",
      name: "Official",
      sequence: 1,
      packages: Object.values(signedBundles),
      expiresAt: new Date(Date.now() + 86_400_000).toISOString(),
      nextPublicKey: key2,
    });
    const events = [];
    const kernel = new PluginKernel({
      home,
      onNotify: (method, params) => events.push({method, params}),
      onInvokeLlm: async req => ({
        ok: true,
        text: `LLM_REVIEW:${req.messages?.[req.messages.length - 1]?.content || ""}`,
        model: "mock-llm",
      }),
    });
    await kernel.boot();
    const market = createPluginMarket({home, kernel});
    const info1 = await market.inspect({catalog: cat1});
    assert.equal(info1.nextFingerprint, publisherFingerprint(key2));
    await market.subscribe({...info1, catalog: cat1});

    // Install all 3 official plugins in strict process-isolated mode and smoke-test them!

    for (const pluginId of ["official.github-pulse", "official.code-reviewer-bot", "official.openai-compat-stream"]) {
      const review = await market.preview({sourceId: "official.src", pluginId});
      const grants = [...review.manifest.capabilities.required, ...review.manifest.capabilities.optional];
      await market.install({
        sourceId: "official.src",
        pluginId,
        expectedGenerationId: review.expectedGenerationId,
        reviewToken: review.reviewToken,
        grantedCapabilities: grants,
      });
    }

    const snap = kernel.snapshot();
    for (const pid of ["official.github-pulse", "official.code-reviewer-bot", "official.openai-compat-stream"]) {
      const p = snap.plugins.find(x => x.id === pid);
      assert.equal(p?.status, "active", `${pid} should be active, got ${p?.status}: ${p?.error}`);
      assert.equal(p?.executionTier, "process-isolated");
    }

    // Smoke-test official.github-pulse secrets + surface + slot priority
    const secretSet = await kernel.invokeOwnedRpc({
      pluginId: "official.github-pulse",
      method: "setToken",
      params: {token: "ghp_secret_value_123"},
      expectedGenerationId: snap.generationId,
    });
    assert.equal(secretSet.configured, true);
    assert.equal(JSON.stringify(kernel.snapshot()).includes("ghp_secret_value_123"), false, "secret must never leak in snapshot");
    const ghSurface = await kernel.renderSurface({
      pluginId: "official.github-pulse",
      surfaceId: "dashboard",
      expectedGenerationId: snap.generationId,
    });
    assert.ok(ghSurface.title.includes("GitHub Pulse"));

    // Smoke-test official.code-reviewer-bot via process-isolated llm.invoke!
    const thoughts = [];
    const reviewRes = await kernel.invokePluginDriver({
      driverId: "official-code-reviewer",
      prompt: "function f() { eval(x); }",
      onEvent: ev => { if (ev?.kind === "thought") thoughts.push(ev.text); },
    });
    assert.ok(reviewRes.text.includes("LLM_REVIEW:function f() { eval(x); }"));
    assert.ok(thoughts.length >= 1);

    // Smoke-test official.openai-compat-stream toUpstream + translateProviderChunk
    const reqOut = await kernel.translateProviderRequest({
      translatorId: "official-openai-stream",
      request: {body: {model: "gpt-4o", messages: [{role: "user", content: "hi"}]}},
      context: {},
    });
    assert.equal(reqOut.headers["x-purrcat-client"], "purrcat-v2");
    assert.equal(reqOut.body.model, "gpt-4o");
    const chunkOut = await kernel.translateProviderChunk({
      translatorId: "official-openai-stream",
      chunk: {choices: [{delta: {content: "ok", reasoning_content: "r1"}}], usage: {prompt_tokens: 10, completion_tokens: 5, prompt_tokens_details: {cached_tokens: 4}}},
      context: {},
    });
    assert.equal(chunkOut.text, "ok");
    assert.equal(chunkOut.thinking, "r1");
    assert.equal(chunkOut.usage.cache_read_input_tokens, 4);

    // Key rollover (sequence 2 signed by key2!) + publish 1.0.1 while revoking 1.0.0 kill-switch!
    const pkg2 = signPluginBundle(key2, {
      manifest: {...signedBundles["github-pulse"].manifest, version: "1.0.1"},
      files: signedBundles["github-pulse"].files,
    });
    const cat2 = signPluginCatalog(key2, {
      id: "official.src",
      name: "Official",
      sequence: 2,
      packages: [pkg2],
      expiresAt: new Date(Date.now() + 86_400_000).toISOString(),
      revoked: [{id: "official.github-pulse", version: "1.0.0", reason: "security-test"}],
    });
    const refreshed = await market.refresh({sourceId: "official.src", catalog: cat2});
    assert.equal(refreshed.sources[0].fingerprint, publisherFingerprint(key2));
    // Revoked 1.0.0 plugin must be auto-disabled on refresh!
    const afterRevoke = kernel.snapshot().plugins.find(p => p.id === "official.github-pulse");
    assert.equal(afterRevoke?.enabled, false, "revoked plugin should be auto-disabled");
    // Revoking 1.0.1 too blocks preview/install
    const cat3 = signPluginCatalog(key2, {
      id: "official.src",
      name: "Official",
      sequence: 3,
      packages: [pkg2],
      expiresAt: new Date(Date.now() + 86_400_000).toISOString(),
      revoked: [{id: "official.github-pulse", version: "1.0.1", reason: "blocked-preview"}],
    });
    await market.refresh({sourceId: "official.src", catalog: cat3});
    await assert.rejects(
      market.preview({sourceId: "official.src", pluginId: "official.github-pulse"}),
      /撤回/,
    );

    // syncAfterRollback disables autoUpdate if disk diverges
    await market.syncAfterRollback({pluginId: "official.code-reviewer-bot"});
    await kernel.dispose();
  });
  console.log("ok wave4 schema parity, market v2 governance, CLI pack and 3 official process-isolated plugins");
}

await testWave0SemverSduiAndStudioOverrides();
await testWave0EffectsDisposeAndPatch();
await testWave1StoreResilience();
await testWave2BrokerAndStreamingTranslator();
await testWave4SchemasMarketV2AndOfficialPlugins();
console.log("PLUGIN_V2_ARCHITECTURE_TESTS_PASSED");
