import {randomBytes} from "node:crypto";

/**
 * 热插拔 LLM 协议转换器桥接层（Wave 2）：
 * - 修复 `toUpstream` 仅返回 `{headers}` / `{path}` 时误抹除请求体的问题
 * - 完整提取 `thinking`/推理文本与缓存 Token（`cacheReadTokens` / `cacheCreationTokens`）
 * - 支持真实 SSE 逐帧流式转换（`fromUpstreamChunk`），同时兼容非流式 JSON `fromUpstream`
 * - 为 `translateResponse` / `translateChunk` 透传 `signal` 并包装可故障转移的 503 错误
 */

export function normalizePluginRequestBody(translated, originalBody) {
  if (!translated || typeof translated !== "object" || Array.isArray(translated)) {
    return translated !== undefined ? translated : originalBody;
  }
  if (translated.body !== undefined) return translated.body;
  const envelopeOnly = Object.keys(translated).every(k => ["headers", "path", "url", "method", "query"].includes(k));
  return envelopeOnly ? originalBody : translated;
}

export function extractRichTranslatedPayload(out) {
  const emptyUsage = {inputTokens: 0, outputTokens: 0, cacheReadTokens: 0, cacheCreationTokens: 0};
  if (typeof out === "string") return {text: out, thinking: "", toolCalls: [], stopReason: "end_turn", usage: emptyUsage};
  if (!out || typeof out !== "object") return {text: "", thinking: "", toolCalls: [], stopReason: "end_turn", usage: emptyUsage};

  let text = "";
  let thinking = "";
  const toolCalls = [];
  const pushTool = (id, name, rawArgs) => {
    const cleanName = String(name || "").trim();
    if (!cleanName) return;
    const callId = String(id || `call_${randomBytes(6).toString("hex")}`);
    let argsStr = "{}";
    let argsObj = {};
    if (typeof rawArgs === "string") {
      argsStr = rawArgs.trim() || "{}";
      try { const p = JSON.parse(argsStr); if (p && typeof p === "object") argsObj = p; } catch {}
    } else if (rawArgs && typeof rawArgs === "object") {
      argsObj = rawArgs;
      argsStr = JSON.stringify(rawArgs);
    }
    toolCalls.push({id: callId, name: cleanName, arguments: argsStr, input: argsObj});
  };

  if (typeof out.text === "string") text = out.text;
  else if (typeof out.output_text === "string") text = out.output_text;
  if (typeof out.thinking === "string") thinking = out.thinking;
  else if (typeof out.reasoning_content === "string") thinking = out.reasoning_content;
  else if (typeof out.reasoning === "string") thinking = out.reasoning;

  // OpenAI Chat Completions 风格（含 delta 流式块）
  const choice = out.choices?.[0];
  const chatMsg = choice?.message || choice?.delta;
  if (chatMsg) {
    if (!text && typeof chatMsg.content === "string") text = chatMsg.content;
    if (!thinking && typeof chatMsg.reasoning_content === "string") thinking = chatMsg.reasoning_content;
    if (!thinking && typeof chatMsg.reasoning === "string") thinking = chatMsg.reasoning;
    if (Array.isArray(chatMsg.tool_calls)) {
      for (const tc of chatMsg.tool_calls) {
        pushTool(tc?.id, tc?.function?.name || tc?.name, tc?.function?.arguments ?? tc?.arguments ?? tc?.input);
      }
    }
  }
  // OpenAI Responses 风格
  if (Array.isArray(out.output)) {
    for (const item of out.output) {
      if (item?.type === "function_call") {
        pushTool(item.call_id || item.id, item.name, item.arguments);
      } else if (item?.type === "reasoning" && Array.isArray(item.summary)) {
        const joined = item.summary.map(s => s?.text || "").join("");
        if (!thinking && joined) thinking = joined;
      } else if (item?.type === "message" && Array.isArray(item.content)) {
        const joined = item.content.filter(c => (c?.type === "output_text" || c?.type === "text") && typeof c.text === "string").map(c => c.text).join("");
        if (!text && joined) text = joined;
      }
    }
  }
  // Anthropic Messages 风格
  if (Array.isArray(out.content)) {
    const joinedText = out.content.filter(b => b?.type === "text" && typeof b.text === "string").map(b => b.text).join("");
    const joinedThink = out.content.filter(b => b?.type === "thinking" && typeof b.thinking === "string").map(b => b.thinking).join("");
    if (!text && joinedText) text = joinedText;
    if (!thinking && joinedThink) thinking = joinedThink;
    for (const b of out.content) {
      if (b?.type === "tool_use") pushTool(b.id, b.name, b.input);
    }
  }
  // Gemini candidates 风格
  const candParts = out.candidates?.[0]?.content?.parts;
  if (Array.isArray(candParts)) {
    for (const part of candParts) {
      if (part?.thought && typeof part.text === "string") thinking += part.text;
      else if (typeof part?.text === "string") text += part.text;
      else if (part?.functionCall?.name) pushTool(part.functionCall.id, part.functionCall.name, part.functionCall.args);
    }
  }

  const directCalls = Array.isArray(out.tool_calls) ? out.tool_calls : (Array.isArray(out.toolCalls) ? out.toolCalls : []);
  if (toolCalls.length === 0 && directCalls.length > 0) {
    for (const tc of directCalls) {
      pushTool(tc?.id || tc?.call_id, tc?.function?.name || tc?.name, tc?.function?.arguments ?? tc?.arguments ?? tc?.input);
    }
  }

  const rawStop = String(out.stop_reason || out.finish_reason || choice?.finish_reason || out.candidates?.[0]?.finishReason || "").toLowerCase();
  const stopReason = rawStop === "max_tokens" || rawStop === "length" || out.status === "incomplete"
    ? "max_tokens"
    : toolCalls.length > 0 ? "tool_use"
      : (rawStop === "stop_sequence") ? "stop_sequence"
        : "end_turn";

  const u = out.usage && typeof out.usage === "object"
    ? out.usage
    : (out.usageMetadata && typeof out.usageMetadata === "object" ? out.usageMetadata : {});
  const inputTokens = Math.max(0, Number(u.input_tokens ?? u.prompt_tokens ?? u.promptTokenCount ?? u.inputTokens ?? 0) || 0);
  const outputTokens = Math.max(0, Number(u.output_tokens ?? u.completion_tokens ?? u.candidatesTokenCount ?? u.outputTokens ?? 0) || 0);
  const cacheReadTokens = Math.max(0, Number(u.cache_read_input_tokens ?? u.prompt_tokens_details?.cached_tokens ?? u.cachedContentTokenCount ?? 0) || 0);
  const cacheCreationTokens = Math.max(0, Number(u.cache_creation_input_tokens ?? 0) || 0);
  return {text, thinking, toolCalls, stopReason, usage: {inputTokens, outputTokens, cacheReadTokens, cacheCreationTokens}};
}

