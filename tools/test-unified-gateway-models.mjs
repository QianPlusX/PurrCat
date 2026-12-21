import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {
  unifiedGatewayModelSpecs,
  openCodeLegacyModelEntry,
  openCodeNativeModelEntry,
  piModelEntry,
  ompModelLines,
  mergeOmpGatewayProvider,
} from "../runtime/unified-gateway-models.mjs";
import {preparePiGatewayAgentDir} from "../runtime/pi-rpc-driver.mjs";
import * as profileMgr from "../runtime/profile-manager.mjs";
import {SUPPORTED_POOL_AGENTS, inspectLiveAgentCredential, clearLiveAgentCredential, restoreAgentCredentialBundle} from "../runtime/account-pool.mjs";
import {searchAllEnginesHistory, buildShortSessionLink, normalizeSessionEngine} from "../runtime/history-search.mjs";
import {resolveControlBaseEngine, readLaunchControlSync} from "../runtime/agent-control.mjs";

const syncOmp = text => mergeOmpGatewayProvider(text, "galiais-test", indent => [
  indent + "galiais-test:", indent + "  baseUrl: https://example.test",
]);
for (const quote of ["", "'", '"']) {
  const original = `${quote}providers${quote}:\n  other:\n    galiais-test: keep\n  ${quote}galiais-test${quote}: # gateway\n    baseUrl: old\n  # preserve\n  last:\n    name: test\nmodels: []\n`;
  const updated = syncOmp(original);
  assert.equal(syncOmp(updated), updated);
  assert.equal(updated.match(/^  galiais-test:/gm).length, 1);
  assert.match(updated, /    galiais-test: keep/);
  assert.ok(updated.includes("# gateway") && !updated.includes("baseUrl: old"));
  assert.ok(updated.endsWith("  # preserve\n  last:\n    name: test\nmodels: []\n"));
}
for (const input of ["", "providers:\n    other: {}\n", "models: []\n"]) assert.equal(syncOmp(syncOmp(input)), syncOmp(input));
for (const input of ["'providers': {}", "providers:\n  'galiais-test': {}", "providers:\n'providers':",
  'providers:\n  "galiais-test":\n  galiais-test:', "providers:\n  other:\n  'other':"]) assert.throws(() => syncOmp(input));

const provider = {
  id: "relay",
  name: "Relay",
  models: ["deepseek-v4", "gemini-3-pro"],
  modelMap: {"deepseek-v4": "deepseek-v4-upstream"},
  modelCapabilities: {
    "deepseek-v4-upstream": {
      contextWindow: 128000,
      maxOutputTokens: 16000,
      inputTypes: ["text", "image"],
      supportsReasoning: true,
    },
    "gemini-3-pro": {contextWindow: 1048576, inputTypes: ["text", "image", "audio"]},
  },
  modelEfforts: {"deepseek-v4": ["low", "high", "max"], "gemini-3-pro": ["minimal", "high"]},
};

const specs = unifiedGatewayModelSpecs(provider);
assert.deepEqual(specs.map(spec => spec.id), ["deepseek-v4", "gemini-3-pro"]);
assert.equal(specs[0].contextWindow, 128000);
assert.equal(specs[0].maxOutputTokens, 16000);
assert.deepEqual(specs[0].inputTypes, ["text", "image"]);
assert.equal(specs[0].supportsReasoning, true);
assert.deepEqual(specs[0].efforts, ["low", "high", "max"]);

const legacy = openCodeLegacyModelEntry(specs[0]);
assert.deepEqual(legacy, {
  name: "deepseek-v4",
  limit: {context: 128000, output: 16000},
  modalities: {input: ["text", "image"], output: ["text"]},
  reasoning: true,
  variants: {
    low: {reasoningEffort: "low"},
    high: {reasoningEffort: "high"},
    max: {reasoningEffort: "max"},
  },
});
const native = openCodeNativeModelEntry(specs[0]);
assert.deepEqual(native, {
  name: "deepseek-v4",
  capabilities: {tools: true, input: ["text", "image"], output: ["text"]},
  limit: {context: 128000, output: 16000},
  variants: [
    {id: "low", settings: {reasoningEffort: "low"}},
    {id: "high", settings: {reasoningEffort: "high"}},
    {id: "max", settings: {reasoningEffort: "max"}},
  ],
});

const pi = piModelEntry(specs[0]);
assert.deepEqual(pi, {
  id: "deepseek-v4",
  name: "deepseek-v4",
  reasoning: true,
  contextWindow: 128000,
  maxTokens: 16000,
  input: ["text", "image"],
  thinkingLevelMap: {minimal: null, low: "low", medium: null, high: "high", xhigh: null, max: "max"},
});

