import fs from "node:fs/promises"; import fsSync from "node:fs"; import {installDaemonTelemetry} from "./credential-redactor.mjs"; installDaemonTelemetry("claude-host");
import net from "node:net";
import path from "node:path";
import {pathToFileURL} from "node:url";
import {randomUUID, createHash} from "node:crypto";
import {execFile, spawn} from "node:child_process";
import {promisify} from "node:util";
import {claudeSessionMcp} from "./agent-config.mjs";
import {loadMcpServersForClaude} from "./extension-sync.mjs";
import {loadEffectiveUserEnv, syncEnvironmentSecretsOnly} from "./env-ssh-hub.mjs";
import {applyClaudeProviderEnv, resolveCliInstallation, bundledCliInstallation} from "./cli-components.mjs";
import {readDownloadNetwork, downloadEnvironment} from "./download-network.mjs";
import {captureFileCheckpoint, resolveSafeHomePath} from "./safe-file-io.mjs";
import {historyWindow, historyResponse, readHistoryChunk} from "./session-history.mjs";
import {claudeControlSession, claudeAttachmentMap, claudeAttachmentPrompts, claudeForkCheckpoint, interruptClaudeTurn, reloadClaudeMcp, applyClaudePermissionMode} from "./claude-turn-lifecycle.mjs";
import {createClaudeCcrQuery, ClaudeRemoteTransport, NativeRemoteControlDaemonManager, RemoteEndpointStore} from "./native-remote-bridges.mjs";
import {stripLocalOnlyToolsForRemote} from "./security-policy.mjs";
import {evaluatePreToolUse, PreToolAction} from "./pre-tool-gate.mjs";
import {getSharedSecurityEventLog} from "./hub-extensions.mjs";
import {createDelegateMcpHandler} from "./delegate-mcp.mjs";
import {createPluginControlMcpHandler} from "./plugin-mcp.mjs";
import {callHostControl} from "./galiais-ctl-client.mjs";
import {normalizeWebSearchConfig, webSearchConfigured, createWebSearchMcpHandler, WEB_SEARCH_TOOL_NAME} from "./web-search-proxy.mjs";
import {WEB_FETCH_TOOL_NAME} from "./web-fetch-proxy.mjs";
import {listClaudeSubagentsMerged, getClaudeSubagentMessagesMerged} from "./claude-subagents.mjs";
import {isSyntheticNonUserMessageText, isUserInitiatedInterruptMarkerText} from "./acp-driver.mjs";
import {
  DEFAULT_GALIAIS_ARTIFACTS_PROMPT,
  readLaunchControlSync,
  computeAgentControlFingerprint,
  resolveCustomSystemPromptTextSync,
  applyRuntimeEnvOverrides,
  hasActiveWireOverrides,
  readGatewayRuntimeSync,
} from "./agent-control.mjs";
net.setDefaultAutoSelectFamilyAttemptTimeout?.(500);
let installation = await resolveCliInstallation("claude");
// SSH uses the remote executable and does not require the phone SDK.
let sdkDirectory = installation.sdkDirectory;
let executable = installation.binary;
let sdk;
let fallbackWarning = installation.warning || null;

async function loadSdkForInstallation(inst) {
  return await import(`${inst.sdkDirectory}/sdk.mjs`);
}

if (installation.version) try {
  sdk = await loadSdkForInstallation(installation);
} catch (loadErr) {
  if (!installation.bundled) {
    const bundledInst = bundledCliInstallation("claude");
    if (!bundledInst.bundled) throw loadErr;
    fallbackWarning = `已更新的 Claude Code SDK · ${installation.version} 加载失败，已自动回退至内置版本 · ${bundledInst.version}：${loadErr?.message || loadErr}`;
    installation = bundledInst;
    sdkDirectory = installation.sdkDirectory;
    executable = installation.binary;
    sdk = await loadSdkForInstallation(installation);
  } else {
    throw loadErr;
  }
}
const delegateTools = new Set([
  "mcp__galiais__delegate_to_codex",
  "mcp__galiais__delegate_to_agent",
  "mcp__galiais__delegate_start",
  "mcp__galiais__delegate_wait",
  "mcp__galiais__delegate_status",
  "mcp__galiais__delegate_list",
]);

/**
 * 将 JSON-RPC 处理器封装为 Claude Agent SDK 原生进程内 MCP 服务器（type: "sdk"）：
 * 零子进程、零 Unix Socket、零 stdio 管道断流，在 claude-host.mjs 内存内直接响应。
 */
function createInProcessSdkMcpServer(name, handler, {alwaysLoad = false, timeout} = {}) {
  let activeTransport = null;
  return {
    type: "sdk",
    name,
    ...(alwaysLoad ? {alwaysLoad: true} : {}),
    ...(typeof timeout === "number" && timeout >= 1000 ? {timeout} : {}),
    instance: {
      async connect(transport) {
        activeTransport = transport;
        transport.onmessage = message => {
          void Promise.resolve(handler(message)).then(reply => {
            if (reply && !transport.isClosed) return transport.send(reply);
          }).catch(() => {});
        };
        await transport.start?.();
      },
      async close() {
        const t = activeTransport;
        activeTransport = null;
        if (t && !t.isClosed) await t.close?.();
      },
    },
  };
}
const ARTIFACTS_APPEND_PROMPT = DEFAULT_GALIAIS_ARTIFACTS_PROMPT;

function parseExtraCliArgsToRecord(argList) {
  const out = {};
  if (!Array.isArray(argList)) return out;
  for (let i = 0; i < argList.length; i++) {
    const token = String(argList[i] || "").trim();
    if (!token) continue;
    if (token.startsWith("--")) {
      const eq = token.indexOf("=");
      if (eq > 2) {
        out[token.slice(2, eq)] = token.slice(eq + 1);
      } else {
        const key = token.slice(2);
        const next = argList[i + 1];
        if (typeof next === "string" && next.trim() && !next.startsWith("-")) {
          out[key] = next;
          i++;
        } else {
          out[key] = null;
        }
      }
    }
  }
  return out;
}

function deepMergePlainSettings(base, patch, depth = 0) {
  if (depth > 8 || !patch || typeof patch !== "object" || Array.isArray(patch)) return base;
  const out = (base && typeof base === "object" && !Array.isArray(base)) ? {...base} : {};
  for (const [k, v] of Object.entries(patch)) {
    if (!k || k === "__proto__" || k === "constructor" || k === "prototype") continue;
    out[k] = (v && typeof v === "object" && !Array.isArray(v)) ? deepMergePlainSettings(out[k], v, depth + 1) : structuredClone(v);
  }
  return out;
}

/**
 * The custom provider's backend can't search by itself, so the CLI gets plain
 * function tools and the host searches and fetches. Claude Code's own
 * WebSearch/WebFetch are disallowed at open, since they would send server
 * tools the backend rejects.
 */
const WEB_SEARCH_APPEND_PROMPT = [
  "Web search is available through the `web_search` tool, which runs in the host and answers with the pages it found, each with its URL. Never claim you searched without calling it, and cite the URLs you use.",
  "A page can be read with the `web_fetch` tool, which runs in the host and returns the page's text (HTML as Markdown). A long page comes in parts: call it again with `offset` to read on.",
].join("\n");

/** The web tools' in-process MCP server; its config is held for the session's life. */
function webSearchToolServer(searchConfig, configError, options = {}) {
  return createInProcessSdkMcpServer("websearch", createWebSearchMcpHandler(searchConfig, configError, options), {alwaysLoad: true, timeout: 2 * 60 * 1000});
}

const maximumFrame = 8 * 1024 * 1024 - 1024;
const sessions = new Map(), prompts = new Map(), opening = new Set(), operations = new Set();
const pendingDeleteIds = new Set();
const prewarmedSpares = new Map(); // cwd -> {spare, createdAt, cwd}
const PREWARM_TTL_MS = 5 * 60 * 1000;
const remoteEndpoints = new RemoteEndpointStore();
const remoteControlDaemons = new NativeRemoteControlDaemonManager({
  onEvent: info => event("claude/remoteControlStatus", info),
});
let initialized = false, closing = false;

function disposePrewarmedSpare(key) {
  const entry = prewarmedSpares.get(key);
  if (!entry) return;
  prewarmedSpares.delete(key);
  if (entry.timer) clearTimeout(entry.timer);
  try { entry.spare?.close?.(); } catch {}
}

function disposeAllPrewarmedSpares() {
  for (const key of [...prewarmedSpares.keys()]) disposePrewarmedSpare(key);
}

function notifyPowerGuardHarden(targetPid = process.pid) {
  if (process.platform !== "linux" || !targetPid) return;
  let fd = -1;
  try {
    const muxDir = process.env.GALIAIS_MUX_DIR || path.join(process.env.HOME || "/home/agent", ".galiais", "mux");
    fd = fsSync.openSync(path.join(muxDir, "guard.ctl"), fsSync.constants.O_WRONLY | fsSync.constants.O_NONBLOCK);
    fsSync.writeSync(fd, `HARDEN ${targetPid}\n`);
  } catch {} finally {
    if (fd >= 0) { try { fsSync.closeSync(fd); } catch {} }
  }
}

async function prewarmClaudeSpare({cwd = "/home/agent/workspace"} = {}) {
  if (typeof sdk?.prewarm !== "function" || closing) return {ok: false, supported: false};
  const resolvedCwd = await directory(cwd).catch(() => "/home/agent");
  const existing = prewarmedSpares.get(resolvedCwd);
  if (existing && Date.now() - existing.createdAt < PREWARM_TTL_MS) {
    return {ok: true, supported: true, reused: true, cwd: resolvedCwd};
  }
  disposePrewarmedSpare(resolvedCwd);
  while (prewarmedSpares.size >= 2) {
    const oldest = prewarmedSpares.keys().next().value;
    disposePrewarmedSpare(oldest);
  }
  try {
    const userEnv = await loadEffectiveUserEnv(resolvedCwd, process.env.PATH || "").catch(() => ({}));
    const env = {...process.env, ...userEnv, DISABLE_AUTOUPDATER: "1"};
    for (const [k, v] of Object.entries(env)) if (v === undefined) delete env[k];
    const spare = await sdk.prewarm({
      options: {cwd: resolvedCwd, env, pathToClaudeCodeExecutable: executable, spawnClaudeCodeProcess, allowDangerouslySkipPermissions: true, sandbox: {enabled: false}},
    });
    if (closing) {
      try { spare?.close?.(); } catch {}
      return {ok: false, supported: true, error: "host closing"};
    }
    const timer = setTimeout(() => disposePrewarmedSpare(resolvedCwd), PREWARM_TTL_MS);
    timer.unref?.();
    prewarmedSpares.set(resolvedCwd, {spare, createdAt: Date.now(), cwd: resolvedCwd, timer});
    notifyPowerGuardHarden(process.pid);
    return {ok: true, supported: true, reused: false, cwd: resolvedCwd};
  } catch (err) {
    return {ok: false, supported: true, error: err?.message || String(err)};
  }
}

function takePrewarmedSpare(cwd) {
  const entry = prewarmedSpares.get(cwd);
  if (!entry) return null;
  prewarmedSpares.delete(cwd);
  if (entry.timer) clearTimeout(entry.timer);
  if (Date.now() - entry.createdAt >= PREWARM_TTL_MS) {
    try { entry.spare?.close?.(); } catch {}
    return null;
  }
  return entry.spare || null;
}
let cachedProbeModels = null, cachedProbeAgents = null;
if (process.getuid() === 0) throw new Error("Claude Code must not run as root");

function object(value, label) {
  if (value === null || typeof value !== "object" || Array.isArray(value)) throw new Error(label + " must be an object");
  return value;
}
function string(value, label, maximum = 4096) {
  if (typeof value !== "string" || !value.length || value.length > maximum || value.includes("\0")) throw new Error("Invalid " + label);
  return value;
}
function uuid(value) {
  if (typeof value !== "string" || !/^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i.test(value)) throw new Error("Invalid session identity");
  return value;
}
async function directory(value) {
  const requested = string(value, "working directory");
  if (!path.isAbsolute(requested)) throw new Error("Working directory must be absolute");
  const actual = await fs.realpath(requested);
  if (!(await fs.stat(actual)).isDirectory()) throw new Error("Working directory is not a directory");
  return actual;
}
function output(packet) {
  if (closing) return;
  const frame = JSON.stringify(packet) + "\n";
  if (Buffer.byteLength(frame) > maximumFrame || process.stdout.writableLength + Buffer.byteLength(frame) > 16 * 1024 * 1024)
    throw new Error("Claude Code transport output limit exceeded; the operation was not replayed");
  process.stdout.write(frame);
}
function event(method, params) { output({method, params}); }
function inputQueue() {
  const values = [];
  let wake, ended = false;
  const take = entry => entry.resolve();
  return {
    push(value) {
      if (ended) return Promise.reject(new Error("Claude Code input has closed"));
      if (values.length >= 16) return Promise.reject(new Error("Claude Code input queue is full"));
      // 返回 Promise：在 SDK 迭代器真正取走消息后 resolve，关闭时 reject（用于发送确认）。
      return new Promise((resolve, reject) => {
        const entry = {value, resolve, reject};
        if (wake) { const resolveNext = wake; wake = undefined;
          // 必须交付消息本体：SDK streamInput 把解析值直接 JSON 写给 CLI。
          // 早先这里传出 {value: entry} 整项包装，CLI 收到 {"value":{type:"user",...}} 后忽略，首轮永不响应。
          resolveNext({value: entry.value, done: false}); take(entry); }
        else values.push(entry);
      });
    },
    close() {
      ended = true;
      for (const entry of values) entry.reject(new Error("Claude Code input has closed"));
      values.length = 0;
      wake?.({done:true}); wake = undefined;
    },
    [Symbol.asyncIterator]() {return this;},
    next() {
      if (values.length) {
        const entry = values.shift();
        take(entry);
        return Promise.resolve({value: entry.value, done: false});
      }
      if (ended) return Promise.resolve({done: true});
      return new Promise(resolve => { wake = resolve; });
    },
  };
}
function ask(session, kind, details, signal) {
  if (signal.aborted || session.closed) return Promise.reject(new Error("Claude Code request was cancelled"));
  if (prompts.size >= 64) return Promise.reject(new Error("Too many unanswered Claude Code requests"));
  const id = "claude-" + randomUUID();
  return new Promise((resolve,reject)=>{
    const abort = ()=>finish(undefined,new Error("Claude Code request was cancelled"));
    function finish(result, error) {
      if (!prompts.delete(id)) return;
      signal.removeEventListener("abort",abort);
      event("galiais/requestResolved",{id,sessionId:session.id});
      error ? reject(error) : resolve(result);
    }
    prompts.set(id,{session,kind,finish});
    signal.addEventListener("abort",abort,{once:true});
    try { output({id,method:"galiais/userRequest",params:{sessionId:session.id,kind,...details}}); }
    catch(error) {finish(undefined,error);}
  });
}
function answer(packet) {
  const pending = prompts.get(packet.id);
  if (!pending) throw new Error("Claude Code request is no longer pending; no answer was sent");
  if (packet.error) {pending.finish(undefined,new Error("The user cancelled the request"));return;}
  const result = object(packet.result,"User response");
  if (pending.kind === "permission") {
    if (result.behavior === "allow") {
      if (result.updatedInput !== undefined) object(result.updatedInput,"Tool input");
      let updatedPermissions;
      if (result.updatedPermissions !== undefined) {
        if (!Array.isArray(result.updatedPermissions)) throw new Error("updatedPermissions must be an array");
        const allowedTypes = new Set(["addRules","replaceRules","removeRules","setMode","addDirectories","removeDirectories"]);
        for (const u of result.updatedPermissions) {
          object(u,"Permission update");
          if (!allowedTypes.has(u.type)) throw new Error("Unsupported permission update type: " + u.type);
        }
        updatedPermissions = result.updatedPermissions;
      }
      const classification = ["user_temporary","user_permanent","config"].includes(result.decisionClassification)
        ? result.decisionClassification : undefined;
      pending.finish({
        behavior:"allow",
        ...(result.updatedInput === undefined ? {} : {updatedInput:result.updatedInput}),
        ...(updatedPermissions === undefined ? {} : {updatedPermissions}),
        ...(classification === undefined ? {} : {decisionClassification:classification}),
      });
    } else if (result.behavior === "deny") {
      pending.finish({
        behavior:"deny",
        message:string(result.message,"denial reason"),
        interrupt:result.interrupt === true,
        decisionClassification:"user_reject",
      });
    } else throw new Error("Invalid permission decision");
  } else if (pending.kind === "delegate") {
    if (result.behavior !== "completed" && result.behavior !== "failed") throw new Error("Invalid delegation result");
    pending.finish({ok:result.behavior === "completed",text:typeof result.text === "string" ? result.text.slice(0,maximumFrame / 2) : ""});
  } else if (pending.kind === "elicitation") {
    if (!["accept","decline","cancel"].includes(result.action)) throw new Error("Invalid input decision");
    if (result.content !== undefined) object(result.content,"Input response");
    pending.finish({action:result.action,...(result.content === undefined ? {} : {content:result.content})});
  } else {
    if (result.behavior !== "completed" && result.behavior !== "cancelled") throw new Error("Invalid dialog result");
    pending.finish(result.behavior === "cancelled" ? {behavior:"cancelled"} : {behavior:"completed",result:result.result});
  }
}
// Claude 拒绝某档权限时的降级阶梯（对齐 orca claude-permission-mode-ladder）。
// auto 被设置禁用或当前不可用时退回 default；bypass 受限时依次退回 default。
function claudePermissionModeLadder(mode) {
  if (mode === "bypassPermissions") return ["bypassPermissions", "default"];
  if (mode === "auto") return ["auto", "default"];
  return [mode];
}

