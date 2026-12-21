import assert from "node:assert/strict";
import fs from "node:fs";
import fsp from "node:fs/promises";
import net from "node:net";
import os from "node:os";
import path from "node:path";
import tls from "node:tls";
import {spawn, spawnSync} from "node:child_process";
import {createInterface} from "node:readline";
import {
  parseProxyTarget,
  isBypassedByNoProxy,
  probeTcpConnect,
  probeOutboundNetwork,
  diagnoseAgyModelCatalogFailure,
  createNetworkWaiterRegistry,
  waitForNetworkRecovery,
  waitRetryBackoffOrRecovery,
} from "../runtime/network-recovery.mjs";
import {
  isRetryableAcpError,
  isSocketPermissionOrNetworkBlocked,
} from "../runtime/acp-driver.mjs";

const rootDir = path.resolve(path.dirname(new URL(import.meta.url).pathname), "..");

function createSelfSignedCert(tmpDir) {
  const keyPath = path.join(tmpDir, "key.pem");
  const certPath = path.join(tmpDir, "cert.pem");
  const r = spawnSync("openssl", [
    "req", "-x509", "-newkey", "rsa:2048", "-nodes",
    "-keyout", keyPath, "-out", certPath,
    "-days", "1", "-subj", "/CN=localhost",
    "-addext", "subjectAltName=DNS:localhost,IP:127.0.0.1",
  ], {encoding: "utf8"});
  assert.equal(r.status, 0, `openssl failed: ${r.stderr}`);
  return {
    keyPath,
    certPath,
    key: fs.readFileSync(keyPath, "utf8"),
    cert: fs.readFileSync(certPath, "utf8"),
  };
}

async function startServer(srv) {
  await new Promise(r => srv.listen(0, "127.0.0.1", r));
  return srv.address().port;
}

async function closeServer(srv) {
  if (!srv) return;
  await new Promise(r => srv.close(() => r()));
}

