// PurrCat 记忆与历史检索引擎打分模块（零外部依赖，支持中日文 CJK Bigram + BM25 + 衰减模型）

export const MAX_ENTRIES = 4096;
export const MAX_ROW_CHARS = 2048;
export const BM25_K1 = 5.0;
export const BM25_B = 0.75;
export const LENGTH_SMOOTHING = 1024;

export const DEFAULT_DECAY_RATES = Object.freeze({
  permanent: 0,
  pinned: 0,
  safety: 0,
  rule: 0.005,
  preference: 0.01,
  decision: 0.015,
  project: 0.02,
  episode: 0.03,
  context: 0.05,
  transient: 0.10,
  default: 0.02,
});

const EN_STOPWORDS = new Set([
  "a", "about", "above", "after", "again", "against", "all", "am", "an", "and",
  "any", "are", "as", "at", "be", "because", "been", "before", "being", "below",
  "between", "both", "but", "by", "can", "could", "did", "do", "does", "doing",
  "down", "during", "each", "few", "for", "from", "further", "had", "has", "have",
  "having", "he", "her", "here", "hers", "herself", "him", "himself", "his", "how",
  "i", "if", "in", "into", "is", "it", "its", "itself", "just", "me", "might",
  "more", "most", "must", "my", "myself", "of", "off", "on", "once", "only", "or",
  "other", "ought", "our", "ours", "ourselves", "out", "over", "own", "same",
  "shall", "she", "should", "so", "some", "such", "than", "that", "the", "their",
  "theirs", "them", "themselves", "then", "there", "these", "they", "this", "those",
  "through", "to", "too", "under", "until", "up", "very", "was", "we", "were",
  "what", "when", "where", "which", "while", "who", "whom", "why", "will", "with",
  "would", "you", "your", "yours", "yourself", "yourselves",
]);

const CJK_STOPWORDS = new Set([
  // Chinese single-char function words
  "的", "了", "在", "是", "我", "有", "和", "就", "人", "都", "一", "个", "上",
  "也", "很", "到", "说", "要", "去", "你", "会", "着", "看", "这", "那", "之",
  "与", "或", "而", "及", "等", "把", "被", "让", "给", "从", "对", "为", "于",
  "以", "吗", "呢", "吧", "啊", "哦", "嗯", "它", "他", "她", "们", "地", "得",
  // Chinese 2-char function bigrams
  "可以", "但是", "因为", "所以", "如果", "这个", "那个", "以及", "或者", "然后",
  "已经", "还是", "我们", "你们", "他们", "它们", "进行", "通过", "关于", "一个",
  "一些", "什么", "怎么", "如何", "时候", "之后", "之前", "使用",
  // Japanese Kana particles / copulas
  "の", "に", "は", "を", "た", "が", "で", "て", "と", "し", "れ", "さ", "も",
  "か", "な", "へ", "や", "よ", "ね", "わ", "ぞ",
  "する", "です", "ます", "した", "して", "から", "まで", "これ", "それ", "あれ",
  "この", "その", "あの", "こと", "もの", "ため", "よう", "いる", "ある", "なる",
  "れる", "では", "には", "とは",
]);

const WORD_CHAR_RE = /[\p{L}\p{N}]/u;
const HAS_DIGIT_RE = /\d/;

// Bounded LRU caches for terms() and relevanceTokens() (rows <= MAX_ROW_CHARS)
const termsCache = new Map();
const relevanceCache = new Map();
let cacheHits = 0;
let cacheMisses = 0;

function lruGet(cache, key) {
  if (!cache.has(key)) return undefined;
  const val = cache.get(key);
  cache.delete(key);
  cache.set(key, val);
  cacheHits++;
  return val;
}

function lruSet(cache, key, val) {
  if (cache.has(key)) {
    cache.delete(key);
  } else if (cache.size >= MAX_ENTRIES) {
    const oldestKey = cache.keys().next().value;
    cache.delete(oldestKey);
  }
  cache.set(key, val);
}

export function clearScoringCache() {
  termsCache.clear();
  relevanceCache.clear();
  cacheHits = 0;
  cacheMisses = 0;
}

export function getScoringCacheStats() {
  return {
    termsEntries: termsCache.size,
    relevanceEntries: relevanceCache.size,
    maxEntries: MAX_ENTRIES,
    maxRowChars: MAX_ROW_CHARS,
    hits: cacheHits,
    misses: cacheMisses,
  };
}

