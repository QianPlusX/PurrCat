import fs from "node:fs/promises";
import path from "node:path";
import {execFile} from "node:child_process";
import {promisify} from "node:util";
import {fileURLToPath} from "node:url";
import {writeJsonAtomicFsync} from "./plugin-store.mjs";

const execFileAsync = promisify(execFile);
const RUNTIME_DIR = path.dirname(fileURLToPath(import.meta.url));

/** 规范化并校验本机 ARM64 APK 自迭代配置（默认关闭 enabled=false）。 */
export function normalizeSelfBuildConfig(raw = {}, base = null) {
  const defaults = {
    enabled: false,
    allowAgentBuild: false,
    allowAgentApply: false,
    installConfirmMode: "dialog",
    runUnitTests: true,
    fastDebugBuild: false,
    watchdogEnabled: true,
    watchdogVerifyRuntime: true,
    watchdogTimeoutSec: 20,
    repoDir: "/home/agent/workspace/PurrCat",
    androidHome: "/home/agent/android-sdk",
    javaHome: "",
    aapt2Path: "",
    signingPropertiesPath: "/home/agent/.galiais/release-signing.properties",
    targetAbis: "arm64-v8a",
    variant: "release",
    gradleHeapMb: 4096,
    customGradleArgs: "",
  };
  const merged = {...defaults, ...(base || {}), ...(raw && typeof raw === "object" ? raw : {})};
  const cleanPath = (val, fallback = "") => {
    const s = String(val ?? fallback).trim();
    if (!s) return "";
    if (/[\0\r\n]/.test(s) || !s.startsWith("/")) throw new Error(`无效绝对路径：${s}`);
    return s.replace(/\/+$/, "") || "/";
  };
  const allowedAbis = new Set(["arm64-v8a", "arm64-v8a,x86_64"]);
  const allowedHeap = new Set([2048, 3072, 4096, 6144]);
  const allowedConfirm = new Set(["dialog", "auto", "manual"]);
  const abis = allowedAbis.has(String(merged.targetAbis || "")) ? String(merged.targetAbis) : "arm64-v8a";
  const variant = merged.variant === "debug" ? "debug" : "release";
  const installConfirmMode = allowedConfirm.has(String(merged.installConfirmMode || "")) ? String(merged.installConfirmMode) : "dialog";
  const heapRaw = Number(merged.gradleHeapMb);
  const gradleHeapMb = allowedHeap.has(heapRaw) ? heapRaw : 4096;
  const timeoutRaw = Number(merged.watchdogTimeoutSec);
  const watchdogTimeoutSec = Number.isFinite(timeoutRaw) ? Math.max(10, Math.min(120, Math.round(timeoutRaw))) : 20;
  const customGradleArgs = String(merged.customGradleArgs || "").trim();
  if (customGradleArgs.length > 512) throw new Error("附加 Gradle 参数不能超过 512 字符");
  if (/[;&|`$()<>\r\n\0]/.test(customGradleArgs)) {
    throw new Error("附加 Gradle 参数包含不允许的特殊字符");
  }
  if (customGradleArgs) {
    for (const tok of customGradleArgs.split(/\s+/)) {
      if (!/^-[A-Za-z0-9._:=/-]+$/.test(tok)) {
        throw new Error(`附加 Gradle 参数格式无效：${tok}`);
      }
    }
  }
  return {
    enabled: merged.enabled === true,
    allowAgentBuild: merged.allowAgentBuild === true,
    allowAgentApply: merged.allowAgentApply === true,
    installConfirmMode,
    runUnitTests: merged.runUnitTests !== false,
    fastDebugBuild: merged.fastDebugBuild === true,
    watchdogEnabled: merged.watchdogEnabled !== false,
    watchdogVerifyRuntime: merged.watchdogVerifyRuntime !== false,
    watchdogTimeoutSec,
    repoDir: cleanPath(merged.repoDir, defaults.repoDir) || defaults.repoDir,
    androidHome: cleanPath(merged.androidHome, defaults.androidHome) || defaults.androidHome,
    javaHome: cleanPath(merged.javaHome, ""),
    aapt2Path: cleanPath(merged.aapt2Path, ""),
    signingPropertiesPath: cleanPath(merged.signingPropertiesPath, defaults.signingPropertiesPath) || defaults.signingPropertiesPath,
    targetAbis: abis,
    variant,
    gradleHeapMb,
    customGradleArgs,
  };
}

export async function getSelfBuildConfig(configFile) {
  try {
    const saved = JSON.parse(await fs.readFile(configFile, "utf8"));
    const cfg = normalizeSelfBuildConfig(saved || {});
    if (cfg.signingPropertiesPath.endsWith("/self-build-signing.properties")) {
      const legacyExists = await fs.stat(cfg.signingPropertiesPath).then(s => s.isFile()).catch(() => false);
      if (!legacyExists) {
        const releaseCandidate = path.join(path.dirname(cfg.signingPropertiesPath), "release-signing.properties");
        const releaseExists = await fs.stat(releaseCandidate).then(s => s.isFile()).catch(() => false);
        if (releaseExists) cfg.signingPropertiesPath = releaseCandidate;
      }
    }
    return cfg;
  } catch {
    return normalizeSelfBuildConfig({});
  }
}

export async function saveSelfBuildConfig(configFile, patch = {}) {
  const current = await getSelfBuildConfig(configFile);
  const next = normalizeSelfBuildConfig(patch, current);
  await writeJsonAtomicFsync(configFile, next);
  return next;
}

/** 本机纯本地 ARM64 APK 自迭代流水线控制（从 PluginKernel 独立解耦）。 */
export async function manageSelfBuild({
  home,
  configFile,
  action = "status",
  source = "agent",
  repoDir = "",
  variant = "",
  abis = "",
  skipTests = undefined,
  target = "app",
  expectedSha256 = "",
  apkPath = "",
  confirmInstall = false,
  confirmRollback = false,
  onHostInstallApk = null,
  onHostRollbackApk = null,
  onHostStatus = null,
  onHostCleanup = null,
} = {}) {
  const act = String(action || "status").trim().toLowerCase();
  const cfg = await getSelfBuildConfig(configFile);
  const scriptPath = path.join(RUNTIME_DIR, "self-build-apk.sh");
  const watchdogPath = path.join(RUNTIME_DIR, "self-update-watchdog.sh");
  const rawRepo = String(repoDir || "").trim();
  const effectiveRepo = (source === "agent" || !rawRepo || rawRepo.startsWith("-") || rawRepo.includes("\0")) ? cfg.repoDir : rawRepo;
  const effectiveVariant = (variant === "release" || variant === "debug") ? variant : cfg.variant;
  const effectiveAbis = (abis === "arm64-v8a" || abis === "arm64-v8a,x86_64") ? abis : cfg.targetAbis;
  const effectiveSkipTests = source === "agent"
    ? !cfg.runUnitTests
    : (typeof skipTests === "boolean" ? skipTests : !cfg.runUnitTests);

  const buildEnv = {
    ...process.env,
    HOME: home,
    GALIAIS_REPO_DIR: effectiveRepo,
    ANDROID_HOME: cfg.androidHome,
    ANDROID_SDK_ROOT: cfg.androidHome,
    GALIAIS_GRADLE_HEAP_MB: String(cfg.gradleHeapMb),
    GALIAIS_SIGNING_PROPERTIES: cfg.signingPropertiesPath,
    ...(effectiveVariant === "release" && cfg.signingPropertiesPath ? {GALIAIS_RELEASE_SIGNING_PROPERTIES: cfg.signingPropertiesPath} : {}),
    GALIAIS_WATCHDOG_ENABLED: cfg.watchdogEnabled ? "true" : "false",
    GALIAIS_WATCHDOG_TIMEOUT: String(cfg.watchdogTimeoutSec),
    ...(cfg.javaHome ? {JAVA_HOME: cfg.javaHome} : {}),
    ...(cfg.aapt2Path ? {GALIAIS_AAPT2_BIN: cfg.aapt2Path} : {}),
    ...(cfg.customGradleArgs ? {GALIAIS_EXTRA_GRADLE_ARGS: cfg.customGradleArgs} : {}),
  };

  if (act === "status") {
    const hasScript = await fs.stat(scriptPath).then(s => s.isFile()).catch(() => false);
    const hasWatchdog = await fs.stat(watchdogPath).then(s => s.isFile()).catch(() => false);
    if (process.platform === "win32" || !hasScript) {
      return {
        ok: true,
        enabled: cfg.enabled,
        config: cfg,
        platform: process.platform,
        arch: process.arch,
        scriptPath,
        watchdogPath,
        scriptAvailable: hasScript,
        watchdogAvailable: hasWatchdog,
        readyForLocalBuild: false,
        note: cfg.enabled
          ? "本机构建脚本在手机的 ARM64 Linux 容器中运行"
          : "本机构建当前已关闭。请在「设置 → 本机构建 APK」中启用本机构建与更新",
      };
    }
    const args = [scriptPath, "status", ...(effectiveRepo ? [effectiveRepo] : []), "--target", target, "--abis", effectiveAbis];
    const {stdout} = await execFileAsync("bash", args, {env: buildEnv, timeout: 15_000, maxBuffer: 1024 * 1024});
    const parsed = JSON.parse(String(stdout || "{}").trim() || "{}");
    const hostStatus = typeof onHostStatus === "function"
      ? await onHostStatus().catch(err => ({hostStatusError: String(err?.message || err)}))
      : {};
    return {
      ok: true,
      enabled: cfg.enabled,
      config: cfg,
      platform: process.platform,
      scriptPath,
      watchdogPath,
      scriptAvailable: hasScript,
      watchdogAvailable: hasWatchdog,
      ...parsed,
      ...hostStatus,
    };
  }

  if (!cfg.enabled) {
    throw new Error("本机构建当前已关闭。请在「设置 → 本机构建 APK」中启用本机构建与更新");
  }

  if (act === "bootstrap") {
    if (source === "agent") throw new Error("请由用户在「设置 → 本机构建 APK」中手动初始化工具链");
    if (process.platform === "win32") throw new Error("self-build-apk.sh 仅在 Android 端 Linux 容器内执行");
    const started = Date.now();
    const {stdout, stderr} = await execFileAsync("bash", [scriptPath, "bootstrap", effectiveRepo, "--target", target, "--abis", effectiveAbis], {
      env: buildEnv,
      timeout: 8 * 60 * 1000,
      maxBuffer: 4 * 1024 * 1024,
    });
    const lines = String(stdout || "").trim().split(/\r?\n/);
    let parsed = null;
    for (let i = lines.length - 1; i >= 0; i--) {
      if (lines[i].startsWith("{")) {
        try { parsed = JSON.parse(lines[i]); break; } catch {}
      }
    }
    const hostStatus = typeof onHostStatus === "function" ? await onHostStatus().catch(() => ({})) : {};
    return {
      ok: true,
      enabled: cfg.enabled,
      config: cfg,
      durationMs: Date.now() - started,
      ...(parsed || {}),
      ...hostStatus,
      outputTail: (String(stdout || "") + "\n" + String(stderr || "")).trim().slice(-2400),
    };
  }

  const runLocalBuild = async () => {
    if (process.platform === "win32") throw new Error("self-build-apk.sh 仅在 Android 端 Linux 容器内执行");
    if (!["app", "panel"].includes(target)) throw new Error("构建目标须为 app 或 panel");
    const args = [scriptPath, "build", "--variant", effectiveVariant, "--abis", effectiveAbis];
    if (target === "panel") args.push("--target", "panel");
    if (effectiveVariant === "debug" && cfg.fastDebugBuild) args.push("--fast");
    if (effectiveRepo) args.push("--repo", effectiveRepo);
    if (effectiveSkipTests) args.push("--skip-tests");
    const started = Date.now();
    const {stdout, stderr} = await execFileAsync("bash", args, {env: buildEnv, timeout: 15 * 60 * 1000, maxBuffer: 8 * 1024 * 1024});
    const text = String(stdout || "");
    const match = /GALIAIS_SELF_BUILD_RESULT:(\{.*\})/.exec(text);
    const meta = match ? JSON.parse(match[1]) : {ok: true};
    return {
      ...meta,
      durationMs: Date.now() - started,
      installConfirmMode: cfg.installConfirmMode,
      outputTail: (text + "\n" + String(stderr || "")).trim().slice(-2400),
    };
  };

  const runHostApply = async (targetApkPath, {requireConfirmation = false, details = "", deferUntilIdle = false, sha256 = expectedSha256} = {}) => {
    if (!["app", "panel"].includes(target)) throw new Error("构建目标须为 app 或 panel");
    const cleanApk = String(targetApkPath || "").trim();
    if (!cleanApk || !cleanApk.endsWith(".apk")) throw new Error("必须提供有效的 .apk 文件路径");
    const realApk = await fs.realpath(cleanApk).catch(() => null);
    if (!realApk) throw new Error(`候选 APK 不存在：${cleanApk}`);
    const st = await fs.stat(realApk).catch(() => null);
    if (!st?.isFile()) throw new Error(`候选路径不是有效文件：${cleanApk}`);
    if (process.platform === "win32") throw new Error("自动安装仅支持 Android Root 环境");
    if (typeof onHostInstallApk !== "function") throw new Error("Android 安装服务未连接，请重新连接应用");
    return await onHostInstallApk(realApk, {requireConfirmation, details, deferUntilIdle, target, expectedSha256: sha256});
  };

  if (act === "build") {
    if (source === "agent" && !cfg.allowAgentBuild) {
      throw new Error("未允许 Agent 触发本机 APK 编译。请在「设置 → 本机构建 APK」中开启「允许 Agent 触发编译」");
    }
    return await runLocalBuild();
  }

  if (act === "build_and_apply") {
    if (source === "agent" && !cfg.allowAgentBuild) {
      throw new Error("未允许 Agent 触发本机 APK 编译。请在「设置 → 本机构建 APK」中开启「允许 Agent 触发编译」");
    }
    const buildRes = await runLocalBuild();
    if (source === "agent" && !cfg.allowAgentApply) {
      return {...buildRes, applied: false, message: "编译完成。Agent 无权发起安装，已保留 APK，可在设置中手动安装。"};
    }
    if (source === "agent" && cfg.installConfirmMode === "manual") {
      return {...buildRes, applied: false, awaitingManualInstall: true, message: "编译完成。已按手动安装设置保留 APK，请由用户在设置页手动安装。"};
    }
    const sizeMb = buildRes.size ? `${(Number(buildRes.size) / (1024 * 1024)).toFixed(1)} MB` : "";
    const durSec = Math.max(1, Math.round((buildRes.durationMs || 0) / 1000));
    const summaryLine = [path.basename(String(buildRes.apkPath || "app.apk")), sizeMb, `编译 ${durSec}s`].filter(Boolean).join(" · ");
    const watchdogHint = target === "panel" ? "仅更新独立会话界面，主程序继续运行。" : cfg.watchdogEnabled
      ? `已启用启动保护。若 ${cfg.watchdogTimeoutSec} 秒内未收到首帧心跳，将自动回滚至上一稳定版本。`
      : "启动保护已关闭，安装后应用将重启。";
    const requireConfirmation = source === "agent" && cfg.installConfirmMode === "dialog";
    const deferUntilIdle = source === "agent";
    try {
      const applyRes = await runHostApply(buildRes.apkPath, {
        sha256: buildRes.sha256,
        requireConfirmation,
        details: `${summaryLine}\n${watchdogHint}`,
        deferUntilIdle,
      });
      const isDeferred = applyRes?.deferred === true || applyRes?.deferredUntilTurnIdle === true;
      return {
        ...buildRes,
        applied: !isDeferred && applyRes?.mode !== "android_system_installer",
        deferredUntilTurnIdle: isDeferred,
        applyResult: applyRes,
        message: applyRes?.message || (isDeferred
          ? "编译和签名校验已完成。本轮回复结束后将按设置自动安装或请求确认。"
          : "已编译并通过校验，正在安装并重启 PurrCat…"),
      };
    } catch (applyErr) {
      const msg = String(applyErr?.message || applyErr || "");
      if (requireConfirmation && (msg.includes("拒绝") || msg.includes("超时"))) {
        return {...buildRes, applied: false, userDeclined: true, message: `本地编译已完成，APK 已保留。${msg}`};
      }
      throw applyErr;
    }
  }

  if (act === "apply") {
    if (source === "agent" && !cfg.allowAgentApply) {
      throw new Error("未允许 Agent 触发本机 APK 安装。请在「设置 → 本机构建 APK」中开启「允许 Agent 触发安装」");
    }
    if (source === "agent" && cfg.installConfirmMode === "manual") {
      throw new Error("当前已设为手动安装模式，Agent 无权触发安装，请由用户在「设置 → 本机构建 APK」中手动安装");
    }
    if (cfg.installConfirmMode !== "auto" && confirmInstall !== true) {
      throw new Error("请确认安装后传入 confirmInstall: true");
    }
    const requireConfirmation = source === "agent" && cfg.installConfirmMode === "dialog";
    const deferUntilIdle = source === "agent";
    const watchdogHint = target === "panel" ? "仅更新独立会话界面，主程序继续运行。" : cfg.watchdogEnabled
      ? `已启用启动保护。若 ${cfg.watchdogTimeoutSec} 秒内未收到首帧心跳，将自动回滚至上一稳定版本。`
      : "启动保护已关闭，安装后应用将重启。";
    return await runHostApply(apkPath, {
      requireConfirmation,
      details: `${path.basename(String(apkPath || "app.apk"))}\n${watchdogHint}`,
      deferUntilIdle,
    });
  }

  if (act === "rollback") {
    if (source === "agent") throw new Error("请由用户在「设置 → 本机构建 APK」中手动回滚版本");
    if (confirmRollback !== true) throw new Error("回滚将重启 PurrCat。确认后请传入 confirmRollback: true");
    if (process.platform === "win32") throw new Error("版本回滚仅支持 Android Root 环境");
    if (typeof onHostRollbackApk !== "function") throw new Error("Android 回滚服务未连接，请重新连接应用");
    return await onHostRollbackApk();
  }

  if (act === "cleanup") {
    if (source === "agent") throw new Error("请由用户在「设置 → 本机构建 APK」中手动清理更新缓存");
    if (process.platform === "win32") throw new Error("清理更新缓存仅支持 Android Root 环境");
    if (typeof onHostCleanup !== "function") throw new Error("Android 更新服务未连接，请重新连接应用");
    return await onHostCleanup();
  }

  throw new Error(`不支持的自构建动作：${act}，可选 status | bootstrap | build | apply | rollback | cleanup`);
}

/** 独立自构建服务实例（彻底与 PluginKernel 解耦，串行化配置读写）。 */
export function createSelfBuildService({home = process.env.HOME || "/home/agent", configFile = ""} = {}) {
  const resolvedConfig = configFile || path.join(home, ".galiais", "self-build-config.json");
  let writeChain = Promise.resolve();
  return Object.freeze({
    home,
    configFile: resolvedConfig,
    getConfig: () => getSelfBuildConfig(resolvedConfig),
    saveConfig: (patch = {}) => {
      const next = writeChain.then(() => saveSelfBuildConfig(resolvedConfig, patch));
      writeChain = next.catch(() => {});
      return next;
    },
    manage: (params = {}) => manageSelfBuild({...params, home, configFile: resolvedConfig}),
  });
}
