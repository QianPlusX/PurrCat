import fs from "node:fs/promises";
import {existsSync} from "node:fs";
import path from "node:path";
import {execFile, spawn} from "node:child_process";
import {promisify} from "node:util";
import {createInterface} from "node:readline";
import {resolveCliInstallation} from "./cli-components.mjs";
import {inspectLiveAgentCredential, normalizeAccountTier} from "./account-pool.mjs";

const execFileAsync = promisify(execFile);

export class InstallCancelledError extends Error {
  constructor() { super("已取消安装"); }
}

export function signalInstaller(child, signal) {
  if (!child?.pid) return;
  try {
    if (process.platform === "win32") child.kill(signal);
    else process.kill(-child.pid, signal);
  } catch (error) { if (error.code !== "ESRCH" && error.code !== "EPERM") throw error; }
}

const ANSI_RE = /\x1B(?:[@-Z\\-_]|\[[0-?]*[ -/]*[@-~]|\][^\x07\x1B]*(?:\x07|\x1B\\))/g;
export function stripAnsi(text) {
  return String(text || "").replace(ANSI_RE, "").replace(/\r/g, "");
}

/** Parse OPENCODE_CONFIG_CONTENT without silently discarding an invalid user value. */
export function parseOpenCodeConfigContent(raw) {
  if (typeof raw !== "string" || !raw.trim()) return {};
  let parsed;
  try { parsed = JSON.parse(raw); }
  catch (error) { throw new Error(`OPENCODE_CONFIG_CONTENT 不是有效的 JSON：${error.message}`); }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new Error("OPENCODE_CONFIG_CONTENT 必须是 JSON 对象");
  }
  return parsed;
}

export function sessionCwdGuidance(cwd) {
  return [
    `The shell tool already starts in the session working directory: \`${cwd}\`.`,
    `Never prepend a redundant \`cd ${cwd} &&\` or \`cd ${cwd};\` to a command; use paths relative to that directory.`,
    "Only change directory inside a command when you intentionally need another directory.",
  ].join(" ");
}

/** Delete every stored credential from an agent-owned SQLite credential table. */
export async function clearSqliteCredentials(file, table) {
  if (!file) return;
  const stat = await fs.stat(file).catch(error => {
    if (error.code === "ENOENT") return null;
    throw error;
  });
  if (!stat?.isFile()) return;
  const {DatabaseSync} = await import("node:sqlite");
  const database = new DatabaseSync(file);
  try {
    database.exec("PRAGMA busy_timeout = 5000");
    database.exec(`DELETE FROM ${table}`);
  } catch (error) {
    if (!/no such table/i.test(String(error?.message))) throw new Error(`清理登录凭据失败：${error.message}`, {cause: error});
  } finally {
    database.close();
  }
}

