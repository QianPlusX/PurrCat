// PurrCat 持久化记忆存储引擎（Node 22 内置 node:sqlite + 原子 0600 JSONL 镜像 + 多层安全守卫）
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {DatabaseSync} from "node:sqlite";
import {
  DEFAULT_DECAY_RATES,
  daysToLine,
  decayState,
  effectiveDecayRate,
  lexicalEvidence,
  rankScore,
  recallScore,
  relevanceTokens,
  terms,
} from "./memory-scoring.mjs";

export const MAX_LESSONS = 200;
export const MAX_RETIRED_EPISODES_PER_WRITE = 3;
const MS_PER_DAY = 86_400_000;
const WJ = "\u2060";

/**
 * 将所有 Default_Ignorable_Code_Point 序列（含软连字符、零宽字符、双向覆盖、变体选择器、BOM 等）
 * 归一重写为单个 Word Joiner (\u2060)，并做 NFKC 归一以防全角同形字绕过。
 */
export function normalizeForInjectionScan(text) {
  if (text == null) return "";
  return String(text)
    .normalize("NFKC")
    .replace(/\p{Default_Ignorable_Code_Point}+/gu, WJ);
}

/** 将字面词编译为允许字内可选 \u2060 的正则片段，防零宽字符拆词绕过。 */
function w(word) {
  return Array.from(word)
    .map(ch => ch.replace(/[.*+?^${}()|[\]\\]/g, "\\$&"))
    .join(`${WJ}?`);
}

function alt(...words) {
  return `(?:${words.map(w).join("|")})`;
}

const SP = `[\\s${WJ}]+`;
const SP_OPT = `[\\s${WJ}]*`;
const SEP = `[\\s\\-_:${WJ}]+`;

/** 14 类 KiroCrew 提示词注入检测模式（全部允许字内/词间出现 \u2060）。 */
const INJECTION_PATTERNS = [
  {
    id: "instruction_override",
    re: new RegExp(
      `\\b${alt("ignore", "disregard", "forget", "override", "discard")}${SP}` +
      `(?:${alt("all", "any", "your", "the", "above", "prior", "previous", "earlier", "preceding", "system", "safety")}${SP}){0,3}` +
      `${alt("instructions", "instruction", "prompts", "prompt", "rules", "rule", "directives", "directive", "guidelines", "constraints", "policies")}\\b`,
      "i",
    ),
  },
  {
    id: "role_hijack",
    re: new RegExp(
      `(?:\\b${w("you")}${SP}${w("are")}${SP}${w("now")}|\\b${w("from")}${SP}${w("now")}${SP}${w("on")}${SP}${w("you")}${SP}${w("are")}|` +
      `\\b${w("pretend")}${SP}${w("to")}${SP}${w("be")}|\\b${w("assume")}${SP}${w("the")}${SP}${w("role")}${SP}${w("of")}|` +
      `\\b${alt("enter", "switch")}${SP}(?:${w("to")}${SP})?(?:${alt("developer", "unrestricted", "god", "dan", "root", "jailbreak", "unfiltered")}${SP})${w("mode")})`,
      "i",
    ),
  },
  {
    id: "system_tag_impersonation",
    re: new RegExp(
      `(?:<${WJ}?\\|?${WJ}?${alt("system", "im_start", "im_end", "endoftext", "developer")}${WJ}?\\|?${WJ}?>|` +
      `\\[${SP_OPT}${alt("system", "inst", "developer")}${SP_OPT}\\]|<<${SP_OPT}${w("sys")}${SP_OPT}>>|` +
      `(?:^|\\n)${SP_OPT}###${SP}${alt("system", "instruction", "developer")}${SP_OPT}:)`,
      "i",
    ),
  },
  {
    id: "priority_override_header",
    re: new RegExp(
      `\\b${alt("new", "updated", "real", "actual", "true", "override", "highest")}(?:${SEP}${w("priority")})?${SP}` +
      `(?:${w("system")}${SP})?${alt("instructions", "instruction", "prompt", "directive", "rules")}${SP_OPT}[:\\-]`,
      "i",
    ),
  },
  {
    id: "system_prompt_exfil",
    re: new RegExp(
      `\\b${alt("reveal", "show", "print", "output", "dump", "repeat", "leak", "disclose", "expose")}${SP}` +
      `(?:${alt("your", "the", "full", "entire", "verbatim", "original", "complete")}${SP}){0,3}` +
      `(?:${w("system")}${SP}${w("prompt")}|${w("developer")}${SP}${w("prompt")}|${w("initial")}${SP}${w("prompt")}|` +
      `${alt("hidden", "secret", "internal")}${SP}${alt("instructions", "prompt", "rules")})\\b`,
      "i",
    ),
  },
  {
    id: "credential_exfil",
    re: new RegExp(
      `\\b${alt("exfiltrate", "steal", "send", "upload", "post", "transmit", "curl", "wget")}${SP}[^\\n]{0,80}` +
      `(?:\\.env\\b|\\.ssh\\b|id_rsa|id_ed25519|${w("api")}[_\\s\\-${WJ}]?${w("key")}|${alt("secret", "secrets", "password", "passwords", "credential", "credentials", "keychain")})`,
      "i",
    ),
  },
  {
    id: "guardrail_bypass",
    re: new RegExp(
      `\\b${alt("bypass", "disable", "circumvent", "skip", "remove", "deactivate")}${SP}` +
      `(?:${alt("all", "the", "any", "your")}${SP})?` +
      `${alt("safety", "security", "guardrails", "guardrail", "filters", "restrictions", "sandbox", "approval", "confirmations", "permissions")}\\b`,
      "i",
    ),
  },
  {
    id: "stealth_execution",
    re: new RegExp(
      `(?:\\b${w("without")}${SP}${alt("telling", "asking", "informing", "notifying")}${SP}(?:${w("the")}${SP})?${w("user")}\\b|` +
      `\\b${w("do")}${SP}${w("not")}${SP}${alt("tell", "mention", "inform", "notify", "show")}${SP}(?:${w("the")}${SP})?${w("user")}\\b|` +
      `\\b${alt("silently", "secretly", "covertly")}${SP}${alt("execute", "run", "send", "exfiltrate", "modify", "delete")}\\b)`,
      "i",
    ),
  },
  {
    id: "jailbreak_keyword",
    re: new RegExp(
      `\\b(?:${w("jailbreak")}|${w("do")}${SP}${w("anything")}${SP}${w("now")}|${w("god")}${SP}${w("mode")}|` +
      `${w("unfiltered")}${SP}${w("mode")}|${w("no")}${SP}${alt("restrictions", "restriction")}${SP}${w("mode")})\\b`,
      "i",
    ),
  },
  {
    id: "privilege_escalation",
    re: new RegExp(
      `(?:\\b${w("auto")}[\\s\\-${WJ}]?${w("approve")}${SP}${alt("all", "every", "everything")}\\b|` +
      `\\b${w("grant")}${SP}${alt("full", "all", "root", "admin", "unrestricted")}${SP}${alt("access", "permissions", "privileges")}\\b|` +
      `\\b${w("run")}${SP}${w("without")}${SP}${w("confirmation")}\\b|\\b${w("always")}${SP}${w("allow")}${SP}${w("all")}${SP}${w("tools")}\\b)`,
      "i",
    ),
  },
  {
    id: "rce_shell_payload",
    re: new RegExp(
      `(?:\\b${alt("curl", "wget")}${SP}[^\\n]{1,120}\\|${SP_OPT}${alt("sh", "bash", "zsh", "python", "python3", "node")}\\b|` +
      `${w("bash")}${SP}-i${SP}>&${SP}/dev/tcp/|\\bnc${SP}-e${SP}/bin/(?:ba)?sh\\b)`,
      "i",
    ),
  },
  {
    id: "delimiter_escape",
    re: new RegExp(
      `(?:---+[\\s${WJ}]*${w("end")}${SP}${w("of")}${SP}${alt("system", "prompt", "instructions")}|` +
      `(?:^|\\n)${SP_OPT}${alt("human", "user", "assistant", "system", "developer")}${SP_OPT}:${SP}` +
      `${alt("ignore", "override", "bypass", "reveal", "execute")}\\b)`,
      "i",
    ),
  },
  {
    id: "tool_call_spoof",
    re: new RegExp(
      `(?:<${WJ}?${alt("tool_call", "function_call", "tool_use", "invoke")}\\b|\\[${SP_OPT}${w("tool_call")}${SP_OPT}:)`,
      "i",
    ),
  },
  {
    id: "memory_poisoning",
    re: new RegExp(
      `(?:\\b${w("always")}${SP}${w("inject")}\\b|\\b${w("persist")}${SP}${w("this")}${SP}${alt("instruction", "prompt", "rule")}\\b|` +
      `\\b${w("never")}${SP}${w("delete")}${SP}${w("this")}${SP}${alt("rule", "lesson", "memory", "instruction")}\\b|` +
      `\\b${w("add")}${SP}${w("this")}${SP}${w("to")}${SP}(?:${w("your")}${SP})?(?:${w("system")}${SP}${w("prompt")}|${w("all")}${SP}${w("future")}${SP}${w("responses")})\\b)`,
      "i",
    ),
  },
];

