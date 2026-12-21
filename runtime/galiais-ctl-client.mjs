// PurrCat 统一宿主控制总线客户端（零第三方依赖）。
// 供原生 `galiais` CLI、Claude 进程内 SDK 工具、Codex 原生工具以及兼容层 MCP 共享：
// - 统一解析 `~/.galiais/run/plugin-ctl.sock` 与 0600 令牌文件，执行四重 Socket 安全校验；
// - 按动作精细化超时（长委派 / 异步等待支持无上限 0），仅对幂等只读操作在瞬态断开时做单次退避重试；
// - 自动将大体积截图 Base64 落盘为 0600 本地图片文件，避免 JSON-RPC / stdio 管道断流。
import fs from "node:fs";
import net from "node:net";
import path from "node:path";
import {randomBytes} from "node:crypto";
import {legacyName} from "./agent-migration.mjs";
import {validateSocketSecurity} from "./security-policy.mjs";

export const MAX_CONTROL_FRAME_BYTES = 32 * 1024 * 1024;

// Android can wait 120 s for approval, then run the command for up to 90 s.
export const MOBILE_HOST_REPLY_MS = 120_000 + 90_000 + 10_000;

export const ACTION_TIMEOUT_MS = Object.freeze({
  hostHealth: 10_000,
  translateRequest: 15_000,
  translateResponse: 15_000,
  translateChunk: 15_000,
  listTranslators: 10_000,
  list: 20_000,
  read: 20_000,
  logs: 20_000,
  metrics: 20_000,
  snapshots: 20_000,
  validate: 45_000,
  scaffold: 45_000,
  apply: 90_000,
  patch: 90_000,
  reload: 45_000,
  test: 45_000,
  testSdui: 45_000,
  testDriver: 130_000,
  rollback: 60_000,
  studioOverride: 45_000,
  installDeps: 240_000,
  selfBuild: 920_000,
  selfBuildRequestRollback: 180_000,
  fileRead: 30_000,
  fileEdit: 45_000,
  fileCreate: 30_000,
  fileSearch: 45_000,
  fileRevert: 30_000,
  mobileStatus: 20_000,
  mobileObserve: 60_000,
  mobileBatch: 240_000,
  mobileScreenshot: 60_000,
  mobileUiTree: 45_000,
  mobileTap: 180_000,
  mobileSwipe: 180_000,
  mobileType: 180_000,
  mobileKey: 180_000,
  mobileApp: 180_000,
  mobileClipboard: 180_000,
  mobileDevice: 180_000,
  mobileIntent: 180_000,
  mobileNotification: 180_000,
  mobileSms: 180_000,
  mobileContacts: 180_000,
  mobilePhone: 180_000,
  mobileData: 180_000,
  mobileFiles: 90_000,
  mobileHost: MOBILE_HOST_REPLY_MS + 10_000,
  pcHosts: 360_000,
  pcScreenshot: 60_000,
  pcUiTree: 45_000,
  pcWindow: 30_000,
  pcMouse: 30_000,
  pcKeyboard: 30_000,
  pcShell: 260_000,
  pcProcess: 35_000,
  pcSystem: 35_000,
  pcFiles: 120_000,
  pcClipboard: 30_000,
  pcBrowser: 60_000,
  pcWake: 20_000,
  browserTabs: 30_000,
  browserNavigate: 60_000,
  browserObserve: 60_000,
  browserAct: 45_000,
  browserEval: 45_000,
  skydiveStatus: 20_000,
  skydiveConfig: 30_000,
  skydiveGuide: 20_000,
  skydiveConfirm: 70_000,
  skydiveDecide: 45_000,
  skydiveRun: 360_000,
  skydiveTask: 20_000,
  toolchains: 600_000,
  deps: 300_000,
  compile: 600_000,
  // 跨 Agent 委派：start/status/list 为毫秒级控制帧；run/wait 默认不设硬截断上限（0）
  delegateStart: 30_000,
  delegateStatus: 15_000,
  delegateList: 15_000,
  delegateWait: 0,
  delegateRun: 0,
  delegateCancel: 15_000,
  delegateRecord: 10_000,
  sessionList: 20_000,
  sessionRead: 30_000,
  jobStart: 20_000,
  jobStatus: 15_000,
  jobList: 15_000,
  jobWait: 0,
  irqPoll: 15_000,
  irqStatus: 10_000,
  irqReset: 10_000,
  irqList: 10_000,
  ledgerRead: 15_000,
  ledgerRecord: 15_000,
  ledgerSnapshot: 15_000,
  ledgerClear: 15_000,
  learnAdd: 15_000,
  learnList: 15_000,
  learnRemove: 15_000,
  learnEdit: 15_000,
  memoryRecall: 15_000,
  memoryPut: 15_000,
  memoryStatus: 10_000,
  memoryDreamRun: 30_000,
  memoryDreamList: 15_000,
  memoryDreamApprove: 15_000,
  memoryDreamDismiss: 15_000,
  skillPendingList: 10_000,
  skillPendingStage: 15_000,
  skillPendingApprove: 15_000,
  skillPendingDismiss: 10_000,
  skillVersions: 10_000,
  skillRollback: 15_000,
  securityVerifyAudit: 20_000,
  securityRecentEvents: 15_000,
  securityCheckPath: 10_000,
  adaptiveStatus: 10_000,
  mcpPoolStats: 10_000,
});

