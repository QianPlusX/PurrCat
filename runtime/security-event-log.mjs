// PurrCat 防篡改哈希链安全事件日志（SEL，零第三方依赖）：
// - 独立信任根 ~/.galiais/trust/sel_hmac.key（目录 0700、文件 0600、拒绝符号链接、暂存 wx+link 原子创建、严格 >= 32 字节校验）；
// - 规范排序 JSON 的 HMAC-SHA256 链式签名（prev_hash 从 64 个 0 创世哈希起链，entry_hash 覆写全记录）；
// - 基于 Node 22 内置 node:sqlite DatabaseSync (BEGIN IMMEDIATE) 跨进程串行化与 (dev, ino, size) 尾态校验；
// - 超额安全轮转至 <logDir>/security_events.d/security_events.<ts>.jsonl（保留 10 段，独立创世链，新文件以 sel_rotation 开头）；
// - 自动通过 credential-redactor 对 resources / error / metadata 及其他字符串字段先脱敏后截断；
// - 流式 O_NOFOLLOW + fstat().isFile() 验真（拒绝符号链接与 FIFO）与从尾部逆向分块读取 recent()。

import crypto from "node:crypto";
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {createInterface} from "node:readline";
import {redactAndClip, redactDeep} from "./credential-redactor.mjs";

export const GENESIS_HASH = "0".repeat(64);
export const DEFAULT_MAX_FILE_BYTES = 5 * 1024 * 1024;
export const DEFAULT_MAX_ROTATED_FILES = 10;
export const MIN_HMAC_KEY_BYTES = 32;

const HEX64_RE = /^[0-9a-f]{64}$/i;
const LOCK_WAIT_TIMEOUT_MS = 20_000;
const O_NOFOLLOW = fs.constants.O_NOFOLLOW || 0;
const O_NONBLOCK = fs.constants.O_NONBLOCK || 0;

/** SEL HMAC 密钥长度不足 32 字节时抛出的显式安全异常。 */
export class SelHmacKeyTooShortError extends Error {
  constructor(actualBytes, keyPath = "") {
    super(`SEL HMAC 密钥长度不足：需要至少 ${MIN_HMAC_KEY_BYTES} 字节，实际 ${actualBytes} 字节${keyPath ? `（${keyPath}）` : ""}`);
    this.name = "SelHmacKeyTooShortError";
    this.code = "SEL_HMAC_KEY_TOO_SHORT";
    this.actualBytes = actualBytes;
    this.minBytes = MIN_HMAC_KEY_BYTES;
    this.keyPath = keyPath;
  }
}

function canonicalizeValue(value) {
  if (Array.isArray(value)) return value.map(canonicalizeValue);
  if (value && typeof value === "object") {
    const out = {};
    for (const k of Object.keys(value).sort()) {
      const v = value[k];
      if (v !== undefined) out[k] = canonicalizeValue(v);
    }
    return out;
  }
  return value;
}

/** 确定性按键排序的规范 JSON 序列化（HMAC-SHA256 签名与验签共用）。 */
export function canonicalSortedJson(value) {
  return JSON.stringify(canonicalizeValue(value));
}

function computeEntryHmac(keyBuf, recordWithoutEntryHash) {
  return crypto
    .createHmac("sha256", keyBuf)
    .update(canonicalSortedJson(recordWithoutEntryHash), "utf8")
    .digest("hex");
}

function parseTimestampMs(raw) {
  if (raw === undefined || raw === null || raw === "") return null;
  if (typeof raw === "number") return Number.isFinite(raw) ? raw : null;
  if (raw instanceof Date) return Number.isFinite(raw.getTime()) ? raw.getTime() : null;
  const asNum = Number(raw);
  if (Number.isFinite(asNum) && /^\d+(?:\.\d+)?$/.test(String(raw).trim())) return asNum;
  const parsed = Date.parse(String(raw));
  return Number.isFinite(parsed) ? parsed : null;
}

async function assertSafeDirectory(dirPath, {create = false, mode = 0o700} = {}) {
  const resolved = path.resolve(dirPath);
  if (create) {
    await fsp.mkdir(resolved, {recursive: true, mode});
  }
  const st = await fsp.lstat(resolved);
  if (st.isSymbolicLink()) {
    throw new Error(`安全事件日志拒绝使用符号链接目录：${resolved}`);
  }
  if (!st.isDirectory()) {
    throw new Error(`安全事件日志目标路径不是目录：${resolved}`);
  }
  if (create && process.platform !== "win32") {
    try { await fsp.chmod(resolved, mode); } catch {}
  }
  return resolved;
}

