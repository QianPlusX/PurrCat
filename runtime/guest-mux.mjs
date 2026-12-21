import {createHash} from "node:crypto";
import fs from "node:fs";
import {MuxReplay, mayRedeliver} from "./mux-replay.mjs";
import {installDaemonTelemetry} from "./credential-redactor.mjs";
import net from "node:net";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {spawn} from "node:child_process";
import {createInterface} from "node:readline";
import {resolveCliInstallation, bundledCliInstallation, cliPathDirectories} from "./cli-components.mjs";
import {readDownloadNetwork, downloadEnvironment} from "./download-network.mjs";
import {RemoteEndpointStore} from "./native-remote-bridges.mjs";
import {
  readLaunchControlSync,
  applyRuntimeEnvOverrides,
  buildCodexLaunchArgs,
  applyCodexRpcOverrides,
  readGatewayRuntimeSync,
} from "./agent-control.mjs";

/**
 * 虚拟机内常驻多路复用守护器（galiais-mux）：
 * 使 codex / claude / gateway / agent-hub 脱离单次 SSH 会话常驻运行；
 * 当 Android UI 或前台服务重连时，不断任务、不丢网关端口令牌，并自动重放断线期间的流式事件与待处理审批。
 */
const HOME = process.env.HOME || "/home/agent";
const MUX_DIR = process.env.GALIAIS_MUX_DIR || path.join(HOME, ".galiais", "mux");
const GUARD_FIFO = path.join(MUX_DIR, "guard.ctl");
const RUNTIME_GENERATION = process.env.GALIAIS_RUNTIME_GENERATION || "";
const MAX_RING_ITEMS = 2048;
const MAX_RING_BYTES = 8 * 1024 * 1024;
const MAX_CLIENT_WRITE_BYTES = 16 * 1024 * 1024;
const MAX_SAFE_RPC_LINE_BYTES = 12 * 1024 * 1024;
const MAX_CHILD_STDIN_BYTES = 8 * 1024 * 1024;
const AUTO_HEAL_WINDOW_MS = 10 * 60_000;
const AUTO_HEAL_MAX_RESTARTS = 5;
const AUTO_HEAL_BACKOFFS_MS = [1000, 2000, 5000, 10_000, 15_000];
const GUARD_TURN_TTL_SEC = 1800;
const GUARD_RENEW_INTERVAL_MS = 10 * 60_000;

/**
 * 防护单条超大 JSON-RPC 帧（例如上游插件目录返回 >16 MB 单行）触发客户端 16 MB 帧上限而整条通道断连。
 * - 响应超限时优先裁剪 plugin/list 冗余字段；仍超限则仅将该次请求转为结构化错误，保住主连接不断。
 * - 通知超限时丢弃该单条通知，不破坏通道。
 */
export function guardOversizedRpcLine(line, msg, maxBytes = MAX_SAFE_RPC_LINE_BYTES) {
  if (typeof line !== "string") return line;
  if (line.length <= (maxBytes >> 2) || Buffer.byteLength(line) <= maxBytes) return line;
  const isResponse = Boolean(msg && typeof msg === "object" && !msg.method && Object.hasOwn(msg, "id"));
  if (!isResponse) return null;
  if (Array.isArray(msg.result?.marketplaces)) {
    const compacted = {
      ...msg,
      result: {
        ...msg.result,
        marketplaces: msg.result.marketplaces.map(mp => {
          if (!mp || typeof mp !== "object" || !Array.isArray(mp.plugins)) return mp;
          return {
            ...mp,
            plugins: mp.plugins.slice(0, 200).map(p => {
              if (!p || typeof p !== "object") return p;
              const copy = {...p};
              delete copy.keywords;
              delete copy.app_templates;
              delete copy.appTemplates;
              if (copy.release && typeof copy.release === "object") {
                const rel = {...copy.release};
                delete rel.keywords;
                delete rel.app_templates;
                delete rel.appTemplates;
                copy.release = rel;
              }
              return copy;
            }),
          };
        }),
      },
    };
    const nextLine = JSON.stringify(compacted);
    if (Buffer.byteLength(nextLine) <= maxBytes) return nextLine;
  }
  return JSON.stringify({
    ...(msg.jsonrpc ? {jsonrpc: msg.jsonrpc} : {}),
    id: msg.id,
    error: {
      code: -32009,
      message: "引擎单条响应体积超过通道上限，已拦截以保护连接",
    },
  });
}

/** 非阻塞原子写 Root 守卫控制管道（单行 < 128B，保证 POSIX PIPE_BUF 原子性；PRoot/未启动守卫时静默跳过）。 */
function notifyPowerGuard(line) {
  if (process.platform === "win32" || !line) return false;
  let fd = -1;
  try {
    fd = fs.openSync(GUARD_FIFO, fs.constants.O_WRONLY | fs.constants.O_NONBLOCK);
    fs.writeSync(fd, `${line}\n`);
    return true;
  } catch {
    return false;
  } finally {
    if (fd >= 0) {
      try { fs.closeSync(fd); } catch {}
    }
  }
}

function classifyTurnSignal(msgOrMethod, direction) {
  const msg = typeof msgOrMethod === "string" ? {method: msgOrMethod} : (msgOrMethod && typeof msgOrMethod === "object" ? msgOrMethod : null);
  const method = typeof msg?.method === "string" ? msg.method : "";
  if (!method) return null;
  if (direction === "in") {
    if (
      method === "turn/start" ||
      method === "claude/send" ||
      method === "agents/send" ||
      method === "sessions/prompt" ||
      method === "selfBuild/build" ||
      method === "selfBuild/buildAndApply" ||
      method === "toolchain/install"
    ) return "start";
    return null;
  }
  if (
    method === "turn/started" ||
    method === "turn/running" ||
    method === "agents/turnStarted" ||
    method === "sessions/started"
  ) return "start";
  if (
    method === "turn/completed" ||
    method === "turn/failed" ||
    method === "turn/cancelled" ||
    method === "turn/interrupted" ||
    method === "thread/closed" ||
    method === "thread/deleted" ||
    method === "thread/archived" ||
    method === "agents/turnDone" ||
    method === "claude/turnComplete" ||
    method === "claude/sessionClosed" ||
    method === "claude/sessionError" ||
    method === "sessions/completed" ||
    method === "sessions/failed" ||
    method === "sessions/cancelled"
  ) return "end";
  if (method === "claude/message") {
    const mType = msg?.params?.message?.type || msg?.params?.type;
    if (mType === "result") return "end";
  }
  if (method === "agent/event") {
    const eType = String(msg?.params?.type || msg?.params?.kind || "");
    if (eType === "turn_started" || eType === "started") return "start";
    if (eType === "turn_completed" || eType === "turn_failed" || eType === "turn_cancelled" || eType === "completed" || eType === "failed") return "end";
  }
  return null;
}

/**
 * 断连时可立即失败回收的反向 RPC：
 * - `selfBuild/*` 会替换/重启当前 Android 宿主进程或仅查询安装状态，若在断连后留在 pendingServerReqs，
 *   会使新版 APK 探测到 activeWork=true 形成 10 分钟级升级死锁；
 * - `toolchains/aptStatus` 仅为只读宿主环境探测，不应阻止跨版本升级。
 * 注意：仅在请求已投递给断开的旧客户端（req.delivered === true）时回收；未投递的延后安装请求仍保留等待重连。
 */
function isAutoEvictOnDisconnectServerReq(method) {
  return typeof method === "string" && (
    method.startsWith("selfBuild/") || method.startsWith("browser/") || method === "toolchains/aptStatus"
  );
}

function isSessionTerminationRequest(method) {
  return method === "sessions/delete" || method === "session/close" || method === "session/delete" || method === "agents/stop";
}

