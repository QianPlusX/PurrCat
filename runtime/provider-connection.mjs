import fs from "node:fs";
import os from "node:os";
import path from "node:path";

// Keep the local streaming client alive while a nonstreaming provider computes
// its complete response. Empty SSE lines carry no model output or token usage.
const waiting = new WeakMap();
export const PROVIDER_HEARTBEAT_MS = 15_000;

export function keepProviderConnectionAlive(res, intervalMs = PROVIDER_HEARTBEAT_MS) {
  if (waiting.has(res) || res.headersSent || res.destroyed || res.writableEnded) return;
  const state = {committed: false, stop: null};
  const timer = setInterval(() => {
    if (res.destroyed || res.writableEnded) { state.stop(); return; }
    if (!res.headersSent) res.writeHead(200, {"Content-Type": "text/event-stream; charset=utf-8", "Cache-Control": "no-cache", "Connection": "keep-alive"});
    // Antigravity rejects SSE comments and splits events on double LF. Emit a
    // complete empty event: a single LF leaves an unmatched prefix before the
    // next data frame whenever the number of heartbeats is odd.
    res.write("\n\n");
  }, intervalMs);
  timer.unref?.();
  state.stop = () => {
    clearInterval(timer);
    res.off("close", state.stop);
    res.off("finish", state.stop);
  };
  waiting.set(res, state);
  res.once("close", state.stop);
  res.once("finish", state.stop);
}

export function canRetryProviderResponse(res) {
  return !res.destroyed && !res.writableEnded && (!res.headersSent || waiting.get(res)?.committed === false);
}

// A real response commits the selected provider and stops heartbeats before any
// raw upstream chunks are forwarded, so heartbeats cannot split an SSE frame.
export function startProviderStream(res, status = 200, headers = {}) {
  const state = waiting.get(res);
  if (state) { state.committed = true; state.stop(); }
  if (!res.headersSent) res.writeHead(status, {"Content-Type": "text/event-stream; charset=utf-8", "Cache-Control": "no-cache", ...headers});
}

// Keep an already-open SSE response alive during silent upstream reasoning pauses
// without ever splitting an in-flight SSE data line.
export function createStreamIdleHeartbeat(res, {intervalMs = PROVIDER_HEARTBEAT_MS, payload = "\n\n"} = {}) {
  let atBoundary = true;
  let tail = "";
  let timer = null;
  let stopped = false;
  const reset = () => {
    if (timer) clearTimeout(timer);
    if (stopped || res.destroyed || res.writableEnded) return;
    timer = setTimeout(() => {
      timer = null;
      if (stopped || res.destroyed || res.writableEnded) return;
      if (res.headersSent && atBoundary) {
        try { res.write(payload); } catch { stop(); return; }
      }
      reset();
    }, intervalMs);
    timer.unref?.();
  };
  const stop = () => {
    if (stopped) return;
    stopped = true;
    if (timer) clearTimeout(timer);
    timer = null;
    res.off("close", stop);
    res.off("finish", stop);
  };
  res.once("close", stop);
  res.once("finish", stop);
  reset();
  return {
    touch(chunkText = "\n\n") {
      if (stopped) return;
      if (typeof chunkText === "string" && chunkText.length > 0) {
        tail = (tail + chunkText).slice(-4);
        atBoundary = tail.endsWith("\n\n") || tail.endsWith("\r\n\r\n");
      }
      reset();
    },
    stop,
  };
}

export function providerErrorMessage(error) {
  const descriptions = {
    UND_ERR_CONNECT_TIMEOUT: "连接上游超时", UND_ERR_HEADERS_TIMEOUT: "等待上游响应头超时",
    UND_ERR_BODY_TIMEOUT: "读取上游响应超时", UND_ERR_SOCKET: "上游连接提前关闭",
    ECONNRESET: "上游连接被重置", ECONNREFUSED: "上游拒绝连接", ECONNABORTED: "网络连接被中断",
    EPIPE: "上游管道提前关闭", ENETUNREACH: "网络不可达", EHOSTUNREACH: "无法路由到上游主机",
    ERR_STREAM_PREMATURE_CLOSE: "流式连接提前关闭", HPE_INVALID_EOF_STATE: "上游响应提前结束",
    ENOTFOUND: "无法解析上游域名", EAI_AGAIN: "上游域名解析暂时失败",
    ETIMEDOUT: "连接上游超时", CERT_HAS_EXPIRED: "上游 TLS 证书已过期",
    UNABLE_TO_VERIFY_LEAF_SIGNATURE: "无法验证上游 TLS 证书",
  };
  const details = new Set();
  const visit = (value, depth = 0) => {
    if (!value || depth > 4) return;
    if (Object.hasOwn(descriptions, value.code)) details.add(`${value.code}：${descriptions[value.code]}`);
    visit(value.cause, depth + 1);
    if (Array.isArray(value.errors)) value.errors.slice(0, 8).forEach(e => visit(e, depth + 1));
  };
  visit(error);
  return `${error?.message || String(error)}${details.size ? ` · ${[...details].join("；")}` : ""}`;
}

