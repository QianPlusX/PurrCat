import fs from "node:fs/promises";
import path from "node:path";
import {execFile} from "node:child_process";
import {promisify} from "node:util";
import {resolveSafeHomePath} from "./safe-file-io.mjs";
import {listAgyGrants, revokeAgyGrant} from "./agent-config.mjs";
import {
  resolveControlBaseEngine,
  resetAgentControlProfile,
  clearCapturedWireSnapshot,
} from "./agent-control.mjs";
import {
  captureFileCheckpoint,
  listFileCheckpoints,
  revertFileCheckpoint,
} from "./acp-driver.mjs";
import * as profileMgr from "./profile-manager.mjs";
import * as distroOps from "./distro-ops.mjs";
import * as ociPull from "./oci-pull.mjs";
import * as extSync from "./extension-sync.mjs";
import {inspectProject, inspectLinks, watchProjects, aggregateUsage, resolveResources} from "./super-maintenance.mjs";
import * as worktreeMgr from "./worktree-manager.mjs";
import * as envSsh from "./env-ssh-hub.mjs";
import * as toolchainHub from "./toolchain-hub.mjs";
import * as projectDeps from "./project-deps-hub.mjs";
import * as usageLedger from "./usage-ledger.mjs";
import {validateSduiTree} from "./plugin-validator.mjs";
import {localOnlyTarget, saveScreenshotArtifact} from "./galiais-ctl-client.mjs";
import {testRemoteEndpoint, probeAntigravityRemoteSsh} from "./native-remote-bridges.mjs";
import {discoverDesktopTargets, parseRemoteQrPayload} from "./remote-desktop-discovery.mjs";
import {
  searchAllEnginesHistory,
  listAntigravitySubagents,
  resolveAntigravitySubagentByHint,
  readAntigravityNativeTranscript,
} from "./history-search.mjs";
import {
  listOpenCodeSubagents,
  readOpenCodeSubagentTranscript,
  listOmpSubagents,
  readOmpSubagentTranscript,
  resolveNativeSubagentDescriptor,
} from "./subagent-history.mjs";
import {reviewToolAction} from "./ai-reviewer.mjs";
import {dispatchSkydiveAction} from "./skydive-control-ops.mjs";

const execFileAsync = promisify(execFile);

/**
 * Dispatches non-conversation host/ops RPC methods (PTY, debug, profiles, Linux distro/OCI,
 * extensions, maintenance, worktree/tickets, env/SSH, plugins, self-build, toolchains,
 * remote endpoints, history/subagents, grants, and action guardian).
 */
