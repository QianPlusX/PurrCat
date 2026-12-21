// PurrCat 离线记忆做梦引擎（Pure-Code Deterministic Propose Mode + 抗幻觉闸门）
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import {lexicalEvidence, relevanceTokens, terms} from "./memory-scoring.mjs";

export const MIN_HOURS_BETWEEN_RUNS = 24;
export const MIN_NEW_LESSONS = 20;
export const MIN_NEW_SESSIONS = 5;
export const PROPOSALS_CAP = 500;
export const RETIRE_IDLE_DAYS = 30;
export const MAX_MERGE_GROUP_SIZE = 8;
export const MAX_MERGED_CHARS = 2000;
export const DREAM_PROPOSALS_KEY = "memory_dream:proposals";
export const DREAM_STATE_KEY = "memory_dream:state";

const MS_PER_HOUR = 3_600_000;
const MS_PER_DAY = 86_400_000;
const LOCK_STALE_MS = 15 * 60 * 1000;

const SAFETY_RULE_RE = new RegExp(
  "(?:\\b(?:never\\s+(?:delete|force[- ]?push|drop|expose|commit|leak|bypass|disable)|" +
  "do\\s+not\\s+(?:delete|expose|commit|leak|bypass|disable|force[- ]?push)|" +
  "credential|credentials|secret|secrets|password|api[_ -]?key|private[_ -]?key|" +
  "sandbox|permission|fail[- ]?closed|security|safety|rm\\s+-rf|drop\\s+table|" +
  "production\\s+(?:db|database|data)|destructive|backup\\s+before)\\b|" +
  "严禁|禁止|不可删除|安全红线|凭据|密钥|私钥|密码|生产环境|沙箱|权限校验)",
  "i",
);

const PROCEDURE_RE = new RegExp(
  "(?:\\b(?:step\\s*\\d+|first\\b[^.\\n]{1,60}\\bthen\\b|run\\s+|execute\\s+|verify\\s+|" +
  "deploy\\s+|build\\s+|before\\s+(?:committing|merging|deploying|releasing)|" +
  "after\\s+(?:editing|changing|updating)|pipeline|workflow|checklist|playbook|script|command)\\b|" +
  "->|=>|步骤|首先|然后|执行|验证|构建|部署|工作流|流水线|检查清单)",
  "i",
);

