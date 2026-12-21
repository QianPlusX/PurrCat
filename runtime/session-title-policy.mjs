// Unified session title sanitization, settling, and lock policy for Agent Hub.
// Prevents per-turn ACP/native title drift (e.g., Antigravity/OpenCode `session_info_update`,
// `sessions/syncAcp`, or non-explicit `session_title_update`) from overwriting an already
// established or user-renamed conversation title, while still allowing Turn 1's first
// generated title to upgrade a placeholder or raw first-prompt preview exactly once.

const INTERNAL_BRIDGE_TITLE_RE = /^\[以下为此会话此前的对话上下文/;
const AMBIENT_BROWSER_BLOCK_RE = /\s*<in-app-browser-context(?:\s[^>]*)?>[\s\S]*?<\/in-app-browser-context>\s*/gi;
const AMBIENT_BROWSER_TAIL_RE = /\s*<in-app-browser-context(?:\s[^>]*)?>[\s\S]*$/gi;

export const PLACEHOLDER_SESSION_TITLES = new Set([
  "新会话",
  "未命名会话",
  "new session",
  "new chat",
  "untitled",
  "untitled session",
  "untitled chat",
]);

export function stripAmbientBrowserContext(raw) {
  if (typeof raw !== "string" || !raw) return "";
  return raw
    .replace(AMBIENT_BROWSER_BLOCK_RE, "\n")
    .replace(AMBIENT_BROWSER_TAIL_RE, "")
    .trim();
}

export function isPlaceholderSessionTitle(raw) {
  if (typeof raw !== "string") return true;
  const norm = raw.trim().toLowerCase();
  return !norm || PLACEHOLDER_SESSION_TITLES.has(norm);
}

export function sanitizeSessionTitle(raw, maxLen = 120) {
  if (typeof raw !== "string") return "";
  const stripped = stripAmbientBrowserContext(raw);
  const firstLine = stripped.split(/\r?\n/).find(line => line.trim()) || "";
  let clean = firstLine.trim();
  if (!clean || INTERNAL_BRIDGE_TITLE_RE.test(clean)) return "";
  // 修复原生 agy acp session/list 按 60 字节截断中文产生 UTF-8 替换符 U+FFFD 的乱码尾巴
  clean = clean
    .replace(/\uFFFD+(\.{3}|…)?$/, (_, dots) => (dots ? "…" : ""))
    .replace(/\uFFFD+/g, "")
    .trim();
  if (!clean || INTERNAL_BRIDGE_TITLE_RE.test(clean)) return "";
  return clean.slice(0, maxLen);
}

export function extractPromptTitlePreview(text, maxLen = 80) {
  return sanitizeSessionTitle(text, maxLen);
}

export function sessionTitle(record) {
  if (!record || typeof record !== "object") return "新会话";
  const saved = sanitizeSessionTitle(record.title);
  const cleanedSaved = record.parentKind === "fork"
    ? saved.replace(/(?:（分支）| · 分支)$/, "").trimEnd()
    : saved;
  const normalizedSaved = (record.parentKind === "fork" && cleanedSaved === "分支会话")
    ? ""
    : cleanedSaved;
  const hasRealSaved = Boolean(normalizedSaved) && !isPlaceholderSessionTitle(normalizedSaved);
  if (hasRealSaved && record.titleSource !== "preview") return normalizedSaved;
  const native = sanitizeSessionTitle(record.nativeTitle);
  if (native && !isPlaceholderSessionTitle(native)) return native;
  if (hasRealSaved) return normalizedSaved;
  const preview = sanitizeSessionTitle(record.firstPromptPreview);
  if (preview && !isPlaceholderSessionTitle(preview)) return preview;
  return "新会话";
}

/**
 * Returns true once a session already has a finalized title (user-renamed, auto-generated,
 * or legacy persisted title/nativeTitle) that must not be overwritten by later turns.
 */
export function hasSettledSessionTitle(record) {
  if (!record || typeof record !== "object") return false;
  if (record.titleLocked === true || record.titleSource === "user" || record.titleSource === "auto") {
    const resolved = sessionTitle(record);
    if (!isPlaceholderSessionTitle(resolved)) return true;
  }
  const native = sanitizeSessionTitle(record.nativeTitle);
  if (native && !isPlaceholderSessionTitle(native)) return true;
  const saved = sanitizeSessionTitle(record.title);
  const cleanedSaved = record.parentKind === "fork"
    ? saved.replace(/(?:（分支）| · 分支)$/, "").trimEnd()
    : saved;
  const effectiveSaved = (record.parentKind === "fork" && cleanedSaved === "分支会话") ? "" : cleanedSaved;
  if (effectiveSaved && !isPlaceholderSessionTitle(effectiveSaved) && record.titleSource !== "preview") {
    return true;
  }
  return false;
}

/**
 * Adopts an upstream native title into `record.nativeTitle` strictly once (never overwriting
 * a user-renamed or already settled title).
 */
export function adoptNativeTitleIntoRecord(record, remoteId, name) {
  const cleanName = sanitizeSessionTitle(name);
  if (!cleanName || isPlaceholderSessionTitle(cleanName)) return false;
  if (!record || record.remoteSessionId !== remoteId) return false;
  if (hasSettledSessionTitle(record)) return false;
  if (record.nativeTitle === cleanName) return false;
  record.nativeTitle = cleanName;
  record.titleSource = "auto";
  return true;
}

/**
 * Processes ACP/driver `session_info_update` and `session_title_update` events against
 * the persisted session record:
 * - Explicit user renames (`session_title_update` with `explicit: true`) always succeed & lock.
 * - Automatic updates are accepted at most ONCE (upgrading placeholder or Turn-1 preview),
 *   persisted to disk immediately, and rejected/stripped on all subsequent turns.
 */
export function applyIncomingSessionTitleUpdate(record, upd, {isAgy = false} = {}) {
  if (!upd || typeof upd !== "object") return {changed: false, title: null, forwardUpdate: upd};
  const su = upd.sessionUpdate;
  if (su !== "session_info_update" && su !== "session_title_update") {
    return {changed: false, title: null, forwardUpdate: upd};
  }

  if (su === "session_info_update") {
    const hasTitleField = typeof upd.title === "string" || typeof upd.name === "string";
    if (!hasTitleField) return {changed: false, title: null, forwardUpdate: upd};
    const rawCandidate = typeof upd.title === "string" && upd.title.trim() ? upd.title : upd.name;
    const clean = sanitizeSessionTitle(rawCandidate);
    const accept = Boolean(record && clean && !isPlaceholderSessionTitle(clean) && !hasSettledSessionTitle(record));
    if (accept) {
      record.nativeTitle = clean;
      record.titleSource = "auto";
      if (!isAgy && record.titleLocked !== true) record.title = clean;
      const nextTitle = sessionTitle(record);
      return {
        changed: true,
        title: nextTitle,
        forwardUpdate: {...upd, title: nextTitle},
      };
    }
    const stripped = {...upd};
    delete stripped.title;
    delete stripped.name;
    const hasRemainingPayload = Object.keys(stripped).some(k => k !== "sessionUpdate" && stripped[k] !== undefined);
    return {
      changed: false,
      title: null,
      forwardUpdate: hasRemainingPayload ? stripped : null,
    };
  }

  // session_title_update
  const explicit = upd.explicit === true;
  const clean = sanitizeSessionTitle(upd.title);
  if (!clean || isPlaceholderSessionTitle(clean)) {
    return {changed: false, title: null, forwardUpdate: null};
  }
  if (!record) {
    return {changed: false, title: null, forwardUpdate: explicit ? {...upd, title: clean, explicit: true} : null};
  }
  if (!explicit && hasSettledSessionTitle(record)) {
    return {changed: false, title: null, forwardUpdate: null};
  }
  if (explicit) {
    const changed = record.title !== clean || record.titleSource !== "user" || record.titleLocked !== true;
    record.title = clean;
    record.titleSource = "user";
    record.titleLocked = true;
    return {changed, title: sessionTitle(record), forwardUpdate: {...upd, title: clean, explicit: true}};
  }
  record.nativeTitle = clean;
  record.titleSource = "auto";
  if (!isAgy && record.titleLocked !== true) record.title = clean;
  const nextTitle = sessionTitle(record);
  return {changed: true, title: nextTitle, forwardUpdate: {...upd, title: nextTitle}};
}
