// PurrCat 统一宿主控制面 MCP 服务器（零第三方依赖；基于 galiais-ctl-client.mjs）。
// 按业务域组合插件、手机操控、电脑操控与宿主运维四组工具定义；支持 stdio MCP 与 Claude SDK 进程内双形态。
import path from "node:path";
import {fileURLToPath} from "node:url";
import {legacyName} from "./agent-migration.mjs";
import {callHostControl} from "./galiais-ctl-client.mjs";
import {MCP_PLUGIN_TOOLS, MCP_PLUGIN_ACTIONS} from "./mcp-tools-plugin.mjs";
import {MCP_MOBILE_TOOLS, MCP_MOBILE_ACTIONS} from "./mcp-tools-mobile.mjs";
import {MCP_PC_TOOLS, MCP_PC_ACTIONS} from "./mcp-tools-pc.mjs";
import {MCP_OPS_TOOLS, MCP_OPS_ACTIONS} from "./mcp-tools-ops.mjs";
import {MCP_BROWSER_TOOLS, MCP_BROWSER_ACTIONS} from "./mcp-tools-browser.mjs";
import {MCP_SKYDIVE_TOOLS, MCP_SKYDIVE_ACTIONS} from "./mcp-tools-skydive.mjs";

export const HOST_CONTROL_MCP_TOOLS = Object.freeze([
  ...MCP_PLUGIN_TOOLS,
  ...MCP_MOBILE_TOOLS,
  ...MCP_PC_TOOLS,
  ...MCP_OPS_TOOLS,
  ...MCP_BROWSER_TOOLS,
  ...MCP_SKYDIVE_TOOLS,
]);

export const PLUGIN_MCP_TOOLS = HOST_CONTROL_MCP_TOOLS;

export const TOOL_ACTION_MAP = Object.freeze({
  ...MCP_PLUGIN_ACTIONS,
  ...MCP_MOBILE_ACTIONS,
  ...MCP_PC_ACTIONS,
  ...MCP_OPS_ACTIONS,
  ...MCP_BROWSER_ACTIONS,
  ...MCP_SKYDIVE_ACTIONS,
});

/**
 * 构建可复用的 PurrCat 宿主控制总线 MCP JSON-RPC 处理器（支持 stdio 与进程内 SDK 双形态）。
 * @param {object} [opts] { compact?: boolean, env?: object, serverVersion?: string }
 */