const NOT_CLAUSE_RE = /(?:^|[\s,.;:!?])(?:never|don't|do\s+not|must\s+not|should\s+not|avoid|without|no\s+|不要|禁止|绝不|别用|不可)([^,.;!?\n]{2,64})/gi;

export function isSafetyRule(lesson) {
  if (!lesson || typeof lesson !== "object") return false;
  if (String(lesson.kind || "").toLowerCase() === "safety") return true;
  if (Array.isArray(lesson.tags) && lesson.tags.some(t => String(t).toLowerCase() === "safety" || String(t).toLowerCase() === "security")) {
    return true;
  }
  const combined = `${lesson.rule || ""} ${lesson.negative || ""}`;
  return SAFETY_RULE_RE.test(combined);
}

export function isProcedure(lesson) {
  if (!lesson || typeof lesson !== "object") return false;
  if (String(lesson.kind || "").toLowerCase() === "procedure") return true;
  if (Array.isArray(lesson.tags) && lesson.tags.some(t => String(t).toLowerCase() === "procedure" || String(t).toLowerCase() === "workflow")) {
    return true;
  }
  return PROCEDURE_RE.test(String(lesson.rule || ""));
}

function extractNotClauses(lesson) {
  const clauses = [];
  if (lesson.negative && String(lesson.negative).trim()) {
    clauses.push(String(lesson.negative).normalize("NFKC").toLowerCase().replace(/\s+/g, " ").trim());
  }
  const text = String(lesson.rule || "").normalize("NFKC").toLowerCase();
  NOT_CLAUSE_RE.lastIndex = 0;
  let m;
  while ((m = NOT_CLAUSE_RE.exec(text)) !== null) {
    const norm = m[0].replace(/\s+/g, " ").trim();
    if (norm) clauses.push(norm);
  }
  return clauses.sort();
}

function hasDistinctNotClauses(a, b) {
  const na = extractNotClauses(a);
  const nb = extractNotClauses(b);
  if (na.length === 0 && nb.length === 0) return false;
  if (na.length !== nb.length) return true;
  for (let i = 0; i < na.length; i++) {
    if (na[i] !== nb[i]) return true;
  }
  return false;
}

function acquireLockfile(lockPath, nowMs) {
  const tryCreate = () => {
    const fd = fs.openSync(lockPath, fs.constants.O_CREAT | fs.constants.O_EXCL | fs.constants.O_WRONLY, 0o600);
    try {
      fs.writeSync(fd, JSON.stringify({ pid: process.pid, ts: nowMs }));
    } finally {
      fs.closeSync(fd);
    }
    return true;
  };
  try {
    return tryCreate();
  } catch (err) {
    if (err?.code !== "EEXIST") return false;
    try {
      const st = fs.statSync(lockPath);
      if (nowMs - st.mtimeMs > LOCK_STALE_MS) {
        fs.unlinkSync(lockPath);
        return tryCreate();
      }
    } catch {}
    return false;
  }
}

function releaseLockfile(lockPath) {
  try { fs.unlinkSync(lockPath); } catch {}
}

/**
 * 纯代码抗幻觉提案闸门：
 * 依次校验 unread_id / not_live / protected_row / safety_rule / new_content_word /
 * row_in_another_proposal / empty_merge / too_large。
 */
export function gateProposal(proposal, ctx = {}) {
  if (!proposal || typeof proposal !== "object") {
    return { allowed: false, reason: "empty_merge" };
  }
  const readIds = ctx.readIds instanceof Set ? ctx.readIds : new Set(ctx.readIds || []);
  const liveById = ctx.liveById instanceof Map ? ctx.liveById : new Map();
  const claimedRowIds = ctx.claimedRowIds instanceof Set ? ctx.claimedRowIds : new Set();
  const maxGroupSize = Number(ctx.maxGroupSize) > 0 ? Number(ctx.maxGroupSize) : MAX_MERGE_GROUP_SIZE;

  const sourceIds = Array.isArray(proposal.sourceIds) ? proposal.sourceIds.map(String) : [];
  const targetIds = Array.isArray(proposal.targetIds) ? proposal.targetIds.map(String) : [];
  const allRefIds = Array.from(new Set([...sourceIds, ...targetIds, ...(proposal.leaderId ? [String(proposal.leaderId)] : [])]));
  const kind = String(proposal.kind || "");

  if (allRefIds.length === 0) {
    return { allowed: false, reason: "empty_merge" };
  }
  if (kind !== "skillify" && sourceIds.length > maxGroupSize) {
    return { allowed: false, reason: "too_large", details: { count: sourceIds.length, maxGroupSize } };
  }
  if (typeof proposal.mergedText === "string" && proposal.mergedText.length > MAX_MERGED_CHARS) {
    return { allowed: false, reason: "too_large", details: { length: proposal.mergedText.length, max: MAX_MERGED_CHARS } };
  }

  for (const id of allRefIds) {
    if (!readIds.has(id)) return { allowed: false, reason: "unread_id", details: { id } };
  }
  for (const id of allRefIds) {
    if (!liveById.has(id)) return { allowed: false, reason: "not_live", details: { id } };
  }

  // 所有会被删除、修改或降级的目标行必须通过 L1 user_explicit 与安全规则保护
  const mutatedIds = kind === "skillify" ? [] : targetIds;
  for (const id of mutatedIds) {
    const row = liveById.get(id);
    if (row?.source === "user_explicit") {
      return { allowed: false, reason: "protected_row", details: { id } };
    }
    if (row && isSafetyRule(row) && (kind === "retire_unused" || kind === "legacy_tier" || kind === "exact_copy" || kind === "near_duplicate")) {
      return { allowed: false, reason: "safety_rule", details: { id } };
    }
  }

  const expectsMergeText = proposal.mergedText !== undefined && proposal.mergedText !== null;
  if (expectsMergeText) {
    const merged = String(proposal.mergedText).trim();
    if (!merged) return { allowed: false, reason: "empty_merge" };
    const sourceUnion = new Set();
    for (const id of sourceIds) {
      const row = liveById.get(id);
      const txt = row ? `${row.rule || row.value || ""} ${row.negative || ""}` : "";
      for (const tok of relevanceTokens(txt)) sourceUnion.add(tok);
    }
    const mergedToks = relevanceTokens(merged);
    if (mergedToks.size === 0) return { allowed: false, reason: "empty_merge" };
    for (const tok of mergedToks) {
      if (!sourceUnion.has(tok)) {
        return { allowed: false, reason: "new_content_word", details: { token: tok } };
      }
    }
  }

  for (const id of mutatedIds) {
    if (claimedRowIds.has(id)) {
      return { allowed: false, reason: "row_in_another_proposal", details: { id } };
    }
  }
  return { allowed: true, reason: null };
}

// ── 7 类纯代码确定性候选发现器 ──

function normalizeRuleText(text) {
  return String(text || "").normalize("NFKC").toLowerCase().replace(/\s+/g, " ").trim();
}

function chooseLeader(group) {
  return [...group].sort((a, b) =>
    (Number(b.source === "user_explicit") - Number(a.source === "user_explicit")) ||
    (Number(b.applies === "always") - Number(a.applies === "always")) ||
    (b.importance - a.importance) ||
    (a.createdAt - b.createdAt) ||
    a.id.localeCompare(b.id),
  )[0];
}

function jaccardAndLexicalSimilarity(ruleA, ruleB) {
  const ta = terms(ruleA);
  const tb = terms(ruleB);
  if (ta.size === 0 || tb.size === 0) return 0;
  let inter = 0;
  for (const t of ta) if (tb.has(t)) inter++;
  const union = ta.size + tb.size - inter;
  const jaccard = union > 0 ? inter / union : 0;
  const evAB = lexicalEvidence(ta, ruleB);
  const evBA = lexicalEvidence(tb, ruleA);
  const minCov = Math.min(evAB.coverage, evBA.coverage);
  return Math.max(jaccard, (jaccard + minCov) / 2);
}

function makeProposalId(kind, ids) {
  const digest = crypto.createHash("sha256").update(`${kind}:${ids.slice().sort().join(",")}`).digest("hex").slice(0, 12);
  return `drm_${kind}_${digest}`;
}

function findExactCopies(lessons) {
  const groups = new Map();
  for (const l of lessons) {
    const key = `${l.scope}\0${normalizeRuleText(l.rule)}\0${normalizeRuleText(l.negative)}`;
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key).push(l);
  }
  const out = [];
  for (const group of groups.values()) {
    if (group.length < 2) continue;
    const leader = chooseLeader(group);
    const followers = group.filter(l => l.id !== leader.id && l.source !== "user_explicit" && !isSafetyRule(l));
    if (followers.length === 0) continue;
    const sourceIds = [leader.id, ...followers.map(f => f.id)];
    const targetIds = followers.map(f => f.id);
    out.push({
      id: makeProposalId("exact_copy", sourceIds),
      kind: "exact_copy",
      scope: leader.scope,
      summary: `Merge ${followers.length} exact duplicate lesson(s) into ${leader.id}`,
      sourceIds,
      targetIds,
      leaderId: leader.id,
      mergedText: leader.rule,
      reason: "exact normalized rule & negative match",
    });
  }
  return out;
}

