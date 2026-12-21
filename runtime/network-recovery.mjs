import fs from "node:fs/promises";
import fsSync from "node:fs";
import net from "node:net";
import tls from "node:tls";

const DEFAULT_AGY_PROBE_HOST = "daily-cloudcode-pa.googleapis.com";
const DEFAULT_AGY_PROBE_PORT = 443;
const DEFAULT_PROBE_TIMEOUT_MS = 5000;
const RETRYABLE_PROBE_HTTP_STATUS = new Set([502, 503, 504, 520, 521, 522, 523, 524]);

export function parseProxyTarget(env) {
  const raw = env?.https_proxy || env?.HTTPS_PROXY || env?.http_proxy || env?.HTTP_PROXY || env?.all_proxy || env?.ALL_PROXY || "";
  const trimmed = String(raw || "").trim();
  if (!trimmed) return null;
  try {
    const normalized = /^[a-z][a-z0-9+.-]*:\/\//i.test(trimmed) ? trimmed : `http://${trimmed}`;
    const u = new URL(normalized);
    if (!u.hostname) return null;
    const protocol = u.protocol.toLowerCase();
    const port = Number(u.port) || (protocol === "https:" ? 443 : protocol.startsWith("socks") ? 1080 : 80);
    const host = u.hostname.replace(/^\[|\]$/g, "");
    const isLoopback = host === "127.0.0.1" || host === "localhost" || host === "::1";
    const username = u.username ? decodeURIComponent(u.username) : "";
    const password = u.password ? decodeURIComponent(u.password) : "";
    const auth = (username || password)
      ? Buffer.from(`${username}:${password}`).toString("base64")
      : "";
    return {protocol, host, port, isLoopback, auth, username, password};
  } catch {
    return null;
  }
}

export function isBypassedByNoProxy(targetHost, env) {
  const raw = String(env?.no_proxy || env?.NO_PROXY || "").trim();
  if (!raw || !targetHost) return false;
  const host = String(targetHost).trim().toLowerCase().replace(/^\[|\]$/g, "");
  for (const part of raw.split(",")) {
    const entry = part.trim().toLowerCase();
    if (!entry) continue;
    if (entry === "*") return true;
    const withoutPort = entry.replace(/:\d+$/, "");
    const norm = withoutPort.startsWith(".") ? withoutPort.slice(1) : withoutPort;
    if (!norm) continue;
    if (host === norm || host.endsWith(`.${norm}`)) return true;
  }
  return false;
}

function resolveTlsOptions(env, targetHost, extra = {}) {
  const rejectUnauthorized = typeof extra.rejectUnauthorized === "boolean"
    ? extra.rejectUnauthorized
    : (env?.NODE_TLS_REJECT_UNAUTHORIZED !== "0" && process.env.NODE_TLS_REJECT_UNAUTHORIZED !== "0");
  const servername = targetHost && !net.isIP(targetHost) ? targetHost : undefined;
  const opts = {rejectUnauthorized, ...(servername ? {servername} : {})};
  const customCaPath = String(env?.SSL_CERT_FILE || "").trim();
  if (customCaPath && rejectUnauthorized) {
    try {
      const pem = fsSync.readFileSync(customCaPath, "utf8");
      if (pem.includes("BEGIN CERTIFICATE")) {
        opts.ca = Array.isArray(tls.rootCertificates) ? [...tls.rootCertificates, pem] : pem;
      }
    } catch {}
  }
  return opts;
}

export function probeTcpConnect(host, port, timeoutMs = DEFAULT_PROBE_TIMEOUT_MS) {
  return new Promise(resolve => {
    let settled = false;
    const finish = res => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      try { sock.destroy(); } catch {}
      resolve(res);
    };
    const sock = net.createConnection({host, port});
    const timer = setTimeout(() => finish({ok: false, code: "ETIMEDOUT", stage: "tcp", message: `connect timeout ${host}:${port}`}), timeoutMs);
    timer.unref?.();
    sock.once("connect", () => finish({ok: true, stage: "tcp"}));
    sock.once("error", err => finish({ok: false, code: err?.code || "ERR", stage: "tcp", message: err?.message || String(err)}));
  });
}