const CHANNELS = {
  "codex": {
    cmd: "/opt/galiais-codex/usr/lib/chatgpt/resources/codex",
    // Android 使用原生执行，覆盖沙箱默认值避免检查 bubblewrap，开启 ultrafast_mode 并默认关闭云端 codex_apps（用户仍可在控制中心显式开启）。
    args: ["-c", "sandbox_mode=\"danger-full-access\"", "-c", "thread_unload_delay_secs=0", "-c", "features.ultrafast_mode=true", "-c", "features.apps=false", "app-server", "--listen", "stdio://"],
  },
  "claude": {
    cmd: "/opt/galiais-codex/usr/lib/chatgpt/resources/node",
    args: ["/opt/galiais-codex/android/claude-host.mjs"],
  },
  "gateway": {
    cmd: "/opt/galiais-codex/usr/lib/chatgpt/resources/node",
    args: ["/opt/galiais-codex/android/provider-gateway.mjs"],
  },
  "agent-hub": {
    cmd: "/opt/galiais-codex/usr/lib/chatgpt/resources/node",
    args: ["/opt/galiais-codex/android/agent-hub.mjs"],
  },
  "mcp-pool": {
    cmd: "/opt/galiais-codex/usr/lib/chatgpt/resources/node",
    args: ["/opt/galiais-codex/android/mcp-pool-gateway.mjs"],
  },
  ...(process.env.GALIAIS_MUX_TEST_SCRIPT ? {
    "test": {cmd: process.execPath, args: [process.env.GALIAIS_MUX_TEST_SCRIPT]},
  } : {}),
};

const PROFILE_CHANNEL_RE = /^(codex|claude):((?:cx|cc|cl)_[a-z0-9_-]{1,29})$/;

function isValidChannel(channel) {
  if (Object.hasOwn(CHANNELS, channel)) return true;
  const match = PROFILE_CHANNEL_RE.exec(channel);
  return !!match && (match[1] === "codex" ? match[2].startsWith("cx_") : /^(cc|cl)_/.test(match[2]));
}

function safeChannelFileKey(channel) {
  return String(channel || "").replace(/[^a-zA-Z0-9._-]/g, "-");
}

function sockPathFor(channel) {
  if (!isValidChannel(channel)) throw new Error(`Unsupported mux channel: ${channel}`);
  const key = safeChannelFileKey(channel);
  if (process.platform === "win32") return `\\\\.\\pipe\\galiais-mux-${process.pid === Number(process.env.GALIAIS_MUX_OWNER_PID) ? process.pid : (process.env.GALIAIS_MUX_PIPE_TAG || "default")}-${key}`;
  return path.join(MUX_DIR, `${key}.sock`);
}

function metaPathFor(channel, ext) {
  return path.join(MUX_DIR, `${safeChannelFileKey(channel)}.${ext}`);
}

function canConnect(sockPath) {
  return new Promise((resolve, reject) => {
    const s = net.createConnection(sockPath);
    const done = (ok, error) => {
      s.removeAllListeners();
      s.destroy();
      if (error) reject(error); else resolve(ok);
    };
    s.once("connect", () => done(true));
    s.once("error", error => done(false, ["ENOENT", "ECONNREFUSED"].includes(error.code) ? null : error));
    s.setTimeout(1200, () => done(false, new Error("连接后台引擎超时，未替换现有进程")));
  });
}

async function resolveCodexBinaryWithFallback() {
  const inst = await resolveCliInstallation("codex");
  if (!inst.version) throw new Error("请先安装 Codex");
  try {
    fs.accessSync(inst.binary, fs.constants.X_OK);
    return inst.binary;
  } catch {
    if (!inst.bundled) {
      const fallback = bundledCliInstallation("codex");
      if (!fallback.bundled) throw new Error("Codex 启动失败，请检查安装");
      return fallback.binary;
    }
    return inst.binary;
  }
}

async function resolveCodexChannelSpec() {
  const envId = String(process.env.GALIAIS_CODEX_REMOTE_ENDPOINT || "").trim();
  const snapshot = await new RemoteEndpointStore().list({includeSecrets: false});
  const id = envId || snapshot.activeByEngine?.codex;
  if (!id && !snapshot.tampered) return {...CHANNELS.codex, cmd: await resolveCodexBinaryWithFallback()};
  const ep = snapshot.endpoints.find(e => e.id === id && e.engine === "codex");
  if (!snapshot.verified || snapshot.tampered || !ep) throw new Error("Codex 桌面连接无效，请检查连接设置");
  const bridge = path.join(path.dirname(fileURLToPath(import.meta.url)), "native-remote-bridges.mjs");
  if (!fs.existsSync(bridge)) throw new Error("未安装 Codex 桌面连接组件");
  return {
    cmd: process.execPath,
    args: [bridge, "--stdio-codex-endpoint", id, ...(envId ? [] : [String(ep.updatedAt)])],
    desktop: {id, updatedAt: ep.updatedAt},
  };
}

export async function acquireStartupLock(lockPath, timeoutMs = 8000) {
  const dir = fs.statSync(path.dirname(lockPath), {bigint: true});
  const id = createHash("sha256").update([dir.dev, dir.ino, path.basename(lockPath)].join("/")).digest("hex");
  const address = "\0galiais-mux-" + id;
  const deadline = Date.now() + timeoutMs;
  while (true) {
    const lock = net.createServer(socket => socket.destroy());
    try {
      await new Promise((resolve, reject) => lock.once("error", reject).listen(address, resolve));
      return () => { if (lock.listening) lock.close(); };
    } catch (err) {
      if (err.code !== "EADDRINUSE") throw err;
      if (Date.now() >= deadline) return null;
      await new Promise(resolve => setTimeout(resolve, 80));
    }
  }
}

async function resolveChannelSpec(channel) {
  if (channel === "codex") return {...(await resolveCodexChannelSpec()), controlAgentId: "codex"};
  if (Object.hasOwn(CHANNELS, channel)) return CHANNELS[channel];
  const m = PROFILE_CHANNEL_RE.exec(String(channel || ""));
  if (!m || !isValidChannel(channel)) throw new Error(`Unsupported mux channel: ${channel}`);
  const [, baseEngine, profileId] = m;
  const profilesRoot = process.env.GALIAIS_PROFILES_ROOT || "/opt/galiais-profiles";
  const profileRoot = path.join(profilesRoot, profileId);
  if (fs.realpathSync(profileRoot) !== profileRoot) throw new Error("分身目录无效");
  const directory = name => {
    const dir = path.join(profileRoot, name);
    try { fs.mkdirSync(dir, {mode: 0o700}); }
    catch (err) { if (err.code !== "EEXIST") throw err; }
    if (!fs.lstatSync(dir).isDirectory()) throw new Error("分身配置目录无效");
    return dir;
  };
  if (baseEngine === "codex") {
    const baseSpec = {...CHANNELS.codex, cmd: await resolveCodexBinaryWithFallback()};
    const codexHome = directory("codex");
    const virtualHome = directory("home");
    return {...baseSpec, controlAgentId: profileId, extraEnv: {CODEX_HOME: codexHome, HOME: virtualHome, GALIAIS_PROFILE_ID: profileId, GALIAIS_PROFILE_ROOT: profileRoot}};
  }
  const claudeConfigDir = directory("claude");
  return {...CHANNELS.claude, controlAgentId: profileId, extraEnv: {CLAUDE_CONFIG_DIR: claudeConfigDir, GALIAIS_PROFILE_ID: profileId, GALIAIS_PROFILE_ROOT: profileRoot}};
}