function findNearDuplicates(lessons, alreadyConsumedIds) {
  const byScope = new Map();
  for (const l of lessons) {
    if (alreadyConsumedIds.has(l.id)) continue;
    if (!byScope.has(l.scope)) byScope.set(l.scope, []);
    byScope.get(l.scope).push(l);
  }
  const out = [];
  const used = new Set();
  for (const [scope, list] of byScope.entries()) {
    for (let i = 0; i < list.length; i++) {
      if (used.has(list[i].id)) continue;
      const cluster = [list[i]];
      for (let j = i + 1; j < list.length; j++) {
        if (used.has(list[j].id)) continue;
        if (hasDistinctNotClauses(list[i], list[j])) continue;
        const sim = jaccardAndLexicalSimilarity(list[i].rule, list[j].rule);
        if (sim >= 0.85) {
          cluster.push(list[j]);
        }
      }
      if (cluster.length < 2) continue;
      const leader = chooseLeader(cluster);
      const followers = cluster.filter(l => l.id !== leader.id && l.source !== "user_explicit" && !isSafetyRule(l));
      if (followers.length === 0) continue;
      for (const item of cluster) used.add(item.id);
      const sourceIds = [leader.id, ...followers.map(f => f.id)];
      out.push({
        id: makeProposalId("near_duplicate", sourceIds),
        kind: "near_duplicate",
        scope,
        summary: `Deduplicate ${followers.length} near-duplicate lesson(s) into ${leader.id}`,
        sourceIds,
        targetIds: followers.map(f => f.id),
        leaderId: leader.id,
        mergedText: leader.rule,
        reason: "lexical similarity >= 0.85 with compatible NOT-clauses",
      });
    }
  }
  return out;
}