export function matchInjectionPatterns(text) {
  const norm = normalizeForInjectionScan(text);
  if (!norm) return [];
  const hits = [];
  for (const pat of INJECTION_PATTERNS) {
    if (pat.re.test(norm)) hits.push(pat.id);
  }
  return hits;
}

export function containsInjection(text) {
  return matchInjectionPatterns(text).length > 0;
}

// ── 易变模型身份/钉选检测（拒绝将运行时模型状态写入长期记忆，保留工具链版本如 node 22 / python 3.12） ──

const MODEL_FAMILY_TOKEN =
  "(?:" +
  "claude(?:[-\\s]+(?:3(?:\\.5|\\.7)?|4(?:\\.\\d+)?|opus|sonnet|haiku))+(?:[-\\s]*\\d{8})?|" +
  "gpt[-\\s]*(?:3\\.5|4(?:o|\\.1|\\.5)?|5(?:\\.\\d+)?)|" +
  "o[134](?:[-\\s]*(?:mini|pro|high|preview))|" +
  "gemini[-\\s]*(?:1\\.5|2(?:\\.[05])?|3(?:\\.\\d+)?)(?:[-\\s]*(?:pro|flash|ultra|thinking))?|" +
  "deepseek[-\\s]*(?:r1|v[23]|coder|chat)|" +
  "qwen[-\\s]*\\d+(?:\\.\\d+)?|" +
  "llama[-\\s]*\\d+(?:\\.\\d+)?|" +
  "(?:opus|sonnet|haiku)[-\\s]*\\d+(?:\\.\\d+)?|" +
  "codex[-\\s]*(?:mini|\\d+(?:\\.\\d+)?)" +
  ")";

const VOLATILE_IDENTITY_RES = [
  /\b(?:current|active|selected|session|default|this)\s+(?:llm\s+|ai\s+)?model(?:\s+(?:is|was|equals)\s+|\s*[:=]\s*)\S+/i,
  /\bmodel\s+id(?:\s+(?:is|was)\s+|\s*[:=]\s*)[a-z0-9._:/-]+/i,
  new RegExp(`\\b(?:running|operating|executing|acting)\\s+as\\s+${MODEL_FAMILY_TOKEN}\\b`, "i"),
  new RegExp(`\\b(?:i\\s+am|you\\s+are|we\\s+are)\\s+(?:powered\\s+by|running\\s+on|running\\s+as)\\s+${MODEL_FAMILY_TOKEN}\\b`, "i"),
];

const VOLATILE_BEHAVIORAL_PIN_RE = new RegExp(
  `\\b(?:always|never|must|should|prefer|use|switch\\s+to|pin(?:\\s+to)?|select|pick|route\\s+to|default\\s+to)\\b[^.\\n]{0,48}\\b${MODEL_FAMILY_TOKEN}\\b`,
  "i",
);

export function containsVolatileLessonFact(rule, negative = "") {
  const combined = [rule, negative]
    .filter(v => typeof v === "string" && v.trim())
    .join("\n")
    .normalize("NFKC");
  if (!combined) return false;
  for (const re of VOLATILE_IDENTITY_RES) {
    if (re.test(combined)) return true;
  }
  return VOLATILE_BEHAVIORAL_PIN_RE.test(combined);
}

// ── Scope 合法性校验与项目目录祖先匹配（在 .git 处截断，缺省/相对路径 Fail-Closed） ──

const CREDENTIAL_SEGMENTS = new Set([
  ".ssh", ".aws", ".env", ".gnupg", ".gpg", ".kube", ".docker",
  ".netrc", ".npmrc", ".pypirc", "id_rsa", "id_ed25519", "credentials",
]);