async function runDaemon(channel) {
  const spec = await resolveChannelSpec(channel);
  const sockPath = sockPathFor(channel);
  const stderrFile = metaPathFor(channel, "stderr");
  const lockPath = metaPathFor(channel, "start.lock");
  fs.mkdirSync(MUX_DIR, {recursive: true, mode: 0o700});
  const releaseStartupLock = await acquireStartupLock(lockPath);
  if (!releaseStartupLock) {
    if (await canConnect(sockPath).catch(() => false)) process.exit(0);
    process.stderr.write(`等待 ${channel} 启动锁超时\n`);
    process.exit(1);
  }
  if (await canConnect(sockPath)) {
    releaseStartupLock();
    process.exit(0);
  }
  try { fs.unlinkSync(sockPath); } catch {}
  try { fs.unlinkSync(stderrFile); } catch {}

  const cwd = fs.existsSync(path.join(HOME, "workspace")) ? path.join(HOME, "workspace") : process.cwd();
  const cliPath = [...await cliPathDirectories(), process.env.PATH || ""].join(":");
  const netCfg = await readDownloadNetwork(HOME).catch(() => null);
  const netEnv = netCfg ? downloadEnvironment(netCfg, process.env) : {};
  const childEnv = {...process.env, ...netEnv, ...(spec.extraEnv || {}), PATH: cliPath, DISABLE_AUTOUPDATER: "1"};
  for (const [k, v] of Object.entries(childEnv)) {
    if (v === undefined) delete childEnv[k];
  }

  const supportsClientState = channel === "agent-hub" || channel === "claude" || channel.startsWith("claude:") || channel === "gateway" ||
    (channel === "test" && process.env.GALIAIS_MUX_TEST_CLIENT_STATE === "1");
  let child = null;
  let childRl = null;
  let terminating = false;
  let respawnTimer = null;
  let crashTimes = [];
  let activeClient = null;
  let initReqId = null;
  let cachedInitRequest = null;
  let silentReinitId = null;
  let reinitTimer = null;
  let recovering = false;
  let lastCrashCode = null;
  let lastCrashSignal = null;
  const queuedInitWaiters = [];
  let cachedInitResult = null;
  let gatewayEndpoint = null;
  let gatewayProviders = null;
  const gatewaySyncRequests = new Map();
  let keepAlive = true;
  let screenOff = false;
  let appForeground = true;
  let activeTurn = false;
  let stdoutPausedForClient = false;
  let clientPausedForStdin = false;
  const activeSessions = new Map();
  const workRequests = new Map();
  const closeRequests = new Map();
  let guardLockActive = false;
  let lastGuardRenewAt = 0;
  let orphanTimer = null;
  let ringBytes = 0;
  const ring = []; // JSON strings buffered while client is detached
  const pendingServerReqs = new Map();
  const replay = new MuxReplay(MUX_DIR);
  let confirmedDelivery = false;

  function pumpReplay() {
    if (!activeClient || !confirmedDelivery || recovering || !cachedInitResult) return;
    try {
      replay.pump(line => sendClient(activeClient, line));
    } catch {
      sendClient(activeClient, JSON.stringify({method:"galiais/replayGap",params:{channel}}));
    }
  }

  function replayRequests(socket) {
    for (const [key, req] of pendingServerReqs) {
      if (req.delivered && !mayRedeliver(req.method)) {
        if (sendToChild(JSON.stringify({id:req.id, error:{code:-32009,
          message:"宿主连接中断，操作结果未知。请核对状态，勿重复执行。"}}))) pendingServerReqs.delete(key);
        continue;
      }
      if (sendClient(socket, req.line)) req.delivered = true;
    }
  }

  function taskScope(msg, signal) {
    const method = typeof msg?.method === "string" ? msg.method : "";
    if (method === "selfBuild/build" || method === "selfBuild/buildAndApply" || method === "toolchain/install") {
      return null;
    }
    const p = msg.params || {};
    const session = p.threadId || p.sessionId || p.session_id;
    if (session) return `${p.agentId || channel}:${session}`;
    return signal ? `${p.agentId || channel}:default` : null;
  }

  function trackWork(msg, direction) {
    const signal = classifyTurnSignal(msg, direction);
    const scope = taskScope(msg, signal);
    const turnId = String(msg.params?.turnId || msg.params?.turn?.id || "");
    if (direction === "in" && Object.hasOwn(msg, "id") && isSessionTerminationRequest(msg.method)) {
      closeRequests.set(String(msg.id), {
        method: msg.method,
        scope,
        agentId: typeof msg.params?.agentId === "string" ? msg.params.agentId : "",
      });
    }
    if (signal === "start") {
      const hadPrior = Boolean(scope && activeSessions.has(scope));
      if (scope) activeSessions.set(scope, turnId || activeSessions.get(scope) || "");
      if (direction === "in" && Object.hasOwn(msg, "id")) {
        workRequests.set(String(msg.id), {scope, hadPrior});
      }
    } else if (signal === "end") {
      if (scope) {
        if (!turnId || !activeSessions.get(scope) || activeSessions.get(scope) === turnId) {
          activeSessions.delete(scope);
        }
        const defaultScope = `${msg.params?.agentId || channel}:default`;
        if (scope.endsWith(":default") && activeSessions.size === 1) {
          activeSessions.clear();
        } else if (activeSessions.has(defaultScope) && activeSessions.size === 1) {
          activeSessions.delete(defaultScope);
        }
      }
    }
    if (direction === "out" && !msg.method && Object.hasOwn(msg, "id")) {
      const requestId = String(msg.id);
      const workEntry = workRequests.get(requestId);
      if (workEntry) {
        const {scope: requestScope, hadPrior} = workEntry;
        if (msg.error && requestScope && (!hadPrior || activeSessions.get(requestScope) === "")) {
          activeSessions.delete(requestScope);
        } else if (!msg.error && requestScope && msg.result && typeof msg.result === "object" &&
            msg.result.accepted !== true && typeof msg.result.stopReason === "string" && msg.result.stopReason.length > 0) {
          activeSessions.delete(requestScope);
        }
        workRequests.delete(requestId);
      }
      const closeEntry = closeRequests.get(requestId);
      if (closeEntry) {
        closeRequests.delete(requestId);
        if (!msg.error) {
          if (closeEntry.method === "agents/stop" && closeEntry.agentId) {
            const prefix = `${closeEntry.agentId}:`;
            for (const key of [...activeSessions.keys()]) {
              if (key.startsWith(prefix)) activeSessions.delete(key);
            }
          } else if (closeEntry.method === "session/close") {
            if (msg.result?.closed === true && closeEntry.scope) activeSessions.delete(closeEntry.scope);
          } else if (closeEntry.scope) {
            activeSessions.delete(closeEntry.scope);
          }
        }
      }
    }
    const wasBusy = activeTurn;
    activeTurn = activeSessions.size > 0 || workRequests.size > 0;
    if (wasBusy !== activeTurn && !activeClient) scheduleOrphanStop();
    syncGuardWakeLock();
  }

  function clearWork() {
    activeSessions.clear();
    workRequests.clear();
    closeRequests.clear();
    activeTurn = false;
    syncGuardWakeLock();
  }

  function publishNotice(method, params) {
    const line = JSON.stringify({method, params: {channel, ...params}});
    if (!sendClient(activeClient, line)) pushRing(line);
  }

  function signalChild(signal) {
    const cur = child;
    if (!cur?.pid) return;
    try {
      if (process.platform === "win32") cur.kill(signal);
      else process.kill(-cur.pid, signal);
    } catch (error) { if (error.code !== "ESRCH") process.stderr.write(`停止 ${channel} 子进程失败：${error.message}\n`); }
  }

  function resumeChildStdout() {
    if (!stdoutPausedForClient) return;
    stdoutPausedForClient = false;
    try { childRl?.resume?.(); } catch {}
    try { child?.stdout?.resume?.(); } catch {}
  }

  function sendToChild(rawLine) {
    if (child?.stdin?.writable) {
      if (child.stdin.writableLength > MAX_CHILD_STDIN_BYTES) {
        process.stderr.write(`${channel} 子进程 stdin 写缓冲超过上限 ${MAX_CHILD_STDIN_BYTES} B，已拒绝过载帧\n`);
        return false;
      }
      try {
        const ok = child.stdin.write(rawLine + "\n");
        if (!ok && !clientPausedForStdin && activeClient && !activeClient.destroyed) {
          clientPausedForStdin = true;
          const sock = activeClient;
          try { sock.pause(); } catch {}
          child.stdin.once("drain", () => {
            clientPausedForStdin = false;
            if (!sock.destroyed) {
              try { sock.resume(); } catch {}
            }
          });
        }
        return true;
      } catch {}
    }
    return false;
  }

  function pushClientStateToBackend() {
    if (!supportsClientState || cachedInitResult === null) return;
    sendToChild(JSON.stringify({
      method: "galiais/clientState",
      params: {attached: Boolean(activeClient), screenOff: Boolean(screenOff), appForeground: Boolean(appForeground)},
    }));
  }

  /**
   * 低耗能按需内核 WakeLock 协同：
   * - 客户端已附着时由 Android 前台服务管理 WakeLock，此处不重复加锁；
   * - 客户端断开（杀后台/划卡）且存在活跃任务时，向 Root guard.ctl 申请有限租约内核 WakeLock；
   * - 任务结束、客户端重连或进程退出时立即释放，空闲期 0 WakeLock 真深睡。
   */
  function syncGuardWakeLock(forceRenew = false) {
    const needKernelLock = Boolean(activeTurn && !activeClient && !terminating);
    if (needKernelLock) {
      const now = Date.now();
      if (!guardLockActive || forceRenew || now - lastGuardRenewAt >= GUARD_RENEW_INTERVAL_MS) {
        if (notifyPowerGuard(`TURN_START ${channel} ${GUARD_TURN_TTL_SEC}`)) {
          guardLockActive = true;
          lastGuardRenewAt = now;
        }
      }
    } else if (guardLockActive) {
      notifyPowerGuard(`TURN_END ${channel}`);
      guardLockActive = false;
      lastGuardRenewAt = 0;
    }
  }

  function scheduleOrphanStop() {
    clearTimeout(orphanTimer);
    if (keepAlive || activeClient) return;
    // A disconnected task gets a bounded grace period even with idle keep-alive disabled.
    const grace = activeTurn || pendingServerReqs.size || replay.size ? 180_000 : 10_000;
    orphanTimer = setTimeout(() => process.kill(process.pid, "SIGTERM"), grace);
  }

  function pushRing(line) {
    const bytes = Buffer.byteLength(line);
    if (bytes > MAX_RING_BYTES) return;
    while (ring.length >= MAX_RING_ITEMS || ringBytes + bytes > MAX_RING_BYTES) {
      const dropped = ring.shift();
      if (dropped) ringBytes -= Buffer.byteLength(dropped);
    }
    ring.push(line);
    ringBytes += bytes;
  }

  function sendClient(socket, line) {
    if (!socket || socket.destroyed || !socket.writable) return false;
    if (socket.writableLength > MAX_CLIENT_WRITE_BYTES) {
      process.stderr.write(`${channel} 客户端 socket 写缓冲超过上限 ${MAX_CLIENT_WRITE_BYTES} B，已断开慢连接保护内存\n`);
      try { socket.destroy(); } catch {}
      resumeChildStdout();
      return false;
    }
    try {
      const ok = socket.write(line + "\n");
      // write(false) 表示数据已进入写队列（严禁重复写入 ring），此时暂停子进程 stdout 施加背压直至 drain。
      if (!ok && socket === activeClient && !stdoutPausedForClient && child?.stdout) {
        stdoutPausedForClient = true;
        try { childRl?.pause?.(); } catch {}
        try { child.stdout.pause(); } catch {}
        socket.once("drain", resumeChildStdout);
      }
      return true;
    } catch {
      return false;
    }
  }

  let stderrTail = "";
  let stderrDirty = false;
  let stderrFlushTimer = null;
  function flushStderrTail() {
    if (stderrFlushTimer) {
      clearTimeout(stderrFlushTimer);
      stderrFlushTimer = null;
    }
    if (!stderrDirty) return;
    stderrDirty = false;
    const trimmed = stderrTail.trim();
    if (!trimmed) return;
    try { fs.writeFileSync(stderrFile, trimmed, {mode: 0o600}); } catch {}
  }
  function persistStderrTail(extra = "", immediate = false) {
    if (extra) {
      stderrTail = (stderrTail + extra).slice(-4096);
      stderrDirty = true;
    }
    if (immediate) {
      flushStderrTail();
      return;
    }
    if (stderrDirty && !stderrFlushTimer) {
      stderrFlushTimer = setTimeout(flushStderrTail, 250);
      stderrFlushTimer.unref?.();
    }
  }

  async function spawnBackendChild(isAutoHeal = false) {
    let effectiveArgs = Array.isArray(spec.args) ? [...spec.args] : [];
    const effectiveEnv = {...childEnv};
    if (spec.controlAgentId && effectiveArgs.includes("app-server")) {
      // Capture before the first config/batchWrite, including on automatic recovery.
      try {
        const {createAgentConfigStore} = await import("./agent-config.mjs");
        await createAgentConfigStore(HOME).recordCodexLaunch(spec.controlAgentId);
      } catch {
        // A broken settings file must not prevent the CLI from starting or reuse an old baseline.
        try { fs.unlinkSync(metaPathFor(channel, "revision")); } catch {}
        process.stderr.write("无法记录 Codex 启动配置摘要，将从首次检查开始核对\n");
      }
      if (terminating) return;
    }
    if (spec.controlAgentId && !spec.desktop) {
      const ctrl = readLaunchControlSync(spec.controlAgentId, {home: HOME});
      if (effectiveArgs.includes("app-server")) {
        effectiveArgs = buildCodexLaunchArgs(effectiveArgs, ctrl);
      }
      applyRuntimeEnvOverrides(effectiveEnv, ctrl);
      Object.assign(effectiveEnv, spec.extraEnv);
    }
    const proc = spawn(spec.cmd, effectiveArgs, {
      cwd,
      env: effectiveEnv,
      stdio: ["pipe", "pipe", "pipe"],
      detached: process.platform !== "win32",
    });
    child = proc;
    if (proc.pid) notifyPowerGuard(`HARDEN ${proc.pid}`);

    const rl = createInterface({input: proc.stdout, crlfDelay: Infinity});
    childRl = rl;
    rl.on("line", line => {
      if (child !== proc || !line.trim()) return;
      let msg;
      try { msg = JSON.parse(line); } catch { return; }

      // 新进程握手完成后再发布恢复状态，初始化信息必须同步给客户端。
      if (silentReinitId !== null && msg.id === silentReinitId) {
        silentReinitId = null;
        clearTimeout(reinitTimer);
        if (msg.result) {
          cachedInitResult = {...msg.result, galiaisDesktop: spec.desktop || null, galiaisGeneration: `${proc.pid}-${Date.now()}`};
          if (channel === "gateway") gatewayEndpoint = {port: msg.result.port, token: msg.result.token};
          sendToChild(JSON.stringify({method: "initialized", params: {}}));
          pushClientStateToBackend();
          recovering = false;
          while (queuedInitWaiters.length > 0) {
            const waiter = queuedInitWaiters.shift();
            sendClient(waiter.socket, JSON.stringify({id: waiter.id, result: cachedInitResult}));
          }
          if (activeClient && !activeClient.destroyed) {
            while (ring.length > 0) {
              const buffered = ring.shift();
              ringBytes -= Buffer.byteLength(buffered);
              sendClient(activeClient, buffered);
            }
          }
          pumpReplay();
          publishNotice("galiais/daemonRecovered", {code: lastCrashCode, signal: lastCrashSignal, info: cachedInitResult});
        } else {
          persistStderrTail("后端恢复握手失败\n", true);
          signalChild("SIGKILL");
        }
        return;
      }

      // 缓存首次 initialize 握手响应，并唤醒并发等待的初始化请求（含失败响应清理，防 initReqId 永久卡死）
      let justCompletedInit = false;
      if (initReqId !== null && msg.id === initReqId) {
        initReqId = null;
        if (msg.result !== undefined) {
          justCompletedInit = true;
          cachedInitResult = {...msg.result, galiaisDesktop: spec.desktop || null, galiaisGeneration: `${proc.pid}-${Date.now()}`};
          if (channel === "gateway") gatewayEndpoint = {port: msg.result.port, token: msg.result.token};
          line = JSON.stringify({...msg, result: cachedInitResult});
          sendToChild(JSON.stringify({method: "initialized", params: {}}));
          while (queuedInitWaiters.length > 0) {
            const waiter = queuedInitWaiters.shift();
            sendClient(waiter.socket, JSON.stringify({jsonrpc: "2.0", id: waiter.id, result: cachedInitResult}));
          }
          pushClientStateToBackend();
        } else if (msg.error !== undefined) {
          while (queuedInitWaiters.length > 0) {
            const waiter = queuedInitWaiters.shift();
            sendClient(waiter.socket, JSON.stringify({jsonrpc: "2.0", id: waiter.id, error: msg.error}));
          }
        }
      }

      if (!msg.method && Object.hasOwn(msg, "id")) {
        const config = gatewaySyncRequests.get(String(msg.id));
        if (config && !msg.error) gatewayProviders = config;
        gatewaySyncRequests.delete(String(msg.id));
      }
      trackWork(msg, "out");
      const guardedLine = guardOversizedRpcLine(line, msg);
      if (guardedLine === null) {
        persistStderrTail(`已丢弃超限通知帧 (${msg.method || "unknown"}, ${Buffer.byteLength(line)} B)\n`);
        return;
      }
      if (guardedLine !== line) {
        persistStderrTail(`已拦截或压缩超限响应帧 (id=${String(msg.id)}, ${Buffer.byteLength(line)} B -> ${Buffer.byteLength(guardedLine)} B)\n`);
        line = guardedLine;
      }

      // 跟踪未决反向审批请求，以便重连客户端仍能收到并处理
      if (Object.hasOwn(msg, "id") && typeof msg.method === "string") {
        const key = String(msg.id);
        if (pendingServerReqs.has(key)) return;
        const req = {id:msg.id, method:msg.method, line, delivered:false};
        pendingServerReqs.set(key, req);
        req.delivered = sendClient(activeClient, line);
        return;
      } else if (msg.method === "serverRequest/resolved" && msg.params?.requestId !== undefined) {
        pendingServerReqs.delete(String(msg.params.requestId));
      } else if (msg.method === "galiais/requestResolved" && msg.params?.id !== undefined) {
        pendingServerReqs.delete(String(msg.params.id));
      }

      if (confirmedDelivery && !Object.hasOwn(msg, "id") && typeof msg.method === "string" &&
          !["pty/output","tcp/data","tcp/closed"].includes(msg.method) &&
          (!activeClient || replay.size || classifyTurnSignal(msg, "out") === "end")) {
        try { if (!replay.append(line, !activeClient)) replay.markGap(channel); } catch { replay.markGap(channel); }
        pumpReplay();
        return;
      }
      if (!sendClient(activeClient, line)) {
        // 无活跃客户端时仅缓存通知流（反向审批已独立保存在 pendingServerReqs）
        if (!Object.hasOwn(msg, "id") && typeof msg.method === "string") {
          if (confirmedDelivery && !["pty/output","tcp/data","tcp/closed"].includes(msg.method)) {
            try { if (!replay.append(line, true)) replay.markGap(channel); } catch { replay.markGap(channel); }
          } else pushRing(line);
        }
      }
      if (msg.id !== undefined && msg.result !== undefined && initReqId === null && replay.size) pumpReplay();
      if (justCompletedInit && activeClient && !activeClient.destroyed && pendingServerReqs.size > 0) {
        replayRequests(activeClient);
      }
    });

    proc.stderr.on("data", chunk => {
      if (child !== proc) return;
      const text = chunk.toString("utf8");
      persistStderrTail(text);
      if (text.includes("No usable sandbox")) {
        const warn = JSON.stringify({method: "galiais/platformWarning", params: {channel, message: "引擎仍要求当前设备不支持的沙箱，请检查引擎配置"}});
        if (!sendClient(activeClient, warn)) pushRing(warn);
      }
    });

    proc.once("exit", (code, signal) => {
      if (child !== proc) return;
      persistStderrTail("", true);
      try { rl.close(); } catch {}
      signalChild("SIGKILL");
      child = null;
      clientPausedForStdin = false;
      if (activeClient && !activeClient.destroyed) { try { activeClient.resume(); } catch {} }
      const wasActiveTurn = activeTurn;
      clearWork();
      clearTimeout(reinitTimer);
      silentReinitId = null;

      // 仅在已完成首启握手、keepAlive 开启且非测试通道时执行有界退避自愈，避免首启崩溃吞错或死循环耗电
      const canAutoHeal = !terminating && keepAlive &&
        (channel !== "test" || process.env.GALIAIS_MUX_TEST_AUTO_HEAL === "1") &&
        (cachedInitResult !== null || recovering);
      if (canAutoHeal) {
        const now = Date.now();
        crashTimes = crashTimes.filter(t => now - t < AUTO_HEAL_WINDOW_MS);
        if (crashTimes.length < AUTO_HEAL_MAX_RESTARTS) {
          const delayMs = AUTO_HEAL_BACKOFFS_MS[Math.min(crashTimes.length, AUTO_HEAL_BACKOFFS_MS.length - 1)];
          crashTimes.push(now);
          pendingServerReqs.clear();
          gatewaySyncRequests.clear();
          recovering = true;
          cachedInitResult = null;
          lastCrashCode = code ?? null;
          lastCrashSignal = signal ?? null;
          publishNotice("galiais/daemonRestarting", {code: code ?? null, signal: signal ?? null, hadActiveTurn: wasActiveTurn, backoffMs: delayMs});
          clearTimeout(respawnTimer);
          respawnTimer = setTimeout(() => {
            respawnTimer = null;
            if (terminating) return;
            spawnBackendChild(true).catch(() => {
              cleanup();
              process.stderr.write(`无法恢复 ${channel} 后端进程\n`);
              process.exit(1);
            });
          }, delayMs);
          return;
        }
      }

      cleanup();
      process.exit(code ?? 1);
    });

    proc.once("error", error => {
      if (child !== proc) return;
      persistStderrTail(`无法启动 ${channel}：${error.message}\n`, true);
      clearWork();
      cleanup();
      process.stderr.write(`无法启动 ${channel}：${error.message}\n`);
      process.exit(1);
    });

    if (isAutoHeal && cachedInitRequest) {
      silentReinitId = `galiais-reinit-${Date.now()}`;
      const reinitPacket = {...cachedInitRequest, id: silentReinitId};
      if (channel === "gateway" && gatewayEndpoint) {
        reinitPacket.params = {...reinitPacket.params, galiaisRestoreGateway: {...gatewayEndpoint, config: gatewayProviders}};
      }
      sendToChild(JSON.stringify(reinitPacket));
      reinitTimer = setTimeout(() => {
        if (child === proc && silentReinitId !== null) signalChild("SIGKILL");
      }, 30_000);
    }
  }

  await spawnBackendChild(false);

  const server = net.createServer(socket => {
    const clientRl = createInterface({input: socket, crlfDelay: Infinity});

    clientRl.on("line", line => {
      if (!line.trim()) return;
      let msg;
      try { msg = JSON.parse(line); } catch {
        if (!socket.destroyed) socket.write('{"jsonrpc":"2.0","id":null,"error":{"code":-32700,"message":"Invalid JSON"}}\n');
        return;
      }

      // A detached client must not take over the session just to check for work.
      if (msg.method === "galiais/reloadState" && socket !== activeClient) {
        const activeWork = Boolean(activeTurn || pendingServerReqs.size > 0 || recovering || terminating);
        const hasReplay = replay.size > 0;
        const hasClient = Boolean(activeClient);
        const busy = activeWork || hasReplay || hasClient;
        socket.end(JSON.stringify({pid: process.pid, channel, busy, activeWork, hasReplay, hasClient}) + "\n");
        return;
      }
      // 连通性探测不接管会话；只有正式握手才能替换当前客户端。
      if (msg.method === "initialize" && Object.hasOwn(msg, "id")) {
        if (replay.size && msg.params?.galiaisReplay !== 1) {
          socket.end(JSON.stringify({id:msg.id,error:{code:-32008,message:"存在未确认事件，请使用支持恢复的客户端"}}) + "\n");
          return;
        }
        if (activeClient && activeClient !== socket && !activeClient.destroyed) activeClient.destroy();
        confirmedDelivery = msg.params?.galiaisReplay === 1;
        if (confirmedDelivery) {
          replay.reconnect(msg.params.galiaisWindow);
          delete msg.params.galiaisReplay;
          delete msg.params.galiaisWindow;
          line = JSON.stringify(msg);
        }
        activeClient = socket;
        clearTimeout(orphanTimer);
        if (typeof msg.params?.galiaisKeepAlive === "boolean") {
          keepAlive = msg.params.galiaisKeepAlive;
          delete msg.params.galiaisKeepAlive;
          line = JSON.stringify(msg);
        }
        cachedInitRequest = msg;
        syncGuardWakeLock();
        pushClientStateToBackend();
      } else if (activeClient !== socket) {
        return;
      }

      if (msg.method === "galiais/ack") {
        if (confirmedDelivery) { replay.ack(msg.params); pumpReplay(); }
        return;
      }

      if (msg.method === "galiais/keepAlive" && Object.hasOwn(msg, "id")) {
        if (typeof msg.params?.keep !== "boolean") {
          sendClient(socket, JSON.stringify({id: msg.id, error: {code: -32602, message: "Invalid keep-alive setting"}}));
          return;
        }
        keepAlive = msg.params.keep;
        scheduleOrphanStop();
        sendClient(socket, JSON.stringify({id: msg.id, result: {keepAlive}}));
        return;
      }

      if (msg.method === "galiais/powerState") {
        // App 汇总的是所有通道状态，不能用它覆盖本通道的任务集合。
        activeTurn = activeSessions.size > 0 || workRequests.size > 0;
        let stateChanged = false;
        if (typeof msg.params?.screenOff === "boolean" && screenOff !== msg.params.screenOff) {
          screenOff = msg.params.screenOff;
          stateChanged = true;
        }
        if (typeof msg.params?.appForeground === "boolean" && appForeground !== msg.params.appForeground) {
          appForeground = msg.params.appForeground;
          stateChanged = true;
        }
        if (stateChanged) {
          pushClientStateToBackend();
        }
        syncGuardWakeLock();
        if (Object.hasOwn(msg, "id")) {
          sendClient(socket, JSON.stringify({id: msg.id, result: {activeTurn, unconfirmed:replay.size, pendingRequests:pendingServerReqs.size, generation:cachedInitResult?.galiaisGeneration, screenOff, appForeground, guardLockActive}}));
        }
        return;
      }

      // 二次重连时直接复用已初始化引擎，避免重复 initialize 报错并冲刷断线期间积压通知
      if (msg.method === "initialize" && Object.hasOwn(msg, "id")) {
        if (recovering) {
          queuedInitWaiters.push({socket, id: msg.id});
          return;
        }
        if (cachedInitResult !== null) {
          sendClient(socket, JSON.stringify({jsonrpc: "2.0", id: msg.id, result: cachedInitResult}));
          while (ring.length > 0) {
            const buffered = ring.shift();
            ringBytes -= Buffer.byteLength(buffered);
            sendClient(socket, buffered);
          }
          pumpReplay();
          replayRequests(socket);
          return;
        }
        if (initReqId !== null) {
          queuedInitWaiters.push({socket, id: msg.id});
          return;
        }
        initReqId = msg.id;
      } else if (msg.method === "initialized" && cachedInitResult !== null) {
        return;
      }

      if (recovering) {
        if (Object.hasOwn(msg, "id") && msg.method) {
          sendClient(socket, JSON.stringify({id: msg.id, error: {code: -32001, message: "引擎正在恢复，请稍后重试；之前任务的执行结果需要核对"}}));
        }
        return;
      }
      if (channel === "codex" && msg.method && msg.params && Object.hasOwn(msg.params, "galiaisDesktop")) {
        const expected = msg.params.galiaisDesktop;
        if ((expected?.id || "") !== (spec.desktop?.id || "") || expected?.updatedAt !== spec.desktop?.updatedAt) {
          sendClient(socket, JSON.stringify({id: msg.id, error: {code: -32001, message: "Codex 连接已改变，请重新选择设备"}}));
          return;
        }
        delete msg.params.galiaisDesktop;
        line = JSON.stringify(msg);
      }
      trackWork(msg, "in");

      // 客户端回复了反向审批请求 -> 从未决表移除
      if (Object.hasOwn(msg, "id") && !Object.hasOwn(msg, "method")) {
        pendingServerReqs.delete(String(msg.id));
      }

      if (channel === "gateway" && msg.method === "providers/sync" && Object.hasOwn(msg, "id")) {
        gatewaySyncRequests.set(String(msg.id), msg.params);
      }
      if (!spec.desktop && (spec.controlAgentId === "codex" || spec.controlAgentId?.startsWith("cx_")) && (msg.method === "thread/start" || msg.method === "thread/resume" ||
          msg.method === "turn/start" || msg.method === "thread/settings/update")) {
        const ctrl = readLaunchControlSync(spec.controlAgentId, {home: HOME});
        const config = msg.params?.config;
        if (spec.controlAgentId.startsWith("cx_") && config && typeof config === "object") {
          for (const [key, value] of Object.entries(config)) {
            if (!/^model_providers\..+\.base_url$/.test(key) || typeof value !== "string") continue;
            if (/^http:\/\/127\.0\.0\.1:\d+\/(?:codex|openai-responses\/[a-z0-9_-]+(?:\/sid\/[^/]+)?)$/i.test(value)) {
              config[key] = value + "/profile/" + encodeURIComponent(spec.controlAgentId);
            }
          }
          line = JSON.stringify(msg);
        }
        if (ctrl.enabled) {
          const rewritten = applyCodexRpcOverrides(msg, ctrl, {
            home: HOME,
            gatewayEndpoint: readGatewayRuntimeSync(HOME),
            agentId: spec.controlAgentId,
          });
          line = JSON.stringify(rewritten);
        }
      }
      sendToChild(line);
    });

    const detach = () => {
      if (activeClient === socket) {
        activeClient = null;
        // 旧客户端因自更新/回滚/强杀断开时，立即回收已投递给旧宿主的 selfBuild/* 及只读探测反向请求，
        // 避免挂在 pendingServerReqs 中长达数分钟，导致新版启动被判定 activeWork=true 死锁。
        for (const [key, req] of pendingServerReqs) {
          if (req.delivered && isAutoEvictOnDisconnectServerReq(req.method)) {
            if (sendToChild(JSON.stringify({
              id: req.id,
              error: {code: -32009, message: req.method?.startsWith("browser/") ? "宿主连接已断开，内置浏览器请求已中止" : "宿主连接已断开，自更新或状态请求已中止"},
            }))) {
              pendingServerReqs.delete(key);
            }
          }
        }
        resumeChildStdout();
        clientPausedForStdin = false;
        scheduleOrphanStop();
        pushClientStateToBackend();
        syncGuardWakeLock(true);
        if (keepAlive && !terminating && !activeTurn) {
          notifyPowerGuard(`CLIENT_DETACHED ${channel}`);
        }
      }
    };
    socket.once("end", () => { detach(); try { socket.destroy(); } catch {} });
    socket.once("close", detach);
    socket.once("error", detach);
  });

  const cleanup = () => {
    releaseStartupLock();
    clearTimeout(orphanTimer);
    clearTimeout(respawnTimer);
    clearTimeout(reinitTimer);
    flushStderrTail();
    replay.close();
    clearWork();
    try { childRl?.close(); } catch {}
    try { server.close(); } catch {}
    // 旧进程退出时不能删除后来启动的同名通道。
    let ownsChannel = false;
    try { ownsChannel = fs.readFileSync(metaPathFor(channel, "pid"), "utf8").trim() === String(process.pid); } catch {}
    if (ownsChannel) {
      for (const file of [sockPath, ...["pid", "generation", "sha256", "revision"].map(ext => metaPathFor(channel, ext)), metaPathFor(channel, `generation.${process.pid}.next`)]) {
        try { fs.unlinkSync(file); } catch (error) { if (error.code !== "ENOENT") process.stderr.write(`清理 ${channel} 失败：${error.message}\n`); }
      }
    }
  };

  server.once("error", error => {
    releaseStartupLock();
    signalChild("SIGTERM");
    process.stderr.write(`无法监听 ${channel}：${error.message}\n`);
    process.exit(1);
  });

  server.listen(sockPath, () => {
    try {
      if (process.platform !== "win32") fs.chmodSync(sockPath, 0o600);
      fs.writeFileSync(metaPathFor(channel, "pid"), String(process.pid), {mode: 0o600});
      const generationFile = metaPathFor(channel, "generation");
      const pending = generationFile + `.${process.pid}.next`;
      fs.writeFileSync(pending, RUNTIME_GENERATION, {mode: 0o600});
      fs.renameSync(pending, generationFile);
      releaseStartupLock();
      notifyPowerGuard(`HARDEN ${process.pid}`);
    } catch (error) {
      cleanup();
      signalChild("SIGTERM");
      process.stderr.write(`无法记录 ${channel} 运行组件版本：${error.message}\n`);
      process.exit(1);
    }
  });

  for (const sig of ["SIGTERM", "SIGINT"]) {
    process.once(sig, () => {
      if (terminating) return;
      terminating = true;
      clearTimeout(orphanTimer);
      clearTimeout(respawnTimer);
      clearTimeout(reinitTimer);
      clearWork();
      try { server.close(); } catch {}
      signalChild("SIGTERM");
      if (!child) {
        cleanup();
        process.exit(0);
        return;
      }
      // 等子进程完全退出（或超时强杀）后再清理 sock/pid，避免并发重启产生双实例
      setTimeout(() => signalChild("SIGKILL"), 3500).unref();
      setTimeout(() => { cleanup(); process.exit(0); }, 4800).unref();
    });
  }
}

