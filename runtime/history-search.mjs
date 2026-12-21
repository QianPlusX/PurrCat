// 跨三引擎统一历史全文检索引擎：
// 1) Antigravity: Node 22 内置 node:sqlite 只读查询 conversation_summaries.db FTS5 索引（无表时安全降级 LIKE）
// 2) Claude Code: 对齐 Claude Desktop transcript-search-worker 的 64 KiB -> 512 KiB 两阶段流式读取 + O_NOFOLLOW 防符号链接劫持
// 3) Codex: 遍历 ~/.codex/sessions/**/*.jsonl 流式检索并按匹配度与最近更新时间综合排序
import {legacyName} from "./agent-migration.mjs";
import fs from "node:fs";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {createInterface} from "node:readline";
import {isSyntheticInterruptMessageText, isSyntheticNonUserMessageText} from "./acp-driver.mjs";
import {
  inverseDocumentFrequency,
  lexicalEvidence,
  rankScore,
  saturatedFrequency,
  termFrequencies,
  terms,
} from "./memory-scoring.mjs";

const STAGE1_BYTES = 64 * 1024;
const STAGE2_BYTES = 512 * 1024;
const MAX_STREAM_FILE_BYTES = 16 * 1024 * 1024;
const MAX_FILES_PER_ENGINE = 400;
const MAX_DISCOVER_FILES = 4000;
const MAX_SEARCH_FILES_PER_ENGINE = 600;
const MS_PER_DAY = 86_400_000;

function fastNormalizeLower(text) {
  const s = String(text || "");
  if (!s) return "";
  return /[^\x00-\x7f]/.test(s) ? s.normalize("NFKC").toLowerCase() : s.toLowerCase();
}

function makeSnippet(text, queryLower, matchedTerms = []) {
  const clean = String(text || "").replace(/\s+/g, " ").trim();
  if (!clean) return "";
  const cleanNorm = fastNormalizeLower(clean);
  let idx = queryLower ? cleanNorm.indexOf(queryLower) : -1;
  let matchLen = queryLower ? queryLower.length : 0;
  if (idx < 0 && Array.isArray(matchedTerms) && matchedTerms.length > 0) {
    let earliest = -1;
    let earliestLen = 0;
    for (const term of matchedTerms) {
      const pos = cleanNorm.indexOf(term);
      if (pos >= 0 && (earliest < 0 || pos < earliest)) {
        earliest = pos;
        earliestLen = term.length;
      }
    }
    idx = earliest;
    matchLen = earliestLen;
  }
  if (idx < 0) return clean.slice(0, 140);
  const start = Math.max(0, idx - 48);
  const end = Math.min(clean.length, idx + matchLen + 92);
  return `${start > 0 ? "…" : ""}${clean.slice(start, end)}${end < clean.length ? "…" : ""}`;
}

function computeHistoryScore({
  queryTerms,
  termHitsMap,
  exactCount = 0,
  docChars = 0,
  updatedAt = 0,
  nowMs = Date.now(),
  idfMap = null,
  meanDocChars = 1024,
}) {
  const matched = [];
  let lexicalScore = 0;
  let totalTermHits = 0;
  for (const tok of queryTerms) {
    const hits = termHitsMap.get(tok) || 0;
    if (hits > 0) {
      matched.push(tok);
      totalTermHits += hits;
      const idf = (idfMap instanceof Map && idfMap.has(tok)) ? idfMap.get(tok) : Math.LN2;
      lexicalScore += idf * saturatedFrequency(hits, docChars, meanDocChars);
    }
  }
  const coverage = queryTerms.size > 0 ? matched.length / queryTerms.size : 0;
  const lexicalAdmitted = queryTerms.size > 0 && matched.length >= Math.min(2, queryTerms.size) && coverage >= 0.5;
  if (exactCount <= 0 && !lexicalAdmitted) return null;
  const exactBonus = exactCount > 0 ? saturatedFrequency(exactCount, docChars, meanDocChars) * 1.5 : 0;
  const evidenceScore = lexicalScore + exactBonus;
  const ageDays = updatedAt > 0 ? Math.max(0, (nowMs - updatedAt) / MS_PER_DAY) : 365;
  const score = rankScore(evidenceScore, {importance: 0.5, ageDays, recencyBoost: 0.15});
  const matchCount = exactCount > 0 ? exactCount : Math.max(1, totalTermHits);
  return {score, matchCount, matched, coverage, lexicalAdmitted};
}

function countOccurrences(haystackLower, needleLower) {
  if (!needleLower) return 0;
  let count = 0, pos = 0;
  while (count < 50) {
    const idx = haystackLower.indexOf(needleLower, pos);
    if (idx < 0) break;
    count++;
    pos = idx + needleLower.length;
  }
  return count;
}

/** 异步 O_NOFOLLOW 两阶段安全读取文件头部与扩展窗，防符号链接劫持、事件循环阻塞与大文件 OOM。 */
async function readFileSafeStaged(filePath, maxBytes = STAGE1_BYTES) {
  const flags = fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0);
  let fh;
  try {
    fh = await fsp.open(filePath, flags);
    const stat = await fh.stat();
    if (!stat.isFile()) return null;
    const toRead = Math.min(stat.size, maxBytes);
    const buf = Buffer.allocUnsafe(toRead);
    const bytesRead = toRead > 0 ? (await fh.read(buf, 0, toRead, 0)).bytesRead : 0;
    return {
      text: buf.subarray(0, bytesRead).toString("utf8"),
      size: stat.size,
      mtimeMs: stat.mtimeMs,
      truncated: stat.size > bytesRead,
    };
  } catch {
    return null;
  } finally {
    if (fh) {
      await fh.close().catch(() => {});
    }
  }
}

async function collectFiles(rootDir, predicate, maxFiles = MAX_FILES_PER_ENGINE) {
  const out = [];
  const walk = async (dir, depth = 0) => {
    if (depth > 5 || out.length >= maxFiles) return;
    let entries;
    try { entries = await fsp.readdir(dir, {withFileTypes: true}); } catch { return; }
    for (const ent of entries) {
      if (out.length >= maxFiles) break;
      if (ent.isSymbolicLink()) continue;
      const full = path.join(dir, ent.name);
      if (ent.isDirectory()) await walk(full, depth + 1);
      else if (ent.isFile() && predicate(ent.name, full)) out.push(full);
    }
  };
  await walk(rootDir, 0);
  return out;
}

function extractReadableTextFromJsonl(raw) {
  const parts = [];
  let title = "";
  let firstUser = "";
  let cwd = "";
  let sessionId = "";
  for (const line of raw.split(/\r?\n/)) {
    const t = line.trim();
    if (!t.startsWith("{")) continue;
    let obj;
    try { obj = JSON.parse(t); } catch { continue; }
    if (!sessionId && obj.type === "session_meta" && typeof obj.payload?.id === "string") sessionId = obj.payload.id.trim();
    if (!sessionId && typeof obj.sessionId === "string") sessionId = obj.sessionId.trim();
    if (!cwd && typeof obj.cwd === "string") cwd = obj.cwd;
    if (!cwd && typeof obj.payload?.cwd === "string") cwd = obj.payload.cwd;
    if (obj.type === "summary" && typeof obj.summary === "string" && !title) title = obj.summary;
    const role = obj.message?.role || obj.payload?.role || obj.type || "";
    const content = obj.message?.content ?? obj.payload?.content ?? obj.content;
    const collected = [];
    if (typeof content === "string") {
      collected.push(content);
    } else if (Array.isArray(content)) {
      for (const blk of content) {
        if (typeof blk?.text === "string") collected.push(blk.text);
        else if (typeof blk?.thinking === "string") collected.push(blk.thinking);
      }
    }
    if (typeof obj.text === "string") collected.push(obj.text);
    for (const seg of collected) {
      parts.push(seg);
      if (!firstUser && (role === "user" || obj.payload?.type === "user_message")) {
        const clean = seg.replace(/\s+/g, " ").trim();
        if (clean && !isCodexSystemWrapperText(clean)) firstUser = clean.slice(0, 72);
      }
    }
  }
  return {joined: parts.join("\n"), title: title || firstUser, cwd, sessionId};
}

async function collectFilesSortedByMtime(rootDir, predicate, {
  discoverCap = MAX_DISCOVER_FILES,
  scanCap = MAX_SEARCH_FILES_PER_ENGINE,
} = {}) {
  const discovered = [];
  let discoverCapped = false;
  const walk = async (dir, depth = 0) => {
    if (depth > 6) return;
    if (discovered.length >= discoverCap) {
      discoverCapped = true;
      return;
    }
    let entries;
    try { entries = await fsp.readdir(dir, {withFileTypes: true}); } catch { return; }
    for (const ent of entries) {
      if (discovered.length >= discoverCap) {
        discoverCapped = true;
        break;
      }
      if (ent.isSymbolicLink()) continue;
      const full = path.join(dir, ent.name);
      if (ent.isDirectory()) await walk(full, depth + 1);
      else if (ent.isFile() && predicate(ent.name, full)) discovered.push(full);
    }
  };
  await walk(rootDir, 0);
  const statted = [];
  const STAT_CONCURRENCY = 24;
  let cursor = 0;
  const statWorker = async () => {
    while (cursor < discovered.length) {
      const full = discovered[cursor++];
      try {
        const st = await fsp.lstat(full);
        if (!st.isFile() || st.isSymbolicLink()) continue;
        statted.push({path: full, mtimeMs: st.mtimeMs, size: st.size});
      } catch {}
    }
  };
  await Promise.all(Array.from({length: Math.min(STAT_CONCURRENCY, discovered.length)}, statWorker));
  statted.sort((a, b) => b.mtimeMs - a.mtimeMs);
  const selected = statted.slice(0, scanCap);
  return {
    files: selected,
    totalFiles: statted.length,
    scannedFiles: selected.length,
    truncated: discoverCapped || statted.length > scanCap,
  };
}

function extractReadableSegmentsFromJsonlObj(obj) {
  const collected = [];
  const content = obj.message?.content ?? obj.payload?.content ?? obj.content;
  if (typeof content === "string") {
    collected.push(content);
  } else if (Array.isArray(content)) {
    for (const blk of content) {
      if (typeof blk?.text === "string") collected.push(blk.text);
      else if (typeof blk?.thinking === "string") collected.push(blk.thinking);
    }
  }
  if (typeof obj.text === "string") collected.push(obj.text);
  return collected;
}

