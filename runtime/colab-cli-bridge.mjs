import {spawn} from "node:child_process";
import {createHash, randomBytes} from "node:crypto";
import fs from "node:fs/promises";
import path from "node:path";

const PROFILE_ID_RE = /^[a-z0-9_-]{1,32}$/;
const ALLOWED_SUBCOMMANDS = new Set([
  "new",
  "sessions",
  "status",
  "stop",
  "exec",
  "run",
  "install",
  "ssh",
  "upload",
  "download",
  "ls",
  "rm",
  "usage",
  "url",
  "whoami",
  "restart-kernel",
  "version",
  "update",
  "test-public-api",
  "log",
  "help",
  "readme",
  "skill",
]);

const NO_AUTH_SUBCOMMANDS = new Set(["version", "update", "help", "readme", "skill"]);

export const COLAB_REMOTE_REDIRECT_URI = "https://sdk.cloud.google.com/applicationdefaultauthcode.html";
export const COLAB_PUBLIC_SCOPES = Object.freeze([
  "openid",
  "https://www.googleapis.com/auth/userinfo.profile",
  "https://www.googleapis.com/auth/userinfo.email",
  "https://www.googleapis.com/auth/cloud-platform",
  "https://www.googleapis.com/auth/colaboratory",
  "https://www.googleapis.com/auth/drive.file",
]);

const PROXY_ENV_KEYS = [
  "HTTP_PROXY",
  "HTTPS_PROXY",
  "ALL_PROXY",
  "NO_PROXY",
  "http_proxy",
  "https_proxy",
  "all_proxy",
  "no_proxy",
  "SSL_CERT_FILE",
  "REQUESTS_CA_BUNDLE",
];

function makeAbortError(message = "操作已取消") {
  const err = new Error(message);
  err.name = "AbortError";
  return err;
}