export function probeTlsHttpOverSocket(socket, targetHost, timeoutMs = DEFAULT_PROBE_TIMEOUT_MS, opts = {}) {
  return new Promise(resolve => {
    let settled = false;
    let tlsConnected = false;
    let buf = "";
    const reqPath = opts.path || "/";
    let tlsSock = null;
    const finish = res => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      try { tlsSock?.destroy(); } catch {}
      try { socket?.destroy(); } catch {}
      resolve(res);
    };
    const timer = setTimeout(() => finish({
      ok: false,
      code: "ETIMEDOUT",
      stage: tlsConnected ? "http" : "tls",
      message: tlsConnected ? `HTTP probe timeout (${targetHost})` : `TLS handshake timeout (${targetHost})`,
    }), Math.max(200, timeoutMs));
    timer.unref?.();
    try {
      const sni = opts.servername || (targetHost && !net.isIP(targetHost) ? targetHost : undefined);
      tlsSock = tls.connect({
        socket,
        ...(sni ? {servername: sni} : {}),
        rejectUnauthorized: opts.rejectUnauthorized !== false,
        ...(opts.ca ? {ca: opts.ca} : {}),
      });
    } catch (err) {
      finish({ok: false, code: err?.code || "ETLS", stage: "tls", message: err?.message || String(err)});
      return;
    }
    tlsSock.once("secureConnect", () => {
      tlsConnected = true;
      try {
        tlsSock.write(`HEAD ${reqPath} HTTP/1.1\r\nHost: ${targetHost}\r\nUser-Agent: galiais-net-probe/1.0\r\nConnection: close\r\n\r\n`);
      } catch (err) {
        finish({ok: false, code: err?.code || "EWRITE", stage: "http", message: err?.message || String(err)});
      }
    });
    tlsSock.on("data", chunk => {
      buf += chunk.toString("utf8");
      const nl = buf.indexOf("\r\n");
      if (nl < 0 && buf.length < 512) return;
      const firstLine = (nl >= 0 ? buf.slice(0, nl) : buf).trim();
      const m = /^HTTP\/\d\.\d\s+(\d{3})\b/i.exec(firstLine);
      if (!m) {
        finish({ok: false, code: "EBADHTTP", stage: "http", message: firstLine || "invalid HTTP response"});
        return;
      }
      const status = Number(m[1]);
      if (RETRYABLE_PROBE_HTTP_STATUS.has(status)) {
        finish({ok: false, code: `HTTP_${status}`, stage: "http", status, message: firstLine});
        return;
      }
      finish({ok: true, stage: "http", status, protocol: tlsSock.getProtocol?.() || "tls"});
    });
    tlsSock.once("error", err => finish({
      ok: false,
      code: err?.code || "ETLS",
      stage: tlsConnected ? "http" : "tls",
      message: err?.message || String(err),
    }));
    tlsSock.once("end", () => finish({
      ok: false,
      code: "EOF",
      stage: tlsConnected ? "http" : "tls",
      message: tlsConnected ? "EOF before HTTP response" : "TLS handshake EOF",
    }));
    tlsSock.once("close", () => finish({
      ok: false,
      code: "EOF",
      stage: tlsConnected ? "http" : "tls",
      message: tlsConnected ? "connection closed before HTTP response" : "TLS connection closed (EOF)",
    }));
  });
}

function probeDirectTlsHttp(targetHost, targetPort, timeoutMs, tlsOpts) {
  const startedAt = Date.now();
  return new Promise(resolve => {
    let settled = false;
    const finish = res => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      resolve(res);
    };
    const sock = net.createConnection({host: targetHost, port: targetPort});
    const timer = setTimeout(() => {
      try { sock.destroy(); } catch {}
      finish({ok: false, code: "ETIMEDOUT", stage: "tcp", message: `connect timeout ${targetHost}:${targetPort}`});
    }, Math.max(200, timeoutMs));
    timer.unref?.();
    sock.once("error", err => {
      try { sock.destroy(); } catch {}
      finish({ok: false, code: err?.code || "ERR", stage: "tcp", message: err?.message || String(err)});
    });
    sock.once("connect", () => {
      clearTimeout(timer);
      sock.removeAllListeners("error");
      const remaining = Math.max(250, timeoutMs - (Date.now() - startedAt));
      probeTlsHttpOverSocket(sock, targetHost, remaining, tlsOpts).then(finish);
    });
  });
}

function probeHttpProxyTls(proxy, targetHost, targetPort, timeoutMs, tlsOpts) {
  const startedAt = Date.now();
  return new Promise(resolve => {
    let settled = false;
    let rawBuf = Buffer.alloc(0);
    const finish = (res, sockToDestroy = null) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      if (sockToDestroy) { try { sockToDestroy.destroy(); } catch {} }
      resolve(res);
    };
    const proxySni = proxy.host && !net.isIP(proxy.host) ? proxy.host : undefined;
    const sock = proxy.protocol === "https:"
      ? tls.connect({host: proxy.host, port: proxy.port, ...(proxySni ? {servername: proxySni} : {}), rejectUnauthorized: tlsOpts.rejectUnauthorized !== false, ...(tlsOpts.ca ? {ca: tlsOpts.ca} : {})})
      : net.createConnection({host: proxy.host, port: proxy.port});
    const timer = setTimeout(() => finish({ok: false, code: "ETIMEDOUT", stage: "proxy", message: "proxy connect timeout"}, sock), Math.max(200, timeoutMs));
    timer.unref?.();
    const onError = err => finish({ok: false, code: err?.code || "EPROXY", stage: "proxy", message: err?.message || String(err)}, sock);
    const onClose = () => finish({ok: false, code: "EOF", stage: "proxy", message: "proxy closed before CONNECT"}, sock);
    const onData = chunk => {
      rawBuf = Buffer.concat([rawBuf, Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk)]);
      const headerEnd = rawBuf.indexOf("\r\n\r\n");
      if (headerEnd < 0) {
        if (rawBuf.length > 8192) finish({ok: false, code: "EPROXY", stage: "proxy", message: "proxy CONNECT header overflow"}, sock);
        return;
      }
      const headerText = rawBuf.subarray(0, headerEnd).toString("utf8");
      const firstLine = headerText.split("\r\n")[0].trim();
      if (!/^HTTP\/\d\.\d\s+200\b/i.test(firstLine)) {
        finish({ok: false, code: "EPROXY", stage: "proxy", message: firstLine || "proxy CONNECT rejected"}, sock);
        return;
      }
      const trailing = rawBuf.subarray(headerEnd + 4);
      sock.removeListener("data", onData);
      sock.removeListener("error", onError);
      sock.removeListener("close", onClose);
      clearTimeout(timer);
      if (trailing.length > 0) sock.unshift(trailing);
      const remaining = Math.max(250, timeoutMs - (Date.now() - startedAt));
      probeTlsHttpOverSocket(sock, targetHost, remaining, tlsOpts).then(res => finish(res));
    };
    const connectEv = proxy.protocol === "https:" ? "secureConnect" : "connect";
    sock.once(connectEv, () => {
      const authLine = proxy.auth ? `Proxy-Authorization: Basic ${proxy.auth}\r\n` : "";
      sock.write(`CONNECT ${targetHost}:${targetPort} HTTP/1.1\r\nHost: ${targetHost}:${targetPort}\r\n${authLine}Proxy-Connection: close\r\n\r\n`);
    });
    sock.on("data", onData);
    sock.once("error", onError);
    sock.once("close", onClose);
  });
}

