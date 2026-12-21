import {spawn} from "node:child_process";
import {randomUUID} from "node:crypto";
import fs from "node:fs/promises";
import path from "node:path";
import {AcpStreamStallError, isDuplicateErrorAgentText, isSoftAgentErrorReply, isSyntheticInterruptMessageText} from "./acp-driver.mjs";
import {createProcessStallGuard, LivenessVerdict} from "./liveness-oracle.mjs";
import {unifiedGatewayModelSpecs, piModelEntry} from "./unified-gateway-models.mjs";

const DEFAULT_RPC_TIMEOUT_MS = 30_000;
const SETTLE_FALLBACK_AFTER_END_MS = 1500;
const KILL_GRACE_MS = 2500;

export const PI_THINKING_LEVELS = ["off", "minimal", "low", "medium", "high", "xhigh", "max"];

function normalizePiToolKind(name) {
  const n = String(name || "").trim().toLowerCase();
  if (n === "bash" || n === "shell" || n === "exec" || n === "run") return "execute";
  if (n === "edit" || n === "write" || n === "patch" || n === "multiedit") return "edit";
  if (n === "read" || n === "view" || n === "cat") return "read";
  if (n === "grep" || n === "find" || n === "ls" || n === "glob" || n === "search") return "search";
  return "other";
}

function extractPiToolContentText(payload) {
  if (payload == null) return "";
  if (typeof payload === "string") return payload;
  if (Array.isArray(payload.content)) {
    const parts = [];
    for (const b of payload.content) {
      if (!b || typeof b !== "object") continue;
      if (b.type === "text" && typeof b.text === "string") parts.push(b.text);
      else if (b.type === "image") parts.push("[图片输出]");
    }
    if (parts.length) return parts.join("\n");
  }
  if (typeof payload.text === "string") return payload.text;
  try {
    return JSON.stringify(payload);
  } catch {
    return String(payload);
  }
}

function normalizePiUsage(rawUsage) {
  if (!rawUsage || typeof rawUsage !== "object") return null;
  const input = Number(rawUsage.input ?? rawUsage.inputTokens ?? 0) || 0;
  const output = Number(rawUsage.output ?? rawUsage.outputTokens ?? 0) || 0;
  const cacheRead = Number(rawUsage.cacheRead ?? rawUsage.cachedReadTokens ?? 0) || 0;
  const cacheWrite = Number(rawUsage.cacheWrite ?? rawUsage.cachedWriteTokens ?? 0) || 0;
  const total = Number(rawUsage.totalTokens ?? rawUsage.total ?? (input + output + cacheRead + cacheWrite)) || 0;
  if (input === 0 && output === 0 && cacheRead === 0 && cacheWrite === 0 && total === 0) return null;
  return {
    input_tokens: input,
    output_tokens: output,
    cache_read_tokens: cacheRead,
    cache_write_tokens: cacheWrite,
    total_tokens: total,
  };
}

function addPiUsage(base, delta) {
  if (!delta) return base || null;
  if (!base) return {...delta};
  return {
    input_tokens: (base.input_tokens || 0) + (delta.input_tokens || 0),
    output_tokens: (base.output_tokens || 0) + (delta.output_tokens || 0),
    cache_read_tokens: (base.cache_read_tokens || 0) + (delta.cache_read_tokens || 0),
    cache_write_tokens: (base.cache_write_tokens || 0) + (delta.cache_write_tokens || 0),
    total_tokens: (base.total_tokens || 0) + (delta.total_tokens || 0),
  };
}

function buildPiConfigOptions({thinkingLevel, availableThinkingLevels, steeringMode, followUpMode, autoCompactionEnabled, autoRetryEnabled}) {
  const levels = Array.isArray(availableThinkingLevels) && availableThinkingLevels.length
    ? availableThinkingLevels
    : ["off", "low", "medium", "high"];
  const levelLabels = {
    off: "关闭",
    minimal: "极低",
    low: "低",
    medium: "中",
    high: "高",
    xhigh: "超高",
    max: "最大",
  };
  return [
    {
      id: "thought_level",
      name: "思考强度",
      category: "thought_level",
      type: "select",
      currentValue: thinkingLevel || "medium",
      options: levels.map(v => ({value: String(v), name: levelLabels[v] || String(v)})),
    },
    {
      id: "steering_mode",
      name: "引导投递模式",
      category: "behavior",
      type: "select",
      currentValue: steeringMode || "one-at-a-time",
      options: [
        {value: "one-at-a-time", name: "逐条投递"},
        {value: "all", name: "合并投递"},
      ],
    },
    {
      id: "follow_up_mode",
      name: "排队投递模式",
      category: "behavior",
      type: "select",
      currentValue: followUpMode || "one-at-a-time",
      options: [
        {value: "one-at-a-time", name: "逐条执行"},
        {value: "all", name: "合并执行"},
      ],
    },
    {
      id: "auto_compaction",
      name: "自动上下文压缩",
      category: "behavior",
      type: "select",
      currentValue: autoCompactionEnabled === false ? "off" : "on",
      options: [
        {value: "on", name: "开启"},
        {value: "off", name: "关闭"},
      ],
    },
    {
      id: "auto_retry",
      name: "失败自动重试",
      category: "behavior",
      type: "select",
      currentValue: autoRetryEnabled === false ? "off" : "on",
      options: [
        {value: "on", name: "开启"},
        {value: "off", name: "关闭"},
      ],
    },
  ];
}

/**
 * 为自定义网关服务商生成隔离的 PI_CODING_AGENT_DIR 覆盖层：
 * - 复用用户基础目录的 settings/auth/extensions/skills/prompts/mcp/AGENTS.md（软链）
 * - 生成仅含 $GALIAIS_GATEWAY_TOKEN 占位引用的 models.json（绝不将密钥写入磁盘）
 */