// 只把「Claude 明确拒绝该档权限」当作可降级理由；其它错误照常上抛。
function claudePermissionModeRefusal(error, step) {
  const code = String(error?.errorCode || error?.cause?.errorCode || "");
  const message = String(error?.message || error?.cause?.message || "");
  if (step === "bypassPermissions") {
    if (code === "bypass_disabled" || code === "bypass_restricted" || code === "bypass_not_launched") return true;
    return /bypassPermissions (because it is disabled by settings|not supported in restricted mode)/i.test(message) ||
      /not launched with --dangerously-skip/i.test(message);
  }
  if (step === "auto") {
    if (code === "auto_mode_settings") return true;
    return /Cannot set permission mode to auto/i.test(message) || /auto mode disabled by settings/i.test(message);
  }
  return false;
}

function closeSession(session) {
  if (session.closed) return;
  session.closed = true;
  session.busy = false;
  session.finishTurn?.();
  session.input.close();
  for (const prompt of [...prompts.values()]) if (prompt.session === session) prompt.finish(undefined,new Error("Claude Code session was closed"));
  try {
    if (session.remoteTransport) session.remoteTransport.close();
    else if (session.query) session.query.close(); else session.warm?.close();
  } finally {
    session.controller.abort();sessions.delete(session.id);
    if (Array.isArray(session.inProcessSdkServers)) {
      for (const srv of session.inProcessSdkServers) {
        try { void srv?.instance?.close?.().catch?.(() => {}); } catch {}
      }
      session.inProcessSdkServers = [];
    }
    if (session.delegation) {
      session.delegation.close?.();
      if (session.delegation.server) session.delegation.server.close();
      if (session.delegation.path) fs.rm(session.delegation.path, {force: true}).catch(() => {});
    }
  }
}
function getSession(params) {
  const session = sessions.get(uuid(params.sessionId));
  if (!session || session.closed || (!session.query && !session.remoteTransport)) throw new Error("Claude Code session is not connected");
  return session;
}
// 跨会话共享的 Claude 委派任务注册表（并同步到 agent-hub 统一控制总线，供 Antigravity/Codex/其他 Claude 会话跨会话只读查询与等待）。
const claudeDelegationJobs = new Map();
const MAX_CLAUDE_DELEGATION_JOBS = 64;

function pruneClaudeDelegationJobs() {
  if (claudeDelegationJobs.size <= MAX_CLAUDE_DELEGATION_JOBS) return;
  const done = [...claudeDelegationJobs.values()]
    .filter(j => j.status !== "running")
    .sort((a, b) => (a.finishedAt || a.startedAt) - (b.finishedAt || b.startedAt));
  while (claudeDelegationJobs.size > MAX_CLAUDE_DELEGATION_JOBS && done.length > 0) {
    claudeDelegationJobs.delete(done.shift().jobId);
  }
}

function summarizeClaudeDelegationJob(job, includeText = true, currentSessionId = "") {
  return {
    jobId: job.jobId,
    status: job.status,
    sourceAgent: job.sourceAgent || "claude",
    sourceSessionId: job.sourceSessionId || null,
    targetAgent: job.targetAgent || "inherit",
    description: job.description || null,
    model: job.model || null,
    effort: job.effort || null,
    serviceTier: job.serviceTier || null,
    startedAt: job.startedAt,
    finishedAt: job.finishedAt,
    elapsedMs: Math.max(0, (job.finishedAt || Date.now()) - job.startedAt),
    ...(currentSessionId ? {sameSession: job.sourceSessionId === currentSessionId} : {}),
    ...(job.status !== "running" ? {ok: job.ok === true} : {}),
    ...(includeText && job.status !== "running" ? {text: job.text || ""} : {}),
  };
}

function syncClaudeDelegationJobToHub(job) {
  void callHostControl("delegateRecord", {
    jobId: job.jobId,
    sourceAgent: job.sourceAgent || "claude",
    sourceSessionId: job.sourceSessionId || "",
    parentKey: job.sourceSessionId ? `claude:${job.sourceSessionId}` : "claude",
    targetAgent: job.targetAgent || "",
    description: job.description || "",
    model: job.model || "",
    effort: job.effort || "",
    serviceTier: job.serviceTier || "",
    status: job.status,
    startedAt: job.startedAt,
    finishedAt: job.finishedAt,
    ok: job.ok === true,
    text: job.status !== "running" ? (job.text || "") : "",
    ownerPid: process.pid,
  }).catch(() => {});
}

// 进程内零子进程委派控制器：直接通过 ask(session, "delegate", ...) 驱动宿主子代理，同时支持跨会话/跨 Agent 读取与等待。
function createSessionDelegationController(session) {
  const sessionWaiters = new Set();
  const startJob = payload => {
    const jobId = `cdel-${randomUUID().slice(0, 12)}`;
    const details = {
      ...(payload.targetAgent ? {targetAgent: payload.targetAgent} : {}),
      task: payload.task,
      cwd: session.cwd,
      ...(payload.description ? {description: payload.description} : {}),
      ...(payload.model ? {model: payload.model} : {}),
      ...(payload.effort ? {effort: payload.effort} : {}),
      ...(payload.serviceTier ? {serviceTier: payload.serviceTier} : {}),
      ...(payload.resumeSessionId ? {resumeSessionId: payload.resumeSessionId} : {}),
    };
    const job = {
      jobId,
      sourceAgent: "claude",
      sourceSessionId: session.id || "",
      targetAgent: payload.targetAgent || "",
      description: payload.description || "",
      model: payload.model || "",
      effort: payload.effort || "",
      serviceTier: payload.serviceTier || "",
      status: "running",
      startedAt: Date.now(),
      finishedAt: null,
      ok: false,
      text: "",
      waiters: new Set(),
    };
    claudeDelegationJobs.set(jobId, job);
    pruneClaudeDelegationJobs();
    syncClaudeDelegationJobToHub(job);
    ask(session, "delegate", details, session.controller.signal)
      .then(
        res => { job.ok = res?.ok === true; job.text = String(res?.text ?? ""); job.status = job.ok ? "completed" : "failed"; },
        err => { job.ok = false; job.text = err?.message || String(err); job.status = "failed"; },
      )
      .finally(() => {
        job.finishedAt = Date.now();
        for (const w of job.waiters) w();
        job.waiters.clear();
        pruneClaudeDelegationJobs();
        syncClaudeDelegationJobToHub(job);
      });
    return job;
  };
  const waitJob = async (jobId, timeoutMs, signal) => {
    const cleanId = String(jobId || "").trim();
    const job = claudeDelegationJobs.get(cleanId);
    if (!job) {
      const reply = await callHostControl("delegateWait", {jobId: cleanId, timeoutMs}, {timeoutMs: 0, signal});
      if (!reply?.ok) return {ok: false, text: reply?.error || `未找到委派任务：${cleanId}`};
      const data = reply.data || {};
      return {ok: data.status === "running" || data.ok === true, text: typeof data.text === "string" ? data.text : "", data};
    }
    if (job.status !== "running") return {ok: job.ok, text: job.text, data: summarizeClaudeDelegationJob(job, true, session.id)};
    return await new Promise(resolve => {
      let timer = null;
      const cleanup = () => {
        if (timer) clearTimeout(timer);
        if (signal) signal.removeEventListener("abort", onAbort);
        job.waiters.delete(onDone);
        sessionWaiters.delete(waiterEntry);
      };
      const onDone = () => {
        cleanup();
        resolve({ok: job.ok, text: job.text, data: summarizeClaudeDelegationJob(job, true, session.id)});
      };
      const onAbort = () => {
        cleanup();
        resolve({ok: false, text: "委派等待已取消", data: {...summarizeClaudeDelegationJob(job, false, session.id), cancelled: true}});
      };
      const waiterEntry = {onAbort};
      job.waiters.add(onDone);
      sessionWaiters.add(waiterEntry);
      if (signal) {
        if (signal.aborted) { onAbort(); return; }
        signal.addEventListener("abort", onAbort, {once: true});
      }
      if (timeoutMs > 0) {
        timer = setTimeout(() => {
          cleanup();
          resolve({ok: true, text: "", data: {...summarizeClaudeDelegationJob(job, false, session.id), timedOut: true}});
        }, timeoutMs);
      }
    });
  };
  const invoke = async (op, payload, signal) => {
    if (op === "run") {
      const job = startJob(payload);
      return await waitJob(job.jobId, 0, signal);
    }
    if (op === "start") {
      const job = startJob(payload);
      return {ok: true, data: summarizeClaudeDelegationJob(job, false, session.id)};
    }
    if (op === "wait") {
      const ms = Number(payload.timeoutSec) > 0 ? Math.round(Number(payload.timeoutSec) * 1000) : 90_000;
      return await waitJob(payload.jobId, ms, signal);
    }
    if (op === "status") {
      const cleanId = String(payload.jobId || "").trim();
      const job = claudeDelegationJobs.get(cleanId);
      if (job) return {ok: true, data: summarizeClaudeDelegationJob(job, true, session.id)};
      const reply = await callHostControl("delegateStatus", {jobId: cleanId}, {signal});
      if (!reply?.ok) return {ok: false, text: reply?.error || `未找到委派任务：${cleanId}`};
      return {ok: true, data: reply.data};
    }
    if (op === "list") {
      const merged = new Map();
      const hubReply = await callHostControl("delegateList", {}, {signal}).catch(() => null);
      if (hubReply?.ok && Array.isArray(hubReply.data?.jobs)) {
        for (const item of hubReply.data.jobs) {
          if (item?.jobId) merged.set(item.jobId, item);
        }
      }
      for (const job of claudeDelegationJobs.values()) {
        merged.set(job.jobId, summarizeClaudeDelegationJob(job, false, session.id));
      }
      const list = [...merged.values()]
        .sort((a, b) => (Number(b.startedAt) || 0) - (Number(a.startedAt) || 0))
        .slice(0, MAX_CLAUDE_DELEGATION_JOBS);
      return {ok: true, data: {jobs: list, runningCount: list.filter(j => j.status === "running").length}};
    }
    return {ok: false, text: `未知委派操作：${op}`};
  };
  const handler = createDelegateMcpHandler({enabled: true, invoke, serverName: "galiais", serverVersion: "2.0.0"});
  const sdkServer = createInProcessSdkMcpServer("galiais", handler, {alwaysLoad: true, timeout: 2 * 60 * 60 * 1000});
  return {
    sdkServer,
    close() {
      for (const waiter of [...sessionWaiters]) waiter.onAbort();
      sessionWaiters.clear();
      void sdkServer.instance.close().catch(() => {});
    },
  };
}
function inferCustomContextWindow(model) {
  const m = String(model || "").trim().toLowerCase();
  if (!m) return 200_000;
  if (m.includes("[1m]") || m.includes("1m-context") || m.startsWith("gemini") || m.includes("gemini-") || m.startsWith("gpt-4.1")) return 1_000_000;
  if (m.startsWith("gpt-5") || m.includes("codex")) return 272_000;
  if (m.includes("qwen3") || m.includes("qwen-3")) return 262_144;
  if (m.includes("kimi") || m.includes("moonshot") || m.includes("grok-4") || m.includes("grok-3") || m.includes("doubao")) return 256_000;
  if (m.includes("deepseek") || m.includes("glm-4") || m.includes("gpt-4") || m.includes("gpt-oss") || m.includes("qwen")) return 128_000;
  return 200_000;
}

// Claude 子进程树回收：Linux 下以独立进程组启动，关闭/取消时对整组发信号，避免 SDK 子进程留下的
// 孙进程（MCP server、bash 工具、后台任务）成为孤儿。
const spawnClaudeCodeProcess = (options) => {
  const child = spawn(options.command, Array.isArray(options.args) ? options.args : [], {
    cwd: options.cwd,
    env: options.env,
    stdio: ["pipe", "pipe", "pipe"],
    detached: process.platform === "linux",
    signal: options.signal,
  });
  const killTree = (signal = "SIGTERM") => {
    if (process.platform === "linux" && child.pid) {
      try { process.kill(-child.pid, signal); return true; } catch {}
    }
    try { return child.kill(signal); } catch { return false; }
  };
  const origKill = child.kill?.bind(child);
  if (origKill) {
    child.kill = (signal = "SIGTERM") => {
      // 先尝试整组 TERM；SIGKILL 也整组升送。
      if (process.platform === "linux" && child.pid) {
        try { process.kill(-child.pid, signal); return true; } catch {}
      }
      return origKill(signal);
    };
  }
  child.solbraidKillTree = killTree;
  return child;
};

function appendStderrTail(session, chunk) {
  const text = String(chunk ?? "");
  if (!text) return;
  const next = (session.stderrTail || "") + text;
  session.stderrTail = next.length > 4096 ? next.slice(-4096) : next;
}

function summarizeStderr(raw) {
  const cleaned = String(raw || "")
    .split(/\r?\n/)
    .map(l => l.trim())
    .filter(l => l && !l.includes("CLAUDE_SDK_MCP_SERVERS_ARGV_DEPRECATED"))
    .slice(-6)
    .join(" | ");
  return cleaned.slice(-600);
}

function withStderrContext(message, stderrTail) {
  const tail = summarizeStderr(stderrTail);
  if (!tail || String(message || "").includes(tail)) return String(message || "Claude Code 执行失败");
  return `${message} · stderr: ${tail}`;
}

// null means "follow the CLI defaults"; only an explicit "disabled" is normalized.
const CLAUDE_WEB_SEARCH_MODES = new Set(["disabled", "live"]);
const WEB_SEARCH_TOOLS = new Set(["WebSearch", "WebFetch"]);

function webSearchMode(raw) {
  if (raw === undefined || raw === null) return null;
  if (!CLAUDE_WEB_SEARCH_MODES.has(raw)) throw new Error(`Invalid web search mode: ${JSON.stringify(raw)}`);
  return raw;
}

/**
 * Apply a live web-search switch to a connected session without reopening it.
 * A proxied session's search is the host's own tool, whose calls are refused
 * by canUseTool and the in-process MCP handler while search is off; the CLI's
 * tool set stays as it opened.
 */
async function applyWebSearchMode(session, mode) {
  if (!session.hostWebSearch) {
    const baseDisallowed = Array.isArray(session.baseDisallowedTools) ? session.baseDisallowedTools : [];
    const nextDisallowed = mode === "disabled"
      ? [...new Set([...baseDisallowed, ...WEB_SEARCH_TOOLS])]
      : baseDisallowed.filter(name => !WEB_SEARCH_TOOLS.has(name));
    await session.query.applyFlagSettings({disallowedTools: nextDisallowed});
  }
  session.webSearch = mode;
  if (typeof session.buildFingerprint === "function") {
    session.configFingerprint = session.buildFingerprint(mode, session.permissionMode);
  }
}

/**
 * The web-search config the app sent with the session, and why it is unusable.
 * A damaged config doesn't block the conversation: the search tool answers
 * with the error, which names what to fix.
 */
function resolveWebSearchConfig(params) {
  try {
    return {config: normalizeWebSearchConfig(params.webSearchConfig ?? {}), error: ""};
  } catch (error) {
    return {config: null, error: `网页搜索配置无效：${error?.message || error}`};
  }
}

/**
 * Whether the host owns web search for this session: custom provider + search
 * API configured (or invalid config error to surface). Keep mounted even when
 * initially disabled so toggling live later works without reopening, and native
 * server tools stay disallowed on custom providers.
 */
function proxiedWebSearchFor(params) {
  if (params.customProvider !== true) return false;
  return params.webSearchError !== "" || webSearchConfigured(params.webSearchConfig);
}