/** 逐帧读取上游 SSE 流，调用插件 `translateChunk` 并实时向调用方发出文本/思考/工具增量。 */
export async function streamPluginSseUpstream({
  upstream,
  translatorId,
  route,
  model,
  signal,
  callBridge,
  onDelta,
}) {
  const reader = upstream.body?.getReader?.();
  if (!reader) return null;
  const decoder = new TextDecoder("utf-8");
  let buf = "";
  let totalInput = 0;
  let totalOutput = 0;
  let totalCacheRead = 0;
  let totalCacheCreate = 0;
  let lastStop = "end_turn";
  let emittedAny = false;

  const handleDataLine = async rawData => {
    const trimmed = rawData.trim();
    if (!trimmed || trimmed === "[DONE]") return;
    let parsed = trimmed;
    try { parsed = JSON.parse(trimmed); } catch {}
    const translated = await callBridge("translateChunk", {
      translatorId,
      chunk: parsed,
      context: {route, model, stream: true},
    }, signal);
    if (!translated) return;
    const p = extractRichTranslatedPayload(translated);
    if (p.usage.inputTokens > 0) totalInput = Math.max(totalInput, p.usage.inputTokens);
    if (p.usage.outputTokens > 0) totalOutput = Math.max(totalOutput, p.usage.outputTokens);
    if (p.usage.cacheReadTokens > 0) totalCacheRead = Math.max(totalCacheRead, p.usage.cacheReadTokens);
    if (p.usage.cacheCreationTokens > 0) totalCacheCreate = Math.max(totalCacheCreate, p.usage.cacheCreationTokens);
    if (p.stopReason && p.stopReason !== "end_turn") lastStop = p.stopReason;
    if (p.thinking || p.text || p.toolCalls.length > 0) {
      emittedAny = true;
      onDelta(p);
    }
  };

  try {
    while (true) {
      if (signal?.aborted) break;
      const {done, value} = await reader.read();
      if (done) break;
      buf += decoder.decode(value, {stream: true});
      const lines = buf.split(/\r?\n/);
      buf = lines.pop() || "";
      for (const line of lines) {
        if (line.startsWith("data:")) {
          await handleDataLine(line.slice(5));
        }
      }
    }
    if (buf.trim().startsWith("data:")) {
      await handleDataLine(buf.trim().slice(5));
    }
  } finally {
    reader.releaseLock?.();
  }
  return {
    emittedAny,
    stopReason: lastStop,
    usage: {
      inputTokens: totalInput,
      outputTokens: totalOutput,
      cacheReadTokens: totalCacheRead,
      cacheCreationTokens: totalCacheCreate,
    },
  };
}

export function isSseContentType(res) {
  const ct = String(res?.headers?.get?.("content-type") || "").toLowerCase();
  return ct.includes("text/event-stream");
}

export function wrapPluginTranslatorError(translatorId, err) {
  const raw = err?.message || String(err);
  const wrapped = new Error(`插件协议 plugin:${translatorId} 不可用。请检查插件是否已卸载、停用或处于安全模式。${raw}`);
  wrapped.isFailover = true;
  wrapped.status = 503;
  return wrapped;
}