export function createHostControlMcpHandler(opts = {}) {
  const compact = opts.compact === true;
  const env = opts.env || process.env;
  const serverVersion = opts.serverVersion || "2.0.0";
  const exposedTools = compact
    ? HOST_CONTROL_MCP_TOOLS.filter(t => t.name === "galiais_ctl" || t.name === "galiais_host_health")
    : HOST_CONTROL_MCP_TOOLS;
  const inFlightControllers = new Map();

  return async function handleMessage(message) {
    if (!message || typeof message !== "object") return null;
    const {id, method, params} = message;
    if (method === "notifications/cancelled") {
      const reqId = params?.requestId;
      const ctrl = reqId !== undefined ? inFlightControllers.get(String(reqId)) : null;
      if (ctrl) ctrl.abort();
      return null;
    }
    if (id === undefined) return null;
    const ctrl = new AbortController();
    inFlightControllers.set(String(id), ctrl);
    try {
      if (method === "initialize") {
        return {
          jsonrpc: "2.0",
          id,
          result: {
            protocolVersion: params?.protocolVersion ?? "2025-06-18",
            capabilities: {tools: {}},
            serverInfo: {name: "galiais-plugin-ctl", title: "PurrCat", version: serverVersion},
          },
        };
      }
      if (method === "ping") return {jsonrpc: "2.0", id, result: {}};
      if (method === "tools/list") return {jsonrpc: "2.0", id, result: {tools: exposedTools}};
      if (method === "tools/call") {
        const rawName = typeof params?.name === "string" ? params.name : "";
        const name = rawName.startsWith(legacyName + "_") ? "galiais" + rawName.slice(legacyName.length) : rawName;
        const args = params?.arguments ?? {};
        if (typeof args !== "object" || Array.isArray(args)) {
          throw Object.assign(new Error("工具参数必须是对象"), {code: -32602});
        }
        let action;
        let actionParams;
        let inlineImage = true;
        if (name === "galiais_ctl") {
          action = typeof args.action === "string" ? args.action.trim() : "";
          if (!action) throw Object.assign(new Error("galiais_ctl 需要 action，如 mobileStatus。运行 galiais actions 查看全部动作。"), {code: -32602});
          if (args.params !== undefined && (!args.params || typeof args.params !== "object" || Array.isArray(args.params))) {
            throw Object.assign(new Error("galiais_ctl 的 params 必须是对象"), {code: -32602});
          }
          actionParams = args.params ?? {};
          if (args.inlineImage === false) inlineImage = false;
        } else {
          if (!Object.hasOwn(TOOL_ACTION_MAP, name)) {
            throw Object.assign(new Error(`未知工具「${rawName}」。请用 galiais_ctl，运行 galiais actions 查看动作。`), {code: -32602});
          }
          action = TOOL_ACTION_MAP[name];
          actionParams = args;
        }
        const reply = await callHostControl(action, actionParams, {
          env,
          signal: ctrl.signal,
          saveScreenshotsToFile: true,
          stripInlineImage: !inlineImage,
        });
        const isErr = reply?.ok !== true || (action !== "jobWait" && action !== "jobStatus" && reply.data?.ok === false);
        const content = [];
        let payload = reply?.ok ? reply.data : {error: reply?.error || "操作失败", details: reply?.data};
        if (!isErr && payload && typeof payload === "object" && typeof payload._mcpImageBase64 === "string" && payload._mcpImageBase64.length > 0) {
          const {_mcpImageBase64, _mcpMimeType, ...rest} = payload;
          if (inlineImage) {
            content.push({type: "image", data: _mcpImageBase64, mimeType: _mcpMimeType || "image/jpeg"});
          }
          payload = rest;
        }
        content.push({type: "text", text: JSON.stringify(payload, null, 2)});
        return {jsonrpc: "2.0", id, result: {content, isError: isErr}};
      }
      throw Object.assign(new Error(`Method not found: ${method}`), {code: -32601});
    } catch (error) {
      return {jsonrpc: "2.0", id, error: {code: error.code ?? -32603, message: error.message}};
    } finally {
      inFlightControllers.delete(String(id));
    }
  };
}

export const createPluginControlMcpHandler = createHostControlMcpHandler;

export async function runHostControlMcpCli(argv = process.argv, env = process.env) {
  if (["--self-build-apply", "--self-build-rollback"].includes(argv[2])) {
    const reply = argv[2] === "--self-build-rollback"
      ? await callHostControl("selfBuildRequestRollback", {}, {env})
      : await callHostControl("selfBuild", {action: "apply", apkPath: argv[3] || "", confirmInstall: true}, {env});
    process.stdout.write(JSON.stringify(reply.ok ? reply.data : {ok: false, error: reply.error}) + "\n");
    process.exit(reply.ok ? 0 : 1);
  }

  const handler = createHostControlMcpHandler({
    compact: env.GALIAIS_MCP_COMPACT === "1",
    env,
  });
  process.stdout.on("error", err => { if (err?.code === "EPIPE" || err?.code === "ERR_STREAM_DESTROYED") process.exit(0); });
  const send = packet => { if (packet && !process.stdout.destroyed) process.stdout.write(JSON.stringify(packet) + "\n"); };
  let input = "";
  let inFlight = 0;
  let stdinEnded = false;
  const maybeExit = () => { if (stdinEnded && inFlight === 0) process.exit(0); };

  process.stdin.setEncoding("utf8");
  process.stdin.on("data", chunk => {
    input += chunk;
    if (input.length > 8 * 1024 * 1024) process.exit(1);
    let end;
    while ((end = input.indexOf("\n")) >= 0) {
      const line = input.slice(0, end).trim();
      input = input.slice(end + 1);
      if (!line) continue;
      let msg;
      try { msg = JSON.parse(line); } catch { continue; }
      inFlight += 1;
      void handler(msg).then(send).finally(() => {
        inFlight -= 1;
        maybeExit();
      });
    }
  });
  process.stdin.once("end", () => {
    stdinEnded = true;
    maybeExit();
  });
  for (const sig of ["SIGTERM", "SIGINT"]) {
    process.once(sig, () => process.exit(0));
  }
}

const isDirectMain = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isDirectMain) {
  await runHostControlMcpCli();
}
