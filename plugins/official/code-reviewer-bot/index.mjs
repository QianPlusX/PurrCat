function runStaticHeuristicReview(text) {
  const findings = [];
  if (/\beval\s*\(|new\s+Function\s*\(/.test(text)) {
    findings.push("- [P0] 检测到动态代码执行 (`eval` / `new Function`)，存在注入风险。");
  }
  if (/password\s*=\s*['"][^'"]+['"]|api[_-]?key\s*[:=]\s*['"][^'"]+['"]/i.test(text)) {
    findings.push("- [P0] 疑似硬编码敏感凭据，请改用 `ctx.secrets` 或环境变量。");
  }
  if (/TODO|FIXME|HACK/.test(text)) {
    findings.push("- [P2] 存在未收尾的 `TODO/FIXME/HACK` 标记。");
  }
  if (!findings.length) {
    findings.push("- 未命中高危静态规则（建议授予 `llm.invoke` 以启用深度语义审查）。");
  }
  return `### 静态审查摘要\n${findings.join("\n")}`;
}

export async function activate(ctx) {
  ctx.drivers.register({
    id: "official-code-reviewer",
    name: "代码审查 Bot",
    description: "结构化安全与质量审查（支持 llm.invoke 与离线静态兜底）",
    protocol: "plugin-driver",
    async execute({prompt, model, history, emitThought, emitChunk}) {
      const text = String(prompt || "").trim();
      if (!text) return {text: "请粘贴需要审查的代码片段或变更说明。"};
      emitThought?.("正在分析输入代码的安全边界、错误处理与可维护性…");
      if (ctx.llm) {
        try {
          const messages = Array.isArray(history)
            ? history.slice(-6).map(m => ({role: m.role === "assistant" ? "assistant" : "user", content: String(m.content || "")}))
            : [];
          messages.push({role: "user", content: text});
          const res = await ctx.llm.complete({
            system: "你是资深代码安全与架构审查员。请按 P0/P1/P2 分级给出简洁、可落地的中文审查意见。",
            messages,
            model: model || "",
            maxTokens: 1200,
          });
          if (res?.ok && res.text) {
            emitChunk?.(res.text);
            return {text: res.text};
          }
        } catch (err) {
          ctx.log.warn(`llm.invoke unavailable, falling back to static rules: ${err?.message || err}`);
        }
      }
      const fallback = runStaticHeuristicReview(text);
      emitChunk?.(fallback);
      return {text: fallback};
    },
  });
}
