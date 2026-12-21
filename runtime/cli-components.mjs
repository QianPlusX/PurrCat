import fs from "node:fs/promises";
import {createReadStream, createWriteStream} from "node:fs";
import path from "node:path";
import {randomUUID, createHash} from "node:crypto";
import {execFile, spawn} from "node:child_process";
import {pipeline} from "node:stream/promises";
import {Readable, Transform} from "node:stream";
import {gunzipSync} from "node:zlib";
import {pathToFileURL} from "node:url";
import {downloadEnvironment, githubDownloadUrl, redactNetworkText} from "./download-network.mjs";
import {downloadFileResumable, formatDownloadError, measureCachedBytes} from "./resumable-download.mjs";

const CURL_CANDIDATES = [
  "/opt/galiais-codex/usr/lib/chatgpt/resources/curl",
  "/usr/bin/curl",
  "/bin/curl",
  "/usr/local/bin/curl",
];
const TAR_CANDIDATES = ["/usr/bin/tar", "/bin/tar"];

async function resolveToolBinary(candidates) {
  for (const candidate of candidates) {
    try {
      const st = await fs.stat(candidate);
      if (st.isFile() && (st.mode & 0o111)) return candidate;
    } catch {}
  }
  return null;
}

export const cliComponents = JSON.parse(await fs.readFile(new URL("./components.json", import.meta.url), "utf8"));
const AGENT_HOME = process.env.HOME || "/home/agent";
const CLI_ROOT = path.join(AGENT_HOME, ".galiais", "cli");
const IDS = ["codex", "claude", "antigravity"];
const VERSION = /^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?$/;
const RELEASE_DIR = /^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?-[a-f0-9]{8}$/;
const CLAUDE_DOWNLOADS = "https://storage.googleapis.com/claude-code-dist-86c565f3-f756-42ad-8dfa-d59b1c096819/claude-code-releases";
const AGY_DOWNLOADS = "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/";
const BIN_NAMES = {codex: "codex", claude: "claude", antigravity: "agy"};
const CODEX_RELEASES = "https://github.com/openai/codex/releases";
const CODEX_TAG = /^rust-v(\d+\.\d+\.\d+)$/;

// The public release page and its asset list remain available when the REST
// quota is exhausted. Only read a digest from the same row as its download.
async function codexReleasePage(textAt) {
  const page = await textAt(CODEX_RELEASES + "/latest");
  const fragments = [...page.matchAll(/<include-fragment\b[^>]*\ssrc="https:\/\/github\.com\/openai\/codex\/releases\/expanded_assets\/(rust-v\d+\.\d+\.\d+)"/g)];
  if (fragments.length !== 1) throw new Error("无法确认 Codex 正式版");
  const tag = fragments[0][1];
  const html = await textAt(CODEX_RELEASES + "/expanded_assets/" + tag);
  const prefix = "/openai/codex/releases/download/" + tag + "/";
  const assets = [];
  for (const row of html.split(/<li\b/).slice(1)) {
    const end = row.indexOf("</li>");
    if (end < 0) continue;
    const item = row.slice(0, end);
    const links = [...item.matchAll(/<a\b[^>]*\shref="([^"]+)"/g)];
    if (links.length !== 1 || !links[0][1].startsWith(prefix)) continue;
    const digests = [...item.matchAll(/>\s*(sha256:[a-f0-9]{64})\s*</g)];
    const href = links[0][1];
    assets.push({name: href.slice(prefix.length), browser_download_url: "https://github.com" + href,
      digest: digests.length === 1 ? digests[0][1] : null});
  }
  return {tag_name: tag, assets};
}

function codexRelease(release, arch) {
  const tag = release?.tag_name;
  const version = typeof tag === "string" && CODEX_TAG.exec(tag)?.[1];
  if (!version || release.draft || release.prerelease || !Array.isArray(release.assets)) {
    throw new Error("Codex 正式版信息无效");
  }
  const files = ["codex", "codex-code-mode-host"].map(name => {
    const assetName = name + "-" + arch + "-unknown-linux-musl.tar.gz";
    const url = CODEX_RELEASES + "/download/" + tag + "/" + assetName;
    const matches = release.assets.filter(item => item?.name === assetName);
    const asset = matches[0];
    if (matches.length !== 1 || asset.browser_download_url !== url ||
        typeof asset.digest !== "string" || !/^sha256:[a-f0-9]{64}$/.test(asset.digest)) {
      throw new Error("无法校验 Codex " + version + " 的" + (name === "codex" ? "主程序" : "代码模式组件"));
    }
    return {name, url, digest: asset.digest.slice(7), algorithm: "sha256", archive: true, size: asset.size};
  });
  return {id: "codex", version, files, sourceUrl: CODEX_RELEASES + "/tag/" + tag};
}

function assertId(id) { if (!IDS.includes(id)) throw new Error("未知 CLI"); return id; }
export function bundledCliInstallation(id) {
  assertId(id);
  const abi = process.arch === "arm64" ? "arm64-v8a" : "x86_64";
  const present = cliComponents.native[abi].some(entry => entry.name === "libbin_" + id + ".so" && entry.source === "offline");
  return {
    id, version: present ? cliComponents.engines[id] : "", bundled: present, release: null,
    binary: id === "claude" ? "/opt/galiais-codex/claude/current/claude" : "/opt/galiais-codex/usr/lib/chatgpt/resources/" + BIN_NAMES[id],
    ...(id === "claude" ? {sdkVersion: cliComponents.sdk.version, sdkDirectory: "/opt/galiais-codex/claude-sdk-" + cliComponents.sdk.version} : {}),
  };
}
const bundled = bundledCliInstallation;