async function openRegularFileNoFollow(filePath) {
  const flags = fs.constants.O_RDONLY | O_NOFOLLOW | O_NONBLOCK;
  let fh;
  try {
    fh = await fsp.open(filePath, flags);
  } catch (err) {
    if (err?.code === "ELOOP") {
      throw Object.assign(new Error(`拒绝通过符号链接访问安全文件：${filePath}`), {code: "ELOOP"});
    }
    throw err;
  }
  try {
    const st = await fh.stat();
    if (!st.isFile()) {
      throw Object.assign(new Error(`拒绝访问非普通文件（可能为 FIFO/设备/目录）：${filePath}`), {code: "ENOTREG"});
    }
    return {fh, stat: st};
  } catch (err) {
    await fh.close().catch(() => {});
    throw err;
  }
}

function sanitizeEventFields(rawEvent) {
  const src = rawEvent && typeof rawEvent === "object" && !Array.isArray(rawEvent) ? rawEvent : {};
  const clean = {};
  for (const [k, v] of Object.entries(src)) {
    if (k === "prev_hash" || k === "entry_hash" || v === undefined) continue;
    if (k === "error") {
      clean.error = typeof v === "string"
        ? redactAndClip(v, 500)
        : (v && typeof v === "object" ? redactDeep(v, {maxStringLen: 500}) : v);
    } else if (k === "resources") {
      clean.resources = typeof v === "string"
        ? redactAndClip(v, 500)
        : (v && typeof v === "object" ? redactDeep(v, {maxStringLen: 500}) : v);
    } else if (k === "metadata") {
      clean.metadata = typeof v === "string"
        ? redactAndClip(v, 500)
        : (v && typeof v === "object" ? redactDeep(v, {maxStringLen: 500}) : v);
    } else if (typeof v === "string") {
      clean[k] = redactAndClip(v, 500);
    } else if (v && typeof v === "object") {
      clean[k] = redactDeep(v);
    } else {
      clean[k] = v;
    }
  }
  if (typeof clean.ts !== "number" || !Number.isFinite(clean.ts)) {
    clean.ts = Date.now();
  }
  if (typeof clean.event_type !== "string" || !clean.event_type.trim()) {
    clean.event_type = typeof clean.action === "string" && clean.action.trim()
      ? clean.action.trim()
      : "security_event";
  }
  return clean;
}

/**
 * 哈希链安全事件日志（Security Event Log）。
 * 每次追加均在独立信任根 HMAC 密钥签名与跨进程 SQLite 排他锁下完成。
 */
export class SecurityEventLog {
  constructor({
    homeDir = "",
    logDir = "",
    logFile = "",
    trustDir = "",
    keyPath = "",
    lockDbPath = "",
    maxFileBytes = DEFAULT_MAX_FILE_BYTES,
    maxRotatedFiles = DEFAULT_MAX_ROTATED_FILES,
  } = {}) {
    const resolvedHome = path.resolve(homeDir || process.env.HOME || os.homedir());
    const resolvedLogFile = logFile
      ? path.resolve(logFile)
      : path.join(logDir ? path.resolve(logDir) : path.join(resolvedHome, ".galiais", "security"), "security_events.jsonl");
    this.logFile = resolvedLogFile;
    this.logDir = logDir ? path.resolve(logDir) : path.dirname(resolvedLogFile);
    this.rotatedDir = path.join(this.logDir, "security_events.d");
    this.trustDir = trustDir ? path.resolve(trustDir) : path.join(resolvedHome, ".galiais", "trust");
    this.keyPath = keyPath ? path.resolve(keyPath) : path.join(this.trustDir, "sel_hmac.key");
    this.lockDbPath = lockDbPath ? path.resolve(lockDbPath) : path.join(this.trustDir, "sel-lock.sqlite");
    this.maxFileBytes = Math.max(256, Number(maxFileBytes) || DEFAULT_MAX_FILE_BYTES);
    this.maxRotatedFiles = Math.max(1, Math.floor(Number(maxRotatedFiles) || DEFAULT_MAX_ROTATED_FILES));
    this._queue = Promise.resolve();
    this._tailState = null; // { dev, ino, size, lastHash }
  }