async function testNetworkProbes(tmpDir) {
  const {key, cert, certPath} = createSelfSignedCert(tmpDir);

  // 1. TUN-VPN fake-TCP-accept-then-EOF server:
  //    Raw TCP connect succeeds, but TLS+HTTP probe MUST fail with EOF!
  const tunEofSrv = net.createServer(sock => {
    sock.once("data", () => sock.end());
  });
  const tunEofPort = await startServer(tunEofSrv);
  try {
    const tcpOnly = await probeTcpConnect("127.0.0.1", tunEofPort, 1500);
    assert.equal(tcpOnly.ok, true, "Raw TCP connect falsely succeeds against TUN-like EOF server");
    const tlsProbe = await probeOutboundNetwork({}, 2000, {
      probeTarget: `tls://127.0.0.1:${tunEofPort}`,
      tlsOptions: {rejectUnauthorized: false},
    });
    assert.equal(tlsProbe.ok, false, `TLS+HTTP probe MUST reject TCP-accept-then-EOF server, got ${JSON.stringify(tlsProbe)}`);
    assert.ok(["EOF", "ECONNRESET", "ETLS"].includes(tlsProbe.code) || /EOF|closed|reset|disconnect/i.test(tlsProbe.message || ""), `Unexpected error: ${JSON.stringify(tlsProbe)}`);
  } finally {
    await closeServer(tunEofSrv);
  }

  // 2. Working TLS + HTTP server: 404 (Google GFE style) -> ok, 502/503 -> fail
  let tlsHttpStatus = "404 Not Found";
  const tlsSrv = tls.createServer({key, cert}, sock => {
    let req = "";
    sock.on("data", chunk => {
      req += chunk.toString("utf8");
      if (req.includes("\r\n\r\n")) {
        sock.end(`HTTP/1.1 ${tlsHttpStatus}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n`);
      }
    });
  });
  const tlsPort = await startServer(tlsSrv);
  try {
    const ok404 = await probeOutboundNetwork({SSL_CERT_FILE: certPath}, 2500, {
      probeTarget: `https://localhost:${tlsPort}/`,
    });
    assert.equal(ok404.ok, true, `Expected TLS+HTTP 404 probe to succeed with SSL_CERT_FILE, got ${JSON.stringify(ok404)}`);
    assert.equal(ok404.status, 404);

    tlsHttpStatus = "503 Service Unavailable";
    const fail503 = await probeOutboundNetwork({SSL_CERT_FILE: certPath}, 2500, {
      probeTarget: `https://localhost:${tlsPort}/`,
    });
    assert.equal(fail503.ok, false, "HTTP 503 must be treated as unreachable");
    assert.equal(fail503.code, "HTTP_503");

    tlsHttpStatus = "404 Not Found";

    // 3a. Optimistic HTTP CONNECT proxy (answers 200 then closes socket, like dead Clash node) -> MUST fail!
    const badProxy = net.createServer(sock => {
      let buf = "";
      sock.on("data", c => {
        buf += c.toString("utf8");
        if (buf.includes("\r\n\r\n")) {
          sock.write("HTTP/1.1 200 Connection Established\r\nProxy-Agent: mock-clash\r\n\r\n");
          sock.once("data", () => sock.end());
        }
      });
    });
    const badProxyPort = await startServer(badProxy);
    try {
      const badProxyRes = await probeOutboundNetwork(
        {https_proxy: `http://127.0.0.1:${badProxyPort}`, SSL_CERT_FILE: certPath},
        2500,
        {probeTarget: `https://localhost:${tlsPort}/`},
      );
      assert.equal(badProxyRes.ok, false, `Optimistic 200-then-EOF HTTP proxy MUST fail TLS probe, got ${JSON.stringify(badProxyRes)}`);
    } finally {
      await closeServer(badProxy);
    }

    // 3b. Working HTTP CONNECT proxy (tunnels to real TLS server) -> MUST succeed!
    const goodHttpProxy = net.createServer(client => {
      let buf = Buffer.alloc(0);
      const onData = chunk => {
        buf = Buffer.concat([buf, chunk]);
        const end = buf.indexOf("\r\n\r\n");
        if (end < 0) return;
        client.removeListener("data", onData);
        const firstLine = buf.subarray(0, end).toString("utf8").split("\r\n")[0];
        const m = /^CONNECT\s+([^:]+):(\d+)\s+HTTP/i.exec(firstLine);
        if (!m) { client.end("HTTP/1.1 400 Bad Request\r\n\r\n"); return; }
        const up = net.createConnection({host: m[1], port: Number(m[2])}, () => {
          client.write("HTTP/1.1 200 Connection Established\r\nProxy-Agent: mock-good\r\n\r\n");
          const rest = buf.subarray(end + 4);
          if (rest.length) up.write(rest);
          client.pipe(up);
          up.pipe(client);
        });
        up.on("error", () => client.destroy());
        client.on("error", () => up.destroy());
      };
      client.on("data", onData);
    });
    const goodHttpProxyPort = await startServer(goodHttpProxy);
    try {
      const okProxyRes = await probeOutboundNetwork(
        {https_proxy: `http://127.0.0.1:${goodHttpProxyPort}`, SSL_CERT_FILE: certPath},
        2500,
        {probeTarget: `https://localhost:${tlsPort}/`},
      );
      assert.equal(okProxyRes.ok, true, `Working HTTP CONNECT proxy must pass TLS probe, got ${JSON.stringify(okProxyRes)}`);
    } finally {
      await closeServer(goodHttpProxy);
    }

    // 4. Working SOCKS5 proxy (with RFC 1929 user/pass auth) -> MUST succeed!
    const socksProxy = net.createServer(client => {
      let step = "greet";
      let buf = Buffer.alloc(0);
      const onData = chunk => {
        buf = Buffer.concat([buf, chunk]);
        while (true) {
          if (step === "greet") {
            if (buf.length < 2) return;
            const nMethods = buf[1];
            if (buf.length < 2 + nMethods) return;
            const methods = buf.subarray(2, 2 + nMethods);
            buf = buf.subarray(2 + nMethods);
            if (methods.includes(0x02)) {
              client.write(Buffer.from([0x05, 0x02]));
              step = "auth";
            } else {
              client.write(Buffer.from([0x05, 0x00]));
              step = "req";
            }
          } else if (step === "auth") {
            if (buf.length < 2) return;
            const uLen = buf[1];
            if (buf.length < 2 + uLen + 1) return;
            const pLen = buf[2 + uLen];
            if (buf.length < 3 + uLen + pLen) return;
            const user = buf.subarray(2, 2 + uLen).toString("utf8");
            const pass = buf.subarray(3 + uLen, 3 + uLen + pLen).toString("utf8");
            buf = buf.subarray(3 + uLen + pLen);
            if (user !== "alice" || pass !== "secret") {
              client.end(Buffer.from([0x01, 0x01]));
              return;
            }
            client.write(Buffer.from([0x01, 0x00]));
            step = "req";
          } else if (step === "req") {
            if (buf.length < 5) return;
            const atyp = buf[3];
            assert.equal(atyp, 0x03);
            const hLen = buf[4];
            if (buf.length < 7 + hLen) return;
            const host = buf.subarray(5, 5 + hLen).toString("utf8");
            const port = buf.readUInt16BE(5 + hLen);
            const rest = buf.subarray(7 + hLen);
            client.removeListener("data", onData);
            const up = net.createConnection({host, port}, () => {
              client.write(Buffer.from([0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0]));
              if (rest.length) up.write(rest);
              client.pipe(up);
              up.pipe(client);
            });
            up.on("error", () => client.destroy());
            client.on("error", () => up.destroy());
            return;
          }
        }
      };
      client.on("data", onData);
    });
    const socksPort = await startServer(socksProxy);
    try {
      const okSocks = await probeOutboundNetwork(
        {https_proxy: `socks5h://alice:secret@127.0.0.1:${socksPort}`, SSL_CERT_FILE: certPath},
        2500,
        {probeTarget: `https://localhost:${tlsPort}/`},
      );
      assert.equal(okSocks.ok, true, `Working SOCKS5 proxy must pass TLS probe, got ${JSON.stringify(okSocks)}`);
    } finally {
      await closeServer(socksProxy);
    }
  } finally {
    await closeServer(tlsSrv);
  }

  // NO_PROXY check & parseProxyTarget
  assert.equal(isBypassedByNoProxy("daily-cloudcode-pa.googleapis.com", {NO_PROXY: ".googleapis.com,localhost"}), true);
  assert.equal(isBypassedByNoProxy("daily-cloudcode-pa.googleapis.com", {NO_PROXY: "127.0.0.1,localhost"}), false);
  const parsed = parseProxyTarget({https_proxy: "socks5://u%3A1:p%402@127.0.0.1:7890"});
  assert.equal(parsed?.protocol, "socks5:");
  assert.equal(parsed?.username, "u:1");
  assert.equal(parsed?.password, "p@2");
}