/**
 * 判断 Unicode 码点是否属于 Han 或 Kana（排除 Hangul，因为韩文采用空格分词）。
 * Han: 3400-4DBF, 4E00-9FFF, F900-FAFF, 20000-2EBEF
 * Kana: 3040-30FF, 31F0-31FF
 */
export function isCjkCodePoint(cp) {
  if (typeof cp !== "number" || !Number.isInteger(cp) || cp < 0x3040) return false;
  // Kana
  if ((cp >= 0x3040 && cp <= 0x30FF) || (cp >= 0x31F0 && cp <= 0x31FF)) return true;
  // Han (BMP + CJK Ext A + Compatibility + Ext B..G+)
  if (
    (cp >= 0x3400 && cp <= 0x4DBF) ||
    (cp >= 0x4E00 && cp <= 0x9FFF) ||
    (cp >= 0xF900 && cp <= 0xFAFF) ||
    (cp >= 0x20000 && cp <= 0x2EBEF)
  ) {
    return true;
  }
  return false;
}

/** 判断单个字符（支持代理对）或码点是否属于 CJK（Han/Kana，不含 Hangul）。 */
export function isCjkChar(ch) {
  if (typeof ch === "number") return isCjkCodePoint(ch);
  if (typeof ch !== "string" || ch.length === 0) return false;
  return isCjkCodePoint(ch.codePointAt(0));
}

function normalizeText(text) {
  if (text == null) return "";
  return String(text).normalize("NFKC").toLowerCase();
}

/**
 * 将文本切分为连续的 script runs（区分 CJK 连续串与非 CJK 词串，如拉丁/数字/韩文）。
 * 标点、空白与符号作为自然切分边界。
 */
export function scriptRuns(text) {
  const norm = normalizeText(text);
  if (!norm) return [];
  const runs = [];
  let curKind = null; // "cjk" | "non_cjk" | null
  let buf = [];

  const flush = () => {
    if (curKind && buf.length > 0) {
      runs.push({
        kind: curKind,
        isCjk: curKind === "cjk",
        text: buf.join(""),
      });
    }
    curKind = null;
    buf = [];
  };

  for (const ch of norm) {
    const cp = ch.codePointAt(0);
    if (isCjkCodePoint(cp)) {
      if (curKind !== "cjk") flush();
      curKind = "cjk";
      buf.push(ch);
    } else if (WORD_CHAR_RE.test(ch)) {
      if (curKind !== "non_cjk") flush();
      curKind = "non_cjk";
      buf.push(ch);
    } else {
      flush();
    }
  }
  flush();
  return runs;
}

function extractTokensList(normText, { minWordLen = 2, allowSingleDigit = true } = {}) {
  const runs = scriptRuns(normText);
  const out = [];
  for (const run of runs) {
    if (run.isCjk) {
      const chars = Array.from(run.text);
      if (chars.length === 1) {
        if (!CJK_STOPWORDS.has(chars[0])) out.push(chars[0]);
      } else {
        for (let i = 0; i < chars.length - 1; i++) {
          const bg = chars[i] + chars[i + 1];
          if (!CJK_STOPWORDS.has(bg)) out.push(bg);
        }
      }
    } else {
      const w = run.text;
      if (EN_STOPWORDS.has(w)) continue;
      if (w.length >= minWordLen || (allowSingleDigit && HAS_DIGIT_RE.test(w))) {
        out.push(w);
      }
    }
  }
  return out;
}

/**
 * 提取检索词集合：NFKC + 小写，重叠 2-char CJK bigrams（单字 CJK 回退保留）+ 非 CJK 词（长度 >= 2 或含数字），过滤中英文停用词。
 */
export function terms(text) {
  const norm = normalizeText(text);
  if (!norm) return new Set();
  if (norm.length <= MAX_ROW_CHARS) {
    const cached = lruGet(termsCache, norm);
    if (cached) return new Set(cached);
    cacheMisses++;
    const list = extractTokensList(norm, { minWordLen: 2, allowSingleDigit: true });
    const deduped = Array.from(new Set(list));
    lruSet(termsCache, norm, deduped);
    return new Set(deduped);
  }
  return new Set(extractTokensList(norm, { minWordLen: 2, allowSingleDigit: true }));
}

/**
 * 提取语义相关性/抗幻觉内容词集合：非 CJK 词需长度 >= 3，CJK 保持 bigram/单字回退规则。
 */