export function createHubCliInstallerAndAuth(ctx) {
  const {
    home: HOME,
    npmPrefix: NPM_PREFIX,
    npmCache: NPM_CACHE,
    npmPackageRe: NPM_PACKAGE,
    getPackageOperation,
    isClosing,
    getNetworkConfig,
    getUserGlobalEnv,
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
    getAccountPoolStore,
    syncOfficialSessionsAfterAccountChange,
    homeForAgent,
    manifests,
    piAgentDirForAgent,
  } = ctx;

  function checkInstallActive(operation) {
    if (!operation || operation !== getPackageOperation() || isClosing() || operation.cancelled) {
      throw new InstallCancelledError();
    }
  }

  async function runInstallCommand(manifest, command, args, extraEnv = {}, config = getNetworkConfig()) {
    const operation = getPackageOperation();
    checkInstallActive(operation);
    const remaining = operation.deadline - Date.now();
    if (remaining <= 0) throw new Error("安装超时，请检查网络后重试");
    const child = spawn(command, args, {
      cwd: HOME,
      env: {...baseEnv(manifest, null, config), ...extraEnv},
      detached: process.platform !== "win32",
      stdio: ["ignore", "pipe", "pipe"],
    });
    operation.child = child;
    let stderr = "", stdout = "", timedOut = false, spawnError = null, forcedStop;
    const readers = [child.stdout, child.stderr].map((stream, index) => {
      const reader = createInterface({input: stream, crlfDelay: Infinity});
      reader.on("line", raw => {
        const line = cleanInstallOutput(raw).slice(0, 500);
        if (index === 1) stderr = (stderr + line + "\n").slice(-3000);
        else stdout = (stdout + line + "\n").slice(-3000);
        notify("agents/installLog", {agentId: manifest.id, line, done: false});
      });
      return reader;
    });
    const timeout = setTimeout(() => {
      timedOut = true;
      signalInstaller(child, "SIGTERM");
      forcedStop = setTimeout(() => signalInstaller(child, "SIGKILL"), 4000);
    }, remaining);
    try {
      const exit = await new Promise(resolve => {
        child.once("error", error => { spawnError = error; });
        // 安装器已退出时清理其后台子进程，防止它们占住管道使 close 永不返回。
        child.once("exit", () => signalInstaller(child, "SIGKILL"));
        child.once("close", (code, signal) => resolve({code, signal}));
      });
      checkInstallActive(operation);
      if (timedOut) throw new Error("安装超时，安装进程已停止。建议在「运行环境」配置镜像或代理后重试");
      if (spawnError) throw new Error(`无法启动安装命令 ${command}：${spawnError.message}`, {cause: spawnError});
      if (exit.code !== 0) throw new Error(`安装命令失败 · ${exit.signal || "退出码 " + exit.code}：${(stderr || stdout).trim() || "没有错误输出"}`);
    } finally {
      clearTimeout(timeout); clearTimeout(forcedStop);
      readers.forEach(reader => reader.close());
      if (operation.child === child) operation.child = null;
    }
  }

  async function runInstall(manifest) {
    const id = manifest.id;
    const operation = getPackageOperation();
    const config = getNetworkConfig();
    installationFailures.delete(id);
    let status = null;
    let curlHome = null;
    try {
      checkInstallActive(operation);
      updateInstallProgress(id, "preparing", 1);
      const spec = manifest.install || {};
      const strategy = spec.strategy || "custom";
      const required = spec.requiredCommands ?? [];
      if (!Array.isArray(required) || required.length > 16 || required.some(name => typeof name !== "string" || !/^[a-zA-Z0-9._+-]{1,80}$/.test(name))) throw new Error("安装依赖清单无效");
      for (const name of [...new Set([...required, ...(strategy === "npm" ? ["node", "npm"] : ["bash"])])]) {
        const binary = await resolveBinary({launch: {...manifest.launch, command: name}, install: {}});
        checkInstallActive(operation);
        if (!binary) throw new Error(`运行环境缺少安装依赖：${name}。请更新应用并重新启动运行环境`);
      }
      await fs.mkdir(path.join(HOME, ".local", "bin"), {recursive: true});
      await fs.mkdir(NPM_PREFIX, {recursive: true});
      await fs.mkdir(NPM_CACHE, {recursive: true});
      curlHome = await prepareInstallCurlHome(config);
      const extraEnv = {NPM_CONFIG_CACHE: NPM_CACHE, ...(curlHome ? {CURL_HOME: curlHome} : {})};
      let command, args, preview;
      if (strategy === "npm") {
        const packages = (Array.isArray(spec.packages) && spec.packages.length ? spec.packages : [spec.package])
          .map(item => String(item || "").trim()).filter(Boolean);
        if (!packages.length || packages.some(pkg => !NPM_PACKAGE.test(pkg))) throw new Error("无效的 npm 包名或版本");
        const npmBin = await resolveBinary({launch: {...manifest.launch, command: "npm"}, install: {}});
        command = npmBin || "npm";
        args = [
          "install",
          "--prefix", NPM_PREFIX,
          "--global",
          ...(spec.ignoreScripts === true || isPiEngine(manifest) ? ["--ignore-scripts"] : []),
          "--no-audit",
          "--no-fund",
          "--prefer-offline",
          "--loglevel=http",
          "--fetch-retries=5",
          "--fetch-retry-mintimeout=3000",
          "--fetch-retry-maxtimeout=20000",
        ];
        if (config.npmRegistry) args.push("--registry", config.npmRegistry);
        args.push("--", ...packages);
        preview = `npm install --prefix "${NPM_PREFIX}" -g ${config.npmRegistry ? `--registry=${config.npmRegistry} ` : ""}${packages.join(" ")}`;
      } else if (strategy === "script" || strategy === "custom") {
        preview = String(spec.command || "").trim();
        if (!preview) throw new Error("缺少安装命令");
        command = "/bin/bash";
        args = ["--noprofile", "--norc", "-e", "-o", "pipefail", "-c", preview];
      } else throw new Error(`不支持的安装方式：${strategy}`);
      const netSummary = [
        `npm=${config.npmRegistry || "沿用原配置"}`,
        config.proxyMode === "none" ? "代理=禁用" : config.proxyMode === "manual" ? "代理=手动" : "代理=跟随环境",
        config.preferIpv4 ? "IPv4 兼容模式" : "自动选择 IP 协议",
      ].filter(Boolean).join(" · ");
      notify("agents/installLog", {agentId: id, line: cleanInstallOutput(`[下载网络] ${netSummary}`), done: false});
      notify("agents/installLog", {agentId: id, line: "$ " + cleanInstallOutput(preview), done: false});
      updateInstallProgress(id, "installing", 2);
      await runInstallCommand(manifest, command, args, extraEnv, config);
      updateInstallProgress(id, "verifying", 3);
      status = await probeAgent(manifest);
      checkInstallActive(operation);
      if (!status.installed) throw new Error("安装程序已退出，但未找到 Agent 可执行文件，请检查安装日志和可执行文件路径");
      if (status.error) throw new Error(status.error);
      updateInstallProgress(id, "completed", 3);
      status.installing = false;
      status.installation = installationStates.get(id);
      notify("agents/installLog", {agentId: id, line: `安装完成：${status.version}`, done: true, ok: true, status});
      return status;
    } catch (error) {
      if (error instanceof InstallCancelledError) {
        updateInstallProgress(id, "cancelled", installationStates.get(id)?.step ?? 1);
        if (status) { status.installing = false; status.installError = null; status.installation = installationStates.get(id); }
        notify("agents/installLog", {agentId: id, line: "已取消安装", done: true, ok: false, cancelled: true, status});
        return {id, ...status, installing: false, cancelled: true, installation: installationStates.get(id)};
      }
      const message = cleanInstallOutput(error.message).slice(-3500);
      installationFailures.set(id, message);
      updateInstallProgress(id, "failed", installationStates.get(id)?.step ?? 1);
      if (status) { status.installing = false; status.installError = message; status.installation = installationStates.get(id); }
      notify("agents/installLog", {agentId: id, line: message, done: true, ok: false, status});
      throw new Error(message, {cause: error});
    } finally {
      if (curlHome) await fs.rm(curlHome, {recursive: true, force: true});
    }
  }

  async function probeEndpointWithCurl(url, config, headOnly = false) {
    const started = Date.now();
    const curlBin = await resolveBinary({launch: {command: "curl"}, install: {}});
    if (!curlBin) return {ok: false, ms: 0, error: "缺少 curl"};
    try {
      const args = ["-fsSL", ...(headOnly ? ["-I"] : []), ...(config.preferIpv4 ? ["--ipv4"] : []),
        ...(config.proxyUrl || config.proxyMode === "none" ? ["--proxy", config.proxyUrl] : []),
        "-o", "/dev/null", "-w", "%{http_code}", "--max-time", "12", "--", url];
      const {stdout} = await execFileAsync(
        curlBin,
        args,
        {timeout: 15_000, env: baseEnv(null, null, config)},
      );
      const code = Number(String(stdout || "").trim()) || 0;
      return {ok: code >= 200 && code < 400, ms: Date.now() - started, statusCode: code};
    } catch (err) {
      return {ok: false, ms: Date.now() - started, error: cleanInstallOutput(err.stderr || err.message || "连接失败").slice(0, 160)};
    }
  }

  async function runUninstall(manifest) {
    const id = manifest.id;
    stopDriver(id);
    const spec = manifest.install || {};
    if (spec.strategy === "npm") {
      const packages = (Array.isArray(spec.packages) && spec.packages.length ? spec.packages : [spec.package])
        .map(item => String(item || "").trim()).filter(Boolean);
      if (!packages.length || packages.some(pkg => !NPM_PACKAGE.test(pkg))) throw new Error("无效的 npm 包名");
      const rawNames = packages.map(npmPackageName);
      // Do not uninstall shared runtime tools such as bun when removing an agent that co-installs them.
      const names = rawNames.length > 1 ? rawNames.filter(name => name !== "bun") : rawNames;
      const npmBin = await resolveBinary({launch: {...manifest.launch, command: "npm"}, install: {}});
      await runInstallCommand(manifest, npmBin || "npm", ["uninstall", "--prefix", NPM_PREFIX, "--global", "--", ...names]);
    }
    const allowedPrefixes = [
      path.join(HOME, ".local", "bin"),
      path.join(HOME, ".galiais"),
      path.join(HOME, ".gemini"),
      path.join(HOME, ".config"),
      path.join(HOME, ".opencode"),
      path.join(HOME, ".cache"),
    ];
    const targets = Array.isArray(spec.uninstallPaths) ? spec.uninstallPaths : [];
    for (const raw of targets) {
      const full = path.resolve(expandHome(String(raw)));
      const safe = allowedPrefixes.some(p => full.startsWith(p + "/"));
      const shared = ["npm-global", "agent-sessions", "mux", "vm"].map(name => path.join(HOME, ".galiais", name));
      if (!safe || shared.includes(full)) throw new Error("拒绝卸载共享目录或工作区：" + full);
      const entry = await fs.lstat(full).catch(error => { if (error.code !== "ENOENT") throw error; return null; });
      if (!entry) continue;
      const parent = await fs.realpath(path.dirname(full));
      if (!allowedPrefixes.some(prefix => parent === prefix || parent.startsWith(prefix + "/"))) {
        throw new Error("卸载目录的父路径越界，未删除：" + full);
      }
      await fs.rm(full, {recursive: true, force: true});
    }
    const status = await probeAgent(manifest);
    if (status.installed) throw new Error(`卸载后仍能找到 Agent（${status.binaryPath}），请检查卸载路径或 PATH`);
    installationFailures.delete(id);
    installationStates.delete(id);
    return {...status, installing: false, installError: null, installation: null};
  }

  async function resolveAuthCommand(agentId, manifest, mode = "oauth") {
    if (agentId === "claude") {
      const inst = await resolveCliInstallation("claude");
      const bin = "'" + inst.binary.replace(/'/g, "'\\''") + "'";
      return mode === "setup-token" ? `${bin} setup-token` : `${bin} auth login`;
    }
    if (isAgyEngine(agentId)) {
      const inst = await resolveCliInstallation("antigravity");
      const bin = "'" + inst.binary.replace(/'/g, "'\\''") + "'";
      return `${bin} acp --login`;
    }
    if (agentId === "codex") {
      const inst = await resolveCliInstallation("codex");
      const bin = "'" + inst.binary.replace(/'/g, "'\\''") + "'";
      return mode === "device" ? `${bin} login --device-auth` : `${bin} login`;
    }
    const cmd = String(manifest?.launch?.authLoginCommand || "").trim();
    if (!cmd) throw new Error(`${manifest?.name || agentId} 未配置交互登录命令`);
    return cmd;
  }

  async function startAuth(manifest, mode = "oauth") {
    const id = manifest.id;
    stopAuth(id);
    const cmd = await resolveAuthCommand(id, manifest, mode);
    // 创建临时 $BROWSER / xdg-open 拦截脚本，确保无头环境下可靠捕获 OAuth 授权链接。
    const shimDir = await fs.mkdtemp("/tmp/galiais-auth-");
    const shimPath = path.join(shimDir, "xdg-open");
    const shimScript = "#!/bin/sh\nprintf '\\nGALIAIS_AUTH_URL:%s\\n' \"$1\"\nexit 0\n";
    await fs.writeFile(shimPath, shimScript, {mode: 0o700});

    const env = {
      ...baseEnv(manifest, null),
      TERM: "xterm-256color",
      BROWSER: shimPath,
      XDG_OPEN: shimPath,
      PATH: `${shimDir}:${baseEnv(manifest, null).PATH || ""}`,
    };
    delete env.NO_COLOR;

    // 通过真实 PTY（script）启动交互式 OAuth 流程并开放 stdin，支持粘贴 OOB 授权码与按键确认。
    const child = spawn("/usr/bin/script", ["-q", "-e", "-f", "-c", cmd, "/dev/null"], {
      cwd: HOME,
      env,
      detached: process.platform !== "win32",
      stdio: ["pipe", "pipe", "pipe"],
    });
    authProcs.set(id, {child, shimDir});

    const urlRe = /https:\/\/[^\s"'<>)\]]+/g;
    const codeRe = /\b([A-Z0-9]{4}-[A-Z0-9]{4,5})\b/;
    const inputPromptRe = /(paste\s+the\s+authorization\s+code|enter\s+(?:the\s+)?(?:code|token)|authorization\s+code|callback\s+url|press\s+enter|y\/n)/i;

    let lineBuf = "";
    const emitLine = rawLine => {
      const clean = stripAnsi(rawLine).trim();
      if (!clean) return;
      let url = null;
      if (clean.startsWith("GALIAIS_AUTH_URL:")) {
        url = clean.slice("GALIAIS_AUTH_URL:".length).trim();
        notify("agents/authEvent", {agentId: id, line: `已捕获授权链接：${url}`, url, deviceCode: null, needsInput: false, done: false});
        return;
      }
      const urls = clean.match(urlRe) || [];
      if (urls.length) url = urls[0].replace(/[.,;]+$/, "");
      const codeMatch = codeRe.exec(clean);
      const deviceCode = codeMatch ? codeMatch[1] : null;
      const needsInput = inputPromptRe.test(clean);
      notify("agents/authEvent", {
        agentId: id,
        line: clean.slice(0, 600),
        url,
        deviceCode,
        needsInput,
        done: false,
      });
    };

    let outBuf = "";
    let errBuf = "";
    const makeChunkHandler = (isErr) => chunk => {
      let cur = (isErr ? errBuf : outBuf) + chunk.toString("utf8");
      if (cur.length > 65536) cur = cur.slice(-65536);
      const parts = cur.split(/\r?\n/);
      cur = parts.pop() || "";
      for (const p of parts) emitLine(p);
      // 无换行的交互提示（如 "Paste the authorization code below: "）立即通知前端弹出输入框。
      const pendingClean = stripAnsi(cur).trim();
      if (pendingClean && (inputPromptRe.test(pendingClean) || pendingClean.startsWith("GALIAIS_AUTH_URL:"))) {
        emitLine(pendingClean);
        cur = "";
      }
      if (isErr) errBuf = cur; else outBuf = cur;
    };
    child.stdout.on("data", makeChunkHandler(false));
    child.stderr.on("data", makeChunkHandler(true));

    const cleanupShim = () => fs.rm(shimDir, {recursive: true, force: true}).catch(() => {});
    child.once("error", error => {
      if (authProcs.get(id)?.child === child) authProcs.delete(id);
      void cleanupShim();
      notify("agents/authEvent", {agentId: id, line: `无法启动登录：${error.message}`, url: null, done: true, ok: false});
    });
    child.once("exit", code => {
      if (outBuf.trim()) emitLine(outBuf);
      if (errBuf.trim()) emitLine(errBuf);
      if (authProcs.get(id)?.child !== child) { void cleanupShim(); return; }
      authProcs.delete(id);
      void cleanupShim();
      if (code === 0) {
        stopDriver(id);
        if (id === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
        let activeKey = null;
        if (["antigravity", "claude", "codex"].includes(id)) {
          try {
            const accountPoolStore = getAccountPoolStore();
          const cur = accountPoolStore.reconcileAgent(id);
            if (cur?.pendingSwitch) {
              const done = accountPoolStore.completeAdd(id);
              activeKey = done?.key || done?.pool?.activeKey || cur.activeKey || null;
            } else {
              activeKey = cur?.activeKey || null;
            }
          } catch {}
          void syncOfficialSessionsAfterAccountChange(id, {activeKey, reason: "auth_complete"}).catch(() => {});
        } else {
          notify("accounts/changed", {agentId: id, activeKey, t: Date.now()});
        }
      }
      notify("agents/authEvent", {agentId: id, line: code === 0 ? "登录授权已完成" : `登录进程已结束 · 退出码 ${code}`, url: null, done: true, ok: code === 0});
    });
    return {started: true};
  }

  function writeAuthInput(agentId, text) {
    const entry = authProcs.get(agentId);
    if (!entry?.child?.stdin?.writable) throw new Error("当前没有进行中的交互登录进程");
    const clean = String(text ?? "").replace(/\r?\n$/, "");
    entry.child.stdin.write(clean + "\n");
    return {ok: true};
  }

  function stopAuth(agentId) {
    const entry = authProcs.get(agentId);
    if (entry) {
      authProcs.delete(agentId);
      const child = entry.child;
      const send = sig => {
        try {
          if (process.platform !== "win32" && child?.pid) process.kill(-child.pid, sig);
          else if (child && child.exitCode === null && child.signalCode === null) child.kill(sig);
        } catch {}
      };
      send("SIGTERM");
      setTimeout(() => send("SIGKILL"), 2500).unref?.();
      if (entry.shimDir) fs.rm(entry.shimDir, {recursive: true, force: true}).catch(() => {});
    }
  }

  function configuredEnv(name) {
    const effective = getUserGlobalEnv()?.[name];
    if (typeof effective === "string" && effective.trim()) return effective.trim();
    const fallback = process.env[name];
    return typeof fallback === "string" && fallback.trim() ? fallback.trim() : "";
  }

  function expandHomePath(value) {
    const clean = String(value || "").trim();
    if (!clean) return "";
    if (clean === "~") return HOME;
    if (clean.startsWith("~/")) return path.join(HOME, clean.slice(2));
    return path.isAbsolute(clean) ? clean : path.resolve(HOME, clean);
  }

  function piAgentDirectory() {
    return expandHomePath(configuredEnv("PI_CODING_AGENT_DIR")) || path.join(HOME, ".pi", "agent");
  }

  function ompAgentDirectory() {
    const rawConfigDir = configuredEnv("PI_CONFIG_DIR");
    let configRoot;
    if (rawConfigDir) {
      configRoot = path.isAbsolute(rawConfigDir) ? rawConfigDir : path.join(HOME, rawConfigDir);
    } else {
      const defaultRoot = path.join(HOME, ".omp");
      const xdgData = expandHomePath(configuredEnv("XDG_DATA_HOME"));
      const xdgOmp = xdgData ? path.join(xdgData, "omp") : "";
      configRoot = (!existsSync(defaultRoot) && xdgOmp && existsSync(xdgOmp)) ? xdgOmp : defaultRoot;
    }
    const profile = configuredEnv("OMP_PROFILE") || configuredEnv("PI_PROFILE");
    // OMP docs: a named profile ignores PI_CODING_AGENT_DIR; the default profile honors it.
    if (profile && profile !== "default") return path.join(configRoot, "profiles", profile, "agent");
    const relocated = expandHomePath(configuredEnv("PI_CODING_AGENT_DIR"));
    if (relocated) return relocated;
    return path.join(configRoot, "agent");
  }

  function openCodeConfigFile() {
    const configHome = expandHomePath(configuredEnv("XDG_CONFIG_HOME")) || path.join(HOME, ".config");
    return path.join(configHome, "opencode", "opencode.json");
  }

  function openCodeDatabaseFile() {
    const dataDirectory = expandHomePath(configuredEnv("XDG_DATA_HOME")) || path.join(HOME, ".local", "share");
    const override = configuredEnv("OPENCODE_DB");
    if (override === ":memory:") return null;
    if (override) return path.isAbsolute(override) ? override : path.resolve(dataDirectory, override);
    return path.join(dataDirectory, "opencode", "opencode.db");
  }

  /** Resolve OpenCode's SQLite database for the base agent and isolated clones. */
  function openCodeDatabaseForAgent(agentId) {
    const home = homeForAgent(agentId);
    if (home === HOME) return openCodeDatabaseFile();
    return path.join(home, ".local", "share", "opencode", "opencode.db");
  }

  /** Resolve OMP's agent directory for the base agent and isolated clones. */
  function ompAgentDirectoryForAgent(agentId) {
    const home = homeForAgent(agentId);
    return home === HOME ? ompAgentDirectory() : path.join(home, ".omp", "agent");
  }

  /**
   * OpenCode appends every path listed in `instructions` to its system prompt.
   * Write one file per ACP session so a resumed or concurrent session can never
   * receive another session's working-directory guidance.
   */
  async function ensureOpenCodeWorkdirInstruction(agentId, env, cwd, sessionId, extraSections = []) {
    const agentHome = homeForAgent(agentId);
    const configuredConfigHome = agentHome === HOME ? expandHomePath(env?.XDG_CONFIG_HOME || "") : "";
    const configHome = configuredConfigHome
      ? (path.isAbsolute(configuredConfigHome) ? configuredConfigHome : path.resolve(agentHome, configuredConfigHome))
      : path.join(agentHome, ".config");
    const directory = path.join(configHome, "opencode", "galiais-workdir");
    const safeId = String(sessionId || "session").replace(/[^a-zA-Z0-9_-]/g, "_").slice(0, 80);
    const file = path.join(directory, `${safeId}.md`);
    const parts = [
      "# Shell working directory",
      "",
      `The shell tool already starts in the session working directory: \`${cwd}\`.`,
      `Never prepend a redundant \`cd ${cwd} &&\` or \`cd ${cwd};\` to a command; use paths relative to that directory.`,
      "Only change directory inside a command when you intentionally need another directory.",
      "",
    ];
    for (const extra of extraSections) {
      const clean = typeof extra === "string" ? extra.trim() : "";
      if (clean) parts.push(clean, "");
    }
    const text = parts.join("\n");
    await fs.mkdir(directory, {recursive: true, mode: 0o700});
    await fs.writeFile(file, text, {mode: 0o600});
    return file;
  }

  /** Count active credentials in OMP's local SQLite auth store. */
  async function countOmpCredentials(agentId = "omp") {
    const file = path.join(ompAgentDirectoryForAgent(agentId), "agent.db");
    const stat = await fs.stat(file).catch(error => {
      if (error.code === "ENOENT") return null;
      throw error;
    });
    if (!stat?.isFile()) return 0;
    const {DatabaseSync} = await import("node:sqlite");
    const database = new DatabaseSync(file, {readOnly: true});
    try {
      const row = database.prepare("SELECT COUNT(*) AS count FROM auth_credentials WHERE disabled_cause IS NULL").get();
      return Number(row?.count || 0);
    } catch (error) {
      if (/no such table/i.test(String(error?.message))) return 0;
      throw new Error(`读取 OMP 凭据库失败：${error.message}`, {cause: error});
    } finally {
      database.close();
    }
  }

  async function queryAuthStatus(agentId) {
    const env = baseEnv(manifests.get(agentId) || null, null);
    if (agentId === "claude") {
      const inst = await resolveCliInstallation("claude");
      let loggedIn = false, authMethod = "none", email = null, subscriptionType = null, orgName = null, raw = "";
      try {
        const {stdout, stderr} = await execFileAsync(inst.binary, ["auth", "status"], {timeout: 12_000, env});
        raw = stripAnsi((stdout || "") + "\n" + (stderr || "")).trim();
        try {
          const j = JSON.parse(stdout.trim());
          loggedIn = Boolean(j.loggedIn ?? j.authenticated);
          authMethod = j.authMethod || (loggedIn ? "oauth" : "none");
          email = j.email || j.account?.email || null;
          subscriptionType = j.subscriptionType || j.plan || null;
          orgName = j.orgName || j.organizationName || null;
        } catch {
          loggedIn = /logged\s*in|authenticated|claude\.ai/i.test(raw) && !/not\s+logged\s+in/i.test(raw);
          const mailMatch = raw.match(/[\w.+-]+@[\w.-]+\.[A-Za-z]{2,}/);
          if (mailMatch) email = mailMatch[0];
          if (/oauth|claude\.ai|subscription|pro|max|team|enterprise/i.test(raw)) authMethod = "claude.ai";
          else if (/api\s*key/i.test(raw)) authMethod = "apiKey";
        }
      } catch (err) {
        raw = stripAnsi(err.stdout || err.stderr || err.message || "").trim();
        // 某些版本的 claude auth status 在未登录时返回非 0 退出码
        try {
          const j = JSON.parse(String(err.stdout || "").trim());
          loggedIn = Boolean(j.loggedIn);
          authMethod = j.authMethod || "none";
          email = j.email || null;
          subscriptionType = j.subscriptionType || null;
        } catch {}
      }
      if (!loggedIn) {
        const credPath = path.join(HOME, ".claude", ".credentials.json");
        const cred = await fs.readFile(credPath, "utf8").then(JSON.parse).catch(() => null);
        if (cred?.claudeAiOauth?.accessToken) {
          loggedIn = true;
          authMethod = "claude.ai";
          subscriptionType = subscriptionType || cred.claudeAiOauth.subscriptionType || null;
        }
      }
      if (loggedIn && subscriptionType) {
        const normalizedTier = normalizeAccountTier("claude", subscriptionType) || subscriptionType;
        subscriptionType = normalizedTier;
        try {
          const live = inspectLiveAgentCredential("claude", HOME);
          if (live.exists) getAccountPoolStore().updateAccountTier("claude", normalizedTier, null, {expectedCredHash: live.credHash});
        } catch {}
      }
      return {agentId, loggedIn, authMethod, email, subscriptionType, orgName, raw: raw.slice(0, 600)};
    }
    if (isAgyEngine(agentId)) {
      const agentHome = homeForAgent(agentId);
      const agySettingsPath = path.join(agentHome, ".gemini", "antigravity-cli", "settings.json");
      const agySettings = await fs.readFile(agySettingsPath, "utf8").then(JSON.parse).catch(() => ({}));
      const liveCred = inspectLiveAgentCredential("antigravity", agentHome);
      const oauthFiles = [
        path.join(agentHome, ".gemini", "antigravity-cli", "antigravity-oauth-token"),
        path.join(agentHome, ".gemini", "jetski-standalone-oauth-token"),
        path.join(agentHome, ".gemini", "antigravity", "oauth_creds.json"),
        path.join(agentHome, ".gemini", "oauth_creds.json"),
        path.join(agentHome, ".config", "antigravity", "auth.json"),
        path.join(agentHome, ".gemini", "antigravity-cli", "auth.json"),
      ];
      let hasOauthFile = Boolean(liveCred.exists);
      let email = liveCred.email || agySettings?.email || agySettings?.account?.email || null;
      if (!hasOauthFile || !email) {
        for (const f of oauthFiles) {
          const st = await fs.stat(f).catch(() => null);
          if (!st || !st.isFile() || st.size === 0) continue;
          hasOauthFile = true;
          const raw = await fs.readFile(f, "utf8").catch(() => "");
          try {
            const data = JSON.parse(raw);
            email = email || data?.id_token_email || data?.email || data?.account_email || data?.user?.email || null;
          } catch {
            const mail = raw.match(/[\w.+-]+@[\w.-]+\.[A-Za-z]{2,}/);
            if (mail) email = email || mail[0];
          }
          if (email) break;
        }
      }
      if (!hasOauthFile) {
        for (const dir of [path.join(agentHome, ".gemini", "antigravity-cli"), path.join(agentHome, ".gemini", "antigravity")]) {
          const names = await fs.readdir(dir).catch(() => []);
          for (const n of names) {
            if (!/oauth|token|cred|auth/i.test(n)) continue;
            const st = await fs.stat(path.join(dir, n)).catch(() => null);
            if (st?.isFile() && st.size > 0) {
              hasOauthFile = true;
              break;
            }
          }
          if (hasOauthFile) break;
        }
      }
      const cleanEmail = email && String(email).trim().toLowerCase() !== "null" ? String(email).trim() : null;
      const rawLiveMode = String(liveCred.authMode || "").trim().toLowerCase();
      const mappedLiveMode = rawLiveMode === "consumer" ? "oauth-personal"
        : (rawLiveMode === "enterprise" || rawLiveMode === "business") ? "oauth-business"
        : (rawLiveMode && rawLiveMode !== "none" ? rawLiveMode : "oauth-personal");
      const hasApiKey = Boolean(env.GEMINI_API_KEY || env.GOOGLE_API_KEY);
      const hasGateway = Boolean(env.AGY_LLM_GATEWAY_URL);
      const authMethod = hasGateway ? "llm-gateway" : hasOauthFile ? mappedLiveMode : hasApiKey ? "gemini-api-key" : (agySettings?.selectedAuthType || "none");
      const loggedIn = hasOauthFile || hasApiKey || hasGateway;
      let tier = liveCred.tier || null;
      if (!tier && agentId === "antigravity" && loggedIn) {
        try {
          const pool = getAccountPoolStore().reconcileAgent("antigravity");
          tier = pool?.live?.tier || pool?.accounts?.find(a => a.isActive)?.tier || null;
        } catch {}
      }
      return {
        agentId,
        loggedIn,
        authMethod,
        email: cleanEmail,
        tier,
        hasOauthFile,
        hasApiKey,
        hasGateway,
        tokenExpiresAt: liveCred.tokenExpiresAt || null,
        tokenExpired: Boolean(liveCred.tokenExpired),
        selectedAuthType: agySettings?.selectedAuthType || null,
      };
    }
    if (isOpenCodeEngine(agentId)) {
      const manifest = manifests.get(agentId) || manifests.get("opencode2");
      const bin = await resolveBinary(manifest).catch(() => null);
      if (!bin) return {agentId, loggedIn: false, authMethod: "none", raw: "Agent 未安装"};
      try {
        const {stdout} = await execFileAsync(bin, ["auth", "list", "--format", "json"], {timeout: 12_000, maxBuffer: 64_000, env: baseEnv(manifest, null)});
        const parsed = JSON.parse(String(stdout || "[]").trim() || "[]");
        const active = Array.isArray(parsed)
          ? parsed.filter(item => Array.isArray(item?.connections) && item.connections.length > 0)
          : [];
        const loggedIn = active.length > 0;
        const summary = active.map(item => String(item.name || item.id || "")).filter(Boolean).join(", ");
        return {agentId, loggedIn, authMethod: loggedIn ? "opencode" : "none", raw: summary.slice(0, 600)};
      } catch {
        try {
          const {stdout, stderr} = await execFileAsync(bin, ["auth", "list"], {timeout: 12_000, maxBuffer: 64_000, env: baseEnv(manifest, null)});
          const raw = stripAnsi((stdout || "") + "\n" + (stderr || "")).trim();
          const loggedIn = Boolean(raw) && !/no\s+(?:authenticated\s+integrations|credentials|accounts)|not\s+logged|未登录/i.test(raw);
          return {agentId, loggedIn, authMethod: loggedIn ? "opencode" : "none", raw: raw.slice(0, 600)};
        } catch (error) {
          return {agentId, loggedIn: false, authMethod: "none", raw: stripAnsi(error.stdout || error.stderr || error.message || "").trim().slice(0, 600)};
        }
      }
    }
    if (isPiEngine(agentId)) {
      const piDir = piAgentDirForAgent(agentId);
      const authPath = path.join(piDir, "auth.json");
      const authData = await fs.readFile(authPath, "utf8").then(JSON.parse).catch(() => null);
      const providersInAuth = authData && typeof authData === "object"
        ? Object.keys(authData).filter(k => {
            const v = authData[k];
            return v && typeof v === "object" && (v.access || v.key || v.apiKey || v.token);
          })
        : [];
      const envKeys = ["ANTHROPIC_API_KEY", "OPENAI_API_KEY", "GEMINI_API_KEY", "OPENROUTER_API_KEY", "XAI_API_KEY", "GROQ_API_KEY"]
        .filter(k => Boolean(env[k] && String(env[k]).trim()));
      const loggedIn = providersInAuth.length > 0 || envKeys.length > 0;
      const authMethod = providersInAuth.length > 0
        ? `pi-auth (${providersInAuth.slice(0, 3).join(", ")})`
        : envKeys.length > 0
          ? `env (${envKeys.slice(0, 2).join(", ")})`
          : "none";
      return {agentId, loggedIn, authMethod, email: null, raw: providersInAuth.join(", ")};
    }
    if (isOmpEngine(agentId)) {
      const ompEnv = baseEnv(manifests.get(agentId) || manifests.get("omp") || null, null);
      const dbCount = await countOmpCredentials(agentId).catch(() => 0);
      const envKeys = ["ANTHROPIC_API_KEY", "OPENAI_API_KEY", "GEMINI_API_KEY", "OPENROUTER_API_KEY", "XAI_API_KEY", "GROQ_API_KEY", "DEEPSEEK_API_KEY", "MISTRAL_API_KEY"]
        .filter(k => Boolean(ompEnv[k] && String(ompEnv[k]).trim()));
      const loggedIn = dbCount > 0 || envKeys.length > 0;
      const authMethod = dbCount > 0 ? "omp" : (envKeys.length > 0 ? `env (${envKeys.slice(0, 2).join(", ")})` : "none");
      return {agentId, loggedIn, authMethod, raw: dbCount > 0 ? `已保存 ${dbCount} 个凭据` : envKeys.join(", ")};
    }
    return {agentId, loggedIn: false, authMethod: "unknown"};
  }

  async function logoutAuth(agentId) {
    stopAuth(agentId);
    const env = baseEnv(manifests.get(agentId) || null, null);
    if (agentId === "claude") {
      const inst = await resolveCliInstallation("claude");
      try { await execFileAsync(inst.binary, ["auth", "logout"], {timeout: 15_000, env}); } catch {}
      await fs.rm(path.join(HOME, ".claude", ".credentials.json"), {force: true}).catch(() => {});
      return {ok: true};
    }
    if (isAgyEngine(agentId)) {
      const agentHome = homeForAgent(agentId);
      stopDriver(agentId);
      const targets = [
        path.join(agentHome, ".gemini", "antigravity-cli", "antigravity-oauth-token"),
        path.join(agentHome, ".gemini", "jetski-standalone-oauth-token"),
        path.join(agentHome, ".config", "antigravity", "credential-user-scope"),
        path.join(agentHome, ".gemini", "antigravity-cli", "cache", "acp-auth-state.json"),
        path.join(agentHome, ".gemini", "antigravity", "oauth_creds.json"),
        path.join(agentHome, ".gemini", "oauth_creds.json"),
        path.join(agentHome, ".gemini", "antigravity-cli", "auth.json"),
        path.join(agentHome, ".config", "antigravity", "auth.json"),
      ];
      for (const f of targets) await fs.rm(f, {force: true}).catch(() => {});
      const settingsPath = path.join(agentHome, ".gemini", "antigravity-cli", "settings.json");
      const cur = await fs.readFile(settingsPath, "utf8").then(JSON.parse).catch(() => null);
      if (cur && typeof cur === "object") {
        delete cur.selectedAuthType;
        await fs.writeFile(settingsPath, JSON.stringify(cur, null, 2) + "\n", {mode: 0o600}).catch(() => {});
      }
      if (agentId === "antigravity") invalidateAgyQuotaCache({clearLsEndpoints: true});
      if (agentId === "antigravity") {
        await syncOfficialSessionsAfterAccountChange("antigravity", {activeKey: null, reason: "logout", skipCatalogProbe: true}).catch(() => {});
      } else {
        notify("accounts/changed", {agentId, activeKey: null, t: Date.now()});
      }
      return {ok: true};
    }
    if (isOpenCodeEngine(agentId)) {
      stopDriver(agentId);
      const dbFile = openCodeDatabaseForAgent(agentId);
      for (const table of ["credential", "account", "account_state"]) {
        await clearSqliteCredentials(dbFile, table).catch(() => {});
      }
      const agentHome = homeForAgent(agentId);
      const dataDirectory = agentHome === HOME
        ? (expandHomePath(configuredEnv("XDG_DATA_HOME")) || path.join(agentHome, ".local", "share"))
        : path.join(agentHome, ".local", "share");
      await fs.rm(path.join(dataDirectory, "opencode", "auth.json"), {force: true}).catch(() => {});
      return {ok: true};
    }
    if (isPiEngine(agentId)) {
      const piDir = piAgentDirForAgent(agentId);
      stopDriver(agentId);
      await fs.rm(path.join(piDir, "auth.json"), {force: true}).catch(() => {});
      return {ok: true};
    }
    if (isOmpEngine(agentId)) {
      stopDriver(agentId);
      await clearSqliteCredentials(path.join(ompAgentDirectoryForAgent(agentId), "agent.db"), "auth_credentials");
      return {ok: true};
    }
    return {ok: true};
  }

  return {
    runInstallCommand,
    runInstall,
    probeEndpointWithCurl,
    runUninstall,
    resolveAuthCommand,
    startAuth,
    writeAuthInput,
    stopAuth,
    configuredEnv,
    expandHomePath,
    piAgentDirectory,
    ompAgentDirectory,
    openCodeConfigFile,
    openCodeDatabaseFile,
    openCodeDatabaseForAgent,
    ompAgentDirectoryForAgent,
    ensureOpenCodeWorkdirInstruction,
    countOmpCredentials,
    queryAuthStatus,
    logoutAuth,
  };
}