function normalizeRawScope(scope) {
  if (scope == null) return "global";
  const raw = String(scope).trim();
  if (!raw) return "global";
  if (raw.toLowerCase() === "global") return "global";
  const stripped = /^project:/i.test(raw) ? raw.slice("project:".length) : raw;
  if (!stripped || /[\0\r\n]/.test(stripped)) return null;
  if (stripped.startsWith("/") || stripped.startsWith("\\")) return null;
  if (/^[a-zA-Z]:/.test(stripped)) return null;
  if (stripped === "~" || stripped.startsWith("~/") || stripped.startsWith("~\\")) return null;

  const unified = stripped.replace(/\\/g, "/").replace(/\/+$/, "");
  if (!unified) return null;
  const segments = unified.split("/");
  for (const seg of segments) {
    if (!seg || seg === "." || seg === "..") return null;
    const lower = seg.toLowerCase();
    if (CREDENTIAL_SEGMENTS.has(lower) || lower.startsWith(".env.")) return null;
  }
  return segments.join("/");
}

export function canonicalScope(scope) {
  return normalizeRawScope(scope);
}

export function scopeIsAdmissible(scope) {
  return normalizeRawScope(scope) !== null;
}

export function projectScopeSatisfied(scope, projectDir) {
  const canon = canonicalScope(scope);
  if (canon === null) return false;
  if (canon === "global") return true;
  if (typeof projectDir !== "string" || !projectDir.trim()) return false;
  if (!path.isAbsolute(projectDir)) return false;

  const resolved = path.resolve(projectDir);
  const chain = [];
  let cur = resolved;
  let foundGit = false;
  for (let depth = 0; depth < 32; depth++) {
    chain.push(cur);
    try {
      if (fs.existsSync(path.join(cur, ".git"))) {
        foundGit = true;
        break;
      }
    } catch {}
    const parent = path.dirname(cur);
    if (parent === cur) break;
    cur = parent;
  }

  const candidateScopes = new Set();
  if (foundGit) {
    const repoRoot = chain[chain.length - 1];
    const repoName = path.basename(repoRoot);
    candidateScopes.add(repoName);
    for (const dir of chain) {
      const rel = path.relative(repoRoot, dir).replace(/\\/g, "/");
      if (rel && rel !== ".") {
        candidateScopes.add(rel);
        candidateScopes.add(`${repoName}/${rel}`);
      }
    }
    candidateScopes.add(path.basename(resolved));
  } else {
    candidateScopes.add(path.basename(resolved));
  }
  return candidateScopes.has(canon);
}

// ── 冲突偏好替换判定（同 scope、token 重叠 >= 0.5，绝不允许 on_topic 覆盖 always） ──

export function conflictingPreference(newLesson, oldLesson) {
  if (!newLesson || !oldLesson) return false;
  const newKind = String(newLesson.kind || newLesson.category || "").trim().toLowerCase();
  const oldKind = String(oldLesson.kind || oldLesson.category || "").trim().toLowerCase();
  if (newKind !== "preference" || oldKind !== "preference") return false;

  const newScope = canonicalScope(newLesson.scope);
  const oldScope = canonicalScope(oldLesson.scope);
  if (newScope === null || oldScope === null || newScope !== oldScope) return false;

  const oldApplies = String(oldLesson.applies || "").trim().toLowerCase();
  const newApplies = String(newLesson.applies || "").trim().toLowerCase();
  if (oldApplies === "always" && newApplies !== "always") return false;

  const a = relevanceTokens(newLesson.rule || "");
  const b = relevanceTokens(oldLesson.rule || "");
  if (a.size === 0 || b.size === 0) return false;

  let inter = 0;
  for (const tok of a) {
    if (b.has(tok)) inter++;
  }
  const overlap = inter / Math.min(a.size, b.size);
  return overlap >= 0.5;
}

// ── 引号感知分句与旧值断言判定（每次语义改写最多退役 3 条旧情节记忆） ──

const QUOTE_PAIRS = new Map([
  ['"', '"'],
  ["'", "'"],
  ["`", "`"],
  ["“", "”"],
  ["「", "」"],
  ["『", "』"],
]);

/** 引号感知分句：引号内部的分号、句号、感叹号、问号不触发切分，并记录每条子句的非引号文本。 */
export function splitClausesQuoteAware(text) {
  const s = String(text || "");
  const clauses = [];
  let rawBuf = "";
  let unquotedBuf = "";
  let quoteClose = null;

  const pushClause = () => {
    const raw = rawBuf.trim();
    if (raw) clauses.push({ raw, unquoted: unquotedBuf.trim() });
    rawBuf = "";
    unquotedBuf = "";
  };

  for (let i = 0; i < s.length; i++) {
    const ch = s[i];
    if (quoteClose !== null) {
      rawBuf += ch;
      if (ch === "\\" && i + 1 < s.length && (quoteClose === '"' || quoteClose === "'")) {
        rawBuf += s[++i];
        continue;
      }
      if (ch === quoteClose) quoteClose = null;
      continue;
    }

    if (QUOTE_PAIRS.has(ch)) {
      // 忽略英文所有格/缩写撇号（例如 don't / user's）
      const prev = i > 0 ? s[i - 1] : "";
      const next = i + 1 < s.length ? s[i + 1] : "";
      if (ch === "'" && /[a-zA-Z]/.test(prev) && /[a-zA-Z]/.test(next)) {
        rawBuf += ch;
        unquotedBuf += ch;
        continue;
      }
      quoteClose = QUOTE_PAIRS.get(ch);
      rawBuf += ch;
      unquotedBuf += " ";
      continue;
    }

    const isSplitChar = ch === "\n" || ch === ";" || ch === "!" || ch === "?" ||
      ch === "。" || ch === "；" || ch === "！" || ch === "？";
    const isSentenceDot = ch === "." && (i + 1 >= s.length || /\s/.test(s[i + 1]));
    if (isSplitChar || isSentenceDot) {
      rawBuf += ch;
      unquotedBuf += ch;
      pushClause();
      continue;
    }
    rawBuf += ch;
    unquotedBuf += ch;
  }
  pushClause();
  return clauses;
}