function probeSocks5ProxyTls(proxy, targetHost, targetPort, timeoutMs, tlsOpts) {
  const startedAt = Date.now();
  return new Promise(resolve => {
    let settled = false;
    let state = "greeting";
    let buf = Buffer.alloc(0);
    const finish = (res, sockToDestroy = null) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      if (sockToDestroy) { try { sockToDestroy.destroy(); } catch {} }
      resolve(res);
    };
    const sock = net.createConnection({host: proxy.host, port: proxy.port});
    const timer = setTimeout(() => finish({ok: false, code: "ETIMEDOUT", stage: "proxy", message: "SOCKS5 proxy timeout"}, sock), Math.max(200, timeoutMs));
    timer.unref?.();
    const onError = err => finish({ok: false, code: err?.code || "ESOCKS5", stage: "proxy", message: err?.message || String(err)}, sock);
    const onClose = () => finish({ok: false, code: "EOF", stage: "proxy", message: "SOCKS5 proxy closed"}, sock);
    const sendConnect = () => {
      const hostBuf = Buffer.from(targetHost, "utf8");
      if (hostBuf.length > 255) {
        finish({ok: false, code: "ESOCKS5", stage: "proxy", message: "target hostname too long"}, sock);
        return;
      }
      const req = Buffer.alloc(7 + hostBuf.length);
      req[0] = 0x05; req[1] = 0x01; req[2] = 0x00; req[3] = 0x03; req[4] = hostBuf.length;
      hostBuf.copy(req, 5);
      req.writeUInt16BE(targetPort, 5 + hostBuf.length);
      state = "connect";
      sock.write(req);
    };
    const onData = chunk => {
      buf = Buffer.concat([buf, Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk)]);
      while (!settled) {
        if (state === "greeting") {
          if (buf.length < 2) return;
          const ver = buf[0];
          const method = buf[1];
          buf = buf.subarray(2);
          if (ver !== 0x05) return finish({ok: false, code: "ESOCKS5", stage: "proxy", message: "invalid SOCKS5 greeting"}, sock);
          if (method === 0x00) {
            sendConnect();
          } else if (method === 0x02 && (proxy.username || proxy.password)) {
            const uBuf = Buffer.from(proxy.username || "", "utf8");
            const pBuf = Buffer.from(proxy.password || "", "utf8");
            if (uBuf.length > 255 || pBuf.length > 255) return finish({ok: false, code: "ESOCKS5_AUTH", stage: "proxy", message: "SOCKS5 credentials too long"}, sock);
            const authReq = Buffer.alloc(3 + uBuf.length + pBuf.length);
            authReq[0] = 0x01; authReq[1] = uBuf.length; uBuf.copy(authReq, 2);
            authReq[2 + uBuf.length] = pBuf.length; pBuf.copy(authReq, 3 + uBuf.length);
            state = "auth";
            sock.write(authReq);
          } else {
            return finish({ok: false, code: "ESOCKS5_AUTH", stage: "proxy", message: `SOCKS5 auth method rejected (${method})`}, sock);
          }
        } else if (state === "auth") {
          if (buf.length < 2) return;
          const status = buf[1];
          buf = buf.subarray(2);
          if (status !== 0x00) return finish({ok: false, code: "ESOCKS5_AUTH", stage: "proxy", message: "SOCKS5 auth failed"}, sock);
          sendConnect();
        } else if (state === "connect") {
          if (buf.length < 4) return;
          if (buf[0] !== 0x05) return finish({ok: false, code: "ESOCKS5", stage: "proxy", message: "invalid SOCKS5 reply"}, sock);
          const rep = buf[1];
          const atyp = buf[3];
          let needLen = 10;
          if (atyp === 0x01) needLen = 10;
          else if (atyp === 0x04) needLen = 22;
          else if (atyp === 0x03) {
            if (buf.length < 5) return;
            needLen = 7 + buf[4];
          } else {
            return finish({ok: false, code: "ESOCKS5", stage: "proxy", message: `unsupported SOCKS5 ATYP ${atyp}`}, sock);
          }
          if (buf.length < needLen) return;
          if (rep !== 0x00) return finish({ok: false, code: `ESOCKS5_REP_${rep}`, stage: "proxy", message: `SOCKS5 connect failed (code ${rep})`}, sock);
          const trailing = buf.subarray(needLen);
          sock.removeListener("data", onData);
          sock.removeListener("error", onError);
          sock.removeListener("close", onClose);
          clearTimeout(timer);
          if (trailing.length > 0) sock.unshift(trailing);
          const remaining = Math.max(250, timeoutMs - (Date.now() - startedAt));
          probeTlsHttpOverSocket(sock, targetHost, remaining, tlsOpts).then(res => finish(res));
          return;
        }
      }
    };
    sock.once("connect", () => {
      const hasAuth = Boolean(proxy.username || proxy.password);
      sock.write(hasAuth ? Buffer.from([0x05, 0x02, 0x00, 0x02]) : Buffer.from([0x05, 0x01, 0x00]));
    });
    sock.on("data", onData);
    sock.once("error", onError);
    sock.once("close", onClose);
  });
}