async function searchJsonlFileStreaming(filePath, queryLower, queryTerms, queryTermList, maxBytes = MAX_STREAM_FILE_BYTES) {
  const flags = fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0);
  let fh;
  try {
    fh = await fsp.open(filePath, flags);
    const stat = await fh.stat();
    if (!stat.isFile()) return null;
    if (stat.size === 0) return {matched: false, truncated: false, mtimeMs: stat.mtimeMs};
    const readEnd = Math.min(stat.size, maxBytes) - 1;
    const truncated = stat.size > maxBytes;
    const stream = fh.createReadStream({encoding: "utf8", start: 0, end: readEnd, autoClose: false});
    const rl = createInterface({input: stream, crlfDelay: Infinity});
    let lineNo = 0;
    let sessionId = "";
    let cwd = "";
    let title = "";
    let firstUser = "";
    let exactCount = 0;
    let totalTermHits = 0;
    const termHitsMap = new Map();
    let exactSnippet = "";
    let lexicalSnippet = "";
    let bestLexicalOverlap = 0;
    try {
      for await (const line of rl) {
        lineNo++;
        const trimmed = line.trim();
        if (!trimmed.startsWith("{")) continue;
        const needMeta = lineNo <= 40 && (!sessionId || !cwd || (!title && !firstUser));
        const lineNorm = fastNormalizeLower(trimmed);
        const hasExact = Boolean(queryLower && lineNorm.includes(queryLower));
        const hasAnyTerm = !hasExact && queryTermList.length > 0 && queryTermList.some(t => lineNorm.includes(t));
        if (!needMeta && !hasExact && !hasAnyTerm) continue;
        let obj;
        try { obj = JSON.parse(trimmed); } catch { continue; }
        if (!sessionId && obj.type === "session_meta" && typeof obj.payload?.id === "string") {
          sessionId = obj.payload.id.trim();
        }
        if (!sessionId && typeof obj.sessionId === "string") {
          sessionId = obj.sessionId.trim();
        }
        if (!cwd && typeof obj.cwd === "string") cwd = obj.cwd;
        if (!cwd && typeof obj.payload?.cwd === "string") cwd = obj.payload.cwd;
        if (!title && obj.type === "summary" && typeof obj.summary === "string") title = obj.summary;
        const role = obj.message?.role || obj.payload?.role || obj.type || "";
        const segments = extractReadableSegmentsFromJsonlObj(obj);
        for (const seg of segments) {
          if (!firstUser && (role === "user" || obj.payload?.type === "user_message")) {
            const clean = seg.replace(/\s+/g, " ").trim();
            if (clean && !isCodexSystemWrapperText(clean)) firstUser = clean.slice(0, 72);
          }
          if (!hasExact && !hasAnyTerm) continue;
          const segNorm = fastNormalizeLower(seg);
          if (hasExact && exactCount < 50 && segNorm.includes(queryLower)) {
            const c = countOccurrences(segNorm, queryLower);
            if (c > 0) {
              exactCount = Math.min(50, exactCount + c);
              if (!exactSnippet) exactSnippet = makeSnippet(seg, queryLower);
            }
          }
          if (queryTerms.size > 0 && totalTermHits < 250) {
            const segFreqs = termFrequencies(seg);
            const segMatched = [];
            for (const tok of queryTerms) {
              const h = segFreqs.get(tok) || 0;
              if (h > 0) {
                segMatched.push(tok);
                const prev = termHitsMap.get(tok) || 0;
                const add = Math.min(50 - prev, h);
                if (add > 0) {
                  termHitsMap.set(tok, prev + add);
                  totalTermHits += add;
                }
              }
            }
            if (segMatched.length > bestLexicalOverlap) {
              bestLexicalOverlap = segMatched.length;
              lexicalSnippet = makeSnippet(seg, queryLower, segMatched);
            }
          }
        }
        if ((exactCount >= 50 || totalTermHits >= 250) && sessionId && (title || firstUser) && cwd && (exactSnippet || lexicalSnippet)) {
          rl.close();
          stream.destroy();
          break;
        }
      }
    } finally {
      rl.close();
      stream.destroy();
    }
    const matched = exactCount > 0 || termHitsMap.size > 0;
    return {
      matched,
      exactCount,
      termHitsMap,
      docChars: Math.min(stat.size, maxBytes),
      sessionId,
      cwd,
      title: title || firstUser,
      snippet: exactSnippet || lexicalSnippet,
      mtimeMs: stat.mtimeMs,
      truncated,
    };
  } catch {
    return null;
  } finally {
    if (fh) {
      await fh.close().catch(() => {});
    }
  }
}

async function searchJsonlEngine({engine, rootDir, queryLower, queryTerms, limit, nowMs = Date.now()}) {
  const {files, totalFiles, scannedFiles, truncated: listTruncated} = await collectFilesSortedByMtime(
    rootDir,
    name => name.endsWith(".jsonl"),
  );
  const qTerms = queryTerms instanceof Set ? queryTerms : terms(queryLower);
  const queryTermList = Array.from(qTerms);
  const candidates = [];
  let anyFileTruncated = false;
  const CONCURRENCY = 8;
  let cursor = 0;
  const worker = async () => {
    while (cursor < files.length) {
      const entry = files[cursor++];
      const res = await searchJsonlFileStreaming(entry.path, queryLower, qTerms, queryTermList);
      if (!res) continue;
      if (res.truncated) anyFileTruncated = true;
      if (!res.matched) continue;
      candidates.push({entry, res});
    }
  };
  await Promise.all(Array.from({length: Math.min(CONCURRENCY, files.length)}, worker));

  const docFreq = new Map();
  let totalDocChars = 0;
  for (const {res} of candidates) {
    totalDocChars += res.docChars || 0;
    for (const tok of res.termHitsMap.keys()) {
      docFreq.set(tok, (docFreq.get(tok) || 0) + 1);
    }
  }
  const corpusDocs = Math.max(scannedFiles, candidates.length, 1);
  const idfMap = new Map();
  for (const tok of qTerms) {
    idfMap.set(tok, inverseDocumentFrequency(docFreq.get(tok) || 0, corpusDocs));
  }
  const meanDocChars = candidates.length > 0 ? Math.max(256, totalDocChars / candidates.length) : 1024;

  const hits = [];
  for (const {entry, res} of candidates) {
    const updatedAt = Math.round(res.mtimeMs);
    const scored = computeHistoryScore({
      queryTerms: qTerms,
      termHitsMap: res.termHitsMap,
      exactCount: res.exactCount,
      docChars: res.docChars,
      updatedAt,
      nowMs,
      idfMap,
      meanDocChars,
    });
    if (!scored) continue;
    const fileStem = path.basename(entry.path, ".jsonl");
    const codexUuidMatch = engine === "codex"
      ? fileStem.match(/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/i)
      : null;
    const sessionId = res.sessionId || codexUuidMatch?.[1] || fileStem;
    hits.push({
      engine,
      sessionId,
      title: res.title || sessionId,
      cwd: res.cwd || "",
      updatedAt,
      matchCount: scored.matchCount,
      score: scored.score,
      snippet: res.snippet,
      sourcePath: entry.path,
    });
  }
  hits.sort((a, b) => (b.score - a.score) || (b.matchCount - a.matchCount) || (b.updatedAt - a.updatedAt));
  return {
    hits: hits.slice(0, limit),
    truncated: listTruncated || anyFileTruncated,
    scannedFiles,
    totalFiles,
  };
}

async function searchAntigravitySqlite({home, query, queryLower, queryTerms, limit, nowMs = Date.now()}) {
  const dbPath = path.join(home, ".gemini", "antigravity-cli", "conversation_summaries.db");
  try {
    const st = fs.lstatSync(dbPath);
    if (!st.isFile() || st.isSymbolicLink()) return [];
  } catch {
    return [];
  }
  let DatabaseSync;
  try {
    ({DatabaseSync} = await import("node:sqlite"));
  } catch {
    return [];
  }
  const qTerms = queryTerms instanceof Set ? queryTerms : terms(query);
  const topTerms = Array.from(qTerms).sort((a, b) => b.length - a.length).slice(0, 6);
  let db;
  try {
    db = new DatabaseSync(dbPath, {readOnly: true});
    const tables = db.prepare("SELECT name, sql FROM sqlite_master WHERE type='table'").all();
    const ftsTable = tables.find(t => /fts5/i.test(String(t.sql || "")));
    const rawById = new Map();

    const recordCandidate = ({id, title, cwd, updatedAt, body}) => {
      const cleanId = String(id || "").trim();
      if (!cleanId) return;
      const bodyStr = String(body || "");
      const prev = rawById.get(cleanId);
      if (!prev) {
        rawById.set(cleanId, {
          sessionId: cleanId,
          title: String(title || cleanId),
          cwd: String(cwd || ""),
          updatedAt: Number(updatedAt || 0) || 0,
          body: bodyStr,
        });
      } else if (bodyStr.length > prev.body.length) {
        prev.body = bodyStr;
        if (!prev.title || prev.title === cleanId) prev.title = String(title || cleanId);
        if (!prev.cwd && cwd) prev.cwd = String(cwd);
        if (!prev.updatedAt && updatedAt) prev.updatedAt = Number(updatedAt || 0) || 0;
      }
    };

    if (ftsTable) {
      const ftsName = String(ftsTable.name).replace(/[^a-zA-Z0-9_]/g, "");
      const safeMatch = `"${String(query).replace(/"/g, '""')}"`;
      try {
        const rows = db.prepare(`SELECT * FROM ${ftsName} WHERE ${ftsName} MATCH ? LIMIT ?`).all(safeMatch, limit * 2);
        for (const r of rows) {
          const id = String(r.conversation_id || r.id || r.cascade_id || "");
          const title = String(r.title || r.summary || id);
          const body = Object.values(r).filter(v => typeof v === "string").join(" ");
          recordCandidate({
            id,
            title,
            cwd: r.workspace || r.cwd || "",
            updatedAt: r.updated_at || r.last_modified_time || 0,
            body,
          });
        }
      } catch {}
    }

    const likeNeedles = Array.from(new Set([queryLower, ...topTerms].filter(Boolean))).map(s => `%${s}%`);
    // 1) Query FTS5 backing content table (plain SQLite table, works even when node:sqlite lacks fts5 module or for CJK bigrams)
    const ftsContentTbl = tables.find(t => String(t.name || "") === "conversations_fts_content");
    if (ftsContentTbl && likeNeedles.length > 0) {
      try {
        const cols = ["c10", "c11", "c13", "c14"];
        const whereParts = [];
        const params = [];
        for (const needle of likeNeedles) {
          for (const col of cols) {
            whereParts.push(`LOWER(COALESCE(${col}, '')) LIKE ?`);
            params.push(needle);
          }
        }
        const rows = db.prepare(
          "SELECT c0 AS conversation_id, c4 AS last_modified_time, c10 AS title, c11 AS workspace, c13 AS user_body, c14 AS agent_body " +
          `FROM conversations_fts_content WHERE ${whereParts.join(" OR ")} ` +
          "ORDER BY CAST(COALESCE(c4, 0) AS INTEGER) DESC LIMIT ?",
        ).all(...params, limit * 4);
        for (const r of rows) {
          const body = [r.title, r.user_body, r.agent_body].filter(Boolean).join("\n");
          recordCandidate({
            id: r.conversation_id,
            title: r.title,
            cwd: r.workspace,
            updatedAt: r.last_modified_time,
            body,
          });
        }
      } catch {}
    }

    // 2) Also scan conversation_summaries (including preview / workspace_uris / agent_name)
    const summaryTbl = tables.find(t => /summary|conversation/i.test(String(t.name || "")) && !/fts|parent/i.test(String(t.name || "")));
    if (summaryTbl && likeNeedles.length > 0) {
      const tblName = String(summaryTbl.name).replace(/[^a-zA-Z0-9_]/g, "");
      const cols = db.prepare(`PRAGMA table_info(${tblName})`).all().map(c => String(c.name));
      const textCols = cols.filter(c => /title|summary|preview|prompt|text|workspace|cwd|name|project/i.test(c));
      if (textCols.length > 0) {
        const whereParts = [];
        const params = [];
        for (const needle of likeNeedles) {
          for (const col of textCols) {
            whereParts.push(`LOWER(COALESCE(${col}, '')) LIKE ?`);
            params.push(needle);
          }
        }
        const rows = db.prepare(`SELECT * FROM ${tblName} WHERE ${whereParts.join(" OR ")} LIMIT ?`).all(...params, limit * 4);
        for (const r of rows) {
          const body = textCols.map(c => String(r[c] || "")).join(" ");
          recordCandidate({
            id: r.conversation_id || r.id || r.cascade_id,
            title: r.title || r.summary,
            cwd: r.workspace_uris || r.workspace || r.cwd,
            updatedAt: r.updated_at || r.last_modified_time,
            body,
          });
        }
      }
    }

    const hits = [];
    for (const cand of rawById.values()) {
      const bodyNorm = fastNormalizeLower(cand.body);
      const exactCount = queryLower ? countOccurrences(bodyNorm, queryLower) : 0;
      const termHitsMap = termFrequencies(cand.body);
      const scored = computeHistoryScore({
        queryTerms: qTerms,
        termHitsMap,
        exactCount,
        docChars: cand.body.length,
        updatedAt: cand.updatedAt,
        nowMs,
        meanDocChars: 1024,
      });
      if (!scored) continue;
      hits.push({
        engine: "antigravity",
        sessionId: cand.sessionId,
        title: cand.title,
        cwd: cand.cwd,
        updatedAt: cand.updatedAt,
        matchCount: scored.matchCount,
        score: scored.score,
        snippet: makeSnippet(cand.body, queryLower, scored.matched),
      });
    }
    hits.sort((a, b) => (b.score - a.score) || (b.matchCount - a.matchCount) || (b.updatedAt - a.updatedAt));
    return hits.slice(0, limit);
  } catch {
    return [];
  } finally {
    try { db?.close(); } catch {}
  }
}