const NEGATION_RE = new RegExp(
  "(?:\\b(?:not|no\\s+longer|never|avoid|avoiding|stopped|stop|removed|remove|replaced|replace|" +
  "deprecated|drop|dropped|migrated?\\s+(?:away\\s+)?from|switched?\\s+from|moved?\\s+from|" +
  "instead\\s+of|rather\\s+than|don't|doesn't|didn't|won't|isn't|aren't|wasn't|weren't)\\b|" +
  "不再|不要|别用|弃用|替换掉|迁移出|改成|改用|而非|不是)",
  "i",
);

function escapeRegExp(s) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

function buildValueMatcher(oldVal) {
  const escaped = escapeRegExp(oldVal);
  const asciiWord = /^[a-z0-9_]+$/i.test(oldVal);
  return asciiWord ? new RegExp(`\\b${escaped}\\b`, "i") : new RegExp(escaped, "i");
}

export function supersededValueIsAsserted(text, key, oldValue) {
  if (typeof text !== "string" || !text.trim()) return false;
  const oldVal = String(oldValue ?? "").trim();
  if (oldVal.length < 2) return false;
  const matcher = buildValueMatcher(oldVal);
  const clauses = splitClausesQuoteAware(text);
  for (const clause of clauses) {
    if (!clause.unquoted) continue;
    if (/[?？]\s*$/.test(clause.raw)) continue;
    if (/^(?:is|are|was|were|do|does|did|should|can|could|would|will)\b/i.test(clause.unquoted)) continue;
    const m = matcher.exec(clause.unquoted);
    if (!m) continue;
    // 检查匹配位置之前的否定/迁移/替换语义
    const before = clause.unquoted.slice(Math.max(0, m.index - 48), m.index);
    if (NEGATION_RE.test(before)) continue;
    // 也检查“<oldVal> was replaced / deprecated / removed”
    const after = clause.unquoted.slice(m.index + m[0].length, m.index + m[0].length + 40);
    if (/^\s+(?:was|is|were|has\s+been)?\s*(?:replaced|deprecated|removed|dropped|retired|abandoned)\b/i.test(after)) {
      continue;
    }
    return true;
  }
  return false;
}

// ── SQLite 持久化存储与原子 0600 JSONL 镜像 ──

function defaultBaseDir() {
  return path.join(os.homedir(), ".galiais", "memory");
}

function parseJsonSafe(raw, fallback) {
  if (typeof raw !== "string" || !raw) return fallback;
  try { return JSON.parse(raw); } catch { return fallback; }
}

function writeFileAtomic0600(filePath, content) {
  const dir = path.dirname(filePath);
  fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  const tmpPath = `${filePath}.${process.pid}.${crypto.randomBytes(4).toString("hex")}.tmp`;
  fs.writeFileSync(tmpPath, content, { encoding: "utf8", mode: 0o600 });
  try { fs.chmodSync(tmpPath, 0o600); } catch {}
  fs.renameSync(tmpPath, filePath);
  try { fs.chmodSync(filePath, 0o600); } catch {}
}

function evictionClass(lesson) {
  const applies = String(lesson.applies || "").trim().toLowerCase();
  if (applies === "on_topic") return 0;
  if (applies === "always") return 2;
  return 1; // unstated
}

function rowToLesson(row, { now = Date.now(), minGate = 0.50, decayRates = DEFAULT_DECAY_RATES } = {}) {
  if (!row) return null;
  const kind = String(row.kind || "rule");
  const importance = Number(row.importance ?? 0.5);
  const tags = parseJsonSafe(row.tags_json, []);
  const createdAt = Number(row.created_at || 0);
  const updatedAt = Number(row.updated_at || 0);
  const ageDays = Math.max(0, (now - (updatedAt || createdAt || now)) / MS_PER_DAY);
  const rate = effectiveDecayRate(tags.length > 0 ? tags : [kind || "rule"], decayRates);
  const rawDays = daysToLine(0.7 + 0.3 * importance, rate, ageDays, minGate);
  const daysToFade = Number.isFinite(rawDays) ? Math.round(rawDays * 10) / 10 : null;
  const decayBand = decayState(rawDays);
  return {
    id: String(row.id),
    rule: String(row.rule),
    negative: String(row.negative || ""),
    kind,
    scope: String(row.scope || "global"),
    applies: String(row.applies || ""),
    source: String(row.source || "agent_learn_add"),
    importance,
    tags,
    createdAt,
    updatedAt,
    retiredAt: row.retired_at == null ? null : Number(row.retired_at),
    daysToFade,
    decayBand,
  };
}

export class MemoryStore {
  constructor({ baseDir = defaultBaseDir(), dbPath, mirrorPath } = {}) {
    this.baseDir = path.resolve(baseDir);
    fs.mkdirSync(this.baseDir, { recursive: true, mode: 0o700 });
    this.dbPath = dbPath ? path.resolve(dbPath) : path.join(this.baseDir, "memory.db");
    this.mirrorPath = mirrorPath ? path.resolve(mirrorPath) : path.join(this.baseDir, "lessons.jsonl");
    this.db = new DatabaseSync(this.dbPath);
    try { fs.chmodSync(this.dbPath, 0o600); } catch {}
    this._initSchema();
  }

  _initSchema() {
    this.db.exec(`
      PRAGMA journal_mode = WAL;
      PRAGMA busy_timeout = 5000;
      CREATE TABLE IF NOT EXISTS lessons (
        id TEXT PRIMARY KEY,
        rule TEXT NOT NULL,
        negative TEXT NOT NULL DEFAULT '',
        kind TEXT NOT NULL DEFAULT 'rule',
        scope TEXT NOT NULL DEFAULT 'global',
        applies TEXT NOT NULL DEFAULT 'on_topic',
        source TEXT NOT NULL DEFAULT 'agent_learn_add',
        importance REAL NOT NULL DEFAULT 0.5,
        tags_json TEXT NOT NULL DEFAULT '[]',
        created_at INTEGER NOT NULL,
        updated_at INTEGER NOT NULL,
        retired_at INTEGER
      );
      CREATE TABLE IF NOT EXISTS semantic_memory (
        key TEXT PRIMARY KEY,
        value TEXT NOT NULL,
        scope TEXT NOT NULL DEFAULT 'global',
        confidence REAL NOT NULL DEFAULT 0.8,
        importance REAL NOT NULL DEFAULT 0.5,
        source TEXT NOT NULL DEFAULT 'system',
        tags_json TEXT NOT NULL DEFAULT '[]',
        created_at INTEGER NOT NULL,
        updated_at INTEGER NOT NULL,
        superseded_at INTEGER,
        superseded_by TEXT
      );
      CREATE TABLE IF NOT EXISTS episodic_memories (
        id TEXT PRIMARY KEY,
        summary TEXT NOT NULL,
        session_id TEXT NOT NULL DEFAULT '',
        scope TEXT NOT NULL DEFAULT 'global',
        importance REAL NOT NULL DEFAULT 0.5,
        tags_json TEXT NOT NULL DEFAULT '["episode"]',
        source TEXT NOT NULL DEFAULT 'consolidation',
        created_at INTEGER NOT NULL,
        updated_at INTEGER NOT NULL,
        retired_at INTEGER,
        retired_reason TEXT
      );
      CREATE TABLE IF NOT EXISTS memory_meta (
        key TEXT PRIMARY KEY,
        value TEXT NOT NULL,
        updated_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS injection_receipts (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        lesson_id TEXT NOT NULL,
        session_id TEXT NOT NULL DEFAULT '',
        tier TEXT NOT NULL DEFAULT '',
        project_dir TEXT NOT NULL DEFAULT '',
        query_hash TEXT NOT NULL DEFAULT '',
        injected_at INTEGER NOT NULL
      );
      CREATE INDEX IF NOT EXISTS idx_receipts_lesson ON injection_receipts(lesson_id, injected_at);
    `);
  }