async function queryReloadStateRaw(sockPath, timeoutMs = 2000) {
  const socket = net.createConnection(sockPath);
  try {
    socket.setTimeout(timeoutMs, () => socket.destroy(new Error("未收到后台任务状态")));
    socket.write('{"method":"galiais/reloadState"}\n');
    let reply = "";
    for await (const chunk of socket) {
      reply += chunk;
      if (reply.length > 1024) throw new Error("后台状态无效");
      if (reply.includes("\n")) break;
    }
    if (!reply.trim()) throw new Error("后台状态响应为空");
    return JSON.parse(reply);
  } finally { socket.destroy(); }
}

function inspectDaemonPid(pid, channel) {
  let present = true;
  let isOurDaemon = true;
  try { process.kill(pid, 0); } catch (error) {
    if (error.code === "ESRCH") present = false;
    else if (error.code === "EPERM") isOurDaemon = false;
    else throw error;
  }
  if (present && isOurDaemon && process.platform === "linux") {
    try {
      const argv = fs.readFileSync(`/proc/${pid}/cmdline`, "utf8").split("\0");
      const entry = argv.indexOf("--daemon");
      if (!argv.some(arg => arg.endsWith("/guest-mux.mjs") || arg === "guest-mux.mjs") || entry < 0 || argv[entry + 1] !== channel) {
        isOurDaemon = false;
      }
    } catch {
      isOurDaemon = false;
    }
  }
  return {present, isOurDaemon};
}