async function testCatalogDiagnosis(tmpDir) {
  // 1. Real live log pattern: benign pre-auth peopleInfo warning + OAuth OK + loadCodeAssist: EOF
  const eofLog = path.join(tmpDir, "agy-eof.log");
  await fsp.writeFile(eofLog, [
    `W1217 11:30:41.939362 75 cache.go:272] Cache(peopleInfo): Singleflight refresh failed: error getting token source: You are not logged into Antigravity.`,
    `I1217 11:30:41.979701 40 server_oauth.go:400] OAuth: authenticated successfully as user@example.com`,
    `W1217 11:30:42.169833 197 cache.go:272] Cache(loadCodeAssistResponse): Singleflight refresh failed: Post "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist": EOF`,
    `E1217 11:30:42.349004 40 server.go:902] failed to get model config: failed to get load code assist response: Post "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist": EOF`,
  ].join("\n"), "utf8");
  const dEof = await diagnoseAgyModelCatalogFailure(eofLog);
  assert.equal(dEof.kind, "network_eof");
  assert.equal(dEof.retryable, true);
  assert.equal(dEof.needsNetworkWait, true);
  assert.ok(dEof.detail.includes("loadCodeAssist: EOF"), `Expected concise EOF detail, got ${JSON.stringify(dEof)}`);

  // 2. Lockscreen / background EPERM
  const epermLog = path.join(tmpDir, "agy-eperm.log");
  await fsp.writeFile(epermLog, `E1217 11:30:42.349004 40 server.go:902] failed to get model config: failed to get load code assist response: dial tcp: write: operation not permitted\n`, "utf8");
  const dEperm = await diagnoseAgyModelCatalogFailure(epermLog);
  assert.equal(dEperm.kind, "socket_blocked");
  assert.equal(dEperm.retryable, true);
  assert.equal(dEperm.needsNetworkWait, true);

  // 3. Non-retryable 401 auth failure on loadCodeAssist
  const authLog = path.join(tmpDir, "agy-auth.log");
  await fsp.writeFile(authLog, `E1217 11:30:42.349004 40 server.go:902] failed to get model config: failed to get load code assist response: UNAUTHENTICATED (code 401): invalid_grant\n`, "utf8");
  const dAuth = await diagnoseAgyModelCatalogFailure(authLog);
  assert.equal(dAuth.kind, "auth");
  assert.equal(dAuth.retryable, false);
  assert.equal(dAuth.needsNetworkWait, false);
  const authErr = Object.assign(new Error("auth failed"), {
    code: "ACP_MODEL_CATALOG_UNAVAILABLE",
    retryable: dAuth.retryable,
    needsNetworkWait: dAuth.needsNetworkWait,
  });
  assert.equal(isRetryableAcpError(authErr), false, "Explicit retryable=false must override ACP_MODEL_CATALOG_UNAVAILABLE");
  assert.equal(isSocketPermissionOrNetworkBlocked(authErr), false, "Explicit needsNetworkWait=false must override ACP_MODEL_CATALOG_UNAVAILABLE");

  // 4. Non-retryable 403 / region error
  const regionLog = path.join(tmpDir, "agy-region.log");
  await fsp.writeFile(regionLog, `E1217 11:30:42.349004 40 server.go:902] failed to get model config: FAILED_PRECONDITION (code 400): User location is not supported for the API use.\n`, "utf8");
  const dRegion = await diagnoseAgyModelCatalogFailure(regionLog);
  assert.equal(dRegion.kind, "region_or_permission");
  assert.equal(dRegion.retryable, false);

  // 5. Upstream 503 -> retryable with direct backoff (needsNetworkWait=false)
  const s503Log = path.join(tmpDir, "agy-503.log");
  await fsp.writeFile(s503Log, `E1217 11:30:42.349004 40 server.go:902] failed to get model config: UNAVAILABLE (code 503): service temporarily unavailable\n`, "utf8");
  const d503 = await diagnoseAgyModelCatalogFailure(s503Log);
  assert.equal(d503.kind, "upstream_unavailable");
  assert.equal(d503.retryable, true);
  assert.equal(d503.needsNetworkWait, false);
}

