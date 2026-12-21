import {generateKeyPairSync} from "node:crypto";
import {setTimeout as pause} from "node:timers/promises";
import {signPluginBundle} from "../runtime/plugin-market.mjs";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {mkdtemp, mkdir, rm} from "node:fs/promises";
import {tmpdir} from "node:os";
import {join} from "node:path";
import {once} from "node:events";
import assert from "node:assert/strict";
const home = await mkdtemp(join(tmpdir(), "purrcat-rpc-"));
await mkdir(join(home, "workspace"));
const hub = spawn(process.execPath, ["runtime/agent-hub.mjs"], {
  env: {
    HOME: home,
    USERPROFILE: home,
    PATH: process.env.PATH,
    GALIAIS_PLUGIN_CTL_SOCKET: join(home, "ctl.sock"),
  },
  stdio: ["pipe", "pipe", "ignore"],
});
const notifications = [];
const exit = once(hub, "exit");
const queue = new Map();
let seq = 0;
createInterface({input: hub.stdout}).on("line", (line) => {
  if (!line.trim()) return;
  const data = JSON.parse(line);
  if (data.method) notifications.push(data);
  queue.get(data.id)?.(data);
  queue.delete(data.id);
});
const call = (method, params = {}) =>
  new Promise((res, rej) => {
    const id = ++seq;
    const timer = setTimeout(() => rej(Error("timeout " + method)), 15000);
    queue.set(id, (m) => {
      clearTimeout(timer);
      if (m.error) rej(Error(m.error.message));
      else res(m.result);
    });
    hub.stdin.write(JSON.stringify({method, params, id}) + "\n");
  });