export function relevanceTokens(text) {
  const norm = normalizeText(text);
  if (!norm) return new Set();
  if (norm.length <= MAX_ROW_CHARS) {
    const cached = lruGet(relevanceCache, norm);
    if (cached) return new Set(cached);
    cacheMisses++;
    const list = extractTokensList(norm, { minWordLen: 3, allowSingleDigit: false });
    const deduped = Array.from(new Set(list));
    lruSet(relevanceCache, norm, deduped);
    return new Set(deduped);
  }
  return new Set(extractTokensList(norm, { minWordLen: 3, allowSingleDigit: false }));
}

/** 统计文本中每个检索词的出现频次（保留重复，供 BM25 词频饱和度计算）。 */
export function termFrequencies(text) {
  const norm = normalizeText(text);
  const freqs = new Map();
  if (!norm) return freqs;
  const list = extractTokensList(norm, { minWordLen: 2, allowSingleDigit: true });
  for (const tok of list) {
    freqs.set(tok, (freqs.get(tok) || 0) + 1);
  }
  return freqs;
}

/** BM25+ / Robertson IDF: ln(1 + (total - holding + 0.5) / (holding + 0.5))，非法参数回退 ln(2)。 */
export function inverseDocumentFrequency(holding, total) {
  if (
    !Number.isFinite(total) ||
    !Number.isFinite(holding) ||
    total <= 0 ||
    holding < 0 ||
    holding > total
  ) {
    return Math.LN2;
  }
  const ratio = (total - holding + 0.5) / (holding + 0.5);
  if (ratio <= 0) return Math.LN2;
  return Math.log(1 + ratio);
}

/**
 * BM25 词频饱和度（k1 = 5.0, b = 0.75, 长度平滑 1024）。
 * 当 hits = 1 且 docChars = meanDocChars 时恰好返回 1.0，随 hits 饱和至 k1 + 1 = 6.0。
 */
export function saturatedFrequency(hits, docChars, meanDocChars = LENGTH_SMOOTHING) {
  if (!Number.isFinite(hits) || hits <= 0) return 0;
  const safeDoc = Number.isFinite(docChars) && docChars > 0 ? docChars : 0;
  const safeMean = Number.isFinite(meanDocChars) && meanDocChars > 0 ? meanDocChars : LENGTH_SMOOTHING;
  const normLen = (safeDoc + LENGTH_SMOOTHING) / (safeMean + LENGTH_SMOOTHING);
  const denom = hits + BM25_K1 * (1 - BM25_B + BM25_B * normLen);
  if (denom <= 0) return 0;
  return (hits * (BM25_K1 + 1)) / denom;
}

/**
 * 计算查询词集合对目标文本的词法证据得分与准入判定：
 * admitted = matched.length >= Math.min(2, queryTerms.size) && coverage >= 0.5
 */
export function lexicalEvidence(queryTerms, text, { idfMap, meanDocChars = LENGTH_SMOOTHING } = {}) {
  const qSet = queryTerms instanceof Set
    ? queryTerms
    : Array.isArray(queryTerms)
      ? new Set(queryTerms)
      : terms(queryTerms);

  if (qSet.size === 0) {
    return { matched: [], coverage: 0, score: 0, admitted: false };
  }

  const rawText = String(text || "");
  const freqs = termFrequencies(rawText);
  const matched = [];
  let score = 0;

  for (const tok of qSet) {
    const hits = freqs.get(tok) || 0;
    if (hits > 0) {
      matched.push(tok);
      let idf = Math.LN2;
      if (idfMap instanceof Map && idfMap.has(tok)) {
        const v = idfMap.get(tok);
        if (Number.isFinite(v) && v > 0) idf = v;
      } else if (idfMap && typeof idfMap === "object" && Object.hasOwn(idfMap, tok)) {
        const v = idfMap[tok];
        if (Number.isFinite(v) && v > 0) idf = v;
      }
      score += idf * saturatedFrequency(hits, rawText.length, meanDocChars);
    }
  }

  const coverage = matched.length / qSet.size;
  const admitted = matched.length >= Math.min(2, qSet.size) && coverage >= 0.5;
  return { matched, coverage, score, admitted };
}

function clamp01(value, fallback = 0.5) {
  if (!Number.isFinite(value)) return fallback;
  return Math.max(0, Math.min(1, value));
}