export async function preparePiGatewayAgentDir({baseAgentDir, overlayDir, providerInfo, gatewayConfig, sessionId, modelId, agentId = "pi"}) {
  await fs.mkdir(overlayDir, {recursive: true, mode: 0o700});
  const sharedNames = [
    "settings.json",
    "auth.json",
    "keybindings.json",
    "mcp.json",
    "AGENTS.md",
    "AGENTS.override.md",
    "CLAUDE.md",
    "SYSTEM.md",
    "APPEND_SYSTEM.md",
    "extensions",
    "skills",
    "prompts",
    "themes",
  ];
  for (const name of sharedNames) {
    const src = path.join(baseAgentDir, name);
    const dst = path.join(overlayDir, name);
    const exists = await fs.stat(src).then(() => true, () => false);
    if (!exists) continue;
    await fs.rm(dst, {force: true, recursive: true}).catch(() => {});
    await fs.symlink(src, dst).catch(() => {});
  }
  const wire = String(providerInfo?.wireProtocol || providerInfo?.protocol || "").toLowerCase();
  const sidSeg = sessionId ? `/sid/${encodeURIComponent(String(sessionId).slice(0, 80))}` : "";
  let api = "openai-completions";
  let route = "openai-chat";
  let authHeader = true;
  if (wire.includes("anthropic")) {
    api = "anthropic-messages";
    route = "anthropic";
    authHeader = false;
  } else if (wire.includes("gemini") || wire.includes("google")) {
    api = "google-generative-ai";
    route = "gemini";
    authHeader = false;
  } else if (wire.includes("responses")) {
    api = "openai-responses";
    route = "openai-responses";
    authHeader = true;
  }
  const baseUrl = `http://127.0.0.1:${gatewayConfig.port}/${route}/${encodeURIComponent(providerInfo.id)}${sidSeg}/profile/${encodeURIComponent(agentId)}`;
  const rawModels = Array.isArray(providerInfo?.models) && providerInfo.models.length
    ? providerInfo.models
    : (modelId ? [modelId] : (providerInfo?.model ? [providerInfo.model] : ["default"]));
  const uniqueIds = [...new Set(rawModels.map(m => String(typeof m === "string" ? m : (m?.id || "")).trim()).filter(Boolean))];
  if (modelId && !uniqueIds.includes(modelId)) uniqueIds.unshift(modelId);
  let capabilityById = new Map();
  try {
    const specs = unifiedGatewayModelSpecs({...providerInfo, models: uniqueIds});
    capabilityById = new Map(specs.map(spec => [spec.id, piModelEntry(spec)]));
  } catch {}
  const modelsJson = {
    providers: {
      galiais: {
        name: providerInfo?.name || "PurrCat Gateway",
        baseUrl,
        apiKey: "$GALIAIS_GATEWAY_TOKEN",
        api,
        authHeader,
        compat: {sendSessionAffinityHeaders: true},
        models: uniqueIds.map(id => {
          const cap = capabilityById.get(id);
          return {
            id,
            name: cap?.name || id,
            reasoning: cap?.reasoning ?? true,
            input: cap?.input?.length ? cap.input : ["text", "image"],
            contextWindow: cap?.contextWindow || 200000,
            maxTokens: cap?.maxTokens || 16384,
            ...(cap?.thinkingLevelMap ? {thinkingLevelMap: cap.thinkingLevelMap} : {}),
            cost: {input: 0, output: 0, cacheRead: 0, cacheWrite: 0},
          };
        }),
      },
    },
  };
  await fs.writeFile(path.join(overlayDir, "models.json"), JSON.stringify(modelsJson, null, 2) + "\n", {mode: 0o600});
  return {overlayDir, providerKey: "galiais", defaultModelId: uniqueIds[0] || modelId || "default"};
}

/**
 * Pi Coding Agent 原生 RPC 驱动（`pi --mode rpc`）：
 * - 严格按 LF (`0x0a`) 分帧（严禁使用 Node readline，避免 JSON 字符串内 U+2028/U+2029 破坏帧边界）
 * - 原生双向支持流式思考/回复/工具调用/Diff、`steer`（运行中引导）、`follow_up`（排队）、`compact`、模型/思考强度热切换与扩展交互 UI。
 */
export class PiRpcDriver {
  constructor({
    agentId,
    manifest,
    env,
    cwd,
    sessionId,
    sessionDir = null,
    providerInfo = null,
    gatewayConfig = null,
    onEvent,
    onPermissionRequest,
    onUserInputRequest,
    onExit,
  }) {
    this.agentId = agentId;
    this.manifest = manifest;
    this.env = env;
    this.cwd = cwd;
    this.sessionId = sessionId;
    this.sessionDir = sessionDir;
    this.providerInfo = providerInfo;
    this.gatewayConfig = gatewayConfig;
    this.onEvent = onEvent;
    this.onPermissionRequest = onPermissionRequest;
    this.onUserInputRequest = onUserInputRequest;
    this.onExit = onExit;

    this.child = null;
    this.closed = false;
    this.starting = null;
    this.lastActivity = Date.now();
    this.pending = new Map(); // reqId -> {resolve, reject, timer, command}
    this.activePrompt = null; // {resolve, reject, text, aborted, endTimer, usage, toolMeta: Map}
    this.stdoutRemainder = Buffer.alloc(0);
    this.stderrTail = "";
    this.availableModels = [];
    this.availableCommands = [];
    this.availableThinkingLevels = ["off", "minimal", "low", "medium", "high"];
    this.stateSnapshot = null;
    this.sessionFile = null;
    this.piSessionId = null;
    this.gatewayOverlayDir = null;
    this.gatewayProviderKey = null;
    this.agentCapabilities = {loadSession: true, steer: true, compact: true};
    this.activeClientRequests = 0;
    this._reqSeq = 0;
    this._toolSeq = 0;
    this._exitNotified = false;
  }

  async start() {
    if (this.child && !this.closed) return this.stateSnapshot;
    if (this.starting) return this.starting;
    this.starting = this._doStart();
    try {
      return await this.starting;
    } finally {
      this.starting = null;
    }
  }

