// 工作线程与系统隔离进程共享插件 SDK、权限校验和调用生命周期。
import {Worker, isMainThread, parentPort as workerPort, workerData} from "node:worker_threads";
import {randomUUID} from "node:crypto";
import {spawnSandbox} from "./plugin-sandbox.mjs";

const DEFAULT_CALL_TIMEOUT_MS = 15_000;

// A worker may throw any structured-clone value, including an object with a
// non-callable toString. Do not coerce such a value on the hub's event loop.
function errorText(error) {
  try {
    if (typeof error === "string") return error.slice(0, 2000);
    if (typeof error?.message === "string") return error.message.slice(0, 2000);
  } catch {}
  return "插件抛出未知异常";
}

if (!isMainThread) runWorkerRuntime(workerData);

export function runWorkerRuntime(init, parentPort = workerPort, loadEntry = url => import(url)) {
  const {pluginId, entryUrl, hostInfo, grantedCapabilities, settings: initialSettings} = init;
  const granted = new Set(grantedCapabilities || []);
  let currentSettings = {...(initialSettings || {})};
  const settingsListeners = new Set();
  const effects = [];
  const commands = new Map();
  const panels = new Map();
  const surfaces = new Map();
  const slots = new Map();
  const rpcs = new Map();
  const bridges = new Map();
  const drivers = new Map();
  const translators = new Map();

  const pendingHostCalls = new Map();
  function callHost(op, payload = {}) {
    return new Promise((resolve, reject) => {
      const id = randomUUID();
      parentPort.postMessage({type: "hostCall", id, op, payload});
      pendingHostCalls.set(id, {resolve, reject});
    });
  }

  function registerEffect(fn, label = "cleanup") {
    if (typeof fn === "function") effects.push({fn, label});
  }

  const abortController = new AbortController();
  const ctx = {
    host: Object.freeze({...hostInfo, executionTier: init.executionTier}),
    pluginId,
    signal: abortController.signal,
    log: Object.freeze({
      info: msg => parentPort.postMessage({type: "log", level: "info", message: String(msg ?? "")}),
      warn: msg => parentPort.postMessage({type: "log", level: "warn", message: String(msg ?? "")}),
      error: msg => parentPort.postMessage({type: "log", level: "error", message: String(msg ?? "")}),
    }),
    effect: registerEffect,
    settings: Object.freeze({
      get: () => ({...currentSettings}),
      onChange: fn => {
        if (typeof fn !== "function") return () => {};
        settingsListeners.add(fn);
        const off = () => settingsListeners.delete(fn);
        registerEffect(off, "settings.onChange");
        return off;
      },
    }),
  };

  if (granted.has("storage.local")) {
    ctx.storage = Object.freeze({
      get: key => callHost("storage.get", {key}),
      set: (key, value) => callHost("storage.set", {key, value}),
      delete: key => callHost("storage.delete", {key}),
      list: () => callHost("storage.list", {}),
    });
  }

  if (granted.has("workspace.read") || granted.has("workspace.write")) {
    const ws = {};
    if (granted.has("workspace.read")) {
      ws.readDir = targetDir => callHost("workspace.readDir", {targetDir});
      ws.readText = (filePath, maxBytes) => callHost("workspace.readText", {filePath, maxBytes});
    }
    if (granted.has("workspace.write")) {
      ws.writeText = (filePath, text) => callHost("workspace.writeText", {filePath, text});
    }
    ctx.workspace = Object.freeze(ws);
  }

  if (granted.has("commands")) {
    ctx.commands = Object.freeze({
      register(name, spec = {}) {
        const clean = String(name || "").replace(/^\/+/, "").trim();
        commands.set(clean, spec);
        parentPort.postMessage({
          type: "register",
          kind: "command",
          spec: {name: clean, description: String(spec.description || ""), promptTemplate: spec.promptTemplate || null, hasHandler: typeof spec.handler === "function"},
        });
      },
    });
  }

  if (granted.has("ui.panel")) {
    ctx.panels = Object.freeze({
      register(spec = {}) {
        const id = String(spec.id || "").trim();
        panels.set(id, spec);
        parentPort.postMessage({
          type: "register",
          kind: "panel",
          spec: {id, title: String(spec.title || id), description: String(spec.description || ""), htmlFile: spec.htmlFile || null, hasRender: typeof spec.render === "function"},
        });
      },
    });
  }

  if (granted.has("ui.composerAction")) {
    ctx.composer = Object.freeze({
      registerAction(spec = {}) {
        parentPort.postMessage({type: "register", kind: "composerAction", spec});
      },
    });
  }

  if (granted.has("ui.sdui") || granted.has("ui.slot")) {
    const uiApi = {};
    if (granted.has("ui.sdui")) {
      uiApi.registerSurface = (spec = {}) => {
        const id = String(spec.id || "").trim();
        surfaces.set(id, spec);
        parentPort.postMessage({
          type: "register",
          kind: "surface",
          spec: {id, title: String(spec.title || id), description: String(spec.description || ""), hasRender: typeof spec.render === "function"},
        });
      };
      uiApi.invalidateSurface = (surfaceId = "") => callHost("ui.invalidateSurface", {surfaceId: String(surfaceId || "")});
    }
    if (granted.has("ui.slot")) {
      uiApi.registerSlot = (spec = {}) => {
        // Both ends must use the same key even when the author omitted the ID.
        const id = String(spec.id || "").trim() || `${spec.slot}-${randomUUID().slice(0, 6)}`;
        slots.set(id, spec);
        parentPort.postMessage({
          type: "register",
          kind: "slot",
          spec: {
            id,
            slot: String(spec.slot || ""),
            priority: Number.isFinite(Number(spec.priority)) ? Number(spec.priority) : 0,
            label: String(spec.label || ""),
            description: String(spec.description || ""),
            badge: String(spec.badge || ""),
            surfaceId: spec.surfaceId || null,
            panelId: spec.panelId || null,
            command: spec.command || null,
            routes: Array.isArray(spec.routes) ? spec.routes.map(String) : [],
            alignment: spec.alignment || "bottomEnd",
            offsetX: Number.isFinite(Number(spec.offsetX)) ? Number(spec.offsetX) : undefined,
            offsetY: Number.isFinite(Number(spec.offsetY)) ? Number(spec.offsetY) : undefined,
            draggable: spec.draggable,
            displayMode: spec.displayMode || "",
            hasRender: typeof spec.render === "function",
          },
        });
      };
    }
    ctx.ui = Object.freeze(uiApi);
  }

  if (granted.has("secrets.local")) {
    ctx.secrets = Object.freeze({
      get: key => callHost("secrets.get", {key}),
      has: key => callHost("secrets.has", {key}),
      set: (key, value) => callHost("secrets.set", {key, value}),
      delete: key => callHost("secrets.delete", {key}),
      listKeys: () => callHost("secrets.listKeys", {}),
    });
  }

  if (granted.has("net.http")) {
    ctx.net = Object.freeze({
      fetch: (url, options = {}) => callHost("net.fetch", {url: String(url || ""), options: options && typeof options === "object" ? options : {}}),
    });
  }

  if (granted.has("llm.invoke")) {
    ctx.llm = Object.freeze({
      complete: (req = {}) => {
        const {signal: _sig, ...plain} = req && typeof req === "object" ? req : {};
        return callHost("llm.complete", plain);
      },
    });
  }

  if (granted.has("rpc")) {
    ctx.rpc = Object.freeze({
      register(method, handler) {
        const clean = String(method || "").trim();
        rpcs.set(clean, handler);
        parentPort.postMessage({type: "register", kind: "rpc", spec: {method: clean, hasHandler: typeof handler === "function"}});
      },
    });
  }

  const hooks = {beforePrompt: new Map(), afterResponse: new Map()};
  const observers = new Map(); // observerId -> fn
  const activeDriverAborts = new Map();
  if (granted.has("hooks.prompt")) {
    ctx.hooks = Object.freeze({
      onBeforePrompt(fn) {
        if (typeof fn !== "function") return () => {};
        const hookId = randomUUID().slice(0, 12);
        hooks.beforePrompt.set(hookId, fn);
        parentPort.postMessage({type: "register", kind: "hook", spec: {stage: "beforePrompt", hookId}});
        return () => {
          if (hooks.beforePrompt.delete(hookId)) {
            parentPort.postMessage({type: "unregister", kind: "hook", spec: {stage: "beforePrompt", hookId}});
          }
        };
      },
      onAfterResponse(fn) {
        if (typeof fn !== "function") return () => {};
        const hookId = randomUUID().slice(0, 12);
        hooks.afterResponse.set(hookId, fn);
        parentPort.postMessage({type: "register", kind: "hook", spec: {stage: "afterResponse", hookId}});
        return () => {
          if (hooks.afterResponse.delete(hookId)) {
            parentPort.postMessage({type: "unregister", kind: "hook", spec: {stage: "afterResponse", hookId}});
          }
        };
      },
    });
  }

  if (granted.has("bridge.provide") || granted.has("bridge.call")) {
    const bridge = {};
    if (granted.has("bridge.provide")) {
      bridge.provide = (name, handler) => {
        const clean = String(name || "").trim();
        bridges.set(clean, handler);
        parentPort.postMessage({type: "register", kind: "bridge", spec: {name: clean, hasHandler: typeof handler === "function"}});
      };
    }
    if (granted.has("bridge.call")) {
      bridge.call = (pluginId, name, data) => callHost("bridge.call", {pluginId, name, data});
    }
    ctx.bridge = Object.freeze(bridge);
  }

  if (granted.has("events.observe") || granted.has("events.publish")) {
    const events = {
      observe(topic, fn) {
        const cleanTopic = String(topic || "").trim();
        if (!cleanTopic || typeof fn !== "function") return () => {};
        const observerId = randomUUID().slice(0, 12);
        observers.set(observerId, fn);
        parentPort.postMessage({type: "register", kind: "observer", spec: {topic: cleanTopic, observerId}});
        const off = () => {
          if (observers.delete(observerId)) {
            parentPort.postMessage({type: "unregister", kind: "observer", spec: {topic: cleanTopic, observerId}});
          }
        };
        registerEffect(off, `observer:${cleanTopic}`);
        return off;
      },
    };
    if (!granted.has("events.observe")) delete events.observe;
    if (granted.has("events.publish")) events.publish = (topic, data) => callHost("events.publish", {topic, data});
    ctx.events = Object.freeze(events);
  }

  if (granted.has("agent.driver")) {
    ctx.drivers = Object.freeze({
      register(spec = {}) {
        const id = String(spec.id || "").trim().toLowerCase();
        drivers.set(id, spec);
        parentPort.postMessage({
          type: "register",
          kind: "driver",
          spec: {
            id, name: String(spec.name || id), protocol: String(spec.protocol || "plugin-driver"),
            builtin: false, description: String(spec.description || ""), executable: typeof spec.execute === "function",
          },
        });
      },
      list: () => [...drivers.entries()].map(([id, spec]) => ({
        pluginId,
        id,
        name: String(spec.name || id),
        protocol: String(spec.protocol || "plugin-driver"),
        builtin: false,
        description: String(spec.description || ""),
        executable: typeof spec.execute === "function",
      })),
    });
  }

  if (granted.has("provider.translator")) {
    ctx.providers = Object.freeze({
      registerTranslator(spec = {}) {
        const id = String(spec.id || "").trim().toLowerCase();
        translators.set(id, spec);
        parentPort.postMessage({
          type: "register",
          kind: "translator",
          spec: {
            id, name: String(spec.name || id), description: String(spec.description || ""),
            baseProtocol: String(spec.baseProtocol || "openai_chat"),
            hasRequest: typeof spec.toUpstream === "function",
            hasResponse: typeof spec.fromUpstream === "function",
            hasChunk: typeof spec.fromUpstreamChunk === "function",
          },
        });
      },
    });
  }

  parentPort.on("message", async msg => {
    if (msg?.type === "cancel") {
      const ac = activeDriverAborts.get(msg.callId);
      if (ac && !ac.signal.aborted) {
        ac.abort(new Error(msg.reason || "用户中断了会话"));
      }
      return;
    }
    if (msg?.type === "hostReply") {
      const waiter = pendingHostCalls.get(msg.id);
      if (!waiter) return;
      pendingHostCalls.delete(msg.id);
      if (msg.ok) waiter.resolve(msg.data);
      else waiter.reject(new Error(msg.error || "Host call failed"));
      return;
    }
    if (msg?.type !== "invoke") return;
    const {id, op, payload} = msg;
    try {
      let data = null;
      if (op === "activate") {
        const mod = await loadEntry(entryUrl);
        const fn = mod.activate || mod.apply || mod.default?.activate || mod.default;
        if (typeof fn === "function") {
          const ret = await Promise.resolve(fn(Object.freeze(ctx)));
          if (typeof ret === "function") registerEffect(ret, "activate-return");
        }
        data = {ok: true};
      } else if (op === "runCommand") {
        const spec = commands.get(payload.command);
        if (!spec) throw new Error(`Worker 未注册命令：${payload.command}`);
        data = typeof spec.handler === "function" ? await Promise.resolve(spec.handler(payload.ctx)) : {kind: "prompt", prompt: spec.promptTemplate || ""};
      } else if (op === "renderPanel") {
        const spec = panels.get(payload.panelId);
        if (!spec || typeof spec.render !== "function") throw new Error(`Worker 未注册面板渲染器：${payload.panelId}`);
        data = await Promise.resolve(spec.render(payload.ctx));
      } else if (op === "renderSurface") {
        const spec = surfaces.get(payload.surfaceId);
        if (!spec || typeof spec.render !== "function") throw new Error(`Worker 未注册原生页面：${payload.surfaceId}`);
        data = await Promise.resolve(spec.render(payload.ctx));
      } else if (op === "renderSlot") {
        const spec = slots.get(payload.slotId);
        if (!spec || typeof spec.render !== "function") throw new Error(`Worker 未注册槽位渲染器：${payload.slotId}`);
        data = await Promise.resolve(spec.render(payload.ctx));
      } else if (op === "invokeRpc") {
        const handler = rpcs.get(payload.method);
        if (typeof handler !== "function") throw new Error(`Worker 未注册 RPC：${payload.method}`);
        data = await Promise.resolve(handler(payload.params || {}));
      } else if (op === "bridgeCall") {
        const handler = bridges.get(payload.name);
        if (typeof handler !== "function") throw new Error(`插件未注册接口：${payload.name}`);
        data = await handler(payload.data, {callerId: payload.callerId});
      } else if (op === "beforePrompt") {
        let text = String(payload.text ?? "");
        const notices = [];
        const targets = payload.hookId
          ? (hooks.beforePrompt.has(payload.hookId) ? [hooks.beforePrompt.get(payload.hookId)] : [])
          : [...hooks.beforePrompt.values()];
        for (const fn of targets) {
          const r = await Promise.resolve(fn({...payload, text}));
          if (r && typeof r === "object") {
            if (typeof r.text === "string") text = r.text;
            if (typeof r.prepend === "string" && r.prepend.trim()) text = `${r.prepend.trim()}\n\n${text}`;
            if (typeof r.append === "string" && r.append.trim()) text = `${text}\n\n${r.append.trim()}`;
            if (typeof r.notice === "string" && r.notice.trim()) notices.push(r.notice.trim());
          }
        }
        data = {text, notices};
      } else if (op === "afterResponse") {
        const notices = [];
        const targets = payload.hookId
          ? (hooks.afterResponse.has(payload.hookId) ? [hooks.afterResponse.get(payload.hookId)] : [])
          : [...hooks.afterResponse.values()];
        for (const fn of targets) {
          const r = await Promise.resolve(fn({...payload}));
          if (r && typeof r.notice === "string" && r.notice.trim()) notices.push(r.notice.trim());
        }
        data = {notices};
      } else if (op === "invokeDriver") {
        const drv = drivers.get(payload.driverId);
        if (!drv || typeof drv.execute !== "function") throw new Error(`Worker 未注册可执行驱动：${payload.driverId}`);
        const callAbort = new AbortController();
        activeDriverAborts.set(id, callAbort);
        const emit = event => {
          if (!callAbort.signal.aborted) parentPort.postMessage({type: "driverEvent", callId: id, event});
        };
        try {
          // The parent resolves cancellation immediately. Reply only when the driver has actually stopped.
          data = await drv.execute({
            ...payload.ctx,
            signal: callAbort.signal,
            emitChunk: text => emit({kind: "chunk", text: String(text ?? "")}),
            emitThought: text => emit({kind: "thought", text: String(text ?? "")}),
            emitTool: tool => emit({kind: "tool", tool}),
            emitPlan: plan => emit({kind: "plan", plan}),
          });
        } finally {
          activeDriverAborts.delete(id);
        }
      } else if (op === "listDriverModels") {
        const drv = drivers.get(payload.driverId);
        data = typeof drv?.listModels === "function" ? await Promise.resolve(drv.listModels()) : [];
      } else if (op === "translateRequest") {
        const tr = translators.get(payload.translatorId);
        if (!tr || typeof tr.toUpstream !== "function") throw new Error(`Worker 未注册协议请求转换器：${payload.translatorId}`);
        data = await Promise.resolve(tr.toUpstream(payload.request, payload.context || {}));
      } else if (op === "translateResponse") {
        const tr = translators.get(payload.translatorId);
        if (!tr || typeof tr.fromUpstream !== "function") throw new Error(`Worker 未注册协议响应转换器：${payload.translatorId}`);
        data = await Promise.resolve(tr.fromUpstream(payload.response, payload.context || {}));
      } else if (op === "translateChunk") {
        const tr = translators.get(payload.translatorId);
        if (!tr || typeof tr.fromUpstreamChunk !== "function") data = payload.chunk;
        else data = await Promise.resolve(tr.fromUpstreamChunk(payload.chunk, payload.context || {}));
      } else if (op === "dispatchEvent") {
        const fn = observers.get(payload.observerId);
        if (typeof fn === "function") {
          await Promise.resolve(fn(payload.event));
        }
        data = {ok: true};
      } else if (op === "updateSettings") {
        currentSettings = {...(payload.settings || {})};
        for (const fn of [...settingsListeners]) {
          try { await fn({...currentSettings}); }
          catch (err) { ctx.log.warn(`配置变更回调异常：${errorText(err)}`); }
        }
        data = {ok: true};
      } else if (op === "dispose") {
        abortController.abort();
        for (const ac of activeDriverAborts.values()) ac.abort(new Error("插件已卸载"));
        for (const item of effects.splice(0).reverse()) { try { await Promise.resolve(item.fn()); } catch {} }
        data = {ok: true};
      } else {
        throw new Error(`未知 Worker 操作：${op}`);
      }
      parentPort.postMessage({type: "invokeReply", id, ok: true, data});
    } catch (err) {
      parentPort.postMessage({type: "invokeReply", id, ok: false, error: errorText(err)});
    }
  });
}