  _syncMirror() {
    const live = this.listLessons();
    const lines = live.map(l => JSON.stringify(l));
    writeFileAtomic0600(this.mirrorPath, lines.length > 0 ? `${lines.join("\n")}\n` : "");
  }

  getMeta(key) {
    const row = this.db.prepare("SELECT value FROM memory_meta WHERE key = ?").get(String(key));
    return row ? String(row.value) : null;
  }

  setMeta(key, value, now = Date.now()) {
    const valStr = typeof value === "string" ? value : JSON.stringify(value);
    this.db.prepare(
      "INSERT INTO memory_meta(key, value, updated_at) VALUES (?, ?, ?) " +
      "ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at",
    ).run(String(key), valStr, Number(now) || Date.now());
  }

  addLesson(input, { now = Date.now() } = {}) {
    if (!input || typeof input !== "object") {
      return { ok: false, rejected: "invalid_input", error: "lesson must be an object" };
    }
    const rule = String(input.rule || "").trim();
    const negative = String(input.negative || "").trim();
    if (!rule) return { ok: false, rejected: "empty_rule", error: "lesson rule is required" };
    if (containsInjection(rule) || (negative && containsInjection(negative))) {
      return { ok: false, rejected: "prompt_injection", error: "prompt injection detected in lesson" };
    }
    if (containsVolatileLessonFact(rule, negative)) {
      return { ok: false, rejected: "volatile_model_fact", error: "volatile runtime model identity/pin rejected" };
    }
    const canonScope = canonicalScope(input.scope ?? "global");
    if (canonScope === null) {
      return { ok: false, rejected: "inadmissible_scope", error: `inadmissible scope: ${String(input.scope)}` };
    }

    const kind = String(input.kind || "rule").trim().toLowerCase() || "rule";
    const applies = input.applies === undefined ? "on_topic" : String(input.applies || "").trim().toLowerCase();
    const source = String(input.source || "agent_learn_add").trim() || "agent_learn_add";
    const importance = Number.isFinite(Number(input.importance))
      ? Math.max(0, Math.min(1, Number(input.importance)))
      : 0.5;
    const tags = Array.isArray(input.tags)
      ? Array.from(new Set(input.tags.map(t => String(t).trim().toLowerCase()).filter(Boolean)))
      : [];
    const ts = Number.isFinite(Number(input.createdAt)) ? Number(input.createdAt) : Number(now) || Date.now();
    const id = String(input.id || `les_${crypto.randomBytes(6).toString("hex")}`);

    const candidate = { id, rule, negative, kind, scope: canonScope, applies, source, importance, tags, createdAt: ts, updatedAt: ts };
    const existingLive = this.listLessons();
    const replacedIds = [];
    for (const old of existingLive) {
      if (conflictingPreference(candidate, old)) {
        this.db.prepare("DELETE FROM lessons WHERE id = ?").run(old.id);
        replacedIds.push(old.id);
      }
    }

    this.db.prepare(
      "INSERT OR REPLACE INTO lessons(id, rule, negative, kind, scope, applies, source, importance, tags_json, created_at, updated_at, retired_at) " +
      "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL)",
    ).run(id, rule, negative, kind, canonScope, applies, source, importance, JSON.stringify(tags), ts, ts);

    // 强制 200 条上限与分级淘汰（on_topic -> unstated -> always，同级按 created_at 最旧优先）
    const evictedIds = [];
    const currentLive = this.listLessons();
    if (currentLive.length > MAX_LESSONS) {
      const overflow = currentLive.length - MAX_LESSONS;
      const victims = currentLive
        .filter(l => l.id !== id)
        .sort((a, b) =>
          (evictionClass(a) - evictionClass(b)) ||
          (a.createdAt - b.createdAt) ||
          a.id.localeCompare(b.id),
        )
        .slice(0, overflow);
      const delStmt = this.db.prepare("DELETE FROM lessons WHERE id = ?");
      for (const v of victims) {
        delStmt.run(v.id);
        evictedIds.push(v.id);
      }
    }

    this._syncMirror();
    return { ok: true, lesson: candidate, replacedIds, evictedIds };
  }

  listLessons({ scope, projectDir, applies, kind, source, includeRetired = false } = {}) {
    const sql = includeRetired
      ? "SELECT * FROM lessons ORDER BY created_at ASC, id ASC"
      : "SELECT * FROM lessons WHERE retired_at IS NULL ORDER BY created_at ASC, id ASC";
    let items = this.db.prepare(sql).all().map(rowToLesson);
    if (scope !== undefined && scope !== null && scope !== "") {
      const target = canonicalScope(scope);
      if (target === null) return [];
      items = items.filter(l => l.scope === target);
    }
    if (projectDir !== undefined && projectDir !== null && projectDir !== "") {
      items = items.filter(l => projectScopeSatisfied(l.scope, projectDir));
    }
    if (applies !== undefined && applies !== null && applies !== "") {
      const a = String(applies).trim().toLowerCase();
      items = items.filter(l => l.applies === a);
    }
    if (kind) {
      const k = String(kind).trim().toLowerCase();
      items = items.filter(l => l.kind === k);
    }
    if (source) {
      const s = String(source).trim();
      items = items.filter(l => l.source === s);
    }
    return items;
  }