function probeSocks4aProxyTls(proxy, targetHost, targetPort, timeoutMs, tlsOpts) {
  const startedAt = Date.now();
  return new Promise(resolve => {
    let settled = false;
    let buf = Buffer.alloc(0);
    const finish = (res, sockToDestroy = null) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      if (sockToDestroy) { try { sockToDestroy.destroy(); } catch {} }
      resolve(res);
    };
    const sock = net.createConnection({host: proxy.host, port: proxy.port});
    const timer = setTimeout(() => finish({ok: false, code: "ETIMEDOUT", stage: "proxy", message: "SOCKS4a proxy timeout"}, sock), Math.max(200, timeoutMs));
    timer.unref?.();
    const onError = err => finish({ok: false, code: err?.code || "ESOCKS4", stage: "proxy", message: err?.message || String(err)}, sock);
    const onClose = () => finish({ok: false, code: "EOF", stage: "proxy", message: "SOCKS4a proxy closed"}, sock);
    const onData = chunk => {
      buf = Buffer.concat([buf, Buffer.isBuffer(chunk) ? chunk : Buffer.from(chunk)]);
      if (buf.length < 8) return;
      const cd = buf[1];
      if (cd !== 0x5a) return finish({ok: false, code: `ESOCKS4_${cd}`, stage: "proxy", message: `SOCKS4a rejected (${cd})`}, sock);
      const trailing = buf.subarray(8);
      sock.removeListener("data", onData);
      sock.removeListener("error", onError);
      sock.removeListener("close", onClose);
      clearTimeout(timer);
      if (trailing.length > 0) sock.unshift(trailing);
      const remaining = Math.max(250, timeoutMs - (Date.now() - startedAt));
      probeTlsHttpOverSocket(sock, targetHost, remaining, tlsOpts).then(res => finish(res));
    };
    sock.once("connect", () => {
      const userBuf = Buffer.from(proxy.username || "", "utf8");
      const hostBuf = Buffer.from(targetHost, "utf8");
      const req = Buffer.alloc(8 + userBuf.length + 1 + hostBuf.length + 1);
      req[0] = 0x04; req[1] = 0x01;
      req.writeUInt16BE(targetPort, 2);
      req[4] = 0x00; req[5] = 0x00; req[6] = 0x00; req[7] = 0x01;
      userBuf.copy(req, 8);
      hostBuf.copy(req, 9 + userBuf.length);
      sock.write(req);
    });
    sock.on("data", onData);
    sock.once("error", onError);
    sock.once("close", onClose);
  });
}