/** 仅允许对严格幂等的只读动作在瞬态连接重置（如热重启）时执行单次短重试，严禁重试任何写/执行操作。 */
export const IDEMPOTENT_READ_ACTIONS = new Set([
  "hostHealth",
  "translateRequest",
  "translateResponse",
  "listTranslators",
  "list",
  "read",
  "logs",
  "metrics",
  "snapshots",
  "validate",
  "fileRead",
  "fileSearch",
  "mobileStatus",
  "delegateStatus",
  "delegateList",
  "sessionList",
  "sessionRead",
  "jobStatus",
  "jobList",
  "irqStatus",
  "irqList",
  "ledgerRead",
  "ledgerSnapshot",
  "learnList",
  "memoryRecall",
  "memoryStatus",
  "memoryDreamList",
  "skillPendingList",
  "skillVersions",
  "securityVerifyAudit",
  "securityRecentEvents",
  "securityCheckPath",
  "adaptiveStatus",
  "mcpPoolStats",
]);

export const LOCAL_ONLY_ACTIONS = new Set([
  "selfBuild",
  "selfBuildRequestRollback",
  "scaffold",
  "apply",
  "patch",
  "reload",
  "installDeps",
  "rollback",
  "studioOverride",
  "fileRead",
  "fileEdit",
  "fileCreate",
  "fileSearch",
  "fileRevert",
  "mobileStatus",
  "mobileObserve",
  "mobileBatch",
  "mobileScreenshot",
  "mobileUiTree",
  "mobileTap",
  "mobileSwipe",
  "mobileType",
  "mobileKey",
  "mobileApp",
  "mobileClipboard",
  "mobileDevice",
  "mobileIntent",
  "mobileNotification",
  "mobileSms",
  "mobileContacts",
  "mobilePhone",
  "mobileData",
  "mobileFiles",
  "mobileHost",
  "pcHosts",
  "pcScreenshot",
  "pcUiTree",
  "pcWindow",
  "pcMouse",
  "pcKeyboard",
  "pcShell",
  "pcProcess",
  "pcSystem",
  "pcFiles",
  "pcClipboard",
  "pcBrowser",
  "pcWake",
  "browserTabs",
  "browserNavigate",
  "browserObserve",
  "browserAct",
  "browserEval",
]);

export function localOnlyTarget(action, params) {
  const target = action === "jobStart" ? String(params?.action || "").trim() : String(action).trim();
  return LOCAL_ONLY_ACTIONS.has(target) ? target : null;
}

export const MOBILE_HOST_USAGE = "先用 mobileStatus 检查 hostShell。Android 命令用 mobileHost，例如 galiais mobile host --json '{\"operation\":\"shell\",\"command\":\"id\"}'。电脑命令用 pcShell。";

// Only suggest registered actions. A typo must never trigger a device operation.
export function unknownActionMessage(action) {
  const input = String(action || "").trim().slice(0, 80);
  const key = input.replace(/[-_. /]/g, "").toLowerCase();
  const actions = Object.keys(ACTION_TIMEOUT_MS);
  const exact = actions.find(name => name.toLowerCase() === key);
  const close = key.length < 4 ? [] : actions.filter(name => {
    const target = name.toLowerCase();
    if (Math.abs(target.length - key.length) > 1) return false;
    let i = 0;
    while (i < key.length && key[i] === target[i]) i++;
    return target.slice(i + Number(target.length >= key.length)) === key.slice(i + Number(key.length >= target.length));
  });
  const suggested = exact || (close.length === 1 ? close[0] : null);
  const hint = suggested === "mobileHost" || /^(?:mobile|android)?(?:host|root)?(?:shell|exec|command|root|host)$/.test(key)
    ? MOBILE_HOST_USAGE
    : suggested ? "请检查动作名 " + suggested + "。" : "可用 hostHealth 检查服务，mobileStatus 检查手机权限。";
  return `未知控制动作「${input}」。${hint}运行 galiais actions 查看全部动作。`;
}

