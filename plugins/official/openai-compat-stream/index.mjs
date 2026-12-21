export async function activate(ctx) {
  ctx.providers.registerTranslator({
    id: "official-openai-stream",
    name: "OpenAI 兼容流式转换器",
    description: "保留原始 body、注入自定义头，并逐帧透传 SSE 文本/思考链/用量",
    baseProtocol: "openai_chat",
    async toUpstream(request) {
      const tag = String(ctx.settings.get()?.clientTag || "purrcat-v2").trim();
      return {
        headers: {
          "x-purrcat-client": tag || "purrcat-v2",
        },
        body: request?.body,
      };
    },
    async fromUpstreamChunk(chunk) {
      if (!chunk || chunk === "[DONE]") return null;
      const obj = typeof chunk === "object" ? chunk : null;
      if (!obj) return null;
      const choice = Array.isArray(obj.choices) ? obj.choices[0] : null;
      const delta = choice?.delta || {};
      const out = {};
      if (typeof delta.content === "string" && delta.content) out.text = delta.content;
      const reasoning = delta.reasoning_content || delta.reasoning;
      if (typeof reasoning === "string" && reasoning) out.thinking = reasoning;
      if (obj.usage && typeof obj.usage === "object") {
        out.usage = {
          input_tokens: Number(obj.usage.prompt_tokens || 0),
          output_tokens: Number(obj.usage.completion_tokens || 0),
          cache_read_input_tokens: Number(obj.usage.prompt_tokens_details?.cached_tokens || 0),
        };
      }
      if (choice?.finish_reason) out.finish_reason = choice.finish_reason;
      return Object.keys(out).length ? out : null;
    },
    async fromUpstream(response) {
      const obj = response && typeof response === "object" ? (response.body && typeof response.body === "object" ? response.body : response) : {};
      const msg = Array.isArray(obj.choices) ? obj.choices[0]?.message : null;
      return {
        text: typeof msg?.content === "string" ? msg.content : "",
        thinking: typeof msg?.reasoning_content === "string" ? msg.reasoning_content : "",
        usage: obj.usage
          ? {
              input_tokens: Number(obj.usage.prompt_tokens || 0),
              output_tokens: Number(obj.usage.completion_tokens || 0),
              cache_read_input_tokens: Number(obj.usage.prompt_tokens_details?.cached_tokens || 0),
            }
          : undefined,
      };
    },
  });
}