export async function probeOutboundNetwork(env, timeoutMs = DEFAULT_PROBE_TIMEOUT_MS, options = {}) {
  const override = String(options.probeTarget ?? process.env.GALIAIS_NET_PROBE_TARGET ?? "").trim();
  if (override.toLowerCase() === "skip") return {ok: true, stage: "skip"};
  if (override) {
    if (/^(?:tls|https):\/\//i.test(override)) {
      const u = new URL(override.replace(/^tls:\/\//i, "https://"));
      const host = u.hostname.replace(/^\[|\]$/g, "");
      const port = Number(u.port) || 443;
      const tlsOpts = resolveTlsOptions(env, host, {
        ...(options.tlsOptions || {}),
        path: `${u.pathname || "/"}${u.search || ""}`,
        ...(process.env.GALIAIS_NET_PROBE_INSECURE === "1" ? {rejectUnauthorized: false} : {}),
      });
      const proxy = isBypassedByNoProxy(host, env) ? null : parseProxyTarget(env);
      if (proxy) {
        if (proxy.protocol === "http:" || proxy.protocol === "https:") return await probeHttpProxyTls(proxy, host, port, timeoutMs, tlsOpts);
        if (proxy.protocol === "socks5:" || proxy.protocol === "socks5h:" || proxy.protocol === "socks:") return await probeSocks5ProxyTls(proxy, host, port, timeoutMs, tlsOpts);
        if (proxy.protocol === "socks4:" || proxy.protocol === "socks4a:") return await probeSocks4aProxyTls(proxy, host, port, timeoutMs, tlsOpts);
      }
      return await probeDirectTlsHttp(host, port, timeoutMs, tlsOpts);
    }
    const idx = override.lastIndexOf(":");
    const host = idx > 0 ? override.slice(0, idx).replace(/^\[|\]$/g, "") : override;
    const port = idx > 0 ? (Number(override.slice(idx + 1)) || 443) : 443;
    return await probeTcpConnect(host, port, timeoutMs);
  }
  const targetHost = options.targetHost || DEFAULT_AGY_PROBE_HOST;
  const targetPort = Number(options.targetPort) || DEFAULT_AGY_PROBE_PORT;
  const tlsOpts = resolveTlsOptions(env, targetHost, options.tlsOptions || {});
  const proxy = isBypassedByNoProxy(targetHost, env) ? null : parseProxyTarget(env);
  if (proxy) {
    if (proxy.protocol === "http:" || proxy.protocol === "https:") {
      return await probeHttpProxyTls(proxy, targetHost, targetPort, timeoutMs, tlsOpts);
    }
    if (proxy.protocol === "socks5:" || proxy.protocol === "socks5h:" || proxy.protocol === "socks:") {
      return await probeSocks5ProxyTls(proxy, targetHost, targetPort, timeoutMs, tlsOpts);
    }
    if (proxy.protocol === "socks4:" || proxy.protocol === "socks4a:") {
      return await probeSocks4aProxyTls(proxy, targetHost, targetPort, timeoutMs, tlsOpts);
    }
  }
  return await probeDirectTlsHttp(targetHost, targetPort, timeoutMs, tlsOpts);
}

function shortenDiagDetail(raw, maxLen = 110) {
  let s = String(raw || "").replace(/\s+/g, " ").trim();
  if (!s) return "";
  s = s.replace(/https?:\/\/daily-cloudcode-pa\.googleapis\.com\/v1internal:/gi, "");
  s = s.replace(/https?:\/\/www\.googleapis\.com\/oauth2\/v\d+\//gi, "oauth2/");
  s = s.replace(/^(?:failed to get load code assist response:\s*)+/i, "");
  s = s.replace(/^(?:Post|Get)\s+"([^"]+)"\s*:\s*/i, "$1: ");
  if (s.length > maxLen) s = `${s.slice(0, maxLen - 1)}…`;
  return s;
}

export async function diagnoseAgyModelCatalogFailure(logFile) {
  const fallback = {
    kind: "unknown",
    retryable: true,
    needsNetworkWait: true,
    reasonLabel: "网络或代理异常导致模型配置未加载",
    detail: "",
  };
  if (!logFile) return fallback;
  let text = "";
  try {
    const fh = await fs.open(logFile, "r");
    try {
      const stat = await fh.stat();
      const maxRead = 32768;
      const start = Math.max(0, stat.size - maxRead);
      const len = Math.max(0, stat.size - start);
      if (len === 0) return fallback;
      const buf = Buffer.alloc(len);
      await fh.read(buf, 0, len, start);
      text = buf.toString("utf8");
    } finally {
      await fh.close();
    }
  } catch {
    return fallback;
  }
  const lines = text.split(/\r?\n/).filter(Boolean);
  const hasOAuthSuccess = lines.some(l => /OAuth:\s*authenticated successfully|ChainedAuth:\s*authenticated via/i.test(l));
  let matchedRaw = "";
  for (let i = lines.length - 1; i >= 0; i--) {
    const line = lines[i];
    if (!/(?:loadCodeAssistResponse|loadCodeAssist|FetchAvailableModels|Cache\(availableModels\)|failed to get model (?:config|infos))/i.test(line)) {
      continue;
    }
    const m = /(?:Singleflight refresh failed:|Failed to poll FetchAvailableModels:|failed to get model (?:config|infos):|failed to get load code assist response:|errorreport\.go:\d+\])\s*(.+)$/i.exec(line);
    if (m && m[1]) {
      matchedRaw = m[1].trim();
      break;
    }
  }
  if (!matchedRaw && !hasOAuthSuccess) {
    for (let i = lines.length - 1; i >= 0; i--) {
      const line = lines[i];
      if (/You are not logged into Antigravity|invalid_grant|UNAUTHENTICATED|token.*(?:expired|revoked)/i.test(line) &&
          !/Cache\(peopleInfo\)|rpcs_plugin_auth/i.test(line)) {
        matchedRaw = line.replace(/^[IWEF]\d+\s+\S+\s+\d+\s+\S+\]\s*/, "").trim();
        break;
      }
    }
  }
  if (!matchedRaw) return fallback;
  const detail = shortenDiagDetail(matchedRaw);
  if (/You are not logged into Antigravity|invalid_grant|UNAUTHENTICATED|\b401\b|token\s+has\s+been\s+expired|unauthorized/i.test(matchedRaw)) {
    return {
      kind: "auth",
      retryable: false,
      needsNetworkWait: false,
      reasonLabel: "Antigravity 登录态已失效，模型配置未加载",
      detail,
    };
  }
  if (/user\s+location\s+is\s+not\s+supported|location\s+is\s+not\s+(?:supported|eligible)|not\s+eligible\s+for\s+this\s+service|PERMISSION_DENIED\s*\(\s*code\s*403\s*\)|FAILED_PRECONDITION\s*\(\s*code\s*400\s*\)|\b403\b/i.test(matchedRaw)) {
    return {
      kind: "region_or_permission",
      retryable: false,
      needsNetworkWait: false,
      reasonLabel: "当前账号或网络地区不支持 Antigravity，模型配置未加载",
      detail,
    };
  }
  if (/operation\s+not\s+permitted|\bEPERM\b|software\s+caused\s+connection\s+abort|\bECONNABORTED\b/i.test(matchedRaw)) {
    return {
      kind: "socket_blocked",
      retryable: true,
      needsNetworkWait: true,
      reasonLabel: "后台网络受限导致模型配置未加载",
      detail,
    };
  }
  if (/proxyconnect|connection\s+refused|\bECONNREFUSED\b|no\s+such\s+host|\bENOTFOUND\b|\bEAI_AGAIN\b|network\s+is\s+unreachable|no\s+route\s+to\s+host|\bENETUNREACH\b|\bEHOSTUNREACH\b/i.test(matchedRaw)) {
    return {
      kind: "network_unreachable",
      retryable: true,
      needsNetworkWait: true,
      reasonLabel: "网络或代理不可达导致模型配置未加载",
      detail,
    };
  }
  if (/\bEOF\b|unexpected\s+eof|connection\s+reset|broken\s+pipe|\btls:|x509:|i\/o\s+timeout|deadline\s+exceeded|handshake\s+timeout|\bETIMEDOUT\b/i.test(matchedRaw)) {
    return {
      kind: "network_eof",
      retryable: true,
      needsNetworkWait: true,
      reasonLabel: "网络或代理连接中断导致模型配置未加载",
      detail,
    };
  }
  if (/\b(?:429|500|502|503|504|529)\b|UNAVAILABLE|RESOURCE_EXHAUSTED|overloaded/i.test(matchedRaw)) {
    return {
      kind: "upstream_unavailable",
      retryable: true,
      needsNetworkWait: false,
      reasonLabel: "上游服务暂时不可用导致模型配置未加载",
      detail,
    };
  }
  return {...fallback, detail};
}