  async _doStart() {
    if (this.closed) throw new Error("Pi RPC 驱动已关闭");
    const cmd = this.manifest?.launch?.command || "pi";
    const baseArgs = Array.isArray(this.manifest?.launch?.args) && this.manifest.launch.args.length
      ? [...this.manifest.launch.args]
      : ["--mode", "rpc"];
    if (!baseArgs.includes("--mode")) baseArgs.push("--mode", "rpc");
    if (this.sessionDir && !baseArgs.includes("--session-dir")) {
      await fs.mkdir(this.sessionDir, {recursive: true, mode: 0o700});
      baseArgs.push("--session-dir", this.sessionDir);
    }

    const spawnEnv = {...this.env};
    if (this.providerInfo?.id && this.gatewayConfig?.port > 0 && this.gatewayConfig?.token) {
      const baseAgentDir = spawnEnv.PI_CODING_AGENT_DIR || path.join(spawnEnv.HOME || process.env.HOME || "/home/agent", ".pi", "agent");
      const safeSid = String(this.sessionId || randomUUID()).replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 64);
      const overlayDir = path.join(baseAgentDir, ".galiais-sessions", safeSid);
      const prepared = await preparePiGatewayAgentDir({
        agentId: this.agentId,
        baseAgentDir,
        overlayDir,
        providerInfo: this.providerInfo,
        gatewayConfig: this.gatewayConfig,
        sessionId: this.sessionId,
        modelId: this.providerInfo.model || null,
      });
      this.gatewayOverlayDir = prepared.overlayDir;
      this.gatewayProviderKey = prepared.providerKey;
      spawnEnv.PI_CODING_AGENT_DIR = prepared.overlayDir;
      spawnEnv.GALIAIS_GATEWAY_TOKEN = this.gatewayConfig.token;
      if (!baseArgs.includes("--provider")) baseArgs.push("--provider", prepared.providerKey);
      if (prepared.defaultModelId && !baseArgs.includes("--model")) baseArgs.push("--model", prepared.defaultModelId);
    }

    const child = spawn(cmd, baseArgs, {
      cwd: this.cwd,
      env: spawnEnv,
      detached: process.platform === "linux",
      stdio: ["pipe", "pipe", "pipe"],
    });
    this.child = child;
    this._exitNotified = false;
    this.stdoutRemainder = Buffer.alloc(0);

    child.stdout.on("data", chunk => {
      if (this.closed || this.child !== child) return;
      this._handleStdoutChunk(chunk);
    });
    child.stderr.on("data", chunk => {
      if (this.child !== child) return;
      this.stderrTail = (this.stderrTail + chunk.toString("utf8")).slice(-4000);
    });
    child.on("error", err => {
      if (this.child !== child) return;
      this._failAll(new Error(`无法启动 Pi CLI · ${cmd}：${err.message}`));
    });
    child.on("close", (code, signal) => {
      if (this.child !== child) return;
      const reason = this.stderrTail.trim()
        ? `Pi RPC 进程已退出 · ${signal || `退出码 ${code}`}：${this.stderrTail.trim().slice(-400)}`
        : `Pi RPC 进程已退出 · ${signal || `退出码 ${code}`}`;
      this.child = null;
      this._failAll(new Error(reason));
      this._notifyExit();
    });

    // 握手并拉取当前会话状态、可用模型与思考级别
    const state = await this.request({type: "get_state"}, 20_000);
    this.stateSnapshot = state || {};
    this.sessionFile = state?.sessionFile || this.sessionFile;
    this.piSessionId = state?.sessionId || this.piSessionId;

    const [modelsRes, levelsRes, cmdsRes] = await Promise.all([
      this.request({type: "get_available_models"}, 15_000).catch(() => null),
      this.request({type: "get_available_thinking_levels"}, 10_000).catch(() => null),
      this.request({type: "get_commands"}, 10_000).catch(() => null),
    ]);
    if (Array.isArray(modelsRes?.models)) {
      this.availableModels = modelsRes.models.map(m => ({
        modelId: m.provider && m.id ? `${m.provider}/${m.id}` : String(m.id || ""),
        rawId: String(m.id || ""),
        provider: String(m.provider || ""),
        name: m.name || m.id || "",
        description: m.provider ? `${m.provider}${m.contextWindow ? ` · ${Math.round(m.contextWindow / 1000)}k` : ""}` : "",
        reasoning: Boolean(m.reasoning),
        contextWindow: Number(m.contextWindow || 0) || null,
      })).filter(m => m.modelId);
    }
    if (Array.isArray(levelsRes?.levels) && levelsRes.levels.length) {
      this.availableThinkingLevels = levelsRes.levels.map(String);
    }
    if (Array.isArray(cmdsRes?.commands)) {
      this.availableCommands = cmdsRes.commands.map(c => ({
        name: String(c.name || "").replace(/^\//, ""),
        description: String(c.description || c.source || ""),
      })).filter(c => c.name);
    }
    return this.stateSnapshot;
  }

