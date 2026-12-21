/**
 * Shared Skydive control dispatcher used by both host-control-server (MCP / CLI)
 * and hub-rpc-ops (Android UI Settings / RPC) to keep zero duplicated orchestration logic.
 */

import path from "node:path";
import os from "node:os";
import {SkydiveTaskStore, normalizeSkydiveConfig, redactSkydiveConfig} from "./skydive-task-store.mjs";
import {
  decideNextStep,
  reviewActionWithGuardian,
  testDecisionModelConnection,
  runCoordinatedSession,
  resolveEffectiveBackend,
} from "./skydive-decision-engine.mjs";

const storeByHome = new Map();

export function getSkydiveTaskStore(homeDir = os.homedir()) {
  const key = path.resolve(homeDir || os.homedir());
  let store = storeByHome.get(key);
  if (!store) {
    store = new SkydiveTaskStore(path.join(key, ".galiais", "skydive"));
    storeByHome.set(key, store);
  }
  return store;
}

export async function dispatchSkydiveAction(action, params = {}, ctx = {}) {
  const store = ctx.taskStore || getSkydiveTaskStore(ctx.home);
  const gatewayPort = typeof ctx.getGatewayPort === "function" ? Number(ctx.getGatewayPort() || 0) : Number(ctx.gatewayPort || 0);
  const gatewayToken = typeof ctx.getGatewayToken === "function" ? String(ctx.getGatewayToken() || "") : String(ctx.gatewayToken || "");
  const execMobile = ctx.onMobileUse;
  const execPc = ctx.onComputerUse;

  switch (action) {
    case "skydiveStatus": {
      const cfg = store.getConfig({redact: false});
      let mobileState = null;
      if (params.includeMobile !== false && typeof execMobile === "function") {
        mobileState = await execMobile("skydive", {operation: "status"}).catch(err => ({ok: false, error: err.message}));
      }
      return {
        ok: true,
        config: redactSkydiveConfig(cfg),
        resolvedBackend: resolveEffectiveBackend(cfg.decisionModel),
        gatewayPort,
        recentTasks: store.listTasks({limit: 10}),
        mobile: mobileState,
      };
    }

    case "skydiveConfig": {
      const op = String(params.operation || "get").trim().toLowerCase();
      if (op === "get") {
        const cfg = store.getConfig({redact: false});
        return {ok: true, config: redactSkydiveConfig(cfg), resolvedBackend: resolveEffectiveBackend(cfg.decisionModel)};
      }
      if (op === "set") {
        const next = store.setConfig(params.config && typeof params.config === "object" ? params.config : params);
        return {ok: true, config: redactSkydiveConfig(next), resolvedBackend: resolveEffectiveBackend(next.decisionModel)};
      }
      if (op === "test") {
        const base = store.getConfig({redact: false});
        const merged = params.config && typeof params.config === "object"
          ? normalizeSkydiveConfig(params.config, base)
          : base;
        return await testDecisionModelConnection({config: merged, gatewayPort, gatewayToken});
      }
      throw new Error(`Unsupported skydiveConfig operation: ${op}`);
    }

    case "skydiveGuide": {
      if (typeof execMobile !== "function") throw new Error("Android 手机操控桥接通道未就绪");
      const op = String(params.operation || "annotate").trim().toLowerCase();
      return await execMobile("skydive", {...params, operation: op});
    }

    case "skydiveConfirm": {
      if (typeof execMobile !== "function") throw new Error("Android 手机操控桥接通道未就绪");
      return await execMobile("skydive", {...params, operation: "confirm_inplace"});
    }

    case "skydiveDecide": {
      const base = store.getConfig({redact: false});
      const merged = params.config && typeof params.config === "object"
        ? normalizeSkydiveConfig(params.config, base)
        : base;
      if (!merged.enabled) {
        return {ok: false, disabled: true, error: "Skydive 视觉协同引擎默认已关闭，请先在「手机操控 → 能力与策略」中开启"};
      }
      let obs = params.observation;
      if (!obs && params.autoObserve !== false && typeof execMobile === "function") {
        obs = await execMobile("observe", {
          includeUiTree: true,
          includeScreenshot: Boolean(merged.decisionModel.sendScreenshot),
          prune: Boolean(merged.pruneUiTree),
          diff: false,
          maxNodes: 100,
        });
      }
      const op = String(params.operation || "decide").trim().toLowerCase();
      if (op === "guard") {
        return await reviewActionWithGuardian({
          config: merged,
          gatewayPort,
          gatewayToken,
          goal: String(params.goal || ""),
          action: params.action || {},
          observation: obs || {},
          screenshotBase64: params.screenshotBase64 || "",
        });
      }
      return await decideNextStep({
        config: merged,
        gatewayPort,
        gatewayToken,
        goal: String(params.goal || ""),
        mode: String(params.mode || merged.defaultMode),
        observation: obs || {},
        history: Array.isArray(params.history) ? params.history : [],
        notes: String(params.notes || ""),
        stuckHint: String(params.stuckHint || ""),
        screenshotBase64: params.screenshotBase64 || "",
      });
    }

    case "skydiveRun": {
      const target = params.target === "pc" ? "pc" : "mobile";
      if (target === "mobile" && typeof execMobile !== "function") throw new Error("Android 手机操控桥接通道未就绪");
      if (target === "pc" && typeof execPc !== "function") throw new Error("Computer Use 通道未就绪");
      const base = store.getConfig({redact: false});
      const merged = params.config && typeof params.config === "object"
        ? normalizeSkydiveConfig(params.config, base)
        : base;
      if (!merged.enabled) {
        return {ok: false, disabled: true, error: "Skydive 视觉协同引擎默认已关闭，请先在「手机操控 → 能力与策略」中开启"};
      }
      return await runCoordinatedSession({
        goal: String(params.goal || ""),
        target,
        mode: params.mode,
        maxSteps: params.maxSteps,
        taskStore: store,
        taskId: String(params.taskId || ""),
        config: merged,
        gatewayPort,
        gatewayToken,
        execMobile,
        execPc,
        resumeAfterNack: Boolean(params.resumeAfterNack),
      });
    }

    case "skydiveTask": {
      const op = String(params.operation || "list").trim().toLowerCase();
      switch (op) {
        case "list": return {ok: true, tasks: store.listTasks({status: params.status || "", limit: params.limit || 30})};
        case "create": return {ok: true, task: store.createTask(params)};
        case "get": {
          const task = store.getTask(params.taskId);
          if (!task) throw new Error(`Skydive task not found: ${params.taskId}`);
          return {ok: true, task, notes: store.listNotes(params.taskId)};
        }
        case "update": return {ok: true, task: store.updateTask(params.taskId, params)};
        case "notes_list": return {ok: true, notes: store.listNotes(params.taskId)};
        case "notes_read": return {ok: true, path: params.path, content: store.readNote(params.taskId, params.path)};
        case "notes_write": return {ok: true, ...store.writeNote(params.taskId, params.path, params.content, {append: Boolean(params.append)})};
        case "notes_patch": return {ok: true, changes: store.patchNotes(params.taskId, params.patch)};
        case "notes_search": return {ok: true, hits: store.searchNotes(params.taskId, params.query)};
        default: throw new Error(`Unsupported skydiveTask operation: ${op}`);
      }
    }

    default:
      throw new Error(`Unknown Skydive action: ${action}`);
  }
}
