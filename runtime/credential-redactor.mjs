import fsSync from "node:fs";
import path from "node:path";

// PurrCat 统一凭据脱敏引擎（零第三方依赖）：
// - 单次快速门控 mightContainCredential() 保证严格超集不变式（门控返回 false 时 redactCredentials 绝不修改文本）；
// - 仅遮罩凭据值以保持 JSON / HTTP / URI / 日志可解析；
// - 保留安全标识符（孤立 AKIA/ASIA/AROA/AIDA 与 40/64 位 Git SHA），同时识别 300 字符窗口内与 AKIA/ASIA 配对的 40 位 AWS Secret；
// - 支持完整/截断 PEM（含 RFC 1421 Proc-Type/DEK-Info 头）、3 段 JWS / 5 段 JWE、可选 Pass 2 Base64 解码扫描、redactAndClip 与循环安全的 redactDeep。

export const CREDENTIAL_REDACTION_TAGS = Object.freeze({
  DIRECT: "[REDACTED: credential]",
  ENCODED: "[REDACTED: encoded credential]",
});

export const CREDENTIAL_MIN_LEN = 16;

const DIRECT_TAG = CREDENTIAL_REDACTION_TAGS.DIRECT;
const ENCODED_TAG = CREDENTIAL_REDACTION_TAGS.ENCODED;

// 单次组合快速门控正则（严格区分大小写的 25+ 字面量 + 锚定子形态 + Unicode 安全 Authorization）
const CREDENTIAL_GATE_RE = new RegExp(
  [
    "AKIA",
    "ASIA",
    "AccessKey",
    "aws_secret_access_key",
    "AWS_SECRET_ACCESS_KEY",
    "aws_session_token",
    "AWS_SESSION_TOKEN",
    "aws_access_key_id",
    "AWS_ACCESS_KEY_ID",
    "SessionToken",
    "sessionToken",
    "PRIVATE KEY-----",
    "xox",
    "xapp-",
    "github_pat_",
    "glpat-",
    "k_live_",
    "k_test_",
    "SG\\.",
    "sk-proj-",
    "sk-ant-",
    "sk-svcacct-",
    "sk-admin-",
    "T3BlbkFJ",
    "npm_",
    "pypi-",
    "_v1_",
    "GOCSPX-",
    "AIza",
    "hf_",
    "dckr_pat_",
    "eyJ",
    "gh[opsur]_",
    "sk-[A-Za-z0-9]{48}",
    "[0-9]{6,}:[A-Za-z0-9_-]{30}",
    "[MNO][A-Za-z0-9_-]{22,30}\\.",
    "://[^\\s:/@]*:[^\\s/]+@",
    "[Aa][Uu][Tt][Hh][Oo][Rr][Ii\\u0130\\u0131][Zz][Aa][Tt][Ii\\u0130\\u0131][Oo][Nn]",
  ].join("|"),
);

// RFC 7519 与 jwt.io 官方文档示例令牌（公开测试样本，避免误伤文档与单元测试）
const KNOWN_EXAMPLE_JWTS = Object.freeze(new Set([
  "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIiwiaWF0IjoxNTE2MjM5MDIyfQ.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c",
  "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIiwibmFtZSI6IkpvaG4gRG9lIiwiYWRtaW4iOnRydWV9.TJVA95OrM7E2cBab30RMHrHDcEfxjoYZgeFONFh7HgQ",
  "eyJ0eXAiOiJKV1QiLA0KICJhbGciOiJIUzI1NiJ9.eyJpc3MiOiJqb2UiLA0KICJleHAiOjEzMDA4MTkzODAsDQogImh0dHA6Ly9leGFtcGxlLmNvbS9pc19yb290Ijp0cnVlfQ.dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk",
]));

