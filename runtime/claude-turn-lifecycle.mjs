import {isDeepStrictEqual} from "node:util";

// Global settings must never pick a remote computer merely because it connected first.
export function claudeControlSession(params, sessions, getSession) {
  if (params.sessionId) return getSession(params);
  for (const session of sessions.values()) {
    if (session.query && !session.closed && !session.isRemote && !session.remoteTransport) return session;
  }
}

// setMcpServers also replaces in-process SDK servers. Keep the same instances
// for delegation and plugin control, and never expose transport errors with secrets.
export async function reloadClaudeMcp(session, loadServers) {
  const query = session.query;
  if (!query || session.isRemote || session.remoteTransport || session.closed || !query.setMcpServers) throw new Error("当前 Claude 会话不支持重载 MCP");
  if (session.busy || session.reloadingMcp) throw new Error("Claude 会话仍在执行任务");
  session.reloadingMcp = true;
  try {
    const servers = await loadServers();
    if (session.closed || session.busy || query !== session.query) throw new Error("Claude 会话状态已变化");
    if (session.delegation) servers.galiais = session.delegation.sdkServer;
    if (session.webSearchServer) servers.websearch = session.webSearchServer;
    let result;
    try { result = await query.setMcpServers(servers); }
    catch { throw new Error("Claude 未能更新 MCP 服务"); }
    if (session.closed || query !== session.query || !result) throw new Error("无法确认 MCP 重载结果");
    const errors = Object.keys(result.errors || {});
    if (errors.length) throw new Error(`MCP 服务未连接 · ${errors.slice(0, 3).join("、")}`);
    return {servers:Object.keys(servers)};
  } finally { session.reloadingMcp = false; }
}

// The SDK includes the selected UUID. Stop before the next human prompt, not a tool result.
export function claudeForkCheckpoint(messages, target, throughTurn, isPrompt) {
  const start = messages.findIndex(m => m?.uuid === target);
  if (start < 0 || (throughTurn && !isPrompt(messages[start])))
    throw new Error("历史节点未找到或已过期，请刷新后重试");
  if (!throughTurn) return target;
  let checkpoint = target;
  for (let i = start + 1; i < messages.length && !isPrompt(messages[i]); i++) {
    const item = messages[i];
    if (item?.type === "assistant" && typeof item.uuid === "string" && item.uuid.trim()) checkpoint = item.uuid;
  }
  return checkpoint;
}

export function claudeAttachmentPrompts(messages, isPrompt, checkpoint) {
  const result = [];
  let turn = 0;
  for (const m of messages) {
    if (isPrompt(m)) {
      turn++;
      const content = m.message?.content;
      if (m.uuid && Array.isArray(content) && content.some(b => b?.type === "image" || b?.type === "document")) {
        result.push({turn, uuid: m.uuid, content});
      }
    }
    if (checkpoint && m.uuid === checkpoint) break;
  }
  return result;
}

// The SDK may rewrite the final timestamp. Match both prompt position and complete content.
export function claudeAttachmentMap(original, copied) {
  if (original.length !== copied.length) return null;
  const pairs = [];
  for (let i = 0; i < copied.length; i++) {
    const source = original[i], target = copied[i];
    if (source.turn !== target.turn || !isDeepStrictEqual(source.content, target.content)) return null;
    pairs.push([source.uuid, target.uuid]);
  }
  return Object.fromEntries(pairs);
}

