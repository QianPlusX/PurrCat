#!/usr/bin/env node
import assert from "node:assert/strict";
import {execFile} from "node:child_process";
import {generateKeyPairSync} from "node:crypto";
import fs from "node:fs/promises";
import https from "node:https";
import os from "node:os";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {promisify} from "node:util";
import {PluginKernel} from "../runtime/plugin-kernel.mjs";
import {
  createPluginMarket, inspectPluginCatalog, satisfiesPluginVersion,
  signPluginBundle, signPluginCatalog,
} from "../runtime/plugin-market.mjs";

const exec = promisify(execFile);
const home = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-market-"));
process.env.HOME = home;
const key = generateKeyPairSync("ed25519").privateKey;
const otherKey = generateKeyPairSync("ed25519").privateKey;
const id = "example.clock", sourceId = "example.source";
const raw = (version, overrides = {}, files = {}) => ({
  manifest: {id, name: "Clock", version, executionTier: "worker-isolated", ...overrides}, files,
});
const release = (...args) => signPluginBundle(key, raw(...args));
const catalog = (sequence, ...packages) => signPluginCatalog(key, {id: sourceId, name: "Publisher", sequence, packages});
const v1 = release("1.0.0");
const v2 = release("2.0.0");
const request = {sourceId, pluginId: id};
const entry = (snapshot, name = id) => snapshot.plugins.find(p => p.id === name);
const policy = (market, enabled = true, pluginId = id) => market.updatePolicy({pluginId, enabled});
const reviewParams = (params, review, grantedCapabilities = []) => ({
  ...params, grantedCapabilities, expectedGenerationId: review.expectedGenerationId, reviewToken: review.reviewToken,
});
async function confirm(market, params, grants) {
  return market.install(reviewParams(params, await market.preview(params), grants));
}
async function trust(market, catalog) {
  const {fingerprint, sourceFingerprint} = await market.inspect({catalog});
  return market.subscribe({catalog, fingerprint, sourceFingerprint});
}
async function scenario(name, test) {
  const cwd = await fs.mkdtemp(path.join(home, "run-"));
  const kernel = new PluginKernel({home: cwd});
  try {
    await kernel.boot();
    await test(createPluginMarket({home: cwd, kernel}), kernel, cwd);
    console.log("ok", name);
  } finally {
    await kernel.dispose();
  }
}

async function authorCommands() {
  const cli = fileURLToPath(new URL("./plugin-publish.mjs", import.meta.url));
  const run = async (...args) => JSON.parse((await exec(process.execPath, [cli, ...args], {cwd: home})).stdout);
  const fingerprint = (await run("keygen", "key.pem")).fingerprint;
  assert.match(fingerprint, /^[a-f0-9]{64}$/);
  const privateKey = path.join(home, "key.pem");
  assert.equal((await fs.stat(privateKey)).mode & 0o777, 0o600);
  await assert.rejects(run("keygen", "key.pem"), /EEXIST/);
  await fs.writeFile(path.join(home, "input.json"), JSON.stringify({payload: raw("1.2.3")}));
  assert.equal((await run("sign", "key.pem", "input.json", "signed.json")).fingerprint, fingerprint);
  const signed = await run("catalog", "key.pem", sourceId, "Publisher", "10", "index.json", "signed.json");
  assert.deepEqual(await run("verify", "index.json"), signed);
  const online = await run("verify", "index.json", "https://example.org/index.json");
  assert.equal(online.fingerprint, fingerprint);
  assert.notEqual(online.sourceFingerprint, signed.sourceFingerprint);
  await fs.chmod(privateKey, 0o644);
  await assert.rejects(run("sign", "key.pem", "input.json", "unsafe.json"), /私钥/);
}

function versions() {
  for (const [version, range, ok] of [
    ["1.2.3", "1.2.3", true], ["1.2.4", "1.2.3", false], ["1.3.0", "~1.2.1", false],
    ["1.2.4", "~1.2.1", true], ["0.3.0", "^0.2.1", false], ["0.0.2", "^0.0.1", false],
    ["1.6.2", "^1.2.3", true], ["2.0.0", "^1.2.3", false], ["1.2.3", ">=1.0.0 <2.0.0", true],
    ["2.0.0", ">=1.0.0 <2.0.0", false], ["1.2.3-beta.11", ">=1.2.3-beta.2", true],
    ["1.2.3-beta.2", ">=1.2.3", false], ["1.2.3-beta.2", ">=1.2.2", false],
  ]) assert.equal(satisfiesPluginVersion(version, range), ok, version + " " + range);
  assert.throws(() => release("1.0.0", {dependencies: {[id]: "*"}}), /自身/);
  assert.throws(() => release("1.0.0", {dependencies: {"dep.test": "broken"}}), /版本号/);
  assert.throws(() => release("01.0.0"), /版本号/);
  assert.throws(() => release("1.2.3", {}, {"./start.mjs": ""}), /路径/);
}