const omp = ompModelLines(specs[0], "    ");
assert.deepEqual(omp, [
  "    - id: 'deepseek-v4'",
  "      name: 'deepseek-v4'",
  "      contextWindow: 128000",
  "      maxTokens: 16000",
  "      reasoning: true",
  "      thinking:",
  "        mode: 'effort'",
  "        efforts: [low, high, max]",
  "      input: [text, image]",
]);

// Unknown capabilities still produce stable entries and an explicit empty
// variant list, so OpenCode 2 does not invent low/medium/high.
assert.deepEqual(unifiedGatewayModelSpecs({id: "p", models: ["plain-model"]}), [{
  id: "plain-model",
  name: "plain-model",
  contextWindow: null,
  maxOutputTokens: null,
  inputTypes: [],
  supportsReasoning: false,
  efforts: [],
}]);
assert.deepEqual(openCodeLegacyModelEntry({name: "plain-model", efforts: []}), {name: "plain-model", variants: {}});
assert.deepEqual(openCodeNativeModelEntry({name: "plain-model", efforts: []}), {name: "plain-model", variants: []});

// Sentinels and junk never become agent config.
const filtered = unifiedGatewayModelSpecs({
  id: "p",
  models: ["m"],
  modelEfforts: {m: ["default", "HIGH", "bad/value", "max", "high"]},
});
assert.deepEqual(filtered[0].efforts, ["high", "max"]);

assert.throws(() => unifiedGatewayModelSpecs({id: "p", models: []}), /没有可用模型/);

// Verify Pi gateway overlay carries provider capabilities while keeping $GALIAIS_GATEWAY_TOKEN (never plaintext token on disk).
const tmpBase = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-pi-overlay-"));
try {
  const overlayDir = path.join(tmpBase, "overlay");
  await preparePiGatewayAgentDir({
    baseAgentDir: path.join(tmpBase, "base"),
    overlayDir,
    providerInfo: provider,
    gatewayConfig: {port: 18080, token: "gw-secret-do-not-write"},
    sessionId: "s1",
    modelId: "deepseek-v4",
  });
  const modelsText = await fs.readFile(path.join(overlayDir, "models.json"), "utf8");
  assert(!modelsText.includes("gw-secret-do-not-write"), "Pi overlay must never write plaintext gateway token to disk");
  const modelsJson = JSON.parse(modelsText);
  assert.equal(modelsJson.providers.galiais.apiKey, "$GALIAIS_GATEWAY_TOKEN");
  const ds = modelsJson.providers.galiais.models.find(m => m.id === "deepseek-v4");
  assert.equal(ds.contextWindow, 128000);
  assert.equal(ds.maxTokens, 16000);
  assert.deepEqual(ds.input, ["text", "image"]);
} finally {
  await fs.rm(tmpBase, {recursive: true, force: true});
}

// OMP models.yml schema never accepts "off" or "auto" in thinking.efforts
const ompLinesWithOff = ompModelLines({id: "m", name: "m", supportsReasoning: true, efforts: ["off", "low", "auto", "high"]}, "    ");
assert.ok(ompLinesWithOff.includes("        efforts: [low, high]"), "OMP thinking.efforts must filter out invalid 'off'/'auto'");

// Full 6-engine parity across profile-manager, agent-control, account-pool, and history-search
assert.ok(["pi", "opencode2", "omp"].every(id => SUPPORTED_POOL_AGENTS.includes(id)));
assert.equal(resolveControlBaseEngine("oc_work1"), "opencode2");
assert.equal(resolveControlBaseEngine("omp_work1"), "omp");
assert.equal(buildShortSessionLink("opencode2", "12345678-1234-1234-1234-1234567890ab"), "sb://s/oc/12345678");
assert.equal(buildShortSessionLink("omp", "abcdef12-1234-1234-1234-1234567890ab"), "sb://s/omp/abcdef12");
assert.equal(normalizeSessionEngine("oc"), "opencode2");
assert.equal(normalizeSessionEngine("omp"), "omp");