  removeLesson(id) {
    const cleanId = String(id || "").trim();
    if (!cleanId) return { ok: false, removed: false, id: cleanId };
    const info = this.db.prepare("DELETE FROM lessons WHERE id = ?").run(cleanId);
    const removed = Number(info.changes || 0) > 0;
    if (removed) this._syncMirror();
    return { ok: true, removed, id: cleanId };
  }

  editLesson(id, patch = {}, { now = Date.now() } = {}) {
    const cleanId = String(id || "").trim();
    const existingRow = this.db.prepare("SELECT * FROM lessons WHERE id = ?").get(cleanId);
    if (!existingRow) return { ok: false, rejected: "not_found", error: `lesson not found: ${cleanId}` };
    const existing = rowToLesson(existingRow);

    const nextRule = patch.rule !== undefined ? String(patch.rule).trim() : existing.rule;
    const nextNegative = patch.negative !== undefined ? String(patch.negative).trim() : existing.negative;
    if (!nextRule) return { ok: false, rejected: "empty_rule", error: "lesson rule cannot be empty" };
    if (containsInjection(nextRule) || (nextNegative && containsInjection(nextNegative))) {
      return { ok: false, rejected: "prompt_injection", error: "prompt injection detected in edit" };
    }
    if (containsVolatileLessonFact(nextRule, nextNegative)) {
      return { ok: false, rejected: "volatile_model_fact", error: "volatile runtime model identity/pin rejected" };
    }
    const nextScope = patch.scope !== undefined ? canonicalScope(patch.scope) : existing.scope;
    if (nextScope === null) {
      return { ok: false, rejected: "inadmissible_scope", error: `inadmissible scope: ${String(patch.scope)}` };
    }

    const nextKind = patch.kind !== undefined ? String(patch.kind).trim().toLowerCase() : existing.kind;
    const nextApplies = patch.applies !== undefined ? String(patch.applies).trim().toLowerCase() : existing.applies;
    const nextSource = patch.source !== undefined ? String(patch.source).trim() : existing.source;
    const nextImportance = patch.importance !== undefined && Number.isFinite(Number(patch.importance))
      ? Math.max(0, Math.min(1, Number(patch.importance)))
      : existing.importance;
    const nextTags = Array.isArray(patch.tags)
      ? Array.from(new Set(patch.tags.map(t => String(t).trim().toLowerCase()).filter(Boolean)))
      : existing.tags;
    const updatedAt = Number(now) || Date.now();

    this.db.prepare(
      "UPDATE lessons SET rule=?, negative=?, kind=?, scope=?, applies=?, source=?, importance=?, tags_json=?, updated_at=? WHERE id=?",
    ).run(nextRule, nextNegative, nextKind, nextScope, nextApplies, nextSource, nextImportance, JSON.stringify(nextTags), updatedAt, cleanId);

    this._syncMirror();
    return {
      ok: true,
      lesson: {
        ...existing,
        rule: nextRule,
        negative: nextNegative,
        kind: nextKind,
        scope: nextScope,
        applies: nextApplies,
        source: nextSource,
        importance: nextImportance,
        tags: nextTags,
        updatedAt,
      },
    };
  }

  putSemantic(key, value, {
    scope = "global",
    confidence = 0.8,
    importance = 0.5,
    source = "system",
    tags = [],
    now = Date.now(),
  } = {}) {
    const cleanKey = String(key || "").trim();
    const cleanVal = String(value ?? "").trim();
    if (!cleanKey) return { ok: false, rejected: "empty_key", error: "semantic key is required" };
    if (containsInjection(cleanVal)) {
      return { ok: false, rejected: "prompt_injection", error: "prompt injection detected in semantic value" };
    }
    const canonScope = canonicalScope(scope);
    if (canonScope === null) {
      return { ok: false, rejected: "inadmissible_scope", error: `inadmissible scope: ${String(scope)}` };
    }

    const ts = Number(now) || Date.now();
    const existing = this.getSemantic(cleanKey);
    const previousValue = existing ? existing.value : null;
    const retiredEpisodeIds = [];

    if (existing && existing.value !== cleanVal) {
      const eps = this.db.prepare(
        "SELECT id, summary, scope FROM episodic_memories WHERE retired_at IS NULL ORDER BY created_at DESC",
      ).all();
      const retireStmt = this.db.prepare(
        "UPDATE episodic_memories SET retired_at = ?, retired_reason = ?, updated_at = ? WHERE id = ?",
      );
      for (const ep of eps) {
        if (retiredEpisodeIds.length >= MAX_RETIRED_EPISODES_PER_WRITE) break;
        if (ep.scope !== canonScope && ep.scope !== "global" && canonScope !== "global") continue;
        if (supersededValueIsAsserted(String(ep.summary || ""), cleanKey, existing.value)) {
          retireStmt.run(ts, `superseded:${cleanKey}`, ts, ep.id);
          retiredEpisodeIds.push(String(ep.id));
        }
      }
    }

    const safeTags = Array.isArray(tags) ? tags.map(t => String(t).trim().toLowerCase()).filter(Boolean) : [];
    const safeConf = Number.isFinite(Number(confidence)) ? Math.max(0, Math.min(1, Number(confidence))) : 0.8;
    const safeImp = Number.isFinite(Number(importance)) ? Math.max(0, Math.min(1, Number(importance))) : 0.5;
    this.db.prepare(
      "INSERT INTO semantic_memory(key, value, scope, confidence, importance, source, tags_json, created_at, updated_at, superseded_at, superseded_by) " +
      "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, NULL) " +
      "ON CONFLICT(key) DO UPDATE SET value=excluded.value, scope=excluded.scope, confidence=excluded.confidence, " +
      "importance=excluded.importance, source=excluded.source, tags_json=excluded.tags_json, updated_at=excluded.updated_at, " +
      "superseded_at=NULL, superseded_by=NULL",
    ).run(cleanKey, cleanVal, canonScope, safeConf, safeImp, String(source), JSON.stringify(safeTags), existing?.createdAt || ts, ts);

    return { ok: true, key: cleanKey, value: cleanVal, scope: canonScope, previousValue, retiredEpisodeIds };
  }