async function testAntiSpinBackoffAndRecovery() {
  // 1. Immediate-OK probe MUST NOT spin in 350ms and MUST NOT falsely claim "网络已恢复"!
  const events = [];
  const waiters = createNetworkWaiterRegistry();
  const state = {consecutiveImmediateProbeOk: 0};
  const turn = {cancelled: false, turnId: "t-spin", abortRetry: null};
  const t0 = Date.now();
  const res1 = await waitRetryBackoffOrRecovery(turn, {
    agentId: "antigravity",
    sessionId: "s-spin",
    attempt: 0,
    maxRetries: 10,
    delayMs: 1100,
    needsNetworkWait: true,
    reasonLabel: "网络或代理连接中断导致模型配置未加载",
    env: {},
    state,
    notify: (_m, p) => events.push(p),
    waiters,
    probeFn: async () => ({ok: true, stage: "http", status: 404}),
  });
  const dt1 = Date.now() - t0;
  assert.equal(res1.ok, true);
  assert.equal(res1.waitedForRecovery, false);
  assert.equal(res1.immediateProbeOk, true);
  assert.ok(dt1 >= 950, `Immediate-OK probe must still sleep full backoff (~1100ms), only waited ${dt1}ms`);
  assert.equal(state.consecutiveImmediateProbeOk, 1);
  assert.equal(
    events.some(e => String(e?.update?.focus || "").includes("网络已恢复")),
    false,
    "Must NOT emit bogus '网络已恢复' when probe never failed",
  );
  assert.ok(
    events.some(e => String(e?.update?.focus || "").includes("重建连接")),
    "Must emit real backoff countdown focus text",
  );

  // 2. Second consecutive immediate-OK failure MUST ignore noisy network/poke storms!
  const t1 = Date.now();
  const pokeStorm = setInterval(() => waiters.wakeAll("poke"), 40);
  let res2;
  try {
    res2 = await waitRetryBackoffOrRecovery(turn, {
      agentId: "antigravity",
      sessionId: "s-spin",
      attempt: 1,
      maxRetries: 10,
      delayMs: 1100,
      needsNetworkWait: true,
      reasonLabel: "网络或代理连接中断导致模型配置未加载",
      env: {},
      state,
      notify: () => {},
      waiters,
      probeFn: async () => ({ok: true, stage: "http", status: 404}),
    });
  } finally {
    clearInterval(pokeStorm);
  }
  const dt2 = Date.now() - t1;
  assert.equal(res2.ok, true);
  assert.ok(dt2 >= 950, `Consecutive immediate-OK must resist noisy poke storm, only waited ${dt2}ms`);
  assert.equal(state.consecutiveImmediateProbeOk, 2);

  // 3. Explicit network/configure (proxy setting change) DOES wake early & resets consecutiveImmediateProbeOk!
  const t2 = Date.now();
  setTimeout(() => waiters.wakeAll("configure"), 380);
  const res3 = await waitRetryBackoffOrRecovery(turn, {
    agentId: "antigravity",
    sessionId: "s-spin",
    attempt: 2,
    maxRetries: 10,
    delayMs: 3000,
    needsNetworkWait: true,
    reasonLabel: "网络或代理连接中断导致模型配置未加载",
    env: {},
    state,
    notify: () => {},
    waiters,
    probeFn: async () => ({ok: true, stage: "http", status: 404}),
  });
  const dt3 = Date.now() - t2;
  assert.equal(res3.ok, true);
  assert.ok(dt3 < 1500, `Explicit network/configure should wake early, took ${dt3}ms`);
  assert.equal(state.consecutiveImmediateProbeOk, 0);

  // 4. Genuine offline (EOF) -> online recovery: emits real probe reason then "网络已恢复"
  let probeOnline = false;
  const recEvents = [];
  setTimeout(() => { probeOnline = true; waiters.wakeAll("poke"); }, 350);
  const recRes = await waitForNetworkRecovery(turn, {
    agentId: "antigravity",
    sessionId: "s-rec",
    env: {},
    attemptLabel: "第 1/10 次",
    notify: (_m, p) => recEvents.push(p),
    waiters,
    pollMs: 2000,
    maxWaitMs: 5000,
    probeFn: async () => probeOnline ? {ok: true, stage: "http", status: 404} : {ok: false, code: "EOF", stage: "tls", message: "TLS handshake EOF"},
  });
  assert.equal(recRes.recovered, true);
  assert.equal(recRes.waitedForRecovery, true);
  assert.ok(recRes.failedProbeCount >= 1);
  assert.ok(recEvents.some(e => String(e?.update?.focus || "").includes("代理或 TLS 连接中断")));
  assert.ok(recEvents.some(e => String(e?.update?.focus || "").includes("网络已恢复")));
}