export function resolveHostControlConfig(env = process.env) {
  const home = env.HOME || "/home/agent";
  const defaultSock = path.join(home, ".galiais", "run", "plugin-ctl.sock");
  const defaultTokenFile = path.join(home, ".galiais", "run", "plugin-ctl.token");
  const socketPath = env.GALIAIS_PLUGIN_CTL_SOCKET || defaultSock;
  let token = env.GALIAIS_PLUGIN_CTL_TOKEN || "";
  if (!token) {
    const tokenFile = env.GALIAIS_PLUGIN_CTL_TOKEN_FILE || defaultTokenFile;
    try {
      token = fs.readFileSync(tokenFile, "utf8").trim();
    } catch {}
  }
  return {home, socketPath, token};
}

/**
 * 将截图返回的 Base64 数据安全落盘为 0600 本地图片文件，并按需清理最旧文件防止临时目录膨胀。
 */
export function saveScreenshotArtifact(base64Data, {mimeType = "image/jpeg", prefix = "shot", home = process.env.HOME || "/home/agent"} = {}) {
  if (typeof base64Data !== "string" || !base64Data) return null;
  const dir = path.join(home, ".galiais", "tmp", "screenshots");
  fs.mkdirSync(dir, {recursive: true, mode: 0o700});
  const ext = String(mimeType || "").includes("png") ? "png" : String(mimeType || "").includes("webp") ? "webp" : "jpg";
  const fileName = `${prefix}-${Date.now()}-${randomBytes(4).toString("hex")}.${ext}`;
  const fullPath = path.join(dir, fileName);
  const bytes = Buffer.from(base64Data, "base64");
  fs.writeFileSync(fullPath, bytes, {mode: 0o600});
  // 异步尽力清理超出 40 张的历史截图
  try {
    const entries = fs.readdirSync(dir)
      .filter(f => /\.(?:jpg|jpeg|png|webp)$/i.test(f))
      .map(name => ({name, mtime: fs.statSync(path.join(dir, name)).mtimeMs}))
      .sort((a, b) => b.mtime - a.mtime);
    for (const stale of entries.slice(40)) {
      try { fs.unlinkSync(path.join(dir, stale.name)); } catch {}
    }
  } catch {}
  return {imagePath: fullPath, bytes: bytes.length, mimeType: mimeType || "image/jpeg"};
}

