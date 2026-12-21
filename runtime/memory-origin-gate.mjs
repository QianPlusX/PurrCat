// PurrCat 记忆来源闸门（Fail-Closed Origin Gate）
// 严格区分人类直发回合（human）、代理/转发/机器人回合（agent）与自动/未标记回合（automatic），
// 防止自动巩固或子代理越权写入 pref.* / user.* / preferences_update 或提升为常驻规则（always / user_explicit）。

export const ORIGIN_LOG_PREFIX = "memory_fact_origin_log:counts:";
export const ORIGIN_LOG_RETENTION_DAYS = 30;

const PERSONAL_FACT_KEY_RE = /^(?:pref|user)\./i;
const PROJECT_FACT_KEY_RE = /^project\./i;
const OUTPUT_ONLY_ROLES = new Set(["assistant", "tool", "tool_result", "model"]);

/**
 * 分类单个对话回合来源（白名单制，Fail-Closed）：
 * - "agent": meta.relay || meta.botSession || meta.delegate（优先判定，防转发消息伪装 human）
 * - "human": 仅当 role === "user" && meta?.human === true && !meta?.retracted
 * - "automatic": 其余一切（包含未显式标记 meta.human===true 的 user 行、已撤回行、system/cron/心跳等）
 */
export function classifyTurn(row) {
  if (!row || typeof row !== "object") return "automatic";
  const meta = row.meta && typeof row.meta === "object" ? row.meta : null;
  if (meta && (meta.relay || meta.botSession || meta.delegate)) {
    return "agent";
  }
  const role = String(row.role || "").trim().toLowerCase();
  if (role === "user" && meta?.human === true && !meta?.retracted) {
    return "human";
  }
  return "automatic";
}

/** 仅当对话记录中至少存在一条经白名单验证的 human 回合时返回 true。 */
export function hasHumanTurn(rows) {
  if (!Array.isArray(rows) || rows.length === 0) return false;
  return rows.some(r => classifyTurn(r) === "human");
}

/**
 * 判定触发当前动作的最近输入回合来源（Fail-Closed）：
 * 从尾部回溯，若尾部存在 relay/botSession/delegate 则立刻判 "agent"；
 * 跳过纯助手/工具输出行，取最近一条输入行的分类；无有效输入行一律判 "automatic"。
 */
export function triggeringTurn(rows) {
  if (!Array.isArray(rows) || rows.length === 0) return "automatic";
  for (let i = rows.length - 1; i >= 0; i--) {
    const row = rows[i];
    if (!row || typeof row !== "object") return "automatic";
    const cls = classifyTurn(row);
    if (cls === "agent") return "agent";
    const role = String(row.role || "").trim().toLowerCase();
    if (OUTPUT_ONLY_ROLES.has(role)) continue;
    return cls;
  }
  return "automatic";
}

function utcDateString(now) {
  const d = now instanceof Date ? now : new Date(Number.isFinite(now) ? now : Date.now());
  const ms = Number.isFinite(d.getTime()) ? d.getTime() : Date.now();
  return new Date(ms).toISOString().slice(0, 10);
}

function resolveSqliteDb(dbOrStore) {
  if (!dbOrStore) return null;
  if (typeof dbOrStore.prepare === "function") return dbOrStore;
  if (dbOrStore.db && typeof dbOrStore.db.prepare === "function") return dbOrStore.db;
  return null;
}

function recordOriginCounts(dbOrStore, now, delta) {
  const db = resolveSqliteDb(dbOrStore);
  if (!db) return;
  const dateStr = utcDateString(now);
  const key = `${ORIGIN_LOG_PREFIX}${dateStr}`;
  const nowMs = now instanceof Date ? now.getTime() : (Number.isFinite(now) ? now : Date.now());
  try {
    const existingRow = db.prepare("SELECT value FROM memory_meta WHERE key = ?").get(key);
    let counts = {
      date: dateStr,
      runs: 0,
      humanRuns: 0,
      nonHumanRuns: 0,
      droppedPref: 0,
      droppedUser: 0,
      droppedPreferencesUpdate: 0,
      preservedProject: 0,
      preservedEpisodes: 0,
    };
    if (existingRow && typeof existingRow.value === "string") {
      try {
        const parsed = JSON.parse(existingRow.value);
        if (parsed && typeof parsed === "object") counts = { ...counts, ...parsed };
      } catch {}
    }
    counts.runs += 1;
    if (delta.hasHuman) counts.humanRuns += 1;
    else counts.nonHumanRuns += 1;
    counts.droppedPref += delta.droppedPref || 0;
    counts.droppedUser += delta.droppedUser || 0;
    counts.droppedPreferencesUpdate += delta.droppedPreferencesUpdate || 0;
    counts.preservedProject += delta.preservedProject || 0;
    counts.preservedEpisodes += delta.preservedEpisodes || 0;

    db.prepare(
      "INSERT INTO memory_meta(key, value, updated_at) VALUES (?, ?, ?) " +
      "ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at",
    ).run(key, JSON.stringify(counts), nowMs);

    // 清理超过 30 天的纯计数日志
    const cutoffDate = new Date(nowMs - ORIGIN_LOG_RETENTION_DAYS * 86_400_000).toISOString().slice(0, 10);
    const allLogRows = db.prepare("SELECT key FROM memory_meta WHERE key LIKE ?").all(`${ORIGIN_LOG_PREFIX}%`);
    const delStmt = db.prepare("DELETE FROM memory_meta WHERE key = ?");
    for (const row of allLogRows) {
      const k = String(row.key || "");
      const suffix = k.slice(ORIGIN_LOG_PREFIX.length);
      if (/^\d{4}-\d{2}-\d{2}$/.test(suffix) && suffix < cutoffDate) {
        delStmt.run(k);
      }
    }
  } catch {
    // 审计计数写入失败不影响主闸门 Fail-Closed 语义
  }
}

