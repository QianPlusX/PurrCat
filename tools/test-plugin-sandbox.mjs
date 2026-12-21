#!/usr/bin/env node
import assert from "node:assert/strict";
import {execFile, spawnSync} from "node:child_process";
import {createHash} from "node:crypto";
import fs from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {setTimeout as delay} from "node:timers/promises";
import {fileURLToPath, pathToFileURL} from "node:url";
import {promisify} from "node:util";
import {PluginKernel, negotiateCapabilities} from "../runtime/plugin-kernel.mjs";
import {spawnIsolatedPluginWorker} from "../runtime/plugin-worker-host.mjs";

const exec = promisify(execFile);
const runtime = fileURLToPath(new URL("../runtime/", import.meta.url));
const pluginId = "local.process.contract";
const executionTier = "process-isolated";
const manifest = {id: pluginId, kind: "local", name: "Sandbox fixture", entrypoint: "index.mjs",
  executionTier, capabilities: {required: ["rpc"], optional: ["services.consume", "deps.npm"]}};

async function isolated(test) {
  const home = await fs.mkdtemp(path.join(os.tmpdir(), "purrcat-plugin-test-"));
  try { await test(home); }
  finally { await fs.rm(home, {recursive: true, force: true}); }
}

async function nativeFilter(home) {
  const guard = path.join(home, "guard.node");
  await exec("/usr/bin/cc", ["-O2", "-Wall", "-Werror", "-fPIC", "-shared", "-nostdlib",
    "-Wl,-z,relro,-z,now", "-o", guard, path.join(runtime, "plugin-sandbox.c")], {cwd: home});
  const forbidden = path.join(home, "forbidden");
  // Check the actual kernel restrictions independently of the JS module loader.
  // Initialize the libuv pool first to prove existing threads are also confined.
  const probe = `
    delete process.env.LD_PRELOAD;
    const fs = require("node:fs"), net = require("node:net");
    const {spawnSync} = require("node:child_process");
    const output = process.stdout;
    async function code(run) {
      try { await run(); return "allowed"; } catch (err) { return err.code; }
    }
    (async () => {
      await fs.promises.readFile("/dev/null");
      const rings = fs.readdirSync("/proc/self/fd").filter(fd => {
        try { return fs.readlinkSync("/proc/self/fd/" + fd).includes("io_uring"); }
        catch (err) { if (err.code !== "ENOENT") throw err; return false; }
      });
      const guard = {exports: {}};
      process.dlopen(guard, "/proc/self/fd/3");
      fs.closeSync(3);
      const results = {
        rings, active: guard.exports, unprivileged: process.getuid() !== 0 && process.geteuid() !== 0,
        read: await code(() => fs.readFileSync("/dev/null")),
        pool: await code(() => fs.promises.readFile("/dev/null")),
        write: await code(() => fs.writeFileSync(process.argv[1], "unexpected")),
        spawn: spawnSync(process.execPath, ["--version"]).error?.code,
        socket: await code(() => new Promise((resolve, reject) => {
          const socket = new net.Socket();
          socket.once("error", reject).connect(1, "127.0.0.1", () => { socket.destroy(); resolve(); });
        })),
      };
      output.write(JSON.stringify(results));
    })();`;
  const file = await fs.open(guard);
  try {
    const result = spawnSync(process.execPath, ["--jitless", "-e", probe, forbidden], {
      cwd: home, env: {HOME: home, UV_THREADPOOL_SIZE: "2", UV_USE_IO_URING: "0", LD_PRELOAD: "/proc/self/fd/3"},
      stdio: ["ignore", "pipe", "pipe", file.fd], timeout: 5000, encoding: "utf8",
    });
    assert.equal(result.status, 0, result.stderr || result.error?.message);
    assert.deepEqual(JSON.parse(result.stdout), {rings: [], active: true, unprivileged: true, read: "EPERM",
      pool: "EPERM", write: "EPERM", spawn: "EPERM", socket: "EPERM"});
  } finally { await file.close(); }
  await assert.rejects(exec(process.execPath, ["-e", 'require(process.argv[1])', guard], {
    cwd: home, env: {HOME: home}, timeout: 5000,
  }), /io_uring startup guard/);
  await assert.rejects(fs.stat(forbidden), {code: "ENOENT"});
}