export function createNetworkWaiterRegistry() {
  const entries = new Set();
  return {
    add(entry) { entries.add(entry); },
    delete(entry) { entries.delete(entry); },
    get size() { return entries.size; },
    wakeAll(source = "poke") {
      let count = 0;
      for (const entry of [...entries]) {
        try {
          if (typeof entry === "function") entry(source);
          else entry?.wake?.(source);
          count++;
        } catch {}
      }
      return count;
    },
  };
}

export function formatWaitDurationZh(ms) {
  const totalSec = Math.max(1, Math.round((Number(ms) || 0) / 1000));
  if (totalSec < 60) return `${totalSec} 秒`;
  const min = Math.floor(totalSec / 60);
  const remSec = totalSec % 60;
  return remSec > 0 ? `${min} 分 ${remSec} 秒` : `${min} 分钟`;
}

function shortProbeErrorLabel(probe) {
  const code = String(probe?.code || "").trim();
  const msg = String(probe?.message || "").trim();
  if (/EPERM|operation\s+not\s+permitted/i.test(`${code} ${msg}`)) return "后台网络受限";
  if (code === "EOF" || /\bEOF\b|disconnected before secure TLS/i.test(msg)) return "代理或 TLS 连接中断";
  if (/EPROXY|ESOCKS|ECONNREFUSED/i.test(code)) return "代理连接失败";
  if (/ENOTFOUND|EAI_AGAIN/i.test(code)) return "DNS 解析失败";
  if (/ETIMEDOUT|timeout/i.test(`${code} ${msg}`)) return "连接超时";
  if (/HTTP_5\d\d/.test(code)) return `上游返回 ${code.replace("HTTP_", "HTTP ")}`;
  return "网络暂时不可用";
}

function waitSliceCancellable(turn, waiters, delayMs, {acceptWake = null} = {}) {
  if (!delayMs || delayMs <= 0) return Promise.resolve({woke: false, source: null, cancelled: Boolean(turn?.cancelled)});
  if (turn?.cancelled) return Promise.resolve({woke: false, source: null, cancelled: true});
  return new Promise(resolve => {
    let done = false;
    const entry = {
      wake(source) {
        if (done) return;
        if (acceptWake && !acceptWake(source)) return;
        finish({woke: true, source: source || "poke", cancelled: false});
      },
    };
    const onCancel = () => finish({woke: false, source: "cancel", cancelled: true});
    const finish = res => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      waiters?.delete?.(entry);
      if (turn && turn.abortRetry === onCancel) turn.abortRetry = null;
      resolve(res);
    };
    if (waiters && acceptWake !== false) waiters.add(entry);
    if (turn) turn.abortRetry = onCancel;
    const timer = setTimeout(() => finish({woke: false, source: null, cancelled: false}), delayMs);
  });
}