try {
  await call("initialize");
  for (const tier of ["worker-isolated", "trusted-in-process", "process-isolated"]) {
    const pluginId = "local.review-" + tier;
    const pkg = {
      manifest: {
        id: pluginId,
        name: "Review",
        version: "1.0.0",
        executionTier: tier,
        entrypoint: "lib/main.mjs",
        capabilities: {required: ["rpc", "ui.sdui"], optional: ["commands"]},
      },
      files: {
        "lib/main.mjs":
          'export function activate(ctx){ctx.rpc.register("hello",p=>({notice:p.text}));ctx.ui.registerSurface({id:"dash",render:()=>({nodes:[{type:"tabs",tabs:[{label:"Test",children:[{type:"chart"}]}]}]})})}',
      },
    };
    const preview = await call("plugins/previewBundle", pkg);
    assert.equal(preview.previous, null);
    const find = (s) => s.plugins.find((p) => p.id === pluginId);
    assert.equal(find(await call("plugins/list")), undefined);
    const initial = await call("plugins/installBundle", {
      ...pkg,
      grantedCapabilities: ["rpc", "ui.sdui"],
      reviewToken: preview.reviewToken,
      expectedGenerationId: preview.expectedGenerationId,
    });
    assert.equal(find(initial).status, "active");
    assert(!find(initial).configuredCapabilities.includes("commands"));
    const options = {pluginId, expectedGenerationId: initial.generationId};
    assert.equal((await call("plugins/renderSurface", {...options, surfaceId: "dash"})).nodes[0].type, "tabs");
    const req = {...options, method: "hello", params: {text: "OK"}};
    assert.equal((await call("plugins/invokeRpc", req)).notice, "OK");
    assert.equal((await call("plugins/updateSettings", {...options, settings: {sample: true}})).ok, true);
    const denied = await call("plugins/updateGrants", {...options, grantedCapabilities: ["ui.sdui"]});
    assert.equal(find(denied).status, "incompatible");
    await assert.rejects(call("plugins/invokeRpc", req), /变化/);
    assert.deepEqual((await call("plugins/exportBundle", {pluginId})).payload.files, pkg.files);
    assert.equal(find(await call("plugins/removeLocal", {pluginId})), undefined);
    console.log(tier, "HUB_SMOKE_PASSED");
  }

  const list = () => call("plugins/list");
  const control = (action, params) => call("hostControl/call", {action, params});
  const rpc = async (pluginId, method, params = {}) =>
    call("plugins/invokeRpc", {
      pluginId,
      method,
      params,
      expectedGenerationId: (await list()).generationId,
    });
  async function until(what, get) {
    const end = Date.now() + 7000;
    do {
      const result = await get();
      if (result) return result;
      await pause(20);
    } while (Date.now() < end);
    assert.fail("等待超时 " + what);
  }
  const install = async (bundle) => {
    const review = await call("plugins/previewBundle", bundle);
    const options = {
      ...bundle,
      expectedGenerationId: review.expectedGenerationId,
      reviewToken: review.reviewToken,
      grantedCapabilities: review.manifest.capabilities.required,
    };
    return call("plugins/installBundle", options);
  };
  const pack = (id, tier, required, code, more = {}) => ({
    manifest: {
      id,
      name: id,
      version: "1.0.0",
      executionTier: tier,
      entrypoint: "index.mjs",
      capabilities: {required},
      ...more,
    },
    files: {"index.mjs": "export function activate(ctx) {\n" + code + "\n}"},
  });
  const caller = "demo.caller",
    server = "demo.server";
  const service = pack(
    server,
    "process-isolated",
    ["rpc", "bridge.provide", "events.observe", "bot.observe"],
    [
      "let last, bot, sessions = 0;",
      'ctx.events.observe("bot.completed", data => { bot = data; });',
      'ctx.events.observe("session.started", () => { sessions++; });',
      'ctx.bridge.provide("double", (v, meta) => ({result:v.data.n * 2, from:meta.callerId}));',
      'ctx.bridge.provide("save", v => { last = v; });',
      'ctx.rpc.register("value", () => ({last, bot, sessions}));',
    ].join("\n"),
    {bridgeClients: [caller]},
  );
  const user = pack(
    caller,
    "worker-isolated",
    ["rpc", "events.observe", "events.publish", "bridge.call"],
    [
      'ctx.rpc.register("publish", data => ctx.events.publish("ping", data));',
      'ctx.rpc.register("double", data => ctx.bridge.call("demo.server","double", {data}));',
    ].join("\n"),
    {
      bridgeTargets: [server],
      flows: [
        {
          when: "plugin:demo.caller:ping",
          steps: [
            {pluginId: server, name: "double"},
            {pluginId: server, name: "save"},
          ],
        },
      ],
    },
  );
  const bad = structuredClone(user);
  bad.manifest.flows[0].steps[0].pluginId = "other";
  await assert.rejects(call("plugins/previewBundle", bad), /流程/);
  await assert.rejects(
    call("plugins/previewBundle", {...user, manifest: {...user.manifest, executionTier: "typo"}}),
    /运行|executionTier/,
  );
  await assert.rejects(call("plugins/previewBundle", {payload: user, signature: {}}), /签名/);
  const unsafeBot = pack(
    "demo.unsafe",
    "process-isolated",
    ["agent.driver", "bot.driver", "workspace.write"],
    "",
  );
  await assert.rejects(call("plugins/previewBundle", unsafeBot), /Bot 驱动/);
  await install(service);
  await install(user);
  assert.deepEqual(await rpc(caller, "double", {n: 6}), {result: 12, from: caller});
  await rpc(caller, "publish", {n: 21});
  const saved = await until("两步流程", async () => (await rpc(server, "value")).last);
  assert.deepEqual(saved, {result: 42, from: caller});
  const metrics = await call("plugins/metrics", {pluginId: server});
  assert(metrics.calls >= 4 && metrics.recent.some((m) => m.operation === "bridge.save"));
  assert.deepEqual(metrics.endpoints.sort(), ["double", "save"]);
  assert.equal((await control("metrics", {pluginId: server})).data.calls, metrics.calls);
  const attacker = structuredClone(user);
  attacker.manifest.id = "demo.noclient";
  await install(attacker);
  await assert.rejects(rpc(attacker.manifest.id, "double", {n: 3}), /双方许可/);
  await assert.rejects(rpc(caller, "double", {n: 1, large: "x".repeat(66000)}), /64 KB/);
  const gen = (await list()).generationId;
  await call("plugins/updateGrants", {
    pluginId: server,
    grantedCapabilities: ["rpc"],
    expectedGenerationId: gen,
  });
  await assert.rejects(rpc(caller, "double", {n: 1}), /停用|重载|许可|服务/);
  for (const op of ["readSource", "rollbackSnapshot", "applySource"]) {
    await assert.rejects(call("plugins/" + op, {pluginId: caller, expectedGenerationId: gen, ...user}), /变化/);
  }
  await call("plugins/updateGrants", {
    pluginId: server,
    grantedCapabilities: service.manifest.capabilities.required,
  });
  const latest = await list();
  await call("plugins/botEvent", {
    phase: "completed",
    mode: "RELAY",
    pass: 1,
    engineId: "codex",
    expectedGenerationId: latest.generationId,
    text: "private",
    cwd: "private",
    account: "private",
  });
  const meta = await until("Bot 元事件", async () => (await rpc(server, "value")).bot);
  assert.deepEqual(meta, {phase: "completed", mode: "RELAY", pass: 1, engineId: "codex"});
  await assert.rejects(
    call("plugins/botEvent", {phase: "notValid", expectedGenerationId: latest.generationId, engineId: "codex"}),
    /事件/,
  );
  console.log("BRIDGE_FLOW_AND_GRANTS_PASSED");

  const owner = "demo.text";
  const signed = signPluginBundle(
    generateKeyPairSync("ed25519").privateKey,
    pack(
      owner,
      "process-isolated",
      ["agent.driver", "bot.driver"],
      [
        'ctx.drivers.register({id:"demo.count", name:"Count", listModels:()=>["words"],',
        'execute({prompt}) { return {text:"characters="+prompt.length}; }});',
      ].join("\n"),
    ),
  );
  const before = await call("plugins/previewBundle", signed);
  assert.equal(before.trusted, false);
  await assert.rejects(install(signed), /信任|来源/);
  const origin = await call("plugins/market/inspect", {catalog: signed});
  await call("plugins/market/subscribe", {
    catalog: signed,
    fingerprint: origin.fingerprint,
    sourceFingerprint: origin.sourceFingerprint,
  });
  const installed = await install(signed);
  const driver = installed.drivers.find((d) => d.pluginId === owner);
  assert(driver.botBinding.startsWith(owner + ":"));
  const bot = {
    agentId: driver.id,
    botBinding: driver.botBinding,
    botSession: true,
    mode: "plan",
    allowDelegation: false,
  };
  assert.deepEqual(
    (await call("plugins/driverModels", {driverId: driver.id, botBinding: bot.botBinding})).models,
    ["words"],
  );
  await assert.rejects(call("sessions/create", {...bot, botBinding: "fake"}), /驱动/);
  await assert.rejects(call("sessions/create", {...bot, allowDelegation: true}), /只读/);
  await assert.rejects(call("sessions/create", {...bot, provider: {id: "no"}}), /只读/);
  const {session} = await call("sessions/create", bot);
  const prompt = {agentId: driver.id, sessionId: session.id, text: "private"};
  await call("sessions/prompt", prompt);
  const completed = await until("Bot 回合", () =>
    notifications.find((x) => x.method === "sessions/completed" && x.params.sessionId === session.id),
  );
  assert(JSON.stringify(completed).includes("characters=7"));
  assert.equal((await rpc(server, "value")).sessions, 0);
  const source = await call("plugins/readSource", {pluginId: owner});
  const changed = await call("plugins/applySource", {
    pluginId: owner,
    manifest: source.manifest,
    files: {"index.mjs": source.files["index.mjs"] + "\n// revision"},
    expectedGenerationId: source.generationId,
  });
  assert(changed.ok);
  assert.notEqual((await list()).drivers.find((d) => d.id === driver.id).botBinding, bot.botBinding);
  await assert.rejects(call("sessions/prompt", prompt), /驱动已变化/);
  await assert.rejects(
    call("plugins/invokeDriver", {driverId: driver.id, botBinding: bot.botBinding, prompt: "never"}),
    /驱动已变化/,
  );
  await call("plugins/removeLocal", {pluginId: owner});
  assert.equal(
    (await list()).drivers.find((d) => d.pluginId === owner),
    undefined,
  );
  await assert.rejects(call("plugins/market/policy", {pluginId: owner, enabled: true}), /签名/);
  console.log("SIGNED_BOT_TURN_PASSED");

  const template = await call("plugins/createLocal", {id: "example.todo", name: "收集", template: "bot"});
  const tpl = template.drivers.find((d) => d.pluginId === "example.todo");
  assert(tpl.botBinding);
  const result = await call("plugins/invokeDriver", {
    driverId: tpl.id,
    botBinding: tpl.botBinding,
    model: "tasks",
    prompt: "Hello\nTODO plan\n- [ ] next",
  });
  assert.equal(result.text, "TODO plan\n- [ ] next");
  const created = await control("scaffold", {
    id: "example.counter",
    name: "计数",
    template: "flow",
    executionTier: "process-isolated",
  });
  assert.equal(created.data.plugin.executionTier, "process-isolated");
  const flow = await list();
  const session2 = (await call("sessions/create", {agentId: tpl.id, mode: "default"})).session;
  await call("sessions/prompt", {agentId: tpl.id, sessionId: session2.id, text: "one"});
  await until("会话流程", async () =>
    (await call("plugins/metrics", {pluginId: "example.counter"})).recent.some(
      (m) => m.operation === "flow.session.completed" && m.ok,
    ),
  );
  const result2 = await call("plugins/runCommand", {
    pluginId: "example.counter",
    command: "counter",
    expectedGenerationId: flow.generationId,
  });
  assert(JSON.stringify(result2).includes("已完成 1 个回合"));
  console.log("PLUGIN_PLATFORM_TESTS_PASSED");
} finally {
  hub.stdin.end();
  hub.kill("SIGTERM");
  const stop = setTimeout(() => hub.kill("SIGKILL"), 2000);
  await exit;
  clearTimeout(stop);
  await rm(home, {recursive: true, force: true});
}