async function detachedDaemonBusy(sockPath, channel, pid, {ignoreStaleReplay = false} = {}) {
  const state = await queryReloadStateRaw(sockPath, 2000);
  if (state.pid !== pid || state.channel !== channel || typeof state.busy !== "boolean") {
    throw new Error("无法核对后台进程身份");
  }
  if (ignoreStaleReplay && typeof state.activeWork === "boolean" && typeof state.hasClient === "boolean") {
    return state.activeWork || state.hasClient;
  }
  return state.busy;
}

async function probeChannelDaemon(channel) {
  if (!isValidChannel(channel)) throw new Error(`无效通道名：${channel}`);
  const sockPath = sockPathFor(channel);
  const pidFile = metaPathFor(channel, "pid");
  if (!fs.existsSync(sockPath)) {
    return {channel, status: "unavailable"};
  }
  let recordedPidDead = false;
  if (fs.existsSync(pidFile)) {
    const pid = Number(fs.readFileSync(pidFile, "utf8").trim());
    if (Number.isInteger(pid) && pid > 1) {
      try {
        const info = inspectDaemonPid(pid, channel);
        if (!info.present || !info.isOurDaemon) recordedPidDead = true;
      } catch {}
    }
  }
  try {
    const state = await queryReloadStateRaw(sockPath, 1500);
    if (state.channel !== channel || typeof state.busy !== "boolean" || !Number.isInteger(state.pid)) {
      return {channel, status: "unknown"};
    }
    let status;
    if (!state.busy) status = "idle";
    else if (typeof state.activeWork !== "boolean") status = "active_work";
    else if (state.activeWork) status = "active_work";
    else if (state.hasClient) status = "client_only";
    else status = "replay_only";
    return {
      channel,
      status,
      pid: state.pid,
      busy: state.busy,
      activeWork: typeof state.activeWork === "boolean" ? state.activeWork : undefined,
      hasReplay: typeof state.hasReplay === "boolean" ? state.hasReplay : undefined,
      hasClient: typeof state.hasClient === "boolean" ? state.hasClient : undefined,
    };
  } catch (error) {
    const code = error?.code || "";
    if (code === "ENOENT" || code === "ECONNREFUSED" || recordedPidDead) {
      return {channel, status: "unavailable", stale: recordedPidDead};
    }
    return {channel, status: "unknown", error: String(error?.message || error)};
  }
}