  async _readKeyIfExists() {
    await assertSafeDirectory(path.dirname(this.keyPath), {create: false});
    const {fh, stat} = await openRegularFileNoFollow(this.keyPath);
    try {
      if (stat.size < MIN_HMAC_KEY_BYTES) {
        throw new SelHmacKeyTooShortError(stat.size, this.keyPath);
      }
      const buf = await fh.readFile();
      if (buf.length < MIN_HMAC_KEY_BYTES) {
        throw new SelHmacKeyTooShortError(buf.length, this.keyPath);
      }
      return buf;
    } finally {
      await fh.close().catch(() => {});
    }
  }

  async _ensureKey() {
    await assertSafeDirectory(path.dirname(this.keyPath), {create: true, mode: 0o700});
    try {
      return await this._readKeyIfExists();
    } catch (err) {
      if (err?.code !== "ENOENT") throw err;
    }

    const key = crypto.randomBytes(MIN_HMAC_KEY_BYTES);
    const stagePath = `${this.keyPath}.stage.${process.pid}.${crypto.randomUUID()}`;
    try {
      await fsp.writeFile(stagePath, key, {mode: 0o600, flag: "wx"});
      if (process.platform !== "win32") {
        try { await fsp.chmod(stagePath, 0o600); } catch {}
      }
      try {
        await fsp.link(stagePath, this.keyPath);
      } catch (linkErr) {
        if (linkErr?.code === "EEXIST") {
          return await this._readKeyIfExists();
        }
        if (linkErr?.code === "EXDEV" || linkErr?.code === "EPERM" || linkErr?.code === "ENOSYS") {
          try {
            await fsp.writeFile(this.keyPath, key, {mode: 0o600, flag: "wx"});
          } catch (wxErr) {
            if (wxErr?.code === "EEXIST") return await this._readKeyIfExists();
            throw wxErr;
          }
        } else {
          throw linkErr;
        }
      }
      if (process.platform !== "win32") {
        try { await fsp.chmod(this.keyPath, 0o600); } catch {}
      }
      return key;
    } finally {
      await fsp.unlink(stagePath).catch(() => {});
    }
  }

  async _withCrossProcessLock(fn) {
    await assertSafeDirectory(path.dirname(this.lockDbPath), {create: true, mode: 0o700});
    const lockStat = await fsp.lstat(this.lockDbPath).catch(err => {
      if (err?.code === "ENOENT") return null;
      throw err;
    });
    if (lockStat?.isSymbolicLink()) {
      throw new Error(`安全事件日志锁文件不可为符号链接：${this.lockDbPath}`);
    }
    const {DatabaseSync} = await import("node:sqlite");
    const db = new DatabaseSync(this.lockDbPath);
    if (process.platform !== "win32") {
      try { await fsp.chmod(this.lockDbPath, 0o600); } catch {}
    }
    try {
      db.exec("PRAGMA busy_timeout = 5000");
      const deadline = Date.now() + LOCK_WAIT_TIMEOUT_MS;
      for (;;) {
        try {
          db.exec("BEGIN IMMEDIATE");
          break;
        } catch (err) {
          const busy = err?.errcode === 5 || err?.errcode === 6 || /database is locked|busy/i.test(String(err?.message || ""));
          if (!busy || Date.now() >= deadline) throw err;
          await new Promise(resolve => setTimeout(resolve, 40 + Math.random() * 80));
        }
      }
      return await fn();
    } finally {
      try { db.exec("COMMIT"); } catch { try { db.exec("ROLLBACK"); } catch {} }
      db.close();
    }
  }

  async _readLastEntryHashFromDisk(filePath, fileSize) {
    const {fh} = await openRegularFileNoFollow(filePath);
    try {
      let end = fileSize;
      const chunkSize = 32 * 1024;
      let tailBuf = Buffer.alloc(0);
      while (end > 0) {
        const start = Math.max(0, end - chunkSize);
        const len = end - start;
        const buf = Buffer.allocUnsafe(len);
        const {bytesRead} = await fh.read(buf, 0, len, start);
        const slice = buf.subarray(0, bytesRead);
        tailBuf = Buffer.concat([slice, tailBuf]);
        const text = tailBuf.toString("utf8");
        const lines = text.split("\n");
        for (let i = lines.length - 1; i >= (start > 0 ? 1 : 0); i--) {
          const candidate = lines[i].replace(/\r$/, "").trim();
          if (!candidate) continue;
          const parsed = JSON.parse(candidate);
          if (typeof parsed?.entry_hash === "string" && HEX64_RE.test(parsed.entry_hash)) {
            return parsed.entry_hash;
          }
          throw new Error("安全事件日志尾行缺少有效 entry_hash");
        }
        end = start;
      }
      return GENESIS_HASH;
    } finally {
      await fh.close().catch(() => {});
    }
  }