async function searchHubMirrorEngine({engine, rootDir, queryLower, queryTerms, limit, nowMs = Date.now()}) {
  const discovered = await collectFilesSortedByMtime(rootDir, name => name.endsWith(".json") && !name.startsWith("."), {
    discoverCap: MAX_DISCOVER_FILES,
    scanCap: MAX_SEARCH_FILES_PER_ENGINE,
  });
  const qTerms = queryTerms instanceof Set ? queryTerms : terms(queryLower);
  const queryTermList = Array.from(qTerms);
  const candidates = [];
  for (const item of discovered.files) {
    if (candidates.length >= limit * 4) break;
    try {
      const raw = await fsp.readFile(item.path, "utf8");
      const rawNorm = fastNormalizeLower(raw);
      const hasExact = Boolean(queryLower && rawNorm.includes(queryLower));
      const hasAnyTerm = !hasExact && queryTermList.length > 0 && queryTermList.some(t => rawNorm.includes(t));
      if (!hasExact && !hasAnyTerm) continue;
      const rec = JSON.parse(raw);
      if (!rec || typeof rec !== "object") continue;
      const parts = [];
      if (typeof rec.title === "string") parts.push(rec.title);
      if (typeof rec.preview === "string") parts.push(rec.preview);
      for (const msg of (Array.isArray(rec.messages) ? rec.messages : [])) {
        if (typeof msg?.text === "string" && msg.text) parts.push(msg.text);
      }
      const joined = parts.join("\n");
      const joinedNorm = fastNormalizeLower(joined);
      const exactCount = queryLower ? countOccurrences(joinedNorm, queryLower) : 0;
      const termHitsMap = termFrequencies(joined);
      candidates.push({
        item,
        rec,
        joined,
        exactCount,
        termHitsMap,
      });
    } catch {}
  }

  const docFreq = new Map();
  let totalDocChars = 0;
  for (const c of candidates) {
    totalDocChars += c.joined.length;
    for (const tok of qTerms) {
      if ((c.termHitsMap.get(tok) || 0) > 0) docFreq.set(tok, (docFreq.get(tok) || 0) + 1);
    }
  }
  const corpusDocs = Math.max(discovered.scannedFiles, candidates.length, 1);
  const idfMap = new Map();
  for (const tok of qTerms) {
    idfMap.set(tok, inverseDocumentFrequency(docFreq.get(tok) || 0, corpusDocs));
  }
  const meanDocChars = candidates.length > 0 ? Math.max(256, totalDocChars / candidates.length) : 1024;

  const hits = [];
  for (const c of candidates) {
    const updatedAt = Number(c.rec.updatedAt || c.item.mtimeMs || 0) || 0;
    const scored = computeHistoryScore({
      queryTerms: qTerms,
      termHitsMap: c.termHitsMap,
      exactCount: c.exactCount,
      docChars: c.joined.length,
      updatedAt,
      nowMs,
      idfMap,
      meanDocChars,
    });
    if (!scored) continue;
    hits.push({
      engine,
      sessionId: String(c.rec.id || path.basename(c.item.path, ".json")),
      title: String(c.rec.title || c.rec.preview || c.rec.id || path.basename(c.item.path, ".json")).slice(0, 80),
      cwd: String(c.rec.cwd || ""),
      updatedAt,
      matchCount: scored.matchCount,
      score: scored.score,
      snippet: makeSnippet(c.joined, queryLower, scored.matched),
    });
  }
  hits.sort((a, b) => (b.score - a.score) || (b.matchCount - a.matchCount) || (b.updatedAt - a.updatedAt));
  return {
    hits: hits.slice(0, limit),
    truncated: discovered.truncated,
    scannedFiles: discovered.scannedFiles,
    totalFiles: discovered.totalFiles,
  };
}

/** 跨全引擎统一全文检索入口（支持限定 engines / limit / 自定义 home 供测试）。 */
export async function searchAllEnginesHistory({
  query = "",
  engines = ["antigravity", "claude", "codex", "pi", "opencode2", "omp"],
  limit = 30,
  home = process.env.HOME || os.homedir() || "/home/agent",
} = {}) {
  const trimmed = String(query || "").trim();
  if (!trimmed) return {ok: true, query: "", results: [], counts: {}};
  const queryLower = fastNormalizeLower(trimmed);
  const queryTerms = terms(trimmed);
  const nowMs = Date.now();
  const maxPerEngine = Math.max(5, Math.min(100, Number(limit) || 30));
  const wanted = new Set(Array.isArray(engines) ? engines.map(e => normalizeSessionEngine(e)) : ["antigravity", "claude", "codex", "pi", "opencode2", "omp"]);

  const tasks = [];
  if (wanted.has("antigravity")) {
    tasks.push(
      searchAntigravitySqlite({home, query: trimmed, queryLower, queryTerms, limit: maxPerEngine, nowMs})
        .then(hits => ({hits, truncated: false, scannedFiles: 0, totalFiles: 0})),
    );
  }
  if (wanted.has("claude")) {
    tasks.push(searchJsonlEngine({
      engine: "claude",
      rootDir: path.join(home, ".claude", "projects"),
      queryLower,
      queryTerms,
      limit: maxPerEngine,
      nowMs,
    }));
  }
  if (wanted.has("codex")) {
    tasks.push(searchJsonlEngine({
      engine: "codex",
      rootDir: path.join(home, ".codex", "sessions"),
      queryLower,
      queryTerms,
      limit: maxPerEngine,
      nowMs,
    }));
  }
  for (const hubEngine of ["pi", "opencode2", "omp"]) {
    if (wanted.has(hubEngine)) {
      tasks.push(searchHubMirrorEngine({
        engine: hubEngine,
        rootDir: path.join(home, ".galiais", "agent-sessions", hubEngine),
        queryLower,
        queryTerms,
        limit: maxPerEngine,
        nowMs,
      }));
    }
  }
  const chunks = await Promise.all(tasks);
  const merged = chunks.flatMap(c => c.hits);
  const truncated = chunks.some(c => c.truncated);
  const scannedFiles = chunks.reduce((sum, c) => sum + (c.scannedFiles || 0), 0);
  const totalFiles = chunks.reduce((sum, c) => sum + (c.totalFiles || 0), 0);
  merged.sort((a, b) => ((b.score || 0) - (a.score || 0)) || (b.matchCount - a.matchCount) || (b.updatedAt - a.updatedAt));
  const results = merged.slice(0, maxPerEngine);
  const counts = {};
  for (const r of merged) counts[r.engine] = (counts[r.engine] || 0) + 1;
  return {ok: true, query: trimmed, totalMatched: merged.length, truncated, scannedFiles, totalFiles, counts, results};
}