async function testHubEndToEnd(tmpDir) {
  const {key, cert, certPath} = createSelfSignedCert(tmpDir);
  const home = path.join(tmpDir, "hub-home");
  const ws = path.join(home, "workspace");
  await fsp.mkdir(ws, {recursive: true});

  // Start a proxy-like server on a fixed port: initially TUN-EOF mode (accepts TCP, closes on ClientHello),
  // then switches to real TLS + HTTP 404 mode!
  let tunnelHealthy = false;
  const tlsBackend = tls.createServer({key, cert}, sock => {
    let req = "";
    sock.on("data", c => {
      req += c.toString("utf8");
      if (req.includes("\r\n\r\n")) sock.end("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
    });
  });
  const tlsBackendPort = await startServer(tlsBackend);
  const tunSwitchSrv = net.createServer(client => {
    if (!tunnelHealthy) {
      client.once("data", () => client.end());
      return;
    }
    const up = net.createConnection({host: "127.0.0.1", port: tlsBackendPort});
    client.pipe(up);
    up.pipe(client);
    up.on("error", () => client.destroy());
    client.on("error", () => up.destroy());
  });
  const tunPort = await startServer(tunSwitchSrv);

  const rel = "99.0.0-deadbeef";
  const cliDir = path.join(home, ".galiais", "cli", "antigravity", "versions", rel);
  await fsp.mkdir(cliDir, {recursive: true});
  await fsp.writeFile(path.join(home, ".galiais", "cli", "antigravity", "active.json"), JSON.stringify({version: "99.0.0", release: rel}));
  await fsp.writeFile(path.join(cliDir, "release.json"), JSON.stringify({id: "antigravity", version: "99.0.0"}));
  const stateFile = path.join(home, "agy-state.json");
  await fsp.writeFile(stateFile, JSON.stringify({mode: "eof_until_second", resumeCalls: 0}));
  await fsp.writeFile(path.join(cliDir, "agy"), [
    `#!${process.execPath}`,
    `if (process.argv.includes("--version")) { console.log("99.0.0"); process.exit(0); }`,
    `const fs = require("fs");`,
    `const readline = require("readline");`,
    `const stateFile = ${JSON.stringify(stateFile)};`,
    `const logIdx = process.argv.indexOf("--log-file");`,
    `const logFile = logIdx >= 0 ? process.argv[logIdx + 1] : "";`,
    `const send = o => process.stdout.write(JSON.stringify(o) + "\\n");`,
    `const avail = [{modelId: "gemini-4-neon-xhigh", name: "Gemini 4 Neon (XHigh)"}];`,
    `const cfg = [{id: "model", category: "model", type: "select", currentValue: "gemini-4-neon", options: [{value: "gemini-4-neon", name: "Gemini 4 Neon"}]}];`,
    `const rl = readline.createInterface({input: process.stdin});`,
    `rl.on("line", l => {`,
    `  if (!l.trim()) return;`,
    `  const m = JSON.parse(l);`,
    `  const st = JSON.parse(fs.readFileSync(stateFile, "utf8"));`,
    `  if (m.method === "initialize") return send({jsonrpc: "2.0", id: m.id, result: {protocolVersion: 1, agentCapabilities: {loadSession: true, sessionCapabilities: {resume: {}}}}});`,
    `  if (m.method === "session/new") return send({jsonrpc: "2.0", id: m.id, result: {sessionId: "conv-net-1", models: {currentModelId: "gemini-4-neon-xhigh", availableModels: avail}, modes: {currentModeId: "default", availableModes: [{id: "default", name: "Default"}]}, configOptions: cfg}});`,
    `  if (m.method === "session/resume") {`,
    `    st.resumeCalls++;`,
    `    fs.writeFileSync(stateFile, JSON.stringify(st));`,
    `    if (st.mode === "auth_fail") {`,
    `      if (logFile) fs.appendFileSync(logFile, 'E1217 11:30:42.000 40 server.go:902] failed to get model config: UNAUTHENTICATED (code 401): invalid_grant\\n');`,
    `      return send({jsonrpc: "2.0", id: m.id, result: {sessionId: m.params.sessionId}});`,
    `    }`,
    `    if ((st.mode === "eof_until_second" && st.resumeCalls === 1) || (st.mode === "eof_twice" && st.resumeCalls <= 2)) {`,
    `      if (logFile) fs.appendFileSync(logFile, 'I1217 11:30:41.000 40 server_oauth.go:400] OAuth: authenticated successfully as a@b.com\\nE1217 11:30:42.000 40 server.go:902] failed to get model config: failed to get load code assist response: Post "https://daily-cloudcode-pa.googleapis.com/v1internal:loadCodeAssist": EOF\\n');`,
    `      return send({jsonrpc: "2.0", id: m.id, result: {sessionId: m.params.sessionId}});`,
    `    }`,
    `    return send({jsonrpc: "2.0", id: m.id, result: {sessionId: m.params.sessionId, models: {currentModelId: "gemini-4-neon-xhigh", availableModels: avail}, modes: {currentModeId: "default", availableModes: [{id: "default", name: "Default"}]}, configOptions: cfg}});`,
    `  }`,
    `  if (m.method === "session/prompt") {`,
    `    send({jsonrpc: "2.0", method: "session/update", params: {sessionId: m.params.sessionId, update: {sessionUpdate: "agent_message_chunk", content: {type: "text", text: "TUN_EOF_RECOVERED_OK"}}}});`,
    `    return send({jsonrpc: "2.0", id: m.id, result: {stopReason: "end_turn"}});`,
    `  }`,
    `});`,
  ].join("\n") + "\n", {mode: 0o755});

  const hubSock = path.join(home, "plugin-ctl.sock");
  const hub = spawn(process.execPath, [path.join(rootDir, "runtime", "agent-hub.mjs")], {
    env: {
      ...process.env,
      HOME: home,
      USERPROFILE: home,
      SSL_CERT_FILE: certPath,
      GALIAIS_PLUGIN_CTL_SOCKET: hubSock,
      GALIAIS_NET_PROBE_TARGET: `https://localhost:${tunPort}/`,
      GALIAIS_NET_WAIT_POLL_MS: "400",
      GALIAIS_NET_WAIT_MAX_MS: "15000",
    },
    stdio: ["pipe", "pipe", "pipe"],
  });
  const rl = createInterface({input: hub.stdout, crlfDelay: Infinity});
  const pending = new Map();
  let seq = 1;
  rl.on("line", line => {
    if (!line.trim()) return;
    const msg = JSON.parse(line);
    if (msg.id !== undefined && pending.has(msg.id)) {
      const p = pending.get(msg.id);
      pending.delete(msg.id);
      if (msg.error) p.reject(new Error(msg.error.message)); else p.resolve(msg.result);
    }
  });
  const rpc = (method, params = {}) => new Promise((resolve, reject) => {
    const id = seq++;
    const timer = setTimeout(() => { pending.delete(id); reject(new Error(`hub timeout: ${method}`)); }, 15_000);
    pending.set(id, {resolve: v => { clearTimeout(timer); resolve(v); }, reject: e => { clearTimeout(timer); reject(e); }});
    hub.stdin.write(JSON.stringify({id, method, params}) + "\n");
  });

  try {
    await rpc("initialize");
    await rpc("hub/configure", {manifests: [{id: "antigravity", name: "Antigravity", protocol: "acp", install: {}, launch: {}}]});
    const created = await rpc("sessions/create", {agentId: "antigravity", cwd: ws, model: "gemini-4-neon", effort: "xhigh", mode: "bypass"});
    const sid = created.session.id;
    await rpc("agents/stop", {agentId: "antigravity"});

    // 1. TUN-EOF outage: must NOT spin 10 retries while TUN accepts TCP & returns TLS EOF!
    const p1 = rpc("sessions/prompt", {agentId: "antigravity", sessionId: sid, text: "hi after tun eof"});
    await new Promise(r => setTimeout(r, 1200));
    const midState = JSON.parse(await fsp.readFile(stateFile, "utf8"));
    assert.equal(midState.resumeCalls, 1, `Must stay paused in TLS recovery wait (1 attempt), NOT spin retries! Got ${midState.resumeCalls}`);

    // Now bring the TLS upstream back online and poke
    tunnelHealthy = true;
    await rpc("network/poke");
    const r1 = await p1;
    assert.equal(r1.text, "TUN_EOF_RECOVERED_OK");
    const afterState = JSON.parse(await fsp.readFile(stateFile, "utf8"));
    assert.equal(afterState.resumeCalls, 2, "Should recover in exactly 1 retry after TLS becomes healthy");

    // 2. Non-retryable 401 auth failure: must fail fast on attempt 0 WITHOUT '已自动重试 0 次'!
    await rpc("agents/stop", {agentId: "antigravity"});
    await fsp.writeFile(stateFile, JSON.stringify({mode: "auth_fail", resumeCalls: 0}));
    let authErrMsg = "";
    try {
      await rpc("sessions/prompt", {agentId: "antigravity", sessionId: sid, text: "auth check"});
      assert.fail("Expected auth_fail to reject");
    } catch (e) {
      authErrMsg = e.message;
    }
    const authState = JSON.parse(await fsp.readFile(stateFile, "utf8"));
    assert.equal(authState.resumeCalls, 1, "Auth failure must NOT retry 10 times");
    assert.ok(authErrMsg.includes("登录态已失效"), `Expected auth failure message, got: ${authErrMsg}`);
    assert.equal(authErrMsg.includes("已自动重试 0 次"), false, `Must never print '已自动重试 0 次': ${authErrMsg}`);

    // 3. Immediate-OK probe while agy keeps failing loadCodeAssist: EOF -> MUST enforce backoff, NOT 350ms spin!
    await rpc("agents/stop", {agentId: "antigravity"});
    await fsp.writeFile(stateFile, JSON.stringify({mode: "eof_twice", resumeCalls: 0}));
    const tSpinStart = Date.now();
    const r3 = await rpc("sessions/prompt", {agentId: "antigravity", sessionId: sid, text: "backoff check"});
    const tSpinElapsed = Date.now() - tSpinStart;
    assert.equal(r3.text, "TUN_EOF_RECOVERED_OK");
    const spinState = JSON.parse(await fsp.readFile(stateFile, "utf8"));
    assert.equal(spinState.resumeCalls, 3, "Expected 2 failed retries + 1 succeeded attempt");
    assert.ok(tSpinElapsed >= 5000, `Expected real exponential backoff (>=5s for attempt 0+1: 2s+4s), only took ${tSpinElapsed}ms`);
  } finally {
    hub.kill("SIGTERM");
    await new Promise(r => setTimeout(r, 150));
    await closeServer(tunSwitchSrv);
    await closeServer(tlsBackend);
  }
}

const tmpDir = await fsp.mkdtemp(path.join(os.tmpdir(), "galiais-net-rec-"));
try {
  await testNetworkProbes(tmpDir);
  await testCatalogDiagnosis(tmpDir);
  await testAntiSpinBackoffAndRecovery();
  await testHubEndToEnd(tmpDir);
  console.log("NETWORK_RECOVERY_TESTS_PASSED");
} finally {
  await fsp.rm(tmpDir, {recursive: true, force: true});
}
