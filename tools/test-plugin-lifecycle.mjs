// All plugin files, state and module caches live in a disposable home.
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";

const home = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-plugin-life-"));
process.env.HOME = home;
const {PluginKernel, MANIFEST_FILENAME, ALWAYS_GRANTED_CAPABILITIES} = await import("../runtime/plugin-kernel.mjs");
const id = "local.lifecycle";
const bundle = (version, source) => ({
  manifest: {
    id, name: "Lifecycle", version, executionTier: "trusted-in-process", entrypoint: "lib/main.mjs",
    capabilities: {required: ["rpc"], optional: ["commands", "events.observe"]},
  },
  files: {"lib/main.mjs": source ?? 'export function activate(ctx) { ctx.rpc.register("version", () => "' + version + '"); }'},
});
const failed = bundle("2.0.0", 'export function activate() { throw new Error("candidate refused"); }');
const current = kernel => kernel.snapshot().plugins.find(p => p.id === id);
const runningVersion = async kernel => (await kernel.invokeRpc("plugin." + id + ".version", {})).result;
const grants = [...ALWAYS_GRANTED_CAPABILITIES, "rpc", "commands"];
const failures = [];
async function scenario(title, run) {
  const kernel = new PluginKernel({home: await fs.mkdtemp(path.join(home, "case-"))});
  try {
    await kernel.boot();
    await run(kernel);
    console.log("PASS", title);
  } catch (error) {
    failures.push(error);
    console.error("FAIL", title, error.message);
  } finally {
    await kernel.dispose();
  }
}