async function withPlugin(home, files, options, test, spawn = spawnIsolatedPluginWorker) {
  const pluginRoot = path.join(home, "plugin");
  for (const [name, source] of Object.entries(files)) {
    const file = path.join(pluginRoot, name);
    await fs.mkdir(path.dirname(file), {recursive: true});
    await fs.writeFile(file, source);
  }
  const entryUrl = pathToFileURL(path.join(pluginRoot, "index.mjs")).href + "?gen=1";
  const handle = spawn({pluginId, pluginRoot, entryUrl, executionTier,
    hostInfo: {hostId: "test", home, secret: "private"}, grantedCapabilities: ["rpc"], ...options});
  try { await test(handle); }
  finally { await handle.terminate(); }
}

async function processSdk(home) {
  const files = {
    "lib/value.js": "export const value = 42;",
    "index.mjs": `import {value} from "./lib/value.js";
      export function activate(ctx) {
        ctx.rpc.register("status", async () => {
          const [first, second] = await Promise.all([import("./lib/lazy.mjs"), import("./lib/lazy.mjs")]);
          const extra = first.extra + second.extra;
          return {
            tier: ctx.host.executionTier, id: ctx.host.hostId, value, extra, mode: ctx.settings.get().mode,
            hidden: [typeof process, typeof require, typeof fetch, typeof ctx.host.home, typeof ctx.host.secret,
              typeof ctx.events.observe, typeof ctx.workspace.writeText, typeof ctx.storage],
          };
        });
        ctx.bridge.provide("hello", async (data, {callerId}) => {
          const result = await ctx.bridge.call("local.peer", "reply", data);
          await ctx.events.publish("hello", {callerId});
          return {result, callerId, text: await ctx.workspace.readText("note.txt")};
        });
      }`,
    "lib/lazy.mjs": "export const extra = 7;",
  };
  const registrations = [], calls = [];
  let digest;
  await withPlugin(home, files, {
    grantedCapabilities: ["rpc", "events.publish", "bridge.call", "bridge.provide", "workspace.read"],
    onSourceDigest: value => { digest = value; },
    onRegister: (kind, spec) => registrations.push([kind, spec]),
    onHostCall: (op, payload) => {
      calls.push([op, payload]);
      return op === "bridge.call" ? "answer" : "granted text";
    },
  }, async handle => {
    await handle.invoke("activate");
    const sources = Object.entries(files).sort(([a], [b]) => a < b ? -1 : 1);
    assert.equal(digest, createHash("sha256").update(JSON.stringify(["index.mjs", sources])).digest("hex"));
    assert.deepEqual(registrations, [
      ["rpc", {method: "status", hasHandler: true}], ["bridge", {name: "hello", hasHandler: true}],
    ]);
    await handle.invoke("updateSettings", {settings: {mode: "new"}});
    await delay(300);
    assert.deepEqual(await handle.invoke("invokeRpc", {method: "status"}), {
      tier: executionTier, id: "test", value: 42, extra: 14, mode: "new", hidden: Array(8).fill("undefined"),
    });
    assert.deepEqual(await handle.invoke("bridgeCall", {name: "hello", callerId: "local.caller", data: 3}),
      {result: "answer", callerId: "local.caller", text: "granted text"});
    assert.deepEqual(calls, [
      ["bridge.call", {pluginId: "local.peer", name: "reply", data: 3}],
      ["events.publish", {topic: "hello", data: {callerId: "local.caller"}}],
      ["workspace.readText", {filePath: "note.txt"}],
    ]);
  });
  files["lib/value.js"] = "export const value = 43;";
  let changed;
  await withPlugin(home, files, {
    grantedCapabilities: ["rpc", "bridge.provide"], onSourceDigest: value => { changed = value; },
  }, async handle => {
    await handle.invoke("activate");
    assert.match(changed, /^[0-9a-f]{64}$/);
    assert.notEqual(changed, digest);
  });
}