// First installs use the exact paired versions and hashes shipped in the signed APK.
// Later updates continue to use upstream release metadata.
export function recommendedCliRelease(id, arch = process.arch) {
  assertId(id);
  if (arch !== "arm64") return null;
  const abi = "arm64-v8a";
  const version = cliComponents.engines[id];
  const files = Object.entries(cliComponents.buildComponents[abi]).filter(([, spec]) => spec.engine === id).map(([name, spec]) => {
    const target = cliComponents.native[abi].find(entry => entry.name === name);
    const digest = spec.sha512hex || spec.sha256 || target?.sha256;
    const url = spec.url.replaceAll("{version}", version);
    if (!target || !/^https:\/\//.test(url) || !new RegExp("^[0-9a-f]{" + (spec.sha512hex ? 128 : 64) + "}$").test(digest)) {
      throw new Error("安装清单无效");
    }
    return {name: name === "libbin_codex_code_mode_host.so" ? "codex-code-mode-host" : BIN_NAMES[id],
      url, digest, algorithm: spec.sha512hex ? "sha512" : "sha256", archive: Boolean(spec.member),
      size: spec.member ? undefined : target.size, unpackedSize: target.size, unpackedSha256: target.sha256};
  });
  if (files.length !== (id === "codex" ? 2 : 1)) throw new Error("安装清单不完整");
  const sdk = cliComponents.sdk;
  if (id === "claude") files.push({name: "sdk", sdk: true, algorithm: "sha512", encoding: "base64",
    digest: sdk.sha512, url: "https://registry.npmjs.org/@anthropic-ai/claude-agent-sdk/-/claude-agent-sdk-" + sdk.version + ".tgz"});
  return {id, version, files, sourceUrl: files[0].url, ...(id === "claude" ? {sdkVersion: sdk.version} : {})};
}
async function readJson(file, fallback = null) {
  try { return JSON.parse(await fs.readFile(file, "utf8")); }
  catch (error) { if (error.code === "ENOENT") return fallback; throw error; }
}
async function writeJson(file, value) {
  await fs.mkdir(path.dirname(file), {recursive: true, mode: 0o700});
  const temporary = file + "." + randomUUID() + ".tmp";
  try { await fs.writeFile(temporary, JSON.stringify(value), {mode: 0o600, flag: "wx"}); await fs.rename(temporary, file); }
  finally { await fs.rm(temporary, {force: true}); }
}
function activeFile(id) { return path.join(CLI_ROOT, assertId(id), "active.json"); }

export async function resolveCliInstallation(id) {
  const fallback = bundled(id);
  try {
    const active = await readJson(activeFile(id));
    if (!active) return fallback;
    if (!VERSION.test(active.version) || !RELEASE_DIR.test(active.release)) throw new Error("更新记录格式无效");
    // 若 APK 升级已内置同版本或更高版本的 CLI，优先采用内置默认版本，避免停留在冗余旧覆写或误显示「恢复内置」
    if (fallback.bundled && compareCliVersions(active.version, fallback.version) <= 0) return fallback;
    const directory = path.join(CLI_ROOT, id, "versions", active.release);
    const actual = await fs.realpath(directory);
    if (actual !== directory) throw new Error("更新目录不能是符号链接");
    const complete = await readJson(path.join(directory, "release.json"));
    if (complete?.id !== id || complete.version !== active.version) throw new Error("更新组件不完整");
    const binary = path.join(directory, BIN_NAMES[id]);
    for (const name of id === "codex" ? ["codex", "codex-code-mode-host"] : [BIN_NAMES[id]]) {
      const stat = await fs.lstat(path.join(directory, name));
      if (!stat.isFile() || stat.size === 0 || !(stat.mode & 0o111)) throw new Error(name + " 不可执行");
    }
    const sdkDirectory = id === "claude" ? path.join(directory, "sdk") : null;
    if (sdkDirectory) {
      if (await fs.realpath(sdkDirectory) !== sdkDirectory || !(await fs.lstat(path.join(sdkDirectory, "sdk.mjs"))).isFile() ||
          !(await fs.lstat(path.join(sdkDirectory, "core.mjs"))).isFile()) throw new Error("Claude SDK 缺失");
      const metadata = await readJson(path.join(sdkDirectory, "package.json"));
      if (!VERSION.test(complete.sdkVersion || "") || metadata?.version !== complete.sdkVersion || metadata?.claudeCodeVersion !== active.version) throw new Error("Claude CLI 与 SDK 不匹配");
    }
    return {...fallback, version: active.version, bundled: false, binary, release: active.release,
      ...(sdkDirectory ? {sdkDirectory, sdkVersion: complete.sdkVersion} : {})};
  } catch (error) {
    return {...fallback, warning: (fallback.bundled ? "已使用内置版本 · " : "安装不完整，请重新安装 · ") + error.message};
  }
}

export function compareCliVersions(left, right) {
  if (!VERSION.test(left) || !VERSION.test(right)) throw new Error("CLI 版本号无效");
  const parse = value => { const [core, ...suffix] = value.split("-"); return {core: core.split(".").map(Number), pre: suffix.join("-")}; };
  const a = parse(left), b = parse(right);
  for (let i = 0; i < 3; i++) if (a.core[i] !== b.core[i]) return Math.sign(a.core[i] - b.core[i]);
  if (!a.pre || !b.pre) return a.pre === b.pre ? 0 : a.pre ? -1 : 1;
  const aa = a.pre.split("."), bb = b.pre.split(".");
  for (let i = 0; i < Math.max(aa.length, bb.length); i++) {
    if (aa[i] === bb[i]) continue;
    if (aa[i] === undefined || bb[i] === undefined) return aa[i] === undefined ? -1 : 1;
    if (/^\d+$/.test(aa[i]) && /^\d+$/.test(bb[i])) return Math.sign(Number(aa[i]) - Number(bb[i]));
    if (/^\d+$/.test(aa[i]) !== /^\d+$/.test(bb[i])) return /^\d+$/.test(aa[i]) ? -1 : 1;
    return aa[i] < bb[i] ? -1 : 1;
  }
  return 0;
}

