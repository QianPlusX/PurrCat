#!/usr/bin/env node
import assert from "node:assert/strict";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {pathToFileURL} from "node:url";
import {PluginKernel} from "../runtime/plugin-kernel.mjs";
import {spawnIsolatedPluginWorker} from "../runtime/plugin-worker-host.mjs";

const pluginId = "local.worker.contract";
const runtime = {id: pluginId, name: "Worker contract", kind: "local", entrypoint: "index.mjs",
  executionTier: "worker-isolated", capabilities: {required: ["rpc", "commands", "ui.slot", "ui.sdui",
    "agent.driver", "provider.translator"], optional: ["services.consume"]}};

async function withHost(test) {
  const home = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-worker-"));
  const kernel = new PluginKernel({home});
  try {
    kernel.registerBuiltin({id: "builtin.owner", name: "Owner", kind: "core",
      capabilities: {required: ["agent.driver"]}}, ctx => {
      ctx.drivers.register({id: "fixture-agent", execute: () => "original"});
    });
    await kernel.boot();
    const apply = (body, manifest = runtime) => kernel.applyPluginSourceUpdate({pluginId, manifest,
      files: {"index.mjs": "export function activate(ctx) {\n" + body + "\n}"}});
    await test(kernel, apply, home);
  } finally {
    await kernel.dispose();
    await fs.rm(home, {recursive: true, force: true});
  }
}

async function registrationRollback(kernel, apply) {
  const good = await apply('ctx.rpc.register("status", () => "stable");');
  assert.equal(good.ok, true, good.error);
  const bad = await apply(`
    ctx.rpc.register("status", () => "candidate");
    ctx.commands.register("temporary");
    ctx.ui.registerSlot({id: "wrong", slot: "bad.slot"});
    ctx.commands.register("later");`);
  assert.equal(bad.ok, false, "the host rejected a registration but the update was accepted");
  assert.match(bad.error, /bad.slot/);
  assert.equal(bad.rolledBack, true);
  assert.equal((await kernel.invokeRpc("plugin." + pluginId + ".status")).result, "stable");
  assert.equal(kernel.commands.size, 0);
}

async function invalidHandlers(kernel, apply) {
  for (const [body, message] of [
    ['ctx.rpc.register("empty");', /RPC/],
    ['ctx.ui.registerSurface({id: "empty"});', /render/],
    ['ctx.providers.registerTranslator({id: "empty"});', /toUpstream/],
  ]) {
    const result = await apply(body);
    assert.equal(result.ok, false, body);
    assert.match(result.error, message);
    assert.equal(kernel.rpcs.size + kernel.surfaces.size + kernel.translators.size, 0);
  }
}

async function preserveDriverOwner(kernel, apply) {
  for (const executionTier of ["worker-isolated", "trusted-in-process"]) {
    const result = await apply('ctx.drivers.register({id: "fixture-agent", execute: () => "new"});',
      {...runtime, executionTier});
    assert.equal(result.ok, false, executionTier + " replaced another plugin's driver");
    assert.match(result.error, /fixture-agent/);
    assert.equal((await kernel.invokePluginDriver({driverId: "fixture-agent"})).text, "original");
  }
}

async function optionalResponse(kernel, apply) {
  const installed = await apply(`
    ctx.providers.registerTranslator({id: "one-way", toUpstream: req => ({body: req})});
    ctx.rpc.register("grants", () => ({storage: !!ctx.storage, workspace: !!ctx.workspace, services: !!ctx.services}));`);
  assert.equal(installed.ok, true, installed.error);
  const args = {translatorId: "one-way", request: {id: 7}, response: {id: 9}};
  assert.deepEqual(await kernel.translateProviderRequest(args), {body: args.request});
  assert.deepEqual(await kernel.translateProviderResponse(args), args.response);
  assert.deepEqual((await kernel.invokeRpc("plugin." + pluginId + ".grants")).result,
    {storage: false, workspace: false, services: false});
}

async function distinctSlots(kernel, apply) {
  const installed = await apply(`
    for (const name of ["first", "second"]) {
      ctx.ui.registerSlot({slot: "home.banner", label: name, render: () => ({nodes: [{type: "text", text: name}]})});
    }`);
  assert.equal(installed.ok, true, installed.error);
  assert.equal(kernel.uiSlots.size, 2);
  for (const {id, label} of kernel.uiSlots.values()) {
    const rendered = await kernel.renderSlot({pluginId, slotId: id});
    assert.equal(rendered.nodes[0].text, label);
  }
}