  async _resolveLiveTailHash() {
    let st;
    try {
      st = await fsp.lstat(this.logFile, {bigint: true});
    } catch (err) {
      if (err?.code === "ENOENT") {
        this._tailState = null;
        return {prevHash: GENESIS_HASH, size: 0, stat: null};
      }
      throw err;
    }
    if (st.isSymbolicLink()) {
      throw new Error(`安全事件日志文件不可为符号链接：${this.logFile}`);
    }
    if (!st.isFile()) {
      throw new Error(`安全事件日志目标不是普通文件：${this.logFile}`);
    }
    const sizeNum = Number(st.size);
    if (sizeNum === 0) {
      this._tailState = {dev: st.dev, ino: st.ino, size: st.size, lastHash: GENESIS_HASH};
      return {prevHash: GENESIS_HASH, size: 0, stat: st};
    }
    if (
      this._tailState
      && this._tailState.dev === st.dev
      && this._tailState.ino === st.ino
      && this._tailState.size === st.size
      && HEX64_RE.test(this._tailState.lastHash)
    ) {
      return {prevHash: this._tailState.lastHash, size: sizeNum, stat: st};
    }
    const lastHash = await this._readLastEntryHashFromDisk(this.logFile, sizeNum);
    this._tailState = {dev: st.dev, ino: st.ino, size: st.size, lastHash};
    return {prevHash: lastHash, size: sizeNum, stat: st};
  }

  async _appendSignedLine(recordWithoutHash, keyBuf) {
    const entryHash = computeEntryHmac(keyBuf, recordWithoutHash);
    const fullRecord = {...recordWithoutHash, entry_hash: entryHash};
    const line = canonicalSortedJson(fullRecord) + "\n";
    const flags = fs.constants.O_WRONLY | fs.constants.O_APPEND | fs.constants.O_CREAT | O_NOFOLLOW;
    const fh = await fsp.open(this.logFile, flags, 0o600);
    try {
      const preStat = await fh.stat();
      if (!preStat.isFile()) {
        throw new Error(`拒绝写入非普通安全事件日志文件：${this.logFile}`);
      }
      await fh.writeFile(line, "utf8");
      const postStat = await fh.stat({bigint: true});
      this._tailState = {dev: postStat.dev, ino: postStat.ino, size: postStat.size, lastHash: entryHash};
    } finally {
      await fh.close().catch(() => {});
    }
    if (process.platform !== "win32") {
      try { await fsp.chmod(this.logFile, 0o600); } catch {}
    }
    return fullRecord;
  }

  async _rotateLiveFile(closedSize, keyBuf) {
    await assertSafeDirectory(this.rotatedDir, {create: true, mode: 0o700});
    const ts = Date.now();
    let seq = 0;
    let segmentName = `security_events.${ts}.jsonl`;
    let dstPath = path.join(this.rotatedDir, segmentName);
    while (await fsp.lstat(dstPath).then(() => true, () => false)) {
      seq++;
      segmentName = `security_events.${ts}-${seq}.jsonl`;
      dstPath = path.join(this.rotatedDir, segmentName);
    }
    await fsp.rename(this.logFile, dstPath);
    this._tailState = null;

    // 仅保留最新 maxRotatedFiles 个历史分段
    try {
      const entries = await fsp.readdir(this.rotatedDir);
      const segments = entries.filter(name => /^security_events\..+\.jsonl$/.test(name));
      if (segments.length > this.maxRotatedFiles) {
        const withStats = await Promise.all(
          segments.map(async name => {
            const full = path.join(this.rotatedDir, name);
            const st = await fsp.lstat(full).catch(() => null);
            return {name, full, mtimeMs: st?.mtimeMs || 0};
          }),
        );
        withStats.sort((a, b) => (b.mtimeMs - a.mtimeMs) || b.name.localeCompare(a.name));
        for (const stale of withStats.slice(this.maxRotatedFiles)) {
          await fsp.unlink(stale.full).catch(() => {});
        }
      }
    } catch {}

    // 新活动文件以独立创世链启动：记录关闭段名称与字节数，绝不包含旧段末条 entry_hash
    const rotationRecord = {
      ts: Date.now(),
      event_type: "sel_rotation",
      prev_hash: GENESIS_HASH,
      metadata: {
        closed_segment: segmentName,
        closed_bytes: closedSize,
      },
    };
    return await this._appendSignedLine(rotationRecord, keyBuf);
  }

