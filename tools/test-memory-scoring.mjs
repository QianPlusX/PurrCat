import assert from "node:assert/strict";
import fsp from "node:fs/promises";
import os from "node:os";
import path from "node:path";
import {DatabaseSync} from "node:sqlite";
import {
  MAX_ENTRIES,
  MAX_ROW_CHARS,
  clearScoringCache,
  daysToLine,
  decayState,
  effectiveDecayRate,
  fadeLine,
  getScoringCacheStats,
  inverseDocumentFrequency,
  isCjkChar,
  lexicalEvidence,
  rankScore,
  recallScore,
  relevanceTokens,
  saturatedFrequency,
  scriptRuns,
  terms,
} from "../runtime/memory-scoring.mjs";
import {searchAllEnginesHistory} from "../runtime/history-search.mjs";

// 1. isCjkChar: Han (BMP, Ext A, Compat, Ext B surrogate pair) + Kana, excluding Hangul & Latin
assert.equal(isCjkChar("汉"), true);
assert.equal(isCjkChar("\u3400"), true); // Ext A
assert.equal(isCjkChar("\uF900"), true); // Compatibility
assert.equal(isCjkChar(String.fromCodePoint(0x20000)), true); // Ext B surrogate pair
assert.equal(isCjkChar("あ"), true); // Hiragana
assert.equal(isCjkChar("カ"), true); // Katakana
assert.equal(isCjkChar("\u31F0"), true); // Katakana Phonetic Extensions
assert.equal(isCjkChar("한"), false); // Hangul excluded
assert.equal(isCjkChar("글"), false);
assert.equal(isCjkChar("A"), false);
assert.equal(isCjkChar(""), false);

// 2. scriptRuns: mixed scripts + NFKC normalization
const runs = scriptRuns("修复Auth认证_ＡＢＣ123 データベース 한국어!");
assert.deepEqual(
  runs.map(r => `${r.kind}:${r.text}`),
  ["cjk:修复", "non_cjk:auth", "cjk:认证", "non_cjk:abc123", "cjk:データベース", "non_cjk:한국어"],
);

// 3. terms() & relevanceTokens(): CJK bigrams, single-char fallback, Ext B surrogate pair, stopwords
const t1 = terms("修复数据库迁移 with node 22 and python 3");
assert.ok(t1.has("修复") && t1.has("数据") && t1.has("据库") && t1.has("迁移"));
assert.ok(t1.has("node") && t1.has("22") && t1.has("python") && t1.has("3"));
assert.equal(t1.has("with"), false);
assert.equal(t1.has("and"), false);

const r1 = relevanceTokens("修复数据库迁移 with go to node 22 and python 3");
assert.ok(r1.has("修复") && r1.has("数据") && r1.has("node") && r1.has("python"));
assert.equal(r1.has("go"), false); // non-CJK len < 3 dropped by relevanceTokens
assert.equal(r1.has("22"), false);
assert.equal(r1.has("3"), false);

const singleCjk = terms("猫 and 狗");
assert.ok(singleCjk.has("猫") && singleCjk.has("狗"));
const extB = terms(`${String.fromCodePoint(0x20000)}${String.fromCodePoint(0x20001)}`);
assert.equal(extB.size, 1);
assert.ok(extB.has(`${String.fromCodePoint(0x20000)}${String.fromCodePoint(0x20001)}`));

// 4. Bounded LRU cache: MAX_ENTRIES=4096 & skip > MAX_ROW_CHARS=2048
clearScoringCache();
const oversized = "alpha ".repeat(450); // > 2048 chars
assert.ok(oversized.length > MAX_ROW_CHARS);
assert.ok(terms(oversized).has("alpha"));
assert.equal(getScoringCacheStats().termsEntries, 0);

for (let i = 0; i < MAX_ENTRIES + 64; i++) {
  terms(`cachekey_${i} payload`);
}
const stats = getScoringCacheStats();
assert.equal(stats.termsEntries, MAX_ENTRIES);
assert.ok(stats.misses >= MAX_ENTRIES + 64);
terms(`cachekey_${MAX_ENTRIES + 63} payload`);
assert.ok(getScoringCacheStats().hits >= 1);