function base64Url(buf) {
  return Buffer.from(buf)
    .toString("base64")
    .replace(/\+/g, "-")
    .replace(/\//g, "_")
    .replace(/=+$/g, "");
}

function assertValidProfileId(profileId) {
  const clean = String(profileId || "").trim();
  if (!PROFILE_ID_RE.test(clean)) {
    throw new Error(`无效的 Colab CLI 账号标识: ${clean.slice(0, 40)}`);
  }
  return clean;
}

function assertValidArgs(args) {
  if (!Array.isArray(args) || args.length === 0 || args.length > 64) {
    throw new Error("Colab CLI 参数必须为 1~64 项字符串数组");
  }
  const clean = args.map(item => String(item ?? ""));
  for (const a of clean) {
    if (a.includes("\0") || Buffer.byteLength(a, "utf8") > 16384) {
      throw new Error("Colab CLI 参数包含非法字符或超出长度限制");
    }
  }
  const sub = clean[0];
  if (!ALLOWED_SUBCOMMANDS.has(sub)) {
    throw new Error(`不允许的 Colab CLI 子命令: ${sub.slice(0, 40)}`);
  }
  if (sub === "ssh") {
    const sepIdx = clean.indexOf("--");
    if (sepIdx < 1 || sepIdx >= clean.length - 1) {
      throw new Error("colab ssh 仅支持非交互单次命令形式：ssh -s <session> -- <cmd...>");
    }
    for (let i = 1; i < sepIdx; i++) {
      const opt = clean[i];
      if (opt === "-i" || opt === "--identity" || opt.startsWith("--identity=") || opt === "-o" || opt.startsWith("-o") || opt === "-F" || opt.startsWith("-F")) {
        throw new Error(`安全拦截：colab ssh 禁止传入自定义连接参数 ${opt.slice(0, 32)}`);
      }
    }
  }
  if (sub === "update" && clean.includes("--install")) {
    throw new Error("colab update 仅允许检查版本，禁止在插件桥接内执行 --install");
  }
  return clean;
}

async function fileExists(filePath) {
  try {
    await fs.access(filePath);
    return true;
  } catch {
    return false;
  }
}

async function readJsonSafe(filePath) {
  try {
    return JSON.parse(await fs.readFile(filePath, "utf8"));
  } catch {
    return null;
  }
}

async function writePrivateJson(filePath, data) {
  await fs.mkdir(path.dirname(filePath), {recursive: true, mode: 0o700});
  const tmp = `${filePath}.tmp-${process.pid}-${Date.now()}-${randomBytes(4).toString("hex")}`;
  await fs.writeFile(tmp, JSON.stringify(data, null, 2) + "\n", {mode: 0o600});
  await fs.rename(tmp, filePath);
  await fs.chmod(filePath, 0o600).catch(() => {});
}

async function loadInstalledOAuthClientConfig(home) {
  const candidates = [path.join(home, ".colab-cli-oauth-config.json")];
  for (const base of [path.join(home, ".local", "lib"), "/usr/local/lib", "/usr/lib"]) {
    let entries = [];
    try {
      entries = await fs.readdir(base);
    } catch {
      continue;
    }
    for (const entry of entries) {
      if (!entry.startsWith("python3")) continue;
      candidates.push(path.join(base, entry, "site-packages", "colab_cli", "oauth_config.json"));
      candidates.push(path.join(base, entry, "dist-packages", "colab_cli", "oauth_config.json"));
    }
  }
  for (const filePath of candidates) {
    const parsed = await readJsonSafe(filePath);
    const client = parsed?.installed || parsed?.web || null;
    if (client?.client_id && client?.token_uri) return client;
  }
  throw new Error("未找到 google-colab-cli OAuth 客户端配置（请先安装 google-colab-cli）");
}

function combineSignals(timeoutMs, externalSignal) {
  const list = [AbortSignal.timeout(timeoutMs)];
  if (externalSignal) list.push(externalSignal);
  return AbortSignal.any(list);
}

/**
 * 为受信任插件提供安全隔离的 google-colab-cli 与 Google OAuth2 ADC 宿主桥接。
 * - 每个 profileId 拥有独立 HOME / XDG_CONFIG_HOME / GOOGLE_APPLICATION_CREDENTIALS，双号互不干扰；
 * - 禁止 shell 拼接，仅通过直连 argv 调用白名单子命令，并完整绑定插件生命周期 AbortSignal。
 */
export function createColabCliBridge({
  home,
  colabBin = path.join(home, ".local", "bin", "colab"),
  profilesRoot = path.join(home, "workspace", "colab-manager", "cli-profiles"),
  oauthConfig = null,
  fetchImpl = globalThis.fetch,
  spawnImpl = spawn,
} = {}) {
  const resolvedRoot = path.resolve(profilesRoot);

  function resolveProfileDir(profileId) {
    const clean = assertValidProfileId(profileId);
    const dir = path.resolve(resolvedRoot, clean);
    if (!dir.startsWith(resolvedRoot + path.sep)) {
      throw new Error("账号目录越界");
    }
    return {clean, dir};
  }

  async function resolveOAuthClient() {
    if (oauthConfig) {
      const client = oauthConfig.installed || oauthConfig.web || oauthConfig;
      if (client?.client_id && client?.token_uri) return client;
    }
    return await loadInstalledOAuthClientConfig(home);
  }

  async function fetchTokenInfo(accessToken, signal) {
    const url = `https://oauth2.googleapis.com/tokeninfo?${new URLSearchParams({access_token: accessToken}).toString()}`;
    const res = await fetchImpl(url, {method: "GET", signal: combineSignals(12_000, signal)});
    const text = await res.text().catch(() => "");
    let json = null;
    try { json = JSON.parse(text); } catch {}
    if (!res.ok || !json) {
      throw new Error(`tokeninfo HTTP ${res.status}: ${json?.error_description || json?.error || text.slice(0, 120)}`);
    }
    const scopes = String(json.scope || "").split(/\s+/).filter(Boolean);
    return {
      email: String(json.email || "").trim() || null,
      scopes,
      hasColabScope: scopes.includes("https://www.googleapis.com/auth/colaboratory"),
      expiresInSec: Number(json.expires_in) || 0,
    };
  }

  async function colabAuth(profileId, action, opts = {}) {
    const signal = opts?.signal;
    signal?.throwIfAborted();
    const {clean, dir} = resolveProfileDir(profileId);
    const act = String(action || "").trim().toLowerCase();
    const adcPath = path.join(dir, "adc.json");
    const metaPath = path.join(dir, "meta.json");
    const pendingPath = path.join(dir, "oauth_pending.json");
    const sessionsPath = path.join(dir, ".config", "colab-cli", "sessions.json");

    if (act === "status") {
      const [cliInstalled, adc, meta, pending] = await Promise.all([
        fileExists(colabBin),
        readJsonSafe(adcPath),
        readJsonSafe(metaPath),
        readJsonSafe(pendingPath),
      ]);
      signal?.throwIfAborted();
      const pendingFresh = pending && Number(pending.createdAtMs) > Date.now() - 30 * 60 * 1000 ? pending : null;
      const base = {
        ok: true,
        profileId: clean,
        cliInstalled,
        authenticated: Boolean(adc?.refresh_token && adc?.client_id),
        email: meta?.email || null,
        hasColabScope: meta?.hasColabScope ?? null,
        updatedAt: meta?.updatedAt || null,
        pendingAuthUrl: pendingFresh?.authUrl || null,
        pendingCreatedAt: pendingFresh?.createdAt || null,
        verified: false,
      };
      if (!opts?.verify || !base.authenticated) return base;

      try {
        const body = new URLSearchParams({
          client_id: String(adc.client_id),
          client_secret: String(adc.client_secret || ""),
          refresh_token: String(adc.refresh_token),
          grant_type: "refresh_token",
        });
        const tokRes = await fetchImpl("https://oauth2.googleapis.com/token", {
          method: "POST",
          headers: {"content-type": "application/x-www-form-urlencoded"},
          body: body.toString(),
          signal: combineSignals(15_000, signal),
        });
        const tokText = await tokRes.text().catch(() => "");
        let tokJson = null;
        try { tokJson = JSON.parse(tokText); } catch {}
        if (!tokRes.ok || !tokJson?.access_token) {
          const errCode = String(tokJson?.error || "");
          const expired = errCode === "invalid_grant" || tokRes.status === 400 || tokRes.status === 401;
          return {
            ...base,
            authenticated: expired ? false : base.authenticated,
            tokenExpired: expired,
            verified: true,
            error: `刷新令牌失败 (${tokRes.status}): ${tokJson?.error_description || errCode || tokText.slice(0, 120)}`,
          };
        }
        const info = await fetchTokenInfo(tokJson.access_token, signal);
        const nextMeta = {
          email: info.email || base.email,
          scopes: info.scopes,
          hasColabScope: info.hasColabScope,
          updatedAt: new Date().toISOString(),
        };
        await writePrivateJson(metaPath, nextMeta);
        return {
          ...base,
          authenticated: true,
          tokenExpired: false,
          verified: true,
          email: nextMeta.email,
          hasColabScope: nextMeta.hasColabScope,
          expiresInSec: info.expiresInSec,
          updatedAt: nextMeta.updatedAt,
        };
      } catch (err) {
        if (signal?.aborted) throw makeAbortError();
        return {...base, verified: false, error: String(err?.message || err).slice(0, 180)};
      }
    }

    if (act === "start") {
      const client = await resolveOAuthClient();
      signal?.throwIfAborted();
      const codeVerifier = base64Url(randomBytes(32));
      const codeChallenge = base64Url(createHash("sha256").update(codeVerifier).digest());
      const oauthState = randomBytes(16).toString("hex");
      const expectedEmail = String(opts?.expectedEmail || "").trim() || null;

      const u = new URL(client.auth_uri || "https://accounts.google.com/o/oauth2/auth");
      u.searchParams.set("response_type", "code");
      u.searchParams.set("client_id", client.client_id);
      u.searchParams.set("redirect_uri", COLAB_REMOTE_REDIRECT_URI);
      u.searchParams.set("scope", COLAB_PUBLIC_SCOPES.join(" "));
      u.searchParams.set("state", oauthState);
      u.searchParams.set("code_challenge", codeChallenge);
      u.searchParams.set("code_challenge_method", "S256");
      u.searchParams.set("access_type", "offline");
      u.searchParams.set("prompt", "consent");
      u.searchParams.set("token_usage", "remote");
      if (expectedEmail) u.searchParams.set("login_hint", expectedEmail);

      const createdAt = new Date().toISOString();
      await writePrivateJson(pendingPath, {
        codeVerifier,
        state: oauthState,
        authUrl: u.href,
        expectedEmail,
        createdAt,
        createdAtMs: Date.now(),
      });
      return {ok: true, profileId: clean, authUrl: u.href, createdAt};
    }

    if (act === "exchange") {
      const rawCode = String(opts?.code || "").trim().replace(/^["']|["']$/g, "").trim();
      if (!rawCode || rawCode.length < 8 || rawCode.length > 512 || /\s/.test(rawCode)) {
        return {ok: false, code: "INVALID_CODE", error: "授权码格式无效，请完整粘贴 Google 页面显示的授权码"};
      }
      const pending = await readJsonSafe(pendingPath);
      if (!pending?.codeVerifier || Number(pending.createdAtMs) < Date.now() - 30 * 60 * 1000) {
        return {ok: false, code: "NO_PENDING_FLOW", error: "未找到有效的待授权会话（或已过期超过 30 分钟），请先重新生成授权链接"};
      }
      const client = await resolveOAuthClient();
      signal?.throwIfAborted();

      const body = new URLSearchParams({
        code: rawCode,
        client_id: client.client_id,
        client_secret: client.client_secret || "",
        redirect_uri: COLAB_REMOTE_REDIRECT_URI,
        grant_type: "authorization_code",
        code_verifier: pending.codeVerifier,
      });
      const tokRes = await fetchImpl(client.token_uri || "https://oauth2.googleapis.com/token", {
        method: "POST",
        headers: {"content-type": "application/x-www-form-urlencoded"},
        body: body.toString(),
        signal: combineSignals(20_000, signal),
      });
      const tokText = await tokRes.text().catch(() => "");
      let tokJson = null;
      try { tokJson = JSON.parse(tokText); } catch {}
      if (!tokRes.ok || !tokJson?.access_token) {
        return {
          ok: false,
          code: "TOKEN_EXCHANGE_FAILED",
          error: `授权码换取令牌失败 (${tokRes.status}): ${tokJson?.error_description || tokJson?.error || tokText.slice(0, 140)}`,
        };
      }
      if (!tokJson.refresh_token) {
        return {
          ok: false,
          code: "MISSING_REFRESH_TOKEN",
          error: "Google 未返回 refresh_token，请重新生成授权链接并完成同意授权",
        };
      }

      const info = await fetchTokenInfo(tokJson.access_token, signal);
      if (!info.hasColabScope) {
        return {
          ok: false,
          code: "MISSING_COLAB_SCOPE",
          email: info.email,
          error: "授权令牌缺少 colaboratory 权限，请重新打开链接并勾选全部权限",
        };
      }

      const expectedEmail = String(opts?.expectedEmail || pending.expectedEmail || "").trim();
      if (expectedEmail && info.email && !opts?.allowEmailMismatch &&
          info.email.toLowerCase() !== expectedEmail.toLowerCase()) {
        return {
          ok: false,
          code: "EMAIL_MISMATCH",
          expectedEmail,
          actualEmail: info.email,
          error: `账号不匹配：当前槽位期望 ${expectedEmail}，但授权的是 ${info.email}，已拒绝保存以防串号`,
        };
      }

      const adcDoc = {
        type: "authorized_user",
        client_id: client.client_id,
        client_secret: client.client_secret || "",
        refresh_token: tokJson.refresh_token,
        scopes: info.scopes.length ? info.scopes : [...COLAB_PUBLIC_SCOPES],
      };
      const updatedAt = new Date().toISOString();
      await writePrivateJson(adcPath, adcDoc);
      await writePrivateJson(metaPath, {
        email: info.email || expectedEmail || null,
        scopes: adcDoc.scopes,
        hasColabScope: true,
        updatedAt,
      });
      await fs.rm(pendingPath, {force: true}).catch(() => {});
      return {
        ok: true,
        profileId: clean,
        authenticated: true,
        email: info.email || expectedEmail || null,
        hasColabScope: true,
        scopes: adcDoc.scopes,
        updatedAt,
      };
    }

    if (act === "logout" || act === "remove") {
      await Promise.all([
        fs.rm(adcPath, {force: true}).catch(() => {}),
        fs.rm(metaPath, {force: true}).catch(() => {}),
        fs.rm(pendingPath, {force: true}).catch(() => {}),
        fs.rm(sessionsPath, {force: true}).catch(() => {}),
      ]);
      if (act === "remove") {
        await fs.rm(dir, {recursive: true, force: true}).catch(() => {});
      }
      return {ok: true, profileId: clean, authenticated: false};
    }

    throw new Error(`不支持的 Colab OAuth 操作: ${act}`);
  }

  async function colabCli(profileId, args, opts = {}) {
    const signal = opts?.signal;
    signal?.throwIfAborted();
    const {dir} = resolveProfileDir(profileId);
    const cleanArgs = assertValidArgs(args);
    const subcommand = cleanArgs[0];
    const adcPath = path.join(dir, "adc.json");
    const configDir = path.join(dir, ".config", "colab-cli");
    await fs.mkdir(configDir, {recursive: true, mode: 0o700});

    if (!(await fileExists(colabBin))) {
      return {
        ok: false,
        code: "CLI_NOT_INSTALLED",
        exitCode: 127,
        stdout: "",
        stderr: `未找到 Colab CLI (${colabBin})，请先安装 google-colab-cli`,
        timedOut: false,
        durationMs: 0,
      };
    }
    if (!NO_AUTH_SUBCOMMANDS.has(subcommand) && !(await fileExists(adcPath))) {
      return {
        ok: false,
        code: "NOT_AUTHENTICATED",
        exitCode: 1,
        stdout: "",
        stderr: "当前账号尚未完成 Colab CLI OAuth 授权",
        timedOut: false,
        durationMs: 0,
      };
    }

    const timeoutMs = Math.max(3_000, Math.min(600_000, Number(opts?.timeoutMs) || 45_000));
    const maxBytes = Math.max(16 * 1024, Math.min(512 * 1024, Number(opts?.maxBytes) || 256 * 1024));
    const globalFlags = [];
    if (!NO_AUTH_SUBCOMMANDS.has(subcommand)) globalFlags.push("--auth=adc");
    if (opts?.publicApi === true) globalFlags.push("--public-api");
    else if (opts?.publicApi === false) globalFlags.push("--no-public-api");

    // 隔离 HOME=cli-profiles/<id> 时 colab ssh 找不到宿主 ~/.ssh/id_ed25519，自动补齐 -i 密钥
    let effectiveArgs = cleanArgs;
    if (subcommand === "ssh" && !cleanArgs.includes("-i") && !cleanArgs.includes("--identity")) {
      const sshDir = path.join(home, ".ssh");
      for (const keyName of ["id_ed25519", "id_ecdsa"]) {
        const keyPath = path.join(sshDir, keyName);
        if (await fileExists(keyPath)) {
          effectiveArgs = ["ssh", "-i", keyPath, ...cleanArgs.slice(1)];
          break;
        }
      }
    }
    const finalArgs = [...globalFlags, ...effectiveArgs];

    const workspaceRoot = path.resolve(home, "workspace");
    let spawnCwd = dir;
    if (typeof opts?.cwd === "string" && opts.cwd.trim()) {
      const cand = path.resolve(workspaceRoot, opts.cwd.trim());
      if (cand === workspaceRoot || cand.startsWith(workspaceRoot + path.sep)) {
        spawnCwd = cand;
      }
    }
    if (subcommand === "upload" || subcommand === "download") {
      const realWs = await fs.realpath(workspaceRoot).catch(() => workspaceRoot);
      const wsPrefix = realWs.endsWith(path.sep) ? realWs : realWs + path.sep;
      const checkLocalPath = async (rawVal) => {
        const candidate = path.resolve(spawnCwd === dir ? workspaceRoot : spawnCwd, rawVal);
        const parentReal = await fs.realpath(candidate).catch(() => fs.realpath(path.dirname(candidate)).then(p => path.join(p, path.basename(candidate)))).catch(() => candidate);
        if (parentReal !== realWs && !parentReal.startsWith(wsPrefix)) {
          throw new Error(`安全拦截：colab ${subcommand} 本地路径必须位于工作区内`);
        }
      };
      for (let i = 1; i < cleanArgs.length; i++) {
        const tok = cleanArgs[i];
        if (tok === "-s" || tok === "--session" || tok === "-r" || tok === "--remote") { i++; continue; }
        if (tok.startsWith("--local=")) { await checkLocalPath(tok.slice(8)); continue; }
        if (tok === "-l" || tok === "--local") { if (i + 1 < cleanArgs.length) await checkLocalPath(cleanArgs[++i]); continue; }
        if (!tok.startsWith("-") && !tok.startsWith("/content/") && !tok.startsWith(":")) {
          await checkLocalPath(tok);
        }
      }
    }

    const env = {
      PATH: `${path.join(home, ".local", "bin")}:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin`,
      HOME: dir,
      PYTHONUSERBASE: path.join(home, ".local"),
      XDG_CONFIG_HOME: path.join(dir, ".config"),
      GOOGLE_APPLICATION_CREDENTIALS: adcPath,
      COLAB_CLI_ASSIGN_RETRIES: "0",
      COLAB_CLI_REQUEST_TIMEOUT: String(Math.max(10, Math.ceil(timeoutMs / 1000) - 3)),
      PYTHONUNBUFFERED: "1",
      NO_COLOR: "1",
      TERM: "dumb",
      COLUMNS: "240",
    };
    for (const key of PROXY_ENV_KEYS) {
      if (process.env[key]) env[key] = process.env[key];
    }

    const hasStdin = typeof opts?.stdin === "string";
    const t0 = Date.now();
    const child = spawnImpl(colabBin, finalArgs, {
      cwd: spawnCwd,
      env,
      detached: process.platform !== "win32",
      stdio: [hasStdin ? "pipe" : "ignore", "pipe", "pipe"],
    });

    let stdout = "";
    let stderr = "";
    let timedOut = false;
    let aborted = false;

    const killChild = () => {
      const send = sig => {
        try {
          if (process.platform !== "win32" && child.pid) process.kill(-child.pid, sig);
          else if (child.exitCode === null && child.signalCode === null) child.kill(sig);
        } catch (err) {
          if (err?.code === "ESRCH") return;
          try { if (child.exitCode === null && child.signalCode === null) child.kill(sig); } catch {}
        }
      };
      send("SIGTERM");
      setTimeout(() => send("SIGKILL"), 1500).unref?.();
    };

    const append = (cur, chunk) => {
      if (Buffer.byteLength(cur, "utf8") >= maxBytes) return cur;
      const next = cur + chunk.toString("utf8");
      return Buffer.byteLength(next, "utf8") > maxBytes ? next.slice(0, maxBytes) : next;
    };
    child.stdout?.on("data", d => { stdout = append(stdout, d); });
    child.stderr?.on("data", d => { stderr = append(stderr, d); });
    if (hasStdin && child.stdin) {
      child.stdin.on("error", () => {});
      child.stdin.end(opts.stdin, "utf8");
    }

    const onAbort = () => {
      aborted = true;
      killChild();
    };
    signal?.addEventListener("abort", onAbort, {once: true});
    const timer = setTimeout(() => {
      timedOut = true;
      killChild();
    }, timeoutMs);
    timer.unref?.();

    const exitCode = await new Promise((resolve, reject) => {
      child.once("error", reject);
      child.once("close", code => resolve(code ?? (timedOut ? 124 : 1)));
    }).finally(() => {
      clearTimeout(timer);
      signal?.removeEventListener("abort", onAbort);
    });

    if (aborted || signal?.aborted) {
      throw makeAbortError("Colab CLI 调用已随插件停用取消");
    }

    return {
      ok: exitCode === 0 && !timedOut,
      exitCode,
      stdout,
      stderr: timedOut ? `${stderr}\n[colab-bridge] 命令超时 (${Math.round(timeoutMs / 1000)}s)`.trim() : stderr,
      timedOut,
      durationMs: Date.now() - t0,
    };
  }

  return Object.freeze({colabCli, colabAuth});
}
