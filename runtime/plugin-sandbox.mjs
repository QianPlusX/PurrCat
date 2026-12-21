// A per-plugin Linux process. Only trusted bootstrap code runs before the
// seccomp handshake. The parent delivers source text only after that handshake.
import {execFile, spawn} from "node:child_process";
import {createHash, randomUUID} from "node:crypto";
import {EventEmitter, once} from "node:events";
import {closeSync, constants as fsFlags, rmSync} from "node:fs";
import fs from "node:fs/promises";
import path from "node:path";
import {fileURLToPath} from "node:url";
import {promisify} from "node:util";
import vm from "node:vm";

const SELF = fileURLToPath(import.meta.url);
const MAX_FRAME = 16 * 1024 * 1024;
const MAX_PENDING = 2 * MAX_FRAME;
const MAX_SOURCE = 2 * 1024 * 1024;
const MAX_MODULES = 128;
const CHILD_ARG = "--plugin-sandbox";
const GUARD_FD = 3;
const GUARD_FILE = "/proc/self/fd/" + GUARD_FD;
const stringify = JSON.stringify;
let cachedDevGuardPromise = null;

async function nativeGuard() {
  if (process.platform !== "linux" || !["x64", "arm64"].includes(process.arch)) {
    throw new Error("系统不支持 Linux 插件进程隔离");
  }
  const binary = path.join(path.dirname(SELF), `plugin-sandbox-${process.arch}.node`);
  const packaged = await fs.lstat(binary).catch(error => {
    if (error.code !== "ENOENT") throw error;
    return null;
  });
  if (packaged) {
    if (!packaged.isFile()) throw new Error("插件隔离组件无效");
    return {binary, clean: async () => {}};
  }

  // Dev checkout cache: private 0700 per-process temp dir keyed by plugin-sandbox.c hash.
  if (!cachedDevGuardPromise) {
    cachedDevGuardPromise = (async () => {
      const temp = await fs.mkdtemp("/tmp/purrcat-plugin-guard-");
      await fs.chmod(temp, 0o700).catch(() => {});
      const output = path.join(temp, "guard.node");
      try {
        await promisify(execFile)("/usr/bin/cc", ["-O2", "-nostdlib", "-shared", "-fPIC",
          "-Wl,-z,relro,-z,now,-z,noexecstack,-z,max-page-size=16384", "-o", output, path.join(path.dirname(SELF), "plugin-sandbox.c")], {
          cwd: temp, env: {LANG: "C", PATH: "/usr/bin:/bin", TMPDIR: temp}, timeout: 8000, maxBuffer: 16384,
        });
        process.once("exit", () => { try { rmSync(temp, {recursive: true, force: true}); } catch {} });
        return output;
      } catch (err) {
        cachedDevGuardPromise = null;
        await fs.rm(temp, {recursive: true, force: true}).catch(() => {});
        throw new Error(`缺少插件进程隔离组件，无法编译：${err.code || "cc"}`);
      }
    })();
  }
  const output = await cachedDevGuardPromise;
  return {binary: output, clean: async () => {}};
}

async function readSources(pluginRoot, entryUrl) {
  if (!pluginRoot || !path.isAbsolute(pluginRoot)) throw new Error("缺少插件目录");
  const root = await fs.realpath(pluginRoot);
  const entry = path.relative(root, fileURLToPath(entryUrl));
  const sources = [];
  let total = 0;
  let entries = 0;
  async function visit(dir, depth) {
    if (depth > 12) throw new Error("插件目录过深");
    for await (const item of await fs.opendir(dir)) {
      if (++entries > 1024) throw new Error("插件目录项目过多");
      if (item.name.startsWith(".") || item.name === "node_modules") continue;
      const file = path.join(dir, item.name);
      if (item.isSymbolicLink()) throw new Error("隔离插件目录不支持符号链接");
      if (item.isDirectory()) {
        await visit(file, depth + 1);
        continue;
      }
      if (!item.isFile() || !/\.m?js$/.test(item.name)) continue;
      if (sources.length >= MAX_MODULES) throw new Error("插件模块超过 128 个");
      const handle = await fs.open(file, fsFlags.O_RDONLY | fsFlags.O_NOFOLLOW | fsFlags.O_NONBLOCK);
      try {
        // Verify the opened descriptor, not just the pathname checked earlier.
        const stat = await handle.stat();
        if (!stat.isFile() || stat.nlink !== 1 || await fs.realpath(`/proc/self/fd/${handle.fd}`) !== file) {
          throw new Error("插件模块路径无效");
        }
        if (stat.size + total > MAX_SOURCE) throw new Error("插件源码超过 2 MiB");
        const bytes = Buffer.alloc(stat.size + 1);
        const {bytesRead} = await handle.read(bytes, 0, bytes.length, 0);
        if (bytesRead !== stat.size) throw new Error("插件模块读取期间发生变化");
        total += bytesRead;
        sources.push([path.relative(root, file), bytes.toString("utf8", 0, bytesRead)]);
      } finally {
        await handle.close();
      }
    }
  }
  await visit(root, 0);
  if (!sources.some(([name]) => name === entry)) throw new Error("隔离插件入口必须是插件目录内的 JavaScript 模块");
  sources.sort(([a], [b]) => a < b ? -1 : a > b ? 1 : 0);
  return {entry, sources};
}