/** 多标签有效衰减率：取所有匹配标签中的最小衰减率（最耐久标签决定衰退速度）。 */
export function effectiveDecayRate(tags, decayRates = DEFAULT_DECAY_RATES) {
  const rates = decayRates || DEFAULT_DECAY_RATES;
  const getRate = key => {
    if (rates instanceof Map) return rates.get(key);
    return Object.hasOwn(rates, key) ? rates[key] : undefined;
  };
  const list = Array.isArray(tags)
    ? tags
    : tags instanceof Set
      ? Array.from(tags)
      : typeof tags === "string" && tags.trim()
        ? [tags.trim()]
        : [];

  let minRate = Infinity;
  for (const tag of list) {
    const k = String(tag || "").trim().toLowerCase();
    const r = getRate(k);
    if (typeof r === "number" && Number.isFinite(r) && r >= 0 && r < minRate) {
      minRate = r;
    }
  }
  if (minRate !== Infinity) return minRate;
  const fallback = getRate("default");
  return typeof fallback === "number" && Number.isFinite(fallback) && fallback >= 0
    ? fallback
    : DEFAULT_DECAY_RATES.default;
}

/** 记忆召回得分：relevance * (0.7 + 0.3 * importance) * exp(-decayRate * daysOld) */
export function recallScore(relevance, importance = 0.5, decayRate = 0, daysOld = 0) {
  const rel = Number.isFinite(relevance) && relevance > 0 ? relevance : 0;
  const imp = clamp01(importance, 0.5);
  const rate = Number.isFinite(decayRate) && decayRate > 0 ? decayRate : 0;
  const age = Number.isFinite(daysOld) && daysOld > 0 ? daysOld : 0;
  return rel * (0.7 + 0.3 * imp) * Math.exp(-rate * age);
}

/** 衰减淡出阈值线（默认 0.50）。 */
export function fadeLine(minGate = 0.50) {
  if (!Number.isFinite(minGate)) return 0.50;
  return Math.max(0.01, Math.min(1.0, minGate));
}

/**
 * 距离淡出线还剩多少天：rate <= 0 返回 null（永不衰减），已低于淡出线返回 0。
 * 求解 start * exp(-rate * t) = line => t = ln(start / line) / rate, remaining = max(0, t - daysOld)。
 */
export function daysToLine(start, rate, daysOld = 0, minGate = 0.50) {
  if (!Number.isFinite(rate) || rate <= 0) return null;
  const line = fadeLine(minGate);
  const safeStart = Number.isFinite(start) ? start : 0;
  if (safeStart <= line) return 0;
  const totalDays = Math.log(safeStart / line) / rate;
  const age = Number.isFinite(daysOld) && daysOld > 0 ? daysOld : 0;
  const remaining = totalDays - age;
  return remaining <= 0 ? 0 : remaining;
}

/** 衰减状态分段：0 -> "faded"，<= 7 -> "fading"，其余（含 null 永不衰减）-> "strong"。 */
export function decayState(daysUntil) {
  if (daysUntil === null || daysUntil === undefined || daysUntil === Infinity) return "strong";
  if (!Number.isFinite(daysUntil) || daysUntil <= 0) return "faded";
  if (daysUntil <= 7) return "fading";
  return "strong";
}

/**
 * 综合排序得分：
 * base = evidenceScore * (0.85 + 0.15 * importance)
 * 先乘时效增强 1 + recencyBoost / (1 + max(0, ageDays) / 7.0)，再叠加封顶 0.10 的同会话加分。
 */
export function rankScore(
  evidenceScore,
  {
    importance = 0.5,
    sameSession = false,
    sessionAffinity = 0.10,
    recencyBoost = 0.15,
    ageDays = 0,
  } = {},
) {
  const ev = Number.isFinite(evidenceScore) && evidenceScore > 0 ? evidenceScore : 0;
  const imp = clamp01(importance, 0.5);
  const boost = Number.isFinite(recencyBoost) && recencyBoost > 0 ? recencyBoost : 0;
  const age = Number.isFinite(ageDays) && ageDays > 0 ? ageDays : 0;
  const base = ev * (0.85 + 0.15 * imp);
  const recencyMultiplier = 1 + boost / (1 + age / 7.0);
  const affinity = sameSession
    ? Math.min(Number.isFinite(sessionAffinity) && sessionAffinity > 0 ? sessionAffinity : 0, 0.10)
    : 0;
  return base * recencyMultiplier + affinity;
}
