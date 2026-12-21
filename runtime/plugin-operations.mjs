// Only JSON values cross plugin boundaries. Each endpoint is tied to one activation.
const PLUGIN_ID = /^[a-z0-9][a-z0-9._-]{1,63}$/;
const NAME = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$/;
const HOST_EVENT = /^(?:session|bot)\.(?:started|completed|failed)$/;
const PLUGIN_EVENT = /^plugin:[a-z0-9][a-z0-9._-]{1,63}:[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$/;

export function pluginConnections(raw, errors) {
  function peers(key) {
    const list = raw[key] ?? [];
    if (!Array.isArray(list) || list.length > 32 || list.some(id => typeof id !== "string" || !PLUGIN_ID.test(id))) {
      errors.push("无效的插件连接清单 " + key);
      return [];
    }
    return [...new Set(list)];
  }
  const bridgeTargets = peers("bridgeTargets");
  const bridgeClients = peers("bridgeClients");
  const rules = raw.flows ?? [];
  const flows = [];
  if (!Array.isArray(rules) || rules.length > 16) errors.push("最多配置 16 条插件流程");
  else for (const rule of rules) {
    if (typeof rule?.when !== "string" || (!HOST_EVENT.test(rule.when) && !PLUGIN_EVENT.test(rule.when)) ||
        !Array.isArray(rule.steps) || !rule.steps.length || rule.steps.length > 8 ||
        rule.steps.some(step => !bridgeTargets.includes(step?.pluginId) ||
          typeof step?.name !== "string" || !NAME.test(step.name))) {
      errors.push("插件流程需要有效的事件、目标和 1 至 8 个服务步骤");
      continue;
    }
    flows.push({when: rule.when, steps: rule.steps.map(({pluginId, name}) => ({pluginId, name}))});
  }
  return {bridgeTargets, bridgeClients, flows};
}

function jsonCopy(value) {
  const text = JSON.stringify(value ?? null);
  if (Buffer.byteLength(text) > 64 * 1024) throw new Error("服务消息超过 64 KB");
  return JSON.parse(text);
}

function live(kernel, rec) {
  if (kernel.records.get(rec.manifest.id) !== rec || rec.status !== "active" ||
      rec.abortController?.signal.aborted !== false || kernel.state.safeMode) {
    throw new Error("插件已停用或已重载");
  }
}

export function exposeBridge(kernel, rec, granted, effect, timed) {
  const bridge = {};
  const id = rec.manifest.id;
  const endpoints = new Map();
  rec.endpoints = endpoints;
  effect(() => endpoints.clear(), "bridge");
  if (granted.has("bridge.provide")) {
    bridge.provide = (name, handler) => {
      if (typeof name !== "string" || !NAME.test(name) || typeof handler !== "function") throw new Error("服务名称或处理函数无效");
      if (endpoints.has(name)) throw new Error("服务重复注册 " + name);
      if (endpoints.size >= 64) throw new Error("服务数量超过上限");
      endpoints.set(name, handler);
    };
  }
  let pending = 0;
  const busy = new Set();
  if (granted.has("bridge.call")) {
    bridge.call = async (pluginId, name, data) => {
      live(kernel, rec);
      if (rec.endpoints !== endpoints) throw new Error("插件授权已变化");
      const other = kernel.records.get(pluginId);
      if (!rec.manifest.bridgeTargets.includes(pluginId) || !other?.manifest.bridgeClients?.includes(id)) {
        throw new Error("插件间连接未获双方许可");
      }
      live(kernel, other);
      const handler = other.endpoints?.get(name);
      if (!handler || !other.grantedCapabilities.includes("bridge.provide")) throw new Error("目标插件未提供此服务");
      const key = pluginId + ":" + name;
      if (pending >= 8 || busy.has(key)) throw new Error("服务忙或检测到循环调用");
      const input = jsonCopy(data);
      const targetEndpoints = other.endpoints;
      pending++;
      busy.add(key);
      try {
        const result = await measure(other, "bridge." + name, () => timed(
          Promise.resolve().then(() => handler(input, {callerId: id})), 5000, "调用插件服务"));
        live(kernel, rec);
        live(kernel, other);
        if (endpoints !== rec.endpoints || targetEndpoints !== other.endpoints) throw new Error("调用期间插件已变化");
        return jsonCopy(result);
      } finally {
        pending--;
        busy.delete(key);
      }
    };
  }
  return Object.freeze(bridge);
}

export function eventPublisher(kernel, rec) {
  const signal = rec.abortController.signal;
  let windowStart = 0;
  let count = 0;
  return async (topic, data) => {
    live(kernel, rec);
    if (signal.aborted) throw new Error("插件授权已变化");
    if (typeof topic !== "string" || !NAME.test(topic)) throw new Error("无效的插件事件名称");
    const now = Date.now();
    if (now - windowStart >= 1000) { windowStart = now; count = 0; }
    if (++count > 32) throw new Error("插件事件过于频繁");
    const event = {pluginId: rec.manifest.id, topic, data: jsonCopy(data)};
    kernel.emitObserve("plugin:" + event.pluginId + ":" + topic, event);
    return {ok: true};
  };
}

export function registerFlows(kernel, rec, ctx) {
  if (!ctx.events?.observe || !ctx.bridge?.call) return;
  for (const {when, steps} of rec.manifest.flows) {
    if (when.startsWith("bot.") && !rec.grantedCapabilities.includes("bot.observe")) continue;
    let running = false;
    ctx.events.observe(when, async event => {
      if (running) throw new Error("同一流程尚未完成");
      running = true;
      try {
        await measure(rec, "flow." + when, async () => {
          let result = event;
          for (const step of steps) {
            live(kernel, rec);
            result = await ctx.bridge.call(step.pluginId, step.name, result);
          }
        });
      } finally { running = false; }
    });
  }
}

export async function measure(rec, operation, task) {
  if (!rec) return await task();
  const start = performance.now();
  let ok = false;
  try {
    const value = await task();
    ok = operation !== "activate" || !["failed", "invalid", "incompatible"].includes(rec.status);
    return value;
  } finally {
    const m = rec.metrics ??= {activationMs: 0, calls: 0, errors: 0, lastMs: 0, maxMs: 0, totalMs: 0, recent: []};
    const ms = Math.max(0, Math.round(performance.now() - start));
    if (operation === "activate") m.activationMs = ms;
    else {
      m.calls++;
      m.lastMs = ms;
      m.maxMs = Math.max(m.maxMs, ms);
      m.totalMs += ms;
    }
    if (!ok) m.errors++;
    m.recent.push({operation, ms, ok, at: Date.now()});
    if (m.recent.length > 32) m.recent.shift();
  }
}
