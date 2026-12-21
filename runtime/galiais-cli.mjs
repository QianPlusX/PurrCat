#!/usr/bin/env node
// PurrCat 原生宿主控制 CLI（零常驻子进程、毫秒级冷启、无 MCP 3m/60s 超时截断）。
// 通过受保护 Unix Socket (~/.galiais/run/plugin-ctl.sock) 直连 agent-hub 统一控制总线。
import {legacyName} from "./agent-migration.mjs";
import fs from "node:fs";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {ACTION_TIMEOUT_MS, MOBILE_HOST_USAGE, callHostControl} from "./galiais-ctl-client.mjs";
import {assertNoSecretInArgv} from "./security-policy.mjs";

const DELEGATE_READ_ACTIONS = new Set(["delegateList", "delegateStatus", "delegateWait"]);
const DELEGATE_READ_SUBS = new Set(["list", "status", "wait"]);

const USAGE = `PurrCat 宿主控制命令

用法：
  galiais health
  galiais actions
  galiais delegate <run|start|wait|status|list|cancel> [选项]
      --agent <codex|claude|antigravity|pi|opencode2|omp|inherit>  目标/筛选子代理
      --task <text> | --task-file <path> | --stdin  任务内容
      --model <id> --effort <low|medium|high|xhigh|max|ultra|persistent> --service-tier <priority|ultrafast|flex>
      persistent 仅适用于支持该档位的 Codex 模型
      --desc <标题> --resume <sessionId> --cwd <目录>
      --job <jobId> --timeout <秒，0=无上限> --mine --raw
  galiais session <list|read> [<galiais://session/engine/id>] [选项]
      --agent <antigravity|codex|claude|pi|opencode2|omp|...>  筛选/指定引擎
      --tail <N> | --offset <N> --limit <N>   消息范围，默认 --tail 24
      --max-chars <N> --query <关键词> --include-tools --include-thoughts --raw
  galiais self-build <status|build|apply|build-and-apply|rollback|cleanup> [--target app|panel] [--variant debug|release] [--apk <path>] [--skip-tests]
  galiais plugin <list|read|scaffold|validate|apply|reload|test|logs|metrics|snapshots|rollback|install-deps|test-sdui|test-driver|studio-override> [--json '{...}'|--json-file <path>|--stdin]
  galiais mobile <status|observe|batch|screenshot|ui-tree|tap|swipe|type|key|app|clipboard|device|intent|notification|sms|contacts|phone|data|files|host> [--json '{...}']
      ${MOBILE_HOST_USAGE}
      Root 驱动可直接运行 Android Root 命令。Shizuku 使用授权 UID，Linux 权限独立。
  galiais pc <hosts|screenshot|ui-tree|window|mouse|keyboard|shell|process|system|files|clipboard|browser|wake> [--json '{...}']
  galiais browser <tabs|navigate|observe|act|eval> [--json '{...}']
  galiais skydive <status|config|test|guide|confirm|decide|run|task> [--json '{...}']
  galiais toolchain|deps|compile [--json '{...}']
  galiais file <read|edit|create|search|revert> [--json '{...}']
  galiais job <start|wait|status|list> [<action>] [--job <jobId>] [--json '{...}'] [--timeout <秒，0=无上限>]
  galiais call <action> [--json '{...}' | --json-file <path> | --stdin] [--timeout <秒>] [--raw]
`;

async function readAllStdin() {
  if (process.stdin.isTTY) return "";
  const chunks = [];
  for await (const chunk of process.stdin) chunks.push(chunk);
  return Buffer.concat(chunks).toString("utf8");
}

function parseFlags(argv) {
  const flags = {};
  const positional = [];
  for (let i = 0; i < argv.length; i++) {
    const cur = argv[i];
    if (cur === "--") {
      positional.push(...argv.slice(i + 1));
      break;
    }
    if (!cur.startsWith("--")) {
      positional.push(cur);
      continue;
    }
    const eq = cur.indexOf("=");
    if (eq > 2) {
      flags[cur.slice(2, eq)] = cur.slice(eq + 1);
      continue;
    }
    const key = cur.slice(2);
    const boolKeys = new Set(["stdin", "raw", "skip-tests", "confirm", "dry-run", "restore-builtin", "dev", "refresh", "help", "mine", "include-tools", "include-thoughts", "read-only", "readOnly"]);
    if (boolKeys.has(key)) {
      flags[key] = true;
      continue;
    }
    if (i + 1 < argv.length && !argv[i + 1].startsWith("--")) {
      flags[key] = argv[++i];
    } else {
      flags[key] = true;
    }
  }
  return {flags, positional};
}