// PEM 私钥块（完整 + 截断，支持 RFC 1421 Proc-Type / DEK-Info 头与单空行，兼容真实换行与 JSON 转义 \n）
const PEM_FULL_RE = /-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[ \t]*(?:\r?\n)+(?:(?:Proc-Type|DEK-Info):[^\r\n]*(?:\r?\n)+)*(?:\r?\n)?[\s\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----/g;
const PEM_FULL_ESCAPED_RE = /-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----(?:\\r?\\n)+(?:(?:Proc-Type|DEK-Info):[^"\r\n\\]*(?:\\r?\\n)+)*(?:\\r?\\n)?[^"\r\n]*?-----END [A-Z0-9 ]*PRIVATE KEY-----/g;
const PEM_TRUNCATED_RE = /-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[ \t]*(?:\r?\n)(?:(?:Proc-Type|DEK-Info):[^\r\n]*(?:\r?\n))*(?:\r?\n)?[A-Za-z0-9+/=]{16,}[ \t]*(?=$|\r?\n|["'…]|\.\.\.)(?:(?:\r?\n)[A-Za-z0-9+/=]{1,}[ \t]*(?=$|\r?\n|["'…]|\.\.\.))*/g;
const PEM_TRUNCATED_ESCAPED_RE = /-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----(?:\\r?\\n)(?:(?:Proc-Type|DEK-Info):[^"\r\n\\]*(?:\\r?\\n))*(?:\\r?\\n)?[A-Za-z0-9+/=]{16,}(?:(?:\\r?\\n)[A-Za-z0-9+/=]{1,})*/g;

// AWS Secret / Session 键值（仅遮罩值，保留键名与引号）
const AWS_SECRET_KV_QUOTED_RE = /(["']?\b(?:aws_secret_access_key|AWS_SECRET_ACCESS_KEY|aws_session_token|AWS_SESSION_TOKEN|[A-Za-z0-9_]*SecretAccessKey|secretAccessKey|[A-Za-z0-9_]*SessionToken|sessionToken)\b["']?\s*[:=]\s*)(["'])([^"'\r\n]+)(\2)/g;
const AWS_SECRET_KV_UNQUOTED_RE = /(\b(?:aws_secret_access_key|AWS_SECRET_ACCESS_KEY|aws_session_token|AWS_SESSION_TOKEN|[A-Za-z0-9_]*SecretAccessKey|secretAccessKey|[A-Za-z0-9_]*SessionToken|sessionToken)\b\s*[:=]\s*)([^\s"',;}\]\r\n]+)/g;
const AWS_ACCESS_KEY_ID_QUOTED_RE = /(["']?\b(?:aws_access_key_id|AWS_ACCESS_KEY_ID|[A-Za-z0-9_]*AccessKeyId)\b["']?\s*[:=]\s*)(["'])([^"'\r\n]+)(\2)/g;
const AWS_ACCESS_KEY_ID_UNQUOTED_RE = /(\b(?:aws_access_key_id|AWS_ACCESS_KEY_ID|[A-Za-z0-9_]*AccessKeyId)\b\s*[:=]\s*)([^\s"',;}\]\r\n]+)/g;

// Unicode 安全 Authorization 头（兼容土耳其语 İ / ı）
const AUTH_NAME = "(?:[Pp][Rr][Oo][Xx][Yy]-)?[Aa][Uu][Tt][Hh][Oo][Rr][Ii\\u0130\\u0131][Zz][Aa][Tt][Ii\\u0130\\u0131][Oo][Nn]";
const AUTH_SCHEME = "(?:[Bb][Ee][Aa][Rr][Ee][Rr]|[Bb][Aa][Ss][Ii][Cc]|[Tt][Oo][Kk][Ee][Nn]|[Dd][Ii][Gg][Ee][Ss][Tt]|[Aa][Pp][Ii][Kk][Ee][Yy]|[Bb][Oo][Tt]|[Oo][Aa][Uu][Tt][Hh]|[Dd][Pp][Oo][Pp]|[Nn][Ee][Gg][Oo][Tt][Ii][Aa][Tt][Ee]|[Nn][Tt][Ll][Mm]|[Aa][Ww][Ss]4-[Hh][Mm][Aa][Cc]-[Ss][Hh][Aa]256)";
const AUTH_QUOTED_RE = new RegExp(`(${AUTH_NAME}["']?\\s*[:=]\\s*)(["'])((?:${AUTH_SCHEME}\\s+)?)([^"'\\r\\n]+)(\\2)`, "g");
const AUTH_AWS4_UNQUOTED_RE = new RegExp(`(${AUTH_NAME}\\s*[:=]\\s*[Aa][Ww][Ss]4-[Hh][Mm][Aa][Cc]-[Ss][Hh][Aa]256\\s+)([^"'\\r\\n]+)`, "g");
const AUTH_UNQUOTED_RE = new RegExp(`(${AUTH_NAME}\\s*[:=]\\s*)((?:${AUTH_SCHEME}\\s+)?)([^\\s"',;}\\]\\r\\n]+)`, "g");

// URI 凭据 scheme://user:pass@host（允许密码内含 @，禁止跨 / 与空白）
const URI_CRED_RE = /([a-zA-Z][a-zA-Z0-9+.-]*:\/\/[^\s:/@"'<>]*:)([^\s/"'<>]+)(@)/g;

// JWT（先匹配 5 段 JWE，允许空第 2 段 header..iv.ct.tag；再匹配 3 段 JWS）
const JWE_RE = /\b(eyJ[A-Za-z0-9_-]{8,})\.([A-Za-z0-9_-]*)\.([A-Za-z0-9_-]{4,})\.([A-Za-z0-9_-]{4,})\.([A-Za-z0-9_-]{4,})\b/g;
const JWS_RE = /\b(eyJ[A-Za-z0-9_-]{8,})\.([A-Za-z0-9_-]{4,})\.([A-Za-z0-9_-]{8,})\b/g;

// 主流服务商令牌规则
const PROVIDER_TOKEN_PATTERNS = [
  /\bgithub_pat_[A-Za-z0-9_]{22,255}\b/g,
  /\bgh[opsur]_[A-Za-z0-9_]{36,255}\b/g,
  /\bglpat-[A-Za-z0-9_-]{20,}\b/g,
  /\bxox[baprs]-[A-Za-z0-9-]{10,}\b/g,
  /\bxapp-\d+-[A-Za-z0-9]+-\d+-[A-Za-z0-9]+\b/g,
  /\b(?:s|r)k_(?:live|test)_[A-Za-z0-9]{16,}\b/g,
  /\bsk-ant-[A-Za-z0-9_-]{20,}\b/g,
  /\bsk-(?:proj|svcacct|admin)-[A-Za-z0-9_-]{20,}\b/g,
  /\bsk-[A-Za-z0-9]{20,}T3BlbkFJ[A-Za-z0-9]{20,}\b/g,
  /\bsk-[A-Za-z0-9]{48}\b/g,
  /\bSG\.[A-Za-z0-9_-]{16,}\.[A-Za-z0-9_-]{16,}\b/g,
  /\bnpm_[A-Za-z0-9]{30,}\b/g,
  /\bpypi-[A-Za-z0-9_-]{30,}\b/g,
  /\bdo[por]_v1_[A-Za-z0-9]{40,}\b/g,
  /\bGOCSPX-[A-Za-z0-9_-]{20,}\b/g,
  /\bAIza[0-9A-Za-z_-]{35}\b/g,
  /\bhf_[A-Za-z0-9]{20,}\b/g,
  /\bdckr_pat_[A-Za-z0-9_-]{20,}\b/g,
  /\b[MNO][A-Za-z0-9_-]{22,30}\.[A-Za-z0-9_-]{6}\.[A-Za-z0-9_-]{27,40}\b/g,
  /\b[0-9]{6,12}:[A-Za-z0-9_-]{30,50}\b/g,
];

const AWS_KEY_ID_RE = /(?<![A-Za-z0-9])(?:AKIA|ASIA)[A-Z0-9]{16}(?![A-Za-z0-9])/g;
const AWS_SECRET_CANDIDATE_RE = /(?<![A-Za-z0-9/+])[A-Za-z0-9/+]{38,40}={0,2}(?![A-Za-z0-9/+=])/g;
const HEX_40_OR_64_RE = /^(?:[0-9a-fA-F]{40}|[0-9a-fA-F]{64})$/;
const BASE64_BLOB_RE = /(?<![A-Za-z0-9+/_-])[A-Za-z0-9+/_-]{22,}={0,2}(?![A-Za-z0-9+/=_-])/g;

function isAlreadyRedactedValue(val) {
  const trimmed = String(val || "").trim();
  return trimmed === DIRECT_TAG || trimmed === ENCODED_TAG || trimmed.startsWith("[REDACTED:");
}

/** 校验 Base64URL 段是否为合法 JWT/JWE JSON 头对象（必须包含 alg，JWE 还须包含 enc）。 */
export function isJwtHeader(segment, isJwe = false) {
  if (typeof segment !== "string" || segment.length < 8 || segment.length > 2048) return false;
  if (!/^[A-Za-z0-9_-]+$/.test(segment)) return false;
  const mod = segment.length % 4;
  if (mod === 1) return false;
  const b64 = segment.replace(/-/g, "+").replace(/_/g, "/") + (mod === 0 ? "" : "=".repeat(4 - mod));
  let decoded;
  try {
    decoded = Buffer.from(b64, "base64").toString("utf8");
  } catch {
    return false;
  }
  if (!decoded.startsWith("{") || decoded.includes("\uFFFD")) return false;
  let parsed;
  try {
    parsed = JSON.parse(decoded);
  } catch {
    return false;
  }
  if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) return false;
  if (typeof parsed.alg !== "string" || parsed.alg.trim().length === 0) return false;
  if (isJwe && (typeof parsed.enc !== "string" || parsed.enc.trim().length === 0)) return false;
  return true;
}

/** 快速门控：返回 false 时可保证 redactCredentials(text)（Pass 1）返回原字符串。 */
export function mightContainCredential(text) {
  if (typeof text !== "string" || text.length < CREDENTIAL_MIN_LEN) return false;
  return CREDENTIAL_GATE_RE.test(text);
}

function looksLikeAwsSecret(candidate) {
  if (candidate.length !== 40) return false;
  if (HEX_40_OR_64_RE.test(candidate)) return false;
  if (/^\/(?:[a-z0-9_.-]+\/)+/.test(candidate)) return false;
  const hasUpper = /[A-Z]/.test(candidate);
  const hasLower = /[a-z]/.test(candidate);
  const hasDigit = /[0-9]/.test(candidate);
  const hasSym = /[+/=]/.test(candidate);
  const classes = Number(hasUpper) + Number(hasLower) + Number(hasDigit) + Number(hasSym);
  if (classes >= 3) return true;
  if (classes === 2 && (hasDigit || hasSym)) return true;
  return false;
}

function redactPairedAwsSecrets(text, preserveSafeIdentifiers) {
  AWS_KEY_ID_RE.lastIndex = 0;
  const keySpans = [];
  let km;
  while ((km = AWS_KEY_ID_RE.exec(text)) !== null) {
    keySpans.push({start: km.index, end: km.index + km[0].length});
  }
  if (keySpans.length === 0) return text;

  const maskRanges = [];
  AWS_SECRET_CANDIDATE_RE.lastIndex = 0;
  let sm;
  while ((sm = AWS_SECRET_CANDIDATE_RE.exec(text)) !== null) {
    const start = sm.index;
    const end = start + sm[0].length;
    if (!looksLikeAwsSecret(sm[0])) continue;
    const nearKey = keySpans.some(k => start <= k.end + 300 && end >= k.start - 300);
    if (nearKey) maskRanges.push({start, end});
  }

  if (!preserveSafeIdentifiers) {
    for (const k of keySpans) maskRanges.push(k);
  }
  if (maskRanges.length === 0) return text;

  maskRanges.sort((a, b) => a.start - b.start);
  const merged = [];
  for (const r of maskRanges) {
    const last = merged[merged.length - 1];
    if (last && r.start <= last.end) {
      if (r.end > last.end) last.end = r.end;
    } else {
      merged.push({start: r.start, end: r.end});
    }
  }

  let out = "";
  let pos = 0;
  for (const r of merged) {
    out += text.slice(pos, r.start) + DIRECT_TAG;
    pos = r.end;
  }
  out += text.slice(pos);
  return out;
}

function redactDirectPass(text, preserveSafeIdentifiers) {
  if (!mightContainCredential(text)) return text;
  let out = text;

  // 1. 完整与截断 PEM 私钥块
  if (out.includes("PRIVATE KEY-----")) {
    out = out.replace(PEM_FULL_RE, DIRECT_TAG);
    out = out.replace(PEM_FULL_ESCAPED_RE, DIRECT_TAG);
    out = out.replace(PEM_TRUNCATED_RE, DIRECT_TAG);
    out = out.replace(PEM_TRUNCATED_ESCAPED_RE, DIRECT_TAG);
  }

  // 2. AWS Secret / Session 键值（仅遮罩值）
  out = out.replace(AWS_SECRET_KV_QUOTED_RE, (m, p1, q, val, q2) =>
    isAlreadyRedactedValue(val) ? m : `${p1}${q}${DIRECT_TAG}${q2}`,
  );
  out = out.replace(AWS_SECRET_KV_UNQUOTED_RE, (m, p1, val) =>
    isAlreadyRedactedValue(val) ? m : `${p1}${DIRECT_TAG}`,
  );
  if (!preserveSafeIdentifiers) {
    out = out.replace(AWS_ACCESS_KEY_ID_QUOTED_RE, (m, p1, q, val, q2) =>
      isAlreadyRedactedValue(val) ? m : `${p1}${q}${DIRECT_TAG}${q2}`,
    );
    out = out.replace(AWS_ACCESS_KEY_ID_UNQUOTED_RE, (m, p1, val) =>
      isAlreadyRedactedValue(val) ? m : `${p1}${DIRECT_TAG}`,
    );
  }

  // 3. Authorization 头（Unicode 安全，仅遮罩令牌值）
  out = out.replace(AUTH_QUOTED_RE, (m, p1, q, scheme, val, q2) =>
    isAlreadyRedactedValue(val) || !val.trim() ? m : `${p1}${q}${scheme}${DIRECT_TAG}${q2}`,
  );
  out = out.replace(AUTH_AWS4_UNQUOTED_RE, (m, p1, val) =>
    isAlreadyRedactedValue(val) ? m : `${p1}${DIRECT_TAG}`,
  );
  out = out.replace(AUTH_UNQUOTED_RE, (m, p1, scheme, val) => {
    if (isAlreadyRedactedValue(val)) return m;
    if (!scheme && val.length < 4) return m;
    return `${p1}${scheme}${DIRECT_TAG}`;
  });

  // 4. URI 内嵌凭据 scheme://user:pass@host
  if (out.includes("://")) {
    out = out.replace(URI_CRED_RE, (m, prefix, pass, at) =>
      isAlreadyRedactedValue(pass) ? m : `${prefix}${DIRECT_TAG}${at}`,
    );
  }

  // 5. JWT（5 段 JWE 先于 3 段 JWS）
  if (out.includes("eyJ")) {
    out = out.replace(JWE_RE, (m, header) => {
      if (KNOWN_EXAMPLE_JWTS.has(m)) return m;
      return isJwtHeader(header, true) ? DIRECT_TAG : m;
    });
    out = out.replace(JWS_RE, (m, header) => {
      if (KNOWN_EXAMPLE_JWTS.has(m)) return m;
      return isJwtHeader(header, false) ? DIRECT_TAG : m;
    });
  }

  // 6. 服务商令牌
  for (const re of PROVIDER_TOKEN_PATTERNS) {
    out = out.replace(re, DIRECT_TAG);
  }

  // 7. 与 AKIA/ASIA 300 字符内配对的 40 位 Base64 AWS Secret（及关闭安全标识符保留时的 AKIA/ASIA）
  if (out.includes("AKIA") || out.includes("ASIA")) {
    out = redactPairedAwsSecrets(out, preserveSafeIdentifiers);
  }

  return out;
}

function tryDecodeBase64Blob(blob) {
  if (blob.length < 24 || blob.length > 16_384) return null;
  if (HEX_40_OR_64_RE.test(blob)) return null;
  // 纯小写/数字单词一般不是含凭据的 Base64 载荷
  if (/^[a-z0-9_-]+$/.test(blob)) return null;
  const hasStd = blob.includes("+") || blob.includes("/");
  const hasUrl = blob.includes("-") || blob.includes("_");
  if (hasStd && hasUrl) return null;
  const unpadded = blob.replace(/=+$/, "");
  if (unpadded.length % 4 === 1) return null;
  const normalized = unpadded.replace(/-/g, "+").replace(/_/g, "/")
    + (unpadded.length % 4 === 0 ? "" : "=".repeat(4 - (unpadded.length % 4)));
  let buf;
  try {
    buf = Buffer.from(normalized, "base64");
  } catch {
    return null;
  }
  if (buf.length < CREDENTIAL_MIN_LEN) return null;
  const text = buf.toString("utf8");
  if (text.includes("\uFFFD") || text.includes("\0")) return null;
  return text;
}

function redactBase64EncodedPass(text, preserveSafeIdentifiers) {
  if (typeof text !== "string" || text.length < 24) return text;
  return text.replace(BASE64_BLOB_RE, blob => {
    const decoded = tryDecodeBase64Blob(blob);
    if (!decoded || !mightContainCredential(decoded)) return blob;
    const redacted = redactDirectPass(decoded, preserveSafeIdentifiers);
    return redacted !== decoded ? ENCODED_TAG : blob;
  });
}

/**
 * 脱敏字符串中的敏感凭据。
 * - preserveSafeIdentifiers=true：保留孤立 AKIA/ASIA/AROA/AIDA 与 40/64 位十六进制 Git SHA；
 * - decodeBase64=true：启用 Pass 2 对 Base64/Base64URL 编码的凭据进行解码识别并输出 ENCODED 标签。
 */
export function redactCredentials(text, {preserveSafeIdentifiers = true, decodeBase64 = false} = {}) {
  if (typeof text !== "string") return text;
  let out = redactDirectPass(text, preserveSafeIdentifiers);
  if (decodeBase64) {
    out = redactBase64EncodedPass(out, preserveSafeIdentifiers);
  }
  return out;
}

/** 强制先对完整文本执行脱敏，再按 maxLen 裁剪，杜绝截断边界泄露半截凭据。 */
export function redactAndClip(text, maxLen = 240, opts = {}) {
  const full = String(text ?? "");
  const redacted = redactCredentials(full, opts);
  const limit = Number(maxLen);
  if (!Number.isFinite(limit) || limit <= 0 || redacted.length <= limit) return redacted;
  if (limit === 1) return redacted.slice(0, 1);
  return redacted.slice(0, limit - 1) + "…";
}

/** 深拷贝并递归脱敏对象/数组中的字符串键与字符串值（不修改入参，支持循环引用防护）。 */
export function redactDeep(value, opts = {}) {
  const maxStringLen = Number(opts?.maxStringLen) || 0;
  const redactStr = s => (maxStringLen > 0 ? redactAndClip(s, maxStringLen, opts) : redactCredentials(s, opts));
  const ancestors = new WeakSet();

  function walk(node) {
    if (typeof node === "string") return redactStr(node);
    if (node === null || typeof node !== "object") return node;
    if (ancestors.has(node)) return "[Circular]";
    if (node instanceof Date) return new Date(node.getTime());
    if (Buffer.isBuffer(node)) return Buffer.from(node);
    if (node instanceof RegExp) return new RegExp(node.source, node.flags);

    ancestors.add(node);
    try {
      if (Array.isArray(node)) {
        return node.map(item => walk(item));
      }
      if (node instanceof Error) {
        return {
          name: redactStr(String(node.name || "Error")),
          message: redactStr(String(node.message || "")),
          ...(typeof node.stack === "string" ? {stack: redactStr(node.stack)} : {}),
        };
      }
      if (node instanceof Map) {
        const out = new Map();
        for (const [k, v] of node.entries()) {
          out.set(typeof k === "string" ? redactStr(k) : walk(k), walk(v));
        }
        return out;
      }
      if (node instanceof Set) {
        const out = new Set();
        for (const v of node.values()) out.add(walk(v));
        return out;
      }
      const out = {};
      for (const [k, v] of Object.entries(node)) {
        const safeKey = redactStr(k);
        out[safeKey] = walk(v);
      }
      return out;
    } finally {
      ancestors.delete(node);
    }
  }

  return walk(value);
}

const DAEMON_LOG_MAX_BYTES = 512 * 1024;
const installedDaemons = new Set();

/** 向 `~/.galiais/logs/<daemon>.log` 追加脱敏轮转日志（512 KB 自动轮转，0600 权限）。 */
export function appendDaemonLog(daemonName, level, message, opts = {}) {
  try {
    const safeName = String(daemonName || "daemon").replace(/[^a-zA-Z0-9._-]/g, "_").slice(0, 48);
    const home = opts.home || process.env.HOME || "/home/agent";
    const dir = path.join(home, ".galiais", "logs");
    fsSync.mkdirSync(dir, {recursive: true, mode: 0o700});
    const file = path.join(dir, `${safeName}.log`);
    try {
      const st = fsSync.statSync(file);
      if (st.size >= DAEMON_LOG_MAX_BYTES) fsSync.renameSync(file, `${file}.1`);
    } catch {}
    const safeMsg = redactAndClip(String(message ?? ""), 2000).replace(/[\r\n]+/g, " \\n ");
    fsSync.appendFileSync(file, `${new Date().toISOString()} [${String(level || "info").toUpperCase()}] pid=${process.pid} ${safeMsg}\n`, {mode: 0o600});
  } catch {}
}

/** 为核心常驻 Node 守护进程安装脱敏异常兜底与轮转日志，避免静默崩盘无痕。 */
export function installDaemonTelemetry(daemonName, opts = {}) {
  const safeName = String(daemonName || "daemon").replace(/[^a-zA-Z0-9._-]/g, "_").slice(0, 48);
  if (installedDaemons.has(safeName)) return;
  installedDaemons.add(safeName);
  appendDaemonLog(safeName, "info", `daemon started (node ${process.version})`, opts);
  process.on("unhandledRejection", reason => {
    const detail = reason instanceof Error ? (reason.stack || reason.message) : String(reason);
    appendDaemonLog(safeName, "error", `unhandledRejection: ${detail}`, opts);
  });
  process.on("uncaughtException", err => {
    const detail = err instanceof Error ? (err.stack || err.message) : String(err);
    appendDaemonLog(safeName, "fatal", `uncaughtException: ${detail}`, opts);
    if (opts.exitOnUncaught !== false) {
      try { process.stderr.write(`[${safeName}] fatal uncaughtException\n`); } catch {}
      process.exit(1);
    }
  });
}