// 5. IDF & BM25 saturatedFrequency
const idfRare = inverseDocumentFrequency(1, 100);
const idfCommon = inverseDocumentFrequency(80, 100);
assert.ok(idfRare > idfCommon && idfCommon > 0);
assert.equal(inverseDocumentFrequency(-1, 10), Math.LN2);
assert.equal(inverseDocumentFrequency(5, 0), Math.LN2);
assert.ok(Math.abs(idfRare - Math.log(1 + (100 - 1 + 0.5) / (1 + 0.5))) < 1e-12);

assert.equal(saturatedFrequency(0, 500, 1024), 0);
assert.ok(Math.abs(saturatedFrequency(1, 1024, 1024) - 1.0) < 1e-12);
const sf1 = saturatedFrequency(1, 500, 1024);
const sf5 = saturatedFrequency(5, 500, 1024);
const sf1000 = saturatedFrequency(1000, 500, 1024);
assert.ok(sf1 < sf5 && sf5 < sf1000 && sf1000 < 6.0);
assert.ok(saturatedFrequency(2, 200, 1024) > saturatedFrequency(2, 4000, 1024));

// 6. lexicalEvidence admission & scoring
const qSingle = terms("sqlite");
const evSingle = lexicalEvidence(qSingle, "Node 22 built-in sqlite database");
assert.equal(evSingle.admitted, true);
assert.equal(evSingle.coverage, 1);

const qTwo = terms("sqlite migration");
const evPartialTwo = lexicalEvidence(qTwo, "Node 22 built-in sqlite database");
assert.equal(evPartialTwo.matched.length, 1);
assert.equal(evPartialTwo.coverage, 0.5);
assert.equal(evPartialTwo.admitted, false); // requires matched >= Math.min(2, 2) = 2

const qThree = terms("sqlite migration rollback");
const evTwoOfThree = lexicalEvidence(qThree, "Run sqlite migration cleanly");
assert.equal(evTwoOfThree.matched.length, 2);
assert.equal(evTwoOfThree.admitted, true); // 2 >= 2 && 2/3 >= 0.5

const evCjk = lexicalEvidence(terms("修复认证超时"), "今天彻底修复了用户认证服务超时的问题");
assert.equal(evCjk.admitted, true);
assert.ok(evCjk.score > 0);

// 7. recallScore, effectiveDecayRate, fadeLine, daysToLine, decayState
assert.equal(effectiveDecayRate(["episode", "safety"]), 0);
assert.equal(effectiveDecayRate(["transient", "preference"]), 0.01);
const rNow = recallScore(1.0, 0.8, 0.02, 0);
const rOld = recallScore(1.0, 0.8, 0.02, 30);
assert.ok(Math.abs(rNow - (0.7 + 0.3 * 0.8)) < 1e-12);
assert.ok(rOld < rNow);

assert.equal(fadeLine(), 0.50);
assert.equal(daysToLine(0.9, 0, 10), null);
assert.equal(decayState(null), "strong");
assert.equal(daysToLine(0.45, 0.02, 0), 0);
assert.equal(decayState(0), "faded");
const remDays = daysToLine(0.85, 0.02, 22);
assert.ok(remDays > 0 && remDays <= 7);
assert.equal(decayState(remDays), "fading");
assert.equal(decayState(15), "strong");

// 8. rankScore: multiplicative recency BEFORE flat additive sessionAffinity capped at 0.10
const expectedRank = (2.0 * (0.85 + 0.15 * 0.6)) * (1 + 0.15 / (1 + 7 / 7.0)) + 0.10;
const actualRank = rankScore(2.0, {
  importance: 0.6,
  sameSession: true,
  sessionAffinity: 0.50, // must cap at 0.10
  recencyBoost: 0.15,
  ageDays: 7,
});
assert.ok(Math.abs(actualRank - expectedRank) < 1e-12);
const noSessionRank = rankScore(2.0, { importance: 0.6, sameSession: false, recencyBoost: 0.15, ageDays: 7 });
assert.ok(Math.abs((actualRank - noSessionRank) - 0.10) < 1e-12);