async function parseJsonPayload(flags, {allowStdin = true} = {}) {
  let raw = "";
  if (typeof flags.json === "string" && flags.json.trim()) {
    raw = flags.json;
  } else if (typeof flags["json-file"] === "string" && flags["json-file"].trim()) {
    raw = fs.readFileSync(flags["json-file"].trim(), "utf8");
  } else if (allowStdin && flags.stdin) {
    raw = await readAllStdin();
  }
  if (!raw.trim()) return {};
  const parsed = JSON.parse(raw);
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
    throw new Error("JSON 参数必须为对象");
  }
  return parsed;
}

const PLUGIN_SUB_MAP = Object.freeze({
  list: "list",
  read: "read",
  scaffold: "scaffold",
  validate: "validate",
  apply: "apply",
  patch: "patch",
  reload: "reload",
  test: "test",
  logs: "logs",
  metrics: "metrics",
  snapshots: "snapshots",
  rollback: "rollback",
  "install-deps": "installDeps",
  "test-sdui": "testSdui",
  "test-driver": "testDriver",
  "studio-override": "studioOverride",
});

const MOBILE_SUB_MAP = Object.freeze({
  status: "mobileStatus",
  observe: "mobileObserve",
  batch: "mobileBatch",
  screenshot: "mobileScreenshot",
  "ui-tree": "mobileUiTree",
  tap: "mobileTap",
  swipe: "mobileSwipe",
  type: "mobileType",
  key: "mobileKey",
  app: "mobileApp",
  clipboard: "mobileClipboard",
  device: "mobileDevice",
  intent: "mobileIntent",
  notification: "mobileNotification",
  sms: "mobileSms",
  contacts: "mobileContacts",
  phone: "mobilePhone",
  data: "mobileData",
  files: "mobileFiles",
  host: "mobileHost",
});

const PC_SUB_MAP = Object.freeze({
  hosts: "pcHosts",
  screenshot: "pcScreenshot",
  "ui-tree": "pcUiTree",
  window: "pcWindow",
  mouse: "pcMouse",
  keyboard: "pcKeyboard",
  shell: "pcShell",
  process: "pcProcess",
  system: "pcSystem",
  files: "pcFiles",
  clipboard: "pcClipboard",
  browser: "pcBrowser",
  wake: "pcWake",
});

const BROWSER_SUB_MAP = Object.freeze({
  tabs: "browserTabs",
  navigate: "browserNavigate",
  observe: "browserObserve",
  act: "browserAct",
  eval: "browserEval",
});

const SKYDIVE_SUB_MAP = Object.freeze({
  status: "skydiveStatus",
  config: "skydiveConfig",
  test: "skydiveConfig",
  guide: "skydiveGuide",
  confirm: "skydiveConfirm",
  decide: "skydiveDecide",
  run: "skydiveRun",
  task: "skydiveTask",
});

const FILE_SUB_MAP = Object.freeze({
  read: "fileRead",
  edit: "fileEdit",
  create: "fileCreate",
  search: "fileSearch",
  revert: "fileRevert",
});

function emitOutput(reply, rawMode, action) {
  if (reply?.ok) {
    if (rawMode && typeof reply.data?.text === "string") {
      process.stdout.write(reply.data.text + (reply.data.text.endsWith("\n") ? "" : "\n"));
    } else if (rawMode && typeof reply.data?.content === "string") {
      process.stdout.write(reply.data.content + (reply.data.content.endsWith("\n") ? "" : "\n"));
    } else if (rawMode && typeof reply.data?.state === "string") {
      process.stdout.write(reply.data.state + (reply.data.state.endsWith("\n") ? "" : "\n"));
    } else if (rawMode && typeof reply.data?.formatted === "string") {
      process.stdout.write(reply.data.formatted + (reply.data.formatted.endsWith("\n") ? "" : "\n"));
    } else {
      process.stdout.write(JSON.stringify(reply.data ?? {ok: true}, null, 2) + "\n");
    }
    return action !== "jobWait" && action !== "jobStatus" && reply.data?.ok === false ? 1 : 0;
  }
  const errObj = {ok: false, error: reply?.error || "执行失败", ...(reply?.data !== undefined ? {details: reply.data} : {})};
  process.stdout.write(JSON.stringify(errObj, null, 2) + "\n");
  return 1;
}