async function cleanupDuringUnload(kernel, apply) {
  const installed = await apply(`
    ctx.commands.register("valid");
    ctx.effect(() => ctx.commands.register("late"));
    ctx.drivers.register({id: "active-run", execute: ({signal, emitChunk}) => new Promise(resolve => {
      signal.addEventListener("abort", () => { ctx.log.info("received-cancel"); resolve("cancelled"); }, {once: true});
      emitChunk("running");
    })});`);
  assert.equal(installed.ok, true, installed.error);
  const started = Promise.withResolvers();
  const result = kernel.invokePluginDriver({driverId: "active-run", onEvent: started.resolve})
    .catch(error => ({error: error.message}));
  assert.equal((await Promise.race([started.promise, result])).text, "running");
  await kernel.deactivate(pluginId);
  assert.equal((await result).stopReason, "cancelled");
  assert.equal(kernel.commands.size, 0, "plugin re-registered during disposal");
  assert.equal(kernel.activeDriverRuns.size, 0);
  assert(kernel.records.get(pluginId).logs.some(log => log.message === "received-cancel"));
}

async function listenerFailure(kernel, apply) {
  const installed = await apply(`
    ctx.settings.onChange(async () => { throw new Error("listener failed"); });
    ctx.rpc.register("mode", () => ctx.settings.get().mode);`);
  assert.equal(installed.ok, true, installed.error);
  await kernel.updateSettings(pluginId, {mode: "new"});
  assert.equal((await kernel.invokeRpc("plugin." + pluginId + ".mode")).result, "new");
  assert(kernel.records.get(pluginId).logs.some(entry => entry.message.includes("listener failed")));
}

async function unresponsiveCancellation(kernel, apply, home) {
  const file = path.join(home, "driver.mjs");
  await fs.writeFile(file, `export function activate(ctx) {
    ctx.drivers.register({id: "pending", execute: async ({emitChunk}) => {
      emitChunk("started");
      return new Promise(() => {});
    }});
  }`);
  const crashes = [];
  const handle = spawnIsolatedPluginWorker({pluginId, entryUrl: pathToFileURL(file).href,
    grantedCapabilities: ["agent.driver"], onCrash: reason => crashes.push(reason)});
  try {
    await handle.invoke("activate");
    const abort = new AbortController();
    const result = await handle.invoke("invokeDriver", {driverId: "pending", ctx: {}}, 250, () => abort.abort(), abort.signal);
    assert.equal(result.stopReason, "cancelled");
    await new Promise(resolve => setTimeout(resolve, 450));
    assert.equal(handle.isDead(), true, "cancel removed hard timeout while driver was still running");
    assert.equal(crashes.length, 1);
    await assert.rejects(handle.invoke("listDriverModels", {driverId: "pending"}), /终止/);
  } finally {
    await handle.terminate();
  }
}

async function cooperativeDriver(kernel, apply, home) {
  const file = path.join(home, "cooperative.mjs");
  await fs.writeFile(file, `export function activate(ctx) {
    ctx.drivers.register({id: "test", execute: async ({signal, emitChunk, prompt}) => {
      emitChunk("started");
      if (prompt === "cancel") await new Promise(resolve => signal.addEventListener("abort", resolve, {once: true}));
      emitChunk("completed");
      return {text: prompt};
    }});
    ctx.effect(() => ctx.log.info("disposed"));
  }`);
  const logs = [];
  const handle = spawnIsolatedPluginWorker({pluginId, entryUrl: pathToFileURL(file).href,
    grantedCapabilities: ["agent.driver"], onLog: (_, message) => logs.push(message)});
  const run = (prompt, listener, signal) =>
    handle.invoke("invokeDriver", {driverId: "test", ctx: {prompt}}, 500, listener, signal);
  try {
    await handle.invoke("activate");
    const abort = new AbortController();
    const events = [];
    const result = await run("cancel", event => { events.push(event.text); abort.abort(); }, abort.signal);
    assert.equal(result.stopReason, "cancelled");
    const next = await run("next", () => { throw new Error("detached stream"); });
    assert.equal(next.text, "next");
    assert.deepEqual(events, ["started"]);
    assert(logs.some(message => message.includes("detached stream")));
    await new Promise(resolve => setTimeout(resolve, 550));
    assert.equal(handle.isDead(), false);
    assert.equal((await run("reuse")).text, "reuse");
  } finally {
    await Promise.all([handle.terminate(), handle.terminate()]);
  }
  assert.equal(logs.filter(entry => entry === "disposed").length, 1);
}

const failures = [];
for (const test of [registrationRollback, invalidHandlers, preserveDriverOwner, optionalResponse,
  distinctSlots, cleanupDuringUnload, listenerFailure, unresponsiveCancellation, cooperativeDriver]) {
  try { await withHost(test); }
  catch (error) { console.error(test.name, error.message); failures.push(error); }
}
if (failures.length) throw new AggregateError(failures, "Plugin runtime regression");
console.log("PLUGIN_RUNTIME_TESTS_PASSED");
