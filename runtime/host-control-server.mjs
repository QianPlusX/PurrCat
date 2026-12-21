import fs from "node:fs/promises";
import net from "node:net";
import path from "node:path";
import {randomBytes, randomUUID, timingSafeEqual} from "node:crypto";
import {
  resolveSafeHomePath,
  safeReadTextFile,
  safeEditFile,
  safeCreateFile,
  streamSearchFile,
  revertFileCheckpoint,
} from "./safe-file-io.mjs";
import {handleExtendedControlAction} from "./hub-extensions.mjs";
import {unknownActionMessage} from "./galiais-ctl-client.mjs";
import {createSelfBuildService} from "./self-build-service.mjs";
import {createStudioOverrideService} from "./studio-overrides.mjs";
import {dispatchSkydiveAction} from "./skydive-control-ops.mjs";

const MAX_CONTROL_FRAME_BYTES = 32 * 1024 * 1024;

/**
 * 本地受保护宿主控制通道（Unix Socket + 0600 随机令牌）：
 * - 独立于 PluginKernel，直接协调插件微内核、自构建服务、Studio 覆写服务与文件/运维域
 * - 插件变更操作直接交由 `kernel` 内置单锁串行，消除旧版双锁竞态
 * - 单帧上限对齐至 32 MiB，支持增量 `patch` 单文件插件编辑
 */