async function stopChannelDaemon(channel, onlyIdle = false, {ignoreStaleReplay = false} = {}) {
  const sockPath = sockPathFor(channel);
  const pidFile = metaPathFor(channel, "pid");
  const metaFiles = [sockPath, pidFile, metaPathFor(channel, "generation"), metaPathFor(channel, "sha256"), metaPathFor(channel, "revision")];
  const unlinkAll = () => {
    for (const file of metaFiles) {
      try { fs.unlinkSync(file); } catch (error) { if (error.code !== "ENOENT") throw error; }
    }
  };
  const socketAlive = await canConnect(sockPath);
  let pid = NaN;
  if (fs.existsSync(pidFile)) {
    pid = Number(fs.readFileSync(pidFile, "utf8").trim());
  }
  // 若 .pid 缺失或损坏但套接字仍存活，尝试经 reloadState 找回 PID 并通过 /proc/cmdline 严格核验身份。
  if ((!Number.isInteger(pid) || pid <= 1) && socketAlive) {
    const probed = await queryReloadStateRaw(sockPath, 1500).catch(() => null);
    if (probed && probed.channel === channel && Number.isInteger(probed.pid) && probed.pid > 1) {
      pid = probed.pid;
    }
  }
  if (!Number.isInteger(pid) || pid <= 1) {
    if (!socketAlive) { unlinkAll(); return; }
    throw new Error(`${channel} 缺少有效进程身份，未关闭`);
  }
  let {present, isOurDaemon} = inspectDaemonPid(pid, channel);
  if (!isOurDaemon) {
    if (!socketAlive) { unlinkAll(); return; }
    throw new Error(`${channel} 进程身份已变化，未发送信号`);
  }
  if (present && onlyIdle) {
    if (!socketAlive) throw new Error("无法确认后台进程是否空闲");
    if (await detachedDaemonBusy(sockPath, channel, pid, {ignoreStaleReplay})) return false;
  }
  if (present) {
    try { process.kill(pid, "SIGTERM"); } catch (e) { if (e.code !== "ESRCH") throw e; }
    for (let i = 0; i < 50 && present; i++) {
      await new Promise(resolve => setTimeout(resolve, 100));
      try { process.kill(pid, 0); } catch (error) {
        if (error.code === "ESRCH") present = false;
        else throw error;
      }
    }
    if (present) {
      try { process.kill(pid, "SIGKILL"); } catch (e) { if (e.code !== "ESRCH") throw e; }
      for (let i = 0; i < 15 && present; i++) {
        await new Promise(resolve => setTimeout(resolve, 100));
        try { process.kill(pid, 0); } catch (error) {
          if (error.code === "ESRCH") present = false;
          else throw error;
        }
      }
    }
    if (present) throw new Error(`${channel} 进程尚未退出，未确认停止`);
  }
  if (await canConnect(sockPath).catch(() => false)) throw new Error(`${channel} 仍在运行，未确认停止`);
  unlinkAll();
}