export async function cliPathDirectories() {
  const selected = await Promise.all(IDS.map(resolveCliInstallation));
  return [...new Set(selected.filter(item => item.version).map(item => path.dirname(item.binary)))];
}

export function applyClaudeProviderEnv(env, params, id) {
  function checked(value, label, limit = 4096) {
    if (typeof value !== "string" || !value || value.length > limit || value.includes("\0")) throw new Error("Invalid " + label);
    return value;
  }
  if (params.customProvider === true) {
    // 交互式 CLI 会先要求确认新的 API key。网关支持 Bearer，直接使用它已有的会话令牌。
    delete env.CLAUDE_CODE_OAUTH_TOKEN;
    delete env.ANTHROPIC_API_KEY;
    delete env.CLAUDE_CODE_USE_BEDROCK;
    delete env.CLAUDE_CODE_USE_VERTEX;
    delete env.CLAUDE_CODE_USE_FOUNDRY;
    delete env.ANTHROPIC_CUSTOM_HEADERS;
  }
  if (params.apiKey !== undefined) {
    const key = checked(params.apiKey,"API key");
    if (/[\r\n]/.test(key)) throw new Error("API key contains an invalid newline");
    if (params.customProvider === true) env.ANTHROPIC_AUTH_TOKEN = key;
    else env.ANTHROPIC_API_KEY = key;
  }
  if (params.oauthToken !== undefined && params.customProvider !== true) {
    const token = checked(params.oauthToken,"OAuth token");
    if (/[\r\n]/.test(token)) throw new Error("OAuth token contains an invalid newline");
    env.CLAUDE_CODE_OAUTH_TOKEN = token;
  }
  if (params.baseUrl !== undefined) {
    const endpoint = new URL(checked(params.baseUrl, "provider URL"));
    const localGateway = endpoint.protocol === "http:" && endpoint.hostname === "127.0.0.1";
    if ((endpoint.protocol !== "https:" && !localGateway) || endpoint.username || endpoint.password || endpoint.search || endpoint.hash)
      throw new Error("Provider URL must use HTTPS (or local 127.0.0.1 gateway) without embedded credentials or query parameters");
    let base = endpoint.toString().replace(/\/$/,"");
    if (localGateway && /^\/anthropic\/[a-z0-9_-]+$/i.test(endpoint.pathname)) {
      base = `${base}/sid/${encodeURIComponent(id)}`;
    }
    env.ANTHROPIC_BASE_URL = base;
  }
  if (params.customProvider === true && params.model !== undefined) {
    const customModel = checked(params.model,"model",256);
    env.ANTHROPIC_MODEL = customModel;
    env.ANTHROPIC_SMALL_FAST_MODEL = customModel;
    env.ANTHROPIC_DEFAULT_HAIKU_MODEL = customModel;
    env.ANTHROPIC_DEFAULT_SONNET_MODEL = customModel;
    env.ANTHROPIC_DEFAULT_OPUS_MODEL = customModel;
  }
}

async function hashFile(file, algorithm, encoding = "hex") {
  const digest = createHash(algorithm);
  for await (const chunk of createReadStream(file)) digest.update(chunk);
  return digest.digest(encoding);
}