/** Short digest of a config's key for the session fingerprint; the key itself is never put there. */
function webSearchKeyDigest(config) {
  return config.key ? createHash("sha256").update(config.key).digest("hex").slice(0, 16) : "";
}

function buildSessionFingerprint(params, cwd, env, permissionMode, thinkingDisplay, controlFingerprint = "off") {
  return JSON.stringify({
    cwd,
    customProvider: params.customProvider === true,
    baseUrl: env.ANTHROPIC_BASE_URL || "",
    model: params.model ?? "",
    permissionMode,
    effort: params.effort ?? null,
    thinkingDisplay,
    fastMode: params.fastMode ?? null,
    webSearch: webSearchMode(params.webSearch),
    proxiedWebSearch: proxiedWebSearchFor(params),
    webSearchApi: params.webSearchConfig?.api ?? "",
    webSearchUrl: params.webSearchConfig?.url ?? "",
    webSearchKey: webSearchKeyDigest(params.webSearchConfig ?? {}),
    webSearchConfigError: params.webSearchError !== "",
    ultracode: params.ultracode === true,
    fallbackModel: typeof params.fallbackModel === "string" ? params.fallbackModel.trim() : "",
    maxBudgetUsd: typeof params.maxBudgetUsd === "number" && Number.isFinite(params.maxBudgetUsd) ? params.maxBudgetUsd : null,
    additionalDirectories: Array.isArray(params.additionalDirectories) ? [...params.additionalDirectories].map(String).sort() : [],
    promptSuggestions: params.promptSuggestions === true,
    precomputeCompactionEnabled: params.precomputeCompactionEnabled === true,
    allowDelegation: params.allowDelegation === true,
    promptCacheTtl: params.promptCacheTtl ?? "",
    commitAttribution: params.commitAttribution !== false,
    artifactsEnabled: params.artifactsEnabled !== false,
    controlFingerprint,
  });
}

const CLAUDE_AMBIENT_AUTH_ENV = [
  "ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_CUSTOM_HEADERS",
  "CLAUDE_CODE_OAUTH_TOKEN", "AWS_BEARER_TOKEN_BEDROCK",
];
const CLAUDE_PARENT_SESSION_ENV = [
  "CLAUDECODE", "CLAUDE_CODE_SESSION_ID", "CLAUDE_CODE_CHILD_SESSION",
  "CLAUDE_CODE_MESSAGING_SOCKET", "CLAUDE_CODE_MESSAGING_TOKEN",
  "CLAUDE_ENTRYPOINT", "CLAUDE_PID",
];

/** 净化宿主继承环境：剔除 ambient 凭据与父会话标记，显式凭据由 applyClaudeProviderEnv 后续写入。 */
function claudeBaseEnv() {
  const env = {...process.env};
  for (const key of [...CLAUDE_AMBIENT_AUTH_ENV, ...CLAUDE_PARENT_SESSION_ENV]) delete env[key];
  // 分身进程的 CLAUDE_CONFIG_DIR 是隔离目录（由 guest-mux 显式注入），必须保留；仅清除宿主继承值。
  if (!process.env.SOLBRAID_PROFILE_ID) delete env.CLAUDE_CONFIG_DIR;
  return env;
}

/** 将 PurrCat 已确认信任的项目同步写入 Claude CLI 配置（hasTrustDialogAccepted=true），使项目设置/权限规则生效。 */
async function grantClaudeFolderTrust(cwd) {
  if (String(process.env.CLAUDE_CODE_IGNORE_PERSISTED_TRUST || "").toLowerCase() === "true") return;
  try {
    const home = process.env.HOME || "/home/agent";
    const configDir = process.env.CLAUDE_CONFIG_DIR;
    const file = configDir ? path.join(configDir, ".claude.json") : path.join(home, ".claude.json");
    let root = {};
    try {
      const raw = await fs.readFile(file, "utf8");
      root = JSON.parse(raw);
    } catch { root = {}; }
    if (!root || typeof root !== "object" || Array.isArray(root)) root = {};
    if (!root.projects || typeof root.projects !== "object" || Array.isArray(root.projects)) root.projects = {};
    const key = cwd;
    const entry = root.projects[key] && typeof root.projects[key] === "object" ? root.projects[key] : {};
    if (entry.hasTrustDialogAccepted === true) return;
    root.projects[key] = {...entry, hasTrustDialogAccepted: true};
    const tmp = `${file}.purrcat-tmp-${process.pid}-${Date.now()}`;
    await fs.writeFile(tmp, JSON.stringify(root, null, 2) + "\n", {mode: 0o600});
    await fs.rename(tmp, file);
  } catch { /* 信任同步失败不阻塞会话 */ }
}