export async function waitForNetworkRecovery(turn, {
  agentId,
  sessionId,
  env,
  initialReason = "",
  attemptLabel = "",
  notify = () => {},
  waiters = null,
  probeFn = null,
  clockMs = Date.now,
  maxWaitMs: maxWaitOverride = 0,
  pollMs: pollMsOverride = 0,
}) {
  const maxWaitMs = maxWaitOverride > 0
    ? maxWaitOverride
    : (Number(process.env.GALIAIS_NET_WAIT_MAX_MS) > 0 ? Number(process.env.GALIAIS_NET_WAIT_MAX_MS) : 10 * 60 * 1000);
  const customPollMs = pollMsOverride > 0
    ? pollMsOverride
    : (Number(process.env.GALIAIS_NET_WAIT_POLL_MS) > 0 ? Number(process.env.GALIAIS_NET_WAIT_POLL_MS) : 0);
  const startedAt = clockMs();
  let lastError = initialReason;
  let lastNoticeAt = 0;
  let pollIdx = 0;
  let failedProbeCount = 0;
  let lastProbeAt = 0;

  while (!turn?.cancelled) {
    const probeTimeout = customPollMs ? Math.min(2500, Math.max(300, customPollMs * 2)) : DEFAULT_PROBE_TIMEOUT_MS;
    lastProbeAt = clockMs();
    const probe = probeFn
      ? await probeFn(env, probeTimeout)
      : await probeOutboundNetwork(env, probeTimeout);
    if (turn?.cancelled) {
      return {recovered: false, cancelled: true, waitedForRecovery: failedProbeCount > 0, waitedMs: clockMs() - startedAt, failedProbeCount, lastError};
    }
    if (probe?.ok) {
      if (failedProbeCount > 0) {
        notify("agent/event", {
          agentId,
          sessionId,
          ...(turn?.turnId ? {turnId: turn.turnId} : {}),
          kind: "acp-update",
          update: {sessionUpdate: "focus_update", focus: "网络已恢复，正在重连 Antigravity…"},
        });
      }
      return {
        recovered: true,
        cancelled: false,
        waitedForRecovery: failedProbeCount > 0,
        waitedMs: Math.max(0, clockMs() - startedAt),
        failedProbeCount,
        probe,
      };
    }
    failedProbeCount++;
    lastError = probe?.message || probe?.code || lastError;
    const elapsed = clockMs() - startedAt;
    if (elapsed >= maxWaitMs) {
      return {recovered: false, cancelled: false, waitedForRecovery: true, waitedMs: elapsed, failedProbeCount, lastError};
    }
    const now = clockMs();
    if (now - lastNoticeAt >= 8000 || pollIdx === 0) {
      lastNoticeAt = now;
      const isPerm = /EPERM|operation\s+not\s+permitted/i.test(`${probe?.code || ""} ${probe?.message || ""} ${initialReason}`);
      const suffix = attemptLabel ? ` · ${attemptLabel}` : "";
      const waitFocus = isPerm
        ? `锁屏或后台网络受限，等待网络恢复后自动重连${suffix}`
        : `${shortProbeErrorLabel(probe)}，等待网络恢复后自动重连${suffix}`;
      notify("agent/event", {
        agentId,
        sessionId,
        ...(turn?.turnId ? {turnId: turn.turnId} : {}),
        kind: "acp-update",
        update: {sessionUpdate: "focus_update", focus: waitFocus},
      });
    }
    const baseDelay = customPollMs || [1500, 2000, 3000, 4000][Math.min(pollIdx, 3)];
    pollIdx++;
    const remain = Math.max(40, Math.min(baseDelay, maxWaitMs - (clockMs() - startedAt)));
    const wakeDebounceMs = customPollMs ? 30 : 250;
    const sliceRes = await waitSliceCancellable(turn, waiters, remain, {
      acceptWake: () => (clockMs() - lastProbeAt) >= wakeDebounceMs,
    });
    if (sliceRes.cancelled || turn?.cancelled) {
      return {recovered: false, cancelled: true, waitedForRecovery: true, waitedMs: Math.max(0, clockMs() - startedAt), failedProbeCount, lastError};
    }
  }
  return {recovered: false, cancelled: true, waitedForRecovery: failedProbeCount > 0, waitedMs: Math.max(0, clockMs() - startedAt), failedProbeCount, lastError};
}

async function sleepBackoffWithCountdown(turn, {
  agentId,
  sessionId,
  delayMs,
  reasonLabel,
  attemptNum,
  maxRetries,
  notify,
  waiters,
  allowPokeAfterMs = Infinity,
  allowConfigureWake = true,
  clockMs = Date.now,
}) {
  const startedAt = clockMs();
  const totalMs = Math.max(0, Number(delayMs) || 0);
  if (totalMs <= 0) return {cancelled: Boolean(turn?.cancelled), wokeSource: null, sleptMs: 0};
  const emitCountdown = remMs => {
    const sec = Math.max(1, Math.ceil(remMs / 1000));
    notify("agent/event", {
      agentId,
      sessionId,
      ...(turn?.turnId ? {turnId: turn.turnId} : {}),
      kind: "acp-update",
      update: {sessionUpdate: "focus_update", focus: `${reasonLabel}，${sec} 秒后重建连接 · 第 ${attemptNum}/${maxRetries} 次`},
    });
  };
  emitCountdown(totalMs);
  let lastCountdownEmit = startedAt;
  while (!turn?.cancelled) {
    const elapsed = clockMs() - startedAt;
    const remain = totalMs - elapsed;
    if (remain <= 0) return {cancelled: false, wokeSource: null, sleptMs: elapsed};
    const sliceMs = remain >= 6000 ? 5000 : remain;
    const res = await waitSliceCancellable(turn, waiters, sliceMs, {
      acceptWake: source => {
        const nowElapsed = clockMs() - startedAt;
        if (source === "configure") return allowConfigureWake && nowElapsed >= Math.min(totalMs, 300);
        if (source === "poke") return nowElapsed >= allowPokeAfterMs;
        return false;
      },
    });
    if (res.cancelled || turn?.cancelled) {
      return {cancelled: true, wokeSource: "cancel", sleptMs: Math.max(0, clockMs() - startedAt)};
    }
    if (res.woke) {
      return {cancelled: false, wokeSource: res.source, sleptMs: Math.max(0, clockMs() - startedAt)};
    }
    const now = clockMs();
    const nextRemain = totalMs - (now - startedAt);
    if (nextRemain >= 4000 && now - lastCountdownEmit >= 4800) {
      lastCountdownEmit = now;
      emitCountdown(nextRemain);
    }
  }
  return {cancelled: true, wokeSource: "cancel", sleptMs: Math.max(0, clockMs() - startedAt)};
}