export function createOpsRpcDispatcher(ctx) {
  const {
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
    getPluginControlServer,
    remoteEndpointStore,
    baseEnv,
    getNetworkConfig,
    getUserGlobalEnv,
    setUserGlobalEnv,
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
  } = ctx;

  return async function dispatchOpsRpc(method, params) {
    const networkConfig = getNetworkConfig();
    const userGlobalEnv = getUserGlobalEnv();
    const pluginControlServer = getPluginControlServer();

    switch (method) {
      case "pty/open":
        return {handled: true, value: devTools.openPty(params, prepareNativeCli)};
      case "pty/write":
        return {handled: true, value: devTools.writePty(params)};
      case "pty/close":
        return {handled: true, value: devTools.closePty(params)};
      case "pty/resize":
        return {handled: true, value: devTools.resizePty(params)};
      case "pty/attach":
        return {handled: true, value: devTools.attachPty(params)};
      case "pty/list":
        return {handled: true, value: devTools.listPtys()};

      case "git/sshKey":
        return {handled: true, value: await devTools.ensureSshKey()};
      case "git/clone":
        return {handled: true, value: await devTools.cloneRepo(params)};

      case "ports/list":
        return {handled: true, value: await devTools.listListeningPorts(gatewayConfig.port > 0 ? [gatewayConfig.port] : [])};
      case "debug/metrics":
        return {handled: true, value: await debugHub.getMetrics()};
      case "debug/processes":
        return {handled: true, value: await debugHub.listProcesses(params || {})};
      case "debug/ports":
        return {handled: true, value: await debugHub.listPorts()};
      case "debug/logs":
        return {handled: true, value: await debugHub.readLogs(params || {})};
      case "debug/network":
        return {handled: true, value: await debugHub.networkProbe(params || {})};
      case "debug/system":
        return {handled: true, value: await debugHub.systemInfo()};

      case "profiles/clone":
        return {handled: true, value: await profileMgr.cloneAgentProfile({...params, profilesRoot: undefined, baseHome: HOME})};
      case "profiles/delete":
        if ([...activeTurns.keys(), ...busySessions.keys()].some(key => key.startsWith(`${params.profileId}:`))) {
          throw new Error("分身仍有任务运行，请先结束任务");
        }
        if (/^(pi|ag|oc|omp)_[a-z0-9_-]{1,29}$/.test(params.profileId)) stopDriver(params.profileId);
        if (isAgyCloneId(params.profileId) && profileRouters.has(params.profileId)) {
          await profileRouters.get(params.profileId).stop();
          profileRouters.delete(params.profileId);
        }
        {
          const removed = await profileMgr.deleteAgentProfile({profileId: params.profileId});
          for (const key of sessions.keys()) if (key.startsWith(`${removed.profileId}:`)) sessions.delete(key);
          await resetAgentControlProfile(removed.profileId, {home: HOME, inherit: true});
          await clearCapturedWireSnapshot(removed.profileId, {home: HOME});
          return {handled: true, value: removed};
        }
      case "profiles/readFile":
        return {handled: true, value: await profileMgr.readProfileConfigFile(params.baseEngineId, params.profileId, params.relFile || params.relPath, {baseHome: HOME})};
      case "profiles/writeFile":
        return {handled: true, value: await profileMgr.writeProfileConfigFile(params.baseEngineId, params.profileId, params.relFile || params.relPath, params.content, {baseHome: HOME})};
      case "profiles/copySession":
        for (const id of [params.sourceProfileId || params.sourceEngineId, params.targetProfileId || params.targetEngineId]) {
          const profile = profileMgr.resolveProfilePaths(id, {baseHome: HOME});
          if (!profile.isBase) {
            const info = await fs.lstat(path.join(profile.root, "profile.meta.json"));
            if (!info.isFile()) throw new Error("分身已删除或不存在");
          }
        }
        return {handled: true, value: await profileMgr.copySessionAcrossProfiles({...params, profilesRoot: undefined, includeImages: params.includeImages !== false, baseHome: HOME})};
      case "profiles/syncExtensions": {
        const paths = profileMgr.resolveProfilePaths(params.profileId, {baseHome: HOME});
        return {
          handled: true,
          value: await extSync.syncProfileExtensions({
            baseEngineId: params.baseEngineId,
            profilePaths: paths,
            registry: params.registry || params.extensions || {},
            secrets: params.secrets || {},
          }),
        };
      }
      case "linux/detectDistro":
        return {handled: true, value: await distroOps.detectDistro(params?.rootDir || params?.rootPrefix || "/")};
      case "linux/applyMirrors": {
        const targetRoot = params?.rootDir || params?.rootPrefix || "/";
        const distro = await distroOps.detectDistro(targetRoot);
        const files = distroOps.buildMirrorFiles(distro, params?.preset || "tuna", params?.customUrl || "");
        for (const f of files) {
          const absFile = targetRoot === "/" ? f.file : path.join(targetRoot, f.file.replace(/^\/+/, ""));
          await fs.mkdir(path.dirname(absFile), {recursive: true});
          await fs.writeFile(absFile, f.content, "utf8");
        }
        return {handled: true, value: {ok: true, distro, written: files.map(f => f.file)}};
      }
      case "linux/buildMirrorFiles": {
        const files = distroOps.buildMirrorFiles(
          {
            id: params?.distroId || "ubuntu",
            versionId: params?.version || "",
            codename: params?.codename || "",
            isMusl: Boolean(params?.isMusl),
          },
          params?.preset || "tuna",
          params?.customUrl || "",
        );
        return {handled: true, value: {ok: true, files}};
      }
      case "linux/extractArchive":
        return {
          handled: true,
          value: await ociPull.extractRootfsArchiveInStage({
            archivePath: params?.archivePath,
            destDir: params?.destDir,
          }),
        };
      case "linux/pkgExec": {
        const distro = await distroOps.detectDistro("/");
        const cmd = distroOps.buildPackageCommand(params?.pkgManager || params?.pm || distro.pkgManager, params?.action, params?.packages || []);
        const {stdout, stderr} = await execFileAsync(cmd[0], cmd.slice(1), {
          timeout: Math.min(300_000, Number(params?.timeoutMs || 180_000)),
          maxBuffer: 8 * 1024 * 1024,
          env: {...process.env, DEBIAN_FRONTEND: "noninteractive"},
        });
        return {handled: true, value: {ok: true, pkgManager: distro.pkgManager, stdout, stderr}};
      }
      case "linux/services": {
        if (!globalThis.__galiaisSvcSupervisor) globalThis.__galiaisSvcSupervisor = distroOps.createServiceSupervisor();
        const sup = globalThis.__galiaisSvcSupervisor;
        const act = String(params?.action || "list");
        if (act === "start") return {handled: true, value: await sup.startService(params.service, process.env)};
        if (act === "stop") return {handled: true, value: await sup.stopService(params.id)};
        if (act === "log" || act === "logs") {
          const text = await sup.readServiceLog(params.id);
          return {handled: true, value: {ok: true, log: text, logs: text}};
        }
        return {handled: true, value: {ok: true, services: sup.listServices()}};
      }
      case "linux/resolveLxcUrl":
        return {handled: true, value: {ok: true, url: await ociPull.resolveLxcRootfsUrl(params?.url || params?.indexUrl)}};
      case "linux/listDistroVersions":
        return {handled: true, value: await ociPull.listLxcDistroVersions(params || {})};
      case "linux/pullOci":
        return {
          handled: true,
          value: await ociPull.pullOciImageToRootfs({
            imageRef: params.imageRef || params.ref,
            destDir: params.destDir || params.targetDir,
            arch: params.arch || "arm64",
            tempDir: params.tempDir || path.join(HOME, ".galiais", "tmp", `oci-${Date.now()}`),
          }),
        };
      case "tcp/open":
        return {handled: true, value: await devTools.openTcp(params)};
      case "tcp/write":
        return {handled: true, value: devTools.writeTcp(params)};
      case "tcp/end":
        return {handled: true, value: devTools.endTcp(params)};
      case "tcp/close":
        return {handled: true, value: devTools.closeTcp(params)};

      case "extensions/sync":
        return {handled: true, value: await extSync.syncExtensions(params)};
      case "extensions/getBuiltinMcpMode":
        return {handled: true, value: {mode: await extSync.readBuiltinMcpMode()}};
      case "extensions/setBuiltinMcpMode":
        return {handled: true, value: await extSync.setBuiltinMcpMode(params?.mode)};
      case "hostControl/call": {
        if (!pluginControlServer?.dispatch) throw new Error("宿主控制总线未初始化");
        const action = String(params?.action || "").trim();
        if (!action) throw new Error("缺少 action。用 mobileStatus 检查手机权限，运行 galiais actions 查看全部动作。");
        const callerEngine = resolveControlBaseEngine(String(params?.engine || "").trim().toLowerCase());
        const target = localOnlyTarget(action, params?.params);
        if (callerEngine === "codex" && target) {
          const snap = await remoteEndpointStore.list({includeSecrets: false});
          const activeId = String(process.env.GALIAIS_CODEX_REMOTE_ENDPOINT || "").trim()
            || (snap.verified ? String(snap.activeByEngine?.codex || "").trim() : "");
          const ep = activeId ? (snap.endpoints || []).find(e => e.id === activeId && e.engine === "codex") : null;
          if (activeId && ep?.localOnlyGuard !== false) {
            throw new Error(`远端 Codex 会话已启用 localOnly 隔离，禁止调用仅限本机动作：${target}`);
          }
        }
        const actionParams = params?.params && typeof params.params === "object" ? params.params : {};
        let data = await pluginControlServer.dispatch(action, actionParams);
        if (data && typeof data === "object" && typeof data._mcpImageBase64 === "string" && data._mcpImageBase64.length > 0) {
          const saved = saveScreenshotArtifact(data._mcpImageBase64, {
            mimeType: data._mcpMimeType || "image/jpeg",
            prefix: action === "pcScreenshot" ? "pc" : "mobile",
            home: HOME,
          });
          const {_mcpImageBase64, _mcpMimeType, ...rest} = data;
          data = saved ? {...rest, imagePath: saved.imagePath, imageBytes: saved.bytes, imageMimeType: saved.mimeType} : rest;
        }
        return {handled: true, value: {ok: true, data}};
      }
      case "extensions/probeMcp":
        return {handled: true, value: await extSync.probeMcpServer(params)};
      case "extensions/listSkills":
        return {handled: true, value: await extSync.listDiscoveredSkills(params)};
      case "extensions/saveSkill":
        return {handled: true, value: await extSync.saveLocalSkill(params)};
      case "extensions/deleteSkill":
        return {handled: true, value: await extSync.deleteLocalSkill(params)};
      case "extensions/importSkillGitHub":
        return {
          handled: true,
          value: await extSync.importSkillFromGitHub({
            ...params,
            env: baseEnv(null, null),
            githubMirrorPrefix: networkConfig.githubMirrorPrefix,
          }),
        };
      case "extensions/importPluginGitHub":
        return {
          handled: true,
          value: await extSync.importPluginFromGitHub({
            ...params,
            env: baseEnv(null, null),
            githubMirrorPrefix: networkConfig.githubMirrorPrefix,
          }),
        };
      case "extensions/testHook":
        return {handled: true, value: await extSync.testHookCommand(params)};
      case "extensions/listSkillFiles":
        return {handled: true, value: await extSync.listSkillCompanionFiles(params)};
      case "extensions/installBuiltinPlugin":
        return {handled: true, value: await extSync.installBuiltinPluginFiles(params)};
      case "extensions/uninstallPlugin":
        return {handled: true, value: await extSync.uninstallPluginFiles(params)};

      case "maintenance/resources":
        return {handled: true, value: await resolveResources(params)};
      case "maintenance/usage": {
        const {since, until = Date.now()} = params;
        if (!Number.isSafeInteger(since) || !Number.isSafeInteger(until) || since < 0 || until < since || until - since > 93 * 86400000)
          throw new Error("统计时间范围无效");
        return {handled: true, value: aggregateUsage(await usageLedger.readAllUsageRecords(since), {...params, until})};
      }
      case "maintenance/inspect":
        return {handled: true, value: await inspectProject(params)};
      case "maintenance/links":
        return {handled: true, value: await inspectLinks(params)};
      case "maintenance/watch":
        return {handled: true, value: await watchProjects(params.projects, id => notify("maintenance/changed", {id}))};
      case "worktree/probe":
        return {handled: true, value: await worktreeMgr.probeWorkspaceGit(params)};
      case "worktree/prepare":
        return {handled: true, value: await worktreeMgr.prepareWorktree(params)};
      case "workspace/diff":
        return {handled: true, value: await worktreeMgr.diffWorkspace(params)};
      case "worktree/diff":
        return {handled: true, value: await worktreeMgr.diffWorktree(params)};
      case "worktree/verify":
        return {handled: true, value: await worktreeMgr.verifyWorktree(params)};
      case "worktree/inspect":
        return {handled: true, value: await worktreeMgr.inspectDelivery(params)};
      case "worktree/merge":
        return {handled: true, value: await worktreeMgr.mergeWorktree(params)};
      case "worktree/discard":
        return {handled: true, value: await worktreeMgr.discardWorktree(params)};
      case "tickets/save":
        return {handled: true, value: await worktreeMgr.saveTicketRecord(params.ticket || params, params.expectedRevision)};
      case "tickets/list": {
        const report = params.migrate ? {invalid: 0} : null;
        return {handled: true, value: {tickets: await worktreeMgr.listTicketRecords(report), ...report}};
      }
      case "tickets/delete":
        return {handled: true, value: await worktreeMgr.deleteTicketRecord(params.ticketId, params.revision)};

      case "env/validateShell":
        return {handled: true, value: await envSsh.validateShellSnippet(params)};
      case "env/sync": {
        const res = await envSsh.syncEnvironment(params);
        setUserGlobalEnv(await envSsh.loadEffectiveUserEnv());
        await extSync.refreshCodexEnvironment();
        return {handled: true, value: res};
      }
      case "env/effective":
        return {handled: true, value: {env: await envSsh.loadEffectiveUserEnv(params.cwd, process.env.PATH || "")}};
      case "env/snapshot":
        return {handled: true, value: await envSsh.getRuntimeEnvSnapshot({cwd: params.cwd, extraEnv: baseEnv(null, null)})};
      case "env/readDotEnv":
        return {handled: true, value: await envSsh.readProjectDotEnv(params)};
      case "env/writeDotEnv":
        return {handled: true, value: await envSsh.writeProjectDotEnv(params)};
      case "env/discoverLocal":
        return {handled: true, value: await envSsh.discoverLocalEnv()};
      case "env/readLocalForImport":
        return {handled: true, value: await envSsh.readLocalEnvForImport(params)};

      case "ssh/sync":
        return {handled: true, value: await envSsh.syncSshHosts(params)};
      case "ssh/listKeys":
        return {handled: true, value: await envSsh.listSshKeys()};
      case "ssh/generateKey":
        return {handled: true, value: await envSsh.generateSshKey(params)};
      case "ssh/importKey":
        return {handled: true, value: await envSsh.importSshKey(params)};
      case "ssh/deleteKey":
        return {handled: true, value: await envSsh.deleteSshKey(params)};
      case "ssh/test":
        return {handled: true, value: await envSsh.testSshHost({...params, env: baseEnv(null, null)})};
      case "ssh/deployKey":
        return {handled: true, value: await envSsh.deploySshKey({...params, env: baseEnv(null, null)})};
      case "ssh/exec":
        return {handled: true, value: await envSsh.execSshCommand({...params, env: baseEnv(null, null)})};
      case "ssh/listTunnels":
        return {handled: true, value: envSsh.listSshTunnels()};
      case "ssh/startTunnel":
        return {handled: true, value: await envSsh.startSshTunnel({...params, env: baseEnv(null, null)})};
      case "ssh/stopTunnel":
        return {handled: true, value: envSsh.stopSshTunnel(params)};
      case "ssh/verifyKeyPassphrase":
        return {handled: true, value: await envSsh.verifySshKeyPassphrase(params)};
      case "ssh/knownHosts":
        return {handled: true, value: await envSsh.listKnownHosts()};
      case "ssh/removeKnownHost":
        return {handled: true, value: await envSsh.removeKnownHost(params)};
      case "ssh/sftpList":
        return {handled: true, value: await envSsh.sftpList({...params, env: baseEnv(null, null)})};
      case "ssh/transfers":
        return {handled: true, value: envSsh.listSftpTransfers()};
      case "ssh/startTransfer":
        return {handled: true, value: envSsh.startSftpTransfer({...params, env: baseEnv(null, null)})};
      case "ssh/cancelTransfer":
        return {handled: true, value: envSsh.cancelSftpTransfer(params)};
      case "ssh/sftpRename":
        return {handled: true, value: await envSsh.sftpRename({...params, env: baseEnv(null, null)})};
      case "ssh/sftpChmod":
        return {handled: true, value: await envSsh.sftpChmod({...params, env: baseEnv(null, null)})};
      case "ssh/sftpReadText":
        return {handled: true, value: await envSsh.sftpReadText({...params, env: baseEnv(null, null)})};
      case "ssh/sftpWriteText":
        return {handled: true, value: await envSsh.sftpWriteText({...params, env: baseEnv(null, null)})};
      case "ssh/sftpUpload":
        return {handled: true, value: await envSsh.sftpUpload({...params, env: baseEnv(null, null)})};
      case "ssh/sftpDownload":
        return {handled: true, value: await envSsh.sftpDownload({...params, env: baseEnv(null, null)})};
      case "ssh/sftpMkdir":
        return {handled: true, value: await envSsh.sftpMkdir({...params, env: baseEnv(null, null)})};
      case "ssh/sftpDelete":
        return {handled: true, value: await envSsh.sftpDelete({...params, env: baseEnv(null, null)})};

      case "plugins/list":
        return {handled: true, value: {...pluginKernel.snapshot(), studioOverrides: studioOverrideService.activeOverrides()}};
      case "plugins/toggle":
        return {handled: true, value: await pluginKernel.togglePlugin(params.pluginId, params.enabled)};
      case "plugins/updateSettings":
        return {handled: true, value: await pluginKernel.updateSettings(params.pluginId, params.settings, params.expectedGenerationId)};
      case "plugins/updateGrants":
        return {handled: true, value: await pluginKernel.updateGrants(params.pluginId, params.grantedCapabilities, params.expectedGenerationId)};
      case "plugins/setSafeMode":
        return {handled: true, value: await pluginKernel.setSafeMode(params.enabled)};
      case "plugins/rollback":
        return {handled: true, value: await pluginKernel.rollbackLastKnownGood()};
      case "plugins/reload":
        return {handled: true, value: await pluginKernel.boot()};
      case "plugins/invokeRpc":
        return {handled: true, value: await pluginKernel.invokeOwnedRpc(params)};
      case "plugins/runCommand":
        return {handled: true, value: await pluginKernel.runCommand(params)};
      case "plugins/renderPanel":
        return {handled: true, value: await pluginKernel.renderPanel(params)};
      case "plugins/createLocal":
        return {handled: true, value: await pluginKernel.createLocalPlugin(params)};
      case "plugins/removeLocal":
        return {handled: true, value: await pluginMarket.removeInstalled(params)};
      case "plugins/botEvent": {
        if (params.expectedGenerationId !== pluginKernel.generationId) throw new Error("插件已变化");
        const {phase, mode, pass} = params;
        const engineId = validateAgentId(params.engineId);
        if (!["started", "completed", "failed"].includes(phase) ||
            !["PARALLEL", "RELAY", "PANEL", "DEBATE", "ARENA"].includes(mode) ||
            !Number.isInteger(pass) || pass < 1 || pass > 3) throw new Error("无效的 Bot 事件");
        pluginKernel.emitObserve("bot." + phase, {phase, engineId, mode, pass});
        return {handled: true, value: {ok: true}};
      }
      case "plugins/metrics":
        return {handled: true, value: pluginKernel.metrics(params.pluginId)};
      case "plugins/validateSdui":
        return {handled: true, value: validateSduiTree(params.tree)};
      case "plugins/market/list":
        return {handled: true, value: await pluginMarket.list()};
      case "plugins/market/inspect":
        return {handled: true, value: await pluginMarket.inspect(params)};
      case "plugins/market/subscribe":
        return {handled: true, value: await pluginMarket.subscribe(params)};
      case "plugins/market/remove":
        return {handled: true, value: await pluginMarket.remove(params)};
      case "plugins/market/refresh":
        return {handled: true, value: await pluginMarket.refresh(params)};
      case "plugins/market/policy":
        return {handled: true, value: await pluginMarket.updatePolicy(params)};
      case "plugins/market/update":
        return {handled: true, value: await pluginMarket.autoUpdate({refresh: true})};
      case "plugins/previewBundle":
        return {handled: true, value: await pluginMarket.preview(params)};
      case "plugins/installBundle":
        return {handled: true, value: await pluginMarket.install(params)};
      case "plugins/exportBundle":
        return {handled: true, value: await pluginMarket.exportBundle(params)};
      case "plugins/reloadPlugin":
        return {handled: true, value: await pluginKernel.reloadPlugin(params.pluginId)};
      case "plugins/readSource":
        return {handled: true, value: await pluginKernel.readPluginSource(params.pluginId, params.expectedGenerationId)};
      case "plugins/validate":
        return {handled: true, value: await pluginKernel.validatePluginCandidate(params || {})};
      case "plugins/applySource":
        if (!params?.dryRun && (typeof params?.expectedGenerationId !== "string" || !params.expectedGenerationId.trim())) {
          throw new Error("缺少插件版本标识，请重新载入源码");
        }
        return {handled: true, value: await pluginKernel.applyPluginSourceUpdate(params || {})};
      case "plugins/patchFile":
        if (!params?.dryRun && (typeof params?.expectedGenerationId !== "string" || !params.expectedGenerationId.trim())) {
          throw new Error("缺少插件版本标识，请重新载入源码");
        }
        return {handled: true, value: await pluginKernel.patchPluginFile(params || {})};
      case "plugins/runBeforePrompt":
        return {
          handled: true,
          value: await pluginKernel.runBeforePromptHooks({
            agentId: String(params?.agentId || ""),
            sessionId: String(params?.sessionId || ""),
            cwd: String(params?.cwd || ""),
            text: String(params?.text || ""),
          }),
        };
      case "plugins/runAfterResponse":
        return {
          handled: true,
          value: await pluginKernel.runAfterResponseHooks({
            agentId: String(params?.agentId || ""),
            sessionId: String(params?.sessionId || ""),
            cwd: String(params?.cwd || ""),
            text: String(params?.text || ""),
            stopReason: String(params?.stopReason || "end_turn"),
          }),
        };
      case "plugins/emitSessionEvent": {
        const phase = String(params?.phase || "").trim();
        if (!["started", "completed", "failed"].includes(phase)) throw new Error("无效会话事件阶段");
        pluginKernel.emitObserve(`session.${phase}`, {
          agentId: String(params?.agentId || ""),
          sessionId: String(params?.sessionId || ""),
          cwd: String(params?.cwd || ""),
          ...(params?.error ? {error: String(params.error).slice(0, 300)} : {}),
        });
        return {handled: true, value: {ok: true}};
      }
      case "plugins/snapshots":
        return {handled: true, value: {snapshots: await pluginKernel.listSourceSnapshots(params.pluginId)}};
      case "plugins/rollbackSnapshot":
        return {handled: true, value: await pluginKernel.rollbackSourceSnapshot(params.pluginId, params.snapshotId || null, params.expectedGenerationId)};
      case "plugins/restoreBuiltin":
        return {handled: true, value: await pluginKernel.restoreBuiltinPlugin(params.pluginId)};
      case "plugins/test":
        return {handled: true, value: await pluginKernel.testPlugin(params || {})};
      case "plugins/renderSurface":
        return {handled: true, value: await pluginKernel.renderSurface(params || {})};
      case "plugins/renderSlot":
        return {handled: true, value: await pluginKernel.renderSlot(params || {})};
      case "plugins/testSdui":
        return {handled: true, value: await pluginKernel.testPluginSdui(params || {})};
      case "plugins/installDeps":
        return {handled: true, value: await pluginKernel.installPluginDependencies(params || {})};
      case "plugins/studioOverride":
        return {handled: true, value: await studioOverrideService.manage(params || {})};
      case "plugins/testDriver":
        return {handled: true, value: await pluginKernel.testPluginDriverOrTranslator(params || {})};
      case "plugins/invokeDriver":
        return {
          handled: true,
          value: await pluginKernel.invokePluginDriver({
            ...(params || {}),
            onEvent: ev => notify("plugins/driverEvent", {driverId: params?.driverId || "", sessionId: params?.sessionId || "", event: ev}),
          }),
        };
      case "plugins/driverModels":
        if (params.botBinding != null && params.botBinding !== pluginKernel.botDriverBinding(params.driverId)) {
          throw new Error("Bot 驱动已变化，请重新选择插件");
        }
        return {handled: true, value: {models: await pluginKernel.listPluginDriverModels(params.driverId)}};

      case "selfBuild/getConfig":
        return {handled: true, value: await selfBuildService.getConfig()};
      case "selfBuild/saveConfig":
        return {handled: true, value: await selfBuildService.saveConfig(params || {})};
      case "selfBuild/status":
        return {
          handled: true,
          value: await selfBuildService.manage({
            ...(params || {}),
            action: "status",
            source: "ui",
            onHostStatus: () => askClient("selfBuild/hostStatus", {}),
          }),
        };
      case "selfBuild/bootstrap":
        return {
          handled: true,
          value: await selfBuildService.manage({
            ...(params || {}),
            action: "bootstrap",
            source: "ui",
            onHostStatus: () => askClient("selfBuild/hostStatus", {}),
          }),
        };
      case "selfBuild/build":
        return {handled: true, value: await selfBuildService.manage({...(params || {}), action: "build", source: "ui"})};
      case "selfBuild/buildAndApply":
        return {
          handled: true,
          value: await selfBuildService.manage({
            ...(params || {}),
            action: "build_and_apply",
            source: "ui",
            confirmInstall: true,
            onHostInstallApk: (apkPath, opts = {}) => askClient("selfBuild/installApk", {
              apkPath,
              requireConfirmation: opts?.requireConfirmation === true,
              details: String(opts?.details || ""),
              deferUntilIdle: opts?.deferUntilIdle === true,
              target: opts.target,
              expectedSha256: opts.expectedSha256,
            }),
          }),
        };
      case "selfBuild/apply":
        return {
          handled: true,
          value: await selfBuildService.manage({
            ...(params || {}),
            action: "apply",
            source: "ui",
            onHostInstallApk: (apkPath, opts = {}) => askClient("selfBuild/installApk", {
              apkPath,
              requireConfirmation: opts?.requireConfirmation === true,
              details: String(opts?.details || ""),
              deferUntilIdle: opts?.deferUntilIdle === true,
              target: opts.target,
              expectedSha256: opts.expectedSha256,
            }),
          }),
        };
      case "selfBuild/rollback":
        return {
          handled: true,
          value: await selfBuildService.manage({
            ...(params || {}),
            action: "rollback",
            source: "ui",
            onHostRollbackApk: () => askClient("selfBuild/hostRollback", {}),
          }),
        };
      case "selfBuild/cleanup":
        return {
          handled: true,
          value: await selfBuildService.manage({
            ...(params || {}),
            action: "cleanup",
            source: "ui",
            onHostCleanup: () => askClient("selfBuild/hostCleanup", {}),
          }),
        };
      case "mobileUse/execute":
        return {
          handled: true,
          value: await askClient("mobileUse/execute", {
            action: String(params?.action || "status"),
            params: params?.params && typeof params.params === "object" ? params.params : {},
          }),
        };
      case "browser/execute":
        return {
          handled: true,
          value: await askClient("browser/execute", {
            action: String(params?.action || "tabs"),
            params: params?.params && typeof params.params === "object" ? params.params : {},
          }),
        };

      case "files/listCheckpoints": {
        const baseCwd = await resolveSafeHomePath(String(params?.cwd || path.join(HOME, "workspace")), {
          cwd: HOME, allowedRoot: HOME, allowMissing: true,
        });
        const rawPath = String(params?.filePath || "").trim();
        const target = rawPath
          ? await resolveSafeHomePath(rawPath, {cwd: baseCwd, allowedRoot: HOME, allowMissing: true})
          : "";
        const checkpoints = await listFileCheckpoints({
          sessionId: String(params?.sessionId || "default"),
          filePath: target,
        });
        return {handled: true, value: {checkpoints}};
      }

      case "files/revertCheckpoint": {
        const baseCwd = await resolveSafeHomePath(String(params?.cwd || path.join(HOME, "workspace")), {
          cwd: HOME, allowedRoot: HOME, allowMissing: false,
        });
        const rawPath = String(params?.filePath || "").trim();
        if (!rawPath) throw new Error("缺少要回滚的文件路径");
        const target = await resolveSafeHomePath(rawPath, {cwd: baseCwd, allowedRoot: HOME, allowMissing: true});
        const sid = String(params?.sessionId || "default");
        try {
          return {
            handled: true,
            value: await revertFileCheckpoint({
              sessionId: sid,
              checkpointId: String(params?.checkpointId || ""),
              filePath: target,
            }),
          };
        } catch (cpErr) {
          // 无独立文件检查点时（例如 Codex/Claude 通过 CLI 直接修改），尝试在 Git 工作区回退该单文件（先备份当前版保证可逆）
          const rel = path.relative(baseCwd, target);
          if (!rel || rel === "." || rel.startsWith("..") || path.isAbsolute(rel)) {
            throw new Error(`未找到「${path.basename(target)}」的修改前快照且文件不在当前项目工作目录内：${cpErr.message}`);
          }
          try {
            await execFileAsync("git", ["rev-parse", "--is-inside-work-tree"], {cwd: baseCwd, timeout: 4000});
            const undoCp = await captureFileCheckpoint(target, {sessionId: sid}).catch(() => null);
            await execFileAsync("git", ["checkout", "--", rel], {cwd: baseCwd, timeout: 8000});
            return {
              handled: true,
              value: {
                reverted: true,
                action: "git_restored",
                filePath: target,
                undoCheckpointId: undoCp?.id || null,
              },
            };
          } catch {
            throw new Error(`未找到「${path.basename(target)}」的修改前快照且当前目录非 Git 跟踪文件：${cpErr.message}`);
          }
        }
      }

      case "computerUse/hosts":
        return {handled: true, value: await computerUseHub.hosts(params || {}, {origin: "ui"})};

      case "computerUse/execute":
        return {handled: true, value: await computerUseHub.execute(String(params?.action || ""), params?.params || {}, {origin: "ui"})};

      case "toolchains/list": {
        const hostCanApt = await askClient("toolchains/aptStatus", {}).then(r => Boolean(r?.aptWritable)).catch(() => false);
        return {handled: true, value: await toolchainHub.listToolchains(HOME, {hasHostAptBridge: hostCanApt})};
      }

      case "toolchains/versions":
        return {handled: true, value: await toolchainHub.fetchAvailableVersions({home: HOME, id: String(params?.id || ""), refresh: params?.refresh === true})};

      case "toolchains/install":
        return {
          handled: true,
          value: await toolchainHub.installToolchain({
            home: HOME, id: String(params?.id || ""), version: String(params?.version || ""),
            setDefault: params?.setDefault !== false, extraTargets: params?.extraTargets || [],
            aptComponents: params?.aptComponents || [],
            onProgress: evt => notify("toolchains/progress", evt),
            onAptExec: req => askClient("toolchains/aptExec", req),
          }),
        };

      case "toolchains/use": {
        const hostCanApt = await askClient("toolchains/aptStatus", {}).then(r => Boolean(r?.aptWritable)).catch(() => false);
        return {handled: true, value: await toolchainHub.useToolchainVersion({home: HOME, id: String(params?.id || ""), version: String(params?.version || ""), hasHostAptBridge: hostCanApt})};
      }

      case "toolchains/uninstall": {
        const hostCanApt = await askClient("toolchains/aptStatus", {}).then(r => Boolean(r?.aptWritable)).catch(() => false);
        return {handled: true, value: await toolchainHub.uninstallToolchain({home: HOME, id: String(params?.id || ""), version: String(params?.version || ""), hasHostAptBridge: hostCanApt})};
      }

      case "toolchains/cancel":
        notify("toolchains/cancelApt", {});
        return {handled: true, value: toolchainHub.cancelActiveOperations()};

      case "toolchains/mirrorPreset":
        return {handled: true, value: await toolchainHub.applyMirrorPreset({home: HOME, preset: String(params?.preset || "cn")})};

      case "toolchains/caches":
        return {handled: true, value: await toolchainHub.getCacheStats(HOME)};

      case "toolchains/cleanCaches":
        return {handled: true, value: await toolchainHub.cleanCaches({home: HOME, ids: Array.isArray(params?.ids) ? params.ids : [], onAptExec: req => askClient("toolchains/aptExec", req)})};

      case "deps/scan":
        return {handled: true, value: await projectDeps.scanProjectDeps({home: HOME, cwd: params?.cwd})};

      case "deps/run":
        return {
          handled: true,
          value: await projectDeps.runProjectDepAction({
            home: HOME, cwd: params?.cwd, ecosystem: params?.ecosystem,
            action: params?.action || "install", packages: params?.packages || [], dev: params?.dev === true,
            onProgress: evt => notify("toolchains/progress", evt),
          }),
        };

      case "deps/apt":
        return {
          handled: true,
          value: await projectDeps.runAptAction({
            home: HOME, action: params?.action || "list", query: params?.query || "", packages: params?.packages || [],
            onProgress: evt => notify("toolchains/progress", evt),
            onAptExec: req => askClient("toolchains/aptExec", req),
          }),
        };

      case "compile/run":
        return {
          handled: true,
          value: await projectDeps.runCompile({
            home: HOME, cwd: params?.cwd, ecosystem: params?.ecosystem, command: params?.command,
            args: params?.args, targetOs: params?.targetOs, targetArch: params?.targetArch,
            outputPath: params?.outputPath, file: params?.file,
            onProgress: evt => notify("toolchains/progress", evt),
          }),
        };

      case "remote/list":
        return {handled: true, value: await remoteEndpointStore.list({includeSecrets: false})};

      case "remote/discover":
        return {handled: true, value: await discoverDesktopTargets({home: HOME})};

      case "remote/parseQr":
        return {handled: true, value: parseRemoteQrPayload(String(params?.raw || ""))};

      case "remote/upsert":
        return {handled: true, value: await remoteEndpointStore.upsert(params || {})};

      case "remote/remove":
        return {handled: true, value: await remoteEndpointStore.remove(String(params?.id || ""), params || {})};

      case "remote/setActive":
        return {handled: true, value: await remoteEndpointStore.setActive(String(params?.engine || ""), String(params?.endpointId || "").trim() || null, params || {})};

      case "remote/test": {
        const ep = params?.endpoint && typeof params.endpoint === "object"
          ? params.endpoint
          : await remoteEndpointStore.get(String(params?.id || ""));
        if (!ep) throw new Error("找不到要探测的远端端点");
        return {handled: true, value: await testRemoteEndpoint(ep)};
      }

      case "remote/probeAntigravitySsh": {
        const ep = params?.endpoint && typeof params.endpoint === "object"
          ? params.endpoint
          : await remoteEndpointStore.get(String(params?.id || ""));
        if (!ep) throw new Error("找不到 Antigravity SSH 远端端点");
        return {handled: true, value: await probeAntigravityRemoteSsh(ep)};
      }

      case "remote/controlStart": {
        const eng = String(params?.engine || "antigravity");
        const bin = eng === "antigravity" ? antigravityInstallation.binary : (params?.binary || "claude");
        return {
          handled: true,
          value: await nativeRemoteControlDaemons.start({
            engine: eng,
            binary: bin,
            cwd: params?.cwd || path.join(HOME, "workspace"),
            env: baseEnv(manifests.get(eng) || null, null, networkConfig, userGlobalEnv),
            extraArgs: Array.isArray(params?.extraArgs) ? params.extraArgs : [],
          }),
        };
      }

      case "remote/controlStop":
        return {handled: true, value: nativeRemoteControlDaemons.stop(String(params?.engine || "antigravity"))};

      case "remote/controlStatus":
        return {handled: true, value: nativeRemoteControlDaemons.status(params?.engine ? String(params.engine) : null)};

      case "history/search": {
        const result = await searchAllEnginesHistory({
          query: String(params?.query || ""),
          engines: Array.isArray(params?.engines) ? params.engines : ["antigravity", "claude", "codex"],
          limit: Number(params?.limit) || 30,
          home: HOME,
        });
        if (Array.isArray(result?.results) && result.results.some(r => r?.engine === "antigravity")) {
          const agyStored = await listStoredSessions("antigravity").catch(() => []);
          const byRemote = new Map();
          const byLocal = new Map();
          for (const s of agyStored) {
            if (s?.id) byLocal.set(s.id, s);
            if (s?.remoteSessionId) byRemote.set(s.remoteSessionId, s);
          }
          result.results = result.results.map(r => {
            if (r?.engine !== "antigravity") return r;
            const matched = byLocal.get(r.sessionId) || byRemote.get(r.sessionId);
            if (!matched) return {...r, remoteSessionId: r.sessionId, localMatched: false};
            return {
              ...r,
              sessionId: matched.id,
              remoteSessionId: matched.remoteSessionId || r.sessionId,
              title: matched.title && matched.title !== "新会话" ? matched.title : r.title,
              cwd: matched.cwd || r.cwd,
              localMatched: true,
            };
          });
        }
        return {handled: true, value: result};
      }

      case "agy/compactDb": {
        const args = ["conversations", "compact"];
        if (params?.dryRun === true) args.push("--dry-run");
        else args.push("--yes");
        if (params?.deleteBackups === true) args.push("--delete-backups");
        if (params?.undo === true) args.push("--undo");
        if (Array.isArray(params?.ids)) {
          for (const cid of params.ids.slice(0, 32)) {
            const s = String(cid || "").trim();
            if (/^[a-zA-Z0-9._-]{1,128}$/.test(s)) args.push(s);
          }
        }
        const targetAgent = isAgyEngine(params?.agentId) ? String(params.agentId) : "antigravity";
        const env = baseEnv(manifests.get(targetAgent) || manifests.get("antigravity") || null, null, networkConfig, userGlobalEnv);
        const {stdout, stderr} = await execFileAsync(antigravityInstallation.binary, args, {timeout: 60_000, maxBuffer: 2 * 1024 * 1024, env});
        return {handled: true, value: {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim()}};
      }

      case "subagents/list": {
        const targetAgent = String(params?.agentId || "").trim();
        if (!targetAgent) throw new Error("缺少 Agent 标识，无法枚举子代理");
        const record = params?.sessionId
          ? await loadStoredSession(targetAgent, String(params.sessionId)).catch(() => null)
          : null;
        const remoteSessionId = String(params?.sessionId ? record?.remoteSessionId || "" : params?.remoteSessionId || "").trim();
        if (!remoteSessionId) return {handled: true, value: {subagents: []}};
        const baseEngine = manifests.get(targetAgent)?.baseEngineId || targetAgent;
        const limit = Number(params?.limit) || 60;
        if (baseEngine === "opencode2") {
          const databaseFile = openCodeDatabaseForAgent(targetAgent);
          if (!databaseFile) return {handled: true, value: {subagents: []}};
          return {
            handled: true,
            value: {
              subagents: await listOpenCodeSubagents({databaseFile, parentSessionId: remoteSessionId, limit}),
            },
          };
        }
        if (baseEngine === "omp") {
          return {
            handled: true,
            value: {
              subagents: await listOmpSubagents({
                agentDir: ompAgentDirectoryForAgent(targetAgent),
                parentSessionId: remoteSessionId,
                limit,
              }),
            },
          };
        }
        return {handled: true, value: {subagents: []}};
      }

      case "subagents/messages": {
        const targetAgent = String(params?.agentId || "").trim();
        if (!targetAgent) throw new Error("缺少 Agent 标识，无法读取子代理轨迹");
        const record = params?.sessionId
          ? await loadStoredSession(targetAgent, String(params.sessionId)).catch(() => null)
          : null;
        const remoteSessionId = String(params?.sessionId ? record?.remoteSessionId || "" : params?.remoteSessionId || "").trim();
        if (!remoteSessionId) return {handled: true, value: {subagentId: null, title: null, role: null, messages: []}};
        const baseEngine = manifests.get(targetAgent)?.baseEngineId || targetAgent;
        const hints = {
          subagentId: params?.subagentId,
          role: params?.role,
          prompt: params?.prompt,
          title: params?.title,
        };
        const limit = Number(params?.limit) || 240;
        if (baseEngine === "opencode2") {
          const databaseFile = openCodeDatabaseForAgent(targetAgent);
          if (!databaseFile) return {handled: true, value: {subagentId: null, title: null, role: null, messages: []}};
          let descriptor = null;
          const rawSessionId = String(hints.subagentId || "").trim();
          const hasOpenCodeSessionId = /^ses_[A-Za-z0-9]+$/.test(rawSessionId);
          if (!hasOpenCodeSessionId && (hints.role || hints.prompt || hints.title)) {
            const listed = await listOpenCodeSubagents({databaseFile, parentSessionId: remoteSessionId, limit: 100});
            descriptor = resolveNativeSubagentDescriptor(listed, hints);
          }
          const targetId = String((hasOpenCodeSessionId ? rawSessionId : descriptor?.id) || "").trim();
          if (!targetId) return {handled: true, value: {subagentId: null, title: null, role: null, messages: []}};
          const res = await readOpenCodeSubagentTranscript({databaseFile, parentSessionId: remoteSessionId, sessionId: targetId, limit});
          return {handled: true, value: {subagentId: res.sessionId, title: res.title || descriptor?.title || null, role: res.role || null, messages: res.messages}};
        }
        if (baseEngine === "omp") {
          const agentDir = ompAgentDirectoryForAgent(targetAgent);
          let descriptor = null;
          if (!hints.subagentId && (hints.role || hints.prompt || hints.title)) {
            const listed = await listOmpSubagents({agentDir, parentSessionId: remoteSessionId, limit: 100});
            descriptor = resolveNativeSubagentDescriptor(listed, hints);
          }
          const targetId = String(hints.subagentId || descriptor?.id || "").trim();
          if (!targetId) return {handled: true, value: {subagentId: null, title: null, role: null, messages: []}};
          const res = await readOmpSubagentTranscript({
            agentDir,
            parentSessionId: remoteSessionId,
            subagentId: targetId,
            limit,
          });
          return {handled: true, value: {subagentId: res.sessionId, title: res.title || descriptor?.title || null, role: res.role || null, messages: res.messages}};
        }
        return {handled: true, value: {subagentId: null, title: null, role: null, messages: []}};
      }

      case "agy/conversationsClean": {
        const args = ["conversations", "clean"];
        if (params?.dryRun === true) args.push("--dry-run");
        else args.push("--yes");
        const olderThan = String(params?.olderThan || "").trim();
        if (olderThan && /^\d+[dhwm]$/i.test(olderThan)) args.push("--older-than", olderThan);
        const keepRecent = Number(params?.keepRecent);
        if (Number.isInteger(keepRecent) && keepRecent > 0) args.push("--keep-recent", String(keepRecent));
        const minSize = String(params?.minSize || "").trim();
        if (minSize && /^\d+(?:KB|MB|GB|B)$/i.test(minSize)) args.push("--min-size", minSize);
        if (Array.isArray(params?.ids)) {
          for (const cid of params.ids.slice(0, 32)) {
            const s = String(cid || "").trim();
            if (/^[a-zA-Z0-9._-]{1,128}$/.test(s)) args.push(s);
          }
        }
        const targetAgent = isAgyEngine(params?.agentId) ? String(params.agentId) : "antigravity";
        const env = baseEnv(manifests.get(targetAgent) || manifests.get("antigravity") || null, null, networkConfig, userGlobalEnv);
        const {stdout, stderr} = await execFileAsync(antigravityInstallation.binary, args, {timeout: 60_000, maxBuffer: 2 * 1024 * 1024, env});
        return {handled: true, value: {ok: true, output: stripAnsi((stdout || "") + "\n" + (stderr || "")).trim()}};
      }

      case "agy/subagents": {
        const targetAgent = isAgyEngine(params?.agentId) ? String(params.agentId) : "antigravity";
        const parentIds = [];
        const pushPid = v => {
          const s = String(v || "").trim();
          if (s && !parentIds.includes(s)) parentIds.push(s);
        };
        pushPid(params?.remoteSessionId);
        if (params?.sessionId) {
          const rec = await loadStoredSession(targetAgent, String(params.sessionId)).catch(() => null);
          pushPid(rec?.remoteSessionId);
          if (Array.isArray(rec?.previousRemoteSessionIds)) {
            for (const prev of rec.previousRemoteSessionIds) pushPid(prev);
          }
          pushPid(params.sessionId);
        }
        const subagents = await listAntigravitySubagents({
          home: homeForAgent(targetAgent),
          parentIds,
          limit: Number(params?.limit) || 60,
        });
        return {handled: true, value: {subagents}};
      }

      case "agy/subagentMessages": {
        const targetAgent = isAgyEngine(params?.agentId) ? String(params.agentId) : "antigravity";
        const rawHintId = String(params?.subagentId || "").trim();
        const roleHint = String(params?.role || "").trim();
        const promptHint = String(params?.prompt || "").trim();
        if (rawHintId && !/^[a-zA-Z0-9._-]{4,128}$/.test(rawHintId)) throw new Error("子代理会话标识无效");
        if (!rawHintId && !roleHint && !promptHint) throw new Error("缺少子代理会话标识或匹配线索");
        const home = homeForAgent(targetAgent);
        const parentIds = [];
        const pushPid = v => {
          const s = String(v || "").trim();
          if (s && !parentIds.includes(s)) parentIds.push(s);
        };
        pushPid(params?.remoteSessionId);
        if (params?.sessionId) {
          const rec = await loadStoredSession(targetAgent, String(params.sessionId)).catch(() => null);
          pushPid(rec?.remoteSessionId);
          if (Array.isArray(rec?.previousRemoteSessionIds)) {
            for (const prev of rec.previousRemoteSessionIds) pushPid(prev);
          }
          pushPid(params.sessionId);
        }
        const resolved = await resolveAntigravitySubagentByHint({
          home,
          parentIds,
          hintId: rawHintId,
          role: roleHint,
          prompt: promptHint,
        });
        const resolvedId = resolved?.id || rawHintId;
        const res = resolvedId
          ? await readAntigravityNativeTranscript(home, resolvedId, {
              includeTools: true,
              includeThoughts: params?.includeThoughts !== false,
              limit: Number(params?.limit) || 200,
            })
          : null;
        return {
          handled: true,
          value: {
            subagentId: res?.sessionId || resolvedId || null,
            title: resolved?.role || resolved?.title || res?.title || roleHint || null,
            role: resolved?.role || roleHint || null,
            messages: Array.isArray(res?.messages) ? res.messages : [],
          },
        };
      }

      case "agy/grantsList": {
        const rawAgent = params?.agentId == null ? "" : String(params.agentId).trim();
        if (rawAgent && !isAgyEngine(rawAgent)) {
          throw new Error(`不支持非 Antigravity Agent 的权限查询：${rawAgent}`);
        }
        const targetAgent = rawAgent || "antigravity";
        const cfgPath = path.join(geminiDirForAgent(targetAgent), "config", "config.json");
        return {handled: true, value: await listAgyGrants(cfgPath)};
      }

      case "agy/grantsRevoke": {
        const rawAgent = params?.agentId == null ? "" : String(params.agentId).trim();
        if (rawAgent && !isAgyEngine(rawAgent)) {
          throw new Error(`不支持非 Antigravity Agent 的权限撤销：${rawAgent}`);
        }
        const targetAgent = rawAgent || "antigravity";
        const cfgPath = path.join(geminiDirForAgent(targetAgent), "config", "config.json");
        return {handled: true, value: await revokeAgyGrant(cfgPath, params || {})};
      }

      case "guardian/reviewAction": {
        const actName = String(params?.action || "");
        const pcPolicy = actName.toLowerCase().startsWith("pc/")
          ? await computerUseHub.getGuardPolicy().catch(() => undefined)
          : undefined;
        return {
          handled: true,
          value: await reviewToolAction(
            actName,
            params?.params && typeof params.params === "object" ? params.params : {},
            {allowLlm: params?.allowLlm === true, policy: pcPolicy},
          ),
        };
      }

      case "skydive/status":
      case "skydive/getConfig":
      case "skydive/setConfig":
      case "skydive/testDecisionModel":
      case "skydive/decide":
      case "skydive/run":
      case "skydive/task": {
        const rpcMap = {
          "skydive/status": ["skydiveStatus", params || {}],
          "skydive/getConfig": ["skydiveConfig", {operation: "get"}],
          "skydive/setConfig": ["skydiveConfig", {operation: "set", config: params?.config || params || {}}],
          "skydive/testDecisionModel": ["skydiveConfig", {operation: "test", config: params?.config || params}],
          "skydive/decide": ["skydiveDecide", params || {}],
          "skydive/run": ["skydiveRun", params || {}],
          "skydive/task": ["skydiveTask", params || {}],
        };
        const [actName, actParams] = rpcMap[method];
        return {
          handled: true,
          value: await dispatchSkydiveAction(actName, actParams, {
            home: HOME,
            getGatewayPort: () => gatewayConfig.port,
            getGatewayToken: () => gatewayConfig.token || "",
            onMobileUse: (a, p = {}) => askClient("mobileUse/execute", {action: a, params: p}),
            onComputerUse: (a, p = {}) => computerUseHub.execute(a, p, {origin: "rpc"}),
          }),
        };
      }

      default:
        return {handled: false};
    }
  };
}