async function runProxy(channel) {
  const sockPath = sockPathFor(channel);
  fs.mkdirSync(MUX_DIR, {recursive: true, mode: 0o700});

  // 跨版本替换允许清理仅残留未确认重放（REPLAY_ONLY）的断连旧代，但仍严格保护活跃任务与在线客户端。
  if (RUNTIME_GENERATION && await canConnect(sockPath).catch(() => false)) {
    const generationFile = metaPathFor(channel, "generation");
    const generation = fs.existsSync(generationFile) ? fs.readFileSync(generationFile, "utf8") : "";
    if (generation !== RUNTIME_GENERATION) {
      if (await stopChannelDaemon(channel, true, {ignoreStaleReplay: true}) === false) {
        throw new Error("后台引擎仍有任务或在线连接，已保留原进程");
      }
    }
  }

  if (!(await canConnect(sockPath))) {
    const selfPath = fileURLToPath(import.meta.url);
    const cwd = fs.existsSync(path.join(HOME, "workspace")) ? path.join(HOME, "workspace") : process.cwd();
    // 部分旧版 Android 的 PRoot 环境无法通过 /proc/self/exe 读取 Node 路径。
    const daemon = spawn(process.execPath || CHANNELS.gateway.cmd, [selfPath, "--daemon", channel], {
      cwd,
      env: process.env,
      detached: true,
      stdio: "ignore",
    });
    let spawnError = null;
    let daemonExited = false;
    daemon.once("error", error => { spawnError = error; });
    daemon.once("exit", () => { daemonExited = true; });
    daemon.unref();

    let connected = false;
    const genFile = metaPathFor(channel, "generation");
    for (let i = 0; i < 60; i++) {
      await new Promise(r => setTimeout(r, 120));
      if (spawnError) throw spawnError;
      if (await canConnect(sockPath) && (!RUNTIME_GENERATION || fs.existsSync(genFile))) { connected = true; break; }
      if (daemonExited) break;
    }
    if (!connected) {
      let detail = "";
      try { detail = fs.readFileSync(metaPathFor(channel, "stderr"), "utf8").trim().slice(-500); } catch {}
      throw new Error(`无法启动常驻守护通道：${channel}${detail ? ` · ${detail.replace(/\s+/g, " ")}` : ""}`);
    }
  }

  if (RUNTIME_GENERATION) {
    const generationFile = metaPathFor(channel, "generation");
    const generation = fs.existsSync(generationFile) ? fs.readFileSync(generationFile, "utf8") : "";
    if (generation !== RUNTIME_GENERATION) {
      // 版本未切换常因新代守护进程启动失败；带上它的 stderr，用户与诊断都能看到根因。
      let detail = "";
      try { detail = fs.readFileSync(metaPathFor(channel, "stderr"), "utf8").trim().slice(-500); } catch {}
      throw new Error(`运行组件版本未能自动切换，请重试启动${detail ? ` · ${detail.replace(/\s+/g, " ")}` : ""}`);
    }
  }

  const sock = net.createConnection(sockPath);
  let receivedFromDaemon = false;
  sock.on("data", () => { receivedFromDaemon = true; });
  process.stdin.pipe(sock);
  sock.pipe(process.stdout);

  let reportedCrash = false;
  const reportCrashTail = () => {
    if (receivedFromDaemon || reportedCrash) return reportedCrash;
    try {
      const detail = fs.readFileSync(metaPathFor(channel, "stderr"), "utf8").trim().slice(-600);
      if (detail) {
        reportedCrash = true;
        process.stderr.write(`Mux daemon (${channel}) stderr: ${detail}\n`);
        return true;
      }
    } catch {}
    return false;
  };
  let finished = false;
  const initialPpid = process.ppid;
  const ppidTimer = process.platform === "linux" && initialPpid > 1
    ? setInterval(() => {
        if (process.ppid === 1 || process.ppid !== initialPpid) done(0);
      }, 1000)
    : null;
  ppidTimer?.unref();
  const done = (code = 0) => {
    if (finished) return;
    finished = true;
    if (ppidTimer) clearInterval(ppidTimer);
    try { sock.destroy(); } catch {}
    process.exit(code);
  };
  sock.once("end", () => done(reportCrashTail() ? 1 : 0));
  sock.once("close", () => done(reportCrashTail() ? 1 : 0));
  sock.once("error", err => {
    reportCrashTail();
    process.stderr.write(`Mux connection error (${channel}): ${err.message}\n`);
    done(1);
  });
  // 宿主进程退出/更新强杀时立即主动销毁套接字退出，严禁孤儿代理长期霸占 activeClient（CLIENT_ONLY 死锁）。
  for (const evt of ["end", "close", "error"]) process.stdin.once(evt, () => done(0));
  for (const evt of ["close", "error"]) process.stdout.once(evt, () => done(0));
  for (const sig of ["SIGTERM", "SIGINT", "SIGHUP"]) process.once(sig, () => done(0));
}

