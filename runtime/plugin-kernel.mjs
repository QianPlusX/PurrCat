// PurrCat Host 插件微内核（Cordis Generation 生命周期 + Capability Broker v2）。
// 职责：静态 Manifest 校验、能力协商与授权、资源归属（effect/dispose）、故障熔断、安全模式与原子回滚。
import {pluginConnections, registerFlows, exposeBridge, eventPublisher, measure} from "./plugin-operations.mjs";
import {bindHostAutomation} from "./plugin-builtins.mjs";
import {migratePluginManifest} from "./agent-migration.mjs";
import fs from "node:fs/promises";
import {isUtf8} from "node:buffer";
import os from "node:os";
import path from "node:path";
import {execFile} from "node:child_process";
import {promisify} from "node:util";
import {createHash, randomUUID} from "node:crypto";
import {pathToFileURL} from "node:url";
import {scanStaticSecurity} from "./ai-reviewer.mjs";
import {emitPluginSecurityEvent} from "./hub-extensions.mjs";
import {spawnIsolatedPluginWorker} from "./plugin-worker-host.mjs";
import {readDownloadNetwork, downloadEnvironment} from "./download-network.mjs";
import {atomicWriteTextFile} from "./safe-file-io.mjs";
import {
  satisfiesSemverRange,
  writeJsonAtomicFsync as writeJsonAtomic,
  preserveDamagedStateSafe as preserveDamagedState,
  recoverInterruptedSwaps,
  BootLoopSentinel,
  capturePluginDataSnapshot,
  restorePluginDataSnapshot,
  PluginCircuitBreaker,
} from "./plugin-store.mjs";
import {
  HOST_API_VERSION,
  MANIFEST_FILENAME,
  ALLOWED_UI_SLOTS,
  ALLOWED_OVERLAY_ALIGNMENTS,
  ALLOWED_SDUI_TYPES,
  ALLOWED_SDUI_ACTIONS,
  KNOWN_CAPABILITIES,
  ALWAYS_GRANTED_CAPABILITIES,
  HOST_DESCRIPTOR,
  PLUGIN_ID_RE,
  SEMVER_RE,
  validatePluginManifest,
  validateSduiTree,
  negotiateCapabilities,
} from "./plugin-validator.mjs";
import {buildPluginScaffold} from "./plugin-templates.mjs";
import {createPluginBroker, redactSecretSettings, mergePluginSettingsSafely} from "./plugin-broker.mjs";

export {
  HOST_API_VERSION,
  MANIFEST_FILENAME,
  ALLOWED_UI_SLOTS,
  ALLOWED_SDUI_TYPES,
  ALLOWED_SDUI_ACTIONS,
  KNOWN_CAPABILITIES,
  ALWAYS_GRANTED_CAPABILITIES,
  HOST_DESCRIPTOR,
  validatePluginManifest,
  validateSduiTree,
  negotiateCapabilities,
  satisfiesSemverRange,
};

const execFileAsync = promisify(execFile);
const NPM_PKG_SPEC_RE = /^(?:@[a-z0-9][a-z0-9._-]{0,63}\/)?[a-z0-9][a-z0-9._-]{0,63}(?:@[a-zA-Z0-9._^~>=<+-]{1,32})?$/;
const SNAPSHOT_ID_RE = /^[0-9]{10,16}-[a-f0-9]{6,16}$/;
const MAX_PLUGIN_EFFECTS = 256;
const STORAGE_MAX_BYTES = 256 * 1024;
const ACTIVATE_TIMEOUT_MS = 8_000;
const IN_MUTATION = Symbol("plugin mutation");

async function readJsonSafe(file, fallback) {
  try {
    return JSON.parse(await fs.readFile(file, "utf8"));
  } catch (err) {
    if (err?.code === "ENOENT") return fallback;
    throw err;
  }
}

function validPluginState(value) {
  const isMap = v => v && typeof v === "object" && !Array.isArray(v);
  return isMap(value) && (value.safeMode === undefined || typeof value.safeMode === "boolean") &&
    isMap(value.enabled) && Object.values(value.enabled).every(flag => typeof flag === "boolean") &&
    isMap(value.grantedCaps) && Object.values(value.grantedCaps).every(caps =>
      Array.isArray(caps) && caps.every(cap => typeof cap === "string"));
}

/** 递归解析真实路径（包含不存在的末级文件及悬空符号链接），彻底杜绝符号链接逃逸。 */
async function canonicalizePath(targetPath, depth = 0) {
  if (depth > 16) throw new Error("路径符号链接嵌套层级过深");
  const abs = path.resolve(targetPath);
  try {
    return await fs.realpath(abs);
  } catch (err) {
    if (err?.code !== "ENOENT") throw err;
    const lst = await fs.lstat(abs).catch(() => null);
    if (lst && lst.isSymbolicLink()) {
      const linkTarget = await fs.readlink(abs);
      return await canonicalizePath(path.resolve(path.dirname(abs), linkTarget), depth + 1);
    }
    const parent = path.dirname(abs);
    if (parent === abs) return abs;
    const realParent = await canonicalizePath(parent, depth + 1);
    return path.join(realParent, path.basename(abs));
  }
}

function isWithinRealRoot(candidateReal, rootReal) {
  if (candidateReal === rootReal) return true;
  const prefix = rootReal.endsWith(path.sep) ? rootReal : rootReal + path.sep;
  return candidateReal.startsWith(prefix);
}

async function resolveContainedRealPath(targetPath, rootPath, errorMessage) {
  const rootReal = await canonicalizePath(rootPath);
  const candidateReal = await canonicalizePath(path.resolve(rootPath, targetPath));
  if (!isWithinRealRoot(candidateReal, rootReal)) {
    throw new Error(errorMessage);
  }
  return candidateReal;
}

function defaultSettingsFromSchema(schema) {
  const out = {};
  const props = schema?.properties;
  if (!props || typeof props !== "object") return out;
  for (const [k, def] of Object.entries(props)) {
    if (def && Object.prototype.hasOwnProperty.call(def, "default")) out[k] = def.default;
  }
  return out;
}

function deepFreeze(value) {
  if (!value || typeof value !== "object" || Object.isFrozen(value)) return value;
  Object.freeze(value);
  for (const v of Object.values(value)) deepFreeze(v);
  return value;
}

function withTimeout(promise, ms, label) {
  let timer;
  const timeout = new Promise((_, reject) => {
    timer = setTimeout(() => reject(new Error(`${label} 超时，已超过 ${ms} 毫秒`)), ms);
  });
  return Promise.race([promise, timeout]).finally(() => clearTimeout(timer));
}

/**
 * PurrCat Host 插件微内核：管理单代 Generation 生命周期、服务总线、事件观察流、
 * 插件隔离容错、安全模式与 Last-Known-Good 自动快照回滚。
 */
export class PluginKernel {
  constructor({home = process.env.HOME || "/home/agent", onNotify = () => {}, onInvokeLlm = null, onRollbackSync = null, activateTimeoutMs = ACTIVATE_TIMEOUT_MS} = {}) {
    this.home = home;
    this.activateTimeoutMs = Number(activateTimeoutMs) > 0 ? Number(activateTimeoutMs) : ACTIVATE_TIMEOUT_MS;
    this.pluginsRoot = path.join(home, ".galiais", "plugins");
    this.snapshotsRoot = path.join(home, ".galiais", "plugins-snapshots");
    this.cacheRoot = path.join(home, ".galiais", "plugins-cache");
    this.dataRoot = path.join(home, ".galiais", "plugins-data");
    this.configRoot = path.join(home, ".galiais", "plugins-config");
    this.secretsRoot = path.join(home, ".galiais", "plugins-secrets");
    this.stateFile = path.join(home, ".galiais", "plugins-state.json");
    this.lkgFile = path.join(home, ".galiais", "plugins-last-known-good.json");
    this.bootSentinel = new BootLoopSentinel(path.join(home, ".galiais", "plugins-booting.json"));
    this.circuitBreaker = new PluginCircuitBreaker();
    this.broker = createPluginBroker({home, secretsRoot: this.secretsRoot, onInvokeLlm});
    this.onNotify = onNotify;
    this.onRollbackSync = onRollbackSync;
    this.#storageQueues = new Map();
    this.#effectSeq = 0;

    this.generationSeq = 0;
    this.generationId = "";
    this.builtins = []; // [{manifest, activate}]
    this.builtinMap = new Map(); // pluginId -> {manifest, activate}
    this.state = {safeMode: false, enabled: {}, grantedCaps: {}, updatedAt: 0};
    this.hasLastKnownGood = false;
    this.agentControlAvailable = false;

    this.records = new Map();         // pluginId -> runtime record
    this.snapshotCounts = new Map();  // pluginId -> cached snapshot count
    this.services = new Map();        // serviceName -> {pluginId, impl}
    this.commands = new Map();        // `${pluginId}:${name}` -> {pluginId, name, description, promptTemplate, handler}
    this.rpcs = new Map();            // `plugin.${pluginId}.${method}` -> {pluginId, handler}
    this.panels = new Map();          // `${pluginId}:${panelId}` -> {pluginId, id, title, description, htmlFile, render}
    this.surfaces = new Map();        // `${pluginId}:${surfaceId}` -> {pluginId, id, title, description, render}
    this.uiSlots = new Map();         // `${pluginId}:${slotId}` -> {pluginId, id, slot, label, description, badge, surfaceId, panelId, command, render}
    this.composerActions = new Map(); // `${pluginId}:${actionId}` -> {pluginId, id, label, description, command, panelId}
    this.promptHooks = new Map();     // "beforePrompt" | "afterResponse" -> Set<{pluginId, fn}>
    this.observers = new Map();       // topic -> Set<{pluginId, fn}>
    this.drivers = new Map();         // driverId -> {pluginId, id, name, protocol, builtin, description, executable, execute, listModels}
    this.activeDriverRuns = new Map();// `${driverId}:${sessionId}` -> Set<AbortController>
    this.translators = new Map();     // translatorId -> {pluginId, id, name, description, baseProtocol, toUpstream, fromUpstream}
  }

  // Both the Android hub and the local control server can write the same plugin state.
  // Keep the whole swap, activation and possible rollback together. Reads and commands stay live.
  #mutationTail = Promise.resolve();
  #storageQueues = new Map();
  #effectSeq = 0;

  #serializeStorageFor(pluginId, fn) {
    const prev = this.#storageQueues.get(pluginId) || Promise.resolve();
    const run = prev.then(fn, fn);
    const tail = run.catch(() => {});
    this.#storageQueues.set(pluginId, tail);
    tail.finally(() => { if (this.#storageQueues.get(pluginId) === tail) this.#storageQueues.delete(pluginId); });
    return run;
  }

  #mutate(operation) {
    const result = this.#mutationTail.then(operation);
    this.#mutationTail = result.catch(() => {});
    return result;
  }

  #advanceGeneration() {
    this.generationSeq += 1;
    this.generationId = `gen-${this.generationSeq}-${randomUUID().slice(0, 8)}`;
  }

  registerBuiltin(rawManifest, activate) {
    const checked = validatePluginManifest(rawManifest, {allowCore: true});
    if (!checked.ok) throw new Error(`内置插件清单无效：${checked.errors.join("; ")}`);
    const entry = {manifest: checked.manifest, activate};
    this.builtins.push(entry);
    this.builtinMap.set(checked.manifest.id, entry);
  }

  async loadState({boot = false} = {}) {
    let raw;
    try {
      raw = await readJsonSafe(this.stateFile, undefined);
      if (raw !== undefined && !validPluginState(raw)) throw new Error("插件状态格式错误");
      this.stateError = null;
    } catch (error) {
      if (!boot) throw error;
      this.stateError = "无法读取插件状态。已暂停全部扩展，原文件已保留。可恢复上次正常状态，或退出安全模式后重新授权。";
      raw = {safeMode: true, enabled: {}, grantedCaps: {}};
    }
    this.state = {
      safeMode: Boolean(raw?.safeMode),
      enabled: {...raw?.enabled},
      grantedCaps: {...raw?.grantedCaps},
      updatedAt: Number(raw?.updatedAt || 0),
    };
    // An optional recovery point must never prevent normal initialization.
    const lkg = await readJsonSafe(this.lkgFile, undefined).catch(() => null);
    this.hasLastKnownGood = Boolean(validPluginState(lkg));
    this.damagedLastKnownGood = lkg !== undefined && !this.hasLastKnownGood;
  }

  async saveState() {
    if (this.stateError) await preserveDamagedState(this.stateFile);
    this.state.updatedAt = Date.now();
    await writeJsonAtomic(this.stateFile, this.state);
    this.stateError = null;
  }

  async commitLastKnownGood() {
    const snapshot = {
      safeMode: false,
      enabled: {...this.state.enabled},
      grantedCaps: {...this.state.grantedCaps},
      committedAt: Date.now(),
      generationSeq: this.generationSeq,
    };
    if (this.damagedLastKnownGood) await preserveDamagedState(this.lkgFile);
    await writeJsonAtomic(this.lkgFile, snapshot);
    this.damagedLastKnownGood = false;
    this.hasLastKnownGood = true;
  }

  async discoverDiskPlugins() {
    const discovered = [];
    let entries = [];
    try {
      entries = (await fs.readdir(this.pluginsRoot, {withFileTypes: true}))
        .sort((a, b) => a.name.localeCompare(b.name));
    } catch (err) {
      if (err?.code === "ENOENT") return discovered;
      throw err;
    }
    for (const entry of entries) {
      if (!entry.isDirectory() || entry.name.startsWith(".")) continue;
      const dir = path.join(this.pluginsRoot, entry.name);
      let raw;
      try {
        const manifestPath = migratePluginManifest(dir, MANIFEST_FILENAME);
        raw = JSON.parse(await fs.readFile(manifestPath, "utf8"));
      } catch (err) {
        if (err?.code === "ENOENT") continue;
        discovered.push({dir, invalid: true, id: entry.name, error: `清单 JSON 解析失败：${err.message}`});
        continue;
      }
      const checked = validatePluginManifest(raw, {allowCore: false});
      if (!checked.ok || checked.manifest.id !== entry.name) {
        discovered.push({dir, invalid: true, id: entry.name,
          error: checked.ok ? "清单中的插件 ID 与目录名不一致" : checked.errors.join("、")});
      } else {
        discovered.push({dir, invalid: false, manifest: checked.manifest});
      }
    }
    return discovered;
  }

  boot() {
    return this.#mutate(() => this.#boot());
  }

  async #boot() {
    await this.#dispose();
    await recoverInterruptedSwaps(this.pluginsRoot).catch(() => {});
    await this.loadState({boot: true});
    const sentinel = await this.bootSentinel.beginBoot().catch(() => ({tripSafeMode: false}));
    if (sentinel.tripSafeMode && !this.state.safeMode) {
      this.state.safeMode = true;
      await this.saveState().catch(() => {});
    }
    this.#advanceGeneration();
    const enabledAtBoot = manifest => {
      if (manifest.kind === "core") return true;
      if (this.stateError) {
        this.state.enabled[manifest.id] = false;
        this.state.grantedCaps[manifest.id] = [];
      }
      return this.state.enabled[manifest.id] ?? true;
    };

    // 1. 先注册内置 core 与 builtin 插件（core 永远启用，保证宿主基本盘）
    for (const item of this.builtins) {
      const m = item.manifest;
      const rec = this.#createRecord(m, {dir: null, activate: item.activate, enabled: enabledAtBoot(m)});
      this.records.set(m.id, rec);
      await this.#activateRecord(rec);
    }

    // 2. 扫描磁盘第三方/本地插件（安全模式下只做静态发现不激活）
    const diskList = await this.discoverDiskPlugins();
    let userFailureCount = 0;
    for (const item of diskList) {
      if (item.invalid) {
        userFailureCount += 1;
        if (this.records.has(item.id)) continue;
        this.records.set(item.id, {
          manifest: {
            id: item.id, name: item.id, version: "0.0.0", description: "", kind: "local",
            executionTier: "trusted-in-process", capabilities: {required: [], optional: []},
            settingsSchema: null, contributes: {commands: [], panels: []},
          },
          dir: item.dir, enabled: false, status: "invalid", error: item.error,
          grantedCapabilities: [], degradedOptional: [], logs: [], effects: [], settings: {},
          settingsListeners: new Set(), abortController: null,
        });
        continue;
      }
      const m = item.manifest;
      const existing = this.records.get(m.id);
      let overriddenBuiltin = false;
      if (existing) {
        // 核心服务绝对禁止磁盘覆写；非 core 的内置可选插件允许磁盘覆写（支持 Agent 热升级并可一键恢复原版）
        if (existing.manifest.kind === "core") continue;
        if (existing.manifest.kind === "builtin") {
          await this.#runEffects(existing);
          overriddenBuiltin = true;
        } else {
          continue;
        }
      }
      const enabled = enabledAtBoot(m);
      const rec = this.#createRecord(m, {dir: item.dir, activate: null, enabled, overriddenBuiltin});
      this.records.set(m.id, rec);
      await this.#activateRecord(rec);
      if (rec.status === "failed") userFailureCount += 1;
    }
    await this.#refreshSnapshotCounts().catch(() => {});
    await this.bootSentinel.finishBoot().catch(() => {});

