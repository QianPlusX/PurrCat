// 跨平台 Chrome / Edge DevTools Protocol (CDP) 浏览器深度接管桥（零外部依赖）：
// - 常驻 WebSocket 连接池（按 wsUrl 复用 + 请求 ID 多路复用 + 60s 空闲自动回收 + 断线自愈）；
// - Linux/macOS 原生支持零 TCP 端口 `--remote-debugging-pipe` (fd 3/4) 持久通道；
// - 支持真实 CDP 键鼠输入、交互元素编号快照 (snapshot/ref)、wait_for、scroll、press、close 与 WebMCP。
import {spawn} from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";

const CDP_WS_IDLE_MS = 60_000;
const TAB_CACHE_TTL_MS = 1500;
const cdpWsPool = new Map(); // wsUrl -> PooledCdpSocket
const tabCache = new Map(); // port -> {ts, tabs}
const pipeSessions = new Map(); // profileDir -> NodeCdpPipeSession

function invalidateTabCache(port) {
  if (port) tabCache.delete(port);
  else tabCache.clear();
}

function evictPooledWs(wsUrl) {
  const entry = cdpWsPool.get(wsUrl);
  if (!entry) return;
  cdpWsPool.delete(wsUrl);
  entry.close("evicted");
}

export function closeAllCdpConnections() {
  for (const wsUrl of [...cdpWsPool.keys()]) evictPooledWs(wsUrl);
  for (const [k, s] of [...pipeSessions.entries()]) {
    pipeSessions.delete(k);
    try { s.close(); } catch {}
  }
  tabCache.clear();
}

class PooledCdpSocket {
  constructor(wsUrl) {
    this.wsUrl = wsUrl;
    this.ws = null;
    this.openPromise = null;
    this.nextId = 1;
    this.pending = new Map();
    this.idleTimer = null;
    this.closed = false;
  }

  touchIdle() {
    if (this.idleTimer) clearTimeout(this.idleTimer);
    if (this.pending.size > 0 || this.closed) return;
    this.idleTimer = setTimeout(() => {
      if (this.pending.size === 0) evictPooledWs(this.wsUrl);
    }, CDP_WS_IDLE_MS);
    this.idleTimer.unref?.();
  }

  ensureOpen(connectTimeoutMs = 8000) {
    if (this.ws && this.ws.readyState === WebSocket.OPEN) return Promise.resolve();
    if (this.openPromise) return this.openPromise;
    this.closed = false;
    this.openPromise = new Promise((resolve, reject) => {
      let settled = false;
      const ws = new WebSocket(this.wsUrl);
      this.ws = ws;
      const timer = setTimeout(() => {
        if (settled) return;
        settled = true;
        this.openPromise = null;
        this.close("CDP WebSocket 连接超时");
        reject(new Error("CDP WebSocket 连接超时"));
      }, connectTimeoutMs);
      ws.addEventListener("open", () => {
        if (settled) return;
        settled = true;
        clearTimeout(timer);
        this.openPromise = null;
        this.touchIdle();
        resolve();
      });
      ws.addEventListener("message", ev => {
        let msg;
        try { msg = JSON.parse(String(ev.data || "")); } catch { return; }
        const id = msg?.id;
        if (id === undefined || !this.pending.has(id)) return;
        const waiter = this.pending.get(id);
        this.pending.delete(id);
        clearTimeout(waiter.timer);
        this.touchIdle();
        if (msg.error) waiter.reject(new Error(msg.error.message || "CDP 执行失败"));
        else waiter.resolve(msg.result || {});
      });
      ws.addEventListener("error", () => {
        const err = new Error("无法建立 CDP WebSocket 连接");
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          this.openPromise = null;
          reject(err);
        }
        this.close(err.message);
      });
      ws.addEventListener("close", () => {
        const err = new Error("CDP 连接已关闭");
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          this.openPromise = null;
          reject(err);
        }
        this.close(err.message);
      });
    });
    return this.openPromise;
  }

  async send(method, params = {}, timeoutMs = 15_000) {
    if (typeof WebSocket !== "function") {
      throw new Error("当前 Node.js 版本不支持全局 WebSocket，请升级至 Node.js >= 22");
    }
    await this.ensureOpen(Math.min(timeoutMs, 8000));
    if (!this.ws || this.ws.readyState !== WebSocket.OPEN) {
      throw new Error("CDP WebSocket 未就绪");
    }
    if (this.idleTimer) {
      clearTimeout(this.idleTimer);
      this.idleTimer = null;
    }
    const id = this.nextId++;
    return await new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        this.touchIdle();
        reject(new Error(`CDP 命令 ${method} 超时`));
      }, timeoutMs);
      this.pending.set(id, {resolve, reject, timer});
      try {
        this.ws.send(JSON.stringify({id, method, params}));
      } catch (err) {
        this.pending.delete(id);
        clearTimeout(timer);
        this.close(err?.message || "CDP 发送失败");
        reject(err);
      }
    });
  }

  close(reason = "closed") {
    if (this.closed) return;
    this.closed = true;
    if (this.idleTimer) {
      clearTimeout(this.idleTimer);
      this.idleTimer = null;
    }
    if (cdpWsPool.get(this.wsUrl) === this) cdpWsPool.delete(this.wsUrl);
    for (const [id, waiter] of this.pending) {
      clearTimeout(waiter.timer);
      waiter.reject(new Error(reason));
      this.pending.delete(id);
    }
    const ws = this.ws;
    this.ws = null;
    this.openPromise = null;
    try { ws?.close(); } catch {}
  }
}