async function signatures(market) {
  const source = catalog(2, v1, v2, release("2.0.0-beta.10"), release("2.0.0-beta.2"));
  const info = await market.inspect({catalog: JSON.stringify(source)});
  assert.equal(info.count, 1);
  assert.equal((await market.list()).sources.length, 0);
  const reordered = {signature: v1.signature, files: {}, manifest: Object.fromEntries(Object.entries(v1.manifest).reverse())};
  assert.deepEqual(inspectPluginCatalog(reordered), inspectPluginCatalog(v1));
  await assert.rejects(market.inspect({catalog: {...source, name: "Edited"}}), /签名/);
  await assert.rejects(market.preview({...v1, files: {"payload.txt": "edited"}}), /签名/);
  await assert.rejects(market.inspect({catalog: raw("1.0.0")}), /签名/);
  await assert.rejects(market.inspect({url: "http://127.0.0.1/example"}), /HTTPS/);
  await assert.rejects(market.inspect({url: "https://user:password@example.com/"}), /HTTPS/);
  assert.throws(() => catalog(1, v1, v1), /重复/);
  assert.throws(() => catalog(1, signPluginBundle(otherKey, raw("1.0.0"))), /签名公钥/);
  await assert.rejects(market.subscribe({catalog: source, fingerprint: info.fingerprint}), /核对/);
  const subscribed = await trust(market, source);
  assert.deepEqual(entry(subscribed).versions, ["2.0.0", "2.0.0-beta.10", "2.0.0-beta.2", "1.0.0"]);
  assert.equal(entry(subscribed).autoUpdate, false);
  assert.equal(subscribed.sources[0].count, 1);
  assert(!JSON.stringify(subscribed).includes("publicKey"));
  const foreign = signPluginCatalog(otherKey, {id: sourceId, name: "Publisher", sequence: 3,
    packages: [signPluginBundle(otherKey, raw("3.0.0"))]});
  await assert.rejects(market.refresh({sourceId, catalog: foreign}), /公钥/);
  await assert.rejects(market.refresh({sourceId, catalog: catalog(1, v1)}), /回退/);
  await assert.rejects(market.refresh({sourceId, catalog: catalog(2, v1)}), /序号/);
  await assert.rejects(market.refresh({sourceId, catalog: catalog(3, release("2.0.0", {description: "different"}))}), /不可变更/);
  assert.equal(entry(await market.list()).version, "2.0.0");
  assert((await market.list()).sources[0].error);
  assert.equal((await market.refresh({sourceId, catalog: source})).sources[0].error, "");
  await market.remove({sourceId});
  await assert.rejects(trust(market, catalog(1, v1)), /回退/);
}

async function manual(market, kernel, cwd) {
  const untrusted = await market.preview(v1);
  assert(untrusted.signed && !untrusted.trusted);
  assert.equal(untrusted.fingerprint, inspectPluginCatalog(v1).fingerprint);
  await assert.rejects(market.install(reviewParams(v1, untrusted)), /核对/);
  const local = raw("0.1.0");
  const review = await market.preview(local);
  assert(!review.signed && !review.trusted);
  await assert.rejects(market.install(local), /预检/);
  await assert.rejects(market.install({...local, expectedGenerationId: review.expectedGenerationId,
    reviewToken: review.reviewToken}), /权限/);
  await confirm(market, local);
  await trust(market, {payload: v1});
  const replacing = await market.preview(v1);
  assert(replacing.replacesLocal && replacing.trusted);
  await assert.rejects(policy(market), /签名插件/);
  await assert.rejects(market.install({...v1, grantedCapabilities: []}), /预检/);
  await assert.rejects(market.install(reviewParams(v1, untrusted)), /预检/);
  await confirm(market, v1);
  const restarted = createPluginMarket({home: cwd, kernel});
  assert.deepEqual((await restarted.exportBundle({pluginId: id})).payload, v1);
  await assert.rejects(restarted.preview(raw("2.0.0")), /已签名/);
  await assert.rejects(restarted.preview(signPluginBundle(otherKey, raw("2.0.0"))), /发布者/);
  assert.equal((await restarted.preview(v2)).trusted, false, "key alone must not trust unlisted releases");
  await policy(restarted);
  await restarted.refresh({sourceId: id, catalog: v2});
  const installed = entry(kernel.snapshot());
  await fs.writeFile(path.join(installed.dirPath, "notes.txt"), "local edits");
  assert.equal((await restarted.exportBundle({pluginId: id})).payload.signature, undefined);
  assert.equal((await restarted.autoUpdate()).results[0].status, "skipped");
  assert.equal(entry(kernel.snapshot()).version, "1.0.0");
  assert((await restarted.preview(v2)).replacesLocal);
  await restarted.remove({sourceId: id});
  await assert.rejects(restarted.preview(local), /已签名/);
  assert.deepEqual((await restarted.autoUpdate()).results, []);
  await restarted.removeInstalled({pluginId: id});
  await confirm(restarted, local);
  assert.equal(entry(kernel.snapshot()).version, "0.1.0");
  assert.equal((await restarted.exportBundle({pluginId: id})).payload.signature, undefined);
}