function frame(message, token = "") {
  const line = token + stringify(message) + "\n";
  if (Buffer.byteLength(line) > MAX_FRAME) throw new Error("插件消息超过 16 MiB");
  return line;
}

// A bounded JSON pipe avoids Node's child_process control protocol and stops
// incomplete, malformed or oversized frames before they reach host callbacks.
function receive(stream, onLine, fail) {
  let parts = [];
  let size = 0;
  let stopped = false;
  stream.on("error", fail);
  stream.on("data", chunk => {
    if (stopped) return;
    try {
      let start = 0;
      while (start < chunk.length) {
        const end = chunk.indexOf(10, start);
        const part = chunk.subarray(start, end === -1 ? chunk.length : end);
        size += part.length;
        if (size > MAX_FRAME) throw new Error("插件消息超过 16 MiB");
        parts.push(part);
        if (end === -1) break;
        const line = Buffer.concat(parts, size).toString("utf8");
        parts = [];
        size = 0;
        onLine(line);
        start = end + 1;
      }
    } catch (err) {
      stopped = true;
      fail(err);
    }
  });
}

export function spawnSandbox(init, pluginRoot, onSourceDigest) {
  const port = new EventEmitter();
  let child, guard, token;
  let stopped = false;
  let queued = [];
  let queuedBytes = 0;
  const timer = setTimeout(() => fail(new Error("插件隔离进程启动超时")), 10000);
  timer.unref();

  let stopping = null;

  function fail(err) {
    if (stopped) return;
    void port.terminate();
    port.emit("error", err);
  }

  function write(line) {
    if (stopped) return;
    if (child.stdin.writableLength + Buffer.byteLength(line) > MAX_PENDING) {
      fail(new Error("插件进程消息积压过多"));
      return;
    }
    child.stdin.write(line);
  }

  port.postMessage = message => {
    if (stopped) return;
    const line = frame(message);
    if (token) return write(line);
    if ((queuedBytes += Buffer.byteLength(line)) > MAX_PENDING) throw new Error("插件启动队列已满");
    queued.push(line);
  };
  port.terminate = () => stopping ??= (async () => {
    stopped = true;
    clearTimeout(timer);
    queued = [];
    if (child && child.exitCode === null && child.signalCode === null) {
      const closed = once(child, "close").catch(() => {});
      child.kill("SIGKILL");
      await closed;
    }
    if (guard) await guard.clean().catch(() => {});
  })();

  async function start() {
    const {entry, sources} = await readSources(pluginRoot, init.entryUrl);
    if (stopped) return;
    onSourceDigest?.(createHash("sha256").update(stringify([entry, sources])).digest("hex"));
    guard = await nativeGuard();
    if (stopped) return guard.clean();
    const {hostId, apiVersion, generationId, generationSeq} = init.hostInfo || {};
    let initial = frame({
      entry, sources,
      init: {pluginId: init.pluginId, executionTier: "process-isolated", settings: init.settings,
        hostInfo: {hostId, apiVersion, generationId, generationSeq}, grantedCapabilities: init.grantedCapabilities},
    });
    // Pin a single descriptor for both stages. LD_PRELOAD parses spaces and
    // colons in pathnames as library separators, so never give it a user path.
    const file = await fs.open(guard.binary, fsFlags.O_RDONLY | fsFlags.O_NOFOLLOW);
    try {
      if (stopped) return;
      child = spawn(process.execPath, ["--experimental-vm-modules", "--jitless", "--no-warnings",
        "--disallow-code-generation-from-strings", "--disable-proto=throw", "--max-old-space-size=128",
        "--max-semi-space-size=16", SELF, CHILD_ARG], {
        cwd: "/", stdio: ["pipe", "pipe", "ignore", file.fd],
        env: {LANG: "C", TZ: "UTC", HOME: "/nonexistent", UV_THREADPOOL_SIZE: "1",
          UV_USE_IO_URING: "0", LD_PRELOAD: GUARD_FILE},
      });
    } finally {
      void file.close().catch(() => {});
    }
    child.on("error", fail);
    child.stdin.on("error", fail);
    child.once("close", (code, signal) => {
      if (stopped) return;
      void port.terminate();
      port.emit("exit", code ?? signal);
    });
    let windowStart = Date.now(), count = 0, bytes = 0;
    receive(child.stdout, line => {
      if (stopped) return;
      if (!token) {
        const ready = JSON.parse(line);
        if (ready?.type !== "ready" || !/^[0-9a-f-]{36}$/.test(ready.token)) {
          throw new Error(`插件进程隔离启动失败：${ready?.error || "握手无效"}`);
        }
        token = ready.token;
        clearTimeout(timer);
        void guard.clean().catch(() => {});
        write(initial);
        initial = "";
        for (const msg of queued) write(msg);
        queued = [];
        return;
      }
      if (!line.startsWith(token)) throw new Error("插件进程消息来源无效");
      if (Date.now() - windowStart >= 1000) {
        windowStart = Date.now();
        count = bytes = 0;
      }
      if (++count > 4096 || (bytes += Buffer.byteLength(line)) > 24 * 1024 * 1024) {
        throw new Error("插件进程消息过于频繁");
      }
      port.emit("message", JSON.parse(line.slice(token.length)));
    }, fail);
  }
  void start().catch(fail);
  return port;
}