  /** 追加一条已脱敏并经 HMAC-SHA256 链式签名的安全事件。 */
  async append(event) {
    const run = this._queue.then(() => this._appendInternal(event));
    this._queue = run.then(() => {}, () => {});
    return await run;
  }

  async _appendInternal(event) {
    await assertSafeDirectory(this.logDir, {create: true, mode: 0o700});
    return await this._withCrossProcessLock(async () => {
      const keyBuf = await this._ensureKey();
      const sanitized = sanitizeEventFields(event);
      let {prevHash, size} = await this._resolveLiveTailHash();
      const estimatedLineBytes = Buffer.byteLength(canonicalSortedJson({...sanitized, prev_hash: prevHash, entry_hash: GENESIS_HASH}) + "\n", "utf8");
      if (size > 0 && (size >= this.maxFileBytes || size + estimatedLineBytes > this.maxFileBytes)) {
        const rotRec = await this._rotateLiveFile(size, keyBuf);
        prevHash = rotRec.entry_hash;
      }
      const recordWithoutHash = {...sanitized, prev_hash: prevHash};
      return await this._appendSignedLine(recordWithoutHash, keyBuf);
    });
  }

  /** 流式逐行校验安全事件日志的哈希链连续性与 HMAC-SHA256 签名完整性。 */
  async verifyIntegrity(filePath = this.logFile) {
    const target = path.resolve(filePath);
    const result = {
      verified: true,
      total: 0,
      valid: 0,
      tampered: 0,
      chainBreaks: 0,
      hmacMismatches: 0,
      errors: [],
    };

    let fh;
    try {
      const opened = await openRegularFileNoFollow(target);
      fh = opened.fh;
    } catch (err) {
      if (err?.code === "ENOENT") return result;
      result.verified = false;
      result.errors.push({
        line: 0,
        reason: err?.code === "ELOOP" ? "symlink_refused" : (err?.code === "ENOTREG" ? "non_regular_file_refused" : (err?.message || String(err))),
      });
      return result;
    }

    let keyBuf = null;
    let keyMissingError = null;
    try {
      keyBuf = await this._readKeyIfExists();
    } catch (err) {
      if (err instanceof SelHmacKeyTooShortError) {
        await fh.close().catch(() => {});
        throw err;
      }
      keyMissingError = err;
    }

    try {
      let expectedPrevHash = GENESIS_HASH;
      let lineNo = 0;
      const stream = fs.createReadStream(null, {fd: fh.fd, autoClose: false, highWaterMark: 64 * 1024, encoding: "utf8"});
      const rl = createInterface({input: stream, crlfDelay: Infinity});
      for await (const rawLine of rl) {
        lineNo++;
        const trimmed = rawLine.trim();
        if (!trimmed) continue;
        result.total++;

        if (!keyBuf) {
          result.tampered++;
          result.hmacMismatches++;
          result.errors.push({line: lineNo, reason: `hmac_key_unavailable: ${keyMissingError?.message || "missing"}`});
          continue;
        }

        let parsed;
        try {
          parsed = JSON.parse(trimmed);
        } catch {
          result.tampered++;
          result.errors.push({line: lineNo, reason: "invalid_json"});
          continue;
        }
        if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) {
          result.tampered++;
          result.errors.push({line: lineNo, reason: "invalid_record"});
          continue;
        }

        const actualHash = typeof parsed.entry_hash === "string" ? parsed.entry_hash : "";
        const prevHash = typeof parsed.prev_hash === "string" ? parsed.prev_hash : "";
        const {entry_hash: _ignored, ...withoutHash} = parsed;

        const chainOk = prevHash === expectedPrevHash;
        let hmacOk = false;
        if (HEX64_RE.test(actualHash)) {
          const expectedHash = computeEntryHmac(keyBuf, withoutHash);
          const a = Buffer.from(actualHash, "hex");
          const b = Buffer.from(expectedHash, "hex");
          hmacOk = a.length === b.length && crypto.timingSafeEqual(a, b);
        }

        if (!chainOk) result.chainBreaks++;
        if (!hmacOk) result.hmacMismatches++;
        if (chainOk && hmacOk) {
          result.valid++;
        } else {
          result.tampered++;
          const reasons = [];
          if (!chainOk) reasons.push("chain_break");
          if (!hmacOk) reasons.push("hmac_mismatch");
          result.errors.push({line: lineNo, reason: reasons.join("+")});
        }
        if (HEX64_RE.test(actualHash)) {
          expectedPrevHash = actualHash;
        }
      }
      result.verified = result.tampered === 0 && result.chainBreaks === 0 && result.hmacMismatches === 0 && result.errors.length === 0;
      return result;
    } finally {
      await fh.close().catch(() => {});
    }
  }

  /** 从日志文件尾部逆向分块读取最近事件（按时间倒序返回，支持 limit / since / until 过滤）。 */
  async recent({limit = 50, since, until} = {}) {
    const cap = Math.max(1, Math.min(2000, Math.floor(Number(limit) || 50)));
    const sinceMs = parseTimestampMs(since);
    const untilMs = parseTimestampMs(until);

    let fh;
    let fileSize;
    try {
      const opened = await openRegularFileNoFollow(this.logFile);
      fh = opened.fh;
      fileSize = opened.stat.size;
    } catch (err) {
      if (err?.code === "ENOENT") return [];
      throw err;
    }

    try {
      if (fileSize === 0) return [];
      const results = [];
      const chunkSize = 32 * 1024;
      let pos = fileSize;
      let carryBuf = Buffer.alloc(0);
      let stop = false;

      const processLine = rawLine => {
        const trimmed = rawLine.replace(/\r$/, "").trim();
        if (!trimmed) return;
        let parsed;
        try { parsed = JSON.parse(trimmed); } catch { return; }
        if (!parsed || typeof parsed !== "object") return;
        const ts = typeof parsed.ts === "number" ? parsed.ts : parseTimestampMs(parsed.ts);
        if (untilMs !== null && ts !== null && ts > untilMs) return;
        if (sinceMs !== null && ts !== null && ts < sinceMs) {
          if (ts < sinceMs - 60_000) stop = true;
          return;
        }
        results.push(parsed);
        if (results.length >= cap) stop = true;
      };

      while (pos > 0 && !stop) {
        const start = Math.max(0, pos - chunkSize);
        const len = pos - start;
        const buf = Buffer.allocUnsafe(len);
        const {bytesRead} = await fh.read(buf, 0, len, start);
        if (bytesRead <= 0) break;
        const combined = carryBuf.length > 0
          ? Buffer.concat([buf.subarray(0, bytesRead), carryBuf])
          : buf.subarray(0, bytesRead);

        let lineEnd = combined.length;
        for (let i = combined.length - 1; i >= 0 && !stop; i--) {
          if (combined[i] === 0x0a) {
            if (i + 1 < lineEnd) {
              processLine(combined.subarray(i + 1, lineEnd).toString("utf8"));
            }
            lineEnd = i;
          }
        }
        carryBuf = Buffer.from(combined.subarray(0, lineEnd));
        pos = start;
      }

      if (!stop && carryBuf.length > 0) {
        processLine(carryBuf.toString("utf8"));
      }
      return results;
    } finally {
      await fh.close().catch(() => {});
    }
  }

  async listRotatedSegments() {
    let entries;
    try {
      entries = await fsp.readdir(this.rotatedDir);
    } catch {
      return [];
    }
    return entries
      .filter(name => /^security_events\..+\.jsonl$/.test(name))
      .sort((a, b) => b.localeCompare(a))
      .map(name => path.join(this.rotatedDir, name));
  }
}

export async function appendSecurityEvent(event, opts = {}) {
  const sel = new SecurityEventLog(opts);
  return await sel.append(event);
}

export async function verifySecurityEventLog(opts = {}) {
  const sel = new SecurityEventLog(opts);
  return await sel.verifyIntegrity(opts.filePath || sel.logFile);
}

export async function readRecentSecurityEvents(opts = {}) {
  const sel = new SecurityEventLog(opts);
  return await sel.recent(opts);
}