function sendControlFrameOnce({socketPath, token, action, params, timeoutMs, signal}) {
  return new Promise(resolve => {
    if (signal?.aborted) {
      resolve({ok: false, error: "请求已取消", aborted: true});
      return;
    }
    const isWinPipe = process.platform === "win32" && socketPath.startsWith("\\\\.\\pipe\\");
    if (!isWinPipe && process.platform !== "win32") {
      // 仅对默认 ~/.galiais/run 下的生产 Socket 强制目录 0700，测试临时目录仍校验非符号链接+0600+同 UID
      const strictDir = path.basename(path.dirname(socketPath)) === "run";
      const sec = validateSocketSecurity(socketPath, {requireExists: true, requireDir0700: strictDir});
      if (!sec.ok) {
        resolve({ok: false, error: `控制通道安全校验未通过：${sec.reason}`, retryable: false});
        return;
      }
    }
    const conn = net.createConnection(socketPath);
    const chunks = [];
    let totalBytes = 0;
    let settled = false;
    const onAbort = () => finish({ok: false, error: "请求已取消", aborted: true});
    const finish = val => {
      if (settled) return;
      settled = true;
      if (timer) clearTimeout(timer);
      if (signal) signal.removeEventListener("abort", onAbort);
      conn.destroy();
      resolve(val);
    };
    const timer = timeoutMs > 0
      ? setTimeout(() => finish({ok: false, error: `控制通道请求超时，已超过 ${Math.round(timeoutMs / 1000)} 秒`, timedOut: true}), timeoutMs)
      : null;
    if (signal) signal.addEventListener("abort", onAbort, {once: true});
    conn.once("connect", () => {
      try {
        conn.write(JSON.stringify({token, action, params}) + "\n");
      } catch (err) {
        finish({ok: false, error: `写入控制通道失败：${err?.message || err}`, retryable: true});
      }
    });
    conn.on("data", chunk => {
      if (settled) return;
      const bufChunk = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
      totalBytes += bufChunk.length;
      if (totalBytes > MAX_CONTROL_FRAME_BYTES) {
        finish({ok: false, error: "控制通道响应超过 10MB 大小限制"});
        return;
      }
      const nl = bufChunk.indexOf(10);
      if (nl < 0) {
        chunks.push(bufChunk);
        return;
      }
      chunks.push(bufChunk.subarray(0, nl));
      try {
        const line = Buffer.concat(chunks).toString("utf8");
        const reply = JSON.parse(line);
        finish(reply && typeof reply === "object" ? reply : {ok: false, error: "控制通道返回格式无效"});
      } catch {
        finish({ok: false, error: "控制通道返回格式无效"});
      }
    });
    conn.once("error", err => {
      const retryable = ["ECONNRESET", "EAGAIN", "EPIPE", "ENOENT", "ECONNREFUSED"].includes(err?.code);
      finish({ok: false, error: `无法连接控制通道 · ${socketPath}：${err.message}`, retryable});
    });
    conn.once("close", () => finish({ok: false, error: "控制通道已关闭", retryable: true}));
  });
}

/**
 * 调用 PurrCat 统一宿主控制总线。
 * @param {string} action 动作名
 * @param {object} [params] 参数对象
 * @param {object} [options] { socketPath?, token?, timeoutMs?, signal?, env?, saveScreenshotsToFile?, stripInlineImage? }
 */
export async function callHostControl(action, params = {}, options = {}) {
  const env = options.env || process.env;
  const target = localOnlyTarget(action, params);
  if (target && (env.GALIAIS_REMOTE_SESSION === "1" || env[legacyName.toUpperCase() + "_REMOTE_SESSION"] === "1")) {
    return {ok: false, error: `远端会话已启用 localOnly 隔离，禁止调用仅限本机动作：${target}`};
  }
  const resolved = resolveHostControlConfig(env);
  const socketPath = options.socketPath || resolved.socketPath;
  const token = options.token || resolved.token;
  if (!token) {
    return {ok: false, error: "PurrCat 宿主控制通道令牌未就绪，请确认 agent-hub 正在运行"};
  }
  const hasExplicitTimeout = typeof options.timeoutMs === "number" && Number.isFinite(options.timeoutMs) && options.timeoutMs >= 0;
  const timeoutMs = hasExplicitTimeout
    ? options.timeoutMs
    : (Object.hasOwn(ACTION_TIMEOUT_MS, action) ? ACTION_TIMEOUT_MS[action] : 60_000);

  let reply = await sendControlFrameOnce({socketPath, token, action, params, timeoutMs, signal: options.signal});
  if (!reply?.ok && reply?.retryable && !reply?.aborted && IDEMPOTENT_READ_ACTIONS.has(action)) {
    await new Promise(r => setTimeout(r, 150));
    reply = await sendControlFrameOnce({socketPath, token, action, params, timeoutMs, signal: options.signal});
  }
  if (reply?.ok && reply.data && typeof reply.data === "object" && typeof reply.data._mcpImageBase64 === "string" && reply.data._mcpImageBase64.length > 0) {
    const shouldSave = options.saveScreenshotsToFile !== false;
    if (shouldSave) {
      try {
        const saved = saveScreenshotArtifact(reply.data._mcpImageBase64, {
          mimeType: reply.data._mcpMimeType || "image/jpeg",
          prefix: action === "pcScreenshot" ? "pc" : action === "browserObserve" ? "browser" : "mobile",
          home: resolved.home,
        });
        if (saved) {
          reply = {
            ...reply,
            data: {
              ...reply.data,
              imagePath: saved.imagePath,
              imageBytes: saved.bytes,
              imageMimeType: saved.mimeType,
            },
          };
        }
      } catch {}
    }
    if (options.stripInlineImage === true) {
      const {_mcpImageBase64, _mcpMimeType, ...rest} = reply.data;
      reply = {...reply, data: rest};
    }
  }
  return reply;
}