    if (!this.state.safeMode && userFailureCount === 0) {
      await this.commitLastKnownGood().catch(() => {});
    }
    this.onNotify("plugins/changed", {generationId: this.generationId, generationSeq: this.generationSeq, safeMode: this.state.safeMode});
    return this.snapshot();
  }

  #createRecord(manifest, {dir, activate, enabled, overriddenBuiltin = false}) {
    return {
      manifest, dir, activate, enabled,
      overriddenBuiltin: Boolean(overriddenBuiltin),
      status: enabled ? "pending" : "disabled",
      error: null,
      grantedCapabilities: [],
      degradedOptional: [],
      logs: [],
      effects: [],
      settings: defaultSettingsFromSchema(manifest.settingsSchema),
      settingsListeners: new Set(),
      abortController: null,
    };
  }

  #pushLog(rec, level, message) {
    rec.logs.push({ts: Date.now(), level, message: String(message ?? "").slice(0, 400)});
    if (rec.logs.length > 80) rec.logs.shift();
  }

  async #loadPluginSettings(rec) {
    const defaults = defaultSettingsFromSchema(rec.manifest.settingsSchema);
    const saved = await readJsonSafe(path.join(this.configRoot, `${rec.manifest.id}.json`), {});
    rec.settings = {...defaults, ...(saved && typeof saved === "object" ? saved : {})};
  }

  #buildContext(rec, grantedList) {
    const granted = new Set(grantedList);
    const pluginId = rec.manifest.id;
    const kernel = this;
    const activationSignal = rec.abortController.signal;
    const storageFile = path.join(this.dataRoot, `${pluginId}.json`);
    const assertAlive = () => {
      if (activationSignal.aborted) throw new Error(`插件 ${pluginId} 已停用，禁止操作宿主资源`);
    };
    const SINGLE_KEY_PREFIXES = new Set(["command:", "rpc:", "panel:", "surface:", "uiSlot:", "composerAction:", "service:", "driver:", "translator:", "bridge:"]);
    const registerEffect = (cleanup, label = "cleanup") => {
      if (typeof cleanup !== "function") return;
      const isSingleKey = [...SINGLE_KEY_PREFIXES].some(p => label.startsWith(p));
      if (isSingleKey) {
        const idx = rec.effects.findIndex(e => e.label === label);
        if (idx >= 0) {
          const prev = rec.effects[idx];
          rec.effects[idx] = {id: ++kernel.#effectSeq, cleanup, label};
          try { prev.cleanup(); } catch {}
          return;
        }
      }
      if (rec.manifest.kind !== "core" && rec.effects.length >= MAX_PLUGIN_EFFECTS) {
        throw new Error(`插件 ${pluginId} 注册数量超过上限（${MAX_PLUGIN_EFFECTS}）`);
      }
      rec.effects.push({id: ++kernel.#effectSeq, cleanup, label});
    };

    const ctx = {
      host: Object.freeze({
        hostId: HOST_DESCRIPTOR.hostId,
        apiVersion: HOST_API_VERSION,
        generationId: this.generationId,
        generationSeq: this.generationSeq,
        executionTier: HOST_DESCRIPTOR.executionTier,
        home: this.home,
      }),
      pluginId,
      signal: rec.abortController.signal,
      log: Object.freeze({
        info: msg => this.#pushLog(rec, "info", msg),
        warn: msg => this.#pushLog(rec, "warn", msg),
        error: msg => this.#pushLog(rec, "error", msg),
      }),
      effect: registerEffect,
      settings: Object.freeze({
        get: () => ({...rec.settings}),
        onChange: fn => {
          if (typeof fn !== "function") return () => {};
          rec.settingsListeners.add(fn);
          const off = () => rec.settingsListeners.delete(fn);
          registerEffect(off, "settings.onChange");
          return off;
        },
      }),
    };

    if (granted.has("storage.local")) {
      const safeKey = key => {
        const k = String(key ?? "");
        if (!k || k === "__proto__" || k === "constructor" || k === "prototype") throw new Error(`非法存储键名：${k}`);
        return k;
      };
      ctx.storage = Object.freeze({
        async get(key) {
          assertAlive();
          const k = safeKey(key);
          return kernel.#serializeStorageFor(pluginId, async () => {
            assertAlive();
            const data = await readJsonSafe(storageFile, {});
            return Object.prototype.hasOwnProperty.call(data, k) ? data[k] : undefined;
          });
        },
        set(key, value) {
          assertAlive();
          const k = safeKey(key);
          return kernel.#serializeStorageFor(pluginId, async () => {
            assertAlive();
            const raw = await readJsonSafe(storageFile, {});
            const data = Object.assign(Object.create(null), raw && typeof raw === "object" ? raw : {});
            data[k] = value;
            if (Buffer.byteLength(JSON.stringify(data), "utf8") > STORAGE_MAX_BYTES) {
              throw new Error(`插件 ${pluginId} 本地存储超出 256 KB 配额`);
            }
            await writeJsonAtomic(storageFile, data);
          });
        },
        delete(key) {
          assertAlive();
          const k = safeKey(key);
          return kernel.#serializeStorageFor(pluginId, async () => {
            assertAlive();
            const raw = await readJsonSafe(storageFile, {});
            const data = Object.assign(Object.create(null), raw && typeof raw === "object" ? raw : {});
            delete data[k];
            await writeJsonAtomic(storageFile, data);
          });
        },
        async list() {
          assertAlive();
          return kernel.#serializeStorageFor(pluginId, async () => {
            assertAlive();
            return Object.keys(await readJsonSafe(storageFile, {}));
          });
        },
      });
    }

    if (granted.has("secrets.local")) {
      ctx.secrets = Object.freeze({
        get: key => { assertAlive(); return kernel.broker.vault.get(pluginId, key); },
        has: key => { assertAlive(); return kernel.broker.vault.has(pluginId, key); },
        set: (key, value) => { assertAlive(); return kernel.broker.vault.set(pluginId, key, value); },
        delete: key => { assertAlive(); return kernel.broker.vault.delete(pluginId, key); },
        listKeys: () => { assertAlive(); return kernel.broker.vault.listKeys(pluginId); },
      });
    }

    if (granted.has("net.http")) {
      ctx.net = Object.freeze({
        fetch: (rawUrl, opts = {}) => {
          assertAlive();
          return kernel.broker.fetchForPlugin(rec, rawUrl, opts, activationSignal);
        },
      });
    }

    if (granted.has("llm.invoke")) {
      ctx.llm = Object.freeze({
        complete: (req = {}) => {
          assertAlive();
          const sig = req?.signal ? AbortSignal.any([activationSignal, req.signal]) : activationSignal;
          return kernel.broker.invokeLlmForPlugin(rec, req, sig);
        },
      });
    }

    if (granted.has("commands")) {
      ctx.commands = Object.freeze({
        register(name, spec = {}) {
          assertAlive();
          const clean = String(name || "").replace(/^\/+/, "").trim();
          if (!/^[a-zA-Z0-9][a-zA-Z0-9._-]{0,39}$/.test(clean)) throw new Error(`非法命令名：${name}`);
          const key = `${pluginId}:${clean}`;
          const entry = {
            pluginId, name: clean,
            description: String(spec.description || "").trim().slice(0, 160),
            promptTemplate: spec.promptTemplate ? String(spec.promptTemplate).slice(0, 8192) : null,
            handler: typeof spec.handler === "function" ? spec.handler : null,
          };
          kernel.commands.set(key, entry);
          registerEffect(() => { if (kernel.commands.get(key) === entry) kernel.commands.delete(key); }, `command:${clean}`);
        },
      });
    }

    if (granted.has("rpc")) {
      ctx.rpc = Object.freeze({
        register(method, handler) {
          assertAlive();
          const clean = String(method || "").trim();
          if (!/^[a-zA-Z0-9._-]{1,48}$/.test(clean) || typeof handler !== "function") throw new Error(`非法 RPC 注册：${method}`);
          const full = `plugin.${pluginId}.${clean}`;
          const existing = kernel.rpcs.get(full);
          if (existing && existing.pluginId !== pluginId) throw new Error("插件 RPC 名称冲突 " + full);
          const entry = {pluginId, handler};
          kernel.rpcs.set(full, entry);
          registerEffect(() => { if (kernel.rpcs.get(full) === entry) kernel.rpcs.delete(full); }, `rpc:${full}`);
        },
      });
    }

    if (granted.has("bridge.call") || granted.has("bridge.provide")) {
      ctx.bridge = exposeBridge(this, rec, granted, registerEffect, withTimeout);
    }
    if (granted.has("events.observe") || granted.has("events.publish")) {
      const events = {};
      if (granted.has("events.publish")) events.publish = eventPublisher(this, rec);
      if (granted.has("events.observe")) {
        events.observe = (topic, listener) => {
          assertAlive();
          const t = String(topic || "").trim();
          if (!t || typeof listener !== "function") return () => {};
          if (t.startsWith("bot.") && !granted.has("bot.observe")) throw new Error("缺少 bot.observe 权限");
          let set = kernel.observers.get(t);
          if (!set) { set = new Set(); kernel.observers.set(t, set); }
          const entry = {pluginId, fn: listener};
          set.add(entry);
          const off = () => set.delete(entry);
          registerEffect(off, `observe:${t}`);
          return off;
        };
      }
      ctx.events = Object.freeze(events);
    }
    registerFlows(this, rec, ctx);

    if (granted.has("ui.panel")) {
      ctx.panels = Object.freeze({
        register(spec) {
          assertAlive();
          const pid = String(spec?.id || "").trim();
          if (!pid) throw new Error("面板 ID 不能为空");
          const key = `${pluginId}:${pid}`;
          const entry = {
            pluginId, id: pid,
            title: String(spec.title || pid).slice(0, 60),
            description: String(spec.description || "").slice(0, 160),
            htmlFile: spec.htmlFile || null,
            render: typeof spec.render === "function" ? spec.render : null,
          };
          kernel.panels.set(key, entry);
          registerEffect(() => { if (kernel.panels.get(key) === entry) kernel.panels.delete(key); }, `panel:${pid}`);
        },
      });
    }

    if (granted.has("services.provide") || granted.has("services.consume")) {
      const activation = ctx.signal;
      ctx.services = Object.freeze({
        provide(name, impl) {
          assertAlive();
          if (!granted.has("services.provide")) throw new Error(`插件 ${pluginId} 未获 services.provide 授权`);
          if (kernel.services.has(name)) throw new Error(`服务 ${name} 已被 ${kernel.services.get(name).pluginId} 注册`);
          kernel.services.set(name, {pluginId, impl});
          registerEffect(() => {
            if (kernel.services.get(name)?.pluginId === pluginId) kernel.services.delete(name);
          }, `service:${name}`);
        },
        get(name) {
          if (!granted.has("services.consume") && kernel.services.get(name)?.pluginId !== pluginId) return undefined;
          const service = kernel.services.get(name)?.impl;
          return name === "hostAutomation" && service ? bindHostAutomation(service, activation) : service;
        },
      });
    }

    if (granted.has("ui.composerAction")) {
      ctx.composer = Object.freeze({
        registerAction(spec) {
          assertAlive();
          const aid = String(spec?.id || "").trim();
          const label = String(spec?.label || "").trim().slice(0, 32);
          if (!aid || !label) throw new Error("输入栏动作需要 id 与 label");
          const key = `${pluginId}:${aid}`;
          const entry = {
            pluginId,
            id: aid,
            label,
            description: String(spec?.description || "").trim().slice(0, 120),
            command: spec?.command ? String(spec.command).replace(/^\/+/, "").trim() : null,
            panelId: spec?.panelId ? String(spec.panelId).trim() : null,
          };
          kernel.composerActions.set(key, entry);
          registerEffect(() => { if (kernel.composerActions.get(key) === entry) kernel.composerActions.delete(key); }, `composerAction:${aid}`);
        },
      });
    }

    if (granted.has("hooks.prompt")) {
      const registerHook = (stage, fn) => {
        assertAlive();
        if (typeof fn !== "function") return () => {};
        let set = kernel.promptHooks.get(stage);
        if (!set) { set = new Set(); kernel.promptHooks.set(stage, set); }
        let mine = 0;
        for (const h of set) if (h.pluginId === pluginId) mine++;
        if (mine >= 4) throw new Error("单个插件最多注册 4 个提示词钩子");
        const entry = {pluginId, fn};
        set.add(entry);
        const off = () => set.delete(entry);
        registerEffect(off, `hook:${stage}`);
        return off;
      };
      ctx.hooks = Object.freeze({onBeforePrompt: fn => registerHook("beforePrompt", fn), onAfterResponse: fn => registerHook("afterResponse", fn)});
    }

    if (granted.has("workspace.read") || granted.has("workspace.write")) {
      const homeRoot = path.resolve(this.home);
      const workspaceRoot = path.resolve(path.join(homeRoot, "workspace"));
      const relWs = async p => path.relative(await fs.realpath(workspaceRoot).catch(() => workspaceRoot), p).replace(/\\/g, "/");
      const wsApi = {};
      if (granted.has("workspace.read")) {
        wsApi.readDir = async targetDir => {
          assertAlive();
          const realTarget = await resolveContainedRealPath(targetDir || workspaceRoot, workspaceRoot, "禁止读取工作区外的路径，包括指向外部的符号链接");
          kernel.broker.assertWorkspaceReadAllowed(rec, await relWs(realTarget));
          return (await fs.readdir(realTarget, {withFileTypes: true})).map(e => ({name: e.name, isDirectory: e.isDirectory(), isFile: e.isFile()}));
        };
        wsApi.readText = async (filePath, maxBytes = 128 * 1024) => {
          assertAlive();
          const realTarget = await resolveContainedRealPath(filePath, workspaceRoot, "禁止读取工作区外的路径，包括指向外部的符号链接");
          kernel.broker.assertWorkspaceReadAllowed(rec, await relWs(realTarget));
          const limit = Math.max(1, Math.min(2 * 1024 * 1024, Number(maxBytes) || 128 * 1024));
          const fh = await fs.open(realTarget, fs.constants.O_RDONLY | fs.constants.O_NOFOLLOW | fs.constants.O_NONBLOCK);
          try {
            const st = await fh.stat();
            if (!st.isFile() || st.nlink !== 1) throw new Error("只允许读取无硬链接的普通文件");
            const toRead = Math.min(st.size, limit);
            if (toRead <= 0) return "";
            const buf = Buffer.allocUnsafe(toRead);
            const {bytesRead} = await fh.read(buf, 0, toRead, 0);
            return buf.subarray(0, bytesRead).toString("utf8");
          } finally { await fh.close().catch(() => {}); }
        };
      }
      if (granted.has("workspace.write")) {
        wsApi.writeText = async (filePath, text) => {
          assertAlive();
          const realTarget = await resolveContainedRealPath(filePath, workspaceRoot, "workspace.write 只能写入 ~/workspace 内的真实路径，禁止通过符号链接越界");
          kernel.broker.assertWorkspaceWriteAllowed(rec, await relWs(realTarget));
          const content = String(text ?? "");
          if (Buffer.byteLength(content, "utf8") > 512 * 1024) throw new Error("单次写入超过 512 KB 上限");
          await fs.mkdir(path.dirname(realTarget), {recursive: true});
          await resolveContainedRealPath(realTarget, workspaceRoot, "workspace.write 只能写入 ~/workspace 内的真实路径，禁止通过符号链接越界");
          const st = await fs.lstat(realTarget).catch(err => { if (err.code !== "ENOENT") throw err; });
          if (st && (!st.isFile() || st.nlink !== 1)) throw new Error("只允许写入无硬链接的普通文件");
          await atomicWriteTextFile(realTarget, content, {preserveMetadata: false, defaultMode: 0o644});
          return {ok: true, path: realTarget, bytes: Buffer.byteLength(content, "utf8")};
        };
      }
      ctx.workspace = Object.freeze(wsApi);
    }

    if (granted.has("ui.sdui") || granted.has("ui.slot")) {
      const uiApi = {};
      if (granted.has("ui.sdui")) {
        uiApi.registerSurface = spec => {
          assertAlive();
          const sid = String(spec?.id || "").trim();
          if (!sid) throw new Error("原生页面 surface.id 不能为空");
          if (typeof spec?.render !== "function") throw new Error(`原生页面 ${sid} 必须提供 render 函数`);
          const key = `${pluginId}:${sid}`;
          const entry = {
            pluginId,
            id: sid,
            title: String(spec?.title || sid).trim().slice(0, 60),
            description: String(spec?.description || "").trim().slice(0, 160),
            render: typeof spec?.render === "function" ? spec.render : null,
          };
          kernel.surfaces.set(key, entry);
          registerEffect(() => { if (kernel.surfaces.get(key) === entry) kernel.surfaces.delete(key); }, `surface:${sid}`);
        };
        uiApi.invalidateSurface = (surfaceId = "") => {
          assertAlive();
          kernel.onNotify("plugins/surfaceInvalidated", {
            generationId: kernel.generationId,
            pluginId,
            surfaceId: String(surfaceId || "").trim(),
            ts: Date.now(),
          });
        };
      }
      if (granted.has("ui.slot")) {
        uiApi.registerSlot = spec => {
          assertAlive();
          const slotName = String(spec?.slot || "").trim();
          if (!ALLOWED_UI_SLOTS.includes(slotName)) {
            throw new Error(`不支持槽位 ${slotName}，可选 ${ALLOWED_UI_SLOTS.join(", ")}`);
          }
          const sid = String(spec?.id || `${slotName}-${randomUUID().slice(0, 6)}`).trim();
          const label = String(spec?.label || "").trim().slice(0, 40);
          const rawRoutes = Array.isArray(spec?.routes)
            ? spec.routes.map(r => String(r || "").trim()).filter(Boolean).slice(0, 12)
            : [];
          const rawAlign = String(spec?.alignment || "bottomEnd").trim();
          const alignment = ALLOWED_OVERLAY_ALIGNMENTS.has(rawAlign) ? rawAlign : "bottomEnd";
          const clampInt = (v, min, max, fallback) => {
            const n = Number(v);
            return Number.isFinite(n) ? Math.max(min, Math.min(max, Math.round(n))) : fallback;
          };
          const priority = clampInt(spec?.priority, -1000, 1000, 0);
          const offsetX = clampInt(spec?.offsetX, -300, 300, 0);
          const offsetY = clampInt(spec?.offsetY, -600, 600, 0);
          const draggable = spec?.draggable === undefined ? slotName === "global.overlay" : Boolean(spec.draggable);
          const displayModeRaw = String(spec?.displayMode || "").trim().toLowerCase();
          const displayMode = ["pill", "card", "fab"].includes(displayModeRaw) ? displayModeRaw : "";
          const key = `${pluginId}:${sid}`;
          const entry = {
            pluginId,
            id: sid,
            slot: slotName,
            priority,
            label,
            description: String(spec?.description || "").trim().slice(0, 140),
            badge: String(spec?.badge || "").trim().slice(0, 24),
            surfaceId: spec?.surfaceId ? String(spec.surfaceId).trim() : null,
            panelId: spec?.panelId ? String(spec.panelId).trim() : null,
            command: spec?.command ? String(spec.command).replace(/^\/+/, "").trim() : null,
            routes: rawRoutes,
            alignment,
            offsetX,
            offsetY,
            draggable,
            displayMode,
            render: typeof spec?.render === "function" ? spec.render : null,
          };
          kernel.uiSlots.set(key, entry);
          registerEffect(() => { if (kernel.uiSlots.get(key) === entry) kernel.uiSlots.delete(key); }, `uiSlot:${sid}`);
        };
      }
      ctx.ui = Object.freeze(uiApi);
    }

    if (granted.has("agent.driver")) {
      ctx.drivers = Object.freeze({
        register(spec) {
          assertAlive();
          const driverId = String(spec?.id || "").trim().toLowerCase();
          if (!/^[a-z0-9][a-z0-9._-]{1,47}$/.test(driverId)) throw new Error(`无效 Agent 驱动 ID：${driverId}`);
          const owner = kernel.drivers.get(driverId)?.pluginId;
          if (owner && owner !== pluginId) throw new Error(`Agent 驱动 ${driverId} 已由插件 ${owner} 注册`);
          const entry = {
            pluginId,
            id: driverId,
            name: String(spec?.name || driverId).trim(),
            protocol: String(spec?.protocol || (typeof spec?.execute === "function" ? "plugin-driver" : "acp")).trim(),
            builtin: rec.manifest.kind === "core" && Boolean(spec?.builtin),
            description: String(spec?.description || "").trim(),
            executable: typeof spec?.execute === "function",
            execute: typeof spec?.execute === "function" ? spec.execute : null,
            listModels: typeof spec?.listModels === "function" ? spec.listModels : null,
          };
          kernel.drivers.set(driverId, entry);
          registerEffect(() => {
            if (kernel.drivers.get(driverId) === entry) kernel.drivers.delete(driverId);
          }, `driver:${driverId}`);
        },
        list() {
          return [...kernel.drivers.values()]
            .filter(d => d.pluginId === pluginId || rec.manifest.kind === "core")
            .map(({execute: _e, listModels: _m, ...rest}) => rest);
        },
      });
    }

    if (granted.has("provider.translator")) {
      ctx.providers = Object.freeze({
        registerTranslator(spec) {
          assertAlive();
          const tid = String(spec?.id || "").trim().toLowerCase();
          if (!/^[a-z0-9][a-z0-9._-]{1,47}$/.test(tid)) throw new Error(`无效协议转换器 ID：${tid}`);
          if (typeof spec?.toUpstream !== "function") throw new Error("协议转换器必须提供 toUpstream(request, context) 函数");
          const entry = {
            pluginId,
            id: tid,
            name: String(spec?.name || tid).trim(),
            description: String(spec?.description || "").trim().slice(0, 160),
            baseProtocol: String(spec?.baseProtocol || "openai_chat").trim(),
            toUpstream: spec.toUpstream,
            fromUpstream: typeof spec?.fromUpstream === "function" ? spec.fromUpstream : null,
            fromUpstreamChunk: typeof spec?.fromUpstreamChunk === "function" ? spec.fromUpstreamChunk : null,
          };
          const owner = kernel.translators.get(tid)?.pluginId;
          if (owner && owner !== pluginId) throw new Error(`协议转换器 ${tid} 已由插件 ${owner} 注册`);
          kernel.translators.set(tid, entry);
          registerEffect(() => {
            if (kernel.translators.get(tid) === entry) kernel.translators.delete(tid);
          }, `translator:${tid}`);
        },
      });
    }

    return Object.freeze(ctx);
  }

  /** 在独立 worker_threads 中激活插件，并通过代理将全部 SDK 注册与调用安全桥接到主微内核。 */
  async #activateInWorker(rec, entryReal, grantedList) {
    const m = rec.manifest;
    const pluginId = m.id;
    const kernel = this;
    const ctx = this.#buildContext(rec, grantedList);
    const modUrl = `${pathToFileURL(entryReal).href}?gen=${this.generationSeq}&t=${Date.now()}`;
    const workerHookOffs = new Map();
    const workerObserverOffs = new Map();
    const workerHandle = spawnIsolatedPluginWorker({
      pluginId,
      executionTier: m.executionTier,
      pluginRoot: await fs.realpath(rec.dir),
      onSourceDigest: digest => { rec.sourceDigest = digest; },
      entryUrl: modUrl,
      hostInfo: ctx.host,
      grantedCapabilities: grantedList,
      settings: rec.settings,
      onLog: (level, message) => this.#pushLog(rec, level, message),
      onCrash: reason => {
        void this.#mutate(async () => {
          if (rec.status === "active" && this.records.get(pluginId) === rec) {
            rec.status = "failed";
            rec.error = reason;
            this.circuitBreaker.recordFailure(pluginId);
            this.#pushLog(rec, "error", reason);
            await this.#runEffects(rec).catch(() => {});
            this.#advanceGeneration();
            this.onNotify("plugins/changed", {generationId: this.generationId, pluginId, status: "failed", error: reason});
          }
        }).catch(() => {});
      },
      onHostCall: async (op, payload) => {
        if (ctx.signal.aborted) throw new Error("插件已停用");
        if (op === "bridge.call" && ctx.bridge?.call) return await ctx.bridge.call(payload.pluginId, payload.name, payload.data);
        if (op === "events.publish" && ctx.events?.publish) return await ctx.events.publish(payload.topic, payload.data);
        if (op === "storage.get") return ctx.storage ? await ctx.storage.get(payload.key) : undefined;
        if (op === "storage.set") { if (!ctx.storage) throw new Error("缺少 storage.local 权限"); return await ctx.storage.set(payload.key, payload.value); }
        if (op === "storage.delete") { if (!ctx.storage) throw new Error("缺少 storage.local 权限"); return await ctx.storage.delete(payload.key); }
        if (op === "storage.list") return ctx.storage ? await ctx.storage.list() : [];
        if (op === "secrets.get") { if (!ctx.secrets) throw new Error("缺少 secrets.local 权限"); return await ctx.secrets.get(payload.key); }
        if (op === "secrets.has") { if (!ctx.secrets) throw new Error("缺少 secrets.local 权限"); return await ctx.secrets.has(payload.key); }
        if (op === "secrets.set") { if (!ctx.secrets) throw new Error("缺少 secrets.local 权限"); return await ctx.secrets.set(payload.key, payload.value); }
        if (op === "secrets.delete") { if (!ctx.secrets) throw new Error("缺少 secrets.local 权限"); return await ctx.secrets.delete(payload.key); }
        if (op === "secrets.listKeys") { if (!ctx.secrets) throw new Error("缺少 secrets.local 权限"); return await ctx.secrets.listKeys(); }
        if (op === "net.fetch") { if (!ctx.net) throw new Error("缺少 net.http 权限"); return await ctx.net.fetch(payload.url, payload.options || {}); }
        if (op === "llm.complete") { if (!ctx.llm) throw new Error("缺少 llm.invoke 权限"); return await ctx.llm.complete(payload || {}); }
        if (op === "ui.invalidateSurface") { if (!ctx.ui?.invalidateSurface) throw new Error("缺少 ui.sdui 权限"); ctx.ui.invalidateSurface(payload.surfaceId || ""); return {ok: true}; }
        if (op === "workspace.readDir") { if (!ctx.workspace?.readDir) throw new Error("缺少 workspace.read 权限"); return await ctx.workspace.readDir(payload.targetDir); }
        if (op === "workspace.readText") { if (!ctx.workspace?.readText) throw new Error("缺少 workspace.read 权限"); return await ctx.workspace.readText(payload.filePath, payload.maxBytes); }
        if (op === "workspace.writeText") { if (!ctx.workspace?.writeText) throw new Error("缺少 workspace.write 权限"); return await ctx.workspace.writeText(payload.filePath, payload.text); }
        throw new Error(`未知宿主代理调用：${op}`);
      },
      onUnregister: (kind, spec) => {
        if (kind === "hook" && spec?.hookId) {
          const k = `${spec.stage}:${spec.hookId}`;
          const off = workerHookOffs.get(k);
          if (off) { workerHookOffs.delete(k); try { off(); } catch {} }
        } else if (kind === "observer" && spec?.observerId) {
          const off = workerObserverOffs.get(spec.observerId);
          if (off) { workerObserverOffs.delete(spec.observerId); try { off(); } catch {} }
        }
      },
      onRegister: (kind, spec) => {
        if (ctx.signal.aborted) return;
        if (kind === "command" && ctx.commands) {
          ctx.commands.register(spec.name, {
            description: spec.description,
            promptTemplate: spec.promptTemplate,
            handler: spec.hasHandler ? (cmdCtx => workerHandle.invoke("runCommand", {command: spec.name, ctx: cmdCtx}, 15_000)) : null,
          });
        } else if (kind === "panel" && ctx.panels) {
          ctx.panels.register({
            id: spec.id, title: spec.title, description: spec.description, htmlFile: spec.htmlFile,
            render: spec.hasRender ? (pCtx => workerHandle.invoke("renderPanel", {panelId: spec.id, ctx: pCtx}, 15_000)) : null,
          });
        } else if (kind === "composerAction" && ctx.composer) {
          ctx.composer.registerAction(spec);
        } else if (kind === "surface" && ctx.ui?.registerSurface) {
          ctx.ui.registerSurface({
            id: spec.id, title: spec.title, description: spec.description,
            render: spec.hasRender ? sCtx => workerHandle.invoke("renderSurface", {surfaceId: spec.id, ctx: sCtx}, 10_000) : null,
          });
        } else if (kind === "slot" && ctx.ui?.registerSlot) {
          ctx.ui.registerSlot({
            ...spec,
            render: spec.hasRender ? (sCtx => workerHandle.invoke("renderSlot", {slotId: spec.id, ctx: sCtx}, 8_000)) : null,
          });
        } else if (kind === "rpc" && ctx.rpc) {
          ctx.rpc.register(spec.method, spec.hasHandler
            ? params => workerHandle.invoke("invokeRpc", {method: spec.method, params}, 15_000) : null);
        } else if (kind === "hook" && ctx.hooks) {
          if (spec.stage === "beforePrompt") {
            const off = ctx.hooks.onBeforePrompt(async payload => {
              const r = await workerHandle.invoke("beforePrompt", {...payload, hookId: spec.hookId}, 3_000);
              return {text: r?.text, notice: Array.isArray(r?.notices) && r.notices.length ? r.notices.join("；") : undefined};
            });
            workerHookOffs.set(`beforePrompt:${spec.hookId}`, off);
          } else if (spec.stage === "afterResponse") {
            const off = ctx.hooks.onAfterResponse(async payload => {
              const r = await workerHandle.invoke("afterResponse", {...payload, hookId: spec.hookId}, 3_000);
              return {notice: Array.isArray(r?.notices) && r.notices.length ? r.notices.join("；") : undefined};
            });
            workerHookOffs.set(`afterResponse:${spec.hookId}`, off);
          }
        } else if (kind === "bridge" && ctx.bridge?.provide) {
          ctx.bridge.provide(spec.name, spec.hasHandler
            ? (data, {callerId}) => workerHandle.invoke("bridgeCall", {name: spec.name, data, callerId}, 5_000) : null);
        } else if (kind === "observer" && ctx.events?.observe) {
          const off = ctx.events.observe(spec.topic, ev =>
            workerHandle.invoke("dispatchEvent", {observerId: spec.observerId, event: ev}, 3_000));
          workerObserverOffs.set(spec.observerId, off);
        } else if (kind === "driver" && ctx.drivers) {
          ctx.drivers.register({
            ...spec,
            execute: spec.executable ? (drvCtx => {
              const {emitChunk, emitThought, emitTool, emitPlan, signal, ...plainCtx} = drvCtx;
              return workerHandle.invoke("invokeDriver", {driverId: spec.id, ctx: plainCtx}, 120_000, ev => {
                if (ev?.kind === "chunk") emitChunk?.(ev.text);
                else if (ev?.kind === "thought") emitThought?.(ev.text);
                else if (ev?.kind === "tool") emitTool?.(ev.tool);
                else if (ev?.kind === "plan") emitPlan?.(ev.plan);
              }, signal || null);
            }) : null,
            listModels: () => workerHandle.invoke("listDriverModels", {driverId: spec.id}, 8_000),
          });
        } else if (kind === "translator" && ctx.providers) {
          ctx.providers.registerTranslator({
            ...spec,
            toUpstream: spec.hasRequest
              ? (request, context) => workerHandle.invoke("translateRequest", {translatorId: spec.id, request, context}, 15_000) : null,
            fromUpstream: spec.hasResponse
              ? (response, context) => workerHandle.invoke("translateResponse", {translatorId: spec.id, response, context}, 15_000) : null,
            fromUpstreamChunk: spec.hasChunk
              ? (chunk, context) => workerHandle.invoke("translateChunk", {translatorId: spec.id, chunk, context}, 10_000) : null,
          });
        } else {
          throw new Error(`当前插件未获授权或不支持此注册类型：${kind}`);
        }
      },
    });
    rec.effects.push({cleanup: () => workerHandle.terminate(), label: `worker:${pluginId}`});
    const onSettings = next => { void workerHandle.invoke("updateSettings", {settings: next}, 3_000).catch(() => {}); };
    rec.settingsListeners.add(onSettings);
    rec.effects.push({cleanup: () => rec.settingsListeners.delete(onSettings), label: `worker-settings:${pluginId}`});
    await workerHandle.invoke("activate", {}, this.activateTimeoutMs);
  }

  /** 为同进程磁盘插件镜像当前代源码至独立缓存目录，彻底清除所有相对 import（如 ./helper.mjs）的 Node ESM 模块缓存。 */
  async #stageInProcessModuleDir(pluginId, dirReal, entryRel) {
    const pluginCacheDir = path.join(this.cacheRoot, pluginId);
    const stageName = `gen-${this.generationSeq}-${randomUUID().slice(0, 6)}`;
    const stageDir = path.join(pluginCacheDir, stageName);
    await fs.mkdir(stageDir, {recursive: true});

    // 清理上一代残留缓存目录，防止磁盘累积
    const prevDirs = await fs.readdir(pluginCacheDir, {withFileTypes: true}).catch(() => []);
    for (const e of prevDirs) {
      if (e.name !== stageName) {
        await fs.rm(path.join(pluginCacheDir, e.name), {recursive: true, force: true}).catch(() => {});
      }
    }

    const copyRecursive = async (srcDir, dstDir) => {
      const items = await fs.readdir(srcDir, {withFileTypes: true});
      for (const item of items) {
        if (item.name === "node_modules" || item.name === ".git") continue;
        const srcPath = path.join(srcDir, item.name);
        const dstPath = path.join(dstDir, item.name);
        if (item.isDirectory()) {
          await fs.mkdir(dstPath, {recursive: true});
          await copyRecursive(srcPath, dstPath);
        } else if (item.isFile()) {
          await fs.copyFile(srcPath, dstPath);
        } else if (item.isSymbolicLink()) {
          const resolved = await fs.realpath(srcPath).catch(() => null);
          if (resolved && isWithinRealRoot(resolved, dirReal)) {
            const st = await fs.stat(resolved).catch(() => null);
            if (st?.isFile()) await fs.copyFile(resolved, dstPath);
          }
        }
      }
    };
    await copyRecursive(dirReal, stageDir);

    // 若插件拥有 node_modules，以符号链接/联接方式复用，避免大体积复制且保持 ESM 包解析一致
    const nmSrc = path.join(dirReal, "node_modules");
    if (await fs.stat(nmSrc).then(s => s.isDirectory()).catch(() => false)) {
      const nmDst = path.join(stageDir, "node_modules");
      await fs.symlink(nmSrc, nmDst, process.platform === "win32" ? "junction" : "dir").catch(() => {});
    }
    const stagedEntry = path.resolve(stageDir, entryRel);
    if (!isWithinRealRoot(stagedEntry, path.resolve(stageDir))) {
      throw new Error("插件镜像入口路径越界");
    }
    return {stageDir, stagedEntry};
  }

  #activateRecord(rec) {
    return measure(rec, "activate", () => this.#activate(rec));
  }

  metrics(pluginId) {
    const rec = this.records.get(pluginId);
    if (!rec) throw new Error("未找到插件");
    return {pluginId, status: rec.status, generationId: this.generationId, activationMs: 0, calls: 0,
      errors: 0, lastMs: 0, maxMs: 0, totalMs: 0, recent: [], ...structuredClone(rec.metrics),
      recentLogs: rec.logs.slice(-20),
      rpcMethods: [...this.rpcs].filter(([, entry]) => entry.pluginId === pluginId)
        .map(([name]) => name.slice(("plugin." + pluginId + ".").length)),
      endpoints: [...(rec.endpoints?.keys() || [])]};
  }

  async #activate(rec) {
    const m = rec.manifest;
    // The settings editor is available even for disabled plugins and in safe mode.
    try {
      await this.#loadPluginSettings(rec);
    } catch {
      rec.status = "failed";
      rec.error = "无法读取插件配置，原文件已保留";
      this.#pushLog(rec, "error", rec.error);
      return;
    }
    if (this.state.safeMode && m.kind !== "core") {
      rec.status = "safe_mode_skipped";
      return;
    }
    if (!rec.enabled) {
      rec.status = "disabled";
      return;
    }
    const PRIVILEGED_EXPLICIT_CAPS = new Set(["mobile.control", "pc.control", "host.exec", "self_build", "secrets.local"]);
    const isRegisteredBuiltin = m.kind === "core" || this.builtinMap.has(m.id);
    const savedGrant = Array.isArray(this.state.grantedCaps[m.id])
      ? new Set(this.state.grantedCaps[m.id])
      : (!isRegisteredBuiltin
        ? new Set([...(m.capabilities?.required || []), ...(m.capabilities?.optional || [])].filter(c => !PRIVILEGED_EXPLICIT_CAPS.has(c)))
        : null);
    const neg = negotiateCapabilities(m, m.kind === "core" ? null : savedGrant);
    rec.grantedCapabilities = neg.granted;
    rec.degradedOptional = neg.degradedOptional;
    if (!neg.compatible) {
      rec.status = "incompatible";
      rec.error = [
        neg.missingRequired.length ? `宿主不支持能力：${neg.missingRequired.join(", ")}` : "",
        neg.deniedRequired.length ? `未授权必需能力：${neg.deniedRequired.join(", ")}` : "",
      ].filter(Boolean).join("；");
      return;
    }

    rec.abortController = new AbortController();
    rec.effects = [];
    rec.error = null;

    // 注册静态声明的 commands 与 panels（即便插件没有 JS 代码也能作为纯声明式插件工作）
    for (const cmd of neg.granted.includes("commands") ? m.contributes.commands : []) {
      const key = `${m.id}:${cmd.name}`;
      this.commands.set(key, {pluginId: m.id, ...cmd, handler: null});
      rec.effects.push({cleanup: () => this.commands.delete(key), label: `manifest-cmd:${cmd.name}`});
    }
    for (const p of neg.granted.includes("ui.panel") ? m.contributes.panels : []) {
      const key = `${m.id}:${p.id}`;
      this.panels.set(key, {pluginId: m.id, ...p, render: null});
      rec.effects.push({cleanup: () => this.panels.delete(key), label: `manifest-panel:${p.id}`});
    }

    try {
      let activateFn = rec.activate;
      if (!activateFn && m.entrypoint && rec.dir) {
        const entryAbs = path.resolve(rec.dir, m.entrypoint);
        const dirReal = await fs.realpath(rec.dir);
        const entryReal = await fs.realpath(entryAbs);
        if (!entryReal.startsWith(dirReal + path.sep)) throw new Error("插件入口符号链接越界，已拒绝加载");
        if (m.executionTier === "worker-isolated" || m.executionTier === "process-isolated") {
          await this.#activateInWorker(rec, entryReal, neg.granted);
          rec.status = "active";
          this.#pushLog(rec, "info", m.executionTier === "process-isolated" ? "已在受限进程中激活" : "已在独立线程中激活");
          return;
        }
        const entryRel = path.relative(dirReal, entryReal);
        const {stageDir, stagedEntry} = await this.#stageInProcessModuleDir(m.id, dirReal, entryRel);
        rec.effects.push({
          cleanup: () => fs.rm(stageDir, {recursive: true, force: true}).catch(() => {}),
          label: `module-cache:${m.id}`,
        });
        const modUrl = pathToFileURL(stagedEntry).href;
        const mod = await withTimeout(import(modUrl), this.activateTimeoutMs, `导入插件 ${m.id}`);
        activateFn = mod.activate || mod.apply || mod.default?.activate || mod.default;
      }
      const ctx = this.#buildContext(rec, neg.granted);
      if (typeof activateFn === "function") {
        const ret = await withTimeout(Promise.resolve(activateFn(ctx)), this.activateTimeoutMs, `激活插件 ${m.id}`);
        if (typeof ret === "function") rec.effects.push({cleanup: ret, label: "activate-return"});
      }
      rec.status = "active";
      this.#pushLog(rec, "info", `已在 ${this.generationId} 激活`);
    } catch (err) {
      rec.status = "failed";
      rec.error = err?.message || String(err);
      this.#pushLog(rec, "error", `激活失败：${rec.error}`);
      await this.#runEffects(rec);
    }
  }

  async #runEffects(rec) {
    try { rec.abortController?.abort(); } catch {}
    rec.abortController = null;
    rec.settingsListeners.clear();
    const list = rec.effects.splice(0).reverse();
    for (const item of list) {
      try { await Promise.resolve(item.cleanup()); }
      catch (err) { this.#pushLog(rec, "warn", `清理 ${item.label} 异常：${err?.message || err}`); }
    }
  }

  async #deactivate(pluginId) {
    const rec = this.records.get(pluginId);
    if (!rec) return;
    await this.#runEffects(rec);
    if (rec.status === "active") rec.status = "disabled";
  }

  deactivate(pluginId, context) {
    return context === IN_MUTATION ? this.#deactivate(pluginId) : this.#mutate(() => this.#deactivate(pluginId));
  }

  dispose() {
    return this.#mutate(() => this.#dispose());
  }

  async #dispose() {
    for (const set of this.activeDriverRuns.values()) {
      for (const ac of set) {
        try { ac.abort(new Error("插件内核已关闭")); } catch {}
      }
    }
    this.activeDriverRuns.clear();
    for (const rec of [...this.records.values()].reverse()) {
      await this.#runEffects(rec);
    }
    this.records.clear();
    this.services.clear();
    this.commands.clear();
    this.rpcs.clear();
    this.panels.clear();
    this.surfaces.clear();
    this.uiSlots.clear();
    this.composerActions.clear();
    this.promptHooks.clear();
    this.observers.clear();
    this.drivers.clear();
    this.translators.clear();
  }

  /** 执行对话发送前受控钩子（异常与超时 3s 严格隔离，绝不阻塞主会话）。 */
  async runBeforePromptHooks(payload) {
    const set = this.promptHooks.get("beforePrompt");
    let text = String(payload?.text ?? "");
    const notices = [];
    if (!set || set.size === 0 || this.state.safeMode) return {text, notices};
    const onlyId = payload?.onlyPluginId ? String(payload.onlyPluginId).trim() : "";
    const deadline = Date.now() + 3_500;
    for (const entry of [...set]) {
      if (onlyId && entry.pluginId !== onlyId) continue;
      if (this.circuitBreaker.isOpen(entry.pluginId)) continue;
      const remain = deadline - Date.now();
      if (remain <= 50) break;
      try {
        const res = await withTimeout(Promise.resolve(entry.fn(deepFreeze({...payload, text}))), Math.min(3_000, remain), `beforePrompt:${entry.pluginId}`);
        this.circuitBreaker.recordSuccess(entry.pluginId);
        if (res && typeof res === "object") {
          if (typeof res.text === "string") text = res.text.slice(0, 262_144);
          if (typeof res.prepend === "string" && res.prepend.trim()) text = `${res.prepend.trim()}\n\n${text}`.slice(0, 262_144);
          if (typeof res.append === "string" && res.append.trim()) text = `${text}\n\n${res.append.trim()}`.slice(0, 262_144);
          if (typeof res.notice === "string" && res.notice.trim()) notices.push({pluginId: entry.pluginId, message: res.notice.trim()});
        }
      } catch (err) {
        const cb = this.circuitBreaker.recordFailure(entry.pluginId);
        const rec = this.records.get(entry.pluginId);
        if (rec) this.#pushLog(rec, "warn", `beforePrompt 钩子异常${cb.tripped ? "（已触发熔断）" : ""}：${err?.message || err}`);
      }
    }
    return {text, notices};
  }

  /** 执行对话回复后受控钩子（单插件异常隔离 + 熔断保护）。 */
  async runAfterResponseHooks(payload) {
    const set = this.promptHooks.get("afterResponse");
    const notices = [];
    if (!set || set.size === 0 || this.state.safeMode) return {notices};
    const onlyId = payload?.onlyPluginId ? String(payload.onlyPluginId).trim() : "";
    for (const entry of [...set]) {
      if (onlyId && entry.pluginId !== onlyId) continue;
      if (this.circuitBreaker.isOpen(entry.pluginId)) continue;
      try {
        const res = await withTimeout(
          Promise.resolve(entry.fn(deepFreeze({...payload}))),
          3_000,
          `afterResponse:${entry.pluginId}`,
        );
        this.circuitBreaker.recordSuccess(entry.pluginId);
        if (res && typeof res.notice === "string" && res.notice.trim()) notices.push({pluginId: entry.pluginId, message: res.notice.trim()});
      } catch (err) {
        const cb = this.circuitBreaker.recordFailure(entry.pluginId);
        const rec = this.records.get(entry.pluginId);
        if (rec) this.#pushLog(rec, "warn", `afterResponse 钩子异常${cb.tripped ? "（已触发熔断）" : ""}：${err?.message || err}`);
      }
    }
    return {notices};
  }

  getService(name) {
    return this.services.get(name)?.impl;
  }

  /** 向所有订阅者投递不可变观察事件（单插件异常绝不影响核心流程）。 */
  emitObserve(topic, payload) {
    const set = this.observers.get(topic);
    if (!set || set.size === 0) return;
    const frozen = deepFreeze(structuredClone(payload ?? {}));
    for (const entry of [...set]) {
      try {
        const res = entry.fn(frozen);
        if (res && typeof res.catch === "function") {
          res.catch(err => {
            const rec = this.records.get(entry.pluginId);
            if (rec) this.#pushLog(rec, "warn", `观察事件 ${topic} 异步异常：${err?.message || err}`);
          });
        }
      } catch (err) {
        const rec = this.records.get(entry.pluginId);
        if (rec) this.#pushLog(rec, "warn", `观察事件 ${topic} 异常：${err?.message || err}`);
      }
    }
  }

  togglePlugin(pluginId, enabled) {
    return this.#mutate(() => this.#togglePlugin(pluginId, enabled));
  }

  async #togglePlugin(pluginId, enabled) {
    const rec = this.records.get(pluginId);
    if (!rec) throw new Error(`未找到插件：${pluginId}`);
    if (rec.manifest.kind === "core") throw new Error("核心内核插件不可停用");
    const want = Boolean(enabled);
    if (want && rec.status === "invalid") throw new Error(rec.error || "插件清单无效");
    const previous = this.state.enabled[pluginId];
    this.state.enabled[pluginId] = want;
    try { await this.saveState(); }
    catch (error) {
      if (previous === undefined) delete this.state.enabled[pluginId];
      else this.state.enabled[pluginId] = previous;
      throw error;
    }
    rec.enabled = want;
    this.#advanceGeneration();
    if (want) {
      if (this.state.safeMode) {
        rec.status = "safe_mode_skipped";
      } else {
        await this.#deactivate(pluginId);
        await this.#activateRecord(rec);
        if (rec.status === "active") await this.commitLastKnownGood().catch(() => {});
      }
    } else {
      await this.#deactivate(pluginId);
      rec.status = "disabled";
    }
    this.onNotify("plugins/changed", {generationId: this.generationId, pluginId, status: rec.status});
    return this.snapshot();
  }

  updateSettings(pluginId, nextSettings, expectedGenerationId) {
    return this.#mutate(() => {
      if (expectedGenerationId !== undefined && expectedGenerationId !== this.generationId) {
        throw new Error("插件已变化，请重新打开配置");
      }
      return this.#updateSettings(pluginId, nextSettings);
    });
  }

  async #updateSettings(pluginId, nextSettings) {
    const rec = this.records.get(pluginId);
    if (!rec) throw new Error(`未找到插件：${pluginId}`);
    if (!nextSettings || typeof nextSettings !== "object" || Array.isArray(nextSettings)) {
      throw new Error("插件配置必须是 JSON 对象");
    }
    // Native forms send only the visible fields. Preserve values owned by other plugin versions & masked secrets.
    const merged = mergePluginSettingsSafely(rec.manifest.settingsSchema, rec.settings, nextSettings);
    await writeJsonAtomic(path.join(this.configRoot, `${pluginId}.json`), merged);
    rec.settings = merged;
    const warn = err => this.#pushLog(rec, "warn", `配置变更回调异常：${err?.message || err}`);
    for (const fn of [...rec.settingsListeners]) {
      try { Promise.resolve(fn({...merged})).catch(warn); }
      catch (err) { warn(err); }
    }
    return {ok: true, settings: redactSecretSettings(merged, rec.manifest.settingsSchema)};
  }

  updateGrants(pluginId, grantedCapabilities, expectedGenerationId) {
    return this.#mutate(() => {
      if (expectedGenerationId !== undefined && expectedGenerationId !== this.generationId) {
        throw new Error("插件已变化，请重新打开权限设置");
      }
      return this.#updateGrants(pluginId, grantedCapabilities);
    });
  }

  async #updateGrants(pluginId, grantedCapabilities) {
    const rec = this.records.get(pluginId);
    if (!rec) throw new Error(`未找到插件：${pluginId}`);
    if (rec.manifest.kind === "core") throw new Error("核心内核插件无需修改授权");
    if (!Array.isArray(grantedCapabilities) || grantedCapabilities.some(cap => typeof cap !== "string")) {
      throw new Error("插件授权必须为能力名称列表");
    }
    const previous = this.state.grantedCaps[pluginId];
    this.state.grantedCaps[pluginId] = negotiateCapabilities(rec.manifest, new Set(grantedCapabilities)).granted;
    try { await this.saveState(); }
    catch (error) {
      if (previous === undefined) delete this.state.grantedCaps[pluginId];
      else this.state.grantedCaps[pluginId] = previous;
      throw error;
    }
    this.#advanceGeneration();
    if (rec.enabled && !this.state.safeMode) {
      await this.#deactivate(pluginId);
      await this.#activateRecord(rec);
    }
    this.onNotify("plugins/changed", {generationId: this.generationId, pluginId, status: rec.status});
    return this.snapshot();
  }

  setSafeMode(enabled) {
    return this.#mutate(() => this.#setSafeMode(enabled));
  }

  async #setSafeMode(enabled) {
    const previous = this.state.safeMode;
    this.state.safeMode = Boolean(enabled);
    try { await this.saveState(); }
    catch (error) { this.state.safeMode = previous; throw error; }
    const snap = await this.#boot();
    this.onNotify("plugins/changed", {generationId: this.generationId, generationSeq: this.generationSeq, safeMode: this.state.safeMode});
    return snap;
  }

  rollbackLastKnownGood() {
    return this.#mutate(() => this.#rollbackLastKnownGood());
  }

  async #rollbackLastKnownGood() {
    const lkg = await readJsonSafe(this.lkgFile, null);
    if (!validPluginState(lkg)) throw new Error("没有可恢复的有效插件状态");
    const previous = this.state;
    this.state = {safeMode: false, enabled: {...lkg.enabled}, grantedCaps: {...lkg.grantedCaps}, updatedAt: Date.now()};
    try { await this.saveState(); }
    catch (error) { this.state = previous; throw error; }
    const snap = await this.#boot();
    this.onNotify("plugins/changed", {generationId: this.generationId, generationSeq: this.generationSeq, rolledBack: true});
    return snap;
  }

  async #withLivePlugin({pluginId, expectedGenerationId}, operation, work) {
    const id = String(pluginId || "").trim();
    const original = this.records.get(id);
    const check = () => {
      if ((expectedGenerationId !== undefined && expectedGenerationId !== this.generationId) ||
          !original || original !== this.records.get(id) || original.status !== "active") {
        throw new Error("插件已变化或未运行，请重新打开页面");
      }
    };
    check();
    return measure(original, operation, async () => {
      const result = await work();
      check();
      return result;
    });
  }

  runCommand(input) {
    return this.#withLivePlugin(input, "runCommand", () => this.#runCommand(input));
  }

  async #runCommand({pluginId, command, args = "", cwd = null, sessionId = null}) {
    const key = `${pluginId}:${String(command || "").replace(/^\/+/, "")}`;
    const entry = this.commands.get(key);
    if (!entry) throw new Error(`未找到插件命令：${key}`);
    if (entry.handler) {
      return await withTimeout(
        Promise.resolve(entry.handler({args: String(args || ""), cwd: cwd || path.join(this.home, "workspace"), sessionId})),
        15_000,
        `执行插件命令 /${entry.name}`,
      );
    }
    if (entry.promptTemplate) {
      return {kind: "prompt", prompt: args ? `${entry.promptTemplate}\n${args}` : entry.promptTemplate};
    }
    return {kind: "notice", message: `命令 /${entry.name} 已执行`};
  }

  renderPanel(input) {
    return this.#withLivePlugin(input, "renderPanel", () => this.#renderPanel(input));
  }

  async #renderPanel({pluginId, panelId, cwd = null}) {
    const key = `${pluginId}:${panelId}`;
    const panel = this.panels.get(key);
    if (!panel) throw new Error(`未找到插件面板：${key}`);
    if (panel.render) {
      const rendered = await withTimeout(
        Promise.resolve(panel.render({cwd: cwd || path.join(this.home, "workspace")})),
        15_000,
        `渲染插件面板 ${panel.title}`,
      );
      if (typeof rendered === "string") return {title: panel.title, kind: "html", content: rendered};
      return {title: rendered?.title || panel.title, kind: rendered?.kind || "html", content: String(rendered?.content || rendered?.html || "")};
    }
    const rec = this.records.get(pluginId);
    if (panel.htmlFile && rec?.dir) {
      const abs = path.resolve(rec.dir, panel.htmlFile);
      const dirReal = await fs.realpath(rec.dir);
      const fileReal = await fs.realpath(abs);
      if (!fileReal.startsWith(dirReal + path.sep)) throw new Error("面板文件越界");
      const html = await fs.readFile(fileReal, "utf8");
      return {title: panel.title, kind: "html", content: html};
    }
    throw new Error("面板未提供渲染器或静态 HTML");
  }

  // IDs and method names can both contain dots. Verify the actual registration, not a string prefix.
  async invokeOwnedRpc({pluginId, method, params, expectedGenerationId}) {
    const full = "plugin." + pluginId + "." + method;
    const entry = this.rpcs.get(full);
    const check = () => {
      if (!expectedGenerationId || expectedGenerationId !== this.generationId) {
        throw new Error("插件已变化，请重新打开页面");
      }
      const rec = this.records.get(pluginId);
      if (!entry || entry.pluginId !== pluginId || this.rpcs.get(full) !== entry ||
          rec?.status !== "active" || !rec.grantedCapabilities.includes("rpc")) {
        throw new Error("当前插件未注册此 RPC");
      }
    };
    check();
    const hit = await this.invokeRpc(full, params);
    check();
    return hit.result;
  }

  async invokeRpc(method, params) {
    const entry = this.rpcs.get(method);
    if (!entry) return {handled: false};
    const result = await measure(this.records.get(entry.pluginId), "rpc", () =>
      withTimeout(Promise.resolve(entry.handler(params || {})), 20_000, `调用插件 RPC ${method}`));
    return {handled: true, result};
  }

  createLocalPlugin(params) {
    return this.#mutate(() => this.#createLocalPlugin(params));
  }

  async #createLocalPlugin({id, name, description = "", executionTier = "process-isolated", template = "basic"}) {
    const cleanId = String(id || "").trim().toLowerCase().replace(/[^a-z0-9._-]+/g, "-").replace(/^-+|-+$/g, "");
    if (!PLUGIN_ID_RE.test(cleanId)) throw new Error("插件 ID 必须为 2 至 64 个字符，仅限小写字母、数字、点、短横线和下划线");
    if (this.records.has(cleanId)) throw new Error(`插件 ID 已存在：${cleanId}`);
    const cleanName = String(name || cleanId).trim().slice(0, 60);
    const dir = path.join(this.pluginsRoot, cleanId);
    if (await fs.lstat(dir).catch(err => { if (err.code !== "ENOENT") throw err; })) {
      throw new Error(`插件目录已存在：${cleanId}`);
    }
    const {manifest, entryCode, initialGrants} = buildPluginScaffold({cleanId, cleanName, description, executionTier, template});
    return this.#installPluginBundle({manifest, files: {"index.mjs": entryCode}, grantedCapabilities: initialGrants});
  }

  removeLocalPlugin(pluginId) {
    return this.#mutate(() => this.#removeLocalPlugin(pluginId));
  }

  async #removeLocalPlugin(pluginId) {
    const cleanId = String(pluginId || "").trim();
    if (!PLUGIN_ID_RE.test(cleanId)) throw new Error(`无效插件 ID：${pluginId}`);
    const rec = this.records.get(cleanId);
    const diskDir = rec?.dir || path.join(this.pluginsRoot, cleanId);
    const hasDisk = await fs.stat(diskDir).then(s => s.isDirectory()).catch(() => false);
    if (!rec && !hasDisk) throw new Error(`未找到插件：${cleanId}`);
    if (rec && (!rec.dir || rec.manifest.kind === "core" || rec.manifest.kind === "builtin")) {
      throw new Error("仅可卸载本地或社区安装的运行时插件");
    }
    if (this.builtinMap.get(cleanId)?.manifest?.kind === "core") {
      throw new Error("核心内核插件不可卸载");
    }
    if (rec) await this.#deactivate(cleanId);
    await this.broker.vault.removeAll(cleanId).catch(() => {});
    this.circuitBreaker.reset(cleanId);
    await fs.rm(diskDir, {recursive: true, force: true});
    await fs.rm(path.join(this.dataRoot, `${cleanId}.json`), {force: true});
    await fs.rm(path.join(this.configRoot, `${cleanId}.json`), {force: true});
    await fs.rm(path.join(this.snapshotsRoot, cleanId), {recursive: true, force: true});
    await fs.rm(path.join(this.cacheRoot, cleanId), {recursive: true, force: true});
    delete this.state.enabled[cleanId];
    delete this.state.grantedCaps[cleanId];
    await this.saveState();
    this.snapshotCounts.delete(cleanId);
    await this.reloadPlugin(cleanId, IN_MUTATION);
    return this.snapshot();
  }

  #capabilityState(manifest) {
    const saved = this.state.grantedCaps[manifest.id];
    const grant = negotiateCapabilities(manifest,
      manifest.kind !== "core" && Array.isArray(saved) ? new Set(saved) : null);
    return {
      configuredCapabilities: grant.granted,
      unsupportedCapabilities: [
        ...grant.missingRequired,
        ...grant.degradedOptional.filter(c => c.reason === "unsupported").map(c => c.capability),
      ],
    };
  }

  // Report only normalized metadata. Never echo sources, settings or logs to the review sheet.
  previewPluginBundle({manifest, files = {}}) {
    return this.#mutate(async () => {
      const checked = await this.validatePluginCandidate({manifest, files});
      if (!checked.ok) throw new Error(checked.errors.join("\n"));
      const m = checked.normalizedManifest;
      const current = this.records.get(m.id);
      if (this.builtinMap.has(m.id) || current?.manifest.kind === "builtin") throw new Error("不能替换内置插件");
      const caps = negotiateCapabilities(m);
      if (!caps.compatible) throw new Error(`不支持必需能力 ${caps.missingRequired.join("、")}`);
      const {id, name, version, description, author, executionTier, capabilities, entrypoint} = m;
      return {
        manifest: {id, name, version, description, author, executionTier, capabilities, entrypoint,
          bridgeTargets: m.bridgeTargets, bridgeClients: m.bridgeClients, flows: m.flows,
          allowedDomains: m.allowedDomains, workspaceScopes: m.workspaceScopes, uiSlots: m.contributes?.uiSlots || []},
        previous: current ? {
          version: current.manifest.version, enabled: current.enabled,
          ...this.#capabilityState(current.manifest),
        } : null,
        expectedGenerationId: this.generationId,
        safeMode: this.state.safeMode,
        unsupportedCapabilities: caps.degradedOptional.map(c => c.capability),
        warnings: checked.warnings,
        fileCount: Object.keys(checked.cleanFiles).length,
      };
    });
  }

  /** Android imports and local templates use the same preflight, staged swap and recovery as source updates. */
  installPluginBundle(params) {
    return this.#mutate(() => this.#installPluginBundle(params));
  }

  async #installPluginBundle({manifest, files = {}, grantedCapabilities, expectedGenerationId}) {
    if (expectedGenerationId !== undefined && expectedGenerationId !== this.generationId) {
      throw new Error("插件已变化，请重新预览并确认安装");
    }
    const checked = validatePluginManifest(manifest, {allowCore: false});
    if (!checked.ok) throw new Error(`插件清单校验失败：${checked.errors.join("；")}`);
    const m = checked.manifest;
    if (this.builtinMap.has(m.id) || this.records.get(m.id)?.manifest?.kind === "builtin") {
      throw new Error(`禁止覆盖核心或内置插件：${m.id}`);
    }
    if (grantedCapabilities !== undefined &&
        (!Array.isArray(grantedCapabilities) || grantedCapabilities.some(cap => typeof cap !== "string"))) {
      throw new Error("插件授权必须为能力名称列表");
    }
    const requested = grantedCapabilities ?? this.state.grantedCaps[m.id];
    const grants = negotiateCapabilities(m, Array.isArray(requested) ? new Set(requested) : null);
    if (!grants.compatible) {
      throw new Error(`缺少必需能力：${[...grants.missingRequired, ...grants.deniedRequired].join("、")}`);
    }
    const result = await this.#applyPluginSourceUpdate({pluginId: m.id, manifest, files, note: "导入前自动快照", fromInstall: true},
      grantedCapabilities === undefined ? undefined : grants.granted);
    if (!result.ok) {
      const prefix = result.validation?.errors.some(e => e.startsWith("[安全拦截:")) ? "静态安全检查未通过 · " : "";
      const recovery = result.rollbackError ? "。恢复失败，" + result.rollbackError : "";
      void emitPluginSecurityEvent({eventType: "plugin_install", pluginId: m.id, outcome: "deny", operation: "installPluginBundle", error: prefix + result.error});
      throw new Error(prefix + result.error + recovery);
    }
    void emitPluginSecurityEvent({eventType: "plugin_install", pluginId: m.id, outcome: "allow", operation: "installPluginBundle", metadata: {version: m.version, granted: grants.granted}});
    return result.snapshot;
  }

  /** 将已安装的本地/社区 Host 插件导出为标准可上传分享包（用于提交至共享资源仓库 AI 审查）。 */
  exportPluginBundle(pluginId) {
    return this.#mutate(() => this.#exportPluginBundle(pluginId));
  }

  async #exportPluginBundle(pluginId) {
    const rec = this.records.get(pluginId);
    if (!rec || !rec.dir) throw new Error(`未找到可导出的本地插件：${pluginId}`);
    const manifest = JSON.parse(await fs.readFile(path.join(rec.dir, MANIFEST_FILENAME), "utf8"));
    const files = await this.#readDirFiles(rec.dir);
    if (Buffer.byteLength(JSON.stringify({manifest, files})) > 7 * 1024 * 1024) throw new Error("插件包不能超过 7 MB");
    return {
      id: rec.manifest.id,
      kind: "host_plugin",
      name: rec.manifest.name,
      version: rec.manifest.version,
      description: rec.manifest.description,
      payload: {manifest, files},
    };
  }

  async #refreshSnapshotCounts() {
    const counts = new Map();
    const dirs = await fs.readdir(this.snapshotsRoot, {withFileTypes: true}).catch(() => []);
    for (const d of dirs) {
      if (!d.isDirectory()) continue;
      const snaps = await fs.readdir(path.join(this.snapshotsRoot, d.name), {withFileTypes: true}).catch(() => []);
      counts.set(d.name, snaps.filter(s => s.isDirectory()).length);
    }
    this.snapshotCounts = counts;
  }

  async #readDirFiles(dir) {
    const files = {};
    let count = 0;
    async function walk(cur, prefix = "") {
      const entries = await fs.readdir(cur, {withFileTypes: true});
      for (const e of entries) {
        const rel = prefix ? prefix + "/" + e.name : e.name;
        if (rel === MANIFEST_FILENAME || rel === "package-lock.json" || e.name === "node_modules" || e.name === ".git") continue;
        const abs = path.join(cur, e.name);
        if (e.isDirectory()) {
          await walk(abs, rel);
          continue;
        }
        if (!e.isFile()) throw new Error("无法备份非普通文件 " + rel);
        if (++count > 32) throw new Error("插件最多包含 32 个文件");
        if ((await fs.stat(abs)).size > 256 * 1024) throw new Error("文件超过 256 KB 上限 " + rel);
        const buf = await fs.readFile(abs);
        if (!isUtf8(buf)) throw new Error("仅支持 UTF-8 文本文件 " + rel);
        if (rel === "__proto__") throw new Error("非法文件名 " + rel);
        const text = buf.toString("utf8");
        if (rel === "package.json") {
          try {
            const parsedPkg = JSON.parse(text);
            if (parsedPkg && parsedPkg._purrcatGeneratedDeps === true) continue;
          } catch {}
        }
        files[rel] = text;
      }
    }
    await walk(dir);
    return files;
  }

  /** 读取磁盘插件完整 Manifest 与全部源码文件，供 Agent 检查与增量升级。 */
  readPluginSource(pluginId, expectedGenerationId) {
    return this.#mutate(async () => {
      if (expectedGenerationId !== undefined && expectedGenerationId !== this.generationId) throw new Error("插件已变化，请重新载入源码");
      return {...await this.#readPluginSource(pluginId), generationId: this.generationId};
    });
  }

  async #readPluginSource(pluginId) {
    const cleanId = String(pluginId || "").trim();
    const rec = this.records.get(cleanId);
    if (!rec) throw new Error(`未找到插件：${cleanId}`);
    if (rec.manifest.kind === "core") throw new Error("核心内核插件已锁定，不可读取覆写");
    if (!rec.dir) {
      return {
        pluginId: cleanId,
        isBuiltin: rec.manifest.kind === "builtin",
        overriddenBuiltin: false,
        manifest: rec.manifest,
        files: {},
        note: "当前为内置原版插件；如需由 Agent 覆写升级，可直接调用 apply 传入新的 manifest 与 index.mjs。",
      };
    }
    const manifest = JSON.parse(await fs.readFile(path.join(rec.dir, MANIFEST_FILENAME), "utf8"));
    const files = await this.#readDirFiles(rec.dir);
    return {
      pluginId: cleanId,
      dirPath: rec.dir,
      isBuiltin: this.builtinMap.has(cleanId),
      overriddenBuiltin: Boolean(rec.overriddenBuiltin),
      manifest,
      files,
    };
  }

  /** 列出指定插件的历史源码快照（按时间倒序）。 */
  async listSourceSnapshots(pluginId) {
    const cleanId = String(pluginId || "").trim();
    if (!PLUGIN_ID_RE.test(cleanId)) throw new Error(`无效插件 ID：${pluginId}`);
    const baseDir = path.join(this.snapshotsRoot, cleanId);
    const entries = await fs.readdir(baseDir, {withFileTypes: true}).catch(() => []);
    const list = [];
    for (const e of entries) {
      if (!e.isDirectory()) continue;
      const meta = await readJsonSafe(path.join(baseDir, e.name, "meta.json"), null);
      if (meta) {
        list.push({
          id: e.name,
          pluginId: cleanId,
          version: String(meta.version || "0.0.0"),
          createdAt: Number(meta.createdAt || 0),
          note: String(meta.note || ""),
          fileCount: Number(meta.fileCount || 0),
        });
      }
    }
    list.sort((a, b) => b.createdAt - a.createdAt);
    this.snapshotCounts.set(cleanId, list.length);
    return list;
  }

  /** 清理插件目录源码但保留 node_modules 与受管依赖清单，防止热升级/回滚破坏已安装的第三方 npm 包。 */
  async #clearPluginSourceFiles(dir, {preservePackageJson = true} = {}) {
    const entries = await fs.readdir(dir, {withFileTypes: true}).catch(() => []);
    for (const e of entries) {
      if (e.name === "node_modules" || e.name === "package-lock.json") continue;
      if (preservePackageJson && e.name === "package.json") continue;
      await fs.rm(path.join(dir, e.name), {recursive: true, force: true}).catch(() => {});
    }
  }

  /** 在修改/升级前归档插件完整源码目录为可回滚快照（单插件最多保留 10 份）。 */
  async createSourceSnapshot(pluginId, note = "自动快照") {
    const cleanId = String(pluginId || "").trim();
    if (!PLUGIN_ID_RE.test(cleanId)) throw new Error(`无效插件 ID：${pluginId}`);
    const dir = path.join(this.pluginsRoot, cleanId);
    const exists = await fs.stat(dir).then(s => s.isDirectory()).catch(() => false);
    if (!exists) return null;
    const manifestRaw = JSON.parse(await fs.readFile(path.join(dir, MANIFEST_FILENAME), "utf8"));
    if (!manifestRaw || manifestRaw.id !== cleanId) throw new Error("无法备份插件清单 " + cleanId);
    const files = await this.#readDirFiles(dir);
    const createdAt = Date.now();
    const snapId = `${createdAt}-${randomUUID().slice(0, 6)}`;
    const snapDir = path.join(this.snapshotsRoot, cleanId, snapId);
    const filesDir = path.join(snapDir, "files");
    await fs.mkdir(filesDir, {recursive: true});
    await writeJsonAtomic(path.join(filesDir, MANIFEST_FILENAME), manifestRaw, 0o644);
    for (const [rel, content] of Object.entries(files)) {
      const abs = path.resolve(filesDir, rel);
      if (!abs.startsWith(path.resolve(filesDir) + path.sep)) continue;
      await fs.mkdir(path.dirname(abs), {recursive: true});
      await atomicWriteTextFile(abs, content, {captureCheckpoint: false, preserveMetadata: false, defaultMode: 0o644});
    }
    await writeJsonAtomic(path.join(snapDir, "meta.json"), {
      id: snapId,
      pluginId: cleanId,
      version: String(manifestRaw?.version || "0.0.0"),
      createdAt,
      note: String(note || "自动快照").slice(0, 140),
      fileCount: Object.keys(files).length + 1,
    }, 0o644);

    // 清理超量旧快照，保留最近 10 份
    const all = await this.listSourceSnapshots(cleanId);
    if (all.length > 10) {
      for (const old of all.slice(10)) {
        await fs.rm(path.join(this.snapshotsRoot, cleanId, old.id), {recursive: true, force: true}).catch(() => {});
      }
      this.snapshotCounts.set(cleanId, 10);
    }
    return snapId;
  }

  /** 预检门禁：校验非核心边界 + Manifest + 路径安全 + 静态安全审计 + `node --check` 语法校验。 */
  async validatePluginCandidate({pluginId, manifest: rawManifest, files = {}}) {
    const errors = [];
    const warnings = [];
    const checkedFiles = [];

    const id = String(pluginId || rawManifest?.id || "").trim();
    if (!PLUGIN_ID_RE.test(id)) errors.push(`无效插件 ID：${id || "空"}`);
    const existingBuiltin = this.builtinMap.get(id);
    if (existingBuiltin?.manifest?.kind === "core" || String(rawManifest?.kind || "").toLowerCase() === "core") {
      errors.push(`禁止覆盖或冒用核心插件 ${id}`);
    }

    const effectiveRaw = {...(rawManifest && typeof rawManifest === "object" ? rawManifest : {}), id};
    if (!effectiveRaw.kind || effectiveRaw.kind === "core") {
      effectiveRaw.kind = existingBuiltin ? "local" : (rawManifest?.kind || "local");
    }
    const mCheck = validatePluginManifest(effectiveRaw, {allowCore: false});
    if (!mCheck.ok) errors.push(...mCheck.errors);

    const fileEntries = Object.entries(files && typeof files === "object" ? files : {});
    if (fileEntries.length > 32) errors.push("插件最多包含 32 个文件");

    const cleanFiles = {};
    for (const [rawRel, rawContent] of fileEntries) {
      const input = String(rawRel || "").replace(/\\/g, "/");
      const rel = path.posix.normalize(input);
      if (!input || path.win32.isAbsolute(input) || input.split("/").includes("..") ||
          rel === "." || rel.endsWith("/") || rel === "__proto__" || rel === "package-lock.json" ||
          rel.split("/").some(part => part === "node_modules" || part === ".git") ||
          rel.toLowerCase() === MANIFEST_FILENAME || Object.hasOwn(cleanFiles, rel)) {
        errors.push(`非法文件路径：${rawRel}`);
        continue;
      }
      const text = String(rawContent ?? "");
      if (Buffer.byteLength(text, "utf8") > 256 * 1024) {
        errors.push(`文件 ${rel} 超过 256 KB 上限`);
        continue;
      }
      cleanFiles[rel] = text;
    }

    if (mCheck.manifest?.entrypoint && !Object.hasOwn(cleanFiles, path.posix.normalize(mCheck.manifest.entrypoint))) {
      errors.push(`缺少声明的入口文件：${mCheck.manifest.entrypoint}`);
    }

    // 静态安全审计（复用 ai-reviewer.mjs 14 条恶意代码与越权规则）
    const sec = scanStaticSecurity({
      id: id || "invalid.plugin",
      kind: "host_plugin",
      name: String(effectiveRaw.name || id || "plugin"),
      version: String(effectiveRaw.version || "1.0.0"),
      description: String(effectiveRaw.description || ""),
      payload: {manifest: effectiveRaw, files: cleanFiles},
    }, {maxBytes: 7 * 1024 * 1024});
    for (const f of sec.findings || []) {
      if (f.severity === "critical" || f.severity === "high") {
        errors.push(`[安全拦截:${f.ruleId}] ${f.title} · ${f.location}`);
      } else {
        warnings.push(`[安全提示:${f.ruleId}] ${f.title} · ${f.location}`);
      }
    }

    // 对所有 JS / MJS / CJS 源码执行真实 `node --check` 语法校验
    const jsEntries = Object.entries(cleanFiles).filter(([rel]) => /\.(?:mjs|js|cjs)$/i.test(rel));
    if (jsEntries.length > 0 && errors.length === 0) {
      const tmpDir = await fs.mkdtemp(path.join(os.tmpdir(), "galiais-plugchk-"));
      try {
        for (const [rel, code] of jsEntries) {
          const abs = path.resolve(tmpDir, rel);
          await fs.mkdir(path.dirname(abs), {recursive: true});
          await fs.writeFile(abs, code, "utf8");
          try {
            await execFileAsync(process.execPath, ["--check", abs], {timeout: 6_000});
            checkedFiles.push(rel);
          } catch (synErr) {
            const msg = String(synErr?.stderr || synErr?.message || "语法检查失败").trim().slice(0, 320);
            errors.push(`${rel} 语法错误 · ${msg}`);
          }
        }
      } finally {
        await fs.rm(tmpDir, {recursive: true, force: true}).catch(() => {});
      }
    }

    return {
      ok: errors.length === 0,
      errors,
      warnings,
      securityFindings: sec.findings || [],
      checkedFiles,
      normalizedManifest: mCheck.manifest,
      cleanFiles,
    };
  }

  /** 单插件增量热重载：仅反激活并重新导入目标插件，不干扰其他正常插件与运行中会话。 */
  reloadPlugin(pluginId, context) {
    return context === IN_MUTATION ? this.#reloadPlugin(pluginId) : this.#mutate(() => this.#reloadPlugin(pluginId));
  }

  async #reloadPlugin(pluginId) {
    const cleanId = String(pluginId || "").trim();
    if (!PLUGIN_ID_RE.test(cleanId)) throw new Error(`无效插件 ID：${pluginId}`);
    const existing = this.records.get(cleanId);
    const builtinEntry = this.builtinMap.get(cleanId);
    if (builtinEntry?.manifest.kind === "core" || existing?.manifest?.kind === "core") {
      throw new Error("核心内核插件不可单独热重载");
    }
    // Parse before tearing down the running instance. A malformed on-disk edit must not
    // leave an apparently active plugin with an empty registration table.
    const diskDir = path.join(this.pluginsRoot, cleanId);
    const raw = await readJsonSafe(path.join(diskDir, MANIFEST_FILENAME), undefined);
    if (!this.stateError) await this.loadState();
    let rec;
    if (raw !== undefined) {
      const checked = validatePluginManifest(raw, {allowCore: false});
      if (!checked.ok) throw new Error(`插件清单校验失败：${checked.errors.join("；")}`);
      if (checked.manifest.id !== cleanId) throw new Error("清单中的插件 ID 与当前插件不一致");
      rec = this.#createRecord(checked.manifest, {
        dir: diskDir, activate: null, enabled: this.state.enabled[cleanId] ?? true, overriddenBuiltin: Boolean(builtinEntry),
      });
    } else if (builtinEntry) {
      const enabled = this.state.enabled[cleanId] ?? true;
      rec = this.#createRecord(builtinEntry.manifest, {
        dir: null, activate: builtinEntry.activate, enabled, overriddenBuiltin: false,
      });
    }

    this.#advanceGeneration();
    if (existing) await this.#runEffects(existing);
    if (!rec) {
      this.records.delete(cleanId);
      this.onNotify("plugins/changed", {generationId: this.generationId, generationSeq: this.generationSeq, pluginId: cleanId, removed: true});
      return {plugin: null, generationId: this.generationId, generationSeq: this.generationSeq};
    }

    this.records.set(cleanId, rec);
    await this.#activateRecord(rec);
    await this.listSourceSnapshots(cleanId).catch(() => {});
    if (!this.state.safeMode && rec.status === "active") {
      await this.commitLastKnownGood().catch(() => {});
    }
    this.onNotify("plugins/changed", {generationId: this.generationId, generationSeq: this.generationSeq, pluginId: cleanId, status: rec.status});
    const snap = this.snapshot();
    return {
      plugin: snap.plugins.find(p => p.id === cleanId) || null,
      generationId: this.generationId,
      generationSeq: this.generationSeq,
      snapshot: snap,
    };
  }

  /** 将已完整写好的暂存目录原子替换到目标插件目录，并在失败时尽量恢复原目录（保留 node_modules）。 */
  async #atomicSwapPluginDir(dir, stageDir, {existedBefore, preservePackageJson}) {
    const preserveNames = ["node_modules", "package-lock.json", ...(preservePackageJson ? ["package.json"] : [])];
    const backupDir = existedBefore ? path.join(this.pluginsRoot, `.${path.basename(dir)}.bak-${randomUUID().slice(0, 8)}`) : null;
    const movedIntoDir = [];
    let movedOldToBackup = false;
    let movedStageToDir = false;
    try {
      if (backupDir) {
        await fs.rename(dir, backupDir);
        movedOldToBackup = true;
      }
      // A null stage selects the packaged builtin. Keep the old directory until it starts.
      if (stageDir === null) return {backupDir, movedIntoDir};
      await fs.rename(stageDir, dir);
      movedStageToDir = true;
      if (backupDir) {
        for (const name of preserveNames) {
          const src = path.join(backupDir, name);
          const dst = path.join(dir, name);
          const exists = await fs.lstat(src).then(() => true).catch(() => false);
          if (!exists) continue;
          const dstExists = await fs.lstat(dst).then(() => true).catch(() => false);
          if (dstExists) continue;
          await fs.rename(src, dst);
          movedIntoDir.push(name);
        }
      }
      return {backupDir, movedIntoDir};
    } catch (swapErr) {
      // 发生任何文件系统异常时尝试还原旧目录，并如实抛出恢复状态
      const restoreErrors = [];
      for (const name of movedIntoDir) {
        await fs.rename(path.join(dir, name), path.join(backupDir, name)).catch(e => restoreErrors.push(`还原 ${name} 失败：${e?.message || e}`));
      }
      if (movedStageToDir) {
        await fs.rm(dir, {recursive: true, force: true}).catch(e => restoreErrors.push(`清理半成品目录失败：${e?.message || e}`));
      }
      if (movedOldToBackup) {
        await fs.rename(backupDir, dir).catch(e => restoreErrors.push(`恢复备份目录失败：${e?.message || e}`));
      }
      if (stageDir !== null) await fs.rm(stageDir, {recursive: true, force: true}).catch(() => {});
      const err = new Error(swapErr?.message || String(swapErr));
      err.rollbackSucceeded = restoreErrors.length === 0;
      err.rollbackError = restoreErrors.length ? restoreErrors.join("；") : null;
      throw err;
    }
  }

  async #activateStagedPlugin(id, dir, stageDir, options, persistState, grants) {
    const previousEnabled = this.state.enabled[id];
    const previousGrants = this.state.grantedCaps[id];
    const previousStatus = this.records.get(id)?.status;
    const dataSnapshot = await capturePluginDataSnapshot(id, {dataRoot: this.dataRoot, configRoot: this.configRoot}).catch(() => null);
    const expectedStatus = enabled => this.state.safeMode ? "safe_mode_skipped" : enabled ? "active" : "disabled";
    const reloadChecked = async (enabled, present = true, allowStatus = null) => {
      const result = await this.reloadPlugin(id, IN_MUTATION);
      const expected = present ? expectedStatus(enabled) : undefined;
      const actual = result.plugin?.status;
      if (actual !== expected && (!allowStatus || actual !== allowStatus)) {
        const error = new Error(result.plugin?.error || "插件状态异常：" + (actual ?? "missing"));
        error.logs = result.plugin?.recentLogs || [];
        throw error;
      }
      return result;
    };

    let swap;
    try {
      swap = await this.#atomicSwapPluginDir(dir, stageDir, options);
      if (persistState) {
        this.state.enabled[id] = previousEnabled ?? true;
        if (grants !== undefined) this.state.grantedCaps[id] = grants;
        await this.saveState();
      }
      const allowSameIncompatible = grants === undefined && previousStatus === "incompatible" ? "incompatible" : null;
      const result = await reloadChecked(previousEnabled ?? true, true, allowSameIncompatible);
      if (swap.backupDir) await fs.rm(swap.backupDir, {recursive: true, force: true}).catch(() => {});
      return {ok: true, rolledBack: false, ...result,
        ...(result.plugin.status === "safe_mode_skipped" ? {safeModeSkipped: true} : {})};
    } catch (error) {
      if (!swap) return {ok: false, error: error.message, rolledBack: Boolean(error.rollbackSucceeded), rollbackError: error.rollbackError};
      const errors = [];
      let directoryRestored = false;
      try {
        for (const name of swap.movedIntoDir) await fs.rename(path.join(dir, name), path.join(swap.backupDir, name));
        if (stageDir !== null) await fs.rename(dir, stageDir);
        if (swap.backupDir) await fs.rename(swap.backupDir, dir);
        directoryRestored = true;
        if (stageDir !== null) await fs.rm(stageDir, {recursive: true, force: true});
      } catch (err) { errors.push("还原目录失败：" + err.message); }
      if (dataSnapshot) {
        await restorePluginDataSnapshot(dataSnapshot).catch(err => errors.push("还原数据配置失败：" + err.message));
      }
      if (persistState) {
        if (previousGrants === undefined) delete this.state.grantedCaps[id];
        else this.state.grantedCaps[id] = previousGrants;
        if (previousEnabled === undefined) delete this.state.enabled[id];
        else this.state.enabled[id] = previousEnabled;
        try { await this.saveState(); }
        catch (err) { errors.push("还原启用状态失败：" + err.message); }
      }
      if (directoryRestored) {
        const restoreAllow = (previousStatus === "incompatible" || previousStatus === "failed") ? previousStatus : null;
        try { await reloadChecked(previousEnabled ?? true, options.existedBefore || this.builtinMap.has(id), restoreAllow); }
        catch (err) { errors.push("重新加载原版本失败：" + err.message); }
      }
      return {ok: false, error: error.message || String(error), logs: error.logs || [],
        rolledBack: !errors.length, rollbackError: errors.join("；") || null};
    }
  }

  /** Agent 自升级原子流水线：预检 → 归档源码快照 → 完整写暂存目录 → 原子目录切换 → 单插件增量热重载 → 激活失败真回滚并如实报告结果。 */
  applyPluginSourceUpdate(params) {
    return this.#mutate(() => this.#applyPluginSourceUpdate(params));
  }

  /** 增量单文件补丁编辑（无需全量重传整包文件，避免漏传删除其他源码）。 */
  patchPluginFile(params) {
    return this.#mutate(() => this.#patchPluginFile(params));
  }

  async #patchPluginFile({pluginId, filePath, content = null, oldText = null, newText = null, replaceAll = false, deleteFile = false, note = "", dryRun = false, expectedGenerationId, fromControlBus = false}) {
    if (expectedGenerationId !== undefined && expectedGenerationId !== this.generationId) throw new Error("插件已变化，请重新载入源码");
    const cleanId = String(pluginId || "").trim();
    const src = await this.#readPluginSource(cleanId);
    const rel = String(filePath || "").trim().replace(/\\/g, "/").replace(/^\/+/, "");
    if (!rel || rel.includes("..") || rel === MANIFEST_FILENAME) {
      throw new Error(`非法补丁文件路径：${filePath}`);
    }
    const nextFiles = {...src.files};
    if (deleteFile) {
      if (!Object.prototype.hasOwnProperty.call(nextFiles, rel)) throw new Error(`待删除文件不存在：${rel}`);
      delete nextFiles[rel];
    } else if (typeof content === "string") {
      nextFiles[rel] = content;
    } else if (typeof oldText === "string" && typeof newText === "string") {
      const existing = nextFiles[rel];
      if (typeof existing !== "string") throw new Error(`目标文件不存在：${rel}`);
      if (!existing.includes(oldText)) throw new Error(`未在 ${rel} 中找到匹配的 oldText`);
      nextFiles[rel] = replaceAll ? existing.split(oldText).join(newText) : existing.replace(oldText, newText);
    } else {
      throw new Error("patch 需要提供 content、oldText+newText 或 deleteFile: true");
    }
    return await this.#applyPluginSourceUpdate({
      pluginId: cleanId,
      manifest: src.manifest,
      files: nextFiles,
      note: note || `增量编辑 ${rel}`,
      dryRun,
      expectedGenerationId: expectedGenerationId ?? this.generationId,
      fromControlBus,
    });
  }

  async #applyPluginSourceUpdate({pluginId, manifest: rawManifest, files = {}, note = "", dryRun = false, expectedGenerationId, fromControlBus = false, fromInstall = false}, grants) {
    if (expectedGenerationId !== undefined && this.generationId !== expectedGenerationId) throw new Error("插件已变化，请重新载入源码");
    const cleanId = String(pluginId || rawManifest?.id || "").trim();
    const prevRec = this.records.get(cleanId);
    if (fromControlBus && prevRec?.manifest?.executionTier && rawManifest && typeof rawManifest === "object" && !rawManifest.executionTier) {
      rawManifest = {...rawManifest, executionTier: prevRec.manifest.executionTier};
    }
    const validation = await this.validatePluginCandidate({pluginId: cleanId, manifest: rawManifest, files});
    if (!validation.ok) {
      return {ok: false, rolledBack: false, validation, error: validation.errors.join("；")};
    }
    if (dryRun) {
      return {ok: true, dryRun: true, rolledBack: false, validation};
    }
    const previous = this.records.get(cleanId)?.manifest;
    const next = validation.normalizedManifest;
    const tierRank = {"process-isolated": 0, "worker-isolated": 1, "trusted-in-process": 2};
    const policyKeys = ["capabilities", "bridgeClients", "bridgeTargets", "flows", "dependencies", "allowedDomains", "workspaceScopes"];
    const policyChanged = Boolean(previous) && policyKeys.some(k => JSON.stringify(previous[k]) !== JSON.stringify(next[k]));
    if (expectedGenerationId !== undefined) {
      if (!previous || rawManifest.id !== cleanId || previous.executionTier !== next.executionTier || policyChanged) {
        throw new Error("运行方式或授权已变化，请从插件中心重新导入并确认");
      }
    } else if (!fromInstall && grants === undefined) {
      if (fromControlBus && !previous && next.executionTier === "trusted-in-process") {
        throw new Error("不可通过控制总线直接创建主线程信任插件，请使用隔离运行方式或从插件中心导入");
      }
      if (previous) {
        if ((tierRank[next.executionTier] ?? 2) > (tierRank[previous.executionTier] ?? 2)) {
          throw new Error("不可通过源码更新提升插件运行层级，请从插件中心重新导入并确认");
        }
        const PRIV_CAPS = new Set(["mobile.control", "pc.control", "host.exec", "self_build", "secrets.local"]);
        const prevCapSet = new Set([...(previous.capabilities?.required || []), ...(previous.capabilities?.optional || [])]);
        const addedPrivCap = [...next.capabilities.required, ...next.capabilities.optional].some(c => PRIV_CAPS.has(c) && !prevCapSet.has(c));
        const localSafeEvolve = fromControlBus && previous.kind === "local" && !addedPrivCap && JSON.stringify(previous.allowedDomains) === JSON.stringify(next.allowedDomains);
        if (addedPrivCap || (!localSafeEvolve && previous.executionTier !== "trusted-in-process" && Array.isArray(this.state.grantedCaps[cleanId]) && policyChanged)) {
          throw new Error("隔离插件的授权配置不可通过源码更新修改，请从插件中心重新导入并确认");
        }
        if (localSafeEvolve && Array.isArray(this.state.grantedCaps[cleanId])) grants = [...new Set([...this.state.grantedCaps[cleanId], ...next.capabilities.required.filter(c => !PRIV_CAPS.has(c))])];
      }
    }

    await fs.mkdir(this.pluginsRoot, {recursive: true});
    const dir = path.join(this.pluginsRoot, cleanId);
    const existedBefore = await fs.stat(dir).then(s => s.isDirectory()).catch(() => false);
    const snapshotId = existedBefore ? await this.createSourceSnapshot(cleanId, note || "升级前自动快照") : null;

    const hasExplicitPkgJson = Object.prototype.hasOwnProperty.call(validation.cleanFiles, "package.json");
    const manifestToWrite = {
      ...rawManifest,
      id: cleanId,
      kind: rawManifest?.kind === "community" ? "community" : "local",
    };

    // 第一阶段：全部写入独立暂存目录，写入失败绝不破坏线上插件目录
    const stageDir = path.join(this.pluginsRoot, `.${cleanId}.stage-${randomUUID().slice(0, 8)}`);
    try {
      await fs.mkdir(stageDir, {recursive: true});
      await writeJsonAtomic(path.join(stageDir, MANIFEST_FILENAME), manifestToWrite, 0o644);
      for (const [rel, content] of Object.entries(validation.cleanFiles)) {
        const abs = path.resolve(stageDir, rel);
        if (!isWithinRealRoot(abs, path.resolve(stageDir))) {
          throw new Error(`非法文件路径越界：${rel}`);
        }
        await fs.mkdir(path.dirname(abs), {recursive: true});
        await atomicWriteTextFile(abs, content, {captureCheckpoint: false, preserveMetadata: false, defaultMode: 0o644});
      }
    } catch (writeErr) {
      await fs.rm(stageDir, {recursive: true, force: true}).catch(() => {});
      return {
        ok: false,
        rolledBack: false,
        snapshotId,
        error: `暂存失败，原插件未更改。${writeErr?.message || writeErr}`,
        validation,
      };
    }

    const result = await this.#activateStagedPlugin(cleanId, dir, stageDir,
      {existedBefore, preservePackageJson: !hasExplicitPkgJson}, true, grants);
    return {...result, snapshotId, validation};
  }

  /** 将插件源码恢复至指定历史快照并立即增量热重载（先写暂存目录再原子切换，保留已安装的 node_modules）。 */
  rollbackSourceSnapshot(pluginId, snapshotId, expectedGenerationId) {
    return this.#mutate(() => {
      if (expectedGenerationId !== undefined && expectedGenerationId !== this.generationId) throw new Error("插件已变化，请重新检查快照");
      return this.#rollbackSourceSnapshot(pluginId, snapshotId);
    });
  }

  async #rollbackSourceSnapshot(pluginId, snapshotId = null) {
    const cleanId = String(pluginId || "").trim();
    if (!PLUGIN_ID_RE.test(cleanId)) throw new Error(`无效插件 ID：${pluginId}`);
    if (snapshotId !== null && snapshotId !== undefined && String(snapshotId).trim() !== "" && !SNAPSHOT_ID_RE.test(String(snapshotId).trim())) {
      throw new Error(`非法快照 ID：${snapshotId}`);
    }
    const snaps = await this.listSourceSnapshots(cleanId);
    if (!snaps.length) throw new Error(`插件 ${cleanId} 暂无可回滚的源码快照`);
    const target = snapshotId ? snaps.find(s => s.id === String(snapshotId).trim()) : snaps[0];
    if (!target) throw new Error(`未找到快照：${snapshotId}`);
    const srcFilesDir = path.join(this.snapshotsRoot, cleanId, target.id, "files");
    const dstDir = path.join(this.pluginsRoot, cleanId);
    const snapManifestRaw = await readJsonSafe(path.join(srcFilesDir, MANIFEST_FILENAME), null);
    if (!snapManifestRaw) throw new Error("快照缺少清单文件，无法安全回滚");
    const snapFiles = await this.#readDirFiles(srcFilesDir);
    const snapCheck = await this.validatePluginCandidate({pluginId: cleanId, manifest: snapManifestRaw, files: snapFiles});
    if (!snapCheck.ok) {
      throw new Error(`快照未通过安全校验，拒绝回滚：${snapCheck.errors.join("；")}`);
    }
    const curManifest = this.records.get(cleanId)?.manifest;
    const tierRank = {"process-isolated": 0, "worker-isolated": 1, "trusted-in-process": 2};
    if (curManifest && (tierRank[snapCheck.normalizedManifest.executionTier] ?? 2) > (tierRank[curManifest.executionTier] ?? 2)) {
      throw new Error("拒绝回滚：目标快照运行层级高于当前版本，请从插件中心重新导入确认");
    }
    const snapHasPkg = await fs.stat(path.join(srcFilesDir, "package.json")).then(s => s.isFile()).catch(() => false);
    const existedBefore = await fs.stat(dstDir).then(s => s.isDirectory()).catch(() => false);
    const stageDir = path.join(this.pluginsRoot, `.${cleanId}.rollback-${randomUUID().slice(0, 8)}`);
    await fs.mkdir(this.pluginsRoot, {recursive: true});
    try {
      await fs.cp(srcFilesDir, stageDir, {recursive: true});
    } catch (cpErr) {
      await fs.rm(stageDir, {recursive: true, force: true}).catch(() => {});
      throw cpErr;
    }
    const result = await this.#activateStagedPlugin(cleanId, dstDir, stageDir,
      {existedBefore, preservePackageJson: !snapHasPkg}, false);
    if (result.ok && typeof this.onRollbackSync === "function") {
      await Promise.resolve(this.onRollbackSync(cleanId, target)).catch(() => {});
    }
    return {...result, snapshotId: target.id, ...(result.ok ? {restoredVersion: target.version} : {})};
  }

  /** 移除非 core 内置插件的磁盘覆写目录并恢复 APK 原版内置插件。 */
  restoreBuiltinPlugin(pluginId) {
    return this.#mutate(() => this.#restoreBuiltinPlugin(pluginId));
  }

  async #restoreBuiltinPlugin(pluginId) {
    const cleanId = String(pluginId || "").trim();
    if (!this.builtinMap.has(cleanId) || this.builtinMap.get(cleanId)?.manifest?.kind === "core") {
      throw new Error(`插件 ${cleanId} 不是可恢复的内置可选插件`);
    }
    const dir = path.join(this.pluginsRoot, cleanId);
    const existedBefore = await fs.stat(dir).then(s => s.isDirectory()).catch(err => {
      if (err.code !== "ENOENT") throw err;
      return false;
    });
    if (existedBefore) await this.createSourceSnapshot(cleanId, "恢复内置原版前自动备份");
    const result = await this.#activateStagedPlugin(cleanId, dir, null, {existedBefore}, false);
    if (!result.ok) {
      throw new Error(result.rollbackError ? result.error + "。恢复失败，" + result.rollbackError : result.error);
    }
    return result;
  }

  /** 现场烟测插件命令、面板渲染或自定义 RPC，供 Agent 改完立刻自验。 */
  async testPlugin({pluginId, expectedGenerationId = this.generationId, kind = "command", target = "", args = "", params = {}, cwd = null}) {
    const cleanId = String(pluginId || "").trim();
    const rec = this.records.get(cleanId);
    if (!rec) throw new Error(`未找到插件：${cleanId}`);
    if (rec.status !== "active") {
      return {ok: false, kind, target, durationMs: 0, error: `插件当前未激活 · status=${rec.status}：${rec.error || ""}`, recentLogs: rec.logs.slice(-15)};
    }
    const started = Date.now();
    try {
      let result;
      if (kind === "panel") {
        const panelId = target || [...this.panels.values()].find(p => p.pluginId === cleanId)?.id;
        if (!panelId) throw new Error("插件未注册任何面板");
        result = await this.renderPanel({pluginId: cleanId, panelId, cwd, expectedGenerationId});
        result = {title: result.title, kind: result.kind, contentLength: result.content.length, preview: result.content.slice(0, 4000)};
      } else if (kind === "rpc") {
        const prefix = "plugin." + cleanId + ".";
        const method = target.startsWith(prefix) ? target.slice(prefix.length) : target;
        result = await this.invokeOwnedRpc({pluginId: cleanId, method, params, expectedGenerationId});
      } else if (kind === "slot") {
        const slotId = target || [...this.uiSlots.values()].find(s => s.pluginId === cleanId)?.id;
        if (!slotId) throw new Error("插件未注册任何 UI 槽位");
        result = await this.renderSlot({pluginId: cleanId, slotId, cwd, context: params || {}, expectedGenerationId});
      } else if (kind === "hook") {
        const stage = String(target || "beforePrompt").trim();
        if (stage === "afterResponse") {
          result = await this.runAfterResponseHooks({text: String(params?.text ?? args ?? "sample response"), cwd, agentId: "test", sessionId: "smoke-test", onlyPluginId: cleanId});
        } else {
          result = await this.runBeforePromptHooks({text: String(params?.text ?? args ?? "sample prompt"), cwd, agentId: "test", sessionId: "smoke-test", onlyPluginId: cleanId});
        }
      } else {
        const cmdName = String(target || [...this.commands.values()].find(c => c.pluginId === cleanId)?.name || "").replace(/^\/+/, "");
        if (!cmdName) throw new Error("插件未注册任何命令");
        result = await this.runCommand({pluginId: cleanId, command: cmdName, args, cwd, expectedGenerationId});
      }
      return {ok: true, kind, target, durationMs: Date.now() - started, result, recentLogs: rec.logs.slice(-10)};
    } catch (err) {
      return {ok: false, kind, target, durationMs: Date.now() - started, error: err?.message || String(err), recentLogs: rec.logs.slice(-15)};
    }
  }

  /** 渲染插件声明式原生 Compose SDUI 页面，并进行严格 AST 安全校验。 */
  renderSurface(input) {
    return this.#withLivePlugin(input, "renderSurface", () => this.#renderSurface(input));
  }

  async #renderSurface({pluginId, surfaceId, cwd = null, params = {}}) {
    const cleanId = String(pluginId || "").trim();
    const key = `${cleanId}:${String(surfaceId || "").trim()}`;
    const entry = this.surfaces.get(key);
    if (!entry || typeof entry.render !== "function") throw new Error(`未找到原生页面：${key}`);
    const tree = await withTimeout(Promise.resolve(entry.render({cwd: cwd || path.join(this.home, "workspace"), params: params || {}})), 10_000, `渲染原生页面 ${entry.title}`);
    const check = validateSduiTree(tree);
    if (!check.ok) throw new Error(`SDUI 结构无效：${check.errors.join("；")}`);
    const rawRefreshMs = Number(tree.refreshIntervalMs ?? 0);
    const refreshIntervalMs = Number.isFinite(rawRefreshMs) && rawRefreshMs > 0 ? Math.min(60_000, Math.max(1_000, Math.round(rawRefreshMs))) : 0;
    return {pluginId: cleanId, surfaceId: entry.id, title: String(tree.title || entry.title), subtitle: String(tree.subtitle || ""), nodes: Array.isArray(tree.nodes) ? tree.nodes : (Array.isArray(tree.children) ? tree.children : []), nodeCount: check.nodeCount, refreshIntervalMs};
  }

  /** 渲染动态原生槽位（例如 home.banner 卡片，返回 null 或空 nodes 时宿主自动隐藏）。 */
  renderSlot(input) {
    return this.#withLivePlugin(input, "renderSlot", () => this.#renderSlot(input));
  }

  async #renderSlot({pluginId, slotId, cwd = null, context = {}}) {
    const cleanId = String(pluginId || "").trim();
    const key = `${cleanId}:${String(slotId || "").trim()}`;
    const entry = this.uiSlots.get(key);
    if (!entry) throw new Error(`未找到原生槽位：${key}`);
    if (typeof entry.render !== "function") {
      return {pluginId: cleanId, slotId: entry.id, slot: entry.slot, label: entry.label, badge: entry.badge, nodes: []};
    }
    const tree = await withTimeout(Promise.resolve(entry.render({cwd: cwd || path.join(this.home, "workspace"), context: context || {}})), 8_000, `渲染槽位 ${entry.slot}:${entry.id}`);
    if (!tree) return {pluginId: cleanId, slotId: entry.id, slot: entry.slot, hidden: true, nodes: []};
    const check = validateSduiTree(tree);
    if (!check.ok) throw new Error(`槽位 SDUI 结构无效：${check.errors.join("；")}`);
    const rawRefreshMs = Number(tree.refreshIntervalMs ?? 0);
    const refreshIntervalMs = Number.isFinite(rawRefreshMs) && rawRefreshMs > 0 ? Math.min(60_000, Math.max(1_000, Math.round(rawRefreshMs))) : 0;
    return {pluginId: cleanId, slotId: entry.id, slot: entry.slot, title: String(tree.title || entry.label || ""), subtitle: String(tree.subtitle || ""), nodes: Array.isArray(tree.nodes) ? tree.nodes : (Array.isArray(tree.children) ? tree.children : []), hidden: false, refreshIntervalMs};
  }

  /** 烟测插件原生 SDUI 页面，校验全部节点与动作契约。 */
  async testPluginSdui({pluginId, expectedGenerationId = this.generationId, surfaceId = "", cwd = null, params = {}}) {
    const cleanId = String(pluginId || "").trim();
    const sid = String(surfaceId || "").trim() || [...this.surfaces.values()].find(s => s.pluginId === cleanId)?.id;
    if (!sid) return {ok: false, error: `插件 ${cleanId} 未注册任何原生 SDUI 页面`};
    const started = Date.now();
    try {
      const rendered = await this.renderSurface({pluginId: cleanId, surfaceId: sid, cwd, params, expectedGenerationId});
      return {ok: true, durationMs: Date.now() - started, ...rendered};
    } catch (err) {
      return {ok: false, durationMs: Date.now() - started, error: err?.message || String(err)};
    }
  }

  /** 调用插件注册的可执行动态 Agent 驱动（支持实时流式 chunk / thought / tool / plan 以及中途取消）。 */
  botDriverBinding(driverId) {
    if (typeof driverId !== "string" || driverId.includes("..") ||
        /^(?:codex$|claude$|antigravity$|pi$|agent-hub$|(?:cx|cc|cl|ag|pi)_)/.test(driverId)) return null;
    const entry = this.drivers.get(driverId);
    const rec = this.records.get(entry?.pluginId);
    if (!entry?.executable || entry.builtin || !rec?.enabled || this.state.safeMode || rec.status !== "active" ||
        !rec.sourceDigest || rec.manifest.executionTier !== "process-isolated" || rec.abortController?.signal.aborted !== false) return null;
    const caps = rec.grantedCapabilities;
    if (!caps.includes("agent.driver") || !caps.includes("bot.driver") ||
        caps.some(cap => !ALWAYS_GRANTED_CAPABILITIES.has(cap) && cap !== "agent.driver" && cap !== "bot.driver" && cap !== "llm.invoke")) return null;
    const identity = [entry.pluginId, driverId, rec.sourceDigest, rec.manifest.version, [...caps].sort()];
    return entry.pluginId + ":" + createHash("sha256").update(JSON.stringify(identity)).digest("hex");
  }

  invokePluginDriver(input) {
    const driver = this.drivers.get(String(input.driverId || "").trim().toLowerCase());
    return measure(this.records.get(driver?.pluginId), "driver", () => this.#invokePluginDriver(input));
  }

  async #invokePluginDriver({driverId, botBinding, sessionId = "", prompt = "", cwd = null, model = null, history = [], onEvent = null, signal = null}) {
    const cleanId = String(driverId || "").trim().toLowerCase();
    const entry = this.drivers.get(cleanId);
    if (!entry || typeof entry.execute !== "function") {
      throw new Error(`未找到可执行动态 Agent 驱动：${cleanId}`);
    }
    if (botBinding != null && this.botDriverBinding(cleanId) !== botBinding) throw new Error("Bot 驱动已变化，请重新选择插件");
    const runKey = `${cleanId}:${String(sessionId || "")}`;
    const runAbort = new AbortController();
    let runSet = this.activeDriverRuns.get(runKey);
    if (!runSet) { runSet = new Set(); this.activeDriverRuns.set(runKey, runSet); }
    runSet.add(runAbort);

    const onExternalAbort = () => {
      if (!runAbort.signal.aborted) runAbort.abort(signal?.reason || new Error("用户中断了会话"));
    };
    if (signal) {
      if (signal.aborted) onExternalAbort();
      else signal.addEventListener("abort", onExternalAbort, {once: true});
    }

    const chunks = [];
    const thoughts = [];
    const tools = [];
    const plans = [];
    const MAX_DRIVER_EVENT_BYTES = 8 * 1024 * 1024;
    let bufferedBytes = 0;
    const acceptBytes = val => {
      const sz = typeof val === "string" ? Buffer.byteLength(val, "utf8") : Buffer.byteLength(JSON.stringify(val ?? ""), "utf8");
      if (bufferedBytes + sz > MAX_DRIVER_EVENT_BYTES) return false;
      bufferedBytes += sz;
      return true;
    };
    try {
      const execPromise = new Promise((resolve, reject) => {
        const onRunAbort = () => resolve({text: "", stopReason: "cancelled"});
        if (runAbort.signal.aborted) { onRunAbort(); return; }
        runAbort.signal.addEventListener("abort", onRunAbort, {once: true});
        Promise.resolve(entry.execute({
          sessionId: String(sessionId || ""),
          prompt: String(prompt || ""),
          cwd: cwd || path.join(this.home, "workspace"),
          model: model || null,
          history: Array.isArray(history) ? history : [],
          signal: runAbort.signal,
          emitChunk: t => { if (runAbort.signal.aborted) return; const s = String(t ?? ""); if (s && acceptBytes(s)) { chunks.push(s); onEvent?.({kind: "chunk", text: s}); } },
          emitThought: t => { if (runAbort.signal.aborted) return; const s = String(t ?? ""); if (s && acceptBytes(s)) { thoughts.push(s); onEvent?.({kind: "thought", text: s}); } },
          emitTool: tool => { if (runAbort.signal.aborted) return; if (tool && acceptBytes(tool)) { tools.push(tool); onEvent?.({kind: "tool", tool}); } },
          emitPlan: plan => { if (runAbort.signal.aborted) return; if (plan && acceptBytes(plan)) { plans.push(plan); onEvent?.({kind: "plan", plan}); } },
        })).then(
          v => { runAbort.signal.removeEventListener("abort", onRunAbort); resolve(v); },
          e => { runAbort.signal.removeEventListener("abort", onRunAbort); reject(e); },
        );
      });
      const res = await withTimeout(execPromise, 120_000, `执行动态 Agent 驱动 ${cleanId}`);
      const cancelled = runAbort.signal.aborted || res?.stopReason === "cancelled";
      const finalText = (typeof res === "string" ? res : (typeof res?.text === "string" ? res.text : "")) || chunks.join("");
      return {
        text: finalText,
        stopReason: cancelled ? "cancelled" : (res?.stopReason || "end_turn"),
        usage: res?.usage || null,
        chunks,
        thoughts,
        tools,
        plans,
      };
    } finally {
      if (signal) signal.removeEventListener("abort", onExternalAbort);
      const set = this.activeDriverRuns.get(runKey);
      if (set) {
        set.delete(runAbort);
        if (set.size === 0) this.activeDriverRuns.delete(runKey);
      }
    }
  }

  /** 主动中断指定动态 Agent 驱动会话的执行（通知同进程驱动与隔离 Worker 停止输出）。 */
  cancelPluginDriver(driverId, sessionId = "") {
    const cleanId = String(driverId || "").trim().toLowerCase();
    const sid = String(sessionId || "");
    let cancelledCount = 0;
    for (const [k, set] of this.activeDriverRuns.entries()) {
      const match = sid ? k === `${cleanId}:${sid}` : k.startsWith(`${cleanId}:`);
      if (!match) continue;
      for (const ac of [...set]) {
        if (!ac.signal.aborted) {
          ac.abort(new Error("用户中断了会话"));
          cancelledCount++;
        }
      }
    }
    return {ok: true, cancelledCount};
  }

  async listPluginDriverModels(driverId) {
    const cleanId = String(driverId || "").trim().toLowerCase();
    const entry = this.drivers.get(cleanId);
    if (!entry) throw new Error(`未找到 Agent 驱动：${cleanId}`);
    if (typeof entry.listModels !== "function") return [];
    const list = await withTimeout(Promise.resolve(entry.listModels()), 8_000, `列出驱动 ${cleanId} 模型`);
    return Array.isArray(list) ? list : [];
  }

  /** 执行热插拔 LLM 协议转换器（供 provider-gateway 动态接入新服务商协议，支持全量与逐帧真流式转换）。 */
  async translateProviderRequest({translatorId, request, context = {}}) {
    const tid = String(translatorId || "").trim().toLowerCase();
    const tr = this.translators.get(tid);
    if (!tr || typeof tr.toUpstream !== "function") throw new Error(`未找到协议转换器：${tid}`);
    return await measure(this.records.get(tr.pluginId), "translateRequest", () => withTimeout(Promise.resolve(tr.toUpstream(request, context)), 15_000, `协议请求转换 ${tid}`));
  }

  async translateProviderResponse({translatorId, response, context = {}}) {
    const tid = String(translatorId || "").trim().toLowerCase();
    const tr = this.translators.get(tid);
    if (!tr) throw new Error(`未找到协议转换器：${tid}`);
    if (typeof tr.fromUpstream !== "function") return response;
    return await measure(this.records.get(tr.pluginId), "translateResponse", () => withTimeout(Promise.resolve(tr.fromUpstream(response, context)), 15_000, `协议响应转换 ${tid}`));
  }

  async translateProviderChunk({translatorId, chunk, context = {}}) {
    const tid = String(translatorId || "").trim().toLowerCase();
    const tr = this.translators.get(tid);
    if (!tr) throw new Error(`未找到协议转换器：${tid}`);
    if (typeof tr.fromUpstreamChunk !== "function") return chunk;
    return await measure(this.records.get(tr.pluginId), "translateChunk", () => withTimeout(Promise.resolve(tr.fromUpstreamChunk(chunk, context)), 15_000, `协议流式分块转换 ${tid}`));
  }

  /** 烟测动态 Agent 驱动或协议转换器。 */
  async testPluginDriverOrTranslator({kind = "driver", id = "", prompt = "ping", request = {}, response = {}, cwd = null}) {
    const started = Date.now();
    try {
      if (kind === "translator") {
        const translatedReq = await this.translateProviderRequest({translatorId: id, request, context: {dryRun: true}});
        const translatedRes = response && Object.keys(response).length
          ? await this.translateProviderResponse({translatorId: id, response, context: {dryRun: true}})
          : null;
        return {ok: true, kind, id, durationMs: Date.now() - started, translatedRequest: translatedReq, translatedResponse: translatedRes};
      }
      const models = await this.listPluginDriverModels(id).catch(() => []);
      const out = await this.invokePluginDriver({driverId: id, sessionId: "smoke-test", prompt, cwd});
      return {ok: true, kind: "driver", id, durationMs: Date.now() - started, models, result: out};
    } catch (err) {
      return {ok: false, kind, id, durationMs: Date.now() - started, error: err?.message || String(err)};
    }
  }

  /** 受控单插件 npm 依赖安装（严格校验包名 + 强制 --ignore-scripts 防安装期恶意脚本 + 遵循镜像源设置）。 */
  async installPluginDependencies({pluginId, packages = [], dryRun = false}) {
    const cleanId = String(pluginId || "").trim();
    const cleanPkgs = [];
    for (const raw of (Array.isArray(packages) ? packages : [])) {
      const spec = String(raw || "").trim();
      if (!NPM_PKG_SPEC_RE.test(spec)) throw new Error(`非法 npm 包名规范：${spec}`);
      cleanPkgs.push(spec);
    }
    if (cleanPkgs.length === 0) throw new Error("请至少指定一个 npm 包名");
    if (cleanPkgs.length > 12) throw new Error("单次最多安装 12 个依赖包");
    if (dryRun) {
      const rec = this.records.get(cleanId);
      if (!rec || !rec.dir || rec.manifest.kind === "core") {
        throw new Error(`仅可为磁盘本地/社区/覆写插件安装依赖：${cleanId}`);
      }
      if (!rec.grantedCapabilities.includes("deps.npm")) {
        throw new Error(`插件 ${cleanId} 未获得 deps.npm 有效授权，拒绝安装依赖`);
      }
      return {ok: true, dryRun: true, pluginId: cleanId, packages: cleanPkgs, dir: rec.dir};
    }
    return this.#mutate(async () => {
      const rec = this.records.get(cleanId);
      if (!rec || !rec.dir || rec.manifest.kind === "core") {
        throw new Error(`仅可为磁盘本地/社区/覆写插件安装依赖：${cleanId}`);
      }
      if (!rec.grantedCapabilities.includes("deps.npm")) {
        throw new Error(`插件 ${cleanId} 未获得 deps.npm 有效授权，拒绝安装依赖`);
      }
      const pkgJsonPath = path.join(rec.dir, "package.json");
      const hasPkgJson = await fs.stat(pkgJsonPath).then(s => s.isFile()).catch(() => false);
      if (!hasPkgJson) {
        await writeJsonAtomic(pkgJsonPath, {_purrcatGeneratedDeps: true, name: cleanId.replace(/[^a-z0-9._-]/g, "-"), private: true, type: "module"}, 0o644);
      }
      const netCfg = await readDownloadNetwork().catch(() => null);
      const env = {...process.env, ...(netCfg ? downloadEnvironment(netCfg, process.env) : {})};
      const npmBin = process.platform === "win32" ? "npm.cmd" : "/opt/galiais-codex/usr/lib/chatgpt/resources/npm";
      const resolvedNpm = (process.platform !== "win32" && !(await fs.stat(npmBin).then(s => s.isFile()).catch(() => false))) ? "npm" : npmBin;
      const started = Date.now();
      const {stdout, stderr} = await execFileAsync(
        resolvedNpm,
        ["install", "--omit=dev", "--ignore-scripts", "--no-audit", "--no-fund", ...cleanPkgs],
        {cwd: rec.dir, env, timeout: 60_000, maxBuffer: 2 * 1024 * 1024},
      );
      this.#pushLog(rec, "info", `已安装依赖：${cleanPkgs.join(", ")}`);
      return {
        ok: true,
        pluginId: cleanId,
        packages: cleanPkgs,
        durationMs: Date.now() - started,
        output: String(stdout || stderr || "").trim().slice(0, 1000),
      };
    });
  }

  snapshot() {
    const sortSlots = list => list.sort((a, b) =>
      (Number(b.priority || 0) - Number(a.priority || 0)) ||
      String(a.pluginId || "").localeCompare(String(b.pluginId || "")) ||
      String(a.id || "").localeCompare(String(b.id || "")));
    const plugins = [];
    for (const rec of this.records.values()) {
      const m = rec.manifest;
      const cmds = [...this.commands.values()]
        .filter(c => c.pluginId === m.id)
        .map(({name, description, promptTemplate}) => ({name, description, hasHandler: !promptTemplate}));
      const panels = [...this.panels.values()]
        .filter(p => p.pluginId === m.id)
        .map(({id, title, description}) => ({id, title, description}));
      const surfaces = [...this.surfaces.values()]
        .filter(s => s.pluginId === m.id)
        .map(({id, title, description}) => ({pluginId: m.id, id, title, description}));
      const uiSlots = sortSlots([...this.uiSlots.values()]
        .filter(s => s.pluginId === m.id)
        .map(({id, slot, priority, label, description, badge, surfaceId, panelId, command, routes, alignment, offsetX, offsetY, draggable, displayMode, render}) => ({
          pluginId: m.id, id, slot, priority: priority ?? 0, label, description, badge, surfaceId, panelId, command,
          routes: routes || [], alignment: alignment || "bottomEnd", offsetX: offsetX ?? 0, offsetY: offsetY ?? 0,
          draggable: Boolean(draggable), displayMode: displayMode || "", hasRender: typeof render === "function",
        })));
      const actions = [...this.composerActions.values()]
        .filter(a => a.pluginId === m.id)
        .map(({id, label, description, command, panelId}) => ({id, label, description, command, panelId}));
      const translators = [...this.translators.values()]
        .filter(t => t.pluginId === m.id)
        .map(({id, name, description, baseProtocol, fromUpstreamChunk}) => ({
          pluginId: m.id, id, name, description, baseProtocol, streaming: typeof fromUpstreamChunk === "function",
        }));
      const providedServices = [...this.services.entries()]
        .filter(([, v]) => v.pluginId === m.id)
        .map(([k]) => k);
      plugins.push({
        id: m.id,
        name: m.name,
        version: m.version,
        description: m.description,
        author: m.author || "PurrCat",
        kind: m.kind,
        overriddenBuiltin: Boolean(rec.overriddenBuiltin),
        executionTier: m.executionTier,
        status: rec.status,
        enabled: rec.enabled,
        error: rec.error,
        dirPath: rec.dir || "",
        entrypoint: m.entrypoint || "",
        allowedDomains: m.allowedDomains || [],
        workspaceScopes: m.workspaceScopes || [],
        ...this.#capabilityState(m),
        snapshotCount: this.snapshotCounts.get(m.id) || 0,
        circuitBreaker: this.circuitBreaker.status(m.id),
        capabilities: m.capabilities,
        grantedCapabilities: rec.grantedCapabilities,
        degradedOptional: rec.degradedOptional,
        settingsSchema: m.settingsSchema,
        settings: redactSecretSettings(rec.settings, m.settingsSchema),
        commands: cmds,
        panels,
        surfaces,
        uiSlots,
        composerActions: actions,
        translators,
        services: providedServices,
        recentLogs: rec.logs.slice(-20),
      });
    }
    return {
      hostDescriptor: HOST_DESCRIPTOR,
      generationId: this.generationId,
      generationSeq: this.generationSeq,
      safeMode: this.state.safeMode,
      stateError: this.stateError || null,
      hasLastKnownGood: this.hasLastKnownGood,
      agentControlAvailable: Boolean(this.agentControlAvailable),
      pluginsRoot: this.pluginsRoot,
      drivers: [...this.drivers.values()].map(({execute: _e, listModels: _m, ...rest}) => ({...rest, botBinding: this.botDriverBinding(rest.id)})),
      translators: [...this.translators.values()].map(({toUpstream: _t, fromUpstream: _f, fromUpstreamChunk: _c, ...rest}) => ({
        ...rest,
        streaming: typeof _c === "function",
      })),
      surfaces: [...this.surfaces.values()].map(({render: _r, ...rest}) => rest),
      uiSlots: sortSlots([...this.uiSlots.values()].map(({render, ...rest}) => ({...rest, priority: rest.priority ?? 0, hasRender: typeof render === "function"}))),
      composerActions: [...this.composerActions.values()],
      plugins,
    };
  }
}