/**
 * 跨重启持久化 Gemini 思维签名与 Anthropic thinking 签名（TTL 24h，单文件原子写入，0600 权限）。
 * 防止协议网关意外重启后长会话的 extended thinking / function_call 签名校验失败。
 */
const THOUGHT_SIG_TTL_MS = 24 * 3600_000;
const THOUGHT_SIG_MAX = 4096;
const dirtyThoughtSigFlushes = new Set();
let thoughtSigExitHooked = false;
let thoughtSigTmpSeq = 0;

export function createThoughtSignatureCache(filePath = path.join(process.env.HOME || os.homedir(), ".galiais", "gateway-thought-sigs.json")) {
  const gemini = new Map();
  const anthropic = new Map();
  let loaded = false;
  let dirty = false;
  let timer = null;

  const loadOnce = () => {
    if (loaded) return;
    loaded = true;
    try {
      const raw = fs.readFileSync(filePath, "utf8");
      const parsed = JSON.parse(raw);
      const now = Date.now();
      for (const [k, v] of Object.entries(parsed?.gemini || {})) {
        if (v && typeof v.sig === "string" && (!v.ts || now - v.ts <= THOUGHT_SIG_TTL_MS)) {
          gemini.set(k, v);
        }
      }
      for (const [k, v] of Object.entries(parsed?.anthropic || {})) {
        if (v && Array.isArray(v.blocks) && (!v.ts || now - v.ts <= THOUGHT_SIG_TTL_MS)) {
          anthropic.set(k, v);
        }
      }
    } catch {}
  };

  const flush = () => {
    if (timer) { clearTimeout(timer); timer = null; }
    dirtyThoughtSigFlushes.delete(flush);
    if (!dirty) return;
    dirty = false;
    try {
      const now = Date.now();
      const prune = map => {
        const out = {};
        for (const [k, v] of map.entries()) {
          if (!v.ts || now - v.ts <= THOUGHT_SIG_TTL_MS) out[k] = v;
          else map.delete(k);
        }
        return out;
      };
      const parentHome = path.dirname(path.dirname(filePath));
      if (!fs.existsSync(parentHome)) return;
      fs.mkdirSync(path.dirname(filePath), {recursive: true, mode: 0o700});
      const tmp = `${filePath}.${process.pid}.${++thoughtSigTmpSeq}.tmp`;
      fs.writeFileSync(tmp, JSON.stringify({gemini: prune(gemini), anthropic: prune(anthropic)}), {encoding: "utf8", mode: 0o600});
      fs.renameSync(tmp, filePath);
    } catch {}
  };

  const scheduleFlush = () => {
    dirty = true;
    dirtyThoughtSigFlushes.add(flush);
    if (!thoughtSigExitHooked) {
      thoughtSigExitHooked = true;
      process.once("exit", () => { for (const fn of [...dirtyThoughtSigFlushes]) fn(); });
    }
    if (timer) return;
    timer = setTimeout(flush, 1500);
    timer.unref?.();
  };

  const setBounded = (map, key, val) => {
    const now = Date.now();
    map.delete(key);
    map.set(key, {...val, ts: now});
    if (map.size > THOUGHT_SIG_MAX) {
      for (const [k, v] of map.entries()) {
        if (v.ts && now - v.ts > THOUGHT_SIG_TTL_MS) map.delete(k);
        if (map.size <= THOUGHT_SIG_MAX) break;
      }
      if (map.size > THOUGHT_SIG_MAX) {
        const oldest = map.keys().next().value;
        if (oldest !== undefined) map.delete(oldest);
      }
    }
    scheduleFlush();
  };

  return {
    getGemini(key) { loadOnce(); const v = gemini.get(key); return (v && (!v.ts || Date.now() - v.ts <= THOUGHT_SIG_TTL_MS)) ? v : null; },
    setGemini(key, val) { loadOnce(); setBounded(gemini, key, val); },
    getAnthropic(key) { loadOnce(); const v = anthropic.get(key); return (v && (!v.ts || Date.now() - v.ts <= THOUGHT_SIG_TTL_MS)) ? v : null; },
    setAnthropic(key, val) { loadOnce(); setBounded(anthropic, key, val); },
    flush,
  };
}