async function chooseVersion(market, kernel) {
  await trust(market, catalog(1, v1));
  const old = await market.preview(request);
  await market.refresh({sourceId, catalog: catalog(2, v1, v2)});
  await assert.rejects(market.install(reviewParams(request, old)), /预检/);
  const current = await market.preview(request);
  await kernel.boot();
  await assert.rejects(market.install(reviewParams(request, current)), /预检/);
  await confirm(market, request);
  await policy(market);
  const previous = {...request, version: "1.0.0"};
  assert((await market.preview(previous)).downgrade);
  await assert.rejects(confirm(market, v1), /明确选择/);
  await confirm(market, previous);
  assert.equal(entry(kernel.snapshot()).version, "1.0.0");
  assert.equal(entry(await market.list()).autoUpdate, false);
  await assert.rejects(market.preview({...request, version: "9.9.9"}), /未提供/);
}

async function automatic(market, kernel) {
  await trust(market, catalog(1, v1));
  await confirm(market, request);
  await market.refresh({sourceId, catalog: catalog(2, v1, v2)});
  assert.deepEqual((await market.autoUpdate()).results, []);
  assert.equal(entry(kernel.snapshot()).version, "1.0.0");
  await policy(market);
  await kernel.togglePlugin(id, false);
  assert.equal((await market.autoUpdate()).results[0].status, "skipped");
  await kernel.togglePlugin(id, true);
  await kernel.setSafeMode(true);
  assert.equal((await market.autoUpdate()).results[0].status, "skipped");
  await kernel.setSafeMode(false);
  assert.equal((await market.autoUpdate()).results[0].status, "updated");
  assert.equal(entry(kernel.snapshot()).version, "2.0.0");
  const broken = release("3.0.0", {entrypoint: "index.mjs"},
    {"index.mjs": 'export function activate() { throw new Error("activation error"); }'});
  await market.refresh({sourceId, catalog: catalog(3, broken)});
  const failure = (await market.autoUpdate()).results[0];
  assert.equal(failure.status, "failed");
  assert.match(failure.error, /activation error/);
  assert.deepEqual((await market.exportBundle({pluginId: id})).payload, v2);
  assert.equal(entry(kernel.snapshot()).status, "active");
  let sequence = 4;
  for (const override of [
    {capabilities: {optional: ["workspace.read"]}}, {capabilities: {required: ["workspace.write"]}},
    {executionTier: "trusted-in-process"}, {bridgeClients: ["client.a"]}, {bridgeTargets: ["client.b"]},
  ]) {
    const next = release(sequence + ".0.0", override);
    const updated = await market.refresh({sourceId, catalog: catalog(sequence++, next)});
    assert.equal(entry(updated).canAutoUpdate, false);
    assert.equal((await market.autoUpdate()).results[0].status, "skipped");
    assert.equal(entry(kernel.snapshot()).version, "2.0.0");
  }
}