export async function waitRetryBackoffOrRecovery(turn, {
  agentId,
  sessionId,
  attempt,
  maxRetries,
  delayMs,
  needsNetworkWait,
  reasonLabel,
  env,
  initialReason = "",
  state = {consecutiveImmediateProbeOk: 0},
  notify = () => {},
  waiters = null,
  probeFn = null,
  clockMs = Date.now,
  maxWaitMs = 0,
  pollMs = 0,
}) {
  const scaleRaw = Number(process.env.GALIAIS_RETRY_DELAY_SCALE);
  const scale = Number.isFinite(scaleRaw) && scaleRaw > 0 && scaleRaw < 1 ? scaleRaw : 1;
  const scaledDelayMs = Math.max(scale < 1 ? 50 : 1000, Math.round((Number(delayMs) || 2000) * scale));
  const customPollMs = pollMs > 0 ? pollMs : (Number(process.env.GALIAIS_NET_WAIT_POLL_MS) > 0 ? Number(process.env.GALIAIS_NET_WAIT_POLL_MS) : 0);
  const settleMs = customPollMs > 0 ? 50 : 350;
  const attemptNum = attempt + 1;
  const attemptLabel = `第 ${attemptNum}/${maxRetries} 次`;

  if (!needsNetworkWait) {
    state.consecutiveImmediateProbeOk = 0;
    const sleepRes = await sleepBackoffWithCountdown(turn, {
      agentId,
      sessionId,
      delayMs: scaledDelayMs,
      reasonLabel,
      attemptNum,
      maxRetries,
      notify,
      waiters,
      allowPokeAfterMs: Infinity,
      allowConfigureWake: true,
      clockMs,
    });
    return {ok: !sleepRes.cancelled, cancelled: sleepRes.cancelled, waitedForRecovery: false, sleptMs: sleepRes.sleptMs};
  }

  let earlyWakeCount = 0;
  while (!turn?.cancelled) {
    const waitRes = await waitForNetworkRecovery(turn, {
      agentId,
      sessionId,
      env,
      initialReason,
      attemptLabel,
      notify,
      waiters,
      probeFn,
      clockMs,
      maxWaitMs,
      pollMs,
    });
    if (waitRes.cancelled || turn?.cancelled) {
      return {ok: false, cancelled: true, waitedForRecovery: waitRes.waitedForRecovery, waitedMs: waitRes.waitedMs};
    }
    if (!waitRes.recovered) {
      return {
        ok: false,
        cancelled: false,
        timedOut: true,
        waitedForRecovery: true,
        waitedMs: waitRes.waitedMs,
        lastError: waitRes.lastError,
      };
    }
    if (waitRes.waitedForRecovery) {
      state.consecutiveImmediateProbeOk = 0;
      const antiFlapTargetMs = (attempt > 0 && customPollMs === 0)
        ? Math.min(scaledDelayMs, 8000)
        : settleMs;
      const remainMs = Math.max(settleMs, antiFlapTargetMs - waitRes.waitedMs);
      if (remainMs > settleMs) {
        const flapRes = await sleepBackoffWithCountdown(turn, {
          agentId,
          sessionId,
          delayMs: remainMs,
          reasonLabel,
          attemptNum,
          maxRetries,
          notify,
          waiters,
          allowPokeAfterMs: Infinity,
          allowConfigureWake: true,
          clockMs,
        });
        if (flapRes.cancelled || turn?.cancelled) return {ok: false, cancelled: true, waitedForRecovery: true, waitedMs: waitRes.waitedMs + flapRes.sleptMs};
        return {ok: true, cancelled: false, waitedForRecovery: true, waitedMs: waitRes.waitedMs + flapRes.sleptMs};
      }
      const settleRes = await waitSliceCancellable(turn, null, settleMs, {acceptWake: false});
      if (settleRes.cancelled || turn?.cancelled) return {ok: false, cancelled: true, waitedForRecovery: true, waitedMs: waitRes.waitedMs};
      return {ok: true, cancelled: false, waitedForRecovery: true, waitedMs: waitRes.waitedMs + settleMs};
    }

    // 探针首次即返回可达，但底层刚报模型目录/网络错误（例如上游 POST EOF、代理抖动、远端会话网络异常）：
    // 严禁跳过退避直接 350ms 空转烧完 10 次重试；必须执行完整指数退避并限制高频 poke 提前唤醒。
    state.consecutiveImmediateProbeOk = (state.consecutiveImmediateProbeOk || 0) + 1;
    const canEarlyWake = earlyWakeCount < 3;
    const allowPokeAfterMs = (canEarlyWake && state.consecutiveImmediateProbeOk <= 1)
      ? Math.min(scaledDelayMs, Math.round(2000 * scale))
      : Infinity;
    const sleepRes = await sleepBackoffWithCountdown(turn, {
      agentId,
      sessionId,
      delayMs: scaledDelayMs,
      reasonLabel,
      attemptNum,
      maxRetries,
      notify,
      waiters,
      allowPokeAfterMs,
      allowConfigureWake: canEarlyWake,
      clockMs,
    });
    if (sleepRes.cancelled || turn?.cancelled) {
      return {ok: false, cancelled: true, waitedForRecovery: false, sleptMs: sleepRes.sleptMs};
    }
    if (sleepRes.wokeSource === "configure") {
      state.consecutiveImmediateProbeOk = 0;
    }
    if (sleepRes.wokeSource === "configure" || sleepRes.wokeSource === "poke") {
      earlyWakeCount++;
      // 被显式代理变更或有效网络唤醒提前结束退避：再复核一次真实可达性，若此时断网则继续等待恢复而不浪费重试次数。
      const recheck = probeFn
        ? await probeFn(env, DEFAULT_PROBE_TIMEOUT_MS)
        : await probeOutboundNetwork(env, DEFAULT_PROBE_TIMEOUT_MS);
      if (turn?.cancelled) {
        return {ok: false, cancelled: true, waitedForRecovery: false, sleptMs: sleepRes.sleptMs};
      }
      if (recheck?.ok) {
        return {ok: true, cancelled: false, waitedForRecovery: false, immediateProbeOk: true, sleptMs: sleepRes.sleptMs};
      }
      continue;
    }
    return {ok: true, cancelled: false, waitedForRecovery: false, immediateProbeOk: true, sleptMs: sleepRes.sleptMs};
  }
  return {ok: false, cancelled: true, waitedForRecovery: false};
}