const tmpParity = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-parity-"));
try {
  const baseHome = path.join(tmpParity, "home");
  const profilesRoot = path.join(tmpParity, "profiles");
  await fs.mkdir(path.join(baseHome, ".config", "opencode"), {recursive: true});
  await fs.mkdir(path.join(baseHome, ".omp", "agent"), {recursive: true});
  await fs.mkdir(path.join(baseHome, ".pi", "agent"), {recursive: true});
  await fs.writeFile(path.join(baseHome, ".config", "opencode", "opencode.json"), '{"model":"anthropic/claude-sonnet-4"}\n');
  await fs.writeFile(path.join(baseHome, ".omp", "agent", "config.yml"), "theme: dark\n");

  // Clone oc_ and omp_ profiles + isolated env
  await profileMgr.cloneAgentProfile({baseEngineId: "opencode2", profileId: "oc_test1", baseHome, profilesRoot});
  await profileMgr.cloneAgentProfile({baseEngineId: "omp", profileId: "omp_test1", baseHome, profilesRoot});
  const ocEnv = profileMgr.buildProfileEnv("opencode2", "oc_test1", {}, {baseHome, profilesRoot});
  const ompEnv = profileMgr.buildProfileEnv("omp", "omp_test1", {}, {baseHome, profilesRoot});
  assert.ok(ocEnv.XDG_CONFIG_HOME.includes("oc_test1"));
  assert.ok(ocEnv.XDG_DATA_HOME.includes("oc_test1"));
  assert.ok(ompEnv.PI_CONFIG_DIR.includes("omp_test1"));

  // Launch control for pi_/oc_/omp_ clones honors systemPromptPrefix, extraEnv, extraCliArgs
  await fs.writeFile(path.join(profilesRoot, "oc_test1", "profile.launch.json"), JSON.stringify({
    id: "oc_test1", systemPromptPrefix: "be strict", extraEnv: {FOO: "bar"}, extraCliArgs: ["--debug"],
  }));
  const ocLaunch = readLaunchControlSync("oc_test1", {home: baseHome, profilesRoot});
  assert.match(ocLaunch.prompt.developerInstructions, /be strict/);
  assert.equal(ocLaunch.runtime.extraEnv.FOO, "bar");
  assert.ok(ocLaunch.runtime.extraCliArgs.includes("--debug"));

  // Account pool Pi JSON & OMP SQLite round-trip without touching unrelated tables
  await fs.writeFile(path.join(baseHome, ".pi", "agent", "auth.json"), JSON.stringify({openai: {type: "api_key", key: "sk-test"}}));
  const piLive = inspectLiveAgentCredential("pi", baseHome);
  assert.equal(piLive.exists, true);
  clearLiveAgentCredential("pi", baseHome);
  assert.equal(inspectLiveAgentCredential("pi", baseHome).exists, false);
  assert.equal(restoreAgentCredentialBundle("pi", piLive.bundle, baseHome), true);
  assert.equal(inspectLiveAgentCredential("pi", baseHome).exists, true);

  const {DatabaseSync} = await import("node:sqlite");
  const ompDbPath = path.join(baseHome, ".omp", "agent", "agent.db");
  const ompDb = new DatabaseSync(ompDbPath);
  try {
    ompDb.exec("CREATE TABLE auth_credentials (id INTEGER PRIMARY KEY, provider TEXT, api_key TEXT, disabled_cause TEXT)");
    ompDb.exec("CREATE TABLE sessions_keep (id TEXT PRIMARY KEY)");
    ompDb.prepare("INSERT INTO auth_credentials (provider, api_key) VALUES (?, ?)").run("anthropic", "sk-omp");
    ompDb.prepare("INSERT INTO sessions_keep (id) VALUES (?)").run("keep-me");
  } finally { ompDb.close(); }
  const ompLive = inspectLiveAgentCredential("omp", baseHome);
  assert.equal(ompLive.exists, true);
  clearLiveAgentCredential("omp", baseHome);
  assert.equal(inspectLiveAgentCredential("omp", baseHome).exists, false);
  assert.equal(restoreAgentCredentialBundle("omp", ompLive.bundle, baseHome), true);
  assert.equal(inspectLiveAgentCredential("omp", baseHome).exists, true);
  const checkDb = new DatabaseSync(ompDbPath, {readOnly: true});
  try {
    assert.equal(checkDb.prepare("SELECT COUNT(*) AS c FROM sessions_keep").get().c, 1);
  } finally { checkDb.close(); }

  // Cross-engine history search finds Pi, OpenCode, OMP mirror sessions
  for (const eng of ["pi", "opencode2", "omp"]) {
    const dir = path.join(baseHome, ".galiais", "agent-sessions", eng);
    await fs.mkdir(dir, {recursive: true});
    await fs.writeFile(path.join(dir, `sess-${eng}.json`), JSON.stringify({
      id: `sess-${eng}`, title: `Parity ${eng}`, cwd: "/home/agent/workspace", updatedAt: Date.now(),
      messages: [{id: "m1", role: "user", text: `needle-token-${eng} verification`}],
    }));
  }
  const searchRes = await searchAllEnginesHistory({query: "needle-token-", engines: ["pi", "opencode2", "omp"], home: baseHome});
  assert.equal(searchRes.results.length, 3);
  assert.deepEqual(new Set(searchRes.results.map(r => r.engine)), new Set(["pi", "opencode2", "omp"]));
} finally {
  await fs.rm(tmpParity, {recursive: true, force: true});
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  console.log("UNIFIED_GATEWAY_MODELS_TESTS_PASSED");
}
