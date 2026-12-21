// Model capability metadata written into OpenCode, Pi and OMP configs.
// These agents learn a model's context window and thinking levels from their
// own config files, not from the ACP model list, so the gateway sync must
// carry the provider's capabilities across.

import {normalizeInputTypes} from "./model-input-types.mjs";

const MODEL_TOKEN_RE = /^[a-z0-9][a-z0-9._-]{0,47}$/i;
const PI_LEVELS = ["off", "minimal", "low", "medium", "high", "xhigh", "max"];
const PI_LEVEL_SET = new Set(PI_LEVELS);
const OMP_LEVEL_SET = new Set(["minimal", "low", "medium", "high", "xhigh", "max"]);

function positiveInteger(value) {
  const number = Number(value);
  return Number.isFinite(number) && number > 0 ? Math.round(number) : null;
}

function uniqueStrings(value) {
  if (!Array.isArray(value)) return [];
  return [...new Set(value.map(item => String(item || "").trim()).filter(Boolean))];
}

function normalizeEfforts(value) {
  const efforts = uniqueStrings(value)
    .map(item => item.toLowerCase())
    .filter(item => MODEL_TOKEN_RE.test(item) && item !== "default");
  return [...new Set(efforts)];
}

function capabilityRecords(providerInfo) {
  const records = providerInfo?.modelCapabilities;
  return records && typeof records === "object" && !Array.isArray(records) ? records : {};
}

function effortRecords(providerInfo) {
  const records = providerInfo?.modelEfforts;
  return records && typeof records === "object" && !Array.isArray(records) ? records : {};
}

function mappedModel(providerInfo, model) {
  const map = providerInfo?.modelMap;
  return map && typeof map === "object" && typeof map[model] === "string" && map[model].trim()
    ? map[model].trim()
    : model;
}

/** Normalized model specs used by every unified-gateway agent config writer. */
export function unifiedGatewayModelSpecs(providerInfo) {
  const seen = new Set();
  const models = [];
  const candidates = [...(Array.isArray(providerInfo?.models) ? providerInfo.models : []), providerInfo?.model];
  for (const raw of candidates) {
    if (typeof raw !== "string") continue;
    const model = raw.trim();
    if (!model || model.length > 200 || /[\r\n\0]/.test(model) || seen.has(model)) continue;
    seen.add(model);
    models.push(model);
    if (models.length >= 200) break;
  }
  if (!models.length) {
    throw new Error(`服务商 ${providerInfo?.name || providerInfo?.id || ""} 没有可用模型，请先在服务商设置中添加模型`);
  }
  const capabilities = capabilityRecords(providerInfo);
  const effortsByModel = effortRecords(providerInfo);
  return models.map(model => {
    const target = mappedModel(providerInfo, model);
    const capability = capabilities[model] || capabilities[target] || {};
    const efforts = normalizeEfforts(effortsByModel[model] || effortsByModel[target] || []);
    const supportsReasoning = capability.supportsReasoning === true || efforts.length > 0;
    return {
      id: model,
      name: model,
      contextWindow: positiveInteger(capability.contextWindow),
      maxOutputTokens: positiveInteger(capability.maxOutputTokens),
      inputTypes: normalizeInputTypes(capability.inputTypes),
      supportsReasoning,
      efforts,
    };
  });
}

function openCodeInputs(spec) {
  const input = (spec.inputTypes || []).filter(kind => kind === "text" || kind === "image");
  return input.includes("image") ? ["text", "image"] : null;
}

function openCodeVariantObject(efforts) {
  return Object.fromEntries(efforts.map(level => [level, {reasoningEffort: level}]));
}

function openCodeVariantList(efforts) {
  return efforts.map(level => ({id: level, settings: {reasoningEffort: level}}));
}

/** OpenCode 1 model entry (provider.<id>.models.<model>). */
export function openCodeLegacyModelEntry(spec) {
  const entry = {name: spec.name};
  if (spec.contextWindow || spec.maxOutputTokens) {
    // OpenCode 1 requires both sizes; 0 is its own unknown-window default.
    entry.limit = {context: spec.contextWindow || 0, output: spec.maxOutputTokens || 0};
  }
  const inputs = openCodeInputs(spec);
  if (inputs) entry.modalities = {input: inputs, output: ["text"]};
  if (spec.supportsReasoning) entry.reasoning = true;
  entry.variants = openCodeVariantObject(spec.efforts);
  return entry;
}

/** OpenCode 2 model entry (providers.<id>.models.<model>). */
export function openCodeNativeModelEntry(spec) {
  const entry = {name: spec.name};
  const inputs = openCodeInputs(spec);
  if (inputs) entry.capabilities = {tools: true, input: inputs, output: ["text"]};
  if (spec.contextWindow || spec.maxOutputTokens) entry.limit = {context: spec.contextWindow || 0, output: spec.maxOutputTokens || 0};
  // An empty list is meaningful: OpenCode 2 otherwise invents low/medium/high.
  entry.variants = openCodeVariantList(spec.efforts);
  return entry;
}