// 9. Upgraded history-search.mjs: CJK bigram + BM25 + recency + short/symbol exact match preservation
const tmpHome = await fsp.mkdtemp(path.join(os.tmpdir(), "purrcat-history-scoring-"));
try {
  await fsp.mkdir(path.join(tmpHome, ".claude", "projects", "demo"), { recursive: true });
  await fsp.mkdir(path.join(tmpHome, ".codex", "sessions", "2026"), { recursive: true });
  await fsp.mkdir(path.join(tmpHome, ".gemini", "antigravity-cli"), { recursive: true });
  await fsp.mkdir(path.join(tmpHome, ".galiais", "agent-sessions", "pi"), { recursive: true });

  // Non-contiguous CJK sessions across all 4 storage backends
  const claudeFreshPath = path.join(tmpHome, ".claude", "projects", "demo", "claude-cjk-fresh.jsonl");
  const claudeStalePath = path.join(tmpHome, ".claude", "projects", "demo", "claude-cjk-stale.jsonl");
  await fsp.writeFile(
    claudeFreshPath,
    JSON.stringify({ type: "user", cwd: "/repo/app", message: { content: "彻底修复了用户认证服务的连接超时问题" } }) + "\n",
  );
  await fsp.writeFile(
    claudeStalePath,
    JSON.stringify({
      type: "user",
      cwd: "/repo/app",
      message: { content: `${"无关日志填充 ".repeat(400)} 修复了用户认证服务的连接超时问题` },
    }) + "\n",
  );
  const oldDate = new Date(Date.now() - 45 * 86_400_000);
  await fsp.utimes(claudeStalePath, oldDate, oldDate);

  await fsp.writeFile(
    path.join(tmpHome, ".codex", "sessions", "2026", "codex-cjk.jsonl"),
    JSON.stringify({ type: "response_item", cwd: "/repo/codex", payload: { content: "排查并修复网关认证超时异常与 /etc/hosts 解析" } }) + "\n",
  );

  await fsp.writeFile(
    path.join(tmpHome, ".galiais", "agent-sessions", "pi", "pi-cjk.json"),
    JSON.stringify({
      id: "pi-cjk",
      title: "认证超时排障",
      cwd: "/repo/pi",
      updatedAt: Date.now(),
      messages: [{ id: "m1", role: "user", text: "本次修复了微服务认证模块的超时错误 E404" }],
    }),
  );

  const agyDb = new DatabaseSync(path.join(tmpHome, ".gemini", "antigravity-cli", "conversation_summaries.db"));
  agyDb.exec("CREATE TABLE conversation_summaries (conversation_id TEXT, title TEXT, summary TEXT, workspace TEXT, updated_at INTEGER)");
  agyDb.prepare("INSERT INTO conversation_summaries VALUES (?, ?, ?, ?, ?)").run(
    "agy-cjk",
    "服务稳定性",
    "已完成修复分布式认证超时的问题",
    "/repo/agy",
    Date.now(),
  );
  agyDb.close();

  // CJK bigram non-contiguous query matches across all 4 engines
  const cjkRes = await searchAllEnginesHistory({
    query: "修复认证超时",
    engines: ["claude", "codex", "antigravity", "pi"],
    home: tmpHome,
  });
  assert.equal(cjkRes.ok, true);
  assert.equal(cjkRes.counts.claude, 2);
  assert.equal(cjkRes.counts.codex, 1);
  assert.equal(cjkRes.counts.antigravity, 1);
  assert.equal(cjkRes.counts.pi, 1);

  // Fresh focused Claude session outranks stale bloated Claude session via BM25 length + recency
  const claudeHits = cjkRes.results.filter(r => r.engine === "claude");
  assert.equal(claudeHits[0].sessionId, "claude-cjk-fresh");
  assert.ok(claudeHits[0].score > claudeHits[1].score);

  // Short / symbol exact substring queries still admitted
  const pathRes = await searchAllEnginesHistory({ query: "/etc/hosts", engines: ["codex"], home: tmpHome });
  assert.equal(pathRes.results.length, 1);
  assert.equal(pathRes.results[0].sessionId, "codex-cjk");

  const errRes = await searchAllEnginesHistory({ query: "E404", engines: ["pi"], home: tmpHome });
  assert.equal(errRes.results.length, 1);
  assert.equal(errRes.results[0].sessionId, "pi-cjk");
} finally {
  await fsp.rm(tmpHome, { recursive: true, force: true });
}

console.log("MEMORY_SCORING_TESTS_PASSED");