export function createCliUpdater({notify, getNetwork, baseEnv}) {
  const statuses = new Map(), candidates = new Map(), children = new Set(), checks = new Map();
  const boot = Promise.all(IDS.map(resolveCliInstallation)).then(items => new Map(items.map(item => [item.id, item])));
  let operation = null;
  let installationReserved = false;
  let initialization = null;
  let closed = false;

  function publish(id, patch) {
    if (patch.phase && operation?.id === id) operation.phase = patch.phase;
    const next = {...statuses.get(id), id, ...patch};
    statuses.set(id, next);
    notify("cli/status", next);
    return next;
  }
  function cancelled() { if (closed || operation?.cancelled) throw new Error("已取消更新"); }
  function signal(child) { if (child && child.exitCode === null && child.signalCode === null) child.kill("SIGTERM"); }
  function run(command, args, options = {}, owned = null) {
    if (closed) return Promise.reject(new Error("运行环境正在关闭"));
    return new Promise((resolve, reject) => {
      const child = execFile(command, args, {timeout: 30_000, maxBuffer: 4 * 1024 * 1024, killSignal: "SIGKILL", ...options},
        (error, stdout, stderr) => {
          children.delete(child);
          if (owned?.child === child) owned.child = null;
          if (error) reject(new Error(redactNetworkText(stderr || error.message).trim(), {cause: error}));
          else resolve({stdout, stderr});
        });
      children.add(child);
      if (owned) { owned.child = child; if (owned.cancelled) signal(child); }
    });
  }
  function environment() {
    const original = baseEnv();
    return {...original, ...downloadEnvironment(getNetwork(), original)};
  }
  function curlArgs() { return ["--fail", "--silent", "--show-error", "--location", "--connect-timeout", "15", ...(getNetwork().preferIpv4 ? ["--ipv4"] : [])]; }
  async function textAt(url, extraHeaders = []) {
    if (closed) throw new Error("运行环境正在关闭");
    if (!url.startsWith("https://")) throw new Error("更新元数据必须使用 HTTPS");
    const curlBin = await resolveToolBinary(CURL_CANDIDATES);
    if (curlBin) {
      const hdrArgs = extraHeaders.flatMap(h => ["-H", h]);
      return (await run(curlBin, ["-q", ...curlArgs(), "--user-agent", "PurrCat-CLI-Updater/1.0", ...hdrArgs,
        "--proto", "=https", "--proto-redir", "=https", "--max-time", "25", "--max-filesize", "4194304", url],
      {env: environment()})).stdout.trim();
    }
    const headers = {"User-Agent": "PurrCat-CLI-Updater/1.0"};
    for (const h of extraHeaders) {
      const idx = h.indexOf(":");
      if (idx > 0) headers[h.slice(0, idx).trim()] = h.slice(idx + 1).trim();
    }
    const resp = await fetch(url, {headers, signal: AbortSignal.timeout(25_000)});
    if (!resp.ok) throw new Error(`HTTP ${resp.status} ${resp.statusText}`);
    const body = await resp.text();
    if (Buffer.byteLength(body, "utf8") > 4 * 1024 * 1024) throw new Error("更新元数据超过大小上限");
    return body.trim();
  }
  async function jsonAt(url, extraHeaders = []) { return JSON.parse(await textAt(url, extraHeaders)); }
  function initialize() {
    if (!initialization) initialization = boot.then(async running => {
      for (const id of IDS) {
        const current = running.get(id);
        const recommended = current.version ? null : recommendedCliRelease(id);
        if (recommended) candidates.set(id, {...recommended, pinned: true});
        const cachedBytes = recommended ? await measureCachedBytes(path.join(CLI_ROOT, id, ".cache", recommended.version), recommended.files).catch(() => 0) : 0;
        if (!statuses.has(id)) publish(id, {currentVersion: current.version, installedVersion: current.version, bundled: current.bundled, canRestore: bundled(id).bundled && (!current.bundled || Boolean(current.warning)),
          latestVersion: recommended?.version ?? null, cachedBytes, phase: "idle", checkedAt: null, updateAvailable: Boolean(recommended), pendingRestart: false, error: current.warning || null});
        if (current.warning) continue;
        let active = await readJson(activeFile(id));
        if (bundled(id).bundled && active && VERSION.test(active.version || "") && compareCliVersions(active.version, bundled(id).version) <= 0) {
          await fs.rm(activeFile(id), {force: true}).catch(() => {});
          active = null;
        }
        const directory = path.join(CLI_ROOT, id, "versions");
        let entries;
        try { entries = await fs.readdir(directory, {withFileTypes: true}); }
        catch (error) { if (error.code === "ENOENT") continue; throw error; }
        if (await fs.realpath(directory) !== directory) throw new Error("CLI 版本目录不能是符号链接");
        const retained = new Set([active?.release, active?.previous]);
        for (const entry of entries) {
          if (!entry.isDirectory() || !RELEASE_DIR.test(entry.name) || retained.has(entry.name)) continue;
          const target = path.join(directory, entry.name);
          const metadata = await readJson(path.join(target, "release.json"));
          if (metadata?.id === id && VERSION.test(metadata.version)) await fs.rm(target, {recursive: true});
        }
      }
      return running;
    }).catch(error => { initialization = null; throw error; });
    return initialization;
  }

  async function latest(id) {
    const arm = process.arch === "arm64";
    if (!arm && process.arch !== "x64") throw new Error("当前架构不受支持");
    if (id === "codex") {
      let release;
      try {
        release = await jsonAt("https://api.github.com/repos/openai/codex/releases/latest");
      } catch (apiError) {
        if (closed) throw apiError;
        try {
          release = await codexReleasePage(textAt);
        } catch (error) {
          if (closed) throw error;
          throw new Error("无法从 GitHub 获取 Codex 版本，请稍后重试或检查代理设置", {cause: error});
        }
      }
      return codexRelease(release, arm ? "aarch64" : "x86_64");
    }
    if (id === "claude") {
      const platform = arm ? "linux-arm64" : "linux-x64";
      const SDK_BASE = "https://registry.npmjs.org/@anthropic-ai/claude-agent-sdk";
      const isValidSdk = pkg => Boolean(
        pkg && typeof pkg === "object" &&
        VERSION.test(pkg.version || "") &&
        VERSION.test(pkg.claudeCodeVersion || "") &&
        /^sha512-[A-Za-z0-9+/]{86}==$/.test(pkg.dist?.integrity || "") &&
        pkg.dist?.tarball?.startsWith(SDK_BASE + "/"),
      );
      const loadCliBinary = async ver => {
        const m = await jsonAt(CLAUDE_DOWNLOADS + "/" + ver + "/manifest.json");
        const b = m?.platforms?.[platform];
        if (m?.version !== ver || !/^[a-f0-9]{64}$/.test(b?.checksum || "") || b?.binary !== "claude") return null;
        return b;
      };
      const cliLatest = await textAt(CLAUDE_DOWNLOADS + "/latest");
      if (!VERSION.test(cliLatest)) throw new Error("Claude 发布版本无效");
      const fetchedSdks = [];
      const seenSdkVersions = new Set();
      const probeSdk = async ref => {
        const pkg = await jsonAt(`${SDK_BASE}/${encodeURIComponent(ref)}`).catch(() => null);
        if (isValidSdk(pkg) && !seenSdkVersions.has(pkg.version)) {
          seenSdkVersions.add(pkg.version);
          fetchedSdks.push(pkg);
        }
        return isValidSdk(pkg) ? pkg : null;
      };
      // 1. 优先检查 npm latest 与 next（Anthropic 常先将匹配新 CLI 的 SDK 发至 next tag）
      let matchedSdk = await probeSdk("latest");
      if (matchedSdk?.claudeCodeVersion !== cliLatest) {
        const nextSdk = await probeSdk("next");
        if (nextSdk?.claudeCodeVersion === cliLatest) matchedSdk = nextSdk;
        else matchedSdk = null;
      }
      // 2. 若 latest 与 next 均未命中，则查精简包索引中最新若干版本的完整元数据
      if (!matchedSdk) {
        const index = await jsonAt(SDK_BASE, ["Accept: application/vnd.npm.install-v1+json"]).catch(() => null);
        const recentVersions = Object.keys(index?.versions || {})
          .filter(v => VERSION.test(v) && !v.includes("-") && !seenSdkVersions.has(v))
          .sort((a, b) => compareCliVersions(b, a))
          .slice(0, 4);
        for (const ver of recentVersions) {
          const pkg = await probeSdk(ver);
          if (pkg?.claudeCodeVersion === cliLatest) {
            matchedSdk = pkg;
            break;
          }
        }
      }
      // 3. 优先采用与最新 CLI 精确匹配的组合；若官方 CLI 抢先发布而 SDK 尚未跟进，则自动回退到最新已匹配且带有效校验的 (CLI, SDK) 对
      let resolvedVersion = null;
      let resolvedBinary = null;
      let resolvedSdk = null;
      if (matchedSdk) {
        const bin = await loadCliBinary(cliLatest);
        if (!bin) throw new Error("Claude 发布缺少当前架构的校验信息");
        resolvedVersion = cliLatest;
        resolvedBinary = bin;
        resolvedSdk = matchedSdk;
      } else {
        const fallbackCandidates = fetchedSdks
          .filter(pkg => compareCliVersions(pkg.claudeCodeVersion, cliLatest) <= 0)
          .sort((a, b) => compareCliVersions(b.claudeCodeVersion, a.claudeCodeVersion) || compareCliVersions(b.version, a.version));
        const triedCli = new Set();
        for (const cand of fallbackCandidates) {
          if (triedCli.has(cand.claudeCodeVersion)) continue;
          triedCli.add(cand.claudeCodeVersion);
          const bin = await loadCliBinary(cand.claudeCodeVersion).catch(() => null);
          if (bin) {
            resolvedVersion = cand.claudeCodeVersion;
            resolvedBinary = bin;
            resolvedSdk = cand;
            break;
          }
        }
      }
      if (!resolvedVersion || !resolvedBinary || !resolvedSdk) {
        throw new Error("官方 CLI 与 SDK 尚无匹配版本，请稍后检查");
      }
      return {
        id,
        version: resolvedVersion,
        sdkVersion: resolvedSdk.version,
        sourceUrl: "https://code.claude.com/docs/en/setup",
        files: [
          {name: "claude", url: CLAUDE_DOWNLOADS + "/" + resolvedVersion + "/" + platform + "/claude", digest: resolvedBinary.checksum, algorithm: "sha256", size: resolvedBinary.size},
          {name: "sdk", url: resolvedSdk.dist.tarball, digest: resolvedSdk.dist.integrity.slice(7), algorithm: "sha512", encoding: "base64", sdk: true},
        ],
      };
    }
    const manifest = await jsonAt(AGY_DOWNLOADS + (arm ? "linux_arm64" : "linux_amd64") + ".json");
    if (!VERSION.test(manifest.version) || !/^[a-f0-9]{128}$/.test(manifest.sha512 || "") || !manifest.url?.startsWith("https://storage.googleapis.com/antigravity-public/antigravity-cli/")) throw new Error("Antigravity 发布清单无效");
    return {id, version: manifest.version, sourceUrl: "https://antigravity.google/cli",
      files: [{name: "agy", url: manifest.url, digest: manifest.sha512, algorithm: "sha512", archive: manifest.url.endsWith(".tar.gz")}]};
  }

  function checkOne(id) {
    assertId(id);
    if (checks.has(id)) return checks.get(id);
    const pending = checkOneNow(id).finally(() => checks.delete(id));
    checks.set(id, pending);
    return pending;
  }
  async function checkOneNow(id) {
    assertId(id);
    const running = await initialize();
    if (operation?.id === id) return statuses.get(id);
    publish(id, {phase: "checking", error: null});
    try {
      const release = await latest(id);
      candidates.set(id, {...release, checkedAt: Date.now()});
      const installed = await resolveCliInstallation(id);
      const cacheDir = path.join(CLI_ROOT, id, ".cache", release.version);
      const cachedBytes = await measureCachedBytes(cacheDir, release.files).catch(() => 0);
      const knownTotal = release.files.every(f => f.size) ? release.files.reduce((sum, f) => sum + f.size, 0) : null;
      return publish(id, {phase: "idle", checkedAt: Date.now(), latestVersion: release.version,
        installedVersion: installed.version, updateAvailable: !installed.version || compareCliVersions(release.version, installed.version) > 0,
        bundled: installed.bundled, canRestore: bundled(id).bundled && (!installed.bundled || Boolean(installed.warning)), pendingRestart: installed.release !== running.get(id).release,
        cachedBytes, totalBytes: knownTotal, speedBytesPerSec: 0, detail: null,
        sourceUrl: release.sourceUrl, error: installed.warning || null});
    } catch (error) {
      const pinned = !statuses.get(id)?.installedVersion && recommendedCliRelease(id);
      if (pinned) candidates.set(id, {...pinned, pinned: true});
      else candidates.delete(id);
      return publish(id, {phase: "failed", error: redactNetworkText(error.message), latestVersion: pinned?.version ?? null,
        updateAvailable: Boolean(pinned), checkedAt: null, sourceUrl: pinned?.sourceUrl ?? null, totalBytes: null, detail: null});
    }
  }
  async function check({agentId} = {}) {
    if (agentId) return {updates: [await checkOne(agentId)]};
    await initialize();
    const installed = IDS.filter(id => statuses.get(id).installedVersion);
    const results = await Promise.allSettled(installed.map(checkOne));
    for (const result of results) if (result.status === "rejected") throw result.reason;
    return {updates: results.map(result => result.value)};
  }
  async function status() { await initialize(); return {updates: [...statuses.values()]}; }

  async function download(file, cacheDir, onProgress, onDetail, owned) {
    cancelled();
    const mirrored = githubDownloadUrl(file.url, getNetwork());
    const urls = mirrored !== file.url ? [mirrored, file.url] : [file.url];
    const curlBin = await resolveToolBinary(CURL_CANDIDATES);
    return await downloadFileResumable({
      file,
      urls,
      cacheDir,
      curlBin,
      baseCurlArgs: curlArgs(),
      env: environment(),
      owned,
      signal: owned.controller.signal,
      globalChildren: children,
      checkCancelled: cancelled,
      onProgress,
      onDetail,
    });
  }

  async function extractNative(archive, destination, file, owned) {
    const {name, unpackedSize, unpackedSha256} = file;
    const tarBin = (await resolveToolBinary(TAR_CANDIDATES)) || "/usr/bin/tar";
    const listed = await run(tarBin, ["-tzf", archive], {env: environment()}, owned);
    const entries = listed.stdout.trim().split(/\r?\n/);
    const expected = name === "agy" ? /^antigravity$/ : new RegExp("^" + name + "-(?:aarch64|x86_64)-unknown-linux-musl$");
    if (entries.length !== 1 || !expected.test(entries[0])) throw new Error("CLI 归档结构不符合发布格式");
    cancelled();
    const child = spawn(tarBin, ["-xzOf", archive, "--", entries[0]], {stdio: ["ignore", "pipe", "pipe"], env: environment()});
    children.add(child); owned.child = child;
    const timeout = setTimeout(() => { if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL"); }, 60_000);
    let stderr = "", size = 0;
    child.stderr.on("data", data => { stderr = (stderr + data).slice(-1500); });
    const ended = new Promise((resolve, reject) => {
      child.once("error", reject);
      child.once("close", code => code === 0 ? resolve() : reject(new Error(stderr || "CLI 解包失败")));
    });
    const digest = unpackedSha256 ? createHash("sha256") : null;
    const guard = new Transform({transform(chunk, encoding, done) {
      size += chunk.length;
      if (size > (unpackedSize || 700 * 1024 * 1024)) return done(new Error("CLI 解包超过大小上限"));
      digest?.update(chunk);
      done(null, chunk);
    }});
    try {
      await Promise.all([ended, pipeline(child.stdout, guard, createWriteStream(destination, {flags: "wx", mode: 0o700}))]);
      if (unpackedSize && size !== unpackedSize || digest && digest.digest("hex") !== unpackedSha256) {
        throw new Error("解包组件校验失败");
      }
    } finally {
      clearTimeout(timeout);
      signal(child);
      await ended.catch(() => {});
      children.delete(child);
      if (owned.child === child) owned.child = null;
    }
  }

  async function extractSdk(archive, directory, release) {
    const bytes = gunzipSync(await fs.readFile(archive), {maxOutputLength: 64 * 1024 * 1024});
    await fs.mkdir(directory, {recursive: true, mode: 0o700});
    const written = new Set();
    for (let offset = 0; offset + 512 <= bytes.length;) {
      const header = bytes.subarray(offset, offset + 512);
      if (header.every(value => value === 0)) break;
      const prefix = header.subarray(345, 500).toString("utf8").split("\0")[0];
      const name = (prefix ? prefix + "/" : "") + header.subarray(0, 100).toString("utf8").split("\0")[0];
      const storedChecksum = Number.parseInt(header.subarray(148, 156).toString("ascii").replace(/\0/g, "").trim(), 8);
      const checksum = header.reduce((sum, value, index) => sum + (index >= 148 && index < 156 ? 32 : value), 0);
      if (checksum !== storedChecksum) throw new Error("SDK 归档头校验失败");
      const sizeText = header.subarray(124, 136).toString("ascii").replace(/\0/g, "").trim();
      if (!/^[0-7]+$/.test(sizeText)) throw new Error("SDK 归档大小无效");
      const size = Number.parseInt(sizeText, 8), next = offset + 512 + Math.ceil(size / 512) * 512;
      if (next > bytes.length || !name.startsWith("package/")) throw new Error("SDK 归档结构无效");
      const relative = name.slice(8);
      if (relative.includes("\\") || path.isAbsolute(relative) || relative.split("/").some(part => part === ".." || part === ".")) throw new Error("SDK 归档路径无效");
      if ([0, 48].includes(header[156])) {
        if (!relative || written.has(relative)) throw new Error("SDK 文件重复");
        written.add(relative);
        const target = path.join(directory, relative);
        await fs.mkdir(path.dirname(target), {recursive: true});
        await fs.writeFile(target, bytes.subarray(offset + 512, offset + 512 + size), {flag: "wx", mode: 0o600});
      } else if (header[156] !== 53) throw new Error("SDK 归档包含不支持的链接");
      offset = next;
    }
    const metadata = await readJson(path.join(directory, "package.json"));
    if (metadata?.version !== release.sdkVersion || metadata.claudeCodeVersion !== release.version ||
        !written.has("sdk.mjs") || !written.has("core.mjs")) throw new Error("SDK 与 Claude CLI 版本不一致");
    const sdk = await import(pathToFileURL(path.join(directory, "sdk.mjs")).href);
    if (typeof sdk.query !== "function") throw new Error("SDK 未提供所需的会话接口");
  }

  async function verifyBinary(file) {
    const handle = await fs.open(file, "r");
    try {
      const bytes = Buffer.alloc(20);
      await handle.read(bytes, 0, bytes.length, 0);
      if (bytes.readUInt32BE(0) !== 0x7f454c46 || bytes[4] !== 2 || bytes[5] !== 1 ||
          bytes.readUInt16LE(18) !== (process.arch === "arm64" ? 183 : 62)) throw new Error("CLI 文件架构不匹配");
    } finally { await handle.close(); }
    await fs.chmod(file, 0o700);
  }

  async function install(params) {
    if (closed) throw new Error("运行环境正在关闭");
    if (installationReserved || operation) throw new Error("已有 CLI 更新任务");
    installationReserved = true;
    try { return await installNow(params); }
    finally { installationReserved = false; }
  }

  async function installNow({agentId, version}) {
    const id = assertId(agentId);
    const running = await initialize();
    if (operation) throw new Error("已有 CLI 更新任务");
    const before = await resolveCliInstallation(id);
    if (before.release !== running.get(id).release) throw new Error("请先重启环境，使已安装的版本生效");
    await checks.get(id);
    let release = candidates.get(id);
    if (!release || (!release.pinned && Date.now() - release.checkedAt > 10 * 60_000)) { await checkOne(id); release = candidates.get(id); }
    if (!release || release.version !== version || !statuses.get(id).updateAvailable) throw new Error("可用版本已变化，请重新检查更新");
    const owned = {id, controller: new AbortController(), child: null, children: new Set(), cancelled: false, phase: "downloading"};
    operation = owned;
    let stage, publishedDir, cacheRoot, cacheDir, committed = false;
    let knownTotalBytes = release.files.every(file => file.size) ? release.files.reduce((sum, file) => sum + file.size, 0) : null;
    try {
      const stateRoot = path.join(AGENT_HOME, ".galiais");
      await fs.mkdir(stateRoot, {recursive: true, mode: 0o700});
      if (await fs.realpath(stateRoot) !== stateRoot) throw new Error("CLI 配置目录不能是符号链接");
      const root = path.join(CLI_ROOT, id);
      await fs.mkdir(path.join(root, "versions"), {recursive: true, mode: 0o700});
      if (await fs.realpath(root) !== root) throw new Error("CLI 更新目录不能是符号链接");
      if (await fs.realpath(path.join(root, "versions")) !== path.join(root, "versions")) throw new Error("CLI 版本目录不能是符号链接");
      cacheRoot = path.join(root, ".cache");
      cacheDir = path.join(cacheRoot, release.version);
      await fs.mkdir(cacheDir, {recursive: true, mode: 0o700});
      if (await fs.realpath(cacheRoot) !== cacheRoot || await fs.realpath(cacheDir) !== cacheDir) {
        throw new Error("CLI 缓存目录不能是符号链接");
      }
      // 清理旧版本残余下载缓存，仅保留当前目标版本的断点缓存
      const cacheEntries = await fs.readdir(cacheRoot, {withFileTypes: true}).catch(() => []);
      for (const ent of cacheEntries) {
        if (ent.name !== release.version) {
          await fs.rm(path.join(cacheRoot, ent.name), {recursive: true, force: true}).catch(() => {});
        }
      }
      const space = await fs.statfs(root);
      const required = release.files.reduce((sum, file) =>
        sum + (file.sdk ? 80 * 1024 * 1024 : (file.unpackedSize || file.size || 256 * 1024 * 1024) * (file.unpackedSize ? 2 : 3)),
        64 * 1024 * 1024);
      if (space.bavail * space.bsize < required) throw new Error("存储空间不足，更新至少需要 " + Math.ceil(required / 1024 / 1024) + " MB");
      stage = await fs.mkdtemp(path.join(root, ".staging-"));
      const initialCached = await measureCachedBytes(cacheDir, release.files).catch(() => 0);
      publish(id, {
        phase: "downloading",
        error: null,
        downloadedBytes: initialCached,
        cachedBytes: initialCached,
        totalBytes: knownTotalBytes,
        speedBytesPerSec: 0,
        detail: initialCached > 0 ? "正在从本地断点继续下载" : "正在连接下载源",
      });
      const speedSamples = [];
      let completedBytes = 0;
      const fileKnownSizes = release.files.map(f => f.size || null);
      const calcSpeed = totalNow => {
        const now = Date.now();
        speedSamples.push({t: now, b: totalNow});
        while (speedSamples.length > 2 && now - speedSamples[0].t > 3500) speedSamples.shift();
        const first = speedSamples[0];
        const dt = (now - first.t) / 1000;
        if (dt < 0.4) return 0;
        return Math.max(0, Math.round((totalNow - first.b) / dt));
      };
      for (let idx = 0; idx < release.files.length; idx++) {
        const file = release.files[idx];
        const completedBefore = completedBytes;
        const fileLabel = release.files.length > 1 ? `${idx + 1}/${release.files.length} · ` : "";
        if (idx > 0) {
          cancelled();
          publish(id, {phase: "downloading", speedBytesPerSec: 0, detail: `${fileLabel}正在连接下载源`});
        }
        const res = await download(
          file,
          cacheDir,
          (fileBytes, discoveredSize) => {
            if (discoveredSize && !fileKnownSizes[idx]) {
              fileKnownSizes[idx] = discoveredSize;
              if (fileKnownSizes.every(Boolean)) {
                knownTotalBytes = fileKnownSizes.reduce((s, n) => s + n, 0);
              }
            }
            const agg = completedBefore + fileBytes;
            publish(id, {
              downloadedBytes: agg,
              totalBytes: knownTotalBytes,
              speedBytesPerSec: calcSpeed(agg),
            });
          },
          detailMsg => publish(id, {detail: `${fileLabel}${detailMsg}`}),
          owned,
        );
        completedBytes += res.size;
        cancelled();
        const component = file.sdk ? "Claude SDK" : file.name === "codex-code-mode-host" ? "代码模式组件" : "主程序";
        publish(id, {phase: file.sdk || file.archive ? "extracting" : "verifying", downloadedBytes: completedBytes,
          totalBytes: knownTotalBytes, speedBytesPerSec: 0, detail: fileLabel + component});
        if (file.sdk) await extractSdk(res.path, path.join(stage, "sdk"), release);
        else if (file.archive) {
          const target = path.join(stage, file.name);
          await extractNative(res.path, target, file, owned);
        }
        else {
          const target = path.join(stage, file.name);
          // PRoot --link2symlink points hardlinks back into the disposable cache.
          await fs.copyFile(res.path, target);
        }
      }
      cancelled();
      publish(id, {phase: "verifying", speedBytesPerSec: 0, detail: "可执行文件和版本号"});
      for (const name of id === "codex" ? ["codex", "codex-code-mode-host"] : [BIN_NAMES[id]]) await verifyBinary(path.join(stage, name));
      const validationHome = path.join(stage, ".validation");
      await fs.mkdir(validationHome);
      const env = {...environment(), HOME: validationHome, CODEX_HOME: path.join(validationHome, ".codex"), CLAUDE_CONFIG_DIR: path.join(validationHome, ".claude"), DISABLE_AUTOUPDATER: "1"};
      const versionResult = await run(path.join(stage, BIN_NAMES[id]), ["--version"], {env, cwd: stage, timeout: 20_000}, owned);
      const actual = (versionResult.stdout || versionResult.stderr).match(/\b\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?/)?.[0];
      if (actual !== release.version) throw new Error("CLI 实际版本与发布清单不一致");
      await fs.rm(validationHome, {recursive: true, force: true});
      cancelled();
      owned.phase = "publishing";
      publish(id, {phase: "publishing", speedBytesPerSec: 0, detail: "写入新版本"});
      await writeJson(path.join(stage, "release.json"), {id, version: release.version, sdkVersion: release.sdkVersion || null, sourceUrl: release.sourceUrl});
      const directoryName = release.version + "-" + randomUUID().slice(0, 8);
      publishedDir = path.join(root, "versions", directoryName);
      await fs.rename(stage, publishedDir); stage = null;
      await writeJson(activeFile(id), {version: release.version, release: directoryName, previous: before.release, installedAt: Date.now()});
      committed = true;
      await fs.rm(cacheRoot, {recursive: true, force: true}).catch(() => {});
      return {update: publish(id, {
        phase: "completed", installedVersion: release.version, bundled: false, canRestore: bundled(id).bundled,
        updateAvailable: false, pendingRestart: true, cachedBytes: 0, speedBytesPerSec: 0, detail: null, error: null,
      })};
    } catch (error) {
      if (owned.cancelled && stage) {
        await fs.rm(stage, {recursive: true, force: true});
        stage = null;
      }
      const remainingCache = cacheDir ? await measureCachedBytes(cacheDir, release.files).catch(() => 0) : 0;
      const friendlyErr = owned.cancelled ? null : formatDownloadError(error, {cachedBytes: remainingCache, totalBytes: knownTotalBytes});
      publish(id, {
        phase: owned.cancelled ? "cancelled" : "failed",
        cachedBytes: remainingCache,
        speedBytesPerSec: 0,
        detail: null,
        error: friendlyErr,
      });
      throw owned.cancelled ? error : new Error(friendlyErr, {cause: error});
    } finally {
      try {
        if (stage) await fs.rm(stage, {recursive: true, force: true});
        if (publishedDir && !committed) await fs.rm(publishedDir, {recursive: true, force: true});
      } finally { operation = null; }
    }
  }

  function cancel({agentId}) {
    if (!operation || operation.id !== agentId) return {ok: true, cancelled: false};
    if (operation.phase === "publishing") throw new Error("正在完成更新，请等待结果");
    operation.cancelled = true;
    operation.controller.abort();
    publish(agentId, {phase: "cancelling", speedBytesPerSec: 0, detail: "正在停止下载并保留断点缓存"});
    const toKill = new Set([...(operation.children || []), ...(operation.child ? [operation.child] : [])]);
    for (const child of toKill) signal(child);
    setTimeout(() => {
      for (const child of toKill) {
        if (child && child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
      }
    }, 2000).unref();
    return {ok: true, cancelled: true};
  }

  async function restore({agentId}) {
    const id = assertId(agentId);
    if (!bundled(id).bundled) throw new Error("当前安装包未预装此 Agent");
    if (operation || installationReserved) throw new Error("请先结束当前更新任务");
    installationReserved = true;
    try {
      const running = await initialize();
      await checks.get(id);
      const root = path.dirname(activeFile(id));
      try { if (await fs.realpath(root) !== root) throw new Error("CLI 更新目录不能是符号链接"); }
      catch (error) { if (error.code !== "ENOENT") throw error; }
      await fs.rm(activeFile(id), {force: true});
      return {update: publish(id, {phase: "completed", installedVersion: cliComponents.engines[id], bundled: true, canRestore: false,
        pendingRestart: !running.get(id).bundled, updateAvailable: false, error: null})};
    } finally { installationReserved = false; }
  }

  async function markApplied(id) {
    const valid = assertId(id);
    const running = await initialize();
    const resolved = await resolveCliInstallation(valid);
    if (!resolved.version || resolved.warning) throw new Error(resolved.warning || "请先安装 Agent");
    running.set(valid, resolved);
    return publish(valid, {
      currentVersion: resolved.version,
      installedVersion: resolved.version,
      bundled: resolved.bundled,
      canRestore: bundled(valid).bundled && (!resolved.bundled || Boolean(resolved.warning)),
      pendingRestart: false,
      error: resolved.warning || null,
    });
  }

  function close() {
    closed = true;
    if (operation) { operation.cancelled = true; operation.controller?.abort(); }
    for (const child of children) signal(child);
    setTimeout(() => {
      for (const child of children) if (child.exitCode === null && child.signalCode === null) child.kill("SIGKILL");
    }, 2000).unref();
  }
  return {check, status, install, cancel, restore, markApplied, close};
}