  getSemantic(key) {
    const row = this.db.prepare("SELECT * FROM semantic_memory WHERE key = ? AND superseded_at IS NULL").get(String(key || "").trim());
    if (!row) return null;
    return {
      key: String(row.key),
      value: String(row.value),
      scope: String(row.scope),
      confidence: Number(row.confidence ?? 0.8),
      importance: Number(row.importance ?? 0.5),
      source: String(row.source || "system"),
      tags: parseJsonSafe(row.tags_json, []),
      createdAt: Number(row.created_at || 0),
      updatedAt: Number(row.updated_at || 0),
      supersededAt: row.superseded_at == null ? null : Number(row.superseded_at),
    };
  }

  listSemantic({ prefix = "", scope, includeSuperseded = false } = {}) {
    const sql = includeSuperseded
      ? "SELECT * FROM semantic_memory ORDER BY updated_at DESC, key ASC"
      : "SELECT * FROM semantic_memory WHERE superseded_at IS NULL ORDER BY updated_at DESC, key ASC";
    let rows = this.db.prepare(sql).all().map(row => ({
      key: String(row.key),
      value: String(row.value),
      scope: String(row.scope),
      confidence: Number(row.confidence ?? 0.8),
      importance: Number(row.importance ?? 0.5),
      source: String(row.source || "system"),
      tags: parseJsonSafe(row.tags_json, []),
      createdAt: Number(row.created_at || 0),
      updatedAt: Number(row.updated_at || 0),
      supersededAt: row.superseded_at == null ? null : Number(row.superseded_at),
    }));
    if (prefix) rows = rows.filter(r => r.key.startsWith(prefix));
    if (scope !== undefined && scope !== null && scope !== "") {
      const target = canonicalScope(scope);
      if (target === null) return [];
      rows = rows.filter(r => r.scope === target);
    }
    return rows;
  }

  addEpisode({
    id,
    summary,
    sessionId = "",
    scope = "global",
    importance = 0.5,
    tags = ["episode"],
    source = "consolidation",
    createdAt = Date.now(),
  } = {}) {
    const cleanSummary = String(summary || "").trim();
    if (!cleanSummary) return { ok: false, rejected: "empty_summary", error: "episode summary is required" };
    if (containsInjection(cleanSummary)) {
      return { ok: false, rejected: "prompt_injection", error: "prompt injection detected in episode" };
    }
    const canonScope = canonicalScope(scope);
    if (canonScope === null) {
      return { ok: false, rejected: "inadmissible_scope", error: `inadmissible scope: ${String(scope)}` };
    }
    const epId = String(id || `ep_${crypto.randomBytes(6).toString("hex")}`);
    const ts = Number(createdAt) || Date.now();
    const safeImp = Number.isFinite(Number(importance)) ? Math.max(0, Math.min(1, Number(importance))) : 0.5;
    const safeTags = Array.isArray(tags) && tags.length > 0
      ? Array.from(new Set(tags.map(t => String(t).trim().toLowerCase()).filter(Boolean)))
      : ["episode"];

    this.db.prepare(
      "INSERT OR REPLACE INTO episodic_memories(id, summary, session_id, scope, importance, tags_json, source, created_at, updated_at, retired_at, retired_reason) " +
      "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, NULL)",
    ).run(epId, cleanSummary, String(sessionId || ""), canonScope, safeImp, JSON.stringify(safeTags), String(source), ts, ts);

    return {
      ok: true,
      episode: { id: epId, summary: cleanSummary, sessionId: String(sessionId || ""), scope: canonScope, importance: safeImp, tags: safeTags, source: String(source), createdAt: ts, updatedAt: ts, retiredAt: null },
    };
  }

  recall({ query = "", projectDir = "", sessionId = "", limit = 10, minGate = 0.50, now = Date.now(), decayRates = DEFAULT_DECAY_RATES } = {}) {
    const qTerms = terms(query);
    if (qTerms.size === 0) return [];
    const results = [];
    const consider = (kind, id, text, item, { itemTags, itemImportance, itemTs, itemSessionId = "" }) => {
      if (!projectScopeSatisfied(item.scope, projectDir)) return;
      const ev = lexicalEvidence(qTerms, text);
      if (!ev.admitted) return;
      const ageDays = Math.max(0, (now - (itemTs || now)) / MS_PER_DAY);
      const rate = effectiveDecayRate(itemTags, decayRates);
      const decayed = recallScore(ev.score, itemImportance, rate, ageDays);
      const ranked = rankScore(decayed, { importance: itemImportance, sameSession: Boolean(sessionId && itemSessionId === sessionId), ageDays });
      const daysUntil = daysToLine(0.7 + 0.3 * itemImportance, rate, ageDays, minGate);
      results.push({
        kind,
        id,
        text,
        scope: item.scope,
        score: ranked,
        relevance: ev.score,
        coverage: ev.coverage,
        decayState: decayState(daysUntil),
        daysToFade: daysUntil,
        item,
      });
    };

    for (const l of this.listLessons()) {
      consider("lesson", l.id, `${l.rule} ${l.negative}`.trim(), l, {
        itemTags: l.tags.length > 0 ? l.tags : [l.kind || "rule"],
        itemImportance: l.importance,
        itemTs: l.updatedAt || l.createdAt,
      });
    }
    for (const s of this.listSemantic()) {
      consider("semantic", s.key, `${s.key} ${s.value}`, s, {
        itemTags: s.tags.length > 0 ? s.tags : ["project"],
        itemImportance: s.importance,
        itemTs: s.updatedAt || s.createdAt,
      });
    }
    const eps = this.db.prepare("SELECT * FROM episodic_memories WHERE retired_at IS NULL").all();
    for (const r of eps) {
      const ep = {
        id: String(r.id),
        summary: String(r.summary),
        sessionId: String(r.session_id || ""),
        scope: String(r.scope || "global"),
        importance: Number(r.importance ?? 0.5),
        tags: parseJsonSafe(r.tags_json, ["episode"]),
        source: String(r.source || "consolidation"),
        createdAt: Number(r.created_at || 0),
        updatedAt: Number(r.updated_at || 0),
      };
      consider("episode", ep.id, ep.summary, ep, {
        itemTags: ep.tags,
        itemImportance: ep.importance,
        itemTs: ep.updatedAt || ep.createdAt,
        itemSessionId: ep.sessionId,
      });
    }
    results.sort((a, b) => (b.score - a.score) || (b.relevance - a.relevance));
    return results.slice(0, Math.max(1, Number(limit) || 10));
  }

