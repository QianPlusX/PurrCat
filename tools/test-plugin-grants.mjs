import assert from "node:assert/strict";
import fs from "node:fs/promises";
import path from "node:path";
import os from "node:os";
import {PluginKernel, validateSduiTree} from "../runtime/plugin-kernel.mjs";

const home = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-plugin-review-"));
const id = "local.review";
const bundle = {
  manifest: {
    id, version: "1.0.0", name: "Review", entrypoint: "lib/start.mjs",
    capabilities: {required: ["rpc", "workspace.read"], optional: ["commands", "workspace.write"]},
  },
  files: {"lib/start.mjs": `export function activate(ctx) {
    ctx.rpc.register("read", ({file}) => ctx.workspace.readText(file));
    ctx.rpc.register("write", ({file}) => ctx.workspace.writeText(file, "test"));
    ctx.rpc.register("list", ({file}) => ctx.workspace.readDir(file));
  }`},
};
const current = kernel => kernel.snapshot().plugins.find(p => p.id === id);
let kernel = new PluginKernel({home});
try {
  await kernel.boot();
  const workspace = path.join(home, "workspace");
  await fs.mkdir(workspace, {recursive: true});
  await fs.writeFile(path.join(workspace, "inside.txt"), "inside");
  const adjacent = path.join(home, "workspace-backup");
  await fs.mkdir(adjacent);
  await fs.writeFile(path.join(adjacent, "outside.txt"), "outside");
  await kernel.installPluginBundle(bundle);
  const rpc = (method, file) => kernel.invokeRpc("plugin." + id + "." + method, {file});
  assert.equal((await rpc("read", path.join(workspace, "inside.txt"))).result, "inside");
  await assert.rejects(rpc("read", path.join(adjacent, "outside.txt")), /工作区/);
  await assert.rejects(rpc("list", home), /工作区/);
  const linked = path.join(workspace, "linked.txt");
  await fs.link(path.join(adjacent, "outside.txt"), linked);
  await assert.rejects(rpc("read", linked), /普通文件/);
  await assert.rejects(rpc("write", linked), /普通文件/);
  assert.equal(await fs.readFile(path.join(adjacent, "outside.txt"), "utf8"), "outside");
  assert.equal((await rpc("read", "inside.txt")).result, "inside");
  await rpc("write", "subdir/temp.txt");
  assert.equal(await fs.readFile(path.join(workspace, "subdir/temp.txt"), "utf8"), "test");
  assert.equal(current(kernel).entrypoint, "lib/start.mjs");
  const rpcFile = {file: path.join(workspace, "inside.txt")};
  await kernel.installPluginBundle({manifest: {id: "local", name: "Owner"}});
  const misplaced = await kernel.testPlugin({pluginId: "local", kind: "rpc", target: "review.read", params: rpcFile});
  assert.equal(misplaced.ok, false, "A nested plugin's RPC must never be dispatched for its parent");
  const owner = {pluginId: id, method: "read", params: rpcFile, expectedGenerationId: kernel.generationId};
  assert.equal(await kernel.invokeOwnedRpc(owner), "inside");
  await assert.rejects(kernel.invokeOwnedRpc({...owner, pluginId: "local", method: "review.read"}), /未注册/);
  await assert.rejects(kernel.installPluginBundle({
    manifest: {id: "local", name: "Conflict", entrypoint: "main.mjs", capabilities: {required: ["rpc"]}},
    files: {"main.mjs": 'export function activate(ctx) { ctx.rpc.register("review.read", () => null); }'},
  }), /RPC/);
  assert.equal((await rpc("read", rpcFile.file)).result, "inside");
  await kernel.togglePlugin(id, false);
  await assert.rejects(kernel.invokeOwnedRpc(owner), /变化/);
  await kernel.updateGrants(id, ["rpc", "workspace.read", "commands", "events.observe"]);
  const configured = current(kernel).configuredCapabilities;
  assert(configured.includes("commands"));
  assert(!configured.includes("workspace.write"));
  assert(!configured.includes("events.observe"));
  assert(configured.includes("host.info"));
  await kernel.dispose();
  kernel = new PluginKernel({home});
  await kernel.boot();
  assert.equal(current(kernel).enabled, false);
  assert.deepEqual(current(kernel).configuredCapabilities, configured);
  const proposed = {...bundle, manifest: {...bundle.manifest, version: "2.0.0"}};
  const review = await kernel.previewPluginBundle(proposed);
  assert.equal(review.previous.version, "1.0.0");
  assert.equal(review.previous.enabled, false);
  assert.equal(review.manifest.version, "2.0.0");
  assert.equal(review.expectedGenerationId, kernel.generationId);
  assert.deepEqual(review.previous.configuredCapabilities, configured);
  assert.equal(current(kernel).version, "1.0.0");
  await kernel.updateGrants(id, ["rpc", "workspace.read"]);
  await assert.rejects(kernel.installPluginBundle({...proposed, expectedGenerationId: review.expectedGenerationId}), /变化/);
  assert.equal(current(kernel).version, "1.0.0");
  const workerBundle = {...bundle, manifest: {...bundle.manifest, id: "local.new", executionTier: "worker-isolated",
    capabilities: {required: ["rpc"], optional: ["services.consume", "commands"]}}};
  const first = await kernel.previewPluginBundle(workerBundle);
  assert.equal(first.previous, null);
  assert.deepEqual(first.unsupportedCapabilities, ["services.consume"]);
  await assert.rejects(kernel.previewPluginBundle({...workerBundle, files: {}}), /入口/);
  assert(!kernel.snapshot().plugins.some(p => p.id === "local.new"));
  await assert.rejects(kernel.updateGrants(id, ["commands"], review.expectedGenerationId), /变化/);
  await assert.rejects(kernel.updateSettings(id, {stale: true}, review.expectedGenerationId), /变化/);
  assert.equal(current(kernel).settings.stale, undefined);
  const staticId = "local.declarative";
  const declared = {
    id: staticId, name: "Static", version: "1.0.0",
    contributes: {commands: [{name: "demo"}], panels: [{id: "overview", title: "Demo"}]},
  };
  const files = {"helper.txt": "a".repeat(150 * 1024)};
  const locked = {...declared, capabilities: {optional: ["commands", "ui.panel"]}};
  await kernel.installPluginBundle({manifest: locked, files, grantedCapabilities: []});
  const count = () => {
    const plugin = kernel.snapshot().plugins.find(p => p.id === staticId);
    return [plugin.commands.length, plugin.panels.length];
  };
  const backup = await kernel.exportPluginBundle(staticId);
  const dashboard = {nodes: [{type: "tabs", tabs: [{action: {type: "set"}, children: [
    {type: "accordion", children: [{type: "slider"}, {type: "checkbox", action: {type: "notify"}}]},
    {type: "table", rows: [{action: {type: "reset"}}]}, {type: "chart"}, {type: "task"},
    {type: "button", action: {type: "submit"}},
  ]}]}]};
  assert.deepEqual({registered: count(), exported: backup.payload.files["helper.txt"]?.length ?? 0,
    accepted: validateSduiTree(dashboard).ok}, {registered: [0, 0], exported: files["helper.txt"].length, accepted: true});
  await kernel.updateGrants(staticId, ["commands"]);
  assert.deepEqual(count(), [1, 0]);
  await kernel.updateGrants(staticId, ["commands", "ui.panel"]);
  assert.deepEqual(count(), [1, 1]);
  await assert.rejects(kernel.runCommand({pluginId: staticId, command: "demo",
    expectedGenerationId: review.expectedGenerationId}), /变化/);
  const legacy = await kernel.previewPluginBundle({manifest: declared, files});
  assert.deepEqual(legacy.manifest.capabilities.required, ["commands", "ui.panel"]);
  await kernel.installPluginBundle({manifest: declared, files: {}});
  assert.deepEqual(count(), [1, 1]);
  assert.equal((await kernel.rollbackSourceSnapshot(staticId)).ok, true);
  assert.deepEqual((await kernel.exportPluginBundle(staticId)).payload.files, files);
  const big = path.join(kernel.pluginsRoot, staticId, "big.txt");
  await fs.writeFile(big, "a".repeat(256 * 1024 + 1));
  await assert.rejects(kernel.exportPluginBundle(staticId), /big.txt/);
  await assert.rejects(kernel.installPluginBundle({manifest: declared, files}), /big.txt/);
  assert.equal((await fs.stat(big)).size, 256 * 1024 + 1);
  for (const invalid of [
    {type: "tabs", tabs: [{children: [{type: "unknown"}]}]},
    {type: "table", rows: [{action: {type: "unknown"}}]},
    {type: "tree", items: [{children: [{action: {type: "unknown"}}]}]},
    {type: "tabs", tabs: [{children: Array(240).fill({type: "badge"})}]},
    Array.from({length: 11}).reduce(child => ({type: "accordion", children: [child]}), {type: "text"}),
  ]) assert.equal(validateSduiTree({nodes: [invalid]}).ok, false);

  // Isolated plugin cannot escalate executionTier or widen capabilities via applyPluginSourceUpdate without review.
  const isoId = "local.iso.guard";
  const isoManifest = {
    manifestVersion: "1.0.0", apiVersion: ">=1.0.0 <2.0.0", id: isoId, name: "Iso", version: "1.0.0",
    executionTier: "process-isolated", entrypoint: "index.mjs", capabilities: {required: ["rpc"], optional: []},
  };
  await kernel.installPluginBundle({
    manifest: isoManifest,
    files: {"index.mjs": 'export function activate(ctx) { ctx.rpc.register("ping", () => "ok"); }'},
    grantedCapabilities: ["rpc"],
  });
  await assert.rejects(kernel.applyPluginSourceUpdate({
    pluginId: isoId,
    manifest: {...isoManifest, version: "1.0.1", executionTier: "trusted-in-process"},
    files: {"index.mjs": 'export function activate(ctx) { ctx.rpc.register("ping", () => "ok"); }'},
  }), /运行层级/);
  await assert.rejects(kernel.applyPluginSourceUpdate({
    pluginId: isoId,
    manifest: {...isoManifest, version: "1.0.1", capabilities: {required: ["rpc", "workspace.write"], optional: []}},
    files: {"index.mjs": 'export function activate(ctx) { ctx.rpc.register("ping", () => "ok"); }'},
  }), /授权配置/);

  console.log("PLUGIN_GRANTS_TESTS_PASSED");
} finally {
  await kernel.dispose();
  await fs.rm(home, {recursive: true, force: true});
}