/** Pi models.json model entry. */
export function piModelEntry(spec) {
  const entry = {id: spec.id, name: spec.name, reasoning: spec.supportsReasoning};
  if (spec.contextWindow) entry.contextWindow = spec.contextWindow;
  if (spec.maxOutputTokens) entry.maxTokens = spec.maxOutputTokens;
  if (openCodeInputs(spec)) entry.input = ["text", "image"];
  const levels = [];
  for (const level of spec.efforts) {
    const mapped = level === "none" ? "off" : level;
    if (PI_LEVEL_SET.has(mapped) && !levels.includes(mapped)) levels.push(mapped);
  }
  if (levels.length) {
    entry.thinkingLevelMap = Object.fromEntries(levels.map(level => [level, level]));
    // Levels the provider never enabled stay unavailable so Pi clamps its default to a configured tier.
    for (const level of PI_LEVELS) {
      if (level !== "off" && !levels.includes(level)) entry.thinkingLevelMap[level] = null;
    }
  }
  return entry;
}

function yamlScalar(value) {
  return "'" + String(value).replace(/'/g, "''") + "'";
}

// Only roots and direct provider keys are editable. Leave nested model YAML untouched.
function ompMappingKey(line) {
  const match = /^("(?:\\.|[^"\\])*"|'(?:''|[^'])*'|[^\s"'#:[\]{}&*!?|>@%-][^:]*?)\s*:(?=\s|$)(.*)$/.exec(line);
  if (!match) throw new Error("models.yml 包含不支持的映射键，已保留原文件");
  const raw = match[1];
  const key = raw.startsWith('"') ? JSON.parse(raw) : raw.startsWith("'") ? raw.slice(1, -1).replace(/''/g, "'") : raw;
  return {key, value: match[2].trim()};
}

function ompProviderRange(lines, providerKey) {
  const roots = new Set(), providers = new Set();
  let root = -1, limit = lines.length, indent = "", start = -1, end = -1, inTarget = false;
  for (let i = 0; i < lines.length; ++i) {
    const line = lines[i];
    if (!line.trim() || line.trimStart().startsWith("#")) continue;
    if (/^ *\t/.test(line)) throw new Error("models.yml 缩进无效");
    if (line.startsWith(" ")) continue;
    if (/^---\s*(?:#.*)?$/.test(line) && !roots.size && root < 0) continue;
    const {key, value} = ompMappingKey(line);
    if (roots.has(key)) throw new Error("models.yml 根键重复，已保留原文件");
    roots.add(key);
    if (root >= 0 && limit === lines.length) limit = i;
    if (key !== "providers") continue;
    if (value && !value.startsWith("#")) throw new Error("models.yml 的 providers 需要使用分行映射");
    root = i;
  }
  if (root < 0) return null;
  for (let i = root + 1; i < limit; ++i) {
    const line = lines[i], trimmed = line.trimStart();
    if (!trimmed || trimmed.startsWith("#")) continue;
    const spaces = line.slice(0, line.length - trimmed.length);
    if (!indent) indent = spaces;
    if (spaces.length < indent.length) throw new Error("models.yml 的 providers 缩进无效");
    if (spaces === indent) {
      const {key, value} = ompMappingKey(trimmed);
      if (providers.has(key)) throw new Error("models.yml 服务商键重复，已保留原文件");
      providers.add(key);
      inTarget = key === providerKey;
      if (inTarget) {
        if (value && !value.startsWith("#")) throw new Error("models.yml 的网关需要使用分行映射");
        start = end = i;
      }
    }
    if (inTarget) end = i;
  }
  return {start, end, limit, indent: indent || "  "};
}

export function mergeOmpGatewayProvider(text, providerKey, renderLines) {
  const source = String(text || "").replace(/\r\n/g, "\n").replace(/\n+$/, "");
  const lines = source ? source.split("\n") : [];
  const range = ompProviderRange(lines, providerKey);
  const block = renderLines(range?.indent || "  ");
  if (!range) {
    if (lines.length) lines.push("");
    lines.push("providers:", ...block);
  } else if (range.start < 0) {
    lines.splice(range.limit, 0, ...block);
  } else {
    const comment = ompMappingKey(lines[range.start].trimStart()).value;
    if (comment) block[0] += " " + comment;
    lines.splice(range.start, range.end - range.start + 1, ...block);
  }
  if (!(ompProviderRange(lines, providerKey)?.start >= 0)) throw new Error("网关配置校验失败");
  return lines.join("\n") + "\n";
}

/** OMP models.yml model block lines. */
export function ompModelLines(spec, indent) {
  const child = indent + "  ";
  const nested = indent + "    ";
  const lines = [`${indent}- id: ${yamlScalar(spec.id)}`, `${child}name: ${yamlScalar(spec.name)}`];
  if (spec.contextWindow) lines.push(`${child}contextWindow: ${spec.contextWindow}`);
  if (spec.maxOutputTokens) lines.push(`${child}maxTokens: ${spec.maxOutputTokens}`);
  if (spec.supportsReasoning) lines.push(`${child}reasoning: true`);
  const efforts = [];
  for (const level of spec.efforts) {
    if (OMP_LEVEL_SET.has(level) && !efforts.includes(level)) efforts.push(level);
  }
  if (efforts.length) {
    lines.push(`${child}thinking:`);
    lines.push(`${nested}mode: 'effort'`);
    lines.push(`${nested}efforts: [${efforts.join(", ")}]`);
  }
  if (openCodeInputs(spec)) lines.push(`${child}input: [text, image]`);
  return lines;
}