export async function runGaliaisCli(argv = process.argv.slice(2), env = process.env) {
  assertNoSecretInArgv(argv);
  const {flags, positional} = parseFlags(argv);
  const group = String(positional[0] || "").trim().toLowerCase();
  if (!group || group === "help" || flags.help) {
    process.stdout.write(USAGE);
    return 0;
  }

  const rawMode = Boolean(flags.raw);
  const timeoutSec = flags.timeout !== undefined ? Number(flags.timeout) : undefined;
  const timeoutMs = Number.isFinite(timeoutSec) && timeoutSec >= 0 ? Math.round(timeoutSec * 1000) : undefined;
  const callOpts = {
    env,
    ...(timeoutMs !== undefined ? {timeoutMs} : {}),
    saveScreenshotsToFile: true,
    stripInlineImage: true,
  };

  if (group === "actions") {
    return emitOutput({ok: true, data: {actions: Object.keys(ACTION_TIMEOUT_MS).sort()}}, false);
  }
  if (group === "health") {
    const reply = await callHostControl("hostHealth", {}, callOpts);
    return emitOutput(reply, rawMode);
  }

  if (group === "job") {
    const sub = String(positional[1] || "list").trim().toLowerCase();
    const payload = await parseJsonPayload(flags);
    if (sub === "list") {
      return emitOutput(await callHostControl("jobList", payload, callOpts), rawMode);
    }
    if (sub === "status" || sub === "wait") {
      const jobId = String(flags.job || positional[2] || payload.jobId || "").trim();
      if (!jobId) throw new Error(`用法：galiais job ${sub} --job <jobId>`);
      const params = {...payload, jobId};
      if (sub === "wait" && timeoutSec !== undefined && Number.isFinite(timeoutSec) && timeoutSec >= 0) {
        params.timeoutSec = timeoutSec;
      }
      const action = sub === "wait" ? "jobWait" : "jobStatus";
      return emitOutput(await callHostControl(action, params, {...callOpts, ...(sub === "wait" ? {timeoutMs: 0} : {})}), rawMode, action);
    }
    if (sub === "start") {
      const targetAction = String(positional[2] || flags.action || payload.action || "").trim();
      if (!targetAction) throw new Error("用法：galiais job start <action> [--json '{...}']");
      if (targetAction.startsWith("delegate") && !DELEGATE_READ_ACTIONS.has(targetAction) && env.GALIAIS_DELEGATE_DISABLED === "1") {
        return emitOutput({ok: false, error: "当前会话未开启跨 Agent 委派权限"}, rawMode);
      }
      let targetParams;
      if (payload.params && typeof payload.params === "object" && !Array.isArray(payload.params)) {
        targetParams = {...payload.params};
      } else {
        targetParams = {...payload};
        delete targetParams.action;
      }
      if (targetAction.startsWith("delegate") && !targetParams.delegateToken && env.GALIAIS_DELEGATE_TOKEN) {
        targetParams.delegateToken = env.GALIAIS_DELEGATE_TOKEN;
      }
      return emitOutput(await callHostControl("jobStart", {action: targetAction, params: targetParams}, callOpts), rawMode);
    }
    throw new Error(`未知 job 子命令：${sub}，支持 start | wait | status | list`);
  }

  if (group === "call") {
    const action = String(positional[1] || "").trim();
    if (!action) throw new Error("用法：galiais call <action> [--json '{...}']");
    if (action.startsWith("delegate") && !DELEGATE_READ_ACTIONS.has(action) && env.GALIAIS_DELEGATE_DISABLED === "1") {
      return emitOutput({ok: false, error: "当前会话未开启跨 Agent 委派权限"}, rawMode);
    }
    const payload = await parseJsonPayload(flags);
    if (action.startsWith("delegate") && !payload.delegateToken && env.GALIAIS_DELEGATE_TOKEN) {
      payload.delegateToken = env.GALIAIS_DELEGATE_TOKEN;
    }
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode, action);
  }

  if (group === "delegate") {
    const sub = String(positional[1] || "run").trim().toLowerCase();
    // 仅拦截发起/变更委派；允许任意会话与子代理跨会话只读查询（list / status / wait）
    if (!DELEGATE_READ_SUBS.has(sub) && env.GALIAIS_DELEGATE_DISABLED === "1") {
      return emitOutput({ok: false, error: "当前会话未开启跨 Agent 委派权限"}, rawMode);
    }
    const isTaskSub = sub === "start" || sub === "run";
    const basePayload = await parseJsonPayload(flags, {allowStdin: !isTaskSub});
    if (!basePayload.delegateToken && env.GALIAIS_DELEGATE_TOKEN) {
      basePayload.delegateToken = env.GALIAIS_DELEGATE_TOKEN;
    }
    if (sub === "list") {
      const listParams = {
        ...basePayload,
        ...(flags.mine === true ? {onlyCurrentSession: true} : {}),
        ...(typeof flags.agent === "string" && flags.agent.trim() ? {agent: flags.agent.trim()} : {}),
        ...(typeof flags.status === "string" && flags.status.trim() ? {status: flags.status.trim()} : {}),
      };
      const reply = await callHostControl("delegateList", listParams, callOpts);
      return emitOutput(reply, rawMode);
    }
    if (sub === "status" || sub === "wait" || sub === "cancel") {
      const jobId = String(flags.job || positional[2] || basePayload.jobId || "").trim();
      if (!jobId) throw new Error(`用法：galiais delegate ${sub} --job <jobId>`);
      const params = {...basePayload, jobId};
      if (sub === "wait" && timeoutSec !== undefined && Number.isFinite(timeoutSec) && timeoutSec >= 0) {
        params.timeoutSec = timeoutSec;
      }
      const action = sub === "status" ? "delegateStatus" : sub === "wait" ? "delegateWait" : "delegateCancel";
      // wait 由服务端按 timeoutSec 控制等待时长，客户端 socket 超时不提前截断
      const reply = await callHostControl(action, params, {...callOpts, ...(sub === "wait" ? {timeoutMs: 0} : {})});
      return emitOutput(reply, rawMode);
    }
    if (sub === "start" || sub === "run") {
      let task = typeof flags.task === "string" ? flags.task : (typeof basePayload.task === "string" ? basePayload.task : "");
      if (!task && typeof flags["task-file"] === "string") {
        task = fs.readFileSync(flags["task-file"], "utf8");
      }
      if (!task && flags.stdin) {
        task = await readAllStdin();
      }
      if (!task.trim()) throw new Error(`用法：galiais delegate ${sub} --task <任务描述> [--agent codex|claude|antigravity]`);
      const params = {
        ...basePayload,
        task,
        ...(flags.agent ? {targetAgent: String(flags.agent)} : {}),
        ...(flags.profile ? {targetProfileId: String(flags.profile)} : {}),
        ...(flags.linux ? {targetLinuxEnvId: String(flags.linux)} : {}),
        ...(flags.desc ? {description: String(flags.desc)} : {}),
        ...(flags.model ? {model: String(flags.model)} : {}),
        ...(flags.effort ? {effort: String(flags.effort)} : {}),
        ...((flags["service-tier"] || flags.serviceTier || flags.speed) ? {serviceTier: String(flags["service-tier"] || flags.serviceTier || flags.speed)} : {}),
        ...(flags.resume ? {resumeSessionId: String(flags.resume)} : {}),
        ...(flags["read-only"] === true || flags.readOnly === true || /^(?:true|1)$/i.test(String(flags["read-only"] ?? flags.readOnly ?? "")) ? {readOnly: true} : {}),
        cwd: typeof flags.cwd === "string" ? path.resolve(flags.cwd) : (basePayload.cwd || process.cwd()),
      };
      const action = sub === "start" ? "delegateStart" : "delegateRun";
      const reply = await callHostControl(action, params, {...callOpts, ...(sub === "run" && timeoutMs === undefined ? {timeoutMs: 0} : {})});
      return emitOutput(reply, rawMode);
    }
    throw new Error(`未知 delegate 子命令：${sub}，支持 run | start | wait | status | list | cancel`);
  }

  if (group === "session") {
    const rawSub = String(positional[1] || "list").trim();
    const isDirectLink = /^(?:galiais:\/\/session|sb:\/\/s)\//i.test(rawSub) ||
      rawSub.toLowerCase().startsWith(legacyName + "://session/");
    const sub = isDirectLink ? "read" : rawSub.toLowerCase();
    const payload = await parseJsonPayload(flags);
    if (sub === "list") {
      const listParams = {
        ...payload,
        ...(typeof flags.agent === "string" && flags.agent.trim() ? {engine: flags.agent.trim()} : {}),
        ...(typeof flags.engine === "string" && flags.engine.trim() ? {engine: flags.engine.trim()} : {}),
        ...(typeof flags.query === "string" && flags.query.trim() ? {query: flags.query.trim()} : {}),
        ...(flags.limit !== undefined ? {limit: Number(flags.limit)} : {}),
      };
      return emitOutput(await callHostControl("sessionList", listParams, callOpts), rawMode);
    }
    if (sub === "read") {
      const ref = String(isDirectLink ? rawSub : (flags.ref || flags.link || flags.id || positional[2] || payload.ref || payload.sessionId || "")).trim();
      if (!ref) throw new Error("用法：galiais session read <sb://s/agy/id | galiais://session/engine/id | engine:id | id> [--tail N] [--offset N --limit N] [--query 关键词]");
      const readParams = {
        ...payload,
        ref,
        ...(typeof flags.agent === "string" && flags.agent.trim() ? {engine: flags.agent.trim()} : {}),
        ...(typeof flags.engine === "string" && flags.engine.trim() ? {engine: flags.engine.trim()} : {}),
        ...(flags.tail !== undefined ? {tail: Number(flags.tail)} : {}),
        ...(flags.offset !== undefined ? {offset: Number(flags.offset)} : {}),
        ...(flags.limit !== undefined ? {limit: Number(flags.limit)} : {}),
        ...(flags["max-chars"] !== undefined ? {maxChars: Number(flags["max-chars"])} : {}),
        ...(flags["include-tools"] === true ? {includeTools: true} : {}),
        ...(flags["include-thoughts"] === true ? {includeThoughts: true} : {}),
        ...(typeof flags.query === "string" && flags.query.trim() ? {query: flags.query.trim()} : {}),
      };
      return emitOutput(await callHostControl("sessionRead", readParams, callOpts), rawMode);
    }
    throw new Error(`未知 session 子命令：${rawSub}，支持 list | read`);
  }

  if (group === "self-build") {
    const sub = String(positional[1] || "status").trim().toLowerCase();
    const payload = await parseJsonPayload(flags);
    if (sub === "rollback") {
      const reply = await callHostControl("selfBuildRequestRollback", payload, callOpts);
      return emitOutput(reply, rawMode);
    }
    const actionMap = {
      status: "status",
      build: "build",
      apply: "apply",
      cleanup: "cleanup",
      "build-and-apply": "build_and_apply",
      build_and_apply: "build_and_apply",
    };
    const sbAction = Object.hasOwn(actionMap, sub) ? actionMap[sub] : null;
    if (!sbAction) throw new Error(`未知 self-build 子命令：${sub}`);
    const params = {
      ...payload,
      action: sbAction,
      ...(flags.target ? {target: String(flags.target)} : {}),
      ...(flags.repo ? {repoDir: String(flags.repo)} : {}),
      ...(flags.abis ? {abis: String(flags.abis)} : {}),
      ...(flags.variant ? {variant: String(flags.variant)} : {}),
      ...(flags.apk ? {apkPath: String(flags.apk)} : {}),
      ...(flags["skip-tests"] ? {skipTests: true} : {}),
      ...(flags.confirm ? {confirmInstall: true} : {}),
    };
    const reply = await callHostControl("selfBuild", params, callOpts);
    return emitOutput(reply, rawMode);
  }

  if (group === "plugin") {
    const sub = String(positional[1] || "list").trim().toLowerCase();
    const action = Object.hasOwn(PLUGIN_SUB_MAP, sub) ? PLUGIN_SUB_MAP[sub] : null;
    if (!action) throw new Error(`未知 plugin 子命令：${sub}`);
    const payload = await parseJsonPayload(flags);
    if (flags.id && !payload.pluginId) payload.pluginId = String(flags.id);
    if (positional[2] && !payload.pluginId) payload.pluginId = String(positional[2]);
    if (flags["dry-run"]) payload.dryRun = true;
    if (flags["restore-builtin"]) payload.restoreBuiltin = true;
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode, action);
  }

  if (group === "mobile") {
    const sub = String(positional[1] || "status").trim().toLowerCase();
    const action = Object.hasOwn(MOBILE_SUB_MAP, sub) ? MOBILE_SUB_MAP[sub] : null;
    if (!action) throw new Error(`未知 mobile 子命令「${sub}」。${MOBILE_HOST_USAGE}运行 galiais --help 查看子命令。`);
    const payload = await parseJsonPayload(flags);
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode, action);
  }

  if (group === "pc") {
    const sub = String(positional[1] || "hosts").trim().toLowerCase();
    const action = Object.hasOwn(PC_SUB_MAP, sub) ? PC_SUB_MAP[sub] : null;
    if (!action) throw new Error(`未知 pc 子命令：${sub}`);
    const payload = await parseJsonPayload(flags);
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode, action);
  }

  if (group === "browser") {
    const sub = String(positional[1] || "tabs").trim().toLowerCase();
    const action = Object.hasOwn(BROWSER_SUB_MAP, sub) ? BROWSER_SUB_MAP[sub] : null;
    if (!action) throw new Error(`未知 browser 子命令：${sub}，支持 tabs | navigate | observe | act | eval`);
    const payload = await parseJsonPayload(flags);
    if (!payload.action) {
      if (positional[2]) payload.action = String(positional[2]).trim();
      else if (sub === "tabs") payload.action = "list";
      else if (sub === "observe") payload.action = "ax_snapshot";
    }
    if (flags.tab && !payload.tabId) payload.tabId = String(flags.tab).trim();
    if (flags.url && !payload.url) payload.url = String(flags.url).trim();
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode, action);
  }

  if (group === "skydive") {
    const sub = String(positional[1] || "status").trim().toLowerCase();
    const action = Object.hasOwn(SKYDIVE_SUB_MAP, sub) ? SKYDIVE_SUB_MAP[sub] : null;
    if (!action) throw new Error(`未知 skydive 子命令：${sub}，支持 status | config | test | guide | confirm | decide | run | task`);
    const payload = await parseJsonPayload(flags);
    if (sub === "test" && !payload.operation) payload.operation = "test";
    if (sub === "config" && !payload.operation && positional[2]) payload.operation = String(positional[2]).trim().toLowerCase();
    if (sub === "task" && !payload.operation && positional[2]) payload.operation = String(positional[2]).trim().toLowerCase();
    if (flags.goal && !payload.goal) payload.goal = String(flags.goal).trim();
    if (flags.mode && !payload.mode) payload.mode = String(flags.mode).trim();
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode, action);
  }

  if (group === "file") {
    const sub = String(positional[1] || "").trim().toLowerCase();
    const action = Object.hasOwn(FILE_SUB_MAP, sub) ? FILE_SUB_MAP[sub] : null;
    if (!action) throw new Error(`未知 file 子命令：${sub}，支持 read | edit | create | search | revert`);
    const payload = await parseJsonPayload(flags);
    if (positional[2] && !payload.path) payload.path = String(positional[2]);
    if (flags.path && !payload.path) payload.path = String(flags.path);
    if (!payload.cwd) payload.cwd = process.cwd();
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode, action);
  }

  if (group === "toolchain" || group === "toolchains" || group === "deps" || group === "compile") {
    const action = (group === "toolchain" || group === "toolchains") ? "toolchains" : group;
    const payload = await parseJsonPayload(flags);
    if (positional[1] && !payload.action) payload.action = String(positional[1]);
    if (flags.id && !payload.id) payload.id = String(flags.id);
    if (flags.version && !payload.version) payload.version = String(flags.version);
    if (flags.cwd && !payload.cwd) payload.cwd = String(flags.cwd);
    if (flags.dev) payload.dev = true;
    if (flags.refresh) payload.refresh = true;
    const reply = await callHostControl(action, payload, callOpts);
    return emitOutput(reply, rawMode, action);
  }

  if (group === "irq") {
    const sub = String(positional[1] || "list").trim().toLowerCase();
    const map = {poll: "irqPoll", status: "irqStatus", list: "irqList", reset: "irqReset"};
    const action = Object.hasOwn(map, sub) ? map[sub] : null;
    if (!action) throw new Error(`未知 irq 子命令：${sub}，支持 poll | status | list | reset`);
    const payload = await parseJsonPayload(flags);
    return emitOutput(await callHostControl(action, payload, callOpts), rawMode, action);
  }

  if (group === "ledger") {
    const sub = String(positional[1] || "read").trim().toLowerCase();
    const map = {read: "ledgerRead", record: "ledgerRecord", snapshot: "ledgerSnapshot", clear: "ledgerClear"};
    const action = Object.hasOwn(map, sub) ? map[sub] : null;
    if (!action) throw new Error(`未知 ledger 子命令：${sub}，支持 read | record | snapshot | clear`);
    const payload = await parseJsonPayload(flags);
    if (flags.slot && !payload.slotKey) payload.slotKey = String(flags.slot);
    if (flags.unit && !payload.unitId) payload.unitId = String(flags.unit);
    return emitOutput(await callHostControl(action, payload, callOpts), rawMode, action);
  }

  if (group === "learn") {
    const sub = String(positional[1] || "list").trim().toLowerCase();
    const map = {add: "learnAdd", list: "learnList", remove: "learnRemove", edit: "learnEdit"};
    const action = Object.hasOwn(map, sub) ? map[sub] : null;
    if (!action) throw new Error(`未知 learn 子命令：${sub}，支持 add | list | remove | edit`);
    const payload = await parseJsonPayload(flags);
    if (sub === "add" && positional[2] && !payload.rule) payload.rule = positional.slice(2).join(" ");
    if (sub === "add" && env.GALIAIS_DELEGATE_TOKEN) payload.inAgentShell = true;
    if ((sub === "remove" || sub === "edit") && positional[2] && !payload.id) payload.id = String(positional[2]);
    return emitOutput(await callHostControl(action, payload, callOpts), rawMode, action);
  }

  if (group === "memory") {
    const sub = String(positional[1] || "status").trim().toLowerCase();
    const payload = await parseJsonPayload(flags);
    if (sub === "dream") {
      const dreamSub = String(positional[2] || "list").trim().toLowerCase();
      const dMap = {run: "memoryDreamRun", list: "memoryDreamList", approve: "memoryDreamApprove", dismiss: "memoryDreamDismiss"};
      const action = Object.hasOwn(dMap, dreamSub) ? dMap[dreamSub] : null;
      if (!action) throw new Error(`未知 memory dream 子命令：${dreamSub}，支持 run | list | approve | dismiss`);
      if (positional[3] && !payload.id) payload.id = String(positional[3]);
      return emitOutput(await callHostControl(action, payload, callOpts), rawMode, action);
    }
    const map = {recall: "memoryRecall", put: "memoryPut", status: "memoryStatus"};
    const action = Object.hasOwn(map, sub) ? map[sub] : null;
    if (!action) throw new Error(`未知 memory 子命令：${sub}，支持 recall | put | status | dream`);
    if (sub === "recall" && positional[2] && !payload.query) payload.query = positional.slice(2).join(" ");
    return emitOutput(await callHostControl(action, payload, callOpts), rawMode, action);
  }

  if (group === "skill") {
    const sub = String(positional[1] || "pending").trim().toLowerCase();
    const map = {pending: "skillPendingList", stage: "skillPendingStage", approve: "skillPendingApprove", dismiss: "skillPendingDismiss", versions: "skillVersions", rollback: "skillRollback"};
    const action = Object.hasOwn(map, sub) ? map[sub] : null;
    if (!action) throw new Error(`未知 skill 子命令：${sub}，支持 pending | stage | approve | dismiss | versions | rollback`);
    const payload = await parseJsonPayload(flags);
    if (positional[2] && !payload.slug) payload.slug = String(positional[2]);
    if (sub === "rollback" && positional[3] && payload.version === undefined) payload.version = Number(positional[3]);
    return emitOutput(await callHostControl(action, payload, callOpts), rawMode, action);
  }

  if (group === "security") {
    const sub = String(positional[1] || "verify-audit").trim().toLowerCase();
    const map = {"verify-audit": "securityVerifyAudit", events: "securityRecentEvents", "check-path": "securityCheckPath"};
    const action = Object.hasOwn(map, sub) ? map[sub] : null;
    if (!action) throw new Error(`未知 security 子命令：${sub}，支持 verify-audit | events | check-path`);
    const payload = await parseJsonPayload(flags);
    if (sub === "check-path" && positional[2] && !payload.path) payload.path = String(positional[2]);
    return emitOutput(await callHostControl(action, payload, callOpts), rawMode, action);
  }

  throw new Error(`未知命令 ${group}，请运行 galiais --help 查看用法`);
}

const isDirectMain = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isDirectMain) {
  runGaliaisCli().then(code => process.exit(code)).catch(err => {
    process.stdout.write(JSON.stringify({ok: false, error: err?.message || String(err)}, null, 2) + "\n");
    process.exit(1);
  });
}