const legacySessionPrefix = new RegExp(legacyName + "://session/", "gi");
function canonicalSessionLinks(text) {
  return text.replace(legacySessionPrefix, "galiais://session/");
}
const SESSION_LINK_RE = /(?:galiais:\/\/session|sb:\/\/s)\/([a-zA-Z0-9_-]{1,48})\/([^\s\]\)"'<>`「」『』【】（）《》，。；：！？、]+)/gi;
const SAFE_ENGINE_RE = /^[a-z0-9_-]{1,48}$/i;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const LEADING_WRAP_RE = /^["'`(<[「『【（《]+/;
const TRAILING_WRAP_PUNCT_RE = /["'`>\])」』】）》.,;:!?，。；：！？、]+$/;

const ENGINE_TO_SHORT = {antigravity: "agy", claude: "cc", codex: "cx", pi: "pi", opencode2: "oc", omp: "omp"};
const SHORT_TO_ENGINE = {agy: "antigravity", cc: "claude", cx: "codex", pi: "pi", oc: "opencode2", opencode: "opencode2", omp: "omp"};

export function normalizeSessionEngine(raw) {
  const e = String(raw || "").trim().toLowerCase();
  return SHORT_TO_ENGINE[e] || e;
}

export function buildSessionLink(engine, sessionId) {
  const e = normalizeSessionEngine(engine);
  const id = String(sessionId || "").trim();
  if (!e || !id) return "";
  return `galiais://session/${encodeURIComponent(e)}/${encodeURIComponent(id)}`;
}

/** 精简会话短链：`sb://s/agy/df39370c`（UUID 自动取前 8 位，非 UUID 保留完整编码，比长链缩短约 70%）。 */
export function buildShortSessionLink(engine, sessionId) {
  const e = normalizeSessionEngine(engine);
  const id = String(sessionId || "").trim();
  if (!e || !id) return "";
  const shortEng = ENGINE_TO_SHORT[e] || e;
  const shortId = UUID_RE.test(id) ? id.slice(0, 8).toLowerCase() : encodeURIComponent(id);
  return `sb://s/${encodeURIComponent(shortEng)}/${shortId}`;
}

export function parseSessionRef(rawRef, fallbackEngine = "") {
  const cleaned = String(rawRef || "").trim().replace(LEADING_WRAP_RE, "").replace(TRAILING_WRAP_PUNCT_RE, "").trim();
  const fallback = SAFE_ENGINE_RE.test(String(fallbackEngine || "").trim()) ? normalizeSessionEngine(fallbackEngine) : "";
  if (!cleaned) return null;
  let engine = fallback;
  let sessionId = cleaned;
  const linkMatch = canonicalSessionLinks(cleaned).match(/^(?:galiais:\/\/session|sb:\/\/s)\/([a-zA-Z0-9_-]{1,48})\/(.+)$/i);
  if (linkMatch) {
    engine = normalizeSessionEngine(linkMatch[1]);
    try { sessionId = decodeURIComponent(linkMatch[2]); } catch { sessionId = linkMatch[2]; }
  } else {
    const colon = cleaned.indexOf(":");
    const slash = cleaned.indexOf("/");
    if (colon > 0 && SAFE_ENGINE_RE.test(cleaned.slice(0, colon))) {
      engine = normalizeSessionEngine(cleaned.slice(0, colon));
      sessionId = cleaned.slice(colon + 1);
    } else if (slash > 0 && SAFE_ENGINE_RE.test(cleaned.slice(0, slash)) && !cleaned.slice(slash + 1).includes("/")) {
      engine = normalizeSessionEngine(cleaned.slice(0, slash));
      try { sessionId = decodeURIComponent(cleaned.slice(slash + 1)); } catch { sessionId = cleaned.slice(slash + 1); }
    }
  }
  sessionId = String(sessionId || "").trim();
  if (!sessionId || sessionId.length > 256 || sessionId.includes("..") || sessionId.includes("/") || sessionId.includes("\\") || sessionId.includes("\0")) {
    return null;
  }
  return {
    engine,
    sessionId,
    sessionLink: engine ? buildSessionLink(engine, sessionId) : "",
    shortLink: engine ? buildShortSessionLink(engine, sessionId) : "",
  };
}

export function extractSessionLinks(text) {
  const seen = new Set();
  const out = [];
  const raw = canonicalSessionLinks(String(text || ""));
  SESSION_LINK_RE.lastIndex = 0;
  let m;
  while ((m = SESSION_LINK_RE.exec(raw)) !== null) {
    const parsed = parseSessionRef(m[0]);
    if (!parsed || !parsed.engine || !parsed.sessionId) continue;
    const key = `${parsed.engine}:${parsed.sessionId}`;
    if (seen.has(key)) continue;
    seen.add(key);
    out.push(parsed);
  }
  return out;
}

function isCodexSystemWrapperText(text) {
  const t = String(text || "").trim();
  if (!t) return true;
  if (isSyntheticNonUserMessageText(t)) return true;
  return /^(?:<environment_context>|<skills_instructions>|<permissions instructions>|<collaboration_mode>|<multi_agent_|<turn_aborted>|<subagent_notification>|<user_shell_command>|<hook_prompt\b|<recommended_plugins_instructions>|<agent_message_board_notification>|<internal_model_context>|<user_instructions>|# AGENTS\.md instructions)/i.test(t);
}

function extractFastJsonStringField(headText, fieldName) {
  const re = new RegExp(`"${fieldName}"\\s*:\\s*"((?:[^"\\\\]|\\\\.)*)"`);
  const m = headText.match(re);
  if (!m) return "";
  try { return JSON.parse(`"${m[1]}"`); } catch { return m[1]; }
}

function extractFastJsonNumberField(headText, fieldName) {
  const re = new RegExp(`"${fieldName}"\\s*:\\s*(\\d+(?:\\.\\d+)?)`);
  const m = headText.match(re);
  return m ? Number(m[1]) || 0 : 0;
}

async function readFileTailSafe(filePath, maxBytes = 8 * 1024) {
  const flags = fs.constants.O_RDONLY | (fs.constants.O_NOFOLLOW || 0);
  let fh;
  try {
    fh = await fsp.open(filePath, flags);
    const stat = await fh.stat();
    if (!stat.isFile()) return "";
    const toRead = Math.min(stat.size, maxBytes);
    const pos = Math.max(0, stat.size - toRead);
    const buf = Buffer.allocUnsafe(toRead);
    const {bytesRead} = await fh.read(buf, 0, toRead, pos);
    return buf.toString("utf8", 0, bytesRead);
  } catch {
    return "";
  } finally {
    if (fh) await fh.close().catch(() => {});
  }
}

export async function listCrossEngineSessions({
  home = process.env.HOME || os.homedir() || "/home/agent",
  engine = "",
  query = "",
  limit = 30,
  liveHubSessions = null,
} = {}) {
  const filterEngine = String(engine || "").trim().toLowerCase();
  const qLower = String(query || "").trim().toLowerCase();
  const maxOut = Math.max(1, Math.min(100, Number(limit) || 30));
  const merged = new Map();

  const putEntry = entry => {
    if (!entry?.engine || !entry?.sessionId) return;
    const key = `${entry.engine}:${entry.sessionId}`;
    const prev = merged.get(key);
    if (!prev || (entry.updatedAt || 0) >= (prev.updatedAt || 0)) {
      merged.set(key, {
        sessionLink: buildSessionLink(entry.engine, entry.sessionId),
        shortLink: buildShortSessionLink(entry.engine, entry.sessionId),
        engine: entry.engine,
        sessionId: entry.sessionId,
        title: String(entry.title || entry.sessionId).slice(0, 120),
        cwd: String(entry.cwd || ""),
        updatedAt: Number(entry.updatedAt) || 0,
        preview: String(entry.preview || "").slice(0, 140),
      });
    }
  };

  if (liveHubSessions && typeof liveHubSessions.values === "function") {
    for (const rec of liveHubSessions.values()) {
      if (!rec?.agentId || !rec?.id || rec.archived) continue;
      if (filterEngine && rec.agentId.toLowerCase() !== filterEngine) continue;
      putEntry({
        engine: rec.agentId.toLowerCase(),
        sessionId: rec.id,
        title: rec.title || rec.nativeTitle || rec.firstPromptPreview || rec.id,
        cwd: rec.cwd || "",
        updatedAt: rec.updatedAt || 0,
        preview: rec.preview || rec.firstPromptPreview || "",
      });
    }
  }

  const hubRoot = path.join(home, ".galiais", "agent-sessions");
  try {
    const dirs = await fsp.readdir(hubRoot, {withFileTypes: true});
    for (const d of dirs) {
      if (!d.isDirectory() || !SAFE_ENGINE_RE.test(d.name)) continue;
      const eng = d.name.toLowerCase();
      if (filterEngine && eng !== filterEngine) continue;
      const engDir = path.join(hubRoot, d.name);
      const files = await fsp.readdir(engDir, {withFileTypes: true}).catch(() => []);
      const candidates = [];
      for (const f of files) {
        if (!f.isFile() || !f.name.endsWith(".json")) continue;
        const full = path.join(engDir, f.name);
        const st = await fsp.lstat(full).catch(() => null);
        if (!st || !st.isFile() || st.isSymbolicLink()) continue;
        candidates.push({full, id: f.name.slice(0, -5), mtimeMs: st.mtimeMs, size: st.size});
      }
      candidates.sort((a, b) => b.mtimeMs - a.mtimeMs);
      for (const c of candidates.slice(0, 80)) {
        if (merged.has(`${eng}:${c.id}`)) continue;
        const head = await readFileSafeStaged(c.full, 8 * 1024);
        if (!head) continue;
        const tailText = c.size > 8 * 1024 ? await readFileTailSafe(c.full, 8 * 1024) : "";
        if (/"archived"\s*:\s*true/.test(head.text) || /"archived"\s*:\s*true/.test(tailText)) continue;
        const preview = extractFastJsonStringField(head.text, "preview");
        const cleanTitle = v => {
          const t = String(v || "").trim().replace(/\uFFFD+(\.{3}|…)?$/, (_, d) => (d ? "…" : "")).replace(/\uFFFD+/g, "").trim();
          return (!t || /^\[以下为此会话此前的对话上下文/.test(t)) ? "" : t;
        };
        const title = cleanTitle(extractFastJsonStringField(head.text, "title"))
          || cleanTitle(extractFastJsonStringField(head.text, "nativeTitle"))
          || cleanTitle(extractFastJsonStringField(tailText, "nativeTitle"))
          || cleanTitle(extractFastJsonStringField(head.text, "firstPromptPreview"))
          || cleanTitle(extractFastJsonStringField(tailText, "firstPromptPreview"))
          || cleanTitle(preview)
          || c.id;
        putEntry({
          engine: eng,
          sessionId: c.id,
          title,
          cwd: extractFastJsonStringField(head.text, "cwd"),
          updatedAt: extractFastJsonNumberField(head.text, "updatedAt") || Math.round(c.mtimeMs),
          preview,
        });
      }
    }
  } catch {}

  if (!filterEngine || filterEngine === "codex") {
    const codexFiles = await collectFiles(path.join(home, ".codex", "sessions"), name => name.endsWith(".jsonl"), 120);
    const withStat = (await Promise.all(codexFiles.map(async full => {
      const st = await fsp.lstat(full).catch(() => null);
      return st && st.isFile() && !st.isSymbolicLink() ? {full, mtimeMs: st.mtimeMs} : null;
    }))).filter(Boolean).sort((a, b) => b.mtimeMs - a.mtimeMs);
    for (const c of withStat.slice(0, 50)) {
      const head = await readFileSafeStaged(c.full, 160 * 1024);
      if (!head) continue;
      let sid = "";
      let cwd = "";
      let firstUser = "";
      for (const line of head.text.split(/\r?\n/)) {
        if (!line.startsWith("{")) continue;
        let obj;
        try { obj = JSON.parse(line); } catch { continue; }
        if (obj.type === "session_meta") {
          sid = String(obj.payload?.id || obj.payload?.session_id || sid);
          cwd = String(obj.payload?.cwd || cwd);
        } else if (!firstUser && obj.type === "response_item" && obj.payload?.role === "user") {
          const txt = (Array.isArray(obj.payload?.content) ? obj.payload.content : [])
            .map(b => b?.text || "").join("\n").trim();
          if (txt && !isCodexSystemWrapperText(txt)) {
            firstUser = txt;
            if (sid) break;
          }
        }
      }
      if (!sid) {
        const base = path.basename(c.full, ".jsonl");
        const m = base.match(/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/i);
        sid = m ? m[1] : base;
      }
      const firstLine = firstUser.split(/\r?\n/).find(l => l.trim())?.trim() || sid;
      putEntry({
        engine: "codex",
        sessionId: sid,
        title: firstLine.slice(0, 100),
        cwd,
        updatedAt: Math.round(c.mtimeMs),
        preview: firstUser.slice(0, 140),
      });
    }
  }

  if (!filterEngine || filterEngine === "claude") {
    const claudeFiles = await collectFiles(path.join(home, ".claude", "projects"), name => name.endsWith(".jsonl"), 120);
    const withStat = (await Promise.all(claudeFiles.map(async full => {
      const st = await fsp.lstat(full).catch(() => null);
      return st && st.isFile() && !st.isSymbolicLink() ? {full, mtimeMs: st.mtimeMs} : null;
    }))).filter(Boolean).sort((a, b) => b.mtimeMs - a.mtimeMs);
    for (const c of withStat.slice(0, 50)) {
      const sid = path.basename(c.full, ".jsonl");
      const head = await readFileSafeStaged(c.full, 32 * 1024);
      if (!head) continue;
      const ex = extractReadableTextFromJsonl(head.text);
      const firstLine = (ex.title || ex.joined.split(/\r?\n/).find(l => l.trim()) || sid).trim();
      putEntry({
        engine: "claude",
        sessionId: sid,
        title: firstLine.slice(0, 100),
        cwd: ex.cwd,
        updatedAt: Math.round(c.mtimeMs),
        preview: ex.joined.slice(0, 140),
      });
    }
  }

  let list = [...merged.values()].sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
  if (qLower) {
    list = list.filter(item =>
      `${item.engine} ${item.sessionId} ${item.title} ${item.cwd} ${item.preview}`.toLowerCase().includes(qLower),
    );
  }
  return {ok: true, total: list.length, sessions: list.slice(0, maxOut)};
}

function compactToolSummary(name, detail, status) {
  const head = [String(name || "tool").trim(), status ? `(${status})` : ""].filter(Boolean).join(" ");
  const body = String(detail || "").trim();
  if (!body) return head;
  const clipped = body.length > 500 ? `${body.slice(0, 500)}…` : body;
  return `${head}\n${clipped}`;
}

function normalizeHubMessages(rawMessages, {includeTools = false, includeThoughts = false} = {}) {
  const out = [];
  for (const m of (Array.isArray(rawMessages) ? rawMessages : [])) {
    if (!m || typeof m !== "object") continue;
    const rawRole = String(m.role || "").toLowerCase();
    const ts = Number(m.ts || m.completedAtMs || m.startedAtMs || 0) || 0;
    if (rawRole === "user") {
      const text = String(m.text || "").trim();
      if (text) out.push({role: "user", text, ts});
    } else if (rawRole === "agent" || rawRole === "assistant") {
      const text = String(m.text || "").trim();
      if (text) out.push({role: "assistant", text, ts});
    } else if (rawRole === "plan") {
      const text = String(m.text || "").trim();
      if (text) out.push({role: "plan", text, ts});
    } else if (rawRole === "notice" || rawRole === "error" || m.error === true) {
      const text = String(m.text || "").trim();
      if (text) out.push({role: (m.error === true || rawRole === "error") ? "error" : "notice", text, ts});
    } else if (rawRole === "thought" || rawRole === "reasoning") {
      if (!includeThoughts) continue;
      const text = String(m.text || "").trim();
      if (text) out.push({role: "thought", text, ts});
    } else if (rawRole === "tool") {
      if (!includeTools) continue;
      const label = m.command ? `${m.kind || "tool"}: ${m.command}` : (m.name || m.kind || "tool");
      const detail = m.result || m.output || m.input || "";
      const text = compactToolSummary(label, detail, m.status || (Number.isFinite(m.exitCode) ? `exit=${m.exitCode}` : ""));
      if (text) out.push({role: "tool", text, ts});
    }
  }
  return out;
}

async function readCodexSessionFile(filePath, {includeTools = false, includeThoughts = false} = {}) {
  const st = await fsp.lstat(filePath).catch(() => null);
  if (!st || !st.isFile() || st.isSymbolicLink()) return null;
  let sessionId = "";
  let cwd = "";
  const messages = [];
  const stream = fs.createReadStream(filePath, {encoding: "utf8"});
  const rl = createInterface({input: stream, crlfDelay: Infinity});
  try {
    for await (const line of rl) {
      if (!line || line[0] !== "{") continue;
      let obj;
      try { obj = JSON.parse(line); } catch { continue; }
      const ts = obj.timestamp ? Date.parse(obj.timestamp) || 0 : 0;
      if (obj.type === "session_meta") {
        sessionId = String(obj.payload?.id || obj.payload?.session_id || sessionId);
        cwd = String(obj.payload?.cwd || cwd);
      } else if (obj.type === "response_item") {
        const p = obj.payload || {};
        if (p.type === "message" && (p.role === "user" || p.role === "assistant")) {
          const text = (Array.isArray(p.content) ? p.content : [])
            .map(b => (typeof b?.text === "string" ? b.text : ""))
            .filter(Boolean).join("\n").trim();
          if (!text) continue;
          if (p.role === "user" && isCodexSystemWrapperText(text)) continue;
          messages.push({role: p.role, text, ts});
        } else if (p.type === "reasoning" && includeThoughts) {
          const text = (Array.isArray(p.summary) ? p.summary : [])
            .map(s => s?.text || "").filter(Boolean).join("\n").trim();
          if (text) messages.push({role: "thought", text, ts});
        } else if ((p.type === "function_call" || p.type === "custom_tool_call") && includeTools) {
          const text = compactToolSummary(p.name || p.type, p.arguments || p.input || "", "call");
          if (text) messages.push({role: "tool", text, ts});
        } else if ((p.type === "function_call_output" || p.type === "custom_tool_call_output") && includeTools) {
          const rawOut = typeof p.output === "string" ? p.output : JSON.stringify(p.output || "");
          const text = compactToolSummary(p.call_id ? `result ${p.call_id}` : "tool_result", rawOut, "done");
          if (text) messages.push({role: "tool", text, ts});
        }
      }
    }
  } finally {
    rl.close();
    stream.destroy();
  }
  const firstUser = messages.find(m => m.role === "user")?.text || "";
  const title = (firstUser.split(/\r?\n/).find(l => l.trim()) || sessionId || path.basename(filePath, ".jsonl")).trim().slice(0, 120);
  return {
    engine: "codex",
    sessionId: sessionId || path.basename(filePath, ".jsonl"),
    title,
    cwd,
    updatedAt: Math.round(st.mtimeMs),
    messages,
  };
}

async function readClaudeSessionFile(filePath, {includeTools = false, includeThoughts = false} = {}) {
  const st = await fsp.lstat(filePath).catch(() => null);
  if (!st || !st.isFile() || st.isSymbolicLink()) return null;
  let title = "";
  let cwd = "";
  const messages = [];
  const stream = fs.createReadStream(filePath, {encoding: "utf8"});
  const rl = createInterface({input: stream, crlfDelay: Infinity});
  try {
    for await (const line of rl) {
      if (!line || line[0] !== "{") continue;
      let obj;
      try { obj = JSON.parse(line); } catch { continue; }
      if (
        obj.isMeta === true ||
        obj.is_meta === true ||
        obj.isSynthetic === true ||
        obj.isCompactSummary === true ||
        obj.isVisibleInTranscriptOnly === true ||
        obj.isSidechain === true ||
        obj.isVirtual === true ||
        obj.isCompletedLocalCommand === true ||
        obj.interruptedByShutdown === true ||
        obj.isApiErrorMessage === true
      ) continue;
      if (!title && typeof obj.summary === "string" && obj.summary.trim()) title = obj.summary.trim();
      if (!cwd && typeof obj.cwd === "string" && obj.cwd.trim()) cwd = obj.cwd.trim();
      const ts = obj.timestamp ? Date.parse(obj.timestamp) || 0 : 0;
      const role = obj.message?.role || obj.type;
      const content = obj.message?.content ?? obj.content;
      if (role !== "user" && role !== "assistant") continue;
      if (typeof content === "string") {
        const text = content.trim();
        if (!text) continue;
        if (role === "user" && isSyntheticNonUserMessageText(text)) continue;
        if (role === "assistant" && isSyntheticInterruptMessageText(text)) continue;
        messages.push({role, text, ts});
      } else if (Array.isArray(content)) {
        const textParts = [];
        for (const blk of content) {
          if (!blk || typeof blk !== "object") continue;
          if (blk.type === "text" && typeof blk.text === "string" && blk.text.trim()) {
            const bt = blk.text.trim();
            if (role === "user" && isSyntheticNonUserMessageText(bt)) continue;
            if (role === "assistant" && isSyntheticInterruptMessageText(bt)) continue;
            textParts.push(bt);
          } else if (blk.type === "thinking" && includeThoughts && typeof blk.thinking === "string" && blk.thinking.trim()) {
            messages.push({role: "thought", text: blk.thinking.trim(), ts});
          } else if (blk.type === "tool_use" && includeTools) {
            const detail = typeof blk.input === "string" ? blk.input : JSON.stringify(blk.input || {});
            messages.push({role: "tool", text: compactToolSummary(blk.name || "tool", detail, "call"), ts});
          } else if (blk.type === "tool_result" && includeTools) {
            const detail = typeof blk.content === "string" ? blk.content : JSON.stringify(blk.content || "");
            messages.push({role: "tool", text: compactToolSummary("tool_result", detail, blk.is_error ? "error" : "done"), ts});
          }
        }
        const joined = textParts.join("\n").trim();
        if (joined && !(role === "user" && isSyntheticNonUserMessageText(joined)) && !(role === "assistant" && isSyntheticInterruptMessageText(joined))) {
          messages.push({role, text: joined, ts});
        }
      }
    }
  } finally {
    rl.close();
    stream.destroy();
  }
  const sid = path.basename(filePath, ".jsonl");
  if (!title) {
    const firstUser = messages.find(m => m.role === "user")?.text || "";
    title = (firstUser.split(/\r?\n/).find(l => l.trim()) || sid).trim();
  }
  return {
    engine: "claude",
    sessionId: sid,
    title: title.slice(0, 120),
    cwd,
    updatedAt: Math.round(st.mtimeMs),
    messages,
  };
}

async function resolveHubSessionRecord(home, engine, sessionId, liveHubSessions) {
  const targetLower = String(sessionId || "").toLowerCase();
  const allowPrefix = targetLower.length >= 6;
  if (liveHubSessions && typeof liveHubSessions.values === "function") {
    let prefixBest = null;
    for (const rec of liveHubSessions.values()) {
      if (!rec?.agentId || !rec?.id) continue;
      if (engine && rec.agentId.toLowerCase() !== engine) continue;
      const toOut = () => ({
        engine: rec.agentId.toLowerCase(),
        sessionId: rec.id,
        remoteSessionId: rec.remoteSessionId || "",
        title: rec.title || rec.nativeTitle || rec.firstPromptPreview || rec.id,
        cwd: rec.cwd || "",
        updatedAt: Number(rec.updatedAt) || 0,
        rawMessages: rec.messages || [],
      });
      if (rec.id === sessionId || (rec.remoteSessionId && rec.remoteSessionId === sessionId)) {
        return toOut();
      }
      if (allowPrefix && (rec.id.toLowerCase().startsWith(targetLower) || String(rec.remoteSessionId || "").toLowerCase().startsWith(targetLower))) {
        const cand = toOut();
        if (!prefixBest || cand.updatedAt > prefixBest.updatedAt) prefixBest = cand;
      }
    }
    if (prefixBest) return prefixBest;
  }
  const hubRoot = path.join(home, ".galiais", "agent-sessions");
  const candidateEngines = [];
  if (engine && SAFE_ENGINE_RE.test(engine)) {
    candidateEngines.push(engine);
  } else {
    const dirs = await fsp.readdir(hubRoot, {withFileTypes: true}).catch(() => []);
    for (const d of dirs) {
      if (d.isDirectory() && SAFE_ENGINE_RE.test(d.name)) candidateEngines.push(d.name.toLowerCase());
    }
  }
  const loadJsonFile = async (eng, fullPath) => {
    const st = await fsp.lstat(fullPath).catch(() => null);
    if (!st || !st.isFile() || st.isSymbolicLink() || st.size > 256 * 1024 * 1024) return null;
    const raw = await fsp.readFile(fullPath, "utf8").catch(() => null);
    if (!raw) return null;
    let rec;
    try { rec = JSON.parse(raw); } catch { return null; }
    return {
      engine: String(rec.agentId || eng).toLowerCase(),
      sessionId: String(rec.id || path.basename(fullPath, ".json")),
      remoteSessionId: String(rec.remoteSessionId || ""),
      title: rec.title || rec.nativeTitle || rec.firstPromptPreview || rec.id || sessionId,
      cwd: rec.cwd || "",
      updatedAt: Number(rec.updatedAt) || Math.round(st.mtimeMs),
      rawMessages: rec.messages || [],
    };
  };
  for (const eng of candidateEngines) {
    const direct = path.join(hubRoot, eng, `${sessionId}.json`);
    const loaded = await loadJsonFile(eng, direct);
    if (loaded) return loaded;
  }
  // 回退按短链前缀或 remoteSessionId 匹配（支持 sb://s/agy/df39370c 与原生 UUID）
  let bestPrefix = null;
  for (const eng of candidateEngines) {
    const engDir = path.join(hubRoot, eng);
    const files = await fsp.readdir(engDir, {withFileTypes: true}).catch(() => []);
    for (const f of files) {
      if (!f.isFile() || !f.name.endsWith(".json")) continue;
      const baseId = f.name.slice(0, -5);
      const full = path.join(engDir, f.name);
      if (allowPrefix && baseId.toLowerCase().startsWith(targetLower)) {
        const loaded = await loadJsonFile(eng, full);
        if (loaded && (!bestPrefix || loaded.updatedAt > bestPrefix.updatedAt)) bestPrefix = loaded;
        continue;
      }
      const head = await readFileSafeStaged(full, 16 * 1024);
      const rem = head ? extractFastJsonStringField(head.text, "remoteSessionId") : "";
      if (rem && (rem === sessionId || (allowPrefix && rem.toLowerCase().startsWith(targetLower)))) {
        const loaded = await loadJsonFile(eng, full);
        if (loaded) {
          if (rem === sessionId) return loaded;
          if (!bestPrefix || loaded.updatedAt > bestPrefix.updatedAt) bestPrefix = loaded;
        }
      }
    }
  }
  return bestPrefix;
}

function parseIsoOrNumMs(val) {
  if (typeof val === "number") return Number.isFinite(val) && val > 0 ? val : 0;
  const s = String(val ?? "").trim();
  if (!s) return 0;
  if (/^\d+(?:\.\d+)?$/.test(s)) {
    const n = Number(s);
    return Number.isFinite(n) && n > 0 ? n : 0;
  }
  const normalized = s.replace(" ", "T").replace(/(\.\d{3})\d+/, "$1");
  const parsed = Date.parse(normalized);
  return Number.isFinite(parsed) && parsed > 0 ? parsed : 0;
}

function decodeTranscriptArg(val) {
  if (val == null) return "";
  if (typeof val !== "string") return val;
  let cur = val.trim();
  for (let i = 0; i < 2; i++) {
    const looksJson =
      (cur.startsWith("\"") && cur.endsWith("\"")) ||
      (cur.startsWith("{") && cur.endsWith("}")) ||
      (cur.startsWith("[") && cur.endsWith("]"));
    if (!looksJson) break;
    try {
      const parsed = JSON.parse(cur);
      if (typeof parsed === "string") {
        cur = parsed;
        continue;
      }
      return parsed;
    } catch {
      break;
    }
  }
  return cur;
}

function normalizePromptFingerprint(text) {
  return String(text || "")
    .replace(/\r\n/g, "\n")
    .replace(/\s+/g, " ")
    .trim()
    .toLowerCase();
}

function promptsMatchLoose(a, b) {
  const na = normalizePromptFingerprint(a);
  const nb = normalizePromptFingerprint(b);
  if (!na || !nb) return false;
  const minLen = Math.min(na.length, nb.length);
  if (minLen < 20) return na === nb;
  const probeLen = Math.min(minLen, 120);
  const pa = na.slice(0, probeLen);
  const pb = nb.slice(0, probeLen);
  if (pa === pb || na.startsWith(pb) || nb.startsWith(pa)) return true;
  if (probeLen >= 40) {
    const mid = pa.slice(0, 48);
    if (nb.includes(mid)) return true;
  }
  return false;
}

function extractSystemMessagePrompt(content) {
  let raw = String(content || "").trim();
  if (!raw) return "";
  const tagMatch = raw.match(/<SYSTEM_MESSAGE>\s*([\s\S]*?)(?:<\/SYSTEM_MESSAGE>|$)/i);
  if (tagMatch) raw = tagMatch[1].trim();
  const contentMatch = raw.match(/(?:^|\s)content=([\s\S]+)$/);
  if (contentMatch) return contentMatch[1].replace(/\s*<\/SYSTEM_MESSAGE>\s*$/i, "").trim();
  return raw;
}

async function readAntigravitySubagentFirstPrompt(brainRoot, convId) {
  if (!convId || !/^[a-zA-Z0-9._-]{4,128}$/.test(convId)) return "";
  const transcriptPath = path.join(brainRoot, convId, ".system_generated", "logs", "transcript.jsonl");
  let fh = null;
  try {
    fh = await fsp.open(transcriptPath, "r");
    const buf = Buffer.alloc(16384);
    const {bytesRead} = await fh.read(buf, 0, buf.length, 0);
    if (bytesRead <= 0) return "";
    const text = buf.subarray(0, bytesRead).toString("utf8");
    const lines = text.split(/\r?\n/);
    for (let i = 0; i < Math.min(lines.length, 6); i++) {
      const trimmed = lines[i].trim();
      if (!trimmed.startsWith("{")) continue;
      let obj;
      try { obj = JSON.parse(trimmed); } catch { continue; }
      const typ = String(obj.type || "").toUpperCase();
      const src = String(obj.source || "").toUpperCase();
      if (typ === "SYSTEM_MESSAGE") {
        const extracted = extractSystemMessagePrompt(obj.content || obj.text || "");
        if (extracted) return extracted;
      } else if (typ === "USER_INPUT" || src === "USER") {
        const extracted = String(obj.content || obj.text || obj.user_input || "").trim();
        if (extracted) return extracted;
      }
    }
  } catch {
    return "";
  } finally {
    if (fh) await fh.close().catch(() => {});
  }
  return "";
}

async function parseAntigravityParentSubagentLinks(brainRoot, parentIds) {
  const byChildId = new Map();
  const invocations = [];
  const uniqueParents = [...new Set((parentIds || []).map(x => String(x || "").trim()).filter(x => /^[a-zA-Z0-9._-]{4,128}$/.test(x)))];
  for (const pid of uniqueParents) {
    const transcriptPath = path.join(brainRoot, pid, ".system_generated", "logs", "transcript.jsonl");
    const raw = await readBoundedTailText(transcriptPath);
    if (!raw) continue;
    const pendingInvocations = [];
    for (const line of raw.split(/\r?\n/)) {
      const trimmed = line.trim();
      if (!trimmed.startsWith("{")) continue;
      let obj;
      try { obj = JSON.parse(trimmed); } catch { continue; }
      const typ = String(obj.type || "").toUpperCase();
      const ts = parseIsoOrNumMs(obj.created_at);
      if (typ === "PLANNER_RESPONSE" && Array.isArray(obj.tool_calls)) {
        for (const tc of obj.tool_calls) {
          const name = String(tc?.name || tc?.tool || "").trim().toLowerCase();
          const argsObj = tc?.args && typeof tc.args === "object" ? tc.args : {};
          if (name === "invoke_subagent" || name === "spawn_agent" || name === "agent" || name === "task") {
            const role = String(decodeTranscriptArg(argsObj.Role ?? argsObj.role ?? argsObj.Name ?? argsObj.name ?? "") || "").trim();
            const typeName = String(decodeTranscriptArg(argsObj.TypeName ?? argsObj.typeName ?? argsObj.subagent_type ?? argsObj.agent_type ?? "") || "").trim();
            const prompt = String(decodeTranscriptArg(argsObj.Prompt ?? argsObj.prompt ?? argsObj.Task ?? argsObj.task ?? argsObj.Description ?? argsObj.description ?? "") || "").trim();
            const inv = {parentId: pid, role, typeName, prompt, ts, childId: ""};
            pendingInvocations.push(inv);
            invocations.push(inv);
          } else if (name === "send_message") {
            const recipient = String(decodeTranscriptArg(argsObj.Recipient ?? argsObj.recipient ?? "") || "").trim();
            if (recipient && /^[a-zA-Z0-9._-]{8,128}$/.test(recipient) && !byChildId.has(recipient)) {
              byChildId.set(recipient, {parentId: pid, role: "", typeName: "", prompt: "", ts, childId: recipient});
            }
          }
        }
      } else if (typ === "GENERIC" && typeof obj.content === "string") {
        const m = obj.content.match(/Created the following subagent:\s*(\{[\s\S]*?\})/i);
        if (m) {
          let parsed = null;
          try { parsed = JSON.parse(m[1]); } catch {}
          const cid = String(parsed?.conversationId || parsed?.conversation_id || "").trim();
          if (cid) {
            const matchedInv = pendingInvocations.shift() || null;
            const entry = {
              parentId: pid,
              role: matchedInv?.role || "",
              typeName: matchedInv?.typeName || "",
              prompt: matchedInv?.prompt || "",
              ts: ts || matchedInv?.ts || 0,
              childId: cid,
            };
            if (matchedInv) matchedInv.childId = cid;
            const prev = byChildId.get(cid);
            byChildId.set(cid, {
              ...prev,
              ...entry,
              role: entry.role || prev?.role || "",
              typeName: entry.typeName || prev?.typeName || "",
              prompt: entry.prompt || prev?.prompt || "",
            });
          }
        }
      }
    }
  }
  return {byChildId, invocations};
}

async function readAntigravitySubagentRecallText(brainRoot, convId) {
  if (!convId || !/^[a-zA-Z0-9._-]{4,128}$/.test(convId)) return "";
  const transcriptPath = path.join(brainRoot, convId, ".system_generated", "logs", "transcript.jsonl");
  let fh = null;
  try {
    fh = await fsp.open(transcriptPath, "r");
    const st = await fh.stat();
    if (!st.size) return "";
    const readLen = Math.min(st.size, 65536);
    const offset = Math.max(0, st.size - readLen);
    const buf = Buffer.alloc(readLen);
    const {bytesRead} = await fh.read(buf, 0, readLen, offset);
    if (bytesRead <= 0) return "";
    const text = buf.subarray(0, bytesRead).toString("utf8");
    const lines = text.split(/\r?\n/);
    let fallbackResponse = "";
    for (let i = lines.length - 1; i >= 0; i--) {
      const trimmed = lines[i].trim();
      if (!trimmed.startsWith("{")) continue;
      let obj;
      try { obj = JSON.parse(trimmed); } catch { continue; }
      if (String(obj.type || "").toUpperCase() !== "PLANNER_RESPONSE") continue;
      if (Array.isArray(obj.tool_calls)) {
        for (let j = obj.tool_calls.length - 1; j >= 0; j--) {
          const tc = obj.tool_calls[j];
          if (String(tc?.name || tc?.tool || "").trim().toLowerCase() === "send_message") {
            const msg = String(decodeTranscriptArg(tc?.args?.Message ?? tc?.args?.message ?? "") || "").trim();
            if (msg) return msg.slice(0, 2000);
          }
        }
      }
      if (!fallbackResponse) {
        const resp = String(obj.response || obj.content || obj.text || "").trim();
        if (resp) fallbackResponse = resp.slice(0, 2000);
      }
    }
    return fallbackResponse;
  } catch {
    return "";
  } finally {
    if (fh) await fh.close().catch(() => {});
  }
}

function firstPromptLine(prompt) {
  const clean = String(prompt || "").replace(/\r\n/g, "\n").trim();
  if (!clean) return "";
  const first = clean.split("\n").map(l => l.trim()).find(Boolean) || "";
  return first.slice(0, 80);
}

export async function listAntigravitySubagents({
  home = process.env.HOME || os.homedir() || "/home/agent",
  parentId = "",
  parentIds = [],
  limit = 60,
} = {}) {
  const pids = [...new Set([parentId, ...(Array.isArray(parentIds) ? parentIds : [])]
    .map(x => String(x || "").trim())
    .filter(Boolean))];
  if (pids.length === 0) return [];
  const maxItems = Math.max(1, Math.min(200, Number(limit) || 60));
  const agyRoot = path.join(home, ".gemini", "antigravity-cli");
  const brainRoot = path.join(agyRoot, "brain");
  const dbPath = path.join(agyRoot, "conversation_summaries.db");
  const {byChildId, invocations} = await parseAntigravityParentSubagentLinks(brainRoot, pids);
  const byId = new Map();
  const placeholders = pids.map(() => "?").join(", ");

  try {
    const st = fs.lstatSync(dbPath);
    if (st.isFile() && !st.isSymbolicLink()) {
      const {DatabaseSync} = await import("node:sqlite");
      const db = new DatabaseSync(dbPath, {readOnly: true});
      try {
        const tables = db.prepare("SELECT name FROM sqlite_master WHERE type='table'").all().map(t => String(t.name));
        if (tables.includes("conversation_summaries")) {
          const cols = db.prepare("PRAGMA table_info(conversation_summaries)").all().map(c => String(c.name));
          if (cols.includes("parent_conversation_id")) {
            const rows = db.prepare(
              `SELECT conversation_id, parent_conversation_id, title, preview, status, step_count, last_modified_time, agent_name ` +
              `FROM conversation_summaries WHERE parent_conversation_id IN (${placeholders}) ORDER BY last_modified_time DESC LIMIT ?`,
            ).all(...pids, maxItems);
            for (const r of rows) {
              const cid = String(r.conversation_id || "").trim();
              if (!cid || byId.has(cid)) continue;
              byId.set(cid, {
                id: cid,
                parentId: String(r.parent_conversation_id || "").trim(),
                dbTitle: String(r.title || "").trim(),
                agentName: String(r.agent_name || "").trim(),
                status: String(r.status || "").trim(),
                stepCount: Number(r.step_count || 0) || 0,
                updatedAt: parseIsoOrNumMs(r.last_modified_time),
                preview: String(r.preview || "").trim(),
              });
            }
          }
        }
        if (tables.includes("conversation_parents")) {
          const pCols = db.prepare("PRAGMA table_info(conversation_parents)").all().map(c => String(c.name));
          const parentCol = pCols.find(c => /parent/i.test(c)) || "parent_conversation_id";
          const childCol = pCols.find(c => /child|conversation_id/i.test(c) && c !== parentCol) || "conversation_id";
          const rows = db.prepare(`SELECT ${childCol} AS cid, ${parentCol} AS pid FROM conversation_parents WHERE ${parentCol} IN (${placeholders}) LIMIT ?`).all(...pids, maxItems);
          for (const r of rows) {
            const cid = String(r.cid || "").trim();
            if (!cid || byId.has(cid)) continue;
            byId.set(cid, {
              id: cid,
              parentId: String(r.pid || "").trim(),
              dbTitle: "",
              agentName: "",
              status: "",
              stepCount: 0,
              updatedAt: 0,
              preview: "",
            });
          }
        }
      } finally {
        try { db.close(); } catch {}
      }
    }
  } catch {}

  for (const [cid, link] of byChildId.entries()) {
    if (!byId.has(cid)) {
      byId.set(cid, {
        id: cid,
        parentId: link.parentId || "",
        dbTitle: "",
        agentName: link.typeName || "",
        status: "",
        stepCount: 0,
        updatedAt: link.ts || 0,
        preview: "",
      });
    }
  }

  const out = [];
  for (const item of byId.values()) {
    const firstPrompt = await readAntigravitySubagentFirstPrompt(brainRoot, item.id);
    const recallText = await readAntigravitySubagentRecallText(brainRoot, item.id);
    let link = byChildId.get(item.id) || null;
    if (firstPrompt && invocations.length > 0) {
      const promptMatched = invocations.find(inv => inv.prompt && promptsMatchLoose(inv.prompt, firstPrompt));
      if (promptMatched) {
        link = promptMatched;
      }
    }
    const role = String(link?.role || "").trim();
    const agentName = item.agentName || String(link?.typeName || "").trim();
    const promptFull = firstPrompt || String(link?.prompt || "").trim();
    const title = role || item.dbTitle || firstPromptLine(promptFull) || agentName || item.id.slice(0, 12);
    out.push({
      id: item.id,
      parentId: item.parentId || link?.parentId || "",
      title: title.slice(0, 120),
      role,
      agentName,
      status: item.status,
      stepCount: item.stepCount,
      updatedAt: item.updatedAt || link?.ts || 0,
      preview: (item.preview || recallText.slice(0, 220) || promptFull.slice(0, 220)).slice(0, 240),
      promptPreview: promptFull.slice(0, 320),
      recallText: recallText.slice(0, 1200),
    });
  }

  out.sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0));
  return out.slice(0, maxItems);
}

export async function resolveAntigravitySubagentByHint({
  home = process.env.HOME || os.homedir() || "/home/agent",
  parentId = "",
  parentIds = [],
  hintId = "",
  role = "",
  prompt = "",
} = {}) {
  const agyRoot = path.join(home, ".gemini", "antigravity-cli");
  const brainRoot = path.join(agyRoot, "brain");
  const cleanHint = String(hintId || "").trim();
  const cleanRole = String(role || "").trim();
  const cleanPrompt = String(prompt || "").trim();

  // 1. Direct brain transcript match by exact or prefix conversationId
  if (cleanHint && /^[a-zA-Z0-9._-]{4,128}$/.test(cleanHint)) {
    const directPath = path.join(brainRoot, cleanHint, ".system_generated", "logs", "transcript.jsonl");
    if (await fsp.stat(directPath).then(s => s.isFile()).catch(() => false)) {
      return {id: cleanHint, title: cleanRole || cleanHint.slice(0, 12), role: cleanRole};
    }
    if (cleanHint.length >= 6 && !/^(?:call_|toolu_)/i.test(cleanHint)) {
      const dirs = await fsp.readdir(brainRoot, {withFileTypes: true}).catch(() => []);
      const match = dirs.find(d => d.isDirectory() && d.name.toLowerCase().startsWith(cleanHint.toLowerCase()));
      if (match) {
        const p = path.join(brainRoot, match.name, ".system_generated", "logs", "transcript.jsonl");
        if (await fsp.stat(p).then(s => s.isFile()).catch(() => false)) {
          return {id: match.name, title: cleanRole || match.name.slice(0, 12), role: cleanRole};
        }
      }
    }
  }

  // 2. Match within current / previous parent sessions
  const candidates = await listAntigravitySubagents({home, parentId, parentIds, limit: 80});
  const pickFrom = (list) => {
    if (cleanHint) {
      const byExact = list.find(c => c.id.toLowerCase() === cleanHint.toLowerCase());
      if (byExact) return byExact;
      if (cleanHint.length >= 6) {
        const byPrefix = list.find(c => c.id.toLowerCase().startsWith(cleanHint.toLowerCase()));
        if (byPrefix) return byPrefix;
      }
    }
    if (cleanPrompt) {
      const byPrompt = list.find(c =>
        (c.promptPreview && promptsMatchLoose(c.promptPreview, cleanPrompt)) ||
        (c.preview && promptsMatchLoose(c.preview, cleanPrompt)),
      );
      if (byPrompt) return byPrompt;
    }
    if (cleanRole) {
      const needle = cleanRole.toLowerCase();
      const byRole = list.find(c =>
        String(c.role || "").trim().toLowerCase() === needle ||
        String(c.title || "").trim().toLowerCase() === needle,
      );
      if (byRole) return byRole;
    }
    return null;
  };
  const directCandidate = pickFrom(candidates);
  if (directCandidate) return directCandidate;

  // 3. Cross-session fallback (e.g. after remoteSessionId rotation / compaction / rollback)
  if (!cleanPrompt && !cleanRole) return null;
  const dbPath = path.join(agyRoot, "conversation_summaries.db");
  let recentRows = [];
  try {
    const st = fs.lstatSync(dbPath);
    if (st.isFile() && !st.isSymbolicLink()) {
      const {DatabaseSync} = await import("node:sqlite");
      const db = new DatabaseSync(dbPath, {readOnly: true});
      try {
        const cols = db.prepare("PRAGMA table_info(conversation_summaries)").all().map(c => String(c.name));
        if (cols.includes("parent_conversation_id")) {
          recentRows = db.prepare(
            "SELECT conversation_id, parent_conversation_id, title, agent_name, last_modified_time " +
            "FROM conversation_summaries WHERE parent_conversation_id IS NOT NULL AND parent_conversation_id != '' " +
            "ORDER BY last_modified_time DESC LIMIT 80",
          ).all();
        }
      } finally {
        try { db.close(); } catch {}
      }
    }
  } catch {}

  if (cleanPrompt && normalizePromptFingerprint(cleanPrompt).length >= 20) {
    for (const r of recentRows) {
      const cid = String(r.conversation_id || "").trim();
      if (!cid) continue;
      const fp = await readAntigravitySubagentFirstPrompt(brainRoot, cid);
      if (fp && promptsMatchLoose(fp, cleanPrompt)) {
        const pid = String(r.parent_conversation_id || "").trim();
        let resolvedRole = cleanRole;
        if (pid) {
          const {byChildId, invocations} = await parseAntigravityParentSubagentLinks(brainRoot, [pid]);
          const matchedInv = invocations.find(inv => inv.prompt && promptsMatchLoose(inv.prompt, fp)) || byChildId.get(cid);
          if (matchedInv?.role) resolvedRole = matchedInv.role;
        }
        return {
          id: cid,
          parentId: pid,
          title: resolvedRole || String(r.title || "").trim() || firstPromptLine(fp) || cid.slice(0, 12),
          role: resolvedRole,
          agentName: String(r.agent_name || "").trim(),
          updatedAt: parseIsoOrNumMs(r.last_modified_time),
        };
      }
    }
  }

  if (cleanRole) {
    const recentParents = [...new Set(recentRows.map(r => String(r.parent_conversation_id || "").trim()).filter(Boolean))].slice(0, 8);
    if (recentParents.length > 0) {
      const recentList = await listAntigravitySubagents({home, parentIds: recentParents, limit: 80});
      const byRole = pickFrom(recentList);
      if (byRole) return byRole;
    }
  }
  return null;
}

// 长 transcript.jsonl 只读取尾部有界窗口（保留最近的用户输入与回复），避免整文件读入内存导致 OOM。
const AGY_TRANSCRIPT_TAIL_BYTES = 4 * 1024 * 1024;

async function readBoundedTailText(filePath, maxBytes = AGY_TRANSCRIPT_TAIL_BYTES) {
  let fh;
  try {
    fh = await fsp.open(filePath, "r");
    const st = await fh.stat();
    const size = Number(st.size) || 0;
    if (size <= 0) return "";
    const start = Math.max(0, size - maxBytes);
    const buf = Buffer.alloc(size - start);
    await fh.read(buf, 0, buf.length, start);
    let text = buf.toString("utf8");
    if (start > 0) {
      const nl = text.indexOf("\n");
      if (nl >= 0) text = text.slice(nl + 1);
    }
    return text;
  } catch {
    return "";
  } finally {
    if (fh) await fh.close().catch(() => {});
  }
}

export async function readAntigravityNativeTranscript(home, targetId, opts = {}) {
  const rawId = String(targetId || "").trim();
  const copying = opts.forSessionCopy === true;
  if (!rawId || (copying && !/^[a-zA-Z0-9_-]{1,128}$/.test(rawId))) return null;
  const agyRoot = path.join(home, ".gemini", "antigravity-cli");
  const brainRoot = path.join(agyRoot, "brain");
  let convId = rawId;
  let transcriptPath = path.join(brainRoot, rawId, ".system_generated", "logs", "transcript.jsonl");
  let exists = await fsp.stat(transcriptPath).then(s => s.isFile()).catch(() => false);
  if (!copying && !exists && rawId.length >= 6) {
    const dirs = await fsp.readdir(brainRoot, {withFileTypes: true}).catch(() => []);
    const match = dirs.find(d => d.isDirectory() && d.name.toLowerCase().startsWith(rawId.toLowerCase()));
    if (match) {
      convId = match.name;
      transcriptPath = path.join(brainRoot, convId, ".system_generated", "logs", "transcript.jsonl");
      exists = await fsp.stat(transcriptPath).then(s => s.isFile()).catch(() => false);
    }
  }
  const messages = [];
  let title = convId.slice(0, 12);
  let dbAgentName = "";
  let cwd = "";
  let updatedAt = 0;
  try {
    const dbPath = path.join(agyRoot, "conversation_summaries.db");
    const st = fs.lstatSync(dbPath);
    if (st.isFile() && !st.isSymbolicLink()) {
      const {DatabaseSync} = await import("node:sqlite");
      const db = new DatabaseSync(dbPath, {readOnly: true});
      try {
        const row = db.prepare("SELECT title, agent_name, workspace_uris, last_modified_time FROM conversation_summaries WHERE conversation_id = ? LIMIT 1").get(convId);
        if (row) {
          if (row.title && String(row.title).trim()) title = String(row.title).trim();
          if (row.agent_name && String(row.agent_name).trim()) dbAgentName = String(row.agent_name).trim();
          if (row.workspace_uris) cwd = String(row.workspace_uris);
          if (row.last_modified_time) updatedAt = parseIsoOrNumMs(row.last_modified_time);
        }
      } finally {
        try { db.close(); } catch {}
      }
    }
  } catch {}

  if (exists) {
    const raw = await readBoundedTailText(transcriptPath);
    let capturedPromptTitle = "";
    for (const line of raw.split(/\r?\n/)) {
      const trimmed = line.trim();
      if (!trimmed.startsWith("{")) continue;
      let obj;
      try { obj = JSON.parse(trimmed); } catch { continue; }
      const ts = parseIsoOrNumMs(obj.created_at);
      if (ts > updatedAt) updatedAt = ts;
      const typ = String(obj.type || "").toUpperCase();
      const src = String(obj.source || "").toUpperCase();
      if (typ === "SYSTEM_MESSAGE") {
        if (copying) continue;
        const promptTxt = extractSystemMessagePrompt(obj.content || obj.text || "");
        if (promptTxt) {
          if (!capturedPromptTitle) capturedPromptTitle = firstPromptLine(promptTxt);
          messages.push({role: "user", name: "任务指令", text: promptTxt.slice(0, 4000), ts});
        }
      } else if (typ === "USER_INPUT" || src === "USER") {
        const txt = String(obj.content || obj.text || obj.user_input || "").trim();
        if (txt) {
          if (!capturedPromptTitle) capturedPromptTitle = firstPromptLine(txt);
          messages.push({role: "user", text: copying ? txt : txt.slice(0, 4000), ts});
        }
      } else if (typ === "PLANNER_RESPONSE") {
        if (opts.includeThoughts && typeof obj.thinking === "string" && obj.thinking.trim()) {
          messages.push({role: "thought", name: "推理摘要", text: obj.thinking.trim().slice(0, 3000), ts});
        }
        const txt = String(obj.response || obj.content || obj.text || "").trim();
        if (txt) messages.push({role: "assistant", text: copying ? txt : txt.slice(0, 4000), ts});
        if (opts.includeTools && Array.isArray(obj.tool_calls)) {
          for (const tc of obj.tool_calls) {
            const name = String(tc?.name || tc?.tool || "tool").trim();
            const rawArgs = tc?.args;
            if (name === "send_message" && rawArgs && typeof rawArgs === "object") {
              const msg = String(decodeTranscriptArg(rawArgs.Message ?? rawArgs.message ?? "") || "").trim();
              if (msg) {
                messages.push({role: "assistant", name: "向主代理汇报", text: msg.slice(0, 4000), ts});
                continue;
              }
            }
            let formattedArgs = "";
            if (typeof rawArgs === "string") {
              formattedArgs = String(decodeTranscriptArg(rawArgs));
            } else if (rawArgs && typeof rawArgs === "object") {
              const decodedObj = {};
              for (const [k, v] of Object.entries(rawArgs)) {
                decodedObj[k] = decodeTranscriptArg(v);
              }
              formattedArgs = JSON.stringify(decodedObj);
            } else {
              formattedArgs = "{}";
            }
            messages.push({role: "tool", name, text: `[${name}] ${formattedArgs.slice(0, 1200)}`, ts});
          }
        }
      } else if (opts.includeTools && typ === "GENERIC" && typeof obj.content === "string" && obj.content.trim()) {
        const cleaned = obj.content
          .replace(/^Created At:[^\n]*\n(?:Completed At:[^\n]*\n)?/i, "")
          .trim();
        if (cleaned) {
          messages.push({role: "tool", text: cleaned.slice(0, 1600), ts});
        }
      }
    }
    if (title === convId.slice(0, 12)) {
      title = capturedPromptTitle || dbAgentName || title;
    }
  } else {
    // Fallback to conversations_fts_content if transcript.jsonl isn't present
    try {
      const dbPath = path.join(agyRoot, "conversation_summaries.db");
      const {DatabaseSync} = await import("node:sqlite");
      const db = new DatabaseSync(dbPath, {readOnly: true});
      try {
        const rows = db.prepare("SELECT c10 AS title, c13 AS user_body, c14 AS agent_body, c4 AS ts FROM conversations_fts_content WHERE c0 = ? ORDER BY c1 ASC" + (copying ? "" : " LIMIT 64")).all(convId);
        for (const r of rows) {
          if (r.title && title === convId.slice(0, 12)) title = String(r.title);
          const ts = parseIsoOrNumMs(r.ts);
          if (r.user_body && String(r.user_body).trim()) messages.push({role: "user", text: String(r.user_body).trim(), ts});
          if (r.agent_body && String(r.agent_body).trim()) messages.push({role: "assistant", text: String(r.agent_body).trim(), ts});
        }
      } finally {
        try { db.close(); } catch {}
      }
    } catch {}
  }

  if (!exists && messages.length === 0) return null;
  const maxMsgs = Number(opts.limit) > 0 ? Math.max(4, Math.min(500, Number(opts.limit))) : 0;
  let finalMessages = messages;
  if (maxMsgs > 0 && messages.length > maxMsgs) {
    finalMessages = [messages[0], ...messages.slice(-(maxMsgs - 1))];
  }
  return {
    engine: "antigravity",
    sessionId: convId,
    title: title.slice(0, 120),
    cwd,
    updatedAt,
    messages: finalMessages,
  };
}

export async function readCrossEngineSession({
  home = process.env.HOME || os.homedir() || "/home/agent",
  ref = "",
  engine = "",
  sessionId = "",
  tail = 24,
  offset = null,
  limit = 30,
  maxChars = 32000,
  includeTools = false,
  includeThoughts = false,
  query = "",
  liveHubSessions = null,
} = {}) {
  const parsed = parseSessionRef(ref || sessionId, engine);
  if (!parsed) {
    return {ok: false, error: "会话引用无效，请输入 galiais://session/<engine>/<id>、engine:id 或会话 ID"};
  }
  const targetEngine = parsed.engine;
  const targetId = parsed.sessionId;
  const opts = {includeTools: Boolean(includeTools), includeThoughts: Boolean(includeThoughts)};
  let resolved = null;

  if (!targetEngine || (targetEngine !== "codex" && targetEngine !== "claude")) {
    const hubRec = await resolveHubSessionRecord(home, targetEngine, targetId, liveHubSessions);
    if (hubRec) {
      resolved = {
        engine: hubRec.engine,
        sessionId: hubRec.sessionId,
        title: String(hubRec.title || hubRec.sessionId).slice(0, 120),
        cwd: hubRec.cwd || "",
        updatedAt: hubRec.updatedAt || 0,
        messages: normalizeHubMessages(hubRec.rawMessages, opts),
      };
    }
  }
  const targetLower = targetId.toLowerCase();
  const allowPrefix = targetLower.length >= 6;
  const readCodexMetaId = async filePath => {
    const head = await readFileSafeStaged(filePath, 12 * 1024);
    if (!head) return "";
    const lines = head.text.split(/\r?\n/).slice(0, 16);
    for (const line of lines) {
      const t = line.trim();
      if (!t.startsWith("{")) continue;
      let obj;
      try { obj = JSON.parse(t); } catch { continue; }
      if (obj.type === "session_meta" && typeof obj.payload?.id === "string" && obj.payload.id.trim()) {
        return obj.payload.id.trim();
      }
    }
    return "";
  };
  const extractCodexStemId = filePath => {
    const base = path.basename(filePath, ".jsonl");
    const m = base.match(/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})$/i);
    return m ? m[1] : base;
  };
  if (!resolved && (!targetEngine || targetEngine === "codex")) {
    const {files: codexEntries} = await collectFilesSortedByMtime(
      path.join(home, ".codex", "sessions"),
      name => name.endsWith(".jsonl"),
      {discoverCap: 2000, scanCap: 1200},
    );
    const codexFiles = codexEntries.map(e => e.path);
    let matchFile = codexFiles.find(f => {
      const base = path.basename(f, ".jsonl").toLowerCase();
      return base === targetLower || base.endsWith(`-${targetLower}`);
    });
    if (!matchFile) {
      const exactMetaMatches = [];
      const prefixMatches = [];
      for (const f of codexFiles) {
        const stemId = extractCodexStemId(f).toLowerCase();
        const baseLower = path.basename(f, ".jsonl").toLowerCase();
        const metaId = (await readCodexMetaId(f)).toLowerCase();
        if (metaId && metaId === targetLower) {
          exactMetaMatches.push(f);
          continue;
        }
        if (allowPrefix) {
          const stemMatch = baseLower.startsWith(targetLower) || stemId.startsWith(targetLower);
          const metaMatch = Boolean(metaId && metaId.startsWith(targetLower));
          if (stemMatch || metaMatch) prefixMatches.push(f);
        }
      }
      if (exactMetaMatches.length === 1) {
        matchFile = exactMetaMatches[0];
      } else if (exactMetaMatches.length > 1) {
        return {
          ok: false,
          ambiguous: true,
          error: `会话 ID 匹配到 ${exactMetaMatches.length} 个 Codex 会话文件，请检查会话目录`,
        };
      } else if (prefixMatches.length === 1) {
        matchFile = prefixMatches[0];
      } else if (prefixMatches.length > 1) {
        const sample = prefixMatches.slice(0, 4).map(f => extractCodexStemId(f)).join("、");
        return {
          ok: false,
          ambiguous: true,
          error: `会话 ID 前缀「${targetId}」匹配到 ${prefixMatches.length} 个 Codex 会话，包括 ${sample}，请提供更完整的会话 ID`,
        };
      }
    }
    if (matchFile) resolved = await readCodexSessionFile(matchFile, opts);
  }
  if (!resolved && (!targetEngine || targetEngine === "claude")) {
    const {files: claudeEntries} = await collectFilesSortedByMtime(
      path.join(home, ".claude", "projects"),
      name => name.endsWith(".jsonl"),
      {discoverCap: 2000, scanCap: 1200},
    );
    const claudeFiles = claudeEntries.map(e => e.path);
    let matchFile = claudeFiles.find(f => path.basename(f, ".jsonl").toLowerCase() === targetLower);
    if (!matchFile && allowPrefix) {
      const prefixMatches = claudeFiles.filter(f => path.basename(f, ".jsonl").toLowerCase().startsWith(targetLower));
      if (prefixMatches.length === 1) {
        matchFile = prefixMatches[0];
      } else if (prefixMatches.length > 1) {
        const sample = prefixMatches.slice(0, 4).map(f => path.basename(f, ".jsonl")).join("、");
        return {
          ok: false,
          ambiguous: true,
          error: `会话 ID 前缀「${targetId}」匹配到 ${prefixMatches.length} 个 Claude 会话，包括 ${sample}，请提供更完整的会话 ID`,
        };
      }
    }
    if (matchFile) resolved = await readClaudeSessionFile(matchFile, opts);
  }
  if (!resolved && (!targetEngine || targetEngine === "antigravity")) {
    resolved = await readAntigravityNativeTranscript(home, targetId, opts);
  }
  if (!resolved && targetEngine) {
    // 兜底：部分 Codex/Claude 委派会话可能也缓存在 Hub agent-sessions
    const hubRec = await resolveHubSessionRecord(home, targetEngine, targetId, liveHubSessions);
    if (hubRec) {
      resolved = {
        engine: hubRec.engine,
        sessionId: hubRec.sessionId,
        title: String(hubRec.title || hubRec.sessionId).slice(0, 120),
        cwd: hubRec.cwd || "",
        updatedAt: hubRec.updatedAt || 0,
        messages: normalizeHubMessages(hubRec.rawMessages, opts),
      };
    }
  }
  if (!resolved) {
    return {
      ok: false,
      error: `未找到会话 ${parsed.sessionLink || targetId}。请运行 galiais session list 查看会话链接`,
    };
  }

  let indexed = resolved.messages.map((m, idx) => ({index: idx, ...m}));
  const qLower = String(query || "").trim().toLowerCase();
  if (qLower) {
    indexed = indexed.filter(m => m.text.toLowerCase().includes(qLower));
  }
  const totalMessages = indexed.length;
  const charBudget = Math.max(2000, Math.min(120000, Number(maxChars) || 32000));
  const useOffset = offset !== null && offset !== undefined && offset !== "" && Number.isFinite(Number(offset));
  let startIndex = 0;
  let endIndex = totalMessages;
  if (useOffset) {
    const off = Math.max(0, Math.min(totalMessages, Math.floor(Number(offset))));
    const lim = Math.max(1, Math.min(200, Math.floor(Number(limit) || 30)));
    startIndex = off;
    endIndex = Math.min(totalMessages, off + lim);
  } else {
    const t = Math.max(1, Math.min(200, Math.floor(Number(tail) || 24)));
    startIndex = Math.max(0, totalMessages - t);
    endIndex = totalMessages;
  }

  const windowSlice = indexed.slice(startIndex, endIndex);
  const perMsgCap = Math.max(800, Math.min(8000, Math.floor(charBudget / 2)));
  const selected = [];
  let usedChars = 0;
  let truncatedByBudget = false;
  if (useOffset) {
    for (const item of windowSlice) {
      const clippedText = item.text.length > perMsgCap ? `${item.text.slice(0, perMsgCap)}\n...(已截断，原长 ${item.text.length} 字符)` : item.text;
      if (selected.length > 0 && usedChars + clippedText.length > charBudget) {
        truncatedByBudget = true;
        break;
      }
      usedChars += clippedText.length;
      selected.push({...item, text: clippedText});
    }
  } else {
    for (let i = windowSlice.length - 1; i >= 0; i--) {
      const item = windowSlice[i];
      const clippedText = item.text.length > perMsgCap ? `${item.text.slice(0, perMsgCap)}\n...(已截断，原长 ${item.text.length} 字符)` : item.text;
      if (selected.length > 0 && usedChars + clippedText.length > charBudget) {
        truncatedByBudget = true;
        break;
      }
      usedChars += clippedText.length;
      selected.unshift({...item, text: clippedText});
    }
  }
  const actualStart = selected.length ? indexed.findIndex(m => m.index === selected[0].index) : startIndex;
  const actualEnd = selected.length ? indexed.findIndex(m => m.index === selected[selected.length - 1].index) + 1 : startIndex;
  const sessionLink = buildSessionLink(resolved.engine, resolved.sessionId);
  const shortLink = buildShortSessionLink(resolved.engine, resolved.sessionId);
  const transcript = selected.map(m => `[#${m.index} ${m.role}]\n${m.text}`).join("\n\n---\n\n");
  return {
    ok: true,
    sessionLink,
    shortLink,
    engine: resolved.engine,
    sessionId: resolved.sessionId,
    title: resolved.title,
    cwd: resolved.cwd,
    updatedAt: resolved.updatedAt,
    totalMessages,
    returnedCount: selected.length,
    startIndex: actualStart,
    endIndex: actualEnd,
    hasMoreBefore: actualStart > 0,
    hasMoreAfter: actualEnd < totalMessages,
    truncatedByBudget,
    messages: selected,
    transcript,
  };
}