export async function startPluginControlServer(kernel, options = {}) {
  const selfBuildService = options.selfBuildService || createSelfBuildService({home: kernel.home});
  const studioOverrideService = options.studioOverrideService || createStudioOverrideService({
    home: kernel.home,
    isSafeMode: () => Boolean(kernel?.state?.safeMode),
  });
  const socketPath = options.socketPath || path.join(kernel.home, ".galiais", "run", "plugin-ctl.sock");
  const tokenFile = options.tokenFile || path.join(kernel.home, ".galiais", "run", "plugin-ctl.token");
  const token = options.token || randomBytes(24).toString("hex");
  const tokenBuf = Buffer.from(token, "utf8");
  const isWinPipe = process.platform === "win32" && socketPath.startsWith("\\\\.\\pipe\\");

  await fs.mkdir(path.dirname(tokenFile), {recursive: true, mode: 0o700});
  const tmpTok = `${tokenFile}.${randomUUID().slice(0, 8)}.tmp`;
  await fs.writeFile(tmpTok, token + "\n", {encoding: "utf8", mode: 0o600});
  await fs.rename(tmpTok, tokenFile);

  if (!isWinPipe) {
    await fs.mkdir(path.dirname(socketPath), {recursive: true, mode: 0o700});
    await fs.rm(socketPath, {force: true}).catch(() => {});
  }

  const mutationQueues = new Map();
  const asyncJobs = new Map();
  const MAX_ASYNC_JOBS = 64;

  const pruneAsyncJobs = () => {
    if (asyncJobs.size <= MAX_ASYNC_JOBS) return;
    const done = [...asyncJobs.values()].filter(j => j.status !== "running").sort((a, b) => (a.finishedAt || a.startedAt) - (b.finishedAt || b.startedAt));
    while (asyncJobs.size > MAX_ASYNC_JOBS && done.length > 0) asyncJobs.delete(done.shift().jobId);
  };
  const summarizeAsyncJob = (job, includeResult = true) => ({
    jobId: job.jobId,
    action: job.action,
    status: job.status,
    startedAt: job.startedAt,
    finishedAt: job.finishedAt,
    elapsedMs: Math.max(0, (job.finishedAt || Date.now()) - job.startedAt),
    ...(job.status !== "running" ? {ok: job.ok === true} : {}),
    ...(includeResult && job.status !== "running" ? (job.ok ? {data: job.data} : {error: job.error, ...(job.data != null ? {data: job.data} : {})}) : {}),
  });
  const serialize = (domain, fn, signal = null) => {
    const key = String(domain || "default");
    const prev = mutationQueues.get(key) || Promise.resolve();
    const guarded = () => {
      if (signal?.aborted) throw Object.assign(new Error("控制连接已中止"), {name: "AbortError"});
      return fn();
    };
    const run = prev.then(guarded, guarded);
    const tail = run.catch(() => {});
    mutationQueues.set(key, tail);
    tail.finally(() => {
      if (mutationQueues.get(key) === tail) mutationQueues.delete(key);
    });
    return run;
  };

  async function dispatch(action, params = {}, connSignal = null) {
    switch (action) {
      case "list": {
        const snap = kernel.snapshot();
        return {...snap, studioOverrides: studioOverrideService.activeOverrides()};
      }
      case "read":
        return await kernel.readPluginSource(params.pluginId, params.expectedGenerationId);
      case "scaffold": {
        const reqTier = String(params.executionTier || "").trim();
        if (reqTier === "trusted-in-process") {
          throw new Error("安全拦截：控制总线禁止直接创建 trusted-in-process 插件");
        }
        const snap = await kernel.createLocalPlugin({
          id: params.id,
          name: params.name,
          description: params.description || "",
          template: params.template,
          executionTier: reqTier || "process-isolated",
        });
        const cleanId = String(params.id || "").trim().toLowerCase().replace(/[^a-z0-9._-]+/g, "-").replace(/^-+|-+$/g, "");
        return {
          ok: true,
          plugin: snap.plugins.find(p => p.id === cleanId) || null,
          generationId: snap.generationId,
        };
      }
      case "validate":
        return await kernel.validatePluginCandidate(params);
      case "apply":
        return await kernel.applyPluginSourceUpdate({
          pluginId: params.pluginId,
          manifest: params.manifest,
          files: params.files,
          note: params.note,
          dryRun: params.dryRun,
          expectedGenerationId: params.expectedGenerationId,
          confirmPolicyChange: params.confirmPolicyChange,
          summary: params.summary,
          fromControlBus: true,
          fromInstall: false,
        });
      case "patch":
        return await kernel.patchPluginFile({
          pluginId: params.pluginId,
          filePath: params.filePath ?? params.path,
          path: params.path ?? params.filePath,
          oldText: params.oldText,
          newText: params.newText,
          replaceAll: params.replaceAll,
          deleteFile: params.deleteFile,
          note: params.note,
          dryRun: params.dryRun,
          edits: params.edits,
          content: params.content,
          expectedGenerationId: params.expectedGenerationId,
          expectedSha256: params.expectedSha256,
          fromControlBus: true,
          fromInstall: false,
        });
      case "reload": {
        if (params.pluginId) {
          const res = await kernel.reloadPlugin(params.pluginId);
          return {plugin: res.plugin, generationId: res.generationId, generationSeq: res.generationSeq};
        }
        const snap = await kernel.boot();
        return {
          generationId: snap.generationId,
          generationSeq: snap.generationSeq,
          activeCount: snap.plugins.filter(p => p.status === "active").length,
        };
      }
      case "test":
        return await kernel.testPlugin(params);
      case "metrics":
        return kernel.metrics(params.pluginId);
      case "logs": {
        const snap = kernel.snapshot();
        const found = snap.plugins.find(p => p.id === String(params.pluginId || "").trim());
        if (!found) throw new Error(`未找到插件：${params.pluginId}`);
        return {
          pluginId: found.id,
          status: found.status,
          enabled: found.enabled,
          error: found.error,
          overriddenBuiltin: found.overriddenBuiltin,
          grantedCapabilities: found.grantedCapabilities,
          degradedOptional: found.degradedOptional,
          recentLogs: found.recentLogs,
        };
      }
      case "snapshots":
        return {
          pluginId: String(params.pluginId || "").trim(),
          snapshots: await kernel.listSourceSnapshots(params.pluginId),
        };
      case "rollback": {
        if (params.restoreBuiltin) {
          const res = await kernel.restoreBuiltinPlugin(params.pluginId);
          return {ok: true, restoredBuiltin: true, plugin: res.plugin};
        }
        const res = await kernel.rollbackSourceSnapshot(params.pluginId, params.snapshotId || null, params.expectedGenerationId);
        if (!res.ok) return res;
        return {ok: true, snapshotId: res.snapshotId, restoredVersion: res.restoredVersion, plugin: res.plugin};
      }
      case "installDeps":
        return await kernel.installPluginDependencies(params);
      case "testSdui":
        return await kernel.testPluginSdui(params);
      case "studioOverride":
        return await serialize("studioOverride", () => studioOverrideService.manage(params));
      case "testDriver":
        return await kernel.testPluginDriverOrTranslator(params);
      case "translateRequest":
        return await kernel.translateProviderRequest(params);
      case "translateResponse":
        return await kernel.translateProviderResponse(params);
      case "translateChunk":
        return await kernel.translateProviderChunk(params);
      case "listTranslators":
        return {translators: kernel.snapshot().translators};
      case "selfBuild": {
        const sbAct = String(params?.action || "status").trim().toLowerCase();
        const runSelfBuild = () => selfBuildService.manage({
          ...params,
          source: "agent",
          onHostInstallApk: options.onHostInstallApk || null,
          onHostStatus: options.onHostStatus || null,
          onHostCleanup: options.onHostCleanup || null,
        });
        return sbAct === "status" ? await runSelfBuild() : await serialize("selfBuild", runSelfBuild, connSignal);
      }
      case "selfBuildRequestRollback": {
        if (typeof options.onHostRollbackRequest !== "function") throw new Error("Android 回滚服务未连接");
        return await serialize("selfBuild", () => options.onHostRollbackRequest(), connSignal);
      }
      case "fileRead": {
        const target = await resolveSafeHomePath(params.path, {cwd: params.cwd, allowedRoot: kernel.home, enforcePolicyLeaves: true, accessMode: "read"});
        const res = await safeReadTextFile(target, {
          startLine: params.startLine ?? params.line,
          endLine: params.endLine,
          limit: params.limit,
          encoding: params.encoding,
        });
        return {
          path: target,
          encoding: res.encoding,
          lineEnding: res.lineEnding,
          startLine: res.startLine,
          endLine: res.endLine,
          lineCount: res.lineCount,
          totalLines: res.totalLines,
          totalBytes: res.totalBytes,
          truncated: res.truncated,
          sha256: res.sha256,
          content: res.numberedContent,
        };
      }
      case "fileEdit": {
        const target = await resolveSafeHomePath(params.path, {cwd: params.cwd, allowedRoot: kernel.home, enforcePolicyLeaves: true, accessMode: "write"});
        return await serialize(`file:${target}`, () => safeEditFile(target, {
          oldText: params.oldText,
          newText: params.newText,
          replaceAll: params.replaceAll,
          edits: params.edits,
          startLine: params.startLine,
          endLine: params.endLine,
          expectedSha256: params.expectedSha256,
          sessionId: params.sessionId || "agent-fs",
        }), connSignal);
      }
      case "fileCreate": {
        const target = await resolveSafeHomePath(params.path, {cwd: params.cwd, allowedRoot: kernel.home, allowMissing: true, enforcePolicyLeaves: true, accessMode: "write"});
        return await serialize(`file:${target}`, () => safeCreateFile(target, String(params.content ?? ""), {
          conflictPolicy: params.conflictPolicy || "fail_if_exists",
          encoding: params.encoding || "utf-8",
          lineEnding: params.lineEnding || "LF",
          mode: params.mode,
          sessionId: params.sessionId || "agent-fs",
        }), connSignal);
      }
      case "fileSearch": {
        const target = await resolveSafeHomePath(params.path, {cwd: params.cwd, allowedRoot: kernel.home, enforcePolicyLeaves: true, accessMode: "read"});
        return await streamSearchFile(target, {
          query: params.query,
          useRegex: Boolean(params.useRegex),
          caseSensitive: Boolean(params.caseSensitive),
          maxHits: params.maxHits,
        });
      }
      case "fileRevert": {
        const target = await resolveSafeHomePath(params.path, {cwd: params.cwd, allowedRoot: kernel.home, allowMissing: true, enforcePolicyLeaves: true, accessMode: "write"});
        return await serialize(`file:${target}`, () => revertFileCheckpoint({
          sessionId: params.sessionId || "agent-fs",
          checkpointId: String(params.checkpointId || ""),
          filePath: target,
        }), connSignal);
      }
      case "mobileStatus":
      case "mobileObserve":
      case "mobileBatch":
      case "mobileScreenshot":
      case "mobileUiTree":
      case "mobileTap":
      case "mobileSwipe":
      case "mobileType":
      case "mobileKey":
      case "mobileApp":
      case "mobileClipboard":
      case "mobileDevice":
      case "mobileIntent":
      case "mobileNotification":
      case "mobileSms":
      case "mobileContacts":
      case "mobilePhone":
      case "mobileData":
      case "mobileFiles":
      case "mobileHost": {
        if (typeof options.onMobileUse !== "function") {
          throw new Error("Android 手机操控桥接通道未就绪，请确认运行环境已连接到 PurrCat 宿主");
        }
        const mobileActionMap = {
          mobileStatus: "status", mobileObserve: "observe", mobileBatch: "batch", mobileScreenshot: "screenshot",
          mobileUiTree: "ui_tree", mobileTap: "tap", mobileSwipe: "swipe", mobileType: "type", mobileKey: "key",
          mobileApp: "app", mobileClipboard: "clipboard", mobileDevice: "device", mobileIntent: "intent",
          mobileNotification: "notification", mobileSms: "sms", mobileContacts: "contacts", mobilePhone: "phone",
          mobileData: "data", mobileFiles: "files", mobileHost: "host",
        };
        const mobileAction = mobileActionMap[action];
        const call = () => options.onMobileUse(mobileAction, params || {});
        if (mobileAction !== "status") return await serialize("mobile", call);
        const status = await call();
        return {
          ...status,
          linuxRuntime: {mode: status.runtimeMode || null, hubUid: process.getuid?.() ?? null, scope: "linux"},
        };
      }
      case "pcHosts":
      case "pcScreenshot":
      case "pcUiTree":
      case "pcWindow":
      case "pcMouse":
      case "pcKeyboard":
      case "pcShell":
      case "pcProcess":
      case "pcSystem":
      case "pcFiles":
      case "pcClipboard":
      case "pcBrowser":
      case "pcWake": {
        if (typeof options.onComputerUse !== "function") {
          throw new Error("Computer Use 控制通道未就绪，请确认 agent-hub 已初始化 computer-use-hub");
        }
        const pcActionMap = {
          pcHosts: "hosts", pcScreenshot: "screenshot", pcUiTree: "ui_tree", pcWindow: "window",
          pcMouse: "mouse", pcKeyboard: "keyboard", pcShell: "shell", pcProcess: "process",
          pcSystem: "system", pcFiles: "files", pcClipboard: "clipboard", pcBrowser: "browser", pcWake: "wake",
        };
        return await options.onComputerUse(pcActionMap[action], params || {});
      }
      case "browserTabs":
      case "browserNavigate":
      case "browserObserve":
      case "browserAct":
      case "browserEval": {
        if (typeof options.onInAppBrowser !== "function") {
          throw new Error("Android 内置浏览器桥接通道未就绪，请确认运行环境已连接到 PurrCat 宿主");
        }
        const browserActionMap = {
          browserTabs: "tabs",
          browserNavigate: "navigate",
          browserObserve: "observe",
          browserAct: "act",
          browserEval: "eval",
        };
        const subAct = String(params?.action || "").trim().toLowerCase();
        const bypassQueue = (action === "browserNavigate" && subAct === "handle_dialog") ||
          (action === "browserTabs" && (subAct === "list" || subAct === "get_visibility"));
        const exec = () => options.onInAppBrowser(browserActionMap[action], params || {});
        return bypassQueue ? await exec() : await serialize("browser", exec);
      }
      case "hostHealth": {
        const snap = kernel.snapshot();
        const extra = typeof options.onHealth === "function" ? await options.onHealth().catch(() => ({})) : {};
        return {
          ok: true,
          protocol: "galiais-ctl-v2",
          pid: process.pid,
          uptimeSec: Math.round(process.uptime()),
          generationId: snap.generationId,
          activePlugins: snap.plugins.filter(p => p.status === "active").length,
          delegationSupported: typeof options.onDelegate === "function",
          ...(extra && typeof extra === "object" ? extra : {}),
        };
      }
      case "delegateStart":
      case "delegateWait":
      case "delegateStatus":
      case "delegateList":
      case "delegateRun":
      case "delegateCancel":
      case "delegateRecord": {
        if (typeof options.onDelegate !== "function") throw new Error("跨 Agent 委派控制通道未就绪，请确认 agent-hub 已初始化");
        return await options.onDelegate(action, params || {});
      }
      case "sessionList":
      case "sessionRead": {
        if (typeof options.onSessionControl !== "function") throw new Error("跨会话读取控制通道未就绪，请确认 agent-hub 已初始化");
        return await options.onSessionControl(action, params || {});
      }
      case "skydiveStatus":
      case "skydiveConfig":
      case "skydiveGuide":
      case "skydiveConfirm":
      case "skydiveDecide":
      case "skydiveRun":
      case "skydiveTask": {
        const runSkydive = () => dispatchSkydiveAction(action, params || {}, {
          home: kernel.home,
          getGatewayPort: options.getGatewayPort,
          getGatewayToken: options.getGatewayToken,
          onMobileUse: options.onMobileUse,
          onComputerUse: options.onComputerUse,
        });
        return action === "skydiveRun" ? await serialize("skydive", runSkydive, connSignal) : await runSkydive();
      }
      case "jobStart": {
        const targetAction = String(params.action || "").trim();
        if (!targetAction || targetAction.startsWith("job")) throw new Error(`无效的异步目标动作：${targetAction || "空"}`);
        let runningCount = 0;
        for (const j of asyncJobs.values()) if (j.status === "running") runningCount++;
        if (runningCount >= 16) throw new Error("最多同时运行 16 个异步控制任务，请等待现有任务完成");
        const targetParams = params.params && typeof params.params === "object" ? params.params : {};
        const jobId = `job-${randomBytes(6).toString("hex")}`;
        const job = {
          jobId, action: targetAction, status: "running", startedAt: Date.now(), finishedAt: null,
          ok: false, data: null, error: null, waiters: new Set(),
        };
        asyncJobs.set(jobId, job);
        pruneAsyncJobs();
        Promise.resolve()
          .then(() => dispatch(targetAction, targetParams, null))
          .then(
            data => {
              job.data = data;
              job.ok = data?.ok !== false;
              job.status = job.ok ? "completed" : "failed";
              if (!job.ok) job.error = data?.error || `宿主控制命令失败，退出码 ${data?.exitCode ?? "未知"}`;
            },
            err => { job.ok = false; job.error = err?.message || String(err); job.status = "failed"; },
          )
          .finally(() => {
            job.finishedAt = Date.now();
            for (const w of job.waiters) w();
            job.waiters.clear();
            pruneAsyncJobs();
          });
        return summarizeAsyncJob(job, false);
      }
      case "jobWait": {
        const jobId = String(params.jobId || params.job_id || "").trim();
        const job = asyncJobs.get(jobId);
        if (!job) throw new Error(`未找到异步任务：${jobId}`);
        if (job.status !== "running") return summarizeAsyncJob(job, true);
        const rawSec = Number(params.timeoutSec ?? params.timeout_sec);
        const rawMs = Number(params.timeoutMs);
        const timeoutMs = Number.isFinite(rawMs) && rawMs > 0
          ? rawMs
          : (Number.isFinite(rawSec) && rawSec > 0 ? Math.round(rawSec * 1000) : 0);
        return await new Promise(resolve => {
          let timer = null;
          let settled = false;
          const cleanupWaiter = () => {
            if (timer) clearTimeout(timer);
            job.waiters.delete(onDone);
            connSignal?.removeEventListener?.("abort", onAbort);
          };
          const onDone = () => { if (settled) return; settled = true; cleanupWaiter(); resolve(summarizeAsyncJob(job, true)); };
          const onAbort = () => { if (settled) return; settled = true; cleanupWaiter(); resolve({...summarizeAsyncJob(job, false), aborted: true}); };
          if (connSignal?.aborted) { onAbort(); return; }
          job.waiters.add(onDone);
          connSignal?.addEventListener?.("abort", onAbort, {once: true});
          if (timeoutMs > 0) {
            timer = setTimeout(() => {
              if (settled) return;
              settled = true;
              cleanupWaiter();
              resolve({...summarizeAsyncJob(job, false), timedOut: true});
            }, timeoutMs);
          }
        });
      }
      case "jobStatus": {
        const jobId = String(params.jobId || params.job_id || "").trim();
        const job = asyncJobs.get(jobId);
        if (!job) throw new Error(`未找到异步任务：${jobId}`);
        return summarizeAsyncJob(job, true);
      }
      case "jobList": {
        const jobs = [...asyncJobs.values()].sort((a, b) => b.startedAt - a.startedAt).slice(0, 32).map(j => summarizeAsyncJob(j, false));
        return {jobs, runningCount: jobs.filter(j => j.status === "running").length};
      }
      case "toolchains":
      case "deps":
      case "compile": {
        if (typeof options.onToolchain !== "function") throw new Error("编译器与依赖控制通道未就绪");
        return await options.onToolchain(action, params || {});
      }
      default: {
        const ext = await handleExtendedControlAction(action, params || {}, {homeDir: process.env.HOME, fromControlBus: true, isPersonTurnRunning: options.isPersonTurnRunning});
        if (ext.handled) return ext.result;
        throw new Error(unknownActionMessage(action));
      }
    }
  }

  const server = net.createServer(conn => {
    const chunks = [];
    let totalBytes = 0;
    let handled = false;
    const connAbort = new AbortController();
    conn.setTimeout(30_000, () => { if (!handled && !conn.destroyed) conn.destroy(); });
    conn.on("error", () => { try { connAbort.abort(); } catch {} });
    conn.on("close", () => { try { connAbort.abort(); } catch {} });
    conn.on("data", chunk => {
      if (handled) return;
      const bufChunk = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
      totalBytes += bufChunk.length;
      if (totalBytes > MAX_CONTROL_FRAME_BYTES) {
        handled = true;
        if (!conn.destroyed) conn.end(JSON.stringify({ok: false, error: "控制通道单帧请求超出 32MB 上限"}) + "\n");
        return;
      }
      const nl = bufChunk.indexOf(10);
      if (nl < 0) {
        chunks.push(bufChunk);
        return;
      }
      handled = true;
      conn.setTimeout(0);
      chunks.push(bufChunk.subarray(0, nl));
      const line = Buffer.concat(chunks).toString("utf8");
      chunks.length = 0;
      let req;
      try { req = JSON.parse(line); } catch { conn.destroy(); return; }
      const reply = val => { if (!conn.destroyed) conn.end(JSON.stringify(val) + "\n"); };
      const reqTokenBuf = typeof req?.token === "string" ? Buffer.from(req.token, "utf8") : null;
      if (!reqTokenBuf || reqTokenBuf.length !== tokenBuf.length || !timingSafeEqual(reqTokenBuf, tokenBuf)) {
        reply({ok: false, error: "插件控制通道令牌无效"});
        return;
      }
      Promise.resolve()
        .then(() => dispatch(String(req.action || ""), req.params && typeof req.params === "object" ? req.params : {}, connAbort.signal))
        .then(data => reply({ok: true, data}))
        .catch(err => reply({ok: false, error: err?.message || String(err)}));
    });
  });

  await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(socketPath, resolve);
  });
  if (!isWinPipe && process.platform !== "win32") {
    try { await fs.chmod(socketPath, 0o600); }
    catch (err) { server.close(); throw err; }
  }
  kernel.agentControlAvailable = true;

  return {
    socketPath,
    tokenFile,
    token,
    dispatch,
    async close() {
      kernel.agentControlAvailable = false;
      await new Promise(resolve => server.close(() => resolve()));
      if (!isWinPipe) await fs.rm(socketPath, {force: true}).catch(() => {});
      await fs.rm(tokenFile, {force: true}).catch(() => {});
    },
  };
}