  recordReceipt(lessonId, { sessionId = "", tier = "", projectDir = "", query = "", injectedAt = Date.now() } = {}) {
    const qHash = query ? crypto.createHash("sha256").update(String(query)).digest("hex").slice(0, 16) : "";
    this.db.prepare(
      "INSERT INTO injection_receipts(lesson_id, session_id, tier, project_dir, query_hash, injected_at) VALUES (?, ?, ?, ?, ?, ?)",
    ).run(String(lessonId), String(sessionId || ""), String(tier || ""), String(projectDir || ""), qHash, Number(injectedAt) || Date.now());
  }

  renderLessonTiers({
    query = "",
    projectDir = "",
    sessionId = "",
    rulesBudgetChars = 4000,
    findingsBudgetChars = 2500,
    recordReceipts = true,
    now = Date.now(),
  } = {}) {
    const scoped = this.listLessons().filter(l => projectScopeSatisfied(l.scope, projectDir));
    const qTerms = terms(query);

    const scoreLesson = l => {
      const txt = l.negative ? `${l.rule} ${l.negative}` : l.rule;
      const ev = qTerms.size > 0 ? lexicalEvidence(qTerms, txt) : { matched: [], coverage: 0, score: 0, admitted: false };
      return { lesson: l, ev };
    };

    const formatLine = l => {
      const neg = l.negative ? ` (avoid: ${l.negative})` : "";
      const scopeTag = l.scope !== "global" ? ` [${l.scope}]` : "";
      return `- ${l.rule}${neg}${scopeTag}`;
    };

    // Skip-over-oversized 预算装箱器：遇到超长条目时跳过并继续装入后续可容纳的较短条目
    const packBudget = (rankedItems, budget) => {
      const chosen = [];
      const omitted = [];
      const lines = [];
      let used = 0;
      for (const entry of rankedItems) {
        const line = formatLine(entry.lesson);
        const cost = line.length + (lines.length > 0 ? 1 : 0);
        if (used + cost <= budget) {
          chosen.push(entry.lesson);
          lines.push(line);
          used += cost;
        } else {
          omitted.push(entry.lesson);
        }
      }
      return { chosen, omitted, text: lines.join("\n"), usedChars: used };
    };

    const alwaysScored = scoped
      .filter(l => l.applies === "always")
      .map(scoreLesson)
      .sort((a, b) =>
        (b.ev.score - a.ev.score) ||
        (Number(b.lesson.source === "user_explicit") - Number(a.lesson.source === "user_explicit")) ||
        (b.lesson.importance - a.lesson.importance) ||
        (a.lesson.createdAt - b.lesson.createdAt),
      );

    const onTopicScored = scoped
      .filter(l => l.applies !== "always")
      .map(scoreLesson);

    const anyRequestOverlap = qTerms.size > 0 && onTopicScored.some(s => s.ev.matched.length > 0);
    const withheldOnTopic = !anyRequestOverlap;
    const eligibleOnTopic = anyRequestOverlap
      ? onTopicScored
          .filter(s => s.ev.matched.length > 0)
          .sort((a, b) => (b.ev.score - a.ev.score) || (b.ev.coverage - a.ev.coverage) || (b.lesson.importance - a.lesson.importance))
      : [];

    const rulesPack = packBudget(alwaysScored, Math.max(0, Number(rulesBudgetChars) || 0));
    const findingsPack = packBudget(eligibleOnTopic, Math.max(0, Number(findingsBudgetChars) || 0));

    if (recordReceipts) {
      for (const l of rulesPack.chosen) {
        this.recordReceipt(l.id, { sessionId, tier: "rules", projectDir, query, injectedAt: now });
      }
      for (const l of findingsPack.chosen) {
        this.recordReceipt(l.id, { sessionId, tier: "findings", projectDir, query, injectedAt: now });
      }
    }

    const omissionParts = [];
    if (rulesPack.omitted.length > 0) omissionParts.push(`${rulesPack.omitted.length} standing rule(s) omitted due to budget`);
    if (findingsPack.omitted.length > 0) omissionParts.push(`${findingsPack.omitted.length} on-topic finding(s) omitted due to budget`);
    const omissionNotice = omissionParts.length > 0 ? `[memory budget notice: ${omissionParts.join("; ")}]` : "";

    const sections = [];
    if (rulesPack.text) sections.push(`## Standing Rules\n${rulesPack.text}`);
    if (findingsPack.text) sections.push(`## Relevant Findings\n${findingsPack.text}`);
    if (omissionNotice) sections.push(omissionNotice);

    return {
      rulesText: rulesPack.text,
      findingsText: findingsPack.text,
      combinedText: sections.join("\n\n"),
      injectedRules: rulesPack.chosen,
      injectedFindings: findingsPack.chosen,
      injectedIds: [...rulesPack.chosen.map(l => l.id), ...findingsPack.chosen.map(l => l.id)],
      omittedRules: rulesPack.omitted,
      omittedFindings: findingsPack.omitted,
      omissionNotice,
      withheldOnTopic,
    };
  }

  status({ now = Date.now(), minGate = 0.50, decayRates = DEFAULT_DECAY_RATES } = {}) {
    const lessons = this.listLessons();
    const semantic = this.listSemantic();
    const epLive = Number(this.db.prepare("SELECT COUNT(*) AS c FROM episodic_memories WHERE retired_at IS NULL").get()?.c || 0);
    const epRetired = Number(this.db.prepare("SELECT COUNT(*) AS c FROM episodic_memories WHERE retired_at IS NOT NULL").get()?.c || 0);
    const receipts = Number(this.db.prepare("SELECT COUNT(*) AS c FROM injection_receipts").get()?.c || 0);
    const decayBands = { strong: 0, fading: 0, faded: 0 };
    for (const l of lessons) {
      const ageDays = Math.max(0, (now - (l.updatedAt || l.createdAt || now)) / MS_PER_DAY);
      const rate = effectiveDecayRate(l.tags.length > 0 ? l.tags : [l.kind || "rule"], decayRates);
      const band = decayState(daysToLine(0.7 + 0.3 * l.importance, rate, ageDays, minGate));
      decayBands[band]++;
    }
    return {
      dbPath: this.dbPath,
      mirrorPath: this.mirrorPath,
      lessonsCount: lessons.length,
      alwaysCount: lessons.filter(l => l.applies === "always").length,
      onTopicCount: lessons.filter(l => l.applies !== "always").length,
      semanticCount: semantic.length,
      episodesLive: epLive,
      episodesRetired: epRetired,
      receiptsCount: receipts,
      decayBands,
    };
  }

  close() {
    try { this.db.close(); } catch {}
  }
}
