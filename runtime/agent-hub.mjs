import {legacyName} from "./agent-migration.mjs";
import fs from "node:fs/promises";
import {existsSync, mkdirSync, watch as watchFileSync} from "node:fs";
import net from "node:net";
import path from "node:path";
import {createHash, randomBytes, randomUUID} from "node:crypto";
import {execFile} from "node:child_process";
import {promisify} from "node:util";
import {createInterface} from "node:readline";
import {normalizePlanStepStatus, parsePlanSteps, parsePlanChecklist, advancePlanFocus} from "./plan-progress.mjs";
import {adoptNativeTitleIntoRecord, applyIncomingSessionTitleUpdate, extractPromptTitlePreview, hasSettledSessionTitle, sanitizeSessionTitle, sessionTitle} from "./session-title-policy.mjs";
import {agyModelOptions} from "./agent-model-options.mjs";
import {derivedToolDiffBlocks, toolInputEchoTexts, toolInputObject, toolOutputTextWithoutEchoTexts} from "./tool-details.mjs";
import {
  unifiedGatewayModelSpecs,
  openCodeNativeModelEntry,
  ompModelLines,
  mergeOmpGatewayProvider,
} from "./unified-gateway-models.mjs";
import {createAgentConfigStore} from "./agent-config.mjs";
import {
  DEFAULT_GALIAIS_ARTIFACTS_PROMPT,
  resolveControlBaseEngine,
  readAgentControlProfileSync,
  readLaunchControlSync,
  computeAgentControlFingerprint,
  writeAgentControlProfile,
  resetAgentControlProfile,
  applyRuntimeEnvOverrides,
  hasActiveWireOverrides,
  buildAgySessionMeta,
  readCapturedWireSnapshot,
  clearCapturedWireSnapshot,
} from "./agent-control.mjs";
import {
  AcpDriver,
  computeStallTimeoutMs,
  normalizeAcpMetaToolName,
  isAcpMetaToolName,
  isAgyModelCatalogError,
  isHttp2OrStreamEofError,
  isSocketPermissionOrNetworkBlocked,
  isSoftNetworkReply,
  isSoftAgentErrorReply,
  isSyntheticInterruptMessageText,
  isSyntheticNonUserMessageText,
  isDuplicateErrorAgentText,
  stripSoftErrorPrefix,
  extractHttpStatusFromSoftError,
  splitTrailingSoftAgentError,
  isRetryableAcpError,
  formatAcpNetworkReason,
  parseAgyInternalRetryLine,
  deduplicateTimelineThoughts,
  DEFAULT_NETWORK_MAX_RETRIES,
  computeRetryDelayMs,
  filterDuplicateAcpMcpServers,
  buildAcpEmbeddedContextBlocks,
  computeUnifiedDiff,
  buildPerStepUsageRecords,
  captureFileCheckpoint,
} from "./acp-driver.mjs";
import {
  createNetworkWaiterRegistry,
  diagnoseAgyModelCatalogFailure,
  formatWaitDurationZh,
  waitRetryBackoffOrRecovery,
} from "./network-recovery.mjs";
import {CliBridgeDriver} from "./cli-bridge-driver.mjs";
import {PiRpcDriver, preparePiGatewayAgentDir} from "./pi-rpc-driver.mjs";
import {createDevToolsHub} from "./dev-tools-hub.mjs";
import {createDebugHub} from "./debug-hub.mjs";
import * as profileMgr from "./profile-manager.mjs";
import {workspaceExec, workspaceSearch} from "./workspace-service.mjs";
import {applyClaudeProviderEnv, createCliUpdater, resolveCliInstallation, bundledCliInstallation, cliPathDirectories} from "./cli-components.mjs";
import * as extSync from "./extension-sync.mjs";
import * as worktreeMgr from "./worktree-manager.mjs";
import * as envSsh from "./env-ssh-hub.mjs";
import {createComputerUseHub} from "./computer-use-hub.mjs";
import * as toolchainHub from "./toolchain-hub.mjs";
import * as projectDeps from "./project-deps-hub.mjs";
import * as usageLedger from "./usage-ledger.mjs";
import {historyWindow, historyResponse, readHistoryChunk} from "./session-history.mjs";
import {persistSessionImages, promptWithSessionImages, profileSessionDirectory} from "./session-images.mjs";
import {PluginKernel} from "./plugin-kernel.mjs";
import {startPluginControlServer} from "./host-control-server.mjs";
import {createSelfBuildService} from "./self-build-service.mjs";
import {createStudioOverrideService} from "./studio-overrides.mjs";
import {safeHttpsFetch} from "./plugin-broker.mjs";
import {createPluginMarket} from "./plugin-market.mjs";
import {MOBILE_HOST_REPLY_MS} from "./galiais-ctl-client.mjs";
import {createMobileAutomation, registerBuiltinHostPlugins} from "./plugin-builtins.mjs";
import {createColabCliBridge} from "./colab-cli-bridge.mjs";
import {normalizeDownloadNetwork, saveDownloadNetwork, downloadEnvironment, githubDownloadUrl, redactNetworkText} from "./download-network.mjs";
import {
  readOmpSessionContextUsage,
  readOpenCodeSessionContextUsage,
  reconcileSessionTelemetryToLedger,
} from "./session-telemetry.mjs";
import {
  RemoteEndpointStore,
  NativeRemoteControlDaemonManager,
  buildAntigravityRemoteSpawnSpec,
} from "./native-remote-bridges.mjs";
import {
  buildSessionLink,
  buildShortSessionLink,
  extractSessionLinks,
  listCrossEngineSessions,
  readCrossEngineSession,
  listAntigravitySubagents,
  readAntigravityNativeTranscript,
} from "./history-search.mjs";
import {resolveHarnessCapabilities, pruneUnstartableMcpServers} from "./agent-capabilities.mjs";
import {handleExtendedHubRpc, createHubAdaptiveController, closeSharedHubExtensions, stampTurnOrigin, markSessionCompacted, resetPromptInjectionState, prepareSessionPromptInjection, scheduleIdleMemoryDream, evaluateHubPreToolUse, buildPermissionDenyDecision, PreToolAction, createProcessStallGuard, getSharedSecurityEventLog} from "./hub-extensions.mjs";
import {
  AccountPoolStore,
  inspectLiveAgentCredential,
  isQuotaSnapshotValidForAccount,
  fetchAntigravityLiveQuotaAsync,
  fetchAntigravitySubscriptionTier,
  normalizeAccountTier,
  normalizeRateLimitWindow,
} from "./account-pool.mjs";
import {
  AgyHiddenModelRouter,
  AGY_HIDDEN_OFFICIAL_MODELS,
  AGY_HIDDEN_PLUGIN_ID,
} from "./agy-hidden-router.mjs";
import {
  getCachedAgyRawModels,
  setCachedAgyRawModels,
  missingNativeConversation,
  updateConfigOptionValues,
  thoughtConfigOption,
  normalizeAcpConfigOptions,
  modelsFromConfigOptions,
  agyConcreteModelCoversEffort,
  splitAgyModelEffort,
  groupAgyModelsList,
  resolveAgyConcreteModel,
  writeAgyCustomSettings,
  providerContextWindow,
  inferModelContextWindow, resolveNormalizedTotalInput, agyConversationArgs,
  createAgyStreamDriverClass, resolveAcpWireMode, effectiveSessionBypass, normalizeAgySessionMode, resolveSetModeTransition, extractAgyTurnUsage, computeAgyStepDelta, enrichAgyUsageUpdate,
} from "./agy-stream-driver.mjs";
import {installDaemonTelemetry} from "./credential-redactor.mjs";
import {createOpsRpcDispatcher} from "./hub-rpc-ops.mjs";
import {
  signalInstaller,
  stripAnsi,
  parseOpenCodeConfigContent,
  sessionCwdGuidance,
  createHubCliInstallerAndAuth,
} from "./hub-cli-installer.mjs";

const execFileAsync = promisify(execFile);
const HOME = process.env.HOME || "/home/agent";
installDaemonTelemetry("agent-hub", {home: HOME});
const agentConfigStore = createAgentConfigStore(HOME, {loadClaudeManaged:extSync.loadMcpServersForClaude});
const debugHub = createDebugHub({home: HOME});
const computerUseHub = createComputerUseHub({
  home: HOME,
  onNotify: (method, params) => notify(method, params),
  onApproveHighRisk: req => askClient("computerUse/approveHighRisk", req),
});
const SESSIONS_ROOT = path.join(HOME, ".galiais", "agent-sessions");
const NPM_PREFIX = path.join(HOME, ".galiais", "npm-global");
const NPM_CACHE = path.join(HOME, ".galiais", "npm-cache");
const EXTRA_BINS = [
  path.dirname(process.execPath),
  path.join(HOME, ".local", "bin"),
  path.join(NPM_PREFIX, "bin"),
  "/opt/galiais-codex/usr/lib/chatgpt/resources",
  "/usr/local/bin",
  "/usr/bin",
  "/bin",
];
// 给 Antigravity 内置 prompt_cache_keep_alive 留足空闲窗口，避免 10 分钟过早休眠强杀导致服务端缓存冷重建
const IDLE_HIBERNATE_MS = 30 * 60 * 1000;
const MAXIMUM_FRAME = 8 * 1024 * 1024 - 1024;
const SESSION_MUTATIONS = new Set(["sessions/prompt", "sessions/revertBefore", "sessions/delete", "sessions/rename", "sessions/setModel", "sessions/setMode", "sessions/setBypass", "sessions/setConfigOption", "sessions/setProvider"]);
const NPM_PACKAGE = /^(?:@[a-z0-9][a-z0-9._-]*\/)?[a-z0-9][a-z0-9._-]*(?:@[a-zA-Z0-9._~^+*-]+)?$/;

// npm uninstall matches a pinned spec against installed versions and silently
// reports "up to date" when it does not match, leaving the package and its
// binaries behind. Uninstall must always target the bare package name.
function npmPackageName(spec) {
  const raw = String(spec || "").trim();
  const at = raw.indexOf("@", raw.startsWith("@") ? 1 : 0);
  return at > 0 ? raw.slice(0, at) : raw;
}

if (typeof process.getuid === "function" && process.getuid() === 0) throw new Error("Agent Hub must not run as root");

let initialized = false;
let closing = false;
let gatewayConfig = {port: 0, token: ""};
let networkConfig = normalizeDownloadNetwork();
async function resolveAntigravityWithFallback() {
  const inst = await resolveCliInstallation("antigravity");
  if (inst.bundled || !inst.version) return inst;
  try {
    await execFileAsync(inst.binary, ["--version"], {timeout: 15_000, maxBuffer: 65_536});
    return inst;
  } catch (err) {
    const fallback = bundledCliInstallation("antigravity");
    if (!fallback.bundled) return {...fallback, warning: "Antigravity 启动检查失败，请重新安装"};
    return {...fallback, warning: `已更新的 Antigravity CLI · ${inst.version} 自检失败，已自动回退至内置版本 · ${fallback.version}：${err?.message || err}`};
  }
}

let antigravityInstallation = await resolveAntigravityWithFallback();
let CLI_DIRECTORIES = await cliPathDirectories();

async function hotReloadAntigravityCli() {
  const next = await resolveAntigravityWithFallback();
  if (!next.version || next.warning) throw new Error(next.warning || "Antigravity 未能启动");
  antigravityInstallation = next;
  CLI_DIRECTORIES = await cliPathDirectories();
  for (const [mid, m] of manifests.entries()) {
    if (!isAgyEngine(m)) continue;
    manifests.set(mid, {
      ...m,
      install: {...m.install, binaryPath: antigravityInstallation.binary},
      launch: {
        ...m.launch,
        command: antigravityInstallation.binary,
        authLoginCommand: "'" + antigravityInstallation.binary.replace(/'/g, "'\\''") + "' acp --login",
      },
    });
  }
  // 回收所有空闲的 Antigravity 驱动进程，使新版本无需重启整个运行环境即刻生效
  for (const [key, drv] of [...drivers.entries()]) {
    if (!isAgyEngine(drv.agentId)) continue;
    const busy = drv.activeProcs ? drv.activeProcs.size > 0 : (drv.pending && drv.pending.size > 0);
    if (!busy && !busySessions.has(key) && !activeTurns.has(key)) stopSessionDriver(key);
  }
  return await cliUpdater.markApplied("antigravity");
}
const cliUpdater = createCliUpdater({notify, getNetwork: () => networkConfig, baseEnv: () => baseEnv(null, null)});
let userGlobalEnv = {};
let userGlobalEnvError = null;
envSsh.setSshNotifier(notify);
const initialUserEnvReady = envSsh.loadEffectiveUserEnv().then(
  env => { userGlobalEnv = env; },
  error => { userGlobalEnvError = error; },
);
const manifests = new Map();       // agentId -> manifest JSON
let nextDriverGeneration = 0;
const drivers = new Map();         // 会话标识 -> 独立驱动，避免切换服务商或目录中断其他会话
const sessions = new Map();        // `${agentId}:${sessionId}` -> session state
const busySessions = new Map();
const preparingPrompts = new Map();
const activeTurns = new Map();
const completedHumanSessionsSinceDream = new Set();
const pluginDriverAborts = new Map(); // `${agentId}:${sessionId}` -> AbortController
let packageOperation = null;
const installationFailures = new Map();
const installationStates = new Map();
const authProcs = new Map();       // agentId -> {child, shimDir}
const sessionApiKeys = new Map();  // `${agentId}:${sessionId}` -> ephemeral API key (memory only)
const pendingClientReqs = new Map(); // reqId -> {resolve, reject}
let reverseSeq = 0;

function output(packet) {
  if (closing) return;
  const frame = JSON.stringify(packet) + "\n";
  if (Buffer.byteLength(frame) > MAXIMUM_FRAME || process.stdout.writableLength + Buffer.byteLength(frame) > 16 * 1024 * 1024) {
    throw new Error("Agent Hub transport output limit exceeded");
  }
  process.stdout.write(frame);
}

function notify(method, params) {
  try {
    output({method, params});
  } catch (err) {
    console.error(`[agent-hub] notify(${method}) skipped: ${err?.message || err}`);
  }
}

function defaultClientTimeoutMs(method, params) {
  if (method === "mobileUse/execute" && params?.action === "host") return MOBILE_HOST_REPLY_MS;
  const m = String(method || "");
  if (m === "browser/execute") return 65 * 1000; if (m === "toolchains/aptExec" || m === "selfBuild/installApk") return 10 * 60 * 1000;
  // 跨 Agent 委派子任务不设固定墙钟上限（0），生命周期由子任务完成、父会话取消/删除或连接关闭自然控制。
  if (m === "agent/delegate" || m.includes("delegate")) return 0;
  if (m.includes("permission") || m.includes("approve") || m.includes("elicitation") || m.includes("dialog")) {
    return 15 * 60 * 1000;
  }
  return 90 * 1000;
}

function askClient(method, params, timeoutMs = defaultClientTimeoutMs(method, params)) {
  if (pendingClientReqs.size >= 64) throw new Error("待处理审批过多，请先处理已有请求");
  const id = `hub-${++reverseSeq}`;
  return new Promise((resolve, reject) => {
    const finish = (error, result) => {
      if (!pendingClientReqs.delete(id)) return;
      if (timer) clearTimeout(timer);
      try { notify("galiais/requestResolved", {id}); } catch (transportError) { error ??= transportError; }
      if (error) reject(error); else resolve(result);
    };
    const timer = Number(timeoutMs) > 0
      ? setTimeout(() => finish(new Error(`宿主请求等待超时 · ${method}`)), Number(timeoutMs))
      : null;
    pendingClientReqs.set(id, {resolve: result => finish(null, result), reject: error => finish(error), params});
    try { output({id, method, params}); } catch (error) { finish(error); }
  });
}

function expandHome(raw) {
  if (typeof raw !== "string") return "";
  return raw.replaceAll("$HOME", HOME).replace(/^~(?=\/|$)/, HOME);
}

let networkConfigTail = Promise.resolve();

function updateNetworkConfig(raw) {
  const pending = networkConfigTail.then(async () => {
    const next = await saveDownloadNetwork(raw);
    networkConfig = next;
    return next;
  });
  networkConfigTail = pending.catch(() => {});
  return pending;
}

async function prepareInstallCurlHome(config) {
  if (!config.proxyUrl && config.proxyMode !== "none" && !config.preferIpv4) return null;
  await fs.mkdir(path.join(HOME, ".galiais"), {recursive: true});
  const curlHome = await fs.mkdtemp(path.join(HOME, ".galiais", "install-curl-"));
  try {
    const lines = [];
    const originalConfig = path.join(process.env.CURL_HOME || HOME, ".curlrc");
    try {
      if ((await fs.stat(originalConfig)).isFile()) lines.push(`config = ${JSON.stringify(originalConfig)}`);
    } catch (error) { if (error.code !== "ENOENT") throw error; }
    if (config.preferIpv4) lines.push("ipv4");
    if (config.proxyUrl || config.proxyMode === "none") lines.push(`proxy = ${JSON.stringify(config.proxyUrl)}`);
    await fs.writeFile(path.join(curlHome, ".curlrc"), lines.join("\n") + "\n", {mode: 0o600});
    return curlHome;
  } catch (error) {
    await fs.rm(curlHome, {recursive: true, force: true});
    throw error;
  }
}

function isAgyCloneId(id) {
  return typeof id === "string" && id !== "antigravity" && /^ag_[a-z0-9_-]+$/i.test(id);
}

function isPiCloneId(id) {
  return typeof id === "string" && id !== "pi" && /^pi_[a-z0-9_-]+$/i.test(id);
}

function isOpenCodeCloneId(id) {
  return typeof id === "string" && id !== "opencode2" && /^oc_[a-z0-9_-]+$/i.test(id);
}

function isOmpCloneId(id) {
  return typeof id === "string" && id !== "omp" && /^omp_[a-z0-9_-]+$/i.test(id);
}

function isAnyCloneId(id) {
  return isAgyCloneId(id) || isPiCloneId(id) || isOpenCodeCloneId(id) || isOmpCloneId(id);
}

function isPiEngine(idOrManifest) {
  if (!idOrManifest) return false;
  if (typeof idOrManifest === "string") {
    return idOrManifest === "pi"
      || isPiCloneId(idOrManifest)
      || manifests.get(idOrManifest)?.baseEngineId === "pi"
      || manifests.get(idOrManifest)?.protocol === "pi-rpc";
  }
  return idOrManifest.id === "pi"
    || idOrManifest.baseEngineId === "pi"
    || idOrManifest.protocol === "pi-rpc"
    || isPiCloneId(idOrManifest.id);
}

function isOpenCodeEngine(idOrManifest) {
  if (!idOrManifest) return false;
  if (typeof idOrManifest === "string") {
    return idOrManifest === "opencode2"
      || isOpenCodeCloneId(idOrManifest)
      || manifests.get(idOrManifest)?.baseEngineId === "opencode2";
  }
  return idOrManifest.id === "opencode2"
    || idOrManifest.baseEngineId === "opencode2"
    || isOpenCodeCloneId(idOrManifest.id);
}

function isOmpEngine(idOrManifest) {
  if (!idOrManifest) return false;
  if (typeof idOrManifest === "string") {
    return idOrManifest === "omp"
      || isOmpCloneId(idOrManifest)
      || manifests.get(idOrManifest)?.baseEngineId === "omp";
  }
  return idOrManifest.id === "omp"
    || idOrManifest.baseEngineId === "omp"
    || isOmpCloneId(idOrManifest.id);
}

function isUnifiedGatewayEngine(idOrManifest) {
  return isOpenCodeEngine(idOrManifest) || isOmpEngine(idOrManifest);
}

function isAgyEngine(idOrManifest) {
  if (!idOrManifest) return false;
  if (typeof idOrManifest === "string") {
    return idOrManifest === "antigravity"
      || isAgyCloneId(idOrManifest)
      || manifests.get(idOrManifest)?.baseEngineId === "antigravity";
  }
  return idOrManifest.id === "antigravity"
    || idOrManifest.baseEngineId === "antigravity"
    || isAgyCloneId(idOrManifest.id);
}

function sessionsDirForAgent(agentId) {
  if (agentId === "antigravity" || isAnyCloneId(agentId) || manifests.get(agentId)?.profileId) {
    return profileSessionDirectory(profileMgr.resolveProfilePaths(agentId, {baseHome: HOME}));
  }
  return path.join(SESSIONS_ROOT, agentId);
}

function homeForAgent(agentId) {
  if (agentId && (isAnyCloneId(agentId) || manifests.get(agentId)?.profileId)) {
    return profileMgr.resolveProfilePaths(agentId, {baseHome: HOME}).home;
  }
  return HOME;
}

function piAgentDirForAgent(agentId) {
  if (agentId && (isPiCloneId(agentId) || manifests.get(agentId)?.profileId)) {
    return profileMgr.resolveProfilePaths(agentId, {baseHome: HOME}).piAgentDir;
  }
  return piAgentDirectory();
}

function geminiDirForAgent(agentId) {
  if (agentId && (isAgyCloneId(agentId) || manifests.get(agentId)?.profileId)) {
    return profileMgr.resolveProfilePaths(agentId, {baseHome: HOME}).geminiDir;
  }
  return path.join(HOME, ".gemini");
}

function baseEnv(manifest, providerInfo, config = networkConfig, userEnv = userGlobalEnv, extraApiKey = null, sessionId = null) {
  const safeUserEnv = (userEnv && typeof userEnv === "object") ? userEnv : {};
  const userPathParts = typeof safeUserEnv.PATH === "string" ? safeUserEnv.PATH.split(":") : [];
  const pathList = [...userPathParts, ...CLI_DIRECTORIES, ...EXTRA_BINS, ...(process.env.PATH || "").split(":")].filter(Boolean);
  const env = {
    ...process.env,
    ...safeUserEnv,
    ...downloadEnvironment(config, {...process.env, ...safeUserEnv}),
    HOME,
    PATH: [...new Set(pathList)].join(":"),
    NPM_CONFIG_PREFIX: NPM_PREFIX,
    NO_COLOR: "1",
    TERM: "dumb",
  };
  if (manifest?.launch?.env && typeof manifest.launch.env === "object") {
    for (const [k, v] of Object.entries(manifest.launch.env)) {
      if (typeof k === "string" && typeof v === "string") env[k] = expandHome(v);
    }
  }
  const isClone = Boolean(manifest?.id && (isAnyCloneId(manifest.id) || manifest?.profileId));
  if (isClone) {
    const inferredBase = manifest.baseEngineId
      || (isPiCloneId(manifest.id) ? "pi"
        : isOpenCodeCloneId(manifest.id) ? "opencode2"
          : isOmpCloneId(manifest.id) ? "omp"
            : "antigravity");
    const pEnv = profileMgr.buildProfileEnv(
      inferredBase,
      manifest.id,
      manifest?.profileExtraEnv || {},
      {baseHome: HOME},
    );
    Object.assign(env, pEnv);
    if (inferredBase === "omp" && !manifest?.profileExtraEnv?.PI_CODING_AGENT_DIR) {
      delete env.PI_CODING_AGENT_DIR;
    }
  } else if (isOmpEngine(manifest)) {
    // Prevent a Pi-targeted PI_CODING_AGENT_DIR (e.g. ~/.pi/agent) from hijacking OMP's own ~/.omp/agent store.
    const piDir = String(env.PI_CODING_AGENT_DIR || "").trim();
    if (piDir && /(?:^|\/)\.pi(?:\/|$)/.test(piDir)) {
      delete env.PI_CODING_AGENT_DIR;
    }
  }
  const agyFamily = isAgyEngine(manifest);
  // 将 GALIAIS 本地多协议回环网关注入到支持环境变量的第三方 CLI（API Key 不落盘）
  const bridge = manifest?.providerBridge;
  if (providerInfo?.id && agyFamily && (!gatewayConfig.port || !gatewayConfig.token || !bridge?.envMapping)) {
    throw new Error("Antigravity 本地服务商网关未就绪");
  }
  if (providerInfo && providerInfo.id && gatewayConfig.port > 0 && gatewayConfig.token && bridge?.envMapping) {
    // 自定义网关服务商隔离宿主机云认证/OAuth 变量，防止抢占本地回环网关令牌
    delete env.GOOGLE_APPLICATION_CREDENTIALS;
    delete env.GOOGLE_CLOUD_PROJECT;
    delete env.GOOGLE_CLOUD_LOCATION;
    delete env.GOOGLE_GENAI_USE_VERTEXAI;
    delete env.CLAUDE_CODE_OAUTH_TOKEN;
    delete env.ANTHROPIC_AUTH_TOKEN;
    const route = bridge.gatewayRoute || "openai-chat";
    const sidSeg = sessionId ? `/sid/${encodeURIComponent(String(sessionId).slice(0, 80))}` : "";
    const imageScope = isClone || manifest?.id === "pi" ? "/profile/" + encodeURIComponent(manifest.id) : "";
    const baseUrl = route === "anthropic"
      ? `http://127.0.0.1:${gatewayConfig.port}/anthropic/${providerInfo.id}${sidSeg}${imageScope}`
      : route === "gemini"
        ? `http://127.0.0.1:${gatewayConfig.port}/gemini/${providerInfo.id}${sidSeg}${imageScope}`
        : `http://127.0.0.1:${gatewayConfig.port}/openai-chat/${providerInfo.id}${sidSeg}${imageScope}`;
    const map = bridge.envMapping;
    if (map.baseUrl) env[map.baseUrl] = baseUrl;
    if (map.apiKey) env[map.apiKey] = gatewayConfig.token;
    if (map.model && providerInfo.model) env[map.model] = providerInfo.model;
    if (agyFamily) {
      const geminiUrl = `http://127.0.0.1:${gatewayConfig.port}/gemini/${providerInfo.id}${sidSeg}${imageScope}`;
      env.AGY_LLM_GATEWAY_URL = baseUrl;
      env.AGY_LLM_GATEWAY_API_KEY = gatewayConfig.token;
      if (providerInfo.model) env.AGY_LLM_GATEWAY_MODELS = providerInfo.model;
      env.GOOGLE_GEMINI_BASE_URL = geminiUrl;
      env.GEMINI_API_BASE_URL = geminiUrl;
      // 经逆向 agy 1.5.16 实证：同时设置 GOOGLE_API_KEY 与 GEMINI_API_KEY 会触发冲突警告并优先取 GOOGLE_API_KEY
      env.GEMINI_API_KEY = gatewayConfig.token;
      delete env.GOOGLE_API_KEY;
    }
  } else if (agyFamily && typeof extraApiKey === "string" && extraApiKey.trim()) {
    env.GEMINI_API_KEY = extraApiKey.trim();
    delete env.GOOGLE_API_KEY;
  }
  const ctrl = manifest?.id ? readLaunchControlSync(manifest.id, {home: HOME}) : null;
  if (ctrl?.enabled) {
    if (agyFamily) {
      const inj = ctrl.injections || {};
      if (inj.agyDisableLatex === true) env.AGY_CLI_DISABLE_LATEX = "1";
      else if (inj.agyDisableLatex === false) delete env.AGY_CLI_DISABLE_LATEX;
      if (inj.agyDisableEmbeddedRipgrep === true) env.ANTIGRAVITY_DISABLE_EMBEDDED_RIPGREP = "1";
      else if (inj.agyDisableEmbeddedRipgrep === false) delete env.ANTIGRAVITY_DISABLE_EMBEDDED_RIPGREP;
      if (inj.agyAutoCompactOverride?.trim()) env.AGY_CLI_AUTO_COMPACT_OVERRIDE = inj.agyAutoCompactOverride.trim();
      if (inj.agyCmdOutputPercentage != null) env.AGY_CLI_CMD_OUTPUT_PERCENTAGE = String(inj.agyCmdOutputPercentage);
    }
    applyRuntimeEnvOverrides(env, ctrl);
  }
  return env;
}

async function resolveBinary(manifest) {
  const candidates = [];
  if (manifest?.install?.binaryPath) candidates.push(expandHome(manifest.install.binaryPath));
  if (manifest?.launch?.command) candidates.push(expandHome(manifest.launch.command));
  const env = baseEnv(manifest, null);
  for (const cand of candidates) {
    if (!cand) continue;
    if (path.isAbsolute(cand)) {
      try {
        const st = await fs.stat(cand);
        if (st.isFile() && (st.mode & 0o111)) return cand;
      } catch (error) { if (!["ENOENT", "ENOTDIR"].includes(error.code)) throw error; }
    } else {
      for (const dir of env.PATH.split(":")) {
        if (!dir) continue;
        const full = path.join(dir, cand);
        try {
          const st = await fs.stat(full);
          if (st.isFile() && (st.mode & 0o111)) return full;
        } catch (error) { if (!["ENOENT", "ENOTDIR"].includes(error.code)) throw error; }
      }
    }
  }
  return null;
}

async function probeAgent(manifest) {
  const id = manifest.id;
  const bin = isAgyEngine(manifest) && !antigravityInstallation.version ? null : await resolveBinary(manifest);
  const running = [...drivers.values()].some(drv => drv.agentId === id && !drv.closed && (drv.child || drv.activeProcs?.size > 0));
  let activeSessions = 0;
  for (const s of sessions.values()) if (s.agentId === id) activeSessions++;
  if (!bin) {
    return {id, installed: false, version: null, binaryPath: null, running, activeSessions, error:null, ...installationStatus(id)};
  }
  let version = null;
  let error = null;
  const verArgs = Array.isArray(manifest?.install?.versionArgs) ? manifest.install.versionArgs.map(String) : ["--version"];
  try {
    const {stdout, stderr} = await execFileAsync(bin, verArgs, {timeout: 15000, maxBuffer:65536, env: baseEnv(manifest, null)});
    const raw = (stdout || stderr || "").trim().split(/\r?\n/)[0] || "";
    if (!raw) throw new Error("版本命令没有返回输出");
    version = cleanInstallOutput(raw).slice(0, 80);
  } catch (failure) {
    error = "启动检查失败：" + cleanInstallOutput(failure.stderr || failure.message).trim().slice(-800);
  }
  return {id, installed: true, version, binaryPath: bin, running, activeSessions, error, ...installationStatus(id)};
}

function installationStatus(id) {
  const active = packageOperation?.agentId === id;
  const installation = active && packageOperation.method === "agents/uninstall" ? null : installationStates.get(id) || null;
  return {installing:active && !["completed", "failed", "cancelled"].includes(installation?.phase),
    installError:installationFailures.get(id) || null, installation};
}

function updateInstallProgress(id, phase, step) {
  const operationId = packageOperation?.operationId;
  if (!operationId || packageOperation.agentId !== id) throw new Error("安装任务已结束");
  const installation = {operationId, phase, step};
  installationStates.set(id, installation);
  notify("agents/installProgress", {agentId:id, installation, error:installationFailures.get(id) || null});
}

const SAFE_AGENT_ID_RE = /^[a-z0-9][a-z0-9._-]{0,47}$/;

function validateAgentId(agentId) {
  if (typeof agentId !== "string" || !SAFE_AGENT_ID_RE.test(agentId) || agentId.includes("..")) {
    throw new Error("Agent 标识无效");
  }
  return agentId;
}

function sessionFile(agentId, sessionId) {
  validateAgentId(agentId);
  if (typeof sessionId !== "string" || !/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(sessionId)) {
    throw new Error("会话标识无效");
  }
  const baseDir = sessionsDirForAgent(agentId);
  const resolved = path.resolve(baseDir, `${sessionId}.json`);
  const rootPrefix = path.resolve(baseDir) + path.sep;
  if (!resolved.startsWith(rootPrefix)) throw new Error("会话路径越界");
  return resolved;
}

const MAX_CACHED_SESSIONS = 12;

function touchSessionCache(key, record) {
  if (sessions.has(key)) sessions.delete(key);
  sessions.set(key, record);
  if (sessions.size <= MAX_CACHED_SESSIONS) return;
  for (const candidateKey of [...sessions.keys()]) {
    if (sessions.size <= MAX_CACHED_SESSIONS) break;
    if (candidateKey === key || activeTurns.has(candidateKey) || drivers.has(candidateKey)) continue;
    sessions.delete(candidateKey);
  }
}

function compactRecordDiffsInPlace(record) {
  if (!record || !Array.isArray(record.messages)) return;
  for (const msg of record.messages) {
    if (msg?.role !== "tool" || !Array.isArray(msg.diffs) || !msg.diffs.length) continue;
    msg.diffs = msg.diffs.map(d => {
      if (!d || typeof d !== "object") return d;
      if (typeof d.diff === "string" && d.diff.length > 0 && d.oldText === undefined && d.newText === undefined) return d;
      const diffText = typeof d.diff === "string" && d.diff.length > 0
        ? d.diff.slice(0, 48_000)
        : computeUnifiedDiff(d.path || "file", d.oldText || "", d.newText || "");
      return {
        path: String(d.path || ""),
        kind: String(d.kind || "update"),
        diff: diffText,
      };
    });
  }
}

async function pruneAgyLogs(logDir, keepLatest = 20) {
  try {
    const names = await fs.readdir(logDir);
    const candidates = names.filter(n => n.endsWith(".log") && /^(?:galiais-acp-|acp-server-|acp-login-|cli-)/.test(n));
    if (candidates.length <= keepLatest) return;
    const activeFiles = new Set([...drivers.values()].map(d => d?._agyLogFile).filter(Boolean));
    const stats = await Promise.all(candidates.map(async name => {
      const full = path.join(logDir, name);
      const st = await fs.stat(full).catch(() => null);
      return st ? {full, mtimeMs: st.mtimeMs} : null;
    }));
    const sorted = stats.filter(Boolean).sort((a, b) => b.mtimeMs - a.mtimeMs);
    for (const item of sorted.slice(keepLatest)) {
      if (activeFiles.has(item.full)) continue;
      await fs.rm(item.full, {force: true}).catch(() => {});
    }
  } catch {}
}

const deletedSessions = new Set();

function markSessionDeleted(key) {
  deletedSessions.add(key);
  if (deletedSessions.size > 256) {
    const oldest = deletedSessions.values().next().value;
    if (oldest !== undefined) deletedSessions.delete(oldest);
  }
}

const sessionWrites = new Map();

async function saveSession(record) {
  const key = `${record.agentId}:${record.id}`;
  const previous = sessionWrites.get(key);
  const write = (previous ? previous.catch(() => {}) : Promise.resolve()).then(() => writeSession(record));
  sessionWrites.set(key, write);
  try { await write; }
  finally { if (sessionWrites.get(key) === write) sessionWrites.delete(key); }
}

async function writeSession(record) {
  const key = `${record.agentId}:${record.id}`;
  if (deletedSessions.has(key)) return;
  compactRecordDiffsInPlace(record);
  const dir = sessionsDirForAgent(record.agentId);
  await fs.mkdir(dir, {recursive: true});
  const target = sessionFile(record.agentId, record.id);
  const tmp = target + "." + randomUUID() + ".part";
  try {
    await fs.writeFile(tmp, JSON.stringify(record), {encoding: "utf8", mode: 0o600});
    if (deletedSessions.has(key)) return;
    await fs.rename(tmp, target);
  } finally { await fs.rm(tmp, {force: true}); }
  if (!deletedSessions.has(key)) touchSessionCache(key, record);
}

async function listStoredSessions(agentId, reportUnreadable) {
  const dir = sessionsDirForAgent(agentId);
  let names;
  try { names = await fs.readdir(dir); }
  catch (error) { if (error.code === "ENOENT") return []; throw error; }
  const result = [];
  for (const name of names) {
    if (!name.endsWith(".json")) continue;
    const id = name.slice(0, -5);
    try {
      const file = sessionFile(agentId, id);
      const stat = await fs.stat(file, {bigint: true});
      const stamp = `${stat.ino}:${stat.size}:${stat.mtimeNs}`;
      const indexDir = path.join(dir, ".summaries");
      const indexFile = path.join(indexDir, name);
      let cached;
      try { cached = JSON.parse(await fs.readFile(indexFile, "utf8")); }
      catch (error) {
        if (error.code !== "ENOENT" && !(error instanceof SyntaxError)) console.error("读取会话摘要索引失败", error.code);
      }
      if (cached?.v === 2 && cached?.stamp === stamp && cached.record?.id === id && cached.record.agentId === agentId && typeof cached.record.allowDelegation === "boolean") {
        result.push(cached.record);
        continue;
      }
      const data = JSON.parse(await fs.readFile(file, "utf8"));
      if (data?.id !== id || data.agentId !== agentId || !Array.isArray(data.messages)) throw new Error("会话记录无效");
      const summary = {
        id, agentId, title: sessionTitle(data), preview: data.preview,
        remoteSessionId: data.remoteSessionId, archived: data.archived, cwd: data.cwd,
        updatedAt: data.updatedAt, driverName: data.driverName, model: data.model, mode: data.mode, providerId: data.providerId,
        allowDelegation: data.allowDelegation !== false,
        parentSessionId: data.parentSessionId || null,
        parentKind: data.parentKind || null,
      };
      result.push(summary);
      const tmp = indexFile + "." + randomUUID() + ".part";
      try {
        await fs.mkdir(indexDir, {recursive:true, mode:0o700});
        await fs.writeFile(tmp, JSON.stringify({v: 2, stamp, record:summary}), {mode:0o600});
        await fs.rename(tmp, indexFile);
      } catch (error) { console.error("写入会话摘要索引失败", error.code); }
      finally { await fs.rm(tmp, {force:true}).catch(error => console.error("清理摘要暂存文件失败", error.code)); }
    } catch (error) {
      if (error.code === "ENOENT") continue;
      if (reportUnreadable) { reportUnreadable(); continue; }
      throw new Error(`无法读取会话 ${id}，请检查会话文件`, {cause:error});
    }
  }
  return result.sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
}

async function loadStoredSession(agentId, sessionId) {
  const file = sessionFile(agentId, sessionId);
  const key = `${agentId}:${sessionId}`;
  if (sessions.has(key)) {
    const cached = sessions.get(key);
    touchSessionCache(key, cached);
    return cached;
  }
  try {
    const data = JSON.parse(await fs.readFile(file, "utf8"));
    if (data?.agentId !== agentId || data?.id !== sessionId || !Array.isArray(data.messages)) throw new Error("会话记录无效，未覆盖原文件");
    touchSessionCache(key, data);
    return data;
  } catch (error) {
    if (error.code === "ENOENT") return null;
    throw error;
  }
}

function cleanInstallOutput(value) {
  return redactNetworkText(value);
}

function nativeTitleOf(item) {
  for (const value of [item?.title, item?.name]) {
    const clean = sanitizeSessionTitle(value);
    if (clean) return clean;
  }
  return null;
}

async function* nativeSessions(driver, cwd) {
  const seen = new Set();
  let cursor = null;
  do {
    const page = await driver.listSessions(cwd, cursor);
    yield* (Array.isArray(page?.sessions) ? page.sessions : Array.isArray(page?.data) ? page.data : []);
    cursor = page?.nextCursor;
    if (cursor && seen.has(cursor)) throw new Error("原生会话列表返回重复分页标识");
    seen.add(cursor);
  } while (cursor);
}

async function adoptNativeTitle(agentId, localId, remoteId, name) {
  const record = await loadStoredSession(agentId, localId);
  if (!adoptNativeTitleIntoRecord(record, remoteId, name)) return;
  await saveSession(record);
  if (!deletedSessions.has(`${agentId}:${localId}`))
    notify("agent/event", {agentId, sessionId: localId, kind: "session-title", title: sessionTitle(record)});
}

const pendingTitleReads = new Set();

function refreshNativeTitle(record, manifest) {
  const {id, agentId, remoteSessionId, cwd} = record;
  if (!isAgyEngine(agentId) || record.launchOpts?.remoteEndpointId || !manifest || !remoteSessionId || hasSettledSessionTitle(record) || pendingTitleReads.has(id)) return;
  pendingTitleReads.add(id);
  const lookupId = `__title_${id}`;
  void (async () => {
    const active = drivers.get(`${agentId}:${id}`);
    const driver = active?.listSessions && !active.closed ? active : await getDriver(manifest, cwd, null, lookupId);
    for await (const item of nativeSessions(driver, cwd)) {
      if ((item?.sessionId || item?.id) === remoteSessionId) {
        await adoptNativeTitle(agentId, id, remoteSessionId, nativeTitleOf(item));
        break;
      }
    }
  })().catch(error => console.error("读取 Antigravity 会话标题失败", error.code || error.name))
    .finally(() => { pendingTitleReads.delete(id); stopSessionDriver(`${agentId}:${lookupId}`); });
}

function stopDriver(agentId) {
  for (const [key, drv] of drivers) {
    if (drv.agentId === agentId) stopSessionDriver(key);
  }
}

function stopSessionDriver(key) {
  const drv = drivers.get(key);
  if (!drv) return;
  drivers.delete(key);
  drv.close();
  for (const waiter of pendingClientReqs.values()) {
    if (`${waiter.params.agentId}:${waiter.params.sessionId}` === key) waiter.reject(new Error("会话已停止"));
  }
  for (const [token, context] of hubDelegateTokenMap) {
    if (`${context.agentId}:${context.sessionId}` === key) hubDelegateTokenMap.delete(token);
  }
}

const {
  runInstall,
  probeEndpointWithCurl,
  runUninstall,
  startAuth,
  writeAuthInput,
  stopAuth,
  configuredEnv,
  expandHomePath,
  piAgentDirectory,
  openCodeDatabaseForAgent,
  ompAgentDirectoryForAgent,
  ensureOpenCodeWorkdirInstruction,
  queryAuthStatus,
  logoutAuth,
} = createHubCliInstallerAndAuth({
  home: HOME,
  npmPrefix: NPM_PREFIX,
  npmCache: NPM_CACHE,
  npmPackageRe: NPM_PACKAGE,
  getPackageOperation: () => packageOperation,
  isClosing: () => closing,
  getNetworkConfig: () => networkConfig,
  getUserGlobalEnv: () => userGlobalEnv,
  baseEnv,
  cleanInstallOutput,
  notify,
  installationFailures,
  installationStates,
  updateInstallProgress,
  resolveBinary,
  prepareInstallCurlHome,
  isPiEngine,
  isOpenCodeEngine,
  isOmpEngine,
  isAgyEngine,
  probeAgent,
  stopDriver,
  npmPackageName,
  expandHome,
  authProcs,
  invalidateAgyQuotaCache,
  getAccountPoolStore: () => accountPoolStore,
  syncOfficialSessionsAfterAccountChange,
  homeForAgent,
  manifests,
  piAgentDirForAgent,
});

const sessionForceHttp1 = new Map();
const remoteEndpointStore = new RemoteEndpointStore();
const nativeRemoteControlDaemons = new NativeRemoteControlDaemonManager({
  onEvent: info => notify("remote/controlStatus", info),
});

function applyGoHttp1FallbackEnv(env, forceHttp1) {
  if (!forceHttp1 || !env || typeof env !== "object") return env;
  const cur = String(env.GODEBUG || "").trim();
  if (/(?:^|,)http2client=/.test(cur)) return env;
  env.GODEBUG = cur ? `${cur},http2client=0` : "http2client=0";
  return env;
}

// Pi runs through PiRpcDriver with an isolated PI_CODING_AGENT_DIR overlay + $GALIAIS_GATEWAY_TOKEN;
// only ACP-based unified-gateway agents (OpenCode / OMP) use provider-qualified model names here.
const UNIFIED_GATEWAY_AGENTS = new Set(["opencode2", "omp"]);
const UNIFIED_GATEWAY_PROVIDER_PREFIX = "galiais";
const UNIFIED_GATEWAY_REF_RE = new RegExp(`^${UNIFIED_GATEWAY_PROVIDER_PREFIX}-[a-z0-9][a-z0-9_-]*/`);

/** Map an app-facing model id to the provider-qualified id these ACP agents advertise. */
function toWireModel(agentId, providerId, model) {
  if (!isUnifiedGatewayEngine(agentId) || typeof model !== "string" || !model) return model;
  if (UNIFIED_GATEWAY_REF_RE.test(model) || !providerId) return model;
  return `${UNIFIED_GATEWAY_PROVIDER_PREFIX}-${providerId}/${model}`;
}

/** Map a provider-qualified model id from these ACP agents back to the app-facing id. */
function toAppModel(agentId, providerId, model) {
  if (!isUnifiedGatewayEngine(agentId) || !providerId || typeof model !== "string") return model;
  const prefix = `${UNIFIED_GATEWAY_PROVIDER_PREFIX}-${providerId}/`;
  return model.startsWith(prefix) ? model.slice(prefix.length) : model;
}

function normalizeGatewayConfigOptions(agentId, providerId, configOptions) {
  if (!isUnifiedGatewayEngine(agentId) || !providerId || !Array.isArray(configOptions)) return configOptions;
  return configOptions.map(option => {
    if (option?.id !== "model") return option;
    return {
      ...option,
      currentValue: toAppModel(agentId, providerId, option.currentValue),
      options: Array.isArray(option.options)
        ? option.options.map(item => ({...item, value: toAppModel(agentId, providerId, item.value)}))
        : option.options,
    };
  });
}

function normalizeGatewayModels(agentId, providerId, models) {
  if (!isUnifiedGatewayEngine(agentId) || !providerId || !Array.isArray(models)) return models;
  return models.map(item => ({...item, modelId: toAppModel(agentId, providerId, item.modelId)}));
}

function normalizeConfigOptionsForAgent(agentId, providerId, configOptions) {
  const normalized = normalizeAcpConfigOptions(configOptions);
  return {
    configOptions: normalizeGatewayConfigOptions(agentId, providerId, normalized.configOptions),
    aliases: normalized.aliases,
  };
}

/**
 * Pi reports its thinking levels as ACP modes. They are an effort knob, not a
 * session/permission mode, so an agent that declares modes=false keeps its
 * mode list empty and exposes the levels through thought_level instead.
 */
function availableModesForManifest(manifest, modes, options) {
  if (manifest?.capabilities?.modes === false) return [];
  if (Array.isArray(modes) && modes.length) return modes;
  const mode = options?.find?.(o => o?.id === "mode");
  return Array.isArray(mode?.options) ? mode.options.filter(o => typeof o?.value === "string")
    .map(({value, name, description}) => ({id:value, name:name || value, description})) : [];
}

function reportedMode(meta) {
  return meta?.modes?.currentModeId || meta?.configOptions?.find?.(o => o?.id === "mode")?.currentValue || null;
}

// OpenCode v2 only advertises configOptions. A successful legacy set_mode RPC
// acknowledges the change, whereas set_config_option returns the applied value.
async function applyAcpMode(driver, sessionId, mode, configOnly) {
  const result = configOnly
    ? await driver.setConfigOption(sessionId, "mode", mode)
    : await driver.setMode(sessionId, mode);
  const confirmed = reportedMode(result);
  if (result === false || result?.ok === false || ((configOnly || confirmed) && confirmed !== mode)) {
    throw new Error("Agent 未确认会话模式，已停止派发");
  }
}

function checkBotPermissions(manifest, record, expected) {
  if (!record.botSession || !isUnifiedGatewayEngine(manifest)) return;
  const bypass = record.bypassPermissions === true;
  if (!record.mode || (record.mode === "plan" && bypass) ||
      bypass !== (record.launchOpts?.bypassPermissions === true) ||
      (expected && (expected.mode !== record.mode || expected.bypassPermissions !== bypass))) {
    throw new Error("Bot 会话权限已变化或未确认，请重新创建会话");
  }
}

function unifiedGatewayBaseUrl(providerInfo, agentId = null, sessionId = null) {
  if (!gatewayConfig.port || !gatewayConfig.token) throw new Error("本地统一服务商网关未就绪，请先启动运行环境后重试");
  if (!/^[a-z0-9][a-z0-9_-]{0,63}$/.test(String(providerInfo.id || ""))) {
    throw new Error(`服务商标识 ${providerInfo.id} 无法用于本地网关路由`);
  }
  const sidSeg = sessionId ? `/sid/${encodeURIComponent(String(sessionId).slice(0, 80))}` : "";
  const profileSeg = agentId ? `/profile/${encodeURIComponent(String(agentId).slice(0, 64))}` : "";
  return `http://127.0.0.1:${gatewayConfig.port}/openai-chat/${providerInfo.id}${sidSeg}${profileSeg}`;
}

/** Strip JSONC line/block comments and trailing commas while preserving quoted strings. */
function stripJsonc(text) {
  let out = "";
  let inString = false;
  let escaped = false;
  for (let i = 0; i < text.length; i += 1) {
    const ch = text[i];
    const next = text[i + 1];
    if (inString) {
      out += ch;
      if (escaped) escaped = false;
      else if (ch === "\\") escaped = true;
      else if (ch === "\"") inString = false;
      continue;
    }
    if (ch === "\"") {
      inString = true;
      out += ch;
    } else if (ch === "/" && next === "/") {
      i += 1;
      while (i + 1 < text.length && text[i + 1] !== "\n") i += 1;
    } else if (ch === "/" && next === "*") {
      i += 1;
      while (i + 1 < text.length && !(text[i] === "*" && text[i + 1] === "/")) i += 1;
      i += 1;
    } else {
      out += ch;
    }
  }
  return out.replace(/,\s*([}\]])/g, "$1");
}

async function readJsonObject(file) {
  let raw;
  try {
    raw = await fs.readFile(file, "utf8");
  } catch (error) {
    if (error.code === "ENOENT") return {};
    throw error;
  }
  if (!raw.trim()) return {};
  let parsed;
  try {
    parsed = JSON.parse(stripJsonc(raw));
  } catch (error) {
    throw new Error(`无法解析 ${file}：${error.message}`, {cause: error});
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) throw new Error(`${file} 必须是 JSON 对象`);
  return parsed;
}

async function writeTextAtomic(file, text, mode) {
  const directory = path.dirname(file);
  await fs.mkdir(directory, {recursive: true, mode: 0o700});
  const temporary = path.join(directory, `.${path.basename(file)}.${randomUUID().slice(0, 8)}.tmp`);
  try {
    await fs.writeFile(temporary, text, {mode});
    await fs.rename(temporary, file);
  } catch (error) {
    await fs.rm(temporary, {force: true}).catch(() => {});
    throw error;
  }
}

async function writeJsonAtomic(file, value) {
  await writeTextAtomic(file, JSON.stringify(value, null, 2) + "\n", 0o600);
}

function yamlScalar(value) {
  return "'" + String(value).replace(/'/g, "''") + "'";
}

function ompGatewayProviderLines(providerKey, baseUrl, specs, indent) {
  const child = indent + "  ";
  const nested = indent + "    ";
  const lines = [
    `${indent}${providerKey}:`,
    `${child}baseUrl: ${yamlScalar(baseUrl)}`,
    `${child}api: openai-completions`,
    `${child}apiKey: 'GALIAIS_GATEWAY_TOKEN'`,
    `${child}auth: apiKey`,
    `${child}authHeader: true`,
    `${child}compat:`,
    `${nested}promptCacheSessionHeader: x-session-affinity`,
    `${child}models:`,
  ];
  for (const spec of specs) lines.push(...ompModelLines(spec, nested));
  return lines;
}

const gatewayConfigSync = new Map();

/** Serialize read-modify-write cycles on each agent's gateway config file. */
async function syncUnifiedGatewayConfig(agentId, providerInfo) {
  if (!isUnifiedGatewayEngine(agentId) || !providerInfo?.id) return;
  const previous = gatewayConfigSync.get(agentId) || Promise.resolve();
  const next = previous.catch(() => {}).then(() => syncUnifiedGatewayConfigNow(agentId, providerInfo));
  gatewayConfigSync.set(agentId, next.catch(() => {}));
  return await next;
}

/** Build per-process OpenCode v2 provider config (injected via OPENCODE_CONFIG_CONTENT, never written with tokens to global disk). */
function buildOpenCodeGatewayConfig(providerInfo, agentId = "opencode2", sessionId = null) {
  const providerKey = `${UNIFIED_GATEWAY_PROVIDER_PREFIX}-${providerInfo.id}`;
  const baseUrl = unifiedGatewayBaseUrl(providerInfo, agentId, sessionId);
  const specs = unifiedGatewayModelSpecs(providerInfo);
  const nativeModels = Object.fromEntries(specs.map(spec => [spec.id, openCodeNativeModelEntry(spec)]));
  return {
    providerKey,
    native: {
      name: "PurrCat",
      package: "aisdk:@ai-sdk/openai-compatible",
      settings: {baseURL: baseUrl, apiKey: "{env:GALIAIS_GATEWAY_TOKEN}"},
      compatibility: {supportsPromptCacheKey: true},
      models: nativeModels,
    },
  };
}

/**
 * Point one ACP agent at the local provider gateway without writing plaintext
 * gateway tokens into shared global files.
 * - Pi uses PiRpcDriver's isolated PI_CODING_AGENT_DIR overlay ($GALIAIS_GATEWAY_TOKEN).
 * - OpenCode injects provider definitions via per-process OPENCODE_CONFIG_CONTENT + GALIAIS_GATEWAY_TOKEN.
 * - OMP references env var name GALIAIS_GATEWAY_TOKEN in models.yml (no plaintext secret on disk).
 */
async function syncUnifiedGatewayConfigNow(agentId, providerInfo) {
  if (!isOmpEngine(agentId)) return;
  const providerKey = `${UNIFIED_GATEWAY_PROVIDER_PREFIX}-${providerInfo.id}`;
  const baseUrl = unifiedGatewayBaseUrl(providerInfo, agentId);
  const specs = unifiedGatewayModelSpecs(providerInfo);
  const file = path.join(ompAgentDirectoryForAgent(agentId), "models.yml");
  const current = await fs.readFile(file, "utf8").catch(error => {
    if (error.code === "ENOENT") return "";
    throw error;
  });
  const next = mergeOmpGatewayProvider(current, providerKey, indent => ompGatewayProviderLines(providerKey, baseUrl, specs, indent));
  await writeTextAtomic(file, next, 0o600);
}

const LIVE_CONTEXT_SAMPLE_MS = 900;

/** Read the newest model-step context footprint from each CLI's own on-disk session store. */
function readLiveContextUsage({backend, agentId, remoteSessionId, fallbackContextWindow}) {
  if (backend === "omp") {
    return readOmpSessionContextUsage({
      sessionsDir: path.join(ompAgentDirectoryForAgent(agentId), "sessions"),
      remoteSessionId,
      fallbackContextWindow,
    });
  }
  if (backend === "opencode2") {
    const databaseFile = openCodeDatabaseForAgent(agentId);
    if (!databaseFile) return Promise.resolve(null);
    return readOpenCodeSessionContextUsage({databaseFile, sessionId: remoteSessionId, fallbackContextWindow});
  }
  return Promise.resolve(null);
}

/** Map telemetry usage fields onto the wire `usage_update` breakdown fields. */
function liveContextUsageFields(usage) {
  if (!usage || typeof usage.inputTokens !== "number") return {};
  return {
    inputTokens: usage.inputTokens,
    cachedReadTokens: usage.cachedInputTokens,
    cachedWriteTokens: usage.cacheWriteTokens,
    outputTokens: usage.outputTokens,
    thoughtTokens: usage.reasoningTokens,
  };
}

/**
 * OMP and OpenCode report context usage only once per ACP turn (`usage_update` when the turn
 * finishes), so a long multi-step turn leaves the chat header on the previous turn's numbers.
 * Sample their own session stores instead and stream each model step's context footprint and
 * token breakdown.
 */
function createLiveContextProbe({agentId, backend, sessionId, sessionKey}) {
  let lastSampleAt = 0;
  let sampling = false;
  let lastSignature = "";
  let warned = false;
  return turn => {
    if (!backend || !turn || turn.cancelled || turn.finished || sampling) return;
    const now = Date.now();
    if (now - lastSampleAt < LIVE_CONTEXT_SAMPLE_MS) return;
    const record = sessions.get(sessionKey);
    const remoteSessionId = String(record?.remoteSessionId || "");
    if (!remoteSessionId) return;
    lastSampleAt = now;
    sampling = true;
    readLiveContextUsage({
      backend,
      agentId,
      remoteSessionId,
      fallbackContextWindow: turn.contextWindow || record?.lastContextWindow || 0,
    }).then(usage => {
      if (!usage || turn.cancelled || turn.finished) return;
      const signature = [
        usage.used,
        usage.size,
        usage.inputTokens,
        usage.cachedInputTokens,
        usage.cacheWriteTokens,
        usage.outputTokens,
        usage.reasoningTokens,
      ].join("|");
      if (signature === lastSignature) return;
      lastSignature = signature;
      turn.usageEnd = usage.used;
      if (usage.size > 0) turn.contextWindow = usage.size;
      notify("agent/event", {
        agentId,
        sessionId,
        turnId: turn.turnId,
        kind: "acp-update",
        update: {
          sessionUpdate: "usage_update",
          used: usage.used,
          ...(usage.size > 0 ? {size: usage.size} : {}),
          ...liveContextUsageFields(usage),
          contextOnly: true,
        },
      });
    }).catch(error => {
      if (warned) return;
      warned = true;
      console.warn(`[${agentId}] 读取实时上下文用量失败：${error?.message || error}`);
    }).finally(() => {
      sampling = false;
    });
  };
}

async function desktopForLaunch(agentId, options, provider, apiKey) {
  if (!options?.remoteEndpointId) return null;
  if (agentId !== "antigravity" || provider?.id || apiKey || options.transport !== "acp" ||
      !Number.isSafeInteger(options.remoteUpdatedAt)) throw new Error("桌面会话需要 Antigravity SSH 和电脑上的账号");
  return await remoteEndpointStore.requireActive(agentId, options.remoteEndpointId, options.remoteUpdatedAt);
}

async function getDriver(manifest, cwd, providerInfo, sessionId, extraApiKey = null, launchOverrides = null) {
  const id = manifest.id;
  const key = `${id}:${sessionId}`;
  const existing = drivers.get(key);
  const activeAgyRemote = await desktopForLaunch(id, launchOverrides, providerInfo, extraApiKey);
  const userEnv = activeAgyRemote ? {} : await envSsh.loadEffectiveUserEnv(cwd, process.env.PATH || "").catch(() => ({}));
  const effectiveKey = activeAgyRemote ? null : extraApiKey ?? sessionApiKeys.get(key) ?? null;
  const effectiveKeyHash = effectiveKey ? createHash("sha256").update(String(effectiveKey)).digest("hex").slice(0, 16) : "";
  const isAgy = isAgyEngine(manifest);
  const forceHttp1 = isAgy && !providerInfo?.id && (launchOverrides?.forceHttp1 !== false || sessionForceHttp1.get(key) === true);
  const launchOpts = {
    ...(launchOverrides || {}),
    ...(forceHttp1 ? {forceHttp1: true} : {}),
    ...(activeAgyRemote ? {remoteEndpointId: activeAgyRemote.id} : {}),
    ...(isAgy && process.env.GALIAIS_AGY_PERSISTENT_STREAM_JSON !== "0" && launchOverrides?.persistentStreamJson !== false
      ? {persistentStreamJson: true}
      : {}),
  };
  const ctrl = readLaunchControlSync(id, {home: HOME});
  const controlFingerprint = computeAgentControlFingerprint(ctrl);
  const envKey = JSON.stringify([providerInfo || null, gatewayConfig, manifest.protocol, manifest.launch, userEnv, effectiveKeyHash, launchOpts, controlFingerprint]);
  if (existing && !existing.closed && (existing._envKey === envKey || existing.pending?.size > 0 || existing.activeProcs?.size > 0)) {
    existing.bindTurn(activeTurns.get(key));
    existing.lastActivity = Date.now();
    return existing;
  }
  stopSessionDriver(key);
  if (drivers.size >= 8) throw new Error("同时运行的外部 Agent 会话已达 8 个，请先停止空闲 Agent");
  const env = activeAgyRemote ? {...process.env, HOME} :
    applyGoHttp1FallbackEnv(baseEnv(manifest, providerInfo, networkConfig, userEnv, effectiveKey, sessionId), forceHttp1);
  const existingRecord = sessions.get(key);
  const disableDelegationByControl = Boolean(ctrl.enabled && (ctrl.tools?.disableDynamicDelegationTools || ctrl.tools?.mode === "none"));
  if (activeAgyRemote || existingRecord?.allowDelegation === false || disableDelegationByControl) {
    env.GALIAIS_DELEGATE_DISABLED = "1";
    delete env.GALIAIS_DELEGATE_TOKEN;
  } else {
    env.GALIAIS_DELEGATE_TOKEN = ensureSessionDelegateToken(id, sessionId, cwd || existingRecord?.cwd || path.join(HOME, "workspace"));
    delete env.GALIAIS_DELEGATE_DISABLED;
  }
  if (activeAgyRemote && activeAgyRemote.localOnlyGuard !== false) {
    env.GALIAIS_REMOTE_SESSION = "1";
  }
  if (!activeAgyRemote) await syncUnifiedGatewayConfig(id, providerInfo);
  let effectiveManifest = manifest;
  let agyLogFile = null;
  const isAgyClone = id !== "antigravity" && (manifest?.baseEngineId === "antigravity" || id.startsWith("ag_"));
  const isAgyFamily = id === "antigravity" || isAgyClone;
  const profilePaths = isAgyClone ? profileMgr.resolveProfilePaths(id, {baseHome: HOME}) : null;
  const agyGeminiDir = profilePaths ? profilePaths.geminiDir : path.join(HOME, ".gemini");
  const useAgyStreamJson = isAgyFamily && (launchOpts.transport === "stream-json" || Boolean(providerInfo?.id));
  if (activeAgyRemote) {
    const extraArgs = [];
    if (launchOpts.sandbox) extraArgs.push("--sandbox");
    if (launchOpts.bypassPermissions) extraArgs.push("--dangerously-skip-permissions");
    const spec = buildAntigravityRemoteSpawnSpec({...activeAgyRemote, remoteCwd: cwd}, {extraArgs});
    effectiveManifest = {...manifest, launch: {command: spec.command, args: spec.args}, _isRemote: true};
  } else if (isAgyFamily && !useAgyStreamJson) {
    const needRouterForControl = Boolean(ctrl.enabled && hasActiveWireOverrides(ctrl));
    if (!providerInfo?.id) {
      await syncProfileRouter(id, needRouterForControl);
    }
    const baseArgs = Array.isArray(manifest?.launch?.args) ? [...manifest.launch.args] : ["acp"];
    const logDir = path.join(agyGeminiDir, "antigravity-cli", "log");
    await fs.mkdir(logDir, {recursive: true}).catch(() => {});
    void pruneAgyLogs(logDir, 20);
    const safeSid = String(sessionId || "sess").replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 16);
    agyLogFile = path.join(logDir, `galiais-acp-${safeSid}-${Date.now()}.log`);
    const disableTelemetry = !(ctrl.enabled && ctrl.injections?.agyDisableTelemetry === false);
    if (disableTelemetry && !baseArgs.includes("--disable-telemetry")) baseArgs.push("--disable-telemetry");
    if (ctrl.enabled && ctrl.injections?.agyIncludeDefaultCustomizations === false && !baseArgs.includes("--include-default-customizations=false")) {
      baseArgs.push("--include-default-customizations=false");
    }
    if (ctrl.enabled && ctrl.injections?.agyOverrideUserAgent?.trim()) {
      baseArgs.push("--override_user_agent_name", ctrl.injections.agyOverrideUserAgent.trim());
    }
    if (!baseArgs.includes("--gemini-dir")) baseArgs.push("--gemini-dir", agyGeminiDir);
    if (!baseArgs.includes("--log-file")) baseArgs.push("--log-file", agyLogFile);
    if (launchOpts.bypassPermissions === true) baseArgs.push("--dangerously-skip-permissions");
    if (launchOpts.sandbox === true) baseArgs.push("--sandbox");
    if (typeof launchOpts.agentName === "string" && launchOpts.agentName.trim()) {
      baseArgs.push("--agent", launchOpts.agentName.trim());
    }
    if (ctrl.enabled && Array.isArray(ctrl.runtime?.extraCliArgs) && ctrl.runtime.extraCliArgs.length) {
      baseArgs.push(...ctrl.runtime.extraCliArgs);
    }
    effectiveManifest = {...manifest, launch: {...manifest.launch, args: baseArgs}};
  } else if (!isAgyFamily && ctrl.enabled && Array.isArray(ctrl.runtime?.extraCliArgs) && ctrl.runtime.extraCliArgs.length) {
    const baseArgs = Array.isArray(manifest?.launch?.args) ? [...manifest.launch.args] : [];
    effectiveManifest = {...manifest, launch: {...manifest.launch, args: [...baseArgs, ...ctrl.runtime.extraCliArgs]}};
  }
  // OMP has a real auto-approve launch flag. OpenCode has none for `acp`;
  // its full access overrides OpenCode 2 permissions through a per-process
  // config layer, and all ACP permission asks are auto-approved below.
  const isOmpAgent = isOmpEngine(id);
  const isOpenCodeAgent = isOpenCodeEngine(id);
  const ctrlPromptPieces = ctrl.enabled
    ? [ctrl.prompt?.customSystemPrompt, ctrl.prompt?.developerInstructions].map(s => String(s || "").trim()).filter(Boolean)
    : [];
  if (isOmpAgent) {
    if (providerInfo?.id && gatewayConfig?.token) {
      env.GALIAIS_GATEWAY_TOKEN = gatewayConfig.token;
    }
    const args = Array.isArray(effectiveManifest.launch?.args) ? [...effectiveManifest.launch.args] : ["acp"];
    if (launchOpts.bypassPermissions === true && !args.includes("--auto-approve")) args.unshift("--auto-approve");
    const ompCwd = cwd || path.join(HOME, "workspace");
    if (!args.includes("--cwd")) args.push("--cwd", ompCwd);
    if (!args.includes("--append-system-prompt")) {
      const ompPromptParts = [sessionCwdGuidance(ompCwd), ...ctrlPromptPieces];
      args.push("--append-system-prompt", ompPromptParts.join("\n\n"));
    }
    effectiveManifest = {...effectiveManifest, launch: {...effectiveManifest.launch, args}};
  }
  if (isOpenCodeAgent) {
    const openCodeCwd = cwd || path.join(HOME, "workspace");
    const config = parseOpenCodeConfigContent(env.OPENCODE_CONFIG_CONTENT);
    if (providerInfo?.id) {
      if (gatewayConfig?.token) env.GALIAIS_GATEWAY_TOKEN = gatewayConfig.token;
      const gw = buildOpenCodeGatewayConfig(providerInfo, id, sessionId);
      // OpenCode v2.5+ normalizer flags a conflict diagnostic if both legacy `provider` and native `providers` define the same key.
      config.providers = {
        ...(config.providers && typeof config.providers === "object" && !Array.isArray(config.providers) ? config.providers : {}),
        [gw.providerKey]: gw.native,
      };
    }
    if (launchOpts.bypassPermissions === true) {
      config.permissions = [
        {action: "*", resource: "*", effect: "allow"},
        {action: "read", resource: "*", effect: "allow"},
        {action: "edit", resource: "*", effect: "allow"},
        {action: "shell", resource: "*", effect: "allow"},
        {action: "webfetch", resource: "*", effect: "allow"},
        {action: "external_directory", resource: "*", effect: "allow"},
      ];
    }
    const instructionFile = await ensureOpenCodeWorkdirInstruction(id, env, openCodeCwd, sessionId, ctrlPromptPieces);
    const instructions = Array.isArray(config.instructions) ? config.instructions.filter(item => item !== instructionFile) : [];
    config.instructions = [...instructions, instructionFile];
    env.OPENCODE_CONFIG_CONTENT = JSON.stringify(config);
  }
  if (isPiEngine(effectiveManifest)) {
    const piCwd = cwd || path.join(HOME, "workspace");
    const piArgs = Array.isArray(effectiveManifest.launch?.args) ? [...effectiveManifest.launch.args] : ["--mode", "rpc"];
    if (!piArgs.includes("--append-system-prompt")) {
      const piPromptParts = [sessionCwdGuidance(piCwd), ...ctrlPromptPieces];
      if (!ctrl.enabled || ctrl.prompt?.includeGaliaisArtifactsPrompt !== false) {
        piPromptParts.push((ctrl.enabled && ctrl.prompt?.galiaisArtifactsPromptOverride?.trim()) || DEFAULT_GALIAIS_ARTIFACTS_PROMPT);
      }
      piArgs.push("--append-system-prompt", piPromptParts.join("\n\n"));
    }
    if (ctrl.enabled && ctrl.tools?.mode === "allowlist" && Array.isArray(ctrl.tools.allowedTools) && ctrl.tools.allowedTools.length && !piArgs.includes("--tools")) {
      piArgs.push("--tools", ctrl.tools.allowedTools.join(","));
    }
    effectiveManifest = {...effectiveManifest, launch: {...effectiveManifest.launch, args: piArgs}};
  }
  const proto = useAgyStreamJson ? "agy-stream-json" : (effectiveManifest.protocol || "exec-stream");
  const driverGeneration = ++nextDriverGeneration;
  const liveContextBackend = isOmpAgent ? "omp" : (isOpenCodeAgent ? "opencode2" : "");
  const probeLiveContextUsage = createLiveContextProbe({agentId: id, backend: liveContextBackend, sessionId, sessionKey: key});
  const onEvent = (turn, evt) => {
    // 恢复历史会话期间抑制 ACP 历史重放，防止前端重复拼接整段聊天记录
    if (replayingSessions.has(key)) return;
    if (evt.kind === "agy-internal-retry" && evt.info) {
      if (evt.noticeOnly) return;
      if (turn && !turn.cancelled) {
        const info = evt.info;
        const reasonLabel = formatAcpNetworkReason(info.reason);
        const focusMsg = `${reasonLabel}，Antigravity 正在重试 · 第 ${info.attempt} 次`;
        rollbackUncommittedTurnStep(turn);
        notify("agent/event", {
          agentId: id,
          sessionId,
          ...(turn?.turnId ? {turnId: turn.turnId} : {}),
          kind: "thought-reset",
          discardPartial: true,
          discardUncommittedStep: true,
          attempt: info.attempt,
          focus: focusMsg,
        });
      }
      return;
    }
    if (evt.kind === "agy-step-error") {
      if (turn && !turn.cancelled) {
        const reasonLabel = evt.reason ? formatAcpNetworkReason(evt.reason) : "";
        rollbackUncommittedTurnStep(turn);
        notify("agent/event", {
          agentId: id,
          sessionId,
          ...(turn?.turnId ? {turnId: turn.turnId} : {}),
          kind: "thought-reset",
          discardPartial: true,
          discardUncommittedStep: true,
          ...(reasonLabel ? {focus: `${reasonLabel}，正在重试当前步骤…`} : {}),
        });
      }
      return;
    }
    if (evt.kind === "opencode-child-update") {
      notify("agent/event", {
        agentId: id,
        sessionId,
        ...(turn?.turnId ? {turnId: turn.turnId} : {}),
        kind: "opencode-child-update",
        childSessionId: evt.childSessionId || null,
        parentSessionId: evt.parentSessionId || null,
        update: evt.update || null,
      });
      return;
    }
    if (evt.kind === "omp-lifecycle") {
      const m = String(evt.method || "");
      const p = evt.params && typeof evt.params === "object" ? evt.params : {};
      if (m.includes("compaction/start")) {
        notify("agent/event", {agentId: id, sessionId, ...(turn?.turnId ? {turnId: turn.turnId} : {}), kind: "acp-update", update: {sessionUpdate: "focus_update", focus: "正在压缩历史上下文…"}});
      } else if (m.includes("compaction/end")) {
        if (turn) probeLiveContextUsage(turn);
        const aborted = Boolean(p.aborted);
        notify("agent/event", {agentId: id, sessionId, ...(turn?.turnId ? {turnId: turn.turnId} : {}), kind: "notice", text: aborted ? "上下文压缩已取消" : "上下文已压缩", error: false});
      } else if (m.includes("retry/start")) {
        const attempt = p.attempt ? ` · 第 ${p.attempt} 次` : "";
        notify("agent/event", {agentId: id, sessionId, ...(turn?.turnId ? {turnId: turn.turnId} : {}), kind: "acp-update", update: {sessionUpdate: "focus_update", focus: `OMP 正在自动重试${attempt}…`}});
      } else if (m.includes("retry/end") && p.success === false && p.error) {
        notify("agent/event", {agentId: id, sessionId, ...(turn?.turnId ? {turnId: turn.turnId} : {}), kind: "notice", text: `OMP 重试未成功：${String(p.error).slice(0, 200)}`, error: true});
      }
      return;
    }
    if (evt.kind === "pi-editor-text") {
      notify("agent/event", {agentId: id, sessionId, ...(turn?.turnId ? {turnId: turn.turnId} : {}), kind: "pi-editor-text", text: String(evt.text ?? "")});
      return;
    }
    const upd = evt.update;
    let activeItemId = null;
    if (turn && upd) {
      if (upd.sessionUpdate === "agent_thought_chunk") {
        const chunk = typeof upd.content?.text === "string" ? upd.content.text : (typeof upd.text === "string" ? upd.text : "");
        if (chunk) {
          const now = Date.now();
          turn.serverAccepted = true;
          turn.currentMessage = null;
          if (!turn.firstTokenAt) turn.firstTokenAt = now;
          turn.lastTokenAt = now;
          if (!turn.stepFirstTokenAt) turn.stepFirstTokenAt = now;
          turn.stepLastTokenAt = now;
          turn.stepThoughtChars = (turn.stepThoughtChars || 0) + chunk.length;
          turn.stepOutChars = (turn.stepOutChars || 0) + chunk.length;
          if (!turn.currentThought) {
            const seq = turn.nextThoughtSeq || 0;
            turn.nextThoughtSeq = seq + 1;
            turn.currentThought = {
              id: `thought-${turn.turnId || now}-${seq}`,
              text: "",
              startedAtMs: now,
              completedAtMs: null,
            };
            turn.thoughts.push(turn.currentThought);
            turn.timelineOrder.push({type: "thought", ref: turn.currentThought});
          }
          turn.currentThought.text += chunk;
          activeItemId = turn.currentThought.id;
        }
      } else if (upd.sessionUpdate === "agent_thought_complete") {
        if (turn.currentThought) {
          turn.currentThought.completedAtMs ||= Date.now();
          turn.currentThought = null;
        }
      } else if (upd.sessionUpdate === "agent_message_complete") {
        turn.currentMessage = null;
      } else if (upd.sessionUpdate === "agent_message_chunk") {
        const now = Date.now();
        turn.serverAccepted = true;
        if (turn.currentThought && !turn.currentThought.completedAtMs) {
          turn.currentThought.completedAtMs = now;
          turn.currentThought = null;
        }
        if (typeof upd.content?.text === "string" && upd.content.text.length > 0) {
          if (isSyntheticInterruptMessageText(upd.content.text)) {
            turn.currentMessage = null;
            return;
          }
          if (isSoftAgentErrorReply(upd.content.text)) {
            turn.currentMessage = null;
            turn.softError = {
              raw: upd.content.text.trim(),
              message: stripSoftErrorPrefix(upd.content.text) || upd.content.text.trim(),
              retryable: isSoftNetworkReply(upd.content.text),
              httpStatus: extractHttpStatusFromSoftError(upd.content.text),
            };
            return;
          }
          if (upd.content.text.trim()) turn.softError = null;
          if (!turn.firstTokenAt) turn.firstTokenAt = now;
          turn.lastTokenAt = now;
          if (!turn.stepFirstTokenAt) turn.stepFirstTokenAt = now;
          turn.stepLastTokenAt = now;
          turn.stepOutChars = (turn.stepOutChars || 0) + upd.content.text.length;
          if (!turn.currentMessage) {
            const seq = turn.nextAgentSeq || 0;
            turn.nextAgentSeq = seq + 1;
            turn.currentMessage = {
              id: `agent-${turn.turnId || now}-${seq}`,
              text: "",
              ts: now,
            };
            turn.timelineOrder.push({type: "agent", ref: turn.currentMessage});
          }
          turn.currentMessage.text += upd.content.text;
          turn.text += upd.content.text;
          turn.hasStreamedAgent = true;
          activeItemId = turn.currentMessage.id;
        }
      } else if (upd.sessionUpdate === "tool_call" || upd.sessionUpdate === "tool_call_update") {
        const now = Date.now();
        turn.serverAccepted = true;
        const isStart = upd.sessionUpdate === "tool_call";
        const tid = String(upd.toolCallId || `anon-${turn.toolMap.size}`);
        if (!turn.metaToolIds) turn.metaToolIds = new Set();
        const isMetaTool = turn.metaToolIds.has(tid) || isAcpMetaToolName(upd.title);
        if (isMetaTool) {
          // 元工具（update_steps / update_focus / task_boundary）闭合当前思考与正文气泡避免跨步粘连，
          // 但绝不调用 commitTurnStep，确保单步断连重试时仍能完整回滚未提交思考。
          if (isStart) {
            if (turn.currentThought) {
              turn.currentThought.completedAtMs ||= now;
              turn.currentThought = null;
            }
            turn.currentMessage = null;
          }
          turn.metaToolIds.add(tid);
          recordTurnToolUpdate(turn, tid, upd, now);
          if (turn.focusText && normalizeAcpMetaToolName(turn.metaToolNames?.get(tid) || upd.title) === "update_focus") {
            notify("agent/event", {agentId: id, sessionId, ...(turn?.turnId ? {turnId: turn.turnId} : {}), kind: "acp-update", update: {sessionUpdate: "focus_update", focus: turn.focusText}});
          }
        } else {
          if (isStart) {
            if (turn.currentThought) {
              turn.currentThought.completedAtMs ||= now;
              turn.currentThought = null;
            }
            turn.currentMessage = null;
          }
          const st = String(upd.status || (isStart ? "in_progress" : "")).toLowerCase();
          if (isStart) {
            if (turn.activeTools.size === 0 && !turn.toolActiveSince) turn.toolActiveSince = now;
            turn.activeTools.add(tid);
          } else if (st === "completed" || st === "failed") {
            if (upd.toolCallId) turn.activeTools.delete(String(upd.toolCallId));
            else turn.activeTools.clear();
            if (turn.activeTools.size === 0 && turn.toolActiveSince > 0) {
              const deltaToolMs = Math.max(0, Date.now() - turn.toolActiveSince);
              turn.toolElapsedMs += deltaToolMs;
              turn.stepToolElapsedMs = (turn.stepToolElapsedMs || 0) + deltaToolMs;
              turn.toolActiveSince = 0;
              // 工具执行完毕后下一轮 LLM API 请求即将发出，更新步骤起始时间基准
              if (turn.awaitingNextStepStart) {
                turn.stepStartedAt = Date.now();
                turn.stepToolElapsedMs = 0;
                turn.awaitingNextStepStart = false;
              }
            }
          }
          // 记录工具调用轨迹、实时步骤与焦点状态，确保重开会话后完整还原时间线
          recordTurnToolUpdate(turn, tid, upd, now);
          commitTurnStep(turn);
          if (isStart && typeof turn.syncAgyDbUsageLive === "function") {
            void turn.syncAgyDbUsageLive();
          }
          if (!isStart && (st === "completed" || st === "failed") && typeof turn.scanBrainArtifacts === "function") {
            void turn.scanBrainArtifacts();
          }
        }
      } else if (upd.sessionUpdate === "plan") {
        recordTurnPlanUpdate(turn, upd);
        if (turn.planMap.size > 0) commitTurnStep(turn);
      } else if (upd.sessionUpdate === "usage_update") {
        const now = Date.now();
        if (typeof upd.used === "number") turn.usageEnd = upd.used;
        if (typeof upd.size === "number" && upd.size > 0) turn.contextWindow = upd.size;
        const agyTurnUsage = !turn.finished ? extractAgyTurnUsage(upd) : null;
        const exactStepUsage = agyTurnUsage ? computeAgyStepDelta(agyTurnUsage, turn.prevAcpTurnUsage) : null;
        if (agyTurnUsage) { turn.prevAcpTurnUsage = agyTurnUsage; turn.acpTurnUsage = agyTurnUsage; }
        // agy acp 每次模型 API 请求完成后都会下发一条 used > 0 的 usage_update，记录单步耗时/TTFT/上下文供逐请求入账
        // contextOnly 用于 pi/omp/opencode2 的轮内实时刷新，只更新上下文占用，不参与逐步骤入账，也不能作为本轮 token 基线
        if (!turn.finished && typeof upd.used === "number" && upd.used > 0 && upd.contextOnly !== true) {
          if (turn.usageStart === null) turn.usageStart = upd.used;
          const sStart = turn.stepStartedAt || now;
          const wallMs = Math.max(1, now - sStart);
          const sToolMs = Math.min(wallMs, turn.stepToolElapsedMs || 0);
          const apiMs = Math.max(1, wallMs - sToolMs);
          const sFirst = turn.stepFirstTokenAt || 0;
          const sLast = turn.stepLastTokenAt || 0;
          const sTtft = sFirst > sStart ? Math.min(apiMs, Math.max(1, sFirst - sStart)) : 0;
          const sGenRaw = sFirst > 0 && sLast > sFirst ? (sLast - sFirst) : 0;
          const sGen = Math.max(0, Math.min(apiMs - sTtft, sGenRaw - Math.min(sGenRaw, sToolMs)));
          if (!Array.isArray(turn.llmSteps)) turn.llmSteps = [];
          const stepEntry = {
            endedAt: now, used: upd.used,
            contextWindow: typeof upd.size === "number" && upd.size > 0 ? upd.size : (turn.contextWindow || 0),
            apiMs, ttftMs: sTtft, genMs: sGen, streamed: sFirst > 0,
            outChars: turn.stepOutChars || 0, thoughtChars: turn.stepThoughtChars || 0,
            ...(exactStepUsage ? {exactStepUsage} : {}),
          };
          const stepIdx = turn.llmSteps.length;
          turn.llmSteps.push(stepEntry);
          if (typeof turn.recordStepLive === "function") {
            void turn.recordStepLive(stepEntry, stepIdx);
          }
          turn.stepStartedAt = now;
          turn.stepFirstTokenAt = 0;
          turn.stepLastTokenAt = 0;
          turn.stepToolElapsedMs = 0;
          turn.stepOutChars = 0;
          turn.stepThoughtChars = 0;
          turn.awaitingNextStepStart = true;
        }
      }
      if (isOmpAgent || isOpenCodeAgent) probeLiveContextUsage(turn);
    }
    // Keep the persisted session metadata in sync so reopening a session still
    // exposes available commands, title, or post-compaction context without waiting.
    if (upd?.sessionUpdate === "available_commands_update" && Array.isArray(upd.availableCommands)) {
      const liveRecord = sessions.get(key);
      if (liveRecord) {
        liveRecord.commands = upd.availableCommands;
        void saveSession(liveRecord).catch(() => {});
      }
    }
    let effectiveUpd = enrichAgyUsageUpdate(upd);
    if (upd?.sessionUpdate === "session_info_update" || upd?.sessionUpdate === "session_title_update") {
      const liveRecord = sessions.get(key);
      const titleRes = applyIncomingSessionTitleUpdate(liveRecord, upd, {isAgy: isAgyEngine(id)});
      if (titleRes.changed && liveRecord) {
        void saveSession(liveRecord).catch(() => {});
        if (!deletedSessions.has(key)) {
          notify("agent/event", {agentId: id, sessionId, kind: "session-title", title: titleRes.title});
        }
      }
      if (!titleRes.forwardUpdate) return;
      effectiveUpd = titleRes.forwardUpdate;
    }
    if (upd?.sessionUpdate === "compaction_update" || upd?.sessionUpdate === "compaction_summary_chunk" || upd?._meta?.["opencode/compaction"]) {
      if (turn && (isOmpAgent || isOpenCodeAgent)) probeLiveContextUsage(turn);
      const compactUsed = Number(upd?.used ?? upd?._meta?.["opencode/compaction"]?.used ?? -1);
      if (compactUsed >= 0) {
        const liveRecord = sessions.get(key);
        if (liveRecord) {
          liveRecord.lastContextUsed = compactUsed;
          void saveSession(liveRecord).catch(() => {});
        }
      }
    }
    if (!turn && upd?.sessionUpdate === "usage_update" && typeof upd.used === "number") {
      const liveRecord = sessions.get(key);
      if (liveRecord) {
        liveRecord.lastContextUsed = upd.used;
        if (typeof upd.size === "number" && upd.size > 0) liveRecord.lastContextWindow = upd.size;
        void saveSession(liveRecord).catch(() => {});
      }
    }
    // 将 ACP diff 块中庞大的整文件 oldText/newText 预计算为紧凑 unified diff 后再转发给前端，避免 Socket 传输与主线程卡顿；
    // 同时在首次观测到某文件 diff 时捕获写前检查点，使直接修改磁盘的 Agent 同样支持聊天页单文件一键撤回。
    let forwardEvt = effectiveUpd && (activeItemId || effectiveUpd !== upd)
      ? {...evt, update: activeItemId ? {...effectiveUpd, itemId: activeItemId} : effectiveUpd}
      : evt;
    if (upd && (upd.sessionUpdate === "tool_call" || upd.sessionUpdate === "tool_call_update") && Array.isArray(upd.content) && upd.content.some(b => String(b?.type || "").toLowerCase() === "diff" && (b.oldText !== undefined || b.newText !== undefined) && !b.diff)) {
      if (turn && !turn.capturedCheckpoints) turn.capturedCheckpoints = new Set();
      const baseCwd = cwd || path.join(HOME, "workspace");
      const compactContent = upd.content.map(b => {
        if (String(b?.type || "").toLowerCase() !== "diff" || !b.path || b.diff) return b;
        const oldStr = String(b.oldText || "");
        const newStr = String(b.newText || "");
        const resolvedFile = path.resolve(baseCwd, String(b.path));
        const cpKey = `${upd.toolCallId || "diff"}:${resolvedFile}`;
        if ((resolvedFile === HOME || resolvedFile.startsWith(HOME + "/")) && (!turn || !turn.capturedCheckpoints.has(cpKey))) {
          if (turn) turn.capturedCheckpoints.add(cpKey);
          const existedBefore = b.oldText !== null && b.oldText !== undefined && !(oldStr === "" && newStr.length > 0 && String(b.kind || "").toLowerCase() === "add");
          captureFileCheckpoint(resolvedFile, {
            sessionId,
            originalContent: existedBefore ? oldStr : null,
          }).catch(() => {});
        }
        return {
          type: "diff",
          path: String(b.path),
          kind: !oldStr && newStr ? "add" : (oldStr && !newStr ? "delete" : "update"),
          diff: computeUnifiedDiff(b.path, oldStr, newStr),
        };
      });
      forwardEvt = {...evt, update: {...upd, content: compactContent}};
    }
    notify("agent/event", {...forwardEvt, agentId: id, sessionId, ...(turn?.turnId ? {turnId: turn.turnId} : {})});
  };
  const liveBypass = () => effectiveSessionBypass(sessions.get(key), launchOpts);
  const autoAllowPermission = params => {
    if (!liveBypass()) return null;
    const options = Array.isArray(params?.options) ? params.options : [];
    const allow = options.find(option => option.kind === "allow_always")
      || options.find(option => option.kind === "allow_once")
      || options.find(option => /allow|approve|accept|yes/i.test(String(option?.name || "")));
    if (allow?.optionId) return {outcome: {outcome: "selected", optionId: allow.optionId}};
    return {outcome: {outcome: "cancelled"}};
  };
  const handlePermissionRequest = async (turn, isCurrent, agentId, params) => {
    const live = sessions.get(key);
    const gate = evaluateHubPreToolUse(params, {
      agentId, sessionId, cwd: cwd || path.join(HOME, "workspace"), homeDir: HOME,
      mode: live?.mode || launchOpts?.mode || "",
      readOnly: Boolean(launchOpts?.readOnly || (live?.botSession && live?.mode === "plan")),
      bypassPermissions: liveBypass(),
      isRemote: Boolean(effectiveManifest._isRemote), isBotSession: Boolean(live?.botSession),
    });
    if (gate.action === PreToolAction.DENY) return buildPermissionDenyDecision(params, gate.reason);
    if (gate.action !== PreToolAction.ASK) { const auto = autoAllowPermission(params); if (auto) return auto; }
    try {
      const decision = await askClient("agent/requestPermission", {...params, agentId, sessionId, turnId: turn?.turnId, ...(gate.action === PreToolAction.ASK ? {gateNotice: gate.reason} : {})});
      return isCurrent() ? decision : {outcome: {outcome: "cancelled"}};
    } catch { return {outcome: {outcome: "cancelled"}}; }
  };
  let drv;
  if (proto === "agy-stream-json") {
    drv = new AgyStreamJsonDriver({
      agentId: id,
      binary: antigravityInstallation.binary,
      env,
      cwd: cwd || path.join(HOME, "workspace"),
      launchOpts,
      providerInfo,
      onEvent,
    });
  } else if (proto === "acp") {
    drv = new AcpDriver({
      agentId: id,
      manifest: effectiveManifest,
      env,
      cwd: activeAgyRemote ? HOME : cwd || path.join(HOME, "workspace"),
      sessionId,
      readOnly: () => Boolean(launchOpts?.readOnly || (sessions.get(key)?.botSession && sessions.get(key)?.mode === "plan")),
      bypassPermissions: liveBypass,
      sel: getSharedSecurityEventLog(HOME),
      onEvent,
      onPermissionRequest: handlePermissionRequest,
      onUserInputRequest: async (turn, isCurrent, agentId, params) => {
        try {
          const decision = await askClient("agent/requestUserInput", {...params, agentId, sessionId, turnId: turn.turnId});
          if (!isCurrent()) return {cancelled: true, answers: {}};
          if (turn && Array.isArray(turn.timelineOrder)) {
            const entries = [];
            const answers = decision?.answers && typeof decision.answers === "object" ? decision.answers : {};
            const qs = Array.isArray(params?.questions) ? params.questions : [];
            for (const [qi, q] of qs.entries()) {
              const qid = String(q?.id || q?.question || `q_${qi}`);
              const label = String(q?.header || q?.question || q?.title || qid).slice(0, 60);
              const val = answers[qid];
              if (val != null) {
                entries.push({label, value: Array.isArray(val) ? val.join("、") : String(val)});
              }
            }
            if (!entries.length) {
              for (const [k, v] of Object.entries(answers)) {
                entries.push({label: k, value: Array.isArray(v) ? v.join("、") : String(v)});
              }
            }
            turn.timelineOrder.push({
              type: "receipt",
              ref: {
                id: `receipt-q-${Date.now()}`,
                kind: "question",
                title: decision?.cancelled ? "已跳过提问" : `已回答 ${entries.length || qs.length || 1} 项问题`,
                entries,
                status: decision?.cancelled ? "declined" : "completed",
                ts: Date.now(),
              },
            });
          }
          return decision;
        } catch {
          return {cancelled: true, answers: {}};
        }
      },
      onElicitationRequest: async (turn, isCurrent, agentId, params) => {
        try {
          const decision = await askClient("agent/requestElicitation", {...params, agentId, sessionId, turnId: turn.turnId});
          if (!isCurrent()) return {action: "decline"};
          if (turn && Array.isArray(turn.timelineOrder)) {
            const action = String(decision?.action || "decline");
            const content = decision?.content && typeof decision.content === "object" ? decision.content : {};
            const schemaProps = params?.requestedSchema?.properties || params?.requested_schema?.properties || params?.schema?.properties || {};
            const entries = Object.entries(content).map(([k, v]) => ({
              label: String(schemaProps[k]?.title || k).slice(0, 60),
              value: Array.isArray(v) ? v.join("、") : String(v),
            }));
            turn.timelineOrder.push({
              type: "receipt",
              ref: {
                id: `receipt-e-${Date.now()}`,
                kind: "elicitation",
                title: action === "accept"
                  ? (params?.serverName ? `已提交 ${params.serverName} 表单` : "已提交补充信息")
                  : "已拒绝补充信息",
                entries,
                status: action === "accept" ? "completed" : "declined",
                ts: Date.now(),
              },
            });
          }
          return decision;
        } catch {
          return {action: "decline"};
        }
      },
      onExit: () => {
        if (drivers.get(key) === drv && drv.driverGeneration === driverGeneration) stopSessionDriver(key);
      },
    });
  } else if (proto === "pi-rpc") {
    const piSessionDir = path.join(sessionsDirForAgent(id), ".pi-sessions");
    const resolvedBin = await resolveBinary(effectiveManifest);
    const piManifest = resolvedBin
      ? {...effectiveManifest, launch: {...effectiveManifest.launch, command: resolvedBin}}
      : effectiveManifest;
    drv = new PiRpcDriver({
      agentId: id,
      manifest: piManifest,
      env,
      cwd: cwd || path.join(HOME, "workspace"),
      sessionId,
      sessionDir: piSessionDir,
      providerInfo,
      gatewayConfig,
      onEvent,
      onPermissionRequest: handlePermissionRequest,
      onUserInputRequest: async (turn, isCurrent, agentId, params) => {
        try {
          const decision = await askClient("agent/requestUserInput", {...params, agentId, sessionId, ...(turn?.turnId ? {turnId: turn.turnId} : {})});
          return isCurrent() ? decision : {cancelled: true, answers: {}};
        } catch {
          return {cancelled: true, answers: {}};
        }
      },
      onExit: () => {
        if (drivers.get(key) === drv && drv.driverGeneration === driverGeneration) stopSessionDriver(key);
      },
    });
  } else {
    drv = new CliBridgeDriver({agentId: id, manifest: effectiveManifest, env, onEvent});
  }
  drv.driverGeneration = driverGeneration;
  const {onPermissionRequest, onUserInputRequest, onElicitationRequest} = drv;
  drv.bindTurn = turn => {
    const turnId = turn?.turnId;
    if (turn) turn.driverGeneration = driverGeneration;
    const isCurrent = () => turn && !turn.cancelled && !drv.closed &&
      drivers.get(key) === drv && drv.driverGeneration === driverGeneration &&
      activeTurns.get(key) === turn && turn.turnId === turnId && turn.driverGeneration === driverGeneration;
    const isSafeOutOfTurnEvent = evt => {
      if (!evt || typeof evt !== "object") return false;
      if (evt.kind === "notice" || evt.kind === "pi-editor-text" || evt.kind === "omp-lifecycle") return true;
      const su = evt.update?.sessionUpdate;
      return su === "available_commands_update"
        || su === "config_option_update"
        || su === "session_info_update"
        || su === "session_title_update"
        || su === "usage_update"
        || su === "compaction_update";
    };
    drv.isCurrentTurn = isCurrent;
    drv.onEvent = evt => {
      if (isCurrent()) onEvent(turn, evt);
      else if (!drv.closed && drivers.get(key) === drv && drv.driverGeneration === driverGeneration && isSafeOutOfTurnEvent(evt)) {
        onEvent(null, evt);
      }
    };
    if (onPermissionRequest) drv.onPermissionRequest = (...args) => isCurrent()
      ? onPermissionRequest(turn, isCurrent, ...args) : {outcome: {outcome: "cancelled"}};
    if (onUserInputRequest) drv.onUserInputRequest = (...args) => isCurrent()
      ? onUserInputRequest(turn, isCurrent, ...args) : {cancelled: true, answers: {}};
    if (onElicitationRequest) drv.onElicitationRequest = (...args) => isCurrent()
      ? onElicitationRequest(turn, isCurrent, ...args) : {action: "decline"};
  };
  drv.bindTurn(activeTurns.get(key));
  drv._envKey = envKey;
  drv._sessionId = sessionId;
  drv._agyLogFile = agyLogFile;
  drv._forceHttp1 = forceHttp1;
  drivers.set(key, drv);
  ensureDriverIdleTimer();
  return drv;
}

// 按需低耗能空闲休眠定时器：仅在存在活跃 ACP 进程时挂载，全部退出后立即注销，实现空闲期 0Hz 零唤醒。
let driverIdleTimer = null;
let clientAttached = true;
let clientScreenOff = false;
let clientAppForeground = true;
function ensureDriverIdleTimer() {
  if (driverIdleTimer || drivers.size === 0) return;
  driverIdleTimer = setInterval(() => {
    if (drivers.size === 0) {
      clearInterval(driverIdleTimer);
      driverIdleTimer = null;
      return;
    }
    const now = Date.now();
    // 熄屏、切后台或离线时更积极释放空闲 ACP 子进程（缩短至 3 分钟），兼顾低耗能与 PRoot 进程数控制
    const effectiveIdleMs = (!clientAttached || clientScreenOff || !clientAppForeground) ? Math.min(IDLE_HIBERNATE_MS, 180_000) : IDLE_HIBERNATE_MS;
    for (const [key, drv] of drivers.entries()) {
      const busy = drv.activeProcs ? drv.activeProcs.size > 0 : (drv.pending && drv.pending.size > 0);
      const resumable = !drv.agentCapabilities || drv.agentCapabilities.loadSession === true;
      if (!busy && resumable && !busySessions.has(key) && !activeTurns.has(key) && now - (drv.lastActivity || 0) > effectiveIdleMs) {
        stopSessionDriver(key);
        notify("agents/hibernated", {agentId: drv.agentId, sessionId: drv._sessionId});
      }
    }
    if (drivers.size === 0 && driverIdleTimer) {
      clearInterval(driverIdleTimer);
      driverIdleTimer = null;
    }
  }, 60_000);
  driverIdleTimer.unref?.();
}

function resolveManifestOrNull(agentId) {
  validateAgentId(agentId);
  const m = manifests.get(agentId);
  if (m) return m;
  const plugDrv = pluginKernel?.drivers?.get(agentId);
  if (plugDrv && plugDrv.executable) {
    return {
      id: plugDrv.id,
      name: plugDrv.name,
      protocol: "plugin-driver",
      driverId: plugDrv.id,
      pluginId: plugDrv.pluginId,
      preinstalled: true,
      description: plugDrv.description || "",
    };
  }
  return null;
}

function checkBotDriver(m, binding, params) {
  if (binding == null) return;
  if (m.protocol !== "plugin-driver" || binding !== pluginKernel.botDriverBinding(m.id)) {
    throw new Error("Bot 驱动已变化，请重新选择插件");
  }
  if (params.allowDelegation || params.provider || params.apiKey || params.bypassPermissions ||
      params.mode && params.mode !== "plan") throw new Error("插件 Bot 仅支持本地只读讨论");
}

function requireManifest(agentId, actionLabel = "") {
  const m = resolveManifestOrNull(agentId);
  if (m) return m;
  const suffix = actionLabel ? `，无法${actionLabel}` : "";
  throw new Error(`Agent 或插件驱动「${agentId}」已卸载、停用或处于安全模式${suffix}。仍可查看、导出或删除历史会话`);
}

async function prepareNativeCli(cwd, options) {
  const {agentId, sessionId, model} = options;
  sessionFile(agentId, sessionId);
  const userEnv = await envSsh.loadEffectiveUserEnv(cwd, process.env.PATH || "");
  if (isAgyEngine(agentId)) {
    const record = await loadStoredSession(agentId, sessionId);
    if (!record?.remoteSessionId) throw new Error("请先发送一条消息，待 Antigravity 保存会话后再打开原生 CLI");
    if ((options.provider?.id || null) !== (record.providerId || null)) throw new Error("会话配置已更新，请重新打开");
    const env = baseEnv(requireManifest(agentId), options.provider, networkConfig, userEnv, options.apiKey, sessionId);
    const mergedRecord = Array.isArray(options.additionalDirectories) && options.additionalDirectories.length
      ? {...record, additionalDirectories: [...new Set([...(record.additionalDirectories || []), ...options.additionalDirectories])]}
      : record;
    const {args, effectiveModel} = agyConversationArgs(mergedRecord, options.provider);
    if (options.provider?.id && !effectiveModel) throw new Error("请填写目标服务商的模型 ID");
    // 与 stream-json 驱动写入同一会话的 settings 文件，原生终端按相同的自定义模型键解析 --model。
    const settingsFile = options.provider?.id ? await writeAgyCustomSettings(options.provider, effectiveModel, sessionId, env.HOME || HOME) : null;
    const modelOptions = agyModelOptions(env, record.effort, Boolean(options.provider?.id));
    return {argv: [antigravityInstallation.binary, ...(settingsFile ? ["--settings", settingsFile] : []), ...args, ...modelOptions.args],
      env: modelOptions.env};
  }
  const env = baseEnv(null, null, networkConfig, userEnv);
  if (agentId === "codex") {
    const {binary} = await resolveCliInstallation(agentId);
    if (typeof options.wire !== "string" || !options.wire.trim()) throw new Error("Codex 服务商标识无效");
    env.CODEX_HOME = process.env.CODEX_HOME || path.join(HOME, ".codex");
    const args = [binary, "-c", "thread_unload_delay_secs=0", "-c", "features.apps=false", "-c", "model_provider=" + JSON.stringify(options.wire)];
    if (options.baseUrl) {
      const url = new URL(options.baseUrl);
      if ((options.wire !== legacyName && !/^(?:galiais|galiais_[a-z0-9_-]+)$/i.test(options.wire)) || url.protocol !== "http:" ||
          url.hostname !== "127.0.0.1" || !url.port || url.username || url.password || url.search || url.hash ||
          !/^\/openai-responses\/[a-z0-9_-]+\/sid\/[a-f0-9-]+$/i.test(url.pathname)) throw new Error("Codex 会话网关地址无效");
      args.push("-c", "model_providers." + options.wire + ".base_url=" + JSON.stringify(url.href));
    }
    if (options.approvalPolicy) args.push("--ask-for-approval", options.approvalPolicy);
    if (typeof options.effort === "string" && /^[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$/.test(options.effort)) {
      args.push("-c", "model_reasoning_effort=" + JSON.stringify(options.effort));
    }
    if (model) args.push("--model", model);
    args.push("resume", sessionId);
    return {argv: args, env};
  }
  if (agentId === "claude") {
    const {binary} = await resolveCliInstallation(agentId);
    applyClaudeProviderEnv(env, options, sessionId);
    env.DISABLE_AUTOUPDATER = "1";
    const args = [binary, options.resume ? "--resume" : "--session-id", sessionId];
    if (model) args.push("--model", model);
    if (options.permissionMode) args.push("--permission-mode", options.permissionMode);
    if (options.effort) args.push("--effort", options.effort);
    return {argv: args, env};
  }
  if (isPiEngine(agentId)) {
    const m = requireManifest(agentId);
    const bin = await resolveBinary(m);
    if (!bin) throw new Error("尚未安装 Pi CLI，请先在「Agent 管理」中安装 Pi");
    const piEnv = baseEnv(m, options.provider || null, networkConfig, userEnv, options.apiKey || null, sessionId);
    const record = await loadStoredSession(agentId, sessionId).catch(() => null);
    const piSessionDir = path.join(sessionsDirForAgent(agentId), ".pi-sessions");
    await fs.mkdir(piSessionDir, {recursive: true, mode: 0o700}).catch(() => {});
    const args = [bin, "--session-dir", piSessionDir];
    if (options.provider?.id && gatewayConfig?.port > 0 && gatewayConfig?.token) {
      const baseAgentDir = piEnv.PI_CODING_AGENT_DIR || piAgentDirForAgent(agentId);
      const safeSid = String(sessionId || "tui").replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 64);
      const overlayDir = path.join(baseAgentDir, ".galiais-sessions", safeSid);
      const prepared = await preparePiGatewayAgentDir({
        agentId,
        baseAgentDir,
        overlayDir,
        providerInfo: options.provider,
        gatewayConfig,
        sessionId,
        modelId: model || options.provider.model || record?.model || null,
      });
      piEnv.PI_CODING_AGENT_DIR = prepared.overlayDir;
      piEnv.GALIAIS_GATEWAY_TOKEN = gatewayConfig.token;
      args.push("--provider", prepared.providerKey);
      if (prepared.defaultModelId) args.push("--model", prepared.defaultModelId);
    } else if (model) {
      args.push("--model", model);
    }
    const effort = typeof options.effort === "string" ? options.effort.trim().toLowerCase() : String(record?.effort || "").trim().toLowerCase();
    if (["off", "minimal", "low", "medium", "high", "xhigh", "max"].includes(effort)) {
      args.push("--thinking", effort);
    }
    if (record?.remoteSessionId && record.remoteSessionId.endsWith(".jsonl")) {
      args.push("--session", record.remoteSessionId);
    }
    return {argv: args, env: piEnv};
  }
  if (isOpenCodeEngine(agentId)) {
    const m = requireManifest(agentId);
    const bin = await resolveBinary(m);
    if (!bin) throw new Error("尚未安装 OpenCode CLI，请先在「Agent 管理」中安装 OpenCode");
    const ocEnv = baseEnv(m, options.provider || null, networkConfig, userEnv, options.apiKey || null, sessionId);
    const record = await loadStoredSession(agentId, sessionId).catch(() => null);
    const cfg = parseOpenCodeConfigContent(ocEnv.OPENCODE_CONFIG_CONTENT);
    let cfgDirty = false;
    if (options.provider?.id) {
      if (gatewayConfig?.token) ocEnv.GALIAIS_GATEWAY_TOKEN = gatewayConfig.token;
      const gw = buildOpenCodeGatewayConfig(options.provider, agentId, sessionId);
      cfg.providers = {
        ...(cfg.providers && typeof cfg.providers === "object" && !Array.isArray(cfg.providers) ? cfg.providers : {}),
        [gw.providerKey]: gw.native,
      };
      cfgDirty = true;
    }
    const wireModel = model ? toWireModel(agentId, options.provider?.id || record?.providerId, model) : "";
    if (wireModel) {
      cfg.model = wireModel;
      cfgDirty = true;
    }
    if (cfgDirty) ocEnv.OPENCODE_CONFIG_CONTENT = JSON.stringify(cfg);
    // OpenCode root TUI has no --model flag (passing it exits with CLI error);
    // --standalone ensures our per-process OPENCODE_CONFIG_CONTENT is honored instead of a shared daemon.
    const args = [bin, "--standalone"];
    if (options.bypassPermissions === true) args.push("--auto");
    if (record?.remoteSessionId) args.push("--session", record.remoteSessionId);
    return {argv: args, env: ocEnv};
  }
  if (isOmpEngine(agentId)) {
    const m = requireManifest(agentId);
    const bin = await resolveBinary(m);
    if (!bin) throw new Error("尚未安装 OMP CLI，请先在「Agent 管理」中安装 OMP");
    const ompEnv = baseEnv(m, options.provider || null, networkConfig, userEnv, options.apiKey || null, sessionId);
    const record = await loadStoredSession(agentId, sessionId).catch(() => null);
    if (options.provider?.id) {
      await syncUnifiedGatewayConfig(agentId, options.provider).catch(() => {});
      if (gatewayConfig?.token) ompEnv.GALIAIS_GATEWAY_TOKEN = gatewayConfig.token;
    }
    const args = [bin];
    if (options.bypassPermissions === true) args.push("--auto-approve");
    if (cwd) args.push("--cwd", cwd);
    if (record?.remoteSessionId) args.push("--resume", record.remoteSessionId);
    if (model) args.push("--model", toWireModel(agentId, options.provider?.id || record?.providerId, model));
    const effort = typeof options.effort === "string" ? options.effort.trim().toLowerCase() : String(record?.effort || "").trim().toLowerCase();
    if (["off", "minimal", "low", "medium", "high", "xhigh", "max"].includes(effort)) {
      args.push("--thinking", effort);
    }
    return {argv: args, env: ompEnv};
  }
  const binary = await resolveBinary(requireManifest(agentId));
  if (!binary) throw new Error("此 Agent 没有可用的原生 CLI");
  return {argv: [binary], env};
}

const devTools = createDevToolsHub({
  home: HOME, baseEnv, notify, prepareSshPtyLaunch: envSsh.prepareSshPtyLaunch,
  preparePtyEnv: async cwd => baseEnv(null, null, networkConfig, await envSsh.loadEffectiveUserEnv(cwd, process.env.PATH || "")),
});

async function invokePluginLlmViaGateway({pluginId, model = "", system = "", messages = [], maxTokens = 1024, temperature, signal = null}) {
  if (!gatewayConfig?.port || !gatewayConfig?.token) {
    throw new Error("本地统一服务商网关未就绪，请先配置并启用默认模型服务商");
  }
  const bound = [...providerBindings.values()].find(p => p && p.id);
  if (!bound?.id) throw new Error("尚未绑定可用模型服务商，无法执行插件 llm.invoke");
  const modelName = model || bound.defaultModel || bound.model || "default";
  const allMessages = [
    ...(system ? [{role: "system", content: system}] : []),
    ...messages,
  ];
  const url = `http://127.0.0.1:${gatewayConfig.port}/openai-chat/${encodeURIComponent(bound.id)}/v1/chat/completions`;
  const res = await fetch(url, {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${gatewayConfig.token}`,
      "X-PurrCat-Plugin": String(pluginId || ""),
    },
    body: JSON.stringify({
      model: modelName,
      messages: allMessages,
      max_tokens: maxTokens,
      stream: false,
      ...(temperature !== undefined ? {temperature} : {}),
    }),
    signal: signal ? AbortSignal.any([AbortSignal.timeout(60_000), signal]) : AbortSignal.timeout(60_000),
  });
  if (!res.ok) {
    const errText = await res.text().catch(() => "");
    throw new Error(`宿主模型调用失败 HTTP ${res.status}：${errText.slice(0, 200)}`);
  }
  const data = await res.json();
  const text = String(data?.choices?.[0]?.message?.content ?? data?.text ?? "");
  return {
    ok: true,
    text,
    model: data?.model || modelName,
    usage: data?.usage || null,
  };
}

const pluginKernel = new PluginKernel({
  home: HOME,
  onNotify: notify,
  onInvokeLlm: invokePluginLlmViaGateway,
});
const pluginMarketIdle = () => !activeTurns.size && !busySessions.size && !preparingPrompts.size && !pluginKernel.activeDriverRuns.size;
const pluginMarket = createPluginMarket({home: HOME, kernel: pluginKernel, canAutoUpdate: pluginMarketIdle});
pluginKernel.onRollbackSync = pluginId => pluginMarket.syncAfterRollback?.(pluginId);
let marketTimer;
function schedulePluginUpdates(delay = 30000) {
  clearTimeout(marketTimer);
  marketTimer = setTimeout(async () => {
    const idle = pluginMarketIdle() && !pluginKernel.state.safeMode;
    try {
      if (idle) {
        const {results} = await pluginMarket.autoUpdate({refresh: true});
        if (results.length) notify("plugins/updateResults", {results});
      }
    } catch (error) {
      console.error("插件自动检查失败", error.message);
    } finally { schedulePluginUpdates(idle ? 6 * 3600000 : 5 * 60000); }
  }, delay);
  marketTimer.unref();
}
const accountPoolStore = new AccountPoolStore({home: HOME});
const agyHiddenRouter = new AgyHiddenModelRouter({
  home: HOME,
  onTierDetected: (info) => {
    try {
      const live = inspectLiveAgentCredential("antigravity", HOME);
      if (!live.exists || !info?.tier) return;
      const res = accountPoolStore.updateAccountTier("antigravity", info.tier, null, {expectedCredHash: live.credHash});
      if (res?.changed) {
        notify("accounts/changed", {
          agentId: "antigravity",
          activeKey: res.key || null,
          tier: res.tier || null,
          reason: "tier_detected",
          t: Date.now(),
        });
      }
    } catch {}
  },
});
const profileRouters = new Map([["antigravity", agyHiddenRouter]]);
async function syncProfileRouter(id, needControl) {
  let router = profileRouters.get(id);
  if (!isHiddenRouterEnabled() && !needControl) {
    if (router) await router.stop();
    return;
  }
  if (!router) {
    const dirs = profileMgr.resolveProfilePaths(id, {baseHome: HOME});
    router = new AgyHiddenModelRouter({home: dirs.home, controlHome: HOME, agentId: id,
      geminiDir: dirs.geminiDir, dataDir: path.join(dirs.root, ".galiais")});
    router.configPath = agyHiddenRouter.configPath;
    profileRouters.set(id, router);
  }
  await router.ensureStarted({forceForAgentControl: needControl});
}
let pluginControlServer = null;
const selfBuildService = createSelfBuildService({home: HOME});
const studioOverrideService = createStudioOverrideService({
  home: HOME,
  isSafeMode: () => Boolean(pluginKernel.state?.safeMode),
  onChanged: active => notify("plugins/changed", {generationId: pluginKernel.generationId, studioOverrides: active}),
});

function isHiddenRouterEnabled() {
  const pluginSnap = pluginKernel.snapshot?.()?.plugins?.find?.(p => p.id === AGY_HIDDEN_PLUGIN_ID);
  if (pluginSnap && pluginSnap.enabled === false) return false;
  return Boolean(agyHiddenRouter.getConfig().enabled);
}

function mergeHiddenModelsIntoRawList(rawList) {
  const base = Array.isArray(rawList) ? [...rawList] : [];
  if (!isHiddenRouterEnabled()) return base;
  const existingBases = new Set();
  for (const m of base) {
    const id = String(m?.modelId || m?.id || "").trim().toLowerCase();
    if (!id) continue;
    existingBases.add(id);
    existingBases.add(splitAgyModelEffort(id).baseId);
  }
  for (const hm of AGY_HIDDEN_OFFICIAL_MODELS) {
    const hid = hm.id.toLowerCase();
    if (!existingBases.has(hid) && !existingBases.has(hid.replace(/-thinking$/, ""))) {
      base.push({modelId: hm.id, name: hm.name, hiddenOfficial: true, badge: hm.badge});
    }
  }
  return base;
}

const hostAutomation = Object.freeze({
  ...createMobileAutomation(askClient),
  ...createColabCliBridge({home: HOME}),
  async httpGet(rawUrl, opts = {}) {
    const t0 = Date.now();
    try {
      const res = await safeHttpsFetch(rawUrl, {
        method: "GET",
        headers: opts?.headers && typeof opts.headers === "object" ? opts.headers : {},
        timeoutMs: Math.max(1000, Math.min(30_000, Number(opts?.timeoutMs) || 7000)),
        maxBytes: 512 * 1024,
        signal: opts?.signal || null,
      });
      return {
        ok: res.ok,
        statusCode: res.status,
        latencyMs: res.latencyMs,
        truncated: Boolean(res.truncated),
        body: res.body.slice(0, 8192),
        json: res.json,
      };
    } catch (err) {
      return {
        ok: false,
        statusCode: 0,
        latencyMs: Date.now() - t0,
        body: "",
        json: null,
        error: String(err?.message || err).slice(0, 200),
      };
    }
  },
  async sshExec(host, command, opts = {}) {
    const target = String(host || "").trim();
    const cmd = String(command || "").trim();
    if (!/^[a-zA-Z0-9._@-]{1,64}$/.test(target) || !cmd) {
      throw new Error("无效的 SSH 主机名或命令");
    }
    const timeoutMs = Math.max(2000, Math.min(45_000, Number(opts?.timeoutMs) || 18_000));
    const {stdout, stderr} = await execFileAsync(
      "/usr/bin/ssh",
      ["-o", "ConnectTimeout=8", "-o", "BatchMode=yes", "--", target, cmd],
      {timeout: timeoutMs, maxBuffer: 512 * 1024, signal: opts?.signal},
    );
    return {ok: true, stdout: String(stdout || ""), stderr: String(stderr || "")};
  },
});

registerBuiltinHostPlugins(pluginKernel, {
  agentRuntime: {
    listManifests: () => [...manifests.keys()],
    activeSessionCount: () => sessions.size,
  },
  selfEvolution: {
    getControlInfo: () => pluginControlServer ? {socketPath: pluginControlServer.socketPath} : null,
    listSnapshots: id => pluginKernel.listSourceSnapshots(id),
    getSelfBuildConfig: () => selfBuildService.getConfig(),
  },
  usageLedger,
  extSync,
  devTools,
  envSsh,
  worktreeMgr,
  hostAutomation,
  agyHiddenRouter,
});

const DELEGATE_MCP_SCRIPT = "/opt/galiais-codex/android/delegate-mcp.mjs";
const hubDelegateTokenMap = new Map(); // token -> {agentId, sessionId, cwd}
const delegationJobs = new Map(); // jobId -> {jobId, token, parentKey, sourceAgent, sourceSessionId, targetAgent, description, model, effort, resumeSessionId, status, startedAt, finishedAt, ok, text, ownerPid, externalOwner, waiters: Set}
const MAX_STORED_DELEGATION_JOBS = 64;
const MAX_STORED_DELEGATION_TEXT_CHARS = 256_000;
const DELEGATION_JOBS_FILE = path.join(HOME, ".galiais", "run", "delegation-jobs.json");
let delegationJobsLoaded = false;
let delegationPersistTail = Promise.resolve();
let hubDelegateSockPath = null;
let hubDelegateServer = null;
let hubDelegateOpening = null;

function isPidAlive(pid) {
  const n = Number(pid);
  if (!Number.isInteger(n) || n <= 1) return false;
  try {
    process.kill(n, 0);
    return true;
  } catch (err) {
    return err?.code === "EPERM";
  }
}

function parseDelegationParentKey(parentKey, fallbackAgent = "", fallbackSessionId = "") {
  const raw = String(parentKey || "").trim();
  const idx = raw.indexOf(":");
  const parsedAgent = idx > 0 ? raw.slice(0, idx) : "";
  const parsedSession = idx > 0 ? raw.slice(idx + 1) : "";
  return {
    sourceAgent: String(fallbackAgent || parsedAgent || "").trim() || null,
    sourceSessionId: String(fallbackSessionId || parsedSession || "").trim() || null,
  };
}

function schedulePersistDelegationJobs() {
  delegationPersistTail = delegationPersistTail.then(async () => {
    try {
      const dir = path.dirname(DELEGATION_JOBS_FILE);
      await fs.mkdir(dir, {recursive: true, mode: 0o700});
      const snapshot = {
        version: 1,
        updatedAt: Date.now(),
        jobs: [...delegationJobs.values()]
          .sort((a, b) => b.startedAt - a.startedAt)
          .slice(0, MAX_STORED_DELEGATION_JOBS)
          .map(j => ({
            jobId: j.jobId,
            token: j.token || "",
            parentKey: j.parentKey || "",
            sourceAgent: j.sourceAgent || "",
            sourceSessionId: j.sourceSessionId || "",
            targetAgent: j.targetAgent || "",
            description: j.description || "",
            model: j.model || "",
            effort: j.effort || "",
            resumeSessionId: j.resumeSessionId || "",
            status: j.status,
            startedAt: j.startedAt,
            finishedAt: j.finishedAt,
            ok: j.ok === true,
            text: typeof j.text === "string" ? j.text.slice(0, MAX_STORED_DELEGATION_TEXT_CHARS) : "",
            ownerPid: j.ownerPid || process.pid,
            externalOwner: j.externalOwner === true,
          })),
      };
      const tmp = `${DELEGATION_JOBS_FILE}.${process.pid}.${randomBytes(4).toString("hex")}.tmp`;
      await fs.writeFile(tmp, JSON.stringify(snapshot), {encoding: "utf8", mode: 0o600});
      await fs.rename(tmp, DELEGATION_JOBS_FILE);
    } catch {}
  });
}

async function loadPersistedDelegationJobs() {
  if (delegationJobsLoaded) return;
  delegationJobsLoaded = true;
  try {
    const raw = await fs.readFile(DELEGATION_JOBS_FILE, "utf8");
    const parsed = JSON.parse(raw);
    const list = Array.isArray(parsed?.jobs) ? parsed.jobs : [];
    const now = Date.now();
    let dirty = false;
    for (const item of list) {
      if (!item || typeof item !== "object") continue;
      const jobId = String(item.jobId || "").trim();
      if (!jobId || delegationJobs.has(jobId)) continue;
      let status = item.status === "completed" || item.status === "failed" || item.status === "running"
        ? item.status
        : "failed";
      let ok = item.ok === true;
      let text = typeof item.text === "string" ? item.text.slice(0, MAX_STORED_DELEGATION_TEXT_CHARS) : "";
      let finishedAt = Number.isFinite(Number(item.finishedAt)) ? Number(item.finishedAt) : null;
      const ownerPid = Number.isInteger(Number(item.ownerPid)) ? Number(item.ownerPid) : null;
      if (status === "running") {
        const externalAlive = ownerPid && ownerPid !== process.pid && item.externalOwner === true && isPidAlive(ownerPid);
        if (!externalAlive) {
          status = "failed";
          ok = false;
          finishedAt = finishedAt || now;
          if (!text) text = "原 Agent Hub 进程已重启，委派任务未完成";
          dirty = true;
        }
      }
      const {sourceAgent, sourceSessionId} = parseDelegationParentKey(item.parentKey, item.sourceAgent, item.sourceSessionId);
      delegationJobs.set(jobId, {
        jobId,
        token: String(item.token || ""),
        parentKey: String(item.parentKey || (sourceAgent && sourceSessionId ? `${sourceAgent}:${sourceSessionId}` : "")),
        sourceAgent: sourceAgent || "",
        sourceSessionId: sourceSessionId || "",
        targetAgent: String(item.targetAgent || ""),
        description: String(item.description || ""),
        model: String(item.model || ""),
        effort: String(item.effort || ""),
        resumeSessionId: String(item.resumeSessionId || ""),
        status,
        startedAt: Number.isFinite(Number(item.startedAt)) ? Number(item.startedAt) : now,
        finishedAt,
        ok,
        text,
        ownerPid,
        externalOwner: item.externalOwner === true,
        waiters: new Set(),
      });
    }
    pruneDelegationJobs();
    if (dirty) schedulePersistDelegationJobs();
  } catch {}
}

function pruneDelegationJobs() {
  if (delegationJobs.size <= MAX_STORED_DELEGATION_JOBS) return;
  const finished = [...delegationJobs.values()]
    .filter(j => j.status !== "running")
    .sort((a, b) => (a.finishedAt || a.startedAt) - (b.finishedAt || b.startedAt));
  while (delegationJobs.size > MAX_STORED_DELEGATION_JOBS && finished.length > 0) {
    const oldest = finished.shift();
    if (oldest) delegationJobs.delete(oldest.jobId);
  }
}

function summarizeDelegationJob(job, {includeText = true, callerToken = ""} = {}) {
  const now = Date.now();
  const elapsedMs = Math.max(0, (job.finishedAt || now) - job.startedAt);
  const {sourceAgent, sourceSessionId} = parseDelegationParentKey(job.parentKey, job.sourceAgent, job.sourceSessionId);
  return {
    jobId: job.jobId,
    status: job.status,
    sourceAgent,
    sourceSessionId,
    targetAgent: job.targetAgent || "inherit",
    description: job.description || null,
    model: job.model || null,
    effort: job.effort || null,
    startedAt: job.startedAt,
    finishedAt: job.finishedAt,
    elapsedMs,
    ...(callerToken ? {sameSession: Boolean(job.token && job.token === callerToken)} : {}),
    ...(job.status !== "running" ? {ok: job.ok === true} : {}),
    ...(includeText && job.status !== "running" ? {text: job.text || ""} : {}),
  };
}

function recordExternalDelegationJob(params = {}) {
  const jobId = String(params.jobId || params.job_id || "").trim();
  if (!jobId || !/^[a-zA-Z0-9._:-]{1,128}$/.test(jobId)) {
    throw new Error("Invalid delegation jobId");
  }
  const existing = delegationJobs.get(jobId);
  const now = Date.now();
  const rawStatus = String(params.status || existing?.status || "running").trim().toLowerCase();
  const status = rawStatus === "completed" || rawStatus === "failed" || rawStatus === "running" ? rawStatus : "running";
  const sourceAgent = String(params.sourceAgent || existing?.sourceAgent || "").trim().toLowerCase().slice(0, 48);
  const sourceSessionId = String(params.sourceSessionId || existing?.sourceSessionId || "").trim().slice(0, 128);
  const parentKey = String(params.parentKey || existing?.parentKey || (sourceAgent && sourceSessionId ? `${sourceAgent}:${sourceSessionId}` : sourceAgent)).trim();
  const startedAt = Number.isFinite(Number(params.startedAt)) ? Number(params.startedAt) : (existing?.startedAt || now);
  const finishedAt = status === "running"
    ? null
    : (Number.isFinite(Number(params.finishedAt)) ? Number(params.finishedAt) : (existing?.finishedAt || now));
  const text = params.text !== undefined
    ? String(params.text ?? "").slice(0, MAX_STORED_DELEGATION_TEXT_CHARS)
    : (existing?.text || "");
  const ok = status === "running" ? false : (params.ok !== undefined ? params.ok === true : status === "completed");
  const ownerPid = Number.isInteger(Number(params.ownerPid)) ? Number(params.ownerPid) : (existing?.ownerPid || null);
  const job = existing || {
    jobId,
    token: "",
    parentKey,
    sourceAgent,
    sourceSessionId,
    targetAgent: "",
    description: "",
    model: "",
    effort: "",
    resumeSessionId: "",
    status: "running",
    startedAt,
    finishedAt: null,
    ok: false,
    text: "",
    ownerPid,
    externalOwner: true,
    waiters: new Set(),
  };
  job.parentKey = parentKey;
  job.sourceAgent = sourceAgent;
  job.sourceSessionId = sourceSessionId;
  if (params.targetAgent !== undefined) job.targetAgent = String(params.targetAgent || "").trim().toLowerCase().slice(0, 48);
  if (params.description !== undefined) job.description = String(params.description || "").trim().slice(0, 120);
  if (params.model !== undefined) job.model = String(params.model || "").trim().slice(0, 120);
  if (params.effort !== undefined) job.effort = String(params.effort || "").trim().toLowerCase().slice(0, 16);
  if (params.resumeSessionId !== undefined) job.resumeSessionId = String(params.resumeSessionId || "").trim().slice(0, 128);
  job.startedAt = startedAt;
  job.status = status;
  job.finishedAt = finishedAt;
  job.ok = ok;
  job.text = text;
  if (ownerPid) job.ownerPid = ownerPid;
  job.externalOwner = true;
  delegationJobs.set(jobId, job);
  if (status !== "running" && job.waiters.size > 0) {
    for (const resolveWaiter of job.waiters) resolveWaiter();
    job.waiters.clear();
  }
  pruneDelegationJobs();
  schedulePersistDelegationJobs();
  return job;
}

function validateAndResolveDelegateRequest(req, {allowUntokenized = false} = {}) {
  let ctx = null;
  if (typeof req.token === "string" && req.token.trim()) {
    ctx = hubDelegateTokenMap.get(req.token.trim()) || null;
    if (!ctx) throw new Error("委派会话令牌无效或会话已关闭");
  } else if (typeof req.delegateToken === "string" && req.delegateToken.trim()) {
    ctx = hubDelegateTokenMap.get(req.delegateToken.trim()) || null;
    if (!ctx) throw new Error("委派会话令牌无效或会话已关闭");
  } else if (allowUntokenized) {
    const fromAgent = typeof req.fromAgent === "string" && /^[a-z0-9_-]{1,48}$/i.test(req.fromAgent.trim())
      ? req.fromAgent.trim().toLowerCase()
      : "antigravity";
    const sid = typeof req.sessionId === "string" && req.sessionId.trim() ? req.sessionId.trim() : "";
    if (sid) {
      const rec = sessions.get(`${fromAgent}:${sid}`);
      if (rec && rec.allowDelegation === false) throw new Error("当前会话未开启跨 Agent 委派权限");
    }
    const cwd = typeof req.cwd === "string" && path.isAbsolute(req.cwd.trim()) ? req.cwd.trim() : path.join(HOME, "workspace");
    ctx = {agentId: fromAgent, sessionId: sid || `cli-${process.pid}`, cwd};
  } else {
    throw new Error("Invalid delegation request");
  }
  if (typeof req.task !== "string" || !req.task.trim() || req.task.length > 100_000) {
    throw new Error("Invalid delegation request");
  }
  const rawTarget = typeof req.targetAgent === "string" ? req.targetAgent.trim().toLowerCase() : "";
  if ((req.targetAgent != null && typeof req.targetAgent !== "string") || (rawTarget && !/^[a-z0-9_-]{1,48}$/.test(rawTarget))) {
    throw new Error("Invalid agent_id");
  }
  const targetAgent = rawTarget === "inherit" || rawTarget === "self" ? "" : rawTarget;
  const description = typeof req.description === "string" && req.description.trim() ? req.description.trim().slice(0, 120) : undefined;
  const model = typeof req.model === "string" && req.model.trim() ? req.model.trim().slice(0, 120) : undefined;
  const effort = typeof req.effort === "string" && req.effort.trim() ? req.effort.trim().slice(0, 48) : undefined;
  const rawTier = typeof req.serviceTier === "string" ? req.serviceTier : (typeof req.service_tier === "string" ? req.service_tier : "");
  const serviceTier = rawTier.trim() ? rawTier.trim().slice(0, 48) : undefined;
  const resumeSessionId = typeof req.resumeSessionId === "string" && req.resumeSessionId.trim() ? req.resumeSessionId.trim().slice(0, 128) : undefined;
  const readOnly = req.readOnly === true || req.read_only === true;
  return {
    ctx,
    token: String(req.token || req.delegateToken || "").trim(),
    delegateParams: {
      agentId: ctx.agentId,
      sessionId: ctx.sessionId,
      ...(targetAgent ? {targetAgent} : {}),
      task: req.task,
      cwd: (typeof req.cwd === "string" && path.isAbsolute(req.cwd.trim())) ? req.cwd.trim() : ctx.cwd,
      ...(description ? {description} : {}),
      ...(model ? {model} : {}),
      ...(effort ? {effort} : {}),
      ...(serviceTier ? {serviceTier} : {}),
      ...(resumeSessionId ? {resumeSessionId} : {}),
      ...(readOnly ? {readOnly: true} : {}),
    },
  };
}

function startDelegationJob(req, options = {}) {
  const {ctx, token, delegateParams} = validateAndResolveDelegateRequest(req, options);
  const jobId = `del-${randomBytes(6).toString("hex")}`;
  const parentKey = `${ctx.agentId}:${ctx.sessionId}`;
  const job = {
    jobId,
    token,
    parentKey,
    sourceAgent: ctx.agentId || "",
    sourceSessionId: ctx.sessionId || "",
    targetAgent: delegateParams.targetAgent || "",
    description: delegateParams.description || "",
    model: delegateParams.model || "",
    effort: delegateParams.effort || "",
    serviceTier: delegateParams.serviceTier || "",
    resumeSessionId: delegateParams.resumeSessionId || "",
    status: "running",
    startedAt: Date.now(),
    finishedAt: null,
    ok: false,
    text: "",
    ownerPid: process.pid,
    externalOwner: false,
    waiters: new Set(),
  };
  delegationJobs.set(jobId, job);
  pruneDelegationJobs();
  schedulePersistDelegationJobs();

  const activeDrv = drivers.get(parentKey);
  if (activeDrv && typeof activeDrv.activeClientRequests === "number") activeDrv.activeClientRequests++;
  Promise.resolve()
    .then(() => askClient("agent/delegate", delegateParams, 0))
    .then(
      res => {
        job.ok = res?.ok === true;
        job.text = String(res?.text ?? "").slice(0, MAX_STORED_DELEGATION_TEXT_CHARS);
        job.status = job.ok ? "completed" : "failed";
      },
      err => {
        job.ok = false;
        job.text = String(err?.message || err).slice(0, MAX_STORED_DELEGATION_TEXT_CHARS);
        job.status = "failed";
      },
    )
    .finally(() => {
      job.finishedAt = Date.now();
      if (activeDrv && typeof activeDrv.activeClientRequests === "number") {
        activeDrv.activeClientRequests = Math.max(0, activeDrv.activeClientRequests - 1);
        activeDrv.touchPromptWatchers?.("");
      }
      for (const resolveWaiter of job.waiters) resolveWaiter();
      job.waiters.clear();
      pruneDelegationJobs();
      schedulePersistDelegationJobs();
    });
  return job;
}

function waitForDelegationJob(jobId, timeoutMs = 0, callerToken = "") {
  const job = delegationJobs.get(String(jobId || "").trim());
  if (!job) throw new Error(`未找到委派任务：${jobId}`);
  if (job.status !== "running") return Promise.resolve(summarizeDelegationJob(job, {includeText: true, callerToken}));
  return new Promise(resolve => {
    let timer = null;
    const onDone = () => {
      if (timer) clearTimeout(timer);
      job.waiters.delete(onDone);
      resolve(summarizeDelegationJob(job, {includeText: true, callerToken}));
    };
    job.waiters.add(onDone);
    if (typeof timeoutMs === "number" && Number.isFinite(timeoutMs) && timeoutMs > 0) {
      timer = setTimeout(() => {
        job.waiters.delete(onDone);
        resolve({...summarizeDelegationJob(job, {includeText: false, callerToken}), timedOut: true});
      }, timeoutMs);
    }
  });
}

async function handleUnifiedDelegateAction(action, params = {}) {
  await loadPersistedDelegationJobs();
  const callerToken = String(params.delegateToken || params.token || "").trim();
  if (action === "delegateRecord") {
    const job = recordExternalDelegationJob(params);
    return summarizeDelegationJob(job, {includeText: false, callerToken});
  }
  if (action === "delegateStart") {
    const job = startDelegationJob(params, {allowUntokenized: true});
    return summarizeDelegationJob(job, {includeText: false, callerToken});
  }
  if (action === "delegateRun") {
    const job = startDelegationJob(params, {allowUntokenized: true});
    return await waitForDelegationJob(job.jobId, 0, job.token);
  }
  if (action === "delegateWait") {
    const rawSec = Number(params.timeoutSec ?? params.timeout_sec);
    const rawMs = Number(params.timeoutMs);
    const timeoutMs = Number.isFinite(rawMs) && rawMs > 0
      ? rawMs
      : (Number.isFinite(rawSec) && rawSec > 0 ? Math.round(rawSec * 1000) : 0);
    return await waitForDelegationJob(params.jobId || params.job_id, timeoutMs, callerToken);
  }
  if (action === "delegateStatus") {
    const jobId = String(params.jobId || params.job_id || "").trim();
    const job = delegationJobs.get(jobId);
    if (!job) throw new Error(`未找到委派任务：${jobId}`);
    return summarizeDelegationJob(job, {includeText: true, callerToken});
  }
  if (action === "delegateList") {
    const onlyCurrentSession = params.onlyCurrentSession === true || params.mine === true;
    const filterAgent = String(params.agent || params.sourceAgent || "").trim().toLowerCase();
    const filterStatus = String(params.status || "").trim().toLowerCase();
    const jobs = [...delegationJobs.values()]
      .filter(j => {
        if (onlyCurrentSession && callerToken && j.token && j.token !== callerToken) return false;
        if (filterAgent) {
          const {sourceAgent} = parseDelegationParentKey(j.parentKey, j.sourceAgent, j.sourceSessionId);
          const src = String(sourceAgent || "").toLowerCase();
          const tgt = String(j.targetAgent || "").toLowerCase();
          if (src !== filterAgent && tgt !== filterAgent) return false;
        }
        if (filterStatus && String(j.status || "").toLowerCase() !== filterStatus) return false;
        return true;
      })
      .sort((a, b) => b.startedAt - a.startedAt)
      .slice(0, MAX_STORED_DELEGATION_JOBS)
      .map(j => summarizeDelegationJob(j, {includeText: false, callerToken}));
    return {jobs, runningCount: jobs.filter(j => j.status === "running").length};
  }
  if (action === "delegateCancel") {
    const jobId = String(params.jobId || params.job_id || "").trim();
    const job = delegationJobs.get(jobId);
    if (!job) throw new Error(`未找到委派任务：${jobId}`);
    return {
      ...summarizeDelegationJob(job, {includeText: false, callerToken}),
      note: job.status === "running" ? "请在宿主子代理面板或停止父回合以中止运行中的子代理" : "任务已结束",
    };
  }
  throw new Error(`未知委派控制动作：${action}`);
}

async function handleUnifiedSessionControl(action, params = {}) {
  if (action === "sessionList") {
    return await listCrossEngineSessions({
      home: HOME,
      engine: params.engine || params.agent || "",
      query: params.query || "",
      limit: params.limit,
      liveHubSessions: sessions,
    });
  }
  if (action === "sessionRead") {
    return await readCrossEngineSession({
      home: HOME,
      ref: params.ref || params.link || params.sessionLink || "",
      engine: params.engine || params.agent || "",
      sessionId: params.sessionId || params.id || "",
      tail: params.tail,
      offset: params.offset,
      limit: params.limit,
      maxChars: params.maxChars ?? params.max_chars,
      includeTools: params.includeTools === true || params.include_tools === true,
      includeThoughts: params.includeThoughts === true || params.include_thoughts === true,
      query: params.query || "",
      liveHubSessions: sessions,
    });
  }
  throw new Error(`未知会话控制动作：${action}`);
}

function ensureHubDelegateServer() {
  if (hubDelegateServer && hubDelegateSockPath) return Promise.resolve(hubDelegateSockPath);
  if (!hubDelegateOpening) hubDelegateOpening = startHubDelegateServer().finally(() => { hubDelegateOpening = null; });
  return hubDelegateOpening;
}

async function startHubDelegateServer() {
  const runDir = path.join(HOME, ".galiais", "run");
  await fs.mkdir(runDir, {recursive: true, mode: 0o700});
  try { await fs.chmod(runDir, 0o700); } catch {}
  const preferred = path.join(runDir, `delegate-${process.pid}.sock`);
  hubDelegateSockPath = Buffer.byteLength(preferred, "utf8") <= 96
    ? preferred
    : `/tmp/galiais-hub-del-${process.pid}.sock`;
  await fs.rm(hubDelegateSockPath, {force: true}).catch(() => {});
  const srv = net.createServer(conn => {
    let buf = "";
    conn.setEncoding("utf8");
    conn.on("error", () => {});
    conn.on("data", chunk => {
      buf += chunk;
      if (Buffer.byteLength(buf, "utf8") > 256 * 1024) { conn.destroy(); return; }
      const nl = buf.indexOf("\n");
      if (nl < 0) return;
      let req;
      try { req = JSON.parse(buf.slice(0, nl)); } catch { conn.destroy(); return; }
      buf = "";
      const reply = v => { if (!conn.destroyed) conn.end(JSON.stringify(v) + "\n"); };
      const op = typeof req.op === "string" ? req.op : "run";
      if (op === "start" || op === "wait" || op === "status" || op === "list") {
        const tok = String(req.token || "").trim();
        if (op === "start" && (!tok || !hubDelegateTokenMap.has(tok))) {
          reply({ok: false, text: "Invalid delegation request"});
          return;
        }
        const actionMap = {start: "delegateStart", wait: "delegateWait", status: "delegateStatus", list: "delegateList"};
        Promise.resolve()
          .then(() => handleUnifiedDelegateAction(actionMap[op], req))
          .then(data => reply({ok: true, data, text: typeof data?.text === "string" ? data.text : JSON.stringify(data, null, 2)}))
          .catch(err => reply({ok: false, text: err?.message || String(err)}));
        return;
      }
      let job;
      try {
        job = startDelegationJob(req, {allowUntokenized: false});
      } catch (err) {
        reply({ok: false, text: err?.message || "Invalid delegation request"});
        return;
      }
      waitForDelegationJob(job.jobId, 0, job.token)
        .then(res => reply({ok: res.ok === true, text: res.text || "", jobId: res.jobId}))
        .catch(err => reply({ok: false, text: err?.message || String(err)}));
    });
  });
  await new Promise((resolve, reject) => { srv.once("error", reject); srv.listen(hubDelegateSockPath, resolve); });
  try { await fs.chmod(hubDelegateSockPath, 0o600); }
  catch (error) { srv.close(); throw error; }
  hubDelegateServer = srv;
  return hubDelegateSockPath;
}

function ensureSessionDelegateToken(agentId, sessionId, cwd) {
  for (const [existingToken, context] of hubDelegateTokenMap) {
    if (context.agentId === agentId && context.sessionId === sessionId) {
      context.cwd = cwd || context.cwd;
      return existingToken;
    }
  }
  const tok = randomBytes(24).toString("hex");
  hubDelegateTokenMap.set(tok, {agentId, sessionId, cwd: cwd || path.join(HOME, "workspace")});
  return tok;
}

async function mcpServersForSession(agentId, sessionId, cwd, allowDelegation) {
  const list = [];
  const builtinMode = await extSync.readBuiltinMcpMode().catch(() => "native");
  try {
    let managed = await extSync.loadMcpServersForAcp(agentId, cwd);
    // Antigravity / OpenCode / OMP 已自动读取各自全局配置文件，去除全局重复项避免每次 ACP 会话重复预热同名 stdio MCP 进程
    if (Array.isArray(managed) && managed.length) {
      let globalNames = [];
      if (isAgyEngine(agentId)) {
        const agyMcpPath = path.join(geminiDirForAgent(agentId), "config", "mcp_config.json");
        const rawCfg = await fs.readFile(agyMcpPath, "utf8").then(JSON.parse).catch(() => null);
        if (rawCfg?.mcpServers && typeof rawCfg.mcpServers === "object") globalNames = Object.keys(rawCfg.mcpServers);
      } else if (isOpenCodeEngine(agentId)) {
        const ocCfgPath = path.join(homeForAgent(agentId), ".config", "opencode", "opencode.json");
        const rawCfg = await fs.readFile(ocCfgPath, "utf8").then(JSON.parse).catch(() => null);
        const ocSrv = rawCfg?.mcp?.servers && typeof rawCfg.mcp.servers === "object" ? rawCfg.mcp.servers : null;
        if (ocSrv) globalNames = Object.keys(ocSrv);
      } else if (isOmpEngine(agentId)) {
        const ompMcpPath = path.join(ompAgentDirectoryForAgent(agentId), "mcp.json");
        const rawCfg = await fs.readFile(ompMcpPath, "utf8").then(JSON.parse).catch(() => null);
        if (rawCfg?.mcpServers && typeof rawCfg.mcpServers === "object") globalNames = Object.keys(rawCfg.mcpServers);
      }
      if (globalNames.length) managed = filterDuplicateAcpMcpServers(managed, globalNames);
    }
    if (Array.isArray(managed) && managed.length) {
      managed = [...managed].sort((a, b) => String(a?.name || "").localeCompare(String(b?.name || "")));
      if (resolveHarnessCapabilities(agentId).pruneUnstartableMcp) managed = pruneUnstartableMcpServers(managed).runnable;
      list.push(...managed);
    }
  } catch {}
  if (!allowDelegation) {
    for (const [token, context] of hubDelegateTokenMap) {
      if (context.agentId === agentId && context.sessionId === sessionId) hubDelegateTokenMap.delete(token);
    }
    return list;
  }
  const tok = ensureSessionDelegateToken(agentId, sessionId, cwd);
  // 原生模式下不向 ACP 注入 stdio `galiais` 子进程（直接由原生 `galiais delegate` CLI 走统一控制总线，无 3m0s MCP 超时）；
  // 仅 compat 兼容模式按需挂载重构后的 delegate-mcp.mjs（含异步 start/wait/status/list）。
  if (builtinMode !== "compat") return list;
  const sock = await ensureHubDelegateServer();
  list.push({
    name: "galiais",
    command: process.execPath,
    args: [DELEGATE_MCP_SCRIPT],
    env: [
      {name: "GALIAIS_DELEGATE_SOCKET", value: sock},
      {name: "GALIAIS_DELEGATE_TOKEN", value: tok},
    ],
  });
  return list;
}

const replayingSessions = new Set();

function setRecordRemoteSessionId(record, nextId) {
  if (!record || typeof record !== "object") return;
  const prev = String(record.remoteSessionId || "").trim();
  const next = nextId == null ? null : (String(nextId).trim() || null);
  if (prev && prev !== next) {
    const hist = Array.isArray(record.previousRemoteSessionIds) ? record.previousRemoteSessionIds.map(x => String(x || "").trim()).filter(Boolean) : [];
    const dedup = [prev, ...hist.filter(x => x !== prev && x !== next)].slice(0, 12);
    record.previousRemoteSessionIds = dedup;
  }
  record.remoteSessionId = next;
}

async function attachAcpSession(driver, record, options = {}) {
  await driver.start();
  if (driver._attachedSessionId === record.remoteSessionId && record.remoteSessionId) {
    const needAttachReconcile = Boolean(record.accountSyncRequired === true);
    const catalogMissing = isAgyEngine(record.agentId) && driver._modelCatalogLoaded === false;
    if (!needAttachReconcile && !catalogMissing) {
      if (record._pendingModelSync === true && record.model) {
        const concrete = isAgyEngine(record.agentId) && !record.providerId
          ? resolveAgyConcreteModel(record.model, record.effort, null, record.availableModels)
          : record.model;
        const targetModel = concrete || record.model;
        let syncErr = null;
        const setOk = typeof driver.setModel === "function"
          ? await driver.setModel(record.remoteSessionId, targetModel).then(() => true, (err) => { syncErr = err; return false; })
          : false;
        if (syncErr?.code === -32002) {
          driver._attachedSessionId = null;
        } else if (setOk) {
          delete record._pendingModelSync;
          const targetSplit = isAgyEngine(record.agentId) ? splitAgyModelEffort(targetModel) : null;
          if (Array.isArray(record.configOptions) && record.configOptions.length) {
            record.configOptions = updateConfigOptionValues(record.configOptions, {
              model: targetSplit?.baseId || record.model,
              ...(targetSplit?.effort ? {thought_level: targetSplit.effort} : {}),
            });
          }
          await saveSession(record).catch(() => {});
          return;
        } else if (typeof driver.setConfigOption === "function") {
          const fallbackVal = isAgyEngine(record.agentId) ? (splitAgyModelEffort(targetModel).baseId || record.model) : targetModel;
          const cfgRes = await driver.setConfigOption(record.remoteSessionId, "model", fallbackVal).catch((err) => {
            if (err?.code === -32002) driver._attachedSessionId = null;
            return null;
          });
          if (cfgRes) {
            delete record._pendingModelSync;
            if (Array.isArray(cfgRes?.configOptions)) record.configOptions = cfgRes.configOptions;
            else if (Array.isArray(record.configOptions) && record.configOptions.length) {
              record.configOptions = updateConfigOptionValues(record.configOptions, {model: fallbackVal});
            }
            await saveSession(record).catch(() => {});
            return;
          }
        }
        if (driver._attachedSessionId === record.remoteSessionId) return;
      } else {
        return;
      }
    }
  }
  const servers = record.launchOpts?.remoteEndpointId ? [] : await mcpServersForSession(record.agentId, record.id, record.cwd, record.allowDelegation === true);
  const extraDirs = Array.isArray(record.additionalDirectories) ? record.additionalDirectories : [];
  const agySessionMeta = !record.launchOpts?.remoteEndpointId && isAgyEngine(record.agentId)
    ? buildAgySessionMeta(readLaunchControlSync(record.agentId, {home: HOME}), HOME)
    : null;
  let meta = null;
  let createdFresh = false;
  if (record.remoteSessionId) {
    const canResume = Boolean(driver.agentCapabilities?.sessionCapabilities?.resume || driver.agentCapabilities?.loadSession);
    if (!canResume) {
      const created = await driver.newSession(record.cwd, servers, extraDirs, agySessionMeta);
      if (!created?.sessionId) throw new Error("Agent 未返回有效会话标识");
      setRecordRemoteSessionId(record, created.sessionId);
      if (Array.isArray(record.messages) && record.messages.length > 0) record.pendingContextBridge = true;
      meta = created;
      createdFresh = true;
    } else {
      const sessKey = `${record.agentId}:${record.id}`;
      replayingSessions.add(sessKey);
      try {
        meta = await driver.resumeSession(record.remoteSessionId, record.cwd, servers, extraDirs);
      } catch (resumeErr) {
        const msg = String(resumeErr?.message || "");
        if (!isAgyModelCatalogError(msg) && (resumeErr?.code === -32002 || missingNativeConversation(msg))) {
          const created = await driver.newSession(record.cwd, servers, extraDirs, agySessionMeta);
          if (!created?.sessionId) throw new Error("Agent 未返回有效会话标识");
          setRecordRemoteSessionId(record, created.sessionId);
          if (Array.isArray(record.messages) && record.messages.length > 0) record.pendingContextBridge = true;
          meta = created;
          createdFresh = true;
        } else {
          throw resumeErr;
        }
      } finally {
        replayingSessions.delete(sessKey);
      }
    }
  } else {
    const created = await driver.newSession(record.cwd, servers, extraDirs, agySessionMeta);
    if (!created?.sessionId) throw new Error("Agent 未返回有效会话标识");
    setRecordRemoteSessionId(record, created.sessionId);
    meta = created;
    createdFresh = true;
  }
  const normalizedMetaConfig = normalizeConfigOptionsForAgent(record.agentId, record.providerId, meta?.configOptions);
  if (Array.isArray(meta?.configOptions) && meta.configOptions.length > 0) {
    meta.configOptions = normalizedMetaConfig.configOptions;
    if (Object.keys(normalizedMetaConfig.aliases).length) record.acpConfigAliases = normalizedMetaConfig.aliases;
    else delete record.acpConfigAliases;
  }
  const configModels = modelsFromConfigOptions(meta?.configOptions);
  const loadedModelCount = Array.isArray(meta?.models?.availableModels) ? meta.models.availableModels.length : 0;
  const loadedModelCfgCount = configModels.length;
  const hasModelCatalog = loadedModelCount > 0 || loadedModelCfgCount > 0;
  driver._modelCatalogLoaded = hasModelCatalog;
  // Antigravity 在锁屏/后台断网期间冷启动时，session/resume 虽能从本地 SQLite 成功返回，
  // 但后端 loadCodeAssist/fetchAvailableModels 因 EPERM 失败导致内存模型表为空，继续发 prompt 必然触发
  // "failed to construct executor: unknown model key MODEL_PLACEHOLDER_...: model not found"。
  // 此处直接拦截并交由上层等待网络恢复后干净重建。
  if (isAgyEngine(record.agentId) && options.requireModelCatalog !== false && !hasModelCatalog) {
    const diag = await diagnoseAgyModelCatalogFailure(driver._agyLogFile).catch(() => null);
    const reasonLabel = diag?.reasonLabel || "网络或代理异常导致模型配置未加载";
    const detail = diag?.detail || "";
    const msg = detail ? `Antigravity 模型目录初始化失败：${reasonLabel}（${detail}）` : `Antigravity 模型目录初始化失败：${reasonLabel}`;
    const err = new Error(msg);
    err.code = "ACP_MODEL_CATALOG_UNAVAILABLE";
    err.retryable = diag ? diag.retryable !== false : true;
    err.needsNetworkWait = diag ? diag.needsNetworkWait === true : true;
    err.reasonLabel = reasonLabel;
    if (detail) err.detail = detail;
    if (diag?.kind) err.catalogFailureKind = diag.kind;
    throw err;
  }
  if (loadedModelCount > 0) {
    if (isAgyEngine(record.agentId)) {
      if (!record.launchOpts?.remoteEndpointId) setCachedAgyRawModels(meta.models.availableModels);
      record.availableModels = groupAgyModelsList(meta.models.availableModels);
    } else {
      record.availableModels = normalizeGatewayModels(record.agentId, record.providerId, meta.models.availableModels);
    }
  } else if (configModels.length > 0) {
    record.availableModels = configModels;
  }
  const recordManifest = manifests.get(record.agentId) || null;
  const normalizedModes = availableModesForManifest(recordManifest, meta?.modes?.availableModes, meta?.configOptions);
  if (normalizedModes.length) record.modeViaConfig = !meta?.modes?.availableModes?.length;
  if (normalizedModes.length > 0) record.availableModes = normalizedModes;
  else if (recordManifest?.capabilities?.modes === false) record.availableModes = [];
  if (Array.isArray(meta?.configOptions) && meta.configOptions.length > 0) record.configOptions = meta.configOptions;
  // 恢复既有远端会话时仅在远端值与本地记录不一致（或离线修改过设置）时才下发 setModel/setMode/setConfigOption，
  // 避免无谓重放设置变更破坏 Antigravity 服务端 Prompt Cache 与注入多余的 USER_SETTINGS_CHANGE。
  const remoteModelWire = meta?.models?.currentModelId || null;
  const remoteConfigModel = Array.isArray(meta?.configOptions)
    ? (meta.configOptions.find(opt => opt?.id === "model")?.currentValue || null)
    : null;
  const remoteModel = toAppModel(record.agentId, record.providerId, remoteModelWire) || remoteConfigModel || null;
  const remoteMode = normalizedModes.length ? reportedMode(meta) : null;
  const remoteThought = Array.isArray(meta?.configOptions)
    ? (thoughtConfigOption(meta.configOptions)?.currentValue || null)
    : null;
  const isOfficialAgy = isAgyEngine(record.agentId) && !record.providerId;
  const currentAgyIdentity = isOfficialAgy ? getOfficialAccountIdentity("antigravity") : null;
  const metaAvailableBaseIds = new Set(
    (Array.isArray(meta?.models?.availableModels) ? meta.models.availableModels : [])
      .map(m => splitAgyModelEffort(m?.modelId || m?.id || "").baseId.toLowerCase())
      .filter(Boolean),
  );
  // 仅当账号身份真正变更（显式 accountSyncRequired、activeKey/email 变更或 rtHash 变更）时才触发账号模型对账；
  // 同账号 OAuth access_token 每小时自动刷新会导致 credHash 变动，绝不能误判为切号并覆盖用户固定的模型！
  const sameOfficialAccountByKey = Boolean(
    currentAgyIdentity?.activeKey && record.accountKey &&
    String(currentAgyIdentity.activeKey).toLowerCase() === String(record.accountKey).toLowerCase(),
  );
  const sameOfficialAccountByRt = Boolean(
    currentAgyIdentity?.rtHash && record.accountRtHash &&
    currentAgyIdentity.rtHash === record.accountRtHash,
  );
  const officialAccountActuallyChanged = Boolean(
    isOfficialAgy && currentAgyIdentity && (
      (currentAgyIdentity.activeKey && record.accountKey && !sameOfficialAccountByKey) ||
      (!sameOfficialAccountByKey && currentAgyIdentity.rtHash && record.accountRtHash && !sameOfficialAccountByRt) ||
      (!sameOfficialAccountByKey && !sameOfficialAccountByRt && !currentAgyIdentity.activeKey && !currentAgyIdentity.rtHash &&
        currentAgyIdentity.credHash && record.accountCredHash && record.accountCredHash !== currentAgyIdentity.credHash)
    ),
  );
  const needsAccountReconcile = Boolean(
    isOfficialAgy && (record.accountSyncRequired === true || officialAccountActuallyChanged),
  );
  const recordModelBase = isOfficialAgy && record.model ? splitAgyModelEffort(record.model).baseId : (record.model || "");
  const recordModelMissingFromMeta = Boolean(
    !record.providerId && recordModelBase && metaAvailableBaseIds.size > 0 && !metaAvailableBaseIds.has(recordModelBase.toLowerCase()),
  );
  let activeRemoteModel = remoteModel;
  let modelSwitchedToTarget = false;
  let sessionModelAutoSynced = false;
  if (needsAccountReconcile || recordModelMissingFromMeta) {
    // 切换官方账号（或原模型已不在新账号可用目录中）时，绝不把旧账号模型强行覆写到新账号会话，改为同步新账号默认模型。
    // 注意：仅跳过显式标记 hiddenOfficial === true 的注入项；绝不把原生返回的 gemini-4-neon/carbon/hydrogen 误过滤掉而落到 orchestrator。
    const rawAvail = Array.isArray(meta?.models?.availableModels) ? meta.models.availableModels : [];
    const pickFirstNativeModel = () => {
      const officialIds = new Set((agyHiddenRouter.lastOfficialModelIds || []).map(x => String(x || "").trim().toLowerCase()).filter(Boolean));
      const candidates = rawAvail.filter(m => {
        const rawId = String(m?.modelId || m?.id || "").trim();
        if (!rawId || m?.hiddenOfficial === true) return false;
        const base = splitAgyModelEffort(rawId).baseId.toLowerCase();
        if (officialIds.size > 0) return officialIds.has(rawId.toLowerCase()) || officialIds.has(base);
        return true;
      });
      const pool = candidates.length > 0 ? candidates : rawAvail;
      const nonOrchestrator = pool.find(m => !/orchestrator/i.test(String(m?.modelId || m?.id || "")));
      const picked = nonOrchestrator || pool[0];
      return picked?.modelId || picked?.id || null;
    };
    const remoteBase = remoteModel ? splitAgyModelEffort(remoteModel).baseId : "";
    const remoteIsSameStaleModel = Boolean(needsAccountReconcile && recordModelBase && remoteBase && remoteBase.toLowerCase() === recordModelBase.toLowerCase());
    const chosenRaw = (!remoteIsSameStaleModel && remoteModel && (!recordModelMissingFromMeta || metaAvailableBaseIds.has(remoteBase.toLowerCase())))
      ? remoteModel
      : (pickFirstNativeModel() || remoteModel);
    if (chosenRaw) {
      const split = isOfficialAgy ? splitAgyModelEffort(chosenRaw) : {baseId: chosenRaw, effort: null};
      const nextBase = split.baseId || chosenRaw;
      const nextEffort = split.effort || remoteThought || null;
      const prevModel = record.model;
      record.model = nextBase;
      record.defaultModel = nextBase;
      if (isOfficialAgy) record.effort = nextEffort;
      if (chosenRaw !== remoteModel) {
        const setOk = await driver.setModel(record.remoteSessionId, chosenRaw).then(() => true, () => false);
        if (setOk) {
          activeRemoteModel = chosenRaw;
          modelSwitchedToTarget = true;
        }
      }
      record.configOptions = updateConfigOptionValues(record.configOptions, {
        model: nextBase,
        ...(nextEffort ? {thought_level: nextEffort} : {}),
      });
      record.lastContextWindow = inferModelContextWindow(nextBase, false) || record.lastContextWindow;
      sessionModelAutoSynced = prevModel !== nextBase || needsAccountReconcile;
    }
    delete record.accountSyncRequired;
  } else if (record.model) {
    const concrete = isAgyEngine(record.agentId)
      ? resolveAgyConcreteModel(record.model, record.effort, null, record.availableModels)
      : record.model;
    const targetModel = concrete || record.model;
    const targetModelWire = toWireModel(record.agentId, record.providerId, targetModel);
    const remoteSplit = isAgyEngine(record.agentId) && remoteModel ? splitAgyModelEffort(remoteModel) : null;
    const targetSplit = isAgyEngine(record.agentId) ? splitAgyModelEffort(targetModel) : null;
    const remoteMatchesPinned = remoteModel !== null && (
      remoteModel === targetModel ||
      (remoteModelWire !== null && remoteModelWire === targetModelWire) ||
      (isAgyEngine(record.agentId) &&
        remoteSplit?.baseId && targetSplit?.baseId &&
        remoteSplit.baseId === targetSplit.baseId &&
        (!record.effort || (remoteSplit.effort || remoteThought) === record.effort))
    );
    // 若远端未回传 currentModelId（null），在 Antigravity 恢复会话时同样主动同步用户固定模型，防止后端回落到默认 Orchestrator
    const needModelSync = remoteModel !== null
      ? !remoteMatchesPinned
      : (isAgyEngine(record.agentId) || createdFresh || record._pendingModelSync === true);
    if (needModelSync) {
      const setOk = await driver.setModel(record.remoteSessionId, targetModelWire).then(() => true, () => false);
      if (setOk) {
        activeRemoteModel = targetModel;
        modelSwitchedToTarget = true;
        if (isAgyEngine(record.agentId)) {
          record.configOptions = updateConfigOptionValues(record.configOptions, {
            model: targetSplit?.baseId || record.model,
            ...(targetSplit?.effort ? {thought_level: targetSplit.effort} : {}),
          });
        } else {
          record.configOptions = updateConfigOptionValues(record.configOptions, {model: targetModel});
        }
      } else if (typeof driver.setConfigOption === "function") {
        const fallbackVal = isAgyEngine(record.agentId)
          ? (targetSplit?.baseId || record.model)
          : targetModelWire;
        const cfgRes = await driver.setConfigOption(record.remoteSessionId, "model", fallbackVal).catch(() => null);
        if (Array.isArray(cfgRes?.configOptions)) {
          const normalized = normalizeConfigOptionsForAgent(record.agentId, record.providerId, cfgRes.configOptions);
          record.configOptions = normalized.configOptions;
          if (Object.keys(normalized.aliases).length) record.acpConfigAliases = normalized.aliases;
        } else if (cfgRes) record.configOptions = updateConfigOptionValues(record.configOptions, {model: targetModel});
      }
    }
  }
  if (currentAgyIdentity) {
    if (currentAgyIdentity.activeKey) record.accountKey = currentAgyIdentity.activeKey;
    if (currentAgyIdentity.rtHash) record.accountRtHash = currentAgyIdentity.rtHash;
    if (currentAgyIdentity.credHash) record.accountCredHash = currentAgyIdentity.credHash;
  }
  if (sessionModelAutoSynced) {
    await saveSession(record).catch(() => {});
    notify("sessions/modelSynced", {
      agentId: record.agentId,
      sessionId: record.id,
      model: record.model,
      defaultModel: record.defaultModel || record.model,
      effort: record.effort || null,
      availableModels: record.availableModels || [],
      configOptions: record.configOptions || [],
      contextWindow: record.lastContextWindow || inferModelContextWindow(record.model, false),
      reason: "account_switch",
    });
  }
  if (record.mode && record.mode !== "bypass") {
    const wireMode = resolveAcpWireMode(record.agentId, record.mode, record.availableModes, isAgyEngine);
    const needModeSync = remoteMode !== null ? remoteMode !== wireMode : (createdFresh || record._pendingModeSync === true);
    if (needModeSync || (record.botSession && isUnifiedGatewayEngine(record.agentId) && !remoteMode)) {
      try {
        await applyAcpMode(driver, record.remoteSessionId, wireMode, record.modeViaConfig);
        record.configOptions = updateConfigOptionValues(record.configOptions, {mode: wireMode});
      } catch (error) {
        if (record.botSession || isUnifiedGatewayEngine(record.agentId)) throw error;
        // Some non-Bot drivers do not implement mode sync on resume.
      }
    }
  }
  if (record.effort) {
    // Antigravity 的 concrete model（如 gemini-4-neon-xhigh）已内嵌推理档位，setModel 成功切换后无需再重复调用 setConfigOption(thought_level)
    const effortCoveredByModel = modelSwitchedToTarget
      && agyConcreteModelCoversEffort(record.agentId, activeRemoteModel, record.effort, isAgyEngine);
    const currentThought = Array.isArray(record.configOptions)
      ? (thoughtConfigOption(record.configOptions)?.currentValue || null)
      : remoteThought;
    const needEffortSync = !effortCoveredByModel && (
      currentThought !== null
        ? currentThought !== record.effort
        : (createdFresh || record._pendingEffortSync === true)
    );
    if (needEffortSync) {
      const effortConfigId = record.acpConfigAliases?.thought_level || "thought_level";
      const cfgRes = await driver.setConfigOption(record.remoteSessionId, effortConfigId, record.effort).catch(() => null);
      if (Array.isArray(cfgRes?.configOptions)) {
        record.configOptions = normalizeConfigOptionsForAgent(record.agentId, record.providerId, cfgRes.configOptions).configOptions;
      } else if (cfgRes) {
        record.configOptions = updateConfigOptionValues(record.configOptions, {thought_level: record.effort});
      }
    }
  }
  delete record._pendingModelSync;
  delete record._pendingModeSync;
  delete record._pendingEffortSync;
  driver._attachedSessionId = record.remoteSessionId;
}

const AgyStreamJsonDriver = createAgyStreamDriverClass({
  home: HOME,
  hubDelegateTokenMap,
  extSync,
  ensureSessionDelegateToken,
  ensureHubDelegateServer,
  delegateMcpScript: DELEGATE_MCP_SCRIPT,
  createProcessStallGuard,
});

async function queryAgyCatalog(extraApiKey = null) {
  const env = baseEnv(manifests.get("antigravity") || null, null, networkConfig, userGlobalEnv, extraApiKey);
  const bin = antigravityInstallation.binary;
  const models = [];
  let rawModels = "";
  try {
    const {stdout, stderr} = await execFileAsync(bin, ["models"], {timeout: 20_000, maxBuffer: 512 * 1024, env});
    rawModels = stripAnsi((stdout || "") + "\n" + (stderr || ""));
    for (const line of rawModels.split(/\r?\n/)) {
      const trimmed = line.trim();
      if (!trimmed || /^fetching|^available|^no\s+models/i.test(trimmed)) continue;
      const parts = trimmed.split(/\t+|\s{2,}/);
      const id = (parts[0] || "").trim();
      if (!id || !/^[a-z0-9][a-z0-9._:/-]{1,120}$/i.test(id)) continue;
      const name = (parts[1] || id).trim();
      models.push({modelId: id, name});
    }
    if (models.length) setCachedAgyRawModels(models);
  } catch (err) {
    rawModels = stripAnsi(err.stdout || err.stderr || err.message || "").slice(0, 600);
  }
  const mergedRawModels = mergeHiddenModelsIntoRawList(models);
  if (mergedRawModels.length) setCachedAgyRawModels(mergedRawModels);
  const groupedModels = groupAgyModelsList(mergedRawModels);
  const agents = [];
  try {
    const {stdout} = await execFileAsync(bin, ["agents"], {timeout: 12_000, maxBuffer: 256 * 1024, env});
    for (const line of stripAnsi(stdout || "").split(/\r?\n/)) {
      const t = line.trim();
      if (!t || /^available|^no\s+agents|^name\b/i.test(t) || /^[-=]+$/.test(t)) continue;
      const parts = t.split(/\t+|\s{2,}/);
      const id = (parts[0] || "").replace(/^[*•-]\s*/, "").trim();
      if (id && /^[a-z0-9][a-z0-9._:/-]{0,80}$/i.test(id)) {
        agents.push({id, description: (parts[1] || "").trim()});
      }
    }
  } catch {}
  return {
    models: groupedModels,
    rawModels: models,
    groupedModels,
    agents,
    modes: [
      {id: "default", name: "默认询问", description: "编辑和执行命令前先询问确认"},
      {id: "accept-edits", name: "自动允许编辑", description: "自动放行工作区文件修改，命令仍询问"},
      {id: "auto", name: "自动审批", description: "自动放行编辑与安全命令，高风险操作前询问"},
      {id: "plan", name: "计划模式", description: "先分析制定执行计划再实施"},
      {id: "bypass", name: "完全访问", description: "启动 --dangerously-skip-permissions 跳过全部确认"},
    ],
    efforts: ["low", "medium", "high", "xhigh", "max"],
    raw: rawModels.slice(0, 1000),
  };
}

async function queryAgentCatalog(agentId, extraApiKey = null) {
  const id = String(agentId || "").trim();
  if (!id || isAgyEngine(id)) return await queryAgyCatalog(extraApiKey);
  const manifest = manifests.get(id) || manifests.get(isPiEngine(id) ? "pi" : isOpenCodeEngine(id) ? "opencode2" : isOmpEngine(id) ? "omp" : "") || null;
  const bin = manifest ? await resolveBinary(manifest).catch(() => null) : null;
  const env = baseEnv(manifest, null, networkConfig, userGlobalEnv, extraApiKey);
  const models = [];
  let raw = "";
  if (bin && isPiEngine(id)) {
    try {
      const {stdout, stderr} = await execFileAsync(bin, ["--list-models"], {timeout: 20_000, maxBuffer: 1024 * 1024, env});
      raw = stripAnsi((stdout || "") + "\n" + (stderr || ""));
      for (const line of raw.split(/\r?\n/)) {
        const trimmed = line.trim();
        if (!trimmed || /^provider\s+model\b|^no\s+models|^[-=]+$/i.test(trimmed)) continue;
        const parts = trimmed.split(/\s+/);
        if (parts.length < 2) continue;
        const prov = parts[0];
        const mid = parts[1];
        if (!/^[a-z0-9._-]+$/i.test(prov) || !/^[a-z0-9._:/-]+$/i.test(mid)) continue;
        const fullId = `${prov}/${mid}`;
        const ctx = parts[2] && /^\d+[kKmM]?$/.test(parts[2]) ? parts[2] : "";
        models.push({modelId: fullId, name: mid, description: ctx ? `${prov} · ${ctx}` : prov});
      }
    } catch (err) {
      raw = stripAnsi(err.stdout || err.stderr || err.message || "").slice(0, 600);
    }
    return {
      agentId: id,
      models,
      modes: [],
      efforts: ["off", "minimal", "low", "medium", "high", "xhigh", "max"],
      raw: raw.slice(0, 1000),
    };
  }
  if (bin && isOpenCodeEngine(id)) {
    try {
      const {stdout, stderr} = await execFileAsync(bin, ["models", "--standalone"], {timeout: 25_000, maxBuffer: 1024 * 1024, env});
      raw = stripAnsi((stdout || "") + "\n" + (stderr || ""));
      for (const line of raw.split(/\r?\n/)) {
        const trimmed = line.trim();
        if (!trimmed || trimmed.includes(" ") || !trimmed.includes("/")) continue;
        if (UNIFIED_GATEWAY_REF_RE.test(trimmed)) continue;
        if (!/^[a-z0-9._-]+\/[a-z0-9._:/-]+$/i.test(trimmed)) continue;
        const [prov, ...rest] = trimmed.split("/");
        const name = rest.join("/");
        models.push({modelId: trimmed, name, description: prov});
      }
    } catch (err) {
      raw = stripAnsi(err.stdout || err.stderr || err.message || "").slice(0, 600);
    }
    return {
      agentId: id,
      models,
      modes: [
        {id: "build", name: "构建模式", description: "默认开发模式，允许读写与执行"},
        {id: "plan", name: "计划模式", description: "只读分析并制定实施计划"},
      ],
      efforts: ["low", "medium", "high", "xhigh", "max"],
      raw: raw.slice(0, 1000),
    };
  }
  if (bin && isOmpEngine(id)) {
    try {
      const {stdout, stderr} = await execFileAsync(bin, ["__complete", "models"], {timeout: 20_000, maxBuffer: 1024 * 1024, env});
      raw = stripAnsi((stdout || "") + "\n" + (stderr || ""));
      for (const line of raw.split(/\r?\n/)) {
        const trimmed = line.trim();
        if (!trimmed) continue;
        const [rawId, desc] = trimmed.split("\t");
        const modelId = String(rawId || "").trim();
        if (!modelId || UNIFIED_GATEWAY_REF_RE.test(modelId) || !/^[a-z0-9._:/-]+$/i.test(modelId)) continue;
        const shortName = modelId.includes("/") ? modelId.split("/").slice(1).join("/") : modelId;
        models.push({modelId, name: shortName, description: String(desc || (modelId.includes("/") ? modelId.split("/")[0] : "")).trim()});
      }
    } catch (err) {
      raw = stripAnsi(err.stdout || err.stderr || err.message || "").slice(0, 600);
    }
    return {
      agentId: id,
      models,
      modes: [
        {id: "default", name: "默认模式", description: "标准工具调用与审批流程"},
        {id: "plan", name: "计划模式", description: "先规划实施步骤再执行变更"},
      ],
      efforts: ["off", "minimal", "low", "medium", "high", "xhigh", "max"],
      raw: raw.slice(0, 1000),
    };
  }
  return {agentId: id, models: [], modes: [], efforts: [], raw: bin ? "" : "Agent 未安装"};
}

async function handleAgyPlugins(params = {}) {
  const action = String(params.action || "list");
  const env = baseEnv(manifests.get("antigravity") || null, null);
  const bin = antigravityInstallation.binary;
  if (action === "list") {
    try {
      const {stdout, stderr} = await execFileAsync(bin, ["plugin", "list", "--json"], {timeout: 15_000, env});
      const text = stripAnsi((stdout || "") + "\n" + (stderr || "")).trim();
      const plugins = [];
      try {
        const parsed = JSON.parse(stdout.trim());
        const arr = Array.isArray(parsed) ? parsed : (Array.isArray(parsed?.plugins) ? parsed.plugins : []);
        for (const p of arr) {
          if (p && p.name) plugins.push({name: String(p.name), enabled: p.enabled !== false, description: String(p.description || ""), version: String(p.version || "")});
        }
      } catch {
        for (const line of text.split(/\r?\n/)) {
          const clean = line.trim();
          if (!clean || /^installed|^no\s+plugins|^name\s+/i.test(clean) || /^[-=]+$/.test(clean)) continue;
          const m = /^(?:[✓✗●○*-]\s*)?([a-zA-Z0-9._/@-]+)(?:\s+\(([^)]+)\))?(?:\s*[-–:]\s*(.*))?$/.exec(clean);
          if (m) {
            const disabled = /\bdisabled\b|停用|禁用/i.test(clean);
            plugins.push({name: m[1], enabled: !disabled, version: m[2] || "", description: (m[3] || "").trim()});
          }
        }
      }
      return {plugins, raw: text.slice(0, 2000)};
    } catch (err) {
      return {plugins: [], raw: stripAnsi(err.stdout || err.stderr || err.message || "").slice(0, 1000)};
    }
  }
  if (action === "import") {
    const source = String(params.source || "").trim();
    const args = source && ["claude", "gemini"].includes(source) ? ["plugin", "import", source] : ["plugin", "import"];
    const {stdout, stderr} = await execFileAsync(bin, args, {timeout: 30_000, env});
    return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim().slice(0, 1500)};
  }
  const name = String(params.name || "").trim();
  if (!name || !/^[a-zA-Z0-9._/@:~-]{1,180}$/.test(name)) throw new Error("插件名或目标无效");
  if (["enable", "disable", "install", "uninstall"].includes(action)) {
    const {stdout, stderr} = await execFileAsync(bin, ["plugin", action, name], {timeout: action === "install" ? 120_000 : 25_000, env});
    return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim().slice(0, 1500)};
  }
  throw new Error("不支持的 Antigravity 插件操作：" + action);
}

async function findBinaryInPath(cmd, env = process.env) {
  const name = String(cmd || "").trim();
  if (!name) return null;
  if (path.isAbsolute(name)) {
    const ok = await fs.access(name, fsConstants.X_OK).then(() => true, () => false);
    return ok ? name : null;
  }
  const dirs = String(env?.PATH || process.env.PATH || "").split(":").filter(Boolean);
  for (const dir of dirs) {
    const full = path.join(dir, name);
    const ok = await fs.access(full, fsConstants.X_OK).then(() => true, () => false);
    if (ok) return full;
  }
  return null;
}

async function resolveClaudeCliBin(env) {
  const candidates = [
    process.env.GALIAIS_CLAUDE_BIN,
    "/opt/galiais-codex/usr/lib/chatgpt/resources/claude",
    "claude",
  ].filter(Boolean);
  for (const cand of candidates) {
    if (cand.includes("/")) {
      const ok = await fs.access(cand, fsConstants.X_OK).then(() => true, () => false);
      if (ok) return cand;
    } else {
      const found = await findBinaryInPath(cand, env).catch(() => null);
      if (found) return found;
    }
  }
  return "claude";
}

async function handleClaudePlugins(params = {}) {
  const action = String(params.action || "list").trim().toLowerCase();
  const agentId = String(params.agentId || "claude").trim();
  const env = baseEnv(manifests.get(agentId) || manifests.get("claude") || null, null);
  const bin = await resolveClaudeCliBin(env);
  if (action === "list") {
    try {
      const {stdout} = await execFileAsync(bin, ["plugin", "list", "--json", "--available"], {timeout: 25_000, env, maxBuffer: 8 * 1024 * 1024});
      const parsed = JSON.parse(String(stdout || "{}").trim() || "{}");
      const rawInstalled = Array.isArray(parsed) ? parsed : (Array.isArray(parsed?.installed) ? parsed.installed : []);
      const rawAvailable = Array.isArray(parsed?.available) ? parsed.available : [];
      const installed = rawInstalled.map(p => ({
        id: String(p.id || p.pluginId || p.name || ""),
        name: String(p.displayName || p.name || p.id || ""),
        description: String(p.summary || p.description || ""),
        version: String(p.version && p.version !== "unknown" ? p.version : ""),
        scope: String(p.scope || "user"),
        category: String(p.category || ""),
        enabled: p.enabled !== false,
        installed: true,
        builtin: String(p.id || "").endsWith("@builtin"),
        marketplace: String(p.id || "").includes("@") ? String(p.id).split("@").slice(1).join("@") : "",
      })).filter(p => p.id);
      const installedIds = new Set(installed.map(p => p.id));
      const available = rawAvailable
        .map(p => ({
          id: String(p.pluginId || p.id || p.name || ""),
          name: String(p.name || p.displayName || p.pluginId || ""),
          description: String(p.description || p.summary || ""),
          version: String(p.version || ""),
          scope: "marketplace",
          category: String(p.category || ""),
          enabled: false,
          installed: false,
          builtin: false,
          marketplace: String(p.marketplaceName || (String(p.pluginId || "").includes("@") ? String(p.pluginId).split("@").slice(1).join("@") : "")),
        }))
        .filter(p => p.id && !installedIds.has(p.id))
        .slice(0, 120);
      return {installed, available};
    } catch (err) {
      return {installed: [], available: [], error: stripAnsi(err.stderr || err.message || "").slice(0, 400)};
    }
  }
  const name = String(params.name || "").trim();
  if (!name || !/^[a-zA-Z0-9._/@:~-]{1,180}$/.test(name)) throw new Error("Claude 插件标识无效");
  if (["enable", "disable", "install", "uninstall", "update"].includes(action)) {
    const {stdout, stderr} = await execFileAsync(bin, ["plugin", action, name], {
      timeout: action === "install" || action === "update" ? 120_000 : 30_000,
      env,
      maxBuffer: 4 * 1024 * 1024,
    });
    return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim().slice(0, 1500)};
  }
  throw new Error("不支持的 Claude 插件操作：" + action);
}

async function handlePiPackages(params = {}) {
  const action = String(params.action || "list").trim().toLowerCase();
  const agentId = String(params.agentId || "pi").trim();
  const manifest = manifests.get(agentId) || manifests.get("pi") || null;
  const env = baseEnv(manifest, null);
  const cwd = params.cwd && path.isAbsolute(String(params.cwd)) ? String(params.cwd) : path.join(HOME, "workspace");
  const bin = (await resolveBinary(manifest).catch(() => null))
    || (await findBinaryInPath(manifest?.launch?.command || "pi", env).catch(() => null))
    || manifest?.launch?.command || "pi";
  if (action === "list") {
    const eco = await extSync.inspectAgentEcosystem({agentId, cwd, home: homeForAgent(agentId)});
    return {packages: eco.piPackages || [], extensions: eco.piExtensions || [], prompts: eco.piPrompts || []};
  }
  if (action === "update") {
    const source = String(params.source || "").trim();
    const args = source ? ["update", source] : ["update"];
    const {stdout, stderr} = await execFileAsync(bin, args, {cwd, env, timeout: 180_000, maxBuffer: 4 * 1024 * 1024});
    return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim().slice(0, 1500)};
  }
  const source = String(params.source || "").trim();
  if (!source || !/^[a-zA-Z0-9._/@:+~=-]{1,220}$/.test(source)) throw new Error("Pi 扩展包地址无效，请使用 npm:pkg、git:url 或本地路径");
  if (action === "install" || action === "remove") {
    const args = [action, ...(params.local ? ["-l"] : []), source];
    const {stdout, stderr} = await execFileAsync(bin, args, {cwd, env, timeout: action === "install" ? 180_000 : 45_000, maxBuffer: 4 * 1024 * 1024});
    return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim().slice(0, 1500)};
  }
  throw new Error("不支持的 Pi 扩展包操作：" + action);
}

async function handleAgyMcp(params = {}) {
  const action = String(params.action || "list").trim().toLowerCase();
  const agentId = isAgyEngine(params.agentId) ? String(params.agentId) : "antigravity";
  const env = baseEnv(manifests.get(agentId) || manifests.get("antigravity") || null, null, networkConfig, userGlobalEnv);
  const bin = antigravityInstallation.binary;
  if (action === "list") {
    const {stdout, stderr} = await execFileAsync(bin, ["mcp", "list"], {timeout: 15_000, env});
    return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim()};
  }
  const name = String(params.name || "").trim();
  if (!name || !/^[a-zA-Z0-9._/@:-]{1,128}$/.test(name)) throw new Error("MCP 服务名无效");
  if (["enable", "disable", "remove"].includes(action)) {
    const {stdout, stderr} = await execFileAsync(bin, ["mcp", action, name], {timeout: 20_000, env});
    return {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim().slice(0, 1000)};
  }
  throw new Error("不支持的 Antigravity MCP 操作：" + action);
}

async function handlePiSettings(params = {}) {
  const action = String(params.action || "read").trim().toLowerCase();
  const agentId = String(params.agentId || "pi").trim();
  const piDir = piAgentDirForAgent(agentId);
  const settingsFile = path.join(piDir, "settings.json");
  let current = {};
  try {
    const raw = await fs.readFile(settingsFile, "utf8");
    const parsed = JSON.parse(raw);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) current = parsed;
  } catch (err) {
    if (err?.code !== "ENOENT") throw err;
  }
  const toSnapshot = (cfg) => ({
    steeringMode: cfg.steeringMode === "all" ? "all" : "one-at-a-time",
    followUpMode: cfg.followUpMode === "all" ? "all" : "one-at-a-time",
    autoCompaction: cfg?.compaction?.enabled !== false,
    autoRetry: cfg?.retry?.enabled !== false,
    codemode: cfg?.codemode?.mode === "only" ? "only" : "on",
    cacheWarming: ["off", "streaming", "idle"].includes(cfg.cacheWarming) ? cfg.cacheWarming : "idle",
    enableSkillCommands: cfg.enableSkillCommands !== false,
    defaultThinkingLevel: String(cfg.defaultThinkingLevel || "medium"),
    defaultProvider: typeof cfg.defaultProvider === "string" ? cfg.defaultProvider : "",
    defaultModel: typeof cfg.defaultModel === "string" ? cfg.defaultModel : "",
    transport: ["sse", "websocket", "auto"].includes(cfg.transport) ? cfg.transport : "sse",
    httpProxy: typeof cfg.httpProxy === "string" ? cfg.httpProxy : "",
  });
  if (action === "read") {
    return {settings: toSnapshot(current)};
  }
  if (action === "patch") {
    const patch = params.patch && typeof params.patch === "object" ? params.patch : {};
    const next = {...current};
    if (patch.steeringMode === "all" || patch.steeringMode === "one-at-a-time") next.steeringMode = patch.steeringMode;
    if (patch.followUpMode === "all" || patch.followUpMode === "one-at-a-time") next.followUpMode = patch.followUpMode;
    if (typeof patch.autoCompaction === "boolean") next.compaction = {...(next.compaction || {}), enabled: patch.autoCompaction};
    if (typeof patch.autoRetry === "boolean") next.retry = {...(next.retry || {}), enabled: patch.autoRetry};
    // Upstream Pi CodemodeModeSchema only allows "on" | "only" (never "off").
    if (patch.codemode === "on" || patch.codemode === "only") {
      next.codemode = {...(next.codemode || {}), mode: patch.codemode};
    } else if (patch.codemode === "off") {
      delete next.codemode;
    }
    if (["off", "streaming", "idle"].includes(patch.cacheWarming)) next.cacheWarming = patch.cacheWarming;
    if (typeof patch.enableSkillCommands === "boolean") next.enableSkillCommands = patch.enableSkillCommands;
    if (typeof patch.defaultThinkingLevel === "string" && ["off", "minimal", "low", "medium", "high", "xhigh", "max"].includes(patch.defaultThinkingLevel)) {
      next.defaultThinkingLevel = patch.defaultThinkingLevel;
    }
    if (typeof patch.defaultProvider === "string") {
      const clean = patch.defaultProvider.trim();
      if (clean) next.defaultProvider = clean;
      else delete next.defaultProvider;
    }
    if (typeof patch.defaultModel === "string") {
      const clean = patch.defaultModel.trim();
      if (clean) next.defaultModel = clean;
      else delete next.defaultModel;
    }
    if (["sse", "websocket", "auto"].includes(patch.transport)) next.transport = patch.transport;
    if (typeof patch.httpProxy === "string") {
      const clean = patch.httpProxy.trim();
      if (clean) next.httpProxy = clean;
      else delete next.httpProxy;
    }
    await fs.mkdir(piDir, {recursive: true, mode: 0o700});
    const tmp = `${settingsFile}.${randomUUID()}.tmp`;
    await fs.writeFile(tmp, JSON.stringify(next, null, 2) + "\n", {mode: 0o600});
    await fs.rename(tmp, settingsFile);
    return {ok: true, settings: toSnapshot(next)};
  }
  throw new Error("不支持的 Pi 设置操作：" + action);
}

async function handlePiAuth(params = {}) {
  const action = String(params.action || "list").trim().toLowerCase();
  const agentId = String(params.agentId || "pi").trim();
  const piDir = piAgentDirForAgent(agentId);
  const authFile = path.join(piDir, "auth.json");
  let authData = {};
  try {
    const raw = await fs.readFile(authFile, "utf8");
    const parsed = JSON.parse(raw);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) authData = parsed;
  } catch (err) {
    if (err?.code !== "ENOENT") throw err;
  }
  const summarize = (data) => Object.entries(data)
    .filter(([, v]) => v && typeof v === "object")
    .map(([provider, v]) => ({
      provider,
      type: String(v.type || (v.key ? "api_key" : (v.access || v.refresh ? "oauth" : "configured"))),
      hasExpiry: typeof v.expires === "number" && v.expires > 0,
      expires: typeof v.expires === "number" ? v.expires : 0,
    }));
  if (action === "list") {
    return {providers: summarize(authData)};
  }
  const provider = String(params.provider || "").trim().toLowerCase();
  if (!provider || !/^[a-z0-9][a-z0-9._-]{0,63}$/.test(provider)) throw new Error("Pi 服务商标识无效");
  if (action === "set-key") {
    const apiKey = String(params.apiKey || "").trim();
    if (!apiKey || apiKey.length > 512) throw new Error("API Key 不能为空或过长");
    const next = {...authData, [provider]: {type: "api_key", key: apiKey}};
    await fs.mkdir(piDir, {recursive: true, mode: 0o700});
    const tmp = `${authFile}.${randomUUID()}.tmp`;
    await fs.writeFile(tmp, JSON.stringify(next, null, 2) + "\n", {mode: 0o600});
    await fs.rename(tmp, authFile);
    return {ok: true, providers: summarize(next)};
  }
  if (action === "remove") {
    const next = {...authData};
    delete next[provider];
    await fs.mkdir(piDir, {recursive: true, mode: 0o700});
    const tmp = `${authFile}.${randomUUID()}.tmp`;
    await fs.writeFile(tmp, JSON.stringify(next, null, 2) + "\n", {mode: 0o600});
    await fs.rename(tmp, authFile);
    return {ok: true, providers: summarize(next)};
  }
  throw new Error("不支持的 Pi 认证操作：" + action);
}

async function listAgyArtifacts() {
  const dirs = [
    path.join(HOME, ".gemini", "antigravity-cli", "brain"),
    path.join(HOME, ".gemini", "antigravity", "brain"),
  ];
  const out = [];
  const seen = new Set();
  for (const brainDir of dirs) {
    const convDirs = await fs.readdir(brainDir, {withFileTypes: true}).catch(() => []);
    for (const d of convDirs) {
      if (!d.isDirectory()) continue;
      const fullConv = path.join(brainDir, d.name);
      const files = await fs.readdir(fullConv, {withFileTypes: true}).catch(() => []);
      for (const f of files) {
        if (!f.isFile() || f.name.startsWith(".")) continue;
        if (!/\.(md|html|svg|tex|txt|json|csv|png|jpg|webp|pdf)$/i.test(f.name)) continue;
        const fullPath = path.join(fullConv, f.name);
        if (seen.has(fullPath)) continue;
        seen.add(fullPath);
        const st = await fs.stat(fullPath).catch(() => null);
        if (!st) continue;
        out.push({
          id: `${d.name}/${f.name}`,
          name: f.name,
          path: fullPath,
          size: st.size,
          updatedAt: st.mtimeMs,
          sessionDir: d.name,
        });
      }
    }
  }
  out.sort((a, b) => b.updatedAt - a.updatedAt);
  return {artifacts: out.slice(0, 60)};
}

const BRAIN_MD_EXT_RE = /\.(md|markdown)$/i;
const BRAIN_IGNORE_FILE_RE = /(?:^|\.)metadata\.json$|\.resolved(?:\.\d+)?$/i;


function extractHubPlanTitle(markdown, fallbackPath = "") {
  const lines = String(markdown || "").split(/\r?\n/);
  for (const raw of lines) {
    const t = raw.trim();
    if (t.startsWith("#")) {
      const cleaned = t.replace(/^#+/, "").trim().slice(0, 48);
      if (cleaned) return cleaned;
    }
  }
  const base = path.basename(String(fallbackPath || "")).replace(/\.(md|markdown)$/i, "").toLowerCase();
  if (base === "implementation_plan") return "实施计划";
  if (base === "walkthrough") return "实施总结";
  if (base === "task") return "任务清单";
  return base ? base.slice(0, 40) : "执行计划";
}

function getBrainDirsForSession(remoteSessionId, agentId = "antigravity") {
  const sid = String(remoteSessionId || "").trim();
  if (!sid || !/^[a-zA-Z0-9._-]{4,120}$/.test(sid)) return [];
  const gDir = geminiDirForAgent(agentId);
  return [
    path.join(gDir, "antigravity-cli", "brain", sid),
    path.join(gDir, "antigravity", "brain", sid),
  ];
}

function inferBrainArtifactMeta(fileName, content, companionMeta = null) {
  const lower = String(fileName || "").toLowerCase();
  const metaType = String(companionMeta?.artifactType || companionMeta?.ArtifactType || "").toLowerCase();
  let artifactType = "artifact";
  if (lower === "implementation_plan.md" || lower === "plan.md" || metaType.includes("implementation_plan")) {
    artifactType = "implementation_plan";
  } else if (lower === "walkthrough.md" || metaType.includes("walkthrough")) {
    artifactType = "walkthrough";
  } else if (lower === "task.md" || metaType.includes("task")) {
    artifactType = "task";
  }
  const explicitFeedback = companionMeta?.requestFeedback ?? companionMeta?.RequestFeedback;
  const requestFeedback = typeof explicitFeedback === "boolean"
    ? explicitFeedback
    : artifactType === "implementation_plan";
  const summary = String(companionMeta?.summary || companionMeta?.Summary || "").trim();
  return {
    artifactType,
    requestFeedback,
    summary,
    title: extractHubPlanTitle(content, fileName),
  };
}

async function snapshotBrainArtifacts(remoteSessionId, agentId = "antigravity") {
  const mtimes = new Map();
  for (const dir of getBrainDirsForSession(remoteSessionId, agentId)) {
    const entries = await fs.readdir(dir, {withFileTypes: true}).catch(() => []);
    for (const ent of entries) {
      if (!ent.isFile() || ent.name.startsWith(".") || BRAIN_IGNORE_FILE_RE.test(ent.name)) continue;
      if (!BRAIN_MD_EXT_RE.test(ent.name)) continue;
      const fullPath = path.join(dir, ent.name);
      const st = await fs.stat(fullPath).catch(() => null);
      const metaSt = await fs.stat(`${fullPath}.metadata.json`).catch(() => null);
      if (st) mtimes.set(fullPath, Math.max(st.mtimeMs, metaSt?.mtimeMs || 0));
    }
  }
  return mtimes;
}

async function collectSessionBrainPlans(remoteSessionId, baselineMtimes = null, agentId = "antigravity") {
  const results = [];
  const seen = new Set();
  for (const dir of getBrainDirsForSession(remoteSessionId, agentId)) {
    const entries = await fs.readdir(dir, {withFileTypes: true}).catch(() => []);
    for (const ent of entries) {
      if (!ent.isFile() || ent.name.startsWith(".") || BRAIN_IGNORE_FILE_RE.test(ent.name)) continue;
      if (!BRAIN_MD_EXT_RE.test(ent.name)) continue;
      const fullPath = path.join(dir, ent.name);
      if (seen.has(fullPath)) continue;
      seen.add(fullPath);
      const st = await fs.stat(fullPath).catch(() => null);
      if (!st || st.size === 0 || st.size > 262_144) continue;
      const metaSt = await fs.stat(`${fullPath}.metadata.json`).catch(() => null);
      const effectiveMtime = Math.max(st.mtimeMs, metaSt?.mtimeMs || 0);
      if (baselineMtimes && effectiveMtime <= (baselineMtimes.get(fullPath) || 0)) continue;
      const content = await fs.readFile(fullPath, "utf8").catch(() => "");
      if (!content.trim()) continue;
      if (baselineMtimes) baselineMtimes.set(fullPath, effectiveMtime);
      let companionMeta = null;
      const metaRaw = await fs.readFile(`${fullPath}.metadata.json`, "utf8").catch(() => "");
      if (metaRaw) {
        try { companionMeta = JSON.parse(metaRaw); } catch {}
      }
      const meta = inferBrainArtifactMeta(ent.name, content, companionMeta);
      results.push({
        id: `brain-${ent.name.replace(/[^a-zA-Z0-9._-]/g, "_")}`,
        path: fullPath,
        title: meta.title,
        markdown: content.slice(0, 160_000),
        requestFeedback: meta.requestFeedback,
        summary: meta.summary,
        artifactType: meta.artifactType,
        updatedAt: effectiveMtime,
      });
    }
  }
  results.sort((a, b) => a.updatedAt - b.updatedAt);
  return results;
}

function commitTurnStep(turn) {
  if (!turn) return;
  if (turn.currentThought && !turn.currentThought.completedAtMs) {
    turn.currentThought.completedAtMs = Date.now();
  }
  turn.currentThought = null;
  turn.currentMessage = null;
  turn.committedTextLength = String(turn.text || "").length;
  turn.committedThoughtCount = Array.isArray(turn.thoughts) ? turn.thoughts.length : 0;
  turn.committedTimelineLength = Array.isArray(turn.timelineOrder) ? turn.timelineOrder.length : 0;
  turn.committedThoughtSeq = turn.nextThoughtSeq || 0;
  turn.committedAgentSeq = turn.nextAgentSeq || 0;
}

function rollbackUncommittedTurnStep(turn) {
  if (!turn) return;
  turn.currentThought = null;
  turn.currentMessage = null;
  turn.softError = null;
  const cText = typeof turn.committedTextLength === "number" ? turn.committedTextLength : 0;
  const cThoughts = typeof turn.committedThoughtCount === "number" ? turn.committedThoughtCount : 0;
  const cTimeline = typeof turn.committedTimelineLength === "number" ? turn.committedTimelineLength : 0;
  turn.text = String(turn.text || "").slice(0, cText);
  if (Array.isArray(turn.thoughts) && turn.thoughts.length > cThoughts) {
    turn.thoughts.splice(cThoughts);
  }
  if (Array.isArray(turn.timelineOrder) && turn.timelineOrder.length > cTimeline) {
    turn.timelineOrder.splice(cTimeline);
  }
  if (typeof turn.committedThoughtSeq === "number") {
    turn.nextThoughtSeq = turn.committedThoughtSeq;
  }
  if (typeof turn.committedAgentSeq === "number") {
    turn.nextAgentSeq = turn.committedAgentSeq;
  }
  turn.stepFirstTokenAt = 0;
  turn.stepLastTokenAt = 0;
  turn.stepOutChars = 0;
  turn.stepThoughtChars = 0;
}

function rebuildTurnAgentText(turn) {
  if (!turn || !Array.isArray(turn.timelineOrder)) return "";
  return turn.timelineOrder
    .filter(e => e && e.type === "agent" && e.ref && typeof e.ref.text === "string")
    .map(e => e.ref.text)
    .join("");
}

/**
 * 从当前轮次（拦截到的单块软错、分片拼成的软错气泡、或末尾拼接的 `\n⚠ ...` 软错）中提取并剥离错误，
 * 确保软错不会作为普通助手正文落盘，同时完整保留其之前的思考/工具/正常进度回复。
 */
function extractTurnSoftError(turn, replyText = "") {
  if (turn?.softError) {
    const found = turn.softError;
    turn.softError = null;
    return found;
  }
  if (turn && Array.isArray(turn.timelineOrder) && turn.timelineOrder.length > 0) {
    for (let i = turn.timelineOrder.length - 1; i >= 0; i--) {
      const entry = turn.timelineOrder[i];
      if (!entry || entry.type !== "agent" || !entry.ref) continue;
      const segText = String(entry.ref.text || "");
      if (isSoftAgentErrorReply(segText)) {
        turn.timelineOrder.splice(i, 1);
        if (turn.currentMessage === entry.ref) turn.currentMessage = null;
        turn.text = rebuildTurnAgentText(turn);
        return {
          raw: segText.trim(),
          message: stripSoftErrorPrefix(segText) || segText.trim(),
          retryable: isSoftNetworkReply(segText),
          httpStatus: extractHttpStatusFromSoftError(segText),
          trimmedReplyText: turn.text,
        };
      }
      const split = splitTrailingSoftAgentError(segText);
      if (split) {
        entry.ref.text = split.body;
        turn.text = rebuildTurnAgentText(turn);
        return {
          raw: split.rawError,
          message: split.error,
          retryable: isSoftNetworkReply(split.rawError),
          httpStatus: extractHttpStatusFromSoftError(split.rawError),
          trimmedReplyText: turn.text,
        };
      }
      break;
    }
  }
  const rawReply = String(replyText || "");
  if (isSoftAgentErrorReply(rawReply)) {
    if (turn) turn.text = "";
    return {
      raw: rawReply.trim(),
      message: stripSoftErrorPrefix(rawReply) || rawReply.trim(),
      retryable: isSoftNetworkReply(rawReply),
      httpStatus: extractHttpStatusFromSoftError(rawReply),
      trimmedReplyText: "",
    };
  }
  const splitReply = splitTrailingSoftAgentError(rawReply);
  if (splitReply) {
    if (turn) turn.text = splitReply.body;
    return {
      raw: splitReply.rawError,
      message: splitReply.error,
      retryable: isSoftNetworkReply(splitReply.rawError),
      httpStatus: extractHttpStatusFromSoftError(splitReply.rawError),
      trimmedReplyText: splitReply.body,
    };
  }
  return null;
}

/** 将轮次内已产生的思考/工具/计划/回执/引导用户消息/正常正文转为持久化消息条目（纯函数，可用于终态落盘与运行中热重载快照）。 */
function serializeTurnTimelineEntries(turn, doneAt, turnStartMs, {errorMessage = "", cancelled = false, settleStatus = true} = {}) {
  let thoughtIdx = 0;
  let agentIdx = 0;
  let replySaved = false;
  const cleanedTimeline = deduplicateTimelineThoughts(turn?.timelineOrder || []);
  let committedTurnAgentTexts = [];
  const entries = [];
  for (const entry of cleanedTimeline) {
    if (entry.type === "user") {
      const u = entry.ref;
      if (u && (u.text || (Array.isArray(u.images) && u.images.length > 0) || Number(u.imageCount) > 0)) {
        entries.push({
          id: u.id || `user-${doneAt}`,
          role: "user",
          text: String(u.text || ""),
          imageCount: Number(u.imageCount) || (Array.isArray(u.images) ? u.images.length : 0),
          ...(Array.isArray(u.images) && u.images.length ? {images: u.images} : {}),
          ts: u.ts || doneAt,
        });
        // 原生引导切分新用户片段：后续回复仅在当前引导片段内做前缀去重，并单独统计当前片段正文。
        committedTurnAgentTexts = [];
      }
    } else if (entry.type === "thought") {
      const th = entry.ref;
      const cleaned = String(th.text || "").trim();
      if (cleaned) {
        entries.push({
          id: th.id || `thought-${doneAt}-${thoughtIdx++}`,
          role: "thought",
          text: cleaned,
          startedAtMs: th.startedAtMs || turnStartMs,
          completedAtMs: th.completedAtMs || (settleStatus ? doneAt : null),
          ts: th.startedAtMs || doneAt,
        });
      }
    } else if (entry.type === "agent") {
      const ag = entry.ref;
      const split = splitTrailingSoftAgentError(ag?.text);
      const candidateText = split ? split.body : ag?.text;
      const deduped = deduplicateTurnAgentSegment(candidateText, committedTurnAgentTexts);
      const isNoise = !deduped ||
        isSoftAgentErrorReply(deduped) ||
        isSyntheticInterruptMessageText(deduped) ||
        (errorMessage && isDuplicateErrorAgentText(deduped, errorMessage));
      if (!isNoise && !(cancelled && isSoftAgentErrorReply(deduped))) {
        committedTurnAgentTexts.push(deduped);
        entries.push({
          id: ag.id || `agent-${doneAt}-${agentIdx++}`,
          role: "agent",
          text: deduped,
          ts: ag.ts || doneAt,
        });
        replySaved = true;
      }
    } else if (entry.type === "tool") {
      const t = entry.ref;
      entries.push({
        id: t.id,
        role: "tool",
        name: t.name,
        kind: t.kind || "",
        command: t.command,
        cwd: t.cwd,
        input: t.input || "",
        result: t.result || "",
        diffs: Array.isArray(t.diffs) && t.diffs.length ? t.diffs : undefined,
        exitCode: typeof t.exitCode === "number" ? t.exitCode : undefined,
        status: settleStatus && t.status === "running" ? "completed" : t.status,
        durationMs: t.durationMs,
        ts: t.ts || doneAt,
      });
    } else if (entry.type === "plan") {
      const p = entry.ref;
      if (p.text && p.text.trim()) {
        entries.push({
          id: p.id,
          role: "plan",
          title: p.title,
          text: p.text,
          filePath: p.filePath,
          status: p.status || "completed",
          requestFeedback: Boolean(p.requestFeedback),
          summary: p.summary || undefined,
          artifactType: p.artifactType || "plan",
          ts: p.ts || doneAt,
        });
      }
    } else if (entry.type === "receipt") {
      const r = entry.ref;
      entries.push({
        id: r.id,
        role: "receipt",
        kind: r.kind || "question",
        title: r.title || "交互记录",
        entries: Array.isArray(r.entries) ? r.entries : [],
        status: r.status || "completed",
        ts: r.ts || doneAt,
      });
    }
  }
  return {entries, replySaved, committedTurnAgentTexts};
}

/** 将轮次内已产生的思考/工具/计划/回执/引导用户消息/正常正文幂等持久化至会话记录，自动剔除软错误、合成中断占位及与报错重复的文本片段。 */
function persistTurnTimelineEntries(record, turn, doneAt, turnStartMs, {errorMessage = "", cancelled = false} = {}) {
  if (turn?.timelinePersisted) {
    return {
      replySaved: Boolean(turn.hasPersistedReply),
      committedTurnAgentTexts: Array.isArray(turn.persistedCommittedAgentTexts) ? turn.persistedCommittedAgentTexts : [],
    };
  }
  const {entries, replySaved, committedTurnAgentTexts} = serializeTurnTimelineEntries(turn, doneAt, turnStartMs, {
    errorMessage,
    cancelled,
    settleStatus: true,
  });
  const existingIds = new Set((record.messages || []).map(m => m?.id).filter(Boolean));
  for (const item of entries) {
    if (item.id && existingIds.has(item.id)) continue;
    if (item.id) existingIds.add(item.id);
    record.messages.push(item);
  }
  if (turn?.hasPlanUpdate && Array.isArray(turn.planSteps)) {
    record.plan = turn.planSteps; record.planExplanation = turn.planExplanation || null; record.planUserMsgId = turn.latestUserMsgId || turn.userMsgId || null;
  } else {
    record.plan = []; record.planExplanation = null; record.planUserMsgId = null;
  }
  if (turn) {
    turn.timelinePersisted = true;
    turn.hasPersistedReply = replySaved;
    turn.persistedCommittedAgentTexts = committedTurnAgentTexts;
  }
  return {replySaved, committedTurnAgentTexts};
}

/** 原生轮内引导成功时关闭当前流式思考/正文气泡、将引导用户消息按严格时间顺序写入 timelineOrder，并广播 `steer-applied` 边界事件。 */
function recordInTurnSteerMessage(record, activeTurn, agentId, {userMsgId, text, savedImages, now}) {
  if (activeTurn.currentThought) {
    activeTurn.currentThought.completedAtMs ||= now;
    activeTurn.currentThought = null;
    notify("agent/event", {
      agentId,
      sessionId: record.id,
      turnId: activeTurn.turnId,
      kind: "acp-update",
      update: {sessionUpdate: "agent_thought_complete"},
    });
  }
  if (activeTurn.currentMessage) {
    activeTurn.currentMessage = null;
    notify("agent/event", {
      agentId,
      sessionId: record.id,
      turnId: activeTurn.turnId,
      kind: "acp-update",
      update: {sessionUpdate: "agent_message_complete"},
    });
  }
  activeTurn.timelineOrder.push({
    type: "user",
    ref: {
      id: userMsgId,
      role: "user",
      text,
      imageCount: savedImages.length,
      images: savedImages,
      ts: now,
    },
  });
  commitTurnStep(activeTurn);
  activeTurn.latestUserMsgId = userMsgId;
  record.preview = text.trim().slice(0, 120);
  record.updatedAt = now;
  notify("agent/event", {
    agentId,
    sessionId: record.id,
    turnId: activeTurn.turnId,
    kind: "steer-applied",
    messageId: userMsgId,
  });
}

/** 读取历史会话时自动升级旧版以 `role: "agent"` 落盘的软错误为错误 Notice，并剔除合成中断/非用户占位与重复报错文本。 */
function normalizeStoredHubMessages(list) {
  if (!Array.isArray(list) || list.length === 0) return [];
  const pass1 = [];
  for (const msg of list) {
    if (!msg || typeof msg !== "object") continue;
    if (msg.role === "user") {
      const hasImages = Number(msg.imageCount) > 0 || (Array.isArray(msg.images) && msg.images.length > 0);
      if (!hasImages && isSyntheticNonUserMessageText(msg.text)) continue;
      pass1.push(msg);
      continue;
    }
    if (msg.role === "agent" && typeof msg.text === "string") {
      if (isSyntheticInterruptMessageText(msg.text)) continue;
      if (isSoftAgentErrorReply(msg.text)) {
        pass1.push({
          id: msg.id,
          role: "notice",
          text: stripSoftErrorPrefix(msg.text) || msg.text.trim(),
          error: true,
          ts: msg.ts,
        });
        continue;
      }
      const split = splitTrailingSoftAgentError(msg.text);
      if (split) {
        pass1.push({...msg, text: split.body});
        pass1.push({
          id: `${msg.id || "agent"}-err`,
          role: "notice",
          text: split.error,
          error: true,
          ts: msg.ts,
        });
        continue;
      }
    } else if (msg.role === "notice" && msg.error && typeof msg.text === "string") {
      const stripped = stripSoftErrorPrefix(msg.text);
      if (stripped && stripped !== msg.text) {
        pass1.push({...msg, text: stripped});
        continue;
      }
    }
    pass1.push(msg);
  }
  const out = [];
  let cursor = 0;
  while (cursor < pass1.length) {
    if (pass1[cursor]?.role === "user") {
      out.push(pass1[cursor]);
      cursor++;
    }
    const segStart = cursor;
    while (cursor < pass1.length && pass1[cursor]?.role !== "user") cursor++;
    const turnErrNotices = [];
    for (let i = segStart; i < cursor; i++) {
      const m = pass1[i];
      if (m.role === "notice" && m.error && typeof m.text === "string" && m.text.trim()) {
        turnErrNotices.push(m.text);
      }
    }
    const seenNotices = new Set();
    for (let i = segStart; i < cursor; i++) {
      const m = pass1[i];
      if (m.role === "agent" && turnErrNotices.some(err => isDuplicateErrorAgentText(m.text, err))) {
        continue;
      }
      if (m.role === "notice" && typeof m.text === "string") {
        const key = `${Boolean(m.error)}:${m.text.trim()}`;
        if (seenNotices.has(key)) continue;
        seenNotices.add(key);
      }
      out.push(m);
    }
  }
  return out;
}

function deduplicateTurnAgentSegment(rawText, priorTexts = []) {
  let text = String(rawText || "").trim();
  if (!text) return "";
  for (const prior of priorTexts) {
    const cleanPrior = String(prior || "").trim();
    if (!cleanPrior) continue;
    if (text === cleanPrior) return "";
    if (cleanPrior.length >= 12 && text.startsWith(cleanPrior)) {
      text = text.slice(cleanPrior.length).trim();
      if (!text) return "";
    }
  }
  return text;
}

function upsertTurnPlan(turn, planObj) {
  const key = planObj.filePath || planObj.id;
  const existing = turn.planMap.get(key);
  if (existing) {
    Object.assign(existing, planObj);
  } else {
    const rec = {...planObj, ts: Date.now()};
    turn.planMap.set(key, rec);
    turn.timelineOrder.push({type: "plan", ref: rec});
  }
}

function recordTurnPlanUpdate(turn, upd) {
  turn.serverAccepted = true;
  const planMd = typeof upd.markdown === "string" ? upd.markdown : (typeof upd.text === "string" ? upd.text : (typeof upd.plan === "string" ? upd.plan : ""));
  const artifactType = upd.artifactType || (/^task\.md$/i.test(path.basename(String(upd.path || "").replaceAll("\\", "/"))) ? "task" : "plan");
  const steps = Array.isArray(upd.entries) || upd.clear === true ? parsePlanSteps(upd.entries)
    : artifactType === "task" && planMd.trim() ? parsePlanChecklist(planMd) : null;
  if (steps !== null) {
    turn.hasPlanUpdate = true;
    turn.planSteps = steps;
    turn.planExplanation = steps.length ? String(upd.explanation || upd.title || turn.planExplanation || "") : null;
  }
  if (planMd.trim()) {
    upsertTurnPlan(turn, {
      id: String(upd.id || `plan-${Date.now()}`),
      title: String(upd.title || extractHubPlanTitle(planMd, upd.path)),
      text: planMd,
      filePath: upd.path ? String(upd.path) : undefined,
      status: upd.requestFeedback ? "running" : "completed",
      requestFeedback: Boolean(upd.requestFeedback),
      summary: upd.summary ? String(upd.summary) : undefined,
      artifactType: String(artifactType),
    });
  }
}

/**
 * ACP clients render file edits from `content` diff blocks. Pi and some OMP edit
 * modes return the patch/diff only inside `rawOutput.details`, so synthesize the
 * block from there when the agent did not send one. Mutates the forwarded update
 * so both the transcript and the live client see the same diff.
 */
function attachDerivedToolDiffs(upd, turn, tid) {
  if (!upd || (upd.sessionUpdate !== "tool_call" && upd.sessionUpdate !== "tool_call_update")) return;
  const content = Array.isArray(upd.content) ? upd.content : [];
  if (content.some(block => String(block?.type || "").toLowerCase() === "diff" && block.path)) return;
  const cachedInput = toolInputObject(turn?.toolMap?.get(tid)?.input);
  const updateInput = toolInputObject(upd.rawInput);
  const fallbackPath = typeof cachedInput?.path === "string" && cachedInput.path
    ? cachedInput.path
    : (typeof updateInput?.path === "string" ? updateInput.path : "");
  const derived = derivedToolDiffBlocks(upd.rawOutput, fallbackPath);
  if (derived.length) upd.content = [...content, ...derived];
}

// OMP truncates start content at 4k; keep just enough to match it.
const TOOL_ECHO_CACHE_CHARS = 4096;

function cachedToolInputEchoes(rawInput) {
  return toolInputEchoTexts(rawInput).map(echo => echo.slice(0, TOOL_ECHO_CACHE_CHARS));
}

function recordTurnToolUpdate(turn, tid, upd, now) {
  attachDerivedToolDiffs(upd, turn, tid);
  if (!turn.metaToolNames) turn.metaToolNames = new Map();
  const incomingTitle = String(upd.title || "");
  const title = isAcpMetaToolName(incomingTitle) ? incomingTitle : turn.metaToolNames.get(tid) || incomingTitle;
  const norm = normalizeAcpMetaToolName(title);
  if (!turn.metaToolIds) turn.metaToolIds = new Set();
  let rawInput = toolInputObject(upd.rawInput);
  if (turn.metaToolIds.has(tid) || isAcpMetaToolName(title)) {
    turn.metaToolIds.add(tid);
    turn.metaToolNames.set(tid, title);
    if (!turn.metaToolInputs) turn.metaToolInputs = new Map();
    if (!turn.settledMetaTools) turn.settledMetaTools = new Set();
    if (turn.settledMetaTools.has(tid)) return;
    if (rawInput) turn.metaToolInputs.set(tid, rawInput);
    const status = normalizePlanStepStatus(upd.status);
    if (!["completed", "failed", "skipped"].includes(status)) return;
    turn.settledMetaTools.add(tid);
    rawInput = turn.metaToolInputs.get(tid);
    turn.metaToolInputs.delete(tid);
    if (status !== "completed") return;
    if (rawInput) {
      if (["update_steps", "update_plan", "todowrite", "todo_write", "set_plan"].includes(norm)) {
        const arr = rawInput.steps || rawInput.plan || rawInput.todos || rawInput.entries;
        if (Array.isArray(arr)) {
          turn.hasPlanUpdate = true;
          turn.planSteps = parsePlanSteps(arr);
          turn.planExplanation = turn.planSteps.length ? String(rawInput.explanation || rawInput.summary || turn.planExplanation || "") : null;
        }
      } else if (norm === "update_focus") {
        const f = typeof rawInput.focus === "string" ? rawInput.focus : (typeof rawInput.status === "string" ? rawInput.status : "");
        if (f.trim()) turn.focusText = f.trim();
      } else if (norm === "task_boundary" && typeof rawInput.TaskName === "string") {
        turn.hasPlanUpdate = true;
        turn.planSteps = advancePlanFocus(turn.planSteps || [], rawInput.TaskName, rawInput.TaskStatus, rawInput.Mode);
        if (rawInput.TaskStatus || rawInput.Mode) turn.planExplanation = String(rawInput.TaskStatus || rawInput.Mode);
      }
    }
    return;
  }
  const existing = turn.toolMap.get(tid);
  const kindStr = String(upd.kind || existing?.kind || "").toLowerCase();
  const statusValue = String(upd.status || "").toLowerCase();
  const status = statusValue === "failed" ? "failed"
    : statusValue === "completed" ? "completed"
    : ["cancelled", "canceled", "declined"].includes(statusValue) ? "declined"
    : statusValue ? "running" : existing?.status || "running";
  const contentBlocks = Array.isArray(upd.content) ? upd.content : [];
  const meta = upd._meta && typeof upd._meta === "object" ? upd._meta : {};
  const terminalInfo = meta.terminal_info && typeof meta.terminal_info === "object" ? meta.terminal_info : null;
  const terminalOutputMeta = meta.terminal_output && typeof meta.terminal_output === "object" ? meta.terminal_output : null;
  const terminalOutput = typeof terminalOutputMeta?.data === "string" ? terminalOutputMeta.data : "";
  const terminalExit = meta.terminal_exit && typeof meta.terminal_exit === "object" ? meta.terminal_exit : null;
  const terminalEvent = Boolean(terminalInfo || terminalOutputMeta || terminalExit ||
    contentBlocks.some(b => String(b?.type || "").toLowerCase() === "terminal"));
  if (!turn.terminalToolIds) turn.terminalToolIds = new Set();
  if (terminalEvent) turn.terminalToolIds.add(tid);
  const terminalCall = turn.terminalToolIds.has(tid);
  const diffs = [];
  for (const b of contentBlocks) {
    if (String(b?.type || "").toLowerCase() === "diff" && b.path) {
      const oldStr = String(b.oldText || "");
      const newStr = String(b.newText || "");
      const diffText = typeof b.diff === "string" && b.diff.length > 0
        ? b.diff.slice(0, 48_000)
        : computeUnifiedDiff(b.path, oldStr, newStr);
      diffs.push({
        path: String(b.path),
        kind: b.kind ? String(b.kind) : (!oldStr && newStr ? "add" : (oldStr && !newStr ? "delete" : "update")),
        diff: diffText,
      });
    }
  }
  const inputEchoes = rawInput ? cachedToolInputEchoes(rawInput) : [];
  const cachedEchoes = Array.isArray(existing?.inputEchoes) ? existing.inputEchoes : [];
  const outputEchoes = cachedEchoes.length > 0
    ? cachedEchoes
    : inputEchoes.length > 0
      ? inputEchoes
      : cachedToolInputEchoes(toolInputObject(existing?.input));
  const outputText = toolOutputTextWithoutEchoTexts(upd.rawOutput, contentBlocks, outputEchoes);
  const inputText = upd.rawInput == null ? "" : typeof upd.rawInput === "string" ? upd.rawInput : JSON.stringify(upd.rawInput);
  // Legacy pi-acp sessions carry the shell command in `title` and put bash output/exit code in `_meta`.
  // A later update without rawInput must never overwrite a command the stream already carried.
  const explicitCommand = rawInput?.command || rawInput?.cmd || rawInput?.CommandLine;
  const command = explicitCommand || (existing?.command ? "" : (terminalCall ? commandTitleFromAcp(upd.title) : ""));
  const cwd = rawInput?.cwd || rawInput?.Cwd || terminalInfo?.cwd;
  const terminalExitCode = typeof terminalExit?.exit_code === "number" ? terminalExit.exit_code
    : typeof terminalExit?.exitCode === "number" ? terminalExit.exitCode : undefined;
  const initialResult = outputText ? outputText.slice(0, 24_000) : terminalOutput.slice(0, 24_000);
  if (existing) {
    if (title) existing.name = title;
    if (kindStr) existing.kind = kindStr;
    if (inputText && inputText !== "{}") existing.input = inputText.slice(0, 12_000);
    if (command) existing.command = String(command).slice(0, 4000);
    if (cwd) existing.cwd = String(cwd);
    if (outputText) existing.result = outputText.slice(0, 24_000);
    if (terminalOutput) existing.result = `${existing.result || ""}${terminalOutput}`.slice(0, 24_000);
    if (diffs.length) existing.diffs = diffs;
    existing.status = status;
    if (status === "completed" || status === "failed") {
      existing.durationMs = Math.max(0, now - (existing.startedAtMs || now));
    }
    if (upd.rawOutput && typeof upd.rawOutput === "object") {
      const ec = upd.rawOutput.exitCode ?? upd.rawOutput.exit_code;
      if (typeof ec === "number") existing.exitCode = ec;
    }
    if (typeof terminalExitCode === "number") existing.exitCode = terminalExitCode;
  } else {
    const rec = {
      id: tid,
      name: title || (kindStr === "execute" ? "Bash" : (kindStr || "工具调用")),
      kind: kindStr,
      command: command ? String(command).slice(0, 4000) : undefined,
      cwd: cwd ? String(cwd) : undefined,
      input: inputText.slice(0, 12_000),
      ...(inputEchoes.length ? {inputEchoes} : {}),
      result: initialResult,
      diffs,
      status,
      startedAtMs: now,
      ts: now,
      ...(typeof terminalExitCode === "number" ? {exitCode: terminalExitCode} : {}),
    };
    turn.toolMap.set(tid, rec);
    turn.timelineOrder.push({type: "tool", ref: rec});
  }
  if (status === "completed" || status === "failed" || status === "declined") turn.terminalToolIds.delete(tid);
}

const GENERIC_COMMAND_TITLES = new Set([
  "bash", "run_command", "run_command_line", "run_shell_command", "shell_command",
]);

function commandTitleFromAcp(title) {
  const clean = typeof title === "string" ? title.trim() : "";
  if (!clean) return "";
  return GENERIC_COMMAND_TITLES.has(clean.toLowerCase().replace(/[- ]/g, "_")) ? "" : clean;
}

function isSyntheticHubContinuation(text) {
  return isSyntheticNonUserMessageText(text);
}

function isVisibleHubUserMessage(msg) {
  if (msg?.role !== "user") return false;
  const hasImages = Number(msg.imageCount) > 0 || (Array.isArray(msg.images) && msg.images.length > 0);
  return hasImages || !isSyntheticNonUserMessageText(msg?.text);
}

function buildContextBridgedPrompt(record, text, userMsgId) {
  const prior = (record.messages || [])
    .filter(msg => (msg.role === "user" || msg.role === "agent") && msg.id !== userMsgId && typeof msg.text === "string" && msg.text.trim())
    .slice(-16);
  if (prior.length === 0) return text;
  let budget = 20_000;
  const picked = [];
  for (let i = prior.length - 1; i >= 0 && budget > 0; i--) {
    const msg = prior[i];
    const chunk = msg.text.trim().slice(0, Math.min(2000, budget));
    picked.unshift(`${msg.role === "user" ? "用户" : "助手"}：${chunk}`);
    budget -= chunk.length;
  }
  return `[以下为此会话此前的对话上下文，请自然承接继续回答，勿提及此系统提示]\n${picked.join("\n\n")}\n\n[当前用户消息]\n${text}`;
}

const networkWaiters = createNetworkWaiterRegistry();

function wakeNetworkWaiters(source = "poke") {
  return networkWaiters.wakeAll(source);
}

function sleepCancellable(turn, delayMs) {
  if (!delayMs || delayMs <= 0) return Promise.resolve(!turn.cancelled);
  if (turn.cancelled) return Promise.resolve(false);
  return new Promise(resolve => {
    let done = false;
    const finish = ok => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      if (turn.abortRetry === onAbort) turn.abortRetry = null;
      resolve(ok);
    };
    const onAbort = () => finish(false);
    turn.abortRetry = onAbort;
    const timer = setTimeout(() => finish(true), delayMs);
    timer.unref?.();
  });
}

function startAgyLogMonitor(logFile, onInternalRetry, onActivity = null) {
  if (!logFile || typeof onInternalRetry !== "function") return {stop() {}};
  let stopped = false;
  let offset = 0;
  let remainder = "";
  let polling = false;
  let watcher = null;
  let fallbackTimer = null;
  let fallbackIntervalMs = 0;
  const syncFallbackTimer = () => {
    if (stopped) return;
    // inotify (fs.watch) 正常挂载时毫秒级感知，兜底轮询降至 15s（大幅减少空闲 stat/read 唤醒）；
    // 仅在日志文件尚未创建或 fs.watch 不可用时短时回退至 500ms。
    const desired = watcher ? 15000 : 500;
    if (fallbackTimer && fallbackIntervalMs === desired) return;
    if (fallbackTimer) clearInterval(fallbackTimer);
    fallbackIntervalMs = desired;
    fallbackTimer = setInterval(() => { void poll(); }, desired);
    fallbackTimer.unref?.();
  };
  const attachWatcher = () => {
    if (stopped || watcher) return;
    try {
      watcher = watchFileSync(logFile, {persistent: false}, () => { void poll(); });
      watcher.on("error", () => {
        try { watcher?.close(); } catch {}
        watcher = null;
        syncFallbackTimer();
      });
    } catch {
      watcher = null;
    }
    syncFallbackTimer();
  };
  const initPromise = fs.stat(logFile).then(st => {
    offset = st.size;
    attachWatcher();
  }, () => {
    offset = 0;
    syncFallbackTimer();
  });
  const poll = async () => {
    if (stopped || polling) return;
    polling = true;
    try {
      await initPromise;
      if (stopped) return;
      const st = await fs.stat(logFile).catch(() => null);
      if (!st) return;
      if (!watcher) attachWatcher();
      if (st.size < offset) {
        offset = 0;
        remainder = "";
      }
      if (st.size <= offset) return;
      const readLen = Math.min(st.size - offset, 65_536);
      const fh = await fs.open(logFile, "r");
      let chunk = "";
      try {
        const buf = Buffer.allocUnsafe(readLen);
        const {bytesRead} = await fh.read(buf, 0, readLen, offset);
        offset += bytesRead;
        chunk = buf.subarray(0, bytesRead).toString("utf8");
      } finally {
        await fh.close();
      }
      if (stopped || !chunk) return;
      const combined = remainder + chunk;
      const lines = combined.split(/\r?\n/);
      remainder = lines.pop() || "";
      let sawActivity = false;
      for (const line of lines) {
        if (stopped) break;
        const parsed = parseAgyInternalRetryLine(line);
        if (parsed) {
          onInternalRetry(parsed);
        } else if (!sawActivity && /(?:llm_monitor\.go|cascade_manager\.go|streamGenerateContent)/i.test(line) && !/(?:fetchAvailableModels|loadCodeAssist|reconcile)/i.test(line)) {
          sawActivity = true;
        }
      }
      if (sawActivity && !stopped && typeof onActivity === "function") onActivity();
    } catch {}
    finally { polling = false; }
  };
  syncFallbackTimer();
  return {
    stop() {
      stopped = true;
      if (fallbackTimer) {
        clearInterval(fallbackTimer);
        fallbackTimer = null;
      }
      if (watcher) {
        try { watcher.close(); } catch {}
        watcher = null;
      }
    },
  };
}

async function handleRequest(method, params = {}) {
  if (method === "agents/install" || method === "agents/uninstall") {
    if (packageOperation) throw new Error("已有安装或卸载任务正在执行，请完成后重试");
    const id = params.manifest?.id ?? params.agentId;
    if (typeof id !== "string" || !/^[a-z0-9][a-z0-9_-]{0,47}$/.test(id) || (params.agentId && params.agentId !== id)) throw new Error("Agent 标识无效");
    const operationId = params.operationId ?? randomUUID();
    if (typeof operationId !== "string" || !/^[a-zA-Z0-9._-]{1,100}$/.test(operationId)) throw new Error("安装任务标识无效");
    const op = {
      agentId: id,
      method,
      operationId,
      cancelled: false,
      child: null,
      deadline: Date.now() + (method === "agents/install" ? 20 * 60_000 : 2 * 60_000),
    };
    packageOperation = op;
    try { return await dispatchRequest(method, params); }
    finally { if (packageOperation === op) packageOperation = null; }
  }
  if (!SESSION_MUTATIONS.has(method)) return dispatchRequest(method, params);
  validateAgentId(params.agentId);
  sessionFile(params.agentId, params.sessionId);
  const key = `${params.agentId}:${params.sessionId}`;
  if (method !== "sessions/delete" && (busySessions.has(key) || activeTurns.has(key))) throw new Error("该会话正在处理请求，请先等待完成或中断");
  busySessions.set(key, (busySessions.get(key) || 0) + 1);
  const preparation = method === "sessions/prompt" ? {cancelled: false} : null;
  if (preparation) preparingPrompts.set(key, preparation);
  let reserved = true;
  function releaseReservation() {
    if (!reserved) return;
    reserved = false;
    if (preparation && preparingPrompts.get(key) === preparation) preparingPrompts.delete(key);
    const remaining = (busySessions.get(key) || 1) - 1;
    if (remaining <= 0) busySessions.delete(key);
    else busySessions.set(key, remaining);
  }
  try { return await dispatchRequest(method, params, releaseReservation); }
  finally { releaseReservation(); }
}

let opsRpcDispatcher = null;
function getOpsRpcDispatcher() {
  if (!opsRpcDispatcher) {
    opsRpcDispatcher = createOpsRpcDispatcher({
      home: HOME,
      devTools,
      prepareNativeCli,
      gatewayConfig,
      debugHub,
      activeTurns,
      busySessions,
      stopDriver,
      isAgyCloneId,
      profileRouters,
      sessions,
      getPluginControlServer: () => pluginControlServer,
      remoteEndpointStore,
      baseEnv,
      getNetworkConfig: () => networkConfig,
      getUserGlobalEnv: () => userGlobalEnv,
      setUserGlobalEnv: next => { userGlobalEnv = next; userGlobalEnvError = null; },
      notify,
      pluginKernel,
      studioOverrideService,
      pluginMarket,
      validateAgentId,
      selfBuildService,
      askClient,
      computerUseHub,
      antigravityInstallation,
      manifests,
      nativeRemoteControlDaemons,
      listStoredSessions,
      isAgyEngine,
      stripAnsi,
      loadStoredSession,
      openCodeDatabaseForAgent,
      ompAgentDirectoryForAgent,
      homeForAgent,
      geminiDirForAgent,
    });
  }
  return opsRpcDispatcher;
}

async function dispatchRequest(method, params = {}, releaseReservation) {
  if (method === "initialize") {
    await initialUserEnvReady;
    await loadPersistedDelegationJobs();
    if (!pluginKernel.generationId) {
      await pluginKernel.boot();
      await studioOverrideService.refresh().catch(() => {});
      schedulePluginUpdates();
    }
    if (!pluginControlServer) {
      try {
        const ctlOpts = {
          ...(process.env.GALIAIS_PLUGIN_CTL_SOCKET ? {socketPath: process.env.GALIAIS_PLUGIN_CTL_SOCKET} : {}),
          selfBuildService,
          studioOverrideService,
          onMobileUse: (action, actionParams = {}) => askClient("mobileUse/execute", {action, params: actionParams}), onInAppBrowser: (action, actionParams = {}) => askClient("browser/execute", {action, params: actionParams}),
          onComputerUse: (action, actionParams = {}) => computerUseHub.execute(action, actionParams, {origin: "mcp"}), getGatewayPort: () => gatewayConfig.port, getGatewayToken: () => gatewayConfig.token || "",
          onToolchain: async (action, p = {}) => {
            const onProgress = evt => notify("toolchains/progress", evt);
            const onAptExec = req => askClient("toolchains/aptExec", req);
            const hostCanApt = () => askClient("toolchains/aptStatus", {}).then(r => Boolean(r?.aptWritable)).catch(() => false);
            if (action === "toolchains") {
              const sub = String(p.action || "list").toLowerCase();
              if (sub === "versions") return await toolchainHub.fetchAvailableVersions({home: HOME, id: p.id, refresh: p.refresh === true});
              if (sub === "install") return await toolchainHub.installToolchain({home: HOME, id: p.id, version: p.version || "", setDefault: p.setDefault !== false, extraTargets: p.extraTargets, aptComponents: p.aptComponents, onProgress, onAptExec});
              if (sub === "use") return await toolchainHub.useToolchainVersion({home: HOME, id: p.id, version: p.version, hasHostAptBridge: await hostCanApt()});
              if (sub === "uninstall") return await toolchainHub.uninstallToolchain({home: HOME, id: p.id, version: p.version || "", hasHostAptBridge: await hostCanApt()});
              if (sub === "cancel") { notify("toolchains/cancelApt", {}); return toolchainHub.cancelActiveOperations(); }
              if (sub === "mirror_preset") return await toolchainHub.applyMirrorPreset({home: HOME, preset: p.preset || "cn"});
              if (sub === "caches") return await toolchainHub.getCacheStats(HOME);
              if (sub === "clean_caches") return await toolchainHub.cleanCaches({home: HOME, ids: p.ids || [], onAptExec});
              return await toolchainHub.listToolchains(HOME, {hasHostAptBridge: await hostCanApt()});
            }
            if (action === "deps") {
              const sub = String(p.action || "scan").toLowerCase();
              if (sub === "scan") return await projectDeps.scanProjectDeps({home: HOME, cwd: p.cwd});
              if (sub.startsWith("apt_")) return await projectDeps.runAptAction({home: HOME, action: sub.slice(4), query: p.query, packages: p.packages, onProgress, onAptExec});
              return await projectDeps.runProjectDepAction({home: HOME, cwd: p.cwd, ecosystem: p.ecosystem, action: sub, packages: p.packages, dev: p.dev === true, onProgress});
            }
            if (action === "compile") {
              return await projectDeps.runCompile({home: HOME, ...p, onProgress});
            }
            throw new Error(`未知工具链控制动作：${action}`);
          },
          onHostInstallApk: (apkPath, opts = {}) => askClient("selfBuild/installApk", {
            apkPath,
            requireConfirmation: opts?.requireConfirmation === true,
            details: String(opts?.details || ""),
            deferUntilIdle: opts?.deferUntilIdle === true,
            target: opts.target, expectedSha256: opts.expectedSha256,
          }),
          onHostStatus: () => askClient("selfBuild/hostStatus", {}),
          onHostRollbackRequest: () => askClient("selfBuild/requestRollback", {}),
          onHostCleanup: () => askClient("selfBuild/hostCleanup", {}),
          onDelegate: (action, actionParams = {}) => handleUnifiedDelegateAction(action, actionParams),
          onSessionControl: (action, actionParams = {}) => handleUnifiedSessionControl(action, actionParams),
          isPersonTurnRunning: () => activeTurns.size > 0,
          onHealth: async () => ({
            runningDelegations: [...delegationJobs.values()].filter(j => j.status === "running").length,
            activeDrivers: drivers.size,
            builtinMcpMode: await extSync.readBuiltinMcpMode().catch(() => "native"),
          }),
        };
        pluginControlServer = await startPluginControlServer(pluginKernel, ctlOpts);
      } catch (ctlErr) {
        console.error("插件控制通道启动失败：", ctlErr?.message || ctlErr);
      }
    }
    initialized = true;
    return {version: "guap-1.0", protocols: ["acp", "pi-rpc", "ndjson", "exec-stream"], capabilities: {asyncPrompt: true, universalSteer: true}, pluginGeneration: pluginKernel.generationId};
  }
  if (!initialized) throw new Error("Agent Hub 尚未初始化");

  switch (method) {
    case "agentConfig/revision": return await agentConfigStore.revision(params);
    case "agentConfig/list": return await agentConfigStore.list(params);
    case "agentConfig/read": return await agentConfigStore.read(params);
    case "agentConfig/validate": return await agentConfigStore.validate(params);
    case "agentConfig/editField": return await agentConfigStore.editField(params);
    case "agentConfig/write": return await agentConfigStore.write(params);
    case "agentConfig/restore": return await agentConfigStore.write(params, true);
    case "agentConfig/reload": {
      const requestedId = String(params.agentId || "").trim();
      const targetId = requestedId === "opencode" ? "opencode2" : requestedId;
      const baseId = resolveControlBaseEngine(targetId);
      if (!["antigravity", "pi", "omp", "opencode2"].includes(baseId)) throw new Error("请使用原生引擎重载入口");
      validateAgentId(targetId);
      if ([...activeTurns.keys(), ...busySessions.keys()].some(key => key.startsWith(`${targetId}:`))) {
        return {ok: false, busy: true};
      }
      stopDriver(targetId);
      return {ok: true};
    }
    case "agentControl/read": {
      const targetId = String(params?.agentId || "").trim();
      if (!targetId) throw new Error("缺少 agentId");
      const profile = readAgentControlProfileSync(targetId, {home: HOME});
      const baseEngineId = resolveControlBaseEngine(targetId);
      const fingerprint = computeAgentControlFingerprint(profile);
      if (params?.lightweight === true) {
        return {
          agentId: targetId,
          baseEngineId,
          enabled: Boolean(profile.enabled),
          fingerprint,
        };
      }
      return {
        agentId: targetId,
        baseEngineId,
        profile,
        fingerprint,
        capture: readCapturedWireSnapshot(targetId, {home: HOME}),
        defaultArtifactsPrompt: DEFAULT_GALIAIS_ARTIFACTS_PROMPT,
      };
    }
    case "agentControl/write": {
      const targetId = String(params?.agentId || "").trim();
      if (!targetId) throw new Error("缺少 agentId");
      const {profile: saved, baseEngineId, fingerprint} = await writeAgentControlProfile(targetId, params?.profile || {}, {home: HOME});
      if (baseEngineId === "antigravity") await syncProfileRouter(targetId, hasActiveWireOverrides(saved));
      return {
        agentId: targetId,
        baseEngineId,
        profile: saved,
        fingerprint,
        capture: readCapturedWireSnapshot(targetId, {home: HOME}),
        defaultArtifactsPrompt: DEFAULT_GALIAIS_ARTIFACTS_PROMPT,
      };
    }
    case "agentControl/reset": {
      const targetId = String(params?.agentId || "").trim();
      if (!targetId) throw new Error("缺少 agentId");
      const {profile: reset, baseEngineId, fingerprint} = await resetAgentControlProfile(targetId, {home: HOME, inherit: params.inherit === true});
      if (baseEngineId === "antigravity") await syncProfileRouter(targetId, hasActiveWireOverrides(reset));
      return {
        agentId: targetId,
        baseEngineId,
        profile: reset,
        fingerprint,
        capture: readCapturedWireSnapshot(targetId, {home: HOME}),
        defaultArtifactsPrompt: DEFAULT_GALIAIS_ARTIFACTS_PROMPT,
      };
    }
    case "agentControl/clearCapture": {
      const targetId = String(params?.agentId || "").trim();
      if (!targetId) throw new Error("缺少 agentId");
      await clearCapturedWireSnapshot(targetId, {home: HOME});
      return {agentId: targetId, capture: null};
    }
    case "agentControl/capture": {
      const targetId = String(params?.agentId || "").trim();
      if (!targetId) throw new Error("缺少 agentId");
      return {
        agentId: targetId,
        capture: readCapturedWireSnapshot(targetId, {home: HOME}),
      };
    }
    case "hub/configure": {
      if (params.gateway) {
        gatewayConfig = {port: Number(params.gateway.port) || 0, token: String(params.gateway.token || "")};
      }
      if (params.network) {
        await updateNetworkConfig(params.network);
      }
      if (Array.isArray(params.manifests)) {
        const isAllowedAgy = m => m?.id === "antigravity" || m?.baseEngineId === "antigravity" || /^ag_[a-z0-9_-]+$/i.test(String(m?.id || ""));
        const isAllowedPi = m => m?.id === "pi" || m?.baseEngineId === "pi" || m?.protocol === "pi-rpc" || /^pi_[a-z0-9_-]+$/i.test(String(m?.id || ""));
        manifests.clear();
        for (const m of params.manifests) {
          if (!m || typeof m.id !== "string" || !SAFE_AGENT_ID_RE.test(m.id)) continue;
          if (isAllowedAgy(m)) {
            manifests.set(m.id, {...m, protocol: "acp", preinstalled: false,
              install: {...m.install, strategy: "builtin", binaryPath: antigravityInstallation.binary},
              launch: {...m.launch, command: antigravityInstallation.binary, args: Array.isArray(m.launch?.args) && m.launch.args.length ? m.launch.args : ["acp"],
                authLoginCommand: "'" + antigravityInstallation.binary.replace(/'/g, "'\\''") + "' acp --login"}});
          } else if (isAllowedPi(m)) {
            manifests.set(m.id, {
              ...m,
              protocol: "pi-rpc",
              preinstalled: false,
              install: {
                strategy: "npm",
                package: "@earendil-works/pi-coding-agent",
                versionArgs: ["--version"],
                requiredCommands: ["node", "npm"],
                ignoreScripts: true,
                ...(m.install || {}),
              },
              launch: {
                command: "pi",
                args: ["--mode", "rpc"],
                authLoginCommand: "pi",
                ...(m.launch || {}),
              },
            });
          } else {
            manifests.set(m.id, m);
          }
        }
      }
      return {ok: true, count: manifests.size};
    }

    case "network/configure": {
      await updateNetworkConfig(params.network || params);
      sessionForceHttp1.clear();
      wakeNetworkWaiters("configure");
      return {ok: true};
    }

    case "network/poke": {
      // 前台/网络恢复时顺带给在途 ACP 轮次新的静止窗口，避免 Doze 期间的无帧被误判 stall。
      let refreshed = 0;
      for (const drv of drivers.values()) {
        if (typeof drv?.refreshPromptWatchersAfterResume === "function") {
          refreshed += drv.refreshPromptWatchersAfterResume() || 0;
        }
      }
      return {ok: true, woken: wakeNetworkWaiters("poke"), refreshed};
    }

    case "network/test": {
      const config = params.network ? normalizeDownloadNetwork(params.network) : networkConfig;
      const npmBin = await resolveBinary({launch:{command:"npm"}, install:{}});
      if (!npmBin) throw new Error("缺少 npm，无法检查下载来源");
      const {stdout} = await execFileAsync(npmBin, ["config", "get", "registry"], {timeout:5_000, env:baseEnv(null, null, config)});
      const registry = normalizeDownloadNetwork({npmRegistry:stdout.trim()}).npmRegistry;
      if (!registry) throw new Error("npm 未返回下载来源");
      const npmUrl = registry + "/-/ping";
      const ghUrl = githubDownloadUrl("https://github.com/", config);
      const [npmRes, ghRes] = await Promise.all([
        probeEndpointWithCurl(npmUrl, config, false),
        probeEndpointWithCurl(ghUrl, config, true),
      ]);
      return {
        ok: npmRes.ok && ghRes.ok,
        npm: npmRes,
        github: ghRes,
      };
    }

    case "agents/cancelInstall": {
      const targetId = params.agentId;
      const operation = packageOperation;
      if (!operation || operation.method !== "agents/install" || operation.agentId !== targetId || operation.operationId !== params.operationId ||
          ["completed", "failed", "cancelled"].includes(installationStates.get(targetId)?.phase)) {
        return {ok: true, cancelled: false};
      }
      operation.cancelled = true;
      const child = operation.child;
      if (child) {
        signalInstaller(child, "SIGTERM");
        const timer = setTimeout(() => {
          if (operation.child === child) signalInstaller(child, "SIGKILL");
        }, 2000);
        child.once("close", () => clearTimeout(timer));
      }
      updateInstallProgress(targetId, "cancelling", installationStates.get(targetId)?.step ?? 1);
      return {ok: true, cancelled: true, agentId: targetId, operationId: operation.operationId};
    }

    case "agents/status": {
      const targetId = params.agentId;
      const list = targetId ? (manifests.has(targetId) ? [manifests.get(targetId)] : []) : [...manifests.values()];
      const statuses = await Promise.all(list.map(m => probeAgent(m)));
      return {statuses};
    }

    case "agents/install": {
      const targetId = validateAgentId(params.agentId || params.manifest?.id);
      const rawManifest = params.manifest || manifests.get(targetId);
      if (!rawManifest) throw new Error(`未找到 Agent 清单：${targetId}`);
      if (rawManifest.preinstalled === true || rawManifest.install?.strategy === "builtin" || isAgyEngine(rawManifest)) {
        throw new Error("请在 Agent 管理页安装或更新此 CLI");
      }
      const manifest = isPiEngine(rawManifest)
        ? {
            ...rawManifest,
            protocol: "pi-rpc",
            preinstalled: false,
            install: {
              strategy: "npm",
              package: "@earendil-works/pi-coding-agent",
              versionArgs: ["--version"],
              requiredCommands: ["node", "npm"],
              ignoreScripts: true,
              ...(rawManifest.install || {}),
            },
            launch: {
              command: "pi",
              args: ["--mode", "rpc"],
              authLoginCommand: "pi",
              ...(rawManifest.launch || {}),
            },
          }
        : rawManifest;
      manifests.set(targetId, manifest);
      // 锁已由外层 handleRequest 统一持有；若测试代码直调 dispatchRequest 则兜底补锁
      let ownOp = null;
      if (!packageOperation) {
        ownOp = {
          method: "agents/install",
          agentId: targetId,
          operationId: String(params.operationId || randomUUID()),
          deadline: Date.now() + 20 * 60_000,
          cancelled: false,
          child: null,
        };
        packageOperation = ownOp;
      }
      try {
        return await runInstall(manifest);
      } finally {
        if (ownOp && packageOperation === ownOp) packageOperation = null;
      }
    }

    case "agents/uninstall": {
      const targetId = validateAgentId(params.agentId || params.manifest?.id);
      const manifest = params.manifest || manifests.get(targetId);
      if (!manifest) throw new Error(`未找到 Agent 清单：${targetId}`);
      if (manifest.preinstalled === true || manifest.install?.strategy === "builtin" || isAgyEngine(manifest)) {
        throw new Error("此 CLI 不支持通过包管理器卸载");
      }
      let ownOp = null;
      if (!packageOperation) {
        ownOp = {
          method: "agents/uninstall",
          agentId: targetId,
          operationId: randomUUID(),
          deadline: Date.now() + 2 * 60_000,
          cancelled: false,
          child: null,
        };
        packageOperation = ownOp;
      }
      try {
        await runUninstall(manifest);
        return await probeAgent(manifest);
      } finally {
        if (ownOp && packageOperation === ownOp) packageOperation = null;
      }
    }

    case "workspace/exec": return workspaceExec(params, baseEnv(null, null));
    case "workspace/search": return workspaceSearch(params, baseEnv(null, null));
    case "cli/status": return cliUpdater.status();
    case "cli/check": return cliUpdater.check(params);
    case "cli/install": {
      const res = await cliUpdater.install(params);
      if (params?.agentId === "antigravity") {
        const updated = await hotReloadAntigravityCli();
        return {update: updated};
      }
      return res;
    }
    case "cli/cancel": return cliUpdater.cancel(params);
    case "cli/restore": {
      const res = await cliUpdater.restore(params);
      if (params?.agentId === "antigravity") {
        const updated = await hotReloadAntigravityCli();
        return {update: updated};
      }
      return res;
    }
    case "cli/markApplied": {
      const id = String(params?.agentId || "").trim();
      CLI_DIRECTORIES = await cliPathDirectories();
      const updated = await cliUpdater.markApplied(id);
      return {update: updated};
    }

    case "agents/stop": {
      stopDriver(params.agentId);
      return {ok: true};
    }

    case "agents/authStart": {
      const m = params.manifest || manifests.get(params.agentId) || {id: params.agentId, name: params.agentId, launch: {}};
      return await startAuth(m, params.mode || "oauth");
    }

    case "agents/authInput": {
      return writeAuthInput(params.agentId, params.text);
    }

    case "agents/authStatus": {
      return await queryAuthStatus(params.agentId);
    }

    case "agents/authLogout": {
      return await logoutAuth(params.agentId);
    }

    case "agents/authCancel": {
      stopAuth(params.agentId);
      return {ok: true};
    }

    case "sessions/list": {
      const agentId = params.agentId;
      if (agentId) validateAgentId(agentId);
      const pluginDriverIds = [...pluginKernel.drivers.values()].filter(d => d.executable).map(d => d.id);
      const diskAgentIds = [];
      if (!agentId) {
        try {
          const entries = await fs.readdir(SESSIONS_ROOT, {withFileTypes: true});
          for (const e of entries) {
            if (e.isDirectory() && SAFE_AGENT_ID_RE.test(e.name) && !e.name.includes("..")) {
              diskAgentIds.push(e.name);
            }
          }
        } catch (error) { if (error.code !== "ENOENT") throw error; }
      }
      const allIds = [...new Set([...manifests.keys(), ...pluginDriverIds, ...diskAgentIds])];
      const includeArchived = params.includeArchived === true;
      let unreadableCount = 0;
      const reportUnreadable = () => { unreadableCount++; };
      const all = (agentId
        ? await listStoredSessions(agentId, reportUnreadable)
        : (await Promise.all(allIds.map(id => listStoredSessions(id, reportUnreadable)))).flat()
      ).filter(s => includeArchived || !s.archived);
      return {
        unreadableCount,
        sessions: all.map(s => {
          const resolved = resolveManifestOrNull(s.agentId);
          return {
            agentId: s.agentId,
            driverName: s.driverName || resolved?.name || null,
            driverAvailable: Boolean(resolved),
            id: s.id,
            sessionLink: buildSessionLink(s.agentId, s.id),
            shortLink: buildShortSessionLink(s.agentId, s.id),
            remoteSessionId: s.remoteSessionId || null,
            archived: Boolean(s.archived),
            title: sessionTitle(s),
            preview: typeof s.preview === "string" && isSoftAgentErrorReply(s.preview) ? stripSoftErrorPrefix(s.preview) : (s.preview || ""),
            cwd: s.cwd || path.join(HOME, "workspace"),
            updatedAt: s.updatedAt || Date.now(),
            model: s.model || null,
            mode: s.mode || null,
            providerId: s.providerId || null,
            allowDelegation: s.allowDelegation !== false,
            parentSessionId: s.parentSessionId || null,
            parentKind: s.parentKind || null,
            running: activeTurns.has(`${s.agentId}:${s.id}`),
            activeTurnId: activeTurns.get(`${s.agentId}:${s.id}`)?.turnId,
          };
        }),
      };
    }

    case "sessions/create": {
      const m = requireManifest(params.agentId);
      checkBotDriver(m, params.botBinding, params);
      if (params.botSession === true && m.protocol === "plugin-driver" && !params.botBinding) {
        throw new Error("请先选择并确认 Bot 驱动");
      }
      const desktop = await desktopForLaunch(m.id, params, params.provider, params.apiKey);
      const requestedCwd = desktop ? params.cwd : params.cwd || path.join(HOME, "workspace");
      if (typeof requestedCwd !== "string" || !path.isAbsolute(requestedCwd) || /[\r\n\0]/.test(requestedCwd)) throw new Error("工作目录必须是绝对路径");
      const cwd = desktop ? requestedCwd : await fs.realpath(requestedCwd);
      if (!desktop && !(await fs.stat(cwd)).isDirectory()) throw new Error("工作目录不存在");
      const id = randomUUID();
      let remoteSessionId = null;
      let availableModels = [];
      let availableModes = [];
      let configOptions = [];
      let acpConfigAliases = {};
      let availableCommands = [];
      let currentModel = params.model || null;
      let defaultModel = null;
      let currentMode = null;
      const key = `${m.id}:${id}`;
      let modeViaConfig = false;
      const requestedMode = typeof params.mode === "string" && params.mode.trim() ? params.mode.trim() : null;
      const requestedEffort = typeof params.effort === "string" && params.effort.trim() ? params.effort.trim() : null;
      const isAgyM = isAgyEngine(m);
      const parsedParamModel = (isAgyM && !params.provider?.id && params.model) ? splitAgyModelEffort(params.model) : null;
      const explicitEffort = requestedEffort || parsedParamModel?.effort || null;
      const launchOpts = {
        ...(desktop ? {remoteEndpointId: desktop.id, remoteUpdatedAt: desktop.updatedAt} : {}),
        bypassPermissions: requestedMode === "bypass" || params.bypassPermissions === true,
        sandbox: params.sandbox === true,
        agentName: typeof params.agentName === "string" ? params.agentName.trim() : "",
        transport: typeof params.transport === "string" ? params.transport.trim() : "acp",
      };
      if (params.botSession && requestedMode === "plan" && launchOpts.bypassPermissions) {
        throw new Error("只读 Bot 不能跳过审批");
      }
      const useAgyStreamJson = isAgyM && (launchOpts.transport === "stream-json" || Boolean(params.provider?.id));
      if (typeof params.apiKey === "string" && params.apiKey.trim()) sessionApiKeys.set(key, params.apiKey.trim());
      try {
        if (m.protocol === "acp" && !useAgyStreamJson) {
          const drv = await getDriver(m, cwd, params.provider || null, id, params.apiKey || null, launchOpts);
          const mcpServers = desktop ? [] : await mcpServersForSession(m.id, id, cwd, params.allowDelegation === true);
          const created = await drv.newSession(cwd, mcpServers);
          if (!created?.sessionId) throw new Error("Agent 未返回有效会话标识");
          remoteSessionId = created.sessionId;
          drv._attachedSessionId = remoteSessionId;
          availableCommands = Array.isArray(drv.availableCommands) ? drv.availableCommands : [];
          const normalizedConfig = normalizeConfigOptionsForAgent(m.id, params.provider?.id || null, created?.configOptions);
          const createdConfigModels = modelsFromConfigOptions(normalizedConfig.configOptions);
          const createdModelCount = Array.isArray(created?.models?.availableModels) ? created.models.availableModels.length : 0;
          const createdModelCfgCount = createdConfigModels.length;
          drv._modelCatalogLoaded = createdModelCount > 0 || createdModelCfgCount > 0;
          if (createdModelCount > 0) {
            if (isAgyM) {
              const merged = desktop ? created.models.availableModels : mergeHiddenModelsIntoRawList(created.models.availableModels);
              if (!desktop) setCachedAgyRawModels(merged);
              availableModels = groupAgyModelsList(merged);
            } else {
              availableModels = normalizeGatewayModels(m.id, params.provider?.id || null, created.models.availableModels);
            }
          } else if (createdModelCfgCount > 0) {
            availableModels = createdConfigModels;
          } else if (isAgyM && !desktop && isHiddenRouterEnabled()) {
            const merged = mergeHiddenModelsIntoRawList(getCachedAgyRawModels());
            setCachedAgyRawModels(merged);
            availableModels = groupAgyModelsList(merged);
          }
          const rawCurrentModelWire = created?.models?.currentModelId || null;
          const rawCurrentModel = toAppModel(m.id, params.provider?.id || null, rawCurrentModelWire)
            || (Array.isArray(normalizedConfig.configOptions) ? (normalizedConfig.configOptions.find(opt => opt?.id === "model")?.currentValue || null) : null);
          availableModes = availableModesForManifest(m, created?.modes?.availableModes, normalizedConfig.configOptions);
          modeViaConfig = availableModes.length > 0 && !created?.modes?.availableModes?.length;
          if (availableModes.length) currentMode = reportedMode(created);
          if (Array.isArray(normalizedConfig.configOptions)) configOptions = normalizedConfig.configOptions;
          acpConfigAliases = normalizedConfig.aliases;
          let remoteCurrentEffort = Array.isArray(configOptions)
            ? (thoughtConfigOption(configOptions)?.currentValue || null)
            : null;
          if (isAgyM && rawCurrentModel) {
            const split = splitAgyModelEffort(rawCurrentModel);
            currentModel = split.baseId;
            if (!remoteCurrentEffort && split.effort) remoteCurrentEffort = split.effort;
            if (!explicitEffort && split.effort) params.effort = split.effort;
          } else {
            currentModel = rawCurrentModel;
          }
          defaultModel = currentModel;
          const desiredEffort = explicitEffort || (typeof params.effort === "string" ? params.effort : null);
          let activeRemoteModel = rawCurrentModel;
          let modelAppliedEffort = false;
          if (params.model) {
            const concrete = isAgyM ? resolveAgyConcreteModel(params.model, desiredEffort, null, availableModels) : params.model;
            const targetModel = concrete || params.model;
            const targetModelWire = toWireModel(m.id, params.provider?.id, targetModel);
            if (targetModelWire !== rawCurrentModelWire) {
              const setOk = await drv.setModel(remoteSessionId, targetModelWire).then(() => true, () => false);
              if (setOk) {
                activeRemoteModel = targetModel;
                if (isAgyM) {
                  const targetSplit = splitAgyModelEffort(targetModel);
                  configOptions = updateConfigOptionValues(configOptions, {
                    model: targetSplit.baseId || parsedParamModel.baseId,
                    ...(targetSplit.effort ? {thought_level: targetSplit.effort} : {}),
                  });
                  modelAppliedEffort = agyConcreteModelCoversEffort(m.id, targetModel, desiredEffort, isAgyEngine);
                } else {
                  configOptions = updateConfigOptionValues(configOptions, {model: targetModel});
                }
              } else {
                const fallbackVal = isAgyM
                  ? (splitAgyModelEffort(targetModel).baseId || parsedParamModel.baseId)
                  : targetModelWire;
                const cfgRes = await drv.setConfigOption(remoteSessionId, "model", fallbackVal).catch(() => null);
                if (Array.isArray(cfgRes?.configOptions)) {
                  const normalized = normalizeConfigOptionsForAgent(m.id, params.provider?.id || null, cfgRes.configOptions);
                  configOptions = normalized.configOptions;
                  if (Object.keys(normalized.aliases).length) acpConfigAliases = normalized.aliases;
                  activeRemoteModel = toAppModel(m.id, params.provider?.id || null, fallbackVal);
                } else if (cfgRes) {
                  configOptions = updateConfigOptionValues(configOptions, {model: targetModel});
                  activeRemoteModel = targetModel;
                }
              }
            }
            currentModel = isAgyM ? (parsedParamModel?.baseId || params.model) : params.model;
          }
          if (requestedMode && requestedMode !== "bypass" && requestedMode !== currentMode) {
            const wireMode = resolveAcpWireMode(m.id, requestedMode, availableModes, isAgyEngine);
            if (availableModes.some(mode => mode?.id === wireMode)) {
              if (wireMode !== currentMode) await applyAcpMode(drv, remoteSessionId, wireMode, modeViaConfig);
              configOptions = updateConfigOptionValues(configOptions, {mode: wireMode});
              currentMode = wireMode;
            } else if (params.botSession && isUnifiedGatewayEngine(m.id)) {
              throw new Error("Agent 未提供请求的 Bot 模式");
            }
          }
          const syncedEffort = Array.isArray(configOptions)
            ? (thoughtConfigOption(configOptions)?.currentValue || remoteCurrentEffort)
            : remoteCurrentEffort;
          if (desiredEffort && !modelAppliedEffort && desiredEffort !== syncedEffort) {
            const effortConfigId = acpConfigAliases.thought_level || "thought_level";
            const cfgRes = await drv.setConfigOption(remoteSessionId, effortConfigId, desiredEffort).catch(() => null);
            if (Array.isArray(cfgRes?.configOptions)) {
              const normalized = normalizeConfigOptionsForAgent(m.id, params.provider?.id || null, cfgRes.configOptions);
              configOptions = normalized.configOptions;
              if (Object.keys(normalized.aliases).length) acpConfigAliases = normalized.aliases;
            } else if (cfgRes) {
              configOptions = updateConfigOptionValues(configOptions, {thought_level: desiredEffort});
            }
          }
          // 若新建会话时因断网导致 Antigravity 未拉取到模型目录，立即回收该 0 模型进程，避免首条消息触发 unknown model key
          let needPendingModelSync = false;
          if (isAgyM && !params.provider?.id && !drv._modelCatalogLoaded) {
            if (params.model) needPendingModelSync = true;
            stopSessionDriver(key);
          }
          if (params.model && isAgyM && !params.provider?.id) {
            const wantConcrete = resolveAgyConcreteModel(params.model, desiredEffort, null, availableModels) || params.model;
            if (!activeRemoteModel || activeRemoteModel !== wantConcrete) needPendingModelSync = true;
          }
          if (needPendingModelSync) launchOpts._pendingModelSyncFromCreate = true;
        } else if (m.protocol === "pi-rpc") {
          const piBin = await resolveBinary(m);
          if (!piBin) throw new Error("尚未安装 Pi CLI，请先在「Agent 管理」中安装 Pi");
          const drv = await getDriver(m, cwd, params.provider || null, id, params.apiKey || null, launchOpts);
          const created = await drv.newSession();
          remoteSessionId = created?.sessionId || null;
          availableCommands = Array.isArray(created?.commands) ? created.commands : [];
          if (Array.isArray(created?.models?.availableModels)) availableModels = created.models.availableModels;
          if (Array.isArray(created?.configOptions)) configOptions = created.configOptions;
          currentModel = created?.models?.currentModelId || params.model || null;
          defaultModel = currentModel;
          currentMode = requestedMode || "default";
          if (params.model && params.model !== currentModel) {
            const setRes = await drv.setModel(remoteSessionId, params.model).catch(() => null);
            if (setRes?.modelId) currentModel = setRes.modelId;
            else currentModel = params.model;
          }
          if (explicitEffort) {
            const cfgRes = await drv.setConfigOption(remoteSessionId, "thought_level", explicitEffort).catch(() => null);
            if (Array.isArray(cfgRes?.configOptions)) configOptions = cfgRes.configOptions;
          }
        } else if (m.protocol === "plugin-driver") {
          const rawModels = await pluginKernel.listPluginDriverModels(m.driverId || m.id).catch(() => []);
          availableModels = (Array.isArray(rawModels) ? rawModels : []).map(item =>
            typeof item === "string" ? {modelId: item, name: item} : {modelId: String(item.id || item.modelId || ""), name: String(item.label || item.name || item.id || "")},
          ).filter(item => item.modelId);
          currentModel = params.model || availableModels[0]?.modelId || null;
          defaultModel = currentModel;
          currentMode = requestedMode || "default";
        } else if (useAgyStreamJson) {
          currentMode = requestedMode || "default";
          if (params.model) currentModel = params.provider?.id ? params.model : splitAgyModelEffort(params.model).baseId;
        }
        const officialIdentity = isAgyM && !desktop && !params.provider?.id ? getOfficialAccountIdentity("antigravity") : null;
        checkBotDriver(m, params.botBinding, params);
        const record = {
          agentId: m.id,
          ...(params.botSession === true || params.botBinding ? {botSession: true} : {}),
          ...(params.botBinding ? {botBinding: params.botBinding} : {}),
          driverName: m.name || m.id,
          id,
          remoteSessionId,
          title: isAgyM ? null : "新会话",
          preview: "",
          cwd,
          updatedAt: Date.now(),
          providerId: params.provider?.id || null,
          ...(officialIdentity?.activeKey ? {accountKey: officialIdentity.activeKey} : {}),
          ...(officialIdentity?.rtHash ? {accountRtHash: officialIdentity.rtHash} : {}),
          ...(officialIdentity?.credHash ? {accountCredHash: officialIdentity.credHash} : {}),
          allowDelegation: params.allowDelegation === true,
          model: currentModel,
          defaultModel,
          lastContextWindow: providerContextWindow(params.provider, currentModel) || null,
          mode: normalizeAgySessionMode(isAgyM, currentMode, launchOpts.bypassPermissions === true),
          modeViaConfig,
          effort: explicitEffort || (typeof params.effort === "string" ? params.effort : null),
          bypassPermissions: launchOpts.bypassPermissions === true,
          launchOpts,
          ...(params.isSubagent === true ? {isSubagent: true} : {}),
          availableModels,
          availableModes,
          configOptions,
          commands: availableCommands,
          acpConfigAliases,
          ...(launchOpts._pendingModelSyncFromCreate ? {_pendingModelSync: true} : {}),
          messages: [],
        };
        delete record.launchOpts?._pendingModelSyncFromCreate;
        sessions.set(key, record);
        await saveSession(record);
        return {session: record};
      } catch (error) {
        stopSessionDriver(key);
        sessionApiKeys.delete(key);
        sessions.delete(key);
        throw error;
      }
    }

    case "sessions/load": {
      const agentId = validateAgentId(params.agentId);
      const owner = `${agentId}:${params.sessionId}`;
      if (params.transfer) return readHistoryChunk(owner, params.transfer, params.offset);
      const m = resolveManifestOrNull(agentId);
      const record = await loadStoredSession(agentId, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const page = params.turnLimit == null ? null : historyWindow(record.messages, params.cursor, params.turnLimit,
        msg => isVisibleHubUserMessage(msg), msg => msg.id);
      const liveTurn = activeTurns.get(owner);
      const baseMessages = normalizeStoredHubMessages(page ? record.messages.slice(page.start, page.end) : record.messages);
      let messages = baseMessages;
      if (params.cursor == null && liveTurn && Array.isArray(liveTurn.timelineOrder) && liveTurn.timelineOrder.length > 0 && !liveTurn.timelinePersisted) {
        const preview = serializeTurnTimelineEntries(liveTurn, Date.now(), liveTurn.startedAtMs || Date.now(), {settleStatus: false}).entries;
        if (preview.length > 0) {
          const existingIds = new Set(baseMessages.map(m => m?.id).filter(Boolean));
          const extra = preview.filter(item => !item.id || !existingIds.has(item.id));
          if (extra.length > 0) messages = [...baseMessages, ...extra];
        }
      }
      if (params.cursor != null && page) return historyResponse(owner, {session: {messages}, nextCursor: page.nextCursor});
      let brainPlans = [];
      let telemetrySummary = null;
      if (isAgyEngine(agentId) && !record.launchOpts?.remoteEndpointId && (record.remoteSessionId || record.id)) {
        const reconciled = await reconcileSessionTelemetryToLedger({
          agentId,
          sessionId: record.id,
          remoteSessionId: record.remoteSessionId || record.id,
          localRecord: record,
          home: homeForAgent(agentId),
          recordUsageEvent: usageLedger.recordUsageEvent,
        }).catch(() => null);
        if (reconciled?.telemetry) {
          telemetrySummary = {
            contextUsed: reconciled.telemetry.contextUsed || 0,
            contextWindow: reconciled.telemetry.contextWindow || 0,
            totalInputTokens: reconciled.telemetry.totalInputTokens || 0,
            totalOutputTokens: reconciled.telemetry.totalOutputTokens || 0,
            totalTokens: reconciled.telemetry.totalTokens || 0,
            stepCount: reconciled.telemetry.stepCount || 0,
          };
          let dirty = false;
          if (telemetrySummary.contextUsed > 0 && (!record.lastContextUsed || telemetrySummary.contextUsed > record.lastContextUsed)) {
            record.lastContextUsed = telemetrySummary.contextUsed;
            dirty = true;
          }
          if (telemetrySummary.contextWindow > 0 && !record.lastContextWindow) {
            record.lastContextWindow = telemetrySummary.contextWindow;
            dirty = true;
          }
          if (dirty) await saveSession(record).catch(() => {});
        }
      }
      if (!record.lastContextUsed) {
        // Pi/OMP traffic is billed by the local gateway under the native session id.
        const ledgerIds = [...new Set([record.id, ...(!isAgyEngine(agentId) && record.remoteSessionId ? [record.remoteSessionId] : [])])];
        let sessRow = null;
        for (const ledgerId of ledgerIds) {
          const ledgerSum = await usageLedger.queryUsageSummary({period: "all", view: "sessions", sessionId: ledgerId}).catch(() => null);
          sessRow = Array.isArray(ledgerSum?.bySession) ? ledgerSum.bySession.find(s => s?.id === ledgerId) : null;
          if (sessRow?.maxContextUsed > 0) break;
        }
        if (sessRow && sessRow.maxContextUsed > 0) {
          record.lastContextUsed = sessRow.maxContextUsed;
          if (!record.lastContextWindow) {
            record.lastContextWindow = sessRow.contextWindow > 0 ? sessRow.contextWindow : inferModelContextWindow(record.model, Boolean(record.providerId));
          }
          telemetrySummary = telemetrySummary || {
            contextUsed: record.lastContextUsed,
            contextWindow: record.lastContextWindow || 0,
            totalInputTokens: sessRow.inputTokens || 0,
            totalOutputTokens: sessRow.outputTokens || 0,
            totalTokens: sessRow.totalTokens || 0,
            stepCount: sessRow.requests || 0,
          };
        }
      }
      if (isAgyEngine(agentId) && !record.launchOpts?.remoteEndpointId && record.remoteSessionId) {
        const existingPaths = new Set(
          (record.messages || []).filter(msg => msg.role === "plan" && msg.filePath).map(msg => msg.filePath),
        );
        const found = await collectSessionBrainPlans(record.remoteSessionId, null, agentId).catch(() => []);
        brainPlans = found.filter(p => !existingPaths.has(p.path));
      }
      const loadedBypass = effectiveSessionBypass(record);
      const lastUserMsg = [...(record.messages || [])].reverse().find(msg => isVisibleHubUserMessage(msg));
      const matchedRecordPlan = !liveTurn && Array.isArray(record.plan) && record.plan.length > 0 && record.planUserMsgId && lastUserMsg?.id === record.planUserMsgId;
      const loadedPlan = liveTurn ? (liveTurn.hasPlanUpdate ? (liveTurn.planSteps || []) : []) : (matchedRecordPlan ? record.plan : []);
      const loadedPlanExpl = liveTurn ? (liveTurn.hasPlanUpdate ? (liveTurn.planExplanation || null) : null) : (matchedRecordPlan ? (record.planExplanation || null) : null);
      const result = {
        session: {
          ...record,
          plan: loadedPlan,
          planExplanation: loadedPlanExpl,
          mode: normalizeAgySessionMode(isAgyEngine(agentId), record.mode, loadedBypass),
          bypassPermissions: loadedBypass,
          title: sessionTitle(record),
          messages,
          driverName: record.driverName || m?.name || null,
          driverAvailable: Boolean(m),
          running: Boolean(liveTurn),
          activeTurnId: liveTurn?.turnId,
          activeUserMessageId: liveTurn?.latestUserMsgId || liveTurn?.userMsgId || null,
          brainPlans,
          ...(telemetrySummary ? {telemetry: telemetrySummary} : {}),
        },
      };
      if (record.firstPromptPreview) refreshNativeTitle(record, m);
      return historyResponse(owner, page ? {...result, nextCursor: page.nextCursor} : result);
    }

    case "sessions/prompt": {
      const m = requireManifest(params.agentId, "继续对话");
      const record = await loadStoredSession(m.id, params.sessionId);
      if (!record) throw new Error("会话不存在");
      await desktopForLaunch(m.id, record.launchOpts, params.provider, params.apiKey);
      checkBotDriver(m, record.botBinding, params);
      checkBotPermissions(m, record, params.expectedBotPermissions);
      if (record.botSession && m.protocol === "plugin-driver" && !record.botBinding) throw new Error("请重新选择 Bot 驱动");
      if ((params.provider?.id || null) !== (record.providerId || null)) {
        throw new Error("会话的服务商已变更，请重新打开会话");
      }
      if (typeof params.text !== "string") throw new Error("消息内容无效");
      const text = params.text;
      const images = Array.isArray(params.images) ? params.images : [];
      if (!text.trim() && !images.length) throw new Error("消息不能为空");
      if (images.length && m.protocol !== "acp" && m.protocol !== "pi-rpc") throw new Error("此 CLI 驱动不支持图片输入");
      const sessKey = `${m.id}:${record.id}`;
      if (typeof params.apiKey === "string" && params.apiKey.trim()) sessionApiKeys.set(sessKey, params.apiKey.trim());
      let drv = null;
      const isAgyPrompt = isAgyEngine(m);
      const promptBypass = effectiveSessionBypass(record);
      const basePromptLaunch = {...(record.launchOpts || {}), bypassPermissions: promptBypass};
      const promptLaunchOpts = images.length && isAgyPrompt && !params.provider?.id
        ? {...basePromptLaunch, transport: "acp"} : basePromptLaunch;
      let isAgyStreamJson = isAgyPrompt && (promptLaunchOpts?.transport === "stream-json" || Boolean(params.provider?.id));
      const now = Date.now();
      const userMsgId = (typeof params.clientMessageId === "string" && params.clientMessageId.trim())
        ? params.clientMessageId.trim().slice(0, 128)
        : `user-${now}`;
      const savedImages = await persistSessionImages(sessionsDirForAgent(m.id), images);
      if (preparingPrompts.get(sessKey)?.cancelled) throw new Error("已取消发送");
      record.messages.push({id: userMsgId, role: "user", text, imageCount: savedImages.length, images: savedImages, ts: now, meta: stampTurnOrigin(params, record)});
      // 首条用户消息仅作为定名前的临时预览；已定名或进入后续轮次后立即锁稳，绝不再被覆盖。
      const promptPreview = extractPromptTitlePreview(text, isAgyPrompt ? 80 : 60);
      const userTurnCount = record.messages.filter(msg => msg?.role === "user").length;
      const firstPreview = isAgyPrompt && !record.firstPromptPreview && !hasSettledSessionTitle(record);
      if (firstPreview) {
        record.firstPromptPreview = promptPreview || "[图片]";
      } else if (!isAgyPrompt && record.title === "新会话" && !hasSettledSessionTitle(record) && promptPreview) {
        record.title = promptPreview;
        record.firstPromptPreview = record.firstPromptPreview || promptPreview;
        record.titleSource = "preview";
      } else if (!isAgyPrompt && userTurnCount >= 2 && record.titleSource === "preview") {
        record.titleSource = "auto";
      }
      record.preview = text.trim().slice(0, 120);
      record.updatedAt = now;
      await saveSession(record);
      if (firstPreview) notify("agent/event", {agentId: m.id, sessionId: record.id, kind: "session-title", title: sessionTitle(record)});
      const key = `${m.id}:${record.id}`;
      const brainBaseline = isAgyPrompt && record.remoteSessionId
        ? await snapshotBrainArtifacts(record.remoteSessionId, m.id).catch(() => new Map())
        : null;
      const isAsync = params.async === true;
      const turnId = `turn-${randomUUID()}`;
      const turn = {
        turnId,
        userMsgId,
        latestUserMsgId: userMsgId,
        startedAtMs: now,
        text: "",
        hasStreamedAgent: false,
        supersededBySteer: false,
        timelinePersisted: false,
        thoughts: [],
        currentThought: null,
        currentMessage: null,
        softError: null,
        nextThoughtSeq: 0,
        nextAgentSeq: 0,
        committedTextLength: 0,
        committedThoughtCount: 0,
        committedTimelineLength: 0,
        committedThoughtSeq: 0,
        committedAgentSeq: 0,
        timelineOrder: [],
        toolMap: new Map(),
        metaToolIds: new Set(),
        planMap: new Map(),
        planSteps: [],
        planExplanation: null,
        hasPlanUpdate: false,
        focusText: null,
        brainBaseline,
        _scanningBrain: false,
        usageStart: record.lastContextUsed ?? null,
        initialContextUsed: Math.max(0, Number(record.lastContextUsed || 0)),
        usageEnd: null,
        contextWindow: record.lastContextWindow || providerContextWindow(params.provider, record.model) || null,
        firstTokenAt: 0,
        lastTokenAt: 0,
        activeTools: new Set(),
        toolActiveSince: 0,
        toolElapsedMs: 0,
        llmSteps: [],
        stepStartedAt: now,
        stepFirstTokenAt: 0,
        stepLastTokenAt: 0,
        stepToolElapsedMs: 0,
        stepOutChars: 0,
        stepThoughtChars: 0,
        awaitingNextStepStart: false,
        cancelled: false,
        finished: false,
        abortRetry: null,
        serverAccepted: false,
        liveDbRecorded: false,
        liveProvisionalPrefix: "",
        liveUsageQueue: Promise.resolve(),
      };
      if (!params.provider?.id) {
        const provisionalPrefix = `live:${m.id}:${record.id}:${turnId}:`;
        if (isAgyPrompt && !record.launchOpts?.remoteEndpointId) {
          turn.syncAgyDbUsageLive = () => {
            if (!record.remoteSessionId || deletedSessions.has(key)) return Promise.resolve();
            turn.liveUsageQueue = turn.liveUsageQueue.then(async () => {
              if (!record.remoteSessionId || deletedSessions.has(key)) return;
              const rec = await reconcileSessionTelemetryToLedger({
                agentId: m.id,
                sessionId: record.id,
                remoteSessionId: record.remoteSessionId,
                localRecord: record,
                home: homeForAgent(m.id),
                replacesPrefix: turn.liveProvisionalPrefix || "",
                recordUsageEvent: usageLedger.recordUsageEvent,
              }).catch(() => null);
              if (rec?.telemetry?.contextUsed > 0) {
                record.lastContextUsed = Math.max(record.lastContextUsed || 0, rec.telemetry.contextUsed);
              }
              if (rec?.telemetry?.contextWindow > 0 && !record.lastContextWindow) {
                record.lastContextWindow = rec.telemetry.contextWindow;
              }
              if (rec && rec.newlyRecorded > 0) {
                turn.liveDbRecorded = true;
                turn.liveDbNewlyRecorded = (turn.liveDbNewlyRecorded || 0) + rec.newlyRecorded;
                turn.liveProvisionalPrefix = "";
              }
            }).catch(() => {});
            return turn.liveUsageQueue;
          };
        }
        turn.recordStepLive = (stepObj, stepIdx) => {
          turn.liveUsageQueue = turn.liveUsageQueue.then(async () => {
            if (deletedSessions.has(key)) return;
            if (isAgyPrompt && record.remoteSessionId && !record.launchOpts?.remoteEndpointId) {
              const tryDb = async () => reconcileSessionTelemetryToLedger({
                agentId: m.id,
                sessionId: record.id,
                remoteSessionId: record.remoteSessionId,
                localRecord: record,
                home: homeForAgent(m.id),
                replacesPrefix: turn.liveProvisionalPrefix || "",
                recordUsageEvent: usageLedger.recordUsageEvent,
              }).catch(() => null);
              let rec = await tryDb();
              if (!rec || rec.newlyRecorded === 0) {
                await new Promise(r => setTimeout(r, 150));
                rec = await tryDb();
              }
              if (rec?.telemetry?.contextUsed > 0) record.lastContextUsed = Math.max(record.lastContextUsed || 0, rec.telemetry.contextUsed);
              if (rec?.telemetry?.contextWindow > 0 && !record.lastContextWindow) record.lastContextWindow = rec.telemetry.contextWindow;
              if (rec && rec.newlyRecorded > 0) {
                turn.liveDbRecorded = true;
                turn.liveDbNewlyRecorded = (turn.liveDbNewlyRecorded || 0) + rec.newlyRecorded;
                turn.liveProvisionalPrefix = "";
                return;
              }
            }
            // SQLite 尚未落盘、远程桌面或外部 ACP Agent：优先写入协议精确增量，否则写入单步估算行（回合结束时无重复替换）
            const ex = stepObj.exactStepUsage || null;
            const estOut = ex ? ex.out : Math.max(0, Math.round((stepObj.outChars || 0) / 3.2));
            const estThought = ex ? ex.reasoning : Math.max(0, Math.round((stepObj.thoughtChars || 0) / 3.2));
            const estIn = ex ? ex.in : Math.max(0, (stepObj.used || 0) - estOut);
            if (estIn <= 0 && estOut <= 0) return;
            turn.liveProvisionalPrefix = provisionalPrefix;
            await usageLedger.recordUsageEvent({
              t: stepObj.endedAt || Date.now(), agent: m.id,
              providerId: `official_${m.id}`, providerName: isAgyPrompt ? "Google 官方" : `${m.name} 官方`,
              model: record.model || m.id,
              in: estIn, out: estOut, cacheRead: ex ? ex.cacheRead : 0, cacheWrite: ex ? ex.cacheWrite : 0, reasoning: estThought,
              inNormalized: true, ms: Math.max(1, stepObj.apiMs || 1), ttftMs: stepObj.ttftMs || 0, genMs: stepObj.genMs || 0,
              streamed: Boolean(stepObj.streamed), exact: Boolean(ex),
              contextUsed: stepObj.used || (estIn + estOut), contextWindow: stepObj.contextWindow || turn.contextWindow || 0,
              status: 200, billingKind: "plan", sessionId: record.id, source: "direct",
              dedupeKey: `${provisionalPrefix}step:${stepIdx}`,
            });
          }).catch(() => {});
          return turn.liveUsageQueue;
        };
      }
      if (isAgyPrompt) {
        turn.scanBrainArtifacts = async () => {
          if (turn._scanningBrain || !record.remoteSessionId) return;
          turn._scanningBrain = true;
          try {
            if (!turn.brainBaseline) turn.brainBaseline = new Map();
            const fresh = await collectSessionBrainPlans(record.remoteSessionId, turn.brainBaseline, m.id);
            for (const plan of fresh) {
              const checklist = plan.artifactType === "task" ? parsePlanChecklist(plan.markdown) : null;
              if (checklist !== null) {
                turn.hasPlanUpdate = true;
                turn.planSteps = checklist;
                turn.planExplanation = null;
              }
              upsertTurnPlan(turn, {
                id: plan.id,
                title: plan.title,
                text: plan.markdown,
                filePath: plan.path,
                status: plan.requestFeedback ? "running" : "completed",
                requestFeedback: plan.requestFeedback,
                summary: plan.summary,
                artifactType: plan.artifactType,
              });
              notify("agent/event", {
                agentId: m.id,
                sessionId: record.id,
                turnId: turn.turnId,
                kind: "acp-update",
                update: {
                  sessionUpdate: "plan",
                  id: plan.id,
                  path: plan.path,
                  title: plan.title,
                  markdown: plan.markdown,
                  ...(checklist !== null ? {entries: checklist, explanation: turn.planExplanation} : {}),
                  requestFeedback: plan.requestFeedback,
                  summary: plan.summary,
                  artifactType: plan.artifactType,
                },
              });
            }
          } catch {}
          finally { turn._scanningBrain = false; }
        };
      }
      if (deletedSessions.has(key)) throw new Error("会话已删除");
      if (preparingPrompts.get(key)?.cancelled) turn.cancelled = true;
      activeTurns.set(key, turn);
      releaseReservation?.();
      notify("sessions/started", {agentId: m.id, sessionId: record.id, turnId, messageId: userMsgId});
      if (!record.botSession) pluginKernel.emitObserve("session.started", {agentId: m.id, sessionId: record.id, cwd: record.cwd});
      async function executeTurnBody() {
        let replyText = "";
        let stopReason = "end_turn";
        let replySaved = false;
        let exactUsage = null;
        let driverContextUsage = null;
        let bridgedDuringTurn = false;
        let terminalEvent;
        const turnStartMs = Date.now();
        try {
          if (turn.cancelled) {
            stopReason = "cancelled";
          } else {
            let promptTextForDriver = text;
            const consumedContextBridge = Boolean(record.pendingContextBridge);
            bridgedDuringTurn = consumedContextBridge;
            if (consumedContextBridge) {
              promptTextForDriver = buildContextBridgedPrompt(record, text, userMsgId);
              record.pendingContextBridge = false;
            }
            const linkedSessions = extractSessionLinks(text);
            if (linkedSessions.length) {
              const linkHint = linkedSessions.map(l => `\`galiais session read "${l.shortLink || l.sessionLink}"\``).join("、");
              promptTextForDriver = `${promptTextForDriver}\n\n用户引用了其他会话。可运行 ${linkHint} 读取上下文。支持 --tail N / --offset N --limit N / --query 关键词 / --include-tools。`;
            }
            const memInj = await prepareSessionPromptInjection({homeDir: HOME, slotKey: key, liveUnitId: record.remoteSessionId || record.id, text: promptTextForDriver, query: text, cwd: record.cwd, isBotSession: Boolean(record.botSession), isSubagent: Boolean(record.isSubagent || params.isSubagent || params.synthetic), consumedContextBridge, skipStandingRules: ["claude", "codex", "antigravity", "gemini"].includes(m.id), deferCommit: true});
            promptTextForDriver = memInj.text;
            const beforeHook = record.botSession ? {text: promptTextForDriver, notices: []} : await pluginKernel.runBeforePromptHooks({agentId: m.id, sessionId: record.id, cwd: record.cwd, text: promptTextForDriver});
            if (turn.cancelled) {
              stopReason = "cancelled";
            } else {
              memInj.commit();
              promptTextForDriver = beforeHook.text;
              for (const notice of beforeHook.notices) {
                notify("agent/event", {agentId: m.id, sessionId: record.id, turnId: turn.turnId, kind: "notice", text: `[插件:${notice.pluginId}] ${notice.message}`, error: false});
              }
              if (m.protocol === "plugin-driver") {
                const driverId = m.driverId || m.id;
                const driverAbort = new AbortController();
                pluginDriverAborts.set(key, driverAbort);
                let res;
                try {
                  const priorMessages = (record.messages || []).slice(0, -1)
                    .filter(msg => (msg?.role === "user" || msg?.role === "assistant") && typeof (msg.text ?? msg.content) === "string")
                    .slice(-16)
                    .map(msg => ({role: msg.role, content: String(msg.text ?? msg.content)}));
                  res = await pluginKernel.invokePluginDriver({
                    driverId,
                    botBinding: record.botBinding,
                    sessionId: record.id,
                    prompt: promptTextForDriver,
                    cwd: record.cwd,
                    model: record.model,
                    history: priorMessages,
                    signal: driverAbort.signal,
                    onEvent: ev => {
                      if (driverAbort.signal.aborted) return;
                      if (ev?.kind === "chunk" && ev.text) {
                        if (turn.currentThought && !turn.currentThought.completedAtMs) {
                          turn.currentThought.completedAtMs = Date.now();
                          turn.currentThought = null;
                        }
                        if (!turn.hasStreamedAgent) {
                          turn.timelineOrder.push({type: "agent", text: ""});
                        }
                        const lastEntry = turn.timelineOrder[turn.timelineOrder.length - 1];
                        if (lastEntry?.type === "agent") lastEntry.text += ev.text;
                        else turn.timelineOrder.push({type: "agent", text: ev.text});
                        turn.text += ev.text;
                        turn.hasStreamedAgent = true;
                        if (!turn.firstTokenAt) turn.firstTokenAt = Date.now();
                        turn.lastTokenAt = Date.now();
                        notify("agent/event", {agentId: m.id, sessionId: record.id, turnId: turn.turnId, kind: "acp-update", update: {sessionUpdate: "agent_message_chunk", content: {type: "text", text: ev.text}}});
                      } else if (ev?.kind === "thought" && ev.text) {
                        if (!turn.currentThought) {
                          const seq = turn.nextThoughtSeq || 0;
                          turn.nextThoughtSeq = seq + 1;
                          turn.currentThought = {id: `thought-${turn.turnId || Date.now()}-${seq}`, text: "", startedAtMs: Date.now(), completedAtMs: 0};
                          turn.thoughts.push(turn.currentThought);
                          turn.timelineOrder.push({type: "thought", ref: turn.currentThought});
                        }
                        turn.currentThought.text += ev.text;
                        notify("agent/event", {agentId: m.id, sessionId: record.id, turnId: turn.turnId, kind: "acp-update", update: {sessionUpdate: "agent_thought_chunk", itemId: turn.currentThought.id, content: {type: "text", text: ev.text}}});
                      } else if (ev?.kind === "tool" && ev.tool) {
                        if (turn.currentThought && !turn.currentThought.completedAtMs) {
                          turn.currentThought.completedAtMs = Date.now();
                          turn.currentThought = null;
                        }
                        const tid = String(ev.tool.toolCallId || ev.tool.id || `tool-${Date.now()}`);
                        const existed = turn.toolMap.get(tid);
                        const rec = existed || {
                          id: tid,
                          name: String(ev.tool.title || ev.tool.name || "插件工具"),
                          kind: String(ev.tool.kind || "other"),
                          command: ev.tool.command ? String(ev.tool.command) : undefined,
                          cwd: record.cwd,
                          input: typeof ev.tool.rawInput === "string" ? ev.tool.rawInput : JSON.stringify(ev.tool.rawInput ?? ""),
                          result: typeof ev.tool.rawOutput === "string" ? ev.tool.rawOutput : "",
                          status: String(ev.tool.status || "completed"),
                          ts: Date.now(),
                        };
                        if (existed) {
                          if (ev.tool.rawOutput !== undefined) existed.result = typeof ev.tool.rawOutput === "string" ? ev.tool.rawOutput : JSON.stringify(ev.tool.rawOutput);
                          if (ev.tool.status) existed.status = String(ev.tool.status);
                        } else {
                          turn.toolMap.set(tid, rec);
                          turn.timelineOrder.push({type: "tool", ref: rec});
                        }
                        notify("agent/event", {agentId: m.id, sessionId: record.id, turnId: turn.turnId, kind: "acp-update", update: {sessionUpdate: existed ? "tool_call_update" : "tool_call", ...ev.tool, toolCallId: tid}});
                      } else if (ev?.kind === "plan" && ev.plan) {
                        if (typeof ev.plan.markdown === "string" || typeof ev.plan.text === "string") {
                          upsertTurnPlan(turn, {
                            id: String(ev.plan.id || `plan-${Date.now()}`),
                            title: String(ev.plan.title || "执行计划"),
                            text: String(ev.plan.markdown || ev.plan.text || ""),
                            status: String(ev.plan.status || "completed"),
                            requestFeedback: Boolean(ev.plan.requestFeedback),
                          });
                        }
                        notify("agent/event", {agentId: m.id, sessionId: record.id, turnId: turn.turnId, kind: "acp-update", update: {sessionUpdate: "plan", ...ev.plan}});
                      }
                    },
                  });
                } finally {
                  if (pluginDriverAborts.get(key) === driverAbort) pluginDriverAborts.delete(key);
                }
                replyText = res.text || turn.text || "";
                stopReason = res.stopReason || "end_turn";
                exactUsage = res.usage || null;
                if (stopReason !== "cancelled") {
                  const pluginSoftErr = extractTurnSoftError(turn, replyText);
                  if (pluginSoftErr) {
                    const err = new Error(pluginSoftErr.message);
                    err.retryable = false;
                    err.isSoftError = true;
                    if (pluginSoftErr.httpStatus) err.httpStatus = pluginSoftErr.httpStatus;
                    throw err;
                  }
                }
              } else if (isAgyStreamJson || m.protocol === "acp") {
                const maxRetries = DEFAULT_NETWORK_MAX_RETRIES;
                const retryLoopStartMs = Date.now();
                const retryWaitState = {consecutiveImmediateProbeOk: 0};
                let activePromptText = promptTextForDriver;
                let includeImages = true;
                let lastAttemptRemoteId = record.remoteSessionId;
                let lastAttemptHadAccepted = false;
                let lastAttemptWasStreamEof = false;
                for (let attempt = 0; attempt <= maxRetries; attempt++) {
                  let internalCircuitError = null;
                  let rejectInternalCircuit = null;
                  const circuitPromise = new Promise((_, reject) => { rejectInternalCircuit = reject; });
                  circuitPromise.catch(() => {});
                  let logMonitor = {stop() {}};
                  try {
                    if (!drv || drv.closed) {
                      drv = await getDriver(m, record.cwd, params.provider || null, record.id, params.apiKey || null, promptLaunchOpts || null);
                      isAgyStreamJson = drv instanceof AgyStreamJsonDriver;
                    }
                    if (m.protocol === "acp" && !isAgyStreamJson && drv) {
                      const prevRemoteId = record.remoteSessionId;
                      await attachAcpSession(drv, record, {requireModelCatalog: isAgyPrompt && !params.provider?.id});
                      // Reused drivers can switch mode between turns without a new session/load.
                      checkBotPermissions(m, record, params.expectedBotPermissions);
                      if (record.botSession && isUnifiedGatewayEngine(m) && record.mode === "plan") {
                        await applyAcpMode(drv, record.remoteSessionId, record.mode, record.modeViaConfig);
                      }
                      if (isAgyPrompt && record.remoteSessionId && (!turn.brainBaseline || record.remoteSessionId !== prevRemoteId)) {
                        turn.brainBaseline = await snapshotBrainArtifacts(record.remoteSessionId, m.id).catch(() => new Map());
                      }
                      if (record.remoteSessionId && record.remoteSessionId !== prevRemoteId) {
                        await saveSession(record).catch(() => {});
                      }
                    }
                    if (attempt > 0) {
                      notify("agent/event", {
                        agentId: m.id,
                        sessionId: record.id,
                        turnId: turn.turnId,
                        kind: "acp-update",
                        update: {sessionUpdate: "focus_update", focus: `连接已重建，正在继续生成 · 第 ${attempt}/${maxRetries} 次重试`},
                      });
                      if (record.remoteSessionId && record.remoteSessionId === lastAttemptRemoteId && lastAttemptHadAccepted) {
                        activePromptText = lastAttemptWasStreamEof
                          ? "上一轮请求在流式传输或生成大工具调用时连接中断（unexpected EOF）。请直接从中断处继续完成上一条用户请求，严禁重复已完成的推理、步骤或已输出的回复内容；若接下来需要修改或创建较大文件，请拆分为小范围局部 edit_file 或分段写入，避免单次输出过大再次断流。"
                          : "上一轮请求因网络波动中断，请直接从中断处继续完成上一条用户请求，严禁重复已完成的推理、步骤或已输出的回复内容。";
                        includeImages = false;
                      } else if (record.pendingContextBridge) {
                        bridgedDuringTurn = true;
                        activePromptText = buildContextBridgedPrompt(record, text, userMsgId);
                        record.pendingContextBridge = false;
                        includeImages = true;
                      } else {
                        activePromptText = promptTextForDriver;
                        includeImages = true;
                      }
                    } else if (record.pendingContextBridge) {
                      bridgedDuringTurn = true;
                      activePromptText = buildContextBridgedPrompt(record, text, userMsgId);
                      record.pendingContextBridge = false;
                      includeImages = true;
                    }
                    lastAttemptRemoteId = record.remoteSessionId;
                    if (turn.cancelled) { stopReason = "cancelled"; break; }
                    turn.serverAccepted = false;
                    turn.softError = null;
                    const isCurrentAttempt = drv.isCurrentTurn;
                    logMonitor = (!isAgyStreamJson && isAgyPrompt && drv?._agyLogFile)
                      ? startAgyLogMonitor(drv._agyLogFile, info => {
                        if (!isCurrentAttempt()) return;
                        const reasonLabel = formatAcpNetworkReason(info.reason);
                        const focusMsg = `${reasonLabel}，Antigravity 正在重试 · 第 ${info.attempt} 次`;
                        // 对齐 Antigravity 本体（machine_generate.go / cascade_manager.go）单步重试语义：
                        // 当前步因流中断（unexpected EOF 等）触发内部重试时，回滚该未提交步骤产生的全部思考与半截回复，杜绝多次重试叠加成重复推理和重复回复。
                        rollbackUncommittedTurnStep(turn);
                        notify("agent/event", {
                          agentId: m.id,
                          sessionId: record.id,
                          kind: "thought-reset",
                          discardPartial: true,
                          discardUncommittedStep: true,
                          attempt: info.attempt,
                          focus: focusMsg,
                        });
                        const isStreamEof = info.isStreamEof || isHttp2OrStreamEofError(info.reason);
                        const isHttp2Eof = !drv?._forceHttp1 && isStreamEof;
                        // 锁屏/后台网络受限（EPERM/ECONNABORTED）2 次即快速熔断进入网络恢复等待；
                        // 流式 EOF 连续 2 次（或内部重试达 3 次仍无法完成当前步）时立即熔断重建干净连接并附带防大输出断流提示。
                        if (!internalCircuitError && (
                          (info.isSocketPermissionError && info.attempt >= 2) ||
                          (isStreamEof && info.attempt >= 2) ||
                          info.attempt >= 3
                        )) {
                          internalCircuitError = new Error(info.reason || "网络连续重试失败");
                          internalCircuitError.code = "ACP_INTERNAL_RETRY_LOOP";
                          internalCircuitError.retryable = true;
                          internalCircuitError.needsNetworkWait = Boolean(info.isSocketPermissionError);
                          internalCircuitError.needsHttp1Fallback = Boolean(isHttp2Eof || isStreamEof);
                          drv?.cancel?.(record.remoteSessionId).catch(() => {});
                          rejectInternalCircuit?.(internalCircuitError);
                        } else {
                          drv?.touchPromptWatchers?.(record.remoteSessionId);
                        }
                      }, () => {
                        if (isCurrentAttempt()) drv?.touchPromptWatchers?.(record.remoteSessionId);
                      })
                      : {stop() {}};
                    if (isAgyStreamJson) {
                      const args = {cwd: record.cwd, model: record.model, effort: record.effort, mode: record.mode,
                        remoteSessionId: record.remoteSessionId, availableModels: record.availableModels,
                        allowDelegation: record.allowDelegation === true,
                        additionalDirectories: Array.isArray(record.additionalDirectories) ? record.additionalDirectories : []};
                      const sessionImages = includeImages ? savedImages : [];
                      let res;
                      try {
                        res = await drv.prompt(record.id, promptWithSessionImages(activePromptText, sessionImages), args);
                      } catch (error) {
                        if (error.code !== "AGY_CONVERSATION_NOT_FOUND" || turn.cancelled || turn.serverAccepted) throw error;
                        // 原生会话已不可恢复（例如切换了服务商）：改用带上下文的新会话重试本轮。
                        const bridged = buildContextBridgedPrompt(record, activePromptText, userMsgId);
                        res = await drv.prompt(record.id, promptWithSessionImages(bridged, sessionImages), {...args, remoteSessionId: null});
                      }
                      replyText = res.text || turn.text || "";
                      stopReason = res.stopReason || "end_turn";
                      if (res.remoteSessionId) setRecordRemoteSessionId(record, res.remoteSessionId);
                      exactUsage = res.usage || null;
                      driverContextUsage = res.contextUsage || null;
                    } else {
                      const blocks = [];
                      if (activePromptText) blocks.push({type: "text", text: activePromptText});
                      if (activePromptText && drv.agentCapabilities?.promptCapabilities?.embeddedContext === true) {
                        const embedded = await buildAcpEmbeddedContextBlocks(activePromptText, record.cwd, {allowedRoot: HOME}).catch(() => []);
                        if (embedded.length) blocks.push(...embedded);
                      }
                      if (includeImages) {
                        for (const img of images) {
                          if (img?.base64) blocks.push({type: "image", mimeType: img.mimeType || "image/jpeg", data: img.base64});
                        }
                      }
                      const res = await Promise.race([
                        drv.prompt(record.remoteSessionId, blocks, {stallTimeoutMs: computeStallTimeoutMs(record.effort)}),
                        circuitPromise,
                      ]);
                      stopReason = res?.stopReason || "end_turn";
                      replyText = turn.text;
                      exactUsage = res?.usage || null;
                    }
                    logMonitor.stop();
                    if (turn.cancelled || stopReason === "cancelled") {
                      stopReason = "cancelled";
                      break;
                    }
                    const softErr = extractTurnSoftError(turn, replyText);
                    if (softErr && typeof softErr.trimmedReplyText === "string") {
                      replyText = softErr.trimmedReplyText;
                    }
                    const silentEmpty = !softErr && stopReason === "end_turn" && !replyText.trim() && turn.toolMap.size === 0 && turn.planMap.size === 0 && !(turn.planSteps?.length > 0);
                    if (softErr) {
                      const err = new Error(softErr.message);
                      err.retryable = Boolean(softErr.retryable);
                      err.isSoftNetwork = Boolean(softErr.retryable);
                      err.isSoftError = true;
                      if (softErr.httpStatus) err.httpStatus = softErr.httpStatus;
                      if (isAgyModelCatalogError(err.message)) {
                        err.code = "ACP_MODEL_CATALOG_UNAVAILABLE";
                        err.needsNetworkWait = true;
                        err.retryable = true;
                        err.isSoftNetwork = true;
                      }
                      throw err;
                    }
                    if (silentEmpty) {
                      const err = new Error("服务端未返回任何内容，连接可能已中断");
                      err.retryable = true;
                      err.isSoftNetwork = true;
                      throw err;
                    }
                    break;
                  } catch (attemptErr) {
                    logMonitor.stop();
                    if (turn.cancelled || stopReason === "cancelled") {
                      stopReason = "cancelled";
                      replyText = isSoftAgentErrorReply(turn.text) ? "" : turn.text;
                      break;
                    }
                    if (attemptErr?.remoteSessionId && !record.remoteSessionId) {
                      setRecordRemoteSessionId(record, String(attemptErr.remoteSessionId));
                    }
                    const streamStarted = isAgyStreamJson && (turn.serverAccepted || attemptErr.promptStarted) && (!record.remoteSessionId || (turn.text.trim().length > 0 && !isSoftAgentErrorReply(turn.text)));
                    const canRetry = attempt < maxRetries && !streamStarted && isRetryableAcpError(attemptErr);
                    if (!canRetry) {
                      if (attemptErr?.isSoftNetwork || attemptErr?.code === "ACP_INTERNAL_RETRY_LOOP" || attemptErr?.code === "ACP_MODEL_CATALOG_UNAVAILABLE" || isAgyModelCatalogError(attemptErr?.message)) {
                        const reasonLabel = attemptErr?.reasonLabel || formatAcpNetworkReason(attemptErr.message);
                        const detailSuffix = attemptErr?.detail ? `（${attemptErr.detail}）` : "";
                        if (attempt > 0) {
                          const elapsedLabel = formatWaitDurationZh(Date.now() - retryLoopStartMs);
                          throw new Error(`${reasonLabel}，已自动重试 ${attempt} 次（历时 ${elapsedLabel}）仍失败${detailSuffix}，请检查网络或代理后重试`);
                        }
                        throw new Error(`${reasonLabel}${detailSuffix}`);
                      }
                      throw attemptErr;
                    }
                    // 若官方 Antigravity 遭遇 HTTP/2 / unexpected EOF 流中断，切至 HTTP/1.1 兼容模式（GODEBUG=http2client=0）避开 VPN/NAT 长连接断流
                    const switchToHttp1 = isAgyPrompt && !params.provider?.id && !drv?._forceHttp1 && !sessionForceHttp1.get(key) && isHttp2OrStreamEofError(attemptErr);
                    if (switchToHttp1) {
                      sessionForceHttp1.set(key, true);
                      if (sessionForceHttp1.size > 128) sessionForceHttp1.delete(sessionForceHttp1.keys().next().value);
                    }
                    // 记录自动重试前失败的那次直连请求，避免用量中心漏掉重试消耗
                    if (!params.provider?.id) {
                      const retryFailMs = Math.max(1, Date.now() - (turn.stepStartedAt || turnStartMs));
                      void usageLedger.recordUsageEvent({
                        agent: m.id,
                        providerId: `official_${m.id}`,
                        providerName: isAgyPrompt ? "Google 官方" : `${m.name} 官方`,
                        model: record.model || m.id,
                        ms: retryFailMs,
                        status: 502,
                        err: `自动重试前失败：${attemptErr.message || "网络异常"}`.slice(0, 300),
                        billingKind: "plan",
                        sessionId: record.id,
                        source: "direct",
                      });
                    }
                    turn.stepStartedAt = Date.now();
                    turn.stepFirstTokenAt = 0;
                    turn.stepLastTokenAt = 0;
                    turn.stepToolElapsedMs = 0;
                    turn.stepOutChars = 0;
                    turn.stepThoughtChars = 0;
                    turn.awaitingNextStepStart = false;
                    lastAttemptHadAccepted = Boolean(
                      (turn.serverAccepted || turn.toolMap.size > 0 || (turn.committedTextLength || 0) > 0) &&
                      !isSoftAgentErrorReply(turn.text),
                    );
                    lastAttemptWasStreamEof = isHttp2OrStreamEofError(attemptErr);
                    rollbackUncommittedTurnStep(turn);
                    const needsNetworkWait = isAgyPrompt && !params.provider?.id && isSocketPermissionOrNetworkBlocked(attemptErr);
                    const delayMs = switchToHttp1 ? 1200 : computeRetryDelayMs(attempt);
                    const reasonLabel = attemptErr?.reasonLabel || formatAcpNetworkReason(attemptErr.message);
                    const delaySec = Math.max(1, Math.round(delayMs / 1000));
                    const retryFocus = needsNetworkWait
                      ? `${reasonLabel}，正在检测连接并准备重试 · 第 ${attempt + 1}/${maxRetries} 次`
                      : switchToHttp1
                        ? `${reasonLabel}，切换至 HTTP/1.1 重建连接 · 第 ${attempt + 1}/${maxRetries} 次`
                        : `${reasonLabel}，${delaySec} 秒后重建连接 · 第 ${attempt + 1}/${maxRetries} 次`;
                    notify("agent/event", {
                      agentId: m.id,
                      sessionId: record.id,
                      turnId: turn.turnId,
                      kind: "turn-retry",
                      attempt: attempt + 1,
                      maxAttempts: maxRetries,
                      delayMs,
                      reason: reasonLabel,
                      focus: retryFocus,
                      clearPartialThought: true,
                      discardSoftReply: true,
                      discardUncommittedStep: true,
                    });
                    // 主动停止失效进程以释放旧 Go HTTP/2 连接池与 0 模型缓存，并执行端到端 TLS/HTTP 恢复探测与退避后再冷启新进程
                    stopSessionDriver(key);
                    drv = null;
                    const probeEnv = needsNetworkWait ? baseEnv(m, null, networkConfig, userGlobalEnv, null, record.id) : null;
                    const waitRes = await waitRetryBackoffOrRecovery(turn, {
                      agentId: m.id,
                      sessionId: record.id,
                      attempt,
                      maxRetries,
                      delayMs,
                      needsNetworkWait,
                      reasonLabel,
                      env: probeEnv,
                      initialReason: attemptErr?.detail || attemptErr?.message || reasonLabel,
                      state: retryWaitState,
                      notify,
                      waiters: networkWaiters,
                    });
                    if (waitRes.cancelled || turn.cancelled) {
                      stopReason = "cancelled";
                      replyText = "";
                      break;
                    }
                    if (!waitRes.ok && waitRes.timedOut) {
                      const waitLabel = formatWaitDurationZh(waitRes.waitedMs);
                      const lastProbe = waitRes.lastError ? `（${waitRes.lastError}）` : "";
                      throw new Error(`等待网络恢复超时（已等待 ${waitLabel}），请解锁屏幕或检查网络和代理后重试：${reasonLabel}${lastProbe}`);
                    }
                  }
                }
              } else if (m.protocol === "pi-rpc") {
                if (!drv || drv.closed) {
                  drv = await getDriver(m, record.cwd, params.provider || null, record.id, params.apiKey || null, promptLaunchOpts || null);
                }
                await drv.start();
                if (record.remoteSessionId && drv.sessionFile !== record.remoteSessionId) {
                  await drv.switchSession(record.remoteSessionId).catch(() => {});
                }
                if (record.model && drv.currentModelId() !== record.model) {
                  await drv.setModel(record.id, record.model).catch(() => {});
                }
                if (record.effort) {
                  await drv.setConfigOption(record.id, "thought_level", record.effort).catch(() => {});
                }
                const res = await drv.prompt(record.id, promptTextForDriver, {images, stallTimeoutMs: computeStallTimeoutMs(record.effort)});
                replyText = res.text || "";
                stopReason = res.stopReason || "end_turn";
                if (res.usage) exactUsage = res.usage;
                if (res.contextUsage) driverContextUsage = res.contextUsage;
                if (res.remoteSessionId) setRecordRemoteSessionId(record, res.remoteSessionId);
              } else {
                const cliMaxRetries = DEFAULT_NETWORK_MAX_RETRIES;
                for (let cliAttempt = 0; cliAttempt <= cliMaxRetries; cliAttempt++) {
                  try {
                    if (!drv || drv.closed) {
                      drv = await getDriver(m, record.cwd, params.provider || null, record.id, params.apiKey || null, promptLaunchOpts || null);
                    }
                    let effectivePrompt = promptTextForDriver;
                    if (record.messages.length <= 1) {
                      const skillIndex = await extSync.buildSkillsPromptIndex(m.id, record.cwd).catch(() => "");
                      if (skillIndex) effectivePrompt = `${skillIndex}\n\n${promptTextForDriver}`;
                    }
                    const res = await drv.prompt(record.id, effectivePrompt, {
                      cwd: record.cwd,
                      model: record.model,
                      remoteSessionId: record.remoteSessionId,
                    });
                    replyText = res.text || "";
                    stopReason = res.stopReason || "end_turn";
                    if (res.remoteSessionId) setRecordRemoteSessionId(record, res.remoteSessionId);
                    if (stopReason !== "cancelled") {
                      const cliSoftErr = extractTurnSoftError(turn, replyText);
                      if (cliSoftErr) {
                        const err = new Error(cliSoftErr.message);
                        err.retryable = Boolean(cliSoftErr.retryable);
                        err.isSoftNetwork = Boolean(cliSoftErr.retryable);
                        err.isSoftError = true;
                        if (cliSoftErr.httpStatus) err.httpStatus = cliSoftErr.httpStatus;
                        throw err;
                      }
                    }
                    break;
                  } catch (cliErr) {
                    if (turn.cancelled || cliAttempt >= cliMaxRetries || turn.text.trim().length > 0 || !isRetryableAcpError(cliErr)) {
                      throw cliErr;
                    }
                    const reasonLabel = formatAcpNetworkReason(cliErr.message);
                    const delayMs = computeRetryDelayMs(cliAttempt);
                    rollbackUncommittedTurnStep(turn);
                    notify("agent/event", {
                      agentId: m.id,
                      sessionId: record.id,
                      kind: "turn-retry",
                      attempt: cliAttempt + 1,
                      maxAttempts: cliMaxRetries,
                      delayMs,
                      reason: reasonLabel,
                      focus: `${reasonLabel}，${Math.max(1, Math.round(delayMs / 1000))} 秒后自动重试 · 第 ${cliAttempt + 1}/${cliMaxRetries} 次`,
                      clearPartialThought: true,
                      discardSoftReply: true,
                      discardUncommittedStep: true,
                    });
                    stopSessionDriver(key);
                    drv = null;
                    const keepGoing = await sleepCancellable(turn, delayMs);
                    if (!keepGoing || turn.cancelled) {
                      stopReason = "cancelled";
                      replyText = "";
                      break;
                    }
                  }
                }
              }
            }
          }
          turn.finished = true;
          if (!exactUsage && turn.acpTurnUsage) exactUsage = turn.acpTurnUsage;
          if (turn.currentThought && !turn.currentThought.completedAtMs) {
            turn.currentThought.completedAtMs = Date.now();
            turn.currentThought = null;
          }
          if (turn.usageEnd !== null) record.lastContextUsed = turn.usageEnd;
          const effectiveWindow = turn.contextWindow || driverContextUsage?.size || providerContextWindow(params.provider, record.model) || inferModelContextWindow(record.model, Boolean(params.provider?.id));
          if (effectiveWindow > 0) record.lastContextWindow = effectiveWindow;
          const effectiveContextUsed = turn.usageEnd ?? driverContextUsage?.used ?? null;
          const isCompactCommand = text.trim().toLowerCase().startsWith("/compact");
          // Antigravity 1.5.15+ 在 ACP 与 Stream-JSON/自定义服务商下均原生支持前导 /compact，上下文占用达到 85% 自动触发压缩。
          if (
            isAgyPrompt &&
            (isAgyStreamJson || m.protocol === "acp" || Boolean(params.provider?.id)) &&
            stopReason === "end_turn" &&
            !isCompactCommand &&
            effectiveContextUsed !== null &&
            effectiveWindow > 0 &&
            effectiveContextUsed >= Math.floor(effectiveWindow * 0.85)
          ) {
            const pct = Math.min(100, Math.round((effectiveContextUsed / effectiveWindow) * 100));
            notify("agent/event", {agentId: m.id, sessionId: record.id, kind: "notice", text: `上下文占用已达 ${pct}%，正在自动压缩历史上下文…`, error: false});
            try {
              if (isAgyStreamJson) {
                const cmpRes = await drv.prompt(record.id, "/compact", {
                  cwd: record.cwd, model: record.model, effort: record.effort, mode: record.mode, remoteSessionId: record.remoteSessionId, availableModels: record.availableModels,
                });
                if (cmpRes?.remoteSessionId) setRecordRemoteSessionId(record, cmpRes.remoteSessionId);
                if (cmpRes?.contextUsage?.used > 0) {
                  turn.usageEnd = cmpRes.contextUsage.used;
                  record.lastContextUsed = cmpRes.contextUsage.used;
                }
              } else if (m.protocol === "pi-rpc" && typeof drv.compact === "function") {
                await drv.compact();
                const stats = typeof drv.getSessionStats === "function" ? await drv.getSessionStats().catch(() => null) : null;
                if (typeof stats?.tokens?.total === "number" && stats.tokens.total >= 0) {
                  turn.usageEnd = stats.tokens.total;
                  record.lastContextUsed = stats.tokens.total;
                }
              } else if (m.protocol === "acp" && record.remoteSessionId) {
                await drv.prompt(record.remoteSessionId, [{type: "text", text: "/compact"}]);
                if (turn.usageEnd !== null) record.lastContextUsed = turn.usageEnd;
              }
              notify("agent/event", {agentId: m.id, sessionId: record.id, kind: "notice", text: "上下文已自动压缩", error: false});
            } catch (cmpErr) {
              notify("agent/event", {agentId: m.id, sessionId: record.id, kind: "notice", text: `自动压缩未完成：${cmpErr.message}`, error: false});
            }
          }
          if (typeof turn.scanBrainArtifacts === "function") {
            await turn.scanBrainArtifacts();
          }
          // Antigravity 子代理完成后补填召回结果文本，确保时间线卡片与持久化记录均可直接展示子代理汇报摘要
          if (isAgyPrompt && turn.toolMap.size > 0) {
            const subagentTools = [...turn.toolMap.values()].filter(r => {
              const nm = String(r?.name || "").trim().replace(/^Run\s+/i, "").toLowerCase();
              const curRes = String(r?.result || "").trim();
              const emptyOrBoilerplate = !curRes || /^Created the following subagent:/i.test(curRes);
              return nm === "invoke_subagent" && emptyOrBoilerplate;
            });
            if (subagentTools.length > 0) {
              const pids = [record.remoteSessionId, ...(Array.isArray(record.previousRemoteSessionIds) ? record.previousRemoteSessionIds : []), record.id].filter(Boolean);
              const subs = await listAntigravitySubagents({home: homeForAgent(m.id), parentIds: pids, limit: 40}).catch(() => []);
              for (const toolRec of subagentTools) {
                let parsedIn = null;
                try { if (typeof toolRec.input === "string" && toolRec.input.trim().startsWith("{")) parsedIn = JSON.parse(toolRec.input); } catch {}
                const roleHint = String(parsedIn?.Role || parsedIn?.role || "").trim().toLowerCase();
                const promptHint = String(parsedIn?.Prompt || parsedIn?.prompt || "").trim().replace(/\s+/g, " ").toLowerCase().slice(0, 64);
                const matched = subs.find(s => {
                  if (!s?.recallText) return false;
                  const sRole = String(s.role || s.title || "").trim().toLowerCase();
                  const sPrompt = String(s.promptPreview || "").trim().replace(/\s+/g, " ").toLowerCase();
                  return (promptHint.length >= 20 && sPrompt.includes(promptHint.slice(0, 40))) || (roleHint && sRole === roleHint);
                });
                if (matched?.recallText) {
                  toolRec.result = matched.recallText.slice(0, 4000);
                  notify("agent/event", {
                    agentId: m.id,
                    sessionId: record.id,
                    turnId: turn.turnId,
                    kind: "acp-update",
                    update: {
                      sessionUpdate: "tool_call_update",
                      toolCallId: toolRec.id,
                      title: toolRec.name,
                      status: toolRec.status || "completed",
                      rawOutput: toolRec.result,
                    },
                  });
                }
              }
            }
          }
          const finalContextUsage = (record.lastContextUsed != null || effectiveWindow > 0)
            ? {used: record.lastContextUsed ?? -1, size: effectiveWindow}
            : null;
          const doneAt = Date.now();
          const isTurnCancelledCompletion = Boolean(turn.cancelled || stopReason === "cancelled");
          const persisted = persistTurnTimelineEntries(record, turn, doneAt, turnStartMs, {cancelled: isTurnCancelledCompletion});
          replySaved = persisted.replySaved;
          const committedTurnAgentTexts = persisted.committedTurnAgentTexts;
          if (replySaved && committedTurnAgentTexts.length > 0) {
            if (committedTurnAgentTexts.length > 1 || (replyText && replyText.trim() !== committedTurnAgentTexts[0])) {
              const wasStreamed = Boolean(turn.hasStreamedAgent || (turn.text && turn.text === replyText));
              replyText = committedTurnAgentTexts.join("\n\n");
              if (wasStreamed) turn.text = replyText;
            }
            record.preview = replyText.trim().slice(0, 120);
          } else if (replySaved && committedTurnAgentTexts.length === 0 && turn.latestUserMsgId && turn.latestUserMsgId !== userMsgId) {
            replyText = "";
          } else if (!replySaved && replyText && !isSoftAgentErrorReply(replyText) && !isSyntheticInterruptMessageText(replyText)) {
            record.messages.push({id: `agent-${turnId}-0`, role: "agent", text: replyText, ts: doneAt});
            replySaved = true;
            record.preview = replyText.trim().slice(0, 120);
          }
          record.updatedAt = doneAt;
          const wallDurationMs = Math.max(0, doneAt - turnStartMs);
          if (turn.toolActiveSince > 0) {
            turn.toolElapsedMs += Math.max(0, doneAt - turn.toolActiveSince);
            turn.toolActiveSince = 0;
          }
          const apiDurationMs = Math.max(1, wallDurationMs - Math.min(wallDurationMs, turn.toolElapsedMs));
          const ttftMs = turn.firstTokenAt > turnStartMs ? Math.max(1, turn.firstTokenAt - turnStartMs) : 0;
          const rawGenMs = turn.firstTokenAt > 0 && turn.lastTokenAt > turn.firstTokenAt ? (turn.lastTokenAt - turn.firstTokenAt) : 0;
          const genMs = Math.max(0, rawGenMs - Math.min(rawGenMs, turn.toolElapsedMs));
          const hasExactUsage = Boolean(
            exactUsage && (exactUsage.input_tokens !== undefined || exactUsage.inputTokens !== undefined || exactUsage.output_tokens !== undefined || exactUsage.outputTokens !== undefined)
          );
          const estIn = Math.max(1, Math.ceil(text.length / 3.2));
          const estOut = Math.max(1, Math.ceil(replyText.length / 3.2));
          const acpDelta = (turn.usageEnd !== null && turn.usageStart !== null)
            ? Math.max(0, turn.usageEnd - turn.usageStart)
            : (turn.usageEnd || 0);
          const rawInTok = exactUsage?.input_tokens ?? exactUsage?.inputTokens ?? (acpDelta > estOut ? acpDelta - estOut : Math.max(acpDelta, estIn));
          const outTok = exactUsage?.output_tokens ?? exactUsage?.outputTokens ?? estOut;
          const cacheRead = exactUsage?.cache_read_tokens ?? exactUsage?.cached_read_tokens ?? exactUsage?.cachedReadTokens ?? exactUsage?.cacheReadTokens ?? exactUsage?.cachedContentTokenCount ?? 0;
          const cacheWrite = exactUsage?.cache_write_tokens ?? exactUsage?.cached_write_tokens ?? exactUsage?.cachedWriteTokens ?? exactUsage?.cacheWriteTokens ?? 0;
          const reasoning = exactUsage?.thinking_tokens ?? exactUsage?.thoughtTokens ?? exactUsage?.reasoningTokens ?? exactUsage?.thoughtsTokenCount ?? 0;
          const rawTotal = exactUsage?.total_tokens ?? exactUsage?.totalTokens ?? exactUsage?.totalTokenCount ?? 0;
          // Antigravity (agy) 返回的 inputTokens 为未命中缓存的增量输入，需合并 cacheRead + cacheWrite 为统一总输入口径。
          const inTok = hasExactUsage
            ? resolveNormalizedTotalInput(rawInTok, outTok, cacheRead, cacheWrite, rawTotal, isAgyPrompt, reasoning)
            : Math.max(rawInTok, cacheRead + cacheWrite);
          const normalizedUsage = {
            inputTokens: inTok,
            outputTokens: outTok,
            cachedReadTokens: cacheRead,
            cachedWriteTokens: cacheWrite,
            thoughtTokens: reasoning,
            totalTokens: rawTotal > 0 ? Math.max(rawTotal, inTok + outTok) : (inTok + outTok),
          };
          // 直连账号（未经过本地 provider-gateway）在此等待进行中的实时记账队列收尾，并做精确守恒对账（替换临时估算行，零重复）
          if (!params.provider?.id) {
            await turn.liveUsageQueue?.catch(() => {});
            const isTurnCancelled = Boolean(turn.cancelled || stopReason === "cancelled");
            if ((isAgyPrompt || isPiEngine(m.id) || isOpenCodeEngine(m.id) || isOmpEngine(m.id)) && record.remoteSessionId && !(isAgyPrompt && record.launchOpts?.remoteEndpointId)) {
              const reconciled = await reconcileSessionTelemetryToLedger({
                agentId: m.id,
                sessionId: record.id,
                remoteSessionId: record.remoteSessionId,
                localRecord: record,
                home: homeForAgent(m.id),
                replacesPrefix: turn.liveProvisionalPrefix || "",
                recordUsageEvent: usageLedger.recordUsageEvent,
              }).catch(() => null);
              if (reconciled?.telemetry?.stepCount > 0) {
                if (reconciled.newlyRecorded > 0) {
                  turn.liveDbNewlyRecorded = (turn.liveDbNewlyRecorded || 0) + reconciled.newlyRecorded;
                  turn.liveProvisionalPrefix = "";
                }
                if (reconciled.telemetry.contextUsed > 0) record.lastContextUsed = Math.max(record.lastContextUsed || 0, reconciled.telemetry.contextUsed);
                if (reconciled.telemetry.contextWindow > 0 && !record.lastContextWindow) record.lastContextWindow = reconciled.telemetry.contextWindow;
              }
            }
            if (!turn.liveDbNewlyRecorded || turn.liveProvisionalPrefix) {
              const stepRows = buildPerStepUsageRecords({
                steps: turn.llmSteps,
                inTok,
                outTok,
                cacheRead,
                cacheWrite,
                reasoning,
                usageStart: turn.initialContextUsed ?? 0,
                turnStartMs,
                doneAt,
                apiDurationMs,
                ttftMs,
                genMs,
                streamed: turn.firstTokenAt > 0,
                hasExactUsage,
                contextUsed: record.lastContextUsed || (inTok + outTok),
                contextWindow: effectiveWindow || 0,
              });
              let pendingReplacePrefix = turn.liveProvisionalPrefix || "";
              for (let si = 0; si < stepRows.length; si++) {
                const row = stepRows[si];
                const isLastCancelled = isTurnCancelled && si === stepRows.length - 1;
                void usageLedger.recordUsageEvent({
                  t: row.t,
                  agent: m.id,
                  providerId: `official_${m.id}`,
                  providerName: isAgyPrompt ? "Google 官方" : `${m.name} 官方`,
                  model: record.model || m.id,
                  in: row.in,
                  out: row.out,
                  cacheRead: row.cacheRead,
                  cacheWrite: row.cacheWrite,
                  reasoning: row.reasoning,
                  inNormalized: true,
                  ms: row.ms,
                  ttftMs: row.ttftMs,
                  genMs: row.genMs,
                  streamed: row.streamed,
                  exact: row.exact,
                  contextUsed: row.contextUsed,
                  contextWindow: row.contextWindow,
                  status: isLastCancelled ? 499 : 200,
                  err: isLastCancelled ? "用户中断" : "",
                  billingKind: "plan",
                  sessionId: record.id,
                  source: "direct",
                  dedupeKey: `${m.id}:${record.id}:turn:${turnId}:step:${si}`,
                  ...(pendingReplacePrefix ? {replacesPrefix: pendingReplacePrefix} : {}),
                });
                pendingReplacePrefix = "";
              }
            }
          }
          const turnDiff = await devTools.captureGitDiff(record.cwd);
          if (!isAgyPrompt && record.titleSource === "preview") record.titleSource = "auto";
          await saveSession(record);
          refreshNativeTitle(record, m);
          const completedText = Buffer.byteLength(replyText || "", "utf8") <= 2 * 1024 * 1024 ? (replyText || "") : "";
          const textStreamed = Boolean(turn.hasStreamedAgent || (turn.text && turn.text === replyText));
          if (!record.botSession) {
            pluginKernel.emitObserve("session.completed", {agentId: m.id, sessionId: record.id, stopReason, cwd: record.cwd});
            if (!record.isSubagent && !params.isSubagent && !params.synthetic) {
              completedHumanSessionsSinceDream.add(key);
              scheduleIdleMemoryDream({homeDir: HOME, isPersonTurnRunning: () => activeTurns.size > 0, getNewSessionsCount: () => completedHumanSessionsSinceDream.size, onDreamCompleted: () => completedHumanSessionsSinceDream.clear()});
            }
          }
          const afterHook = record.botSession ? {notices: []} : await pluginKernel.runAfterResponseHooks({
            agentId: m.id,
            sessionId: record.id,
            cwd: record.cwd,
            text: replyText,
            stopReason,
          });
          if (!deletedSessions.has(key)) {
            for (const notice of afterHook.notices) {
              notify("agent/event", {agentId: m.id, sessionId: record.id, turnId: turn.turnId, kind: "notice", text: `[插件:${notice.pluginId}] ${notice.message}`, error: false});
            }
          }
          terminalEvent = ["sessions/completed", {
            agentId: m.id,
            sessionId: record.id,
            turnId,
            messageId: turn.latestUserMsgId || userMsgId,
            stopReason,
            supersededBySteer: Boolean(turn.supersededBySteer),
            text: completedText,
            textStreamed,
            turnDiff,
            usage: normalizedUsage,
            contextUsage: finalContextUsage,
            remoteSessionId: record.remoteSessionId,
          }];
          return {stopReason, text: replyText, turnDiff, usage: normalizedUsage, contextUsage: finalContextUsage,
            remoteSessionId: record.remoteSessionId};
        } catch (error) {
          stopSessionDriver(key);
          if (bridgedDuringTurn && !replySaved) {
            setRecordRemoteSessionId(record, null);
            record.pendingContextBridge = true;
          }
          if (!params.provider?.id) {
            await turn.liveUsageQueue?.catch(() => {});
            // 若中途异常前尚未实时写入过步骤，补记已完成的模型步骤，避免重复记账也避免漏记
            if (!turn.liveDbRecorded && !turn.liveProvisionalPrefix) {
              const completedSteps = Array.isArray(turn.llmSteps) ? turn.llmSteps.filter(s => s && s.used > 0) : [];
              for (let si = 0; si < completedSteps.length; si++) {
                const st = completedSteps[si];
                const estOutStep = Math.max(0, Math.round((st.outChars || 0) / 3.2));
                const estInStep = Math.max(0, st.used - estOutStep);
                void usageLedger.recordUsageEvent({
                  t: st.endedAt || Date.now(),
                  agent: m.id,
                  providerId: `official_${m.id}`,
                  providerName: isAgyPrompt ? "Google 官方" : `${m.name} 官方`,
                  model: record.model || m.id,
                  in: estInStep,
                  out: estOutStep,
                  inNormalized: true,
                  ms: Math.max(1, st.apiMs || 1),
                  ttftMs: st.ttftMs || 0,
                  genMs: st.genMs || 0,
                  streamed: Boolean(st.streamed),
                  exact: false,
                  contextUsed: st.used,
                  contextWindow: st.contextWindow || turn.contextWindow || 0,
                  status: 200,
                  billingKind: "plan",
                  sessionId: record.id,
                  source: "direct",
                  dedupeKey: `err:${m.id}:${record.id}:${turnId}:step:${si}`,
                });
              }
            }
            const isCancelledErr = Boolean(turn.cancelled) || /用户中断|cancelled|canceled/i.test(String(error?.message || ""));
            const cleanErrForLedger = stripSoftErrorPrefix(error?.message || "") || "Execution failed";
            const errHttpStatus = error?.httpStatus || extractHttpStatusFromSoftError(cleanErrForLedger) || 500;
            void usageLedger.recordUsageEvent({
              agent: m.id,
              providerId: `official_${m.id}`,
              providerName: isAgyPrompt ? "Google 官方" : `${m.name} 官方`,
              model: record.model || m.id,
              ms: Math.max(1, Date.now() - (turn.stepStartedAt || turnStartMs)),
              status: isCancelledErr ? 499 : errHttpStatus,
              err: isCancelledErr ? "用户中断" : cleanErrForLedger,
              billingKind: "plan",
              sessionId: record.id,
              source: "direct",
            });
          }
          const failAt = Date.now();
          if (turn.cancelled) {
            if (!replySaved && Array.isArray(turn.timelineOrder) && turn.timelineOrder.length > 0) {
              const persistedPartial = persistTurnTimelineEntries(record, turn, failAt, turnStartMs, {cancelled: true});
              replySaved = persistedPartial.replySaved;
            } else if (turn.text && !replySaved && !isSoftAgentErrorReply(turn.text) && !isSyntheticInterruptMessageText(turn.text)) {
              const splitPartial = splitTrailingSoftAgentError(turn.text);
              const partialText = splitPartial ? splitPartial.body : turn.text;
              if (partialText.trim() && !isSyntheticInterruptMessageText(partialText)) {
                record.messages.push({id: `agent-${failAt}`, role: "agent", text: partialText, ts: failAt});
              }
            }
            record.updatedAt = failAt;
            try { await saveSession(record); } catch {}
            terminalEvent = ["sessions/completed", {
              agentId: m.id,
              sessionId: record.id,
              turnId,
              messageId: turn.latestUserMsgId || userMsgId,
              stopReason: "cancelled",
              supersededBySteer: Boolean(turn.supersededBySteer),
              text: "",
              textStreamed: Boolean(turn.hasStreamedAgent || turn.text),
              turnDiff: null,
              usage: null,
              contextUsage: null,
              remoteSessionId: record.remoteSessionId,
            }];
            return {stopReason: "cancelled", text: "", turnDiff: null, usage: null, contextUsage: null, remoteSessionId: record.remoteSessionId};
          }
          const cleanErrMsg = stripSoftErrorPrefix(error?.message || "") || "执行失败";
          if (!replySaved && Array.isArray(turn.timelineOrder) && turn.timelineOrder.length > 0) {
            const persistedPartial = persistTurnTimelineEntries(record, turn, failAt, turnStartMs, {errorMessage: cleanErrMsg});
            replySaved = persistedPartial.replySaved;
          } else if (turn.text && !replySaved && !isSoftAgentErrorReply(turn.text) && !isSyntheticInterruptMessageText(turn.text) && !isDuplicateErrorAgentText(turn.text, cleanErrMsg)) {
            const splitPartial = splitTrailingSoftAgentError(turn.text);
            const partialText = splitPartial ? splitPartial.body : turn.text;
            if (partialText.trim() && !isSyntheticInterruptMessageText(partialText) && !isDuplicateErrorAgentText(partialText, cleanErrMsg)) {
              record.messages.push({id: `agent-${failAt}`, role: "agent", text: partialText, ts: failAt});
            }
          }
          record.messages.push({id: `error-${failAt}`, role: "notice", text: cleanErrMsg, error: true, ts: failAt});
          record.updatedAt = failAt;
          if (!record.botSession) pluginKernel.emitObserve("session.failed", {agentId: m.id, sessionId: record.id, message: cleanErrMsg});
          let failureMessage = cleanErrMsg;
          try { await saveSession(record); }
          catch (saveError) { failureMessage += "\n保存会话失败 · " + saveError.message; }
          terminalEvent = ["sessions/failed", {agentId: m.id, sessionId: record.id, turnId, messageId: turn.latestUserMsgId || userMsgId, message: failureMessage}];
          if (!isAsync) throw error;
        } finally {
          turn.finished = true;
          if (activeTurns.get(key) === turn) {
            drivers.get(key)?.bindTurn(null);
            activeTurns.delete(key);
            if (!deletedSessions.has(key)) notify(...(terminalEvent || ["sessions/failed", {agentId: m.id, sessionId: record.id, turnId, messageId: turn.latestUserMsgId || userMsgId, message: "执行异常中断"}]));
          }
        }
      }
      if (isAsync) {
        // 先写出受理响应，再开始钩子与驱动；activeTurns 已登记，取消可立即命中。
        setImmediate(() => { void executeTurnBody().catch(() => {}); });
        return {accepted: true, async: true, turnId, messageId: userMsgId};
      }
      return await executeTurnBody();
    }

    case "sessions/cancel": {
      const agentId = validateAgentId(params.agentId);
      const preparing = preparingPrompts.get(agentId + ":" + params.sessionId);
      if (preparing) preparing.cancelled = true;
      const m = resolveManifestOrNull(agentId);
      const record = await loadStoredSession(agentId, params.sessionId).catch(() => null);
      const key = `${agentId}:${params.sessionId}`;
      const activeTurn = activeTurns.get(key);
      if (activeTurn) {
        activeTurn.cancelled = true;
        try { activeTurn.abortRetry?.(); } catch {}
      }
      for (const waiter of pendingClientReqs.values()) {
        if (`${waiter.params.agentId}:${waiter.params.sessionId}` === key) waiter.reject(new Error("用户中断了会话"));
      }
      const pAbort = pluginDriverAborts.get(key);
      if (pAbort) {
        pluginDriverAborts.delete(key);
        try { pAbort.abort(new Error("用户中断了会话")); } catch {}
      }
      pluginKernel.cancelPluginDriver(m?.driverId || agentId, params.sessionId);
      const drv = drivers.get(key);
      if (drv) {
        const sessionId = m?.protocol === "acp" ? (record?.remoteSessionId || params.sessionId) : params.sessionId;
        await drv.cancel(sessionId, {
          recycleOnHang: true,
          onRecycle: () => { if (drivers.get(key) === drv) stopSessionDriver(key); },
        }).catch(() => {});
      }
      return {ok: true};
    }

    case "sessions/steer": {
      const m = requireManifest(params.agentId, "发送引导");
      const record = await loadStoredSession(m.id, params.sessionId);
      if (!record) throw new Error("会话不存在");
      await desktopForLaunch(m.id, record.launchOpts, params.provider, params.apiKey);
      const text = typeof params.text === "string" ? params.text : "";
      const images = Array.isArray(params.images) ? params.images : [];
      if (!text.trim() && !images.length) throw new Error("引导内容不能为空");
      const key = `${m.id}:${record.id}`;
      const activeTurn = activeTurns.get(key);
      const drv = drivers.get(key);
      const now = Date.now();
      const userMsgId = (typeof params.clientMessageId === "string" && params.clientMessageId.trim())
        ? params.clientMessageId.trim().slice(0, 128)
        : `user-${now}`;
      const queueMode = String(params.mode || "").trim().toLowerCase();
      const wantFollowUp = queueMode === "followup" || queueMode === "follow_up";
      if (activeTurn && drv && !drv.closed && wantFollowUp && typeof drv.followUp === "function") {
        const savedImages = await persistSessionImages(sessionsDirForAgent(m.id), images);
        await drv.followUp(text, images);
        recordInTurnSteerMessage(record, activeTurn, m.id, {userMsgId, text, savedImages, now});
        await saveSession(record);
        return {ok: true, mode: "followup", turnId: activeTurn.turnId, messageId: userMsgId};
      }
      if (activeTurn && drv && !drv.closed && !wantFollowUp && typeof drv.steer === "function") {
        const savedImages = await persistSessionImages(sessionsDirForAgent(m.id), images);
        await drv.steer(text, images);
        recordInTurnSteerMessage(record, activeTurn, m.id, {userMsgId, text, savedImages, now});
        await saveSession(record);
        return {ok: true, mode: "native", turnId: activeTurn.turnId, messageId: userMsgId};
      }
      if (activeTurn && drv && !drv.closed && wantFollowUp && typeof drv.followUpSession === "function" && record.remoteSessionId) {
        try {
          const promptBlocks = [];
          if (text.trim()) promptBlocks.push({type: "text", text});
          for (const img of images) {
            if (img?.base64 && img?.mimeType) promptBlocks.push({type: "image", data: img.base64, mimeType: img.mimeType});
          }
          const fuRes = await drv.followUpSession(record.remoteSessionId, promptBlocks);
          if (fuRes?.outcome !== "promptRequired" && fuRes?.outcome !== "failed") {
            const savedImages = await persistSessionImages(sessionsDirForAgent(m.id), images);
            recordInTurnSteerMessage(record, activeTurn, m.id, {userMsgId, text, savedImages, now});
            await saveSession(record);
            return {ok: true, mode: "followup", turnId: activeTurn.turnId, messageId: userMsgId};
          }
        } catch {}
      }
      const harnessCaps = resolveHarnessCapabilities(m.id, m);
      if (activeTurn && drv && !drv.closed && !wantFollowUp && harnessCaps.steerProtocol === "session-steer" && typeof drv.sendSteerNotification === "function" && record.remoteSessionId) {
        try {
          const promptBlocks = [];
          if (text.trim()) promptBlocks.push({type: "text", text});
          for (const img of images) {
            if (img?.base64 && img?.mimeType) promptBlocks.push({type: "image", data: img.base64, mimeType: img.mimeType});
          }
          drv.sendSteerNotification(record.remoteSessionId, promptBlocks);
          const savedImages = await persistSessionImages(sessionsDirForAgent(m.id), images);
          recordInTurnSteerMessage(record, activeTurn, m.id, {userMsgId, text, savedImages, now});
          await saveSession(record);
          return {ok: true, mode: "native", turnId: activeTurn.turnId, messageId: userMsgId, steerNeedsLossRecovery: harnessCaps.steerNeedsLossRecovery};
        } catch {}
      }
      if (activeTurn && drv && !drv.closed && typeof drv.steerSession === "function" && record.remoteSessionId) {
        try {
          const promptBlocks = [];
          if (text.trim()) promptBlocks.push({type: "text", text});
          for (const img of images) {
            if (img?.base64 && img?.mimeType) promptBlocks.push({type: "image", data: img.base64, mimeType: img.mimeType});
          }
          const steerRes = await drv.steerSession(record.remoteSessionId, promptBlocks);
          if (steerRes?.outcome !== "promptRequired" && steerRes?.outcome !== "failed") {
            const savedImages = await persistSessionImages(sessionsDirForAgent(m.id), images);
            recordInTurnSteerMessage(record, activeTurn, m.id, {userMsgId, text, savedImages, now});
            await saveSession(record);
            return {ok: true, mode: "native", turnId: activeTurn.turnId, messageId: userMsgId, steerNeedsLossRecovery: harnessCaps.steerNeedsLossRecovery};
          }
        } catch {
          // Agent does not support `_session/steering` or turn already closing; fall through to cancel + prompt.
        }
      }
      if (activeTurn) {
        activeTurn.supersededBySteer = true;
        if (activeTurn.currentThought) {
          activeTurn.currentThought.completedAtMs ||= Date.now();
          activeTurn.currentThought = null;
        }
        activeTurn.currentMessage = null;
        await handleRequest("sessions/cancel", {agentId: m.id, sessionId: record.id}).catch(() => {});
        const deadline = Date.now() + 3000;
        while (activeTurns.get(key) === activeTurn && Date.now() < deadline) {
          await new Promise(r => setTimeout(r, 30));
        }
        if (activeTurns.get(key) === activeTurn) {
          stopSessionDriver(key);
          const settleAt = Date.now();
          if (!activeTurn.timelinePersisted && Array.isArray(activeTurn.timelineOrder) && activeTurn.timelineOrder.length > 0) {
            persistTurnTimelineEntries(record, activeTurn, settleAt, activeTurn.startedAtMs || now, {cancelled: true});
            record.updatedAt = settleAt;
            await saveSession(record).catch(() => {});
          }
          activeTurns.delete(key);
          if (!deletedSessions.has(key)) {
            notify("sessions/completed", {
              agentId: m.id,
              sessionId: record.id,
              turnId: activeTurn.turnId,
              messageId: activeTurn.latestUserMsgId || activeTurn.userMsgId,
              stopReason: "cancelled",
              supersededBySteer: true,
              text: "",
              textStreamed: Boolean(activeTurn.hasStreamedAgent || activeTurn.text),
              turnDiff: null,
              usage: null,
              contextUsage: null,
              remoteSessionId: record.remoteSessionId,
            });
          }
        }
      }
      const promptRes = await handleRequest("sessions/prompt", {
        ...params,
        agentId: m.id,
        sessionId: record.id,
        clientMessageId: userMsgId,
        async: true,
      });
      return {ok: true, mode: "interrupt_continue", messageId: userMsgId, ...promptRes};
    }

    case "sessions/compact": {
      const m = requireManifest(params.agentId, "压缩上下文");
      const record = await loadStoredSession(m.id, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const key = `${m.id}:${record.id}`;
      if (m.protocol === "pi-rpc") {
        let drv = drivers.get(key);
        if (!drv || drv.closed) {
          drv = await getDriver(m, record.cwd, params.provider || null, record.id, params.apiKey || null, record.launchOpts || null);
        }
        await drv.start();
        if (record.remoteSessionId && drv.sessionFile !== record.remoteSessionId) {
          await drv.switchSession(record.remoteSessionId).catch(() => {});
        }
        const res = await drv.compact(params.instructions || null);
        markSessionCompacted(key);
        const stats = typeof drv.getSessionStats === "function" ? await drv.getSessionStats().catch(() => null) : null;
        if (typeof stats?.tokens?.total === "number" && stats.tokens.total >= 0) {
          record.lastContextUsed = stats.tokens.total;
          await saveSession(record);
          notify("agent/event", {
            agentId: m.id,
            sessionId: record.id,
            kind: "acp-update",
            update: {
              sessionUpdate: "usage_update",
              used: stats.tokens.total,
              ...(record.lastContextWindow > 0 ? {size: record.lastContextWindow} : {}),
              contextOnly: true,
            },
          });
        }
        return {ok: true, native: true, result: res ?? {}};
      }
      markSessionCompacted(key);
      const compactText = isOpenCodeEngine(m.id) ? "/compact" : (params.instructions ? `/compact ${params.instructions}` : "/compact");
      return await handleRequest("sessions/prompt", {
        agentId: m.id,
        sessionId: record.id,
        text: compactText,
        provider: params.provider || null,
        apiKey: params.apiKey || null,
        async: true,
      });
    }

    case "sessions/revertBefore": {
      const agentId = validateAgentId(params.agentId);
      const record = await loadStoredSession(agentId, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const key = `${agentId}:${record.id}`;
      let activeTurn = activeTurns.get(key);
      if (activeTurn?.cancelled) {
        const deadline = Date.now() + 1500;
        while (activeTurns.get(key) === activeTurn && Date.now() < deadline) {
          await new Promise(r => setTimeout(r, 25));
        }
        activeTurn = activeTurns.get(key);
      }
      if (activeTurn) throw new Error("当前会话正在运行任务，请先停止后再编辑重发");
      const targetId = typeof params.messageId === "string" && params.messageId.trim() ? params.messageId.trim() : null;
      const userTurnIndex = Number.isInteger(params.userTurnIndex) && params.userTurnIndex >= 0 ? params.userTurnIndex : -1;
      const userTurnIndexFromTail = Number.isInteger(params.userTurnIndexFromTail) && params.userTurnIndexFromTail >= 0
        ? params.userTurnIndexFromTail : -1;
      const beforeText = typeof params.beforeText === "string" ? params.beforeText.trim() : "";
      const allowLocalFallback = params.allowLocalFallback === true;
      const inputCursor = typeof params.cursor === "string" && params.cursor.includes(":") ? params.cursor : null;
      if (!targetId && userTurnIndex < 0 && userTurnIndexFromTail < 0) {
        throw new Error("缺少待回退的用户消息标识");
      }
      const msgs = Array.isArray(record.messages) ? record.messages : [];
      const visibleUserIndices = [];
      for (let i = 0; i < msgs.length; i++) {
        if (isVisibleHubUserMessage(msgs[i])) visibleUserIndices.push(i);
      }
      let idx = targetId ? msgs.findIndex(msg => msg?.role === "user" && msg?.id === targetId) : -1;
      let localOnlyUnpersisted = false;
      if (idx < 0 && userTurnIndex >= 0) {
        if (userTurnIndex >= visibleUserIndices.length) {
          localOnlyUnpersisted = true;
        } else {
          const cand = visibleUserIndices[userTurnIndex];
          const candText = String(msgs[cand]?.text || "").trim();
          if (!beforeText || candText === beforeText) idx = cand;
        }
      }
      if (idx < 0 && !localOnlyUnpersisted && userTurnIndexFromTail >= 0) {
        if (visibleUserIndices.length === 0) {
          if (allowLocalFallback) localOnlyUnpersisted = true;
        } else if (userTurnIndexFromTail < visibleUserIndices.length) {
          const cand = visibleUserIndices[visibleUserIndices.length - 1 - userTurnIndexFromTail];
          const candText = String(msgs[cand]?.text || "").trim();
          if (!beforeText || candText === beforeText) {
            idx = cand;
          } else if (userTurnIndexFromTail === 0 && allowLocalFallback) {
            localOnlyUnpersisted = true;
          }
        } else if (allowLocalFallback) {
          localOnlyUnpersisted = true;
        }
      }
      if (idx < 0 && !localOnlyUnpersisted && msgs.length === 0 && allowLocalFallback) {
        localOnlyUnpersisted = true;
      }
      if (localOnlyUnpersisted) {
        return {
          ok: true,
          mode: "local",
          retainedCount: msgs.length,
          hasContextBridge: Boolean(record.pendingContextBridge),
          remappedCursor: inputCursor,
        };
      }
      if (idx < 0) throw new Error("未找到待回退的消息，请重新打开会话");
      record.messages = msgs.slice(0, idx);
      const manifest = resolveManifestOrNull(agentId);
      const existingDrv = drivers.get(key);
      const prevRemoteId = record.remoteSessionId;
      for (const waiter of pendingClientReqs.values()) {
        if (`${waiter.params.agentId}:${waiter.params.sessionId}` === key) waiter.reject(new Error("会话已回退"));
      }
      if (existingDrv && !existingDrv.closed && manifest?.protocol === "acp" && !(existingDrv instanceof AgyStreamJsonDriver)) {
        // 复用已启动并完成鉴权的热 ACP 进程，仅解除旧远端会话绑定并在后台关闭旧远端会话，避免下次重试/编辑重发重新冷启动 3-6 秒。
        existingDrv._attachedSessionId = null;
        existingDrv.lastActivity = Date.now();
        if (prevRemoteId && typeof existingDrv.closeSession === "function") {
          void existingDrv.closeSession(prevRemoteId).catch(() => {});
        }
      } else if (existingDrv && !existingDrv.closed && existingDrv instanceof AgyStreamJsonDriver) {
        existingDrv._killPersistent();
        existingDrv.lastActivity = Date.now();
      } else {
        stopSessionDriver(key);
      }
      setRecordRemoteSessionId(record, null);
      resetPromptInjectionState(key);
      record.plan = [];
      record.planExplanation = null;
      record.lastContextUsed = null;
      const hasPrior = record.messages.some(msg => (msg?.role === "user" || msg?.role === "agent") && typeof msg.text === "string" && msg.text.trim());
      record.pendingContextBridge = hasPrior;
      const lastTextMsg = [...record.messages].reverse().find(msg => (msg?.role === "user" || msg?.role === "agent") && typeof msg.text === "string" && msg.text.trim());
      record.preview = lastTextMsg ? lastTextMsg.text.trim().slice(0, 120) : "";
      if (record.messages.length === 0 && record.titleLocked !== true) {
        record.firstPromptPreview = null;
        if (!isAgyEngine(agentId)) {
          record.title = "新会话";
          record.titleSource = null;
        }
      }
      let remappedCursor = null;
      if (inputCursor) {
        const sep = inputCursor.indexOf(":");
        const endIdx = sep > 0 ? Number(inputCursor.slice(0, sep)) : -1;
        const expectedId = sep > 0 ? inputCursor.slice(sep + 1) : "";
        if (Number.isSafeInteger(endIdx) && endIdx >= 1 && endIdx < record.messages.length &&
            String(record.messages[endIdx]?.id ?? "") === expectedId) {
          remappedCursor = inputCursor;
        }
      }
      record.updatedAt = Date.now();
      await saveSession(record);
      return {
        ok: true,
        mode: "reverted",
        retainedCount: (record.messages || []).length,
        hasContextBridge: Boolean(record.pendingContextBridge),
        remappedCursor,
      };
    }

    case "sessions/rename": {
      const record = await loadStoredSession(params.agentId, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const nextTitle = sanitizeSessionTitle(params.title || "");
      if (nextTitle) {
        record.title = nextTitle;
        record.titleSource = "user";
        record.titleLocked = true;
      }
      record.updatedAt = Date.now();
      await saveSession(record);
      const renameDrv = drivers.get(`${params.agentId}:${params.sessionId}`);
      if (renameDrv && !renameDrv.closed && typeof renameDrv.setSessionName === "function") {
        void renameDrv.setSessionName(record.title).catch(() => {});
      }
      return {ok: true};
    }

    case "sessions/delete": {
      const agentId = validateAgentId(params.agentId);
      const key = `${agentId}:${params.sessionId}`;
      markSessionDeleted(key);
      for (const waiter of pendingClientReqs.values()) {
        if (`${waiter.params.agentId}:${waiter.params.sessionId}` === key) waiter.reject(new Error("会话已删除"));
      }
      const pAbort = pluginDriverAborts.get(key);
      if (pAbort) {
        pluginDriverAborts.delete(key);
        try { pAbort.abort(new Error("会话已删除")); } catch {}
      }
      pluginKernel.cancelPluginDriver(agentId, params.sessionId);
      const deletingTurn = activeTurns.get(key);
      if (deletingTurn) {
        deletingTurn.cancelled = true;
        try { deletingTurn.abortRetry?.(); } catch {}
      }
      activeTurns.delete(key);
      const existingRec = sessions.get(key) || await loadStoredSession(agentId, params.sessionId).catch(() => null);
      const existingDrv = drivers.get(key);
      let openCodeDeletedLive = false;
      if (existingDrv && existingRec?.remoteSessionId) {
        if (isOpenCodeEngine(agentId) && typeof existingDrv.deleteSession === "function") {
          openCodeDeletedLive = await existingDrv.deleteSession(existingRec.remoteSessionId).then(() => true, () => false);
        }
        if (typeof existingDrv.closeSession === "function") {
          await existingDrv.closeSession(existingRec.remoteSessionId).catch(() => {});
        }
      }
      stopSessionDriver(key);
      resetPromptInjectionState(key);
      sessionApiKeys.delete(key);
      await fs.rm(sessionFile(agentId, params.sessionId), {force: true});
      const indexDir = path.join(SESSIONS_ROOT, agentId, ".summaries");
      await fs.rm(path.join(indexDir, params.sessionId + ".json"), {force:true}).catch(error => console.error("清理会话摘要失败", error.code));
      await fs.rmdir(indexDir).catch(error => { if (!["ENOTEMPTY","ENOENT","EEXIST"].includes(error.code)) console.error("清理摘要目录失败", error.code); });
      sessions.delete(key);
      if (isAgyEngine(agentId)) {
        const agentHome = homeForAgent(agentId);
        const safeSid = String(params.sessionId || "").replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 64);
        if (safeSid) {
          await fs.rm(path.join(agentHome, ".gemini", "antigravity-cli", "galiais-sessions", `settings-${safeSid}.json`), {force: true}).catch(() => {});
        }
        const remoteId = String(existingRec?.remoteSessionId || "").trim();
        if (/^[a-zA-Z0-9_-]{8,128}$/.test(remoteId)) {
          execFileAsync(antigravityInstallation.binary, ["conversations", "clean", "--yes", remoteId], {
            env: baseEnv(manifests.get(agentId) || manifests.get("antigravity") || null, null),
            timeout: 10_000,
            maxBuffer: 64 * 1024,
          }).catch(() => {});
        }
      }
      if (isPiEngine(agentId)) {
        const piSessionDir = path.join(sessionsDirForAgent(agentId), ".pi-sessions");
        const remoteFile = String(existingRec?.remoteSessionId || "").trim();
        if (remoteFile && remoteFile.endsWith(".jsonl")) {
          const resolvedRemote = path.resolve(remoteFile);
          const resolvedRoot = path.resolve(piSessionDir);
          if (resolvedRemote.startsWith(resolvedRoot + path.sep)) {
            await fs.rm(resolvedRemote, {force: true}).catch(() => {});
          }
        }
        const safeSid = String(params.sessionId || "").replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 64);
        if (safeSid) {
          await fs.rm(path.join(piAgentDirForAgent(agentId), ".galiais-sessions", safeSid), {recursive: true, force: true}).catch(() => {});
        }
      }
      if (isOpenCodeEngine(agentId) || agentId === "opencode") {
        const agentHome = homeForAgent(agentId);
        const configuredConfigHome = agentHome === HOME ? expandHomePath(configuredEnv("XDG_CONFIG_HOME")) : "";
        const configHome = configuredConfigHome
          ? (path.isAbsolute(configuredConfigHome) ? configuredConfigHome : path.resolve(agentHome, configuredConfigHome))
          : path.join(agentHome, ".config");
        const safeSid = String(params.sessionId || "").replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 80);
        if (safeSid) {
          await fs.rm(path.join(configHome, "opencode", "galiais-workdir", `${safeSid}.md`), {force: true}).catch(() => {});
        }
        const remoteSid = String(existingRec?.remoteSessionId || "").trim();
        if (!openCodeDeletedLive && remoteSid && /^[a-zA-Z0-9._:-]{4,160}$/.test(remoteSid)) {
          const dbFile = openCodeDatabaseForAgent(agentId);
          if (dbFile && existsSync(dbFile)) {
            try {
              const {DatabaseSync} = await import("node:sqlite");
              const db = new DatabaseSync(dbFile);
              try {
                db.exec("PRAGMA busy_timeout = 5000");
                db.exec("PRAGMA foreign_keys = ON");
                try { db.prepare("DELETE FROM session_part WHERE session_id = ?").run(remoteSid); } catch {}
                try { db.prepare("DELETE FROM session_message WHERE session_id = ?").run(remoteSid); } catch {}
                try { db.prepare("DELETE FROM session_v2 WHERE id = ?").run(remoteSid); } catch {}
              } finally {
                db.close();
              }
            } catch {}
          }
        }
      }
      if (isOmpEngine(agentId) && existingRec?.remoteSessionId) {
        const remoteSid = String(existingRec.remoteSessionId).trim();
        if (/^[a-zA-Z0-9._-]{4,128}$/.test(remoteSid)) {
          const ompDir = ompAgentDirectoryForAgent(agentId);
          const sessionsRoot = path.join(ompDir, "sessions");
          const projectDirs = await fs.readdir(sessionsRoot, {withFileTypes: true}).catch(() => []);
          for (const dir of projectDirs) {
            if (!dir.isDirectory()) continue;
            const pDir = path.join(sessionsRoot, dir.name);
            const entries = await fs.readdir(pDir, {withFileTypes: true}).catch(() => []);
            for (const entry of entries) {
              if (!entry.isFile() || !entry.name.endsWith(".jsonl")) continue;
              const base = entry.name.slice(0, -".jsonl".length);
              if (base === remoteSid || base.endsWith(`_${remoteSid}`)) {
                await fs.rm(path.join(pDir, entry.name), {force: true}).catch(() => {});
                await fs.rm(path.join(pDir, base), {recursive: true, force: true}).catch(() => {});
              }
            }
          }
          const handlesFile = path.join(ompDir, "acp-session-handles.json");
          const handles = await fs.readFile(handlesFile, "utf8").then(JSON.parse).catch(() => null);
          if (handles && typeof handles === "object" && !Array.isArray(handles)) {
            let changed = false;
            for (const [hk, hv] of Object.entries(handles)) {
              const target = typeof hv === "string" ? hv : (hv?.sessionId || hv?.path || "");
              if (hk === remoteSid || String(target).includes(remoteSid)) {
                delete handles[hk];
                changed = true;
              }
            }
            if (changed) await writeJsonAtomic(handlesFile, handles).catch(() => {});
          }
        }
      }
      // 若该已卸载插件驱动目录下不再有任何残留会话文件，顺带回收空目录
      await fs.rmdir(path.join(SESSIONS_ROOT, agentId)).catch(() => {});
      return {ok: true};
    }

    case "sessions/archive": {
      const agentId = validateAgentId(params.agentId);
      const record = await loadStoredSession(agentId, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const key = `${agentId}:${record.id}`;
      if (params.archived !== false && activeTurns.has(key)) throw new Error("当前会话正在运行任务，请先停止后再归档");
      record.archived = params.archived !== false;
      record.updatedAt = Date.now();
      if (record.archived) stopSessionDriver(key);
      await saveSession(record);
      return {ok: true, archived: record.archived};
    }

    case "sessions/fork": {
      const agentId = validateAgentId(params.agentId);
      const source = await loadStoredSession(agentId, params.sessionId);
      if (!source) throw new Error("源会话不存在");
      const newId = randomUUID();
      const manifest = manifests.get(agentId);
      const isAgyFork = isAgyEngine(manifest || agentId);
      const hasTruncation = params.upToMessageId != null;
      let rawMsgs = Array.isArray(source.messages) ? source.messages : [];
      // sessions/syncAcp imports only an index. Recover visible messages from the exact native session.
      if (!hasTruncation && !rawMsgs.length && isAgyFork && source.remoteSessionId) {
        const native = await readAntigravityNativeTranscript(homeForAgent(agentId), source.remoteSessionId, {forSessionCopy:true});
        if (native?.sessionId === source.remoteSessionId) {
          rawMsgs = native.messages.map(m => ({id: randomUUID(), role: m.role === "assistant" ? "agent" : "user", text: m.text, ts: m.ts}));
        }
      }
      let end = rawMsgs.length;
      if (hasTruncation) {
        const idx = rawMsgs.findIndex(m => m?.id === params.upToMessageId && typeof params.upToMessageId === "string" && params.upToMessageId.trim());
        if (idx < 0 || (params.throughTurn === true && !isVisibleHubUserMessage(rawMsgs[idx])))
          throw new Error("历史节点未找到或已过期，请刷新后重试");
        end = idx + 1;
        if (params.throughTurn === true) {
          while (end < rawMsgs.length && !isVisibleHubUserMessage(rawMsgs[end])) end++;
        }
      }
      if (end === rawMsgs.length && activeTurns.has(`${agentId}:${source.id}`))
        throw new Error("请等待当前轮次结束");
      const clonedMsgs = rawMsgs.slice(0, end).map(m => ({...m}));
      const hasHistory = clonedMsgs.some(m => (m?.role === "user" || m?.role === "agent") && typeof m.text === "string" && m.text.trim());
      const firstUser = clonedMsgs.find(isVisibleHubUserMessage);
      const firstPromptPreview = firstUser?.text?.trim().split(/\r?\n/)[0].slice(0, 80) || (firstUser?.imageCount ? "[图片]" : "");
      const lastText = clonedMsgs.findLast(m => (m?.role === "user" || m?.role === "agent") && typeof m.text === "string" && m.text.trim());
      const baseSourceTitle = sessionTitle(source).trim().replace(/(?:（分支）| · 分支)$/, "").trimEnd();
      const defaultTitle = baseSourceTitle && baseSourceTitle !== "新会话" && baseSourceTitle !== "分支会话"
        ? baseSourceTitle.slice(0, 120).trimEnd().replace(/[\uD800-\uDBFF]$/, "")
        : firstPromptPreview || "新会话";
      let nativeForkRemoteId = null;
      let nativeForkMeta = null;
      const sourceUsesStreamJson = isAgyFork && source.launchOpts?.transport === "stream-json";
      const canNativeAcpFork = !hasTruncation && manifest?.protocol === "acp" && source.remoteSessionId
        && (!source.providerId || isUnifiedGatewayEngine(agentId));
      if (canNativeAcpFork) {
        const forkKey = `${agentId}:${newId}`;
        try {
          // 即使是 Antigravity Headless (stream-json) 会话，底层会话存储与 ACP 互通，统一借 ACP 原生 session/fork 完整克隆历史
          const forkLaunchOpts = sourceUsesStreamJson
            ? {...(source.launchOpts || {}), transport: "acp"}
            : (source.launchOpts || null);
          const forkProvider = params.provider || (source.providerId ? {id: source.providerId, models: source.model ? [source.model] : []} : null);
          const drv = await getDriver(manifest, source.cwd || path.join(HOME, "workspace"), forkProvider, newId, null, forkLaunchOpts);
          const servers = source.launchOpts?.remoteEndpointId ? [] : await mcpServersForSession(agentId, newId, source.cwd || path.join(HOME, "workspace"), source.allowDelegation === true);
          const extraDirs = Array.isArray(source.additionalDirectories) ? source.additionalDirectories : [];
          const forked = typeof drv.forkSession === "function"
            ? await drv.forkSession(source.remoteSessionId, source.cwd || path.join(HOME, "workspace"), servers, extraDirs)
            : null;
          if (forked?.sessionId && forked.sessionId !== source.remoteSessionId) {
            nativeForkRemoteId = forked.sessionId;
            nativeForkMeta = forked;
            const loadedModels = Array.isArray(forked?.models?.availableModels) ? forked.models.availableModels.length : 0;
            const loadedCfgModels = Array.isArray(forked?.configOptions)
              ? (forked.configOptions.find(opt => opt?.id === "model")?.options?.length || 0)
              : 0;
            const hasModelCatalog = loadedModels > 0 || loadedCfgModels > 0;
            drv._modelCatalogLoaded = hasModelCatalog;
            if (sourceUsesStreamJson || (isAgyFork && !hasModelCatalog)) {
              stopSessionDriver(forkKey);
            } else {
              // 留空 _attachedSessionId，使分支首次发言由 attachAcpSession 统一校验/同步模型、模式与推理强度
              drv._attachedSessionId = null;
            }
          } else {
            stopSessionDriver(forkKey);
          }
        } catch {
          stopSessionDriver(forkKey);
        }
      } else if (!hasTruncation && manifest?.protocol === "pi-rpc" && source.remoteSessionId) {
        const forkKey = `${agentId}:${newId}`;
        try {
          const forkProvider = params.provider || (source.providerId ? {id: source.providerId, model: source.model || null, models: source.model ? [source.model] : []} : null);
          const drv = await getDriver(manifest, source.cwd || path.join(HOME, "workspace"), forkProvider, newId, null, source.launchOpts || null);
          await drv.switchSession(source.remoteSessionId);
          const cloned = await drv.cloneSession();
          if (cloned?.sessionId && cloned.sessionId !== source.remoteSessionId && !cloned.cancelled) {
            nativeForkRemoteId = cloned.sessionId;
            nativeForkMeta = {
              models: {availableModels: drv.availableModels, currentModelId: drv.currentModelId()},
              configOptions: drv.getConfigOptions(),
            };
          } else {
            stopSessionDriver(forkKey);
          }
        } catch {
          stopSessionDriver(forkKey);
        }
      }
      if (!nativeForkRemoteId && source.remoteSessionId && !clonedMsgs.length)
        throw new Error("未能读取原会话内容，请同步历史后重试");
      const forkedAvailableModels = Array.isArray(nativeForkMeta?.models?.availableModels) && nativeForkMeta.models.availableModels.length > 0
        ? (isAgyFork ? groupAgyModelsList(nativeForkMeta.models.availableModels) : nativeForkMeta.models.availableModels)
        : source.availableModels;
      const forkedAvailableModes = Array.isArray(nativeForkMeta?.modes?.availableModes) && nativeForkMeta.modes.availableModes.length > 0
        ? nativeForkMeta.modes.availableModes
        : source.availableModes;
      const forkedConfigOptions = Array.isArray(nativeForkMeta?.configOptions) && nativeForkMeta.configOptions.length > 0
        ? nativeForkMeta.configOptions
        : source.configOptions;
      const cloned = {
        agentId, id: newId, driverName: source.driverName,
        cwd: source.cwd, providerId: source.providerId, model: source.model,
        defaultModel: source.defaultModel, mode: source.mode, effort: source.effort,
        launchOpts: source.launchOpts ? {...source.launchOpts} : null,
        allowDelegation: source.allowDelegation,
        accountKey: source.accountKey, accountRtHash: source.accountRtHash, accountCredHash: source.accountCredHash,
        remoteSessionId: nativeForkRemoteId,
        preview: lastText?.text.trim().slice(0, 120) || firstPromptPreview,
        archived: false,
        title: (typeof params.title === "string" && params.title.trim())
          ? params.title.trim().slice(0, 120)
          : defaultTitle,
        nativeTitle: null,
        firstPromptPreview,
        updatedAt: Date.now(),
        messages: clonedMsgs,
        pendingContextBridge: nativeForkRemoteId ? false : hasHistory,
        additionalDirectories: Array.isArray(source.additionalDirectories) ? [...source.additionalDirectories] : [],
        availableModels: forkedAvailableModels,
        availableModes: forkedAvailableModes,
        configOptions: forkedConfigOptions,
      };
      try {
        await saveSession(cloned);
      } catch (error) {
        stopSessionDriver(`${agentId}:${newId}`);
        throw error;
      }
      const {messages: _omittedMessages, ...clonedMeta} = cloned;
      return {
        session: {
          ...clonedMeta,
          title: sessionTitle(cloned),
          messageCount: clonedMsgs.length,
          sessionLink: buildSessionLink(agentId, newId),
          shortLink: buildShortSessionLink(agentId, newId),
        },
        nativeForked: Boolean(nativeForkRemoteId),
      };
    }

    case "sessions/addDir": {
      const agentId = validateAgentId(params.agentId);
      const record = await loadStoredSession(agentId, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const key = `${agentId}:${record.id}`;
      if (activeTurns.has(key)) throw new Error("请先等待本轮结束后再附加工作区目录");
      const rawDir = String(params.dir || "").trim();
      if (!rawDir || !path.isAbsolute(rawDir)) throw new Error("附加目录必须是绝对路径");
      const resolved = await fs.realpath(rawDir);
      if (!(await fs.stat(resolved)).isDirectory()) throw new Error("附加目录不存在");
      const prev = Array.isArray(record.additionalDirectories) ? record.additionalDirectories : [];
      record.additionalDirectories = [...new Set([...prev, resolved])].slice(0, 16);
      record.updatedAt = Date.now();
      stopSessionDriver(key);
      await saveSession(record);
      return {ok: true, additionalDirectories: record.additionalDirectories};
    }

    case "sessions/syncAcp": {
      const agentId = validateAgentId(params.agentId || "antigravity");
      const m = requireManifest(agentId);
      if (m.protocol !== "acp") return {imported: 0, total: 0};
      const cwd = params.cwd || path.join(HOME, "workspace");
      const probeKey = `${agentId}:__sync_acp__`;
      const drv = await getDriver(m, cwd, null, "__sync_acp__", null, null);
      try {
        const existing = await listStoredSessions(agentId);
        const knownRemote = new Map(existing.map(s => [s.remoteSessionId, s.id]));
        let imported = 0;
        let total = 0;
        for await (const item of nativeSessions(drv, params.cwd || null)) {
          total++;
          const rId = String(item?.sessionId || item?.id || "").trim();
          if (!rId) continue;
          if (knownRemote.has(rId)) {
            await adoptNativeTitle(agentId, knownRemote.get(rId), rId, nativeTitleOf(item));
            continue;
          }
          const localId = randomUUID();
          const rec = {
            agentId,
            driverName: m.name || agentId,
            id: localId,
            remoteSessionId: rId,
            title: null,
            nativeTitle: nativeTitleOf(item),
            firstPromptPreview: typeof item?.preview === "string" ? item.preview.trim().split(/\r?\n/)[0].slice(0, 80) : "",
            preview: String(item?.preview || item?.summary || "").slice(0, 140),
            cwd: item?.cwd || cwd,
            updatedAt: Number(item?.updatedAt || item?.lastModified || Date.now()),
            model: item?.model || null,
            mode: item?.mode || null,
            providerId: null,
            messages: [],
            additionalDirectories: [],
          };
          sessions.set(`${agentId}:${localId}`, rec);
          await saveSession(rec);
          knownRemote.set(rId, localId);
          imported++;
        }
        return {imported, total};
      } finally {
        stopSessionDriver(probeKey);
      }
    }

    case "agy/changelog": {
      const bin = antigravityInstallation.binary;
      const env = baseEnv(manifests.get("antigravity") || null, null);
      const {stdout, stderr} = await execFileAsync(bin, ["-p", "/changelog", "--output-format", "text"], {env, timeout: 20_000, maxBuffer: 512 * 1024})
        .catch(e => ({stdout: e.stdout || "", stderr: e.stderr || e.message}));
      return {text: String(stdout || stderr || "").trim().slice(0, 64_000), version: antigravityInstallation.version};
    }

    case "agy/doctor": {
      const bin = antigravityInstallation.binary;
      const env = baseEnv(manifests.get("antigravity") || null, null);
      const runSub = async (args) => {
        try {
          const {stdout, stderr} = await execFileAsync(bin, args, {env, timeout: 15_000, maxBuffer: 256 * 1024});
          return {ok: true, out: String(stdout || stderr || "").trim()};
        } catch (err) {
          return {ok: false, out: String(err?.stdout || err?.stderr || err?.message || err).trim()};
        }
      };
      const [ver, auth, mcp, plugins, agents, convs] = await Promise.all([
        runSub(["--version"]),
        queryAuthStatus("antigravity").catch(e => ({loggedIn: false, authMethod: "error", raw: e.message})),
        runSub(["mcp", "list"]),
        runSub(["plugin", "list", "--json"]),
        runSub(["agents"]),
        runSub(["conversations", "list", "--limit", "10"]),
      ]);
      return {
        ok: ver.ok,
        version: antigravityInstallation.version,
        binary: bin,
        auth,
        mcpOutput: mcp.out,
        pluginsOutput: plugins.out,
        agentsOutput: agents.out,
        conversationsOutput: convs.out,
        versionOutput: ver.out,
      };
    }

    case "agy/authLogout": {
      const m = manifests.get("antigravity");
      if (m) {
        const probeKey = "antigravity:__logout__";
        try {
          const drv = await getDriver(m, path.join(HOME, "workspace"), null, "__logout__", null, null);
          await drv.logout().catch(() => {});
        } catch {} finally {
          stopSessionDriver(probeKey);
        }
      }
      return await logoutAuth("antigravity");
    }

    case "agy/authenticate": {
      const allowed = new Set(["oauth-personal", "oauth-business", "gemini-api-key", "agent-platform"]);
      const methodId = String(params?.methodId || "").trim();
      if (!allowed.has(methodId)) throw new Error(`不支持的 Antigravity 认证方式：${methodId}`);
      const m = requireManifest("antigravity");
      const probeKey = "antigravity:__auth_method__";
      const drv = await getDriver(m, path.join(HOME, "workspace"), null, "__auth_method__", params?.apiKey || null, null);
      try {
        await drv.start();
        const result = await drv.authenticate(methodId);
        const pool = accountPoolStore.reconcileAgent("antigravity");
        invalidateAgyQuotaCache({clearLsEndpoints: true});
        await syncOfficialSessionsAfterAccountChange("antigravity", {
          activeKey: pool?.activeKey || null,
          tier: pool?.live?.tier || null,
          reason: "authenticate",
        }).catch(() => {});
        return {ok: true, methodId, authMethods: drv.authMethods || [], result: result ?? {}};
      } finally {
        stopSessionDriver(probeKey);
      }
    }

    case "sessions/setModel": {
      const m = requireManifest(params.agentId, "切换模型");
      const record = await loadStoredSession(m.id, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const previousModel = record.model;
      const previousConfigOptions = record.configOptions;
      const previousEffort = record.effort;
      const rawSelected = params.model || (m.protocol === "acp" ? record.defaultModel : null);
      if (m.protocol === "acp" && !rawSelected) throw new Error("此会话未记录默认模型，请选择具体模型");
      const isAgyM = isAgyEngine(m);
      const normalizedModel = isAgyM && !record.providerId && rawSelected ? splitAgyModelEffort(rawSelected).baseId : toAppModel(m.id, record.providerId, rawSelected);
      const concreteModel = isAgyM && !record.providerId && normalizedModel
        ? (resolveAgyConcreteModel(normalizedModel, record.effort, null, record.availableModels) || normalizedModel)
        : normalizedModel;
      const wireModel = toWireModel(m.id, record.providerId, concreteModel);
      let appliedLive = false;
      if (m.protocol === "pi-rpc" && concreteModel) {
        const drv = drivers.get(`${m.id}:${record.id}`);
        if (drv && !drv.closed && typeof drv.setModel === "function") {
          const setRes = await drv.setModel(record.id, concreteModel).catch(() => null);
          if (setRes) appliedLive = true;
        }
      } else if (m.protocol === "acp" && record.remoteSessionId && wireModel) {
        const drv = drivers.get(`${m.id}:${record.id}`);
        if (drv && !drv.closed && drv._attachedSessionId === record.remoteSessionId && typeof drv.setModel === "function") {
          let setErr = null;
          const setOk = await drv.setModel(record.remoteSessionId, wireModel).then(() => true, (err) => { setErr = err; return false; });
          if (setErr?.code === -32002) {
            drv._attachedSessionId = null;
          } else if (setOk) {
            appliedLive = true;
          } else if (typeof drv.setConfigOption === "function") {
            const fallbackVal = isAgyM ? normalizedModel : wireModel;
            const cfgRes = await drv.setConfigOption(record.remoteSessionId, "model", fallbackVal).catch((err) => {
              if (err?.code === -32002) drv._attachedSessionId = null;
              return null;
            });
            if (cfgRes) {
              if (Array.isArray(cfgRes.configOptions)) {
                record.configOptions = normalizeConfigOptionsForAgent(m.id, record.providerId, cfgRes.configOptions).configOptions;
              }
              appliedLive = true;
            }
          }
        }
      }
      record.model = normalizedModel;
      if (isAgyM && !record.providerId) {
        const curIdentity = getOfficialAccountIdentity("antigravity");
        if (curIdentity?.activeKey) record.accountKey = curIdentity.activeKey;
        if (curIdentity?.rtHash) record.accountRtHash = curIdentity.rtHash;
        if (curIdentity?.credHash) record.accountCredHash = curIdentity.credHash;
        if (params.model && normalizedModel && /orchestrator/i.test(String(record.defaultModel || ""))) {
          record.defaultModel = normalizedModel;
        }
        delete record.accountSyncRequired;
      }
      if (record.providerId && normalizedModel !== previousModel) record.effort = null;
      if (Array.isArray(record.configOptions) && record.configOptions.length && normalizedModel) {
        const concreteSplit = isAgyM && !record.providerId ? splitAgyModelEffort(concreteModel) : {baseId: normalizedModel, effort: null};
        record.configOptions = updateConfigOptionValues(record.configOptions, {
          model: concreteSplit.baseId || normalizedModel,
          ...(concreteSplit.effort ? {thought_level: concreteSplit.effort} : {}),
        });
      }
      if (m.protocol === "acp" && normalizedModel && normalizedModel !== previousModel) {
        if (appliedLive) delete record._pendingModelSync;
        else if (normalizedModel !== previousModel || isAgyM) record._pendingModelSync = true;
      }
      try { await saveSession(record); } catch (error) { record.model = previousModel; record.effort = previousEffort; record.configOptions = previousConfigOptions; stopSessionDriver(`${m.id}:${record.id}`); throw error; }
      return {ok: true, model: record.model, effort: record.effort};
    }

    case "sessions/setMode": {
      const m = requireManifest(params.agentId, "切换会话模式");
      const record = await loadStoredSession(m.id, params.sessionId);
      if (!record) throw new Error("会话不存在");
      if (record.botSession && isUnifiedGatewayEngine(m) && activeTurns.has(`${m.id}:${record.id}`)) {
        throw new Error("Bot 正在执行，请等待本轮结束后再切换权限");
      }
      const previousMode = record.mode, previousConfigOptions = record.configOptions, previousLaunchOpts = record.launchOpts;
      const previousBypass = record.bypassPermissions, previousPending = record._pendingModeSync;
      const nextMode = params.mode || null, isAgyM = isAgyEngine(m);
      const modeAdvertised = isAgyM || (manifests.get(m.id)?.capabilities?.modes !== false
        && (!Array.isArray(record.availableModes) || record.availableModes.some(mode => mode?.id === nextMode)));
      if (nextMode !== "bypass" && nextMode && !modeAdvertised) throw new Error(`此 Agent 不支持会话模式：${nextMode}`);
      const knownModes = availableModesForManifest(m, record.availableModes, record.configOptions);
      const useAcpModeWire = m.protocol === "acp" && record.launchOpts?.transport !== "stream-json" && !record.providerId;
      const effectiveMode = (nextMode !== "bypass" && nextMode && useAcpModeWire)
        ? resolveAcpWireMode(m.id, nextMode, knownModes, isAgyEngine, knownModes.length === 0) : nextMode;
      const trans = resolveSetModeTransition({isAgy: isAgyM, protocol: m.protocol, previousMode, previousBypass: effectiveSessionBypass(record), nextMode, effectiveMode, readOnly: Boolean(record.launchOpts?.readOnly), botSession: Boolean(record.botSession)});
      let appliedLive = false;
      if (trans.shouldRestartDriver) {
        record.launchOpts = {...(record.launchOpts || {}), bypassPermissions: trans.wantBypass};
        record.bypassPermissions = trans.wantBypass;
        stopSessionDriver(`${m.id}:${record.id}`);
      } else if (m.protocol === "acp" && record.remoteSessionId && effectiveMode && !trans.wantBypass && modeAdvertised) {
        const drv = drivers.get(`${m.id}:${record.id}`);
        if (drv && !drv.closed && drv._attachedSessionId === record.remoteSessionId && typeof drv.setMode === "function") {
          try { await applyAcpMode(drv, record.remoteSessionId, effectiveMode, record.modeViaConfig); appliedLive = true; }
          catch (modeErr) { if (modeErr?.code === -32002) drv._attachedSessionId = null; else throw modeErr; }
        }
      }
      record.mode = trans.storedMode;
      if (effectiveMode && !trans.wantBypass && Array.isArray(record.configOptions) && record.configOptions.length) {
        record.configOptions = updateConfigOptionValues(record.configOptions, {mode: effectiveMode});
      }
      if (trans.shouldSetPendingModeSync) { if (appliedLive) delete record._pendingModeSync; else record._pendingModeSync = true; }
      else if (trans.wantBypass) delete record._pendingModeSync;
      try { await saveSession(record); } catch (error) {
        Object.assign(record, {mode: previousMode, configOptions: previousConfigOptions,
          launchOpts: previousLaunchOpts, bypassPermissions: previousBypass, _pendingModeSync: previousPending});
        stopSessionDriver(`${m.id}:${record.id}`);
        throw error;
      }
      return {ok: true, mode: record.mode, configOptions: record.configOptions, bypassPermissions: record.bypassPermissions === true};
    }

    case "sessions/setBypass": {
      const m = requireManifest(params.agentId, "切换执行权限");
      const record = await loadStoredSession(m.id, params.sessionId);
      if (!record) throw new Error("会话不存在");
      // The driver restarts to apply launch flags; never abort a working turn.
      if (activeTurns.has(`${m.id}:${record.id}`)) throw new Error("会话正在执行，请等待本轮结束后再切换执行权限");
      const enabled = params.enabled === true;
      if (enabled && (record.launchOpts?.readOnly || (record.botSession && record.mode === "plan"))) throw new Error("只读会话禁止启用全自动放行模式");
      const previousLaunchOpts = record.launchOpts, previousBypass = record.bypassPermissions, previousMode = record.mode;
      const previous = effectiveSessionBypass(record);
      record.launchOpts = {...(record.launchOpts || {}), bypassPermissions: enabled};
      record.bypassPermissions = enabled;
      if (isAgyEngine(m)) record.mode = enabled ? "bypass" : (record.mode === "bypass" ? "default" : record.mode);
      if (m.protocol === "acp" && enabled !== previous) stopSessionDriver(`${m.id}:${record.id}`);
      try { await saveSession(record); } catch (error) {
        Object.assign(record, {launchOpts: previousLaunchOpts, bypassPermissions: previousBypass, mode: previousMode});
        throw error;
      }
      return {ok: true, bypassPermissions: enabled, mode: record.mode};
    }

    case "sessions/setConfigOption": {
      const m = requireManifest(params.agentId, "更新配置项");
      const record = await loadStoredSession(m.id, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const configId = String(params.configId || "").trim();
      const value = String(params.value || "").trim();
      if (configId === "thought_level" && params.value == null && record.providerId) {
        record.effort = null;
        record.configOptions = updateConfigOptionValues(record.configOptions || [], {[configId]: ""});
        await saveSession(record);
        return {ok: true, configOptions: record.configOptions};
      }
      if (!configId || !value) throw new Error("配置参数不能为空");
      if (configId === "mode" && isUnifiedGatewayEngine(m)) {
        return dispatchRequest("sessions/setMode", {agentId: m.id, sessionId: record.id, mode: value});
      }
      let updatedOptions = record.configOptions || [];
      let appliedLive = false;
      if (m.protocol === "pi-rpc") {
        const drv = drivers.get(`${m.id}:${record.id}`);
        if (drv && !drv.closed && typeof drv.setConfigOption === "function") {
          const res = await drv.setConfigOption(record.id, configId, value).catch(() => null);
          if (res) {
            if (Array.isArray(res.configOptions)) updatedOptions = res.configOptions;
            appliedLive = true;
          }
        }
      } else if (m.protocol === "acp" && record.remoteSessionId) {
        const drv = drivers.get(`${m.id}:${record.id}`);
        if (drv && !drv.closed && drv._attachedSessionId === record.remoteSessionId && typeof drv.setConfigOption === "function") {
          let cfgErr = null;
          const acpConfigId = record.acpConfigAliases?.[configId] || configId;
          const wireValue = configId === "model" ? toWireModel(m.id, record.providerId, value) : value;
          const res = await drv.setConfigOption(record.remoteSessionId, acpConfigId, wireValue).catch((err) => { cfgErr = err; return null; });
          if (cfgErr?.code === -32002) {
            drv._attachedSessionId = null;
          } else {
            if (Array.isArray(res?.configOptions)) {
              const normalized = normalizeConfigOptionsForAgent(m.id, record.providerId, res.configOptions);
              updatedOptions = normalized.configOptions;
              if (Object.keys(normalized.aliases).length) record.acpConfigAliases = normalized.aliases;
            } else {
              updatedOptions = updateConfigOptionValues(updatedOptions, {[configId]: value});
            }
            // 仅当 setConfigOption 失败或返回配置未确认目标 thought_level/model 时才回退补发 setModel，避免 agy 重复切换同一模型两次
            const confirmedThought = Array.isArray(res?.configOptions)
              ? thoughtConfigOption(res.configOptions)?.currentValue
              : null;
            const confirmedModel = Array.isArray(res?.configOptions)
              ? toAppModel(m.id, record.providerId, res.configOptions.find(opt => opt?.id === "model")?.currentValue)
              : null;
            const expectedBaseModel = record.model ? splitAgyModelEffort(record.model).baseId : null;
            const thoughtAlreadyApplied = Boolean(res)
              && confirmedThought === value
              && (!confirmedModel || !expectedBaseModel || confirmedModel === expectedBaseModel);
            const isAgyCfg = isAgyEngine(m);
            if (isAgyCfg && configId === "thought_level" && record.model && typeof drv.setModel === "function" && !thoughtAlreadyApplied) {
              const concrete = resolveAgyConcreteModel(record.model, value, null, record.availableModels);
              const setOk = concrete ? await drv.setModel(record.remoteSessionId, concrete).then(() => true, (err) => {
                if (err?.code === -32002) drv._attachedSessionId = null;
                return false;
              }) : false;
              appliedLive = Boolean(res) || setOk;
            } else {
              appliedLive = Boolean(res);
            }
          }
        }
      }
      if (!appliedLive) {
        updatedOptions = updateConfigOptionValues(updatedOptions, {[configId]: value});
      }
      record.configOptions = updatedOptions;
      if (configId === "thought_level") {
        record.effort = value;
        if (m.protocol === "acp") {
          if (appliedLive) delete record._pendingEffortSync;
          else {
            record._pendingEffortSync = true;
            if (isAgyEngine(m) && record.model) record._pendingModelSync = true;
          }
        }
      }
      if (configId === "model") {
        record.model = isAgyEngine(m) && !record.providerId ? (splitAgyModelEffort(value).baseId || value) : value;
        if (m.protocol === "acp") {
          if (appliedLive) delete record._pendingModelSync;
          else record._pendingModelSync = true;
        }
      }
      await saveSession(record);
      return {ok: true, configOptions: updatedOptions};
    }

    case "agy/usage": {
      const agyPool = accountPoolStore.reconcileAgent("antigravity");
      const agyActive = agyPool.accounts.find(a => a.key === agyPool.activeKey) || null;
      const agyKey = agyActive?.key || "";
      const agyHash = agyPool.live?.credHash || "";
      const agyEmail = agyActive?.email || agyPool.live?.email || "";
      const cliQuota = await fetchCachedAgyLiveQuota({
        force: params?.force === true,
        accountKey: agyKey,
        credHash: agyHash,
        email: agyEmail,
      });
      const quota = (cliQuota && Array.isArray(cliQuota.windows) && cliQuota.windows.length > 0)
        ? cliQuota
        : (await agyHiddenRouter.fetchLiveQuotaFromLs({expectedEmail: agyEmail}).catch(() => null)) || cliQuota;
      return {quota: quota || null};
    }
    case "agy/catalog":
      return await queryAgyCatalog(params.apiKey || null);
    case "agents/catalog":
      return await queryAgentCatalog(params.agentId || "", params.apiKey || null);
    case "agy/plugins":
      return await handleAgyPlugins(params);
    case "agy/mcp":
      return await handleAgyMcp(params);
    case "claude/plugins":
      return await handleClaudePlugins(params);
    case "pi/packages":
      return await handlePiPackages(params);
    case "pi/settings":
      return await handlePiSettings(params);
    case "pi/auth":
      return await handlePiAuth(params);
    case "sessions/bash": {
      const agentId = validateAgentId(params.agentId);
      const sessionId = String(params.sessionId || "").trim();
      const command = String(params.command || "").trim();
      if (!sessionId || !command) throw new Error("缺少 sessionId 或命令");
      const manifest = manifests.get(agentId);
      if (!manifest || manifest.protocol !== "pi-rpc") {
        throw new Error("当前 Agent 不支持 sessions/bash");
      }
      const record = await loadStoredSession(agentId, sessionId);
      if (!record) throw new Error("会话不存在");
      const drv = await getDriver(
        manifest,
        record.cwd || path.join(HOME, "workspace"),
        params.provider || (record.providerId ? {id: record.providerId, model: record.model || null} : null),
        sessionId,
        params.apiKey || null,
        record.launchOpts || null,
      );
      if (record.remoteSessionId && drv.sessionFile !== record.remoteSessionId) {
        await drv.switchSession(record.remoteSessionId).catch(() => {});
      }
      const res = await drv.runBash(command, {excludeFromContext: params.excludeFromContext === true});
      return {
        ok: true,
        output: String(res?.output || ""),
        exitCode: typeof res?.exitCode === "number" ? res.exitCode : 0,
        cancelled: Boolean(res?.cancelled),
        truncated: Boolean(res?.truncated),
      };
    }
    case "agents/ecosystem": {
      const targetId = String(params?.agentId || "").trim();
      const targetCwd = String(params?.cwd || "").trim();
      return await extSync.inspectAgentEcosystem({
        agentId: targetId,
        cwd: targetCwd,
        home: homeForAgent(targetId),
      });
    }
    case "agy/artifacts":
      return await listAgyArtifacts();
    case "usage/summary":
      return await usageLedger.queryUsageSummary(params);
    case "usage/exportCsv":
      return await usageLedger.exportUsageCsv(params);
    case "usage/record":
      await usageLedger.recordUsageEvent(params);
      return {ok: true};
    case "usage/clear":
      return await usageLedger.clearUsageLedger(params);
    case "sessions/telemetry": {
      const agentId = String(params.agentId || "").trim().toLowerCase();
      const sessionId = String(params.sessionId || "").trim();
      if (!agentId || !sessionId) throw new Error("缺少 agentId 或 sessionId");
      const isHubStored = isAgyEngine(agentId) || isPiEngine(agentId) || isOpenCodeEngine(agentId) || isOmpEngine(agentId);
      const localRecord = isHubStored
        ? await loadStoredSession(agentId, sessionId).catch(() => null)
        : {id: sessionId, model: params.model || "", providerId: params.providerId || null};
      const reconciled = await reconcileSessionTelemetryToLedger({
        agentId,
        sessionId: localRecord?.id || sessionId,
        remoteSessionId: localRecord?.remoteSessionId || sessionId,
        localRecord,
        home: isHubStored ? homeForAgent(agentId) : HOME,
        recordUsageEvent: params.reconcile !== false ? usageLedger.recordUsageEvent : null,
      }).catch(() => null);
      let telemetry = reconciled?.telemetry || null;
      if (telemetry?.rateLimits) {
        const normQuota = normalizeRateLimitWindow(telemetry.rateLimits, `${agentId}-telemetry`);
        if (normQuota) accountPoolStore.saveQuotaSnapshot(agentId, normQuota);
      }
      if (!telemetry || !telemetry.contextUsed) {
        const ledgerSum = await usageLedger.queryUsageSummary({period: "all", view: "sessions", sessionId}).catch(() => null);
        const sessRow = Array.isArray(ledgerSum?.bySession) ? ledgerSum.bySession.find(s => s?.id === sessionId) : null;
        if (sessRow && sessRow.maxContextUsed > 0) {
          telemetry = {
            agentId,
            sessionId,
            model: params.model || (Array.isArray(sessRow.models) ? sessRow.models[0] : "") || "",
            contextUsed: sessRow.maxContextUsed,
            contextWindow: sessRow.contextWindow || inferModelContextWindow(params.model || "", Boolean(params.providerId)),
            totalInputTokens: sessRow.inputTokens || 0,
            totalOutputTokens: sessRow.outputTokens || 0,
            cachedInputTokens: sessRow.cacheReadTokens || 0,
            cacheWriteTokens: sessRow.cacheWriteTokens || 0,
            reasoningTokens: sessRow.reasoningTokens || 0,
            totalTokens: sessRow.totalTokens || 0,
            stepCount: sessRow.requests || 0,
          };
        }
      }
      return {telemetry: telemetry || null};
    }
    case "accounts/list": {
      if (params?.agentId) {
        return {pool: accountPoolStore.reconcileAgent(params.agentId)};
      }
      return {pools: accountPoolStore.listAll()};
    }
    case "accounts/prepareAdd": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      stopDriver(targetAgent);
      const pool = accountPoolStore.prepareAdd(targetAgent, params);
      if (targetAgent === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
      notify("accounts/changed", {agentId: targetAgent, activeKey: pool.activeKey || null, t: Date.now()});
      return {pool};
    }
    case "accounts/completeAdd": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      const res = accountPoolStore.completeAdd(targetAgent, params);
      if (res?.ok) {
        stopDriver(targetAgent);
        if (targetAgent === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
        const syncSummary = await syncOfficialSessionsAfterAccountChange(targetAgent, {
          activeKey: res.key || res.pool?.activeKey || null,
          tier: res.pool?.live?.tier || null,
          reason: "complete_add",
        }).catch(() => null);
        if (syncSummary) res.modelSync = syncSummary;
      }
      return res;
    }
    case "accounts/saveCurrent": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      const res = accountPoolStore.saveCurrentSnapshot(targetAgent, params || {});
      if (res?.ok) {
        notify("accounts/changed", {agentId: targetAgent, activeKey: res.key || res.pool?.activeKey || null, switched: false, t: Date.now()});
      }
      return res;
    }
    case "accounts/rollbackAdd": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      stopDriver(targetAgent);
      const res = accountPoolStore.rollbackAdd(targetAgent);
      if (targetAgent === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
      const syncSummary = await syncOfficialSessionsAfterAccountChange(targetAgent, {
        activeKey: res.pool?.activeKey || null,
        tier: res.pool?.live?.tier || null,
        reason: "rollback_add",
      }).catch(() => null);
      if (syncSummary) res.modelSync = syncSummary;
      return res;
    }
    case "accounts/restoreBackup": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      if ([...activeTurns.keys()].some(k => k.startsWith(`${targetAgent}:`))) {
        throw new Error("当前 Agent 有正在执行的会话，请先等待完成或停止后再恢复凭据");
      }
      const res = accountPoolStore.restoreLastBackup(targetAgent);
      stopDriver(targetAgent);
      if (targetAgent === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
      const syncSummary = await syncOfficialSessionsAfterAccountChange(targetAgent, {
        activeKey: res.pool?.activeKey || null,
        tier: res.pool?.live?.tier || null,
        reason: "restore_backup",
      }).catch(() => null);
      if (syncSummary) res.modelSync = syncSummary;
      return res;
    }
    case "accounts/switch": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      if ([...activeTurns.keys()].some(k => k.startsWith(`${targetAgent}:`))) {
        throw new Error("当前 Agent 有正在执行的会话，请先等待完成或停止后再切换账号");
      }
      const beforeIdentity = getOfficialAccountIdentity(targetAgent);
      const res = accountPoolStore.switchAccount(targetAgent, params.key);
      const sameActiveSlot = Boolean(
        beforeIdentity?.activeKey && res?.activeKey &&
        String(beforeIdentity.activeKey).toLowerCase() === String(res.activeKey).toLowerCase(),
      );
      if (!sameActiveSlot) {
        stopDriver(targetAgent);
        if (targetAgent === "antigravity") {
          invalidateAgyQuotaCache({clearLsEndpoints: true});
        }
        const syncSummary = await syncOfficialSessionsAfterAccountChange(targetAgent, {
          activeKey: res.activeKey || null,
          tier: res.pool?.live?.tier || null,
          reason: "switch",
        }).catch(() => null);
        if (syncSummary) res.modelSync = syncSummary;
      } else {
        notify("accounts/changed", {agentId: targetAgent, activeKey: res.activeKey || null, switched: false, t: Date.now()});
      }
      return res;
    }
    case "accounts/switchNext": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      if ([...activeTurns.keys()].some(k => k.startsWith(`${targetAgent}:`))) {
        throw new Error("当前 Agent 有正在执行的会话，请先等待完成或停止后再轮换账号");
      }
      const res = accountPoolStore.switchToNextAvailable(targetAgent, params || {});
      stopDriver(targetAgent);
      if (targetAgent === "antigravity") {
        invalidateAgyQuotaCache({clearLsEndpoints: true});
      }
      const syncSummary = await syncOfficialSessionsAfterAccountChange(targetAgent, {
        activeKey: res.activeKey || null,
        tier: res.pool?.live?.tier || null,
        reason: "switch_next",
      }).catch(() => null);
      if (syncSummary) res.modelSync = syncSummary;
      return res;
    }
    case "accounts/update": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      const pool = accountPoolStore.updateAccount(targetAgent, params.key, params);
      notify("accounts/changed", {agentId: targetAgent, activeKey: pool.activeKey || null, switched: false, t: Date.now()});
      return {pool};
    }
    case "accounts/remove": {
      const targetAgent = String(params.agentId || "").trim().toLowerCase();
      const beforeIdentity = getOfficialAccountIdentity(targetAgent);
      const pool = accountPoolStore.removeAccount(targetAgent, params.key);
      const removedWasActive = Boolean(
        !pool.activeKey ||
        !beforeIdentity?.activeKey ||
        String(beforeIdentity.activeKey).toLowerCase() !== String(pool.activeKey).toLowerCase(),
      );
      if (removedWasActive) {
        stopDriver(targetAgent);
        if (targetAgent === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
        await syncOfficialSessionsAfterAccountChange(targetAgent, {
          activeKey: pool.activeKey || null,
          tier: pool.live?.tier || null,
          reason: "remove",
          skipCatalogProbe: !pool.live?.exists,
        }).catch(() => {});
      } else {
        notify("accounts/changed", {agentId: targetAgent, activeKey: pool.activeKey || null, switched: false, t: Date.now()});
      }
      return {pool};
    }
    case "accounts/exportBackup": {
      const backup = accountPoolStore.exportPoolBackup(params?.agentId || null);
      return {ok: true, backup, json: JSON.stringify(backup, null, 2)};
    }
    case "accounts/importBackup": {
      const res = accountPoolStore.importPoolBackup(params?.json ?? params?.backup ?? params?.raw, {
        agentId: params?.agentId || null,
        alias: params?.alias || "",
        note: params?.note || "",
        overwrite: params?.overwrite !== false,
        activate: params?.activate === true,
      });
      const affectedAgent = String(params?.agentId || res?.agentId || "").trim().toLowerCase();
      if (params?.activate === true && affectedAgent) {
        stopDriver(affectedAgent);
        if (affectedAgent === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
        const syncSummary = await syncOfficialSessionsAfterAccountChange(affectedAgent, {
          activeKey: res?.activeKey || res?.key || null,
          reason: "import_activate",
        }).catch(() => null);
        if (syncSummary) res.modelSync = syncSummary;
      } else {
        notify("accounts/changed", {agentId: affectedAgent || "all", activeKey: res?.activeKey || res?.key || null, switched: false, t: Date.now()});
      }
      return res;
    }
    case "accounts/quotaRefresh": {
      const targets = params?.agentId ? [String(params.agentId).toLowerCase()] : ["antigravity", "claude", "codex"];
      const fastMode = params?.fast === true;
      const forceLive = params?.force === true;
      const quotas = {};
      const now = Date.now();
      const allRecords = await usageLedger.readAllUsageRecords(now - 7 * 24 * 3600_000).catch(() => []);
      for (const ag of targets) {
        const pool = accountPoolStore.reconcileAgent(ag);
        const activeAcc = pool.accounts.find(a => a.key === pool.activeKey) || null;
        const startActiveKey = activeAcc?.key || "";
        const startCredHash = pool.live?.credHash || "";
        const startEmail = activeAcc?.email || pool.live?.email || "";
        const cachedValid = isQuotaSnapshotValidForAccount(activeAcc?.quota, {
          accountKey: startActiveKey,
          credHash: startCredHash,
          email: startEmail,
          requireCredMatch: ag === "antigravity",
        });
        let liveQuota = cachedValid ? activeAcc.quota : null;
        if (ag === "antigravity") {
          if (!startCredHash) {
            invalidateAgyQuotaCache({clearLsEndpoints: false});
            liveQuota = null;
          } else if (fastMode) {
            const cacheMatchesActive = Boolean(
              agyQuotaCache.quota &&
              Array.isArray(agyQuotaCache.quota.windows) &&
              agyQuotaCache.quota.windows.length > 0 &&
              agyQuotaCache.accountKey === startActiveKey &&
              agyQuotaCache.credHash === startCredHash,
            );
            if (cacheMatchesActive) {
              liveQuota = agyQuotaCache.quota;
            }
          } else {
            const fresh = await fetchCachedAgyLiveQuota({
              force: forceLive,
              accountKey: startActiveKey,
              credHash: startCredHash,
              email: startEmail,
            });
            if (fresh && Array.isArray(fresh.windows) && fresh.windows.length > 0) {
              liveQuota = fresh;
            } else {
              const lsQuota = await agyHiddenRouter.fetchLiveQuotaFromLs({expectedEmail: startEmail}).catch(() => null);
              if (lsQuota && isQuotaSnapshotValidForAccount(lsQuota, {accountKey: startActiveKey, credHash: startCredHash, email: startEmail})) {
                liveQuota = lsQuota;
              } else if (fresh) {
                liveQuota = fresh;
              }
            }
            if (!liveQuota?.tier) {
              const tierInfo = await fetchAntigravitySubscriptionTier({
                home: HOME,
                env: baseEnv(manifests.get("antigravity") || null, null),
                timeoutMs: 8_000,
              }).catch(() => null);
              const lsFallbackTier = !tierInfo?.tier
                ? (await agyHiddenRouter.fetchLiveQuotaFromLs({expectedEmail: startEmail}).catch(() => null))?.tier || agyHiddenRouter.lastDetectedTier || null
                : null;
              const resolvedTier = tierInfo?.tier || lsFallbackTier || null;
              if (resolvedTier) {
                liveQuota = {
                  ...(liveQuota || {source: "agy-tier-probe", updatedAt: new Date().toISOString()}),
                  tier: resolvedTier,
                };
              }
            }
          }
        }
        const fiveHourSince = now - 5 * 3600_000;
        let fiveHourTokens = 0, fiveHourReqs = 0, weeklyTokens = 0, weeklyReqs = 0;
        for (const r of allRecords) {
          if (r.agent !== ag || r.source !== "direct") continue;
          const tok = (r.in || 0) + (r.out || 0);
          weeklyTokens += tok;
          weeklyReqs++;
          if (r.t >= fiveHourSince) {
            fiveHourTokens += tok;
            fiveHourReqs++;
          }
        }
        const mergedQuota = {
          ...(liveQuota || {source: "ledger-window", updatedAt: new Date().toISOString()}),
          tier: normalizeAccountTier(ag, liveQuota?.tier) || activeAcc?.tier || pool.live?.tier || null,
          accountKey: startActiveKey || null,
          email: startEmail || null,
          credHash: startCredHash || null,
          fiveHourTokens,
          fiveHourRequests: fiveHourReqs,
          weeklyTokens,
          weeklyRequests: weeklyReqs,
        };
        if (!fastMode && startActiveKey && startCredHash) {
          // 落盘前再次核对当前活跃凭据未被并发切换，彻底防止账号 A 的在途结果覆盖账号 B 槽位
          const afterLive = inspectLiveAgentCredential(ag, HOME);
          if (afterLive.exists && afterLive.credHash === startCredHash) {
            accountPoolStore.saveQuotaSnapshot(ag, mergedQuota, startActiveKey, {expectedCredHash: startCredHash});
          }
        }
        quotas[ag] = mergedQuota;
      }
      return {quotas, pools: accountPoolStore.listAll(), fast: fastMode};
    }
    case "agyRouter/getConfig": {
      if (isHiddenRouterEnabled()) {
        await agyHiddenRouter.ensureStarted().catch(() => null);
      }
      return {
        config: agyHiddenRouter.getConfig(),
        recentRoutes: agyHiddenRouter.routeLedger.slice(0, 30),
      };
    }
    case "agyRouter/updateConfig": {
      const updated = agyHiddenRouter.updateConfig(params || {});
      if (updated.enabled) {
        await agyHiddenRouter.ensureStarted().catch(() => null);
      } else {
        await agyHiddenRouter.stop().catch(() => {});
      }
      stopDriver("antigravity");
      return {
        config: agyHiddenRouter.getConfig(),
        recentRoutes: agyHiddenRouter.routeLedger.slice(0, 30),
      };
    }
    case "latex/status":
      return await devTools.latexStatus();
    case "latex/compile":
      return await devTools.compileLatex(params);

    case "sessions/setProvider": {
      const record = await loadStoredSession(params.agentId, params.sessionId);
      if (!record) throw new Error("会话不存在");
      const key = `${params.agentId}:${record.id}`;
      if (activeTurns.has(key)) throw new Error("请先结束当前任务再切换服务商");
      const nextProvider = params.providerId || null;
      const changed = (record.providerId || null) !== nextProvider;
      const next = {...record, providerId: nextProvider, model: params.model === undefined ? record.model : params.model};
      if (nextProvider && (typeof next.model !== "string" || !next.model.trim())) throw new Error("请填写目标服务商的模型 ID");
      if (changed) {
        next.availableModels = [];
        next.configOptions = [];
        next.defaultModel = null;
        next.effort = null;
      }
      next._pendingModelSync = Boolean(next.model);
      await saveSession(next);
      stopSessionDriver(key);
      if (changed) sessionApiKeys.delete(key);
      return {ok: true, effort: next.effort || null};
    }

    default: {
      const opsHit = await getOpsRpcDispatcher()(method, params);
      if (opsHit.handled) return opsHit.value;
      if (method.startsWith("plugin.")) {
        const hit = await pluginKernel.invokeRpc(method, params);
        if (hit.handled) return hit.result;
      }
      const extHit = await handleExtendedHubRpc(method, params, {homeDir: HOME, trustedHost: true, isPersonTurnRunning: () => activeTurns.size > 0, getAdaptiveSnapshot: () => hubAdaptiveSampler?.policy?.snapshot?.() || null});
      if (extHit.handled) return extHit.result;
      throw new Error(`Agent Hub 未知方法：${method}`);
    }
  }
}

// Antigravity 实时配额缓存（按 accountKey + credHash + 代次严格隔离，切换账号/登出立即失效，绝不跨账号串额度）
const agyQuotaCache = {
  generation: 0,
  fetchedAt: 0,
  accountKey: "",
  credHash: "",
  quota: null,
  inFlight: null,
  inFlightGen: 0,
  inFlightKey: "",
  inFlightCredHash: "",
};
function getOfficialAccountIdentity(agentId) {
  const id = String(agentId || "").trim().toLowerCase();
  if (!["antigravity", "claude", "codex"].includes(id)) return null;
  try {
    const pool = accountPoolStore.reconcileAgent(id);
    return {
      activeKey: pool?.activeKey || null,
      email: pool?.live?.email || null,
      rtHash: pool?.live?.rtHash || null,
      credHash: pool?.live?.credHash || null,
      tier: pool?.live?.tier || null,
      exists: Boolean(pool?.live?.exists),
    };
  } catch {
    return null;
  }
}

function resolveDefaultAgyModelFromRaw(rawModels) {
  const nativeRaw = Array.isArray(rawModels) ? rawModels.filter(m => m && (m.modelId || m.id) && m.hiddenOfficial !== true) : [];
  if (!nativeRaw.length) return null;
  const preferredEntry = nativeRaw.find(m => !/orchestrator/i.test(String(m.modelId || m.id || ""))) || nativeRaw[0];
  const firstId = String(preferredEntry.modelId || preferredEntry.id || "").trim();
  const split = splitAgyModelEffort(firstId);
  const merged = mergeHiddenModelsIntoRawList(nativeRaw);
  const grouped = groupAgyModelsList(merged);
  const firstGroup = grouped.find(g => g.id === split.baseId) || grouped[0] || null;
  const defaultModel = split.baseId || firstGroup?.id || firstId;
  const defaultEffort = split.effort
    || (firstGroup?.efforts?.includes("high") ? "high" : firstGroup?.efforts?.[0] || null);
  return {
    defaultModel,
    defaultEffort,
    groupedModels: grouped,
    nativeModelIds: [...new Set(nativeRaw.map(m => splitAgyModelEffort(m.modelId || m.id).baseId).filter(Boolean))],
  };
}

export function reconcileSessionModelForActiveAccount(record, {identity, catalog = null, forceAdoptDefault = false} = {}) {
  if (!record || record.providerId || record.launchOpts?.remoteEndpointId) return null;
  const sameKey = Boolean(
    identity?.activeKey && record.accountKey &&
    String(identity.activeKey).toLowerCase() === String(record.accountKey).toLowerCase(),
  );
  const sameRt = Boolean(
    identity?.rtHash && record.accountRtHash &&
    identity.rtHash === record.accountRtHash,
  );
  const accountChanged = Boolean(
    forceAdoptDefault ||
    record.accountSyncRequired === true ||
    (identity?.activeKey && record.accountKey && !sameKey) ||
    (!sameKey && identity?.rtHash && record.accountRtHash && !sameRt) ||
    (!sameKey && !sameRt && !identity?.activeKey && !identity?.rtHash &&
      identity?.credHash && record.accountCredHash && record.accountCredHash !== identity.credHash),
  );
  if (identity?.activeKey) record.accountKey = identity.activeKey;
  else if (forceAdoptDefault) record.accountKey = null;
  if (identity?.rtHash) record.accountRtHash = identity.rtHash;
  else if (forceAdoptDefault) record.accountRtHash = null;
  if (identity?.credHash) record.accountCredHash = identity.credHash;
  else if (forceAdoptDefault) record.accountCredHash = null;
  if (!accountChanged) return null;

  const previousModel = record.model || null;
  if (catalog?.defaultModel) {
    record.availableModels = Array.isArray(catalog.groupedModels) ? catalog.groupedModels : (record.availableModels || []);
    record.defaultModel = catalog.defaultModel;
    record.model = catalog.defaultModel;
    record.effort = catalog.defaultEffort || null;
    if (Array.isArray(record.configOptions) && record.configOptions.length) {
      record.configOptions = updateConfigOptionValues(record.configOptions, {
        model: record.model,
        ...(record.effort ? {thought_level: record.effort} : {}),
      });
    }
    record.lastContextWindow = inferModelContextWindow(record.model, false) || record.lastContextWindow;
    record._pendingModelSync = true;
    delete record.accountSyncRequired;
    return {
      sessionId: record.id,
      agentId: record.agentId,
      previousModel,
      model: record.model,
      defaultModel: record.defaultModel,
      effort: record.effort,
      contextWindow: record.lastContextWindow || null,
      synced: true,
    };
  }
  record.availableModels = [];
  record.accountSyncRequired = true;
  return {
    sessionId: record.id,
    agentId: record.agentId,
    previousModel,
    model: record.model || null,
    defaultModel: null,
    effort: record.effort || null,
    contextWindow: record.lastContextWindow || null,
    pendingSync: true,
  };
}

async function syncOfficialSessionsAfterAccountChange(agentId, {activeKey = null, tier = null, reason = "switch", skipCatalogProbe = false} = {}) {
  const clean = String(agentId || "").trim().toLowerCase();
  const identity = getOfficialAccountIdentity(clean) || {activeKey, credHash: null, tier, exists: false};
  const resolvedKey = activeKey ?? identity.activeKey ?? null;
  const resolvedTier = tier ?? identity.tier ?? null;

  if (clean !== "antigravity") {
    notify("accounts/changed", {
      agentId: clean,
      activeKey: resolvedKey,
      tier: resolvedTier,
      switched: true,
      reason,
      t: Date.now(),
    });
    return {agentId: clean, activeKey: resolvedKey, tier: resolvedTier, updatedSessions: []};
  }

  setCachedAgyRawModels([]);
  let catalogChoice = null;
  if (!skipCatalogProbe && identity.exists && antigravityInstallation?.binary) {
    const cat = await queryAgyCatalog().catch(() => null);
    if (cat?.rawModels?.length) {
      catalogChoice = resolveDefaultAgyModelFromRaw(cat.rawModels);
    }
  }

  const updatedSessions = [];
  const candidateIds = new Set();
  for (const [k, rec] of sessions.entries()) {
    if (rec && rec.agentId === "antigravity" && !rec.providerId) candidateIds.add(rec.id);
  }
  const storedSummaries = await listStoredSessions("antigravity").catch(() => []);
  for (const s of storedSummaries) {
    if (s?.id && !s.providerId) candidateIds.add(s.id);
  }

  for (const sid of candidateIds) {
    if (activeTurns.has(`antigravity:${sid}`)) continue;
    const rec = await loadStoredSession("antigravity", sid).catch(() => null);
    if (!rec || rec.providerId) continue;
    const change = reconcileSessionModelForActiveAccount(rec, {
      identity,
      catalog: catalogChoice,
      forceAdoptDefault: true,
    });
    if (change) {
      await saveSession(rec).catch(() => {});
      updatedSessions.push(change);
    }
  }

  const payload = {
    agentId: "antigravity",
    activeKey: resolvedKey,
    tier: resolvedTier,
    switched: true,
    reason,
    defaultModel: catalogChoice?.defaultModel || null,
    defaultEffort: catalogChoice?.defaultEffort || null,
    availableModels: catalogChoice?.groupedModels || [],
    updatedSessions,
    t: Date.now(),
  };
  notify("accounts/changed", payload);
  return payload;
}

function invalidateAgyQuotaCache({clearLsEndpoints = false} = {}) {
  agyQuotaCache.generation += 1;
  agyQuotaCache.fetchedAt = 0;
  agyQuotaCache.accountKey = "";
  agyQuotaCache.credHash = "";
  agyQuotaCache.quota = null;
  agyQuotaCache.inFlight = null;
  agyQuotaCache.inFlightGen = 0;
  agyQuotaCache.inFlightKey = "";
  agyQuotaCache.inFlightCredHash = "";
  setCachedAgyRawModels([]);
  if (clearLsEndpoints) {
    try { agyHiddenRouter.clearSavedLsEndpoints(); } catch {}
  }
}
async function fetchCachedAgyLiveQuota({force = false, accountKey = "", credHash = "", email = ""} = {}) {
  let curKey = String(accountKey || "").trim();
  let curCredHash = String(credHash || "").trim();
  let curEmail = String(email || "").trim().toLowerCase();
  if (!curCredHash || !curKey) {
    const pool = accountPoolStore.reconcileAgent("antigravity");
    const active = pool.accounts.find(a => a.key === pool.activeKey) || null;
    curKey = curKey || active?.key || "";
    curCredHash = curCredHash || pool.live?.credHash || "";
    curEmail = curEmail || active?.email || pool.live?.email || "";
  }
  if (!curCredHash) {
    invalidateAgyQuotaCache({clearLsEndpoints: false});
    return null;
  }
  const now = Date.now();
  const sameCachedAccount = agyQuotaCache.accountKey === curKey && agyQuotaCache.credHash === curCredHash;
  if (!force && sameCachedAccount && agyQuotaCache.quota && (now - agyQuotaCache.fetchedAt) < 60_000) {
    return agyQuotaCache.quota;
  }
  if (
    !force &&
    agyQuotaCache.inFlight &&
    agyQuotaCache.inFlightGen === agyQuotaCache.generation &&
    agyQuotaCache.inFlightKey === curKey &&
    agyQuotaCache.inFlightCredHash === curCredHash
  ) {
    return agyQuotaCache.inFlight;
  }
  const reqGen = agyQuotaCache.generation;
  const agyEnv = baseEnv(manifests.get("antigravity") || null, null);
  const p = fetchAntigravityLiveQuotaAsync({
    agyBin: antigravityInstallation.binary,
    env: agyEnv,
    timeoutMs: 20_000,
  }).then(async (q) => {
    // 若查询期间发生了账号切换或凭据变更，丢弃旧账号结果防止污染新账号缓存
    const liveNow = inspectLiveAgentCredential("antigravity", HOME);
    if (reqGen !== agyQuotaCache.generation || !liveNow.exists || liveNow.credHash !== curCredHash) {
      return null;
    }
    let resolvedTier = normalizeAccountTier("antigravity", q?.tier) || null;
    if (!resolvedTier) {
      const tierProbe = await fetchAntigravitySubscriptionTier({
        home: HOME,
        env: agyEnv,
        timeoutMs: 8_000,
      }).catch(() => null);
      const afterProbeLive = inspectLiveAgentCredential("antigravity", HOME);
      if (reqGen !== agyQuotaCache.generation || !afterProbeLive.exists || afterProbeLive.credHash !== curCredHash) {
        return null;
      }
      resolvedTier = tierProbe?.tier || agyHiddenRouter.lastDetectedTier || null;
    }
    if (q && Array.isArray(q.windows) && q.windows.length > 0) {
      const stamped = {
        ...q,
        tier: resolvedTier || q.tier || null,
        accountKey: curKey || null,
        credHash: curCredHash,
        email: curEmail || q.email || null,
      };
      agyQuotaCache.quota = stamped;
      agyQuotaCache.fetchedAt = Date.now();
      agyQuotaCache.accountKey = curKey;
      agyQuotaCache.credHash = curCredHash;
      return stamped;
    }
    return q ? {...q, tier: resolvedTier || q.tier || null} : (resolvedTier ? {source: "agy-tier-probe", updatedAt: new Date().toISOString(), tier: resolvedTier, windows: []} : null);
  }).finally(() => {
    if (agyQuotaCache.inFlight === p) {
      agyQuotaCache.inFlight = null;
      agyQuotaCache.inFlightGen = 0;
      agyQuotaCache.inFlightKey = "";
      agyQuotaCache.inFlightCredHash = "";
    }
  });
  agyQuotaCache.inFlight = p;
  agyQuotaCache.inFlightGen = reqGen;
  agyQuotaCache.inFlightKey = curKey;
  agyQuotaCache.inFlightCredHash = curCredHash;
  return p;
}

// 账本实时推送与低耗能事件驱动监控：
// 1) 优先使用 Linux inotify (fs.watch) 零轮询感知跨进程账本变更；
// 2) 仅在 Android UI 前台附着且亮屏时辅以 15s 兜底校验；杀后台/熄屏离线时彻底暂停轮询与 watcher（0Hz 零唤醒）。
let lastNotifiedLedgerVersion = "";
let usageNotifyTimer = null;
let usagePollTimer = null;
let usageFsWatcher = null;
function scheduleUsageUpdatedNotify(hintVersion = "") {
  if (closing || !clientAttached) return;
  if (hintVersion) lastNotifiedLedgerVersion = hintVersion;
  if (usageNotifyTimer) return;
  usageNotifyTimer = setTimeout(() => {
    usageNotifyTimer = null;
    if (!closing && clientAttached) notify("usage/updated", {t: Date.now(), version: lastNotifiedLedgerVersion});
  }, 180);
  usageNotifyTimer.unref?.();
}
function checkUsageLedgerVersionNow() {
  if (closing || !clientAttached) return;
  void usageLedger.getLedgerFileVersion().then((v) => {
    if (v !== lastNotifiedLedgerVersion) {
      scheduleUsageUpdatedNotify(v);
    }
  }).catch(() => {});
}
function stopUsageWatchers() {
  if (usagePollTimer) { clearInterval(usagePollTimer); usagePollTimer = null; }
  if (usageFsWatcher) { try { usageFsWatcher.close(); } catch {} usageFsWatcher = null; }
}
function syncUsageWatchers() {
  if (closing || !clientAttached || clientScreenOff || !clientAppForeground) {
    stopUsageWatchers();
    return;
  }
  if (!usageFsWatcher) {
    try {
      const ledgerDir = usageLedger.USAGE_DIR;
      mkdirSync(ledgerDir, {recursive: true, mode: 0o700});
      usageFsWatcher = watchFileSync(ledgerDir, {persistent: false}, () => {
        checkUsageLedgerVersionNow();
      });
      usageFsWatcher.on?.("error", () => {
        try { usageFsWatcher?.close(); } catch {}
        usageFsWatcher = null;
      });
    } catch {
      usageFsWatcher = null;
    }
  }
  if (!usagePollTimer) {
    usagePollTimer = setInterval(checkUsageLedgerVersionNow, 15_000);
    usagePollTimer.unref?.();
  }
}
usageLedger.subscribeUsageUpdates(() => {
  if (!clientAttached) return;
  void usageLedger.getLedgerFileVersion().then(v => scheduleUsageUpdatedNotify(v)).catch(() => scheduleUsageUpdatedNotify());
});
void usageLedger.getLedgerFileVersion().then(v => { lastNotifiedLedgerVersion = v; }).catch(() => {});
void usageLedger.queryUsageSummary({view: "overview", period: "7d"}).catch(() => {});
syncUsageWatchers();

const rl = createInterface({input: process.stdin, crlfDelay: Infinity});
rl.on("line", line => {
  if (!line.trim()) return;
  if (Buffer.byteLength(line) > MAXIMUM_FRAME) {
    const m = /"id"\s*:\s*(\d+|"[^"]{1,128}")/.exec(line.slice(0, 4096));
    if (m) {
      let reqId = null; try { reqId = JSON.parse(m[1]); } catch {}
      if (reqId !== null) try { output({id: reqId, error: {code: -32009, message: "请求帧超过 8 MB 传输上限"}}); } catch {}
    }
    return;
  }
  let msg;
  try { msg = JSON.parse(line); } catch { return; }
  // 接收来自 Android 对反向请求（如权限审批）的响应
  if (Object.hasOwn(msg, "id") && !Object.hasOwn(msg, "method")) {
    const waiter = pendingClientReqs.get(msg.id);
    if (!waiter) return;
    if (msg.error) waiter.reject(new Error(msg.error.message || "Client rejected"));
    else waiter.resolve(msg.result);
    return;
  }
  if (typeof msg.method !== "string") return;
  if (msg.method === "galiais/clientState") {
    const prevActive = clientAttached && !clientScreenOff && clientAppForeground;
    if (typeof msg.params?.attached === "boolean") clientAttached = msg.params.attached;
    if (typeof msg.params?.screenOff === "boolean") clientScreenOff = msg.params.screenOff;
    if (typeof msg.params?.appForeground === "boolean") clientAppForeground = msg.params.appForeground;
    syncUsageWatchers();
    const nowActive = clientAttached && !clientScreenOff && clientAppForeground;
    if (!prevActive && nowActive) {
      checkUsageLedgerVersionNow();
    }
    return;
  }
  if (!Object.hasOwn(msg, "id")) return; // notifications like `initialized`
  handleRequest(msg.method, msg.params || {})
    .then(result => output({id: msg.id, result: result ?? {}}))
    .catch(err => output({id: msg.id, error: {code: -32000, message: cleanInstallOutput(err?.message || String(err))}}));
});

const hubAdaptiveSampler = createHubAdaptiveController({
  onPressureUpdate: payload => {
    if (!closing && clientAttached) notify("galiais/pressureUpdate", payload);
  },
});
hubAdaptiveSampler.start();

function shutdown() {
  if (closing) return;
  closing = true;
  try { hubAdaptiveSampler.stop(); } catch {}
  try { closeSharedHubExtensions(); } catch {}
  if (usageNotifyTimer) { clearTimeout(usageNotifyTimer); usageNotifyTimer = null; }
  stopUsageWatchers();
  if (driverIdleTimer) { clearInterval(driverIdleTimer); driverIdleTimer = null; }
  void pluginControlServer?.close?.().catch(() => {});
  clearTimeout(marketTimer);
  void pluginKernel.dispose().catch(error => console.error("插件内核清理失败：", error.message));
  cliUpdater.close();
  void devTools.closeAll().catch(error => console.error("终端清理失败：", error.message));
  void envSsh.closeAllTunnels().catch(error => console.error("SSH 隧道清理失败：", error.message));
  void envSsh.closeSftpTransfers().catch(error => console.error("SFTP 清理失败：", error.message));
  for (const router of profileRouters.values()) void router.stop().catch(() => {});
  try { nativeRemoteControlDaemons.stopAll(); } catch {}
  try { computerUseHub.dispose(); } catch {}
  for (const key of [...drivers.keys()]) stopSessionDriver(key);
  for (const id of [...authProcs.keys()]) stopAuth(id);
  if (packageOperation?.child) {
    const child = packageOperation.child;
    signalInstaller(child, "SIGTERM");
    setTimeout(() => { if (child.exitCode === null && child.signalCode === null) signalInstaller(child, "SIGKILL"); }, 2000).unref?.();
  }
  for (const waiter of pendingClientReqs.values()) waiter.reject(new Error("Agent Hub 已停止"));
  hubDelegateServer?.close();
  if (hubDelegateSockPath) fs.rm(hubDelegateSockPath, {force: true}).catch(() => {});
  setTimeout(() => process.exit(0), 3000).unref?.();
}
rl.once("close", shutdown);
for (const sig of ["SIGTERM", "SIGINT"]) process.once(sig, shutdown);
process.stdin.once("error", shutdown);
process.stdout.once("error", shutdown);