function loader(entry, sources, port) {
  const files = new Map(sources);
  const modules = new Map();
  const console = Object.create(null);
  for (const level of ["info", "warn", "error"]) {
    console[level] = (...args) => port.postMessage({type: "log", level, message: args.map(String).join(" ").slice(0, 1000)});
  }
  console.log = console.info;
  Object.freeze(console);
  const safeCrypto = Object.freeze(Object.assign(Object.create(null), {
    randomUUID: () => randomUUID(),
    sha256: input => createHash("sha256").update(String(input ?? ""), "utf8").digest("hex"),
  }));
  const safeBtoa = str => Buffer.from(String(str ?? ""), "latin1").toString("base64");
  const safeAtob = b64 => Buffer.from(String(b64 ?? ""), "base64").toString("latin1");
  // vm provides a minimal SDK environment. The security boundary is the
  // process-wide kernel filter, including on Node's pre-existing libuv threads.
  const context = vm.createContext(Object.assign(Object.create(null), {
    console, AbortController, AbortSignal, URL, URLSearchParams, TextEncoder, TextDecoder,
    setTimeout, clearTimeout, setInterval, clearInterval, queueMicrotask, structuredClone,
    btoa: safeBtoa, atob: safeAtob,
    crypto: safeCrypto,
  }), {codeGeneration: {strings: false, wasm: false}});
  function link(specifier, parent) {
    if (!/^\.{1,2}\//.test(specifier)) throw new Error("隔离插件只支持包内相对导入");
    const name = path.posix.join(path.posix.dirname(parent.identifier), specifier);
    return moduleFor(name);
  }
  function moduleFor(name) {
    if (!files.has(name)) throw new Error("隔离插件模块不存在或路径越界");
    if (!modules.has(name)) {
      modules.set(name, new vm.SourceTextModule(files.get(name), {
        context, identifier: name,
        initializeImportMeta(meta) { meta.url = "plugin:/" + name; },
        importModuleDynamically: (specifier, parent) => evaluate(link(specifier, parent)),
      }));
    }
    return modules.get(name);
  }
  // Overlapping dynamic imports may also share static dependencies. Serialize
  // linking only. Evaluation can await other dynamic imports and must stay free.
  const evaluations = new Map();
  let linking = Promise.resolve();
  function evaluate(mod) {
    if (!evaluations.has(mod)) {
      const linked = linking.then(() => mod.status === "unlinked" ? mod.link(link) : undefined);
      linking = linked.catch(() => {});
      evaluations.set(mod, linked.then(async () => {
        if (mod.status === "errored") throw mod.error;
        await mod.evaluate();
        return mod;
      }));
    }
    return evaluations.get(mod);
  }
  return async () => (await evaluate(moduleFor(entry))).namespace;
}

async function bootstrap() {
  delete process.env.LD_PRELOAD;
  const {runWorkerRuntime} = await import("./plugin-worker-host.mjs");
  const input = process.stdin, output = process.stdout;
  const write = output.write.bind(output);
  const token = randomUUID();
  // Warm the thread pool before clone is denied. Check its access after TSYNC,
  // independently of the addon's return value, before accepting any input.
  await fs.access("/dev/null", fsFlags.R_OK);
  const guard = {exports: {}};
  try { process.dlopen(guard, GUARD_FILE); }
  finally { closeSync(GUARD_FD); }
  if (guard.exports !== true || process.geteuid() === 0) {
    throw new Error("系统隔离未生效");
  }
  const blocked = await fs.open("/dev/null", "r").then(async handle => {
    await handle.close();
    return false;
  }, error => error.code === "EPERM");
  if (!blocked) throw new Error("系统隔离校验失败");
  const port = new EventEmitter();
  port.postMessage = message => {
    if (output.writableLength > MAX_PENDING) throw new Error("插件进程消息积压过多");
    write(frame(message, token));
  };
  let initialized = false;
  receive(input, line => {
    const data = JSON.parse(line);
    if (!initialized) {
      initialized = true;
      runWorkerRuntime(data.init, port, loader(data.entry, data.sources, port));
    } else {
      port.emit("message", data);
    }
  }, () => process.exit(1));
  input.once("end", () => process.exit(0));
  write(frame({type: "ready", token}));
}

if (process.argv[1] === SELF && process.argv[2] === CHILD_ARG) {
  void bootstrap().catch(err => {
    process.stdout.write(frame({type: "failed", error: String(err.message || err).slice(0, 300)}), () => process.exit(1));
  });
}