async function sendCdpCommand(wsUrl, method, params = {}, timeoutMs = 15_000) {
  let conn = cdpWsPool.get(wsUrl);
  if (!conn || conn.closed) {
    conn = new PooledCdpSocket(wsUrl);
    cdpWsPool.set(wsUrl, conn);
  }
  try {
    return await conn.send(method, params, timeoutMs);
  } catch (err) {
    // 若复用的长连接刚好被对端空闲关闭，清理后自动建新连接重试一次幂等连接握手
    if (/已关闭|未就绪|WebSocket/.test(String(err?.message || "")) && cdpWsPool.get(wsUrl) !== conn) {
      const fresh = new PooledCdpSocket(wsUrl);
      cdpWsPool.set(wsUrl, fresh);
      return await fresh.send(method, params, timeoutMs);
    }
    throw err;
  }
}

/** Linux/macOS 零 TCP 端口 `--remote-debugging-pipe` (fd 3/4) NUL 分隔持久会话。 */
class NodeCdpPipeSession {
  constructor(child, profile) {
    this.child = child;
    this.profile = profile;
    this.toApp = child.stdio[3];
    this.fromApp = child.stdio[4];
    this.nextId = 1;
    this.pending = new Map();
    this.sessions = new Map(); // targetId -> flattened sessionId
    this.buf = Buffer.alloc(0);
    this.closed = false;
    this.fromApp.on("data", chunk => {
      this.buf = Buffer.concat([this.buf, chunk]);
      let nul;
      while ((nul = this.buf.indexOf(0)) >= 0) {
        const raw = this.buf.subarray(0, nul).toString("utf8").trim();
        this.buf = this.buf.subarray(nul + 1);
        if (!raw) continue;
        let msg;
        try { msg = JSON.parse(raw); } catch { continue; }
        const id = msg?.id;
        if (id !== undefined && this.pending.has(id)) {
          const w = this.pending.get(id);
          this.pending.delete(id);
          clearTimeout(w.timer);
          if (msg.error) w.reject(new Error(msg.error.message || "CDP Pipe 执行失败"));
          else w.resolve(msg.result || {});
        }
      }
    });
    this.fromApp.once("close", () => this.close("CDP Pipe 已关闭"));
    child.once("exit", () => this.close("CDP Pipe 浏览器已退出"));
  }

  call(method, params = {}, sessionId = "", timeoutMs = 15_000) {
    if (this.closed) return Promise.reject(new Error("CDP Pipe 会话已关闭"));
    const id = this.nextId++;
    const req = {id, method, params, ...(sessionId ? {sessionId} : {})};
    return new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        this.pending.delete(id);
        reject(new Error(`CDP Pipe 命令超时：${method}`));
      }, timeoutMs);
      this.pending.set(id, {resolve, reject, timer});
      try {
        this.toApp.write(Buffer.concat([Buffer.from(JSON.stringify(req), "utf8"), Buffer.from([0])]));
      } catch (err) {
        this.pending.delete(id);
        clearTimeout(timer);
        reject(err);
      }
    });
  }

  async attachTarget(targetId) {
    const cached = this.sessions.get(targetId);
    if (cached) return cached;
    const res = await this.call("Target.attachToTarget", {targetId, flatten: true}, "", 8000);
    const sid = String(res?.sessionId || "").trim();
    if (!sid) throw new Error("CDP Pipe 附着标签页失败：缺少 sessionId");
    if (!this.closed) this.sessions.set(targetId, sid);
    return sid;
  }

  dropTargetSession(targetId) {
    this.sessions.delete(targetId);
  }

  close(reason = "CDP Pipe 会话已关闭") {
    if (this.closed) return;
    this.closed = true;
    this.sessions.clear();
    if (pipeSessions.get(this.profile) === this) pipeSessions.delete(this.profile);
    for (const [id, w] of this.pending) {
      clearTimeout(w.timer);
      w.reject(new Error(reason));
      this.pending.delete(id);
    }
    try { this.toApp?.destroy(); } catch {}
    try { this.fromApp?.destroy(); } catch {}
    try { this.child?.kill(); } catch {}
  }
}