function filterFactCollection(collection, shouldDropPersonal, counters) {
  if (Array.isArray(collection)) {
    const out = [];
    for (const item of collection) {
      const k = String(item?.key ?? "").trim();
      const isPref = /^pref\./i.test(k);
      const isUser = /^user\./i.test(k);
      if (shouldDropPersonal && (isPref || isUser)) {
        if (isPref) counters.droppedPref++;
        if (isUser) counters.droppedUser++;
        continue;
      }
      if (PROJECT_FACT_KEY_RE.test(k)) counters.preservedProject++;
      counters.keptFacts++;
      out.push(item);
    }
    return out;
  }
  if (collection && typeof collection === "object") {
    const out = {};
    for (const [k, v] of Object.entries(collection)) {
      const isPref = /^pref\./i.test(k);
      const isUser = /^user\./i.test(k);
      if (shouldDropPersonal && (isPref || isUser)) {
        if (isPref) counters.droppedPref++;
        if (isUser) counters.droppedUser++;
        continue;
      }
      if (PROJECT_FACT_KEY_RE.test(k)) counters.preservedProject++;
      counters.keptFacts++;
      out[k] = v;
    }
    return out;
  }
  return collection;
}

/**
 * 巩固事实写入闸门：
 * 当 mode === "enforce" 且对话不含 human 回合时，丢弃 pref.* / user.* 与 preferences_update，
 * 保留 project.* 与 episodes；并可选写入 memory_meta 每日纯计数日志（自动 30 天清理）。
 */
export function gateConsolidationFacts(
  result,
  rows,
  { mode = "enforce", db = null, now = new Date() } = {},
) {
  const safeResult = result && typeof result === "object" ? { ...result } : {};
  const humanPresent = hasHumanTurn(rows);
  const origin = humanPresent ? "human" : triggeringTurn(rows);
  const enforceDrop = mode === "enforce" && !humanPresent;

  const counters = {
    droppedPref: 0,
    droppedUser: 0,
    droppedPreferencesUpdate: 0,
    preservedProject: 0,
    keptFacts: 0,
    preservedEpisodes: Array.isArray(safeResult.episodes) ? safeResult.episodes.length : 0,
  };

  for (const field of ["facts", "semantic", "updates"]) {
    if (Object.hasOwn(safeResult, field) && safeResult[field] != null) {
      safeResult[field] = filterFactCollection(safeResult[field], enforceDrop, counters);
    }
  }

  if (Object.hasOwn(safeResult, "preferences_update") && safeResult.preferences_update != null) {
    const hasPrefUpdate = typeof safeResult.preferences_update === "string"
      ? safeResult.preferences_update.trim().length > 0
      : Array.isArray(safeResult.preferences_update)
        ? safeResult.preferences_update.length > 0
        : typeof safeResult.preferences_update === "object"
          ? Object.keys(safeResult.preferences_update).length > 0
          : Boolean(safeResult.preferences_update);
    if (enforceDrop && hasPrefUpdate) {
      counters.droppedPreferencesUpdate = 1;
      delete safeResult.preferences_update;
    }
  }

  const totalDropped = counters.droppedPref + counters.droppedUser + counters.droppedPreferencesUpdate;

  if (db) {
    recordOriginCounts(db, now, {
      hasHuman: humanPresent,
      droppedPref: counters.droppedPref,
      droppedUser: counters.droppedUser,
      droppedPreferencesUpdate: counters.droppedPreferencesUpdate,
      preservedProject: counters.preservedProject,
      preservedEpisodes: counters.preservedEpisodes,
    });
  }

  return {
    result: safeResult,
    gated: enforceDrop && totalDropped > 0,
    mode,
    origin,
    hasHuman: humanPresent,
    dropped: {
      pref: counters.droppedPref,
      user: counters.droppedUser,
      preferencesUpdate: counters.droppedPreferencesUpdate,
      total: totalDropped,
    },
    kept: {
      facts: counters.keptFacts,
      project: counters.preservedProject,
      episodes: counters.preservedEpisodes,
    },
  };
}

/**
 * 经验规则写入闸门：
 * 当 mode === "enforce" 且（inAgentShell === true 或 triggeringTurn(rows) !== "human"）时，
 * 强制降级 applies = "on_topic"、source = "agent_learn_add"（严禁写入 user_explicit 或 always）。
 */
export function gateLessonWrite(
  lesson,
  rows,
  { inAgentShell = false, mode = "enforce" } = {},
) {
  const safeLesson = lesson && typeof lesson === "object" ? { ...lesson } : {};
  const turnOrigin = triggeringTurn(rows);
  const mustDowngrade = mode === "enforce" && (Boolean(inAgentShell) || turnOrigin !== "human");

  if (mustDowngrade) {
    const prevApplies = safeLesson.applies;
    const prevSource = safeLesson.source;
    safeLesson.applies = "on_topic";
    safeLesson.source = "agent_learn_add";
    const downgraded = prevApplies !== "on_topic" || prevSource !== "agent_learn_add";
    return {
      lesson: safeLesson,
      downgraded,
      origin: inAgentShell ? "agent" : turnOrigin,
      reason: inAgentShell ? "in_agent_shell" : `non_human_trigger:${turnOrigin}`,
    };
  }

  return {
    lesson: safeLesson,
    downgraded: false,
    origin: turnOrigin,
    reason: null,
  };
}

export function isPersonalFactKey(key) {
  return PERSONAL_FACT_KEY_RE.test(String(key || "").trim());
}