// Treat both ports as untrusted. A plugin can try sending raw messages without
// ever using the SDK. Enforce its negotiated permissions again in the parent.
const REGISTER_CAPABILITY = {
  command: "commands", panel: "ui.panel", composerAction: "ui.composerAction",
  surface: "ui.sdui", slot: "ui.slot", rpc: "rpc", hook: "hooks.prompt",
  observer: "events.observe", driver: "agent.driver", translator: "provider.translator",
  bridge: "bridge.provide",
};
const CALL_CAPABILITY = {
  "storage.get": "storage.local", "storage.set": "storage.local",
  "storage.delete": "storage.local", "storage.list": "storage.local",
  "secrets.get": "secrets.local", "secrets.has": "secrets.local",
  "secrets.set": "secrets.local", "secrets.delete": "secrets.local",
  "secrets.listKeys": "secrets.local",
  "net.fetch": "net.http",
  "llm.complete": "llm.invoke",
  "ui.invalidateSurface": "ui.sdui",
  "workspace.readDir": "workspace.read", "workspace.readText": "workspace.read",
  "workspace.writeText": "workspace.write", "bridge.call": "bridge.call",
  "events.publish": "events.publish",
};

export function spawnIsolatedPluginWorker({pluginId, entryUrl, pluginRoot, executionTier = "worker-isolated",
  hostInfo, grantedCapabilities, settings, onLog, onRegister, onUnregister, onHostCall, onCrash, onSourceDigest}) {
  const grants = new Set(grantedCapabilities || []);
  const init = {pluginId, entryUrl, executionTier, hostInfo, grantedCapabilities: [...grants], settings};
  const isolated = executionTier === "process-isolated";
  if (!isolated && executionTier !== "worker-isolated") throw new Error("未知插件隔离方式");
  const label = isolated ? "隔离进程" : "隔离线程";
  const safeWorkerEnv = {};
  for (const k of ["HOME", "PATH", "LANG", "LC_ALL", "TZ", "TMPDIR", "NODE_ENV"]) {
    if (process.env[k] !== undefined) safeWorkerEnv[k] = process.env[k];
  }
  const worker = isolated ? spawnSandbox(init, pluginRoot, onSourceDigest) : new Worker(new URL(import.meta.url), {
    workerData: init,
    env: safeWorkerEnv,
    resourceLimits: {
      maxOldGenerationSizeMb: 128,
      maxYoungGenerationSizeMb: 32,
      codeRangeSizeMb: 32,
    },
  });
  let dead = false;
  let closing = null;
  let hostCalls = 0;
  const pending = new Map();

  function requireGrant(table, key) {
    if (typeof key !== "string" || !Object.hasOwn(table, key)) throw new Error("未知插件操作");
    if (!grants.has(table[key])) throw new Error(`缺少 ${table[key]} 权限`);
  }

  function failAll(reason) {
    if (dead) return;
    dead = true;
    for (const [, waiter] of pending) {
      clearTimeout(waiter.timer);
      waiter.reject(new Error(reason));
    }
    pending.clear();
    if (!closing && typeof onCrash === "function") onCrash(reason);
  }

  worker.on("message", msg => {
    if (dead) return;
    if (msg?.type === "log") {
      if (typeof msg.message !== "string") return;
      onLog?.(["warn", "error"].includes(msg.level) ? msg.level : "info", msg.message.slice(0, 1000));
    } else if (msg?.type === "register") {
      if (closing) return;
      try {
        requireGrant(REGISTER_CAPABILITY, msg.kind);
        if (!msg.spec || typeof msg.spec !== "object" || Array.isArray(msg.spec)) throw new Error("注册参数无效");
        if (msg.kind === "driver" && msg.spec.builtin) throw new Error("插件无法注册内置驱动");
        onRegister?.(msg.kind, msg.spec);
      } catch (err) {
        const message = `注册 ${typeof msg.kind === "string" ? msg.kind.slice(0, 64) : "未知类型"} 失败：${errorText(err)}`;
        onLog?.("error", message);
        // Registration messages precede the activation reply on this port. Reject it so the
        // kernel can remove partial registrations and restore the last working version.
        for (const call of pending.values()) {
          if (call.op === "activate") call.registrationError ??= new Error(message);
        }
      }
    } else if (msg?.type === "unregister") {
      try {
        if (msg.kind !== "observer" && msg.kind !== "hook") return;
        requireGrant(REGISTER_CAPABILITY, msg.kind);
        onUnregister?.(msg.kind, msg.spec);
      } catch {}
    } else if (msg?.type === "driverEvent") {
      const call = pending.get(msg.callId);
      if (closing || !grants.has("agent.driver") || call?.op !== "invokeDriver" || !call.onEvent) return;
      try {
        call.onEvent(msg.event);
      } catch (err) {
        // A disconnected consumer must not bring down the hub or suppress the final answer.
        call.onEvent = null;
        onLog?.("warn", `驱动事件回调异常：${errorText(err)}`);
      }
    } else if (msg?.type === "hostCall") {
      if (typeof msg.id !== "string" || !msg.id || msg.id.length > 80) return;
      if (hostCalls >= 64) {
        worker.postMessage({type: "hostReply", id: msg.id, ok: false, error: "插件并发调用过多"});
        return;
      }
      hostCalls++;
      Promise.resolve()
        .then(() => {
          requireGrant(CALL_CAPABILITY, msg.op);
          if (!msg.payload || typeof msg.payload !== "object" || Array.isArray(msg.payload)) throw new Error("调用参数无效");
          return onHostCall(msg.op, msg.payload);
        })
        .then(data => {
          if (!dead) {
            try { worker.postMessage({type: "hostReply", id: msg.id, ok: true, data}); }
            catch (postErr) { failAll(`插件${label}响应写入失败：${errorText(postErr)}`); }
          }
        })
        .catch(err => {
          if (!dead) {
            try { worker.postMessage({type: "hostReply", id: msg.id, ok: false, error: errorText(err)}); }
            catch (postErr) { failAll(`插件${label}错误回写失败：${errorText(postErr)}`); }
          }
        })
        .finally(() => { hostCalls--; });
    } else if (msg?.type === "invokeReply") {
      const waiter = pending.get(msg.id);
      if (!waiter) return;
      pending.delete(msg.id);
      clearTimeout(waiter.timer);
      if (waiter.registrationError) waiter.reject(waiter.registrationError);
      else if (msg.ok === true) waiter.resolve(msg.data);
      else waiter.reject(new Error(typeof msg.error === "string" ? msg.error : "插件执行失败"));
    }
  });
  worker.on("error", err => failAll(`插件${label}异常：${errorText(err)}`));
  worker.on("exit", code => { if (!dead) failAll(`插件${label}意外退出 · 退出码 ${code}`); });

  let termination = null;
  const stopWorker = () => termination ??= worker.terminate().catch(() => {});

  function invoke(op, payload = {}, timeoutMs = DEFAULT_CALL_TIMEOUT_MS, onEvent = null, signal = null) {
    if (dead || (closing && op !== "dispose")) return Promise.reject(new Error(`插件${label}已终止`));
    if (signal?.aborted) return Promise.resolve({text: "", stopReason: "cancelled"});
    return new Promise((resolve, reject) => {
      const id = randomUUID();
      let onAbort = null;
      const cleanup = () => {
        clearTimeout(timer);
        if (signal && onAbort) signal.removeEventListener("abort", onAbort);
      };
      const timer = setTimeout(() => {
        pending.delete(id);
        cleanup();
        const msg = `插件 ${pluginId} 执行 ${op} 超过 ${timeoutMs} 毫秒，已强制终止${label}`;
        void stopWorker();
        failAll(msg);
        reject(new Error(msg));
      }, timeoutMs);
      if (signal) {
        onAbort = () => {
          const call = pending.get(id);
          if (!call) return;
          call.onEvent = null;
          try { if (!dead) worker.postMessage({type: "cancel", callId: id, reason: "用户中断了会话"}); } catch {}
          clearTimeout(call.timer);
          call.timer = setTimeout(() => {
            if (!pending.has(id)) return;
            pending.delete(id);
            cleanup();
            void stopWorker();
            failAll(`插件 ${pluginId} 在取消后 3000 毫秒仍未退出，已强制终止${label}`);
          }, Math.min(3_000, timeoutMs));
          resolve({text: "", stopReason: "cancelled"});
        };
        signal.addEventListener("abort", onAbort, {once: true});
      }
      pending.set(id, {
        op,
        resolve: v => { cleanup(); resolve(v); },
        reject: e => { cleanup(); reject(e); },
        timer,
        onEvent,
      });
      try {
        worker.postMessage({type: "invoke", id, op, payload});
      } catch (postErr) {
        pending.delete(id);
        cleanup();
        reject(postErr instanceof Error ? postErr : new Error(String(postErr)));
      }
    });
  }

  async function dispose() {
    if (dead) {
      await stopWorker();
      return;
    }
    // Unloading cancels every unfinished turn, including drivers that return a normal answer on abort.
    for (const [id, call] of pending) {
      if (call.op !== "invokeDriver") continue;
      pending.delete(id);
      call.resolve({text: "", stopReason: "cancelled"});
    }
    try { await invoke("dispose", {}, 1500); } catch {}
    dead = true;
    for (const [, w] of pending) { clearTimeout(w.timer); w.reject(new Error("插件已卸载")); }
    pending.clear();
    await stopWorker();
  }

  return {invoke, terminate: () => closing ??= dispose(), isDead: () => dead};
}
