import net from "node:net";
import {pathToFileURL} from "node:url";

/**
 * 轻量 MCP stdio -> Unix Socket 代理桩（Stub）：
 * - 与 mcp-pool-gateway 握手 register / ensure_backend
 * - 优雅处理 queued 保活帧
 * - 容量拒绝或网关不可用时严格 fail-closed（绝不回退为未池化本地子进程）
 * - 就绪后无超时双向桥接 JSON-RPC 帧
 */

export class PoolStubError extends Error {
  constructor(message, code = "POOL_STUB_ERROR") {
    super(message);
    this.name = "PoolStubError";
    this.code = code;
  }
}

function createLfLineScanner(onLineBuf) {
  let pending = Buffer.alloc(0);
  return chunk => {
    const buf = Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk);
    pending = pending.length > 0 ? Buffer.concat([pending, buf]) : buf;
    let start = 0;
    while (true) {
      const nl = pending.indexOf(0x0a, start);
      if (nl < 0) break;
      let end = nl;
      if (end > start && pending[end - 1] === 0x0d) end -= 1;
      if (end > start) {
        onLineBuf(pending.subarray(start, end));
      }
      start = nl + 1;
    }
    pending = start < pending.length ? pending.subarray(start) : Buffer.alloc(0);
  };
}

export function createMcpPoolStub({
  socketPath,
  poolKey = "",
  poolable = true,
  priority = "fg",
  serverName = "",
  command = "",
  args = [],
  env = undefined,
  workDir = "",
  binaryVersion = "",
  osUid = undefined,
  initTimeoutMs = 0,
  input = process.stdin,
  output = process.stdout,
  onQueued = null,
} = {}) {
  if (!socketPath) throw new PoolStubError("socketPath is required", "INVALID_CONFIG");

  let socket = null;
  let ready = false;
  let closed = false;
  let registeredInfo = null;
  const earlyRpcQueue = [];
  const queuedEvents = [];

  const sendSocketFrame = frame => {
    if (!socket || socket.destroyed || !socket.writable) return false;
    socket.write(JSON.stringify(frame) + "\n");
    return true;
  };

  const forwardClientLine = lineBuf => {
    let payload;
    try {
      payload = JSON.parse(lineBuf.toString("utf8"));
    } catch {
      return;
    }
    if (!payload || typeof payload !== "object") return;
    if (!ready) {
      earlyRpcQueue.push(payload);
      return;
    }
    sendSocketFrame({type: "rpc", payload});
  };

  const stdinScanner = createLfLineScanner(forwardClientLine);

  const close = () => {
    if (closed) return;
    closed = true;
    input.off?.("data", stdinScanner);
    if (socket && !socket.destroyed) {
      try { socket.end(); } catch {}
      try { socket.destroy(); } catch {}
    }
  };

  let resolveDone;
  const donePromise = new Promise(resolve => { resolveDone = resolve; });

  const startPromise = new Promise((resolveReady, rejectReady) => {
    let settledSetup = false;
    const failSetup = err => {
      if (settledSetup) return;
      settledSetup = true;
      close();
      resolveDone({ok: false, error: err});
      rejectReady(err);
    };

    input.on("data", stdinScanner);
    input.once("end", () => {
      close();
      resolveDone({ok: true});
    });

    socket = net.createConnection(socketPath);

    socket.once("connect", () => {
      sendSocketFrame({
        type: "register",
        ...(poolKey ? {poolKey} : {}),
        poolable: poolable !== false,
        priority: priority === "bg" ? "bg" : "fg",
        serverName,
        command,
        args,
        ...(env ? {env} : {}),
        workDir,
        binaryVersion,
        ...(osUid !== undefined ? {osUid} : {}),
        initTimeoutMs,
      });
    });

    socket.on("data", createLfLineScanner(lineBuf => {
      let frame;
      try {
        frame = JSON.parse(lineBuf.toString("utf8"));
      } catch {
        return;
      }
      if (!frame || typeof frame !== "object") return;

      if (frame.type === "registered") {
        registeredInfo = frame;
        sendSocketFrame({
          type: "ensure_backend",
          ...(frame.poolKey ? {poolKey: frame.poolKey} : {}),
          priority: priority === "bg" ? "bg" : "fg",
          initTimeoutMs,
        });
        return;
      }

      if (frame.type === "queued") {
        const info = {
          position: frame.position,
          capacity: frame.capacity,
          waitedMs: frame.waitedMs,
        };
        queuedEvents.push(info);
        try { onQueued?.(info); } catch {}
        return;
      }

      if (frame.type === "backend_ready") {
        ready = true;
        if (!settledSetup) {
          settledSetup = true;
          while (earlyRpcQueue.length > 0) {
            sendSocketFrame({type: "rpc", payload: earlyRpcQueue.shift()});
          }
          resolveReady({
            stubId: registeredInfo?.stubId || "",
            poolKey: frame.poolKey || registeredInfo?.poolKey || "",
            capabilities: registeredInfo?.capabilities || [],
            cachedInit: Boolean(frame.cachedInit),
            queuedEvents,
          });
        }
        return;
      }

      if (frame.type === "error") {
        // 严格 fail-closed：容量满或后端不可用时直接拒绝，绝不回退本地未池化启动
        const err = new PoolStubError(frame.message || "MCP pool rejected request", frame.code || "POOL_ERROR");
        if (!settledSetup) {
          failSetup(err);
        } else {
          close();
          resolveDone({ok: false, error: err});
        }
        return;
      }

      if (frame.type === "backend_closed") {
        close();
        resolveDone({ok: true, reason: frame.reason || "backend_closed"});
        return;
      }

      if (frame.type === "rpc" && frame.payload && typeof frame.payload === "object") {
        if (!output.destroyed && output.writable) {
          output.write(JSON.stringify(frame.payload) + "\n");
        }
      }
    }));

    socket.once("error", err => {
      if (!settledSetup) {
        failSetup(new PoolStubError(`MCP pool socket error: ${err.message}`, err.code || "SOCKET_ERROR"));
      } else {
        close();
        resolveDone({ok: false, error: err});
      }
    });

    socket.once("close", () => {
      if (!settledSetup) {
        failSetup(new PoolStubError("MCP pool socket closed before backend_ready", "SOCKET_CLOSED"));
      } else {
        close();
        resolveDone({ok: true});
      }
    });
  });

  return {
    ready: startPromise,
    done: donePromise,
    queuedEvents,
    close,
  };
}

export async function runMcpPoolStub(options) {
  const stub = createMcpPoolStub(options);
  await stub.ready;
  return await stub.done;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  let spec = {};
  const rawSpec = process.env.GALIAIS_MCP_SPEC_JSON || "";
  if (rawSpec) {
    try { spec = JSON.parse(rawSpec); } catch (err) {
      process.stderr.write(`Invalid GALIAIS_MCP_SPEC_JSON: ${err.message}\n`);
      process.exit(2);
    }
  }
  const socketPath = process.env.GALIAIS_MCP_POOL_SOCKET || spec.socketPath || "";
  runMcpPoolStub({
    ...spec,
    socketPath,
    serverName: process.env.GALIAIS_MCP_SERVER_NAME || spec.serverName || "",
  }).then(res => {
    process.exit(res?.ok === false ? 1 : 0);
  }).catch(err => {
    process.stderr.write(`mcp-pool-stub failed (${err?.code || "ERR"}): ${err?.message || err}\n`);
    process.exit(1);
  });
}