async function stopAllDaemons() {
  // Profile daemons outlive their UI connections, including across host restarts.
  const files = await fs.promises.readdir(MUX_DIR).catch(error => {
    if (error.code === "ENOENT") return [];
    throw error;
  });
  const profiles = new Set();
  for (const file of files) {
    const match = /^(codex|claude)-([a-z0-9_-]+)\.(?:pid|sock|generation|sha256|revision)$/.exec(file);
    if (!match) continue;
    const channel = match[1] + ":" + match[2];
    if (isValidChannel(channel)) profiles.add(channel);
  }
  const failures = [];
  await Promise.all([...profiles].map(async channel => {
    try { await stopChannelDaemon(channel); } catch (error) { failures.push(error.message); }
  }));
  for (const channel of ["agent-hub", "claude", "codex", "gateway", "mcp-pool"]) {
    try {
      await stopChannelDaemon(channel);
    } catch (error) { failures.push(error.message); }
  }
  if (failures.length) throw new Error(failures.join("；"));
}

if (process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const args = process.argv.slice(2);
  if (args[0] === "--stop-all") {
    stopAllDaemons().catch(error => { process.stderr.write(error.message + "\n"); process.exitCode = 1; });
  } else if (args[0] === "--stop" && args[1]) {
    const ch = args[1];
    stopChannelDaemon(ch).catch(error => { process.stderr.write(error.message + "\n"); process.exitCode = 1; });
  } else if (args[0] === "--stop-idle" && args[1]) {
    stopChannelDaemon(args[1], true).then(stopped => {
      if (stopped === false) process.stdout.write("busy\n");
    }).catch(error => { process.stderr.write(error.message + "\n"); process.exitCode = 1; });
  } else if (args[0] === "--stop-detached" && args[1]) {
    stopChannelDaemon(args[1], true, {ignoreStaleReplay: true}).then(stopped => {
      if (stopped === false) process.stdout.write("busy\n");
    }).catch(error => { process.stderr.write(error.message + "\n"); process.exitCode = 1; });
  } else if (args[0] === "--probe" && args[1]) {
    probeChannelDaemon(args[1]).then(result => {
      process.stdout.write(JSON.stringify(result) + "\n");
    }).catch(error => { process.stderr.write(error.message + "\n"); process.exitCode = 1; });
  } else if (args[0] === "--daemon") {
    installDaemonTelemetry("guest-mux");
    runDaemon(args[1]).catch(err => {
      process.stderr.write((err?.message || String(err)) + "\n");
      process.exit(1);
    });
  } else {
    runProxy(args[0]).catch(err => {
      process.stderr.write((err?.message || String(err)) + "\n");
      process.exit(1);
    });
  }
}