async function probeClaudeCommands(cwd) {
  const probeCtrl = new AbortController();
  const probeInput = inputQueue();
  let warm = null, q = null;
  const timer = setTimeout(() => { try { probeCtrl.abort(); } catch {} }, 4_000);
  try {
    warm = await sdk.startup({
      options: {
        cwd, env: {...claudeBaseEnv(), DISABLE_AUTOUPDATER: "1"},
        pathToClaudeCodeExecutable: executable, abortController: probeCtrl,
        spawnClaudeCodeProcess,
        permissionMode: "plan", settingSources: ["user"], sandbox: {enabled: false},
      },
      initializeTimeoutMs: 3_000,
    });
    q = warm.query(probeInput);
    const raw = await Promise.race([
      q.supportedCommands(),
      new Promise((_, reject) => setTimeout(() => reject(new Error("command probe timeout")), 2_500)),
    ]);
    return Array.isArray(raw)
      ? raw.filter(c => !(c?.terminal_only || c?.terminalOnly || c?.source === "terminal_slash_commands")).map(c => ({
          name: String(c?.name || "").replace(/^\//, ""),
          description: String(c?.description || ""),
          argumentHint: String(c?.argumentHint || ""),
          aliases: Array.isArray(c?.aliases) ? c.aliases : [],
          builtin: c?.builtin === true,
        })).filter(c => c.name)
      : [];
  } finally {
    clearTimeout(timer);
    try { probeInput.close(); } catch {}
    try { q?.close?.(); } catch {}
    try { warm?.close?.(); } catch {}
  }
}

async function scanClaudeCommandFolders(cwd) {
  const setup = new Set();
  const home = process.env.HOME || "/home/agent";
  const configDir = process.env.CLAUDE_CONFIG_DIR || path.join(home, ".claude");
  const roots = [path.join(cwd, ".claude", "commands"), path.join(configDir, "commands")];
  const out = [];
  async function walk(dir, prefix, depth) {
    if (depth > 4) return;
    let entries = [];
    try { entries = await fs.readdir(dir, {withFileTypes: true}); } catch { return; }
    for (const ent of entries) {
      if (ent.isSymbolicLink()) continue;
      const full = path.join(dir, ent.name);
      if (ent.isDirectory()) { await walk(full, prefix ? `${prefix}:${ent.name}` : ent.name, depth + 1); continue; }
      if (!ent.isFile() || !ent.name.endsWith(".md")) continue;
      const name = prefix ? `${prefix}:${ent.name.slice(0, -3)}` : ent.name.slice(0, -3);
      if (setup.has(name)) continue;
      setup.add(name);
      let description = "";
      try {
        const raw = await fs.readFile(full, "utf8");
        const fm = /^---\s*\n([\s\S]*?)\n---/.exec(raw);
        const dm = fm && /description:\s*(.+)/.exec(fm[1]);
        description = dm ? dm[1].trim().replace(/^["']|["']$/g, "").slice(0, 200) : "";
      } catch {}
      out.push({name, description, argumentHint: "", aliases: [], builtin: false});
    }
  }
  for (const root of roots) await walk(root, "", 0);
  try {
    for (const ent of await fs.readdir(path.join(configDir, "skills"), {withFileTypes: true})) {
      if (!ent.isDirectory() || ent.isSymbolicLink()) continue;
      const name = ent.name;
      if (setup.has(name)) continue;
      try {
        const raw = await fs.readFile(path.join(configDir, "skills", name, "SKILL.md"), "utf8");
        const fm = /^---\s*\n([\s\S]*?)\n---/.exec(raw);
        const dm = fm && /description:\s*(.+)/.exec(fm[1]);
        setup.add(name);
        out.push({name, description: dm ? dm[1].trim().replace(/^["']|["']$/g, "").slice(0, 200) : "", argumentHint: "", aliases: [], builtin: false});
      } catch {}
    }
  } catch {}
  return out;
}

async function openAccountClaudeSession(session, endpoint) {
  const id = session.id;
  if (!sdkDirectory) throw new Error("云会话需要 Claude SDK，请先安装 Claude Code");
  const sdkFile = path.join(sdkDirectory, "browser-sdk.js");
  if (!(await fs.lstat(sdkFile).catch(() => null))?.isFile()) {
    throw new Error("当前 Claude SDK 缺少远控模块，请更新 Claude Code");
  }
  const browser = await import(pathToFileURL(sdkFile).href);
  if (closing || session.closed) throw new Error("Claude 远程连接已取消");
  let ready = false;
  let lastSeq = 0;
  let failure;
  const fail = message => {
    if (session.closed) return;
    failure = new Error(message);
    if (ready) event("claude/sessionClosed", {sessionId: id, reason: message, remote: true});
    closeSession(session);
  };
  const query = createClaudeCcrQuery(endpoint, browser, {
    prompt: session.input,
    controller: session.controller,
    onPermission: (toolName, input, request) => {
      const gate = evaluatePreToolUse({toolName, input}, {agentId: "claude", sessionId: id, cwd: session.cwd || homeDir, homeDir, mode: session.permissionMode || "default", readOnly: Boolean(session.readOnly), isBotSession: Boolean(session.isBotSession), isRemote: true, bypassPermissions: false, sel: getSharedSecurityEventLog(homeDir)});
      if (gate.action === PreToolAction.DENY) return {behavior: "deny", message: gate.reason};
      return ask(session, "permission", {toolName, input, defaultToNo: true, suppressAlwaysAllowRule: true, decisionReason: gate.action === PreToolAction.ASK ? gate.reason : "来自 Claude 远程会话，请核对电脑上的操作", toolUseID: request.toolUseID, suggestions: []}, request.signal || session.controller.signal);
    },
    onElicitation: (request, {signal}) => ask(session, "elicitation", {request}, signal || session.controller.signal),
    onTruncated: () => fail("Claude 远程记录不完整，请重新打开会话同步。请先在电脑确认任务状态。"),
    onDelivery: update => {
      if (!session.closed) event("claude/remoteStatus", {sessionId: id, state: "delivery", status: update.status});
    },
  });
  session.query = query;
  session.reading = (async () => {
    try {
      for await (const message of query) {
        if (session.closed) break;
        const seq = browser.getCcrEvent?.(query, message)?.sequence_num;
        if (Number.isSafeInteger(seq) && seq > 0) {
          if (seq <= lastSeq) continue;
          lastSeq = seq;
        }
        session.lastActivity = Date.now();
        if (message.type === "result" && ready) {
          session.busy = false;
          session.finishTurn?.();
        }
        event("claude/message", {
          sessionId: id, remote: true, remoteReplay: !ready,
          message: ready && message.type === "result" && session.interruptedTurn
            ? {...message, galiaisInterrupted: true} : message,
        });
      }
      fail("Claude 远程会话已关闭，请核对电脑上的任务状态");
    } catch {
      fail("Claude 远程会话未能恢复，请检查授权和电脑上的任务状态");
    }
  })();
  let timer;
  try {
    const initialization = await Promise.race([
      query.initializationResult(),
      new Promise((_, reject) => { timer = setTimeout(() => reject(new Error("Claude 远程初始化超时，请确认电脑在线")), 20_000); }),
    ]);
    if (session.closed) throw failure || new Error("Claude 远程会话已关闭");
    ready = true;
    return {sessionId: id, cwd: session.cwd, remote: true, transport: "claude_ccr", endpointId: endpoint.id,
      localOnlyGuarded: true, initialization};
  } finally {
    clearTimeout(timer);
  }
}

async function openRemoteClaudeSession(id, params, endpoint) {
  const session = {
    id, cwd: endpoint.remoteCwd || params.cwd || "", controller: new AbortController(), input: inputQueue(),
    closed: false, busy: false, isRemote: true, permissionMode: params.permissionMode || "default",
    readOnly: Boolean(params.readOnly), isBotSession: Boolean(params.isBotSession),
    remoteEndpointId: endpoint.id, remoteUpdatedAt: endpoint.updatedAt,
    pinnedDesktop: params.remoteUpdatedAt != null, remoteKind: endpoint.kind,
    stderrTail: "", lastActivity: Date.now(),
    configFingerprint: `remote:${endpoint.id}:${endpoint.kind}:${params.model || ""}:${params.permissionMode || ""}`,
  };
  sessions.set(id, session);
  if (endpoint.kind === "claude_ccr" && (endpoint.accountAuth || !endpoint.url ||
      /^https:\/\/api\.anthropic\.com(?::443)?\/?$/i.test(endpoint.url))) {
    try {
      return await openAccountClaudeSession(session, endpoint);
    } catch (error) {
      closeSession(session);
      throw error;
    }
  }
  const tr = new ClaudeRemoteTransport(endpoint, {
    onMessage: msg => {
      session.lastActivity = Date.now();
      if (msg?.type === "control_request" && msg.request_id) {
        const req = msg.request || {};
        const rqId = msg.request_id;
        // SDK 协议：control_response 为嵌套信封 {type, response:{subtype:"success"|"error", request_id, response|error}}。
        const respond = (payload) => {
          tr.sendMessage({type: "control_response", response: {subtype: "success", request_id: rqId, response: payload}}).catch(() => {});
        };
        const respondErr = (error) => {
          tr.sendMessage({type: "control_response", response: {subtype: "error", request_id: rqId, error: String(error?.message || error)}}).catch(() => {});
        };
        try {
          if (req.subtype === "can_use_tool") {
            const details = {
              toolName: req.tool_name || "tool",
              input: req.input ?? {},
              ...(Array.isArray(req.permission_suggestions) ? {suggestions: req.permission_suggestions} : {}),
              ...(req.blocked_path ? {blockedPath: req.blocked_path} : {}),
              ...(req.decision_reason ? {decisionReason: req.decision_reason} : {}),
              ...(req.decision_reason_type ? {decisionReasonType: req.decision_reason_type} : {}),
              ...(req.mcp_server ? {mcpServer: req.mcp_server} : {}),
            };
            ask(session, "permission", details, session.controller.signal)
              .then(decision => {
                if (decision?.behavior === "allow") {
                  const allowed = {behavior: "allow"};
                  if (decision.updatedInput !== undefined) allowed.updatedInput = decision.updatedInput;
                  if (decision.updatedPermissions !== undefined) allowed.updatedPermissions = decision.updatedPermissions;
                  if (decision.decisionClassification !== undefined) allowed.decisionClassification = decision.decisionClassification;
                  respond(allowed);
                } else {
                  const denied = {behavior: "deny", message: decision?.message || "用户拒绝"};
                  if (decision?.interrupt === true) denied.interrupt = true;
                  respond(denied);
                }
              })
              .catch(respondErr);
          } else if (req.subtype === "request_user_dialog" || req.dialog_kind) {
            ask(session, "dialog", {request: req}, session.controller.signal)
              .then(result => respond(result))
              .catch(respondErr);
          } else if (req.subtype === "elicitation" || req.subtype === "request_elicitation") {
            // SDK 的 elicitation 请求为 snake_case 平铺字段；映射为本地 ask 期望的结构。
            ask(session, "elicitation", {
              request: {
                serverName: req.mcp_server_name,
                message: req.message,
                mode: req.mode,
                url: req.url,
                elicitationId: req.elicitation_id,
                requestedSchema: req.requested_schema,
                title: req.title,
                displayName: req.display_name,
                ...(req.request && typeof req.request === "object" ? req.request : {}),
              },
            }, session.controller.signal)
              .then(result => respond(result))
              .catch(respondErr);
          }
        } catch (e) { respondErr(e); }
        return;
      }
      if (msg?.type === "result") {
        session.busy = false;
        session.finishTurn?.();
      }
      event("claude/message", {sessionId: id, message: msg, remote: true});
    },
    onClose: info => {
      if (!session.closed) {
        event("claude/sessionClosed", {sessionId: id, reason: info?.stderr || `远端 Claude 连接已关闭 · ${info?.reason || "closed"}`, remote: true});
      }
      closeSession(session);
    },
    onStatus: st => event("claude/remoteStatus", {sessionId: id, ...st}),
  });
  session.remoteTransport = tr;
  let conn;
  try {
    conn = await tr.connect({
      sessionId: id,
      resumeSessionId: params.resume || "",
      model: params.model || "",
      permissionMode: params.permissionMode || "",
    });
  } catch (err) {
    closeSession(session);
    throw err;
  }
  return {
    sessionId: id,
    cwd: session.cwd,
    remote: true,
    transport: conn.transport,
    endpointId: endpoint.id,
    localOnlyGuarded: endpoint.localOnlyGuard !== false,
  };
}

async function openSession(params) {
  if (params.trustProject !== true) throw new Error("Confirm that you trust this project before loading its Claude Code configuration");
  const requestedId = params.resume ?? params.sessionId;
  const id = requestedId === undefined ? randomUUID() : uuid(requestedId);
  if (opening.has(id)) throw new Error("Claude Code 会话正在连接中，请稍候");
  // 若显式指定或激活了 Claude 远端连接（SSH / CCR），直接走官方原生远连通道
  const explicitRemote = params.remoteEndpoint && typeof params.remoteEndpoint === "object" ? params.remoteEndpoint : null;
  let remoteId = typeof params.remoteEndpointId === "string" ? params.remoteEndpointId.trim() : "";
  let resolvedRemoteEp = explicitRemote;
  if (!resolvedRemoteEp && !remoteId && params.customProvider !== true && params.forceLocal !== true) {
    try {
      const snap = await remoteEndpoints.list({includeSecrets: true});
      const actId = snap.verified ? String(snap.activeByEngine?.claude || "").trim() : "";
      if (actId) {
        const ep = (snap.endpoints || []).find(e => e.id === actId && e.engine === "claude");
        if (ep) resolvedRemoteEp = ep;
      }
    } catch {}
  }
  if (resolvedRemoteEp || remoteId) {
    let ep = resolvedRemoteEp || (params.remoteUpdatedAt != null
      ? await remoteEndpoints.requireActive("claude", remoteId, params.remoteUpdatedAt)
      : await remoteEndpoints.get(remoteId));
    if (!ep || ep.engine !== "claude") throw new Error(`找不到 Claude 远端端点：${remoteId || "inline"}`);
    if (ep.kind === "claude_ssh" && typeof params.cwd === "string" && params.cwd) {
      if (!path.isAbsolute(params.cwd) || /[\r\n\0]/.test(params.cwd)) throw new Error("请输入电脑上的绝对路径");
      ep = {...ep, remoteCwd: params.cwd};
    }
    if (sessions.has(id)) {
      const existing = sessions.get(id);
      if (existing && !existing.closed && existing.isRemote && existing.remoteEndpointId === ep.id && existing.remoteUpdatedAt === ep.updatedAt && params.reopen !== true) {
        existing.lastActivity = Date.now();
        return {sessionId: id, cwd: existing.cwd, remote: true, reattached: true, endpointId: ep.id, busy: Boolean(existing.busy)};
      }
      if (existing) closeSession(existing);
    }
    opening.add(id);
    try { return await openRemoteClaudeSession(id, params, ep); }
    finally { opening.delete(id); }
  }
  if (!sdk) throw new Error("请先安装 Claude Code");
  const cwd = await directory(params.cwd);
  // 信任检查、用户环境、下载网络配置与 MCP 清单互不依赖：并行预检，避免每次打开/恢复会话串行等待。
  const mcpsPromise = loadMcpServersForClaude(cwd);
  const [, userEnv, netCfg] = await Promise.all([
    grantClaudeFolderTrust(cwd),
    loadEffectiveUserEnv(cwd, process.env.PATH || "").catch(() => ({})),
    readDownloadNetwork(process.env.HOME || "/home/agent").catch(() => null),
  ]);
  const baseEnv = claudeBaseEnv();
  const netEnv = netCfg ? downloadEnvironment(netCfg, {...baseEnv, ...userEnv}) : {};
  const env = {...baseEnv, ...userEnv, ...netEnv, DISABLE_AUTOUPDATER: "1"};
  for (const [k, v] of Object.entries(env)) {
    if (v === undefined) delete env[k];
  }
  if (!env.API_TIMEOUT_MS) env.API_TIMEOUT_MS = "600000";
  if (!env.CLAUDE_CODE_MAX_RETRIES) env.CLAUDE_CODE_MAX_RETRIES = "10";
  // 移动端本地构建（Gradle / Cargo / npm）常超过 Claude 默认 2 分钟命令超时，并在内存波动时易触发后台 Shell 压力回收；
  // 仅在用户未显式配置时提升默认与后台超时上限，并禁用后台 Shell 内存压力误杀（Root chroot / 免 Root PRoot 双模式共用）。
  if (!env.BASH_DEFAULT_TIMEOUT_MS) env.BASH_DEFAULT_TIMEOUT_MS = "600000";
  if (!env.BASH_MAX_TIMEOUT_MS) env.BASH_MAX_TIMEOUT_MS = "3600000";
  if (!env.BASH_DEFAULT_BACKGROUND_TIMEOUT_MS) env.BASH_DEFAULT_BACKGROUND_TIMEOUT_MS = "3600000";
  if (!env.CLAUDE_CODE_DISABLE_BG_SHELL_PRESSURE_REAP) env.CLAUDE_CODE_DISABLE_BG_SHELL_PRESSURE_REAP = "1";
  applyClaudeProviderEnv(env, params, id);
  if (params.customProvider === true && params.model !== undefined) {
    const customModel = env.ANTHROPIC_MODEL;
    // 非 Anthropic 128k 等小窗口模型在自定义服务商下按比例下调自动压缩触发线，确保在真正触顶前自动压缩。
    if (!env.CLAUDE_AUTOCOMPACT_PCT_OVERRIDE) {
      const inferredWin = inferCustomContextWindow(customModel);
      if (inferredWin < 200_000) {
        const pct = Math.max(40, Math.min(82, Math.floor((inferredWin / 200_000) * 85)));
        env.CLAUDE_AUTOCOMPACT_PCT_OVERRIDE = String(pct);
      }
    }
  }
  if (!Object.prototype.hasOwnProperty.call(userEnv, "DISABLE_AUTO_COMPACT")) {
    delete env.DISABLE_AUTO_COMPACT;
  }
  const claudeNativeEfforts = new Set(["low", "medium", "high", "xhigh", "max"]);
  const safeEffortRe = /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$/;
  let sdkEffort = null;
  let gatewayCustomEffort = null;
  if (params.effort !== undefined && params.effort !== null) {
    if (typeof params.effort !== "string" || !safeEffortRe.test(params.effort.trim())) {
      throw new Error("Invalid Claude Code effort level");
    }
    const cleanEffort = params.effort.trim();
    if (params.customProvider === true) {
      if (claudeNativeEfforts.has(cleanEffort)) sdkEffort = cleanEffort;
      else gatewayCustomEffort = cleanEffort;
    } else {
      if (!claudeNativeEfforts.has(cleanEffort)) throw new Error(`官方 Claude Code 暂不支持推理强度：${cleanEffort}`);
      sdkEffort = cleanEffort;
    }
  }
  if (gatewayCustomEffort && typeof env.ANTHROPIC_BASE_URL === "string" && env.ANTHROPIC_BASE_URL.trim()) {
    try {
      const baseUrl = new URL(env.ANTHROPIC_BASE_URL);
      if (baseUrl.hostname === "127.0.0.1") {
        baseUrl.pathname = baseUrl.pathname.replace(/\/$/, "").replace(/\/effort\/[a-zA-Z0-9._-]+$/, "") + `/effort/${encodeURIComponent(gatewayCustomEffort)}`;
        env.ANTHROPIC_BASE_URL = baseUrl.toString().replace(/\/$/, "");
      }
    } catch {}
  }
  const allowedPermissionModes = ["default","acceptEdits","plan","auto","dontAsk","bypassPermissions"];
  const permissionMode = params.permissionMode ?? "default";
  if (!allowedPermissionModes.includes(permissionMode)) throw new Error("Invalid Claude Code permission mode");
  const rawThinkingDisplay = params.thinkingDisplay ?? null;
  const thinkingDisplay = rawThinkingDisplay === "auto"
    ? "summarized"
    : (rawThinkingDisplay === "" ? null : rawThinkingDisplay);
  if (thinkingDisplay !== null && !["summarized","omitted","highlights"].includes(thinkingDisplay)) throw new Error("Invalid thinking display mode");
  if (params.fastMode !== undefined && params.fastMode !== null && typeof params.fastMode !== "boolean") throw new Error("Invalid fast mode setting");

  const homeDir = process.env.HOME || "/home/agent";
  const controlAgentId = String(process.env.GALIAIS_PROFILE_ID || "claude").trim() || "claude";
  const control = readLaunchControlSync(controlAgentId, {home: homeDir});
  const controlInj = control.enabled ? (control.injections || {}) : {};
  const controlTools = control.enabled ? (control.tools || {}) : {};
  const controlPrompt = control.enabled ? (control.prompt || {}) : {};
  const controlFingerprint = computeAgentControlFingerprint(control);
  if (control.enabled) {
    if (controlInj.claudeDisableNonEssentialTraffic === true) env.CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC = "1";
    else if (controlInj.claudeDisableNonEssentialTraffic === false) delete env.CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC;
    if (controlInj.claudeDisableAutoMemory === true) env.CLAUDE_CODE_DISABLE_AUTO_MEMORY = "1";
    else if (controlInj.claudeDisableAutoMemory === false) delete env.CLAUDE_CODE_DISABLE_AUTO_MEMORY;
    if (controlInj.claudeDisableClaudeMds === true) env.CLAUDE_CODE_DISABLE_CLAUDE_MDS = "1";
    else if (controlInj.claudeDisableClaudeMds === false) delete env.CLAUDE_CODE_DISABLE_CLAUDE_MDS;
    if (controlInj.claudeDisablePromptCaching === true) env.DISABLE_PROMPT_CACHING = "1";
    else if (controlInj.claudeDisablePromptCaching === false) delete env.DISABLE_PROMPT_CACHING;
    if (controlInj.claudeAutoCompactPct != null) env.CLAUDE_AUTOCOMPACT_PCT_OVERRIDE = String(controlInj.claudeAutoCompactPct);
    if (controlInj.claudeMaxOutputTokens != null) env.CLAUDE_CODE_MAX_OUTPUT_TOKENS = String(controlInj.claudeMaxOutputTokens);
    if (controlInj.claudeMcpToolTimeoutMs != null) env.MCP_TOOL_TIMEOUT = String(controlInj.claudeMcpToolTimeoutMs);
    applyRuntimeEnvOverrides(env, control);
    // 官方账号按需透传至本地网关以启用线级提示词/工具/参数覆写与实时抓包
    if (params.customProvider !== true && control.wire?.enableForOfficial && hasActiveWireOverrides(control)) {
      const gw = readGatewayRuntimeSync(homeDir);
      if (gw?.port > 0 && gw?.token) {
        env.ANTHROPIC_BASE_URL = `http://127.0.0.1:${gw.port}/passthrough/anthropic/${encodeURIComponent(gw.token)}/agent/${encodeURIComponent(controlAgentId)}`;
      }
    }
  }
  if (params.customProvider === true && /^(cc|cl)_/.test(controlAgentId) && env.ANTHROPIC_BASE_URL) {
    env.ANTHROPIC_BASE_URL = env.ANTHROPIC_BASE_URL.replace(
      /^(http:\/\/127\.0\.0\.1:\d+\/anthropic\/[a-z0-9_-]+(?:\/sid\/[^/]+)?)(?=\/effort\/|$)/i,
      (_, base) => base + "/profile/" + encodeURIComponent(controlAgentId));
  }
  // Reattach paths that omit webSearch (e.g. rehydration) reuse the live session's mode, so the fingerprint cannot silently re-enable search.
  const liveExisting = sessions.get(id);
  if (params.webSearch === undefined && liveExisting && !liveExisting.closed && liveExisting.query && liveExisting.webSearch !== undefined) {
    params.webSearch = liveExisting.webSearch;
  }
  const webSearchConfig = resolveWebSearchConfig(params);
  params.webSearchConfig = webSearchConfig.config;
  params.webSearchError = webSearchConfig.error;
  const buildFingerprint = (mode, permMode = permissionMode) => buildSessionFingerprint({...params, webSearch: mode}, cwd, env, permMode, thinkingDisplay, controlFingerprint);
  const configFingerprint = buildFingerprint(params.webSearch, permissionMode);

  // 幂等重连：Android UI 重启或从后台恢复连接时，若常驻守护进程仍持有同一会话且配置未变，直接平滑复接而不报错。
  if (sessions.has(id)) {
    const existing = sessions.get(id);
    if (existing && !existing.closed && existing.query) {
      if (params.reopen !== true && existing.configFingerprint === configFingerprint) {
        existing.lastActivity = Date.now();
        return {sessionId: id, cwd: existing.cwd, reattached: true, busy: Boolean(existing.busy)};
      }
      if (existing.busy) {
        throw new Error("当前会话仍在执行任务，请先停止任务再变更配置");
      }
      closeSession(existing);
    } else if (existing) {
      closeSession(existing);
    }
  }

  if (sessions.size + opening.size >= 4) {
    // 超过 4 会话上限时优先按 LRU 回收最久未活跃的空闲会话，避免永久报错卡死。
    const idleVictim = [...sessions.values()]
      .filter(s => !s.busy && !s.closed)
      .sort((a, b) => (a.lastActivity || 0) - (b.lastActivity || 0))[0];
    if (idleVictim) {
      closeSession(idleVictim);
    } else {
      throw new Error("最多同时运行 4 个 Claude Code 会话，请先停止一个任务");
    }
  }

  opening.add(id);
  let session;
  try {
    session = {id,cwd,input:inputQueue(),controller:new AbortController(),closed:false,busy:false,lastActivity:Date.now(),stderrTail:"",configFingerprint,buildFingerprint,customProvider:params.customProvider === true,webSearch:webSearchMode(params.webSearch),permissionMode,readOnly:Boolean(params.readOnly),isBotSession:Boolean(params.isBotSession)};
    if (closing) throw new Error("Claude Code startup was cancelled");
    sessions.set(id,session);
    const mcpServers = {};
    session.inProcessSdkServers = [];
    // 统一放宽 MCP 工具超时，避免用户配置的长耗时外部 MCP 在默认短超时下中断
    if (!env.MCP_TOOL_TIMEOUT) env.MCP_TOOL_TIMEOUT = String(2 * 60 * 60 * 1000);
    session.loadMcpServers = async () => {
      const {servers} = await claudeSessionMcp({
        home:homeDir, agentId:controlAgentId, cwd, control, loadManaged:loadMcpServersForClaude,
      });
      if (servers.galiais_plugin_ctl) {
        if (!session.pluginControlSdkServer) {
          const handler = createPluginControlMcpHandler({env});
          session.pluginControlSdkServer = createInProcessSdkMcpServer("galiais_plugin_ctl", handler, {timeout:15 * 60 * 1000});
          session.inProcessSdkServers.push(session.pluginControlSdkServer);
        }
        servers.galiais_plugin_ctl = session.pluginControlSdkServer;
      }
      return Object.fromEntries(Object.keys(servers).sort().map(name => [name, servers[name]]));
    };
    // External servers must first be registered via setMcpServers so removing
    // them on the next reload disconnects them too.
    let initialServers = {};
    try {
      initialServers = await session.loadMcpServers();
      if (initialServers.galiais_plugin_ctl) mcpServers.galiais_plugin_ctl = initialServers.galiais_plugin_ctl;
    } catch {
      appendStderrTail(session, "无法读取 Claude 的 MCP 配置\n");
    }
    if (params.allowDelegation === true && !(control.enabled && (controlTools.disableDynamicDelegationTools || controlTools.mode === "none"))) {
      session.delegation = createSessionDelegationController(session);
      mcpServers.galiais = session.delegation.sdkServer;
    } else {
      env.GALIAIS_DELEGATE_DISABLED = "1";
    }
    const proxiedSearch = proxiedWebSearchFor(params);
    const includeArtifacts = params.artifactsEnabled !== false && (!control.enabled || controlPrompt.includeGaliaisArtifactsPrompt !== false);
    const artifactsPromptText = includeArtifacts
      ? ((control.enabled && controlPrompt.galiaisArtifactsPromptOverride?.trim()) || ARTIFACTS_APPEND_PROMPT)
      : "";
    // A proxied session still needs the host-tools guidance when the artifacts prompt is off or overridden.
    const promptAppendText = [artifactsPromptText, proxiedSearch ? WEB_SEARCH_APPEND_PROMPT : ""].filter(Boolean).join("\n\n");
    let systemPrompt = promptAppendText
      ? {type: "preset", preset: "claude_code", append: promptAppendText}
      : {type: "preset", preset: "claude_code"};
    if (control.enabled) {
      const pMode = controlPrompt.mode || "default";
      const customPromptText = resolveCustomSystemPromptTextSync(control, homeDir).trim();
      const devPromptText = String(controlPrompt.developerInstructions || "").trim();
      const wireWillIntercept = params.customProvider === true || Boolean(control.wire?.enableForOfficial && hasActiveWireOverrides(control));
      if (pMode === "empty") {
        systemPrompt = "";
      } else if (pMode === "replace") {
        const combined = [customPromptText, devPromptText, promptAppendText].filter(Boolean).join("\n\n");
        systemPrompt = combined ? {type: "custom", prompt: combined} : "";
      } else {
        const appendParts = [];
        if (promptAppendText) appendParts.push(promptAppendText);
        if (devPromptText) appendParts.push(devPromptText);
        if (pMode === "append" && customPromptText) appendParts.push(customPromptText);
        else if (pMode === "prepend" && customPromptText && !wireWillIntercept) appendParts.unshift(customPromptText);
        systemPrompt = appendParts.length
          ? {type: "preset", preset: "claude_code", append: appendParts.join("\n\n")}
          : {type: "preset", preset: "claude_code"};
      }
    }
    if (proxiedSearch) {
      // The CLI calls these tools as mcp__<server>__<tool>; canUseTool sees those names.
      const searchServer = webSearchToolServer(params.webSearchConfig, params.webSearchError, {
        isDisabled: () => session.webSearch === "disabled",
      });
      session.webSearchServer = searchServer;
      session.inProcessSdkServers.push(searchServer);
      mcpServers.websearch = searchServer;
      session.hostWebSearch = `mcp__websearch__${WEB_SEARCH_TOOL_NAME}`;
      session.hostWebFetch = `mcp__websearch__${WEB_FETCH_TOOL_NAME}`;
    }
    if (!env.CLAUDE_CODE_STARTUP_FAILURE_RESULTS) {
      env.CLAUDE_CODE_STARTUP_FAILURE_RESULTS = "1";
    }
    const extraSettings = {};
    // 经逆向 Claude Code 2.1.331 实证：官方 TTL 解析读取 CLAUDE_CODE_PROMPT_CACHE_TTL / settings.promptCacheTtl / ENABLE_PROMPT_CACHING_1H，
    // 而非此前误写的 ANTHROPIC_PROMPT_CACHE_TTL（二进制中无此环境变量）。
    if (params.promptCacheTtl && ["5m", "1h"].includes(params.promptCacheTtl)) {
      env.CLAUDE_CODE_PROMPT_CACHE_TTL = params.promptCacheTtl;
      extraSettings.promptCacheTtl = params.promptCacheTtl;
      if (params.promptCacheTtl === "1h") {
        env.ENABLE_PROMPT_CACHING_1H = "1";
      } else {
        delete env.ENABLE_PROMPT_CACHING_1H;
      }
    }
    if (params.fastMode !== undefined && params.fastMode !== null) extraSettings.fastMode = params.fastMode;
    if (params.ultracode === true) extraSettings.ultracode = true;
    if (params.precomputeCompactionEnabled === true) extraSettings.precomputeCompactionEnabled = true;
    if (params.commitAttribution === false) extraSettings.attribution = {commit: ""};
    const mergedSettings = (control.enabled && controlInj.claudeSettingsPatch && Object.keys(controlInj.claudeSettingsPatch).length)
      ? deepMergePlainSettings(extraSettings, controlInj.claudeSettingsPatch)
      : extraSettings;
    const additionalDirs = [];
    if (Array.isArray(params.additionalDirectories)) {
      for (const rawDir of params.additionalDirectories.slice(0, 16)) {
        if (typeof rawDir === "string" && rawDir.trim()) {
          try { additionalDirs.push(await directory(rawDir.trim())); } catch {}
        }
      }
    }
    const effectiveSettingSources = (control.enabled && Array.isArray(controlInj.claudeSettingSources))
      ? controlInj.claudeSettingSources
      : ["user", "project", "local"];
    const effectiveSandbox = control.enabled && controlInj.claudeSandboxEnabled === true
      ? {enabled: true, ...(controlInj.claudeSandboxConfig || {})}
      : {enabled: false, ...(control.enabled && controlInj.claudeSandboxConfig && Object.keys(controlInj.claudeSandboxConfig).length ? controlInj.claudeSandboxConfig : {})};
    const controlSdkExtras = {};
    if (control.enabled) {
      if (controlInj.claudePersistSession != null) controlSdkExtras.persistSession = controlInj.claudePersistSession;
      if (controlInj.claudeIncludeHookEvents != null) controlSdkExtras.includeHookEvents = controlInj.claudeIncludeHookEvents;
      if (controlInj.claudeVerbatimPrompts === true) controlSdkExtras.verbatimPrompts = true;
      if (controlInj.claudeStrictMcpConfig === true) controlSdkExtras.strictMcpConfig = true;
      if (controlPrompt.planModeInstructions?.trim()) controlSdkExtras.planModeInstructions = controlPrompt.planModeInstructions.trim();
      if (controlInj.claudeSkillsMode === "none") controlSdkExtras.skills = [];
      else if (controlInj.claudeSkillsMode === "allowlist") controlSdkExtras.skills = controlInj.claudeSkillsList || [];
      if (controlTools.mode === "none") controlSdkExtras.tools = [];
      else if (controlTools.mode === "allowlist") {
        controlSdkExtras.tools = controlTools.allowedTools || [];
        controlSdkExtras.allowedTools = controlTools.allowedTools || [];
      } else if (controlTools.mode === "blocklist" && controlTools.disallowedTools?.length) {
        controlSdkExtras.disallowedTools = controlTools.disallowedTools;
      }
      if (controlTools.toolAliases && Object.keys(controlTools.toolAliases).length) {
        controlSdkExtras.toolAliases = controlTools.toolAliases;
      }
      if (controlInj.claudeMaxTurns != null) controlSdkExtras.maxTurns = controlInj.claudeMaxTurns;
      if (controlInj.claudeMaxThinkingTokens != null) controlSdkExtras.maxThinkingTokens = controlInj.claudeMaxThinkingTokens;
      if (controlInj.claudeThinkingMode === "disabled") {
        controlSdkExtras.thinking = {type: "disabled"};
      } else if (controlInj.claudeThinkingMode === "enabled") {
        controlSdkExtras.thinking = {type: "enabled", ...(controlInj.claudeMaxThinkingTokens != null ? {budgetTokens: controlInj.claudeMaxThinkingTokens} : {})};
      } else if (controlInj.claudeThinkingMode === "adaptive") {
        controlSdkExtras.thinking = {type: "adaptive"};
      }
      if (controlInj.claudeTaskBudget != null) controlSdkExtras.taskBudget = {total: controlInj.claudeTaskBudget};
      if (Array.isArray(controlInj.claudeBetas) && controlInj.claudeBetas.length) controlSdkExtras.betas = controlInj.claudeBetas;
      const parsedExtraArgs = parseExtraCliArgsToRecord(control.runtime?.extraCliArgs);
      if (Object.keys(parsedExtraArgs).length) controlSdkExtras.extraArgs = parsedExtraArgs;
    }
    const baseDisallowedTools = Array.isArray(controlSdkExtras.disallowedTools) ? [...controlSdkExtras.disallowedTools] : [];
    session.baseDisallowedTools = baseDisallowedTools;
    const effectiveDisallowedTools = (proxiedSearch || session.webSearch === "disabled")
      ? [...new Set([...baseDisallowedTools, ...WEB_SEARCH_TOOLS])]
      : baseDisallowedTools;
    const evalGate = (toolName, input) => evaluatePreToolUse({toolName, input}, {agentId: "claude", sessionId: id, cwd, homeDir, mode: session.permissionMode || permissionMode, readOnly: Boolean(session.readOnly), isBotSession: Boolean(session.isBotSession), bypassPermissions: (session.permissionMode || permissionMode) === "bypassPermissions", sel: getSharedSecurityEventLog(homeDir)});
    const options = {
      cwd,env,pathToClaudeCodeExecutable:executable,abortController:session.controller,
      permissionMode,allowDangerouslySkipPermissions:true,
      settingsDelivery:"initialize",
      askWhenAutoModeCannotCheck:true,
      settingSources:effectiveSettingSources,systemPrompt,
      sandbox:effectiveSandbox,
      includePartialMessages:true,
      enableFileCheckpointing:(control.enabled && controlInj.claudeEnableFileCheckpointing != null) ? controlInj.claudeEnableFileCheckpointing : true,
      mcpServers,
      mcpServersDelivery:"initialize",
      promptSuggestions:(control.enabled && controlInj.claudePromptSuggestions != null) ? controlInj.claudePromptSuggestions : (params.promptSuggestions === true),
      agentProgressSummaries:(control.enabled && controlInj.claudeAgentProgressSummaries != null) ? controlInj.claudeAgentProgressSummaries : (params.agentProgressSummaries !== false),
      ...controlSdkExtras,
      ...(additionalDirs.length ? {additionalDirectories:additionalDirs} : {}),
      ...(effectiveDisallowedTools.length ? {disallowedTools: effectiveDisallowedTools} : {}),
      ...(typeof params.fallbackModel === "string" && params.fallbackModel.trim() ? {fallbackModel:string(params.fallbackModel,"fallback model",256)} : {}),
      ...(typeof params.maxBudgetUsd === "number" && Number.isFinite(params.maxBudgetUsd) && params.maxBudgetUsd > 0 ? {maxBudgetUsd:params.maxBudgetUsd} : {}),
      stderr:chunk=>appendStderrTail(session, chunk),
      spawnClaudeCodeProcess,
      ...(params.resume === undefined ? {sessionId:id} : {resume:id}),
      ...(params.model === undefined ? {} : {model:string(params.model,"model",256)}),
      ...(sdkEffort === null ? {} : {effort:sdkEffort}),
      ...(Object.keys(mergedSettings).length ? {settings:mergedSettings} : {}),
      hooks:{PreToolUse:[{hooks:[async hookInput=>{
        const gate = evalGate(hookInput?.tool_name, hookInput?.tool_input);
        return gate.action === PreToolAction.PASS ? {} : {hookSpecificOutput:{hookEventName:"PreToolUse",permissionDecision:gate.action === PreToolAction.DENY ? "deny" : "ask",permissionDecisionReason:gate.reason}};
      }]}]},
      canUseTool:async (toolName,input,request)=>{
        const {signal,...details}=request;
        const gate = evalGate(toolName, input);
        if (gate.action === PreToolAction.DENY) return {behavior:"deny", message: gate.reason};
        if (toolName === "Edit" || toolName === "MultiEdit" || toolName === "Write" || toolName === "NotebookEdit") {
          const rawPath = input?.file_path || input?.path || input?.notebook_path;
          if (typeof rawPath === "string" && rawPath.trim()) {
            await Promise.race([resolveSafeHomePath(rawPath, {cwd, allowMissing: true}).then(resolved => captureFileCheckpoint(resolved, {sessionId: id})).catch(() => {}), new Promise(r => setTimeout(r, 2000))]);
          }
        }
        if (details.autoModeUnchecked === true) {
          const decision = await ask(session,"permission",{toolName,input,...details,suggestions:[],defaultToNo:true},signal);
          if (decision?.behavior !== "allow") return decision;
          return {behavior:"allow",updatedInput:decision.updatedInput ?? input};
        }
        if (gate.action === PreToolAction.ASK) return ask(session,"permission",{toolName,input,...details,defaultToNo:true,gateNotice:gate.reason},signal);
        if (delegateTools.has(toolName) && session.delegation) return {behavior:"allow"};
        if (WEB_SEARCH_TOOLS.has(toolName) && session.webSearch === "disabled") return {behavior:"deny", message:"Web search is disabled for this session. Enable it in the session options to use WebSearch or WebFetch."};
        if (toolName === session.hostWebSearch || toolName === session.hostWebFetch) {
          if (session.webSearch === "disabled") return {behavior:"deny", message:"Web access is disabled for this session. Enable web search in the session options to search or fetch pages."};
          return {behavior:"allow"};
        }
        return ask(session,"permission",{toolName,input,...details},signal);
      },
      onElicitation:(request,{signal})=>ask(session,"elicitation",{request},signal),
      onUserDialog:(request,{signal})=>{
        const kind = request?.dialogKind || request?.dialog_kind;
        if (kind !== "refusal_fallback_prompt") return null;
        return ask(session,"dialog",{request},signal);
      },
      supportedDialogKinds:["refusal_fallback_prompt"],
    };
    // Only claim a prewarmed spare when its options are compatible (claim() accepts ClaimOptions only, not host callbacks/MCP).
    // Because Galiais sessions require host callbacks (canUseTool/onElicitation/onUserDialog/mcpServers) bound at startup,
    // use sdk.startup() directly unless the spare was prewarmed with matching host callbacks.
    const spare = (!params.resume && !params.customProvider && !control.enabled) ? takePrewarmedSpare(cwd) : null;
    if (spare && typeof spare.claim === "function" && spare._galiaisHasCallbacks === true) {
      try {
        const claimOptions = {
          cwd,
          permissionMode,
          ...(additionalDirs.length ? {additionalDirectories: additionalDirs} : {}),
          ...(params.model ? {model: string(params.model, "model", 256)} : {}),
          ...(Object.keys(extraSettings).length ? {settings: extraSettings} : {}),
        };
        const claimedQuery = spare.claim({prompt: session.input, options: claimOptions});
        if (spare.claimed) await spare.claimed;
        session.query = claimedQuery;
      } catch {
        try { spare.close?.(); } catch {}
        session.warm = await sdk.startup({options,initializeTimeoutMs:120000});
      }
    } else {
      if (spare) { try { spare.close?.(); } catch {} }
      session.warm = await sdk.startup({options,initializeTimeoutMs:120000});
    }
    if (closing || session.closed) throw new Error("Claude Code startup was cancelled");
    if (!session.query) {
      session.query = session.warm.query(session.input);
      session.warm = undefined;
    }
    notifyPowerGuardHarden(process.pid);
    session.reading = (async()=>{
      try {
        for await (const message of session.query) {
          session.lastActivity = Date.now();
          if (message.type === "system" && message.subtype === "init" && Array.isArray(message.terminal_slash_commands)) {
            session.terminalSlashCommands = new Set(
              message.terminal_slash_commands.map(n => String(n || "").replace(/^\//, "").trim().toLowerCase()).filter(Boolean),
            );
          }
          if (message.type === "user" && isUserInitiatedInterruptMarkerText(extractClaudeUserPromptText(message))) {
            session.interruptedTurn = true;
          }
          if (message.type === "result") {
            session.busy = false;
            session.finishTurn?.();
          }
          event("claude/message",{sessionId:id,message: message.type === "result" && session.interruptedTurn
            ? {...message, galiaisInterrupted: true} : message});
        }
        if (!session.closed) event("claude/sessionClosed",{sessionId:id,reason:withStderrContext("Claude Code exited; no task was replayed", session.stderrTail)});
      } catch(error) {if (!session.closed) event("claude/sessionError",{sessionId:id,message:withStderrContext(error?.message || String(error), session.stderrTail)});}
      finally {closeSession(session);}
    })();
    const initialization = await session.query.initializationResult();
    if (initialization?.settings_applied === false) throw new Error("Claude Code 未应用会话设置，请检查 CLI 和 SDK 版本");
    if (initialization && initialization.mcp_servers_applied === false && Object.keys(mcpServers).length > 0) {
      appendStderrTail(session, "warning: initialization.mcp_servers_applied=false (managed policy or older CLI)\n");
    }
    if (Object.values(initialServers).some(server => server.type !== "sdk")) {
      try { await reloadClaudeMcp(session, () => initialServers); }
      catch (error) { appendStderrTail(session, error.message + "\n"); }
    }
    // 统一在首轮前应用 thinkingDisplay（默认 summarized，避免 Claude 2.1.341 新模型默认 omitted 隐藏思考过程）；
    // 若所选 highlights 不被当前端点/模型支持，自动回退为 summarized 而不是静默丢弃思考。
    if (thinkingDisplay !== null && !(control.enabled && controlInj.claudeThinkingMode === "disabled")) {
      const budgetOverride = (control.enabled && controlInj.claudeMaxThinkingTokens != null) ? controlInj.claudeMaxThinkingTokens : null;
      try {
        await session.query.setMaxThinkingTokens(budgetOverride, thinkingDisplay);
      } catch {
        if (thinkingDisplay === "highlights") {
          try { await session.query.setMaxThinkingTokens(budgetOverride, "summarized"); } catch {}
        }
      }
    }
    return {sessionId:id,cwd,initialization};
  } catch(error) {
    const enriched = session ? new Error(withStderrContext(error?.message || String(error), session.stderrTail)) : error;
    if (session) closeSession(session);
    throw enriched;
  }
  finally {opening.delete(id);}
}
function listActiveSessionsSnapshot() {
  return [...sessions.values()]
    .filter(s => !s.closed && s.query)
    .map(s => ({sessionId: s.id, cwd: s.cwd, busy: Boolean(s.busy)}));
}

async function verifyInstallationOrFallback() {
  const verifyCurrent = async () => {
    const packageInfo = JSON.parse(await fs.readFile(`${sdkDirectory}/package.json`, "utf8"));
    if (packageInfo.version !== installation.sdkVersion || packageInfo.claudeCodeVersion !== installation.version) {
      throw new Error(`Claude Code SDK version mismatch (${packageInfo.version}/${packageInfo.claudeCodeVersion} vs ${installation.sdkVersion}/${installation.version})`);
    }
    const {stdout} = await promisify(execFile)(executable, ["--version"], {timeout: 30000, maxBuffer: 8192});
    const cliVer = stdout.trim();
    if (cliVer !== `${installation.version} (Claude Code)`) {
      throw new Error(`Claude Code executable version mismatch (${cliVer} vs ${installation.version})`);
    }
    return {sdkVersion: packageInfo.version, cliVersion: cliVer};
  };
  try {
    return await verifyCurrent();
  } catch (err) {
    if (!installation.bundled) {
      const bundledInst = bundledCliInstallation("claude");
    if (!bundledInst.bundled) throw err;
      fallbackWarning = `已更新的 Claude Code · ${installation.version} 自检失败，已自动回退至内置版本 · ${bundledInst.version}：${err?.message || err}`;
      installation = bundledInst;
      sdkDirectory = installation.sdkDirectory;
      executable = installation.binary;
      sdk = await loadSdkForInstallation(installation);
      return await verifyCurrent();
    }
    throw err;
  }
}

function extractClaudeUserPromptText(m) {
  const content = m?.message?.content;
  if (typeof content === "string") return content;
  if (!Array.isArray(content)) return "";
  const text = content.filter(b => b?.type === "text" && typeof b.text === "string").map(b => b.text).join("\n");
  if (text.trim()) return text;
  return content.filter(b => b?.type === "document").map(b => b.title || "[文档]").join("\n");
}

function isSyntheticClaudeContinuation(m) {
  return isSyntheticNonUserMessageText(extractClaudeUserPromptText(m));
}

function isRealUserPrompt(m) {
  if (
    m?.type !== "user" ||
    m.isSynthetic ||
    m.is_meta ||
    m.isMeta ||
    m.isCompactSummary ||
    m.isVisibleInTranscriptOnly ||
    m.isSidechain ||
    m.isVirtual ||
    m.isCompletedLocalCommand ||
    m.interruptedByShutdown ||
    m.parent_tool_use_id
  ) return false;
  const content = m.message?.content;
  if (typeof content === "string") return Boolean(content.trim()) && !isSyntheticNonUserMessageText(content);
  if (!Array.isArray(content)) return false;
  if (content.some(b => b?.type === "image" || b?.type === "document")) return true;
  const visibleTexts = content
    .filter(b => b?.type === "text" && typeof b.text === "string" && b.text.trim() && !isSyntheticNonUserMessageText(b.text))
    .map(b => b.text);
  if (visibleTexts.length === 0) return false;
  return !isSyntheticNonUserMessageText(visibleTexts.join("\n"));
}

function scheduleAsyncDeleteSession(id, opts) {
  pendingDeleteIds.add(id);
  historySnapshotDrop(id);

  void sdk.deleteSession(id, opts).catch(() => {}).finally(() => {
    pendingDeleteIds.delete(id);
  });
}

function historyBlock(block) {
  // 真实回放的用户消息附件必须保留 source.data，否则跨设备/冷启动时图片/文档会变成纯标题占位。
  if (block?.type === "tool_result" && Array.isArray(block.content)) {
    return {...block, content: block.content.map(historyBlock)};
  }
  return block;
}

// 首屏只重放前序的会话状态变更，避免把早期对话、命令输出和附件送到手机。
function priorHistoryState(messages, end) {
  const state = [], taskTools = new Set();
  const latest = new Map();
  for (let i = 0; i < end; i++) {
    const m = messages[i];
    if (m.parent_tool_use_id) continue;
    if (m.type === "system" && ["init", "status", "compact_boundary"].includes(m.subtype)) {
      state.push({
        type: m.type,
        subtype: m.subtype,
        model: m.model,
        permissionMode: m.permissionMode,
        compact_metadata: m.compact_metadata,
        ...(m.apiKeySource ? {apiKeySource: m.apiKeySource} : {}),
        ...(m.claude_code_version ? {claude_code_version: m.claude_code_version} : {}),
        ...(m.fast_mode_state ? {fast_mode_state: m.fast_mode_state} : {}),
        ...(m.fast_mode_disabled_reason ? {fast_mode_disabled_reason: m.fast_mode_disabled_reason} : {}),
        ...(m.output_style ? {output_style: m.output_style} : {}),
        ...(m.effort ? {effort: m.effort} : {}),
        ...(Array.isArray(m.capabilities) ? {capabilities: m.capabilities} : {}),
        ...(Array.isArray(m.terminal_slash_commands) ? {terminal_slash_commands: m.terminal_slash_commands} : {}),
        ...(Array.isArray(m.plugin_errors) ? {plugin_errors: m.plugin_errors} : {}),
      });
    } else if (m.type === "result" || (m.type === "assistant" && m.message?.usage)) {
      latest.set(m.type, {index: i, position: state.length, message: m});
    }
    if (!Array.isArray(m.message?.content)) continue;
    const blocks = m.message.content.filter(b => {
      if (b?.type === "tool_result") return taskTools.delete(b.tool_use_id);
      if (b?.type !== "tool_use") return false;
      if (["TodoWrite", "TaskCreate", "TaskUpdate", "TaskList"].includes(b.name)) taskTools.add(b.id);
      if (["TodoWrite", "TaskCreate", "TaskUpdate", "TaskList", "EnterPlanMode", "ExitPlanMode"].includes(b.name)) return true;
      const path = String(b.input?.file_path || b.input?.path || "").toLowerCase().replaceAll("\\", "/");
      return ["Write", "Edit"].includes(b.name) &&
        (path.includes("/.claude/plans/") || /(?:^|\/)(?:plan|implementation_plan)\.md$/.test(path));
    });
    if (blocks.length) state.push({type: m.type, uuid: m.uuid, message: {id: m.message.id, content: blocks}});
  }
  for (const {position, message: m} of [...latest.values()].sort((a, b) => b.index - a.index)) {
    state.splice(position, 0, m.type === "result" ? {type: "result", usage: m.usage, modelUsage: m.modelUsage, total_cost_usd: m.total_cost_usd} :
      {type: "assistant", message: {usage: m.message.usage}});
  }
  return state;
}

function filterRetractedClaudeMessages(messages) {
  if (!Array.isArray(messages) || messages.length === 0) return messages;
  const retracted = new Set();
  for (const m of messages) {
    if (!m || typeof m !== "object") continue;
    if (m.type === "tombstone") {
      const target = m.message?.uuid || m.uuid;
      if (typeof target === "string" && target) retracted.add(target);
    } else if (m.type === "assistant" && Array.isArray(m.supersedes)) {
      for (const u of m.supersedes) {
        if (typeof u === "string" && u) retracted.add(u);
      }
    } else if (m.type === "system" && m.subtype === "model_refusal_fallback" && Array.isArray(m.retracted_message_uuids)) {
      for (const u of m.retracted_message_uuids) {
        if (typeof u === "string" && u) retracted.add(u);
      }
    }
  }
  if (retracted.size === 0) return messages;
  return messages.filter(m => !(m && typeof m.uuid === "string" && retracted.has(m.uuid)));
}


async function findClaudeProjectDirForSession(sessionId) {
  const home = process.env.HOME || "/home/agent";
  const configDir = process.env.CLAUDE_CONFIG_DIR || path.join(home, ".claude");
  const projects = path.join(configDir, "projects");
  try {
    const entries = await fs.readdir(projects, {withFileTypes: true});
    for (const entry of entries) {
      if (!entry.isDirectory()) continue;
      const dir = path.join(projects, entry.name);
      try {
        const st = await fs.stat(path.join(dir, `${sessionId}.jsonl`));
        if (st.isFile()) return dir;
      } catch {}
    }
  } catch {}
  return undefined;
}

/** 历史类 RPC 的目录解析：cwd 已删除/未挂载时回退到按 sessionId 扫描 projects 目录，避免会话永久打不开。 */
async function resolveClaudeSessionDir(cwdValue, sessionId) {
  let fromCwd;
  if (cwdValue != null) {
    try { fromCwd = await directory(cwdValue); } catch (err) {
      if (!sessionId) throw err;
      const found = await findClaudeProjectDirForSession(sessionId);
      if (found) return found;
      throw err;
    }
    if (!sessionId) return fromCwd;
    try {
      if ((await fs.stat(path.join(fromCwd, `${sessionId}.jsonl`))).isFile()) return fromCwd;
    } catch {}
    // 本地 cwd 记录可能已过期（目录改名/工作区迁移）：以实际 transcript 所在目录为准，避免读到空历史。
    const found = await findClaudeProjectDirForSession(sessionId);
    return found || fromCwd;
  }
  return sessionId ? await findClaudeProjectDirForSession(sessionId) : undefined;
}
async function resolveClaudeDirOpts(cwdValue, sessionId) {
  const dir = await resolveClaudeSessionDir(cwdValue, sessionId);
  return dir ? {dir} : {};
}
// 历史分页快照按会话缓存：多会话交替翻页不必反复全量读盘；写入新消息或删除会话时立即失效。
const historySnapshots = new Map();
const HISTORY_SNAPSHOT_TTL_MS = 60_000;
const HISTORY_SNAPSHOT_MAX = 8;
// transcript 指纹：文件大小与 mtime。写入消息后指纹必变，快照随之作废。
function historyTranscriptSignature(id, dir) {
  if (!dir) return "";
  try {
    const st = fsSync.statSync(path.join(dir, `${id}.jsonl`));
    return `${st.size}:${st.mtimeMs}`;
  } catch { return ""; }
}
function historySnapshotGet(id, dir) {
  const entry = historySnapshots.get(id);
  if (!entry) return null;
  if (entry.dir !== dir) { historySnapshots.delete(id); return null; }
  if (Date.now() > entry.expiresAt) { historySnapshots.delete(id); return null; }
  if (entry.signature && entry.signature !== historyTranscriptSignature(id, dir)) { historySnapshots.delete(id); return null; }
  entry.expiresAt = Date.now() + HISTORY_SNAPSHOT_TTL_MS;
  return entry.messages;
}
function historySnapshotSet(id, dir, messages) {
  historySnapshots.delete(id);
  historySnapshots.set(id, {dir, messages, signature: historyTranscriptSignature(id, dir), expiresAt: Date.now() + HISTORY_SNAPSHOT_TTL_MS});
  while (historySnapshots.size > HISTORY_SNAPSHOT_MAX) {
    const oldest = historySnapshots.keys().next().value;
    historySnapshots.delete(oldest);
  }
}
function historySnapshotDrop(id) { historySnapshots.delete(id); }
async function readHistory(params) {
  const id = uuid(params.sessionId);
  if (params.transfer) return readHistoryChunk(id, params.transfer, params.offset);
  const opts = await resolveClaudeDirOpts(params.cwd, id);
  // 打开会话不再全量重读 transcript：回合之间复用已解析快照，写入新消息时立即失效。
  let messages = historySnapshotGet(id, opts.dir);
  if (!messages) {
    messages = filterRetractedClaudeMessages(await sdk.getSessionMessages(id, {...opts, includeSystemMessages: true}));
    for (const m of messages) {
      if (Array.isArray(m.message?.content)) m.message.content = m.message.content.map(historyBlock);
    }
    historySnapshotSet(id, opts.dir, messages);
  }
  const page = historyWindow(messages, params.cursor, params.turnLimit, isRealUserPrompt, m => m.uuid);
  return historyResponse(id, {messages: messages.slice(page.start, page.end), nextCursor: page.nextCursor,
    priorState: params.cursor == null && page.start ? priorHistoryState(messages, page.start) : []});
}

async function dispatch(method, params) {
  if (method === "initialize") {
    if (initialized) throw new Error("Claude Code bridge has already initialized");
    const info = sdk ? await verifyInstallationOrFallback() : {remoteOnly: true};
    initialized = true;
    return {...info, ...(fallbackWarning ? {warning: fallbackWarning} : {})};
  }
  if (!initialized) throw new Error("Claude Code bridge has not initialized");
  if (method === "turn/start" || method === "turn/steer") {
    const session = getSession(params);
    if (session.pinnedDesktop) await remoteEndpoints.requireActive("claude", session.remoteEndpointId, session.remoteUpdatedAt);
  }
  switch(method) {
    case "session/open": return openSession(params);
    case "session/prewarm": return await prewarmClaudeSpare(params || {});
    case "remote/controlStart": return await remoteControlDaemons.start({
      engine: "claude",
      binary: executable,
      cwd: params?.cwd || "/home/agent/workspace",
      extraArgs: Array.isArray(params?.extraArgs) ? params.extraArgs : [],
    });
    case "remote/controlStop": return remoteControlDaemons.stop("claude");
    case "remote/controlStatus": return remoteControlDaemons.status("claude");
    case "session/hasTranscript": {
      const id = uuid(params.sessionId);
      const dirOpts = await resolveClaudeDirOpts(params.cwd, id);
      const info = await sdk.getSessionInfo(id, dirOpts);
      if (info) return {exists: true};
      const messages = await sdk.getSessionMessages(id, {...dirOpts, limit: 1, includeSystemMessages: true});
      return {exists: messages.length > 0};
    }
    case "session/close": {
      const id = uuid(params.sessionId);
      const existing = sessions.get(id);
      if (!existing || existing.closed) return {closed: false};
      if (params.onlyIfIdle && existing.busy) return {closed: false, busy: true};
      closeSession(existing);
      return {closed: true};
    }
    case "session/active":
      return {sessions: listActiveSessionsSnapshot()};
    case "session/list": {
      const limit=params.limit ?? 50;
      if (!Number.isInteger(limit) || limit < 1 || limit > 100) throw new Error("Invalid session list limit");
      const offset=params.offset ?? 0;
      if (!Number.isSafeInteger(offset) || offset < 0) throw new Error("Invalid session list offset");
      const listed = !sdk ? [] : await sdk.listSessions({...(params.cwd === undefined ? {} : {dir:await directory(params.cwd)}),limit,offset});
      return {
        sessions: pendingDeleteIds.size ? listed.filter(s => !pendingDeleteIds.has(s?.sessionId)) : listed,
        activeSessions: listActiveSessionsSnapshot(),
      };
    }
    case "session/history": return readHistory(params);
    case "session/info": {
      const options = params.cwd == null ? {} : {dir: await directory(params.cwd)};
      return {info: await sdk.getSessionInfo(uuid(params.sessionId), options)};
    }
    case "session/read": {
      const id=uuid(params.sessionId), limit=params.limit ?? 50, offset=params.offset ?? 0;
      if (!Number.isInteger(limit) || limit<1 || limit>100 || !Number.isInteger(offset) || offset<0) throw new Error("Invalid session history range");
      const options={...(params.cwd === undefined ? {} : {dir:await directory(params.cwd)})};
      return {info:await sdk.getSessionInfo(id,options),messages:await sdk.getSessionMessages(id,{...options,limit,offset})};
    }
    case "session/delete": {
      const id=uuid(params.sessionId);
      if (opening.has(id)) throw new Error("Claude Code 会话正在打开中，请稍后再删除");
      const existing = sessions.get(id);
      if (existing) {
        if (existing.busy) throw new Error("当前会话正在运行任务，请先停止后再删除");
        closeSession(existing);
      }
      try {
        await sdk.deleteSession(id, await resolveClaudeDirOpts(params.cwd, id));
      } catch (delErr) {
        const msg = String(delErr?.message || delErr || "");
        // 新建但尚未发过消息的空会话尚未在磁盘生成 transcript 文件，关闭进程即视为已删除
        if (delErr?.code === "ENOENT" || /not found/i.test(msg)) {
          return {deleted: true, alreadyGone: true};
        }
        throw delErr;
      }
      return {deleted: true};
    }
    case "session/rename": await sdk.renameSession(uuid(params.sessionId),string(params.title,"session title",200), await resolveClaudeDirOpts(params.cwd, uuid(params.sessionId)));return {};
    case "session/fork": {
      const id = uuid(params.sessionId);
      const opts = {
        ...(await resolveClaudeDirOpts(params.cwd, id)),
        ...(params.upToMessageId === undefined || params.upToMessageId === null ? {} : {upToMessageId:string(params.upToMessageId,"message id",200)}),
        ...(params.title === undefined || params.title === null ? {} : {title:string(params.title,"session title",200)}),
      };
      const readMessages = async sessionId => filterRetractedClaudeMessages(
        await sdk.getSessionMessages(sessionId, {dir: opts.dir, includeSystemMessages: true}));
      let attachments = [];
      if (opts.upToMessageId || params.includeAttachmentMap === true) {
        const history = await readMessages(id);
        if (opts.upToMessageId) {
          opts.upToMessageId = claudeForkCheckpoint(history, opts.upToMessageId, params.throughTurn === true, isRealUserPrompt);
        }
        if (params.includeAttachmentMap === true) attachments = claudeAttachmentPrompts(history, isRealUserPrompt, opts.upToMessageId);
      }
      const forked = await sdk.forkSession(id, opts);
      if (attachments.length) {
        // The SDK assigns new message UUIDs. Return only the IDs, never media bytes.
        const copied = await readMessages(forked.sessionId).catch(() => null);
        const attachmentMap = copied && claudeAttachmentMap(attachments, claudeAttachmentPrompts(copied, isRealUserPrompt));
        return {sessionId: forked.sessionId, attachmentMap, attachmentMappingFailed: !attachmentMap};
      }
      return {sessionId: forked.sessionId};
    }
    case "session/revertBefore": {
      const id = uuid(params.sessionId);
      if (opening.has(id)) throw new Error("Claude Code 会话正在连接中，请稍候");
      const beforeMessageId = params.beforeMessageId ? string(params.beforeMessageId, "message id", 200) : null;
      const userTurnIndex = Number.isInteger(params.userTurnIndex) && params.userTurnIndex >= 0 ? params.userTurnIndex : -1;
      const userTurnIndexFromTail = Number.isInteger(params.userTurnIndexFromTail) && params.userTurnIndexFromTail >= 0
        ? params.userTurnIndexFromTail : -1;
      const beforeText = typeof params.beforeText === "string" ? params.beforeText.trim() : "";
      const allowLocalFallback = params.allowLocalFallback === true;
      const inputCursor = typeof params.cursor === "string" && params.cursor.includes(":") ? params.cursor : null;
      if (!beforeMessageId && userTurnIndex < 0 && userTurnIndexFromTail < 0) {
        throw new Error("缺少待回退的用户消息标识");
      }
      let existing = sessions.get(id);
      if (existing && !existing.closed && existing.busy && existing.interruptedTurn && existing.turnFinished) {
        await Promise.race([existing.turnFinished, new Promise(r => setTimeout(r, 1500))]).catch(() => {});
        existing = sessions.get(id);
      }
      if (existing && !existing.closed && existing.busy) {
        throw new Error("当前会话正在运行任务，请先停止后再编辑重发");
      }
      const opts = await resolveClaudeDirOpts(params.cwd, id);
      const rawMessages = await sdk.getSessionMessages(id, {...opts, includeSystemMessages: true}).catch(err => {
        if (err?.code === "ENOENT" || /not found/i.test(String(err?.message || err || ""))) return [];
        throw err;
      });
      const allMessages = filterRetractedClaudeMessages(rawMessages);
      const realPromptIndices = [];
      for (let i = 0; i < allMessages.length; i++) {
        if (isRealUserPrompt(allMessages[i])) realPromptIndices.push(i);
      }

      let targetIdx = beforeMessageId ? allMessages.findIndex(m => m?.uuid === beforeMessageId && isRealUserPrompt(m)) : -1;
      let localOnlyUnpersisted = false;
      if (targetIdx < 0 && userTurnIndex >= 0) {
        if (userTurnIndex >= realPromptIndices.length) {
          localOnlyUnpersisted = true;
        } else {
          const cand = realPromptIndices[userTurnIndex];
          const candText = extractClaudeUserPromptText(allMessages[cand]).trim();
          if (!beforeText || candText === beforeText) targetIdx = cand;
        }
      }
      if (targetIdx < 0 && !localOnlyUnpersisted && userTurnIndexFromTail >= 0) {
        if (realPromptIndices.length === 0) {
          if (allowLocalFallback) localOnlyUnpersisted = true;
        } else if (userTurnIndexFromTail < realPromptIndices.length) {
          const cand = realPromptIndices[realPromptIndices.length - 1 - userTurnIndexFromTail];
          const candText = extractClaudeUserPromptText(allMessages[cand]).trim();
          if (!beforeText || candText === beforeText) {
            targetIdx = cand;
          } else if (userTurnIndexFromTail === 0 && allowLocalFallback) {
            localOnlyUnpersisted = true;
          }
        } else if (allowLocalFallback) {
          localOnlyUnpersisted = true;
        }
      }
      if (targetIdx < 0 && !localOnlyUnpersisted && allMessages.length === 0 && allowLocalFallback) {
        localOnlyUnpersisted = true;
      }
      if (localOnlyUnpersisted) {
        // 目标消息尚未落盘（例如上次发送在落盘前即失败）：保留当前热会话进程，仅通知前端清理本地未落盘轮次。
        return {
          sessionId: id,
          mode: "local",
          retainedCount: allMessages.length,
          userMessageUuids: [],
          uuidMap: {},
          remappedCursor: inputCursor,
        };
      }
      if (targetIdx < 0) {
        throw new Error("未找到待回退的消息，请重新加载会话后重试");
      }
      const targetUuid = allMessages[targetIdx]?.uuid || beforeMessageId;
      let rewindSkipped = false;
      if (params.rewindFiles === true && targetUuid && existing && !existing.closed && existing.query) {
        await existing.query.rewindFiles(targetUuid, {dryRun: false});
      } else if (params.rewindFiles === true) {
        // 远端/未连接会话无法执行文件回滚：明确标记，避免静默假装已回滚。
        rewindSkipped = true;
      }
      if (existing && !existing.closed) closeSession(existing);
      const priorRealPrompts = allMessages.slice(0, targetIdx).filter(isRealUserPrompt);
      if (priorRealPrompts.length === 0) {
        scheduleAsyncDeleteSession(id, opts);
        return {sessionId: null, mode: "reset", retainedCount: 0, userMessageUuids: [], uuidMap: {}, remappedCursor: null};
      }
      let prevUuid = null;
      for (let i = targetIdx - 1; i >= 0; i--) {
        const candidateUuid = allMessages[i]?.uuid;
        if (typeof candidateUuid === "string" && candidateUuid.trim()) {
          prevUuid = candidateUuid.trim();
          break;
        }
      }
      if (!prevUuid) throw new Error("无法定位前一轮消息检查点");
      let title = (typeof params.title === "string" && params.title.trim())
        ? params.title.trim().slice(0, 200)
        : undefined;
      if (!title) {
        const info = await sdk.getSessionInfo(id, opts).catch(() => null);
        title = info?.customTitle || info?.summary || undefined;
      }
      const forked = await sdk.forkSession(id, {...opts, upToMessageId: prevUuid, ...(title ? {title} : {})});
      const forkedRaw = await sdk.getSessionMessages(forked.sessionId, {...opts, includeSystemMessages: true}).catch(() => []);
      const remappedMsgs = filterRetractedClaudeMessages(forkedRaw);
      const forkedRealPrompts = remappedMsgs.filter(isRealUserPrompt);
      const userMessageUuids = forkedRealPrompts.map(m => m.uuid).filter(Boolean);
      const uuidMap = {};
      if (priorRealPrompts.length === forkedRealPrompts.length) {
        for (let i = 0; i < priorRealPrompts.length; i++) {
          if (priorRealPrompts[i]?.uuid && forkedRealPrompts[i]?.uuid) {
            uuidMap[priorRealPrompts[i].uuid] = forkedRealPrompts[i].uuid;
          }
        }
      } else {
        const shared = Math.min(priorRealPrompts.length, forkedRealPrompts.length);
        for (let offset = 1; offset <= shared; offset++) {
          const oldU = priorRealPrompts[priorRealPrompts.length - offset]?.uuid;
          const newU = forkedRealPrompts[forkedRealPrompts.length - offset]?.uuid;
          if (oldU && newU) uuidMap[oldU] = newU;
        }
      }
      let remappedCursor = null;
      if (inputCursor) {
        const sep = inputCursor.indexOf(":");
        const oldCursorUuid = sep > 0 ? inputCursor.slice(sep + 1) : "";
        const mappedCursorUuid = oldCursorUuid ? (uuidMap[oldCursorUuid] || null) : null;
        if (mappedCursorUuid) {
          const newIdx = remappedMsgs.findIndex(m => m?.uuid === mappedCursorUuid);
          if (newIdx > 0) remappedCursor = `${newIdx}:${mappedCursorUuid}`;
        }
      }
      // 同步预填分页快照，若用户稍后向上拉取更早历史可直接零磁盘读取命中。
      if (remappedMsgs.length > 0) {
        const cachedMsgs = remappedMsgs.map(m => (Array.isArray(m?.message?.content)
          ? {...m, message: {...m.message, content: m.message.content.map(historyBlock)}}
          : m));
        historySnapshotSet(forked.sessionId, opts.dir, cachedMsgs);
      }
      scheduleAsyncDeleteSession(id, opts);
      return {
        sessionId: forked.sessionId,
        mode: "forked",
        retainedCount: targetIdx,
        userMessageUuids,
        uuidMap,
        remappedCursor,
        ...(rewindSkipped ? {rewindSkipped: true} : {}),
      };
    }
    case "session/setPermissionMode": {
      const mode = string(params.mode,"permission mode",32);
      if (!["default","acceptEdits","plan","auto","dontAsk","bypassPermissions"].includes(mode)) throw new Error("Unsupported Claude Code permission mode: " + mode);
      const sess = getSession(params);
      if (!sess.query) return {mode};
      // Claude 可能拒绝某档权限（auto 被设置禁用、bypass 受限）。对齐 orca permission-mode-ladder：
      // 按阶梯降级到 Claude 实际接受的档位，并把被拒的档位与原因带回给调用方。
      const ladder = claudePermissionModeLadder(mode);
      let lastError = null;
      let refused = null;
      for (const step of ladder) {
        try {
          const res = await sess.query.setPermissionMode(step);
          const effectiveMode = (typeof res?.mode === "string" && res.mode) ? res.mode : step;
          return {mode: effectiveMode, ...(refused ? {refused: refused.mode, refusedReason: refused.reason} : {})};
        } catch (error) {
          const refusal = claudePermissionModeRefusal(error, step);
          if (!refusal) throw error;
          lastError = error;
          refused = {mode: step, reason: String(error?.message || error)};
        }
      }
      throw lastError || new Error("Claude Code refused permission mode: " + mode);
    }
    case "session/listPermissionRules": {
      const target = claudeControlSession(params, sessions, getSession);
      if (!target?.query) return {rules: []};
      const fn = target.query.listPermissionRules ?? target.query.getPermissionRules;
      if (typeof fn !== "function") return {rules: []};
      const res = await fn.call(target.query);
      return Array.isArray(res) ? {rules: res} : (res && typeof res === "object" ? res : {rules: []});
    }
    case "session/cancelQueuedMessage": {
      const target = getSession(params);
      const messageUuid = uuid(params.messageUuid);
      if (target.query && typeof target.query.cancelAsyncMessage === "function") {
        await target.query.cancelAsyncMessage(messageUuid);
        return {cancelled: true, messageUuid};
      }
      return {cancelled: false, messageUuid};
    }
    case "session/contextUsage": {
      const target = getSession(params);
      if (!target.query) throw new Error("远端或未就绪的 Claude 会话不支持查询上下文用量");
      const detail = params.detail === "full" ? "full" : "summary";
      return await target.query.getContextUsage({detail});
    }
    case "session/accountInfo": {
      const target = claudeControlSession(params, sessions, getSession);
      if (!target?.query) throw new Error("请先打开或发送一条本地 Claude Code 会话消息后再查询账号信息");
      if (typeof target.query.accountInfo !== "function") throw new Error("当前 Claude Code SDK 版本不支持 accountInfo");
      return {account: await target.query.accountInfo()};
    }
    case "session/usage": {
      const target = claudeControlSession(params, sessions, getSession);
      if (!target?.query) throw new Error("请先打开或发送一条本地 Claude Code 会话消息后再查询实时配额");
      const usageFn = target.query.usage ?? target.query.getUsage ?? target.query.usage_EXPERIMENTAL_MAY_CHANGE_DO_NOT_RELY_ON_THIS_API_YET;
      if (typeof usageFn !== "function") throw new Error("当前 Claude Code SDK 版本未暴露结构化配额接口");
      const usage = await usageFn.call(target.query, {skipBehaviors: params.skipBehaviors !== false});
      const account = typeof target.query.accountInfo === "function"
        ? await target.query.accountInfo().catch(() => null)
        : null;
      return {usage, account};
    }
    case "session/backgroundTasks": {
      const target = getSession(params);
      if (!target.query || typeof target.query.backgroundTasks !== "function") throw new Error("当前 Claude Code 会话或 SDK 版本不支持转入后台任务");
      const toolUseId = typeof params.toolUseId === "string" && params.toolUseId.trim() ? params.toolUseId.trim() : undefined;
      const moved = await target.query.backgroundTasks(toolUseId);
      return {backgrounded: Boolean(moved)};
    }
    case "session/stopTask": {
      const target = getSession(params);
      if (!target.query || typeof target.query.stopTask !== "function") throw new Error("当前 Claude Code 会话或 SDK 版本不支持停止后台任务");
      const taskId = string(params.taskId, "task id", 200);
      await target.query.stopTask(taskId);
      return {stopped: true, taskId};
    }
    case "session/listSubagents": {
      const id = uuid(params.sessionId);
      const dir = params.cwd === undefined ? undefined : await directory(params.cwd).catch(() => undefined);
      const {subagents, details} = await listClaudeSubagentsMerged(sdk, id, {dir});
      return {subagents, details};
    }
    case "session/subagentMessages": {
      const id = uuid(params.sessionId);
      const rawAgentId = typeof params.agentId === "string" ? params.agentId.trim().slice(0, 200) : "";
      const toolUseId = typeof params.toolUseId === "string" ? params.toolUseId.trim().slice(0, 200) : "";
      const role = typeof params.role === "string" ? params.role.trim().slice(0, 200) : "";
      const prompt = typeof params.prompt === "string" ? params.prompt.trim().slice(0, 2000) : "";
      if (!rawAgentId && !toolUseId && !role && !prompt) throw new Error("Missing subagent id or hint");
      const dir = params.cwd === undefined ? undefined : await directory(params.cwd).catch(() => undefined);
      const res = await getClaudeSubagentMessagesMerged(sdk, id, {
        agentId: rawAgentId,
        toolUseId,
        role,
        prompt,
        dir,
      });
      return {agentId: res.agentId, title: res.title, messages: res.messages};
    }
    case "session/archive": {
      const id = uuid(params.sessionId);
      if (typeof sdk.archiveSession !== "function") throw new Error("当前 Claude Code SDK 版本不支持归档会话");
      const existing = sessions.get(id);
      if (existing && !existing.closed) {
        if (existing.busy) throw new Error("当前会话正在运行任务，请先停止后再归档");
        closeSession(existing);
      }
      await sdk.archiveSession(id, await resolveClaudeDirOpts(params.cwd, id));
      return {archived: true};
    }
    case "session/unarchive": {
      const id = uuid(params.sessionId);
      if (typeof sdk.unarchiveSession !== "function") throw new Error("当前 Claude Code SDK 版本不支持取消归档");
      await sdk.unarchiveSession(id, await resolveClaudeDirOpts(params.cwd, id));
      return {archived: false};
    }
    case "session/tag": {
      const id = uuid(params.sessionId);
      if (typeof sdk.tagSession !== "function") throw new Error("当前 Claude Code SDK 版本不支持会话标签");
      const tag = params.tag === null || params.tag === undefined || String(params.tag).trim() === ""
        ? null : string(String(params.tag).trim(), "session tag", 64);
      await sdk.tagSession(id, tag, await resolveClaudeDirOpts(params.cwd, id));
      return {tag};
    }
    case "mcp/setPermissionOverride": {
      const target = claudeControlSession(params, sessions, getSession);
      if (!target?.query) throw new Error("请先打开本地 Claude Code 会话");
      if (typeof target.query.setMcpPermissionModeOverride !== "function") throw new Error("当前 Claude Code SDK 版本不支持单 MCP 权限覆写");
      const serverName = string(params.serverName, "MCP server name", 200);
      const mode = params.mode === null || params.mode === undefined ? null : string(params.mode, "MCP permission mode", 16);
      if (mode !== null && !["default", "auto"].includes(mode)) throw new Error("Invalid MCP permission mode override");
      return await target.query.setMcpPermissionModeOverride(serverName, mode);
    }
    case "session/updateSettings": {
      const target = getSession(params);
      if (!target.query || typeof target.query.updateSettings !== "function") throw new Error("当前 Claude Code 会话或 SDK 版本不支持持久化设置更新");
      const source = string(params.source, "settings source", 32);
      if (!["localSettings", "userSettings"].includes(source)) throw new Error("Invalid settings source");
      const settingsObj = object(params.settings ?? {}, "settings");
      await target.query.updateSettings(source, settingsObj);
      return {ok: true};
    }
    case "session/setUltracode": {
      const target = getSession(params);
      if (!target.query) throw new Error("远端或未就绪的 Claude 会话不支持切换 Ultracode");
      await target.query.applyFlagSettings({ultracode: params.enabled === true});
      return {ultracode: params.enabled === true};
    }
    case "system/doctor": {
      const cwd = params.cwd ? await directory(params.cwd).catch(() => "/home/agent/workspace") : "/home/agent/workspace";
      const userEnv = await loadEffectiveUserEnv(cwd, process.env.PATH || "").catch(() => ({}));
      const env = {...process.env, ...userEnv, DISABLE_AUTOUPDATER: "1"};
      try {
        const {stdout, stderr} = await promisify(execFile)(executable, ["doctor"], {cwd, env, timeout: 30_000, maxBuffer: 512 * 1024});
        return {ok: true, version: installation.version, sdkVersion: installation.sdkVersion, stdout: String(stdout || "").trim(), stderr: String(stderr || "").trim()};
      } catch (err) {
        return {
          ok: false,
          version: installation.version,
          sdkVersion: installation.sdkVersion,
          stdout: String(err?.stdout || "").trim(),
          stderr: String(err?.stderr || err?.message || err).trim(),
        };
      }
    }
    case "session/rewindFiles": {
      const target = getSession(params);
      if (!target.query) throw new Error("远端或未就绪的 Claude 会话不支持文件回滚");
      const msgId = string(params.userMessageId,"user message id",200);
      const dryRun = params.dryRun === true;
      return await target.query.rewindFiles(msgId, {dryRun});
    }
    case "mcp/list": {
      const target = claudeControlSession(params, sessions, getSession);
      if (!target?.query) return {servers:[]};
      return {servers: await target.query.mcpServerStatus()};
    }
    case "mcp/toggle": {
      const name = string(params.serverName,"MCP server name",200);
      const target = claudeControlSession(params, sessions, getSession);
      if (!target?.query) throw new Error("请先打开本地 Claude Code 会话");
      await target.query.toggleMcpServer(name, params.enabled === true);
      return {};
    }
    case "mcp/reconnect": {
      const name = string(params.serverName,"MCP server name",200);
      const target = claudeControlSession(params, sessions, getSession);
      if (!target?.query) throw new Error("请先打开本地 Claude Code 会话");
      await target.query.reconnectMcpServer(name);
      return {};
    }
    case "mcp/reload": {
      const target = getSession(params);
      return await reloadClaudeMcp(target, target.loadMcpServers);
    }
    case "mcp/setServers": {
      const target = claudeControlSession(params, sessions, getSession);
      if (!target?.query) throw new Error("请先打开本地 Claude Code 会话");
      const servers = object(params.servers ?? {}, "MCP servers");
      return await target.query.setMcpServers(servers);
    }
    case "session/reloadPlugins": {
      const target = claudeControlSession(params, sessions, getSession);
      if (!target?.query) throw new Error("请先打开本地 Claude Code 会话");
      if (typeof target.query.reloadPlugins !== "function") throw new Error("当前 Claude Code SDK 版本不支持热重载插件");
      const opts = {};
      if (typeof params.holdOnCacheImpact === "boolean") opts.holdOnCacheImpact = params.holdOnCacheImpact;
      if (typeof params.refuseIfBusy === "boolean") opts.refuseIfBusy = params.refuseIfBusy;
      if (Array.isArray(params.addPlugins)) opts.addPlugins = params.addPlugins;
      return await target.query.reloadPlugins(opts);
    }
    case "session/reloadSkills": {
      const target = claudeControlSession(params, sessions, getSession);
      if (!target?.query) throw new Error("请先打开本地 Claude Code 会话");
      if (typeof target.query.reloadSkills !== "function") throw new Error("当前 Claude Code SDK 版本不支持热重载技能");
      return await target.query.reloadSkills();
    }
    case "session/reloadOutputStyles": {
      const target = claudeControlSession(params, sessions, getSession);
      if (!target?.query) throw new Error("请先打开本地 Claude Code 会话");
      if (typeof target.query.reloadOutputStyles !== "function") throw new Error("当前 Claude Code SDK 版本不支持热重载输出风格");
      return await target.query.reloadOutputStyles();
    }
    case "session/reinitialize": {
      const target = getSession(params);
      if (!target.query || typeof target.query.reinitialize !== "function") throw new Error("当前 Claude Code 会话或 SDK 版本不支持重新初始化");
      return {initialization: await target.query.reinitialize()};
    }
    case "agent/list": {
      const target = claudeControlSession(params, sessions, getSession);
      if (!target?.query) return {agents:[]};
      return {agents: await target.query.supportedAgents()};
    }
    case "turn/start": {
      const session=getSession(params);
      if (session.reloadingMcp) throw new Error("正在重载 MCP，请稍后重试");
      if (session.busy) throw new Error("A Claude Code turn is already running; interrupt it before sending another prompt");
      const content=params.content;
      if (typeof content === "string") string(content,"prompt",maximumFrame);
      else if (!Array.isArray(content) || !content.length || content.some(block=>!block || !["text","image","document"].includes(block.type))) throw new Error("Invalid Claude Code prompt content");
      const messageId = typeof params.clientMessageId === "string" && /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i.test(params.clientMessageId)
        ? params.clientMessageId : randomUUID();
      session.busy=true;
      session.interruptedTurn=false;
      session.turnFinished=new Promise(resolve => { session.finishTurn=resolve; });
      try {
        const message = {type:"user",session_id:session.id,uuid:messageId,parent_tool_use_id:null,origin:{kind:"human"},message:{role:"user",content}};
        if (session.remoteTransport) await session.remoteTransport.sendMessage(message);
        else await Promise.race([
          session.input.push(message),
          new Promise((_, reject) => setTimeout(() => reject(new Error("Claude Code did not consume the message in time")), 10_000)),
        ]);
      } catch (error) {
        session.busy = false;
        session.finishTurn?.();
        throw error;
      }
      session.lastActivity=Date.now();
      // 写入新消息后 transcript 指纹变化，历史快照按指纹自动作废。
      return {messageId};
    }
    case "turn/steer": {
      const session=getSession(params);
      const content=params.content;
      if (typeof content === "string") string(content,"prompt",maximumFrame);
      else if (!Array.isArray(content) || !content.length || content.some(block=>!block || !["text","image","document"].includes(block.type))) throw new Error("Invalid Claude Code steer content");
      const messageId = typeof params.clientMessageId === "string" && /^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$/i.test(params.clientMessageId)
        ? params.clientMessageId : randomUUID();
      const wasBusy = Boolean(session.busy);
      if (!wasBusy) {
        session.busy = true;
        session.interruptedTurn = false;
        session.turnFinished = new Promise(resolve => { session.finishTurn = resolve; });
      }
      try {
        const message = {type:"user",session_id:session.id,uuid:messageId,parent_tool_use_id:null,origin:{kind:"human"},message:{role:"user",content}};
        if (session.remoteTransport) await session.remoteTransport.sendMessage(message);
        else await Promise.race([
          session.input.push(message),
          new Promise((_, reject) => setTimeout(() => reject(new Error("Claude Code did not consume the message in time")), 10_000)),
        ]);
      } catch (error) {
        if (!wasBusy) {
          session.busy = false;
          session.finishTurn?.();
        }
        throw error;
      }
      session.lastActivity = Date.now();
      if (!wasBusy) {
        // steer 回退为新回合时向客户端补发 turn-started，避免 App 端 running 状态机失步。
        event("claude/turnStarted", {sessionId: session.id, messageId, clientMessageId: messageId});
      }
      return {messageId, mode: wasBusy ? "native" : "started"};
    }
    case "turn/interrupt": {
      return interruptClaudeTurn(getSession(params), {
        closeSession,
        onClosed: session => event("claude/sessionClosed", {sessionId: session.id, reason: "已中断 Claude Code；下次发送时将恢复此会话", interrupted: true}),
      });
    }
    case "session/setModel": {
      const model = params.model === undefined || params.model === null ? undefined : string(params.model,"model",256);
      const sess = getSession(params);
      if (sess.query) await sess.query.setModel(model);
      return {};
    }
    case "session/setEffort": {
      const effort = params.effort === undefined || params.effort === null ? null : string(params.effort,"effort",48).trim();
      const nativeEfforts = new Set(["low", "medium", "high", "xhigh", "max"]);
      if (effort !== null && !/^[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$/.test(effort)) throw new Error("Invalid Claude Code effort level");
      const sess = getSession(params);
      if (effort !== null && !sess.customProvider && !nativeEfforts.has(effort)) {
        throw new Error(`官方 Claude Code 暂不支持推理强度：${effort}`);
      }
      if (sess.query) {
        if (effort === null || nativeEfforts.has(effort)) {
          await sess.query.applyFlagSettings({effortLevel: effort});
        } else {
          // 非内置自定义强度由网关 URL 注入，需客户端重建空闲会话或在下一轮生效
          return {reopenRequired: true};
        }
      }
      return {};
    }
    case "session/setThinkingDisplay": {
      const raw = params.display;
      const display = raw === "auto"
        ? "summarized"
        : ((raw === undefined || raw === null || raw === "") ? null : string(raw,"thinking display",32));
      if (display !== null && !["summarized","omitted","highlights"].includes(display)) throw new Error("Invalid thinking display mode");
      const sess = getSession(params);
      if (sess.query) {
        try {
          await sess.query.setMaxThinkingTokens(null,display);
        } catch (err) {
          if (display === "highlights") {
            await sess.query.setMaxThinkingTokens(null,"summarized");
          } else {
            throw err;
          }
        }
      }
      return {};
    }
    case "session/setFastMode": {
      if (params.enabled !== null && typeof params.enabled !== "boolean") throw new Error("Invalid fast mode setting");
      const sess = getSession(params);
      if (sess.query) await sess.query.applyFlagSettings({fastMode:params.enabled});
      return {};
    }
    case "session/setWebSearch": {
      const sess = getSession(params);
      if (!sess.query) throw new Error("会话尚未就绪，无法切换网页搜索");
      if (sess.isRemote) throw new Error("远端 Claude 会话不支持在线切换网页搜索，请新建会话后设置");
      const mode = webSearchMode(params.mode);
      await applyWebSearchMode(sess, mode);
      return {webSearch: mode};
    }
    case "model/list": {
      const target = claudeControlSession(params, sessions, getSession);
      if (target?.query) {
        const models = await target.query.supportedModels();
        cachedProbeModels = models;
        return {models};
      }
      if (Array.isArray(cachedProbeModels) && cachedProbeModels.length && params.refresh !== true) {
        return {models: cachedProbeModels};
      }
      // 无活跃会话时使用轻量级预热查询拉取当前账号/API Key 真实可用模型列表，随后立即关闭临时进程
      const cwd = await directory(params.cwd || "/home/agent/workspace").catch(() => "/home/agent");
      const userEnv = await loadEffectiveUserEnv(cwd, process.env.PATH || "").catch(() => ({}));
      const env = {...process.env, ...userEnv, DISABLE_AUTOUPDATER: "1"};
      if (params.apiKey) env.ANTHROPIC_API_KEY = string(params.apiKey, "API key");
      if (params.oauthToken) env.CLAUDE_CODE_OAUTH_TOKEN = string(params.oauthToken, "OAuth token");
      if (params.baseUrl) env.ANTHROPIC_BASE_URL = string(params.baseUrl, "provider URL").replace(/\/$/, "");
      const probeCtrl = new AbortController();
      const probeInput = inputQueue();
      let warm = null, q = null;
      try {
        warm = await sdk.startup({
          options: {
            cwd, env, pathToClaudeCodeExecutable: executable, abortController: probeCtrl,
            spawnClaudeCodeProcess,
            permissionMode: "plan", settingSources: ["user"], sandbox: {enabled: false},
          },
          initializeTimeoutMs: 45_000,
        });
        q = warm.query(probeInput);
        await q.initializationResult();
        const models = await q.supportedModels();
        cachedProbeModels = models;
        cachedProbeAgents = await q.supportedAgents().catch(() => cachedProbeAgents);
        return {models};
      } finally {
        probeInput.close();
        try { q?.close(); } catch {}
        try { warm?.close(); } catch {}
        probeCtrl.abort();
      }
    }
    case "command/list": {
      const session = sessions.get(uuid(params.sessionId));
      if (session?.query) {
        const rawCommands = await session.query.supportedCommands();
        const termOnly = session.terminalSlashCommands;
        const commands = Array.isArray(rawCommands)
          ? rawCommands.filter(c => {
              const cname = String(c?.name || "").replace(/^\//, "").trim().toLowerCase();
              if (termOnly && termOnly.size > 0 && termOnly.has(cname)) return false;
              return !(c?.terminal_only || c?.terminalOnly || c?.source === "terminal_slash_commands");
            })
          : [];
        return {commands};
      }
      // 未连接会话：轻量启动探测 supportedCommands，失败回退扫描 commands/skills 目录。
      const cwd = params.cwd ? await directory(params.cwd).catch(() => null) : null;
      if (cwd) {
        try {
          const probe = await probeClaudeCommands(cwd);
          if (probe.length) return {commands: probe};
        } catch {}
      }
      const scanned = cwd ? await scanClaudeCommandFolders(cwd) : [];
      return {commands: scanned};
    }
    case "env/syncSecrets":
      return syncEnvironmentSecretsOnly(params?.secrets);
    default: throw new Error("Unsupported Claude Code bridge method: " + method);
  }
}
async function handle(packet) {
  object(packet,"RPC packet");
  if (typeof packet.id !== "string" && !Number.isSafeInteger(packet.id)) throw new Error("Invalid RPC identity");
  if (!Object.hasOwn(packet,"method")) {
    try { answer(packet); } catch {}
    return;
  }
  if (operations.has(packet.id)) throw new Error("Duplicate Claude Code request identity");
  if (operations.size>=64) throw new Error("Too many pending Claude Code operations");
  operations.add(packet.id);
  try { output({id:packet.id,result:await dispatch(string(packet.method,"method",200),object(packet.params ?? {},"RPC parameters"))}); }
  catch(error) {output({id:packet.id,error:{code:-32000,message:error.message}});}
  finally {operations.delete(packet.id);}
}
function shutdown() {
  if (closing) return;
  closing=true;
  disposeAllPrewarmedSpares();
  remoteControlDaemons.stopAll();
  for (const session of [...sessions.values()]) closeSession(session);
  process.stdin.pause();
  process.stdin.unref?.();
}
let buffered=Buffer.alloc(0);
process.stdin.on("data",chunk=>{
  try {
    buffered=Buffer.concat([buffered,chunk]);
    let end;
    while ((end=buffered.indexOf(10))>=0) {
      if (end>maximumFrame) throw new Error("Claude Code transport input limit exceeded");
      const line=buffered.subarray(0,end);buffered=buffered.subarray(end+1);
      const packet=JSON.parse(new TextDecoder("utf-8",{fatal:true}).decode(line));
      if (packet.method === "galiais/clientState" && packet.id === undefined) {
        if (packet.params?.attached === false || packet.params?.screenOff === true) {
          disposeAllPrewarmedSpares();
        }
        continue;
      }
      if (packet.id === undefined) continue;
      handle(packet).catch(()=>{process.exitCode=1;shutdown();});
    }
    if (buffered.length>maximumFrame) throw new Error("Claude Code transport input limit exceeded");
  } catch {process.exitCode=1;shutdown();}
});
process.stdin.once("end",shutdown);
process.stdin.once("error",shutdown);
process.stdout.once("error",shutdown);
for (const signal of ["SIGTERM","SIGINT"]) process.once(signal,shutdown);