// An interrupt acknowledgement does not guarantee a final SDK result. Keep the
// wait bounded, and terminate only the query that was active when cancelled.
export async function interruptClaudeTurn(session, {closeSession, onClosed, acknowledgementMs = 5000, graceMs = 2000}) {
  if (!session.busy || session.closed) return {};
  const finished = session.turnFinished;
  session.interruptedTurn = true;
  const stillRunning = () => session.busy && !session.closed && session.turnFinished === finished;
  const bounded = async (promise, timeoutMs) => {
    let timer;
    try { return await Promise.race([promise, new Promise(resolve => { timer = setTimeout(() => resolve(false), timeoutMs); })]); }
    finally { clearTimeout(timer); }
  };
  let acknowledged = false;
  let stillQueued = [];
  try {
    if (session.query?.interrupt) {
      const receipt = await bounded(
        Promise.resolve().then(() => session.query.interrupt({cancelQueued: true})).then(res => ({ok: true, res})),
        acknowledgementMs,
      );
      if (receipt && receipt.ok) {
        acknowledged = true;
        if (Array.isArray(receipt.res?.still_queued)) stillQueued = receipt.res.still_queued;
      }
    } else if (session.remoteTransport?.interrupt) {
      acknowledged = await bounded(Promise.resolve().then(() => session.remoteTransport.interrupt()).then(Boolean), acknowledgementMs);
    }
  } catch { /* Closing the query below also handles a failed control channel. */ }
  // CLI 未实现批量取消（interrupt_cancel_queued_v1）时仍会留下排队提示词：逐个撤回，
  // 否则中断后这些提示词会继续执行（对齐 orca cancelClaudeTurn 的 still_queued 撤回）。
  let withdrawn = [];
  if (stillQueued.length && typeof session.query?.cancelAsyncMessage === "function") {
    const pending = stillQueued;
    stillQueued = [];
    for (const queuedUuid of pending) {
      // 轮次已结束（自然完成）时排队提示词仍会开新回合，撤回条件只看会话是否还在。
      if (session.closed) break;
      const cancelled = await bounded(
        Promise.resolve().then(() => session.query.cancelAsyncMessage(queuedUuid)).then(() => true).catch(() => false),
        acknowledgementMs,
      );
      if (cancelled) withdrawn.push(queuedUuid); else stillQueued.push(queuedUuid);
    }
  }
  if (acknowledged && stillRunning()) await bounded(finished, graceMs);
  if ((session.isRemote || session.remoteTransport) && (stillRunning() || session.closed)) {
    throw new Error("远端 Claude 回合中断未确认，请核对远端状态后重试");
  }
  if (stillRunning()) {
    closeSession(session);
    onClosed(session);
    return {interrupted: true, closed: true, ...(stillQueued.length ? {stillQueued} : {}), ...(withdrawn.length ? {withdrawn} : {})};
  }
  return {interrupted: true, ...(stillQueued.length ? {stillQueued} : {}), ...(withdrawn.length ? {withdrawn} : {})};
}

const CLAUDE_HOST_PERMISSION_MODES = new Set(["default", "acceptEdits", "plan", "auto", "dontAsk", "bypassPermissions"]);

/**
 * 统一处理 Claude Code 2.1.x 实时权限切换：
 * - 归一化 `manual` -> `default`；
 * - 同步更新 `session.configFingerprint`，避免后续重连/复接误判配置变更而重启或报错；
 * - 若旧会话未带 `--allow-dangerously-skip-permissions` 且当前空闲，自动释放旧会话并在下轮以完全访问冷启恢复；
 * - 将 `disableBypassPermissionsMode` / 受限策略错误翻译为明确可读提示，并回传 `downgraded` 供客户端告警。
 */
export async function applyClaudePermissionMode(session, rawMode, {closeSession} = {}) {
  const mode = rawMode === "manual" ? "default" : rawMode;
  if (!CLAUDE_HOST_PERMISSION_MODES.has(mode)) throw new Error("Unsupported Claude Code permission mode: " + rawMode);
  if (session.readOnly && mode === "bypassPermissions") throw new Error("只读会话禁止启用全自动放行模式");
  const syncFingerprint = nextMode => {
    session.permissionMode = nextMode;
    if (typeof session.buildFingerprint === "function") {
      session.configFingerprint = session.buildFingerprint(session.webSearch, nextMode);
    }
  };
  if (!session.query) {
    syncFingerprint(mode);
    return {mode, requestedMode: mode, downgraded: false};
  }
  let res;
  try {
    res = await session.query.setPermissionMode(mode);
  } catch (err) {
    const msg = String(err?.message || err || "");
    if (mode === "bypassPermissions" && /not launched with --dangerously-skip-permissions|bypass_not_launched/i.test(msg)) {
      if (!session.busy && !session.isRemote && typeof closeSession === "function") {
        closeSession(session);
        return {mode, requestedMode: mode, downgraded: false, reopenedOnNextTurn: true};
      }
      throw new Error("当前 Claude 会话未以允许跳过审批参数启动，请等待本轮结束后重新切换为完全访问");
    }
    if (mode === "bypassPermissions" && /disabled by settings|bypass_disabled|on hold|restricted mode|bypass_restricted/i.test(msg)) {
      throw new Error("Claude Code 当前配置或受管策略禁用了完全访问模式，请检查 ~/.claude/settings.json 或项目 .claude/settings.json 中的 disableBypassPermissionsMode");
    }
    throw err;
  }
  const rawEffective = (typeof res?.mode === "string" && res.mode) ? res.mode : mode;
  const effectiveMode = rawEffective === "manual" ? "default" : rawEffective;
  syncFingerprint(effectiveMode);
  return {mode: effectiveMode, requestedMode: mode, downgraded: effectiveMode !== mode};
}