async function dependencyOrder(market, kernel) {
  const helper = "example.helper";
  const helperRequest = {...request, pluginId: helper};
  const base = release("1.1.0", {id: helper});
  const app = release("1.0.0", {dependencies: {[helper]: ">=1.1.0"}});
  await trust(market, catalog(1, app, base));
  const first = await market.preview(request);
  assert.deepEqual(first.dependencies, [{id: helper, range: ">=1.1.0", installedVersion: "", satisfied: false}]);
  await assert.rejects(confirm(market, request), /依赖未满足/);
  assert(!entry(kernel.snapshot(), helper), "missing dependencies must not be installed implicitly");
  await confirm(market, helperRequest);
  await confirm(market, request);
  await confirm(market, helperRequest);
  await policy(market);
  await policy(market, true, helper);
  const next = release("2.0.0", {dependencies: {[helper]: "^2.0.0"}});
  const nextBase = release("2.0.0", {id: helper});
  await market.refresh({sourceId, catalog: catalog(2, next, nextBase)});
  const {results} = await market.autoUpdate();
  assert.deepEqual(results, [{id: helper, status: "updated"}, {id, status: "updated"}]);
  const invalid = release("3.0.0", {id: helper});
  const cycle = release("2.1.0", {id: helper, dependencies: {[id]: "^2.0.0"}});
  await market.refresh({sourceId, catalog: catalog(3, next, invalid, cycle)});
  await assert.rejects(confirm(market, helperRequest), /需要/);
  await assert.rejects(confirm(market, {...helperRequest, version: "2.1.0"}), /循环依赖/);
}

async function changedFlow(market, kernel) {
  const make = (version, name) => release(version, {
    capabilities: {required: ["events.observe", "bridge.call"]},
    bridgeTargets: ["service.clock"],
    flows: [{when: "session.completed", steps: [{pluginId: "service.clock", name}]}],
  });
  const before = make("1.0.0", "clock");
  await trust(market, catalog(1, before));
  await confirm(market, request, before.manifest.capabilities.required);
  await policy(market);
  await market.refresh({sourceId, catalog: catalog(2, make("2.0.0", "alert"))});
  assert.match((await market.autoUpdate()).results[0].error, /流程/);
  assert.equal(entry(kernel.snapshot()).version, "1.0.0");
  await market.removeInstalled({pluginId: id});
  await confirm(market, request, before.manifest.capabilities.required);
  assert.equal(entry(await market.list()).autoUpdate, false);
}

async function cacheAndBusy(market, kernel, cwd) {
  const first = catalog(1, v1);
  await trust(market, first);
  await confirm(market, request);
  await policy(market);
  const latest = catalog(2, v1, v2);
  await market.refresh({sourceId, catalog: latest});
  let checks = 0;
  const busy = createPluginMarket({home: cwd, kernel, canAutoUpdate: () => ++checks === 1});
  const deferred = await busy.autoUpdate();
  assert.match(deferred.results[0].error, /使用中/);
  assert.equal(entry(kernel.snapshot()).version, "1.0.0");
  const root = path.join(cwd, ".galiais", "plugin-market");
  const indexFile = path.join(root, "index.json");
  const index = JSON.parse(await fs.readFile(indexFile, "utf8"));
  assert.equal(index.pending, undefined);
  const cache = path.join(root, index.sources[0].hash + ".json");
  await fs.writeFile(cache, JSON.stringify(first));
  assert.equal((await market.list()).plugins.length, 0);
  await assert.rejects(market.preview(request), /缓存/);
  assert.equal((await market.autoUpdate()).results[0].status, "failed");
  await market.refresh({sourceId, catalog: latest});
  assert.equal((await market.autoUpdate()).results[0].status, "updated");
  const state = JSON.parse(await fs.readFile(indexFile, "utf8"));
  const receipt = state.receipts.pop();
  state.pending = {id, receipt, hash: receipt.hash};
  await fs.writeFile(indexFile, JSON.stringify(state));
  assert.deepEqual((await market.exportBundle({pluginId: id})).payload, v2);
  assert(!JSON.parse(await fs.readFile(indexFile, "utf8")).pending);
  await fs.writeFile(indexFile, "{");
  await assert.rejects(market.install(raw("3.0.0")), /记录/);
  assert.equal(entry(kernel.snapshot()).version, "2.0.0");
}