async function launchNodeCdpPipe(exe, profileDir, url, headless) {
  if (process.platform === "win32") {
    throw new Error("Windows 不支持 fd 3/4 --remote-debugging-pipe，请回退隔离端口模式");
  }
  fs.mkdirSync(profileDir, {recursive: true, mode: 0o700});
  const args = ["--remote-debugging-pipe", `--user-data-dir=${profileDir}`, "--no-first-run"];
  if (headless) args.push("--headless=new", "--disable-background-mode");
  if (url) args.push(url);
  const child = spawn(exe, args, {stdio: ["ignore", "ignore", "ignore", "pipe", "pipe"], windowsHide: true});
  await new Promise((resolve, reject) => { child.once("spawn", resolve); child.once("error", reject); });
  const prev = pipeSessions.get(profileDir);
  if (prev) prev.close();
  const sess = new NodeCdpPipeSession(child, profileDir);
  pipeSessions.set(profileDir, sess);
  return sess;
}

async function fetchCdpTargets(port, forceRefresh = false) {
  const cached = !forceRefresh ? tabCache.get(port) : null;
  if (cached && Date.now() - cached.ts < TAB_CACHE_TTL_MS) return cached.tabs;
  const res = await fetch(`http://127.0.0.1:${port}/json/list`, {signal: AbortSignal.timeout(4000)});
  if (!res.ok) throw new Error(`CDP 端口 ${port} 响应异常 · ${res.status}`);
  const list = await res.json();
  const pages = Array.isArray(list) ? list.filter(t => t.type === "page") : [];
  tabCache.set(port, {ts: Date.now(), tabs: pages});
  return pages;
}

function findBrowserExecutable(pref = "auto") {
  const candidates = [];
  if (process.platform === "win32") {
    const pf = process.env["ProgramFiles"] || "C:\\Program Files";
    const pf86 = process.env["ProgramFiles(x86)"] || "C:\\Program Files (x86)";
    const localApp = process.env.LOCALAPPDATA || "";
    const edge = [
      path.join(pf86, "Microsoft\\Edge\\Application\\msedge.exe"),
      path.join(pf, "Microsoft\\Edge\\Application\\msedge.exe"),
    ];
    const chrome = [
      path.join(pf, "Google\\Chrome\\Application\\chrome.exe"),
      path.join(pf86, "Google\\Chrome\\Application\\chrome.exe"),
      localApp ? path.join(localApp, "Google\\Chrome\\Application\\chrome.exe") : "",
    ];
    candidates.push(...(pref === "edge" ? [...edge, ...chrome] : [...chrome, ...edge]));
  } else if (process.platform === "darwin") {
    const chrome = "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome";
    const edge = "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge";
    candidates.push(...(pref === "edge" ? [edge, chrome] : [chrome, edge]));
  } else {
    candidates.push("/usr/bin/google-chrome", "/usr/bin/chromium", "/usr/bin/chromium-browser", "/usr/bin/microsoft-edge");
  }
  return candidates.find(p => p && fs.existsSync(p)) || null;
}

async function privateEndpoint(profile) {
  const [portText, browserPath] = (await fs.promises.readFile(path.join(profile, "DevToolsActivePort"), "utf8")).trim().split(/\r?\n/);
  const port = Number(portText);
  if (!Number.isInteger(port) || port < 1 || port > 65535 || !browserPath?.startsWith("/devtools/browser/")) throw new Error("后台浏览器端点无效");
  const res = await fetch(`http://127.0.0.1:${port}/json/version`, {signal: AbortSignal.timeout(1500)});
  if ((await res.json()).webSocketDebuggerUrl !== `ws://127.0.0.1:${port}${browserPath}`) throw new Error("后台浏览器已更换");
  return port;
}