  /** 严格按 LF (0x0a) 分帧，保护 JSON 内合法的 U+2028 / U+2029 字符。 */
  _handleStdoutChunk(chunk) {
    this.lastActivity = Date.now();
    const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk, "utf8");
    let combined = this.stdoutRemainder.length ? Buffer.concat([this.stdoutRemainder, buf]) : buf;
    let start = 0;
    while (true) {
      const nl = combined.indexOf(0x0a, start);
      if (nl < 0) break;
      let end = nl;
      if (end > start && combined[end - 1] === 0x0d) end -= 1;
      if (end > start) {
        const line = combined.subarray(start, end).toString("utf8");
        this._handleLine(line);
      }
      start = nl + 1;
    }
    this.stdoutRemainder = start < combined.length ? Buffer.from(combined.subarray(start)) : Buffer.alloc(0);
  }

  _handleLine(line) {
    if (this.closed) return;
    let msg;
    try {
      msg = JSON.parse(line);
    } catch {
      return;
    }
    if (!msg || typeof msg !== "object") return;
    this.activePrompt?.stallGuard?.touch();
    if (msg.type === "response") {
      const reqId = msg.id;
      const pending = reqId != null ? this.pending.get(reqId) : null;
      if (pending) {
        this.pending.delete(reqId);
        clearTimeout(pending.timer);
        if (msg.success) pending.resolve(msg.data ?? {});
        else pending.reject(new Error(msg.error || `Pi RPC 命令失败 · ${msg.command || pending.command}`));
      }
      return;
    }
    if (msg.type === "extension_ui_request") {
      void this._handleExtensionUiRequest(msg);
      return;
    }
    this._handleAgentEvent(msg);
  }

  _handleAgentEvent(evt) {
    const type = evt.type;
    const active = this.activePrompt;

    if (type === "message_update") {
      const ame = evt.assistantMessageEvent;
      if (evt.message?.usage) {
        const norm = normalizePiUsage(evt.message.usage);
        if (norm && active) active.usage = norm;
      }
      if (!ame || typeof ame !== "object") return;
      if (ame.type === "text_delta" && typeof ame.delta === "string" && ame.delta) {
        if (active) active.text += ame.delta;
        this.onEvent?.({
          kind: "acp-update",
          update: {sessionUpdate: "agent_message_chunk", content: {type: "text", text: ame.delta}},
        });
      } else if (ame.type === "thinking_delta" && typeof ame.delta === "string" && ame.delta) {
        this.onEvent?.({
          kind: "acp-update",
          update: {sessionUpdate: "agent_thought_chunk", content: {type: "text", text: ame.delta}},
        });
      } else if (ame.type === "done" && ame.message?.usage) {
        const norm = normalizePiUsage(ame.message.usage);
        if (norm && active) active.usage = norm;
      } else if (ame.type === "error") {
        if (active) {
          active.activeTools.clear();
          active.syntheticToolIds.length = 0;
        }
        const reason = String(ame.reason || ame.error?.stopReason || "").toLowerCase();
        if (reason === "aborted" || reason === "cancelled" || reason === "canceled") {
          if (active) active.aborted = true;
        } else if (ame.error?.errorMessage || ame.errorMessage) {
          if (active) active.lastError = String(ame.error?.errorMessage || ame.errorMessage);
        }
      }
      return;
    }

    if (type === "message_end") {
      if (evt.message?.role === "assistant") {
        this.onEvent?.({kind: "acp-update", update: {sessionUpdate: "agent_thought_complete"}});
        this.onEvent?.({kind: "acp-update", update: {sessionUpdate: "agent_message_complete"}});
        if (active) {
          const sr = String(evt.message.stopReason || "").toLowerCase();
          if (sr === "aborted" || sr === "cancelled" || sr === "canceled") {
            active.aborted = true;
          } else if (sr === "error" && evt.message.errorMessage && !active.lastError) {
            active.lastError = String(evt.message.errorMessage);
          }
        }
      }
      return;
    }

    if (type === "tool_execution_start") {
      const hasExplicitId = Boolean(evt.toolCallId);
      const toolCallId = hasExplicitId ? String(evt.toolCallId) : `pi-tool-${Date.now()}-${++this._toolSeq}`;
      const toolName = String(evt.toolName || "tool");
      const args = evt.args && typeof evt.args === "object" ? evt.args : {};
      const kind = normalizePiToolKind(toolName);
      const command = kind === "execute" ? String(args.command || args.cmd || "") : undefined;
      const targetPath = typeof args.path === "string" ? args.path : (typeof args.file_path === "string" ? args.file_path : null);
      if (active) {
        active.toolMeta.set(toolCallId, {toolName, kind, targetPath, command});
        active.activeTools.add(toolCallId);
        if (!hasExplicitId) active.syntheticToolIds.push(toolCallId);
      }
      this.onEvent?.({
        kind: "acp-update",
        update: {
          sessionUpdate: "tool_call",
          toolCallId,
          title: command ? `$ ${command.slice(0, 80)}` : (targetPath ? `${toolName} ${targetPath}` : toolName),
          kind,
          status: "in_progress",
          rawInput: args,
        },
      });
      return;
    }

    if (type === "tool_execution_update") {
      const toolCallId = String(evt.toolCallId || "");
      const partialText = extractPiToolContentText(evt.partialResult);
      if (toolCallId && partialText) {
        this.onEvent?.({
          kind: "acp-update",
          update: {
            sessionUpdate: "tool_call_update",
            toolCallId,
            status: "in_progress",
            rawOutput: partialText,
          },
        });
      }
      return;
    }

    if (type === "tool_execution_end") {
      let toolCallId = String(evt.toolCallId || "");
      if (active) {
        if (toolCallId) {
          active.activeTools.delete(toolCallId);
        } else {
          const synth = active.syntheticToolIds.shift();
          if (synth) {
            toolCallId = synth;
            active.activeTools.delete(synth);
          } else {
            active.activeTools.clear();
          }
        }
      }
      const meta = active?.toolMeta?.get(toolCallId);
      const outText = extractPiToolContentText(evt.result);
      const diffText = typeof evt.result?.details?.diff === "string" ? evt.result.details.diff : null;
      const content = diffText && meta?.targetPath
        ? [{type: "diff", path: meta.targetPath, kind: "update", diff: diffText}]
        : undefined;
      this.onEvent?.({
        kind: "acp-update",
        update: {
          sessionUpdate: "tool_call_update",
          toolCallId,
          title: meta?.command ? `$ ${meta.command.slice(0, 80)}` : (meta?.toolName || evt.toolName || "tool"),
          kind: meta?.kind || normalizePiToolKind(evt.toolName),
          status: evt.isError ? "failed" : "completed",
          rawOutput: outText,
          ...(content ? {content} : {}),
          ...(typeof evt.durationMs === "number" ? {durationMs: evt.durationMs} : {}),
        },
      });
      return;
    }

    if (type === "turn_end") {
      const norm = normalizePiUsage(evt.message?.usage);
      if (norm && active) active.usage = addPiUsage(active.usage, norm);
      const used = norm ? (norm.input_tokens + norm.output_tokens + norm.cache_read_tokens + norm.cache_write_tokens) : 0;
      const win = Number(this.stateSnapshot?.model?.contextWindow || 0) || 200000;
      if (used > 0) {
        this.onEvent?.({
          kind: "acp-update",
          update: {sessionUpdate: "usage_update", used, size: win},
        });
      }
      return;
    }

    if (type === "compaction_start") {
      this.onEvent?.({
        kind: "acp-update",
        update: {sessionUpdate: "focus_update", focus: "Pi 正在压缩会话上下文…"},
      });
      return;
    }

    if (type === "compaction_end") {
      const msgText = evt.aborted ? "上下文压缩已取消" : (evt.errorMessage ? `上下文压缩失败：${evt.errorMessage}` : "Pi 已完成上下文压缩");
      this.onEvent?.({kind: "notice", text: msgText, error: Boolean(evt.errorMessage)});
      if (!evt.aborted && !evt.errorMessage) {
        this.request({type: "get_session_stats"}, 5_000).then(stats => {
          if (stats?.contextUsage && typeof stats.contextUsage.tokens === "number") {
            const win = stats.contextUsage.contextWindow || Number(this.stateSnapshot?.model?.contextWindow || 0) || 200000;
            this.onEvent?.({
              kind: "acp-update",
              update: {sessionUpdate: "usage_update", used: stats.contextUsage.tokens, size: win},
            });
          }
        }).catch(() => {});
      }
      return;
    }

    if (type === "auto_retry_start") {
      const attempt = evt.attempt || 1;
      const maxAttempts = evt.maxAttempts || 3;
      this.onEvent?.({
        kind: "acp-update",
        update: {sessionUpdate: "focus_update", focus: `网络波动，Pi 正在自动重试 · 第 ${attempt}/${maxAttempts} 次`},
      });
      return;
    }

    if (type === "auto_retry_end") {
      if (evt.success === false && evt.finalError) {
        this.onEvent?.({kind: "notice", text: `Pi 自动重试失败：${evt.finalError}`, error: true});
      }
      return;
    }

    if (type === "summarization_retry_start") {
      const attempt = evt.attempt || 1;
      const maxAttempts = evt.maxAttempts || 3;
      this.onEvent?.({
        kind: "acp-update",
        update: {sessionUpdate: "focus_update", focus: `上下文摘要重试 · 第 ${attempt}/${maxAttempts} 次`},
      });
      return;
    }

    if (type === "extension_error") {
      const extErr = evt.error || evt.message || "扩展执行出错";
      this.onEvent?.({kind: "notice", text: `Pi 扩展错误${evt.extensionPath ? ` (${path.basename(String(evt.extensionPath))})` : ""}：${extErr}`, error: true});
      return;
    }

    if (type === "thinking_level_changed") {
      const nextLevel = evt.level ?? evt.thinkingLevel;
      if (this.stateSnapshot && nextLevel !== undefined) this.stateSnapshot.thinkingLevel = String(nextLevel);
      this.onEvent?.({
        kind: "acp-update",
        update: {sessionUpdate: "config_option_update", configOptions: this.getConfigOptions()},
      });
      return;
    }

    if (type === "session_info_changed") {
      if (evt.sessionFile) this.sessionFile = evt.sessionFile;
      if (evt.sessionId) this.piSessionId = evt.sessionId;
      if (typeof evt.name === "string" && evt.name.trim()) {
        this.onEvent?.({
          kind: "acp-update",
          update: {sessionUpdate: "session_title_update", title: evt.name.trim(), explicit: true},
        });
      }
      return;
    }

    if (type === "queue_update") {
      this.onEvent?.({
        kind: "pi-queue-update",
        steering: Array.isArray(evt.steering) ? evt.steering : [],
        followUp: Array.isArray(evt.followUp) ? evt.followUp : [],
      });
      return;
    }

    if (type === "agent_end") {
      if (active) {
        active.activeTools.clear();
        active.syntheticToolIds.length = 0;
        if (evt.willRetry) return;
        if (!active.usage && Array.isArray(evt.messages)) {
          for (const m of evt.messages) {
            if (m?.role === "assistant" && m?.usage) {
              const norm = normalizePiUsage(m.usage);
              if (norm) active.usage = addPiUsage(active.usage, norm);
            }
          }
        }
        if (!active.endTimer) {
          active.endTimer = setTimeout(() => {
            this._finishActivePrompt({aborted: active.aborted});
          }, SETTLE_FALLBACK_AFTER_END_MS);
          active.endTimer.unref?.();
        }
      }
      return;
    }

    if (type === "agent_settled") {
      this._finishActivePrompt({aborted: Boolean(evt.aborted)});
    }
  }

  _finishActivePrompt({aborted = false} = {}) {
    const active = this.activePrompt;
    if (!active) return;
    this.activePrompt = null;
    active.stallGuard?.stop();
    if (active.endTimer) {
      clearTimeout(active.endTimer);
      active.endTimer = null;
    }
    const isAborted = Boolean(aborted || active.aborted);
    if (
      !isAborted &&
      active.lastError &&
      (
        !active.text.trim() ||
        isSoftAgentErrorReply(active.text) ||
        isSyntheticInterruptMessageText(active.text) ||
        isDuplicateErrorAgentText(active.text, active.lastError)
      )
    ) {
      active.reject(new Error(active.lastError));
      return;
    }
    active.resolve({
      text: active.text,
      stopReason: isAborted ? "cancelled" : "end_turn",
      usage: active.usage,
      remoteSessionId: this.sessionFile || this.piSessionId || null,
    });
  }

  async _handleExtensionUiRequest(req) {
    const method = String(req.method || "");
    const id = req.id;
    if (method === "notify") {
      if (req.message) {
        this.onEvent?.({kind: "notice", text: String(req.message), error: req.notifyType === "error"});
      }
      return;
    }
    if (method === "setStatus" || method === "setWorkingMessage") {
      const focus = String(req.statusText || req.message || "").trim();
      if (focus) {
        this.onEvent?.({kind: "acp-update", update: {sessionUpdate: "focus_update", focus}});
      }
      return;
    }
    if (method === "setTitle") {
      // Extension UI `setTitle` only controls the transient terminal window title and must not overwrite the session title.
      return;
    }
    if (method === "setWidget") {
      const lines = Array.isArray(req.widgetLines) ? req.widgetLines.map(String).filter(Boolean) : [];
      if (lines.length) {
        this.onEvent?.({kind: "acp-update", update: {sessionUpdate: "focus_update", focus: lines[0].slice(0, 140)}});
      }
      return;
    }
    if (method === "set_editor_text") {
      if (typeof req.text === "string") {
        this.onEvent?.({kind: "pi-editor-text", text: req.text});
      }
      return;
    }
    try {
      if (method === "confirm") {
        if (typeof this.onPermissionRequest === "function") {
          this.activeClientRequests += 1;
          let decision;
          try {
            decision = await this.onPermissionRequest(this.agentId, {
              title: req.title || "Pi 确认请求",
              description: req.message || "",
              options: [
                {optionId: "allow", name: "确认", kind: "allow_once"},
                {optionId: "reject", name: "取消", kind: "reject_once"},
              ],
            });
          } finally {
            this.activeClientRequests = Math.max(0, this.activeClientRequests - 1);
            this.activePrompt?.stallGuard?.touch();
          }
          const confirmed = decision?.outcome?.outcome === "selected" && decision?.outcome?.optionId === "allow";
          this._writeJson({type: "extension_ui_response", id, confirmed});
        } else {
          this._writeJson({type: "extension_ui_response", id, cancelled: true});
        }
        return;
      }
      if (method === "select" || method === "input" || method === "editor") {
        if (typeof this.onUserInputRequest === "function") {
          const opts = Array.isArray(req.options) ? req.options.map(o => ({label: String(o), value: String(o)})) : [];
          this.activeClientRequests += 1;
          let decision;
          try {
            decision = await this.onUserInputRequest(this.agentId, {
              questions: [{
                id: "value",
                header: req.title || "Pi 扩展输入",
                question: method === "editor"
                  ? (req.placeholder || req.title || "请编辑内容")
                  : (req.placeholder || req.prefill || req.title || "请输入内容"),
                options: opts,
                allowOther: method !== "select",
                ...(req.prefill ? {prefill: String(req.prefill)} : {}),
              }],
            });
          } finally {
            this.activeClientRequests = Math.max(0, this.activeClientRequests - 1);
            this.activePrompt?.stallGuard?.touch();
          }
          if (decision?.cancelled) {
            this._writeJson({type: "extension_ui_response", id, cancelled: true});
          } else {
            const ans = decision?.answers?.value;
            const value = Array.isArray(ans) ? String(ans[0] ?? "") : String(ans ?? "");
            this._writeJson({type: "extension_ui_response", id, value});
          }
        } else {
          this._writeJson({type: "extension_ui_response", id, cancelled: true});
        }
        return;
      }
      this._writeJson({type: "extension_ui_response", id, cancelled: true});
    } catch {
      try { this._writeJson({type: "extension_ui_response", id, cancelled: true}); } catch {}
    }
  }

  _writeJson(obj) {
    if (!this.child?.stdin?.writable || this.closed) {
      throw new Error("Pi RPC 标准输入通道不可用");
    }
    this.child.stdin.write(JSON.stringify(obj) + "\n");
  }

  request(commandObj, timeoutMs = DEFAULT_RPC_TIMEOUT_MS) {
    if (this.closed || !this.child?.stdin?.writable) {
      return Promise.reject(new Error("Pi RPC 驱动未启动或已关闭"));
    }
    const id = `pi-${++this._reqSeq}`;
    const payload = {...commandObj, id};
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        if (this.pending.delete(id)) {
          reject(new Error(`Pi RPC 命令超时 · ${commandObj.type}`));
        }
      }, timeoutMs);
      timer.unref?.();
      this.pending.set(id, {resolve, reject, timer, command: commandObj.type});
      try {
        this._writeJson(payload);
      } catch (err) {
        clearTimeout(timer);
        this.pending.delete(id);
        reject(err);
      }
    });
  }

  getConfigOptions() {
    return buildPiConfigOptions({
      thinkingLevel: this.stateSnapshot?.thinkingLevel,
      availableThinkingLevels: this.availableThinkingLevels,
      steeringMode: this.stateSnapshot?.steeringMode,
      followUpMode: this.stateSnapshot?.followUpMode,
      autoCompactionEnabled: this.stateSnapshot?.autoCompactionEnabled,
      autoRetryEnabled: this.stateSnapshot?.autoRetryEnabled,
    });
  }

  currentModelId() {
    const m = this.stateSnapshot?.model;
    if (!m) return null;
    if (m.provider && m.id) return `${m.provider}/${m.id}`;
    return m.id || null;
  }

  async newSession() {
    await this.start();
    const res = await this.request({type: "new_session"}, 20_000).catch(() => null);
    const st = await this.request({type: "get_state"}, 15_000).catch(() => this.stateSnapshot);
    if (st) {
      this.stateSnapshot = st;
      this.sessionFile = st.sessionFile || this.sessionFile;
      this.piSessionId = st.sessionId || this.piSessionId;
    }
    return {
      sessionId: this.sessionFile || this.piSessionId || this.sessionId,
      cancelled: Boolean(res?.cancelled),
      models: {availableModels: this.availableModels, currentModelId: this.currentModelId()},
      configOptions: this.getConfigOptions(),
      commands: this.availableCommands,
    };
  }

  async switchSession(sessionPath) {
    await this.start();
    if (!sessionPath || sessionPath === this.sessionFile) return {ok: true};
    const res = await this.request({type: "switch_session", sessionPath}, 20_000);
    const st = await this.request({type: "get_state"}, 15_000).catch(() => null);
    if (st) {
      this.stateSnapshot = st;
      this.sessionFile = st.sessionFile || sessionPath;
      this.piSessionId = st.sessionId || this.piSessionId;
    }
    return {ok: !res?.cancelled, cancelled: Boolean(res?.cancelled)};
  }

  async prompt(
    _sessionId,
    text,
    {
      images = [],
      streamingBehavior = null,
      stallTimeoutMs = 300_000,
      toolStallTimeoutMs = 0,
      tickIntervalMs = 0,
      procRoot = "/proc",
      minNoSocketDeadMs,
    } = {},
  ) {
    await this.start();
    if (this.activePrompt) {
      throw new Error("Pi 正在执行任务，可用 steer 补充指令或用 follow_up 排队");
    }
    const piImages = (Array.isArray(images) ? images : [])
      .filter(img => img && (img.base64 || img.data))
      .map(img => ({
        type: "image",
        data: String(img.base64 || img.data),
        mimeType: String(img.mimeType || "image/png"),
      }));
    const effectiveStallMs = stallTimeoutMs === 0 ? 0 : (Number(stallTimeoutMs) > 0 ? Number(stallTimeoutMs) : 300_000);
    let promptState;
    const turnPromise = new Promise((resolve, reject) => {
      promptState = {
        resolve,
        reject,
        text: "",
        aborted: false,
        lastError: null,
        endTimer: null,
        usage: null,
        toolMeta: new Map(),
        activeTools: new Set(),
        syntheticToolIds: [],
        stallGuard: null,
      };
      if (effectiveStallMs > 0) {
        promptState.stallGuard = createProcessStallGuard({
          getPid: () => this.child?.pid || 0,
          stallTimeoutMs: effectiveStallMs,
          toolStallTimeoutMs,
          tickIntervalMs,
          procRoot,
          ...(minNoSocketDeadMs !== undefined ? {minNoSocketDeadMs} : {}),
          hasActiveTools: () => promptState.activeTools.size > 0,
          hasActiveClientRequest: () => this.activeClientRequests > 0,
          onStall: (detail) => {
            if (this.activePrompt !== promptState) return;
            this.activePrompt = null;
            if (promptState.endTimer) {
              clearTimeout(promptState.endTimer);
              promptState.endTimer = null;
            }
            try { this._writeJson({type: "abort"}); } catch {}
            promptState.reject(new AcpStreamStallError(effectiveStallMs, detail));
            if (detail?.verdict === LivenessVerdict.DEAD || detail?.verdict === LivenessVerdict.STUCK_INPUT) {
              this.close({immediate: true});
            }
          },
        });
      }
      this.activePrompt = promptState;
    });
    // 预先挂接空 catch，避免等待 prompt RPC ack 期间子进程退出或停滞引发 unhandledRejection
    turnPromise.catch(() => {});
    const cmd = {
      type: "prompt",
      message: String(text ?? ""),
      ...(piImages.length ? {images: piImages} : {}),
      ...(streamingBehavior ? {streamingBehavior} : {}),
    };
    const ack = await this.request(cmd, 30_000).catch(err => {
      if (this.activePrompt === promptState) {
        promptState.stallGuard?.stop();
        if (promptState.endTimer) {
          clearTimeout(promptState.endTimer);
          promptState.endTimer = null;
        }
        this.activePrompt = null;
      }
      throw err;
    });
    if (ack?.disposition === "handled") {
      // Pi slash command handled locally without invoking LLM agent loop
      this._finishActivePrompt({aborted: false});
    }
    const res = await turnPromise;
    const stats = await this.request({type: "get_session_stats"}, 5_000).catch(() => null);
    let contextUsage = null;
    if (stats?.contextUsage && typeof stats.contextUsage.tokens === "number") {
      contextUsage = {
        used: stats.contextUsage.tokens,
        size: stats.contextUsage.contextWindow || Number(this.stateSnapshot?.model?.contextWindow || 0) || 200000,
      };
    }
    return {...res, contextUsage};
  }

  async steer(text, images = []) {
    await this.start();
    const piImages = (Array.isArray(images) ? images : [])
      .filter(img => img && (img.base64 || img.data))
      .map(img => ({
        type: "image",
        data: String(img.base64 || img.data),
        mimeType: String(img.mimeType || "image/png"),
      }));
    await this.request({
      type: "steer",
      message: String(text ?? ""),
      ...(piImages.length ? {images: piImages} : {}),
    }, 15_000);
    return {ok: true, native: true};
  }

  async followUp(text, images = []) {
    await this.start();
    const piImages = (Array.isArray(images) ? images : [])
      .filter(img => img && (img.base64 || img.data))
      .map(img => ({
        type: "image",
        data: String(img.base64 || img.data),
        mimeType: String(img.mimeType || "image/png"),
      }));
    await this.request({
      type: "follow_up",
      message: String(text ?? ""),
      ...(piImages.length ? {images: piImages} : {}),
    }, 15_000);
    return {ok: true};
  }

  async clearQueue() {
    await this.start();
    return await this.request({type: "clear_queue"}, 10_000);
  }

  async setModel(_sessionId, modelSpec) {
    await this.start();
    const raw = String(modelSpec || "").trim();
    if (!raw) throw new Error("模型标识不能为空");
    let provider = null;
    let modelId = raw;
    if (this.gatewayProviderKey) {
      provider = this.gatewayProviderKey;
      modelId = raw.includes("/") && raw.startsWith(`${this.gatewayProviderKey}/`)
        ? raw.slice(this.gatewayProviderKey.length + 1)
        : raw;
    } else if (raw.includes("/")) {
      const idx = raw.indexOf("/");
      provider = raw.slice(0, idx);
      modelId = raw.slice(idx + 1);
    } else {
      const found = this.availableModels.find(m => m.rawId === raw || m.modelId === raw);
      provider = found?.provider || this.stateSnapshot?.model?.provider || "anthropic";
      modelId = found?.rawId || raw;
    }
    const updated = await this.request({type: "set_model", provider, modelId}, 15_000);
    const modelObj = updated?.id ? updated : (updated?.model?.id ? updated.model : {provider, id: modelId});
    if (this.stateSnapshot) this.stateSnapshot.model = modelObj;
    const levelsRes = await this.request({type: "get_available_thinking_levels"}, 8_000).catch(() => null);
    if (Array.isArray(levelsRes?.levels) && levelsRes.levels.length) {
      this.availableThinkingLevels = levelsRes.levels.map(String);
    }
    const configOptions = this.getConfigOptions();
    this.onEvent?.({
      kind: "acp-update",
      update: {sessionUpdate: "config_option_update", configOptions},
    });
    return {model: modelObj, modelId: modelObj?.provider && modelObj?.id ? `${modelObj.provider}/${modelObj.id}` : modelId, configOptions};
  }

  async abortRetry() {
    await this.start();
    return await this.request({type: "abort_retry"}, 10_000).catch(() => ({ok: false}));
  }

  async setConfigOption(_sessionId, configId, value) {
    await this.start();
    if (configId === "thought_level") {
      await this.request({type: "set_thinking_level", level: String(value)}, 10_000);
      if (this.stateSnapshot) this.stateSnapshot.thinkingLevel = String(value);
      return {configOptions: this.getConfigOptions()};
    }
    if (configId === "steering_mode") {
      const mode = value === "all" ? "all" : "one-at-a-time";
      await this.request({type: "set_steering_mode", mode}, 10_000);
      if (this.stateSnapshot) this.stateSnapshot.steeringMode = mode;
      return {configOptions: this.getConfigOptions()};
    }
    if (configId === "follow_up_mode") {
      const mode = value === "all" ? "all" : "one-at-a-time";
      await this.request({type: "set_follow_up_mode", mode}, 10_000);
      if (this.stateSnapshot) this.stateSnapshot.followUpMode = mode;
      return {configOptions: this.getConfigOptions()};
    }
    if (configId === "auto_compaction") {
      const enabled = String(value) !== "off" && value !== false;
      await this.request({type: "set_auto_compaction", enabled}, 10_000);
      if (this.stateSnapshot) this.stateSnapshot.autoCompactionEnabled = enabled;
      return {configOptions: this.getConfigOptions()};
    }
    if (configId === "auto_retry") {
      const enabled = String(value) !== "off" && value !== false;
      await this.request({type: "set_auto_retry", enabled}, 10_000);
      if (this.stateSnapshot) this.stateSnapshot.autoRetryEnabled = enabled;
      return {configOptions: this.getConfigOptions()};
    }
    return {configOptions: this.getConfigOptions()};
  }

  async forkSession(entryId) {
    await this.start();
    const res = await this.request({type: "fork", entryId: String(entryId)}, 20_000);
    const st = await this.request({type: "get_state"}, 15_000).catch(() => null);
    if (st) {
      this.stateSnapshot = st;
      this.sessionFile = st.sessionFile || this.sessionFile;
      this.piSessionId = st.sessionId || this.piSessionId;
    }
    return {sessionId: this.sessionFile || this.piSessionId, text: res?.text || "", cancelled: Boolean(res?.cancelled)};
  }

  async getForkMessages() {
    await this.start();
    const res = await this.request({type: "get_fork_messages"}, 10_000);
    return Array.isArray(res?.messages) ? res.messages : [];
  }

  async getTree() {
    await this.start();
    return await this.request({type: "get_tree"}, 15_000);
  }

  async getMessages() {
    await this.start();
    const res = await this.request({type: "get_messages"}, 15_000);
    return Array.isArray(res?.messages) ? res.messages : [];
  }

  async runBash(command, {excludeFromContext = false} = {}) {
    await this.start();
    return await this.request({type: "bash", command: String(command || ""), excludeFromContext: Boolean(excludeFromContext)}, 120_000);
  }

  async abortBash() {
    if (!this.child || this.closed) return;
    await this.request({type: "abort_bash"}, 6_000).catch(() => {});
  }

  async exportHtml(outputPath = null) {
    await this.start();
    return await this.request({type: "export_html", ...(outputPath ? {outputPath: String(outputPath)} : {})}, 20_000);
  }

  async compact(customInstructions = null) {
    await this.start();
    const payload = {type: "compact", ...(customInstructions ? {customInstructions: String(customInstructions)} : {})};
    return await this.request(payload, 120_000);
  }

  async cloneSession() {
    await this.start();
    const res = await this.request({type: "clone"}, 20_000);
    const st = await this.request({type: "get_state"}, 15_000).catch(() => null);
    if (st) {
      this.stateSnapshot = st;
      this.sessionFile = st.sessionFile || this.sessionFile;
      this.piSessionId = st.sessionId || this.piSessionId;
    }
    return {sessionId: this.sessionFile || this.piSessionId, cancelled: Boolean(res?.cancelled)};
  }

  async setSessionName(name) {
    await this.start();
    await this.request({type: "set_session_name", name: String(name || "")}, 10_000);
    return {ok: true};
  }

  async cancel(_sessionId, {recycleOnHang = false, onRecycle = null} = {}) {
    if (this.activePrompt) {
      this.activePrompt.aborted = true;
      this.activePrompt.stallGuard?.stop();
    }
    if (!this.child || this.closed) return;
    try {
      await this.request({type: "abort"}, 6_000);
    } catch {
      if (recycleOnHang) {
        this.close({immediate: true});
        try { onRecycle?.(); } catch {}
      }
    }
  }

  _notifyExit() {
    if (this._exitNotified) return;
    this._exitNotified = true;
    try { this.onExit?.(); } catch {}
  }

  _killChild(child, signal) {
    if (!child) return;
    if (process.platform === "linux" && child.pid) {
      try {
        process.kill(-child.pid, signal);
        return;
      } catch {}
    }
    try {
      child.kill(signal);
    } catch {}
  }

  _failAll(err) {
    for (const [id, entry] of this.pending.entries()) {
      clearTimeout(entry.timer);
      entry.reject(err);
      this.pending.delete(id);
    }
    if (this.activePrompt) {
      const active = this.activePrompt;
      this.activePrompt = null;
      active.stallGuard?.stop();
      if (active.endTimer) clearTimeout(active.endTimer);
      if (active.aborted) {
        active.resolve({text: active.text, stopReason: "cancelled", usage: active.usage, remoteSessionId: this.sessionFile});
      } else {
        active.reject(err);
      }
    }
  }

  close({immediate = false} = {}) {
    if (this.closed) return;
    this.closed = true;
    const child = this.child;
    this.child = null;
    this._failAll(new Error("Pi RPC 会话已关闭"));
    if (child) {
      try { child.stdin?.end(); } catch {}
      let killTimer = null;
      let sigkillTimer = null;
      const reap = () => {
        if (child.exitCode === null && child.signalCode === null) {
          this._killChild(child, "SIGTERM");
        }
        sigkillTimer = setTimeout(() => {
          if (child.exitCode === null && child.signalCode === null) {
            this._killChild(child, "SIGKILL");
          }
        }, 1200);
        sigkillTimer.unref?.();
      };
      if (immediate) {
        reap();
      } else {
        killTimer = setTimeout(reap, KILL_GRACE_MS);
        killTimer.unref?.();
      }
      child.once("close", () => {
        if (killTimer) clearTimeout(killTimer);
        if (sigkillTimer) clearTimeout(sigkillTimer);
        if (process.platform === "linux" && child.pid) {
          try { process.kill(-child.pid, "SIGTERM"); } catch {}
        }
      });
    }
    this._notifyExit();
  }
}