async function deniedImports(home) {
  for (const name of ["node:fs", "node:net", "../escape.mjs", "/other.js", "data:text/javascript,void%200"]) {
    await withPlugin(home, {"index.mjs": `import ${JSON.stringify(name)};`}, {}, async handle => {
      await assert.rejects(handle.invoke("activate"), /相对导入|路径越界/);
    });
  }
  await fs.writeFile(path.join(home, "outside.mjs"), "export const outside = true");
  const link = path.join(home, "plugin", "link.mjs");
  await fs.symlink("../outside.mjs", link);
  const source = {"index.mjs": 'import "./link.mjs";'};
  await withPlugin(home, source, {}, async handle => {
    await assert.rejects(handle.invoke("activate"), /符号链接/);
  });
  await fs.unlink(link);
  await fs.link(path.join(home, "outside.mjs"), link);
  await withPlugin(home, source, {}, async handle => {
    await assert.rejects(handle.invoke("activate"), /模块路径无效/);
  });
}

async function unavailableGuard(home) {
  for (const file of ["plugin-worker-host.mjs", "plugin-sandbox.mjs"]) {
    await fs.copyFile(path.join(runtime, file), path.join(home, file));
  }
  const guard = path.join(home, `plugin-sandbox-${process.arch}.node`);
  await fs.writeFile(guard, "damaged");
  const {spawnIsolatedPluginWorker: spawn} = await import(pathToFileURL(path.join(home, "plugin-worker-host.mjs")).href);
  const logs = [];
  const launch = test => withPlugin(home, {"index.mjs": 'export function activate(ctx) { ctx.log.info("ran"); }'},
    {onLog: (_, message) => logs.push(message)}, test, spawn);
  await launch(async handle => {
    await assert.rejects(handle.invoke("activate"), /隔离启动失败/);
    assert.equal(handle.isDead(), true);
    assert.deepEqual(logs, []);
  });
  // A component that merely reports success must not receive any plugin code.
  const fake = path.join(home, "inactive.c");
  await fs.writeFile(fake, `
    extern int napi_get_boolean(void *, _Bool, void **);
    void *napi_register_module_v1(void *env, void *unused) {
      void *value = 0; napi_get_boolean(env, 1, &value); return value;
    }
  `);
  const build = file => exec("/usr/bin/cc", ["-O2", "-shared", "-fPIC", "-nostdlib", "-o", guard, file], {cwd: home});
  await build(fake);
  await launch(async handle => {
    await assert.rejects(handle.invoke("activate"), /系统隔离/);
    assert.equal(handle.isDead(), true);
    assert.deepEqual(logs, []);
  });
  await build(path.join(runtime, "plugin-sandbox.c"));
  await launch(async handle => {
    await handle.invoke("activate");
    assert.deepEqual(logs, ["ran"]);
  });
}

async function forgedMessages(home) {
  // A normal Worker can access its parent port directly. The parent must still
  // enforce the very same grant table used for process-isolated plugins.
  const files = {"index.mjs": `import {parentPort} from "node:worker_threads";
    export async function activate(ctx) {
      parentPort.postMessage({type: "log", message: {toString: "forged"}});
      for (const op of ["workspace.writeText", "bridge.call", "events.publish", "__proto__"]) {
        const response = new Promise(resolve => {
          const receive = msg => {
            if (msg.type === "hostReply" && msg.id === op) {
              parentPort.off("message", receive);
              resolve(msg);
            }
          };
          parentPort.on("message", receive);
        });
        parentPort.postMessage({type: "hostCall", id: op, op, payload: {pluginId: "forged"}});
        if ((await response).ok) throw Error("raw host call accepted");
      }
      parentPort.postMessage({type: "register", kind: "bridge", spec: {name: "forged", hasHandler: true}});
      parentPort.postMessage({type: "register", kind: "driver", spec: {id: "fake", builtin: true}});
    }`};
  let calls = 0;
  await withPlugin(home, files, {executionTier: "worker-isolated", grantedCapabilities: ["workspace.read", "agent.driver"],
    onLog: (_, message) => { String(message); },
    onHostCall: () => { calls++; }, onRegister: () => { calls++; }}, async handle => {
    await assert.rejects(handle.invoke("activate"), /bridge\.provide/);
    assert.equal(calls, 0);
  });
  files["index.mjs"] = 'export function activate() { setTimeout(() => { throw {toString: "fake"}; }, 10); }';
  const crash = Promise.withResolvers();
  await withPlugin(home, files, {executionTier: "worker-isolated", onCrash: crash.resolve}, async handle => {
    await handle.invoke("activate");
    assert.match(await crash.promise, /未知异常/);
    assert.equal(handle.isDead(), true);
  });
}