const DURABLE_PROJECT_KEY_RE = /(?:decision|rule|gate|policy|convention|invariant|standard|architecture)/i;
const TRANSIENT_KEY_RE = /^project\.(?:pr|pull_request|sha|commit|branch|wip|status|progress|current_task|todo|ticket|issue|build_status|last_error|active_)/i;
const TRANSIENT_VALUE_RE = /(?:#\d+|\bpr\s*#?\d+|\b[0-9a-f]{7,40}\b|\b(?:feature|fix|hotfix|wip|chore)\/[a-z0-9._-]+|\b(?:in_progress|pending_review|wip)\b)/i;

function findWorkState(semantics) {
  const out = [];
  for (const s of semantics) {
    if (!String(s.key || "").startsWith("project.")) continue;
    const hasDigits = /\d/.test(s.key) || /\d/.test(s.value);
    if (DURABLE_PROJECT_KEY_RE.test(s.key) && !hasDigits) continue;
    const isTransient = TRANSIENT_KEY_RE.test(s.key) || TRANSIENT_VALUE_RE.test(s.value);
    if (!isTransient) continue;
    const refId = `sem:${s.key}`;
    out.push({
      id: makeProposalId("work_state", [refId]),
      kind: "work_state",
      scope: s.scope,
      summary: `Retire transient work-state semantic key ${s.key}`,
      sourceIds: [refId],
      targetIds: [refId],
      leaderId: null,
      mergedText: null,
      reason: "transient project PR/SHA/branch/status state",
    });
  }
  return out;
}

function extractFamilyStem(rule) {
  const norm = normalizeRuleText(rule);
  const m1 = norm.match(/^([a-z\u4e00-\u9fff][a-z0-9_\-\u4e00-\u9fff]{1,24})[\s_-]*#?(\d+)[\s:.\-]/i);
  if (m1) return m1[1].trim();
  const m2 = norm.match(/^第\s*(\d+)\s*([步条项点])/);
  if (m2) return `第N${m2[2]}`;
  return "";
}

function findNumberedFamilies(lessons) {
  const buckets = new Map();
  for (const l of lessons) {
    const stem = extractFamilyStem(l.rule);
    if (!stem) continue;
    const key = `${l.scope}\0${stem}`;
    if (!buckets.has(key)) buckets.set(key, []);
    buckets.get(key).push(l);
  }
  const out = [];
  for (const [key, group] of buckets.entries()) {
    if (group.length < 3) continue;
    const scope = key.split("\0")[0];
    const stem = key.split("\0")[1];
    const leader = chooseLeader(group);
    const mutable = group.filter(l => l.id !== leader.id && l.source !== "user_explicit" && !isSafetyRule(l));
    if (mutable.length < 2) continue;
    const sourceIds = [leader.id, ...mutable.map(m => m.id)];
    out.push({
      id: makeProposalId("numbered_family", sourceIds),
      kind: "numbered_family",
      scope,
      summary: `Consolidate ${sourceIds.length} numbered '${stem}' lessons`,
      sourceIds,
      targetIds: mutable.map(m => m.id),
      leaderId: leader.id,
      mergedText: leader.rule,
      reason: `numbered family '${stem}' with ${sourceIds.length} items`,
    });
  }
  return out;
}

function findLegacyTiers(lessons) {
  const out = [];
  for (const l of lessons) {
    if (l.applies !== "always") continue;
    if (l.source === "user_explicit") continue;
    if (isSafetyRule(l)) continue;
    out.push({
      id: makeProposalId("legacy_tier", [l.id]),
      kind: "legacy_tier",
      scope: l.scope,
      summary: `Downgrade agent-inferred standing rule ${l.id} to on_topic`,
      sourceIds: [l.id],
      targetIds: [l.id],
      leaderId: l.id,
      mergedText: null,
      reason: `non-user_explicit (${l.source}) standing rule`,
    });
  }
  return out;
}

function findSkillifyClusters(lessons) {
  const byScope = new Map();
  for (const l of lessons) {
    if (!byScope.has(l.scope)) byScope.set(l.scope, []);
    byScope.get(l.scope).push(l);
  }
  const out = [];
  for (const [scope, list] of byScope.entries()) {
    if (list.length < 5) continue;
    const tokenSets = list.map(l => relevanceTokens(l.rule));
    const visited = new Set();
    for (let i = 0; i < list.length; i++) {
      if (visited.has(i) || tokenSets[i].size === 0) continue;
      const clusterIdx = [i];
      visited.add(i);
      // 广度扩展共享主题词的规则簇
      for (let q = 0; q < clusterIdx.length; q++) {
        const curToks = tokenSets[clusterIdx[q]];
        for (let j = 0; j < list.length; j++) {
          if (visited.has(j) || tokenSets[j].size === 0) continue;
          let inter = 0;
          for (const t of curToks) if (tokenSets[j].has(t)) inter++;
          const overlap = inter / Math.min(curToks.size, tokenSets[j].size);
          if ((inter >= 2 && overlap >= 0.2) || overlap >= 0.35) {
            visited.add(j);
            clusterIdx.push(j);
          }
        }
      }
      if (clusterIdx.length < 5) continue;
      const cluster = clusterIdx.map(idx => list[idx]);
      const procCount = cluster.filter(isProcedure).length;
      if (procCount / cluster.length < 0.6) continue;
      const sourceIds = cluster.map(l => l.id);
      out.push({
        id: makeProposalId("skillify", sourceIds),
        kind: "skillify",
        scope,
        summary: `Crystallize ${cluster.length} clustered procedural lessons (${Math.round((procCount / cluster.length) * 100)}% procedural) into a pending skill`,
        sourceIds,
        targetIds: [],
        leaderId: null,
        mergedText: null,
        reason: `${cluster.length} clustered lessons with ${procCount}/${cluster.length} procedures`,
      });
    }
  }
  return out;
}

function findRetireUnused(lessons, store, nowMs) {
  const totalReceipts = Number(store.db.prepare("SELECT COUNT(*) AS c FROM injection_receipts").get()?.c || 0);
  if (totalReceipts <= 0) return [];
  const cutoff = nowMs - RETIRE_IDLE_DAYS * MS_PER_DAY;
  const recentRows = store.db.prepare("SELECT DISTINCT lesson_id FROM injection_receipts WHERE injected_at >= ?").all(cutoff);
  const recentIds = new Set(recentRows.map(r => String(r.lesson_id)));

  const out = [];
  for (const l of lessons) {
    if (l.applies !== "on_topic") continue;
    if (l.source === "user_explicit") continue;
    if (isSafetyRule(l)) continue;
    const ageDays = (nowMs - (l.updatedAt || l.createdAt || nowMs)) / MS_PER_DAY;
    if (ageDays < RETIRE_IDLE_DAYS) continue;
    if (recentIds.has(l.id)) continue;
    out.push({
      id: makeProposalId("retire_unused", [l.id]),
      kind: "retire_unused",
      scope: l.scope,
      summary: `Retire unused on_topic lesson ${l.id} (idle >= ${RETIRE_IDLE_DAYS}d)`,
      sourceIds: [l.id],
      targetIds: [l.id],
      leaderId: null,
      mergedText: null,
      reason: `idle ${Math.floor(ageDays)}d with receipt coverage and zero recent injections`,
    });
  }
  return out;
}

// ── 提案持久化、离线做梦调度与审批生命周期 ──

function loadProposals(store) {
  const raw = store.getMeta(DREAM_PROPOSALS_KEY);
  if (!raw) return [];
  try {
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

function saveProposals(store, proposals, nowMs = Date.now()) {
  let list = Array.isArray(proposals) ? proposals : [];
  if (list.length > PROPOSALS_CAP) {
    // 优先裁剪已处理的旧提案，仍超限时裁剪最旧待审提案
    const pending = list.filter(p => p.status === "pending");
    const resolved = list.filter(p => p.status !== "pending");
    const keepResolved = Math.max(0, PROPOSALS_CAP - pending.length);
    list = [
      ...resolved.slice(resolved.length - keepResolved),
      ...pending.slice(Math.max(0, pending.length - PROPOSALS_CAP)),
    ];
  }
  store.setMeta(DREAM_PROPOSALS_KEY, JSON.stringify(list), nowMs);
  return list;
}

function loadDreamState(store) {
  const raw = store.getMeta(DREAM_STATE_KEY);
  if (!raw) return { lastRunAt: 0, lastAutoRunDate: "", lastLessonCount: 0 };
  try {
    const parsed = JSON.parse(raw);
    return {
      lastRunAt: Number(parsed?.lastRunAt || 0),
      lastAutoRunDate: String(parsed?.lastAutoRunDate || ""),
      lastLessonCount: Number(parsed?.lastLessonCount || 0),
    };
  } catch {
    return { lastRunAt: 0, lastAutoRunDate: "", lastLessonCount: 0 };
  }
}

function buildLiveContext(store, existingProposals = []) {
  const lessons = store.listLessons();
  const semantics = store.listSemantic();
  const liveById = new Map();
  const readIds = new Set();
  for (const l of lessons) {
    liveById.set(l.id, l);
    readIds.add(l.id);
  }
  for (const s of semantics) {
    const refId = `sem:${s.key}`;
    liveById.set(refId, s);
    readIds.add(refId);
  }
  const claimedRowIds = new Set();
  for (const p of existingProposals) {
    if (p.status !== "pending" || p.kind === "skillify") continue;
    for (const id of (Array.isArray(p.targetIds) ? p.targetIds : [])) {
      claimedRowIds.add(String(id));
    }
  }
  return { lessons, semantics, liveById, readIds, claimedRowIds };
}

/**
 * 确定性离线做梦入口（Propose Mode）：
 * - Gate 3 (idle): isPersonTurnRunning() 为真时绝不运行（即使 force=true）
 * - Gate 1 (schedule): 每日最多 1 次自动运行且距上次 >= 24h（force=true 可绕过）
 * - Gate 2 (volume): 新增规则 >= 20 或新增会话 >= 5（force=true 可绕过）
 * - 文件锁：<baseDir>/memory-dream.lock（防并发，finally 必释放）
 */
export function runMemoryDream(store, {
  force = false,
  now = Date.now(),
  isPersonTurnRunning = () => false,
  newSessionsCount = 0,
} = {}) {
  const nowMs = Number(now) || Date.now();
  if (typeof isPersonTurnRunning === "function" && isPersonTurnRunning()) {
    return { ok: false, skipped: true, reason: "person_turn_running" };
  }

  const state = loadDreamState(store);
  const todayUtc = new Date(nowMs).toISOString().slice(0, 10);
  const lessonsNow = store.listLessons();

  if (!force) {
    if (state.lastAutoRunDate === todayUtc) {
      return { ok: false, skipped: true, reason: "daily_auto_cap" };
    }
    if (state.lastRunAt > 0 && (nowMs - state.lastRunAt) < MIN_HOURS_BETWEEN_RUNS * MS_PER_HOUR) {
      return { ok: false, skipped: true, reason: "min_hours_not_elapsed" };
    }
    const newLessons = Math.max(0, lessonsNow.length - state.lastLessonCount);
    const newSessions = Math.max(0, Number(newSessionsCount) || 0);
    if (newLessons < MIN_NEW_LESSONS && newSessions < MIN_NEW_SESSIONS) {
      return { ok: false, skipped: true, reason: "insufficient_new_activity", newLessons, newSessions };
    }
  }

  const lockPath = path.join(store.baseDir, "memory-dream.lock");
  if (!acquireLockfile(lockPath, nowMs)) {
    return { ok: false, skipped: true, reason: "lock_busy" };
  }

  try {
    const existing = loadProposals(store);
    const existingIds = new Set(existing.map(p => p.id));
    const { lessons, semantics, liveById, readIds, claimedRowIds } = buildLiveContext(store, existing);

    const exact = findExactCopies(lessons);
    const exactConsumed = new Set(exact.flatMap(p => p.targetIds));
    const near = findNearDuplicates(lessons, exactConsumed);
    const workState = findWorkState(semantics);
    const numbered = findNumberedFamilies(lessons);
    const legacy = findLegacyTiers(lessons);
    const skillify = findSkillifyClusters(lessons);
    const unused = findRetireUnused(lessons, store, nowMs);

    const allCandidates = [...exact, ...near, ...workState, ...numbered, ...legacy, ...skillify, ...unused];
    const accepted = [];
    const rejected = [];
    const finderCounts = {
      exact_copy: exact.length,
      near_duplicate: near.length,
      work_state: workState.length,
      numbered_family: numbered.length,
      legacy_tier: legacy.length,
      skillify: skillify.length,
      retire_unused: unused.length,
    };

    for (const cand of allCandidates) {
      if (existingIds.has(cand.id)) continue;
      const verdict = gateProposal(cand, { readIds, liveById, claimedRowIds });
      if (!verdict.allowed) {
        rejected.push({ id: cand.id, kind: cand.kind, reason: verdict.reason });
        continue;
      }
      const record = {
        ...cand,
        status: "pending",
        staleReason: null,
        createdAt: nowMs,
        resolvedAt: null,
      };
      accepted.push(record);
      existingIds.add(record.id);
      if (record.kind !== "skillify") {
        for (const tid of record.targetIds) claimedRowIds.add(String(tid));
      }
    }

    const updated = saveProposals(store, [...existing, ...accepted], nowMs);
    store.setMeta(DREAM_STATE_KEY, JSON.stringify({
      lastRunAt: nowMs,
      lastAutoRunDate: force ? state.lastAutoRunDate : todayUtc,
      lastLessonCount: lessons.length,
    }), nowMs);

    return {
      ok: true,
      skipped: false,
      proposalsAdded: accepted.length,
      proposals: accepted,
      rejectedProposals: rejected,
      totalPending: updated.filter(p => p.status === "pending").length,
      finderCounts,
    };
  } finally {
    releaseLockfile(lockPath);
  }
}

export function listDreamProposals(store, { status } = {}) {
  const all = loadProposals(store);
  if (!status) return all;
  const s = String(status).trim().toLowerCase();
  return all.filter(p => String(p.status || "").toLowerCase() === s);
}

/** 重新核验所有待审提案是否仍满足实时存储状态与抗幻觉闸门，失效提案标记为 stale。 */
export function recheckProposals(store, { now = Date.now() } = {}) {
  const all = loadProposals(store);
  const { liveById } = buildLiveContext(store, []);
  const claimedRowIds = new Set();
  let valid = 0;
  let stale = 0;
  const next = all.map(p => {
    if (p.status !== "pending") return p;
    const propReadIds = new Set([
      ...liveById.keys(),
      ...(Array.isArray(p.sourceIds) ? p.sourceIds.map(String) : []),
      ...(Array.isArray(p.targetIds) ? p.targetIds.map(String) : []),
      ...(p.leaderId ? [String(p.leaderId)] : []),
    ]);
    const verdict = gateProposal(p, { readIds: propReadIds, liveById, claimedRowIds });
    if (!verdict.allowed) {
      stale++;
      return { ...p, status: "stale", staleReason: verdict.reason };
    }
    valid++;
    if (p.kind !== "skillify") {
      for (const tid of (Array.isArray(p.targetIds) ? p.targetIds : [])) claimedRowIds.add(String(tid));
    }
    return p;
  });
  saveProposals(store, next, now);
  return { total: valid + stale, valid, stale };
}

export function approveDreamProposal(store, proposalId, { now = Date.now() } = {}) {
  const all = loadProposals(store);
  const idx = all.findIndex(p => p.id === proposalId);
  if (idx < 0) return { ok: false, error: "proposal_not_found" };
  const prop = all[idx];
  if (prop.status !== "pending") return { ok: false, error: `proposal_not_pending:${prop.status}` };

  // 执行前再次通过抗幻觉闸门（防 TOCTOU）
  const { liveById } = buildLiveContext(store, []);
  const propReadIds = new Set([
    ...liveById.keys(),
    ...(Array.isArray(prop.sourceIds) ? prop.sourceIds.map(String) : []),
    ...(Array.isArray(prop.targetIds) ? prop.targetIds.map(String) : []),
    ...(prop.leaderId ? [String(prop.leaderId)] : []),
  ]);
  const verdict = gateProposal(prop, { readIds: propReadIds, liveById, claimedRowIds: new Set() });
  if (!verdict.allowed) {
    all[idx] = { ...prop, status: "stale", staleReason: verdict.reason };
    saveProposals(store, all, now);
    return { ok: false, error: `gate_refused:${verdict.reason}` };
  }

  let suggestedSkillDraft = null;
  if (prop.kind === "exact_copy" || prop.kind === "near_duplicate" || prop.kind === "numbered_family") {
    for (const tid of prop.targetIds) store.removeLesson(tid);
  } else if (prop.kind === "legacy_tier") {
    for (const tid of prop.targetIds) store.editLesson(tid, { applies: "on_topic" }, { now });
  } else if (prop.kind === "retire_unused") {
    for (const tid of prop.targetIds) store.removeLesson(tid);
  } else if (prop.kind === "work_state") {
    for (const tid of prop.targetIds) {
      const semKey = tid.startsWith("sem:") ? tid.slice(4) : tid;
      store.db.prepare("UPDATE semantic_memory SET superseded_at = ?, superseded_by = ? WHERE key = ?")
        .run(Number(now) || Date.now(), "memory_dream:work_state", semKey);
    }
  } else if (prop.kind === "skillify") {
    const sourceRules = prop.sourceIds.map(id => liveById.get(id)?.rule).filter(Boolean);
    suggestedSkillDraft = {
      scope: prop.scope,
      sourceIds: prop.sourceIds,
      steps: sourceRules,
    };
  }

  all[idx] = { ...prop, status: "approved", resolvedAt: Number(now) || Date.now() };
  saveProposals(store, all, now);
  return { ok: true, proposal: all[idx], suggestedSkillDraft };
}

export function dismissDreamProposal(store, proposalId, { now = Date.now() } = {}) {
  const all = loadProposals(store);
  const idx = all.findIndex(p => p.id === proposalId);
  if (idx < 0) return { ok: false, error: "proposal_not_found" };
  all[idx] = { ...all[idx], status: "dismissed", resolvedAt: Number(now) || Date.now() };
  saveProposals(store, all, now);
  return { ok: true, proposal: all[idx] };
}
