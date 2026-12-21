// 向后兼容入口：完整宿主控制面 MCP 服务器已拆分至 host-control-mcp.mjs 与按域工具模块（mcp-tools-*.mjs）。
import path from "node:path";
import {fileURLToPath} from "node:url";
import {runHostControlMcpCli} from "./host-control-mcp.mjs";

export {
  HOST_CONTROL_MCP_TOOLS,
  PLUGIN_MCP_TOOLS,
  TOOL_ACTION_MAP,
  createHostControlMcpHandler,
  createPluginControlMcpHandler,
  runHostControlMcpCli,
} from "./host-control-mcp.mjs";

const isDirectMain = process.argv[1] && path.resolve(process.argv[1]) === path.resolve(fileURLToPath(import.meta.url));
if (isDirectMain) {
  await runHostControlMcpCli();
}