async function secureDownload() {
  const cert = path.join(home, "https.crt"), pem = path.join(home, "https.pem");
  await exec("openssl", ["req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2", "-subj", "/CN=127.0.0.1",
    "-addext", "subjectAltName=IP:127.0.0.1", "-keyout", pem, "-out", cert]);
  let hits = 0, backupHits = 0, arrived = 0;
  const barrier = Promise.withResolvers();
  function waitForBoth() {
    if (++arrived === 2) barrier.resolve();
    return barrier.promise;
  }
  const backup = signPluginCatalog(key, {id: "example.backup", name: "Backup", sequence: 1, packages: [v1]});
  const server = https.createServer({key: await fs.readFile(pem), cert: await fs.readFile(cert)}, async (req, res) => {
    if (req.url === "/redirect") return res.writeHead(302, {Location: "/catalog"}).end();
    if (req.url === "/large") return res.writeHead(200, {"Content-Length": 8 * 1024 * 1024}).end();
    if (req.url === "/backup") {
      if (++backupHits === 3) await waitForBoth();
      return res.end(JSON.stringify(backup));
    }
    if (req.url !== "/catalog") return res.writeHead(404).end();
    hits++;
    // The final refresh requires both requests to be in flight before either can finish.
    if (hits === 5) await waitForBoth();
    if (hits > 3) return res.writeHead(503).end();
    res.writeHead(200, {"Content-Type": "application/json"});
    res.end(JSON.stringify(hits > 2 ? catalog(2, v2) : catalog(1, v1)));
  });
  await new Promise((resolve, reject) => server.once("error", reject).listen(0, "127.0.0.1", resolve));
  try {
    const base = "https://127.0.0.1:" + server.address().port;
    // Run a clean process so TLS verification uses the ephemeral test CA from startup.
    const test = async () => {
      const {default: assert} = await import("node:assert/strict");
      const {createPluginMarket} = await import(process.env.MARKET);
      const {PluginKernel} = await import(process.env.KERNEL);
      const home = process.env.HOME;
      const kernel = new PluginKernel({home});
      await kernel.boot();
      const market = createPluginMarket({home, kernel});
      const url = process.env.BASE + "/catalog";
      await assert.rejects(market.inspect({url: process.env.BASE + "/redirect"}), /下载失败/);
      await assert.rejects(market.inspect({url: process.env.BASE + "/large"}), /7 MB/);
      const info = await market.inspect({url});
      await market.subscribe({...info, url});
      const backup = await market.inspect({url: process.env.BASE + "/backup"});
      await market.subscribe(backup);
      const sourceId = info.id, pluginId = "example.clock";
      const request = {sourceId, pluginId};
      const {expectedGenerationId, reviewToken} = await market.preview(request);
      await market.install({...request, expectedGenerationId, reviewToken, grantedCapabilities: []});
      assert.deepEqual((await market.autoUpdate()).results, []);
      await market.updatePolicy({pluginId, enabled: true});
      const updated = await market.autoUpdate();
      assert.equal(updated.results[0].status, "updated");
      const failed = await market.autoUpdate();
      assert.equal(failed.results[0].status, "failed");
      assert.match(failed.sources[0].error, /503/);
      assert.equal(failed.plugins[0].installedVersion, "2.0.0");
      assert.equal(failed.sources[0].sequence, 2);
      const refreshed = await market.refresh();
      assert.match(refreshed.sources[0].error, /503/);
      assert.equal(refreshed.sources[1].error, "");
      assert.equal(refreshed.plugins[1].autoUpdate, false);
      assert.equal(refreshed.plugins[1].canAutoUpdate, false);
      await kernel.dispose();
    };
    const env = {HOME: home, PATH: process.env.PATH, NODE_EXTRA_CA_CERTS: cert, BASE: base,
      MARKET: new URL("../runtime/plugin-market.mjs", import.meta.url).href,
      KERNEL: new URL("../runtime/plugin-kernel.mjs", import.meta.url).href};
    await exec(process.execPath, ["--input-type=module", "-e", "await (" + test.toString() + ")()"], {env, timeout: 30_000});
    assert.equal(hits, 5);
    assert.equal(backupHits, 3, "no unattended reads of unselected sources");
  } finally {
    server.closeAllConnections();
    await new Promise(resolve => server.close(resolve));
  }
}

try {
  versions();
  await authorCommands();
  await scenario("signature, trust, immutable releases and rollback protection", signatures);
  await scenario("manual import, local changes and export", manual);
  await scenario("review binding and explicit downgrade", chooseVersion);
  await scenario("auto update, activation recovery and capability boundary", automatic);
  await scenario("dependency ordering and conflict detection", dependencyOrder);
  await scenario("flow approval and uninstall", changedFlow);
  await scenario("active user, verified cache and receipt recovery", cacheAndBusy);
  await secureDownload();
  console.log("PLUGIN_MARKET_TESTS_PASSED");
} finally {
  await fs.rm(home, {recursive: true, force: true});
}