try {
  await scenario("failed update restores executable, settings, grants and installed dependencies", async kernel => {
    await kernel.installPluginBundle({...bundle("1.0.0"), grantedCapabilities: grants});
    await kernel.updateSettings(id, {custom: true});
    const deps = path.join(kernel.pluginsRoot, id, "node_modules");
    await fs.mkdir(deps);
    await fs.writeFile(path.join(deps, "sample"), "preserved");
    await assert.rejects(kernel.installPluginBundle({...failed, grantedCapabilities: ["rpc"]}), /candidate refused/);
    assert.equal(current(kernel).version, "1.0.0");
    assert.equal(await runningVersion(kernel), "1.0.0");
    assert.deepEqual(current(kernel).grantedCapabilities, grants);
    assert.deepEqual(current(kernel).settings, {custom: true});
    assert.equal(await fs.readFile(path.join(deps, "sample"), "utf8"), "preserved");
    await kernel.boot();
    assert.equal(await runningVersion(kernel), "1.0.0");
    assert.deepEqual(kernel.state.grantedCaps[id], grants);
    assert.deepEqual(await fs.readdir(kernel.pluginsRoot), [id]);
  });

  await scenario("initial failure leaves no source, state or registrations", async kernel => {
    await assert.rejects(kernel.installPluginBundle({...failed, grantedCapabilities: ["rpc"]}), /candidate refused/);
    assert.equal(current(kernel), undefined);
    assert.equal(kernel.state.enabled[id], undefined);
    assert.equal(kernel.state.grantedCaps[id], undefined);
    assert.deepEqual(await fs.readdir(kernel.pluginsRoot), []);
  });

  await scenario("invalid packages and stale confirmation never replace an installed plugin", async kernel => {
    const first = await kernel.installPluginBundle(bundle("1.0.0"));
    await assert.rejects(kernel.installPluginBundle({...bundle("2.0.0"), files: {}}), /缺少声明的入口文件/);
    await assert.rejects(kernel.installPluginBundle(bundle("2.0.0", "export const x = ;")), /语法错误/);
    await assert.rejects(kernel.installPluginBundle({...bundle("2.0.0"), grantedCapabilities: []}), /rpc/);
    await kernel.updateGrants(id, ["rpc"]);
    await assert.rejects(kernel.installPluginBundle({...bundle("2.0.0"), expectedGenerationId: first.generationId}), /已变化/);
    assert.equal(await runningVersion(kernel), "1.0.0");
    assert.equal((await kernel.listSourceSnapshots(id)).length, 0);
  });

  await scenario("disabled and safe mode upgrades keep state and only declared permissions", async kernel => {
    await kernel.installPluginBundle(bundle("1.0.0"));
    await kernel.togglePlugin(id, false);
    const applied = await kernel.applyPluginSourceUpdate(bundle("2.0.0"));
    assert.equal(applied.ok, true, applied.error);
    assert.equal(applied.plugin.status, "disabled");
    await kernel.installPluginBundle({...bundle("3.0.0"), grantedCapabilities: ["commands", "rpc", "workspace.write"]});
    assert.equal(current(kernel).status, "disabled");
    assert.deepEqual(kernel.state.grantedCaps[id], grants);
    await kernel.setSafeMode(true);
    await kernel.installPluginBundle({...bundle("4.0.0"), grantedCapabilities: ["rpc"]});
    assert.equal(current(kernel).status, "safe_mode_skipped");
    assert.deepEqual(kernel.state.grantedCaps[id], [...ALWAYS_GRANTED_CAPABILITIES, "rpc"]);
    await kernel.setSafeMode(false);
    assert.equal(current(kernel).status, "disabled");
    await kernel.togglePlugin(id, true);
    assert.equal(await runningVersion(kernel), "4.0.0");
    assert.deepEqual(current(kernel).grantedCapabilities, [...ALWAYS_GRANTED_CAPABILITIES, "rpc"]);
  });

  await scenario("single-plugin operations do not restart independent services", async kernel => {
    let starts = 0;
    let stops = 0;
    kernel.registerBuiltin({id: "test.other", name: "Independent", kind: "core"}, () => {
      starts += 1;
      return () => { stops += 1; };
    });
    await kernel.boot();
    await kernel.installPluginBundle(bundle("1.0.0"));
    await kernel.installPluginBundle(bundle("2.0.0"));
    const [snap] = await kernel.listSourceSnapshots(id);
    assert.equal(snap?.version, "1.0.0");
    assert.equal((await kernel.rollbackSourceSnapshot(id, snap.id)).ok, true);
    assert.equal(await runningVersion(kernel), "1.0.0");
    await kernel.removeLocalPlugin(id);
    await kernel.createLocalPlugin({id, name: "Generated"});
    await kernel.removeLocalPlugin(id);
    assert.deepEqual({starts, stops}, {starts: 1, stops: 0});
    assert.equal(current(kernel), undefined);
  });

  await scenario("malformed manual reload keeps the active command table usable", async kernel => {
    await kernel.installPluginBundle(bundle("1.0.0"));
    const manifest = path.join(kernel.pluginsRoot, id, MANIFEST_FILENAME);
    await fs.writeFile(manifest, "{");
    await assert.rejects(kernel.reloadPlugin(id));
    assert.equal(await runningVersion(kernel), "1.0.0");
    await fs.writeFile(manifest, JSON.stringify({...bundle("1.0.0").manifest, id: "local.other"}));
    await assert.rejects(kernel.reloadPlugin(id), /ID/);
    assert.equal(await runningVersion(kernel), "1.0.0");
  });

  await scenario("a failed builtin restore recovers the active override and its dependency directory", async kernel => {
    let fail = false;
    kernel.registerBuiltin({id, name: "Original", kind: "builtin", capabilities: {required: ["rpc"]}}, ctx => {
      if (fail) throw new Error("builtin unavailable");
      ctx.rpc.register("version", () => "original");
    });
    await kernel.boot();
    await assert.rejects(kernel.installPluginBundle(bundle("1.0.0")), /禁止覆盖/);
    const first = await kernel.applyPluginSourceUpdate(failed);
    assert.equal(first.rolledBack, true);
    assert.equal(await runningVersion(kernel), "original");
    assert.equal((await kernel.applyPluginSourceUpdate(bundle("3.0.0"))).ok, true);
    const deps = path.join(kernel.pluginsRoot, id, "node_modules");
    await fs.mkdir(deps);
    await fs.writeFile(path.join(deps, "sample"), "kept");
    fail = true;
    await assert.rejects(kernel.restoreBuiltinPlugin(id), /builtin unavailable/);
    assert.equal(await runningVersion(kernel), "3.0.0");
    assert.equal(current(kernel).overriddenBuiltin, true);
    assert.equal(await fs.readFile(path.join(deps, "sample"), "utf8"), "kept");
    fail = false;
    assert.equal((await kernel.restoreBuiltinPlugin(id)).plugin.overriddenBuiltin, false);
    assert.equal(await runningVersion(kernel), "original");
  });

  await scenario("a malformed disk entry cannot hide the registered core", async kernel => {
    kernel.registerBuiltin({id, name: "Core", kind: "core"}, () => {});
    const dir = path.join(kernel.pluginsRoot, id);
    await fs.mkdir(dir, {recursive: true});
    await fs.writeFile(path.join(dir, MANIFEST_FILENAME), "{");
    await kernel.boot();
    assert.equal(current(kernel).kind, "core");
    assert.equal(current(kernel).status, "active");
    await assert.rejects(kernel.togglePlugin(id, false), /核心/);
    await assert.rejects(kernel.restoreBuiltinPlugin(id), /内置/);
  });

  await scenario("cold boot never takes a plugin ID from a different directory", async kernel => {
    kernel.registerBuiltin({id, name: "Original", kind: "builtin"}, () => {});
    const dir = path.join(kernel.pluginsRoot, "local.unrelated");
    await fs.mkdir(dir, {recursive: true});
    await fs.writeFile(path.join(dir, MANIFEST_FILENAME), JSON.stringify({id, name: "Incorrect"}));
    const snapshot = await kernel.boot();
    assert.equal(current(kernel).name, "Original");
    assert.equal(snapshot.plugins.find(p => p.id === "local.unrelated")?.status, "invalid");
  });

  await scenario("a broken backup cannot stop the hub or replace a valid grant list", async kernel => {
    await kernel.installPluginBundle({...bundle("1.0.0"), grantedCapabilities: grants});
    await fs.writeFile(kernel.lkgFile, "{");
    await kernel.boot();
    assert.equal(await runningVersion(kernel), "1.0.0");
    assert.deepEqual(current(kernel).configuredCapabilities, grants);
    await fs.writeFile(kernel.lkgFile, "{}");
    await assert.rejects(kernel.rollbackLastKnownGood());
    assert.equal(await runningVersion(kernel), "1.0.0");
  });

  await scenario("a damaged permission file starts only core services and preserves the original", async kernel => {
    kernel.registerBuiltin({id: "test.core", name: "Core", kind: "core"}, () => {});
    await kernel.installPluginBundle({...bundle("1.0.0"), grantedCapabilities: grants});
    for (const damaged of ["{", '{"enabled":{},"grantedCaps":{"local.lifecycle":false}}']) {
      await fs.writeFile(kernel.stateFile, damaged);
      const snapshot = await kernel.boot();
      assert.equal(snapshot.safeMode, true);
      assert.ok(snapshot.stateError);
      assert.equal(snapshot.plugins.find(p => p.id === "test.core").status, "active");
      assert.equal(current(kernel).enabled, false);
      assert(!current(kernel).configuredCapabilities.includes("rpc"));
      assert.equal(await fs.readFile(kernel.stateFile, "utf8"), damaged);
      await kernel.setSafeMode(false);
      assert.equal(current(kernel).status, "disabled");
      const retained = (await fs.readdir(path.dirname(kernel.stateFile))).filter(s => s.startsWith("plugins-state.json.damaged-"));
      assert.ok((await Promise.all(retained.map(s => fs.readFile(path.join(path.dirname(kernel.stateFile), s), "utf8")))).includes(damaged));
    }
  });

  await scenario("installing an alias of the manifest cannot replace the reviewed settings", async kernel => {
    const request = bundle("1.0.0");
    request.files["./" + MANIFEST_FILENAME] = JSON.stringify({...request.manifest, version: "2.0.0"});
    await assert.rejects(kernel.installPluginBundle(request), /非法文件路径/);
    assert.equal(current(kernel), undefined);
  });

  await scenario("a partial settings form preserves unlisted values after a disabled restart", async kernel => {
    const sample = bundle("1.0.0");
    sample.manifest.settingsSchema = {type: "object", properties: {label: {type: "string", default: "default"}}};
    await kernel.installPluginBundle(sample);
    const hidden = {nested: [1, 2], enabled: false};
    await kernel.updateSettings(id, {label: "first", hidden});
    await kernel.togglePlugin(id, false);
    await kernel.boot();
    assert.deepEqual(current(kernel).settings, {label: "first", hidden});
    await kernel.updateSettings(id, {label: "changed"});
    await kernel.togglePlugin(id, true);
    assert.deepEqual(current(kernel).settings, {label: "changed", hidden});
  });

  await scenario("a malformed settings file is isolated from the rest of startup", async kernel => {
    await kernel.installPluginBundle(bundle("1.0.0"));
    await kernel.createLocalPlugin({id: "local.other", name: "Other", executionTier: "trusted-in-process"});
    await kernel.updateSettings(id, {label: "first"});
    const file = path.join(kernel.configRoot, id + ".json");
    await fs.writeFile(file, "{");
    await kernel.boot();
    assert.equal(current(kernel).status, "failed");
    assert.equal(kernel.snapshot().plugins.find(p => p.id === "local.other").status, "active");
    assert.equal(await fs.readFile(file, "utf8"), "{");
  });

  await scenario("rejected settings listeners are logged without interrupting other callbacks", async kernel => {
    let seen;
    kernel.registerBuiltin({id, name: "Settings", kind: "builtin"}, ctx => {
      ctx.settings.onChange(async () => { throw new Error("async listener failed"); });
      ctx.settings.onChange(() => { throw new Error("sync listener failed"); });
      ctx.settings.onChange(next => { seen = next.label; });
    });
    await kernel.boot();
    await kernel.updateSettings(id, {label: "changed"});
    await new Promise(resolve => setImmediate(resolve));
    assert.equal(seen, "changed");
    const warnings = current(kernel).recentLogs.filter(log => log.level === "warn").map(log => log.message);
    assert.ok(warnings.some(text => text.includes("async listener failed")));
    assert.ok(warnings.some(text => text.includes("sync listener failed")));
  });

  await scenario("concurrent confirmations cannot overwrite each other", async kernel => {
    const {generationId} = await kernel.installPluginBundle(bundle("1.0.0"));
    const results = await Promise.allSettled(["2.0.0", "3.0.0"].map(version =>
      kernel.installPluginBundle({...bundle(version), expectedGenerationId: generationId})));
    assert.equal(results[0].status, "fulfilled");
    assert.equal(results[1].status, "rejected");
    assert.match(results[1].reason.message, /已变化/);
    assert.equal(await runningVersion(kernel), "2.0.0");
    await kernel.boot();
    assert.equal(await runningVersion(kernel), "2.0.0");
  });
} finally {
  await fs.rm(home, {recursive: true, force: true});
}
if (failures.length) throw new AggregateError(failures, "Plugin lifecycle regressions");
console.log("PLUGIN_LIFECYCLE_TESTS_PASSED");