async function forcedStop(home) {
  const files = {"index.mjs": `export function activate(ctx) {
    ctx.drivers.register({id: "stall", execute({emitChunk}) { emitChunk("ready"); while (true) {} }});
  }`};
  await withPlugin(home, files, {grantedCapabilities: ["agent.driver"]}, async handle => {
    await handle.invoke("activate");
    const ready = Promise.withResolvers();
    const running = handle.invoke("invokeDriver", {driverId: "stall", ctx: {}}, 4000, ready.resolve);
    assert.equal((await ready.promise).text, "ready");
    const stopping = handle.terminate();
    assert.equal((await running).stopReason, "cancelled");
    await stopping;
    assert.equal(handle.isDead(), true);
    await assert.rejects(handle.invoke("activate"), /终止/);
  });
}

async function kernelRollback(home) {
  const kernel = new PluginKernel({home});
  try {
    await kernel.boot();
    const grants = negotiateCapabilities(manifest);
    assert.deepEqual(grants.degradedOptional.map(item => item.capability), ["services.consume", "deps.npm"]);
    const apply = source => kernel.applyPluginSourceUpdate({pluginId, manifest, files: {"index.mjs": source}});
    const status = () => kernel.invokeRpc("plugin." + pluginId + ".status");
    const good = await apply('export function activate(ctx) { ctx.rpc.register("status", () => ctx.host.executionTier); }');
    assert.equal(good.ok, true, good.error);
    assert.equal((await status()).result, executionTier);
    const failed = await apply('export function activate() { throw new Error("bad candidate"); }');
    assert.equal(failed.ok, false);
    assert.match(failed.error, /bad candidate/);
    assert.equal(failed.rolledBack, true);
    assert.equal((await status()).result, executionTier);

    const workspace = path.join(home, "workspace");
    const note = path.join(workspace, "note.txt");
    const outside = path.join(home, "private.txt");
    await fs.mkdir(workspace, {recursive: true});
    await fs.writeFile(note, "workspace value");
    await fs.writeFile(outside, "not shared");
    await fs.symlink(outside, path.join(workspace, "link"));
    const installed = await kernel.applyPluginSourceUpdate({
      pluginId, manifest: {...manifest, capabilities: {required: ["rpc", "workspace.read", "storage.local"]}},
      files: {"index.mjs": `export function activate(ctx) {
        ctx.rpc.register("copy", async ({file}) => {
          await ctx.storage.set("note", await ctx.workspace.readText(file));
          return {value: await ctx.storage.get("note"), write: typeof ctx.workspace.writeText};
        });
      }`},
    });
    assert.equal(installed.ok, true, installed.error);
    const copy = file => kernel.invokeRpc("plugin." + pluginId + ".copy", {file});
    assert.deepEqual((await copy(note)).result, {value: "workspace value", write: "undefined"});
    await assert.rejects(copy(outside), /工作区/);
    await assert.rejects(copy(path.join(workspace, "link")), /工作区/);
    assert.equal(await fs.readFile(outside, "utf8"), "not shared");
  } finally {
    await kernel.dispose();
  }
}

for (const test of [nativeFilter, processSdk, deniedImports, unavailableGuard, forgedMessages, forcedStop, kernelRollback]) {
  await isolated(test);
}
console.log("PLUGIN_SANDBOX_TESTS_PASSED");