export async function handleBrowserCdp(params = {}, defaultPort = 9222, isolated = false) {
  const act = String(params.action || "tabs").trim().toLowerCase();
  let port = Math.max(1024, Math.min(65535, Number(params.cdpPort) || defaultPort || 9222));
  const privateProfile = path.join(os.homedir(), ".galiais-pc-agent", "headless-browser");
  const profileDir = isolated ? privateProfile : path.join(os.homedir(), ".galiais-pc-agent", `cdp-profile-${port}`);
  let pipeSess = act !== "launch" ? pipeSessions.get(profileDir) : null;
  if (pipeSess?.closed) {
    pipeSessions.delete(profileDir);
    pipeSess = null;
  }
  if (isolated && act !== "launch" && !pipeSess) {
    try { port = await privateEndpoint(privateProfile); }
    catch { throw new Error("后台浏览器未连接，请先启动后台浏览器"); }
  }

  if (act === "launch") {
    const exe = findBrowserExecutable(params.browser || "auto");
    if (!exe) throw new Error("未在系统常规目录找到 Chrome 或 Edge，请手动使用 --remote-debugging-port=9222 启动浏览器");
    if (params.url && String(params.url).startsWith("-")) throw new Error("浏览器地址无效");
    if (String(params.transport || "").toLowerCase() === "pipe" && process.platform !== "win32") {
      const sess = await launchNodeCdpPipe(exe, profileDir, params.url ? String(params.url) : "", isolated);
      try {
        const ver = await sess.call("Browser.getVersion", {}, "", 8000);
        return {ok: true, transport: "pipe", zeroTcpPort: true, profileDir, browser: ver};
      } catch (err) {
        sess.close();
        throw new Error(`CDP Pipe 握手失败：${err.message}`);
      }
    }
    fs.mkdirSync(profileDir, {recursive: true});
    const args = [`--remote-debugging-port=${isolated ? 0 : port}`, `--user-data-dir=${profileDir}`, "--no-first-run"];
    if (isolated) args.push("--headless=new", "--disable-background-mode");
    if (params.url) args.push(String(params.url));
    const child = spawn(exe, args, {detached: true, stdio: "ignore", windowsHide: true});
    await new Promise((resolve, reject) => { child.once("spawn", resolve); child.once("error", reject); });
    child.unref();
    invalidateTabCache(port);
    if (isolated) {
      for (let i = 0; i < 80; i++) {
        try { port = await privateEndpoint(profileDir); return {ok: true, tabs: await fetchCdpTargets(port, true).then(ts => ts.map(t => ({id:t.id, title:t.title, url:t.url})))}; }
        catch { await new Promise(resolve => setTimeout(resolve, 100)); }
      }
      child.kill();
      throw new Error("后台浏览器启动超时");
    }
    return {ok: true, launched: exe, cdpPort: port, profileDir};
  }

  let tabs;
  if (pipeSess) {
    const tRes = await pipeSess.call("Target.getTargets", {}, "", 8000);
    tabs = Array.isArray(tRes?.targetInfos)
      ? tRes.targetInfos.filter(t => t?.type === "page").map(t => ({id: t.targetId, title: t.title || "", url: t.url || ""}))
      : [];
  } else {
    try {
      tabs = await fetchCdpTargets(port, act === "tabs" || act === "open" || act === "close");
    } catch (err) {
      throw new Error(`无法连接本机 CDP 浏览器 127.0.0.1:${port} · ${err.message}。请运行 galiais pc browser --json '{"action":"launch"}' 启动 Chrome 或 Edge 并开启调试端口。`);
    }
  }

  if (act === "tabs") {
    return {
      ...(pipeSess ? {transport: "pipe"} : {cdpPort: port}),
      tabs: tabs.map(t => ({id: t.id, title: t.title, url: t.url})),
    };
  }

  if (act === "open") {
    const url = String(params.url || "about:blank");
    if (pipeSess) {
      const cRes = await pipeSess.call("Target.createTarget", {url}, "", 8000);
      if (!cRes?.targetId) throw new Error("CDP Pipe 无法创建浏览器标签页");
      return {ok: true, id: cRes.targetId, url, title: "", transport: "pipe"};
    }
    const r = await fetch(`http://127.0.0.1:${port}/json/new?${encodeURIComponent(url)}`, {method: "PUT", signal: AbortSignal.timeout(6000)});
    const tab = await r.json().catch(() => ({}));
    if (!r.ok || !tab.id) throw new Error("无法创建浏览器标签页");
    invalidateTabCache(port);
    return {ok: true, id: tab.id, url: tab.url || url, title: tab.title || ""};
  }

  if (act === "close") {
    const closeId = String(params.targetId || tabs[0]?.id || "").trim();
    if (!closeId) throw new Error("未找到可关闭的标签页");
    if (pipeSess) {
      pipeSess.dropTargetSession(closeId);
      await pipeSess.call("Target.closeTarget", {targetId: closeId}, "", 8000);
      return {ok: true, closedId: closeId, transport: "pipe"};
    }
    const hit = tabs.find(t => t.id === closeId);
    if (hit?.webSocketDebuggerUrl) evictPooledWs(hit.webSocketDebuggerUrl);
    const r = await fetch(`http://127.0.0.1:${port}/json/close/${encodeURIComponent(closeId)}`, {signal: AbortSignal.timeout(5000)});
    invalidateTabCache(port);
    if (!r.ok) throw new Error(`关闭标签页失败 · ${r.status}`);
    return {ok: true, closedId: closeId};
  }

  if (isolated && !params.targetId) throw new Error("请选择后台标签页并提供 targetId");
  const target = (params.targetId ? tabs.find(t => t.id === params.targetId) : tabs[0]);
  if (!target || (!pipeSess && !target.webSocketDebuggerUrl)) throw new Error("未找到可用的浏览器页面标签");
  let execCdp;
  if (pipeSess) {
    const sessionId = await pipeSess.attachTarget(target.id);
    execCdp = (method, cdpParams = {}, timeoutMs = 15_000) => pipeSess.call(method, cdpParams, sessionId, timeoutMs);
  } else {
    const wsUrl = target.webSocketDebuggerUrl;
    execCdp = (method, cdpParams = {}, timeoutMs = 15_000) => sendCdpCommand(wsUrl, method, cdpParams, timeoutMs);
  }

  if (act === "navigate") {
    const url = String(params.url || "").trim();
    if (!url) throw new Error("navigate 需提供 url");
    const res = await execCdp("Page.navigate", {url});
    invalidateTabCache(port);
    const waitUntil = String(params.waitUntil || "domcontentloaded").toLowerCase();
    let readyState = "";
    let finalUrl = url;
    let title = "";
    if (waitUntil !== "none") {
      const waitMs = Math.max(500, Math.min(20_000, Number(params.timeoutMs) || 10_000));
      const deadline = Date.now() + waitMs;
      const wantComplete = waitUntil === "load" || waitUntil === "complete";
      while (Date.now() < deadline) {
        const st = await execCdp("Runtime.evaluate", {
          expression: `(() => ({readyState: document.readyState, url: location.href, title: document.title}))()`,
          returnByValue: true,
        }, 4000).catch(() => null);
        const v = st?.result?.value;
        if (v) {
          readyState = String(v.readyState || "");
          finalUrl = String(v.url || finalUrl);
          title = String(v.title || "");
          if (wantComplete ? readyState === "complete" : (readyState === "interactive" || readyState === "complete")) break;
        }
        await new Promise(r => setTimeout(r, 150));
      }
    }
    return {ok: true, targetId: target.id, url: finalUrl, title, readyState, frameId: res.frameId || ""};
  }

  if (act === "wait_for") {
    const sel = String(params.selector || "").trim();
    const wantText = String(params.text || "").trim();
    const waitMs = Math.max(200, Math.min(30_000, Number(params.timeoutMs) || 10_000));
    const deadline = Date.now() + waitMs;
    while (Date.now() < deadline) {
      const expr = `(() => {
        const sel = ${JSON.stringify(sel)};
        const txt = ${JSON.stringify(wantText)};
        if (sel) {
          const el = document.querySelector(sel);
          if (!el) return {matched: false};
          const r = el.getBoundingClientRect();
          const visible = r.width > 0 && r.height > 0;
          return {matched: visible || !${params.visible === true}, tag: el.tagName, text: (el.innerText || "").trim().slice(0, 120)};
        }
        if (txt) {
          const body = document.body?.innerText || "";
          return {matched: body.includes(txt)};
        }
        return {matched: document.readyState === "complete", readyState: document.readyState};
      })()`;
      const res = await execCdp("Runtime.evaluate", {expression: expr, returnByValue: true}, 5000).catch(() => null);
      const val = res?.result?.value;
      if (val?.matched) return {ok: true, targetId: target.id, ...val};
      await new Promise(r => setTimeout(r, 150));
    }
    throw new Error(`等待超时 · ${Math.round(waitMs / 1000)}s：未匹配 ${sel || wantText || "页面加载完成"}`);
  }

  if (act === "snapshot") {
    const maxItems = Math.max(10, Math.min(200, Number(params.maxElements) || 80));
    const expr = `(() => {
      const q = 'a[href],button,input,textarea,select,[role="button"],[role="link"],[role="textbox"],[role="menuitem"],[role="tab"],[contenteditable="true"],[onclick]';
      const nodes = Array.from(document.querySelectorAll(q));
      const refs = Object.create(null);
      const elements = [];
      let idx = 0;
      for (const el of nodes) {
        if (elements.length >= ${maxItems}) break;
        const r = el.getBoundingClientRect();
        if (r.width <= 1 || r.height <= 1) continue;
        const st = getComputedStyle(el);
        if (st.visibility === "hidden" || st.display === "none" || Number(st.opacity) === 0) continue;
        const ref = "e" + (++idx);
        refs[ref] = el;
        const tag = el.tagName.toLowerCase();
        const role = el.getAttribute("role") || "";
        const label = (el.getAttribute("aria-label") || el.innerText || el.getAttribute("placeholder") || el.getAttribute("title") || el.value || "").replace(/\\s+/g, " ").trim().slice(0, 80);
        elements.push({
          ref,
          tag,
          ...(role ? {role} : {}),
          ...(el.type ? {type: String(el.type)} : {}),
          ...(label ? {text: label} : {}),
          ...(el.href ? {href: String(el.href).slice(0, 160)} : {}),
          x: Math.round(r.left + r.width / 2),
          y: Math.round(r.top + r.height / 2),
        });
      }
      window.__galiaisRefs = refs;
      return {ok: true, title: document.title, url: location.href, viewport: {w: window.innerWidth, h: window.innerHeight}, count: elements.length, elements};
    })()`;
    const res = await execCdp("Runtime.evaluate", {expression: expr, returnByValue: true});
    return {targetId: target.id, ...(res.result?.value || {ok: true, elements: []})};
  }

  if (act === "eval") {
    const expression = String(params.expression || "").trim();
    if (!expression) throw new Error("eval 需提供 expression");
    const res = await execCdp("Runtime.evaluate", {expression, returnByValue: true, awaitPromise: true});
    if (res.exceptionDetails) {
      throw new Error(res.exceptionDetails.exception?.description || res.exceptionDetails.text || "JS 执行异常");
    }
    return {ok: true, targetId: target.id, value: res.result?.value};
  }

  if (act === "read") {
    const expr = `(() => ({ title: document.title, url: location.href, text: (document.body?.innerText || "").slice(0, 16000), links: Array.from(document.querySelectorAll("a[href]")).slice(0, 40).map(a => ({ text: (a.innerText || "").trim().slice(0, 80), href: a.href })) }))()`;
    const res = await execCdp("Runtime.evaluate", {expression: expr, returnByValue: true});
    return {ok: true, targetId: target.id, ...(res.result?.value || {})};
  }

  if (act === "click") {
    const ref = String(params.ref || "").trim();
    const sel = String(params.selector || "").trim();
    const hasCoords = Number.isFinite(Number(params.x)) && Number.isFinite(Number(params.y));
    let x = hasCoords ? Number(params.x) : NaN;
    let y = hasCoords ? Number(params.y) : NaN;
    let meta = {};
    if (!hasCoords) {
      if (!ref && !sel) throw new Error("click 需要 ref、selector 或坐标 x 和 y");
      const locateExpr = `(() => {
        const el = ${ref ? `(window.__galiaisRefs && window.__galiaisRefs[${JSON.stringify(ref)}])` : `document.querySelector(${JSON.stringify(sel)})`};
        if (!el || !el.isConnected) return {ok:false, error:"未找到元素，请重新运行 snapshot 刷新元素编号"};
        el.scrollIntoView({block:"center", inline:"center"});
        const r = el.getBoundingClientRect();
        return {ok:true, tag:el.tagName, text:(el.innerText||"").trim().slice(0,80), x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2), zeroBox: r.width <= 0 || r.height <= 0};
      })()`;
      const loc = await execCdp("Runtime.evaluate", {expression: locateExpr, returnByValue: true});
      const v = loc.result?.value;
      if (!v?.ok) throw new Error(v?.error || "点击失败");
      meta = {tag: v.tag, text: v.text};
      if (v.zeroBox) {
        await execCdp("Runtime.evaluate", {
          expression: `(() => { const el = ${ref ? `(window.__galiaisRefs && window.__galiaisRefs[${JSON.stringify(ref)}])` : `document.querySelector(${JSON.stringify(sel)})`}; el?.click(); })()`,
          returnByValue: true,
        });
        return {ok: true, targetId: target.id, method: "dom_click", ...meta};
      }
      x = v.x;
      y = v.y;
    }
    const button = String(params.button || "left");
    const clickCount = Math.max(1, Math.min(3, Number(params.clickCount) || 1));
    await execCdp("Input.dispatchMouseEvent", {type: "mouseMoved", x, y});
    await execCdp("Input.dispatchMouseEvent", {type: "mousePressed", x, y, button, clickCount});
    await execCdp("Input.dispatchMouseEvent", {type: "mouseReleased", x, y, button, clickCount});
    return {ok: true, targetId: target.id, method: "cdp_mouse", x, y, ...meta};
  }

  if (act === "type") {
    const ref = String(params.ref || "").trim();
    const sel = String(params.selector || "").trim();
    const txt = String(params.text ?? "");
    if (!ref && !sel) throw new Error("type 需提供 ref 或 CSS selector");
    const clear = params.clear !== false;
    const focusExpr = `(() => {
      const el = ${ref ? `(window.__galiaisRefs && window.__galiaisRefs[${JSON.stringify(ref)}])` : `document.querySelector(${JSON.stringify(sel)})`};
      if (!el || !el.isConnected) return {ok:false, error:"未匹配到输入框"};
      el.scrollIntoView({block:"center"});
      el.focus();
      if (${clear}) {
        if (el.isContentEditable) {
          el.textContent = "";
        } else {
          const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), "value")?.set;
          if (setter) setter.call(el, ""); else el.value = "";
          el.dispatchEvent(new Event("input", {bubbles:true}));
        }
      }
      return {ok:true, tag:el.tagName};
    })()`;
    const focused = await execCdp("Runtime.evaluate", {expression: focusExpr, returnByValue: true});
    if (!focused.result?.value?.ok) throw new Error(focused.result?.value?.error || "聚焦输入框失败");
    if (txt.length > 0) {
      await execCdp("Input.insertText", {text: txt});
    }
    if (params.submit === true) {
      await execCdp("Input.dispatchKeyEvent", {type: "keyDown", key: "Enter", code: "Enter", windowsVirtualKeyCode: 13});
      await execCdp("Input.dispatchKeyEvent", {type: "keyUp", key: "Enter", code: "Enter", windowsVirtualKeyCode: 13});
    }
    return {ok: true, targetId: target.id, tag: focused.result.value.tag, chars: txt.length, submitted: params.submit === true};
  }

  if (act === "press") {
    const key = String(params.key || "").trim();
    if (!key) throw new Error("press 需要 key 参数，例如 Enter、Escape、Tab 或 ArrowDown");
    const keyCodes = {Enter: 13, Escape: 27, Tab: 9, Backspace: 8, Space: 32, ArrowUp: 38, ArrowDown: 40, ArrowLeft: 37, ArrowRight: 39};
    const vk = keyCodes[key] || (key.length === 1 ? key.toUpperCase().charCodeAt(0) : 0);
    await execCdp("Input.dispatchKeyEvent", {type: "keyDown", key, code: key, ...(vk ? {windowsVirtualKeyCode: vk} : {})});
    await execCdp("Input.dispatchKeyEvent", {type: "keyUp", key, code: key, ...(vk ? {windowsVirtualKeyCode: vk} : {})});
    return {ok: true, targetId: target.id, key};
  }

  if (act === "scroll") {
    const dir = String(params.direction || "").toLowerCase();
    const dx = Number(params.deltaX) || 0;
    const dy = Number(params.deltaY) || (dir === "up" ? -500 : dir === "down" ? 500 : 0);
    const expr = dir === "top"
      ? `(() => { window.scrollTo({top: 0, behavior: "instant"}); return {x: window.scrollX, y: window.scrollY}; })()`
      : dir === "bottom"
        ? `(() => { window.scrollTo({top: document.body.scrollHeight, behavior: "instant"}); return {x: window.scrollX, y: window.scrollY}; })()`
        : `(() => { window.scrollBy(${dx}, ${dy}); return {x: window.scrollX, y: window.scrollY}; })()`;
    const res = await execCdp("Runtime.evaluate", {expression: expr, returnByValue: true});
    return {ok: true, targetId: target.id, ...(res.result?.value || {})};
  }

  if (act === "webmcp_list") {
    const expr = `(() => {
      const tools = [], seen = new Set();
      const push = (t, source) => {
        if (!t || typeof t !== "object" || !t.name || seen.has(t.name)) return;
        seen.add(t.name);
        tools.push({name: String(t.name), description: String(t.description || ""), inputSchema: t.inputSchema || t.parameters || {type: "object", properties: {}}, source});
      };
      try { const mc = navigator.modelContext; if (mc?.listTools) mc.listTools().forEach(t => push(t, "navigator.modelContext")); else if (Array.isArray(mc?.tools)) mc.tools.forEach(t => push(t, "navigator.modelContext")); } catch {}
      try { const w = window.__webmcp || window.webmcp; if (Array.isArray(w?.tools)) w.tools.forEach(t => push(t, "window.__webmcp")); } catch {}
      try { document.querySelectorAll('script[type="application/webmcp+json"]').forEach(el => { const p = JSON.parse(el.textContent || "null"); (Array.isArray(p) ? p : (Array.isArray(p?.tools) ? p.tools : [p])).forEach(t => push(t, "script/webmcp+json")); }); } catch {}
      try { document.querySelectorAll("[data-webmcp-tool]").forEach(el => push({name: el.getAttribute("data-webmcp-tool"), description: el.getAttribute("data-webmcp-description") || el.textContent?.trim()?.slice(0, 120) || ""}, "dom-attribute")); } catch {}
      return {ok: true, url: location.href, title: document.title, tools};
    })()`;
    const res = await execCdp("Runtime.evaluate", {expression: expr, returnByValue: true, awaitPromise: true});
    return {targetId: target.id, ...(res.result?.value || {ok: true, tools: []})};
  }

  if (act === "webmcp_call") {
    const toolName = String(params.tool || params.name || "").trim();
    if (!toolName) throw new Error("webmcp_call 需提供 tool 名称");
    const toolArgs = params.arguments && typeof params.arguments === "object" ? params.arguments : {};
    const expr = `(async () => {
      const name = ${JSON.stringify(toolName)}, args = ${JSON.stringify(toolArgs)};
      try {
        const mc = navigator.modelContext;
        if (mc?.callTool) return {ok: true, source: "navigator.modelContext", result: await mc.callTool(name, args)};
        const f = Array.isArray(mc?.tools) && mc.tools.find(t => t && t.name === name && typeof t.execute === "function");
        if (f) return {ok: true, source: "navigator.modelContext", result: await f.execute(args)};
      } catch (e) { return {ok: false, error: String(e?.message || e)}; }
      try {
        const w = window.__webmcp || window.webmcp;
        if (w?.callTool) return {ok: true, source: "window.__webmcp", result: await w.callTool(name, args)};
        const f = Array.isArray(w?.tools) && w.tools.find(t => t && t.name === name && typeof t.execute === "function");
        if (f) return {ok: true, source: "window.__webmcp", result: await f.execute(args)};
      } catch (e) { return {ok: false, error: String(e?.message || e)}; }
      const el = document.querySelector('[data-webmcp-tool="' + CSS.escape(name) + '"]');
      if (el) { el.click(); return {ok: true, source: "dom-attribute", clicked: true}; }
      return {ok: false, error: "页面未注册 WebMCP 工具: " + name};
    })()`;
    const res = await execCdp("Runtime.evaluate", {expression: expr, returnByValue: true, awaitPromise: true});
    return {targetId: target.id, ...(res.result?.value || {ok: true})};
  }

  if (act === "screenshot") {
    const res = await execCdp("Page.captureScreenshot", {format: "jpeg", quality: 75});
    return {
      ok: true,
      targetId: target.id,
      title: target.title,
      url: target.url,
      mimeType: "image/jpeg",
      imageBase64: res.data || "",
    };
  }

  throw new Error(`未知 CDP 浏览器动作：${act}`);
}
